package tv.javid.app

import android.webkit.WebResourceRequest
import android.webkit.WebResourceResponse
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import org.json.JSONObject
import java.io.ByteArrayInputStream
import java.net.URLEncoder
import java.util.concurrent.TimeUnit

/**
 * همان کار proxy.py، داخل خود برنامه: درخواست‌های پخش‌کننده (hls.js) به آدرس
 * https://appassets.androidplatform.net/p/?u=... را با اینترنت خودِ گوشی می‌گیرد
 * (بدون محدودیت CORS) و لیست‌های m3u8 را بازنویسی می‌کند تا تکه‌ها هم از همین مسیر بیایند.
 */
object ProxyHandler {
    const val HOST = "appassets.androidplatform.net"
    private const val DEFAULT_UA = "Mozilla/5.0"

    private val client = OkHttpClient.Builder()
        .connectTimeout(15, TimeUnit.SECONDS)
        .readTimeout(25, TimeUnit.SECONDS)
        .followRedirects(true)
        .followSslRedirects(true)
        .build()

    private fun enc(s: String) = URLEncoder.encode(s, "UTF-8")

    private fun cors(extra: Map<String, String> = emptyMap()): MutableMap<String, String> {
        val m = mutableMapOf(
            "Access-Control-Allow-Origin" to "*",
            "Access-Control-Allow-Headers" to "*",
            "Cache-Control" to "no-cache"
        )
        m.putAll(extra)
        return m
    }

    private fun text(code: Int, body: String, mime: String = "text/plain"): WebResourceResponse =
        WebResourceResponse(mime, "utf-8", code, if (code == 200) "OK" else "Error", cors(),
            ByteArrayInputStream(body.toByteArray(Charsets.UTF_8)))

    internal fun get(url: String, ref: String, ua: String, range: String? = null): Response {
        val b = Request.Builder().url(url).header("User-Agent", ua.ifEmpty { DEFAULT_UA })
        if (ref.isNotEmpty()) b.header("Referer", ref)
        if (!range.isNullOrEmpty()) b.header("Range", range)
        return client.newCall(b.build()).execute()
    }

    internal fun resolve(base: String, x: String): String =
        base.toHttpUrlOrNull()?.resolve(x)?.toString() ?: x

    fun handle(req: WebResourceRequest): WebResourceResponse {
        if (!License.ok()) return text(402, "license required")
        val uri = req.url
        val path = uri.path ?: ""
        val u = uri.getQueryParameter("u") ?: ""
        val r = uri.getQueryParameter("r") ?: ""
        val ua = uri.getQueryParameter("ua") ?: ""
        if (req.method == "OPTIONS") return text(204, "")
        if (path.endsWith("/check")) return text(200, check(u, r, ua).toString(), "application/json")
        if (!u.startsWith("http://") && !u.startsWith("https://")) return text(200, "proxy OK")
        return try {
            fetch(req, u, r, ua)
        } catch (e: Exception) {
            text(502, "connection error")
        }
    }

    private fun fetch(req: WebResourceRequest, u: String, r: String, ua: String): WebResourceResponse {
        val resp = get(u, r, ua, req.requestHeaders["Range"])
        val ct = resp.header("Content-Type") ?: ""
        val isM3u = u.substringBefore('?').lowercase().contains(".m3u8") || ct.lowercase().contains("mpegurl")
        if (isM3u && resp.isSuccessful) {
            val txt = resp.body!!.string()
            val extra = (if (r.isNotEmpty()) "&r=" + enc(r) else "") + (if (ua.isNotEmpty()) "&ua=" + enc(ua) else "")
            fun rw(x: String) = "https://$HOST/p/?u=" + enc(resolve(u, x)) + extra
            val uriRe = Regex("URI=\"([^\"]+)\"")
            val out = txt.lines().joinToString("\n") { line ->
                val s = line.trim()
                when {
                    s.isEmpty() -> line
                    s.startsWith("#") -> uriRe.replace(s) { m -> "URI=\"" + rw(m.groupValues[1]) + "\"" }
                    else -> rw(s)
                }
            }
            return WebResourceResponse("application/vnd.apple.mpegurl", "utf-8", 200, "OK", cors(),
                ByteArrayInputStream(out.toByteArray(Charsets.UTF_8)))
        }
        val code = if (resp.code in 300..399) 502 else resp.code
        val mime = ct.substringBefore(';').trim().ifEmpty { "application/octet-stream" }
        val extra = mutableMapOf<String, String>()
        resp.header("Content-Range")?.let { extra["Content-Range"] = it }
        resp.header("Accept-Ranges")?.let { extra["Accept-Ranges"] = it }
        resp.header("Content-Length")?.let { extra["Content-Length"] = it }
        val lowU = u.substringBefore('?').lowercase()
        val isSeg = SubEngine.enabled && resp.isSuccessful && req.requestHeaders["Range"] == null &&
            (lowU.endsWith(".ts") || lowU.endsWith(".aac") || mime.contains("mp2t"))
        if (SubEngine.enabled && resp.isSuccessful && !isSeg && req.requestHeaders["Range"] == null &&
            (mime.startsWith("video/") || mime.startsWith("audio/") || mime.contains("octet") || lowU.endsWith(".m4s") || lowU.endsWith(".mp4") || lowU.endsWith(".cmfa") || lowU.endsWith(".cmfv"))) {
            SubEngine.skipped(lowU.substringAfterLast('.').take(5) + " " + mime.take(20))
        }
        val body: java.io.InputStream = if (isSeg) SubEngine.Tee(resp.body!!.byteStream(), u) else resp.body!!.byteStream()
        return WebResourceResponse(mime, null, code, resp.message.ifEmpty { "OK" }, cors(extra), body)
    }

    /** مثل /check در proxy.py: لیست + (در صورت نیاز) زیرلیست + اولین تکه‌ی ویدیو. */
    private fun check(u: String, r: String, ua: String): JSONObject {
        fun res(ok: Boolean, reason: String) = JSONObject().put("ok", ok).put("reason", reason)
        if (!u.startsWith("http://") && !u.startsWith("https://")) return res(false, "آدرس نامعتبر")
        return try {
            var base = u
            var txt = ""
            get(u, r, ua).use { a ->
                if (!a.isSuccessful) return res(false, "HTTP " + a.code)
                txt = a.body!!.string()
            }
            if (!txt.trimStart().startsWith("#EXTM3U")) {
                return if (txt.contains("<html", true)) res(false, "صفحه‌ی HTML") else res(true, "")
            }
            fun media(t: String) = t.lines().map { it.trim() }.filter { it.isNotEmpty() && !it.startsWith("#") }
            var lines = media(txt)
            if (txt.contains("#EXT-X-STREAM-INF")) {
                val v = resolve(base, lines.firstOrNull() ?: return res(false, "لیست خالی"))
                get(v, r, ua).use { b ->
                    if (!b.isSuccessful) return res(false, "زیرلیست HTTP " + b.code)
                    txt = b.body!!.string()
                }
                base = v
                lines = media(txt)
            }
            val seg = lines.firstOrNull() ?: return res(false, "بدون تکه‌ی ویدیو")
            get(resolve(base, seg), r, ua).use { s ->
                if (!s.isSuccessful) return res(false, "تکه HTTP " + s.code)
                if ((s.header("Content-Type") ?: "").lowercase().contains("text/html")) return res(false, "صفحه‌ی HTML")
                // تکه‌ی واقعی را (بدون Range) تا ۶۴ کیلوبایت می‌خوانیم؛ بعضی سرورها فقط درخواست کوچک را قبول می‌کنند
                val buf = ByteArray(65536)
                var got = 0
                val ins = s.body!!.byteStream()
                while (got < buf.size) {
                    val n = ins.read(buf, got, buf.size - got)
                    if (n < 0) break
                    got += n
                }
                if (got < 1000) return res(false, "تکه خالی")
                if (buf[0] == '<'.code.toByte()) return res(false, "صفحه‌ی HTML")
            }
            res(true, "")
        } catch (e: Exception) {
            res(false, "خطای اتصال: " + (e.javaClass.simpleName) + " " + (e.message ?: "").take(60))
        }
    }
}

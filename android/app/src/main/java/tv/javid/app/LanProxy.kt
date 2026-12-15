package tv.javid.app

import fi.iki.elonen.NanoHTTPD
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import java.io.ByteArrayInputStream
import java.net.Inet4Address
import java.net.NetworkInterface
import java.net.URLEncoder
import java.security.SecureRandom

/**
 * سرور کوچک شبکه‌ی خانگی برای Chromecast: تلویزیون استریم را از «همین گوشی» می‌گیرد
 * (با اینترنت خود گوشی، با Referer/UA کانال، و با هدر CORS که کست لازم دارد).
 * فقط وقتی کست روشن است کار می‌کند و یک توکن تصادفی لازم دارد.
 */
class LanProxy(port: Int) : NanoHTTPD(port) {
    val token: String = ByteArray(12).also { SecureRandom().nextBytes(it) }.joinToString("") { "%02x".format(it) }

    private class St(val c: Int) : Response.IStatus {
        override fun getRequestStatus() = c
        override fun getDescription() = "$c"
    }

    private fun enc(s: String) = URLEncoder.encode(s, "UTF-8")

    private fun cors(r: Response): Response {
        r.addHeader("Access-Control-Allow-Origin", "*")
        r.addHeader("Access-Control-Allow-Headers", "*")
        r.addHeader("Access-Control-Expose-Headers", "*")
        r.addHeader("Cache-Control", "no-cache")
        return r
    }

    private fun plain(code: Int, t: String): Response = cors(newFixedLengthResponse(St(code), "text/plain", t))

    fun base(): String = "http://" + ip() + ":" + listeningPort

    fun urlFor(u: String, r: String, ua: String): String =
        base() + "/p?k=" + token + "&u=" + enc(u) + (if (r.isNotEmpty()) "&r=" + enc(r) else "") + (if (ua.isNotEmpty()) "&ua=" + enc(ua) else "")

    override fun serve(s: IHTTPSession): Response {
        if (s.method == Method.OPTIONS) return plain(204, "")
        if (!License.ok()) return plain(402, "license required")
        val p = s.parms
        if (p["k"] != token) return plain(403, "forbidden")
        val u = p["u"] ?: ""
        val r = p["r"] ?: ""
        val ua = p["ua"] ?: ""
        if (!u.startsWith("http://") && !u.startsWith("https://")) return plain(400, "bad url")
        return try {
            val resp = ProxyHandler.get(u, r, ua, s.headers["range"])
            val ct = resp.header("Content-Type") ?: ""
            val isM3u = u.substringBefore('?').lowercase().contains(".m3u8") || ct.lowercase().contains("mpegurl")
            if (isM3u && resp.isSuccessful) {
                val txt = resp.body!!.string()
                fun rw(x: String) = urlFor(ProxyHandler.resolve(u, x), r, ua)
                val uriRe = Regex("URI=\"([^\"]+)\"")
                val out = txt.lines().joinToString("\n") { line ->
                    val t = line.trim()
                    when {
                        t.isEmpty() -> line
                        t.startsWith("#") -> uriRe.replace(t) { m -> "URI=\"" + rw(m.groupValues[1]) + "\"" }
                        else -> rw(t)
                    }
                }
                cors(newFixedLengthResponse(St(200), "application/vnd.apple.mpegurl", ByteArrayInputStream(out.toByteArray(Charsets.UTF_8)), out.toByteArray(Charsets.UTF_8).size.toLong()))
            } else {
                val code = if (resp.code in 300..399) 502 else resp.code
                val mime = ct.substringBefore(';').trim().ifEmpty { "application/octet-stream" }
                val rsp = newChunkedResponse(St(code), mime, resp.body!!.byteStream())
                resp.header("Content-Range")?.let { rsp.addHeader("Content-Range", it) }
                resp.header("Accept-Ranges")?.let { rsp.addHeader("Accept-Ranges", it) }
                cors(rsp)
            }
        } catch (e: Exception) {
            plain(502, "connection error")
        }
    }

    companion object {
        fun ip(): String {
            try {
                val all = NetworkInterface.getNetworkInterfaces().toList()
                for (ni in all.sortedBy { if (it.name.startsWith("wlan")) 0 else 1 }) {
                    if (!ni.isUp || ni.isLoopback) continue
                    for (a in ni.inetAddresses) if (a is Inet4Address && !a.isLoopbackAddress && a.isSiteLocalAddress) return a.hostAddress ?: ""
                }
            } catch (_: Exception) {
            }
            return "127.0.0.1"
        }
    }
}

package tv.javid.app

import android.media.MediaCodec
import android.media.MediaExtractor
import android.media.MediaFormat
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import org.json.JSONArray
import org.json.JSONObject
import org.vosk.LibVosk
import org.vosk.LogLevel
import org.vosk.Model
import org.vosk.Recognizer
import java.io.File
import java.io.FilterInputStream
import java.io.InputStream
import java.nio.ByteOrder
import java.util.concurrent.ArrayBlockingQueue
import java.util.concurrent.ThreadPoolExecutor
import java.util.concurrent.TimeUnit

/**
 * زیرنویس فارسی داخل خود اپ:
 * تکه‌های صوتی که پراکسی برای پخش می‌گیرد کپی می‌شوند ← رمزگشایی (MediaCodec) ← تشخیص گفتار آفلاین (Vosk)
 * ← ترجمه‌ی رایگان گوگل به فارسی ← ارسال به صفحه (JavaScript).
 */
object SubEngine {
    @Volatile var enabled = false
    @Volatile var lang = "auto"
    @Volatile var target = "fa"
    @Volatile var cloud = true
    private const val CLOUD_URL = "https://javidtv-license.s-javid79.workers.dev"
    @Volatile private var nCloudErr = 0
    @Volatile private var nCloud = 0
    @Volatile private var cloudWarned = false
    lateinit var dir: File
    lateinit var cache: File
    var emit: ((String) -> Unit)? = null

    private val MODEL_URL = mapOf(
        "en" to "https://alphacephei.com/vosk/models/vosk-model-small-en-us-0.15.zip",
        "es" to "https://alphacephei.com/vosk/models/vosk-model-small-es-0.42.zip",
        "fr" to "https://alphacephei.com/vosk/models/vosk-model-small-fr-0.22.zip",
        "de" to "https://alphacephei.com/vosk/models/vosk-model-small-de-0.15.zip",
        "it" to "https://alphacephei.com/vosk/models/vosk-model-small-it-0.22.zip",
        "pt" to "https://alphacephei.com/vosk/models/vosk-model-small-pt-0.3.zip",
        "ru" to "https://alphacephei.com/vosk/models/vosk-model-small-ru-0.22.zip",
        "tr" to "https://alphacephei.com/vosk/models/vosk-model-small-tr-0.3.zip",
        "ar" to "https://alphacephei.com/vosk/models/vosk-model-ar-mgb2-0.4.zip",
        "fa" to "https://alphacephei.com/vosk/models/vosk-model-small-fa-0.42.zip",
        "hi" to "https://alphacephei.com/vosk/models/vosk-model-small-hi-0.22.zip",
        "cn" to "https://alphacephei.com/vosk/models/vosk-model-small-cn-0.22.zip",
        "ja" to "https://alphacephei.com/vosk/models/vosk-model-small-ja-0.22.zip",
        "ko" to "https://alphacephei.com/vosk/models/vosk-model-small-ko-0.22.zip",
        "uk" to "https://alphacephei.com/vosk/models/vosk-model-small-uk-v3-nano.zip",
        "nl" to "https://alphacephei.com/vosk/models/vosk-model-small-nl-0.22.zip",
        "pl" to "https://alphacephei.com/vosk/models/vosk-model-small-pl-0.22.zip",
        "ca" to "https://alphacephei.com/vosk/models/vosk-model-small-ca-0.4.zip",
        "cs" to "https://alphacephei.com/vosk/models/vosk-model-small-cs-0.4-rhasspy.zip",
        "vn" to "https://alphacephei.com/vosk/models/vosk-model-small-vn-0.4.zip"
    )
    private val NAMES = mapOf(
        "en" to "انگلیسی", "es" to "اسپانیایی", "fr" to "فرانسوی", "de" to "آلمانی",
        "it" to "ایتالیایی", "pt" to "پرتغالی", "ru" to "روسی", "tr" to "ترکی",
"ar" to "عربی", "fa" to "فارسی", "hi" to "هندی", "cn" to "چینی", "ja" to "ژاپنی", "ko" to "کره‌ای", "uk" to "اوکراینی", "nl" to "هلندی", "pl" to "لهستانی", "ca" to "کاتالان", "cs" to "چکی", "vn" to "ویتنامی"
    )
    private val http = OkHttpClient.Builder()
        .connectTimeout(15, TimeUnit.SECONDS).readTimeout(60, TimeUnit.SECONDS).build()
    private val models = HashMap<String, Model>()
    private val exec = ThreadPoolExecutor(
        1, 1, 0L, TimeUnit.MILLISECONDS, ArrayBlockingQueue(3), ThreadPoolExecutor.DiscardOldestPolicy()
    )

    // شمارنده‌ها برای عیب‌یابی روی گوشی (در صفحه زیر وضعیت نشان داده می‌شود)
    @Volatile private var nOffer = 0
    @Volatile private var nDecOk = 0
    @Volatile private var nDecFail = 0
    @Volatile private var nPhr = 0
    @Volatile private var nTrErr = 0
    @Volatile private var nSkip = 0
    @Volatile private var lastSkip = ""
    private fun diag() = send(JSONObject().put("type", "diag").put("text",
        "زیرنویس: تکه‌ها $nOffer | رمزگشایی ✓$nDecOk ✗$nDecFail | جمله‌ها $nPhr | ابر ✓$nCloud ✗$nCloudErr | خطای ترجمه $nTrErr" +
            (if (nSkip > 0) " | ردشده $nSkip ($lastSkip)" else "")))
    fun resetDiag() { nOffer = 0; nDecOk = 0; nDecFail = 0; nPhr = 0; nTrErr = 0; nSkip = 0; lastSkip = "" }
    fun skipped(what: String) { nSkip++; lastSkip = what; diag() }

    /** کد زبان مبدأ برای مترجم (کد مدل Vosk با کد گوگل فرق دارد). */
    private fun gl(l: String) = when (l) { "cn" -> "zh-CN"; "vn" -> "vi"; else -> l }

    /** جمله‌های کوتاه پشت‌سرهم (فاصله‌ی کم) را یکی می‌کند تا ترجمه کامل و روان باشد، نه ۲–۳ کلمه. */
    private fun mergePhrases(ps: List<Phrase>): List<Phrase> {
        val out = ArrayList<Phrase>()
        var cur: Phrase? = null
        for (p in ps) {
            val c = cur
            if (c == null) { cur = p; continue }
            val words = c.text.split(' ').size
            val gap = p.t - c.end
            if (gap < 1.4 && words < 16 && !c.text.endsWith(".") && !c.text.endsWith("?")) {
                cur = Phrase(c.t, c.text + " " + p.text, minOf(c.conf, p.conf), p.end)
            } else { out.add(c); cur = p }
        }
        cur?.let { out.add(it) }
        return out
    }

    private fun send(o: JSONObject) { emit?.invoke(o.toString()) }
    private fun status(t: String) = send(JSONObject().put("type", "status").put("text", t))
    private fun modelDir(l: String) = File(dir, "vosk-$l")
    private fun langs() = if (lang == "auto") listOf("en", "es") else listOf(lang)

    fun ready(l: String): Boolean = (cloud && License.tokenValue().isNotEmpty()) ||
        (if (l == "auto") listOf("en", "es") else listOf(l)).all { File(modelDir(it), "conf").exists() }

    fun start(l: String) {
        resetDiag()
        nCloud = 0; nCloudErr = 0; cloudWarned = false
        if (cloud && License.tokenValue().isNotEmpty()) {
            lang = if (l == "auto" || MODEL_URL.containsKey(l)) l else "auto"
            enabled = true
            status("زیرنویس ابری فعال شد (هر زبانی). چند ثانیه صبر کن تا اولین جمله بیاید.")
            return
        }
        lang = if (l == "auto" || MODEL_URL.containsKey(l)) l else "auto"
        Thread {
            try {
                LibVosk.setLogLevel(LogLevel.WARNINGS)
                for (x in langs()) if (!File(modelDir(x), "conf").exists()) download(x)
                enabled = true
                status("زیرنویس فعال شد. صبر کن تا اولین جمله بیاید (چند ثانیه).")
            } catch (e: Exception) {
                enabled = false
                status("دانلود/آماده‌سازی مدل شکست خورد: " + (e.message ?: e.javaClass.simpleName))
            }
        }.start()
    }

    fun stop() { enabled = false; exec.queue.clear() }

    private fun download(l: String) {
        val url = MODEL_URL[l] ?: return
        val zip = File(cache, "vosk-$l.zip")
        http.newCall(Request.Builder().url(url).build()).execute().use { r ->
            if (!r.isSuccessful) throw RuntimeException("دانلود مدل $l: HTTP ${r.code}")
            val total = r.body!!.contentLength()
            var done = 0L
            var lastPct = -1
            r.body!!.byteStream().use { ins ->
                zip.outputStream().use { out ->
                    val buf = ByteArray(64 * 1024)
                    while (true) {
                        val n = ins.read(buf)
                        if (n < 0) break
                        out.write(buf, 0, n)
                        done += n
                        if (total > 0) {
                            val pct = (done * 100 / total).toInt()
                            if (pct != lastPct && pct % 5 == 0) {
                                lastPct = pct
                                status("در حال دانلود مدل ${NAMES[l] ?: l}: $pct٪")
                            }
                        }
                    }
                }
            }
        }
        val dest = modelDir(l)
        dest.deleteRecursively()
        dest.mkdirs()
        java.util.zip.ZipInputStream(zip.inputStream()).use { zin ->
            while (true) {
                val e = zin.nextEntry ?: break
                val rel = e.name.substringAfter('/', "")   // پوشه‌ی بالایی داخل zip را حذف کن
                if (rel.isEmpty() || rel.contains("..")) continue
                val f = File(dest, rel)
                if (e.isDirectory) f.mkdirs() else {
                    f.parentFile?.mkdirs()
                    f.outputStream().use { zin.copyTo(it) }
                }
            }
        }
        zip.delete()
        status("مدل آماده شد.")
    }

    /** از پراکسی صدا زده می‌شود: یک تکه‌ی کامل از استریم. */
    fun offer(key: String, bytes: ByteArray) {
        if (!enabled) return
        exec.execute {
            try { process(key, bytes) } catch (e: Throwable) { status("خطا در زیرنویس: " + (e.message ?: e.javaClass.simpleName)) }
        }
    }

    private fun model(l: String): Model? {
        models[l]?.let { return it }
        val d = modelDir(l)
        if (!File(d, "conf").exists()) return null
        return Model(d.absolutePath).also { models[l] = it }
    }

    private class Phrase(val t: Double, val text: String, val conf: Double, val end: Double = 0.0)

    private fun process(key: String, bytes: ByteArray) {
        val f = File.createTempFile("seg", ".ts", cache)
        try {
            f.writeBytes(bytes)
            nOffer++
            val pcm = decode(f)
            if (pcm == null) { nDecFail++; diag(); return }
            nDecOk++
            var bestLang = ""
            var best: List<Phrase> = emptyList()
            var bestScore = 0.0
            if (cloud && License.tokenValue().isNotEmpty()) {
                try {
                    val r = cloudStt(pcm)
                    nCloud++
                    if (r.second.isEmpty()) { diag(); return }
                    best = r.second; bestLang = r.first
                } catch (e: Exception) {
                    nCloudErr++
                    if (!cloudWarned) { cloudWarned = true; status("ابر در دسترس نیست (" + (e.message ?: "") + ")؛ ".take(120) + "اگر مدل آفلاین دانلود شده باشد از آن استفاده می‌شود.") }
                }
            }
            if (best.isEmpty()) for (l in langs()) {
                val m = model(l) ?: continue
                val ph = recognize(m, pcm)
                val score = ph.sumOf { it.conf * it.text.split(' ').size }
                if (score > bestScore) { bestScore = score; best = ph; bestLang = l }
            }
            if (best.isEmpty()) { diag(); return }
            nPhr += best.size
            val items = JSONArray()
            for (p in mergePhrases(best)) {
                val fa = try { if (bestLang == target) p.text else translate(p.text, bestLang) } catch (e: Exception) { nTrErr++; p.text }
                items.put(JSONObject().put("t", p.t).put("text", fa).put("o", p.text))
            }
            diag()
            send(JSONObject().put("type", "seg").put("u", key).put("lang", bestLang).put("items", items))
        } finally {
            f.delete()
        }
    }

    /** صدا را به Whisper روی Workers AI می‌فرستد؛ زبان گفتار را خودش تشخیص می‌دهد. */
    private fun cloudStt(pcm: ShortArray): Pair<String, List<Phrase>> {
        val n = pcm.size
        val wav = java.nio.ByteBuffer.allocate(44 + n * 2).order(ByteOrder.LITTLE_ENDIAN)
        wav.put("RIFF".toByteArray()).putInt(36 + n * 2).put("WAVE".toByteArray()).put("fmt ".toByteArray())
            .putInt(16).putShort(1).putShort(1).putInt(16000).putInt(32000).putShort(2).putShort(16)
            .put("data".toByteArray()).putInt(n * 2)
        for (v in pcm) wav.putShort(v)
        val b64 = android.util.Base64.encodeToString(wav.array(), android.util.Base64.NO_WRAP)
        val body = JSONObject().put("token", License.tokenValue()).put("audio", b64)
        if (lang != "auto") body.put("lang", when (lang) { "cn" -> "zh"; "vn" -> "vi"; else -> lang })
        val req = Request.Builder().url("$CLOUD_URL/ai/stt")
            .post(okhttp3.RequestBody.create("application/json".toMediaType(), body.toString())).build()
        http.newCall(req).execute().use { r ->
            val txt = r.body?.string() ?: ""
            val j = JSONObject(txt)
            if (!j.optBoolean("ok")) throw RuntimeException(j.optString("reason", "HTTP " + r.code).take(80))
            val arr = j.optJSONArray("segs") ?: JSONArray()
            val out = ArrayList<Phrase>()
            for (i in 0 until arr.length()) {
                val o = arr.getJSONObject(i)
                out.add(Phrase(o.optDouble("t", 0.0), o.optString("text"), 0.9, o.optDouble("e", 0.0)))
            }
            return Pair(j.optString("lang", "auto").ifEmpty { "auto" }, out)
        }
    }

    private fun recognize(m: Model, pcm: ShortArray): List<Phrase> {
        val rec = Recognizer(m, 16000f)
        rec.setWords(true)
        val finals = ArrayList<String>()
        var pos = 0
        while (pos < pcm.size) {
            val n = minOf(4000, pcm.size - pos)
            if (rec.acceptWaveForm(pcm.copyOfRange(pos, pos + n), n)) finals.add(rec.result)
            pos += n
        }
        finals.add(rec.finalResult)
        rec.close()
        val out = ArrayList<Phrase>()
        for (s in finals) {
            val j = JSONObject(s)
            val text = j.optString("text").trim()
            if (text.length < 2) continue
            val words = j.optJSONArray("result")
            var t = 0.0
            var te = 0.0
            var conf = 0.6
            if (words != null && words.length() > 0) {
                t = words.getJSONObject(0).optDouble("start", 0.0)
                te = words.getJSONObject(words.length() - 1).optDouble("end", t)
                var sum = 0.0
                for (i in 0 until words.length()) sum += words.getJSONObject(i).optDouble("conf", 0.6)
                conf = sum / words.length()
            }
            out.add(Phrase(t, text, conf, te))
        }
        return out
    }

    private fun translate(text: String, sl: String): String {
        val url = "https://translate.googleapis.com/translate_a/single".toHttpUrl().newBuilder()
            .addQueryParameter("client", "gtx").addQueryParameter("sl", gl(sl))
            .addQueryParameter("tl", target).addQueryParameter("dt", "t").addQueryParameter("q", text).build()
        http.newCall(Request.Builder().url(url).build()).execute().use { r ->
            if (!r.isSuccessful) throw RuntimeException("translate " + r.code)
            val arr = JSONArray(r.body!!.string()).getJSONArray(0)
            val sb = StringBuilder()
            for (i in 0 until arr.length()) sb.append(arr.getJSONArray(i).optString(0))
            return sb.toString().ifBlank { text }
        }
    }

    /** MPEG-TS/AAC ← PCM مونو ۱۶ کیلوهرتز */
    private fun decode(f: File): ShortArray? {
        val ex = MediaExtractor()
        try {
            ex.setDataSource(f.absolutePath)
            var idx = -1
            var fmt: MediaFormat? = null
            for (i in 0 until ex.trackCount) {
                val tf = ex.getTrackFormat(i)
                if (tf.getString(MediaFormat.KEY_MIME)?.startsWith("audio/") == true) { idx = i; fmt = tf; break }
            }
            if (idx < 0 || fmt == null) return null
            ex.selectTrack(idx)
            val codec = MediaCodec.createDecoderByType(fmt.getString(MediaFormat.KEY_MIME)!!)
            codec.configure(fmt, null, null, 0)
            codec.start()
            var rate = fmt.getInteger(MediaFormat.KEY_SAMPLE_RATE)
            var ch = fmt.getInteger(MediaFormat.KEY_CHANNEL_COUNT)
            val info = MediaCodec.BufferInfo()
            var mono = ShortArray(rate * 12)
            var len = 0
            var inDone = false
            var outDone = false
            val t0 = System.currentTimeMillis()
            while (!outDone && System.currentTimeMillis() - t0 < 20000) {
                if (!inDone) {
                    val ii = codec.dequeueInputBuffer(10000)
                    if (ii >= 0) {
                        val buf = codec.getInputBuffer(ii)!!
                        val n = ex.readSampleData(buf, 0)
                        if (n < 0) {
                            codec.queueInputBuffer(ii, 0, 0, 0, MediaCodec.BUFFER_FLAG_END_OF_STREAM)
                            inDone = true
                        } else {
                            codec.queueInputBuffer(ii, 0, n, ex.sampleTime, 0)
                            ex.advance()
                        }
                    }
                }
                val oi = codec.dequeueOutputBuffer(info, 10000)
                if (oi >= 0) {
                    val ob = codec.getOutputBuffer(oi)!!
                    ob.position(info.offset)
                    ob.limit(info.offset + info.size)
                    val sb = ob.order(ByteOrder.nativeOrder()).asShortBuffer()
                    val tmp = ShortArray(sb.remaining())
                    sb.get(tmp)
                    val frames = tmp.size / maxOf(ch, 1)
                    if (len + frames > mono.size) mono = mono.copyOf(maxOf(mono.size * 2, len + frames))
                    for (i in 0 until frames) {
                        var acc = 0
                        for (c in 0 until ch) acc += tmp[i * ch + c]
                        mono[len++] = (acc / ch).toShort()
                    }
                    codec.releaseOutputBuffer(oi, false)
                    if (info.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM != 0) outDone = true
                } else if (oi == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED) {
                    val nf = codec.outputFormat
                    rate = nf.getInteger(MediaFormat.KEY_SAMPLE_RATE)
                    ch = nf.getInteger(MediaFormat.KEY_CHANNEL_COUNT)
                }
            }
            codec.stop()
            codec.release()
            if (len < rate / 2) return null
            // تبدیل نرخ نمونه‌برداری به ۱۶۰۰۰ (درون‌یابی خطی)
            val outLen = (len.toLong() * 16000 / rate).toInt()
            val out = ShortArray(outLen)
            val ratio = rate.toDouble() / 16000.0
            for (i in 0 until outLen) {
                val p = i * ratio
                val a = p.toInt()
                val b = minOf(a + 1, len - 1)
                val fr = p - a
                out[i] = (mono[a] * (1 - fr) + mono[b] * fr).toInt().toShort()
            }
            return out
        } catch (e: Exception) {
            return null
        } finally {
            ex.release()
        }
    }

    /** جریانی که هنگام عبور به WebView یک کپی هم برای زیرنویس نگه می‌دارد. */
    class Tee(src: InputStream, private val key: String) : FilterInputStream(src) {
        private val buf = java.io.ByteArrayOutputStream()
        private var sent = false
        private var over = false

        private fun add(b: ByteArray, o: Int, n: Int) {
            if (over) return
            if (buf.size() + n > 8_000_000) { over = true; return }
            buf.write(b, o, n)
        }

        private fun finish() {
            if (!sent && !over) { sent = true; offer(key, buf.toByteArray()) }
        }

        override fun read(): Int {
            val c = super.read()
            if (c < 0) finish() else add(byteArrayOf(c.toByte()), 0, 1)
            return c
        }

        override fun read(b: ByteArray, off: Int, len: Int): Int {
            val n = super.read(b, off, len)
            if (n < 0) finish() else if (n > 0) add(b, off, n)
            return n
        }
    }
}

package tv.javid.app

import android.app.AlarmManager
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.media.AudioManager
import android.net.Uri
import android.os.Build
import android.provider.Settings
import androidx.core.app.NotificationCompat
import androidx.core.content.FileProvider
import fi.iki.elonen.NanoHTTPD
import okhttp3.OkHttpClient
import okhttp3.Request
import org.json.JSONObject
import java.io.File
import java.net.NetworkInterface
import java.util.concurrent.TimeUnit

/** دانلود و نصب نسخه‌ی جدید از داخل اپ (اندروید همیشه از کاربر یک تأیید نصب می‌گیرد). */
object Updater {
    private val http = OkHttpClient.Builder().connectTimeout(20, TimeUnit.SECONDS).readTimeout(60, TimeUnit.SECONDS).build()
    @Volatile private var busy = false

    fun start(ctx: Context, url: String, progress: (Int) -> Unit, done: (String) -> Unit) {
        if (busy) return
        if (!url.startsWith("https://github.com/saeid1979/iran-tv/")) { done("آدرس به‌روزرسانی مجاز نیست"); return }
        if (Build.VERSION.SDK_INT >= 26 && !ctx.packageManager.canRequestPackageInstalls()) {
            val i = Intent(Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES, Uri.parse("package:" + ctx.packageName)).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            ctx.startActivity(i)
            done("اجازه‌ی «نصب از این منبع» را روشن کن و دوباره دکمه را بزن")
            return
        }
        busy = true
        Thread {
            try {
                val dir = File(ctx.cacheDir, "updates").apply { mkdirs(); listFiles()?.forEach { it.delete() } }
                val f = File(dir, "JavidTv.apk")
                http.newCall(Request.Builder().url(url).build()).execute().use { r ->
                    if (!r.isSuccessful) throw RuntimeException("HTTP " + r.code)
                    val body = r.body ?: throw RuntimeException("empty")
                    val total = body.contentLength()
                    var got = 0L; var last = -1
                    body.byteStream().use { inp -> f.outputStream().use { out ->
                        val buf = ByteArray(65536)
                        while (true) {
                            val n = inp.read(buf); if (n < 0) break
                            out.write(buf, 0, n); got += n
                            if (total > 0) { val p = (got * 100 / total).toInt(); if (p != last) { last = p; progress(p) } }
                        }
                    } }
                }
                if (f.length() < 1_000_000) throw RuntimeException("فایل ناقص است")
                val uri = FileProvider.getUriForFile(ctx, ctx.packageName + ".fp", f)
                ctx.startActivity(Intent(Intent.ACTION_VIEW).setDataAndType(uri, "application/vnd.android.package-archive")
                    .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_ACTIVITY_NEW_TASK))
                done("")
            } catch (e: Exception) { done("دانلود ناموفق: " + (e.message ?: "")) } finally { busy = false }
        }.start()
    }
}

/** آلارم: کانال انتخابی را سر ساعت باز می‌کند (اعلان + تلاش برای باز کردن خودکار). */
class AlarmReceiver : BroadcastReceiver() {
    override fun onReceive(c: Context, i: Intent) {
        val name = i.getStringExtra("name") ?: "JavidTv"
        val launch = Intent(c, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP)
            .putExtra("alarmCh", i.getStringExtra("ch") ?: "")
        val pi = PendingIntent.getActivity(c, 7, launch, PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE)
        val nm = c.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        if (Build.VERSION.SDK_INT >= 26) nm.createNotificationChannel(NotificationChannel("alarm", "آلارم کانال", NotificationManager.IMPORTANCE_HIGH))
        nm.notify(77, NotificationCompat.Builder(c, "alarm").setSmallIcon(android.R.drawable.ic_lock_idle_alarm)
            .setContentTitle("JavidTv").setContentText("وقت تماشا: " + name).setContentIntent(pi).setFullScreenIntent(pi, true)
            .setAutoCancel(true).setPriority(NotificationCompat.PRIORITY_HIGH).build())
        try { c.startActivity(launch) } catch (_: Exception) {}
    }
    companion object {
        fun set(c: Context, atMs: Long, name: String, ch: String) {
            val am = c.getSystemService(Context.ALARM_SERVICE) as AlarmManager
            val op = PendingIntent.getBroadcast(c, 8, Intent(c, AlarmReceiver::class.java).putExtra("name", name).putExtra("ch", ch), PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE)
            val show = PendingIntent.getActivity(c, 9, Intent(c, MainActivity::class.java), PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE)
            am.setAlarmClock(AlarmManager.AlarmClockInfo(atMs, show), op)
        }
        fun cancel(c: Context) {
            val am = c.getSystemService(Context.ALARM_SERVICE) as AlarmManager
            am.cancel(PendingIntent.getBroadcast(c, 8, Intent(c, AlarmReceiver::class.java), PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE))
        }
    }
}

/** ثبت کرش: در فایل می‌نویسد و اپ دفعه‌ی بعد آن را (بدون اطلاعات شخصی) گزارش می‌کند. */
object CrashStore {
    fun install(ctx: Context) {
        val old = Thread.getDefaultUncaughtExceptionHandler()
        val f = File(ctx.filesDir, "crash.txt")
        Thread.setDefaultUncaughtExceptionHandler { t, e ->
            try { f.writeText((e.toString() + "\n" + e.stackTrace.take(8).joinToString("\n")).take(1800)) } catch (_: Exception) {}
            old?.uncaughtException(t, e)
        }
    }
    fun take(ctx: Context): String {
        val f = File(ctx.filesDir, "crash.txt")
        if (!f.exists()) return ""
        val s = try { f.readText() } catch (_: Exception) { "" }
        f.delete(); return s
    }
}

/** کنترل تلویزیون از گوشی: صفحه‌ی ساده روی شبکه‌ی خانه، با کد ۴ رقمی. */
class RemoteServer(private val ctx: Context, private val send: (String) -> Unit) : NanoHTTPD(8765) {
    val code: String = (1000 + java.security.SecureRandom().nextInt(9000)).toString()
    private var fails = 0
    private var lockUntil = 0L

    override fun serve(s: IHTTPSession): Response {
        if (s.uri == "/cmd" && s.method == Method.POST) {
            val now = System.currentTimeMillis()
            if (now < lockUntil) return newFixedLengthResponse(Response.Status.TOO_MANY_REQUESTS, "text/plain", "wait")
            val m = HashMap<String, String>()
            try { s.parseBody(m) } catch (_: Exception) {}
            val p = s.parameters
            if (p["code"]?.firstOrNull() != code) {
                if (++fails >= 5) { fails = 0; lockUntil = now + 60000 }
                return newFixedLengthResponse(Response.Status.FORBIDDEN, "text/plain", "bad code")
            }
            val c = p["c"]?.firstOrNull() ?: ""
            val am = ctx.getSystemService(Context.AUDIO_SERVICE) as AudioManager
            when (c) {
                "vol+" -> am.adjustStreamVolume(AudioManager.STREAM_MUSIC, AudioManager.ADJUST_RAISE, AudioManager.FLAG_SHOW_UI)
                "vol-" -> am.adjustStreamVolume(AudioManager.STREAM_MUSIC, AudioManager.ADJUST_LOWER, AudioManager.FLAG_SHOW_UI)
                "mute" -> am.adjustStreamVolume(AudioManager.STREAM_MUSIC, AudioManager.ADJUST_TOGGLE_MUTE, AudioManager.FLAG_SHOW_UI)
                "up", "down", "rw", "ff", "pp" -> send("k:" + c)
                else -> if (c.startsWith("t:")) send(c.take(100))
            }
            return newFixedLengthResponse("ok")
        }
        return newFixedLengthResponse(Response.Status.OK, "text/html; charset=utf-8", PAGE)
    }

    companion object {
        fun ip(): String {
            try {
                for (n in NetworkInterface.getNetworkInterfaces()) for (a in n.inetAddresses)
                    if (!a.isLoopbackAddress && a.hostAddress?.contains(':') == false) return a.hostAddress ?: ""
            } catch (_: Exception) {}
            return ""
        }
        const val PAGE = """<!doctype html><html lang="fa" dir="rtl"><meta charset="utf-8"><meta name="viewport" content="width=device-width,initial-scale=1"><title>JavidTv Remote</title>
<style>body{font-family:sans-serif;background:#0b0d12;color:#eef;margin:0;padding:16px;text-align:center}button,input{font:inherit;font-size:22px;margin:6px;padding:16px;border-radius:14px;border:0;background:#1d2230;color:#eef;min-width:30%}input{width:80%}.g{background:#4c3fd0}</style>
<h3>📺 کنترل JavidTv</h3><input id="c" inputmode="numeric" maxlength="4" placeholder="کد روی تلویزیون"><br>
<button class="g" onclick="s('up')">▲ بعدی</button><button class="g" onclick="s('down')">▼ قبلی</button><br>
<button onclick="s('rw')">⏪</button><button onclick="s('pp')">⏯</button><button onclick="s('ff')">🔴 زنده</button><br>
<button onclick="s('vol-')">🔉</button><button onclick="s('mute')">🔇</button><button onclick="s('vol+')">🔊</button><br>
<input id="t" placeholder="اسم کانال یا فرمان"><button onclick="s('t:'+document.getElementById('t').value)">برو</button>
<script>function s(c){fetch('/cmd',{method:'POST',headers:{'Content-Type':'application/x-www-form-urlencoded'},body:'c='+encodeURIComponent(c)+'&code='+encodeURIComponent(document.getElementById('c').value)}).then(r=>{if(!r.ok)alert(r.status==403?'کد اشتباه است':'کمی صبر کن')})}</script></html>"""
    }
}

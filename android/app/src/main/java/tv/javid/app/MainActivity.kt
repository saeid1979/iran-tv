package tv.javid.app

import android.annotation.SuppressLint
import android.app.Activity
import android.app.PictureInPictureParams
import android.content.res.Configuration
import android.os.Build
import android.util.Rational
import android.speech.RecognitionListener
import android.speech.RecognizerIntent
import android.speech.SpeechRecognizer
import android.content.pm.PackageManager
import android.app.UiModeManager
import android.view.KeyEvent
import androidx.mediarouter.app.MediaRouteChooserDialog
import androidx.mediarouter.media.MediaRouteSelector
import com.google.android.gms.cast.CastMediaControlIntent
import com.google.android.gms.cast.MediaInfo
import com.google.android.gms.cast.MediaLoadRequestData
import com.google.android.gms.cast.MediaMetadata
import com.google.android.gms.cast.framework.CastContext
import com.google.android.gms.cast.framework.CastSession
import com.google.android.gms.cast.framework.SessionManagerListener
import android.content.Intent
import android.net.Uri
import android.os.Bundle
import android.view.View
import android.view.ViewGroup
import android.view.WindowManager
import android.webkit.JavascriptInterface
import android.webkit.ValueCallback
import android.webkit.WebChromeClient
import android.webkit.WebResourceRequest
import android.webkit.WebResourceResponse
import android.webkit.WebSettings
import android.webkit.WebView
import android.webkit.WebViewClient
import androidx.webkit.WebViewAssetLoader
import org.json.JSONObject
import java.io.File

class MainActivity : Activity() {
    lateinit var web: WebView
    private var recognizer: SpeechRecognizer? = null
    private var pendingLang = "fa-IR"
    private var lan: LanProxy? = null
    private var castPending: Array<String>? = null
    private var castCtx: CastContext? = null
    private val castListener = object : SessionManagerListener<CastSession> {
        override fun onSessionStarted(s: CastSession, id: String) { castLoad(s) }
        override fun onSessionResumed(s: CastSession, wasSuspended: Boolean) { castLoad(s) }
        override fun onSessionEnded(s: CastSession, e: Int) { castEnded() }
        override fun onSessionStarting(s: CastSession) {}
        override fun onSessionStartFailed(s: CastSession, e: Int) { jsCast(false) }
        override fun onSessionEnding(s: CastSession) {}
        override fun onSessionResuming(s: CastSession, id: String) {}
        override fun onSessionResumeFailed(s: CastSession, e: Int) {}
        override fun onSessionSuspended(s: CastSession, r: Int) {}
    }
    private var customView: View? = null
    private var customCb: WebChromeClient.CustomViewCallback? = null
    private var fileCb: ValueCallback<Array<Uri>>? = null
    private var isPlaying = false
    var remote: RemoteServer? = null

    @Volatile var pendingLaunch: String = ""

    private fun grabLaunch(intent: Intent?) {
        val ch = intent?.getStringExtra("alarmCh") ?: return
        if (ch.isNotEmpty()) { pendingLaunch = ch; intent.removeExtra("alarmCh") }
    }

    private fun pushLaunch() {
        if (pendingLaunch.isEmpty()) return
        web.post { web.evaluateJavascript("window.__launchPoll&&window.__launchPoll()", null) }
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        grabLaunch(intent); pushLaunch()
    }

    @SuppressLint("SetJavaScriptEnabled")
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        CrashStore.install(applicationContext)
        grabLaunch(intent)
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        web = WebView(this)
        setContentView(web)

        val loader = WebViewAssetLoader.Builder()
            .setDomain(ProxyHandler.HOST)
            .addPathHandler("/assets/", WebViewAssetLoader.AssetsPathHandler(this))
            .build()

        val s = web.settings
        s.javaScriptEnabled = true
        s.domStorageEnabled = true
        s.mediaPlaybackRequiresUserGesture = false
        s.mixedContentMode = WebSettings.MIXED_CONTENT_COMPATIBILITY_MODE
        s.userAgentString = s.userAgentString + " JavidTvApp/1"

        License.init(applicationContext)
        SubEngine.dir = File(filesDir, "vosk")
        SubEngine.cache = cacheDir
        SubEngine.emit = { json ->
            web.post { web.evaluateJavascript("window.__subEvt(" + JSONObject.quote(json) + ")", null) }
        }
        instance = this
        PlayService.onStopRequested = {
            web.post { web.evaluateJavascript("(function(){var v=document.querySelector('video');if(v)v.pause()})()", null) }
        }
        if (Build.VERSION.SDK_INT >= 33) {
            requestPermissions(arrayOf(android.Manifest.permission.POST_NOTIFICATIONS), 2)
        }
        web.addJavascriptInterface(SubBridge(), "JavidAndroid")

        web.webViewClient = object : WebViewClient() {
            override fun shouldInterceptRequest(view: WebView, request: WebResourceRequest): WebResourceResponse? {
                val u = request.url
                if (u.host == ProxyHandler.HOST && (u.path ?: "").startsWith("/p")) {
                    return ProxyHandler.handle(request)
                }
                return loader.shouldInterceptRequest(u)
            }

            override fun shouldOverrideUrlLoading(view: WebView, request: WebResourceRequest): Boolean {
                if (request.url.host == ProxyHandler.HOST) return false
                try {
                    startActivity(Intent(Intent.ACTION_VIEW, request.url))
                } catch (_: Exception) {
                }
                return true
            }
        }

        web.webChromeClient = object : WebChromeClient() {
            override fun onJsAlert(v: WebView?, url: String?, message: String?, r: android.webkit.JsResult): Boolean {
                android.app.AlertDialog.Builder(this@MainActivity).setMessage(message).setCancelable(false)
                    .setPositiveButton("OK") { _, _ -> r.confirm() }.show()
                return true
            }
            override fun onJsConfirm(v: WebView?, url: String?, message: String?, r: android.webkit.JsResult): Boolean {
                android.app.AlertDialog.Builder(this@MainActivity).setMessage(message).setCancelable(false)
                    .setPositiveButton("OK") { _, _ -> r.confirm() }
                    .setNegativeButton("✖") { _, _ -> r.cancel() }.show()
                return true
            }
            override fun onJsPrompt(v: WebView?, url: String?, message: String?, def: String?, r: android.webkit.JsPromptResult): Boolean {
                val et = android.widget.EditText(this@MainActivity); et.setText(def ?: "")
                android.app.AlertDialog.Builder(this@MainActivity).setMessage(message).setView(et).setCancelable(false)
                    .setPositiveButton("OK") { _, _ -> r.confirm(et.text.toString()) }
                    .setNegativeButton("✖") { _, _ -> r.cancel() }.show()
                return true
            }
            override fun onShowCustomView(view: View, callback: CustomViewCallback) {
                if (customView != null) {
                    callback.onCustomViewHidden()
                    return
                }
                customView = view
                customCb = callback
                (window.decorView as ViewGroup).addView(
                    view, ViewGroup.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT)
                )
                web.visibility = View.GONE
                @Suppress("DEPRECATION")
                window.decorView.systemUiVisibility = View.SYSTEM_UI_FLAG_FULLSCREEN or
                    View.SYSTEM_UI_FLAG_HIDE_NAVIGATION or View.SYSTEM_UI_FLAG_IMMERSIVE_STICKY or
                    View.SYSTEM_UI_FLAG_LAYOUT_STABLE
            }

            override fun onHideCustomView() {
                hideCustom()
            }

            override fun onShowFileChooser(
                w: WebView, cb: ValueCallback<Array<Uri>>, params: FileChooserParams
            ): Boolean {
                fileCb?.onReceiveValue(null)
                fileCb = cb
                val i = Intent(Intent.ACTION_GET_CONTENT).apply {
                    addCategory(Intent.CATEGORY_OPENABLE)
                    type = "*/*"
                }
                try {
                    @Suppress("DEPRECATION")
                    startActivityForResult(Intent.createChooser(i, "M3U"), 1)
                } catch (_: Exception) {
                    fileCb = null
                    return false
                }
                return true
            }
        }

        web.loadUrl("https://${ProxyHandler.HOST}/assets/index.html")
    }

    private fun hideCustom() {
        val v = customView ?: return
        (window.decorView as ViewGroup).removeView(v)
        customView = null
        web.visibility = View.VISIBLE
        @Suppress("DEPRECATION")
        window.decorView.systemUiVisibility = View.SYSTEM_UI_FLAG_VISIBLE
        customCb?.onCustomViewHidden()
        customCb = null
    }

    @Deprecated("Deprecated in Java")
    override fun onActivityResult(requestCode: Int, resultCode: Int, data: Intent?) {
        super.onActivityResult(requestCode, resultCode, data)
        if (requestCode == 1) {
            fileCb?.onReceiveValue(WebChromeClient.FileChooserParams.parseResult(resultCode, data))
            fileCb = null
        }
    }

    private fun jsCast(on: Boolean) {
        web.post { web.evaluateJavascript("window.__castState&&window.__castState(" + on + ")", null) }
    }

    private fun castEnded() {
        try { lan?.stop() } catch (_: Exception) {}
        lan = null
        jsCast(false)
    }

    private fun castLoad(s: CastSession) {
        val p = castPending ?: return
        castPending = null
        try {
            var l = lan
            if (l == null) { l = LanProxy(0); l.start(); lan = l }
            val meta = MediaMetadata(MediaMetadata.MEDIA_TYPE_GENERIC)
            meta.putString(MediaMetadata.KEY_TITLE, p[3])
            val info = MediaInfo.Builder(l.urlFor(p[0], p[1], p[2]))
                .setStreamType(MediaInfo.STREAM_TYPE_LIVE)
                .setContentType("application/x-mpegURL")
                .setMetadata(meta).build()
            s.remoteMediaClient?.load(MediaLoadRequestData.Builder().setMediaInfo(info).setAutoplay(true).build())
            jsCast(true)
        } catch (e: Exception) {
            jsCast(false)
        }
    }

    fun castStart(url: String, ref: String, ua: String, title: String) {
        try {
            val ctx = castCtx ?: CastContext.getSharedInstance(this).also {
                castCtx = it
                it.sessionManager.addSessionManagerListener(castListener, CastSession::class.java)
            }
            castPending = arrayOf(url, ref, ua, title)
            val cur = ctx.sessionManager.currentCastSession
            if (cur != null && cur.isConnected) { castLoad(cur); return }
            val sel = MediaRouteSelector.Builder()
                .addControlCategory(CastMediaControlIntent.categoryForCast(CastMediaControlIntent.DEFAULT_MEDIA_RECEIVER_APPLICATION_ID))
                .build()
            val d = MediaRouteChooserDialog(this)
            d.routeSelector = sel
            d.show()
        } catch (e: Exception) {
            jsCast(false)
            web.post { web.evaluateJavascript("window.__castErr&&window.__castErr()", null) }
        }
    }

    fun castStop() {
        try { castCtx?.sessionManager?.endCurrentSession(true) } catch (_: Exception) {}
        castEnded()
    }

    fun isTv(): Boolean {
        val um = getSystemService(UI_MODE_SERVICE) as? UiModeManager
        return um?.currentModeType == Configuration.UI_MODE_TYPE_TELEVISION ||
            packageManager.hasSystemFeature("android.software.leanback") ||
            packageManager.hasSystemFeature("amazon.hardware.fire_tv")
    }

    override fun dispatchKeyEvent(e: KeyEvent): Boolean {
        if (e.action == KeyEvent.ACTION_DOWN) {
            val k = when (e.keyCode) {
                KeyEvent.KEYCODE_CHANNEL_UP, KeyEvent.KEYCODE_MEDIA_NEXT -> "up"
                KeyEvent.KEYCODE_CHANNEL_DOWN, KeyEvent.KEYCODE_MEDIA_PREVIOUS -> "down"
                KeyEvent.KEYCODE_MEDIA_REWIND -> "rw"
                KeyEvent.KEYCODE_MEDIA_FAST_FORWARD -> "ff"
                KeyEvent.KEYCODE_MEDIA_PLAY_PAUSE, KeyEvent.KEYCODE_MEDIA_PLAY, KeyEvent.KEYCODE_MEDIA_PAUSE -> "pp"
                KeyEvent.KEYCODE_PROG_RED -> "red"
                else -> null
            }
            if (k != null) {
                web.post { web.evaluateJavascript("window.__key&&window.__key('" + k + "')", null) }
                return true
            }
        }
        return super.dispatchKeyEvent(e)
    }

    @Deprecated("Deprecated in Java")
    override fun onBackPressed() {
        if (customView != null) { hideCustom(); return }
        web.evaluateJavascript("(window.__back&&window.__back())===true") { r ->
            if (r != "true") super@MainActivity.onBackPressed()
        }
    }

    /** از صفحه صدا زده می‌شود: شروع/توقف پخش. */
    fun setPlaying(on: Boolean, title: String) {
        isPlaying = on
        val i = Intent(this, PlayService::class.java).putExtra("title", title)
        try {
            if (on) {
                if (Build.VERSION.SDK_INT >= 26) startForegroundService(i) else startService(i)
            } else {
                stopService(Intent(this, PlayService::class.java))
            }
        } catch (_: Exception) {
        }
    }

    private fun enterPip() {
        if (Build.VERSION.SDK_INT >= 26 && isPlaying) {
            try {
                enterPictureInPictureMode(
                    PictureInPictureParams.Builder().setAspectRatio(Rational(16, 9)).build()
                )
            } catch (_: Exception) {
            }
        }
    }

    // دکمه‌ی خانه: اگر چیزی پخش می‌شود، به تصویر در تصویر برو
    fun voiceStart(lang: String) {
        pendingLang = lang
        if (checkSelfPermission(android.Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED) {
            requestPermissions(arrayOf(android.Manifest.permission.RECORD_AUDIO), 3)
            return
        }
        if (!SpeechRecognizer.isRecognitionAvailable(this)) { jsVoiceErr("unavailable"); return }
        recognizer?.destroy()
        val r = SpeechRecognizer.createSpeechRecognizer(this)
        recognizer = r
        r.setRecognitionListener(object : RecognitionListener {
            override fun onResults(b: Bundle?) {
                val t = b?.getStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION)?.firstOrNull() ?: ""
                web.post { web.evaluateJavascript("window.__voice&&window.__voice(" + JSONObject.quote(t) + ")", null) }
            }
            override fun onError(e: Int) { jsVoiceErr(e.toString()) }
            override fun onReadyForSpeech(p: Bundle?) { web.post { web.evaluateJavascript("window.__voiceReady&&window.__voiceReady()", null) } }
            override fun onBeginningOfSpeech() {}
            override fun onRmsChanged(v: Float) {}
            override fun onBufferReceived(b: ByteArray?) {}
            override fun onEndOfSpeech() {}
            override fun onPartialResults(b: Bundle?) {}
            override fun onEvent(t: Int, b: Bundle?) {}
        })
        val i = Intent(RecognizerIntent.ACTION_RECOGNIZE_SPEECH)
        i.putExtra(RecognizerIntent.EXTRA_LANGUAGE_MODEL, RecognizerIntent.LANGUAGE_MODEL_FREE_FORM)
        i.putExtra(RecognizerIntent.EXTRA_LANGUAGE, lang)
        i.putExtra(RecognizerIntent.EXTRA_MAX_RESULTS, 1)
        r.startListening(i)
    }

    private fun jsVoiceErr(c: String) {
        web.post { web.evaluateJavascript("window.__voiceErr&&window.__voiceErr(" + JSONObject.quote(c) + ")", null) }
    }

    override fun onRequestPermissionsResult(code: Int, perms: Array<out String>, res: IntArray) {
        super.onRequestPermissionsResult(code, perms, res)
        if (code == 3) {
            if (res.isNotEmpty() && res[0] == PackageManager.PERMISSION_GRANTED) voiceStart(pendingLang)
            else jsVoiceErr("denied")
        }
    }

    override fun onUserLeaveHint() {
        super.onUserLeaveHint()
        enterPip()
    }

    override fun onPictureInPictureModeChanged(inPip: Boolean, cfg: Configuration) {
        super.onPictureInPictureModeChanged(inPip, cfg)
        web.evaluateJavascript("window.__pip&&window.__pip(" + inPip + ")", null)
    }

    override fun onPause() {
        // وقتی در حال پخشیم، وب‌ویو را نخوابان تا صدا/تصویر در پس‌زمینه ادامه پیدا کند
        if (!isPlaying) web.onPause()
        super.onPause()
    }

    override fun onResume() {
        pushLaunch()
        super.onResume()
        web.onResume()
    }

    override fun onDestroy() {
        if (instance === this) instance = null
        PlayService.onStopRequested = null
        stopService(Intent(this, PlayService::class.java))
        super.onDestroy()
    }

    companion object {
        var instance: MainActivity? = null
    }
}

/** پل جاوااسکریپت ← اپ برای زیرنویس (فقط از صفحه‌ی خود اپ فراخوانی می‌شود). */
class SubBridge {
    @JavascriptInterface
    fun modelsReady(lang: String): Boolean = SubEngine.ready(lang)

    @JavascriptInterface
    fun start(lang: String) { SubEngine.start(lang) }

    @JavascriptInterface
    fun setCloud(on: Boolean) { SubEngine.cloud = on }

    @JavascriptInterface
    fun stop() { SubEngine.stop() }

    @JavascriptInterface
    fun licenseRequired(): Boolean = License.required()

    @JavascriptInterface
    fun licenseOk(): Boolean = License.ok()

    @JavascriptInterface
    fun deviceId(): String = License.deviceId()

    @JavascriptInterface
    fun deviceName(): String = License.deviceName()

    @JavascriptInterface
    fun setToken(t: String): Boolean = License.setToken(t)

    @JavascriptInterface
    fun clearToken() { License.clear() }

    private var tts: android.speech.tts.TextToSpeech? = null
    private var ttsOk = false
    private var pendText = ""
    private var pendTag = ""

    private fun ttsSpeak(a: MainActivity, text: String, tag: String) {
        val t = tts ?: return
        val loc = java.util.Locale.forLanguageTag(tag.ifEmpty { "en-US" })
        val r = t.setLanguage(loc)
        if (r == android.speech.tts.TextToSpeech.LANG_MISSING_DATA || r == android.speech.tts.TextToSpeech.LANG_NOT_SUPPORTED) {
            a.web.post { a.web.evaluateJavascript("window.__ttsErr&&window.__ttsErr(" + JSONObject.quote(tag) + ")", null) }
            return
        }
        try {
            val vs = t.voices?.filter { it.locale.language == loc.language && !it.features.contains("notInstalled") } ?: emptyList()
            val best = vs.maxWithOrNull(compareBy({ if (it.locale.country == loc.country) 1 else 0 }, { it.quality }, { if (it.isNetworkConnectionRequired) 1 else 0 }))
            if (best != null) t.setVoice(best)
        } catch (e: Exception) { }
        t.setSpeechRate(0.9f)
        t.speak(text, android.speech.tts.TextToSpeech.QUEUE_FLUSH, null, "jv")
    }

    /** تلفظ با موتور TTS اندروید (speechSynthesis در WebView کار نمی‌کند). */
    @JavascriptInterface
    fun speak(text: String, tag: String): String {
        val a = MainActivity.instance ?: return "no"
        a.runOnUiThread {
            try {
                if (tts == null) {
                    pendText = text; pendTag = tag
                    tts = android.speech.tts.TextToSpeech(a.applicationContext) { st ->
                        ttsOk = st == android.speech.tts.TextToSpeech.SUCCESS
                        if (ttsOk) a.runOnUiThread { ttsSpeak(a, pendText, pendTag) }
                        else { tts = null; a.web.post { a.web.evaluateJavascript("window.__ttsErr&&window.__ttsErr('init')", null) } }
                    }
                } else if (ttsOk) ttsSpeak(a, text, tag)
            } catch (e: Exception) { a.web.post { a.web.evaluateJavascript("window.__ttsErr&&window.__ttsErr('init')", null) } }
        }
        return "ok"
    }

    @JavascriptInterface
    fun appVersion(): String {
        val a = MainActivity.instance ?: return ""
        return try { a.packageManager.getPackageInfo(a.packageName, 0).versionName ?: "" } catch (e: Exception) { "" }
    }

    @JavascriptInterface
    fun voiceStart(lang: String) {
        val a = MainActivity.instance ?: return
        a.runOnUiThread { a.voiceStart(lang) }
    }

    @JavascriptInterface
    fun castStart(url: String, ref: String, ua: String, title: String) {
        val a = MainActivity.instance ?: return
        a.runOnUiThread { a.castStart(url, ref, ua, title) }
    }

    @JavascriptInterface
    fun castStop() {
        val a = MainActivity.instance ?: return
        a.runOnUiThread { a.castStop() }
    }

    @JavascriptInterface
    fun isTv(): Boolean = MainActivity.instance?.isTv() ?: false

    @JavascriptInterface
    fun installApk(url: String) {
        val a = MainActivity.instance ?: return
        Updater.start(a, url,
            { p -> a.web.post { a.web.evaluateJavascript("window.__updProg&&window.__updProg(" + p + ")", null) } },
            { m -> a.web.post { a.web.evaluateJavascript("window.__updDone&&window.__updDone(" + JSONObject.quote(m) + ")", null) } })
    }

    @JavascriptInterface
    fun setAlarm(atMs: Double, name: String, ch: String): String {
        val a = MainActivity.instance ?: return "no-activity"
        return try { AlarmReceiver.set(a, atMs.toLong(), name, ch); "" } catch (e: Throwable) { e.toString().take(160) }
    }

    /** وضعیت آلارم برای عیب‌یابی: اعلان‌ها روشن؟ آلارم ثبت شده؟ صرفه‌جویی باتری؟ */
    @JavascriptInterface
    fun alarmDiag(): String {
        val a = MainActivity.instance ?: return "{}"
        val am = a.getSystemService(android.content.Context.ALARM_SERVICE) as android.app.AlarmManager
        val pm = a.getSystemService(android.content.Context.POWER_SERVICE) as android.os.PowerManager
        val o = JSONObject()
        o.put("notif", androidx.core.app.NotificationManagerCompat.from(a).areNotificationsEnabled())
        o.put("next", am.nextAlarmClock?.triggerTime ?: 0L)
        o.put("batteryFree", pm.isIgnoringBatteryOptimizations(a.packageName))
        return o.toString()
    }

    @JavascriptInterface
    fun openNotifSettings() {
        val a = MainActivity.instance ?: return
        a.runOnUiThread { a.startActivity(Intent(android.provider.Settings.ACTION_APP_NOTIFICATION_SETTINGS).putExtra(android.provider.Settings.EXTRA_APP_PACKAGE, a.packageName)) }
    }

    @JavascriptInterface
    fun openBatterySettings() {
        val a = MainActivity.instance ?: return
        a.runOnUiThread { a.startActivity(Intent(android.provider.Settings.ACTION_IGNORE_BATTERY_OPTIMIZATION_SETTINGS)) }
    }

    @JavascriptInterface
    fun cancelAlarm() { val a = MainActivity.instance ?: return; AlarmReceiver.cancel(a) }

    @JavascriptInterface
    fun takeCrash(): String { val a = MainActivity.instance ?: return ""; return CrashStore.take(a) }

    /** روشن/خاموش کردن کنترل از گوشی؛ برمی‌گرداند «آدرس|کد» یا خالی. */
    @JavascriptInterface
    fun remoteToggle(): String {
        val a = MainActivity.instance ?: return ""
        if (a.remote != null) { a.remote?.stop(); a.remote = null; return "" }
        return try {
            val r = RemoteServer(a) { cmd -> a.web.post {
                if (cmd.startsWith("k:")) a.web.evaluateJavascript("window.__key&&window.__key('" + cmd.substring(2) + "')", null)
                else a.web.evaluateJavascript("runCommand(" + JSONObject.quote(cmd.substring(2)) + ")", null) } }
            r.start(); a.remote = r
            "http://" + RemoteServer.ip() + ":8765|" + r.code
        } catch (e: Exception) { "" }
    }

    @JavascriptInterface
    fun setTarget(t: String) { if (t in listOf("fa", "en", "es", "tr", "az")) SubEngine.target = t }

    @JavascriptInterface
    fun getBrightness(): Float {
        val a = MainActivity.instance ?: return 0.5f
        val b = a.window.attributes.screenBrightness
        return if (b < 0) 0.5f else b
    }

    @JavascriptInterface
    fun setBrightness(v: Float) {
        val a = MainActivity.instance ?: return
        a.runOnUiThread {
            val lp = a.window.attributes
            lp.screenBrightness = v.coerceIn(0.02f, 1f)
            a.window.attributes = lp
        }
    }

    @JavascriptInterface
    fun playing(on: Boolean, title: String) {
        val a = MainActivity.instance ?: return
        a.runOnUiThread { a.setPlaying(on, title) }
    }
}

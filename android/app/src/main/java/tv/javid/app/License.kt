package tv.javid.app

import android.content.Context
import android.content.SharedPreferences
import android.os.Build
import java.util.UUID

/** وضعیت مجوز روی دستگاه. بدون توکن معتبر، پراکسی داخل اپ هیچ استریمی نمی‌دهد. */
object License {
    private lateinit var prefs: SharedPreferences
    @Volatile private var token: String = ""
    @Volatile private var validUntil: Long = 0
    private var device: String = ""

    fun init(ctx: Context) {
        prefs = ctx.getSharedPreferences("license", Context.MODE_PRIVATE)
        device = prefs.getString("device", null) ?: ("jv-" + UUID.randomUUID().toString().replace("-", "")).also {
            prefs.edit().putString("device", it).apply()
        }
        token = prefs.getString("token", "") ?: ""
        recheck()
    }

    fun required() = LicenseConfig.PUBKEY.isNotEmpty()
    fun deviceId() = device
    fun tokenValue() = token
    fun deviceName(): String = (Build.MANUFACTURER + " " + Build.MODEL).take(40)

    private fun recheck() {
        validUntil = LicenseVerifier.verify(token, LicenseConfig.PUBKEY, device, System.currentTimeMillis())
    }

    fun ok(): Boolean = !required() || System.currentTimeMillis() < validUntil

    fun setToken(t: String): Boolean {
        val e = LicenseVerifier.verify(t, LicenseConfig.PUBKEY, device, System.currentTimeMillis())
        if (e <= 0) return false
        token = t
        validUntil = e
        prefs.edit().putString("token", t).apply()
        return true
    }

    fun clear() {
        token = ""
        validUntil = 0
        prefs.edit().remove("token").apply()
    }
}

package com.mteama.laserguide

import android.annotation.SuppressLint
import android.content.Context
import android.os.Build
import android.provider.Settings
import org.json.JSONObject
import java.io.File
import java.security.MessageDigest
import javax.crypto.Mac
import javax.crypto.spec.SecretKeySpec

/**
 * Offline HMAC-SHA256 license system — exact port of serial_system.py
 */
object SerialSystem {
    private const val SECRET_KEY = "xK9mP2vL7nQ4wR8tY3uJ6aB1cD5eF0gH_laser_2025_secret"
    private const val LICENSE_FILE = "license.json"

    @SuppressLint("HardwareIds")
    fun getHwid(context: Context): String {
        val androidId = Settings.Secure.getString(
            context.contentResolver,
            Settings.Secure.ANDROID_ID
        ) ?: "unknown_android_id"
        val raw = "android_id:$androidId|brand:${Build.BRAND}|model:${Build.MODEL}"
        val md = MessageDigest.getInstance("SHA-256")
        val digest = md.digest(raw.toByteArray(Charsets.UTF_8))
        return digest.joinToString("") { "%02x".format(it) }.take(32)
    }

    fun generateSerial(hwid: String): String {
        val mac = Mac.getInstance("HmacSHA256")
        mac.init(SecretKeySpec(SECRET_KEY.toByteArray(Charsets.UTF_8), "HmacSHA256"))
        val digest = mac.doFinal(hwid.toByteArray(Charsets.UTF_8))
            .joinToString("") { "%02X".format(it) }
        val s = digest.take(20)
        return (0 until 20 step 4).joinToString("-") { s.substring(it, it + 4) }
    }

    fun verifySerial(context: Context, serial: String?): Boolean {
        val clean = (serial ?: "").replace("-", "").replace(" ", "").uppercase()
        if (clean.length != 20) return false
        val expected = generateSerial(getHwid(context)).replace("-", "")
        return MessageDigest.isEqual(
            clean.toByteArray(Charsets.UTF_8),
            expected.toByteArray(Charsets.UTF_8)
        )
    }

    fun saveSerial(context: Context, serial: String) {
        val file = File(context.filesDir, LICENSE_FILE)
        val obj = JSONObject().apply {
            put("serial", serial)
            put("hwid", getHwid(context))
        }
        file.writeText(obj.toString(), Charsets.UTF_8)
    }

    fun checkStartup(context: Context): Boolean {
        val file = File(context.filesDir, LICENSE_FILE)
        if (!file.exists()) return false
        return try {
            val obj = JSONObject(file.readText(Charsets.UTF_8))
            verifySerial(context, obj.optString("serial", ""))
        } catch (_: Exception) {
            false
        }
    }

    fun sha256Hex(text: String): String {
        val md = MessageDigest.getInstance("SHA-256")
        return md.digest(text.toByteArray(Charsets.UTF_8))
            .joinToString("") { "%02x".format(it) }
    }
}

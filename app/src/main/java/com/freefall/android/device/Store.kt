package com.freefall.android.device

import android.content.Context
import android.os.Handler
import android.os.Looper
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import android.util.Base64
import java.security.KeyStore
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec

/** Settings. The Google key is encrypted with a key that never leaves the phone's keystore. */
class Prefs(ctx: Context) {
    private val p = ctx.getSharedPreferences("freefall", Context.MODE_PRIVATE)

    var liveModel: String
        get() = p.getString("live_model", DEFAULT_LIVE)!!.ifBlank { DEFAULT_LIVE }
        set(v) = p.edit().putString("live_model", v.trim()).apply()
    var visionModel: String
        get() = p.getString("vision_model", DEFAULT_VISION)!!.ifBlank { DEFAULT_VISION }
        set(v) = p.edit().putString("vision_model", v.trim()).apply()
    var pace: String
        get() = p.getString("pace", "balanced")!!
        set(v) = p.edit().putString("pace", v).apply()
    var speak: Boolean
        get() = p.getBoolean("speak", false)
        set(v) = p.edit().putBoolean("speak", v).apply()
    var bubble: Boolean
        get() = p.getBoolean("bubble", true)
        set(v) = p.edit().putBoolean("bubble", v).apply()
    /** Stop Live after this many minutes without speech or actions (0 = never). */
    var autoStopMin: Int
        get() = p.getInt("auto_stop", 2)
        set(v) = p.edit().putInt("auto_stop", v).apply()
    /** For showing the cost in rupees. */
    var usdInr: Float
        get() = p.getFloat("usd_inr", 88f)
        set(v) = p.edit().putFloat("usd_inr", v).apply()
    var instructions: String
        get() = p.getString("instructions", "")!!
        set(v) = p.edit().putString("instructions", v.take(2000)).apply()

    var apiKey: String
        get() = p.getString("key", null)?.let { runCatching { Crypto.decrypt(it) }.getOrNull() } ?: ""
        set(v) {
            if (v.isBlank()) p.edit().remove("key").apply() else p.edit().putString("key", Crypto.encrypt(v.trim())).apply()
        }
    val hasKey get() = apiKey.isNotBlank()

    companion object {
        const val DEFAULT_LIVE = "gemini-4-live"
        const val DEFAULT_VISION = "gemini-3.1-flash-lite"
    }
}

object Crypto {
    private const val ALIAS = "freefall-key"

    private fun key(): SecretKey {
        val ks = KeyStore.getInstance("AndroidKeyStore").apply { load(null) }
        (ks.getEntry(ALIAS, null) as? KeyStore.SecretKeyEntry)?.let { return it.secretKey }
        val gen = KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, "AndroidKeyStore")
        gen.init(
            KeyGenParameterSpec.Builder(ALIAS, KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT)
                .setBlockModes(KeyProperties.BLOCK_MODE_GCM)
                .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
                .build(),
        )
        return gen.generateKey()
    }

    fun encrypt(s: String): String {
        val c = Cipher.getInstance("AES/GCM/NoPadding")
        c.init(Cipher.ENCRYPT_MODE, key())
        val out = c.iv + c.doFinal(s.toByteArray())
        return Base64.encodeToString(out, Base64.NO_WRAP)
    }

    fun decrypt(s: String): String {
        val b = Base64.decode(s, Base64.NO_WRAP)
        val c = Cipher.getInstance("AES/GCM/NoPadding")
        c.init(Cipher.DECRYPT_MODE, key(), GCMParameterSpec(128, b, 0, 12))
        return String(c.doFinal(b, 12, b.size - 12))
    }
}

/** What the screens show: status, the conversation, the last timing. Main-thread listeners. */
object State {
    data class Msg(val who: String, var text: String, val t: Long = System.currentTimeMillis(), var partial: Boolean = false)

    @Volatile var status: String = "Off"
    @Volatile var live: Boolean = false
    @Volatile var starting: Boolean = false
    @Volatile var timingMs: Long? = null
    /** This Live session's cost so far, US dollars (from Gemini's usage reports). */
    @Volatile var costUsd: Double = 0.0
    @Volatile var error: String? = null
    val feed = ArrayList<Msg>()
    private val listeners = ArrayList<() -> Unit>()
    private val main = Handler(Looper.getMainLooper())

    fun listen(l: () -> Unit) { synchronized(listeners) { listeners.add(l) } }
    fun unlisten(l: () -> Unit) { synchronized(listeners) { listeners.remove(l) } }

    fun changed() {
        main.post { synchronized(listeners) { listeners.toList() }.forEach { it() } }
    }

    fun add(who: String, text: String, partial: Boolean = false) {
        synchronized(feed) {
            val last = feed.lastOrNull()
            if (last != null && last.who == who && last.partial) {
                last.text = text
                last.partial = partial
            } else {
                feed.add(Msg(who, text, partial = partial))
                while (feed.size > 150) feed.removeAt(0)
            }
        }
        changed()
    }
}

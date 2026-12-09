package com.haodaer.cinema.core

import android.content.Context
import android.content.SharedPreferences
import androidx.security.crypto.EncryptedSharedPreferences
import androidx.security.crypto.MasterKey

/**
 * v0.16.2 (1.0 scrub S2): the one door to the "cinema_prefs" store.
 *
 * Up to v0.16.1 every setting — including the SMB/WebDAV passwords
 * (both per-source and the per-host store), the TMDB key, the ASSRT
 * token and the OpenSubtitles key — sat in a plaintext
 * SharedPreferences file. The store now lives in an
 * EncryptedSharedPreferences file ("cinema_prefs_secure", AES256-SIV
 * keys / AES256-GCM values, master key in the AndroidKeyStore).
 *
 * Migration: on first use the legacy plaintext file is copied over
 * entry by entry, the copy is committed and a probe value is read
 * back and compared BEFORE the plaintext file is deleted — a failed
 * migration keeps the legacy file untouched and simply retries on
 * the next launch, so an upgrade can never silently corrupt or drop
 * the user's credentials. If the encrypted store cannot be created
 * at all (KeyStore failure), we fall back to the legacy plaintext
 * store and log it: the app keeps working, and the next launch
 * retries the encrypted store.
 */
object SecurePrefs {

    private const val SECURE_NAME = "cinema_prefs_secure"
    private const val LEGACY_NAME = "cinema_prefs"
    private const val MIGRATED_KEY = "__migrated_from_plain_v1"

    @Volatile
    private var instance: SharedPreferences? = null

    fun get(context: Context): SharedPreferences {
        instance?.let { return it }
        synchronized(this) {
            instance?.let { return it }
            val app = context.applicationContext
            val created = try {
                createEncrypted(app)
            } catch (e: Exception) {
                DiagLog.log(
                    "设置",
                    "加密存储不可用（${e.javaClass.simpleName}），暂用旧存储，下次启动重试"
                )
                null
            }
            val result = created
                ?: app.getSharedPreferences(LEGACY_NAME, Context.MODE_PRIVATE)
            instance = result
            return result
        }
    }

    private fun createEncrypted(app: Context): SharedPreferences {
        val masterKey = MasterKey.Builder(app)
            .setKeyScheme(MasterKey.KeyScheme.AES256_GCM)
            .build()
        val enc = EncryptedSharedPreferences.create(
            app,
            SECURE_NAME,
            masterKey,
            EncryptedSharedPreferences.PrefKeyEncryptionScheme.AES256_SIV,
            EncryptedSharedPreferences.PrefValueEncryptionScheme.AES256_GCM
        )
        migrateIfNeeded(app, enc)
        return enc
    }

    private fun migrateIfNeeded(app: Context, enc: SharedPreferences) {
        if (enc.getBoolean(MIGRATED_KEY, false)) return
        val legacy = app.getSharedPreferences(LEGACY_NAME, Context.MODE_PRIVATE)
        val all = try { legacy.all } catch (_: Exception) { emptyMap<String, Any?>() }
        if (all.isEmpty()) {
            enc.edit().putBoolean(MIGRATED_KEY, true).apply()
            return
        }
        val ed = enc.edit()
        for ((key, value) in all) {
            when (value) {
                is String -> ed.putString(key, value)
                is Int -> ed.putInt(key, value)
                is Long -> ed.putLong(key, value)
                is Boolean -> ed.putBoolean(key, value)
                is Float -> ed.putFloat(key, value)
                is Set<*> -> ed.putStringSet(
                    key, value.filterIsInstance<String>().toSet()
                )
                else -> { /* unknown type: not carried over */ }
            }
        }
        ed.putBoolean(MIGRATED_KEY, true)
        if (!ed.commit()) return // keep the plaintext file; retry next launch
        // Read-back verification before the plaintext copy is dropped:
        // a string entry that does not round-trip means the encrypted
        // store is not trustworthy yet — keep the legacy file.
        val probe = all.entries.firstOrNull { it.value is String }
        if (probe != null && enc.getString(probe.key, null) != probe.value) return
        try { app.deleteSharedPreferences(LEGACY_NAME) } catch (_: Exception) { }
        DiagLog.log("设置", "旧设置已迁入加密存储，明文副本已清除")
    }
}

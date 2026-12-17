package com.haodaer.cinema.core

import android.content.Context
import android.content.SharedPreferences
import androidx.security.crypto.EncryptedSharedPreferences
import androidx.security.crypto.MasterKey
import java.io.File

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
 * Migration order (bug-hunt 2026-12-17 S2/S3, TV D7): copy the
 * legacy plaintext entries, commit WITHOUT the migrated flag, read
 * every entry back and compare — only a passed probe earns the
 * flag, and only then is the plaintext file deleted. A failed probe
 * leaves flag unset + plaintext intact, so the next launch retries
 * instead of stranding a permanent plaintext copy behind a flag
 * that already says "done".
 *
 * Fallback: if the encrypted store cannot be created at all
 * (KeyStore failure) this process uses the legacy plaintext store
 * and stamps it with [PLAIN_DIRTY_KEY]. When the encrypted store
 * comes back on a later launch, a dirty-stamped plaintext file is
 * merged OVER the encrypted one (incremental migration of whatever
 * was written during the fallback) and then deleted — fallback
 * writes no longer vanish or roll back. An un-stamped leftover
 * (pre-fix probe/delete failure, or a pre-fix fallback) is merged
 * only for keys the encrypted store lacks, unless its file is
 * newer than the encrypted file (the pre-fix fallback shape), in
 * which case it wins; either way it is deleted afterwards so no
 * plaintext credential copy lingers.
 *
 * Every store handed out is wrapped in [SafePrefs]: a corrupted or
 * type-confused value (damaged file, hostile backup) reads as the
 * caller's default instead of throwing ClassCast/decrypt errors
 * into the first composition and crash-looping the app (C10).
 */
object SecurePrefs {

    private const val SECURE_NAME = "cinema_prefs_secure"
    private const val LEGACY_NAME = "cinema_prefs"
    private const val MIGRATED_KEY = "__migrated_from_plain_v1"

    /** Stamped into the plaintext store when a process falls back
     * to it, so the next encrypted launch knows those entries are
     * newer than the encrypted copy and must be merged over it. */
    private const val PLAIN_DIRTY_KEY = "__plain_fallback_dirty_v1"

    @Volatile
    private var instance: SharedPreferences? = null

    /** True while this process is on the plaintext fallback. The
     * settings UI should surface this; the log line alone is not a
     * user-visible warning (S3). */
    @Volatile
    var usingPlainFallback: Boolean = false
        private set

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
                    "加密存储不可用（${e.javaClass.simpleName}），暂用旧明文存储，" +
                        "本次写入会在加密存储恢复后自动迁入；下次启动重试"
                )
                null
            }
            val result = if (created != null) {
                created
            } else {
                usingPlainFallback = true
                val legacy = app.getSharedPreferences(LEGACY_NAME, Context.MODE_PRIVATE)
                // Mark the fallback so recovery merges these writes
                // over the encrypted store instead of dropping them.
                try {
                    legacy.edit().putBoolean(PLAIN_DIRTY_KEY, true).commit()
                } catch (_: Exception) { }
                legacy
            }
            val wrapped = SafePrefs(result)
            instance = wrapped
            return wrapped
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
        try {
            migrateIfNeeded(app, enc)
        } catch (e: Exception) {
            // A migration hiccup must not take the whole store down:
            // the encrypted store itself is usable, the plaintext
            // file stays for the next launch's retry.
            DiagLog.log("设置", "旧设置迁移未完成（${e.javaClass.simpleName}），下次启动重试")
        }
        return enc
    }

    private fun migrateIfNeeded(app: Context, enc: SharedPreferences) {
        val legacyFile = File(app.applicationInfo.dataDir, "shared_prefs/$LEGACY_NAME.xml")
        val legacy = app.getSharedPreferences(LEGACY_NAME, Context.MODE_PRIVATE)
        val all = try { legacy.all } catch (_: Exception) { emptyMap<String, Any?>() }
        val migrated = try {
            enc.getBoolean(MIGRATED_KEY, false)
        } catch (_: Exception) { false }

        if (all.isEmpty()) {
            if (!migrated) {
                enc.edit().putBoolean(MIGRATED_KEY, true).commit()
            }
            if (legacyFile.exists()) deleteLegacy(app)
            return
        }

        val dirty = all[PLAIN_DIRTY_KEY] == true
        val entries = all.filterKeys { it != PLAIN_DIRTY_KEY && it != MIGRATED_KEY }
        if (entries.isEmpty()) {
            // Only our own markers: nothing to carry over.
            if (!migrated) enc.edit().putBoolean(MIGRATED_KEY, true).commit()
            deleteLegacy(app)
            return
        }

        // Decide merge direction. Not yet migrated, or fallback-
        // stamped: plaintext is authoritative. Migrated + unstamped
        // leftover: it only wins when its file is newer than the
        // encrypted file (pre-fix fallback writes); otherwise it is
        // a stale pre-migration copy and only fills gaps.
        val plainWins = when {
            !migrated -> true
            dirty -> true
            else -> {
                val encFile = File(
                    app.applicationInfo.dataDir, "shared_prefs/$SECURE_NAME.xml"
                )
                legacyFile.lastModified() > encFile.lastModified()
            }
        }

        val ed = enc.edit()
        val written = HashSet<String>()
        for ((key, value) in entries) {
            if (!plainWins && enc.contains(key)) continue
            if (putValue(ed, key, value)) written += key
        }
        val copied = written.size
        // NOTE: no MIGRATED_KEY in this commit — the flag is earned
        // by the read-back probe below, never written ahead of it.
        if (!ed.commit()) return // keep the plaintext file; retry next launch

        if (!probe(enc, entries, written)) {
            DiagLog.log("设置", "旧设置迁入校验未通过，保留明文副本，下次启动重试")
            return
        }
        if (!enc.edit().putBoolean(MIGRATED_KEY, true).commit()) return
        deleteLegacy(app)
        DiagLog.log(
            "设置",
            if (migrated) "明文回退期间的设置已增量迁入加密存储，明文副本已清除（$copied 条）"
            else "旧设置已迁入加密存储，明文副本已清除（$copied 条）"
        )
    }

    /** Read-back verification: every entry we just wrote must come
     * back identical. In gap-fill mode only the keys that were
     * absent are checked (existing encrypted values legitimately
     * differ from the stale plaintext copy). */
    private fun probe(
        enc: SharedPreferences,
        entries: Map<String, Any?>,
        written: Set<String>
    ): Boolean {
        val back = try { enc.all } catch (_: Exception) { return false }
        for (key in written) {
            if (!valuesEqual(back[key], entries[key])) return false
        }
        return true
    }

    private fun valuesEqual(a: Any?, b: Any?): Boolean = when {
        a is Set<*> && b is Set<*> -> a == b
        a is Float && b is Float -> a == b
        else -> a == b
    }

    private fun putValue(
        ed: SharedPreferences.Editor, key: String, value: Any?
    ): Boolean = when (value) {
        is String -> { ed.putString(key, value); true }
        is Int -> { ed.putInt(key, value); true }
        is Long -> { ed.putLong(key, value); true }
        is Boolean -> { ed.putBoolean(key, value); true }
        is Float -> { ed.putFloat(key, value); true }
        is Set<*> -> {
            ed.putStringSet(key, value.filterIsInstance<String>().toSet()); true
        }
        else -> false // unknown type: not carried over
    }

    private fun deleteLegacy(app: Context) {
        try { app.deleteSharedPreferences(LEGACY_NAME) } catch (_: Exception) { }
    }

    /**
     * Defensive wrapper (C10): typed getters never throw. A value
     * of the wrong type or one that fails to decrypt reads as the
     * caller's default, so a single bad entry degrades one setting
     * instead of crash-looping every launch. Writes pass through.
     */
    private class SafePrefs(
        private val inner: SharedPreferences
    ) : SharedPreferences {

        private val warned = java.util.concurrent.atomic.AtomicBoolean(false)

        private fun warn(key: String, e: Exception) {
            if (warned.compareAndSet(false, true)) {
                DiagLog.log(
                    "设置",
                    "设置项 $key 读取失败（${e.javaClass.simpleName}），已按默认值处理"
                )
            }
        }

        override fun getAll(): MutableMap<String, *> = try {
            HashMap(inner.all)
        } catch (e: Exception) {
            warn("*", e)
            HashMap<String, Any?>()
        }

        override fun getString(key: String, defValue: String?): String? = try {
            inner.getString(key, defValue)
        } catch (e: Exception) { warn(key, e); defValue }

        override fun getStringSet(
            key: String, defValues: MutableSet<String>?
        ): MutableSet<String>? = try {
            inner.getStringSet(key, defValues)?.let { HashSet(it) }
        } catch (e: Exception) { warn(key, e); defValues }

        override fun getInt(key: String, defValue: Int): Int = try {
            inner.getInt(key, defValue)
        } catch (e: Exception) { warn(key, e); defValue }

        override fun getLong(key: String, defValue: Long): Long = try {
            inner.getLong(key, defValue)
        } catch (e: Exception) { warn(key, e); defValue }

        override fun getFloat(key: String, defValue: Float): Float = try {
            inner.getFloat(key, defValue)
        } catch (e: Exception) { warn(key, e); defValue }

        override fun getBoolean(key: String, defValue: Boolean): Boolean = try {
            inner.getBoolean(key, defValue)
        } catch (e: Exception) { warn(key, e); defValue }

        override fun contains(key: String): Boolean = try {
            inner.contains(key)
        } catch (e: Exception) { warn(key, e); false }

        override fun edit(): SharedPreferences.Editor = inner.edit()

        override fun registerOnSharedPreferenceChangeListener(
            listener: SharedPreferences.OnSharedPreferenceChangeListener?
        ) = inner.registerOnSharedPreferenceChangeListener(listener)

        override fun unregisterOnSharedPreferenceChangeListener(
            listener: SharedPreferences.OnSharedPreferenceChangeListener?
        ) = inner.unregisterOnSharedPreferenceChangeListener(listener)
    }
}

package com.haodaer.cinema
import com.haodaer.cinema.core.SecurePrefs
import com.haodaer.cinema.core.DiagLog

import android.content.Context
import androidx.room.withTransaction
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.io.InputStream
import java.io.OutputStream
import java.util.zip.ZipInputStream
import java.util.zip.ZipOutputStream

/**
 * v0.15.3: one-tap backup & restore. Everything the user owns lives
 * in four places, and one zip carries all of it:
 *  - SharedPreferences "cinema_prefs" — every setting, the media
 *    source list (sources_json) AND the SMB/WebDAV credentials
 *    (smb_creds_json) all live in this one file, so a typed prefs
 *    dump covers settings + sources + credentials at once.
 *  - Room progress table — dumped as JSON rows (never the raw .db,
 *    so the format survives schema changes).
 *  - filesDir sidecar JSONs — ratings/favorites (item_state),
 *    power records, kind overrides, manual pins, hidden paths,
 *    poster overrides, duration cache.
 *  - filesDir/meta/ (matched metadata cache) and wallpaper.jpg.
 * Deliberately NOT included: poster image caches and downloaded
 * subtitles (both regenerable), the diagnostic log (not state).
 *
 * Restore semantics: prefs and progress are replaced wholesale;
 * sidecar files present in the backup overwrite, absent ones are
 * left alone (a backup made by an older version must never delete
 * newer state files). The caller restarts the process afterwards —
 * several state holders (DurationCache etc.) cache in memory, and a
 * relaunch is the only way to make every reader see restored data.
 *
 * v0.16.2 (1.0 scrub S1): the archive lands in the public Downloads
 * folder, so it must never carry secrets. Export strips the
 * credential keys outright (smb_creds_json, the three API keys) and
 * blanks the per-source password inside sources_json; the manifest
 * records credentialsStripped so restore can tell the user the
 * passwords need re-entering once. Backups made by older versions
 * (which do contain credentials) still restore exactly as before.
 */
object Backup {

    private const val FORMAT_VERSION = 1
    private const val PREFS_NAME = "cinema_prefs"

    private val SIDE_FILES = listOf(
        "item_state.json", "power_records.json", "kind_overrides.json",
        "manual_pins.json", "hidden_paths.json", "poster_overrides.json",
        "durations.json"
    )

    data class Summary(
        val progressRows: Int, val filesWritten: Int, val sources: Int,
        val credentialsStripped: Boolean = false
    )

    /** v0.16.2: keys that must never leave the device in a backup —
     * the per-host credential store and the user-filled API keys.
     * (The per-source password inside sources_json is blanked
     * separately in dumpPrefs; the source list itself is state the
     * user expects a backup to carry.) */
    private val CREDENTIAL_KEYS = setOf(
        "smb_creds_json", "assrt_token", "opensubtitles_api_key", "tmdb_api_key"
    )

    /** Runtime/device state that must never travel in a backup
     * (S4): the SecurePrefs migration flags (clearing them lets a
     * stale plaintext file overwrite the restore) and the GPU
     * takeover records (restoring them makes the next launch run
     * su writes to devfreq/gpufreq nodes the backup chose).
     * Export omits them; import drops them from the archive and
     * preserves whatever this device currently holds. */
    private val RUNTIME_KEYS = setOf(
        "__migrated_from_plain_v1", "__plain_fallback_dirty_v1",
        "gpu_boost_saved", "gpu_max_saved", "gpu_smart_saved",
        "gpu_smart_qc_saved", "gpu_max_qc_saved", "gpu_fake_temp_saved",
        "soc_fake_saved", "gpu_top_saved"
    )

    /** Restore whitelist: known pref key -> expected type tag
     * (S4/C10, TV C2). Anything not listed (or listed with a
     * different type in the archive) is dropped, so a crafted
     * backup cannot plant arbitrary keys or type-confuse a getter
     * into a startup crash loop. Credential keys stay listed for
     * old-backup compatibility; they are validated separately. */
    private val PREF_TYPES: Map<String, String> = buildMap {
        for (k in listOf(
            "device_source_enabled", "player_landscape", "gestures_enabled",
            "subtitle_zh", "decoder_mode_migrated_v5", "mpv_eq_on",
            "mpv_loudnorm", "mpv_dynaudnorm", "wifi_lock_enabled",
            "low_battery_alert", "pip_enabled", "chips_v10_migrated",
            "chips_v11_migrated", "chips_v12_migrated", "chips_v14_zones",
            "tunneling_enabled", "postplay_prompt", "frame_rate_match",
            "mpv_super_res", "mpv_enhance", "shader_patch_enabled",
            "mine_sources_expanded", "mine_jizhen_expanded",
            "mine_decoder_expanded", "mine_kernel_expanded",
            "mine_poster_sub_expanded", "mpv_interp", "gpu_boost",
            "gpu_max", "fx_master", "fx_bass_on", "fx_virt_on",
            "fx_loud_on", "eq_enabled", "theme_id_oss_remap_done",
            "tablet_mode", "show_net_speed", "root_perf", "root_denied",
            "auto_pip", "fps_hud_on"
        )) put(k, "b")
        for (k in listOf(
            "seek_seconds", "decoder_mode", "skip_intro_seconds",
            "skip_outro_seconds", "mpv_chan_mode", "play_mode", "theme_id",
            "night_mode", "image_cache_cap_mb", "player_kernel",
            "mpv_enhance_tier", "shader_patch_failed_ver", "mpv_sr_mode",
            "mpv_interp_kernel", "fx_bass_strength", "fx_virt_strength",
            "fx_loud_gain", "wallpaper_blur_level"
        )) put(k, "i")
        for (k in listOf("hud_pos_x", "hud_pos_y", "fps_hud_pos_x", "fps_hud_pos_y")) {
            put(k, "f")
        }
        for (k in listOf(
            "folder_uri", "mpv_eq_gains", "visible_chips", "chip_main",
            "chip_more", "update_latest_tag", "update_latest_title",
            "update_ignored_tag", "eq_levels", "sources_json",
            "smb_creds_json", "assrt_token", "opensubtitles_api_key",
            "tmdb_api_key"
        )) put(k, "s")
    }

    /** Whitelisted dynamic keys: per-poster-source toggles and
     * per-page sort state. Returns the expected type tag or null. */
    private fun prefTypeOf(key: String): String? {
        PREF_TYPES[key]?.let { return it }
        if (key.matches(Regex("poster_src_[a-z0-9_]+"))) return "b"
        if (key.matches(Regex("sort_(movie|show)_key"))) return "i"
        if (key.matches(Regex("sort_(movie|show)_asc"))) return "b"
        return null
    }

    fun defaultFileName(): String {
        val fmt = java.text.SimpleDateFormat("yyyyMMdd-HHmm", java.util.Locale.US)
        return "jibo-backup-${fmt.format(java.util.Date())}.zip"
    }

    // ---------------- dedicated folder (v0.15.7) ----------------

    /** v0.15.7: the dedicated backup folder, 下载/极播备份， reached
     * through MediaStore — no storage permission, no file picker,
     * and the folder springs into existence on the first export.
     * API < 29 has no scoped-storage Downloads collection, so
     * callers fall back to the SAF pickers there. */
    const val FOLDER_NAME = "极播备份"
    private val REL_PATH = android.os.Environment.DIRECTORY_DOWNLOADS + "/" + FOLDER_NAME

    data class FolderBackup(
        val uri: android.net.Uri, val name: String,
        val size: Long, val modifiedMs: Long
    )

    fun folderSupported(): Boolean = android.os.Build.VERSION.SDK_INT >= 29

    /** Builds the archive into a plain staging file. Both export
     * routes (SAF document, MediaStore folder entry) copy THIS
     * file and verify by reading the destination back byte-counted
     * — v0.15.4's design, after v0.15.3's silent 0-byte exports. */
    suspend fun stageArchive(context: Context): Pair<File, Int> {
        // E8: unique staging name per export — a fixed name let a
        // double-tap run two exports over one file, each deleting
        // it under the other. Stale stagings from crashed exports
        // are swept once they are an hour old (never a live one).
        val tmp = File(
            context.cacheDir,
            "jibo-backup-staging-" + java.util.UUID.randomUUID() + ".zip"
        )
        try {
            val cutoff = System.currentTimeMillis() - 60 * 60 * 1000L
            context.cacheDir.listFiles { f ->
                f.name.startsWith("jibo-backup-staging") && f.name.endsWith(".zip")
            }?.forEach { if (it.lastModified() < cutoff) it.delete() }
        } catch (_: Exception) { }
        try {
            val n = java.io.FileOutputStream(tmp).use { export(context, it) }
            return tmp to n
        } catch (e: Exception) {
            try { tmp.delete() } catch (_: Exception) { }
            throw e
        }
    }

    fun createFolderEntry(
        context: Context, name: String, mimeType: String = "application/zip"
    ): android.net.Uri? {
        if (!folderSupported()) return null
        val values = android.content.ContentValues().apply {
            put(android.provider.MediaStore.Downloads.DISPLAY_NAME, name)
            put(android.provider.MediaStore.Downloads.MIME_TYPE, mimeType)
            put(android.provider.MediaStore.Downloads.RELATIVE_PATH, REL_PATH)
            put(android.provider.MediaStore.Downloads.IS_PENDING, 1)
        }
        return try {
            context.contentResolver.insert(
                android.provider.MediaStore.Downloads.EXTERNAL_CONTENT_URI, values
            )
        } catch (_: Exception) { null }
    }

    fun publishFolderEntry(context: Context, uri: android.net.Uri) {
        try {
            val values = android.content.ContentValues().apply {
                put(android.provider.MediaStore.Downloads.IS_PENDING, 0)
            }
            context.contentResolver.update(uri, values, null, null)
        } catch (_: Exception) { }
    }

    fun deleteFolderEntry(context: Context, uri: android.net.Uri) {
        try { context.contentResolver.delete(uri, null, null) } catch (_: Exception) { }
    }

    /** v0.15.33: every folder entry whose display name matches
     * [name] exactly (there should only ever be one — MediaStore
     * auto-renames duplicates on insert, so pre-existing strays
     * are swept too). Used by the diag-log export, which owns the
     * fixed name diag_log.txt and must replace, never accumulate
     * "diag_log (1).txt" siblings. */
    fun findFolderEntriesNamed(context: Context, name: String): List<android.net.Uri> {
        if (!folderSupported()) return emptyList()
        val out = mutableListOf<android.net.Uri>()
        val proj = arrayOf(android.provider.MediaStore.Downloads._ID)
        try {
            context.contentResolver.query(
                android.provider.MediaStore.Downloads.EXTERNAL_CONTENT_URI,
                proj,
                "${android.provider.MediaStore.Downloads.RELATIVE_PATH} LIKE ? AND " +
                    "${android.provider.MediaStore.Downloads.DISPLAY_NAME} = ?",
                arrayOf("$REL_PATH%", name),
                null
            )?.use { c ->
                val idI = c.getColumnIndexOrThrow(android.provider.MediaStore.Downloads._ID)
                while (c.moveToNext()) {
                    out += android.content.ContentUris.withAppendedId(
                        android.provider.MediaStore.Downloads.EXTERNAL_CONTENT_URI,
                        c.getLong(idI)
                    )
                }
            }
        } catch (_: Exception) { }
        return out
    }

    fun deleteFolderEntriesNamed(context: Context, name: String) {
        for (uri in findFolderEntriesNamed(context, name)) {
            deleteFolderEntry(context, uri)
        }
    }

    /** v0.15.33: does the folder already hold an exported diag
     * log? Exported names are timestamped (jibo-log-<yyyyMMdd-
     * HHmmss>.txt, the jibo-backup-* house pattern), so they
     * never collide; a legacy fixed-name diag_log.txt from an
     * older version counts too — its presence means "a log is
     * already parked here", which is what the export rule keys
     * on. Names are scanned in code; the folder stays small. */
    fun folderHasExportedLog(context: Context): Boolean {
        if (!folderSupported()) return false
        val proj = arrayOf(android.provider.MediaStore.Downloads.DISPLAY_NAME)
        try {
            context.contentResolver.query(
                android.provider.MediaStore.Downloads.EXTERNAL_CONTENT_URI,
                proj,
                "${android.provider.MediaStore.Downloads.RELATIVE_PATH} LIKE ?",
                arrayOf("$REL_PATH%"),
                null
            )?.use { c ->
                val nameI = c.getColumnIndexOrThrow(android.provider.MediaStore.Downloads.DISPLAY_NAME)
                while (c.moveToNext()) {
                    val n = c.getString(nameI) ?: continue
                    if (n == "diag_log.txt" ||
                        (n.startsWith("jibo-log-", ignoreCase = true) &&
                            n.endsWith(".txt", ignoreCase = true))
                    ) return true
                }
            }
        } catch (_: Exception) { }
        return false
    }

    fun listFolderBackups(context: Context): List<FolderBackup> {
        if (!folderSupported()) return emptyList()
        val out = mutableListOf<FolderBackup>()
        val proj = arrayOf(
            android.provider.MediaStore.Downloads._ID,
            android.provider.MediaStore.Downloads.DISPLAY_NAME,
            android.provider.MediaStore.Downloads.SIZE,
            android.provider.MediaStore.Downloads.DATE_MODIFIED
        )
        try {
            context.contentResolver.query(
                android.provider.MediaStore.Downloads.EXTERNAL_CONTENT_URI,
                proj,
                "${android.provider.MediaStore.Downloads.RELATIVE_PATH} LIKE ?",
                arrayOf("$REL_PATH%"),
                "${android.provider.MediaStore.Downloads.DATE_MODIFIED} DESC"
            )?.use { c ->
                val idI = c.getColumnIndexOrThrow(android.provider.MediaStore.Downloads._ID)
                val nameI = c.getColumnIndexOrThrow(android.provider.MediaStore.Downloads.DISPLAY_NAME)
                val sizeI = c.getColumnIndexOrThrow(android.provider.MediaStore.Downloads.SIZE)
                val modI = c.getColumnIndexOrThrow(android.provider.MediaStore.Downloads.DATE_MODIFIED)
                while (c.moveToNext()) {
                    // v0.15.33: backups only — every archive this
                    // app writes is a .zip (jibo-backup-*.zip).
                    // Other files that share the folder (the diag
                    // log's fixed diag_log.txt since v0.15.33) must
                    // never surface here: the caller offers restore
                    // and delete per entry, and neither may ever
                    // touch the log.
                    val entryName = c.getString(nameI) ?: continue
                    if (!entryName.endsWith(".zip", ignoreCase = true)) continue
                    out += FolderBackup(
                        uri = android.content.ContentUris.withAppendedId(
                            android.provider.MediaStore.Downloads.EXTERNAL_CONTENT_URI,
                            c.getLong(idI)
                        ),
                        name = entryName,
                        size = c.getLong(sizeI),
                        modifiedMs = c.getLong(modI) * 1000L
                    )
                }
            }
        } catch (_: Exception) { }
        return out
    }

    // ---------------- export ----------------

    /** Builds the archive into [out] and returns the entry count.
     * v0.15.4: the zip stream is closed via use{} (v0.15.3 only
     * finish()ed it), and the caller stages the archive as a plain
     * local file first, then copies it into the SAF document with
     * a byte-counted read-back verification — a v0.15.3 field
     * export logged success here while the SAF document stayed
     * 0 bytes, so the SAF leg is never trusted blindly again. */
    suspend fun export(context: Context, out: OutputStream): Int {
        var entries = 0
        var progressRows = 0
        ZipOutputStream(out).use { zip ->
            fun entry(name: String, bytes: ByteArray) {
                zip.putNextEntry(java.util.zip.ZipEntry(name))
                zip.write(bytes)
                zip.closeEntry()
                entries++
            }
            val manifest = JSONObject()
                .put("app", "jibo")
                .put("format", FORMAT_VERSION)
                .put("credentialsStripped", true)
                .put("createdAt", System.currentTimeMillis())
                .put("appVersion", try {
                    context.packageManager.getPackageInfo(context.packageName, 0).versionName ?: ""
                } catch (_: Exception) { "" })
            entry("manifest.json", manifest.toString().toByteArray(Charsets.UTF_8))
            entry("prefs.json", dumpPrefs(context).toString().toByteArray(Charsets.UTF_8))

            val rows = AppDb.get(context).progressDao().all()
            progressRows = rows.size
            val arr = JSONArray()
            for (p in rows) {
                arr.put(JSONObject()
                    .put("uri", p.uri).put("title", p.title)
                    .put("positionMs", p.positionMs).put("durationMs", p.durationMs)
                    .put("lastWatched", p.lastWatched))
            }
            entry("progress.json", arr.toString().toByteArray(Charsets.UTF_8))

            for (name in SIDE_FILES) {
                val f = File(context.filesDir, name)
                if (f.exists()) entry("files/$name", f.readBytes())
            }
            val metaDir = File(context.filesDir, "meta")
            if (metaDir.isDirectory) {
                metaDir.listFiles()?.filter { it.isFile }?.forEach {
                    entry("meta/${it.name}", it.readBytes())
                }
            }
            val wp = File(context.filesDir, "wallpaper.jpg")
            if (wp.exists()) entry("wallpaper.jpg", wp.readBytes())
        }
        DiagLog.log("备份", "导出完成：进度 $progressRows 条 · 条目 $entries 个")
        return entries
    }

    private fun dumpPrefs(context: Context): JSONObject {
        val prefs = SecurePrefs.get(context)
        val root = JSONObject()
        for ((key, value) in prefs.all) {
            if (value == null) continue
            // v0.16.2 (scrub S1): credentials never enter the zip.
            if (key in CREDENTIAL_KEYS) continue
            // S4: migration flags / GPU takeover records are this
            // device's runtime state, not backup content.
            if (key in RUNTIME_KEYS) continue
            if (key == "sources_json" && value is String) {
                val cleaned = stripSourcePasswords(context, value) ?: continue
                val e = JSONObject()
                e.put("t", "s"); e.put("v", cleaned)
                root.put(key, e)
                continue
            }
            val e = JSONObject()
            when (value) {
                is String -> { e.put("t", "s"); e.put("v", value) }
                is Int -> { e.put("t", "i"); e.put("v", value) }
                is Long -> { e.put("t", "l"); e.put("v", value) }
                is Boolean -> { e.put("t", "b"); e.put("v", value) }
                is Float -> { e.put("t", "f"); e.put("v", value.toDouble()) }
                is Set<*> -> {
                    e.put("t", "ss")
                    e.put("v", JSONArray(value.filterIsInstance<String>()))
                }
                else -> continue
            }
            root.put(key, e)
        }
        return root
    }

    /** Blanks the "pass" field of every entry in a sources_json
     * array and strips URL userinfo from every root (S6: a root
     * typed as http://user:pass@host carried the password into
     * the zip even with the pass field blanked). A test-folder
     * entry pointing outside the app-owned scratch dir is renamed
     * so the archive cannot arm the recursive-delete path on the
     * restoring device (S1). Returns null when the value does not
     * parse — the key is then dropped from the backup entirely
     * rather than risk exporting a password we failed to strip. */
    private fun stripSourcePasswords(context: Context, raw: String): String? {
        return try {
            val arr = JSONArray(raw)
            val seen = HashSet<String>()
            for (i in 0 until arr.length()) {
                val o = arr.optJSONObject(i) ?: continue
                o.put("pass", "")
                val (clean, uiUser, _) = stripUserInfo(o.optString("root"))
                o.put("root", clean)
                if (o.optString("user").isEmpty() && uiUser.isNotEmpty()) {
                    o.put("user", uiUser)
                }
                var id = o.optString("id")
                if (id == "test-folder") {
                    val probe = MediaSource(
                        id, SourceType.LOCAL, o.optString("name"), clean
                    )
                    if (!Sources.isSafeTestFolder(context, probe)) {
                        id = "test-folder-restored"
                        o.put("id", id)
                    }
                }
                if (id.isNotEmpty() && !seen.add(id)) {
                    var n = 2
                    while ("$id-$n" in seen) n++
                    o.put("id", "$id-$n")
                    seen.add("$id-$n")
                }
            }
            arr.toString()
        } catch (_: Exception) { null }
    }

    // ---------------- import ----------------

    /** Restores from [input]. Throws IllegalArgumentException with a
     * user-readable message when the file is not a 极播 backup.
     * Suspends only for the Room writes; file IO is plain. */
    suspend fun import(context: Context, input: InputStream): Summary {
        var filesWritten = 0
        // v0.15.99: two-phase restore (audit UI M1/M2). Phase 1
        // reads and validates EVERYTHING — manifest vetted, prefs
        // and every progress row parsed, sidecar bytes buffered —
        // without touching live state. The old code wrote sidecar
        // files during the walk and only checked the manifest
        // afterwards, and it replaced prefs + cleared the progress
        // table before parsing rows that could still throw: a
        // damaged backup left settings replaced and watch progress
        // half-wiped while the UI said "恢复失败". Phase 2 applies:
        // files are per-file atomic (writeAtomic), prefs land in a
        // single editor commit, and the progress table swaps inside
        // one Room transaction.
        //
        // Bug-hunt hardening (S4/S5, TV C2/C3/D9): format must be
        // exactly the known version; entry count, per-entry size
        // AND total uncompressed size are capped (zip bomb); a
        // duplicate entry name rejects the archive; a missing
        // progress.json leaves the current progress untouched
        // instead of clearing it; prefs restore is whitelist +
        // type-checked in applyPrefs.
        var sawManifest = false
        var manifestStripped = false
        var prefsJson: JSONObject? = null
        var progressRows: List<ProgressEntity>? = null
        val pendingFiles = mutableListOf<Pair<File, ByteArray>>()
        // Meta cache files only: subject records + the two maps.
        // Anything else under meta/ is not ours to restore.
        val metaName = Regex(
            "(\\d+|tmdb-(movie|tv)-\\d+|tmdb-\\d+|tmdbmap|meta_miss)\\.json"
        )
        var entryCount = 0
        var totalBytes = 0L
        val seenNames = HashSet<String>()
        ZipInputStream(input).use { zip ->
            while (true) {
                val e = zip.nextEntry ?: break
                val name = e.name
                if (++entryCount > MAX_ENTRIES) {
                    throw IllegalArgumentException("备份文件条目过多")
                }
                if (!seenNames.add(name)) {
                    throw IllegalArgumentException("备份文件条目重复：$name")
                }
                val bytes = readEntryCapped(zip, MAX_TOTAL_BYTES - totalBytes)
                totalBytes += bytes.size
                when {
                    name == "manifest.json" -> {
                        val m = JSONObject(String(bytes, Charsets.UTF_8))
                        // Strict: only the exact known format. 0 /
                        // negative / future versions are not ours
                        // to guess at (S5).
                        if (m.optString("app") != "jibo" ||
                            m.opt("format") !is Number ||
                            m.optInt("format", -1) != FORMAT_VERSION
                        ) {
                            throw IllegalArgumentException("不是极播的备份文件")
                        }
                        manifestStripped = m.optBoolean("credentialsStripped", false)
                        sawManifest = true
                    }
                    name == "prefs.json" ->
                        prefsJson = JSONObject(String(bytes, Charsets.UTF_8))
                    name == "progress.json" -> {
                        val arr = JSONArray(String(bytes, Charsets.UTF_8))
                        val rows = ArrayList<ProgressEntity>(arr.length())
                        for (i in 0 until arr.length()) {
                            val o = arr.getJSONObject(i)
                            rows += ProgressEntity(
                                uri = o.getString("uri"),
                                title = o.optString("title"),
                                positionMs = o.optLong("positionMs"),
                                durationMs = o.optLong("durationMs"),
                                lastWatched = o.optLong("lastWatched")
                            )
                        }
                        progressRows = rows
                    }
                    name.startsWith("files/") -> {
                        val base = name.removePrefix("files/")
                        if (base in SIDE_FILES && isValidJson(bytes)) {
                            pendingFiles += File(context.filesDir, base) to bytes
                        } else if (base in SIDE_FILES) {
                            DiagLog.log("备份", "跳过损坏的侧车文件 $base，保留现有数据")
                        }
                    }
                    name.startsWith("meta/") -> {
                        val base = name.removePrefix("meta/")
                        if (base.matches(metaName) && isValidJson(bytes)) {
                            val dir = File(context.filesDir, "meta").apply { mkdirs() }
                            pendingFiles += File(dir, base) to bytes
                        }
                    }
                    name == "wallpaper.jpg" ->
                        pendingFiles += File(context.filesDir, "wallpaper.jpg") to bytes
                }
                zip.closeEntry()
            }
        }
        if (!sawManifest) throw IllegalArgumentException("不是极播的备份文件")

        for ((file, bytes) in pendingFiles) {
            writeAtomic(file, bytes)
            filesWritten++
        }
        prefsJson?.let { applyPrefs(context, it, manifestStripped) }
        val db = AppDb.get(context)
        val rows = progressRows
        val progressCount: Int
        if (rows == null) {
            // S5/D9: absent progress entry = leave current
            // progress alone, never clear it. (An explicitly
            // present empty array still restores to empty.)
            progressCount = try { db.progressDao().all().size } catch (_: Exception) { 0 }
            DiagLog.log("备份", "备份无进度条目，保留现有观看进度（$progressCount 条）")
        } else {
            db.withTransaction {
                val dao = db.progressDao()
                dao.clearAll()
                for (row in rows) dao.upsert(row)
            }
            progressCount = rows.size
        }
        val sources = try {
            JSONArray(
                SecurePrefs.get(context)
                    .getString("sources_json", "[]") ?: "[]"
            ).length()
        } catch (_: Exception) { 0 }
        DiagLog.log(
            "备份",
            "恢复完成：进度 $progressCount 条 · 文件 $filesWritten 个 · 媒体源 $sources 个" +
                if (manifestStripped) " · 备份不含密码，媒体源需重新填密码" else ""
        )
        return Summary(progressCount, filesWritten, sources, manifestStripped)
    }

    private const val MAX_ENTRIES = 2048
    private const val MAX_ENTRY_BYTES = 32 * 1024 * 1024
    private const val MAX_TOTAL_BYTES = 128L * 1024 * 1024

    private fun isValidJson(bytes: ByteArray): Boolean = try {
        val text = String(bytes, Charsets.UTF_8).trim()
        when {
            text.startsWith("{") -> { JSONObject(text); true }
            text.startsWith("[") -> { JSONArray(text); true }
            else -> false
        }
    } catch (_: Exception) { false }

    /** Bounded entry read: a hostile or damaged archive must not
     * OOM the restore with one giant entry (audit UI L1) or with
     * many entries summing past the total budget (TV C3). */
    private fun readEntryCapped(zip: ZipInputStream, budget: Long): ByteArray {
        val max = minOf(MAX_ENTRY_BYTES.toLong(), budget)
        if (max < 0) throw IllegalArgumentException("备份文件过大")
        val bos = java.io.ByteArrayOutputStream()
        val buf = ByteArray(64 * 1024)
        var total = 0L
        while (true) {
            val n = zip.read(buf)
            if (n < 0) break
            total += n
            if (total > max) throw IllegalArgumentException("备份文件条目过大")
            bos.write(buf, 0, n)
        }
        return bos.toByteArray()
    }

    /** Whitelist + type-checked prefs restore (S4, TV C2).
     * Unknown keys, runtime keys and type mismatches are dropped;
     * this device's migration flags and GPU takeover records are
     * preserved across the clear; sources_json is sanitized
     * (userinfo stripped, forged test-folder demoted, duplicate
     * ids renamed) and an unparsable sources/creds value keeps
     * the current one instead of wiping it. */
    private fun applyPrefs(
        context: Context, root: JSONObject, credentialsStripped: Boolean
    ) {
        val prefs = SecurePrefs.get(context)
        val current = try { prefs.all } catch (_: Exception) { emptyMap() }
        val ed = prefs.edit()
        ed.clear()
        // Preserve runtime state the archive may not touch.
        for (key in RUNTIME_KEYS) {
            when (val v = current[key]) {
                is String -> ed.putString(key, v)
                is Boolean -> ed.putBoolean(key, v)
                is Int -> ed.putInt(key, v)
                is Long -> ed.putLong(key, v)
                is Float -> ed.putFloat(key, v)
                else -> { }
            }
        }
        var dropped = 0
        var seen = 0
        for (key in root.keys()) {
            if (++seen > 1000) { dropped++; continue }
            if (key in RUNTIME_KEYS) { dropped++; continue }
            val expected = prefTypeOf(key)
            if (expected == null) { dropped++; continue }
            val e = root.optJSONObject(key)
            if (e == null || e.optString("t") != expected) { dropped++; continue }
            val v = e.opt("v")
            when (expected) {
                "s" -> {
                    if (v !is String || v.length > 4 * 1024 * 1024) {
                        dropped++; continue
                    }
                    when (key) {
                        "sources_json" -> {
                            val clean = sanitizeSources(
                                context, v, credentialsStripped
                            )
                            if (clean != null) {
                                ed.putString(key, clean)
                            } else {
                                (current[key] as? String)?.let {
                                    ed.putString(key, it)
                                }
                                dropped++
                            }
                        }
                        "smb_creds_json" -> {
                            val ok = try { JSONObject(v); true }
                                catch (_: Exception) { false }
                            if (ok) {
                                ed.putString(key, v)
                            } else {
                                (current[key] as? String)?.let {
                                    ed.putString(key, it)
                                }
                                dropped++
                            }
                        }
                        else -> ed.putString(key, v)
                    }
                }
                "i" -> {
                    val n = (v as? Number)?.toLong()
                    if (n == null || n < Int.MIN_VALUE || n > Int.MAX_VALUE ||
                        (v is Double && v % 1.0 != 0.0)
                    ) { dropped++; continue }
                    ed.putInt(key, n.toInt())
                }
                "b" -> {
                    if (v !is Boolean) { dropped++; continue }
                    ed.putBoolean(key, v)
                }
                "f" -> {
                    val d = (v as? Number)?.toDouble()
                    if (d == null || d.isNaN() || d.isInfinite()) {
                        dropped++; continue
                    }
                    ed.putFloat(key, d.toFloat())
                }
                else -> dropped++
            }
        }
        ed.commit()
        if (dropped > 0) {
            DiagLog.log("备份", "恢复时丢弃 $dropped 个未知/类型不符的设置项")
        }
    }

    /** Import-side sources_json sanitation (S1/S6): per-entry
     * validation, userinfo stripped into the credential fields
     * (password dropped entirely from a credentials-stripped
     * archive), forged test-folder demoted, duplicate ids
     * renamed. Null when the value is not a JSON array at all. */
    private fun sanitizeSources(
        context: Context, raw: String, credentialsStripped: Boolean
    ): String? {
        val arr = try { JSONArray(raw) } catch (_: Exception) { return null }
        val out = JSONArray()
        val seen = HashSet<String>()
        for (i in 0 until arr.length()) {
            val o = arr.optJSONObject(i) ?: continue
            var id = o.optString("id").trim()
            val rootRaw = o.optString("root").trim()
            val type = SourceType.values()
                .firstOrNull { it.name == o.optString("type") } ?: continue
            if (id.isEmpty() || rootRaw.isEmpty()) continue
            val (clean, uiUser, uiPass) = stripUserInfo(rootRaw)
            val user = o.optString("user").ifEmpty { uiUser }
            val pass = if (credentialsStripped) ""
                else o.optString("pass").ifEmpty { uiPass }
            if (id == "test-folder") {
                val probe = MediaSource(id, type, o.optString("name"), clean)
                if (!Sources.isSafeTestFolder(context, probe)) {
                    id = "test-folder-restored"
                }
            }
            if (!seen.add(id)) {
                var n = 2
                while ("$id-$n" in seen) n++
                id = "$id-$n"
                seen.add(id)
            }
            out.put(JSONObject().apply {
                put("id", id)
                put("type", type.name)
                put("name", o.optString("name"))
                put("root", clean)
                put("user", user)
                put("pass", pass)
                put(
                    "kind",
                    SourceKind.values()
                        .firstOrNull { it.name == o.optString("kind") }
                        ?.name ?: SourceKind.AUTO.name
                )
            })
            if (out.length() >= 500) break
        }
        return out.toString()
    }

    private fun writeAtomic(target: File, bytes: ByteArray) {
        val tmp = File(target.parentFile, target.name + ".tmp")
        tmp.writeBytes(bytes)
        if (!tmp.renameTo(target)) {
            target.writeBytes(bytes)
            tmp.delete()
        }
    }
}

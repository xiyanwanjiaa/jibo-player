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
        val tmp = File(context.cacheDir, "jibo-backup-staging.zip")
        val n = java.io.FileOutputStream(tmp).use { export(context, it) }
        return tmp to n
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
            if (key == "sources_json" && value is String) {
                val cleaned = stripSourcePasswords(value) ?: continue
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
     * array. Returns null when the value does not parse — the key
     * is then dropped from the backup entirely rather than risk
     * exporting a password we failed to strip. */
    private fun stripSourcePasswords(raw: String): String? {
        return try {
            val arr = JSONArray(raw)
            for (i in 0 until arr.length()) {
                arr.optJSONObject(i)?.put("pass", "")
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
        var sawManifest = false
        var manifestStripped = false
        var prefsJson: JSONObject? = null
        var progressRows: List<ProgressEntity>? = null
        val pendingFiles = mutableListOf<Pair<File, ByteArray>>()
        val metaName = Regex("[A-Za-z0-9._-]+")
        ZipInputStream(input).use { zip ->
            while (true) {
                val e = zip.nextEntry ?: break
                val name = e.name
                val bytes = readEntryCapped(zip)
                when {
                    name == "manifest.json" -> {
                        val m = JSONObject(String(bytes, Charsets.UTF_8))
                        if (m.optString("app") != "jibo" ||
                            m.optInt("format", 0) > FORMAT_VERSION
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
                        if (base in SIDE_FILES) {
                            pendingFiles += File(context.filesDir, base) to bytes
                        }
                    }
                    name.startsWith("meta/") -> {
                        val base = name.removePrefix("meta/")
                        if (base.matches(metaName) && !base.contains("..")) {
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
        prefsJson?.let { applyPrefs(context, it) }
        val rows = progressRows ?: emptyList()
        val db = AppDb.get(context)
        db.withTransaction {
            val dao = db.progressDao()
            dao.clearAll()
            for (row in rows) dao.upsert(row)
        }
        val sources = try {
            JSONArray(
                SecurePrefs.get(context)
                    .getString("sources_json", "[]") ?: "[]"
            ).length()
        } catch (_: Exception) { 0 }
        DiagLog.log(
            "备份",
            "恢复完成：进度 ${rows.size} 条 · 文件 $filesWritten 个 · 媒体源 $sources 个" +
                if (manifestStripped) " · 备份不含密码，媒体源需重新填密码" else ""
        )
        return Summary(rows.size, filesWritten, sources, manifestStripped)
    }

    /** Bounded entry read: a hostile or damaged archive must not
     * OOM the restore with one giant entry (audit UI L1). */
    private fun readEntryCapped(zip: ZipInputStream): ByteArray {
        val max = 32 * 1024 * 1024
        val bos = java.io.ByteArrayOutputStream()
        val buf = ByteArray(64 * 1024)
        var total = 0
        while (true) {
            val n = zip.read(buf)
            if (n < 0) break
            total += n
            if (total > max) throw IllegalArgumentException("备份文件条目过大")
            bos.write(buf, 0, n)
        }
        return bos.toByteArray()
    }

    private fun applyPrefs(context: Context, root: JSONObject) {
        val ed = SecurePrefs.get(context).edit()
        ed.clear()
        for (key in root.keys()) {
            val e = root.optJSONObject(key) ?: continue
            when (e.optString("t")) {
                "s" -> ed.putString(key, e.optString("v"))
                "i" -> ed.putInt(key, e.optInt("v"))
                "l" -> ed.putLong(key, e.optLong("v"))
                "b" -> ed.putBoolean(key, e.optBoolean("v"))
                "f" -> ed.putFloat(key, e.optDouble("v").toFloat())
                "ss" -> {
                    val arr = e.optJSONArray("v") ?: JSONArray()
                    val set = HashSet<String>()
                    for (i in 0 until arr.length()) set.add(arr.getString(i))
                    ed.putStringSet(key, set)
                }
            }
        }
        ed.commit()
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

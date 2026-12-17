package com.haodaer.cinema
import com.haodaer.cinema.core.PureParse
import com.haodaer.cinema.core.VideoItem
import com.haodaer.cinema.core.Kind
import com.haodaer.cinema.core.DiagLog

import android.Manifest
import android.content.ContentUris
import android.content.Context
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.provider.MediaStore
import androidx.core.content.ContextCompat
import androidx.documentfile.provider.DocumentFile
import androidx.room.Dao
import androidx.room.Database
import androidx.room.Entity
import androidx.room.Insert
import androidx.room.OnConflictStrategy
import androidx.room.PrimaryKey
import androidx.room.Query
import androidx.room.Room
import androidx.room.RoomDatabase
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONArray
import org.json.JSONObject
import org.xmlpull.v1.XmlPullParser
import java.io.File
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.io.StringReader
import java.text.SimpleDateFormat
import java.util.Locale
import java.util.TimeZone
import java.util.concurrent.TimeUnit


/**
 * Shared IO caps + atomic sidecar writes (bug-hunt C6/C7/F9):
 * every network body / downloaded file / sidecar JSON in the app
 * package goes through here so no server response or half-written
 * file can OOM the process or wipe a store. Over-cap reads return
 * null / throw IOException; callers already fail soft on both.
 */
internal object IoCaps {
    const val TEXT_MAX = 4 * 1024 * 1024        // JSON/HTML API bodies
    const val DAV_MAX = 16 * 1024 * 1024        // PROPFIND multistatus
    const val POSTER_MAX = 8L * 1024 * 1024     // poster images
    const val SIDECAR_MAX = 16 * 1024 * 1024    // sidecar JSON files

    /** Capped OkHttp body -> text; null when absent or over [maxBytes]. */
    fun bodyText(body: okhttp3.ResponseBody?, maxBytes: Int = TEXT_MAX): String? {
        if (body == null) return null
        if (body.contentLength() > maxBytes) return null
        val charset = body.contentType()?.charset(Charsets.UTF_8) ?: Charsets.UTF_8
        val bytes = readCapped(body.byteStream(), maxBytes) ?: return null
        return String(bytes, charset)
    }

    /** Capped stream -> text; null when absent or over [maxBytes]. */
    fun streamText(input: InputStream?, maxBytes: Int = TEXT_MAX): String? {
        if (input == null) return null
        val bytes = readCapped(input, maxBytes) ?: return null
        return String(bytes, Charsets.UTF_8)
    }

    private fun readCapped(input: InputStream, maxBytes: Int): ByteArray? {
        val out = java.io.ByteArrayOutputStream(minOf(maxBytes, 64 * 1024))
        val buf = ByteArray(64 * 1024)
        var total = 0
        while (true) {
            val n = input.read(buf)
            if (n < 0) break
            total += n
            if (total > maxBytes) return null
            out.write(buf, 0, n)
        }
        return out.toByteArray()
    }

    /** Stream copy with a hard ceiling; throws past [maxBytes]. */
    fun copyCapped(input: InputStream, out: OutputStream, maxBytes: Long): Long {
        val buf = ByteArray(64 * 1024)
        var total = 0L
        while (true) {
            val n = input.read(buf)
            if (n < 0) break
            total += n
            if (total > maxBytes) throw IOException("文件超过大小上限")
            out.write(buf, 0, n)
        }
        return total
    }

    /** JPEG/PNG/WebP/GIF magic — a 200 HTML error page is not a poster. */
    fun hasImageMagic(head: ByteArray): Boolean {
        if (head.size >= 3 && head[0] == 0xFF.toByte() && head[1] == 0xD8.toByte() &&
            head[2] == 0xFF.toByte()) return true
        if (head.size >= 8 && head[0] == 0x89.toByte() && head[1] == 'P'.code.toByte() &&
            head[2] == 'N'.code.toByte() && head[3] == 'G'.code.toByte()) return true
        if (head.size >= 12 && String(head, 0, 4, Charsets.US_ASCII) == "RIFF" &&
            String(head, 8, 4, Charsets.US_ASCII) == "WEBP") return true
        if (head.size >= 6 && String(head, 0, 6, Charsets.US_ASCII).let {
                it == "GIF87a" || it == "GIF89a" }) return true
        return false
    }

    fun fileHasImageMagic(f: File): Boolean = try {
        f.inputStream().use { ins ->
            val head = ByteArray(12)
            var off = 0
            while (off < head.size) {
                val n = ins.read(head, off, head.size - off)
                if (n < 0) break
                off += n
            }
            hasImageMagic(head.copyOf(off))
        }
    } catch (_: Exception) { false }

    /**
     * Atomic text write: same-dir temp + rename, previous content
     * kept as `<name>.bak`. A crash mid-write leaves either the old
     * file or the new one, never a truncated half.
     */
    fun writeTextAtomic(file: File, text: String): Boolean {
        val dir = file.parentFile ?: return false
        val tmp = File(dir, file.name + ".tmp-" + Thread.currentThread().id +
            "-" + System.nanoTime())
        return try {
            tmp.writeText(text)
            if (file.exists() && file.length() in 1L..SIDECAR_MAX.toLong()) {
                try { file.copyTo(File(dir, file.name + ".bak"), overwrite = true) }
                catch (_: Exception) {}
            }
            if (tmp.renameTo(file)) true
            else {
                // Rename over an existing file can fail on some FSes.
                if (file.exists()) file.delete()
                tmp.renameTo(file)
            }
        } catch (_: Exception) {
            try { tmp.delete() } catch (_: Exception) {}
            false
        }
    }

    /** Sidecar read with ceiling + .bak fallback (F9 recovery). */
    fun readSidecarText(file: File): String? {
        fun read(f: File): String? = try {
            if (f.isFile && f.length() in 1L..SIDECAR_MAX.toLong()) f.readText() else null
        } catch (_: Exception) { null }
        return read(file) ?: read(File(file.parentFile, file.name + ".bak"))
    }
}

@Entity(tableName = "progress")
data class ProgressEntity(
    @PrimaryKey val uri: String,
    val title: String,
    val positionMs: Long,
    val durationMs: Long,
    val lastWatched: Long
)

@Dao
interface ProgressDao {
    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun upsert(p: ProgressEntity)

    @Query("SELECT * FROM progress WHERE uri = :uri")
    suspend fun get(uri: String): ProgressEntity?

    @Query("SELECT * FROM progress WHERE positionMs > 5000 AND durationMs > 0 AND positionMs < durationMs * 0.95 ORDER BY lastWatched DESC LIMIT 12")
    suspend fun continueWatching(): List<ProgressEntity>

    /** Every progress row (v0.11 watched-state computation). A pure query
     * addition — the table/schema is unchanged, no migration involved. */
    @Query("SELECT * FROM progress")
    suspend fun all(): List<ProgressEntity>

    @Query("DELETE FROM progress WHERE uri = :uri")
    suspend fun delete(uri: String)

    @Query("DELETE FROM progress")
    suspend fun clearAll()
}

@Database(entities = [ProgressEntity::class], version = 1, exportSchema = false)
abstract class AppDb : RoomDatabase() {
    abstract fun progressDao(): ProgressDao

    companion object {
        @Volatile private var INSTANCE: AppDb? = null
        fun get(context: Context): AppDb = INSTANCE ?: synchronized(this) {
            INSTANCE ?: Room.databaseBuilder(context.applicationContext, AppDb::class.java, "cinema.db").build().also { INSTANCE = it }
        }
    }
}


/**
 * v0.14: one raw video file found by a transport walk, BEFORE any
 * classification. [relParent] is the '/'-separated path of the file's
 * folder relative to the source root ("" = the root itself). Keeping
 * the walk and the classification separate puts every kind rule
 * (source kind, AUTO heuristics) in one place — buildItems().
 */
data class RawVideo(
    val name: String, val relParent: String, val uri: String, val modified: Long,
    // v0.14.4: size in bytes when the walk's listing carries it
    // (SMB directory info / SAF length / WebDAV getcontentlength).
    val size: Long = 0L
)

/**
 * v0.14 scan result: the classified items plus how many directories
 * had to be skipped because listing them failed (scanner fix ② — one
 * bad directory must never void a whole source again; the count is
 * surfaced in the rescan toast).
 */
data class ScanOutcome(val items: List<VideoItem>, val skippedDirs: Int)

object Scanner {
    // Bug-hunt C8 / TV C7: hard ceilings so a symlink/junction/
    // href loop or a pathological NAS tree cannot walk forever.
    const val MAX_RAW_ITEMS = 100_000
    const val MAX_DIRS = 20_000

    // Bug-hunt F7 (partial, Data side): per-source scan generation.
    // A newer scan of the same source supersedes an older in-flight
    // one; the old walk aborts at the next directory instead of
    // hammering the NAS to completion. (Discarding the old rescan's
    // merged result still needs a generation check in MainActivity,
    // which is outside this change's file set.)
    private val scanGens = java.util.concurrent.ConcurrentHashMap<String, java.util.concurrent.atomic.AtomicInteger>()
    private fun nextGen(sourceId: String): Int =
        scanGens.computeIfAbsent(sourceId) { java.util.concurrent.atomic.AtomicInteger(0) }
            .incrementAndGet()
    private fun isCurrent(sourceId: String, gen: Int): Boolean =
        scanGens[sourceId]?.get() == gen
    class ScanSuperseded : IOException("扫描已被新一轮取代")

    private val VIDEO_EXT = setOf("mp4", "mkv", "avi", "mov", "webm", "ts", "m2ts", "flv", "wmv", "mpg", "mpeg", "3gp")
    private val EP_REGEX = Regex("(?i)[ ._-]S(\\d{1,2})E(\\d{1,3})")
    private val JUNK = Regex("(?i)\\b(2160p|1080p|720p|480p|4k|bluray|web[- ]?dl|webrip|hdtv|x264|x265|h\\.?264|h\\.?265|hevc|aac|dts|remux|proper|repack)\\b")

    fun cleanTitle(raw: String): String {
        var t = raw.replace('.', ' ').replace('_', ' ')
        t = JUNK.replace(t, " ")
        return t.replace(Regex("\\s+"), " ").trim().trim('-', '[', ']')
    }

    /** Classify one file by name; null when not a video file. */
    fun classify(
        fileName: String, parentName: String?, uri: String, modified: Long,
        sourceId: String, size: Long = 0L
    ): VideoItem? {
        val ext = fileName.substringAfterLast('.', "").lowercase()
        if (ext !in VIDEO_EXT) return null
        val base = fileName.substringBeforeLast('.')
        val m = EP_REGEX.find(base.replace(' ', '.'))
        return if (m != null) {
            val showRaw = base.substring(0, m.range.first)
            VideoItem(
                uri = uri,
                title = cleanTitle(base),
                kind = Kind.EPISODE,
                showName = cleanTitle(showRaw).ifEmpty { parentName ?: "剧集" },
                season = m.groupValues[1].toIntOrNull(),
                episode = m.groupValues[2].toIntOrNull(),
                modified = modified,
                sourceId = sourceId,
                sizeBytes = size
            )
        } else {
            VideoItem(
                uri = uri,
                title = cleanTitle(base),
                kind = Kind.MOVIE,
                showName = null, season = null, episode = null,
                modified = modified,
                sourceId = sourceId,
                sizeBytes = size
            )
        }
    }

    fun isVideoName(name: String): Boolean =
        name.substringAfterLast('.', "").lowercase() in VIDEO_EXT

    private fun baseOf(fileName: String): String = fileName.substringBeforeLast('.')

    /**
     * v0.14: episode-number extraction for names WITHOUT an SxxExx
     * marker (the old scanner's blind spot — whole folders of series
     * files classified as movies). Patterns, in order of confidence:
     * fansub bracket number "[20]", 第N集/第N話， "EP 12", a standalone
     * "E12", the fansub dash form "Title - 12 [..]", and a trailing
     * separator+number. Numbers are 1–3 digits so years (4 digits)
     * and resolutions never match.
     */
    fun extractEpisodeNumber(base: String): Int? = PureParse.extractEpisodeNumber(base)

    /**
     * Show name carried by a title's SxxExx marker, e.g.
     * "绝命毒师 Breaking Bad S03E02 2010" -> "绝命毒师 Breaking Bad".
     * Null when the title carries no marker. v0.14.7: backs the
     * long-press grouping for misclassified seasons (the same parse
     * classify() runs, factored out for reuse).
     */
    fun showNameOf(title: String): String? {
        val m = EP_REGEX.find(title.replace(' ', '.')) ?: return null
        return cleanTitle(title.substring(0, m.range.first)).ifEmpty { null }
    }

    /** Season number from a folder path (".../Season 2/...", ".../第2季/...", ".../S02/..."). */
    fun seasonFromPath(relParent: String): Int? = PureParse.seasonFromPath(relParent)

    /** (season, episode) for one file: SxxExx first, then the
     * folder's season + the loose episode-number patterns. */
    fun parseSeasonEpisode(fileName: String, relParent: String): Pair<Int?, Int?> =
        PureParse.parseSeasonEpisode(fileName, relParent)

    /**
     * v0.14 classification engine — the ONLY place kind rules live.
     *
     *  - Source kind MOVIE: every file is a loose movie, no grouping.
     *  - Source kind SHOW: files aggregate by their TOP folder under
     *    the source root (subfolders like Season 2 stay in the same
     *    show and lend their season number); files sitting at the
     *    root itself take the root folder's name as the show name.
     *  - Source kind AUTO: the classic per-file heuristics first
     *    (SxxExx → episode), then a folder-aggregation pass — a folder
     *    (below the root) holding ≥2 files of which ≥2 carry DISTINCT
     *    loose episode numbers turns those files into episodes of a
     *    show named after the folder. Root-level files never
     *    aggregate (a downloads root is not a show).
     */
    fun buildItems(source: MediaSource, raws: List<RawVideo>, rootName: String): List<VideoItem> {
        val items = when (source.kind) {
            SourceKind.MOVIE -> raws.map { raw ->
                VideoItem(raw.uri, cleanTitle(baseOf(raw.name)), Kind.MOVIE, null, null, null, raw.modified, source.id, raw.size)
            }
            SourceKind.SHOW -> raws.map { raw ->
                val top = raw.relParent.split('/').first()
                val showName = if (top.isEmpty()) {
                    cleanTitle(rootName).ifEmpty { source.name }
                } else cleanTitle(top)
                val (season, episode) = parseSeasonEpisode(raw.name, raw.relParent)
                VideoItem(raw.uri, cleanTitle(baseOf(raw.name)), Kind.EPISODE, showName, season, episode, raw.modified, source.id, raw.size)
            }
            SourceKind.AUTO -> {
                val classified = raws.mapNotNull { raw ->
                    val parent = raw.relParent.substringAfterLast('/').ifEmpty { null }
                    classify(raw.name, parent, raw.uri, raw.modified, source.id, raw.size)
                }
                // uri -> relParent map up front: the old per-item
                // linear scan made AUTO classification O(n^2) on
                // large libraries (bug-hunt C8 / TV C8).
                val relByUri = HashMap<String, String>(raws.size)
                for (r in raws) if (r.uri !in relByUri) relByUri[r.uri] = r.relParent
                val byFolder = classified.filter { it.kind == Kind.MOVIE }
                    .groupBy { item -> relByUri[item.uri] ?: "" }
                val convert = mutableMapOf<String, Pair<String, Int>>() // uri -> (showName, episode)
                for ((folder, group) in byFolder) {
                    if (folder.isEmpty() || group.size < 2) continue
                    val numbered = group.mapNotNull { item ->
                        extractEpisodeNumber(baseOf(Uri.decode(item.uri).substringAfterLast('/')))
                            ?.let { item.uri to it }
                    }
                    if (numbered.size < 2) continue
                    if (numbered.map { it.second }.distinct().size < 2) continue
                    val showName = cleanTitle(folder.substringAfterLast('/'))
                    for ((uri, ep) in numbered) convert[uri] = showName to ep
                }
                classified.map { item ->
                    val c = convert[item.uri]
                    if (c == null) item else item.copy(
                        kind = Kind.EPISODE, showName = c.first,
                        season = seasonFromPath(relByUri[item.uri] ?: ""),
                        episode = c.second
                    )
                }
            }
        }
        return items.sortedByDescending { it.modified }
    }

    fun scanSource(context: Context, source: MediaSource): ScanOutcome {
        val gen = nextGen(source.id)
        val out = when (source.type) {
            SourceType.LOCAL -> scanLocal(context, source, gen)
            SourceType.SMB -> scanSmb(source, gen)
            SourceType.WEBDAV -> scanWebDav(source, gen)
            SourceType.DEVICE -> scanDevice(context, source)
        }
        if (!isCurrent(source.id, gen)) throw ScanSuperseded()
        return out
    }

    // ---------- device (MediaStore, v0.15.18) ----------

    /** The permission this Android version wants for video reads. */
    fun deviceVideoPermission(): String =
        if (Build.VERSION.SDK_INT >= 33) Manifest.permission.READ_MEDIA_VIDEO
        else Manifest.permission.READ_EXTERNAL_STORAGE

    fun devicePermissionGranted(context: Context): Boolean {
        if (ContextCompat.checkSelfPermission(context, deviceVideoPermission()) ==
            PackageManager.PERMISSION_GRANTED) return true
        // Bug-hunt F19: Android 14 partial media access — the user
        // picked "仅选定照片" and MediaStore legitimately returns
        // just those videos; treating it as ungranted scanned empty.
        if (Build.VERSION.SDK_INT >= 34) {
            return ContextCompat.checkSelfPermission(
                context, Manifest.permission.READ_MEDIA_VISUAL_USER_SELECTED
            ) == PackageManager.PERMISSION_GRANTED
        }
        return false
    }

    /** True when access is partial (selected-items only, API 34+). */
    fun devicePartialAccess(context: Context): Boolean =
        Build.VERSION.SDK_INT >= 34 &&
            ContextCompat.checkSelfPermission(context, deviceVideoPermission()) !=
                PackageManager.PERMISSION_GRANTED &&
            ContextCompat.checkSelfPermission(
                context, Manifest.permission.READ_MEDIA_VISUAL_USER_SELECTED
            ) == PackageManager.PERMISSION_GRANTED

    /**
     * v0.15.18: the built-in source — every video MediaStore knows
     * about, classified by the same buildItems() rules as a walked
     * folder (SxxExx names become episodes; a folder holding ≥2
     * distinctly-numbered files aggregates into a show). The top
     * MediaStore bucket (Movies / DCIM / Download…) plays the role
     * of the source root, so relParent starts BELOW it. Without
     * the read permission this is a quiet empty outcome — the Mine
     * page's device row carries the 去授权 affordance.
     */
    private fun scanDevice(context: Context, source: MediaSource): ScanOutcome {
        if (!devicePermissionGranted(context)) {
            DiagLog.log("扫描", "本机视频：未获媒体读取权限，本轮跳过")
            return ScanOutcome(emptyList(), 0)
        }
        val raws = mutableListOf<RawVideo>()
        val collection = MediaStore.Video.Media.EXTERNAL_CONTENT_URI
        val proj = mutableListOf(
            MediaStore.Video.Media._ID,
            MediaStore.Video.Media.DISPLAY_NAME,
            MediaStore.Video.Media.SIZE,
            MediaStore.Video.Media.DATE_MODIFIED
        )
        if (Build.VERSION.SDK_INT >= 29) proj += MediaStore.Video.Media.RELATIVE_PATH
        else proj += MediaStore.Video.Media.DATA
        try {
            context.contentResolver.query(collection, proj.toTypedArray(), null, null, null)
                ?.use { c ->
                    val idC = c.getColumnIndexOrThrow(MediaStore.Video.Media._ID)
                    val nameC = c.getColumnIndexOrThrow(MediaStore.Video.Media.DISPLAY_NAME)
                    val sizeC = c.getColumnIndexOrThrow(MediaStore.Video.Media.SIZE)
                    val modC = c.getColumnIndexOrThrow(MediaStore.Video.Media.DATE_MODIFIED)
                    val relC = if (Build.VERSION.SDK_INT >= 29) {
                        c.getColumnIndexOrThrow(MediaStore.Video.Media.RELATIVE_PATH)
                    } else {
                        c.getColumnIndexOrThrow(MediaStore.Video.Media.DATA)
                    }
                    while (c.moveToNext()) {
                        if (raws.size >= MAX_RAW_ITEMS) break
                        val name = c.getString(nameC) ?: continue
                        if (!isVideoName(name)) continue
                        val relParent = if (Build.VERSION.SDK_INT >= 29) {
                            val rel = c.getString(relC)?.trim('/') ?: ""
                            // Drop the bucket segment (the "root").
                            rel.split('/').drop(1).joinToString("/")
                        } else {
                            val parent = c.getString(relC)
                                ?.substringBeforeLast('/', "") ?: ""
                            val segs = parent.split('/').filter { it.isNotEmpty() }
                            // /storage/emulated/0/<bucket> itself is
                            // root-level; anything deeper lends its
                            // folder name.
                            if (segs.size <= 4) "" else segs.last()
                        }
                        raws += RawVideo(
                            name, relParent,
                            ContentUris.withAppendedId(collection, c.getLong(idC)).toString(),
                            c.getLong(modC) * 1000L,
                            c.getLong(sizeC)
                        )
                    }
                }
        } catch (e: Exception) {
            DiagLog.log("扫描", "本机视频：MediaStore 查询失败 ${e.message?.take(60)}")
            return ScanOutcome(emptyList(), 0)
        }
        DiagLog.log("扫描", "本机视频：索引 ${raws.size} 个文件" +
            if (devicePartialAccess(context)) "（部分媒体访问，仅选定项）" else "")
        return ScanOutcome(buildItems(source, raws, "本机视频"), 0)
    }

    // ---------- local (SAF) ----------

    private fun scanLocal(context: Context, source: MediaSource, gen: Int): ScanOutcome {
        // Absolute-path roots (the EmptyState one-tap test folder,
        // which lives in the app-specific directory and holds no
        // SAF grant) walk with java.io.File instead; content://
        // tree roots keep the DocumentFile walk below, untouched.
        if (source.root.startsWith("/")) return scanLocalFiles(source, gen)
        val root = DocumentFile.fromTreeUri(context, Uri.parse(source.root))
            ?: return ScanOutcome(emptyList(), 0)
        val raws = mutableListOf<RawVideo>()
        var skipped = 0
        val visited = HashSet<String>()
        fun walk(dir: DocumentFile, relParent: String, depth: Int) {
            if (depth > 16 || raws.size >= MAX_RAW_ITEMS) return
            if (!isCurrent(source.id, gen)) return
            if (!visited.add(dir.uri.toString()) || visited.size > MAX_DIRS) return
            // v0.14 fix ②: a directory that refuses to list skips
            // itself only, never the whole source.
            val files = try { dir.listFiles() } catch (_: Exception) { skipped++; return }
            for (f in files) {
                val name = f.name ?: continue
                if (f.isDirectory) {
                    walk(f, if (relParent.isEmpty()) name else "$relParent/$name", depth + 1)
                } else if (isVideoName(name) && raws.size < MAX_RAW_ITEMS) {
                    raws += RawVideo(name, relParent, f.uri.toString(), f.lastModified(), f.length())
                }
            }
        }
        walk(root, "", 0)
        return ScanOutcome(buildItems(source, raws, root.name ?: source.name), skipped)
    }

    /**
     * File-path twin of the DocumentFile walk above — same depth
     * cap (16), same relParent semantics ("" at the root, folder
     * names joined with '/' below it), same RawVideo fields, so
     * buildItems() classifies an absolute-path source identically
     * (episode aggregation included). The item uri IS the file's
     * absolute path. A directory that refuses to list skips itself
     * only, mirroring the DocumentFile branch's skipped count.
     */
    private fun scanLocalFiles(source: MediaSource, gen: Int): ScanOutcome {
        val rootDir = File(source.root)
        val raws = mutableListOf<RawVideo>()
        var skipped = 0
        val visited = HashSet<String>()
        fun walk(dir: File, relParent: String, depth: Int) {
            if (depth > 16 || raws.size >= MAX_RAW_ITEMS) return
            if (!isCurrent(source.id, gen)) return
            // Canonical path: a symlink back to an ancestor is
            // visited once, not once per depth level.
            val canon = try { dir.canonicalPath } catch (_: Exception) { dir.absolutePath }
            if (!visited.add(canon) || visited.size > MAX_DIRS) return
            val files = dir.listFiles()
            if (files == null) { skipped++; return }
            for (f in files) {
                val name = f.name
                if (f.isDirectory) {
                    walk(f, if (relParent.isEmpty()) name else "$relParent/$name", depth + 1)
                } else if (isVideoName(name) && raws.size < MAX_RAW_ITEMS) {
                    raws += RawVideo(name, relParent, f.absolutePath, f.lastModified(), f.length())
                }
            }
        }
        walk(rootDir, "", 0)
        return ScanOutcome(buildItems(source, raws, rootDir.name.ifEmpty { source.name }), skipped)
    }

    // ---------- SMB ----------

    private fun scanSmb(source: MediaSource, gen: Int): ScanOutcome {
        val root = parseSmbRoot(normalizeSmbRoot(source.root)) ?: throw IOException("SMB 地址不完整")
        val raws = mutableListOf<RawVideo>()
        var skipped = 0
        val rootName = root.path.substringAfterLast('/').ifEmpty { root.share }
        SmbNet.openShare(source).use { ses ->
            val winRoot = root.path.replace('/', '\\')
            // v0.14 (E): a manual address may point at ONE file, not a
            // folder — accept it as a single-item source.
            val rootIsFolder = try { ses.share.folderExists(winRoot) } catch (_: Exception) { true }
            if (!rootIsFolder) {
                val rootIsFile = try { ses.share.fileExists(winRoot) } catch (_: Exception) { false }
                if (rootIsFile) {
                    val name = root.path.substringAfterLast('/')
                    if (isVideoName(name)) {
                        var modified = 0L
                        var size = 0L
                        try {
                            val info = ses.share.getFileInformation(winRoot)
                            modified = info.basicInformation.lastWriteTime.toDate().time
                            size = info.standardInformation.endOfFile
                        } catch (_: Exception) {
                        }
                        raws += RawVideo(name, "", smbItemUri(source.id, root.share, root.path), modified, size)
                    }
                    return ScanOutcome(buildItems(source, raws, rootName), 0)
                }
                throw IOException("SMB 路径不存在：${root.path}")
            }
            fun relOf(slashPath: String): String =
                slashPath.removePrefix(root.path).trim('/')
            val visited = HashSet<String>()
            fun walk(slashPath: String, depth: Int) {
                if (depth > 16 || raws.size >= MAX_RAW_ITEMS) return
                if (!isCurrent(source.id, gen)) return
                // SMB paths are case-insensitive; a junction loop
                // revisits the same folder under another spelling.
                if (!visited.add(slashPath.lowercase()) || visited.size > MAX_DIRS) return
                // v0.14 fix ②: one unreadable directory skips itself
                // only (counted + reported); the ROOT failing still
                // fails the source so the Mine page shows the error.
                val entries = try {
                    ses.share.list(slashPath.replace('/', '\\'))
                } catch (e: Exception) {
                    if (depth == 0) throw e
                    skipped++
                    return
                }
                for (e in entries) {
                    val name = e.fileName ?: continue
                    if (name == "." || name == "..") continue
                    val child = if (slashPath.isEmpty()) name else "$slashPath/$name"
                    val isDir = (e.fileAttributes and 0x10L) != 0L
                    if (isDir) {
                        walk(child, depth + 1)
                    } else if (isVideoName(name) && raws.size < MAX_RAW_ITEMS) {
                        // The directory listing already carries the
                        // file size (endOfFile) — free data, v0.14.4.
                        raws += RawVideo(name, relOf(slashPath), smbItemUri(source.id, root.share, child),
                            e.lastWriteTime.toDate().time, e.endOfFile)
                    }
                }
            }
            walk(root.path, 0)
        }
        return ScanOutcome(buildItems(source, raws, rootName), skipped)
    }

    // ---------- WebDAV ----------

    /** v0.14: public — the hierarchical browser (Browse.kt) lists
     * WebDAV folders through the same PROPFIND path as the scanner. */
    data class DavEntry(
        val url: String, val name: String, val isDir: Boolean, val modified: Long,
        // v0.14.4: getcontentlength when the server reports it (0 = not reported).
        val size: Long = 0L
    )

    // SimpleDateFormat is not thread-safe and scans/browsing/
    // prefetch parse dates concurrently (TV F13): one set per thread.
    private val davDateFormats = ThreadLocal.withInitial {
        listOf(
            SimpleDateFormat("EEE, dd MMM yyyy HH:mm:ss zzz", Locale.US),
            SimpleDateFormat("EEE, dd MMM yyyy HH:mm:ss 'GMT'", Locale.US)
        ).onEach { it.timeZone = TimeZone.getTimeZone("GMT") }
    }

    private fun parseDavDate(s: String?): Long {
        if (s.isNullOrBlank()) return 0L
        for (f in davDateFormats.get()) {
            try { return f.parse(s.trim())?.time ?: 0L } catch (_: Exception) {}
        }
        return 0L
    }

    fun davClient(): OkHttpClient = OkHttpClient.Builder()
        .connectTimeout(20, TimeUnit.SECONDS)
        .readTimeout(60, TimeUnit.SECONDS)
        .build()

    fun propfind(client: OkHttpClient, source: MediaSource, dirUrl: String): List<DavEntry> {
        val body = "<?xml version=\"1.0\" encoding=\"utf-8\"?>" +
            "<propfind xmlns=\"DAV:\"><prop><resourcetype/><getlastmodified/><getcontentlength/></prop></propfind>"
        val req = Request.Builder()
            .url(normalizeDavUrlForRequest(dirUrl))
            .method("PROPFIND", body.toRequestBody("application/xml; charset=utf-8".toMediaType()))
            .header("Depth", "1")
            .apply { source.basicAuth()?.let { header("Authorization", it) } }
            .build()
        client.newCall(req).execute().use { resp ->
            if (!resp.isSuccessful && resp.code != 207) throw IOException("WebDAV 返回 ${resp.code}")
            val text = IoCaps.bodyText(resp.body, IoCaps.DAV_MAX)
                ?: throw IOException("WebDAV 响应过大")
            return parseMultistatus(source, text, dirUrl)
        }
    }

    private fun parseMultistatus(source: MediaSource, xml: String, dirUrl: String = source.root): List<DavEntry> {
        val base = Uri.parse(source.root)
        val origin = "${base.scheme}://${base.authority}"
        val parser = android.util.Xml.newPullParser().apply {
            setFeature(XmlPullParser.FEATURE_PROCESS_NAMESPACES, true)
            setInput(StringReader(xml))
        }
        val out = mutableListOf<DavEntry>()
        var droppedOffOrigin = 0
        var href: String? = null
        var isDir = false
        var modified = 0L
        var size = 0L
        var event = parser.eventType
        while (event != XmlPullParser.END_DOCUMENT) {
            when (event) {
                XmlPullParser.START_TAG -> when (parser.name) {
                    "response" -> { href = null; isDir = false; modified = 0L; size = 0L }
                    "href" -> href = parser.nextText()
                    "collection" -> isDir = true
                    "getlastmodified" -> modified = parseDavDate(parser.nextText())
                    "getcontentlength" -> size = parser.nextText()?.toLongOrNull() ?: 0L
                }
                XmlPullParser.END_TAG -> if (parser.name == "response") {
                    val h = href
                    if (!h.isNullOrBlank() && out.size < MAX_RAW_ITEMS + MAX_DIRS) {
                        // Relative hrefs (no leading slash) resolve
                        // against the request dir, scheme case is
                        // insignificant (TV F13); the same-origin
                        // gate below still applies to the result.
                        val url = when {
                            h.startsWith("http://", true) || h.startsWith("https://", true) -> h
                            h.startsWith("/") -> origin + h
                            else -> dirUrl.trimEnd('/') + "/" + h.removePrefix("./")
                        }
                        // v0.15.99: same-origin gate (audit network
                        // M1). An href pointing at another host is
                        // dropped: follow-up PROPFIND/GET requests
                        // carry this source's Basic credentials, and
                        // on a plaintext DAV source a LAN middlebox
                        // could otherwise inject an off-site href and
                        // harvest the NAS password.
                        if (url == origin || url.startsWith(origin + "/")) {
                            val decoded = Uri.decode(url)
                            val name = decoded.trimEnd('/').substringAfterLast('/')
                            out += DavEntry(url, name, isDir, modified, size)
                        } else {
                            droppedOffOrigin++
                            if (droppedOffOrigin == 1) {
                                DiagLog.log("扫描", "WebDAV 源返回了站外地址，已忽略（同源校验）")
                            }
                        }
                    }
                }
            }
            event = parser.next()
        }
        return out
    }

    private fun scanWebDav(source: MediaSource, gen: Int): ScanOutcome {
        val client = davClient()
        val raws = mutableListOf<RawVideo>()
        var skipped = 0
        fun norm(u: String) = u.trimEnd('/')
        val rootName = Uri.decode(norm(source.root)).substringAfterLast('/').ifEmpty { source.name }
        val visited = HashSet<String>()
        fun walk(dirUrl: String, relParent: String, depth: Int) {
            if (depth > 16 || raws.size >= MAX_RAW_ITEMS) return
            if (!isCurrent(source.id, gen)) return
            // Decoded+trimmed form: an href pointing back at a
            // parent/alias (possibly % encoded differently) is
            // walked once (bug-hunt C8).
            if (!visited.add(Uri.decode(norm(dirUrl))) || visited.size > MAX_DIRS) return
            // v0.14 fix ②: same rule as SMB — a subdirectory failure
            // skips that directory only; the root failing fails the
            // source (error stays visible on the Mine page).
            val entries = try {
                propfind(client, source, if (dirUrl.endsWith('/')) dirUrl else "$dirUrl/")
            } catch (e: Exception) {
                if (depth == 0) {
                    // v0.14 (E): the root may be ONE file (manual
                    // address add) — a PROPFIND on a file URL returns
                    // the file itself on most servers; if even that
                    // failed, treat a video-looking URL as the item.
                    val name = Uri.decode(norm(source.root)).substringAfterLast('/')
                    if (isVideoName(name)) {
                        raws += RawVideo(name, "", norm(source.root), 0L)
                        return
                    }
                    throw e
                }
                skipped++
                return
            }
            for (e in entries) {
                if (norm(e.url) == norm(dirUrl)) {
                    // v0.14 (E): the addressed resource itself is a
                    // file → single-item source.
                    if (depth == 0 && !e.isDir && isVideoName(e.name)) {
                        raws += RawVideo(e.name, "", e.url, e.modified, e.size)
                    }
                    continue
                }
                if (e.isDir) {
                    val childRel = if (relParent.isEmpty()) e.name else "$relParent/${e.name}"
                    walk(e.url, childRel, depth + 1)
                } else if (isVideoName(e.name) && raws.size < MAX_RAW_ITEMS) {
                    raws += RawVideo(e.name, relParent, e.url, e.modified, e.size)
                }
            }
        }
        walk(source.root, "", 0)
        return ScanOutcome(buildItems(source, raws, rootName), skipped)
    }
}

/**
 * v0.14 (D): per-item manual kind overrides, stored in a sidecar JSON
 * (the ItemState pattern) so rescans — which rebuild the library from
 * the transports — never wash them away. Key = ItemState's
 * "sourceId|uri". Priority at merge time: manual > source kind >
 * AUTO heuristics (see LibraryRules).
 */
object KindOverrides {
    private const val FILE_NAME = "kind_overrides.json"
    @Volatile private var cache: MutableMap<String, String>? = null

    @Synchronized
    private fun ensureLoaded(context: Context): MutableMap<String, String> {
        cache?.let { return it }
        val map = mutableMapOf<String, String>()
        try {
            val f = java.io.File(context.filesDir, FILE_NAME)
            run {
                val o = JSONObject(IoCaps.readSidecarText(f) ?: "{}")
                val keys = o.keys()
                while (keys.hasNext()) {
                    val k = keys.next()
                    map[k] = o.getString(k)
                }
            }
        } catch (_: Exception) { }
        cache = map
        return map
    }

    @Synchronized
    private fun persist(context: Context) {
        try {
            val o = JSONObject()
            for ((k, v) in ensureLoaded(context)) o.put(k, v)
            IoCaps.writeTextAtomic(java.io.File(context.filesDir, FILE_NAME), o.toString())
        } catch (_: Exception) { }
    }

    fun overrideFor(context: Context, key: String): SourceKind? =
        when (ensureLoaded(context)[key]) {
            "MOVIE" -> SourceKind.MOVIE
            "SHOW" -> SourceKind.SHOW
            else -> null
        }

    /** kind == null clears the override (back to 自动）. */
    fun set(context: Context, key: String, kind: SourceKind?) =
        setAll(context, listOf(key), kind)

    /** E5: batch form — one persist for a whole show's episodes
     * instead of a full file rewrite per episode. */
    @Synchronized
    fun setAll(context: Context, keys: List<String>, kind: SourceKind?) {
        val map = ensureLoaded(context)
        var changed = false
        for (key in keys) {
            if (kind == null) changed = map.remove(key) != null || changed
            else if (map[key] != kind.name) { map[key] = kind.name; changed = true }
        }
        if (changed) persist(context)
    }
}

/**
 * v0.14.19: per-item manual poster overrides — the user's own pick
 * from the detail page's poster picker, stored as the full image
 * URL in a sidecar JSON (the KindOverrides pattern). Priority in
 * CoverArt.resolve: manual poster > every automatic stage, and
 * rescans never wash it away. Key = ItemState's "sourceId|uri".
 */
object PosterOverrides {
    private const val FILE_NAME = "poster_overrides.json"
    @Volatile private var cache: MutableMap<String, String>? = null

    @Synchronized
    private fun ensureLoaded(context: Context): MutableMap<String, String> {
        cache?.let { return it }
        val map = mutableMapOf<String, String>()
        try {
            val f = java.io.File(context.filesDir, FILE_NAME)
            run {
                val o = JSONObject(IoCaps.readSidecarText(f) ?: "{}")
                val keys = o.keys()
                while (keys.hasNext()) {
                    val k = keys.next()
                    map[k] = o.getString(k)
                }
            }
        } catch (_: Exception) { }
        cache = map
        return map
    }

    @Synchronized
    private fun persist(context: Context) {
        try {
            val o = JSONObject()
            for ((k, v) in ensureLoaded(context)) o.put(k, v)
            IoCaps.writeTextAtomic(java.io.File(context.filesDir, FILE_NAME), o.toString())
        } catch (_: Exception) { }
    }

    fun urlFor(context: Context, key: String): String? =
        ensureLoaded(context)[key]?.takeIf { it.isNotBlank() }

    /** url == null clears the override (back to the automatic chain). */
    fun set(context: Context, key: String, url: String?) =
        setAll(context, listOf(key), url)

    /** E5: batch form, one persist for all keys. */
    @Synchronized
    fun setAll(context: Context, keys: List<String>, url: String?) {
        val map = ensureLoaded(context)
        var changed = false
        for (key in keys) {
            if (url == null) changed = map.remove(key) != null || changed
            else if (map[key] != url) { map[key] = url; changed = true }
        }
        if (changed) persist(context)
    }
}

/**
 * v0.14 (E): manually added list entries ("添加到列表" from browsing,
 * or a hand-typed address). Pinned in their own sidecar JSON: a pin
 * wins over a scanned item with the same uri, and rescans never
 * remove pins — only an explicit delete does (long-press in the
 * library → 移除手动条目 happens through unpin()).
 */
object ManualPins {
    private const val FILE_NAME = "manual_pins.json"
    @Volatile private var cache: MutableList<VideoItem>? = null

    @Synchronized
    private fun ensureLoaded(context: Context): MutableList<VideoItem> {
        cache?.let { return it }
        val list = mutableListOf<VideoItem>()
        try {
            val f = java.io.File(context.filesDir, FILE_NAME)
            run {
                val arr = JSONArray(IoCaps.readSidecarText(f) ?: "[]")
                for (i in 0 until arr.length()) {
                    val o = try { arr.getJSONObject(i) } catch (_: Exception) { continue }
                    if (o.optString("uri").isEmpty()) continue
                    list += VideoItem(
                        uri = o.getString("uri"),
                        title = o.getString("title"),
                        kind = if (o.optString("kind") == "EPISODE") Kind.EPISODE else Kind.MOVIE,
                        showName = o.optString("showName").ifEmpty { null },
                        season = if (o.has("season") && !o.isNull("season")) o.getInt("season") else null,
                        episode = if (o.has("episode") && !o.isNull("episode")) o.getInt("episode") else null,
                        modified = o.optLong("modified"),
                        sourceId = o.optString("sourceId")
                    )
                }
            }
        } catch (_: Exception) { }
        cache = list
        return list
    }

    @Synchronized
    private fun persist(context: Context) {
        try {
            val arr = JSONArray()
            for (item in ensureLoaded(context)) {
                arr.put(JSONObject().apply {
                    put("uri", item.uri); put("title", item.title)
                    put("kind", item.kind.name)
                    put("showName", item.showName ?: JSONObject.NULL)
                    if (item.season != null) put("season", item.season) else put("season", JSONObject.NULL)
                    if (item.episode != null) put("episode", item.episode) else put("episode", JSONObject.NULL)
                    put("modified", item.modified); put("sourceId", item.sourceId)
                })
            }
            IoCaps.writeTextAtomic(java.io.File(context.filesDir, FILE_NAME), arr.toString())
        } catch (_: Exception) { }
    }

    fun all(context: Context): List<VideoItem> = ensureLoaded(context).toList()

    /** Pin (or re-pin) items; an existing pin with the same uri is replaced. */
    fun pin(context: Context, items: List<VideoItem>) {
        if (items.isEmpty()) return
        val list = ensureLoaded(context)
        val uris = items.map { it.uri }.toSet()
        list.removeAll { it.uri in uris }
        list += items
        persist(context)
    }

    fun unpin(context: Context, uri: String) {
        val list = ensureLoaded(context)
        if (list.removeAll { it.uri == uri }) persist(context)
    }

    /** v0.14.7: bulk-remove pins matching [predicate] in one persist;
     * returns how many went. Backs the delete-source sweep (a source's
     * pins leave with the source). */
    fun removeIf(context: Context, predicate: (VideoItem) -> Boolean): Int {
        val list = ensureLoaded(context)
        val before = list.size
        list.removeAll(predicate)
        val removed = before - list.size
        if (removed > 0) persist(context)
        return removed
    }

    fun isPinned(context: Context, uri: String): Boolean =
        ensureLoaded(context).any { it.uri == uri }
}

data class HiddenPath(
    /** Decoded folder uri (no trailing slash) — or, when [file] is
     * true, the decoded uri of ONE file (v0.15.74). */
    val prefix: String,
    /** Display name (last segment of [prefix]). */
    val name: String,
    val hiddenAt: Long,
    /** v0.15.74: true = this record excludes exactly one file
     * (exact match only, never a prefix); false = folder record
     * (prefix match, the v0.14.7 behaviour). Old json without the
     * field loads as a folder record. */
    val file: Boolean = false
)

/**
 * v0.14.7: the library's subtraction — folder-path exclusions, the
 * counterpart of ManualPins. The user asked for removal by whole
 * folder path, not per file ("我要的是整个文件夹路径"), and it must
 * be reversible at any time ("突然换错不就没办法改了嘛").
 *
 * A record suppresses every item whose decoded uri sits under
 * [HiddenPath.prefix]. Exclusion beats pins ON PURPOSE: a pinned item
 * under an excluded folder is only hidden, never unpinned, so
 * restoring the path brings everything back exactly as it was (pins
 * and kind overrides are untouched). Records live in
 * filesDir/hidden_paths.json, same sidecar pattern as the other
 * stores. All comparisons run on the Uri.decode()d form — the
 * PlayQueue convention, so SMB / WebDAV / SAF uris agree.
 */
object HiddenPaths {
    private const val FILE_NAME = "hidden_paths.json"

    @Volatile
    private var cache: MutableList<HiddenPath>? = null

    @Synchronized
    private fun ensureLoaded(context: Context): MutableList<HiddenPath> {
        cache?.let { return it }
        val list = mutableListOf<HiddenPath>()
        try {
            val file = java.io.File(context.filesDir, FILE_NAME)
            run {
                val arr = JSONArray(IoCaps.readSidecarText(file) ?: "[]")
                for (i in 0 until arr.length()) {
                    val o = arr.getJSONObject(i)
                    val prefix = o.optString("prefix")
                    if (prefix.isEmpty()) continue
                    list += HiddenPath(
                        prefix = prefix,
                        name = o.optString("name").ifEmpty { folderName(prefix) },
                        hiddenAt = o.optLong("hiddenAt"),
                        file = o.optBoolean("file")
                    )
                }
            }
        } catch (_: Exception) { }
        cache = list
        return list
    }

    @Synchronized
    private fun persist(context: Context) {
        try {
            val arr = JSONArray()
            for (hp in cache.orEmpty()) {
                arr.put(JSONObject().apply {
                    put("prefix", hp.prefix)
                    put("name", hp.name)
                    put("hiddenAt", hp.hiddenAt)
                    put("file", hp.file)
                })
            }
            IoCaps.writeTextAtomic(java.io.File(context.filesDir, FILE_NAME), arr.toString())
        } catch (_: Exception) { }
    }

    /** All exclusion records, most recently hidden first. */
    fun all(context: Context): List<HiddenPath> =
        ensureLoaded(context).sortedByDescending { it.hiddenAt }

    fun isEmpty(context: Context): Boolean = ensureLoaded(context).isEmpty()

    /** Parent folder of an item uri, decoded ("" when there is none). */
    fun folderOf(uri: String): String =
        Uri.decode(uri).substringBeforeLast('/', "")

    fun folderName(prefix: String): String =
        prefix.substringAfterLast('/').ifEmpty { prefix }

    /** True when [uri] (raw or decoded) sits inside [folder]. */
    fun isUnderFolder(uri: String, folder: String): Boolean {
        if (folder.isEmpty()) return false
        val decoded = Uri.decode(uri)
        return decoded == folder || decoded.startsWith(folder + "/")
    }

    /** True when [uri] is excluded: exact match against a file
     * record, or under any excluded folder. */
    fun isExcluded(context: Context, uri: String): Boolean {
        val list = ensureLoaded(context)
        if (list.isEmpty()) return false
        val decoded = Uri.decode(uri)
        return list.any { hp ->
            if (hp.file) decoded == hp.prefix
            else decoded == hp.prefix || decoded.startsWith(hp.prefix + "/")
        }
    }

    /** v0.15.74: hide exactly one file. Its folder and siblings are
     * untouched; progress / posters keyed by the uri are kept, so a
     * restore brings the file back exactly as it was. */
    fun hideFile(context: Context, uri: String) {
        val decoded = Uri.decode(uri)
        if (decoded.isEmpty()) return
        val list = ensureLoaded(context)
        if (list.any { it.file && it.prefix == decoded }) return
        val name = decoded.substringAfterLast('/').ifEmpty { decoded }
        list += HiddenPath(decoded, name, System.currentTimeMillis(), file = true)
        persist(context)
        DiagLog.log("片库", "移除单个视频 $name（$decoded）")
    }

    /** Hide a whole folder. Re-hiding the same folder is a no-op. */
    fun hideFolder(context: Context, prefix: String) {
        if (prefix.isEmpty()) return
        val list = ensureLoaded(context)
        if (list.any { it.prefix == prefix }) return
        list += HiddenPath(prefix, folderName(prefix), System.currentTimeMillis())
        persist(context)
        DiagLog.log("片库", "移除文件夹 ${folderName(prefix)}（$prefix）")
    }

    fun restore(context: Context, prefix: String) {
        val list = ensureLoaded(context)
        if (list.removeAll { it.prefix == prefix }) {
            persist(context)
            DiagLog.log("片库", "恢复文件夹 $prefix")
        }
    }

    /** v0.14.8: delete the record outright — the user's word for it in
     * the 已移除条目 section. Mechanically the same removal as
     * [restore] (the record IS the hiding mechanism, so the folder
     * returns to the library either way), but logged as a deletion so
     * the diag log keeps the user's intent straight. */
    fun deleteRecord(context: Context, prefix: String) {
        val list = ensureLoaded(context)
        if (list.removeAll { it.prefix == prefix }) {
            persist(context)
            DiagLog.log("片库", "删除移除记录 $prefix")
        }
    }

    fun restoreAll(context: Context) {
        val list = ensureLoaded(context)
        if (list.isNotEmpty()) {
            list.clear()
            persist(context)
            DiagLog.log("片库", "恢复全部已移除文件夹")
        }
    }

    /**
     * Drop exclusion records that live under [source]'s root. Used
     * when the source itself is deleted: the source is gone, so its
     * records could never match anything again. Returns the count.
     */
    fun clearUnderSource(context: Context, source: MediaSource): Int {
        val list = ensureLoaded(context)
        val before = list.size
        // v0.15.99: prefixes naming another LIVE source are not
        // this source's to sweep (see SourcePaths.belongsToSource).
        val liveIds = Sources.load(context).map { it.id }.toSet()
        list.removeAll { SourcePaths.prefixUnderSource(it.prefix, source, liveIds) }
        val removed = before - list.size
        if (removed > 0) persist(context)
        return removed
    }
}

/**
 * v0.14.7: which source a stored item / folder path belongs to —
 * backs the delete-source sweep. Matching is always against the
 * source's FULL root path, never truncated at host/share level: an
 * item belongs only when its full path equals or sits under the
 * complete root (share + subpath for SMB, full base URL for WebDAV,
 * tree document path for local). Comparisons run decoded.
 */
object SourcePaths {

    /**
     * A pin belongs to [source] when it was pinned from that source
     * (sourceId match) or its uri sits under the source's full root
     * path — the second arm catches pins whose source was deleted and
     * re-added under a new id ("两套账" cleanup).
     */
    fun belongsToSource(
        item: VideoItem, source: MediaSource, liveIds: Set<String> = emptySet()
    ): Boolean {
        if (item.sourceId.isNotEmpty()) {
            if (item.sourceId == source.id) return true
            // v0.15.99: the pin belongs to another source that is
            // still alive — never sweep it by path resemblance
            // (audit network M3: two servers with a same-named
            // share used to eat each other's pins on delete). The
            // path arm below exists only for pins whose source is
            // GONE (deleted and re-added under a new id).
            if (item.sourceId in liveIds) return false
        }
        return uriWithinRoot(Uri.decode(item.uri), source, liveIds)
    }

    /** True when the exclusion folder [prefix] (decoded form, as
     * HiddenPaths stores it) is the source root or sits under it. */
    fun prefixUnderSource(
        prefix: String, source: MediaSource, liveIds: Set<String> = emptySet()
    ): Boolean = uriWithinRoot(prefix, source, liveIds)

    private fun within(path: String, base: String): Boolean =
        base.isNotEmpty() && (path == base || path.startsWith(base + "/"))

    private fun uriWithinRoot(
        decodedUri: String, source: MediaSource, liveIds: Set<String> = emptySet()
    ): Boolean =
        when (source.type) {
            SourceType.SMB -> {
                val root = parseSmbRoot(source.root)
                when {
                    root == null -> false
                    // Same source instance: the id segment names it.
                    decodedUri.startsWith("cinema-smb://${source.id}/") -> true
                    else -> {
                        // v0.15.99: a cinema-smb uri naming another
                        // LIVE source is never swept by path
                        // resemblance (audit network M3).
                        val embeddedId = decodedUri
                            .removePrefix("cinema-smb://")
                            .substringBefore('/', "")
                        val foreignLive = embeddedId.isNotEmpty() &&
                            embeddedId != source.id && embeddedId in liveIds
                        val part = smbPathPart(decodedUri)
                        val base = "/" + root.share +
                            if (root.path.isEmpty()) "" else "/" + root.path
                        !foreignLive && part != null && within(part, base)
                    }
                }
            }
            SourceType.WEBDAV -> {
                val base = Uri.decode(source.root).trimEnd('/')
                within(decodedUri, base)
            }
            SourceType.LOCAL -> {
                val doc = decodedUri.substringAfter("/document/", "")
                val base = localRootBase(Uri.decode(source.root))
                doc.isNotEmpty() && base != null && within(doc, base)
            }
            // The built-in source is never deleted, so nothing is
            // ever swept "under" it.
            SourceType.DEVICE -> false
        }

    /** "/share/sub/file" part of a decoded cinema-smb uri. */
    private fun smbPathPart(decodedUri: String): String? {
        if (!decodedUri.startsWith("cinema-smb://")) return null
        val rest = decodedUri.substring("cinema-smb://".length)
        val slash = rest.indexOf('/')
        return if (slash < 0) null else rest.substring(slash)
    }

    /**
     * The comparable document path of a local tree root: the part
     * after "/document/" when the root is a document uri, else the
     * part after "/tree/" (a picked tree's id heads every document
     * path under it).
     */
    private fun localRootBase(decodedRoot: String): String? {
        val doc = decodedRoot.substringAfter("/document/", "")
        if (doc.isNotEmpty()) return doc
        val tree = decodedRoot.substringAfter("/tree/", "")
        return tree.ifEmpty { null }
    }
}

/**
 * v0.14: the merge that turns raw scan output into the library the
 * pages show. Pins join (and shadow same-uri scan results); manual
 * kind overrides then re-classify in place. Called after every scan
 * and after every override/pin change — pure in-memory work, no IO
 * beyond the tiny sidecar reads.
 */
object LibraryRules {
    fun apply(context: Context, scanned: List<VideoItem>): List<VideoItem> {
        val pins = ManualPins.all(context)
        val pinUris = pins.map { it.uri }.toSet()
        // One entry per (sourceId, uri): duplicate rows crash
        // Lazy containers keyed by uri (bug-hunt C1) and double
        // every shelf. Pins still shadow same-uri scan results.
        val merged = (scanned.filter { it.uri !in pinUris } + pins)
            .distinctBy { it.sourceId + "|" + it.uri }
        val classified = merged.map { item ->
            when (KindOverrides.overrideFor(context, ItemState.key(item))) {
                SourceKind.MOVIE ->
                    if (item.kind == Kind.MOVIE) item
                    else item.copy(kind = Kind.MOVIE, showName = null, season = null, episode = null)
                SourceKind.SHOW ->
                    if (item.kind == Kind.EPISODE && item.showName != null) item
                    else {
                        val parent = Uri.decode(item.uri).substringBeforeLast('/', "")
                            .substringAfterLast('/').substringAfterLast(':', "")
                        val guessed = Scanner.cleanTitle(parent).ifEmpty { "剧集" }
                        val (s, e) = Scanner.parseSeasonEpisode(item.title, "")
                        item.copy(
                            kind = Kind.EPISODE,
                            showName = item.showName ?: guessed,
                            season = item.season ?: s,
                            episode = item.episode ?: e
                        )
                    }
                else -> item
            }
        }
        // v0.14.7: folder-path exclusions filter LAST, after the merge
        // and classification — they win over pins on purpose (a pin
        // under an excluded folder is suppressed, never deleted, so
        // restoring the path in 「我的」 brings it back as-is). Every
        // page reads this one list, so home / 电影 / 剧集 / search /
        // ratings all lose the folder together.
        if (HiddenPaths.isEmpty(context)) return classified
        return classified.filter { !HiddenPaths.isExcluded(context, it.uri) }
    }

    /**
     * Re-classify items being pinned with the kind the user picked in
     * the add flow. [rootName] names a show for files pinned loose
     * from a folder (they take the folder's name).
     */
    fun withKind(items: List<VideoItem>, kind: SourceKind, rootName: String): List<VideoItem> =
        when (kind) {
            SourceKind.AUTO -> items
            SourceKind.MOVIE -> items.map {
                it.copy(kind = Kind.MOVIE, showName = null, season = null, episode = null)
            }
            SourceKind.SHOW -> items.map {
                if (it.kind == Kind.EPISODE && it.showName != null) it
                else {
                    val (s, e) = Scanner.parseSeasonEpisode(it.title, "")
                    it.copy(
                        kind = Kind.EPISODE,
                        showName = it.showName ?: rootName.ifBlank { "剧集" },
                        season = it.season ?: s, episode = it.episode ?: e
                    )
                }
            }
        }
}

/**
 * v0.12.3: the ONE play-queue builder every entry point converges on
 * (home / movies / shows / detail / search / history all funnel into
 * it — previously each site invented its own queue and plain movies
 * always ended up alone, so the player's next/prev buttons were dead
 * and no queue was ever visible).
 *
 * Rules (MX-style folder queue, with the show rule on top):
 *  - EPISODE: the whole show wins (same source + showName, season /
 *    episode order) — even if a show's files span folders.
 *  - Anything else: folder queue = same source + same parent folder,
 *    natural filename order. "Parent folder" is the item uri minus
 *    its last segment, compared on the Uri.decode()d form so all
 *    three transports agree: SAF content uris hide the path inside
 *    an encoded document id (%2F), SMB uris are cinema-smb:// with
 *    encoded segments, WebDAV uris are plain URLs.
 */
object PlayQueue {

    private fun parentKey(uri: String): String =
        Uri.decode(uri).substringBeforeLast('/', "")

    private fun fileName(uri: String): String =
        Uri.decode(uri).substringAfterLast('/')

    /** Digit-run-aware, case-insensitive compare ("ep2" < "ep10"). */
    private fun naturalCompare(a: String, b: String): Int {
        var i = 0
        var j = 0
        while (i < a.length && j < b.length) {
            val ca = a[i]
            val cb = b[j]
            if (ca.isDigit() && cb.isDigit()) {
                var ei = i
                while (ei < a.length && a[ei].isDigit()) ei++
                var ej = j
                while (ej < b.length && b[ej].isDigit()) ej++
                val na = a.substring(i, ei).trimStart('0')
                val nb = b.substring(j, ej).trimStart('0')
                if (na.length != nb.length) return na.length - nb.length
                val c = na.compareTo(nb)
                if (c != 0) return c
                if (ei - i != ej - j) return (ei - i) - (ej - j)
                i = ei
                j = ej
            } else {
                val c = ca.lowercaseChar().compareTo(cb.lowercaseChar())
                if (c != 0) return c
                i++
                j++
            }
        }
        return (a.length - i) - (b.length - j)
    }

    /**
     * v0.14.11: the ONE episode order every list and the play queue
     * share — season asc, episode asc with UNPARSED episodes last
     * (they used to sort as 0; with all-null ties the list stayed in
     * raw directory order), then natural filename order as the final
     * tiebreak so the result never depends on enumeration order.
     */
    val EPISODE_ORDER: Comparator<VideoItem> =
        compareBy<VideoItem> { it.season ?: 0 }
            .thenBy { it.episode ?: Int.MAX_VALUE }
            .thenComparator { x, y -> naturalCompare(fileName(x.uri), fileName(y.uri)) }

    fun queueFor(items: List<VideoItem>, item: VideoItem): List<VideoItem> {
        if (item.kind == Kind.EPISODE) {
            val eps = items.filter {
                it.kind == Kind.EPISODE && it.showName == item.showName && it.sourceId == item.sourceId
            }.sortedWith(EPISODE_ORDER)
            if (eps.isNotEmpty()) return eps
        }
        val parent = parentKey(item.uri)
        val mates = items.filter { it.sourceId == item.sourceId && parentKey(it.uri) == parent }
            .sortedWith(Comparator { x, y -> naturalCompare(fileName(x.uri), fileName(y.uri)) })
        return mates.ifEmpty { listOf(item) }
    }
}

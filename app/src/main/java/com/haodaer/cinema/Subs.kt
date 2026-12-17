package com.haodaer.cinema

import android.content.Context
import android.net.Uri
import android.provider.DocumentsContract
import androidx.media3.common.C
import androidx.media3.common.MediaItem
import okhttp3.Cookie
import okhttp3.CookieJar
import okhttp3.HttpUrl
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONObject
import java.io.File
import java.io.FileOutputStream
import java.net.URLEncoder
import java.security.MessageDigest
import java.util.EnumSet
import java.util.concurrent.TimeUnit
import java.util.zip.ZipInputStream
import com.hierynomus.msdtyp.AccessMask
import com.hierynomus.mssmb2.SMB2CreateDisposition
import com.hierynomus.mssmb2.SMB2CreateOptions
import com.hierynomus.mssmb2.SMB2ShareAccess

/**
 * Subtitle completion (v0.10, item H):
 *
 * 1. EXTERNAL sidecar subtitles: for each video, probe the SAME directory
 *    for "<name>.srt/.ass/.ssa/.vtt" plus language-suffix variants
 *    (<name>.zh.srt, <name>.chs.ass, …) on all three source kinds —
 *    SAF local (probe by constructed document Uri, like CoverArt),
 *    SMB (fileExists probe + download into the subs cache, mounted as a
 *    local file Uri), WebDAV (GET probe = the download itself).
 *    Found files become MediaItem.SubtitleConfigurations; the best
 *    Chinese one carries SELECTION_FLAG_DEFAULT so the existing
 *    字幕优先中文 preference picks 外挂中文 > 内嵌中文 > 其它 through
 *    Media3's normal track selection.
 *
 * 2. ONLINE subtitles (v0.16.1: four sources, picked per search in the
 *    player pages): ASSRT stays the main source (api.assrt.net, official
 *    API; a free user token is required and lives in Prefs next to the
 *    TMDB key). Backups: OpenSubtitles (official REST API, the user's
 *    own free consumer key in Prefs; strong on English subs, weak on
 *    Chinese), SubHD (no API — search/detail HTML scrape + its
 *    prepare-download JSON endpoint, verified live 2026-11-22; the
 *    site throttles downloads, so failures stay soft), and 字幕库 /
 *    zimuku (EXPERIMENTAL: every known domain answers with the site's
 *    firewall/verification page from app-like clients — verified again
 *    2026-11-22 — so it is best-effort behind a 10-minute circuit
 *    breaker and must never block the other sources). Downloaded
 *    archives are unpacked (zip only) into filesDir/subs/<video key>/
 *    and attached immediately; the same folder is re-attached
 *    automatically on the next play of that video.
 *
 * .ass/.ssa files are parsed by Media3's SsaParser: dialogue text shows,
 * styling/effects are presented as plain text.
 */
object Subs {
    /** ASSRT API host (constant so a future domain change is one edit). */
    const val ASSRT_API = "https://api.assrt.net"

    /** OpenSubtitles REST API base (v0.16.1). */
    const val OPENSUB_API = "https://api.opensubtitles.com/api/v1"

    private val EXTS = listOf("srt", "ass", "ssa", "vtt")

    /** Language suffixes probed between the video base name and the ext,
     * Chinese variants first ("" = plain same-name file). */
    private val SUFFIXES = listOf(
        "", ".zh", ".chs", ".cht", ".zh-cn", ".zh-tw", ".zh_cn", ".chi", ".zho",
        ".sc", ".tc", ".简体", ".繁体", ".中英", ".eng", ".en"
    )

    private val client: OkHttpClient = OkHttpClient.Builder()
        .connectTimeout(10, TimeUnit.SECONDS)
        .readTimeout(10, TimeUnit.SECONDS)
        .build()

    private const val UA =
        "Mozilla/5.0 (Linux; Android 14; Redmi K70 Ultra) AppleWebKit/537.36 Chrome/120 Mobile Safari/537.36"

    fun mimeFor(ext: String): String? = when (ext.lowercase()) {
        "srt" -> "application/x-subrip"
        "ass", "ssa" -> "text/x-ssa"
        "vtt" -> "text/vtt"
        else -> null
    }

    private fun isChineseSuffix(suffix: String): Boolean {
        val s = suffix.lowercase()
        return s.isEmpty() || s.contains("zh") || s.contains("ch") ||
            s.contains("简") || s.contains("繁") || s.contains("中") ||
            s == ".sc" || s == ".tc"
    }

    private fun keyOf(videoUri: String): String {
        val digest = MessageDigest.getInstance("SHA-256").digest(videoUri.toByteArray())
        return digest.joinToString("") { "%02x".format(it) }.take(16)
    }

    /** Per-video folder holding downloaded (SMB/WebDAV/online) subtitle files. */
    fun cacheDir(context: Context, videoUri: String): File =
        File(context.filesDir, "subs/${keyOf(videoUri)}").apply { mkdirs() }

    private fun config(
        uri: Uri, fileName: String, chinese: Boolean, preferred: Boolean
    ): MediaItem.SubtitleConfiguration {
        val ext = fileName.substringAfterLast('.', "")
        val b = MediaItem.SubtitleConfiguration.Builder(uri)
            .setMimeType(mimeFor(ext))
            .setLabel(fileName)
        if (chinese) b.setLanguage("zh")
        if (preferred) b.setSelectionFlags(C.SELECTION_FLAG_DEFAULT)
        return b.build()
    }

    /** Rank found sidecars: plain same-name Chinese > suffixed Chinese >
     * others; exactly the first Chinese entry (if any) is "preferred". */
    private fun rankConfigs(
        found: List<Triple<Uri, String, String>> // uri, fileName, suffix
    ): List<MediaItem.SubtitleConfiguration> {
        val sorted = found.sortedWith(
            compareByDescending<Triple<Uri, String, String>> { isChineseSuffix(it.third) }
                .thenBy { it.third.length }
        )
        var preferredUsed = false
        return sorted.map { (uri, name, suffix) ->
            val zh = isChineseSuffix(suffix)
            val preferred = zh && !preferredUsed
            if (preferred) preferredUsed = true
            config(uri, name, zh, preferred)
        }
    }

    /**
     * All subtitle configurations for one video: cached online downloads
     * first (explicitly chosen by the user once), then same-directory
     * sidecars. Blocking IO — call off the main thread.
     */
    fun configsFor(
        context: Context, source: MediaSource?, videoUri: String
    ): List<MediaItem.SubtitleConfiguration> {
        val out = mutableListOf<MediaItem.SubtitleConfiguration>()
        out += cachedDownloaded(context, videoUri)
        out += try {
            when {
                videoUri.startsWith("content://") -> safSidecars(context, videoUri)
                videoUri.startsWith("cinema-smb://") && source != null ->
                    smbSidecars(context, source, videoUri)
                videoUri.startsWith("http") -> davSidecars(context, source, videoUri)
                else -> emptyList()
            }
        } catch (_: Exception) {
            emptyList()
        }
        return out
    }

    /** Subtitle files previously downloaded for this video (online search
     * or a network sidecar), re-attached automatically on every play. */
    fun cachedDownloaded(
        context: Context, videoUri: String
    ): List<MediaItem.SubtitleConfiguration> {
        val dir = cacheDir(context, videoUri)
        val files = dir.listFiles()
            ?.filter { mimeFor(it.extension) != null }
            ?.sortedBy { it.name }
            ?: return emptyList()
        var preferredUsed = false
        return files.map { f ->
            val zhName = f.name.lowercase().let {
                it.contains("zh") || it.contains("chs") || it.contains("cht") ||
                    it.contains("简") || it.contains("繁") || it.contains("中") || !it.contains("eng")
            }
            val preferred = zhName && !preferredUsed
            if (preferred) preferredUsed = true
            config(Uri.fromFile(f), f.name, zhName, preferred)
        }
    }

    // ---------- SAF local: probe candidate document Uris (CoverArt-style) ----------

    private fun safSidecars(context: Context, videoUri: String): List<MediaItem.SubtitleConfiguration> {
        val itemUri = Uri.parse(videoUri)
        val docId = try { DocumentsContract.getDocumentId(itemUri) } catch (_: Exception) {
            return emptyList()
        }
        val parent = docId.substringBeforeLast('/', "")
        val base = docId.substringAfterLast('/').substringBeforeLast('.')
        if (base.isEmpty()) return emptyList()
        val found = mutableListOf<Triple<Uri, String, String>>()
        for (suffix in SUFFIXES) {
            for (ext in EXTS) {
                val name = "$base$suffix.$ext"
                val candId = if (parent.isEmpty()) name else "$parent/$name"
                val candUri = try {
                    DocumentsContract.buildDocumentUriUsingTree(itemUri, candId)
                } catch (_: Exception) {
                    continue
                }
                val exists = try {
                    context.contentResolver.query(
                        candUri, arrayOf(DocumentsContract.Document.COLUMN_DOCUMENT_ID),
                        null, null, null
                    )?.use { it.moveToFirst() } == true
                } catch (_: Exception) {
                    false
                }
                if (exists) found += Triple(candUri, name, suffix)
            }
        }
        return rankConfigs(found)
    }

    // ---------- SMB: probe + download into the subs cache ----------

    private fun smbSidecars(
        context: Context, source: MediaSource, videoUri: String
    ): List<MediaItem.SubtitleConfiguration> {
        val parsed = parseSmbItemUri(videoUri) ?: return emptyList()
        val (_, shareName, path) = parsed
        val parent = path.substringBeforeLast('/', "")
        val base = path.substringAfterLast('/').substringBeforeLast('.')
        if (base.isEmpty()) return emptyList()
        val dir = cacheDir(context, videoUri)
        val found = mutableListOf<Triple<Uri, String, String>>()
        SmbNet.openShare(source, shareName).use { ses ->
            for (suffix in SUFFIXES) {
                for (ext in EXTS) {
                    val name = "$base$suffix.$ext"
                    val rel = if (parent.isEmpty()) name else "$parent/$name"
                    val winPath = rel.replace('/', '\\')
                    val exists = try { ses.share.fileExists(winPath) } catch (_: Exception) { false }
                    if (!exists) continue
                    val local = File(dir, name)
                    if (!local.exists() || local.length() == 0L) {
                        if (!downloadSmbFile(ses, winPath, local)) continue
                    }
                    found += Triple(Uri.fromFile(local), name, suffix)
                }
            }
        }
        return rankConfigs(found)
    }

    private fun downloadSmbFile(
        ses: SmbSession, winPath: String, out: File
    ): Boolean {
        val size = try {
            ses.share.getFileInformation(winPath).standardInformation.endOfFile
        } catch (_: Exception) {
            return false
        }
        if (size <= 0 || size > 4 * 1024 * 1024) return false // subtitles are small
        val f = try {
            ses.share.openFile(
                winPath,
                EnumSet.of(AccessMask.GENERIC_READ),
                null,
                EnumSet.of(SMB2ShareAccess.FILE_SHARE_READ),
                SMB2CreateDisposition.FILE_OPEN,
                EnumSet.noneOf(SMB2CreateOptions::class.java)
            )
        } catch (_: Exception) {
            return false
        }
        return try {
            val reader = SmbBufferedReader(f, size)
            val buf = ByteArray(128 * 1024)
            var pos = 0L
            FileOutputStream(out).use { o ->
                while (pos < size) {
                    val n = reader.readAt(pos, buf, 0, buf.size)
                    if (n <= 0) break
                    o.write(buf, 0, n)
                    pos += n
                }
            }
            // v0.15.99: a short read (server EOF mid-file) used to
            // count as success — the truncated subtitle was cached
            // and mounted forever (audit network L7). Only a full
            // read is a success; a partial file is deleted, exactly
            // like the exception path below.
            if (pos >= size && out.length() > 0) {
                true
            } else {
                try { out.delete() } catch (_: Exception) {}
                false
            }
        } catch (_: Exception) {
            // v0.14.1: a probe can now be cancelled mid-download
            // (superseded by a newer item's probe) — never leave a
            // truncated file behind, or the next probe would mistake
            // it for a complete cached subtitle and mount garbage.
            try { out.delete() } catch (_: Exception) {}
            false
        } finally {
            try { f.close() } catch (_: Exception) {}
        }
    }

    // ---------- WebDAV / plain http: the probe GET is the download ----------

    private fun davSidecars(
        context: Context, source: MediaSource?, videoUri: String
    ): List<MediaItem.SubtitleConfiguration> {
        if (videoUri.contains('?')) return emptyList()
        val parent = videoUri.substringBeforeLast('/', "")
        val base = Uri.decode(videoUri.substringAfterLast('/')).substringBeforeLast('.')
        if (base.isEmpty()) return emptyList()
        val dir = cacheDir(context, videoUri)
        val found = mutableListOf<Triple<Uri, String, String>>()
        for (suffix in SUFFIXES) {
            for (ext in EXTS) {
                val name = "$base$suffix.$ext"
                val local = File(dir, name)
                if (!local.exists() || local.length() == 0L) {
                    val url = "$parent/${URLEncoder.encode(name, "UTF-8").replace("+", "%20")}"
                    if (!httpDownload(url, source?.basicAuth(), local)) continue
                }
                found += Triple(Uri.fromFile(local), name, suffix)
            }
        }
        return rankConfigs(found)
    }

    private fun httpDownload(
        url: String, basicAuth: String?, out: File,
        useClient: OkHttpClient = client, referer: String? = null
    ): Boolean {
        val req = Request.Builder()
            .url(url)
            .header("User-Agent", UA)
            .apply {
                if (basicAuth != null) header("Authorization", basicAuth)
                if (referer != null) header("Referer", referer)
            }
            .build()
        return try {
            useClient.newCall(req).execute().use { resp ->
                if (!resp.isSuccessful) return false
                val body = resp.body ?: return false
                if (body.contentLength() > 4 * 1024 * 1024) return false
                // v0.15.99: enforce the cap while streaming too —
                // a chunked response reports contentLength() == -1
                // and used to sail past the check above with an
                // unbounded copyTo (audit network L1). Throwing
                // lands in the catch below, which deletes the
                // partial file.
                FileOutputStream(out).use { o ->
                    val ins = body.byteStream()
                    val buf = ByteArray(64 * 1024)
                    var total = 0L
                    while (true) {
                        val n = ins.read(buf)
                        if (n < 0) break
                        total += n
                        if (total > 4 * 1024 * 1024) {
                            throw java.io.IOException("字幕文件超过 4MB 上限")
                        }
                        o.write(buf, 0, n)
                    }
                }
                out.length() > 0
            }
        } catch (_: Exception) {
            try { out.delete() } catch (_: Exception) {}
            false
        }
    }

    // ---------- Online subtitles: sources & dispatch (v0.16.1) ----------

    /** The four online sources. ASSRT is the main source; the other
     * three are user-picked backups in the player search dialog. */
    enum class OnlineSource(val label: String) {
        ASSRT("ASSRT"),
        OPENSUB("OpenSubtitles"),
        SUBHD("SubHD"),
        ZIMUKU("字幕库")
    }

    data class OnlineSub(
        val source: OnlineSource,
        /** Source-native id: ASSRT numeric id / OpenSubtitles file_id /
         * SubHD sid / 字幕库 "host|detail path". Always a string. */
        val id: String,
        val name: String,
        val meta: String
    )

    sealed class SearchOutcome {
        data class Ok(val results: List<OnlineSub>) : SearchOutcome()
        data class Failed(val message: String) : SearchOutcome()
    }

    fun searchOnline(
        source: OnlineSource, query: String, assrtToken: String, osApiKey: String
    ): SearchOutcome = when (source) {
        OnlineSource.ASSRT -> searchAssrt(query, assrtToken)
        OnlineSource.OPENSUB -> searchOpenSubtitles(query, osApiKey)
        OnlineSource.SUBHD -> searchSubhd(query)
        OnlineSource.ZIMUKU -> searchZimuku(query)
    }

    fun downloadOnline(
        context: Context, videoUri: String, sub: OnlineSub,
        assrtToken: String, osApiKey: String
    ): DownloadOutcome = when (sub.source) {
        OnlineSource.ASSRT -> downloadAssrt(context, videoUri, sub, assrtToken)
        OnlineSource.OPENSUB -> downloadOpenSubtitles(context, videoUri, sub, osApiKey)
        OnlineSource.SUBHD -> downloadSubhd(context, videoUri, sub)
        OnlineSource.ZIMUKU -> downloadZimuku(context, videoUri, sub)
    }

    // ---------- ASSRT online subtitles ----------

    fun searchAssrt(query: String, token: String): SearchOutcome {
        if (token.isBlank()) {
            return SearchOutcome.Failed("在线字幕（ASSRT）需要先填 Token：到「我的」页最下面的 ASSRT 字幕 Token 处填入（assrt.net 免费注册后在个人中心生成）")
        }
        val url = "$ASSRT_API/v1/sub/search?q=${URLEncoder.encode(query, "UTF-8")}"
        val req = Request.Builder()
            .url(url)
            .header("User-Agent", UA)
            .header("Authorization", "Bearer $token")
            .build()
        val text = try {
            client.newCall(req).execute().use { resp ->
                if (!resp.isSuccessful) return SearchOutcome.Failed("字幕站点返回 ${resp.code}")
                IoCaps.bodyText(resp.body) ?: return SearchOutcome.Failed("字幕站点无响应内容")
            }
        } catch (e: Exception) {
            return SearchOutcome.Failed("字幕站点不可达：${e.message ?: "网络异常"}")
        }
        return try {
            val root = JSONObject(text)
            if (root.optInt("status") != 0) {
                return SearchOutcome.Failed("搜索失败：${root.optString("errmsg", "站点返回错误")}")
            }
            val arr = root.optJSONArray("subs") ?: return SearchOutcome.Ok(emptyList())
            val out = mutableListOf<OnlineSub>()
            for (i in 0 until arr.length()) {
                val o = arr.optJSONObject(i) ?: continue
                val name = o.optString("native_name")
                    .ifBlank { o.optString("videoname") }
                    .ifBlank { "字幕 ${o.optLong("id")}" }
                val metaParts = mutableListOf<String>()
                o.optString("subtype").takeIf { it.isNotBlank() }?.let { metaParts += "格式 $it" }
                o.optJSONObject("lang")?.optString("desc").takeIf { !it.isNullOrBlank() }
                    ?.let { metaParts += it }
                val score = o.optDouble("vote_score", -1.0)
                if (score >= 0) metaParts += String.format("评分 %.1f", score)
                out += OnlineSub(
                    OnlineSource.ASSRT, o.optLong("id").toString(),
                    name, metaParts.joinToString(" · ")
                )
            }
            SearchOutcome.Ok(out)
        } catch (e: Exception) {
            SearchOutcome.Failed("字幕结果解析失败：${e.message ?: ""}")
        }
    }

    sealed class DownloadOutcome {
        /** fileName = the subtitle file now bound to the video. */
        data class Ok(val fileName: String) : DownloadOutcome()
        data class Failed(val message: String) : DownloadOutcome()
    }

    /**
     * Fetch one ASSRT subtitle: detail → file list → download the archive
     * (or bare subtitle file) → unpack subtitle files into the video's
     * subs cache folder, replacing whatever was bound before.
     */
    fun downloadAssrt(
        context: Context, videoUri: String, sub: OnlineSub, token: String
    ): DownloadOutcome {
        val detailUrl = "$ASSRT_API/v1/sub/detail?id=${sub.id}"
        val req = Request.Builder()
            .url(detailUrl)
            .header("User-Agent", UA)
            .header("Authorization", "Bearer $token")
            .build()
        val text = try {
            client.newCall(req).execute().use { resp ->
                if (!resp.isSuccessful) return DownloadOutcome.Failed("字幕详情获取失败（${resp.code}）")
                IoCaps.bodyText(resp.body) ?: return DownloadOutcome.Failed("字幕详情无内容")
            }
        } catch (e: Exception) {
            return DownloadOutcome.Failed("字幕站点不可达：${e.message ?: "网络异常"}")
        }
        val files = mutableListOf<Pair<String, String>>() // url to filename
        try {
            val root = JSONObject(text)
            if (root.optInt("status") != 0) {
                return DownloadOutcome.Failed("字幕详情失败：${root.optString("errmsg", "站点返回错误")}")
            }
            val subsArr = root.optJSONArray("subs") ?: return DownloadOutcome.Failed("该字幕无可下载文件")
            for (i in 0 until subsArr.length()) {
                val fileArr = subsArr.optJSONObject(i)?.optJSONArray("filelist") ?: continue
                for (j in 0 until fileArr.length()) {
                    val fo = fileArr.optJSONObject(j) ?: continue
                    val u = fo.optString("url")
                    val fn = fo.optString("filename")
                    if (u.isNotBlank()) files += u to fn.ifBlank { u.substringAfterLast('/') }
                }
            }
        } catch (e: Exception) {
            return DownloadOutcome.Failed("字幕详情解析失败：${e.message ?: ""}")
        }
        if (files.isEmpty()) return DownloadOutcome.Failed("该字幕无可下载文件")

        val dir = cacheDir(context, videoUri)
        // The archive itself is staged outside the binding folder so it
        // never gets attached as a "subtitle".
        val stage = File(context.cacheDir, "sub_stage").apply { mkdirs() }
        for ((url, fileName) in files) {
            val lower = fileName.lowercase()
            when {
                lower.endsWith(".rar") ->
                    return DownloadOutcome.Failed("这条是 RAR 压缩包，暂不支持解压，请换一条 ZIP 的")
                lower.endsWith(".zip") -> {
                    val zipFile = File(stage, "sub-${System.nanoTime()}.zip") // v0.15.99: unique staging name — concurrent downloads used to share sub.zip and clobber each other (audit network L3)
                    if (!httpDownload(url, null, zipFile)) {
                        return DownloadOutcome.Failed("字幕包下载失败")
                    }
                    val extracted = unpackZip(zipFile, dir)
                    try { zipFile.delete() } catch (_: Exception) {}
                    if (extracted.isEmpty()) {
                        return DownloadOutcome.Failed("压缩包里没找到字幕文件（srt/ass/ssa/vtt）")
                    }
                    return DownloadOutcome.Ok(extracted.first())
                }
                mimeFor(lower.substringAfterLast('.')) != null -> {
                    // v0.15.99: the filename comes from the ASSRT
                    // response — basename it before it touches the
                    // filesystem, exactly like unpackZip does (audit
                    // network M2: "../" in the name escaped the subs
                    // cache dir and could overwrite app state files).
                    val safeName = fileName.replace('\\', '/').substringAfterLast('/')
                    if (safeName.isBlank()) {
                        return DownloadOutcome.Failed("字幕文件名异常")
                    }
                    dir.listFiles()?.forEach { it.delete() }
                    val out = File(dir, safeName)
                    if (!httpDownload(url, null, out)) {
                        return DownloadOutcome.Failed("字幕文件下载失败")
                    }
                    return DownloadOutcome.Ok(safeName)
                }
                else -> Unit // unknown entry: try the next file in the list
            }
        }
        return DownloadOutcome.Failed("该字幕的文件格式暂不支持（仅 ZIP 包或 srt/ass/ssa/vtt）")
    }

    // ---------- Shared helpers for the scraped / direct-file sources ----------

    /** Minimal in-memory cookie jar: SubHD's prepare-download expects
     * the session cookies the detail page set. Per-host, process-life. */
    private class SimpleCookieJar : CookieJar {
        private val store = HashMap<String, MutableList<Cookie>>()
        override fun saveFromResponse(url: HttpUrl, cookies: List<Cookie>) {
            synchronized(store) {
                val list = store.getOrPut(url.host) { mutableListOf() }
                for (c in cookies) {
                    list.removeAll { it.name == c.name }
                    list.add(c)
                }
            }
        }
        override fun loadForRequest(url: HttpUrl): List<Cookie> =
            synchronized(store) {
                val now = System.currentTimeMillis()
                store[url.host]?.removeAll { it.expiresAt < now }
                // Bug-hunt S12: respect domain/path/secure via Cookie.matches
                store.values.flatten().filter { it.matches(url) }
            }
    }

    private val scrapeClient: OkHttpClient = OkHttpClient.Builder()
        .connectTimeout(12, TimeUnit.SECONDS)
        .readTimeout(25, TimeUnit.SECONDS)
        .cookieJar(SimpleCookieJar())
        .build()

    private fun stripTags(s: String): String = s
        .replace(Regex("<[^>]+>"), " ")
        .replace("&nbsp;", " ")
        .replace("&lt;", "<").replace("&gt;", ">")
        .replace("&quot;", "\"").replace("&#39;", "'")
        .replace("&amp;", "&")
        .replace(Regex("\\s+"), " ")
        .trim()

    /** GET a page as text with the cookie-aware client; null on any failure. */
    private fun scrapeGet(url: String, referer: String? = null): String? {
        val req = Request.Builder()
            .url(url)
            .header("User-Agent", UA)
            .apply { if (referer != null) header("Referer", referer) }
            .build()
        return try {
            scrapeClient.newCall(req).execute().use { resp ->
                if (resp.isSuccessful) IoCaps.bodyText(resp.body) else null
            }
        } catch (_: Exception) {
            null
        }
    }

    /**
     * Download one remote file and bind it to the video: staged outside
     * the subs folder, then identified by MAGIC BYTES, not by the name
     * the source claims — RAR is refused, ZIP is unpacked, a bare
     * subtitle file is bound directly (its extension is sniffed from
     * the content when the name carries none), and an HTML page (a
     * verification wall wearing a download's clothes) is called out.
     */
    private fun bindRemoteFile(
        context: Context, videoUri: String, url: String, fileName: String,
        useClient: OkHttpClient = client, referer: String? = null
    ): DownloadOutcome {
        val dir = cacheDir(context, videoUri)
        val stage = File(context.cacheDir, "sub_stage").apply { mkdirs() }
        val staged = File(stage, "dl-${System.nanoTime()}.bin")
        if (!httpDownload(url, null, staged, useClient, referer)) {
            return DownloadOutcome.Failed("字幕文件下载失败")
        }
        fun fail(msg: String): DownloadOutcome {
            try { staged.delete() } catch (_: Exception) {}
            return DownloadOutcome.Failed(msg)
        }
        val head = ByteArray(8192)
        val headLen = try {
            staged.inputStream().use { it.read(head) }
        } catch (_: Exception) {
            0
        }
        if (headLen <= 0) return fail("字幕文件是空的")
        // "Rar!" — no RAR unpacker in the app (same rule as ASSRT).
        if (head[0] == 0x52.toByte() && head[1] == 0x61.toByte() &&
            head[2] == 0x72.toByte() && head[3] == 0x21.toByte()
        ) {
            return fail("这条是 RAR 压缩包，暂不支持解压，请换一条 ZIP 的")
        }
        // "PK\x03\x04" — a real ZIP whatever the name said.
        if (head[0] == 0x50.toByte() && head[1] == 0x4B.toByte() &&
            head[2] == 0x03.toByte() && head[3] == 0x04.toByte()
        ) {
            val extracted = unpackZip(staged, dir)
            try { staged.delete() } catch (_: Exception) {}
            return if (extracted.isEmpty()) {
                DownloadOutcome.Failed("压缩包里没找到字幕文件（srt/ass/ssa/vtt）")
            } else {
                DownloadOutcome.Ok(extracted.first())
            }
        }
        val headText = String(head, 0, headLen, Charsets.UTF_8)
        if (headText.trimStart().startsWith("<") && headText.contains("html", ignoreCase = true)) {
            return fail("下载到的是网页不是字幕文件（多半被站点验证墙拦了），换个源试试")
        }
        val extByName = fileName.substringAfterLast('.', "").lowercase()
        val ext = when {
            mimeFor(extByName) != null -> extByName
            headText.contains("[Script Info]") -> "ass"
            headText.trimStart().startsWith("WEBVTT") -> "vtt"
            headText.contains("-->") -> "srt"
            else -> return fail("该字幕的文件格式暂不支持（仅 ZIP 包或 srt/ass/ssa/vtt）")
        }
        val base = fileName.replace('\\', '/').substringAfterLast('/')
            .substringBeforeLast('.').ifBlank { "subtitle" }
        val safeName = "$base.$ext"
        dir.listFiles()?.forEach { it.delete() }
        val outFile = File(dir, safeName)
        val moved = try {
            staged.copyTo(outFile, overwrite = true)
            outFile.length() > 0
        } catch (_: Exception) {
            false
        }
        try { staged.delete() } catch (_: Exception) {}
        return if (moved) {
            DownloadOutcome.Ok(safeName)
        } else {
            DownloadOutcome.Failed("字幕文件保存失败")
        }
    }

    // ---------- OpenSubtitles (official REST API, user's own free key) ----------

    private fun searchOpenSubtitles(query: String, apiKey: String): SearchOutcome {
        if (apiKey.isBlank()) {
            return SearchOutcome.Failed("OpenSubtitles 需要先填 API Key：到「我的」页「OpenSubtitles API Key」处填入（opensubtitles.com 免费注册后在 Consumers 页生成，只存本机）")
        }
        val url = "$OPENSUB_API/subtitles?query=${URLEncoder.encode(query, "UTF-8")}" +
            "&order_by=download_count&order_direction=desc"
        val req = Request.Builder()
            .url(url)
            .header("User-Agent", UA)
            .header("Api-Key", apiKey)
            .header("Accept", "application/json")
            .build()
        val text = try {
            client.newCall(req).execute().use { resp ->
                if (resp.code == 401 || resp.code == 403) {
                    return SearchOutcome.Failed("OpenSubtitles 的 Key 被拒（${resp.code}），到「我的」检查一下填的 Key 对不对")
                }
                if (!resp.isSuccessful) return SearchOutcome.Failed("OpenSubtitles 返回 ${resp.code}")
                IoCaps.bodyText(resp.body) ?: return SearchOutcome.Failed("OpenSubtitles 无响应内容")
            }
        } catch (e: Exception) {
            return SearchOutcome.Failed("OpenSubtitles 不可达：${e.message ?: "网络异常"}（它在境外，家里网络不通时换个源）")
        }
        return try {
            val arr = JSONObject(text).optJSONArray("data")
                ?: return SearchOutcome.Ok(emptyList())
            val out = mutableListOf<OnlineSub>()
            for (i in 0 until arr.length()) {
                val attrs = arr.optJSONObject(i)?.optJSONObject("attributes") ?: continue
                val f0 = attrs.optJSONArray("files")?.optJSONObject(0) ?: continue
                val fileId = f0.optLong("file_id")
                if (fileId == 0L) continue
                val feat = attrs.optJSONObject("feature_details")
                val title = feat?.optString("title")?.ifBlank { null }
                    ?: feat?.optString("movie_name").orEmpty()
                val year = feat?.optInt("year") ?: 0
                val release = attrs.optString("release")
                val name = release
                    .ifBlank { if (year > 0) "$title ($year)" else title }
                    .ifBlank { f0.optString("file_name") }
                val metaParts = mutableListOf<String>()
                attrs.optString("language").takeIf { it.isNotBlank() }
                    ?.let { metaParts += "语言 $it" }
                val dl = attrs.optLong("download_count")
                if (dl > 0) metaParts += "⬇ $dl"
                f0.optString("file_name").substringAfterLast('.', "")
                    .takeIf { it.isNotBlank() }?.let { metaParts += it.uppercase() }
                out += OnlineSub(
                    OnlineSource.OPENSUB, fileId.toString(),
                    name, metaParts.joinToString(" · ")
                )
                if (out.size >= 40) break
            }
            SearchOutcome.Ok(out)
        } catch (e: Exception) {
            SearchOutcome.Failed("OpenSubtitles 结果解析失败：${e.message ?: ""}")
        }
    }

    private fun downloadOpenSubtitles(
        context: Context, videoUri: String, sub: OnlineSub, apiKey: String
    ): DownloadOutcome {
        if (apiKey.isBlank()) {
            return DownloadOutcome.Failed("OpenSubtitles 需要先填 API Key（「我的」页）")
        }
        val fileId = sub.id.toLongOrNull()
            ?: return DownloadOutcome.Failed("字幕编号异常")
        val req = Request.Builder()
            .url("$OPENSUB_API/download")
            .header("User-Agent", UA)
            .header("Api-Key", apiKey)
            .header("Accept", "application/json")
            .post(
                JSONObject().put("file_id", fileId).toString()
                    .toRequestBody("application/json".toMediaType())
            )
            .build()
        val text = try {
            client.newCall(req).execute().use { resp ->
                if (resp.code == 406 || resp.code == 429) {
                    return DownloadOutcome.Failed("OpenSubtitles 今日下载额度用完了（免费额度按天刷新），明天再试或换个源")
                }
                if (!resp.isSuccessful) {
                    return DownloadOutcome.Failed("OpenSubtitles 下载失败（${resp.code}）")
                }
                IoCaps.bodyText(resp.body) ?: return DownloadOutcome.Failed("OpenSubtitles 下载无响应")
            }
        } catch (e: Exception) {
            return DownloadOutcome.Failed("OpenSubtitles 不可达：${e.message ?: "网络异常"}")
        }
        val link: String
        val fname: String
        try {
            val root = JSONObject(text)
            link = root.optString("link")
            fname = root.optString("file_name")
        } catch (_: Exception) {
            return DownloadOutcome.Failed("OpenSubtitles 下载解析失败")
        }
        if (link.isBlank()) {
            return DownloadOutcome.Failed("OpenSubtitles 没给下载链接（可能额度用完）")
        }
        return bindRemoteFile(
            context, videoUri, link, fname.ifBlank { "opensub-$fileId.srt" }
        )
    }

    // ---------- SubHD (scrape: search HTML + prepare-download JSON) ----------

    private val SUBHD_HOSTS = listOf("subhd.tv", "subhd.me")

    @Volatile
    private var subhdHost: String = SUBHD_HOSTS[0]

    @Volatile
    private var lastSubhdPrepareMs = 0L

    private fun searchSubhd(query: String): SearchOutcome {
        val q = URLEncoder.encode(query, "UTF-8").replace("+", "%20")
        var html: String? = null
        for (host in listOf(subhdHost) + SUBHD_HOSTS.filter { it != subhdHost }) {
            html = scrapeGet("https://$host/search/$q")
            if (html != null) {
                subhdHost = host
                break
            }
        }
        if (html == null) {
            return SearchOutcome.Failed("SubHD 站点不可达（可能被当前网络拦截），换个源试试")
        }
        if (html.contains("Just a moment") || html.contains("cf-challenge")) {
            return SearchOutcome.Failed("SubHD 触发了人机验证，App 内过不去，换个源试试")
        }
        val sidRe = Regex("""href=['"]/a/([A-Za-z0-9]{4,})['"]""")
        val anchorRe = Regex("""href=['"]/a/[A-Za-z0-9]+['"][^>]*>([^<]+)</a>""")
        val spanRe = Regex("""<span[^>]*>([^<]+)</span>""")
        val tagDivRe = Regex(
            """text-truncate[^>]*>(.*?)</div>""", RegexOption.DOT_MATCHES_ALL
        )
        val statRe = Regex("""align-text-top me-3[^>]*>([^<]+)</span>""")
        val out = mutableListOf<OnlineSub>()
        // Each result card is one subtitle version for one release.
        val blocks = html.split("bg-white shadow-sm rounded-3 mb-4").drop(1)
        for (block in blocks) {
            val sid = sidRe.find(block)?.groupValues?.get(1) ?: continue
            val names = anchorRe.findAll(block)
                .map { stripTags(it.groupValues[1]) }
                .filter { it.isNotBlank() }
                .toList()
            // The longest anchor text in the card is the release name.
            val name = names.maxByOrNull { it.length } ?: continue
            val metaParts = mutableListOf<String>()
            tagDivRe.find(block)?.groupValues?.get(1)?.let { tagHtml ->
                spanRe.findAll(tagHtml).forEach { s ->
                    stripTags(s.groupValues[1]).takeIf { it.isNotBlank() }
                        ?.let { metaParts += it }
                }
            }
            val stats = statRe.findAll(block)
                .map { stripTags(it.groupValues[1]) }.toList()
            // Stats row order: file size, then download count.
            if (stats.size >= 2) metaParts += "⬇ ${stats[1]}"
            out += OnlineSub(
                OnlineSource.SUBHD, sid, name, metaParts.joinToString(" · ")
            )
            if (out.size >= 20) break
        }
        return SearchOutcome.Ok(out)
    }

    private fun downloadSubhd(
        context: Context, videoUri: String, sub: OnlineSub
    ): DownloadOutcome {
        val base = "https://$subhdHost"
        // The site throttles downloads — keep 3s between prepares.
        synchronized(this) {
            val wait = 3000L - (System.currentTimeMillis() - lastSubhdPrepareMs)
            if (wait > 0) {
                try {
                    Thread.sleep(wait)
                } catch (_: InterruptedException) {
                }
            }
            lastSubhdPrepareMs = System.currentTimeMillis()
        }
        // Warm the session cookies on the detail page first.
        scrapeGet("$base/a/${sub.id}")
        val req = Request.Builder()
            .url("$base/api/sub/prepare-download")
            .header("User-Agent", UA)
            .header("Referer", "$base/a/${sub.id}")
            .post(
                JSONObject().put("sid", sub.id).toString()
                    .toRequestBody("application/json".toMediaType())
            )
            .build()
        val text = try {
            scrapeClient.newCall(req).execute().use { resp ->
                if (!resp.isSuccessful) {
                    return DownloadOutcome.Failed("SubHD 下载准备失败（${resp.code}）——它对下载限流，稍后再试或换个源")
                }
                IoCaps.bodyText(resp.body) ?: return DownloadOutcome.Failed("SubHD 下载准备无响应")
            }
        } catch (e: Exception) {
            return DownloadOutcome.Failed("SubHD 不可达：${e.message ?: "网络异常"}")
        }
        val downPath = try {
            val root = JSONObject(text)
            if (root.optBoolean("success")) root.optString("url") else ""
        } catch (_: Exception) {
            ""
        }
        if (downPath.isBlank()) {
            return DownloadOutcome.Failed("SubHD 没给下载链接（可能被限流），稍后再试或换个源")
        }
        val full = if (downPath.startsWith("http")) downPath else base + downPath
        return bindRemoteFile(
            context, videoUri, full, "subhd-${sub.id}",
            scrapeClient, "$base/a/${sub.id}"
        )
    }

    // ---------- 字幕库 / zimuku (EXPERIMENTAL: verification-wall best effort) ----------

    private val ZIMUKU_HOSTS = listOf("zmk.pw", "zimuku.org", "srtku.com", "zimuku.vip")

    @Volatile
    private var zimukuWalledUntilMs = 0L

    private fun isFirewallPage(html: String): Boolean =
        html.contains("网站防火墙") || html.contains("EnterJump") || html.contains("防火墙")

    private fun searchZimuku(query: String): SearchOutcome {
        if (System.currentTimeMillis() < zimukuWalledUntilMs) {
            return SearchOutcome.Failed("字幕库刚被验证墙拦过，先歇 10 分钟；用其它源吧")
        }
        val q = URLEncoder.encode(query, "UTF-8")
        for (host in ZIMUKU_HOSTS) {
            val html = scrapeGet("https://$host/search?q=$q") ?: continue
            if (isFirewallPage(html)) continue
            val results = parseZimukuSearch(html, host) ?: continue
            return SearchOutcome.Ok(results)
        }
        zimukuWalledUntilMs = System.currentTimeMillis() + 10 * 60 * 1000L
        return SearchOutcome.Failed("字幕库被站点验证墙拦截（几个域名都没过去），这次用其它源")
    }

    /** Tolerant parse of a zimuku-family search page; null when the
     * page shape is unrecognised (counts as a failed host, not as
     * "no results"). Result ids carry their host for the download. */
    private fun parseZimukuSearch(html: String, host: String): List<OnlineSub>? {
        val linkRe = Regex("""href=['"]([^'"]*/detail/[^'"]+)['"][^>]*>([^<]*)</a>""")
        val out = mutableListOf<OnlineSub>()
        val seen = mutableSetOf<String>()
        for (m in linkRe.findAll(html)) {
            val path = m.groupValues[1]
            if (!seen.add(path)) continue
            val title = stripTags(m.groupValues[2])
            out += OnlineSub(
                OnlineSource.ZIMUKU, "$host|$path",
                title.ifBlank { "字幕库字幕" }, host
            )
            if (out.size >= 20) break
        }
        return if (out.isEmpty()) null else out
    }

    private fun downloadZimuku(
        context: Context, videoUri: String, sub: OnlineSub
    ): DownloadOutcome {
        val parts = sub.id.split("|", limit = 2)
        if (parts.size != 2) return DownloadOutcome.Failed("字幕库条目异常")
        val host = parts[0]
        val path = parts[1]
        val detailUrl = if (path.startsWith("http")) path else "https://$host$path"
        val html = scrapeGet(detailUrl)
            ?: return DownloadOutcome.Failed("字幕库详情页打不开")
        if (isFirewallPage(html)) {
            zimukuWalledUntilMs = System.currentTimeMillis() + 10 * 60 * 1000L
            return DownloadOutcome.Failed("字幕库被验证墙拦截，换个源试试")
        }
        val downRe = Regex("""href=['"]([^'"]*(?:down|download)[^'"]*)['"]""")
        val down = downRe.find(html)?.groupValues?.get(1)
            ?: return DownloadOutcome.Failed("字幕库详情页没找到下载链接（站点结构可能变了）")
        val full = when {
            down.startsWith("http") -> down
            down.startsWith("/") -> "https://$host$down"
            else -> "https://$host/$down"
        }
        return bindRemoteFile(
            context, videoUri, full, "zimuku", scrapeClient, detailUrl
        )
    }

    /** Extract subtitle files from a zip into [dir] (replacing old binds);
     * returns extracted file names, Chinese-named first. */
    private fun unpackZip(zipFile: File, dir: File): List<String> {
        val extracted = mutableListOf<File>()
        // Bug-hunt C5: the download is capped at 4MB but a zip can
        // expand far past that. Single-file / total / entry-count
        // ceilings, same-name entries keep the first, and any
        // failure rolls back this run's files instead of leaving
        // half-written subtitles in the bind dir.
        var totalBytes = 0L
        var entries = 0
        val seenNames = HashSet<String>()
        var current: File? = null
        try {
            ZipInputStream(zipFile.inputStream().buffered()).use { zis ->
                var entry = zis.nextEntry
                while (entry != null) {
                    if (++entries > 64) throw java.io.IOException("字幕包条目过多")
                    val name = entry.name.substringAfterLast('/').substringAfterLast('\\')
                    val ext = name.substringAfterLast('.', "").lowercase()
                    if (!entry.isDirectory && mimeFor(ext) != null && name.isNotBlank() &&
                        seenNames.add(name.lowercase())
                    ) {
                        val out = File(dir, name)
                        current = out
                        val written = FileOutputStream(out).use { o ->
                            IoCaps.copyCapped(zis, o, 4L * 1024 * 1024)
                        }
                        totalBytes += written
                        if (totalBytes > 16L * 1024 * 1024) {
                            throw java.io.IOException("字幕包解压后过大")
                        }
                        if (out.length() > 0) extracted += out else out.delete()
                    }
                    zis.closeEntry()
                    entry = zis.nextEntry
                }
            }
        } catch (_: Exception) {
            current?.let { if (it !in extracted) try { it.delete() } catch (_: Exception) {} }
            extracted.forEach { try { it.delete() } catch (_: Exception) {} }
            return emptyList()
        }
        if (extracted.isEmpty()) return emptyList()
        // Replace previous binds only once we know the new pack is good.
        dir.listFiles()?.forEach { f -> if (f !in extracted) f.delete() }
        val zhFirst = extracted.sortedWith(
            compareByDescending<File> { n ->
                n.name.lowercase().let {
                    it.contains("zh") || it.contains("chs") || it.contains("简") || it.contains("中")
                }
            }.thenBy { it.name }
        )
        return zhFirst.map { it.name }
    }
}

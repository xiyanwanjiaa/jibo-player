package com.haodaer.cinema
import com.haodaer.cinema.core.Prefs
import com.haodaer.cinema.core.PureText
import com.haodaer.cinema.core.PureScore
import com.haodaer.cinema.core.VideoItem
import com.haodaer.cinema.core.Kind
import com.haodaer.cinema.core.DiagLog

import android.content.Context
import android.graphics.Bitmap
import android.media.MediaDataSource
import android.media.MediaMetadataRetriever
import android.net.Uri
import android.provider.DocumentsContract
import com.hierynomus.msdtyp.AccessMask
import com.hierynomus.mssmb2.SMB2CreateDisposition
import com.hierynomus.mssmb2.SMB2CreateOptions
import com.hierynomus.mssmb2.SMB2ShareAccess
import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.security.MessageDigest
import java.util.EnumSet
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import kotlinx.coroutines.withContext
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONArray
import org.json.JSONObject

/**
 * Poster resolution pipeline for the poster wall. Since v0.8 the wall loads
 * online posters by default (no API key needed); the chain is:
 *
 *   1. A poster file sitting next to the video (Kodi / Jellyfin convention):
 *      poster.jpg / <video-name>-poster.jpg / folder.jpg (png variants too).
 *   2. Douban (designated primary online source, keyless): the public
 *      subject_suggest endpoint, queried with the cleaned title and — when
 *      the file name carries one — the original (Latin) title as a second
 *      path; candidates from both paths are merged and scored (title /
 *      original-title equality, year, type) and only a confident match
 *      (score >= 60) is used. The large l_ratio_poster image is tried first.
 *   3. v0.14.4 anime trio (keyless, EPISODES only): Bangumi (best
 *      Chinese-title match) → AniList (romaji/English) → Jikan
 *      (MyAnimeList fallback, self-throttled to its rate limits).
 *   4. TVmaze (keyless, episodes only).
 *   5. TMDB — only when the user saved their own API key in 我的
 *      (no key = silently skipped, never faked).
 *   6. A grabbed video frame at 10% of the duration (frame at 1s as
 *      fallback). Local files go through MediaMetadataRetriever directly;
 *      SMB / WebDAV files are bridged with a MediaDataSource over
 *      random-access reads. An online miss NEVER short-circuits to the
 *      placeholder: this step always runs before giving up.
 *   7. Nothing — the UI keeps the placeholder.
 *
 * v0.14.4: every online step (2–5) is gated by a per-source toggle
 * （我的 → 海报来源， all default ON; Prefs.posterSourceEnabled); a
 * disabled source is skipped entirely. Each completed resolution
 * writes its winning step (or the all-miss outcome) to the
 * diagnostic log for later hit-rate analysis.
 *
 * Results are cached on disk under cacheDir/covers; the cache key covers
 * source id + item uri + mtime, so a replaced file re-resolves. Misses are
 * negative-cached for 10 min so scrolling a poster wall never hammers the
 * NAS (or the online sources) — v0.14.8 shortened this from 24 h: a whole
 * day of pinning turned transient SMB-contention failures into a wall of
 * day-long placeholders. v0.15.9: a miss with transient texture (chain
 * exception, contention-lost frame grab, failed poster-image download)
 * is only cached ~60 s, and an episode's hard miss is remembered at
 * show level for 6 h so siblings skip the online storm. At most 6
 * resolutions run concurrently (frame grabs: 2), and all internet
 * requests time out after 8 s and fail silently into the next step.
 */
object CoverArt {

    private val gate = Semaphore(6)
    private const val MISS_TTL_MS = 10L * 60 * 1000

    /** v0.15.9: frame grabs get their own tighter gate — at cold
     * start dozens of visible cards resolve at once and the
     * retriever storms the SMB pipe (the 0.15.8 first-session log:
     * burst grabs before the scan even finished failed en masse
     * while calm-time grabs all succeeded). Two concurrent grabs
     * keep the pipe usable for everything else. */
    private val grabGate = Semaphore(2)

    /** v0.15.11: extra 1-permit gate layered over [grabGate]
     * while a player activity is alive — see grabWithRetry. */
    private val grabPlayGate = Semaphore(1)

    /** v0.15.9: a miss assembled from TRANSIENT failures (chain
     * exception, a frame grab that lost to contention, a poster
     * image whose download hiccuped) is negative-cached for only
     * ~this long instead of the full MISS_TTL — see resolve(). */
    private const val SOFT_MISS_MS = 60_000L

    /** v0.15.9: show-level negative cache TTL — one episode's hard
     * online miss spares its siblings the same storm for 6 h. */
    private const val SHOW_MISS_TTL_MS = 6L * 60 * 60 * 1000

    /** Set by fetchTmdb when a scored match existed but its image
     * download failed; resolve() reads it to classify the miss as
     * transient. ThreadLocal because a chain runs synchronously
     * on one IO thread inside resolve(). */
    private val tmdbDlFailed = ThreadLocal<Boolean>()

    /** v0.15.18: the poster image URL of the online stage that
     * just hit on THIS thread (set by fetchDouban / fetchTmdb on
     * success), consumed by resolve() to feed the show-level
     * positive memo. ThreadLocal for the same reason as
     * tmdbDlFailed: resolve() runs several chains concurrently. */
    private val onlinePosterUrl = ThreadLocal<String?>()

    private val YEAR = Regex("(19|20)\\d{2}")

    private const val BROWSER_UA =
        "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 " +
            "(KHTML, like Gecko) Chrome/126.0.0.0 Safari/537.36"

    /** LAN transfers (WebDAV poster files): generous timeouts are fine. */
    private val http: OkHttpClient = OkHttpClient.Builder()
        .connectTimeout(15, TimeUnit.SECONDS)
        .readTimeout(30, TimeUnit.SECONDS)
        .build()

    /** Internet metadata/poster lookups: hard 8 s cap, fail fast, move on. */
    private val onlineHttp: OkHttpClient = OkHttpClient.Builder()
        .connectTimeout(8, TimeUnit.SECONDS)
        .readTimeout(8, TimeUnit.SECONDS)
        .build()

    // v0.15.49: covers live in filesDir, not cacheDir — the
    // system and cleaner apps may wipe cacheDir wholesale
    // (field case: a full poster-cache loss with the library
    // intact), and rebuilding covers is the most expensive
    // cache there is (online chain + NAS grabs). Growth is
    // bounded by the user's image cap (CacheMgmt.enforceImageCap).
    // CacheMgmt.migrateLegacyCache moves the pre-0.15.49 home.
    fun dir(context: Context): File = File(context.filesDir, "covers").apply { mkdirs() }

    private fun key(item: VideoItem): String {
        val raw = item.sourceId + "|" + item.uri + "|" + item.modified
        val digest = MessageDigest.getInstance("SHA-256").digest(raw.toByteArray(Charsets.UTF_8))
        return digest.joinToString("") { "%02x".format(it) }.take(32)
    }

    // v0.16.2 (audit poster M3): cache files land via a same-dir
    // temp file + atomic rename. Two resolves of the same item used
    // to stream into the same $k.jpg concurrently; the interleaved
    // bytes were then kept as a "good" cached JPEG forever. Writers
    // now fill a private temp file and rename it over the final
    // path — readers only ever see complete files, and between two
    // racing writers the last finisher wins with a whole file.
    private fun tempFor(target: File): File =
        File(
            target.parentFile,
            target.name + ".part-" + Thread.currentThread().id + "-" + System.nanoTime()
        )

    /** Moves a fully written temp file onto its final path. */
    private fun renameInto(tmp: File, target: File): Boolean {
        if (tmp.renameTo(target)) return true
        // A same-directory rename is atomic and should not fail;
        // fall back to a copy so a filesystem quirk never loses the
        // poster outright.
        return try {
            tmp.inputStream().use { i -> target.outputStream().use { o -> i.copyTo(o) } }
            tmp.delete()
            target.length() > 0
        } catch (e: Exception) { false }
    }

    /** Cheap existence check for composition; null means "not resolved yet (or no poster)".
     * v0.12.1: never throws — it is called during composition on the main thread. */
    fun cachedFile(context: Context, item: VideoItem): File? = try {
        val f = File(dir(context), key(item) + ".jpg")
        if (f.isFile && f.length() > 0) f else null
    } catch (_: Exception) {
        null
    }

    fun clear(context: Context) {
        try {
            dir(context).listFiles()?.forEach {
                try { it.delete() } catch (_: Exception) {}
            }
        } catch (_: Exception) {
        }
    }

    suspend fun resolve(context: Context, item: VideoItem, sources: List<MediaSource>): File? {
        // v0.14.9: while a player sits inside its open window (deadline
        // armed, no first frame yet), poster work waits — the open gets
        // the SMB pipe to itself. The 0.14.8 field log showed poster
        // grabs succeeding all around a playback open that starved into
        // the 25 s timeout under SMB credit contention. Bounded at
        // 30 s so a leaked counter can never pin posters forever, and
        // the wait sits BEFORE the gate so waiters hold no permit.
        var waitedMs = 0L
        while (PlaybackActivityTracker.opening > 0 && waitedMs < 30_000L) {
            delay(300)
            waitedMs += 300
        }
        return gate.withPermit {
            withContext(Dispatchers.IO) {
                val k = key(item)
                // Bug-hunt C6: a cached file that is not really an
                // image (an HTML error page saved by an older build)
                // is evicted and the chain re-runs instead of
                // showing blank forever.
                cachedFile(context, item)?.takeIf { f ->
                    if (IoCaps.fileHasImageMagic(f)) true
                    else { try { f.delete() } catch (_: Exception) {}; false }
                }?.let { cached ->
                    // v0.14: a frame-grab poster yields to a REAL poster
                    // file that appeared next to the video later — one
                    // cheap local probe (no network), then the cache
                    // stands. Online sources are not re-queried here.
                    if (originOf(context, item) == "frame") {
                        val src = sources.firstOrNull { it.id == item.sourceId }
                        val tmp = File(dir(context), "$k.new")
                        val got = try {
                            fetchLocalPoster(context, item, src, tmp)
                        } catch (e: Exception) { false }
                        if (got && tmp.isFile && tmp.length() > 0) {
                            try {
                                // v0.16.2 (M3): rename the probed file
                                // over the cached frame poster instead
                                // of streaming into it in place.
                                if (renameInto(tmp, cached)) {
                                    writeOrigin(context, item, "art")
                                    deleteFrameGroup(context, item)
                                }
                            } catch (e: Exception) { /* keep the frame poster */ }
                        }
                        try { tmp.delete() } catch (_: Exception) {}
                    }
                    return@withContext cached
                }
                val miss = File(dir(context), "$k.miss")
                if (miss.exists() && System.currentTimeMillis() - miss.lastModified() < MISS_TTL_MS) {
                    return@withContext null
                }
                val source = sources.firstOrNull { it.id == item.sourceId }
                // v0.16.2 (M3): the chain writes into a private temp
                // file; only a complete file is renamed onto $k.jpg.
                val finalFile = File(dir(context), "$k.jpg")
                val out = tempFor(finalFile)
                var fromFrame = false
                var hitName = ""
                val skipOnline = isUnmatchable(item)
                // v0.15.9 (poster fix ③): the anime-trio gate now
                // needs SHELF evidence — the item's own path or its
                // source's root/name passing through an anime shelf.
                // kind == EPISODE alone opened it for every
                // folder-aggregated "show", and live-action
                // trilogies shelved as shows burned a Bangumi round
                // per item (field: 白头神探 / 死神来了6 / 毒液3, all
                // score 0, every session).
                val animeShelf = isAnimeShelf(item) || isAnimeSource(source)
                // v0.15.9 (poster fix ①): show-level negative cache —
                // once one episode's full online chain has
                // hard-missed, siblings skip the online stages for
                // SHOW_MISS_TTL and go local → frames directly.
                val showNeg = !skipOnline && showMissedRecently(context, item)
                val onlineOk = !skipOnline && !showNeg
                // v0.15.18: was the online segment even ARMED for
                // this item (at least one online source enabled)?
                // The decoupled show-miss below keys off this, not
                // off the final outcome.
                val onlineArmed = onlineOk && (
                    Prefs.posterSourceEnabled(context, "douban") ||
                        Prefs.posterSourceEnabled(context, "tvmaze") ||
                        Prefs.posterSourceEnabled(context, "tmdb") ||
                        (animeShelf && (
                            Prefs.posterSourceEnabled(context, "bangumi") ||
                                Prefs.posterSourceEnabled(context, "anilist") ||
                                Prefs.posterSourceEnabled(context, "jikan")))
                    )
                tmdbDlFailed.set(false)
                onlinePosterUrl.set(null)
                var chainThrew = false
                var grabFailed = false
                val ok = try {
                    // Fixed order (v0.14.4: per-source toggles gate the
                    // online steps; the anime trio serves episodes only
                    // and sits between Douban and TVmaze). An online
                    // miss falls through to the frame grab — never
                    // straight to the placeholder. v0.14.16: titles no
                    // database can match (Iwara rips) skip every online
                    // stage and go straight from local files to frames.
                    when {
                        fetchManualPoster(context, item, out) -> {
                            hitName = "手动海报"; true
                        }
                        fetchLocalPoster(context, item, source, out) -> {
                            hitName = "本地文件"; true
                        }
                        onlineOk && fetchShowMemo(context, item, out) -> {
                            hitName = "剧级复用"; true
                        }
                        onlineOk &&
                            Prefs.posterSourceEnabled(context, "douban") &&
                            fetchDouban(context, item, out) -> {
                            hitName = "豆瓣"; true
                        }
                        onlineOk &&
                            animeShelf &&
                            Prefs.posterSourceEnabled(context, "bangumi") &&
                            fetchBangumi(item, out) -> {
                            hitName = "Bangumi"; true
                        }
                        onlineOk &&
                            animeShelf &&
                            Prefs.posterSourceEnabled(context, "anilist") &&
                            fetchAniList(item, out) -> {
                            hitName = "AniList"; true
                        }
                        onlineOk &&
                            animeShelf &&
                            Prefs.posterSourceEnabled(context, "jikan") &&
                            fetchJikan(item, out) -> {
                            hitName = "Jikan"; true
                        }
                        onlineOk &&
                            Prefs.posterSourceEnabled(context, "tvmaze") &&
                            fetchTvMaze(item, out) -> {
                            hitName = "TVmaze"; true
                        }
                        onlineOk &&
                            Prefs.posterSourceEnabled(context, "tmdb") &&
                            fetchTmdb(context, item, out) -> {
                            hitName = "TMDB"; true
                        }
                        grabWithRetry(context, item, source, out, retry = skipOnline)
                            .also { grabFailed = !it } -> {
                            hitName = "抓帧"; fromFrame = true; true
                        }
                        else -> false
                    }
                } catch (e: Exception) {
                    DiagLog.log("海报", "「${item.title.take(40)}」链异常 ${e.javaClass.simpleName}: ${e.message?.take(60)}")
                    chainThrew = true
                    false
                }
                if (ok && out.isFile && out.length() > 0 && IoCaps.fileHasImageMagic(out) && renameInto(out, finalFile)) {
                    miss.delete()
                    writeOrigin(context, item, if (fromFrame) "frame" else "art")
                    if (!fromFrame) deleteFrameGroup(context, item)
                    // v0.14.4: chain outcome into the diagnostic log
                    // (hit-rate analysis). Cache hits are not logged —
                    // only real chain runs.
                    DiagLog.log("海报", "「${item.title.take(40)}」命中 $hitName")
                    // v0.15.18: show-level memos, both directions.
                    // An online hit for an episode teaches its
                    // siblings (positive memo, see recordShowHit).
                    // And an ARMED online segment that the chain
                    // passed through without a hit is recorded
                    // even when the frame grab saved this item —
                    // pre-0.15.18 the grab success swallowed the
                    // online verdict, so every sibling re-ran the
                    // full query ladder （绝命毒师 field storm:
                    // ~124 wasted TMDB queries for 62 episodes).
                    // Manual/local hits never reach the online
                    // stages, so they record nothing.
                    if (item.kind == Kind.EPISODE) {
                        // v0.15.99: the online-hit set was missing
                        // the anime trio and TVmaze — their hits fell
                        // into the miss branch below and recorded a
                        // 6h show-level MISS for a show that had just
                        // been found, sealing its siblings off from
                        // every online source (audit posters M1).
                        if (hitName == "豆瓣" || hitName == "TMDB" ||
                            hitName == "Bangumi" || hitName == "AniList" ||
                            hitName == "Jikan" || hitName == "TVmaze"
                        ) {
                            onlinePosterUrl.get()?.let { recordShowHit(context, item, it) }
                        } else if (onlineArmed && hitName != "剧级复用" &&
                            hitName != "手动海报" && hitName != "本地文件"
                        ) {
                            recordShowMiss(context, item)
                        }
                    }
                    finalFile
                } else {
                    out.delete()
                    // v0.15.9 (poster fixes ⓪②): a miss assembled
                    // from TRANSIENT failures must not pin the
                    // placeholder for the full TTL — the field logs
                    // kept showing exactly that (cold-start grab
                    // bursts, TMDB image downloads dying in a
                    // network flap, the poster then condemned for
                    // 10 minutes). Transient texture = the chain
                    // threw, the item only ever had local+frames
                    // (a grab failure there is contention, not
                    // absence), or TMDB had a poster whose download
                    // failed. Those get a ~60 s negative cache via
                    // a backdated miss stamp; a genuine
                    // no-match-anywhere keeps the full TTL and also
                    // feeds the show-level negative cache.
                    // v0.15.11: fourth texture — a NETWORK-backed
                    // item whose last-resort grab ALSO failed. The
                    // 0.15.9 field log showed a flap killing a whole
                    // chain quietly (no throw, no scored TMDB hit):
                    // every stage just failed on a dead pipe, and
                    // the miss was stamped hard. A network file
                    // that cannot even be frame-read is unproven,
                    // not absent; local files keep the hard stamp
                    // (a failed local grab is likelier a bad file).
                    val soft = chainThrew || skipOnline ||
                        tmdbDlFailed.get() == true ||
                        (grabFailed && isNetworkItem(item))
                    try {
                        miss.writeText("")
                        if (soft) {
                            miss.setLastModified(
                                System.currentTimeMillis() - (MISS_TTL_MS - SOFT_MISS_MS)
                            )
                        }
                    } catch (_: Exception) {}
                    // v0.15.18: the show-level ONLINE verdict is
                    // recorded even when this item's own miss is
                    // soft (e.g. its frame grab died in a network
                    // flap) — the online segment genuinely ran and
                    // genuinely found nothing. A chain exception
                    // leaves the verdict unproven and records none.
                    if (!soft || (onlineArmed && !chainThrew)) {
                        recordShowMiss(context, item)
                    }
                    DiagLog.log(
                        "海报",
                        "「${item.title.take(40)}」全未命中，走占位" +
                            if (soft) "（瞬时失败，短负缓存）" else ""
                    )
                    null
                }
            }
        }
    }

    // ---------- v0.14 animated frame groups (frame-grab posters only) ----

    /** Frames per group; sampled uniformly over the middle 90% of the
     * video (first/last 5% skipped). Each frame is a 320 px-wide JPEG
     * (~80 quality), so a whole group is roughly 0.1–0.25 MB. */
    const val GROUP_FRAMES = 7
    private val groupGate = Semaphore(2)

    /** Where the cached poster came from: "frame" (grabbed) or "art"
     * (a real poster from any earlier chain step); null when unknown. */
    fun originOf(context: Context, item: VideoItem): String? = try {
        val f = File(dir(context), key(item) + ".src")
        if (f.isFile) f.readText().trim().ifEmpty { null } else null
    } catch (_: Exception) { null }

    private fun writeOrigin(context: Context, item: VideoItem, origin: String) {
        try { File(dir(context), key(item) + ".src").writeText(origin) } catch (_: Exception) {}
    }

    /** The frame group for an item, or an empty list when there is no
     * complete group. File-stat only; safe to call from composition. */
    fun frameGroup(context: Context, item: VideoItem): List<File> {
        return try {
            val k = key(item)
            val marker = File(dir(context), "$k.fg")
            if (!marker.isFile) return emptyList()
            val n = marker.readText().trim().toIntOrNull() ?: return emptyList()
            if (n < 3) return emptyList()
            val files = (0 until n).map { File(dir(context), "$k.f$it.jpg") }
            if (files.all { it.isFile && it.length() > 0 }) files else emptyList()
        } catch (_: Exception) {
            emptyList()
        }
    }

    fun deleteFrameGroup(context: Context, item: VideoItem) {
        try {
            val k = key(item)
            for (i in 0 until GROUP_FRAMES) {
                try { File(dir(context), "$k.f$i.jpg").delete() } catch (_: Exception) {}
            }
            try { File(dir(context), "$k.fg").delete() } catch (_: Exception) {}
        } catch (_: Exception) {}
    }

    /**
     * Lazily builds the multi-frame group for a frame-grab poster.
     * Background discipline: single-concurrency gate, called from the
     * poster prefetch tail or the detail page — never on a UI path.
     * Any failure leaves the single-frame poster exactly as it was.
     */
    suspend fun ensureFrameGroup(context: Context, item: VideoItem, sources: List<MediaSource>) {
        if (originOf(context, item) != "frame") return
        if (frameGroup(context, item).size >= 3) return
        groupGate.withPermit {
            withContext(Dispatchers.IO) {
                if (frameGroup(context, item).size >= 3) return@withContext
                val source = sources.firstOrNull { it.id == item.sourceId }
                val k = key(item)
                val written = ArrayList<File>()
                var okCount = 0
                val retriever = MediaMetadataRetriever()
                var mds: MediaDataSource? = null
                try {
                    when {
                        item.uri.startsWith("cinema-smb://") && source != null ->
                            SmbMediaDataSource(source, item.uri).also { mds = it; retriever.setDataSource(it) }
                        item.uri.startsWith("http") && source != null && source.type == SourceType.WEBDAV ->
                            DavMediaDataSource(source, item.uri).also { mds = it; retriever.setDataSource(it) }
                        item.uri.startsWith("http") ->
                            retriever.setDataSource(item.uri, HashMap<String, String>())
                        else ->
                            retriever.setDataSource(context, Uri.parse(item.uri))
                    }
                    val durationMs = retriever.extractMetadata(
                        MediaMetadataRetriever.METADATA_KEY_DURATION)?.toLongOrNull() ?: 0L
                    if (durationMs <= 0) return@withContext
                    // Files are numbered by SUCCESS order (f0, f1, ...) so
                    // a failed sample never leaves a hole in the group.
                    var slot = 0
                    for (i in 0 until GROUP_FRAMES) {
                        val frac = 0.05 + 0.90 * i / (GROUP_FRAMES - 1)
                        val atUs = (durationMs * 1000L * frac).toLong()
                        val bmp = try {
                            retriever.getFrameAtTime(atUs, MediaMetadataRetriever.OPTION_CLOSEST_SYNC)
                        } catch (e: Exception) { null } ?: continue
                        val scaled = scaleDown(bmp, 320)
                        val f = File(dir(context), "$k.f$slot.jpg")
                        // v0.16.2 (M3): compress into a temp file and
                        // rename, same discipline as the main poster.
                        val tmpF = tempFor(f)
                        val good = try {
                            FileOutputStream(tmpF).use { fos ->
                                scaled.compress(Bitmap.CompressFormat.JPEG, 80, fos)
                            }
                            tmpF.length() > 0 && renameInto(tmpF, f)
                        } catch (e: Exception) { false }
                        if (!good) try { tmpF.delete() } catch (_: Exception) {}
                        if (scaled !== bmp) bmp.recycle()
                        scaled.recycle()
                        if (good) { written.add(f); okCount++; slot++ } else {
                            try { f.delete() } catch (_: Exception) {}
                        }
                    }
                    if (okCount >= 3) {
                        // The static wall keeps showing frame 0 (same
                        // bitmap as the group's first frame).
                        // v0.16.2 (M3): via temp + rename, not in place.
                        try {
                            val posterFile = File(dir(context), "$k.jpg")
                            val tmpPoster = tempFor(posterFile)
                            val copied = try {
                                written.first().inputStream().use { inp ->
                                    tmpPoster.outputStream().use { o -> inp.copyTo(o) }
                                }
                                tmpPoster.length() > 0
                            } catch (e: Exception) { false }
                            if (copied) renameInto(tmpPoster, posterFile)
                            else try { tmpPoster.delete() } catch (_: Exception) {}
                        } catch (e: Exception) { /* static poster stays as-is */ }
                        try { File(dir(context), "$k.fg").writeText(okCount.toString()) } catch (_: Exception) {}
                    } else {
                        written.forEach { try { it.delete() } catch (_: Exception) {} }
                    }
                } catch (e: Exception) {
                    written.forEach { try { it.delete() } catch (_: Exception) {} }
                } finally {
                    try { mds?.close() } catch (_: Exception) {}
                    try { retriever.release() } catch (_: Exception) {}
                }
            }
        }
    }

    /**
     * Background pre-resolution after a library scan. v0.14.8 rework
     * (user: 该用多线程就用，没必要省）: workers fan out over the list
     * under the shared resolve gate, so prefetch warms the cache fast
     * without ever monopolising it — a poster the user is actually
     * looking at still gets through. Frame groups no longer ride
     * along — six extra frame extractions per item was the most
     * expensive line of the old sequential walk; Detail builds them
     * on open instead.
     *
     * v0.14.9 (user: 预取可以性能全开）: the warm-up now takes the
     * WHOLE library (the caller used to pass only 30 recent items)
     * with six workers. Two disciplines keep "full throttle" from
     * recreating the SMB contention storms of the 0.14.8 field log:
     * items that already have a cached poster are skipped up front
     * (resolve's cached path would still pay an SMB probe per
     * frame-origin item), and all work quiesces around playback —
     * workers wait while a player page is alive, and resolve itself
     * waits out any in-flight playback open.
     */
    suspend fun prefetch(context: Context, items: List<VideoItem>, sources: List<MediaSource>) {
        val queue = java.util.concurrent.ConcurrentLinkedQueue(
            items.distinctBy { it.sourceId + "|" + it.uri }
                .filter { cachedFile(context, it) == null }
        )
        coroutineScope {
            repeat(6) {
                launch {
                    while (true) {
                        val item = queue.poll() ?: break
                        while (PlaybackActivityTracker.alive > 0) delay(2000)
                        try { resolve(context, item, sources) }
                        catch (e: kotlinx.coroutines.CancellationException) { throw e }
                        catch (e: Exception) { /* keep going */ }
                    }
                }
            }
        }
    }

    // ---------- 1. poster file next to the video ----------

    private fun posterNames(base: String): List<String> =
        listOf("poster.jpg", "$base-poster.jpg", "folder.jpg", "poster.png", "$base-poster.png", "folder.png")

    private fun fetchLocalPoster(context: Context, item: VideoItem, source: MediaSource?, out: File): Boolean =
        when {
            item.uri.startsWith("cinema-smb://") && source != null -> fetchSmbPoster(source, item, out)
            item.uri.startsWith("http") && source != null && source.type == SourceType.WEBDAV ->
                fetchDavPoster(source, item, out)
            item.uri.startsWith("content://") -> fetchSafPoster(context, item, out)
            else -> false
        }

    private fun fetchSafPoster(context: Context, item: VideoItem, out: File): Boolean {
        val itemUri = Uri.parse(item.uri)
        val docId = try { DocumentsContract.getDocumentId(itemUri) } catch (e: Exception) { return false }
        val parent = docId.substringBeforeLast('/', "")
        val base = docId.substringAfterLast('/').substringBeforeLast('.')
        for (name in posterNames(base)) {
            val candId = if (parent.isEmpty()) name else "$parent/$name"
            val candUri = try {
                DocumentsContract.buildDocumentUriUsingTree(itemUri, candId)
            } catch (e: Exception) { continue }
            try {
                val exists = context.contentResolver.query(
                    candUri, arrayOf(DocumentsContract.Document.COLUMN_DOCUMENT_ID),
                    null, null, null
                )?.use { it.moveToFirst() } == true
                if (!exists) continue
                val copied = context.contentResolver.openInputStream(candUri)?.use { input ->
                    FileOutputStream(out).use { o ->
                        IoCaps.copyCapped(input, o, IoCaps.POSTER_MAX)
                    }
                    true
                } ?: false
                if (copied && out.length() > 0 && IoCaps.fileHasImageMagic(out)) return true
                try { out.delete() } catch (_: Exception) {}
            } catch (e: Exception) {
                // try the next candidate name
            }
        }
        return false
    }

    private fun fetchSmbPoster(source: MediaSource, item: VideoItem, out: File): Boolean {
        val parsed = parseSmbItemUri(item.uri) ?: return false
        val (_, shareName, path) = parsed
        val parent = path.substringBeforeLast('/', "")
        val base = path.substringAfterLast('/').substringBeforeLast('.')
        SmbNet.openShare(source, shareName).use { ses ->
            for (name in posterNames(base)) {
                val rel = if (parent.isEmpty()) name else "$parent/$name"
                val winPath = rel.replace('/', '\\')
                val exists = try { ses.share.fileExists(winPath) } catch (e: Exception) { false }
                if (!exists) continue
                val size = try {
                    ses.share.getFileInformation(winPath).standardInformation.endOfFile
                } catch (e: Exception) { continue }
                if (size <= 0 || size > 8 * 1024 * 1024) continue // posters are small; skip surprises
                val f = ses.share.openFile(
                    winPath,
                    EnumSet.of(AccessMask.GENERIC_READ),
                    null,
                    EnumSet.of(SMB2ShareAccess.FILE_SHARE_READ),
                    SMB2CreateDisposition.FILE_OPEN,
                    EnumSet.noneOf(SMB2CreateOptions::class.java)
                )
                try {
                    val reader = SmbBufferedReader(f, size)
                    val buf = ByteArray(256 * 1024)
                    var pos = 0L
                    FileOutputStream(out).use { o ->
                        while (pos < size) {
                            val n = reader.readAt(pos, buf, 0, buf.size)
                            if (n <= 0) break
                            o.write(buf, 0, n)
                            pos += n
                        }
                    }
                } finally {
                    try { f.close() } catch (_: Exception) {}
                }
                if (out.length() > 0 && IoCaps.fileHasImageMagic(out)) return true
                try { out.delete() } catch (_: Exception) {}
            }
        }
        return false
    }

    private fun fetchDavPoster(source: MediaSource, item: VideoItem, out: File): Boolean {
        val parent = item.uri.substringBeforeLast('/', "")
        val base = item.uri.substringAfterLast('/').substringBeforeLast('.')
        for (name in posterNames(base)) {
            if (download("$parent/$name", source.basicAuth(), out)) return true
        }
        return false
    }

    // ---------- shared title helpers for the online sources ----------

    /** Title the poster should be looked up by (show name for episodes). */
    private fun displayTitle(item: VideoItem): String =
        if (item.kind == Kind.EPISODE) (item.showName ?: item.title) else item.title

    private fun stripYear(s: String): String =
        s.replace(YEAR, " ").replace(Regex("\\s+"), " ").trim().trim('-')

    private fun normalizeTitle(s: String): String = PureText.normalizeTitle(s)

    // RELEASE_JUNK / CN_JUNK_MARKERS live in PureText (unit-tested).
    /** Query-side title cleaner — implementation in PureText (unit-tested). */
    fun matchClean(s: String): String = PureText.matchClean(s)

    /** The longest Latin (original-title) phrase inside a cleaned title, if any. */
    fun latinPhrase(cleaned: String): String? = PureText.latinPhrase(cleaned)

    // ---------- 2. Douban (designated primary online source, keyless) ----------

    private data class ScoredPoster(val score: Int, val img: String, val id: String)

    /** A confident Douban match for an item (v0.11 detail page): the
     * subject id is the key into Douban's metadata (see Meta). */
    data class DoubanHit(val id: String, val img: String)

    /**
     * The same scored suggest search the poster chain runs, exposed for
     * metadata lookup: non-null only when the best candidate clears the
     * same confidence bar (score >= 60) and carries a subject id.
     * Blocking (network) — call from an IO context.
     */
    fun doubanMatch(item: VideoItem): DoubanHit? {
        val best = bestDouban(item) ?: return null
        if (best.score < 60 || best.id.isBlank()) return null
        return DoubanHit(best.id, best.img)
    }

    // ---------- Douban suggest: request shapes + channel probe -------
    // Field evidence (2026-11-01): Douban answers suggest queries by
    // client "shape" — some shapes receive data, the stock OkHttp
    // shape got HTTP 200 with an EMPTY array on the user's phone, and
    // in the 0.14.15 field run ALL FOUR shapes (incl. a bare
    // HttpURLConnection) got "[]" from the user's network: the block
    // is at his egress, not in the client. The shapes stay (another
    // network may favour one), but a one-time canary probe decides
    // channel health per process (see probeDouban). Every probe
    // attempt is logged (tag 豆瓣).

    private val doubanH1: OkHttpClient by lazy {
        onlineHttp.newBuilder()
            .protocols(listOf(okhttp3.Protocol.HTTP_1_1))
            .build()
    }

    private val SHAPE_NAMES = listOf("A-h2-desktop", "B-h1-desktop", "C-h1-bare", "D-urlconn")

    // v0.14.16: channel health, probed with a canary query that is
    // guaranteed to have results ("Avatar"). The 0.14.15 field run
    // proved the failure mode is not per-shape: from the user's
    // network EVERY shape can get HTTP 200 + "[]" — and because an
    // empty array still counted as "serving", the per-query scan
    // repeated 4x per title forever. States: 0 unknown, 1 alive
    // (winner shape memoized), 2 dead (suggest abstains).
    // v0.14.20: the 0.14.19 field run showed the channel is FLAKY,
    // not dead — the same shape served real data minutes after an
    // all-empty window (likely rate limiting during poster storms).
    // A one-shot verdict therefore gambles the whole session on one
    // second's luck; a dead verdict now expires after
    // DOUBAN_REPROBE_MS and the next suggest re-probes.
    @Volatile
    private var doubanHealth: Int = 0

    @Volatile
    private var doubanWinner: Int = -1

    @Volatile
    private var doubanDeadSince: Long = 0

    private const val DOUBAN_REPROBE_MS = 10L * 60 * 1000

    private val doubanProbeLock = Object()

    private fun fetchShape(shape: Int, url: String): String? {
        val name = SHAPE_NAMES[shape]
        return try {
            when (shape) {
                3 -> {
                    val conn = java.net.URL(url).openConnection() as java.net.HttpURLConnection
                    conn.connectTimeout = 8000
                    conn.readTimeout = 8000
                    conn.setRequestProperty("User-Agent", BROWSER_UA)
                    conn.setRequestProperty("Referer", "https://movie.douban.com/")
                    val code = conn.responseCode
                    val stream = if (code in 200..299) conn.inputStream else conn.errorStream
                    val text = IoCaps.streamText(stream)
                    DiagLog.log("豆瓣", "形状$name HTTP $code 长度=${text?.length ?: 0}")
                    if (code in 200..299) text else null
                }
                else -> {
                    val client = if (shape == 0) onlineHttp else doubanH1
                    val b = Request.Builder().url(url)
                    if (shape != 2) {
                        b.header("User-Agent", BROWSER_UA)
                        b.header("Referer", "https://movie.douban.com/")
                    }
                    client.newCall(b.build()).execute().use { resp ->
                        val text = IoCaps.bodyText(resp.body)
                        DiagLog.log("豆瓣", "形状$name HTTP ${resp.code} 长度=${text?.length ?: 0}")
                        if (resp.isSuccessful) text else null
                    }
                }
            }
        } catch (e: Exception) {
            DiagLog.log("豆瓣", "形状$name 异常 ${e.javaClass.simpleName}: ${e.message?.take(60)}")
            null
        }
    }

    private fun suggestUrl(query: String): String =
        "https://movie.douban.com/j/subject_suggest?q=" +
            java.net.URLEncoder.encode(query, "UTF-8")

    /** Channel probe (see doubanHealth above). Runs when the
     *  health is unknown, and again once a dead verdict is older
     *  than DOUBAN_REPROBE_MS (v0.14.20 re-probe). */
    private fun probeDouban() {
        synchronized(doubanProbeLock) {
            val wasDead = doubanHealth == 2
            if (doubanHealth == 1) return
            if (wasDead &&
                System.currentTimeMillis() - doubanDeadSince < DOUBAN_REPROBE_MS) return
            val canary = suggestUrl("Avatar")
            for (i in SHAPE_NAMES.indices) {
                val body = fetchShape(i, canary) ?: continue
                val arr = try { JSONArray(body) } catch (e: Exception) { null } ?: continue
                if (arr.length() > 0) {
                    doubanHealth = 1
                    doubanWinner = i
                    DiagLog.log(
                        "豆瓣",
                        if (wasDead) "复探：通道恢复，胜出形状=${SHAPE_NAMES[i]}"
                        else "通道可用，胜出形状=${SHAPE_NAMES[i]}"
                    )
                    return
                }
            }
            doubanHealth = 2
            doubanDeadSince = System.currentTimeMillis()
            DiagLog.log(
                "豆瓣",
                if (wasDead) "复探仍无数据，10 分钟后再探"
                else "通道不可用：四种形状对测试查询均无数据，10 分钟后复探"
            )
        }
    }

    private fun doubanSuggest(query: String): JSONArray? {
        if (doubanHealth != 1) probeDouban()
        if (doubanHealth != 1) return null
        val body = fetchShape(doubanWinner, suggestUrl(query)) ?: return null
        return try { JSONArray(body) } catch (e: Exception) { null }
    }

    /** Titles no online database can ever match (Iwara rips and the
     *  like): the online stages are skipped entirely, which also
     *  stops the app from hammering Douban/TMDB with hopeless queries. */
    fun isUnmatchable(item: VideoItem): Boolean =
        item.title.lowercase().contains("iwara")

    /** Anime shelf test (v0.14.17): the user's library is shelved by
     *  hand, so an item whose NAS path passes through a folder named
     *  动漫/番剧/动画/anime counts as anime even when the scanner
     *  classified the file itself as a movie (single-file releases —
     *  里番 OVAs are the field case). This only widens which poster
     *  sources get asked; their title/year scoring still decides. */
    private fun isAnimeShelf(item: VideoItem): Boolean {
        val p = item.uri.lowercase()
        return p.contains("动漫") || p.contains("番剧") ||
            p.contains("动画") || p.contains("anime")
    }

    /** v0.15.9: the source-side half of the anime-shelf test — an
     * item URI can be relative to its source root, so the root (and
     * the user's own source name) get the same folder-name check.
     * This is what keeps the trio available to a show whose source
     * IS the anime shelf while closing it to movie-shelf items. */
    private fun isAnimeSource(source: MediaSource?): Boolean {
        if (source == null) return false
        val p = (source.root + " " + source.name).lowercase()
        return p.contains("动漫") || p.contains("番剧") ||
            p.contains("动画") || p.contains("anime")
    }

    // ---------- v0.15.9: show-level negative cache ----------

    private val showMissLock = Object()

    private fun showMissFile(context: Context): File =
        File(dir(context), "show_miss.json")

    private fun showKey(item: VideoItem): String? {
        if (item.kind != Kind.EPISODE) return null
        val name = item.showName?.trim().orEmpty()
        if (name.isEmpty()) return null
        return item.sourceId + "|" + name
    }

    private fun showMissedRecently(context: Context, item: VideoItem): Boolean {
        val k = showKey(item) ?: return false
        return try {
            val obj = JSONObject(IoCaps.readSidecarText(showMissFile(context)) ?: "{}")
            val ts = obj.optLong(k, 0L)
            ts > 0 && System.currentTimeMillis() - ts < SHOW_MISS_TTL_MS
        } catch (_: Exception) {
            false
        }
    }

    private fun recordShowMiss(context: Context, item: VideoItem) {
        val k = showKey(item) ?: return
        synchronized(showMissLock) {
            try {
                val f = showMissFile(context)
                val obj = try {
                    JSONObject(IoCaps.readSidecarText(f) ?: "{}")
                } catch (_: Exception) {
                    JSONObject()
                }
                val now = System.currentTimeMillis()
                obj.put(k, now)
                // Opportunistic prune so the file stays tiny.
                val dead = mutableListOf<String>()
                val keys = obj.keys()
                while (keys.hasNext()) {
                    val key = keys.next()
                    if (now - obj.optLong(key, 0L) > SHOW_MISS_TTL_MS) dead.add(key)
                }
                dead.forEach { obj.remove(it) }
                IoCaps.writeTextAtomic(f, obj.toString())
            } catch (_: Exception) {
            }
        }
    }

    // ---------- v0.15.18: show-level POSITIVE memo ----------
    // The mirror of the negative cache: one episode's confident
    // online hit (Douban / TMDB) stores the show's poster URL, and
    // siblings reuse it with a single image download instead of
    // re-running every search stage. Entries live 30 days; a dead
    // URL deletes itself on first failed reuse.

    private const val SHOW_HIT_TTL_MS = 30L * 24 * 60 * 60 * 1000

    private val showHitLock = Object()

    private fun showHitFile(context: Context): File =
        File(dir(context), "show_hits.json")

    private fun recordShowHit(context: Context, item: VideoItem, url: String) {
        val k = showKey(item) ?: return
        synchronized(showHitLock) {
            try {
                val f = showHitFile(context)
                val obj = try {
                    JSONObject(IoCaps.readSidecarText(f) ?: "{}")
                } catch (_: Exception) {
                    JSONObject()
                }
                obj.put(k, JSONObject().put("u", url).put("t", System.currentTimeMillis()))
                IoCaps.writeTextAtomic(f, obj.toString())
                DiagLog.log("海报", "剧级备忘：记下《${item.showName?.take(20)}》的在线海报，后续集直接复用")
            } catch (_: Exception) {
            }
        }
    }

    private fun showHitUrl(context: Context, item: VideoItem): String? {
        val k = showKey(item) ?: return null
        return try {
            val entry = JSONObject(IoCaps.readSidecarText(showHitFile(context)) ?: "{}").optJSONObject(k)
                ?: return null
            val t = entry.optLong("t", 0L)
            if (t <= 0 || System.currentTimeMillis() - t > SHOW_HIT_TTL_MS) return null
            entry.optString("u").takeIf { it.isNotBlank() }
        } catch (_: Exception) {
            null
        }
    }

    private fun forgetShowHit(context: Context, item: VideoItem) {
        val k = showKey(item) ?: return
        synchronized(showHitLock) {
            try {
                val f = showHitFile(context)
                val obj = JSONObject(IoCaps.readSidecarText(f) ?: "{}")
                obj.remove(k)
                IoCaps.writeTextAtomic(f, obj.toString())
            } catch (_: Exception) {
            }
        }
    }

    // ---------- v0.15.86: show-level Douban-id memo ----------
    // The id twin of the poster-URL memo above: when any episode
    // (poster chain or detail page) pins its show's Douban subject
    // id, siblings read it back instead of re-running the suggest
    // ladder per episode. Meta.load is the main consumer. Entries
    // live 30 days like the URL memo.

    private val showIdLock = Object()

    private fun showIdFile(context: Context): File =
        File(dir(context), "show_ids.json")

    fun showDoubanId(context: Context, item: VideoItem): String? {
        val k = showKey(item) ?: return null
        return try {
            val entry = JSONObject(IoCaps.readSidecarText(showIdFile(context)) ?: "{}").optJSONObject(k)
                ?: return null
            val t = entry.optLong("t", 0L)
            if (t <= 0 || System.currentTimeMillis() - t > SHOW_HIT_TTL_MS) return null
            entry.optString("i").takeIf { it.isNotBlank() }
        } catch (_: Exception) {
            null
        }
    }

    fun noteShowDoubanId(context: Context, item: VideoItem, id: String) {
        if (id.isBlank()) return
        val k = showKey(item) ?: return
        synchronized(showIdLock) {
            try {
                val f = showIdFile(context)
                val obj = try {
                    JSONObject(IoCaps.readSidecarText(f) ?: "{}")
                } catch (_: Exception) {
                    JSONObject()
                }
                obj.put(k, JSONObject().put("i", id).put("t", System.currentTimeMillis()))
                IoCaps.writeTextAtomic(f, obj.toString())
                DiagLog.log("海报", "剧级备忘：记下《${item.showName?.take(20)}》的豆瓣 id，后续集详情页直接复用")
            } catch (_: Exception) {
            }
        }
    }

    /** Read-only bridge for Meta: a recorded full-chain show miss
     * certainly implies no Douban id exists for the show. Meta
     * never WRITES show_miss (its Douban-only attempt does not
     * prove the whole online segment missed). */
    fun showMissed(context: Context, item: VideoItem): Boolean =
        showMissedRecently(context, item)

    /** Bridge for Meta's own negative memo (v0.15.96): the show
     * key an item belongs to, so Meta can key its per-show miss
     * records exactly the way this chain keys show_miss. */
    fun showKeyOf(item: VideoItem): String? = showKey(item)

    /** The memo stage itself: download the show's remembered
     * poster URL into this episode's own cache slot. */
    private fun fetchShowMemo(context: Context, item: VideoItem, out: File): Boolean {
        val url = showHitUrl(context, item) ?: return false
        val headers = mapOf(
            "User-Agent" to BROWSER_UA, "Referer" to "https://movie.douban.com/"
        )
        val ok = download(url, null, out, onlineHttp, headers)
        if (!ok) forgetShowHit(context, item)
        return ok
    }

    // ---------- manual poster override (v0.14.19) ----------

    /** The user's own poster pick (poster_overrides.json) beats
     *  every automatic stage — same doctrine as the kind pins:
     *  manual > source > auto. A failed download falls through to
     *  the normal chain instead of leaving the item posterless. */
    private fun fetchManualPoster(context: Context, item: VideoItem, out: File): Boolean {
        val url = PosterOverrides.urlFor(context, ItemState.key(item)) ?: return false
        val okDl = download(url, null, out, onlineHttp)
        if (!okDl) DiagLog.log("海报", "「${item.title.take(30)}」手动海报图下载失败")
        return okDl
    }

    /** Forgets the cached poster (and any frame group) so the next
     *  resolve() re-runs the chain — called when the user pins or
     *  clears a manual poster on the detail page. */
    fun bustCover(context: Context, item: VideoItem) {
        try {
            val k = key(item)
            File(dir(context), "$k.jpg").delete()
            File(dir(context), "$k.miss").delete()
            File(dir(context), "$k.src").delete()
            deleteFrameGroup(context, item)
        } catch (_: Exception) { }
    }

    /** One TMDB multi-search hit for the manual poster picker. */
    data class TmdbCandidate(
        val title: String, val year: String, val mediaType: String,
        val posterUrl: String,
        val thumbUrl: String
    )

    /** Candidate posters for the detail page's manual picker: the
     *  same search/multi the chain uses (v0.14.19), unfiltered —
     *  the human does the filtering. */
    suspend fun tmdbCandidates(context: Context, query: String): List<TmdbCandidate> {
        val apiKey = Prefs.tmdbApiKey(context)
        if (apiKey.isBlank() || query.isBlank()) return emptyList()
        val url = "https://api.themoviedb.org/3/search/multi?api_key=$apiKey" +
            "&language=zh-CN&include_adult=true&query=" +
            java.net.URLEncoder.encode(query, "UTF-8")
        val body = withContext(Dispatchers.IO) { httpGet(url, null, onlineHttp) }
            ?: return emptyList()
        val results = try { JSONObject(body).optJSONArray("results") } catch (e: Exception) { null }
            ?: return emptyList()
        val list = mutableListOf<TmdbCandidate>()
        for (i in 0 until results.length()) {
            val r = results.optJSONObject(i) ?: continue
            val mt = r.optString("media_type")
            if (mt != "movie" && mt != "tv") continue
            val poster = r.optString("poster_path").takeIf { it.isNotBlank() } ?: continue
            list += TmdbCandidate(
                title = r.optString("title").ifBlank { r.optString("name") },
                year = r.optString("release_date").ifBlank { r.optString("first_air_date") }.take(4),
                mediaType = mt,
                posterUrl = "https://image.tmdb.org/t/p/w500$poster",
                thumbUrl = "https://image.tmdb.org/t/p/w185$poster"
            )
        }
        return list
    }

    /** Downloads an arbitrary image URL to [out] (picker thumbs). */
    fun downloadUrl(url: String, out: File): Boolean = download(url, null, out, onlineHttp)

    private fun scoreCandidate(
        cand: JSONObject, targets: List<String>, itemYear: Int?, isEpisode: Boolean
    ): Int = PureScore.scoreDouban(
        listOf(cand.optString("title"), cand.optString("sub_title")),
        cand.optString("year").take(4).toIntOrNull(),
        cand.optString("type"),
        targets, itemYear, isEpisode
    )

    /** The highest-scored suggest candidate across all query paths. */
    private fun bestDouban(item: VideoItem): ScoredPoster? {
        val raw = displayTitle(item)
        val yearMatch = YEAR.find(raw)
        val itemYear = yearMatch?.value?.toIntOrNull()
        val cleaned = stripYear(raw)
        if (cleaned.isEmpty()) return null
        val isEpisode = item.kind == Kind.EPISODE
        // Query ladder (v0.14.13): scene names are "Title Year junk" —
        // the pre-year phrase is the purest query ("Venom The Last
        // Dance"), the junk-stripped full title backs it up, and the
        // raw cleaned title + its Latin phrase keep the old dual-path
        // behaviour for names that carry no junk. Candidates from
        // every query are merged and scored uniformly against every
        // target, so a hit on any rung can win.
        val beforeYear = yearMatch?.let { raw.substring(0, it.range.first) } ?: ""
        val latin = latinPhrase(matchClean(cleaned)) ?: latinPhrase(cleaned)
        val targets = listOf(
            matchClean(beforeYear),
            matchClean(cleaned),
            cleaned,
            latin ?: ""
        ).filter { it.isNotEmpty() }.distinct()
        if (targets.isEmpty()) return null
        var best: ScoredPoster? = null
        for (q in targets) {
            val arr = doubanSuggest(q) ?: continue
            for (i in 0 until arr.length()) {
                val cand = arr.optJSONObject(i) ?: continue
                val img = cand.optString("img").takeIf { it.isNotBlank() } ?: continue
                val s = scoreCandidate(cand, targets, itemYear, isEpisode)
                if (best == null || s > best!!.score) {
                    best = ScoredPoster(s, img, cand.optString("id"))
                }
            }
        }
        DiagLog.log("豆瓣", "「${item.title.take(30)}」targets=$targets best=${best?.score ?: -1} id=${best?.id ?: "-"}")
        return best
    }

    private fun fetchDouban(context: Context, item: VideoItem, out: File): Boolean {
        val hit = bestDouban(item) ?: return false
        if (hit.score < 60) return false // not confident: rather grab a frame than a wrong poster
        if (hit.id.isNotBlank()) noteShowDoubanId(context, item, hit.id)
        val headers = mapOf("User-Agent" to BROWSER_UA, "Referer" to "https://movie.douban.com/")
        val large = hit.img.replace("s_ratio_poster", "l_ratio_poster")
        if (large != hit.img && download(large, null, out, onlineHttp, headers)) {
            onlinePosterUrl.set(large) // v0.15.18: show memo feed
            return true
        }
        if (download(hit.img, null, out, onlineHttp, headers)) {
            onlinePosterUrl.set(hit.img)
            return true
        }
        return false
    }

    // ---------- 2.5 v0.14.4: anime trio (episodes only, keyless) ----
    //
    // Bangumi / AniList / Jikan, in this order between Douban and
    // TVmaze. Same matching discipline as Douban: title + year
    // scoring (equality 100 / containment 40 / year 0→+50, 1→+20,
    // ≥3→−30) with the same confidence bar (>= 60) — a weak match
    // falls through to the next source, never to a wrong poster.
    // Every failure mode (timeout, 403/429, empty, malformed) maps
    // to null/false and the chain moves on.

    /** Title+year scoring shared by the anime trio (Douban's weights,
     * minus the type bonus — these endpoints are anime-only already). */
    private fun scoreAnimeCandidate(
        candTitles: List<String>, targets: List<String>, candYear: Int?, itemYear: Int?
    ): Int {
        var titleScore = 0
        val normTargets = targets.map { normalizeTitle(it) }.filter { it.isNotEmpty() }
        for (ct in candTitles.map { normalizeTitle(it) }.filter { it.isNotEmpty() }) {
            for (t in normTargets) {
                if (ct == t) titleScore = maxOf(titleScore, 100)
                else if (ct.length >= 2 && t.length >= 2 && (ct.contains(t) || t.contains(ct))) {
                    titleScore = maxOf(titleScore, 40)
                }
            }
        }
        var score = titleScore
        if (candYear != null && itemYear != null) {
            score += when (val d = kotlin.math.abs(candYear - itemYear)) {
                0 -> 50
                1 -> 20
                else -> if (d >= 3) -30 else 0
            }
        }
        return score
    }

    /** Bangumi (api.bgm.tv legacy subject search, type=2 动画）:
     * the strongest Chinese-title matcher of the trio — Bangumi's
     * catalogue is Chinese-curated, so the cleaned （中文） name is
     * the primary query and name_cn a first-class candidate field.
     * Poster = images.large (fallback common → medium). */
    private fun fetchBangumi(item: VideoItem, out: File): Boolean {
        val raw = displayTitle(item)
        val itemYear = YEAR.find(raw)?.value?.toIntOrNull()
        val cleaned = stripYear(raw)
        if (cleaned.isEmpty()) return false
        val latin = latinPhrase(matchClean(cleaned)) ?: latinPhrase(cleaned)
        val targets = listOfNotNull(cleaned, latin?.takeIf { it != cleaned })
        var bestImg: String? = null
        var bestScore = -1
        for (q in targets) {
            val url = "https://api.bgm.tv/search/subject/" +
                java.net.URLEncoder.encode(q, "UTF-8") +
                "?type=2&responseGroup=large&max_results=10"
            val body = httpGet(url, null, onlineHttp, mapOf("User-Agent" to BROWSER_UA))
                ?: continue
            val list = try { JSONObject(body).optJSONArray("list") } catch (e: Exception) { null }
                ?: continue
            DiagLog.log("番剧", "Bangumi 查询「${q.take(30)}」结果 ${list.length()} 条")
            for (i in 0 until list.length()) {
                val cand = list.optJSONObject(i) ?: continue
                val images = cand.optJSONObject("images") ?: continue
                val img = images.optString("large").ifBlank { images.optString("common") }
                    .ifBlank { images.optString("medium") }
                    .takeIf { it.isNotBlank() } ?: continue
                val year = cand.optString("air_date").take(4).toIntOrNull()
                val s = scoreAnimeCandidate(
                    listOf(cand.optString("name"), cand.optString("name_cn")),
                    targets, year, itemYear
                )
                if (s > bestScore) {
                    bestScore = s
                    bestImg = img
                }
            }
        }
        val img = bestImg ?: return false
        if (bestScore < 60) {
            DiagLog.log("番剧", "Bangumi「${item.title.take(30)}」最佳分 $bestScore < 60")
            return false
        }
        return download(img, null, out, onlineHttp, mapOf("User-Agent" to BROWSER_UA))
    }

    /** AniList (api.anilist.co GraphQL): romaji/English titles are
     * its index strength — exactly what VCB-style file names carry —
     * so the Latin phrase is queried first, the cleaned name second.
     * Poster = coverImage.extraLarge (fallback large). */
    private fun fetchAniList(item: VideoItem, out: File): Boolean {
        val raw = displayTitle(item)
        val itemYear = YEAR.find(raw)?.value?.toIntOrNull()
        val cleaned = stripYear(raw)
        if (cleaned.isEmpty()) return false
        val latin = latinPhrase(matchClean(cleaned)) ?: latinPhrase(cleaned)
        val queries = listOfNotNull(latin, cleaned.takeIf { it != latin })
        val targets = listOfNotNull(cleaned, latin)
        val gql = "query (\$search: String) { Page(perPage: 8) { media(search: \$search, " +
            "type: ANIME, sort: SEARCH_MATCH) { title { romaji english native } " +
            "startDate { year } coverImage { extraLarge large } } } }"
        var bestImg: String? = null
        var bestScore = -1
        for (q in queries) {
            val payload = JSONObject()
                .put("query", gql)
                .put("variables", JSONObject().put("search", q))
                .toString()
            val body = httpPostJson("https://api.anilist.co", payload) ?: continue
            val media = try {
                JSONObject(body).optJSONObject("data")?.optJSONObject("Page")
                    ?.optJSONArray("media")
            } catch (e: Exception) { null } ?: continue
            DiagLog.log("番剧", "AniList 查询「${q.take(30)}」结果 ${media.length()} 条")
            for (i in 0 until media.length()) {
                val m = media.optJSONObject(i) ?: continue
                val cover = m.optJSONObject("coverImage") ?: continue
                val img = cover.optString("extraLarge").ifBlank { cover.optString("large") }
                    .takeIf { it.isNotBlank() } ?: continue
                val t = m.optJSONObject("title")
                val titles = listOf(
                    t?.optString("romaji") ?: "",
                    t?.optString("english") ?: "",
                    t?.optString("native") ?: ""
                )
                val y = m.optJSONObject("startDate")?.optInt("year", 0) ?: 0
                val s = scoreAnimeCandidate(titles, targets, if (y > 0) y else null, itemYear)
                if (s > bestScore) {
                    bestScore = s
                    bestImg = img
                }
            }
        }
        val img = bestImg ?: return false
        if (bestScore < 60) {
            DiagLog.log("番剧", "AniList「${item.title.take(30)}」最佳分 $bestScore < 60")
            return false
        }
        return download(img, null, out, onlineHttp)
    }

    // Jikan (MyAnimeList) rate-limits hard (~3 req/s, 60/min).
    // Serialize its API calls behind a lock and keep >= 400 ms
    // between them; poster downloads go to MAL's CDN, not the API,
    // and are not throttled. The sleep runs on the caller's IO
    // thread inside resolve()'s semaphore — never on a UI thread.
    private val jikanLock = Any()

    @Volatile
    private var jikanLastMs = 0L

    private fun jikanThrottle() {
        synchronized(jikanLock) {
            val wait = 400L - (System.currentTimeMillis() - jikanLastMs)
            if (wait > 0) {
                try {
                    Thread.sleep(wait)
                } catch (_: InterruptedException) {
                }
            }
            jikanLastMs = System.currentTimeMillis()
        }
    }

    /** Jikan (api.jikan.moe/v4): MyAnimeList fallback for the trio.
     * Latin phrase first (MAL is English-indexed), cleaned second.
     * Poster = images.jpg.large_image_url (fallback image_url). */
    private fun fetchJikan(item: VideoItem, out: File): Boolean {
        val raw = displayTitle(item)
        val itemYear = YEAR.find(raw)?.value?.toIntOrNull()
        val cleaned = stripYear(raw)
        if (cleaned.isEmpty()) return false
        val latin = latinPhrase(matchClean(cleaned)) ?: latinPhrase(cleaned)
        val queries = listOfNotNull(latin, cleaned.takeIf { it != latin })
        val targets = listOfNotNull(cleaned, latin)
        var bestImg: String? = null
        var bestScore = -1
        for (q in queries) {
            jikanThrottle()
            val url = "https://api.jikan.moe/v4/anime?limit=8&q=" +
                java.net.URLEncoder.encode(q, "UTF-8")
            val body = httpGet(url, null, onlineHttp, mapOf("User-Agent" to BROWSER_UA))
                ?: continue
            val data = try { JSONObject(body).optJSONArray("data") } catch (e: Exception) { null }
                ?: continue
            DiagLog.log("番剧", "Jikan 查询「${q.take(30)}」结果 ${data.length()} 条")
            for (i in 0 until data.length()) {
                val m = data.optJSONObject(i) ?: continue
                val jpg = m.optJSONObject("images")?.optJSONObject("jpg") ?: continue
                val img = jpg.optString("large_image_url").ifBlank { jpg.optString("image_url") }
                    .takeIf { it.isNotBlank() } ?: continue
                val year = m.optInt("year", 0).takeIf { it > 0 }
                    ?: m.optJSONObject("aired")?.optString("from")?.take(4)?.toIntOrNull()
                val s = scoreAnimeCandidate(
                    listOf(
                        m.optString("title"), m.optString("title_english"),
                        m.optString("title_japanese")
                    ),
                    targets, year, itemYear
                )
                if (s > bestScore) {
                    bestScore = s
                    bestImg = img
                }
            }
        }
        val img = bestImg ?: return false
        if (bestScore < 60) {
            DiagLog.log("番剧", "Jikan「${item.title.take(30)}」最佳分 $bestScore < 60")
            return false
        }
        return download(img, null, out, onlineHttp)
    }

    // ---------- 3. TVmaze (episodes only, keyless) ----------

    private fun fetchTvMaze(item: VideoItem, out: File): Boolean {
        if (item.kind != Kind.EPISODE) return false
        val cleaned = stripYear(item.showName ?: item.title)
        if (cleaned.isEmpty()) return false
        // TVmaze indexes mostly Latin titles: prefer the original-name phrase
        // when the file name carries one, else query the cleaned name as-is.
        val q = latinPhrase(matchClean(cleaned)) ?: latinPhrase(cleaned) ?: cleaned
        val url = "https://api.tvmaze.com/search/shows?q=" +
            java.net.URLEncoder.encode(q, "UTF-8")
        val body = httpGet(url, null, onlineHttp, mapOf("User-Agent" to BROWSER_UA)) ?: return false
        val arr = try { JSONArray(body) } catch (e: Exception) { return false }
        // v0.15.99: score every candidate and demand the same ≥60
        // bar as the rest of the chain (audit posters M2) — the
        // first result with an image used to be pasted unscored,
        // so a same-named wrong show could stick in cache for good.
        val rawTitle = item.showName ?: item.title
        val itemYear = YEAR.find(rawTitle)?.value?.toIntOrNull()
        var bestPoster: String? = null
        var bestScore = -1
        for (i in 0 until arr.length()) {
            val show = arr.optJSONObject(i)?.optJSONObject("show") ?: continue
            val image = show.optJSONObject("image") ?: continue
            val poster = image.optString("original").takeIf { it.isNotBlank() }
                ?: image.optString("medium").takeIf { it.isNotBlank() }
                ?: continue
            val s = PureScore.scoreDouban(
                listOf(show.optString("name")),
                show.optString("premiered").take(4).toIntOrNull(),
                "tv",
                listOf(q, cleaned),
                itemYear,
                isEpisode = true
            )
            if (s > bestScore) {
                bestScore = s
                bestPoster = poster
            }
        }
        val poster = bestPoster ?: return false
        if (bestScore < 60) return false
        return download(poster, null, out, onlineHttp)
    }

    // ---------- 4. TMDB (only with the user's own key) ----------

    private fun fetchTmdb(context: Context, item: VideoItem, out: File): Boolean {
        val apiKey = Prefs.tmdbApiKey(context)
        if (apiKey.isBlank()) return false
        val isEpisode = item.kind == Kind.EPISODE
        val rawTitle = if (isEpisode) (item.showName ?: item.title) else item.title
        // Query ladder (v0.14.18): the raw filename is poison for
        // TMDB search — "… Eng Fre Ger Ita … Atmos-SGF" returns zero
        // results (Venom case, 0.14.16 field log). Clean it the same
        // way the Douban matcher does.
        val beforeYear = YEAR.find(rawTitle)
            ?.let { rawTitle.substring(0, it.range.first) } ?: rawTitle
        val queries = listOf(
            matchClean(beforeYear),
            matchClean(stripYear(rawTitle)),
            latinPhrase(matchClean(stripYear(rawTitle))) ?: ""
        ).map { it.trim() }.filter { it.length >= 2 }.distinct()
        if (queries.isEmpty()) return false
        // v0.14.19 (nPlayer recipe): search/multi mixes movies and
        // TV into one relevance order — a misclassified item still
        // matches. Multi has no year parameter.
        // v0.14.20: the winner is no longer "first poster in
        // relevance order" — every candidate is scored with the
        // shared title+year weights against the full query ladder
        // (plus a small bonus for the kind-matching media type) and
        // must clear the same >= 60 bar as every other scored
        // source. A remake or namesake below the bar falls through
        // to the frame grab instead of silently wearing the wrong
        // poster.
        val wantType = if (isEpisode) "tv" else "movie"
        val itemYear = YEAR.find(rawTitle)?.value?.toIntOrNull()
        var dlFailed = false
        for (query in queries) {
            val url = "https://api.themoviedb.org/3/search/multi?api_key=$apiKey" +
                "&language=zh-CN&include_adult=true" +
                "&query=" + java.net.URLEncoder.encode(query, "UTF-8")
            val body = httpGet(url, null, onlineHttp) ?: continue
            val results = try { JSONObject(body).optJSONArray("results") } catch (e: Exception) { null }
                ?: continue
            DiagLog.log("海报", "TMDB 查询「${query.take(40)}」结果 ${results.length()} 条")
            var bestPoster: String? = null
            var bestScore = -1
            for (i in 0 until results.length()) {
                val r = results.optJSONObject(i) ?: continue
                val mt = r.optString("media_type")
                if (mt == "person") continue
                val poster = r.optString("poster_path").takeIf { it.isNotBlank() } ?: continue
                val t1 = r.optString("title").ifBlank { r.optString("name") }
                val t2 = r.optString("original_title").ifBlank { r.optString("original_name") }
                val dateStr = r.optString("release_date").ifBlank { r.optString("first_air_date") }
                var s = scoreAnimeCandidate(listOf(t1, t2), queries, dateStr.take(4).toIntOrNull(), itemYear)
                if (mt == wantType) s += 10
                if (s > bestScore) {
                    bestScore = s
                    bestPoster = poster
                }
            }
            val bp = bestPoster ?: continue
            if (bestScore < 60) {
                DiagLog.log("海报", "「${item.title.take(30)}」TMDB 最佳候选分 $bestScore < 60，不贴")
                continue
            }
            if (download("https://image.tmdb.org/t/p/w342$bp", null, out, onlineHttp)) {
                // v0.15.18: the memo stores the w500 variant —
                // siblings reusing it get the better image.
                onlinePosterUrl.set("https://image.tmdb.org/t/p/w500$bp")
                return true
            }
            dlFailed = true
        }
        if (dlFailed) {
            // v0.15.9: tell resolve() this miss is transient — the
            // poster EXISTS, only its download died (field: image
            // CDN hiccups during NAS flaps). Short negative cache.
            tmdbDlFailed.set(true)
            DiagLog.log("海报", "「${item.title.take(30)}」TMDB 有海报但图下载失败")
        }
        return false
    }

    // ---------- 5. frame grab (always runs before the placeholder) ----------

    /** v0.15.9 (poster fix ⓪): grabs pass through [grabGate] so a
     * cold-start wall of cards cannot storm the SMB pipe with
     * retrievers, and an online-skipping item (frames are its ONLY
     * source) gets one short-delayed retry — a burst failure is
     * contention, not absence. */
    @Volatile private var lowMemCache: Boolean? = null

    /** Small-heap device test (standard memory class < 192 MB —
     * the LG Q910's 96 MB class is the field case). Cached: the
     * class never changes at runtime. */
    private fun lowMemDevice(context: Context): Boolean = lowMemCache ?: run {
        val mc = try {
            (context.applicationContext.getSystemService(Context.ACTIVITY_SERVICE)
                as? android.app.ActivityManager)?.memoryClass ?: 512
        } catch (_: Exception) { 512 }
        (mc < 192).also { lowMemCache = it }
    }

    private suspend fun grabWithRetry(
        context: Context, item: VideoItem, source: MediaSource?, out: File,
        retry: Boolean
    ): Boolean {
        // v0.15.18: on a small-heap device, a retriever grab DURING
        // playback competes for the same starved heap the player
        // is trying to survive on (the OOM case). Skip it — the
        // miss lands soft for network items and the poster simply
        // resolves after playback, when the heap is free again.
        if (lowMemDevice(context) && PlaybackActivityTracker.alive > 0) {
            DiagLog.log("海报", "「${item.title.take(30)}」低内存设备播放中，抓帧让行")
            return false
        }
        // v0.15.11: while a player is alive, grabs additionally
        // pass a 1-permit gate (fully serial). The user's library
        // disk hangs off a USB port on his soft router; parallel
        // seek-heavy retrievers thrash it against the playback
        // stream — the field logs' SMB timeouts cluster exactly
        // in those grab storms. Posters can grow slowly; playback
        // must not fight the disk head.
        val serial = PlaybackActivityTracker.alive > 0
        suspend fun once(): Boolean =
            if (serial) {
                grabPlayGate.withPermit {
                    grabGate.withPermit { grabFrame(context, item, source, out) }
                }
            } else {
                grabGate.withPermit { grabFrame(context, item, source, out) }
            }
        if (once()) return true
        if (!retry) return false
        delay(900)
        return once()
    }

    /** True when the item is read over the network (SMB source or
     * an http(s) URL), as opposed to a local/SAF file. */
    private fun isNetworkItem(item: VideoItem): Boolean =
        item.uri.startsWith("cinema-smb://") || item.uri.startsWith("http")

    /** Near-black test for the grab pick: probe a 24x24 copy —
     * a frame counts as black when its mean luma is under 10 AND
     * more than 85% of its pixels sit below luma 16. A night scene
     * with any lit subject passes easily; a fade or black card
     * does not. */
    private fun isBlackFrame(bmp: Bitmap): Boolean {
        val probe = try {
            Bitmap.createScaledBitmap(bmp, 24, 24, true)
        } catch (_: Exception) {
            return false
        }
        return try {
            val px = IntArray(24 * 24)
            probe.getPixels(px, 0, 24, 0, 0, 24, 24)
            var sum = 0L
            var dark = 0
            for (c in px) {
                val lum = ((c shr 16 and 0xFF) + (c shr 8 and 0xFF) + (c and 0xFF)) / 3
                sum += lum
                if (lum < 16) dark++
            }
            val mean = sum.toDouble() / px.size
            mean < 10.0 && dark.toDouble() / px.size > 0.85
        } catch (_: Exception) {
            false
        } finally {
            if (probe !== bmp) probe.recycle()
        }
    }

    private fun grabFrame(context: Context, item: VideoItem, source: MediaSource?, out: File): Boolean {
        val retriever = MediaMetadataRetriever()
        var mds: MediaDataSource? = null
        try {
            when {
                item.uri.startsWith("cinema-smb://") && source != null ->
                    SmbMediaDataSource(source, item.uri).also { mds = it; retriever.setDataSource(it) }
                item.uri.startsWith("http") && source != null && source.type == SourceType.WEBDAV ->
                    DavMediaDataSource(source, item.uri).also { mds = it; retriever.setDataSource(it) }
                item.uri.startsWith("http") ->
                    retriever.setDataSource(item.uri, HashMap<String, String>())
                else ->
                    retriever.setDataSource(context, Uri.parse(item.uri))
            }
            val durationMs = retriever.extractMetadata(MediaMetadataRetriever.METADATA_KEY_DURATION)
                ?.toLongOrNull() ?: 0L
            // v0.15.86: multi-frame pick — the 10% frame is often a
            // fade-from-black or a black title card, and the old
            // single grab framed it as the poster. Try 10% / 25% /
            // 40% and keep the first frame that is not (near-)black;
            // if every candidate is dark the film itself is dark
            // and the first frame stands, exactly the old floor.
            // Stops at the first pass, so a normal source still
            // costs one frame read.
            val stampsUs: List<Long> = if (durationMs > 0) {
                listOf(10L, 25L, 40L).map { durationMs * 1000L * it / 100 }.distinct()
            } else {
                listOf(1_000_000L)
            }
            var bmp: Bitmap? = null
            var fallback: Bitmap? = null
            for ((idx, at) in stampsUs.withIndex()) {
                val f = try {
                    retriever.getFrameAtTime(at, MediaMetadataRetriever.OPTION_CLOSEST_SYNC)
                } catch (_: Exception) {
                    null
                } ?: continue
                if (fallback == null) fallback = f
                if (!isBlackFrame(f)) {
                    bmp = f
                    if (idx > 0) {
                        DiagLog.log("海报", "抓帧挑帧：《${item.title.take(24)}》前帧过黑，改用第 ${idx + 1} 个取帧点")
                    }
                    break
                }
                if (f !== fallback) f.recycle()
            }
            val chosen = bmp ?: fallback
            if (bmp != null && fallback != null && bmp !== fallback) fallback.recycle()
            if (chosen == null) return false
            val bmp2 = chosen
            val scaled = scaleDown(bmp2, 480)
            FileOutputStream(out).use { fos ->
                scaled.compress(Bitmap.CompressFormat.JPEG, 82, fos)
            }
            if (scaled !== bmp2) bmp2.recycle()
            scaled.recycle()
            return out.length() > 0
        } catch (e: Exception) {
            return false
        } finally {
            try { mds?.close() } catch (_: Exception) {}
            try { retriever.release() } catch (_: Exception) {}
        }
    }

    // ---------- technical info for the detail page (v0.11) ----------

    /** Container facts for the detail page's 技术信息 block. */
    data class TechInfo(
        val durationMs: Long,
        val width: Int,
        val height: Int,
        val bitrate: Int,
        val frameRate: Int,
        // v0.12: coarse color-standard label from container metadata
        // (retriever keys only — no DV/profile detection at this level;
        // the player info dialog reads the live Format and is exact).
        val colorLabel: String? = null
    )

    /**
     * Duration / resolution / bitrate via MediaMetadataRetriever, wired
     * to the same data sources as the frame grab (local file, SMB bridge,
     * WebDAV bridge, plain http). Blocking IO; null when the container
     * yields nothing readable.
     */
    fun techInfo(context: Context, item: VideoItem, source: MediaSource?): TechInfo? {
        // E3: a recently-failed probe is not retried for a while —
        // the background duration filler used to re-probe every bad
        // file / offline NAS entry on every library change.
        if (!DurationCache.shouldProbe(item.uri)) return null
        val retriever = MediaMetadataRetriever()
        var mds: MediaDataSource? = null
        try {
            when {
                item.uri.startsWith("cinema-smb://") && source != null ->
                    SmbMediaDataSource(source, item.uri).also { mds = it; retriever.setDataSource(it) }
                item.uri.startsWith("http") && source != null && source.type == SourceType.WEBDAV ->
                    DavMediaDataSource(source, item.uri).also { mds = it; retriever.setDataSource(it) }
                item.uri.startsWith("http") ->
                    retriever.setDataSource(item.uri, HashMap<String, String>())
                else ->
                    retriever.setDataSource(context, Uri.parse(item.uri))
            }
            fun meta(key: Int): String? = try { retriever.extractMetadata(key) } catch (_: Exception) { null }
            val durationMs = meta(MediaMetadataRetriever.METADATA_KEY_DURATION)?.toLongOrNull() ?: 0L
            var w = meta(MediaMetadataRetriever.METADATA_KEY_VIDEO_WIDTH)?.toIntOrNull() ?: 0
            var h = meta(MediaMetadataRetriever.METADATA_KEY_VIDEO_HEIGHT)?.toIntOrNull() ?: 0
            val rotation = meta(MediaMetadataRetriever.METADATA_KEY_VIDEO_ROTATION)?.toIntOrNull() ?: 0
            if (rotation == 90 || rotation == 270) {
                val t = w; w = h; h = t
            }
            val bitrate = meta(MediaMetadataRetriever.METADATA_KEY_BITRATE)?.toIntOrNull() ?: 0
            val frameRate = meta(MediaMetadataRetriever.METADATA_KEY_CAPTURE_FRAMERATE)
                ?.toFloatOrNull()?.toInt() ?: 0
            // v0.12 color, retriever-grade: COLOR_TRANSFER 16 = PQ
            // (ST 2084) -> HDR10, 18 = HLG; COLOR_STANDARD 6 = BT.2020
            // with an SDR transfer is wide-gamut SDR. Keys are API 30+;
            // older containers simply yield null and the row is hidden.
            val colorLabel: String? = if (android.os.Build.VERSION.SDK_INT >= 30) {
                val transfer = meta(MediaMetadataRetriever.METADATA_KEY_COLOR_TRANSFER)?.toIntOrNull()
                val standard = meta(MediaMetadataRetriever.METADATA_KEY_COLOR_STANDARD)?.toIntOrNull()
                when {
                    transfer == 16 -> "HDR10（容器元数据）"
                    transfer == 18 -> "HLG（容器元数据）"
                    standard == 6 -> "SDR · BT.2020 广色域"
                    transfer != null || standard != null -> "SDR"
                    else -> null
                }
            } else null
            // v0.14.4: every real probe feeds the duration cache
            // that backs the 时长 library sort.
            if (durationMs > 0) DurationCache.put(context, item.uri, durationMs)
            if (durationMs <= 0 && w <= 0) {
                DurationCache.noteProbeFailed(item.uri)
                return null
            }
            return TechInfo(durationMs, w, h, bitrate, frameRate, colorLabel)
        } catch (e: Exception) {
            DurationCache.noteProbeFailed(item.uri)
            return null
        } finally {
            try { mds?.close() } catch (_: Exception) {}
            try { retriever.release() } catch (_: Exception) {}
        }
    }

    private fun scaleDown(bmp: Bitmap, maxWidth: Int): Bitmap {
        if (bmp.width <= maxWidth) return bmp
        val h = (bmp.height * maxWidth.toFloat() / bmp.width).toInt().coerceAtLeast(1)
        return Bitmap.createScaledBitmap(bmp, maxWidth, h, true)
    }

    // ---------- http helpers ----------

    private fun httpGet(
        url: String, auth: String?,
        client: OkHttpClient = http,
        headers: Map<String, String> = emptyMap()
    ): String? {
        val req = Request.Builder().url(url)
            .apply {
                if (auth != null) header("Authorization", auth)
                for ((k, v) in headers) header(k, v)
            }
            .build()
        return try {
            client.newCall(req).execute().use { resp ->
                if (!resp.isSuccessful) null else IoCaps.bodyText(resp.body)
            }
        } catch (e: Exception) {
            null
        }
    }

    /** JSON POST for GraphQL (AniList). Same failure discipline as
     * httpGet: non-2xx / timeout / exception all map to null. */
    private fun httpPostJson(url: String, json: String): String? {
        val req = Request.Builder().url(url)
            .post(json.toRequestBody("application/json; charset=utf-8".toMediaType()))
            .header("User-Agent", BROWSER_UA)
            .header("Accept", "application/json")
            .build()
        return try {
            onlineHttp.newCall(req).execute().use { resp ->
                if (!resp.isSuccessful) null else IoCaps.bodyText(resp.body)
            }
        } catch (e: Exception) {
            null
        }
    }

    private fun download(
        url: String, auth: String?, out: File,
        client: OkHttpClient = http,
        headers: Map<String, String> = emptyMap()
    ): Boolean {
        val req = Request.Builder().url(url)
            .apply {
                if (auth != null) header("Authorization", auth)
                for ((k, v) in headers) header(k, v)
            }
            .build()
        return try {
            client.newCall(req).execute().use { resp ->
                val body = resp.body
                if (!resp.isSuccessful || body == null) return false
                // Bug-hunt C6: stream with an 8MB ceiling (same as
                // the SMB poster path) and verify image magic, so
                // a huge file or a 200 HTML error page is never
                // cached as a poster.
                if (body.contentLength() > IoCaps.POSTER_MAX) return false
                FileOutputStream(out).use { o ->
                    IoCaps.copyCapped(body.byteStream(), o, IoCaps.POSTER_MAX)
                }
                val ok = out.length() > 0 && IoCaps.fileHasImageMagic(out)
                if (!ok) try { out.delete() } catch (_: Exception) {}
                ok
            }
        } catch (e: Exception) {
            try { out.delete() } catch (_: Exception) {}
            false
        }
    }
}

/**
 * v0.14.4: persistent per-item duration cache (filesDir/durations.json,
 * uri → durationMs), backing the 时长 library sort. Values only ever
 * come from real MediaMetadataRetriever probes (CoverArt.techInfo,
 * which writes here on every hit, plus the library's background
 * filler); an item never probed is simply absent and sinks to the
 * bottom of that sort — no duration is ever invented. Write-through
 * and synchronized; the file holds one entry per library item.
 */
object DurationCache {
    private const val FILE_NAME = "durations.json"

    @Volatile
    private var map: MutableMap<String, Long>? = null

    // E3/F9: puts are debounced into one atomic write instead of
    // rewriting the whole file per probed item (O(n^2) IO on a
    // large library, and a wide corruption window).
    private val flusher = java.util.concurrent.Executors.newSingleThreadScheduledExecutor { r ->
        Thread(r, "duration-cache").apply { isDaemon = true }
    }
    @Volatile private var flushPending: java.util.concurrent.ScheduledFuture<*>? = null
    private val probeFailedAt = java.util.concurrent.ConcurrentHashMap<String, Long>()
    private const val PROBE_FAIL_TTL_MS = 10L * 60 * 1000

    fun shouldProbe(uri: String): Boolean {
        val at = probeFailedAt[uri] ?: return true
        if (System.currentTimeMillis() - at < PROBE_FAIL_TTL_MS) return false
        probeFailedAt.remove(uri)
        return true
    }

    fun noteProbeFailed(uri: String) {
        if (probeFailedAt.size > 4096) probeFailedAt.clear()
        probeFailedAt[uri] = System.currentTimeMillis()
    }

    @Synchronized
    private fun ensureLoaded(context: Context): MutableMap<String, Long> {
        map?.let { return it }
        val loaded = mutableMapOf<String, Long>()
        try {
            val f = File(context.filesDir, FILE_NAME)
            if (f.isFile) {
                val obj = JSONObject(IoCaps.readSidecarText(f) ?: "{}")
                val keys = obj.keys()
                while (keys.hasNext()) {
                    val k = keys.next()
                    val v = obj.optLong(k, 0L)
                    if (v > 0) loaded[k] = v
                }
            }
        } catch (_: Exception) {
        }
        map = loaded
        return loaded
    }

    /** A snapshot copy, safe to hold as Compose state. */
    fun load(context: Context): Map<String, Long> = HashMap(ensureLoaded(context))

    fun get(context: Context, uri: String): Long? = ensureLoaded(context)[uri]

    @Synchronized
    fun put(context: Context, uri: String, durationMs: Long) {
        if (durationMs <= 0) return
        val m = ensureLoaded(context)
        if (m[uri] == durationMs) return
        m[uri] = durationMs
        probeFailedAt.remove(uri)
        val appCtx = context.applicationContext
        flushPending?.cancel(false)
        flushPending = try {
            flusher.schedule({
                try {
                    val snapshot = synchronized(this@DurationCache) {
                        HashMap(ensureLoaded(appCtx))
                    }
                    val obj = JSONObject()
                    for ((k, v) in snapshot) obj.put(k, v)
                    IoCaps.writeTextAtomic(File(appCtx.filesDir, FILE_NAME), obj.toString())
                } catch (_: Exception) {
                    // A failed cache write must never disturb the probe.
                }
            }, 2, java.util.concurrent.TimeUnit.SECONDS)
        } catch (_: Exception) { null }
    }
}

/** Random-access bridge so MediaMetadataRetriever can read an SMB file (frame grabs). */
private class SmbMediaDataSource(source: MediaSource, itemUri: String) : MediaDataSource() {

    private val session: SmbSession
    private val fileHandle: com.hierynomus.smbj.share.File
    private val reader: SmbBufferedReader

    init {
        val parsed = parseSmbItemUri(itemUri) ?: throw IOException("SMB 地址解析失败")
        session = SmbNet.openShare(source, parsed.second)
        val winPath = parsed.third.replace('/', '\\')
        try {
            val size = session.share.getFileInformation(winPath).standardInformation.endOfFile
            fileHandle = session.share.openFile(
                winPath,
                EnumSet.of(AccessMask.GENERIC_READ),
                null,
                EnumSet.of(SMB2ShareAccess.FILE_SHARE_READ),
                SMB2CreateDisposition.FILE_OPEN,
                EnumSet.noneOf(SMB2CreateOptions::class.java)
            )
            reader = SmbBufferedReader(fileHandle, size)
        } catch (e: Exception) {
            try { session.close() } catch (_: Exception) {}
            throw if (e is IOException) e else IOException(e)
        }
    }

    override fun readAt(position: Long, buffer: ByteArray, offset: Int, size: Int): Int =
        reader.readAt(position, buffer, offset, size)

    override fun getSize(): Long = reader.size

    override fun close() {
        try { fileHandle.close() } catch (_: Exception) {}
        try { session.close() } catch (_: Exception) {}
    }
}

/** Random-access bridge for WebDAV files: plain HTTP Range reads. */
private class DavMediaDataSource(
    private val source: MediaSource,
    private val url: String
) : MediaDataSource() {

    private val client: OkHttpClient = OkHttpClient.Builder()
        .connectTimeout(15, TimeUnit.SECONDS)
        .readTimeout(30, TimeUnit.SECONDS)
        .build()

    @Volatile private var size: Long = -1L

    override fun readAt(position: Long, buffer: ByteArray, offset: Int, size: Int): Int {
        val req = Request.Builder().url(url)
            .header("Range", "bytes=$position-${position + size - 1}")
            .apply { source.basicAuth()?.let { header("Authorization", it) } }
            .build()
        client.newCall(req).execute().use { resp ->
            val body = resp.body ?: return -1
            val stream = body.byteStream()
            if (resp.code == 200) {
                // Server ignored the Range header: skip forward to position.
                var toSkip = position
                while (toSkip > 0) {
                    val skipped = stream.skip(toSkip)
                    if (skipped > 0) {
                        toSkip -= skipped
                    } else {
                        if (stream.read() == -1) return -1
                        toSkip--
                    }
                }
            } else if (!resp.isSuccessful) {
                return -1
            }
            var done = 0
            while (done < size) {
                val n = stream.read(buffer, offset + done, size - done)
                if (n == -1) break
                done += n
            }
            return if (done == 0) -1 else done
        }
    }

    override fun getSize(): Long {
        if (size < 0) {
            size = try {
                val req = Request.Builder().url(url).head()
                    .apply { source.basicAuth()?.let { header("Authorization", it) } }
                    .build()
                client.newCall(req).execute().use { resp ->
                    resp.header("Content-Length")?.toLongOrNull() ?: -1L
                }
            } catch (e: Exception) {
                -1L
            }
        }
        return size
    }

    override fun close() {}
}

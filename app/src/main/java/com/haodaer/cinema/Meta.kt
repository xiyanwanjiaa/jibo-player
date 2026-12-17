package com.haodaer.cinema
import com.haodaer.cinema.core.Prefs
import com.haodaer.cinema.core.VideoItem
import com.haodaer.cinema.core.Kind
import com.haodaer.cinema.core.DiagLog

import android.content.Context
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import okhttp3.OkHttpClient
import okhttp3.Request
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.util.concurrent.TimeUnit

/**
 * Rich title metadata for the v0.11 detail page (Kodi's scraper idea,
 * Douban-flavoured): rating, intro, cast & crew, genres — for the exact
 * library item the user is looking at.
 *
 * Primary source: Douban; v0.14.16 adds a TMDB fallback (loadTmdb)
 * for when Douban has no subject — in the field its suggest channel
 * is dead on the user's network, so TMDB carries the page there.
 * The Douban flow mirrors the poster chain:
 *  1. Resolve the Douban subject id with the very same scored suggest
 *     search the poster wall uses (CoverArt.doubanMatch, score >= 60 —
 *     a wrong match is worse than no metadata). The id is remembered in
 *     ItemState so later visits skip the search.
 *  2. Fetch the structured record from Douban's mobile rexxar API
 *     (m.douban.com/rexxar/api/v2/movie|tv/<id>). The desktop subject
 *     page is bot-walled (302 → sec.douban.com) even from clean
 *     networks; the rexxar JSON is the same data the Douban app shows.
 *  3. Cache the parsed record at filesDir/meta/<doubanId>.json — one
 *     fetch serves the title forever, across every file that maps to it.
 *
 * Every step fails soft: no match / no network / unparsable payload just
 * yields a stub (title + year from the file name) or null, and the
 * detail page falls back to poster + technical info. Nothing here ever
 * blocks or crashes the UI.
 */
data class TitleMeta(
    val doubanId: String,
    val title: String,
    val originalTitle: String?,
    val year: String?,
    val rating: Double?,
    val ratingCount: Int?,
    val summary: String?,
    val directors: List<String>,
    val casts: List<String>,
    val genres: List<String>,
    val countries: List<String>,
    val durationText: String?,
    /** "douban" or "tmdb" — the UI labels the rating with its real
     *  source (v0.14.16: TMDB fallback records carry source="tmdb"
     *  and are cached under a "tmdb-<id>" key). */
    val source: String = "douban"
)

object Meta {
    private const val MOBILE_UA =
        "Mozilla/5.0 (iPhone; CPU iPhone OS 16_0 like Mac OS X) AppleWebKit/605.1.15 " +
            "(KHTML, like Gecko) Version/16.0 Mobile/15E148 Safari/604.1"

    private val http: OkHttpClient = OkHttpClient.Builder()
        .connectTimeout(10, TimeUnit.SECONDS)
        .readTimeout(10, TimeUnit.SECONDS)
        .build()

    private fun dir(context: Context): File = File(context.filesDir, "meta").apply { mkdirs() }

    /** S10: cache ids are file names. A doubanId/tmdb key can
     * arrive from restored state (ItemState, tmdbmap.json), so an
     * id containing "../" must never reach File(dir, "$id.json")
     * — bust() would delete, writeCache() would overwrite,
     * sidecars outside meta/. Only the shapes this app mints are
     * valid: bare Douban digits, or tmdb-(movie|tv)-<digits>. */
    private val VALID_ID = Regex("\\d{1,12}|tmdb-(movie|tv)-\\d{1,12}")

    fun isValidMetaId(id: String?): Boolean =
        id != null && id.matches(VALID_ID)

    private fun cacheFile(context: Context, doubanId: String): File? {
        if (!isValidMetaId(doubanId)) return null
        val d = dir(context)
        val f = File(d, "$doubanId.json")
        // Belt and braces: canonical parent must be the meta dir.
        return try {
            if (f.canonicalFile.parentFile == d.canonicalFile) f else null
        } catch (_: Exception) { null }
    }

    // ---------- read-only cache access (sorting, badges; never network) ----------

    fun cached(context: Context, item: VideoItem): TitleMeta? {
        // v0.12.1: this runs inside sort comparators during composition —
        // any surprise (state file, cache dir) must degrade to "no rating",
        // never take the library screen down.
        return try {
            val key = ItemState.key(item)
            ItemState.doubanId(context, key)?.let { id ->
                readCache(context, id)?.let { return it }
            }
            tmdbIdFor(context, key)?.let { tid -> readCache(context, tid) }
        } catch (_: Exception) {
            null
        }
    }

    // ---------- TMDB id sidecar (item key -> TMDB subject id) ----------

    // v0.14.19: the map stores the full cache key ("tmdb-tv-123") —
    // TMDB movie and TV id namespaces overlap, so the bare number
    // could alias two different works to one cache file.
    private var tmdbMap: MutableMap<String, String>? = null

    @Synchronized
    private fun tmdbIdFor(context: Context, itemKey: String): String? =
        loadTmdbMap(context)[itemKey]

    @Synchronized
    private fun forgetTmdbId(context: Context, itemKey: String) {
        val m = loadTmdbMap(context)
        if (m.remove(itemKey) != null) {
            try {
                val o = JSONObject()
                for ((k, v) in m) o.put(k, v)
                File(dir(context), "tmdbmap.json").writeText(o.toString())
            } catch (_: Exception) { }
        }
    }

    @Synchronized
    private fun rememberTmdbId(context: Context, itemKey: String, tmdbId: String) {
        if (!isValidMetaId(tmdbId)) return
        val m = loadTmdbMap(context)
        m[itemKey] = tmdbId
        try {
            val o = JSONObject()
            for ((k, v) in m) o.put(k, v)
            File(dir(context), "tmdbmap.json").writeText(o.toString())
        } catch (_: Exception) {
            // Losing the map only costs a re-search next visit.
        }
    }

    private fun loadTmdbMap(context: Context): MutableMap<String, String> {
        tmdbMap?.let { return it }
        val m = mutableMapOf<String, String>()
        try {
            val f = File(dir(context), "tmdbmap.json")
            if (f.isFile) {
                val o = JSONObject(f.readText())
                val keys = o.keys()
                while (keys.hasNext()) {
                    val k = keys.next()
                    // Pre-0.14.19 maps stored bare numbers; those
                    // entries are dropped (a re-search re-heals).
                    val v = o.optString(k, "")
                    // S10: only well-formed tmdb keys survive —
                    // a restored tmdbmap must not smuggle a
                    // path-traversal cache name.
                    if (isValidMetaId(v) && v.startsWith("tmdb-")) m[k] = v
                }
            }
        } catch (_: Exception) { }
        tmdbMap = m
        return m
    }

    /** v0.14.19: forget everything cached about this item's
     *  metadata so the next load() re-runs the full match — the
     *  manual backstop when the automatic match missed or picked
     *  the wrong work. Clears both the TMDB map/cache and the
     *  remembered subject id slot. */
    fun bust(context: Context, item: VideoItem) {
        try {
            forgetMetaMiss(context, item)
            val key = ItemState.key(item)
            tmdbIdFor(context, key)?.let { tid ->
                forgetTmdbId(context, key)
                try { cacheFile(context, tid)?.delete() } catch (_: Exception) { }
            }
            ItemState.doubanId(context, key)?.let { did ->
                try { cacheFile(context, did)?.delete() } catch (_: Exception) { }
                ItemState.clearDoubanId(context, key)
            }
        } catch (_: Exception) { }
    }

    // ---------- v0.15.96: Meta-chain negative memo ----------
    // .86 aligned the POSITIVE side (show Douban ids shared with
    // the poster chain); the negative side was missing — a title
    // neither Douban suggest nor TMDB search can match re-ran
    // both ladders on every detail visit, once per episode. This
    // memo is Meta-local ON PURPOSE: show_miss.json stays the
    // poster chain's property, because a Meta miss (Douban+TMDB
    // only) does not prove the poster chain (Bangumi / TVmaze /
    // local files) missed. Keyed by show where the poster chain
    // would key it, else per item; TTL matches show_miss (6h).
    // A miss recorded while no TMDB key was configured still
    // counts (Douban was the whole chain then); entering a key
    // later self-heals within the TTL, and bust() clears it now.

    private const val META_MISS_TTL_MS = 6L * 60 * 60 * 1000
    private val metaMissLock = Object()

    private fun metaMissFile(context: Context): File = File(dir(context), "meta_miss.json")

    private fun metaMissKey(context: Context, item: VideoItem): String =
        CoverArt.showKeyOf(item) ?: ("item|" + ItemState.key(item))

    private fun metaMissed(context: Context, key: String): Boolean = try {
        val obj = JSONObject(metaMissFile(context).readText())
        val ts = obj.optLong(key, 0L)
        ts > 0 && System.currentTimeMillis() - ts < META_MISS_TTL_MS
    } catch (_: Exception) {
        false
    }

    private fun noteMetaMiss(context: Context, key: String) {
        synchronized(metaMissLock) {
            try {
                val f = metaMissFile(context)
                val obj = try { JSONObject(f.readText()) } catch (_: Exception) { JSONObject() }
                val now = System.currentTimeMillis()
                obj.put(key, now)
                val dead = mutableListOf<String>()
                val keys = obj.keys()
                while (keys.hasNext()) {
                    val k = keys.next()
                    if (now - obj.optLong(k, 0L) > META_MISS_TTL_MS) dead.add(k)
                }
                dead.forEach { obj.remove(it) }
                f.writeText(obj.toString())
            } catch (_: Exception) { }
        }
    }

    private fun forgetMetaMiss(context: Context, item: VideoItem) {
        synchronized(metaMissLock) {
            try {
                val f = metaMissFile(context)
                if (!f.isFile) return
                val obj = JSONObject(f.readText())
                obj.remove(metaMissKey(context, item))
                obj.remove("item|" + ItemState.key(item))
                f.writeText(obj.toString())
            } catch (_: Exception) { }
        }
    }

    fun cachedRating(context: Context, item: VideoItem): Double? = cached(context, item)?.rating

    private fun readCache(context: Context, doubanId: String): TitleMeta? {
        val f = cacheFile(context, doubanId) ?: return null
        if (!f.isFile) return null
        return try {
            parseStored(JSONObject(f.readText()), doubanId)
        } catch (_: Exception) {
            null
        }
    }

    // ---------- full load (id resolution + fetch + cache) ----------

    /**
     * Metadata for [item]; for episodes the lookup title is the show name
     * (CoverArt's matcher already treats episodes that way). Blocking work
     * runs on IO; returns null when no confident Douban match exists.
     */
    suspend fun load(context: Context, item: VideoItem): TitleMeta? = withContext(Dispatchers.IO) {
        if (CoverArt.isUnmatchable(item)) return@withContext null
        // S10: a stored id that is not a plain subject id (forged
        // via restored state) is treated as no id at all — it must
        // not reach the rexxar URL path or the cache file name.
        var id = ItemState.doubanId(context, ItemState.key(item))
            ?.takeIf { isValidMetaId(it) && !it.startsWith("tmdb-") }
        if (id == null) {
            // v0.15.86: show-level reuse — a sibling episode may
            // already have pinned this show's Douban id (poster
            // chain or an earlier detail visit), and a recorded
            // full-chain show miss proves no id exists, so the
            // per-episode suggest ladder only runs when neither
            // memo answers.
            id = CoverArt.showDoubanId(context, item)
                ?.takeIf { isValidMetaId(it) && !it.startsWith("tmdb-") }
            if (id != null) {
                ItemState.setDoubanId(context, ItemState.key(item), id!!)
            }
        }
        // v0.15.96: negative-memo gate — a title both Meta
        // ladders already missed within the TTL skips the
        // network entirely (positive memos above still win).
        val missKey = metaMissKey(context, item)
        val negHit = metaMissed(context, missKey)
        if (id == null && !negHit && !CoverArt.showMissed(context, item)) {
            val hit = try { CoverArt.doubanMatch(item) } catch (_: Exception) { null }
            if (hit != null && isValidMetaId(hit.id) && !hit.id.startsWith("tmdb-")) {
                id = hit.id
                ItemState.setDoubanId(context, ItemState.key(item), hit.id)
                CoverArt.noteShowDoubanId(context, item, hit.id)
            }
        }
        if (id == null) {
            // v0.14.16: no Douban subject — in the field, Douban's
            // suggest channel is dead on the user's network, so this
            // is the common path there. TMDB carries the detail page
            // when the user configured a key: cached record first,
            // then a scored search + details fetch.
            tmdbIdFor(context, ItemState.key(item))?.let { tid ->
                readCache(context, tid)?.let { return@withContext it }
            }
            if (negHit) {
                DiagLog.log("资料", "「${item.title.take(30)}」资料负缓存命中，跳过搜索")
                return@withContext null
            }
            val outcome = loadTmdb(context, item)
            if (outcome.meta == null && outcome.searched) noteMetaMiss(context, missKey)
            return@withContext outcome.meta
        }
        val did = id!!
        readCache(context, did)?.let { return@withContext it }
        val fetched = fetchRexxar(did, item.kind == Kind.EPISODE)
        if (fetched != null) {
            writeCache(context, fetched)
            fetched
        } else {
            // We know the subject id but the record fetch failed (offline,
            // wall, parse): hand back a stub so the page can still show
            // title/year, and DON'T cache it — the next visit retries.
            TitleMeta(
                doubanId = did,
                title = if (item.kind == Kind.EPISODE) (item.showName ?: item.title) else item.title,
                originalTitle = null,
                year = yearOf(item.title),
                rating = null, ratingCount = null, summary = null,
                directors = emptyList(), casts = emptyList(),
                genres = emptyList(), countries = emptyList(), durationText = null
            )
        }
    }

    // ---------- rexxar fetch & parse ----------

    private fun fetchRexxar(doubanId: String, isTv: Boolean): TitleMeta? {
        if (!isValidMetaId(doubanId) || doubanId.startsWith("tmdb-")) return null
        // The suggest "type" field is unreliable (a TV series can come
        // back labelled "movie"), so try the kind's own path first and
        // fall back to the other one on any miss.
        val paths = if (isTv) listOf("tv", "movie") else listOf("movie", "tv")
        for (p in paths) {
            val body = httpGet("https://m.douban.com/rexxar/api/v2/$p/$doubanId") ?: continue
            val o = try { JSONObject(body) } catch (_: Exception) { continue }
            if (o.optString("title").isBlank()) continue
            return parseRexxar(o, doubanId)
        }
        return null
    }

    private fun parseRexxar(o: JSONObject, doubanId: String): TitleMeta {
        val ratingObj = o.optJSONObject("rating")
        val rv = ratingObj?.optDouble("value", 0.0) ?: 0.0
        val rc = ratingObj?.optInt("count", 0) ?: 0
        fun names(arr: JSONArray?, limit: Int): List<String> {
            if (arr == null) return emptyList()
            val out = mutableListOf<String>()
            for (i in 0 until minOf(arr.length(), limit)) {
                arr.optJSONObject(i)?.optString("name")?.takeIf { it.isNotBlank() }?.let { out += it }
            }
            return out
        }
        fun strings(arr: JSONArray?): List<String> {
            if (arr == null) return emptyList()
            val out = mutableListOf<String>()
            for (i in 0 until arr.length()) arr.optString(i).takeIf { it.isNotBlank() }?.let { out += it }
            return out
        }
        return TitleMeta(
            doubanId = doubanId,
            title = o.optString("title"),
            originalTitle = o.optString("original_title").ifBlank { null },
            year = o.optString("year").ifBlank { null },
            rating = if (rv > 0) rv else null,
            ratingCount = if (rc > 0) rc else null,
            summary = o.optString("intro").trim().ifBlank { null },
            directors = names(o.optJSONArray("directors"), 4),
            casts = names(o.optJSONArray("actors"), 10),
            genres = strings(o.optJSONArray("genres")),
            countries = strings(o.optJSONArray("countries")),
            durationText = o.optJSONArray("durations")?.optString(0)?.ifBlank { null }
        )
    }

    private fun httpGet(url: String): String? {
        val req = Request.Builder().url(url)
            .header("User-Agent", MOBILE_UA)
            .header("Referer", "https://m.douban.com/")
            .build()
        return try {
            http.newCall(req).execute().use { resp ->
                if (!resp.isSuccessful) null else resp.body?.string()
            }
        } catch (_: Exception) {
            null
        }
    }

    // ---------- TMDB fallback (v0.14.16) ----------

    private fun normTitle(s: String): String =
        s.lowercase().replace(Regex("[^a-z0-9\\u4e00-\\u9fa5]"), "")

    private fun httpGetPlain(url: String): String? {
        val req = Request.Builder().url(url).build()
        return try {
            http.newCall(req).execute().use { resp ->
                if (resp.isSuccessful) resp.body?.string() else null
            }
        } catch (_: Exception) {
            null
        }
    }

    /**
     * TMDB metadata for [item]: scored search (same title/year logic
     * shape as the Douban matcher — a wrong match is worse than none,
     * threshold 60), then the details record with credits. Cached
     * under "tmdb-<id>" and mapped from the item key so repeat visits
     * and the rating sort hit the cache only.
     */
    /** v0.15.99: loadTmdb outcome — [searched] separates "the
     * search really ran and found nothing credible" from transient
     * failures (no key configured, network down, the detail fetch
     * died after a match). Only the former may enter the 6h
     * negative memo (audit posters M4: a single offline visit used
     * to poison a title's detail page for six hours). */
    private data class TmdbOutcome(val meta: TitleMeta?, val searched: Boolean)

    private fun loadTmdb(context: Context, item: VideoItem): TmdbOutcome {
        val apiKey = Prefs.tmdbApiKey(context)
        if (apiKey.isBlank()) return TmdbOutcome(null, searched = false)
        val isEpisode = item.kind == Kind.EPISODE
        val rawTitle = if (isEpisode) (item.showName ?: item.title) else item.title
        val yearRe = Regex("(?:19|20)\\d{2}")
        val year = yearRe.find(rawTitle)?.value
        // Query ladder (v0.14.18): cleaned phrases only — the raw
        // title ("… Eng Fre … Atmos-SGF") returns zero TMDB results,
        // proven by the 0.14.16 field log. Mirrors the Douban ladder.
        val beforeYear = yearRe.find(rawTitle)
            ?.let { rawTitle.substring(0, it.range.first) } ?: rawTitle
        val noYear = rawTitle.replace(yearRe, " ")
        val queries = listOf(
            CoverArt.matchClean(beforeYear),
            CoverArt.matchClean(noYear),
            CoverArt.latinPhrase(CoverArt.matchClean(noYear)) ?: ""
        ).map { it.trim() }.filter { it.length >= 2 }.distinct()
        if (queries.isEmpty()) return TmdbOutcome(null, searched = false)
        var httpAnswered = false
        var results: JSONArray? = null
        var query = ""
        for (q in queries) {
            // v0.14.19 (nPlayer recipe): search/multi — movies and
            // TV in one relevance order, adults included. Multi has
            // no year parameter; the item's year still scores below.
            val searchUrl = "https://api.themoviedb.org/3/search/multi?api_key=$apiKey" +
                "&language=zh-CN&include_adult=true" +
                "&query=" + java.net.URLEncoder.encode(q, "UTF-8")
            val b = httpGetPlain(searchUrl)
            if (b == null) continue
            httpAnswered = true
            val arr = try { JSONObject(b).optJSONArray("results") } catch (e: Exception) { null }
            DiagLog.log("资料", "TMDB 查询「${q.take(40)}」结果 ${arr?.length() ?: -1} 条")
            if (arr != null && arr.length() > 0) {
                results = arr
                query = q
                break
            }
        }
        if (results == null) {
            DiagLog.log("资料", "「${item.title.take(30)}」TMDB 全部查询零结果")
            return TmdbOutcome(null, searched = httpAnswered)
        }
        val qNorm = normTitle(query)
        if (qNorm.isEmpty()) return TmdbOutcome(null, searched = false)
        var bestId = -1
        var bestScore = -1
        var bestType = if (isEpisode) "tv" else "movie"
        for (i in 0 until results.length()) {
            val r = results.optJSONObject(i) ?: continue
            val mt = r.optString("media_type")
            if (mt != "movie" && mt != "tv") continue
            val t1 = r.optString("title").ifBlank { r.optString("name") }
            val t2 = r.optString("original_title").ifBlank { r.optString("original_name") }
            val dateStr = r.optString("release_date").ifBlank { r.optString("first_air_date") }
            val candYear = dateStr.take(4).toIntOrNull()
            var s = 0
            val n1 = normTitle(t1)
            val n2 = normTitle(t2)
            if ((n1.isNotEmpty() && n1 == qNorm) || (n2.isNotEmpty() && n2 == qNorm)) s += 100
            else if ((n1.isNotEmpty() && (n1.contains(qNorm) || qNorm.contains(n1))) ||
                (n2.isNotEmpty() && (n2.contains(qNorm) || qNorm.contains(n2)))
            ) s += 40
            if (year != null && candYear != null) {
                val yi = year.toInt()
                when {
                    candYear == yi -> s += 50
                    kotlin.math.abs(candYear - yi) == 1 -> s += 20
                    kotlin.math.abs(candYear - yi) >= 3 -> s -= 30
                }
            }
            if (s > bestScore) {
                bestScore = s
                bestId = r.optInt("id", -1)
                bestType = mt
            }
        }
        if (bestId <= 0 || bestScore < 60) {
            DiagLog.log("资料", "「${item.title.take(30)}」TMDB 无可信匹配 best=$bestScore")
            return TmdbOutcome(null, searched = true)
        }
        val bestIsTv = bestType == "tv"
        val detailUrl = "https://api.themoviedb.org/3/$bestType/$bestId?api_key=$apiKey" +
            "&language=zh-CN&append_to_response=credits"
        val dBody = httpGetPlain(detailUrl) ?: return TmdbOutcome(null, searched = false)
        val d = try { JSONObject(dBody) } catch (e: Exception) { return TmdbOutcome(null, searched = false) }
        val title = if (bestIsTv) d.optString("name") else d.optString("title")
        if (title.isBlank()) return TmdbOutcome(null, searched = false)
        val original = if (bestIsTv) d.optString("original_name") else d.optString("original_title")
        val dateStr = if (bestIsTv) d.optString("first_air_date") else d.optString("release_date")
        val rv = d.optDouble("vote_average", 0.0)
        val rc = d.optInt("vote_count", 0)
        fun namesOf(arr: JSONArray?, limit: Int): List<String> {
            if (arr == null) return emptyList()
            val out = mutableListOf<String>()
            for (i in 0 until minOf(arr.length(), limit)) {
                arr.optJSONObject(i)?.optString("name")?.takeIf { it.isNotBlank() }?.let { out += it }
            }
            return out
        }
        val credits = d.optJSONObject("credits")
        val directors = mutableListOf<String>()
        credits?.optJSONArray("crew")?.let { crew ->
            for (i in 0 until crew.length()) {
                val p = crew.optJSONObject(i) ?: continue
                if (p.optString("job") == "Director") {
                    p.optString("name").takeIf { it.isNotBlank() }?.let { directors += it }
                }
                if (directors.size >= 4) break
            }
        }
        val runtimeMin = if (bestIsTv) {
            d.optJSONArray("episode_run_time")?.optInt(0, 0) ?: 0
        } else {
            d.optInt("runtime", 0)
        }
        val meta = TitleMeta(
            doubanId = "tmdb-$bestType-$bestId",
            title = title,
            originalTitle = original.ifBlank { null },
            year = dateStr.take(4).ifBlank { null },
            rating = if (rv > 0) rv else null,
            ratingCount = if (rc > 0) rc else null,
            summary = d.optString("overview").trim().ifBlank { null },
            directors = directors,
            casts = namesOf(credits?.optJSONArray("cast"), 10),
            genres = namesOf(d.optJSONArray("genres"), 20),
            countries = namesOf(d.optJSONArray("production_countries"), 20),
            durationText = if (runtimeMin > 0) "$runtimeMin 分钟" else null,
            source = "tmdb"
        )
        writeCache(context, meta)
        rememberTmdbId(context, ItemState.key(item), meta.doubanId)
        DiagLog.log("资料", "「${item.title.take(30)}」命中 TMDB $bestId score=$bestScore")
        return TmdbOutcome(meta, searched = true)
    }

    // ---------- cache (de)serialisation ----------

    private fun writeCache(context: Context, meta: TitleMeta) {
        try {
            val o = JSONObject()
            o.put("title", meta.title)
            meta.originalTitle?.let { o.put("originalTitle", it) }
            meta.year?.let { o.put("year", it) }
            meta.rating?.let { o.put("rating", it) }
            meta.ratingCount?.let { o.put("ratingCount", it) }
            meta.summary?.let { o.put("summary", it) }
            o.put("directors", JSONArray(meta.directors))
            o.put("casts", JSONArray(meta.casts))
            o.put("genres", JSONArray(meta.genres))
            o.put("countries", JSONArray(meta.countries))
            meta.durationText?.let { o.put("durationText", it) }
            o.put("source", meta.source)
            cacheFile(context, meta.doubanId)?.writeText(o.toString())
        } catch (_: Exception) {
            // Cache write failure only costs a refetch next time.
        }
    }

    private fun parseStored(o: JSONObject, doubanId: String): TitleMeta? {
        val title = o.optString("title")
        if (title.isBlank()) return null
        fun strings(name: String): List<String> {
            val arr = o.optJSONArray(name) ?: return emptyList()
            val out = mutableListOf<String>()
            for (i in 0 until arr.length()) arr.optString(i).takeIf { it.isNotBlank() }?.let { out += it }
            return out
        }
        return TitleMeta(
            doubanId = doubanId,
            title = title,
            originalTitle = o.optString("originalTitle").ifBlank { null },
            year = o.optString("year").ifBlank { null },
            rating = if (o.has("rating") && !o.isNull("rating")) o.optDouble("rating") else null,
            ratingCount = if (o.has("ratingCount") && !o.isNull("ratingCount")) o.optInt("ratingCount") else null,
            summary = o.optString("summary").ifBlank { null },
            directors = strings("directors"),
            casts = strings("casts"),
            genres = strings("genres"),
            countries = strings("countries"),
            durationText = o.optString("durationText").ifBlank { null },
            source = o.optString("source").ifBlank { "douban" }
        )
    }
}

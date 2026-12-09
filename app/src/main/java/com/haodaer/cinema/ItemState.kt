package com.haodaer.cinema
import com.haodaer.cinema.core.VideoItem

import android.content.Context
import org.json.JSONArray
import org.json.JSONObject
import java.io.File

/**
 * Per-item library state (v0.11, Kodi-style library management): favorites,
 * manual watched/unwatched overrides, per-item playback preferences
 * (audio track / subtitle / speed — MX-style per-file memory), bookmarks,
 * and the resolved Douban subject id per item.
 *
 * Stored in a standalone JSON file (filesDir/item_state.json) — the same
 * pattern as PowerRecords — so the Room watch-progress database and its
 * schema stay completely untouched (no migration risk to viewing history).
 *
 * Item key = "sourceId|uri" (stable across rescans of the same source).
 * Show-level keys = "show|sourceId|showName" (favorites for a whole show).
 * Everything is cached in memory after the first load; the file is small
 * (a few KB even for big libraries), so mutations rewrite it wholesale.
 */
data class ItemPref(
    val audioId: String? = null,
    val audioLang: String? = null,
    val subId: String? = null,
    val subLang: String? = null,
    val subOff: Boolean = false,
    val speed: Float? = null
)

data class Bookmark(val posMs: Long, val createdMs: Long)

/** One local user rating (v0.12): 1–5 stars for ONE item uri (per-episode
 * for series — each episode is its own uri and rates independently).
 * updatedMs breaks "best episode" ties toward the most recently rated. */
data class RatingEntry(val stars: Int, val updatedMs: Long)

object ItemState {
    private const val FILE_NAME = "item_state.json"

    @Volatile private var loaded = false
    private val favorites = mutableSetOf<String>()
    private val watchedOverride = mutableMapOf<String, Boolean>()
    private val itemPrefs = mutableMapOf<String, ItemPref>()
    private val bookmarks = mutableMapOf<String, MutableList<Bookmark>>()
    private val doubanIds = mutableMapOf<String, String>()
    private val ratings = mutableMapOf<String, RatingEntry>()

    fun key(item: VideoItem): String = item.sourceId + "|" + item.uri
    fun key(sourceId: String, uri: String): String = "$sourceId|$uri"
    fun showKey(sourceId: String, showName: String): String = "show|$sourceId|$showName"

    private fun file(context: Context): File = File(context.filesDir, FILE_NAME)

    @Synchronized
    private fun ensureLoaded(context: Context) {
        if (loaded) return
        loaded = true
        val f = file(context)
        if (!f.exists()) return
        try {
            val root = JSONObject(f.readText())
            root.optJSONArray("favorites")?.let { arr ->
                for (i in 0 until arr.length()) arr.optString(i).takeIf { it.isNotEmpty() }?.let { favorites += it }
            }
            root.optJSONObject("watched")?.let { o ->
                val keys = o.keys()
                while (keys.hasNext()) {
                    val k = keys.next()
                    watchedOverride[k] = o.optBoolean(k)
                }
            }
            root.optJSONObject("prefs")?.let { o ->
                val keys = o.keys()
                while (keys.hasNext()) {
                    val k = keys.next()
                    val p = o.optJSONObject(k) ?: continue
                    itemPrefs[k] = ItemPref(
                        audioId = p.optString("aId").ifBlank { null },
                        audioLang = p.optString("aLang").ifBlank { null },
                        subId = p.optString("sId").ifBlank { null },
                        subLang = p.optString("sLang").ifBlank { null },
                        subOff = p.optBoolean("sOff", false),
                        speed = if (p.has("speed") && !p.isNull("speed")) p.optDouble("speed").toFloat() else null
                    )
                }
            }
            root.optJSONObject("bookmarks")?.let { o ->
                val keys = o.keys()
                while (keys.hasNext()) {
                    val k = keys.next()
                    val arr = o.optJSONArray(k) ?: continue
                    val list = mutableListOf<Bookmark>()
                    for (i in 0 until arr.length()) {
                        val b = arr.optJSONObject(i) ?: continue
                        list += Bookmark(b.optLong("p"), b.optLong("c"))
                    }
                    if (list.isNotEmpty()) bookmarks[k] = list
                }
            }
            root.optJSONObject("douban")?.let { o ->
                val keys = o.keys()
                while (keys.hasNext()) {
                    val k = keys.next()
                    o.optString(k).takeIf { it.isNotEmpty() }?.let { doubanIds[k] = it }
                }
            }
            root.optJSONObject("ratings")?.let { o ->
                val keys = o.keys()
                while (keys.hasNext()) {
                    val k = keys.next()
                    val e = o.optJSONObject(k) ?: continue
                    val s = e.optInt("s", 0)
                    if (s in 1..5) ratings[k] = RatingEntry(s, e.optLong("t", 0L))
                }
            }
        } catch (_: Exception) {
            // A corrupt state file must never take the library down with it;
            // worst case the user loses marks, not videos or progress.
        }
    }

    @Synchronized
    private fun persist(context: Context) {
        try {
            val root = JSONObject()
            root.put("favorites", JSONArray(favorites.toList()))
            root.put("watched", JSONObject().apply {
                for ((k, v) in watchedOverride) put(k, v)
            })
            root.put("prefs", JSONObject().apply {
                for ((k, p) in itemPrefs) {
                    put(k, JSONObject().apply {
                        p.audioId?.let { put("aId", it) }
                        p.audioLang?.let { put("aLang", it) }
                        p.subId?.let { put("sId", it) }
                        p.subLang?.let { put("sLang", it) }
                        put("sOff", p.subOff)
                        p.speed?.let { put("speed", it.toDouble()) }
                    })
                }
            })
            root.put("bookmarks", JSONObject().apply {
                for ((k, list) in bookmarks) {
                    put(k, JSONArray().apply {
                        for (b in list) put(JSONObject().apply { put("p", b.posMs); put("c", b.createdMs) })
                    })
                }
            })
            root.put("douban", JSONObject().apply {
                for ((k, v) in doubanIds) put(k, v)
            })
            root.put("ratings", JSONObject().apply {
                for ((k, e) in ratings) {
                    put(k, JSONObject().apply { put("s", e.stars); put("t", e.updatedMs) })
                }
            })
            file(context).writeText(root.toString())
        } catch (_: Exception) {
            // State writes are best-effort; playback/library never block on them.
        }
    }

    // ---------- favorites ----------

    @Synchronized
    fun favorites(context: Context): Set<String> {
        ensureLoaded(context)
        return favorites.toSet()
    }

    @Synchronized
    fun isFavorite(context: Context, key: String): Boolean {
        ensureLoaded(context)
        return key in favorites
    }

    @Synchronized
    fun setFavorite(context: Context, key: String, fav: Boolean) {
        ensureLoaded(context)
        if (fav) favorites += key else favorites -= key
        persist(context)
    }

    // ---------- watched ----------

    @Synchronized
    fun watchedOverrides(context: Context): Map<String, Boolean> {
        ensureLoaded(context)
        return watchedOverride.toMap()
    }

    /** Manual mark; null clears the override (back to progress-based auto). */
    @Synchronized
    fun setWatchedOverride(context: Context, key: String, watched: Boolean?) {
        ensureLoaded(context)
        if (watched == null) watchedOverride.remove(key) else watchedOverride[key] = watched
        persist(context)
    }

    /**
     * Effective watched state: a manual override wins; otherwise the Kodi
     * rule — a saved position at or beyond 90% of the duration counts as
     * watched.
     */
    fun isWatched(override: Boolean?, progress: ProgressEntity?): Boolean {
        if (override != null) return override
        return progress != null && progress.durationMs > 0 &&
            progress.positionMs >= progress.durationMs * 0.9
    }

    // ---------- per-item playback prefs ----------

    @Synchronized
    fun getPref(context: Context, key: String): ItemPref? {
        ensureLoaded(context)
        return itemPrefs[key]
    }

    @Synchronized
    fun setPref(context: Context, key: String, pref: ItemPref) {
        ensureLoaded(context)
        if (itemPrefs[key] == pref) return // no churn when nothing changed
        itemPrefs[key] = pref
        persist(context)
    }

    // ---------- bookmarks ----------

    @Synchronized
    fun bookmarks(context: Context, key: String): List<Bookmark> {
        ensureLoaded(context)
        return bookmarks[key]?.sortedBy { it.posMs } ?: emptyList()
    }

    @Synchronized
    fun addBookmark(context: Context, key: String, posMs: Long) {
        ensureLoaded(context)
        val list = bookmarks.getOrPut(key) { mutableListOf() }
        // One bookmark per position (re-adding the same spot is a no-op).
        if (list.none { kotlin.math.abs(it.posMs - posMs) < 1000 }) {
            list += Bookmark(posMs, System.currentTimeMillis())
            persist(context)
        }
    }

    @Synchronized
    fun removeBookmark(context: Context, key: String, posMs: Long) {
        ensureLoaded(context)
        val list = bookmarks[key] ?: return
        list.removeAll { it.posMs == posMs }
        if (list.isEmpty()) bookmarks.remove(key)
        persist(context)
    }

    // ---------- douban id mapping (filled by Meta resolution) ----------

    @Synchronized
    fun doubanId(context: Context, key: String): String? {
        ensureLoaded(context)
        return doubanIds[key]
    }

    @Synchronized
    fun setDoubanId(context: Context, key: String, id: String) {
        ensureLoaded(context)
        if (doubanIds[key] == id) return
        doubanIds[key] = id
        persist(context)
    }

    /** v0.14.19: forget the remembered subject id (manual re-match). */
    @Synchronized
    fun clearDoubanId(context: Context, key: String) {
        ensureLoaded(context)
        if (doubanIds.remove(key) != null) persist(context)
    }

    // ---------- local user ratings (v0.12, kept strictly apart from Douban) ----------

    /** All ratings as key → stars (1–5). Keys are per-item (sourceId|uri),
     * so every episode of a show rates independently of the show itself. */
    @Synchronized
    fun ratings(context: Context): Map<String, Int> {
        ensureLoaded(context)
        return ratings.mapValues { it.value.stars }
    }

    @Synchronized
    fun ratingEntries(context: Context): Map<String, RatingEntry> {
        ensureLoaded(context)
        return ratings.toMap()
    }

    @Synchronized
    fun rating(context: Context, key: String): Int {
        ensureLoaded(context)
        return ratings[key]?.stars ?: 0
    }

    /** stars 1–5 sets the rating; 0 clears it. */
    @Synchronized
    fun setRating(context: Context, key: String, stars: Int) {
        ensureLoaded(context)
        if (stars <= 0) {
            if (ratings.remove(key) != null) persist(context)
        } else {
            ratings[key] = RatingEntry(stars.coerceIn(1, 5), System.currentTimeMillis())
            persist(context)
        }
    }
}

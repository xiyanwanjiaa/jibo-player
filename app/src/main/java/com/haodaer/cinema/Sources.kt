package com.haodaer.cinema
import com.haodaer.cinema.core.SecurePrefs

import android.content.Context
import android.net.Uri
import android.util.Base64
import org.json.JSONArray
import org.json.JSONObject
import java.util.UUID

enum class SourceType { LOCAL, SMB, WEBDAV, DEVICE }

/**
 * v0.14 (C): a source's declared content kind, chosen by the user at
 * add time (Kodi's per-source content type). AUTO keeps the name
 * heuristics; MOVIE forces every file to be a loose movie; SHOW
 * aggregates by folder into shows. Stored sources predating v0.14
 * have no kind field and migrate to AUTO.
 */
enum class SourceKind { AUTO, MOVIE, SHOW }

data class MediaSource(
    val id: String,
    val type: SourceType,
    val name: String,
    val root: String, // LOCAL: SAF tree uri string; SMB: smb://host[:port]/share[/sub/path]; WEBDAV: http(s)://host[:port][/path]
    val user: String = "",
    val pass: String = "",
    val kind: SourceKind = SourceKind.AUTO
) {
    fun basicAuth(): String? =
        if (user.isEmpty()) null
        else "Basic " + Base64.encodeToString("$user:$pass".toByteArray(Charsets.UTF_8), Base64.NO_WRAP)

    fun describe(): String = when (type) {
        SourceType.LOCAL -> "本地文件夹"
        SourceType.SMB -> root
        SourceType.WEBDAV -> root
        SourceType.DEVICE -> "本机视频（全机索引）"
    }

    /** Short kind tag for the Mine-page source rows. */
    fun kindLabel(): String = when (kind) {
        SourceKind.AUTO -> "自动"
        SourceKind.MOVIE -> "电影"
        SourceKind.SHOW -> "剧集"
    }
}

data class SmbRoot(val host: String, val port: Int, val share: String, val path: String)

fun parseSmbRoot(root: String): SmbRoot? {
    val u = Uri.parse(root)
    val host = u.host ?: return null
    val port = if (u.port > 0) u.port else 445
    val segs = u.pathSegments
    if (segs.isEmpty()) return null
    return SmbRoot(host, port, segs[0], segs.drop(1).joinToString("/"))
}

/** Item uri for an SMB file: cinema-smb://<sourceId>/<share>/<path...> */
fun smbItemUri(sourceId: String, share: String, path: String): String {
    val sb = StringBuilder("cinema-smb://").append(sourceId).append('/').append(Uri.encode(share))
    if (path.isNotEmpty()) for (seg in path.split('/')) sb.append('/').append(Uri.encode(seg))
    return sb.toString()
}

/** Returns Triple(sourceId, share, path-with-slashes) or null. */
fun parseSmbItemUri(uri: String): Triple<String, String, String>? {
    val u = Uri.parse(uri)
    val id = u.host ?: return null
    val segs = u.pathSegments
    if (segs.isEmpty()) return null
    return Triple(id, segs[0], segs.drop(1).joinToString("/"))
}

object Sources {
    private const val PREFS = "cinema_prefs"
    private const val KEY = "sources_json"

    fun load(context: Context): List<MediaSource> {
        // v0.12.1: the getString itself is inside the guard now — a
        // wrong-typed stored value must read as "no sources", not crash
        // the first composition.
        return try {
            val raw = SecurePrefs.get(context).getString(KEY, null) ?: return emptyList()
            val arr = JSONArray(raw)
            val out = mutableListOf<MediaSource>()
            for (i in 0 until arr.length()) {
                val o = arr.getJSONObject(i)
                out += MediaSource(
                    id = o.getString("id"),
                    type = SourceType.valueOf(o.getString("type")),
                    name = o.optString("name"),
                    root = o.getString("root"),
                    user = o.optString("user"),
                    pass = o.optString("pass"),
                    // Defensive parse: an unknown kind must fall back
                    // to AUTO, never sink the whole source list.
                    kind = SourceKind.values().firstOrNull { it.name == o.optString("kind") }
                        ?: SourceKind.AUTO
                )
            }
            out
        } catch (_: Exception) { emptyList() }
    }

    fun save(context: Context, list: List<MediaSource>) {
        val arr = JSONArray()
        for (s in list) {
            arr.put(JSONObject().apply {
                put("id", s.id); put("type", s.type.name); put("name", s.name)
                put("root", s.root); put("user", s.user); put("pass", s.pass)
                put("kind", s.kind.name)
            })
        }
        SecurePrefs.get(context).edit().putString(KEY, arr.toString()).apply()
    }

    fun newId(): String = UUID.randomUUID().toString().take(8)

    /** v0.15.18: the built-in 本机视频 source (MediaStore index of
     * every video on the device). Synthetic — it is never saved
     * into sources_json; CinemaRoot joins it into the effective
     * source list while Prefs.deviceSourceEnabled is on, and the
     * Mine page renders it as a fixed row with a switch instead
     * of the usual browse/delete affordances. */
    const val DEVICE_ID = "device-local"

    fun deviceSource(): MediaSource =
        MediaSource(DEVICE_ID, SourceType.DEVICE, "本机视频", "mediastore://video")

    /** User sources first, then the built-in source — the lookup
     * the player pages use to resolve an item's sourceId. */
    fun find(context: Context, id: String): MediaSource? =
        load(context).firstOrNull { it.id == id }
            ?: deviceSource().takeIf { it.id == id }
}

/**
 * v0.14.1: SMB credentials remembered PER HOST, so connecting to a
 * server once is enough — adding another share or folder on the
 * same server reuses the account silently instead of asking for
 * the password again (the Kodi / nPlayer convention). Keys are
 * `host` and `host|share` (both lower-cased); lookup tries the
 * share-specific entry, then the host entry, then falls back to
 * any existing source on that host (which also covers sources
 * added before this store existed). Credentials live only in the
 * app's private preferences — never logged, and only ever sent to
 * the server they belong to. Saving a source or a successful
 * browse-connect refreshes the entry (a different account typed
 * in the form wins); a server-side rejection forgets it.
 */
object SmbCreds {
    private const val KEY = "smb_creds_json"
    private const val PREFS = "cinema_prefs" // same file as Sources

    private fun hostKey(host: String) = host.trim().lowercase()
    private fun shareKey(host: String, share: String) =
        hostKey(host) + "|" + share.trim().lowercase()

    private fun loadAll(context: Context): JSONObject {
        val raw = try {
            SecurePrefs.get(context).getString(KEY, null)
        } catch (_: Exception) { null } ?: return JSONObject()
        return try { JSONObject(raw) } catch (_: Exception) { JSONObject() }
    }

    private fun saveAll(context: Context, all: JSONObject) {
        SecurePrefs.get(context)
            .edit().putString(KEY, all.toString()).apply()
    }

    fun lookup(context: Context, host: String, share: String? = null): Pair<String, String>? {
        if (host.isBlank()) return null
        val all = loadAll(context)
        fun from(key: String): Pair<String, String>? {
            val o = all.optJSONObject(key) ?: return null
            val u = o.optString("u")
            return if (u.isEmpty()) null else u to o.optString("p")
        }
        if (!share.isNullOrBlank()) from(shareKey(host, share))?.let { return it }
        from(hostKey(host))?.let { return it }
        // Fallback: an existing source on this host (share-matching
        // first) — the pre-v0.14.1 borrow, kept as the last resort.
        val sameHost = Sources.load(context).filter {
            it.type == SourceType.SMB && it.user.isNotEmpty() &&
                parseSmbRoot(it.root)?.host?.equals(host.trim(), ignoreCase = true) == true
        }
        val pick = if (!share.isNullOrBlank()) {
            sameHost.firstOrNull {
                parseSmbRoot(it.root)?.share?.equals(share.trim(), ignoreCase = true) == true
            } ?: sameHost.firstOrNull()
        } else sameHost.firstOrNull()
        return pick?.let { it.user to it.pass }
    }

    /** Record credentials that worked (or were saved on a source).
     * Blank-user (anonymous) entries are never stored — there is
     * nothing to reuse, and they must not clobber a real account. */
    fun remember(context: Context, host: String, share: String?, user: String, pass: String) {
        if (host.isBlank() || user.isBlank()) return
        val all = loadAll(context)
        val entry = JSONObject().put("u", user).put("p", pass)
        all.put(hostKey(host), entry)
        if (!share.isNullOrBlank()) all.put(shareKey(host, share), entry)
        saveAll(context, all)
    }

    /** Drop a host's stored credentials after the server rejected
     * them, so the next attempt asks instead of failing with the
     * same wrong password forever. Share-specific entries for
     * other shares survive (lookup prefers them anyway). */
    fun forget(context: Context, host: String, share: String?) {
        if (host.isBlank()) return
        val all = loadAll(context)
        all.remove(hostKey(host))
        if (!share.isNullOrBlank()) all.remove(shareKey(host, share))
        saveAll(context, all)
    }
}

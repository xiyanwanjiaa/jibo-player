package com.haodaer.cinema
import com.haodaer.cinema.core.DiagLog
import com.haodaer.cinema.core.SecurePrefs

import android.content.Context
import android.net.Uri
import android.util.Base64
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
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
        // S6: never render URL userinfo — a root typed as
        // http://user:pass@host must not show the password in the
        // source list (or anywhere describe() is logged/shown).
        SourceType.SMB -> stripUserInfo(root).first
        SourceType.WEBDAV -> stripUserInfo(root).first
        SourceType.DEVICE -> "本机视频（全机索引）"
    }

    /** S6: canonical in-memory shape — credentials live in the
     * user/pass fields only, never embedded in [root]. Userinfo
     * found in the root is adopted when the fields are blank (it
     * was the credential actually in use); explicit fields win. */
    fun normalized(): MediaSource {
        val (clean, uiUser, uiPass) = stripUserInfo(root)
        if (clean == root) return this
        return copy(
            root = clean,
            user = user.ifEmpty { uiUser },
            pass = pass.ifEmpty { uiPass }
        )
    }

    /** Short kind tag for the Mine-page source rows. */
    fun kindLabel(): String = when (kind) {
        SourceKind.AUTO -> "自动"
        SourceKind.MOVIE -> "电影"
        SourceKind.SHOW -> "剧集"
    }
}

/** Splits `scheme://user:pass@host/...` into (cleanRoot, user,
 * pass); roots without userinfo pass through untouched. The
 * authority is everything up to the first '/' after "://", and
 * userinfo ends at its LAST '@' (a password may contain encoded
 * or literal '@' in hand-typed roots). User/pass are percent-
 * decoded so they land in the credential fields in usable form. */
fun stripUserInfo(root: String): Triple<String, String, String> {
    val schemeEnd = root.indexOf("://")
    if (schemeEnd < 0) return Triple(root, "", "")
    val authStart = schemeEnd + 3
    val pathStart = root.indexOf('/', authStart)
    val authority = if (pathStart < 0) root.substring(authStart)
        else root.substring(authStart, pathStart)
    val at = authority.lastIndexOf('@')
    if (at < 0) return Triple(root, "", "")
    val userinfo = authority.substring(0, at)
    val hostPart = authority.substring(at + 1)
    if (hostPart.isEmpty()) return Triple(root, "", "")
    val colon = userinfo.indexOf(':')
    val user = Uri.decode(if (colon < 0) userinfo else userinfo.substring(0, colon))
    val pass = if (colon < 0) "" else Uri.decode(userinfo.substring(colon + 1))
    val clean = root.substring(0, authStart) + hostPart +
        if (pathStart < 0) "" else root.substring(pathStart)
    return Triple(clean, user, pass)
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
    private val warnedLoadAnomaly =
        java.util.concurrent.atomic.AtomicBoolean(false)
    private const val PREFS = "cinema_prefs"
    private const val KEY = "sources_json"

    /** The one directory a "test-folder" source may point at —
     * the app-owned scratch folder MainActivity.addTestFolder
     * creates. Anything else wearing that id came from a forged
     * backup or corrupted prefs and must never reach the delete
     * path that wipes the folder recursively (S1/D1). */
    fun expectedTestFolder(context: Context): File =
        File(context.getExternalFilesDir(null) ?: context.filesDir, "jibo-test")

    fun isSafeTestFolder(context: Context, s: MediaSource): Boolean {
        if (s.id != "test-folder" || s.type != SourceType.LOCAL) return false
        return try {
            File(s.root).canonicalPath == expectedTestFolder(context).canonicalPath
        } catch (_: Exception) { false }
    }

    fun load(context: Context): List<MediaSource> {
        // v0.12.1: the getString itself is inside the guard now — a
        // wrong-typed stored value must read as "no sources", not crash
        // the first composition.
        val raw = try {
            SecurePrefs.get(context).getString(KEY, null)
        } catch (_: Exception) { null } ?: return emptyList()
        val arr = try {
            JSONArray(raw)
        } catch (_: Exception) {
            // D8: keep the raw bytes before anything overwrites
            // sources_json — an unparsable list is recoverable by
            // hand, an overwritten one is not.
            preserveRaw(context, raw)
            return emptyList()
        }
        val out = mutableListOf<MediaSource>()
        val seenIds = HashSet<String>()
        var skipped = 0
        for (i in 0 until arr.length()) {
            // D8: per-entry isolation — one bad record (unknown
            // type from a newer backup, missing id/root) skips
            // itself, never sinks the whole list into a save()
            // that then overwrites every real source.
            val parsed = try {
                val o = arr.optJSONObject(i) ?: throw IllegalArgumentException("not an object")
                val id = o.optString("id").trim()
                val root = o.optString("root").trim()
                val type = SourceType.values()
                    .firstOrNull { it.name == o.optString("type") }
                    ?: throw IllegalArgumentException("unknown type")
                if (id.isEmpty() || root.isEmpty()) {
                    throw IllegalArgumentException("missing id/root")
                }
                MediaSource(
                    id = id,
                    type = type,
                    name = o.optString("name"),
                    root = root,
                    user = o.optString("user"),
                    pass = o.optString("pass"),
                    // Defensive parse: an unknown kind must fall back
                    // to AUTO, never sink the whole source list.
                    kind = SourceKind.values().firstOrNull { it.name == o.optString("kind") }
                        ?: SourceKind.AUTO
                ).normalized()
            } catch (_: Exception) {
                skipped++
                continue
            }
            var src = parsed
            // S1/D1: a test-folder id pointing anywhere but the
            // app-owned scratch dir is demoted to an ordinary
            // source (browsable, deletable as an entry only).
            if (src.id == "test-folder" && !isSafeTestFolder(context, src)) {
                if (warnedLoadAnomaly.compareAndSet(false, true)) {
                    DiagLog.log("媒体源", "test-folder 源路径异常，已降为普通源（删除不会动文件）")
                }
                src = src.copy(id = uniqueId("test-folder-restored", seenIds))
            }
            if (!seenIds.add(src.id)) {
                // Duplicate ids (forged backup) would collide in
                // Lazy keys and resolve items to the wrong source;
                // keep the first, rename the rest.
                src = src.copy(id = uniqueId(src.id + "-dup", seenIds))
                seenIds.add(src.id)
            }
            out += src
            if (out.size >= MAX_SOURCES) break
        }
        if (skipped > 0) {
            if (warnedLoadAnomaly.compareAndSet(false, true)) {
                DiagLog.log("媒体源", "源列表有 $skipped 条损坏记录已跳过，原始数据已备份")
            }
            preserveRaw(context, raw)
        }
        return out
    }

    private fun uniqueId(base: String, taken: Set<String>): String {
        if (base !in taken) return base
        var n = 2
        while ("$base-$n" in taken) n++
        return "$base-$n"
    }

    /** D8: park the raw sources_json next to the sidecars when it
     * could not be read whole, so the next save() cannot destroy
     * the only copy of the user's source configuration. */
    private fun preserveRaw(context: Context, raw: String) {
        try {
            val f = File(context.filesDir, "sources_json_corrupt_backup.json")
            if (!f.isFile || f.readText() != raw) f.writeText(raw)
        } catch (_: Exception) { }
    }

    private const val MAX_SOURCES = 500

    fun save(context: Context, list: List<MediaSource>) {
        val arr = JSONArray()
        for (rawSource in list) {
            // S6: what lands on disk is always the normalized
            // shape — no userinfo password inside root.
            val s = rawSource.normalized()
            arr.put(JSONObject().apply {
                put("id", s.id); put("type", s.type.name); put("name", s.name)
                put("root", s.root); put("user", s.user); put("pass", s.pass)
                put("kind", s.kind.name)
            })
        }
        SecurePrefs.get(context).edit().putString(KEY, arr.toString()).apply()
    }

    /** 64-bit ids (was 32-bit): the id is the SMB item-URI host
     * segment and the Sources.find key, so a birthday collision
     * resolves items to the wrong host/credentials. */
    fun newId(): String = UUID.randomUUID().toString().replace("-", "").take(16)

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
 * `host|port` and `host|port|share` (host/share lower-cased);
 * lookup tries the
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

    // S9/D6: keys are scoped by host AND port — the same host on a
    // different port may be a different server (port-forwarded NAS,
    // DHCP address reuse), and handing it the saved password is a
    // credential leak to a stranger. Legacy host-only keys are
    // still read, but only for the default port they were written
    // under. Callers that know a non-default port must pass it;
    // the default keeps old call sites scoped to 445.
    private fun hostKey(host: String, port: Int) =
        host.trim().lowercase() + "|" + port
    private fun shareKey(host: String, port: Int, share: String) =
        hostKey(host, port) + "|" + share.trim().lowercase()
    private fun legacyHostKey(host: String) = host.trim().lowercase()
    private fun legacyShareKey(host: String, share: String) =
        legacyHostKey(host) + "|" + share.trim().lowercase()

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

    fun lookup(
        context: Context, host: String, share: String? = null, port: Int = 445
    ): Pair<String, String>? {
        if (host.isBlank()) return null
        val all = loadAll(context)
        fun from(key: String): Pair<String, String>? {
            val o = all.optJSONObject(key) ?: return null
            val u = o.optString("u")
            return if (u.isEmpty()) null else u to o.optString("p")
        }
        if (!share.isNullOrBlank()) from(shareKey(host, port, share))?.let { return it }
        from(hostKey(host, port))?.let { return it }
        if (port == 445) {
            if (!share.isNullOrBlank()) {
                from(legacyShareKey(host, share))?.let { return it }
            }
            from(legacyHostKey(host))?.let { return it }
        }
        // Fallback: an existing source on this host AND port
        // (share-matching first) — the pre-v0.14.1 borrow, kept as
        // the last resort, but never across ports.
        val sameHost = Sources.load(context).filter {
            if (it.type != SourceType.SMB || it.user.isEmpty()) return@filter false
            val r = parseSmbRoot(it.root) ?: return@filter false
            r.host.equals(host.trim(), ignoreCase = true) && r.port == port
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
    fun remember(
        context: Context, host: String, share: String?,
        user: String, pass: String, port: Int = 445
    ) {
        if (host.isBlank() || user.isBlank()) return
        val all = loadAll(context)
        val entry = JSONObject().put("u", user).put("p", pass)
        all.put(hostKey(host, port), entry)
        if (!share.isNullOrBlank()) all.put(shareKey(host, port, share), entry)
        saveAll(context, all)
    }

    /** Drop a host's stored credentials after the server rejected
     * them, so the next attempt asks instead of failing with the
     * same wrong password forever. Share-specific entries for
     * other shares survive (lookup prefers them anyway). */
    fun forget(context: Context, host: String, share: String?, port: Int = 445) {
        if (host.isBlank()) return
        val all = loadAll(context)
        all.remove(hostKey(host, port))
        if (!share.isNullOrBlank()) all.remove(shareKey(host, port, share))
        if (port == 445) {
            all.remove(legacyHostKey(host))
            if (!share.isNullOrBlank()) all.remove(legacyShareKey(host, share))
        }
        saveAll(context, all)
    }
}

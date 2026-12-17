package com.haodaer.cinema

import android.content.Context
import com.haodaer.cinema.core.Prefs
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import java.net.HttpURLConnection
import java.net.URL

/**
 * v0.16.3: the silent update check, aligned with 极清's rules —
 * at app start, quietly look at the GitHub Releases feed
 * (releases.atom) once. If a genuinely newer version exists, the
 * About page shows one line about it (no popup, no badge, no
 * forced anything, no auto-download); tapping the line opens the
 * release page in the browser. ANY failure — offline, timeout,
 * unparseable feed — is swallowed whole: no prompt, no error, no
 * state change, so a bad network can never fabricate an update.
 *
 * Comparison is numeric per version segment (0.16.10 > 0.16.9),
 * never lexicographic. The feed carries version NAMES, not
 * Android versionCodes; this project's versionName and
 * versionCode advance in lockstep (142 ↔ 0.16.2, 144 ↔ 0.16.3),
 * so the segment order is the versionCode order.
 *
 * Privacy note (bug-hunt F22): this IS a network call at startup
 * (GitHub only, no identifiers, no download) — product copy must
 * list it alongside poster/subtitle/cast traffic.
 *
 * 「忽略这个版本」: the About page stores the ignored tag via
 * Prefs.setIgnoredUpdateTag; that exact version never prompts
 * again, a newer one does.
 */
object UpdateCheck {
    private const val FEED_URL =
        "https://github.com/xiyanwanjiaa/jibo-player/releases.atom"
    const val REPO_URL = "https://github.com/xiyanwanjiaa/jibo-player"

    private val running = java.util.concurrent.atomic.AtomicBoolean(false)

    fun releaseUrl(tag: String): String =
        "$REPO_URL/releases/tag/" +
            java.net.URLEncoder.encode(tag, "UTF-8").replace("+", "%20")

    fun checkAtStartup(context: Context) {
        if (!running.compareAndSet(false, true)) return
        val appContext = context.applicationContext
        CoroutineScope(Dispatchers.IO).launch {
            try {
                val conn = URL(FEED_URL).openConnection() as HttpURLConnection
                conn.connectTimeout = 8_000
                conn.readTimeout = 8_000
                conn.instanceFollowRedirects = true
                conn.setRequestProperty("User-Agent", "JiboPlayer-UpdateCheck")
                // Capped read: a hostile/broken feed cannot OOM us.
                val text = conn.inputStream.use { input ->
                    val buf = ByteArray(256 * 1024)
                    var total = 0
                    while (total < buf.size) {
                        val n = input.read(buf, total, buf.size - total)
                        if (n < 0) break
                        total += n
                    }
                    String(buf, 0, total, Charsets.UTF_8)
                }
                conn.disconnect()
                val parsed = parseLatest(text)
                if (parsed != null) {
                    Prefs.setUpdateLatest(appContext, parsed.first, parsed.second)
                }
            } catch (_: Exception) {
                // Silent by design — see the class doc.
            } finally {
                running.set(false)
            }
        }
    }

    /** The newest entry's (tag, title) from an atom feed, or null
     * when the feed holds no release entry. Entries are newest
     * first; the tag comes from the entry's release link. */
    fun parseLatest(atom: String): Pair<String, String>? {
        val entryStart = atom.indexOf("<entry>")
        if (entryStart < 0) return null
        val entry = atom.substring(entryStart)
        val tagMarker = "/releases/tag/"
        val tagAt = entry.indexOf(tagMarker)
        if (tagAt < 0) return null
        val tagStart = tagAt + tagMarker.length
        val tagEnd = entry.indexOf('"', tagStart)
        if (tagEnd <= tagStart) return null
        val tag = entry.substring(tagStart, tagEnd).trim()
        if (tag.isEmpty()) return null
        val titleAt = entry.indexOf("<title>")
        val title = if (titleAt >= 0) {
            val tEnd = entry.indexOf("</title>", titleAt)
            if (tEnd > titleAt) {
                entry.substring(titleAt + "<title>".length, tEnd)
                    .replace("&amp;", "&").trim()
            } else tag
        } else tag
        return tag to title.ifEmpty { tag }
    }

    /** Numeric version segments: strips a leading v, splits on
     * dots, keeps the leading digits of each segment. */
    fun segments(version: String): List<Int> {
        val v = version.trim().removePrefix("v").removePrefix("V")
        return v.split('.').map { seg ->
            seg.takeWhile { it.isDigit() }.toIntOrNull() ?: 0
        }
    }

    /** True when [remote] is strictly newer than [local],
     * compared segment by segment (missing segments count as 0). */
    fun isNewer(remote: String, local: String): Boolean {
        val r = segments(remote)
        val l = segments(local)
        for (i in 0 until maxOf(r.size, l.size)) {
            val rv = r.getOrElse(i) { 0 }
            val lv = l.getOrElse(i) { 0 }
            if (rv != lv) return rv > lv
        }
        return false
    }
}

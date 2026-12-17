package com.haodaer.cinema
import com.haodaer.cinema.core.Prefs
import com.haodaer.cinema.core.DiagLog

import android.content.Context
import coil.Coil
import coil.annotation.ExperimentalCoilApi
import java.io.File

/**
 * v0.12 cache management. Covers exactly three cache families — all of
 * them rebuildable, none of them user data:
 *  - covers: generated frame-grab posters (cacheDir/covers, CoverArt)
 *    PLUS Coil's own memory + disk cache (remote posters/scraper art);
 *  - subs:   downloaded online subtitles (filesDir/subs, Subs.kt);
 *  - meta:   Douban metadata JSON (filesDir/meta, Meta.kt).
 * Watch progress, power records, item state (favorites/ratings) and
 * source configurations are NOT caches and are never touched here.
 */
object CacheMgmt {

    data class Sizes(val covers: Long, val subs: Long, val meta: Long) {
        val total: Long get() = covers + subs + meta
    }

    /** Depth-capped, failure-proof directory walk (v0.12.1 hardening:
     * a vanished file, an unreadable node or a pathological tree degrades
     * to a partial sum instead of an exception — this runs inside a
     * LaunchedEffect on the Mine page, where a throw would kill the app). */
    fun dirSize(f: File?, depth: Int = 0): Long {
        if (f == null || depth > 8) return 0L
        return try {
            if (!f.exists()) return 0L
            if (f.isFile) return f.length()
            var sum = 0L
            f.listFiles()?.forEach { sum += dirSize(it, depth + 1) }
            sum
        } catch (_: Exception) {
            0L
        }
    }

    fun subsDir(context: Context): File = File(context.filesDir, "subs")
    fun metaDir(context: Context): File = File(context.filesDir, "meta")

    /**
     * v0.15.49: one-time relocation of the poster caches out of
     * cacheDir (CoverArt covers + Coil's image_cache). cacheDir is
     * fair game for the system under storage pressure and for
     * cleaner apps; a field case lost the whole poster cache
     * while the library itself was untouched. Both homes sit on
     * the same filesystem, so the move is a rename, not a copy.
     * Runs from CinemaApp.onCreate before Coil first opens its
     * disk cache; a no-op once the old homes are gone. If the
     * new home already has content (partial earlier attempt),
     * files move individually and name collisions keep the new
     * home's copy. Failure-proof: cache migration must never
     * break startup.
     */
    fun migrateLegacyCache(context: Context) {
        try {
            val pairs = listOf(
                File(context.cacheDir, "covers") to File(context.filesDir, "covers"),
                File(context.cacheDir, "image_cache") to File(context.filesDir, "image_cache")
            )
            for ((old, new) in pairs) {
                if (!old.exists()) continue
                var moved = false
                if (!new.exists()) {
                    moved = try {
                        old.renameTo(new)
                    } catch (_: Exception) {
                        false
                    }
                }
                if (!moved) {
                    new.mkdirs()
                    var allMoved = true
                    old.listFiles()?.forEach { f ->
                        val target = File(new, f.name)
                        if (!target.exists()) {
                            val ok = try { f.renameTo(target) } catch (_: Exception) { false }
                            if (!ok) allMoved = false
                        }
                    }
                    // E6: only remove the old home when everything
                    // actually moved; a failed rename used to be
                    // followed by deleteRecursively losing posters.
                    if (allMoved) {
                        try { old.deleteRecursively() } catch (_: Exception) {}
                    }
                }
                DiagLog.log("系统", "封面缓存已迁入私有目录：${old.name}")
            }
        } catch (_: Exception) {
        }
    }

    @OptIn(ExperimentalCoilApi::class)
    fun sizeOf(context: Context): Sizes = try {
        var covers = dirSize(CoverArt.dir(context))
        try {
            covers += Coil.imageLoader(context).diskCache?.size ?: 0L
        } catch (_: Exception) {
        }
        Sizes(covers, dirSize(subsDir(context)), dirSize(metaDir(context)))
    } catch (_: Exception) {
        Sizes(0, 0, 0)
    }

    @OptIn(ExperimentalCoilApi::class)
    fun clearCovers(context: Context) {
        try {
            Coil.imageLoader(context).memoryCache?.clear()
            Coil.imageLoader(context).diskCache?.clear()
        } catch (_: Exception) {
        }
        CoverArt.clear(context)
    }

    /** Deletes a directory's contents (keeps the directory itself). */
    fun clearDirContents(dir: File) {
        try {
            if (!dir.exists()) return
            dir.listFiles()?.forEach {
                try { it.deleteRecursively() } catch (_: Exception) {}
            }
        } catch (_: Exception) {
        }
    }

    fun clearSubs(context: Context) = clearDirContents(subsDir(context))
    fun clearMeta(context: Context) = clearDirContents(metaDir(context))

    /** Clears all three families; returns total bytes freed (before − after). */
    fun clearAll(context: Context): Long {
        val before = sizeOf(context).total
        clearCovers(context)
        clearSubs(context)
        clearMeta(context)
        return (before - sizeOf(context).total).coerceAtLeast(0L)
    }

    /**
     * v0.14 image cache cap enforcement (blocking IO — call off-main).
     * Budget = the user's cap for image caches combined (Coil disk +
     * covers dir). Coil's own internal cap is set at loader build (next
     * launch); here the covers dir is trimmed against what is left of
     * the budget after Coil's current size. Eviction is LRU by entry
     * UNIT: every file sharing a covers cache key (poster, frame-group
     * members, markers) is deleted together, oldest unit first — a
     * frame group is never half-evicted. Non-image caches (subs/meta)
     * are never touched.
     */
    @OptIn(ExperimentalCoilApi::class)
    fun enforceImageCap(context: Context) {
        try {
            val capMb = Prefs.imageCacheCapMb(context)
            if (capMb <= 0) return
            val capBytes = capMb.toLong() * 1024L * 1024L
            val coilSize = try {
                Coil.imageLoader(context).diskCache?.size ?: 0L
            } catch (_: Exception) { 0L }
            // E6: subs/meta get the same budget discipline (LRU by
            // mtime) instead of growing without bound; stale .part
            // temp files from crashed writers are swept.
            trimDirToBudget(subsDir(context), capBytes)
            trimDirToBudget(metaDir(context), capBytes)
            val budget = (capBytes - coilSize).coerceAtLeast(0L)
            val dir = CoverArt.dir(context)
            val now = System.currentTimeMillis()
            val files = dir.listFiles()?.filter { f ->
                if (!f.isFile) return@filter false
                // Memo JSON (show_miss/hits/ids) is bookkeeping, not
                // an image unit — never LRU-evict it. Fresh .part
                // files may be mid-write; only stale ones go.
                when {
                    f.name.endsWith(".json") -> false
                    f.name.contains(".part-") -> {
                        if (now - f.lastModified() > 60 * 60 * 1000L) {
                            try { f.delete() } catch (_: Exception) {}
                        }
                        false
                    }
                    else -> true
                }
            } ?: return
            // Budget counts evictable image bytes only; exempt
            // memo/part files must not force evicting every poster.
            var coversSize = files.sumOf { it.length() }
            if (coversSize <= budget) return
            // Unit key = the 32-hex cache key prefix of the file name.
            val units = files.groupBy { it.name.take(32) }
                .map { (_, fs) ->
                    Triple(fs, fs.sumOf { it.length() }, fs.maxOf { it.lastModified() })
                }
                .sortedBy { it.third } // oldest unit first
            for ((fs, size, _) in units) {
                if (coversSize <= budget) break
                var freed = 0L
                for (f in fs) {
                    val len = f.length()
                    if (try { f.delete() } catch (_: Exception) { false }) freed += len
                }
                coversSize -= freed
                if (freed == 0L && size > 0L) {
                    // Undeletable unit: skip it rather than loop forever.
                    coversSize -= 0L
                }
            }
        } catch (_: Exception) {
            // Cache trimming must never break the caller (scan/UI).
        }
    }

    /** LRU-trim a flat cache dir to [budget] bytes, oldest first.
     * JSON bookkeeping files are exempt (same rule as covers). */
    private fun trimDirToBudget(dir: File, budget: Long) {
        try {
            if (!dir.exists()) return
            var size = dirSize(dir)
            if (size <= budget) return
            // Recursive: subs binds live in per-video subdirs.
            val files = dir.walkTopDown().maxDepth(4)
                .filter { it.isFile && !it.name.endsWith(".json") }
                .sortedBy { it.lastModified() }.toList()
            for (f in files) {
                if (size <= budget) break
                val len = f.length()
                if (try { f.delete() } catch (_: Exception) { false }) size -= len
            }
        } catch (_: Exception) {
        }
    }

    /** "512 KB" / "3.2 MB" / "0 B" style formatting for the page + toast. */
    fun fmt(bytes: Long): String = when {
        bytes <= 0L -> "0 B"
        bytes < 1024L -> "$bytes B"
        bytes < 1024L * 1024L -> "%.1f KB".format(bytes / 1024.0)
        else -> "%.1f MB".format(bytes / (1024.0 * 1024.0))
    }
}

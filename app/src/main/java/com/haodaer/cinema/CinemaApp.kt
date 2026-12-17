package com.haodaer.cinema
import com.haodaer.cinema.core.GpuBoost
import com.haodaer.cinema.core.Prefs
import com.haodaer.cinema.core.DiagLog
import com.haodaer.cinema.core.CrashLog

import android.app.Application
import coil.ImageLoader
import coil.ImageLoaderFactory
import coil.decode.VideoFrameDecoder
import coil.disk.DiskCache

/** v0.14.8: how many player pages are alive right now. Background
 * poster prefetch reads this and yields while any player is up, so
 * warming covers never fights playback for SMB connections. */
object PlaybackActivityTracker {
    @Volatile var alive: Int = 0

    /** v0.14.9: playback opens in flight (deadline armed, no first
     * frame yet), counted by both player pages via their arm/disarm
     * deadline pair. Poster resolution waits while this is > 0: field
     * logs showed poster grabs succeeding all around a playback open
     * that starved into the 25 s timeout under SMB credit contention
     * — the open now gets the SMB pipe to itself. */
    @Volatile var opening: Int = 0
}

class CinemaApp : Application(), ImageLoaderFactory {
    override fun onCreate() {
        super.onCreate()
        // TV 版（:tv 模块，包名 .tv 后缀）：进程一启动就置位，
        // 播放器 Activity 被系统单独恢复时也成立。手机版包名
        // 不带后缀，恒 false。口径见 Prefs.isTv。
        Prefs.isTv = packageName.endsWith(".tv")
        // v0.12.1: record uncaught exceptions for next-launch diagnosis.
        CrashLog.install(this)
        // v0.14.3: diagnostic log session header (snapshot + 启动）.
        DiagLog.start(this, try { CinemaThemes.byId(Prefs.themeId(this)).name } catch (_: Exception) { null })
        // v0.15.49: one-time move of the poster caches out of
        // cacheDir (see CacheMgmt.migrateLegacyCache). Must run
        // before the first image load opens Coil's disk cache.
        CacheMgmt.migrateLegacyCache(this)
        // v0.14: fold system-recorded native crashes into the same
        // pipeline (background thread, watermark-deduplicated).
        CrashLog.checkNativeExits(this)
        // v0.15.45: preload the persisted GPU tier verdict at
        // process start so the FIRST super-res chain of the
        // session is already capped on weak GPUs (see
        // GpuBoost.preloadTop).
        GpuBoost.preloadTop(this)
    }

    override fun newImageLoader(): ImageLoader {
        // v0.14: the user's image cache cap is applied to Coil's disk
        // cache at loader build time. Coil builds the loader once per
        // process, so a cap change takes effect for Coil on the NEXT
        // launch (the Mine page says so); the covers frame-grab dir is
        // trimmed immediately by CacheMgmt.enforceImageCap.
        val capMb = try { Prefs.imageCacheCapMb(this) } catch (_: Exception) { 500 }
        return ImageLoader.Builder(this)
            .components { add(VideoFrameDecoder.Factory()) }
            .crossfade(true)
            .apply {
                if (capMb > 0) {
                    diskCache {
                        DiskCache.Builder()
                            // v0.15.49: filesDir, not cacheDir (see
                            // CoverArt.dir) — the system/cleaners
                            // must not be able to wipe poster art.
                            .directory(filesDir.resolve("image_cache"))
                            .maxSizeBytes(capMb.toLong() * 1024L * 1024L)
                            .build()
                    }
                }
            }
            .build()
    }
}

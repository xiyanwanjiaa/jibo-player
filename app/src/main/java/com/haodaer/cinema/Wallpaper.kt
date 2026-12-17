package com.haodaer.cinema

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Matrix
import android.media.ExifInterface
import android.net.Uri
import android.os.Build
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.blur
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.unit.dp
import coil.compose.AsyncImage
import coil.request.ImageRequest
import java.io.File
import java.io.FileOutputStream
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

/**
 * Custom wallpaper (v0.14.3, user-named feature): one user-picked image
 * shown behind the main tab pages （主页/电影/剧集/我的 and the empty
 * state). The player pages and the detail page are NOT touched — the
 * detail page has its own blurred backdrop, and CinemaRoot only composes
 * [WallpaperBackground] while a main-tab branch is on screen.
 *
 * Storage: the picked image is imported ONCE into the app-private files
 * dir (downscaled to at most [MAX_SIDE] px on its long side, EXIF
 * rotation applied, re-encoded as JPEG) — moving or deleting the
 * original in the gallery afterwards changes nothing.
 */
object Wallpaper {
    private const val FILE_NAME = "wallpaper.jpg"
    private const val MAX_SIDE = 1920

    fun file(context: Context): File = File(context.filesDir, FILE_NAME)

    /** The imported wallpaper, or null when none is set. */
    fun current(context: Context): File? =
        file(context).takeIf { it.exists() && it.length() > 0 }

    /**
     * Import [uri] as the wallpaper. Returns false when the image could
     * not be read/decoded at all (the caller keeps the old wallpaper).
     * Runs on a background thread (IO) — decoding a full-size photo is
     * not main-thread work.
     */
    fun importFrom(context: Context, uri: Uri): Boolean {
        val resolver = context.contentResolver
        val target = file(context)
        val tmp = File(context.filesDir, "$FILE_NAME.tmp")
        return try {
            // Pass 1: bounds only, pick a power-of-two sample size that
            // keeps the long side at or below ~2x the cap.
            val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
            resolver.openInputStream(uri)?.use { BitmapFactory.decodeStream(it, null, bounds) }
            if (bounds.outWidth <= 0 || bounds.outHeight <= 0) {
                // Bug-hunt F21: the verbatim-copy fallback is capped
                // and magic-checked — picking a huge file or a
                // non-image must not fill filesDir or replace the
                // wallpaper with garbage.
                resolver.openInputStream(uri)?.use { input ->
                    FileOutputStream(tmp).use { out ->
                        IoCaps.copyCapped(input, out, 32L * 1024 * 1024)
                    }
                } ?: return false
                if (!IoCaps.fileHasImageMagic(tmp)) {
                    tmp.delete()
                    return false
                }
            } else {
                var sample = 1
                while (maxOf(bounds.outWidth, bounds.outHeight) / (sample * 2) >= MAX_SIDE) sample *= 2
                val opts = BitmapFactory.Options().apply { inSampleSize = sample }
                var bmp = resolver.openInputStream(uri)?.use {
                    BitmapFactory.decodeStream(it, null, opts)
                } ?: return false
                // EXIF orientation: camera JPEGs often store rotation
                // only as a tag; without applying it the wallpaper
                // would sit sideways.
                val rotation = try {
                    resolver.openInputStream(uri)?.use { input ->
                        when (ExifInterface(input).getAttributeInt(
                            ExifInterface.TAG_ORIENTATION, ExifInterface.ORIENTATION_NORMAL
                        )) {
                            ExifInterface.ORIENTATION_ROTATE_90 -> 90f
                            ExifInterface.ORIENTATION_ROTATE_180 -> 180f
                            ExifInterface.ORIENTATION_ROTATE_270 -> 270f
                            else -> 0f
                        }
                    } ?: 0f
                } catch (_: Exception) {
                    0f
                }
                if (rotation != 0f) {
                    val m = Matrix().apply { postRotate(rotation) }
                    val rotated = Bitmap.createBitmap(bmp, 0, 0, bmp.width, bmp.height, m, true)
                    if (rotated !== bmp) {
                        bmp.recycle()
                        bmp = rotated
                    }
                }
                FileOutputStream(tmp).use { out ->
                    bmp.compress(Bitmap.CompressFormat.JPEG, 90, out)
                }
                bmp.recycle()
            }
            if (tmp.length() == 0L) {
                tmp.delete()
                return false
            }
            // F21: only drop the old wallpaper once the new one is
            // known-good, and check the rename result.
            val bak = File(context.filesDir, "$FILE_NAME.bak")
            if (target.exists()) {
                try { target.copyTo(bak, overwrite = true) } catch (_: Exception) {}
                target.delete()
            }
            if (!tmp.renameTo(target)) {
                try { if (bak.exists()) bak.copyTo(target, overwrite = true) } catch (_: Exception) {}
                tmp.delete()
                return false
            }
            try { bak.delete() } catch (_: Exception) {}
            true
        } catch (_: Exception) {
            try { tmp.delete() } catch (_: Exception) {}
            false
        }
    }

    fun clear(context: Context) {
        try { file(context).delete() } catch (_: Exception) {}
        clearBlurCache(context)
    }

    // ---- v0.15.28: bundled theme wallpapers ----

    /** Bump when the bundled art itself changes, so stale cache
     * copies from an older art set are abandoned. */
    private const val THEME_WP_REV = 4 // TV 七色换色边缘重做（2026-12-16）

    private fun themeFile(context: Context, asset: String): File =
        File(context.cacheDir, "theme_wp_${THEME_WP_REV}_${asset.substringAfterLast('/')}")

    /** The theme's bundled wallpaper as a cache File, or null when
     * it has not been materialized yet (see [materializeTheme]). */
    fun themeFileCached(context: Context, themeId: Int): File? {
        val asset = CinemaThemes.wallpaperAsset(themeId) ?: return null
        return themeFile(context, asset).takeIf { it.exists() && it.length() > 0 }
    }

    /**
     * Copy the theme's bundled wallpaper asset into the cache dir,
     * so the whole File-based blur/scrim pipeline below applies to
     * it unchanged. IO thread only.
     */
    fun materializeTheme(context: Context, themeId: Int): File? {
        val asset = CinemaThemes.wallpaperAsset(themeId) ?: return null
        val target = themeFile(context, asset)
        if (target.exists() && target.length() > 0) return target
        return try {
            val tmp = File(target.parentFile, target.name + ".tmp")
            context.assets.open(asset).use { input ->
                FileOutputStream(tmp).use { out ->
                    IoCaps.copyCapped(input, out, 32L * 1024 * 1024)
                }
            }
            if (tmp.length() == 0L || !IoCaps.fileHasImageMagic(tmp)) {
                tmp.delete()
                return null
            }
            if (target.exists()) target.delete()
            if (!tmp.renameTo(target)) {
                tmp.delete()
                return null
            }
            target.takeIf { it.exists() && it.length() > 0 }
        } catch (_: Exception) {
            null
        }
    }

    // ---- v0.14.5: 雾化 (wallpaper blur) ----

    /** Blur radius in dp for a Prefs level (0=关/1=轻/2=中/3=强）. */
    fun blurRadiusDp(level: Int): Float = when (level) {
        1 -> 8f
        2 -> 18f
        3 -> 32f
        else -> 0f
    }

    /** Box-blur radius (px, on the downscaled bitmap) per level —
     * tuned so the pre-blurred path lands in the same visual
     * neighbourhood as the dp radii above. */
    private fun blurRadiusPx(level: Int): Int = when (level) {
        1 -> 8
        2 -> 16
        3 -> 28
        else -> 0
    }

    private fun blurCacheFile(context: Context, src: File, level: Int): File =
        File(context.filesDir, "wallpaper_blur_${level}_${src.lastModified()}.jpg")

    private fun clearBlurCache(context: Context) {
        try {
            context.filesDir.listFiles()?.forEach {
                if (it.name.startsWith("wallpaper_blur_")) it.delete()
            }
        } catch (_: Exception) {}
    }

    /** The ready pre-blurred copy for [level], or null when it has
     * not been generated yet (render falls back to the original
     * while [makeBlurred] runs). */
    fun blurredCache(context: Context, src: File, level: Int): File? =
        blurCacheFile(context, src, level).takeIf { it.exists() && it.length() > 0 }

    /**
     * Generate the pre-blurred copy used below API 31 (where
     * Modifier.blur does not exist): decode downscaled to a
     * ≤720px long side — the downscale itself is half the
     * softening — then three box-blur passes (the classic cheap
     * Gaussian approximation). IO thread only.
     */
    fun makeBlurred(context: Context, src: File, level: Int): File? {
        val radius = blurRadiusPx(level)
        if (radius <= 0) return null
        return try {
            val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
            BitmapFactory.decodeFile(src.absolutePath, bounds)
            if (bounds.outWidth <= 0 || bounds.outHeight <= 0) return null
            var sample = 1
            while (maxOf(bounds.outWidth, bounds.outHeight) / (sample * 2) >= 720) sample *= 2
            val opts = BitmapFactory.Options().apply { inSampleSize = sample }
            var bmp = BitmapFactory.decodeFile(src.absolutePath, opts) ?: return null
            repeat(3) { bmp = boxBlurPass(bmp, radius) }
            clearBlurCache(context)
            val out = blurCacheFile(context, src, level)
            FileOutputStream(out).use { bmp.compress(Bitmap.CompressFormat.JPEG, 88, it) }
            bmp.recycle()
            out.takeIf { it.exists() && it.length() > 0 }
        } catch (_: Exception) {
            null
        }
    }

    /** One separable box-blur pass (horizontal + vertical) over a
     * fresh bitmap; the source is recycled. */
    private fun boxBlurPass(src: Bitmap, radius: Int): Bitmap {
        val w = src.width
        val h = src.height
        val px = IntArray(w * h)
        src.getPixels(px, 0, w, 0, 0, w, h)
        src.recycle()
        val tmp = IntArray(w * h)
        val out = IntArray(w * h)
        // Horizontal.
        for (y in 0 until h) {
            var accA = 0; var accR = 0; var accG = 0; var accB = 0
            val row = y * w
            for (i in -radius..radius) {
                val c = px[row + i.coerceIn(0, w - 1)]
                accA += c ushr 24; accR += (c ushr 16) and 0xFF
                accG += (c ushr 8) and 0xFF; accB += c and 0xFF
            }
            val n = 2 * radius + 1
            for (x in 0 until w) {
                tmp[row + x] = ((accA / n) shl 24) or ((accR / n) shl 16) or
                    ((accG / n) shl 8) or (accB / n)
                val sub = px[row + (x - radius).coerceIn(0, w - 1)]
                val add = px[row + (x + radius + 1).coerceIn(0, w - 1)]
                accA += (add ushr 24) - (sub ushr 24)
                accR += ((add ushr 16) and 0xFF) - ((sub ushr 16) and 0xFF)
                accG += ((add ushr 8) and 0xFF) - ((sub ushr 8) and 0xFF)
                accB += (add and 0xFF) - (sub and 0xFF)
            }
        }
        // Vertical (same sliding window over columns of tmp).
        for (x in 0 until w) {
            var accA = 0; var accR = 0; var accG = 0; var accB = 0
            for (i in -radius..radius) {
                val c = tmp[i.coerceIn(0, h - 1) * w + x]
                accA += c ushr 24; accR += (c ushr 16) and 0xFF
                accG += (c ushr 8) and 0xFF; accB += c and 0xFF
            }
            val n = 2 * radius + 1
            for (y in 0 until h) {
                out[y * w + x] = ((accA / n) shl 24) or ((accR / n) shl 16) or
                    ((accG / n) shl 8) or (accB / n)
                val sub = tmp[(y - radius).coerceIn(0, h - 1) * w + x]
                val add = tmp[(y + radius + 1).coerceIn(0, h - 1) * w + x]
                accA += (add ushr 24) - (sub ushr 24)
                accR += ((add ushr 16) and 0xFF) - ((sub ushr 16) and 0xFF)
                accG += ((add ushr 8) and 0xFF) - ((sub ushr 8) and 0xFF)
                accB += (add and 0xFF) - (sub and 0xFF)
            }
        }
        return Bitmap.createBitmap(out, w, h, Bitmap.Config.ARGB_8888)
    }
}

/**
 * The wallpaper layer itself: image center-cropped to fill the content
 * area, veiled so page text and poster grids stay readable. Dark themes
 * get a black veil at 0.55 alpha; the light theme （小极·银白） gets a wash of
 * its own background colour at 0.80 alpha instead — a black scrim over
 * the light palette would read as a muddy grey slab and fight the
 * theme's dark-on-light text. Cards keep their (near-)solid theme
 * surfaces either way; the picture mostly breathes through the page
 * background and the gaps between cards.
 *
 * The Coil cache keys carry the file's mtime: replacing the wallpaper
 * reuses the same private path, and without the mtime the old bitmap
 * would be served from cache forever.
 */
@Composable
fun WallpaperBackground(file: File?, themeId: Int = -1, isLight: Boolean, blurLevel: Int = 2) {
    val context = androidx.compose.ui.platform.LocalContext.current
    // v0.15.28: with no custom wallpaper the layer follows the
    // theme — the bundled art is materialized into the cache dir
    // once, then flows through the exact same blur/scrim pipeline.
    // A custom pick always wins; clearing it returns to the theme.
    var themeFile by remember(themeId) {
        mutableStateOf(if (file == null) Wallpaper.themeFileCached(context, themeId) else null)
    }
    LaunchedEffect(file, themeId) {
        if (file == null && themeFile == null) {
            themeFile = withContext(Dispatchers.IO) {
                Wallpaper.materializeTheme(context, themeId)
            }
        }
    }
    val effective = file ?: themeFile
    if (effective == null) return
    val bundled = file == null
    // v0.14.5: 雾化 — blur sits UNDER the scrim below. Two paths
    // aimed at the same visual result: API 31+ blurs the live
    // image with Modifier.blur; older versions swap in a
    // pre-blurred cache copy (generated once per wallpaper+level
    // on IO; the original shows until it is ready).
    val radiusDp = Wallpaper.blurRadiusDp(blurLevel)
    val liveBlur = radiusDp > 0f && Build.VERSION.SDK_INT >= Build.VERSION_CODES.S
    var preBlurred by remember(effective, blurLevel) {
        mutableStateOf(
            if (radiusDp > 0f && !liveBlur) Wallpaper.blurredCache(context, effective, blurLevel)
            else null
        )
    }
    LaunchedEffect(effective, blurLevel) {
        if (radiusDp > 0f && !liveBlur && preBlurred == null) {
            preBlurred = withContext(Dispatchers.IO) {
                Wallpaper.makeBlurred(context, effective, blurLevel)
            }
        }
    }
    val shown = if (radiusDp > 0f && !liveBlur) preBlurred ?: effective else effective
    Box(Modifier.fillMaxSize()) {
        AsyncImage(
            model = ImageRequest.Builder(context)
                .data(shown)
                .memoryCacheKey("${shown.absolutePath}:${shown.lastModified()}")
                .diskCacheKey("${shown.absolutePath}:${shown.lastModified()}")
                .build(),
            contentDescription = null,
            contentScale = ContentScale.Crop,
            modifier = Modifier.fillMaxSize().then(
                if (liveBlur) Modifier.blur(radiusDp.dp) else Modifier
            )
        )
        // TV 版背景层重构（0.1.3-tv，用户反馈「主题看不见」）：
        // 清晰原图（模糊默认关，见 Prefs）＋渐变压暗——顶部标题区
        // 与底部货架区压得住字（黑罩 0.68/0.58，亮天空上白字实算
        // ≥4.5:1），中段 0.48 让小极与海面透出来。不重模糊。
        if (com.haodaer.cinema.core.Prefs.isTv && bundled) {
            Box(
                Modifier.fillMaxSize().background(
                    androidx.compose.ui.graphics.Brush.verticalGradient(
                        if (isLight) listOf(
                            Color(0xFFF6F7F9).copy(alpha = 0.72f),
                            Color(0xFFF6F7F9).copy(alpha = 0.52f),
                            Color(0xFFF6F7F9).copy(alpha = 0.66f)
                        ) else listOf(
                            Color.Black.copy(alpha = 0.68f),
                            Color.Black.copy(alpha = 0.48f),
                            Color.Black.copy(alpha = 0.58f)
                        )
                    )
                )
            )
        } else {
            Box(
                Modifier.fillMaxSize().background(
                    // v0.15.28: bundled theme art was composed with a
                    // calm lower half for exactly this job, so it gets a
                    // lighter veil than a user's own photo — heavy
                    // veiling would crush the art (and grey out the
                    // light 小极·银白 palette under its wash).
                    if (isLight) Color(0xFFF6F7F9).copy(alpha = if (bundled) 0.65f else 0.80f)
                    else Color.Black.copy(alpha = if (bundled) 0.40f else 0.55f)
                )
            )
        }
    }
}

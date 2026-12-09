package com.haodaer.cinema
import com.haodaer.cinema.core.Prefs

import androidx.compose.material3.ColorScheme
import androidx.compose.material3.darkColorScheme
import androidx.compose.material3.lightColorScheme
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.toArgb

/**
 * UI themes. Seven full Material3 ColorSchemes — the 「小极」 mascot
 * colour set — switched at the MaterialTheme layer only: screens read
 * roles (primary / surface / onSurface / surfaceVariant /
 * onSurfaceVariant / error) from the theme, never raw constants, so
 * every screen follows automatically.
 *
 * Each theme carries a FULL palette in its own hue: the background
 * base is tinted in the theme colour, surfaces/cards layer in the
 * same hue family, and the mascot art (avatar + wallpaper) recolors
 * to match — coat, shoes and hair-tip gradient in the theme colour.
 * Exceptions stay literal: 小极·纯黑 keeps a true #000 AMOLED
 * background, 小极·银白 keeps the full light palette.
 *
 * Theme IDs are stable slots 0–6. The 1.0 open-source release
 * replaced the previous character-named roster with this colour set;
 * a one-time remap in Prefs.themeId() carries a saved pre-1.0
 * selection over to the slot holding the same colour family, so an
 * existing user's pick survives the rename/repalette.
 *
 * [primaryArgb] is the same primary as a plain ARGB int so the
 * View-based PlayerActivity can tint its active-state chips with the
 * theme accent without pulling Compose into the player.
 */
data class CinemaThemeDef(
    val id: Int,
    val name: String,
    val scheme: ColorScheme,
    val dot: Color,
    val primaryArgb: Int,
    /** True only for the light palette （小极·银白） — the wallpaper
     * veil flips to a light wash under it instead of a black scrim. */
    val isLight: Boolean = false
) {
    /** The foreground colour this theme designs to sit ON its primary —
     * used by the View-side player for active chips (flat style:
     * solid theme-colour fill + its own onPrimary text). */
    val onPrimaryArgb: Int get() = scheme.onPrimary.toArgb()
}

object CinemaThemes {
    val all: List<CinemaThemeDef> = listOf(
        // 0 — 小极·原色 (default): teal-green, the mascot's own colours;
        // green-black base, emerald accent.
        CinemaThemeDef(
            0, "小极·原色",
            darkColorScheme(
                primary = Color(0xFF2FBF8F), onPrimary = Color(0xFF06231A),
                secondary = Color(0xFF6FD3AE), onSecondary = Color(0xFF0A241B),
                background = Color(0xFF07120D), onBackground = Color(0xFFEDF5F0),
                surface = Color(0xFF11231A), onSurface = Color(0xFFEDF5F0),
                surfaceVariant = Color(0xFF1B3327), onSurfaceVariant = Color(0xFF92B3A1),
                error = Color(0xFFE57373), onError = Color(0xFF2B0A0A)
            ),
            Color(0xFF2FBF8F), 0xFF2FBF8F.toInt()
        ),
        // 1 — 小极·天蓝: blue-black base, sky-blue accent.
        CinemaThemeDef(
            1, "小极·天蓝",
            darkColorScheme(
                primary = Color(0xFF4C9AFF), onPrimary = Color(0xFFFFFFFF),
                secondary = Color(0xFF7FB2F0), onSecondary = Color(0xFF0A1626),
                background = Color(0xFF0A1120), onBackground = Color(0xFFF2F4F7),
                surface = Color(0xFF131E33), onSurface = Color(0xFFF2F4F7),
                surfaceVariant = Color(0xFF1E2C49), onSurfaceVariant = Color(0xFF96A7C6),
                error = Color(0xFFE57373), onError = Color(0xFF2B0A0A)
            ),
            Color(0xFF4C9AFF), 0xFF4C9AFF.toInt()
        ),
        // 2 — 小极·金黄: warm brown-black base, gold accent.
        CinemaThemeDef(
            2, "小极·金黄",
            darkColorScheme(
                primary = Color(0xFFF0B64C), onPrimary = Color(0xFF2A1D02),
                secondary = Color(0xFFFFCE7A), onSecondary = Color(0xFF2A1D02),
                background = Color(0xFF150F05), onBackground = Color(0xFFF7F1E3),
                surface = Color(0xFF251A0B), onSurface = Color(0xFFF7F1E3),
                surfaceVariant = Color(0xFF372812), onSurfaceVariant = Color(0xFFB5A88B),
                error = Color(0xFFE57373), onError = Color(0xFF2B0A0A)
            ),
            Color(0xFFF0B64C), 0xFFF0B64C.toInt()
        ),
        // 3 — 小极·正红: red-black base, vermilion accent.
        CinemaThemeDef(
            3, "小极·正红",
            darkColorScheme(
                primary = Color(0xFFE5484D), onPrimary = Color(0xFFFFFFFF),
                secondary = Color(0xFFFF7A72), onSecondary = Color(0xFF2E0B0A),
                background = Color(0xFF160709), onBackground = Color(0xFFF8EFEF),
                surface = Color(0xFF271014), onSurface = Color(0xFFF8EFEF),
                surfaceVariant = Color(0xFF3A1A1F), onSurfaceVariant = Color(0xFFBE9AA0),
                error = Color(0xFFFF8A80), onError = Color(0xFF2B0A0A)
            ),
            Color(0xFFE5484D), 0xFFE5484D.toInt()
        ),
        // 4 — 小极·粉红: pink-black (plum) base, bright pink accent.
        CinemaThemeDef(
            4, "小极·粉红",
            darkColorScheme(
                primary = Color(0xFFFF87B0), onPrimary = Color(0xFF2E0A1B),
                secondary = Color(0xFFFFB3CC), onSecondary = Color(0xFF33101F),
                background = Color(0xFF170810), onBackground = Color(0xFFFBEEF3),
                surface = Color(0xFF291019), onSurface = Color(0xFFFBEEF3),
                surfaceVariant = Color(0xFF3D1C2A), onSurfaceVariant = Color(0xFFC7A3B2),
                error = Color(0xFFE57373), onError = Color(0xFF2B0A0A)
            ),
            Color(0xFFFF87B0), 0xFFFF87B0.toInt()
        ),
        // 5 — 小极·银白: light background, dark text; primaries
        // darkened so text and controls keep AA contrast on white
        // (not a naive inversion).
        CinemaThemeDef(
            5, "小极·银白",
            lightColorScheme(
                primary = Color(0xFF1668C4), onPrimary = Color(0xFFFFFFFF),
                secondary = Color(0xFF4C9AFF), onSecondary = Color(0xFFFFFFFF),
                background = Color(0xFFF6F7F9), onBackground = Color(0xFF14181D),
                surface = Color(0xFFFFFFFF), onSurface = Color(0xFF14181D),
                surfaceVariant = Color(0xFFE3E7ED), onSurfaceVariant = Color(0xFF5B6470),
                error = Color(0xFFC62828), onError = Color(0xFFFFFFFF)
            ),
            Color(0xFF1668C4), 0xFF1668C4.toInt(),
            isLight = true
        ),
        // 6 — 小极·纯黑: AMOLED true-black background, grey-white
        // accents (battery saver). The mid-grey primary keeps
        // selected setting-chip labels readable: the labels are drawn
        // in onSurface (near-white), so a near-white primary would
        // render them white-on-white; onPrimary is white to match.
        // Surfaces sit one visible step above the #000 background so
        // cards don't melt into it in a dim room.
        CinemaThemeDef(
            6, "小极·纯黑",
            darkColorScheme(
                primary = Color(0xFF6E6E6E), onPrimary = Color(0xFFFFFFFF),
                secondary = Color(0xFFBDBDBD), onSecondary = Color(0xFF000000),
                background = Color(0xFF000000), onBackground = Color(0xFFF2F2F2),
                surface = Color(0xFF141414), onSurface = Color(0xFFF2F2F2),
                surfaceVariant = Color(0xFF232323), onSurfaceVariant = Color(0xFF9E9E9E),
                error = Color(0xFFE57373), onError = Color(0xFF2B0A0A)
            ),
            Color(0xFF6E6E6E), 0xFF6E6E6E.toInt()
        )
    )

    fun byId(id: Int): CinemaThemeDef = all.firstOrNull { it.id == id } ?: all[0]

    /** The theme picker's avatar per theme — the mascot recoloured
     * into the theme colour. Asset paths under theme_avatars/. */
    fun avatarAsset(id: Int): String? = when (id) {
        0 -> "theme_avatars/xiaoji-yuanse.webp"    // 小极·原色
        1 -> "theme_avatars/xiaoji-tianlan.webp"   // 小极·天蓝
        2 -> "theme_avatars/xiaoji-jinhuang.webp"  // 小极·金黄
        3 -> "theme_avatars/xiaoji-zhenghong.webp" // 小极·正红
        4 -> "theme_avatars/xiaoji-fenhong.webp"   // 小极·粉红
        5 -> "theme_avatars/xiaoji-yinbai.webp"    // 小极·银白
        6 -> "theme_avatars/xiaoji-chunhei.webp"   // 小极·纯黑
        else -> null
    }

    /** The theme's bundled wallpaper — same colour set and naming
     * as the avatars, portrait art composed with a calm lower half
     * for UI legibility. Shown behind the main tab pages ONLY while
     * the user has no custom wallpaper of their own; a custom pick
     * always wins and clearing it returns to following the theme. */
    fun wallpaperAsset(id: Int): String? = when (id) {
        0 -> "theme_wallpapers/xiaoji-yuanse.webp"
        1 -> "theme_wallpapers/xiaoji-tianlan.webp"
        2 -> "theme_wallpapers/xiaoji-jinhuang.webp"
        3 -> "theme_wallpapers/xiaoji-zhenghong.webp"
        4 -> "theme_wallpapers/xiaoji-fenhong.webp"
        5 -> "theme_wallpapers/xiaoji-yinbai.webp"
        6 -> "theme_wallpapers/xiaoji-chunhei.webp"
        else -> null
    }
}

// ---------------------------------------------------------------------
// Themed loading spinner for the View-based player pages — the
// current theme's avatar, circle-cropped and slowly rotating in the
// middle of the 「正在打开…」 overlay. Shared by all three player
// activities so the loading face is identical across kernels.
// ---------------------------------------------------------------------

/** The current theme's avatar as a circle-cropped bitmap; null
 * when the asset can't be decoded (callers fall back silently). */
fun themedAvatarBitmap(context: android.content.Context): android.graphics.Bitmap? {
    val asset = CinemaThemes.avatarAsset(Prefs.themeId(context)) ?: return null
    return try {
        val raw = context.assets.open(asset).use {
            android.graphics.BitmapFactory.decodeStream(it)
        } ?: return null
        val size = minOf(raw.width, raw.height)
        val out = android.graphics.Bitmap.createBitmap(
            size, size, android.graphics.Bitmap.Config.ARGB_8888
        )
        val canvas = android.graphics.Canvas(out)
        val paint = android.graphics.Paint(android.graphics.Paint.ANTI_ALIAS_FLAG)
        paint.shader = android.graphics.BitmapShader(
            raw,
            android.graphics.Shader.TileMode.CLAMP,
            android.graphics.Shader.TileMode.CLAMP
        )
        canvas.drawCircle(size / 2f, size / 2f, size / 2f, paint)
        out
    } catch (_: Exception) {
        null
    }
}

/** A 64dp spinning avatar for a loading overlay; null when the
 * avatar can't be decoded — callers substitute the stock
 * ProgressBar. The rotation runs for the view's lifetime; the
 * overlay's GONE state stops it rendering. */
fun themedLoadingSpinner(context: android.content.Context): android.widget.ImageView? {
    val bmp = themedAvatarBitmap(context) ?: return null
    val iv = android.widget.ImageView(context)
    iv.setImageBitmap(bmp)
    val size = (64 * context.resources.displayMetrics.density).toInt()
    iv.layoutParams = android.widget.LinearLayout.LayoutParams(size, size)
    val spin = android.view.animation.RotateAnimation(
        0f, 360f,
        android.view.animation.Animation.RELATIVE_TO_SELF, 0.5f,
        android.view.animation.Animation.RELATIVE_TO_SELF, 0.5f
    )
    spin.duration = 2000
    spin.repeatCount = android.view.animation.Animation.INFINITE
    spin.interpolator = android.view.animation.LinearInterpolator()
    iv.startAnimation(spin)
    return iv
}

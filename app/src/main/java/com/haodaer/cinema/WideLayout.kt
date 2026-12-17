package com.haodaer.cinema

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.layout.wrapContentWidth
import androidx.compose.foundation.lazy.grid.GridCells
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.runtime.Composable
import androidx.compose.runtime.compositionLocalOf
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import com.haodaer.cinema.core.Prefs

/**
 * The wide-layout kit behind 平板模式 (tablet mode).
 *
 * v0.16.7: the mode is a MANUAL switch (Prefs.tabletMode,
 * flipped on the Mine page) — user ruling 2026-12-10: a button,
 * NOT window-size auto-detection. CinemaRoot reads the pref
 * into shell state and provides it through [LocalTabletMode];
 * flag off = the pre-0.16.7 phone layout on the exact original
 * code paths.
 *
 * v0.16.8: the wide layout is ONE layout that stretches
 * continuously with the window width (user ruling 2026-12-10:
 * 「平板模式就是自适应，横屏布局」— TVBox's landscape shape is
 * the reference). v0.16.7's fixed widths (rail 84 / settings
 * nav 208 / detail rail 400) squeezed the content into a
 * vertical strip on a portrait phone (field screenshot). Now
 * every width below is a FUNCTION of the available width; the
 * [WideForm] breakpoints only flip STRUCTURE (side rail vs top
 * strip, dual pane vs single column), never a separate skin:
 *
 *  - STACKED (< 600dp of content width): tablet mode stays ON
 *    but single-column — nav becomes a horizontal strip on top,
 *    settings categories a horizontal chip strip, detail takes
 *    its single column. Nothing may squeeze into a strip.
 *  - COMPACT (600–999dp; a landscape phone, a portrait
 *    tablet): dual panes with narrowed rails (icon-only nav
 *    rail, 156dp settings nav).
 *  - FULL (>= 1000dp; a landscape tablet): the v0.16.7 shape —
 *    labelled 84dp rail, 208dp settings nav, wide detail rail.
 *
 * CinemaRoot computes the shell form from the configuration
 * and provides [LocalWideForm]; pages that sit inside a
 * narrower box (detail, settings) re-derive their own form
 * from their measured width via [wideForm], so the rail's own
 * width is accounted for. Rotation re-provides and re-lays
 * out immediately (configuration is Compose state).
 *
 * The pieces here are the shared skeletons the future TV build
 * reuses (research: tablet-adaptation-research-2026-12-10.md):
 * PosterGrid cells, WideContent, DetailPane, SettingsPane. TV
 * adds its focus layer on top; the skeletons do not change.
 */
val LocalTabletMode = compositionLocalOf { false }

/** Structural form of the wide layout at a given width. */
enum class WideForm { STACKED, COMPACT, FULL }

val LocalWideForm = compositionLocalOf { WideForm.STACKED }

/**
 * The form for [widthDp] of AVAILABLE content width. With the
 * tablet switch off the answer is always STACKED (callers gate
 * on the switch first; this keeps a stray call harmless).
 */
fun wideForm(tablet: Boolean, widthDp: Int): WideForm = when {
    !tablet -> WideForm.STACKED
    widthDp < 600 -> WideForm.STACKED
    widthDp < 1000 -> WideForm.COMPACT
    else -> WideForm.FULL
}

/** Shell nav rail width (0 in STACKED — the top strip serves). */
fun navRailWidth(form: WideForm): Dp = when (form) {
    // TV 轨 84dp：图标下恒带文字标签（用户反馈纯图标看不懂）。
    WideForm.FULL -> 84.dp
    WideForm.COMPACT -> if (Prefs.isTv) 84.dp else 60.dp
    WideForm.STACKED -> 0.dp
}

/** Settings category rail width (0 in STACKED — chip strip). */
fun settingsNavWidth(form: WideForm): Dp = when (form) {
    WideForm.FULL -> 208.dp
    WideForm.COMPACT -> 156.dp
    WideForm.STACKED -> 0.dp
}

/**
 * Detail info-rail width: a continuous function of the width
 * actually available to the page — about a third, clamped to
 * the sane band. At the clamp's top end this reproduces the
 * v0.16.7 fixed 400dp on a full tablet.
 */
fun detailRailWidth(available: Dp): Dp =
    (available * 0.34f).coerceIn(280.dp, 400.dp)

/** Reading-column cap for the text pages, per form. */
fun contentCap(form: WideForm): Dp = when (form) {
    // TV 文字页栏宽 960dp（1280 画布下不显空，单行仍可读）。
    WideForm.FULL -> if (Prefs.isTv) 960.dp else 840.dp
    WideForm.COMPACT -> 680.dp
    WideForm.STACKED -> 840.dp // >= any stacked width: fills, like the phone
}

/**
 * PosterGrid cells: phone = the historical fixed 3 columns;
 * tablet = adaptive columns whose minimum poster width steps
 * down as the form narrows — the column COUNT is a continuous
 * function of the width either way, posters keep a phone-like
 * size and the wall gains columns instead of giant cards.
 */
fun posterGridCells(tablet: Boolean, form: WideForm = WideForm.FULL): GridCells =
    if (!tablet) GridCells.Fixed(3)
    else GridCells.Adaptive(
        minSize = when {
            // TV 海报格 100dp：1280 画布约 10 列，一屏多露两列。
            Prefs.isTv -> 100.dp
            form == WideForm.FULL -> 118.dp
            form == WideForm.COMPACT -> 108.dp
            else -> 100.dp
        }
    )

/**
 * WideContent: caps a page's content width and centres it in
 * tablet mode (cap from [contentCap]); a straight pass-through
 * in phone mode.
 */
@Composable
fun WideContent(
    tablet: Boolean,
    form: WideForm = WideForm.FULL,
    content: @Composable () -> Unit
) {
    if (!tablet) {
        content()
    } else {
        Box(Modifier.fillMaxSize(), contentAlignment = Alignment.TopCenter) {
            Box(Modifier.widthIn(max = contentCap(form)).fillMaxSize()) { content() }
        }
    }
}

/**
 * Modifier form of [WideContent] for pages whose root is a single
 * fillMaxSize column: centres and caps that column in tablet
 * mode, plain fillMaxSize in phone mode. Apply BEFORE the page's
 * own padding/background chain.
 */
fun Modifier.wideContentMax(tablet: Boolean, form: WideForm = WideForm.FULL): Modifier =
    if (!tablet) this.fillMaxSize()
    else this.fillMaxSize()
        .wrapContentWidth(Alignment.CenterHorizontally)
        .widthIn(max = contentCap(form))

/**
 * DetailPane: the detail page's dual-pane skeleton — an info
 * rail on the left (own vertical scroll, for poster / title /
 * actions) and the scrolling content slot on the right. The
 * rail's width is the caller's [detailRailWidth] result. The
 * TV detail page reuses this skeleton over its full-screen
 * backdrop.
 */
@Composable
fun DetailPane(railWidth: Dp, left: @Composable () -> Unit, right: @Composable () -> Unit) {
    Row(Modifier.fillMaxSize()) {
        Column(
            Modifier.width(railWidth).fillMaxHeight()
                .padding(end = 20.dp)
                .verticalScroll(rememberScrollState())
        ) { left() }
        Box(Modifier.weight(1f).fillMaxHeight()) { right() }
    }
}

/**
 * SettingsPane: the settings shell — a category rail slot on the
 * left and the content slot on the right. The TV settings page
 * reuses this skeleton with its own (smaller) category list.
 */
@Composable
fun SettingsPane(nav: @Composable () -> Unit, content: @Composable () -> Unit) {
    Row(Modifier.fillMaxSize()) {
        nav()
        Box(Modifier.weight(1f).fillMaxHeight()) { content() }
    }
}

/** 页面左右安全边距：TV 40dp（1280 画布的 3.1%），手机/平板 20dp。 */
fun pageSidePadding(): Dp = if (Prefs.isTv) 40.dp else 20.dp

package com.haodaer.cinema
import com.haodaer.cinema.core.PureText
import com.haodaer.cinema.core.DiagLog
import com.haodaer.cinema.core.VideoItem
import com.haodaer.cinema.core.Kind

import android.widget.Toast
import android.net.Uri
import androidx.compose.animation.Crossfade
import androidx.compose.animation.core.tween
import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.lazy.grid.GridCells
import androidx.compose.foundation.lazy.grid.GridItemSpan
import androidx.compose.foundation.lazy.grid.LazyVerticalGrid
import androidx.compose.foundation.lazy.grid.items
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Bookmark
import androidx.compose.material.icons.filled.Check
import androidx.compose.material.icons.filled.Delete
import androidx.compose.material.icons.filled.PlayArrow
import androidx.compose.material.icons.filled.Search
import androidx.compose.material.icons.filled.Star
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.blur
import androidx.compose.ui.draw.clip
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.platform.LocalLifecycleOwner
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.repeatOnLifecycle
import coil.compose.AsyncImage
import coil.request.ImageRequest
import java.io.File
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlin.math.roundToInt

// ============================================================================
// v0.11 — Kodi-style library layer: detail pages, watched/favorite state,
// full-library search, filters and sorting.
// ============================================================================

/** What the detail page is showing: one movie, or one whole show. */
sealed interface DetailTarget {
    data class Movie(val item: VideoItem) : DetailTarget
    data class Show(val showName: String, val sourceId: String) : DetailTarget
}

/** A show aggregated from its episodes (S/E order), Kodi-style. */
data class ShowGroup(val name: String, val sourceId: String, val episodes: List<VideoItem>) {
    val rep: VideoItem get() = episodes.first()
    val key: String get() = ItemState.showKey(sourceId, name)
}

fun groupShows(episodes: List<VideoItem>): List<ShowGroup> =
    episodes.groupBy { (it.showName ?: "剧集") to it.sourceId }
        .map { (k, eps) ->
            ShowGroup(
                k.first, k.second,
                eps.sortedWith(PlayQueue.EPISODE_ORDER)
            )
        }

/** Effective watched flag for one item (manual override > 90% rule). */
fun watchedOf(
    item: VideoItem,
    watchedOv: Map<String, Boolean>,
    progressAll: Map<String, ProgressEntity>
): Boolean = ItemState.isWatched(watchedOv[ItemState.key(item)], progressAll[item.uri])

fun showWatched(
    show: ShowGroup,
    watchedOv: Map<String, Boolean>,
    progressAll: Map<String, ProgressEntity>
): Boolean = show.episodes.isNotEmpty() && show.episodes.all { watchedOf(it, watchedOv, progressAll) }

// Filter segment values (Kodi: All / Unwatched / Watched — here All / 未看 / 收藏）.
const val FILTER_ALL = 0
const val FILTER_UNWATCHED = 1
const val FILTER_FAVORITES = 2
const val FILTER_RATED = 3 // v0.12: only items with a local user rating

// Sort modes.
const val SORT_RECENT = 0
const val SORT_TITLE = 1
const val SORT_YEAR = 2
const val SORT_RATING = 3
const val SORT_MY_RATING = 4 // v0.12: local user rating (per-episode max for shows)
// v0.14.4: Kodi-style completion — file size, duration, file time.
// Size is collected by the scanner walks; duration comes from real
// retriever probes only (DurationCache); file time is the item mtime
// the walks already carry. Missing values sink in EVERY direction.
const val SORT_SIZE = 5
const val SORT_DURATION = 6
const val SORT_FILETIME = 7
val SORT_LABELS = listOf("最近添加", "片名", "年份", "评分", "我的评分", "文件大小", "时长", "文件时间")

/** Direction a key starts in when first picked: titles ascend,
 * everything else starts descending (newest / biggest / longest /
 * highest first). Picking the current key again flips it. */
fun sortDefaultAscending(sort: Int): Boolean = sort == SORT_TITLE

fun filterMovies(
    list: List<VideoItem>, filter: Int,
    favorites: Set<String>, watchedOv: Map<String, Boolean>,
    progressAll: Map<String, ProgressEntity>,
    ratings: Map<String, Int> = emptyMap()
): List<VideoItem> = when (filter) {
    FILTER_UNWATCHED -> list.filter { !watchedOf(it, watchedOv, progressAll) }
    FILTER_FAVORITES -> list.filter { ItemState.key(it) in favorites }
    FILTER_RATED -> list.filter { (ratings[ItemState.key(it)] ?: 0) > 0 }
    else -> list
}

fun filterShows(
    list: List<ShowGroup>, filter: Int,
    favorites: Set<String>, watchedOv: Map<String, Boolean>,
    progressAll: Map<String, ProgressEntity>,
    ratings: Map<String, Int> = emptyMap()
): List<ShowGroup> = when (filter) {
    FILTER_UNWATCHED -> list.filter { s -> s.episodes.any { !watchedOf(it, watchedOv, progressAll) } }
    FILTER_FAVORITES -> list.filter { it.key in favorites }
    FILTER_RATED -> list.filter { s -> s.episodes.any { (ratings[ItemState.key(it)] ?: 0) > 0 } }
    else -> list
}

/** Sortable value for one movie; null = no data (always sinks,
 * whichever direction is active — v0.14.4 rule). */
private fun movieSortValue(
    context: android.content.Context, item: VideoItem, sort: Int,
    ratings: Map<String, Int>, durations: Map<String, Long>
): Double? = when (sort) {
    SORT_YEAR -> yearOf(item.title)?.toIntOrNull()?.toDouble()
    SORT_RATING -> Meta.cachedRating(context, item)
    SORT_MY_RATING -> (ratings[ItemState.key(item)] ?: 0).takeIf { it > 0 }?.toDouble()
    SORT_SIZE -> item.sizeBytes.takeIf { it > 0 }?.toDouble()
    SORT_DURATION -> durations[item.uri]?.takeIf { it > 0 }?.toDouble()
    else -> item.modified.takeIf { it > 0 }?.toDouble() // RECENT + FILETIME
}

/** Sortable value for one show. Size/duration are TOTALS and count
 * as present only when EVERY episode has data (a partial sum would
 * be a fabricated total); ratings take the best episode, as before. */
private fun showSortValue(
    context: android.content.Context, s: ShowGroup, sort: Int,
    ratings: Map<String, Int>, durations: Map<String, Long>
): Double? = when (sort) {
    SORT_YEAR -> yearOf(s.rep.title)?.toIntOrNull()?.toDouble()
    SORT_RATING -> Meta.cachedRating(context, s.rep)
    SORT_MY_RATING -> s.episodes.maxOfOrNull { ratings[ItemState.key(it)] ?: 0 }
        ?.takeIf { it > 0 }?.toDouble()
    SORT_SIZE ->
        if (s.episodes.isNotEmpty() && s.episodes.all { it.sizeBytes > 0 })
            s.episodes.sumOf { it.sizeBytes }.toDouble() else null
    SORT_DURATION ->
        if (s.episodes.isNotEmpty() && s.episodes.all { (durations[it.uri] ?: 0L) > 0L })
            s.episodes.sumOf { durations[it.uri] ?: 0L }.toDouble() else null
    else -> s.episodes.maxOfOrNull { it.modified }?.takeIf { it > 0 }?.toDouble()
}

fun sortMovies(
    context: android.content.Context, list: List<VideoItem>, sort: Int,
    ratings: Map<String, Int> = emptyMap(),
    durations: Map<String, Long> = emptyMap(),
    ascending: Boolean = false
): List<VideoItem> {
    if (sort == SORT_TITLE) {
        return if (ascending) list.sortedBy { it.title }
        else list.sortedByDescending { it.title }
    }
    // E1: sort values (rating sort reads meta cache files) are
    // precomputed once per item; the comparator only reads the map
    // instead of doing O(n log n) file IO on the main thread.
    val values = list.map { movieSortValue(context, it, sort, ratings, durations) }
    return list.indices.sortedWith { ia, ib ->
        val a = list[ia]; val b = list[ib]
        val ka = values[ia]
        val kb = values[ib]
        when {
            ka == null && kb == null -> a.title.compareTo(b.title)
            ka == null -> 1
            kb == null -> -1
            ka != kb -> if (ascending) ka.compareTo(kb) else kb.compareTo(ka)
            else -> a.title.compareTo(b.title)
        }
    }.map { list[it] }
}

fun sortShows(
    context: android.content.Context, list: List<ShowGroup>, sort: Int,
    ratings: Map<String, Int> = emptyMap(),
    durations: Map<String, Long> = emptyMap(),
    ascending: Boolean = false
): List<ShowGroup> {
    if (sort == SORT_TITLE) {
        return if (ascending) list.sortedBy { it.name }
        else list.sortedByDescending { it.name }
    }
    val values = list.map { showSortValue(context, it, sort, ratings, durations) }
    return list.indices.sortedWith { ia, ib ->
        val a = list[ia]; val b = list[ib]
        val ka = values[ia]
        val kb = values[ib]
        when {
            ka == null && kb == null -> a.name.compareTo(b.name)
            ka == null -> 1
            kb == null -> -1
            ka != kb -> if (ascending) ka.compareTo(kb) else kb.compareTo(ka)
            else -> a.name.compareTo(b.name)
        }
    }.map { list[it] }
}

// ---------- shared UI pieces ----------

/** 全部 / 未看 / 收藏 filter segment, in the app's flat stadium style. */
@Composable
fun FilterSegment(selected: Int, onSelect: (Int) -> Unit) {
    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        listOf("全部", "未看", "收藏", "已评分").forEachIndexed { idx, label ->
            val active = selected == idx
            Box(
                Modifier.tvFocusRing(RoundedCornerShape(50)).clip(RoundedCornerShape(50))
                    .background(if (active) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.surfaceVariant)
                    .clickable { onSelect(idx) }
                    .padding(horizontal = 14.dp, vertical = 7.dp)
            ) {
                Text(
                    label,
                    color = if (active) MaterialTheme.colorScheme.onPrimary else MaterialTheme.colorScheme.onSurfaceVariant,
                    fontSize = 13.sp
                )
            }
        }
    }
}

/**
 * v0.14 (D): the detail page's kind-override row. Shows the manual
 * override state （自动 = follow source kind + heuristics) and sets /
 * clears it for the whole target (a show = all its episodes). The
 * override lives in kind_overrides.json, so rescans never wash it.
 */
@Composable
fun KindOverrideRow(current: SourceKind?, onSet: (SourceKind?) -> Unit) {
    Column {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Text("归属", color = MaterialTheme.colorScheme.onSurface, fontSize = 14.sp, fontWeight = FontWeight.Bold)
            Spacer(Modifier.width(12.dp))
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                listOf<Triple<String, SourceKind?, Boolean>>(
                    Triple("自动", null, current == null),
                    Triple("剧集", SourceKind.SHOW, current == SourceKind.SHOW),
                    Triple("电影", SourceKind.MOVIE, current == SourceKind.MOVIE)
                ).forEach { (label, kind, active) ->
                    Box(
                        Modifier.clip(RoundedCornerShape(50))
                            .background(if (active) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.surfaceVariant)
                            .clickable { onSet(kind) }
                            .padding(horizontal = 14.dp, vertical = 7.dp)
                    ) {
                        Text(
                            label,
                            color = if (active) MaterialTheme.colorScheme.onPrimary else MaterialTheme.colorScheme.onSurfaceVariant,
                            fontSize = 13.sp
                        )
                    }
                }
            }
        }
        Spacer(Modifier.height(4.dp))
        Text(
            if (current == null) "当前跟随媒体源归属与自动判断"
            else "已手动指定，重新扫描不会改变",
            color = MaterialTheme.colorScheme.onSurfaceVariant, fontSize = 11.sp
        )
    }
}

/**
 * Sort dropdown （排序：时长 ↓ ▾). v0.14.4: the button and the menu
 * both show the direction arrow on the current key; picking the
 * current key again flips direction (the screens own that logic —
 * this button just reports the pick). ↑ = ascending, ↓ = descending.
 */
@Composable
fun SortMenuButton(sort: Int, ascending: Boolean, onPick: (Int) -> Unit) {
    var expanded by remember { mutableStateOf(false) }
    val cur = sort.coerceIn(0, SORT_LABELS.lastIndex)
    val arrow = if (ascending) "↑" else "↓"
    Box {
        TextButton(onClick = { expanded = true }) {
            Text(
                "排序：${SORT_LABELS[cur]} $arrow ▾",
                color = MaterialTheme.colorScheme.primary, fontSize = 13.sp
            )
        }
        DropdownMenu(expanded = expanded, onDismissRequest = { expanded = false }) {
            SORT_LABELS.forEachIndexed { idx, label ->
                DropdownMenuItem(
                    text = {
                        Text(
                            if (idx == cur) "$label $arrow" else label,
                            color = if (idx == cur) MaterialTheme.colorScheme.primary
                            else MaterialTheme.colorScheme.onSurface
                        )
                    },
                    onClick = { onPick(idx); expanded = false }
                )
            }
            DropdownMenuItem(
                text = {
                    Text(
                        "再点一次当前排序 = 切换升序 / 降序",
                        color = MaterialTheme.colorScheme.onSurfaceVariant, fontSize = 12.sp
                    )
                },
                onClick = { expanded = false },
                enabled = false
            )
        }
    }
}

/**
 * Poster card with watched/favorite badges (v0.11): watched dims the
 * poster and stamps a check badge; favorites get a star badge. Tap and
 * long-press are separate (detail vs. direct play) — the grids wire them.
 */
@OptIn(ExperimentalFoundationApi::class)
@Composable
fun BadgedPoster(
    item: VideoItem,
    sources: List<MediaSource>,
    watched: Boolean,
    favorite: Boolean,
    title: String,
    sub: String?,
    onClick: () -> Unit,
    onLongClick: () -> Unit,
    modifier: Modifier = Modifier,
    myRating: Int = 0 // v0.12: local user rating 1–5 (shows: best episode), 0 = unrated
) {
    Column(modifier.tvFocusRing(RoundedCornerShape(16.dp)).combinedClickable(onClick = onClick, onLongClick = onLongClick)) {
        Box(Modifier.fillMaxWidth().aspectRatio(2f / 3f).clip(RoundedCornerShape(16.dp))) {
            PosterImage(item, sources, Modifier.fillMaxSize())
            if (watched) {
                Box(Modifier.fillMaxSize().background(Color.Black.copy(alpha = 0.45f)))
                Box(
                    Modifier.align(Alignment.BottomEnd).padding(6.dp).size(20.dp)
                        .clip(CircleShape).background(MaterialTheme.colorScheme.primary),
                    contentAlignment = Alignment.Center
                ) {
                    Icon(Icons.Filled.Check, contentDescription = "已看", tint = MaterialTheme.colorScheme.onPrimary, modifier = Modifier.size(13.dp))
                }
            }
            if (favorite) {
                Box(
                    Modifier.align(Alignment.TopEnd).padding(6.dp).size(20.dp)
                        .clip(CircleShape).background(MaterialTheme.colorScheme.surface.copy(alpha = 0.92f)),
                    contentAlignment = Alignment.Center
                ) {
                    Icon(Icons.Filled.Star, contentDescription = "收藏", tint = MaterialTheme.colorScheme.primary, modifier = Modifier.size(13.dp))
                }
            }
            if (myRating > 0) {
                // BottomStart: the one corner the watched (BottomEnd) and
                // favorite (TopEnd) badges leave free.
                Box(
                    Modifier.align(Alignment.BottomStart).padding(6.dp)
                        .clip(RoundedCornerShape(50))
                        .background(MaterialTheme.colorScheme.surface.copy(alpha = 0.92f))
                        .padding(horizontal = 7.dp, vertical = 3.dp)
                ) {
                    Text(
                        "★ $myRating",
                        color = MaterialTheme.colorScheme.primary,
                        fontSize = 11.sp, fontWeight = FontWeight.Bold
                    )
                }
            }
        }
        Spacer(Modifier.height(6.dp))
        Text(title, color = MaterialTheme.colorScheme.onSurface, fontSize = 12.sp, maxLines = 2, overflow = TextOverflow.Ellipsis)
        sub?.let { Text(it, color = MaterialTheme.colorScheme.onSurfaceVariant, fontSize = 11.sp) }
    }
}

private fun fmtMs(ms: Long): String {
    val s = (ms / 1000).coerceAtLeast(0)
    val h = s / 3600
    val m = (s % 3600) / 60
    val sec = s % 60
    return if (h > 0) String.format("%d:%02d:%02d", h, m, sec)
    else String.format("%02d:%02d", m, sec)
}

private fun fmtCount(n: Int): String = when {
    n >= 10000 -> {
        val v = n / 10000.0
        if (v == v.toLong().toDouble()) "${v.toLong()}万人评" else String.format("%.1f万人评", v)
    }
    else -> "${n}人评"
}

private fun fmtBitrate(b: Int): String = when {
    b <= 0 -> "—"
    b >= 1_000_000 -> String.format("%.1f Mbps", b / 1_000_000.0)
    else -> "${b / 1000} kbps"
}

/** Display path for the detail page — host + share/path only, never credentials. */
private fun sourceLine(item: VideoItem, sources: List<MediaSource>): String {
    val s = sources.firstOrNull { it.id == item.sourceId } ?: return "未知来源"
    return when (s.type) {
        SourceType.LOCAL -> "本地文件夹"
        SourceType.SMB -> parseSmbRoot(s.root)?.let { r ->
            "SMB · ${r.host} / ${r.share}" + if (r.path.isNotEmpty()) " / ${r.path}" else ""
        } ?: "SMB 共享"
        SourceType.WEBDAV -> "WebDAV · " + (Uri.parse(s.root).host ?: s.name)
        SourceType.DEVICE -> "本机视频"
    }
}

@Composable
private fun RatingStars(rating: Double) {
    val filled = (rating / 2).roundToInt().coerceIn(0, 5)
    Row {
        for (i in 1..5) {
            Icon(
                Icons.Filled.Star, contentDescription = null,
                tint = if (i <= filled) MaterialTheme.colorScheme.primary
                else MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.35f),
                modifier = Modifier.size(16.dp)
            )
        }
    }
}

/** v0.14.1: verbal label for a local rating value (user's own words). */
fun ratingWord(stars: Int): String? = when (stars) {
    1 -> "拉完了"
    2 -> "npc"
    3 -> "人上人"
    4 -> "顶级"
    5 -> "夯爆了"
    else -> null
}

/**
 * v0.12: tappable local-rating stars (5-star, no halves). Tapping the
 * current value again clears the rating (passes 0 to onRate).
 */
@Composable
fun MyStars(rating: Int, onRate: (Int) -> Unit, starSize: Int = 26) {
    Row(horizontalArrangement = Arrangement.spacedBy(3.dp)) {
        for (i in 1..5) {
            Icon(
                Icons.Filled.Star,
                contentDescription = "评 $i 星",
                tint = if (i <= rating) MaterialTheme.colorScheme.primary
                else MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.35f),
                modifier = Modifier.size(starSize.dp)
                    .clickable { onRate(if (i == rating) 0 else i) }
                    .padding(2.dp)
            )
        }
    }
}

@Composable
private fun SectionTitle(text: String) {
    Text(text, color = MaterialTheme.colorScheme.onSurface, fontSize = 17.sp, fontWeight = FontWeight.Bold)
}

// ============================================================================
// Detail page
// ============================================================================

@Composable
@OptIn(ExperimentalFoundationApi::class)
fun DetailScreen(
    target: DetailTarget,
    items: List<VideoItem>,
    sources: List<MediaSource>,
    progressAll: Map<String, ProgressEntity>,
    favorites: Set<String>,
    watchedOv: Map<String, Boolean>,
    onBack: () -> Unit,
    onPlay: (VideoItem, List<VideoItem>, Long) -> Unit,
    // v0.15.20: 一键性能测试 entry (three kernels, same segment).
    onBench: (VideoItem) -> Unit = {},
    onMutated: () -> Unit,
    // v0.14 (D): after a kind override changes, the root re-derives
    // the library so the item lands on the right page immediately.
    onKindChanged: () -> Unit = {}
) {
    val context = LocalContext.current
    // v0.16.7: tablet mode (shell-provided; see WideLayout.kt).
    val tablet = LocalTabletMode.current
    val form = LocalWideForm.current
    val isShow = target is DetailTarget.Show
    val showEps: List<VideoItem> = if (target is DetailTarget.Show) {
        items.filter {
            it.kind == Kind.EPISODE && it.showName == target.showName && it.sourceId == target.sourceId
        }.sortedWith(PlayQueue.EPISODE_ORDER)
    } else emptyList()
    val repItemNow: VideoItem? = when (target) {
        is DetailTarget.Movie -> target.item
        is DetailTarget.Show -> showEps.firstOrNull()
    }
    // v0.12.1: pin the representative item for this target. The null
    // check below early-returns BEFORE several remember calls; if a
    // rescan emptied the show mid-view and flipped repItem to null,
    // those remembers would be skipped on that recomposition, corrupting
    // the composition slot table (a hard crash). A pinned value keeps
    // the branch — and the remember call order — stable for the page.
    val repItem: VideoItem? = remember(target) { repItemNow }

    // v0.12.3: every piece of composition state for this page is
    // declared HERE — unconditionally, before the layout. In
    // v0.11–v0.12.2 these remembers sat inside the Column, BELOW a
    // repItem null-check that early-returned (return@Column): had
    // that branch ever flipped mid-life, every remember after it
    // would be skipped on that recomposition and the Composer's
    // group stack would come up short — the Stack.pop crash class
    // the history page hit for real. The remember(target) pin kept
    // the branch stable in practice; this hoist makes the call
    // order stable by construction. A null rep is handled by guards
    // inside the effects/initializers; the layout below branches
    // only on content.
    var coverBustTick by remember { mutableStateOf(0) }
    // v0.15.74: episode long-press → single-file removal confirm.
    var epRemoveTarget by remember { mutableStateOf<VideoItem?>(null) }
    var meta by remember(target) { mutableStateOf<TitleMeta?>(null) }
    var metaDone by remember(target) { mutableStateOf(false) }
    var metaTick by remember(target) { mutableStateOf(0) }
    LaunchedEffect(target, metaTick) {
        val r = repItem
        if (r == null) {
            metaDone = true
        } else {
            if (metaTick > 0) {
                meta = null
                metaDone = false
            }
            val m = Meta.load(context, r)
            meta = m
            metaDone = true
            if (m != null) {
                // v0.15.3: a matched title deserves a real poster. If
                // the cached cover is a frame grab — frozen at a time
                // when the online chain could not identify the title —
                // bust it so the poster effect re-rolls the chain once
                // (resolve() itself never re-queries online sources
                // for a cached frame cover, by anti-storm design).
                val wasFrame = withContext(Dispatchers.IO) {
                    CoverArt.originOf(context, r) == "frame"
                }
                if (wasFrame) {
                    withContext(Dispatchers.IO) { CoverArt.bustCover(context, r) }
                    DiagLog.log("海报", "「${r.title.take(24)}」资料已匹配但海报是抓帧，bust 后重走海报链")
                    coverBustTick++
                }
            }
            if (m != null && isShow) {
                // One resolution identifies the whole show: remember the
                // subject id for every episode so rating sort and later
                // visits hit the cache directly.
                // E5: skip episodes already carrying this id so a
                // revisit does not rewrite the sidecar per episode.
                showEps.forEach {
                    val k = ItemState.key(it)
                    if (ItemState.doubanId(context, k) != m.doubanId) {
                        ItemState.setDoubanId(context, k, m.doubanId)
                    }
                }
            }
        }
    }
    var tech by remember(target) { mutableStateOf<CoverArt.TechInfo?>(null) }
    LaunchedEffect(target) {
        val r = repItem
        if (!isShow && r != null) {
            tech = withContext(Dispatchers.IO) {
                CoverArt.techInfo(context, r, sources.firstOrNull { it.id == r.sourceId })
            }
        }
    }
    fun computeMarks(): List<Pair<VideoItem, Bookmark>> {
        val r = repItem
        return when {
            isShow -> showEps.flatMap { ep ->
                ItemState.bookmarks(context, ItemState.key(ep)).map { ep to it }
            }
            r != null -> ItemState.bookmarks(context, ItemState.key(r)).map { r to it }
            else -> emptyList()
        }
    }
    var marks by remember(target) { mutableStateOf(computeMarks()) }
    fun refreshMarks() {
        marks = computeMarks()
    }

    // ----- local user ratings (v0.12): per-uri, episodes independent -----
    var ratingTick by remember(target) { mutableStateOf(0) }
    val ratingMap = remember(target, ratingTick) { ItemState.ratingEntries(context) }
    fun rateItem(item: VideoItem, stars: Int) {
        ItemState.setRating(context, ItemState.key(item), stars)
        ratingTick++
        onMutated()
    }

    // ----- v0.14 (D): manual kind override (hoisted with the rest of
    // this page's state — see the v0.12.3 note above) -----
    var kindTick by remember(target) { mutableStateOf(0) }
    val kindOverride = remember(target, kindTick) {
        repItem?.let { KindOverrides.overrideFor(context, ItemState.key(it)) }
    }
    fun setKind(kind: SourceKind?) {
        val targets = if (isShow) showEps else listOfNotNull(repItem)
        KindOverrides.setAll(context, targets.map { ItemState.key(it) }, kind)
        kindTick++
        onKindChanged()
    }

    // ----- v0.14: blurred poster backdrop + animated frame carousel.
    // All hoisted with the rest of the page state (v0.12.3 discipline).
    // The backdrop/carousel artwork comes from the representative item
    // (the movie itself; for a show, its first episode — whose folder
    // poster IS the show poster through the normal chain), so a show
    // page follows the show's poster/frames throughout.
    var posterFile by remember(target) { mutableStateOf<File?>(null) }
    var frameFiles by remember(target) { mutableStateOf<List<File>>(emptyList()) }
    var frameIdx by remember(target) { mutableStateOf(0) }
    // ----- v0.14.19: manual poster override (nPlayer-style picker).
    // The pin lives in poster_overrides.json and beats the whole
    // automatic chain; applying it busts the cached cover so the
    // chain re-runs and lands on the pin first.
    var posterTick by remember(target) { mutableStateOf(0) }
    var showPosterPicker by remember(target) { mutableStateOf(false) }
    val posterScope = rememberCoroutineScope()
    val hasPosterOverride = remember(target, posterTick) {
        repItem?.let { PosterOverrides.urlFor(context, ItemState.key(it)) } != null
    }
    fun rematchMeta() {
        val r = repItem ?: return
        posterScope.launch {
            withContext(Dispatchers.IO) { Meta.bust(context, r) }
            metaTick++
        }
    }
    fun applyPoster(url: String?) {
        val targets = if (isShow) showEps else listOfNotNull(repItem)
        posterScope.launch {
            withContext(Dispatchers.IO) {
                PosterOverrides.setAll(context, targets.map { ItemState.key(it) }, url)
                targets.forEach { t -> CoverArt.bustCover(context, t) }
                repItem?.let { r ->
                    posterFile = CoverArt.resolve(context, r, sources)
                    frameFiles = CoverArt.frameGroup(context, r)
                }
            }
            posterTick++
        }
        showPosterPicker = false
    }
    LaunchedEffect(target, posterTick, coverBustTick) {
        val r = repItem
        if (r != null) {
            withContext(Dispatchers.IO) {
                posterFile = CoverArt.cachedFile(context, r)
                    ?: CoverArt.resolve(context, r, sources)
                frameFiles = CoverArt.frameGroup(context, r)
                if (frameFiles.size < 2) {
                    // Lazy in-page generation for frame-grab posters that
                    // the scan prefetch hasn't reached yet.
                    CoverArt.ensureFrameGroup(context, r, sources)
                    frameFiles = CoverArt.frameGroup(context, r)
                }
            }
        }
    }
    if (showPosterPicker) {
        PosterPickerDialog(
            initialQuery = CoverArt.matchClean(
                repItem?.let { if (it.kind == Kind.EPISODE) (it.showName ?: it.title) else it.title } ?: ""
            ),
            onDismiss = { showPosterPicker = false },
            onPick = { url -> applyPoster(url) }
        )
    }
    val lifecycleOwner = LocalLifecycleOwner.current
    LaunchedEffect(frameFiles) {
        if (frameFiles.size < 2) return@LaunchedEffect
        // Lifecycle-aware carousel: repeatOnLifecycle pauses the loop
        // whenever the page is not STARTED (backgrounded / covered).
        // No raw threads; the loop dies with the effect.
        lifecycleOwner.lifecycle.repeatOnLifecycle(androidx.lifecycle.Lifecycle.State.STARTED) {
            while (true) {
                delay(450)
                frameIdx = (frameIdx + 1) % frameFiles.size
            }
        }
    }

    Box(Modifier.fillMaxSize()) {
        // Blurred backdrop: a ~240 px-wide downsample (Coil request
        // size) of the current poster/frame, upscaled to fill and
        // blurred — never the full-size original. A light 38% black
        // scrim keeps the atmosphere while the two long-text blocks
        // (简介 / 技术信息) carry their own near-solid black panels.
        val bgFile = if (frameFiles.size >= 2) frameFiles[frameIdx % frameFiles.size] else posterFile
        if (bgFile != null) {
            Crossfade(targetState = bgFile, animationSpec = tween(400), label = "detailBg") { f ->
                AsyncImage(
                    // v0.16.7: tablet mode upgrades the backdrop to
                    // the high-res, lightly-blurred grade (the TV
                    // build's full-screen backdrop starts here);
                    // phone keeps the 240px downsample + heavy blur.
                    model = ImageRequest.Builder(context).data(f)
                        .size(if (tablet) 1600 else 240, if (tablet) 900 else 360).build(),
                    contentDescription = null,
                    contentScale = ContentScale.Crop,
                    modifier = Modifier.fillMaxSize().blur(if (tablet) 8.dp else 30.dp)
                )
            }
            Box(Modifier.fillMaxSize().background(Color.Black.copy(alpha = 0.38f)))
        }
    Column(Modifier.fillMaxSize().padding(horizontal = pageSidePadding())) {
        Spacer(Modifier.height(16.dp))
        Text(
            "‹ 返回", color = MaterialTheme.colorScheme.primary, fontSize = 17.sp,
            modifier = Modifier.clickable { onBack() }.padding(vertical = 4.dp)
        )
        val rep = repItem
        if (rep == null) {
            Spacer(Modifier.height(24.dp))
            Text("这个条目已经不在媒体库里了。", color = MaterialTheme.colorScheme.onSurfaceVariant, fontSize = 15.sp)
        } else {
        // Best-rated episode of this show: highest stars, tie -> most
        // recently rated. Drives the 「我的高分集」 shortcut row below.
        val bestEp: Pair<VideoItem, RatingEntry>? = if (isShow) {
            showEps.mapNotNull { ep -> ratingMap[ItemState.key(ep)]?.let { ep to it } }
                .maxWithOrNull(compareBy({ it.second.stars }, { it.second.updatedMs }))
        } else null

        val displayTitle = when (target) {
            is DetailTarget.Movie -> meta?.title ?: rep.title
            is DetailTarget.Show -> meta?.title ?: target.showName
        }
        val favKey = when (target) {
            is DetailTarget.Movie -> ItemState.key(rep)
            is DetailTarget.Show -> ItemState.showKey(target.sourceId, target.showName)
        }
        val isFav = favKey in favorites
        // v0.16.7: poster width on this page — 112.dp on the phone
        // layout (the historical value), larger in the DetailPane
        // rail. v0.16.8: the wide value follows the form — the
        // STACKED single column (tablet mode on a portrait phone)
        // takes a middle size, the dual-pane forms the full one.
        val posterWidth = when {
            !tablet -> 112.dp
            form == WideForm.STACKED -> 132.dp
            else -> 168.dp
        }

        // v0.16.7: the detail page's two content halves as local
        // composables — head (poster / title / actions / play /
        // kind) and body (synopsis / cast / tech / bookmarks) —
        // so the phone single column and the tablet DetailPane
        // mount the SAME blocks in different arrangements.
        // Layout only: every piece of state stays hoisted
        // above (v0.12.3 discipline); neither half declares a
        // remember.
        @Composable
        fun DetailHead() {
                Spacer(Modifier.height(8.dp))
                Row {
                    // v0.14: frame-group posters crossfade through the
                    // group on this page only (the wall stays static);
                    // real posters render exactly as before.
                    if (frameFiles.size >= 2) {
                        Crossfade(
                            targetState = frameIdx % frameFiles.size,
                            animationSpec = tween(300), label = "detailPoster"
                        ) { i ->
                            AsyncImage(
                                model = frameFiles[i],
                                contentDescription = null,
                                contentScale = ContentScale.Crop,
                                modifier = Modifier.width(posterWidth).aspectRatio(2f / 3f)
                                    .clip(RoundedCornerShape(16.dp))
                            )
                        }
                    } else {
                        key(posterTick) {
                            PosterImage(rep, sources, Modifier.width(posterWidth).aspectRatio(2f / 3f).clip(RoundedCornerShape(16.dp)))
                        }
                    }
                    Spacer(Modifier.width(16.dp))
                    Column(Modifier.weight(1f)) {
                        Text(displayTitle, color = MaterialTheme.colorScheme.onSurface, fontSize = 20.sp, fontWeight = FontWeight.Bold, maxLines = 3, overflow = TextOverflow.Ellipsis)
                        meta?.originalTitle?.let {
                            if (it != displayTitle) {
                                Text(it, color = MaterialTheme.colorScheme.onSurfaceVariant, fontSize = 12.sp, maxLines = 1, overflow = TextOverflow.Ellipsis)
                            }
                        }
                        Spacer(Modifier.height(6.dp))
                        val subline = buildString {
                            (meta?.year ?: yearOf(rep.title))?.let { append(it); append(" · ") }
                            if (isShow) append("共 ${showEps.size} 集 · ")
                            meta?.genres?.takeIf { it.isNotEmpty() }?.let { append(it.joinToString(" ")); append(" · ") }
                            meta?.durationText?.let { append(it) }
                        }.trim().trimEnd('·').trim()
                        if (subline.isNotEmpty()) {
                            Text(subline, color = MaterialTheme.colorScheme.onSurfaceVariant, fontSize = 13.sp)
                        }
                        Spacer(Modifier.height(8.dp))
                        val r = meta?.rating
                        if (r != null) {
                            Row(verticalAlignment = Alignment.CenterVertically) {
                                RatingStars(r)
                                Spacer(Modifier.width(8.dp))
                                Text(
                                    String.format("%.1f", r) + (meta?.ratingCount?.let { " · ${fmtCount(it)}" } ?: ""),
                                    color = MaterialTheme.colorScheme.primary, fontSize = 14.sp, fontWeight = FontWeight.Bold
                                )
                            }
                            Text(
                                if (meta?.source == "tmdb") "TMDB 评分" else "豆瓣评分",
                                color = MaterialTheme.colorScheme.onSurfaceVariant, fontSize = 11.sp
                            )
                        } else {
                            Text(
                                if (metaDone) "暂无评分" else "正在匹配…",
                                color = MaterialTheme.colorScheme.onSurfaceVariant, fontSize = 12.sp
                            )
                        }
                        if (!isShow) {
                            // v0.12: local rating, stored and shown strictly
                            // apart from the Douban score above.
                            Spacer(Modifier.height(10.dp))
                            val myR = ratingMap[ItemState.key(rep)]?.stars ?: 0
                            Row(verticalAlignment = Alignment.CenterVertically) {
                                MyStars(myR, { rateItem(rep, it) }, starSize = 22)
                                Spacer(Modifier.width(10.dp))
                                // v0.14.1: the verbal label rides
                                // beside the stars and follows taps
                                // live; unrated shows the prompt.
                                Text(
                                    ratingWord(myR) ?: "点星评分",
                                    color = if (myR > 0) MaterialTheme.colorScheme.primary
                                    else MaterialTheme.colorScheme.onSurfaceVariant,
                                    fontSize = 14.sp,
                                    fontWeight = if (myR > 0) FontWeight.Bold else FontWeight.Normal
                                )
                            }
                            Text(
                                "我的评分" + if (myR > 0) "（再点同一颗星清除）" else "",
                                color = MaterialTheme.colorScheme.onSurfaceVariant, fontSize = 11.sp
                            )
                        }
                    }
                }
                Spacer(Modifier.height(14.dp))
                Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                    TonalButton(onClick = { showPosterPicker = true }, modifier = Modifier.weight(1f)) {
                        Text("更换海报", maxLines = 1, softWrap = false)
                    }
                    TonalButton(onClick = { rematchMeta() }, modifier = Modifier.weight(1f)) {
                        Text("重新匹配资料", maxLines = 1, softWrap = false)
                    }
                    if (hasPosterOverride) {
                        TonalButton(onClick = { applyPoster(null) }, modifier = Modifier.weight(1f)) {
                            Text("恢复自动海报", maxLines = 1, softWrap = false)
                        }
                    }
                }
                Spacer(Modifier.height(18.dp))

                // ----- play + state toggles -----
                if (!isShow) {
                    val p = progressAll[rep.uri]
                    val pct = if (p != null && p.durationMs > 0) (p.positionMs * 100 / p.durationMs).toInt() else 0
                    val watched = watchedOf(rep, watchedOv, progressAll)
                    val label = when {
                        watched -> "重新播放"
                        pct in 1..94 -> "继续播放（已看 $pct%）"
                        else -> "播放"
                    }
                    Button(
                        onClick = { onPlay(rep, PlayQueue.queueFor(items, rep), -1L) },
                        colors = ButtonDefaults.buttonColors(containerColor = MaterialTheme.colorScheme.primary),
                        modifier = Modifier.fillMaxWidth()
                    ) {
                        Icon(Icons.Filled.PlayArrow, contentDescription = null)
                        Spacer(Modifier.width(6.dp))
                        Text(label, fontSize = 16.sp)
                    }
                    Spacer(Modifier.height(10.dp))
                    Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                        TonalButton(onClick = {
                            ItemState.setFavorite(context, favKey, !isFav); onMutated()
                        }, modifier = Modifier.weight(1f)) {
                            Icon(Icons.Filled.Star, contentDescription = null, tint = if (isFav) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.onSurfaceVariant)
                            Spacer(Modifier.width(6.dp))
                            Text(if (isFav) "已收藏" else "收藏", maxLines = 1, softWrap = false)
                        }
                        TonalButton(onClick = {
                            ItemState.setWatchedOverride(context, ItemState.key(rep), !watched); onMutated()
                        }, modifier = Modifier.weight(1f)) {
                            Icon(Icons.Filled.Check, contentDescription = null, tint = if (watched) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.onSurfaceVariant)
                            Spacer(Modifier.width(6.dp))
                            Text(if (watched) "取消已看" else "标记已看", maxLines = 1, softWrap = false)
                        }
                    }
                } else {
                    val watchedCount = showEps.count { watchedOf(it, watchedOv, progressAll) }
                    // v0.12.2: firstOrNull only, never first() — repItem is
                    // pinned non-null for the life of this page, but a
                    // rescan landing mid-view can empty showEps underneath
                    // it; the old ?: showEps.first() fallback would then
                    // hard-crash the detail page (NoSuchElementException).
                    val nextEp = showEps.firstOrNull { !watchedOf(it, watchedOv, progressAll) }
                        ?: showEps.firstOrNull()
                    val allWatched = watchedCount == showEps.size && showEps.isNotEmpty()
                    Text("已看 $watchedCount / ${showEps.size} 集", color = MaterialTheme.colorScheme.onSurfaceVariant, fontSize = 13.sp)
                    if (nextEp != null) {
                        Spacer(Modifier.height(10.dp))
                        Button(
                            onClick = { onPlay(nextEp, showEps, -1L) },
                            colors = ButtonDefaults.buttonColors(containerColor = MaterialTheme.colorScheme.primary),
                            modifier = Modifier.fillMaxWidth()
                        ) {
                            Icon(Icons.Filled.PlayArrow, contentDescription = null)
                            Spacer(Modifier.width(6.dp))
                            Text(
                                (if (allWatched) "从头播放 " else if (watchedCount > 0) "继续播放 " else "播放 ") +
                                    "S${nextEp.season ?: "-"} E${nextEp.episode ?: "-"}",
                                fontSize = 16.sp
                            )
                        }
                        Spacer(Modifier.height(10.dp))
                    }
                    Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                        TonalButton(onClick = {
                            ItemState.setFavorite(context, favKey, !isFav); onMutated()
                        }, modifier = Modifier.weight(1f)) {
                            Icon(Icons.Filled.Star, contentDescription = null, tint = if (isFav) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.onSurfaceVariant)
                            Spacer(Modifier.width(6.dp))
                            Text(if (isFav) "已收藏" else "收藏本剧", maxLines = 1, softWrap = false)
                        }
                        TonalButton(onClick = {
                            // E5: only episodes whose override
                            // actually changes, written off the main
                            // thread (ItemState has no batch API in
                            // this change's file set; each set still
                            // persists, but no longer N full writes
                            // on the UI thread for a long show).
                            val target = !allWatched
                            val eps = showEps
                            posterScope.launch {
                                withContext(Dispatchers.IO) {
                                    val cur = ItemState.watchedOverrides(context)
                                    eps.forEach {
                                        val k = ItemState.key(it)
                                        if (cur[k] != target) {
                                            ItemState.setWatchedOverride(context, k, target)
                                        }
                                    }
                                }
                                onMutated()
                            }
                        }, modifier = Modifier.weight(1f)) {
                            Icon(Icons.Filled.Check, contentDescription = null, tint = if (allWatched) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.onSurfaceVariant)
                            Spacer(Modifier.width(6.dp))
                            Text(if (allWatched) "取消全剧已看" else "全剧标已看", maxLines = 1, softWrap = false)
                        }
                    }
                }
                // v0.15.20: benchmark entry — the item a play
                // press would open (for a show, the next unwatched
                // episode), benchmarked from its saved position.
                Spacer(Modifier.height(10.dp))
                val benchItem = if (isShow) {
                    showEps.firstOrNull { !watchedOf(it, watchedOv, progressAll) } ?: rep
                } else rep
                TonalButton(onClick = { onBench(benchItem) }, modifier = Modifier.fillMaxWidth()) {
                    // v0.15.24: the bench entry wears the same
                    // speed-gauge glyph as the player pages' 速度
                    // pill (user ask — it was the only bare-text
                    // button in this row group).
                    Icon(
                        painter = painterResource(R.drawable.ic_jibo_speed),
                        contentDescription = null,
                        modifier = Modifier.size(18.dp)
                    )
                    Spacer(Modifier.width(6.dp))
                    Text("一键性能测试（三内核各播同一段 60 秒）", maxLines = 1, softWrap = false)
                }
                // v0.14 (D): kind override row, right under the
                // play/state toggles.
                Spacer(Modifier.height(14.dp))
                KindOverrideRow(current = kindOverride) { setKind(it) }
                if (isShow && bestEp != null) {
                    Spacer(Modifier.height(12.dp))
                    val (bEp, bEntry) = bestEp
                    Row(
                        Modifier.fillMaxWidth().clip(RoundedCornerShape(16.dp))
                            .background(MaterialTheme.colorScheme.surface)
                            .clickable { onPlay(bEp, showEps, -1L) }
                            .padding(horizontal = 16.dp, vertical = 12.dp),
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Icon(Icons.Filled.Star, contentDescription = null, tint = MaterialTheme.colorScheme.primary, modifier = Modifier.size(18.dp))
                        Spacer(Modifier.width(10.dp))
                        Text(
                            "我的高分集：第 ${bEp.episode ?: "?"} 集 ★${bEntry.stars} · 点此重温",
                            color = MaterialTheme.colorScheme.onSurface, fontSize = 14.sp
                        )
                    }
                }
                Spacer(Modifier.height(22.dp))
        }

        @Composable
        fun DetailBody() {
                // ----- 简介 -----
                // v0.14: one of only two blocks that sit on a near-solid
                // black panel (alpha 0.72) over the blurred backdrop —
                // long text stays readable; everything else floats.
                SectionTitle("简介")
                Spacer(Modifier.height(8.dp))
                Column(
                    Modifier.fillMaxWidth().clip(RoundedCornerShape(16.dp))
                        .background(Color.Black.copy(alpha = 0.72f)).padding(16.dp)
                ) {
                    Text(
                        meta?.summary ?: if (metaDone) "暂无简介。" else "正在加载…",
                        color = MaterialTheme.colorScheme.onSurface, fontSize = 14.sp, lineHeight = 21.sp
                    )
                }
                Spacer(Modifier.height(20.dp))

                // ----- 演职员 -----
                if (meta != null && (meta!!.directors.isNotEmpty() || meta!!.casts.isNotEmpty())) {
                    SectionTitle("演职员")
                    Spacer(Modifier.height(8.dp))
                    if (meta!!.directors.isNotEmpty()) {
                        Text("导演：${meta!!.directors.joinToString("、")}", color = MaterialTheme.colorScheme.onSurface, fontSize = 14.sp)
                        Spacer(Modifier.height(4.dp))
                    }
                    if (meta!!.casts.isNotEmpty()) {
                        Text("主演：${meta!!.casts.joinToString("、")}", color = MaterialTheme.colorScheme.onSurface, fontSize = 14.sp)
                    }
                    Spacer(Modifier.height(20.dp))
                }

                // ----- 技术信息 -----
                // v0.14: the second black-panel block (alpha 0.72) —
                // same rounded-card shape as before, recolored to sit
                // on the blurred backdrop.
                SectionTitle("技术信息")
                Spacer(Modifier.height(8.dp))
                Column(
                    Modifier.fillMaxWidth().clip(RoundedCornerShape(16.dp))
                        .background(Color.Black.copy(alpha = 0.72f)).padding(16.dp)
                ) {
                    if (!isShow) {
                        val durMs = tech?.durationMs?.takeIf { it > 0 }
                            ?: progressAll[rep.uri]?.durationMs?.takeIf { it > 0 }
                        InfoLine("时长", durMs?.let { fmtMs(it) } ?: meta?.durationText ?: "—")
                        if (tech != null && tech!!.width > 0) {
                            InfoLine("分辨率", "${tech!!.width} × ${tech!!.height}")
                        }
                        if (tech != null && tech!!.frameRate > 0) {
                            InfoLine("帧率", "${tech!!.frameRate} fps")
                        }
                        InfoLine("码率", tech?.let { fmtBitrate(it.bitrate) } ?: "—")
                        tech?.colorLabel?.let { InfoLine("色彩", it) }
                        if (rep.sizeBytes > 0) InfoLine("大小", PureText.fmtBytes(rep.sizeBytes))
                    } else {
                        InfoLine("集数", "${showEps.size} 集")
                        meta?.durationText?.let { InfoLine("单集时长", it) }
                        if (showEps.isNotEmpty() && showEps.all { it.sizeBytes > 0 }) {
                            InfoLine("总大小", PureText.fmtBytes(showEps.sumOf { it.sizeBytes }))
                        }
                    }
                    InfoLine("来源", sourceLine(rep, sources))
                    if (!isShow) InfoLine("文件", rep.title)
                }
                Spacer(Modifier.height(20.dp))

                // ----- 书签 -----
                if (marks.isNotEmpty()) {
                    SectionTitle("书签")
                    Spacer(Modifier.height(8.dp))
                    marks.forEach { (ep, b) ->
                        Row(
                            Modifier.fillMaxWidth().clip(RoundedCornerShape(16.dp))
                                .background(MaterialTheme.colorScheme.surface)
                                .clickable {
                                    val playlist = if (isShow) showEps else PlayQueue.queueFor(items, ep)
                                    onPlay(ep, playlist, b.posMs)
                                }
                                .padding(horizontal = 16.dp, vertical = 12.dp),
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            Icon(Icons.Filled.Bookmark, contentDescription = null, tint = MaterialTheme.colorScheme.primary, modifier = Modifier.size(18.dp))
                            Spacer(Modifier.width(10.dp))
                            Column(Modifier.weight(1f)) {
                                Text(fmtMs(b.posMs), color = MaterialTheme.colorScheme.onSurface, fontSize = 14.sp)
                                if (isShow) {
                                    Text(
                                        "S${ep.season ?: "-"} E${ep.episode ?: "-"} · ${ep.title}",
                                        color = MaterialTheme.colorScheme.onSurfaceVariant, fontSize = 12.sp,
                                        maxLines = 1, overflow = TextOverflow.Ellipsis
                                    )
                                }
                            }
                            IconButton(onClick = {
                                ItemState.removeBookmark(context, ItemState.key(ep), b.posMs)
                                refreshMarks()
                            }) {
                                Icon(Icons.Filled.Delete, contentDescription = "删除书签", tint = MaterialTheme.colorScheme.onSurfaceVariant)
                            }
                        }
                        Spacer(Modifier.height(8.dp))
                    }
                    Spacer(Modifier.height(12.dp))
                }
        }

        // v0.16.8: the pane structure keys off THIS page's own
        // measured width (BoxWithConstraints — the shell rail is
        // already subtracted). Tablet mode on a portrait phone
        // measures STACKED and takes the single column; wider
        // windows take the DetailPane with a rail width computed
        // from the measured width. Phone mode always takes the
        // single column, on the original code path.
        BoxWithConstraints(Modifier.fillMaxSize()) {
        val ownForm = wideForm(tablet, maxWidth.value.toInt())
        if (!tablet || ownForm == WideForm.STACKED) {
        LazyColumn(Modifier.fillMaxSize()) {
            item {
                DetailHead()
                DetailBody()
            }
            // ----- episode list (shows) -----
            if (isShow) {
                item {
                    SectionTitle("选集")
                    Spacer(Modifier.height(10.dp))
                }
                // v0.12.2: item-based items() with stable keys. The old
                // count-based form indexed the captured showEps list by
                // position — the classic Lazy crash shape when a rescan
                // swaps the dataset while the list is laid out.
                itemsIndexed(showEps, key = { i, ep -> "$i:${ep.sourceId}|${ep.uri}" }) { _, ep ->
                    val epWatched = watchedOf(ep, watchedOv, progressAll)
                    val p = progressAll[ep.uri]
                    Row(
                        Modifier.fillMaxWidth().clip(RoundedCornerShape(16.dp))
                            .background(MaterialTheme.colorScheme.surface)
                            .combinedClickable(
                                onClick = { onPlay(ep, showEps, -1L) },
                                onLongClick = { epRemoveTarget = ep }
                            )
                            .padding(horizontal = 16.dp, vertical = 12.dp),
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Text(
                            "S${ep.season ?: "-"} E${ep.episode ?: "-"}",
                            color = MaterialTheme.colorScheme.primary, fontSize = 14.sp, fontWeight = FontWeight.Bold
                        )
                        Spacer(Modifier.width(12.dp))
                        Column(Modifier.weight(1f)) {
                            Text(ep.title, color = MaterialTheme.colorScheme.onSurface, fontSize = 14.sp, maxLines = 1, overflow = TextOverflow.Ellipsis)
                            val sizeSuffix = if (ep.sizeBytes > 0) " · ${PureText.fmtBytes(ep.sizeBytes)}" else ""
                            if (!epWatched && p != null && p.durationMs > 0 && p.positionMs > 0) {
                                Text(
                                    "看到 ${fmtMs(p.positionMs)} / ${fmtMs(p.durationMs)}$sizeSuffix",
                                    color = MaterialTheme.colorScheme.onSurfaceVariant, fontSize = 12.sp
                                )
                            } else if (epWatched) {
                                Text("已看完$sizeSuffix", color = MaterialTheme.colorScheme.onSurfaceVariant, fontSize = 12.sp)
                            } else if (sizeSuffix.isNotEmpty()) {
                                Text(sizeSuffix.trimStart(' ', '·'), color = MaterialTheme.colorScheme.onSurfaceVariant, fontSize = 12.sp)
                            }
                            // v0.12: per-episode rating, right in the row —
                            // mark the episodes you love and spot them at a
                            // glance (filled stars). Stored per episode uri.
                            val epRating = ratingMap[ItemState.key(ep)]?.stars ?: 0
                            Spacer(Modifier.height(4.dp))
                            MyStars(epRating, { rateItem(ep, it) }, starSize = 16)
                        }
                        IconButton(onClick = {
                            ItemState.setWatchedOverride(context, ItemState.key(ep), !epWatched)
                            onMutated()
                        }) {
                            Icon(
                                Icons.Filled.Check, contentDescription = if (epWatched) "取消已看" else "标记已看",
                                tint = if (epWatched) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.5f)
                            )
                        }
                    }
                    Spacer(Modifier.height(8.dp))
                }
            }
            item { Spacer(Modifier.height(24.dp)) }
        }
        } else {
        // v0.16.7: DetailPane — info rail on the left (poster
        // at posterWidth, title, actions, play state), the
        // reading + episode column on the right. v0.16.8: the
        // rail width is detailRailWidth of the measured width.
        DetailPane(
            railWidth = detailRailWidth(maxWidth),
            left = {
                DetailHead()
                Spacer(Modifier.height(24.dp))
            },
            right = {
                LazyColumn(Modifier.fillMaxSize()) {
                    item { DetailBody() }
            // ----- episode list (shows) -----
            if (isShow) {
                item {
                    SectionTitle("选集")
                    Spacer(Modifier.height(10.dp))
                }
                // v0.12.2: item-based items() with stable keys. The old
                // count-based form indexed the captured showEps list by
                // position — the classic Lazy crash shape when a rescan
                // swaps the dataset while the list is laid out.
                itemsIndexed(showEps, key = { i, ep -> "$i:${ep.sourceId}|${ep.uri}" }) { _, ep ->
                    val epWatched = watchedOf(ep, watchedOv, progressAll)
                    val p = progressAll[ep.uri]
                    Row(
                        Modifier.fillMaxWidth().clip(RoundedCornerShape(16.dp))
                            .background(MaterialTheme.colorScheme.surface)
                            .combinedClickable(
                                onClick = { onPlay(ep, showEps, -1L) },
                                onLongClick = { epRemoveTarget = ep }
                            )
                            .padding(horizontal = 16.dp, vertical = 12.dp),
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Text(
                            "S${ep.season ?: "-"} E${ep.episode ?: "-"}",
                            color = MaterialTheme.colorScheme.primary, fontSize = 14.sp, fontWeight = FontWeight.Bold
                        )
                        Spacer(Modifier.width(12.dp))
                        Column(Modifier.weight(1f)) {
                            Text(ep.title, color = MaterialTheme.colorScheme.onSurface, fontSize = 14.sp, maxLines = 1, overflow = TextOverflow.Ellipsis)
                            val sizeSuffix = if (ep.sizeBytes > 0) " · ${PureText.fmtBytes(ep.sizeBytes)}" else ""
                            if (!epWatched && p != null && p.durationMs > 0 && p.positionMs > 0) {
                                Text(
                                    "看到 ${fmtMs(p.positionMs)} / ${fmtMs(p.durationMs)}$sizeSuffix",
                                    color = MaterialTheme.colorScheme.onSurfaceVariant, fontSize = 12.sp
                                )
                            } else if (epWatched) {
                                Text("已看完$sizeSuffix", color = MaterialTheme.colorScheme.onSurfaceVariant, fontSize = 12.sp)
                            } else if (sizeSuffix.isNotEmpty()) {
                                Text(sizeSuffix.trimStart(' ', '·'), color = MaterialTheme.colorScheme.onSurfaceVariant, fontSize = 12.sp)
                            }
                            // v0.12: per-episode rating, right in the row —
                            // mark the episodes you love and spot them at a
                            // glance (filled stars). Stored per episode uri.
                            val epRating = ratingMap[ItemState.key(ep)]?.stars ?: 0
                            Spacer(Modifier.height(4.dp))
                            MyStars(epRating, { rateItem(ep, it) }, starSize = 16)
                        }
                        IconButton(onClick = {
                            ItemState.setWatchedOverride(context, ItemState.key(ep), !epWatched)
                            onMutated()
                        }) {
                            Icon(
                                Icons.Filled.Check, contentDescription = if (epWatched) "取消已看" else "标记已看",
                                tint = if (epWatched) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.5f)
                            )
                        }
                    }
                    Spacer(Modifier.height(8.dp))
                }
            }
                    item { Spacer(Modifier.height(24.dp)) }
                }
            }
        )
        }
        }
        }
    }
    // v0.15.74: confirm single-episode removal (long-press a row).
    epRemoveTarget?.let { ep ->
        AlertDialog(
            onDismissRequest = { epRemoveTarget = null },
            containerColor = MaterialTheme.colorScheme.surface,
            title = { Text("只移除这一集？", color = MaterialTheme.colorScheme.onSurface) },
            text = { Text("《${ep.title}》会从片库隐藏，源文件不动，进度保留；在「我的 → 已移除条目」可恢复。", color = MaterialTheme.colorScheme.onSurfaceVariant) },
            confirmButton = {
                TextButton(onClick = {
                    HiddenPaths.hideFile(context, ep.uri)
                    epRemoveTarget = null
                    onMutated()
                    Toast.makeText(context, "已从片库移除这一集", Toast.LENGTH_SHORT).show()
                }) { Text("移除", color = MaterialTheme.colorScheme.error) }
            },
            dismissButton = { TextButton(onClick = { epRemoveTarget = null }) { Text("取消", color = MaterialTheme.colorScheme.onSurfaceVariant) } }
        )
    }
    }
}

@Composable
private fun InfoLine(label: String, value: String) {
    Row(Modifier.padding(vertical = 3.dp)) {
        Text(label, color = MaterialTheme.colorScheme.onSurfaceVariant, fontSize = 13.sp, modifier = Modifier.width(64.dp))
        Text(value, color = MaterialTheme.colorScheme.onSurface, fontSize = 13.sp, maxLines = 2, overflow = TextOverflow.Ellipsis)
    }
}

// ============================================================================
// Full-library search
// ============================================================================

@Composable
fun SearchScreen(
    items: List<VideoItem>,
    sources: List<MediaSource>,
    favorites: Set<String>,
    watchedOv: Map<String, Boolean>,
    progressAll: Map<String, ProgressEntity>,
    onBack: () -> Unit,
    onOpen: (DetailTarget) -> Unit,
    onPlay: (VideoItem, List<VideoItem>) -> Unit,
    ratings: Map<String, Int> = emptyMap() // v0.12 poster ★ badges
) {
    val tablet = LocalTabletMode.current
    val form = LocalWideForm.current
    var query by remember { mutableStateOf("") }
    val focusRequester = remember { FocusRequester() }
    LaunchedEffect(Unit) {
        // v0.12.1: requestFocus can throw when the requester is not yet
        // attached on some OEM builds; the keyboard is a nicety, not a gate.
        try { focusRequester.requestFocus() } catch (_: Exception) {}
    }

    fun norm(s: String): String = s.lowercase().filter { it.isLetterOrDigit() }
    // v1.13 (r23 C1): search also matches the ALREADY-SCRAPED meta —
    // original title / directors / casts / genres from the read-only
    // cache (Meta.cached, zero network; unscraped items simply don't
    // hit on those fields). Built once per library on IO so typing
    // never does file reads; title hits work immediately, meta hits
    // join when the map lands.
    val context = LocalContext.current
    val metaFields by produceState<Map<String, List<String>>>(emptyMap(), items) {
        value = withContext(Dispatchers.IO) {
            items.associate { item ->
                val m = Meta.cached(context, item)
                ItemState.key(item) to if (m == null) emptyList() else
                    (listOfNotNull(m.originalTitle) + m.directors + m.casts + m.genres)
                        .map { norm(it) }.filter { it.isNotEmpty() }
            }
        }
    }
    fun metaHit(item: VideoItem, q: String): Boolean =
        metaFields[ItemState.key(item)]?.any { it.contains(q) } == true
    val q = norm(query)
    val movieHits = if (q.isEmpty()) emptyList()
    else items.filter {
        it.kind == Kind.MOVIE && (norm(it.title).contains(q) || metaHit(it, q))
    }
    val showHits = if (q.isEmpty()) emptyList()
    else groupShows(items.filter { it.kind == Kind.EPISODE }).filter { s ->
        norm(s.name).contains(q) || s.episodes.any {
            norm(it.title).contains(q) || metaHit(it, q)
        }
    }

    Column(Modifier.fillMaxSize().padding(horizontal = pageSidePadding())) {
        Spacer(Modifier.height(16.dp))
        Row(verticalAlignment = Alignment.CenterVertically) {
            Text(
                "‹", color = MaterialTheme.colorScheme.primary, fontSize = 30.sp,
                modifier = Modifier.clickable { onBack() }.padding(end = 12.dp)
            )
            OutlinedTextField(
                value = query,
                onValueChange = { query = it },
                placeholder = { Text("搜索片名 / 剧名 / 原名 / 演职 / 类型") },
                leadingIcon = { Icon(Icons.Filled.Search, contentDescription = null) },
                singleLine = true,
                modifier = Modifier.weight(1f)
                    .then(if (tablet) Modifier.widthIn(max = 760.dp) else Modifier)
                    .focusRequester(focusRequester)
            )
        }
        Spacer(Modifier.height(16.dp))
        if (q.isEmpty()) {
            Text("输入关键词，跨电影和剧集一起搜；已刮到的原名、导演、演员、类型也能搜。点结果进详情，长按直接播放。", color = MaterialTheme.colorScheme.onSurfaceVariant, fontSize = 14.sp)
        } else if (movieHits.isEmpty() && showHits.isEmpty()) {
            EmptyHint(Icons.Filled.Search, "没找到和「$query」相关的条目。")
        }
        LazyVerticalGrid(
            columns = posterGridCells(tablet, form),
            horizontalArrangement = Arrangement.spacedBy(12.dp),
            verticalArrangement = Arrangement.spacedBy(16.dp),
            modifier = Modifier.fillMaxSize()
        ) {
            if (movieHits.isNotEmpty()) {
                item(span = { GridItemSpan(maxLineSpan) }) {
                    Column {
                        SectionTitle("电影（${movieHits.size}）")
                        Spacer(Modifier.height(4.dp))
                    }
                }
                items(movieHits) { item ->
                    BadgedPoster(
                        item = item, sources = sources,
                        watched = watchedOf(item, watchedOv, progressAll),
                        favorite = ItemState.key(item) in favorites,
                        title = item.title, sub = yearOf(item.title),
                        onClick = { onOpen(DetailTarget.Movie(item)) },
                        onLongClick = { onPlay(item, PlayQueue.queueFor(items, item)) },
                        myRating = ratings[ItemState.key(item)] ?: 0
                    )
                }
                item(span = { GridItemSpan(maxLineSpan) }) { Spacer(Modifier.height(4.dp)) }
            }
            if (showHits.isNotEmpty()) {
                item(span = { GridItemSpan(maxLineSpan) }) {
                    Column {
                        SectionTitle("剧集（${showHits.size}）")
                        Spacer(Modifier.height(4.dp))
                    }
                }
                items(showHits) { show ->
                    BadgedPoster(
                        item = show.rep, sources = sources,
                        watched = showWatched(show, watchedOv, progressAll),
                        favorite = show.key in favorites,
                        title = show.name, sub = "${show.episodes.size} 集",
                        onClick = { onOpen(DetailTarget.Show(show.name, show.sourceId)) },
                        onLongClick = { onPlay(show.rep, show.episodes) },
                        myRating = show.episodes.maxOfOrNull { ratings[ItemState.key(it)] ?: 0 } ?: 0
                    )
                }
            }
        }
    }
}

/** v0.14.19: manual poster picker (the nPlayer pattern — an
 *  automatic chain, however good, needs a human backstop). Searches
 *  TMDB multi with an editable query; tapping a candidate pins its
 *  poster URL into poster_overrides.json. Thumbnails are downloaded
 *  to files first: this app's Coil usage is file-based, so URL
 *  models are not trusted to render. */
@Composable
private fun PosterPickerDialog(
    initialQuery: String,
    onDismiss: () -> Unit,
    onPick: (String) -> Unit
) {
    val context = LocalContext.current
    var query by remember { mutableStateOf(initialQuery) }
    var loading by remember { mutableStateOf(false) }
    var searched by remember { mutableStateOf(false) }
    var cands by remember { mutableStateOf<List<CoverArt.TmdbCandidate>>(emptyList()) }
    var thumbs by remember { mutableStateOf<Map<String, File>>(emptyMap()) }
    val scope = rememberCoroutineScope()
    fun runSearch() {
        val q = query.trim()
        if (q.isEmpty() || loading) return
        loading = true
        scope.launch {
            val found = CoverArt.tmdbCandidates(context, q)
            val dirF = File(context.cacheDir, "picker_thumbs").apply { mkdirs() }
            val map = HashMap<String, File>()
            withContext(Dispatchers.IO) {
                for (c in found) {
                    val f = File(dirF, Integer.toHexString(c.posterUrl.hashCode()) + ".jpg")
                    if (!f.isFile || f.length() == 0L) CoverArt.downloadUrl(c.thumbUrl, f)
                    if (f.isFile && f.length() > 0) map[c.posterUrl] = f
                }
            }
            cands = found
            thumbs = map
            searched = true
            loading = false
        }
    }
    LaunchedEffect(Unit) { runSearch() }
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text("更换海报") },
        text = {
            Column {
                OutlinedTextField(
                    value = query,
                    onValueChange = { query = it },
                    singleLine = true,
                    label = { Text("片名关键词") },
                    modifier = Modifier.fillMaxWidth()
                )
                Spacer(Modifier.height(8.dp))
                Button(
                    onClick = { runSearch() },
                    enabled = !loading,
                    modifier = Modifier.fillMaxWidth()
                ) {
                    Text(if (loading) "搜索中…" else "搜索 TMDB")
                }
                Spacer(Modifier.height(10.dp))
                if (searched && cands.isNotEmpty() && thumbs.isEmpty() && !loading) {
                    Text(
                        "条目搜到了，但海报图一张都没加载出来——图床 image.tmdb.org 在当前网络可能不通。",
                        color = MaterialTheme.colorScheme.error, fontSize = 12.sp
                    )
                    Spacer(Modifier.height(8.dp))
                }
                when {
                    loading -> Text(
                        "正在搜索…",
                        color = MaterialTheme.colorScheme.onSurfaceVariant, fontSize = 13.sp
                    )
                    searched && cands.isEmpty() -> Text(
                        "没搜到。换个关键词试试（英文原名通常更准）。",
                        color = MaterialTheme.colorScheme.onSurfaceVariant, fontSize = 13.sp
                    )
                    else -> LazyVerticalGrid(
                        columns = GridCells.Fixed(3),
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                        verticalArrangement = Arrangement.spacedBy(8.dp),
                        modifier = Modifier.heightIn(max = 380.dp)
                    ) {
                        items(cands) { c ->
                            Column(Modifier.clickable { onPick(c.posterUrl) }) {
                                val tf = thumbs[c.posterUrl]
                                if (tf != null) {
                                    AsyncImage(
                                        model = tf,
                                        contentDescription = null,
                                        contentScale = ContentScale.Crop,
                                        modifier = Modifier.fillMaxWidth().aspectRatio(2f / 3f)
                                            .clip(RoundedCornerShape(8.dp))
                                    )
                                } else {
                                    Box(
                                        Modifier.fillMaxWidth().aspectRatio(2f / 3f)
                                            .clip(RoundedCornerShape(8.dp))
                                            .background(MaterialTheme.colorScheme.surfaceVariant)
                                    )
                                }
                                Text(
                                    c.title, fontSize = 11.sp, maxLines = 2,
                                    overflow = TextOverflow.Ellipsis,
                                    color = MaterialTheme.colorScheme.onSurface
                                )
                                Text(
                                    (c.year.takeIf { it.isNotBlank() } ?: "") +
                                        if (c.mediaType == "tv") " · 剧集" else " · 电影",
                                    fontSize = 10.sp,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant
                                )
                            }
                        }
                    }
                }
            }
        },
        confirmButton = {},
        dismissButton = {
            TextButton(onClick = onDismiss) { Text("取消") }
        }
    )
}

package com.haodaer.cinema
import com.haodaer.cinema.core.Prefs
import com.haodaer.cinema.core.VideoItem
import com.haodaer.cinema.core.Kind

import android.content.Intent
import android.net.Uri
import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.compose.setContent
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.animation.Crossfade
import androidx.compose.animation.core.tween
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.grid.GridCells
import androidx.compose.foundation.lazy.grid.LazyVerticalGrid
import androidx.compose.foundation.lazy.grid.items
import androidx.compose.foundation.lazy.grid.itemsIndexed
import androidx.compose.foundation.lazy.grid.rememberLazyGridState
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.border
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import android.widget.Toast
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Add
import androidx.compose.material.icons.filled.Article
import androidx.compose.material.icons.filled.Cloud
import androidx.compose.material.icons.filled.Computer
import androidx.compose.material.icons.filled.Delete
import androidx.compose.material.icons.filled.FolderOpen
import androidx.compose.material.icons.filled.History
import androidx.compose.material.icons.filled.Home
import androidx.compose.material.icons.filled.Link
import androidx.compose.material.icons.filled.MenuBook
import androidx.compose.material.icons.filled.Movie
import androidx.compose.material.icons.filled.Person
import androidx.compose.material.icons.filled.Search
import androidx.compose.material.icons.filled.PlayArrow
import androidx.compose.material.icons.filled.Refresh
import androidx.compose.material.icons.filled.Storage
import androidx.compose.material.icons.filled.Tv
import androidx.compose.material.icons.filled.Wifi
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import coil.compose.AsyncImage
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext


/**
 * Poster for one library item (poster wall). Resolution happens through
 * CoverArt: local poster file → Douban (keyless, primary online source) →
 * TVmaze (shows) → TMDB (only with a user key) → grabbed frame; until a
 * poster lands (or when there is none) the placeholder shows.
 */
@Composable
fun PosterImage(item: VideoItem, sources: List<MediaSource>, modifier: Modifier) {
    val context = LocalContext.current
    // E2/TV F20: identity is (sourceId, uri, modified) — same uri
    // from another source or a changed file must not inherit the
    // old cell's poster; the cache stat runs off the main thread
    // instead of during composition.
    var file by remember(item.sourceId, item.uri, item.modified) {
        mutableStateOf<java.io.File?>(null)
    }
    LaunchedEffect(item.sourceId, item.uri, item.modified) {
        try {
            file = withContext(Dispatchers.IO) { CoverArt.cachedFile(context, item) }
                ?: CoverArt.resolve(context, item, sources)
        } catch (e: kotlinx.coroutines.CancellationException) {
            throw e
        } catch (_: Exception) {
            file = null
        }
    }
    // v0.15.28: posters fade in over the placeholder instead of
    // popping — resolution is async (online chain / frame grab), so
    // most cells swap a beat after they appear.
    Crossfade(targetState = file, animationSpec = tween(280), modifier = modifier, label = "poster") { f ->
        if (f != null) {
            AsyncImage(
                model = f,
                contentDescription = null,
                contentScale = ContentScale.Crop,
                modifier = Modifier.fillMaxSize().background(MaterialTheme.colorScheme.surface)
            )
        } else {
            Box(Modifier.fillMaxSize().background(MaterialTheme.colorScheme.surface), contentAlignment = Alignment.Center) {
                Icon(Icons.Filled.Movie, contentDescription = null, tint = MaterialTheme.colorScheme.onSurfaceVariant, modifier = Modifier.size(40.dp))
            }
        }
    }
}

/**
 * v0.15.28: graphical empty state — a soft-wash medallion icon over
 * the message, replacing the bare grey one-liners the empty pages
 * used to show. [action] renders under the text when given (the
 * home scan-empty keeps its 添加视频 button there).
 */
@Composable
fun EmptyHint(
    icon: ImageVector,
    text: String,
    modifier: Modifier = Modifier,
    action: @Composable (() -> Unit)? = null
) {
    Column(
        modifier.fillMaxWidth().padding(vertical = 36.dp),
        horizontalAlignment = Alignment.CenterHorizontally
    ) {
        Box(
            Modifier.size(72.dp).clip(CircleShape)
                .background(MaterialTheme.colorScheme.primary.copy(alpha = 0.12f)),
            contentAlignment = Alignment.Center
        ) {
            Icon(icon, contentDescription = null, tint = MaterialTheme.colorScheme.primary, modifier = Modifier.size(34.dp))
        }
        Spacer(Modifier.height(14.dp))
        Text(text, color = MaterialTheme.colorScheme.onSurfaceVariant, fontSize = 14.sp, textAlign = TextAlign.Center)
        if (action != null) {
            Spacer(Modifier.height(14.dp))
            action()
        }
    }
}

/**
 * v0.11: the home recent grid learned the library rules — tapping a
 * poster opens its detail page, long-pressing plays directly. Episodes
 * open their show's detail; movies their own. The continue-watching row
 * keeps its v0.7 tap-to-play behaviour.
 */


/**
 * v0.14.7: what a poster long-press acts on. The kind menu used to
 * receive listOf(item) from the movie page and the home grid, so a
 * misclassified season （绝命毒师 sitting in 电影） had to be fixed
 * episode by episode. Grouping, in order:
 *  1. the pressed item's folder, when the folder coherently holds
 *     this show — at least 2 of its items parse to the same show
 *     name; for loose numbered files without SxxExx, most of the
 *     folder carrying episode numbers also counts (a mixed folder
 *     of unrelated movies deliberately does NOT group);
 *  2. the same show by parsed title across the library (same source);
 *  3. the item alone.
 */
fun longPressGroup(all: List<VideoItem>, item: VideoItem): Pair<String, List<VideoItem>> {
    val folder = HiddenPaths.folderOf(item.uri)
    val pressedShow = item.showName ?: Scanner.showNameOf(item.title)
    if (folder.isNotEmpty()) {
        val inFolder = all.filter { HiddenPaths.folderOf(it.uri) == folder }
        if (inFolder.size > 1) {
            if (pressedShow != null) {
                val group = inFolder.filter {
                    it.showName == pressedShow || Scanner.showNameOf(it.title) == pressedShow
                }
                if (group.size > 1) return pressedShow to group
            } else {
                val numbered = inFolder.filter {
                    Scanner.extractEpisodeNumber(it.title) != null
                }
                if (numbered.size > 1 && numbered.size * 2 >= inFolder.size) {
                    val label = Scanner.cleanTitle(folder.substringAfterLast('/'))
                        .ifEmpty { item.title }
                    return label to numbered
                }
            }
        }
    }
    if (pressedShow != null) {
        val group = all.filter {
            it.sourceId == item.sourceId &&
                (it.showName == pressedShow || Scanner.showNameOf(it.title) == pressedShow)
        }
        if (group.size > 1) return pressedShow to group
    }
    return item.title to listOf(item)
}


@Composable
fun HomeScreen(
    items: List<VideoItem>, progress: List<ProgressEntity>, scanning: Boolean, sources: List<MediaSource>,
    favorites: Set<String>, watchedOv: Map<String, Boolean>, progressAll: Map<String, ProgressEntity>,
    onPlay: (VideoItem) -> Unit,
    onOpenDetail: (DetailTarget) -> Unit,
    onOpenSearch: () -> Unit,
    ratings: Map<String, Int> = emptyMap(),
    // v0.14 (F): home carries a visible 添加 entry too (top-right +).
    onAdd: () -> Unit = {},
    // v0.14 (D): poster long-press now opens the item menu (direct
    // play lives on as its first entry) instead of playing instantly.
    onLongPressItems: (String, List<VideoItem>) -> Unit = { _, _ -> },
    scrollKey: String = "",
    savedScroll: Map<String, Pair<Int, Int>> = emptyMap(),
    onScrollSave: (String, Pair<Int, Int>) -> Unit = { _, _ -> },
    savedFilters: Map<String, Int> = emptyMap(),
    onFilterSave: (String, Int) -> Unit = { _, _ -> }
) {
    val tablet = LocalTabletMode.current
    val form = LocalWideForm.current
    val byUri = remember(items) { items.associateBy { it.uri } }
    var filter by remember { mutableIntStateOf(savedFilters[scrollKey] ?: FILTER_ALL) }
    val gridState = rememberLazyGridState(savedScroll[scrollKey]?.first ?: 0, savedScroll[scrollKey]?.second ?: 0)
    DisposableEffect(Unit) {
        onDispose {
            onScrollSave(scrollKey, gridState.firstVisibleItemIndex to gridState.firstVisibleItemScrollOffset)
            onFilterSave(scrollKey, filter)
        }
    }
    // v0.14.12: "最近添加" aggregates episodes into ONE card per show
    // (the 剧集 tab's unit) instead of spraying raw episodes — a
    // freshly scanned 26-episode series used to fill the whole grid
    // with cards titled "11", "12", "26"…. Movies stay individual;
    // a show sorts by its newest episode's mtime.
    // E1: derived lists are remembered on their inputs instead of
    // re-filtering/grouping/sorting the whole library per recompose.
    val recent: List<HomeEntry> = remember(items, filter, favorites, watchedOv, progressAll, ratings) {
        val movies = filterMovies(
            items.filter { it.kind != Kind.EPISODE }, filter, favorites, watchedOv, progressAll, ratings
        ).map { HomeEntry(it, it.title, yearOf(it.title), it.modified, null) }
        val shows = filterShows(
            groupShows(items.filter { it.kind == Kind.EPISODE }), filter, favorites, watchedOv, progressAll, ratings
        ).map { s ->
            HomeEntry(s.rep, s.name, "${s.episodes.size} 集", s.episodes.maxOfOrNull { it.modified } ?: 0L, s)
        }
        (movies + shows).sortedByDescending { it.sortKey }.take(30)
    }
    Column(Modifier.fillMaxSize().padding(horizontal = pageSidePadding())) {
        Spacer(Modifier.height(20.dp))
        Row(verticalAlignment = Alignment.CenterVertically) {
            // v0.14.1: the slogan rode next to the title,
            // bottom-aligned. v0.15.24 (user call): the brand
            // mark joins the header — the launcher icon itself
            // (white bolt on the brand orange-red) — and the
            // new slogan is longer than the old one, so it
            // moves to its own quiet line under the title.
            Row(Modifier.weight(1f), verticalAlignment = Alignment.CenterVertically) {
                Box(
                    Modifier.size(34.dp).clip(RoundedCornerShape(9.dp))
                        .background(Color(0xFFF85A0C)),
                    contentAlignment = Alignment.Center
                ) {
                    Icon(
                        painter = painterResource(R.drawable.ic_launcher_foreground),
                        contentDescription = null,
                        tint = Color.White,
                        modifier = Modifier.size(34.dp)
                    )
                }
                Spacer(Modifier.width(10.dp))
                Column {
                    Text(if (Prefs.isTv) "极播 TV 版" else "极播", color = MaterialTheme.colorScheme.onSurface, fontSize = 26.sp, fontWeight = FontWeight.Bold)
                    // TV 减法：标语行隐藏，货架提前一屏（TV-DESIGN.md）。
                    if (!Prefs.isTv) Text(
                        "一触即播，丝滑自在，快如闪电！",
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        fontSize = 12.sp
                    )
                }
            }
            // Full-library search entry (v0.11) — top-right of the home tab.
            Box(
                Modifier.size(40.dp).tvFocusRing(RoundedCornerShape(50)).clip(RoundedCornerShape(50)).background(MaterialTheme.colorScheme.surfaceVariant)
                    .clickable { onOpenSearch() },
                contentAlignment = Alignment.Center
            ) {
                Icon(Icons.Filled.Search, contentDescription = "搜索", tint = MaterialTheme.colorScheme.onSurface)
            }
            Spacer(Modifier.width(10.dp))
            // v0.14 (F): 添加 entry, same flat round-button language.
            Box(
                Modifier.size(40.dp).tvFocusRing(RoundedCornerShape(50)).clip(RoundedCornerShape(50)).background(MaterialTheme.colorScheme.primary)
                    .clickable { onAdd() },
                contentAlignment = Alignment.Center
            ) {
                Icon(Icons.Filled.Add, contentDescription = "添加", tint = MaterialTheme.colorScheme.onPrimary)
            }
        }
        if (scanning) {
            Spacer(Modifier.height(16.dp))
            LinearProgressIndicator(Modifier.fillMaxWidth(), color = MaterialTheme.colorScheme.primary)
        }
        val cont = remember(progress, byUri) {
            progress.mapNotNull { p -> byUri[p.uri]?.let { it to p } }
                .distinctBy { it.first.sourceId + "|" + it.first.uri }
        }
        if (cont.isNotEmpty()) {
            Spacer(Modifier.height(24.dp))
            Text("继续观看", color = MaterialTheme.colorScheme.onSurface, fontSize = 19.sp, fontWeight = FontWeight.Bold)
            Spacer(Modifier.height(12.dp))
            LazyRow(horizontalArrangement = Arrangement.spacedBy(14.dp)) {
                // v0.12.2: stable keys on every lazy container whose
                // dataset a rescan swaps wholesale (empty <-> populated):
                // identity survives the swap instead of pure positions.
                itemsIndexed(cont, key = { i, e -> "$i:${e.first.sourceId}|${e.first.uri}" }) { _, (item, p) ->
                    Column(Modifier.width(250.dp).tvFocusRing(RoundedCornerShape(16.dp)).clickable { onPlay(item) }) {
                        Box(Modifier.fillMaxWidth().height(140.dp).clip(RoundedCornerShape(16.dp))) {
                            PosterImage(item, sources, Modifier.fillMaxSize())
                            Icon(Icons.Filled.PlayArrow, contentDescription = null, tint = Color.White,
                                modifier = Modifier.align(Alignment.Center).size(44.dp))
                            LinearProgressIndicator(
                                progress = if (p.durationMs > 0) p.positionMs.toFloat() / p.durationMs else 0f,
                                color = MaterialTheme.colorScheme.primary, trackColor = Color(0x66000000),
                                modifier = Modifier.align(Alignment.BottomCenter).fillMaxWidth()
                            )
                        }
                        Spacer(Modifier.height(8.dp))
                        // v0.14.12: an episode resumes as "剧名 · S1 E11",
                        // not its bare file title ("11").
                        Text(
                            if (item.kind == Kind.EPISODE) {
                                "${item.showName ?: "剧集"} · S${item.season ?: "-"} E${item.episode ?: "-"}"
                            } else item.title,
                            color = MaterialTheme.colorScheme.onSurface, fontSize = 14.sp, maxLines = 1, overflow = TextOverflow.Ellipsis
                        )
                    }
                }
            }
        }
        Spacer(Modifier.height(24.dp))
        Text("最近添加", color = MaterialTheme.colorScheme.onSurface, fontSize = 19.sp, fontWeight = FontWeight.Bold)
        Spacer(Modifier.height(12.dp))
        FilterSegment(filter) { filter = it }
        Spacer(Modifier.height(12.dp))
        if (items.isEmpty() && !scanning) {
            // v0.14 (F): the empty home state guides straight into add.
            EmptyHint(Icons.Filled.Movie, "还没扫到视频文件，检查一下媒体源。") {
                TonalButton(onClick = onAdd) {
                    Icon(Icons.Filled.Add, contentDescription = null)
                    Spacer(Modifier.width(6.dp))
                    Text("添加视频", maxLines = 1, softWrap = false)
                }
            }
        } else if (recent.isEmpty()) {
            EmptyHint(Icons.Filled.Movie, "这个筛选下没有条目。")
        }
        LazyVerticalGrid(state = gridState, columns = posterGridCells(tablet, form), horizontalArrangement = Arrangement.spacedBy(12.dp), verticalArrangement = Arrangement.spacedBy(16.dp)) {
            itemsIndexed(recent, key = { i, e -> "$i:${e.item.sourceId}|${e.item.uri}" }) { _, entry ->
                val item = entry.item
                val show = entry.show
                BadgedPoster(
                    item = item, sources = sources,
                    watched = if (show != null) showWatched(show, watchedOv, progressAll)
                    else watchedOf(item, watchedOv, progressAll),
                    favorite = (show?.key ?: ItemState.key(item)) in favorites,
                    title = entry.title, sub = entry.sub,
                    onClick = {
                        onOpenDetail(
                            if (item.kind == Kind.EPISODE) {
                                DetailTarget.Show(item.showName ?: "剧集", item.sourceId)
                            } else DetailTarget.Movie(item)
                        )
                    },
                    onLongClick = {
                        if (item.kind == Kind.EPISODE) {
                            val eps = items.filter {
                                it.kind == Kind.EPISODE && it.showName == item.showName && it.sourceId == item.sourceId
                            }
                            onLongPressItems(item.showName ?: item.title, eps)
                        } else {
                            // v0.14.7: movies group like the movie
                            // page (a season misfiled as movies acts
                            // as one group, not episode by episode).
                            val (gLabel, group) = longPressGroup(items, item)
                            onLongPressItems(gLabel, group)
                        }
                    },
                    myRating = show?.episodes?.maxOfOrNull { ratings[ItemState.key(it)] ?: 0 }
                        ?: (ratings[ItemState.key(item)] ?: 0)
                )
            }
        }
    }
}

/** v0.14.12: one home-grid unit — a movie, or a whole show carried
 * by its representative episode (poster source / click target). */
private data class HomeEntry(
    val item: VideoItem,
    val title: String,
    val sub: String?,
    val sortKey: Long,
    val show: ShowGroup?
)


@Composable
fun MovieScreen(
    movies: List<VideoItem>, sources: List<MediaSource>,
    // v0.14.7: the full library, for long-press grouping (folder /
    // show mates may sit outside this page's movie filter).
    library: List<VideoItem> = movies,
    favorites: Set<String>, watchedOv: Map<String, Boolean>, progressAll: Map<String, ProgressEntity>,
    onOpenDetail: (DetailTarget) -> Unit,
    onPlay: (VideoItem) -> Unit,
    ratings: Map<String, Int> = emptyMap(),
    durations: Map<String, Long> = emptyMap(),
    // v0.14 (F): visible 添加 in the header (all states) + empty state.
    onAdd: () -> Unit = {},
    onLongPressItems: (String, List<VideoItem>) -> Unit = { _, _ -> },
    scrollKey: String = "",
    savedScroll: Map<String, Pair<Int, Int>> = emptyMap(),
    onScrollSave: (String, Pair<Int, Int>) -> Unit = { _, _ -> },
    savedFilters: Map<String, Int> = emptyMap(),
    onFilterSave: (String, Int) -> Unit = { _, _ -> }
) {
    val context = LocalContext.current
    val tablet = LocalTabletMode.current
    val form = LocalWideForm.current
    var filter by remember { mutableIntStateOf(savedFilters[scrollKey] ?: FILTER_ALL) }
    val gridState = rememberLazyGridState(savedScroll[scrollKey]?.first ?: 0, savedScroll[scrollKey]?.second ?: 0)
    DisposableEffect(Unit) {
        onDispose {
            onScrollSave(scrollKey, gridState.firstVisibleItemIndex to gridState.firstVisibleItemScrollOffset)
            onFilterSave(scrollKey, filter)
        }
    }
    // v0.14.4: sort key + direction persist per page (Prefs).
    var sort by remember { mutableIntStateOf(Prefs.pageSort(context, "movie").first) }
    var sortAsc by remember { mutableStateOf(Prefs.pageSort(context, "movie").second) }
    val shown = remember(movies, filter, favorites, watchedOv, progressAll, ratings, sort, sortAsc, durations) {
        sortMovies(
            context, filterMovies(movies, filter, favorites, watchedOv, progressAll, ratings),
            sort, ratings, durations, sortAsc
        )
    }
    Column(Modifier.fillMaxSize().padding(horizontal = pageSidePadding())) {
        Spacer(Modifier.height(20.dp))
        Row(verticalAlignment = Alignment.CenterVertically) {
            Text("电影", color = MaterialTheme.colorScheme.onSurface, fontSize = 24.sp, fontWeight = FontWeight.Bold, modifier = Modifier.weight(1f))
            TonalButton(onClick = onAdd) {
                Icon(Icons.Filled.Add, contentDescription = null)
                Spacer(Modifier.width(6.dp))
                Text("添加", maxLines = 1, softWrap = false)
            }
        }
        Spacer(Modifier.height(14.dp))
        Row(verticalAlignment = Alignment.CenterVertically) {
            FilterSegment(filter) { filter = it }
            Spacer(Modifier.weight(1f))
            SortMenuButton(sort, sortAsc) { picked ->
                // Picking the current key flips direction; a new key
                // starts in its default direction (Kodi-style).
                if (picked == sort) sortAsc = !sortAsc
                else {
                    sort = picked
                    sortAsc = sortDefaultAscending(picked)
                }
                Prefs.setPageSort(context, "movie", sort, sortAsc)
            }
        }
        Spacer(Modifier.height(8.dp))
        if (shown.isEmpty()) {
            Text("这个筛选下没有电影。", color = MaterialTheme.colorScheme.onSurfaceVariant, fontSize = 14.sp)
            Spacer(Modifier.height(12.dp))
            // v0.14 (F): every empty state on this page offers the add
            // flow directly (default kind for this page = 电影）.
            TonalButton(onClick = onAdd) {
                Icon(Icons.Filled.Add, contentDescription = null)
                Spacer(Modifier.width(6.dp))
                Text("添加电影", maxLines = 1, softWrap = false)
            }
        }
        LazyVerticalGrid(state = gridState, columns = posterGridCells(tablet, form), horizontalArrangement = Arrangement.spacedBy(12.dp), verticalArrangement = Arrangement.spacedBy(16.dp)) {
            itemsIndexed(shown, key = { i, item -> "$i:${item.sourceId}|${item.uri}" }) { _, item ->
                BadgedPoster(
                    item = item, sources = sources,
                    watched = watchedOf(item, watchedOv, progressAll),
                    favorite = ItemState.key(item) in favorites,
                    title = item.title, sub = yearOf(item.title),
                    onClick = { onOpenDetail(DetailTarget.Movie(item)) },
                    onLongClick = {
                        val (gLabel, group) = longPressGroup(library, item)
                        onLongPressItems(gLabel, group)
                    },
                    myRating = ratings[ItemState.key(item)] ?: 0
                )
            }
        }
    }
}


@Composable
fun ShowScreen(
    episodes: List<VideoItem>,
    sources: List<MediaSource>,
    favorites: Set<String>, watchedOv: Map<String, Boolean>, progressAll: Map<String, ProgressEntity>,
    onOpenShow: (ShowGroup) -> Unit,
    onPlay: (VideoItem, List<VideoItem>) -> Unit,
    ratings: Map<String, Int> = emptyMap(),
    durations: Map<String, Long> = emptyMap(),
    // v0.14 (F): visible 添加 in the header (all states) + empty state.
    onAdd: () -> Unit = {},
    onLongPressItems: (String, List<VideoItem>) -> Unit = { _, _ -> },
    scrollKey: String = "",
    savedScroll: Map<String, Pair<Int, Int>> = emptyMap(),
    onScrollSave: (String, Pair<Int, Int>) -> Unit = { _, _ -> },
    savedFilters: Map<String, Int> = emptyMap(),
    onFilterSave: (String, Int) -> Unit = { _, _ -> }
) {
    val context = LocalContext.current
    val tablet = LocalTabletMode.current
    val form = LocalWideForm.current
    var filter by remember { mutableIntStateOf(savedFilters[scrollKey] ?: FILTER_ALL) }
    val gridState = rememberLazyGridState(savedScroll[scrollKey]?.first ?: 0, savedScroll[scrollKey]?.second ?: 0)
    DisposableEffect(Unit) {
        onDispose {
            onScrollSave(scrollKey, gridState.firstVisibleItemIndex to gridState.firstVisibleItemScrollOffset)
            onFilterSave(scrollKey, filter)
        }
    }
    // v0.14.4: sort key + direction persist per page (Prefs).
    var sort by remember { mutableIntStateOf(Prefs.pageSort(context, "show").first) }
    var sortAsc by remember { mutableStateOf(Prefs.pageSort(context, "show").second) }
    val shown = remember(episodes, filter, favorites, watchedOv, progressAll, ratings, sort, sortAsc, durations) {
        sortShows(
            context, filterShows(groupShows(episodes), filter, favorites, watchedOv, progressAll, ratings),
            sort, ratings, durations, sortAsc
        )
    }
    Column(Modifier.fillMaxSize().padding(horizontal = pageSidePadding())) {
        Spacer(Modifier.height(20.dp))
        Row(verticalAlignment = Alignment.CenterVertically) {
            Text("剧集", color = MaterialTheme.colorScheme.onSurface, fontSize = 24.sp, fontWeight = FontWeight.Bold, modifier = Modifier.weight(1f))
            TonalButton(onClick = onAdd) {
                Icon(Icons.Filled.Add, contentDescription = null)
                Spacer(Modifier.width(6.dp))
                Text("添加", maxLines = 1, softWrap = false)
            }
        }
        Spacer(Modifier.height(14.dp))
        Row(verticalAlignment = Alignment.CenterVertically) {
            FilterSegment(filter) { filter = it }
            Spacer(Modifier.weight(1f))
            SortMenuButton(sort, sortAsc) { picked ->
                if (picked == sort) sortAsc = !sortAsc
                else {
                    sort = picked
                    sortAsc = sortDefaultAscending(picked)
                }
                Prefs.setPageSort(context, "show", sort, sortAsc)
            }
        }
        Spacer(Modifier.height(8.dp))
        if (shown.isEmpty()) {
            Text("这个筛选下没有剧集。", color = MaterialTheme.colorScheme.onSurfaceVariant, fontSize = 14.sp)
            Spacer(Modifier.height(12.dp))
            // v0.14 (F): every empty state on this page offers the add
            // flow directly (default kind for this page = 剧集） — the
            // user's screenshot case: a filter with zero shows used to
            // dead-end here with no way to add anything.
            TonalButton(onClick = onAdd) {
                Icon(Icons.Filled.Add, contentDescription = null)
                Spacer(Modifier.width(6.dp))
                Text("添加剧集", maxLines = 1, softWrap = false)
            }
        }
        LazyVerticalGrid(state = gridState, columns = posterGridCells(tablet, form), horizontalArrangement = Arrangement.spacedBy(12.dp), verticalArrangement = Arrangement.spacedBy(16.dp)) {
            itemsIndexed(shown, key = { i, show -> "$i:${show.key}" }) { _, show ->
                BadgedPoster(
                    item = show.rep, sources = sources,
                    watched = showWatched(show, watchedOv, progressAll),
                    favorite = show.key in favorites,
                    title = show.name, sub = "${show.episodes.size} 集",
                    onClick = { onOpenShow(show) },
                    onLongClick = { onLongPressItems(show.name, show.episodes) },
                    myRating = show.episodes.maxOfOrNull { ratings[ItemState.key(it)] ?: 0 } ?: 0
                )
            }
        }
    }
}


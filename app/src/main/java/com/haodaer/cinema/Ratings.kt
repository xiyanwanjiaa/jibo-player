package com.haodaer.cinema

import com.haodaer.cinema.core.Prefs
import com.haodaer.cinema.core.VideoItem
import com.haodaer.cinema.core.Kind

import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.grid.GridCells
import androidx.compose.foundation.lazy.grid.GridItemSpan
import androidx.compose.foundation.lazy.grid.LazyVerticalGrid
import androidx.compose.foundation.lazy.grid.items
import androidx.compose.foundation.lazy.grid.rememberLazyGridState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Star
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp

/**
 * v0.14.3 评分 tab + 夯爆了 hall page. Pure presentation over the
 * existing ItemState.ratings store (key = sourceId|uri → 1..5, set
 * from the detail pages since v0.12) — no new storage. Every rated
 * movie and every rated EPISODE resolves to one entry; an episode
 * entry wears its show's poster, opens the show's detail page, and
 * long-press plays that episode (CinemaRoot's playlistFor rebuilds
 * the show queue around it), matching the detail page's 「我的高分集」
 * 口径. Within a star group: most recently watched first
 * (progress.lastWatched), falling back to item add time — the ratings
 * store keeps no timestamp of its own.
 *
 * The 5-star group does NOT appear in the tab's group list: it lives
 * behind the 夯爆了 hall entry card at the top and gets its own
 * full-screen page (HaoScreen), which is a child of this tab, not a
 * seventh tab.
 */
class RatedEntry(
    val stars: Int,
    val posterItem: VideoItem,
    val title: String,
    val sub: String?,
    val target: DetailTarget,
    val playItem: VideoItem,
    val favorite: Boolean,
    val lastWatched: Long,
    val added: Long
)

private fun ratedEntries(
    items: List<VideoItem>,
    ratings: Map<String, Int>,
    favorites: Set<String>,
    progressAll: Map<String, ProgressEntity>
): List<RatedEntry> {
    val showByEpUri = HashMap<String, ShowGroup>()
    groupShows(items.filter { it.kind == Kind.EPISODE })
        .forEach { g -> g.episodes.forEach { showByEpUri[it.uri] = g } }
    val out = ArrayList<RatedEntry>()
    for (item in items) {
        val stars = ratings[ItemState.key(item)] ?: 0
        if (stars <= 0) continue
        val watched = progressAll[item.uri]?.lastWatched ?: 0L
        if (item.kind == Kind.MOVIE) {
            out += RatedEntry(
                stars, item, item.title, yearOf(item.title),
                DetailTarget.Movie(item), item,
                ItemState.key(item) in favorites, watched, item.modified
            )
        } else {
            val g = showByEpUri[item.uri]
            val showName = g?.name ?: item.showName ?: "剧集"
            val epLabel = item.episode?.let { "第 $it 集" }
            out += RatedEntry(
                stars, g?.rep ?: item, item.title,
                if (epLabel != null) "$showName · $epLabel" else showName,
                DetailTarget.Show(showName, item.sourceId), item,
                (g?.key ?: ItemState.key(item)) in favorites, watched, item.modified
            )
        }
    }
    return out.sortedWith(
        compareByDescending<RatedEntry> { it.lastWatched }.thenByDescending { it.added }
    )
}

@Composable
private fun RatedCell(
    entry: RatedEntry,
    sources: List<MediaSource>,
    watchedOv: Map<String, Boolean>,
    progressAll: Map<String, ProgressEntity>,
    onOpenDetail: (DetailTarget) -> Unit,
    onPlay: (VideoItem) -> Unit
) {
    BadgedPoster(
        item = entry.posterItem, sources = sources,
        watched = watchedOf(entry.playItem, watchedOv, progressAll),
        favorite = entry.favorite,
        title = entry.title, sub = entry.sub,
        onClick = { onOpenDetail(entry.target) },
        onLongClick = { onPlay(entry.playItem) },
        myRating = entry.stars
    )
}

/** Group header inside the ratings grid: stars + the user's own word. */
@Composable
private fun GroupHeader(stars: Int, count: Int) {
    Row(
        verticalAlignment = Alignment.CenterVertically,
        modifier = Modifier.padding(top = 6.dp, bottom = 2.dp)
    ) {
        Text(
            "★".repeat(stars), color = Color(0xFFFFCA28),
            fontSize = 15.sp, fontWeight = FontWeight.Bold
        )
        Spacer(Modifier.width(8.dp))
        Text(
            ratingWord(stars) ?: "", color = MaterialTheme.colorScheme.onSurface,
            fontSize = 17.sp, fontWeight = FontWeight.Bold
        )
        Spacer(Modifier.width(8.dp))
        Text(
            "$count 条", color = MaterialTheme.colorScheme.onSurfaceVariant, fontSize = 12.sp
        )
    }
}

@Composable
fun RatingsScreen(
    items: List<VideoItem>,
    sources: List<MediaSource>,
    ratings: Map<String, Int>,
    favorites: Set<String>,
    watchedOv: Map<String, Boolean>,
    progressAll: Map<String, ProgressEntity>,
    onOpenDetail: (DetailTarget) -> Unit,
    onPlay: (VideoItem) -> Unit,
    onOpenHao: () -> Unit,
    scrollKey: String = "",
    savedScroll: Map<String, Pair<Int, Int>> = emptyMap(),
    onScrollSave: (String, Pair<Int, Int>) -> Unit = { _, _ -> },
) {
    val tablet = LocalTabletMode.current
    val form = LocalWideForm.current
    val gridState = rememberLazyGridState(savedScroll[scrollKey]?.first ?: 0, savedScroll[scrollKey]?.second ?: 0)
    androidx.compose.runtime.DisposableEffect(Unit) {
        onDispose { onScrollSave(scrollKey, gridState.firstVisibleItemIndex to gridState.firstVisibleItemScrollOffset) }
    }
    val entries = remember(items, ratings, favorites, progressAll) {
        ratedEntries(items, ratings, favorites, progressAll)
    }
    // Bug-hunt E1: derived groupings ride the same remember as
    // entries instead of re-filtering on every recomposition.
    val haoCount = remember(entries) { entries.count { it.stars == 5 } }
    val groups = remember(entries) {
        listOf(4, 3, 2, 1).map { s -> s to entries.filter { it.stars == s } }
            .filter { it.second.isNotEmpty() }
    }
    Column(Modifier.fillMaxSize().padding(horizontal = pageSidePadding())) {
        Spacer(Modifier.height(20.dp))
        Text(
            "评分", color = MaterialTheme.colorScheme.onSurface,
            fontSize = 24.sp, fontWeight = FontWeight.Bold
        )
        Spacer(Modifier.height(14.dp))
        // 夯爆了 hall entry — the whole 5-star tier lives behind this
        // card, never in the group list below.
        Row(
            Modifier.fillMaxWidth().tvGlassCard(RoundedCornerShape(16.dp))
                .tvFocusRing(RoundedCornerShape(16.dp)).clip(RoundedCornerShape(16.dp))
                .background(MaterialTheme.colorScheme.surface)
                .clickable { onOpenHao() }
                .padding(horizontal = 16.dp, vertical = 14.dp),
            verticalAlignment = Alignment.CenterVertically
        ) {
            Icon(
                Icons.Filled.Star, contentDescription = null,
                tint = Color(0xFFFFCA28), modifier = Modifier.size(30.dp)
            )
            Spacer(Modifier.width(12.dp))
            Column(Modifier.weight(1f)) {
                Text(
                    "夯爆了", color = MaterialTheme.colorScheme.onSurface,
                    fontSize = 20.sp, fontWeight = FontWeight.Bold
                )
                Text(
                    "五星殿堂 · 已收录 $haoCount 条",
                    color = MaterialTheme.colorScheme.onSurfaceVariant, fontSize = 12.sp
                )
            }
            Text("›", color = MaterialTheme.colorScheme.onSurfaceVariant, fontSize = 22.sp)
        }
        Spacer(Modifier.height(10.dp))
        // One fixed content slot for the three data states (the
        // v0.12.3 lesson: states are branches, never early returns
        // that reshape the tree under a running composition).
        when {
            entries.isEmpty() -> Column {
                Spacer(Modifier.height(30.dp))
                Text(
                    "还没打过分", color = MaterialTheme.colorScheme.onSurface,
                    fontSize = 17.sp, fontWeight = FontWeight.Bold
                )
                Spacer(Modifier.height(6.dp))
                Text(
                    if (Prefs.isTv) "去详情页点星星打分，五星进殿堂。" else "去任意一部影片的详情页，点星星给它打分——打过分的电影和单集都会收进这里，五星的进「夯爆了」殿堂。",
                    color = MaterialTheme.colorScheme.onSurfaceVariant, fontSize = 13.sp
                )
            }
            groups.isEmpty() -> EmptyHint(
                Icons.Filled.Star,
                "其余档位还没有条目，好东西都在「夯爆了」里。"
            )
            else -> LazyVerticalGrid(
                state = gridState,
                columns = posterGridCells(tablet, form),
                horizontalArrangement = Arrangement.spacedBy(12.dp),
                verticalArrangement = Arrangement.spacedBy(16.dp),
                modifier = Modifier.fillMaxSize()
            ) {
                for ((stars, group) in groups) {
                    item(span = { GridItemSpan(maxLineSpan) }) {
                        GroupHeader(stars, group.size)
                    }
                    items(group, key = { it.playItem.sourceId + "|" + it.playItem.uri }) { entry ->
                        RatedCell(entry, sources, watchedOv, progressAll, onOpenDetail, onPlay)
                    }
                }
                item(span = { GridItemSpan(maxLineSpan) }) { Spacer(Modifier.height(8.dp)) }
            }
        }
    }
}

/** The 夯爆了 hall: full-screen 2:3 poster wall of 5-star entries only. */
@Composable
fun HaoScreen(
    items: List<VideoItem>,
    sources: List<MediaSource>,
    ratings: Map<String, Int>,
    favorites: Set<String>,
    watchedOv: Map<String, Boolean>,
    progressAll: Map<String, ProgressEntity>,
    onBack: () -> Unit,
    onOpenDetail: (DetailTarget) -> Unit,
    onPlay: (VideoItem) -> Unit,
    scrollKey: String = "",
    savedScroll: Map<String, Pair<Int, Int>> = emptyMap(),
    onScrollSave: (String, Pair<Int, Int>) -> Unit = { _, _ -> },
) {
    val tablet = LocalTabletMode.current
    val form = LocalWideForm.current
    val gridState = rememberLazyGridState(savedScroll[scrollKey]?.first ?: 0, savedScroll[scrollKey]?.second ?: 0)
    androidx.compose.runtime.DisposableEffect(Unit) {
        onDispose { onScrollSave(scrollKey, gridState.firstVisibleItemIndex to gridState.firstVisibleItemScrollOffset) }
    }
    val entries = remember(items, ratings, favorites, progressAll) {
        ratedEntries(items, ratings, favorites, progressAll).filter { it.stars == 5 }
    }
    Column(Modifier.fillMaxSize().padding(horizontal = pageSidePadding())) {
        Spacer(Modifier.height(16.dp))
        Text(
            "‹ 返回", color = MaterialTheme.colorScheme.primary, fontSize = 17.sp,
            modifier = Modifier.clickable { onBack() }.padding(vertical = 4.dp)
        )
        Row(verticalAlignment = Alignment.CenterVertically) {
            Icon(
                Icons.Filled.Star, contentDescription = null,
                tint = Color(0xFFFFCA28), modifier = Modifier.size(28.dp)
            )
            Spacer(Modifier.width(8.dp))
            Text(
                "夯爆了", color = MaterialTheme.colorScheme.onSurface,
                fontSize = 24.sp, fontWeight = FontWeight.Bold
            )
            Spacer(Modifier.width(10.dp))
            Text(
                "共 ${entries.size} 条 · 全部五星",
                color = MaterialTheme.colorScheme.onSurfaceVariant, fontSize = 13.sp
            )
        }
        Spacer(Modifier.height(14.dp))
        when {
            entries.isEmpty() -> EmptyHint(
                Icons.Filled.Star,
                "还没有五星条目。在详情页给喜欢的片子打满五星，它就会进这里。"
            )
            else -> LazyVerticalGrid(
                state = gridState,
                columns = posterGridCells(tablet, form),
                horizontalArrangement = Arrangement.spacedBy(12.dp),
                verticalArrangement = Arrangement.spacedBy(16.dp),
                modifier = Modifier.fillMaxSize()
            ) {
                items(entries, key = { it.playItem.sourceId + "|" + it.playItem.uri }) { entry ->
                    RatedCell(entry, sources, watchedOv, progressAll, onOpenDetail, onPlay)
                }
                item(span = { GridItemSpan(maxLineSpan) }) { Spacer(Modifier.height(8.dp)) }
            }
        }
    }
}

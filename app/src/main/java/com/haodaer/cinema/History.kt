package com.haodaer.cinema
import com.haodaer.cinema.core.VideoItem
import com.haodaer.cinema.core.Kind

import android.widget.Toast
import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.History
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.text.SimpleDateFormat
import java.util.Calendar
import java.util.Date
import java.util.Locale

/**
 * v0.12 观看历史 page. Data basis: the Room progress table — every row
 * with lastWatched > 0, newest first. The progress table's primary key
 * is the item uri, so re-watching a title can never duplicate a row:
 * the row just moves to the top with the freshest timestamp.
 *
 * Deletion 口径： single-row delete goes through ProgressDao.delete and
 * 清空历史 through ProgressDao.clearAll — the exact same DAO calls the
 * Mine page's 「清除观看记录」 uses (MainScreen wires both to clearAll).
 * onChanged lets MainScreen reload its continue-watching state.
 */
private fun friendlyTime(ts: Long): String {
    val cal = Calendar.getInstance().apply { timeInMillis = ts }
    val now = Calendar.getInstance()
    val hm = SimpleDateFormat("HH:mm", Locale.CHINA).format(Date(ts))
    val sameDay = cal.get(Calendar.YEAR) == now.get(Calendar.YEAR) &&
        cal.get(Calendar.DAY_OF_YEAR) == now.get(Calendar.DAY_OF_YEAR)
    val yesterday = Calendar.getInstance().apply {
        timeInMillis = now.timeInMillis
        add(Calendar.DAY_OF_YEAR, -1)
    }
    val isYesterday = cal.get(Calendar.YEAR) == yesterday.get(Calendar.YEAR) &&
        cal.get(Calendar.DAY_OF_YEAR) == yesterday.get(Calendar.DAY_OF_YEAR)
    return when {
        sameDay -> "今天 $hm"
        isYesterday -> "昨天 $hm"
        cal.get(Calendar.YEAR) == now.get(Calendar.YEAR) ->
            SimpleDateFormat("MM-dd HH:mm", Locale.CHINA).format(Date(ts))
        else -> SimpleDateFormat("yyyy-MM-dd HH:mm", Locale.CHINA).format(Date(ts))
    }
}

private fun fmtClock(ms: Long): String {
    val s = (ms / 1000).coerceAtLeast(0)
    val h = s / 3600
    val m = (s % 3600) / 60
    val sec = s % 60
    return if (h > 0) String.format("%d:%02d:%02d", h, m, sec)
    else String.format("%02d:%02d", m, sec)
}

@OptIn(ExperimentalFoundationApi::class)
@Composable
fun HistoryScreen(
    items: List<VideoItem>,
    sources: List<MediaSource>,
    onBack: () -> Unit,
    onPlay: (VideoItem, Long) -> Unit,
    onChanged: () -> Unit
) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val dao = remember { AppDb.get(context).progressDao() }
    var rows by remember { mutableStateOf<List<ProgressEntity>>(emptyList()) }
    var loaded by remember { mutableStateOf(false) }

    // Bug-hunt E4/E1: reload generation (delete/clear racing the
    // initial load must not resurrect stale rows) and a by-uri map
    // so each row stops linear-scanning the whole library on every
    // recomposition (first match wins, same as the old firstOrNull).
    var reloadGen by remember { mutableIntStateOf(0) }
    val itemByUri = remember(items) {
        val m = HashMap<String, VideoItem>(items.size)
        for (it in items) if (it.uri !in m) m[it.uri] = it
        m
    }
    suspend fun reload() {
        val gen = ++reloadGen
        // v0.12.1: guarded — a DB read failure shows the empty state
        // instead of crashing through the LaunchedEffect below.
        try {
            val fresh = withContext(Dispatchers.IO) {
                // v0.14.7: history reads the progress table directly,
                // bypassing LibraryRules — folder-excluded items must
                // disappear here too (their progress rows stay put;
                // restoring the path brings the entries back).
                dao.all().filter {
                    it.lastWatched > 0 && !HiddenPaths.isExcluded(context, it.uri)
                }.sortedByDescending { it.lastWatched }
            }
            if (gen == reloadGen) rows = fresh
        } catch (e: Exception) {
            if (e is kotlinx.coroutines.CancellationException) throw e
        }
        if (gen == reloadGen) loaded = true
    }
    // v0.15.99: clear-history asks first (audit UI M5) — it wipes
    // the whole progress table, resume positions included.
    var pendingClearHistory by remember { mutableStateOf(false) }
    LaunchedEffect(Unit) { reload() }

    // v0.16.7: WideContent — tablet mode caps the column.
    val tablet = LocalTabletMode.current
    val form = LocalWideForm.current
    Column(Modifier.wideContentMax(tablet, form).padding(horizontal = pageSidePadding())) {
        Spacer(Modifier.height(16.dp))
        Row(verticalAlignment = Alignment.CenterVertically) {
            Text(
                "‹ 返回", color = MaterialTheme.colorScheme.primary, fontSize = 17.sp,
                modifier = Modifier.weight(1f)
                    .clickable { onBack() }
                    .padding(vertical = 4.dp)
            )
            if (rows.isNotEmpty()) {
                TextButton(onClick = { pendingClearHistory = true }) {
                    Text("清空历史", color = MaterialTheme.colorScheme.error, fontSize = 14.sp)
                }
            }
        }
        if (pendingClearHistory) {
            AlertDialog(
                onDismissRequest = { pendingClearHistory = false },
                title = { Text("清空观看历史？") },
                text = { Text("全部观看历史和续播进度都会被清除，不可恢复。") },
                confirmButton = {
                    TextButton(onClick = {
                        pendingClearHistory = false
                        scope.launch {
                            withContext(Dispatchers.IO) { dao.clearAll() }
                            reload()
                            onChanged()
                            Toast.makeText(context, "观看历史已清空", Toast.LENGTH_SHORT).show()
                        }
                    }) { Text("确定清空", color = MaterialTheme.colorScheme.error) }
                },
                dismissButton = {
                    TextButton(onClick = { pendingClearHistory = false }) { Text("取消") }
                }
            )
        }
        Text("观看历史", color = MaterialTheme.colorScheme.onSurface, fontSize = 22.sp)
        Spacer(Modifier.height(6.dp))
        Text(
            "按上次观看时间排序；点一条续播，长按删除单条。",
            color = MaterialTheme.colorScheme.onSurfaceVariant, fontSize = 13.sp
        )
        Spacer(Modifier.height(16.dp))
        // v0.12.3: ONE stable composition tree for all three data
        // states. v0.12's two return@Column exits above the LazyColumn
        // flipped this Column's group shape the moment reload() landed
        // (loaded false->true, rows empty->N): the recomposition that
        // delivered the data also had to swap a short early-exit tree
        // for the full one, and the Composer's group stack came up
        // short — Stack.pop on empty -> IndexOutOfBoundsException
        // (-1 / length 0) in ComposerImpl.exitGroup, the user-confirmed
        // crash on opening this page. The states are now content
        // branches at one fixed slot; reload/delete/clear only change
        // the data, never the tree's shape.
        when {
            !loaded -> Text("正在加载…", color = MaterialTheme.colorScheme.onSurfaceVariant, fontSize = 14.sp)
            rows.isEmpty() -> EmptyHint(Icons.Filled.History, "还没有观看记录。")
            else -> LazyColumn(Modifier.fillMaxSize()) {
            // v0.12.2: item-based items() — the old count+key form
            // indexed the captured rows list by position, the same Lazy
            // crash shape as the detail page's episode list had.
            items(rows, key = { it.uri }) { row ->
                val item = itemByUri[row.uri]
                    ?: VideoItem(row.uri, row.title, Kind.MOVIE, null, null, null, 0L, "")
                val pct = if (row.durationMs > 0) {
                    (row.positionMs.toFloat() / row.durationMs).coerceIn(0f, 1f)
                } else 0f
                Row(
                    Modifier.fillMaxWidth().clip(RoundedCornerShape(16.dp))
                        .background(MaterialTheme.colorScheme.surface)
                        .combinedClickable(
                            onClick = { onPlay(item, row.positionMs) },
                            onLongClick = {
                                scope.launch {
                                    withContext(Dispatchers.IO) { dao.delete(row.uri) }
                                    reload()
                                    onChanged()
                                    Toast.makeText(context, "已删除这条历史", Toast.LENGTH_SHORT).show()
                                }
                            }
                        )
                        .padding(12.dp),
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    PosterImage(
                        item, sources,
                        Modifier.width(46.dp).aspectRatio(2f / 3f).clip(RoundedCornerShape(8.dp))
                    )
                    Spacer(Modifier.width(12.dp))
                    Column(Modifier.weight(1f)) {
                        Text(
                            row.title, color = MaterialTheme.colorScheme.onSurface,
                            fontSize = 14.sp, maxLines = 1, overflow = TextOverflow.Ellipsis
                        )
                        Spacer(Modifier.height(3.dp))
                        Text(
                            friendlyTime(row.lastWatched),
                            color = MaterialTheme.colorScheme.onSurfaceVariant, fontSize = 12.sp
                        )
                        Spacer(Modifier.height(6.dp))
                        LinearProgressIndicator(
                            progress = pct,
                            modifier = Modifier.fillMaxWidth().height(4.dp).clip(RoundedCornerShape(2.dp)),
                            color = MaterialTheme.colorScheme.primary,
                            trackColor = MaterialTheme.colorScheme.surfaceVariant
                        )
                        Spacer(Modifier.height(4.dp))
                        Text(
                            "看到 ${fmtClock(row.positionMs)} / 共 ${fmtClock(row.durationMs)}",
                            color = MaterialTheme.colorScheme.onSurfaceVariant, fontSize = 12.sp
                        )
                    }
                }
                Spacer(Modifier.height(10.dp))
            }
            item { Spacer(Modifier.height(16.dp)) }
            }
        }
    }
}

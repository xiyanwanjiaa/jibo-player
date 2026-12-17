package com.haodaer.cinema.cast

import android.content.Context
import com.haodaer.cinema.TvDensity
import com.haodaer.cinema.pageSidePadding
import android.content.Intent
import android.os.Bundle
import android.widget.Toast
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.ArrowBack
import androidx.compose.material.icons.filled.Cast
import androidx.compose.material.icons.filled.Pause
import androidx.compose.material.icons.filled.PlayArrow
import androidx.compose.material.icons.filled.Refresh
import androidx.compose.material.icons.filled.Tv
import androidx.compose.material.icons.filled.VolumeUp
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Slider
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateListOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.haodaer.cinema.CinemaThemes
import com.haodaer.cinema.JiboTypography
import com.haodaer.cinema.wideContentMax
import com.haodaer.cinema.core.Prefs
import kotlinx.coroutines.launch

/**
 * Cast picker + controller (v0.16). Opened from a player page's
 * 投屏 chip with the current item and position; with a session
 * already running it opens straight into the controller. Closing
 * this screen does NOT end the cast — the foreground service
 * keeps it alive; 停止投屏 is the explicit end (and hands the
 * position back to the player page for local resume).
 */
class CastActivity : ComponentActivity() {
    override fun attachBaseContext(newBase: Context) {
        super.attachBaseContext(TvDensity.wrap(newBase))
    }

    companion object {
        private const val EXTRA_URI = "cast_uri"
        private const val EXTRA_TITLE = "cast_title"
        private const val EXTRA_POSITION = "cast_position"

        fun intent(
            context: Context, uri: String, title: String, positionMs: Long
        ): Intent = Intent(context, CastActivity::class.java)
            .putExtra(EXTRA_URI, uri)
            .putExtra(EXTRA_TITLE, title)
            .putExtra(EXTRA_POSITION, positionMs)
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val itemUri = intent.getStringExtra(EXTRA_URI) ?: ""
        val title = intent.getStringExtra(EXTRA_TITLE) ?: ""
        val positionMs = intent.getLongExtra(EXTRA_POSITION, 0L)
        val themeId = Prefs.themeId(this)
        setContent {
            MaterialTheme(
                colorScheme = CinemaThemes.byId(themeId).scheme,
                typography = JiboTypography
            ) {
                Surface(Modifier.fillMaxSize()) {
                    CastScreen(itemUri, title, positionMs) { finish() }
                }
            }
        }
    }
}

@Composable
private fun CastScreen(
    itemUri: String,
    title: String,
    positionMs: Long,
    onClose: () -> Unit
) {
    val session by CastSession.state.collectAsState()
    if (session.active && (itemUri.isBlank() || session.uri == itemUri)) {
        CastController(session, onClose)
    } else {
        CastPicker(itemUri, title, positionMs, onClose)
    }
}

@Composable
private fun CastPicker(
    itemUri: String,
    title: String,
    positionMs: Long,
    onClose: () -> Unit
) {
    val context = LocalContext.current
    // v0.16.7: this activity lives outside CinemaRoot's
    // CompositionLocal, so it reads the tablet pref directly.
    val tablet = Prefs.tabletMode(context)
    val scope = rememberCoroutineScope()
    val devices = remember { mutableStateListOf<CastDevice>() }
    var searching by remember { mutableStateOf(false) }
    var searched by remember { mutableStateOf(false) }
    var searchKey by remember { mutableStateOf(0) }
    var pending by remember { mutableStateOf<Pair<CastDevice, List<String>>?>(null) }
    var starting by remember { mutableStateOf(false) }

    LaunchedEffect(searchKey) {
        searching = true
        searched = false
        CastDiscovery.discover(context, rounds = 3) { d ->
            if (devices.none { it.udn == d.udn }) devices += d
        }
        searching = false
        searched = true
    }

    Column(Modifier.wideContentMax(tablet).padding(horizontal = pageSidePadding())) {
        Spacer(Modifier.height(12.dp))
        Row(verticalAlignment = Alignment.CenterVertically) {
            IconButton(onClick = onClose) {
                Icon(Icons.Filled.ArrowBack, contentDescription = "返回")
            }
            Text("投屏", fontSize = 20.sp, fontWeight = FontWeight.Bold)
        }
        Text(
            title,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            fontSize = 14.sp,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis
        )
        Spacer(Modifier.height(16.dp))
        if (searching && devices.isEmpty()) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                CircularProgressIndicator()
                Spacer(Modifier.width(14.dp))
                Text("正在搜索电视…", fontSize = 15.sp)
            }
        }
        LazyColumn(Modifier.weight(1f)) {
            items(devices, key = { it.udn }) { dev ->
                Row(
                    Modifier.fillMaxWidth()
                        .clickable(enabled = !starting) {
                            scope.launch {
                                val warnings =
                                    CastSession.assess(context, dev, itemUri)
                                pending = dev to warnings
                            }
                        }
                        .padding(vertical = 14.dp),
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Icon(
                        Icons.Filled.Tv, contentDescription = null,
                        tint = MaterialTheme.colorScheme.primary
                    )
                    Spacer(Modifier.width(14.dp))
                    Text(dev.name, fontSize = 16.sp)
                }
            }
        }
        if (searched && devices.isEmpty() && !searching) {
            Text(
                "没找到可投屏的电视。请确认：电视开着、电视和手机连同一个 Wi-Fi、" +
                    "路由器没开 AP 隔离。部分新款电视默认不开放 DLNA 接收。",
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                fontSize = 13.sp
            )
            Spacer(Modifier.height(12.dp))
            Button(
                onClick = { devices.clear(); searchKey++ },
                modifier = Modifier.fillMaxWidth()
            ) {
                Icon(Icons.Filled.Refresh, contentDescription = null)
                Spacer(Modifier.width(8.dp))
                Text("重新搜索")
            }
            Spacer(Modifier.height(16.dp))
        }
    }

    pending?.let { (dev, warnings) ->
        AlertDialog(
            onDismissRequest = { if (!starting) pending = null },
            containerColor = MaterialTheme.colorScheme.surface,
            title = { Text("投到「${dev.name}」？") },
            text = {
                Text(
                    if (warnings.isEmpty()) {
                        "电视会通过本机代理读取这部影片，播放期间请别关极播、别断 Wi-Fi。"
                    } else {
                        warnings.joinToString("\n")
                    },
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
            },
            confirmButton = {
                TextButton(
                    enabled = !starting,
                    onClick = {
                        scope.launch {
                            starting = true
                            val ok = CastSession.start(
                                context, dev, itemUri, title, positionMs
                            )
                            starting = false
                            pending = null
                            if (!ok) {
                                Toast.makeText(
                                    context, "投屏失败：电视没有响应",
                                    Toast.LENGTH_SHORT
                                ).show()
                            }
                        }
                    }
                ) { Text(if (starting) "正在连接…" else "开始投屏") }
            },
            dismissButton = {
                TextButton(
                    enabled = !starting,
                    onClick = { pending = null }
                ) { Text("取消") }
            }
        )
    }
}

@Composable
private fun CastController(session: CastUiState, onClose: () -> Unit) {
    val context = LocalContext.current
    // v0.16.7: same direct pref read as CastPicker above.
    val tablet = Prefs.tabletMode(context)
    var scrubbing by remember { mutableStateOf<Float?>(null) }
    val shownPos = scrubbing ?: session.positionMs.toFloat()
    val statusText = when {
        session.linkLost -> "与电视的连接中断"
        session.transport == "PLAYING" -> "播放中"
        session.transport == "PAUSED_PLAYBACK" -> "已暂停"
        session.transport == "TRANSITIONING" -> "正在缓冲…"
        session.transport == "STOPPED" -> "电视端已停止"
        else -> session.transport
    }
    Column(Modifier.wideContentMax(tablet).padding(horizontal = pageSidePadding())) {
        Spacer(Modifier.height(12.dp))
        Row(verticalAlignment = Alignment.CenterVertically) {
            IconButton(onClick = onClose) {
                Icon(Icons.Filled.ArrowBack, contentDescription = "返回")
            }
            Text("投屏中", fontSize = 20.sp, fontWeight = FontWeight.Bold)
        }
        Spacer(Modifier.height(8.dp))
        Text(
            session.title,
            fontSize = 16.sp,
            maxLines = 2,
            overflow = TextOverflow.Ellipsis
        )
        Text(
            "「${session.deviceName}」 · $statusText",
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            fontSize = 13.sp
        )
        Spacer(Modifier.height(28.dp))
        if (session.durationMs > 0) {
            Slider(
                value = shownPos.coerceIn(0f, session.durationMs.toFloat()),
                onValueChange = { scrubbing = it },
                onValueChangeFinished = {
                    scrubbing?.let { CastSession.seekTo(it.toLong()) }
                    scrubbing = null
                },
                valueRange = 0f..session.durationMs.toFloat()
            )
            Row(Modifier.fillMaxWidth()) {
                Text(
                    CastControl.formatHms(shownPos.toLong()),
                    fontSize = 12.sp,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
                Spacer(Modifier.weight(1f))
                Text(
                    CastControl.formatHms(session.durationMs),
                    fontSize = 12.sp,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
            }
        } else {
            Text(
                "电视未报告进度",
                fontSize = 12.sp,
                color = MaterialTheme.colorScheme.onSurfaceVariant
            )
        }
        Spacer(Modifier.height(20.dp))
        Row(verticalAlignment = Alignment.CenterVertically) {
            Button(onClick = { CastSession.togglePlayPause() }) {
                Icon(
                    if (session.transport == "PLAYING") Icons.Filled.Pause
                    else Icons.Filled.PlayArrow,
                    contentDescription = null
                )
                Spacer(Modifier.width(8.dp))
                Text(if (session.transport == "PLAYING") "暂停" else "播放")
            }
            Spacer(Modifier.width(12.dp))
            TextButton(onClick = {
                CastSession.stop(context)
                onClose()
            }) {
                Text("停止并回本机播放", color = MaterialTheme.colorScheme.error)
            }
        }
        if (session.volume != null) {
            Spacer(Modifier.height(24.dp))
            Row(verticalAlignment = Alignment.CenterVertically) {
                Icon(
                    Icons.Filled.VolumeUp, contentDescription = null,
                    tint = MaterialTheme.colorScheme.onSurfaceVariant
                )
                Spacer(Modifier.width(10.dp))
                Slider(
                    value = session.volume.toFloat(),
                    onValueChange = { CastSession.setVolume(it.toInt()) },
                    valueRange = 0f..100f,
                    modifier = Modifier.weight(1f)
                )
            }
        }
        if (session.linkLost) {
            Spacer(Modifier.height(24.dp))
            Button(
                onClick = { CastSession.recast(context) },
                modifier = Modifier.fillMaxWidth()
            ) {
                Icon(Icons.Filled.Cast, contentDescription = null)
                Spacer(Modifier.width(8.dp))
                Text("重新连接（从当前进度续投）")
            }
        }
        Spacer(Modifier.weight(1f))
        Text(
            "关掉这个页面不会中断投屏；在通知栏或重新打开投屏页可以停止。",
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            fontSize = 12.sp
        )
        Spacer(Modifier.height(16.dp))
    }
}

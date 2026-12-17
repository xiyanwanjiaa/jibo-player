package com.haodaer.cinema
import com.haodaer.cinema.core.BenchSession
import com.haodaer.cinema.core.Prefs
import com.haodaer.cinema.core.VideoItem
import com.haodaer.cinema.core.Kind
import com.haodaer.cinema.core.DiagLog
import com.haodaer.cinema.core.CrashLog
import com.haodaer.cinema.core.GpuBoost

import android.app.Activity
import android.content.ContextWrapper
import android.content.Intent
import android.content.pm.ActivityInfo
import android.media.AudioManager
import android.net.Uri
import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.BackHandler
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.compose.setContent
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.interaction.collectIsFocusedAsState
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
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.border
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import android.widget.Toast
import java.io.File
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
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.shadow
import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.tween
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import coil.compose.AsyncImage
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/**
 * v0.16.9: tablet mode unlocks rotation on the main shell.
 * The manifest keeps portrait as the cold-start default (no
 * landscape flash before onCreate runs); this runtime request
 * overrides it — tablet mode on follows the sensor so the wide
 * layout's landscape forms are actually reachable on a phone,
 * off stays portrait-locked exactly as before. Applied at
 * onCreate (cold start), onResume (returning from a landscape
 * player page re-asserts the shell's own rule), and the moment
 * the switch flips.
 */
internal fun applyTabletOrientation(activity: Activity, tabletMode: Boolean) {
    activity.requestedOrientation = if (tabletMode)
        ActivityInfo.SCREEN_ORIENTATION_SENSOR
    else
        ActivityInfo.SCREEN_ORIENTATION_PORTRAIT
}

class MainActivity : ComponentActivity() {
    override fun attachBaseContext(newBase: android.content.Context) {
        super.attachBaseContext(TvDensity.wrap(newBase))
    }
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        applyTabletOrientation(this, Prefs.tabletMode(this))
        // v0.12.1: if the previous run died on an uncaught exception, show
        // what it was — a screenshot of this dialog pinpoints the crash site.
        val lastCrash = CrashLog.peek(this)
        GpuBoost.recoverIfNeeded(this) // v0.15.4: heal a crashed GPU takeover
        // v0.16.3: silent update check — one quiet look at the
        // GitHub Releases feed; any hint lives only on the About
        // page, failures vanish without a trace (see UpdateCheck).
        // TV 专属：TV 独立产品线、私有自用，不查手机版 Release。
        if (!com.haodaer.cinema.core.Prefs.isTv) UpdateCheck.checkAtStartup(this)
        setContent {
            // v0.9 themes: the whole UI reads MaterialTheme roles; switching
            // the ColorScheme here re-skins every screen at once.
            var themeId by remember { mutableIntStateOf(Prefs.themeId(this@MainActivity)) }
            var crashReport by remember { mutableStateOf(lastCrash) }
            MaterialTheme(
                colorScheme = CinemaThemes.byId(themeId).scheme,
                typography = JiboTypography
            ) {
                CinemaRoot(onThemeSelected = { id ->
                    themeId = id
                    Prefs.setThemeId(this@MainActivity, id)
                })
                crashReport?.let { report ->
                    AlertDialog(
                        onDismissRequest = { crashReport = null; CrashLog.clear(this@MainActivity) },
                        containerColor = MaterialTheme.colorScheme.surface,
                        title = { Text("上次打开时崩溃了", color = MaterialTheme.colorScheme.onSurface) },
                        text = {
                            // v0.12.2: full recorded stack trace, scrollable —
                            // one screenshot now carries the complete evidence.
                            Column(Modifier.verticalScroll(rememberScrollState())) {
                                Text(
                                    report,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                                    fontSize = 10.sp
                                )
                            }
                        },
                        confirmButton = {
                            TextButton(onClick = { crashReport = null; CrashLog.clear(this@MainActivity) }) {
                                Text("知道了", color = MaterialTheme.colorScheme.primary)
                            }
                        }
                    )
                }
            }
        }
    }

    override fun onResume() {
        super.onResume()
        // v0.16.9: re-assert the shell's orientation rule when
        // coming back from a landscape player page — tablet
        // mode off must land back in portrait, never stick
        // sideways.
        applyTabletOrientation(this, Prefs.tabletMode(this))
    }
}


/** Bug-hunt C2/C6: the play queue lives in-process; Intents carry
 * only queueId + epIndex (a thousand-episode queue used to blow the
 * ~1MB Binder transaction). Bounded to the last few queues so a
 * long session cannot accumulate them; process death falls back to
 * the single uri/title/sourceId extras every launch also carries. */
data class PlayQueueEntry(
    val uri: String, val title: String, val sizeBytes: Long = 0L,
    val sourceId: String = ""
)

object PlayQueueStore {
    private val queues = LinkedHashMap<String, List<PlayQueueEntry>>()
    @Synchronized
    fun put(entries: List<PlayQueueEntry>): String {
        val id = java.util.UUID.randomUUID().toString()
        queues[id] = entries.toList()
        while (queues.size > 4) queues.remove(queues.keys.first())
        return id
    }
    @Synchronized
    fun get(id: String?): List<PlayQueueEntry>? = id?.let { queues[it] }
}

/** Attach [entries] to this Intent as queueId only (see above). */
fun Intent.putPlayQueue(entries: List<PlayQueueEntry>): Intent {
    putExtra("queueId", PlayQueueStore.put(entries))
    return this
}

/** Queue handed to a player page: process store first, legacy
 * epUris/epTitles/epSizes extras as fallback, else null. */
fun Intent.playQueueEntries(fallbackSourceId: String): List<PlayQueueEntry>? {
    PlayQueueStore.get(getStringExtra("queueId"))?.let { if (it.isNotEmpty()) return it }
    val uris = getStringArrayListExtra("epUris") ?: return null
    if (uris.isEmpty()) return null
    val titles = getStringArrayListExtra("epTitles")
    val sizes = getLongArrayExtra("epSizes")
    return uris.mapIndexed { i, u ->
        PlayQueueEntry(u, titles?.getOrNull(i) ?: "", sizes?.getOrNull(i) ?: 0L, fallbackSourceId)
    }
}

/** Bug-hunt F5: POST_NOTIFICATIONS (declared in both manifests) is
 * requested at the moment background play / casting needs the
 * notification, not at cold start. No-op pre-33 and on TV. */
fun requestNotificationPermission(activity: Activity) {
    if (Prefs.isTv) return
    if (android.os.Build.VERSION.SDK_INT < 33) return
    try {
        if (activity.checkSelfPermission(android.Manifest.permission.POST_NOTIFICATIONS) !=
            android.content.pm.PackageManager.PERMISSION_GRANTED
        ) {
            activity.requestPermissions(
                arrayOf(android.Manifest.permission.POST_NOTIFICATIONS), 0x4E54
            )
        }
    } catch (_: Exception) {
    }
}

/** Bug-hunt F6: one audio-focus + noisy-route policy for all three
 * kernels. Transient loss pauses and resumes on gain (only if WE
 * paused it); permanent loss pauses; duck lowers volume via
 * [setVolume] when the kernel exposes one, else pauses; unplugging
 * headphones (AUDIO_BECOMING_NOISY) pauses instead of blasting the
 * speaker. Call [request] when playback starts, [stop] in onDestroy. */
class PlayerAudioGuard(
    private val context: android.content.Context,
    private val isPlaying: () -> Boolean,
    private val pause: () -> Unit,
    private val resume: () -> Unit,
    private val setVolume: ((Float) -> Unit)? = null
) {
    private val audioManager =
        context.getSystemService(android.content.Context.AUDIO_SERVICE) as? AudioManager
    private var focusRequest: android.media.AudioFocusRequest? = null
    private var pausedByFocus = false
    private var ducked = false
    private var noisyRegistered = false
    private val noisyReceiver = object : android.content.BroadcastReceiver() {
        override fun onReceive(c: android.content.Context?, i: Intent?) {
            try { if (isPlaying()) pause() } catch (_: Exception) {}
        }
    }
    private val listener = AudioManager.OnAudioFocusChangeListener { change ->
        try {
            when (change) {
                AudioManager.AUDIOFOCUS_LOSS,
                AudioManager.AUDIOFOCUS_LOSS_TRANSIENT -> {
                    if (isPlaying()) { pausedByFocus = true; pause() }
                }
                AudioManager.AUDIOFOCUS_LOSS_TRANSIENT_CAN_DUCK -> {
                    if (setVolume != null) { ducked = true; setVolume.invoke(0.2f) }
                    else if (isPlaying()) { pausedByFocus = true; pause() }
                }
                AudioManager.AUDIOFOCUS_GAIN -> {
                    if (ducked) { ducked = false; setVolume?.invoke(1f) }
                    if (pausedByFocus) { pausedByFocus = false; resume() }
                }
            }
        } catch (_: Exception) {
        }
    }

    fun request() {
        val am = audioManager ?: return
        try {
            if (!noisyRegistered) {
                context.registerReceiver(
                    noisyReceiver,
                    android.content.IntentFilter(AudioManager.ACTION_AUDIO_BECOMING_NOISY)
                )
                noisyRegistered = true
            }
            if (focusRequest == null) {
                focusRequest = android.media.AudioFocusRequest.Builder(
                    AudioManager.AUDIOFOCUS_GAIN
                ).setAudioAttributes(
                    android.media.AudioAttributes.Builder()
                        .setUsage(android.media.AudioAttributes.USAGE_MEDIA)
                        .setContentType(android.media.AudioAttributes.CONTENT_TYPE_MOVIE)
                        .build()
                ).setOnAudioFocusChangeListener(
                    listener, android.os.Handler(android.os.Looper.getMainLooper())
                ).setWillPauseWhenDucked(setVolume == null).build()
            }
            am.requestAudioFocus(focusRequest!!)
        } catch (_: Exception) {
        }
    }

    fun stop() {
        try {
            if (noisyRegistered) context.unregisterReceiver(noisyReceiver)
        } catch (_: Exception) {
        }
        noisyRegistered = false
        try {
            focusRequest?.let { audioManager?.abandonAudioFocusRequest(it) }
        } catch (_: Exception) {
        }
        focusRequest = null
        pausedByFocus = false
        ducked = false
    }
}

/** [startMs] >= 0 jumps straight there (v0.11 bookmarks); -1 keeps the
 * normal saved-position behaviour. */
fun play(context: android.content.Context, item: VideoItem, playlist: List<VideoItem> = listOf(item), startMs: Long = -1L) {
    val idx = playlist.indexOfFirst { it.uri == item.uri && it.sourceId == item.sourceId }
        .takeIf { it >= 0 } ?: playlist.indexOfFirst { it.uri == item.uri }.coerceAtLeast(0)
    // v0.14.3: the single play choke point feeds the diagnostic log.
    DiagLog.log("播放", "发起打开《${item.title}》内核=${when (Prefs.kernel(context)) { 1 -> "IJK"; 2 -> "MPV"; else -> "Exo" }} 队列=${playlist.size}条 第${idx + 1}条")
    // v0.14: kernel dispatch — the SAME extras drive both player
    // activities; the IJK kernel is chosen only here (and by the Exo
    // error dialog's retry button), never mid-playback.
    val target = when (Prefs.kernel(context)) {
        1 -> IjkPlayerActivity::class.java
        2 -> MpvPlayerActivity::class.java
        else -> PlayerActivity::class.java
    }
    val i = Intent(context, target).apply {
        putExtra("uri", item.uri); putExtra("title", item.title); putExtra("sourceId", item.sourceId)
        // Queue (incl. v0.14.6 scanned sizes for the bitrate estimate
        // and each entry's own sourceId) rides the in-process store;
        // only its id crosses Binder (bug-hunt C2/C6).
        putPlayQueue(playlist.map {
            PlayQueueEntry(it.uri, it.title, it.sizeBytes, it.sourceId)
        })
        putExtra("epIndex", idx)
        putExtra("isEpisode", item.kind == Kind.EPISODE)
        putExtra("startMs", startMs)
    }
    context.startActivity(i)
}

/** v0.15.20: benchmark launch — same extras as play(), but the
 * kernel is chosen by the bench stage (NOT the Prefs kernel),
 * the queue is the single item, and the "bench" extra arms the
 * stage in the target activity. */
fun playBench(context: android.content.Context, item: VideoItem, kernel: Int, startMs: Long) {
    val target = when (kernel) {
        1 -> IjkPlayerActivity::class.java
        2 -> MpvPlayerActivity::class.java
        else -> PlayerActivity::class.java
    }
    val i = Intent(context, target).apply {
        putExtra("uri", item.uri); putExtra("title", item.title); putExtra("sourceId", item.sourceId)
        putPlayQueue(listOf(PlayQueueEntry(item.uri, item.title, item.sizeBytes, item.sourceId)))
        putExtra("epIndex", 0)
        putExtra("isEpisode", item.kind == Kind.EPISODE)
        putExtra("startMs", startMs)
        putExtra("bench", true)
    }
    context.startActivity(i)
}

/** v0.16.7: the six shell tabs — ONE definition shared by the
 * bottom bar (phone mode) and the side rail (tablet mode). Each
 * tab owns a FIXED colour, independent of the theme (v0.14.3). */
private data class NavTabDef(
    val label: String,
    val icon: androidx.compose.ui.graphics.vector.ImageVector,
    val color: Color
)

private val JiboNavTabs = listOf(
    NavTabDef("主页", NavIconHome, Color(0xFF4FC3F7)),
    NavTabDef("电影", NavIconFilm, Color(0xFFF85A0C)),
    NavTabDef("剧集", NavIconTv, Color(0xFFB388FF)),
    NavTabDef("历史", NavIconClock, Color(0xFF4DD0E1)),
    NavTabDef("评分", NavIconStar, Color(0xFFFFCA28)),
    NavTabDef("我的", NavIconPerson, Color(0xFFEC407A))
)

/** v0.16.7: tablet-mode side navigation — the bottom bar's six
 * tabs stood upright on the left edge. Same fixed per-tab
 * colours, same selected language as the bar (filled tile +
 * white icon when selected, tinted tile + dimmed label when
 * not); the item is a plain clickable column like the bar's
 * (v0.15.26: no stock indicator pill anywhere in the stack).
 * v0.16.8: the rail's width and labels follow the wide form —
 * FULL keeps the labelled 84dp rail, COMPACT narrows to a
 * 60dp icon-only rail; STACKED never reaches here (top strip). */
@Composable
private fun JiboNavRail(form: WideForm, selected: Int, onSelect: (Int) -> Unit) {
    // TV 版（0.1.3-tv，用户反馈只有图标看不懂）：恒带文字标签，
    // 不随 form 退化成纯图标轨。
    val labelled = form == WideForm.FULL || com.haodaer.cinema.core.Prefs.isTv
    val railFocus = remember { FocusRequester() }
    // TV: land initial focus on the selected tab instead of nowhere
    // (bug-hunt F4); phone/tablet touch flow untouched.
    LaunchedEffect(Unit) {
        if (com.haodaer.cinema.core.Prefs.isTv) {
            try { railFocus.requestFocus() } catch (_: Exception) {}
        }
    }
    Column(
        Modifier.width(navRailWidth(form)).fillMaxHeight()
            .background(MaterialTheme.colorScheme.surface)
            // TV overscan safe area (bug-hunt F8): keep the rail's
            // cards off the very edge old TVs crop.
            .padding(
                start = if (com.haodaer.cinema.core.Prefs.isTv) 28.dp else 0.dp,
                top = 12.dp, bottom = 12.dp
            ),
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.spacedBy(6.dp)
    ) {
        JiboNavTabs.forEachIndexed { idx, t ->
            val interaction = remember { androidx.compose.foundation.interaction.MutableInteractionSource() }
            val focused by interaction.collectIsFocusedAsState()
            val isTv = com.haodaer.cinema.core.Prefs.isTv
            // TV 导航项玻璃卡（0.1.3-tv 用户定）：卡面 78% 不透明＋
            // 1dp 白高光边＋主题色柔和阴影，只叠一层、无实时模糊；
            // 焦点态主题色填充。手机/平板保持原样。
            val cardShape = RoundedCornerShape(14.dp)
            val glass = if (isTv) Modifier
                .shadow(8.dp, cardShape,
                    ambientColor = MaterialTheme.colorScheme.primary.copy(alpha = 0.35f),
                    spotColor = MaterialTheme.colorScheme.primary.copy(alpha = 0.45f))
                .clip(cardShape)
                .background(
                    if (focused) MaterialTheme.colorScheme.primary
                    else MaterialTheme.colorScheme.surface.copy(alpha = 0.78f)
                )
                .border(1.dp, Color.White.copy(alpha = 0.18f), cardShape)
            else Modifier.clip(RoundedCornerShape(12.dp))
            Column(
                Modifier.width(if (labelled) 72.dp else 48.dp).tvFocusRing(cardShape).then(glass)
                    .then(if (idx == selected) Modifier.focusRequester(railFocus) else Modifier)
                    .clickable(
                        interactionSource = interaction,
                        indication = null
                    ) { onSelect(idx) }
                    .padding(vertical = 8.dp),
                horizontalAlignment = Alignment.CenterHorizontally
            ) {
                Box(
                    Modifier.size(width = if (labelled) 46.dp else 40.dp, height = 30.dp)
                        .clip(RoundedCornerShape(10.dp))
                        .background(if (selected == idx) t.color else t.color.copy(alpha = 0.16f)),
                    contentAlignment = Alignment.Center
                ) {
                    Icon(
                        t.icon, contentDescription = t.label,
                        tint = if (selected == idx || focused) Color.White else t.color,
                        modifier = Modifier.size(20.dp)
                    )
                }
                if (labelled) {
                    Spacer(Modifier.height(3.dp))
                    Text(
                        t.label,
                        // 焦点/选中亮字（onSurface），未选标签色不压暗到看不清。
                        color = if (focused && com.haodaer.cinema.core.Prefs.isTv)
                            MaterialTheme.colorScheme.onPrimary
                        else if (selected == idx)
                            MaterialTheme.colorScheme.onSurface
                        else t.color.copy(alpha = 0.9f),
                        fontSize = if (com.haodaer.cinema.core.Prefs.isTv) 13.sp else 12.sp,
                        fontWeight = if (focused || selected == idx) FontWeight.Bold else FontWeight.Normal
                    )
                }
            }
        }
    }
}

/** v0.16.8: STACKED wide form navigation — the same six tabs as
 * a horizontal strip across the top (the rail turned sideways).
 * This is what tablet mode looks like on a portrait phone: a
 * formed top nav, never a squeezed side rail. Same fixed
 * colours and selected language as bar and rail. */
@Composable
private fun JiboNavTopBar(selected: Int, onSelect: (Int) -> Unit) {
    Row(
        Modifier.fillMaxWidth()
            .background(MaterialTheme.colorScheme.surface)
            .padding(horizontal = 8.dp, vertical = 6.dp),
        horizontalArrangement = Arrangement.spacedBy(4.dp)
    ) {
        JiboNavTabs.forEachIndexed { idx, t ->
            val interaction = remember { androidx.compose.foundation.interaction.MutableInteractionSource() }
            Column(
                Modifier.weight(1f).clip(RoundedCornerShape(10.dp))
                    .clickable(
                        interactionSource = interaction,
                        indication = null
                    ) { onSelect(idx) }
                    .padding(vertical = 4.dp),
                horizontalAlignment = Alignment.CenterHorizontally
            ) {
                Box(
                    Modifier.size(width = 40.dp, height = 26.dp)
                        .clip(RoundedCornerShape(9.dp))
                        .background(if (selected == idx) t.color else t.color.copy(alpha = 0.16f)),
                    contentAlignment = Alignment.Center
                ) {
                    Icon(
                        t.icon, contentDescription = t.label,
                        tint = if (selected == idx) Color.White else t.color,
                        modifier = Modifier.size(18.dp)
                    )
                }
                Spacer(Modifier.height(2.dp))
                Text(
                    t.label,
                    color = if (selected == idx) t.color else t.color.copy(alpha = 0.55f),
                    fontSize = 11.sp
                )
            }
        }
    }
}

private val YEAR_RE = Regex("(19|20)\\d{2}")
fun yearOf(title: String): String? = YEAR_RE.find(title)?.value


@Composable
fun CinemaRoot(onThemeSelected: (Int) -> Unit) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    var tab by remember { mutableIntStateOf(0) }
    // v0.15.94: tab-switch settle fade — the incoming page fades
    // in from 55% over 160ms. A graphicsLayer alpha on the content
    // box only (wallpaper stays solid); no list/scroll animation
    // anywhere, per the user's performance ruling.
    val tabFade = remember { Animatable(1f) }
    LaunchedEffect(tab) {
        tabFade.snapTo(0.55f)
        tabFade.animateTo(1f, tween(160))
    }
    var sources by remember {
        // migrate the v0.1 single local folder into a source entry
        val loaded = Sources.load(context).toMutableList()
        if (loaded.isEmpty()) {
            Prefs.folderUri(context)?.let { old ->
                loaded += MediaSource(Sources.newId(), SourceType.LOCAL, "本地文件夹", old.toString())
                Sources.save(context, loaded)
            }
        }
        mutableStateOf(loaded.toList())
    }
    // v0.15.18: the built-in 本机视频 source is NOT part of the
    // persisted `sources` state (persist() must never write it);
    // it joins the EFFECTIVE list while its switch is on, and
    // every consumer below (scan, shelves, detail, prefetch)
    // reads allSources.
    var deviceEnabled by remember { mutableStateOf(Prefs.deviceSourceEnabled(context)) }
    // v0.16.7: tablet mode (manual switch, Prefs-persisted). The
    // shell re-lays-out the moment it flips: bottom bar <-> side
    // rail here, and every screen reads the flag via
    // LocalTabletMode. Off = the historical phone layout.
    var tabletMode by remember { mutableStateOf(Prefs.tabletMode(context)) }
    // v0.16.8: the wide layout's structural form, derived from
    // the CURRENT window width (configuration is Compose state —
    // a rotation recomposes and the form follows immediately).
    // One layout stretching with width, not three skins; the
    // form only flips structure (see WideLayout.kt).
    val wideForm = wideForm(tabletMode, LocalConfiguration.current.screenWidthDp)
    val allSources = if (deviceEnabled) listOf(Sources.deviceSource()) + sources else sources
    var items by remember { mutableStateOf<List<VideoItem>>(emptyList()) }
    // v0.14.4: probed durations (DurationCache) for the 时长 sort.
    var durations by remember { mutableStateOf(DurationCache.load(context)) }
    // v0.14.4: background duration filler. The 时长 sort reads the
    // cache; unprobed items are absent there and sink. Probing
    // reuses CoverArt.techInfo — the same retriever bridges as the
    // frame grabs — sequentially in the background; every hit is
    // persisted by techInfo itself, so the fill survives restarts
    // and never repeats. Publishing per hit lets an open grid
    // settle live instead of jumping once at the end.
    LaunchedEffect(items) {
        if (items.isEmpty()) return@LaunchedEffect
        val missing = items.filter { durations[it.uri] == null }
        if (missing.isEmpty()) return@LaunchedEffect
        withContext(Dispatchers.IO) {
            for (item in missing) {
                try {
                    val src = allSources.firstOrNull { it.id == item.sourceId }
                    val ti = CoverArt.techInfo(context, item, src)
                    if (ti != null && ti.durationMs > 0) {
                        withContext(Dispatchers.Main) {
                            durations = DurationCache.load(context)
                        }
                    }
                } catch (e: Exception) {
                    if (e is kotlinx.coroutines.CancellationException) throw e
                    // A failed probe leaves the item uncached; the
                    // next scan's pass tries again.
                }
            }
        }
    }
    var progress by remember { mutableStateOf<List<ProgressEntity>>(emptyList()) }
    // v0.11 library state: full progress map (watched computation) +
    // favorites + watched overrides from the JSON state file.
    var progressAll by remember { mutableStateOf<Map<String, ProgressEntity>>(emptyMap()) }
    var favorites by remember { mutableStateOf(ItemState.favorites(context)) }
    var watchedOv by remember { mutableStateOf(ItemState.watchedOverrides(context)) }
    // v0.12: local user ratings (per-uri key -> stars).
    var ratings by remember { mutableStateOf(ItemState.ratings(context)) }
    // v0.14.3: 观看历史 is a bottom-nav tab now (was a Mine-page
    // overlay); the 夯爆了 hall is the ratings tab's child page.
    var haoOpen by remember { mutableStateOf(false) }
    var diagOpen by remember { mutableStateOf(false) }
    var aboutOpen by remember { mutableStateOf(false) }
    // v0.14.4: in-app tutorial page （我的 → 使用教程）.
    var tutorialOpen by remember { mutableStateOf(false) }
    var scanning by remember { mutableStateOf(false) }
    var errors by remember { mutableStateOf<Map<String, String>>(emptyMap()) }
    // v0.11 navigation: detail page + search overlay (replaces the old
    // in-screen show browser; Back from a show detail lands on 剧集 tab).
    var detail by remember { mutableStateOf<DetailTarget?>(null) }
    // v0.15.52: shelf scroll/filter snapshots are owned HERE, at shell
    // level; each shelf screen writes (index, offset) + filter on
    // dispose and re-enters at the saved spot. (.51 kept a
    // rememberSaveable LazyGridState inside the screens; in the field
    // it restored on neither the detail-only nor the play path.)
    var shelfScroll by rememberSaveable { mutableStateOf<Map<String, Pair<Int, Int>>>(emptyMap()) }
    var shelfFilters by rememberSaveable { mutableStateOf<Map<String, Int>>(emptyMap()) }
    var searchOpen by remember { mutableStateOf(false) }
    var showSmbDialog by remember { mutableStateOf(false) }
    var showDavDialog by remember { mutableStateOf(false) }
    var showBrowser by remember { mutableStateOf(false) }
    // v0.14: `items` is DERIVED from the raw scan output by
    // LibraryRules (manual pins + per-item kind overrides), so a pin
    // or override change re-derives the library without re-walking
    // the transports.
    var rawItems by remember { mutableStateOf<List<VideoItem>>(emptyList()) }
    // v0.14 (B/E/F): browse target + the shared add flow state. Every
    // page's 「添加」 opens the same chooser; the page only decides
    // the default kind (主页 AUTO / 电影页 MOVIE / 剧集页 SHOW).
    var browseSource by remember { mutableStateOf<MediaSource?>(null) }
    var showAddChooser by remember { mutableStateOf(false) }
    var showManualDialog by remember { mutableStateOf(false) }
    var addKindDefault by remember { mutableStateOf(SourceKind.AUTO) }
    var pendingLocalKind by remember { mutableStateOf(SourceKind.AUTO) }
    // v0.14 (D): long-press kind menu target — label to items.
    var kindMenu by remember { mutableStateOf<Pair<String, List<VideoItem>>?>(null) }
    // v0.14.3: custom wallpaper behind the main tab pages. The version
    // tick re-reads the imported file after the Mine page changes it;
    // the theme def is re-read from Prefs on every recomposition (a
    // theme switch flows through MainActivity's state, which recomposes
    // this whole subtree with the fresh pref already written).
    var wallpaperVer by remember { mutableIntStateOf(0) }
    val wallpaperFile = remember(wallpaperVer) { Wallpaper.current(context) }
    // v0.14.5: wallpaper 雾化 level rides the same version tick —
    // the Mine page bumps wallpaperVer on a level change and this
    // re-reads the pref, so the new blur applies immediately.
    val wallpaperBlur = remember(wallpaperVer) { Prefs.wallpaperBlurLevel(context) }
    val themeDef = CinemaThemes.byId(Prefs.themeId(context))

    fun applyRules() {
        items = LibraryRules.apply(context, rawItems)
    }

    /** F: the one add entry behind every page's 「添加」 button. */
    fun openAdd(defaultKind: SourceKind) {
        addKindDefault = defaultKind
        pendingLocalKind = defaultKind
        showAddChooser = true
    }

    fun persist(list: List<MediaSource>) {
        sources = list
        Sources.save(context, list)
        // v0.14.1: every SMB source saved with credentials also
        // feeds the per-host reuse store (SmbCreds), whichever add
        // flow it came through.
        for (s in list) {
            if (s.type == SourceType.SMB && s.user.isNotEmpty()) {
                parseSmbRoot(s.root)?.let { r ->
                    SmbCreds.remember(context, r.host, r.share, s.user, s.pass, r.port)
                }
            }
        }
    }

    /** EmptyState's recommended first step: one tap registers an
     * app-made test folder as a local source — no system picker —
     * so a brand-new library stops being source-less and every tab
     * (above all 我的) unlocks. The folder lives in the
     * app-specific directory, so it needs no storage permission;
     * Scanner walks absolute-path LOCAL roots with java.io.File
     * (see Scanner.scanLocalFiles). The 我的 / home add-local
     * entries keep using the system picker — this one-tap path is
     * wired to the EmptyState guide only. */
    fun addTestFolder() {
        val dir = File(context.getExternalFilesDir(null) ?: context.filesDir, "jibo-test")
        dir.mkdirs()
        // Preset sample clip: the folder arrives playable, so a
        // first-run user can try playback and the perf HUD before
        // adding a real source. Re-dropped if it was deleted.
        try {
            val sample = File(dir, "极播测试片.mp4")
            if (!sample.exists()) {
                context.assets.open("sample/jibo_test.mp4").use { input ->
                    sample.outputStream().use { output -> input.copyTo(output) }
                }
            }
        } catch (_: Exception) { }
        val root = dir.absolutePath
        if (sources.any { it.type == SourceType.LOCAL && it.root == root }) {
            Toast.makeText(context, "测试文件夹已经加过了", Toast.LENGTH_SHORT).show()
            return
        }
        persist(sources + MediaSource(
            "test-folder", SourceType.LOCAL, "测试文件夹", root,
            kind = SourceKind.AUTO
        ))
        // persist() swaps the sources state and the
        // LaunchedEffect(sources) fires the rescan — the same flow
        // the picker callback and every other add path ride.
        Toast.makeText(context, "已添加测试文件夹，把视频放进去就能播；真正的片源在『我的』里加", Toast.LENGTH_LONG).show()
    }

    /** E: hand-typed smb:// or http(s):// single file / folder. Blank
     * credentials borrow the per-host store (SmbCreds, which itself
     * falls back to a same-host source) — entered once, reused. */
    fun addManualUrl(url: String, user: String, pass: String, kind: SourceKind) {
        val parsed = Uri.parse(url)
        var usr = user
        var pwd = pass
        if (usr.isEmpty() && parsed.host != null) {
            SmbCreds.lookup(
                context, parsed.host!!, null,
                parseSmbRoot(url)?.port ?: if (parsed.port > 0) parsed.port else 445
            )
                ?.let { usr = it.first; pwd = it.second }
        }
        val pathLabel = Uri.decode(parsed.path.orEmpty()).trim('/')
        val label = (parsed.host ?: url) + if (pathLabel.isEmpty()) "" else " / $pathLabel"
        val type = if (url.startsWith("smb://", true)) SourceType.SMB else SourceType.WEBDAV
        persist(sources + MediaSource(Sources.newId(), type, label, url, usr, pwd, kind))
        Toast.makeText(context, "已添加，正在扫描", Toast.LENGTH_SHORT).show()
    }

    /** The play queue for [item] — v0.12.3: delegates to the single
     * shared builder (PlayQueue): shows aggregate by show, everything
     * else queues its whole folder. Every play entry point in the app
     * converges on it. */
    fun playlistFor(item: VideoItem): List<VideoItem> = PlayQueue.queueFor(items, item)

    fun rescan() {
        if (allSources.isEmpty()) {
            rawItems = emptyList()
            items = LibraryRules.apply(context, emptyList())
            errors = emptyMap()
            return
        }
        DiagLog.log("扫描", "开始：${allSources.size} 个源")
        scanning = true
        scope.launch {
            // v0.12.1: the whole scan + post-processing runs guarded — an
            // uncaught failure here used to be able to take the app down
            // seconds after launch; worst case now is a stale library.
            try {
                val all = mutableListOf<VideoItem>()
                val errs = mutableMapOf<String, String>()
                // v0.14 (G②): directories a walk had to skip are
                // counted across sources and reported, not silently
                // swallowed (previously one bad directory voided its
                // whole source AND said nothing).
                var skippedTotal = 0
                for (s in allSources) {
                    try {
                        val outcome = withContext(Dispatchers.IO) { Scanner.scanSource(context, s) }
                        all += outcome.items
                        skippedTotal += outcome.skippedDirs
                    } catch (e: Exception) {
                        errs[s.id] = if (s.type == SourceType.SMB) SmbErrors.display(e, userName = s.user)
                                     else e.message ?: "连接失败"
                    }
                }
                rawItems = all
                items = LibraryRules.apply(context, all).sortedByDescending { it.modified }
                errors = errs
                DiagLog.log(
                    "扫描",
                    "结束：条目=${items.size} 跳过目录=$skippedTotal 失败源=${errs.size}" +
                        errs.entries.joinToString("") { (id, msg) ->
                            " [${allSources.firstOrNull { it.id == id }?.name ?: id}: $msg]"
                        }
                )
                if (skippedTotal > 0) {
                    Toast.makeText(
                        context, "扫描完成：跳过 $skippedTotal 个目录（读取失败）",
                        Toast.LENGTH_SHORT
                    ).show()
                }
                progress = AppDb.get(context).progressDao().continueWatching()
                progressAll = AppDb.get(context).progressDao().all().associateBy { it.uri }
                favorites = ItemState.favorites(context)
                watchedOv = ItemState.watchedOverrides(context)
                // Poster prefetch (v0.8): warm the cover cache in the
                // background so the wall opens with posters already in
                // place. v0.14.8: parallel fan-out under the shared
                // resolve gate, yields during playback. v0.14.9: the
                // whole library, not just 30 recent — cached items are
                // skipped inside prefetch, so a warm library costs a
                // stat per item and nothing more.
                val recent = items
                val srcs = allSources
                scope.launch {
                    try { CoverArt.prefetch(context, recent, srcs) } catch (_: Exception) {}
                    // v0.14: keep the image caches inside the user's
                    // cap after new art lands (background IO, LRU by
                    // entry unit — never blocks the scan or the wall).
                    try {
                        withContext(Dispatchers.IO) { CacheMgmt.enforceImageCap(context) }
                    } catch (_: Exception) {}
                }
            } catch (e: Exception) {
                if (e is kotlinx.coroutines.CancellationException) throw e
            } finally {
                scanning = false
            }
        }
    }
    /** Re-read library state (progress map + favorites + watched
     * overrides) after detail-page mutations or a playback session. */
    fun refreshLibraryState() {
        // v0.12.1: guarded — this runs on every ON_RESUME.
        try {
            favorites = ItemState.favorites(context)
            watchedOv = ItemState.watchedOverrides(context)
            ratings = ItemState.ratings(context)
        } catch (_: Exception) {
        }
        scope.launch {
            try {
                progress = AppDb.get(context).progressDao().continueWatching()
                progressAll = AppDb.get(context).progressDao().all().associateBy { it.uri }
            } catch (_: Exception) {
            }
        }
    }

    LaunchedEffect(sources, deviceEnabled) { rescan() }
    LaunchedEffect(tab) {
        // v0.12.1: guarded — a Room read failure must not crash the shell.
        try {
            progress = AppDb.get(context).progressDao().continueWatching()
            progressAll = AppDb.get(context).progressDao().all().associateBy { it.uri }
        } catch (e: Exception) {
            if (e is kotlinx.coroutines.CancellationException) throw e
        }
    }
    // Returning from the player (or detail mutations elsewhere) refreshes
    // watched badges without a full rescan — same ON_RESUME pattern the
    // Mine page uses for power records.
    DisposableEffect(Unit) {
        val activity = context as? android.app.Activity
        val lifecycle = (activity as? androidx.lifecycle.LifecycleOwner)?.lifecycle
        val obs = androidx.lifecycle.LifecycleEventObserver { _, event ->
            if (event == androidx.lifecycle.Lifecycle.Event.ON_RESUME) refreshLibraryState()
        }
        lifecycle?.addObserver(obs)
        onDispose { lifecycle?.removeObserver(obs) }
    }

    val picker = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocumentTree()) { uri ->
        if (uri != null) {
            val granted = try {
                context.contentResolver.takePersistableUriPermission(uri, Intent.FLAG_GRANT_READ_URI_PERMISSION)
                true
            } catch (_: Exception) {
                false
            }
            if (!granted) {
                // Persistable grant failed: adding the source would
                // scan empty forever with no explanation.
                Toast.makeText(
                    context,
                    "没拿到这个文件夹的长期读取授权，源未添加。换个文件夹或用 SMB/WebDAV 添加",
                    Toast.LENGTH_LONG
                ).show()
                return@rememberLauncherForActivityResult
            }
            persist(sources + MediaSource(
                Sources.newId(), SourceType.LOCAL, "本地文件夹", uri.toString(),
                kind = pendingLocalKind
            ))
        }
    }

    // Bug-hunt TV C1: boxes without DocumentsUI throw
    // ActivityNotFoundException on launch — degrade with a hint
    // toward SMB/WebDAV/扫码 instead of crashing.
    fun launchPicker() {
        try {
            picker.launch(null)
        } catch (_: Exception) {
            Toast.makeText(
                context,
                "这台设备没有系统文件选择器，请用 SMB / WebDAV 或手机扫码添加源",
                Toast.LENGTH_LONG
            ).show()
        }
    }

    // v0.16.7: one tab-select action shared by the bottom bar and
    // the tablet rail. v0.14.1: a tab tap is the universal escape —
    // it clears EVERY full-screen state the content `when` ranks
    // above the tabs.
    fun selectTab(idx: Int) {
        tab = idx
        detail = null
        searchOpen = false
        aboutOpen = false
        haoOpen = false
        diagOpen = false
        // v0.16.5: tutorialOpen was missing from this list — with
        // the tutorial open, tab taps set `tab` but the content
        // `when` still ranked the tutorial branch first, so every
        // tap looked dead (field report).
        tutorialOpen = false
        browseSource = null
        showBrowser = false
    }

    // Bug-hunt TV F1: Back closes one layer at a time (dialogs own
    // their own back via Dialog; BrowseScreen keeps its handler and
    // ranks inside this one as the innermost content). Root tabs
    // fall through to the system (exit).
    val anyOverlay = kindMenu != null || showAddChooser || showManualDialog ||
        showSmbDialog || showDavDialog || showBrowser || browseSource != null ||
        detail != null || searchOpen || aboutOpen || diagOpen ||
        tutorialOpen || haoOpen
    BackHandler(enabled = anyOverlay) {
        when {
            kindMenu != null -> kindMenu = null
            showManualDialog -> showManualDialog = false
            showSmbDialog -> showSmbDialog = false
            showDavDialog -> showDavDialog = false
            showAddChooser -> showAddChooser = false
            showBrowser -> showBrowser = false
            browseSource != null -> browseSource = null
            detail != null -> detail = null
            searchOpen -> searchOpen = false
            aboutOpen -> aboutOpen = false
            diagOpen -> diagOpen = false
            tutorialOpen -> tutorialOpen = false
            haoOpen -> haoOpen = false
        }
    }

    Scaffold(
        containerColor = MaterialTheme.colorScheme.background,
        topBar = {
            // v0.16.8: STACKED wide form (tablet mode on a narrow
            // window — a portrait phone) trades the side rail for
            // a horizontal tab strip across the top: same six
            // tabs, same escape semantics, nothing squeezed.
            if (tabletMode && wideForm == WideForm.STACKED) {
                JiboNavTopBar(selected = tab, onSelect = { selectTab(it) })
            }
        },
        bottomBar = {
            // v0.16.7: tablet mode stands the tabs upright on the
            // left (JiboNavRail, inside the content row below) and
            // the bottom bar leaves entirely.
            if (!tabletMode) {
            NavigationBar(containerColor = MaterialTheme.colorScheme.surface) {
                // v0.14.3: six tabs, self-drawn icons (NavIcons.kt),
                // each with its own FIXED color (independent of the
                // theme): selected = full color for icon + label with
                // a low-alpha pill of the same hue; unselected = the
                // same hue at low alpha instead of the old stock grey.
                // v0.16.7: the tab list itself is JiboNavTabs now —
                // one definition for bar and rail alike.
                JiboNavTabs.forEachIndexed { idx, t ->
                    // v0.15.26: hand-rolled tab item. The stock
                    // NavigationBarItem kept painting a dark 64x32
                    // indicator pill behind our tile on the user's
                    // device even with indicatorColor = Transparent
                    // (two field screenshots), so the item is now a
                    // plain clickable column — tile + label, nothing
                    // else in the stack that could paint behind it.
                    val interaction = remember { androidx.compose.foundation.interaction.MutableInteractionSource() }
                    Column(
                        Modifier.weight(1f).fillMaxHeight()
                            .clickable(
                                interactionSource = interaction,
                                indication = null
                            ) { selectTab(idx) },
                        horizontalAlignment = Alignment.CenterHorizontally,
                        verticalArrangement = Arrangement.Center
                    ) {
                        Box(
                            Modifier.size(width = 46.dp, height = 30.dp)
                                .clip(RoundedCornerShape(10.dp))
                                .background(if (tab == idx) t.color else t.color.copy(alpha = 0.16f)),
                            contentAlignment = Alignment.Center
                        ) {
                            Icon(
                                t.icon, contentDescription = t.label,
                                tint = if (tab == idx) Color.White else t.color,
                                modifier = Modifier.size(20.dp)
                            )
                        }
                        Spacer(Modifier.height(3.dp))
                        Text(
                            t.label,
                            color = if (tab == idx) t.color else t.color.copy(alpha = 0.55f),
                            fontSize = 12.sp
                        )
                    }
                }
            }
            }
        }
    ) { padding ->
        // v0.16.7: the whole content tree reads the tablet flag
        // through LocalTabletMode; in tablet mode the rail stands
        // at the row's left and the pages take the rest.
        CompositionLocalProvider(
            LocalTabletMode provides tabletMode,
            LocalWideForm provides wideForm
        ) {
        Row(Modifier.fillMaxSize().padding(padding)) {
            // v0.16.8: the rail only stands where the form gives
            // it room (COMPACT icon-only, FULL labelled); STACKED
            // uses the top strip in the Scaffold's topBar instead.
            if (tabletMode && wideForm != WideForm.STACKED) {
                JiboNavRail(form = wideForm, selected = tab, onSelect = { selectTab(it) })
            }
            Box(Modifier.weight(1f).fillMaxHeight()) {
            // v0.14.3: wallpaper layer — composed ONLY while a main-tab
            // branch (主页/电影/剧集/历史/评分/我的/夯， or the empty
            // state) is on screen. Browse / detail / search / about
            // are full-screen branches whose look must not change
            // (the detail page has its own blurred backdrop), so the
            // layer simply isn't there under them.
            val onMainPages = detail == null && browseSource == null && !showBrowser &&
                !searchOpen && !aboutOpen && !diagOpen
            if (onMainPages) {
                WallpaperBackground(file = wallpaperFile, themeId = themeDef.id, isLight = themeDef.isLight, blurLevel = wallpaperBlur)
            }
            Box(Modifier.fillMaxSize().graphicsLayer { alpha = tabFade.value }) {
            when {
                showBrowser -> SmbBrowser(
                    onDone = { s -> persist(sources + s); showBrowser = false },
                    onCancel = { showBrowser = false },
                    defaultKind = addKindDefault
                )
                browseSource != null -> BrowseScreen(
                    source = browseSource!!,
                    onBack = { browseSource = null },
                    onPlay = { item, playlist -> play(context, item, playlist) },
                    onPinned = { applyRules() }
                )
                detail != null -> DetailScreen(
                    target = detail!!,
                    items = items,
                    sources = allSources,
                    progressAll = progressAll,
                    favorites = favorites,
                    watchedOv = watchedOv,
                    onBack = { detail = null },
                    onPlay = { item, playlist, startMs -> play(context, item, playlist, startMs) },
                    onBench = { item ->
                        // Bench from the saved position when the
                        // segment fits; a nearly-finished item
                        // benches from 0 (each stage then stops at
                        // the end-of-item, noted on the card).
                        val p = progressAll[item.uri]
                        val startMs = if (p != null && p.durationMs > 0 &&
                            p.positionMs > 0 && p.positionMs < p.durationMs - 70_000
                        ) p.positionMs else 0L
                        BenchSession.start(context, item, startMs)
                        playBench(context, item, 0, startMs)
                    },
                    onMutated = { refreshLibraryState() },
                    onKindChanged = { applyRules() }
                )
                searchOpen -> SearchScreen(
                    items = items,
                    sources = allSources,
                    favorites = favorites,
                    watchedOv = watchedOv,
                    progressAll = progressAll,
                    onBack = { searchOpen = false },
                    onOpen = { t -> detail = t; searchOpen = false },
                    onPlay = { item, playlist -> play(context, item, playlist) },
                    ratings = ratings
                )
                aboutOpen -> AboutScreen(onBack = { aboutOpen = false })
                diagOpen -> DiagLogScreen(onBack = { diagOpen = false })
                tutorialOpen -> TutorialScreen(onBack = { tutorialOpen = false })
                haoOpen -> HaoScreen(
                    items = items,
                    sources = allSources,
                    ratings = ratings,
                    favorites = favorites,
                    watchedOv = watchedOv,
                    progressAll = progressAll,
                    onBack = { haoOpen = false },
                    onOpenDetail = { detail = it },
                    onPlay = { item -> play(context, item, playlistFor(item)) },
                    scrollKey = "hao", savedScroll = shelfScroll, onScrollSave = { k, p -> shelfScroll = shelfScroll + (k to p) }
                )
                // The zero-library guide owns only the content tabs:
                // 历史/评分/我的 must stay reachable with an empty
                // library (backup restore and the tutorial live in
                // 我的) — an unscoped branch here made every bottom-
                // nav tap a no-op on this screen (field report,
                // 2026-11-03).
                (allSources.isEmpty() || (sources.isEmpty() && items.isEmpty())) && tab in 0..2 -> EmptyState(
                    onLocal = { addTestFolder() },
                    onSmb = { addKindDefault = SourceKind.AUTO; showSmbDialog = true },
                    onDav = { addKindDefault = SourceKind.AUTO; showDavDialog = true },
                    onNetwork = { addKindDefault = SourceKind.AUTO; showBrowser = true },
                    onManual = { addKindDefault = SourceKind.AUTO; showManualDialog = true }
                )
                tab == 0 -> HomeScreen(
                    items, progress, scanning, allSources,
                    favorites = favorites, watchedOv = watchedOv, progressAll = progressAll,
                    ratings = ratings,
                    onPlay = { play(context, it, playlistFor(it)) },
                    onOpenDetail = { detail = it },
                    onOpenSearch = { searchOpen = true },
                    onAdd = { openAdd(SourceKind.AUTO) },
                    onLongPressItems = { label, list -> kindMenu = label to list },
                    scrollKey = "home", savedScroll = shelfScroll, onScrollSave = { k, p -> shelfScroll = shelfScroll + (k to p) }, savedFilters = shelfFilters, onFilterSave = { k, v -> shelfFilters = shelfFilters + (k to v) }
                )
                tab == 1 -> MovieScreen(
                    items.filter { it.kind == Kind.MOVIE }, allSources,
                    library = items,
                    favorites = favorites, watchedOv = watchedOv, progressAll = progressAll,
                    ratings = ratings, durations = durations,
                    onOpenDetail = { detail = it },
                    onPlay = { play(context, it, playlistFor(it)) },
                    onAdd = { openAdd(SourceKind.MOVIE) },
                    onLongPressItems = { label, list -> kindMenu = label to list },
                    scrollKey = "movie", savedScroll = shelfScroll, onScrollSave = { k, p -> shelfScroll = shelfScroll + (k to p) }, savedFilters = shelfFilters, onFilterSave = { k, v -> shelfFilters = shelfFilters + (k to v) }
                )
                tab == 2 -> ShowScreen(
                    items.filter { it.kind == Kind.EPISODE }, allSources,
                    favorites = favorites, watchedOv = watchedOv, progressAll = progressAll,
                    ratings = ratings, durations = durations,
                    onOpenShow = { detail = DetailTarget.Show(it.name, it.sourceId) },
                    onPlay = { item, eps -> play(context, item, eps) },
                    onAdd = { openAdd(SourceKind.SHOW) },
                    onLongPressItems = { label, list -> kindMenu = label to list },
                    scrollKey = "show", savedScroll = shelfScroll, onScrollSave = { k, p -> shelfScroll = shelfScroll + (k to p) }, savedFilters = shelfFilters, onFilterSave = { k, v -> shelfFilters = shelfFilters + (k to v) }
                )
                // v0.14.3: history is a tab now (same screen, same
                // behavior; its 返回 lands back on the home tab).
                tab == 3 -> HistoryScreen(
                    items = items,
                    sources = allSources,
                    onBack = { tab = 0 },
                    onPlay = { item, startMs -> play(context, item, playlistFor(item), startMs) },
                    onChanged = { refreshLibraryState() }
                )
                // v0.14.3: ratings tab — rated movies + episodes by
                // star group; the 5-star tier lives in the 夯 hall.
                tab == 4 -> RatingsScreen(
                    items = items,
                    sources = allSources,
                    ratings = ratings,
                    favorites = favorites,
                    watchedOv = watchedOv,
                    progressAll = progressAll,
                    onOpenDetail = { detail = it },
                    onPlay = { item -> play(context, item, playlistFor(item)) },
                    onOpenHao = { haoOpen = true },
                    scrollKey = "ratings", savedScroll = shelfScroll, onScrollSave = { k, p -> shelfScroll = shelfScroll + (k to p) }
                )
                else -> MineScreen(
                    sources = sources,
                    errors = errors,
                    scanning = scanning,
                    // v0.16.7: the tablet-mode switch lives on this
                    // page; flipping it re-lays-out the whole shell
                    // (and every screen under LocalTabletMode) at
                    // once, no restart.
                    tabletMode = tabletMode,
                    onTabletModeChange = { v ->
                        Prefs.setTabletMode(context, v)
                        tabletMode = v
                        // v0.16.9: rotation follows the switch
                        // immediately — on unlocks the sensor,
                        // off re-locks portrait (and rotates
                        // back if currently sideways).
                        var ctx: android.content.Context? = context
                        while (ctx is ContextWrapper && ctx !is Activity) {
                            ctx = ctx.baseContext
                        }
                        (ctx as? Activity)?.let { applyTabletOrientation(it, v) }
                    },
                    deviceEnabled = deviceEnabled,
                    onToggleDevice = { v ->
                        Prefs.setDeviceSourceEnabled(context, v)
                        deviceEnabled = v
                    },
                    onAddLocal = { pendingLocalKind = SourceKind.AUTO; launchPicker() },
                    onAddSmb = { addKindDefault = SourceKind.AUTO; showSmbDialog = true },
                    onAddDav = { addKindDefault = SourceKind.AUTO; showDavDialog = true },
                    onBrowseNetwork = { addKindDefault = SourceKind.AUTO; showBrowser = true },
                    onAddSource = { s -> persist(sources + s) },
                    onBrowseSource = { browseSource = it },
                    onChangeKind = { s, k -> persist(sources.map { if (it.id == s.id) it.copy(kind = k) else it }) },
                    onDelete = { s ->
                        // v0.14.7: deleting a source takes its manual
                        // pins with it — pins used to survive every
                        // rescan, so content outlived its source
                        // ("删了源内容还在"). Match = pinned from the
                        // source, or uri under its FULL root path.
                        // Exclusion records under the source go too
                        // (dead records once the source is gone).
                        // This is NOT the exclusion mechanism: that
                        // one is "source stays, content goes".
                        val removedPins = ManualPins.removeIf(context) {
                            SourcePaths.belongsToSource(it, s, sources.map { x -> x.id }.toSet())
                        }
                        HiddenPaths.clearUnderSource(context, s)
                        // The preset test folder is app-owned: its
                        // delete takes the on-disk folder (sample
                        // clip included) with the source entry.
                        // Real sources never touch user files.
                        // Only the genuine app-owned test folder is
                        // deleted from disk; a forged/restored
                        // test-folder pointing elsewhere loses just
                        // its source entry (bug-hunt S1/D1).
                        val safeTestFolder = Sources.isSafeTestFolder(context, s)
                        if (safeTestFolder) {
                            try { File(s.root).deleteRecursively() } catch (_: Exception) { }
                        }
                        persist(sources.filter { it.id != s.id })
                        if (safeTestFolder) {
                            Toast.makeText(context, "测试文件夹已删除", Toast.LENGTH_SHORT).show()
                        }
                        if (removedPins > 0) {
                            Toast.makeText(
                                context,
                                "已一并移除该源的 $removedPins 个手动添加条目",
                                Toast.LENGTH_SHORT
                            ).show()
                        }
                    },
                    onRescan = { rescan() },
                    onClearProgress = {
                        scope.launch {
                            try {
                                AppDb.get(context).progressDao().clearAll()
                                progress = emptyList()
                                progressAll = emptyMap()
                            } catch (_: Exception) {
                            }
                        }
                    },
                    onThemeSelected = onThemeSelected,
                    onOpenAbout = { aboutOpen = true },
                    onOpenDiag = { diagOpen = true },
                    onOpenTutorial = { tutorialOpen = true },
                    onWallpaperChanged = { wallpaperVer++ },
                    onHiddenRestored = { applyRules() }
                )
            }
            }
            }
        }
        }
    }

    if (showSmbDialog) {
        SmbSourceDialog(
            onDismiss = { showSmbDialog = false },
            onAdd = { s -> persist(sources + s); showSmbDialog = false },
            defaultKind = addKindDefault
        )
    }
    if (showDavDialog) {
        DavSourceDialog(
            onDismiss = { showDavDialog = false },
            onAdd = { s -> persist(sources + s); showDavDialog = false },
            defaultKind = addKindDefault
        )
    }
    // v0.14 (F): the shared add chooser behind every page's 「添加」.
    if (showAddChooser) {
        AddSourceChooser(
            defaultKind = addKindDefault,
            sources = allSources,
            onDismiss = { showAddChooser = false },
            onLocal = { showAddChooser = false; launchPicker() },
            onNetwork = { showAddChooser = false; showBrowser = true },
            onSmb = { showAddChooser = false; showSmbDialog = true },
            onDav = { showAddChooser = false; showDavDialog = true },
            onManual = { showAddChooser = false; showManualDialog = true },
            onBrowseSource = { s -> showAddChooser = false; browseSource = s }
        )
    }
    if (showManualDialog) {
        ManualUrlDialog(
            defaultKind = addKindDefault,
            onDismiss = { showManualDialog = false },
            onConfirm = { url, user, pass, kind ->
                showManualDialog = false
                addManualUrl(url, user, pass, kind)
            }
        )
    }
    // v0.14 (D): long-press kind menu for library posters.
    kindMenu?.let { (label, targets) ->
        // v0.14.7: removal is by FOLDER PATH, not per item — the row
        // names the unit and the full affected count, so a folder
        // shared with unrelated files never surprises. The count is
        // computed against the whole visible library.
        val removeFolders = targets.map { HiddenPaths.folderOf(it.uri) }
            .filter { it.isNotEmpty() }.distinct()
        val removeCount = items.count { candidate ->
            removeFolders.any { HiddenPaths.isUnderFolder(candidate.uri, it) }
        }
        val titleText = if (targets.size > 1) {
            val unit = if (targets.all {
                    it.kind == Kind.EPISODE || Scanner.showNameOf(it.title) != null
                }) "集" else "条"
            "《$label》共 ${targets.size} $unit"
        } else "《$label》"
        AlertDialog(
            onDismissRequest = { kindMenu = null },
            containerColor = MaterialTheme.colorScheme.surface,
            title = { Text(titleText, color = MaterialTheme.colorScheme.onSurface, maxLines = 2, overflow = TextOverflow.Ellipsis) },
            text = {
                Column {
                    TextButton(onClick = {
                        kindMenu = null
                        val first = targets.first()
                        play(context, first, if (targets.size > 1) targets else playlistFor(first))
                    }) { Text("直接播放", color = MaterialTheme.colorScheme.primary, fontSize = 16.sp) }
                    TextButton(onClick = {
                        targets.forEach { KindOverrides.set(context, ItemState.key(it), SourceKind.SHOW) }
                        kindMenu = null
                        applyRules()
                        Toast.makeText(context, "已设为剧集", Toast.LENGTH_SHORT).show()
                    }) { Text("设为剧集", color = MaterialTheme.colorScheme.primary, fontSize = 16.sp) }
                    TextButton(onClick = {
                        targets.forEach { KindOverrides.set(context, ItemState.key(it), SourceKind.MOVIE) }
                        kindMenu = null
                        applyRules()
                        Toast.makeText(context, "已设为电影", Toast.LENGTH_SHORT).show()
                    }) { Text("设为电影", color = MaterialTheme.colorScheme.primary, fontSize = 16.sp) }
                    TextButton(onClick = {
                        targets.forEach { KindOverrides.set(context, ItemState.key(it), null) }
                        kindMenu = null
                        applyRules()
                        Toast.makeText(context, "已恢复自动归属", Toast.LENGTH_SHORT).show()
                    }) { Text("恢复自动归属", color = MaterialTheme.colorScheme.primary, fontSize = 16.sp) }
                    // v0.14.7: one removal row for every item (this
                    // replaces the pins-only 「移除手动添加」 row).
                    // Exclusion suppresses display only — pins and
                    // kind overrides under the folder are untouched,
                    // and 「我的 → 已移除条目」 restores the path.
                    // v0.15.74: single-file removal — only when the
                    // poster resolves to exactly one file (a movie or
                    // a loose single). Shows hide per-episode from the
                    // detail page instead.
                    if (targets.size == 1) {
                        TextButton(onClick = {
                            HiddenPaths.hideFile(context, targets.first().uri)
                            kindMenu = null
                            applyRules()
                            Toast.makeText(context, "已从片库移除这一条", Toast.LENGTH_SHORT).show()
                        }) { Text("只移除这一条", color = MaterialTheme.colorScheme.error, fontSize = 16.sp) }
                    }
                    if (removeFolders.isNotEmpty()) {
                        TextButton(onClick = {
                            removeFolders.forEach { HiddenPaths.hideFolder(context, it) }
                            kindMenu = null
                            applyRules()
                            Toast.makeText(context, "已从片库移除", Toast.LENGTH_SHORT).show()
                        }) {
                            Text(
                                if (removeFolders.size == 1) "从片库移除此文件夹（共 $removeCount 条）"
                                else "从片库移除这些文件夹（共 $removeCount 条）",
                                color = MaterialTheme.colorScheme.error, fontSize = 16.sp
                            )
                        }
                    }
                }
            },
            confirmButton = {},
            dismissButton = {
                TextButton(onClick = { kindMenu = null }) { Text("取消", color = MaterialTheme.colorScheme.onSurfaceVariant) }
            }
        )
    }
}


/**
 * Flat tonal button — the app's standard action button since v0.10/G:
 * solid secondaryContainer fill, NO outline, NO shadow, stadium shape
 * (Material3 Button default), text in onSecondaryContainer.
 */
@Composable
fun TonalButton(
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
    contentPadding: PaddingValues = ButtonDefaults.ContentPadding,
    content: @Composable RowScope.() -> Unit
) {
    Button(
        onClick = onClick,
        // TV 遥控焦点环（橙边+微放大），手机触摸不触发。
        modifier = if (Prefs.isTv) modifier.tvFocusRing(CircleShape) else modifier,
        colors = ButtonDefaults.buttonColors(
            containerColor = MaterialTheme.colorScheme.secondaryContainer,
            contentColor = MaterialTheme.colorScheme.onSecondaryContainer
        ),
        contentPadding = contentPadding,
        content = content
    )
}

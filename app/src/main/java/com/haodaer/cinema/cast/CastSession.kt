package com.haodaer.cinema.cast

import android.content.Context
import android.net.Uri
import com.haodaer.cinema.core.DiagLog
import com.haodaer.cinema.Sources
import com.haodaer.cinema.Subs
import com.haodaer.cinema.parseSmbItemUri
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File

/** What the controller UI renders. */
data class CastUiState(
    val active: Boolean = false,
    val deviceName: String = "",
    val title: String = "",
    val uri: String = "",
    /** UPnP transport state verbatim: PLAYING / PAUSED_PLAYBACK /
     * STOPPED / TRANSITIONING / NO_MEDIA_PRESENT / "". */
    val transport: String = "",
    val positionMs: Long = 0,
    val durationMs: Long = 0,
    val volume: Int? = null,
    val linkLost: Boolean = false
)

/**
 * The cast session: owns the media proxy server, the SOAP control
 * channel, and the position-poll loop for one (device, item) pair.
 * Deliberate simplifications (research report §3.3): no GENA
 * eventing — state is polled every 2s and the TV is authoritative;
 * a dead link surfaces as linkLost with a one-tap re-cast, never
 * as a pretend-seamless reconnect.
 */
object CastSession {

    val state = MutableStateFlow(CastUiState())

    /** (itemUri, positionMs) left by the last ended cast, for the
     * player page to resume locally. Consumed once. */
    @Volatile
    private var lastEnd: Pair<String, Long>? = null

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private var device: CastDevice? = null
    private var server: CastServer? = null
    private var pollJob: Job? = null
    private var pendingResumeMs: Long = 0
    private var resumeSeekDone: Boolean = true
    private var pollFailures: Int = 0
    private var stoppedPolls: Int = 0

    fun isActiveFor(uri: String): Boolean =
        state.value.active && state.value.uri == uri

    fun consumeLastEnd(uri: String): Long? {
        val e = lastEnd ?: return null
        if (e.first != uri) return null
        lastEnd = null
        return e.second
    }

    /** Display name + subtitle presence for an item uri — what the
     * picker needs before a session exists. */
    data class ItemProbe(val fileName: String, val hasSubtitle: Boolean)

    fun probeItem(context: Context, itemUri: String): ItemProbe {
        val fileName = fileNameOf(context, itemUri)
        return ItemProbe(fileName, findSubtitle(context, itemUri) != null)
    }

    private fun fileNameOf(context: Context, itemUri: String): String {
        return when {
            itemUri.startsWith("cinema-smb://") -> {
                val t = parseSmbItemUri(itemUri)
                Uri.decode(t?.third?.substringAfterLast('/') ?: "movie")
            }
            itemUri.startsWith("http") -> {
                val seg = Uri.parse(itemUri).lastPathSegment ?: "movie"
                Uri.decode(seg)
            }
            itemUri.startsWith("content://") -> {
                // Synthesize from the resolver's MIME type — SAF
                // document ids do not reliably carry the real name.
                val type = try {
                    context.contentResolver.getType(Uri.parse(itemUri))
                } catch (_: Exception) { null }
                when (type) {
                    "video/x-matroska" -> "movie.mkv"
                    "video/mp4" -> "movie.mp4"
                    "video/x-msvideo" -> "movie.avi"
                    "video/MP2T" -> "movie.ts"
                    "video/webm" -> "movie.webm"
                    "video/quicktime" -> "movie.mov"
                    else -> "movie.mp4"
                }
            }
            else -> Uri.decode(itemUri.substringAfterLast('/')).ifBlank { "movie" }
        }
    }

    /** The item's downloaded/sidecar subtitle, if any — ASSRT and
     * sidecar subtitles both land in Subs' per-item cache folder.
     * SRT only: TVs do not render ASS styling, so an .ass is not
     * offered (the UI warning covers this case via hasSubtitle). */
    private fun findSubtitle(context: Context, itemUri: String): File? {
        val dir = try { Subs.cacheDir(context, itemUri) } catch (_: Exception) { return null }
        val files = dir.listFiles() ?: return null
        val srts = files.filter {
            it.isFile && it.name.endsWith(".srt", ignoreCase = true) && it.length() > 0
        }
        if (srts.isEmpty()) return null
        return srts.sortedWith(
            compareByDescending<File> { f ->
                f.name.lowercase().let {
                    it.contains("zh") || it.contains("chs") ||
                        it.contains("简") || it.contains("中")
                }
            }.thenBy { it.name }
        ).first()
    }

    /** Builds the proxy backend factory for an item uri. */
    private fun backendFactory(
        context: Context,
        itemUri: String
    ): (() -> CastRangeSource?)? {
        val app = context.applicationContext
        return when {
            itemUri.startsWith("cinema-smb://") -> {
                val t = parseSmbItemUri(itemUri) ?: return null
                val source = Sources.load(app).firstOrNull { it.id == t.first }
                    ?: return null
                val winPath = t.third.replace('/', '\\')
                val factory: () -> CastRangeSource? = {
                    try {
                        SmbRangeSource(source, t.second, winPath)
                    } catch (e: Exception) {
                        DiagLog.log("投屏", "SMB 代理打开失败：${e.message}")
                        null
                    }
                }
                factory
            }
            itemUri.startsWith("http") -> {
                // S9/D5: credentials only for an exact origin +
                // path-segment match. String-prefix matching sent
                // 192.168.1.1's Basic auth to 192.168.1.10; among
                // exact matches the longest root path wins (the
                // most specific source).
                val source = Sources.load(app)
                    .filter { sourceMatchesItem(it.root, itemUri) }
                    .maxByOrNull { Uri.parse(it.root).pathSegments.size }
                val factory: () -> CastRangeSource? = {
                    DavRangeSource(itemUri, source?.basicAuth())
                }
                factory
            }
            itemUri.startsWith("content://") || itemUri.startsWith("file://") -> {
                val uri = Uri.parse(itemUri)
                val factory: () -> CastRangeSource? = {
                    try {
                        LocalRangeSource(app, uri)
                    } catch (e: Exception) {
                        DiagLog.log("投屏", "本地代理打开失败：${e.message}")
                        null
                    }
                }
                factory
            }
            else -> null
        }
    }

    /**
     * Fetches the device's sink list (cached on the device) and
     * returns user-facing capability warnings for the confirm step:
     * format-wall risks, stated before the cast starts (report §4).
     */
    suspend fun assess(
        context: Context,
        dev: CastDevice,
        itemUri: String
    ): List<String> {
        if (dev.sinkProtocols.isBlank()) {
            dev.sinkProtocols = CastControl.sinkProtocols(dev)
        }
        val probe = probeItem(context, itemUri)
        val warnings = mutableListOf<String>()
        val sinks = dev.sinkProtocols
        if (sinks.isNotBlank()) {
            val mime = CastControl.mimeForName(probe.fileName)
            val entries = sinks.split(",").map { it.trim() }
            val supported = entries.any { e ->
                val p = e.split(":")
                p.size >= 3 && p[0] == "http-get" &&
                    (p[2] == mime || p[2] == "*" || p[2] == "video/*")
            }
            if (!supported) {
                warnings += "这台电视未声明支持此格式（${probe.fileName.substringAfterLast('.', "").uppercase()}），可能无法播放或无声（如 DTS 音轨）"
            }
        }
        if (probe.hasSubtitle) {
            warnings += "外挂字幕只有部分品牌电视能显示，多数电视上字幕不会出现"
        }
        return warnings
    }

    /** Starts a cast. Returns false when any step the TV must
     * answer (proxy start, SetAVTransportURI, Play) fails. */
    suspend fun start(
        context: Context,
        dev: CastDevice,
        itemUri: String,
        title: String,
        positionMs: Long
    ): Boolean = withContext(Dispatchers.IO) {
        val app = context.applicationContext
        stopInternal()
        val factory = backendFactory(context, itemUri) ?: run {
            DiagLog.log("投屏", "无法为该条目建立代理：${redactUrlSecrets(itemUri.substringBefore('?'))}")
            return@withContext false
        }
        val probe = probeItem(context, itemUri)
        val subtitle = findSubtitle(context, itemUri)
        val token = randomToken()
        val srv = CastServer(
            token = token,
            videoFileName = probe.fileName,
            videoFactory = factory,
            subtitleFile = { subtitle },
            subtitleUrl = { sessionSubtitleUrl }
        )
        try {
            srv.startServer()
        } catch (e: Exception) {
            DiagLog.log("投屏", "代理服务启动失败：${e.message}")
            return@withContext false
        }
        server = srv
        val ip = CastNet.localIpv4()?.hostAddress ?: run {
            DiagLog.log("投屏", "找不到局域网地址，投屏中止")
            stopInternal()
            return@withContext false
        }
        val base = "http://$ip:${srv.listeningPort}"
        val videoUrl = base + srv.videoPath
        sessionSubtitleUrl = if (subtitle != null) base + srv.subtitlePath else null
        if (dev.sinkProtocols.isBlank()) {
            dev.sinkProtocols = CastControl.sinkProtocols(dev)
        }
        val protocolInfo = CastControl.protocolInfoFor(dev.sinkProtocols, probe.fileName)
        val didl = CastControl.buildDidl(title, videoUrl, protocolInfo, sessionSubtitleUrl)
        device = dev
        pendingResumeMs = positionMs
        resumeSeekDone = positionMs <= 0
        pollFailures = 0
        stoppedPolls = 0
        if (!CastControl.setUri(dev, videoUrl, didl)) {
            DiagLog.log("投屏", "SetAVTransportURI 被电视拒绝")
            stopInternal()
            return@withContext false
        }
        if (!CastControl.play(dev)) {
            DiagLog.log("投屏", "Play 被电视拒绝")
            stopInternal()
            return@withContext false
        }
        CastService.start(app, title, dev.name)
        state.value = CastUiState(
            active = true,
            deviceName = dev.name,
            title = title,
            uri = itemUri,
            transport = "TRANSITIONING",
            positionMs = positionMs,
            durationMs = 0,
            volume = null
        )
        // S8/D4: videoUrl embeds the session token — never log it.
        DiagLog.log("投屏", "已投屏到「${dev.name}」：$title")
        startPolling(app)
        // Volume capability is probed once — the slider only
        // appears when the renderer actually answers.
        scope.launch {
            val v = CastControl.getVolume(dev)
            if (v != null && state.value.active) {
                state.value = state.value.copy(volume = v)
            }
        }
        true
    }

    @Volatile
    private var sessionSubtitleUrl: String? = null

    private fun startPolling(context: Context) {
        pollJob?.cancel()
        pollJob = scope.launch {
            while (true) {
                delay(2000)
                val dev = device ?: break
                if (!state.value.active) break
                val (pos, dur) = CastControl.positionInfo(dev)
                val transport = CastControl.transportState(dev)
                if (pos == null && transport == null) {
                    pollFailures++
                    if (pollFailures >= 3 && !state.value.linkLost) {
                        state.value = state.value.copy(linkLost = true)
                        DiagLog.log("投屏", "与电视的控制通道中断（轮询连续失败）")
                    }
                    continue
                }
                pollFailures = 0
                val cur = state.value
                val newPos = pos ?: cur.positionMs
                val newDur = dur ?: cur.durationMs
                val newTransport = transport ?: cur.transport
                state.value = cur.copy(
                    positionMs = newPos,
                    durationMs = if (newDur > 0) newDur else cur.durationMs,
                    transport = newTransport,
                    linkLost = false
                )
                // Resume: once the TV is really PLAYING, jump to
                // the position the user was at on the phone.
                if (!resumeSeekDone && newTransport == "PLAYING") {
                    if (newPos < pendingResumeMs - 1500) {
                        CastControl.seekRelTime(dev, pendingResumeMs)
                        DiagLog.log("投屏", "续播定位到 ${pendingResumeMs}ms")
                    }
                    resumeSeekDone = true
                }
                // The TV ended playback on its own (finished, or
                // stopped from the TV remote): two consecutive
                // STOPPED polls close the session cleanly.
                if (newTransport == "STOPPED" || newTransport == "NO_MEDIA_PRESENT") {
                    stoppedPolls++
                    if (stoppedPolls >= 2) {
                        val endPos = if (newDur > 0 && newPos >= newDur - 5000) 0L else newPos
                        lastEnd = state.value.uri to endPos
                        DiagLog.log("投屏", "电视端已结束播放，会话关闭")
                        stopInternal()
                        CastService.stop(context)
                        break
                    }
                } else {
                    stoppedPolls = 0
                }
            }
        }
    }

    fun togglePlayPause() {
        val dev = device ?: return
        val playing = state.value.transport == "PLAYING"
        scope.launch {
            if (playing) CastControl.pause(dev) else CastControl.play(dev)
        }
    }

    fun seekTo(ms: Long) {
        val dev = device ?: return
        scope.launch { CastControl.seekRelTime(dev, ms) }
    }

    fun setVolume(v: Int) {
        val dev = device ?: return
        state.value = state.value.copy(volume = v)
        scope.launch { CastControl.setVolume(dev, v) }
    }

    /** One-tap re-cast after a link loss: same device + item at
     * the last known position. */
    fun recast(context: Context) {
        val dev = device ?: return
        val cur = state.value
        scope.launch {
            start(context, dev, cur.uri, cur.title, cur.positionMs)
        }
    }

    /** User-initiated stop: the TV is told to stop, the proxy
     * shuts down, and the end position is left for the player
     * page to resume from locally. */
    fun stop(context: Context) {
        val cur = state.value
        if (cur.active) {
            lastEnd = cur.uri to cur.positionMs
        }
        val dev = device
        scope.launch { if (dev != null) CastControl.stop(dev) }
        stopInternal()
        CastService.stop(context)
    }

    private fun stopInternal() {
        pollJob?.cancel()
        pollJob = null
        try { server?.stop() } catch (_: Exception) { }
        server = null
        device = null
        sessionSubtitleUrl = null
        if (state.value.active) {
            state.value = CastUiState()
        }
    }

    private fun randomToken(): String {
        // D4: 24 chars over a 31-symbol alphabet ≈ 119 bits (was
        // 8 chars ≈ 40 bits, enumerable on the LAN with no rate
        // limit while a session is live).
        val alphabet = "abcdefghjkmnpqrstuvwxyz23456789"
        val rnd = java.security.SecureRandom()
        return buildString { repeat(24) { append(alphabet[rnd.nextInt(alphabet.length)]) } }
    }

    /** Exact credential-scope match (S9/D5): same scheme, host
     * and effective port, and the root's path segments are a
     * segment-boundary prefix of the item's. Userinfo in either
     * URL is ignored for matching (credentials come from the
     * source's fields, and only ever go to this exact origin). */
    private fun sourceMatchesItem(root: String, itemUri: String): Boolean {
        val r = Uri.parse(root)
        val i = Uri.parse(itemUri)
        val rScheme = r.scheme?.lowercase() ?: return false
        if (rScheme != "http" && rScheme != "https") return false
        if (rScheme != i.scheme?.lowercase()) return false
        val rHost = r.host?.lowercase() ?: return false
        if (rHost != i.host?.lowercase()) return false
        fun effPort(u: Uri): Int =
            if (u.port > 0) u.port else if (u.scheme == "https") 443 else 80
        if (effPort(r) != effPort(i)) return false
        val rSegs = r.pathSegments
        val iSegs = i.pathSegments
        if (rSegs.size > iSegs.size) return false
        return rSegs.indices.all { rSegs[it] == iSegs[it] }
    }
}

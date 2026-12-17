package com.haodaer.cinema
import com.haodaer.cinema.core.PowerRecord
import com.haodaer.cinema.core.formatMbps
import com.haodaer.cinema.core.PowerRecords
import com.haodaer.cinema.core.Prefs
import com.haodaer.cinema.core.DeviceProfile
import com.haodaer.cinema.core.DiagLog
import com.haodaer.cinema.core.PerfSampler
import com.haodaer.cinema.core.formatRate
import com.haodaer.cinema.core.BenchRecords
import com.haodaer.cinema.core.BenchAccumulator
import com.haodaer.cinema.core.BenchSession
import com.haodaer.cinema.core.RootReader
import com.haodaer.cinema.core.GpuBoost

import android.app.ActivityManager
import android.app.AlertDialog
import android.app.Dialog
import android.app.PictureInPictureParams
import android.content.Intent
import android.content.pm.ActivityInfo
import androidx.activity.OnBackPressedCallback
import android.content.ContentValues
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.drawable.ColorDrawable
import android.graphics.drawable.GradientDrawable
import android.media.AudioManager
import android.media.audiofx.BassBoost
import android.media.audiofx.Equalizer
import android.media.audiofx.LoudnessEnhancer
import android.media.audiofx.Virtualizer
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.provider.MediaStore
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.text.TextUtils
import android.util.Rational
import android.view.GestureDetector
import android.view.Gravity
import android.view.MotionEvent
import android.view.PixelCopy
import android.view.Surface
import android.view.SurfaceView
import android.view.TextureView
import android.view.View
import android.view.ViewGroup
import android.widget.FrameLayout
import android.widget.GridLayout
import android.widget.HorizontalScrollView
import android.widget.LinearLayout
import android.widget.PopupMenu
import android.widget.ProgressBar
import android.widget.ScrollView
import android.widget.SeekBar
import android.widget.Switch
import android.widget.TextView
import android.widget.Toast
import androidx.activity.ComponentActivity
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.WindowInsetsControllerCompat
import androidx.lifecycle.lifecycleScope
import androidx.media3.common.C
import androidx.media3.common.Format
import androidx.media3.common.MimeTypes
import androidx.media3.common.MediaItem
import androidx.media3.common.PlaybackException
import androidx.media3.common.Player
import androidx.media3.datasource.DataSource
import androidx.media3.datasource.DefaultDataSource
import androidx.media3.datasource.DefaultHttpDataSource
import androidx.media3.exoplayer.DefaultLoadControl
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.exoplayer.analytics.AnalyticsListener
import androidx.media3.exoplayer.source.DefaultMediaSourceFactory
import androidx.media3.exoplayer.trackselection.DefaultTrackSelector
import androidx.media3.ui.AspectRatioFrameLayout
import androidx.media3.ui.PlayerView
import androidx.media3.ui.TrackSelectionDialogBuilder
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.async
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import kotlin.math.abs
import kotlin.math.roundToInt

/** One playable entry in the player's (optional) episode playlist.
 * [sizeBytes] is the scanned file size (0 = unknown); v0.14.6 uses
 * it to derive an average bitrate when the container has none. */
private data class EpRef(val uri: String, val title: String, val sizeBytes: Long = 0L, val sourceId: String = "")


/** Bug-hunt F11: data-source routing per ITEM, not per first item.
 * Each open() resolves the entry's own source (SMB uri host = source
 * id; http entries match the queue by uri) and delegates to that
 * source's factory, cached per source id. A queue spanning sources
 * (manual pins, mixed folders) no longer plays later items through
 * the first item's SMB/auth factory — or fails for lack of one. */
private class RoutingDataSource(
    private val context: android.content.Context,
    private val queue: () -> List<EpRef>,
    private val fallbackSourceId: () -> String
) : DataSource {
    private val listeners = mutableListOf<androidx.media3.datasource.TransferListener>()
    private var delegate: DataSource? = null
    override fun addTransferListener(l: androidx.media3.datasource.TransferListener) {
        listeners += l
        delegate?.addTransferListener(l)
    }
    override fun open(dataSpec: androidx.media3.datasource.DataSpec): Long {
        val uri = dataSpec.uri.toString()
        val factory = factoryFor(uri)
        val d = factory.createDataSource()
        listeners.forEach { d.addTransferListener(it) }
        delegate = d
        return d.open(dataSpec)
    }
    override fun read(buffer: ByteArray, offset: Int, length: Int): Int =
        delegate?.read(buffer, offset, length) ?: -1
    override fun getUri(): Uri? = delegate?.uri
    override fun getResponseHeaders(): Map<String, List<String>> =
        delegate?.responseHeaders ?: emptyMap()
    override fun close() {
        try { delegate?.close() } finally { delegate = null }
    }
    private fun factoryFor(uri: String): DataSource.Factory {
        val entrySourceId = when {
            uri.startsWith("cinema-smb://") -> parseSmbItemUri(uri)?.first
            else -> queue().firstOrNull { it.uri == uri }?.sourceId
                ?.takeIf { it.isNotEmpty() }
        } ?: fallbackSourceId()
        synchronized(cache) {
            cache[entrySourceId + "|" + uri.substringBefore("://")]?.let { return it }
            val source = Sources.find(context, entrySourceId)
            val f: DataSource.Factory = when {
                uri.startsWith("cinema-smb://") && source != null &&
                    source.type == SourceType.SMB -> SmbDataSourceFactory(source)
                uri.startsWith("http") && source?.basicAuth() != null -> {
                    val http = DefaultHttpDataSource.Factory()
                        .setConnectTimeoutMs(15_000)
                        .setReadTimeoutMs(30_000)
                        .setDefaultRequestProperties(
                            mapOf("Authorization" to source.basicAuth()!!)
                        )
                        // Bug-hunt S7 (suspected): no cross-protocol
                        // redirect hop carrying Basic credentials.
                        .setAllowCrossProtocolRedirects(false)
                    DefaultDataSource.Factory(context, http)
                }
                uri.startsWith("http") -> {
                    val http = DefaultHttpDataSource.Factory()
                        .setConnectTimeoutMs(15_000)
                        .setReadTimeoutMs(30_000)
                        .setAllowCrossProtocolRedirects(true)
                    DefaultDataSource.Factory(context, http)
                }
                else -> DefaultDataSource.Factory(context)
            }
            cache[entrySourceId + "|" + uri.substringBefore("://")] = f
            return f
        }
    }
    companion object {
        private val cache = HashMap<String, DataSource.Factory>()
    }
}

class PlayerActivity : ComponentActivity(), ModalHudHost {
    override fun attachBaseContext(newBase: android.content.Context) {
        super.attachBaseContext(TvDensity.wrap(newBase))
    }
    private lateinit var player: ExoPlayer
    private lateinit var playerView: PlayerView
    private lateinit var dsFactory: DataSource.Factory
    private lateinit var decoderChip: TextView
    private lateinit var decoderStatus: TextView
    private lateinit var tunnelStatus: TextView
    private lateinit var topBar: LinearLayout
    private var chipsWantedVisible = true
    private lateinit var speedChip: TextView
    private lateinit var resizeChip: TextView
    private lateinit var playModeChip: TextView
    private var playMode: Int = 0
    private lateinit var gestureHint: TextView
    private lateinit var loadingBox: LinearLayout
    private lateinit var loadingText: TextView
    private var loadingJob: Job? = null
    private var firstFrameRendered = false
    // v0.14.3: open-start timestamp for the diagnostic log's
    // first-frame latency line (set in loadCurrent / on transitions).
    private var openStartMs = 0L
    // v0.14.5: the first-frame LOG line gets its own once-per-item
    // gate, separate from firstFrameRendered (which the watchdog
    // and deadline logic reuse). onRenderedFirstFrame refires on
    // seeks and decoder rebuilds of the SAME item; without this
    // gate the field log showed one 「首帧」 per refire with the
    // latency growing monotonically (808ms → 336s), because the
    // rebuild path deliberately does not restart openStartMs.
    // Reset where a NEW item starts (loadCurrent / transition) —
    // NOT on rebuild, or a degrade chain would log again.
    private var firstFrameLogged = false
    private var videoDecoderName: String? = null
    private var audioDecoderName: String? = null
    private var saveJob: Job? = null
    private var watchdogJob: Job? = null
    private var videoUri: String = ""
    private var videoTitle: String = ""
    private var decoderMode: Int = 0
    private var speedIdx: Int = 3 // index of 1.0x in SPEEDS
    private var gesturesOn: Boolean = true
    private var currentSource: MediaSource? = null

    // ---------- v0.9: MX feature group state ----------
    private lateinit var chipRow: LinearLayout
    private var muteChip: TextView? = null
    private var rotateChip: TextView? = null
    private var sleepChip: TextView? = null
    private var abChip: TextView? = null
    private var nightChip: TextView? = null
    private var bgChip: TextView? = null
    private var perfChip: TextView? = null
    private var hrChip: TextView? = null
    private var muted = false
    private var lastVolume = 1f
    private var rotateState = 0 // 0 = lock landscape, 1 = auto, 2 = lock portrait
    private var sleepDeadlineMs = 0L
    private var sleepAfterCurrent = false
    private var abA = -1L
    private var abB = -1L
    private var abJob: Job? = null
    private var nightLevel = 0
    private lateinit var nightOverlay: View
    private var equalizer: Equalizer? = null
    // v0.12.3 audio FX suite: the three slider effects beside the EQ,
    // all attached to the player's audio session like the EQ is.
    private var bassBoost: BassBoost? = null
    private var virtualizer: Virtualizer? = null
    private var loudnessFx: LoudnessEnhancer? = null
    private var fxSessionId: Int = 0
    // v0.12.3: user's tunneling kill-switch (Prefs, default on).
    private var tunnelingOn: Boolean = true
    private var eqBandCount = 0
    private var eqMinLevel = 0
    private var eqMaxLevel = 0
    private var eqWanted = false
    private var bgPlayOn = false
    private var bgServiceStarted = false
    private var inPip = false

    // ---------- v0.9: performance HUD / power / net speed ----------
    private lateinit var perf: PerfSampler

    // ---- v0.15.20: 一键性能测试 — this page runs the Exo stage.
    // Armed ONLY by the "bench" intent extra + a live BenchSession
    // whose current stage is this page's kernel; otherwise every
    // field here stays inert and playback is untouched. ----
    private var benchActive = false
    private var benchDone = false
    private val benchAcc = BenchAccumulator()
    private var benchSecs = 0
    private var benchStalls = 0
    private var benchLastPos = -1L
    private var benchDropBase: Long? = null
    private lateinit var benchBanner: TextView
    private val benchHandler = Handler(Looper.getMainLooper())
    private val benchLoop = object : Runnable {
        override fun run() {
            if (!benchActive || benchDone) return
            benchTick()
            if (benchActive && !benchDone) benchHandler.postDelayed(this, 1000)
        }
    }

    private fun benchInit() {
        if (!intent.getBooleanExtra("bench", false)) return
        if (!BenchSession.matches(this, 0, intent.getStringExtra("uri"))) return
        benchActive = true
        // v0.15.21 fix (0.15.20 field catch): the bench feeds
        // on PerfSampler, whose root-backed metrics only flow
        // once the root channel has been PROBED — and the
        // probe triggers (HUD open / info dialog) may never
        // fire on a straight detail-to-bench run, which shipped
        // a first scorecard full of unreadable metrics. A
        // benchmark is a UI-triggered probe moment in its own
        // right (same contract as first HUD open); maybeProbe
        // stays a no-op when root is live, refused or off.
        RootReader.maybeProbe(this)
        benchBanner = TextView(this).apply {
            setTextColor(0xFFFFFFFF.toInt())
            textSize = 13f
            setPadding(dp(12), dp(7), dp(12), dp(7))
            setBackgroundColor(0xD92C3E50.toInt())
            val lp = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.WRAP_CONTENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            )
            lp.bottomMargin = dp(6)
            layoutParams = lp
            setOnClickListener { benchAbortDialog() }
        }
        benchBanner.text = "性能测试 Exo · 准备中…（点此结束）"
        hudBox.addView(benchBanner, 0)
        benchHandler.postDelayed(benchLoop, 1000)
        DiagLog.log("性能", "跑分段开始：Exo")
    }

    private fun benchTick() {
        if (isFinishing || isDestroyed) { benchActive = false; return }
        if (!benchPlayingNow()) {
            benchBanner.text = "性能测试 Exo · 等待播放… $benchSecs/${BenchSession.SEGMENT_SECONDS} 秒（点此结束）"
            return
        }
        lifecycleScope.launch {
            val snap = withContext(Dispatchers.IO) { perf.sample() }
            if (!benchActive || benchDone) return@launch
            updateHudText(snap)
            val dropNow = benchDropsNow()
            if (benchDropBase == null && dropNow != null) benchDropBase = dropNow
            benchAcc.add(snap)
            val pos = benchPosNow()
            if (pos != null) {
                if (benchLastPos >= 0 && pos - benchLastPos in 0..699) benchStalls++
                benchLastPos = pos
            }
            benchSecs++
            benchBanner.text = "性能测试 Exo · $benchSecs/${BenchSession.SEGMENT_SECONDS} 秒（点此结束）"
            if (benchSecs >= BenchSession.SEGMENT_SECONDS) benchFinish()
        }
    }

    private fun benchFinish() {
        if (benchDone) return
        benchDone = true
        benchActive = false
        benchHandler.removeCallbacks(benchLoop)
        val dropNow = benchDropsNow()
        val drops = if (dropNow != null && benchDropBase != null) {
            (dropNow - benchDropBase!!).coerceAtLeast(0)
        } else null
        val label = runCatching { hudText.text.toString() }.getOrDefault("")
        val result = benchAcc.build(0, benchSecs, drops, benchStalls, label)
        DiagLog.log(
            "性能",
            "跑分段完成：Exo 采样=${result.samples} 丢帧=${result.droppedFrames} 卡顿=${result.stallTicks}s 解码=${result.decoderLabel}"
        )
        val next = BenchSession.recordStage(this, result)
        if (next != null) {
            val s = BenchSession.load(this)
            if (s != null) {
                playBench(this, s.item(), next, s.startMs)
                finish()
                return
            }
        }
        val rec = BenchSession.complete(this)
        BenchSession.clear(this)
        if (rec != null) {
            BenchRecords.append(this, rec)
            val text = BenchRecords.scorecardText(rec)
            DiagLog.log("性能", "跑分成绩单\n$text")
            if (!isFinishing && !isDestroyed) {
                PlayerDialogs.showMessage(
                    this, "性能测试成绩单", text,
                    listOf("完成" to { finish() }),
                    cancelable = false
                )
            }
        } else {
            finish()
        }
    }

    private fun benchAbortDialog() {
        if (!benchActive || benchDone) return
        PlayerDialogs.showMessage(
            this, "结束性能测试？", "本轮成绩作废，当前视频继续正常播放。",
            listOf(
                "继续测试" to {},
                "结束测试" to {
                    benchActive = false
                    benchDone = true
                    benchHandler.removeCallbacks(benchLoop)
                    BenchSession.clear(this)
                    if (::benchBanner.isInitialized) benchBanner.visibility = View.GONE
                    Toast.makeText(this, "性能测试已结束", Toast.LENGTH_SHORT).show()
                    DiagLog.log("性能", "跑分被用户中止（Exo 段）")
                }
            )
        )
    }

    private fun benchPlayingNow(): Boolean = ::player.isInitialized && player.isPlaying && player.playbackState == androidx.media3.common.Player.STATE_READY
    private fun benchPosNow(): Long? = if (::player.isInitialized) player.currentPosition else null
    private fun benchDropsNow(): Long? = droppedFrames
    private lateinit var hudBox: LinearLayout
    private lateinit var hudText: TextView
    private lateinit var netText: TextView
    // v0.14.3: the HUD grew from one all-in-one TextView into a real
    // panel (Frozen layout): decoder line, a CPU title row (whole-
    // device load + main temp, live watts on the right), a per-core
    // strip, then the GPU / temp / net / power body lines. The panel
    // carries the background now; the pieces are bare text inside it.
    private lateinit var hudPanel: LinearLayout
    /** v0.14.5: media info row under the decoder line —
     * resolution · frame rate · video bitrate. */
    private lateinit var hudMediaText: TextView
    private lateinit var hudTitleText: TextView
    private lateinit var hudPowerText: TextView
    private lateinit var hudCoreRow: LinearLayout
    private lateinit var hudBodyText: TextView
    /** Cached per-core HUD columns: (name, MHz, %) TextViews per core,
     * built once per core count and updated in place each sample. */
    private var hudCoreCells: List<Triple<TextView, TextView, TextView>> = emptyList()
    private var perfHudOn = false

    // v0.16.6: modal hold (see ModalHudHost) — while any sheet or
    // dialog floats above this page, the performance HUD stands
    // down instead of shining through beside the panel; the fps
    // window is suppressed alongside. Nested sheets nest the count,
    // and updateHudVisibility honours the hold on every call (the
    // stats loop calls it every second here), so nothing can sneak
    // the panel back mid-dialog.
    private var modalHold = 0

    override fun onModalShown() {
        modalHold++
        if (::fpsWindow.isInitialized) {
            fpsWindow.suppressed = true
            fpsWindow.applyVisibility()
        }
        updateHudVisibility()
    }

    override fun onModalHidden() {
        if (modalHold > 0) modalHold--
        if (modalHold == 0 && ::fpsWindow.isInitialized) {
            fpsWindow.suppressed = false
        }
        updateHudVisibility()
    }

    /** Pair a dialog built on this page with the modal hold. Only
     * for dialogs without their own dismiss listener — the info
     * sheet chains onModalHidden into its own instead. */
    private fun trackModal(dlg: Dialog) {
        onModalShown()
        dlg.setOnDismissListener { onModalHidden() }
    }
    // v0.16.3: the standalone fps window.
    private lateinit var fpsWindow: FpsFloatWindow
    private var fpsHudOn = false
    private var fpsChip: TextView? = null
    private var statsJob: Job? = null
    private var latestSnap: PerfSampler.Snap? = null
    private var renderedFrames = 0L
    private var droppedFrames = 0L
    // v0.15.33: the smart-scheduler arbiter's Exo half. GpuBoost's
    // smart engage has always run on this page (onCreate), but the
    // closed loop — feedforward account, PPM-ceiling following,
    // calm step-down, pause floor, attributed step-up — lived only
    // in the MPV page until now. Same brain, Exo cost model; the
    // drop signal is this page's own AnalyticsListener counter
    // (droppedFrames above, activity-lifetime cumulative — the
    // arbiter works on window deltas). Unlike MPV there is NO
    // quality rung for the arbiter to shed here: the decode mode
    // is the user's own setting and stepping it down belongs to
    // the error watchdog, not the scheduler — so sustained drops
    // with no clock headroom simply ride out (no shed branch).
    @Volatile private var exoSmartOn = false
    private var exoSmartLastChangeMs = 0L
    private var exoSmartCalmWindows = 0
    private var exoSmartDropWindows = 0
    private var exoSmartDropLastCount = -1L
    private var exoSmartDropLastMs = 0L
    private var exoSmartPausedFloor = false
    /** Per-item feedforward gate: set once the current item has
     * been accounted; reset at every item load/transition and at
     * every player rebuild (a rebuild can change the decode mode
     * the cost model keys on). */
    private var exoSmartAccounted = false
    private var lastFpsRendered = 0L
    private var lastFpsTimeMs = 0L
    private var fpsValue: Double? = null
    private var infoTextView: TextView? = null
    /** v0.14.2: the info dialog's per-core grid lives between the
     * top and bottom text blocks (Frozen-style CPU section). */
    private var infoCoreBox: LinearLayout? = null
    private var infoTextViewBottom: TextView? = null
    private var infoOpen = false
    // Power accounting for this player-page session.
    private var sessionStartLevel = -1
    private var playTimeMs = 0L
    private var currentSumMa = 0L
    private var currentSamples = 0
    private var integratedMah = 0.0
    private var lastVoltageMv = 0
    // v0.14.2: per-ITEM power accounting for the HUD/info power row
    // （本视频已耗） — separate accumulators from the session ones
    // above, which keep feeding the info dialog's session section
    // and the manual 耗电记录. Reset on every item change.
    private var itemPowerMah = 0.0
    private var itemPowerSamples = 0
    private var itemPowerLastMs = 0L
    private var itemStartLevel = -1
    private var itemPowerUri: String? = null
    private var sessionRxBytes = 0L
    private var lastRxForAvg = -1L
    private var alerted20 = false
    private var alerted10 = false

    // ---------- v0.10: one-click per-video power recording ----------
    private var powerChip: TextView? = null
    private var powerRecording = false
    private var powerJob: Job? = null
    private var powerStartWallMs = 0L
    private var powerStartLevel = -1
    private var powerTitle = ""
    private var powerNote: String? = null
    private var powerMah = 0.0
    private var powerCurrentSum = 0L
    private var powerCurrentSamples = 0
    private var powerVoltageSum = 0L
    private var powerVoltageSamples = 0
    private var powerLastSampleElapsed = 0L

    // ---------- v0.10/F: net-rate smoothing (mean of last 3 samples) ----------
    private val netRateWindow = ArrayDeque<Long>()
    private var netRateSmooth: Long? = null

    // ---------- v0.10/B: per-frame metadata counter (the live FPS source) ----------
    private var metaFrames = 0L
    private var lastMetaFrames = 0L

    // Episode playlist (TVBox-style): empty/one-item means a standalone video.
    private var playlist: List<EpRef> = emptyList()
    private var epIndex: Int = 0
    private var isEpisode: Boolean = false

    // v0.11: the item's source id (key component for per-item state),
    // an explicit start position handed over by detail-page bookmarks
    // (consumed once by loadCurrent), and per-item preference restore.
    private var sourceId: String = ""
    private var pendingStartMs: Long = -1L
    private var prefAppliedIndex: Int = -1
    // Bug-hunt F2: snapshot only after this item's pref was applied
    // at READY, and never while long-press 2x is held.
    private var prefReadyIndex: Int = -1
    private var longPressSpeedActive = false
    private var audioGuard: PlayerAudioGuard? = null
    private var lastControlFocus: View? = null

    // Buffering watchdog state.
    private var bufferingSince: Long = 0L
    private var posAtBufferingStart: Long = 0L
    private var watchdogFired: Boolean = false

    // v0.14: the Exo-error → IJK-retry dialog is single-shot per load;
    // reset whenever playback reaches READY or a new load starts.
    private var ijkRetryDialogShown: Boolean = false

    // v0.14 (Kodi-style robustness): decoder-error auto-degrade. Each
    // media item may try each decoder mode at most once; the set is
    // re-seeded whenever an item (re)starts.
    private val triedDecoderModes = mutableSetOf<Int>()

    // v0.13.2: hard deadline over the whole OPEN phase (queue build →
    // prepare → first frame). The 20 s buffering watchdog cannot cover
    // this window: it needs a continuous STATE_BUFFERING, while a slow
    // or failing open sits in IDLE (items not set yet) or keeps leaving
    // BUFFERING on every auto-degrade rebuild — v0.13.1 spun for
    // minutes with no dialog at all. This deadline is the safety net:
    // whatever stalls the open, after 25 s the user gets a diagnosis
    // and three ways out. See armOpenDeadline().
    private var openDeadline: Runnable? = null
    private var openTimeoutShown = false
    // v0.14.9: whether THIS page currently holds one count of
    // PlaybackActivityTracker.opening (arm/disarm stay balanced).
    private var openingCounted = false
    private var openStage = "构建播放列表"

    // v0.13.2: per-item Hi10P reroute latch — see maybeRerouteHi10p.
    private var hi10pSoft = false

    // v0.14 frame-rate matching (Kodi's refresh-rate following).
    private var frameRateReqText: String = "未请求"
    private var frameRateKey: String? = null
    private var currentVideoFps: Float = 0f

    // v0.14 postplay card (next-item prompt in the final 30 s).
    private lateinit var postplayCard: LinearLayout
    private lateinit var postplayTitle: TextView
    private lateinit var postplaySub: TextView
    private var postplayDismissedFor: String? = null
    private var postplayShown = false

    // v0.14 (layout revision, user-supplied reference): hand-rolled
    // control layer — the Media3 built-in controller is OFF. Top bar
    // (back + title left, four shortcuts right), centre three keys,
    // and a function row above a hand-rolled seek row. All flat text
    // chips in the established style.
    private lateinit var titleView: TextView
    private lateinit var centerKeys: LinearLayout
    private lateinit var centerPlayBtn: TextView
    private lateinit var centerPrevBtn: TextView
    private lateinit var centerNextBtn: TextView
    private lateinit var bottomZone: LinearLayout
    private lateinit var fnRow: LinearLayout
    private lateinit var seekBar: SeekBar
    private lateinit var posText: TextView
    private lateinit var durText: TextView
    private lateinit var unlockBtn: TextView
    private var repeatChip: TextView? = null
    private var shuffleChip: TextView? = null
    private var controlsLocked = false
    private var scrubbingSeek = false
    private var repeatRestoreMode = 0
    // v0.14 layout revision (user, 2026-11-01): NO resident centre
    // keys — the transport keys live in the bottom zone. The centre
    // only ever shows a transient state flash. centerKeys now names
    // the bottom TRANSPORT row (the field predates the revision).
    private lateinit var centerFlash: TextView
    private lateinit var quickRow: LinearLayout
    private lateinit var statusCol: LinearLayout
    private var rewBtn: TextView? = null
    private var fwdBtn: TextView? = null
    private val flashHideRunnable = Runnable {
        if (::centerFlash.isInitialized) centerFlash.visibility = View.GONE
    }
    private val hideControlsRunnable: Runnable = object : Runnable { override fun run() {
        if (::player.isInitialized && player.isPlaying && !scrubbingSeek && !controlsLocked) {
            // Bug-hunt TV F3: never yank the bar from under a remote
            // user mid-navigation; re-check after another interval.
            val f = currentFocus
            if (Prefs.isTv && f != null && f.visibility == View.VISIBLE &&
                ((::topBar.isInitialized && isDescendantOf(f, topBar)) ||
                 (::bottomZone.isInitialized && isDescendantOf(f, bottomZone)))
            ) {
                lastControlFocus = f
                gestureHandler.postDelayed(this, 3500)
            } else {
                if (f != null) lastControlFocus = f
                setControlsVisible(false)
            }
        }
    } }

    private fun isDescendantOf(v: View, parent: View): Boolean {
        var cur: View? = v
        while (cur != null) {
            if (cur === parent) return true
            cur = cur.parent as? View
        }
        return false
    }
    private val progressTickRunnable = object : Runnable {
        override fun run() {
            updateSeekUi()
            gestureHandler.postDelayed(this, 500)
        }
    }

    // v0.14: the hand-rolled control layer's master switch (these two
    // helpers began as v0.13.2 compile-completion stubs; the layout
    // revision now wires them for real). setControlsVisible drives
    // EVERY control container — top bar, status column, bottom zone —
    // through setChipsVisible, and (re)arms the auto-hide timer while
    // the controls are up. The floating HUD is NOT part of this: it
    // never follows the controls any more.

    /** TV 遥控（0.1.7-tv，形态参考 TVBox/ApexDrama 只学形态）：
     * 控制条藏着时方向键/确认/菜单键先唤出并落焦播放键；
     * 显示时方向键走系统焦点遍历（芯片已 tvFocusable）。 */
    override fun dispatchKeyEvent(event: android.view.KeyEvent): Boolean {
        if (Prefs.isTv && event.action == android.view.KeyEvent.ACTION_DOWN) {
            when (event.keyCode) {
                // Bug-hunt TV F6: media keys work on Exo too.
                android.view.KeyEvent.KEYCODE_MEDIA_PLAY_PAUSE,
                android.view.KeyEvent.KEYCODE_MEDIA_PLAY,
                android.view.KeyEvent.KEYCODE_MEDIA_PAUSE -> {
                    if (::player.isInitialized) {
                        if (player.isPlaying) player.pause() else {
                            audioGuard?.request(); player.play()
                        }
                    }
                    setControlsVisible(true)
                    return true
                }
                android.view.KeyEvent.KEYCODE_MENU -> {
                    // Menu toggles the bar; while locked it is the
                    // remote-reachable unlock (F6).
                    if (controlsLocked) {
                        controlsLocked = false
                        if (::unlockBtn.isInitialized) unlockBtn.visibility = View.GONE
                        setControlsVisible(true)
                        toast("已解锁")
                        return true
                    }
                    if (chipsWantedVisible) {
                        currentFocus?.let { lastControlFocus = it }
                        setControlsVisible(false)
                    } else {
                        setControlsVisible(true)
                        (lastControlFocus?.takeIf { it.visibility == View.VISIBLE }
                            ?: if (::centerPlayBtn.isInitialized) centerPlayBtn else null)
                            ?.requestFocus()
                    }
                    return true
                }
                android.view.KeyEvent.KEYCODE_DPAD_LEFT, android.view.KeyEvent.KEYCODE_DPAD_RIGHT,
                android.view.KeyEvent.KEYCODE_DPAD_UP, android.view.KeyEvent.KEYCODE_DPAD_DOWN,
                android.view.KeyEvent.KEYCODE_DPAD_CENTER, android.view.KeyEvent.KEYCODE_ENTER -> {
                    if (controlsLocked) {
                        // Locked on TV: focus the unlock badge so
                        // centre/enter can reach it (F6).
                        if (::unlockBtn.isInitialized) {
                            unlockBtn.visibility = View.VISIBLE
                            unlockBtn.tvFocusable()
                            unlockBtn.requestFocus()
                        }
                        if (event.keyCode == android.view.KeyEvent.KEYCODE_DPAD_CENTER ||
                            event.keyCode == android.view.KeyEvent.KEYCODE_ENTER
                        ) {
                            if (currentFocus === unlockBtn && event.repeatCount > 0) {
                                controlsLocked = false
                                unlockBtn.visibility = View.GONE
                                setControlsVisible(true)
                                toast("已解锁")
                                return true
                            }
                        }
                        return true
                    }
                    if (!chipsWantedVisible) {
                        setControlsVisible(true)
                        // Restore where navigation left off (F3).
                        (lastControlFocus?.takeIf { it.visibility == View.VISIBLE }
                            ?: if (::centerPlayBtn.isInitialized) centerPlayBtn else null)
                            ?.requestFocus()
                        return true
                    }
                    setControlsVisible(true)
                    if (::seekBar.isInitialized && currentFocus == seekBar &&
                        (event.keyCode == android.view.KeyEvent.KEYCODE_DPAD_LEFT ||
                         event.keyCode == android.view.KeyEvent.KEYCODE_DPAD_RIGHT)) {
                        val delta = if (event.keyCode == android.view.KeyEvent.KEYCODE_DPAD_LEFT) -10_000L else 10_000L
                        if (::player.isInitialized) player.seekTo((player.currentPosition + delta).coerceAtLeast(0L))
                        return true
                    }
                }
            }
        }
        return super.dispatchKeyEvent(event)
    }

    private fun setControlsVisible(visible: Boolean) {
        setChipsVisible(visible)
        gestureHandler.removeCallbacks(hideControlsRunnable)
        if (visible && ::player.isInitialized && player.isPlaying) {
            gestureHandler.postDelayed(hideControlsRunnable, 3500)
        }
    }

    /** Transient centre state icon — the ONLY thing allowed in the
     * middle of the picture, and only as a flash (user revision:
     * no resident centre keys; the centre stays clear). */
    private fun flashCenter(icon: String) {
        if (!::centerFlash.isInitialized) return
        centerFlash.text = icon
        centerFlash.visibility = View.VISIBLE
        gestureHandler.removeCallbacks(flashHideRunnable)
        gestureHandler.postDelayed(flashHideRunnable, 600)
    }

    private fun updateSeekUi() {
        if (!::player.isInitialized) return
        // Cheap state mirrors run even while the user is scrubbing.
        if (::titleView.isInitialized && titleView.text.toString() != videoTitle) {
            titleView.text = videoTitle
        }
        if (::centerPlayBtn.isInitialized) {
            val icon = if (player.playWhenReady && player.playbackState != Player.STATE_ENDED) "\u23F8\uFE0E" else "\u25B6\uFE0E"
            if (centerPlayBtn.text.toString() != icon) centerPlayBtn.text = icon
            centerPrevBtn.alpha = if (player.hasPreviousMediaItem()) 1f else 0.35f
            centerNextBtn.alpha = if (player.hasNextMediaItem()) 1f else 0.35f
        }
        if (!::seekBar.isInitialized || scrubbingSeek) return
        val dur = player.duration
        val pos = player.currentPosition
        if (dur > 0) {
            seekBar.max = 1000
            seekBar.progress = (pos * 1000 / dur).toInt().coerceIn(0, 1000)
        }
        if (::posText.isInitialized) posText.text = fmtTime(pos)
        if (::durText.isInitialized && dur > 0) durText.text = fmtTime(dur)
    }

    // v0.14 (prev/next grey-out fix): the player's timeline is the ONLY
    // source of truth for queue-shaped UI. [timelineCache] keeps the
    // MediaItems built for the current queue so a rebuild whose old
    // timeline reads empty can restore the FULL queue instead of
    // collapsing to a single item. The dangerous window is real: the
    // initial load builds items asynchronously (per-item sidecar
    // subtitle probing on IO — seconds on an SMB folder queue), and a
    // decoder-chip / watchdog / auto-degrade rebuild landing inside
    // that window used to fall back to one lone MediaItem. The load
    // coroutine always re-applies the full queue to the CURRENT
    // player when it lands (all of this is main-thread confined), so
    // between this cache and that re-apply the queue cannot stay
    // collapsed.
    private var timelineCache: List<MediaItem> = emptyList()

    // v0.14.1: lazy sidecar-subtitle probing bookkeeping.
    // [subProbedUris] — item uris whose probe has completed at least
    // once this session (success or empty); they are not re-probed on
    // later transitions (the 字幕 menu's manual re-probe forces one).
    // [subProbeJob] — the in-flight probe Deferred; starting a new
    // probe cancels the previous item's (its watcher then stands down
    // silently). All access is main-thread confined.
    private val subProbedUris = mutableSetOf<String>()
    private var subProbeJob: Deferred<List<MediaItem.SubtitleConfiguration>>? = null
    private var subProbeUri: String? = null

    // ---------- v0.13: network playback hardening ----------
    private lateinit var wifiKeepAlive: WifiKeepAlive
    private var wifiLockWanted: Boolean = true

    // Freshest periodic progress snapshot, flushed for the *previous* item
    // when the player transitions (its own position already belongs to the
    // new item by then).
    private var lastSnapshot: ProgressEntity? = null

    private val gestureHandler = Handler(Looper.getMainLooper())
    private val hideHintRunnable = Runnable {
        if (::gestureHint.isInitialized) gestureHint.visibility = View.GONE
    }

    companion object {
        /** How far the HUD/net corner slides down while the controller
         * (chip bar + status line) is visible, so the three never share
         * the same band (v0.10 items A/F). */
        private const val HUD_YIELD_DP = 94 // v0.12: +26 for the tunneling status line
        /** Flat chip fill (v0.10/G): translucent dark grey, solid only. */
        private val CHIP_FILL = 0xB32B2F36.toInt()
        private val SPEEDS = listOf(0.25f, 0.5f, 0.75f, 1f, 1.25f, 1.5f, 1.75f, 2f, 3f)
        private val DECODER_LABELS = listOf("硬件+", "硬件", "软件+", "软件")

        // v0.15.23 layout (user call: the three kernels' control
        // bars had drifted into three different arrangements —
        // they now share ONE layout language). On this page: the
        // function row above the seek bar is a FIXED set of five
        // icon controls — 锁定 / 性能 / 耗电 / 解码 / 高刷 —
        // mirroring the MPV page's icon row; the four top-right
        // shortcuts （列表/速度/音轨/字幕） stay fixed on the top
        // bar (populateQuickRow); EVERYTHING else lives in the
        // 「更多」 icon grid (MORE_KEYS, in this order). The
        // v0.9–v0.14 chip customizer and its two-zone layout are
        // RETIRED — three pages, one layout, nothing to configure.
        // (The legacy Prefs chip-zone storage stays in Data.kt,
        // unread and harmless.)
        private val MAIN_ROW_KEYS = listOf("lock", "perf", "power", "decoder", "hr")
        private val MORE_KEYS = listOf(
            "kernel", "resize", "pip", "shot", "bg", "repeat", "shuffle",
            "sleep", "mode", "episodes", "bookmark", "mute", "rotate",
            "ab", "night", "eq", "fps", "info"
        )
        private val MORE_ICONS = mapOf(
            "kernel" to R.drawable.ic_jibo_kernel,
            "resize" to R.drawable.ic_jibo_ratio,
            "pip" to R.drawable.ic_jibo_pip,
            "shot" to R.drawable.ic_jibo_camera,
            "bg" to R.drawable.ic_jibo_bg,
            "repeat" to R.drawable.ic_jibo_repeat,
            "shuffle" to R.drawable.ic_jibo_shuffle,
            "sleep" to R.drawable.ic_jibo_clock,
            "mode" to R.drawable.ic_jibo_mode,
            "episodes" to R.drawable.ic_jibo_list,
            "bookmark" to R.drawable.ic_jibo_bookmark,
            "mute" to R.drawable.ic_jibo_mute,
            "rotate" to R.drawable.ic_jibo_rotate,
            "ab" to R.drawable.ic_jibo_ab,
            "night" to R.drawable.ic_jibo_moon,
            "eq" to R.drawable.ic_jibo_eq,
            "fps" to R.drawable.ic_jibo_frames,
            "info" to R.drawable.ic_jibo_info
        )
        private val PLAY_MODE_LABELS = listOf("顺序", "列表循环", "单集循环", "随机")
        private const val INIT_STATUS_TEXT = "解码器初始化中…（音频：系统优先 + FFmpeg 兜底）"
        /** v0.14.1: how long the initial load may wait for the CURRENT
         * item's sidecar-subtitle probe before starting without it.
         * The probe itself keeps running in the background past this
         * budget and attaches dynamically (see probeItemSubtitles) —
         * the first frame never waits for the full probe again. */
        private const val SUB_PROBE_SYNC_BUDGET_MS = 2_000L
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        PlaybackActivityTracker.alive++
        GpuBoost.engage(this) // v0.15.4: experimental GPU high-freq (default off)
        val firstUri = intent.getStringExtra("uri") ?: run { finish(); return }
        val firstTitle = intent.getStringExtra("title") ?: ""
        sourceId = intent.getStringExtra("sourceId") ?: ""
        pendingStartMs = intent.getLongExtra("startMs", -1L)
        val source = Sources.find(this, sourceId)
        currentSource = source
        decoderMode = Prefs.decoderMode(this)
        playMode = Prefs.playMode(this)
        gesturesOn = Prefs.gesturesEnabled(this)
        // v0.9 init: perf sampler, runtime-only states restored from Prefs.
        perf = PerfSampler(this)
        sessionStartLevel = perf.battery()?.levelPct ?: -1
        itemStartLevel = sessionStartLevel // v0.14.2: per-item power row baseline
        rotateState = if (Prefs.playerLandscape(this)) 0 else 1
        nightLevel = Prefs.nightMode(this)
        eqWanted = Prefs.eqEnabled(this) || Prefs.eqLevels(this).isNotEmpty()
        tunnelingOn = Prefs.tunnelingEnabled(this)

        // Playlist handed over by the library (same-show episodes); fall back
        // to the single tapped item.
        isEpisode = intent.getBooleanExtra("isEpisode", false)
        // Bug-hunt C2: queue from the in-process store (queueId);
        // legacy extras remain a fallback inside playQueueEntries.
        val handed = intent.playQueueEntries(sourceId)
        playlist = if (!handed.isNullOrEmpty()) {
            handed.map { e ->
                EpRef(
                    e.uri, e.title.ifBlank { fileNameOf(e.uri) },
                    e.sizeBytes, e.sourceId.ifBlank { sourceId }
                )
            }
        } else {
            listOf(EpRef(firstUri, firstTitle.ifBlank { fileNameOf(firstUri) }, 0L, sourceId))
        }
        epIndex = intent.getIntExtra("epIndex", 0).coerceIn(0, playlist.lastIndex)
        videoUri = playlist[epIndex].uri
        videoTitle = playlist[epIndex].title
        sourceId = playlist[epIndex].sourceId.ifBlank { sourceId }
        currentSource = Sources.find(this, sourceId) ?: currentSource
        // v0.13.2: seed the timeline cache with the plain queue NOW, so
        // a rebuild landing before loadCurrent's probed items arrive
        // (decoder chip tapped during the load window, an early error)
        // restores the FULL queue instead of collapsing to one item —
        // v0.13.1 could open the picker on a single blank row.
        timelineCache = playlist.map {
            MediaItem.Builder().setUri(Uri.parse(it.uri)).setMediaId(it.uri).build()
        }

        // TV 砍竖屏：恒固定横屏，不读偏好、不跟传感器。
        requestedOrientation = if (Prefs.isTv)
            ActivityInfo.SCREEN_ORIENTATION_LANDSCAPE
        else if (Prefs.playerLandscape(this))
            ActivityInfo.SCREEN_ORIENTATION_SENSOR_LANDSCAPE
        else
            ActivityInfo.SCREEN_ORIENTATION_SENSOR

        playerView = PlayerView(this)
        val root = FrameLayout(this)
        root.addView(playerView, FrameLayout.LayoutParams(
            FrameLayout.LayoutParams.MATCH_PARENT, FrameLayout.LayoutParams.MATCH_PARENT))
        // Night mode (v0.9): a warm translucent veil over the video area.
        // Non-clickable so the gesture layer on the PlayerView keeps every
        // touch; chips/HUD added later stay above it.
        nightOverlay = View(this)
        nightOverlay.isClickable = false
        nightOverlay.isFocusable = false
        root.addView(nightOverlay, FrameLayout.LayoutParams(
            FrameLayout.LayoutParams.MATCH_PARENT, FrameLayout.LayoutParams.MATCH_PARENT))
        applyNight()
        // v0.14 layout (user reference image, centre keys removed by
        // the 2026-11-01 revision): top bar = back + title on the
        // left, the four fixed shortcuts （列表/速度/音轨/字幕） on the
        // right; decoder/tunnel status lines in their own column
        // under the bar's right side. All flat text chips.
        val dm = resources.displayMetrics
        val statusBg = GradientDrawable()
        statusBg.shape = GradientDrawable.RECTANGLE
        statusBg.cornerRadius = dp(12).toFloat()
        statusBg.setColor(0x66000000)
        fun statusText(): TextView {
            val tv = TextView(this)
            tv.setTextColor(0xCCFFFFFF.toInt())
            tv.textSize = 10.5f
            tv.setPadding(dp(10), dp(4), dp(10), dp(4))
            // Long decoder names must never push past the screen edge
            // (v0.8): cap at 70% of the (landscape) screen width.
            tv.maxWidth = (maxOf(dm.widthPixels, dm.heightPixels) * 0.7).toInt()
            tv.isSingleLine = true
            tv.ellipsize = TextUtils.TruncateAt.END
            tv.background = statusBg
            return tv
        }
        decoderStatus = statusText()
        decoderStatus.text = INIT_STATUS_TEXT
        tunnelStatus = statusText()
        tunnelStatus.text = "隧道：…"
        statusCol = LinearLayout(this)
        statusCol.orientation = LinearLayout.VERTICAL
        statusCol.gravity = Gravity.END
        statusCol.addView(decoderStatus, LinearLayout.LayoutParams(
            LinearLayout.LayoutParams.WRAP_CONTENT, LinearLayout.LayoutParams.WRAP_CONTENT))
        statusCol.addView(tunnelStatus, LinearLayout.LayoutParams(
            LinearLayout.LayoutParams.WRAP_CONTENT, LinearLayout.LayoutParams.WRAP_CONTENT
        ).apply { topMargin = dp(4) })

        titleView = TextView(this)
        titleView.setTextColor(Color.WHITE)
        titleView.textSize = 15f
        titleView.isSingleLine = true
        titleView.ellipsize = TextUtils.TruncateAt.END
        titleView.text = videoTitle
        quickRow = LinearLayout(this)
        quickRow.orientation = LinearLayout.HORIZONTAL
        quickRow.gravity = Gravity.CENTER_VERTICAL
        val topRow = LinearLayout(this)
        topRow.orientation = LinearLayout.HORIZONTAL
        topRow.gravity = Gravity.CENTER_VERTICAL
        val backChip = chip("返回") { finish() }
        setLeftIcon(backChip, R.drawable.ic_jibo_back)
        topRow.addView(backChip)
        topRow.addView(titleView, LinearLayout.LayoutParams(
            0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f
        ).apply { marginStart = dp(12); marginEnd = dp(12) })
        topRow.addView(quickRow)
        val topBarCol = LinearLayout(this)
        topBarCol.orientation = LinearLayout.VERTICAL
        topBarCol.addView(topRow, LinearLayout.LayoutParams(
            LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT))
        topBarCol.addView(statusCol, LinearLayout.LayoutParams(
            LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT
        ).apply { topMargin = dp(6) })
        topBar = topBarCol
        root.addView(topBarCol, FrameLayout.LayoutParams(
            FrameLayout.LayoutParams.MATCH_PARENT, FrameLayout.LayoutParams.WRAP_CONTENT,
            Gravity.TOP
        ).apply { topMargin = dp(if (Prefs.isTv) 24 else 14); leftMargin = dp(if (Prefs.isTv) 40 else 14); rightMargin = dp(if (Prefs.isTv) 40 else 14) })

        // Centre flash: transient state icon only (play/pause
        // feedback) — never a resident control (user revision).
        centerFlash = TextView(this)
        centerFlash.setTextColor(Color.WHITE)
        centerFlash.textSize = 44f
        centerFlash.setPadding(dp(22), dp(14), dp(22), dp(14))
        val flashBg = GradientDrawable()
        flashBg.shape = GradientDrawable.RECTANGLE
        flashBg.cornerRadius = dp(20).toFloat()
        flashBg.setColor(0xB3000000.toInt())
        centerFlash.background = flashBg
        centerFlash.visibility = View.GONE
        centerFlash.isClickable = false
        centerFlash.isFocusable = false
        root.addView(centerFlash, FrameLayout.LayoutParams(
            FrameLayout.LayoutParams.WRAP_CONTENT, FrameLayout.LayoutParams.WRAP_CONTENT,
            Gravity.CENTER
        ))

        // Bottom control zone: function row (customizable chips) on
        // top, the transport row （上一条/快退/播放/快进/下一条）
        // centred under it, and the seek row at the very bottom.
        fun tKey(text: String, onClick: () -> Unit): TextView {
            val tv = chip(text, onClick)
            tv.textSize = 19f
            // v0.14.1: taller keys (a bigger thumb target), and the
            // row also sits further below the function row now (see
            // the centerKeys topMargin) so the two rows' hot zones
            // can no longer meet. The transport glyphs carry U+FE0E
            // (text presentation) so ⏪/⏩ stop rendering as orange
            // emoji blocks on HyperOS and match ⏮/⏭'s line style.
            tv.setPadding(dp(16), dp(12), dp(16), dp(12))
            return tv
        }
        bottomZone = LinearLayout(this)
        bottomZone.orientation = LinearLayout.VERTICAL
        bottomZone.addView(buildFnRow(), LinearLayout.LayoutParams(
            LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT))
        centerKeys = LinearLayout(this)
        centerKeys.orientation = LinearLayout.HORIZONTAL
        centerKeys.gravity = Gravity.CENTER
        centerPrevBtn = tKey("\u23EE\uFE0E") {
            if (::player.isInitialized && player.hasPreviousMediaItem()) player.seekToPreviousMediaItem()
        }
        rewBtn = tKey("\u23EA\uFE0E") {
            if (::player.isInitialized) {
                val step = Prefs.seekSeconds(this) * 1000L
                player.seekTo(maxOf(0, player.currentPosition - step))
                showHint("« 快退 ${step / 1000} 秒", sticky = false)
            }
        }
        centerPlayBtn = tKey("\u23F8\uFE0E") {
            if (::player.isInitialized) {
                val wasPlaying = player.isPlaying
                if (wasPlaying) player.pause() else player.play()
                flashCenter(if (wasPlaying) "\u23F8\uFE0E" else "\u25B6\uFE0E")
            }
        }
        fwdBtn = tKey("\u23E9\uFE0E") {
            if (::player.isInitialized) {
                val step = Prefs.seekSeconds(this) * 1000L
                player.seekTo(player.currentPosition + step)
                showHint("快进 ${step / 1000} 秒 »", sticky = false)
            }
        }
        centerNextBtn = tKey("\u23ED\uFE0E") {
            if (::player.isInitialized && player.hasNextMediaItem()) player.seekToNextMediaItem()
        }
        for (btn in listOf(centerPrevBtn, rewBtn!!, centerPlayBtn, fwdBtn!!, centerNextBtn)) {
            centerKeys.addView(btn, LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.WRAP_CONTENT, LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply { marginStart = dp(5); marginEnd = dp(5) })
        }
        bottomZone.addView(centerKeys, LinearLayout.LayoutParams(
            LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT
        ).apply { topMargin = dp(20) })
        posText = TextView(this)
        posText.setTextColor(0xFFEEEEEE.toInt())
        posText.textSize = 12f
        posText.text = "00:00"
        durText = TextView(this)
        durText.setTextColor(0xFFEEEEEE.toInt())
        durText.textSize = 12f
        durText.text = "00:00"
        seekBar = SeekBar(this)
        seekBar.tvFocusable(8f)
        seekBar.max = 1000
        try {
            val primary = android.content.res.ColorStateList.valueOf(
                CinemaThemes.byId(Prefs.themeId(this)).primaryArgb
            )
            seekBar.progressTintList = primary
            seekBar.thumbTintList = primary
        } catch (_: Exception) {
        }
        seekBar.setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
            override fun onProgressChanged(sb: SeekBar?, progress: Int, fromUser: Boolean) {
                if (fromUser && ::player.isInitialized) {
                    val dur = player.duration
                    if (dur > 0) posText.text = fmtTime(progress.toLong() * dur / 1000)
                }
            }
            override fun onStartTrackingTouch(sb: SeekBar?) {
                scrubbingSeek = true
                gestureHandler.removeCallbacks(hideControlsRunnable)
            }
            override fun onStopTrackingTouch(sb: SeekBar?) {
                if (::player.isInitialized) {
                    val dur = player.duration
                    if (dur > 0) player.seekTo(seekBar.progress.toLong() * dur / 1000)
                }
                scrubbingSeek = false
                if (chipsWantedVisible && ::player.isInitialized && player.isPlaying) {
                    gestureHandler.removeCallbacks(hideControlsRunnable)
                    gestureHandler.postDelayed(hideControlsRunnable, 3500)
                }
            }
        })
        val seekRow = LinearLayout(this)
        seekRow.orientation = LinearLayout.HORIZONTAL
        seekRow.gravity = Gravity.CENTER_VERTICAL
        seekRow.addView(posText)
        seekRow.addView(seekBar, LinearLayout.LayoutParams(
            0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f
        ).apply { marginStart = dp(8); marginEnd = dp(8) })
        seekRow.addView(durText)
        bottomZone.addView(seekRow, LinearLayout.LayoutParams(
            LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT
        ).apply { topMargin = dp(4) })
        root.addView(bottomZone, FrameLayout.LayoutParams(
            FrameLayout.LayoutParams.MATCH_PARENT, FrameLayout.LayoutParams.WRAP_CONTENT,
            Gravity.BOTTOM
        ).apply { leftMargin = dp(if (Prefs.isTv) 40 else 14); rightMargin = dp(if (Prefs.isTv) 40 else 14); bottomMargin = dp(if (Prefs.isTv) 24 else 10) })
        populateQuickRow()

        // Play-lock badge (v0.14.1): while the play lock is on, this
        // low-key badge is the ONLY thing on screen. Unlocking is
        // symmetric with locking — LONG-press; a short tap only
        // explains (a stray tap must never drop the lock either).
        unlockBtn = chip("已锁定 · 长按解锁") { toast("长按解锁") }
        unlockBtn.textSize = 12f
        unlockBtn.alpha = 0.85f
        unlockBtn.setOnLongClickListener {
            controlsLocked = false
            setControlsVisible(true)
            toast("已解锁")
            true
        }
        unlockBtn.visibility = View.GONE
        root.addView(unlockBtn, FrameLayout.LayoutParams(
            FrameLayout.LayoutParams.WRAP_CONTENT, FrameLayout.LayoutParams.WRAP_CONTENT,
            Gravity.END or Gravity.CENTER_VERTICAL
        ).apply { rightMargin = dp(14) })

        // v0.14.1 play lock: the back key is part of the lock — while
        // locked it only explains itself; the way out is the badge's
        // long-press. (System surfaces like the notification shade
        // belong to the OS; no app can intercept those.)
        onBackPressedDispatcher.addCallback(this, object : OnBackPressedCallback(true) {
            override fun handleOnBackPressed() {
                if (controlsLocked) {
                    toast("播放锁已开启，长按角标解锁")
                    return
                }
                isEnabled = false
                onBackPressedDispatcher.onBackPressed()
            }
        })

        // Center overlay for gesture feedback (brightness/volume/seek/speed).
        gestureHint = TextView(this)
        gestureHint.setTextColor(Color.WHITE)
        gestureHint.textSize = 17f
        gestureHint.setPadding(dp(18), dp(10), dp(18), dp(10))
        val hintBg = GradientDrawable()
        hintBg.shape = GradientDrawable.RECTANGLE
        hintBg.cornerRadius = dp(12).toFloat()
        hintBg.setColor(0xB3000000.toInt())
        gestureHint.background = hintBg
        gestureHint.visibility = View.GONE
        gestureHint.isClickable = false
        gestureHint.isFocusable = false
        root.addView(gestureHint, FrameLayout.LayoutParams(
            FrameLayout.LayoutParams.WRAP_CONTENT, FrameLayout.LayoutParams.WRAP_CONTENT,
            Gravity.CENTER
        ))

        // Center loading indicator (v0.8): big spinner + stage text, shown
        // from prepare until the first frame renders, and again whenever the
        // player drops back into buffering. Purely visual — it must never
        // intercept touches, so the gesture layer below it keeps working.
        loadingText = TextView(this)
        loadingText.setTextColor(0xEEFFFFFF.toInt())
        loadingText.textSize = 13f
        loadingText.gravity = Gravity.CENTER
        loadingText.setPadding(dp(24), 0, dp(24), 0)
        loadingText.text = "小极加载中…"
        // v0.15.24: the loading spinner is a spinning character
        // face (see themedLoadingSpinner in Themes.kt) — since
        // v0.16.3 the Q-version 小极; the stock spinner remains
        // the fallback.
        val spinner: View = themedLoadingSpinner(this)
            ?: ProgressBar(this).apply {
                indeterminateDrawable?.setTint(Color.WHITE)
            }
        loadingBox = LinearLayout(this)
        loadingBox.orientation = LinearLayout.VERTICAL
        loadingBox.gravity = Gravity.CENTER_HORIZONTAL
        loadingBox.isClickable = false
        loadingBox.isFocusable = false
        loadingBox.addView(spinner, LinearLayout.LayoutParams(dp(64), dp(64)))
        loadingBox.addView(loadingText, LinearLayout.LayoutParams(
            LinearLayout.LayoutParams.WRAP_CONTENT, LinearLayout.LayoutParams.WRAP_CONTENT
        ).apply { topMargin = dp(12) })
        loadingBox.visibility = View.GONE
        root.addView(loadingBox, FrameLayout.LayoutParams(
            FrameLayout.LayoutParams.WRAP_CONTENT, FrameLayout.LayoutParams.WRAP_CONTENT,
            Gravity.CENTER
        ))

        // Floating status window (v0.9, free-floating since v0.14):
        // performance HUD + standalone net-speed line. These are
        // STATUS, not controls — they do not follow the control
        // layer's fade. Since v0.14 the box is draggable (it consumes
        // drag touches itself; see installHudDrag).
        // v0.14.3: enlarged Frozen-style panel. hudText keeps only the
        // decoder line; the CPU block is a title row + per-core strip;
        // hudBodyText carries GPU / 温度 / 网速 / 耗电. netText stays
        // the standalone net-speed pill for HUD-off mode (it keeps its
        // own statusLine() background and sits below the panel).
        fun hudPlainText(sizeSp: Float, color: Int = 0xD9FFFFFF.toInt()): TextView {
            val t = TextView(this)
            t.setTextColor(color)
            t.textSize = sizeSp
            t.isClickable = false
            t.isFocusable = false
            return t
        }
        hudText = hudPlainText(13f)
        hudMediaText = hudPlainText(13.5f)
        hudTitleText = hudPlainText(17f, Color.WHITE)
        hudTitleText.setTypeface(hudTitleText.typeface, android.graphics.Typeface.BOLD)
        hudPowerText = hudPlainText(14f, 0xFFB9C2CC.toInt())
        hudBodyText = hudPlainText(13.5f)
        // v0.15.26: long body lines (five-zone temperature) wrap
        // INSIDE the panel instead of stretching it off the edge.
        hudBodyText.maxWidth = minOf((resources.displayMetrics.widthPixels * 0.86f).toInt(), dp(430))
        hudCoreRow = LinearLayout(this)
        hudCoreRow.orientation = LinearLayout.HORIZONTAL
        val hudTitleRow = LinearLayout(this)
        hudTitleRow.orientation = LinearLayout.HORIZONTAL
        hudTitleRow.gravity = Gravity.CENTER_VERTICAL
        hudTitleRow.addView(hudTitleText, LinearLayout.LayoutParams(
            0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f
        ))
        hudTitleRow.addView(hudPowerText)
        hudPanel = LinearLayout(this)
        hudPanel.orientation = LinearLayout.VERTICAL
        hudPanel.isClickable = false
        hudPanel.isFocusable = false
        val panelBg = GradientDrawable()
        panelBg.shape = GradientDrawable.RECTANGLE
        panelBg.cornerRadius = dp(14).toFloat()
        panelBg.setColor(0x7A000000)
        hudPanel.background = panelBg
        hudPanel.setPadding(dp(14), dp(10), dp(14), dp(10))
        // v0.16.3 (user layout call): the header is a row now — the
        // watching-video chibi (transparent asset, decoded in
        // Themes.kt) anchors the LEFT where the three info lines
        // used to start; the decoder / media / load lines move into
        // the column on her right. The per-core strip and the body
        // lines below are untouched.
        val hudChibiView = android.widget.ImageView(this)
        val chibiBmp = hudChibiBitmap(this)
        if (chibiBmp != null) {
            hudChibiView.setImageBitmap(chibiBmp)
            val headH = dp(80)
            val headW = (headH * chibiBmp.width / chibiBmp.height.toFloat()).toInt()
            hudChibiView.layoutParams = LinearLayout.LayoutParams(headW, headH).apply {
                marginEnd = dp(10)
            }
        } else {
            hudChibiView.visibility = View.GONE
        }
        hudChibiView.isClickable = false
        hudChibiView.isFocusable = false
        val hudHeadCol = LinearLayout(this)
        hudHeadCol.orientation = LinearLayout.VERTICAL
        hudHeadCol.addView(hudText)
        hudHeadCol.addView(hudMediaText, LinearLayout.LayoutParams(
            LinearLayout.LayoutParams.WRAP_CONTENT, LinearLayout.LayoutParams.WRAP_CONTENT
        ).apply { topMargin = dp(2) })
        hudHeadCol.addView(hudTitleRow, LinearLayout.LayoutParams(
            LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT
        ).apply { topMargin = dp(6) })
        val hudHeadRow = LinearLayout(this)
        hudHeadRow.orientation = LinearLayout.HORIZONTAL
        hudHeadRow.gravity = Gravity.TOP
        hudHeadRow.addView(hudChibiView)
        hudHeadRow.addView(hudHeadCol, LinearLayout.LayoutParams(
            0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f
        ))
        hudPanel.addView(hudHeadRow)
        hudPanel.addView(hudCoreRow, LinearLayout.LayoutParams(
            LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT
        ).apply { topMargin = dp(6) })
        hudPanel.addView(hudBodyText, LinearLayout.LayoutParams(
            LinearLayout.LayoutParams.WRAP_CONTENT, LinearLayout.LayoutParams.WRAP_CONTENT
        ).apply { topMargin = dp(6) })
        hudPanel.visibility = View.GONE
        netText = statusLine()
        hudBox = LinearLayout(this)
        hudBox.orientation = LinearLayout.VERTICAL
        hudBox.isClickable = false
        hudBox.isFocusable = false
        hudBox.addView(hudPanel)
        hudBox.addView(netText, LinearLayout.LayoutParams(
            LinearLayout.LayoutParams.WRAP_CONTENT, LinearLayout.LayoutParams.WRAP_CONTENT
        ).apply { topMargin = dp(4) })
        root.addView(hudBox, FrameLayout.LayoutParams(
            FrameLayout.LayoutParams.WRAP_CONTENT, FrameLayout.LayoutParams.WRAP_CONTENT,
            Gravity.TOP or Gravity.START
        ).apply { topMargin = dp(14); leftMargin = dp(14) })
        // v0.14: the status corner is a free-floating window now
        // (CPU Float style). It restores the user's dragged position
        // from Prefs; the default spot is the left edge below the top
        // bar — clear of the top-right shortcuts, the bottom control
        // zone and the bottom-centre subtitles. It NEVER follows the
        // control layer (the v0.10 yield coupling is deleted).
        val hudPos = Prefs.hudPos(this)
        hudBox.translationX = hudPos?.first ?: 0f
        hudBox.translationY = hudPos?.second ?: dp(110).toFloat()
        installHudDrag()
        updateHudVisibility()

        // v0.16.3: the standalone frame-rate window. Its Exo figure
        // is fpsValue — the live per-frame metadata counter (the
        // analytics offset counter as backup), i.e. frames actually
        // presented, never the track's nominal rate.
        fpsWindow = FpsFloatWindow(
            this, root,
            { fpsValue?.toFloat() },
            { ::player.isInitialized && player.isPlaying }
        )
        fpsHudOn = fpsWindow.on

        // v0.14 postplay card: bottom-right, above the controller's
        // seek zone and clear of the bottom-centre subtitle area; small
        // and translucent in the established flat language. It never
        // follows the controller fade — it appears only in an item's
        // final 30 s when a next item exists (see updatePostplayCard).
        postplayTitle = TextView(this).apply {
            setTextColor(Color.WHITE)
            textSize = 13.5f
            maxLines = 1
            ellipsize = TextUtils.TruncateAt.END
        }
        postplaySub = TextView(this).apply {
            setTextColor(0xFFB9C2CC.toInt())
            textSize = 12f
        }
        val postplayTexts = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            addView(postplayTitle)
            addView(postplaySub)
        }
        val postplayClose = TextView(this).apply {
            text = "✕"
            setTextColor(Color.WHITE)
            textSize = 15f
            setPadding(dp(12), dp(2), dp(2), dp(2))
            setOnClickListener {
                postplayDismissedFor = videoUri
                postplayCard.visibility = View.GONE
                postplayShown = false
            }
        }
        postplayCard = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            background = GradientDrawable().apply {
                shape = GradientDrawable.RECTANGLE
                cornerRadius = dp(12).toFloat()
                setColor(0xD92B333B.toInt())
            }
            setPadding(dp(14), dp(10), dp(10), dp(10))
            visibility = View.GONE
            addView(postplayTexts, LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f))
            addView(postplayClose)
            setOnClickListener { jumpToNextFromPostplay() }
        }
        root.addView(postplayCard, FrameLayout.LayoutParams(
            dp(330), FrameLayout.LayoutParams.WRAP_CONTENT,
            Gravity.BOTTOM or Gravity.END
        ).apply { rightMargin = dp(14); bottomMargin = dp(150) })

        setContentView(root)
        benchInit()
        WindowCompat.setDecorFitsSystemWindows(window, false)
        WindowInsetsControllerCompat(window, playerView).apply {
            hide(WindowInsetsCompat.Type.systemBars())
            systemBarsBehavior = WindowInsetsControllerCompat.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE
        }

        dsFactory = DataSource.Factory {
            RoutingDataSource(this, { playlist }, { sourceId })
        }
        // Set up the Wi-Fi keep-alive used while network items play.
        // (v0.13 also installed an SMB self-healing toast callback on
        // the factory here; v0.13.1 removed it with the rest of the
        // self-healing rollback.)
        wifiLockWanted = Prefs.wifiLockEnabled(this)
        wifiKeepAlive = WifiKeepAlive(this)
        player = createPlayer()
        playerView.player = player
        // v0.14: the Media3 built-in controller is OFF entirely — the
        // hand-rolled control layer built above (top bar / bottom
        // zone / seek bar) replaces it. Single-tap toggles it through
        // the gesture layer; auto-hide runs on hideControlsRunnable.
        playerView.useController = false
        setupGestures()
        audioGuard = PlayerAudioGuard(
            this,
            isPlaying = { ::player.isInitialized && player.isPlaying },
            pause = { if (::player.isInitialized) player.pause() },
            resume = { if (::player.isInitialized) player.play() },
            setVolume = { v -> if (::player.isInitialized && !muted) player.volume = v }
        )
        audioGuard?.request()
        loadCurrent(autoplay = true)
        // v0.14: the seek/transport mirror tick (the frozen stubs'
        // runnable, finally posted) + start with the controls shown.
        gestureHandler.post(progressTickRunnable)
        setControlsVisible(true)

        saveJob = lifecycleScope.launch {
            while (true) {
                delay(5_000)
                progressSnapshot()?.let { snap -> lastSnapshot = snap; writeProgress(snap) }
                snapshotItemPref() // v0.11: remember track/subtitle/speed choices
            }
        }
        watchdogJob = lifecycleScope.launch {
            while (true) {
                delay(2_000)
                checkBufferingWatchdog()
            }
        }
        startStatsLoop()
    }

    // ---------- media loading / episodes ----------

    /**
     * Every playlist entry as a MediaItem; mediaId = the item uri so
     * progress storage and transition tracking can key off it.
     *
     * v0.14.1 ROOT-CAUSE FIX (real-device hang, 2026-11-01 02:11):
     * the v0.10/H version of this builder ran [Subs.configsFor] for
     * EVERY queued item before setMediaItems. Per SMB item that is
     * one fresh share session plus 15 suffixes × 4 extensions = 60
     * fileExists round trips (WebDAV: 60 GETs; SAF: 60 resolver
     * queries), and playlist.map awaited them SERIALLY — an
     * N-episode queue on a stalled share burned the whole 25 s open
     * deadline inside this loop and never reached the player (the
     * timeout dialog's own stage text named this stage). The builder
     * now attaches only what is already LOCAL — cached subtitle
     * downloads, a filesDir listing with zero network — and probing
     * moved out of the open path entirely: the current item gets a
     * short budgeted probe in [loadCurrent], every other item is
     * probed lazily when it becomes current (see
     * [probeItemSubtitles]). Embedded tracks were never pre-read
     * here (no extractor/retriever anywhere in this activity); the
     * player's own track info surfaces them, unchanged.
     */
    private fun buildMediaItems(): List<MediaItem> {
        return playlist.map { ref ->
            val cached = try {
                Subs.cachedDownloaded(this, ref.uri)
            } catch (_: Exception) {
                emptyList()
            }
            val deduped = cached.distinctBy { it.uri }
            MediaItem.Builder()
                .setUri(Uri.parse(ref.uri))
                .setMediaId(ref.uri)
                .apply { if (deduped.isNotEmpty()) setSubtitleConfigurations(deduped) }
                .build()
        }
    }

    /**
     * v0.14.1: probe ONE queue item's external subtitles (cached
     * downloads + same-directory sidecars) on IO, entirely off the
     * open path. A watcher marks the item probed when the probe lands
     * and, if the item is still the player's current one, merges the
     * result into the live MediaItem (dynamic attach — the same
     * replaceMediaItem mechanism the ASSRT download path has used
     * since v0.10) and into [timelineCache] so decoder rebuilds keep
     * the configurations. One probe per uri per session unless
     * [force]; a new probe cancels the previous item's; failures and
     * stalls degrade silently (the 字幕 menu offers a manual
     * re-probe). Returns the running Deferred so [loadCurrent] can
     * await it inside its short sync budget.
     */
    private fun probeItemSubtitles(
        index: Int, force: Boolean = false
    ): Deferred<List<MediaItem.SubtitleConfiguration>>? {
        val ref = playlist.getOrNull(index) ?: return null
        if (!force && ref.uri in subProbedUris) return null
        // The initial setMediaItems also fires a transition for this
        // same item — re-entering here must adopt the in-flight probe,
        // not cancel and restart it from zero.
        val inFlight = subProbeJob
        if (!force && inFlight != null && inFlight.isActive && subProbeUri == ref.uri) {
            return inFlight
        }
        subProbeJob?.cancel()
        subProbeUri = ref.uri
        val source = Sources.find(this, ref.sourceId.ifBlank { sourceId }) ?: currentSource
        val deferred = lifecycleScope.async(Dispatchers.IO) {
            try {
                Subs.configsFor(this@PlayerActivity, source, ref.uri)
            } catch (_: Exception) {
                emptyList()
            }
        }
        subProbeJob = deferred
        lifecycleScope.launch {
            val configs = try {
                deferred.await()
            } catch (_: Exception) {
                return@launch // cancelled by a newer probe / teardown
            }
            subProbedUris += ref.uri
            attachProbedSubtitles(index, ref.uri, configs)
        }
        return deferred
    }

    /**
     * Merge probe results into the LIVE item at [index]. Stands down
     * silently whenever the world moved on (player released/rebuilt,
     * item no longer current, identity drifted, or the live item
     * already carries the same subtitle uri set — e.g. loadCurrent
     * inlined this very result inside its sync budget).
     */
    private fun attachProbedSubtitles(
        index: Int, uri: String, configs: List<MediaItem.SubtitleConfiguration>
    ) {
        if (configs.isEmpty()) return
        if (!::player.isInitialized) return
        try {
            if (player.mediaItemCount == 0) return
            if (player.currentMediaItemIndex != index) return
            val current = player.getMediaItemAt(index)
            if (current.mediaId != uri) return
            val existing = current.localConfiguration?.subtitleConfigurations ?: emptyList()
            if (existing.map { it.uri }.toSet() == configs.map { it.uri }.toSet()) return
            val merged = (existing.filter { old -> configs.none { it.uri == old.uri } } + configs)
                .distinctBy { it.uri }
            val newItem = current.buildUpon().setSubtitleConfigurations(merged).build()
            player.replaceMediaItem(index, newItem)
            if (index in timelineCache.indices && timelineCache[index].mediaId == uri) {
                timelineCache = timelineCache.toMutableList().also { it[index] = newItem }
            }
        } catch (_: Exception) {
            // Rebuilt/released under the probe: the rebuild re-reads
            // timelineCache, and the item re-probes on its next
            // transition. Silent by design — no dialog, no retry.
        }
    }

    /**
     * Initial load (v0.8): the WHOLE playlist goes into the player via
     * setMediaItems, starting at epIndex — so the controller's own
     * previous/next buttons work, auto-advance is native, and repeat/shuffle
     * modes have a real timeline to act on. (v0.7 loaded a single item and
     * faked episode switching by hand; the native buttons stayed grey.)
     * The start position is the tapped item's saved progress, or the
     * skip-intro offset for a fresh episode.
     */
    private fun loadCurrent(autoplay: Boolean) {
        val item = playlist[epIndex]
        videoUri = item.uri
        videoTitle = item.title
        videoDecoderName = null
        audioDecoderName = null
        if (::decoderStatus.isInitialized) decoderStatus.text = INIT_STATUS_TEXT
        bufferingSince = 0L
        watchdogFired = false
        firstFrameRendered = false
        firstFrameLogged = false
        resetExoSmartWindows()
        openStartMs = SystemClock.elapsedRealtime()
        DiagLog.log("播放", "打开《${item.title}》内核=Exo 解码档=${DECODER_LABELS[decoderMode]} 队列=${playlist.size}条 第${epIndex + 1}条")
        hi10pSoft = false // v0.13.2: each load re-judges its own format
        showLoading("小极加载中…")
        // v0.13.2: the deadline covers the queue build below too,
        // and the player is in IDLE (watchdog-blind) until it lands.
        // v0.14.1: the build itself no longer probes the whole queue
        // (that serial probing WAS this stage's old name — and the
        // hang); only the current item gets a budgeted probe below.
        openStage = "构建播放列表"
        armOpenDeadline()
        lifecycleScope.launch {
            try {
            val saved = AppDb.get(this@PlayerActivity).progressDao().get(videoUri)
            val savedPos = saved?.positionMs ?: 0L
            var start = savedPos
            var skippedIntro = false
            if (isEpisode && savedPos == 0L) {
                val skip = Prefs.skipIntroSeconds(this@PlayerActivity)
                if (skip > 0) {
                    start = skip * 1000L
                    skippedIntro = true
                }
            }
            // v0.11: an explicit start position (detail-page bookmark)
            // wins over saved progress / skip-intro, exactly once.
            if (pendingStartMs >= 0) {
                start = pendingStartMs
                pendingStartMs = -1L
                skippedIntro = false
            }
            val items = buildMediaItems().toMutableList()
            // v0.14.1: bounded sync window for the CURRENT item's
            // subtitle probe. A healthy share answers well inside it
            // and playback starts with subtitles attached; a stalled
            // share simply starts without them — the same probe keeps
            // running in the background and its watcher attaches the
            // result dynamically when it lands. The timeout cancels
            // only this local await, never the probe itself.
            val probe = probeItemSubtitles(epIndex)
            val probedConfigs = probe?.let {
                withTimeoutOrNull(SUB_PROBE_SYNC_BUDGET_MS) { it.await() }
            }
            if (!probedConfigs.isNullOrEmpty()) {
                items[epIndex] = items[epIndex].buildUpon()
                    .setSubtitleConfigurations(probedConfigs.distinctBy { it.uri })
                    .build()
            }
            timelineCache = items
            triedDecoderModes.clear()
            triedDecoderModes += decoderMode
            openStage = "读取文件并初始化解码器"
            player.setMediaItems(items, epIndex, start)
            player.prepare()
            player.playWhenReady = autoplay
            // v0.14.1: if the probe landed while the timeline was
            // being installed, its watcher stood down (empty timeline
            // at that instant) — attach its result now that the item
            // exists. No-op when the sync window already inlined it
            // (attach compares subtitle uri sets).
            if (probe != null && probedConfigs == null && probe.isCompleted) {
                val late = try { probe.await() } catch (_: Exception) { null }
                if (!late.isNullOrEmpty()) {
                    attachProbedSubtitles(epIndex, playlist[epIndex].uri, late)
                }
            }
            if (savedPos > 30_000) toast("从上次进度继续播放")
            else if (skippedIntro) toast("已跳过片头 ${Prefs.skipIntroSeconds(this@PlayerActivity)} 秒")
            } catch (e: Exception) {
                if (e is kotlinx.coroutines.CancellationException) throw e
                // Bug-hunt C11: a Room/URI/player failure in the load
                // chain lands on an error dialog, never a crash.
                DiagLog.log("播放", "Exo 加载失败：${e.javaClass.simpleName} ${e.message ?: ""}")
                hideLoading()
                disarmOpenDeadline()
                if (!isFinishing && !isDestroyed) {
                    PlayerDialogs.showMessage(
                        this@PlayerActivity, "打开失败",
                        "这个文件没能打开（${e.message ?: e.javaClass.simpleName}）。" +
                            "可以返回重试，或换 IJK / MPV 内核试试。",
                        listOf("返回" to { finish() })
                    )
                }
            }
        }
    }

    /**
     * The queue exactly as the PLAYER's timeline holds it (v0.14 truth
     * source): one row per timeline window, in timeline order, titles
     * resolved through the extras playlist by mediaId (= item uri).
     * The 选集 picker and 列表 panel both render from this — never
     * from the app-side snapshot — so what the panel claims and what
     * the controller's prev/next buttons can actually reach can no
     * longer disagree. Falls back to the snapshot only before the
     * player exists.
     */
    private fun timelineRows(): List<EpRef> {
        if (!::player.isInitialized) return playlist
        val n = player.mediaItemCount
        if (n == 0) return playlist
        val byUri = playlist.associateBy { it.uri }
        return (0 until n).map { i ->
            val id = try { player.getMediaItemAt(i).mediaId } catch (_: Exception) { null }
            val hit = byUri[id]
            // v0.13.2: the displayed title can never be blank — the
            // playlist title wins, then the decoded file name, then a
            // placeholder (v0.13.1 rendered a selected-but-empty row).
            val title = hit?.title?.ifBlank { null }
                ?: id?.let { fileNameOf(it) }?.ifBlank { null }
                ?: "（无标题）"
            EpRef(hit?.uri ?: id ?: "", title)
        }
    }

    /** The player's own current index — the check mark in both panels. */
    private fun timelineIndex(): Int =
        if (::player.isInitialized && player.mediaItemCount > 0)
            player.currentMediaItemIndex.coerceIn(0, player.mediaItemCount - 1)
        else epIndex

    /** Episode picking rides the native timeline: the jump triggers
     * onMediaItemTransition, which handles progress + skip-intro. The list
     * always displays in timeline order, even in shuffle mode. */
    private fun showEpisodePicker() {
        val rows = timelineRows()
        val current = timelineIndex()
        val titles = rows.map { it.title }.toTypedArray()
        PlayerDialogs.showChoice(
            this, "选集（共 ${rows.size} 集）", titles.toList(), checked = current
        ) { which ->
            if (which != current && ::player.isInitialized) {
                // Media3 1.2 has no seekToMediaItem; seekToDefaultPosition
                // (index) is the same jump-to-item-start.
                player.seekToDefaultPosition(which)
                player.playWhenReady = true
            }
        }
    }

    /**
     * v0.12.3 playlist panel: the whole current queue in original
     * order — number, title, and duration where known (the progress
     * table's recorded durations; the playing item's live duration
     * wins). The single-choice check mark IS the current item, in
     * the dialog's accent colour — the same presentation the 选集
     * picker has always used. Tapping a row rides the exact same
     * seekToDefaultPosition jump as the picker, so
     * onMediaItemTransition keeps owning progress write-back,
     * skip-intro and per-item pref restore. Opens even for a
     * one-item queue.
     */
    private fun showPlaylistPanel() {
        // v0.14: rows + check mark come from the player's timeline
        // (see timelineRows), not from the extras snapshot — the panel
        // can no longer promise items the controller cannot reach.
        val rows = timelineRows()
        if (rows.isEmpty()) return
        val current = timelineIndex()
        lifecycleScope.launch {
            val durations = try {
                AppDb.get(this@PlayerActivity).progressDao().all()
                    .associate { it.uri to it.durationMs }
            } catch (_: Exception) {
                emptyMap()
            }
            val liveDur = if (::player.isInitialized) player.duration else C.TIME_UNSET
            val labels = rows.mapIndexed { i, ref ->
                val dur = durations[ref.uri]?.takeIf { it > 0 }
                    ?: if (i == current && liveDur != C.TIME_UNSET && liveDur > 0) liveDur else null
                buildString {
                    append(i + 1).append(". ").append(ref.title)
                    if (dur != null) append(" · ").append(fmtTime(dur))
                }
            }.toTypedArray()
            PlayerDialogs.showChoice(
                this@PlayerActivity, "播放列表（共 ${rows.size} 个）",
                labels.toList(), checked = current
            ) { which ->
                if (which != current && ::player.isInitialized) {
                    player.seekToDefaultPosition(which)
                    player.playWhenReady = true
                }
            }
        }
    }

    /** Map the play-mode chip value onto ExoPlayer repeat/shuffle flags. */
    private fun applyPlayModeTo(p: Player) {
        when (playMode) {
            1 -> { p.repeatMode = Player.REPEAT_MODE_ALL; p.shuffleModeEnabled = false }
            2 -> { p.repeatMode = Player.REPEAT_MODE_ONE; p.shuffleModeEnabled = false }
            3 -> { p.repeatMode = Player.REPEAT_MODE_ALL; p.shuffleModeEnabled = true }
            else -> { p.repeatMode = Player.REPEAT_MODE_OFF; p.shuffleModeEnabled = false }
        }
    }

    /** Skip-intro for items reached by transition (auto-advance, picker,
     * next/previous buttons): only when the episode has no saved progress. */
    private fun maybeSkipIntro() {
        if (!isEpisode || !::player.isInitialized) return
        val skip = Prefs.skipIntroSeconds(this)
        if (skip <= 0) return
        val uri = videoUri
        lifecycleScope.launch {
            val saved = try {
                AppDb.get(this@PlayerActivity).progressDao().get(uri)
            } catch (e: Exception) {
                if (e is kotlinx.coroutines.CancellationException) throw e
                null
            }
            if ((saved?.positionMs ?: 0L) == 0L && ::player.isInitialized &&
                player.currentMediaItem?.mediaId == uri &&
                player.currentPosition < skip * 1000L
            ) {
                player.seekTo(skip * 1000L)
                toast("已跳过片头 $skip 秒")
            }
        }
    }

    // ---------- buffering watchdog ----------

    /**
     * Relationship with v0.13 SMB self-healing: healing runs FIRST,
     * inside SmbBufferedReader — a dropped connection is retried there
     * (3 reopens, ~6 s of backoff total) and, when it recovers, playback
     * simply resumes from BUFFERING to READY, which resets
     * [bufferingSince] below and the watchdog never fires. This
     * watchdog remains the fallback for stalls healing cannot fix
     * (server truly gone, retries exhausted, non-SMB sources): 20 s
     * with zero position progress still raises the dialog.
     */
    private fun checkBufferingWatchdog() {
        if (!::player.isInitialized || watchdogFired || bufferingSince == 0L) return
        if (player.playbackState != Player.STATE_BUFFERING) return
        val stalled = SystemClock.elapsedRealtime() - bufferingSince > 20_000 &&
            player.currentPosition == posAtBufferingStart
        if (!stalled) return
        // v0.13.2: a stall with NO error event — the proven case is a
        // hardware codec wedged on Hi10P, which never calls
        // onPlayerError — used to dead-end at the manual dialog.
        // Feed the auto-degrade ladder a synthetic decode timeout on
        // this watchdog's own clock instead: step down one mode and
        // retry (toast explains; no dialog). Only an exhausted ladder
        // falls through to the manual dialog below.
        if (!firstFrameRendered && tryAutoDegrade("打开超时")) {
            bufferingSince = 0L // the rebuilt player re-enters BUFFERING fresh
            return
        }
        watchdogFired = true
        DiagLog.log("播放", "看门狗超时《$videoTitle》20s 无进展 阶段=$openStage 解码档=${DECODER_LABELS[decoderMode]}")
        disarmOpenDeadline() // v0.13.2: this dialog owns the stall now
        hideLoading() // the dialog takes over from the spinner; don't overlap
        val title = videoTitle.ifBlank { "当前文件" }
        try { player.stop() } catch (_: Exception) {}
        if (isFinishing) return
        PlayerDialogs.showMessage(
            this, "播放卡住了",
            "《$title》加载超过 20 秒没有任何进展，已经停下来了。\n\n" +
                "可能原因：局域网或服务器太慢、文件读取卡住，或当前解码档不兼容。\n" +
                "建议：换「软件」(FFmpeg) 解码重试，或检查 NAS 与网络连接。",
            listOf(
                "关闭" to { finish() },
                "切软件解码重试" to {
                    // v0.14 (user field report): a rescue retry must NOT
                    // persist — v0.13.2 left Prefs.setDecoderMode here on
                    // purpose, and one Hi10P file then silently flipped
                    // EVERY later file (plain 8-bit H.264 included) to
                    // FFmpeg software decoding. Same rule as the
                    // auto-degrade ladder: mutate the in-memory mode for
                    // this player session only; the global preference (and
                    // the decoder chip / Mine setting that own it) keep
                    // the user's chosen mode.
                    decoderMode = 3
                    if (::decoderChip.isInitialized) decoderChip.text = DECODER_LABELS[3]
                    toast("已切「软件」解码重试（仅本次播放，默认档位不变）")
                    rebuildPlayer()
                    lifecycleScope.launch {
                        val saved = AppDb.get(this@PlayerActivity).progressDao().get(videoUri)
                        val pos = saved?.positionMs ?: 0L
                        if (pos > 0 && ::player.isInitialized) player.seekTo(pos)
                    }
                }
            ),
            cancelable = false
        )
    }

    // ---------- v0.13: wifi keep-alive + next-item preload ----------

    /**
     * Re-evaluate the Wi-Fi locks from live player state. Held only
     * while a network item is actually engaged (playWhenReady, not
     * ended) and the user pref is on; released on pause, at timeline
     * end, on local items and in onDestroy. Idempotent — the stats
     * loop calls this every second as the safety net for every path
     * (resume after pause re-acquires here without extra plumbing).
     */
    private fun updateWifiLock() {
        if (!::wifiKeepAlive.isInitialized) return
        val want = wifiLockWanted && isNetworkItem() && ::player.isInitialized &&
            player.playWhenReady && player.playbackState != Player.STATE_ENDED
        wifiKeepAlive.update(want)
    }

    // v0.13's maybePreloadNext() (next-item head warming trigger) was
    // removed in v0.13.1 with the rest of that batch's rollback.

    // ---------- player construction ----------

    /**
     * Decoder modes (v0.5/v0.7, via NextLib FFmpeg extension):
     * the chip cycles the VIDEO chain through 0 = 硬件+ / 1 = 硬件 /
     * 2 = 软件+ / 3 = 软件； the AUDIO chain is independent — always
     * MediaCodec first + FFmpeg fallback (see CinemaRenderersFactory).
     * NextLib v0.6.0 has no DecoderManager, so switching rebuilds the player
     * with a full state transfer (see rebuildPlayer).
     */
    private fun createPlayer(): ExoPlayer {
        // v0.12 tunneling: enabled for the two hardware modes only.
        // API verified against the bundled Media3 1.2.0 AAR (javap):
        // DefaultTrackSelector.Parameters carries tunnelingEnabled, and
        // DefaultTrackSelector.setParameters(TrackSelectionParameters)
        // merges onto the CURRENT parameters (bytecode-checked), so the
        // flag survives every later player.trackSelectionParameters write
        // (subtitle preference, rebuild state transfer, track dialogs).
        // Tunneling engages inside MediaCodecVideoRenderer only when the
        // audio renderer is also MediaCodec — if a track falls back to a
        // NextLib FFmpeg renderer, tunneling silently disengages (sound
        // first, by design); tunnelText() reports that state honestly.
        val selector = DefaultTrackSelector(this)
        selector.setParameters(
            selector.buildUponParameters().setTunnelingEnabled(tunnelingWanted()).build()
        )
        val builder = ExoPlayer.Builder(this)
            .setRenderersFactory(DecoderFactories.create(this, effectiveDecoderMode()))
            .setTrackSelector(selector)
            // v0.15.36: Media3's own renderer would ALSO call
            // setFrameRate on the video surface (MediaCodec
            // renderer only — the FFmpeg software renderer never
            // does), double-driving 高刷 with this page's own
            // logic and behaving differently per decode mode.
            // OFF hands the surface to maybeMatchFrameRate alone,
            // one driver on every decode mode.
            .setVideoChangeFrameRateStrategy(C.VIDEO_CHANGE_FRAME_RATE_STRATEGY_OFF)
            .setMediaSourceFactory(DefaultMediaSourceFactory(this).setDataSourceFactory(dsFactory))
        // v0.12: LAN-tuned buffering for network items (SMB/WebDAV/http):
        // start fast (1s / 2s rebuffer) but hold up to 2 minutes so a
        // jittery NAS link rides through; local files keep Media3
        // defaults. Pairs with the v0.7 SmbBufferedReader prefetch —
        // the reader smooths disk reads, LoadControl smooths playback.
        // v0.15.18 (LG Q910 OOM case): on a small-heap device the
        // v0.12 LAN buffer (120 s, time-prioritised, uncapped
        // bytes) starves the 96 MB heap until smbj's read buffer
        // cannot allocate 256 KB and playback dies at ~10 s. The
        // tier keys off the STANDARD memory class, so flagships
        // (512 MB class) keep the exact v0.12 behaviour; only
        // genuinely small devices get capped bytes + a shorter
        // window. largeHeap (manifest) raises the same devices'
        // ceiling — the two fixes stack.
        val memClassMb = try {
            (getSystemService(ACTIVITY_SERVICE) as ActivityManager).memoryClass
        } catch (_: Exception) { 512 }
        val lowMem = memClassMb < 192
        if (lowMem) {
            DiagLog.log("播放", "低内存档位：memoryClass=${memClassMb}MB，Exo 缓冲按小堆收紧")
        }
        if (isNetworkItem()) {
            builder.setLoadControl(
                if (lowMem) {
                    DefaultLoadControl.Builder()
                        .setBufferDurationsMs(
                            /* minBufferMs */ 8_000,
                            /* maxBufferMs */ 30_000,
                            /* bufferForPlaybackMs */ 1_000,
                            /* bufferForPlaybackAfterRebufferMs */ 2_000
                        )
                        .setTargetBufferBytes(24 * 1024 * 1024)
                        .setPrioritizeTimeOverSizeThresholds(false)
                        .build()
                } else {
                    DefaultLoadControl.Builder()
                        .setBufferDurationsMs(
                            /* minBufferMs */ 15_000,
                            /* maxBufferMs */ 120_000,
                            /* bufferForPlaybackMs */ 1_000,
                            /* bufferForPlaybackAfterRebufferMs */ 2_000
                        )
                        .setPrioritizeTimeOverSizeThresholds(true)
                        .build()
                }
            )
        } else if (lowMem) {
            builder.setLoadControl(
                DefaultLoadControl.Builder()
                    .setTargetBufferBytes(24 * 1024 * 1024)
                    .setPrioritizeTimeOverSizeThresholds(false)
                    .build()
            )
        }
        val p = builder.build()
        if (Prefs.subtitleZh(this)) {
            p.trackSelectionParameters = p.trackSelectionParameters.buildUpon()
                .setPreferredTextLanguage("zh")
                .build()
        }
        p.setPlaybackSpeed(SPEEDS[speedIdx])
        applyPlayModeTo(p)
        p.addListener(object : Player.Listener {
            override fun onRenderedFirstFrame() {
                firstFrameRendered = true
                disarmOpenDeadline() // v0.13.2: the open made it
                hideLoading()
                // v0.14.5: once per item (see firstFrameLogged) —
                // and an unresolvable decoder name reads 「待定」,
                // not a bare "?" that looks like corrupt data.
                if (!firstFrameLogged) {
                    firstFrameLogged = true
                    DiagLog.log("播放", "首帧《$videoTitle》耗时=${SystemClock.elapsedRealtime() - openStartMs}ms 视频解码器=${videoDecoderName ?: "待定"} 音频解码器=${audioDecoderName ?: "待定"}")
                }
                // v0.15.33: the format is final by the first frame —
                // run the smart arbiter's per-item feedforward here
                // (the MPV page's onPrepared account, Exo style).
                if (!exoSmartAccounted) {
                    exoSmartAccounted = true
                    exoSmartFeedforward("开播算账")
                }
            }

            override fun onPlayerError(error: PlaybackException) {
                hideLoading()
                DiagLog.log("播放", "错误《$videoTitle》code=${error.errorCode} ${error.errorCodeName} 解码档=${DECODER_LABELS[decoderMode]}")
                // v0.14 (Kodi-style robustness): decoder/render-class
                // errors first step DOWN the decode ladder automatically
                // (硬件+ → 硬件 → 软件+ → 软件), keeping position and
                // queue; only when the ladder is exhausted (or the
                // error is not decoder-class — network damage stays
                // with the SMB self-healing + watchdog paths) does the
                // manual hint + IJK dialog below surface.
                if (isDecoderClassError(error.errorCode) && tryAutoDegrade()) return
                // v0.13.2: this error now surfaces its own UI — the
                // open deadline stands down. (A degrade-swallowed error
                // above does NOT disarm: no UI appeared, the net stays.)
                disarmOpenDeadline()
                val hint = when (decoderMode) {
                    0 -> "点底部功能行的「解码」切到「软件」(FFmpeg) 再试"
                    1 -> "点底部功能行的「解码」切到「软件+」或「软件」(FFmpeg) 再试"
                    2 -> "点底部功能行的「解码」切到「软件」(FFmpeg) 再试"
                    else -> "已是 FFmpeg 软件解码仍失败，文件可能已损坏或格式过新"
                }
                toastLong("播放失败：当前「${DECODER_LABELS[decoderMode]}」解码无法播放此文件。$hint")
                // v0.14 (TVBox multi-kernel lesson): when the Exo kernel
                // cannot chew a file, offer the second kernel right at
                // the failure point — same playlist, same position.
                if (!ijkRetryDialogShown && !isFinishing) {
                    ijkRetryDialogShown = true
                    val title = videoTitle.ifBlank { "当前文件" }
                    PlayerDialogs.showMessage(
                        this@PlayerActivity, "Exo 内核播放失败",
                        "《$title》用 Exo 内核（当前「${DECODER_LABELS[decoderMode]}」解码）播不了。\n\n" +
                            "$hint；或者换 IJK 备用内核试试——它对疑难文件的解封装兼容通常更好，" +
                            "但没有四档解码、隧道、音效、性能统计等功能。",
                        listOf(
                            "知道了" to {},
                            "用 IJK 内核重试" to {
                                val pos = try { player.currentPosition } catch (_: Exception) { 0L }
                                val i = Intent(this@PlayerActivity, IjkPlayerActivity::class.java).apply {
                                    putExtra("uri", videoUri); putExtra("title", videoTitle)
                                    putExtra("sourceId", sourceId)
                                    putPlayQueue(playlist.map {
                                        PlayQueueEntry(it.uri, it.title, it.sizeBytes, it.sourceId)
                                    })
                                    putExtra("epIndex", epIndex)
                                    putExtra("isEpisode", isEpisode)
                                    putExtra("startMs", if (pos > 0) pos else -1L)
                                }
                                startActivity(i)
                                finish()
                            }
                        )
                    )
                }
            }

            override fun onPlaybackStateChanged(state: Int) {
                when (state) {
                    Player.STATE_BUFFERING -> {
                        if (bufferingSince == 0L) {
                            bufferingSince = SystemClock.elapsedRealtime()
                            posAtBufferingStart = p.currentPosition
                        }
                        showLoading("小极加载中…")
                    }
                    Player.STATE_READY -> {
                        bufferingSince = 0L
                        watchdogFired = false
                        ijkRetryDialogShown = false
                        if (firstFrameRendered) hideLoading()
                        // v0.14: the hand-rolled control layer was shown
                        // at open time (before playback started, so no
                        // auto-hide timer was armed). Now that playback
                        // is actually running, re-arm the fade-out.
                        if (chipsWantedVisible && !controlsLocked) {
                            gestureHandler.removeCallbacks(hideControlsRunnable)
                            if (p.playWhenReady) {
                                gestureHandler.postDelayed(hideControlsRunnable, 3500)
                            }
                        }
                        // The (re)built player's audio session exists by now:
                        // re-attach the equalizer if the user has EQ settings.
                        if (eqWanted && equalizer == null) initEqualizer(silent = true)
                        if (fxWanted() && fxSessionId != (try { p.audioSessionId } catch (_: Exception) { 0 })) initExtraFx()
                        // v0.11: restore this item's remembered audio /
                        // subtitle / speed once per item. Skipped after a
                        // decoder rebuild (prefAppliedIndex survives it), so
                        // a rebuild's transferred parameters never get
                        // clobbered by the stored pref.
                        if (prefAppliedIndex != epIndex) {
                            prefAppliedIndex = epIndex
                            applyItemPref()
                        }
                        prefReadyIndex = epIndex
                        if (p.playWhenReady) audioGuard?.request()
                    }
                    Player.STATE_ENDED -> {
                        // v0.10: the timeline ended — close out any active
                        // per-video power recording and save it.
                        if (powerRecording) {
                            finishPowerRecording()?.let { rec ->
                                val mahTxt = rec.mah?.let {
                                    String.format("约 %.0f mAh", it)
                                } ?: "耗电估算不可用"
                                toast("耗电已记录：${fmtTime(rec.durationMs)} / $mahTxt（「我的」页可看）")
                            }
                        }
                        // With a real playlist the player advances / repeats /
                        // stops per the play mode; the only extra case is the
                        // sleep timer's "play current only" on the LAST item
                        // (no transition follows the final item's end).
                        // v0.13: timeline over — the Wi-Fi locks go back.
                        if (::wifiKeepAlive.isInitialized) wifiKeepAlive.update(false)
                        if (sleepAfterCurrent) {
                            sleepAfterCurrent = false
                            updateSleepChip()
                            refreshChipStates()
                            toast("睡眠定时：已播完当前内容")
                        }
                    }
                }
            }

            // v0.13: pause/resume flips the Wi-Fi lock immediately
            // (the per-second stats loop re-checks as a safety net).
            override fun onPlayWhenReadyChanged(playWhenReady: Boolean, reason: Int) {
                updateWifiLock()
            }

            /**
             * Follows the native timeline (auto-advance, picker, prev/next
             * buttons, shuffle): flush the previous item's freshest
             * snapshot, re-target progress tracking at the new item, reset
             * the decoder status and buffering watchdog, and apply
             * skip-intro when the new episode has never been watched.
             */
            override fun onMediaItemTransition(mediaItem: MediaItem?, reason: Int) {
                // Sleep timer "play current only" (v0.9): the native advance
                // just happened — stop right here instead of playing on.
                // Sleep wins over repeat modes (REPEAT transitions included).
                if (sleepAfterCurrent &&
                    (reason == Player.MEDIA_ITEM_TRANSITION_REASON_AUTO ||
                        reason == Player.MEDIA_ITEM_TRANSITION_REASON_REPEAT)
                ) {
                    sleepAfterCurrent = false
                    p.pause()
                    updateSleepChip()
                    refreshChipStates()
                    toast("睡眠定时：已播完当前内容，暂停播放")
                }
                // If the new current item is local, the lock
                // evaluation releases the Wi-Fi locks.
                updateWifiLock()
                clearAbRepeat()
                // Bug-hunt F2/F3: capture the OUTGOING item before
                // videoUri flips — its pref snapshot and its freshest
                // position (not the up-to-5s-old periodic snapshot).
                if (prefReadyIndex == epIndex) snapshotItemPref()
                val outgoing = progressSnapshot()
                    ?: lastSnapshot?.takeIf { it.uri == videoUri }
                outgoing?.let { snap ->
                    lifecycleScope.launch(kotlinx.coroutines.NonCancellable) {
                        try { writeProgress(snap) } catch (_: Exception) {}
                    }
                }
                val idx = p.currentMediaItemIndex
                if (idx in playlist.indices) {
                    epIndex = idx
                    videoUri = playlist[idx].uri
                    videoTitle = playlist[idx].title
                } else if (mediaItem != null) {
                    val found = playlist.indexOfFirst { it.uri == mediaItem.mediaId }
                    if (found >= 0) {
                        epIndex = found
                        videoUri = playlist[found].uri
                        videoTitle = playlist[found].title
                    }
                }
                videoDecoderName = null
                audioDecoderName = null
                firstFrameLogged = false
                openStartMs = SystemClock.elapsedRealtime()
                DiagLog.log("播放", "切换条目 第${epIndex + 1}条《$videoTitle》reason=$reason")
                triedDecoderModes.clear()
                triedDecoderModes += decoderMode
                hi10pSoft = false // v0.13.2: the new item re-judges its format
                postplayDismissedFor = null // v0.14: re-arm the postplay card per item
                // v0.14.2: the per-item power row restarts with the
                // item (a REPEAT of the same item counts as a fresh
                // viewing too). Decoder rebuilds don't pass through
                // here with a new uri, so they keep accumulating.
                if (videoUri != itemPowerUri ||
                    reason == Player.MEDIA_ITEM_TRANSITION_REASON_REPEAT
                ) {
                    itemPowerUri = videoUri
                    resetItemPower()
                }
                prefAppliedIndex = -1 // v0.11: new item — its pref applies at READY
                prefReadyIndex = -1
                // Per-entry source follows the item (F11).
                playlist.getOrNull(epIndex)?.let { e ->
                    if (e.sourceId.isNotBlank()) {
                        sourceId = e.sourceId
                        currentSource = Sources.find(this@PlayerActivity, sourceId)
                            ?: currentSource
                    }
                }
                if (::decoderStatus.isInitialized) decoderStatus.text = INIT_STATUS_TEXT
                if (::tunnelStatus.isInitialized) tunnelStatus.text = "隧道：…"
                bufferingSince = 0L
                watchdogFired = false
                firstFrameRendered = false
                resetExoSmartWindows()
                showLoading("小极加载中…")
                maybeSkipIntro()
                if (bgPlayOn && bgServiceStarted) {
                    // Keep the keep-alive notification's title current.
                    BackgroundPlayService.start(this@PlayerActivity, videoTitle)
                }
                if (powerRecording && videoTitle.isNotBlank() && videoTitle != powerTitle) {
                    // The record is titled by its starting video; note the drift.
                    powerNote = "开始于《$powerTitle》，期间切至《$videoTitle》"
                }
                // v0.14.1: lazy sidecar probing — an item's external
                // subtitles are probed only once it BECOMES current,
                // in the background, and attached dynamically when
                // the probe lands. The open path never probes the
                // queue (that serial per-item probing scaled with
                // folder size and could eat the whole open deadline).
                probeItemSubtitles(epIndex)
            }
        })
        p.addAnalyticsListener(object : AnalyticsListener {
            override fun onVideoDecoderInitialized(
                eventTime: AnalyticsListener.EventTime, decoderName: String,
                initializationDurationMs: Long, initializationDurationMs2: Long
            ) {
                videoDecoderName = decoderName
                // v0.14.5: the framework's second long proved to be
                // an ABSOLUTE clock reading on device (a field log
                // showed 初始化=31642561ms — uptime, not a duration).
                // The honest figure is the event's own timestamp
                // minus this item's open start; anything outside a
                // sane window drops the field instead of printing
                // a number we cannot stand behind.
                val initDeltaMs = eventTime.realtimeMs - openStartMs
                val initPart = if (initDeltaMs in 0..60_000) " 初始化=${initDeltaMs}ms" else ""
                DiagLog.log("播放", "视频解码器=$decoderName$initPart《$videoTitle》")
                updateDecoderStatus()
            }

            override fun onAudioDecoderInitialized(
                eventTime: AnalyticsListener.EventTime, decoderName: String,
                initializationDurationMs: Long, initializationDurationMs2: Long
            ) {
                audioDecoderName = decoderName
                updateDecoderStatus()
            }

            override fun onVideoInputFormatChanged(
                eventTime: AnalyticsListener.EventTime, format: Format
            ) {
                // The color standard (HDR/DV badge) is known once the
                // video format lands; refresh the status zone.
                currentVideoFps = format.frameRate
                maybeMatchFrameRate(format.frameRate)
                maybeRerouteHi10p(format) // v0.13.2: Hi10P → software chain
                updateDecoderStatus()
            }

            override fun onAudioInputFormatChanged(
                eventTime: AnalyticsListener.EventTime, format: Format
            ) {
                updateDecoderStatus()
            }

            // v0.9 perf HUD fallback metrics (used when the GPU load node is
            // SELinux-blocked): genuinely rendered frames + dropped frames.
            override fun onDroppedVideoFrames(
                eventTime: AnalyticsListener.EventTime, droppedFramesCount: Int, elapsedMs: Long
            ) {
                droppedFrames += droppedFramesCount
            }

            override fun onVideoFrameProcessingOffset(
                eventTime: AnalyticsListener.EventTime, totalProcessingOffsetUs: Long, frameCount: Int
            ) {
                renderedFrames += frameCount
            }
        })
        // v0.10/B: per-frame metadata callbacks are the LIVE rendered-frame
        // source. Bytecode-verified in Media3 1.2.0: MediaCodecVideoRenderer
        // accumulates frame-processing offsets but only reports them from
        // onStopped(), so the analytics counter above stays 0 for the whole
        // playback on this pipeline — it remains only as a second source.
        p.setVideoFrameMetadataListener { _, _, _, _ -> metaFrames++ }
        return p
    }

    /** v0.12: tunneling is requested for the two hardware modes only.
     * v0.12.3: and only while the user's 隧道模式 switch is on. */
    /** The mode the renderers are actually built with: a detected
     * Hi10P item forces the software chain (mode 3) over the user's
     * hardware modes — see maybeRerouteHi10p. */
    private fun effectiveDecoderMode(): Int = if (hi10pSoft) 3 else decoderMode

    private fun tunnelingWanted(): Boolean =
        tunnelingOn && !hi10pSoft && (decoderMode == 0 || decoderMode == 1)

    private fun isFfmpegDecoder(name: String?): Boolean =
        name?.contains("ffmpeg", ignoreCase = true) == true

    /**
     * v0.12: honest tunneling state. Media3 exposes no runtime getter
     * for "tunneling actually engaged", so the state is derived from the
     * hard preconditions: requested (hardware mode) + video on a system
     * MediaCodec decoder + audio on a system MediaCodec decoder. Any
     * FFmpeg renderer in the chain structurally disables tunneling
     * inside MediaCodecVideoRenderer — reported as 关 with the reason,
     * never faked as 开.
     */
    private fun tunnelText(): String {
        if (!tunnelingOn) return "隧道：关（用户设置）"
        if (!tunnelingWanted()) return "隧道：关（软件档不启用）"
        val v = videoDecoderName
        val a = audioDecoderName
        if (isFfmpegDecoder(v)) return "隧道：关（视频走 FFmpeg）"
        if (isFfmpegDecoder(a)) return "隧道：关（音频走 FFmpeg 兜底）"
        if (v != null && a != null) return "隧道：开"
        return "隧道：待确认"
    }

    private fun updateDecoderStatus() {
        if (!::decoderStatus.isInitialized) return
        val v = videoDecoderName ?: "…"
        val a = audioDecoderName ?: "…"
        // v0.13.2: when a Hi10P item forced the software chain, the
        // status line says so instead of parroting the user's mode.
        val modeLabel = if (hi10pSoft) "软件（Hi10P 走软解）" else DECODER_LABELS[decoderMode]
        val base = "当前档位 $modeLabel · 视频 $v · 音频 $a"
        val hdr = if (::player.isInitialized) HdrInfo.shortLabel(player.videoFormat) else null
        decoderStatus.text = if (hdr != null) "$base · $hdr" else base
        if (::tunnelStatus.isInitialized) tunnelStatus.text = tunnelText()
    }

    /** Rebuild with full state transfer: the WHOLE playlist (v0.8 — a
     * decoder switch must not drop the episode list), current index,
     * position, play state, speed and track selection (incl. manual
     * audio/subtitle overrides). Play mode rides along via createPlayer. */
    private fun rebuildPlayer() {
        // v0.15.33: a rebuild can swap the decode mode (chip cycle,
        // watchdog auto-degrade, tunneling) — the smart arbiter's
        // cost model keys on it, so re-open the account gate; the
        // new player's first frame re-runs the feedforward with
        // whatever mode/format is then in force.
        exoSmartAccounted = false
        val old = if (::player.isInitialized) player else null
        val oldItems = old?.let { o -> (0 until o.mediaItemCount).map { o.getMediaItemAt(it) } }
            ?: emptyList()
        // v0.14: an empty old timeline (initial load still probing, or
        // a released player reading back empty) must NOT collapse the
        // queue to one item — fall back to the queue's built items.
        val items = oldItems.ifEmpty { timelineCache }
        // When the items came from the cache (old timeline was empty),
        // the old player's index/position describe nothing — the app
        // index and the current item's saved position take over; the
        // still-in-flight initial load re-applies both anyway.
        val index = if (oldItems.isNotEmpty()) (old?.currentMediaItemIndex ?: epIndex) else epIndex
        val pos = old?.currentPosition ?: 0L
        val play = old?.playWhenReady ?: true
        val params = old?.playbackParameters
        val trackParams = old?.trackSelectionParameters
        old?.release()
        videoDecoderName = null
        audioDecoderName = null
        if (::decoderStatus.isInitialized) decoderStatus.text = INIT_STATUS_TEXT
        if (::tunnelStatus.isInitialized) tunnelStatus.text = "隧道：…"
        bufferingSince = 0L
        watchdogFired = false
        player = createPlayer()
        if (trackParams != null) player.trackSelectionParameters = trackParams
        if (params != null) player.playbackParameters = params
        playerView.player = player
        if (muted) player.volume = 0f // a fresh player starts at full volume
        if (eqWanted) initEqualizer(silent = true) // new audio session id
        if (fxWanted()) initExtraFx()
        if (items.isNotEmpty()) {
            player.setMediaItems(items, index.coerceIn(0, items.lastIndex), pos)
        } else {
            player.setMediaItem(MediaItem.fromUri(Uri.parse(videoUri)), pos)
        }
        player.prepare()
        player.playWhenReady = play
        firstFrameRendered = false
        showLoading("小极加载中…")
        // v0.13.2: a rebuild re-enters the open phase but must NOT
        // restart the 25 s open deadline — the clock runs from the
        // original loadCurrent, so a silent auto-degrade chain cannot
        // out-wait the safety net rung by rung. Only the stage label
        // follows the rebuild.
        openStage = "读取文件并初始化解码器"
    }

    // ---------- progress persistence ----------

    private fun progressSnapshot(): ProgressEntity? {
        if (!::player.isInitialized) return null
        val dur = player.duration.takeIf { it > 0 } ?: 0L
        val pos = player.currentPosition
        if (dur <= 0 || pos <= 0) return null
        return ProgressEntity(videoUri, videoTitle, pos, dur, System.currentTimeMillis())
    }

    private suspend fun writeProgress(e: ProgressEntity) {
        AppDb.get(this).progressDao().upsert(e)
    }

    // ---------- v0.11: per-item playback preferences ----------

    /**
     * Restore the remembered audio track / subtitle / speed for the
     * current item (ItemState, keyed by sourceId|uri). Track selection
     * goes through the same TrackSelectionParameters override mechanism
     * the subtitle-download attach uses: exact format-id match first,
     * language match second. Every failure is silent — the item simply
     * plays with the global defaults. Decoder mode is NOT remembered
     * (stays global, by design).
     */
    private fun applyItemPref() {
        if (!::player.isInitialized) return
        val pref = ItemState.getPref(this, ItemState.key(sourceId, videoUri)) ?: return
        try {
            pref.speed?.let { sp ->
                player.setPlaybackSpeed(sp)
                val idx = SPEEDS.indexOf(sp)
                if (idx >= 0) {
                    speedIdx = idx
                    if (::speedChip.isInitialized) speedChip.text = speedLabel()
                }
            }
            val tracks = player.currentTracks
            val params = player.trackSelectionParameters.buildUpon()
            var touched = false
            fun applyTrack(type: Int, wantId: String?, wantLang: String?) {
                if (wantId == null && wantLang == null) return
                val groups = tracks.groups.filter { it.type == type }
                var hit: Pair<androidx.media3.common.Tracks.Group, Int>? = null
                for (g in groups) {
                    for (i in 0 until g.length) {
                        val f = g.getTrackFormat(i)
                        if (wantId != null && f.id == wantId) { hit = g to i; break }
                    }
                    if (hit != null) break
                }
                if (hit == null && wantLang != null) {
                    for (g in groups) {
                        for (i in 0 until g.length) {
                            val f = g.getTrackFormat(i)
                            if (f.language?.lowercase()?.startsWith(wantLang.lowercase()) == true) {
                                hit = g to i; break
                            }
                        }
                        if (hit != null) break
                    }
                }
                hit?.let { (g, i) ->
                    params.setOverrideForType(
                        androidx.media3.common.TrackSelectionOverride(g.mediaTrackGroup, i)
                    )
                    touched = true
                }
            }
            applyTrack(C.TRACK_TYPE_AUDIO, pref.audioId, pref.audioLang)
            if (pref.subOff) {
                params.setTrackTypeDisabled(C.TRACK_TYPE_TEXT, true)
                touched = true
            } else {
                applyTrack(C.TRACK_TYPE_TEXT, pref.subId, pref.subLang)
                if (pref.subId != null || pref.subLang != null) {
                    params.setTrackTypeDisabled(C.TRACK_TYPE_TEXT, false)
                }
            }
            if (touched) player.trackSelectionParameters = params.build()
        } catch (_: Exception) {
            // Stored pref doesn't fit this file (remux, different encode):
            // keep the global defaults, exactly as designed.
        }
    }

    /**
     * Remember the user's current manual choices for this item: selected
     * audio/subtitle formats, subtitle-off state, and playback speed.
     * Runs on the same cadence as progress saving (5s loop, onPause,
     * onDestroy); ItemState only writes when something actually changed.
     */
    private fun snapshotItemPref() {
        if (!::player.isInitialized) return
        // Bug-hunt F2: no snapshot before tracks/pref are ready for
        // THIS item, and never capture long-press temporary 2x.
        if (prefReadyIndex != epIndex || longPressSpeedActive) return
        if (player.playbackState == Player.STATE_IDLE ||
            player.playbackState == Player.STATE_BUFFERING &&
            player.currentTracks.groups.isEmpty()
        ) return
        try {
            var aId: String? = null
            var aLang: String? = null
            var sId: String? = null
            var sLang: String? = null
            for (g in player.currentTracks.groups) {
                if (!g.isSelected) continue
                for (i in 0 until g.length) {
                    if (!g.isTrackSelected(i)) continue
                    val f = g.getTrackFormat(i)
                    when (g.type) {
                        C.TRACK_TYPE_AUDIO -> { aId = f.id; aLang = f.language }
                        C.TRACK_TYPE_TEXT -> { sId = f.id; sLang = f.language }
                    }
                }
            }
            val subOff = player.trackSelectionParameters.disabledTrackTypes.contains(C.TRACK_TYPE_TEXT)
            val old = ItemState.getPref(this, ItemState.key(sourceId, videoUri))
            ItemState.setPref(
                this, ItemState.key(sourceId, videoUri),
                ItemPref(
                    aId ?: old?.audioId, aLang ?: old?.audioLang,
                    sId ?: old?.subId, sLang ?: old?.subLang,
                    subOff, SPEEDS.getOrNull(speedIdx) ?: player.playbackParameters.speed
                )
            )
        } catch (_: Exception) {
        }
    }

    // ---------- UI: chip bar ----------

    private fun dp(v: Int): Int = (v * resources.displayMetrics.density).toInt()

    // ---------- loading indicator ----------

    private fun showLoading(text: String) {
        if (!::loadingBox.isInitialized) return
        loadingText.text = text
        loadingBox.visibility = View.VISIBLE
        if (loadingJob?.isActive != true) {
            loadingJob = lifecycleScope.launch {
                while (true) {
                    delay(300)
                    if (!::loadingBox.isInitialized || loadingBox.visibility != View.VISIBLE) break
                    if (!::player.isInitialized) break
                    if (player.playbackState == Player.STATE_BUFFERING) {
                        val pct = player.bufferedPercentage
                        val base = if (pct in 1..99) "小极加载中 $pct%" else "小极加载中…"
                        // v1.13 (r24 C2): sustained buffering gets a
                        // plain-language verdict from numbers already
                        // on hand — net rate vs the file's bitrate —
                        // instead of leaving the user to compare the
                        // HUD figures themselves. Display only.
                        loadingText.text = base + (bufferingVerdict() ?: "")
                    }
                }
            }
        }
    }

    /**
     * v1.13 (r24 C2): one-line cause for SUSTAINED buffering
     * (>= 4 s, network items only), comparing the smoothed net
     * rate the HUD already shows against the file's bitrate
     * (nominal, else the size/duration estimate). Null — no
     * verdict — when either number is unknown: never guess.
     */
    private fun bufferingVerdict(): String? {
        if (!isNetworkItem() || bufferingSince == 0L) return null
        if (SystemClock.elapsedRealtime() - bufferingSince < 4_000) return null
        val net = netRateSmooth ?: return null
        val bitrate = videoBitrateBps(player.videoFormat)
        if (bitrate <= 0) return null
        return when {
            net <= 0L ->
                "\n当前几乎没有数据进来，多半是服务器或网络没在送数据"
            net * 8 < bitrate ->
                "\n网速约 ${formatMbps(net)}，低于本片码率 ${fmtBitrate(bitrate)}，卡顿多半是网络跟不上"
            else ->
                "\n网速约 ${formatMbps(net)}，不低于本片码率 ${fmtBitrate(bitrate)}，卡顿多半不是带宽不够（服务器或网络抖动）"
        }
    }

    private fun hideLoading() {
        if (!::loadingBox.isInitialized) return
        loadingBox.visibility = View.GONE
        loadingJob?.cancel()
        loadingJob = null
    }

    /** Fade the chip bar + status row in/out with the player controller. */
    private fun setChipsVisible(visible: Boolean) {
        if (!::topBar.isInitialized) return
        chipsWantedVisible = visible
        topBar.animate().cancel()
        if (visible) {
            topBar.visibility = View.VISIBLE
            topBar.animate().alpha(1f).setDuration(200).start()
        } else {
            topBar.animate().alpha(0f).setDuration(200)
                .withEndAction { if (!chipsWantedVisible) topBar.visibility = View.GONE }
                .start()
        }
        // v0.14: the rest of the hand-rolled control layer follows the
        // same switch (bottom zone hosts the function row, transport
        // row and seek row). The floating performance window is NOT
        // touched here — the v0.10 "HUD yields to the control bar"
        // coupling is gone; the window is user-positioned now.
        val v = if (visible) View.VISIBLE else View.GONE
        if (::bottomZone.isInitialized) bottomZone.visibility = v
        if (::centerKeys.isInitialized) centerKeys.visibility = v
        // While locked, hiding the controls leaves exactly one thing
        // on screen: the unlock button.
        if (::unlockBtn.isInitialized) {
            unlockBtn.visibility = if (controlsLocked) View.VISIBLE else View.GONE
        }
    }

    /**
     * Flat chip (v0.10/G visual language): a text pill on a translucent
     * dark-grey SOLID fill — no stroke, no shadow, no gradient. Text
     * pills + flat colour planes are this app's identity (deliberately
     * NOT MX's round-icon quick row).
     */
    private fun chip(text: String, onClick: () -> Unit): TextView {
        val tv = TextView(this)
        tv.text = text
        tv.setTextColor(Color.WHITE)
        tv.textSize = if (Prefs.isTv) 13.5f else 11.5f
        tv.setPadding(dp(10), dp(6), dp(10), dp(6))
        val bg = GradientDrawable()
        bg.shape = GradientDrawable.RECTANGLE
        bg.cornerRadius = dp(16).toFloat()
        bg.setColor(CHIP_FILL)
        tv.background = bg
        tv.setOnClickListener { onClick() }
        tv.tvFocusable()
        return tv
    }

    /** v0.15.21: an icon control — same pill/active-fill
     * contract as the text chips (setChipActive drives it, icon
     * tint included), icon on top, label underneath (v0.15.22).
     * Used by the main row's five defs （锁定/性能/耗电/解码/
     * 高刷 — 解码's label is the current mode) and, since
     * v0.15.23, by every cell of the 「更多」 icon grid. */
    private fun iconChip(iconRes: Int, desc: String, onClick: () -> Unit): TextView {
        val tv = TextView(this)
        tv.contentDescription = desc
        // v0.15.22: bare icons read as abstract glyphs in the
        // field (user catch) — the label rides under the icon.
        tv.text = desc
        tv.setTextColor(Color.WHITE)
        tv.textSize = if (Prefs.isTv) 13f else 11f
        tv.gravity = Gravity.CENTER
        tv.setPadding(dp(12), dp(6), dp(12), dp(6))
        val bg = GradientDrawable()
        bg.shape = GradientDrawable.RECTANGLE
        bg.cornerRadius = dp(16).toFloat()
        bg.setColor(CHIP_FILL)
        tv.background = bg
        try {
            val d = getDrawable(iconRes)?.mutate()
            if (d != null) {
                d.setBounds(0, 0, dp(20), dp(20))
                d.setTint(Color.WHITE)
                tv.setCompoundDrawables(null, d, null, null)
                tv.compoundDrawablePadding = dp(2)
            }
        } catch (_: Exception) {
        }
        tv.setOnClickListener { onClick() }
        tv.tvFocusable()
        return tv
    }

    private fun speedLabel(): String =
        "速度 " + if (SPEEDS[speedIdx] == 1f) "1.0x" else "${SPEEDS[speedIdx]}x"

    /** The one speed setter (v0.14.1): every speed UI funnels here,
     * so the per-item memory snapshot (which reads the player's
     * current speed back) keeps working unchanged. */
    private fun setSpeedIndex(idx: Int) {
        speedIdx = idx.coerceIn(SPEEDS.indices)
        if (::player.isInitialized) player.setPlaybackSpeed(SPEEDS[speedIdx])
        if (::speedChip.isInitialized) speedChip.text = speedLabel()
    }

    /**
     * v0.14.1: speed is picked from an anchored popup list, not by
     * cycling one step per tap (a user tapping through landed on
     * 0.75x and had to keep tapping). The current step is checked;
     * picking one applies it through [setSpeedIndex] and closes.
     */
    private fun showSpeedPopup(anchor: View) {
        val popup = PopupMenu(this, anchor)
        for (i in SPEEDS.indices) {
            val label = if (SPEEDS[i] == 1f) "1.0x" else "${SPEEDS[i]}x"
            popup.menu.add(0, i, i, label).isCheckable = true
        }
        popup.menu.setGroupCheckable(0, true, true)
        if (speedIdx in SPEEDS.indices) popup.menu.getItem(speedIdx).isChecked = true
        popup.setOnMenuItemClickListener { item ->
            setSpeedIndex(item.itemId)
            true
        }
        // v0.16.6: the popup menu is a modal window too — HUD holds.
        popup.setOnDismissListener { onModalHidden() }
        onModalShown()
        popup.show()
    }

    // ---------- v0.9: customizable chip bar (MX-style) ----------

    private data class ChipDef(val key: String, val label: String, val build: () -> TextView)

    /**
     * Chip registry. Since v0.15.23 the layout is FIXED (see
     * MAIN_ROW_KEYS / MORE_KEYS): defs exist so the main row, the
     * top-right quick row and the 「更多」 grid all build from one
     * registry — and the panel-only defs are never built as chips
     * at all (the panel drives them through onMoreChipAction).
     */
    private fun chipDefs(): List<ChipDef> = listOf(
        // v0.14 layout: the reference function row's own keys.
        ChipDef("lock", "锁定") {
            // v0.14.1: locking is LONG-PRESS only — the chip sits
            // directly above the transport row and a stray thumb tap
            // used to lock the screen mid-seek. A short tap only
            // explains; engaging the lock is deliberate.
            // v0.15.21: rendered as an icon in the main row.
            val v = iconChip(R.drawable.ic_jibo_lock, "锁定") { toast("长按锁定屏幕") }
            v.setOnLongClickListener { lockControls(); true }
            v
        },
        ChipDef("decoder", "解码") {
            // v0.15.23: the decoder control joins the icon row —
            // processor glyph on top, the CURRENT MODE as its
            // label (the mode is the information; the glyph says
            // 解码）. Tap cycles the four modes, as before.
            decoderChip = iconChip(R.drawable.ic_jibo_decoder, DECODER_LABELS[decoderMode]) {
                decoderMode = (decoderMode + 1) % DECODER_LABELS.size
                Prefs.setDecoderMode(this, decoderMode)
                decoderChip.text = DECODER_LABELS[decoderMode]
                rebuildPlayer()
                toast("已切换为「${DECODER_LABELS[decoderMode]}」解码（音频始终自动兜底）")
            }
            decoderChip
        },
        ChipDef("speed", "速度") {
            val v = chip(speedLabel()) { }
            v.setOnClickListener { showSpeedPopup(v) }
            speedChip = v
            v
        },
        ChipDef("resize", "比例") {
            // v0.16.6: point-pick, not cycle (see showResizeChooser).
            resizeChip = chip("比例 适应") { showResizeChooser() }
            resizeChip
        },
        // v0.15.24: manual kernel switch — panel-only (the
        // 「更多」 grid drives it via onMoreChipAction); the
        // built chip is never attached.
        ChipDef("kernel", "内核") {
            chip("内核") { showKernelPicker() }
        },
        ChipDef("mode", "模式") {
            playModeChip = chip("模式 ${PLAY_MODE_LABELS[playMode]}") {
                playMode = (playMode + 1) % PLAY_MODE_LABELS.size
                Prefs.setPlayMode(this, playMode)
                if (::player.isInitialized) applyPlayModeTo(player)
                syncModeChips()
                toast("播放模式：${PLAY_MODE_LABELS[playMode]}")
            }
            playModeChip
        },
        // v0.14: 循环/随机 as separate function-row keys (the user's
        // reference row has both). They share the one playMode value:
        // 循环 cycles 关→列表→单集， 随机 toggles mode 3 and remembers
        // the repeat mode it came from (repeatRestoreMode).
        ChipDef("repeat", "循环") {
            repeatChip = chip(repeatLabel()) { cycleRepeat() }
            repeatChip!!
        },
        ChipDef("shuffle", "随机") {
            shuffleChip = chip("随机") { toggleShuffle() }
            shuffleChip!!
        },
        ChipDef("episodes", "选集") {
            chip("选集") { showEpisodePicker() }
        },
        // v0.12.3: the queue panel for EVERY queue (folder queues
        // included — 选集 only ever made sense for shows). Unlike
        // 选集 it is never hidden for a one-item queue: the user can
        // always SEE the queue instead of wondering why next/prev
        // are grey.
        ChipDef("list", "列表") {
            chip("列表") { showPlaylistPanel() }
        },
        // v0.11 bookmarks (Kodi's bookmark list, minus chapters — see the
        // report): stamp the current position on this item; the detail
        // page lists them and jumps straight back here.
        ChipDef("bookmark", "书签") {
            chip("书签") {
                if (::player.isInitialized && player.currentPosition > 0) {
                    val pos = player.currentPosition
                    ItemState.addBookmark(this, ItemState.key(sourceId, videoUri), pos)
                    toast("已加书签 ${fmtTime(pos)}（在详情页可跳转）")
                } else {
                    toast("播放开始后再加书签")
                }
            }
        },
        ChipDef("audio", "音轨") {
            chip("音轨") {
                TrackSelectionDialogBuilder(this, "选择音轨", player, C.TRACK_TYPE_AUDIO)
                    .setShowDisableOption(false)
                    .build().also { trackModal(it) }
                    .show()
            }
        },
        ChipDef("subtitle", "字幕") {
            chip("字幕") { showSubtitleMenu() }
        },
        ChipDef("cast", "投屏") {
            chip("投屏") { openCast() }
        },
        ChipDef("mute", "静音") {
            muteChip = chip("静音") { toggleMute() }
            muteChip!!
        },
        ChipDef("rotate", "旋转") {
            rotateChip = chip(rotateLabel()) { cycleRotate() }
            rotateChip!!
        },
        ChipDef("sleep", "睡眠") {
            sleepChip = chip("睡眠") { showSleepDialog() }
            sleepChip!!
        },
        ChipDef("ab", "A-B") {
            abChip = chip("A-B") { cycleAbRepeat() }
            abChip!!
        },
        ChipDef("night", "夜间") {
            nightChip = chip(nightLabel()) { cycleNight() }
            nightChip!!
        },
        ChipDef("eq", "音效") {
            chip("音效") { showAudioFxPanel() }
        },
        ChipDef("perf", "性能") {
            perfChip = iconChip(R.drawable.ic_jibo_perf, "性能") { togglePerfHud() }
            perfChip!!
        },
        // v0.16.3: the standalone frame-rate window — panel-only
        // like 内核 (the 「更多」 grid drives it via onMoreChipAction).
        ChipDef("fps", "帧率") {
            fpsChip = chip("帧率") { toggleFpsWindow() }
            fpsChip!!
        },
        ChipDef("power", "耗电") {
            powerChip = iconChip(R.drawable.ic_jibo_power, "耗电") { togglePowerRecording() }
            powerChip!!
        },
        // v0.15.2: 高刷 — the in-player face of 刷新率跟随片源 (same
        // global pref as the settings switch and the MPV page chip).
        ChipDef("hr", "高刷") {
            hrChip = iconChip(R.drawable.ic_jibo_refresh, "高刷") { toggleHighRefresh() }
            hrChip!!
        },
        ChipDef("info", "信息") {
            chip("信息") { showInfoDialog() }
        },
        ChipDef("pip", "画中画") {
            chip("画中画") { enterPip() }
        },
        // v0.14: frame capture from the reference row — saves the
        // current frame into Pictures/极播.
        ChipDef("shot", "截图") {
            chip("截图") { captureFrame() }
        },
        ChipDef("bg", "后台") {
            bgChip = chip("后台") { toggleBackgroundPlay() }
            bgChip!!
        }
    // TV 砍竖屏：旋转芯片不出现（恒横屏，无可旋）。
    ).filter { !Prefs.isTv || it.key != "rotate" }

    /** The bottom function row (chipRow === fnRow): since
     * v0.15.23 a fixed icon row — populateChips renders the five
     * MAIN_ROW_KEYS icons + the right-pinned 「更多」 into it. */
    // ---------- v0.14 function-row helpers: 循环/随机/锁定/截图 ----------

    private fun repeatLabel(): String =
        "循环 " + when (playMode) { 1 -> "列表"; 2 -> "单集"; else -> "关" }

    /** Keeps the 循环/随机 chips and the legacy 模式 chip in sync
     * after any playMode change, whichever key made it. */
    private fun syncModeChips() {
        repeatChip?.text = repeatLabel()
        if (::playModeChip.isInitialized) playModeChip.text = "模式 ${PLAY_MODE_LABELS[playMode]}"
        setChipActive(repeatChip, playMode == 1 || playMode == 2)
        setChipActive(shuffleChip, playMode == 3)
    }

    private fun cycleRepeat() {
        playMode = when (playMode) { 0 -> 1; 1 -> 2; else -> 0 }
        Prefs.setPlayMode(this, playMode)
        if (::player.isInitialized) applyPlayModeTo(player)
        syncModeChips()
        toast("循环：${PLAY_MODE_LABELS[playMode]}")
    }

    private fun toggleShuffle() {
        if (playMode == 3) {
            playMode = repeatRestoreMode
        } else {
            repeatRestoreMode = playMode
            playMode = 3
        }
        Prefs.setPlayMode(this, playMode)
        if (::player.isInitialized) applyPlayModeTo(player)
        syncModeChips()
        toast(if (playMode == 3) "随机播放：开" else "随机播放：关")
    }

    private fun lockControls() {
        controlsLocked = true
        setControlsVisible(false)
        toast("播放锁已开启：长按角标解锁")
    }

    private fun findVideoSurface(v: View): View? {
        if (v is SurfaceView || v is TextureView) return v
        if (v is ViewGroup) {
            for (i in 0 until v.childCount) {
                findVideoSurface(v.getChildAt(i))?.let { return it }
            }
        }
        return null
    }

    /** 「截图」: grab the current frame into Pictures/极播.
     * PixelCopy for a SurfaceView, getBitmap for a TextureView —
     * whichever surface the PlayerView is actually rendering to. */
    private fun captureFrame() {
        if (!::player.isInitialized) {
            toast("还没开始播放，截不了图")
            return
        }
        when (val surface = findVideoSurface(playerView)) {
            is TextureView -> {
                val bmp = try { surface.bitmap } catch (_: Exception) { null }
                if (bmp != null) saveFrame(bmp) else toast("截图失败")
            }
            is SurfaceView -> {
                val w = surface.width
                val h = surface.height
                if (w <= 0 || h <= 0) {
                    toast("截图失败：画面还没出来")
                    return
                }
                val bmp = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888)
                try {
                    PixelCopy.request(
                        surface, bmp,
                        { result ->
                            if (result == PixelCopy.SUCCESS) saveFrame(bmp)
                            else toast("截图失败")
                        },
                        Handler(Looper.getMainLooper())
                    )
                } catch (_: Exception) {
                    toast("截图失败")
                }
            }
            else -> toast("截图失败：找不到视频画面")
        }
    }

    private fun saveFrame(bmp: Bitmap) {
        val name = "shot_${System.currentTimeMillis()}.png"
        try {
            if (Build.VERSION.SDK_INT >= 29) {
                val values = ContentValues().apply {
                    put(MediaStore.Images.Media.DISPLAY_NAME, name)
                    put(MediaStore.Images.Media.MIME_TYPE, "image/png")
                    put(MediaStore.Images.Media.RELATIVE_PATH, "Pictures/极播")
                }
                val uri = contentResolver.insert(
                    MediaStore.Images.Media.EXTERNAL_CONTENT_URI, values
                ) ?: throw java.io.IOException("insert failed")
                contentResolver.openOutputStream(uri)?.use { out ->
                    bmp.compress(Bitmap.CompressFormat.PNG, 100, out)
                } ?: throw java.io.IOException("open failed")
                toast("截图已保存到相册「极播」")
            } else {
                val dir = getExternalFilesDir(android.os.Environment.DIRECTORY_PICTURES)
                val f = java.io.File(dir, name)
                java.io.FileOutputStream(f).use { out ->
                    bmp.compress(Bitmap.CompressFormat.PNG, 100, out)
                }
                toast("截图已保存：${f.name}（应用图片目录）")
            }
        } catch (_: Exception) {
            toast("截图保存失败")
        }
    }

    private fun buildFnRow(): View {
        // v0.15.23: no scroll wrapper any more — the fixed row is
        // five icons + a right-pinned 「更多」, narrower than any
        // screen; the row itself takes the full width so the
        // spacer can push 「更多」 to the right edge (the MPV
        // page's pattern).
        fnRow = LinearLayout(this)
        fnRow.orientation = LinearLayout.HORIZONTAL
        fnRow.gravity = Gravity.CENTER_VERTICAL
        chipRow = fnRow
        populateChips()
        return fnRow
    }

    /** v0.15.24: icons for the four top-right pills. */
    private val QUICK_ICONS = mapOf(
        "list" to R.drawable.ic_jibo_list,
        "speed" to R.drawable.ic_jibo_speed,
        "audio" to R.drawable.ic_jibo_audio,
        "subtitle" to R.drawable.ic_jibo_sub,
        "cast" to R.drawable.ic_jibo_cast
    )

    /** A left icon for a top-bar pill — the horizontal
     * counterpart of the main row's icon tiles. */
    private fun setLeftIcon(tv: TextView, res: Int) {
        try {
            val d = getDrawable(res)?.mutate() ?: return
            d.setBounds(0, 0, dp(17), dp(17))
            d.setTint(Color.WHITE)
            tv.setCompoundDrawablesRelative(d, null, null, null)
            tv.compoundDrawablePadding = dp(5)
        } catch (_: Exception) {
        }
    }

    /** The four FIXED top-right shortcuts （列表/速度/音轨/字幕） —
     * built once from the same chip registry; they never join the
     * customizable zones. */
    private fun populateQuickRow() {
        if (!::quickRow.isInitialized) return
        val byKey = chipDefs().associateBy { it.key }
        var first = true
        for (key in listOf("list", "speed", "audio", "subtitle", "cast")) {
            val def = byKey[key] ?: continue
            val lp = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.WRAP_CONTENT, LinearLayout.LayoutParams.WRAP_CONTENT)
            if (!first) lp.marginStart = dp(6)
            val built = def.build()
            // v0.15.24: top-bar pills carry left icons too —
            // the same icon+text language as every other
            // control, on all three pages.
            QUICK_ICONS[key]?.let { res ->
                (built as? TextView)?.let { setLeftIcon(it, res) }
            }
            quickRow.addView(built, lp)
            first = false
        }
    }

    private fun populateChips() {
        if (!::chipRow.isInitialized) return
        chipRow.removeAllViews()
        muteChip = null; rotateChip = null; sleepChip = null; abChip = null
        nightChip = null; bgChip = null; perfChip = null; fpsChip = null; powerChip = null
        repeatChip = null; shuffleChip = null
        // v0.15.23: the fixed layout (see MAIN_ROW_KEYS) — the
        // five main-row defs build in order, a spacer, then the
        // right-pinned 「更多」. The panel-only defs are never
        // built as chips: the 「更多」 grid drives them through
        // onMoreChipAction + chipStateText, and every chip-field
        // write elsewhere is null/isInitialized-safe.
        val byKey = chipDefs().associateBy { it.key }
        var first = true
        fun add(view: View) {
            val lp = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.WRAP_CONTENT, LinearLayout.LayoutParams.WRAP_CONTENT)
            if (!first) lp.marginStart = dp(6)
            chipRow.addView(view, lp)
            first = false
        }
        for (key in MAIN_ROW_KEYS.filter { !Prefs.isTv || it != "lock" }) {
            val def = byKey[key] ?: continue
            add(def.build())
        }
        chipRow.addView(View(this), LinearLayout.LayoutParams(0, 1, 1f))
        add(iconChip(R.drawable.ic_jibo_more, "更多") { showMorePanel() })
        // Re-apply dynamic labels/states to freshly built chips.
        rotateChip?.text = rotateLabel()
        nightChip?.text = nightLabel()
        updatePowerChipLabel()
        updateSleepChip()
        abChip?.text = when {
            abB >= 0 -> "A-B 循环"
            abA >= 0 -> "A ${fmtTime(abA)}"
            else -> "A-B"
        }
        refreshChipStates()
    }

    /** Short current state value for a chip, shown in the 「更多」 grid. */
    private fun chipStateText(key: String): String? = when (key) {
        "decoder" -> DECODER_LABELS[decoderMode]
        "speed" -> speedLabel().removePrefix("速度 ")
        "resize" -> when (playerView.resizeMode) {
            AspectRatioFrameLayout.RESIZE_MODE_FILL -> "拉伸"
            AspectRatioFrameLayout.RESIZE_MODE_ZOOM -> "裁剪"
            else -> "适应"
        }
        "kernel" -> "Exo"
        "mode" -> PLAY_MODE_LABELS[playMode]
        "repeat" -> when (playMode) { 1 -> "列表"; 2 -> "单集"; else -> "关" }
        "shuffle" -> if (playMode == 3) "开" else "关"
        "lock" -> if (controlsLocked) "已锁" else "关"
        "episodes" -> "${playlist.size} 集"
        "list" -> if (::player.isInitialized) "${player.mediaItemCount} 条" else null
        "mute" -> if (muted) "开" else "关"
        "rotate" -> listOf("横屏", "自动", "竖屏")[rotateState]
        "sleep" -> when {
            sleepDeadlineMs > 0 ->
                "剩 ${((sleepDeadlineMs - SystemClock.elapsedRealtime()) / 60_000).coerceAtLeast(1)} 分钟"
            sleepAfterCurrent -> "播完当前"
            else -> "关"
        }
        "ab" -> when {
            abB >= 0 -> "循环中"
            abA >= 0 -> "已设 A 点"
            else -> "关"
        }
        "night" -> nightLabel().removePrefix("夜间 ")
        "eq" -> if (Prefs.fxMaster(this)) "开" else "关"
        "perf" -> if (perfHudOn) "开" else "关"
        "fps" -> if (fpsHudOn) "开" else "关"
        "power" -> if (powerRecording) "记录中" else "关"
        "bg" -> if (bgPlayOn) "开" else "关"
        "hr" -> if (Prefs.frameRateMatch(this)) "开" else "关"
        else -> null
    }

    private fun chipActiveState(key: String): Boolean = when (key) {
        "repeat" -> playMode == 1 || playMode == 2
        "shuffle" -> playMode == 3
        "lock" -> controlsLocked
        "mute" -> muted
        "sleep" -> sleepDeadlineMs > 0 || sleepAfterCurrent
        "ab" -> abA >= 0
        "night" -> nightLevel > 0
        "perf" -> perfHudOn
        "fps" -> fpsHudOn
        "power" -> powerRecording
        "bg" -> bgPlayOn
        "eq" -> Prefs.fxMaster(this)
        "hr" -> Prefs.frameRateMatch(this)
        else -> false
    }

    /**
     * v0.15.23: the 「更多」 panel as an ICON GRID — the same
     * tiles as the main row (icon on top, label below), three
     * columns, fixed MORE_KEYS order, mirroring the MPV/IJK
     * panels so all three kernels present identically. Each
     * cell's label carries the chip's current state value
     * (chipStateText) and active toggles wear the theme fill
     * via setChipActive. Actions that open UI of their own
     * close this panel first; in-place toggles re-render the
     * cells. (Was the v0.14 two-column text grid over the
     * customizable second zone.)
     */
    /** v0.16.6: 「比例」改点开点选（用户亲点）——弹出三档列表、
     * 当前档打勾，不再点一下轮换一档（轮换看不见全貌，也分不清
     * 原来在哪档）。档位与记忆口径不动：resizeMode 本页内有效、
     * 不落盘、进页默认适应。 */
    private fun showResizeChooser() {
        val modes = intArrayOf(
            AspectRatioFrameLayout.RESIZE_MODE_FIT,
            AspectRatioFrameLayout.RESIZE_MODE_FILL,
            AspectRatioFrameLayout.RESIZE_MODE_ZOOM
        )
        val checked = modes.indexOf(playerView.resizeMode).coerceAtLeast(0)
        PlayerDialogs.showChoice(
            this, "画面比例", listOf("适应", "拉伸", "裁剪"), checked
        ) { which ->
            playerView.resizeMode = modes[which]
            if (::resizeChip.isInitialized) {
                resizeChip.text = "比例 " + (chipStateText("resize") ?: "适应")
            }
        }
    }

    private fun showMorePanel() {
        val byKey = chipDefs().associateBy { it.key }
        val grid = GridLayout(this)
        grid.columnCount = 3
        grid.setPadding(dp(10), dp(6), dp(10), dp(6))
        val cells = mutableListOf<Pair<String, TextView>>()
        fun refreshCells() {
            for ((key, tv) in cells) {
                val label = byKey[key]?.label ?: key
                val state = chipStateText(key)
                tv.text = if (state != null) "$label · $state" else label
                setChipActive(tv, chipActiveState(key))
            }
        }
        var dialog: Dialog? = null
        // TV 藏手机专属：画中画/截图/后台/旋转。
        for (key in MORE_KEYS.filter { !Prefs.isTv || it !in setOf("pip", "shot", "bg", "rotate") }) {
            val cell = iconChip(
                MORE_ICONS[key] ?: R.drawable.ic_jibo_info,
                byKey[key]?.label ?: key
            ) { }
            cell.setOnClickListener {
                if (onMoreChipAction(key)) dialog?.dismiss() else refreshCells()
            }
            val lp = GridLayout.LayoutParams(
                GridLayout.spec(GridLayout.UNDEFINED, 1f),
                GridLayout.spec(GridLayout.UNDEFINED, 1f)
            )
            lp.width = 0
            lp.setMargins(dp(4), dp(4), dp(4), dp(4))
            grid.addView(cell, lp)
            cells += key to cell
        }
        refreshCells()
        val scroll = ScrollView(this)
        scroll.addView(grid)
        // v0.15.26: stock frame → the app's dark sheet, title inside.
        val dlg = Dialog(this)
        dialog = dlg
        val panel = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            background = GradientDrawable().apply {
                shape = GradientDrawable.RECTANGLE
                cornerRadius = dp(16).toFloat()
                setColor(0xF21B1E24.toInt())
                setStroke(dp(1), 0x2EFFFFFF)
            }
            setPadding(dp(12), dp(14), dp(12), dp(10))
            addView(TextView(this@PlayerActivity).apply {
                text = "更多"
                setTextColor(0xFFF2F4F8.toInt())
                textSize = 16f
                setTypeface(typeface, android.graphics.Typeface.BOLD)
                setPadding(dp(6), 0, 0, dp(8))
            })
            addView(scroll)
            addView(TextView(this@PlayerActivity).apply {
                text = "关闭"
                setTextColor(CinemaThemes.byId(Prefs.themeId(this@PlayerActivity)).primaryArgb)
                textSize = 14.5f
                gravity = Gravity.END
                setPadding(0, dp(10), dp(6), dp(4))
                setOnClickListener { dlg.dismiss() }
            })
        }
        dlg.setContentView(panel)
        dlg.window?.setBackgroundDrawable(ColorDrawable(Color.TRANSPARENT))
        dlg.window?.setLayout(
            minOf((resources.displayMetrics.widthPixels * 0.88f).toInt(), dp(560)),
            ViewGroup.LayoutParams.WRAP_CONTENT
        )
        trackModal(dlg)
        dlg.show()
        if (Prefs.isTv) grid.getChildAt(0)?.requestFocus()
    }

    /**
     * Runs a 「更多」-zone chip's action (the same behaviour as its
     * main-row chip). Returns true when the action opened UI of its
     * own, so the panel should close; false for in-place toggles.
     */
    private fun onMoreChipAction(key: String): Boolean = when (key) {
        "decoder" -> {
            decoderMode = (decoderMode + 1) % DECODER_LABELS.size
            Prefs.setDecoderMode(this, decoderMode)
            if (::decoderChip.isInitialized) decoderChip.text = DECODER_LABELS[decoderMode]
            rebuildPlayer()
            toast("已切换为「${DECODER_LABELS[decoderMode]}」解码（音频始终自动兜底）")
            false
        }
        "speed" -> {
            // v0.14.1: the same anchored list as the speed chip,
            // shown once this panel has closed, anchored on the chip.
            if (::speedChip.isInitialized) {
                val anchor = speedChip
                anchor.post { showSpeedPopup(anchor) }
            }
            true
        }
        "resize" -> {
            // v0.16.6: point-pick, not cycle (see showResizeChooser);
            // the panel closes, the chooser opens over it.
            showResizeChooser()
            true
        }
        "kernel" -> {
            showKernelPicker()
            true
        }
        "mode" -> {
            playMode = (playMode + 1) % PLAY_MODE_LABELS.size
            Prefs.setPlayMode(this, playMode)
            if (::player.isInitialized) applyPlayModeTo(player)
            syncModeChips()
            toast("播放模式：${PLAY_MODE_LABELS[playMode]}")
            false
        }
        "repeat" -> {
            cycleRepeat()
            false
        }
        "shuffle" -> {
            toggleShuffle()
            false
        }
        "lock" -> {
            // Same rule as the chip: the lock engages ONLY via the
            // function-row chip's long-press, never from a tap here.
            toast("长按锁定屏幕")
            true
        }
        "shot" -> {
            captureFrame()
            true
        }
        "episodes" -> {
            showEpisodePicker()
            true
        }
        "list" -> {
            showPlaylistPanel()
            true
        }
        "bookmark" -> {
            if (::player.isInitialized && player.currentPosition > 0) {
                val pos = player.currentPosition
                ItemState.addBookmark(this, ItemState.key(sourceId, videoUri), pos)
                toast("已加书签 ${fmtTime(pos)}（在详情页可跳转）")
            } else {
                toast("播放开始后再加书签")
            }
            false
        }
        "audio" -> {
            if (::player.isInitialized) {
                TrackSelectionDialogBuilder(this, "选择音轨", player, C.TRACK_TYPE_AUDIO)
                    .setShowDisableOption(false)
                    .build().also { trackModal(it) }
                    .show()
            }
            true
        }
        "subtitle" -> {
            showSubtitleMenu()
            true
        }
        "mute" -> {
            toggleMute()
            false
        }
        "rotate" -> {
            cycleRotate()
            false
        }
        "sleep" -> {
            showSleepDialog()
            true
        }
        "ab" -> {
            cycleAbRepeat()
            false
        }
        "night" -> {
            cycleNight()
            false
        }
        "eq" -> {
            showAudioFxPanel()
            true
        }
        "perf" -> {
            togglePerfHud()
            false
        }
        "fps" -> {
            toggleFpsWindow()
            false
        }
        "power" -> {
            togglePowerRecording()
            false
        }
        "info" -> {
            showInfoDialog()
            true
        }
        "pip" -> {
            enterPip()
            true
        }
        "bg" -> {
            toggleBackgroundPlay()
            false
        }
        else -> false
    }

    /** v0.15.24: manual kernel switch (user ask) — the same
     * contract as the MPV/IJK pickers: the item REOPENS in the
     * chosen kernel at the current position with the same
     * queue; not seamless, per-kernel state （解码档 here) stays
     * behind, the default-kernel preference is untouched, and
     * a running benchmark relay refuses it. */
    private fun showKernelPicker() {
        if (benchActive) {
            toast("性能测试进行中，先结束测试再切内核")
            return
        }
        val names = arrayOf("Exo 内核", "IJK 内核", "MPV 内核")
        val labels = names.mapIndexed { i, n ->
            if (i == 0) "$n（当前）" else n
        }.toTypedArray()
        PlayerDialogs.showChoice(
            this, "切换内核（带当前进度重开）", labels.toList(), checked = 0
        ) { which ->
            if (which != 0) switchKernel(which)
        }
    }

    private fun switchKernel(target: Int) {
        snapshotItemPref() // F1: choices ride ItemState into the next kernel
        progressSnapshot()?.let { snap ->
            lifecycleScope.launch(kotlinx.coroutines.NonCancellable) {
                try { writeProgress(snap) } catch (_: Exception) {}
            }
        }
        val pos = if (::player.isInitialized) {
            try { player.currentPosition } catch (_: Exception) { 0L }
        } else 0L
        val cls = if (target == 1) IjkPlayerActivity::class.java
            else MpvPlayerActivity::class.java
        val i = Intent(this, cls).apply {
            putExtra("uri", videoUri); putExtra("title", videoTitle)
            putExtra("sourceId", sourceId)
            putPlayQueue(playlist.map {
                PlayQueueEntry(it.uri, it.title, it.sizeBytes, it.sourceId)
            })
            putExtra("epIndex", epIndex)
            putExtra("isEpisode", isEpisode)
            putExtra("startMs", if (pos > 0) pos else -1L)
        }
        DiagLog.log(
            "播放",
            "手动切换内核：Exo → ${if (target == 1) "IJK" else "MPV"}（进度 ${pos}ms）"
        )
        startActivity(i)
        finish()
    }

    /** Flat active state (v0.10/G): solid theme-colour fill with the
     * theme's own onPrimary as text colour (dark text on the bright
     * themes, white on blue/red — exactly what each ColorScheme designs
     * for its primary surfaces). Inactive = the flat chip fill. The
     * player page itself stays black; only accents follow the theme. */
    private fun setChipActive(tv: TextView?, active: Boolean) {
        if (tv == null) return
        val theme = CinemaThemes.byId(Prefs.themeId(this))
        val bg = GradientDrawable()
        bg.shape = GradientDrawable.RECTANGLE
        bg.cornerRadius = dp(16).toFloat()
        if (active) {
            bg.setColor(theme.primaryArgb)
            tv.setTextColor(theme.onPrimaryArgb)
        } else {
            bg.setColor(CHIP_FILL)
            tv.setTextColor(Color.WHITE)
        }
        tv.background = bg
        // v0.15.21: icon controls carry a top compound drawable;
        // tint it with the same state colors so an active icon
        // stays readable on the theme-primary fill.
        try {
            tv.compoundDrawables.getOrNull(1)
                ?.setTint(if (active) theme.onPrimaryArgb else Color.WHITE)
        } catch (_: Exception) {
        }
    }

    private fun refreshChipStates() {
        setChipActive(muteChip, muted)
        setChipActive(sleepChip, sleepDeadlineMs > 0 || sleepAfterCurrent)
        setChipActive(abChip, abA >= 0)
        setChipActive(nightChip, nightLevel > 0)
        setChipActive(bgChip, bgPlayOn)
        setChipActive(perfChip, perfHudOn)
        setChipActive(fpsChip, fpsHudOn)
        setChipActive(powerChip, powerRecording)
        setChipActive(hrChip, Prefs.frameRateMatch(this))
        syncModeChips()
    }

    // ---------- v0.9: mute / rotate / sleep / A-B / night ----------

    private fun toggleMute() {
        if (!::player.isInitialized) return
        if (player.volume > 0f) {
            lastVolume = player.volume
            player.volume = 0f
            muted = true
            toast("已静音")
        } else {
            player.volume = lastVolume
            muted = false
            toast("已恢复音量")
        }
        refreshChipStates()
    }

    private fun rotateLabel(): String = "旋转 " + listOf("横屏", "自动", "竖屏")[rotateState]

    /** Runtime-only orientation override; the Mine-page default is untouched. */
    private fun cycleRotate() {
        if (Prefs.isTv) return // TV 恒横屏
        rotateState = (rotateState + 1) % 3
        requestedOrientation = when (rotateState) {
            0 -> ActivityInfo.SCREEN_ORIENTATION_SENSOR_LANDSCAPE
            1 -> ActivityInfo.SCREEN_ORIENTATION_SENSOR
            else -> ActivityInfo.SCREEN_ORIENTATION_PORTRAIT
        }
        rotateChip?.text = rotateLabel()
        toast("屏幕旋转：${listOf("锁定横屏", "自动", "锁定竖屏")[rotateState]}")
    }

    private fun showSleepDialog() {
        val options = arrayOf("关", "15 分钟", "30 分钟", "45 分钟", "60 分钟", "播完当前")
        PlayerDialogs.showChoice(this, "睡眠定时", options.toList(), checked = -1) { which ->
            val minutes = listOf(0, 15, 30, 45, 60)[minOf(which, 4)]
            when {
                which == 5 -> {
                    sleepDeadlineMs = 0
                    sleepAfterCurrent = true
                    toast("睡眠定时：播完当前内容后暂停")
                }
                minutes > 0 -> {
                    sleepAfterCurrent = false
                    sleepDeadlineMs = SystemClock.elapsedRealtime() + minutes * 60_000L
                    toast("睡眠定时：$minutes 分钟后暂停")
                }
                else -> {
                    sleepDeadlineMs = 0
                    sleepAfterCurrent = false
                }
            }
            updateSleepChip()
            refreshChipStates()
        }
    }

    private fun updateSleepChip() {
        sleepChip?.text = when {
            sleepAfterCurrent -> "睡眠 播完"
            sleepDeadlineMs > 0 -> {
                val remainMin = ((sleepDeadlineMs - SystemClock.elapsedRealtime()) / 60_000L).toInt() + 1
                "睡眠 ${remainMin}分"
            }
            else -> "睡眠"
        }
    }

    private fun cycleAbRepeat() {
        if (!::player.isInitialized) return
        val pos = player.currentPosition
        when {
            abA < 0L -> {
                abA = pos
                abChip?.text = "A ${fmtTime(abA)}"
                toast("已设 A 点 ${fmtTime(abA)}，再点一次设 B 点开始循环")
            }
            abB < 0L -> {
                if (pos <= abA + 500) {
                    toast("B 点要比 A 点晚一点")
                    return
                }
                abB = pos
                abChip?.text = "A-B 循环"
                startAbLoop()
                toast("A-B 循环：${fmtTime(abA)} → ${fmtTime(abB)}")
            }
            else -> {
                clearAbRepeat()
                toast("已清除 A-B 循环")
            }
        }
        refreshChipStates()
    }

    private fun startAbLoop() {
        abJob?.cancel()
        abJob = lifecycleScope.launch {
            while (true) {
                delay(250)
                if (!::player.isInitialized) break
                if (abA >= 0 && abB > abA && player.currentPosition >= abB) {
                    player.seekTo(abA)
                }
            }
        }
    }

    /** A-B never survives an item change (also called on every transition). */
    private fun clearAbRepeat() {
        if (abA < 0 && abB < 0) return
        abA = -1
        abB = -1
        abJob?.cancel()
        abJob = null
        abChip?.text = "A-B"
        refreshChipStates()
    }

    private fun nightLabel(): String = "夜间 " + listOf("关", "弱", "强")[nightLevel]

    private fun applyNight() {
        if (!::nightOverlay.isInitialized) return
        nightOverlay.setBackgroundColor(
            when (nightLevel) {
                1 -> 0x33FF9A3C
                2 -> 0x55FF9A3C
                else -> 0x00000000
            }
        )
        nightOverlay.visibility = if (nightLevel > 0) View.VISIBLE else View.GONE
    }

    private fun cycleNight() {
        nightLevel = (nightLevel + 1) % 3
        Prefs.setNightMode(this, nightLevel)
        applyNight()
        nightChip?.text = nightLabel()
        refreshChipStates()
    }

    // ---------- v0.9: system equalizer ----------

    /**
     * Attach an Equalizer to the player's current audio session. Rebuilt
     * players get a fresh session id, so this is re-run after rebuilds
     * (STATE_READY hook) whenever the user has EQ settings. Any failure —
     * no session yet, no bands, OEM quirks — degrades to a toast, never a
     * crash.
     */
    private fun initEqualizer(silent: Boolean): Boolean {
        if (!::player.isInitialized) return false
        releaseEqualizer()
        val sessionId = try { player.audioSessionId } catch (_: Exception) { 0 }
        if (sessionId <= 0) {
            if (!silent) toast("均衡器暂不可用（音频会话未就绪，开始播放后再试）")
            return false
        }
        return try {
            val eq = Equalizer(0, sessionId)
            val bands = eq.numberOfBands.toInt()
            if (bands <= 0) {
                eq.release()
                if (!silent) toast("当前设备不支持均衡器")
                false
            } else {
                equalizer = eq
                eqBandCount = bands
                val range = eq.bandLevelRange
                eqMinLevel = range[0].toInt()
                eqMaxLevel = range[1].toInt()
                val saved = Prefs.eqLevels(this)
                for (b in 0 until minOf(bands, saved.size)) {
                    try { eq.setBandLevel(b.toShort(), saved[b].toShort()) } catch (_: Exception) {}
                }
                eq.enabled = Prefs.fxMaster(this) && Prefs.eqEnabled(this)
                true
            }
        } catch (_: Exception) {
            if (!silent) toast("当前设备不支持均衡器")
            false
        }
    }

    private fun releaseEqualizer() {
        try { equalizer?.release() } catch (_: Exception) {}
        equalizer = null
    }

    private fun saveEqState() {
        val eq = equalizer ?: return
        val levels = IntArray(eqBandCount) { b ->
            try { eq.getBandLevel(b.toShort()).toInt() } catch (_: Exception) { 0 }
        }
        Prefs.setEq(this, eq.enabled, levels)
    }

    // ---------- v0.12.3: audio FX suite (EQ + bass + virtualizer + loudness) ----------

    /** Any slider effect switched on (with the master gate open)? */
    private fun fxWanted(): Boolean =
        Prefs.fxMaster(this) &&
            (Prefs.fxBass(this).first || Prefs.fxVirt(this).first || Prefs.fxLoud(this).first)

    /** Loudness slider 0..100 -> target gain in millibels (max +12 dB). */
    private fun loudGainMb(v: Int): Int = v * 12

    /**
     * Attach the three slider effects to the player's CURRENT audio
     * session — the same lifecycle as the EQ (player (re)builds mint a
     * fresh session id, so this re-runs from the STATE_READY hook and
     * after decoder rebuilds). Persisted strengths are re-applied on
     * every attach; an effect the device/session refuses stays null
     * and the panel presents it as unsupported.
     */
    private fun initExtraFx() {
        if (!::player.isInitialized) return
        releaseExtraFx()
        val sessionId = try { player.audioSessionId } catch (_: Exception) { 0 }
        fxSessionId = sessionId
        if (sessionId <= 0) return
        try {
            val bb = BassBoost(0, sessionId)
            bb.setStrength((Prefs.fxBass(this).second * 10).toShort())
            bassBoost = bb
        } catch (_: Exception) { bassBoost = null }
        try {
            val vz = Virtualizer(0, sessionId)
            vz.setStrength((Prefs.fxVirt(this).second * 10).toShort())
            virtualizer = vz
        } catch (_: Exception) { virtualizer = null }
        try {
            val le = LoudnessEnhancer(sessionId)
            le.setTargetGain(loudGainMb(Prefs.fxLoud(this).second))
            loudnessFx = le
        } catch (_: Exception) { loudnessFx = null }
        applyFxEnabled()
    }

    private fun releaseExtraFx() {
        try { bassBoost?.release() } catch (_: Exception) {}
        try { virtualizer?.release() } catch (_: Exception) {}
        try { loudnessFx?.release() } catch (_: Exception) {}
        bassBoost = null
        virtualizer = null
        loudnessFx = null
        fxSessionId = 0
    }

    /** Push the persisted master x per-effect enables into the live objects. */
    private fun applyFxEnabled() {
        val master = Prefs.fxMaster(this)
        try { equalizer?.enabled = master && Prefs.eqEnabled(this) } catch (_: Exception) {}
        try { bassBoost?.enabled = master && Prefs.fxBass(this).first } catch (_: Exception) {}
        try { virtualizer?.enabled = master && Prefs.fxVirt(this).first } catch (_: Exception) {}
        try { loudnessFx?.enabled = master && Prefs.fxLoud(this).first } catch (_: Exception) {}
    }

    /** EQ preset curves in millibels, bands low -> high (60Hz..14kHz). */
    private val eqPresets: List<Pair<String, IntArray>> = listOf(
        "默认" to intArrayOf(0, 0, 0, 0, 0),
        "流行" to intArrayOf(-200, 300, 600, 300, 200),
        "摇滚" to intArrayOf(500, 300, -100, 300, 600),
        "古典" to intArrayOf(300, 200, 0, 200, 300),
        "爵士" to intArrayOf(400, 250, 100, 250, 400),
        "低音" to intArrayOf(800, 600, 300, 0, 0),
        "高音" to intArrayOf(0, 0, 300, 600, 800),
        "人声" to intArrayOf(-300, 100, 600, 500, 200)
    )

    /**
     * The 音效 panel: master gate on top, then the EQ (5 bands +
     * preset row), BassBoost, Virtualizer (the dual-speaker
     * soundstage widener), LoudnessEnhancer. All backed by
     * android.media.audiofx on the current session; every control
     * persists to Prefs as it moves. Defaults are all off / 0 — the
     * panel changes nothing until the user touches it.
     * v0.15.37: UI operation aligned with the MPV audio panel —
     * shared PlayerDialogs sheet presentation, preset chips with
     * a live selected state, per-band dB readouts.
     */
    private fun showAudioFxPanel() {
        if (!::player.isInitialized) { toast("开始播放后可用音效"); return }
        eqWanted = true
        if (equalizer == null) initEqualizer(silent = true)
        initExtraFx()
        val masterOn = Prefs.fxMaster(this)
        val gateables = mutableListOf<View>()
        fun gate(v: View, supported: Boolean = true) {
            if (!supported) v.tag = "fxUnsupported"
            v.isEnabled = masterOn && supported
            gateables += v
        }

        // v0.15.37: the content is presented through the shared
        // PlayerDialogs sheet (see the end of this function), so
        // it no longer carries a private background of its own.
        val root = LinearLayout(this)
        root.orientation = LinearLayout.VERTICAL
        root.setPadding(dp(2), dp(2), dp(2), dp(6))

        fun sectionTitle(text: String): TextView {
            val t = TextView(this)
            t.text = text
            t.setTextColor(0xFFEEEEEE.toInt())
            t.textSize = 15f
            return t
        }
        fun noteText(text: String): TextView {
            val t = TextView(this)
            t.text = text
            t.setTextColor(0xFF9A9AA0.toInt())
            t.textSize = 12f
            return t
        }
        fun switchRow(label: String, checked: Boolean, supported: Boolean, onChange: (Boolean) -> Unit): Switch {
            val row = LinearLayout(this)
            row.orientation = LinearLayout.HORIZONTAL
            row.gravity = Gravity.CENTER_VERTICAL
            row.addView(sectionTitle(label), LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f))
            val sw = Switch(this)
            sw.isChecked = checked
            sw.setOnCheckedChangeListener { _, c -> onChange(c) }
            gate(sw, supported)
            row.addView(sw)
            root.addView(row, LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply { topMargin = dp(14) })
            return sw
        }

        // ----- master gate -----
        val masterRow = LinearLayout(this)
        masterRow.orientation = LinearLayout.HORIZONTAL
        masterRow.gravity = Gravity.CENTER_VERTICAL
        val title = TextView(this)
        title.text = "总开关"
        title.setTextColor(0xFFFFFFFF.toInt())
        title.textSize = 15f
        masterRow.addView(title, LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f))
        val masterSwitch = Switch(this)
        masterSwitch.isChecked = masterOn
        masterSwitch.setOnCheckedChangeListener { _, checked ->
            Prefs.setFxMaster(this, checked)
            applyFxEnabled()
            for (v in gateables) v.isEnabled = checked && v.tag != "fxUnsupported"
        }
        masterRow.addView(masterSwitch)
        root.addView(masterRow)
        val availNote = when {
            equalizer == null && bassBoost == null && virtualizer == null && loudnessFx == null ->
                "本机暂不支持音效（音频会话未就绪或系统限制），已全部禁用。"
            equalizer == null || bassBoost == null || virtualizer == null || loudnessFx == null ->
                "部分音效本机不支持，已自动禁用对应项。"
            else -> null
        }
        availNote?.let {
            root.addView(noteText(it), LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply { topMargin = dp(6) })
        }

        // ----- equalizer -----
        val eq = equalizer
        val bandBars = mutableListOf<SeekBar>()
        lateinit var eqSwitch: Switch
        eqSwitch = switchRow("均衡器", Prefs.eqEnabled(this), eq != null) { checked ->
            if (eq != null) {
                try { eq.enabled = Prefs.fxMaster(this) && checked } catch (_: Exception) {}
                saveEqState()
            }
        }
        if (eq != null) {
            // v0.15.37: preset chips carry a selected state, the
            // same rule as the MPV audio panel — a chip lights up
            // exactly while the band levels equal its preset; any
            // manual slider move re-evaluates (and normally
            // un-lights all of them = hand-tuned).
            val shownBands = minOf(eqBandCount, 5)
            val presetChips = mutableListOf<Pair<TextView, IntArray>>()
            val bandValLabels = mutableListOf<TextView>()
            fun refreshEqPresetChips() {
                if (bandBars.isEmpty()) return
                for ((tv, levels) in presetChips) {
                    val match = (0 until minOf(shownBands, levels.size)).all { b ->
                        b < bandBars.size &&
                            levels[b].coerceIn(eqMinLevel, eqMaxLevel) - eqMinLevel == bandBars[b].progress
                    }
                    (tv.background as? GradientDrawable)?.setColor(
                        if (match) PlayerDialogs.accentOf(this) else CHIP_FILL
                    )
                    tv.setTypeface(
                        null,
                        if (match) android.graphics.Typeface.BOLD else android.graphics.Typeface.NORMAL
                    )
                }
            }
            // preset row (tap = set all bands; implies EQ on)
            val presetRow = LinearLayout(this)
            presetRow.orientation = LinearLayout.HORIZONTAL
            for ((name, levels) in eqPresets) {
                val chipView = chip(name) {
                    for (b in 0 until minOf(eqBandCount, levels.size)) {
                        val lv = levels[b].coerceIn(eqMinLevel, eqMaxLevel)
                        try { eq.setBandLevel(b.toShort(), lv.toShort()) } catch (_: Exception) {}
                        if (b < bandBars.size) bandBars[b].progress = lv - eqMinLevel
                    }
                    eqSwitch.isChecked = true
                    saveEqState()
                    refreshEqPresetChips()
                }
                presetChips += chipView to levels
                gate(chipView)
                presetRow.addView(chipView, LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.WRAP_CONTENT, LinearLayout.LayoutParams.WRAP_CONTENT
                ).apply { marginStart = dp(6) })
            }
            val presetScroll = HorizontalScrollView(this)
            presetScroll.isHorizontalScrollBarEnabled = false
            presetScroll.addView(presetRow)
            root.addView(presetScroll, LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply { topMargin = dp(8) })
            for (b in 0 until shownBands) {
                val hz = try { eq.getCenterFreq(b.toShort()) / 1000 } catch (_: Exception) { 0 }
                val initLevel = try { eq.getBandLevel(b.toShort()).toInt() } catch (_: Exception) { 0 }
                // v0.15.37: band header row — centre frequency on
                // the left, the live gain in dB on the right (the
                // MPV panel shows its numbers; this one now does
                // too). AudioFX levels are millibels (1/100 dB).
                val headRow = LinearLayout(this)
                headRow.orientation = LinearLayout.HORIZONTAL
                val label = TextView(this)
                label.text = if (hz >= 1000) String.format("%.1f kHz", hz / 1000.0) else "$hz Hz"
                label.setTextColor(0xFFCCCCCC.toInt())
                label.textSize = 12.5f
                headRow.addView(label, LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f))
                val valLabel = TextView(this)
                valLabel.text = String.format(java.util.Locale.US, "%+.1f dB", initLevel / 100.0)
                valLabel.setTextColor(0xFF9A9AA0.toInt())
                valLabel.textSize = 12.5f
                headRow.addView(valLabel)
                bandValLabels += valLabel
                root.addView(headRow, LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT
                ).apply { topMargin = dp(8) })
                val bar = SeekBar(this)
                bar.max = (eqMaxLevel - eqMinLevel).coerceAtLeast(1)
                bar.progress = initLevel - eqMinLevel
                bar.setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
                    override fun onProgressChanged(seekBar: SeekBar?, progress: Int, fromUser: Boolean) {
                        if (b < bandValLabels.size) {
                            bandValLabels[b].text = String.format(
                                java.util.Locale.US, "%+.1f dB", (progress + eqMinLevel) / 100.0
                            )
                        }
                        if (!fromUser) return
                        try {
                            eq.setBandLevel(b.toShort(), (progress + eqMinLevel).toShort())
                            saveEqState()
                        } catch (_: Exception) {}
                        refreshEqPresetChips()
                    }
                    override fun onStartTrackingTouch(seekBar: SeekBar?) {}
                    override fun onStopTrackingTouch(seekBar: SeekBar?) {}
                })
                gate(bar)
                bandBars += bar
                root.addView(bar, LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT))
            }
            refreshEqPresetChips()
        } else {
            root.addView(noteText("均衡器不可用（会话未就绪或本机不支持）。"), LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply { topMargin = dp(6) })
        }

        // ----- slider sections (bass / virtualizer / loudness) -----
        fun sliderSection(
            label: String, note: String?, supported: Boolean,
            state: Pair<Boolean, Int>,
            onToggle: (Boolean) -> Unit, onValue: (Int) -> Unit
        ) {
            switchRow(label, state.first, supported) { checked -> onToggle(checked) }
            if (note != null) {
                root.addView(noteText(note), LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT
                ).apply { topMargin = dp(2) })
            }
            val bar = SeekBar(this)
            bar.max = 100
            bar.progress = state.second
            bar.setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
                override fun onProgressChanged(seekBar: SeekBar?, progress: Int, fromUser: Boolean) {
                    if (fromUser) onValue(progress)
                }
                override fun onStartTrackingTouch(seekBar: SeekBar?) {}
                override fun onStopTrackingTouch(seekBar: SeekBar?) {}
            })
            gate(bar, supported)
            root.addView(bar, LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply { topMargin = dp(2) })
        }

        sliderSection(
            "低音增强", null, bassBoost != null, Prefs.fxBass(this),
            onToggle = { on ->
                Prefs.setFxBass(this, on, Prefs.fxBass(this).second)
                try { bassBoost?.enabled = Prefs.fxMaster(this) && on } catch (_: Exception) {}
            },
            onValue = { v ->
                Prefs.setFxBass(this, Prefs.fxBass(this).first, v)
                try { bassBoost?.setStrength((v * 10).toShort()) } catch (_: Exception) {}
            }
        )
        sliderSection(
            "立体声环绕", "展开声场，双扬声器效果最明显。", virtualizer != null, Prefs.fxVirt(this),
            onToggle = { on ->
                Prefs.setFxVirt(this, on, Prefs.fxVirt(this).second)
                try { virtualizer?.enabled = Prefs.fxMaster(this) && on } catch (_: Exception) {}
            },
            onValue = { v ->
                Prefs.setFxVirt(this, Prefs.fxVirt(this).first, v)
                try { virtualizer?.setStrength((v * 10).toShort()) } catch (_: Exception) {}
            }
        )
        sliderSection(
            "音量增强", "整体抬响度，开大会破音，默认 0。", loudnessFx != null, Prefs.fxLoud(this),
            onToggle = { on ->
                Prefs.setFxLoud(this, on, Prefs.fxLoud(this).second)
                try { loudnessFx?.enabled = Prefs.fxMaster(this) && on } catch (_: Exception) {}
            },
            onValue = { v ->
                Prefs.setFxLoud(this, Prefs.fxLoud(this).first, v)
                try { loudnessFx?.setTargetGain(loudGainMb(v)) } catch (_: Exception) {}
            }
        )

        root.addView(noteText("隧道模式下音效可能不生效；切到「软件」档对比最明显。"), LinearLayout.LayoutParams(
            LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT
        ).apply { topMargin = dp(14) })

        // v0.15.37: present through the shared PlayerDialogs sheet
        // — same skin, height cap and scroll-to-top as every other
        // player panel (the MPV audio panel included) — instead of
        // this panel's private bottom-anchored dialog.
        PlayerDialogs.showCustom(this, "音效") { body, _ -> body.addView(root) }
    }

    // ---------- v0.9: source description / info dialog ----------

    /** Source line for the info dialog: SMB shows host + share ONLY (never
     * credentials); WebDAV shows host only. */
    private fun sourceLine(): String {
        val s = currentSource
        return when {
            s == null ->
                if (videoUri.startsWith("http")) "网络串流 · ${Uri.parse(videoUri).host ?: ""}"
                else "本地文件"
            s.type == SourceType.LOCAL -> "本地文件"
            s.type == SourceType.SMB -> {
                val r = parseSmbRoot(s.root)
                "SMB · ${r?.host ?: ""} / 共享 ${r?.share ?: ""}"
            }
            s.type == SourceType.WEBDAV -> "WebDAV · ${Uri.parse(s.root).host ?: ""}"
            else -> s.type.name
        }
    }

    private fun isNetworkItem(): Boolean = when {
        currentSource?.type == SourceType.LOCAL -> false
        videoUri.startsWith("content://") || videoUri.startsWith("file://") -> false
        else -> true // cinema-smb:// and http(s)
    }

    // ====================================================================
    // v0.10: one-click per-video power recording
    // ====================================================================
    //
    // The 「耗电」 chip toggles a recording. While it runs, an independent
    // 5-second sampler (NOT tied to the HUD / info dialog) integrates
    // BatteryManager CURRENT_NOW like PerfMonitor's session meter, but
    // with real elapsed-time integration and its own accumulators, so the
    // result belongs to this recording alone. All figures are WHOLE-DEVICE
    // estimates (screen + SoC + system), labelled as such everywhere.

    private fun togglePowerRecording() {
        if (powerRecording) {
            val rec = finishPowerRecording() ?: return
            showPowerReport(rec)
        } else {
            startPowerRecording()
        }
    }

    private fun startPowerRecording() {
        powerRecording = true
        powerStartWallMs = System.currentTimeMillis()
        powerStartLevel = perf.battery()?.levelPct ?: -1
        powerTitle = videoTitle.ifBlank { "当前视频" }
        powerNote = null
        powerMah = 0.0
        powerCurrentSum = 0L
        powerCurrentSamples = 0
        powerVoltageSum = 0L
        powerVoltageSamples = 0
        powerLastSampleElapsed = SystemClock.elapsedRealtime()
        samplePowerRecording() // baseline sample right away
        powerJob?.cancel()
        powerJob = lifecycleScope.launch {
            while (powerRecording) {
                delay(5_000)
                if (powerRecording) samplePowerRecording()
            }
        }
        updatePowerChipLabel()
        refreshChipStates()
        toast("开始记录耗电")
    }

    private fun samplePowerRecording() {
        val b = perf.battery() ?: return
        val now = SystemClock.elapsedRealtime()
        val dtHours = (now - powerLastSampleElapsed) / 3_600_000.0
        powerLastSampleElapsed = now
        b.voltageMv?.let { if (it > 0) { powerVoltageSum += it; powerVoltageSamples++ } }
        val ma = b.currentMa ?: return
        if (ma <= 0) return
        powerCurrentSum += ma
        powerCurrentSamples++
        if (dtHours > 0) powerMah += ma * dtHours
    }

    /**
     * Ends the active recording (if any), persists it to
     * filesDir/power_records.json and returns it; null when not recording.
     * Shared by the chip toggle (→ report dialog), the STATE_ENDED hook
     * and onDestroy (silent save).
     */
    private fun finishPowerRecording(): PowerRecord? {
        if (!powerRecording) return null
        powerRecording = false
        powerJob?.cancel()
        powerJob = null
        samplePowerRecording() // closing sample
        val endWall = System.currentTimeMillis()
        val endLevel = perf.battery()?.levelPct ?: powerStartLevel
        val avgMa = if (powerCurrentSamples > 0)
            (powerCurrentSum / powerCurrentSamples).toInt() else null
        val avgMv = if (powerVoltageSamples > 0)
            (powerVoltageSum / powerVoltageSamples).toInt() else null
        var mah: Double? = if (powerCurrentSamples > 0) powerMah else null
        var byFallback = false
        if (mah == null) {
            // Current channel never produced data: degrade to the
            // level-delta × PowerProfile capacity estimate, flagged.
            val capMah = perf.batteryCapacityMah()
            val drop = powerStartLevel - endLevel
            if (capMah != null && powerStartLevel >= 0 && drop > 0) {
                mah = drop / 100.0 * capMah
                byFallback = true
            }
        }
        val avgW = if (avgMa != null && avgMv != null)
            avgMa / 1000.0 * (avgMv / 1000.0) else null
        val rec = PowerRecord(
            startMs = powerStartWallMs,
            endMs = endWall,
            title = powerTitle,
            startLevel = powerStartLevel,
            endLevel = endLevel,
            mah = mah,
            avgCurrentMa = avgMa,
            avgPowerW = avgW,
            byLevelFallback = byFallback,
            note = powerNote
        )
        PowerRecords.append(this, rec)
        powerChip?.text = "耗电"
        refreshChipStates()
        return rec
    }

    private fun updatePowerChipLabel() {
        val chipView = powerChip ?: return
        // v0.15.21: the power control is an icon now — while
        // recording only the elapsed time rides under the icon;
        // idle shows no text at all.
        chipView.text = if (powerRecording) {
            fmtTime(System.currentTimeMillis() - powerStartWallMs)
        } else {
            "耗电"
        }
    }

    private fun showPowerReport(rec: PowerRecord) {
        val sb = StringBuilder()
        sb.append("视频：《").append(rec.title).append("》\n")
        rec.note?.let { sb.append(it).append('\n') }
        sb.append("记录时长：").append(fmtTime(rec.durationMs)).append('\n')
        sb.append("电量：${rec.startLevel}% → ${rec.endLevel}%（掉电 ${rec.levelDrop}%）\n")
        if (rec.mah != null) {
            sb.append(String.format("估算耗电：约 %.0f mAh", rec.mah))
            if (rec.byLevelFallback) sb.append("（按电量差估算：电流接口全程无数据）")
            sb.append('\n')
        } else {
            sb.append("估算耗电：不可用（电流与电池容量数据均缺失）\n")
        }
        rec.avgCurrentMa?.let { sb.append("平均电流：$it mA\n") }
        rec.avgPowerW?.let { sb.append(String.format("平均功率：约 %.1f W\n", it)) }
        rec.mahPerHour?.let { sb.append(String.format("每小时约：%.0f mAh\n", it)) }
        sb.append("\n（整机功耗估算，含屏幕与系统，非仅本应用）")
        PlayerDialogs.showMessage(
            this, "耗电记录", sb.toString(),
            listOf(
                "删除这条" to {
                    PowerRecords.delete(this, rec.startMs)
                    toast("已删除这条耗电记录")
                },
                "完成" to {}
            )
        )
    }

    // ====================================================================
    // v0.10/H: subtitles — track menu + ASSRT online search
    // ====================================================================

    private fun showSubtitleMenu() {
        PlayerDialogs.showChoice(
            this, "字幕",
            listOf("选择字幕轨（内嵌 / 外挂）", "搜索在线字幕（ASSRT）", "重新探测外挂字幕"),
            checked = -1
        ) { which ->
            when (which) {
                0 -> TrackSelectionDialogBuilder(this, "选择字幕", player, C.TRACK_TYPE_TEXT)
                    .setShowDisableOption(true)
                    .build().also { trackModal(it) }
                    .show()
                1 -> showOnlineSubSearch()
                2 -> reprobeSubtitles()
            }
        }
    }

    /**
     * v0.14.1: manual re-probe from the 字幕 menu. The automatic
     * probe is budgeted and silent, so a share that was stalled when
     * the item opened can be retried on demand once it recovers.
     * The probe's watcher performs the dynamic attach; this only
     * reports the outcome — no dialog either way.
     */
    private fun reprobeSubtitles() {
        val deferred = probeItemSubtitles(epIndex, force = true)
        if (deferred == null) {
            toast("字幕探测无法启动")
            return
        }
        toast("正在重新探测外挂字幕…")
        lifecycleScope.launch {
            val configs = try {
                deferred.await()
            } catch (_: Exception) {
                null
            }
            if (isFinishing) return@launch
            when {
                configs == null -> toast("字幕探测失败（共享无响应），可稍后再试")
                configs.isEmpty() -> toast("探测完成：这个视频没有外挂字幕")
                else -> toast("探测完成：找到 ${configs.size} 条字幕")
            }
        }
    }

    private fun progressDialog(title: String, message: String): AlertDialog =
        AlertDialog.Builder(this)
            .setTitle(title)
            .setMessage(message)
            .setCancelable(false)
            .create()
            .apply {
                // v0.15.26: sheet colour joins the family (see MPV).
                // v0.16.6: the modal hold rides along too.
                setOnShowListener {
                    onModalShown()
                    window?.setBackgroundDrawable(GradientDrawable().apply {
                        shape = GradientDrawable.RECTANGLE
                        cornerRadius = dp(16).toFloat()
                        setColor(0xF21B1E24.toInt())
                    })
                }
                setOnDismissListener { onModalHidden() }
            }

    private fun showOnlineSubSearch() {
        // v0.16.1: four sources — ASSRT main + OpenSubtitles / SubHD /
        // 字幕库（实验）backups, picked per search.
        val sources = Subs.OnlineSource.values()
        val labels = listOf(
            "ASSRT（主源 · 中文字幕）",
            "OpenSubtitles（备选 · 英文字幕强）",
            "SubHD（备选 · 中文字幕）",
            "字幕库（实验 · 有验证墙）"
        )
        PlayerDialogs.showChoice(
            this, "搜索在线字幕 · 选字幕源", labels, checked = -1
        ) { which -> searchOnlineSubs(sources[which]) }
    }

    private fun searchOnlineSubs(source: Subs.OnlineSource) {
        val assrtToken = Prefs.assrtToken(this)
        val osKey = Prefs.openSubtitlesKey(this)
        when (source) {
            Subs.OnlineSource.ASSRT -> if (assrtToken.isBlank()) {
                PlayerDialogs.showMessage(
                    this, "在线字幕（ASSRT）",
                    "ASSRT 是主源，走官方接口（api.assrt.net）搜中文字幕。\n\n" +
                        "它需要一个免费 Token：assrt.net 注册登录后在个人中心生成，" +
                        "再回到「我的」页的「ASSRT 字幕 Token」填入保存即可（只存本机）。\n\n" +
                        "没填 Token 也可以先用其它备选源（SubHD、字幕库免填）。",
                    listOf("知道了" to {})
                )
                return
            }
            Subs.OnlineSource.OPENSUB -> if (osKey.isBlank()) {
                PlayerDialogs.showMessage(
                    this, "在线字幕（OpenSubtitles）",
                    "OpenSubtitles 是备选源，官方接口，英文字幕最强、中文字幕偏少。\n\n" +
                        "它需要一个免费 API Key：opensubtitles.com 注册后在 Consumers 页生成，" +
                        "再回到「我的」页的「OpenSubtitles API Key」填入保存即可（只存本机）。",
                    listOf("知道了" to {})
                )
                return
            }
            else -> Unit
        }
        val query = videoTitle.ifBlank { "字幕" }
        val progress = progressDialog("搜索在线字幕", "正在用 ${source.label} 搜索《$query》…")
        progress.show()
        lifecycleScope.launch {
            val outcome = withContext(Dispatchers.IO) {
                Subs.searchOnline(source, query, assrtToken, osKey)
            }
            progress.dismiss()
            when (outcome) {
                is Subs.SearchOutcome.Failed -> toastLong(outcome.message)
                is Subs.SearchOutcome.Ok ->
                    if (outcome.results.isEmpty()) {
                        toastLong("没搜到《$query》的在线字幕")
                    } else {
                        showOnlineSubResults(outcome.results)
                    }
            }
        }
    }

    private fun showOnlineSubResults(results: List<Subs.OnlineSub>) {
        val labels = results.map { r ->
            if (r.meta.isBlank()) r.name else "${r.name}\n${r.meta}"
        }.toTypedArray()
        PlayerDialogs.showChoice(
            this, "在线字幕（点一条下载并加载）", labels.toList(), checked = -1
        ) { which -> downloadOnlineSub(results[which]) }
    }

    private fun downloadOnlineSub(sub: Subs.OnlineSub) {
        val progress = progressDialog("下载字幕", "正在下载并解压…")
        progress.show()
        lifecycleScope.launch {
            val outcome = withContext(Dispatchers.IO) {
                Subs.downloadOnline(
                    this@PlayerActivity, videoUri, sub,
                    Prefs.assrtToken(this@PlayerActivity),
                    Prefs.openSubtitlesKey(this@PlayerActivity)
                )
            }
            progress.dismiss()
            when (outcome) {
                is Subs.DownloadOutcome.Failed -> toastLong(outcome.message)
                is Subs.DownloadOutcome.Ok -> {
                    attachDownloadedSub()
                    toast("已加载在线字幕：${outcome.fileName}")
                }
            }
        }
    }

    /**
     * Merge the freshly downloaded subtitle into the CURRENT MediaItem
     * (replaceMediaItem keeps position/state) and let default selection
     * pick it: any manual text-track override from an earlier 字幕轨
     * choice is cleared, and the downloaded Chinese file carries the
     * default flag + zh language.
     */
    private fun attachDownloadedSub() {
        if (!::player.isInitialized) return
        val fresh = Subs.cachedDownloaded(this, videoUri)
        if (fresh.isEmpty()) return
        val current = player.currentMediaItem ?: return
        val existing = current.localConfiguration?.subtitleConfigurations ?: emptyList()
        val merged = existing.filter { old -> fresh.none { it.uri == old.uri } } + fresh
        val newItem = current.buildUpon().setSubtitleConfigurations(merged).build()
        player.replaceMediaItem(player.currentMediaItemIndex, newItem)
        player.trackSelectionParameters = player.trackSelectionParameters.buildUpon()
            .clearOverridesOfType(C.TRACK_TYPE_TEXT)
            .build()
    }

    private fun showInfoDialog() {
        // v0.14: the info dialog's perf section is the second (and
        // last) root-probe trigger point.
        RootReader.maybeProbe(this)
        // v0.14.2: the content is now THREE stacked blocks — top
        // text, the Frozen-style per-core grid, bottom text — so
        // the CPU section can be real cells instead of one long
        // comma-joined string.
        fun styledTv(): TextView {
            val t = TextView(this)
            t.setTextColor(0xFFEEEEEE.toInt())
            t.textSize = 13f
            return t
        }
        val tv = styledTv()
        val tvBottom = styledTv()
        val coreBox = LinearLayout(this)
        coreBox.orientation = LinearLayout.VERTICAL
        val container = LinearLayout(this)
        container.orientation = LinearLayout.VERTICAL
        container.setPadding(dp(24), dp(16), dp(24), dp(8))
        container.addView(tv)
        container.addView(coreBox)
        container.addView(tvBottom)
        val scroll = ScrollView(this)
        scroll.addView(container)
        infoTextView = tv
        infoCoreBox = coreBox
        infoTextViewBottom = tvBottom
        infoOpen = true
        refreshInfoText()
        // v0.15.26: same live dialog, own skin (see MPV's version).
        container.background = GradientDrawable().apply {
            shape = GradientDrawable.RECTANGLE
            cornerRadius = dp(16).toFloat()
            setColor(0xF21B1E24.toInt())
            setStroke(dp(1), 0x2EFFFFFF)
        }
        val dlg = Dialog(this)
        container.addView(TextView(this).apply {
            text = "关闭"
            setTextColor(CinemaThemes.byId(Prefs.themeId(this@PlayerActivity)).primaryArgb)
            textSize = 14.5f
            gravity = Gravity.END
            setPadding(0, dp(10), 0, dp(6))
            setOnClickListener { dlg.dismiss() }
        })
        container.addView(TextView(this).apply {
            text = "媒体信息"
            setTextColor(0xFFF2F4F8.toInt())
            textSize = 16f
            setTypeface(typeface, android.graphics.Typeface.BOLD)
            setPadding(0, 0, 0, dp(10))
        }, 0)
        dlg.setContentView(scroll)
        dlg.window?.setBackgroundDrawable(ColorDrawable(Color.TRANSPARENT))
        val dlgW = (resources.displayMetrics.widthPixels * 0.88f).toInt()
        dlg.window?.setLayout(minOf(dlgW, dp(560)), ViewGroup.LayoutParams.WRAP_CONTENT)
        dlg.setOnDismissListener {
            infoOpen = false
            if (infoTextView === tv) infoTextView = null
            if (infoCoreBox === coreBox) infoCoreBox = null
            if (infoTextViewBottom === tvBottom) infoTextViewBottom = null
            onModalHidden()
        }
        onModalShown()
        dlg.show()
    }

    /** v0.14.2: the info dialog's headline temperature — SoC first,
     * then CPU / GPU / 外壳， battery as the floor; the class name
     * rides along so the source is never ambiguous. */
    private fun mainTempText(snap: PerfSampler.Snap): String {
        for (cls in listOf("SoC", "CPU", "GPU", "外壳")) {
            snap.thermals[cls]?.let { return "$cls ${String.format("%.1f", it)}℃" }
        }
        snap.battery?.tempC?.let { return "电池 ${String.format("%.1f", it)}℃" }
        return "—"
    }

    /** v0.14.3: per-core strip, the SAME layout as the HUD (one
     * format across both surfaces): a single horizontal row of
     * narrow columns, three lines each — cpuN / MHz integer /
     * busy %. (v0.14.2's cluster-grouped GHz two-line cells are
     * gone; the CPU title row above the strip carries 总占用 +
     * 主温度.) Rebuilt on each info refresh, as before. */
    private fun refreshCoreGrid(snap: PerfSampler.Snap?) {
        val box = infoCoreBox ?: return
        box.removeAllViews()
        if (snap == null) return
        val coreIdx = snap.coreGroups.flatten().ifEmpty { snap.freqsKhz.indices.toList() }
        if (coreIdx.isEmpty()) return
        val row = LinearLayout(this)
        row.orientation = LinearLayout.HORIZONTAL
        row.setPadding(0, dp(8), 0, dp(4))
        box.addView(row)
        for (ci in coreIdx) {
            val col = LinearLayout(this)
            col.orientation = LinearLayout.VERTICAL
            col.gravity = Gravity.CENTER_HORIZONTAL
            val name = TextView(this).apply {
                text = "cpu$ci"; setTextColor(0xFFAAAAAA.toInt()); textSize = 10f
                gravity = Gravity.CENTER
            }
            val mhz = TextView(this).apply {
                text = coreMhzText(snap.freqsKhz.getOrNull(ci))
                setTextColor(0xFFEEEEEE.toInt()); textSize = 12f
                setTypeface(typeface, android.graphics.Typeface.BOLD)
                gravity = Gravity.CENTER
            }
            val pct = TextView(this).apply {
                text = snap.corePcts.getOrNull(ci)?.let { "$it%" } ?: "—"
                setTextColor(0xFFEEEEEE.toInt()); textSize = 11f
                gravity = Gravity.CENTER
            }
            col.addView(name); col.addView(mhz); col.addView(pct)
            row.addView(col, LinearLayout.LayoutParams(
                0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f
            ))
        }
    }

    // ---------------------------------------------------------------
    // v0.14 Kodi playback-logic package: auto-degrade, frame-rate
    // matching, postplay card.
    // ---------------------------------------------------------------

    private fun isDecoderClassError(code: Int): Boolean =
        code == PlaybackException.ERROR_CODE_DECODER_INIT_FAILED ||
            code == PlaybackException.ERROR_CODE_DECODER_QUERY_FAILED ||
            code == PlaybackException.ERROR_CODE_DECODING_FAILED ||
            code == PlaybackException.ERROR_CODE_DECODING_FORMAT_EXCEEDS_CAPABILITIES ||
            code == PlaybackException.ERROR_CODE_DECODING_FORMAT_UNSUPPORTED

    // ---------------------------------------------------------------
    // v0.13.2: hard deadline over the open phase (safety net).
    //
    // Why this exists: v0.13.1 could spin on "正在打开…" for minutes
    // with NO dialog. Two structural blind spots made that possible —
    // (1) the 20 s watchdog only watches a continuous STATE_BUFFERING
    // with an unmoved position, but a stalled open sits in IDLE while
    // the queue is still being built, and every auto-degrade rebuild
    // leaves BUFFERING and resets its clock; (2) decoder-class errors
    // are swallowed by the auto-degrade ladder with only a transient
    // toast, so a chain of slow prepares never surfaces any UI. This
    // deadline is armed once per loadCurrent and is NOT reset by
    // rebuilds: 25 s after the open starts, if no frame has rendered
    // and no other dialog owns the failure, the user gets a diagnosis
    // (kernel / decoder mode / stage / file) and three ways out.
    // ---------------------------------------------------------------

    private fun armOpenDeadline() {
        disarmOpenDeadline()
        // v0.14.9: an open is in flight — poster resolution quiesces
        // until disarm (first frame / timeout paths / destroy).
        if (!openingCounted) {
            openingCounted = true
            PlaybackActivityTracker.opening++
        }
        openTimeoutShown = false
        val r = Runnable {
            openDeadline = null
            if (isFinishing || isDestroyed) return@Runnable
            if (firstFrameRendered || openTimeoutShown || watchdogFired) return@Runnable
            if (!::player.isInitialized) return@Runnable
            openTimeoutShown = true
            DiagLog.log("播放", "25 秒打开超时《$videoTitle》阶段=$openStage 解码档=${DECODER_LABELS[decoderMode]}")
            hideLoading()
            try { player.stop() } catch (_: Exception) {}
            val title = videoTitle.ifBlank { fileNameOf(videoUri) }
            PlayerDialogs.showMessage(
                this, "打开超时",
                "《$title》打开超过 25 秒仍未出画面，已经停下来了。\n\n" +
                    "内核：Exo（Media3）\n" +
                    "解码档：${DECODER_LABELS[decoderMode]}\n" +
                    "卡在阶段：$openStage\n" +
                    "文件：${desensitizeForDiag(videoUri)}\n\n" +
                    "可能原因：网络源太慢或无响应、解码档与文件不兼容、文件读取卡住。" +
                    "可以切软件解码重试，或直接用 IJK 备用内核打开这个文件。",
                listOf(
                    "返回" to { finish() },
                    "用 IJK 打开" to {
                        val pos = try { player.currentPosition } catch (_: Exception) { 0L }
                        val i = Intent(this, IjkPlayerActivity::class.java).apply {
                            putExtra("uri", videoUri); putExtra("title", videoTitle)
                            putExtra("sourceId", sourceId)
                            putPlayQueue(playlist.map {
                                PlayQueueEntry(it.uri, it.title, it.sizeBytes, it.sourceId)
                            })
                            putExtra("epIndex", epIndex)
                            putExtra("isEpisode", isEpisode)
                            putExtra("startMs", if (pos > 0) pos else -1L)
                        }
                        startActivity(i)
                        finish()
                    },
                    "切软件解码重试" to {
                        // v0.14: session-only, exactly like the watchdog
                        // dialog above — no Prefs write (see the note
                        // there; one rescued file must not re-tune the
                        // whole library to software decoding).
                        decoderMode = 3
                        if (::decoderChip.isInitialized) decoderChip.text = DECODER_LABELS[3]
                        toast("已切「软件」解码重试（仅本次播放，默认档位不变）")
                        openTimeoutShown = false
                        openStage = "读取文件并初始化解码器"
                        armOpenDeadline()
                        rebuildPlayer()
                        lifecycleScope.launch {
                            val saved = AppDb.get(this@PlayerActivity).progressDao().get(videoUri)
                            val pos = saved?.positionMs ?: 0L
                            if (pos > 0 && ::player.isInitialized) player.seekTo(pos)
                        }
                    }
                ),
                cancelable = false
            )
        }
        openDeadline = r
        gestureHandler.postDelayed(r, 25_000)
    }

    private fun disarmOpenDeadline() {
        openDeadline?.let { gestureHandler.removeCallbacks(it) }
        openDeadline = null
        if (openingCounted) {
            openingCounted = false
            PlaybackActivityTracker.opening = (PlaybackActivityTracker.opening - 1).coerceAtLeast(0)
        }
    }

    /** File identity for diagnostics WITHOUT credentials or source
     * internals: SMB shows share + file name (never the source id or
     * the server's credentials), http shows host + file name (never
     * userinfo/query), anything else just its file name. */
    private fun desensitizeForDiag(uri: String): String {
        val parsed = if (uri.startsWith("cinema-smb://")) parseSmbItemUri(uri) else null
        if (parsed != null) {
            val name = parsed.third.substringAfterLast('/')
            return "SMB 共享「${parsed.second}」/ $name"
        }
        if (uri.startsWith("http")) {
            val u = try { Uri.parse(uri) } catch (_: Exception) { null }
            val host = u?.host ?: "网络源"
            val name = u?.lastPathSegment ?: fileNameOf(uri)
            return "$host / $name"
        }
        return fileNameOf(uri).ifBlank { "本地文件" }
    }

    /** Display name for any queue row: the decoded file name — the
     * pickers must never render a blank row (v0.13.1 showed one). */
    private fun fileNameOf(uri: String): String =
        try { Uri.decode(uri) } catch (_: Exception) { uri }.substringAfterLast('/')

    /**
     * Step one rung down the decoder ladder (strictly descending; each
     * mode is tried at most once per item) and rebuild in place,
     * keeping queue and position. Returns false when no untried lower
     * rung remains. The rebuild is posted so it runs after the error
     * callback that triggered it has fully returned.
     */
    private fun tryAutoDegrade(reason: String = "解码失败"): Boolean {
        // v0.13.2: already on the forced software chain for a Hi10P
        // item — stepping back UP into the hardware modes would just
        // re-wedge the codec that cannot decode this file at all.
        if (hi10pSoft) return false
        val next = (decoderMode + 1..3).firstOrNull { it !in triedDecoderModes } ?: return false
        triedDecoderModes += next
        val fromLabel = DECODER_LABELS[decoderMode]
        decoderMode = next
        DiagLog.log("播放", "自动降级《$videoTitle》$fromLabel→${DECODER_LABELS[next]} 原因=$reason")
        // v0.13.2: auto-degrade is a per-item rescue — it must NOT
        // persist itself into the user's global decoder preference
        // (v0.13.1 silently rewrote it, so one bad file downgraded
        // every later launch too). Only the decoder CHIP persists.
        if (::decoderChip.isInitialized) decoderChip.text = DECODER_LABELS[next]
        toast("「$fromLabel」$reason，已自动切换「${DECODER_LABELS[next]}」档续播")
        playerView.post { if (!isFinishing && ::player.isInitialized) rebuildPlayer() }
        return true
    }

    // ---------------------------------------------------------------
    // v0.13.2: H.264 Hi10P pre-emptive software reroute.
    //
    // Hi10P (High 10 Profile, profile_idc 110, 10-bit H.264) has NO
    // hardware decoder on any mobile SoC, this Dimensity included —
    // yet the codec list over-reports support, so in the hardware
    // modes ExoPlayer hands the track to the MTK AVC codec, which
    // wedges in/after init: no frames, NO error event (so the
    // auto-degrade ladder never fires), spinner until the watchdog.
    // Proven on device 2026-11-01 with "[VCB-Studio] Little Witch
    // Academia [20][Ma10p][flac]": Exo stuck at 解码器初始化中 / 0 B/s,
    // IJK (pure FFmpeg soft decode) playing the same file instantly.
    //
    // Detection keys on the track Format: the MP4 codec string
    // (avc1.6E… — profile byte 0x6E = 110) or the SPS inside the
    // H.264 configuration data (MKV exposes no usable codec string).
    // On a hit in a hardware mode the player is rebuilt ONCE with the
    // software chain effective: the FFmpeg video renderer goes first
    // and the hardware codec is never initialised for this track.
    // 8-bit files cannot false-positive — the check is exactly
    // profile_idc == 110, and unparseable formats are left alone.
    // ---------------------------------------------------------------

    private fun maybeRerouteHi10p(format: Format) {
        if (hi10pSoft || decoderMode > 1) return
        if (!isHi10pAvc(format)) return
        hi10pSoft = true
        if (::decoderChip.isInitialized) decoderChip.text = "软件·Hi10P"
        toast("H.264 Hi10P 无硬件解码，已自动切软件解码")
        rebuildPlayer()
    }

    private fun isHi10pAvc(format: Format): Boolean {
        if (format.sampleMimeType != MimeTypes.VIDEO_H264) return false
        // MP4-style codec string: avc1.<profile_idc><compat><level>.
        val codecs = format.codecs
        if (codecs != null) {
            val m = Regex("avc1\\.([0-9a-fA-F]{2})").find(codecs)
            if (m != null) return m.groupValues[1].toIntOrNull(16) == 110
        }
        // Otherwise read profile_idc out of the SPS in csd-0.
        val csd = format.initializationData.firstOrNull() ?: return false
        return spsProfileIdc(csd) == 110
    }

    /** profile_idc from an SPS NAL unit, tolerating the container
     * wrappings csd-0 arrives in: raw NAL (first byte is the header),
     * Annex-B start code, 4-byte length prefix, or a whole AVCC
     * record (whose byte 1 IS profile_idc). Null when unrecognised —
     * callers treat that as "not proven Hi10P" and leave the file
     * on the user's decoder mode. */
    private fun spsProfileIdc(csd: ByteArray): Int? {
        if (csd.size < 4) return null
        // Whole AVCC record: [0]=version(1), [1]=profile_idc.
        if (csd[0] == 1.toByte() && csd.size >= 6) return csd[1].toInt() and 0xFF
        var off = 0
        // Annex-B start code (00 00 01 / 00 00 00 01)?
        if (csd[0] == 0.toByte() && csd[1] == 0.toByte()) {
            off = when {
                csd.size > 3 && csd[2] == 0.toByte() && csd[3] == 1.toByte() -> 4
                csd[2] == 1.toByte() -> 3
                else -> 0
            }
        }
        if (off == 0 && csd.size >= 5) {
            // 4-byte big-endian length prefix before the NAL unit?
            val len = ((csd[0].toInt() and 0xFF) shl 24) or
                ((csd[1].toInt() and 0xFF) shl 16) or
                ((csd[2].toInt() and 0xFF) shl 8) or (csd[3].toInt() and 0xFF)
            if (len in 2..csd.size) off = 4
        }
        if (off + 1 >= csd.size) return null
        if (csd[off].toInt() and 0x1F != 7) return null // NAL type 7 = SPS
        return csd[off + 1].toInt() and 0xFF
    }

    private fun trimRate(f: Float): String {
        // v0.15.9: near-integers print as integers (60.002 fps
        // showed as "60.00 Hz" in the field info dialog).
        val r = Math.round(f)
        return if (kotlin.math.abs(f - r) < 0.06f) r.toString() else String.format("%.2f", f)
    }

    /** The 高刷 chip: same global pref as the settings switch and
     * the MPV page's chip — on re-requests the match for the current
     * item, off hands the refresh rate back at once. */
    private fun toggleHighRefresh() {
        val on = !Prefs.frameRateMatch(this)
        Prefs.setFrameRateMatch(this, on)
        if (on) {
            frameRateKey = null // force a fresh request for this item
            maybeMatchFrameRate(currentVideoFps)
        } else {
            restoreFrameRate()
            frameRateReqText = "未启用（高刷已关）"
        }
        // v0.15.33: 高刷 is a cost-model factor — re-account live.
        exoSmartFeedforward("高刷开关变更")
        refreshChipStates()
        toast(if (on) "高刷已开（刷新率跟随片源）" else "高刷已关")
        DiagLog.log("播放", "Exo 高刷 ${if (on) "开" else "关"}")
    }

    /**
     * Kodi's signature refresh-rate following, Android-style: ask the
     * display to run at the source frame rate. This is a REQUEST —
     * the system may decline; [frameRateReqText] records exactly what
     * was asked for and is shown in the info dialog. API 31+ uses
     * Surface.setFrameRate (the compositor then picks the lowest
     * sufficient integer multiple itself); below 31 the window's
     * preferred display mode is set to the lowest same-size mode
     * whose rate is fps or an integer multiple of it.
     */
    /** v0.15.6: the panel's CURRENT physical refresh rate, shown
     * next to the frame-rate request so "已请求 24 Hz" is never
     * mistaken for the panel running at 24 (user field ask). */
    private fun panelHzSuffix(): String {
        val hz = try {
            @Suppress("DEPRECATION")
            windowManager.defaultDisplay.mode.refreshRate
        } catch (_: Exception) { 0f }
        if (hz <= 0f) return ""
        // v0.15.7: panel modes are nominal floats (120.00001f) —
        // show the clean integer, keep trimRate for true fractions.
        val rounded = Math.round(hz)
        val label = if (kotlin.math.abs(hz - rounded) < 0.06f) rounded.toString() else trimRate(hz)
        return " · 面板 $label Hz"
    }

    private fun maybeMatchFrameRate(fps: Float) {
        if (!Prefs.frameRateMatch(this)) {
            frameRateReqText = "未启用（在「我的 → 刷新率跟随片源」打开）"
            return
        }
        if (fps.isNaN() || fps <= 0f || fps > 240f) {
            frameRateReqText = "片源帧率未知，未请求"
            return
        }
        val key = "$videoUri|${trimRate(fps)}"
        if (frameRateKey == key) return
        frameRateKey = key
        if (Build.VERSION.SDK_INT >= 31) {
            val surface = (playerView.videoSurfaceView as? SurfaceView)?.holder?.surface
            if (surface != null && surface.isValid) {
                try {
                    surface.setFrameRate(fps, Surface.FRAME_RATE_COMPATIBILITY_FIXED_SOURCE)
                    frameRateReqText = "已请求 ${trimRate(fps)} Hz"
                    return
                } catch (_: Exception) {
                    // fall through to the honest failure text
                }
            }
            frameRateReqText = "请求失败（无可用 Surface）"
        } else {
            @Suppress("DEPRECATION")
            val display = windowManager.defaultDisplay
            val cur = display.mode
            val best = display.supportedModes
                .filter { it.physicalWidth == cur.physicalWidth && it.physicalHeight == cur.physicalHeight }
                .filter { m ->
                    val ratio = m.refreshRate / fps
                    m.refreshRate >= fps - 0.5f && kotlin.math.abs(ratio - kotlin.math.round(ratio)) < 0.05f
                }
                .minByOrNull { it.refreshRate }
            val attrs = window.attributes
            if (best != null) {
                attrs.preferredDisplayModeId = best.modeId
                attrs.preferredRefreshRate = best.refreshRate
                frameRateReqText = "已请求 ${trimRate(best.refreshRate)} Hz（片源 ${trimRate(fps)} fps）"
            } else {
                attrs.preferredRefreshRate = fps
                frameRateReqText = "已请求 ${trimRate(fps)} Hz"
            }
            window.attributes = attrs
        }
    }

    /** Undo any refresh-rate request when leaving the player. */
    private fun restoreFrameRate() {
        frameRateKey = null
        if (Build.VERSION.SDK_INT >= 31 && ::playerView.isInitialized) {
            val surface = (playerView.videoSurfaceView as? SurfaceView)?.holder?.surface
            if (surface != null && surface.isValid) {
                try {
                    surface.setFrameRate(0f, Surface.FRAME_RATE_COMPATIBILITY_DEFAULT)
                } catch (_: Exception) {
                }
            }
        }
        try {
            val attrs = window.attributes
            attrs.preferredRefreshRate = 0f
            attrs.preferredDisplayModeId = 0
            window.attributes = attrs
        } catch (_: Exception) {
        }
    }

    /** Per-second postplay check, driven by the stats loop. */
    private fun updatePostplayCard() {
        if (!::postplayCard.isInitialized || !::player.isInitialized) return
        // v0.14.6: master switch（我的 → 播放设置 → 片尾下一集提示，
        // default ON). Off = the card never appears; also hides a
        // card that is already up if the pref was flipped elsewhere.
        if (!Prefs.postplayPrompt(this)) {
            if (postplayShown) {
                postplayCard.visibility = View.GONE
                postplayShown = false
            }
            return
        }
        var show = false
        if (playMode != 2 && postplayDismissedFor != videoUri &&
            (player.playbackState == Player.STATE_READY || player.playbackState == Player.STATE_BUFFERING)
        ) {
            val nextIdx = player.nextMediaItemIndex
            val dur = player.duration
            if (nextIdx != C.INDEX_UNSET && dur != C.TIME_UNSET && dur > 0) {
                val remaining = dur - player.currentPosition
                if (remaining in 1..30_000) {
                    val nextUri = player.getMediaItemAt(nextIdx).mediaId
                    val nextTitle = playlist.firstOrNull { it.uri == nextUri }?.title
                        ?: "第 ${nextIdx + 1} 条"
                    postplayTitle.text = "下一集：$nextTitle"
                    postplaySub.text = "${(remaining + 999) / 1000} 秒后自动播放 · 点按立即播放"
                    show = true
                }
            }
        }
        if (show && !postplayShown) {
            postplayCard.visibility = View.VISIBLE
            postplayShown = true
        } else if (!show && postplayShown) {
            postplayCard.visibility = View.GONE
            postplayShown = false
        }
    }

    private fun jumpToNextFromPostplay() {
        if (!::player.isInitialized) return
        val idx = player.nextMediaItemIndex
        if (idx == C.INDEX_UNSET) return
        postplayCard.visibility = View.GONE
        postplayShown = false
        player.seekToDefaultPosition(idx)
        player.play()
    }

    private fun fmtBitrate(b: Int): String = when {
        b <= 0 -> "—"
        b >= 1_000_000 -> String.format("%.1f Mbps", b / 1_000_000.0)
        else -> "${b / 1000} kbps"
    }

    /**
     * v0.14.6: the video bitrate as displayed — the HUD media row
     * and the info dialog both read through here so they can never
     * disagree. The track's nominal bitrate wins when the container
     * carries one; when it does not (the user's Iwara files carry
     * none, so the row used to show 「—」 forever), derive the
     * file's average bitrate from the scanned size ÷ duration and
     * label it 約 — an honest estimate, never dressed up as a
     * container value. 「—」 only when neither source exists.
     */
    /** v1.13: numeric form of [videoBitrateText]'s sources (0 = unknown). */
    private fun videoBitrateBps(vf: Format?): Int {
        if (vf != null && vf.bitrate > 0) return vf.bitrate
        if (!::player.isInitialized) return 0
        val size = playlist.getOrNull(player.currentMediaItemIndex)?.sizeBytes
            ?: playlist.getOrNull(epIndex)?.sizeBytes ?: 0L
        val durMs = player.duration
        if (size > 0 && durMs != C.TIME_UNSET && durMs > 0) {
            return (size * 8_000.0 / durMs).roundToInt().coerceAtLeast(0)
        }
        return 0
    }

    private fun videoBitrateText(vf: Format?): String {
        if (vf != null && vf.bitrate > 0) return fmtBitrate(vf.bitrate)
        val bps = videoBitrateBps(vf)
        return if (bps > 0) "约 " + fmtBitrate(bps) else "—"
    }

    /** Friendly channel-layout name for Format.channelCount. */
    private fun channelLayoutText(count: Int): String = when (count) {
        1 -> "单声道（1 声道）"
        2 -> "立体声（2 声道）"
        3 -> "2.1（3 声道）"
        6 -> "5.1（6 声道）"
        7 -> "6.1（7 声道）"
        8 -> "7.1（8 声道）"
        else -> if (count > 0) "$count 声道" else "—"
    }

    private fun refreshInfoText() {
        val tv = infoTextView ?: return
        if (!::player.isInitialized) return
        val snap = latestSnap
        val sb = StringBuilder()
        sb.append("标题：").append(videoTitle.ifBlank { "（无标题）" }).append('\n')
        sb.append("来源：").append(sourceLine()).append('\n')
        sb.append("刷新率：").append(frameRateReqText).append(panelHzSuffix()).append('\n')
        val vf = player.videoFormat
        if (vf != null) {
            sb.append("分辨率：${vf.width}×${vf.height}")
            if (vf.frameRate > 0) sb.append(String.format(" · %.1f fps", vf.frameRate))
            sb.append('\n')
            sb.append("视频编码：").append(vf.sampleMimeType ?: "—")
            vf.codecs?.let { sb.append("（$it）") }
            sb.append(" · 码率 ").append(videoBitrateText(vf)).append('\n')
        } else {
            sb.append("分辨率：—（尚未就绪）\n")
        }
        val af = player.audioFormat
        if (af != null) {
            sb.append("音频编码：").append(af.sampleMimeType ?: "—")
            af.codecs?.let { sb.append("（$it）") }
            if (af.channelCount > 0) sb.append(" · ${af.channelCount} 声道")
            if (af.sampleRate > 0) sb.append(" · ${af.sampleRate} Hz")
            sb.append(" · 码率 ").append(fmtBitrate(af.bitrate)).append('\n')
            // v0.12.3: dedicated channel row — layout name, not just a
            // raw count, so stereo vs. 5.1 vs. mono is checkable at a
            // glance (raw numbers made users guess).
            sb.append("音频声道：").append(channelLayoutText(af.channelCount))
            if (af.sampleRate > 0) sb.append(" · 采样率 ${af.sampleRate} Hz")
            sb.append('\n')
        }
        val dur = player.duration
        sb.append("时长：").append(if (dur > 0) fmtTime(dur) else "—").append('\n')
        sb.append("解码器：当前档位 ${DECODER_LABELS[decoderMode]} · 视频 ${videoDecoderName ?: "…"} · 音频 ${audioDecoderName ?: "…"}")
        sb.append("\n色彩：").append(HdrInfo.describe(vf))
        sb.append("\n").append(tunnelText())
            .append("（隧道需音视频同走系统解码，任一走 FFmpeg 即自动关；为低功耗/音画同步优化，不改画质）")
        sb.append("\n\n—— 网络 ——\n")
        if (isNetworkItem()) {
            val cur = netRateSmooth
            val avg = if (playTimeMs > 0) sessionRxBytes * 1000 / playTimeMs else null
            sb.append("当前速率：${formatRate(cur)}（${formatMbps(cur)}，近 3 秒平均）\n")
            sb.append("本次平均：${formatRate(avg)}（${formatMbps(avg)}）")
        } else {
            sb.append("本地播放（不计流量）")
        }
        // v0.14.2: everything from the GPU lines down is rendered
        // BELOW the per-core grid (sbB -> infoTextViewBottom).
        val sbB = StringBuilder()
        sb.append("\n\n—— 性能 ——\n")
        if (snap == null) {
            sb.append("采样中…")
        } else {
            // v0.14.2: provenance is per-field now — the source line
            // distinguishes full root truth from a partial batch.
            val srcText = when {
                !snap.rootBacked -> "应用直读（受限项已标注）"
                snap.cpuRootBacked && snap.gpuRootBacked && snap.thermalsRootBacked ->
                    "Root 通道 √"
                else -> "Root 通道（部分 √，其余为应用直读/估算）"
            }
            sb.append("数据来源：").append(srcText).append('\n')
            // v0.14.2 Frozen-style CPU section: the title row IS the
            // summary （整机占用 + 主温度）; the per-core detail is
            // the cell grid between the two text blocks (the old
            // "cpu0 0.60 cpu1 0.60 …" one-liner is gone).
            sb.append("CPU 占用：本应用 ${snap.appCpuPct?.let { "$it%" } ?: "—"} · ${cpuTotalText(snap)} · 主温度 ${mainTempText(snap)}\n")
            if (snap.cpuTotalPct == null && snap.cpuTotalBlocked) {
                sb.append("（整机占用：/proc/stat 被系统限制读取")
                if (snap.cpuFreqEstPct != null) sb.append("，上方为频率估算（cpustats 法）")
                sb.append("）\n")
            }
            sbB.append("GPU 频率：").append(
                snap.gpuFreqDisplayMhz?.let {
                    "$it MHz" + if (snap.gpuFreqDisplayTarget) "（定档）" else ""
                } ?: "不可读"
            ).append('\n')
            if (snap.gpuLoadPct != null) {
                sbB.append("GPU 占用：${snap.gpuLoadPct}%（节点 ${snap.gpuLoadNode}）\n")
            } else {
                sbB.append("GPU 占用：系统限制不可读（vtools 节点表 + 联发科 GED + Mali 平台节点 + devfreq load 全表已试）\n")
                sbB.append("替代指标：帧率 ${fpsText()} · 累计丢帧 $droppedFrames 帧（实测）\n")
            }
            sbB.append(DeviceProfile.uiSummary(this@PlayerActivity)).append('\n')
            sbB.append(thermalText(snap))
            snap.battery?.let { b ->
                sbB.append("\n电池：${b.levelPct}%")
                b.currentMa?.let { sbB.append(" · 电流 $it mA") }
                sbB.append(if (b.charging) " · 充电中" else " · 放电中")
            }
        }
        sbB.append("\n\n—— 本次播放功耗 ——\n")
        sbB.append("播放时长：").append(fmtTime(playTimeMs)).append('\n')
        val curLevel = snap?.battery?.levelPct
        sbB.append("电量：起始 ${if (sessionStartLevel >= 0) "$sessionStartLevel%" else "—"} → 当前 ${curLevel?.let { "$it%" } ?: "—"}\n")
        // v0.14.2: the same per-item power row the HUD carries.
        sbB.append("本条目耗电：").append(powerRowText(curLevel)).append('\n')
        val avgMa = if (currentSamples > 0) currentSumMa / currentSamples else null
        if (avgMa != null) {
            sbB.append("平均电流：$avgMa mA")
            if (lastVoltageMv > 0) {
                val w = avgMa / 1000.0 * (lastVoltageMv / 1000.0)
                sbB.append(String.format(" · 平均功率约 %.1f W", w))
            }
            sbB.append('\n')
            sbB.append(String.format("已耗电：约 %.0f mAh（电流积分估算）", integratedMah))
        } else {
            val cap = perf.batteryCapacityMah()
            val delta = if (sessionStartLevel >= 0 && curLevel != null) sessionStartLevel - curLevel else null
            if (cap != null && delta != null && delta > 0) {
                sbB.append(String.format("已耗电：约 %.0f mAh（电量差 %d%% × 容量 %.0f mAh 估算；电流接口无数据）", delta / 100.0 * cap, delta, cap))
            } else {
                sbB.append("已耗电：估算不可用（电流接口无数据）")
                if (delta != null) sbB.append(" · 期间电量变化 $delta%")
            }
        }
        sbB.append("\n（整机功耗估算，含屏幕与系统，非仅本应用）")
        tv.text = sb.toString()
        infoTextViewBottom?.text = sbB.toString()
        refreshCoreGrid(snap)
    }

    // ---------- v0.9: picture-in-picture ----------

    private fun enterPip() {
        if (Prefs.isTv) return // TV: no PiP state machine (F17)
        if (!::player.isInitialized) return
        try {
            val vf = player.videoFormat
            val ratio = if (vf != null && vf.width > 0 && vf.height > 0) {
                val r = vf.width.toFloat() / vf.height
                when {
                    r > 2.39f -> Rational(239, 100)
                    r < 0.42f -> Rational(42, 100)
                    else -> Rational(vf.width, vf.height)
                }
            } else {
                Rational(16, 9)
            }
            enterPictureInPictureMode(
                PictureInPictureParams.Builder().setAspectRatio(ratio).build()
            )
        } catch (_: Exception) {
            toast("当前设备不支持画中画")
        }
    }

    override fun onPictureInPictureModeChanged(isInPictureInPictureMode: Boolean) {
        super.onPictureInPictureModeChanged(isInPictureInPictureMode)
        inPip = isInPictureInPictureMode
        if (isInPictureInPictureMode) {
            // PiP shows video only: every overlay goes away.
            if (::topBar.isInitialized) topBar.visibility = View.GONE
            if (::gestureHint.isInitialized) gestureHint.visibility = View.GONE
            if (::hudBox.isInitialized) hudBox.visibility = View.GONE
            if (::bottomZone.isInitialized) bottomZone.visibility = View.GONE
            if (::centerFlash.isInitialized) centerFlash.visibility = View.GONE
            if (::unlockBtn.isInitialized) unlockBtn.visibility = View.GONE
            hideLoading()
        } else {
            setChipsVisible(chipsWantedVisible)
            if (::unlockBtn.isInitialized) {
                unlockBtn.visibility = if (controlsLocked) View.VISIBLE else View.GONE
            }
            updateHudVisibility()
        }
    }

    override fun onUserLeaveHint() {
        super.onUserLeaveHint()
        // v0.14 auto-PiP: only while actually playing, only with both
        // the master PiP switch and the auto-PiP switch on, and never
        // when background-play mode owns the leave-behaviour. Back-key
        // exits never reach this callback, so closing stays closing.
        // PiP is a pure form change: no destroy path runs, progress
        // saving and episode transitions are untouched.
        if (!Prefs.isTv && Prefs.pipEnabled(this) && Prefs.autoPipEnabled(this) &&
            ::player.isInitialized && player.isPlaying && !inPip && !bgPlayOn
        ) {
            enterPip()
        }
    }

    // ---------- v0.9: background play ----------

    private fun toggleBackgroundPlay() {
        if (Prefs.isTv) { toast("TV 版不支持后台播放"); return }
        bgPlayOn = !bgPlayOn
        if (bgPlayOn) {
            requestNotificationPermission(this)
            BackgroundPlayService.start(this, videoTitle)
            bgServiceStarted = true
            toast("后台播放已开：切到别的 App 也会继续播，点通知可回到播放页")
        } else {
            BackgroundPlayService.stop(this)
            bgServiceStarted = false
            toast("后台播放已关")
        }
        refreshChipStates()
    }

    // ---------- v0.9: performance HUD / stats loop ----------

    private fun statusLine(): TextView {
        val tv = TextView(this)
        tv.setTextColor(0xD9FFFFFF.toInt())
        tv.textSize = 11f
        tv.setPadding(dp(10), dp(5), dp(10), dp(5))
        val bg = GradientDrawable()
        bg.shape = GradientDrawable.RECTANGLE
        bg.cornerRadius = dp(12).toFloat() // v0.10/G: small overlays share the 12dp tier
        bg.setColor(0x66000000)
        tv.background = bg
        tv.isClickable = false
        tv.isFocusable = false
        tv.visibility = View.GONE
        return tv
    }

    /**
     * v0.14: drag handling for the floating performance window. The
     * window consumes its own touches (returns true), so a drag never
     * reaches the gesture layer underneath (no brightness / volume /
     * scrub accidents). The position is clamped to the screen on
     * every move and persisted on release — it survives rotation
     * (re-clamped against the new bounds on the next drag/sample).
     */
    private fun installHudDrag() {
        var downRawX = 0f
        var downRawY = 0f
        var startTX = 0f
        var startTY = 0f
        hudBox.setOnTouchListener { v, e ->
            when (e.actionMasked) {
                android.view.MotionEvent.ACTION_DOWN -> {
                    downRawX = e.rawX
                    downRawY = e.rawY
                    startTX = v.translationX
                    startTY = v.translationY
                    true
                }
                android.view.MotionEvent.ACTION_MOVE -> {
                    val maxX = (playerView.width - dp(14) - v.width).coerceAtLeast(0).toFloat()
                    val maxY = (playerView.height - dp(14) - v.height).coerceAtLeast(0).toFloat()
                    v.translationX = (startTX + e.rawX - downRawX)
                        .coerceIn(-dp(14).toFloat(), maxX)
                    // v0.16.6: same top-bar clearance floor as
                    // updateHudVisibility — a drag may not park the
                    // panel over the title/status lines.
                    // v0.16.8: clampHudY, not coerceIn — maxY can
                    // dip below the 62dp floor mid-layout (empty
                    // range crash, field report 2026-12-10).
                    v.translationY = clampHudY(
                        startTY + e.rawY - downRawY, dp(62).toFloat(), maxY
                    )
                    true
                }
                android.view.MotionEvent.ACTION_UP, android.view.MotionEvent.ACTION_CANCEL -> {
                    Prefs.setHudPos(this, v.translationX, v.translationY)
                    true
                }
                else -> false
            }
        }
    }

    private fun updateHudVisibility() {
        if (!::hudBox.isInitialized) return
        if (inPip) {
            hudBox.visibility = View.GONE
            return
        }
        // v0.16.6: a modal sheet is up — the HUD stays down.
        if (modalHold > 0) {
            hudBox.visibility = View.GONE
            return
        }
        // A position restored from Prefs can fall off-screen after a
        // rotation (portrait <-> landscape bounds differ) — clamp it
        // back into view (the stats loop calls this every second).
        if (hudBox.width > 0 && ::playerView.isInitialized && playerView.width > 0) {
            val maxX = (playerView.width - dp(14) - hudBox.width).coerceAtLeast(0).toFloat()
            val maxY = (playerView.height - dp(14) - hudBox.height).coerceAtLeast(0).toFloat()
            hudBox.translationX = hudBox.translationX.coerceIn(-dp(14).toFloat(), maxX)
            // v0.16.6: top-bar clearance floor — the panel's top edge
            // (topMargin 14 + translation) may not rise into the
            // title + status-line zone (~76dp), the overlap the user
            // screenshotted on 2026-12-10. Applies to positions
            // restored from Prefs as well as fresh drags.
            // v0.16.8: clampHudY — coerceIn threw on the empty
            // range when maxY hit 0 during rotation (field crash).
            hudBox.translationY = clampHudY(hudBox.translationY, dp(62).toFloat(), maxY)
        }
        if (::fpsWindow.isInitialized) fpsWindow.applyVisibility()
        // v0.14.3: the perf surface is the whole panel now.
        hudPanel.visibility = if (perfHudOn) View.VISIBLE else View.GONE
        netText.visibility =
            if (!perfHudOn && Prefs.showNetSpeed(this)) View.VISIBLE else View.GONE
        hudBox.visibility =
            if (hudPanel.visibility == View.VISIBLE || netText.visibility == View.VISIBLE)
                View.VISIBLE else View.GONE
    }

    private fun togglePerfHud() {
        perfHudOn = !perfHudOn
        // v0.14: first HUD use is one of only two moments allowed to
        // trigger the root probe (the su grant prompt) — never at
        // launch, never from background sampling.
        if (perfHudOn) RootReader.maybeProbe(this)
        updateHudVisibility()
        refreshChipStates()
        toast(if (perfHudOn) "性能显示已开" else "性能显示已关")
    }

    /** v0.16.3: the standalone frame-rate window's toggle (「更多」
     * grid). No root probe here — the fps figure is the renderer's
     * own frame counter, no system nodes involved. */
    private fun toggleFpsWindow() {
        if (!::fpsWindow.isInitialized) return
        fpsWindow.toggle()
        fpsHudOn = fpsWindow.on
        if (fpsHudOn) fpsWindow.tick()
        refreshChipStates()
        toast(if (fpsHudOn) "帧率显示已开" else "帧率显示已关")
    }

    private fun updateFps() {
        val now = SystemClock.elapsedRealtime()
        if (lastFpsTimeMs > 0) {
            val dt = (now - lastFpsTimeMs) / 1000.0
            if (dt > 0) {
                val metaRate = (metaFrames - lastMetaFrames) / dt
                val anaRate = (renderedFrames - lastFpsRendered) / dt
                // Whichever source produces frames first wins (metadata
                // listener is per-frame and live; the analytics offset
                // event only flushes at renderer stop in Media3 1.2).
                val live = when {
                    metaRate > 0 -> metaRate
                    anaRate > 0 -> anaRate
                    else -> null
                }
                if (live != null) fpsValue = live
                else if (::player.isInitialized && player.isPlaying) fpsValue = null
                // Paused: both counters legitimately stop — keep last value.
            }
        }
        lastMetaFrames = metaFrames
        lastFpsRendered = renderedFrames
        lastFpsTimeMs = now
    }

    /** v0.14.5: the HUD's media row, directly under the decoder
     * line — 「分辨率 · 帧率 · 码率」 from the SAME sources the
     * info dialog reads, so the two surfaces never disagree:
     * resolution and nominal bitrate from player.videoFormat
     * (bitrate via the dialog's fmtBitrate), frame rate from the
     * live per-frame metadata counter (updateFps / fpsValue)
     * first, the track's nominal frameRate only as fallback.
     * A field with no readable source shows 「—」, never a
     * fabricated value, and the row itself never disappears. */
    private fun hudMediaInfoText(): String {
        val vf = if (::player.isInitialized) player.videoFormat else null
        val res = if (vf != null && vf.width > 0 && vf.height > 0)
            "${vf.width}×${vf.height}" else "—"
        val fps = when {
            fpsValue != null && fpsValue!! > 0 ->
                String.format("%.0f fps", fpsValue)
            vf != null && vf.frameRate > 0f -> "${trimRate(vf.frameRate)} fps"
            else -> "—"
        }
        val br = videoBitrateText(vf)
        return "$res · $fps · $br"
    }

    /** Frame-rate text for the GPU fallback line: live measurement first,
     * the stream's nominal rate — clearly labelled 标称 — as last resort. */
    private fun fpsText(): String {
        fpsValue?.let { if (it > 0) return String.format("实测 %.0f fps", it) }
        val nominal = if (::player.isInitialized) player.videoFormat?.frameRate ?: -1f else -1f
        return if (nominal > 0f) String.format("标称 %.0f fps", nominal) else "— fps"
    }

    /** Whole-device CPU label with its calibre: /proc/stat figure when it
     * exists （真值）, the cpustats-style frequency estimate (labelled
     * 估算） when /proc/stat is unavailable, a dash otherwise. */
    private fun cpuTotalText(snap: PerfSampler.Snap): String = when {
        snap.cpuTotalPct != null && snap.cpuRootBacked -> "整机 √ ${snap.cpuTotalPct}%"
        snap.cpuTotalPct != null -> "整机 ${snap.cpuTotalPct}%"
        snap.cpuFreqEstPct != null -> "整机(估算) ${snap.cpuFreqEstPct}%"
        else -> "整机 —"
    }

    /** Temperature line for the info dialog — same sweep as the HUD,
     * plus battery level/current context lives in the power section. */
    private fun thermalText(snap: PerfSampler.Snap): String {
        val parts = mutableListOf<String>()
        for (cls in listOf("SoC", "CPU", "GPU", "外壳")) {
            snap.thermals[cls]?.let { parts += "$cls ${String.format("%.1f", it)}℃" }
        }
        snap.battery?.tempC?.let { parts += "电池 ${String.format("%.1f", it)}℃" }
        if (parts.isEmpty()) return "温度：无可读传感器"
        val base = "温度：" + parts.joinToString(" · ")
        // v0.14.2: per-field provenance — say so when the zone
        // values (not just the battery floor) came via root.
        return if (snap.thermalsRootBacked && snap.thermals.isNotEmpty()) "$base（Root √）" else base
    }

    /** F/2: 3-sample sliding mean for every displayed net rate, so an SMB
     * prefetch pause no longer flashes a misleading instantaneous 0 B/s.
     * v0.15.29 fix: also repaint the standalone net-speed line here —
     * it used to be repainted only in the sampler's else-branch, so
     * with the HUD off but the full sampler running for another
     * reason (info panel / SR / smart), the visible line froze. */
    private fun pushNetRate(raw: Long?) {
        if (raw == null) return
        netRateWindow.addLast(raw)
        while (netRateWindow.size > 3) netRateWindow.removeFirst()
        netRateSmooth = netRateWindow.sum() / netRateWindow.size
        if (::netText.isInitialized && !perfHudOn && Prefs.showNetSpeed(this)) {
            netText.text = if (isNetworkItem()) "⬇ ${formatRate(netRateSmooth)}" else "本地播放"
        }
    }

    /**
     * The floating window's fields (v0.14 table, Frozen layout since
     * v0.14.3): decoder line; CPU title row （整机 load with calibre +
     * main temp, live watts at the right); per-core strip (cpuN /
     * MHz / %); GPU group （频率 + 占用）; then 温度， 网速 and 耗电
     * one line each. A field with no readable source shows an honest
     * label or is omitted — never a fabricated number. Sources are
     * unchanged since v0.14 (cpufreq nodes, /proc/self/stat,
     * /proc/stat via root or direct else the labelled cpustats 估算，
     * PerfSampler's GPU sweep, thermal zones, UID TrafficStats) —
     * v0.14.3 touched only how they are laid out, and enlarged the
     * panel because the user opens it precisely to watch it.
     */
    /** v0.14.3: live whole-device power for the HUD title row's
     * right side — same current source as the power accounting
     * (BatteryManager current × voltage). Null when either reading
     * is unavailable; the title row then simply shows no watts
     * (Frozen shows its W the same always-there way, but we never
     * fabricate one). */
    private fun livePowerText(snap: PerfSampler.Snap): String? {
        val b = snap.battery ?: return null
        val ma = b.currentMa ?: return null
        val mv = b.voltageMv ?: return null
        if (ma <= 0 || mv <= 0) return null
        return String.format("约 %.2f W", ma / 1000.0 * (mv / 1000.0))
    }

    /** v0.14.3: per-core MHz as an integer, Frozen-style (800MHz,
     * 1200MHz) — no GHz decimals anywhere in the perf surfaces. */
    // v0.15.20: compact core-frequency text. The per-core
    // columns are only a few characters wide on 8+-core devices;
    // "1478MHz" used to wrap mid-word ("1478" / "MHz", "729M" /
    // "Hz" — field photo from the SD845 LG). GHz with one decimal
    // at >= 1000 MHz ("1.5G"), plain "729M" below, always <= 4
    // glyphs, and the cells are single-line now as a second lock.
    private fun coreMhzText(khz: Long?): String =
        khz?.let {
            val mhz = it / 1000
            if (mhz >= 1000) String.format("%.1fG", mhz / 1000.0) else "${mhz}M"
        } ?: "—"

    /** Build (or reuse) the HUD's per-core columns: one narrow
     * vertical stack per core — cpuN / MHz / busy % — laid out as a
     * single horizontal strip, Frozen-style. Columns are cached by
     * core count and updated in place; the row rebuilds only when
     * the core count changes (never on a phone). */
    private fun updateHudCores(snap: PerfSampler.Snap) {
        val coreIdx = snap.coreGroups.flatten().ifEmpty { snap.freqsKhz.indices.toList() }
        if (coreIdx.isEmpty()) {
            hudCoreRow.visibility = View.GONE
            return
        }
        hudCoreRow.visibility = View.VISIBLE
        if (hudCoreCells.size != coreIdx.size) {
            hudCoreRow.removeAllViews()
            hudCoreCells = coreIdx.map {
                val name = TextView(this).apply {
                    setTextColor(0xFF9AA3AF.toInt()); textSize = 9.5f
                    isSingleLine = true; gravity = Gravity.CENTER; isClickable = false; isFocusable = false
                }
                val mhz = TextView(this).apply {
                    setTextColor(Color.WHITE); textSize = 12f
                    setTypeface(typeface, android.graphics.Typeface.BOLD)
                    isSingleLine = true; gravity = Gravity.CENTER; isClickable = false; isFocusable = false
                }
                val pct = TextView(this).apply {
                    setTextColor(0xD9FFFFFF.toInt()); textSize = 11f
                    isSingleLine = true; gravity = Gravity.CENTER; isClickable = false; isFocusable = false
                }
                val col = LinearLayout(this).apply {
                    orientation = LinearLayout.VERTICAL
                    gravity = Gravity.CENTER_HORIZONTAL
                    // v0.15.26: breathing room so neighbouring columns
                    // stop reading as one continuous number string.
                    setPadding(dp(2), 0, dp(2), 0)
                    addView(name); addView(mhz); addView(pct)
                }
                hudCoreRow.addView(col, LinearLayout.LayoutParams(
                    0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f
                ))
                Triple(name, mhz, pct)
            }
        }
        coreIdx.forEachIndexed { pos, ci ->
            val (name, mhz, pct) = hudCoreCells[pos]
            name.text = "cpu$ci"
            mhz.text = coreMhzText(snap.freqsKhz.getOrNull(ci))
            pct.text = snap.corePcts.getOrNull(ci)?.let { "$it%" } ?: "—"
        }
    }

    private fun updateHudText(snap: PerfSampler.Snap) {
        // v0.14.1: decoder state rides the HUD's FIRST line — the
        // top status line fades away with the control layer, the
        // HUD is the always-on surface. Same sources as the status
        // line (effectiveDecoderMode / hi10pSoft / videoDecoderName).
        val effMode = effectiveDecoderMode()
        val decLabel = when {
            hi10pSoft -> "软件（Hi10P 软解）"
            effMode != decoderMode -> "${DECODER_LABELS[effMode]}（${DECODER_LABELS[decoderMode]} 降级）"
            else -> DECODER_LABELS[effMode]
        }
        val decName = videoDecoderName?.takeIf { it.isNotBlank() }?.take(22) ?: "…"
        hudText.text = "解码 $decLabel · $decName"
        hudMediaText.text = hudMediaInfoText()
        // v0.14.3: CPU title row (Frozen layout) — whole-device load
        // with its calibre + the main temperature; live watts ride
        // the right side when the current interface yields a reading.
        // (The old "CPU 频率 最高 x.xx GHz" and "CPU 占用 本应用…"
        // single lines are gone; per-app load lives on in the info
        // dialog's title row.)
        val totalPart = when {
            snap.cpuTotalPct != null && snap.cpuRootBacked -> "整机 √ ${snap.cpuTotalPct}%"
            snap.cpuTotalPct != null -> "整机 ${snap.cpuTotalPct}%"
            snap.cpuFreqEstPct != null -> "整机（估算）${snap.cpuFreqEstPct}%"
            else -> "整机 —"
        }
        val mainTemp = mainTempText(snap)
        hudTitleText.text = if (mainTemp != "—") "$totalPart · $mainTemp" else totalPart
        val watts = livePowerText(snap)
        hudPowerText.text = watts ?: ""
        hudPowerText.visibility = if (watts != null) View.VISIBLE else View.GONE
        updateHudCores(snap)
        // Body lines keep their v0.14 calibre and order: GPU group,
        // 温度， 网速 (opt-in), 耗电.
        val sb = StringBuilder()
        sb.append("GPU 频率 ").append(
            snap.gpuFreqDisplayMhz?.let {
                "$it MHz" + when {
                    snap.gpuFreqDisplayTarget -> "（定档）"
                    snap.gpuFreqVerified -> " √"
                    else -> ""
                }
            } ?: "不可读"
        )
        sb.append("\nGPU 占用 ").append(
            snap.gpuLoadPct?.let { "$it%" + if (snap.gpuLoadVerified) " √" else "" } ?: "系统限制不可读"
        )
        val temps = mutableListOf<String>()
        for (cls in listOf("SoC", "CPU", "GPU", "外壳")) {
            snap.thermals[cls]?.let { temps += "$cls ${String.format("%.1f", it)}℃" }
        }
        snap.battery?.tempC?.let { temps += "电池 ${String.format("%.1f", it)}℃" }
        if (temps.isNotEmpty()) {
            sb.append("\n温度 ").append(temps.joinToString(" · "))
        }
        if (Prefs.showNetSpeed(this)) {
            sb.append("\n网速 ").append(
                if (isNetworkItem()) formatRate(netRateSmooth) else "本地播放"
            )
        }
        // v0.14.2: power row — this item's consumption so far
        // (whole-device current integration; see powerRowText).
        sb.append("\n耗电 ").append(powerRowText(snap.battery?.levelPct))
        hudBodyText.text = sb.toString()
        // v0.15.19: updateHudVisibility's clamp ran with LAST
        // tick's height; re-clamp once THIS text has laid out so
        // a grown panel can never push its last row off-screen
        // (the LG clipped power-row photo).
        hudBox.post { updateHudVisibility() }
    }

    /** v0.14.2: restart the per-item power row's accounting. */
    private fun resetItemPower() {
        itemPowerMah = 0.0
        itemPowerSamples = 0
        itemPowerLastMs = 0L
        itemStartLevel = perf.battery()?.levelPct ?: -1
    }

    /**
     * v0.14.2: the power row shared by the HUD and the info dialog
     * — 「已耗 XX mAh · 约 x.x%」 for the CURRENT item, whole-device
     * calibre (same current integration as the session accounting).
     * The percent is integrated mAh ÷ design capacity (PowerProfile
     * via PerfSampler); when the design capacity is unavailable it
     * falls back to the battery-level delta since this item started
     * and SAYS so （电量格差）. When the current interface yields
     * nothing at all the row says 不可读 — never a fabricated mAh.
     */
    private fun powerRowText(curLevel: Int?): String {
        // v0.14.10 (user request): remaining battery level rides this row —
        // BATTERY_PROPERTY_CAPACITY stays readable even when the current
        // interface yields nothing on this MTK build.
        val remain = if (curLevel != null && curLevel >= 0) " · 剩余电量 ${curLevel}%" else ""
        if (itemPowerSamples == 0) return "不可读（电流接口无数据）" + remain
        val cap = perf.batteryCapacityMah()
        val pct = when {
            cap != null && cap > 0 ->
                String.format("约 %.1f%%", itemPowerMah / cap * 100.0)
            itemStartLevel >= 0 && curLevel != null ->
                "约 ${(itemStartLevel - curLevel).coerceAtLeast(0)}%（电量格差）"
            else -> "约 —%"
        }
        return String.format("已耗 %.0f mAh · %s", itemPowerMah, pct) + remain
    }

    /** Integrate whole-device power while playing: play time, UID traffic,
     * and a battery-current sample every 5 s for the session average. */
    private fun samplePower() {
        val b = perf.battery() ?: return
        if (sessionStartLevel < 0) sessionStartLevel = b.levelPct
        b.voltageMv?.let { if (it > 0) lastVoltageMv = it }
        val ma = b.currentMa
        if (ma == null || ma <= 0) {
            // v0.14.2: break the per-item integrator's dt chain so a
            // current-less stretch is never integrated over later.
            itemPowerLastMs = 0L
            return
        }
        currentSumMa += ma
        currentSamples++
        integratedMah += ma * (5.0 / 3600.0)
        // v0.14.2: the per-item row integrates over the REAL elapsed
        // time between current samples (capped so a long pause with
        // a stale timestamp can't dump phantom mAh on resume).
        val nowMs = SystemClock.elapsedRealtime()
        if (itemPowerLastMs > 0) {
            val dtH = (nowMs - itemPowerLastMs) / 3_600_000.0
            if (dtH > 0 && dtH <= 0.05) itemPowerMah += ma * dtH
        }
        itemPowerLastMs = nowMs
        itemPowerSamples++
    }

    private fun checkLowBattery() {
        if (!Prefs.lowBatteryAlert(this)) return
        if (!::player.isInitialized || !player.isPlaying) return
        val b = perf.battery() ?: return
        if (b.charging) {
            alerted20 = false
            alerted10 = false
            return
        }
        if (b.levelPct <= 10 && !alerted10) {
            alerted10 = true
            alerted20 = true
            showHint("电量仅剩 ${b.levelPct}%，注意充电", sticky = false)
            toast("电量低：${b.levelPct}%")
        } else if (b.levelPct <= 20 && !alerted20) {
            alerted20 = true
            showHint("电量 ${b.levelPct}%，已不多了", sticky = false)
            toast("电量提醒：${b.levelPct}%")
        }
    }

    /** v0.15.33: Exo decode cost for the smart scheduler, in the
     * same "MHz needed at 1080p60" units as the MPV page's chain
     * table. Exo has no shader chain and no interpolation: GPU
     * demand is decode output + composition. Hardware modes decode
     * on the VPU but every frame still crosses the GPU compositor;
     * software modes decode on the CPU, so their GPU cost is
     * composition only (lower) — their bottleneck is the CPU,
     * which a GPU-clock arbiter cannot help and does not pretend
     * to. The mode actually in force comes from
     * effectiveDecoderMode() (Hi10P forcing included). */
    private fun exoDecodeCostMhz(): Long = when (effectiveDecoderMode()) {
        0 -> 460L    // 硬件+
        1 -> 430L    // 硬件
        2 -> 300L    // 软件+ (CPU decode; GPU composition only)
        else -> 280L // 软件
    }

    /** v0.15.33 feedforward — the MPV page's 开播算账 with the Exo
     * cost model: decode cost × source pixels × fps, ×1.3 while
     * 高刷 following is on (the panel then re-composites above the
     * source cadence), ×1.25 headroom. Estimates are allowed to be
     * rough: exoSmartAdjust corrects them live. */
    private fun exoSmartFeedforward(reason: String) {
        exoSmartOn = GpuBoost.smartActive() && Prefs.gpuBoost(this) && !benchActive
        if (!exoSmartOn) return
        if (!::player.isInitialized) return
        val vf = player.videoFormat
        val w = vf?.width ?: 0
        val h = vf?.height ?: 0
        val srcScale = if (w > 0 && h > 0)
            (w.toDouble() * h / 2_073_600.0).coerceIn(0.15, 4.0) else 1.0
        val fps = currentVideoFps.toDouble()
        val fpsScale = if (fps > 1.0) (fps / 60.0).coerceIn(0.4, 2.0) else 1.0
        val needMhz = (exoDecodeCostMhz() * srcScale * fpsScale *
            (if (Prefs.frameRateMatch(this)) 1.3 else 1.0) * 1.25).toLong()
        // v0.15.34: dispatch in kHz space — GpuBoost maps it
        // onto the MTK OPP ladder or the QC kgsl ladder,
        // whichever executor engaged.
        GpuBoost.setSmartTargetKhz(needMhz * 1000L, "Exo $reason：需求约 ${needMhz}MHz")
    }

    private fun resetExoSmartWindows() {
        exoSmartLastChangeMs = 0L
        exoSmartCalmWindows = 0
        exoSmartDropWindows = 0
        exoSmartDropLastCount = -1L
        exoSmartDropLastMs = 0L
        exoSmartPausedFloor = false
        exoSmartAccounted = false
    }

    /** v0.15.33 feedback trim, fed by the 1 s stats loop next to
     * the HUD update — the MPV arbiter's discipline verbatim: PPM
     * ceiling treated as the ladder's real top, pause floor,
     * 5 s drop windows, dwell-gated steps (up ≥4 s, down ≥10 s
     * after 3 calm windows). The one structural difference: no
     * shed branch — MPV sheds interpolation when the clock can't
     * help; Exo's only quality rung is the decode mode, which is
     * the user's setting (the error watchdog owns stepping it),
     * so a saturated GPU at the ceiling simply rides out. */
    private fun exoSmartAdjust(snap: PerfSampler.Snap) {
        if (!exoSmartOn || benchActive || !exoSmartAccounted) return
        if (!::player.isInitialized) return
        val now = SystemClock.elapsedRealtime()
        val ceil = snap.ppmCeilingIdx
        if (ceil != null) {
            val cur = GpuBoost.smartTargetIdx()
            if (cur in 0 until ceil) {
                GpuBoost.setSmartTarget(ceil, "Exo PPM 天花板收紧到 idx $ceil，跟随")
                exoSmartLastChangeMs = now
            }
        }
        if (!player.isPlaying) {
            if (!exoSmartPausedFloor) {
                exoSmartPausedFloor = true
                GpuBoost.setSmartTargetKhz(300_000L, "Exo 暂停落底")
            }
            exoSmartDropLastCount = droppedFrames
            exoSmartDropLastMs = now
            return
        }
        if (exoSmartPausedFloor) {
            exoSmartPausedFloor = false
            exoSmartFeedforward("恢复播放重算")
            exoSmartDropLastCount = droppedFrames
            exoSmartDropLastMs = now
            return
        }
        if (exoSmartDropLastMs == 0L) {
            exoSmartDropLastMs = now
            exoSmartDropLastCount = droppedFrames
            return
        }
        if (now - exoSmartDropLastMs < 5_000L) return
        val delta = droppedFrames - exoSmartDropLastCount
        exoSmartDropLastMs = now
        exoSmartDropLastCount = droppedFrames
        if (delta < 0L) return
        val load = snap.gpuLoadPct
        when {
            delta >= 25L -> {
                exoSmartCalmWindows = 0
                exoSmartDropWindows++
                // v0.15.34: kHz-space room/step tests, same as
                // the MPV page — one arbiter discipline over
                // both executors (ceiling is -1 on QC: no
                // ceiling object there).
                val curKhz = GpuBoost.smartTargetKhz()
                val ceilKhz = GpuBoost.smartCeilingKhz()
                val roomUp = curKhz > 0 && curKhz < GpuBoost.smartTopKhz() &&
                    (ceilKhz < 0 || curKhz < ceilKhz)
                if (load != null && load >= 95 && roomUp &&
                    now - exoSmartLastChangeMs >= 4_000L
                ) {
                    val nk = (curKhz * 1.25).toLong()
                    if (GpuBoost.smartRungKhz(nk) > curKhz) {
                        GpuBoost.setSmartTargetKhz(
                            nk,
                            "Exo 丢帧归因：GPU 负载 ${load}% 已满，产能不足 → 升频"
                        )
                        exoSmartLastChangeMs = now
                        exoSmartDropWindows = 0
                    }
                }
                // No shed branch on this page (see the header):
                // drops that the clock cannot fix are endured.
            }
            delta <= 2L -> {
                exoSmartDropWindows = 0
                exoSmartCalmWindows++
                if (exoSmartCalmWindows >= 3 && load != null && load <= 45 &&
                    now - exoSmartLastChangeMs >= 10_000L
                ) {
                    val curKhz = GpuBoost.smartTargetKhz()
                    if (curKhz > 0) {
                        val nk = (curKhz * 0.8).toLong()
                        val rung = GpuBoost.smartRungKhz(nk)
                        if (rung in 1L until curKhz) {
                            GpuBoost.setSmartTargetKhz(
                                nk,
                                "Exo 持续平稳且负载 ${load}% → 降频省电"
                            )
                            exoSmartLastChangeMs = now
                            exoSmartCalmWindows = 0
                        }
                    }
                }
            }
            else -> {
                exoSmartCalmWindows = 0
                exoSmartDropWindows = 0
            }
        }
    }

    /**
     * The 1-second conductor for all v0.9 periodic work. Expensive perf
     * samples (CPU/GPU/freq) are taken ONLY while the HUD or the info
     * dialog is up — v0.15.33: or while the smart arbiter is armed
     * (it trims from the same 1 s Snap); power integration runs while
     * playing (it is the data source for the info dialog's power
     * section); the net-speed line samples only while it is visible.
     */
    private fun startStatsLoop() {
        statsJob = lifecycleScope.launch {
            var tick = 0
            while (true) {
                delay(1_000)
                tick++
                if (!::player.isInitialized) continue
                // v0.13: per-second safety net for the Wi-Fi locks.
                updateWifiLock()
                updatePostplayCard()
                // Mine page may have toggled the net-speed pref meanwhile.
                updateHudVisibility()
                if (player.isPlaying) {
                    playTimeMs += 1_000
                    val rx = perf.uidRxBytes()
                    if (rx >= 0) {
                        if (lastRxForAvg >= 0 && rx >= lastRxForAvg) {
                            sessionRxBytes += rx - lastRxForAvg
                        }
                        lastRxForAvg = rx
                    }
                    if (tick % 5 == 0) samplePower()
                } else if (tick % 5 == 0) {
                    lastRxForAvg = perf.uidRxBytes()
                    itemPowerLastMs = 0L // v0.14.2: paused — break the power dt chain
                }
                if (sleepDeadlineMs > 0) {
                    if (SystemClock.elapsedRealtime() >= sleepDeadlineMs) {
                        sleepDeadlineMs = 0
                        player.pause()
                        updateSleepChip()
                        refreshChipStates()
                        toast("睡眠定时到了，已暂停播放")
                    } else {
                        updateSleepChip()
                    }
                }
                if (tick % 5 == 0) checkLowBattery()
                if (powerRecording) updatePowerChipLabel()
                if (perfHudOn || infoOpen || fpsHudOn || (exoSmartOn && exoSmartAccounted)) {
                    val snap = withContext(Dispatchers.IO) { perf.sample() }
                    latestSnap = snap
                    pushNetRate(snap.netBytesPerSec)
                    exoSmartAdjust(snap)
                    updateFps()
                    if (perfHudOn) updateHudText(snap)
                    if (fpsHudOn && ::fpsWindow.isInitialized) fpsWindow.tick()
                    if (infoOpen) refreshInfoText()
                } else if ((!perfHudOn && Prefs.showNetSpeed(this@PlayerActivity)) ||
                    // v1.13 (r24 C2): buffering verdict needs a live
                    // rate even when no net-speed surface is shown.
                    (player.playbackState == Player.STATE_BUFFERING && isNetworkItem())
                ) {
                    val rate = withContext(Dispatchers.IO) { perf.sampleNetRate() }
                    pushNetRate(rate)
                    if (!perfHudOn && Prefs.showNetSpeed(this@PlayerActivity)) {
                        netText.text = if (isNetworkItem()) "⬇ ${formatRate(netRateSmooth)}" else "本地播放"
                    }
                }
            }
        }
    }

    private fun toast(msg: String) = Toast.makeText(this, msg, Toast.LENGTH_SHORT).show()
    private fun toastLong(msg: String) = Toast.makeText(this, msg, Toast.LENGTH_LONG).show()

    // ---------- gestures (v0.7 rewrite) ----------

    private fun showHint(text: String, sticky: Boolean) {
        if (!::gestureHint.isInitialized) return
        gestureHint.text = text
        gestureHint.visibility = View.VISIBLE
        gestureHandler.removeCallbacks(hideHintRunnable)
        if (!sticky) gestureHandler.postDelayed(hideHintRunnable, 700)
    }

    private fun scheduleHintHide() {
        gestureHandler.removeCallbacks(hideHintRunnable)
        gestureHandler.postDelayed(hideHintRunnable, 600)
    }

    private fun fmtTime(ms: Long): String {
        val s = (ms / 1000).coerceAtLeast(0)
        val h = s / 3600
        val m = (s % 3600) / 60
        val sec = s % 60
        return if (h > 0) String.format("%d:%02d:%02d", h, m, sec)
        else String.format("%02d:%02d", m, sec)
    }

    /**
     * Gesture layer on the PlayerView. v0.5's version never fired: its
     * onDown returned false, after which GestureDetector drops the rest of
     * the gesture (no onScroll / onDoubleTap). Here onDown returns true and
     * the listener consumes what it handles; the controller's own buttons
     * are child views and still receive their touches first.
     *
     * - single tap: show/hide controller
     * - double tap left/right third: seek -/+ (Prefs.seekSeconds), center: play/pause
     * - vertical swipe: left half brightness, right half volume (percent overlay)
     * - horizontal swipe: scrub with target-time preview, seek on release
     * - long press (>=400ms, no move): temporary 2.0x until release
     * With the gestures setting off, only single/double tap remain.
     */
    private fun setupGestures() {
        val seekMs = Prefs.seekSeconds(this) * 1000L
        val audio = getSystemService(AUDIO_SERVICE) as AudioManager
        var startVol = 0
        var startBright = 0.5f
        var startPos = 0L
        var mode = 0 // 0 undecided, 1 brightness, 2 volume, 3 scrub
        var scrubTarget = 0L
        var longPressed = false
        var speedBeforeLongPress = 1f

        val longPressRunnable = Runnable {
            if (controlsLocked) return@Runnable
            if (mode == 0 && ::player.isInitialized && player.isPlaying) {
                longPressed = true
                longPressSpeedActive = true
                speedBeforeLongPress = player.playbackParameters.speed
                player.setPlaybackSpeed(2.0f)
                showHint("2.0x 倍速播放中", sticky = true)
            }
        }

        val detector = GestureDetector(this, object : GestureDetector.SimpleOnGestureListener() {
            override fun onDown(e: MotionEvent): Boolean {
                startVol = audio.getStreamVolume(AudioManager.STREAM_MUSIC)
                startBright = window.attributes.screenBrightness.takeIf { it >= 0 } ?: 0.5f
                startPos = if (::player.isInitialized) player.currentPosition else 0L
                scrubTarget = startPos
                mode = 0
                gestureHandler.removeCallbacks(longPressRunnable)
                if (gesturesOn) gestureHandler.postDelayed(longPressRunnable, 400)
                return true
            }

            override fun onSingleTapConfirmed(e: MotionEvent): Boolean {
                // v0.14: single tap drives the hand-rolled control
                // layer (the built-in controller is gone). While the
                // controls are locked the tap does nothing — only the
                // unlock button speaks.
                if (controlsLocked) return true
                if (chipsWantedVisible) setControlsVisible(false) else setControlsVisible(true)
                return true
            }

            override fun onDoubleTap(e: MotionEvent): Boolean {
                if (controlsLocked) return true
                if (!::player.isInitialized) return true
                val w = playerView.width
                when {
                    e.x < w * 0.4f -> {
                        player.seekTo(maxOf(0, player.currentPosition - seekMs))
                        showHint("« 快退 ${seekMs / 1000} 秒", sticky = false)
                    }
                    e.x > w * 0.6f -> {
                        player.seekTo(player.currentPosition + seekMs)
                        showHint("快进 ${seekMs / 1000} 秒 »", sticky = false)
                    }
                    else -> {
                        val wasPlaying = player.isPlaying
                        if (wasPlaying) player.pause() else player.play()
                        // Centre feedback is a FLASH only — no resident
                        // centre keys (user revision).
                        flashCenter(if (wasPlaying) "\u23F8\uFE0E" else "\u25B6\uFE0E")
                    }
                }
                return true
            }

            override fun onScroll(e1: MotionEvent?, e2: MotionEvent, dx: Float, dy: Float): Boolean {
                if (controlsLocked) return true
                if (!gesturesOn || !::player.isInitialized) return false
                val e = e1 ?: return false
                val totalDx = e2.x - e.x
                val totalDy = e2.y - e.y
                if (abs(totalDx) > 24 || abs(totalDy) > 24) {
                    gestureHandler.removeCallbacks(longPressRunnable)
                }
                if (mode == 0) {
                    if (abs(totalDy) < 12 && abs(totalDx) < 12) return true
                    mode = if (abs(totalDy) >= abs(totalDx)) {
                        if (e.x < playerView.width / 2) 1 else 2
                    } else 3
                }
                val height = playerView.height.takeIf { it > 0 } ?: return true
                val width = playerView.width.takeIf { it > 0 } ?: return true
                when (mode) {
                    1 -> {
                        val delta = -totalDy / height
                        val b = (startBright + delta).coerceIn(0.01f, 1f)
                        val lp = window.attributes
                        lp.screenBrightness = b
                        window.attributes = lp
                        showHint("亮度 ${(b * 100).roundToInt()}%", sticky = true)
                    }
                    2 -> {
                        val delta = -totalDy / height
                        val max = audio.getStreamMaxVolume(AudioManager.STREAM_MUSIC)
                        val v = (startVol + (delta * max).roundToInt()).coerceIn(0, max)
                        audio.setStreamVolume(AudioManager.STREAM_MUSIC, v, 0)
                        showHint("音量 ${(v * 100 / max.coerceAtLeast(1))}%", sticky = true)
                    }
                    3 -> {
                        val dur = player.duration
                        if (dur > 0) {
                            val deltaMs = (totalDx / width * dur).toLong()
                            scrubTarget = (startPos + deltaMs).coerceIn(0, dur)
                            val diff = scrubTarget - startPos
                            val sign = if (diff >= 0) "+" else "-"
                            showHint(
                                "${fmtTime(scrubTarget)} / ${fmtTime(dur)}（$sign${fmtTime(abs(diff))}）",
                                sticky = true
                            )
                        }
                    }
                }
                return true
            }
        })

        playerView.setOnTouchListener { _, ev ->
            // v0.14.1 play lock: while locked the gesture layer is
            // fully dead — events are swallowed HERE, before the
            // detector, so every present and future gesture callback
            // (tap toggles, double-tap seek, scroll brightness /
            // volume / scrub, long-press speed) is inert at once.
            if (controlsLocked) return@setOnTouchListener true
            detector.onTouchEvent(ev)
            if (ev.action == MotionEvent.ACTION_UP || ev.action == MotionEvent.ACTION_CANCEL) {
                gestureHandler.removeCallbacks(longPressRunnable)
                if (longPressed) {
                    longPressed = false
                    longPressSpeedActive = false
                    if (::player.isInitialized) player.setPlaybackSpeed(speedBeforeLongPress)
                }
                if (mode == 3 && ::player.isInitialized && player.duration > 0) {
                    player.seekTo(scrubTarget)
                }
                mode = 0
                scheduleHintHide()
            }
            true
        }
    }

    /** v0.16: DLNA cast entry — the current item + position go
     * to the picker/controller; the session itself lives in
     * CastSession/CastService. */
    private fun openCast() {
        val item = playlist.getOrNull(epIndex) ?: return
        val pos = if (::player.isInitialized) player.currentPosition else 0L
        startActivity(
            com.haodaer.cinema.cast.CastActivity.intent(this, item.uri, item.title, pos)
        )
    }

    override fun onResume() {
        super.onResume()
        // v0.16: coming back while this item is casting keeps the
        // local player paused; after a cast ends, resume locally
        // at the position the TV reached.
        val uri = playlist.getOrNull(epIndex)?.uri ?: return
        if (com.haodaer.cinema.cast.CastSession.isActiveFor(uri)) {
            if (::player.isInitialized && player.isPlaying) player.pause()
        } else {
            com.haodaer.cinema.cast.CastSession.consumeLastEnd(uri)?.let { pos ->
                if (::player.isInitialized && pos > 0) {
                    player.seekTo(pos)
                    toast("已按投屏进度续播")
                }
            }
        }
    }

    override fun onPause() {
        super.onPause()
        // Background play (v0.9): with the 后台 chip on, leaving the page
        // must not pause — the foreground service keeps the process alive.
        // Entering PiP can also surface as onPause and must not pause.
        if (::player.isInitialized && !bgPlayOn && !isInPictureInPictureMode) player.pause()
        progressSnapshot()?.let { snap ->
            lifecycleScope.launch(kotlinx.coroutines.NonCancellable) {
                try { writeProgress(snap) } catch (_: Exception) {}
            }
        }
        snapshotItemPref() // v0.11
        updateWifiLock() // v0.13: paused (or background-kept) — re-evaluate the locks
    }

    override fun onDestroy() {
        // Bug-hunt TV F15: final progress write must outlive destroy.
        progressSnapshot()?.let { snap ->
            val appCtx = applicationContext
            Thread {
                try {
                    kotlinx.coroutines.runBlocking {
                        AppDb.get(appCtx).progressDao().upsert(snap)
                    }
                } catch (_: Exception) {}
            }.start()
        }
        audioGuard?.stop()
        audioGuard = null
        PlaybackActivityTracker.alive = (PlaybackActivityTracker.alive - 1).coerceAtLeast(0)
        GpuBoost.release(this) // v0.15.4: hand the GPU governor back
        disarmOpenDeadline() // v0.13.2: no deadline dialog past the grave
        restoreFrameRate() // v0.14: hand the display rate back to the system
        // v0.10: leaving the player mid-recording still saves the record
        // (it shows up in 「我的」页的耗电记录区）.
        if (powerRecording) finishPowerRecording()
        snapshotItemPref() // v0.11: final capture before release
        // v0.13: never leak the Wi-Fi locks.
        if (::wifiKeepAlive.isInitialized) wifiKeepAlive.update(false)
        saveJob?.cancel()
        watchdogJob?.cancel()
        statsJob?.cancel()
        abJob?.cancel()
        subProbeJob?.cancel() // v0.14.1: no probe outlives the activity
        releaseEqualizer()
        releaseExtraFx()
        if (bgServiceStarted) BackgroundPlayService.stop(this)
        gestureHandler.removeCallbacksAndMessages(null)
        if (::player.isInitialized) player.release()
        benchActive = false
        benchHandler.removeCallbacks(benchLoop)
        super.onDestroy()
    }
}

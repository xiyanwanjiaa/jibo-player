package com.haodaer.cinema
import com.haodaer.cinema.core.PowerRecord
import com.haodaer.cinema.core.formatMbps
import com.haodaer.cinema.core.PowerRecords
import com.haodaer.cinema.core.DeviceProfile
import com.haodaer.cinema.core.Prefs
import com.haodaer.cinema.core.PureSr
import com.haodaer.cinema.core.DiagLog
import com.haodaer.cinema.core.PerfSampler
import com.haodaer.cinema.core.formatRate
import com.haodaer.cinema.core.BenchRecords
import com.haodaer.cinema.core.BenchAccumulator
import com.haodaer.cinema.core.BenchSession
import com.haodaer.cinema.core.RootReader
import com.haodaer.cinema.core.GpuBoost

import android.app.AlertDialog
import android.app.Dialog
import android.content.ContentValues
import android.content.Intent
import android.content.pm.ActivityInfo
import android.graphics.Bitmap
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
import android.os.Environment
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.provider.MediaStore
import android.view.GestureDetector
import android.view.Gravity
import android.view.MotionEvent
import android.view.PixelCopy
import android.view.Surface
import android.view.SurfaceHolder
import android.view.SurfaceView
import android.view.View
import android.view.ViewGroup
import android.view.Window
import android.view.WindowManager
import android.widget.FrameLayout
import android.widget.HorizontalScrollView
import android.widget.LinearLayout
import android.widget.PopupMenu
import android.widget.ProgressBar
import android.widget.GridLayout
import android.widget.ScrollView
import android.widget.SeekBar
import android.widget.Switch
import android.widget.TextView
import android.widget.Toast
import androidx.activity.ComponentActivity
import androidx.activity.OnBackPressedCallback
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.WindowInsetsControllerCompat
import androidx.lifecycle.lifecycleScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import com.haodaer.cinema.mpv.ContentPositionalSource
import com.haodaer.cinema.mpv.MpvEngine
import com.haodaer.cinema.mpv.SmbPositionalSource

/**
 * v0.15 third kernel: libmpv (self-built mpv 0.41, route C) for
 * files the other kernels cannot chew — and the quality ceiling
 * (full ASS styling, Anime4K 超分 shader chain, Hi10P software
 * decode that never lies about support). Same extras contract as
 * PlayerActivity (uri/title/sourceId/epUris/epTitles/epIndex/
 * isEpisode/startMs), same Room progress write-back, same
 * PlayQueue playlist + play modes, skip-intro and speed cycling.
 *
 * The page is a port of the IJK page (v0.14.4 parity set: HUD,
 * three-block info dialog, play-mode chip, A-B repeat, sleep
 * timer, night mode, play lock, background play, screenshot, PiP)
 * with the engine swapped behind [MpvEngine]'s MediaPlayer-shaped
 * surface.
 *
 * Data sources: SMB and local SAF items ride the jibo://
 * stream_cb protocol over the app's positional readers (the same
 * SmbBufferedReader / PFD channel reads IJK uses); WebDAV/http(s)
 * items are opened by mpv natively with the source's
 * Authorization header.
 *
 * Kernel-truth limits (labelled in-page where they surface): the
 * audio-FX suite cannot attach (mpv exposes no Android audio
 * session), and subtitles are embedded tracks rendered by libass
 * inside the video surface (styled, unlike the timed-text
 * overlay); sidecar and online subtitles stay on the Exo side
 * for now. Decoding is hwdec=auto — hardware when the SoC
 * offers the format, honest software decode otherwise.
 */
class MpvPlayerActivity : ComponentActivity(), ModalHudHost {
    override fun attachBaseContext(newBase: android.content.Context) {
        super.attachBaseContext(TvDensity.wrap(newBase))
    }

    companion object {
        @Volatile
        private var libsLoaded = false
        // v0.14.4: the same nine steps as the Exo page's popup.
        private val SPEEDS = listOf(0.25f, 0.5f, 0.75f, 1f, 1.25f, 1.5f, 1.75f, 2f, 3f)
        private val PLAY_MODE_LABELS = listOf("顺序", "列表循环", "单集循环", "随机")
    }

    private var playlist: List<Pair<String, String>> = emptyList()

    // v0.15.29: outro-skip latch (once per item); and the external-
    // audio document picker (audio-add needs a real path, so the
    // pick is copied into the cache dir first). (Video flip shipped
    // in .29 and was cut in .32 — ineffective and unused.)
    private var skipOutroHandled = false
    private val extAudioPicker = registerForActivityResult(
        androidx.activity.result.contract.ActivityResultContracts.OpenDocument()
    ) { uri ->
        if (uri != null) importExternalAudio(uri)
    }
    // v0.14.6: scanned file sizes aligned with playlist (0 = unknown),
    // for the size ÷ duration bitrate derivation.
    private var epSizes: List<Long> = emptyList()
    private var epSourceIds: List<String> = emptyList()
    private var prefAppliedIndex = -1
    private var audioGuard: PlayerAudioGuard? = null
    private var lastControlFocus: View? = null
    private var index = 0
    private var sourceId = ""
    private var isEpisode = false
    private var source: MediaSource? = null

    private var player: MpvEngine? = null
    private var smbDs: SmbPositionalSource? = null
    private var contentDs: ContentPositionalSource? = null
    private var surfaceHolder: SurfaceHolder? = null
    private var prepared = false
    private var errorDialogShown = false
    private var pendingSeekMs = -1L
    private var startMsConsumed = false

    private var playMode = 0
    private var speedIdx = 3 // index of 1.0x in SPEEDS
    private var saveTick = 0

    // ---------------------------------------------------------------
    // v0.14.4 parity state: HUD / power accounting / info dialog /
    // audio FX / behaviour set — mirrors of the Exo page's machinery,
    // fed by THIS page's player and the shared PerfSampler.
    // ---------------------------------------------------------------

    private lateinit var perf: PerfSampler

    // ---- v0.15.20: 一键性能测试 — this page runs the MPV stage.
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
        if (!BenchSession.matches(this, 2, intent.getStringExtra("uri"))) return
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
            textSize = if (Prefs.isTv) 15f else 13f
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
        benchBanner.text = "性能测试 MPV · 准备中…（点此结束）"
        hudBox.addView(benchBanner, 0)
        benchHandler.postDelayed(benchLoop, 1000)
        DiagLog.log("性能", "跑分段开始：MPV")
    }

    private fun benchTick() {
        if (isFinishing || isDestroyed) { benchActive = false; return }
        if (!benchPlayingNow()) {
            benchBanner.text = "性能测试 MPV · 等待播放… $benchSecs/${BenchSession.SEGMENT_SECONDS} 秒（点此结束）"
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
            benchBanner.text = "性能测试 MPV · $benchSecs/${BenchSession.SEGMENT_SECONDS} 秒（点此结束）"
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
        val result = benchAcc.build(2, benchSecs, drops, benchStalls, label)
        DiagLog.log(
            "性能",
            "跑分段完成：MPV 采样=${result.samples} 丢帧=${result.droppedFrames} 卡顿=${result.stallTicks}s 解码=${result.decoderLabel}"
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
                    DiagLog.log("性能", "跑分被用户中止（MPV 段）")
                }
            )
        )
    }

    private fun benchPlayingNow(): Boolean = player?.let { prepared && it.isPlaying } == true
    private fun benchPosNow(): Long? = player?.currentPosition
    private fun benchDropsNow(): Long? = player?.frameDropCount()
    private lateinit var hudBox: LinearLayout
    private lateinit var hudPanel: LinearLayout
    private lateinit var hudText: TextView
    /** v0.14.5: media info row under the decoder line —
     * resolution · frame rate · video bitrate. */
    private lateinit var hudMediaText: TextView
    private lateinit var hudTitleText: TextView
    private lateinit var hudPowerText: TextView
    private lateinit var hudCoreRow: LinearLayout
    private lateinit var hudBodyText: TextView
    private lateinit var netText: TextView
    private var hudCoreCells: List<Triple<TextView, TextView, TextView>> = emptyList()
    private var perfHudOn = false

    // v0.16.6: modal hold (see ModalHudHost) — while any sheet or
    // dialog floats above this page, the performance HUD stands
    // down instead of shining through beside the panel; the fps
    // window is suppressed alongside. Nested sheets nest the count,
    // and updateHudVisibility honours the hold on every call (the
    // stats loop and control fades included), so nothing can sneak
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
     * for dialogs without their own dismiss listener — the info /
     * EQ sheets chain onModalHidden into theirs instead. */
    private fun trackModal(dlg: Dialog) {
        onModalShown()
        dlg.setOnDismissListener { onModalHidden() }
    }
    // v0.16.3: the standalone fps window.
    private lateinit var fpsWindow: FpsFloatWindow
    private var fpsHudOn = false
    /** v0.16.5: 画面比例档（0 适应 / 1 拉伸 / 2 裁剪），与 Exo 页
     * PlayerView.resizeMode 同生命周期 — 本页内有效、不落盘。 */
    private var resizeMode = 0
    private var latestSnap: PerfSampler.Snap? = null
    private val netRateWindow = ArrayDeque<Long>()
    private var netRateSmooth: Long? = null

    // Session + per-item power accounting (same calibre as Exo:
    // whole-device current integration, labelled as such).
    private var playTimeMs = 0L
    private var sessionStartLevel = -1
    private var currentSumMa = 0L
    private var currentSamples = 0
    private var integratedMah = 0.0
    private var lastVoltageMv = 0
    private var itemPowerMah = 0.0
    private var itemPowerSamples = 0
    private var itemPowerLastMs = 0L
    private var itemStartLevel = -1
    private var sessionRxBytes = 0L
    private var lastRxForAvg = -1L
    private var statsTick = 0

    // Info dialog (three blocks, same as Exo: top text / core grid /
    // bottom text), refreshed by the stats loop while open.
    private var infoTextView: TextView? = null
    private var infoCoreBox: LinearLayout? = null
    private var infoTextViewBottom: TextView? = null
    private var infoOpen = false

    // Audio FX on IJK's own audio session.
    private var equalizer: Equalizer? = null
    private var bassBoost: BassBoost? = null
    private var virtualizer: Virtualizer? = null
    private var loudnessFx: LoudnessEnhancer? = null
    private var fxSessionId: Int = 0
    private var eqBandCount = 0
    private var eqMinLevel = 0
    private var eqMaxLevel = 0
    private var fxDiagLogged = false

    // Behaviour parity states.
    private var sleepDeadlineMs = 0L
    private var sleepAfterCurrent = false
    private var abA = -1L
    private var abB = -1L
    private var nightLevel = 0
    private lateinit var nightOverlay: View
    private var controlsLocked = false
    private lateinit var unlockBtn: TextView
    private var bgPlayOn = false
    private var bgServiceStarted = false

    private var modeChipRef: TextView? = null
    private var sleepChipRef: TextView? = null
    private var abChipRef: TextView? = null
    private var nightChipRef: TextView? = null
    private var bgChipRef: TextView? = null
    private var perfChipRef: TextView? = null
    private var powerChipRef: TextView? = null
    private var srChipRef: TextView? = null
    private var enhanceChipRef: TextView? = null
    private var hrChipRef: TextView? = null
    private var interpChipRef: TextView? = null

    private var frameRateKey: String? = null
    private var frameRateReqText: String = "未请求"

    // Manual power recording (the pinned 耗电 chip): the Exo page's
    // v0.10 recorder — its own 5-second sampler and accumulators, so
    // a record belongs to the recording alone. Records land in the
    // SHARED PowerRecords store （我的 → 耗电记录 shows both kernels').
    private var powerRecording = false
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
    private var powerJob: kotlinx.coroutines.Job? = null

    private lateinit var root: FrameLayout
    private lateinit var surfaceView: SurfaceView
    private lateinit var controls: LinearLayout
    private lateinit var titleText: TextView
    private lateinit var statusText: TextView
    private lateinit var seekBar: SeekBar
    private lateinit var posText: TextView
    private lateinit var durText: TextView
    private lateinit var playBtn: TextView
    private lateinit var prevBtn: TextView
    private lateinit var nextBtn: TextView
    private lateinit var loadingBox: LinearLayout
    private lateinit var hintText: TextView
    private lateinit var subtitleText: TextView

    private val handler = Handler(Looper.getMainLooper())
    private val wifiKeepAlive by lazy { WifiKeepAlive(this) }
    private var destroyed = false
    // v0.14.9: whether THIS page currently holds one count of
    // PlaybackActivityTracker.opening (arm/disarm stay balanced).
    private var openingCounted = false

    // v0.13.2: hard deadline over the open phase, mirroring the Exo
    // side's safety net — a wedged prepareAsync (e.g. a data source
    // whose reads block) must not spin on "正在打开…" forever either.
    private var mpvOpenDeadline: Runnable? = null
    private var mpvOpenTimeoutShown = false

    private fun dp(v: Int): Int = (v * resources.displayMetrics.density).toInt()

    private fun currentUri(): String = playlist.getOrNull(index)?.first ?: ""
    private fun currentTitle(): String = playlist.getOrNull(index)?.second ?: ""

    /** v0.16: DLNA cast entry (see PlayerActivity.openCast). The
     * position is the seek bar's own value — what the user sees. */
    private fun openCast() {
        val pos = if (::seekBar.isInitialized) seekBar.progress.toLong() else 0L
        startActivity(
            com.haodaer.cinema.cast.CastActivity.intent(this, currentUri(), currentTitle(), pos)
        )
    }

    override fun onResume() {
        super.onResume()
        val uri = currentUri()
        if (com.haodaer.cinema.cast.CastSession.isActiveFor(uri)) {
            try { player?.pause() } catch (_: Exception) { }
        } else {
            com.haodaer.cinema.cast.CastSession.consumeLastEnd(uri)?.let { pos ->
                if (pos > 0) {
                    try { player?.seekTo(pos) } catch (_: Exception) { }
                }
            }
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        PlaybackActivityTracker.alive++
        GpuBoost.engage(this) // v0.15.4: experimental GPU high-freq (default off)
        val firstUri = intent.getStringExtra("uri") ?: run { finish(); return }
        val firstTitle = intent.getStringExtra("title") ?: ""
        sourceId = intent.getStringExtra("sourceId") ?: ""
        isEpisode = intent.getBooleanExtra("isEpisode", false)
        val handed = intent.playQueueEntries(sourceId)
        if (!handed.isNullOrEmpty()) {
            playlist = handed.map { it.uri to it.title }
            epSizes = handed.map { it.sizeBytes }
            epSourceIds = handed.map { it.sourceId.ifBlank { sourceId } }
        } else {
            playlist = listOf(firstUri to firstTitle)
            epSizes = listOf(0L)
            epSourceIds = listOf(sourceId)
        }
        index = intent.getIntExtra("epIndex", 0).coerceIn(0, playlist.lastIndex)
        sourceId = epSourceIds.getOrNull(index)?.ifBlank { sourceId } ?: sourceId
        DiagLog.log("播放", "打开《$firstTitle》内核=MPV 队列=${playlist.size}条 第${index + 1}条")
        pendingSeekMs = intent.getLongExtra("startMs", -1L)
        source = Sources.find(this, sourceId)
        playMode = Prefs.playMode(this)
        // v0.14.4 parity: sampler + shared night level come up front;
        // the per-item power row starts accounting for THIS item.
        perf = PerfSampler(this)
        nightLevel = Prefs.nightMode(this)
        resetItemPower()

        // TV 砍竖屏：恒固定横屏，不读偏好、不跟传感器。
        requestedOrientation = if (Prefs.isTv)
            ActivityInfo.SCREEN_ORIENTATION_LANDSCAPE
        else if (Prefs.playerLandscape(this))
            ActivityInfo.SCREEN_ORIENTATION_SENSOR_LANDSCAPE
        else
            ActivityInfo.SCREEN_ORIENTATION_SENSOR
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)

        buildUi()
        audioGuard = PlayerAudioGuard(
            this,
            isPlaying = { player?.isPlaying == true },
            pause = { try { player?.pause() } catch (_: Exception) {} },
            resume = { try { player?.start() } catch (_: Exception) {} },
            setVolume = null
        )
        applyNight()
        // v0.14.4 play lock: the back key is part of the lock (same
        // contract as the Exo page) — while locked it only explains
        // itself; the way out is the badge's long-press.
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
        WindowCompat.setDecorFitsSystemWindows(window, false)
        WindowInsetsControllerCompat(window, surfaceView).apply {
            hide(WindowInsetsCompat.Type.systemBars())
            systemBarsBehavior = WindowInsetsControllerCompat.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE
        }
        ensureLibs()
        // Resume from saved progress when the caller did not pass an
        // explicit start position (same Room table the Exo kernel
        // writes; applied once, on prepare).
        if (pendingSeekMs <= 0) {
            val uri = currentUri()
            lifecycleScope.launch {
                val saved = withContext(Dispatchers.IO) {
                    AppDb.get(this@MpvPlayerActivity).progressDao().get(uri)
                }
                if (saved != null && saved.positionMs > 0 && pendingSeekMs <= 0) {
                    pendingSeekMs = saved.positionMs
                }
            }
        }
        openCurrent()
        scheduleTick()
        handler.postDelayed(statsRunnable, 1_000)
    }

    private fun ensureLibs() {
        if (libsLoaded) return
        synchronized(MpvPlayerActivity::class.java) {
            if (libsLoaded) return
            try {
                MpvEngine.loadLibrariesOnce()
            } catch (_: Throwable) {
                // prepare() will fail and surface the Exo-retry dialog.
            }
            libsLoaded = true
        }
    }

    private fun flatBg(color: Int, radiusDp: Float): GradientDrawable =
        GradientDrawable().apply {
            shape = GradientDrawable.RECTANGLE
            cornerRadius = dp(radiusDp.toInt()).toFloat()
            setColor(color)
        }

    private fun chipBtn(text: String, onClick: () -> Unit): TextView =
        TextView(this).apply {
            this.text = text
            setTextColor(Color.WHITE)
            textSize = if (Prefs.isTv) 15f else 13f
            setPadding(dp(12), dp(7), dp(12), dp(7))
            background = flatBg(0xB33A4249.toInt(), 16f)
            setOnClickListener { onClick() }
            tvFocusable()
        }

    /** v0.15.24: a top-bar pill with a left icon — the quick
     * row and the back button wear the same icon+text language
     * as the bottom tiles, laid out horizontally because the
     * top bar is narrow （多内核布局一致性， user call). */
    private fun quickChip(iconRes: Int, label: String, onClick: () -> Unit): TextView {
        val tv = chipBtn(label, onClick)
        try {
            val d = getDrawable(iconRes)?.mutate()
            if (d != null) {
                d.setBounds(0, 0, dp(17), dp(17))
                d.setTint(Color.WHITE)
                tv.setCompoundDrawablesRelative(d, null, null, null)
                tv.compoundDrawablePadding = dp(5)
            }
        } catch (_: Exception) {
        }
        return tv
    }

    /** v0.15.21: an icon control for the main control row —
     * same pill and active-fill contract as the text chips
     * (setChipActive drives it, icon tint included), icon on
     * top; the text slot stays empty except for the power
     * chip's recording countdown, which appears under its icon. */
    private fun iconBtn(iconRes: Int, desc: String, onClick: () -> Unit): TextView =
        TextView(this).apply {
            contentDescription = desc
            // v0.15.22: bare icons read as abstract glyphs in
            // the field (user catch) — every icon control wears
            // its text label under the icon, tab-bar style.
            text = desc
            setTextColor(Color.WHITE)
            textSize = if (Prefs.isTv) 13f else 11f
            gravity = Gravity.CENTER
            setPadding(dp(12), dp(6), dp(12), dp(6))
            background = flatBg(0xB33A4249.toInt(), 16f)
            try {
                val d = getDrawable(iconRes)?.mutate()
                if (d != null) {
                    d.setBounds(0, 0, dp(20), dp(20))
                    d.setTint(Color.WHITE)
                    setCompoundDrawables(null, d, null, null)
                    compoundDrawablePadding = dp(2)
                }
            } catch (_: Exception) {
            }
            setOnClickListener { onClick() }
            tvFocusable()
        }

    private fun buildUi() {
        root = FrameLayout(this)
        root.setBackgroundColor(Color.BLACK)
        surfaceView = SurfaceView(this)
        surfaceView.holder.addCallback(object : SurfaceHolder.Callback {
            override fun surfaceCreated(holder: SurfaceHolder) {
                surfaceHolder = holder
                lastSurfaceCreatedMs = android.os.SystemClock.uptimeMillis()
                player?.setDisplay(holder)
            }

            override fun surfaceChanged(holder: SurfaceHolder, format: Int, w: Int, h: Int) {}

            override fun surfaceDestroyed(holder: SurfaceHolder) {
                if (surfaceHolder === holder) surfaceHolder = null
                try {
                    player?.setDisplay(null)
                } catch (_: Exception) {
                }
            }
        })
        root.addView(surfaceView, FrameLayout.LayoutParams(
            FrameLayout.LayoutParams.MATCH_PARENT, FrameLayout.LayoutParams.MATCH_PARENT,
            Gravity.CENTER
        ))

        // Gesture layer (below the controls, above the surface).
        val touchLayer = View(this)
        touchLayer.setOnTouchListener(gestureTouchListener())
        root.addView(touchLayer, FrameLayout.LayoutParams(
            FrameLayout.LayoutParams.MATCH_PARENT, FrameLayout.LayoutParams.MATCH_PARENT
        ))

        // v0.14.4 night mode: warm overlay above the gesture layer,
        // below everything else; never clickable, so gestures pass
        // through it untouched (same arrangement as the Exo page).
        nightOverlay = View(this)
        nightOverlay.isClickable = false
        nightOverlay.isFocusable = false
        nightOverlay.visibility = View.GONE
        root.addView(nightOverlay, FrameLayout.LayoutParams(
            FrameLayout.LayoutParams.MATCH_PARENT, FrameLayout.LayoutParams.MATCH_PARENT
        ))

        subtitleText = TextView(this).apply {
            setTextColor(Color.WHITE)
            textSize = 16f
            gravity = Gravity.CENTER
            setShadowLayer(3f, 0f, 1f, Color.BLACK)
            setPadding(dp(24), 0, dp(24), 0)
        }
        root.addView(subtitleText, FrameLayout.LayoutParams(
            FrameLayout.LayoutParams.MATCH_PARENT, FrameLayout.LayoutParams.WRAP_CONTENT,
            Gravity.BOTTOM
        ).apply { bottomMargin = dp(86); leftMargin = dp(30); rightMargin = dp(30) })

        hintText = TextView(this).apply {
            setTextColor(Color.WHITE)
            textSize = 14f
            setPadding(dp(14), dp(8), dp(14), dp(8))
            background = flatBg(0xB3000000.toInt(), 12f)
            visibility = View.GONE
        }
        root.addView(hintText, FrameLayout.LayoutParams(
            FrameLayout.LayoutParams.WRAP_CONTENT, FrameLayout.LayoutParams.WRAP_CONTENT,
            Gravity.TOP or Gravity.CENTER_HORIZONTAL
        ).apply { topMargin = dp(64) })

        loadingBox = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER
            // v0.15.24: the loading spinner is the Q-version
            // 小极, spinning (see themedLoadingSpinner);
            // the stock spinner is the decode-failure fallback.
            addView(themedLoadingSpinner(this@MpvPlayerActivity)
                ?: ProgressBar(this@MpvPlayerActivity))
            val tv = TextView(this@MpvPlayerActivity)
            tv.text = "小极加载中…"
            tv.setTextColor(0xFFB9C2CC.toInt())
            tv.textSize = 13f
            tv.gravity = Gravity.CENTER
            addView(tv, LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.WRAP_CONTENT, LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply { topMargin = dp(10) })
        }
        root.addView(loadingBox, FrameLayout.LayoutParams(
            FrameLayout.LayoutParams.WRAP_CONTENT, FrameLayout.LayoutParams.WRAP_CONTENT,
            Gravity.CENTER
        ))

        // v0.14.4: the performance HUD — the Exo page's panel, shape
        // for shape (decoder line / CPU title row + watts / per-core
        // strip / body lines), draggable, position shared with the
        // Exo page via Prefs.hudPos. Built below the control layer;
        // the panel itself consumes drag touches (installHudDrag).
        buildHud()

        // v0.16.3: the standalone frame-rate window. Its MPV figure
        // is the engine's estimated-vf-fps — mpv's own measured
        // output rate of the video chain, never container-fps.
        fpsWindow = FpsFloatWindow(
            this, root,
            { player?.videoOutputFramesPerSecond?.takeIf { it > 0f } },
            { player?.isPlaying == true }
        )
        fpsHudOn = fpsWindow.on

        controls = LinearLayout(this)
        controls.orientation = LinearLayout.VERTICAL
        val topRow = LinearLayout(this)
        topRow.orientation = LinearLayout.HORIZONTAL
        topRow.gravity = Gravity.CENTER_VERTICAL
        topRow.setPadding(dp(if (Prefs.isTv) 40 else 10), dp(if (Prefs.isTv) 24 else 8), dp(if (Prefs.isTv) 40 else 10), dp(4))
        val backBtn = quickChip(R.drawable.ic_jibo_back, "返回") { finish() }
        titleText = TextView(this).apply {
            setTextColor(Color.WHITE)
            textSize = 14.5f
            maxLines = 1
            ellipsize = android.text.TextUtils.TruncateAt.END
        }
        topRow.addView(backBtn)
        topRow.addView(titleText, LinearLayout.LayoutParams(
            0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f
        ).apply { marginStart = dp(10); marginEnd = dp(10) })
        // v0.15.23: fixed top-right quick row — the same four
        // shortcuts the Exo page pins to its top bar （选集 takes
        // the 列表 slot: this page's queue picker), icon+text
        // pills since v0.15.24, moving OUT of the 「更多」 panel
        // so the three
        // kernels share one arrangement. The speed chip IS
        // speedChipRef now (attached — no longer a detached
        // holder), so setSpeedIndex's label updates land on the
        // visible chip.
        fun addQuick(v: TextView) {
            topRow.addView(v, LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.WRAP_CONTENT, LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply { marginStart = dp(6) })
        }
        addQuick(quickChip(R.drawable.ic_jibo_list, "选集") { showEpisodePanel() })
        val speedQuick = quickChip(R.drawable.ic_jibo_speed, speedLabel()) { }
        speedQuick.setOnClickListener { showSpeedPopup(it) }
        speedChipRef = speedQuick
        addQuick(speedQuick)
        addQuick(quickChip(R.drawable.ic_jibo_audio, "音轨") { showTrackPanel(audio = true) })
        addQuick(quickChip(R.drawable.ic_jibo_sub, "字幕") { showSubtitleMenu() })
        addQuick(quickChip(R.drawable.ic_jibo_cast, "投屏") { openCast() })
        controls.addView(topRow)
        statusText = TextView(this).apply {
            setTextColor(0xFFB9C2CC.toInt())
            textSize = 12f
            setPadding(dp(14), 0, dp(14), dp(2))
            text = "MPV 内核 · libmpv（画质/兼容内核）"
        }
        controls.addView(statusText)

        val spacer = View(this)
        controls.addView(spacer, LinearLayout.LayoutParams(
            LinearLayout.LayoutParams.MATCH_PARENT, 0, 1f
        ))

        // v0.15.21: the control bar is two-tier now (user call
        // after field use: the old 19-chip single scroll strip
        // invited mis-taps and buried the toggles he reaches
        // for). The main row is ICONS for the six stateful
        // toggles （锁定/性能/耗电/超分/高刷/补帧 — state worn
        // as the theme-primary fill via setChipActive, the same
        // rule as the text chips) plus a fixed 「更多」 chip;
        // everything else lives in the 更多 grid panel
        // (showMorePanel), mirroring the Exo page's pattern.
        // The stateful text chips （模式/A-B/睡眠/夜间/后台）
        // are still built — detached, never attached — so every
        // existing ref and refresh path keeps working unchanged;
        // the panel reads their labels live. （速度 graduated to
        // the top-right quick row in v0.15.23.)
        val iconRow = LinearLayout(this)
        iconRow.orientation = LinearLayout.HORIZONTAL
        iconRow.gravity = Gravity.START or Gravity.CENTER_VERTICAL
        iconRow.setPadding(dp(if (Prefs.isTv) 40 else 10), dp(4), dp(if (Prefs.isTv) 40 else 10), dp(4))
        fun addIcon(v: TextView, first: Boolean = false) {
            iconRow.addView(v, LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.WRAP_CONTENT, LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply { if (!first) marginStart = dp(6) })
        }
        // Lock engages on LONG-press only (same rule as Exo: the
        // row sits above the transport keys; a stray tap must
        // not lock). The icon carries the same listeners.
        val lockIcon = iconBtn(R.drawable.ic_jibo_lock, "锁定") { toast("长按锁定屏幕") }
        lockIcon.setOnLongClickListener { lockControls(); true }
        if (!Prefs.isTv) addIcon(lockIcon, first = true) // TV 无锁定语义，藏
        addIcon(iconBtn(R.drawable.ic_jibo_perf, "性能") { togglePerfHud() }.also { perfChipRef = it })
        addIcon(iconBtn(R.drawable.ic_jibo_power, "耗电") { togglePowerRecording() }.also { powerChipRef = it })
        // TV 版不设超分（Prefs.isTv 总闸恒关），芯片不出现。
        if (!Prefs.isTv) addIcon(iconBtn(R.drawable.ic_jibo_sr, "超分") { toggleSuperRes() }.also { srChipRef = it })
        // v0.16.8: the chip OPENS the tier chooser (below); the
        // plain on/off flip lives in the chooser's 「关」 row.
        addIcon(iconBtn(R.drawable.ic_jibo_enhance, "臻彩") { showEnhanceChooser() }.also { enhanceChipRef = it })
        addIcon(iconBtn(R.drawable.ic_jibo_refresh, "高刷") { toggleHighRefresh() }.also { hrChipRef = it })
        addIcon(iconBtn(R.drawable.ic_jibo_frames, "补帧") { toggleInterp() }.also { interpChipRef = it })
        iconRow.addView(View(this), LinearLayout.LayoutParams(0, 1, 1f))
        addIcon(iconBtn(R.drawable.ic_jibo_more, "更多") { showMorePanel() })
        controls.addView(iconRow)
        // Detached label/state holders for the 更多 panel.
        chipBtn(modeLabel()) { cyclePlayMode() }.also { modeChipRef = it }
        chipBtn("A-B") { cycleAbRepeat() }.also { abChipRef = it }
        chipBtn("睡眠") { showSleepDialog() }.also { sleepChipRef = it }
        chipBtn(nightLabel()) { cycleNight() }.also { nightChipRef = it }
        chipBtn("后台") { toggleBackgroundPlay() }.also { bgChipRef = it }

        val bottomRow = LinearLayout(this)
        bottomRow.orientation = LinearLayout.HORIZONTAL
        bottomRow.gravity = Gravity.CENTER_VERTICAL
        bottomRow.setPadding(dp(if (Prefs.isTv) 40 else 10), dp(2), dp(if (Prefs.isTv) 40 else 10), dp(if (Prefs.isTv) 24 else 10))
        prevBtn = chipBtn("⏮") { stepItem(-1) }
        playBtn = chipBtn("⏸") { togglePlay() }
        nextBtn = chipBtn("⏭") { stepItem(1) }
        posText = TextView(this).apply { setTextColor(Color.WHITE); textSize = 12.5f }
        durText = TextView(this).apply { setTextColor(0xFFB9C2CC.toInt()); textSize = 12.5f }
        seekBar = SeekBar(this)
        seekBar.tvFocusable(8f)
        seekBar.setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
            override fun onProgressChanged(sb: SeekBar?, progress: Int, fromUser: Boolean) {
                if (fromUser) posText.text = fmtTime(progress.toLong())
            }

            override fun onStartTrackingTouch(sb: SeekBar?) {
                scrubbing = true
            }

            override fun onStopTrackingTouch(sb: SeekBar?) {
                scrubbing = false
                val p = player ?: return
                if (prepared) {
                    p.seekTo(sb?.progress?.toLong() ?: 0L)
                    saveProgress()
                }
            }
        })
        bottomRow.addView(prevBtn)
        bottomRow.addView(playBtn, LinearLayout.LayoutParams(
            LinearLayout.LayoutParams.WRAP_CONTENT, LinearLayout.LayoutParams.WRAP_CONTENT
        ).apply { marginStart = dp(6) })
        bottomRow.addView(nextBtn, LinearLayout.LayoutParams(
            LinearLayout.LayoutParams.WRAP_CONTENT, LinearLayout.LayoutParams.WRAP_CONTENT
        ).apply { marginStart = dp(6) })
        bottomRow.addView(posText, LinearLayout.LayoutParams(
            LinearLayout.LayoutParams.WRAP_CONTENT, LinearLayout.LayoutParams.WRAP_CONTENT
        ).apply { marginStart = dp(10) })
        bottomRow.addView(seekBar, LinearLayout.LayoutParams(
            0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f
        ).apply { marginStart = dp(8); marginEnd = dp(8) })
        bottomRow.addView(durText)
        controls.addView(bottomRow)

        root.addView(controls, FrameLayout.LayoutParams(
            FrameLayout.LayoutParams.MATCH_PARENT, FrameLayout.LayoutParams.MATCH_PARENT
        ))

        // v0.14.4 play-lock badge: while locked this is the ONLY
        // thing on screen (same contract as the Exo page). Unlock is
        // symmetric — LONG-press; a short tap only explains.
        unlockBtn = chipBtn("已锁定 · 长按解锁") { toast("长按解锁") }
        unlockBtn.textSize = 12f
        unlockBtn.alpha = 0.85f
        unlockBtn.setOnLongClickListener { unlockControls(); true }
        unlockBtn.visibility = View.GONE
        root.addView(unlockBtn, FrameLayout.LayoutParams(
            FrameLayout.LayoutParams.WRAP_CONTENT, FrameLayout.LayoutParams.WRAP_CONTENT,
            Gravity.END or Gravity.CENTER_VERTICAL
        ).apply { rightMargin = dp(14) })

        setContentView(root)
        benchInit()
        refreshChipStates()
    }

    private var speedChipRef: TextView? = null
    private var scrubbing = false

    // ---------------------------------------------------------------
    // v0.14.4: chip states + speed popup + play mode (Exo parity)
    // ---------------------------------------------------------------

    /** Same visual rule as the Exo page: an active chip wears the
     * theme's primary; the rest stay on the flat translucent fill. */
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
            bg.setColor(0xB33A4249.toInt())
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
        setChipActive(sleepChipRef, sleepDeadlineMs > 0 || sleepAfterCurrent)
        setChipActive(abChipRef, abA >= 0)
        setChipActive(nightChipRef, nightLevel > 0)
        setChipActive(bgChipRef, bgPlayOn)
        setChipActive(perfChipRef, perfHudOn)
        setChipActive(powerChipRef, powerRecording)
        setChipActive(modeChipRef, playMode != 0)
        setChipActive(srChipRef, Prefs.mpvSuperRes(this))
        setChipActive(enhanceChipRef, Prefs.mpvEnhance(this))
        enhanceChipRef?.text =
            if (Prefs.mpvEnhance(this)) "臻彩·" + enhTiers[Prefs.mpvEnhanceTier(this).coerceIn(0, 2)].label
            else "臻彩"
        setChipActive(hrChipRef, Prefs.frameRateMatch(this))
        setChipActive(interpChipRef, Prefs.mpvInterp(this))
    }

    // v0.15.8: smart-chain state — the thermal step-down rung
    // (bumped by the perf sampler while the SoC runs hot) and the
    // last applied chain's key, so re-applies log only on change.
    // v0.15.9: a second, independent rung — dropped frames — plus
    // the last thermal change's timestamp for the anti-flap dwell.
    // The ladder indexes by the MAX of the two rungs: either
    // signal alone can shed load, neither can mask the other.
    @Volatile private var srThermalOffset = 0
    @Volatile private var srDropOffset = 0
    // v0.15.82 chain v3: per-file latches for the bitrate
    // defence verdict and the passive-learning start offset,
    // plus the open learning segment's bookkeeping. All reset
    // in onPrepared with the other per-file SR state.
    @Volatile private var srLowBitrate = false
    @Volatile private var srBitrateChecked = false
    @Volatile private var srLearnApplied = false
    @Volatile private var learnFileKey = ""
    @Volatile private var learnKey = ""
    @Volatile private var learnSegPlayMs = 0L
    @Volatile private var learnSegBad = false
    @Volatile private var learnMisBase = -1L
    @Volatile private var learnLastTickMs = 0L
    // v0.15.83 startup-stall watchdog (per file): done
    // latch, the uri its one shot was spent on, and the
    // no-progress clock.
    @Volatile private var wdDone = false
    @Volatile private var wdFiredForUri = ""
    @Volatile private var wdLastProgressMs = 0L
    @Volatile private var wdLastPosSec = 0.0
    // v0.15.50 (audit C3): the drop rung used to have no dwell —
    // borderline content could flip the chain every ~30 s, and
    // every flip recompiles the Anime4K shaders (~1 s stutter).
    // Any drop-offset change now starts a 20 s dwell.
    @Volatile private var srDropChangedMs = 0L
    // v0.15.50 (audit C4): one-shot chain rebuild when the tier
    // verdict lands mid-playback (see maybeThermalStepDown).
    private var srCensusRebuildDone = false
    @Volatile private var srLastChangeMs = 0L
    // v0.15.24: sustained-heat episode for thermal step-ups —
    // the demanded rung whose line the SoC has been over since
    // srHotSinceMs (0 = no episode running).
    @Volatile private var srHotSinceMs = 0L
    @Volatile private var srHotTarget = 0
    // v0.15.38 anti-flap: rolling SoC window the thermal rung
    // steers on, and the recovery sustain timer (fast down,
    // slow up — see maybeThermalStepDown).
    private val srSocWindow = ArrayDeque<Float>()
    @Volatile private var srCoolSinceMs = 0L

    /** v0.15.47: when the cool-sustain froze for a pause —
     * on resume the arming time shifts forward by the paused
     * span, so the 90 s counts playing time only. */
    @Volatile private var srCoolPausedAtMs = 0L
    private var dropLastCount = -1L
    private var dropLastCheckMs = 0L
    private var dropCalmWindows = 0
    private var srChainKey: String = ""
    /** Raw chain (no Clamp prefix) currently applied — the smart
     * scheduler's cost model reads the chain's weight from it. */
    private var srAppliedNames: List<String> = emptyList()

    // v0.15.54 至臻色彩 state: the applied enhance chain's key
    // (log-on-change, same rule as srChainKey), the file the
    // HDR-skip line was already logged for (once per file), the
    // pending flag while mpv has not published video-params
    // yet, and the deband latch so property sets only fire on
    // transitions.
    private var enhChainKey: String = ""
    private var enhHdrSkipKey: String = ""
    @Volatile private var enhHdrPending = false
    private var enhDebandApplied = false
    private val enhShaderNames = listOf(
        "Jibo_Enhance_Color.glsl", "Jibo_Enhance_CAS.glsl"
    )

    // v0.15.60 至臻色彩三档: named content presets (user call
    // 2026-11-03 — presets are allowed, free-form sliders are
    // not). Deband stays 1 pass / grain 4 on every tier; only
    // the color-hook numbers and CAS strength move.
    private data class EnhTier(
        val label: String,
        val vibrance: String,
        val scurve: String,
        val cas: String
    )

    private val enhTiers = listOf(
        EnhTier("通用", "0.22", "0.05", "0.5"),
        EnhTier("动漫", "0.30", "0.05", "0.65"),
        EnhTier("真人", "0.15", "0.08", "0.45")
    )

    /** Shader paths for the CURRENT 臻彩 tier. Tier 0 (通用)
     * is the pristine extracted pair, byte-identical to the
     * v0.15.58 field-verified files. Tiers 1/2 are derived at
     * extraction time from the pristine APK assets by moving
     * exactly three #define numbers; the derived copies live
     * in their own version-stamped dir, so APK assets stay
     * pristine and a stale derived copy can never survive an
     * upgrade. Any derivation failure falls back to tier 0. */
    private fun enhanceShaderPaths(): List<String> {
        val tier = Prefs.mpvEnhanceTier(this).coerceIn(0, 2)
        if (tier == 0) return extractShaderFiles(enhShaderNames, "enhance")
        val t = enhTiers[tier]
        return try {
            val vc = packageManager.getPackageInfo(packageName, 0).versionCode
            val dir = java.io.File(filesDir, "enhance_t$tier")
            val stamp = java.io.File(dir, ".ver")
            val want = "$vc:t1"
            if (!dir.exists()) dir.mkdirs()
            if (!stamp.exists() || stamp.readText().trim() != want) {
                for (name in enhShaderNames) {
                    var text = assets.open("enhance/$name")
                        .bufferedReader().use { it.readText() }
                    text = when (name) {
                        "Jibo_Enhance_Color.glsl" -> {
                            val r = text
                                .replace(
                                    "#define VIBRANCE 0.22",
                                    "#define VIBRANCE ${t.vibrance}"
                                )
                                .replace(
                                    "#define SCURVE_S 0.05",
                                    "#define SCURVE_S ${t.scurve}"
                                )
                            require(
                                r.contains("#define VIBRANCE ${t.vibrance}") &&
                                    r.contains("#define SCURVE_S ${t.scurve}")
                            ) { "anchor miss in $name" }
                            r
                        }
                        else -> {
                            val r = text.replace(
                                "#define SHARPENING 0.5",
                                "#define SHARPENING ${t.cas}"
                            )
                            require(r.contains("#define SHARPENING ${t.cas}")) {
                                "anchor miss in $name"
                            }
                            r
                        }
                    }
                    java.io.File(dir, name).writeText(text)
                }
                stamp.writeText(want)
                DiagLog.log(
                    "播放",
                    "臻彩${t.label}档着色器已派生（vibrance ${t.vibrance} / S曲线 ${t.scurve} / CAS ${t.cas}）"
                )
            }
            enhShaderNames.map { java.io.File(dir, it).absolutePath }
        } catch (e: Exception) {
            DiagLog.log("播放", "臻彩分档派生失败，回退通用档：${e.message}")
            extractShaderFiles(enhShaderNames, "enhance")
        }
    }

    // v0.15.13: the smart arbiter — one brain over three hands
    // （超分 chain / 补帧 / GPU clock). The clock loop here is
    // deliberately SLOWER than the quality loops above (the
    // DRS×DVFS co-design rule: two fast loops destabilise each
    // other), up-steps are dwell-gated, and dropped frames are
    // ATTRIBUTED before anything moves: saturated GPU → raise
    // the clock; unsaturated → the chain/interp side sheds (the
    // drop rung above, then interpolation — it multiplies every
    // other cost by the refresh rate).
    @Volatile private var smartOn = false
    private var smartLastChangeMs = 0L
    private var smartCalmWindows = 0
    private var smartDropWindows = 0
    private var smartDropLastCount = -1L
    private var smartDropLastMs = 0L
    // v0.15.38 attribution baselines: decoder-drop and mistimed
    // counters sampled alongside the vo-drop counter so each 5 s
    // window can be classified before the arbiter acts on it.
    private var smartDecLastCount = -1L
    private var smartMisLastCount = -1L
    private var smartAttribKey = ""
    private var smartPausedFloor = false
    private var interpShed = false
    private var interpShedMs = 0L

    private fun srOffset(): Int = maxOf(srThermalOffset, srDropOffset)

    /** The weak-GPU tier predicate — ONE definition, shared
     * by the v0.15.24 SR thermal rung (thresholds shift +4 °C)
     * and the v0.15.34 smart-chain start cap: a censused top
     * of 1..900 MHz marks the weaker GPU class. 0 = no census
     * yet → standard tier (not weak). */
    private fun weakGpu(): Boolean = GpuBoost.gpuMaxFreqMhz() in 1..900

    /** v0.15.34: set by superResChain() when the weak-GPU
     * start cap reshaped the smart ladder, so applySuperRes
     * can log the cap alongside the chain line (once per
     * chain change, not per apply). */
    @Volatile private var srStartCapped = false

    /** v0.15.53: set by superResChain() when the ≥50 fps
     * ladder was used, so applySuperRes can log the tier
     * alongside the chain line (mirrors [srStartCapped]);
     * [srFpsTierApplied] records the tier the running chain
     * was actually built with (superResChain is the only
     * writer) so maybeThermalStepDown can rebuild once when
     * a late-resolving frame rate disagrees with it. */
    @Volatile private var srFpsTier = false
    @Volatile private var srFpsTierApplied = false
    @Volatile private var srFpsValue = 0.0

    /** v0.15.34 weak-GPU start cap for the SMART chain: the
     * reactive rungs (thermal / drop step-downs) only shed
     * load AFTER it hurts; a weak GPU should not have to
     * climb down from a flagship first rung first. Mapping,
     * applied per rung, order preserved: every ×2 upscale
     * component drops out (the rung becomes its Restore-only
     * form), L models degrade to M models, duplicate
     * components within a rung collapse, and rungs that end
     * up identical collapse too. Net effect on a weak GPU:
     * 1080p starts at [Restore_M] instead of
     * [Restore_L + Upscale_x2_L]. Strong GPUs never see this
     * — their ladder is returned untouched, and 拉满 mode
     * returns before the ladder is even built. */
    private fun capChainForWeakGpu(ladder: List<List<String>>): List<List<String>> {
        val out = mutableListOf<List<String>>()
        for (rung in ladder) {
            val mapped = rung
                .filter { !it.contains("Upscale") }
                .map {
                    it.replace("Restore_CNN_Soft_L", "Restore_CNN_Soft_M")
                        .replace("Restore_CNN_L", "Restore_CNN_M")
                }
                .distinct()
            if (mapped !in out) out += mapped
        }
        return out
    }

    private fun extractShaderFiles(
        names: List<String>,
        assetDir: String = "anime4k"
    ): List<String> {
        val dir = java.io.File(filesDir, assetDir)
        dir.mkdirs()
        // v0.15.56: extraction used to be write-once (exists -> skip),
        // so a shipped shader fix never reached a device that had
        // already extracted the old copy: the 0.15.55 CAS strict-
        // syntax fix sat verified inside the APK while the phone
        // kept compiling the 0.15.54 file (field black-screen case,
        // two identical failures). Refresh the whole directory
        // whenever the app version changes; the .ver stamp is the
        // same pattern DeviceProfile uses for its census.
        val vc = try {
            val pi = packageManager.getPackageInfo(packageName, 0)
            if (android.os.Build.VERSION.SDK_INT >= 28) pi.longVersionCode
            else @Suppress("DEPRECATION") pi.versionCode.toLong()
        } catch (_: Exception) { 0L }
        val stamp = java.io.File(dir, ".ver")
        val fresh = try {
            stamp.exists() && stamp.readText().trim() == vc.toString()
        } catch (_: Exception) { false }
        val out = names.map { name ->
            val target = java.io.File(dir, name)
            if (!fresh || !target.exists()) {
                assets.open("$assetDir/$name").use { input ->
                    target.outputStream().use { input.copyTo(it) }
                }
            }
            target.absolutePath
        }
        if (!fresh) {
            try { stamp.writeText(vc.toString()) } catch (_: Exception) { }
        }
        if (assetDir == "anime4k") {
            if (!Prefs.shaderPatchEnabled(this) && !patchUserOffLogged) {
                patchUserOffLogged = true
                DiagLog.log("性能", "精度改写：用户已关闭，使用原始着色器")
            }
            if (Prefs.shaderPatchEnabled(this) &&
                Prefs.shaderPatchFailedVer(this) != ShaderPatch.PATCH_VERSION &&
                !shaderPatchGpuOk() && !patchGateLogged
            ) {
                patchGateLogged = true
                DiagLog.log("性能", "精度改写：GPU 家族未确认（门控未过），使用原始着色器")
            }
            if (shaderPatchActive()) {
                return patchedShaderPaths(names, vc)
            }
        }
        return out
    }

    /** Precision rewrite gate (v0.15.59): patched Anime4K copies are
     * used only on GPU families the fleet has evidence for — MTK
     * (Mali, /proc/gpufreq* present) or Qualcomm (kgsl devfreq).
     * Unknown GPUs keep pristine shaders; a patch version whose
     * rewritten shaders failed the on-device compile assertion is
     * disabled for that version (Prefs.shaderPatchFailedVer).
     * v0.15.66 adds the user master switch (Prefs.shaderPatchEnabled)
     * — the escape for silent colour shift/banding the compile
     * assertion cannot see. */
    private fun shaderPatchActive(): Boolean =
        Prefs.shaderPatchEnabled(this) &&
            Prefs.shaderPatchFailedVer(this) != ShaderPatch.PATCH_VERSION &&
            shaderPatchGpuOk()

    private fun shaderPatchGpuOk(): Boolean = try {
        if (java.io.File("/proc/gpufreq").exists() ||
            java.io.File("/proc/gpufreqv2").exists() ||
            (java.io.File("/sys/class/devfreq").list()
                ?.any { it.contains("kgsl") } ?: false)
        ) {
            true
        } else {
            // v0.15.85: Motorola A12 field case (Edge S, 2026-11-05)
            // — SELinux hides /sys/class/devfreq from the app
            // process, so the kgsl listing above never fires even
            // though the root channel proved the node long ago
            // (the precision rewrite silently never engaged and
            // the 870 test measured pristine shaders). Accept the
            // evidences the app already holds: the kgsl sysfs
            // class itself, or a DeviceProfile winner read off a
            // Qualcomm node (kgsl busy counter / gpu_clock).
            java.io.File("/sys/class/kgsl").exists() ||
                DeviceProfile.current(this)?.let { prof ->
                    listOfNotNull(prof.gpuFreq?.source, prof.gpuLoad?.source)
                        .any { it.contains("kgsl") || it.contains("gpu_clock") }
                } ?: false
        }
    } catch (_: Exception) { false }

    private val srShaderAll = listOf(
        "Anime4K_Clamp_Highlights.glsl",
        "Anime4K_Restore_CNN_L.glsl",
        "Anime4K_Restore_CNN_M.glsl",
        "Anime4K_Restore_CNN_Soft_L.glsl",
        "Anime4K_Restore_CNN_Soft_M.glsl",
        "Anime4K_Restore_CNN_VL.glsl",
        "Anime4K_Upscale_CNN_x2_L.glsl",
        "Anime4K_Upscale_CNN_x2_M.glsl",
        "Anime4K_Upscale_CNN_x2_VL.glsl"
    )

    /** Derived patched copies of the Anime4K set, keyed by
     * (app version, patch version) in their own .ver stamp.
     * Sources are always the pristine APK assets, never the
     * extracted copies. */
    private fun patchedShaderPaths(names: List<String>, vc: Long): List<String> {
        val dir = java.io.File(filesDir, "anime4k_patched")
        dir.mkdirs()
        val stamp = java.io.File(dir, ".ver")
        val want = "$vc:${ShaderPatch.PATCH_VERSION}"
        val fresh = try {
            stamp.exists() && stamp.readText().trim() == want
        } catch (_: Exception) { false }
        if (!fresh) {
            for (f in srShaderAll) {
                val src = assets.open("anime4k/$f").bufferedReader().readText()
                java.io.File(dir, f).writeText(ShaderPatch.optimize(f, src))
            }
            try { stamp.writeText(want) } catch (_: Exception) { }
            DiagLog.log(
                "性能",
                "精度改写：${srShaderAll.size} 个超分着色器已改写" +
                    "（mediump 注入＋CReLU 采样合并，patch v${ShaderPatch.PATCH_VERSION}）"
            )
        }
        return names.map { n ->
            val pf = java.io.File(dir, n)
            if (pf.exists()) pf.absolutePath
            else java.io.File(filesDir, "anime4k/$n").absolutePath
        }
    }

    /** Precision-rewrite compile assertion: armed whenever a chain
     * built from patched shaders is applied. A shader error drained
     * after the arm convicts the rewrite on this device — the patch
     * version is disabled persistently and the chain is re-applied
     * from pristine shaders. 15 quiet seconds pass the check. */
    private var patchAssertArmMs = 0L
    private var patchAssertBaseErrAt = 0L
    private var patchAssertDone = true
    private var patchPassLogged = false
    private var patchUserOffLogged = false
    private var patchGateLogged = false

    /** v0.15.61 background-black self-heal watch: the canonical
     * VO stand-down (MpvEngine.setDisplay) prevents the wedge on
     * paths that go through the surface callbacks, but returns
     * from background-play/PiP can re-attach outside that order.
     * If mpv still reports a GPU-context init failure AFTER the
     * latest surface attach while we hold a surface, force one
     * full detach→attach cycle (the engine replays its VO
     * restore inside it). Capped at 2 per session, 10 s apart,
     * every trigger logged. */
    private var lastSurfaceCreatedMs = 0L
    private var voHealSeenErrorMs = 0L
    private var voHealAttempts = 0
    private var voHealLastMs = 0L

    private fun maybeVoSelfHeal() {
        val p = player ?: return
        val err = p.voContextErrorAtMs
        if (err == 0L || err == voHealSeenErrorMs) return
        voHealSeenErrorMs = err
        val holder = surfaceHolder ?: return
        if (err < lastSurfaceCreatedMs) return
        val now = android.os.SystemClock.uptimeMillis()
        if (voHealAttempts >= 2 || now - voHealLastMs < 10_000L) return
        voHealAttempts++
        voHealLastMs = now
        DiagLog.log("播放", "MPV VO 自愈：上下文初始化失败（重挂之后），强制重挂 #$voHealAttempts")
        try {
            p.setDisplay(null)
            p.setDisplay(holder)
        } catch (_: Exception) {
        }
    }

    private fun armPatchAssert() {
        try { player?.drainMpvLog() } catch (_: Exception) { }
        patchAssertBaseErrAt = player?.shaderErrorAtMs ?: 0L
        patchAssertArmMs = android.os.SystemClock.uptimeMillis()
        patchAssertDone = false
    }

    private fun maybePatchSelfCheck() {
        if (patchAssertDone) return
        val p = player ?: return
        if (p.shaderErrorAtMs != patchAssertBaseErrAt) {
            patchAssertDone = true
            Prefs.setShaderPatchFailedVer(this, ShaderPatch.PATCH_VERSION)
            DiagLog.log(
                "性能",
                "精度改写自检失败：改写着色器编译报错，已回退原始版" +
                    "（patch v${ShaderPatch.PATCH_VERSION} 在本机停用）"
            )
            toast("精度改写自检失败，已回退原始着色器")
            applySuperRes()
            return
        }
        if (android.os.SystemClock.uptimeMillis() - patchAssertArmMs > 15_000L) {
            patchAssertDone = true
            if (!patchPassLogged) {
                patchPassLogged = true
                DiagLog.log(
                    "性能",
                    "精度改写自检通过：改写着色器上链 15 秒无编译报错"
                )
            }
        }
    }

    /** v0.15.8 smart super-resolution: the Anime4K chain is
     * COMPOSED from the source size — the desktop Anime4K/madVR
     * practice (per-resolution chains), automated. The old fixed
     * chain (Restore_VL + Upscale_x2_VL for everything) rendered
     * 4K sources internally at 8K into a 2.7K panel and paid VL
     * prices for SD content. Ladders, stepped down by
     * [srThermalOffset] while the SoC runs hot:
     *  - ≤650p: double pass (the desktop presets' A+A pattern —
     *    Restore+Upscale twice, ×4 total) → single pass →
     *    [Restore_L] → [Restore_M] → off
     *  - ≤1200p: [Restore_L + Upscale_x2_L] → [Restore_L] →
     *    [Restore_M] → off
     *  - 1440p class: [Restore_L] → [Restore_M] → off
     *  - 4K class: [Restore_M] → off
     * An unreadable size takes the middle (1080p-class) ladder. */
    private fun superResChain(): Pair<String, List<String>> {
        // 拉满 mode (user's squeeze档): the heaviest VL chain at
        // EVERY size — 4K included (internal 8K render) — and no
        // thermal step-down. His machine, his call; the settings
        // copy says plainly where the extra compute goes.
        if (Prefs.mpvSuperResMode(this) == 1) {
            srStartCapped = false // 拉满 is never capped
            srFpsTier = false // 拉满 is never fps-tiered either
            return "拉满" to listOf(
                "Anime4K_Restore_CNN_VL.glsl",
                "Anime4K_Upscale_CNN_x2_VL.glsl"
            )
        }
        val (w, h) = try { player?.videoSizeLive() ?: (0 to 0) } catch (_: Exception) { 0 to 0 }
        val effH = if (h > 0) h else 1080
        // v0.15.53: fps-aware ladder. Anime4K's own budget math
        // gives 60 fps content a 16 ms/frame processing budget
        // (41 ms at 24 fps), and every CNN size step doubles
        // shader time — a height-only ladder hands 720p60 the
        // 24 fps chain ([Restore_L + Upscale_x2_L]), the VO
        // misses its presentation slots, and the compositor
        // papers over the gaps by repeating frames: visible
        // judder with clean mpv drop counters (field case
        // 2026-11-03, desktop mpv has the same behaviour). At
        // ≥50 fps the CNN tier drops one size — the x2 upscale
        // survives, at M — roughly halving CNN time per the
        // doubling rule. Unknown rate (0) keeps the height
        // ladder; maybeThermalStepDown rebuilds once it lands.
        val fps = try { player?.let { frameRateFps(it) } ?: 0.0 } catch (_: Exception) { 0.0 }
        val fpsTier = fps >= 50.0
        srFpsTier = fpsTier
        srFpsTierApplied = fpsTier
        srFpsValue = fps
        // v0.15.82 bitrate defence verdict: once per file,
        // from the whole-file average (size x 8 / duration —
        // the only open-time signal the ecosystem has ever
        // shipped; mpv's video-bitrate is a trailing
        // keyframe estimate and unfit here). Latched only
        // once size AND duration are both readable; no
        // verdict leaves the chain exactly as it was.
        if (!srBitrateChecked && w > 0 && h > 0 && fps > 0.0) {
            try {
                val pp = player
                val sizeB = pp?.fileSizeBytes() ?: -1L
                val durS = (pp?.duration ?: -1L) / 1000.0
                if (sizeB > 0L && durS > 0.0) {
                    srBitrateChecked = true
                    val bpp = PureSr.bppOf(sizeB, durS, w, h, fps)
                    if (PureSr.isLowBitrate(bpp)) {
                        srLowBitrate = true
                        DiagLog.log(
                            "播放",
                            "码率防御：平均 ${(sizeB * 8.0 / durS / 1000.0).toInt()} kbps · bpp " +
                                "%.3f".format(bpp) + " 偏低 → deband 开" +
                                if (effH <= 650 && !fpsTier) "、≤650p 去双遍" else ""
                        )
                    }
                }
            } catch (_: Exception) {
            }
        }
        val ladder: List<List<String>> = if (fpsTier) {
            when {
                effH <= 1200 -> listOf(
                    listOf("Anime4K_Restore_CNN_M.glsl", "Anime4K_Upscale_CNN_x2_M.glsl"),
                    listOf("Anime4K_Restore_CNN_M.glsl"),
                    emptyList()
                )
                else -> listOf(
                    listOf("Anime4K_Restore_CNN_M.glsl"),
                    emptyList()
                )
            }
        } else when {
            effH <= 650 -> listOf(
                listOf(
                    "Anime4K_Restore_CNN_L.glsl", "Anime4K_Upscale_CNN_x2_L.glsl",
                    "Anime4K_Restore_CNN_L.glsl", "Anime4K_Upscale_CNN_x2_L.glsl"
                ),
                listOf("Anime4K_Restore_CNN_L.glsl", "Anime4K_Upscale_CNN_x2_L.glsl"),
                listOf("Anime4K_Restore_CNN_L.glsl"),
                listOf("Anime4K_Restore_CNN_M.glsl"),
                emptyList()
            )
            effH <= 1200 -> listOf(
                listOf("Anime4K_Restore_CNN_L.glsl", "Anime4K_Upscale_CNN_x2_L.glsl"),
                listOf("Anime4K_Restore_CNN_L.glsl"),
                listOf("Anime4K_Restore_CNN_M.glsl"),
                emptyList()
            )
            effH <= 1500 -> listOf(
                listOf("Anime4K_Restore_CNN_L.glsl"),
                listOf("Anime4K_Restore_CNN_M.glsl"),
                emptyList()
            )
            else -> listOf(
                listOf("Anime4K_Restore_CNN_M.glsl"),
                emptyList()
            )
        }
        // v0.15.62 (SR v2 step 1, user-approved A+B):
        // A — Soft character: smart ladders run the upstream
        // Restore_CNN_Soft variants. The standard Restore nets
        // are trained to aggressive targets and read as "a
        // sharpening filter" on near-native content (owner's
        // field verdict; Bilibili's Anime4K comparisons say the
        // same); the Soft nets draw the same lines with less
        // bite. 拉满 above keeps the standard VL net — that
        // mode's whole point is no compromise.
        // v0.15.82: on a low-bitrate verdict the ≤650p A+A
        // double pass loses its top rung — upstream is
        // explicit that a second Restore pass on degraded
        // sources amplifies ringing and banding.
        val ladderEff = if (srLowBitrate && ladder.size > 1 &&
            ladder.first().size >= 4
        ) ladder.drop(1) else ladder
        val softLadder = ladderEff.map { rung ->
            rung.map {
                it.replace("Restore_CNN_L", "Restore_CNN_Soft_L")
                    .replace("Restore_CNN_M", "Restore_CNN_Soft_M")
            }
        }
        // B — ratio-aware cropping: when the source is already
        // near the panel's long edge, the ×2 stage renders 4×
        // the pixels to win almost nothing — strip it and keep
        // Restore only. True low-res keeps the full chain.
        // Unknown width keeps everything (conservative).
        // v0.15.63: the gate splits by frame rate (owner's
        // call): high-fps content gates at 1.3 — its 16 ms
        // budget buys smoothness, and at 60 fps the ×2's fine
        // detail is motion-masked anyway; low-fps content
        // gates at 1.15 — its 41 ms budget can afford the ×2,
        // and paused-frame line quality is exactly where the
        // eye collects on it (24 fps anime is the home case).
        val panelLong = try {
            val dm = resources.displayMetrics
            maxOf(dm.widthPixels, dm.heightPixels)
        } catch (_: Exception) { 0 }
        val ratio = if (w > 0 && panelLong > 0) {
            panelLong.toFloat() / w.toFloat()
        } else 0f
        val ratioGate = if (fpsTier) 1.3f else 1.15f
        var ratioStripped = false
        val ratioLadder = if (ratio > 0f && ratio < ratioGate) {
            val mapped = softLadder
                .map { rung -> rung.filter { !it.contains("Upscale") } }
                .distinct()
            ratioStripped = mapped != softLadder
            mapped
        } else softLadder
        // v0.15.34: weak GPUs start from a capped ladder (see
        // capChainForWeakGpu) BEFORE the thermal/drop offsets
        // index into it — the offsets then step down within
        // the capped ladder as usual.
        val effLadder = if (weakGpu()) capChainForWeakGpu(ratioLadder)
            else ratioLadder
        srStartCapped = effLadder != ratioLadder
        // v0.15.82 passive learning: once per file, with the
        // real size in hand, look this chain class up in the
        // on-device ledger. A class that historically
        // struggled on THIS device starts one rung down
        // (seeded into the drop offset, so the live dwell /
        // calm-recovery machinery treats it as its own).
        if (!srLearnApplied && h > 0) {
            srLearnApplied = true
            val lkey = PureSr.chainCategory(
                effLadder.firstOrNull() ?: emptyList()
            ) + "×" + PureSr.heightClassOf(effH) + "×" +
                (if (fpsTier) "高帧" else "低帧")
            learnFileKey = lkey
            try {
                val lo = SrLearn.startOffset(this, lkey)
                if (lo > srDropOffset) {
                    srDropOffset = lo
                    DiagLog.log(
                        "性能",
                        "超分学习：$lkey 历史吃力（样本 " +
                            "${SrLearn.sampleCount(this, lkey)}，坏账 " +
                            "${SrLearn.badCount(this, lkey)}），起步让一档"
                    )
                }
            } catch (_: Exception) {
            }
        }
        val off = srOffset()
        val rung = effLadder[off.coerceIn(0, effLadder.lastIndex)]
        val label = (if (h > 0) "${h}p" else "未知尺寸→1080p 档") +
            (if (off > 0) " · 让档 $off" else "") +
            (if (fpsTier) " · ${trimNum(fps)}fps 档" else "") +
            (if (ratioStripped) " · 倍率 ${trimNum(ratio.toDouble())} 只还原" else "") +
            (if (srLowBitrate) " · 低码率" else "")
        return label to rung
    }

    private fun applySuperRes() {
        val on = Prefs.mpvSuperRes(this)
        try {
            if (!on) {
                // The glsl-shaders list has ONE writer — this
                // function. With SR off, 至臻色彩 (mutually
                // exclusive with SR) may still own the list, so
                // route there instead of clearing: the two
                // shader sets can never compose on one list.
                if (Prefs.mpvEnhance(this)) {
                    applyEnhance()
                } else {
                    player?.setSuperRes(emptyList())
                    setEnhanceStage(false)
                    enhChainKey = ""
                    enhHdrPending = false
                }
                srChainKey = ""
                srAppliedNames = emptyList()
                srStartCapped = false
                srFpsTier = false
                return
            }
            // SR owns the shader list: the enhance CHAIN
            // stands down — defense in depth behind the toggle
            // layer's pref clearing. (The deband STAGE is a
            // separate switch, decided after the chain below.)
            enhChainKey = ""
            enhHdrPending = false
            val (label, rawNames) = superResChain()
            // v0.15.82: on a low-bitrate verdict the deband
            // stage rides along WITH SR (same 1-iteration /
            // grain-4 settings as the enhance stage): banding
            // is the low-bitrate artifact the Soft restore
            // cannot fix. Otherwise the stage stands down —
            // SR never shares it with a clean source. The
            // latch keeps property writes on transitions.
            setEnhanceStage(srLowBitrate && rawNames.isNotEmpty())
            // v0.15.8 (borrowed from the mature open-source chains —
            // XiaoMiao's Anime4KManager and the official presets):
            // every active chain starts with Clamp_Highlights, which
            // keeps the CNN stages from ringing / blowing out bright
            // areas.
            val names = if (rawNames.isEmpty()) rawNames
                else listOf("Anime4K_Clamp_Highlights.glsl") + rawNames
            srAppliedNames = rawNames
            player?.setSuperRes(extractShaderFiles(names))
            if (names.isNotEmpty() && shaderPatchActive()) armPatchAssert()
            val key = names.joinToString("|") + "#${srOffset()}"
            if (key != srChainKey) {
                srChainKey = key
                if (srStartCapped) {
                    DiagLog.log(
                        "性能",
                        "超分起步封顶：弱 GPU（顶频 ${GpuBoost.gpuMaxFreqMhz()}MHz），智能链已封顶"
                    )
                }
                if (srFpsTier) {
                    DiagLog.log(
                        "性能",
                        "超分帧率档：片源 ${trimNum(srFpsValue)} fps ≥ 50，智能链 CNN 降一档（帧时预算）"
                    )
                }
                DiagLog.log(
                    "播放",
                    "MPV 超分链：$label → " +
                        if (names.isEmpty()) "关"
                        else names.joinToString(" + ") {
                            it.removePrefix("Anime4K_").removeSuffix(".glsl")
                        }
                )
            }
        } catch (_: Exception) {
        }
    }

    /** v0.15.54 deband stage latch: property sets fire only on
     * transitions (applySuperRes/applyEnhance run often). */
    private fun setEnhanceStage(on: Boolean) {
        if (on == enhDebandApplied) return
        enhDebandApplied = on
        try {
            player?.setDeband(on)
        } catch (_: Exception) {
        }
    }

    /** v0.15.54 至臻色彩 apply — the standalone enhancement
     * chain: built-in deband (1 iteration, grain 4) → fused
     * vibrance 0.22 + S-curve 0.05 color hook (MAIN) → CAS 0.5
     * (OUTPUT). Called ONLY from applySuperRes (the single
     * glsl-shaders writer), and only when SR is off; the SR
     * check below is the defensive second wall, so the two
     * chains can never compose even if both prefs were on.
     * HDR/Dolby Vision content is skipped outright — the CAS
     * port linearizes assuming an sRGB OUTPUT stage. While
     * mpv has not published video-params the verdict is
     * "unknown": nothing applies yet and the sampler tick
     * re-calls via [maybeEnhanceLateApply]. */
    private fun applyEnhance() {
        try {
            val p = player ?: return
            if (Prefs.mpvSuperRes(this) || !Prefs.mpvEnhance(this)) {
                p.setSuperRes(emptyList())
                setEnhanceStage(false)
                enhChainKey = ""
                enhHdrPending = false
                return
            }
            when (p.hdrContentState()) {
                null -> enhHdrPending = true
                true -> {
                    enhHdrPending = false
                    p.setSuperRes(emptyList())
                    setEnhanceStage(false)
                    enhChainKey = ""
                    val uri = currentUri()
                    if (uri != enhHdrSkipKey) {
                        enhHdrSkipKey = uri
                        DiagLog.log("播放", "极臻色彩：HDR/杜比内容，自动跳过")
                    }
                }
                false -> {
                    enhHdrPending = false
                    val tierIdx = Prefs.mpvEnhanceTier(this).coerceIn(0, 2)
                    val tier = enhTiers[tierIdx]
                    p.setSuperRes(enhanceShaderPaths())
                    setEnhanceStage(true)
                    val key = "t$tierIdx|" + enhShaderNames.joinToString("|")
                    if (key != enhChainKey) {
                        enhChainKey = key
                        DiagLog.log(
                            "播放",
                            "极臻色彩链（${tier.label}）：deband(1,grain4) + 色彩（vibrance ${tier.vibrance} / S曲线 ${tier.scurve}） + CAS ${tier.cas}"
                        )
                    }
                }
            }
        } catch (_: Exception) {
        }
    }

    /** Sampler-tick companion to [applyEnhance]: while the
     * HDR verdict is still pending (fresh file, params not up
     * yet), keep re-asking until it lands. */
    private fun maybeEnhanceLateApply() {
        if (!enhHdrPending) return
        if (!Prefs.mpvEnhance(this) || Prefs.mpvSuperRes(this)) {
            enhHdrPending = false
            return
        }
        applyEnhance()
    }

    /** v0.15.8: thermal step-down for the smart chain — the 1s
     * perf sampler feeds this while 超分 is on. Steps up at
     * 58/63 °C SoC.
     * v0.15.9 anti-flap: the 0.15.8 field run oscillated 0→1→0→1
     * inside 30 seconds — the chain's own load swings SoC by ~6 °C
     * across the old 54–58 °C band (heavier chain → hotter → step
     * down → cooler → release → heavier chain…). Two fixes: the
     * release line drops to 50 °C (band now 50–58, wider than the
     * load swing), and every rung change holds a minimum dwell of
     * ~30 s via [srLastChangeMs].
     * v0.15.24 device tiers + patience (user call, from the LG
     * field log): those lines were calibrated on the K70
     * flagship, but the SD845 unit's SoC reading crosses them
     * within seconds of chain start — smart SR there lived
     * permanently on its lowest rung, which reads as "the
     * feature does nothing". Two changes: (1) when the censused
     * GPU top is ≤900 MHz — a genuinely weaker GPU class,
     * measured, never model-matched — every line shifts +4 °C;
     * (2) a step UP now needs the heat to SUSTAIN above the
     * line for 15 s, so open-time shader-compile spikes wash
     * out on both tiers. The drop rung is untouched — it still
     * reacts immediately to real frame distress.
     * v0.15.38 anti-flap: decisions run on a ~10-sample rolling
     * mean of the SoC value, and recovery is deliberately much
     * slower than tripping (one rung at a time; the mean must
     * sit 6°C under the old recovery line for 90 s, with a
     * 120 s minimum since the last change) — on the SD870 the
     * old symmetric rules sawtoothed the single-rung capped
     * chain off/on every ~30 s. */
    private fun maybeThermalStepDown(snap: PerfSampler.Snap) {
        if (!Prefs.mpvSuperRes(this)) return
        if (Prefs.mpvSuperResMode(this) == 1) return // 拉满：不让档
        val rawSoc = snap.thermals["SoC"] ?: return
        // v0.15.38: steer on the rolling mean (see the doc
        // comment above) so one spiky hotspot reading cannot
        // bang the chain off and on.
        srSocWindow.addLast(rawSoc)
        while (srSocWindow.size > 10) srSocWindow.removeFirst()
        val soc = srSocWindow.sum() / srSocWindow.size
        GpuBoost.ensureTierCensus(this)
        val weakGpu = weakGpu()
        // v0.15.50 (audit C4): the tier verdict can land AFTER
        // the chain was built (first-ever session — the census
        // takes seconds, the chain builds at prepare). If it
        // convicts this GPU as weak and the running chain went
        // out uncapped, rebuild it once with the cap.
        if (!srCensusRebuildDone && GpuBoost.gpuMaxFreqMhz() > 0) {
            srCensusRebuildDone = true
            if (weakGpu && !srStartCapped) {
                DiagLog.log("性能", "超分：顶频普查裁决到达（弱 GPU），智能链补封顶重建")
                applySuperRes()
                return
            }
        }
        // v0.15.53: the same late-verdict shape for the frame
        // rate — prepare can run before mpv reports a rate
        // (0 fps), and that chain went out on the height
        // ladder. When the rate lands and its ≥50 fps tier
        // disagrees with the tier the chain was built with,
        // rebuild once on the fps ladder.
        val fpsNow = try { player?.let { frameRateFps(it) } ?: 0.0 } catch (_: Exception) { 0.0 }
        if (fpsNow > 0.0 && (fpsNow >= 50.0) != srFpsTierApplied) {
            DiagLog.log("性能", "超分：帧率裁决到达（${trimNum(fpsNow)} fps），智能链按帧率档重建")
            applySuperRes()
            return
        }
        val shift = if (weakGpu) 4f else 0f
        val cur = srThermalOffset
        val now = SystemClock.elapsedRealtime()
        val suffix = if (weakGpu) "（弱 GPU 档：阈值 +4°C）" else ""
        // Toward MORE offset (less SR): the established trip
        // lines on the smoothed value, 15 s sustain, 30 s
        // minimum dwell between changes.
        val hotTarget = when {
            soc >= 63f + shift -> 2
            soc >= 58f + shift -> maxOf(cur, 1)
            else -> cur
        }
        if (hotTarget > cur) {
            srCoolSinceMs = 0L
            // v0.15.47: the sustain clock belongs to the EPISODE
            // ("heat above the current rung"), not to the target
            // rung's identity. The old per-target bookkeeping
            // reset the 15 s clock on every target change, so a
            // mean hovering across the 63° line (targets 1↔2)
            // starved the trip forever — heat protection dead
            // exactly at its equilibrium band.
            if (srHotTarget == 0) srHotSinceMs = now
            srHotTarget = hotTarget
            if (now - srHotSinceMs < 15_000L) return
            if (srLastChangeMs > 0 && now - srLastChangeMs < 30_000L) return
            srThermalOffset = hotTarget
            srLastChangeMs = now
            srHotTarget = 0
            srHotSinceMs = 0L
            DiagLog.log(
                "性能",
                "超分温度让档：SoC ${"%.1f".format(soc)}°C → 让档 $hotTarget$suffix"
            )
            applySuperRes()
            return
        }
        srHotTarget = 0
        srHotSinceMs = 0L
        if (cur == 0) {
            srCoolSinceMs = 0L
            srCoolPausedAtMs = 0L
            return
        }
        // Recovery: one rung at a time; the smoothed value must
        // sit 6°C under the old recovery line (50+shift) for a
        // sustained 90 s, and at least 120 s must have passed
        // since the last thermal change.
        if (soc >= 44f + shift) {
            srCoolSinceMs = 0L
            srCoolPausedAtMs = 0L
            return
        }
        // v0.15.47: the cool-sustain accrues PLAYING time only.
        // A long pause cools the SoC without the chain making
        // any heat; letting the 90 s complete there handed the
        // rung back on resume and manufactured a full
        // off→on→off cycle out of one pause. Freeze: stamp the
        // pause start; on resume, shift the arming time forward
        // by the paused span.
        if (player?.isPlaying != true) {
            if (srCoolSinceMs != 0L && srCoolPausedAtMs == 0L) {
                srCoolPausedAtMs = now
            }
            return
        }
        if (srCoolPausedAtMs != 0L) {
            if (srCoolSinceMs != 0L) srCoolSinceMs += now - srCoolPausedAtMs
            srCoolPausedAtMs = 0L
        }
        if (srCoolSinceMs == 0L) {
            srCoolSinceMs = now
            return
        }
        if (now - srCoolSinceMs < 90_000L) return
        if (srLastChangeMs > 0 && now - srLastChangeMs < 120_000L) return
        val target = cur - 1
        srThermalOffset = target
        srLastChangeMs = now
        srCoolSinceMs = 0L
        srCoolPausedAtMs = 0L
        DiagLog.log(
            "性能",
            "超分温度让档：SoC ${"%.1f".format(soc)}°C → 让档 $target$suffix"
        )
        applySuperRes()
    }

    /** v0.15.83 startup-stall watchdog (rides the 1 s
     * sampler): the field case (2026-11-04 15:54) was a
     * stream whose first open hung on the source — file
     * loaded, picture frozen at 0:00, ~1 KB/s on the HUD,
     * and a manual seek unstuck it. The shape watched for:
     * prepared, meant to be playing, position still at the
     * head (<2 s) and not advancing, AND no data arriving
     * (mpv paused-for-cache, or cache speed near zero) for
     * 8 continuous seconds. The remedy is ONE reload of the
     * stream on the live handle, latched per file. Healthy
     * progress past 2 s disarms it for the file; a user
     * pause holds the clock; data flowing without progress
     * is a different fault and not this watchdog's case. */
    private fun watchdogTick() {
        if (wdDone || !prepared) return
        val p = player ?: return
        val now = SystemClock.elapsedRealtime()
        val pos = p.currentPosition / 1000.0
        if (pos > wdLastPosSec + 0.25) {
            wdLastPosSec = pos
            wdLastProgressMs = now
            if (pos > 2.0) wdDone = true
            return
        }
        if (!p.isPlaying) {
            // User pause / EOF: not a stall — hold the clock.
            wdLastProgressMs = now
            return
        }
        if (pos > 2.0) {
            wdDone = true
            return
        }
        if (now - wdLastProgressMs < 8_000L) return
        val pfc = try { p.isPausedForCache() } catch (_: Exception) { false }
        val spd = try { p.cacheSpeed() } catch (_: Exception) { -1L }
        if (!pfc && spd >= 16_384L) {
            // Data IS arriving but the head won't move —
            // a different fault (decoder/surface); leave it.
            wdLastProgressMs = now
            return
        }
        wdDone = true
        wdFiredForUri = currentUri()
        DiagLog.log(
            "播放",
            "起播看门狗：开播 8 秒无进度且无数据（paused-for-cache=$pfc · " +
                "cache-speed=${spd}B/s），自动重开流一次"
        )
        try {
            p.reload()
        } catch (_: Exception) {
        }
    }

    /** v0.15.82 passive-learning sampler (rides the 1 s
     * sampler next to the drop rung): accumulates PLAYING
     * time on the open segment for this file's chain class.
     * The segment closes when the class changes or the file
     * ends (onPrepared flush). 拉满 and SR-off never open
     * one. A segment under 20 s of playing time is discarded
     * — too short to judge a chain by. */
    private fun learnTick() {
        val now = SystemClock.elapsedRealtime()
        val p = player
        if (!prepared || p == null || !p.isPlaying ||
            !Prefs.mpvSuperRes(this) ||
            Prefs.mpvSuperResMode(this) == 1 ||
            learnFileKey.isEmpty()
        ) {
            learnLastTickMs = now
            return
        }
        if (learnLastTickMs > 0L) {
            val d = now - learnLastTickMs
            if (d in 1L..3_000L) learnSegPlayMs += d
        }
        learnLastTickMs = now
        if (learnKey != learnFileKey) {
            closeLearnSegment()
            learnKey = learnFileKey
            learnSegPlayMs = 0L
            learnSegBad = false
            learnMisBase = try { p.mistimedCount() } catch (_: Exception) { -1L }
        }
    }

    /** Closes the open learning segment: bad when it saw a
     * render-driven drop step-down (marked in
     * [maybeDropStepDown]) or its render mistimed rate ran
     * above 2 % of presented frames. Records only segments
     * with at least 20 s of playing time. */
    private fun closeLearnSegment() {
        val key = learnKey
        if (key.isEmpty()) return
        learnKey = ""
        var bad = learnSegBad
        val secs = learnSegPlayMs / 1000.0
        val p = player
        if (!bad && p != null && learnMisBase >= 0L &&
            secs >= 20.0 && srFpsValue > 0.0
        ) {
            val mis = try { p.mistimedCount() } catch (_: Exception) { -1L }
            if (mis >= learnMisBase &&
                (mis - learnMisBase) / (srFpsValue * secs) > 0.02
            ) {
                bad = true
            }
        }
        if (learnSegPlayMs >= 20_000L) {
            try {
                SrLearn.record(this, key, bad)
            } catch (_: Exception) {
            }
        }
        learnSegPlayMs = 0L
        learnSegBad = false
        learnMisBase = -1L
    }

    /** v0.15.9: dropped-frame step-down — the SVP survival rule
     * （跟不上就降档）, complementing the thermal rung with the load
     * signal temperature misses: a cool SoC can still fail to
     * sustain a rung (memory bandwidth, a limiter-capped GPU).
     * Evaluated in ~5 s windows over the vo-frame-drop-count
     * delta: ≥25 dropped frames sheds one rung (max +2); three
     * consecutive calm windows (≤2 dropped) hand one back. While
     * paused the baseline is refreshed so the resume window never
     * spans the pause. 拉满 never steps down — by design. */
    private fun maybeDropStepDown() {
        if (!prepared) return
        if (!Prefs.mpvSuperRes(this)) return
        if (Prefs.mpvSuperResMode(this) == 1) return // 拉满：不让档
        val p = player ?: return
        val now = SystemClock.elapsedRealtime()
        if (!p.isPlaying) {
            dropLastCount = p.frameDropCount()
            dropLastCheckMs = now
            return
        }
        if (dropLastCheckMs == 0L) {
            dropLastCheckMs = now
            dropLastCount = p.frameDropCount()
            return
        }
        if (now - dropLastCheckMs < 5_000L) return
        val count = p.frameDropCount()
        dropLastCheckMs = now
        if (count < 0 || dropLastCount < 0) {
            dropLastCount = count
            return
        }
        val delta = count - dropLastCount
        dropLastCount = count
        val cur = srDropOffset
        // v0.15.20: the old single threshold (25 drops / 5 s)
        // was tuned on the G720 and is far too dull for weaker
        // GPUs — on the SD845 the smart chain ground along
        // visibly stuttering long before it yielded (user field
        // report). Tiered now: >=10 drops yields one rung,
        // >=28 yields two at once; the calm recovery is
        // unchanged (3 quiet windows, one rung back).
        val step = when { delta >= 28 -> 2; delta >= 10 -> 1; else -> 0 }
        when {
            step > 0 && cur < 2 && now - srDropChangedMs >= 20_000L -> {
                srDropOffset = minOf(2, cur + step)
                srDropChangedMs = now
                dropCalmWindows = 0
                // v0.15.82: a render-driven step-down marks
                // the open learning segment bad.
                learnSegBad = true
                DiagLog.log("性能", "超分丢帧让档：5 秒丢 $delta 帧 → 让档 ${srDropOffset}")
                applySuperRes()
            }
            delta <= 2 -> {
                dropCalmWindows++
                if (dropCalmWindows >= 3 && cur > 0 &&
                    now - srDropChangedMs >= 20_000L
                ) {
                    srDropOffset = cur - 1
                    srDropChangedMs = now
                    dropCalmWindows = 0
                    DiagLog.log("性能", "超分丢帧让档：持续平稳 → 恢复让档 ${srDropOffset}")
                    applySuperRes()
                }
            }
            else -> dropCalmWindows = 0
        }
    }

    /** v0.15.13: chain weight for the smart scheduler's cost
     * model, in "MHz needed at 1080p60" units (v0.15.14 unit fix —
     * the first field run caught these MHz-scale constants being
     * compared against the ladder's true kHz) — anchored on the
     * field measurement (拉满 VL @1080p60 drew the full ~1140 MHz
     * the thermal limiter allowed) and ordered by the official
     * Anime4K preset structure. Feedforward estimates are allowed
     * to be rough: the feedback loop below corrects them live. */
    private fun currentChainCostMhz(): Long {
        if (!Prefs.mpvSuperRes(this)) return 380L
        if (Prefs.mpvSuperResMode(this) == 1) return 1150L
        val names = srAppliedNames
        return when {
            names.any { it.contains("VL") } -> 1050L
            names.count { it.contains("Upscale") } >= 2 -> 950L
            names.any { it.contains("Upscale") } -> 800L
            names.any { it.contains("Restore") } -> 550L
            else -> 380L
        }
    }

    /** v0.15.13 feedforward: everything the title will cost is
     * knowable BEFORE the first frame (unlike a game governor,
     * which can only react). Demand = chain cost × source pixels
     * × fps, ×1.35 when interpolation re-renders every vsync,
     * ×1.25 headroom — then pin the cheapest OPP that covers it. */
    private fun smartFeedforward(reason: String) {
        smartOn = GpuBoost.smartActive() && Prefs.gpuBoost(this)
        if (!smartOn) return
        val p = player ?: return
        val (w, h) = try { p.videoSizeLive() } catch (_: Exception) { 0 to 0 }
        val fps = try { p.containerFps().toDouble() } catch (_: Exception) { 0.0 }
        val srcScale = if (w > 0 && h > 0)
            (w.toDouble() * h / 2_073_600.0).coerceIn(0.15, 4.0) else 1.0
        val fpsScale = if (fps > 1.0) (fps / 60.0).coerceIn(0.4, 2.0) else 1.0
        val needMhz = (currentChainCostMhz() * srcScale * fpsScale *
            (if (Prefs.mpvInterp(this)) 1.35 else 1.0) * 1.25).toLong()
        // v0.15.34: dispatch in kHz space — GpuBoost maps it
        // onto the MTK OPP ladder or the QC kgsl ladder,
        // whichever executor engaged.
        GpuBoost.setSmartTargetKhz(needMhz * 1000L, "$reason：需求约 ${needMhz}MHz")
    }

    /** v0.15.13 feedback trim, fed by the 1 s sampler next to the
     * SR step-downs. Own 5 s drop window (independent of whether
     * 超分 is on). Heat needs no rule of its own here: THERMAL_AP
     * tightens the PPM ceiling, the sampler surfaces it, and the
     * first block below follows it down. */
    private fun maybeSmartAdjust(snap: PerfSampler.Snap) {
        // v0.15.50 (audit C5): re-sync the gate every tick — it
        // used to refresh only in smartFeedforward, so turning
        // GPU 调度 off in settings mid-playback left this arbiter
        // alive (it could still shed 补帧）. On the way out, hand
        // a shed 补帧 back.
        smartOn = GpuBoost.smartActive() && Prefs.gpuBoost(this)
        if (!smartOn) {
            if (interpShed) {
                interpShed = false
                try {
                    applyInterp()
                } catch (_: Exception) {
                }
                DiagLog.log("性能", "智能联动：调度已关 → 恢复被暂关的补帧")
            }
            return
        }
        if (!prepared) return
        val p = player ?: return
        val now = SystemClock.elapsedRealtime()
        val ceil = snap.ppmCeilingIdx
        if (ceil != null) {
            val cur = GpuBoost.smartTargetIdx()
            if (cur in 0 until ceil) {
                GpuBoost.setSmartTarget(ceil, "PPM 天花板收紧到 idx $ceil，跟随")
                smartLastChangeMs = now
            }
        }
        if (!p.isPlaying) {
            if (!smartPausedFloor) {
                smartPausedFloor = true
                GpuBoost.setSmartTargetKhz(300_000L, "暂停落底")
            }
            smartDropLastCount = p.frameDropCount()
            smartDropLastMs = now
            return
        }
        if (smartPausedFloor) {
            smartPausedFloor = false
            smartFeedforward("恢复播放重算")
            smartDropLastCount = p.frameDropCount()
            smartDropLastMs = now
            return
        }
        if (smartDropLastMs == 0L) {
            smartDropLastMs = now
            smartDropLastCount = p.frameDropCount()
            return
        }
        if (now - smartDropLastMs < 5_000L) return
        val count = p.frameDropCount()
        val delta = if (count >= 0 && smartDropLastCount >= 0)
            count - smartDropLastCount else -1L
        val decCount = p.decoderDropCount()
        val dDec = if (decCount >= 0 && smartDecLastCount >= 0)
            decCount - smartDecLastCount else -1L
        val misCount = p.mistimedCount()
        val dMis = if (misCount >= 0 && smartMisLastCount >= 0)
            misCount - smartMisLastCount else -1L
        smartDropLastMs = now
        smartDropLastCount = count
        smartDecLastCount = decCount
        smartMisLastCount = misCount
        if (delta < 0L) return
        val load = snap.gpuLoadPct
        when {
            delta >= 25L -> {
                smartCalmWindows = 0
                // v0.15.38 attribution: classify the window
                // before acting. Decode-bound drops (the decoder
                // never produced the frames) and present-bound
                // mistiming are not GPU-capacity problems —
                // raising the clock or shedding interpolation
                // cannot fix them, so the arbiter holds and only
                // logs the verdict (on change). Unknown counters
                // (-1) fall through to the render verdict, which
                // is exactly the pre-0.15.38 behavior.
                val attrib = when {
                    dDec >= 10L && dDec >= 2L * delta -> "解码"
                    dMis >= 10L && dMis >= delta && dMis >= dDec -> "错点"
                    else -> "渲染"
                }
                if (attrib != smartAttribKey) {
                    smartAttribKey = attrib
                    DiagLog.log(
                        "性能",
                        "智能归因：本窗丢帧以${attrib}为主" +
                            "（渲染 Δ$delta · 解码 Δ$dDec · 错点 Δ$dMis）"
                    )
                }
                val gpuBound = attrib == "渲染"
                if (gpuBound) smartDropWindows++ else smartDropWindows = 0
                // v0.15.34: the room/step tests run in kHz space
                // so the same arbiter drives both executors.
                // MTK equivalence: not-at-top ⟺ target < ladder
                // top; below-ceiling ⟺ target < PPM ceiling
                // frequency (the ceiling is -1 on QC, where
                // there is no ceiling object to follow).
                val curKhz = GpuBoost.smartTargetKhz()
                val ceilKhz = GpuBoost.smartCeilingKhz()
                val roomUp = curKhz > 0 && curKhz < GpuBoost.smartTopKhz() &&
                    (ceilKhz < 0 || curKhz < ceilKhz)
                if (gpuBound && load != null && load >= 95 && roomUp &&
                    now - smartLastChangeMs >= 4_000L
                ) {
                    val nk = (curKhz * 1.25).toLong()
                    if (GpuBoost.smartRungKhz(nk) > curKhz) {
                        GpuBoost.setSmartTargetKhz(
                            nk,
                            "丢帧归因：GPU 负载 ${load}% 已满，产能不足 → 升频"
                        )
                        smartLastChangeMs = now
                        smartDropWindows = 0
                    }
                } else if (gpuBound && smartDropWindows >= 2 && Prefs.mpvInterp(this) && !interpShed) {
                    // The clock can't help (at the ceiling, or the
                    // GPU isn't even saturated — then the chain's
                    // own drop rung handles the SR side) — shed
                    // the multiplier instead. The user's 补帧
                    // switch is NOT touched; this is an arbiter
                    // override that restores itself when calm.
                    try {
                        p.setInterpolation(false, Prefs.mpvInterpTscale(this))
                    } catch (_: Exception) {
                    }
                    interpShed = true
                    interpShedMs = now
                    DiagLog.log(
                        "性能",
                        "智能联动：丢帧持续且升频无路 → 暂关补帧（仲裁覆盖，平稳后自动恢复）"
                    )
                }
            }
            delta <= 2L -> {
                smartDropWindows = 0
                smartCalmWindows++
                if (interpShed && Prefs.mpvInterp(this) &&
                    now - interpShedMs >= 20_000L
                ) {
                    applyInterp()
                    interpShed = false
                    DiagLog.log("性能", "智能联动：持续平稳 → 恢复补帧")
                }
                if (smartCalmWindows >= 3 && load != null && load <= 45 &&
                    now - smartLastChangeMs >= 10_000L
                ) {
                    val curKhz = GpuBoost.smartTargetKhz()
                    if (curKhz > 0) {
                        val nk = (curKhz * 0.8).toLong()
                        val rung = GpuBoost.smartRungKhz(nk)
                        if (rung in 1L until curKhz) {
                            GpuBoost.setSmartTargetKhz(
                                nk,
                                "持续平稳且负载 ${load}% → 降频省电"
                            )
                            smartLastChangeMs = now
                            smartCalmWindows = 0
                        }
                    }
                }
            }
            else -> {
                smartCalmWindows = 0
                smartDropWindows = 0
            }
        }
    }

    private fun toggleSuperRes() {
        val on = !Prefs.mpvSuperRes(this)
        Prefs.setMpvSuperRes(this, on)
        // v0.15.54: 与至臻色彩互斥 — SR on clears the enhance
        // pref (toggleEnhance does the mirror image).
        if (on && Prefs.mpvEnhance(this)) Prefs.setMpvEnhance(this, false)
        applySuperRes()
        smartFeedforward("超分开关变更")
        refreshChipStates()
        toast(if (on) "超分已开（Anime4K）" else "超分已关")
        DiagLog.log("播放", "MPV 超分 ${if (on) "开" else "关"}")
    }

    /** v0.16.8: 臻彩改点开点选（用户亲点，与比例同病同治）——
     * chip 点开弹四行列表（关 / 通用 / 动漫 / 真人），当前档
     * 高亮，明着选；不再点一下只翻开关、档位还得去设置里换。
     * 形态与 showResizeChooser 同款（PlayerDialogs 选中态）。
     * 口径不动：开档仍与超分互斥，选「关」只关臻彩，档位仍
     * 落 mpvEnhanceTier 偏好（与设置页共用一份）。 */
    private fun showEnhanceChooser() {
        val on = Prefs.mpvEnhance(this)
        val checked = if (on) Prefs.mpvEnhanceTier(this).coerceIn(0, 2) + 1 else 0
        PlayerDialogs.showChoice(
            this, "臻彩", listOf("关", "通用", "动漫", "真人"), checked = checked
        ) { which ->
            when {
                which == 0 -> if (on) toggleEnhance()
                !on -> {
                    Prefs.setMpvEnhanceTier(this, which - 1)
                    toggleEnhance()
                }
                else -> {
                    Prefs.setMpvEnhanceTier(this, which - 1)
                    applySuperRes()
                    smartFeedforward("臻彩档位变更")
                    refreshChipStates()
                    toast("极臻色彩 · ${enhTiers[which - 1].label}")
                    DiagLog.log("播放", "极臻色彩档位 ${enhTiers[which - 1].label}")
                }
            }
        }
    }

    /** 至臻色彩 chip (v0.15.54): the fixed-preset enhancement
     * — same three-faced state pattern as 超分 (chip + settings
     * switch + this pref), mutually exclusive with it. */
    private fun toggleEnhance() {
        val on = !Prefs.mpvEnhance(this)
        Prefs.setMpvEnhance(this, on)
        if (on && Prefs.mpvSuperRes(this)) Prefs.setMpvSuperRes(this, false)
        applySuperRes()
        smartFeedforward("臻彩开关变更")
        refreshChipStates()
        toast(if (on) "极臻色彩已开" else "极臻色彩已关")
        DiagLog.log("播放", "极臻色彩 ${if (on) "开" else "关"}")
    }

    /** v0.15.36: why the current item's 补帧 took the shape it
     * did ("" = the plain full blend); shown in the info dialog. */
    private var interpNote = ""

    /** Last logged 补帧 decision, so DiagLog records changes
     * only, not every re-apply. */
    private var interpDecisionKey = ""

    /** v0.15.36: the frame rate display decisions should use —
     * mpv's measured estimated-vf-fps when it plausibly matches
     * the container's declared rate, else the declared rate.
     * Shared by the 高刷 request and the 补帧 decision so both
     * work off the same "true" rate (VFR rips declare averages
     * and sometimes lie outright). */
    private fun frameRateFps(p: MpvEngine): Double {
        val container = p.containerFps()
        val est = p.videoOutputFramesPerSecond.toDouble()
        return if (est > 0.0 && container > 0.0 &&
            kotlin.math.abs(est - container) / container < 0.15
        ) est else container
    }

    /** v0.15.36: apply 补帧 with the (fps × panel Hz) decision —
     * at integer ratios the blend is a mathematical no-op, so
     * keep the resample pacing and skip the mixing pass; weak
     * GPUs present via display-resample-vdrop. Unknown rates
     * fall back to the plain full blend. */
    private fun applyInterp() {
        val p = player ?: return
        val tscale = Prefs.mpvInterpTscale(this)
        if (!Prefs.mpvInterp(this)) {
            interpNote = ""
            interpDecisionKey = ""
            try {
                p.setInterpolation(false, tscale)
            } catch (_: Exception) {
            }
            return
        }
        val fps = frameRateFps(p)
        val panel = panelHzValue()
        var blend = true
        var note = ""
        if (fps > 0.0 && panel > 0.0) {
            val ratio = panel / fps
            val n = kotlin.math.round(ratio)
            if (n >= 1.0 && kotlin.math.abs(ratio - n) < 0.04) {
                blend = false
                note = "整数倍 ${n.toInt()}×，混合已跳过"
            }
        }
        val vdrop = weakGpu()
        if (vdrop) note = if (note.isEmpty()) "弱机 vdrop 档" else "$note · 弱机 vdrop 档"
        interpNote = note
        try {
            p.setInterpolation(true, tscale, blend, vdrop)
        } catch (_: Exception) {
        }
        val key = "${currentUri()}|$blend|$vdrop|$note"
        if (key != interpDecisionKey) {
            interpDecisionKey = key
            DiagLog.log(
                "播放",
                "补帧决策：片源 ${trimNum(fps)} fps × 面板 ${trimNum(panel)} Hz → " +
                    (if (blend) "混合开（核 $tscale）" else "混合关（整数倍，保留呈现同步）") +
                    (if (vdrop) " · vdrop" else "")
            )
        }
    }

    /** 补帧 chip: mpv's display-resample temporal smoothing —
     * same three-faced state pattern as 超分 (chip + settings
     * switch + this pref). */
    private fun toggleInterp() {
        val on = !Prefs.mpvInterp(this)
        Prefs.setMpvInterp(this, on)
        interpShed = false
        applyInterp()
        smartFeedforward("补帧开关变更")
        refreshChipStates()
        toast(if (on) "补帧已开（时域平滑）" else "补帧已关")
        DiagLog.log("播放", "MPV 补帧 ${if (on) "开" else "关"}")
    }

    /** The 高刷 chip drives the same global pref as the settings
     * switch (刷新率跟随片源): on = follow the source fps from now,
     * off = hand the refresh rate back to the system at once. */
    private fun toggleHighRefresh() {
        val on = !Prefs.frameRateMatch(this)
        Prefs.setFrameRateMatch(this, on)
        if (on) {
            frameRateKey = null // force a fresh request for this item
            player?.let { maybeMatchFrameRate(frameRateFps(it).toFloat()) }
        } else {
            restoreFrameRate()
            frameRateReqText = "未启用（高刷已关）"
        }
        refreshChipStates()
        toast(if (on) "高刷已开（刷新率跟随片源）" else "高刷已关")
        DiagLog.log("播放", "MPV 高刷 ${if (on) "开" else "关"}")
    }

    // External-subtitle bookkeeping for sub-add dedupe: a re-probe
    // must never hang the same file twice on one item.
    private var extSubUri: String? = null
    private val extSubPaths = mutableSetOf<String>()

    /**
     * External subtitles for MPV (v0.15.2): reuse the Exo page's
     * probe (Subs.configsFor — cached ASSRT downloads + same-dir
     * sidecars, SMB/WebDAV sidecars already downloaded into the
     * local subs cache by that probe) and hand every file to mpv
     * via sub-add. Runs on a worker thread; stale engines (episode
     * switched meanwhile) drop the result. [onDone] (re-probe
     * feedback) fires on the main thread in every outcome.
     */
    private fun loadExternalSubtitles(p: MpvEngine, onDone: (() -> Unit)? = null) {
        val uri = currentUri()
        if (extSubUri != uri) {
            extSubUri = uri
            synchronized(extSubPaths) { extSubPaths.clear() }
        }
        Thread {
            try {
                val configs = try {
                    Subs.configsFor(this, source, uri)
                } catch (_: Exception) {
                    emptyList()
                }
                if (configs.isEmpty() || player !== p) return@Thread
                var first = synchronized(extSubPaths) { extSubPaths.isEmpty() }
                var added = 0
                for (cfg in configs.distinctBy { it.uri }) {
                    val f = materializeSubtitle(
                        cfg.uri, cfg.label?.toString() ?: "sub", uri
                    ) ?: continue
                    val isNew = synchronized(extSubPaths) { extSubPaths.add(f.absolutePath) }
                    if (!isNew) continue
                    p.addSubtitle(f.absolutePath, first)
                    first = false
                    added++
                }
                if (added > 0) {
                    DiagLog.log("播放", "MPV 外挂字幕已挂 $added 条（同目录/已下载）")
                }
            } finally {
                if (onDone != null) runOnUiThread { onDone() }
            }
        }.start()
    }

    /** sub-add needs a real filesystem path: file:// passes
     * through; content:// (SAF sidecars) is copied into the item's
     * subs cache first; anything else is skipped. */
    private fun materializeSubtitle(
        uri: Uri, label: String, videoUri: String
    ): java.io.File? {
        return try {
            when (uri.scheme) {
                "file" -> java.io.File(uri.path ?: return null)
                "content" -> {
                    val out = java.io.File(Subs.cacheDir(this, videoUri), label)
                    if (!out.exists()) {
                        contentResolver.openInputStream(uri)?.use { input ->
                            out.outputStream().use { input.copyTo(it) }
                        }
                    }
                    out
                }
                else -> null
            }
        } catch (_: Exception) {
            null
        }
    }

    /** v0.15.24: manual kernel switch (user ask). The player
     * pages previously crossed kernels only as failure escapes;
     * this is the deliberate version — pick a kernel here and
     * the item REOPENS there at the current position with the
     * same queue. Not a seamless hand-off: the stream
     * reconnects, and per-kernel state （超分/补帧 here, 解码档
     * on Exo) stays behind. The default-kernel preference is
     * NOT changed. Refused while a benchmark relay is running
     * (the relay owns navigation). */
    private fun showKernelPicker() {
        if (benchActive) {
            toast("性能测试进行中，先结束测试再切内核")
            return
        }
        val names = arrayOf("Exo 内核", "IJK 内核", "MPV 内核")
        val labels = names.mapIndexed { i, n ->
            if (i == 2) "$n（当前）" else n
        }.toTypedArray()
        PlayerDialogs.showChoice(
            this, "切换内核（带当前进度重开）", labels.toList(), checked = 2
        ) { which ->
            if (which != 2) switchKernel(which)
        }
    }

    private fun switchKernel(target: Int) {
        snapshotItemPref()
        saveProgress()
        val pos = try { player?.currentPosition ?: 0L } catch (_: Exception) { 0L }
        val cls = if (target == 0) PlayerActivity::class.java
            else IjkPlayerActivity::class.java
        val i = Intent(this, cls).apply {
            putExtra("uri", currentUri())
            putExtra("title", currentTitle())
            putExtra("sourceId", sourceId)
            putPlayQueue(playlist.mapIndexed { i, e ->
                PlayQueueEntry(e.first, e.second, epSizes.getOrNull(i) ?: 0L, epSourceIds.getOrNull(i) ?: sourceId)
            })
            putExtra("epIndex", index)
            putExtra("isEpisode", isEpisode)
            putExtra("startMs", if (pos > 0) pos else pendingSeekMs)
        }
        DiagLog.log(
            "播放",
            "手动切换内核：MPV → ${if (target == 0) "Exo" else "IJK"}（进度 ${pos}ms）"
        )
        startActivity(i)
        finish()
    }

    /** v0.15.21: the 「更多」 grid — every non-icon control in
     * one deliberate panel, labels read live from the detached
     * holder chips so state text （模式 顺序 / A-B…) is always
     * current. Tapping a tile runs the action and closes the
     * panel.
     * v0.15.23: the four top-bar shortcuts （选集/速度/音轨/
     * 字幕） moved OUT to the fixed top-right row, and the cells
     * became icon tiles in the main row's style (user call:
     * 「更多这地方也搞图标+文字」) — icon on top, live label
     * underneath; all three kernels present this panel the
     * same way now. */
    private fun showMorePanel() {
        val rows = listOf<Triple<Int, () -> String, (View) -> Unit>>(
            Triple(R.drawable.ic_jibo_kernel, { "内核 · MPV" }, { showKernelPicker() }),
            Triple(R.drawable.ic_jibo_ratio, { "比例 · ${resizeLabel()}" }, { showResizeChooser() }),
            Triple(R.drawable.ic_jibo_frames, { if (fpsHudOn) "帧率 · 开" else "帧率 · 关" }, { toggleFpsWindow() }),
            Triple(R.drawable.ic_jibo_mode, { modeChipRef?.text?.toString() ?: modeLabel() }, { cyclePlayMode() }),
            Triple(R.drawable.ic_jibo_ab, { abChipRef?.text?.toString() ?: "A-B" }, { cycleAbRepeat() }),
            Triple(R.drawable.ic_jibo_list, { "章节" }, { showChaptersPanel() }),
            Triple(R.drawable.ic_jibo_clock, { sleepChipRef?.text?.toString() ?: "睡眠" }, { showSleepDialog() }),
            Triple(R.drawable.ic_jibo_moon, { nightChipRef?.text?.toString() ?: nightLabel() }, { cycleNight() }),
            Triple(R.drawable.ic_jibo_eq, { "音效" }, { showAudioFxPanel() }),
            Triple(R.drawable.ic_jibo_camera, { "截图" }, { captureFrame() }),
            Triple(R.drawable.ic_jibo_bg, { bgChipRef?.text?.toString() ?: "后台" }, { toggleBackgroundPlay() }),
            Triple(R.drawable.ic_jibo_pip, { "画中画" }, { enterPip() }),
            Triple(R.drawable.ic_jibo_info, { "信息" }, { showInfoDialog() })
        )
        val grid = GridLayout(this)
        grid.columnCount = 3
        grid.setPadding(dp(6), dp(2), dp(6), dp(2))
        // v0.15.26: the panel was already ours; its stock AlertDialog
        // frame now becomes the app's dark sheet with the title inside.
        val dlg = Dialog(this)
        val panel = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            background = GradientDrawable().apply {
                shape = GradientDrawable.RECTANGLE
                cornerRadius = dp(16).toFloat()
                setColor(0xF21B1E24.toInt())
                setStroke(dp(1), 0x2EFFFFFF)
            }
            setPadding(dp(12), dp(14), dp(12), dp(10))
            addView(TextView(this@MpvPlayerActivity).apply {
                text = "更多"
                setTextColor(0xFFF2F4F8.toInt())
                textSize = 16f
                setTypeface(typeface, android.graphics.Typeface.BOLD)
                setPadding(dp(6), 0, 0, dp(8))
            })
            addView(ScrollView(this@MpvPlayerActivity).apply { addView(grid) })
        }
        dlg.setContentView(panel)
        dlg.window?.setBackgroundDrawable(ColorDrawable(Color.TRANSPARENT))
        dlg.window?.setLayout(
            minOf((resources.displayMetrics.widthPixels * 0.88f).toInt(), dp(560)),
            ViewGroup.LayoutParams.WRAP_CONTENT
        )
        // TV 藏手机专属：截图/后台/画中画（遥控点了没意义）。
        val visibleRows = if (Prefs.isTv) rows.filter { it.first !in setOf(R.drawable.ic_jibo_camera, R.drawable.ic_jibo_bg, R.drawable.ic_jibo_pip) } else rows
        for ((icon, label, run) in visibleRows) {
            val tv = iconBtn(icon, label()) { }
            tv.setOnClickListener { v -> dlg.dismiss(); run(v) }
            val lp = GridLayout.LayoutParams(
                GridLayout.spec(GridLayout.UNDEFINED, 1f),
                GridLayout.spec(GridLayout.UNDEFINED, 1f)
            )
            lp.width = 0
            lp.setMargins(dp(4), dp(4), dp(4), dp(4))
            grid.addView(tv, lp)
        }
        trackModal(dlg)
        dlg.show()
        if (Prefs.isTv) grid.getChildAt(0)?.requestFocus()
        scheduleHide()
    }

    /** 字幕 menu — the Exo page's three entries, MPV edition. */
    private fun showSubtitleMenu() {
        PlayerDialogs.showChoice(
            this, "字幕",
            listOf("选择字幕轨（内嵌 / 外挂）", "搜索在线字幕（ASSRT）", "重新探测外挂字幕"),
            checked = -1
        ) { which ->
            when (which) {
                0 -> showTrackPanel(audio = false)
                1 -> showOnlineSubSearch()
                2 -> reprobeExternalSubtitles()
            }
        }
    }

    private fun reprobeExternalSubtitles() {
        val p = player ?: return
        toast("正在重新探测外挂字幕…")
        val before = synchronized(extSubPaths) { extSubPaths.size }
        loadExternalSubtitles(p) {
            val now = synchronized(extSubPaths) { extSubPaths.size }
            if (now > before) {
                toast("探测完成：共挂载 $now 条外挂字幕")
            } else {
                toast("探测完成：没有新的外挂字幕")
            }
        }
    }

    private fun showOnlineSubSearch() {
        // v0.16.1: four sources — ASSRT main + OpenSubtitles / SubHD /
        // 字幕库（实验）backups, picked per search (same as the Exo page).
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
        val query = currentTitle().ifBlank { "字幕" }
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
                    this@MpvPlayerActivity, currentUri(), sub,
                    Prefs.assrtToken(this@MpvPlayerActivity),
                    Prefs.openSubtitlesKey(this@MpvPlayerActivity)
                )
            }
            progress.dismiss()
            when (outcome) {
                is Subs.DownloadOutcome.Failed -> toastLong(outcome.message)
                is Subs.DownloadOutcome.Ok -> {
                    attachDownloadedSub(outcome.fileName)
                    toast("已加载在线字幕：${outcome.fileName}")
                }
            }
        }
    }

    /** The downloaded file already sits in the item's subs cache
     * (Subs.downloadOnline put it there) — hang it on mpv, selected. */
    private fun attachDownloadedSub(fileName: String) {
        val p = player ?: return
        val uri = currentUri()
        Thread {
            val fresh = Subs.cachedDownloaded(this, uri)
            val target = fresh.firstOrNull { it.label?.toString() == fileName }
                ?: fresh.lastOrNull() ?: return@Thread
            if (player !== p) return@Thread
            val f = materializeSubtitle(
                target.uri, target.label?.toString() ?: "sub", uri
            ) ?: return@Thread
            synchronized(extSubPaths) { extSubPaths.add(f.absolutePath) }
            p.addSubtitle(f.absolutePath, true)
            DiagLog.log("播放", "MPV 在线字幕已挂：$fileName")
        }.start()
    }

    private fun trimRate(f: Float): String {
        // v0.15.9: near-integers print as integers — a 60.002 fps
        // container rate showed as "60.00 Hz" in the field info
        // dialog while the panel side already printed "120".
        val r = Math.round(f)
        return if (kotlin.math.abs(f - r) < 0.06f) r.toString() else String.format(java.util.Locale.US, "%.2f", f)
    }

    /**
     * Refresh-rate following, ported from the Exo page (v0.15.2 —
     * the MPV page inherited the IJK page's gap here): ask the
     * display to run at the source frame rate. This is a REQUEST —
     * the system may decline; [frameRateReqText] records exactly
     * what was asked and is shown in the info dialog. API 31+ uses
     * Surface.setFrameRate (the compositor then picks the lowest
     * sufficient integer multiple itself); below 31 the window's
     * preferred display mode is set to the lowest same-size mode
     * whose rate is fps or an integer multiple of it. mpv reports
     * the true container fps, so no guessing from the file name.
     */
    /** The panel's current physical refresh rate as a number. */
    private fun panelHzValue(): Double = try {
        @Suppress("DEPRECATION")
        windowManager.defaultDisplay.mode.refreshRate.toDouble()
    } catch (_: Exception) { 0.0 }

    /** v0.15.6: the panel's CURRENT physical refresh rate, shown
     * next to the frame-rate request so "已请求 24 Hz" is never
     * mistaken for the panel running at 24 (user field ask). */
    private fun panelHzSuffix(): String {
        val hz = panelHzValue().toFloat()
        if (hz <= 0f) return ""
        // v0.15.7: panel modes are nominal floats (120.00001f) —
        // show the clean integer, keep trimRate for true fractions.
        val rounded = Math.round(hz)
        val label = if (kotlin.math.abs(hz - rounded) < 0.06f) rounded.toString() else trimRate(hz)
        return " · 面板 $label Hz"
    }

    /** v0.15.8: rate formatting for the 补帧 readback line —
     * whole rates as integers (60, 120), true fractions to one
     * decimal (23.9). */
    private fun trimNum(v: Double): String {
        val r = kotlin.math.round(v)
        return if (kotlin.math.abs(v - r) < 0.06) r.toInt().toString()
        else String.format(java.util.Locale.US, "%.1f", v)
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
        val key = "${currentUri()}|${trimRate(fps)}"
        if (frameRateKey == key) return
        frameRateKey = key
        if (Build.VERSION.SDK_INT >= 31) {
            val surface = surfaceView.holder.surface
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
        if (Build.VERSION.SDK_INT >= 31 && ::surfaceView.isInitialized) {
            val surface = surfaceView.holder.surface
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

    private fun speedLabel(): String =
        "速度 " + if (SPEEDS[speedIdx] == 1f) "1.0x" else "${SPEEDS[speedIdx]}x"

    private fun modeLabel(): String = "模式 ${PLAY_MODE_LABELS[playMode]}"

    private fun setSpeedIndex(idx: Int) {
        speedIdx = idx.coerceIn(SPEEDS.indices)
        try {
            player?.setSpeed(SPEEDS[speedIdx])
        } catch (_: Exception) {
        }
        speedChipRef?.text = speedLabel()
    }

    /** v0.14.4: the nine-step anchored popup, replacing the old
     * one-step-per-tap cycling — the same picker as the Exo page. */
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

    private fun cyclePlayMode() {
        playMode = (playMode + 1) % PLAY_MODE_LABELS.size
        Prefs.setPlayMode(this, playMode)
        modeChipRef?.text = modeLabel()
        refreshChipStates()
        toast("播放模式：${PLAY_MODE_LABELS[playMode]}")
    }

    // ---------------------------------------------------------------
    // v0.14.4: performance HUD — the Exo page's panel, shape for
    // shape, fed by the shared PerfSampler. Decoder line is the only
    // kernel-specific part (see mpvHudDecoderText).
    // ---------------------------------------------------------------

    private fun hudPlainText(sizeSp: Float, color: Int = 0xD9FFFFFF.toInt()): TextView {
        val t = TextView(this)
        t.setTextColor(color)
        t.textSize = sizeSp
        t.isClickable = false
        t.isFocusable = false
        return t
    }

    private fun statusLine(): TextView {
        val tv = TextView(this)
        tv.setTextColor(0xD9FFFFFF.toInt())
        tv.textSize = 11f
        tv.setPadding(dp(10), dp(5), dp(10), dp(5))
        val bg = GradientDrawable()
        bg.shape = GradientDrawable.RECTANGLE
        bg.cornerRadius = dp(12).toFloat()
        bg.setColor(0x66000000)
        tv.background = bg
        tv.isClickable = false
        tv.isFocusable = false
        tv.visibility = View.GONE
        return tv
    }

    private fun buildHud() {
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
        // v0.16.3 (user layout call): header row — the watching-video
        // chibi (transparent asset) anchors the LEFT; the decoder /
        // media / load lines move into the column on her right. The
        // per-core strip and body lines below are untouched.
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
        // Same free-floating contract as the Exo page: position is
        // restored from the SHARED Prefs slot (one HUD spot across
        // kernels) and re-saved on drag release.
        val hudPos = Prefs.hudPos(this)
        hudBox.translationX = hudPos?.first ?: 0f
        hudBox.translationY = hudPos?.second ?: dp(110).toFloat()
        installHudDrag()
        updateHudVisibility()
    }

    /** Same drag contract as the Exo page (the window eats its own
     * touches; bounds clamp against the root instead of a PlayerView). */
    private fun installHudDrag() {
        var downRawX = 0f
        var downRawY = 0f
        var startTX = 0f
        var startTY = 0f
        hudBox.setOnTouchListener { v, e ->
            when (e.actionMasked) {
                MotionEvent.ACTION_DOWN -> {
                    downRawX = e.rawX
                    downRawY = e.rawY
                    startTX = v.translationX
                    startTY = v.translationY
                    true
                }
                MotionEvent.ACTION_MOVE -> {
                    val maxX = (root.width - dp(14) - v.width).coerceAtLeast(0).toFloat()
                    val maxY = (root.height - dp(14) - v.height).coerceAtLeast(0).toFloat()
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
                MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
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
        if (hudBox.width > 0 && root.width > 0) {
            val maxX = (root.width - dp(14) - hudBox.width).coerceAtLeast(0).toFloat()
            val maxY = (root.height - dp(14) - hudBox.height).coerceAtLeast(0).toFloat()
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
        hudPanel.visibility = if (perfHudOn) View.VISIBLE else View.GONE
        netText.visibility =
            if (!perfHudOn && Prefs.showNetSpeed(this)) View.VISIBLE else View.GONE
        hudBox.visibility =
            if (hudPanel.visibility == View.VISIBLE || netText.visibility == View.VISIBLE)
                View.VISIBLE else View.GONE
    }

    private fun togglePerfHud() {
        perfHudOn = !perfHudOn
        // Same trigger discipline as the Exo page: first HUD open is
        // a root-probe moment.
        if (perfHudOn) RootReader.maybeProbe(this)
        updateHudVisibility()
        refreshChipStates()
        toast(if (perfHudOn) "性能显示已开" else "性能显示已关")
    }

    /** v0.16.3: the standalone frame-rate window's toggle (「更多」
     * grid). The figure is mpv's own estimated-vf-fps — no root
     * probe, no system nodes. */
    private fun toggleFpsWindow() {
        if (!::fpsWindow.isInitialized) return
        fpsWindow.toggle()
        fpsHudOn = fpsWindow.on
        if (fpsHudOn) fpsWindow.tick()
        toast(if (fpsHudOn) "帧率显示已开" else "帧率显示已关")
    }

    /** v0.16.5: 「比例」三档（适应 / 拉伸 / 裁剪），与 Exo 页
     * 同名同序；经 MpvEngine 落到 keepaspect/panscan，即时生效。
     * v0.16.6: 交互改点开点选（用户亲点）——弹出三档列表、当前
     * 档打勾，不再点一下轮换一档（轮换看不见全貌，也分不清原
     * 来在哪档；形态对齐 MX 显示比例 / Just+ 长按列表一派）。
     * 档位与记忆口径不动：不落盘、进页默认适应。 */
    private fun resizeLabel(): String = when (resizeMode) {
        1 -> "拉伸"
        2 -> "裁剪"
        else -> "适应"
    }

    private fun showResizeChooser() {
        PlayerDialogs.showChoice(
            this, "画面比例", listOf("适应", "拉伸", "裁剪"), checked = resizeMode
        ) { which ->
            if (which != resizeMode) {
                resizeMode = which
                player?.setVideoScaleMode(resizeMode)
                fitSurface()
            }
        }
    }

    /** A track's ff-format display string (codec / bit rate / frame
     * rate / channels / sample rate), from the SELECTED track when
     * the kernel reports one. Null when IJK exposes nothing — the
     * info dialog renders those as 「—（内核不暴露）」. */
    private fun mpvTrackFormatText(type: Int, key: String): String? {
        val p = player ?: return null
        val infos = try { p.trackInfo } catch (_: Exception) { null } ?: return null
        if (infos.isEmpty()) return null
        val sel = try { p.getSelectedTrack(type) } catch (_: Exception) { -1 }
        val info = infos.getOrNull(sel)?.takeIf { it.trackType == type }
            ?: infos.firstOrNull { it.trackType == type } ?: return null
        return try {
            info.format.getString(key)?.takeIf { it.isNotBlank() }
        } catch (_: Exception) {
            null
        }
    }

    /** The HUD's decoder line, built ONLY from values IJK actually
     * exposes: the native decoder kind (getVideoDecoder) and the
     * selected video track's codec name. Before prepare it falls
     * back to the kernel's design label — never an invented name. */
    private fun mpvHudDecoderText(): String {
        val p = player
        if (p == null || !prepared) return "解码 MPV · libmpv"
        val kind = try {
            if (p.videoDecoder == MpvEngine.DECODER_MEDIACODEC) "硬解" else "软解"
        } catch (_: Exception) {
            "软解"
        }
        val codec = mpvTrackFormatText(
            MpvEngine.TRACK_VIDEO, MpvEngine.FMT_CODEC
        )
        return "解码 MPV · libmpv $kind" + (codec?.let { " · $it" } ?: "")
    }

    private fun mainTempText(snap: PerfSampler.Snap): String {
        for (cls in listOf("SoC", "CPU", "GPU", "外壳")) {
            snap.thermals[cls]?.let { return "$cls ${String.format(java.util.Locale.US, "%.1f", it)}℃" }
        }
        snap.battery?.tempC?.let { return "电池 ${String.format(java.util.Locale.US, "%.1f", it)}℃" }
        return "—"
    }

    private fun cpuTotalText(snap: PerfSampler.Snap): String = when {
        snap.cpuTotalPct != null && snap.cpuRootBacked -> "整机 √ ${snap.cpuTotalPct}%"
        snap.cpuTotalPct != null -> "整机 ${snap.cpuTotalPct}%"
        snap.cpuFreqEstPct != null -> "整机(估算) ${snap.cpuFreqEstPct}%"
        else -> "整机 —"
    }

    private fun livePowerText(snap: PerfSampler.Snap): String? {
        val b = snap.battery ?: return null
        val ma = b.currentMa ?: return null
        val mv = b.voltageMv ?: return null
        if (ma <= 0 || mv <= 0) return null
        return String.format(java.util.Locale.US, "约 %.2f W", ma / 1000.0 * (mv / 1000.0))
    }

    // v0.15.20: compact core-frequency text. The per-core
    // columns are only a few characters wide on 8+-core devices;
    // "1478MHz" used to wrap mid-word ("1478" / "MHz", "729M" /
    // "Hz" — field photo from the SD845 LG). GHz with one decimal
    // at >= 1000 MHz ("1.5G"), plain "729M" below, always <= 4
    // glyphs, and the cells are single-line now as a second lock.
    private fun coreMhzText(khz: Long?): String =
        khz?.let {
            val mhz = it / 1000
            if (mhz >= 1000) String.format(java.util.Locale.US, "%.1fG", mhz / 1000.0) else "${mhz}M"
        } ?: "—"

    private fun thermalText(snap: PerfSampler.Snap): String {
        val parts = mutableListOf<String>()
        for (cls in listOf("SoC", "CPU", "GPU", "外壳")) {
            snap.thermals[cls]?.let { parts += "$cls ${String.format(java.util.Locale.US, "%.1f", it)}℃" }
        }
        snap.battery?.tempC?.let { parts += "电池 ${String.format(java.util.Locale.US, "%.1f", it)}℃" }
        if (parts.isEmpty()) return "温度：无可读传感器"
        val base = "温度：" + parts.joinToString(" · ")
        return if (snap.thermalsRootBacked && snap.thermals.isNotEmpty()) "$base（Root √）" else base
    }

    private fun pushNetRate(raw: Long?) {
        if (raw == null) return
        netRateWindow.addLast(raw)
        while (netRateWindow.size > 3) netRateWindow.removeFirst()
        netRateSmooth = netRateWindow.sum() / netRateWindow.size
        // v0.15.29: repaint the standalone net-speed line here too —
        // with the HUD off but the sampler kept alive by 超分/智能，
        // the line stayed on its initial "⬇ —" forever (field photo
        // 2026-11-02 19:30).
        if (::netText.isInitialized && !perfHudOn && Prefs.showNetSpeed(this)) {
            netText.text = if (isNetworkItem()) "⬇ ${formatRate(netRateSmooth)}" else "本地播放"
        }
    }

    private fun isNetworkItem(): Boolean {
        val u = currentUri()
        return u.startsWith("http") || u.startsWith("cinema-smb://")
    }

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

    /** v0.14.5: the HUD's media row, directly under the decoder
     * line — 「分辨率 · 帧率 · 码率」 from the SAME sources the
     * info dialog reads, so the two surfaces never disagree:
     * resolution from videoWidth/videoHeight, frame rate from
     * the measured output rate (getVideoOutputFramesPerSecond)
     * first with the track's nominal frame-rate string as
     * fallback, bitrate from the track's bit-rate string. A
     * field with no readable source shows 「—」, never a
     * fabricated value, and the row itself never disappears. */
    private fun mpvHudMediaInfoText(): String {
        val p = player
        if (p == null || !prepared) return "— · — · —"
        // v0.15.6: live size (the observed caches can stick at 0).
        val (hw, hh) = try { p.videoSizeLive() } catch (_: Exception) { 0 to 0 }
        val res = if (hw > 0 && hh > 0) "${hw}×${hh}" else "—"
        val outFps = try { p.videoOutputFramesPerSecond } catch (_: Exception) { 0f }
        val fps = when {
            outFps > 0f -> String.format(java.util.Locale.US, "%.0f fps", outFps)
            else -> mpvTrackFormatText(
                MpvEngine.TRACK_VIDEO, MpvEngine.FMT_FRAME_RATE
            )?.let { if (it.contains("fps")) it else "$it fps" } ?: "—"
        }
        val br = mpvVideoBitrateText() ?: "—"
        return "$res · $fps · $br"
    }

    /**
     * v0.14.6: video bitrate text, same calibre as the Exo page —
     * the track's reported bit-rate string when ijk exposes one;
     * when it does not (the user's Iwara files), derive the file's
     * average bitrate from the scanned size ÷ duration and label
     * it 約； null when neither source exists.
     */
    private fun mpvVideoBitrateText(): String? {
        mpvTrackFormatText(
            MpvEngine.TRACK_VIDEO, MpvEngine.FMT_BIT_RATE
        )?.let { return it }
        val size = epSizes.getOrNull(index) ?: 0L
        val durMs = try { player?.duration ?: -1L } catch (_: Exception) { -1L }
        if (size > 0 && durMs > 0) {
            val bps = size * 8_000.0 / durMs
            if (bps >= 1000.0) return "约 " + fmtBitrate(
                if (bps >= Int.MAX_VALUE.toDouble()) Int.MAX_VALUE else bps.toInt()
            )
        }
        return null
    }

    private fun updateHudText(snap: PerfSampler.Snap) {
        hudText.text = mpvHudDecoderText()
        hudMediaText.text = mpvHudMediaInfoText()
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
            snap.thermals[cls]?.let { temps += "$cls ${String.format(java.util.Locale.US, "%.1f", it)}℃" }
        }
        snap.battery?.tempC?.let { temps += "电池 ${String.format(java.util.Locale.US, "%.1f", it)}℃" }
        if (temps.isNotEmpty()) {
            sb.append("\n温度 ").append(temps.joinToString(" · "))
        }
        if (Prefs.showNetSpeed(this)) {
            sb.append("\n网速 ").append(
                if (isNetworkItem()) formatRate(netRateSmooth) else "本地播放"
            )
        }
        sb.append("\n耗电 ").append(powerRowText(snap.battery?.levelPct))
        hudBodyText.text = sb.toString()
        // v0.15.19: updateHudVisibility's clamp ran with LAST
        // tick's height; re-clamp once THIS text has laid out so
        // a grown panel can never push its last row off-screen
        // (the LG clipped power-row photo).
        hudBox.post { updateHudVisibility() }
    }

    // ---------------------------------------------------------------
    // Power accounting — same calibre and formulas as the Exo page
    // (whole-device current integration; the row says so).
    // ---------------------------------------------------------------

    private fun resetItemPower() {
        itemPowerMah = 0.0
        itemPowerSamples = 0
        itemPowerLastMs = 0L
        itemStartLevel = try { perf.battery()?.levelPct } catch (_: Exception) { null } ?: -1
    }

    private fun powerRowText(curLevel: Int?): String {
        // v0.14.10 (user request): remaining battery level rides this row —
        // BATTERY_PROPERTY_CAPACITY stays readable even when the current
        // interface yields nothing on this MTK build.
        val remain = if (curLevel != null && curLevel >= 0) " · 剩余电量 ${curLevel}%" else ""
        if (itemPowerSamples == 0) return "不可读（电流接口无数据）" + remain
        val cap = perf.batteryCapacityMah()
        val pct = when {
            cap != null && cap > 0 ->
                String.format(java.util.Locale.US, "约 %.1f%%", itemPowerMah / cap * 100.0)
            itemStartLevel >= 0 && curLevel != null ->
                "约 ${(itemStartLevel - curLevel).coerceAtLeast(0)}%（电量格差）"
            else -> "约 —%"
        }
        return String.format(java.util.Locale.US, "已耗 %.0f mAh · %s", itemPowerMah, pct) + remain
    }

    private fun samplePower() {
        val b = perf.battery() ?: return
        if (sessionStartLevel < 0) sessionStartLevel = b.levelPct
        b.voltageMv?.let { if (it > 0) lastVoltageMv = it }
        val ma = b.currentMa
        if (ma == null || ma <= 0) {
            itemPowerLastMs = 0L
            return
        }
        currentSumMa += ma
        currentSamples++
        integratedMah += ma * (5.0 / 3600.0)
        val nowMs = SystemClock.elapsedRealtime()
        if (itemPowerLastMs > 0) {
            val dtH = (nowMs - itemPowerLastMs) / 3_600_000.0
            if (dtH > 0 && dtH <= 0.05) itemPowerMah += ma * dtH
        }
        itemPowerLastMs = nowMs
        itemPowerSamples++
    }

    // ---------------------------------------------------------------
    // Manual power recording — the Exo page's v0.10 recorder ported
    // verbatim in semantics: an independent 5-second sampler with
    // real elapsed-time integration; whole-device estimates, labelled
    // as such. Chip toggle → report dialog; onDestroy silent-saves.
    // ---------------------------------------------------------------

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
        powerTitle = currentTitle().ifBlank { "当前视频" }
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
                kotlinx.coroutines.delay(5_000)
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
        b.voltageMv?.let {
            if (it > 0) {
                powerVoltageSum += it
                powerVoltageSamples++
            }
        }
        val ma = b.currentMa ?: return
        if (ma <= 0) return
        powerCurrentSum += ma
        powerCurrentSamples++
        if (dtHours > 0) powerMah += ma * dtHours
    }

    /** Ends the active recording (if any), persists it to the shared
     * PowerRecords store and returns it; null when not recording. */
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
        powerChipRef?.text = "耗电"
        refreshChipStates()
        return rec
    }

    private fun updatePowerChipLabel() {
        val chipView = powerChipRef ?: return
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
            sb.append(String.format(java.util.Locale.US, "估算耗电：约 %.0f mAh", rec.mah))
            if (rec.byLevelFallback) sb.append("（按电量差估算：电流接口全程无数据）")
            sb.append('\n')
        } else {
            sb.append("估算耗电：不可用（电流与电池容量数据均缺失）\n")
        }
        rec.avgCurrentMa?.let { sb.append("平均电流：$it mA\n") }
        rec.avgPowerW?.let { sb.append(String.format(java.util.Locale.US, "平均功率：约 %.1f W\n", it)) }
        rec.mahPerHour?.let { sb.append(String.format(java.util.Locale.US, "每小时约：%.0f mAh\n", it)) }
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

    /** 1-second stats loop — the Exo page's loop, re-based on this
     * page's Handler tick: Wi-Fi lock upkeep lives in tickOnce; here
     * run play-time/traffic accounting, the sleep deadline, power
     * sampling and HUD/info refresh. */
    private val statsRunnable = object : Runnable {
        override fun run() {
            if (destroyed) return
            statsTick++
            updateHudVisibility()
            if (powerRecording) updatePowerChipLabel()
            val p = player
            val playing = try { p?.isPlaying == true } catch (_: Exception) { false }
            if (p != null && prepared && playing) {
                playTimeMs += 1_000
                maybeSkipOutro(p)
                val rx = perf.uidRxBytes()
                if (rx >= 0) {
                    if (lastRxForAvg >= 0 && rx >= lastRxForAvg) {
                        sessionRxBytes += rx - lastRxForAvg
                    }
                    lastRxForAvg = rx
                }
                if (statsTick % 5 == 0) samplePower()
            } else if (statsTick % 5 == 0) {
                lastRxForAvg = perf.uidRxBytes()
                itemPowerLastMs = 0L // paused: break the power dt chain
            }
            if (sleepDeadlineMs > 0) {
                if (SystemClock.elapsedRealtime() >= sleepDeadlineMs) {
                    sleepDeadlineMs = 0
                    try {
                        player?.pause()
                    } catch (_: Exception) {
                    }
                    playBtn.text = "▶"
                    updateSleepChip()
                    refreshChipStates()
                    toast("睡眠定时到了，已暂停播放")
                    showControls()
                } else {
                    updateSleepChip()
                }
            }
            try { player?.drainMpvLog() } catch (_: Exception) { }
            maybePatchSelfCheck()
            maybeVoSelfHeal()
            if (perfHudOn || infoOpen ||
                (Prefs.mpvSuperRes(this@MpvPlayerActivity) && prepared) ||
                (smartOn && prepared) ||
                (enhHdrPending && prepared) ||
                (prepared && !wdDone)
            ) {
                lifecycleScope.launch {
                    val snap = withContext(Dispatchers.IO) { perf.sample() }
                    if (destroyed) return@launch
                    latestSnap = snap
                    maybeThermalStepDown(snap)
                    maybeDropStepDown()
                    learnTick()
                    watchdogTick()
                    maybeSmartAdjust(snap)
                    maybeEnhanceLateApply()
                    pushNetRate(snap.netBytesPerSec)
                    if (perfHudOn) updateHudText(snap)
                    if (infoOpen) refreshMpvInfoText()
                }
            } else if (Prefs.showNetSpeed(this@MpvPlayerActivity)) {
                lifecycleScope.launch {
                    val rate = withContext(Dispatchers.IO) { perf.sampleNetRate() }
                    if (destroyed) return@launch
                    pushNetRate(rate)
                    netText.text = if (isNetworkItem()) "⬇ ${formatRate(netRateSmooth)}" else "本地播放"
                }
            }
            if (fpsHudOn && ::fpsWindow.isInitialized) fpsWindow.tick()
            handler.postDelayed(this, 1_000)
        }
    }

    // ---------------------------------------------------------------
    // Player lifecycle
    // ---------------------------------------------------------------

    private fun openCurrent() {
        // Per-entry source follows the item (bug-hunt F11).
        epSourceIds.getOrNull(index)?.takeIf { it.isNotBlank() }?.let { sid ->
            sourceId = sid
            source = Sources.find(this, sid) ?: source
        }
        prefAppliedIndex = -1
        releasePlayer()
        disarmMpvOpenDeadline()
        mpvOpenTimeoutShown = false
        prepared = false
        errorDialogShown = false
        fxDiagLogged = false // v0.14.4: per-item FX attach log gate
        subtitleText.text = ""
        titleText.text = currentTitle()
        loadingBox.visibility = View.VISIBLE
        val uri = currentUri()
        val p = MpvEngine()
        player = p
        p.mpvLogFilePath = java.io.File(filesDir, "mpv_log.txt").absolutePath
        try {
            p.setOnPreparedListener { mp -> onPrepared(mp) }
            p.setOnCompletionListener { onItemCompleted() }
            p.setOnErrorListener { _, what, extra ->
                DiagLog.log("播放", "MPV 错误 what=$what extra=$extra 第${index + 1}条")
                showExoRetryDialog("错误 $what / $extra")
                true
            }
            p.setOnInfoListener { _, what, _ ->
                when (what) {
                    MpvEngine.INFO_BUFFERING_START ->
                        loadingBox.visibility = View.VISIBLE
                    MpvEngine.INFO_BUFFERING_END ->
                        if (prepared) loadingBox.visibility = View.GONE
                }
                true
            }
            p.setOnVideoSizeChangedListener { _, _, _, _, _ -> fitSurface() }
            surfaceHolder?.let { p.setDisplay(it) }
            when {
                uri.startsWith("cinema-smb://") -> {
                    val t = parseSmbItemUri(uri)
                    val src = source
                    if (t == null || src == null) throw IllegalStateException("SMB 源信息缺失")
                    val ds = SmbPositionalSource(src, t.second, t.third)
                    smbDs = ds
                    p.setDataSource(ds)
                }
                uri.startsWith("content://") -> {
                    val ds = ContentPositionalSource(this, Uri.parse(uri))
                    contentDs = ds
                    p.setDataSource(ds)
                }
                uri.startsWith("http") -> {
                    val auth = source?.basicAuth()
                    if (auth != null) {
                        p.setDataSource(uri, mapOf("Authorization" to auth))
                    } else {
                        p.setDataSource(uri)
                    }
                }
                else -> p.setDataSource(uri)
            }
            p.prepareAsync()
            armMpvOpenDeadline()
        } catch (e: Exception) {
            showExoRetryDialog(e.message ?: "打开失败")
        }
        updateStepButtons()
    }


    /** Bug-hunt F1: per-item memory shared with Exo via ItemState —
     * speed + audio/subtitle language (ids are kernel-specific, so
     * language is the cross-kernel key; Exo keeps its exact id). */
    private fun applyItemPref() {
        val p = player ?: return
        val pref = ItemState.getPref(this, ItemState.key(sourceId, currentUri())) ?: return
        try {
            pref.speed?.let { sp ->
                val idx = SPEEDS.indices.minByOrNull { kotlin.math.abs(SPEEDS[it] - sp) } ?: 3
                speedIdx = idx
                speedChipRef?.text = speedLabel()
            }
            val infos = try { p.trackInfo ?: emptyArray() } catch (_: Exception) { emptyArray() }
            fun pick(types: List<Int>, lang: String?): Int? {
                if (lang.isNullOrBlank()) return null
                return infos.withIndex().firstOrNull {
                    it.value.trackType in types &&
                        it.value.language?.lowercase()?.startsWith(lang.lowercase()) == true
                }?.index
            }
            pick(listOf(MpvEngine.TRACK_AUDIO), pref.audioLang)?.let { p.selectTrack(it) }
            if (pref.subOff) {
                infos.withIndex().filter { it.value.trackType in listOf(MpvEngine.TRACK_TIMEDTEXT, MpvEngine.TRACK_SUBTITLE) }
                    .forEach { try { p.deselectTrack(it.index) } catch (_: Exception) {} }
            } else {
                pick(listOf(MpvEngine.TRACK_TIMEDTEXT, MpvEngine.TRACK_SUBTITLE), pref.subLang)?.let { p.selectTrack(it) }
            }
        } catch (_: Exception) {
        }
    }

    private fun snapshotItemPref() {
        val p = player ?: return
        if (!prepared || prefAppliedIndex != index) return
        try {
            val infos = try { p.trackInfo ?: emptyArray() } catch (_: Exception) { emptyArray() }
            fun selectedLang(types: List<Int>): String? {
                for (t in types) {
                    val sel = try { p.getSelectedTrack(t) } catch (_: Exception) { -1 }
                    val info = infos.getOrNull(sel)
                    if (info != null && info.trackType in types) return info.language
                }
                return null
            }
            val hasSub = infos.any { it.trackType in listOf(MpvEngine.TRACK_TIMEDTEXT, MpvEngine.TRACK_SUBTITLE) }
            val subLang = selectedLang(listOf(MpvEngine.TRACK_TIMEDTEXT, MpvEngine.TRACK_SUBTITLE))
            val old = ItemState.getPref(this, ItemState.key(sourceId, currentUri()))
            ItemState.setPref(
                this, ItemState.key(sourceId, currentUri()),
                ItemPref(
                    old?.audioId, selectedLang(listOf(MpvEngine.TRACK_AUDIO)) ?: old?.audioLang,
                    old?.subId, subLang ?: old?.subLang,
                    hasSub && subLang == null, SPEEDS[speedIdx]
                )
            )
        } catch (_: Exception) {
        }
    }

    private fun onPrepared(mp: MpvEngine) {
        disarmMpvOpenDeadline() // v0.13.2: the open made it
        prepared = true
        loadingBox.visibility = View.GONE
        val dur = mp.duration
        if (dur > 0) {
            seekBar.max = dur.toInt()
            durText.text = fmtTime(dur)
        }
        fitSurface()
        // v0.16.5: 引擎每条新建，比例档要重灌（适应档即 mpv 默认，
        // 不必多此一举）。
        if (resizeMode != 0) mp.setVideoScaleMode(resizeMode)
        skipOutroHandled = false
        // v0.15.82: flush the previous file's learning
        // segment before its key state is wiped below.
        closeLearnSegment()
        srThermalOffset = 0
        srDropOffset = 0
        srLowBitrate = false
        srBitrateChecked = false
        srLearnApplied = false
        learnFileKey = ""
        learnSegPlayMs = 0L
        learnSegBad = false
        learnMisBase = -1L
        learnLastTickMs = 0L
        // v0.15.83: arm the stall watchdog for the new
        // file — unless this prepare IS the watchdog's own
        // reload of the same file (its one shot is spent).
        wdDone = wdFiredForUri.isNotEmpty() &&
            wdFiredForUri == currentUri()
        wdLastProgressMs = SystemClock.elapsedRealtime()
        wdLastPosSec = 0.0
        srDropChangedMs = 0L
        srCensusRebuildDone = false
        srLastChangeMs = 0L
        srHotSinceMs = 0L
        srHotTarget = 0
        // v0.15.47: these two were missing from the per-file
        // reset — a stale cool-sustain from the previous file
        // could pre-satisfy the 90 s recovery rule here, and
        // the old file's last samples polluted this file's
        // rolling mean.
        srCoolSinceMs = 0L
        srCoolPausedAtMs = 0L
        srSocWindow.clear()
        dropLastCount = -1L
        dropLastCheckMs = 0L
        dropCalmWindows = 0
        srChainKey = ""
        enhChainKey = ""
        enhHdrSkipKey = ""
        enhHdrPending = false
        applySuperRes()
        applyInterp()
        applyMpvAudioPrefs()
        smartLastChangeMs = 0L
        smartCalmWindows = 0
        smartDropWindows = 0
        smartDropLastCount = -1L
        smartDropLastMs = 0L
        smartPausedFloor = false
        interpShed = false
        smartFeedforward("开播算账")
        maybeMatchFrameRate(frameRateFps(mp).toFloat())
        refreshChipStates()
        loadExternalSubtitles(mp)
        applyItemPref()
        prefAppliedIndex = index
        // One-shot entry seek: explicit startMs / saved resume wins;
        // fresh episodes (no saved progress) get the skip-intro jump.
        val skipIntro = Prefs.skipIntroSeconds(this)
        when {
            pendingSeekMs > 0 && !startMsConsumed -> {
                startMsConsumed = true
                if (dur <= 0 || pendingSeekMs < dur - 3_000) mp.seekTo(pendingSeekMs)
            }
            isEpisode && skipIntro > 0 && dur > skipIntro * 1000L + 30_000 ->
                mp.seekTo(skipIntro * 1000L)
        }
        if (speedIdx != 3) mp.setSpeed(SPEEDS[speedIdx])
        audioGuard?.request()
        mp.start()
        playBtn.text = "⏸"
        scheduleHide()
        // v0.14.4: AudioFx attach to THIS kernel's audio session
        // (IjkMediaPlayer.getAudioSessionId — verified present).
        attachFx()
    }

    private fun onItemCompleted() {
        saveProgress(finished = true)
        // v0.14.4: 「播完当前」 sleep wins over every play mode.
        if (sleepAfterCurrent) {
            sleepAfterCurrent = false
            playBtn.text = "▶"
            updateSleepChip()
            refreshChipStates()
            showControls()
            toast("睡眠定时：本集播完，已暂停")
            return
        }
        when (playMode) {
            2 -> { // 单集循环
                player?.seekTo(0)
                player?.start()
            }
            1 -> stepItem(1, wrap = true) // 列表循环
            3 -> { // 随机
                if (playlist.size > 1) {
                    var n = index
                    while (n == index) n = playlist.indices.random()
                    goToItem(n)
                } else {
                    player?.seekTo(0)
                    player?.start()
                }
            }
            else -> if (!stepItem(1)) { // 顺序：播完停在末帧
                playBtn.text = "▶"
                showControls()
            }
        }
    }

    private fun stepItem(delta: Int, wrap: Boolean = false): Boolean {
        val n = index + delta
        val target = when {
            n in playlist.indices -> n
            wrap && playlist.isNotEmpty() -> (n + playlist.size) % playlist.size
            else -> return false
        }
        goToItem(target)
        return true
    }

    private fun goToItem(target: Int) {
        snapshotItemPref()
        saveProgress()
        clearAbRepeat() // v0.14.4: A-B range never crosses items
        resetItemPower() // v0.14.4: per-item power row restarts
        index = target
        // v0.14.4: a running power recording keeps its starting
        // title; the drift is noted on the record, as on the Exo page.
        if (powerRecording) {
            val t = currentTitle()
            if (t.isNotBlank() && t != powerTitle) {
                powerNote = "开始于《$powerTitle》，期间切至《$t》"
            }
        }
        startMsConsumed = true // queue hops never inherit the entry resume point
        pendingSeekMs = -1L
        // …but a saved position for THAT item still resumes.
        val uri = currentUri()
        lifecycleScope.launch {
            val saved = withContext(Dispatchers.IO) {
                AppDb.get(this@MpvPlayerActivity).progressDao().get(uri)
            }
            if (saved != null && saved.positionMs > 0 && index == target && !prepared) {
                pendingSeekMs = saved.positionMs
                startMsConsumed = false
            }
        }
        openCurrent()
    }

    private fun releasePlayer() {
        // v0.14.4: the FX chain hangs off the player's audio session;
        // it dies with the player and is rebuilt on the next prepare.
        releaseEqualizer()
        releaseExtraFx()
        try {
            player?.setDisplay(null)
            player?.stop()
        } catch (_: Exception) {
        }
        try {
            player?.release()
        } catch (_: Exception) {
        }
        player = null
        try {
            smbDs?.close()
        } catch (_: Exception) {
        }
        smbDs = null
        try {
            contentDs?.close()
        } catch (_: Exception) {
        }
        contentDs = null
    }

    private fun togglePlay() {
        val p = player ?: return
        if (!prepared) return
        if (p.isPlaying) {
            p.pause()
            playBtn.text = "▶"
            saveProgress()
        } else {
            audioGuard?.request()
            p.start()
            playBtn.text = "⏸"
            scheduleHide()
        }
    }

    private fun updateStepButtons() {
        val hasPrev = index > 0 || playMode == 1
        val hasNext = index < playlist.lastIndex || playMode == 1
        prevBtn.isEnabled = hasPrev
        nextBtn.isEnabled = hasNext
        prevBtn.alpha = if (hasPrev) 1f else 0.35f
        nextBtn.alpha = if (hasNext) 1f else 0.35f
    }

    private fun fitSurface() {
        val p = player ?: return
        val vw = p.videoWidth
        val vh = p.videoHeight
        if (vw <= 0 || vh <= 0) return
        // v0.16.5: 拉伸/裁剪两档把 surface 铺满整屏，缩放交给
        // mpv 自己的 keepaspect/panscan（setVideoScaleMode）；
        // 适应档维持原来的等比贴合盒。
        if (resizeMode != 0) {
            val lp = surfaceView.layoutParams as FrameLayout.LayoutParams
            if (lp.width != FrameLayout.LayoutParams.MATCH_PARENT ||
                lp.height != FrameLayout.LayoutParams.MATCH_PARENT
            ) {
                lp.width = FrameLayout.LayoutParams.MATCH_PARENT
                lp.height = FrameLayout.LayoutParams.MATCH_PARENT
                lp.gravity = Gravity.CENTER
                surfaceView.layoutParams = lp
            }
            return
        }
        val dm = resources.displayMetrics
        val sw = dm.widthPixels
        val sh = dm.heightPixels
        val scale = minOf(sw.toFloat() / vw, sh.toFloat() / vh)
        val w = (vw * scale).toInt()
        val h = (vh * scale).toInt()
        val lp = surfaceView.layoutParams as FrameLayout.LayoutParams
        if (lp.width != w || lp.height != h) {
            lp.width = w
            lp.height = h
            lp.gravity = Gravity.CENTER
            surfaceView.layoutParams = lp
        }
    }

    // ---------------------------------------------------------------
    // Progress (same Room table / entity as the Exo kernel)
    // ---------------------------------------------------------------

    private fun saveProgress(finished: Boolean = false) {
        val p = player ?: return
        if (!prepared) return
        val pos = p.currentPosition
        val dur = p.duration
        if (dur <= 0 || pos <= 0) return
        val e = ProgressEntity(
            currentUri(), currentTitle(),
            if (finished) dur else pos, dur, System.currentTimeMillis()
        )
        val appCtx = applicationContext
        Thread {
            try { kotlinx.coroutines.runBlocking { AppDb.get(appCtx).progressDao().upsert(e) } } catch (_: Exception) {}
        }.start()
    }

    private fun scheduleTick() {
        handler.postDelayed(object : Runnable {
            override fun run() {
                if (destroyed) return
                tickOnce()
                handler.postDelayed(this, 500)
            }
        }, 500)
    }

    private fun tickOnce() {
        val p = player ?: return
        if (prepared && !scrubbing) {
            val dur = p.duration
            val pos = p.currentPosition
            if (dur > 0) {
                seekBar.max = dur.toInt()
                seekBar.progress = pos.coerceIn(0L, dur).toInt()
                posText.text = fmtTime(pos)
                durText.text = fmtTime(dur)
            }
        }
        // v0.14.4: A-B repeat enforcement (same rule as the Exo page:
        // reaching B jumps back to A; the range dies on item change).
        if (prepared && abA >= 0 && abB > abA) {
            try {
                if (p.currentPosition >= abB) p.seekTo(abA)
            } catch (_: Exception) {
            }
        }
        if (++saveTick % 10 == 0) { saveProgress(); snapshotItemPref() } // every ~5 s
        val wantWifi = Prefs.wifiLockEnabled(this) &&
            (currentUri().startsWith("http") || currentUri().startsWith("cinema-smb://")) &&
            p.isPlaying
        try {
            wifiKeepAlive.update(wantWifi)
        } catch (_: Exception) {
        }
    }

    // ---------------------------------------------------------------
    // v0.14.4: sleep timer / A-B repeat / night mode / playback lock
    // / frame capture / background play — Exo-page parity, same
    // semantics and copy. (PiP already existed on this page.)
    // ---------------------------------------------------------------

    private fun showSleepDialog() {
        val labels = arrayOf("关闭", "15 分钟", "30 分钟", "45 分钟", "60 分钟", "播完当前")
        PlayerDialogs.showChoice(this, "睡眠定时", labels.toList(), checked = -1) { which ->
            when (which) {
                0 -> {
                    sleepDeadlineMs = 0
                    sleepAfterCurrent = false
                }
                5 -> {
                    sleepDeadlineMs = 0
                    sleepAfterCurrent = true
                    toast("将在本集播完后暂停")
                }
                else -> {
                    sleepAfterCurrent = false
                    sleepDeadlineMs = SystemClock.elapsedRealtime() + which * 15L * 60_000L
                    toast("将在 ${which * 15} 分钟后暂停")
                }
            }
            updateSleepChip()
            refreshChipStates()
        }
    }

    private fun updateSleepChip() {
        val tv = sleepChipRef ?: return
        tv.text = when {
            sleepAfterCurrent -> "睡眠 播完"
            sleepDeadlineMs > 0 -> {
                val remainMs = sleepDeadlineMs - SystemClock.elapsedRealtime()
                if (remainMs > 0) "睡眠 ${(remainMs / 60_000L).toInt() + 1}分" else "睡眠"
            }
            else -> "睡眠"
        }
    }

    private fun cycleAbRepeat() {
        val p = player
        if (p == null || !prepared) {
            toast("开始播放后可设置 A-B 重复")
            return
        }
        val pos = try { p.currentPosition } catch (_: Exception) { 0L }
        when {
            abA < 0 -> {
                abA = pos
                abChipRef?.text = "A-B 设B点"
                toast("A 点已设：${fmtTime(abA)}，再点一次设 B 点")
            }
            abB < 0 -> {
                if (pos <= abA + 500) {
                    toast("B 点需在 A 点之后")
                    return
                }
                abB = pos
                abChipRef?.text = "A-B 开"
                toast("A-B 重复已开：${fmtTime(abA)} → ${fmtTime(abB)}")
            }
            else -> {
                clearAbRepeat()
                toast("A-B 重复已关")
            }
        }
        refreshChipStates()
    }

    private fun clearAbRepeat() {
        abA = -1
        abB = -1
        abChipRef?.text = "A-B"
    }

    private fun nightLabel(): String = when (nightLevel) {
        1 -> "夜间 弱"
        2 -> "夜间 强"
        else -> "夜间"
    }

    private fun applyNight() {
        nightOverlay.visibility = if (nightLevel > 0) View.VISIBLE else View.GONE
        nightOverlay.setBackgroundColor(
            when (nightLevel) {
                1 -> 0x33FF9A3C
                2 -> 0x55FF9A3C
                else -> Color.TRANSPARENT
            }
        )
        nightChipRef?.text = nightLabel()
    }

    private fun cycleNight() {
        nightLevel = (nightLevel + 1) % 3
        Prefs.setNightMode(this, nightLevel)
        applyNight()
        refreshChipStates()
        toast(
            when (nightLevel) {
                1 -> "夜间模式：弱"
                2 -> "夜间模式：强"
                else -> "夜间模式已关"
            }
        )
    }

    private fun lockControls() {
        controlsLocked = true
        handler.removeCallbacks(hideRunnable)
        controls.visibility = View.GONE
        unlockBtn.visibility = View.VISIBLE
        toast("已锁定，长按右侧角标解锁")
    }

    private fun unlockControls() {
        controlsLocked = false
        unlockBtn.visibility = View.GONE
        showControls()
    }

    private fun captureFrame() {
        val p = player
        if (p == null || !prepared) {
            toast("开始播放后可截图")
            return
        }
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.N) {
            toast("当前系统版本不支持截图")
            return
        }
        try {
            val w = surfaceView.width
            val h = surfaceView.height
            if (w <= 0 || h <= 0) {
                toast("截图失败：画面未就绪")
                return
            }
            val bitmap = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888)
            PixelCopy.request(
                surfaceView, bitmap,
                { result ->
                    if (result == PixelCopy.SUCCESS) {
                        saveFrame(bitmap)
                    } else {
                        toast("截图失败")
                    }
                },
                handler
            )
        } catch (_: Exception) {
            toast("截图失败")
        }
    }

    private fun saveFrame(bitmap: Bitmap) {
        val name = "极播截图_${System.currentTimeMillis()}.png"
        var ok = false
        try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                val values = ContentValues().apply {
                    put(MediaStore.Images.Media.DISPLAY_NAME, name)
                    put(MediaStore.Images.Media.MIME_TYPE, "image/png")
                    put(
                        MediaStore.Images.Media.RELATIVE_PATH,
                        Environment.DIRECTORY_PICTURES + "/极播"
                    )
                }
                val uri = contentResolver.insert(
                    MediaStore.Images.Media.EXTERNAL_CONTENT_URI, values
                )
                if (uri != null) {
                    contentResolver.openOutputStream(uri)?.use { out ->
                        bitmap.compress(Bitmap.CompressFormat.PNG, 100, out)
                    }
                    ok = true
                }
            } else {
                @Suppress("DEPRECATION")
                val dir = Environment.getExternalStoragePublicDirectory(
                    Environment.DIRECTORY_PICTURES
                )
                val folder = java.io.File(dir, "极播")
                folder.mkdirs()
                java.io.FileOutputStream(java.io.File(folder, name)).use { out ->
                    bitmap.compress(Bitmap.CompressFormat.PNG, 100, out)
                }
                ok = true
            }
        } catch (_: Exception) {
            ok = false
        }
        toast(if (ok) "截图已存到相册「极播」" else "截图保存失败")
    }

    private fun toggleBackgroundPlay() {
        if (Prefs.isTv) { toast("TV 版不支持后台播放"); return }
        bgPlayOn = !bgPlayOn
        if (bgPlayOn) {
            requestNotificationPermission(this)
            BackgroundPlayService.start(this, currentTitle(), MpvPlayerActivity::class.java)
            bgServiceStarted = true
            toast("后台播放已开，退出界面继续放声音")
        } else {
            BackgroundPlayService.stop(this)
            bgServiceStarted = false
            toast("后台播放已关")
        }
        refreshChipStates()
    }

    // ---------------------------------------------------------------
    // v0.14.4: AudioFx on the IJK audio session. Recon (javap on the
    // shipped ijkplayer AAR): IjkMediaPlayer exposes a NATIVE
    // getAudioSessionId() (inherited abstract on IMediaPlayer), so
    // the whole Exo-page FX chain — Equalizer / BassBoost /
    // Virtualizer / LoudnessEnhancer — attaches to IJK for real,
    // sharing the SAME Prefs state as the Exo page. The chain dies
    // with the player (releasePlayer) and is rebuilt per item in
    // attachFx() from onPrepared.
    // ---------------------------------------------------------------

    private fun mpvAudioSessionId(): Int = try {
        player?.audioSessionId ?: 0
    } catch (_: Exception) {
        0
    }

    /** Rebuild/release the FX chain against the CURRENT IJK session
     * whenever the saved settings demand it. Called from onPrepared
     * and from the panel. The first attach-with-intent per item is
     * written to the diagnostic log (v0.14.4 item 6). */
    private fun attachFx() {
        if (player == null || !prepared) return
        if (!Prefs.fxMaster(this)) {
            releaseEqualizer()
            releaseExtraFx()
            return
        }
        val wantEq = Prefs.eqEnabled(this)
        val wantExtra = fxWanted()
        if (wantEq && equalizer == null) initEqualizer()
        if (!wantEq && equalizer != null) releaseEqualizer()
        if (wantExtra && bassBoost == null && virtualizer == null && loudnessFx == null) {
            initExtraFx()
        }
        if (!wantExtra && (bassBoost != null || virtualizer != null || loudnessFx != null)) {
            releaseExtraFx()
        }
        applyFxEnabled()
        if ((wantEq || wantExtra) && !fxDiagLogged) {
            fxDiagLogged = true
            DiagLog.log(
                "音效",
                "MPV 会话 ${mpvAudioSessionId()} · EQ=${equalizer != null} " +
                    "低音=${bassBoost != null} 环绕=${virtualizer != null} 响度=${loudnessFx != null}"
            )
        }
    }

    private fun initEqualizer() {
        val session = mpvAudioSessionId()
        if (session <= 0) return
        try {
            val eq = Equalizer(0, session)
            equalizer = eq
            fxSessionId = session
            eqBandCount = eq.numberOfBands.toInt().coerceAtLeast(0)
            if (eqBandCount > 0) {
                eqMinLevel = eq.bandLevelRange[0].toInt()
                eqMaxLevel = eq.bandLevelRange[1].toInt()
            }
            val saved = Prefs.eqLevels(this)
            for (b in 0 until eqBandCount) {
                val v = if (b < saved.size) saved[b] else 0
                try {
                    eq.setBandLevel(
                        b.toShort(),
                        v.coerceIn(eqMinLevel, eqMaxLevel).toShort()
                    )
                } catch (_: Exception) {
                }
            }
        } catch (_: Exception) {
            equalizer = null
        }
    }

    private fun releaseEqualizer() {
        try {
            equalizer?.release()
        } catch (_: Exception) {
        }
        equalizer = null
    }

    private fun saveEqState() {
        val eq = equalizer ?: return
        val levels = IntArray(eqBandCount)
        for (b in 0 until eqBandCount) {
            levels[b] = try {
                eq.getBandLevel(b.toShort()).toInt()
            } catch (_: Exception) {
                0
            }
        }
        Prefs.setEq(this, true, levels)
    }

    private fun initExtraFx() {
        val session = mpvAudioSessionId()
        if (session <= 0) return
        val (bassOn, bassStr) = Prefs.fxBass(this)
        val (virtOn, virtStr) = Prefs.fxVirt(this)
        val (loudOn, loudStr) = Prefs.fxLoud(this)
        if (bassOn && bassBoost == null) {
            try {
                val bb = BassBoost(0, session)
                bb.setStrength((bassStr * 10).coerceIn(0, 1000).toShort())
                bassBoost = bb
            } catch (_: Exception) {
            }
        }
        if (virtOn && virtualizer == null) {
            try {
                val vz = Virtualizer(0, session)
                vz.setStrength((virtStr * 10).coerceIn(0, 1000).toShort())
                virtualizer = vz
            } catch (_: Exception) {
            }
        }
        if (loudOn && loudnessFx == null) {
            try {
                val le = LoudnessEnhancer(session)
                le.setTargetGain(loudGainMb(loudStr))
                loudnessFx = le
            } catch (_: Exception) {
            }
        }
        if (bassBoost != null || virtualizer != null || loudnessFx != null) {
            fxSessionId = session
        }
    }

    private fun releaseExtraFx() {
        try {
            bassBoost?.release()
        } catch (_: Exception) {
        }
        bassBoost = null
        try {
            virtualizer?.release()
        } catch (_: Exception) {
        }
        virtualizer = null
        try {
            loudnessFx?.release()
        } catch (_: Exception) {
        }
        loudnessFx = null
    }

    private fun applyFxEnabled() {
        val on = Prefs.fxMaster(this)
        try {
            equalizer?.enabled = on && Prefs.eqEnabled(this)
        } catch (_: Exception) {
        }
        try {
            bassBoost?.enabled = on && Prefs.fxBass(this).first
        } catch (_: Exception) {
        }
        try {
            virtualizer?.enabled = on && Prefs.fxVirt(this).first
        } catch (_: Exception) {
        }
        try {
            loudnessFx?.enabled = on && Prefs.fxLoud(this).first
        } catch (_: Exception) {
        }
    }

    private fun fxWanted(): Boolean {
        val bass = Prefs.fxBass(this)
        val virt = Prefs.fxVirt(this)
        val loud = Prefs.fxLoud(this)
        return bass.first || virt.first || loud.first
    }

    /** Loudness strength 0..100 → target gain: 0 at 0, up to +1200 mB. */
    private fun loudGainMb(strength: Int): Int =
        (strength.coerceIn(0, 100) * 12).coerceIn(0, 1200)

    private val eqPresets: List<Pair<String, IntArray>> = listOf(
        "默认" to intArrayOf(0, 0, 0, 0, 0),
        "流行" to intArrayOf(-150, 250, 400, 250, 100),
        "摇滚" to intArrayOf(400, 250, -100, 250, 450),
        "古典" to intArrayOf(300, 200, 100, 200, 300),
        "爵士" to intArrayOf(250, 150, -50, 150, 300),
        "低音" to intArrayOf(600, 400, 200, 0, 0),
        "高音" to intArrayOf(0, 0, 200, 400, 600),
        "人声" to intArrayOf(-200, 100, 450, 300, 100)
    )

    // ---------------------------------------------------------------
    // v0.15.29: chapters, flip, outro-skip and the MPV-native audio
    // chain. This kernel has no Android audio session, so its 音效
    // is libmpv's own filter chain, rebuilt from Prefs on every
    // change and re-applied on each prepare: 5-band EQ (ffmpeg
    // equalizer biquads through the lavfi bridge), reversed-stereo
    // pan, dynamic-range compression, loudness normalization, and
    // the audio-channels layout property.
    // ---------------------------------------------------------------

    private fun buildMpvAfChain(): String {
        val parts = mutableListOf<String>()
        if (Prefs.mpvEqOn(this)) {
            val g = Prefs.mpvEqGains(this)
            val freqs = intArrayOf(60, 250, 1000, 4000, 12000)
            val bands = (0 until 5)
                .filter { g[it] != 0 }
                .joinToString(",") { "equalizer=f=${freqs[it]}:t=q:w=1.2:g=${g[it]}" }
            if (bands.isNotEmpty()) parts += "lavfi=[$bands]"
        }
        if (Prefs.mpvChanMode(this) == 3) parts += "lavfi=[pan=stereo|c0=c1|c1=c0]"
        if (Prefs.mpvDynaudnorm(this)) parts += "dynaudnorm=f=150:g=15"
        if (Prefs.mpvLoudnorm(this)) parts += "loudnorm"
        return parts.joinToString(",")
    }

    private fun applyMpvAudioPrefs() {
        val p = player ?: return
        p.setAudioChannels(
            when (Prefs.mpvChanMode(this)) {
                1, 3 -> "stereo"
                2 -> "mono"
                else -> "auto"
            }
        )
        val chain = buildMpvAfChain()
        p.setAudioFilterChain(chain)
        DiagLog.log(
            "音效",
            "MPV 滤镜链下发：af=${chain.ifEmpty { "（空）" }} 声道模式=${Prefs.mpvChanMode(this)}"
        )
    }

    private fun showChaptersPanel() {
        val p = player ?: return
        val chs = p.chapters()
        if (chs.isEmpty()) {
            toast("本文件没有章节信息")
            return
        }
        val labels = chs.mapIndexed { i, c ->
            val t = c.title.trim()
            if (t.isNotEmpty()) "${i + 1}. $t · ${fmtTime(c.timeMs)}"
            else "${i + 1}. 章节 · ${fmtTime(c.timeMs)}"
        }
        PlayerDialogs.showChoice(this, "章节", labels, checked = p.currentChapterIndex()) { idx ->
            p.seekTo(chs[idx].timeMs)
            showControls()
        }
    }

    /** 跳过片尾：once per item, when the playhead enters the outro
     * window and a next item exists, step early. Bench runs, loop-one
     * mode and the last item are never touched. */
    private fun maybeSkipOutro(p: MpvEngine) {
        if (skipOutroHandled || benchActive) return
        val outro = Prefs.skipOutroSeconds(this)
        if (outro <= 0) return
        if (index >= playlist.lastIndex || playMode == 2) {
            skipOutroHandled = true
            return
        }
        val dur = p.duration
        val pos = p.currentPosition
        if (dur <= 0 || pos <= 0) return
        val remain = dur - pos
        if (remain in 1..(outro * 1000L) && pos > dur / 2) {
            skipOutroHandled = true
            if (stepItem(1)) toast("已跳过片尾")
        }
    }

    /** The document picker hands back a content:// URI; audio-add
     * needs a real path, so the file is copied into the cache dir
     * first (same pattern as the custom wallpaper import). */
    private fun importExternalAudio(uri: Uri) {
        toast("正在导入音轨…")
        Thread {
            val path = try {
                val dir = java.io.File(cacheDir, "extaudio").apply { mkdirs() }
                val mime = runCatching { contentResolver.getType(uri) }.getOrNull().orEmpty()
                val ext = mime.substringAfter('/', "bin").lowercase()
                    .replace(Regex("[^a-z0-9]"), "").take(5).ifEmpty { "bin" }
                val f = java.io.File(dir, "ext_${System.currentTimeMillis()}.$ext")
                val input = contentResolver.openInputStream(uri)
                    ?: throw java.io.IOException("no stream")
                input.use { ins -> f.outputStream().use { out -> ins.copyTo(out) } }
                if (f.length() > 0L) f.absolutePath else null
            } catch (_: Exception) {
                null
            }
            runOnUiThread {
                val p = player
                if (path != null && p != null && !destroyed) {
                    p.addAudioTrack(path, true)
                    toast("外挂音轨已加载并选中")
                    DiagLog.log("播放", "MPV 导入外挂音轨：$path")
                } else if (!destroyed) {
                    toast("音轨导入失败")
                }
            }
        }.start()
    }

    private fun showMpvAudioPanel() {
        val acc = PlayerDialogs.accentOf(this)
        val txt = PlayerDialogs.textOf()
        val sub = PlayerDialogs.subOf()
        fun dp(v: Int) = PlayerDialogs.dpOf(this, v)
        val gains = Prefs.mpvEqGains(this)
        PlayerDialogs.showCustom(this, "音效（MPV）") { root, _ ->
            fun sectionTitle(t: String) = TextView(this).apply {
                text = t
                setTextColor(sub)
                textSize = 12.5f
                setPadding(0, dp(14), 0, dp(6))
            }
            fun switchRow(label: String, checked: Boolean, note: String? = null, onChange: (Boolean) -> Unit): Switch {
                val row = LinearLayout(this).apply {
                    orientation = LinearLayout.HORIZONTAL
                    gravity = Gravity.CENTER_VERTICAL
                    setPadding(0, dp(4), 0, dp(4))
                }
                row.addView(
                    TextView(this).apply {
                        text = label
                        setTextColor(txt)
                        textSize = 15f
                    },
                    LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
                )
                val sw = Switch(this).apply { isChecked = checked }
                sw.setOnCheckedChangeListener { _, on -> onChange(on) }
                row.addView(sw)
                if (note == null) {
                    root.addView(row)
                } else {
                    val box = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
                    box.addView(row)
                    box.addView(TextView(this).apply {
                        text = note
                        setTextColor(sub)
                        textSize = 12f
                        setPadding(0, 0, 0, dp(4))
                    })
                    root.addView(box)
                }
                return sw
            }
            fun chip(label: String, active: Boolean): TextView = TextView(this).apply {
                text = label
                textSize = 13.5f
                gravity = Gravity.CENTER
                setTextColor(if (active) Color.WHITE else txt)
                background = GradientDrawable().apply {
                    shape = GradientDrawable.RECTANGLE
                    cornerRadius = dp(9).toFloat()
                    setColor(if (active) acc else 0x1FFFFFFF)
                }
                setPadding(dp(6), dp(7), dp(6), dp(7))
            }

            // --- 均衡器 ---
            root.addView(sectionTitle("均衡器（5 段，单位 dB）"))
            val eqSwitch = switchRow("均衡器开关", Prefs.mpvEqOn(this)) { on ->
                Prefs.setMpvEqOn(this, on)
                applyMpvAudioPrefs()
            }
            val presets = listOf(
                "平直" to intArrayOf(0, 0, 0, 0, 0),
                "流行" to intArrayOf(3, 2, 0, 2, 4),
                "摇滚" to intArrayOf(4, 2, -1, 3, 5),
                "古典" to intArrayOf(3, 2, 1, 2, 3),
                "爵士" to intArrayOf(2, 1, 0, 1, 3),
                "低音" to intArrayOf(6, 4, 2, 0, 0),
                "高音" to intArrayOf(0, 0, 2, 4, 6),
                "人声" to intArrayOf(-2, 1, 4, 3, 1)
            )
            val presetChips = mutableListOf<TextView>()
            fun paintPresets() {
                val match = presets.indexOfFirst { it.second.contentEquals(gains) }
                presetChips.forEachIndexed { i, ch ->
                    val on = i == match
                    ch.setTextColor(if (on) Color.WHITE else txt)
                    (ch.background as? GradientDrawable)?.setColor(if (on) acc else 0x1FFFFFFF)
                }
            }
            val freqLabels = listOf("60", "250", "1K", "4K", "12K")
            val sliders = mutableListOf<SeekBar>()
            val valueLabels = mutableListOf<TextView>()
            for (i in 0 until 5) {
                val row = LinearLayout(this).apply {
                    orientation = LinearLayout.HORIZONTAL
                    gravity = Gravity.CENTER_VERTICAL
                    setPadding(0, dp(2), 0, dp(2))
                }
                row.addView(TextView(this).apply {
                    text = freqLabels[i]
                    setTextColor(sub)
                    textSize = 13f
                    width = dp(38)
                })
                val bar = SeekBar(this).apply {
                    max = 24
                    progress = gains[i] + 12
                    setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
                        override fun onProgressChanged(b: SeekBar?, pr: Int, fromUser: Boolean) {
                            if (!fromUser) return
                            gains[i] = pr - 12
                            valueLabels[i].text = "%+d".format(gains[i])
                        }

                        override fun onStartTrackingTouch(b: SeekBar?) {}
                        override fun onStopTrackingTouch(b: SeekBar?) {
                            Prefs.setMpvEqGains(this@MpvPlayerActivity, gains)
                            if (!Prefs.mpvEqOn(this@MpvPlayerActivity)) {
                                Prefs.setMpvEqOn(this@MpvPlayerActivity, true)
                                eqSwitch.isChecked = true
                            }
                            applyMpvAudioPrefs()
                            paintPresets()
                        }
                    })
                }
                sliders += bar
                row.addView(bar, LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f))
                val vl = TextView(this).apply {
                    text = "%+d".format(gains[i])
                    setTextColor(txt)
                    textSize = 13f
                    width = dp(34)
                    gravity = Gravity.END
                }
                valueLabels += vl
                row.addView(vl)
                root.addView(row)
            }
            for (r in 0 until 2) {
                val row = LinearLayout(this).apply {
                    orientation = LinearLayout.HORIZONTAL
                    setPadding(0, dp(6), 0, 0)
                }
                for (c in 0 until 4) {
                    val (name, vec) = presets[r * 4 + c]
                    val ch = chip(name, false)
                    ch.setOnClickListener {
                        for (i in 0 until 5) {
                            gains[i] = vec[i]
                            sliders[i].progress = vec[i] + 12
                            valueLabels[i].text = "%+d".format(vec[i])
                        }
                        Prefs.setMpvEqGains(this, gains)
                        if (!Prefs.mpvEqOn(this)) {
                            Prefs.setMpvEqOn(this, true)
                            eqSwitch.isChecked = true
                        }
                        applyMpvAudioPrefs()
                        paintPresets()
                    }
                    presetChips += ch
                    val lp = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
                    if (c > 0) lp.marginStart = dp(6)
                    row.addView(ch, lp)
                }
                root.addView(row)
            }
            paintPresets()

            // --- 声道 ---
            root.addView(sectionTitle("声道"))
            val chanNames = listOf("自动", "立体声", "单声道", "反向")
            val chanRow = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
            val chanChips = mutableListOf<TextView>()
            fun paintChan() {
                val cur = Prefs.mpvChanMode(this)
                chanChips.forEachIndexed { i, ch ->
                    val on = i == cur
                    ch.setTextColor(if (on) Color.WHITE else txt)
                    (ch.background as? GradientDrawable)?.setColor(if (on) acc else 0x1FFFFFFF)
                }
            }
            chanNames.forEachIndexed { i, name ->
                val ch = chip(name, false)
                ch.setOnClickListener {
                    Prefs.setMpvChanMode(this, i)
                    applyMpvAudioPrefs()
                    paintChan()
                }
                chanChips += ch
                val lp = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
                if (i > 0) lp.marginStart = dp(6)
                chanRow.addView(ch, lp)
            }
            root.addView(chanRow)
            paintChan()

            // --- 音频处理 ---
            root.addView(sectionTitle("音频处理"))
            switchRow("音量标准化", Prefs.mpvLoudnorm(this), "片子之间音量忽大忽小，自动拉平，省得来回调") { on ->
                Prefs.setMpvLoudnorm(this, on)
                applyMpvAudioPrefs()
            }
            switchRow("动态范围压缩", Prefs.mpvDynaudnorm(this), "压小大声和小声的差距，爆炸不炸耳、对白更清楚，适合夜里和耳机") { on ->
                Prefs.setMpvDynaudnorm(this, on)
                applyMpvAudioPrefs()
            }
            root.addView(TextView(this).apply {
                text = "MPV 没有安卓音频会话，音效由它自家的滤镜链实现，和 Exo 页的系统音效互不影响。均衡改动在松手后生效。"
                setTextColor(sub)
                textSize = 11.5f
                setPadding(0, dp(10), 0, 0)
            })
        }
        scheduleHide()
    }

    /** Bottom-sheet FX panel — a mirror of the Exo page's panel
     * (same sections, same persistence), with the session note
     * adapted: effects hang on the IJK kernel's audio session here
     * and the settings are shared with the Exo page. */
    private fun showAudioFxPanel() {
        if (player == null || !prepared) {
            toast("开始播放后可用音效")
            return
        }
        // mpv renders audio through its own AudioTrack and exposes
        // no Android audio session, so the AudioFX chain can never
        // attach on this kernel. v0.15.29: instead of the old dead
        // end, open the native panel — this kernel's 音效 is its own
        // libmpv filter chain (EQ / channels / loudnorm / DRC).
        if (mpvAudioSessionId() <= 0) {
            showMpvAudioPanel()
            return
        }
        attachFx()
        val dlg = Dialog(this)
        dlg.requestWindowFeature(Window.FEATURE_NO_TITLE)
        val pad = dp(16)
        val rootCol = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(pad, dp(14), pad, dp(18))
            setBackgroundColor(0xFF23272E.toInt())
        }
        fun sectionTitle(t: String) = TextView(this).apply {
            text = t
            setTextColor(0xFFB9C2CC.toInt())
            textSize = 12f
            setPadding(0, dp(14), 0, dp(4))
        }
        fun noteText(t: String) = TextView(this).apply {
            text = t
            setTextColor(0xFF8A93A3.toInt())
            textSize = 11f
        }
        fun gateRow(label: String, checked: Boolean, onChange: (Boolean) -> Unit): Switch {
            val row = LinearLayout(this).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
            }
            val tv = TextView(this).apply {
                text = label
                setTextColor(Color.WHITE)
                textSize = 15f
            }
            val sw = Switch(this).apply { isChecked = checked }
            row.addView(tv, LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f))
            row.addView(sw)
            rootCol.addView(row)
            sw.setOnCheckedChangeListener { _, on -> onChange(on) }
            return sw
        }
        fun strengthBar(value: Int, onDone: (Int) -> Unit): SeekBar {
            val bar = SeekBar(this).apply {
                max = 100
                progress = value.coerceIn(0, 100)
            }
            bar.setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
                override fun onProgressChanged(b: SeekBar?, progress: Int, fromUser: Boolean) {
                    if (fromUser) onDone(progress)
                }
                override fun onStartTrackingTouch(b: SeekBar?) {}
                override fun onStopTrackingTouch(b: SeekBar?) {}
            })
            return bar
        }

        val title = TextView(this).apply {
            text = "音效"
            setTextColor(Color.WHITE)
            textSize = 17f
        }
        rootCol.addView(title)

        // Master + EQ gated on it, same as the Exo page.
        val gated = mutableListOf<View>()
        gateRow("音效总开关", Prefs.fxMaster(this)) { on ->
            Prefs.setFxMaster(this, on)
            if (on) attachFx()
            applyFxEnabled()
            val vis = if (on) View.VISIBLE else View.GONE
            gated.forEach { it.visibility = vis }
        }
        if (Prefs.eqEnabled(this) && equalizer == null && Prefs.fxMaster(this)) {
            initEqualizer()
        }
        val eq = equalizer
        if (eq == null) {
            rootCol.addView(noteText("均衡器不可用：MPV 音频会话未就绪。"))
        } else {
            val eqSw = gateRow("均衡器", Prefs.eqEnabled(this)) { on ->
                Prefs.setEq(this, on, Prefs.eqLevels(this))
                applyFxEnabled()
            }
            gated += eqSw.parent as View
            val presetRow = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
            for ((name, curve) in eqPresets) {
                val btn = TextView(this).apply {
                    text = name
                    setTextColor(Color.WHITE)
                    textSize = 13f
                    gravity = Gravity.CENTER
                    setPadding(dp(10), dp(6), dp(10), dp(6))
                    val chipBg = GradientDrawable()
                    chipBg.shape = GradientDrawable.RECTANGLE
                    chipBg.cornerRadius = dp(14).toFloat()
                    chipBg.setColor(0xB33A4249.toInt())
                    background = chipBg
                    setOnClickListener {
                        for (b in 0 until eqBandCount) {
                            val src = if (b < curve.size) curve[b]
                            else curve[(b * curve.size / eqBandCount).coerceIn(curve.indices)]
                            try {
                                eq.setBandLevel(
                                    b.toShort(),
                                    src.coerceIn(eqMinLevel, eqMaxLevel).toShort()
                                )
                            } catch (_: Exception) {
                            }
                        }
                        saveEqState()
                        applyFxEnabled()
                        toast("已应用预设：$name（拖动任意段可微调）")
                        dlg.dismiss()
                    }
                }
                presetRow.addView(
                    btn,
                    LinearLayout.LayoutParams(
                        LinearLayout.LayoutParams.WRAP_CONTENT,
                        LinearLayout.LayoutParams.WRAP_CONTENT
                    ).apply { marginEnd = dp(6) }
                )
            }
            val presetScroll = HorizontalScrollView(this).apply {
                isHorizontalScrollBarEnabled = false
                addView(presetRow)
            }
            gated += presetScroll
            rootCol.addView(presetScroll)
            for (b in 0 until eqBandCount) {
                val freqHz = try {
                    eq.getCenterFreq(b.toShort()) / 1000
                } catch (_: Exception) {
                    0
                }
                rootCol.addView(sectionTitle("频段 ${b + 1} · ${freqHz} Hz"))
                val cur = try {
                    eq.getBandLevel(b.toShort()).toInt()
                } catch (_: Exception) {
                    0
                }
                val range = (eqMaxLevel - eqMinLevel).coerceAtLeast(1)
                val slider = SeekBar(this).apply {
                    max = range
                    progress = (cur - eqMinLevel).coerceIn(0, range)
                }
                slider.setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
                    override fun onProgressChanged(sb: SeekBar?, progress: Int, fromUser: Boolean) {
                        if (!fromUser) return
                        val lvl = (eqMinLevel + progress).coerceIn(eqMinLevel, eqMaxLevel)
                        try {
                            eq.setBandLevel(b.toShort(), lvl.toShort())
                        } catch (_: Exception) {
                        }
                        applyFxEnabled()
                    }
                    override fun onStartTrackingTouch(sb: SeekBar?) {}
                    override fun onStopTrackingTouch(sb: SeekBar?) {
                        saveEqState()
                    }
                })
                gated += slider
                rootCol.addView(slider)
            }
        }
        // Extra effects （低音/环绕/响度）: switch + strength slider,
        // same three sections and setters as the Exo page.
        val sections: List<Triple<String, Pair<Boolean, Int>, (Boolean) -> Unit>> = listOf(
            Triple("低音增强", Prefs.fxBass(this)) { on: Boolean ->
                Prefs.setFxBass(this, on, Prefs.fxBass(this).second)
            },
            Triple("立体声环绕", Prefs.fxVirt(this)) { on: Boolean ->
                Prefs.setFxVirt(this, on, Prefs.fxVirt(this).second)
            },
            Triple("响度增强", Prefs.fxLoud(this)) { on: Boolean ->
                Prefs.setFxLoud(this, on, Prefs.fxLoud(this).second)
            }
        )
        for ((i, sec) in sections.withIndex()) {
            val (label, cur, setter) = sec
            val sw = gateRow(label, cur.first) { on ->
                setter(on)
                if (on) initExtraFx()
                applyFxEnabled()
            }
            gated += (sw.parent as View)
            rootCol.addView(sectionTitle("强度"))
            val bar = strengthBar(cur.second) { v ->
                when (i) {
                    0 -> {
                        Prefs.setFxBass(this, Prefs.fxBass(this).first, v)
                        try {
                            bassBoost?.setStrength((v * 10).coerceIn(0, 1000).toShort())
                        } catch (_: Exception) {
                        }
                    }
                    1 -> {
                        Prefs.setFxVirt(this, Prefs.fxVirt(this).first, v)
                        try {
                            virtualizer?.setStrength((v * 10).coerceIn(0, 1000).toShort())
                        } catch (_: Exception) {
                        }
                    }
                    else -> {
                        Prefs.setFxLoud(this, Prefs.fxLoud(this).first, v)
                        try {
                            loudnessFx?.setTargetGain(loudGainMb(v))
                        } catch (_: Exception) {
                        }
                    }
                }
                applyFxEnabled()
            }
            gated += bar
            rootCol.addView(bar)
        }
        rootCol.addView(
            noteText("MPV 内核使用自己的音频输出、没有可挂载的会话，本页音效不可用；设置与 Exo 页共用、跨内核保留。")
        )
        if (!Prefs.fxMaster(this)) gated.forEach { it.visibility = View.GONE }

        val scroll = ScrollView(this).apply { addView(rootCol) }
        dlg.setContentView(scroll)
        dlg.setOnDismissListener { saveEqState(); onModalHidden() }
        dlg.window?.setBackgroundDrawable(ColorDrawable(Color.TRANSPARENT))
        dlg.window?.setLayout(
            WindowManager.LayoutParams.MATCH_PARENT,
            WindowManager.LayoutParams.WRAP_CONTENT
        )
        dlg.window?.setGravity(Gravity.BOTTOM)
        onModalShown()
        dlg.show()
    }

    // ---------------------------------------------------------------
    // Panels and dialogs
    // ---------------------------------------------------------------

    private fun showEpisodePanel() {
        // v0.15.26: own dialog skin — the current item is the accent
        // highlight now (the old "▶ " prefix was its stand-in), the
        // panel opens positioned on it, and short bulk labels (the
        // 781-file MMD list) render as a number grid.
        val labels = playlist.mapIndexed { i, (_, t) ->
            t.ifBlank { "第 ${i + 1} 条" }
        }
        PlayerDialogs.showChoice(
            this, "选集 / 列表（${playlist.size} 条）", labels, checked = index
        ) { which ->
            if (which != index) goToItem(which)
        }
    }

    private fun showTrackPanel(audio: Boolean) {
        val p = player ?: return
        val infos = try {
            p.trackInfo ?: emptyArray()
        } catch (_: Exception) {
            emptyArray()
        }
        val wanted = if (audio) {
            listOf(MpvEngine.TRACK_AUDIO)
        } else {
            listOf(MpvEngine.TRACK_TIMEDTEXT, MpvEngine.TRACK_SUBTITLE)
        }
        val entries = infos.withIndex().filter { it.value.trackType in wanted }
        if (entries.isEmpty() && !audio) {
            toast("没有可选字幕")
            return
        }
        val labels = entries.mapIndexed { i, e ->
            val info = e.value
            val desc = info.infoInline?.takeIf { it.isNotBlank() }
                ?: info.language?.takeIf { it.isNotBlank() }
                ?: "轨道 ${i + 1}"
            desc
        }.toMutableList()
        if (!audio) labels.add(0, "关闭字幕")
        // v0.15.29: the audio panel also takes an external track
        // (audio-add) — offered even when nothing is embedded.
        else labels.add("导入外挂音轨…")
        PlayerDialogs.showChoice(
            this, if (audio) "选择音轨" else "选择字幕", labels, checked = -1
        ) { which ->
            if (audio) {
                if (which == entries.size) {
                    try {
                        extAudioPicker.launch(arrayOf("audio/*"))
                    } catch (_: Exception) {
                        toast("这台设备没有系统文件选择器，外挂音轨不可用")
                    }
                } else {
                    p.selectTrack(entries[which].index)
                }
            } else if (which == 0) {
                entries.forEach { e ->
                    try {
                        p.deselectTrack(e.index)
                    } catch (_: Exception) {
                    }
                }
                subtitleText.text = ""
            } else {
                p.selectTrack(entries[which - 1].index)
            }
            snapshotItemPref()
        }
    }

    /**
     * v0.14.4: the info dialog is now the Exo page's three-block
     * layout (top text / per-core grid / bottom text), refreshed
     * once a second by the stats loop. Every media field comes from
     * IJK's own surface — video size, the ff-format UI strings of
     * the selected tracks (codec / bit rate / frame rate / channels
     * / sample rate) and the measured output fps. Fields the kernel
     * does not expose are rendered as 「—（内核不暴露）」, never
     * guessed.
     */
    private fun showInfoDialog() {
        // Same trigger discipline as the Exo page.
        RootReader.maybeProbe(this)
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
        refreshMpvInfoText()
        // v0.15.26: same live dialog, own skin — the stock AlertDialog
        // frame becomes the app's dark sheet; title and a close row
        // join the container, dismiss bookkeeping unchanged.
        container.background = GradientDrawable().apply {
            shape = GradientDrawable.RECTANGLE
            cornerRadius = dp(16).toFloat()
            setColor(0xF21B1E24.toInt())
            setStroke(dp(1), 0x2EFFFFFF)
        }
        val dlg = Dialog(this)
        container.addView(TextView(this).apply {
            text = "关闭"
            setTextColor(CinemaThemes.byId(Prefs.themeId(this@MpvPlayerActivity)).primaryArgb)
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

    /** Per-core strip between the two text blocks — the same cells
     * as the Exo page's info dialog (and the HUD). */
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

    private fun fmtBitrate(b: Int): String = when {
        b <= 0 -> "—"
        b >= 1_000_000 -> String.format(java.util.Locale.US, "%.1f Mbps", b / 1_000_000.0)
        else -> "${b / 1000} kbps"
    }

    private fun channelLayoutText(count: Int): String = when (count) {
        1 -> "单声道（1 声道）"
        2 -> "立体声（2 声道）"
        3 -> "2.1（3 声道）"
        6 -> "5.1（6 声道）"
        7 -> "6.1（7 声道）"
        8 -> "7.1（8 声道）"
        else -> if (count > 0) "$count 声道" else "—"
    }

    private fun refreshMpvInfoText() {
        val tv = infoTextView ?: return
        val p = player
        val snap = latestSnap
        val sb = StringBuilder()
        sb.append("标题：").append(currentTitle().ifBlank { "（无标题）" }).append('\n')
        sb.append("来源：").append(mpvDiagFileLabel(currentUri())).append('\n')
        if (p != null && prepared) {
            val outFps = try { p.videoOutputFramesPerSecond } catch (_: Exception) { 0f }
            // v0.15.6: live-read the size from mpv — the cached
            // width/height have been seen stuck at 0 (0×0 shown
            // mid-playback). Unavailable reads as 不可读， never 0×0.
            val (vw, vh) = try { p.videoSizeLive() } catch (_: Exception) { 0 to 0 }
            if (vw > 0 && vh > 0) sb.append("分辨率：${vw}×${vh}")
            else sb.append("分辨率：不可读")
            when {
                outFps > 0f -> sb.append(String.format(java.util.Locale.US, " · 输出 %.1f fps", outFps))
                else -> mpvTrackFormatText(
                    MpvEngine.TRACK_VIDEO, MpvEngine.FMT_FRAME_RATE
                )?.let { sb.append(" · 帧率 $it") }
            }
            sb.append('\n')
            sb.append("刷新率：").append(frameRateReqText).append(panelHzSuffix()).append('\n')
            // v0.15.8: 补帧 readback — what the core actually runs,
            // not the toggle state. display-fps is the rate the
            // resampler presents at (the panel cadence).
            run {
                val mp = player
                if (!Prefs.mpvInterp(this@MpvPlayerActivity)) {
                    sb.append("补帧：关\n")
                } else if (mp == null) {
                    sb.append("补帧：未知\n")
                } else {
                    val (sync, on, dfps) = try { mp.interpReadback() } catch (_: Exception) { Triple("", false, 0.0) }
                    if (on && sync.startsWith("display")) {
                        val srcFps = mp.containerFps()
                        val kernelLabel = when (Prefs.mpvInterpKernel(this@MpvPlayerActivity)) {
                            1 -> "均衡"
                            2 -> "平滑"
                            3 -> "顺滑"
                            else -> "锐利"
                        }
                        sb.append("补帧：生效中")
                        if (srcFps > 0.0) sb.append("（片源 ${trimNum(srcFps)} fps")
                        // v0.15.9: mpv's display-fps estimate reads
                        // 0 on the Android gpu VO (field screenshot
                        // 2026-11-02 04:13 — the 呈现 segment silently
                        // vanished). Fall back to the panel's actual
                        // rate: with display-resample the resampler
                        // presents AT the panel cadence, so the
                        // panel value is the truthful one anyway.
                        val presentHz = if (dfps > 0.0) dfps else panelHzValue()
                        if (presentHz > 0.0) sb.append(" · 呈现 ${trimNum(presentHz)} Hz")
                        if (sync.contains("vdrop")) sb.append(" · vdrop 档")
                        // v0.15.36: cross-check mpv's own display-fps
                        // against the panel's real mode — the
                        // resampler times everything off this value,
                        // so a disagreement is worth surfacing.
                        val panelNow = panelHzValue()
                        if (dfps > 0.0 && panelNow > 0.0 &&
                            kotlin.math.abs(dfps - panelNow) / panelNow > 0.03
                        ) {
                            sb.append(" · 与面板 ${trimNum(panelNow)} Hz 不一致")
                            DiagLog.log(
                                "播放",
                                "补帧核对：mpv display-fps ${trimNum(dfps)} 与面板 ${trimNum(panelNow)} Hz 不一致"
                            )
                        }
                        sb.append(" · 核 $kernelLabel")
                        if (srcFps > 0.0) sb.append("）")
                        sb.append('\n')
                    } else if (sync.startsWith("display")) {
                        // v0.15.36: resample pacing is live but the
                        // blend was skipped on purpose (integer
                        // ratio) — that is a decision, not a failure.
                        sb.append("补帧：呈现同步中")
                        if (interpNote.isNotEmpty()) sb.append("（$interpNote）")
                        sb.append('\n')
                    } else {
                        sb.append("补帧：未生效（内核未接受）\n")
                    }
                }
            }
            val vCodec = mpvTrackFormatText(
                MpvEngine.TRACK_VIDEO, MpvEngine.FMT_CODEC
            )
            sb.append("视频编码：").append(vCodec ?: "—（内核不暴露）")
            mpvTrackFormatText(
                MpvEngine.TRACK_VIDEO, MpvEngine.FMT_PROFILE
            )?.let { sb.append(" · $it") }
            mpvTrackFormatText(
                MpvEngine.TRACK_VIDEO, MpvEngine.FMT_PIX_FMT
            )?.let { sb.append(" · $it") }
            sb.append('\n')
            val vRate = mpvVideoBitrateText()
            sb.append("视频码率：").append(vRate ?: "—（内核不暴露）").append('\n')
            val aCodec = mpvTrackFormatText(
                MpvEngine.TRACK_AUDIO, MpvEngine.FMT_CODEC
            )
            if (aCodec != null) sb.append("音频编码：").append(aCodec).append('\n')
            val chanRaw = mpvTrackFormatText(
                MpvEngine.TRACK_AUDIO, MpvEngine.FMT_CHANNEL
            )
            val chanCount = chanRaw?.filter { it.isDigit() }?.toIntOrNull()
            sb.append("音频声道：").append(
                when {
                    chanCount != null && chanCount > 0 -> channelLayoutText(chanCount)
                    chanRaw != null -> chanRaw
                    else -> "—（内核不暴露）"
                }
            )
            mpvTrackFormatText(
                MpvEngine.TRACK_AUDIO, MpvEngine.FMT_SAMPLE_RATE
            )?.let { sb.append(" · 采样率 $it") }
            sb.append('\n')
            val aRate = mpvTrackFormatText(
                MpvEngine.TRACK_AUDIO, MpvEngine.FMT_BIT_RATE
            )
            if (aRate != null) sb.append("音频码率：").append(aRate).append('\n')
            sb.append("时长：").append(fmtTime(p.duration)).append('\n')
        } else {
            sb.append("分辨率：—（尚未就绪）\n")
        }
        sb.append("队列：第 ${index + 1} / ${playlist.size} 条 · 模式 ${PLAY_MODE_LABELS[playMode]}\n")
        sb.append("解码：").append(mpvHudDecoderText())
            .append("（四档解码/隧道为 Exo 页概念，本页 hwdec=auto：能硬则硬、否则软解）\n")
        sb.append("色彩：").append(if (p != null && prepared) p.colorText() else "—")
        sb.append("\n\n—— 网络 ——\n")
        if (isNetworkItem()) {
            val cur = netRateSmooth
            val avg = if (playTimeMs > 0) sessionRxBytes * 1000 / playTimeMs else null
            sb.append("当前速率：${formatRate(cur)}（${formatMbps(cur)}，近 3 秒平均）\n")
            sb.append("本次平均：${formatRate(avg)}（${formatMbps(avg)}）")
        } else {
            sb.append("本地播放（不计流量）")
        }
        // Everything from the GPU lines down renders BELOW the
        // per-core grid (sbB -> infoTextViewBottom), as on Exo.
        val sbB = StringBuilder()
        sb.append("\n\n—— 性能 ——\n")
        if (snap == null) {
            sb.append("采样中…")
        } else {
            val srcText = when {
                !snap.rootBacked -> "应用直读（受限项已标注）"
                snap.cpuRootBacked && snap.gpuRootBacked && snap.thermalsRootBacked ->
                    "Root 通道 √"
                else -> "Root 通道（部分 √，其余为应用直读/估算）"
            }
            sb.append("数据来源：").append(srcText).append('\n')
            sb.append("CPU 占用：本应用 ${snap.appCpuPct?.let { "$it%" } ?: "—"} · ${cpuTotalText(snap)} · 主温度 ${mainTempText(snap)}\n")
            if (snap.cpuTotalPct == null && snap.cpuTotalBlocked) {
                sb.append("（整机占用：/proc/stat 被系统限制读取")
                if (snap.cpuFreqEstPct != null) sb.append("，上方为频率估算（cpustats 法）")
                sb.append("）\n")
            }
            val gpuModeText = when {
                Prefs.gpuMax(this) -> "满血"
                Prefs.gpuBoost(this) && smartOn -> {
                    val tIdx = GpuBoost.smartTargetIdx()
                    val tKhz = GpuBoost.smartTargetKhz()
                    val cIdx = GpuBoost.smartCeilingIdx()
                    buildString {
                        append("智能")
                        if (tIdx >= 0 && tKhz > 0) {
                            append("（定档 idx $tIdx · ${tKhz / 1000} MHz")
                            if (cIdx >= 0) append("，天花板 idx $cIdx")
                            append("）")
                        }
                    }
                }
                Prefs.gpuBoost(this) -> "智能"
                else -> "关"
            }
            sbB.append("GPU 调度：").append(gpuModeText).append('\n')
            sbB.append("GPU 频率：").append(
                snap.gpuFreqDisplayMhz?.let {
                    "$it MHz" + if (snap.gpuFreqDisplayTarget) "（定档）" else ""
                } ?: "不可读"
            ).append('\n')
            if (snap.gpuLoadPct != null) {
                sbB.append("GPU 占用：${snap.gpuLoadPct}%（节点 ${snap.gpuLoadNode}）\n")
            } else {
                sbB.append("GPU 占用：系统限制不可读（vtools 节点表 + 联发科 GED + Mali 平台节点 + devfreq load 全表已试）\n")
                val outFps = try { p?.videoOutputFramesPerSecond ?: 0f } catch (_: Exception) { 0f }
                if (outFps > 0f) {
                    sbB.append(String.format(java.util.Locale.US, "替代指标：输出帧率 %.1f fps（MPV 实测）\n", outFps))
                }
            }
            sbB.append(DeviceProfile.uiSummary(this@MpvPlayerActivity)).append('\n')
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
        sbB.append("本条目耗电：").append(powerRowText(curLevel)).append('\n')
        val avgMa = if (currentSamples > 0) currentSumMa / currentSamples else null
        if (avgMa != null) {
            sbB.append("平均电流：$avgMa mA")
            if (lastVoltageMv > 0) {
                val w = avgMa / 1000.0 * (lastVoltageMv / 1000.0)
                sbB.append(String.format(java.util.Locale.US, " · 平均功率约 %.1f W", w))
            }
            sbB.append('\n')
            sbB.append(String.format(java.util.Locale.US, "已耗电：约 %.0f mAh（电流积分估算）", integratedMah))
        } else {
            val cap = perf.batteryCapacityMah()
            val delta = if (sessionStartLevel >= 0 && curLevel != null) sessionStartLevel - curLevel else null
            if (cap != null && delta != null && delta > 0) {
                sbB.append(String.format(java.util.Locale.US, "已耗电：约 %.0f mAh（电量差 %d%% × 容量 %.0f mAh 估算；电流接口无数据）", delta / 100.0 * cap, delta, cap))
            } else {
                sbB.append("已耗电：估算不可用（电流接口无数据）")
                if (delta != null) sbB.append(" · 期间电量变化 $delta%")
            }
        }
        sbB.append("\n（整机功耗估算，含屏幕与系统，非仅本应用）")
        sbB.append("\n\n说明：外挂字幕自动挂载（同目录/已下载），「字幕」菜单可搜在线字幕（ASSRT）；「耗电」记录与 Exo 页共用同一份存档（「我的 → 耗电记录」）。")
        tv.text = sb.toString()
        infoTextViewBottom?.text = sbB.toString()
        refreshCoreGrid(snap)
    }

    // ---------------------------------------------------------------
    // v0.13.2: hard deadline over the IJK open phase (safety net,
    // mirroring PlayerActivity's). 25 s without onPrepared and with
    // no error dialog → diagnosis + the Exo escape hatch.
    // ---------------------------------------------------------------

    private fun armMpvOpenDeadline() {
        disarmMpvOpenDeadline()
        // v0.14.9: an open is in flight — poster resolution quiesces
        // until disarm (prepared / timeout paths / destroy).
        if (!openingCounted) {
            openingCounted = true
            PlaybackActivityTracker.opening++
        }
        val r = Runnable {
            mpvOpenDeadline = null
            if (destroyed || isFinishing || prepared || errorDialogShown || mpvOpenTimeoutShown) {
                return@Runnable
            }
            mpvOpenTimeoutShown = true
            val ph = try { player?.phase ?: "未知" } catch (_: Exception) { "未知" }
            DiagLog.log("播放", "MPV 打开超时，最后阶段=$ph")
            val pos = try { player?.currentPosition ?: 0L } catch (_: Exception) { 0L }
            releasePlayer()
            loadingBox.visibility = View.GONE
            val title = currentTitle().ifBlank { "当前文件" }
            PlayerDialogs.showMessage(
                this, "打开超时",
                "《$title》打开超过 25 秒仍未出画面，已经停下来了。\n\n" +
                    "内核：MPV（libmpv）\n" +
                    "最后阶段：$ph\n" +
                    "文件：${mpvDiagFileLabel(currentUri())}\n\n" +
                    "可能原因：网络源太慢或无响应、文件读取卡住。可以切回 Exo 内核打开这个文件。",
                listOf(
                    "返回" to { finish() },
                    "用 Exo 打开" to {
                        val fwd = Intent(this, PlayerActivity::class.java).apply {
                            putExtra("uri", currentUri())
                            putExtra("title", currentTitle())
                            putExtra("sourceId", sourceId)
                            putPlayQueue(playlist.mapIndexed { i, e ->
                                PlayQueueEntry(e.first, e.second, epSizes.getOrNull(i) ?: 0L, epSourceIds.getOrNull(i) ?: sourceId)
                            })
                            putExtra("epIndex", index)
                            putExtra("isEpisode", isEpisode)
                            putExtra("startMs", if (pos > 0) pos else pendingSeekMs)
                        }
                        startActivity(fwd)
                        finish()
                    }
                ),
                cancelable = false
            )
        }
        mpvOpenDeadline = r
        handler.postDelayed(r, 25_000)
    }

    private fun disarmMpvOpenDeadline() {
        mpvOpenDeadline?.let { handler.removeCallbacks(it) }
        mpvOpenDeadline = null
        if (openingCounted) {
            openingCounted = false
            PlaybackActivityTracker.opening = (PlaybackActivityTracker.opening - 1).coerceAtLeast(0)
        }
    }

    /** File identity for diagnostics, credentials-free (same rule as
     * the Exo side): SMB share + file name, http host + file name. */
    private fun mpvDiagFileLabel(uri: String): String {
        val parsed = if (uri.startsWith("cinema-smb://")) parseSmbItemUri(uri) else null
        if (parsed != null) {
            return "SMB 共享「${parsed.second}」/ ${parsed.third.substringAfterLast('/')}"
        }
        if (uri.startsWith("http")) {
            val u = try { Uri.parse(uri) } catch (_: Exception) { null }
            return "${u?.host ?: "网络源"} / ${u?.lastPathSegment ?: ""}"
        }
        return try { Uri.decode(uri) } catch (_: Exception) { uri }.substringAfterLast('/')
    }

    /** Failure symmetry with the Exo side: offer the other kernel. */
    private fun showExoRetryDialog(detail: String) {
        disarmMpvOpenDeadline() // v0.13.2: this dialog owns the failure now
        loadingBox.visibility = View.GONE
        if (errorDialogShown || isFinishing || destroyed) return
        errorDialogShown = true
        PlayerDialogs.showMessage(
            this, "MPV 内核播放失败",
            "这个文件 MPV 也啃不动（$detail）。切回 Exo 内核重试？Exo 有硬件解码，很多文件反而更稳。",
            listOf(
                "退出" to { finish() },
                "切回 Exo 重试" to {
                    val pos = try {
                        player?.currentPosition ?: 0L
                    } catch (_: Exception) {
                        0L
                    }
                    val fwd = Intent(this, PlayerActivity::class.java).apply {
                        putExtra("uri", currentUri())
                        putExtra("title", currentTitle())
                        putExtra("sourceId", sourceId)
                        putPlayQueue(playlist.mapIndexed { i, e ->
                            PlayQueueEntry(e.first, e.second, epSizes.getOrNull(i) ?: 0L, epSourceIds.getOrNull(i) ?: sourceId)
                        })
                        putExtra("epIndex", index)
                        putExtra("isEpisode", isEpisode)
                        putExtra("startMs", pos)
                    }
                    startActivity(fwd)
                    finish()
                }
            )
        )
    }

    // ---------------------------------------------------------------
    // Controls visibility + gestures (comparable to the Exo page)
    // ---------------------------------------------------------------

    private val hideRunnable: Runnable = object : Runnable { override fun run() {
        if (player?.isPlaying == true) {
            // Bug-hunt TV F3: don't hide under remote navigation.
            val f = currentFocus
            var inside = false
            var cur: View? = f
            while (cur != null) {
                if (::controls.isInitialized && cur === controls) { inside = true; break }
                cur = cur.parent as? View
            }
            if (Prefs.isTv && inside && f?.visibility == View.VISIBLE) {
                lastControlFocus = f
                handler.postDelayed(this, 3_500)
            } else {
                if (f != null) lastControlFocus = f
                controls.visibility = View.GONE
            }
        }
    } }


    /** TV 遥控（0.1.7-tv，形态参考 TVBox/ApexDrama 只学形态）：
     * 控制条藏着时方向键/确认/菜单键先唤出并落焦播放键；
     * 显示时方向键走系统焦点遍历（芯片已 tvFocusable）；
     * 媒体播放键直接暂停/继续。手机版不拦截。 */
    override fun dispatchKeyEvent(event: android.view.KeyEvent): Boolean {
        if (Prefs.isTv && event.action == android.view.KeyEvent.ACTION_DOWN) {
            when (event.keyCode) {
                android.view.KeyEvent.KEYCODE_MEDIA_PLAY_PAUSE,
                android.view.KeyEvent.KEYCODE_MEDIA_PLAY,
                android.view.KeyEvent.KEYCODE_MEDIA_PAUSE -> { togglePlay(); showControls(); return true }
                android.view.KeyEvent.KEYCODE_MENU -> {
                    if (controlsLocked) {
                        controlsLocked = false
                        unlockBtn.visibility = View.GONE
                        showControls()
                        toast("已解锁")
                        return true
                    }
                    if (::controls.isInitialized && controls.visibility == View.VISIBLE) {
                        currentFocus?.let { lastControlFocus = it }
                        controls.visibility = View.GONE
                        handler.removeCallbacks(hideRunnable)
                    } else {
                        showControls()
                        (lastControlFocus?.takeIf { it.visibility == View.VISIBLE }
                            ?: if (::playBtn.isInitialized) playBtn else null)?.requestFocus()
                    }
                    return true
                }
                android.view.KeyEvent.KEYCODE_DPAD_LEFT, android.view.KeyEvent.KEYCODE_DPAD_RIGHT,
                android.view.KeyEvent.KEYCODE_DPAD_UP, android.view.KeyEvent.KEYCODE_DPAD_DOWN,
                android.view.KeyEvent.KEYCODE_DPAD_CENTER, android.view.KeyEvent.KEYCODE_ENTER -> {
                    if (controlsLocked) {
                        unlockBtn.visibility = View.VISIBLE
                        unlockBtn.tvFocusable()
                        unlockBtn.requestFocus()
                        if (event.repeatCount > 0 &&
                            (event.keyCode == android.view.KeyEvent.KEYCODE_DPAD_CENTER ||
                             event.keyCode == android.view.KeyEvent.KEYCODE_ENTER)
                        ) {
                            controlsLocked = false
                            unlockBtn.visibility = View.GONE
                            showControls()
                            toast("已解锁")
                        }
                        return true
                    }
                    if (::controls.isInitialized && controls.visibility != View.VISIBLE) {
                        showControls()
                        (lastControlFocus?.takeIf { it.visibility == View.VISIBLE }
                            ?: if (::playBtn.isInitialized) playBtn else null)?.requestFocus()
                        return true
                    }
                    scheduleHide()
                    // 进度条聚焦时左右键快退/快进 10 秒（TVBox 形态）。
                    if (::seekBar.isInitialized && currentFocus == seekBar &&
                        (event.keyCode == android.view.KeyEvent.KEYCODE_DPAD_LEFT ||
                         event.keyCode == android.view.KeyEvent.KEYCODE_DPAD_RIGHT)) {
                        val delta = if (event.keyCode == android.view.KeyEvent.KEYCODE_DPAD_LEFT) -10_000L else 10_000L
                        player?.let { it.seekTo((it.currentPosition + delta).coerceAtLeast(0L)) }
                        return true
                    }
                }
            }
        }
        return super.dispatchKeyEvent(event)
    }

    private fun showControls() {
        // v0.14.4: the playback lock keeps the layer hidden no
        // matter which path asks for it.
        if (controlsLocked) return
        controls.visibility = View.VISIBLE
        scheduleHide()
    }

    private fun scheduleHide() {
        handler.removeCallbacks(hideRunnable)
        handler.postDelayed(hideRunnable, 3_500)
    }

    private fun toast(msg: String) {
        Toast.makeText(this, msg, Toast.LENGTH_SHORT).show()
    }

    private fun toastLong(msg: String) {
        Toast.makeText(this, msg, Toast.LENGTH_LONG).show()
    }

    private fun progressDialog(title: String, message: String): AlertDialog =
        AlertDialog.Builder(this)
            .setTitle(title)
            .setMessage(message)
            .setCancelable(false)
            .create()
            .apply {
                // v0.15.26: at least the sheet colour joins the family;
                // the stock title/message text rides along unchanged.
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

    private fun showHint(msg: String) {
        hintText.text = msg
        hintText.visibility = View.VISIBLE
        handler.removeCallbacks(hintHideRunnable)
        handler.postDelayed(hintHideRunnable, 900)
    }

    private val hintHideRunnable = Runnable { hintText.visibility = View.GONE }

    private var gestureMode = 0 // 0 none, 1 scrub, 2 brightness, 3 volume
    private var gestureStartX = 0f
    private var gestureStartY = 0f
    private var gestureStartPos = 0L
    private var gestureStartBrightness = -1f
    private var gestureStartVolume = 0
    private var gestureMoved = false

    private fun gestureTouchListener(): View.OnTouchListener {
        val detector = GestureDetector(this, object : GestureDetector.SimpleOnGestureListener() {
            override fun onDown(e: MotionEvent): Boolean {
                gestureStartX = e.x
                gestureStartY = e.y
                gestureStartPos = player?.currentPosition ?: 0L
                gestureStartBrightness = window.attributes.screenBrightness
                val am = getSystemService(AUDIO_SERVICE) as AudioManager
                gestureStartVolume = am.getStreamVolume(AudioManager.STREAM_MUSIC)
                gestureMode = 0
                gestureMoved = false
                return true
            }

            override fun onSingleTapConfirmed(e: MotionEvent): Boolean {
                if (controls.visibility == View.VISIBLE) {
                    controls.visibility = View.GONE
                    handler.removeCallbacks(hideRunnable)
                } else {
                    showControls()
                }
                return true
            }

            override fun onDoubleTap(e: MotionEvent): Boolean {
                val p = player ?: return true
                if (!prepared) return true
                val sec = Prefs.seekSeconds(this@MpvPlayerActivity)
                val w = root.width.coerceAtLeast(1)
                if (e.x < w / 3f) {
                    p.seekTo((p.currentPosition - sec * 1000L).coerceAtLeast(0L))
                    showHint("快退 ${sec} 秒")
                } else if (e.x > w * 2 / 3f) {
                    val dur = p.duration
                    val target = p.currentPosition + sec * 1000L
                    p.seekTo(if (dur > 0) target.coerceAtMost(dur) else target)
                    showHint("快进 ${sec} 秒")
                } else {
                    togglePlay()
                }
                return true
            }

            override fun onScroll(
                e1: MotionEvent?, e2: MotionEvent, distanceX: Float, distanceY: Float
            ): Boolean {
                val dxTotal = e2.x - gestureStartX
                val dyTotal = e2.y - gestureStartY
                if (gestureMode == 0) {
                    if (kotlin.math.abs(dxTotal) < dp(24) && kotlin.math.abs(dyTotal) < dp(24)) return true
                    gestureMode = if (kotlin.math.abs(dxTotal) >= kotlin.math.abs(dyTotal)) {
                        1
                    } else if (gestureStartX < root.width / 2f) {
                        2
                    } else {
                        3
                    }
                }
                gestureMoved = true
                when (gestureMode) {
                    1 -> {
                        val p = player ?: return true
                        val dur = p.duration
                        if (dur > 0) {
                            val delta = (dxTotal / root.width * dur).toLong()
                            val target = (gestureStartPos + delta).coerceIn(0L, dur)
                            showHint("${fmtTime(target)} / ${fmtTime(dur)}")
                            pendingScrubTarget = target
                        }
                    }
                    2 -> {
                        val frac = -dyTotal / root.height
                        val start = if (gestureStartBrightness < 0) 0.5f else gestureStartBrightness
                        val value = (start + frac).coerceIn(0.01f, 1f)
                        val attrs = window.attributes
                        attrs.screenBrightness = value
                        window.attributes = attrs
                        showHint("亮度 ${(value * 100).toInt()}%")
                    }
                    3 -> {
                        val am = getSystemService(AUDIO_SERVICE) as AudioManager
                        val max = am.getStreamMaxVolume(AudioManager.STREAM_MUSIC)
                        val frac = -dyTotal / root.height
                        val value = (gestureStartVolume + frac * max).toInt().coerceIn(0, max)
                        am.setStreamVolume(AudioManager.STREAM_MUSIC, value, 0)
                        showHint("音量 ${(value * 100 / max.coerceAtLeast(1))}%")
                    }
                }
                return true
            }
        })
        return View.OnTouchListener { _, e ->
            // v0.14.4: playback lock — every gesture is swallowed.
            if (controlsLocked) return@OnTouchListener true
            detector.onTouchEvent(e)
            if ((e.action == MotionEvent.ACTION_UP || e.action == MotionEvent.ACTION_CANCEL) &&
                gestureMode == 1 && gestureMoved
            ) {
                pendingScrubTarget?.let { target ->
                    if (prepared) player?.seekTo(target)
                }
                pendingScrubTarget = null
            }
            if (e.action == MotionEvent.ACTION_UP || e.action == MotionEvent.ACTION_CANCEL) {
                gestureMode = 0
                gestureMoved = false
            }
            true
        }
    }

    private var pendingScrubTarget: Long? = null

    private fun fmtTime(ms: Long): String {
        if (ms <= 0) return "00:00"
        val totalSec = ms / 1000
        val h = totalSec / 3600
        val m = (totalSec % 3600) / 60
        val s = totalSec % 60
        return if (h > 0) String.format(java.util.Locale.US, "%d:%02d:%02d", h, m, s)
        else String.format(java.util.Locale.US, "%02d:%02d", m, s)
    }

    // ---------------------------------------------------------------
    // v0.14: picture-in-picture (auto via onUserLeaveHint; this page
    // has no manual PiP key). PiP is a pure form change — the player
    // keeps running, progress saving is untouched, and onDestroy
    // (which releases the player) does not run for PiP itself.
    // ---------------------------------------------------------------

    private var inPip = false

    private fun enterPip() {
        if (Prefs.isTv) return // TV: no PiP (F17)
        val p = player ?: return
        try {
            val w = p.videoWidth
            val h = p.videoHeight
            val ratio = if (w > 0 && h > 0) {
                val r = w.toFloat() / h
                when {
                    r > 2.39f -> android.util.Rational(239, 100)
                    r < 0.42f -> android.util.Rational(42, 100)
                    else -> android.util.Rational(w, h)
                }
            } else {
                android.util.Rational(16, 9)
            }
            enterPictureInPictureMode(
                android.app.PictureInPictureParams.Builder().setAspectRatio(ratio).build()
            )
        } catch (_: Exception) {
            // Device without PiP support: playback simply continues.
        }
    }

    override fun onUserLeaveHint() {
        super.onUserLeaveHint()
        if (!Prefs.isTv && Prefs.pipEnabled(this) && Prefs.autoPipEnabled(this) && !inPip && !bgPlayOn) {
            val playing = try { player?.isPlaying == true } catch (_: Exception) { false }
            if (playing) enterPip()
        }
    }

    override fun onPictureInPictureModeChanged(isInPictureInPictureMode: Boolean) {
        super.onPictureInPictureModeChanged(isInPictureInPictureMode)
        inPip = isInPictureInPictureMode
        // PiP shows video only; the control layer comes back on exit.
        try {
            controls.visibility = if (isInPictureInPictureMode) android.view.View.GONE else android.view.View.VISIBLE
        } catch (_: Exception) {
        }
    }

    // ---------------------------------------------------------------
    // Lifecycle
    // ---------------------------------------------------------------

    override fun onPause() {
        super.onPause()
        snapshotItemPref()
        saveProgress()
        try {
            // v0.14: entering PiP also passes through onPause — the
            // video must keep playing in the small window. v0.14.4:
            // background play is the second sanctioned exception.
            if (player?.isPlaying == true && !isInPictureInPictureMode && !bgPlayOn) {
                player?.pause()
                playBtn.text = "▶"
            }
        } catch (_: Exception) {
        }
        try {
            wifiKeepAlive.update(false)
        } catch (_: Exception) {
        }
    }

    override fun onDestroy() {
        PlaybackActivityTracker.alive = (PlaybackActivityTracker.alive - 1).coerceAtLeast(0)
        GpuBoost.release(this) // v0.15.4: hand the GPU governor back
        destroyed = true
        disarmMpvOpenDeadline() // v0.14.9: never leak the opening count
        snapshotItemPref()
        saveProgress()
        audioGuard?.stop()
        audioGuard = null
        handler.removeCallbacksAndMessages(null)
        // v0.15.82: the last file's learning segment would
        // otherwise die with the page (track changes flush
        // it in onPrepared; plain exit needs this one).
        closeLearnSegment()
        // v0.14.4: background-play keep-alive dies with the page.
        if (bgServiceStarted) BackgroundPlayService.stop(this)
        // v0.14.4: an in-flight power recording is silent-saved.
        finishPowerRecording()
        restoreFrameRate()
        releasePlayer()
        try {
            wifiKeepAlive.update(false)
        } catch (_: Exception) {
        }
        benchActive = false
        benchHandler.removeCallbacks(benchLoop)
        super.onDestroy()
    }
}

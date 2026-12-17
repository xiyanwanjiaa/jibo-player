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
import tv.danmaku.ijk.media.player.IMediaPlayer
import tv.danmaku.ijk.media.player.IjkMediaPlayer
import tv.danmaku.ijk.media.player.misc.IjkMediaFormat
import tv.danmaku.ijk.media.player.misc.ITrackInfo

/**
 * v0.14 second kernel: IJKPlayer (TVBox-style multi-kernel insurance
 * for files the Exo kernel cannot chew). Same extras contract as
 * PlayerActivity (uri/title/sourceId/epUris/epTitles/epIndex/
 * isEpisode/startMs), same Room progress write-back, same PlayQueue
 * playlist + play modes, skip-intro and speed cycling.
 *
 * Data sources: SMB goes through [IjkSmbMediaDataSource] (the same
 * buffered SMB read path, exposed to IJK's FFmpeg as an
 * IMediaDataSource — no local HTTP proxy needed), local SAF files
 * through [ContentMediaDataSource], and WebDAV/http(s) straight to
 * IJK's FFmpeg with the source's Authorization header.
 *
 * v0.14.4 dual-kernel parity: this page now carries the same
 * performance HUD (same PerfSampler, per-item power row included),
 * the same Frozen-style three-block info dialog, the audio-FX suite
 * attached to IJK's OWN audio session (IjkMediaPlayer exposes
 * getAudioSessionId — javap-verified on the shipped 0.0.16 AAR),
 * the nine-step speed popup, and the full behaviour set: play-mode
 * chip, A-B repeat, sleep timer, night mode, play lock, background
 * play, screenshot, manual + auto PiP.
 *
 * Remaining kernel-truth limits (also labelled in its info dialog):
 * no decoder modes and no tunneling (decoding is ijkffmpeg software
 * decode by design — that is the fallback's job); subtitles are
 * embedded tracks only (sidecar and online subtitles live on the
 * Exo side). The pinned function-row head — 锁定 / 性能 / 耗电 —
 * matches the Exo page, power records included (shared store).
 */
class IjkPlayerActivity : ComponentActivity(), ModalHudHost {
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

    private var player: IjkMediaPlayer? = null
    private var smbDs: IjkSmbMediaDataSource? = null
    private var contentDs: ContentMediaDataSource? = null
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

    // ---- v0.15.20: 一键性能测试 — this page runs the IJK stage.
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
        if (!BenchSession.matches(this, 1, intent.getStringExtra("uri"))) return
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
        benchBanner.text = "性能测试 IJK · 准备中…（点此结束）"
        hudBox.addView(benchBanner, 0)
        benchHandler.postDelayed(benchLoop, 1000)
        DiagLog.log("性能", "跑分段开始：IJK")
    }

    private fun benchTick() {
        if (isFinishing || isDestroyed) { benchActive = false; return }
        if (!benchPlayingNow()) {
            benchBanner.text = "性能测试 IJK · 等待播放… $benchSecs/${BenchSession.SEGMENT_SECONDS} 秒（点此结束）"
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
            benchBanner.text = "性能测试 IJK · $benchSecs/${BenchSession.SEGMENT_SECONDS} 秒（点此结束）"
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
        val result = benchAcc.build(1, benchSecs, drops, benchStalls, label)
        DiagLog.log(
            "性能",
            "跑分段完成：IJK 采样=${result.samples} 丢帧=${result.droppedFrames} 卡顿=${result.stallTicks}s 解码=${result.decoderLabel}"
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
                    DiagLog.log("性能", "跑分被用户中止（IJK 段）")
                }
            )
        )
    }

    private fun benchPlayingNow(): Boolean = player?.let { prepared && it.isPlaying } == true
    private fun benchPosNow(): Long? = player?.currentPosition
    private fun benchDropsNow(): Long? = null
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
    // and updateHudVisibility honours the hold on every call, so
    // nothing can sneak the panel back mid-dialog.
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
    private var ijkOpenDeadline: Runnable? = null
    private var ijkOpenTimeoutShown = false

    private fun dp(v: Int): Int = (v * resources.displayMetrics.density).toInt()

    private fun currentUri(): String = playlist.getOrNull(index)?.first ?: ""
    private fun currentTitle(): String = playlist.getOrNull(index)?.second ?: ""

    /** v0.16: DLNA cast entry (see PlayerActivity.openCast). */
    private fun openCast() {
        val pos = try { player?.currentPosition ?: 0L } catch (_: Exception) { 0L }
        startActivity(
            com.haodaer.cinema.cast.CastActivity.intent(this, currentUri(), currentTitle(), pos)
        )
    }

    override fun onResume() {
        super.onResume()
        val uri = currentUri()
        if (com.haodaer.cinema.cast.CastSession.isActiveFor(uri)) {
            try {
                if (player?.isPlaying == true) player?.pause()
            } catch (_: Exception) { }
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
        DiagLog.log("播放", "打开《$firstTitle》内核=IJK 队列=${playlist.size}条 第${index + 1}条")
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
            setVolume = { v -> try { player?.setVolume(v, v) } catch (_: Exception) {} }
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
                    AppDb.get(this@IjkPlayerActivity).progressDao().get(uri)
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
        synchronized(IjkPlayerActivity::class.java) {
            if (libsLoaded) return
            try {
                IjkMediaPlayer.loadLibrariesOnce(null)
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
            addView(themedLoadingSpinner(this@IjkPlayerActivity)
                ?: ProgressBar(this@IjkPlayerActivity))
            val tv = TextView(this@IjkPlayerActivity)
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

        // v0.16.3: the standalone frame-rate window. Its IJK figure
        // is the native pipeline's video-output frames per second
        // (IjkMediaPlayer.getVideoOutputFramesPerSecond) — frames
        // the output stage actually presented, never the stream's
        // nominal rate; a 0 / unreadable value shows 「不可读」.
        fpsWindow = FpsFloatWindow(
            this, root,
            {
                try {
                    player?.videoOutputFramesPerSecond?.takeIf { it > 0f }
                } catch (_: Exception) {
                    null
                }
            },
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
        addQuick(quickChip(R.drawable.ic_jibo_sub, "字幕") { showTrackPanel(audio = false) })
        addQuick(quickChip(R.drawable.ic_jibo_cast, "投屏") { openCast() })
        controls.addView(topRow)
        statusText = TextView(this).apply {
            setTextColor(0xFFB9C2CC.toInt())
            textSize = 12f
            setPadding(dp(14), 0, dp(14), dp(2))
            text = "IJK 内核 · ijkffmpeg 软解（Exo 播不动时的备用内核）"
        }
        controls.addView(statusText)

        val spacer = View(this)
        controls.addView(spacer, LinearLayout.LayoutParams(
            LinearLayout.LayoutParams.MATCH_PARENT, 0, 1f
        ))

        // v0.15.21: two-tier control bar, same rework as the
        // MPV page (the old single scroll strip invited mis-taps
        // and buried the toggles). This kernel's stateful set is
        // 锁定/性能/耗电 — they become the main row's icons
        // (state = theme-primary fill via setChipActive); the
        // rest lives in the 更多 grid panel (showMorePanel).
        // The stateful text chips （模式/A-B/睡眠/夜间/后台）
        // are still built — detached — so every existing ref
        // and refresh path keeps working; the panel reads their
        // labels live. （速度 graduated to the top-right quick
        // row in v0.15.23.)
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
    // kernel-specific part (see ijkHudDecoderText).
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
     * grid). The figure is IJK's native output-fps readback — no
     * root probe, no system nodes. */
    private fun toggleFpsWindow() {
        if (!::fpsWindow.isInitialized) return
        fpsWindow.toggle()
        fpsHudOn = fpsWindow.on
        if (fpsHudOn) fpsWindow.tick()
        toast(if (fpsHudOn) "帧率显示已开" else "帧率显示已关")
    }

    /** v0.16.5: 「比例」三档（适应 / 拉伸 / 裁剪），与 Exo 页
     * 同名同序；落点是 fitSurface 的 surface 几何，即时生效。
     * v0.16.6: 交互改点开点选（用户亲点）——弹出三档列表、当前
     * 档打勾，不再点一下轮换一档。档位与记忆口径不动：不落盘、
     * 进页默认适应。 */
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
                fitSurface()
            }
        }
    }

    /** A track's ff-format display string (codec / bit rate / frame
     * rate / channels / sample rate), from the SELECTED track when
     * the kernel reports one. Null when IJK exposes nothing — the
     * info dialog renders those as 「—（内核不暴露）」. */
    private fun ijkTrackFormatText(type: Int, key: String): String? {
        val p = player ?: return null
        val infos = try { p.trackInfo } catch (_: Exception) { null } ?: return null
        if (infos.isEmpty()) return null
        val sel = try { p.getSelectedTrack(type) } catch (_: Exception) { -1 }
        val info = infos.getOrNull(sel)?.takeIf { it.trackType == type }
            ?: infos.firstOrNull { it.trackType == type } ?: return null
        return try {
            info.format?.getString(key)?.takeIf { it.isNotBlank() }
        } catch (_: Exception) {
            null
        }
    }

    /** The HUD's decoder line, built ONLY from values IJK actually
     * exposes: the native decoder kind (getVideoDecoder) and the
     * selected video track's codec name. Before prepare it falls
     * back to the kernel's design label — never an invented name. */
    private fun ijkHudDecoderText(): String {
        val p = player
        if (p == null || !prepared) return "解码 IJK · ijkffmpeg 软解"
        val kind = try {
            if (p.videoDecoder == IjkMediaPlayer.FFP_PROPV_DECODER_MEDIACODEC) "硬解" else "软解"
        } catch (_: Exception) {
            "软解"
        }
        val codec = ijkTrackFormatText(
            ITrackInfo.MEDIA_TRACK_TYPE_VIDEO, IjkMediaFormat.KEY_IJK_CODEC_NAME_UI
        )
        return "解码 IJK · ijkffmpeg $kind" + (codec?.let { " · $it" } ?: "")
    }

    private fun mainTempText(snap: PerfSampler.Snap): String {
        for (cls in listOf("SoC", "CPU", "GPU", "外壳")) {
            snap.thermals[cls]?.let { return "$cls ${String.format("%.1f", it)}℃" }
        }
        snap.battery?.tempC?.let { return "电池 ${String.format("%.1f", it)}℃" }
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
        return String.format("约 %.2f W", ma / 1000.0 * (mv / 1000.0))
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
            if (mhz >= 1000) String.format("%.1fG", mhz / 1000.0) else "${mhz}M"
        } ?: "—"

    private fun thermalText(snap: PerfSampler.Snap): String {
        val parts = mutableListOf<String>()
        for (cls in listOf("SoC", "CPU", "GPU", "外壳")) {
            snap.thermals[cls]?.let { parts += "$cls ${String.format("%.1f", it)}℃" }
        }
        snap.battery?.tempC?.let { parts += "电池 ${String.format("%.1f", it)}℃" }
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
        // it froze when the HUD was off but the full sampler ran for
        // another reason (see the Exo page's note).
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
    private fun ijkHudMediaInfoText(): String {
        val p = player
        if (p == null || !prepared) return "— · — · —"
        val res = if (p.videoWidth > 0 && p.videoHeight > 0)
            "${p.videoWidth}×${p.videoHeight}" else "—"
        val outFps = try { p.videoOutputFramesPerSecond } catch (_: Exception) { 0f }
        val fps = when {
            outFps > 0f -> String.format("%.0f fps", outFps)
            else -> ijkTrackFormatText(
                ITrackInfo.MEDIA_TRACK_TYPE_VIDEO, IjkMediaFormat.KEY_IJK_FRAME_RATE_UI
            )?.let { if (it.contains("fps")) it else "$it fps" } ?: "—"
        }
        val br = ijkVideoBitrateText() ?: "—"
        return "$res · $fps · $br"
    }

    /**
     * v0.14.6: video bitrate text, same calibre as the Exo page —
     * the track's reported bit-rate string when ijk exposes one;
     * when it does not (the user's Iwara files), derive the file's
     * average bitrate from the scanned size ÷ duration and label
     * it 約； null when neither source exists.
     */
    private fun ijkVideoBitrateText(): String? {
        ijkTrackFormatText(
            ITrackInfo.MEDIA_TRACK_TYPE_VIDEO, IjkMediaFormat.KEY_IJK_BIT_RATE_UI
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
        hudText.text = ijkHudDecoderText()
        hudMediaText.text = ijkHudMediaInfoText()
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
                String.format("约 %.1f%%", itemPowerMah / cap * 100.0)
            itemStartLevel >= 0 && curLevel != null ->
                "约 ${(itemStartLevel - curLevel).coerceAtLeast(0)}%（电量格差）"
            else -> "约 —%"
        }
        return String.format("已耗 %.0f mAh · %s", itemPowerMah, pct) + remain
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
            if (perfHudOn || infoOpen) {
                lifecycleScope.launch {
                    val snap = withContext(Dispatchers.IO) { perf.sample() }
                    if (destroyed) return@launch
                    latestSnap = snap
                    pushNetRate(snap.netBytesPerSec)
                    if (perfHudOn) updateHudText(snap)
                    if (infoOpen) refreshIjkInfoText()
                }
            } else if (Prefs.showNetSpeed(this@IjkPlayerActivity)) {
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
        disarmIjkOpenDeadline()
        ijkOpenTimeoutShown = false
        prepared = false
        errorDialogShown = false
        fxDiagLogged = false // v0.14.4: per-item FX attach log gate
        subtitleText.text = ""
        titleText.text = currentTitle()
        loadingBox.visibility = View.VISIBLE
        val uri = currentUri()
        val p = IjkMediaPlayer()
        player = p
        try {
            p.setOption(IjkMediaPlayer.OPT_CATEGORY_PLAYER, "mediacodec", 0L)
            p.setOption(IjkMediaPlayer.OPT_CATEGORY_PLAYER, "soundtouch", 1L)
            p.setOption(IjkMediaPlayer.OPT_CATEGORY_FORMAT, "timeout", 15_000_000L)
            p.setOption(IjkMediaPlayer.OPT_CATEGORY_FORMAT, "reconnect", 1L)
            p.setOnPreparedListener { mp -> onPrepared(mp) }
            p.setOnCompletionListener { mp -> if (mp === player) onItemCompleted() }
            p.setOnErrorListener { mp, what, extra ->
                // v0.15.99: stale-instance guard (audit kernels M2)
                if (mp === player) {
                    DiagLog.log("播放", "IJK 错误 what=$what extra=$extra 第${index + 1}条")
                    showExoRetryDialog("错误 $what / $extra")
                }
                true
            }
            p.setOnInfoListener { mp, what, _ ->
                if (mp === player) {
                    when (what) {
                        IMediaPlayer.MEDIA_INFO_BUFFERING_START ->
                            loadingBox.visibility = View.VISIBLE
                        IMediaPlayer.MEDIA_INFO_BUFFERING_END ->
                            if (prepared) loadingBox.visibility = View.GONE
                    }
                }
                true
            }
            p.setOnVideoSizeChangedListener { mp, _, _, _, _ -> if (mp === player) fitSurface() }
            p.setOnTimedTextListener { mp, text ->
                if (mp === player) subtitleText.text = text?.text ?: ""
            }
            surfaceHolder?.let { p.setDisplay(it) }
            when {
                uri.startsWith("cinema-smb://") -> {
                    val t = parseSmbItemUri(uri)
                    val src = source
                    if (t == null || src == null) throw IllegalStateException("SMB 源信息缺失")
                    val ds = IjkSmbMediaDataSource(src, t.second, t.third)
                    smbDs = ds
                    p.setDataSource(ds)
                }
                uri.startsWith("content://") -> {
                    val ds = ContentMediaDataSource(this, Uri.parse(uri))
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
            armIjkOpenDeadline()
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
            pick(listOf(ITrackInfo.MEDIA_TRACK_TYPE_AUDIO), pref.audioLang)?.let { p.selectTrack(it) }
            if (pref.subOff) {
                infos.withIndex().filter { it.value.trackType in listOf(ITrackInfo.MEDIA_TRACK_TYPE_TIMEDTEXT, ITrackInfo.MEDIA_TRACK_TYPE_SUBTITLE) }
                    .forEach { try { p.deselectTrack(it.index) } catch (_: Exception) {} }
            } else {
                pick(listOf(ITrackInfo.MEDIA_TRACK_TYPE_TIMEDTEXT, ITrackInfo.MEDIA_TRACK_TYPE_SUBTITLE), pref.subLang)?.let { p.selectTrack(it) }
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
            val hasSub = infos.any { it.trackType in listOf(ITrackInfo.MEDIA_TRACK_TYPE_TIMEDTEXT, ITrackInfo.MEDIA_TRACK_TYPE_SUBTITLE) }
            val subLang = selectedLang(listOf(ITrackInfo.MEDIA_TRACK_TYPE_TIMEDTEXT, ITrackInfo.MEDIA_TRACK_TYPE_SUBTITLE))
            val old = ItemState.getPref(this, ItemState.key(sourceId, currentUri()))
            ItemState.setPref(
                this, ItemState.key(sourceId, currentUri()),
                ItemPref(
                    old?.audioId, selectedLang(listOf(ITrackInfo.MEDIA_TRACK_TYPE_AUDIO)) ?: old?.audioLang,
                    old?.subId, subLang ?: old?.subLang,
                    hasSub && subLang == null, SPEEDS[speedIdx]
                )
            )
        } catch (_: Exception) {
        }
    }

    private fun onPrepared(mp: IMediaPlayer) {
        // v0.15.99: stale-instance guard (audit kernels M2) — a
        // prepared callback delivered after releasePlayer() must
        // not start/seek a dead player or stamp the NEW item's
        // state with the old one's values. (MPV callbacks carry
        // the same seal engine-side; IJK gets it here and at
        // listener registration.)
        if (mp !== player) return
        disarmIjkOpenDeadline() // v0.13.2: the open made it
        prepared = true
        loadingBox.visibility = View.GONE
        val dur = mp.duration
        if (dur > 0) {
            seekBar.max = dur.toInt()
            durText.text = fmtTime(dur)
        }
        fitSurface()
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
        applyItemPref()
        prefAppliedIndex = index
        if (speedIdx != 3) (mp as? IjkMediaPlayer)?.setSpeed(SPEEDS[speedIdx])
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
                AppDb.get(this@IjkPlayerActivity).progressDao().get(uri)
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
        val dm = resources.displayMetrics
        val sw = dm.widthPixels
        val sh = dm.heightPixels
        // v0.16.5: 三档共用这处几何 — 适应等比贴合（min 缩放）、
        // 裁剪等比铺满溢出裁掉（max 缩放、父布局居中裁剪）、
        // 拉伸直接全屏（渲染层把帧拉满 surface）。
        if (resizeMode == 1) {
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
        val scale = if (resizeMode == 2) {
            maxOf(sw.toFloat() / vw, sh.toFloat() / vh)
        } else {
            minOf(sw.toFloat() / vw, sh.toFloat() / vh)
        }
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

    /** v0.15.24: manual kernel switch (user ask) — the same
     * contract as the MPV page's picker: the item REOPENS in
     * the chosen kernel at the current position with the same
     * queue; not seamless, per-kernel state stays behind, the
     * default-kernel preference is untouched, and a running
     * benchmark relay refuses it. */
    private fun showKernelPicker() {
        if (benchActive) {
            toast("性能测试进行中，先结束测试再切内核")
            return
        }
        val names = arrayOf("Exo 内核", "IJK 内核", "MPV 内核")
        val labels = names.mapIndexed { i, n ->
            if (i == 1) "$n（当前）" else n
        }.toTypedArray()
        PlayerDialogs.showChoice(
            this, "切换内核（带当前进度重开）", labels.toList(), checked = 1
        ) { which ->
            if (which != 1) switchKernel(which)
        }
    }

    private fun switchKernel(target: Int) {
        snapshotItemPref()
        saveProgress()
        val pos = try { player?.currentPosition ?: 0L } catch (_: Exception) { 0L }
        val cls = if (target == 0) PlayerActivity::class.java
            else MpvPlayerActivity::class.java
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
            "手动切换内核：IJK → ${if (target == 0) "Exo" else "MPV"}（进度 ${pos}ms）"
        )
        startActivity(i)
        finish()
    }

    /** v0.15.21: the 「更多」 grid — every non-icon control in
     * one deliberate panel, labels read live from the detached
     * holder chips so state text is always current. Tapping a
     * tile runs the action and closes the panel.
     * v0.15.23: the four top-bar shortcuts （选集/速度/音轨/
     * 字幕） moved OUT to the fixed top-right row, and the cells
     * became icon tiles in the main row's style (user call:
     * 「更多这地方也搞图标+文字」) — icon on top, live label
     * underneath; all three kernels present this panel the
     * same way now. */
    private fun showMorePanel() {
        val rows = listOf<Triple<Int, () -> String, (View) -> Unit>>(
            Triple(R.drawable.ic_jibo_kernel, { "内核 · IJK" }, { showKernelPicker() }),
            Triple(R.drawable.ic_jibo_ratio, { "比例 · ${resizeLabel()}" }, { showResizeChooser() }),
            Triple(R.drawable.ic_jibo_frames, { if (fpsHudOn) "帧率 · 开" else "帧率 · 关" }, { toggleFpsWindow() }),
            Triple(R.drawable.ic_jibo_mode, { modeChipRef?.text?.toString() ?: modeLabel() }, { cyclePlayMode() }),
            Triple(R.drawable.ic_jibo_ab, { abChipRef?.text?.toString() ?: "A-B" }, { cycleAbRepeat() }),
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
        // v0.15.26: stock frame → the app's dark sheet, title inside.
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
            addView(TextView(this@IjkPlayerActivity).apply {
                text = "更多"
                setTextColor(0xFFF2F4F8.toInt())
                textSize = 16f
                setTypeface(typeface, android.graphics.Typeface.BOLD)
                setPadding(dp(6), 0, 0, dp(8))
            })
            addView(ScrollView(this@IjkPlayerActivity).apply { addView(grid) })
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
            BackgroundPlayService.start(this, currentTitle(), IjkPlayerActivity::class.java)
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

    private fun ijkAudioSessionId(): Int = try {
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
                "IJK 会话 ${ijkAudioSessionId()} · EQ=${equalizer != null} " +
                    "低音=${bassBoost != null} 环绕=${virtualizer != null} 响度=${loudnessFx != null}"
            )
        }
    }

    private fun initEqualizer() {
        val session = ijkAudioSessionId()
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
        val session = ijkAudioSessionId()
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

    /** Bottom-sheet FX panel — a mirror of the Exo page's panel
     * (same sections, same persistence), with the session note
     * adapted: effects hang on the IJK kernel's audio session here
     * and the settings are shared with the Exo page. */
    private fun showAudioFxPanel() {
        if (player == null || !prepared) {
            toast("开始播放后可用音效")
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
            rootCol.addView(noteText("均衡器不可用：IJK 音频会话未就绪（开始播放后重试）。"))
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
            noteText("音效挂在 IJK 内核的音频会话上，离开本页即释放；设置与 Exo 页共用、跨内核保留。")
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
        // v0.15.26: own dialog skin (see MPV's showEpisodePanel).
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
            listOf(ITrackInfo.MEDIA_TRACK_TYPE_AUDIO)
        } else {
            listOf(ITrackInfo.MEDIA_TRACK_TYPE_TIMEDTEXT, ITrackInfo.MEDIA_TRACK_TYPE_SUBTITLE)
        }
        val entries = infos.withIndex().filter { it.value.trackType in wanted }
        if (entries.isEmpty()) {
            toast(if (audio) "没有可选音轨" else "没有内嵌字幕（IJK 内核只支持内嵌字幕）")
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
        PlayerDialogs.showChoice(
            this, if (audio) "选择音轨" else "选择内嵌字幕", labels, checked = -1
        ) { which ->
            if (audio) {
                p.selectTrack(entries[which].index)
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
        refreshIjkInfoText()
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
            setTextColor(CinemaThemes.byId(Prefs.themeId(this@IjkPlayerActivity)).primaryArgb)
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
        b >= 1_000_000 -> String.format("%.1f Mbps", b / 1_000_000.0)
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

    private fun refreshIjkInfoText() {
        val tv = infoTextView ?: return
        val p = player
        val snap = latestSnap
        val sb = StringBuilder()
        sb.append("标题：").append(currentTitle().ifBlank { "（无标题）" }).append('\n')
        sb.append("来源：").append(ijkDiagFileLabel(currentUri())).append('\n')
        if (p != null && prepared) {
            val outFps = try { p.videoOutputFramesPerSecond } catch (_: Exception) { 0f }
            sb.append("分辨率：${p.videoWidth}×${p.videoHeight}")
            when {
                outFps > 0f -> sb.append(String.format(" · 输出 %.1f fps", outFps))
                else -> ijkTrackFormatText(
                    ITrackInfo.MEDIA_TRACK_TYPE_VIDEO, IjkMediaFormat.KEY_IJK_FRAME_RATE_UI
                )?.let { sb.append(" · 帧率 $it") }
            }
            sb.append('\n')
            val vCodec = ijkTrackFormatText(
                ITrackInfo.MEDIA_TRACK_TYPE_VIDEO, IjkMediaFormat.KEY_IJK_CODEC_NAME_UI
            )
            sb.append("视频编码：").append(vCodec ?: "—（内核不暴露）")
            ijkTrackFormatText(
                ITrackInfo.MEDIA_TRACK_TYPE_VIDEO, IjkMediaFormat.KEY_IJK_CODEC_PROFILE_LEVEL_UI
            )?.let { sb.append(" · $it") }
            ijkTrackFormatText(
                ITrackInfo.MEDIA_TRACK_TYPE_VIDEO, IjkMediaFormat.KEY_IJK_CODEC_PIXEL_FORMAT_UI
            )?.let { sb.append(" · $it") }
            sb.append('\n')
            val vRate = ijkVideoBitrateText()
            sb.append("视频码率：").append(vRate ?: "—（内核不暴露）").append('\n')
            val aCodec = ijkTrackFormatText(
                ITrackInfo.MEDIA_TRACK_TYPE_AUDIO, IjkMediaFormat.KEY_IJK_CODEC_NAME_UI
            )
            if (aCodec != null) sb.append("音频编码：").append(aCodec).append('\n')
            val chanRaw = ijkTrackFormatText(
                ITrackInfo.MEDIA_TRACK_TYPE_AUDIO, IjkMediaFormat.KEY_IJK_CHANNEL_UI
            )
            val chanCount = chanRaw?.filter { it.isDigit() }?.toIntOrNull()
            sb.append("音频声道：").append(
                when {
                    chanCount != null && chanCount > 0 -> channelLayoutText(chanCount)
                    chanRaw != null -> chanRaw
                    else -> "—（内核不暴露）"
                }
            )
            ijkTrackFormatText(
                ITrackInfo.MEDIA_TRACK_TYPE_AUDIO, IjkMediaFormat.KEY_IJK_SAMPLE_RATE_UI
            )?.let { sb.append(" · 采样率 $it") }
            sb.append('\n')
            val aRate = ijkTrackFormatText(
                ITrackInfo.MEDIA_TRACK_TYPE_AUDIO, IjkMediaFormat.KEY_IJK_BIT_RATE_UI
            )
            if (aRate != null) sb.append("音频码率：").append(aRate).append('\n')
            sb.append("时长：").append(fmtTime(p.duration)).append('\n')
        } else {
            sb.append("分辨率：—（尚未就绪）\n")
        }
        sb.append("队列：第 ${index + 1} / ${playlist.size} 条 · 模式 ${PLAY_MODE_LABELS[playMode]}\n")
        sb.append("解码：").append(ijkHudDecoderText())
            .append("（四档解码/隧道为 Exo 页概念，本页固定 ijkffmpeg 软解）\n")
        sb.append("色彩：—（IJK 内核不暴露色彩/HDR 信息）")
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
                    sbB.append(String.format("替代指标：输出帧率 %.1f fps（IJK 实测）\n", outFps))
                }
            }
            sbB.append(DeviceProfile.uiSummary(this@IjkPlayerActivity)).append('\n')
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
        sbB.append("\n\n说明：外挂/在线字幕在本页不可用（仅内嵌字幕）；「耗电」记录与 Exo 页共用同一份存档（「我的 → 耗电记录」）。")
        tv.text = sb.toString()
        infoTextViewBottom?.text = sbB.toString()
        refreshCoreGrid(snap)
    }

    // ---------------------------------------------------------------
    // v0.13.2: hard deadline over the IJK open phase (safety net,
    // mirroring PlayerActivity's). 25 s without onPrepared and with
    // no error dialog → diagnosis + the Exo escape hatch.
    // ---------------------------------------------------------------

    private fun armIjkOpenDeadline() {
        disarmIjkOpenDeadline()
        // v0.14.9: an open is in flight — poster resolution quiesces
        // until disarm (prepared / timeout paths / destroy).
        if (!openingCounted) {
            openingCounted = true
            PlaybackActivityTracker.opening++
        }
        val r = Runnable {
            ijkOpenDeadline = null
            if (destroyed || isFinishing || prepared || errorDialogShown || ijkOpenTimeoutShown) {
                return@Runnable
            }
            ijkOpenTimeoutShown = true
            val pos = try { player?.currentPosition ?: 0L } catch (_: Exception) { 0L }
            releasePlayer()
            loadingBox.visibility = View.GONE
            val title = currentTitle().ifBlank { "当前文件" }
            PlayerDialogs.showMessage(
                this, "打开超时",
                "《$title》打开超过 25 秒仍未出画面，已经停下来了。\n\n" +
                    "内核：IJK（ijkffmpeg 软解）\n" +
                    "文件：${ijkDiagFileLabel(currentUri())}\n\n" +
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
        ijkOpenDeadline = r
        handler.postDelayed(r, 25_000)
    }

    private fun disarmIjkOpenDeadline() {
        ijkOpenDeadline?.let { handler.removeCallbacks(it) }
        ijkOpenDeadline = null
        if (openingCounted) {
            openingCounted = false
            PlaybackActivityTracker.opening = (PlaybackActivityTracker.opening - 1).coerceAtLeast(0)
        }
    }

    /** File identity for diagnostics, credentials-free (same rule as
     * the Exo side): SMB share + file name, http host + file name. */
    private fun ijkDiagFileLabel(uri: String): String {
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
        disarmIjkOpenDeadline() // v0.13.2: this dialog owns the failure now
        loadingBox.visibility = View.GONE
        if (errorDialogShown || isFinishing || destroyed) return
        errorDialogShown = true
        PlayerDialogs.showMessage(
            this, "IJK 内核播放失败",
            "这个文件 IJK 也啃不动（$detail）。切回 Exo 内核重试？Exo 有硬件解码，很多文件反而更稳。",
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
                val sec = Prefs.seekSeconds(this@IjkPlayerActivity)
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
        return if (h > 0) String.format("%d:%02d:%02d", h, m, s)
        else String.format("%02d:%02d", m, s)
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
        disarmIjkOpenDeadline() // v0.14.9: never leak the opening count
        snapshotItemPref()
        saveProgress()
        audioGuard?.stop()
        audioGuard = null
        handler.removeCallbacksAndMessages(null)
        // v0.14.4: background-play keep-alive dies with the page.
        if (bgServiceStarted) BackgroundPlayService.stop(this)
        // v0.14.4: an in-flight power recording is silent-saved.
        finishPowerRecording()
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

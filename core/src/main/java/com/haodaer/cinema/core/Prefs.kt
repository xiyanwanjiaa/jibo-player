package com.haodaer.cinema.core

import android.content.Context
import android.media.MediaCodec
import android.net.Uri

object Prefs {
    /** TV 版运行时标志（:tv 模块，私有自用）：CinemaApp 按包名
     * 置位（com.haodaer.cinema.tv），TvMainActivity 再置一次。
     * 只活在进程内、不落盘；手机版恒 false，行为零变化。
     * TV 口径（2026-12-09 用户定）：宽屏布局强制开（见
     * [tabletMode]）、不设超分（见 [mpvSuperRes]，入口亦隐藏）、
     * 臻彩默认开（见 [mpvEnhance]）——电视/盒子 SoC/GPU 弱，
     * Anime4K 超分链会卡，臻彩是轻量单遍着色器。 */
    @Volatile var isTv: Boolean = false

    private const val NAME = "cinema_prefs"
    private const val KEY_FOLDER = "folder_uri"
    private const val KEY_LANDSCAPE = "player_landscape"

    fun folderUri(context: Context): Uri? =
        SecurePrefs.get(context).getString(KEY_FOLDER, null)?.let { Uri.parse(it) }

    fun setFolderUri(context: Context, uri: Uri) {
        SecurePrefs.get(context).edit().putString(KEY_FOLDER, uri.toString()).apply()
    }

    private const val KEY_DEVICE_SOURCE = "device_source_enabled"

    /** v0.15.18: the built-in 本机视频 source (MediaStore index),
     * on by default; the Mine page's device row flips it. */
    fun deviceSourceEnabled(context: Context): Boolean =
        SecurePrefs.get(context).getBoolean(KEY_DEVICE_SOURCE, true)

    fun setDeviceSourceEnabled(context: Context, value: Boolean) {
        SecurePrefs.get(context).edit().putBoolean(KEY_DEVICE_SOURCE, value).apply()
    }

    /** True = lock playback to landscape; false = follow the phone's rotation. */
    fun playerLandscape(context: Context): Boolean =
        SecurePrefs.get(context).getBoolean(KEY_LANDSCAPE, true)

    fun setPlayerLandscape(context: Context, value: Boolean) {
        SecurePrefs.get(context).edit().putBoolean(KEY_LANDSCAPE, value).apply()
    }

    private const val KEY_SEEK_SECONDS = "seek_seconds"
    private const val KEY_GESTURES = "gestures_enabled"
    private const val KEY_SUBTITLE_ZH = "subtitle_zh"

    /** Double-tap seek step in the player, seconds. */
    fun seekSeconds(context: Context): Int =
        SecurePrefs.get(context).getInt(KEY_SEEK_SECONDS, 10)

    fun setSeekSeconds(context: Context, value: Int) {
        SecurePrefs.get(context).edit().putInt(KEY_SEEK_SECONDS, value).apply()
    }

    /** Vertical-swipe brightness/volume gestures in the player. */
    fun gesturesEnabled(context: Context): Boolean =
        SecurePrefs.get(context).getBoolean(KEY_GESTURES, true)

    fun setGesturesEnabled(context: Context, value: Boolean) {
        SecurePrefs.get(context).edit().putBoolean(KEY_GESTURES, value).apply()
    }

    /** Prefer Chinese subtitle tracks when a video has several. */
    fun subtitleZh(context: Context): Boolean =
        SecurePrefs.get(context).getBoolean(KEY_SUBTITLE_ZH, true)

    fun setSubtitleZh(context: Context, value: Boolean) {
        SecurePrefs.get(context).edit().putBoolean(KEY_SUBTITLE_ZH, value).apply()
    }

    private const val KEY_DECODER = "decoder_mode"
    private const val KEY_DECODER_MIGRATED_V5 = "decoder_mode_migrated_v5"

    /**
     * MX-style decoder choice (v0.5, four modes):
     * 0 = 硬件+ (MediaCodec hardware first + FFmpeg extension fallback),
     * 1 = 硬件 (MediaCodec hardware only),
     * 2 = 软件+ (MediaCodec system software only),
     * 3 = 软件 (FFmpeg extension preferred).
     * Migration from v0.4 (0=硬件+, 1=硬件, 2=软件): the old "软件" meant the
     * softest decoding path, so old 2 maps to the new 3 (FFmpeg); 0/1 keep
     * their meaning. Runs once, guarded by KEY_DECODER_MIGRATED_V5.
     */
    fun decoderMode(context: Context): Int {
        val sp = SecurePrefs.get(context)
        if (!sp.getBoolean(KEY_DECODER_MIGRATED_V5, false)) {
            val old = sp.getInt(KEY_DECODER, 0)
            val migrated = when (old) { 2 -> 3; 0, 1 -> old; else -> 0 }
            sp.edit().putInt(KEY_DECODER, migrated).putBoolean(KEY_DECODER_MIGRATED_V5, true).apply()
            return migrated
        }
        return sp.getInt(KEY_DECODER, 0).coerceIn(0, 3)
    }

    fun setDecoderMode(context: Context, value: Int) {
        SecurePrefs.get(context).edit()
            .putInt(KEY_DECODER, value.coerceIn(0, 3))
            .putBoolean(KEY_DECODER_MIGRATED_V5, true)
            .apply()
    }

    private const val KEY_SKIP_INTRO = "skip_intro_seconds"

    /**
     * TVBox-style "跳过片头" (v0.7): seconds skipped automatically when an
     * episode starts with no saved progress. 0 = off.
     */
    fun skipIntroSeconds(context: Context): Int =
        SecurePrefs.get(context).getInt(KEY_SKIP_INTRO, 0)

    fun setSkipIntroSeconds(context: Context, value: Int) {
        SecurePrefs.get(context).edit()
            .putInt(KEY_SKIP_INTRO, value.coerceIn(0, 600))
            .apply()
    }

    private const val KEY_SKIP_OUTRO = "skip_outro_seconds"

    /**
     * v0.15.29: 跳过片尾 — the outro counterpart of [skipIntroSeconds].
     * When an episode's remaining time drops to this many seconds and
     * a next episode exists, the player advances early instead of
     * sitting through the credits. 0 = off. MPV page first.
     */
    fun skipOutroSeconds(context: Context): Int =
        SecurePrefs.get(context).getInt(KEY_SKIP_OUTRO, 0)

    fun setSkipOutroSeconds(context: Context, value: Int) {
        SecurePrefs.get(context).edit()
            .putInt(KEY_SKIP_OUTRO, value.coerceIn(0, 600))
            .apply()
    }

    // ---- v0.15.29: MPV native audio chain (af) prefs ----
    // The MPV kernel has no Android audio session, so its 音效 lives
    // in libmpv's own filter chain instead of the shared AudioFX
    // prefs above: 5-band EQ gains (dB, bands 60/250/1k/4k/12k),
    // loudness normalization, dynamic-range compression, channel mode
    // (0 auto / 1 stereo / 2 mono / 3 reversed stereo).

    private const val KEY_MPV_EQ_ON = "mpv_eq_on"
    private const val KEY_MPV_EQ_GAINS = "mpv_eq_gains"
    private const val KEY_MPV_LOUDNORM = "mpv_loudnorm"
    private const val KEY_MPV_DYNAUDNORM = "mpv_dynaudnorm"
    private const val KEY_MPV_CHAN = "mpv_chan_mode"

    fun mpvEqOn(context: Context): Boolean =
        SecurePrefs.get(context).getBoolean(KEY_MPV_EQ_ON, false)

    fun setMpvEqOn(context: Context, value: Boolean) {
        SecurePrefs.get(context).edit()
            .putBoolean(KEY_MPV_EQ_ON, value).apply()
    }

    fun mpvEqGains(context: Context): IntArray {
        val raw = SecurePrefs.get(context)
            .getString(KEY_MPV_EQ_GAINS, null)
        val parts = raw?.split(",")?.mapNotNull { it.trim().toIntOrNull() } ?: emptyList()
        return IntArray(5) { i -> (parts.getOrNull(i) ?: 0).coerceIn(-12, 12) }
    }

    fun setMpvEqGains(context: Context, gains: IntArray) {
        val csv = (0 until 5).joinToString(",") { (gains.getOrElse(it) { 0 }).coerceIn(-12, 12).toString() }
        SecurePrefs.get(context).edit()
            .putString(KEY_MPV_EQ_GAINS, csv).apply()
    }

    fun mpvLoudnorm(context: Context): Boolean =
        SecurePrefs.get(context).getBoolean(KEY_MPV_LOUDNORM, false)

    fun setMpvLoudnorm(context: Context, value: Boolean) {
        SecurePrefs.get(context).edit()
            .putBoolean(KEY_MPV_LOUDNORM, value).apply()
    }

    fun mpvDynaudnorm(context: Context): Boolean =
        SecurePrefs.get(context).getBoolean(KEY_MPV_DYNAUDNORM, false)

    fun setMpvDynaudnorm(context: Context, value: Boolean) {
        SecurePrefs.get(context).edit()
            .putBoolean(KEY_MPV_DYNAUDNORM, value).apply()
    }

    fun mpvChanMode(context: Context): Int =
        SecurePrefs.get(context).getInt(KEY_MPV_CHAN, 0).coerceIn(0, 3)

    fun setMpvChanMode(context: Context, value: Int) {
        SecurePrefs.get(context).edit()
            .putInt(KEY_MPV_CHAN, value.coerceIn(0, 3)).apply()
    }

    private const val KEY_PLAY_MODE = "play_mode"

    /** Play mode (v0.8): 0 = 顺序播放（播完停）, 1 = 列表循环, 2 = 单集循环, 3 = 随机播放. */
    fun playMode(context: Context): Int =
        SecurePrefs.get(context)
            .getInt(KEY_PLAY_MODE, 0).coerceIn(0, 3)

    fun setPlayMode(context: Context, value: Int) {
        SecurePrefs.get(context).edit()
            .putInt(KEY_PLAY_MODE, value.coerceIn(0, 3))
            .apply()
    }

    // ---------- v0.9 additions ----------

    private const val KEY_THEME_ID = "theme_id"

    private const val KEY_THEME_OSS_REMAP = "theme_id_oss_remap_done"

    /** UI theme: index into CinemaThemes.all; 0 = 小极·原色 (default).
     *
     * v0.16.4: the theme roster changed from the pre-1.0
     * character-named set to the 小极 colour set, and two slots
     * swapped places (blue/green at 0/1, light/black at 5/6).
     * One-time remap: a selection saved by a pre-change build is carried
     * to the slot that now holds the same colour family, so the
     * user's chosen look survives the rename. Runs at most once;
     * fresh installs (no stored id) just mark it done. */
    fun themeId(context: Context): Int {
        // TV 专属（2026-12-16 用户定）：TV 版砍多主题，只留
        // 原色青绿一套——旧版选过别的颜色、或备份导入带进来的
        // theme_id 在 TV 上一律落回 0，主题选择入口亦隐藏。
        if (isTv) return 0
        val prefs = SecurePrefs.get(context)
        if (!prefs.getBoolean(KEY_THEME_OSS_REMAP, false)) {
            val edit = prefs.edit().putBoolean(KEY_THEME_OSS_REMAP, true)
            if (prefs.contains(KEY_THEME_ID)) {
                // pre-1.0 id -> 1.0 id, by colour family:
                // blue 0->1, green 1->0, gold 2->2, red 3->3,
                // pink 4->4, black 5->6, light 6->5.
                val old = prefs.getInt(KEY_THEME_ID, 0)
                val remapped = intArrayOf(1, 0, 2, 3, 4, 6, 5).getOrElse(old) { 0 }
                edit.putInt(KEY_THEME_ID, remapped)
            }
            edit.apply()
        }
        return prefs.getInt(KEY_THEME_ID, 0).coerceIn(0, 6)
    }

    fun setThemeId(context: Context, value: Int) {
        if (isTv) return // TV 专属：单主题，不接受改选（见 themeId）
        SecurePrefs.get(context).edit()
            .putInt(KEY_THEME_ID, value.coerceIn(0, 6)).apply()
    }

    private const val KEY_SHOW_NET_SPEED = "show_net_speed"

    /** Show the persistent net-speed line on the player page (v0.9, default off). */
    fun showNetSpeed(context: Context): Boolean =
        SecurePrefs.get(context).getBoolean(KEY_SHOW_NET_SPEED, false)

    fun setShowNetSpeed(context: Context, value: Boolean) {
        SecurePrefs.get(context).edit()
            .putBoolean(KEY_SHOW_NET_SPEED, value).apply()
    }

    private const val KEY_WIFI_LOCK = "wifi_lock_enabled"

    /** Hold a high-performance Wi-Fi lock while playing network items (v0.13, default on; costs battery). */
    fun wifiLockEnabled(context: Context): Boolean =
        SecurePrefs.get(context).getBoolean(KEY_WIFI_LOCK, true)

    fun setWifiLockEnabled(context: Context, value: Boolean) {
        SecurePrefs.get(context).edit()
            .putBoolean(KEY_WIFI_LOCK, value).apply()
    }

    private const val KEY_LOW_BATTERY = "low_battery_alert"

    /** In-player low-battery alerts at 20% / 10% (v0.9, default on). */
    fun lowBatteryAlert(context: Context): Boolean =
        SecurePrefs.get(context).getBoolean(KEY_LOW_BATTERY, true)

    fun setLowBatteryAlert(context: Context, value: Boolean) {
        SecurePrefs.get(context).edit()
            .putBoolean(KEY_LOW_BATTERY, value).apply()
    }

    private const val KEY_PIP = "pip_enabled"

    /** Auto-enter picture-in-picture on Home press while playing (v0.9, default off). */
    fun pipEnabled(context: Context): Boolean =
        // D13: TV has no PiP surface; the gate lives at the read
        // layer so an imported phone backup cannot arm it.
        !isTv && SecurePrefs.get(context).getBoolean(KEY_PIP, false)

    fun setPipEnabled(context: Context, value: Boolean) {
        SecurePrefs.get(context).edit()
            .putBoolean(KEY_PIP, value).apply()
    }

    private const val KEY_NIGHT = "night_mode"

    /** Night-mode warm overlay level (v0.9): 0 = off, 1 = weak, 2 = strong. */
    fun nightMode(context: Context): Int =
        SecurePrefs.get(context).getInt(KEY_NIGHT, 0).coerceIn(0, 2)

    fun setNightMode(context: Context, value: Int) {
        SecurePrefs.get(context).edit()
            .putInt(KEY_NIGHT, value.coerceIn(0, 2)).apply()
    }

    private const val KEY_CHIPS = "visible_chips"

    /**
     * Custom chip bar (v0.9): comma-joined chip keys the user wants visible.
     * Null = never customized = the full default set.
     */
    fun visibleChips(context: Context): Set<String>? =
        SecurePrefs.get(context).getString(KEY_CHIPS, null)
            ?.split(',')?.map { it.trim() }?.filter { it.isNotEmpty() }?.toSet()

    fun setVisibleChips(context: Context, keys: Set<String>) {
        SecurePrefs.get(context).edit()
            .putString(KEY_CHIPS, keys.joinToString(",")).apply()
    }

    private const val KEY_CHIPS_V10 = "chips_v10_migrated"

    /**
     * One-shot v0.10 chip-bar migration: users who customized the bar in
     * v0.9 have a stored set that predates the new 「耗电」 chip; the player
     * adds it once (still user-removable afterwards) and sets this flag.
     */
    fun chipsV10Migrated(context: Context): Boolean =
        SecurePrefs.get(context).getBoolean(KEY_CHIPS_V10, false)

    fun setChipsV10Migrated(context: Context) {
        SecurePrefs.get(context).edit()
            .putBoolean(KEY_CHIPS_V10, true).apply()
    }

    private const val KEY_CHIPS_V11 = "chips_v11_migrated"

    /** Same one-shot pattern for the v0.11 「书签」 chip. */
    fun chipsV11Migrated(context: Context): Boolean =
        SecurePrefs.get(context).getBoolean(KEY_CHIPS_V11, false)

    fun setChipsV11Migrated(context: Context) {
        SecurePrefs.get(context).edit()
            .putBoolean(KEY_CHIPS_V11, true).apply()
    }

    private const val KEY_CHIPS_V12 = "chips_v12_migrated"

    /** Same one-shot pattern for the v0.12.3 「列表」 chip. */
    fun chipsV12Migrated(context: Context): Boolean =
        SecurePrefs.get(context).getBoolean(KEY_CHIPS_V12, false)

    fun setChipsV12Migrated(context: Context) {
        SecurePrefs.get(context).edit()
            .putBoolean(KEY_CHIPS_V12, true).apply()
    }

    private const val KEY_CHIP_MAIN = "chip_main"
    private const val KEY_CHIP_MORE = "chip_more"
    private const val KEY_CHIPS_V14 = "chips_v14_zones"

    /**
     * v0.14 two-zone chip bar: ordered key lists for the main row and
     * the 「更多」 panel. Null = zones never stored (pre-v0.14 install);
     * the player migrates the legacy visibleChips set into zones once
     * (see chipsV14Migrated) and stores both lists from then on.
     */
    fun chipMain(context: Context): List<String>? =
        SecurePrefs.get(context).getString(KEY_CHIP_MAIN, null)
            ?.split(',')?.map { it.trim() }?.filter { it.isNotEmpty() }

    fun chipMore(context: Context): List<String>? =
        SecurePrefs.get(context).getString(KEY_CHIP_MORE, null)
            ?.split(',')?.map { it.trim() }?.filter { it.isNotEmpty() }

    fun setChipZones(context: Context, main: List<String>, more: List<String>) {
        SecurePrefs.get(context).edit()
            .putString(KEY_CHIP_MAIN, main.joinToString(","))
            .putString(KEY_CHIP_MORE, more.joinToString(","))
            .apply()
    }

    fun chipsV14Migrated(context: Context): Boolean =
        SecurePrefs.get(context).getBoolean(KEY_CHIPS_V14, false)

    fun setChipsV14Migrated(context: Context) {
        SecurePrefs.get(context).edit()
            .putBoolean(KEY_CHIPS_V14, true).apply()
    }

    /** v0.14: floating performance window position — translation px
     * from its top-left anchor, dragged by the user, restored on the
     * next player session. Null = never dragged (use the default). */
    fun hudPos(context: Context): Pair<Float, Float>? {
        val p = SecurePrefs.get(context)
        if (!p.contains("hud_pos_x")) return null
        return p.getFloat("hud_pos_x", 0f) to p.getFloat("hud_pos_y", 0f)
    }

    fun setHudPos(context: Context, x: Float, y: Float) {
        SecurePrefs.get(context).edit()
            .putFloat("hud_pos_x", x).putFloat("hud_pos_y", y).apply()
    }

    /** v0.16.3: the standalone frame-rate window — shows the REAL
     * measured output frame rate of the running kernel (never the
     * stream's nominal rate). One switch + one dragged position,
     * shared by all three player pages like the HUD's. */
    fun fpsHudOn(context: Context): Boolean =
        SecurePrefs.get(context).getBoolean("fps_hud_on", false)

    fun setFpsHudOn(context: Context, on: Boolean) {
        SecurePrefs.get(context).edit()
            .putBoolean("fps_hud_on", on).apply()
    }

    fun fpsHudPos(context: Context): Pair<Float, Float>? {
        val p = SecurePrefs.get(context)
        if (!p.contains("fps_hud_pos_x")) return null
        return p.getFloat("fps_hud_pos_x", 0f) to p.getFloat("fps_hud_pos_y", 0f)
    }

    fun setFpsHudPos(context: Context, x: Float, y: Float) {
        SecurePrefs.get(context).edit()
            .putFloat("fps_hud_pos_x", x).putFloat("fps_hud_pos_y", y).apply()
    }

    /** v0.16.3: the silent update check's memory — the newest
     * release tag/title the last successful check saw, and the one
     * tag the user chose to ignore (that exact version never
     * prompts again; a NEWER one does). Written only by a
     * successful check; a failed check leaves both untouched, so
     * a network hiccup can never fabricate or erase an update. */
    fun updateLatest(context: Context): Pair<String, String>? {
        val p = SecurePrefs.get(context)
        val tag = p.getString("update_latest_tag", null) ?: return null
        return tag to (p.getString("update_latest_title", null) ?: tag)
    }

    fun setUpdateLatest(context: Context, tag: String, title: String) {
        SecurePrefs.get(context).edit()
            .putString("update_latest_tag", tag)
            .putString("update_latest_title", title)
            .apply()
    }

    fun ignoredUpdateTag(context: Context): String? =
        SecurePrefs.get(context).getString("update_ignored_tag", null)

    fun setIgnoredUpdateTag(context: Context, tag: String) {
        SecurePrefs.get(context).edit()
            .putString("update_ignored_tag", tag).apply()
    }

    /** v0.14: root-assisted performance reads (the user's phone is
     * rooted). Default ON; the su prompt itself only ever appears on
     * first HUD/info use — never at launch. */
    fun rootPerfEnabled(context: Context): Boolean =
        // D13: no root probing on TV (su prompt is not remote-
        // operable); imported root_perf=true stays inert.
        !isTv && SecurePrefs.get(context).getBoolean("root_perf", true)

    fun setRootPerfEnabled(context: Context, on: Boolean) {
        SecurePrefs.get(context).edit()
            .putBoolean("root_perf", on).apply()
    }

    /** Remembered probe outcome: root was refused or su is absent —
     * don't re-prompt on every player open. Toggling the Mine-page
     * switch back on clears this and re-arms one probe. */
    fun rootProbeDenied(context: Context): Boolean =
        SecurePrefs.get(context).getBoolean("root_denied", false)

    fun setRootProbeDenied(context: Context, denied: Boolean) {
        SecurePrefs.get(context).edit()
            .putBoolean("root_denied", denied).apply()
    }

    /** v0.14 auto picture-in-picture: entering PiP automatically on
     * Home / app switch while playing. Default ON. The manual PiP
     * chip and the master 画中画 switch are unaffected. */
    fun autoPipEnabled(context: Context): Boolean =
        !isTv && SecurePrefs.get(context).getBoolean("auto_pip", true)

    fun setAutoPipEnabled(context: Context, on: Boolean) {
        SecurePrefs.get(context).edit()
            .putBoolean("auto_pip", on).apply()
    }

    /** v0.14 image cache cap (MB) for poster/cover caches ONLY (Coil
     * disk cache + the covers frame-grab dir). 0 = unlimited. Progress,
     * metadata, subtitles and power records are never capped. */
    fun imageCacheCapMb(context: Context): Int =
        SecurePrefs.get(context).getInt("image_cache_cap_mb", 500)

    fun setImageCacheCapMb(context: Context, mb: Int) {
        SecurePrefs.get(context).edit()
            .putInt("image_cache_cap_mb", mb).apply()
    }

    private const val KEY_TUNNELING = "tunneling_enabled"

    /** v0.12.3: user kill-switch for Media3 tunneling (default ON =
     * the v0.12 behaviour). Exists so a tunneled-output misbehaviour
     * (e.g. only one speaker sounding on some MTK builds) can be
     * A/B-tested on the real device and simply left off if guilty. */
    fun tunnelingEnabled(context: Context): Boolean =
        SecurePrefs.get(context).getBoolean(KEY_TUNNELING, true)

    fun setTunnelingEnabled(context: Context, on: Boolean) {
        SecurePrefs.get(context).edit()
            .putBoolean(KEY_TUNNELING, on).apply()
    }

    private const val KEY_POSTPLAY_PROMPT = "postplay_prompt"

    /** v0.14.6: master switch for the player page's end-of-item
     * 「下一集」 prompt card (default ON — the behaviour since the
     * card was introduced in v0.14; until now it could only be
     * dismissed per item with its ✕, never turned off for good). */
    fun postplayPrompt(context: Context): Boolean =
        SecurePrefs.get(context).getBoolean(KEY_POSTPLAY_PROMPT, true)

    fun setPostplayPrompt(context: Context, on: Boolean) {
        SecurePrefs.get(context).edit()
            .putBoolean(KEY_POSTPLAY_PROMPT, on).apply()
    }

    private const val KEY_FRAME_RATE_MATCH = "frame_rate_match"

    /** v0.14 (Kodi-style refresh-rate following): on playback start,
     *  request a display refresh rate matching the source frame rate.
     *  Default on. */
    fun frameRateMatch(context: Context): Boolean =
        SecurePrefs.get(context).getBoolean(KEY_FRAME_RATE_MATCH, true)

    fun setFrameRateMatch(context: Context, on: Boolean) {
        SecurePrefs.get(context).edit()
            .putBoolean(KEY_FRAME_RATE_MATCH, on).apply()
    }

    private const val KEY_KERNEL = "player_kernel"

    /**
     * Playback kernel (v0.14, TVBox-style multi-kernel): 0 = Exo
     * (Media3, the main kernel with the full feature set), 1 = IJK
     * (IJKPlayer/FFmpeg, a fallback kernel for files Exo cannot chew —
     * fewer features, see IjkPlayerActivity), 2 = MPV (self-built
     * libmpv 0.41, the quality/compat kernel, see MpvPlayerActivity).
     * Read once per play()
     * dispatch and once per player launch: switching takes effect on
     * the NEXT player open, never mid-playback.
     */
    fun kernel(context: Context): Int =
        // TV 版默认 MPV（0.1.7-tv 用户定：臻彩在 MPV 上跑，
        // 电视默认就走画质内核）；只改未选过的新装默认，
        // 手动选过内核的落盘值照旧尊重。手机版默认 Exo 不变。
        SecurePrefs.get(context)
            .getInt(KEY_KERNEL, if (isTv) 2 else 0).coerceIn(0, 2)

    fun setKernel(context: Context, value: Int) {
        SecurePrefs.get(context).edit()
            .putInt(KEY_KERNEL, value.coerceIn(0, 2)).apply()
    }

    private const val KEY_MPV_SUPER_RES = "mpv_super_res"

    /** MPV-kernel Anime4K super-resolution (v0.15.2): the MPV page's
     * 超分 chip state, persisted across plays. Default off — the CNN
     * shader chain costs real GPU on every frame. */
    fun mpvSuperRes(context: Context): Boolean =
        // TV 版恒关：不设超分（入口隐藏只是表象，这里是总闸，
        // 备份导入带进来的超分开态也压得住）。
        !isTv && SecurePrefs.get(context)
            .getBoolean(KEY_MPV_SUPER_RES, false)

    fun setMpvSuperRes(context: Context, on: Boolean) {
        SecurePrefs.get(context).edit()
            .putBoolean(KEY_MPV_SUPER_RES, on).apply()
    }

    private const val KEY_MPV_ENHANCE = "mpv_enhance"

    /** 至臻色彩 (v0.15.54): MPV-kernel fixed-preset enhancement
     * (deband + vibrance/S-curve color + CAS sharpening).
     * MUTUALLY EXCLUSIVE with [mpvSuperRes] — every toggle path
     * clears the other pref; the two shader sets never compose.
     * Default off. */
    fun mpvEnhance(context: Context): Boolean =
        // TV 版默认开（用户手动关过则尊重落盘值）；手机版默认关。
        SecurePrefs.get(context)
            .getBoolean(KEY_MPV_ENHANCE, isTv)

    fun setMpvEnhance(context: Context, on: Boolean) {
        SecurePrefs.get(context).edit()
            .putBoolean(KEY_MPV_ENHANCE, on).apply()
    }

    private const val KEY_MPV_ENHANCE_TIER = "mpv_enhance_tier"

    /** 至臻色彩档位 (v0.15.60): named content presets, NOT free-form
     * sliders — 0 通用 (vibrance 0.22 / S 0.05 / CAS 0.5),
     * 1 动漫 (0.30 / 0.05 / 0.65), 2 真人 (0.15 / 0.08 / 0.45). */
    fun mpvEnhanceTier(context: Context): Int =
        // TV 版臻彩默认档动漫（0.1.7-tv 用户定），手动选过
        // 档位的尊重落盘值；手机版默认通用不变。
        SecurePrefs.get(context)
            .getInt(KEY_MPV_ENHANCE_TIER, if (isTv) 1 else 0)

    fun setMpvEnhanceTier(context: Context, tier: Int) {
        SecurePrefs.get(context).edit()
            .putInt(KEY_MPV_ENHANCE_TIER, tier.coerceIn(0, 2)).apply()
    }

    private const val KEY_SHADER_PATCH_FAILED_VER = "shader_patch_failed_ver"

    /** Precision rewrite (ShaderPatch) compile self-check verdict:
     * the patch version whose rewritten shaders failed to compile
     * on this device. That version stays disabled (pristine shaders
     * are used) until PATCH_VERSION bumps. 0 = no failure recorded. */
    fun shaderPatchFailedVer(context: Context): Int =
        SecurePrefs.get(context)
            .getInt(KEY_SHADER_PATCH_FAILED_VER, 0)

    private const val KEY_SHADER_PATCH_ENABLED = "shader_patch_enabled"
    private const val KEY_MINE_SOURCES_EXPANDED = "mine_sources_expanded"

    /** v0.15.70: the Mine page's media-source list is collapsible
     * (default collapsed — sources are set-and-forget, and the
     * list otherwise grows the page without bound). Persisted so
     * one toggle sticks. */
    fun mineSourcesExpanded(context: Context): Boolean =
        SecurePrefs.get(context)
            .getBoolean(KEY_MINE_SOURCES_EXPANDED, false)

    fun setMineSourcesExpanded(context: Context, on: Boolean) {
        SecurePrefs.get(context).edit()
            .putBoolean(KEY_MINE_SOURCES_EXPANDED, on).apply()
    }

    private const val KEY_MINE_JIZHEN_EXPANDED = "mine_jizhen_expanded"

    /** v0.15.92: the Mine page's 「极帧」 group (MPV 超分/臻彩/补帧/
     * GPU 调度 — one interlocking system) folds under one header.
     * Default collapsed like the source list: set-and-forget, and
     * the header carries a live state summary so the fold never
     * hides what is on. Persisted so one toggle sticks. */
    fun mineJizhenExpanded(context: Context): Boolean =
        SecurePrefs.get(context)
            .getBoolean(KEY_MINE_JIZHEN_EXPANDED, false)

    fun setMineJizhenExpanded(context: Context, on: Boolean) {
        SecurePrefs.get(context).edit()
            .putBoolean(KEY_MINE_JIZHEN_EXPANDED, on).apply()
    }

    private const val KEY_MINE_DECODER_EXPANDED = "mine_decoder_expanded"
    private const val KEY_MINE_KERNEL_EXPANDED = "mine_kernel_expanded"

    /** v0.15.93: the 解码器 / 播放内核 cards fold too (user ask) —
     * their long explainers used to squeeze into a narrow column
     * beside the chips. Header carries the current pick; default
     * collapsed, persisted, same pattern as the folds above. */
    fun mineDecoderExpanded(context: Context): Boolean =
        SecurePrefs.get(context)
            .getBoolean(KEY_MINE_DECODER_EXPANDED, false)

    fun setMineDecoderExpanded(context: Context, on: Boolean) {
        SecurePrefs.get(context).edit()
            .putBoolean(KEY_MINE_DECODER_EXPANDED, on).apply()
    }

    fun mineKernelExpanded(context: Context): Boolean =
        SecurePrefs.get(context)
            .getBoolean(KEY_MINE_KERNEL_EXPANDED, false)

    fun setMineKernelExpanded(context: Context, on: Boolean) {
        SecurePrefs.get(context).edit()
            .putBoolean(KEY_MINE_KERNEL_EXPANDED, on).apply()
    }

    private const val KEY_MINE_POSTER_SUB_EXPANDED = "mine_poster_sub_expanded"

    /** v0.15.93: 海报来源 + TMDB Key + ASSRT 字幕 Token fold into
     * one 「海报与字幕」 group (user ask). Default collapsed,
     * persisted, same pattern as the folds above. */
    fun minePosterSubExpanded(context: Context): Boolean =
        SecurePrefs.get(context)
            .getBoolean(KEY_MINE_POSTER_SUB_EXPANDED, false)

    fun setMinePosterSubExpanded(context: Context, on: Boolean) {
        SecurePrefs.get(context).edit()
            .putBoolean(KEY_MINE_POSTER_SUB_EXPANDED, on).apply()
    }

    /** v0.15.66: user master switch for the precision rewrite.
     * The compile self-check only catches build-breaking shaders;
     * a silent colour shift / near-black banding on an odd driver
     * passes it — this switch is the manual escape (default ON). */
    fun shaderPatchEnabled(context: Context): Boolean =
        SecurePrefs.get(context)
            .getBoolean(KEY_SHADER_PATCH_ENABLED, true)

    fun setShaderPatchEnabled(context: Context, on: Boolean) {
        SecurePrefs.get(context).edit()
            .putBoolean(KEY_SHADER_PATCH_ENABLED, on).apply()
    }

    fun setShaderPatchFailedVer(context: Context, ver: Int) {
        SecurePrefs.get(context).edit()
            .putInt(KEY_SHADER_PATCH_FAILED_VER, ver).apply()
    }

    private const val KEY_MPV_SR_MODE = "mpv_sr_mode"

    /** Super-res mode (v0.15.8): 0 = 智能 (per-resolution smart
     * chain + thermal step-down), 1 = 拉满 (heaviest VL chain at
     * every size, no step-down — user's squeeze档; the kernel
     * thermal wall is the only brake). */
    fun mpvSuperResMode(context: Context): Int =
        SecurePrefs.get(context)
            .getInt(KEY_MPV_SR_MODE, 0)

    fun setMpvSuperResMode(context: Context, mode: Int) {
        SecurePrefs.get(context).edit()
            .putInt(KEY_MPV_SR_MODE, mode).apply()
    }

    private const val KEY_MPV_INTERP = "mpv_interp"

    /** MPV frame interpolation (v0.15.7): display-resample +
     * interpolation + tscale=oversample in mpv's presentation
     * pipeline — temporal smoothing at display rate, NOT
     * motion-compensated MEMC. Default off. */
    fun mpvInterp(context: Context): Boolean =
        SecurePrefs.get(context)
            .getBoolean(KEY_MPV_INTERP, false)

    fun setMpvInterp(context: Context, on: Boolean) {
        SecurePrefs.get(context).edit()
            .putBoolean(KEY_MPV_INTERP, on).apply()
    }

    private const val KEY_MPV_INTERP_KERNEL = "mpv_interp_kernel"

    /** Interpolation blend kernel (v0.15.8, settled by the
     * mature-solution survey): 0 = oversample （锐利 — the
     * community-standard override of mpv's default; sharpest,
     * cheapest, fewest artifacts), 1 = mitchell （均衡 — mpv's
     * own default), 2 = gaussian （平滑 — smoothest, blurriest,
     * no ringing), 3 = catmull_rom （顺滑 — added v0.15.36, the
     * middle rung between oversample and mitchell; stored out
     * of display order so existing users' values keep their
     * meaning). All are temporal blends; none estimates
     * motion. */
    fun mpvInterpKernel(context: Context): Int =
        SecurePrefs.get(context)
            .getInt(KEY_MPV_INTERP_KERNEL, 0)

    fun setMpvInterpKernel(context: Context, kernel: Int) {
        SecurePrefs.get(context).edit()
            .putInt(KEY_MPV_INTERP_KERNEL, kernel).apply()
    }

    fun mpvInterpTscale(context: Context): String =
        when (mpvInterpKernel(context)) {
            1 -> "mitchell"
            2 -> "gaussian"
            3 -> "catmull_rom"
            else -> "oversample"
        }

    private const val KEY_GPU_BOOST = "gpu_boost"

    /** GPU mode A (default off, root-only). Born in v0.15.4 as
     * the EXPERIMENTAL high-frequency mode (devfreq governor
     * takeover); v0.15.13 re-purposes the SAME switch as the SMART
     * GPU mode: GpuBoost computes a per-title frequency target
     * (feedforward from source/chain/panel, trimmed by attributed
     * frame drops), pins it via gpufreqv2, and restores everything
     * afterwards; the old plain boost remains as its internal
     * fallback when the v2 surface is missing. Still the one user-
     * approved exception to the root read-only rule. */
    fun gpuBoost(context: Context): Boolean =
        // D13: GPU scheduling is phone-only; on TV the stored value
        // (e.g. from a phone backup) must never engage su writes
        // with no UI to turn it off. Same read-layer gate as
        // mpvSuperRes.
        !isTv && SecurePrefs.get(context)
            .getBoolean(KEY_GPU_BOOST, false)

    fun setGpuBoost(context: Context, on: Boolean) {
        SecurePrefs.get(context).edit()
            .putBoolean(KEY_GPU_BOOST, on).apply()
    }

    private const val KEY_GPU_BOOST_SAVED = "gpu_boost_saved"

    /** Pre-takeover GPU originals ("path|governor|minFreq"),
     * persisted BEFORE the first write so a crashed session can be
     * healed at the next app start. Null = no takeover outstanding. */
    fun gpuBoostSaved(context: Context): String? =
        SecurePrefs.get(context)
            .getString(KEY_GPU_BOOST_SAVED, null)

    fun setGpuBoostSaved(context: Context, value: String?) {
        SecurePrefs.get(context).edit()
            .putString(KEY_GPU_BOOST_SAVED, value).apply()
    }

    private const val KEY_GPU_MAX = "gpu_max"

    /** v0.15.9 EXPERIMENTAL GPU full-blood mode (default off,
     * root-only): one layer deeper than [gpuBoost] — GpuBoost reads
     * the gpufreq working OPP table at engage time, pins the GPU to
     * its top factory OPP via fix_target_opp_index (+ the GED
     * upbound), and restores everything afterwards. Mutually
     * exclusive with [gpuBoost]; full-blood wins when both are set.
     * Same user-approved write-domain amendment as gpuBoost,
     * extended to the GPU-frequency knobs of gpufreq/GED. */
    fun gpuMax(context: Context): Boolean =
        !isTv && SecurePrefs.get(context)
            .getBoolean(KEY_GPU_MAX, false)

    fun setGpuMax(context: Context, on: Boolean) {
        SecurePrefs.get(context).edit()
            .putBoolean(KEY_GPU_MAX, on).apply()
    }

    private const val KEY_GPU_MAX_SAVED = "gpu_max_saved"

    /** Pre-takeover gpufreq originals ("fixTarget|customUpbound"),
     * persisted BEFORE the first full-blood write (same discipline
     * as [gpuBoostSaved]). Null = no full-blood takeover outstanding. */
    fun gpuMaxSaved(context: Context): String? =
        SecurePrefs.get(context)
            .getString(KEY_GPU_MAX_SAVED, null)

    fun setGpuMaxSaved(context: Context, value: String?) {
        SecurePrefs.get(context).edit()
            .putString(KEY_GPU_MAX_SAVED, value).apply()
    }

    private const val KEY_GPU_SMART_SAVED = "gpu_smart_saved"

    /** v0.15.13: pre-takeover original for the SMART GPU mode's
     * gpufreqv2 fix index ("v2|<fix original text>"), persisted
     * BEFORE the smart engage's first write (same discipline as
     * the other GPU records). Null = no smart takeover
     * outstanding. */
    fun gpuSmartSaved(context: Context): String? =
        SecurePrefs.get(context)
            .getString(KEY_GPU_SMART_SAVED, null)

    fun setGpuSmartSaved(context: Context, value: String?) {
        SecurePrefs.get(context).edit()
            .putString(KEY_GPU_SMART_SAVED, value).apply()
    }

    private const val KEY_GPU_SMART_QC_SAVED = "gpu_smart_qc_saved"

    /** v0.15.34: pre-takeover originals for the SMART mode's
     * Qualcomm (kgsl devfreq) executor ("path|governor|minFreq|
     * maxFreq"), persisted BEFORE the QC smart engage's first
     * write (same discipline as the other GPU records). The QC
     * executor writes min_freq only; governor/maxFreq are
     * recorded for forensics and crash recovery. Null = no QC
     * smart takeover outstanding. */
    fun gpuSmartQcSaved(context: Context): String? =
        SecurePrefs.get(context)
            .getString(KEY_GPU_SMART_QC_SAVED, null)

    fun setGpuSmartQcSaved(context: Context, value: String?) {
        SecurePrefs.get(context).edit()
            .putString(KEY_GPU_SMART_QC_SAVED, value).apply()
    }

    private const val KEY_GPU_MAX_QC_SAVED = "gpu_max_qc_saved"

    /** v0.15.34: pre-takeover originals for the full-blood
     * mode's Qualcomm (kgsl devfreq) executor ("path|governor|
     * minFreq|maxFreq"), persisted BEFORE the QC max engage's
     * first write. Null = no QC full-blood takeover outstanding. */
    fun gpuMaxQcSaved(context: Context): String? =
        SecurePrefs.get(context)
            .getString(KEY_GPU_MAX_QC_SAVED, null)

    fun setGpuMaxQcSaved(context: Context, value: String?) {
        SecurePrefs.get(context).edit()
            .putString(KEY_GPU_MAX_QC_SAVED, value).apply()
    }

    private const val KEY_GPU_FAKE_TEMP_SAVED = "gpu_fake_temp_saved"

    /** Persisted GPU-temperature fake verdict from the perf
     * sampler's display supervision ("Build.FINGERPRINT|value"):
     * a displayed GPU temperature already convicted on THIS
     * device as a stuck constant (HAL fill or zone). Later
     * sessions preload it as PENDING and fast-re-verify it over
     * their first 3 displayed samples before suppression
     * re-activates, instead of re-earning the full 10-sample
     * verdict on every launch; any different value clears it
     * (source honest again). Null = no verdict. */
    fun gpuFakeTempSaved(context: Context): String? =
        SecurePrefs.get(context)
            .getString(KEY_GPU_FAKE_TEMP_SAVED, null)

    fun setGpuFakeTempSaved(context: Context, value: String?) {
        SecurePrefs.get(context).edit()
            .putString(KEY_GPU_FAKE_TEMP_SAVED, value).apply()
    }

    private const val KEY_SOC_FAKE_SAVED = "soc_fake_saved"

    /** Persisted SoC-zone fake verdict ("Build.FINGERPRINT|value"),
     * v0.15.37: on some devices the zone Android names "soc" is a
     * dummy pinned near 100 °C while every real zone sits at
     * 35–45 °C (field case: Motorola XT2125-4); the perf sampler
     * convicts it by cross-checking against the CPU zones and
     * substitutes the CPU reading. A saved verdict re-applies from
     * the next session's first sample (self-healing: three
     * consecutive plausible readings clear it again). */
    fun socFakeSaved(context: Context): String? =
        SecurePrefs.get(context)
            .getString(KEY_SOC_FAKE_SAVED, null)

    fun setSocFakeSaved(context: Context, value: String?) {
        SecurePrefs.get(context).edit()
            .putString(KEY_SOC_FAKE_SAVED, value).apply()
    }

    // ---- v0.15.43: persisted GPU tier verdict ("fingerprint|topHz") ----
    private const val KEY_GPU_TOP_SAVED = "gpu_top_saved"

    /** The GPU top frequency measured by a past tier census on
     * THIS device + ROM. Preloaded at the next process start so
     * the super-res cap applies from the first frame instead of
     * racing the (root, seconds-long) census — field case
     * 2026-11-03: playback opened 1 s before the census landed
     * and took the uncapped chain. */
    fun gpuTopSaved(context: Context): String? =
        SecurePrefs.get(context)
            .getString(KEY_GPU_TOP_SAVED, null)

    fun setGpuTopSaved(context: Context, value: String?) {
        SecurePrefs.get(context).edit()
            .putString(KEY_GPU_TOP_SAVED, value).apply()
    }

    // ---- v0.12.3 audio FX suite (defaults: every effect off / 0) ----
    private const val KEY_FX_MASTER = "fx_master"
    private const val KEY_FX_BASS_ON = "fx_bass_on"
    private const val KEY_FX_BASS = "fx_bass_strength"
    private const val KEY_FX_VIRT_ON = "fx_virt_on"
    private const val KEY_FX_VIRT = "fx_virt_strength"
    private const val KEY_FX_LOUD_ON = "fx_loud_on"
    private const val KEY_FX_LOUD = "fx_loud_gain"

    /** FX master gate. Default ON only means panel effects are
     * allowed to engage; every individual effect defaults OFF / 0,
     * so a fresh install sounds identical to having no FX at all. */
    fun fxMaster(context: Context): Boolean =
        SecurePrefs.get(context).getBoolean(KEY_FX_MASTER, true)

    fun setFxMaster(context: Context, on: Boolean) {
        SecurePrefs.get(context).edit()
            .putBoolean(KEY_FX_MASTER, on).apply()
    }

    /** (on, strength 0..100) pairs for the three slider effects. */
    fun fxBass(context: Context): Pair<Boolean, Int> =
        SecurePrefs.get(context).let {
            it.getBoolean(KEY_FX_BASS_ON, false) to it.getInt(KEY_FX_BASS, 0)
        }

    fun setFxBass(context: Context, on: Boolean, strength: Int) {
        SecurePrefs.get(context).edit()
            .putBoolean(KEY_FX_BASS_ON, on).putInt(KEY_FX_BASS, strength).apply()
    }

    fun fxVirt(context: Context): Pair<Boolean, Int> =
        SecurePrefs.get(context).let {
            it.getBoolean(KEY_FX_VIRT_ON, false) to it.getInt(KEY_FX_VIRT, 0)
        }

    fun setFxVirt(context: Context, on: Boolean, strength: Int) {
        SecurePrefs.get(context).edit()
            .putBoolean(KEY_FX_VIRT_ON, on).putInt(KEY_FX_VIRT, strength).apply()
    }

    /** Loudness gain stored as the raw slider value 0..100. */
    fun fxLoud(context: Context): Pair<Boolean, Int> =
        SecurePrefs.get(context).let {
            it.getBoolean(KEY_FX_LOUD_ON, false) to it.getInt(KEY_FX_LOUD, 0)
        }

    fun setFxLoud(context: Context, on: Boolean, gain: Int) {
        SecurePrefs.get(context).edit()
            .putBoolean(KEY_FX_LOUD_ON, on).putInt(KEY_FX_LOUD, gain).apply()
    }

    private const val KEY_EQ_ENABLED = "eq_enabled"
    private const val KEY_EQ_LEVELS = "eq_levels"

    /** System Equalizer state (v0.9): enabled flag + per-band levels in millibels. */
    fun eqEnabled(context: Context): Boolean =
        SecurePrefs.get(context).getBoolean(KEY_EQ_ENABLED, false)

    fun eqLevels(context: Context): IntArray =
        (SecurePrefs.get(context).getString(KEY_EQ_LEVELS, null) ?: "")
            .split(',').mapNotNull { it.trim().toIntOrNull() }.toIntArray()

    fun setEq(context: Context, enabled: Boolean, levels: IntArray) {
        SecurePrefs.get(context).edit()
            .putBoolean(KEY_EQ_ENABLED, enabled)
            .putString(KEY_EQ_LEVELS, levels.joinToString(","))
            .apply()
    }

    private const val KEY_ASSRT_TOKEN = "assrt_token"

    /**
     * The user's own ASSRT subtitle API token (v0.10). ASSRT is the main
     * online subtitle source; blank = picking ASSRT in the player
     * explains itself and skips (the other sources still work).
     */
    fun assrtToken(context: Context): String =
        SecurePrefs.get(context).getString(KEY_ASSRT_TOKEN, "") ?: ""

    fun setAssrtToken(context: Context, value: String) {
        SecurePrefs.get(context).edit()
            .putString(KEY_ASSRT_TOKEN, value.trim()).apply()
    }

    private const val KEY_OPENSUB_KEY = "opensubtitles_api_key"

    /**
     * The user's own OpenSubtitles consumer API key (v0.16.1). Same
     * deal as the ASSRT token: free, self-registered, on-device only;
     * blank = the OpenSubtitles backup source explains itself and skips.
     */
    fun openSubtitlesKey(context: Context): String =
        SecurePrefs.get(context).getString(KEY_OPENSUB_KEY, "") ?: ""

    fun setOpenSubtitlesKey(context: Context, value: String) {
        SecurePrefs.get(context).edit()
            .putString(KEY_OPENSUB_KEY, value.trim()).apply()
    }

    private const val KEY_TMDB_API = "tmdb_api_key"

    /**
     * The user's own TMDB API key (v0.7). Blank = online poster scraping is
     * fully disabled; posters then come from local poster files / frame grabs.
     */
    fun tmdbApiKey(context: Context): String =
        SecurePrefs.get(context).getString(KEY_TMDB_API, "") ?: ""

    fun setTmdbApiKey(context: Context, value: String) {
        SecurePrefs.get(context).edit()
            .putString(KEY_TMDB_API, value.trim())
            .apply()
    }

    private const val KEY_POSTER_SRC_PREFIX = "poster_src_"

    /**
     * v0.14.4: per-source poster toggles — the online steps of the
     * CoverArt chain can be switched off individually （我的 → 海报来源）.
     * Default is ON for every source; a source never configured reads
     * as enabled. Keys: douban / bangumi / anilist / jikan / tvmaze /
     * tmdb. The toggles gate the POSTER chain only — the detail
     * page's Douban metadata lookup is not a poster and stays live.
     */
    fun posterSourceEnabled(context: Context, key: String): Boolean =
        SecurePrefs.get(context)
            .getBoolean(KEY_POSTER_SRC_PREFIX + key, true)

    fun setPosterSourceEnabled(context: Context, key: String, value: Boolean) {
        SecurePrefs.get(context).edit()
            .putBoolean(KEY_POSTER_SRC_PREFIX + key, value)
            .apply()
    }

    private const val KEY_WALLPAPER_BLUR = "wallpaper_blur_level"

    /**
     * v0.14.5: wallpaper 雾化 (blur) level — 0=关 / 1=轻 / 2=中 /
     * 3=强， default 中 (2). The user set a wallpaper and found the
     * picture fighting the text; the blur sits UNDER the existing
     * scrim. Radii live in [Wallpaper] next to the render paths
     * that consume them.
     */
    fun wallpaperBlurLevel(context: Context): Int =
        SecurePrefs.get(context)
            // TV 版（2026-12-15 用户定）：主题模糊默认不开，清晰
            // 原图＋压暗保对比；设置保留可调。手机版默认中不变。
            .getInt(KEY_WALLPAPER_BLUR, if (isTv) 0 else 2).coerceIn(0, 3)

    fun setWallpaperBlurLevel(context: Context, value: Int) {
        SecurePrefs.get(context).edit()
            .putInt(KEY_WALLPAPER_BLUR, value.coerceIn(0, 3))
            .apply()
    }

    /**
     * v0.14.4: per-page library sort — key + direction, remembered
     * independently for the movie and show pages ([page] is "movie"
     * or "show"). Absent = 最近添加， descending (the historical
     * default view).
     */
    fun pageSort(context: Context, page: String): Pair<Int, Boolean> {
        val sp = SecurePrefs.get(context)
        return sp.getInt("sort_${page}_key", 0) to sp.getBoolean("sort_${page}_asc", false)
    }

    fun setPageSort(context: Context, page: String, sort: Int, ascending: Boolean) {
        SecurePrefs.get(context).edit()
            .putInt("sort_${page}_key", sort)
            .putBoolean("sort_${page}_asc", ascending)
            .apply()
    }

    private const val KEY_TABLET_MODE = "tablet_mode"

    /** v0.16.7: tablet mode — a MANUAL switch (user ruling
     * 2026-12-10: a button, not window-size auto-detection). On =
     * the whole app switches to the wide layout (denser poster
     * grid, detail/settings dual panes, side nav rail); off = the
     * historical phone layout, byte-for-byte. Default off. The
     * shell (CinemaRoot) owns the live state; this pref is just
     * its persistence. */
    fun tabletMode(context: Context): Boolean =
        // TV 版强制宽屏（横屏货架＋侧边导航即 TV 底座形态）；
        // 设置页开关在 TV 上拨不动这个总闸。
        isTv || SecurePrefs.get(context).getBoolean(KEY_TABLET_MODE, false)

    fun setTabletMode(context: Context, on: Boolean) {
        SecurePrefs.get(context).edit()
            .putBoolean(KEY_TABLET_MODE, on).apply()
    }
}

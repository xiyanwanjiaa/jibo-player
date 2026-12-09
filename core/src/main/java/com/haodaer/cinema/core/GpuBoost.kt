package com.haodaer.cinema.core

import android.content.Context
import java.util.concurrent.TimeUnit
import kotlin.concurrent.thread

/**
 * v0.15.4: EXPERIMENTAL GPU high-frequency mode (default off,
 * root-only). The one sanctioned exception to the root channel's
 * read-only rule, approved by the user for exactly this feature:
 * while a player activity is alive and the switch is on, take over
 * the GPU devfreq node (governor -> "performance" when the node
 * offers it, else pin min_freq to max_freq) and restore the
 * original values when the player exits.
 *
 * Hard limits, by design:
 *  - Writes go ONLY to <node>/governor and <node>/min_freq of the
 *    single discovered devfreq node. The path must match a strict
 *    pattern, and every value is validated against the node's own
 *    advertised governors/frequencies before a command is composed.
 *  - Originals are persisted BEFORE the first write; a stale record
 *    found at app start is restored immediately (crash recovery).
 *  - Everything runs on worker threads via short `su -c` calls,
 *    fully separate from RootReader's read-only batch shell.
 *  - Every engage logs a full node census first, so the diagnostic
 *    log shows exactly what this device exposes and whether the
 *    takeover actually moved the governor/frequency.
 */
object GpuBoost {

    // v0.15.18: Qualcomm devfreq nodes are named like
    // "soc:qcom,kgsl-3d0" — the colon (and '@' on some kernels)
    // must pass, or the census filters out every QC node and
    // boost silently reports 未找到节点 (LG Q910 field find).
    // v0.15.19: ':' admitted (QC names like 1d84000.ufshc…:kgsl);
    // v0.15.20: ',' admitted too — the SD845 GPU node is
    // literally "soc:qcom,kgsl-3d0", and the 0.15.18 field log
    // showed census still blind on the LG for exactly this.
    private val NODE_PATH = Regex("^/sys/class/devfreq/[A-Za-z0-9._:@,-]+$")

    @Volatile
    private var engaged = false

    // v0.15.47 lifecycle bookkeeping (audit fixes B1/B2/B3):
    // ownership is counted per live player activity so an
    // in-player kernel switch — new activity's onCreate before
    // the old one's onDestroy — no longer tears the mode down
    // under the new player; `engaging` flips synchronously so a
    // second engage can't run a parallel takeover while the
    // first is still in its seconds-long recon (the window in
    // which "originals" could be re-captured from an already
    // pinned node); `generation` invalidates smart-target
    // writes that are still in flight when a release lands.
    private val engageLock = Object()
    private var owners = 0
    private var engaging = false

    @Volatile
    private var generation = 0L

    /** v0.15.48: dedicated fix-register readback for the engage /
     * set verifications. A separate tiny su() call, retried.
     * v0.15.47 parsed the value out of the engage batch's own
     * output, whose LAST line (the FIX echo) can be lost when
     * su()'s reader thread lags behind process exit on a busy
     * device; the gate then read a transport failure as a value
     * mismatch and declined a healthy takeover (K70 field,
     * twice). A null result here means "unverifiable", never
     * "wrong" — only a returned value that differs declines. */
    private fun readFixIdx(): Int? {
        repeat(3) { attempt ->
            val out = su("cat /proc/gpufreqv2/fix_target_opp_index", timeoutMs = 3000)
            val v = out?.let { parseFixIdxText(it) }
            if (v != null) return v
            if (attempt < 2) {
                try {
                    Thread.sleep(200)
                } catch (_: InterruptedException) {
                }
            }
        }
        return null
    }

    @Volatile private var fixUnverifiableLogged = false

    /** v0.15.50: the fix node does not read back as a bare number
     * on the field kernel — it dumps a debug sentence:
     * "[GPUFREQ-DEBUG] fix GPU/STACK OPP index: 37/37 STATUS=…"
     * while pinned, "… index is disabled" once released (K70 log
     * 2026-11-03 07:58 — the values .47's bare-number parse could
     * never see). Extract the pinned index from the sentence; a
     * bare-number read on other kernels still parses. */
    private fun parseFixIdxText(text: String): Int? {
        if (text.contains("index is disabled")) return -1
        Regex("""OPP index:\s*(-?\d+)""").find(text)
            ?.groupValues?.get(1)?.toIntOrNull()?.let { return it }
        return text.trim().lines().firstOrNull()?.trim()?.toIntOrNull()
    }

    private fun su(command: String, timeoutMs: Long = 6000): String? = try {
        val p = ProcessBuilder("su", "-c", command).redirectErrorStream(true).start()
        val sb = StringBuilder()
        val reader = thread {
            try {
                p.inputStream.bufferedReader().forEachLine {
                    synchronized(sb) { sb.append(it).append('\n') }
                }
            } catch (_: Exception) {
            }
        }
        if (p.waitFor(timeoutMs, TimeUnit.MILLISECONDS)) {
            reader.join(600)
            synchronized(sb) { sb.toString() }
        } else {
            try { p.destroyForcibly() } catch (_: Exception) {}
            null
        }
    } catch (_: Exception) {
        null
    }

    private data class NodeInfo(
        val path: String,
        val governor: String,
        val governors: List<String>,
        val minFreq: Long,
        val maxFreq: Long,
        val curFreq: Long
    )

    private fun scoreOf(path: String): Int = when {
        path.endsWith("/gpufreq") -> 3
        // The kgsl 3d0 device node IS the GPU clock domain on
        // Qualcomm; busmon/gpubw siblings stay at the gpu tier.
        path.contains("kgsl-3d0", ignoreCase = true) -> 3
        path.contains("gpu", ignoreCase = true) ||
            path.contains("mali", ignoreCase = true) ||
            path.contains("kgsl", ignoreCase = true) -> 2
        else -> 1
    }

    /** v0.15.24: the highest GPU top frequency MEASURED this
     * process (Hz; 0 = nothing measured yet) — the max over
     * every honest source: the devfreq census (real on
     * Qualcomm) and the gpufreqv2 OPP ladder (the truth on
     * MediaTek, whose devfreq node only advertises the limiter
     * stack's 572 MHz cap, not the silicon's 1352 MHz top).
     * Features tier themselves by this, never by model name. */
    @Volatile private var censusMaxFreqHz: Long = 0L

    private fun census(): NodeInfo? {
        val script = "for d in /sys/class/devfreq/*/; do p=\${d%/}; echo \"NODE \$p\"; " +
            "for f in governor available_governors min_freq max_freq cur_freq; do " +
            "printf '%s=' \"\$f\"; cat \"\$p/\$f\" 2>/dev/null || echo '?'; done; done"
        val out = su(script) ?: return null
        var best: NodeInfo? = null
        val seenPaths = mutableListOf<String>()
        var fields: MutableMap<String, String>? = null
        var path: String? = null
        fun flush() {
            val m = fields ?: return
            val p = path ?: return
            val gov = m["governor"]?.trim().orEmpty()
            val govs = m["available_governors"]
                ?.split(Regex("\\s+"))?.filter { it.isNotEmpty() } ?: emptyList()
            val min = m["min_freq"]?.trim()?.toLongOrNull() ?: 0L
            val max = m["max_freq"]?.trim()?.toLongOrNull() ?: 0L
            val cur = m["cur_freq"]?.trim()?.toLongOrNull() ?: 0L
            if (NODE_PATH.matches(p) && gov.isNotEmpty() && max > 0) {
                val info = NodeInfo(p, gov, govs, min, max, cur)
                val prev = best
                if (prev == null || scoreOf(p) > scoreOf(prev.path)) best = info
            }
        }
        for (line in out.lines()) {
            when {
                line.startsWith("NODE ") -> {
                    flush()
                    path = line.removePrefix("NODE ").trim()
                    seenPaths += path!!
                    fields = mutableMapOf()
                }
                line.contains('=') -> fields?.put(
                    line.substringBefore('='), line.substringAfter('=')
                )
            }
        }
        flush()
        if (best == null && seenPaths.isNotEmpty()) {
            // v0.15.20: a blind census must say WHAT it saw — the
            // next unsupported name shape becomes a log line, not
            // another silent "未找到".
            // v0.15.41: an EMPTY devfreq dir leaves the shell glob
            // unexpanded ("*") — that is zero nodes, not one; say
            // so instead of reporting a phantom "*" node (field:
            // Dimensity 1100 has no devfreq nodes at all).
            val realSeen = seenPaths.filter { !it.contains('*') }
            if (realSeen.isNotEmpty()) {
                DiagLog.log("性能", "GPU 普查：看到 ${realSeen.size} 个 devfreq 节点但无一合格：${realSeen.joinToString(", ") { it.substringAfterLast('/') }}")
            } else {
                DiagLog.log("性能", "GPU 普查：devfreq 目录为空（无节点）")
            }
        }
        reconDumpOnce()
        return best
    }

    @Volatile private var reconDone = false

    /** v0.15.39: one-shot per-process GPU node reconnaissance,
     * strictly read-only, logged under [侦察]. The census above
     * only keeps what it already knows how to judge; on older
     * platforms (gpufreq v1-era MTK, e.g. Dimensity 1100) the
     * honest frequency source — if one exists at all — has a
     * shape we have never seen, so the field decides: dump the
     * devfreq nodes (name + frequency ladder this time), the
     * /proc/gpufreq* and GED parameter listings, and the heads
     * of any likely current-frequency files. A later version
     * admits whatever this proves real into the DeviceProfile
     * census under the same cross-check discipline as every
     * other source; nothing here changes any behavior. */
    private fun reconDumpOnce() {
        if (reconDone) return
        reconDone = true
        Thread {
            try {
                val script =
                    "echo '== devfreq =='; " +
                    "for d in /sys/class/devfreq/*/; do p=\${d%/}; echo \"NODE \$p\"; " +
                    "for f in name governor cur_freq min_freq max_freq available_frequencies; do " +
                    "printf '%s=' \"\$f\"; cat \"\$p/\$f\" 2>/dev/null | head -c 300 || echo '?'; echo; done; done; " +
                    "echo '== ls /proc/gpufreq =='; ls /proc/gpufreq/ 2>/dev/null; " +
                    "echo '== ls /proc/gpufreqv2 =='; ls /proc/gpufreqv2/ 2>/dev/null; " +
                    "echo '== ls /sys/module/ged/parameters =='; ls /sys/module/ged/parameters/ 2>/dev/null; " +
                    "echo '== ls /sys/kernel/gpu =='; ls /sys/kernel/gpu/ 2>/dev/null; " +
                    "echo '== gpufreq file heads =='; " +
                    // v0.15.41: var_dump FIRST — in the first field
                    // round the alphabetical tail (and the line
                    // cap) cut it off on two devices before its
                    // content was ever seen.
                    "echo 'FILE /proc/gpufreq/gpufreq_var_dump'; head -c 900 /proc/gpufreq/gpufreq_var_dump 2>/dev/null; echo; " +
                    "for f in /proc/gpufreq/*; do case \"\$f\" in *opp*|*freq*|*cur*|*state*) " +
                    "echo \"FILE \$f\"; head -c 300 \"\$f\" 2>/dev/null; echo;; esac; done"
                val out = su(script, 10_000) ?: return@Thread
                DiagLog.log("侦察", "GPU 节点侦察（只读，一次性）：")
                var n = 0
                for (line in out.lines()) {
                    val t = line.trim()
                    if (t.isEmpty()) continue
                    if (++n > 170) break
                    DiagLog.log("侦察", t)
                }
            } catch (_: Exception) {
            }
        }.start()
    }

    /** v0.15.24: the censused GPU top frequency in MHz
     * (0 = no census yet this process). The SR thermal rung
     * tiers its thresholds on this: a ≤900 MHz top marks the
     * weaker GPU class whose SoC readings run hot under loads
     * a flagship shrugs off. */
    fun gpuMaxFreqMhz(): Int = (censusMaxFreqHz / 1_000_000L).toInt()

    @Volatile private var tierCensusStarted = false

    /** v0.15.47: when the last tier-census attempt measured
     * nothing at all — the latch above no longer sticks for
     * the whole process, but retries are a minute apart. */
    @Volatile private var tierCensusFailedAtMs = 0L

    /** v0.15.24: one-shot background census purely for feature
     * tiering (see gpuMaxFreqMhz) — for devices where no GPU
     * 调度 mode ever engages and therefore never censuses.
     * Strictly read-only (the census script only cats sysfs);
     * without root it fails silently and the tier simply stays
     * standard. Once per process. */
    /** v0.15.43: preload the tier verdict a past session
     * persisted for this device + ROM (Prefs gpu_top_saved).
     * The live census below needs root round-trips and lost
     * a race in the field (playback opened 1 s before it
     * landed → uncapped chain on a weak GPU); a stored top
     * applies from the first frame. A ROM change re-earns it
     * (fingerprint-keyed, like the other verdict archives).
     * v0.15.45: also called from CinemaApp.onCreate — the
     * first chain is built at play start, BEFORE the thermal
     * tick that used to be the only preload caller, so an
     * ensureTierCensus-only preload still left every
     * session's opening chain exposed (field: Note, 0.15.44). */
    fun preloadTop(context: Context) {
        if (censusMaxFreqHz > 0L) return
        try {
            val saved = Prefs.gpuTopSaved(context.applicationContext)
            val sep = saved?.indexOf('|') ?: -1
            if (saved != null && sep > 0 &&
                saved.substring(0, sep) == android.os.Build.FINGERPRINT
            ) {
                saved.substring(sep + 1).toLongOrNull()
                    ?.takeIf { it in 100_000_000L..2_500_000_000L }
                    ?.let { censusMaxFreqHz = it }
            }
        } catch (_: Exception) {
        }
    }

    fun ensureTierCensus(context: Context) {
        val app = context.applicationContext
        preloadTop(app)
        if (censusMaxFreqHz > 0L || tierCensusStarted) return
        if (tierCensusFailedAtMs > 0L &&
            android.os.SystemClock.elapsedRealtime() - tierCensusFailedAtMs < 60_000L
        ) return
        tierCensusStarted = true
        thread(name = "gpu-tier-census") {
            // v0.15.47: provenance tracking (audit B5). Only
            // LADDER-derived tops may persist: the gpufreqv2
            // table, the v1 OPP dump, or a kgsl node's ladder
            // top. A MediaTek devfreq max_freq is the
            // limiter-capped dummy (572 MHz on the K70) — the
            // pre-0.15.47 code persisted whatever the shared
            // accumulator held, so one failed v2 read could
            // archive the dummy as the silicon top and
            // misclassify a flagship as weak forever.
            var ladderTopHz = 0L
            try {
                census()?.let {
                    censusMaxFreqHz = maxOf(censusMaxFreqHz, it.maxFreq)
                    if (it.path.contains("kgsl-3d0", ignoreCase = true)) {
                        ladderTopHz = maxOf(ladderTopHz, it.maxFreq)
                    }
                }
                val dump = su(
                    "cat /proc/gpufreqv2/gpu_working_opp_table 2>/dev/null | head -c 6000",
                    timeoutMs = 8000
                )
                val topKhz = dump?.let {
                    PureParse.parseOppTable(it).values.maxOrNull()
                } ?: 0L
                if (topKhz > 0L) {
                    censusMaxFreqHz = maxOf(censusMaxFreqHz, topKhz * 1000L)
                    ladderTopHz = maxOf(ladderTopHz, topKhz * 1000L)
                }
                // v0.15.41: gpufreq **v1** fallback (Dimensity
                // 1100/800 class — no gpufreqv2, no usable devfreq
                // node). Runs ONLY when the v2 table gave nothing,
                // so v2 devices never touch it. The v1 OPP dump's
                // top rung is the silicon's real ceiling; feeding
                // it into the same tier census unlocks the weak-GPU
                // rulings (SR start cap, thermal tiering) on that
                // class instead of silently treating an unmeasured
                // GPU as a strong one. Read-only.
                // v0.15.47: gated on the LADDER accumulator,
                // not the shared one — its comment always said
                // "when the v2 table gave nothing", but the old
                // condition also let any devfreq value (e.g. a
                // helio_dvfsrc façade number) suppress the v1
                // table read on v1 devices.
                if (ladderTopHz <= 0L) {
                    val v1 = su(
                        "cat /proc/gpufreq/gpufreq_opp_dump 2>/dev/null | head -c 6000",
                        timeoutMs = 8000
                    )
                    val ladder = v1?.let { PureParse.parseV1OppFreqs(it) } ?: emptyList()
                    if (ladder.size >= 4) {
                        censusMaxFreqHz = maxOf(censusMaxFreqHz, ladder.last() * 1000L)
                        ladderTopHz = maxOf(ladderTopHz, ladder.last() * 1000L)
                        DiagLog.log(
                            "性能",
                            "GPU 普查（v1）：/proc/gpufreq OPP 表 ${ladder.size} 档，顶频 ${ladder.last() / 1000}MHz"
                        )
                    }
                }
                // v0.15.47: persist only ladder-derived tops
                // (provenance note at the thread head).
                if (ladderTopHz > 0L) {
                    try {
                        Prefs.setGpuTopSaved(
                            app, "${android.os.Build.FINGERPRINT}|$ladderTopHz"
                        )
                    } catch (_: Exception) {
                    }
                }
            } catch (_: Exception) {
            } finally {
                if (censusMaxFreqHz <= 0L && ladderTopHz <= 0L) {
                    tierCensusStarted = false
                    tierCensusFailedAtMs = android.os.SystemClock.elapsedRealtime()
                }
            }
        }
    }

    /** Called from every player activity's onCreate. No-op unless
     * the experimental switch is on; fire-and-forget on a worker. */
    fun engage(context: Context) {
        val app = context.applicationContext
        if (!Prefs.gpuBoost(app) && !Prefs.gpuMax(app)) return
        synchronized(engageLock) {
            owners++
            if (engaged || engaging) return
            engaging = true
        }
        val gen = generation
        thread(name = "gpu-boost-engage") {
            try {
                val node = census()
                if (node == null) {
                    DiagLog.log("性能", "GPU 高频：未找到可接管的 devfreq 节点（或 root 不可用）")
                    return@thread
                }
                censusMaxFreqHz = maxOf(censusMaxFreqHz, node.maxFreq)
                DiagLog.log(
                    "性能",
                    "GPU 节点普查：${node.path} governor=${node.governor} " +
                        "可选=${node.governors.joinToString("/")} " +
                        "min=${node.minFreq} max=${node.maxFreq} cur=${node.curFreq}"
                )
                domainCensus()
                // v0.15.47: a forced release (the settings
                // switch-off) landed while this engage was still
                // reconning — yield before any write; the mode
                // was turned off under us.
                if (gen != generation) {
                    DiagLog.log("性能", "GPU 接管取消：侦察期间模式已被关闭")
                    return@thread
                }
                // v0.15.9: full-blood sits one layer deeper and
                // includes the devfreq takeover; when its OPP-table
                // parse fails it falls back to the plain boost below
                // rather than writing anything blind.
                if (Prefs.gpuMax(app)) {
                    if (engageMax(app, node)) return@thread
                    // v0.15.34: Qualcomm (kgsl devfreq) executor —
                    // same modes, second platform. Self-gates on
                    // the node being kgsl-3d0 with no gpufreqv2.
                    if (engageMaxQc(app, node)) return@thread
                    DiagLog.log("性能", "GPU 满血未生效（侦察/解析失败），退回高频接管")
                }
                // v0.15.13: the boost switch now means SMART mode —
                // a computed, attributed frequency schedule on the
                // same v2 surface. The plain boost below remains
                // as its fallback when the v2 recon fails.
                if (Prefs.gpuBoost(app)) {
                    if (engageSmart(app, node)) return@thread
                    if (engageSmartQc(app, node)) return@thread
                    DiagLog.log("性能", "GPU 智能模式未生效（v2 侦察失败），退回高频接管")
                }
                if (Prefs.gpuBoostSaved(app) == null) {
                    Prefs.setGpuBoostSaved(
                        app, "${node.path}|${node.governor}|${node.minFreq}"
                    )
                }
                val usePerf = "performance" in node.governors
                val cmd = if (usePerf) {
                    "echo performance > ${node.path}/governor; " +
                        "echo GOV=\$(cat ${node.path}/governor); " +
                        "echo CUR=\$(cat ${node.path}/cur_freq)"
                } else {
                    "echo ${node.maxFreq} > ${node.path}/min_freq; " +
                        "echo MIN=\$(cat ${node.path}/min_freq); " +
                        "echo CUR=\$(cat ${node.path}/cur_freq)"
                }
                val out = su(cmd)
                // v0.15.47: don't commit the engaged state when
                // the write call itself failed (audit B4).
                engaged = out != null
                DiagLog.log(
                    "性能",
                    "GPU 高频已接管（${if (usePerf) "governor=performance" else "min_freq 顶到 ${node.maxFreq}"}）：" +
                        (out?.replace('\n', ' ')?.trim() ?: "回读失败")
                )
            } catch (e: Exception) {
                DiagLog.log("性能", "GPU 高频接管异常：${e.message}")
            } finally {
                synchronized(engageLock) { engaging = false }
            }
        }
    }

    @Volatile private var domainCensusDone = false

    /** v0.15.8: read-only recon of the GPU's FULL control surface.
     * The devfreq node this feature drives caps at 572 MHz;
     * MediaTek's real DVFS lives in the gpufreq/GED stack. Census
     * only — no writes. Any knob found here needs its own
     * whitelist amendment (and the user's explicit go-ahead)
     * before anything writes to it. Once per process. */
    private fun domainCensus() {
        if (domainCensusDone) return
        domainCensusDone = true
        thread(name = "gpu-domain-census") {
            try {
                val out = su(
                    "echo ==OPP==; cat /proc/gpufreq/gpufreq_opp_dump 2>/dev/null | head -80; " +
                        "echo ==GED==; ls /sys/kernel/ged/ /sys/kernel/ged/hal/ /sys/kernel/ged/parameters/ 2>/dev/null; " +
                        "echo ==PROC==; ls /proc/gpufreq/ /proc/gpufreqv2/ 2>/dev/null"
                ) ?: return@thread
                DiagLog.log("性能", "GPU 全域普查（只读）：\n" + out.take(6000))
            } catch (e: Exception) {
                DiagLog.log("性能", "GPU 全域普查异常：${e.message}")
            }
        }
    }

    /** v0.15.9 full-blood engage: parse the gpufreq working OPP
     * table, pin the TOP factory OPP (fix_target_opp_index), raise
     * the GED upbound to the same step, and keep the devfreq
     * performance write as the base layer. The table's raw head is
     * logged so the first field run itself verifies the parse.
     * Returns false BEFORE any gpufreq write when the table cannot
     * be parsed into a top step that beats the devfreq ceiling —
     * the caller then falls back to the plain boost. */
    private fun engageMax(app: Context, node: NodeInfo): Boolean {
        // v0.15.11 (research-driven rewrite; findings in
        // research_notes/dimensity-9300plus-gpu-freq-cap): this
        // kernel generation speaks GPUFreq **v2** — the control
        // directory is /proc/gpufreqv2; /proc/gpufreq simply does
        // not exist here, which is why the 0.15.9/0.15.10 recons
        // read "everything empty" (they chased the v1 ghost while
        // the GED nodes answered fine). v2 rules, consistent
        // across several open-source tools (Auriya, AZenith,
        // Seyud's MediaTek Mali GPU Governor): fix_target_opp_index
        // 0 = top OPP, -1 = release to auto. The devfreq node is a
        // dummy-governor facade; the real ceiling is imposed by
        // the gpufreq limiter stack (thermal / battery / power
        // budget), so gpufreq_status and limit_table are read into
        // the log on every engage — if the fix lands but the clock
        // still caps, the log shows which limiter is holding it.
        // GED HAL custom_boost/custom_upbound take LEVELS from
        // the bottom (0..total-1), NOT frequencies — the 0.15.9
        // plan's kHz write there was wrong-headed (it never
        // executed; the fuse held) — and in the commit path GED
        // still loses to the thermal limiter, so the GED levels
        // only widen the window; the v2 fix is the spearhead.
        val dump = su(
            "ls /proc/gpufreqv2/ 2>&1 | head -24; " +
                "for f in /proc/gpufreqv2/gpu_working_opp_table " +
                "${node.path}/available_frequencies " +
                "/proc/gpufreqv2/gpufreq_status " +
                "/proc/gpufreqv2/fix_target_opp_index " +
                "/proc/gpufreqv2/limit_table " +
                "/sys/kernel/ged/hal/custom_upbound_gpu_freq " +
                "/sys/kernel/ged/hal/custom_boost_gpu_freq " +
                "/sys/kernel/ged/hal/total_gpu_freq_level_count " +
                "/sys/kernel/ged/hal/current_freqency; do " +
                "echo \"==NODE \$f\"; cat \"\$f\" 2>&1 | head -c 2400; echo; done",
            timeoutMs = 12000
        ) ?: return false
        fun nodeText(path: String): String {
            val marker = "==NODE $path"
            val start = dump.indexOf(marker)
            if (start < 0) return ""
            val body = dump.substring(start + marker.length)
            val next = body.indexOf("==NODE ")
            return (if (next >= 0) body.substring(0, next) else body).trim()
        }
        val table = nodeText("/proc/gpufreqv2/gpu_working_opp_table")
            .takeIf { it.length > 8 && it.any { c -> c.isDigit() } }.orEmpty()
        val fixText = nodeText("/proc/gpufreqv2/fix_target_opp_index")
        val fixOrig = parseFixIdxText(fixText)?.toString() ?: "-1" // v0.15.99: store the PARSED index — the raw node text is a debug dump whose first line never re-parses at restore time, which silently forced every restore to -1 (audit GPU L1)
        val upbOrig = nodeText("/sys/kernel/ged/hal/custom_upbound_gpu_freq")
            .lines().firstOrNull()?.trim().orEmpty()
        val bstOrig = nodeText("/sys/kernel/ged/hal/custom_boost_gpu_freq")
            .lines().firstOrNull()?.trim().orEmpty()
        val totalLevels = nodeText("/sys/kernel/ged/hal/total_gpu_freq_level_count")
            .filter { it.isDigit() }.toIntOrNull() ?: -1
        val topLevel = if (totalLevels in 8..128) totalLevels - 1 else -1
        val limit = nodeText("/proc/gpufreqv2/limit_table")
            .replace('\n', ' ').take(300)
        val status = nodeText("/proc/gpufreqv2/gpufreq_status")
            .replace('\n', ' ').take(240)
        // v0.15.50: parse with the shared strict table parser
        // (audit B6) — the hand-rolled loop here used to accept
        // any line and guess which number was the frequency,
        // looser than the parser the census and smart engage
        // already trust.
        var topIdx = -1
        var topKhz = 0L
        val numRe = Regex("\\d+")
        for ((idx, khz) in PureParse.parseOppTable(table)) {
            if (khz > topKhz) {
                topKhz = khz
                topIdx = idx
            }
        }
        var topSrc = "OPP 表"
        if (topKhz <= 0L) {
            // v2 convention fallback: index 0 IS the top OPP on
            // GPUFreq v2; take the frequency itself from the
            // devfreq ladder (the one source that answered on
            // every field run so far).
            val hz = numRe.findAll(nodeText("${node.path}/available_frequencies"))
                .mapNotNull { it.value.toLongOrNull() }
                .filter { it in 100_000_000L..2_500_000_000L }
                .maxOrNull() ?: 0L
            if (hz > 0L) {
                topKhz = hz / 1000L
                topIdx = 0
                topSrc = "可用频率表+idx0 约定"
            }
        }
        DiagLog.log(
            "性能",
            "GPU 满血侦察（v2）：顶频=${if (topKhz > 0) "${topKhz}kHz idx=$topIdx（$topSrc）" else "解析失败"} " +
                "fix现值=$fixOrig upbound现值=$upbOrig boost现值=$bstOrig 总档数=$totalLevels\n" +
                "状态=$status\n限幅表=$limit\n" +
                "OPP 表（节选）：\n" + table.trim().take(1200) +
                if (topKhz <= 0) "\n侦察原文（节选）：\n" + dump.take(1600) else ""
        )
        // Gates: the v2 fix node itself must exist (a "No such
        // file" answer means this kernel is not v2 after all), and
        // the parsed top must clear the limiter-capped devfreq
        // ceiling this node advertises (Hz -> kHz) — anything
        // lower means the parse latched onto wrong numbers.
        val fixNodeLive = fixText.isNotBlank() &&
            !fixText.contains("No such file", ignoreCase = true)
        if (!fixNodeLive || topIdx < 0 || topKhz < node.maxFreq / 1000L) return false
        censusMaxFreqHz = maxOf(censusMaxFreqHz, topKhz * 1000L)
        if (Prefs.gpuBoostSaved(app) == null) {
            Prefs.setGpuBoostSaved(app, "${node.path}|${node.governor}|${node.minFreq}")
        }
        // v0.15.47: first-write-wins (audit B1, see engageSmart).
        if (Prefs.gpuMaxSaved(app) == null) {
            Prefs.setGpuMaxSaved(app, "v2|$fixOrig|$upbOrig|$bstOrig")
        }
        val devCmd = if ("performance" in node.governors) {
            "echo performance > ${node.path}/governor; "
        } else {
            "echo ${node.maxFreq} > ${node.path}/min_freq; "
        }
        val gedCmd = if (topLevel >= 0) {
            "echo $topLevel > /sys/kernel/ged/hal/custom_upbound_gpu_freq; " +
                "echo $topLevel > /sys/kernel/ged/hal/custom_boost_gpu_freq; "
        } else ""
        val cmd = devCmd + gedCmd +
            "echo $topIdx > /proc/gpufreqv2/fix_target_opp_index; " +
            "echo FIX=\$(cat /proc/gpufreqv2/fix_target_opp_index); " +
            "echo STATUS=\$(cat /proc/gpufreqv2/gpufreq_status | head -c 240 | tr '\n' ' '); " +
            "echo CUR=\$(cat /sys/kernel/ged/hal/current_freqency); " +
            "echo DCUR=\$(cat ${node.path}/cur_freq)"
        val out = su(cmd)
        // v0.15.47: verify the fix write landed before
        // committing (audit B4, same discipline as
        // engageSmart). On mismatch restore fix + GED levels
        // inline and decline — the devfreq side is covered by
        // the gpuBoostSaved record the plain fallback and
        // release() both honor.
        val fixBack = readFixIdx()
        if (fixBack != null && fixBack != topIdx) {
            val fixRestore = fixOrig.takeIf { it.matches(Regex("-?\\d{1,3}")) } ?: "-1"
            val upbRestore = upbOrig.takeIf { it.matches(Regex("\\d{1,3}")) }
            val bstRestore = bstOrig.takeIf { it.matches(Regex("\\d{1,3}")) }
            val restoreCmd = buildString {
                append("echo $fixRestore > /proc/gpufreqv2/fix_target_opp_index; ")
                if (topLevel >= 0 && upbRestore != null) {
                    append("echo $upbRestore > /sys/kernel/ged/hal/custom_upbound_gpu_freq; ")
                }
                if (topLevel >= 0 && bstRestore != null) {
                    append("echo $bstRestore > /sys/kernel/ged/hal/custom_boost_gpu_freq")
                }
            }
            su(restoreCmd)
            Prefs.setGpuMaxSaved(app, null)
            DiagLog.log(
                "性能",
                "GPU 满血：fix 回读不符（期望 $topIdx，回读 " +
                    "${fixBack ?: "失败"}），已还原，不接管"
            )
            return false
        }
        if (fixBack == null && !fixUnverifiableLogged) {
            fixUnverifiableLogged = true
            DiagLog.log("性能", "GPU 满血：fix 回读不可用，按写入结果接管")
        }
        engaged = true
        DiagLog.log(
            "性能",
            "GPU 满血已接管（v2）：目标顶频 ${topKhz}kHz（fix idx=$topIdx，$topSrc；GED 顶档 level=$topLevel）回读 " +
                (out?.replace('\n', ' ')?.trim() ?: "回读失败")
        )
        // v0.15.15: probe the real ceiling (user-ordered). Field
        // evidence says the commit clamps at OPP 28 / 1144 MHz
        // because Limiter 4 (THERMAL_AP, per the gpufreq_v2
        // source) caps it. The limiter table's set-syntax cannot
        // encode kHz values, so the only writable door is the
        // row's own switch: disable its CEILING side and watch
        // whether the commit (and Fmeter under load) breaks past
        // 1144 toward 1300+. Evidence-first: dump the full table
        // before touching anything; restore re-enables the row.
        probeCeilingLift(app)
        // v0.15.12: the engage readback fires ~1 s after the
        // writes, before DVFS settles under real load — the
        // first field run showed the GPU committed at idx 28
        // (1144 MHz) there, leaving open whether fix pins the
        // top (idx 0 / 1352 MHz) or merely lifts the ceiling.
        // A second readback ~5 s in, while the player is actually
        // working the GPU, settles the question in the log.
        thread(name = "gpu-max-recheck") {
            try {
                Thread.sleep(5_000)
                if (!engaged) return@thread
                val out2 = su(
                    "cat /proc/gpufreqv2/gpufreq_status 2>/dev/null | head -c 700; " +
                        "echo CUR=\$(cat /sys/kernel/ged/hal/current_freqency); " +
                        "echo DCUR=\$(cat ${node.path}/cur_freq)",
                    timeoutMs = 8000
                )
                if (out2 != null) {
                    DiagLog.log(
                        "性能",
                        "GPU 满血二次回读（接管后约 5 秒）：" +
                            out2.replace('\n', ' ').trim().take(600)
                    )
                }
            } catch (_: Exception) {}
        }
        return true
    }

    // ---------- v0.15.13 smart GPU scheduling ----------
    // The smart mode drives the SAME gpufreqv2 fix node as
    // full-blood, but to a COMPUTED index: the player activity
    // works out what the title actually needs (source size × fps
    // × shader-chain cost × interpolation, plus headroom) and the
    // arbiter there trims the target from attributed frame drops.
    // Design rules baked in from the DRS/DVFS co-design research:
    // the clock loop is SLOWER than the quality loops, steps up
    // are dwell-gated, and the system's own PPM ceiling (read out
    // of gpufreq_status) is treated as the ladder's real top —
    // when THERMAL_AP tightens it, we follow it down instead of
    // commanding into a clamp. GED levels are deliberately NOT
    // written here: the fix pin plus the PPM ceiling are the
    // operative constraints, and fewer moving parts restore
    // cleaner.

    @Volatile private var smartActive = false
    @Volatile private var smartLadder: List<Long> = emptyList()
    @Volatile private var smartTargetIdx = -1
    @Volatile private var smartCeilingIdx = -1
    @Volatile private var smartBusy = false

    // ---------- v0.15.34 Qualcomm (kgsl) executor ----------
    // The second platform under the same smart/full-blood
    // modes. Uperf's per-SoC configs settled the control
    // surface (research_notes/uperf-20261103): old AND new
    // Snapdragon GPUs are driven through the devfreq node's
    // min_freq/max_freq; the legacy /sys/class/kgsl pwrlevel
    // knobs appear in NO current scheduler and are NOT used.
    // The QC ladder is the node's own available_frequencies
    // (ascending kHz here — devfreq speaks Hz, converted at
    // read). Control is a min_freq FLOOR: the governor stays
    // the system's own (msm-adreno-tz respects the floor), and
    // max_freq is left to the system's thermal management in
    // smart mode — 智能不解除上限， same ruling as MTK.
    @Volatile private var smartQc = false
    @Volatile private var smartQcLadderKhz: List<Long> = emptyList()
    @Volatile private var smartQcTargetKhz = 0L
    @Volatile private var smartQcNodePath = ""
    @Volatile private var smartQcBusy = false

    fun smartActive(): Boolean = smartActive

    /** MTK: the pinned OPP index (0 = top). QC (v0.15.34): the
     * current rung's position in the ASCENDING kgsl ladder —
     * a display/forensics value only; QC arbitration works in
     * kHz space and the PPM-ceiling branch never fires there. */
    fun smartTargetIdx(): Int = if (smartQc) {
        smartQcLadderKhz.indexOf(smartQcTargetKhz)
    } else {
        smartTargetIdx
    }

    /** PPM ceiling index — an MTK-only object. QC has no
     * limiter-stack ceiling to follow (the ladder top IS the
     * ceiling), so this stays -1 there by design. */
    fun smartCeilingIdx(): Int = if (smartQc) -1 else smartCeilingIdx

    fun smartTargetKhz(): Long = if (smartQc) {
        smartQcTargetKhz
    } else {
        smartLadder.getOrNull(smartTargetIdx) ?: 0L
    }

    /** The ladder's top frequency (kHz) on whichever platform
     * the smart mode engaged. 0 when smart is inactive. */
    fun smartTopKhz(): Long = if (smartQc) {
        smartQcLadderKhz.lastOrNull() ?: 0L
    } else {
        smartLadder.maxOrNull() ?: 0L
    }

    /** The PPM ceiling as a frequency (kHz); -1 = no ceiling
     * object (QC, or not read yet on MTK). */
    fun smartCeilingKhz(): Long {
        if (smartQc) return -1L
        val c = smartCeilingIdx
        return if (c >= 0) smartLadder.getOrNull(c) ?: -1L else -1L
    }

    /** The rung [setSmartTargetKhz] would actually land on for
     * a requested [targetKhz] — lets the arbiters test "would
     * this step really move the clock" in kHz space on both
     * platforms. 0 when smart is inactive. */
    fun smartRungKhz(targetKhz: Long): Long {
        if (!smartActive) return 0L
        if (smartQc) return qcRungKhz(smartQcLadderKhz, targetKhz)
        val idx = idxForKhz(targetKhz)
        return if (idx >= 0) smartLadder.getOrNull(idx) ?: 0L else 0L
    }

    private fun nodeSection(dump: String, path: String): String {
        val marker = "==NODE $path"
        val start = dump.indexOf(marker)
        if (start < 0) return ""
        val body = dump.substring(start + marker.length)
        val next = body.indexOf("==NODE ")
        return (if (next >= 0) body.substring(0, next) else body).trim()
    }

    /** Cheapest OPP index whose frequency still covers
     * [targetKhz] (ties take the LAST duplicate — the working
     * table's top segment repeats the top frequency across many
     * indices). -1 when no ladder is loaded. */
    fun idxForKhz(targetKhz: Long): Int = PureParse.idxForKhz(smartLadder, targetKhz)

    /** Smart engage: recon the v2 surface, parse the FULL working
     * OPP ladder, persist originals, then pin a modest starting
     * rung — the player activity's feedforward replaces it with
     * the computed target as soon as the title is prepared.
     * Returns false BEFORE any write when the recon does not
     * check out (caller falls back to the plain boost). */
    private fun engageSmart(app: Context, node: NodeInfo): Boolean {
        val dump = su(
            "ls /proc/gpufreqv2/ 2>&1 | head -4; " +
                "for f in /proc/gpufreqv2/gpu_working_opp_table " +
                "/proc/gpufreqv2/gpufreq_status " +
                "/proc/gpufreqv2/fix_target_opp_index " +
                "/sys/kernel/ged/hal/total_gpu_freq_level_count; do " +
                "echo \"==NODE \$f\"; cat \"\$f\" 2>&1 | head -c 6000; echo; done",
            timeoutMs = 12000
        ) ?: return false
        val table = nodeSection(dump, "/proc/gpufreqv2/gpu_working_opp_table")
        val status = nodeSection(dump, "/proc/gpufreqv2/gpufreq_status")
        val fixText = nodeSection(dump, "/proc/gpufreqv2/fix_target_opp_index")
        val fixNodeLive = fixText.isNotBlank() &&
            !fixText.contains("No such file", ignoreCase = true)
        if (!fixNodeLive) return false
        val fixOrig = parseFixIdxText(fixText)?.toString() ?: "-1" // v0.15.99: store the PARSED index — the raw node text is a debug dump whose first line never re-parses at restore time, which silently forced every restore to -1 (audit GPU L1)
        val byIdx = PureParse.parseOppTable(table)
        val topIdxSeen = byIdx.keys.maxOrNull() ?: -1
        val ladder = (0..topIdxSeen).map { byIdx[it] ?: 0L }
        val ladderTopKhz = byIdx.values.maxOrNull() ?: 0L
        if (byIdx.size < 20 || ladderTopKhz < node.maxFreq / 1000L) return false
        smartLadder = ladder
        censusMaxFreqHz = maxOf(censusMaxFreqHz, ladderTopKhz * 1000L)
        smartCeilingIdx = PureParse.parseCeilingIdx(status)
        if (Prefs.gpuBoostSaved(app) == null) {
            Prefs.setGpuBoostSaved(app, "${node.path}|${node.governor}|${node.minFreq}")
        }
        // v0.15.47: first-write-wins — a record an earlier
        // engage already persisted holds the TRUE originals;
        // overwriting it here could archive an already-pinned
        // value as the "original" and make the takeover
        // permanent (audit B1). Same guard on all four slots.
        if (Prefs.gpuSmartSaved(app) == null) {
            Prefs.setGpuSmartSaved(app, "v2|$fixOrig")
        }
        val startIdx = idxForKhz(650_000L)
        val devCmd = if ("performance" in node.governors) {
            "echo performance > ${node.path}/governor; "
        } else {
            "echo ${node.maxFreq} > ${node.path}/min_freq; "
        }
        val out = su(
            devCmd +
                "echo $startIdx > /proc/gpufreqv2/fix_target_opp_index; " +
                "echo FIX=\$(cat /proc/gpufreqv2/fix_target_opp_index)"
        )
        // v0.15.47: verify the write landed before committing
        // any state (audit B4 — the QC branches always did;
        // the MTK side set engaged=true even when su() had
        // failed, then believed its own fiction all session).
        // On mismatch: restore the fix register inline and
        // decline, exactly like the QC branches.
        val fixBack = readFixIdx()
        if (fixBack != null && fixBack != startIdx) {
            val fixRestore = fixOrig.takeIf { it.matches(Regex("-?\\d{1,3}")) } ?: "-1"
            su("echo $fixRestore > /proc/gpufreqv2/fix_target_opp_index")
            Prefs.setGpuSmartSaved(app, null)
            DiagLog.log(
                "性能",
                "GPU 智能模式：fix 回读不符（期望 $startIdx，回读 " +
                    "${fixBack ?: "失败"}），已还原，不接管"
            )
            return false
        }
        if (fixBack == null && !fixUnverifiableLogged) {
            fixUnverifiableLogged = true
            DiagLog.log("性能", "GPU 智能模式：fix 回读不可用，按写入结果接管")
        }
        engaged = true
        smartActive = true
        smartTargetIdx = startIdx
        DiagLog.log(
            "性能",
            "GPU 智能模式已接管：阶梯 ${ladder.size} 档（顶 ${ladderTopKhz}kHz），" +
                "PPM 天花板 idx=${if (smartCeilingIdx >= 0) "$smartCeilingIdx" else "未读到"}，" +
                "起步定档 idx=$startIdx（${ladder.getOrNull(startIdx) ?: 0}kHz）回读 " +
                (out?.replace('\n', ' ')?.trim() ?: "回读失败")
        )
        return true
    }

    /** Move the smart pin. Fire-and-forget on a worker; a set
     * already in flight coalesces (the arbiter re-evaluates every
     * few seconds anyway). Every applied change is read back and
     * logged with its reason — the 回读 culture applies to the
     * schedule itself. */
    fun setSmartTarget(idx: Int, reason: String) {
        if (!smartActive) return
        val top = smartLadder.lastIndex
        if (top < 0) return
        val clamped = idx.coerceIn(0, top)
        if (clamped == smartTargetIdx || smartBusy) return
        smartBusy = true
        val gen = generation
        thread(name = "gpu-smart-set") {
            try {
                // v0.15.47: a release landed while this write was
                // queued — writing now would re-pin behind the
                // restore's back with the recovery record already
                // cleared (audit B3).
                if (gen != generation) return@thread
                val out = su(
                    "echo $clamped > /proc/gpufreqv2/fix_target_opp_index; " +
                        "cat /proc/gpufreqv2/gpufreq_status 2>/dev/null | head -c 500",
                    timeoutMs = 8000
                )
                // v0.15.47: commit the target only when the fix
                // register reads back what was written (audit
                // B4); on mismatch the old target stands and a
                // later window retries.
                val fixBack = readFixIdx()
                if (fixBack != null && fixBack != clamped) {
                    DiagLog.log(
                        "性能",
                        "智能调度定档失败：目标 idx $clamped 回读不符" +
                            "（${fixBack ?: "回读失败"}），保持 idx $smartTargetIdx"
                    )
                    return@thread
                }
                if (fixBack == null && !fixUnverifiableLogged) {
                    fixUnverifiableLogged = true
                    DiagLog.log("性能", "智能调度：fix 回读不可用，按写入结果记账")
                }
                smartTargetIdx = clamped
                val ceil = out?.let {
                    Regex("LimitIndex:\\s*(\\d+)").find(it)
                        ?.groupValues?.get(1)?.toIntOrNull()
                }
                if (ceil != null && ceil in 0..64) smartCeilingIdx = ceil
                val fmeter = out?.let {
                    Regex("FmeterFreq:\\s*(\\d+)").find(it)
                        ?.groupValues?.get(1)
                }
                DiagLog.log(
                    "性能",
                    "智能调度定档：idx $clamped（${smartLadder.getOrNull(clamped) ?: 0}kHz）— $reason" +
                        (fmeter?.let { "；现读 Fmeter ${it}kHz" } ?: "")
                )
            } catch (_: Exception) {
            } finally {
                smartBusy = false
            }
        }
    }

    /** v0.15.34: the kHz-space dispatch both player arbiters
     * use. MTK converts through the OPP ladder (idxForKhz —
     * behavior identical to the pre-0.15.34 idx calls); QC maps
     * onto the kgsl ladder's smallest covering rung and writes
     * it as the devfreq min_freq floor. */
    fun setSmartTargetKhz(khz: Long, reason: String) {
        if (!smartActive) return
        if (smartQc) {
            setSmartTargetQc(khz, reason)
            return
        }
        val idx = idxForKhz(khz)
        if (idx >= 0) setSmartTarget(idx, reason)
    }

    /** The QC platform test: the censused node IS the kgsl 3D
     * core (name carries "kgsl-3d0"; the SoC address prefix
     * varies — 5000000. on SD845, 3d00000. on 8 Gen — so the
     * node is matched by enumeration in census(), never by a
     * hardcoded path). */
    private fun isQcNode(node: NodeInfo): Boolean =
        node.path.contains("kgsl-3d0", ignoreCase = true)

    /** True when this kernel speaks GPUFreq v2 — the MTK
     * executor owns such devices and the QC branch must not
     * engage (belt-and-braces behind the kgsl node test: an
     * MTK device has no kgsl node to begin with). */
    private fun gpufreqV2Live(): Boolean =
        su("[ -e /proc/gpufreqv2/fix_target_opp_index ] && echo Y || echo N")
            ?.trim() == "Y"

    /** The QC ladder: the node's available_frequencies as
     * ascending, deduplicated kHz. Soundness gate (recon
     * discipline, same as MTK's): at least 4 rungs and a top
     * of at least 300 MHz, else null — the caller declines to
     * the plain boost rather than scheduling on a ladder it
     * cannot trust. */
    private fun qcLadderKhz(node: NodeInfo): List<Long>? {
        val out = su("cat ${node.path}/available_frequencies") ?: return null
        val hz = out.split(Regex("\\s+"))
            .mapNotNull { it.trim().toLongOrNull() }
            .filter { it in 100_000_000L..2_500_000_000L }
        val ladder = hz.distinct().sorted().map { it / 1000L }
        if (ladder.size < 4 || ladder.last() < 300_000L) return null
        return ladder
    }

    /** Smallest rung that still covers [targetKhz]; requests
     * above the ladder cap at the top rung. */
    private fun qcRungKhz(ladderKhz: List<Long>, targetKhz: Long): Long {
        if (ladderKhz.isEmpty()) return 0L
        return ladderKhz.firstOrNull { it >= targetKhz } ?: ladderKhz.last()
    }

    /** Smart engage, QC branch: persist the node's originals,
     * then raise min_freq to the same modest starting rung the
     * MTK side uses (650 MHz mapped onto the ladder) — the
     * arbiter's feedforward replaces it once the title is
     * prepared. Governor and max_freq are deliberately NOT
     * written. Any write/readback failure restores inline and
     * returns false (no half-engaged state). */
    private fun engageSmartQc(app: Context, node: NodeInfo): Boolean {
        if (!isQcNode(node)) return false
        if (gpufreqV2Live()) return false
        val ladder = qcLadderKhz(node)
        if (ladder == null) {
            DiagLog.log(
                "性能",
                "GPU 智能模式（QC）：${node.path} 频率表不合格（档数/顶频未过门槛），不接管"
            )
            return false
        }
        censusMaxFreqHz = maxOf(censusMaxFreqHz, ladder.last() * 1000L)
        // v0.15.47: first-write-wins (audit B1, see engageSmart).
        if (Prefs.gpuSmartQcSaved(app) == null) {
            Prefs.setGpuSmartQcSaved(
                app, "${node.path}|${node.governor}|${node.minFreq}|${node.maxFreq}"
            )
        }
        val startKhz = qcRungKhz(ladder, 650_000L)
        val out = su(
            "echo ${startKhz * 1000L} > ${node.path}/min_freq; " +
                "echo MIN=\$(cat ${node.path}/min_freq); " +
                "echo CUR=\$(cat ${node.path}/cur_freq)"
        )
        val minBack = out?.let {
            Regex("MIN=(\\d+)").find(it)?.groupValues?.get(1)?.toLongOrNull()
        }
        if (minBack != startKhz * 1000L) {
            // Write did not land (or landed elsewhere): restore
            // the original floor inline and decline.
            su("echo ${node.minFreq} > ${node.path}/min_freq")
            Prefs.setGpuSmartQcSaved(app, null)
            DiagLog.log(
                "性能",
                "GPU 智能模式（QC）：min_freq 回读不符（期望 ${startKhz * 1000L}，回读 " +
                    "${minBack ?: "失败"}），已还原，不接管"
            )
            return false
        }
        smartQcLadderKhz = ladder
        smartQcNodePath = node.path
        smartQcTargetKhz = startKhz
        smartQc = true
        smartActive = true
        engaged = true
        DiagLog.log(
            "性能",
            "GPU 智能模式已接管（QC）：节点 ${node.path}，阶梯 ${ladder.size} 档" +
                "（顶 ${ladder.last()}kHz），起步定档 ${startKhz}kHz（min_freq 地板，" +
                "governor/max_freq 不动）回读 " +
                (out?.replace('\n', ' ')?.trim() ?: "回读失败")
        )
        return true
    }

    /** Move the QC smart floor. Same coalescing + readback +
     * logging discipline as the MTK pin: QC's cur_freq is a
     * REAL reading (the kgsl devfreq node is no facade), so
     * the applied rung is verified against it in the log. */
    private fun setSmartTargetQc(khz: Long, reason: String) {
        val rung = qcRungKhz(smartQcLadderKhz, khz)
        if (rung <= 0L || rung == smartQcTargetKhz || smartQcBusy) return
        val path = smartQcNodePath
        if (!NODE_PATH.matches(path)) return
        smartQcBusy = true
        val gen = generation
        thread(name = "gpu-smart-set-qc") {
            try {
                // v0.15.47: generation check, same as the MTK
                // set path (audit B3).
                if (gen != generation) return@thread
                val out = su(
                    "echo ${rung * 1000L} > $path/min_freq; " +
                        "echo MIN=\$(cat $path/min_freq); " +
                        "echo CUR=\$(cat $path/cur_freq)",
                    timeoutMs = 8000
                )
                val minBack = out?.let {
                    Regex("MIN=(\\d+)").find(it)?.groupValues?.get(1)?.toLongOrNull()
                }
                if (minBack == rung * 1000L) {
                    smartQcTargetKhz = rung
                    val cur = out?.let {
                        Regex("CUR=(\\d+)").find(it)?.groupValues?.get(1)
                    }
                    DiagLog.log(
                        "性能",
                        "智能调度定档：${rung}kHz（QC min_freq）— $reason" +
                            (cur?.let { "；现读 cur ${it.toLongOrNull()?.div(1000L)}kHz" } ?: "")
                    )
                } else {
                    DiagLog.log(
                        "性能",
                        "智能调度定档失败（QC）：目标 ${rung}kHz 回读不符" +
                            "（${minBack ?: "回读失败"}），保持 ${smartQcTargetKhz}kHz"
                    )
                }
            } catch (_: Exception) {
            } finally {
                smartQcBusy = false
            }
        }
    }

    /** Full-blood engage, QC branch: pin BOTH devfreq rails
     * to the ladder top (max first, so the floor never asks
     * above the ceiling mid-write). Governor untouched — with
     * min == max the governor has no range left to govern.
     * Verified by readback; any mismatch restores inline. */
    private fun engageMaxQc(app: Context, node: NodeInfo): Boolean {
        if (!isQcNode(node)) return false
        if (gpufreqV2Live()) return false
        val ladder = qcLadderKhz(node)
        if (ladder == null) {
            DiagLog.log(
                "性能",
                "GPU 满血（QC）：${node.path} 频率表不合格（档数/顶频未过门槛），不接管"
            )
            return false
        }
        censusMaxFreqHz = maxOf(censusMaxFreqHz, ladder.last() * 1000L)
        // v0.15.47: first-write-wins (audit B1, see engageSmart).
        if (Prefs.gpuMaxQcSaved(app) == null) {
            Prefs.setGpuMaxQcSaved(
                app, "${node.path}|${node.governor}|${node.minFreq}|${node.maxFreq}"
            )
        }
        val topHz = ladder.last() * 1000L
        val out = su(
            "echo $topHz > ${node.path}/max_freq; " +
                "echo $topHz > ${node.path}/min_freq; " +
                "echo MIN=\$(cat ${node.path}/min_freq); " +
                "echo MAX=\$(cat ${node.path}/max_freq); " +
                "echo CUR=\$(cat ${node.path}/cur_freq)"
        )
        val minBack = out?.let {
            Regex("MIN=(\\d+)").find(it)?.groupValues?.get(1)?.toLongOrNull()
        }
        val maxBack = out?.let {
            Regex("MAX=(\\d+)").find(it)?.groupValues?.get(1)?.toLongOrNull()
        }
        if (minBack != topHz || maxBack != topHz) {
            su(
                "echo ${node.minFreq} > ${node.path}/min_freq; " +
                    "echo ${node.maxFreq} > ${node.path}/max_freq"
            )
            Prefs.setGpuMaxQcSaved(app, null)
            DiagLog.log(
                "性能",
                "GPU 满血（QC）：顶档回读不符（MIN=${minBack ?: "失败"} MAX=" +
                    "${maxBack ?: "失败"}，期望 $topHz），已还原，不接管"
            )
            return false
        }
        engaged = true
        DiagLog.log(
            "性能",
            "GPU 满血已接管（QC）：节点 ${node.path} min/max 钉顶 ${ladder.last()}kHz" +
                "（governor 不动）回读 " +
                (out?.replace('\n', ' ')?.trim() ?: "回读失败")
        )
        return true
    }

    /** Undo the QC smart engage: the only file it ever wrote
     * is min_freq, so the original floor is all that comes
     * back. No-op when no record exists. */
    private fun restoreSmartQc(app: Context) {
        val saved = Prefs.gpuSmartQcSaved(app) ?: return
        smartQc = false
        smartActive = false
        thread(name = "gpu-smart-qc-release") {
            try {
                val parts = saved.split("|")
                if (parts.size == 4 && NODE_PATH.matches(parts[0])) {
                    val path = parts[0]
                    val min = parts[2].toLongOrNull()
                    if (min != null) {
                        val out = su(
                            "echo $min > $path/min_freq; " +
                                "echo MIN=\$(cat $path/min_freq)"
                        )
                        DiagLog.log(
                            "性能",
                            "GPU 智能模式（QC）已解除：" +
                                (out?.replace('\n', ' ')?.trim() ?: "回读失败")
                        )
                    }
                }
            } catch (e: Exception) {
                DiagLog.log("性能", "GPU 智能模式（QC）解除异常：${e.message}")
            } finally {
                Prefs.setGpuSmartQcSaved(app, null)
            }
        }
    }

    /** Undo the QC full-blood engage: floor first, then the
     * ceiling (the engage order reversed). No-op when no
     * record exists. */
    private fun restoreMaxQc(app: Context) {
        val saved = Prefs.gpuMaxQcSaved(app) ?: return
        thread(name = "gpu-max-qc-release") {
            try {
                val parts = saved.split("|")
                if (parts.size == 4 && NODE_PATH.matches(parts[0])) {
                    val path = parts[0]
                    val min = parts[2].toLongOrNull()
                    val max = parts[3].toLongOrNull()
                    val cmd = buildString {
                        if (min != null) append("echo $min > $path/min_freq; ")
                        if (max != null) append("echo $max > $path/max_freq; ")
                        append("echo MIN=\$(cat $path/min_freq); ")
                        append("echo MAX=\$(cat $path/max_freq)")
                    }
                    val out = su(cmd)
                    DiagLog.log(
                        "性能",
                        "GPU 满血（QC）已解除：" +
                            (out?.replace('\n', ' ')?.trim() ?: "回读失败")
                    )
                }
            } catch (e: Exception) {
                DiagLog.log("性能", "GPU 满血（QC）解除异常：${e.message}")
            } finally {
                Prefs.setGpuMaxQcSaved(app, null)
            }
        }
    }

    /** Undo the smart mode's fix write from its persisted
     * original. No-op when no record exists. */
    private fun restoreSmart(app: Context) {
        val saved = Prefs.gpuSmartSaved(app) ?: return
        smartActive = false
        thread(name = "gpu-smart-release") {
            try {
                val fixRaw = saved.removePrefix("v2|").trim()
                val fix = fixRaw.takeIf { it.matches(Regex("-?\\d{1,3}")) } ?: "-1"
                val out = su(
                    "echo $fix > /proc/gpufreqv2/fix_target_opp_index; " +
                        "echo FIX=\$(cat /proc/gpufreqv2/fix_target_opp_index)"
                )
                DiagLog.log(
                    "性能",
                    "GPU 智能模式已解除：" +
                        (out?.replace('\n', ' ')?.trim() ?: "回读失败")
                )
            } catch (e: Exception) {
                DiagLog.log("性能", "GPU 智能模式解除异常：${e.message}")
            } finally {
                Prefs.setGpuSmartSaved(app, null)
            }
        }
    }

    /** v0.15.15 ceiling probe (see the call site in engageMax):
     * dump the full limiter table, disable Limiter 4's ceiling
     * side via its switch, read everything back, and upgrade the
     * saved record to v3 so release() re-enables the row. Any
     * failure leaves plain full-blood running — the probe never
     * blocks the mode it rides on. A 30 s recheck watches for the
     * thermal stack re-asserting the cap. */
    private fun probeCeilingLift(app: Context) {
        try {
            val before = su(
                "cat /proc/gpufreqv2/limit_table 2>/dev/null", timeoutMs = 8000
            ) ?: return
            DiagLog.log("性能", "满血探上限：限幅表原样（动手前）：\n" + before.take(3200))
            val hasRow4 = before.lines().any {
                val t = it.trimStart()
                t.startsWith("4 ") || t.startsWith("4\t")
            }
            if (!hasRow4) {
                DiagLog.log("性能", "满血探上限：限幅表未见 4 号行，放弃本次探测")
                return
            }
            // v0.15.99: record the lift in the archive BEFORE the
            // write lands (audit GPU M1). The old order — write,
            // then upgrade — lost the record whenever su timed out
            // after executing, or the process died between the two
            // steps: the archive stayed v2, restore never re-enabled
            // Limiter 4's ceiling side, and the thermal cap stayed
            // off until reboot with nothing on record. Recording
            // first is the safe direction: if the write never lands,
            // restore's 'switch 4 1 1' simply re-asserts the row's
            // default enabled state.
            val saved = Prefs.gpuMaxSaved(app)
            if (saved != null && saved.startsWith("v2|")) {
                Prefs.setGpuMaxSaved(app, saved.replaceFirst("v2|", "v3|") + "|1")
            }
            val out = su(
                "echo 'switch 4 0 1' > /proc/gpufreqv2/limit_table; " +
                    "echo ==AFTER==; cat /proc/gpufreqv2/limit_table 2>/dev/null | head -c 1600; " +
                    "echo ==STATUS==; cat /proc/gpufreqv2/gpufreq_status 2>/dev/null | head -c 600",
                timeoutMs = 8000
            ) ?: return
            DiagLog.log(
                "性能",
                "满血探上限：已关 Limiter 4（THERMAL_AP）上限侧，回读：\n" +
                    out.replace('\n', ' ').trim().take(1500)
            )
            thread(name = "gpu-max-probe-recheck") {
                try {
                    Thread.sleep(30_000)
                    if (!engaged) return@thread
                    val out2 = su(
                        "cat /proc/gpufreqv2/gpufreq_status 2>/dev/null | head -c 700; " +
                            "echo LT=\$(cat /proc/gpufreqv2/limit_table 2>/dev/null | head -c 900 | tr '\n' ' ')",
                        timeoutMs = 8000
                    )
                    if (out2 != null) {
                        DiagLog.log(
                            "性能",
                            "满血探上限 30 秒回读（天花板是否被写回、Fmeter 是否破 1144）：" +
                                out2.replace('\n', ' ').trim().take(900)
                        )
                    }
                } catch (_: Exception) {
                }
            }
        } catch (e: Exception) {
            DiagLog.log("性能", "满血探上限异常（满血照常）：${e.message}")
        }
    }

    /** Undo the full-blood writes (v2 fix index + GED boost and
     * upbound levels) from the persisted originals. No-op when no
     * record exists. */

    private fun restoreMax(app: Context) {
        val saved = Prefs.gpuMaxSaved(app) ?: return
        thread(name = "gpu-max-release") {
            try {
                val parts = saved.split("|")
                // v0.15.11 record: "v2|<fix>|<upbound level>|<boost
                // level>". The 0.15.9-era "<fix>|<upbound kHz>"
                // record never actually persisted behind a
                // successful engage in the field (the recon fuse
                // blew first every time); it is still parsed
                // defensively, and a kHz-shaped upbound is NOT
                // replayed into the level-based GED node.
                val isV2 = parts.getOrNull(0) == "v2" || parts.getOrNull(0) == "v3"
                // v0.15.15: a v3 record's 5th field marks the
                // ceiling probe having lifted Limiter 4's cap —
                // release re-enables that row's ceiling side.
                val lifted = parts.getOrNull(0) == "v3" && parts.getOrNull(4) == "1"
                val fixRaw = if (isV2) parts.getOrNull(1) else parts.getOrNull(0)
                val upbRaw = if (isV2) parts.getOrNull(2) else parts.getOrNull(1)
                val bstRaw = if (isV2) parts.getOrNull(3) else null
                val fix = fixRaw?.trim()
                    ?.takeIf { it.matches(Regex("-?\\d{1,3}")) } ?: "-1"
                val upb = upbRaw?.trim()
                    ?.takeIf { it.matches(Regex("\\d{1,3}")) }
                val bst = bstRaw?.trim()
                    ?.takeIf { it.matches(Regex("\\d{1,3}")) }
                val cmd = buildString {
                    if (lifted) {
                        append("echo 'switch 4 1 1' > /proc/gpufreqv2/limit_table; ")
                    }
                    append("echo $fix > /proc/gpufreqv2/fix_target_opp_index; ")
                    if (upb != null) {
                        append("echo $upb > /sys/kernel/ged/hal/custom_upbound_gpu_freq; ")
                    }
                    if (bst != null) {
                        append("echo $bst > /sys/kernel/ged/hal/custom_boost_gpu_freq; ")
                    }
                    append("echo FIX=\$(cat /proc/gpufreqv2/fix_target_opp_index); ")
                    append("echo UPB=\$(cat /sys/kernel/ged/hal/custom_upbound_gpu_freq); ")
                    append("echo BST=\$(cat /sys/kernel/ged/hal/custom_boost_gpu_freq)")
                }
                val out = su(cmd)
                DiagLog.log(
                    "性能",
                    "GPU 满血已解除：" + (out?.replace('\n', ' ')?.trim() ?: "回读失败")
                )
            } catch (e: Exception) {
                DiagLog.log("性能", "GPU 满血解除异常：${e.message}")
            } finally {
                Prefs.setGpuMaxSaved(app, null)
            }
        }
    }


    /** Player-exit release: ownership-counted (v0.15.47,
     * audit B2) — the teardown runs only when the LAST live
     * player activity lets go, so an in-player kernel switch
     * keeps the mode across the switch. */
    fun release(context: Context) = releaseCounted(context, force = false)

    /** The settings page's switch-off: tears down regardless
     * of player ownership. */
    fun releaseAll(context: Context) = releaseCounted(context, force = true)

    private fun releaseCounted(context: Context, force: Boolean) {
        val teardown = synchronized(engageLock) {
            if (force) {
                owners = 0
                true
            } else {
                owners = maxOf(0, owners - 1)
                owners == 0
            }
        }
        if (!teardown) return
        // v0.15.47: invalidate in-flight smart-target writes
        // BEFORE the restores spawn (audit B3).
        generation++
        val app = context.applicationContext
        restoreSmart(app)
        restoreSmartQc(app)
        restoreMax(app)
        restoreMaxQc(app)
        val saved = Prefs.gpuBoostSaved(app)
        if (saved == null) {
            engaged = false
            return
        }
        thread(name = "gpu-boost-release") {
            try {
                val parts = saved.split("|")
                if (parts.size == 3 && NODE_PATH.matches(parts[0])) {
                    val path = parts[0]
                    val gov = parts[1].filter {
                        it.isLetterOrDigit() || it == '_' || it == '-'
                    }
                    val min = parts[2].toLongOrNull()
                    val cmd = buildString {
                        if (gov.isNotEmpty()) append("echo $gov > $path/governor; ")
                        if (min != null) append("echo $min > $path/min_freq; ")
                        append("echo GOV=\$(cat $path/governor); ")
                        append("echo MIN=\$(cat $path/min_freq)")
                    }
                    val out = su(cmd)
                    DiagLog.log(
                        "性能",
                        "GPU 高频已恢复原值：" +
                            (out?.replace('\n', ' ')?.trim() ?: "回读失败")
                    )
                }
            } catch (e: Exception) {
                DiagLog.log("性能", "GPU 高频恢复异常：${e.message}")
            } finally {
                Prefs.setGpuBoostSaved(app, null)
                engaged = false
            }
        }
    }

    /** App-start crash recovery: a saved-originals record with no
     * live player means the previous session died mid-takeover. */
    fun recoverIfNeeded(context: Context) {
        if (engaged) return
        if (Prefs.gpuBoostSaved(context) != null || Prefs.gpuMaxSaved(context) != null ||
            Prefs.gpuSmartSaved(context) != null ||
            Prefs.gpuSmartQcSaved(context) != null || Prefs.gpuMaxQcSaved(context) != null
        ) {
            DiagLog.log("性能", "GPU 高频：发现上次未恢复的接管记录，启动时恢复")
            // v0.15.47: startup recovery is a forced teardown —
            // it must not be gated by the ownership count.
            releaseAll(context)
        }
    }
}

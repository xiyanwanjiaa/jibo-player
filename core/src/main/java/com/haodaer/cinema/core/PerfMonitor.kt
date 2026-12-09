package com.haodaer.cinema.core

import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.net.TrafficStats
import android.os.BatteryManager
import android.os.Build
import android.os.Process
import android.os.SystemClock
import java.io.File

/**
 * Performance sampling (v0.9), modeled on the open-source vtools
 * (helloklf/vtools) FloatMonitor implementation — CpuLoadUtils /
 * CpuFrequencyUtils read /proc/stat deltas and per-core scaling_cur_freq;
 * GpuUtils probes a multi-vendor GPU node candidate table where the first
 * readable node wins and is cached. Net speed follows the mrrobot97/
 * NetSpeed TrafficStats delta method, but scoped to this app's UID
 * (TrafficStats.getUidRxBytes) instead of the whole device.
 *
 * Every read is individually try-caught: an unreadable node (SELinux on
 * HyperOS / Dimensity commonly blocks cpufreq and GED nodes for
 * unprivileged apps) degrades only that one metric to null — never a
 * fabricated number.
 */
class PerfSampler(context: Context) {
    private val appContext = context.applicationContext
    private val batteryManager =
        appContext.getSystemService(Context.BATTERY_SERVICE) as? BatteryManager

    data class BatterySnap(
        val levelPct: Int,
        val currentMa: Int?,
        val tempC: Float?,
        val voltageMv: Int?,
        val charging: Boolean
    )

    data class Snap(
        val cpuTotalPct: Int?,
        /** True when /proc/stat itself could not be read at all (SELinux),
         * as opposed to read-but-no-delta-yet. Lets the UI say honestly
         * that the whole-device figure is system-restricted. */
        val cpuTotalBlocked: Boolean,
        /** takke/cpustats-style frequency-estimated whole-device load,
         * used only when /proc/stat is unavailable; UI must label it 估算. */
        val cpuFreqEstPct: Int?,
        val appCpuPct: Int?,
        val freqsKhz: List<Long?>,
        val gpuLoadPct: Int?,
        val gpuLoadNode: String?,
        val gpuFreqMhz: Int?,
        /** Display-layer GPU frequency, derived in sample():
         * the live [gpuFreqMhz] when one was read, else the last
         * live reading held for up to 5 s, else — while the smart
         * GPU scheduler is engaged — its pinned target, flagged
         * by [gpuFreqDisplayTarget]. A target is a SETTING, not a
         * measurement: the UI labels it （定档） and must never
         * badge it √. [gpuFreqMhz] itself is never rewritten —
         * Bench averages, power records and the arbiter keep
         * consuming the raw measurement. */
        val gpuFreqDisplayMhz: Int? = null,
        val gpuFreqDisplayTarget: Boolean = false,
        val battery: BatterySnap?,
        val netBytesPerSec: Long?,
        /** v0.14 thermal sweep: class -> hottest temp °C. Classes:
         * SoC / CPU / GPU / 外壳 (battery temperature stays in
         * [battery] — it comes from BatteryManager). Empty when no
         * zone was readable. */
        val thermals: Map<String, Float> = emptyMap(),
        /** v0.14: this sample's restricted values (whole-device CPU,
         * GPU, thermals) came through the root channel — the UI can
         * label them 真值 instead of estimates / restricted. */
        val rootBacked: Boolean = false,
        /** v0.14.2: per-field provenance — a root batch that only
         * partially succeeded marks ONLY the fields it actually
         * delivered, so the UI never has to choose between
         * all-真值 and all-估算/不可读. */
        val cpuRootBacked: Boolean = false,
        val gpuRootBacked: Boolean = false,
        val thermalsRootBacked: Boolean = false,
        /** v0.14.2: per-core busy % from the cpuN lines of the SAME
         * /proc/stat read (direct or root batch — identical parser,
         * identical deltas). Null per core until two reads exist. */
        val corePcts: List<Int?> = emptyList(),
        /** v0.14.2: core indices grouped into clusters by equal
         * cpuinfo_max_freq (cluster cores are consecutive); one
         * group in core order when clusters can't be told apart. */
        val coreGroups: List<List<Int>> = emptyList(),
        /** v0.15.13: the gpufreq PPM ceiling (LimitIndex) parsed
         * from the same gpufreqv2 status text as the frequency
         * meter — the limiter stack's current cap on the GPU OPP
         * index (THERMAL_AP & friends). The smart GPU scheduler
         * treats it as its ladder's effective top and as its
         * earliest heat signal. Null when unreadable. */
        val ppmCeilingIdx: Int? = null,
        /** v0.15.19: per-metric truth verdicts from the device
         * capability profile (DeviceProfile census): the value
         * came from the profile's winning source AND that source
         * earned cross-validation / liveness. The HUD's √ follows
         * these, not the blanket root-backed flag. Before a
         * profile exists they mirror gpuRootBacked (the legacy
         * semantics), so a fresh install's HUD is unchanged. */
        val gpuFreqVerified: Boolean = false,
        val gpuLoadVerified: Boolean = false
    )

    // Delta baselines (null until the first sample).
    private var lastCpuTotal: Long = -1
    private var lastCpuIdle: Long = -1
    // v0.14.2: per-core delta baselines + latest per-core busy %.
    private var lastCoreTotals: LongArray? = null
    private var lastCoreIdles: LongArray? = null
    @Volatile private var lastCorePcts: List<Int?> = emptyList()
    @Volatile private var coreGroupsCache: List<List<Int>>? = null
    private var lastAppTicks: Long = -1
    private var lastAppTimeMs: Long = -1
    private var lastRxBytes: Long = -1
    private var lastRxTimeMs: Long = -1

    // v0.14.5: GPU thermal-zone selection state — see
    // applyGpuZoneRule. The zone the Frozen prefix lock picks on
    // the user's device (mtktsgpu) proved to be a stuck constant
    // (87.8 °C across three different loads, to the decimal), so
    // the DISPLAYED zone is now chosen by liveness, not by name
    // alone. Sampling itself is untouched.
    private var gpuCensusLogged = false
    private var gpuZoneIndex = 0
    private var gpuZoneValue: Float? = null
    private var gpuZoneStillCount = 0
    private var gpuZoneSocMoved = false
    private var gpuZoneExhausted = false
    private var gpuRuleSocPrev: Float? = null

    // v0.14.6: display-level GPU supervision state — see
    // superviseDisplayedGpu. The zone rule only watches gpu-named
    // ZONES; on the user's device every such zone is a dead
    // sentinel (-274000), so the GPU value on screen actually comes
    // from the thermal-HAL fill, which the zone rule never sees —
    // that is how the constant 87.8 °C shipped unsuspected. This
    // second pass watches the FINAL displayed value, any source.
    private var gpuDispValue: Float? = null
    private var gpuDispStillCount = 0
    private var gpuDispSocMoved = false
    private var gpuDispSocPrev: Float? = null
    private var gpuDispFakeValue: Float? = null
    // Persisted fake verdict (Prefs gpu_fake_temp_saved),
    // preloaded one-shot per sampler into a PENDING state: a
    // new session must fast-re-verify it (the first 3 displayed
    // GPU samples all equal to the archived fake) before
    // suppression re-activates — a genuine temperature can also
    // sit still briefly under load, so an archived constant is
    // never trusted blind from sample one.
    private var gpuFakeTempPreloaded = false
    private var gpuDispFakePending: Float? = null
    private var gpuDispFakePendingSeen = 0

    // SoC-zone cross-check state (v0.15.37, Motorola XT2125-4
    // field case): the zone the fold names "SoC" can be a dummy
    // pinned near 100 °C while every CPU zone reads 35–45 °C —
    // and everything downstream (HUD, the SR thermal rung, the
    // bench) believes it. Conviction is by DISAGREEMENT, not by
    // stillness: SoC running >25 °C above the hottest CPU zone
    // for 3 consecutive samples is not a thermal state a phone
    // die can be in. While convicted, the CPU reading stands in
    // for SoC; clearing the verdict takes a sustained plausible
    // run (see socFakeSinceMs below). The persisted slot (Prefs soc_fake_saved) re-applies
    // the verdict from a later session's first sample.
    private var socFakePreloaded = false
    private var socFakeActive = false
    private var socImplausibleStreak = 0
    private var socPlausibleStreak = 0
    // v0.15.50 (audit F2): when the current conviction began.
    // Healing used to take 3 plausible samples — a fake that
    // DRIFTS (a BCL percentage sagging with the battery) could
    // wander back inside the 25 °C band, heal, drift out and
    // re-convict forever. A verdict now needs 30 consecutive
    // plausible samples AND 60 s standing before it clears.
    private var socFakeSinceMs = 0L

    // GPU frequency DISPLAY hold state — see sample(). The
    // gpufreqv2 Fmeter batch read drops roughly half its samples
    // under churn, so the raw per-sample value flickers null and
    // the HUD flashed 不可读 between real readings; the display
    // layer holds the last live reading briefly instead.
    private var lastLiveGpuFreqMhz: Int? = null
    private var lastLiveGpuFreqAtMs: Long = 0L

    @Volatile private var gpuLoadPath: String? = null
    @Volatile private var gpuPathProbed = false
    @Volatile private var gpuFreqPath: String? = null
    @Volatile private var gpuFreqProbed = false
    @Volatile private var capacityMah: Double? = null
    @Volatile private var capacityProbed = false

    companion object {
        /**
         * GPU load/freq candidate tables live in RootReader (the
         * read-only whitelist) since v0.14, so the direct-probe path
         * and the root path try exactly the same nodes in the same
         * order and can never drift apart.
         */
        private val GPU_LOAD_PATHS = RootReader.GPU_LOAD_PATHS
        private val GPU_FREQ_PATHS = RootReader.GPU_FREQ_PATHS

        private const val CLK_TCK = 100.0 // Android ARM standard

        // --------------------------------------------------------------
        // v0.14 thermal-zone classification (DevCheck-style sweep:
        // read every zone's type + temp, bucket by type name, show
        // what's readable, hide what isn't — never fabricate).
        //
        // zone type (raw)                -> class
        //   contains "gpu"               -> GPU   (mtktsgpu, gpu-thermal…)
        //   contains "cpu"/"cluster"/"cpuss" -> CPU (mtktscpu, cpu-thermal…)
        //   contains "skin"/"shell"/"front"  -> 外壳 (skin-thermal…)
        //   contains "soc"/"tsens"/"mtktsap" -> SoC (soc-thermal, tsens…)
        //   contains "battery"/"batt"/"charger"  -> (skipped: BatteryManager owns it)
        //   anything else                -> (skipped)
        // Several zones in one class: the HOTTEST wins (the class is
        // only as cool as its hottest sensor).
        // --------------------------------------------------------------
        fun thermalClassOf(type: String): String? {
            val t = type.lowercase()
            return when {
                t.contains("battery") || t.contains("batt") || t.contains("charger") -> null
                t.contains("gpu") -> "GPU"
                t.contains("cpu") || t.contains("cluster") || t.contains("cpuss") -> "CPU"
                t.contains("skin") || t.contains("shell") || t.contains("front") -> "外壳"
                // v0.15.43: Qualcomm's BCL driver registers the
                // BATTERY percentage as thermal zones named soc /
                // socd — not temperatures at all (kernel-source
                // verified; field cases: soc pinned 99–100 = full
                // battery, socd 20.0 ≈ 20 % charge). Excluded by
                // identity. MTK's soc_max is a genuine LVTS max
                // aggregate and is NOT matched by these exact names.
                t == "soc" || t == "socd" || t.startsWith("bcl") -> null
                t.contains("soc") || t.contains("tsens") || t.contains("mtktsap") -> "SoC"
                else -> null
            }
        }

        /** Zone temps arrive as millidegrees on most SoCs (some use
         * decidegrees or plain degrees); normalize by magnitude and
         * sanity-gate. v0.15.50 (audit F4): an exact "0" is now
         * rejected (a live zone never reports exactly zero; a
         * dead one does, and 0.0 °C used to flow downstream and
         * could help convict a healthy SoC zone), and the top
         * gate drops to 130 (a millidegree 1500 misread as
         * decidegree landed on 150.0 °C; no die zone sustains
         * anywhere near either). Genuine sub-zero readings
         * (a cold battery) still pass. */
        fun parseThermalTemp(raw: String): Float? {
            val f = raw.trim().toFloatOrNull() ?: return null
            if (f == 0f) return null
            val c = when {
                f > 2000f -> f / 1000f
                f > 200f -> f / 10f
                else -> f
            }
            return if (c in -20f..130f) c else null
        }

        /** Fold (type, rawTemp) pairs into class -> hottest °C. */
        fun foldThermals(pairs: List<Pair<String, String>>): Map<String, Float> {
            val out = mutableMapOf<String, Float>()
            for ((type, rawTemp) in pairs) {
                val cls = thermalClassOf(type) ?: continue
                val t = parseThermalTemp(rawTemp) ?: continue
                out[cls] = maxOf(out[cls] ?: t, t)
            }
            return out
        }

        /**
         * v0.14.2 Frozen recipe (proven on this exact device by the
         * Frozen monitor app, which reads the same nodes as root):
         * do NOT let a whole class of zones compete by hottest —
         * the SoC vendor's OWN zones are decisive. After the fold,
         * the first zone (in enumeration order) whose type carries
         * the vendor prefix OVERRIDES its class: CPU ← mtktscpu
         * (else any cpu… prefix), SoC ← soc_max (else soc…),
         * GPU ← mtktsgpu (else gpu…). Zone types are stable per
         * device, so the lock lands on the same zone every sample;
         * the direct path additionally caches the zone enumeration
         * itself (thermalZones), which is the path-level cache.
         */
        fun lockThermals(
            pairs: List<Pair<String, String>>,
            folded: Map<String, Float>
        ): Map<String, Float> {
            if (pairs.isEmpty()) return folded
            val out = folded.toMutableMap()
            fun firstByPrefix(vararg prefixes: String): Float? {
                for ((type, raw) in pairs) {
                    val t = type.lowercase()
                    // v0.15.43: never lock onto a BCL battery-% zone
                    // (see thermalClassOf) — the bare "soc" prefix
                    // would otherwise grab soc/socd on Qualcomm.
                    if (t == "soc" || t == "socd" || t.startsWith("bcl")) continue
                    if (prefixes.any { t.startsWith(it) }) {
                        parseThermalTemp(raw)?.let { return it }
                    }
                }
                return null
            }
            firstByPrefix("mtktscpu", "cpu")?.let { out["CPU"] = it }
            firstByPrefix("soc_max", "soc")?.let { out["SoC"] = it }
            firstByPrefix("mtktsgpu", "gpu")?.let { out["GPU"] = it }
            return out
        }

        /** devfreq devices that drive a GPU (by device name). */
        fun isGpuDevfreq(name: String): Boolean {
            val n = name.lowercase()
            return n.contains("mali") || n.contains("gpu") || n.contains("ged") || n.contains("gpufreq")
        }
    }


    private fun readText(path: String): String? = try {
        File(path).readText().trim().ifEmpty { null }
    } catch (_: Exception) {
        null
    }

    private fun readLong(path: String): Long? = readText(path)?.toLongOrNull()

    // ---------- CPU ----------

    /** Whether /proc/stat could be opened at all (null = not probed yet).
     * v0.10: the parsing below was verified correct against a hand-computed
     * synthetic /proc/stat (busy fraction reproduced exactly), so a
     * persistent null total on a device means the read is being denied —
     * this flag lets the UI report that instead of a bare "—". */
    @Volatile var procStatReadable: Boolean? = null
        private set

    /** (totalTicks, idleTicks) for one "cpu …" line of /proc/stat. */
    private fun cpuLineTotals(line: String): Pair<Long, Long>? {
        val parts = line.split(Regex("\\s+")).filter { it.isNotEmpty() }
        if (parts.size < 5) return null
        val nums = parts.drop(1).mapNotNull { it.toLongOrNull() }
        if (nums.size < 4) return null
        // fields: user nice system idle iowait … — idle bucket = idle + iowait.
        return nums.sum() to (nums[3] + (nums.getOrNull(4) ?: 0L))
    }

    /** Whole-device CPU busy % from two /proc/stat samples (vtools CpuLoadUtils style). */
    private fun cpuTotalPct(): Int? {
        val lines = try {
            File("/proc/stat").readLines()
        } catch (_: Exception) {
            procStatReadable = false
            return null
        }
        procStatReadable = true
        return cpuTotalFromLines(lines)
    }

    /** v0.14: same delta computation over /proc/stat lines obtained
     * through the root channel (identical parser, identical baselines
     * — whichever source delivered lines, the % is the same math). */
    private fun cpuTotalFromLines(lines: List<String>): Int? {
        var totals: Pair<Long, Long>? = null
        val agg = lines.firstOrNull()
        if (agg != null && agg.split(Regex("\\s+")).firstOrNull() == "cpu") {
            totals = cpuLineTotals(agg)
        }
        if (totals == null) {
            // Fallback: sum the per-core cpuN lines when the aggregate line
            // is absent or unparseable.
            var t = 0L
            var i = 0L
            var found = false
            for (line in lines) {
                val head = line.split(Regex("\\s+")).firstOrNull() ?: continue
                if (!head.matches(Regex("cpu\\d+"))) continue
                val p = cpuLineTotals(line) ?: continue
                t += p.first
                i += p.second
                found = true
            }
            if (found) totals = t to i
        }
        // v0.14.2: per-core deltas from the same lines (Frozen-style
        // info grid). Whichever source delivered the lines — direct
        // read or root batch — the numbers are identical.
        run {
            val perCore = sortedMapOf<Int, Pair<Long, Long>>()
            for (line in lines) {
                val head = line.split(Regex("\\s+")).firstOrNull() ?: continue
                if (!head.matches(Regex("cpu\\d+"))) continue
                val idx = head.substring(3).toIntOrNull() ?: continue
                val p = cpuLineTotals(line) ?: continue
                perCore[idx] = p
            }
            if (perCore.isNotEmpty()) {
                val size = (perCore.keys.maxOrNull() ?: 0) + 1
                val totalsArr = LongArray(size) { perCore[it]?.first ?: 0L }
                val idlesArr = LongArray(size) { perCore[it]?.second ?: 0L }
                val prevT = lastCoreTotals
                val prevI = lastCoreIdles
                lastCoreTotals = totalsArr
                lastCoreIdles = idlesArr
                lastCorePcts = if (prevT != null && prevI != null && prevT.size == size) {
                    (0 until size).map { i ->
                        val dt = totalsArr[i] - prevT[i]
                        val di = idlesArr[i] - prevI[i]
                        if (dt > 0) ((1.0 - di.toDouble() / dt.toDouble()) * 100).toInt().coerceIn(0, 100)
                        else null
                    }
                } else {
                    List(size) { null }
                }
            }
        }
        val (total, idle) = totals ?: return null
        val prevTotal = lastCpuTotal
        val prevIdle = lastCpuIdle
        lastCpuTotal = total
        lastCpuIdle = idle
        if (prevTotal < 0 || total <= prevTotal) return null
        val dTotal = (total - prevTotal).toDouble()
        val dIdle = (idle - prevIdle).toDouble()
        return ((1.0 - dIdle / dTotal) * 100).toInt().coerceIn(0, 100)
    }

    /** Core indices clustered by equal cpuinfo_max_freq (cluster
     * cores sit consecutively on Android); a single core-ordered
     * group when the max-freq nodes are unreadable. Cached. */
    private fun coreGroups(count: Int): List<List<Int>> {
        if (count <= 0) return emptyList()
        coreGroupsCache?.let { if (it.sumOf { g -> g.size } == count) return it }
        val maxes = (0 until count).map { core ->
            readLong("/sys/devices/system/cpu/cpu$core/cpufreq/cpuinfo_max_freq") ?: 0L
        }
        val groups = mutableListOf<MutableList<Int>>()
        for (i in 0 until count) {
            if (groups.isEmpty() || maxes[i] != maxes[i - 1]) groups += mutableListOf(i)
            else groups.last() += i
        }
        val result = groups.map { it.toList() }
        coreGroupsCache = result
        return result
    }

    /** This app's CPU % (of one core) from /proc/self/stat utime+stime delta. */
    private fun appCpuPct(nowMs: Long): Int? {
        val raw = readText("/proc/self/stat") ?: return null
        val close = raw.lastIndexOf(')')
        if (close < 0) return null
        val fields = raw.substring(close + 2).split(Regex("\\s+")).filter { it.isNotEmpty() }
        // fields[0] is field 3 (state); utime = field 14 -> index 11, stime = field 15 -> index 12.
        val utime = fields.getOrNull(11)?.toLongOrNull() ?: return null
        val stime = fields.getOrNull(12)?.toLongOrNull() ?: return null
        val ticks = utime + stime
        val prevTicks = lastAppTicks
        val prevTime = lastAppTimeMs
        lastAppTicks = ticks
        lastAppTimeMs = nowMs
        if (prevTicks < 0 || nowMs <= prevTime) return null
        val dtSec = (nowMs - prevTime) / 1000.0
        return ((ticks - prevTicks) / CLK_TCK / dtSec * 100).toInt().coerceAtLeast(0)
    }

    private val coreCount: Int by lazy {
        try {
            File("/sys/devices/system/cpu").listFiles { f -> f.name.matches(Regex("cpu\\d+")) }
                ?.size?.takeIf { it > 0 } ?: Runtime.getRuntime().availableProcessors()
        } catch (_: Exception) {
            Runtime.getRuntime().availableProcessors()
        }
    }

    /** Per-core current frequency (kHz); null per core when the node is blocked. */
    fun cpuFreqsKhz(): List<Long?> = (0 until coreCount).map { core ->
        readLong("/sys/devices/system/cpu/cpu$core/cpufreq/scaling_cur_freq")
    }

    /**
     * Frequency-estimated whole-device CPU load (v0.10), the fallback the
     * open-source takke/cpustats app uses when /proc/stat is unavailable
     * (its mUseFreqForCpuUsage branch): per core,
     * load ≈ (scaling_cur_freq − cpuinfo_min_freq) /
     *        (cpuinfo_max_freq − cpuinfo_min_freq),
     * averaged over the cores that expose all three nodes. It is an
     * ESTIMATE (a core parked at max freq by the governor is not
     * necessarily busy), so callers must label it as such.
     */
    fun cpuFreqEstimatePct(): Int? {
        var sum = 0.0
        var n = 0
        for (core in 0 until coreCount) {
            val base = "/sys/devices/system/cpu/cpu$core/cpufreq"
            val cur = readLong("$base/scaling_cur_freq") ?: continue
            val min = readLong("$base/cpuinfo_min_freq") ?: continue
            val max = readLong("$base/cpuinfo_max_freq") ?: continue
            if (max <= min) continue
            sum += ((cur - min).toDouble() / (max - min).toDouble()).coerceIn(0.0, 1.0)
            n++
        }
        return if (n > 0) (sum / n * 100).toInt() else null
    }

    // ---------- GPU ----------

    private fun parseGpuLoad(raw: String): Int? {
        // devfreq "load" nodes read "25@360000000" (percent@freq) —
        // the part before '@' is the load; without this the generic
        // pair rule below would misread it as a busy/total pair.
        if (raw.contains('@')) {
            val head = raw.substringBefore('@').filter { it.isDigit() }.toIntOrNull()
            if (head != null && head in 0..100) return head
        }
        val nums = raw.split(Regex("[^0-9]+")).filter { it.isNotEmpty() }
            .mapNotNull { it.toLongOrNull() }
        if (nums.isEmpty()) return null
        // busy/total pair nodes (kgsl gpubusy, some gpu_busy): busy<=total, total large.
        if (nums.size >= 2 && nums[1] > 100 && nums[0] in 0..nums[1]) {
            return (nums[0] * 100 / nums[1]).toInt().coerceIn(0, 100)
        }
        val v = nums[0]
        return if (v in 0..100) v.toInt() else null
    }

    @Volatile private var gpuCandidates: List<String>? = null

    /** Static candidate table + Mali platform nodes discovered by glob
     * (/sys/devices/platform/*.mali*/{gpu_utilization,utilization})
     * + devfreq load nodes of GPU-named devices, computed once. This
     * is the v0.14 FINAL full-table sweep for GPU load: vtools table,
     * MediaTek GED, Mali platform glob, devfreq load — everything is
     * tried in order; first parseable value wins. */
    private fun gpuLoadCandidates(): List<String> {
        gpuCandidates?.let { return it }
        val out = GPU_LOAD_PATHS.toMutableList()
        try {
            File("/sys/devices/platform").listFiles()?.forEach { dir ->
                if (dir.name.contains("mali", ignoreCase = true)) {
                    out += File(dir, "gpu_utilization").absolutePath
                    out += File(dir, "utilization").absolutePath
                }
            }
        } catch (_: Exception) {
        }
        try {
            File("/sys/class/devfreq").listFiles()?.forEach { dir ->
                if (isGpuDevfreq(dir.name)) {
                    out += File(dir, "load").absolutePath
                }
            }
        } catch (_: Exception) {
        }
        gpuCandidates = out
        return out
    }

    /** First readable GPU load node wins and is cached (vtools approach). */
    fun gpuLoad(): Pair<Int?, String?> {
        gpuLoadPath?.let { path ->
            val raw = readText(path)
            val v = raw?.let { parseGpuLoad(it) }
            if (v != null) return v to path
            gpuLoadPath = null // node stopped yielding values; re-probe below
        }
        if (!gpuPathProbed || gpuLoadPath == null) {
            for (path in gpuLoadCandidates()) {
                val raw = readText(path) ?: continue
                val v = parseGpuLoad(raw) ?: continue
                gpuLoadPath = path
                gpuPathProbed = true
                return v to path
            }
            gpuPathProbed = true
        }
        return null to null
    }

    private fun parseFreqMhz(raw: String): Int? {
        val nums = raw.split(Regex("[^0-9]+")).filter { it.isNotEmpty() }
            .mapNotNull { it.toLongOrNull() }
        if (nums.isEmpty()) return null
        // GED current_freqency carries the live value as the last field.
        val v = nums.last()
        val mhz = when {
            v >= 1_000_000_000L -> (v / 1_000_000L).toInt()   // Hz
            v >= 100_000L -> (v / 1_000L).toInt()             // kHz
            v > 0L -> v.toInt()                               // already MHz
            else -> return null
        }
        // v0.15.18 sanity clamp: no shipping GPU runs above
        // 3 GHz; a heuristic misread (the LG's "5150000 MHz")
        // now reads as 不可读 instead of a confident fake number.
        return mhz.takeIf { it in 1..3_000 }
    }

    private val gpuFreqTableCache = mutableMapOf<String, List<Long>>()

    @Volatile private var calibLogged = false

    /** The sibling available_frequencies table of a devfreq
     * cur_freq path (same native unit as cur_freq); cached. */
    private fun freqTableFor(curPath: String): List<Long> {
        synchronized(gpuFreqTableCache) {
            gpuFreqTableCache[curPath]?.let { return it }
        }
        val dir = curPath.substringBeforeLast('/')
        val text = readText("$dir/available_frequencies")
        val table = text?.split(Regex("[^0-9]+"))?.filter { it.isNotEmpty() }
            ?.mapNotNull { it.toLongOrNull() }?.filter { it > 0L } ?: emptyList()
        synchronized(gpuFreqTableCache) { gpuFreqTableCache[curPath] = table }
        return table
    }

    /** v0.15.18: table-calibrated parse first (PureParse),
     * magnitude heuristic as the fallback. */
    private fun parseFreqMhzCalibrated(raw: String, curPath: String): Int? {
        val nums = raw.split(Regex("[^0-9]+")).filter { it.isNotEmpty() }
            .mapNotNull { it.toLongOrNull() }
        val v = nums.lastOrNull() ?: return null
        val cal = PureParse.calibrateFreqMhz(v, freqTableFor(curPath))
        if (cal != null) {
            if (!calibLogged) {
                calibLogged = true
                DiagLog.log(
                    "性能",
                    "GPU 频率单位校准：$curPath 原始值 $v 经本机频率表校准 = ${cal}MHz" +
                        "（纯量级启发式读 ${parseFreqMhz(raw) ?: "不可读"}）"
                )
            }
            return cal
        }
        return parseFreqMhz(raw)
    }

    @Volatile private var gpuFreqCandidatesCache: List<String>? = null

    /** Static freq table + devfreq cur_freq of GPU-named devices
     * (v0.14 sweep completion: GED/devfreq/Mali cur_freq class nodes
     * are sometimes readable even when load nodes are locked). */
    private fun gpuFreqCandidates(): List<String> {
        gpuFreqCandidatesCache?.let { return it }
        val out = GPU_FREQ_PATHS.toMutableList()
        try {
            File("/sys/class/devfreq").listFiles()?.forEach { dir ->
                if (isGpuDevfreq(dir.name)) {
                    out += File(dir, "cur_freq").absolutePath
                }
            }
        } catch (_: Exception) {
        }
        gpuFreqCandidatesCache = out
        return out
    }

    fun gpuFreqMhz(): Int? = gpuFreqDirect().first

    /** v0.15.19: the direct-path freq read WITH its winning path,
     * so the device-profile census can name the source. */
    private fun gpuFreqDirect(): Pair<Int?, String?> {
        gpuFreqPath?.let { path ->
            val v = readText(path)?.let { parseFreqMhzCalibrated(it, path) }
            if (v != null) return v to path
            gpuFreqPath = null
        }
        if (!gpuFreqProbed || gpuFreqPath == null) {
            for (path in gpuFreqCandidates()) {
                val raw = readText(path) ?: continue
                val v = parseFreqMhzCalibrated(raw, path) ?: continue
                gpuFreqPath = path
                gpuFreqProbed = true
                return v to path
            }
            gpuFreqProbed = true
        }
        return null to null
    }

    /** Whether a raw load-node text is a busy/total pair (the
     * self-normalizing hardware-counter form parseGpuLoad uses). */
    private fun isPairForm(raw: String): Boolean {
        if (raw.contains('@')) return false
        val nums = raw.split(Regex("[^0-9]+")).filter { it.isNotEmpty() }
            .mapNotNull { it.toLongOrNull() }
        return nums.size >= 2 && nums[1] > 100 && nums[0] in 0..nums[1]
    }

    // ---------- thermal (v0.14 sweep) ----------

    /** zone dir -> zone type, enumerated once (zone types never
     * change at runtime); null until the first enumeration. */
    @Volatile private var thermalZones: Map<String, String>? = null

    /** Direct-read thermal sweep for THIS app (no root): zones whose
     * temp node is SELinux-blocked simply don't appear. */
    fun thermalTemps(): Map<String, Float> {
        val zones = thermalZones ?: run {
            val found = mutableMapOf<String, String>()
            try {
                File("/sys/class/thermal").listFiles { f -> f.name.startsWith("thermal_zone") }
                    ?.forEach { dir ->
                        val type = readText("${dir.absolutePath}/type") ?: return@forEach
                        if (thermalClassOf(type) != null) found[dir.absolutePath] = type
                    }
            } catch (_: Exception) {
            }
            thermalZones = found
            found
        }
        val pairs = zones.mapNotNull { (dir, type) ->
            val temp = readText("$dir/temp") ?: return@mapNotNull null
            type to temp
        }
        return lockThermals(pairs, foldThermals(pairs))
    }

    // ---------- battery ----------

    fun battery(): BatterySnap? {
        val bm = batteryManager ?: return null
        val level = try {
            bm.getIntProperty(BatteryManager.BATTERY_PROPERTY_CAPACITY)
        } catch (_: Exception) {
            -1
        }
        if (level < 0) return null
        val currentUa = try {
            bm.getIntProperty(BatteryManager.BATTERY_PROPERTY_CURRENT_NOW)
        } catch (_: Exception) {
            0
        }
        // Sign conventions differ per vendor; discharge is shown as a
        // positive magnitude. 0 / sentinel = unavailable on many MTK builds.
        val currentMa = if (currentUa == 0 || currentUa == Int.MIN_VALUE) null
            else kotlin.math.abs(currentUa) / 1000
        var tempC: Float? = null
        var voltageMv: Int? = null
        var charging = false
        try {
            val sticky = appContext.registerReceiver(null, IntentFilter(Intent.ACTION_BATTERY_CHANGED))
            if (sticky != null) {
                val t = sticky.getIntExtra(BatteryManager.EXTRA_TEMPERATURE, Int.MIN_VALUE)
                if (t != Int.MIN_VALUE) tempC = t / 10f
                val v = sticky.getIntExtra(BatteryManager.EXTRA_VOLTAGE, 0)
                if (v > 0) voltageMv = v
                val status = sticky.getIntExtra(BatteryManager.EXTRA_STATUS, -1)
                charging = status == BatteryManager.BATTERY_STATUS_CHARGING ||
                    status == BatteryManager.BATTERY_STATUS_FULL
            }
        } catch (_: Exception) {
        }
        return BatterySnap(level, currentMa, tempC, voltageMv, charging)
    }

    /** Design capacity (mAh) via the PowerProfile hidden API; null when blocked. */
    fun batteryCapacityMah(): Double? {
        if (capacityProbed) return capacityMah
        capacityProbed = true
        capacityMah = try {
            val clazz = Class.forName("com.android.internal.os.PowerProfile")
            val instance = clazz.getConstructor(Context::class.java).newInstance(appContext)
            (clazz.getMethod("getBatteryCapacity").invoke(instance) as? Double)?.takeIf { it > 0 }
        } catch (_: Throwable) {
            null
        }
        return capacityMah
    }

    // ---------- traffic (UID-scoped, NetSpeed-style delta) ----------

    fun uidRxBytes(): Long = try {
        TrafficStats.getUidRxBytes(Process.myUid())
    } catch (_: Exception) {
        -1L
    }

    private fun netRate(nowMs: Long): Long? {
        val cur = uidRxBytes()
        if (cur < 0) return null
        val prev = lastRxBytes
        val prevT = lastRxTimeMs
        lastRxBytes = cur
        lastRxTimeMs = nowMs
        if (prev < 0 || nowMs <= prevT || cur < prev) return null
        return (cur - prev) * 1000 / (nowMs - prevT)
    }

    // ---------- root-batch evaluation (v0.14) ----------

    /** GPU load from a root batch: same candidate order as the
     * direct path — static table, Mali platform glob values, then
     * devfreq load of GPU-named devices. */
    private fun gpuLoadFromBatch(b: RootReader.Batch): Pair<Int?, String?> {
        for (path in GPU_LOAD_PATHS) {
            val v = b.gpuLoadByPath[path]?.let { parseGpuLoad(it) }
            if (v != null) return v to path
        }
        for ((path, raw) in b.gpuLoadByPath) {
            if (!path.startsWith("/sys/devices/platform/")) continue
            val v = parseGpuLoad(raw)
            if (v != null) return v to path
        }
        for ((name, _, load) in b.devfreq) {
            if (!isGpuDevfreq(name)) continue
            val v = parseGpuLoad(load)
            if (v != null) return v to "/sys/class/devfreq/$name/load"
        }
        return null to null
    }

    /** GPU freq from a root batch: static table, then devfreq
     * cur_freq of GPU-named devices. */
    private fun gpuFreqFromBatch(b: RootReader.Batch): Int? {
        // v0.15.12: GPUFreq v2's hardware frequency meter is the
        // ONLY truthful GPU clock on those kernels. GED's
        // current_freqency reports the STACK rail's number — the
        // infamous "572 MHz" the HUD branded as 真值 while the
        // GPU itself metered 1116 MHz in the 0.15.11 field log —
        // and devfreq cur_freq is the dummy governor's fiction.
        // Meter first; the legacy sources below serve older
        // kernels only.
        if (b.gpuStatus.isNotEmpty()) {
            val khz = Regex("FmeterFreq:\\s*(\\d+)").find(b.gpuStatus)
                ?.groupValues?.get(1)?.toLongOrNull()
            // v0.15.47: floor raised 10k → 100k. The 26 MHz
            // clock-gated artifact passed the old floor and was
            // recorded as a genuine sample by Bench, the power
            // log and the arbiter (only the display layer
            // filtered it). Gated now reads as "no reading this
            // round" at the source, like the v1 parser's floor.
            if (khz != null && khz in 100_000L..2_500_000L) {
                return (khz / 1_000L).toInt()
            }
            // v0.15.27: the status file EXISTS on this device, so
            // this is a gpufreqv2 platform and the meter is the only
            // truthful clock. An unparsable status means "no honest
            // reading this round" — never fall through to legacy
            // nodes that report another rail's number.
            return null
        }
        for (path in GPU_FREQ_PATHS) {
            val v = b.gpuFreqByPath[path]?.let { parseFreqMhz(it) }
            if (v != null) return v
        }
        for ((name, curFreq, _) in b.devfreq) {
            if (!isGpuDevfreq(name)) continue
            val v = parseFreqMhzCalibrated(curFreq, "/sys/class/devfreq/$name/cur_freq")
            if (v != null) return v
        }
        return null
    }

    // ---------- GPU thermal zone rule (v0.14.5) ----------

    /**
     * Chooses WHICH gpu-named zone the displayed GPU temperature
     * comes from. Candidates: zones whose type mentions gpu / g3d
     * / mali / kgsl, the vendor prefix (mtktsgpu) first — the same
     * starting point lockThermals uses. A candidate that reports
     * the IDENTICAL value for >= 10 consecutive samples while the
     * SoC zone demonstrably moves is judged a stuck/fake zone: the
     * rule advances to the next candidate and logs the swap. When
     * every candidate is stuck, GPU is dropped from the map
     * entirely — HUD and info page stop showing a GPU temperature
     * rather than showing a fake one. Also writes the once-per-
     * sampler-instance full zone census to the diagnostic log
     * (tag 「温度」) so a pasted log can settle which zone is real.
     * Root-batch pairs only; the direct-read path keeps the plain
     * prefix lock (without root there is rarely more than one
     * readable candidate anyway).
     */
    private fun applyGpuZoneRule(
        pairs: List<Pair<String, String>>,
        thermals: Map<String, Float>
    ): Map<String, Float> {
        if (pairs.isEmpty()) return thermals
        if (!gpuCensusLogged) {
            gpuCensusLogged = true
            DiagLog.log("温度", "温区普查 " + pairs.joinToString(" · ") { (type, raw) ->
                "$type=${parseThermalTemp(raw)?.let { String.format("%.1f", it) } ?: raw.trim()}"
            })
        }
        if (gpuZoneExhausted) return thermals - "GPU"
        val cands = pairs.mapNotNull { (type, raw) ->
            val t = type.lowercase()
            if (t.contains("gpu") || t.contains("g3d") || t.contains("mali") ||
                t.contains("kgsl")
            ) {
                parseThermalTemp(raw)?.let { type to it }
            } else null
        }.sortedWith(
            compareBy(
                { if (it.first.lowercase().startsWith("mtktsgpu")) 0 else 1 },
                { it.first }
            )
        )
        if (cands.isEmpty()) return thermals
        val idx = gpuZoneIndex.coerceAtMost(cands.lastIndex)
        val (curType, curVal) = cands[idx]
        // SoC liveness over the same span: did it change at all
        // while the current GPU value sat still?
        val socNow = thermals["SoC"]
        val socChanged = socNow != null && gpuRuleSocPrev != null && socNow != gpuRuleSocPrev
        if (socNow != null) gpuRuleSocPrev = socNow
        if (gpuZoneValue == null || curVal != gpuZoneValue) {
            gpuZoneValue = curVal
            gpuZoneStillCount = 1
            gpuZoneSocMoved = false
        } else {
            gpuZoneStillCount++
            if (socChanged) gpuZoneSocMoved = true
        }
        if (gpuZoneStillCount >= 10 && gpuZoneSocMoved) {
            if (idx < cands.lastIndex) {
                val (nextType, nextVal) = cands[idx + 1]
                DiagLog.log(
                    "温度",
                    "GPU 温区恒值切换 $curType=${String.format("%.1f", curVal)} → $nextType" +
                        "（原区连续 $gpuZoneStillCount 次采样不变、同期 SoC 在变，判定假读数）"
                )
                gpuZoneIndex = idx + 1
                gpuZoneValue = nextVal
                gpuZoneStillCount = 1
                gpuZoneSocMoved = false
                return thermals + ("GPU" to nextVal)
            }
            gpuZoneExhausted = true
            DiagLog.log(
                "温度",
                "GPU 温区候选耗尽，最后候选 $curType=${String.format("%.1f", curVal)} 仍恒值，GPU 温度改为不显示"
            )
            return thermals - "GPU"
        }
        return thermals + ("GPU" to curVal)
    }

    /**
     * v0.14.6: liveness supervision for the GPU temperature that is
     * ACTUALLY displayed, whatever filled it. The zone rule above
     * only supervises gpu-named thermal zones; on a device whose
     * zones are all dead sentinels (the user's K70U: gpu0/1/2 read
     * -274000, no mtktsgpu exists) the displayed value comes from
     * the dumpsys thermalservice HAL fill instead — a modelled
     * value that sat at a constant 87.8 °C, to the decimal, across
     * loads, and was never supervised. Same rule and same calibre
     * as the zone path: the IDENTICAL value for >= 10 consecutive
     * samples while the SoC temperature demonstrably moves is
     * judged a fake constant; GPU is then dropped from the map
     * (HUD and info page stop showing it) and stays dropped while
     * that same value keeps being reported — a different value
     * earns a fresh trial. The SoC-moved condition is required, so
     * a genuinely stable temperature is never condemned. The
     * verdict is persisted per device (Prefs gpu_fake_temp_saved)
     * and preloaded by later samplers as a PENDING value: the new
     * session fast-re-verifies it (first 3 displayed samples all
     * equal to the archived fake) before suppression re-activates,
     * and any different value clears the persisted verdict with
     * the in-memory one and returns the source to a fresh trial.
     * [halGpu] is the HAL fill's GPU value for this sample, used
     * only to name the source in the log line (HAL when the
     * displayed value matches it exactly, 温区 otherwise — a
     * zone-sourced value reaches this pass only after the zone
     * rule's own supervision, so the two never fight).
     */
    private fun superviseDisplayedGpu(
        thermals: Map<String, Float>,
        halGpu: Float?
    ): Map<String, Float> {
        if (!gpuFakeTempPreloaded) {
            gpuFakeTempPreloaded = true
            preloadGpuFakeTempVerdict()
        }
        val v = thermals["GPU"] ?: run {
            gpuDispValue = null
            gpuDispStillCount = 0
            gpuDispSocMoved = false
            return thermals
        }
        gpuDispFakeValue?.let { fake ->
            if (v == fake) return thermals - "GPU"
            gpuDispFakeValue = null // a different value: fresh trial
            // The convicted source speaks a different value now:
            // the persisted verdict is overturned with it, or the
            // next session would go on suppressing a source that
            // has become honest again.
            Prefs.setGpuFakeTempSaved(appContext, null)
        }
        // Fast re-verification of the ARCHIVED verdict: the
        // preloaded fake is only pending. While pending, the
        // value displays normally; 3 displayed samples in a row
        // equal to the archived fake re-activate suppression,
        // and a single different value convicts the archive of
        // staleness instead — slot and pending state cleared,
        // the source returns to the normal flow below.
        gpuDispFakePending?.let { pending ->
            if (v == pending) {
                gpuDispFakePendingSeen++
                if (gpuDispFakePendingSeen >= 3) {
                    gpuDispFakePending = null
                    gpuDispFakePendingSeen = 0
                    gpuDispFakeValue = pending
                    DiagLog.log(
                        "温度",
                        "GPU 温度假读数按存档记录复核后抑制：值=" +
                            "${String.format("%.1f", pending)}" +
                            "（新会话头 3 次采样与存档假值一致，复核通过）"
                    )
                    return thermals - "GPU"
                }
            } else {
                gpuDispFakePending = null
                gpuDispFakePendingSeen = 0
                Prefs.setGpuFakeTempSaved(appContext, null)
            }
        }
        val socNow = thermals["SoC"]
        val socChanged = socNow != null && gpuDispSocPrev != null && socNow != gpuDispSocPrev
        if (socNow != null) gpuDispSocPrev = socNow
        if (gpuDispValue == null || v != gpuDispValue) {
            gpuDispValue = v
            gpuDispStillCount = 1
            gpuDispSocMoved = false
        } else {
            gpuDispStillCount++
            if (socChanged) gpuDispSocMoved = true
        }
        if (gpuDispStillCount >= 10 && gpuDispSocMoved) {
            val src = if (halGpu != null && v == halGpu) "HAL" else "温区"
            DiagLog.log(
                "温度",
                "GPU 温度判假隐藏：来源=$src 值=${String.format("%.1f", v)}" +
                    "（连续 $gpuDispStillCount 次采样不变、同期 SoC 在变，判定恒值假读数，改为不显示）"
            )
            gpuDispFakeValue = v
            // A live conviction supersedes any pending archive.
            gpuDispFakePending = null
            gpuDispFakePendingSeen = 0
            // Persist the verdict (device fingerprint + value):
            // next session preloads it as pending and fast-
            // re-verifies it over its first 3 displayed samples.
            Prefs.setGpuFakeTempSaved(
                appContext, "${Build.FINGERPRINT}|$v"
            )
            gpuDispValue = null
            gpuDispStillCount = 0
            gpuDispSocMoved = false
            return thermals - "GPU"
        }
        return thermals
    }

    /** One-shot per sampler: reload a GPU-temperature fake
     * verdict convicted in an earlier session on THIS device
     * (Prefs gpu_fake_temp_saved, "fingerprint|value") into the
     * PENDING slot — it does NOT suppress yet. The supervise
     * pass fast-re-verifies it against the session's first
     * displayed samples (see the pending block there): a real
     * temperature can also sit still briefly under load, so an
     * archived constant is re-earned in 3 samples, never trusted
     * blind from sample one. Keyed by Build.FINGERPRINT — a ROM
     * change re-earns the verdict. */
    private fun preloadGpuFakeTempVerdict() {
        val saved = Prefs.gpuFakeTempSaved(appContext) ?: return
        val sep = saved.indexOf('|')
        if (sep <= 0) return
        if (saved.substring(0, sep) != Build.FINGERPRINT) return
        val fake = saved.substring(sep + 1).toFloatOrNull() ?: return
        gpuDispFakePending = fake
        gpuDispFakePendingSeen = 0
    }

    /** v0.15.37: preload the persisted SoC fake verdict
     * (Prefs soc_fake_saved) — keyed by Build.FINGERPRINT like
     * the GPU one; a ROM change re-earns it. */
    private fun preloadSocFakeVerdict() {
        val saved = Prefs.socFakeSaved(appContext) ?: return
        val sep = saved.indexOf('|')
        if (sep <= 0) return
        if (saved.substring(0, sep) != Build.FINGERPRINT) return
        socFakeActive = true
        socFakeSinceMs = SystemClock.elapsedRealtime()
    }

    /** v0.15.37: cross-check the folded SoC reading against the
     * CPU zones and substitute the CPU reading while the SoC
     * zone stands convicted (see the state fields above). Runs
     * on the FINAL thermals map, so every consumer — HUD, the
     * SR thermal rung, the bench — inherits the honest value. */
    private fun sanitizeSocTemp(thermals: Map<String, Float>): Map<String, Float> {
        if (!socFakePreloaded) {
            socFakePreloaded = true
            preloadSocFakeVerdict()
        }
        val soc = thermals["SoC"] ?: return thermals
        val cpu = thermals["CPU"] ?: return thermals
        // v0.15.43: bidirectional — the 0.15.37 original watched
        // only the HIGH side (a zone pinned near 100 °C); the
        // SD888+ field case pinned LOW (a BCL-shaped 20 °C while
        // the die sat at 40–91 °C). A >25 °C gap in EITHER
        // direction is equally unphysical for a die sensor.
        val implausible = kotlin.math.abs(soc - cpu) > 25f
        if (socFakeActive) {
            if (implausible) {
                socPlausibleStreak = 0
            } else {
                socPlausibleStreak++
                if (socPlausibleStreak >= 30 &&
                    SystemClock.elapsedRealtime() - socFakeSinceMs >= 60_000L
                ) {
                    socFakeActive = false
                    socPlausibleStreak = 0
                    socImplausibleStreak = 0
                    try { Prefs.setSocFakeSaved(appContext, null) } catch (_: Exception) {}
                    DiagLog.log(
                        "温度",
                        "SoC 温区复核恢复正常（与 CPU 温区差值回到 25°C 内），撤销假读数判定"
                    )
                    return thermals
                }
            }
            return thermals + ("SoC" to cpu)
        }
        if (implausible) {
            socImplausibleStreak++
            if (socImplausibleStreak >= 3) {
                socFakeActive = true
                socFakeSinceMs = SystemClock.elapsedRealtime()
                socImplausibleStreak = 0
                socPlausibleStreak = 0
                try {
                    Prefs.setSocFakeSaved(
                        appContext, "${Build.FINGERPRINT}|${soc.toInt()}"
                    )
                } catch (_: Exception) {}
                DiagLog.log(
                    "温度",
                    "SoC 温区判定假读数：连续读数 ${soc}°C 而 CPU 温区仅 ${cpu}°C" +
                        "（差值 >25°C 不合物理），改用 CPU 温区代替 SoC"
                )
                return thermals + ("SoC" to cpu)
            }
        } else {
            socImplausibleStreak = 0
        }
        return thermals
    }

    /** v0.15.43: extract the live GPU frequency (MHz) from a
     * /proc/gpufreq/gpufreq_var_dump body. The "(real) freq: N"
     * field is the PLL-measured clock (field sample: nominal
     * 350000 vs real 349984); the leading "idx: I, freq: N" pair
     * (the current OPP's nominal rung) is the fallback. Values
     * are kHz in the file. */
    private fun parseV1RealFreqMhz(raw: String): Int? {
        // v0.15.50 (audit F5): each dialect is an independent
        // candidate and the first IN-RANGE one wins — the old
        // elvis chain let an out-of-range hit in an early
        // dialect veto the fallbacks behind it.
        val khz = listOfNotNull(
            Regex("""\(real\)\s*freq:\s*(\d+)""").find(raw)?.groupValues?.get(1)?.toLongOrNull(),
            Regex("""idx:\s*\d+,\s*freq:\s*(\d+)""").find(raw)?.groupValues?.get(1)?.toLongOrNull(),
            // v0.15.45: the OLDER v1 driver (Dimensity 800 /
            // Android 10, field: ZTE 9000N) writes a different
            // dialect — "Freq: 0 (564000), Vgpu: 0, …".
            // v0.15.46: the live field reads 0 while the GPU is
            // power-gated, which starved the census (1 live
            // round in 10 on the ZTE — below the 5-round winner
            // gate). The parenthetical carries the OPP the
            // driver currently has selected: present-tense
            // configuration from the same struct, the same
            // semantics kgsl's cur_freq carries on Qualcomm.
            parseZteV1FreqKhz(raw)
        ).firstOrNull { it in 100_000L..2_500_000L } ?: return null
        return (khz / 1_000L).toInt()
    }

    /** Old-dialect var_dump frequency (see parseV1RealFreqMhz).
     * v0.15.47: the dump carries TWO "Freq:" sections (field:
     * "Freq: 0 (626000), Vgpu: 0, …" then "Freq: 585000
     * (585000), Vgpu: 61250, …") — one per rail, and the FIRST
     * section can be the gated one while the second runs. The
     * 0.15.45/46 first-match read the gated section's parked
     * number (626) while the GPU actually ran 585. Scan them
     * all: the first section with a live in-range clock wins;
     * only when every section is gated does the first in-range
     * parenthetical (that section's selected OPP) speak. */
    private fun parseZteV1FreqKhz(raw: String): Long? {
        var parked: Long? = null
        for (m in Regex("""Freq:\s*(\d+)\s*\((\d+)\)""").findAll(raw)) {
            val live = m.groupValues[1].toLongOrNull()
            if (live != null && live in 100_000L..2_500_000L) return live
            if (parked == null) {
                val p = m.groupValues[2].toLongOrNull()
                if (p != null && p in 100_000L..2_500_000L) parked = p
            }
        }
        return parked
    }

    // ---------- combined ----------

    fun sample(): Snap {
        val now = SystemClock.elapsedRealtime()
        // v0.14: one root batch per cycle when the root channel is
        // live; every restricted metric prefers it and falls back to
        // the direct read per-field. batch() never probes — when root
        // was never granted this is a plain null and costs nothing.
        val batch = RootReader.batch(appContext)
        val rootLines = batch?.procStatLines?.takeIf { it.isNotEmpty() }
        val rootCpu = rootLines?.let { lines ->
            val pct = cpuTotalFromLines(lines)
            if (pct != null || lines.any { it.startsWith("cpu ") }) procStatReadable = true
            pct
        }
        // When the root batch DID deliver /proc/stat lines, don't
        // also run the direct read in the same cycle — it would
        // consume the delta window the root lines just used.
        val cpuTotal = if (rootLines != null) rootCpu else cpuTotalPct()
        // v0.14.2: provenance is tracked PER FIELD — a partial root
        // batch marks only what it delivered.
        var gpuRoot = false
        val batchGpu = batch?.let { gpuLoadFromBatch(it) }?.takeIf { it.first != null }
        if (batchGpu != null) gpuRoot = true
        val (gpuLoadLegacy, gpuNodeLegacy) = batchGpu ?: gpuLoad()
        var gpuNode = gpuNodeLegacy
        val batchFreq = batch?.let { gpuFreqFromBatch(it) }
        if (batchFreq != null) gpuRoot = true
        val gpuFreqLegacy = batchFreq ?: gpuFreqMhz()

        // v0.15.19: device-profile candidates + winner resolution.
        // The root batch already carries EVERY answering node's
        // raw text, so the census costs no extra I/O; without a
        // batch only the direct winners are observable. Until a
        // profile exists the legacy chain rules and the verified
        // flags mirror gpuRoot (the pre-profile √ semantics).
        val freqCand = LinkedHashMap<String, Int>()
        val loadCand = LinkedHashMap<String, Int>()
        val pairSrcs = mutableSetOf<String>()
        if (batch != null) {
            Regex("FmeterFreq:\\s*(\\d+)").find(batch.gpuStatus)
                ?.groupValues?.get(1)?.toLongOrNull()
                // v0.15.47: same 100k floor as gpuFreqFromBatch —
                // a census held while the GPU was clock-gated
                // must not admit the 26 MHz artifact as the
                // platform's frequency candidate.
                ?.takeIf { it in 100_000L..2_500_000L }
                ?.let { freqCand["fmeter"] = (it / 1_000L).toInt() }
            for ((path, raw) in batch.gpuFreqByPath) {
                if (path.endsWith("gpufreq_var_dump")) {
                    // v0.15.43: multi-line debug dump — the plain
                    // number parser cannot read it; the measured
                    // "(real) freq" field is the v1 Fmeter analog.
                    parseV1RealFreqMhz(raw)?.let { freqCand["path:$path"] = it }
                } else {
                    parseFreqMhz(raw)?.let { freqCand["path:$path"] = it }
                }
            }
            for ((name, curFreq, _) in batch.devfreq) {
                if (!isGpuDevfreq(name)) continue
                parseFreqMhzCalibrated(curFreq, "/sys/class/devfreq/$name/cur_freq")
                    ?.let { freqCand["devfreq:$name"] = it }
            }
            for ((path, raw) in batch.gpuLoadByPath) {
                parseGpuLoad(raw)?.let {
                    loadCand["path:$path"] = it
                    if (isPairForm(raw)) pairSrcs += "path:$path"
                }
            }
            for ((name, _, load) in batch.devfreq) {
                if (!isGpuDevfreq(name)) continue
                parseGpuLoad(load)?.let {
                    loadCand["devfreq:$name"] = it
                    if (isPairForm(load)) pairSrcs += "devfreq:$name"
                }
            }
        } else {
            gpuFreqLegacy?.let { v ->
                freqCand[gpuFreqPath?.let { "path:$it" } ?: "direct"] = v
            }
            gpuLoadLegacy?.let { v -> gpuNode?.let { loadCand["path:$it"] = v } }
        }
        val profile = DeviceProfile.current(appContext)
        if (profile == null) {
            DeviceProfile.observe(appContext, freqCand, loadCand, pairSrcs)
        }
        var gpuFreq = gpuFreqLegacy
        var gpuLoad = gpuLoadLegacy
        var gpuFreqVerified = gpuRoot
        var gpuLoadVerified = gpuRoot
        profile?.gpuFreq?.let { w ->
            val v = freqCand[w.source]
            DeviceProfile.noteFreqWinnerAlive(appContext, v != null)
            if (v != null) {
                gpuFreq = v
                gpuFreqVerified = w.verified
            } else {
                gpuFreqVerified = false
            }
        }
        profile?.gpuLoad?.let { w ->
            val v = loadCand[w.source]
            DeviceProfile.noteLoadWinnerAlive(appContext, v != null)
            if (v != null) {
                gpuLoad = v
                gpuLoadVerified = w.verified
                gpuNode = w.source.removePrefix("path:")
            } else {
                gpuLoadVerified = false
            }
        }
        val rootZoneThermals = if (batch != null)
            lockThermals(batch.thermals, foldThermals(batch.thermals))
        else emptyMap()
        // Zone reads win per class (root sweep over direct);
        // direct-read classes the root sweep missed still show.
        var thermals = thermalTemps() + rootZoneThermals
        // v0.14.2: dumpsys thermalservice (HAL) is the LAST resort
        // for temperature — HAL values can lag minutes behind the
        // zones — so it only fills classes NO zone could provide.
        var halFilled = false
        if (batch != null && batch.halThermals.isNotEmpty()) {
            val missing = foldThermals(batch.halThermals).filterKeys { it !in thermals }
            if (missing.isNotEmpty()) {
                thermals = thermals + missing
                halFilled = true
            }
        }
        // v0.14.5: GPU temperature ZONE SELECTION (census + stuck-
        // zone swap) over the root sweep's raw pairs — the single
        // point both HUD and info page inherit from.
        if (batch != null) {
            thermals = applyGpuZoneRule(batch.thermals, thermals)
        }
        // v0.14.6: supervise the FINAL displayed GPU value as well —
        // the zone rule cannot see values the HAL fill provided
        // (exactly the user's device: dead zones, HAL-only GPU).
        val halGpu = if (batch != null && batch.halThermals.isNotEmpty())
            foldThermals(batch.halThermals)["GPU"] else null
        thermals = superviseDisplayedGpu(thermals, halGpu)
        // v0.15.37: the same honesty pass for the SoC class — a
        // dummy "soc" zone pinned near 100 °C otherwise feeds the
        // HUD and (worse) the super-res thermal rung, which reads
        // it as genuine overheating and sheds the chain.
        thermals = sanitizeSocTemp(thermals)
        val freqs = cpuFreqsKhz()
        // v0.15.13: first LimitIndex in the status text is the
        // PPM CEILING (the floor line follows it).
        val ppmCeiling = batch?.gpuStatus?.takeIf { it.isNotEmpty() }?.let {
            Regex("LimitIndex:\\s*(\\d+)").find(it)
                ?.groupValues?.get(1)?.toIntOrNull()?.takeIf { v -> v in 0..64 }
        }
        // GPU frequency DISPLAY derivation. The gpuFreq above is
        // the measurement of record — Bench averages, power
        // records and the smart arbiter consume it — and is never
        // rewritten here. The Fmeter batch read drops about half
        // its samples under churn, so the raw value flickers null
        // and the HUD flashed 不可读 while the scheduler was in
        // fact pinning a rung. Derivation, in order: a live
        // reading wins (the Fmeter clock-gating constant 26 MHz
        // is not a frequency — it counts as no reading, and does
        // not refresh the hold); a miss holds the last live
        // reading for up to 5 s; past that, while the smart
        // scheduler is engaged, its pinned target is offered,
        // flagged as a target rather than a measurement.
        var gpuFreqDisplay: Int? = null
        var gpuFreqDisplayIsTarget = false
        val liveFreq = gpuFreq // snapshot: gpuFreq is closure-captured, no smart cast
        if (liveFreq != null && liveFreq > 26) {
            lastLiveGpuFreqMhz = liveFreq
            lastLiveGpuFreqAtMs = now
            gpuFreqDisplay = liveFreq
        } else if (lastLiveGpuFreqMhz != null &&
            now - lastLiveGpuFreqAtMs <= 5_000L
        ) {
            gpuFreqDisplay = lastLiveGpuFreqMhz
        } else if (GpuBoost.smartActive() && GpuBoost.smartTargetKhz() > 0L) {
            gpuFreqDisplay = (GpuBoost.smartTargetKhz() / 1_000L).toInt()
            gpuFreqDisplayIsTarget = true
        }
        return Snap(
            cpuTotalPct = cpuTotal,
            cpuTotalBlocked = procStatReadable == false && rootCpu == null,
            cpuFreqEstPct = cpuFreqEstimatePct(),
            appCpuPct = appCpuPct(now),
            freqsKhz = freqs,
            gpuLoadPct = gpuLoad,
            gpuLoadNode = gpuNode,
            gpuFreqMhz = gpuFreq,
            gpuFreqDisplayMhz = gpuFreqDisplay,
            gpuFreqDisplayTarget = gpuFreqDisplayIsTarget,
            battery = battery(),
            netBytesPerSec = netRate(now),
            thermals = thermals,
            rootBacked = rootCpu != null || gpuRoot || rootZoneThermals.isNotEmpty() || halFilled,
            cpuRootBacked = rootCpu != null,
            gpuRootBacked = gpuRoot,
            thermalsRootBacked = rootZoneThermals.isNotEmpty() || halFilled,
            corePcts = lastCorePcts,
            coreGroups = coreGroups(maxOf(lastCorePcts.size, freqs.size)),
            ppmCeilingIdx = ppmCeiling,
            gpuFreqVerified = gpuFreqVerified,
            gpuLoadVerified = gpuLoadVerified
        )
    }

    /** Net rate alone (cheap path when only the net-speed line is shown). */
    fun sampleNetRate(): Long? = netRate(SystemClock.elapsedRealtime())
}

fun formatRate(bytesPerSec: Long?): String = when {
    bytesPerSec == null -> "—"
    bytesPerSec >= 1024 * 1024 ->
        String.format("%.1f MB/s", bytesPerSec / (1024.0 * 1024.0))
    bytesPerSec >= 1024 ->
        String.format("%.0f KB/s", bytesPerSec / 1024.0)
    else -> "$bytesPerSec B/s"
}

fun formatMbps(bytesPerSec: Long?): String =
    if (bytesPerSec == null) "—"
    else String.format("%.1f Mbps", bytesPerSec * 8.0 / 1_000_000.0)

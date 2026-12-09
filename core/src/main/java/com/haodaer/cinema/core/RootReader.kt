package com.haodaer.cinema.core

import android.content.Context
import java.io.BufferedReader
import java.io.BufferedWriter
import java.io.InputStreamReader
import java.io.OutputStreamWriter
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit
import kotlin.concurrent.thread

/**
 * v0.14: root-assisted performance reads (the user's K70 Ultra is
 * rooted; without root HyperOS SELinux locks /proc/stat, the GED GPU
 * nodes and most thermal zones away from apps, leaving only
 * estimates and "system restricted" labels).
 *
 * Design rules (hard):
 *  - PROBE LAZILY: `su` is only ever invoked when the user first
 *    opens the performance HUD or the info dialog's perf section —
 *    never at app launch — and only while the Mine-page
 *    「Root 性能增强」 switch is on (default on).
 *  - ONE persistent root shell; ONE compound command per sampling
 *    cycle reads every node at once (never one `su` spawn per node).
 *  - READ-ONLY whitelist: the batch command is assembled exclusively
 *    from the path constants in this file plus fixed shell loops over
 *    THERMAL_ROOT / DEVFREQ_ROOT / PLATFORM_ROOT. Nothing is ever
 *    written; no other path can be requested.
 *  - Failure degrades silently to the sampler's direct-read path.
 *    Only an ANSWERED refusal (the probe process exits in time
 *    without uid=0) or a missing su binary is remembered in Prefs;
 *    a TIMEOUT means the grant dialog was never answered and stays
 *    retryable — v0.14 latched any failure as a permanent refusal
 *    after a 5-second wait that also killed the pending request
 *    before the user could ever see the dialog. The Mine page
 *    shows the probe state and can re-probe on demand (probeNow).
 *  - readBatch() blocks with a hard timeout and is only called from
 *    IO threads; it can never stall playback.
 */
object RootReader {

    enum class State { UNKNOWN, PROBING, AVAILABLE, UNAVAILABLE }

    @Volatile
    var state: State = State.UNKNOWN
        private set

    // ------------------------------------------------------------------
    // READ-ONLY whitelist — every node the root channel may ever read.
    // GPU tables mirror PerfSampler's direct-probe tables (the sampler
    // references these same lists, so the two paths can never drift).
    // ------------------------------------------------------------------
    const val PROC_STAT = "/proc/stat"
    const val THERMAL_ROOT = "/sys/class/thermal"          // thermal_zone*/type + temp
    const val DEVFREQ_ROOT = "/sys/class/devfreq"          // */cur_freq + */load (GPU-named only)
    const val PLATFORM_ROOT = "/sys/devices/platform"      // *mali*/*gpu*/gpu_utilization + utilization

    /** v0.14.2: the ONE non-node command on the whitelist — the
     * thermal HAL's own report (fixed literal string, read-only;
     * the HAL's CPU/GPU/SKIN temperatures are often readable when
     * the raw thermal_zone nodes are not, and vice versa). */
    const val THERMAL_SERVICE_CMD = "dumpsys thermalservice"

    /** v0.15.89: system native-crash tombstones. Read-only, and
     * only ever touched by [pullPendingTombstone] through its one
     * fixed script (newest-first scan of text tombstones, match by
     * crashed pid, fall back to our own process-name line, print a
     * bounded head). Nothing else under this directory is read,
     * and nothing is ever written there. */
    const val TOMBSTONE_ROOT = "/data/tombstones"

    // v0.14.2 order (field research on this exact SoC — Frozen /
    // DevCheck methodology): on MediaTek the two GED nodes double
    // as the root chain's canary (if the shell can read ANYTHING,
    // it can read these), so they lead the evaluation order; the
    // mtk_mali proc node, when it exists, reports the engine's
    // REAL busy and outranks everything; GED's hal gpu_utilization
    // counts wait-residency (measured ~96% vs ~60% real) and is
    // demoted to last-resort.
    val GPU_LOAD_PATHS: List<String> = listOf(
        "/proc/mtk_mali/gpu_utilization",
        "/sys/module/ged/parameters/gpu_loading",
        "/sys/kernel/gpu/gpu_busy",
        "/sys/class/kgsl/kgsl-3d0/devfreq/gpu_load",
        "/sys/class/kgsl/kgsl-3d0/gpu_busy_percentage",
        "/sys/class/kgsl/kgsl-3d0/gpuload",
        "/sys/class/kgsl/kgsl-3d0/gpubusy",
        "/sys/kernel/ged/hal/gpu_utilization",
        "/sys/kernel/debug/ged/hal/gpu_utilization",
        "/sys/class/devfreq/gpufreq/mali_ondemand/utilisation"
    )

    // v0.15.27: the GED hal current_freq* nodes are GONE from this
    // list for good. They report the STACK rail's clock, not the
    // GPU's (the 572 MHz case, convicted in v0.15.12) — yet the
    // v0.15.19 device-profile census re-admitted them as generic
    // path candidates and they twice won the freq crown on uptime
    // alone while the true Fmeter source flickered, so the HUD
    // showed stack numbers (never above ~800) for days. On
    // gpufreqv2 devices the ONLY truthful freq source is the
    // FmeterFreq field of gpuStatus, handled separately.
    val GPU_FREQ_PATHS: List<String> = listOf(
        "/sys/class/kgsl/kgsl-3d0/devfreq/cur_freq",
        "/sys/class/devfreq/gpufreq/cur_freq",
        "/sys/kernel/gpu/gpu_clock",
        // v0.15.43: gpufreq-v1 (Dimensity 800/1100 class) live freq
        // lives in this debug dump's "(real) freq" field — the
        // sampler extracts it with a dedicated parser.
        "/proc/gpufreq/gpufreq_var_dump"
    )

    /** One batch of raw root reads; values are the nodes' raw text. */
    class Batch(
        val procStatLines: List<String>,
        /** (zone type, raw temp) pairs from the thermal-ZONE sweep
         * only — HAL pairs travel separately ([halThermals]) so
         * the sampler can keep dumpsys as the last resort. */
        val thermals: List<Pair<String, String>>,
        /** (pre-classified type, raw temp) pairs from the most
         * recent dumpsys thermalservice section (cached between
         * refreshes; empty when never read). */
        val halThermals: List<Pair<String, String>>,
        /** path -> raw value for every GPU load node that answered
         * (static table + Mali platform glob results). */
        val gpuLoadByPath: Map<String, String>,
        /** path -> raw value for the static GPU freq table. */
        val gpuFreqByPath: Map<String, String>,
        /** Raw /proc/gpufreqv2/gpufreq_status text (v0.15.12) —
         * carries the hardware frequency meter (FmeterFreq), the
         * only truthful GPU clock on GPUFreq-v2 kernels; empty on
         * kernels without that node. */
        val gpuStatus: String,
        /** (device name, cur_freq raw, load raw) per devfreq device. */
        val devfreq: List<Triple<String, String, String>>
    )

    // ---------- shell plumbing ----------

    private var process: Process? = null
    private var stdin: BufferedWriter? = null
    private var lineQueue: LinkedBlockingQueue<String>? = null
    private var seq = 0
    @Volatile private var lastShellStartMs = 0L
    private val readLock = Any()

    // ---------- v0.14.2 batch diagnostics ----------
    // v0.14/0.14.1 swallowed EVERY batch failure in empty catch
    // blocks: on the real device the probe said AVAILABLE while
    // every single batch silently returned null and there was no
    // way to tell where the chain broke. The last batch's outcome
    // is now recorded (and surfaced on the Mine page) instead.
    /** "ok" / "partial" / "no-header" / "resync-fail" / "io" / "" */
    @Volatile
    var lastBatchDiag: String = ""
        private set

    /** v0.14.3: every batch-diagnosis CHANGE also lands in the
     * diagnostic log (changes only — this runs once a second while
     * the HUD is up and must not flood the file). */
    private fun setBatchDiag(v: String) {
        if (lastBatchDiag == v) return
        lastBatchDiag = v
        DiagLog.log("Root", "批读诊断变化 diag=$v state=${state.name}")
    }

    @Volatile
    var lastBatchMs: Long = 0
        private set

    private var batchCount = 0

    /** True when a timed-out batch may still be streaming lines:
     * the next batch resyncs (marker echo) instead of killing the
     * shell — killing + restarting on every slow cycle was the
     * v0.14.1 self-sustaining failure loop (see batch()). */
    @Volatile private var streamDirty = false

    /** HAL temperatures from the most recent thermalservice dump;
     * refreshed every 5th batch, merged into every batch until
     * then (temperatures move slowly). */
    @Volatile private var halThermalsCache: List<Pair<String, String>> = emptyList()

    private fun startShell(): Boolean {
        closeShell()
        return try {
            val p = ProcessBuilder("su").redirectErrorStream(true).start()
            val q = LinkedBlockingQueue<String>()
            val reader = BufferedReader(InputStreamReader(p.inputStream))
            thread(name = "root-shell-pump", isDaemon = true) {
                try {
                    while (true) {
                        val line = reader.readLine() ?: break
                        q.offer(line)
                    }
                } catch (_: Exception) {
                }
            }
            process = p
            stdin = BufferedWriter(OutputStreamWriter(p.outputStream))
            lineQueue = q
            lastShellStartMs = System.currentTimeMillis()
            true
        } catch (_: Exception) {
            false
        }
    }

    private fun closeShell() {
        try { stdin?.close() } catch (_: Exception) {}
        try { process?.destroy() } catch (_: Exception) {}
        stdin = null
        process = null
        lineQueue = null
    }

    /**
     * Probe for root (may raise the su manager's grant prompt).
     * UI-triggered only. Skips when a probe is already running or
     * root is live, and when a remembered ANSWERED refusal stands —
     * but an UNAVAILABLE state WITHOUT that latch (e.g. an earlier
     * timeout) probes again.
     */
    fun maybeProbe(context: Context) {
        val app = context.applicationContext
        if (!Prefs.rootPerfEnabled(app)) return
        if (state == State.PROBING || state == State.AVAILABLE) return
        if (state == State.UNAVAILABLE && Prefs.rootProbeDenied(app)) return
        runProbe(app)
    }

    /**
     * Manual re-probe (Mine-page switch flipped on, or the status
     * line tapped): clears the remembered refusal and runs a fresh
     * probe, so a real su request actually goes out again.
     */
    fun probeNow(context: Context) {
        val app = context.applicationContext
        Prefs.setRootProbeDenied(app, false)
        if (state == State.UNAVAILABLE) state = State.UNKNOWN
        maybeProbe(app)
    }

    private fun runProbe(app: Context) {
        state = State.PROBING
        thread(name = "root-probe", isDaemon = true) {
            // Outcome taxonomy (v0.14.1):
            //  - process exits, exit 0 + uid=0        -> granted
            //  - process exits any other way          -> ANSWERED
            //    refusal: remembered, no silent retries
            //  - spawn throws (no su binary)          -> remembered
            //  - 30 s pass with no exit               -> the grant
            //    dialog was never answered: NOT a refusal. Nothing
            //    is latched; the next UI trigger probes again. (The
            //    30 s window exists so a first-time dialog can
            //    actually be seen and answered — v0.14 waited 5 s
            //    and then destroyed the client, which dropped the
            //    pending request before it could surface, and
            //    latched the outcome as a permanent refusal.)
            var granted = false
            var answeredRefusal = false
            try {
                val p = ProcessBuilder("su", "-c", "id").redirectErrorStream(true).start()
                if (!p.waitFor(30, TimeUnit.SECONDS)) {
                    p.destroy()
                } else {
                    val out = try { p.inputStream.bufferedReader().readText() } catch (_: Exception) { "" }
                    granted = p.exitValue() == 0 && out.contains("uid=0")
                    answeredRefusal = !granted
                }
            } catch (_: Exception) {
                answeredRefusal = true
            }
            state = when {
                granted && startShell() -> State.AVAILABLE
                // su said yes but the persistent shell would not
                // start: transient — retryable, not a refusal.
                granted -> State.UNKNOWN
                answeredRefusal -> {
                    Prefs.setRootProbeDenied(app, true)
                    State.UNAVAILABLE
                }
                else -> State.UNKNOWN // timeout: retryable
            }
            DiagLog.log("Root", "探测结果 state=${state.name} granted=$granted")
            if (state == State.AVAILABLE) {
                // v0.15.89: root just became usable — if a native
                // crash left a tombstone excerpt pending, pull it
                // now (the crash-time launch almost never has root
                // yet, so the pull is deferred to this moment).
                pullPendingTombstone(app)
            }
            if (state != State.UNKNOWN) {
                // v0.14.5: the session header snapshot is written at
                // process start — BEFORE this probe lands — so its
                // Root line reads UNKNOWN and contradicts this
                // result. This line is the header's correction; a
                // timed-out probe (still UNKNOWN) writes nothing,
                // as there is nothing to correct yet.
                DiagLog.log("Root", "头部快照修正 Root 状态=${state.name}（头部生成时探测未完成，以本行为准）")
            }
        }
    }

    /** The compound batch command: every whitelisted node in ONE
     * shell round-trip, line-tagged for the parser.
     *
     * v0.14.2 rewrite — the v0.14.1 command built each value with
     * `$(cat …)` command substitutions: the thermal sweep alone
     * forked 2 processes per zone (100+ zones on MediaTek) and the
     * devfreq loop forked `basename` per device, so the whole
     * batch regularly outran its 1.2 s deadline. Every read below
     * now uses the shell's BUILTIN `read` (zero forks), guarded by
     * `[ -f ]` so missing nodes stay silent, and the deadline /
     * completion semantics live in batch() (partial results are
     * kept, the shell is no longer killed on timeout). */
    private fun batchCommand(n: Int, includeHal: Boolean): String {
        // NOTE: shell variables below are escaped (\$d, \$f …) — a
        // bare $d in a Kotlin string would be a template reference.
        val sb = StringBuilder()
        sb.append("echo RBH ").append(n).append('\n')
        sb.append("cat ").append(PROC_STAT).append(" 2>/dev/null\n")
        sb.append("echo RBS THERMAL\n")
        sb.append("for d in ").append(THERMAL_ROOT)
            .append("/thermal_zone*; do if [ -f \$d/temp ]; then t=\"\"; u=\"\"; read t < \$d/type 2>/dev/null; read u < \$d/temp 2>/dev/null; echo \"TZ \$t \$u\"; fi; done\n")
        sb.append("echo RBS GPULOAD\n")
        sb.append("for p in ").append(GPU_LOAD_PATHS.joinToString(" "))
            .append("; do if [ -f \$p ]; then v=\"\"; read v < \$p 2>/dev/null; echo \"GL \$p \$v\"; fi; done\n")
        sb.append("for d in ").append(PLATFORM_ROOT).append("/*mali* ").append(PLATFORM_ROOT)
            .append("/*gpu*; do for f in gpu_utilization utilization; do if [ -f \$d/\$f ]; then v=\"\"; read v < \$d/\$f 2>/dev/null; echo \"GL \$d/\$f \$v\"; fi; done; done\n")
        sb.append("echo RBS GPUFREQ\n")
        sb.append("for p in ").append((GPU_FREQ_PATHS - "/proc/gpufreq/gpufreq_var_dump").joinToString(" "))
            .append("; do if [ -f \$p ]; then v=\"\"; read v < \$p 2>/dev/null; echo \"GF \$p \$v\"; fi; done\n")
        // v0.15.99: gpufreq_var_dump is a multi-line debug dump
        // too — the GF loop's single-line `read` kept only its
        // header, so the v1 "(real) freq" field never reached
        // the parser on the root channel (audit GPU M2). Same
        // line-prefixed cat treatment as GPUSTAT below; the
        // parser joins the GV lines back into gpuFreqByPath
        // under the dump's own path, matching the direct path.
        sb.append("echo RBS GPUVAR\n")
        sb.append("if [ -f /proc/gpufreq/gpufreq_var_dump ]; then cat /proc/gpufreq/gpufreq_var_dump 2>/dev/null | while IFS= read -r l; do echo \"GV \$l\"; done; fi\n")
        // v0.15.12: GPUFreq v2 status (multi-line; the GF channel's
        // single-line `read` would only get its header). Emitted
        // line-prefixed so the parser can reassemble it.
        sb.append("echo RBS GPUSTAT\n")
        sb.append("if [ -f /proc/gpufreqv2/gpufreq_status ]; then cat /proc/gpufreqv2/gpufreq_status 2>/dev/null | while IFS= read -r l; do echo \"GS \$l\"; done; fi\n")
        sb.append("echo RBS DEVFREQ\n")
        sb.append("for d in ").append(DEVFREQ_ROOT)
            .append("/*; do n=\${d##*/}; c=\"\"; l=\"\"; if [ -f \$d/cur_freq ]; then read c < \$d/cur_freq 2>/dev/null; fi; if [ -f \$d/load ]; then read l < \$d/load 2>/dev/null; fi; echo \"DF \$n \$c \$l\"; done\n")
        if (includeHal) {
            sb.append("echo RBS HALTHERM\n")
            sb.append(THERMAL_SERVICE_CMD).append(" 2>/dev/null\n")
        }
        sb.append("echo RBE ").append(n).append('\n')
        return sb.toString()
    }

    /** Parse `dumpsys thermalservice` output into (type, rawTemp)
     * pairs shaped for PerfSampler.foldThermals: type strings are
     * pre-classified ("hal-cpu" / "hal-gpu" / "hal-skin" /
     * "hal-soc") so the existing substring classifier buckets
     * them. Two dump formats are recognised: the Java HAL class
     * toString `Temperature{mValue=.., mType=<int>, mName=..}`
     * (mType: 0=CPU 1=GPU 2=BATTERY 3=SKIN) and the AIDL text
     * style `value: .., type: CPU, name: ..`. Battery readings are
     * dropped (BatteryManager owns battery temperature); unknown
     * types fall back to name heuristics. Best-effort by design —
     * a format we don't recognise simply yields no pairs. */
    private fun parseHalThermals(lines: List<String>): List<Pair<String, String>> {
        val out = mutableListOf<Pair<String, String>>()
        val reJava = Regex("""Temperature\{mValue=(-?[\d.]+),\s*mType=(-?\d+),\s*mName=([^,}\s]+)""")
        val reAidl = Regex("""value[:=]\s*(-?[\d.]+).*?type[:=]\s*([A-Za-z_]+).*?name[:=]\s*([^\s,}]+)""")
        val reAidlRev = Regex("""type[:=]\s*([A-Za-z_]+).*?name[:=]\s*([^\s,}]+).*?value[:=]\s*(-?[\d.]+)""")
        fun classify(typeInt: Int?, typeName: String?, name: String): String? {
            when (typeInt) {
                0 -> return "hal-cpu"
                1 -> return "hal-gpu"
                3 -> return "hal-skin"
                2 -> return null // battery: BatteryManager owns it
            }
            when (typeName?.uppercase()) {
                "CPU" -> return "hal-cpu"
                "GPU" -> return "hal-gpu"
                "SKIN" -> return "hal-skin"
            }
            val n = name.lowercase()
            return when {
                n.contains("batt") -> null
                n.contains("gpu") -> "hal-gpu"
                n.contains("skin") || n.contains("shell") || n.contains("front") -> "hal-skin"
                n.contains("soc") || n.contains("tsens") || n.contains("tsap") -> "hal-soc"
                n.contains("cpu") || n.contains("cluster") || n.contains("cpuss") -> "hal-cpu"
                else -> null
            }
        }
        for (line in lines) {
            val mj = reJava.find(line)
            if (mj != null) {
                val cls = classify(mj.groupValues[2].toIntOrNull(), null, mj.groupValues[3])
                if (cls != null) out += cls to mj.groupValues[1]
                continue
            }
            if (!line.contains("emperature")) continue
            val ma = reAidl.find(line)
            if (ma != null) {
                val cls = classify(null, ma.groupValues[2], ma.groupValues[3])
                if (cls != null) out += cls to ma.groupValues[1]
                continue
            }
            val mr = reAidlRev.find(line)
            if (mr != null) {
                val cls = classify(null, mr.groupValues[1], mr.groupValues[2])
                if (cls != null) out += cls to mr.groupValues[3]
            }
        }
        return out
    }

    /** Discard stream lines until our marker echo comes back —
     * used to resync after a timed-out batch left lines in flight.
     * The shell runs commands sequentially, so everything stale
     * precedes the marker. False = the shell is wedged; caller
     * restarts it. */
    private fun resync(): Boolean {
        val q = lineQueue ?: return false
        val w = stdin ?: return false
        val tag = "RFLUSH ${++seq}"
        try {
            w.write("echo $tag\n")
            w.flush()
        } catch (_: Exception) {
            return false
        }
        val deadline = System.currentTimeMillis() + 1_500
        while (System.currentTimeMillis() < deadline) {
            val line = try {
                q.poll(deadline - System.currentTimeMillis(), TimeUnit.MILLISECONDS)
            } catch (_: InterruptedException) {
                null
            } ?: return false
            if (line == tag) {
                streamDirty = false
                return true
            }
        }
        return false
    }

    /**
     * One sampling cycle through the root shell. Returns null when
     * root is off / unavailable — the caller then uses its
     * direct-read path for this cycle. Never probes (no prompts
     * from background sampling).
     *
     * v0.14.2 completion semantics (the v0.14.1 root cause, from
     * the 2026-11-01 real-device evidence: probe AVAILABLE, every
     * batch null, ALL fields degraded together): the old code
     * demanded the end marker within 1.2 s, DISCARDED everything
     * otherwise, and killed the shell on timeout — with a 5 s
     * restart throttle every later cycle restarted cold and blew
     * the same deadline, forever. Now: a 4 s budget, PARTIAL
     * batches are returned (the caller falls back per-field), a
     * timeout leaves the shell alive and marks the stream dirty
     * for a marker resync next cycle, and every outcome is
     * recorded in [lastBatchDiag] instead of being swallowed.
     */
    fun batch(context: Context): Batch? {
        if (state != State.AVAILABLE) return null
        if (!Prefs.rootPerfEnabled(context)) return null
        synchronized(readLock) {
            val t0 = System.currentTimeMillis()
            // (Re)open the shell if it died, rate-limited so a sick
            // su can't spin.
            val alive = process?.let { try { it.exitValue(); false } catch (_: IllegalThreadStateException) { true } } ?: false
            if (!alive) {
                if (System.currentTimeMillis() - lastShellStartMs < 2_000) return null
                if (!startShell()) {
                    setBatchDiag("io")
                    return null
                }
            }
            if (streamDirty && !resync()) {
                closeShell()
                streamDirty = false
                setBatchDiag("resync-fail")
                return null
            }
            val q = lineQueue ?: return null
            val w = stdin ?: return null
            val mySeq = ++seq
            batchCount++
            val includeHal = batchCount % 5 == 1
            try {
                // Drop lines queued while the shell sat idle (none
                // are expected — the shell only speaks when spoken
                // to — but a stray line must not poison the parse).
                while (q.poll() != null) { /* drain */ }
                w.write(batchCommand(mySeq, includeHal))
                w.flush()
            } catch (_: Exception) {
                closeShell()
                setBatchDiag("io")
                return null
            }
            val procLines = mutableListOf<String>()
            val thermals = mutableListOf<Pair<String, String>>()
            val gpuLoad = mutableMapOf<String, String>()
            val gpuFreq = mutableMapOf<String, String>()
            val gpuStatusLines = mutableListOf<String>()
            val gpuVarLines = mutableListOf<String>()
            val devfreq = mutableListOf<Triple<String, String, String>>()
            val halLines = mutableListOf<String>()
            var section = ""
            var sawHeader = false
            var sawEnd = false
            val deadline = System.currentTimeMillis() + 4_000
            while (System.currentTimeMillis() < deadline) {
                val line = try {
                    q.poll(deadline - System.currentTimeMillis(), TimeUnit.MILLISECONDS)
                } catch (_: InterruptedException) {
                    null
                } ?: break
                when {
                    line == "RBH $mySeq" -> { sawHeader = true; section = "STAT" }
                    !sawHeader -> continue
                    line == "RBE $mySeq" -> { sawEnd = true; break }
                    line == "RBS THERMAL" -> section = "THERMAL"
                    line == "RBS GPULOAD" -> section = "GPULOAD"
                    line == "RBS GPUFREQ" -> section = "GPUFREQ"
                    line == "RBS GPUVAR" -> section = "GPUVAR"
                    line == "RBS GPUSTAT" -> section = "GPUSTAT"
                    line == "RBS DEVFREQ" -> section = "DEVFREQ"
                    line == "RBS HALTHERM" -> section = "HALTHERM"
                    section == "STAT" -> procLines += line
                    section == "THERMAL" && line.startsWith("TZ ") -> {
                        val rest = line.substring(3)
                        val sp = rest.lastIndexOf(' ')
                        if (sp > 0) thermals += rest.substring(0, sp) to rest.substring(sp + 1)
                        else if (rest.isNotEmpty()) thermals += rest to ""
                    }
                    section == "GPULOAD" && line.startsWith("GL ") -> {
                        val rest = line.substring(3)
                        val sp = rest.indexOf(' ')
                        if (sp > 0) gpuLoad[rest.substring(0, sp)] = rest.substring(sp + 1).trim()
                        else gpuLoad[rest] = ""
                    }
                    section == "GPUFREQ" && line.startsWith("GF ") -> {
                        val rest = line.substring(3)
                        val sp = rest.indexOf(' ')
                        if (sp > 0) gpuFreq[rest.substring(0, sp)] = rest.substring(sp + 1).trim()
                        else gpuFreq[rest] = ""
                    }
                    section == "GPUSTAT" && line.startsWith("GS ") -> {
                        gpuStatusLines += line.substring(3)
                    }
                    section == "GPUVAR" && line.startsWith("GV ") -> {
                        gpuVarLines += line.substring(3)
                    }
                    section == "DEVFREQ" && line.startsWith("DF ") -> {
                        val parts = line.substring(3).split(' ', limit = 3)
                        if (parts.isNotEmpty()) {
                            devfreq += Triple(
                                parts[0],
                                parts.getOrNull(1) ?: "",
                                parts.getOrNull(2) ?: ""
                            )
                        }
                    }
                    section == "HALTHERM" -> halLines += line
                }
            }
            lastBatchMs = System.currentTimeMillis() - t0
            if (includeHal && halLines.isNotEmpty()) {
                parseHalThermals(halLines).takeIf { it.isNotEmpty() }?.let { halThermalsCache = it }
            }
            if (gpuVarLines.isNotEmpty()) {
                gpuFreq["/proc/gpufreq/gpufreq_var_dump"] =
                    gpuVarLines.joinToString("\n")
            }
            return when {
                sawEnd -> {
                    // The chain answered end-to-end yet read NOTHING
                    // (no /proc/stat, no GPU node, no zone) — the
                    // shell's reads are being denied despite the
                    // grant; say so instead of a bland "ok".
                    val readNothing = procLines.isEmpty() &&
                        gpuLoad.values.all { it.isBlank() } &&
                        gpuFreq.values.all { it.isBlank() } &&
                        thermals.isEmpty()
                    setBatchDiag(if (readNothing) "empty" else "ok")
                    Batch(procLines, thermals, halThermalsCache, gpuLoad, gpuFreq, gpuStatusLines.joinToString("\n"), devfreq)
                }
                sawHeader -> {
                    // Partial: keep what arrived; leftover lines
                    // may still be in flight — resync next cycle.
                    streamDirty = true
                    setBatchDiag("partial")
                    Batch(procLines, thermals, halThermalsCache, gpuLoad, gpuFreq, gpuStatusLines.joinToString("\n"), devfreq)
                }
                else -> {
                    streamDirty = true
                    setBatchDiag("no-header")
                    null
                }
            }
        }
    }

    // ---------- v0.15.89 tombstone excerpt ----------

    @Volatile private var tombstonePullRunning = false

    /** The one fixed tombstone script (all literals assembled in
     * code; the only interpolation is the crashed pid, an Int from
     * the system's own exit record). Two newest-first passes over
     * the text tombstones: exact pid first — a recycled pid could
     * theoretically collide, so the fallback pass requires our own
     * process-name line — then a bounded head of the match (the
     * header, registers and the CRASHING thread's backtrace lead
     * every tombstone; later threads are bystanders). */
    private fun tombstoneScript(pid: Int): String {
        val sb = StringBuilder()
        sb.append("for f in $(ls -t ").append(TOMBSTONE_ROOT).append("/tombstone_* 2>/dev/null | head -8); do ")
        sb.append("case \"\$f\" in *.pb) continue;; esac; ")
        if (pid > 0) {
            sb.append("if grep -q \"pid: ").append(pid).append(",\" \"\$f\" 2>/dev/null; then ")
            sb.append("echo \"TOMBFILE \$f\"; head -n 140 \"\$f\" 2>/dev/null; exit 0; fi; ")
        }
        sb.append("done; ")
        sb.append("for f in $(ls -t ").append(TOMBSTONE_ROOT).append("/tombstone_* 2>/dev/null | head -8); do ")
        sb.append("case \"\$f\" in *.pb) continue;; esac; ")
        sb.append("if grep -q \">>> com.haodaer.cinema <<<\" \"\$f\" 2>/dev/null; then ")
        sb.append("echo \"TOMBFILE \$f\"; head -n 140 \"\$f\" 2>/dev/null; exit 0; fi; done; ")
        sb.append("echo TOMBFILE_NONE")
        return sb.toString()
    }

    /**
     * If CrashLog has a native crash waiting, pull its tombstone
     * excerpt through a one-shot root shell and hand it over.
     * Deferred by design: this only runs once root is AVAILABLE
     * (probe success or an already-live shell) — it never probes
     * and never pops a grant dialog on its own. One attempt per
     * pending crash; whatever the outcome, the pending entry is
     * settled so a rotated-away tombstone can't nag forever.
     */
    fun pullPendingTombstone(context: Context) {
        val app = context.applicationContext
        if (state != State.AVAILABLE) return
        if (!Prefs.rootPerfEnabled(app)) return
        val pending = CrashLog.pendingTombstone(app) ?: return
        synchronized(this) {
            if (tombstonePullRunning) return
            tombstonePullRunning = true
        }
        thread(name = "tombstone-pull", isDaemon = true) {
            try {
                val p = ProcessBuilder("su", "-c", tombstoneScript(pending.first))
                    .redirectErrorStream(true).start()
                val finished = p.waitFor(20, TimeUnit.SECONDS)
                val out = if (finished) {
                    try { p.inputStream.bufferedReader().readText() } catch (_: Exception) { "" }
                } else {
                    p.destroy()
                    ""
                }
                val firstLine = out.lineSequence().firstOrNull()?.trim() ?: ""
                when {
                    firstLine.startsWith("TOMBFILE ") && out.length > firstLine.length + 1 -> {
                        val excerpt = out.substring(firstLine.length + 1).trim()
                        CrashLog.storeTombstoneExcerpt(app, firstLine.removePrefix("TOMBFILE "), excerpt)
                    }
                    else -> {
                        // No matching tombstone (rotated away, or
                        // tombstoned never wrote one): settle the
                        // pending entry with the miss on record.
                        CrashLog.storeTombstoneExcerpt(app, "", null)
                    }
                }
            } catch (_: Exception) {
                try { CrashLog.storeTombstoneExcerpt(app, "", null) } catch (_: Exception) {}
            } finally {
                tombstonePullRunning = false
            }
        }
    }
}

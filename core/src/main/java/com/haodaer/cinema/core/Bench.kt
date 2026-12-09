package com.haodaer.cinema.core

import android.content.Context
import org.json.JSONArray
import org.json.JSONObject
import java.io.File

/**
 * v0.15.20: 一键性能测试 (benchmark). From a title's detail page:
 * the SAME segment (60 s from the saved position, or 0) is played
 * by all three kernels back to back — Exo → IJK → MPV — while a
 * per-second PerfSampler feed accumulates the system picture
 * (whole-device CPU, GPU load/freq, SoC temperature, power) plus
 * per-kernel facts (dropped frames where the kernel exposes
 * them, stall seconds measured from position advance). The run
 * ends on a three-kernel scorecard and is archived to
 * bench_records.json — the raw material the smart scheduler's
 * hand-set cost constants get calibrated against.
 *
 * Orchestration: a file-backed session (bench_session.json)
 * carries the run across the three player activities; each
 * activity only ever runs ITS stage, and only when launched
 * with the "bench" intent extra AND the session's current stage
 * matches its kernel — a stale session can never hijack normal
 * playback. Aborting (banner tap) clears the session and the
 * current stage simply becomes a normal playback.
 */

data class BenchStageResult(
    val kernel: Int,
    val seconds: Int,
    val samples: Int,
    val avgCpuPct: Int?,
    val avgGpuLoadPct: Int?,
    val avgGpuFreqMhz: Int?,
    val maxSocTempC: Float?,
    val avgPowerW: Double?,
    val droppedFrames: Long?,
    val stallTicks: Int,
    val decoderLabel: String
) {
    fun kernelName(): String = KERNEL_NAMES.getOrElse(kernel) { "?" }

    fun toJson(): JSONObject = JSONObject().apply {
        put("k", kernel); put("sec", seconds); put("n", samples)
        avgCpuPct?.let { put("cpu", it) }
        avgGpuLoadPct?.let { put("gl", it) }
        avgGpuFreqMhz?.let { put("gf", it) }
        maxSocTempC?.let { put("soc", it.toDouble()) }
        avgPowerW?.let { put("pw", it) }
        droppedFrames?.let { put("drop", it) }
        put("stall", stallTicks); put("label", decoderLabel)
    }

    companion object {
        val KERNEL_NAMES = listOf("Exo", "IJK", "MPV")

        fun fromJson(o: JSONObject): BenchStageResult = BenchStageResult(
            kernel = o.optInt("k"),
            seconds = o.optInt("sec"),
            samples = o.optInt("n"),
            avgCpuPct = if (o.has("cpu")) o.optInt("cpu") else null,
            avgGpuLoadPct = if (o.has("gl")) o.optInt("gl") else null,
            avgGpuFreqMhz = if (o.has("gf")) o.optInt("gf") else null,
            maxSocTempC = if (o.has("soc")) o.optDouble("soc").toFloat() else null,
            avgPowerW = if (o.has("pw")) o.optDouble("pw") else null,
            droppedFrames = if (o.has("drop")) o.optLong("drop") else null,
            stallTicks = o.optInt("stall"),
            decoderLabel = o.optString("label")
        )
    }
}

data class BenchRecord(
    val startMs: Long,
    val title: String,
    val stages: List<BenchStageResult>
)

object BenchRecords {
    private const val FILE_NAME = "bench_records.json"
    private const val MAX_KEEP = 50

    private fun file(context: Context): File =
        File(context.applicationContext.filesDir, FILE_NAME)

    fun append(context: Context, rec: BenchRecord) {
        try {
            val all = loadAll(context).toMutableList()
            all.add(0, rec)
            val arr = JSONArray()
            for (r in all.take(MAX_KEEP)) {
                arr.put(JSONObject().apply {
                    put("t", r.startMs)
                    put("title", r.title)
                    val st = JSONArray()
                    r.stages.forEach { st.put(it.toJson()) }
                    put("stages", st)
                })
            }
            file(context).writeText(arr.toString())
        } catch (_: Exception) {
        }
    }

    fun loadAll(context: Context): List<BenchRecord> = try {
        val arr = JSONArray(file(context).readText())
        (0 until arr.length()).map { i ->
            val o = arr.getJSONObject(i)
            val st = o.optJSONArray("stages") ?: JSONArray()
            BenchRecord(
                startMs = o.optLong("t"),
                title = o.optString("title"),
                stages = (0 until st.length()).map { BenchStageResult.fromJson(st.getJSONObject(it)) }
            )
        }
    } catch (_: Exception) {
        emptyList()
    }

    /** The scorecard text — identical in the end-of-run dialog
     * and the diagnostic log, so what the user read is what a
     * pasted log proves. Missing metrics say 不可读， never 0. */
    fun scorecardText(rec: BenchRecord): String {
        val sb = StringBuilder()
        sb.append("《${rec.title}》三内核同段 ${BenchSession.SEGMENT_SECONDS} 秒\n")
        for (s in rec.stages.sortedBy { it.kernel }) {
            sb.append("\n${s.kernelName()}")
            if (s.decoderLabel.isNotBlank()) sb.append(" · ${s.decoderLabel}")
            sb.append("\n  整机 CPU ").append(s.avgCpuPct?.let { "$it%" } ?: "不可读")
            sb.append(" · GPU 占用 ").append(s.avgGpuLoadPct?.let { "$it%" } ?: "不可读")
            sb.append(" · GPU 频率 ").append(s.avgGpuFreqMhz?.let { "$it MHz" } ?: "不可读")
            sb.append("\n  SoC 最高 ").append(s.maxSocTempC?.let { String.format("%.1f℃", it) } ?: "不可读")
            sb.append(" · 平均功耗 ").append(s.avgPowerW?.let { String.format("约 %.2f W", it) } ?: "不可读")
            sb.append(" · 丢帧 ").append(s.droppedFrames?.toString() ?: "不可读")
            sb.append(" · 卡顿 ${s.stallTicks} 秒")
            if (s.seconds < BenchSession.SEGMENT_SECONDS) {
                sb.append("\n  （本段只测了 ${s.seconds} 秒：片长不足或提前结束）")
            }
        }
        return sb.toString()
    }
}

/** Per-second accumulator for one stage. Fed from PerfSampler
 * snaps; power follows the HUD's calibre (current × voltage
 * from the same battery snap). */
class BenchAccumulator {
    private var n = 0
    private var cpuSum = 0L
    private var cpuN = 0
    private var gpuLoadSum = 0L
    private var gpuLoadN = 0
    private var gpuFreqSum = 0L
    private var gpuFreqN = 0
    private var maxSoc: Float? = null
    private var powerSum = 0.0
    private var powerN = 0

    fun add(s: PerfSampler.Snap) {
        n++
        s.cpuTotalPct?.let { cpuSum += it; cpuN++ }
        s.gpuLoadPct?.let { gpuLoadSum += it; gpuLoadN++ }
        s.gpuFreqMhz?.let { gpuFreqSum += it; gpuFreqN++ }
        val soc = s.thermals["SoC"] ?: s.thermals["CPU"] ?: s.thermals["GPU"]
        if (soc != null) maxSoc = maxOf(maxSoc ?: soc, soc)
        val b = s.battery
        if (b != null && b.currentMa != null && b.voltageMv != null &&
            b.currentMa > 0 && b.voltageMv > 0
        ) {
            powerSum += b.currentMa / 1000.0 * (b.voltageMv / 1000.0)
            powerN++
        }
    }

    fun build(
        kernel: Int, seconds: Int, dropped: Long?, stalls: Int, label: String
    ): BenchStageResult = BenchStageResult(
        kernel = kernel,
        seconds = seconds,
        samples = n,
        avgCpuPct = if (cpuN > 0) (cpuSum / cpuN).toInt() else null,
        avgGpuLoadPct = if (gpuLoadN > 0) (gpuLoadSum / gpuLoadN).toInt() else null,
        avgGpuFreqMhz = if (gpuFreqN > 0) (gpuFreqSum / gpuFreqN).toInt() else null,
        maxSocTempC = maxSoc,
        avgPowerW = if (powerN > 0) powerSum / powerN else null,
        droppedFrames = dropped,
        stallTicks = stalls,
        decoderLabel = label
    )
}

object BenchSession {
    const val SEGMENT_SECONDS = 60
    private const val FILE_NAME = "bench_session.json"
    private const val MAX_AGE_MS = 30L * 60 * 1000

    data class Session(
        val uri: String,
        val title: String,
        val sourceId: String,
        val isEpisode: Boolean,
        val startMs: Long,
        val stage: Int,
        val results: List<BenchStageResult>,
        val createdAt: Long
    ) {
        fun item(): VideoItem = VideoItem(
            uri = uri, title = title,
            kind = if (isEpisode) Kind.EPISODE else Kind.MOVIE,
            showName = null, season = null, episode = null,
            modified = 0L, sourceId = sourceId
        )
    }

    private fun file(context: Context): File =
        File(context.applicationContext.filesDir, FILE_NAME)

    fun start(context: Context, item: VideoItem, startMs: Long) {
        val s = Session(
            uri = item.uri, title = item.title, sourceId = item.sourceId,
            isEpisode = item.kind == Kind.EPISODE,
            startMs = startMs.coerceAtLeast(0),
            stage = 0, results = emptyList(),
            createdAt = System.currentTimeMillis()
        )
        save(context, s)
        DiagLog.log("性能", "跑分开始：《${item.title}》同段 ${SEGMENT_SECONDS}s 起点 ${startMs}ms")
    }

    fun load(context: Context): Session? = try {
        val o = JSONObject(file(context).readText())
        val st = o.optJSONArray("results") ?: JSONArray()
        Session(
            uri = o.optString("uri"),
            title = o.optString("title"),
            sourceId = o.optString("sourceId"),
            isEpisode = o.optBoolean("isEpisode"),
            startMs = o.optLong("startMs"),
            stage = o.optInt("stage"),
            results = (0 until st.length()).map { BenchStageResult.fromJson(st.getJSONObject(it)) },
            createdAt = o.optLong("createdAt")
        )
    } catch (_: Exception) {
        null
    }

    private fun save(context: Context, s: Session) {
        try {
            val o = JSONObject().apply {
                put("uri", s.uri); put("title", s.title)
                put("sourceId", s.sourceId); put("isEpisode", s.isEpisode)
                put("startMs", s.startMs); put("stage", s.stage)
                put("createdAt", s.createdAt)
                val arr = JSONArray()
                s.results.forEach { arr.put(it.toJson()) }
                put("results", arr)
            }
            file(context).writeText(o.toString())
        } catch (_: Exception) {
        }
    }

    /** A player activity adopts the session ONLY when it was
     * launched for the bench, the session's current stage is
     * this activity's kernel, the item matches, and the session
     * is fresh — anything else is a normal playback. */
    fun matches(context: Context, kernel: Int, uri: String?): Boolean {
        if (uri == null) return false
        val s = load(context) ?: return false
        return s.stage == kernel && s.uri == uri &&
            System.currentTimeMillis() - s.createdAt < MAX_AGE_MS
    }

    /** Record a finished stage; returns the NEXT kernel index,
     * or null when the run is complete. */
    fun recordStage(context: Context, result: BenchStageResult): Int? {
        val s = load(context) ?: return null
        val next = s.stage + 1
        save(context, s.copy(stage = next, results = s.results + result))
        return if (next <= 2) next else null
    }

    fun complete(context: Context): BenchRecord? {
        val s = load(context) ?: return null
        if (s.results.isEmpty()) return null
        return BenchRecord(s.createdAt, s.title, s.results)
    }

    fun clear(context: Context) {
        try {
            file(context).delete()
        } catch (_: Exception) {
        }
    }
}

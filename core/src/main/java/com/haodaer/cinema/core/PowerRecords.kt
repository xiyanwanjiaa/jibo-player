package com.haodaer.cinema.core

import android.content.Context
import org.json.JSONArray
import org.json.JSONObject
import java.io.File

/**
 * Per-video power-consumption records (v0.10). Stored in a standalone JSON
 * file (filesDir/power_records.json) rather than the Room database, so the
 * watch-progress schema — and its migration risk — stays untouched.
 *
 * Every figure is a WHOLE-DEVICE estimate (screen + SoC + system, sampled
 * from BatteryManager's BATTERY_PROPERTY_CURRENT_NOW), never an app-only
 * measurement; the UI labels it as such wherever a record is shown.
 */
data class PowerRecord(
    /** Recording start, wall-clock ms; doubles as the record id. */
    val startMs: Long,
    /** Recording end, wall-clock ms. */
    val endMs: Long,
    /** Title of the video that was playing when recording started. */
    val title: String,
    /** Battery level at start / end, percent. */
    val startLevel: Int,
    val endLevel: Int,
    /** Estimated consumption, mAh; null when neither current sampling nor
     * the capacity fallback could produce a number. */
    val mah: Double?,
    /** Mean discharge current over the recording, mA; null when the
     * current interface yielded no samples at all. */
    val avgCurrentMa: Int?,
    /** Mean power (mean current × mean voltage), watts; null likewise. */
    val avgPowerW: Double?,
    /** True when [mah] came from the level-delta × design-capacity
     * fallback instead of integrating sampled current. */
    val byLevelFallback: Boolean,
    /** Note when the user switched items mid-recording, e.g. 期间切至《X》. */
    val note: String?
) {
    val durationMs: Long get() = (endMs - startMs).coerceAtLeast(0)
    val levelDrop: Int get() = startLevel - endLevel

    /** Consumption rate normalised to one hour, for comparing videos. */
    val mahPerHour: Double?
        get() {
            val m = mah ?: return null
            val h = durationMs / 3_600_000.0
            return if (h > 0) m / h else null
        }
}

object PowerRecords {
    private const val FILE_NAME = "power_records.json"

    private fun file(context: Context): File = File(context.filesDir, FILE_NAME)

    /** All records, newest first. Corrupt/missing file → empty list. */
    fun loadAll(context: Context): List<PowerRecord> {
        val f = file(context)
        if (!f.exists()) return emptyList()
        return try {
            val arr = JSONArray(f.readText())
            val out = ArrayList<PowerRecord>(arr.length())
            for (i in 0 until arr.length()) {
                val o = arr.optJSONObject(i) ?: continue
                out += PowerRecord(
                    startMs = o.optLong("startMs"),
                    endMs = o.optLong("endMs"),
                    title = o.optString("title"),
                    startLevel = o.optInt("startLevel", -1),
                    endLevel = o.optInt("endLevel", -1),
                    mah = if (o.has("mah") && !o.isNull("mah")) o.optDouble("mah") else null,
                    avgCurrentMa = if (o.has("avgMa") && !o.isNull("avgMa")) o.optInt("avgMa") else null,
                    avgPowerW = if (o.has("avgW") && !o.isNull("avgW")) o.optDouble("avgW") else null,
                    byLevelFallback = o.optBoolean("byLevel", false),
                    note = o.optString("note").ifBlank { null }
                )
            }
            out.sortedByDescending { it.startMs }
        } catch (_: Exception) {
            emptyList()
        }
    }

    private fun saveAll(context: Context, records: List<PowerRecord>) {
        try {
            val arr = JSONArray()
            for (r in records) {
                val o = JSONObject()
                o.put("startMs", r.startMs)
                o.put("endMs", r.endMs)
                o.put("title", r.title)
                o.put("startLevel", r.startLevel)
                o.put("endLevel", r.endLevel)
                if (r.mah != null) o.put("mah", r.mah)
                if (r.avgCurrentMa != null) o.put("avgMa", r.avgCurrentMa)
                if (r.avgPowerW != null) o.put("avgW", r.avgPowerW)
                o.put("byLevel", r.byLevelFallback)
                if (r.note != null) o.put("note", r.note)
                arr.put(o)
            }
            file(context).writeText(arr.toString())
        } catch (_: Exception) {
            // A failed history write must never disturb playback.
        }
    }

    fun append(context: Context, record: PowerRecord) {
        saveAll(context, loadAll(context) + record)
    }

    fun delete(context: Context, startMs: Long) {
        saveAll(context, loadAll(context).filter { it.startMs != startMs })
    }

    fun clear(context: Context) {
        try { file(context).delete() } catch (_: Exception) {}
    }
}

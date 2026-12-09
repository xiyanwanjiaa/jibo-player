package com.haodaer.cinema
import com.haodaer.cinema.core.PureSr

import android.content.Context
import org.json.JSONArray
import org.json.JSONObject
import java.io.File

/** v0.15.82 passive SR calibration ledger (design approved
 * 2026-11-03, shipped slim with the bitrate defence).
 *
 * While smart SR plays, each continuous same-chain segment
 * of at least 20 s of PLAYING time becomes one sample keyed
 * by (chain category × height class × fps tier): bad when
 * the segment saw a render-driven drop step-down or a
 * render mistimed rate above 2 %. Samples live in
 * filesDir/sr_learn.json (sidecar, like DeviceProfile —
 * survives upgrades, never leaves the device), last 12 per
 * key. At file start, a key with ≥3 samples and ≥50 % bad
 * starts one rung down (see PureSr.learnStartOffset).
 *
 * 拉满 never participates. A corrupt ledger reads as empty;
 * every value is re-validated on load. */
object SrLearn {

    private const val MAX_PER_KEY = 12

    @Volatile private var cache: MutableMap<String, MutableList<Boolean>>? = null

    private fun file(ctx: Context): File = File(ctx.filesDir, "sr_learn.json")

    @Synchronized
    private fun load(ctx: Context): MutableMap<String, MutableList<Boolean>> {
        cache?.let { return it }
        val map = mutableMapOf<String, MutableList<Boolean>>()
        try {
            val f = file(ctx)
            if (f.exists()) {
                val root = JSONObject(f.readText())
                for (k in root.keys()) {
                    val arr = root.optJSONArray(k) ?: continue
                    val list = mutableListOf<Boolean>()
                    for (i in 0 until arr.length()) {
                        list.add(arr.optBoolean(i, false))
                    }
                    if (list.isNotEmpty()) {
                        map[k] = list.takeLast(MAX_PER_KEY).toMutableList()
                    }
                }
            }
        } catch (_: Exception) {
            map.clear()
        }
        cache = map
        return map
    }

    @Synchronized
    fun record(ctx: Context, key: String, bad: Boolean) {
        if (key.isEmpty()) return
        val map = load(ctx)
        val list = map.getOrPut(key) { mutableListOf() }
        list.add(bad)
        while (list.size > MAX_PER_KEY) list.removeAt(0)
        try {
            val root = JSONObject()
            for ((k, v) in map) {
                val arr = JSONArray()
                for (b in v) arr.put(b)
                root.put(k, arr)
            }
            file(ctx).writeText(root.toString())
        } catch (_: Exception) {
        }
    }

    fun startOffset(ctx: Context, key: String): Int {
        if (key.isEmpty()) return 0
        val list = synchronized(this) { load(ctx)[key]?.toList() } ?: return 0
        return PureSr.learnStartOffset(list)
    }

    fun sampleCount(ctx: Context, key: String): Int {
        if (key.isEmpty()) return 0
        return synchronized(this) { load(ctx)[key]?.size } ?: 0
    }

    fun badCount(ctx: Context, key: String): Int {
        if (key.isEmpty()) return 0
        return synchronized(this) { load(ctx)[key]?.count { it } } ?: 0
    }
}

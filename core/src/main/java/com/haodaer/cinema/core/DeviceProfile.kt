package com.haodaer.cinema.core

import android.content.Context
import android.os.Build
import org.json.JSONObject
import java.io.File

/**
 * v0.15.19: device capability profile — WHICH monitoring source
 * tells the truth on THIS device, decided by evidence instead of
 * a fixed candidate order.
 *
 * Why: the pre-profile sampler picked the first parseable GPU
 * freq/load node from a static table. That order was researched
 * on one MediaTek flagship; on other silicon it confidently
 * misleads (the LG Q910's devfreq node reports kHz as MHz —
 * "5150000 MHz" — and GED's current_freqency reports the STACK
 * rail's number, not the GPU's). A source that merely PARSES is
 * not a source that tells the truth.
 *
 * How: while no profile exists, every PerfSampler.sample() feeds
 * ALL candidate readings here (root-batch maps already carry
 * every answering node, so this costs no extra I/O). After
 * [CENSUS_ROUNDS] rounds the census finalizes per metric:
 *  - admission: the source produced a value in at least half
 *    the rounds;
 *  - agreement: rounds where two admitted sources read within
 *    tolerance of each other (freq 5% / load 10 points);
 *  - the winner is picked by structural priority (hardware
 *    meters first), then agreement, then hit count;
 *  - a winner is VERIFIED (earns the HUD √) when it agreed with
 *    a peer in ≥2 rounds, or it is a hardware meter / busy-pair
 *    counter (self-normalizing by construction), or it is the
 *    sole admitted source AND demonstrably moved during the
 *    census (liveness — the 87.8 °C stuck-sensor lesson).
 * The profile persists per build fingerprint; a ROM change or
 * a winner that stops answering (15 consecutive misses) throws
 * it away and re-runs the census — the profile can fail loudly
 * in the diagnostic log, never silently.
 */
object DeviceProfile {

    data class Winner(val source: String, val verified: Boolean)

    data class Profile(val gpuFreq: Winner?, val gpuLoad: Winner?)

    private const val FILE_NAME = "device_profile.json"
    private const val CENSUS_ROUNDS = 10
    private const val MISS_LIMIT = 15

    @Volatile private var loaded: Profile? = null
    @Volatile private var loadAttempted = false
    @Volatile private var censusDone = false

    /** v0.15.50: consecutive both-empty census rounds (see
     * finalize) — bounds the re-arm loop on source-less devices. */
    @Volatile private var emptyFinalizes = 0

    private fun fingerprint(): String =
        (Build.FINGERPRINT ?: "") + "|" + (Build.DEVICE ?: "")

    /** Own package's versionCode (0 when unreadable — the
     * empty-slot re-census in current() then simply never fires,
     * failing safe toward the settled profile). */
    private fun appVersionCode(context: Context): Int = try {
        val pi = context.packageManager.getPackageInfo(context.packageName, 0)
        if (Build.VERSION.SDK_INT >= 28) pi.longVersionCode.toInt()
        else @Suppress("DEPRECATION") pi.versionCode
    } catch (_: Exception) {
        0
    }

    private fun file(context: Context): File =
        File(context.applicationContext.filesDir, FILE_NAME)

    /** The persisted profile for THIS build fingerprint, or null
     * while the census has not finalized (or after invalidation). */
    fun current(context: Context): Profile? {
        loaded?.let { return it }
        if (loadAttempted) return null
        loadAttempted = true
        var savedAv = 0
        val p = try {
            val obj = JSONObject(file(context).readText())
            if (obj.optString("fp") != fingerprint()) null
            else {
                savedAv = obj.optInt("av", 0)
                Profile(
                    winnerOf(obj.optJSONObject("freq")),
                    winnerOf(obj.optJSONObject("load"))
                )
            }
        } catch (_: Exception) {
            null
        }
        // v0.15.27: a profile persisted by an older build may carry
        // the banned GED stack-rail source as its freq winner (it won
        // two censuses in the field). Such a profile is void on
        // sight: skip it and let a fresh census run instead of
        // waiting for the 15-miss self-heal.
        if (p != null && p.gpuFreq?.source?.contains("current_freq") == true) {
            DiagLog.log("性能", "设备档案作废（频率胜出源为已除名的 GED 堆叠轨读数），重新普查")
            return null
        }
        // v0.15.44: a profile that finalized with an EMPTY winner
        // slot predates any source a later release may add for
        // that metric — field case: the Note's profile settled in
        // the 0.15.1x era with no freq winner, so 0.15.43's new
        // gpufreq-v1 candidate could never be censused (observe()
        // is gated on current() == null) and the HUD would have
        // stayed 不可读 forever. Void such a profile ONCE per app
        // version (the "av" stamp written by persist) so new
        // candidates get their census; a slot that is still empty
        // after the re-census simply re-finalizes and waits for
        // the next version.
        if (p != null && (p.gpuFreq == null || p.gpuLoad == null) &&
            savedAv < appVersionCode(context)
        ) {
            DiagLog.log("性能", "设备档案有空缺胜出位且版本较旧，作废重新普查（新版本可能已带来新的读数源）")
            return null
        }
        // v0.15.46: identity-verified sources (hardware-measured
        // clocks: Fmeter, gpufreq-v1 var_dump) can sit in a
        // profile persisted BEFORE their identity rule existed —
        // the Note's var_dump winner finalized under 0.15.44
        // with verified=false, and since the slot isn't empty
        // it never re-censuses, so it would have worn no √
        // forever. Upgrade the flag at load.
        val effective = if (p == null) null else Profile(
            p.gpuFreq?.let { w ->
                if (!w.verified &&
                    (w.source == "fmeter" || w.source.contains("gpufreq_var_dump"))
                ) w.copy(verified = true) else w
            },
            p.gpuLoad
        )
        if (effective != null) {
            loaded = effective
            censusDone = true
        }
        return effective
    }

    private fun winnerOf(o: JSONObject?): Winner? {
        if (o == null) return null
        val src = o.optString("src")
        return if (src.isEmpty()) null else Winner(src, o.optBoolean("verified"))
    }

    private fun persist(context: Context, p: Profile) {
        try {
            val obj = JSONObject()
            obj.put("fp", fingerprint())
            obj.put("v", 1)
            obj.put("av", appVersionCode(context))
            p.gpuFreq?.let {
                obj.put("freq", JSONObject().put("src", it.source).put("verified", it.verified))
            }
            p.gpuLoad?.let {
                obj.put("load", JSONObject().put("src", it.source).put("verified", it.verified))
            }
            file(context).writeText(obj.toString())
        } catch (_: Exception) {
        }
    }

    fun invalidate(context: Context, why: String) {
        try {
            file(context).delete()
        } catch (_: Exception) {
        }
        loaded = null
        censusDone = false
        emptyFinalizes = 0
        synchronized(accLock) {
            freqAcc = Acc()
            loadAcc = Acc()
            observeCalls = 0
        }
        freqMisses = 0
        loadMisses = 0
        DiagLog.log("性能", "设备档案失效（$why），重新普查")
    }

    /** v0.15.20: the profile's one-line face for the player info
     * dialogs. Until now the census verdict lived only in the
     * diagnostic log and in the HUD √ marks — the user looked for
     * the feature in the app and couldn't see it anywhere. Source
     * ids are shortened for display (full paths stay in the log
     * line). */
    fun uiSummary(context: Context): String {
        fun short(src: String): String = when {
            src == "fmeter" -> "Fmeter 硬件表"
            src.startsWith("devfreq:") -> "devfreq " + src.removePrefix("devfreq:")
            src.startsWith("path:") -> src.removePrefix("path:").substringAfterLast('/')
            else -> src
        }
        fun w(win: Winner?, label: String): String =
            if (win == null) "$label 未定"
            else "$label ← ${short(win.source)}${if (win.verified) " √" else "（未互证）"}"
        val p = current(context)
        if (p != null && (p.gpuFreq != null || p.gpuLoad != null)) {
            return "设备档案：" + w(p.gpuFreq, "GPU 频率") + " · " + w(p.gpuLoad, "GPU 占用")
        }
        val rounds = synchronized(accLock) { maxOf(freqAcc.rounds, loadAcc.rounds) }
        return if (rounds > 0) {
            "设备档案：普查中（已采样 $rounds/$CENSUS_ROUNDS 轮，开着性能 HUD 播放时进行）"
        } else {
            "设备档案：尚未普查（开着性能 HUD 播放一会儿自动完成）"
        }
    }

    // ---------------- census accumulation ----------------

    private class Acc {
        var rounds = 0
        val seen = mutableMapOf<String, Int>()
        val distinct = mutableMapOf<String, MutableSet<Int>>()
        val agree = mutableMapOf<String, Int>()
        val pairForm = mutableSetOf<String>()

        /** v0.15.50 (audit F6): deep copy for finalize(), which
         * used to read the LIVE accumulators outside accLock
         * while observe() kept mutating them. */
        fun snapshot(): Acc {
            val a = Acc()
            a.rounds = rounds
            a.seen.putAll(seen)
            for ((k, v) in distinct) a.distinct[k] = v.toMutableSet()
            a.agree.putAll(agree)
            a.pairForm.addAll(pairForm)
            return a
        }
    }

    private val accLock = Object()
    private var freqAcc = Acc()
    private var loadAcc = Acc()

    /** Feed one round of candidate readings (sourceId -> value).
     * [pairSources] marks load sources whose raw text was a
     * busy/total pair (self-normalizing hardware counters). */
    @Volatile private var observeCalls = 0

    fun observe(
        context: Context,
        freq: Map<String, Int>,
        load: Map<String, Int>,
        pairSources: Set<String>
    ) {
        if (censusDone) return
        if (freq.isEmpty() && load.isEmpty()) return
        if (current(context) != null) return
        val ready = synchronized(accLock) {
            observeCalls++
            accumulate(freqAcc, freq, isFreq = true, pairSources = emptySet())
            accumulate(loadAcc, load, isFreq = false, pairSources = pairSources)
            observeCalls >= CENSUS_ROUNDS
        }
        if (ready) finalize(context)
    }

    private fun accumulate(
        acc: Acc,
        values: Map<String, Int>,
        isFreq: Boolean,
        pairSources: Set<String>
    ) {
        if (values.isEmpty()) return
        acc.rounds++
        for ((src, v) in values) {
            acc.seen[src] = (acc.seen[src] ?: 0) + 1
            acc.distinct.getOrPut(src) { mutableSetOf() } += v
            if (src in pairSources) acc.pairForm += src
        }
        // Agreement: a source earns a round when ANY peer admitted
        // so far reads within tolerance in this same round.
        val keys = values.keys.toList()
        for (i in keys.indices) {
            val a = values[keys[i]] ?: continue
            var agreed = false
            for (j in keys.indices) {
                if (i == j) continue
                val b = values[keys[j]] ?: continue
                val ok = if (isFreq) {
                    kotlin.math.abs(a - b) <= maxOf(10, b / 20)
                } else {
                    kotlin.math.abs(a - b) <= 10
                }
                if (ok) {
                    agreed = true
                    break
                }
            }
            if (agreed) acc.agree[keys[i]] = (acc.agree[keys[i]] ?: 0) + 1
        }
    }

    private fun finalize(context: Context) {
        val (fAcc, lAcc) = synchronized(accLock) { freqAcc.snapshot() to loadAcc.snapshot() }
        val freq = pickWinner(fAcc, isFreq = true)
        val load = pickWinner(lAcc, isFreq = false)
        // v0.15.50 (audit F7): a both-empty verdict must not
        // persist — the .44 rule only voids empty profiles from
        // OLDER app versions, so an empty one written by THIS
        // version used to freeze for its whole lifetime. Re-arm
        // the census instead; after three empty rounds this
        // process gives up (in memory only, nothing is saved).
        if (freq == null && load == null) {
            emptyFinalizes++
            synchronized(accLock) {
                freqAcc = Acc()
                loadAcc = Acc()
                observeCalls = 0
            }
            if (emptyFinalizes >= 3) {
                censusDone = true
                DiagLog.log(
                    "性能",
                    "设备档案普查完成（多轮采样）：无合格源，本进程不再重试（沿用候选序）"
                )
            } else {
                DiagLog.log("性能", "设备档案普查：本轮无合格源，继续普查")
            }
            return
        }
        // v0.15.84: a freq-empty verdict while the hardware
        // meter (fmeter) WAS seen during the census means the
        // meter merely flickered below admission (root-batch
        // channel dropouts — the .27 field note) — not that the
        // device has no source. Persisting that verdict froze
        // 「GPU 频率=无合格源」 for the whole app version even
        // though the legacy fallback chain kept reading the
        // meter fine. Re-arm instead, sharing the both-empty
        // path's bound of three; past the bound the profile
        // persists as-is and the .44 rule re-opens it at the
        // next app version.
        if (freq == null && (fAcc.seen["fmeter"] ?: 0) > 0 && emptyFinalizes < 3) {
            emptyFinalizes++
            synchronized(accLock) {
                freqAcc = Acc()
                loadAcc = Acc()
                observeCalls = 0
            }
            DiagLog.log(
                "性能",
                "设备档案普查：Fmeter 出现 ${fAcc.seen["fmeter"]}/${fAcc.rounds} 轮未达准入（通道闪断），继续普查（第 $emptyFinalizes 次重整）"
            )
            return
        }
        // v0.15.87: the Qualcomm idle case (Edge S field log
        // 2026-11-05): freq candidates DO deliver consistent
        // readings, but a census that runs while the GPU idles
        // dilutes them under the admission line — clock-gated
        // rounds read as absent, and a constant idle rung never
        // moves, so no winner is crowned and a freq-less profile
        // used to persist for the whole app version. The channel
        // demonstrably works (the load side finalized from the
        // same batch), so the honest verdict is "not yet", not
        // "no source": re-arm and let a later window — playback
        // load, where the clock stays on and varies — finalize.
        // Same bound of three as the paths above.
        val consistentCand = fAcc.seen.entries.firstOrNull { (src, n) ->
            n >= 2 && (fAcc.distinct[src]?.isNotEmpty() == true)
        }
        if (freq == null && load != null && consistentCand != null && emptyFinalizes < 3) {
            emptyFinalizes++
            synchronized(accLock) {
                freqAcc = Acc()
                loadAcc = Acc()
                observeCalls = 0
            }
            DiagLog.log(
                "性能",
                "设备档案普查：频率候选 ${consistentCand.key} 出现 ${consistentCand.value}/${fAcc.rounds} 轮未达准入（疑似闲置恒频/门控稀释），继续普查（第 $emptyFinalizes 次重整）"
            )
            return
        }
        val p = Profile(freq, load)
        loaded = p
        censusDone = true
        persist(context, p)
        DiagLog.log(
            "性能",
            "设备档案普查完成（${fAcc.rounds} 轮采样）：" +
                "GPU 频率=${describe(freq, fAcc)} · GPU 占用=${describe(load, lAcc)}"
        )
    }

    private fun describe(w: Winner?, acc: Acc): String {
        if (w == null) return "无合格源（沿用候选序）"
        val stats = "命中 ${acc.seen[w.source] ?: 0}/${acc.rounds}、" +
            "互证 ${acc.agree[w.source] ?: 0} 轮、" +
            "取值 ${(acc.distinct[w.source]?.size ?: 0)} 种"
        return "${w.source}（$stats${if (w.verified) "，√" else ""}）"
    }

    /** Structural priority: lower wins ties. Hardware meters and
     * the field-researched node order lead; GED's freq node is
     * known to report the stack rail on MediaTek and goes last. */
    private fun priorityOf(source: String, isFreq: Boolean): Int = when {
        source == "fmeter" -> 0
        source.contains("kgsl") -> 1
        source.contains("mtk_mali") -> 1
        // v0.15.43: gpufreq-v1's measured "(real) freq" — a PLL
        // reading like Fmeter, not a target rung.
        source.contains("gpufreq_var_dump") -> 1
        isFreq && source.contains("current_freq") -> 5
        source.startsWith("devfreq:") -> 2
        else -> 3
    }

    private fun pickWinner(acc: Acc, isFreq: Boolean): Winner? {
        if (acc.rounds < 5) return null
        // v0.15.27: GED current_freq* sources are INELIGIBLE for the
        // freq crown, not merely last priority — they report the
        // stack rail and won twice on uptime alone (field logs
        // 2026-11-02 11:24 / 12:28) while the Fmeter source flickered
        // in the batch channel. And when the hardware meter WAS seen
        // during the census but fell short of admission, the honest
        // outcome is NO winner (the HUD falls back to the meter-first
        // legacy chain and shows 不可读 when the meter is silent) —
        // never a stand-in the user would mistake for the real clock.
        val admitted = acc.seen.filter { (_, n) -> n * 2 >= acc.rounds }.keys
            .filter { !(isFreq && it.contains("current_freq")) }
        if (isFreq && (acc.seen["fmeter"] ?: 0) > 0 && "fmeter" !in admitted) return null
        if (admitted.isEmpty()) return null
        val winner = admitted.minWithOrNull(
            compareBy<String>(
                { priorityOf(it, isFreq) },
                { -(acc.agree[it] ?: 0) },
                { -(acc.seen[it] ?: 0) }
            )
        ) ?: return null
        val moved = (acc.distinct[winner]?.size ?: 0) >= 2
        val verified = (acc.agree[winner] ?: 0) >= 2 ||
            winner == "fmeter" ||
            // v0.15.45: gpufreq-v1's var_dump "(real) freq" is a
            // PLL-measured clock like Fmeter — verified by
            // identity. The movement clause alone would deny it
            // spuriously whenever the census happens to run
            // while the GPU idles on one rung (field: Note's
            // census saw a single 350 MHz value in 10 rounds).
            winner.contains("gpufreq_var_dump") ||
            winner in acc.pairForm ||
            (admitted.size == 1 && moved)
        return Winner(winner, verified)
    }

    // ---------------- winner liveness (self-healing) ----------------

    @Volatile private var freqMisses = 0
    @Volatile private var loadMisses = 0

    /** Called each sample with whether the profile's freq winner
     * actually delivered. Persistent silence invalidates the
     * profile so the census re-runs instead of the HUD quietly
     * falling back forever. */
    fun noteFreqWinnerAlive(context: Context, alive: Boolean) {
        if (!censusDone) return
        if (alive) {
            freqMisses = 0
            return
        }
        if (++freqMisses >= MISS_LIMIT) invalidate(context, "频率胜出源连续 $MISS_LIMIT 次采样无读数")
    }

    fun noteLoadWinnerAlive(context: Context, alive: Boolean) {
        if (!censusDone) return
        if (alive) {
            loadMisses = 0
            return
        }
        if (++loadMisses >= MISS_LIMIT) invalidate(context, "占用胜出源连续 $MISS_LIMIT 次采样无读数")
    }
}

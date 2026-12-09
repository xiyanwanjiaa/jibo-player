package com.haodaer.cinema.core

/**
* Pure, Android-free logic (底盘 B extraction) — title cleaning,
* episode parsing, OPP-table parsing and candidate scoring, lifted
* out of CoverArt / Scanner / GpuBoost so the rules can be unit
* tested on the JVM. Production code delegates here; the bodies are
* the original implementations, moved verbatim.
*/
object PureText {

fun normalizeTitle(s: String): String =
s.lowercase().filter { it.isLetterOrDigit()}

/** Release-junk tokens that poison the Douban suggest query when
* they ride along in a scene file name: language tags, HDR/DV
* markers, audio-format tags, rip/source tags. v0.14.13 — the
* Venom case: "… 2024 Eng Fre Ger Ita Spa Tha Tur Hybrid DV HDR
* Atmos-SGF" queried verbatim returned no candidate at all, so
* the (lenient) scoring stage never even ran. */
private val RELEASE_JUNK = setOf(
"eng", "fre", "ger", "ita", "spa", "tha", "tur", "chi", "jpn", "kor",
"rus", "por", "dut", "swe", "nor", "dan", "fin", "ara", "heb", "vie",
"hybrid", "dv", "hdr", "hdr10", "dolby", "vision", "atmos", "truehd",
"dtshd", "dts-hd", "eac3", "ac3", "flac", "dd", "ddp", "dd+",
"bdrip", "brrip", "hdrip", "dvdrip", "xvid", "divx", "remastered",
"extended", "uncut", "internal", "limited", "multi", "dubbed",
"subbed", "complete", "amzn", "nf", "webdl",
// v0.15.9 (poster fix ①): the 绝命毒师/剑来 storms carried
// these through every query — resolution tags, subtitle
// group tags, codec names, rip-group names.
"1080p", "720p", "2160p", "480p", "bd1080p", "chs", "cht",
"english", "x264", "x265", "h264", "h265", "hevc", "avc",
"aac", "yyd", "yyds", "yyets"
)

/** Chinese release-junk markers (v0.15.5): subtitle/pressing
* credits glued into Chinese release folder names — a token
* carrying any of these is distribution metadata, never part
* of a title. Field case: folder "疯狂动物城2 (2025) HDR&DV
* 内封简英双语字幕" seeded the poster picker verbatim and TMDB
* returned nothing. */
private val CN_JUNK_MARKERS = listOf(
"字幕", "内封", "外挂", "双语", "压制", "国英", "简英", "繁英", "中英"
)

/** Query-side title cleaner: drop the release-group tail and the
* junk tokens. The DISPLAYED title keeps everything; only the
* lookup string is cleaned. */
fun matchClean(s: String): String {
// v0.15.5: '&'/'+' also separate tokens, so glued markers
// like "HDR&DV" split into the junk-listed "hdr" + "dv".
val tokens = s.split(Regex("[\\s&+]+")).filter { it.isNotEmpty()}.toMutableList()
// Release-group tail: last token like "Atmos-SGF" — cut the
// "-GROUP" part when the group is short caps/digits (a lone
// hyphenated title like "Spider-Man" has < 3 tokens and is
// never touched).
if (tokens.size >= 3) {
val last = tokens.last()
val dash = last.lastIndexOf('-')
if (dash > 0) {
val grp = last.substring(dash + 1)
if (grp.length in 2..6 && grp.all { it.isUpperCase() || it.isDigit()}) {
tokens[tokens.lastIndex] = last.substring(0, dash)
}
}
}
// v0.15.9 (poster fix ①): brackets are stripped off token
// edges BEFORE filtering — the year strip elsewhere leaves
// stray "()" tokens behind (field query: "疯狂动物城2 ("),
// and glued "(标题" forms survive every other rule.
val cores = tokens.map {
it.trim('(', ')', '（', '）', '[', ']', '【', '】')
}
return cores.filter { t ->
val lt = t.lowercase()
t.isNotEmpty() &&
lt!in RELEASE_JUNK &&
// v0.15.5: a parenthesised "(2025)" is release
// dressing, not title (bare year tokens stay).
!t.matches(Regex("^[(\\[]\\d{4}[)\\]]$")) &&
// File-size tokens ("49GB") and season markers
// ("第1季", "1-5季", "S01", "E11") are release
// metadata, never title words — each one poisoned
// a whole query ladder in the field storms.
!lt.matches(Regex("^\\d+(\\.\\d+)?(gb|mb|tb)$")) &&
!t.matches(Regex("^第\\d+季$")) &&
!t.matches(Regex("^\\d+(-\\d+)?季$")) &&
!lt.matches(Regex("^s\\d{1,2}(e\\d{1,2})?$")) &&
!lt.matches(Regex("^e\\d{1,2}$")) &&
!CN_JUNK_MARKERS.any { t.contains(it)}
}
.joinToString(" ")
.replace(Regex("\\s+"), " ").trim()
}

/** Human file size with a GB tier (CacheMgmt.fmt stops at MB,
 *  which renders a 4K remux as "85000.0 MB"). */
fun fmtBytes(bytes: Long): String = when {
    bytes <= 0L -> "0 B"
    bytes < 1024L -> "$bytes B"
    bytes < 1024L * 1024L -> "%.1f KB".format(bytes / 1024.0)
    bytes < 1024L * 1024L * 1024L -> "%.1f MB".format(bytes / (1024.0 * 1024.0))
    else -> "%.2f GB".format(bytes / (1024.0 * 1024.0 * 1024.0))
}

/** The longest Latin (original-title) phrase inside a cleaned title, if any.
* v0.15.18: the phrase must START with a letter. The pre-0.15.18
* digit-start matches swallowed the numeral glued to a Chinese
* title ("疯狂动物城2 Zootopia 2" -> "2 Zootopia 2"), which made a
* noisy search query; letter-start yields "Zootopia 2" and keeps
* the sequel number where it belongs. */
fun latinPhrase(cleaned: String): String? =
Regex("[A-Za-z][A-Za-z0-9 .:'&\\-]*").findAll(cleaned)
.map { it.value.trim().trimEnd('.', ' ')}
.filter { it.length >= 3}
.maxByOrNull { it.length}
}

/** Pure scoring core of CoverArt.scoreCandidate (Douban suggest):
* title exact 100 / containment 40, year 0→+50, ±1→+20, ≥3→−30,
* type agreement +20. */
object PureScore {
fun scoreDouban(
candTitles: List<String>, candYear: Int?, candType: String,
targets: List<String>, itemYear: Int?, isEpisode: Boolean
): Int {
var titleScore = 0
val normCand = candTitles.map { PureText.normalizeTitle(it)}.filter { it.isNotEmpty()}
val normTargets = targets.map { PureText.normalizeTitle(it)}.filter { it.isNotEmpty()}
for (ct in normCand) {
for (t in normTargets) {
if (ct == t) titleScore = maxOf(titleScore, 100)
else if (ct.length >= 2 && t.length >= 2 && (ct.contains(t) || t.contains(ct))) {
titleScore = maxOf(titleScore, 40)
}
}
}
var score = titleScore
if (candYear!= null && itemYear!= null) {
score += when (val d = kotlin.math.abs(candYear - itemYear)) {
0 -> 50
1 -> 20
else -> if (d >= 3) -30 else 0
}
}
val typeOk = when (candType) {
"movie" ->!isEpisode
"tv" -> isEpisode
else -> false
}
if (typeOk) score += 20
return score
}
}

object PureParse {

val EP_REGEX = Regex("(?i)[._-]S(\\d{1,2})E(\\d{1,3})")

// Mirrors Scanner.JUNK (cleanTitle's release-junk stripper).
private val JUNK = Regex("(?i)\\b(2160p|1080p|720p|480p|4k|bluray|web[-]?dl|webrip|hdtv|x264|x265|h\\.?264|h\\.?265|hevc|aac|dts|remux|proper|repack)\\b")

fun baseOf(fileName: String): String = fileName.substringBeforeLast('.')

/**
* v0.14: episode-number extraction for names WITHOUT an SxxExx
* marker (the old scanner's blind spot — whole folders of series
* files classified as movies). Patterns, in order of confidence:
* fansub bracket number "[20]", 第N集/第N話, "EP 12", a standalone
* "E12", the fansub dash form "Title - 12 [..]", and a trailing
* separator+number. Numbers are 1–3 digits so years (4 digits)
* and resolutions never match.
*/
fun extractEpisodeNumber(base: String): Int? {
// v0.15.5: strip release-junk tokens (codec / resolution /
// source words — the same JUNK table cleanTitle uses) BEFORE
// the loose patterns run: a name ending in ".H.265" otherwise
// feeds its trailing "265" to the separator+number pattern
// and a movie comes out as episode 265 （疯狂动物城2 field
// case). Real markers survive: "[265]", "第265集", "E265"
// are not junk tokens.
val s = JUNK.replace(base, " ")
Regex("\\[(\\d{1,3})\\]").find(s)?.let { return it.groupValues[1].toIntOrNull()}
Regex("第\\s*(\\d{1,3})\\s*[集話话]").find(s)?.let { return it.groupValues[1].toIntOrNull()}
Regex("(?i)\\bEP\\s*\\.?\\s*(\\d{1,3})\\b").find(s)?.let { return it.groupValues[1].toIntOrNull()}
Regex("(?i)(?<![A-Za-z0-9])E(\\d{1,3})(?![0-9])").find(s)?.let { return it.groupValues[1].toIntOrNull()}
Regex("-\\s*(\\d{1,3})(?:\\s*v\\d+)?(?=\\s*(?:\\[|\\(|$))").find(s)?.let { return it.groupValues[1].toIntOrNull()}
Regex("[._-](\\d{1,3})$").find(s.trim())?.let { return it.groupValues[1].toIntOrNull()}
// v0.14.11: bare / leading numbers — files named just "11" or
// "11 - …" (common in NAS episode dumps). Without this they
// parsed as episode=null, sorted as 0 with all-tie keys, and
// the picker showed raw directory order (11, 12, 26, 23…).
// The lookahead keeps 4-digit years and "1080"-style prefixes
// out: after 1–3 digits only a separator or end may follow.
Regex("^(\\d{1,3})(?:[._-]|$)").find(s.trim())?.let { return it.groupValues[1].toIntOrNull()}
return null
}

/** Season number from a folder path (".../Season 2/...", ".../第2季/...", ".../S02/..."). */
fun seasonFromPath(relParent: String): Int? {
for (seg in relParent.split('/')) {
Regex("(?i)(?:season|series)\\s*(\\d{1,2})").find(seg)?.let { return it.groupValues[1].toIntOrNull()}
Regex("第\\s*(\\d{1,2})\\s*季").find(seg)?.let { return it.groupValues[1].toIntOrNull()}
Regex("(?i)^S(\\d{1,2})$").find(seg.trim())?.let { return it.groupValues[1].toIntOrNull()}
}
return null
}

/** (season, episode) for one file: SxxExx first, then the
* folder's season + the loose episode-number patterns. */
fun parseSeasonEpisode(fileName: String, relParent: String): Pair<Int?, Int?> {
val base = baseOf(fileName)
EP_REGEX.find(base.replace(' ', '.'))?.let {
return it.groupValues[1].toIntOrNull() to it.groupValues[2].toIntOrNull()
}
return seasonFromPath(relParent) to extractEpisodeNumber(base)
}

/** Parse a gpufreqv2 gpu_working_opp_table dump into idx -> kHz
* (first row wins per idx; the signed table's duplicated top
* rows collapse onto the same value). */
fun parseOppTable(table: String): Map<Int, Long> {
val numRe = Regex("\\d+")
val byIdx = sortedMapOf<Int, Long>()
for (line in table.lines()) {
if (!line.trimStart().startsWith("[")) continue
val nums = numRe.findAll(line)
.mapNotNull { it.value.toLongOrNull()}.toList()
if (nums.size < 2) continue
val idx = nums.first().takeIf { it in 0L..64L}?.toInt()?: continue
val khz = nums.firstOrNull { it in 100_000L..2_500_000L}?: continue
if (!byIdx.containsKey(idx)) byIdx[idx] = khz
}
return byIdx
}

/** v0.15.41: the frequency ladder (kHz, ascending, deduped) out
 * of a gpufreq **v1** `/proc/gpufreq/gpufreq_opp_dump` — lines
 * look like `[00] freq = 836000, vgpu = 66250, …`. Only the
 * `freq =` field counts (voltages/power figures on the same
 * line must never be mistaken for frequencies); values outside
 * a plausible GPU range are dropped. Empty when the text is
 * not a v1 dump. */
fun parseV1OppFreqs(dump: String): List<Long> {
    val re = Regex("""freq\s*=\s*(\d+)""")
    val out = sortedSetOf<Long>()
    for (line in dump.lines()) {
        val v = re.find(line)?.groupValues?.get(1)?.toLongOrNull() ?: continue
        if (v in 100_000L..2_500_000L) out += v
    }
    return out.toList()
}

/** The [PPM Ceiling] LimitIndex out of a gpufreq_status dump; -1 when absent. */
fun parseCeilingIdx(status: String): Int =
Regex("LimitIndex:\\s*(\\d+)").find(status)
?.groupValues?.get(1)?.toIntOrNull()?.takeIf { it in 0..64}?: -1

/** v0.15.18: calibrate a devfreq node's raw frequency against
* the node's OWN frequency table (same native unit as the raw
* value). Kernel authors ship cur_freq in Hz (Qualcomm devfreq)
* or kHz (MTK) with no marker; the old magnitude heuristic read
* a 515 MHz QC clock as "5150000 MHz" (LG Q910 field photo).
* Divisors 1 / 1e3 / 1e6 are tried in turn; one is accepted when
* the whole table lands in a sane GPU band (top rung 150..2600
* MHz) AND the raw value rests on a rung (2% tolerance for
* meter-style readings). MHz, or null when nothing fits — the
* caller then falls back to the magnitude heuristic. */
fun calibrateFreqMhz(raw: Long, tableRaw: List<Long>): Int? {
if (raw <= 0L || tableRaw.isEmpty()) return null
for (d in longArrayOf(1L, 1_000L, 1_000_000L)) {
val tableMhz = tableRaw.map { it / d}.filter { it in 40L..3_000L}
if (tableMhz.isEmpty()) continue
val top = tableMhz.maxOrNull()?: continue
if (top !in 150L..2_600L) continue
val mhz = raw / d
if (mhz !in 40L..3_000L) continue
if (tableMhz.any { kotlin.math.abs(it - mhz) <= maxOf(2L, it / 50)}) return mhz.toInt()
}
return null
}

/** Cheapest OPP index whose frequency still covers
* [targetKhz] (ties take the LAST duplicate — the working
* table's top segment repeats the top frequency across many
* indices). -1 when the ladder is empty; 0 (top) when nothing
* covers the target. */
fun idxForKhz(ladder: List<Long>, targetKhz: Long): Int {
if (ladder.isEmpty()) return -1
var best = -1
var bestKhz = Long.MAX_VALUE
for ((idx, khz) in ladder.withIndex()) {
if (khz >= targetKhz && khz <= bestKhz) {
bestKhz = khz
best = idx
}
}
return if (best >= 0) best else 0
}
}

/** v0.15.82: super-res chain v3 pure logic — the bitrate
 * defence verdict and the passive-learning start-offset rule.
 * Kept Android-free so the thresholds live in exactly one
 * place and stay unit-testable. */
object PureSr {

    /** Bits per pixel per frame from the whole-file average
     * (file size × 8 ÷ duration). 0.0 when any input is
     * unusable — the caller treats 0 as "no verdict". The
     * average includes audio + container overhead, so it
     * systematically reads HIGH; the threshold below is set
     * with that bias in mind. */
    fun bppOf(sizeBytes: Long, durationSec: Double, w: Int, h: Int, fps: Double): Double {
        if (sizeBytes <= 0L || durationSec <= 0.0 || w <= 0 || h <= 0) return 0.0
        if (fps < 1.0 || fps > 240.0) return 0.0
        return (sizeBytes * 8.0 / durationSec) / (w.toDouble() * h.toDouble() * fps)
    }

    /** The single conservative low-bitrate line. Only deep
     * starvation counts: a false positive costs a good file
     * its best chain, a false negative merely leaves the
     * chain as it was — so the line sits at the severe end
     * of the encoding-literature range, not the middle. */
    fun isLowBitrate(bpp: Double): Boolean = bpp > 0.0 && bpp < 0.04

    /** Chain category for the learning key — mirrors the
     * cost model's buckets (VL / 双Upscale / 单Upscale /
     * 只还原 / 关）. */
    fun chainCategory(names: List<String>): String = when {
        names.isEmpty() -> "关"
        names.any { it.contains("VL") } -> "VL"
        names.count { it.contains("Upscale") } >= 2 -> "双Upscale"
        names.any { it.contains("Upscale") } -> "单Upscale"
        else -> "只还原"
    }

    fun heightClassOf(h: Int): String = when {
        h <= 650 -> "≤650"
        h <= 1200 -> "≤1200"
        h <= 1500 -> "≤1500"
        else -> ">1500"
    }

    /** Passive-learning verdict: with at least 3 samples on
     * record and at least half of them bad, the next file in
     * this class starts one rung down. Never more than +1,
     * never an upgrade. */
    fun learnStartOffset(badFlags: List<Boolean>): Int {
        if (badFlags.size < 3) return 0
        val bad = badFlags.count { it }
        return if (bad * 2 >= badFlags.size) 1 else 0
    }
}

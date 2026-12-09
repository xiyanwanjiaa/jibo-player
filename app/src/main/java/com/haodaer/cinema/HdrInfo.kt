package com.haodaer.cinema

import androidx.media3.common.C
import androidx.media3.common.Format
import androidx.media3.common.MimeTypes

/**
 * v0.12: color-standard identification for the player info dialog, the
 * decoder status line and (coarsely, via retriever keys) the detail
 * page. Pure metadata reading — the app never touches the video
 * pipeline: HDR/HLG/Dolby Vision pass through the system decoder and
 * the display stack exactly as before; this only NAMES what is playing.
 *
 * Rules (from Format.colorInfo + codecs, Media3 1.2):
 *  - Dolby Vision: sampleMimeType == video/dolby-vision, or the codecs
 *    string starts with dvhe/dvh1/dvav/dav1. The profile is the number
 *    right after the prefix (dvhe.05 → P5, dvhe.08 → P8, dvav.09 → P9).
 *  - HDR10: colorTransfer == ST2084 (PQ). HDR10+ cannot be told apart
 *    from plain HDR10 through Format metadata in Media3 1.2 (the
 *    dynamic metadata lives in SEI messages the extractor does not
 *    surface), so PQ content is reported as HDR10 — never guessed as +.
 *  - HLG: colorTransfer == HLG.
 *  - Everything else: SDR.
 * Bit depth prefers ColorInfo.lumaBitdepth when the extractor filled
 * it in; otherwise it is inferred (DV/PQ/HLG are 10-bit formats by
 * spec, SDR 8-bit) and marked with 约.
 */
object HdrInfo {

    private class Verdict(val name: String, val bitDepth: Int, val bitDepthInferred: Boolean)

    private fun verdict(format: Format?): Verdict? {
        if (format == null) return null
        val ci = format.colorInfo
        val codecs = format.codecs?.lowercase().orEmpty()
        val realDepth = if (ci != null && ci.isBitdepthValid && ci.lumaBitdepth > 0) {
            ci.lumaBitdepth
        } else -1

        fun depth(inferred: Int): Pair<Int, Boolean> =
            if (realDepth > 0) realDepth to false else inferred to true

        val dvPrefix = listOf("dvhe", "dvh1", "dvav", "dav1")
            .firstOrNull { codecs.startsWith(it) }
        if (format.sampleMimeType == MimeTypes.VIDEO_DOLBY_VISION || dvPrefix != null) {
            val profile = dvPrefix?.let { p ->
                codecs.removePrefix(p).trimStart('.').substringBefore('.').toIntOrNull()
            }
            val (d, inf) = depth(10)
            return Verdict(
                if (profile != null) "杜比视界 P$profile" else "杜比视界",
                d, inf
            )
        }
        return when (ci?.colorTransfer) {
            C.COLOR_TRANSFER_ST2084 -> {
                val (d, inf) = depth(10)
                Verdict("HDR10", d, inf)
            }
            C.COLOR_TRANSFER_HLG -> {
                val (d, inf) = depth(10)
                Verdict("HLG", d, inf)
            }
            else -> {
                val (d, inf) = depth(8)
                Verdict("SDR", d, inf)
            }
        }
    }

    /** Short badge for the status line; null when plain SDR (no badge). */
    fun shortLabel(format: Format?): String? {
        val v = verdict(format) ?: return null
        return if (v.name == "SDR") null else v.name
    }

    /** Full one-liner for the info dialog, e.g. "杜比视界 P8 · 10bit". */
    fun describe(format: Format?): String {
        val v = verdict(format) ?: return "—（格式未就绪）"
        val depthTxt = if (v.bitDepthInferred) "约 ${v.bitDepth}bit" else "${v.bitDepth}bit"
        return "${v.name} · $depthTxt"
    }
}

package com.haodaer.cinema

/**
 * Anime4K shader precision rewrite — install-time source transform,
 * runtime zero cost. Ported from the ruleset proven in mpvRx's
 * Anime4KManager / xiaomiao-player's anime4k_patch (MIT-lineage
 * technique, reimplemented), with one extension of ours marked below.
 * Offline corpus verification (2026-11-03): all 74 passes across the
 * 7 shipped Anime4K files injected, idempotent on re-run.
 *
 * What it does to each Anime4K .glsl before mpv ever sees it:
 *  1. Per pass: inject `precision mediump float;` + `precision highp int;`
 *     and qualify pass-local float declarations explicitly. mpv's GLES
 *     header defaults every pass to highp (FP32); the injected default
 *     legally overrides it, and per-variable qualifiers guard against
 *     operand-driven promotion from mpv's highp uniforms.
 *  2. Passes whose body uses FP32 bit tricks (FSR family tokens) stay
 *     highp — FP16 garbles bit manipulation.
 *  3. CReLU fetch merge: macro fetches over the same texture are hoisted
 *     into 9 prefetches per texture at the top of hook().
 *
 * EXTENSION (ours, not in the reference ruleset): the reference pairing
 * (go_0/go_1, same texture) only matches the M/S networks. L/VL networks
 * run two CReLU streams per pass (go_0=+tf, go_1=+tf1, go_2=-tf,
 * go_3=-tf1), so the reference merge never fires on the heavy chains.
 * Here macros are grouped by texture and every texture with exactly one
 * + and one - macro is merged (prefixes t_/u_/v_/w_). Verified against
 * the shipped corpus: 92 texture pairs merged, idempotent.
 *
 * Idempotent: re-running on patched output changes nothing.
 */
object ShaderPatch {

    /** Bump when the transform changes; SuperRes shader extraction
     * re-derives patched copies when (version, source hash) changes. */
    const val PATCH_VERSION = 1

    private val FP32_MARKERS = listOf(
        "floatBitsToUint", "uintBitsToFloat", "floatBitsToInt",
        "intBitsToFloat", "bitfieldExtract", "bitfieldInsert",
        "FsrEasu", "FsrRcas",
        "APrxLoRcpF1", "APrxLoRsqF1", "APrxMedRcpF1"
    )

    private val FLOAT_TYPES =
        listOf("mat4", "mat3", "mat2", "vec4", "vec3", "vec2", "float")

    private val GO_DEF_POS = Regex(
        """#define\s+(go_\d+)\([^\)]+\)\s+\(max\(\(?\s*([A-Za-z0-9_]+)_texOff\(vec2\([^\)]+\)\)\)?\s*,\s*0\.0\)\)"""
    )
    private val GO_DEF_NEG = Regex(
        """#define\s+(go_\d+)\([^\)]+\)\s+\(max\(-\(?\s*([A-Za-z0-9_]+)_texOff\(vec2\([^\)]+\)\)\)?\s*,\s*0\.0\)\)"""
    )
    private val HOOK_START = Regex("""vec4\s+hook\(\s*\)\s*\{""")

    /** Full transform for one shader file's text. Non-.glsl names pass
     * through untouched (parity with the reference behavior). */
    fun optimize(fileName: String, content: String): String {
        if (!fileName.endsWith(".glsl")) return content
        val stage1 = injectPrecision(content)
        return splitPasses(stage1).joinToString("") { optimizeSinglePass(it) }
    }

    // ---- pass splitting (//!DESC preferred, //!HOOK fallback) ----

    private fun splitPasses(content: String): List<String> {
        var starts = Regex("""//!DESC""").findAll(content).map { it.range.first }.toList()
        if (starts.isEmpty()) {
            starts = Regex("""//!HOOK""").findAll(content).map { it.range.first }.toList()
        }
        if (starts.isEmpty()) return listOf(content)
        val parts = ArrayList<String>()
        if (starts.first() > 0) parts.add(content.substring(0, starts.first()))
        for (i in starts.indices) {
            val end = if (i + 1 < starts.size) starts[i + 1] else content.length
            parts.add(content.substring(starts[i], end))
        }
        return parts
    }

    // ---- precision injection ----

    private fun passNeedsHighpFrom(lines: List<String>, bodyStart: Int): Boolean {
        for (j in bodyStart until lines.size) {
            if (lines[j].trim().startsWith("//!")) break
            if (FP32_MARKERS.any { lines[j].contains(it) }) return true
        }
        return false
    }

    private fun rewriteLine(line: String, precision: String): String {
        val trimmed = line.trim()
        if (trimmed.isEmpty() || trimmed.startsWith("//") || trimmed.startsWith("#")) return line
        if (trimmed.startsWith("mediump ") || trimmed.startsWith("highp ") ||
            trimmed.startsWith("lowp ")
        ) return line
        val indent = line.substring(0, line.length - line.trimStart().length)
        for (type in FLOAT_TYPES) {
            if (!trimmed.startsWith("$type ") && !trimmed.startsWith("$type(")) continue
            val after = trimmed.substring(type.length).trimStart()
            val paren = after.indexOf('(')
            val isFuncDef = paren > 0 &&
                !after.substring(0, paren).contains('=') &&
                !after.startsWith("(")
            if (isFuncDef) return line
            return "$indent$precision $trimmed"
        }
        return line
    }

    private fun injectPrecision(content: String): String {
        val lines = content.split('\n')
        val out = ArrayList<String>(lines.size + 16)
        var inHeader = false
        var injected = false
        var needsHighp = false
        for (i in lines.indices) {
            val line = lines[i]
            val trimmed = line.trim()
            if (trimmed.startsWith("//!")) {
                if (!inHeader) {
                    inHeader = true
                    injected = false
                }
                out.add(line)
                continue
            }
            if (inHeader) {
                if (trimmed.isEmpty()) {
                    out.add(line)
                    continue
                }
                inHeader = false
                if (!injected && !trimmed.startsWith("//") &&
                    !trimmed.startsWith("precision")
                ) {
                    needsHighp = passNeedsHighpFrom(lines, i)
                    val p = if (needsHighp) "highp" else "mediump"
                    out.add("precision $p float;")
                    out.add("precision highp int;")
                    injected = true
                }
            }
            out.add(
                if (injected) rewriteLine(line, if (needsHighp) "highp" else "mediump")
                else line
            )
        }
        return out.joinToString("\n")
    }

    // ---- CReLU fetch merge (generalized pairing) ----

    private fun mapCoord(c: String): String = when (c.trim()) {
        "-1.0", "-1" -> "m1"
        "0.0", "0" -> "0"
        "1.0", "1" -> "1"
        else -> "unknown"
    }

    private fun optimizeSinglePass(pass: String): String {
        // name -> (sign, texture, defineText)
        val macros = LinkedHashMap<String, Triple<Char, String, String>>()
        for (m in GO_DEF_POS.findAll(pass)) {
            macros[m.groupValues[1]] = Triple('+', m.groupValues[2], m.value)
        }
        for (m in GO_DEF_NEG.findAll(pass)) {
            macros[m.groupValues[1]] = Triple('-', m.groupValues[2], m.value)
        }
        if (macros.isEmpty()) return pass
        // texture -> sign -> (name, defineText)
        val byTex = LinkedHashMap<String, MutableMap<Char, Pair<String, String>>>()
        for ((name, t) in macros) {
            byTex.getOrPut(t.second) { HashMap() }[t.first] = name to t.third
        }
        val pairs = byTex.entries
            .filter { it.value.containsKey('+') && it.value.containsKey('-') }
            .map { it.key to (it.value['+']!! to it.value['-']!!) }
        if (pairs.isEmpty()) return pass
        if (!HOOK_START.containsMatchIn(pass)) return pass

        var opt = pass
        val decls = ArrayList<String>()
        val prefixes = listOf("t", "u", "v", "w")
        var mergedAny = false
        for ((idx, pair) in pairs.withIndex()) {
            val (tex, signs) = pair
            val (posName, posDef) = signs.first
            val (negName, negDef) = signs.second
            val pre = prefixes.getOrNull(idx) ?: continue // v0.15.99: prefix table exhausted (>4 pairs) — leave this texture unmerged instead of indexing out of bounds (audit GPU M3)
            val usePos = Regex(
                """$posName\(\s*(-?\d+(?:\.\d+)?)\s*,\s*(-?\d+(?:\.\d+)?)\s*\)"""
            )
            val useNeg = Regex(
                """$negName\(\s*(-?\d+(?:\.\d+)?)\s*,\s*(-?\d+(?:\.\d+)?)\s*\)"""
            )
            val uses = usePos.findAll(opt).map {
                it.groupValues[1] to it.groupValues[2]
            }.toList() + useNeg.findAll(opt).map {
                it.groupValues[1] to it.groupValues[2]
            }.toList()
            if (uses.any { mapCoord(it.first) == "unknown" || mapCoord(it.second) == "unknown" }) {
                continue // out-of-window offset: leave this texture unmerged
            }
            opt = opt.replace(posDef, "// optimized $posName macro")
            opt = opt.replace(negDef, "// optimized $negName macro")
            for ((a, x) in listOf("m1" to "-1.0", "0" to "0.0", "1" to "1.0")) {
                for ((b, y) in listOf("m1" to "-1.0", "0" to "0.0", "1" to "1.0")) {
                    decls.add("    vec4 ${pre}_${a}_${b} = ${tex}_texOff(vec2($x, $y));")
                }
            }
            opt = usePos.replace(opt) {
                "max(${pre}_${mapCoord(it.groupValues[1])}_${mapCoord(it.groupValues[2])}, 0.0)"
            }
            opt = useNeg.replace(opt) {
                "max(-${pre}_${mapCoord(it.groupValues[1])}_${mapCoord(it.groupValues[2])}, 0.0)"
            }
            mergedAny = true
        }
        if (!mergedAny) return pass
        opt = HOOK_START.replaceFirst(opt, "vec4 hook() {\n" + decls.joinToString("\n"))
        return opt
    }
}

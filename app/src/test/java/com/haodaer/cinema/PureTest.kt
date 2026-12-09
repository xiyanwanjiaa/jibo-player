package com.haodaer.cinema

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

/** Field-case regression tests for the pure layer (底盘 B).
 *  Every case traces to a real field incident noted in the code. */
class PureTest {

    // ---------- PureText.matchClean ----------

    @Test
    fun matchClean_zootopiaFolder() {
        // Field case: "疯狂动物城2 (2025) HDR&DV 内封简英双语字幕" —
        // glued HDR&DV splits, CN junk token drops, bare year stays
        // (stripYear upstream owns year removal).
        assertEquals(
            "疯狂动物城2 2025",
            PureText.matchClean("疯狂动物城2 (2025) HDR&DV 内封简英双语字幕")
        )
    }

    @Test
    fun matchClean_venomReleaseGroup() {
        // The Venom case: language tags + "Atmos-SGF" release-group
        // tail must all go, or Douban returns no candidate at all.
        assertEquals(
            "Venom The Last Dance 2024",
            PureText.matchClean("Venom The Last Dance 2024 Eng Fre Ger Ita Spa Tha Tur Hybrid DV HDR Atmos-SGF")
        )
    }

    @Test
    fun matchClean_hyphenatedTitleUntouched() {
        assertEquals("Spider-Man", PureText.matchClean("Spider-Man"))
    }

    @Test
    fun matchClean_metadataTokensDropped() {
        assertEquals("剑来", PureText.matchClean("剑来 49GB 第1季 S01"))
    }

    @Test
    fun fmtBytes_tiers() {
        assertEquals("0 B", PureText.fmtBytes(0))
        assertEquals("512 B", PureText.fmtBytes(512))
        assertEquals("1.5 KB", PureText.fmtBytes(1536))
        assertEquals("1.0 MB", PureText.fmtBytes(1024L * 1024L))
        // A 4K remux must render in GB, not "85000.0 MB".
        assertEquals("83.01 GB", PureText.fmtBytes(85_000L * 1024L * 1024L))
    }

    @Test
    fun latinPhrase_picksLongest() {
        // v0.15.18: phrases must start with a letter, so the
        // numeral glued to the Chinese title no longer leaks into
        // the query ("2 Zootopia 2" pre-fix), while the sequel
        // number inside the phrase survives.
        assertEquals("Zootopia 2", PureText.latinPhrase("疯狂动物城2 Zootopia 2"))
    }

    @Test
    fun latinPhrase_plainAndNone() {
        assertEquals("Breaking Bad", PureText.latinPhrase("绝命毒师 Breaking Bad"))
        assertEquals(null, PureText.latinPhrase("纯中文标题"))
    }

    // ---------- PureScore.scoreDouban ----------

    @Test
    fun scoreDouban_exactMatch() {
        assertEquals(
            170,
            PureScore.scoreDouban(
                listOf("绝命毒师"), 2008, "tv",
                listOf("绝命毒师"), 2008, isEpisode = true
            )
        )
    }

    @Test
    fun scoreDouban_containmentYearOffWrongType() {
        assertEquals(
            10,
            PureScore.scoreDouban(
                listOf("Breaking Bad"), 2011, "movie",
                listOf("Breaking"), 2008, isEpisode = true
            )
        )
    }

    @Test
    fun scoreDouban_yearAndTypeOnly() {
        assertEquals(
            70,
            PureScore.scoreDouban(
                listOf("Something Else"), 2008, "tv",
                listOf("绝命毒师"), 2008, isEpisode = true
            )
        )
    }

    // ---------- PureParse episodes ----------

    @Test
    fun extractEpisode_h265IsNot265() {
        // 疯狂动物城2 field case: ".H.265" must not become episode 265.
        assertNull(PureParse.extractEpisodeNumber("疯狂动物城2.H.265"))
    }

    @Test
    fun extractEpisode_bareNumber() {
        assertEquals(11, PureParse.extractEpisodeNumber("11"))
    }

    @Test
    fun extractEpisode_bracket() {
        assertEquals(20, PureParse.extractEpisodeNumber("[20] Some Show"))
    }

    @Test
    fun extractEpisode_dashForm() {
        assertEquals(12, PureParse.extractEpisodeNumber("Some Show - 12 [1080p]"))
    }

    @Test
    fun extractEpisode_chineseMarker() {
        assertEquals(3, PureParse.extractEpisodeNumber("某剧 第3集"))
    }

    @Test
    fun parseSeasonEpisode_sxxExx() {
        assertEquals(1 to 5, PureParse.parseSeasonEpisode("Show.S01E05.1080p.mkv", ""))
    }

    @Test
    fun parseSeasonEpisode_folderSeasonLooseNumber() {
        assertEquals(2 to 12, PureParse.parseSeasonEpisode("12.mkv", "Show/Season 2"))
    }

    @Test
    fun seasonFromPath_chinese() {
        assertEquals(2, PureParse.seasonFromPath("某剧/第2季"))
    }

    // ---------- PureParse GPU tables ----------

    private val oppSample = """
        [00] freq: 1352000, volt: 85625, vsram: 85625, posdiv: 1, margin: 11875, power: 1022
        [01] freq: 1352000, volt: 85625, vsram: 85625, posdiv: 1, margin: 11875, power: 1022
        [28] freq: 1144000, volt: 79375, vsram: 79375, posdiv: 1, margin: 11875, power: 700
        [42] freq: 260000, volt: 50000, vsram: 75000, posdiv: 1, margin: 11875, power: 60
    """.trimIndent()

    @Test
    fun parseOppTable_fieldRows() {
        val m = PureParse.parseOppTable(oppSample)
        assertEquals(1352000L, m[0])
        assertEquals(1144000L, m[28])
        assertEquals(260000L, m[42])
        assertEquals(4, m.size)
    }

    @Test
    fun parseCeilingIdx_readsStatus() {
        assertEquals(
            28,
            PureParse.parseCeilingIdx("[PPM Ceiling]    LimitIndex: 28, Limiter:  4, Priority:  6")
        )
        assertEquals(-1, PureParse.parseCeilingIdx("no ceiling here"))
    }

    @Test
    fun idxForKhz_tiesTakeLastDuplicate() {
        val ladder = listOf(1352000L, 1352000L, 1144000L, 676000L, 260000L)
        assertEquals(1, PureParse.idxForKhz(ladder, 1352000L))
    }

    @Test
    fun idxForKhz_cheapestCover() {
        val ladder = listOf(1352000L, 1144000L, 676000L, 364000L, 260000L)
        assertEquals(2, PureParse.idxForKhz(ladder, 650000L))
    }

    @Test
    fun idxForKhz_aboveTopFallsToZero() {
        val ladder = listOf(1352000L, 1144000L)
        assertEquals(0, PureParse.idxForKhz(ladder, 2000000L))
    }

    @Test
    fun idxForKhz_emptyLadder() {
        assertEquals(-1, PureParse.idxForKhz(emptyList(), 100L))
    }

    // ---------- PureParse.calibrateFreqMhz (v0.15.18) ----------

    @Test
    fun calibrate_hzTableQualcomm() {
        // SD845 devfreq speaks Hz: 515 MHz was displayed as
        // "5150000 MHz" by the magnitude heuristic (field photo).
        val table = listOf(
            180_000_000L, 257_000_000L, 515_000_000L, 772_000_000L, 887_000_000L
        )
        assertEquals(515, PureParse.calibrateFreqMhz(515_000_000L, table))
    }

    @Test
    fun calibrate_khzTableMtk() {
        val table = listOf(260_000L, 572_000L, 1_144_000L, 1_352_000L)
        assertEquals(572, PureParse.calibrateFreqMhz(572_000L, table))
    }

    @Test
    fun calibrate_noFitReturnsNull() {
        val table = listOf(180_000_000L, 515_000_000L, 887_000_000L)
        assertEquals(null, PureParse.calibrateFreqMhz(5_150_000L, table))
        assertEquals(null, PureParse.calibrateFreqMhz(515_000_000L, emptyList()))
        assertEquals(null, PureParse.calibrateFreqMhz(0L, table))
    }

    // ---------- PureParse.parseV1OppFreqs (v0.15.41) ----------

    @Test
    fun v1OppDump_dimensity1100Shape() {
        // Field text (2026-11-03 recon, Note 10 Pro): voltage and
        // power figures share the line — only freq = counts.
        val dump = """
            [00] freq = 836000, vgpu = 66250, vsram = 75000, posdiv = 4, gpu_power = 2921, aging = 1875
            [01] freq = 825000, vgpu = 66250, vsram = 75000, posdiv = 4, gpu_power = 2831, aging = 1875
            [02] freq = 815000, vgpu = 65625, vsram = 75000, posdiv = 4, gpu_power = 2770, aging = 1875
        """.trimIndent()
        assertEquals(listOf(815_000L, 825_000L, 836_000L), PureParse.parseV1OppFreqs(dump))
    }

    @Test
    fun v1OppDump_garbageIsEmpty() {
        assertEquals(emptyList<Long>(), PureParse.parseV1OppFreqs("no table here"))
        assertEquals(emptyList<Long>(), PureParse.parseV1OppFreqs(""))
    }
}

class PureSrTest {

    @org.junit.Test
    fun bppOfKnownValues() {
        // 0.8 Mbps average, 1080p24 → deep starvation
        val bpp = PureSr.bppOf(100_000_000L, 1000.0, 1920, 1080, 24.0)
        assertEquals(0.0161, bpp, 0.001)
        // 2 Mbps average, 720p24 → comfortable
        val bpp2 = PureSr.bppOf(250_000_000L, 1000.0, 1280, 720, 24.0)
        assertEquals(0.0904, bpp2, 0.001)
    }

    @org.junit.Test
    fun bppOfRejectsUnusableInputs() {
        assertEquals(0.0, PureSr.bppOf(0L, 1000.0, 1920, 1080, 24.0), 0.0)
        assertEquals(0.0, PureSr.bppOf(1000L, 0.0, 1920, 1080, 24.0), 0.0)
        assertEquals(0.0, PureSr.bppOf(1000L, 1000.0, 0, 1080, 24.0), 0.0)
        assertEquals(0.0, PureSr.bppOf(1000L, 1000.0, 1920, 1080, 0.0), 0.0)
        assertEquals(0.0, PureSr.bppOf(1000L, 1000.0, 1920, 1080, 500.0), 0.0)
    }

    @org.junit.Test
    fun lowBitrateLineIsConservative() {
        assertEquals(true, PureSr.isLowBitrate(0.039))
        assertEquals(false, PureSr.isLowBitrate(0.04))
        assertEquals(false, PureSr.isLowBitrate(0.0))
        assertEquals(false, PureSr.isLowBitrate(-1.0))
    }

    @org.junit.Test
    fun chainCategoryBuckets() {
        assertEquals("关", PureSr.chainCategory(emptyList()))
        assertEquals("VL", PureSr.chainCategory(listOf("Anime4K_Restore_CNN_VL.glsl")))
        assertEquals(
            "双Upscale",
            PureSr.chainCategory(
                listOf("a_Upscale_x.glsl", "b_Upscale_y.glsl")
            )
        )
        assertEquals(
            "单Upscale",
            PureSr.chainCategory(listOf("r.glsl", "a_Upscale_x.glsl"))
        )
        assertEquals(
            "只还原",
            PureSr.chainCategory(listOf("Anime4K_Restore_CNN_Soft_L.glsl"))
        )
    }

    @org.junit.Test
    fun heightClassBoundaries() {
        assertEquals("≤650", PureSr.heightClassOf(650))
        assertEquals("≤1200", PureSr.heightClassOf(651))
        assertEquals("≤1200", PureSr.heightClassOf(1200))
        assertEquals("≤1500", PureSr.heightClassOf(1500))
        assertEquals(">1500", PureSr.heightClassOf(1501))
    }

    @org.junit.Test
    fun learnStartOffsetRules() {
        assertEquals(0, PureSr.learnStartOffset(emptyList()))
        assertEquals(0, PureSr.learnStartOffset(listOf(true, true)))
        assertEquals(1, PureSr.learnStartOffset(listOf(true, true, false)))
        assertEquals(0, PureSr.learnStartOffset(listOf(true, false, false)))
        assertEquals(1, PureSr.learnStartOffset(listOf(true, true, false, false)))
        assertEquals(0, PureSr.learnStartOffset(listOf(false, false, false)))
    }
}

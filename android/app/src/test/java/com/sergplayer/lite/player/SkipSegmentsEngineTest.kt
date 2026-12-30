package com.sergplayer.lite.player

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class SkipSegmentsEngineTest {

    @Test
    fun mergeTheIntroDbAndIntroDbFillsMissingRecapLikeSweetpeaS02E01() {
        val tidbJson = """
            {
              "intro": [{"start_ms": 62000, "end_ms": 115000}],
              "credits": [{"start_ms": 2700000, "end_ms": 2820000}]
            }
        """.trimIndent()
        val idbJson = """
            {
              "recap": {"start_ms": 0, "end_ms": 58000},
              "intro": {"start_ms": 60000, "end_ms": 112000}
            }
        """.trimIndent()

        val tidbSegs = SkipSegmentsEngine.parseTheIntroDbJson(tidbJson, 2820.0)
        val idbSegs = SkipSegmentsEngine.parseIntroDbJson(idbJson, 2820.0)
        val merged = SkipSegmentsEngine.mergeRemoteSegments(tidbSegs, idbSegs)

        assertEquals(3, merged.size)
        val recap = merged.firstOrNull { it.kind == SkipKind.RECAP }
        val intro = merged.firstOrNull { it.kind == SkipKind.INTRO }
        val credits = merged.firstOrNull { it.kind == SkipKind.CREDITS }

        assertNotNull(recap)
        assertEquals("introdb", recap!!.source)
        assertEquals(0.0, recap.startSec, 0.01)
        assertEquals(58.0, recap.endSec!!, 0.01)

        // TheIntroDB wins for intro when present in both
        assertNotNull(intro)
        assertEquals("theintrodb", intro!!.source)
        assertEquals(62.0, intro.startSec, 0.01)
        assertEquals(115.0, intro.endSec!!, 0.01)

        assertNotNull(credits)
        assertEquals(2700.0, credits!!.startSec, 0.01)

        // Gap between 58s and 62s is 4s <= 8s -> merged into single RECAP_INTRO window 0..115s
        val windows = SkipSegmentsEngine.resolveSkipWindows(
            segments = merged,
            durationSec = 2820.0,
            skipIntroEnabled = true,
            skipPreviewEnabled = true,
            minDurationSec = 10,
        )
        assertEquals(1, windows.size)
        assertEquals(SkipWindowKind.RECAP_INTRO, windows[0].kind)
        assertEquals(0.0, windows[0].startSec, 0.01)
        assertEquals(115.0, windows[0].endSec, 0.01)
    }

    @Test
    fun mkvChaptersOverrideRemotePerKind() {
        val remote = listOf(
            SkipSegment(SkipKind.INTRO, 10.0, 70.0, "theintrodb"),
            SkipSegment(SkipKind.RECAP, 0.0, 9.0, "introdb"),
        )
        val mkv = listOf(
            SkipSegment(SkipKind.INTRO, 12.0, 68.0, "mkv"),
        )
        val combined = SkipSegmentsEngine.mergeSkipSegments(mkv, remote)
        val intro = combined.first { it.kind == SkipKind.INTRO }
        val recap = combined.first { it.kind == SkipKind.RECAP }
        assertEquals("mkv", intro.source)
        assertEquals(12.0, intro.startSec, 0.01)
        assertEquals("introdb", recap.source)
    }

    @Test
    fun dynamicMinIntroDurationFiltersShortIntroLikeBlackSnow() {
        val segs = listOf(SkipSegment(SkipKind.INTRO, 120.0, 127.0, "theintrodb")) // 7s intro
        val filteredAt10 = SkipSegmentsEngine.resolveSkipWindows(
            segments = segs,
            durationSec = 3000.0,
            skipIntroEnabled = true,
            skipPreviewEnabled = true,
            minDurationSec = 10,
        )
        assertTrue(filteredAt10.isEmpty())

        val allowedAt5 = SkipSegmentsEngine.resolveSkipWindows(
            segments = segs,
            durationSec = 3000.0,
            skipIntroEnabled = true,
            skipPreviewEnabled = true,
            minDurationSec = 5,
        )
        assertEquals(1, allowedAt5.size)
        assertEquals(SkipWindowKind.INTRO, allowedAt5[0].kind)
    }

    @Test
    fun nonAdjacentRecapAndIntroStaySeparate() {
        val segs = listOf(
            SkipSegment(SkipKind.RECAP, 0.0, 30.0, "introdb"),
            SkipSegment(SkipKind.INTRO, 55.0, 110.0, "theintrodb"), // 25s gap > 8s
        )
        val windows = SkipSegmentsEngine.resolveSkipWindows(segs, 2700.0, true, true, 10)
        assertEquals(2, windows.size)
        assertEquals(SkipWindowKind.RECAP, windows[0].kind)
        assertEquals(SkipWindowKind.INTRO, windows[1].kind)
    }

    @Test
    fun resolveCreditsTriggerRespectsCreditsAndEndingPreview() {
        val dur = 3000.0
        // Default: duration - 35s
        assertEquals(2965.0, SkipSegmentsEngine.resolveCreditsTriggerSec(emptyList(), dur, true), 0.01)

        // Credits at 2900s + ending preview at 2850s
        val segs = listOf(
            SkipSegment(SkipKind.PREVIEW, 10.0, 40.0, "mkv"), // opening preview -> must be ignored
            SkipSegment(SkipKind.PREVIEW, 2850.0, 2895.0, "theintrodb"),
            SkipSegment(SkipKind.CREDITS, 2900.0, 2995.0, "theintrodb"),
        )
        assertEquals(2850.0, SkipSegmentsEngine.resolveCreditsTriggerSec(segs, dur, skipPreviewEnabled = true), 0.01)
        assertEquals(2900.0, SkipSegmentsEngine.resolveCreditsTriggerSec(segs, dur, skipPreviewEnabled = false), 0.01)
    }

    @Test
    fun episodeParsingAndImdbSuggestionScoring() {
        assertEquals(EpisodeNumber(2, 1), SkipSegmentsEngine.parseEpisodeFromTitle("Sweetpea.S02E01.1080p.WEB-DL.mkv", 1))
        assertEquals(EpisodeNumber(1, 5), SkipSegmentsEngine.parseEpisodeFromTitle("Show 1x05 Title", 1))
        assertEquals(EpisodeNumber(3, 12), SkipSegmentsEngine.parseEpisodeFromTitle("Сериал 3 сезон 12 серия", 1))
        assertNull(SkipSegmentsEngine.parseEpisodeFromTitle("Episode 04", queueLength = 1))
        assertEquals(EpisodeNumber(1, 4), SkipSegmentsEngine.parseEpisodeFromTitle("Episode 04", queueLength = 8))

        val (clean, yr) = SkipSegmentsEngine.cleanTitleForImdbSearch("Sweetpea.2024.S02E01.1080p.WEB-DL.HEVC.LostFilm.mkv")
        assertEquals("Sweetpea", clean)
        assertEquals(2024, yr)

        val suggestionJson = """
            {
              "d": [
                {"id": "tt0001111", "l": "Sweetpea", "y": 2010, "qid": "movie"},
                {"id": "tt11218290", "l": "Sweetpea", "y": 2024, "qid": "tvSeries"}
              ]
            }
        """.trimIndent()
        assertEquals(
            "tt11218290",
            SkipSegmentsEngine.parseImdbSuggestionJson(suggestionJson, "Sweetpea", 2024, isSeries = true),
        )
        assertEquals(
            "tt0001111",
            SkipSegmentsEngine.parseImdbSuggestionJson(suggestionJson, "Sweetpea", 2010, isSeries = false),
        )
    }

    @Test
    fun parseTheIntroDbV3ArrayAndObjectSchemas() {
        val v3ArrayJson = """
            {
              "segments": [
                {"type": "recap", "start_ms": 0, "end_ms": 42000},
                {"type": "intro", "start_sec": 45.0, "end_sec": 105.0},
                {"type": "outro", "start_ms": 2650000, "end_ms": 2740000}
              ]
            }
        """.trimIndent()
        val segs = SkipSegmentsEngine.parseTheIntroDbJson(v3ArrayJson, 2750.0)
        assertEquals(3, segs.size)
        assertEquals(0.0, segs.first { it.kind == SkipKind.RECAP }.startSec, 0.01)
        assertEquals(42.0, segs.first { it.kind == SkipKind.RECAP }.endSec!!, 0.01)
        assertEquals(45.0, segs.first { it.kind == SkipKind.INTRO }.startSec, 0.01)
        assertEquals(105.0, segs.first { it.kind == SkipKind.INTRO }.endSec!!, 0.01)
        assertEquals(2650.0, segs.first { it.kind == SkipKind.CREDITS }.startSec, 0.01)
    }

    @Test
    fun parseSkipDbSkipsOutOfRangeAndMapsOutroToCredits() {
        val skipDbJson = """
            {
              "segments": {
                "intro": {"start_ms": 61000, "end_ms": 91000, "match": "exact", "confidence": 0.93},
                "recap": {"start_ms": 0, "end_ms": 35000, "match": "out-of-range"},
                "outro": {"start_ms": 2760000, "end_ms": 2820000, "match": "exact"},
                "preview": {"start_ms": 2700000, "end_ms": 2760000, "match": "exact"}
              }
            }
        """.trimIndent()
        val segs = SkipSegmentsEngine.parseSkipDbJson(skipDbJson, 2820.0)
        assertEquals(3, segs.size)
        assertNull(segs.firstOrNull { it.kind == SkipKind.RECAP })
        val intro = segs.first { it.kind == SkipKind.INTRO }
        assertEquals("skipdb", intro.source)
        assertEquals(61.0, intro.startSec, 0.01)
        assertEquals(91.0, intro.endSec!!, 0.01)
        assertEquals(2760.0, segs.first { it.kind == SkipKind.CREDITS }.startSec, 0.01)
        assertEquals(2700.0, segs.first { it.kind == SkipKind.PREVIEW }.startSec, 0.01)
    }

    @Test
    fun parseAniSkipArmAndJikanParsers() {
        val aniJson = """
            {
              "found": true,
              "results": [
                {"skipType": "op", "interval": {"startTime": 12.5, "endTime": 102.5}},
                {"skipType": "ed", "interval": {"startTime": 1310.0, "endTime": 1400.0}},
                {"skipType": "recap", "interval": {"startTime": 0.0, "endTime": 12.0}}
              ]
            }
        """.trimIndent()
        val segs = SkipSegmentsEngine.parseAniSkipJson(aniJson, 1440.0)
        assertEquals(3, segs.size)
        assertEquals("aniskip", segs.first { it.kind == SkipKind.INTRO }.source)
        assertEquals(12.5, segs.first { it.kind == SkipKind.INTRO }.startSec, 0.01)
        assertEquals(1310.0, segs.first { it.kind == SkipKind.CREDITS }.startSec, 0.01)
        assertEquals(12.0, segs.first { it.kind == SkipKind.RECAP }.endSec!!, 0.01)

        assertEquals(16498, SkipSegmentsEngine.parseArmMalIdJson("""[{"myanimelist": 16498, "anilist": 16498}]"""))
        assertEquals(21, SkipSegmentsEngine.parseArmMalIdJson("""{"myanimelist": 21}"""))

        val jikanJson = """
            {
              "data": [
                {"mal_id": 111, "title": "Attack on Titan: Movie", "year": 2015},
                {"mal_id": 16498, "title": "Shingeki no Kyojin", "title_english": "Attack on Titan", "year": 2013}
              ]
            }
        """.trimIndent()
        assertEquals(16498, SkipSegmentsEngine.parseJikanAnimeSearchJson(jikanJson, "Attack on Titan", 2013))
    }

    @Test
    fun fourWayRemoteMergeAndManualIntroFallbackPriority() {
        val tidb = listOf(SkipSegment(SkipKind.INTRO, 50.0, 110.0, "theintrodb"))
        val idb = listOf(SkipSegment(SkipKind.RECAP, 0.0, 45.0, "introdb"))
        val skipDb = listOf(
            SkipSegment(SkipKind.INTRO, 52.0, 108.0, "skipdb"),
            SkipSegment(SkipKind.CREDITS, 2600.0, 2700.0, "skipdb"),
        )
        val aniSkip = listOf(
            SkipSegment(SkipKind.PREVIEW, 2550.0, 2595.0, "aniskip"),
            SkipSegment(SkipKind.CREDITS, 2610.0, 2700.0, "aniskip"),
        )
        val remoteMerged = SkipSegmentsEngine.mergeRemoteSegments(tidb, idb, skipDb, aniSkip)
        assertEquals("theintrodb", remoteMerged.first { it.kind == SkipKind.INTRO }.source)
        assertEquals("introdb", remoteMerged.first { it.kind == SkipKind.RECAP }.source)
        assertEquals("skipdb", remoteMerged.first { it.kind == SkipKind.CREDITS }.source)
        assertEquals("aniskip", remoteMerged.first { it.kind == SkipKind.PREVIEW }.source)

        // Explicit user-defined manual intro & preview ranges override auto INTRO & RECAP while keeping CREDITS
        val withManualOverride = SkipSegmentsEngine.mergeSkipSegments(
            emptyList(),
            remoteMerged,
            manualIntro = ManualIntroRange(startSec = 135, endSec = 210),
            manualPreview = ManualIntroRange(startSec = 0, endSec = 38),
        )
        val manualSeg = withManualOverride.first { it.kind == SkipKind.INTRO }
        assertEquals("manual", manualSeg.source)
        assertEquals(135.0, manualSeg.startSec, 0.01)
        assertEquals(210.0, manualSeg.endSec!!, 0.01)
        val manualPrev = withManualOverride.first { it.kind == SkipKind.PREVIEW }
        assertEquals("manual", manualPrev.source)
        assertEquals(0.0, manualPrev.startSec, 0.01)
        assertEquals(38.0, manualPrev.endSec!!, 0.01)
        assertNull(withManualOverride.firstOrNull { it.kind == SkipKind.RECAP })
        assertEquals("skipdb", withManualOverride.first { it.kind == SkipKind.CREDITS }.source)

        // When no manual range is set, MKV still beats remote
        val mkv = listOf(SkipSegment(SkipKind.INTRO, 5.0, 65.0, "mkv"))
        val mkvBeatsRemote = SkipSegmentsEngine.mergeSkipSegments(mkv, remoteMerged, manualIntro = null)
        assertEquals("mkv", mkvBeatsRemote.first { it.kind == SkipKind.INTRO }.source)

        // Invalid manual range (<5s) is ignored
        val invalidManual = SkipSegmentsEngine.mergeSkipSegments(
            mkv,
            remoteMerged,
            manualIntro = ManualIntroRange(startSec = 40, endSec = 42),
        )
        assertEquals("mkv", invalidManual.first { it.kind == SkipKind.INTRO }.source)

        // User timestamp parsing (MM:SS, H:MM:SS, plain seconds)
        assertEquals(85, SkipSegmentsEngine.parseTimeInputToSec("01:25"))
        assertEquals(3665, SkipSegmentsEngine.parseTimeInputToSec("1:01:05"))
        assertEquals(90, SkipSegmentsEngine.parseTimeInputToSec("90"))
        assertNull(SkipSegmentsEngine.parseTimeInputToSec("01:75"))
        assertNull(SkipSegmentsEngine.parseTimeInputToSec("abc"))
    }

    @Test
    fun seasonOneEpisodeOneDisablesPreviewAndLaterSeasonPremieresUse3xCountdown() {
        // S01E01: preview disabled even when global skipPreviewEnabled is true
        assertEquals(false, SkipSegmentsEngine.resolveEffectivePreviewEnabled(true, season = 1, episode = 1))
        assertEquals(false, SkipSegmentsEngine.resolveEffectivePreviewEnabled(true, season = 0, episode = 1))
        // S01E02 and S02E01: preview enabled
        assertEquals(true, SkipSegmentsEngine.resolveEffectivePreviewEnabled(true, season = 1, episode = 2))
        assertEquals(true, SkipSegmentsEngine.resolveEffectivePreviewEnabled(true, season = 2, episode = 1))
        assertEquals(false, SkipSegmentsEngine.resolveEffectivePreviewEnabled(false, season = 2, episode = 1))

        // Countdown: 3x only for season > 1, episode == 1 when setting enabled
        assertEquals(6, SkipSegmentsEngine.resolveOpeningCountdownSec(6, season = 1, episode = 1, seasonPremiere3xEnabled = true))
        assertEquals(18, SkipSegmentsEngine.resolveOpeningCountdownSec(6, season = 2, episode = 1, seasonPremiere3xEnabled = true))
        assertEquals(45, SkipSegmentsEngine.resolveOpeningCountdownSec(15, season = 3, episode = 1, seasonPremiere3xEnabled = true))
        assertEquals(6, SkipSegmentsEngine.resolveOpeningCountdownSec(6, season = 2, episode = 1, seasonPremiere3xEnabled = false))
        assertEquals(6, SkipSegmentsEngine.resolveOpeningCountdownSec(6, season = 2, episode = 2, seasonPremiere3xEnabled = true))
    }

    @Test
    fun bilingualTitleSplitsLatinFirstAndRussianChaptersClassifyByPosition() {
        val (cands, yr) = SkipSegmentsEngine.extractTitleCandidatesForImdb(
            "Плохая обезьяна / Bad Monkey [2 сезон: 1-4 серии из 10] (2026) WEB-DL 1080p",
        )
        assertEquals(listOf("Bad Monkey", "Плохая обезьяна"), cands)
        assertEquals(2026, yr)

        val chapters = listOf(
            MkvChapterInfo(0.0, 52.0, "В предыдущих сериях"),
            MkvChapterInfo(641.8, 702.4, "Титры"),
            MkvChapterInfo(2663.0, 2731.0, "Титры"),
        )
        val segs = SkipSegmentsEngine.extractSkipSegmentsFromChapters(chapters, 2731.0)
        assertEquals(3, segs.size)
        assertEquals(0.0, segs.first { it.kind == SkipKind.RECAP }.startSec, 0.01)
        assertEquals(641.8, segs.first { it.kind == SkipKind.INTRO }.startSec, 0.01)
        assertEquals(2663.0, segs.first { it.kind == SkipKind.CREDITS }.startSec, 0.01)
    }
}

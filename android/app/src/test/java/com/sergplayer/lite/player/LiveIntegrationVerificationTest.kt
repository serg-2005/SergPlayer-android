package com.sergplayer.lite.player

import kotlinx.coroutines.runBlocking
import okhttp3.OkHttpClient
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Test

/**
 * Opt-in live network smoke test exercising the exact production Kotlin engines
 * against TheIntroDB, IntroDB, IMDb v3 suggestions, and Rutube Public API.
 * Run with: ./gradlew testDebugUnitTest -DrunLiveTests=true --tests "*LiveIntegrationVerificationTest"
 */
class LiveIntegrationVerificationTest {

    private val http = OkHttpClient.Builder().build()

    @Test
    fun liveSweetpeaS02E01ParallelMergeHasRecapAndIntro() = runBlocking {
        assumeTrue("Set -DrunLiveTests=true to run live checks", System.getProperty("runLiveTests") == "true")

        val segs = SkipSegmentsEngine.fetchRemoteSkipSegments(
            httpClient = http,
            imdbId = "tt11218290",
            title = "Sweetpea",
            season = 2,
            episode = 1,
            isSeries = true,
            durationSec = 2800.0,
        )
        println("[LIVE Sweetpea S02E01] segments=$segs")
        assertTrue("Expected at least 2 segments for Sweetpea S02E01, got: $segs", segs.size >= 2)
        val kinds = segs.map { it.kind }.toSet()
        assertTrue("Expected RECAP in merged segments (from IntroDB), got: $segs", SkipKind.RECAP in kinds)
        assertTrue("Expected INTRO in merged segments, got: $segs", SkipKind.INTRO in kinds)

        val windows = SkipSegmentsEngine.resolveSkipWindows(segs, 2800.0, true, true, 10)
        println("[LIVE Sweetpea S02E01] windows=$windows")
        assertFalse("Expected non-empty skip windows", windows.isEmpty())
    }

    @Test
    fun liveBlackSnowS02E04ShortIntroFilteredByMinDuration10() = runBlocking {
        assumeTrue("Set -DrunLiveTests=true to run live checks", System.getProperty("runLiveTests") == "true")

        val segs = SkipSegmentsEngine.fetchRemoteSkipSegments(
            httpClient = http,
            imdbId = "tt21263178",
            title = "Black Snow",
            season = 2,
            episode = 4,
            isSeries = true,
            durationSec = 3000.0,
        )
        println("[LIVE Black Snow S02E04] segments=$segs")
        val intro = segs.firstOrNull { it.kind == SkipKind.INTRO }
        val windowsAt10 = SkipSegmentsEngine.resolveSkipWindows(segs, 3000.0, true, true, 10)
        val windowsAt5 = SkipSegmentsEngine.resolveSkipWindows(segs, 3000.0, true, true, 5)
        println("[LIVE Black Snow S02E04] intro=$intro windowsAt10=$windowsAt10 windowsAt5=$windowsAt5")
        if (intro != null && intro.endSec != null && (intro.endSec - intro.startSec) < 10.0) {
            assertTrue("Intro shorter than 10s must be filtered out at minDuration=10", windowsAt10.none { it.kind == SkipWindowKind.INTRO })
        }
    }

    @Test
    fun liveRutubeTrailerSearchAndDirectHls() = runBlocking {
        assumeTrue("Set -DrunLiveTests=true to run live checks", System.getProperty("runLiveTests") == "true")

        val duneTrailers = TrailerService.resolveTrailersForCard(
            TrailerQuery(title = "Дюна", origTitle = "Dune", year = "2021", kind = "movie"),
            httpClient = http,
        )
        println("[LIVE Rutube Дюна] count=${duneTrailers.size} first=${duneTrailers.firstOrNull()}")
        assertFalse("Expected Rutube trailer for Дюна", duneTrailers.isEmpty())
        assertTrue(
            "Expected HTTP HLS URL for Дюна, got ${duneTrailers.first().streamUrl}",
            duneTrailers.first().streamUrl.startsWith("http") && duneTrailers.first().streamUrl.contains("m3u8", ignoreCase = true),
        )

        val triggerTrailers = TrailerService.resolveTrailersForCard(
            TrailerQuery(title = "Триггер", year = "2020", kind = "series"),
            httpClient = http,
        )
        println("[LIVE Rutube Триггер] count=${triggerTrailers.size} first=${triggerTrailers.firstOrNull()}")
        assertFalse("Expected Rutube trailer for Триггер", triggerTrailers.isEmpty())
        assertTrue(
            "Expected HTTP HLS URL for Триггер, got ${triggerTrailers.first().streamUrl}",
            triggerTrailers.first().streamUrl.startsWith("http") && triggerTrailers.first().streamUrl.contains("m3u8", ignoreCase = true),
        )
    }
}

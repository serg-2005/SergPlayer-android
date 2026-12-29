package com.sergplayer.lite.player

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class TrailerServiceTest {

    @Test
    fun cleanTitleAndQueryBuilding() {
        assertEquals("Дюна: Часть вторая", TrailerService.cleanTrailerQueryTitle("Дюна: Часть вторая (2024) [4K]"))
        assertEquals("Триггер", TrailerService.cleanTrailerQueryTitle("Триггер · S03E01"))
        assertEquals("Дюна 2021 трейлер", TrailerService.buildSearchQueryString("Дюна", "2021", includeYear = true))
        assertEquals("Dune 2021 русский трейлер", TrailerService.buildSearchQueryString("Dune", "2021", includeYear = true))
        assertEquals("Dune русский трейлер", TrailerService.buildSearchQueryString("Dune", "2021", includeYear = false))
        assertEquals("Dune 2021 trailer", TrailerService.buildOrigFallbackQuery("Dune", "2021"))
    }

    @Test
    fun scoringRejectsNoiseWrongYearMetaAndOldPublicationTs() {
        val query = TrailerQuery(title = "Дюна", origTitle = "Dune", year = "2021", kind = "movie")

        // Hard rejects
        assertEquals(-1000, TrailerService.scoreTrailerCandidate("Дюна (2021) — обзор и разбор концовки трейлер", 120, "Кинопоиск", query))
        assertEquals(-1000, TrailerService.scoreTrailerCandidate("Дюна (2021) — фанатский трейлер", 120, "FanChannel", query))
        assertEquals(-1000, TrailerService.scoreTrailerCandidate("Дюна (2021) — лучший фильм", 120, "Кинопоиск", query)) // no trailer keyword
        assertEquals(-1000, TrailerService.scoreTrailerCandidate("Дюна (2021) — официальный трейлер", 15, "Кинопоиск", query)) // < 25s
        assertEquals(-1000, TrailerService.scoreTrailerCandidate("Дюна (2021) — официальный трейлер", 450, "Кинопоиск", query)) // > 300s
        assertEquals(-1000, TrailerService.scoreTrailerCandidate("Другой фильм (2021) — официальный трейлер", 120, "Кинопоиск", query))

        // Hard-reject mismatched film year in title (>= 3 years diff)
        assertEquals(-1000, TrailerService.scoreTrailerCandidate("Дюна 1984 трейлер", 120, "Кинопоиск", query))

        // Hard-reject mismatched year in description metadata
        assertEquals(
            -1000,
            TrailerService.scoreTrailerCandidate(
                rawTitle = "Дюна — официальный русский трейлер",
                durationSec = 120,
                authorName = "Кинопоиск",
                query = query,
                description = "Год выхода: 1984. Фантастический фильм.",
            ),
        )

        // Hard-reject video uploaded > 2 years before movie release
        assertEquals(
            -1000,
            TrailerService.scoreTrailerCandidate(
                rawTitle = "Дюна — официальный русский трейлер",
                durationSec = 120,
                authorName = "Кинопоиск",
                query = query,
                publicationTs = "2018-05-10T12:00:00",
            ),
        )

        val official = TrailerService.scoreTrailerCandidate(
            rawTitle = "Дюна (2021) — Русский официальный трейлер",
            durationSec = 155,
            authorName = "Кинопоиск",
            query = query,
            publicationTs = "2021-07-22T15:00:00",
        )
        val teaserUnknown = TrailerService.scoreTrailerCandidate(
            rawTitle = "Дюна 2021 тизер",
            durationSec = 45,
            authorName = "RandomUser",
            query = query,
        )

        assertTrue("Official RU trailer should score high ($official)", official >= 100)
        assertTrue("Official should beat random teaser ($official vs $teaserUnknown)", official > teaserUnknown)
    }

    @Test
    fun seriesAllowsSeasonGapUpTo6Years() {
        val seriesQuery = TrailerQuery(title = "Триггер", year = "2024", kind = "series")
        val s1Trailer = TrailerService.scoreTrailerCandidate(
            rawTitle = "Триггер 1 сезон (2020) — официальный русский трейлер",
            durationSec = 130,
            authorName = "Кинопоиск",
            query = seriesQuery,
            publicationTs = "2020-01-15T10:00:00",
        )
        assertTrue("Series season 1 trailer within 6-year gap should remain valid ($s1Trailer)", s1Trailer >= 25)

        val tooOldSeries = TrailerService.scoreTrailerCandidate(
            rawTitle = "Триггер 1 сезон (2015) — официальный русский трейлер",
            durationSec = 130,
            authorName = "Кинопоиск",
            query = seriesQuery,
        )
        assertEquals(-1000, tooOldSeries)
    }

    @Test
    fun parseRutubeSearchResultsAndPlayUrl() {
        val query = TrailerQuery(title = "Триггер", year = "2020", kind = "series")
        val searchJson = """
            {
              "results": [
                {"id": "bad1", "title": "Триггер 1 серия смотреть онлайн", "duration": 3000, "thumbnail_url": "https://img/0.jpg", "author": {"name": "Start"}},
                {"id": "bad_old", "title": "Триггер — трейлер", "duration": 120, "thumbnail_url": "https://img/old.jpg", "author": {"name": "Кинопоиск"}, "publication_ts": "2016-01-01T00:00:00"},
                {"id": "t2", "title": "Триггер (2020) тизер", "duration": 50, "thumbnail_url": "https://img/2.jpg", "author": {"name": "User"}, "publication_ts": "2020-02-01T00:00:00"},
                {"id": "t1", "title": "Триггер (2020) — Официальный русский трейлер", "duration": 135, "thumbnail_url": "https://img/1.jpg", "author": {"name": "Кинопоиск"}, "publication_ts": "2020-02-05T00:00:00"}
              ]
            }
        """.trimIndent()
        val results = TrailerService.parseRutubeSearchResults(searchJson, query)
        assertEquals(2, results.size)
        assertEquals("t1", results[0].id)
        assertEquals("t2", results[1].id)

        val playJson = """{"video_balancer": {"m3u8": "https://video-cdn.rutube.ru/hls/abc/master.m3u8"}}"""
        assertEquals(
            "https://video-cdn.rutube.ru/hls/abc/master.m3u8",
            TrailerService.parseRutubePlayUrl(playJson),
        )
        val fallbackPlayJson = """{"video_balancer": {"default": "https://video-cdn.rutube.ru/hls/def/index.m3u8"}}"""
        assertEquals(
            "https://video-cdn.rutube.ru/hls/def/index.m3u8",
            TrailerService.parseRutubePlayUrl(fallbackPlayJson),
        )
        assertNull(TrailerService.parseRutubePlayUrl("""{"video_balancer": {"m3u8": "invalid"}}"""))
    }
}

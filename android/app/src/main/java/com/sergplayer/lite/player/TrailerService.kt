package com.sergplayer.lite.player

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.withContext
import okhttp3.OkHttpClient
import okhttp3.Request
import org.json.JSONObject
import java.net.URLEncoder
import java.util.Locale
import java.util.concurrent.TimeUnit
import kotlin.math.abs
import kotlin.math.max
import kotlin.math.roundToInt

data class TrailerQuery(
    val title: String,
    val origTitle: String = "",
    val year: String = "",
    val kind: String = "",
    val poster: String = "",
)

data class TrailerCandidate(
    val id: String,
    val title: String,
    val durationSec: Int,
    val thumbnail: String,
    val author: String,
    val score: Int,
)

data class ResolvedTrailer(
    val id: String,
    val title: String,
    val streamUrl: String,
    val poster: String,
    val durationSec: Int,
)

/**
 * In-app Russian trailer resolver powered by Rutube Public API (direct H.264+AAC HLS `.m3u8`,
 * no YouTube / VPN / Referer required, playable natively in Media3 ExoPlayer).
 * Synced with webOS `trailer-service.ts` (strict year filtering across title, description metadata,
 * publication timestamp, series season-gap allowance, and 3-step search fallback including `origTitle`).
 */
object TrailerService {
    private const val MIN_SCORE = 25
    private const val MAX_CACHE_ENTRIES = 60
    private const val HTTP_TIMEOUT_SEC = 7L

    private val CYRILLIC_RE = Regex("""[а-яёА-ЯЁ]""")
    private val YEAR_4_RE = Regex("""^\d{4}$""")
    private val YEAR_ANY_RE = Regex("""\b(19[5-9]\d|20[0-3]\d)\b""")
    private val SEASON_RE = Regex("""сезон|season|\bs0?\d+\b""", RegexOption.IGNORE_CASE)
    private val DESC_META_YEAR_RE = Regex(
        """(?:год(?:\s+выхода)?|премьера(?:\s*\([^)]*\))?|выпуск|release(?:\s+date)?)\s*[:—–\-]?\s*(?:\d{1,2}\s+[а-яёa-z]+\s+)?(19[5-9]\d|20[0-3]\d)\b""",
        RegexOption.IGNORE_CASE,
    )
    private val PUB_YEAR_RE = Regex("""^(19[5-9]\d|20[0-3]\d)""")
    private val TRAILING_EP_RE = Regex("""\s*[·•|—–\-]\s*s\d{1,2}(?:e\d{1,3})?.*$""", RegexOption.IGNORE_CASE)

    private val NEGATIVE_RE = Regex(
        """обзор|разбор|реакц|мнение|объяснение|концовк|пасхалк|саундтрек|\bost\b|интервью|interview|бэкстейдж|backstage|making\s+of|фанатск|фан-?трейлер|fan\s*made|концепт|concept|пародия|parody|смотреть\s+онлайн|полный\s+фильм|\b\d+\s*серия\b|\bвыпуск\b""",
        RegexOption.IGNORE_CASE,
    )
    private val TRAILER_SIGNAL_RE = Regex(
        """трейлер|тизер|trailer|teaser|промо|promo|анонс""",
        RegexOption.IGNORE_CASE,
    )
    private val FULL_TRAILER_RE = Regex("""трейлер|trailer""", RegexOption.IGNORE_CASE)
    private val TEASER_RE = Regex("""тизер|teaser""", RegexOption.IGNORE_CASE)
    private val RU_SIGNAL_RE = Regex(
        """русск|дубляж|дублирован|озвучк|официальн|кинопоиск""",
        RegexOption.IGNORE_CASE,
    )
    private val OFFICIAL_AUTHOR_RE = Regex(
        """кинопоиск|ivideos|в\s+рейтинге|start|wink|okko|иви|kion|premier|тнт|стс|red\s+head\s+sound|melor\s+film|central\s+partnership|централ\s+партнершип|атмосфера\s+кино|вольга|amediateka""",
        RegexOption.IGNORE_CASE,
    )

    private val cache = object : LinkedHashMap<String, List<ResolvedTrailer>>(MAX_CACHE_ENTRIES + 1, 0.75f, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, List<ResolvedTrailer>>?): Boolean =
            size > MAX_CACHE_ENTRIES
    }

    private val defaultClient: OkHttpClient by lazy {
        OkHttpClient.Builder()
            .connectTimeout(HTTP_TIMEOUT_SEC, TimeUnit.SECONDS)
            .readTimeout(HTTP_TIMEOUT_SEC, TimeUnit.SECONDS)
            .followRedirects(true)
            .followSslRedirects(false)
            .build()
    }

    private fun isAllowedSeriesSeasonGap(query: TrailerQuery, title: String, diff: Int): Boolean {
        val k = query.kind.trim().lowercase(Locale.ROOT)
        val isSeries = k == "series" || k == "anime" || k == "tvshow" || k == "tvshows"
        return isSeries && SEASON_RE.containsMatchIn(title) && diff <= 6
    }

    fun cleanTrailerQueryTitle(raw: String): String {
        return raw
            .replace(Regex("""\[[^\]]*]"""), " ")
            .replace(Regex("""\([^)]*\)"""), " ")
            .replace(TRAILING_EP_RE, "")
            .replace(Regex("""\s+"""), " ")
            .trim()
    }

    private fun normalizeText(s: String): String =
        s.lowercase(Locale.ROOT)
            .replace('ё', 'е')
            .replace(Regex("""[^a-zа-я0-9]+"""), " ")
            .trim()

    private fun tokenize(norm: String): List<String> =
        norm.split(' ').filter { it.length >= 2 }

    private fun matchTitleScore(normCandidate: String, candTokens: Set<String>, rawQueryTitle: String): Int {
        val clean = cleanTrailerQueryTitle(rawQueryTitle)
        val normQuery = normalizeText(clean)
        if (normQuery.length < 2) return -1
        if (normCandidate.contains(normQuery)) return 35
        val qTokens = tokenize(normQuery)
        if (qTokens.isEmpty()) return -1
        val matched = qTokens.count { candTokens.contains(it) }
        val ratio = matched.toDouble() / qTokens.size.toDouble()
        val minRatio = if (qTokens.size == 1) 1.0 else 0.6
        if (ratio < minRatio) return -1
        return (ratio * 25.0).roundToInt()
    }

    fun scoreTrailerCandidate(
        rawTitle: String,
        durationSec: Int,
        authorName: String,
        query: TrailerQuery,
        description: String = "",
        publicationTs: String = "",
    ): Int {
        val title = rawTitle.trim()
        if (title.isEmpty()) return -1000
        if (durationSec < 25 || durationSec > 300) return -1000
        if (NEGATIVE_RE.containsMatchIn(title)) return -1000
        if (!TRAILER_SIGNAL_RE.containsMatchIn(title)) return -1000

        val normTitle = normalizeText(title)
        val candTokens = tokenize(normTitle).toSet()
        val tScore1 = matchTitleScore(normTitle, candTokens, query.title)
        val tScore2 = if (query.origTitle.isNotBlank()) matchTitleScore(normTitle, candTokens, query.origTitle) else -1
        val bestTitleScore = max(tScore1, tScore2)
        if (bestTitleScore < 0) return -1000

        var score = bestTitleScore

        // Year validation across title, description metadata, and upload timestamp (hard-reject mismatched films!)
        val qYearStr = query.year.trim().take(4)
        if (YEAR_4_RE.matches(qYearStr)) {
            val wantedYear = qYearStr.toInt()
            val yearsInTitle = YEAR_ANY_RE.findAll(title).mapNotNull { it.groupValues[1].toIntOrNull() }.toList()
            if (yearsInTitle.isNotEmpty()) {
                val minDiff = yearsInTitle.minOf { abs(it - wantedYear) }
                when {
                    minDiff == 0 -> score += 20
                    minDiff == 1 -> score += 10
                    minDiff >= 3 -> {
                        if (isAllowedSeriesSeasonGap(query, title, minDiff)) {
                            score -= 20
                        } else {
                            return -1000
                        }
                    }
                }
            } else if (description.isNotBlank()) {
                val descYears = DESC_META_YEAR_RE.findAll(description).mapNotNull { it.groupValues[1].toIntOrNull() }.toList()
                if (descYears.isNotEmpty()) {
                    val minDiff = descYears.minOf { abs(it - wantedYear) }
                    if (minDiff >= 3 && !isAllowedSeriesSeasonGap(query, title, minDiff)) {
                        return -1000
                    }
                }
            }

            if (publicationTs.isNotBlank()) {
                val pubYear = PUB_YEAR_RE.find(publicationTs.trim())?.groupValues?.get(1)?.toIntOrNull() ?: 0
                if (pubYear > 0 && pubYear < wantedYear - 2) {
                    val gap = wantedYear - pubYear
                    if (!isAllowedSeriesSeasonGap(query, title, gap)) {
                        return -1000
                    }
                }
            }
        }

        // Russian language signals
        if (RU_SIGNAL_RE.containsMatchIn(title)) score += 18

        // Full trailer vs teaser
        if (FULL_TRAILER_RE.containsMatchIn(title) && !TEASER_RE.containsMatchIn(title)) {
            score += 10
        } else {
            score += 2
        }

        // Official RU studio / distributor channels
        if (authorName.isNotBlank() && OFFICIAL_AUTHOR_RE.containsMatchIn(authorName)) {
            score += 22
        }

        // Optimal trailer duration (60..210 s)
        if (durationSec in 60..210) score += 8

        return score
    }

    fun parseRutubeSearchResults(jsonText: String, query: TrailerQuery): List<TrailerCandidate> {
        val root = try {
            JSONObject(jsonText)
        } catch (_: Throwable) {
            return emptyList()
        }
        val arr = root.optJSONArray("results") ?: return emptyList()
        val byId = LinkedHashMap<String, TrailerCandidate>()
        for (i in 0 until arr.length()) {
            val item = arr.optJSONObject(i) ?: continue
            val id = item.optString("id", "").trim()
            val title = item.optString("title", "").trim()
            if (id.isEmpty() || title.isEmpty()) continue
            val dur = item.optInt("duration", 0)
            val thumb = item.optString("thumbnail_url", "").trim()
            val author = item.optJSONObject("author")?.optString("name", "").orEmpty().trim()
            val description = item.optString("description", "")
            val publicationTs = item.optString("publication_ts", "")
            val score = scoreTrailerCandidate(
                rawTitle = title,
                durationSec = dur,
                authorName = author,
                query = query,
                description = description,
                publicationTs = publicationTs,
            )
            if (score < MIN_SCORE) continue
            val cand = TrailerCandidate(id, title, dur, thumb, author, score)
            val prev = byId[id]
            if (prev == null || cand.score > prev.score) {
                byId[id] = cand
            }
        }
        return byId.values.sortedByDescending { it.score }.take(5)
    }

    fun parseRutubePlayUrl(jsonText: String): String? {
        val root = try {
            JSONObject(jsonText)
        } catch (_: Throwable) {
            return null
        }
        val vb = root.optJSONObject("video_balancer") ?: return null
        val m3u8 = vb.optString("m3u8", "").trim()
        if (m3u8.startsWith("http://", ignoreCase = true) || m3u8.startsWith("https://", ignoreCase = true)) {
            return m3u8
        }
        val def = vb.optString("default", "").trim()
        if (def.startsWith("http://", ignoreCase = true) || def.startsWith("https://", ignoreCase = true)) {
            return def
        }
        return null
    }

    fun buildSearchQueryString(cleanTitle: String, year: String, includeYear: Boolean): String {
        val y = if (includeYear && YEAR_4_RE.matches(year.trim().take(4))) year.trim().take(4) else ""
        val isCyrillic = CYRILLIC_RE.containsMatchIn(cleanTitle)
        val suffix = if (isCyrillic) "трейлер" else "русский трейлер"
        return if (y.isNotEmpty()) "$cleanTitle $y $suffix" else "$cleanTitle $suffix"
    }

    fun buildOrigFallbackQuery(cleanOrig: String, year: String): String {
        val y = if (YEAR_4_RE.matches(year.trim().take(4))) year.trim().take(4) else ""
        return if (y.isNotEmpty()) "$cleanOrig $y trailer" else "$cleanOrig trailer"
    }

    suspend fun resolveTrailersForCard(
        query: TrailerQuery,
        httpClient: OkHttpClient = defaultClient,
    ): List<ResolvedTrailer> = coroutineScope {
        val cleanTitle = cleanTrailerQueryTitle(query.title).ifBlank { cleanTrailerQueryTitle(query.origTitle) }
        if (cleanTitle.length < 2) return@coroutineScope emptyList()
        val year4 = query.year.trim().take(4).takeIf { YEAR_4_RE.matches(it) }.orEmpty()
        val cacheKey = "${normalizeText(cleanTitle)}:$year4:${query.kind.lowercase(Locale.ROOT)}"
        synchronized(cache) {
            cache[cacheKey]?.let { return@coroutineScope it }
        }

        val effectiveQuery = query.copy(title = cleanTitle, year = year4)
        val qPrimary = buildSearchQueryString(cleanTitle, year4, includeYear = year4.isNotEmpty())
        var candidates = searchRutube(httpClient, qPrimary, effectiveQuery)

        // Fallback 1: without year if year-qualified search yielded zero valid candidates
        if (candidates.isEmpty() && year4.isNotEmpty()) {
            val qFallback = "$cleanTitle трейлер"
            candidates = searchRutube(httpClient, qFallback, effectiveQuery)
        }

        // Fallback 2: search by origTitle + "trailer" if localized search yielded zero valid candidates
        if (candidates.isEmpty() && query.origTitle.isNotBlank()) {
            val cleanOrig = cleanTrailerQueryTitle(query.origTitle)
            if (cleanOrig.length >= 2 && normalizeText(cleanOrig) != normalizeText(cleanTitle)) {
                val qOrig = buildOrigFallbackQuery(cleanOrig, year4)
                candidates = searchRutube(httpClient, qOrig, effectiveQuery)
            }
        }

        if (candidates.isEmpty()) return@coroutineScope emptyList()

        // Resolve top-1 + up to 2 backup candidates in parallel (total up to 3 trailers)
        val top3 = candidates.take(3)
        val resolved = top3.map { cand ->
            async(Dispatchers.IO) {
                val streamUrl = fetchRutubePlayUrl(httpClient, cand.id) ?: return@async null
                ResolvedTrailer(
                    id = cand.id,
                    title = cand.title,
                    streamUrl = streamUrl,
                    poster = query.poster.ifBlank { cand.thumbnail },
                    durationSec = cand.durationSec,
                )
            }
        }.awaitAll().filterNotNull()

        if (resolved.isNotEmpty()) {
            synchronized(cache) {
                cache[cacheKey] = resolved
            }
        }
        resolved
    }

    private suspend fun searchRutube(
        httpClient: OkHttpClient,
        searchText: String,
        query: TrailerQuery,
    ): List<TrailerCandidate> = withContext(Dispatchers.IO) {
        val encoded = URLEncoder.encode(searchText, "UTF-8")
        val url = "https://rutube.ru/api/search/video/?query=$encoded&page=1&format=json"
        val body = fetchText(httpClient, url) ?: return@withContext emptyList()
        parseRutubeSearchResults(body, query)
    }

    private fun fetchRutubePlayUrl(httpClient: OkHttpClient, videoId: String): String? {
        val url = "https://rutube.ru/api/play/options/${URLEncoder.encode(videoId, "UTF-8")}/?format=json"
        val body = fetchText(httpClient, url) ?: return null
        return parseRutubePlayUrl(body)
    }

    private fun fetchText(httpClient: OkHttpClient, url: String): String? {
        if (!url.startsWith("https://", ignoreCase = true)) return null
        return try {
            val client = httpClient.newBuilder()
                .connectTimeout(HTTP_TIMEOUT_SEC, TimeUnit.SECONDS)
                .readTimeout(HTTP_TIMEOUT_SEC, TimeUnit.SECONDS)
                .followSslRedirects(false)
                .build()
            val req = Request.Builder()
                .url(url)
                .header("Accept", "application/json")
                .header("User-Agent", "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/131.0.0.0 Safari/537.36")
                .build()
            client.newCall(req).execute().use { resp ->
                if (!resp.isSuccessful || !resp.request.url.isHttps) return null
                val body = resp.body ?: return null
                val maxBytes = 2 * 1024 * 1024
                if (body.contentLength() > maxBytes) return null
                val out = java.io.ByteArrayOutputStream()
                val buf = ByteArray(8192)
                var total = 0
                body.byteStream().use { input ->
                    while (true) {
                        val n = input.read(buf)
                        if (n < 0) break
                        total += n
                        if (total > maxBytes) return null
                        out.write(buf, 0, n)
                    }
                }
                out.toString(Charsets.UTF_8.name()).takeIf { it.isNotBlank() }
            }
        } catch (_: Throwable) {
            null
        }
    }
}

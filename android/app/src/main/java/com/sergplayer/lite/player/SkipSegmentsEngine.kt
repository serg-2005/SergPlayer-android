package com.sergplayer.lite.player

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.withContext
import okhttp3.OkHttpClient
import okhttp3.Request
import org.json.JSONArray
import org.json.JSONObject
import java.io.ByteArrayOutputStream
import java.net.URLEncoder
import java.util.Locale
import java.util.concurrent.TimeUnit
import kotlin.math.abs
import kotlin.math.max
import kotlin.math.roundToInt

enum class SkipKind {
    INTRO,
    RECAP,
    PREVIEW,
    CREDITS,
}

enum class SkipWindowKind {
    INTRO,
    RECAP,
    PREVIEW,
    RECAP_INTRO,
}

data class SkipSegment(
    val kind: SkipKind,
    val startSec: Double,
    val endSec: Double?,
    val source: String,
)

data class SkipWindow(
    val kind: SkipWindowKind,
    val startSec: Double,
    val endSec: Double,
)

data class EpisodeNumber(
    val season: Int,
    val episode: Int,
)

/**
 * Smart intro / recap / preview / credits segment engine:
 *  1. Classifies MKV Chapters (highest priority).
 *  2. Queries TheIntroDB (v3 with v2 fallback), IntroDB, SkipDB (ODbL 1.0), and AniSkip (for anime)
 *     IN PARALLEL and merges missing kinds.
 *  3. Resolves missing IMDb IDs via IMDb v3 suggestion API, and MAL IDs via ARM / Jikan v4.
 *  4. Falls back to optional per-series manual intro skip (`0..manualIntroSec`) when no INTRO was found.
 *  5. Merges adjacent opening windows (gap <= 8 s) and filters dynamically by `minDurationSec`.
 *  6. Computes optimal Next-Episode trigger timestamp (`resolveCreditsTriggerSec`).
 */
object SkipSegmentsEngine {
    private const val ADJACENT_SKIP_GAP_SEC = 8.0
    private const val MAX_CACHE_ENTRIES = 200
    private const val HTTP_TIMEOUT_SEC = 6L
    private const val MAX_JSON_BYTES = 512 * 1024

    private val IMDB_ID_RE = Regex("""^tt\d{5,}$""", RegexOption.IGNORE_CASE)

    // Episode parsing regexes
    private val S_E_RE = Regex("""(?:^|[^a-zа-яё0-9])s(\d{1,3})\s*[._x-]?\s*e(\d{1,4})(?:[^a-zа-яё0-9]|$)""", RegexOption.IGNORE_CASE)
    private val X_SE_RE = Regex("""(?:^|[^a-zа-яё0-9])(\d{1,2})\s*[xх]\s*(\d{1,4})(?:[^a-zа-яё0-9]|$)""", RegexOption.IGNORE_CASE)
    private val RU_SE_RE = Regex("""(\d{1,3})\s*сез(?:он)?[^\d]{0,12}(\d{1,4})\s*сер""", RegexOption.IGNORE_CASE)
    private val EP_ONLY_RE = Regex("""(?:^|[^a-zа-яё0-9])(?:(?:ep|episode|e|сер(?:ия)?)[.\s_-]*(\d{1,4})|(\d{1,4})\s*сер(?:ия)?)(?:[^a-zа-яё0-9]|$)""", RegexOption.IGNORE_CASE)

    // Title cleaning regexes
    private val FILE_EXT_RE = Regex("""\.(?:mkv|mp4|avi|mov|m4v|webm|ts|m2ts|wmv|flv)$""", RegexOption.IGNORE_CASE)
    private val YEAR_TOKEN_RE = Regex("""(?:^|[\s._(\[\-])((?:19[5-9]\d|20[0-3]\d))(?=$|[\s._)\]\-])""")
    private val RELEASE_NOISE_RE = Regex(
        """(?:^|[\s._(\[\-])(?:2160p|1080p|720p|480p|4k|uhd|hdr\d*|dv|dolby|web-?dl(?:rip)?|web-?rip|bd-?rip|bd-?remux|bluray|blu-?ray|hdrip|hdtv|dvdrip|hevc|x265|h\.?265|x264|h\.?264|av1|ac3|eac3|dts|aac|rus|eng|sub|dub|mvo|dvo|avo|lostfilm|coldfilm|newstudio|hdrezka|redheadsound|rhs|tvshows|jaskier|alexfilm|baibako|kerob|anilibria|seasonvar|кубик|дубляж)(?=$|[\s._)\]\-])""",
        RegexOption.IGNORE_CASE,
    )

    // Chapter classification regexes (checked in strict order: recap -> preview -> intro -> credits)
    // NOTE: On JVM/Android Regex, `\w` and `\b` are ASCII-only — never use `\w` or `\b` with Cyrillic!
    private val RECAP_TITLE_RE = Regex(
        """\b(?:recap|previously(?:\s*on)?)\b|ранее(?:\s*в\s*сериал|(?=$|[^а-яё]))|в\s*предыдущ[а-яё]*\s*сери|в\s*прошл[а-яё]*\s*сери|предыдущ[а-яё]*\s*сери|кратк[а-яё]*\s*(?:содержан|пересказ)|напоминан""",
        RegexOption.IGNORE_CASE,
    )
    private val PREVIEW_TITLE_RE = Regex(
        """\b(?:preview|next\s*(?:on|episode)|teaser)\b|превью|далее\s*в\s*сериал|в\s*следующ[а-яё]*\s*сери""",
        RegexOption.IGNORE_CASE,
    )
    private val INTRO_TITLE_RE = Regex(
        """\b(?:intro|opening|op|title\s*sequence|main\s*titles?|opening\s*(?:credits|titles?)|title\s*card|theme\s*song|show\s*intro)\b|заставк|интро|опенинг|начальн[а-яё]*\s*титр|титр[а-яё]*\s*начал|вступлени""",
        RegexOption.IGNORE_CASE,
    )
    private val CREDITS_TITLE_RE = Regex(
        """\b(?:credits|outro|ending|ed|end\s*(?:credits|titles?)|closing)\b|финальн[а-яё]*\s*титр|конечн[а-яё]*\s*титр|титр[а-яё]*\s*конц|концовк|эндинг|эпилог""",
        RegexOption.IGNORE_CASE,
    )
    private val GENERIC_TITLES_RE = Regex(
        """^(?:titles?|титр[ы]?)$""",
        RegexOption.IGNORE_CASE,
    )
    private val MAIN_FEATURE_TITLE_RE = Regex(
        """\b(?:episode|main\s*(?:feature|movie|show)|movie|film|part\s*1|act\s*1)\b|начал[а-яё]*\s*(?:фильм|сери)|серия|фильм""",
        RegexOption.IGNORE_CASE,
    )

    private val remoteCache = object : LinkedHashMap<String, List<SkipSegment>>(MAX_CACHE_ENTRIES + 1, 0.75f, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, List<SkipSegment>>?): Boolean =
            size > MAX_CACHE_ENTRIES
    }
    private val imdbCache = object : LinkedHashMap<String, String>(MAX_CACHE_ENTRIES + 1, 0.75f, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, String>?): Boolean =
            size > MAX_CACHE_ENTRIES
    }
    private val malIdCache = object : LinkedHashMap<String, Int>(MAX_CACHE_ENTRIES + 1, 0.75f, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, Int>?): Boolean =
            size > MAX_CACHE_ENTRIES
    }

    fun isValidImdbId(id: String?): Boolean = !id.isNullOrBlank() && IMDB_ID_RE.matches(id.trim())

    fun parseEpisodeFromTitle(title: String, queueLength: Int = 1): EpisodeNumber? {
        if (title.isBlank()) return null
        val lower = title.lowercase(Locale.ROOT)
        S_E_RE.find(lower)?.let { m ->
            val s = m.groupValues[1].toIntOrNull() ?: return@let
            val e = m.groupValues[2].toIntOrNull() ?: return@let
            if (s > 0 && e > 0) return EpisodeNumber(s, e)
        }
        X_SE_RE.find(lower)?.let { m ->
            val s = m.groupValues[1].toIntOrNull() ?: return@let
            val e = m.groupValues[2].toIntOrNull() ?: return@let
            if (s > 0 && e > 0) return EpisodeNumber(s, e)
        }
        RU_SE_RE.find(lower)?.let { m ->
            val s = m.groupValues[1].toIntOrNull() ?: return@let
            val e = m.groupValues[2].toIntOrNull() ?: return@let
            if (s > 0 && e > 0) return EpisodeNumber(s, e)
        }
        if (queueLength > 1) {
            EP_ONLY_RE.find(lower)?.let { m ->
                val e = (m.groupValues[1].ifBlank { m.groupValues[2] }).toIntOrNull() ?: return@let
                if (e > 0) return EpisodeNumber(1, e)
            }
        }
        return null
    }

    fun cleanTitleForImdbSearch(rawTitle: String): Pair<String, Int?> {
        var s = rawTitle.trim().replace(FILE_EXT_RE, "")
        // Take last 4-digit year token
        val years = YEAR_TOKEN_RE.findAll(s).toList()
        val year = years.lastOrNull()?.groupValues?.get(1)?.toIntOrNull()
        // Strip [...] and (...)
        s = s.replace(Regex("""\[[^\]]*]"""), " ")
            .replace(Regex("""\([^)]*\)"""), " ")
            .replace(Regex("""[._]+"""), " ")
            .replace(Regex("""\s+"""), " ")
            .trim()
        // Cut at earliest episode/noise/year marker (at index > 0); match on lowercase so Cyrillic ignores case on JVM/Android.
        val sLower = s.lowercase(Locale.ROOT)
        var cutIdx = s.length
        for (re in listOf(S_E_RE, X_SE_RE, RU_SE_RE, RELEASE_NOISE_RE)) {
            val m = re.find(sLower)
            if (m != null && m.range.first > 0 && m.range.first < cutIdx) {
                cutIdx = m.range.first
            }
        }
        if (year != null) {
            val yIdx = s.indexOf(year.toString())
            if (yIdx > 0 && yIdx < cutIdx) cutIdx = yIdx
        }
        s = s.substring(0, cutIdx)
            .replace(Regex("""[\s\-–—:|/]+$"""), "")
            .replace(Regex("""^[\s\-–—:|/]+"""), "")
            .trim()
        // If title contains "RU / Orig", keep both intact here; `extractTitleCandidatesForImdb` splits parts cleanly.
        if (s.length < 2) return "" to year
        return s to year
    }

    /**
     * Splits bilingual tracker titles like `"Плохая обезьяна / Bad Monkey"` into clean search candidates,
     * preferring the Latin/original part first for IMDb Suggestion API accuracy.
     */
    fun extractTitleCandidatesForImdb(rawTitle: String): Pair<List<String>, Int?> {
        val (clean, year) = cleanTitleForImdbSearch(rawTitle)
        if (clean.length < 2) return emptyList<String>() to year
        val parts = clean.split(Regex("""\s*/\s*"""))
            .map { it.trim() }
            .filter { it.length >= 2 }
        if (parts.size <= 1) return listOf(clean) to year
        val latinFirst = parts.sortedByDescending { p ->
            val hasLatin = p.any { it in 'a'..'z' || it in 'A'..'Z' }
            val hasCyrillic = p.any { it in 'а'..'я' || it in 'А'..'Я' || it == 'ё' || it == 'Ё' }
            when {
                hasLatin && !hasCyrillic -> 2
                hasLatin -> 1
                else -> 0
            }
        }
        return latinFirst.distinct() to year
    }

    fun isValidSegment(seg: SkipSegment, durationSec: Double): Boolean {
        if (!seg.startSec.isFinite() || seg.startSec < 0.0) return false
        val endSec = seg.endSec
        if (endSec != null && (!endSec.isFinite() || endSec <= seg.startSec)) return false
        return when (seg.kind) {
            SkipKind.INTRO, SkipKind.RECAP -> {
                if (endSec == null) return false
                val len = endSec - seg.startSec
                if (len < 5.0 || len > 300.0) return false
                if (durationSec > 0.0 && seg.startSec >= durationSec * 0.45) return false
                true
            }
            SkipKind.PREVIEW -> {
                if (durationSec > 0.0) {
                    val isOpening = seg.startSec < durationSec * 0.45
                    val isEnding = seg.startSec > durationSec * 0.55
                    if (isOpening) {
                        if (endSec == null) return false
                        val len = endSec - seg.startSec
                        len in 5.0..300.0
                    } else {
                        isEnding
                    }
                } else {
                    if (endSec != null) {
                        val len = endSec - seg.startSec
                        len in 5.0..300.0
                    } else {
                        true
                    }
                }
            }
            SkipKind.CREDITS -> {
                if (durationSec > 0.0) seg.startSec > durationSec * 0.55 else true
            }
        }
    }

    fun extractSkipSegmentsFromChapters(
        chapters: List<MkvChapterInfo>,
        durationSec: Double,
    ): List<SkipSegment> {
        if (chapters.isEmpty()) return emptyList()
        val byKind = LinkedHashMap<SkipKind, SkipSegment>()

        for (ch in chapters) {
            val t = ch.title.trim().lowercase(Locale.ROOT)
            if (t.isEmpty()) continue
            val kind = when {
                RECAP_TITLE_RE.containsMatchIn(t) -> SkipKind.RECAP
                PREVIEW_TITLE_RE.containsMatchIn(t) -> SkipKind.PREVIEW
                INTRO_TITLE_RE.containsMatchIn(t) -> SkipKind.INTRO
                CREDITS_TITLE_RE.containsMatchIn(t) -> SkipKind.CREDITS
                GENERIC_TITLES_RE.matches(t) -> {
                    when {
                        durationSec > 0.0 && ch.startSec > durationSec * 0.55 -> SkipKind.CREDITS
                        durationSec > 0.0 && ch.startSec < durationSec * 0.45 -> SkipKind.INTRO
                        ch.endSec != null && (ch.endSec - ch.startSec) in 5.0..300.0 -> SkipKind.INTRO
                        else -> SkipKind.CREDITS
                    }
                }
                else -> null
            } ?: continue
            val seg = SkipSegment(kind = kind, startSec = ch.startSec, endSec = ch.endSec, source = "mkv")
            if (isValidSegment(seg, durationSec) && !byKind.containsKey(kind)) {
                byKind[kind] = seg
            }
        }

        // Common WEB-DL pattern: Chapter 01 (0..N) followed by "Main Feature" / "Episode" at 15..180 s
        if (!byKind.containsKey(SkipKind.INTRO) && chapters.size >= 2) {
            val c0 = chapters[0]
            val c1 = chapters[1]
            if (c0.startSec <= 5.0 && c1.startSec in 15.0..180.0 && MAIN_FEATURE_TITLE_RE.containsMatchIn(c1.title.lowercase(Locale.ROOT))) {
                val seg = SkipSegment(SkipKind.INTRO, 0.0, c1.startSec, source = "mkv")
                if (isValidSegment(seg, durationSec)) {
                    byKind[SkipKind.INTRO] = seg
                }
            }
        }

        return byKind.values.toList()
    }

    private fun normalizeTitleMatch(s: String): String =
        s.lowercase(Locale.ROOT)
            .replace('ё', 'е')
            .replace(Regex("""[^a-zа-я0-9]+"""), " ")
            .trim()

    /**
     * Pure parser for IMDb suggestion JSON (`https://v3.sg.media-imdb.com/suggestion/x/<title>.json`).
     */
    fun parseImdbSuggestionJson(
        jsonText: String,
        cleanTitle: String,
        wantedYear: Int?,
        isSeries: Boolean,
    ): String? {
        val normTarget = normalizeTitleMatch(cleanTitle)
        if (normTarget.length < 2) return null
        val root = try {
            JSONObject(jsonText)
        } catch (_: Throwable) {
            return null
        }
        val arr = root.optJSONArray("d") ?: return null
        var bestId: String? = null
        var bestScore = -1

        for (i in 0 until arr.length()) {
            val item = arr.optJSONObject(i) ?: continue
            val id = item.optString("id", "").trim()
            if (!IMDB_ID_RE.matches(id)) continue

            val qid = item.optString("qid", "").lowercase(Locale.ROOT)
            val isItemSeries = qid == "tvseries" || qid == "tvminiseries"
            val isItemMovie = qid == "movie" || qid == "tvmovie"
            if (isSeries && isItemMovie) continue
            if (!isSeries && isItemSeries) continue

            val label = item.optString("l", "")
            val normLabel = normalizeTitleMatch(label)
            if (normLabel.isEmpty()) continue

            var score = 0
            score += when {
                normLabel == normTarget -> 6
                normLabel.startsWith(normTarget) || normTarget.startsWith(normLabel) -> 3
                else -> continue
            }
            if ((isSeries && isItemSeries) || (!isSeries && isItemMovie)) {
                score += 4
            }
            if (wantedYear != null && item.has("y") && !item.isNull("y")) {
                val itemYear = item.optInt("y", 0)
                if (itemYear > 1900) {
                    val diff = abs(itemYear - wantedYear)
                    score += when {
                        diff == 0 -> 4
                        diff == 1 -> 2
                        diff == 2 -> 0
                        else -> -4
                    }
                }
            }
            if (score > bestScore) {
                bestScore = score
                bestId = id
            }
        }
        return bestId
    }

    private fun extractStartEndSec(obj: JSONObject): Pair<Double, Double?>? {
        val startSec = when {
            obj.has("start_ms") && !obj.isNull("start_ms") -> obj.optDouble("start_ms", Double.NaN) / 1000.0
            obj.has("start_sec") && !obj.isNull("start_sec") -> obj.optDouble("start_sec", Double.NaN)
            obj.has("startTime") && !obj.isNull("startTime") -> obj.optDouble("startTime", Double.NaN)
            obj.has("start") && !obj.isNull("start") -> obj.optDouble("start", Double.NaN)
            else -> Double.NaN
        }
        if (!startSec.isFinite() || startSec < 0.0) return null
        val endSecRaw = when {
            obj.has("end_ms") && !obj.isNull("end_ms") -> obj.optDouble("end_ms", Double.NaN) / 1000.0
            obj.has("end_sec") && !obj.isNull("end_sec") -> obj.optDouble("end_sec", Double.NaN)
            obj.has("endTime") && !obj.isNull("endTime") -> obj.optDouble("endTime", Double.NaN)
            obj.has("end") && !obj.isNull("end") -> obj.optDouble("end", Double.NaN)
            else -> Double.NaN
        }
        val endSec = if (endSecRaw.isFinite() && endSecRaw > startSec) endSecRaw else null
        return startSec to endSec
    }

    private fun mapSegmentKind(rawType: String): SkipKind? = when (rawType.trim().lowercase(Locale.ROOT)) {
        "intro", "op", "mixed-op", "opening" -> SkipKind.INTRO
        "recap" -> SkipKind.RECAP
        "preview", "teaser" -> SkipKind.PREVIEW
        "credits", "outro", "ed", "mixed-ed", "ending" -> SkipKind.CREDITS
        else -> null
    }

    /**
     * Pure parser for TheIntroDB v3 & v2 JSON (`https://api.theintrodb.org/v3/media?...` / `/v2/media?...`).
     * Supports:
     *  - v2 / v3 object fields with arrays or objects: `recap`, `preview`, `intro`, `credits`, `outro`
     *  - v3 `segments` as either a JSONObject (`{ intro: ..., recap: ... }`) or a JSONArray (`[{ type/kind, start_ms/start_sec, end_ms/end_sec }]`)
     */
    fun parseTheIntroDbJson(jsonText: String, durationSec: Double): List<SkipSegment> {
        val root = try {
            JSONObject(jsonText)
        } catch (_: Throwable) {
            return emptyList()
        }
        val byKind = LinkedHashMap<SkipKind, SkipSegment>()

        fun tryAddFromContainer(container: JSONObject) {
            val mappings = listOf(
                "recap" to SkipKind.RECAP,
                "preview" to SkipKind.PREVIEW,
                "intro" to SkipKind.INTRO,
                "credits" to SkipKind.CREDITS,
                "outro" to SkipKind.CREDITS,
            )
            for ((field, kind) in mappings) {
                if (byKind.containsKey(kind)) continue
                val arr = container.optJSONArray(field)
                val obj = if (arr != null && arr.length() > 0) arr.optJSONObject(0) else container.optJSONObject(field)
                if (obj == null) continue
                val (startSec, endSec) = extractStartEndSec(obj) ?: continue
                val seg = SkipSegment(kind = kind, startSec = startSec, endSec = endSec, source = "theintrodb")
                if (isValidSegment(seg, durationSec)) byKind[kind] = seg
            }
        }

        // Check nested `segments` array/object first (v3 style)
        root.optJSONArray("segments")?.let { segArr ->
            for (i in 0 until segArr.length()) {
                val obj = segArr.optJSONObject(i) ?: continue
                val kind = mapSegmentKind(obj.optString("type", "").ifBlank { obj.optString("kind", "") }) ?: continue
                if (byKind.containsKey(kind)) continue
                val (startSec, endSec) = extractStartEndSec(obj) ?: continue
                val seg = SkipSegment(kind = kind, startSec = startSec, endSec = endSec, source = "theintrodb")
                if (isValidSegment(seg, durationSec)) byKind[kind] = seg
            }
        }
        root.optJSONObject("segments")?.let { tryAddFromContainer(it) }
        tryAddFromContainer(root)
        return byKind.values.toList()
    }

    /**
     * Pure parser for IntroDB JSON (`https://api.introdb.app/segments?...`).
     */
    fun parseIntroDbJson(jsonText: String, durationSec: Double): List<SkipSegment> {
        val root = try {
            JSONObject(jsonText)
        } catch (_: Throwable) {
            return emptyList()
        }
        val mappings = listOf(
            "recap" to SkipKind.RECAP,
            "preview" to SkipKind.PREVIEW,
            "intro" to SkipKind.INTRO,
            "outro" to SkipKind.CREDITS,
        )
        val out = mutableListOf<SkipSegment>()
        for ((field, kind) in mappings) {
            val obj = root.optJSONObject(field) ?: continue
            val (startSec, endSec) = extractStartEndSec(obj) ?: continue
            val seg = SkipSegment(
                kind = kind,
                startSec = startSec,
                endSec = endSec,
                source = "introdb",
            )
            if (isValidSegment(seg, durationSec)) out.add(seg)
        }
        return out
    }

    /**
     * Pure parser for SkipDB (ODbL 1.0) JSON (`https://api.skipdb.tv/api/segments?...`).
     * Supports nested `segments` object as well as top-level fields, skipping `"out-of-range"` matches.
     */
    fun parseSkipDbJson(jsonText: String, durationSec: Double): List<SkipSegment> {
        val root = try {
            JSONObject(jsonText)
        } catch (_: Throwable) {
            return emptyList()
        }
        val container = root.optJSONObject("segments") ?: root
        val mappings = listOf(
            "recap" to SkipKind.RECAP,
            "preview" to SkipKind.PREVIEW,
            "intro" to SkipKind.INTRO,
            "outro" to SkipKind.CREDITS,
            "credits" to SkipKind.CREDITS,
        )
        val byKind = LinkedHashMap<SkipKind, SkipSegment>()
        for ((field, kind) in mappings) {
            if (byKind.containsKey(kind)) continue
            val arr = container.optJSONArray(field)
            val obj = if (arr != null && arr.length() > 0) arr.optJSONObject(0) else container.optJSONObject(field)
            if (obj == null) continue
            val matchStatus = obj.optString("match", "").trim().lowercase(Locale.ROOT)
            if (matchStatus == "out-of-range") continue
            val (startSec, endSec) = extractStartEndSec(obj) ?: continue
            val seg = SkipSegment(kind = kind, startSec = startSec, endSec = endSec, source = "skipdb")
            if (isValidSegment(seg, durationSec)) byKind[kind] = seg
        }
        return byKind.values.toList()
    }

    /**
     * Pure parser for AniSkip v2 JSON (`https://api.aniskip.com/v2/skip-times/<malId>/<ep>?...`).
     */
    fun parseAniSkipJson(jsonText: String, durationSec: Double): List<SkipSegment> {
        val root = try {
            JSONObject(jsonText)
        } catch (_: Throwable) {
            return emptyList()
        }
        if (root.has("found") && !root.optBoolean("found", false)) return emptyList()
        val results = root.optJSONArray("results") ?: return emptyList()
        val byKind = LinkedHashMap<SkipKind, SkipSegment>()
        for (i in 0 until results.length()) {
            val item = results.optJSONObject(i) ?: continue
            val kind = mapSegmentKind(item.optString("skipType", "")) ?: continue
            if (byKind.containsKey(kind)) continue
            val interval = item.optJSONObject("interval") ?: continue
            val (startSec, endSec) = extractStartEndSec(interval) ?: continue
            val seg = SkipSegment(kind = kind, startSec = startSec, endSec = endSec, source = "aniskip")
            if (isValidSegment(seg, durationSec)) byKind[kind] = seg
        }
        return byKind.values.toList()
    }

    /**
     * Pure parser for ARM IMDb -> MyAnimeList mapping (`https://arm.haglund.dev/api/v2/imdb?id=<tt...>`).
     */
    fun parseArmMalIdJson(jsonText: String): Int? {
        val trimmed = jsonText.trim()
        if (trimmed.isEmpty()) return null
        return try {
            if (trimmed.startsWith("[")) {
                val arr = JSONArray(trimmed)
                for (i in 0 until arr.length()) {
                    val id = arr.optJSONObject(i)?.optInt("myanimelist", 0) ?: 0
                    if (id > 0) return id
                }
                null
            } else {
                val id = JSONObject(trimmed).optInt("myanimelist", 0)
                if (id > 0) id else null
            }
        } catch (_: Throwable) {
            null
        }
    }

    /**
     * Pure parser for Jikan v4 anime search (`https://api.jikan.moe/v4/anime?q=<title>&limit=5`).
     */
    fun parseJikanAnimeSearchJson(
        jsonText: String,
        cleanTitle: String,
        wantedYear: Int?,
    ): Int? {
        val normTarget = normalizeTitleMatch(cleanTitle)
        if (normTarget.length < 2) return null
        val root = try {
            JSONObject(jsonText)
        } catch (_: Throwable) {
            return null
        }
        val arr = root.optJSONArray("data") ?: return null
        var bestId: Int? = null
        var bestScore = -1

        for (i in 0 until arr.length()) {
            val item = arr.optJSONObject(i) ?: continue
            val malId = item.optInt("mal_id", 0)
            if (malId <= 0) continue

            val candidateTitles = mutableListOf<String>()
            item.optString("title", "").takeIf { it.isNotBlank() }?.let { candidateTitles.add(it) }
            item.optString("title_english", "").takeIf { it.isNotBlank() }?.let { candidateTitles.add(it) }
            item.optJSONArray("title_synonyms")?.let { syn ->
                for (j in 0 until syn.length()) {
                    syn.optString(j, "").takeIf { it.isNotBlank() }?.let { candidateTitles.add(it) }
                }
            }
            item.optJSONArray("titles")?.let { titlesArr ->
                for (j in 0 until titlesArr.length()) {
                    titlesArr.optJSONObject(j)?.optString("title", "")?.takeIf { it.isNotBlank() }?.let { candidateTitles.add(it) }
                }
            }

            var titleScore = -1
            for (cand in candidateTitles) {
                val normCand = normalizeTitleMatch(cand)
                if (normCand.isEmpty()) continue
                val s = when {
                    normCand == normTarget -> 6
                    normCand.startsWith(normTarget) || normTarget.startsWith(normCand) -> 3
                    else -> -1
                }
                if (s > titleScore) titleScore = s
            }
            if (titleScore < 0) continue

            var score = titleScore
            if (wantedYear != null) {
                val itemYear = item.optInt("year", 0).takeIf { it > 1900 }
                    ?: item.optJSONObject("aired")
                        ?.optJSONObject("prop")
                        ?.optJSONObject("from")
                        ?.optInt("year", 0)
                        ?.takeIf { it > 1900 }
                if (itemYear != null) {
                    val diff = abs(itemYear - wantedYear)
                    score += when {
                        diff == 0 -> 4
                        diff == 1 -> 2
                        diff == 2 -> 0
                        else -> -4
                    }
                }
            }
            if (score > bestScore) {
                bestScore = score
                bestId = malId
            }
        }
        return bestId
    }

    /**
     * Merges remote databases in priority order: TheIntroDB -> IntroDB -> SkipDB -> AniSkip.
     * Each subsequent provider only fills missing segment kinds (e.g. Sweetpea S02E01 recap).
     */
    fun mergeRemoteSegments(
        theIntroDb: List<SkipSegment>,
        introDb: List<SkipSegment>,
        skipDb: List<SkipSegment> = emptyList(),
        aniSkip: List<SkipSegment> = emptyList(),
    ): List<SkipSegment> {
        val byKind = LinkedHashMap<SkipKind, SkipSegment>()
        for (list in listOf(theIntroDb, introDb, skipDb, aniSkip)) {
            for (s in list) {
                if (!byKind.containsKey(s.kind)) byKind[s.kind] = s
            }
        }
        return byKind.values.toList()
    }

    /**
     * Merges segments by priority:
     *  1. Explicit user-defined per-series manual ranges (when set — overrides auto INTRO and/or opening PREVIEW/RECAP)
     *  2. MKV Chapters (exact for the playing file)
     *  3. Open remote databases (TheIntroDB / IntroDB / SkipDB / AniSkip)
     */
    fun mergeSkipSegments(
        mkvSegments: List<SkipSegment>,
        remoteSegments: List<SkipSegment>,
        manualIntro: ManualIntroRange? = null,
        manualPreview: ManualIntroRange? = null,
    ): List<SkipSegment> {
        val byKind = LinkedHashMap<SkipKind, SkipSegment>()
        for (s in remoteSegments) {
            byKind[s.kind] = s
        }
        for (s in mkvSegments) {
            byKind[s.kind] = s
        }
        if (manualIntro != null && manualIntro.isValid()) {
            byKind[SkipKind.INTRO] = SkipSegment(
                kind = SkipKind.INTRO,
                startSec = manualIntro.startSec.toDouble(),
                endSec = manualIntro.endSec.toDouble(),
                source = "manual",
            )
        }
        if (manualPreview != null && manualPreview.isValid()) {
            byKind.remove(SkipKind.RECAP)
            byKind[SkipKind.PREVIEW] = SkipSegment(
                kind = SkipKind.PREVIEW,
                startSec = manualPreview.startSec.toDouble(),
                endSec = manualPreview.endSec.toDouble(),
                source = "manual",
            )
        }
        return byKind.values.toList()
    }

    /**
     * Parses user-typed timestamp (`MM:SS`, `H:MM:SS`, or plain seconds) into non-negative seconds.
     */
    fun parseTimeInputToSec(raw: String): Int? {
        val s = raw.trim()
        if (s.isEmpty()) return null
        val parts = s.split(":")
        return when (parts.size) {
            1 -> parts[0].trim().toIntOrNull()?.takeIf { it >= 0 }
            2 -> {
                val m = parts[0].trim().toIntOrNull() ?: return null
                val sec = parts[1].trim().toIntOrNull() ?: return null
                if (m < 0 || sec < 0 || sec >= 60) null else m * 60 + sec
            }
            3 -> {
                val h = parts[0].trim().toIntOrNull() ?: return null
                val m = parts[1].trim().toIntOrNull() ?: return null
                val sec = parts[2].trim().toIntOrNull() ?: return null
                if (h < 0 || m < 0 || m >= 60 || sec < 0 || sec >= 60) null else h * 3600 + m * 60 + sec
            }
            else -> null
        }
    }

    /**
     * Builds final opening skip windows:
     *  - Respects `skipIntroEnabled` and `skipPreviewEnabled`.
     *  - Sorts by `startSec` and merges adjacent windows when gap <= 8.0 s (`RECAP_INTRO` when intro pairs with recap/preview).
     *  - Filters dynamically by `minDurationSec`.
     */
    fun resolveSkipWindows(
        segments: List<SkipSegment>,
        durationSec: Double,
        skipIntroEnabled: Boolean,
        skipPreviewEnabled: Boolean,
        minDurationSec: Int,
    ): List<SkipWindow> {
        val opening = segments.filter { seg ->
            val endSec = seg.endSec ?: return@filter false
            if (endSec <= seg.startSec) return@filter false
            if (durationSec > 0.0 && seg.startSec >= durationSec * 0.45) return@filter false
            when (seg.kind) {
                SkipKind.INTRO -> skipIntroEnabled
                SkipKind.RECAP, SkipKind.PREVIEW -> skipPreviewEnabled
                SkipKind.CREDITS -> false
            }
        }.sortedBy { it.startSec }

        if (opening.isEmpty()) return emptyList()

        val merged = mutableListOf<SkipWindow>()
        for (seg in opening) {
            val endSec = seg.endSec ?: continue
            val winKind = when (seg.kind) {
                SkipKind.INTRO -> SkipWindowKind.INTRO
                SkipKind.RECAP -> SkipWindowKind.RECAP
                SkipKind.PREVIEW -> SkipWindowKind.PREVIEW
                SkipKind.CREDITS -> continue
            }
            val prev = merged.lastOrNull()
            if (prev != null && seg.startSec - prev.endSec <= ADJACENT_SKIP_GAP_SEC) {
                val combinedKind = if (
                    prev.kind == SkipWindowKind.RECAP_INTRO ||
                    (prev.kind == SkipWindowKind.INTRO && (winKind == SkipWindowKind.RECAP || winKind == SkipWindowKind.PREVIEW)) ||
                    ((prev.kind == SkipWindowKind.RECAP || prev.kind == SkipWindowKind.PREVIEW) && winKind == SkipWindowKind.INTRO)
                ) {
                    SkipWindowKind.RECAP_INTRO
                } else {
                    prev.kind
                }
                merged[merged.lastIndex] = SkipWindow(
                    kind = combinedKind,
                    startSec = prev.startSec,
                    endSec = max(prev.endSec, endSec),
                )
            } else {
                merged.add(SkipWindow(winKind, seg.startSec, endSec))
            }
        }

        val minLen = minDurationSec.coerceAtLeast(1).toDouble()
        return merged.filter { (it.endSec - it.startSec) >= minLen }
    }

    /**
     * Disables preview/recap auto-skip for Season 1 Episode 1 (no "Previously on..." exists in the very first episode).
     */
    fun resolveEffectivePreviewEnabled(
        skipPreviewEnabled: Boolean,
        season: Int,
        episode: Int,
    ): Boolean {
        if (!skipPreviewEnabled) return false
        if (episode == 1 && season <= 1) return false
        return true
    }

    /**
     * Computes opening skip cancel-button countdown duration.
     * For Episode 1 of Season 2+, multiplies the base countdown by 3 when `seasonPremiere3xEnabled` is true.
     */
    fun resolveOpeningCountdownSec(
        baseCountdownSec: Int,
        season: Int,
        episode: Int,
        seasonPremiere3xEnabled: Boolean,
    ): Int {
        val base = baseCountdownSec.coerceIn(3, 15)
        return if (seasonPremiere3xEnabled && season > 1 && episode == 1) {
            (base * 3).coerceAtMost(60)
        } else {
            base
        }
    }

    /**
     * Determines the timestamp (seconds) when the "Next Episode" card should appear.
     */
    fun resolveCreditsTriggerSec(
        segments: List<SkipSegment>,
        durationSec: Double,
        skipPreviewEnabled: Boolean,
        defaultLeadSec: Double = 35.0,
    ): Double {
        if (durationSec <= 0.0) return Double.MAX_VALUE
        var trigger = (durationSec - defaultLeadSec).coerceAtLeast(durationSec * 0.5)
        for (s in segments) {
            val eligible = s.kind == SkipKind.CREDITS ||
                (skipPreviewEnabled && s.kind == SkipKind.PREVIEW && s.startSec > durationSec * 0.55)
            if (!eligible) continue
            if (s.startSec > durationSec * 0.5 && s.startSec < durationSec - 2.0 && s.startSec < trigger) {
                trigger = s.startSec
            }
        }
        return trigger
    }

    suspend fun resolveImdbIdByTitle(
        httpClient: OkHttpClient,
        rawTitle: String,
        yearHint: Int? = null,
        isSeries: Boolean = false,
    ): String? = withContext(Dispatchers.IO) {
        val (candidates, parsedYear) = extractTitleCandidatesForImdb(rawTitle)
        if (candidates.isEmpty()) return@withContext null
        val wantedYear = yearHint ?: parsedYear
        for (clean in candidates) {
            val cacheKey = "${normalizeTitleMatch(clean)}:${wantedYear ?: 0}:${if (isSeries) "s" else "m"}"
            val cached = synchronized(imdbCache) {
                if (imdbCache.containsKey(cacheKey)) imdbCache[cacheKey] else null
            }
            if (cached != null) {
                if (cached.isNotBlank()) return@withContext cached
                continue
            }

            val encoded = URLEncoder.encode(clean, "UTF-8").replace("+", "%20")
            val url = "https://v3.sg.media-imdb.com/suggestion/x/$encoded.json"
            val body = fetchJsonText(httpClient, url)
            val found = if (body != null) parseImdbSuggestionJson(body, clean, wantedYear, isSeries) else null
            synchronized(imdbCache) {
                imdbCache[cacheKey] = found.orEmpty()
            }
            if (found != null) return@withContext found
        }
        null
    }

    suspend fun resolveMalId(
        httpClient: OkHttpClient,
        imdbId: String?,
        origTitle: String = "",
        title: String = "",
        yearHint: Int? = null,
    ): Int? = withContext(Dispatchers.IO) {
        val normImdb = imdbId?.trim()?.takeIf { isValidImdbId(it) }?.lowercase(Locale.ROOT)
        val (cleanOrig, yrOrig) = if (origTitle.isNotBlank()) cleanTitleForImdbSearch(origTitle) else ("" to null)
        val (cleanMain, yrMain) = if (title.isNotBlank()) cleanTitleForImdbSearch(title) else ("" to null)
        val queryTitle = cleanOrig.ifBlank { cleanMain }
        val wantedYear = yearHint ?: yrOrig ?: yrMain
        val cacheKey = "${normImdb.orEmpty()}:${normalizeTitleMatch(queryTitle)}:${wantedYear ?: 0}"
        synchronized(malIdCache) {
            if (malIdCache.containsKey(cacheKey)) {
                return@withContext malIdCache[cacheKey]?.takeIf { it > 0 }
            }
        }

        var found: Int? = null
        // 1) Exact mapping via ARM when IMDb ID is known
        if (normImdb != null) {
            val armUrl = "https://arm.haglund.dev/api/v2/imdb?id=$normImdb"
            found = fetchJsonText(httpClient, armUrl)?.let { parseArmMalIdJson(it) }
        }
        // 2) Fallback via Jikan v4 search
        if (found == null && queryTitle.length >= 2) {
            val encoded = URLEncoder.encode(queryTitle, "UTF-8").replace("+", "%20")
            val jikanUrl = "https://api.jikan.moe/v4/anime?q=$encoded&limit=5"
            found = fetchJsonText(httpClient, jikanUrl)?.let { parseJikanAnimeSearchJson(it, queryTitle, wantedYear) }
        }
        synchronized(malIdCache) {
            malIdCache[cacheKey] = found ?: 0
        }
        found
    }

    /**
     * Fetches remote skip segments from TheIntroDB (v3 -> v2 fallback), IntroDB, SkipDB (ODbL 1.0),
     * and AniSkip (for anime) **in parallel** and merges them.
     */
    suspend fun fetchRemoteSkipSegments(
        httpClient: OkHttpClient,
        imdbId: String?,
        title: String,
        origTitle: String = "",
        year: Int? = null,
        season: Int = 0,
        episode: Int = 0,
        isSeries: Boolean = false,
        isAnime: Boolean = false,
        durationSec: Double = 0.0,
    ): List<SkipSegment> = coroutineScope {
        val hasEpisode = season > 0 && episode > 0
        val effectiveIsSeries = isSeries || hasEpisode

        var resolvedImdb = imdbId?.trim()?.takeIf { isValidImdbId(it) }
        if (resolvedImdb == null && origTitle.isNotBlank()) {
            resolvedImdb = resolveImdbIdByTitle(httpClient, origTitle, year, effectiveIsSeries)
        }
        if (resolvedImdb == null && title.isNotBlank()) {
            resolvedImdb = resolveImdbIdByTitle(httpClient, title, year, effectiveIsSeries)
        }
        if (resolvedImdb == null && !(isAnime && episode > 0)) return@coroutineScope emptyList()

        val normImdb = resolvedImdb?.lowercase(Locale.ROOT)
        val cacheKey = "${normImdb ?: normalizeTitleMatch(origTitle.ifBlank { title })}:${if (hasEpisode) season else 0}:${if (episode > 0) episode else 0}:${if (isAnime) "a" else "n"}"
        synchronized(remoteCache) {
            remoteCache[cacheKey]?.let { cached ->
                return@coroutineScope cached.filter { isValidSegment(it, durationSec) }
            }
        }

        val tidbDeferred: kotlinx.coroutines.Deferred<List<SkipSegment>>? = if (normImdb != null) {
            val query = if (hasEpisode) "imdb_id=$normImdb&season=$season&episode=$episode" else "imdb_id=$normImdb"
            val v3Url = "https://api.theintrodb.org/v3/media?$query"
            val v2Url = "https://api.theintrodb.org/v2/media?$query"
            async(Dispatchers.IO) {
                val v3 = fetchJsonText(httpClient, v3Url)?.let { parseTheIntroDbJson(it, 0.0) }.orEmpty()
                if (v3.isNotEmpty()) v3
                else fetchJsonText(httpClient, v2Url)?.let { parseTheIntroDbJson(it, 0.0) }.orEmpty()
            }
        } else {
            null
        }

        val idbDeferred: kotlinx.coroutines.Deferred<List<SkipSegment>>? = if (normImdb != null && hasEpisode) {
            val idbUrl = "https://api.introdb.app/segments?imdb_id=$normImdb&season=$season&episode=$episode"
            async(Dispatchers.IO) {
                fetchJsonText(httpClient, idbUrl)?.let { parseIntroDbJson(it, 0.0) } ?: emptyList()
            }
        } else {
            null
        }

        val skipDbDeferred: kotlinx.coroutines.Deferred<List<SkipSegment>>? = if (normImdb != null && hasEpisode) {
            val durPart = if (durationSec > 60.0) "&duration=${durationSec.roundToInt()}" else ""
            val skipDbUrl = "https://api.skipdb.tv/api/segments?imdb_id=$normImdb&season=$season&episode=$episode$durPart"
            async(Dispatchers.IO) {
                fetchJsonText(httpClient, skipDbUrl)?.let { parseSkipDbJson(it, 0.0) } ?: emptyList()
            }
        } else {
            null
        }

        val aniSkipDeferred: kotlinx.coroutines.Deferred<List<SkipSegment>>? = if (isAnime && episode > 0) {
            async(Dispatchers.IO) {
                val malId = resolveMalId(httpClient, normImdb, origTitle, title, year) ?: return@async emptyList()
                val epLenPart = if (durationSec > 60.0) "&episodeLength=${durationSec.roundToInt()}" else ""
                val aniUrl = "https://api.aniskip.com/v2/skip-times/$malId/$episode?types=op&types=ed&types=recap$epLenPart"
                fetchJsonText(httpClient, aniUrl)?.let { parseAniSkipJson(it, 0.0) } ?: emptyList()
            }
        } else {
            null
        }

        val tidbList = tidbDeferred?.await() ?: emptyList()
        val idbList = idbDeferred?.await() ?: emptyList()
        val skipDbList = skipDbDeferred?.await() ?: emptyList()
        val aniSkipList = aniSkipDeferred?.await() ?: emptyList()
        val merged = mergeRemoteSegments(tidbList, idbList, skipDbList, aniSkipList)

        synchronized(remoteCache) {
            remoteCache[cacheKey] = merged
        }
        merged.filter { isValidSegment(it, durationSec) }
    }

    private fun fetchJsonText(httpClient: OkHttpClient, url: String): String? {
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
                .header("User-Agent", "sergPlayer/1.0 (Android TV)")
                .build()
            client.newCall(req).execute().use { resp ->
                if (!resp.isSuccessful) return null
                val body = resp.body ?: return null
                val stream = body.byteStream()
                val baos = ByteArrayOutputStream()
                val buf = ByteArray(8192)
                var total = 0
                while (true) {
                    val n = stream.read(buf)
                    if (n <= 0) break
                    total += n
                    if (total > MAX_JSON_BYTES) return null
                    baos.write(buf, 0, n)
                }
                baos.toString("UTF-8").takeIf { it.isNotBlank() }
            }
        } catch (_: Throwable) {
            null
        }
    }
}

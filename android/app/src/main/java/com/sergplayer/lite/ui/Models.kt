package com.sergplayer.lite.ui

import org.json.JSONArray
import org.json.JSONObject
import java.net.URLEncoder
import java.util.Locale

data class UiActorProfile(
    val name: String,
    val photo: String,
    val slug: String,
)

data class UiMediaItem(
    val id: String,
    val name: String,
    val url: String,
    val kind: String,
    val group: String,
    val logo: String,
    val description: String,
    val descriptionHtml: String,
    val size: String,
    val seeds: Int,
    val leeches: Int,
    val year: String,
    val quality: String,
    val kpId: String,
    val imdbId: String,
    val tvgId: String,
    val sourceId: String,
    val sourceName: String,
    val directPlay: Boolean?,
    val forceList: Boolean,
    val keepInList: Boolean,
    val standalone: Boolean,
    val isFavorite: Boolean,
    val keepTorrentMeta: Boolean,
    val tag: String,
    val origTitle: String,
    val rating: String,
    val ratingImdb: String,
    val badge: String,
    val country: String,
    val genres: String,
    val durationMin: Int,
    val translation: String,
    val actors: List<String>,
    val actorProfiles: List<UiActorProfile>,
    val directors: List<String>,
    val detailUrl: String,
    val parserId: String,
    val searchOn: String = "",
    val number: Int = 0,
    val cardUrl: String = "",
    val headersJson: String,
    val subtitlesJson: String,
    val raw: JSONObject,
) {
    val displayTitle: String
        get() = if (tag.isNotEmpty() && !name.contains(tag)) "$name $tag" else name

    val cleanTitle: String
        get() = name.replace(Regex("""\s*\[[^\]]+]\s*$"""), "").trim().ifBlank { name }

    companion object {
        private fun optStringList(o: JSONObject, key: String): List<String> {
            val arr = o.optJSONArray(key) ?: return emptyList()
            val out = mutableListOf<String>()
            for (i in 0 until arr.length()) {
                val s = arr.optString(i, "").trim()
                if (s.isNotEmpty()) out.add(s)
            }
            return out
        }

        private fun optActorProfiles(o: JSONObject): List<UiActorProfile> {
            val arr = o.optJSONArray("actorProfiles") ?: return emptyList()
            val out = mutableListOf<UiActorProfile>()
            for (i in 0 until arr.length()) {
                val p = arr.optJSONObject(i) ?: continue
                val name = p.optString("name", "").trim()
                if (name.isEmpty()) continue
                out.add(
                    UiActorProfile(
                        name = name,
                        photo = p.optString("photo", "").trim(),
                        slug = p.optString("slug", "").trim(),
                    )
                )
            }
            return out
        }

        fun fromJson(o: JSONObject): UiMediaItem = UiMediaItem(
            id = o.optString("id", ""),
            name = o.optString("name", "").ifBlank { o.optString("title", "") },
            url = o.optString("url", ""),
            kind = o.optString("kind", "movie"),
            group = o.optString("group", ""),
            logo = o.optString("logo", "").ifBlank { o.optString("poster", "") },
            description = o.optString("description", ""),
            descriptionHtml = o.optString("descriptionHtml", ""),
            size = o.optString("size", ""),
            seeds = o.optInt("seeds", -1),
            leeches = o.optInt("leeches", -1),
            year = o.optString("year", ""),
            quality = o.optString("quality", ""),
            kpId = o.optString("kpId", ""),
            imdbId = o.optString("imdbId", ""),
            tvgId = o.optString("tvgId", ""),
            sourceId = o.optString("sourceId", ""),
            sourceName = o.optString("sourceName", ""),
            directPlay = if (o.has("directPlay") && !o.isNull("directPlay")) o.optBoolean("directPlay") else null,
            forceList = o.optBoolean("forceList", false),
            keepInList = o.optBoolean("keepInList", false),
            standalone = o.optBoolean("standalone", false),
            isFavorite = o.optBoolean("isFavorite", false),
            keepTorrentMeta = o.optBoolean("keepTorrentMeta", false),
            tag = o.optString("tag", ""),
            origTitle = o.optString("origTitle", ""),
            rating = o.optString("rating", ""),
            ratingImdb = o.optString("ratingImdb", ""),
            badge = o.optString("badge", ""),
            country = o.optString("country", ""),
            genres = o.optString("genres", ""),
            durationMin = o.optInt("durationMin", 0).let { dm ->
                if (dm in 1..10_000) dm else o.optInt("duration", 0).takeIf { it in 1..10_000 } ?: 0
            },
            translation = o.optString("translation", ""),
            actors = optStringList(o, "actors"),
            actorProfiles = optActorProfiles(o),
            directors = optStringList(o, "directors"),
            detailUrl = o.optString("detailUrl", ""),
            parserId = o.optString("parserId", ""),
            searchOn = o.optString("searchOn", ""),
            number = o.optInt("number", 0),
            cardUrl = o.optString("cardUrl", ""),
            headersJson = o.optJSONObject("headers")?.toString() ?: "{}",
            subtitlesJson = o.optJSONArray("subtitles")?.toString() ?: "[]",
            raw = o,
        )

        fun listFromJson(arr: JSONArray): List<UiMediaItem> {
            val out = ArrayList<UiMediaItem>(arr.length())
            for (i in 0 until arr.length()) {
                arr.optJSONObject(i)?.let { out.add(fromJson(it)) }
            }
            return out
        }

        fun fromVitrineItem(feedId: String, o: JSONObject, kpPrefix: String = "KP"): UiMediaItem {
            val id = o.optString("id", "")
            val title = o.optString("title", "")
            val rawBadge = o.optString("badge", "")
            val encodedFeed = URLEncoder.encode(feedId, "UTF-8")
            val encodedId = URLEncoder.encode(id, "UTF-8")
            val itemUrl = "novinki://item/$encodedFeed/$encodedId"
            val ratingKp = o.optDouble("ratingKp", 0.0)
            val ratingImdbVal = o.optDouble("ratingImdb", 0.0)
            val ratingStr = if (ratingKp > 0) String.format(Locale.US, "%s %.1f", kpPrefix, ratingKp)
            else if (ratingImdbVal > 0) String.format(Locale.US, "IMDb %.1f", ratingImdbVal)
            else ""
            val imdbChip = if (ratingKp > 0 && ratingImdbVal > 0) String.format(Locale.US, "IMDb %.1f", ratingImdbVal) else ""

            // Decode k-token low-quality mark (matches webOS Home.tsx::inferLowQualityFromCatalogItem)
            val inferredQ = inferQualityFromVitrine(o)
            val quality = o.optString("quality", "").ifBlank { inferredQ }
            val badge = stripLowQualityFromBadge(rawBadge)

            val rawCopy = JSONObject(o.toString()).apply {
                put("catalogKind", o.optString("kind", ""))
                put("id", "novinki:$id")
                put("name", if (badge.isNotEmpty()) "$title [$badge]" else title)
                put("url", itemUrl)
                put("kind", "page")
                put("logo", o.optString("poster", ""))
                put("rating", ratingStr)
                put("quality", quality)
                put("badge", badge)
                put("cardUrl", itemUrl)
                if (imdbChip.isNotEmpty()) put("ratingImdb", imdbChip)
            }
            return fromJson(rawCopy)
        }
    }
}

private val VITRINE_LOW_Q_RE = Regex("""\b(CAMRip|CAM|TeleSync|TS|TC|SCR|DVDSCR|Workprint|Экранка)\b""", RegexOption.IGNORE_CASE)

fun inferQualityFromVitrine(o: JSONObject): String {
    val q = o.optString("quality", "")
    if (q.isNotEmpty()) return q
    val badge = o.optString("badge", "")
    VITRINE_LOW_Q_RE.find(badge)?.let { return it.groupValues[1].uppercase(Locale.US) }
    val kToken = o.optString("k", "")
    if (kToken.isNotEmpty()) {
        try {
            val decoded = String(android.util.Base64.decode(kToken, android.util.Base64.DEFAULT), Charsets.UTF_8)
            VITRINE_LOW_Q_RE.find(decoded)?.let { return it.groupValues[1].uppercase(Locale.US) }
        } catch (_: Throwable) {}
    }
    return ""
}

fun isLowQualityRelease(item: UiMediaItem): Boolean =
    VITRINE_LOW_Q_RE.containsMatchIn(item.quality) || VITRINE_LOW_Q_RE.containsMatchIn(item.badge)

fun stripLowQualityFromBadge(badge: String): String =
    badge.replace(VITRINE_LOW_Q_RE, "").replace(Regex("""[\s·/|,-]+$"""), "").replace(Regex("""^[\s·/|,-]+"""), "").trim()

fun favoriteNameKey(raw: String): String {
    var s = raw.trim().lowercase(Locale.getDefault()).replace('ё', 'е')
    if (s.isEmpty()) return ""
    val slashIdx = s.indexOf(" / ")
    if (slashIdx >= 3) s = s.substring(0, slashIdx).trim()
    val sb = StringBuilder(s.length)
    var pDepth = 0
    var bDepth = 0
    for (ch in s) {
        when (ch) {
            '(' -> pDepth++
            ')' -> pDepth = (pDepth - 1).coerceAtLeast(0)
            '[' -> bDepth++
            ']' -> bDepth = (bDepth - 1).coerceAtLeast(0)
            else -> if (pDepth == 0 && bDepth == 0) sb.append(ch)
        }
    }
    val words = sb.toString().split(Regex("""[^\p{L}\p{N}]+""")).filter { it.isNotEmpty() }.toMutableList()
    val noise = setOf("1080p", "720p", "2160p", "4k", "uhd", "hdr", "web", "dl", "webdl", "webrip", "bdrip", "hdrip", "dvdrip", "ts", "cam", "camrip", "telesync", "tvrip", "торрент", "live", "hd", "fullhd", "сезон", "серии", "серия")
    while (words.isNotEmpty()) {
        val last = words.last()
        val isYear = last.length == 4 && last.all { it.isDigit() } && (last.startsWith("19") || last.startsWith("20"))
        if (isYear || noise.contains(last)) words.removeAt(words.lastIndex) else break
    }
    val out = words.joinToString(" ")
    return if (out.length < 2) "" else out
}

private val VIDEO_EXT_RE = Regex("""\.(?:mkv|mp4|avi|mov|wmv|flv|webm|m4v|ts|m2ts|mpg|mpeg)$""", RegexOption.IGNORE_CASE)
private val EP_SUFFIX_RE = Regex(
    """(?i)(?:[\s._\-|/]+(?:S\d{1,2}[\s._\-]*E\d{1,4}|\d{1,2}\s*[xх]\s*\d{1,4}|\d{1,2}\s*(?:сезон|season)|(?:сезон|season)\s*\d{1,2}|(?:серия|серии|эпизод|выпуск|ep|episode)\s*\.?\s*\d{1,4}|\d{1,4}\s*(?:серия|серии|эпизод)|E\d{2,4}\b).*)$"""
)
private val EP_TAG_EXTRACT_RE = Regex(
    """(?i)\bS(\d{1,2})[\s._\-]*E(\d{1,4})\b|\b(\d{1,2})\s*[xх]\s*(\d{1,4})\b|(?:серия|эпизод|episode)\s*\.?\s*(\d{1,4})|\b(\d{1,4})\s*(?:серия|серии)\b"""
)
private val GENERIC_WATCH_TITLE_RE = Regex("""(?i)^(?:смотреть|watch|play|video|stream|file|файл|торрент|torrent|серия\s*\d*|эпизод\s*\d*|сезон\s*\d*|\d+)$""")
private val RELEASE_YEAR_TAIL_RE = Regex("""[\s._(\[-]+(?:19[5-9]\d|20[0-3]\d)(?:[\s._)\]-]+.*|$)""")
private val RELEASE_TECH_TAIL_RE = Regex(
    """(?i)(?:^|[\s._(\[-])(?:2160p|1080p|1080i|720p|576p|480p|4k|uhd|fhd|web[\s._-]?dl|web[\s._-]?rip|bd[\s._-]?rip|bd[\s._-]?remux|blu[\s._-]?ray|hdtv|remux|hdr10\+?|hdr|dv|dovi|dolby[\s._-]?vision|hevc|h[\s._-]?264|h[\s._-]?265|x264|x265|av1|ddp?[\s._-]?5[\s._-]?1|dd5[\s._-]?1|ac3|aac|dts|atmos|truehd|nf|amzn|atvp|hmax|dsnp|rus|eng|sub|dub|multi)\b.*$"""
)

/** Cleans raw torrent/file release names (e.g. `Mission.Cross.2.2026.1080p.WEB-DL.mkv`) for UI display. */
fun cleanReleaseTitle(raw: String): String {
    var s = raw.trim()
        .replace(VIDEO_EXT_RE, "")
        .replace(Regex("""^\s*(?:\[[^\]]*\]\s*)+"""), "")
    val slashIdx = s.indexOf(" / ")
    if (slashIdx >= 2) s = s.substring(0, slashIdx)
    s = s.replace(EP_SUFFIX_RE, "")
    s = s.replace(RELEASE_TECH_TAIL_RE, "")
    s = s.replace(RELEASE_YEAR_TAIL_RE, "")
    s = s.replace('.', ' ').replace('_', ' ').replace(Regex("""\s+"""), " ").trim(' ', '-', '·', '|', '/')
    return s.ifBlank { raw.trim().replace(VIDEO_EXT_RE, "").trim() }
}

/** Strips file extensions, bracket tags, and episode suffixes (`S01E02`, `2 сезон 5 серия`) to obtain a clean series title. */
fun stripEpisodeSuffix(raw: String): String {
    var s = raw.trim()
        .replace(VIDEO_EXT_RE, "")
        .replace(Regex("""^\s*(?:\[[^\]]*\]\s*)+"""), "")
    val slashIdx = s.indexOf(" / ")
    if (slashIdx >= 3) s = s.substring(0, slashIdx)
    s = s.replace(EP_SUFFIX_RE, "")
    s = s.replace(Regex("""\s*[\(\[]\s*(?:19|20)\d{2}(?:\s*[-–]\s*(?:19|20)\d{2})?\s*[\)\]]\s*$"""), "")
    s = s.replace('.', ' ').replace('_', ' ').replace(Regex("""\s+"""), " ").trim(' ', '-', '·', '|', '/')
    return s
}

fun extractEpisodeTag(raw: String): String {
    val m = EP_TAG_EXTRACT_RE.find(raw) ?: return ""
    val s1 = m.groupValues[1]
    val e1 = m.groupValues[2]
    if (s1.isNotEmpty() && e1.isNotEmpty()) {
        return "S${s1.padStart(2, '0')}E${e1.padStart(2, '0')}"
    }
    val s2 = m.groupValues[3]
    val e2 = m.groupValues[4]
    if (s2.isNotEmpty() && e2.isNotEmpty()) {
        return "S${s2.padStart(2, '0')}E${e2.padStart(2, '0')}"
    }
    val e3 = m.groupValues[5].ifBlank { m.groupValues[6] }
    return if (e3.isNotEmpty()) "E${e3.padStart(2, '0')}" else ""
}

fun normalizeSeriesKey(raw: String): String {
    val stripped = stripEpisodeSuffix(raw)
    if (stripped.isEmpty() || GENERIC_WATCH_TITLE_RE.matches(stripped)) return ""
    val key = favoriteNameKey(stripped)
    return if (key.isEmpty() || GENERIC_WATCH_TITLE_RE.matches(key)) "" else key
}

data class GroupedWatchedResult(
    val items: List<UiMediaItem>,
    val progressByKey: Map<String, Float>,
)

/**
 * Groups watch history (`history.list`) so multiple episodes of the same series
 * collapse into ONE card (matching webOS `history.ts::watchedShowcaseEntries`).
 * Preserves the most recently watched episode, best poster/cardUrl/pageUrl/torrentUrl,
 * and stores all member history keys in `raw._groupKeys` for clean deletion.
 */
fun groupWatchedHistory(histArr: JSONArray, skipShort: Boolean = false): GroupedWatchedResult {
    class GroupAcc(
        val firstObj: JSONObject,
        var bestCardUrl: String,
        var bestPageUrl: String,
        var bestTorrentUrl: String,
        var bestLogo: String,
        var bestSeriesTitle: String,
        var lastEpTag: String,
        var bestFrac: Float,
        val memberKeys: MutableList<String>,
        var episodeCount: Int,
    )

    val groups = mutableListOf<GroupAcc>()
    val byGroupKey = HashMap<String, GroupAcc>()
    val byTitleKey = HashMap<String, GroupAcc>()
    val progMap = mutableMapOf<String, Float>()

    fun canonicalCardId(cardUrl: String): String {
        if (!cardUrl.startsWith("novinki://item/", ignoreCase = true)) return cardUrl.lowercase(Locale.US)
        val tail = cardUrl.substringAfterLast('/').substringBefore('?')
        return try {
            java.net.URLDecoder.decode(tail, "UTF-8").lowercase(Locale.US)
        } catch (_: Throwable) {
            tail.lowercase(Locale.US)
        }
    }

    for (i in 0 until histArr.length()) {
        val rec = histArr.optJSONObject(i) ?: continue
        val pos = rec.optLong("positionMs", 0L)
        val dur = rec.optLong("durationMs", 0L)
        if (skipShort && pos <= 5_000L && dur > 0L) continue
        val srcObj = rec.optJSONObject("item") ?: continue
        val itObj = JSONObject(srcObj.toString())

        val recKey = rec.optString("key", "").ifBlank { itObj.optString("id", "").ifBlank { itObj.optString("url", "") } }
        val cUrl = rec.optString("cardUrl", "").ifBlank { itObj.optString("cardUrl", "") }
        val pUrl = rec.optString("pageUrl", "").ifBlank { itObj.optString("pageUrl", "") }
        val tUrl = rec.optString("torrentUrl", "").ifBlank { itObj.optString("torrentUrl", "") }
        val rawName = itObj.optString("name", "").ifBlank { itObj.optString("title", "") }
        val sTitle = itObj.optString("seriesTitle", "").trim().takeIf { it.isNotEmpty() && !GENERIC_WATCH_TITLE_RE.matches(it) }.orEmpty()
        val cardId = itObj.optString("cardId", "").trim()
        val logo = itObj.optString("logo", "").ifBlank { itObj.optString("poster", "") }
        val epTag = extractEpisodeTag(rawName)

        val frac = if (dur > 0L && pos > 0L) (pos.toFloat() / dur.toFloat()).coerceIn(0f, 1f)
        else if (pos > 15_000L) 0.15f else 0f

        if (frac > 0f) {
            if (recKey.isNotEmpty()) progMap[recKey] = maxOf(progMap[recKey] ?: 0f, frac)
            val id = itObj.optString("id", "")
            val url = itObj.optString("url", "")
            if (id.isNotEmpty()) progMap[id] = maxOf(progMap[id] ?: 0f, frac)
            if (url.isNotEmpty()) progMap[url] = maxOf(progMap[url] ?: 0f, frac)
            if (cUrl.isNotEmpty()) progMap[cUrl] = maxOf(progMap[cUrl] ?: 0f, frac)
            val nk = favoriteNameKey(rawName)
            if (nk.isNotEmpty()) progMap["name:$nk"] = maxOf(progMap["name:$nk"] ?: 0f, frac)
            val sk = normalizeSeriesKey(sTitle.ifBlank { rawName })
            if (sk.isNotEmpty()) progMap["name:$sk"] = maxOf(progMap["name:$sk"] ?: 0f, frac)
        }

        val btihSource = try {
            java.net.URLDecoder.decode(tUrl.ifBlank { itObj.optString("url", "") }, "UTF-8")
        } catch (_: Throwable) {
            tUrl.ifBlank { itObj.optString("url", "") }
        }
        val btih = BTIH_RE.find(btihSource)?.groupValues?.getOrNull(1)?.lowercase(Locale.US).orEmpty()
        val titleKey = normalizeSeriesKey(sTitle.ifBlank { rawName })

        val primaryKeys = buildList {
            if (cUrl.isNotEmpty()) add("card:${canonicalCardId(cUrl)}")
            if (cardId.isNotEmpty()) add("card:${cardId.removePrefix("novinki:").lowercase(Locale.US)}")
            if (pUrl.isNotEmpty() && !pUrl.startsWith("local://") && !pUrl.startsWith("torrent://")) {
                add("page:${pUrl.lowercase(Locale.US)}")
            }
            if (btih.isNotEmpty()) add("btih:$btih")
        }

        var existing: GroupAcc? = null
        for (pk in primaryKeys) {
            existing = byGroupKey[pk]
            if (existing != null) break
        }
        if (existing == null && titleKey.isNotEmpty()) {
            existing = byTitleKey[titleKey]
        }

        if (existing != null) {
            if (recKey.isNotEmpty() && !existing.memberKeys.contains(recKey)) {
                existing.memberKeys.add(recKey)
            }
            existing.episodeCount++
            if (existing.bestCardUrl.isEmpty() && cUrl.isNotEmpty()) existing.bestCardUrl = cUrl
            if (existing.bestPageUrl.isEmpty() && pUrl.isNotEmpty()) existing.bestPageUrl = pUrl
            if (existing.bestTorrentUrl.isEmpty() && tUrl.isNotEmpty()) existing.bestTorrentUrl = tUrl
            if (existing.bestLogo.isEmpty() && logo.isNotEmpty()) existing.bestLogo = logo
            if (existing.bestSeriesTitle.isEmpty() && sTitle.isNotEmpty()) existing.bestSeriesTitle = sTitle
            if (existing.lastEpTag.isEmpty() && epTag.isNotEmpty()) existing.lastEpTag = epTag
            for (pk in primaryKeys) byGroupKey.putIfAbsent(pk, existing)
            if (titleKey.isNotEmpty()) byTitleKey.putIfAbsent(titleKey, existing)
        } else {
            val acc = GroupAcc(
                firstObj = itObj,
                bestCardUrl = cUrl,
                bestPageUrl = pUrl,
                bestTorrentUrl = tUrl,
                bestLogo = logo,
                bestSeriesTitle = sTitle,
                lastEpTag = epTag,
                bestFrac = frac,
                memberKeys = if (recKey.isNotEmpty()) mutableListOf(recKey) else mutableListOf(),
                episodeCount = 1,
            )
            groups.add(acc)
            for (pk in primaryKeys) byGroupKey[pk] = acc
            if (titleKey.isNotEmpty()) byTitleKey[titleKey] = acc
        }
    }

    val outItems = ArrayList<UiMediaItem>(groups.size)
    for (g in groups) {
        val obj = g.firstObj
        val origName = obj.optString("name", "").ifBlank { obj.optString("title", "") }
        val isSeriesCard = g.episodeCount > 1 || g.bestSeriesTitle.isNotEmpty() || g.lastEpTag.isNotEmpty()
        val displayTitle = if (isSeriesCard) {
            g.bestSeriesTitle.ifBlank { cleanReleaseTitle(origName) }.ifBlank { stripEpisodeSuffix(origName) }.ifBlank { origName }
        } else {
            cleanReleaseTitle(origName).ifBlank { origName }
        }
        obj.put("name", displayTitle)
        if (g.bestLogo.isNotEmpty()) obj.put("logo", g.bestLogo)
        if (g.bestCardUrl.isNotEmpty()) obj.put("cardUrl", g.bestCardUrl)
        if (g.bestPageUrl.isNotEmpty()) obj.put("pageUrl", g.bestPageUrl)
        if (g.bestTorrentUrl.isNotEmpty()) obj.put("torrentUrl", g.bestTorrentUrl)
        if (g.lastEpTag.isNotEmpty() && obj.optString("badge", "").isEmpty()) {
            obj.put("badge", g.lastEpTag)
        }
        if (g.memberKeys.isNotEmpty()) {
            obj.put("_groupKeys", JSONArray(g.memberKeys))
        }
        val ui = UiMediaItem.fromJson(obj)
        if (g.bestFrac > 0f) {
            if (ui.id.isNotEmpty()) progMap[ui.id] = maxOf(progMap[ui.id] ?: 0f, g.bestFrac)
            if (ui.url.isNotEmpty()) progMap[ui.url] = maxOf(progMap[ui.url] ?: 0f, g.bestFrac)
            val nk = favoriteNameKey(ui.cleanTitle)
            if (nk.isNotEmpty()) progMap["name:$nk"] = maxOf(progMap["name:$nk"] ?: 0f, g.bestFrac)
        }
        outItems.add(ui)
    }
    return GroupedWatchedResult(outItems, progMap)
}

data class UiHomeRow(
    val id: String,
    val title: String,
    val items: List<UiMediaItem>,
    val total: Int = items.size,
    val progressByKey: Map<String, Float> = emptyMap(),
)

data class UiCardContext(
    val meta: UiMediaItem,
    val missingResources: List<String>,
    val missingLabels: Map<String, String>,
    val canSearchMore: Boolean,
    val query: JSONObject,
) {
    companion object {
        fun fromJson(o: JSONObject?): UiCardContext? {
            if (o == null) return null
            val metaObj = o.optJSONObject("meta") ?: return null
            val missingArr = o.optJSONArray("missingResources") ?: JSONArray()
            val missing = mutableListOf<String>()
            for (i in 0 until missingArr.length()) {
                val c = missingArr.optString(i, "").trim().lowercase(Locale.US)
                if (c.isNotEmpty()) missing.add(c)
            }
            val labels = mutableMapOf<String, String>()
            val lblObj = o.optJSONObject("missingLabels")
            if (lblObj != null) {
                val it = lblObj.keys()
                while (it.hasNext()) {
                    val k = it.next()
                    labels[k.lowercase(Locale.US)] = lblObj.optString(k, k)
                }
            }
            val query = o.optJSONObject("query") ?: JSONObject()
            return UiCardContext(
                meta = UiMediaItem.fromJson(metaObj),
                missingResources = missing,
                missingLabels = labels,
                canSearchMore = o.optBoolean("canSearchMore", false),
                query = query,
            )
        }
    }
}

data class UiReleaseInfo(
    val totalCount: Int,
    val sourceGroup: String,
    val quality: String,
    val size: String,
    val seeds: Int,
    val leeches: Int,
    val translation: String,
)

data class UiCardOrigin(
    val cardUrl: String,
    val cardId: String,
    val seriesTitle: String,
    val poster: String,
    val kpId: String,
    val kind: String,
    val imdbId: String = "",
    val origTitle: String = "",
    val year: String = "",
)

private val BTIH_RE = Regex("""btih(?::|%3a)([a-z0-9]{32,40})""", RegexOption.IGNORE_CASE)

fun itemDedupeKey(item: UiMediaItem): String {
    val rawU = item.url.trim()
    val decoded = try { java.net.URLDecoder.decode(rawU, "UTF-8") } catch (_: Throwable) { rawU }
    val m = BTIH_RE.find(decoded)
    if (m != null) return "btih:${m.groupValues[1].lowercase(Locale.US)}"
    return "url:${rawU.lowercase(Locale.US)}"
}

private val DATE_DMY_RE = Regex("""\b(\d{2})\.(\d{2})\.(\d{4})\b""")

fun dateSortKey(s: String): Long? {
    val m = DATE_DMY_RE.find(s) ?: return null
    val d = m.groupValues[1].toLongOrNull() ?: return null
    val mo = m.groupValues[2].toLongOrNull() ?: return null
    val y = m.groupValues[3].toLongOrNull() ?: return null
    return y * 10000L + mo * 100L + d
}

/**
 * Strictly transitive natural string comparator (safe for Java TimSort on lists of any size).
 * Never mixes partial date keys into pairwise comparison.
 */
fun naturalCompare(a: String, b: String): Int {
    var ia = 0
    var ib = 0
    val la = a.length
    val lb = b.length
    while (ia < la && ib < lb) {
        val ca = a[ia]
        val cb = b[ib]
        if (ca.isDigit() && cb.isDigit()) {
            var ea = ia
            while (ea < la && a[ea].isDigit()) ea++
            var eb = ib
            while (eb < lb && b[eb].isDigit()) eb++
            val sa = a.substring(ia, ea).trimStart('0')
            val sb = b.substring(ib, eb).trimStart('0')
            if (sa.length != sb.length) return sa.length - sb.length
            val cmp = sa.compareTo(sb)
            if (cmp != 0) return cmp
            val lenCmp = (ea - ia) - (eb - ib)
            if (lenCmp != 0) return lenCmp
            ia = ea
            ib = eb
        } else {
            val cmp = ca.lowercaseChar().compareTo(cb.lowercaseChar())
            if (cmp != 0) return cmp
            ia++
            ib++
        }
    }
    return (la - ia) - (lb - ib)
}

/**
 * Strictly transitive natural sort for episode/file/channel lists.
 * Uses list-level date sorting only when ALL items carry DD.MM.YYYY dates, and
 * total-order `(hasNumber, number, naturalCompare)` otherwise.
 */
fun sortItemsNaturally(items: List<UiMediaItem>, ascending: Boolean = true): List<UiMediaItem> {
    if (items.size <= 1) return items
    val allDated = items.all { dateSortKey(it.name) != null }
    val sorted = if (allDated) {
        items.sortedWith { a, b ->
            val da = dateSortKey(a.name) ?: 0L
            val db = dateSortKey(b.name) ?: 0L
            val dc = da.compareTo(db)
            if (dc != 0) dc else naturalCompare(a.name, b.name)
        }
    } else {
        items.sortedWith { a, b ->
            val ha = if (a.number > 0) 0 else 1
            val hb = if (b.number > 0) 0 else 1
            if (ha != hb) ha - hb
            else if (a.number != b.number) a.number.compareTo(b.number)
            else naturalCompare(a.name, b.name)
        }
    }
    return if (ascending) sorted else sorted.reversed()
}

/**
 * Strips heavy unused fields (`description`, `descriptionHtml`, `actors`, `actorProfiles`, `k`)
 * when serializing media items into playback queues to avoid RAM spikes and Binder limits.
 */
fun compactItemRawForQueue(raw: JSONObject): JSONObject {
    val copy = JSONObject(raw.toString())
    copy.remove("description")
    copy.remove("descriptionHtml")
    copy.remove("actors")
    copy.remove("actorProfiles")
    copy.remove("directors")
    copy.remove("k")
    return copy
}

data class UiSortOption(val value: String, val label: String) {
    companion object {
        fun listFromJson(arr: JSONArray?): List<UiSortOption> {
            if (arr == null) return emptyList()
            val out = ArrayList<UiSortOption>(arr.length())
            for (i in 0 until arr.length()) {
                val o = arr.optJSONObject(i) ?: continue
                val v = o.optString("value", "")
                val l = o.optString("label", v)
                if (v.isNotEmpty() || l.isNotEmpty()) out.add(UiSortOption(v, l))
            }
            return out
        }
    }
}

data class UiPortalControl(
    val id: String,
    val type: String,
    val label: String,
    val param: String,
    val value: String,
    val placeholder: String,
    val values: List<UiSortOption>,
) {
    companion object {
        fun listFromJson(arr: JSONArray?): List<UiPortalControl> {
            if (arr == null) return emptyList()
            val out = ArrayList<UiPortalControl>(arr.length())
            for (i in 0 until arr.length()) {
                val o = arr.optJSONObject(i) ?: continue
                val param = o.optString("param", "")
                if (param.isEmpty()) continue
                out.add(
                    UiPortalControl(
                        id = o.optString("id", param),
                        type = o.optString("type", "select"),
                        label = o.optString("label", param),
                        param = param,
                        value = o.optString("value", ""),
                        placeholder = o.optString("placeholder", ""),
                        values = UiSortOption.listFromJson(o.optJSONArray("values")),
                    )
                )
            }
            return out
        }
    }
}

/** Edits or removes one query param on both custom schemes (`rutor://`, `torrentkino://`) and `http(s)://`. */
fun withPageParam(url: String, param: String, value: String): String {
    if (param.isBlank()) return url
    val hashIdx = url.indexOf('#')
    val hash = if (hashIdx >= 0) url.substring(hashIdx) else ""
    val base = if (hashIdx >= 0) url.substring(0, hashIdx) else url
    val qIdx = base.indexOf('?')
    val path = if (qIdx >= 0) base.substring(0, qIdx) else base
    val rawQuery = if (qIdx >= 0) base.substring(qIdx + 1) else ""
    val pairs = LinkedHashMap<String, String>()
    if (rawQuery.isNotEmpty()) {
        for (part in rawQuery.split('&')) {
            if (part.isEmpty()) continue
            val eq = part.indexOf('=')
            val k = if (eq >= 0) part.substring(0, eq) else part
            val v = if (eq >= 0) part.substring(eq + 1) else ""
            val dk = try { java.net.URLDecoder.decode(k, "UTF-8") } catch (_: Throwable) { k }
            val dv = try { java.net.URLDecoder.decode(v, "UTF-8") } catch (_: Throwable) { v }
            pairs[dk] = dv
        }
    }
    if (value.isNotEmpty()) pairs[param] = value else pairs.remove(param)
    val qStr = pairs.entries.joinToString("&") { (k, v) ->
        "${URLEncoder.encode(k, "UTF-8")}=${URLEncoder.encode(v, "UTF-8")}"
    }
    return if (qStr.isNotEmpty()) "$path?$qStr$hash" else "$path$hash"
}

fun withSearchUrl(url: String, query: String): String {
    val q = query.trim()
    if (q.isEmpty()) return url
    val encoded = URLEncoder.encode(q, "UTF-8")
    if (url.contains("{search}")) return url.replace("{search}", encoded)
    if (url.contains("%s")) return url.replace("%s", encoded)
    return withPageParam(url, "search", q)
}

private val CYR_SLUG_MAP = mapOf(
    'а' to "a", 'б' to "b", 'в' to "v", 'г' to "g", 'д' to "d", 'е' to "e", 'ё' to "e",
    'ж' to "zh", 'з' to "z", 'и' to "i", 'й' to "y", 'к' to "k", 'л' to "l", 'м' to "m",
    'н' to "n", 'о' to "o", 'п' to "p", 'р' to "r", 'с' to "s", 'т' to "t", 'у' to "u",
    'ф' to "f", 'х' to "h", 'ц' to "ts", 'ч' to "ch", 'ш' to "sh", 'щ' to "shch",
    'ъ' to "", 'ы' to "y", 'ь' to "", 'э' to "e", 'ю' to "yu", 'я' to "ya",
)

fun slugifyPersonName(name: String): String {
    val sb = StringBuilder()
    for (ch in name.trim().lowercase(Locale.US)) {
        val mapped = CYR_SLUG_MAP[ch]
        when {
            mapped != null -> sb.append(mapped)
            ch in 'a'..'z' || ch in '0'..'9' -> sb.append(ch)
            else -> sb.append('-')
        }
    }
    return sb.toString().replace(Regex("-+"), "-").trim('-')
}

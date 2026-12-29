package com.sergplayer.lite.player

import okhttp3.OkHttpClient
import okhttp3.Request
import java.util.concurrent.TimeUnit
import kotlin.math.min

data class MkvChapterInfo(
    val startSec: Double,
    val endSec: Double?,
    val title: String,
)

data class MkvContainerProbe(
    val segmentDataStart: Long,
    val chaptersPos: Long,
    val secondarySeekHeadPos: Long,
    val chapters: List<MkvChapterInfo>,
)

/**
 * Pure-Kotlin EBML / Matroska (`SeekHead` + secondary `SeekHead` + `Chapters`) parser
 * and HTTP Range fetcher.
 * Works directly over HTTP / local Seedpipe torrent stream URLs with zero external deps.
 */
object MkvChaptersParser {
    private const val TAG = "MkvChapters"
    private const val EBML_HEADER = 0x1A45DFA3L
    private const val EBML_SEGMENT = 0x18538067L
    private const val EBML_SEEKHEAD = 0x114D9B74L
    private const val EBML_SEEK = 0x4DBBL
    private const val EBML_SEEK_ID = 0x53ABL
    private const val EBML_SEEK_POS = 0x53ACL
    private const val EBML_CLUSTER = 0x1F43B675L
    private const val EBML_CHAPTERS = 0x1043A770L
    private const val EBML_EDITION_ENTRY = 0x45B9L
    private const val EBML_CHAPTER_ATOM = 0xB6L
    private const val EBML_CHAPTER_TIME_START = 0x91L
    private const val EBML_CHAPTER_TIME_END = 0x92L
    private const val EBML_CHAPTER_DISPLAY = 0x80L
    private const val EBML_CHAP_STRING = 0x85L

    private const val INITIAL_PROBE_BYTES = 262_144L // 256 KB
    private const val SEEKHEAD_FETCH_BYTES = 32_768L // 32 KB
    private const val CHAPTERS_FETCH_BYTES = 65_536L // 64 KB
    private val CONTENT_RANGE_TOTAL_RE = Regex("""/(\d+)$""")

    private data class EbmlId(val id: Long, val len: Int)
    private data class EbmlSize(val value: Long, val len: Int, val unknown: Boolean)
    private data class SeekHeadTargets(val chaptersPos: Long, val secondarySeekHeadPos: Long)
    private data class RangeResult(val bytes: ByteArray, val totalSize: Long)

    private fun logDebug(msg: String) {
        try {
            android.util.Log.i(TAG, msg)
        } catch (_: Throwable) {
        }
    }

    private fun readEbmlId(bytes: ByteArray, pos: Int, end: Int): EbmlId? {
        if (pos < 0 || pos >= end) return null
        val first = bytes[pos].toInt() and 0xFF
        if (first == 0) return null
        var mask = 0x80
        var len = 1
        while (len <= 4 && (first and mask) == 0) {
            mask = mask ushr 1
            len++
        }
        if (len > 4 || pos + len > end) return null
        var id = 0L
        for (i in 0 until len) {
            id = (id shl 8) or (bytes[pos + i].toInt() and 0xFF).toLong()
        }
        return EbmlId(id, len)
    }

    private fun readEbmlSize(bytes: ByteArray, pos: Int, end: Int): EbmlSize? {
        if (pos < 0 || pos >= end) return null
        val first = bytes[pos].toInt() and 0xFF
        if (first == 0) return null
        var mask = 0x80
        var len = 1
        while (len <= 8 && (first and mask) == 0) {
            mask = mask ushr 1
            len++
        }
        if (len > 8 || pos + len > end) return null
        val firstData = first and (mask - 1)
        var allOnes = (firstData == mask - 1)
        var value = firstData.toLong()
        for (i in 1 until len) {
            val b = bytes[pos + i].toInt() and 0xFF
            if (b != 0xFF) allOnes = false
            value = (value shl 8) or b.toLong()
        }
        return EbmlSize(value, len, allOnes)
    }

    private fun readUintBE(bytes: ByteArray, pos: Int, len: Int): Long {
        if (len == 0) return 0L
        if (len < 0 || len > 8 || pos < 0 || pos + len > bytes.size) return 0L
        var v = 0L
        for (i in 0 until len) {
            v = (v shl 8) or (bytes[pos + i].toInt() and 0xFF).toLong()
        }
        return v
    }

    private fun readUint64AsDouble(bytes: ByteArray, pos: Int, len: Int): Double {
        if (len == 0) return 0.0
        if (len < 0 || len > 8 || pos < 0 || pos + len > bytes.size) return -1.0
        var v = 0.0
        for (i in 0 until len) {
            v = v * 256.0 + (bytes[pos + i].toInt() and 0xFF).toDouble()
        }
        return v
    }

    private fun parseSeekHead(
        bytes: ByteArray,
        start: Int,
        end: Int,
        segmentDataStart: Long,
    ): SeekHeadTargets {
        var chaptersPos = -1L
        var secondarySeekHeadPos = -1L
        var pos = start
        while (pos < end) {
            val id = readEbmlId(bytes, pos, end) ?: break
            val sz = readEbmlSize(bytes, pos + id.len, end) ?: break
            if (sz.unknown) break
            val dataStart = pos + id.len + sz.len
            val dataEnd = (dataStart + sz.value).coerceAtMost(end.toLong()).toInt()
            if (id.id == EBML_SEEK && dataEnd <= end) {
                var seekId = 0L
                var seekRelPos = -1L
                var sPos = dataStart
                while (sPos < dataEnd) {
                    val sid = readEbmlId(bytes, sPos, dataEnd) ?: break
                    val ssz = readEbmlSize(bytes, sPos + sid.len, dataEnd) ?: break
                    if (ssz.unknown) break
                    val sDataStart = sPos + sid.len + ssz.len
                    val sDataEnd = (sDataStart + ssz.value).coerceAtMost(dataEnd.toLong()).toInt()
                    val sLen = sDataEnd - sDataStart
                    if (sid.id == EBML_SEEK_ID && sLen in 1..4) {
                        seekId = readUintBE(bytes, sDataStart, sLen)
                    } else if (sid.id == EBML_SEEK_POS && sLen in 0..8) {
                        seekRelPos = readUintBE(bytes, sDataStart, sLen)
                    }
                    if (sDataEnd <= sPos) break
                    sPos = sDataEnd
                }
                if (seekRelPos >= 0L) {
                    val absPos = segmentDataStart + seekRelPos
                    if (seekId == EBML_CHAPTERS && chaptersPos < 0L) {
                        chaptersPos = absPos
                    } else if (seekId == EBML_SEEKHEAD && secondarySeekHeadPos < 0L) {
                        secondarySeekHeadPos = absPos
                    }
                }
            }
            if (dataEnd <= pos) break
            pos = dataEnd
        }
        return SeekHeadTargets(chaptersPos = chaptersPos, secondarySeekHeadPos = secondarySeekHeadPos)
    }

    /**
     * Parses a standalone secondary `SeekHead` element buffer (`0x114D9B74`) to locate `Chapters`.
     */
    fun parseSeekHeadElement(bytes: ByteArray, segmentDataStart: Long): Long {
        if (bytes.isEmpty() || segmentDataStart <= 0L) return -1L
        val id = readEbmlId(bytes, 0, bytes.size)
        if (id != null && id.id == EBML_SEEKHEAD) {
            val sz = readEbmlSize(bytes, id.len, bytes.size) ?: return -1L
            val dataStart = id.len + sz.len
            val dataEnd = if (sz.unknown) bytes.size else (dataStart + sz.value).coerceAtMost(bytes.size.toLong()).toInt()
            return parseSeekHead(bytes, dataStart, dataEnd, segmentDataStart).chaptersPos
        }
        return parseSeekHead(bytes, 0, bytes.size, segmentDataStart).chaptersPos
    }

    private fun parseChaptersChildren(bytes: ByteArray, start: Int, end: Int): List<MkvChapterInfo> {
        var pos = start
        while (pos < end) {
            val id = readEbmlId(bytes, pos, end) ?: break
            val sz = readEbmlSize(bytes, pos + id.len, end) ?: break
            val dataStart = pos + id.len + sz.len
            val dataEnd = if (sz.unknown) end else (dataStart + sz.value).coerceAtMost(end.toLong()).toInt()
            if (id.id == EBML_EDITION_ENTRY) {
                val editionChapters = mutableListOf<MkvChapterInfo>()
                var ePos = dataStart
                while (ePos < dataEnd) {
                    val eid = readEbmlId(bytes, ePos, dataEnd) ?: break
                    val esz = readEbmlSize(bytes, ePos + eid.len, dataEnd) ?: break
                    val eDataStart = ePos + eid.len + esz.len
                    val eDataEnd = if (esz.unknown) dataEnd else (eDataStart + esz.value).coerceAtMost(dataEnd.toLong()).toInt()
                    if (eid.id == EBML_CHAPTER_ATOM) {
                        var startNs = -1.0
                        var endNs = -1.0
                        var title = ""
                        var aPos = eDataStart
                        while (aPos < eDataEnd) {
                            val aid = readEbmlId(bytes, aPos, eDataEnd) ?: break
                            val asz = readEbmlSize(bytes, aPos + aid.len, eDataEnd) ?: break
                            if (asz.unknown) break
                            val aDataStart = aPos + aid.len + asz.len
                            val aDataEnd = (aDataStart + asz.value).coerceAtMost(eDataEnd.toLong()).toInt()
                            val aLen = aDataEnd - aDataStart
                            when (aid.id) {
                                EBML_CHAPTER_TIME_START -> {
                                    if (aLen in 0..8) startNs = readUint64AsDouble(bytes, aDataStart, aLen)
                                }
                                EBML_CHAPTER_TIME_END -> {
                                    if (aLen in 0..8) endNs = readUint64AsDouble(bytes, aDataStart, aLen)
                                }
                                EBML_CHAPTER_DISPLAY -> {
                                    if (title.isEmpty()) {
                                        var dPos = aDataStart
                                        while (dPos < aDataEnd) {
                                            val did = readEbmlId(bytes, dPos, aDataEnd) ?: break
                                            val dsz = readEbmlSize(bytes, dPos + did.len, aDataEnd) ?: break
                                            if (dsz.unknown) break
                                            val dDataStart = dPos + did.len + dsz.len
                                            val dDataEnd = (dDataStart + dsz.value).coerceAtMost(aDataEnd.toLong()).toInt()
                                            if (did.id == EBML_CHAP_STRING && dDataEnd > dDataStart) {
                                                val decoded = String(bytes, dDataStart, dDataEnd - dDataStart, Charsets.UTF_8)
                                                    .replace("\u0000", "")
                                                    .trim()
                                                if (decoded.isNotEmpty()) {
                                                    title = decoded
                                                    break
                                                }
                                            }
                                            if (dDataEnd <= dPos) break
                                            dPos = dDataEnd
                                        }
                                    }
                                }
                            }
                            if (aDataEnd <= aPos) break
                            aPos = aDataEnd
                        }
                        if (startNs >= 0.0) {
                            val startSec = startNs / 1_000_000_000.0
                            val endSec = if (endNs > startNs) endNs / 1_000_000_000.0 else null
                            editionChapters.add(MkvChapterInfo(startSec, endSec, title))
                        }
                    }
                    if (eDataEnd <= ePos) break
                    ePos = eDataEnd
                }
                if (editionChapters.isNotEmpty()) {
                    return finalizeChapters(editionChapters)
                }
            }
            if (dataEnd <= pos) break
            pos = dataEnd
        }
        return emptyList()
    }

    private fun finalizeChapters(raw: List<MkvChapterInfo>): List<MkvChapterInfo> {
        val sorted = raw.sortedBy { it.startSec }
        return sorted.mapIndexed { idx, ch ->
            val resolvedEnd = ch.endSec ?: sorted.getOrNull(idx + 1)?.startSec?.takeIf { it > ch.startSec }
            if (resolvedEnd == ch.endSec) ch else ch.copy(endSec = resolvedEnd)
        }
    }

    /**
     * Parses a standalone `Chapters` (`0x1043A770`) element buffer (e.g., fetched via HTTP Range from `chaptersPos`).
     */
    fun parseMkvChaptersElement(bytes: ByteArray): List<MkvChapterInfo> {
        if (bytes.isEmpty()) return emptyList()
        val id = readEbmlId(bytes, 0, bytes.size)
        if (id != null && id.id == EBML_CHAPTERS) {
            val sz = readEbmlSize(bytes, id.len, bytes.size) ?: return emptyList()
            val dataStart = id.len + sz.len
            val dataEnd = if (sz.unknown) bytes.size else (dataStart + sz.value).coerceAtMost(bytes.size.toLong()).toInt()
            return parseChaptersChildren(bytes, dataStart, dataEnd)
        }
        return parseChaptersChildren(bytes, 0, bytes.size)
    }

    /**
     * Parses the start of an MKV file to locate inline `Chapters` or `SeekHead` / secondary `SeekHead` offsets.
     */
    fun parseMkvContainerInfo(bytes: ByteArray): MkvContainerProbe? {
        if (bytes.size < 16) return null
        val hdrId = readEbmlId(bytes, 0, bytes.size) ?: return null
        if (hdrId.id != EBML_HEADER) return null
        val hdrSz = readEbmlSize(bytes, hdrId.len, bytes.size) ?: return null
        if (hdrSz.unknown) return null

        // Scan forward past any Void / CRC32 elements between EBML Header and Segment
        var pos = hdrId.len + hdrSz.len + hdrSz.value.toInt()
        var segmentDataStart = 0L
        var segmentEnd = bytes.size
        while (pos in 0 until bytes.size) {
            val id = readEbmlId(bytes, pos, bytes.size) ?: break
            val sz = readEbmlSize(bytes, pos + id.len, bytes.size) ?: break
            val dataStart = pos + id.len + sz.len
            if (id.id == EBML_SEGMENT) {
                segmentDataStart = dataStart.toLong()
                segmentEnd = if (sz.unknown) {
                    bytes.size
                } else {
                    (segmentDataStart + sz.value).coerceAtMost(bytes.size.toLong()).toInt()
                }
                pos = dataStart
                break
            }
            if (sz.unknown) break
            val nextPos = dataStart + sz.value.toInt()
            if (nextPos <= pos) break
            pos = nextPos
        }
        if (segmentDataStart <= 0L) return null

        var chaptersPos = -1L
        var secondarySeekHeadPos = -1L
        var chapters: List<MkvChapterInfo> = emptyList()

        while (pos < segmentEnd) {
            val id = readEbmlId(bytes, pos, segmentEnd) ?: break
            val sz = readEbmlSize(bytes, pos + id.len, segmentEnd) ?: break
            if (id.id == EBML_CLUSTER || sz.unknown) break
            val dataStart = pos + id.len + sz.len
            val fullDataEndLong = dataStart.toLong() + sz.value
            if (fullDataEndLong > segmentEnd.toLong()) {
                if (id.id == EBML_CHAPTERS && chaptersPos < 0L) {
                    chaptersPos = pos.toLong()
                }
                break
            }
            val dataEnd = fullDataEndLong.toInt()
            when (id.id) {
                EBML_SEEKHEAD -> {
                    val targets = parseSeekHead(bytes, dataStart, dataEnd, segmentDataStart)
                    if (chaptersPos < 0L && targets.chaptersPos > 0L) {
                        chaptersPos = targets.chaptersPos
                    }
                    if (secondarySeekHeadPos < 0L && targets.secondarySeekHeadPos > 0L) {
                        secondarySeekHeadPos = targets.secondarySeekHeadPos
                    }
                }
                EBML_CHAPTERS -> {
                    if (chaptersPos < 0L) chaptersPos = pos.toLong()
                    if (chapters.isEmpty()) {
                        chapters = parseChaptersChildren(bytes, dataStart, dataEnd)
                    }
                }
            }
            if (dataEnd <= pos) break
            pos = dataEnd
        }

        return MkvContainerProbe(
            segmentDataStart = segmentDataStart,
            chaptersPos = chaptersPos,
            secondarySeekHeadPos = secondarySeekHeadPos,
            chapters = chapters,
        )
    }

    /**
     * Fetches MKV chapters over HTTP Range (works for direct HTTP MKV and local Seedpipe streams).
     * Never throws; returns empty list for non-MKV / HLS / unreachable streams.
     */
    fun fetchMkvChapters(
        httpClient: OkHttpClient,
        url: String,
        headers: Map<String, String> = emptyMap(),
    ): List<MkvChapterInfo> {
        if (!url.startsWith("http://", ignoreCase = true) && !url.startsWith("https://", ignoreCase = true)) {
            return emptyList()
        }
        val lower = url.substringBefore('?').lowercase()
        if (lower.endsWith(".m3u8") || lower.endsWith(".mpd") || lower.endsWith(".ts") || lower.endsWith(".avi")) {
            return emptyList()
        }
        val probeClient = httpClient.newBuilder()
            .connectTimeout(8, TimeUnit.SECONDS)
            .readTimeout(20, TimeUnit.SECONDS)
            .build()

        val headRes = fetchRange(probeClient, url, headers, 0L, INITIAL_PROBE_BYTES - 1L)
        if (headRes == null) {
            logDebug("head fetch failed for $url")
            return emptyList()
        }
        val headBytes = headRes.bytes
        val fileSize = headRes.totalSize
        val probe = parseMkvContainerInfo(headBytes)
        if (probe == null) {
            logDebug("not MKV (bytes=${headBytes.size}, fileSize=$fileSize) for $url")
            return emptyList()
        }
        if (probe.chapters.isNotEmpty()) {
            logDebug("inline chapters found: ${probe.chapters.size} for $url")
            return probe.chapters
        }

        var targetChaptersPos = probe.chaptersPos
        // Follow secondary SeekHead (mkvmerge often places Chapters pointer in a tail SeekHead!)
        if (targetChaptersPos <= 0L && probe.secondarySeekHeadPos > 0L && (fileSize <= 0L || probe.secondarySeekHeadPos < fileSize)) {
            val shTo = clampRangeEnd(probe.secondarySeekHeadPos, SEEKHEAD_FETCH_BYTES, fileSize)
            val shRes = fetchRange(probeClient, url, headers, probe.secondarySeekHeadPos, shTo)
            if (shRes != null) {
                targetChaptersPos = parseSeekHeadElement(shRes.bytes, probe.segmentDataStart)
                logDebug("secondary SeekHead@${probe.secondarySeekHeadPos} -> chaptersPos=$targetChaptersPos")
            }
        }

        if (targetChaptersPos <= 0L) {
            logDebug("no Chapters element in MKV (fileSize=$fileSize, secSeek=${probe.secondarySeekHeadPos}) for $url")
            return emptyList()
        }

        // If chaptersPos is already inside headBytes, try parsing from there first
        if (targetChaptersPos < headBytes.size.toLong()) {
            val slice = headBytes.copyOfRange(targetChaptersPos.toInt(), headBytes.size)
            val parsed = parseMkvChaptersElement(slice)
            if (parsed.isNotEmpty()) {
                logDebug("head-slice chapters found: ${parsed.size}")
                return parsed
            }
        }

        if (fileSize > 0L && targetChaptersPos >= fileSize) {
            return emptyList()
        }
        val chapTo = clampRangeEnd(targetChaptersPos, CHAPTERS_FETCH_BYTES, fileSize)
        val chRes = fetchRange(probeClient, url, headers, targetChaptersPos, chapTo)
        if (chRes == null) {
            logDebug("chapters Range fetch failed @$targetChaptersPos-$chapTo (fileSize=$fileSize)")
            return emptyList()
        }
        val parsed = parseMkvChaptersElement(chRes.bytes)
        logDebug("remote chapters @$targetChaptersPos -> count=${parsed.size}")
        return parsed
    }

    private fun clampRangeEnd(from: Long, maxBytes: Long, fileSize: Long): Long {
        val desired = from + maxBytes - 1L
        return if (fileSize > 0L) min(fileSize - 1L, desired) else desired
    }

    private fun fetchRange(
        client: OkHttpClient,
        url: String,
        headers: Map<String, String>,
        from: Long,
        to: Long,
    ): RangeResult? {
        if (from < 0L || to < from) return null
        return try {
            val reqBuilder = Request.Builder()
                .url(url)
                .header("Range", "bytes=$from-$to")
            for ((k, v) in headers) {
                if (k.isNotBlank() && v.isNotBlank() && !k.equals("Range", ignoreCase = true)) {
                    reqBuilder.header(k, v)
                }
            }
            client.newCall(reqBuilder.build()).execute().use { resp ->
                if (resp.code != 206 && resp.code != 200) return null
                // If server ignored Range (200) on a non-zero offset, don't download entire video!
                if (resp.code == 200 && from > 0L) return null
                val cr = resp.header("Content-Range").orEmpty()
                val totalSize = CONTENT_RANGE_TOTAL_RE.find(cr)?.groupValues?.get(1)?.toLongOrNull()
                    ?: resp.header("Content-Length")?.toLongOrNull()?.takeIf { resp.code == 200 }
                    ?: 0L
                val body = resp.body ?: return null
                val maxRead = (to - from + 1L).coerceIn(1024L, 512_000L).toInt()
                body.byteStream().use { stream ->
                    val buf = ByteArray(maxRead)
                    var total = 0
                    while (total < maxRead) {
                        val n = stream.read(buf, total, maxRead - total)
                        if (n <= 0) break
                        total += n
                    }
                    if (total <= 0) null
                    else RangeResult(if (total == buf.size) buf else buf.copyOf(total), totalSize)
                }
            }
        } catch (_: Throwable) {
            null
        }
    }
}

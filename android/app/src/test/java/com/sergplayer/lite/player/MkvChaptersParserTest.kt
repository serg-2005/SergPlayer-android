package com.sergplayer.lite.player

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.ByteArrayOutputStream

class MkvChaptersParserTest {

    // Minimal EBML encoder helpers for synthetic Matroska test vectors
    private fun idBytes(id: Long): ByteArray {
        val len = when {
            id <= 0xFFL -> 1
            id <= 0xFFFFL -> 2
            id <= 0xFFFFFFL -> 3
            else -> 4
        }
        return ByteArray(len) { i -> ((id ushr (8 * (len - 1 - i))) and 0xFFL).toByte() }
    }

    private fun vintSize(size: Int): ByteArray {
        return when {
            size < 0x7F -> byteArrayOf((0x80 or size).toByte())
            size < 0x3FFF -> byteArrayOf((0x40 or (size ushr 8)).toByte(), (size and 0xFF).toByte())
            else -> byteArrayOf(
                (0x20 or (size ushr 16)).toByte(),
                ((size ushr 8) and 0xFF).toByte(),
                (size and 0xFF).toByte(),
            )
        }
    }

    private fun uintBytes(value: Long): ByteArray {
        if (value == 0L) return byteArrayOf(0)
        val tmp = mutableListOf<Byte>()
        var v = value
        while (v > 0L) {
            tmp.add((v and 0xFFL).toByte())
            v = v ushr 8
        }
        return tmp.reversed().toByteArray()
    }

    private fun elem(id: Long, payload: ByteArray): ByteArray {
        val out = ByteArrayOutputStream()
        out.write(idBytes(id))
        out.write(vintSize(payload.size))
        out.write(payload)
        return out.toByteArray()
    }

    private fun concat(vararg parts: ByteArray): ByteArray {
        val out = ByteArrayOutputStream()
        for (p in parts) out.write(p)
        return out.toByteArray()
    }

    private fun chapterAtom(startSec: Long, endSec: Long?, title: String): ByteArray {
        val parts = mutableListOf<ByteArray>()
        parts.add(elem(0x91L, uintBytes(startSec * 1_000_000_000L)))
        if (endSec != null) {
            parts.add(elem(0x92L, uintBytes(endSec * 1_000_000_000L)))
        }
        val display = elem(0x80L, elem(0x85L, title.toByteArray(Charsets.UTF_8)))
        parts.add(display)
        return elem(0xB6L, concat(*parts.toTypedArray()))
    }

    @Test
    fun parseInlineMkvChaptersWithCyrillicAndAutoFilledEndSec() {
        val chaptersPayload = elem(
            0x45B9L, // EditionEntry
            concat(
                chapterAtom(0L, 45L, "Ранее в сериале"),
                chapterAtom(48L, null, "Заставка"),
                chapterAtom(118L, null, "Часть 1 · Основное действие"),
                chapterAtom(2850L, null, "Финальные титры"),
            ),
        )
        val chaptersElem = elem(0x1043A770L, chaptersPayload)
        val ebmlHeader = elem(0x1A45DFA3L, byteArrayOf(0x42, 0x86.toByte(), 0x81.toByte(), 0x01))
        val segment = elem(0x18538067L, chaptersElem)
        val mkv = concat(ebmlHeader, segment)

        val probe = MkvChaptersParser.parseMkvContainerInfo(mkv)
        assertNotNull(probe)
        assertEquals(4, probe!!.chapters.size)

        assertEquals("Ранее в сериале", probe.chapters[0].title)
        assertEquals(0.0, probe.chapters[0].startSec, 0.001)
        assertEquals(45.0, probe.chapters[0].endSec!!, 0.001)

        // EndSec auto-filled from next chapter's startSec (118s)
        assertEquals("Заставка", probe.chapters[1].title)
        assertEquals(48.0, probe.chapters[1].startSec, 0.001)
        assertEquals(118.0, probe.chapters[1].endSec!!, 0.001)

        assertEquals("Часть 1 · Основное действие", probe.chapters[2].title)
        assertEquals(2850.0, probe.chapters[2].endSec!!, 0.001)

        assertEquals("Финальные титры", probe.chapters[3].title)
        assertNull(probe.chapters[3].endSec)
    }

    @Test
    fun parseSeekHeadChaptersOffsetAndStandaloneElement() {
        val chaptersRelOffset = 512_000L
        val seekEntry = elem(
            0x4DBBL,
            concat(
                elem(0x53ABL, idBytes(0x1043A770L)),
                elem(0x53ACL, uintBytes(chaptersRelOffset)),
            ),
        )
        val seekHead = elem(0x114D9B74L, seekEntry)
        val ebmlHeader = elem(0x1A45DFA3L, byteArrayOf(0x42, 0x86.toByte(), 0x81.toByte(), 0x01))
        val segId = idBytes(0x18538067L)
        val segUnknownSize = byteArrayOf(0x01, 0xFF.toByte(), 0xFF.toByte(), 0xFF.toByte(), 0xFF.toByte(), 0xFF.toByte(), 0xFF.toByte(), 0xFF.toByte())
        val segmentDataStart = (ebmlHeader.size + segId.size + segUnknownSize.size).toLong()
        val mkvHead = concat(ebmlHeader, segId, segUnknownSize, seekHead)

        val probe = MkvChaptersParser.parseMkvContainerInfo(mkvHead)
        assertNotNull(probe)
        assertTrue(probe!!.chapters.isEmpty())
        assertEquals(segmentDataStart + chaptersRelOffset, probe.chaptersPos)

        // Standalone Chapters buffer parsed separately
        val standalone = elem(
            0x1043A770L,
            elem(
                0x45B9L,
                concat(
                    chapterAtom(0L, null, "Opening Credits"),
                    chapterAtom(65L, null, "Main Feature"),
                ),
            ),
        )
        val parsed = MkvChaptersParser.parseMkvChaptersElement(standalone)
        assertEquals(2, parsed.size)
        assertEquals("Opening Credits", parsed[0].title)
        assertEquals(65.0, parsed[0].endSec!!, 0.001)
    }

    @Test
    fun webDlMainFeatureHeuristicDetectsImplicitIntro() {
        val chapters = listOf(
            MkvChapterInfo(0.0, 72.0, "Chapter 01"),
            MkvChapterInfo(72.0, 2600.0, "Main Feature"),
            MkvChapterInfo(2600.0, null, "End Credits"),
        )
        val segments = SkipSegmentsEngine.extractSkipSegmentsFromChapters(chapters, 2700.0)
        val intro = segments.firstOrNull { it.kind == SkipKind.INTRO }
        val credits = segments.firstOrNull { it.kind == SkipKind.CREDITS }
        assertNotNull(intro)
        assertEquals(0.0, intro!!.startSec, 0.001)
        assertEquals(72.0, intro.endSec!!, 0.001)
        assertNotNull(credits)
        assertEquals(2600.0, credits!!.startSec, 0.001)
    }

    @Test
    fun parseZeroLengthChapterTimeStartUnnamedChaptersAndSecondarySeekHead() {
        // Chapter 1: zero-length ChapterTimeStart (0x91 0x80 = 0 ns), NO ChapterDisplay (unnamed!)
        val atom0 = elem(0xB6L, elem(0x91L, ByteArray(0)))
        // Chapter 2: normal timestamp + title
        val atom1 = chapterAtom(90L, null, "Act 1")
        val standaloneChapters = elem(0x1043A770L, elem(0x45B9L, concat(atom0, atom1)))
        val parsed = MkvChaptersParser.parseMkvChaptersElement(standaloneChapters)
        assertEquals(2, parsed.size)
        assertEquals(0.0, parsed[0].startSec, 0.001)
        assertEquals(90.0, parsed[0].endSec!!, 0.001)
        assertEquals("", parsed[0].title)
        assertEquals("Act 1", parsed[1].title)

        // Primary SeekHead points only to secondary SeekHead (typical mkvmerge layout)
        val secSeekRel = 1_000_000L
        val chaptersRel = 1_000_500L
        val primarySeekEntry = elem(
            0x4DBBL,
            concat(
                elem(0x53ABL, idBytes(0x114D9B74L)),
                elem(0x53ACL, uintBytes(secSeekRel)),
            ),
        )
        val primarySeekHead = elem(0x114D9B74L, primarySeekEntry)
        val ebmlHeader = elem(0x1A45DFA3L, byteArrayOf(0x42, 0x86.toByte(), 0x81.toByte(), 0x01))
        val voidPadding = elem(0xECL, ByteArray(16))
        val segId = idBytes(0x18538067L)
        val segUnknownSize = byteArrayOf(0x01, 0xFF.toByte(), 0xFF.toByte(), 0xFF.toByte(), 0xFF.toByte(), 0xFF.toByte(), 0xFF.toByte(), 0xFF.toByte())
        val expectedSegStart = (ebmlHeader.size + voidPadding.size + segId.size + segUnknownSize.size).toLong()
        val mkvHead = concat(ebmlHeader, voidPadding, segId, segUnknownSize, primarySeekHead)

        val probe = MkvChaptersParser.parseMkvContainerInfo(mkvHead)
        assertNotNull(probe)
        assertEquals(expectedSegStart, probe!!.segmentDataStart)
        assertEquals(-1L, probe.chaptersPos)
        assertEquals(expectedSegStart + secSeekRel, probe.secondarySeekHeadPos)

        // Secondary SeekHead contains Chapters offset
        val secSeekElem = elem(
            0x114D9B74L,
            elem(
                0x4DBBL,
                concat(
                    elem(0x53ABL, idBytes(0x1043A770L)),
                    elem(0x53ACL, uintBytes(chaptersRel)),
                ),
            ),
        )
        assertEquals(
            expectedSegStart + chaptersRel,
            MkvChaptersParser.parseSeekHeadElement(secSeekElem, probe.segmentDataStart),
        )
    }
}

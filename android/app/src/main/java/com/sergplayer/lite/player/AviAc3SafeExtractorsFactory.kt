package com.sergplayer.lite.player

import android.net.Uri
import androidx.annotation.OptIn
import androidx.media3.common.C
import androidx.media3.common.DataReader
import androidx.media3.common.Format
import androidx.media3.common.MimeTypes
import androidx.media3.common.util.ParsableBitArray
import androidx.media3.common.util.ParsableByteArray
import androidx.media3.common.util.UnstableApi
import androidx.media3.extractor.Ac3Util
import androidx.media3.extractor.Extractor
import androidx.media3.extractor.ExtractorInput
import androidx.media3.extractor.ExtractorOutput
import androidx.media3.extractor.ExtractorsFactory
import androidx.media3.extractor.MpegAudioUtil
import androidx.media3.extractor.PositionHolder
import androidx.media3.extractor.SeekMap
import androidx.media3.extractor.TrackOutput
import androidx.media3.extractor.avi.AviExtractor
import java.io.EOFException

/**
 * Wraps Media3 extractors to eliminate two classes of playback failures on RuTracker / Rutor / JacRed
 * torrents (`libmedia3ext.so` FFmpeg 6.0 + hardware `MediaCodec`):
 *  1. **Zero-byte audio packet guard (ALL containers)**: FFmpeg 6.0's `avcodec_send_packet` treats any
 *     `AVPacket` with `size == 0` as an EOF flush packet (`draining = 1`), causing `avcodec_receive_frame`
 *     to return `AVERROR_EOF`, which `nextlib-media3ext` translates into `-2` (`FfmpegDecoderException`).
 *     [ZeroSafeAudioTrackOutput] drops empty non-EOS audio samples before they reach `SampleQueue`.
 *  2. **AVI container fixes ([AviExtractor])**:
 *     - **Audio (`audio/ac3` / `audio/eac3`)**: strict 2-frame lookahead sync-lock on both big-endian
 *       (`0x0B 0x77`) and 16-bit byte-swapped (`0x77 0x0B`) AC-3 streams, rejecting `bsid > 16` false
 *       syncwords inside compressed payload, sanitizing bogus AVI `dwSuggestedBufferSize`, and auto-detecting
 *       mislabeled `wFormatTag = 0x2000` MP3/DTS tracks.
 *     - **Video (`video/mp4v-es`, XviD / DivX)**: extracts VOL `csd-0`, unpacks Packed B-frames, and
 *       reorders AVI DTS into exact display-order PTS.
 */
@OptIn(UnstableApi::class)
class AviAc3SafeExtractorsFactory(
    private val delegate: ExtractorsFactory,
) : ExtractorsFactory {

    override fun createExtractors(): Array<Extractor> =
        wrap(delegate.createExtractors())

    override fun createExtractors(
        uri: Uri,
        responseHeaders: MutableMap<String, MutableList<String>>,
    ): Array<Extractor> = wrap(delegate.createExtractors(uri, responseHeaders))

    private fun wrap(extractors: Array<Extractor>): Array<Extractor> =
        Array(extractors.size) { i ->
            val e = extractors[i]
            if (e is AviExtractor || e.underlyingImplementation is AviExtractor) {
                AviSafeFramingExtractor(e)
            } else {
                ZeroSafeAudioExtractor(e)
            }
        }

    private class ZeroSafeAudioExtractor(
        private val inner: Extractor,
    ) : Extractor {
        override fun getUnderlyingImplementation(): Extractor = inner.underlyingImplementation
        override fun sniff(input: ExtractorInput): Boolean = inner.sniff(input)

        override fun init(output: ExtractorOutput) {
            inner.init(object : ExtractorOutput {
                override fun track(id: Int, type: Int): TrackOutput {
                    val base = output.track(id, type)
                    return if (type == C.TRACK_TYPE_AUDIO) ZeroSafeAudioTrackOutput(base) else base
                }

                override fun endTracks() = output.endTracks()
                override fun seekMap(seekMap: SeekMap) = output.seekMap(seekMap)
            })
        }

        override fun read(input: ExtractorInput, seekPosition: PositionHolder): Int =
            inner.read(input, seekPosition)

        override fun seek(position: Long, timeUs: Long) = inner.seek(position, timeUs)
        override fun release() = inner.release()
    }

    private class ZeroSafeAudioTrackOutput(
        private val delegate: TrackOutput,
    ) : TrackOutput {
        override fun format(format: Format) = delegate.format(format)

        override fun sampleData(
            input: DataReader,
            length: Int,
            allowEndOfInput: Boolean,
            sampleDataPart: Int,
        ): Int = delegate.sampleData(input, length, allowEndOfInput, sampleDataPart)

        override fun sampleData(data: ParsableByteArray, length: Int, sampleDataPart: Int) =
            delegate.sampleData(data, length, sampleDataPart)

        override fun sampleMetadata(
            timeUs: Long,
            flags: Int,
            size: Int,
            offset: Int,
            cryptoData: TrackOutput.CryptoData?,
        ) {
            if (size == 0 && offset == 0 && (flags and C.BUFFER_FLAG_END_OF_STREAM) == 0) {
                return
            }
            delegate.sampleMetadata(timeUs, flags, size, offset, cryptoData)
        }
    }

    private class AviSafeFramingExtractor(
        private val inner: Extractor,
    ) : Extractor {
        private val audioTracks = mutableListOf<Ac3FramingTrackOutput>()
        private val videoTracks = mutableListOf<Mp4vAviUnpackTrackOutput>()

        override fun getUnderlyingImplementation(): Extractor = inner.underlyingImplementation
        override fun sniff(input: ExtractorInput): Boolean = inner.sniff(input)

        override fun init(output: ExtractorOutput) {
            inner.init(object : ExtractorOutput {
                override fun track(id: Int, type: Int): TrackOutput {
                    val base = output.track(id, type)
                    return when (type) {
                        C.TRACK_TYPE_AUDIO -> Ac3FramingTrackOutput(ZeroSafeAudioTrackOutput(base)).also { audioTracks.add(it) }
                        C.TRACK_TYPE_VIDEO -> Mp4vAviUnpackTrackOutput(base).also { videoTracks.add(it) }
                        else -> base
                    }
                }

                override fun endTracks() = output.endTracks()
                override fun seekMap(seekMap: SeekMap) = output.seekMap(seekMap)
            })
        }

        override fun read(input: ExtractorInput, seekPosition: PositionHolder): Int {
            val res = inner.read(input, seekPosition)
            if (res == Extractor.RESULT_END_OF_INPUT) {
                for (a in audioTracks) a.flushAtEos()
                for (v in videoTracks) v.flushAtEos()
            }
            return res
        }

        override fun seek(position: Long, timeUs: Long) {
            for (a in audioTracks) a.reset()
            for (v in videoTracks) v.reset()
            inner.seek(position, timeUs)
        }

        override fun release() {
            for (a in audioTracks) a.reset()
            for (v in videoTracks) v.reset()
            inner.release()
        }
    }

    /**
     * Unpacks XviD/DivX Packed B-frames and converts AVI DTS timestamps into display-order PTS
     * for `video/mp4v-es` tracks inside `.avi` files.
     */
    private class Mp4vAviUnpackTrackOutput(
        private val delegate: TrackOutput,
    ) : TrackOutput {
        private var unpackActive = false
        private var baseFormat: Format? = null
        private var csdEmitted = false

        private var chunkBuf = ByteArray(65536)
        private var chunkLen = 0
        private val scratch = ByteArray(8192)
        private val emitPba = ParsableByteArray()

        // Packed-B spillover queue (real B-VOPs waiting for subsequent dummy N-VOP slots)
        private val packedQueue = ArrayDeque<Pair<ByteArray, Int>>() // (vopBytes, vopType)

        // Exact slot-based I/P/B PTS reorder buffer (holds 1 reference frame + its following B-frames)
        private data class PendingVop(val data: ByteArray, val vopType: Int, val slotPtsUs: Long)
        private var pendingRef: PendingVop? = null
        private val pendingBs = mutableListOf<PendingVop>()

        fun reset() {
            chunkLen = 0
            packedQueue.clear()
            pendingRef = null
            pendingBs.clear()
        }

        fun flushAtEos() {
            if (!unpackActive) return
            flushPendingGroup()
        }

        override fun format(format: Format) {
            baseFormat = format
            unpackActive = format.sampleMimeType == MimeTypes.VIDEO_MP4V
            csdEmitted = format.initializationData.isNotEmpty()
            reset()
            delegate.format(format)
        }

        override fun sampleData(
            input: DataReader,
            length: Int,
            allowEndOfInput: Boolean,
            sampleDataPart: Int,
        ): Int {
            if (!unpackActive) {
                return delegate.sampleData(input, length, allowEndOfInput, sampleDataPart)
            }
            val toRead = length.coerceAtMost(scratch.size)
            val read = input.read(scratch, 0, toRead)
            if (read == C.RESULT_END_OF_INPUT) {
                if (allowEndOfInput) return C.RESULT_END_OF_INPUT
                throw EOFException()
            }
            appendChunk(scratch, 0, read)
            return read
        }

        override fun sampleData(data: ParsableByteArray, length: Int, sampleDataPart: Int) {
            if (!unpackActive) {
                delegate.sampleData(data, length, sampleDataPart)
                return
            }
            var rem = length
            while (rem > 0) {
                val n = rem.coerceAtMost(scratch.size)
                data.readBytes(scratch, 0, n)
                appendChunk(scratch, 0, n)
                rem -= n
            }
        }

        override fun sampleMetadata(
            timeUs: Long,
            flags: Int,
            size: Int,
            offset: Int,
            cryptoData: TrackOutput.CryptoData?,
        ) {
            if (!unpackActive) {
                delegate.sampleMetadata(timeUs, flags, size, offset, cryptoData)
                return
            }
            if (chunkLen <= 0) return
            val bytes = chunkBuf.copyOf(chunkLen)
            chunkLen = 0
            processAviVideoChunk(bytes, timeUs)
        }

        private fun appendChunk(src: ByteArray, off: Int, len: Int) {
            if (len <= 0) return
            if (chunkLen + len > 4 * 1024 * 1024) {
                chunkLen = 0
            }
            if (chunkLen + len > chunkBuf.size) {
                var newCap = chunkBuf.size * 2
                while (newCap < chunkLen + len) newCap *= 2
                chunkBuf = chunkBuf.copyOf(newCap)
            }
            System.arraycopy(src, off, chunkBuf, chunkLen, len)
            chunkLen += len
        }

        private fun processAviVideoChunk(raw: ByteArray, chunkPtsUs: Long) {
            val vopOffsets = ArrayList<Int>(4)
            var i = 0
            val limit = raw.size - 4
            while (i <= limit) {
                if (raw[i].toInt() == 0 && raw[i + 1].toInt() == 0 && raw[i + 2].toInt() == 1) {
                    val code = raw[i + 3].toInt() and 0xFF
                    if (code == 0xB6) {
                        vopOffsets.add(i)
                        i += 4
                        continue
                    } else if (code == 0xB2) {
                        neutralizeDivxPackedFlag(raw, i + 4)
                    }
                }
                i++
            }

            if (vopOffsets.isEmpty()) {
                val queued = packedQueue.removeFirstOrNull()
                if (queued != null) {
                    feedUnpackedVop(queued.first, queued.second, chunkPtsUs)
                }
                return
            }

            val firstVop = vopOffsets[0]
            if (!csdEmitted && firstVop >= 8 && containsVolStartCode(raw, firstVop)) {
                val csd = raw.copyOfRange(0, firstVop)
                baseFormat?.let { bf ->
                    val updated = bf.buildUpon().setInitializationData(listOf(csd)).build()
                    baseFormat = updated
                    delegate.format(updated)
                }
                csdEmitted = true
            }

            if (vopOffsets.size == 1) {
                val vopType = vopCodingType(raw, firstVop)
                val isDummyNvop = isNotCodedDummyVop(raw, firstVop, vopType)
                if (isDummyNvop && packedQueue.isNotEmpty()) {
                    val real = packedQueue.removeFirst()
                    feedUnpackedVop(real.first, real.second, chunkPtsUs)
                } else if (packedQueue.isNotEmpty()) {
                    val earlier = packedQueue.removeFirst()
                    packedQueue.addLast(raw to vopType)
                    feedUnpackedVop(earlier.first, earlier.second, chunkPtsUs)
                } else {
                    feedUnpackedVop(raw, vopType, chunkPtsUs)
                }
                return
            }

            val parts = ArrayList<Pair<ByteArray, Int>>(vopOffsets.size)
            for (idx in vopOffsets.indices) {
                val start = if (idx == 0) 0 else vopOffsets[idx]
                val end = if (idx + 1 < vopOffsets.size) vopOffsets[idx + 1] else raw.size
                val slice = raw.copyOfRange(start, end)
                val vType = vopCodingType(raw, vopOffsets[idx])
                parts.add(slice to vType)
            }
            if (packedQueue.isNotEmpty()) {
                val earlier = packedQueue.removeFirst()
                for (p in parts) packedQueue.addLast(p)
                feedUnpackedVop(earlier.first, earlier.second, chunkPtsUs)
            } else {
                val head = parts[0]
                for (k in 1 until parts.size) packedQueue.addLast(parts[k])
                feedUnpackedVop(head.first, head.second, chunkPtsUs)
            }
        }

        private fun feedUnpackedVop(vopBytes: ByteArray, vopType: Int, slotPtsUs: Long) {
            if (vopType == 2 && pendingRef != null && pendingBs.size < 8) {
                pendingBs.add(PendingVop(vopBytes, vopType, slotPtsUs))
                return
            }
            flushPendingGroup()
            pendingRef = PendingVop(vopBytes, vopType, slotPtsUs)
        }

        private fun flushPendingGroup() {
            val ref = pendingRef ?: return
            pendingRef = null
            if (pendingBs.isEmpty()) {
                emitFrame(ref.data, ref.vopType, ref.slotPtsUs)
                return
            }
            val count = pendingBs.size
            val refDisplayPts = pendingBs[count - 1].slotPtsUs
            emitFrame(ref.data, ref.vopType, refDisplayPts)
            for (i in 0 until count) {
                val bDisplayPts = if (i == 0) ref.slotPtsUs else pendingBs[i - 1].slotPtsUs
                emitFrame(pendingBs[i].data, pendingBs[i].vopType, bDisplayPts)
            }
            pendingBs.clear()
        }

        private fun emitFrame(data: ByteArray, vopType: Int, ptsUs: Long) {
            emitPba.reset(data, data.size)
            delegate.sampleData(emitPba, data.size)
            val flags = if (vopType == 0) C.BUFFER_FLAG_KEY_FRAME else 0
            delegate.sampleMetadata(ptsUs, flags, data.size, 0, null)
        }

        private fun vopCodingType(buf: ByteArray, vopStart: Int): Int =
            if (vopStart + 4 < buf.size) (buf[vopStart + 4].toInt() ushr 6) and 0x03 else 1

        private fun isNotCodedDummyVop(buf: ByteArray, vopStart: Int, vopType: Int): Boolean {
            val vopSize = buf.size - vopStart
            return vopType == 1 && vopSize in 5..16
        }

        private fun containsVolStartCode(buf: ByteArray, endExclusive: Int): Boolean {
            var i = 0
            val lim = (endExclusive - 4).coerceAtMost(buf.size - 4)
            while (i <= lim) {
                if (buf[i].toInt() == 0 && buf[i + 1].toInt() == 0 && buf[i + 2].toInt() == 1) {
                    val c = buf[i + 3].toInt() and 0xFF
                    if (c in 0x20..0x2F) return true
                }
                i++
            }
            return false
        }

        private fun neutralizeDivxPackedFlag(buf: ByteArray, start: Int) {
            val maxEnd = (start + 48).coerceAtMost(buf.size)
            if (start + 5 >= maxEnd) return
            if (buf[start].toInt().toChar() == 'D' &&
                buf[start + 1].toInt().toChar() == 'i' &&
                buf[start + 2].toInt().toChar() == 'v' &&
                buf[start + 3].toInt().toChar() == 'X'
            ) {
                var p = start + 4
                while (p < maxEnd) {
                    val b = buf[p].toInt() and 0xFF
                    if (b == 0) break
                    if (p + 2 < maxEnd && buf[p].toInt() == 0 && buf[p + 1].toInt() == 0 && buf[p + 2].toInt() == 1) break
                    if (b == 'p'.code) {
                        val next = if (p + 1 < maxEnd) buf[p + 1].toInt() and 0xFF else 0
                        if (next == 0 || next == 0x20 || next == 0x0A || next == 0x0D) {
                            buf[p] = 0
                            break
                        }
                    }
                    p++
                }
            }
        }
    }

    private class Ac3FramingTrackOutput(
        private val delegate: TrackOutput,
    ) : TrackOutput {
        private var framingActive = false
        private var baseFormat: Format? = null
        private var formatRefined = false

        private var isLocked = false
        private var lockedSwapped = false
        private var lockedSampleRate = 0
        private var lockedMime: String? = null

        private var buf = ByteArray(32768)
        private var bufLen = 0
        private var nextPtsUs = C.TIME_UNSET
        private val scratch = ByteArray(4096)
        private val hdrScratch = ByteArray(8)
        private val hdrBits = ParsableBitArray(hdrScratch, 8)
        private var swapBuf = ByteArray(4096)
        private val emitPba = ParsableByteArray()

        fun reset() {
            bufLen = 0
            nextPtsUs = C.TIME_UNSET
            isLocked = false
        }

        fun flushAtEos() {
            if (!framingActive || bufLen <= 0) return
            drainSyncFrames(atEos = true)
            bufLen = 0
        }

        override fun format(format: Format) {
            val mime = format.sampleMimeType
            framingActive = mime == MimeTypes.AUDIO_AC3 || mime == MimeTypes.AUDIO_E_AC3
            val clean = if (framingActive) {
                // Sanitize bogus AVI strh dwSuggestedBufferSize values; emitted syncframes are <= 4096 B
                format.buildUpon().setMaxInputSize(5760).build()
            } else {
                format
            }
            baseFormat = clean
            formatRefined = false
            isLocked = false
            lockedSwapped = false
            lockedSampleRate = 0
            lockedMime = null
            bufLen = 0
            nextPtsUs = C.TIME_UNSET
            delegate.format(clean)
        }

        override fun sampleData(
            input: DataReader,
            length: Int,
            allowEndOfInput: Boolean,
            sampleDataPart: Int,
        ): Int {
            if (!framingActive) {
                return delegate.sampleData(input, length, allowEndOfInput, sampleDataPart)
            }
            val toRead = length.coerceAtMost(scratch.size)
            val read = input.read(scratch, 0, toRead)
            if (read == C.RESULT_END_OF_INPUT) {
                if (allowEndOfInput) return C.RESULT_END_OF_INPUT
                throw EOFException()
            }
            appendBytes(scratch, 0, read)
            return read
        }

        override fun sampleData(data: ParsableByteArray, length: Int, sampleDataPart: Int) {
            if (!framingActive) {
                delegate.sampleData(data, length, sampleDataPart)
                return
            }
            var rem = length
            while (rem > 0) {
                val n = rem.coerceAtMost(scratch.size)
                data.readBytes(scratch, 0, n)
                appendBytes(scratch, 0, n)
                rem -= n
            }
        }

        override fun sampleMetadata(
            timeUs: Long,
            flags: Int,
            size: Int,
            offset: Int,
            cryptoData: TrackOutput.CryptoData?,
        ) {
            if (!framingActive) {
                delegate.sampleMetadata(timeUs, flags, size, offset, cryptoData)
                return
            }
            if (nextPtsUs == C.TIME_UNSET || kotlin.math.abs(timeUs - nextPtsUs) > 250_000L) {
                nextPtsUs = timeUs
            }
            drainSyncFrames(atEos = false)
        }

        private fun appendBytes(src: ByteArray, off: Int, len: Int) {
            if (len <= 0) return
            if (bufLen + len > 262_144) {
                // Keep trailing 8 KB so partial syncframe across overflow boundary is not lost
                val keep = bufLen.coerceAtMost(8192)
                if (keep > 0) System.arraycopy(buf, bufLen - keep, buf, 0, keep)
                bufLen = keep
                isLocked = false
            }
            if (bufLen + len > buf.size) {
                var newCap = buf.size * 2
                while (newCap < bufLen + len) newCap *= 2
                buf = buf.copyOf(newCap)
            }
            System.arraycopy(src, off, buf, bufLen, len)
            bufLen += len
        }

        /**
         * Strictly parses an AC-3 / E-AC-3 syncframe header at [offset] (supporting both normal
         * big-endian `0x0B 0x77` and 16-bit byte-swapped `0x77 0x0B` AVI streams), rejecting
         * invalid `bsid > 16` values that Media3's [Ac3Util.parseAc3SyncframeInfo] otherwise misparses.
         */
        private fun parseStrictAc3Header(offset: Int, swapped: Boolean): Ac3Util.SyncFrameInfo? {
            if (offset + 8 > bufLen) return null
            val b0 = buf[offset].toInt() and 0xFF
            val b1 = buf[offset + 1].toInt() and 0xFF
            if (!swapped) {
                if (b0 != 0x0B || b1 != 0x77) return null
                System.arraycopy(buf, offset, hdrScratch, 0, 8)
            } else {
                if (b0 != 0x77 || b1 != 0x0B) return null
                hdrScratch[0] = buf[offset + 1]
                hdrScratch[1] = buf[offset]
                hdrScratch[2] = buf[offset + 3]
                hdrScratch[3] = buf[offset + 2]
                hdrScratch[4] = buf[offset + 5]
                hdrScratch[5] = buf[offset + 4]
                hdrScratch[6] = buf[offset + 7]
                hdrScratch[7] = buf[offset + 6]
            }
            // ATSC A/52: bsid <= 10 is AC-3, bsid in 11..16 is E-AC-3; 17..31 is invalid garbage!
            val bsid = ((hdrScratch[5].toInt() and 0xFF) ushr 3) and 0x1F
            if (bsid > 16) return null

            val info = try {
                hdrBits.reset(hdrScratch, 8)
                Ac3Util.parseAc3SyncframeInfo(hdrBits)
            } catch (_: Throwable) {
                null
            } ?: return null

            val fs = info.frameSize
            if (fs < 64 || fs > 8192 || (fs and 1) != 0 || info.sampleRate <= 0 || info.channelCount <= 0) {
                return null
            }
            return info
        }

        private fun drainSyncFrames(atEos: Boolean) {
            var pos = 0
            while (pos + 8 <= bufLen) {
                val b0 = buf[pos].toInt() and 0xFF
                val b1 = buf[pos + 1].toInt() and 0xFF
                val isNormalSync = b0 == 0x0B && b1 == 0x77
                val isSwappedSync = b0 == 0x77 && b1 == 0x0B
                if (!isNormalSync && !isSwappedSync) {
                    if (isLocked) isLocked = false
                    pos++
                    continue
                }
                val swapped = isSwappedSync
                if (isLocked && swapped != lockedSwapped) {
                    isLocked = false
                }

                val info = parseStrictAc3Header(pos, swapped)
                if (info == null) {
                    isLocked = false
                    pos++
                    continue
                }
                val frameSize = info.frameSize
                val infoMime = info.mimeType ?: baseFormat?.sampleMimeType ?: MimeTypes.AUDIO_AC3

                if (!isLocked) {
                    // Require two consecutive valid syncframes with identical sampleRate & mimeType
                    // so false 0x0B 0x77 byte pairs inside compressed payload never desync or crash FFmpeg
                    if (!atEos) {
                        if (pos + frameSize + 8 > bufLen) {
                            break
                        }
                        val nextInfo = parseStrictAc3Header(pos + frameSize, swapped)
                        val nextMime = nextInfo?.mimeType ?: baseFormat?.sampleMimeType ?: MimeTypes.AUDIO_AC3
                        if (nextInfo == null ||
                            nextInfo.sampleRate != info.sampleRate ||
                            nextMime != infoMime
                        ) {
                            pos++
                            continue
                        }
                    } else if (pos + frameSize > bufLen) {
                        break
                    }
                    isLocked = true
                    lockedSwapped = swapped
                    lockedSampleRate = info.sampleRate
                    lockedMime = infoMime
                } else {
                    if (pos + frameSize > bufLen) {
                        break
                    }
                    // Verify stream consistency & next syncword so corrupted mid-stream slices are skipped
                    if (info.sampleRate != lockedSampleRate || infoMime != lockedMime) {
                        if (!atEos && pos + frameSize + 8 > bufLen) {
                            break
                        }
                        val nextInfo = if (!atEos) parseStrictAc3Header(pos + frameSize, swapped) else null
                        if (nextInfo == null || nextInfo.sampleRate != info.sampleRate) {
                            isLocked = false
                            pos++
                            continue
                        }
                        lockedSampleRate = info.sampleRate
                        lockedMime = infoMime
                    } else if (!atEos && pos + frameSize + 2 <= bufLen) {
                        val nb0 = buf[pos + frameSize].toInt() and 0xFF
                        val nb1 = buf[pos + frameSize + 1].toInt() and 0xFF
                        val exp0 = if (lockedSwapped) 0x77 else 0x0B
                        val exp1 = if (lockedSwapped) 0x0B else 0x77
                        if (nb0 != exp0 || nb1 != exp1) {
                            isLocked = false
                            pos++
                            continue
                        }
                    }
                }

                if (!formatRefined) {
                    formatRefined = true
                    val bf = baseFormat
                    if (bf != null && (
                            bf.channelCount != info.channelCount ||
                                bf.sampleRate != info.sampleRate ||
                                bf.sampleMimeType != infoMime
                            )
                    ) {
                        val refined = bf.buildUpon()
                            .setSampleMimeType(infoMime)
                            .setChannelCount(info.channelCount)
                            .setSampleRate(info.sampleRate)
                            .setMaxInputSize(5760)
                            .build()
                        baseFormat = refined
                        delegate.format(refined)
                    }
                }

                if (!lockedSwapped) {
                    emitPba.reset(buf, pos + frameSize)
                    emitPba.position = pos
                    delegate.sampleData(emitPba, frameSize)
                } else {
                    if (swapBuf.size < frameSize) {
                        swapBuf = ByteArray(frameSize.coerceAtLeast(swapBuf.size * 2))
                    }
                    var k = 0
                    while (k < frameSize) {
                        swapBuf[k] = buf[pos + k + 1]
                        swapBuf[k + 1] = buf[pos + k]
                        k += 2
                    }
                    emitPba.reset(swapBuf, frameSize)
                    delegate.sampleData(emitPba, frameSize)
                }

                val pts = if (nextPtsUs != C.TIME_UNSET) nextPtsUs else 0L
                delegate.sampleMetadata(pts, C.BUFFER_FLAG_KEY_FRAME, frameSize, 0, null)
                val frameDurUs = (info.sampleCount.toLong() * 1_000_000L) / info.sampleRate.toLong()
                nextPtsUs = pts + frameDurUs
                pos += frameSize
            }

            if (pos > 0) {
                val rem = bufLen - pos
                if (rem > 0) System.arraycopy(buf, pos, buf, 0, rem)
                bufLen = rem
            }

            // Fallback for mislabeled wFormatTag=0x2000 AVI tracks that actually contain MP3 or DTS
            if (!isLocked && !formatRefined && bufLen >= 32768) {
                if (trySwitchMislabeledCodec()) return
                val keep = 8192
                System.arraycopy(buf, bufLen - keep, buf, 0, keep)
                bufLen = keep
            }
        }

        private fun trySwitchMislabeledCodec(): Boolean {
            val bf = baseFormat ?: return false
            val mpegHdr = MpegAudioUtil.Header()
            var p = 0
            val lim = bufLen - 8
            while (p <= lim) {
                val b0 = buf[p].toInt() and 0xFF
                val b1 = buf[p + 1].toInt() and 0xFF
                // Check 2-frame MPEG Audio (MP3/MP2) lock
                if (b0 == 0xFF && (b1 and 0xE0) == 0xE0) {
                    val hInt = (b0 shl 24) or (b1 shl 16) or
                        ((buf[p + 2].toInt() and 0xFF) shl 8) or
                        (buf[p + 3].toInt() and 0xFF)
                    if (mpegHdr.setForHeaderData(hInt) && mpegHdr.frameSize in 24..4096 && p + mpegHdr.frameSize + 4 <= bufLen) {
                        val n0 = buf[p + mpegHdr.frameSize].toInt() and 0xFF
                        val n1 = buf[p + mpegHdr.frameSize + 1].toInt() and 0xFF
                        val nhInt = (n0 shl 24) or (n1 shl 16) or
                            ((buf[p + mpegHdr.frameSize + 2].toInt() and 0xFF) shl 8) or
                            (buf[p + mpegHdr.frameSize + 3].toInt() and 0xFF)
                        val nextHdr = MpegAudioUtil.Header()
                        if (nextHdr.setForHeaderData(nhInt) &&
                            nextHdr.sampleRate == mpegHdr.sampleRate &&
                            nextHdr.mimeType == mpegHdr.mimeType
                        ) {
                            framingActive = false
                            formatRefined = true
                            val updated = bf.buildUpon()
                                .setSampleMimeType(mpegHdr.mimeType ?: MimeTypes.AUDIO_MPEG)
                                .setChannelCount(mpegHdr.channels)
                                .setSampleRate(mpegHdr.sampleRate)
                                .setMaxInputSize(4096)
                                .build()
                            baseFormat = updated
                            delegate.format(updated)
                            val len = bufLen - p
                            emitPba.reset(buf, bufLen)
                            emitPba.position = p
                            delegate.sampleData(emitPba, len)
                            val pts = if (nextPtsUs != C.TIME_UNSET) nextPtsUs else 0L
                            delegate.sampleMetadata(pts, C.BUFFER_FLAG_KEY_FRAME, len, 0, null)
                            bufLen = 0
                            return true
                        }
                    }
                }
                // Check DTS core syncword 0x7F 0xFE 0x80 0x01
                if (b0 == 0x7F && b1 == 0xFE &&
                    (buf[p + 2].toInt() and 0xFF) == 0x80 &&
                    (buf[p + 3].toInt() and 0xFF) == 0x01
                ) {
                    framingActive = false
                    formatRefined = true
                    val updated = bf.buildUpon()
                        .setSampleMimeType(MimeTypes.AUDIO_DTS)
                        .setMaxInputSize(16384)
                        .build()
                    baseFormat = updated
                    delegate.format(updated)
                    val len = bufLen - p
                    emitPba.reset(buf, bufLen)
                    emitPba.position = p
                    delegate.sampleData(emitPba, len)
                    val pts = if (nextPtsUs != C.TIME_UNSET) nextPtsUs else 0L
                    delegate.sampleMetadata(pts, C.BUFFER_FLAG_KEY_FRAME, len, 0, null)
                    bufLen = 0
                    return true
                }
                p++
            }
            return false
        }
    }
}

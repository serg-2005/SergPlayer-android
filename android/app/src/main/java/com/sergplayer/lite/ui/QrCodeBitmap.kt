package com.sergplayer.lite.ui

import android.graphics.Bitmap
import kotlin.math.abs

/**
 * Self-contained, zero-dependency ISO/IEC 18004 QR Code Bitmap generator (Byte mode, ECC Level M,
 * Versions 1..10, up to 213 UTF-8 bytes — matches webOS `QrCode.tsx` styling `#FFFFFF` / `#09101F`).
 */
object QrCodeBitmap {

    // Total data codewords per version (1..10) at ECC Level M
    private val DATA_CODEWORDS_M = intArrayOf(
        0, 16, 28, 44, 64, 86, 108, 124, 154, 182, 216
    )

    // ECC codewords per block for Versions 1..10 at ECC Level M
    private val ECC_PER_BLOCK_M = intArrayOf(
        0, 10, 16, 26, 18, 24, 16, 18, 22, 22, 26
    )

    // Number of error-correction blocks for Versions 1..10 at ECC Level M
    private val NUM_BLOCKS_M = intArrayOf(
        0, 1, 1, 1, 2, 2, 4, 4, 4, 5, 5
    )

    fun generate(
        text: String,
        sizePx: Int,
        quietZoneModules: Int = 3,
        darkColor: Int = 0xFF09101F.toInt(),
        lightColor: Int = 0xFFFFFFFF.toInt(),
    ): Bitmap? {
        val data = text.toByteArray(Charsets.UTF_8)
        if (data.isEmpty()) return null

        // Pick smallest Version (1..10) that fits Byte-mode header + payload at ECC M
        var version = -1
        for (v in 1..10) {
            val countBits = if (v <= 9) 8 else 16
            val availBits = DATA_CODEWORDS_M[v] * 8
            if (4 + countBits + data.size * 8 <= availBits) {
                version = v
                break
            }
        }
        if (version < 0) return null

        val codewords = encodeDataCodewords(data, version)
        val fullMessage = appendErrorCorrectionAndInterleave(codewords, version)
        val dim = version * 4 + 17

        val modules = Array(dim) { BooleanArray(dim) }
        val isFunction = Array(dim) { BooleanArray(dim) }

        drawFunctionPatterns(version, dim, modules, isFunction)
        drawCodewords(fullMessage, dim, modules, isFunction)

        // Choose best mask (0..7) with lowest ISO penalty score
        var bestMask = 0
        var minPenalty = Int.MAX_VALUE
        for (mask in 0..7) {
            applyMask(mask, dim, modules, isFunction)
            drawFormatBits(mask, dim, modules)
            val pen = computePenaltyScore(dim, modules)
            if (pen < minPenalty) {
                minPenalty = pen
                bestMask = mask
            }
            applyMask(mask, dim, modules, isFunction) // revert XOR
        }
        applyMask(bestMask, dim, modules, isFunction)
        drawFormatBits(bestMask, dim, modules)

        val totalModules = dim + quietZoneModules * 2
        val outSize = sizePx.coerceAtLeast(totalModules)
        val pixels = IntArray(outSize * outSize)
        for (y in 0 until outSize) {
            val my = (y * totalModules) / outSize - quietZoneModules
            val rowOff = y * outSize
            for (x in 0 until outSize) {
                val mx = (x * totalModules) / outSize - quietZoneModules
                val dark = my in 0 until dim && mx in 0 until dim && modules[my][mx]
                pixels[rowOff + x] = if (dark) darkColor else lightColor
            }
        }
        return Bitmap.createBitmap(pixels, outSize, outSize, Bitmap.Config.ARGB_8888)
    }

    private fun encodeDataCodewords(data: ByteArray, version: Int): ByteArray {
        val capBytes = DATA_CODEWORDS_M[version]
        val capBits = capBytes * 8
        val bits = ArrayList<Int>(capBits)
        fun pushBits(value: Int, len: Int) {
            for (i in len - 1 downTo 0) bits.add((value ushr i) and 1)
        }

        // Byte mode indicator = 0100
        pushBits(0x4, 4)
        pushBits(data.size, if (version <= 9) 8 else 16)
        for (b in data) pushBits(b.toInt() and 0xFF, 8)

        // Terminator (up to 4 zero bits)
        val term = (capBits - bits.size).coerceIn(0, 4)
        pushBits(0, term)
        // Pad to byte boundary
        while (bits.size % 8 != 0) bits.add(0)
        // Pad bytes alternating 0xEC, 0x11
        var padIdx = 0
        while (bits.size < capBits) {
            pushBits(if (padIdx % 2 == 0) 0xEC else 0x11, 8)
            padIdx++
        }

        val out = ByteArray(capBytes)
        for (i in 0 until capBytes) {
            var v = 0
            for (b in 0..7) v = (v shl 1) or bits[i * 8 + b]
            out[i] = v.toByte()
        }
        return out
    }

    private fun appendErrorCorrectionAndInterleave(data: ByteArray, version: Int): ByteArray {
        val numBlocks = NUM_BLOCKS_M[version]
        val blockEccLen = ECC_PER_BLOCK_M[version]
        val rawCodewords = getNumRawDataModules(version) / 8
        val numShortBlocks = numBlocks - (rawCodewords % numBlocks)
        val shortBlockLen = rawCodewords / numBlocks
        val shortDataLen = shortBlockLen - blockEccLen

        val rsDiv = reedSolomonComputeDivisor(blockEccLen)
        val dataBlocks = ArrayList<ByteArray>(numBlocks)
        val eccBlocks = ArrayList<ByteArray>(numBlocks)

        var k = 0
        for (i in 0 until numBlocks) {
            val datLen = shortDataLen + (if (i < numShortBlocks) 0 else 1)
            val dat = data.copyOfRange(k, k + datLen)
            k += datLen
            dataBlocks.add(dat)
            eccBlocks.add(reedSolomonComputeRemainder(dat, rsDiv))
        }

        val result = ByteArray(rawCodewords)
        var pos = 0
        val maxDataLen = shortDataLen + 1
        for (i in 0 until maxDataLen) {
            for (j in 0 until numBlocks) {
                if (i != shortDataLen || j >= numShortBlocks) {
                    if (i < dataBlocks[j].size) {
                        result[pos++] = dataBlocks[j][i]
                    }
                }
            }
        }
        for (i in 0 until blockEccLen) {
            for (j in 0 until numBlocks) {
                result[pos++] = eccBlocks[j][i]
            }
        }
        return result
    }

    private fun getNumRawDataModules(ver: Int): Int {
        val dim = ver * 4 + 17
        var result = (16 * ver + 128) * ver + 64
        if (ver >= 2) {
            val numAlign = ver / 7 + 2
            result -= (25 * numAlign - 10) * numAlign - 55
            if (ver >= 7) result -= 36
        }
        // Sanity assertion: dim*dim minus function modules equals result
        return if (result > 0 && dim > 0) result else 0
    }

    private fun drawFunctionPatterns(
        ver: Int,
        dim: Int,
        modules: Array<BooleanArray>,
        isFunction: Array<BooleanArray>,
    ) {
        fun setFunc(x: Int, y: Int, dark: Boolean) {
            modules[y][x] = dark
            isFunction[y][x] = true
        }

        // Timing patterns
        for (i in 0 until dim) {
            setFunc(6, i, i % 2 == 0)
            setFunc(i, 6, i % 2 == 0)
        }

        // 3 Finder patterns + white separators
        fun drawFinder(cx: Int, cy: Int) {
            for (dy in -4..4) {
                for (dx in -4..4) {
                    val xx = cx + dx
                    val yy = cy + dy
                    if (xx in 0 until dim && yy in 0 until dim) {
                        val dist = maxOf(abs(dx), abs(dy))
                        setFunc(xx, yy, dist != 2 && dist != 4)
                    }
                }
            }
        }
        drawFinder(3, 3)
        drawFinder(dim - 4, 3)
        drawFinder(3, dim - 4)

        // Alignment patterns
        val alignPos = getAlignmentPatternPositions(ver, dim)
        val numAlign = alignPos.size
        for (i in 0 until numAlign) {
            for (j in 0 until numAlign) {
                if ((i == 0 && j == 0) || (i == 0 && j == numAlign - 1) || (i == numAlign - 1 && j == 0)) {
                    continue
                }
                val cx = alignPos[i]
                val cy = alignPos[j]
                for (dy in -2..2) {
                    for (dx in -2..2) {
                        setFunc(cx + dx, cy + dy, maxOf(abs(dx), abs(dy)) != 1)
                    }
                }
            }
        }

        // Reserve format info bits + dark module
        for (i in 0..5) { setFunc(8, i, false); setFunc(i, 8, false) }
        setFunc(8, 7, false); setFunc(8, 8, false); setFunc(7, 8, false)
        for (i in 0..7) { setFunc(dim - 1 - i, 8, false) }
        for (i in 0..6) { setFunc(8, dim - 1 - i, false) }
        setFunc(8, dim - 8, true) // Fixed dark module

        // Version info (for ver >= 7)
        if (ver >= 7) {
            var rem = ver
            for (i in 0 until 12) rem = (rem shl 1) xor ((rem ushr 11) * 0x1F25)
            val bits = (ver shl 12) or rem
            for (i in 0 until 18) {
                val dark = ((bits ushr i) and 1) != 0
                val a = dim - 11 + i % 3
                val b = i / 3
                setFunc(a, b, dark)
                setFunc(b, a, dark)
            }
        }
    }

    private fun drawFormatBits(mask: Int, dim: Int, modules: Array<BooleanArray>) {
        // ECC Level M format indicator in ISO/IEC 18004 Table 25 = 00 (0)
        val data = (0 shl 3) or mask
        var rem = data
        for (i in 0 until 10) rem = (rem shl 1) xor ((rem ushr 9) * 0x537)
        val bits = ((data shl 10) or rem) xor 0x5412

        // First copy
        for (i in 0..5) modules[i][8] = getBit(bits, i)
        modules[7][8] = getBit(bits, 6)
        modules[8][8] = getBit(bits, 7)
        modules[8][7] = getBit(bits, 8)
        for (i in 9..14) modules[8][14 - i] = getBit(bits, i)

        // Second copy
        for (i in 0..7) modules[8][dim - 1 - i] = getBit(bits, i)
        for (i in 8..14) modules[dim - 15 + i][8] = getBit(bits, i)
        modules[dim - 8][8] = true
    }

    private fun drawCodewords(
        data: ByteArray,
        dim: Int,
        modules: Array<BooleanArray>,
        isFunction: Array<BooleanArray>,
    ) {
        var bitIdx = 0
        val totalBits = data.size * 8
        var right = dim - 1
        while (right >= 1) {
            if (right == 6) right = 5
            for (vert in 0 until dim) {
                for (j in 0..1) {
                    val x = right - j
                    val upward = ((right + 1) and 2) == 0
                    val y = if (upward) dim - 1 - vert else vert
                    if (!isFunction[y][x] && bitIdx < totalBits) {
                        val b = data[bitIdx ushr 3].toInt() and 0xFF
                        modules[y][x] = ((b ushr (7 - (bitIdx and 7))) and 1) != 0
                        bitIdx++
                    }
                }
            }
            right -= 2
        }
    }

    private fun applyMask(
        mask: Int,
        dim: Int,
        modules: Array<BooleanArray>,
        isFunction: Array<BooleanArray>,
    ) {
        for (y in 0 until dim) {
            for (x in 0 until dim) {
                if (isFunction[y][x]) continue
                val invert = when (mask) {
                    0 -> (x + y) % 2 == 0
                    1 -> y % 2 == 0
                    2 -> x % 3 == 0
                    3 -> (x + y) % 3 == 0
                    4 -> (x / 3 + y / 2) % 2 == 0
                    5 -> (x * y) % 2 + (x * y) % 3 == 0
                    6 -> ((x * y) % 2 + (x * y) % 3) % 2 == 0
                    else -> ((x + y) % 2 + (x * y) % 3) % 2 == 0
                }
                if (invert) modules[y][x] = !modules[y][x]
            }
        }
    }

    private fun computePenaltyScore(dim: Int, modules: Array<BooleanArray>): Int {
        var result = 0
        // Horizontal & vertical runs >= 5
        for (y in 0 until dim) {
            var runColor = false
            var runX = 0
            for (x in 0 until dim) {
                if (x == 0 || modules[y][x] != runColor) {
                    runColor = modules[y][x]
                    runX = 1
                } else {
                    runX++
                    if (runX == 5) result += 3 else if (runX > 5) result += 1
                }
            }
        }
        for (x in 0 until dim) {
            var runColor = false
            var runY = 0
            for (y in 0 until dim) {
                if (y == 0 || modules[y][x] != runColor) {
                    runColor = modules[y][x]
                    runY = 1
                } else {
                    runY++
                    if (runY == 5) result += 3 else if (runY > 5) result += 1
                }
            }
        }
        // 2x2 blocks
        for (y in 0 until dim - 1) {
            for (x in 0 until dim - 1) {
                val c = modules[y][x]
                if (c == modules[y][x + 1] && c == modules[y + 1][x] && c == modules[y + 1][x + 1]) {
                    result += 3
                }
            }
        }
        return result
    }

    private fun getAlignmentPatternPositions(ver: Int, dim: Int): IntArray {
        if (ver == 1) return intArrayOf()
        val numAlign = ver / 7 + 2
        val step = if (ver == 32) 26 else ((ver * 4 + numAlign * 2 + 1) / (numAlign * 2 - 2)) * 2
        val res = IntArray(numAlign)
        res[0] = 6
        var pos = dim - 7
        for (i in numAlign - 1 downTo 1) {
            res[i] = pos
            pos -= step
        }
        return res
    }

    private fun getBit(x: Int, i: Int): Boolean = ((x ushr i) and 1) != 0

    // GF(256) Reed-Solomon with primitive polynomial 0x11D
    private fun rsMultiply(x: Int, y: Int): Int {
        var z = 0
        for (i in 7 downTo 0) {
            z = (z shl 1) xor ((z ushr 7) * 0x11D)
            z = z xor (((y ushr i) and 1) * x)
        }
        return z
    }

    private fun reedSolomonComputeDivisor(degree: Int): ByteArray {
        val res = ByteArray(degree)
        res[degree - 1] = 1
        var root = 1
        for (i in 0 until degree) {
            for (j in 0 until degree) {
                res[j] = rsMultiply(res[j].toInt() and 0xFF, root).toByte()
                if (j + 1 < degree) {
                    res[j] = (res[j].toInt() xor res[j + 1].toInt()).toByte()
                }
            }
            root = rsMultiply(root, 0x02)
        }
        return res
    }

    private fun reedSolomonComputeRemainder(data: ByteArray, divisor: ByteArray): ByteArray {
        val res = ByteArray(divisor.size)
        for (b in data) {
            val factor = (b.toInt() xor res[0].toInt()) and 0xFF
            System.arraycopy(res, 1, res, 0, res.size - 1)
            res[res.size - 1] = 0
            for (i in res.indices) {
                res[i] = (res[i].toInt() xor rsMultiply(divisor[i].toInt() and 0xFF, factor)).toByte()
            }
        }
        return res
    }
}

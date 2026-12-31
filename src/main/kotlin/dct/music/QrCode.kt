package dct.music

import java.io.ByteArrayOutputStream
import java.nio.charset.StandardCharsets
import java.util.zip.CRC32
import java.util.zip.Deflater

/**
 * Dependency-free QR Code generator (Byte mode, ECC Level L, Versions 1..10, up to 271 bytes)
 * with built-in grayscale PNG encoder so CSWeb TV's headless `BitmapFactory.decodeByteArray`
 * renders crisp QR codes on LG webOS TVs without any third-party library.
 */
object QrCode {

    // ECC Level L parameters indexed by version (1..10):
    // [totalCodewords, ecPerBlock, g1Blocks, g1Data, g2Blocks, g2Data]
    private val VERSION_PARAMS = arrayOf(
        intArrayOf(0),
        intArrayOf(26, 7, 1, 19, 0, 0),     // v1: 19 data bytes (max 17 payload)
        intArrayOf(44, 10, 1, 34, 0, 0),    // v2: 34 data bytes
        intArrayOf(70, 15, 1, 55, 0, 0),    // v3: 55 data bytes
        intArrayOf(100, 20, 1, 80, 0, 0),   // v4: 80 data bytes
        intArrayOf(134, 26, 1, 108, 0, 0),  // v5: 108 data bytes
        intArrayOf(172, 18, 2, 68, 0, 0),   // v6: 136 data bytes
        intArrayOf(196, 20, 2, 78, 0, 0),   // v7: 156 data bytes
        intArrayOf(242, 24, 2, 97, 0, 0),   // v8: 194 data bytes
        intArrayOf(292, 30, 2, 116, 0, 0),  // v9: 232 data bytes
        intArrayOf(346, 18, 2, 68, 2, 69),  // v10: 274 data bytes
    )

    private val ALIGNMENT_POS = arrayOf(
        intArrayOf(),
        intArrayOf(),
        intArrayOf(6, 18),
        intArrayOf(6, 22),
        intArrayOf(6, 26),
        intArrayOf(6, 30),
        intArrayOf(6, 34),
        intArrayOf(6, 22, 38),
        intArrayOf(6, 24, 42),
        intArrayOf(6, 26, 46),
        intArrayOf(6, 28, 50),
    )

    // Precomputed GF(256) exp/log tables with primitive polynomial 0x11D
    private val GF_EXP = IntArray(512)
    private val GF_LOG = IntArray(256)

    init {
        var x = 1
        for (i in 0 until 255) {
            GF_EXP[i] = x
            GF_LOG[x] = i
            x = x shl 1
            if (x and 0x100 != 0) x = x xor 0x11D
        }
        for (i in 255 until 512) GF_EXP[i] = GF_EXP[i - 255]
    }

    /** Encodes [text] (UTF-8) into a square boolean matrix (true = dark module). */
    fun encodeMatrix(text: String): Array<BooleanArray> {
        val data = text.toByteArray(StandardCharsets.UTF_8)
        var version = 0
        for (v in 1..10) {
            val p = VERSION_PARAMS[v]
            val dataCap = p[2] * p[3] + p[4] * p[5]
            val lenBits = if (v <= 9) 8 else 16
            val maxBytes = (dataCap * 8 - 4 - lenBits) / 8
            if (data.size <= maxBytes) {
                version = v
                break
            }
        }
        require(version > 0) { "QR payload too long (${data.size} bytes; max ~271)" }

        val p = VERSION_PARAMS[version]
        val ecLen = p[1]
        val g1Blocks = p[2]
        val g1Data = p[3]
        val g2Blocks = p[4]
        val g2Data = p[5]
        val totalData = g1Blocks * g1Data + g2Blocks * g2Data

        // Build bit stream: Byte mode (0100) + length + bytes + terminator + pad bytes
        val bits = ArrayList<Int>(totalData * 8)
        fun pushBits(value: Int, count: Int) {
            for (i in count - 1 downTo 0) bits.add((value ushr i) and 1)
        }
        pushBits(0b0100, 4)
        pushBits(data.size, if (version <= 9) 8 else 16)
        for (b in data) pushBits(b.toInt() and 0xFF, 8)
        val terminator = minOf(4, totalData * 8 - bits.size)
        repeat(terminator) { bits.add(0) }
        while (bits.size % 8 != 0) bits.add(0)
        val codewords = ByteArray(totalData)
        for (i in 0 until bits.size / 8) {
            var v = 0
            for (b in 0 until 8) v = (v shl 1) or bits[i * 8 + b]
            codewords[i] = v.toByte()
        }
        var padIdx = 0
        for (i in bits.size / 8 until totalData) {
            codewords[i] = (if (padIdx % 2 == 0) 0xEC else 0x11).toByte()
            padIdx++
        }

        // Split into RS blocks and compute EC codewords
        val dataBlocks = ArrayList<ByteArray>()
        val ecBlocks = ArrayList<ByteArray>()
        var offset = 0
        repeat(g1Blocks) {
            val blk = codewords.copyOfRange(offset, offset + g1Data)
            offset += g1Data
            dataBlocks.add(blk)
            ecBlocks.add(rsRemainder(blk, ecLen))
        }
        repeat(g2Blocks) {
            val blk = codewords.copyOfRange(offset, offset + g2Data)
            offset += g2Data
            dataBlocks.add(blk)
            ecBlocks.add(rsRemainder(blk, ecLen))
        }

        // Interleave codewords
        val interleaved = ByteArray(p[0])
        var pos = 0
        val maxDataLen = maxOf(g1Data, g2Data)
        for (i in 0 until maxDataLen) {
            for (blk in dataBlocks) if (i < blk.size) interleaved[pos++] = blk[i]
        }
        for (i in 0 until ecLen) {
            for (blk in ecBlocks) if (i < blk.size) interleaved[pos++] = blk[i]
        }

        val size = 17 + version * 4
        val modules = Array(size) { BooleanArray(size) }
        val isFunc = Array(size) { BooleanArray(size) }

        fun setFunc(r: Int, c: Int, dark: Boolean) {
            modules[r][c] = dark
            isFunc[r][c] = true
        }

        // Finder patterns + separators
        fun drawFinder(top: Int, left: Int) {
            for (dr in -1..7) {
                for (dc in -1..7) {
                    val r = top + dr
                    val c = left + dc
                    if (r !in 0 until size || c !in 0 until size) continue
                    val dark = dr in 0..6 && dc in 0..6 && (
                        dr == 0 || dr == 6 || dc == 0 || dc == 6 ||
                            (dr in 2..4 && dc in 2..4)
                        )
                    setFunc(r, c, dark)
                }
            }
        }
        drawFinder(0, 0)
        drawFinder(0, size - 7)
        drawFinder(size - 7, 0)

        // Alignment patterns
        val align = ALIGNMENT_POS[version]
        for (ar in align) {
            for (ac in align) {
                if ((ar == 6 && ac == 6) || (ar == 6 && ac == size - 7) || (ar == size - 7 && ac == 6)) continue
                for (dr in -2..2) {
                    for (dc in -2..2) {
                        val dark = maxOf(kotlin.math.abs(dr), kotlin.math.abs(dc)) != 1
                        setFunc(ar + dr, ac + dc, dark)
                    }
                }
            }
        }

        // Timing patterns
        for (i in 8 until size - 8) {
            if (!isFunc[6][i]) setFunc(6, i, i % 2 == 0)
            if (!isFunc[i][6]) setFunc(i, 6, i % 2 == 0)
        }

        // Dark module
        setFunc(size - 8, 8, true)

        // Reserve format info
        for (i in 0..8) {
            if (i != 6) {
                isFunc[8][i] = true
                isFunc[i][8] = true
            }
        }
        for (i in 0..7) {
            isFunc[8][size - 1 - i] = true
            if (i < 7) isFunc[size - 1 - i][8] = true
        }

        // Reserve version info (v >= 7)
        if (version >= 7) {
            val vBits = bchVersion(version)
            for (i in 0 until 18) {
                val dark = ((vBits ushr i) and 1) != 0
                val a = size - 11 + (i % 3)
                val b = i / 3
                setFunc(a, b, dark)
                setFunc(b, a, dark)
            }
        }

        // Zig-zag data placement
        var bitIdx = 0
        val totalBits = interleaved.size * 8
        var up = true
        var col = size - 1
        while (col > 0) {
            if (col == 6) col--
            for (step in 0 until size) {
                val r = if (up) size - 1 - step else step
                for (dc in 0..1) {
                    val c = col - dc
                    if (isFunc[r][c]) continue
                    val dark = if (bitIdx < totalBits) {
                        ((interleaved[bitIdx ushr 3].toInt() ushr (7 - (bitIdx and 7))) and 1) != 0
                    } else false
                    modules[r][c] = dark
                    bitIdx++
                }
            }
            up = !up
            col -= 2
        }

        // Pick best mask (0..7) by penalty score
        var bestMask = 0
        var bestPenalty = Int.MAX_VALUE
        var bestMatrix = modules
        for (mask in 0..7) {
            val cand = Array(size) { r ->
                BooleanArray(size) { c ->
                    if (isFunc[r][c]) modules[r][c]
                    else modules[r][c] xor maskBit(mask, r, c)
                }
            }
            applyFormat(cand, mask)
            val pen = penaltyScore(cand)
            if (pen < bestPenalty) {
                bestPenalty = pen
                bestMask = mask
                bestMatrix = cand
            }
        }
        return bestMatrix
    }

    /** Renders a high-contrast QR PNG (grayscale 8-bit) ready for Android BitmapFactory / CSWeb TV. */
    fun encodePng(text: String, scale: Int = 8, quietZoneModules: Int = 4): ByteArray {
        val m = encodeMatrix(text)
        val n = m.size
        val dim = (n + quietZoneModules * 2) * scale
        val raw = ByteArray(dim * (dim + 1)) // filter byte 0 per row
        var idx = 0
        for (y in 0 until dim) {
            raw[idx++] = 0
            val my = (y / scale) - quietZoneModules
            for (x in 0 until dim) {
                val mx = (x / scale) - quietZoneModules
                val dark = my in 0 until n && mx in 0 until n && m[my][mx]
                raw[idx++] = if (dark) 0x00.toByte() else 0xFF.toByte()
            }
        }

        val deflater = Deflater(Deflater.DEFAULT_COMPRESSION)
        deflater.setInput(raw)
        deflater.finish()
        val idat = ByteArrayOutputStream()
        val buf = ByteArray(4096)
        while (!deflater.finished()) {
            val count = deflater.deflate(buf)
            idat.write(buf, 0, count)
        }
        deflater.end()

        val ihdr = ByteArrayOutputStream().apply {
            writeIntBe(this, dim)
            writeIntBe(this, dim)
            write(8) // bit depth 8
            write(0) // grayscale
            write(0) // deflate
            write(0) // filter
            write(0) // non-interlaced
        }.toByteArray()

        val png = ByteArrayOutputStream()
        png.write(byteArrayOf(0x89.toByte(), 'P'.code.toByte(), 'N'.code.toByte(), 'G'.code.toByte(), 0x0D, 0x0A, 0x1A, 0x0A))
        writeChunk(png, "IHDR", ihdr)
        writeChunk(png, "IDAT", idat.toByteArray())
        writeChunk(png, "IEND", ByteArray(0))
        return png.toByteArray()
    }

    private fun maskBit(mask: Int, r: Int, c: Int): Boolean = when (mask) {
        0 -> (r + c) % 2 == 0
        1 -> r % 2 == 0
        2 -> c % 3 == 0
        3 -> (r + c) % 3 == 0
        4 -> (r / 2 + c / 3) % 2 == 0
        5 -> (r * c) % 2 + (r * c) % 3 == 0
        6 -> ((r * c) % 2 + (r * c) % 3) % 2 == 0
        else -> ((r + c) % 2 + (r * c) % 3) % 2 == 0
    }

    private fun applyFormat(m: Array<BooleanArray>, mask: Int) {
        val size = m.size
        // ECC Level L indicator = 01
        val data = (0b01 shl 3) or mask
        var rem = data shl 10
        val poly = 0b10100110111
        for (i in 4 downTo 0) {
            if ((rem and (1 shl (i + 10))) != 0) rem = rem xor (poly shl i)
        }
        val bits = ((data shl 10) or rem) xor 0b101010000010010
        for (i in 0..5) m[8][i] = ((bits ushr (14 - i)) and 1) != 0
        m[8][7] = ((bits ushr 8) and 1) != 0
        m[8][8] = ((bits ushr 7) and 1) != 0
        m[7][8] = ((bits ushr 6) and 1) != 0
        for (i in 0..5) m[5 - i][8] = ((bits ushr (5 - i)) and 1) != 0
        for (i in 0..6) m[size - 1 - i][8] = ((bits ushr (14 - i)) and 1) != 0
        for (i in 0..7) m[8][size - 8 + i] = ((bits ushr (7 - i)) and 1) != 0
    }

    private fun bchVersion(version: Int): Int {
        var rem = version shl 12
        val poly = 0b1111100100101
        for (i in 5 downTo 0) {
            if ((rem and (1 shl (i + 12))) != 0) rem = rem xor (poly shl i)
        }
        return (version shl 12) or rem
    }

    private fun rsRemainder(data: ByteArray, ecLen: Int): ByteArray {
        val gen = rsGenerator(ecLen)
        val res = IntArray(ecLen)
        for (b in data) {
            val factor = (b.toInt() and 0xFF) xor res[0]
            System.arraycopy(res, 1, res, 0, ecLen - 1)
            res[ecLen - 1] = 0
            if (factor != 0) {
                for (j in 0 until ecLen) {
                    res[j] = res[j] xor gfMul(gen[j], factor)
                }
            }
        }
        return ByteArray(ecLen) { res[it].toByte() }
    }

    private fun rsGenerator(degree: Int): IntArray {
        var poly = intArrayOf(1)
        for (i in 0 until degree) {
            val next = IntArray(poly.size + 1)
            val root = GF_EXP[i]
            for (j in poly.indices) {
                next[j] = next[j] xor poly[j]
                next[j + 1] = next[j + 1] xor gfMul(poly[j], root)
            }
            poly = next
        }
        return poly.copyOfRange(1, poly.size)
    }

    private fun gfMul(a: Int, b: Int): Int =
        if (a == 0 || b == 0) 0 else GF_EXP[GF_LOG[a] + GF_LOG[b]]

    private fun penaltyScore(m: Array<BooleanArray>): Int {
        val n = m.size
        var score = 0
        for (r in 0 until n) {
            var run = 1
            for (c in 1 until n) {
                if (m[r][c] == m[r][c - 1]) run++ else {
                    if (run >= 5) score += 3 + (run - 5)
                    run = 1
                }
            }
            if (run >= 5) score += 3 + (run - 5)
        }
        for (c in 0 until n) {
            var run = 1
            for (r in 1 until n) {
                if (m[r][c] == m[r - 1][c]) run++ else {
                    if (run >= 5) score += 3 + (run - 5)
                    run = 1
                }
            }
            if (run >= 5) score += 3 + (run - 5)
        }
        for (r in 0 until n - 1) {
            for (c in 0 until n - 1) {
                val v = m[r][c]
                if (m[r][c + 1] == v && m[r + 1][c] == v && m[r + 1][c + 1] == v) score += 3
            }
        }
        return score
    }

    private fun writeChunk(out: ByteArrayOutputStream, type: String, data: ByteArray) {
        writeIntBe(out, data.size)
        val tBytes = type.toByteArray(StandardCharsets.US_ASCII)
        out.write(tBytes)
        out.write(data)
        val crc = CRC32()
        crc.update(tBytes)
        crc.update(data)
        writeIntBe(out, crc.value.toInt())
    }

    private fun writeIntBe(out: ByteArrayOutputStream, v: Int) {
        out.write((v ushr 24) and 0xFF)
        out.write((v ushr 16) and 0xFF)
        out.write((v ushr 8) and 0xFF)
        out.write(v and 0xFF)
    }
}

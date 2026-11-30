package com.nexustools.kphp.extensions.gd

/**
 * Pure-Kotlin CRC-32, Adler-32, and RFC 1950/1951 zlib deflate & inflate codec used by PNG encoding/decoding.
 */
object GdZlibCodec {
    private val CRC32_TABLE = IntArray(256).apply {
        for (i in 0 until 256) {
            var c = i
            for (k in 0 until 8) {
                c = if ((c and 1) != 0) (0xEDB88320.toInt() xor (c ushr 1)) else (c ushr 1)
            }
            this[i] = c
        }
    }

    fun crc32(data: ByteArray, offset: Int = 0, length: Int = data.size - offset): Int {
        var crc = 0xFFFFFFFF.toInt()
        for (i in offset until (offset + length)) {
            crc = CRC32_TABLE[(crc xor (data[i].toInt() and 0xFF)) and 0xFF] xor (crc ushr 8)
        }
        return crc xor 0xFFFFFFFF.toInt()
    }

    fun adler32(data: ByteArray): Int {
        var s1 = 1L
        var s2 = 0L
        for (b in data) {
            s1 = (s1 + (b.toInt() and 0xFF)) % 65521L
            s2 = (s2 + s1) % 65521L
        }
        return ((s2 shl 16) or s1).toInt()
    }

    fun deflateZlib(raw: ByteArray): ByteArray {
        val out = ArrayList<Byte>(raw.size + 64)
        // Zlib header: CMF=0x78 (deflate, 32K window), FLG=0x01 (no dict, check bits valid: 0x7801 % 31 == 0)
        out.add(0x78)
        out.add(0x01)

        val bw = BitWriter(out)
        // Compress using fixed Huffman + simple hash-chained LZ77
        bw.writeBits(1, 1) // BFINAL = 1
        bw.writeBits(1, 2) // BTYPE = 01 (fixed Huffman)

        val head = IntArray(32768) { -1 }
        val prev = IntArray(raw.size) { -1 }
        var pos = 0
        while (pos < raw.size) {
            var bestLen = 0
            var bestDist = 0
            if (pos + 3 <= raw.size) {
                val h = (((raw[pos].toInt() and 0xFF) shl 10) xor
                    ((raw[pos + 1].toInt() and 0xFF) shl 5) xor
                    (raw[pos + 2].toInt() and 0xFF)) and 0x7FFF
                var cand = head[h]
                prev[pos] = cand
                head[h] = pos
                var checks = 0
                val minPos = maxOf(0, pos - 32768)
                while (cand >= minPos && checks++ < 32) {
                    val dist = pos - cand
                    if (dist in 1..32768 && raw[cand] == raw[pos] && raw[cand + 1] == raw[pos + 1] && raw[cand + 2] == raw[pos + 2]) {
                        var len = 3
                        val maxLen = minOf(258, raw.size - pos)
                        while (len < maxLen && raw[cand + len] == raw[pos + len]) {
                            len++
                        }
                        if (len > bestLen) {
                            bestLen = len
                            bestDist = dist
                            if (len == 258) break
                        }
                    }
                    cand = prev[cand]
                }
            }
            if (bestLen >= 3) {
                emitFixedLength(bw, bestLen)
                emitFixedDist(bw, bestDist)
                val endMatch = pos + bestLen
                var p = pos + 1
                while (p < endMatch && p + 3 <= raw.size) {
                    val h2 = (((raw[p].toInt() and 0xFF) shl 10) xor
                        ((raw[p + 1].toInt() and 0xFF) shl 5) xor
                        (raw[p + 2].toInt() and 0xFF)) and 0x7FFF
                    prev[p] = head[h2]
                    head[h2] = p
                    p++
                }
                pos = endMatch
            } else {
                emitFixedLiteral(bw, raw[pos].toInt() and 0xFF)
                pos++
            }
        }
        emitFixedLiteral(bw, 256) // end-of-block
        bw.flushByte()

        val adler = adler32(raw)
        out.add(((adler ushr 24) and 0xFF).toByte())
        out.add(((adler ushr 16) and 0xFF).toByte())
        out.add(((adler ushr 8) and 0xFF).toByte())
        out.add((adler and 0xFF).toByte())
        return out.toByteArray()
    }

    fun inflateZlib(zlib: ByteArray): ByteArray {
        if (zlib.size < 6) throw IllegalArgumentException("Truncated zlib stream")
        val cmf = zlib[0].toInt() and 0xFF
        val flg = zlib[1].toInt() and 0xFF
        if ((cmf and 0x0F) != 8 || ((cmf shl 8) or flg) % 31 != 0) {
            throw IllegalArgumentException("Invalid zlib header")
        }
        var startOff = 2
        if ((flg and 0x20) != 0) startOff += 4 // FDICT

        val br = BitReader(zlib, startOff)
        val out = ArrayList<Byte>(zlib.size * 2)
        var bfinal: Int
        do {
            bfinal = br.readBits(1)
            val btype = br.readBits(2)
            when (btype) {
                0 -> {
                    br.alignToByte()
                    val len = br.readUInt16LE()
                    val nlen = br.readUInt16LE()
                    if ((len xor 0xFFFF) != nlen) throw IllegalArgumentException("Corrupt stored block length")
                    for (i in 0 until len) out.add(br.readByte().toByte())
                }
                1 -> {
                    inflateHuffmanBlock(br, FIXED_LIT_TREE, FIXED_DIST_TREE, out)
                }
                2 -> {
                    val (litTree, distTree) = readDynamicTrees(br)
                    inflateHuffmanBlock(br, litTree, distTree, out)
                }
                else -> throw IllegalArgumentException("Invalid deflate block type $btype")
            }
        } while (bfinal == 0)

        return out.toByteArray()
    }

    private class BitWriter(private val out: MutableList<Byte>) {
        private var bitBuf = 0
        private var bitCount = 0

        fun writeBits(value: Int, count: Int) {
            bitBuf = bitBuf or (value shl bitCount)
            bitCount += count
            while (bitCount >= 8) {
                out.add((bitBuf and 0xFF).toByte())
                bitBuf = bitBuf ushr 8
                bitCount -= 8
            }
        }

        fun writeBitsReversed(code: Int, length: Int) {
            var rev = 0
            var c = code
            for (i in 0 until length) {
                rev = (rev shl 1) or (c and 1)
                c = c ushr 1
            }
            writeBits(rev, length)
        }

        fun flushByte() {
            if (bitCount > 0) {
                out.add((bitBuf and 0xFF).toByte())
                bitBuf = 0
                bitCount = 0
            }
        }
    }

    private fun emitFixedLiteral(bw: BitWriter, sym: Int) {
        when {
            sym <= 143 -> bw.writeBitsReversed(0x30 + sym, 8)
            sym <= 255 -> bw.writeBitsReversed(0x190 + (sym - 144), 9)
            sym <= 279 -> bw.writeBitsReversed(sym - 256, 7)
            else -> bw.writeBitsReversed(0xC0 + (sym - 280), 8)
        }
    }

    private val LEN_BASE = intArrayOf(
        3, 4, 5, 6, 7, 8, 9, 10, 11, 13, 15, 17, 19, 23, 27, 31,
        35, 43, 51, 59, 67, 83, 99, 115, 131, 163, 195, 227, 258
    )
    private val LEN_EXTRA = intArrayOf(
        0, 0, 0, 0, 0, 0, 0, 0, 1, 1, 1, 1, 2, 2, 2, 2,
        3, 3, 3, 3, 4, 4, 4, 4, 5, 5, 5, 5, 0
    )
    private val DIST_BASE = intArrayOf(
        1, 2, 3, 4, 5, 7, 9, 13, 17, 25, 33, 49, 65, 97, 129, 193,
        257, 385, 513, 769, 1025, 1537, 2049, 3073, 4097, 6145, 8193, 12289, 16385, 24577
    )
    private val DIST_EXTRA = intArrayOf(
        0, 0, 0, 0, 1, 1, 2, 2, 3, 3, 4, 4, 5, 5, 6, 6,
        7, 7, 8, 8, 9, 9, 10, 10, 11, 11, 12, 12, 13, 13
    )

    private fun emitFixedLength(bw: BitWriter, length: Int) {
        var idx = LEN_BASE.size - 1
        while (idx > 0 && LEN_BASE[idx] > length) idx--
        emitFixedLiteral(bw, 257 + idx)
        val extra = LEN_EXTRA[idx]
        if (extra > 0) bw.writeBits(length - LEN_BASE[idx], extra)
    }

    private fun emitFixedDist(bw: BitWriter, dist: Int) {
        var idx = DIST_BASE.size - 1
        while (idx > 0 && DIST_BASE[idx] > dist) idx--
        bw.writeBitsReversed(idx, 5)
        val extra = DIST_EXTRA[idx]
        if (extra > 0) bw.writeBits(dist - DIST_BASE[idx], extra)
    }

    private class BitReader(private val data: ByteArray, private var bytePos: Int) {
        private var bitBuf = 0
        private var bitCount = 0

        fun readBits(count: Int): Int {
            while (bitCount < count) {
                val b = if (bytePos < data.size) (data[bytePos++].toInt() and 0xFF) else throw IllegalArgumentException("Unexpected EOF in deflate")
                bitBuf = bitBuf or (b shl bitCount)
                bitCount += 8
            }
            val res = bitBuf and ((1 shl count) - 1)
            bitBuf = bitBuf ushr count
            bitCount -= count
            return res
        }

        fun alignToByte() {
            bitBuf = 0
            bitCount = 0
        }

        fun readByte(): Int {
            alignToByte()
            if (bytePos >= data.size) throw IllegalArgumentException("Unexpected EOF")
            return data[bytePos++].toInt() and 0xFF
        }

        fun readUInt16LE(): Int {
            val lo = readByte()
            val hi = readByte()
            return lo or (hi shl 8)
        }
    }

    private class HuffmanTree(lengths: IntArray) {
        private val maxBits: Int
        private val table: IntArray // (symbol shl 5) | bitLen, or -1

        init {
            val maxB = (lengths.maxOrNull() ?: 0).coerceAtLeast(1)
            maxBits = maxB
            val blCount = IntArray(maxB + 1)
            for (l in lengths) if (l > 0) blCount[l]++
            val nextCode = IntArray(maxB + 1)
            var code = 0
            for (bits in 1..maxB) {
                code = (code + blCount[bits - 1]) shl 1
                nextCode[bits] = code
            }
            val size = 1 shl maxB
            table = IntArray(size) { -1 }
            for (sym in lengths.indices) {
                val len = lengths[sym]
                if (len == 0) continue
                val c = nextCode[len]++
                var rev = 0
                var tmp = c
                for (b in 0 until len) {
                    rev = (rev shl 1) or (tmp and 1)
                    tmp = tmp ushr 1
                }
                val step = 1 shl len
                var idx = rev
                val entry = (sym shl 5) or len
                while (idx < size) {
                    table[idx] = entry
                    idx += step
                }
            }
        }

        fun decode(br: BitReader): Int {
            var code = 0
            for (len in 1..maxBits) {
                code = code or (br.readBits(1) shl (len - 1))
                val entry = table[code]
                if (entry >= 0 && (entry and 0x1F) == len) {
                    return entry ushr 5
                }
            }
            throw IllegalArgumentException("Invalid Huffman code in deflate stream")
        }
    }

    private val FIXED_LIT_TREE = HuffmanTree(
        IntArray(288) { sym ->
            when {
                sym <= 143 -> 8
                sym <= 255 -> 9
                sym <= 279 -> 7
                else -> 8
            }
        }
    )

    private val FIXED_DIST_TREE = HuffmanTree(IntArray(32) { 5 })

    private val CL_ORDER = intArrayOf(16, 17, 18, 0, 8, 7, 9, 6, 10, 5, 11, 4, 12, 3, 13, 2, 14, 1, 15)

    private fun readDynamicTrees(br: BitReader): Pair<HuffmanTree, HuffmanTree> {
        val hlit = br.readBits(5) + 257
        val hdist = br.readBits(5) + 1
        val hclen = br.readBits(4) + 4
        val clLens = IntArray(19)
        for (i in 0 until hclen) clLens[CL_ORDER[i]] = br.readBits(3)
        val clTree = HuffmanTree(clLens)

        val total = hlit + hdist
        val allLens = IntArray(total)
        var i = 0
        while (i < total) {
            val sym = clTree.decode(br)
            when {
                sym < 16 -> allLens[i++] = sym
                sym == 16 -> {
                    val rep = 3 + br.readBits(2)
                    val prev = if (i > 0) allLens[i - 1] else 0
                    repeat(rep) { if (i < total) allLens[i++] = prev }
                }
                sym == 17 -> {
                    val rep = 3 + br.readBits(3)
                    repeat(rep) { if (i < total) allLens[i++] = 0 }
                }
                sym == 18 -> {
                    val rep = 11 + br.readBits(7)
                    repeat(rep) { if (i < total) allLens[i++] = 0 }
                }
            }
        }
        return HuffmanTree(allLens.copyOfRange(0, hlit)) to HuffmanTree(allLens.copyOfRange(hlit, total))
    }

    private fun inflateHuffmanBlock(
        br: BitReader,
        litTree: HuffmanTree,
        distTree: HuffmanTree,
        out: MutableList<Byte>
    ) {
        while (true) {
            val sym = litTree.decode(br)
            if (sym < 256) {
                out.add(sym.toByte())
            } else if (sym == 256) {
                break
            } else {
                val lenIdx = sym - 257
                val length = LEN_BASE[lenIdx] + br.readBits(LEN_EXTRA[lenIdx])
                val distIdx = distTree.decode(br)
                val dist = DIST_BASE[distIdx] + br.readBits(DIST_EXTRA[distIdx])
                val basePos = out.size - dist
                for (k in 0 until length) {
                    out.add(out[basePos + k])
                }
            }
        }
    }
}

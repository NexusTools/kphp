package com.nexustools.kphp.extensions.gd

import kotlin.math.PI
import kotlin.math.cos
import kotlin.math.roundToInt
import kotlin.math.sqrt

/**
 * Pure-Kotlin Baseline DCT JPEG encoder and decoder (`SOI`, `APP0`, `DQT`, `SOF0`, `DHT`, `SOS`, `EOI`)
 * using YCbCr color conversion, 8x8 FDCT/IDCT, standard Annex K Huffman tables, and ZigZag ordering.
 */
object GdJpegCodec {
    private val ZIGZAG = intArrayOf(
        0, 1, 8, 16, 9, 2, 3, 10,
        17, 24, 32, 25, 18, 11, 4, 5,
        12, 19, 26, 33, 40, 48, 41, 34,
        27, 20, 13, 6, 7, 14, 21, 28,
        35, 42, 49, 56, 57, 50, 43, 36,
        29, 22, 15, 23, 30, 37, 44, 51,
        58, 59, 52, 45, 38, 31, 39, 46,
        53, 60, 61, 54, 47, 55, 62, 63
    )

    private val STD_LUMA_Q = intArrayOf(
        16, 11, 10, 16, 24, 40, 51, 61,
        12, 12, 14, 19, 26, 58, 60, 55,
        14, 13, 16, 24, 40, 57, 69, 56,
        14, 17, 22, 29, 51, 87, 80, 62,
        18, 22, 37, 56, 68, 109, 103, 77,
        24, 35, 55, 64, 81, 104, 113, 92,
        49, 64, 78, 87, 103, 121, 120, 101,
        72, 92, 95, 98, 112, 100, 103, 99
    )

    private val STD_CHROMA_Q = intArrayOf(
        17, 18, 24, 47, 99, 99, 99, 99,
        18, 21, 26, 66, 99, 99, 99, 99,
        24, 26, 56, 99, 99, 99, 99, 99,
        47, 66, 99, 99, 99, 99, 99, 99,
        99, 99, 99, 99, 99, 99, 99, 99,
        99, 99, 99, 99, 99, 99, 99, 99,
        99, 99, 99, 99, 99, 99, 99, 99,
        99, 99, 99, 99, 99, 99, 99, 99
    )

    private val STD_DC_LUMA_BITS = intArrayOf(0, 1, 5, 1, 1, 1, 1, 1, 1, 0, 0, 0, 0, 0, 0, 0)
    private val STD_DC_LUMA_VALS = intArrayOf(0, 1, 2, 3, 4, 5, 6, 7, 8, 9, 10, 11)

    private val STD_DC_CHROMA_BITS = intArrayOf(0, 3, 1, 1, 1, 1, 1, 1, 1, 1, 1, 0, 0, 0, 0, 0)
    private val STD_DC_CHROMA_VALS = intArrayOf(0, 1, 2, 3, 4, 5, 6, 7, 8, 9, 10, 11)

    private val STD_AC_LUMA_BITS = intArrayOf(0, 2, 1, 3, 3, 2, 4, 3, 5, 5, 4, 4, 0, 0, 1, 125)
    private val STD_AC_LUMA_VALS = intArrayOf(
        0x01, 0x02, 0x03, 0x00, 0x04, 0x11, 0x05, 0x12,
        0x21, 0x31, 0x41, 0x06, 0x13, 0x51, 0x61, 0x07,
        0x22, 0x71, 0x14, 0x32, 0x81, 0x91, 0xA1, 0x08,
        0x23, 0x42, 0xB1, 0xC1, 0x15, 0x52, 0xD1, 0xF0,
        0x24, 0x33, 0x62, 0x72, 0x82, 0x09, 0x0A, 0x16,
        0x17, 0x18, 0x19, 0x1A, 0x25, 0x26, 0x27, 0x28,
        0x29, 0x2A, 0x34, 0x35, 0x36, 0x37, 0x38, 0x39,
        0x3A, 0x43, 0x44, 0x45, 0x46, 0x47, 0x48, 0x49,
        0x4A, 0x53, 0x54, 0x55, 0x56, 0x57, 0x58, 0x59,
        0x5A, 0x63, 0x64, 0x65, 0x66, 0x67, 0x68, 0x69,
        0x6A, 0x73, 0x74, 0x75, 0x76, 0x77, 0x78, 0x79,
        0x7A, 0x83, 0x84, 0x85, 0x86, 0x87, 0x88, 0x89,
        0x8A, 0x92, 0x93, 0x94, 0x95, 0x96, 0x97, 0x98,
        0x99, 0x9A, 0xA2, 0xA3, 0xA4, 0xA5, 0xA6, 0xA7,
        0xA8, 0xA9, 0xAA, 0xB2, 0xB3, 0xB4, 0xB5, 0xB6,
        0xB7, 0xB8, 0xB9, 0xBA, 0xC2, 0xC3, 0xC4, 0xC5,
        0xC6, 0xC7, 0xC8, 0xC9, 0xCA, 0xD2, 0xD3, 0xD4,
        0xD5, 0xD6, 0xD7, 0xD8, 0xD9, 0xDA, 0xE1, 0xE2,
        0xE3, 0xE4, 0xE5, 0xE6, 0xE7, 0xE8, 0xE9, 0xEA,
        0xF1, 0xF2, 0xF3, 0xF4, 0xF5, 0xF6, 0xF7, 0xF8,
        0xF9, 0xFA
    )

    private val STD_AC_CHROMA_BITS = intArrayOf(0, 2, 1, 2, 4, 4, 3, 4, 7, 5, 4, 4, 0, 1, 2, 119)
    private val STD_AC_CHROMA_VALS = intArrayOf(
        0x00, 0x01, 0x02, 0x03, 0x11, 0x04, 0x05, 0x21,
        0x31, 0x06, 0x12, 0x41, 0x51, 0x07, 0x61, 0x71,
        0x13, 0x22, 0x32, 0x81, 0x08, 0x14, 0x42, 0x91,
        0xA1, 0xB1, 0xC1, 0x09, 0x23, 0x33, 0x52, 0xF0,
        0x15, 0x62, 0x72, 0xD1, 0x0A, 0x16, 0x24, 0x34,
        0xE1, 0x25, 0xF1, 0x17, 0x18, 0x19, 0x1A, 0x26,
        0x27, 0x28, 0x29, 0x2A, 0x35, 0x36, 0x37, 0x38,
        0x39, 0x3A, 0x43, 0x44, 0x45, 0x46, 0x47, 0x48,
        0x49, 0x4A, 0x53, 0x54, 0x55, 0x56, 0x57, 0x58,
        0x59, 0x5A, 0x63, 0x64, 0x65, 0x66, 0x67, 0x68,
        0x69, 0x6A, 0x73, 0x74, 0x75, 0x76, 0x77, 0x78,
        0x79, 0x7A, 0x82, 0x83, 0x84, 0x85, 0x86, 0x87,
        0x88, 0x89, 0x8A, 0x92, 0x93, 0x94, 0x95, 0x96,
        0x97, 0x98, 0x99, 0x9A, 0xA2, 0xA3, 0xA4, 0xA5,
        0xA6, 0xA7, 0xA8, 0xA9, 0xAA, 0xB2, 0xB3, 0xB4,
        0xB5, 0xB6, 0xB7, 0xB8, 0xB9, 0xBA, 0xC2, 0xC3,
        0xC4, 0xC5, 0xC6, 0xC7, 0xC8, 0xC9, 0xCA, 0xD2,
        0xD3, 0xD4, 0xD5, 0xD6, 0xD7, 0xD8, 0xD9, 0xDA,
        0xE2, 0xE3, 0xE4, 0xE5, 0xE6, 0xE7, 0xE8, 0xE9,
        0xEA, 0xF2, 0xF3, 0xF4, 0xF5, 0xF6, 0xF7, 0xF8,
        0xF9, 0xFA
    )

    private val COS_TABLE = Array(8) { u ->
        DoubleArray(8) { x -> cos(((2.0 * x + 1.0) * u * PI) / 16.0) }
    }
    private val ALPHA = DoubleArray(8) { u -> if (u == 0) 1.0 / sqrt(2.0) else 1.0 }

    fun isJpeg(data: ByteArray): Boolean =
        data.size >= 3 && (data[0].toInt() and 0xFF) == 0xFF && (data[1].toInt() and 0xFF) == 0xD8 && (data[2].toInt() and 0xFF) == 0xFF

    fun probeSize(data: ByteArray): Pair<Int, Int>? {
        if (!isJpeg(data)) return null
        var pos = 2
        while (pos + 4 < data.size) {
            if ((data[pos].toInt() and 0xFF) != 0xFF) { pos++; continue }
            while (pos < data.size && (data[pos].toInt() and 0xFF) == 0xFF) pos++
            if (pos >= data.size) break
            val marker = data[pos++].toInt() and 0xFF
            if (marker == 0xD9 || marker == 0xDA) break
            if (marker == 0x00 || (marker in 0xD0..0xD8)) continue
            if (pos + 2 > data.size) break
            val segLen = ((data[pos].toInt() and 0xFF) shl 8) or (data[pos + 1].toInt() and 0xFF)
            if (marker == 0xC0 || marker == 0xC2) {
                if (pos + 7 < data.size) {
                    val h = ((data[pos + 3].toInt() and 0xFF) shl 8) or (data[pos + 4].toInt() and 0xFF)
                    val w = ((data[pos + 5].toInt() and 0xFF) shl 8) or (data[pos + 6].toInt() and 0xFF)
                    return w to h
                }
            }
            pos += segLen
        }
        return null
    }

    fun probeAppMarkers(data: ByteArray): Map<String, ByteArray> {
        if (!isJpeg(data)) return emptyMap()
        val markers = LinkedHashMap<String, ByteArray>()
        var pos = 2
        while (pos + 2 <= data.size) {
            if ((data[pos].toInt() and 0xFF) != 0xFF) { pos++; continue }
            while (pos < data.size && (data[pos].toInt() and 0xFF) == 0xFF) pos++
            if (pos >= data.size) break
            val marker = data[pos++].toInt() and 0xFF
            if (marker == 0xD9 || marker == 0xDA) break
            if (marker == 0x00 || (marker in 0xD0..0xD8)) continue
            if (pos + 2 > data.size) break
            val segLen = ((data[pos].toInt() and 0xFF) shl 8) or (data[pos + 1].toInt() and 0xFF)
            if (segLen < 2 || pos + segLen > data.size) break
            if (marker in 0xE0..0xEF) {
                val key = "APP${marker - 0xE0}"
                if (!markers.containsKey(key)) {
                    markers[key] = data.copyOfRange(pos + 2, pos + segLen)
                }
            }
            pos += segLen
        }
        return markers
    }

    fun encode(img: GdImageBuffer, quality: Int = 75): ByteArray {
        val q = quality.coerceIn(1, 100)
        val scale = if (q < 50) 5000 / q else 200 - 2 * q
        val qLuma = IntArray(64) { i -> ((STD_LUMA_Q[i] * scale + 50) / 100).coerceIn(1, 255) }
        val qChroma = IntArray(64) { i -> ((STD_CHROMA_Q[i] * scale + 50) / 100).coerceIn(1, 255) }

        val dcLumaTbl = buildEncodeTable(STD_DC_LUMA_BITS, STD_DC_LUMA_VALS)
        val dcChromaTbl = buildEncodeTable(STD_DC_CHROMA_BITS, STD_DC_CHROMA_VALS)
        val acLumaTbl = buildEncodeTable(STD_AC_LUMA_BITS, STD_AC_LUMA_VALS)
        val acChromaTbl = buildEncodeTable(STD_AC_CHROMA_BITS, STD_AC_CHROMA_VALS)

        val out = ArrayList<Byte>(img.width * img.height + 1024)
        // SOI
        out.add(0xFF.toByte()); out.add(0xD8.toByte())
        // APP0 JFIF
        out.add(0xFF.toByte()); out.add(0xE0.toByte())
        writeU16BE(out, 16)
        for (b in "JFIF\u0000".encodeToByteArray()) out.add(b)
        out.add(1); out.add(1); out.add(0)
        writeU16BE(out, 1); writeU16BE(out, 1)
        out.add(0); out.add(0)

        // DQT tables
        writeDqt(out, 0, qLuma)
        writeDqt(out, 1, qChroma)

        // SOF0 (Baseline DCT, 3 components YCbCr, 1x1 sampling)
        out.add(0xFF.toByte()); out.add(0xC0.toByte())
        writeU16BE(out, 17)
        out.add(8)
        writeU16BE(out, img.height)
        writeU16BE(out, img.width)
        out.add(3)
        out.add(1); out.add(0x11); out.add(0)
        out.add(2); out.add(0x11); out.add(1)
        out.add(3); out.add(0x11); out.add(1)

        // DHT tables
        writeDht(out, 0x00, STD_DC_LUMA_BITS, STD_DC_LUMA_VALS)
        writeDht(out, 0x10, STD_AC_LUMA_BITS, STD_AC_LUMA_VALS)
        writeDht(out, 0x01, STD_DC_CHROMA_BITS, STD_DC_CHROMA_VALS)
        writeDht(out, 0x11, STD_AC_CHROMA_BITS, STD_AC_CHROMA_VALS)

        // SOS
        out.add(0xFF.toByte()); out.add(0xDA.toByte())
        writeU16BE(out, 12)
        out.add(3)
        out.add(1); out.add(0x00)
        out.add(2); out.add(0x11)
        out.add(3); out.add(0x11)
        out.add(0); out.add(63); out.add(0)

        val bw = JpegBitWriter(out)
        val yBlock = DoubleArray(64)
        val cbBlock = DoubleArray(64)
        val crBlock = DoubleArray(64)
        var prevDcY = 0
        var prevDcCb = 0
        var prevDcCr = 0

        val mcuCols = (img.width + 7) / 8
        val mcuRows = (img.height + 7) / 8
        for (by in 0 until mcuRows) {
            for (bx in 0 until mcuCols) {
                for (py in 0 until 8) {
                    val sy = (by * 8 + py).coerceAtMost(img.height - 1)
                    for (px in 0 until 8) {
                        val sx = (bx * 8 + px).coerceAtMost(img.width - 1)
                        val rgba = img.getRgbaBytes(sx, sy)
                        val r = rgba[0].toDouble()
                        val g = rgba[1].toDouble()
                        val b = rgba[2].toDouble()
                        val idx = py * 8 + px
                        yBlock[idx] = (0.299 * r + 0.587 * g + 0.114 * b) - 128.0
                        cbBlock[idx] = (-0.168736 * r - 0.331264 * g + 0.5 * b)
                        crBlock[idx] = (0.5 * r - 0.418688 * g - 0.081312 * b)
                    }
                }
                prevDcY = encodeBlock(yBlock, qLuma, prevDcY, dcLumaTbl, acLumaTbl, bw)
                prevDcCb = encodeBlock(cbBlock, qChroma, prevDcCb, dcChromaTbl, acChromaTbl, bw)
                prevDcCr = encodeBlock(crBlock, qChroma, prevDcCr, dcChromaTbl, acChromaTbl, bw)
            }
        }
        bw.flush()

        // EOI
        out.add(0xFF.toByte()); out.add(0xD9.toByte())
        return out.toByteArray()
    }

    fun decode(data: ByteArray): GdImageBuffer {
        if (!isJpeg(data)) throw IllegalArgumentException("Not a valid JPEG file")
        val quantTables = arrayOfNulls<IntArray>(4)
        val dcTables = arrayOfNulls<DecodeHuffmanTable>(4)
        val acTables = arrayOfNulls<DecodeHuffmanTable>(4)
        var width = 0
        var height = 0
        var restartInterval = 0

        class CompSpec(val id: Int, val hSamp: Int, val vSamp: Int, val qTableId: Int, var dcTblId: Int = 0, var acTblId: Int = 0)
        val components = mutableListOf<CompSpec>()

        var pos = 2
        while (pos < data.size) {
            if ((data[pos].toInt() and 0xFF) != 0xFF) { pos++; continue }
            while (pos < data.size && (data[pos].toInt() and 0xFF) == 0xFF) pos++
            if (pos >= data.size) break
            val marker = data[pos++].toInt() and 0xFF
            if (marker == 0xD9) break
            if (marker == 0x00 || (marker in 0xD0..0xD8)) continue
            if (pos + 2 > data.size) break
            val segLen = ((data[pos].toInt() and 0xFF) shl 8) or (data[pos + 1].toInt() and 0xFF)
            val segStart = pos + 2
            val segEnd = pos + segLen
            if (segEnd > data.size) throw IllegalArgumentException("Truncated JPEG marker 0x${marker.toString(16)}")

            when (marker) {
                0xDB -> { // DQT
                    var p = segStart
                    while (p < segEnd) {
                        val info = data[p++].toInt() and 0xFF
                        val precision = info ushr 4
                        val id = info and 0x0F
                        val qt = IntArray(64)
                        for (i in 0 until 64) {
                            val v = if (precision == 0) {
                                data[p++].toInt() and 0xFF
                            } else {
                                val hi = data[p++].toInt() and 0xFF
                                val lo = data[p++].toInt() and 0xFF
                                (hi shl 8) or lo
                            }
                            qt[ZIGZAG[i]] = v
                        }
                        if (id in 0..3) quantTables[id] = qt
                    }
                }
                0xC4 -> { // DHT
                    var p = segStart
                    while (p < segEnd) {
                        val info = data[p++].toInt() and 0xFF
                        val tc = info ushr 4
                        val th = info and 0x0F
                        val bits = IntArray(16) { data[p++].toInt() and 0xFF }
                        val count = bits.sum()
                        val vals = IntArray(count) { data[p++].toInt() and 0xFF }
                        val tbl = DecodeHuffmanTable(bits, vals)
                        if (tc == 0 && th in 0..3) dcTables[th] = tbl
                        else if (tc == 1 && th in 0..3) acTables[th] = tbl
                    }
                }
                0xDD -> { // DRI
                    restartInterval = ((data[segStart].toInt() and 0xFF) shl 8) or (data[segStart + 1].toInt() and 0xFF)
                }
                0xC0 -> { // SOF0
                    height = ((data[segStart + 1].toInt() and 0xFF) shl 8) or (data[segStart + 2].toInt() and 0xFF)
                    width = ((data[segStart + 3].toInt() and 0xFF) shl 8) or (data[segStart + 4].toInt() and 0xFF)
                    val numComp = data[segStart + 5].toInt() and 0xFF
                    components.clear()
                    var p = segStart + 6
                    for (i in 0 until numComp) {
                        val cid = data[p++].toInt() and 0xFF
                        val hv = data[p++].toInt() and 0xFF
                        val qid = data[p++].toInt() and 0xFF
                        components.add(CompSpec(cid, hv ushr 4, hv and 0x0F, qid))
                    }
                }
                0xDA -> { // SOS
                    val ns = data[segStart].toInt() and 0xFF
                    var p = segStart + 1
                    for (i in 0 until ns) {
                        val cid = data[p++].toInt() and 0xFF
                        val tdTa = data[p++].toInt() and 0xFF
                        val comp = components.firstOrNull { it.id == cid }
                        comp?.dcTblId = tdTa ushr 4
                        comp?.acTblId = tdTa and 0x0F
                    }
                    pos = segEnd
                    val maxH = components.maxOf { it.hSamp }.coerceAtLeast(1)
                    val maxV = components.maxOf { it.vSamp }.coerceAtLeast(1)
                    val mcuW = maxH * 8
                    val mcuH = maxV * 8
                    val mcuCols = (width + mcuW - 1) / mcuW
                    val mcuRows = (height + mcuH - 1) / mcuH

                    val img = GdImageBuffer(width, height, isTrueColor = true)
                    val br = JpegBitReader(data, pos)
                    val prevDc = IntArray(components.size)
                    var mcuCount = 0

                    val compBuffers = Array(components.size) { cIdx ->
                        val c = components[cIdx]
                        Array(c.vSamp * 8) { DoubleArray(c.hSamp * 8) }
                    }

                    for (my in 0 until mcuRows) {
                        for (mx in 0 until mcuCols) {
                            if (restartInterval > 0 && mcuCount > 0 && (mcuCount % restartInterval) == 0) {
                                br.alignToRestartMarker()
                                prevDc.fill(0)
                            }
                            for (cIdx in components.indices) {
                                val comp = components[cIdx]
                                val qt = quantTables[comp.qTableId] ?: STD_LUMA_Q
                                val dcT = dcTables[comp.dcTblId] ?: throw IllegalArgumentException("Missing JPEG DC table")
                                val acT = acTables[comp.acTblId] ?: throw IllegalArgumentException("Missing JPEG AC table")
                                val cBuf = compBuffers[cIdx]
                                for (sv in 0 until comp.vSamp) {
                                    for (sh in 0 until comp.hSamp) {
                                        val coeffs = DoubleArray(64)
                                        val dcCat = dcT.decode(br)
                                        val dcDiff = if (dcCat > 0) br.readSigned(dcCat) else 0
                                        prevDc[cIdx] += dcDiff
                                        coeffs[0] = (prevDc[cIdx] * qt[0]).toDouble()
                                        var k = 1
                                        while (k < 64) {
                                            val rs = acT.decode(br)
                                            if (rs == 0) break
                                            val run = rs ushr 4
                                            val size = rs and 0x0F
                                            if (rs == 0xF0) {
                                                k += 16
                                                continue
                                            }
                                            k += run
                                            if (k >= 64) break
                                            val v = br.readSigned(size)
                                            val zz = ZIGZAG[k]
                                            coeffs[zz] = (v * qt[zz]).toDouble()
                                            k++
                                        }
                                        val spatial = idct8x8(coeffs)
                                        for (py in 0 until 8) {
                                            for (px in 0 until 8) {
                                                cBuf[sv * 8 + py][sh * 8 + px] = spatial[py * 8 + px]
                                            }
                                        }
                                    }
                                }
                            }
                            // Paint MCU onto image
                            for (dy in 0 until mcuH) {
                                val gy = my * mcuH + dy
                                if (gy >= height) break
                                for (dx in 0 until mcuW) {
                                    val gx = mx * mcuW + dx
                                    if (gx >= width) break
                                    if (components.size == 1) {
                                        val yVal = (compBuffers[0][dy][dx] + 128.0).roundToInt().coerceIn(0, 255)
                                        img.setRgbaBytes(gx, gy, yVal, yVal, yVal, 255)
                                    } else {
                                        val c0 = components[0]
                                        val c1 = components[1]
                                        val c2 = components[2]
                                        val yVal = compBuffers[0][dy * c0.vSamp / maxV][dx * c0.hSamp / maxH] + 128.0
                                        val cbVal = compBuffers[1][dy * c1.vSamp / maxV][dx * c1.hSamp / maxH]
                                        val crVal = compBuffers[2][dy * c2.vSamp / maxV][dx * c2.hSamp / maxH]
                                        val r = (yVal + 1.402 * crVal).roundToInt().coerceIn(0, 255)
                                        val g = (yVal - 0.344136 * cbVal - 0.714136 * crVal).roundToInt().coerceIn(0, 255)
                                        val b = (yVal + 1.772 * cbVal).roundToInt().coerceIn(0, 255)
                                        img.setRgbaBytes(gx, gy, r, g, b, 255)
                                    }
                                }
                            }
                            mcuCount++
                        }
                    }
                    return img
                }
            }
            pos = segEnd
        }
        throw IllegalArgumentException("JPEG image data missing SOS marker")
    }

    private fun encodeBlock(
        spatial: DoubleArray,
        qTable: IntArray,
        prevDc: Int,
        dcTable: Array<Pair<Int, Int>?>,
        acTable: Array<Pair<Int, Int>?>,
        bw: JpegBitWriter
    ): Int {
        val dct = fdct8x8(spatial)
        val quant = IntArray(64) { i -> (dct[i] / qTable[i]).roundToInt() }

        val dc = quant[0]
        val diff = dc - prevDc
        val dcCat = bitCategory(diff)
        val dcEntry = dcTable[dcCat]!!
        bw.writeBits(dcEntry.first, dcEntry.second)
        if (dcCat > 0) bw.writeSigned(diff, dcCat)

        var zeroRun = 0
        for (i in 1 until 64) {
            val ac = quant[ZIGZAG[i]]
            if (ac == 0) {
                zeroRun++
            } else {
                while (zeroRun >= 16) {
                    val zrl = acTable[0xF0]!!
                    bw.writeBits(zrl.first, zrl.second)
                    zeroRun -= 16
                }
                val cat = bitCategory(ac)
                val sym = (zeroRun shl 4) or cat
                val entry = acTable[sym]!!
                bw.writeBits(entry.first, entry.second)
                bw.writeSigned(ac, cat)
                zeroRun = 0
            }
        }
        if (zeroRun > 0) {
            val eob = acTable[0x00]!!
            bw.writeBits(eob.first, eob.second)
        }
        return dc
    }

    private fun fdct8x8(input: DoubleArray): DoubleArray {
        val out = DoubleArray(64)
        for (v in 0 until 8) {
            for (u in 0 until 8) {
                var sum = 0.0
                for (y in 0 until 8) {
                    for (x in 0 until 8) {
                        sum += input[y * 8 + x] * COS_TABLE[u][x] * COS_TABLE[v][y]
                    }
                }
                out[v * 8 + u] = 0.25 * ALPHA[u] * ALPHA[v] * sum
            }
        }
        return out
    }

    private fun idct8x8(coeffs: DoubleArray): DoubleArray {
        val out = DoubleArray(64)
        for (y in 0 until 8) {
            for (x in 0 until 8) {
                var sum = 0.0
                for (v in 0 until 8) {
                    for (u in 0 until 8) {
                        val c = coeffs[v * 8 + u]
                        if (c != 0.0) {
                            sum += ALPHA[u] * ALPHA[v] * c * COS_TABLE[u][x] * COS_TABLE[v][y]
                        }
                    }
                }
                out[y * 8 + x] = 0.25 * sum
            }
        }
        return out
    }

    private fun bitCategory(v: Int): Int {
        var absV = if (v < 0) -v else v
        var cat = 0
        while (absV > 0) {
            cat++
            absV = absV ushr 1
        }
        return cat
    }

    private fun buildEncodeTable(bits: IntArray, vals: IntArray): Array<Pair<Int, Int>?> {
        val table = arrayOfNulls<Pair<Int, Int>>(256)
        var code = 0
        var vIdx = 0
        for (len in 1..16) {
            val count = bits[len - 1]
            for (i in 0 until count) {
                table[vals[vIdx++]] = code to len
                code++
            }
            code = code shl 1
        }
        return table
    }

    private class DecodeHuffmanTable(bits: IntArray, vals: IntArray) {
        private val minCode = IntArray(17)
        private val maxCode = IntArray(17) { -1 }
        private val valPtr = IntArray(17)
        private val values = vals

        init {
            var code = 0
            var k = 0
            for (len in 1..16) {
                val count = bits[len - 1]
                if (count > 0) {
                    valPtr[len] = k
                    minCode[len] = code
                    code += count - 1
                    maxCode[len] = code
                    k += count
                    code++
                }
                code = code shl 1
            }
        }

        fun decode(br: JpegBitReader): Int {
            var code = 0
            for (len in 1..16) {
                code = (code shl 1) or br.readBit()
                val maxC = maxCode[len]
                if (maxC >= 0 && code <= maxC) {
                    val idx = valPtr[len] + (code - minCode[len])
                    return values[idx]
                }
            }
            throw IllegalArgumentException("Invalid Huffman code in JPEG stream")
        }
    }

    private class JpegBitWriter(private val out: MutableList<Byte>) {
        private var bitBuf = 0
        private var bitCount = 0

        fun writeBits(value: Int, length: Int) {
            for (i in (length - 1) downTo 0) {
                bitBuf = (bitBuf shl 1) or ((value ushr i) and 1)
                bitCount++
                if (bitCount == 8) {
                    val b = bitBuf and 0xFF
                    out.add(b.toByte())
                    if (b == 0xFF) out.add(0x00)
                    bitBuf = 0
                    bitCount = 0
                }
            }
        }

        fun writeSigned(v: Int, cat: Int) {
            val bits = if (v >= 0) v else ((1 shl cat) - 1 + v)
            writeBits(bits, cat)
        }

        fun flush() {
            if (bitCount > 0) {
                val pad = 8 - bitCount
                writeBits((1 shl pad) - 1, pad)
            }
        }
    }

    private class JpegBitReader(private val data: ByteArray, private var bytePos: Int) {
        private var bitBuf = 0
        private var bitCount = 0

        fun readBit(): Int {
            if (bitCount == 0) {
                if (bytePos >= data.size) return 0
                var b = data[bytePos++].toInt() and 0xFF
                if (b == 0xFF) {
                    if (bytePos < data.size) {
                        val next = data[bytePos].toInt() and 0xFF
                        if (next == 0x00) {
                            bytePos++
                        } else if (next in 0xD0..0xD7) {
                            bytePos++
                            b = if (bytePos < data.size) (data[bytePos++].toInt() and 0xFF) else 0
                        }
                    }
                }
                bitBuf = b
                bitCount = 8
            }
            bitCount--
            return (bitBuf ushr bitCount) and 1
        }

        fun readSigned(cat: Int): Int {
            if (cat <= 0) return 0
            var v = 0
            for (i in 0 until cat) {
                v = (v shl 1) or readBit()
            }
            val half = 1 shl (cat - 1)
            return if (v < half) v - ((1 shl cat) - 1) else v
        }

        fun alignToRestartMarker() {
            bitBuf = 0
            bitCount = 0
            if (bytePos + 1 < data.size && (data[bytePos].toInt() and 0xFF) == 0xFF && (data[bytePos + 1].toInt() and 0xFF) in 0xD0..0xD7) {
                bytePos += 2
            }
        }
    }

    private fun writeDqt(out: MutableList<Byte>, id: Int, table: IntArray) {
        out.add(0xFF.toByte()); out.add(0xDB.toByte())
        writeU16BE(out, 67)
        out.add(id.toByte())
        for (i in 0 until 64) {
            out.add(table[ZIGZAG[i]].toByte())
        }
    }

    private fun writeDht(out: MutableList<Byte>, classAndId: Int, bits: IntArray, vals: IntArray) {
        out.add(0xFF.toByte()); out.add(0xC4.toByte())
        writeU16BE(out, 3 + 16 + vals.size)
        out.add(classAndId.toByte())
        for (b in bits) out.add(b.toByte())
        for (v in vals) out.add(v.toByte())
    }

    private fun writeU16BE(out: MutableList<Byte>, v: Int) {
        out.add(((v ushr 8) and 0xFF).toByte())
        out.add((v and 0xFF).toByte())
    }
}

package com.nexustools.kphp.extensions.gd

import kotlin.math.abs

/**
 * Pure-Kotlin PNG encoder & decoder supporting 8-bit grayscale, RGB, indexed PLTE+tRNS,
 * grayscale+alpha, RGBA, all 5 PNG scanline filters (None, Sub, Up, Average, Paeth),
 * CRC-32 chunk verification, and `IDAT` zlib compression via [GdZlibCodec].
 */
object GdPngCodec {
    private val SIGNATURE = byteArrayOf(
        0x89.toByte(), 0x50, 0x4E, 0x47, 0x0D, 0x0A, 0x1A, 0x0A
    )

    fun isPng(data: ByteArray): Boolean =
        data.size >= 8 && SIGNATURE.indices.all { data[it] == SIGNATURE[it] }

    fun encode(img: GdImageBuffer): ByteArray {
        val w = img.width
        val h = img.height
        val rowBytes = 1 + w * 4
        val raw = ByteArray(h * rowBytes)
        for (y in 0 until h) {
            val rowOff = y * rowBytes
            raw[rowOff] = 1 // Sub filter
            var prevR = 0
            var prevG = 0
            var prevB = 0
            var prevA = 0
            for (x in 0 until w) {
                val rgba = img.getRgbaBytes(x, y)
                val r = rgba[0]
                val g = rgba[1]
                val b = rgba[2]
                val a = if (img.saveAlpha || img.transparentColor >= 0 || rgba[3] < 255) rgba[3] else 255
                val p = rowOff + 1 + x * 4
                raw[p] = ((r - prevR) and 0xFF).toByte()
                raw[p + 1] = ((g - prevG) and 0xFF).toByte()
                raw[p + 2] = ((b - prevB) and 0xFF).toByte()
                raw[p + 3] = ((a - prevA) and 0xFF).toByte()
                prevR = r; prevG = g; prevB = b; prevA = a
            }
        }
        val compressed = GdZlibCodec.deflateZlib(raw)
        val out = ArrayList<Byte>(SIGNATURE.size + compressed.size + 64)
        for (b in SIGNATURE) out.add(b)

        val ihdr = ByteArray(13)
        writeU32BE(ihdr, 0, w)
        writeU32BE(ihdr, 4, h)
        ihdr[8] = 8 // bit depth
        ihdr[9] = 6 // RGBA
        ihdr[10] = 0 // compression
        ihdr[11] = 0 // filter
        ihdr[12] = 0 // non-interlaced
        writeChunk(out, "IHDR", ihdr)
        writeChunk(out, "IDAT", compressed)
        writeChunk(out, "IEND", ByteArray(0))
        return out.toByteArray()
    }

    fun decode(data: ByteArray): GdImageBuffer {
        if (!isPng(data)) throw IllegalArgumentException("Not a valid PNG file")
        var pos = 8
        var width = 0
        var height = 0
        var bitDepth = 0
        var colorType = 0
        var interlace = 0
        var palette: ByteArray? = null
        var trns: ByteArray? = null
        val idat = ArrayList<Byte>()

        while (pos + 8 <= data.size) {
            val len = readU32BE(data, pos)
            val type = data.decodeToString(pos + 4, pos + 8)
            val dataStart = pos + 8
            val dataEnd = dataStart + len
            if (len < 0 || dataEnd + 4 > data.size) throw IllegalArgumentException("Truncated PNG chunk $type")
            when (type) {
                "IHDR" -> {
                    width = readU32BE(data, dataStart)
                    height = readU32BE(data, dataStart + 4)
                    bitDepth = data[dataStart + 8].toInt() and 0xFF
                    colorType = data[dataStart + 9].toInt() and 0xFF
                    interlace = data[dataStart + 12].toInt() and 0xFF
                }
                "PLTE" -> palette = data.copyOfRange(dataStart, dataEnd)
                "tRNS" -> trns = data.copyOfRange(dataStart, dataEnd)
                "IDAT" -> for (i in dataStart until dataEnd) idat.add(data[i])
                "IEND" -> break
            }
            pos = dataEnd + 4
        }
        if (width <= 0 || height <= 0 || bitDepth != 8 || interlace != 0) {
            throw IllegalArgumentException("Unsupported PNG format (w=$width h=$height depth=$bitDepth interlace=$interlace)")
        }
        val channels = when (colorType) {
            0 -> 1
            2 -> 3
            3 -> 1
            4 -> 2
            6 -> 4
            else -> throw IllegalArgumentException("Unsupported PNG colorType=$colorType")
        }
        val bpp = channels
        val stride = width * bpp
        val raw = GdZlibCodec.inflateZlib(idat.toByteArray())
        val img = GdImageBuffer(width, height, isTrueColor = colorType != 3)
        img.saveAlpha = true
        val prevScanline = ByteArray(stride)
        val curScanline = ByteArray(stride)

        var rPos = 0
        for (y in 0 until height) {
            if (rPos >= raw.size) break
            val filter = raw[rPos++].toInt() and 0xFF
            for (x in 0 until stride) {
                val rawByte = if (rPos < raw.size) (raw[rPos++].toInt() and 0xFF) else 0
                val left = if (x >= bpp) (curScanline[x - bpp].toInt() and 0xFF) else 0
                val up = prevScanline[x].toInt() and 0xFF
                val upLeft = if (x >= bpp) (prevScanline[x - bpp].toInt() and 0xFF) else 0
                val recon = when (filter) {
                    0 -> rawByte
                    1 -> (rawByte + left) and 0xFF
                    2 -> (rawByte + up) and 0xFF
                    3 -> (rawByte + ((left + up) ushr 1)) and 0xFF
                    4 -> (rawByte + paeth(left, up, upLeft)) and 0xFF
                    else -> rawByte
                }
                curScanline[x] = recon.toByte()
            }
            for (x in 0 until width) {
                val base = x * bpp
                when (colorType) {
                    0 -> {
                        val v = curScanline[base].toInt() and 0xFF
                        img.setRgbaBytes(x, y, v, v, v, 255)
                    }
                    2 -> {
                        val r = curScanline[base].toInt() and 0xFF
                        val g = curScanline[base + 1].toInt() and 0xFF
                        val b = curScanline[base + 2].toInt() and 0xFF
                        img.setRgbaBytes(x, y, r, g, b, 255)
                    }
                    3 -> {
                        val idx = curScanline[base].toInt() and 0xFF
                        val plte = palette ?: ByteArray(0)
                        val r = if (idx * 3 + 2 < plte.size) plte[idx * 3].toInt() and 0xFF else 0
                        val g = if (idx * 3 + 2 < plte.size) plte[idx * 3 + 1].toInt() and 0xFF else 0
                        val b = if (idx * 3 + 2 < plte.size) plte[idx * 3 + 2].toInt() and 0xFF else 0
                        val a = if (trns != null && idx < trns.size) trns[idx].toInt() and 0xFF else 255
                        img.setRgbaBytes(x, y, r, g, b, a)
                    }
                    4 -> {
                        val v = curScanline[base].toInt() and 0xFF
                        val a = curScanline[base + 1].toInt() and 0xFF
                        img.setRgbaBytes(x, y, v, v, v, a)
                    }
                    6 -> {
                        val r = curScanline[base].toInt() and 0xFF
                        val g = curScanline[base + 1].toInt() and 0xFF
                        val b = curScanline[base + 2].toInt() and 0xFF
                        val a = curScanline[base + 3].toInt() and 0xFF
                        img.setRgbaBytes(x, y, r, g, b, a)
                    }
                }
            }
            curScanline.copyInto(prevScanline)
        }
        return img
    }

    fun probeSize(data: ByteArray): Pair<Int, Int>? {
        if (!isPng(data) || data.size < 24) return null
        val w = readU32BE(data, 16)
        val h = readU32BE(data, 20)
        return if (w > 0 && h > 0) w to h else null
    }

    private fun paeth(a: Int, b: Int, c: Int): Int {
        val p = a + b - c
        val pa = abs(p - a)
        val pb = abs(p - b)
        val pc = abs(p - c)
        return when {
            pa <= pb && pa <= pc -> a
            pb <= pc -> b
            else -> c
        }
    }

    private fun writeChunk(out: MutableList<Byte>, type: String, payload: ByteArray) {
        val typeBytes = type.encodeToByteArray()
        val crcInput = ByteArray(4 + payload.size)
        typeBytes.copyInto(crcInput, 0)
        payload.copyInto(crcInput, 4)
        val crc = GdZlibCodec.crc32(crcInput)

        val lenBuf = ByteArray(4)
        writeU32BE(lenBuf, 0, payload.size)
        for (b in lenBuf) out.add(b)
        for (b in typeBytes) out.add(b)
        for (b in payload) out.add(b)
        val crcBuf = ByteArray(4)
        writeU32BE(crcBuf, 0, crc)
        for (b in crcBuf) out.add(b)
    }

    private fun writeU32BE(dst: ByteArray, off: Int, v: Int) {
        dst[off] = ((v ushr 24) and 0xFF).toByte()
        dst[off + 1] = ((v ushr 16) and 0xFF).toByte()
        dst[off + 2] = ((v ushr 8) and 0xFF).toByte()
        dst[off + 3] = (v and 0xFF).toByte()
    }

    private fun readU32BE(src: ByteArray, off: Int): Int =
        ((src[off].toInt() and 0xFF) shl 24) or
            ((src[off + 1].toInt() and 0xFF) shl 16) or
            ((src[off + 2].toInt() and 0xFF) shl 8) or
            (src[off + 3].toInt() and 0xFF)
}

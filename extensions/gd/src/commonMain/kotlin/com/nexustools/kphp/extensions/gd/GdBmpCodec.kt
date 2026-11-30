package com.nexustools.kphp.extensions.gd

import kotlin.math.abs

/**
 * Pure-Kotlin 24-bit and 32-bit Windows BMP encoder and decoder.
 */
object GdBmpCodec {
    fun isBmp(data: ByteArray): Boolean =
        data.size >= 26 && data[0] == 'B'.code.toByte() && data[1] == 'M'.code.toByte()

    fun probeSize(data: ByteArray): Pair<Int, Int>? {
        if (!isBmp(data)) return null
        val w = readInt32LE(data, 18)
        val h = abs(readInt32LE(data, 22))
        return if (w > 0 && h > 0) w to h else null
    }

    fun encode(img: GdImageBuffer): ByteArray {
        val w = img.width
        val h = img.height
        val rowStride = ((w * 3 + 3) / 4) * 4
        val pixelBytes = rowStride * h
        val headerSize = 54
        val out = ByteArray(headerSize + pixelBytes)
        out[0] = 'B'.code.toByte()
        out[1] = 'M'.code.toByte()
        writeInt32LE(out, 2, out.size)
        writeInt32LE(out, 10, headerSize)
        writeInt32LE(out, 14, 40) // BITMAPINFOHEADER
        writeInt32LE(out, 18, w)
        writeInt32LE(out, 22, h) // bottom-up
        out[26] = 1; out[27] = 0 // planes = 1
        out[28] = 24; out[29] = 0 // 24 bpp
        writeInt32LE(out, 34, pixelBytes)

        for (y in 0 until h) {
            val srcY = h - 1 - y
            val rowOff = headerSize + y * rowStride
            for (x in 0 until w) {
                val rgba = img.getRgbaBytes(x, srcY)
                val p = rowOff + x * 3
                out[p] = rgba[2].toByte()
                out[p + 1] = rgba[1].toByte()
                out[p + 2] = rgba[0].toByte()
            }
        }
        return out
    }

    fun decode(data: ByteArray): GdImageBuffer {
        if (!isBmp(data)) throw IllegalArgumentException("Not a valid BMP file")
        val pixelOffset = readInt32LE(data, 10)
        val w = readInt32LE(data, 18)
        val rawH = readInt32LE(data, 22)
        val topDown = rawH < 0
        val h = abs(rawH)
        val bpp = (data[28].toInt() and 0xFF) or ((data[29].toInt() and 0xFF) shl 8)
        if (w <= 0 || h <= 0 || (bpp != 24 && bpp != 32)) {
            throw IllegalArgumentException("Unsupported BMP format (w=$w h=$h bpp=$bpp)")
        }
        val bytesPerPx = bpp / 8
        val rowStride = ((w * bytesPerPx + 3) / 4) * 4
        val img = GdImageBuffer(w, h, isTrueColor = true)
        if (bpp == 32) img.saveAlpha = true
        for (y in 0 until h) {
            val dstY = if (topDown) y else (h - 1 - y)
            val rowOff = pixelOffset + y * rowStride
            if (rowOff + w * bytesPerPx > data.size) break
            for (x in 0 until w) {
                val p = rowOff + x * bytesPerPx
                val b = data[p].toInt() and 0xFF
                val g = data[p + 1].toInt() and 0xFF
                val r = data[p + 2].toInt() and 0xFF
                val a = if (bytesPerPx == 4) (data[p + 3].toInt() and 0xFF) else 255
                img.setRgbaBytes(x, dstY, r, g, b, a)
            }
        }
        return img
    }

    private fun writeInt32LE(dst: ByteArray, off: Int, v: Int) {
        dst[off] = (v and 0xFF).toByte()
        dst[off + 1] = ((v ushr 8) and 0xFF).toByte()
        dst[off + 2] = ((v ushr 16) and 0xFF).toByte()
        dst[off + 3] = ((v ushr 24) and 0xFF).toByte()
    }

    private fun readInt32LE(src: ByteArray, off: Int): Int =
        (src[off].toInt() and 0xFF) or
            ((src[off + 1].toInt() and 0xFF) shl 8) or
            ((src[off + 2].toInt() and 0xFF) shl 16) or
            ((src[off + 3].toInt() and 0xFF) shl 24)
}

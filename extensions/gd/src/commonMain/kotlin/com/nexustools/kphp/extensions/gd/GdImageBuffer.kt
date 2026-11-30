package com.nexustools.kphp.extensions.gd

/**
 * RGBA pixel buffer backing a PHP `GdImage` instance.
 *
 * Internally stores PHP GD's packed color integer format:
 * bits 24..30 = GD alpha (0 = opaque, 127 = transparent),
 * bits 16..23 = Red (0..255),
 * bits 8..15  = Green (0..255),
 * bits 0..7   = Blue (0..255).
 */
class GdImageBuffer(
    val width: Int,
    val height: Int,
    val isTrueColor: Boolean = true
) {
    val pixels: IntArray = IntArray(width * height)
    val palette: MutableList<Int> = mutableListOf()
    var alphaBlending: Boolean = isTrueColor
    var saveAlpha: Boolean = false
    var transparentColor: Int = -1
    var destroyed: Boolean = false

    fun inBounds(x: Int, y: Int): Boolean = x in 0 until width && y in 0 until height

    fun getRawPixel(x: Int, y: Int): Int {
        if (!inBounds(x, y)) return 0
        return pixels[y * width + x]
    }

    fun setRawPixel(x: Int, y: Int, gdColor: Int) {
        if (!inBounds(x, y)) return
        pixels[y * width + x] = gdColor and 0x7FFFFFFF
    }

    fun drawPixel(x: Int, y: Int, gdColor: Int) {
        if (!inBounds(x, y)) return
        val srcAlphaGd = (gdColor ushr 24) and 0x7F
        if (!alphaBlending || srcAlphaGd == 0) {
            pixels[y * width + x] = gdColor and 0x7FFFFFFF
            return
        }
        if (srcAlphaGd >= 127) return
        val dst = pixels[y * width + x]
        val dstAlphaGd = (dst ushr 24) and 0x7F
        val sr = (gdColor ushr 16) and 0xFF
        val sg = (gdColor ushr 8) and 0xFF
        val sb = gdColor and 0xFF
        val dr = (dst ushr 16) and 0xFF
        val dg = (dst ushr 8) and 0xFF
        val db = dst and 0xFF

        val sa = 1.0 - (srcAlphaGd / 127.0)
        val da = 1.0 - (dstAlphaGd / 127.0)
        val outA = sa + da * (1.0 - sa)
        val nr: Int
        val ng: Int
        val nb: Int
        if (outA <= 1e-9) {
            nr = 0; ng = 0; nb = 0
        } else {
            nr = ((sr * sa + dr * da * (1.0 - sa)) / outA).toInt().coerceIn(0, 255)
            ng = ((sg * sa + dg * da * (1.0 - sa)) / outA).toInt().coerceIn(0, 255)
            nb = ((sb * sa + db * da * (1.0 - sa)) / outA).toInt().coerceIn(0, 255)
        }
        val outAlphaGd = ((1.0 - outA) * 127.0).toInt().coerceIn(0, 127)
        pixels[y * width + x] = packGdColor(nr, ng, nb, outAlphaGd)
    }

    fun getRgbaBytes(x: Int, y: Int): IntArray {
        val c = getRawPixel(x, y)
        val r = (c ushr 16) and 0xFF
        val g = (c ushr 8) and 0xFF
        val b = c and 0xFF
        val gdAlpha = (c ushr 24) and 0x7F
        val a255 = if (c == transparentColor && transparentColor >= 0) {
            0
        } else {
            255 - ((gdAlpha * 255 + 63) / 127)
        }
        return intArrayOf(r, g, b, a255.coerceIn(0, 255))
    }

    fun setRgbaBytes(x: Int, y: Int, r: Int, g: Int, b: Int, a255: Int) {
        val gdAlpha = (((255 - a255.coerceIn(0, 255)) * 127) + 127) / 255
        setRawPixel(x, y, packGdColor(r, g, b, gdAlpha))
    }

    companion object {
        fun packGdColor(r: Int, g: Int, b: Int, alphaGd: Int = 0): Int =
            ((alphaGd.coerceIn(0, 127) shl 24) or
                ((r.coerceIn(0, 255)) shl 16) or
                ((g.coerceIn(0, 255)) shl 8) or
                (b.coerceIn(0, 255)))

        fun gdAlphaTo255(alphaGd: Int): Int = (255 - ((alphaGd.coerceIn(0, 127) * 255 + 63) / 127)).coerceIn(0, 255)

        fun alpha255ToGd(a255: Int): Int = (((255 - a255.coerceIn(0, 255)) * 127) + 127) / 255
    }
}

package com.nexustools.kphp.extensions.gd

import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.floor
import kotlin.math.roundToInt
import kotlin.math.sin

/**
 * Raster drawing primitives, bitmap font renderer, resampling, cropping, rotation,
 * flipping, and `IMG_FILTER_*` image filters for [GdImageBuffer].
 */
object GdDrawingOps {
    const val IMG_FILTER_NEGATE = 0
    const val IMG_FILTER_GRAYSCALE = 1
    const val IMG_FILTER_BRIGHTNESS = 2
    const val IMG_FILTER_CONTRAST = 3
    const val IMG_FILTER_COLORIZE = 4
    const val IMG_FILTER_EDGEDETECT = 5
    const val IMG_FILTER_EMBOSS = 6
    const val IMG_FILTER_GAUSSIAN_BLUR = 7
    const val IMG_FILTER_SELECTIVE_BLUR = 8
    const val IMG_FILTER_MEAN_REMOVAL = 9
    const val IMG_FILTER_SMOOTH = 10
    const val IMG_FILTER_PIXELATE = 11

    const val IMG_FLIP_HORIZONTAL = 1
    const val IMG_FLIP_VERTICAL = 2
    const val IMG_FLIP_BOTH = 3

    fun drawLine(img: GdImageBuffer, x1: Int, y1: Int, x2: Int, y2: Int, color: Int) {
        var cx = x1
        var cy = y1
        val dx = abs(x2 - x1)
        val dy = -abs(y2 - y1)
        val sx = if (x1 < x2) 1 else -1
        val sy = if (y1 < y2) 1 else -1
        var err = dx + dy
        while (true) {
            img.drawPixel(cx, cy, color)
            if (cx == x2 && cy == y2) break
            val e2 = 2 * err
            if (e2 >= dy) {
                err += dy
                cx += sx
            }
            if (e2 <= dx) {
                err += dx
                cy += sy
            }
        }
    }

    fun drawRect(img: GdImageBuffer, x1: Int, y1: Int, x2: Int, y2: Int, color: Int) {
        val minX = minOf(x1, x2)
        val maxX = maxOf(x1, x2)
        val minY = minOf(y1, y2)
        val maxY = maxOf(y1, y2)
        for (x in minX..maxX) {
            img.drawPixel(x, minY, color)
            if (maxY != minY) img.drawPixel(x, maxY, color)
        }
        for (y in (minY + 1) until maxY) {
            img.drawPixel(minX, y, color)
            if (maxX != minX) img.drawPixel(maxX, y, color)
        }
    }

    fun fillRect(img: GdImageBuffer, x1: Int, y1: Int, x2: Int, y2: Int, color: Int) {
        val minX = minOf(x1, x2).coerceAtLeast(0)
        val maxX = maxOf(x1, x2).coerceAtMost(img.width - 1)
        val minY = minOf(y1, y2).coerceAtLeast(0)
        val maxY = maxOf(y1, y2).coerceAtMost(img.height - 1)
        for (y in minY..maxY) {
            for (x in minX..maxX) {
                img.drawPixel(x, y, color)
            }
        }
    }

    fun fillEllipse(img: GdImageBuffer, cx: Int, cy: Int, width: Int, height: Int, color: Int) {
        if (width <= 0 || height <= 0) return
        val rx = width / 2.0
        val ry = height / 2.0
        val rx2 = rx * rx
        val ry2 = ry * ry
        val minY = (cy - ry.toInt() - 1).coerceAtLeast(0)
        val maxY = (cy + ry.toInt() + 1).coerceAtMost(img.height - 1)
        val minX = (cx - rx.toInt() - 1).coerceAtLeast(0)
        val maxX = (cx + rx.toInt() + 1).coerceAtMost(img.width - 1)
        for (y in minY..maxY) {
            val dy = y - cy
            val dyNorm = (dy * dy) / ry2
            for (x in minX..maxX) {
                val dx = x - cx
                if ((dx * dx) / rx2 + dyNorm <= 1.0) {
                    img.drawPixel(x, y, color)
                }
            }
        }
    }

    fun drawEllipse(img: GdImageBuffer, cx: Int, cy: Int, width: Int, height: Int, color: Int) {
        if (width <= 0 || height <= 0) return
        val rx = width / 2.0
        val ry = height / 2.0
        val steps = maxOf(32, ((rx + ry) * 6).toInt())
        var prevX = (cx + rx).roundToInt()
        var prevY = cy
        for (i in 1..steps) {
            val angle = (2.0 * PI * i) / steps
            val nx = (cx + rx * cos(angle)).roundToInt()
            val ny = (cy + ry * sin(angle)).roundToInt()
            drawLine(img, prevX, prevY, nx, ny, color)
            prevX = nx
            prevY = ny
        }
    }

    fun drawArc(img: GdImageBuffer, cx: Int, cy: Int, width: Int, height: Int, startDeg: Int, endDeg: Int, color: Int) {
        if (width <= 0 || height <= 0) return
        val rx = width / 2.0
        val ry = height / 2.0
        var s = startDeg.toDouble()
        var e = endDeg.toDouble()
        if (e <= s) e += 360.0
        val steps = maxOf(16, (((e - s) / 360.0) * (rx + ry) * 6).toInt())
        var prevX = (cx + rx * cos(s * PI / 180.0)).roundToInt()
        var prevY = (cy + ry * sin(s * PI / 180.0)).roundToInt()
        for (i in 1..steps) {
            val deg = s + (e - s) * i / steps
            val rad = deg * PI / 180.0
            val nx = (cx + rx * cos(rad)).roundToInt()
            val ny = (cy + ry * sin(rad)).roundToInt()
            drawLine(img, prevX, prevY, nx, ny, color)
            prevX = nx
            prevY = ny
        }
    }

    fun floodFill(img: GdImageBuffer, startX: Int, startY: Int, fillColor: Int) {
        if (!img.inBounds(startX, startY)) return
        val target = img.getRawPixel(startX, startY)
        val cleanFill = fillColor and 0x7FFFFFFF
        if (target == cleanFill) return
        val queue = ArrayDeque<Int>()
        queue.addLast(startY * img.width + startX)
        val visited = BooleanArray(img.width * img.height)
        visited[startY * img.width + startX] = true
        while (queue.isNotEmpty()) {
            val p = queue.removeFirst()
            val x = p % img.width
            val y = p / img.width
            if (img.getRawPixel(x, y) != target) continue
            img.setRawPixel(x, y, cleanFill)
            if (x > 0 && !visited[p - 1]) { visited[p - 1] = true; queue.addLast(p - 1) }
            if (x + 1 < img.width && !visited[p + 1]) { visited[p + 1] = true; queue.addLast(p + 1) }
            if (y > 0 && !visited[p - img.width]) { visited[p - img.width] = true; queue.addLast(p - img.width) }
            if (y + 1 < img.height && !visited[p + img.width]) { visited[p + img.width] = true; queue.addLast(p + img.width) }
        }
    }

    fun floodFillToBorder(img: GdImageBuffer, startX: Int, startY: Int, borderColor: Int, fillColor: Int) {
        if (!img.inBounds(startX, startY)) return
        val cleanBorder = borderColor and 0x7FFFFFFF
        val cleanFill = fillColor and 0x7FFFFFFF
        if (img.getRawPixel(startX, startY) == cleanBorder) return
        val queue = ArrayDeque<Int>()
        val visited = BooleanArray(img.width * img.height)
        val startIdx = startY * img.width + startX
        visited[startIdx] = true
        queue.addLast(startIdx)
        while (queue.isNotEmpty()) {
            val p = queue.removeFirst()
            val x = p % img.width
            val y = p / img.width
            val cur = img.getRawPixel(x, y)
            if (cur == cleanBorder || cur == cleanFill) continue
            img.setRawPixel(x, y, cleanFill)
            if (x > 0 && !visited[p - 1]) { visited[p - 1] = true; queue.addLast(p - 1) }
            if (x + 1 < img.width && !visited[p + 1]) { visited[p + 1] = true; queue.addLast(p + 1) }
            if (y > 0 && !visited[p - img.width]) { visited[p - img.width] = true; queue.addLast(p - img.width) }
            if (y + 1 < img.height && !visited[p + img.width]) { visited[p + img.width] = true; queue.addLast(p + img.width) }
        }
    }

    fun drawPolygon(img: GdImageBuffer, points: List<Pair<Int, Int>>, color: Int) {
        if (points.size < 2) return
        for (i in points.indices) {
            val a = points[i]
            val b = points[(i + 1) % points.size]
            drawLine(img, a.first, a.second, b.first, b.second, color)
        }
    }

    fun fillPolygon(img: GdImageBuffer, points: List<Pair<Int, Int>>, color: Int) {
        if (points.size < 3) return
        val minY = points.minOf { it.second }.coerceAtLeast(0)
        val maxY = points.maxOf { it.second }.coerceAtMost(img.height - 1)
        val xs = mutableListOf<Int>()
        for (y in minY..maxY) {
            xs.clear()
            for (i in points.indices) {
                val (x1, y1) = points[i]
                val (x2, y2) = points[(i + 1) % points.size]
                if ((y1 <= y && y2 > y) || (y2 <= y && y1 > y)) {
                    val ix = x1 + ((y - y1).toDouble() / (y2 - y1) * (x2 - x1)).roundToInt()
                    xs.add(ix)
                }
            }
            xs.sort()
            var i = 0
            while (i + 1 < xs.size) {
                val sx = xs[i].coerceAtLeast(0)
                val ex = xs[i + 1].coerceAtMost(img.width - 1)
                for (x in sx..ex) img.drawPixel(x, y, color)
                i += 2
            }
        }
    }

    fun fontWidth(font: Int): Int = when {
        font <= 1 -> 5
        font == 2 -> 6
        font == 3 -> 7
        font == 4 -> 8
        else -> 9
    }

    fun fontHeight(font: Int): Int = when {
        font <= 1 -> 8
        font == 2 -> 12
        font == 3 -> 13
        font == 4 -> 16
        else -> 15
    }

    fun drawChar(img: GdImageBuffer, font: Int, x: Int, y: Int, ch: Char, color: Int) {
        val glyph = glyphBitmap5x7(ch)
        val scaleX = if (font >= 4) 2 else 1
        val scaleY = if (font >= 4) 2 else 1
        for (row in 0 until 7) {
            val bits = glyph[row]
            for (col in 0 until 5) {
                if (((bits ushr (4 - col)) and 1) != 0) {
                    for (sy in 0 until scaleY) {
                        for (sx in 0 until scaleX) {
                            img.drawPixel(x + col * scaleX + sx, y + row * scaleY + sy, color)
                        }
                    }
                }
            }
        }
    }

    fun drawString(img: GdImageBuffer, font: Int, x: Int, y: Int, text: String, color: Int) {
        val advance = fontWidth(font)
        var cx = x
        for (ch in text) {
            drawChar(img, font, cx, y, ch, color)
            cx += advance
        }
    }

    fun drawStringUp(img: GdImageBuffer, font: Int, x: Int, y: Int, text: String, color: Int) {
        val advance = fontWidth(font)
        var cy = y
        for (ch in text) {
            val glyph = glyphBitmap5x7(ch)
            for (row in 0 until 7) {
                val bits = glyph[row]
                for (col in 0 until 5) {
                    if (((bits ushr (4 - col)) and 1) != 0) {
                        img.drawPixel(x + row, cy - col, color)
                    }
                }
            }
            cy -= advance
        }
    }

    fun copy(dst: GdImageBuffer, src: GdImageBuffer, dstX: Int, dstY: Int, srcX: Int, srcY: Int, srcW: Int, srcH: Int) {
        for (y in 0 until srcH) {
            for (x in 0 until srcW) {
                if (src.inBounds(srcX + x, srcY + y) && dst.inBounds(dstX + x, dstY + y)) {
                    dst.drawPixel(dstX + x, dstY + y, src.getRawPixel(srcX + x, srcY + y))
                }
            }
        }
    }

    fun copyMerge(dst: GdImageBuffer, src: GdImageBuffer, dstX: Int, dstY: Int, srcX: Int, srcY: Int, srcW: Int, srcH: Int, pct: Int) {
        val p = pct.coerceIn(0, 100) / 100.0
        for (y in 0 until srcH) {
            for (x in 0 until srcW) {
                val sx = srcX + x
                val sy = srcY + y
                val dx = dstX + x
                val dy = dstY + y
                if (!src.inBounds(sx, sy) || !dst.inBounds(dx, dy)) continue
                val sRgba = src.getRgbaBytes(sx, sy)
                val dRgba = dst.getRgbaBytes(dx, dy)
                val r = (dRgba[0] * (1.0 - p) + sRgba[0] * p).roundToInt().coerceIn(0, 255)
                val g = (dRgba[1] * (1.0 - p) + sRgba[1] * p).roundToInt().coerceIn(0, 255)
                val b = (dRgba[2] * (1.0 - p) + sRgba[2] * p).roundToInt().coerceIn(0, 255)
                dst.setRgbaBytes(dx, dy, r, g, b, dRgba[3])
            }
        }
    }

    fun copyResampled(
        dst: GdImageBuffer,
        src: GdImageBuffer,
        dstX: Int,
        dstY: Int,
        srcX: Int,
        srcY: Int,
        dstW: Int,
        dstH: Int,
        srcW: Int,
        srcH: Int
    ) {
        if (dstW <= 0 || dstH <= 0 || srcW <= 0 || srcH <= 0) return
        for (dy in 0 until dstH) {
            val syF = srcY + (dy + 0.5) * srcH / dstH - 0.5
            val y0 = floor(syF).toInt().coerceIn(0, src.height - 1)
            val y1 = (y0 + 1).coerceIn(0, src.height - 1)
            val wy = (syF - floor(syF)).coerceIn(0.0, 1.0)
            for (dx in 0 until dstW) {
                if (!dst.inBounds(dstX + dx, dstY + dy)) continue
                val sxF = srcX + (dx + 0.5) * srcW / dstW - 0.5
                val x0 = floor(sxF).toInt().coerceIn(0, src.width - 1)
                val x1 = (x0 + 1).coerceIn(0, src.width - 1)
                val wx = (sxF - floor(sxF)).coerceIn(0.0, 1.0)

                val c00 = src.getRgbaBytes(x0, y0)
                val c10 = src.getRgbaBytes(x1, y0)
                val c01 = src.getRgbaBytes(x0, y1)
                val c11 = src.getRgbaBytes(x1, y1)

                val w00 = (1.0 - wx) * (1.0 - wy)
                val w10 = wx * (1.0 - wy)
                val w01 = (1.0 - wx) * wy
                val w11 = wx * wy

                val r = (c00[0] * w00 + c10[0] * w10 + c01[0] * w01 + c11[0] * w11).roundToInt().coerceIn(0, 255)
                val g = (c00[1] * w00 + c10[1] * w10 + c01[1] * w01 + c11[1] * w11).roundToInt().coerceIn(0, 255)
                val b = (c00[2] * w00 + c10[2] * w10 + c01[2] * w01 + c11[2] * w11).roundToInt().coerceIn(0, 255)
                val a = (c00[3] * w00 + c10[3] * w10 + c01[3] * w01 + c11[3] * w11).roundToInt().coerceIn(0, 255)
                dst.drawPixel(dstX + dx, dstY + dy, GdImageBuffer.packGdColor(r, g, b, GdImageBuffer.alpha255ToGd(a)))
            }
        }
    }

    fun copyResized(
        dst: GdImageBuffer,
        src: GdImageBuffer,
        dstX: Int,
        dstY: Int,
        srcX: Int,
        srcY: Int,
        dstW: Int,
        dstH: Int,
        srcW: Int,
        srcH: Int
    ) {
        if (dstW <= 0 || dstH <= 0 || srcW <= 0 || srcH <= 0) return
        for (dy in 0 until dstH) {
            val sy = srcY + (dy * srcH) / dstH
            for (dx in 0 until dstW) {
                val sx = srcX + (dx * srcW) / dstW
                if (src.inBounds(sx, sy) && dst.inBounds(dstX + dx, dstY + dy)) {
                    dst.drawPixel(dstX + dx, dstY + dy, src.getRawPixel(sx, sy))
                }
            }
        }
    }

    fun crop(src: GdImageBuffer, x: Int, y: Int, w: Int, h: Int): GdImageBuffer {
        val out = GdImageBuffer(w.coerceAtLeast(1), h.coerceAtLeast(1), src.isTrueColor)
        out.saveAlpha = src.saveAlpha
        copy(out, src, 0, 0, x, y, w, h)
        return out
    }

    fun flip(img: GdImageBuffer, mode: Int) {
        val w = img.width
        val h = img.height
        val copy = img.pixels.copyOf()
        for (y in 0 until h) {
            val ny = if (mode == IMG_FLIP_VERTICAL || mode == IMG_FLIP_BOTH) h - 1 - y else y
            for (x in 0 until w) {
                val nx = if (mode == IMG_FLIP_HORIZONTAL || mode == IMG_FLIP_BOTH) w - 1 - x else x
                img.pixels[ny * w + nx] = copy[y * w + x]
            }
        }
    }

    fun rotate(src: GdImageBuffer, angleDeg: Double, bgColor: Int): GdImageBuffer {
        val rad = -angleDeg * PI / 180.0
        val cosA = cos(rad)
        val sinA = sin(rad)
        val w = src.width
        val h = src.height
        val newW = (abs(w * cosA) + abs(h * sinA)).roundToInt().coerceAtLeast(1)
        val newH = (abs(w * sinA) + abs(h * cosA)).roundToInt().coerceAtLeast(1)
        val out = GdImageBuffer(newW, newH, isTrueColor = true)
        out.saveAlpha = true
        out.pixels.fill(bgColor and 0x7FFFFFFF)
        val cxOld = (w - 1) / 2.0
        val cyOld = (h - 1) / 2.0
        val cxNew = (newW - 1) / 2.0
        val cyNew = (newH - 1) / 2.0
        for (y in 0 until newH) {
            val dy = y - cyNew
            for (x in 0 until newW) {
                val dx = x - cxNew
                val sx = (dx * cosA + dy * sinA + cxOld).roundToInt()
                val sy = (-dx * sinA + dy * cosA + cyOld).roundToInt()
                if (src.inBounds(sx, sy)) {
                    out.setRawPixel(x, y, src.getRawPixel(sx, sy))
                }
            }
        }
        return out
    }

    fun applyFilter(img: GdImageBuffer, filterType: Int, arg1: Int = 0, arg2: Int = 0, arg3: Int = 0, arg4: Int = 0): Boolean {
        val w = img.width
        val h = img.height
        when (filterType) {
            IMG_FILTER_NEGATE -> {
                for (i in img.pixels.indices) {
                    val p = img.pixels[i]
                    val a = (p ushr 24) and 0x7F
                    val r = 255 - ((p ushr 16) and 0xFF)
                    val g = 255 - ((p ushr 8) and 0xFF)
                    val b = 255 - (p and 0xFF)
                    img.pixels[i] = GdImageBuffer.packGdColor(r, g, b, a)
                }
            }
            IMG_FILTER_GRAYSCALE -> {
                for (i in img.pixels.indices) {
                    val p = img.pixels[i]
                    val a = (p ushr 24) and 0x7F
                    val r = (p ushr 16) and 0xFF
                    val g = (p ushr 8) and 0xFF
                    val b = p and 0xFF
                    val luma = (0.299 * r + 0.587 * g + 0.114 * b).roundToInt().coerceIn(0, 255)
                    img.pixels[i] = GdImageBuffer.packGdColor(luma, luma, luma, a)
                }
            }
            IMG_FILTER_BRIGHTNESS -> {
                for (i in img.pixels.indices) {
                    val p = img.pixels[i]
                    val a = (p ushr 24) and 0x7F
                    val r = (((p ushr 16) and 0xFF) + arg1).coerceIn(0, 255)
                    val g = (((p ushr 8) and 0xFF) + arg1).coerceIn(0, 255)
                    val b = ((p and 0xFF) + arg1).coerceIn(0, 255)
                    img.pixels[i] = GdImageBuffer.packGdColor(r, g, b, a)
                }
            }
            IMG_FILTER_CONTRAST -> {
                val factor = ((100.0 - arg1) / 100.0).let { it * it }
                for (i in img.pixels.indices) {
                    val p = img.pixels[i]
                    val a = (p ushr 24) and 0x7F
                    val r = (((((p ushr 16) and 0xFF) / 255.0 - 0.5) * factor + 0.5) * 255.0).roundToInt().coerceIn(0, 255)
                    val g = (((((p ushr 8) and 0xFF) / 255.0 - 0.5) * factor + 0.5) * 255.0).roundToInt().coerceIn(0, 255)
                    val b = ((((p and 0xFF) / 255.0 - 0.5) * factor + 0.5) * 255.0).roundToInt().coerceIn(0, 255)
                    img.pixels[i] = GdImageBuffer.packGdColor(r, g, b, a)
                }
            }
            IMG_FILTER_COLORIZE -> {
                for (i in img.pixels.indices) {
                    val p = img.pixels[i]
                    val a = (((p ushr 24) and 0x7F) + arg4).coerceIn(0, 127)
                    val r = (((p ushr 16) and 0xFF) + arg1).coerceIn(0, 255)
                    val g = (((p ushr 8) and 0xFF) + arg2).coerceIn(0, 255)
                    val b = ((p and 0xFF) + arg3).coerceIn(0, 255)
                    img.pixels[i] = GdImageBuffer.packGdColor(r, g, b, a)
                }
            }
            IMG_FILTER_EDGEDETECT -> convolve3x3(img, intArrayOf(-1, -1, -1, -1, 8, -1, -1, -1, -1), 1, 127)
            IMG_FILTER_EMBOSS -> convolve3x3(img, intArrayOf(1, 0, 0, 0, 0, 0, 0, 0, -1), 1, 127)
            IMG_FILTER_GAUSSIAN_BLUR -> convolve3x3(img, intArrayOf(1, 2, 1, 2, 4, 2, 1, 2, 1), 16, 0)
            IMG_FILTER_SELECTIVE_BLUR -> convolve3x3(img, intArrayOf(1, 1, 1, 1, 2, 1, 1, 1, 1), 10, 0)
            IMG_FILTER_MEAN_REMOVAL -> convolve3x3(img, intArrayOf(-1, -1, -1, -1, 9, -1, -1, -1, -1), 1, 0)
            IMG_FILTER_SMOOTH -> convolve3x3(img, intArrayOf(1, 1, 1, 1, arg1.coerceAtLeast(1), 1, 1, 1, 1), arg1.coerceAtLeast(1) + 8, 0)
            IMG_FILTER_PIXELATE -> {
                val blockSize = arg1.coerceAtLeast(1)
                var by = 0
                while (by < h) {
                    var bx = 0
                    while (bx < w) {
                        val c = img.getRawPixel(bx, by)
                        for (py in by until minOf(h, by + blockSize)) {
                            for (px in bx until minOf(w, bx + blockSize)) {
                                img.setRawPixel(px, py, c)
                            }
                        }
                        bx += blockSize
                    }
                    by += blockSize
                }
            }
            else -> return false
        }
        return true
    }

    private fun convolve3x3(img: GdImageBuffer, kernel: IntArray, divisor: Int, offset: Int) {
        val w = img.width
        val h = img.height
        val copy = img.pixels.copyOf()
        for (y in 0 until h) {
            for (x in 0 until w) {
                var sr = 0
                var sg = 0
                var sb = 0
                var kIdx = 0
                for (ky in -1..1) {
                    val sy = (y + ky).coerceIn(0, h - 1)
                    for (kx in -1..1) {
                        val sx = (x + kx).coerceIn(0, w - 1)
                        val p = copy[sy * w + sx]
                        val kv = kernel[kIdx++]
                        sr += ((p ushr 16) and 0xFF) * kv
                        sg += ((p ushr 8) and 0xFF) * kv
                        sb += (p and 0xFF) * kv
                    }
                }
                val a = (copy[y * w + x] ushr 24) and 0x7F
                val r = (sr / divisor + offset).coerceIn(0, 255)
                val g = (sg / divisor + offset).coerceIn(0, 255)
                val b = (sb / divisor + offset).coerceIn(0, 255)
                img.pixels[y * w + x] = GdImageBuffer.packGdColor(r, g, b, a)
            }
        }
    }

    private fun glyphBitmap5x7(ch: Char): IntArray = when (ch) {
        'A' -> intArrayOf(0b01110, 0b10001, 0b10001, 0b11111, 0b10001, 0b10001, 0b10001)
        'B' -> intArrayOf(0b11110, 0b10001, 0b10001, 0b11110, 0b10001, 0b10001, 0b11110)
        'C' -> intArrayOf(0b01110, 0b10001, 0b10000, 0b10000, 0b10000, 0b10001, 0b01110)
        'D' -> intArrayOf(0b11100, 0b10010, 0b10001, 0b10001, 0b10001, 0b10010, 0b11100)
        'E' -> intArrayOf(0b11111, 0b10000, 0b10000, 0b11110, 0b10000, 0b10000, 0b11111)
        'F' -> intArrayOf(0b11111, 0b10000, 0b10000, 0b11110, 0b10000, 0b10000, 0b10000)
        'G' -> intArrayOf(0b01110, 0b10001, 0b10000, 0b10111, 0b10001, 0b10001, 0b01110)
        'H' -> intArrayOf(0b10001, 0b10001, 0b10001, 0b11111, 0b10001, 0b10001, 0b10001)
        'I' -> intArrayOf(0b01110, 0b00100, 0b00100, 0b00100, 0b00100, 0b00100, 0b01110)
        'J' -> intArrayOf(0b00111, 0b00010, 0b00010, 0b00010, 0b10010, 0b10010, 0b01100)
        'K' -> intArrayOf(0b10001, 0b10010, 0b10100, 0b11000, 0b10100, 0b10010, 0b10001)
        'L' -> intArrayOf(0b10000, 0b10000, 0b10000, 0b10000, 0b10000, 0b10000, 0b11111)
        'M' -> intArrayOf(0b10001, 0b11011, 0b10101, 0b10101, 0b10001, 0b10001, 0b10001)
        'N' -> intArrayOf(0b10001, 0b11001, 0b10101, 0b10011, 0b10001, 0b10001, 0b10001)
        'O' -> intArrayOf(0b01110, 0b10001, 0b10001, 0b10001, 0b10001, 0b10001, 0b01110)
        'P' -> intArrayOf(0b11110, 0b10001, 0b10001, 0b11110, 0b10000, 0b10000, 0b10000)
        'Q' -> intArrayOf(0b01110, 0b10001, 0b10001, 0b10001, 0b10101, 0b10010, 0b01101)
        'R' -> intArrayOf(0b11110, 0b10001, 0b10001, 0b11110, 0b10100, 0b10010, 0b10001)
        'S' -> intArrayOf(0b01111, 0b10000, 0b10000, 0b01110, 0b00001, 0b00001, 0b11110)
        'T' -> intArrayOf(0b11111, 0b00100, 0b00100, 0b00100, 0b00100, 0b00100, 0b00100)
        'U' -> intArrayOf(0b10001, 0b10001, 0b10001, 0b10001, 0b10001, 0b10001, 0b01110)
        'V' -> intArrayOf(0b10001, 0b10001, 0b10001, 0b10001, 0b10001, 0b01010, 0b00100)
        'W' -> intArrayOf(0b10001, 0b10001, 0b10001, 0b10101, 0b10101, 0b11011, 0b10001)
        'X' -> intArrayOf(0b10001, 0b10001, 0b01010, 0b00100, 0b01010, 0b10001, 0b10001)
        'Y' -> intArrayOf(0b10001, 0b10001, 0b01010, 0b00100, 0b00100, 0b00100, 0b00100)
        'Z' -> intArrayOf(0b11111, 0b00001, 0b00010, 0b00100, 0b01000, 0b10000, 0b11111)
        '0' -> intArrayOf(0b01110, 0b10011, 0b10101, 0b10101, 0b11001, 0b10001, 0b01110)
        '1' -> intArrayOf(0b00100, 0b01100, 0b00100, 0b00100, 0b00100, 0b00100, 0b01110)
        '2' -> intArrayOf(0b01110, 0b10001, 0b00001, 0b00110, 0b01000, 0b10000, 0b11111)
        '3' -> intArrayOf(0b11110, 0b00001, 0b00001, 0b01110, 0b00001, 0b00001, 0b11110)
        '4' -> intArrayOf(0b00010, 0b00110, 0b01010, 0b10010, 0b11111, 0b00010, 0b00010)
        '5' -> intArrayOf(0b11111, 0b10000, 0b11110, 0b00001, 0b00001, 0b10001, 0b01110)
        '6' -> intArrayOf(0b01110, 0b10000, 0b10000, 0b11110, 0b10001, 0b10001, 0b01110)
        '7' -> intArrayOf(0b11111, 0b00001, 0b00010, 0b00100, 0b01000, 0b01000, 0b01000)
        '8' -> intArrayOf(0b01110, 0b10001, 0b10001, 0b01110, 0b10001, 0b10001, 0b01110)
        '9' -> intArrayOf(0b01110, 0b10001, 0b10001, 0b01111, 0b00001, 0b00001, 0b01110)
        ' ' -> intArrayOf(0, 0, 0, 0, 0, 0, 0)
        '-' -> intArrayOf(0, 0, 0, 0b11111, 0, 0, 0)
        '_' -> intArrayOf(0, 0, 0, 0, 0, 0, 0b11111)
        '.' -> intArrayOf(0, 0, 0, 0, 0, 0b01100, 0b01100)
        ':' -> intArrayOf(0, 0b01100, 0b01100, 0, 0b01100, 0b01100, 0)
        '!' -> intArrayOf(0b00100, 0b00100, 0b00100, 0b00100, 0b00100, 0, 0b00100)
        else -> {
            if (ch in 'a'..'z') glyphBitmap5x7(ch.uppercaseChar())
            else intArrayOf(0b11111, 0b10001, 0b10001, 0b10001, 0b10001, 0b10001, 0b11111)
        }
    }
}

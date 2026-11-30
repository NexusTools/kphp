package com.nexustools.kphp.extensions.gd

import kotlin.math.abs

/**
 * Pure-Kotlin GIF87a/GIF89a encoder and decoder implementing 256-color palette quantization,
 * Graphic Control Extension transparency, and variable-bit-width LZW compression/decompression.
 */
object GdGifCodec {
    fun isGif(data: ByteArray): Boolean {
        if (data.size < 6) return false
        val sig = data.decodeToString(0, 6)
        return sig == "GIF89a" || sig == "GIF87a"
    }

    fun probeSize(data: ByteArray): Pair<Int, Int>? {
        if (!isGif(data) || data.size < 10) return null
        val w = (data[6].toInt() and 0xFF) or ((data[7].toInt() and 0xFF) shl 8)
        val h = (data[8].toInt() and 0xFF) or ((data[9].toInt() and 0xFF) shl 8)
        return if (w > 0 && h > 0) w to h else null
    }

    fun encode(img: GdImageBuffer): ByteArray {
        val w = img.width
        val h = img.height
        val paletteList = ArrayList<Int>(256)
        val colorToIdx = LinkedHashMap<Int, Int>()
        var transparentIdx = -1

        // Reserve index 0 if any transparent pixel exists
        var hasTransparent = false
        for (y in 0 until h) {
            for (x in 0 until w) {
                if (img.getRgbaBytes(x, y)[3] < 128) {
                    hasTransparent = true
                    break
                }
            }
            if (hasTransparent) break
        }
        if (hasTransparent) {
            paletteList.add(0)
            transparentIdx = 0
        }

        val indices = ByteArray(w * h)
        for (y in 0 until h) {
            for (x in 0 until w) {
                val rgba = img.getRgbaBytes(x, y)
                if (rgba[3] < 128) {
                    indices[y * w + x] = transparentIdx.toByte()
                    continue
                }
                val rgb = (rgba[0] shl 16) or (rgba[1] shl 8) or rgba[2]
                var idx = colorToIdx[rgb]
                if (idx == null) {
                    if (paletteList.size < 256) {
                        idx = paletteList.size
                        paletteList.add(rgb)
                        colorToIdx[rgb] = idx
                    } else {
                        // Quantize to nearest existing palette entry
                        idx = nearestPaletteColor(paletteList, if (hasTransparent) 1 else 0, rgba[0], rgba[1], rgba[2])
                    }
                }
                indices[y * w + x] = idx.toByte()
            }
        }

        var colorTableBits = 1
        while ((1 shl colorTableBits) < paletteList.size && colorTableBits < 8) {
            colorTableBits++
        }
        val tableSize = 1 shl colorTableBits

        val out = ArrayList<Byte>(w * h + 1024)
        for (b in "GIF89a".encodeToByteArray()) out.add(b)
        writeU16LE(out, w)
        writeU16LE(out, h)
        // GCT flag=1, color res=7 (8-bit), sort=0, size=(colorTableBits-1)
        out.add((0x80 or (7 shl 4) or (colorTableBits - 1)).toByte())
        out.add(0) // background color index
        out.add(0) // pixel aspect ratio

        for (i in 0 until tableSize) {
            val rgb = if (i < paletteList.size) paletteList[i] else 0
            out.add(((rgb ushr 16) and 0xFF).toByte())
            out.add(((rgb ushr 8) and 0xFF).toByte())
            out.add((rgb and 0xFF).toByte())
        }

        if (transparentIdx >= 0) {
            out.add(0x21) // Extension Introducer
            out.add(0xF9.toByte()) // GCE
            out.add(4)
            out.add(0x01) // transparent color flag
            out.add(0); out.add(0) // delay
            out.add(transparentIdx.toByte())
            out.add(0) // block terminator
        }

        // Image Descriptor
        out.add(0x2C)
        writeU16LE(out, 0); writeU16LE(out, 0)
        writeU16LE(out, w); writeU16LE(out, h)
        out.add(0) // no local color table, not interlaced

        val minCodeSize = colorTableBits.coerceAtLeast(2)
        out.add(minCodeSize.toByte())
        val compressed = lzwEncode(indices, minCodeSize)
        var off = 0
        while (off < compressed.size) {
            val chunk = minOf(255, compressed.size - off)
            out.add(chunk.toByte())
            for (i in 0 until chunk) out.add(compressed[off + i])
            off += chunk
        }
        out.add(0) // sub-block terminator
        out.add(0x3B) // GIF Trailer
        return out.toByteArray()
    }

    fun decode(data: ByteArray): GdImageBuffer {
        if (!isGif(data) || data.size < 14) throw IllegalArgumentException("Not a valid GIF file")
        val width = readU16LE(data, 6)
        val height = readU16LE(data, 8)
        val packed = data[10].toInt() and 0xFF
        val hasGct = (packed and 0x80) != 0
        val gctSize = 1 shl ((packed and 0x07) + 1)
        var pos = 13
        var globalPalette: IntArray? = null
        if (hasGct) {
            globalPalette = IntArray(gctSize) { i ->
                val p = pos + i * 3
                if (p + 2 < data.size) {
                    ((data[p].toInt() and 0xFF) shl 16) or
                        ((data[p + 1].toInt() and 0xFF) shl 8) or
                        (data[p + 2].toInt() and 0xFF)
                } else 0
            }
            pos += gctSize * 3
        }

        val img = GdImageBuffer(width, height, isTrueColor = false)
        var transIdx = -1
        while (pos < data.size) {
            val block = data[pos++].toInt() and 0xFF
            when (block) {
                0x3B -> break // Trailer
                0x21 -> { // Extension
                    if (pos >= data.size) break
                    val label = data[pos++].toInt() and 0xFF
                    if (label == 0xF9 && pos + 5 < data.size) {
                        val bSize = data[pos].toInt() and 0xFF
                        val flags = data[pos + 1].toInt() and 0xFF
                        if ((flags and 0x01) != 0) {
                            transIdx = data[pos + 4].toInt() and 0xFF
                        }
                        pos += 1 + bSize
                        while (pos < data.size) {
                            val sub = data[pos++].toInt() and 0xFF
                            if (sub == 0) break
                            pos += sub
                        }
                    } else {
                        while (pos < data.size) {
                            val sub = data[pos++].toInt() and 0xFF
                            if (sub == 0) break
                            pos += sub
                        }
                    }
                }
                0x2C -> { // Image Descriptor
                    if (pos + 9 > data.size) break
                    val left = readU16LE(data, pos)
                    val top = readU16LE(data, pos + 2)
                    val iw = readU16LE(data, pos + 4)
                    val ih = readU16LE(data, pos + 6)
                    val imgPacked = data[pos + 8].toInt() and 0xFF
                    pos += 9
                    val hasLct = (imgPacked and 0x80) != 0
                    val interlaced = (imgPacked and 0x40) != 0
                    val lctSize = 1 shl ((imgPacked and 0x07) + 1)
                    val palette = if (hasLct) {
                        val lp = IntArray(lctSize) { i ->
                            val p = pos + i * 3
                            ((data[p].toInt() and 0xFF) shl 16) or
                                ((data[p + 1].toInt() and 0xFF) shl 8) or
                                (data[p + 2].toInt() and 0xFF)
                        }
                        pos += lctSize * 3
                        lp
                    } else {
                        globalPalette ?: IntArray(256)
                    }
                    if (pos >= data.size) break
                    val minCodeSize = data[pos++].toInt() and 0xFF
                    val lzwBytes = ArrayList<Byte>()
                    while (pos < data.size) {
                        val sub = data[pos++].toInt() and 0xFF
                        if (sub == 0) break
                        val end = minOf(data.size, pos + sub)
                        for (i in pos until end) lzwBytes.add(data[i])
                        pos = end
                    }
                    val decoded = lzwDecode(lzwBytes.toByteArray(), minCodeSize, iw * ih)
                    var pxIdx = 0
                    val passes = if (interlaced) intArrayOf(0, 8, 4, 8, 2, 4, 1, 2) else intArrayOf(0, 1)
                    var pIdx = 0
                    while (pIdx < passes.size) {
                        var y = passes[pIdx]
                        val step = passes[pIdx + 1]
                        while (y < ih) {
                            for (x in 0 until iw) {
                                if (pxIdx >= decoded.size) break
                                val ci = decoded[pxIdx++].toInt() and 0xFF
                                val gx = left + x
                                val gy = top + y
                                if (img.inBounds(gx, gy)) {
                                    if (ci == transIdx) {
                                        img.setRgbaBytes(gx, gy, 0, 0, 0, 0)
                                    } else {
                                        val rgb = if (ci < palette.size) palette[ci] else 0
                                        img.setRgbaBytes(gx, gy, (rgb ushr 16) and 0xFF, (rgb ushr 8) and 0xFF, rgb and 0xFF, 255)
                                    }
                                }
                            }
                            y += step
                        }
                        pIdx += 2
                    }
                    break // Decode first frame
                }
                else -> break
            }
        }
        return img
    }

    private fun lzwEncode(indices: ByteArray, minCodeSize: Int): ByteArray {
        val clearCode = 1 shl minCodeSize
        val eoiCode = clearCode + 1
        var codeSize = minCodeSize + 1
        var nextCode = eoiCode + 1
        val dict = HashMap<Long, Int>(4096)

        val out = ArrayList<Byte>(indices.size)
        var bitBuf = 0
        var bitCount = 0
        fun emit(code: Int, width: Int) {
            bitBuf = bitBuf or (code shl bitCount)
            bitCount += width
            while (bitCount >= 8) {
                out.add((bitBuf and 0xFF).toByte())
                bitBuf = bitBuf ushr 8
                bitCount -= 8
            }
        }

        emit(clearCode, codeSize)
        if (indices.isEmpty()) {
            emit(eoiCode, codeSize)
            if (bitCount > 0) out.add((bitBuf and 0xFF).toByte())
            return out.toByteArray()
        }

        var prefix = indices[0].toInt() and 0xFF
        for (i in 1 until indices.size) {
            val k = indices[i].toInt() and 0xFF
            val key = (prefix.toLong() shl 12) or k.toLong()
            val found = dict[key]
            if (found != null) {
                prefix = found
            } else {
                emit(prefix, codeSize)
                if (nextCode < 4096) {
                    dict[key] = nextCode
                    if (nextCode == (1 shl codeSize) && codeSize < 12) {
                        codeSize++
                    }
                    nextCode++
                } else {
                    emit(clearCode, codeSize)
                    dict.clear()
                    codeSize = minCodeSize + 1
                    nextCode = eoiCode + 1
                }
                prefix = k
            }
        }
        emit(prefix, codeSize)
        emit(eoiCode, codeSize)
        if (bitCount > 0) out.add((bitBuf and 0xFF).toByte())
        return out.toByteArray()
    }

    private fun lzwDecode(data: ByteArray, minCodeSize: Int, expectedPixels: Int): ByteArray {
        val clearCode = 1 shl minCodeSize
        val eoiCode = clearCode + 1
        var codeSize = minCodeSize + 1
        var nextCode = eoiCode + 1

        val prefix = IntArray(4096)
        val suffix = IntArray(4096)
        val stack = IntArray(4096)

        var bitBuf = 0
        var bitCount = 0
        var bytePos = 0
        fun nextCode(): Int {
            while (bitCount < codeSize) {
                if (bytePos >= data.size) return eoiCode
                bitBuf = bitBuf or ((data[bytePos++].toInt() and 0xFF) shl bitCount)
                bitCount += 8
            }
            val c = bitBuf and ((1 shl codeSize) - 1)
            bitBuf = bitBuf ushr codeSize
            bitCount -= codeSize
            return c
        }

        val out = ByteArray(expectedPixels)
        var outPos = 0
        var oldCode = -1
        var firstChar = 0

        while (outPos < expectedPixels) {
            val code = nextCode()
            if (code == eoiCode) break
            if (code == clearCode) {
                codeSize = minCodeSize + 1
                nextCode = eoiCode + 1
                oldCode = -1
                continue
            }
            if (oldCode == -1) {
                if (code < clearCode) {
                    out[outPos++] = code.toByte()
                    firstChar = code
                    oldCode = code
                }
                continue
            }
            var cur = code
            var sp = 0
            if (cur >= nextCode) {
                stack[sp++] = firstChar
                cur = oldCode
            }
            while (cur >= clearCode) {
                if (sp >= stack.size) break
                stack[sp++] = suffix[cur]
                cur = prefix[cur]
            }
            firstChar = cur
            out[outPos++] = firstChar.toByte()
            while (sp > 0 && outPos < expectedPixels) {
                out[outPos++] = stack[--sp].toByte()
            }
            if (nextCode < 4096) {
                prefix[nextCode] = oldCode
                suffix[nextCode] = firstChar
                nextCode++
                if (nextCode == (1 shl codeSize) && codeSize < 12) {
                    codeSize++
                }
            }
            oldCode = code
        }
        return out
    }

    private fun nearestPaletteColor(palette: List<Int>, startIdx: Int, r: Int, g: Int, b: Int): Int {
        var bestIdx = startIdx
        var bestDist = Int.MAX_VALUE
        for (i in startIdx until palette.size) {
            val c = palette[i]
            val dr = r - ((c ushr 16) and 0xFF)
            val dg = g - ((c ushr 8) and 0xFF)
            val db = b - (c and 0xFF)
            val dist = dr * dr + dg * dg + db * db
            if (dist < bestDist) {
                bestDist = dist
                bestIdx = i
            }
        }
        return bestIdx
    }

    private fun writeU16LE(out: MutableList<Byte>, v: Int) {
        out.add((v and 0xFF).toByte())
        out.add(((v ushr 8) and 0xFF).toByte())
    }

    private fun readU16LE(src: ByteArray, off: Int): Int =
        (src[off].toInt() and 0xFF) or ((src[off + 1].toInt() and 0xFF) shl 8)
}

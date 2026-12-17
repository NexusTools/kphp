package com.nexustools.kphp.extensions.mbstring

/**
 * Pure-Kotlin multi-byte character encoding codec supporting `UTF-8`, `UTF-16`, `UTF-16BE`,
 * `UTF-16LE`, `ISO-8859-1`, `ASCII`, `Windows-1252`, and `HTML-ENTITIES`.
 */
object MbstringCodec {
    const val MB_CASE_UPPER = 0
    const val MB_CASE_LOWER = 1
    const val MB_CASE_TITLE = 2
    const val MB_CASE_FOLD = 3

    fun normalizeEncoding(raw: String?): String {
        val clean = raw?.trim()?.uppercase() ?: return "UTF-8"
        return when (clean) {
            "UTF8", "UTF-8" -> "UTF-8"
            "UTF16", "UTF-16" -> "UTF-16"
            "UTF16BE", "UTF-16BE" -> "UTF-16BE"
            "UTF16LE", "UTF-16LE" -> "UTF-16LE"
            "ISO-8859-1", "ISO8859-1", "LATIN1", "LATIN-1" -> "ISO-8859-1"
            "ASCII", "US-ASCII" -> "ASCII"
            "WINDOWS-1252", "CP1252" -> "Windows-1252"
            "HTML-ENTITIES", "HTML" -> "HTML-ENTITIES"
            else -> clean
        }
    }

    fun supportedEncodings(): List<String> = listOf(
        "UTF-8",
        "ASCII",
        "ISO-8859-1",
        "UTF-16",
        "UTF-16BE",
        "UTF-16LE",
        "Windows-1252",
        "HTML-ENTITIES"
    )

    fun checkEncoding(bytes: ByteArray, encodingRaw: String?): Boolean {
        val enc = normalizeEncoding(encodingRaw)
        return when (enc) {
            "ASCII" -> bytes.all { (it.toInt() and 0x80) == 0 }
            "ISO-8859-1", "Windows-1252", "HTML-ENTITIES" -> true
            "UTF-8" -> isValidUtf8(bytes)
            "UTF-16", "UTF-16BE", "UTF-16LE" -> isValidUtf16(bytes, littleEndian = enc == "UTF-16LE")
            else -> false
        }
    }

    fun detectEncoding(bytes: ByteArray, candidates: List<String>, strict: Boolean): String? {
        for (rawCand in candidates) {
            val enc = normalizeEncoding(rawCand)
            if (checkEncoding(bytes, enc)) return enc
        }
        return if (strict) null else candidates.firstOrNull()?.let(::normalizeEncoding) ?: "UTF-8"
    }

    fun decodeCodePoints(bytes: ByteArray, encodingRaw: String?): IntArray {
        val enc = normalizeEncoding(encodingRaw)
        return when (enc) {
            "ASCII" -> IntArray(bytes.size) { i ->
                val b = bytes[i].toInt() and 0xFF
                if (b <= 0x7F) b else '?'.code
            }
            "ISO-8859-1" -> IntArray(bytes.size) { i -> bytes[i].toInt() and 0xFF }
            "Windows-1252" -> IntArray(bytes.size) { i -> decodeWin1252(bytes[i].toInt() and 0xFF) }
            "UTF-16LE" -> decodeUtf16(bytes, littleEndian = true)
            "UTF-16BE" -> decodeUtf16(bytes, littleEndian = false)
            "UTF-16" -> {
                if (bytes.size >= 2 && (bytes[0].toInt() and 0xFF) == 0xFF && (bytes[1].toInt() and 0xFF) == 0xFE) {
                    decodeUtf16(bytes.copyOfRange(2, bytes.size), littleEndian = true)
                } else if (bytes.size >= 2 && (bytes[0].toInt() and 0xFF) == 0xFE && (bytes[1].toInt() and 0xFF) == 0xFF) {
                    decodeUtf16(bytes.copyOfRange(2, bytes.size), littleEndian = false)
                } else {
                    decodeUtf16(bytes, littleEndian = false)
                }
            }
            "HTML-ENTITIES" -> decodeHtmlEntities(bytes.decodeToString())
            else -> decodeUtf8CodePoints(bytes)
        }
    }

    fun encodeCodePoints(codePoints: IntArray, encodingRaw: String?): ByteArray {
        val enc = normalizeEncoding(encodingRaw)
        return when (enc) {
            "ASCII" -> ByteArray(codePoints.size) { i ->
                val cp = codePoints[i]
                if (cp in 0..0x7F) cp.toByte() else '?'.code.toByte()
            }
            "ISO-8859-1" -> ByteArray(codePoints.size) { i ->
                val cp = codePoints[i]
                if (cp in 0..0xFF) cp.toByte() else '?'.code.toByte()
            }
            "Windows-1252" -> ByteArray(codePoints.size) { i -> encodeWin1252(codePoints[i]) }
            "UTF-16LE" -> encodeUtf16(codePoints, littleEndian = true)
            "UTF-16BE", "UTF-16" -> encodeUtf16(codePoints, littleEndian = false)
            "HTML-ENTITIES" -> buildString {
                for (cp in codePoints) {
                    if (cp < 0x80) append(cp.toChar())
                    else append("&#").append(cp).append(';')
                }
            }.encodeToByteArray()
            else -> encodeUtf8CodePoints(codePoints)
        }
    }

    fun convertEncoding(bytes: ByteArray, toEncoding: String, fromEncoding: String?): ByteArray {
        val from = if (fromEncoding.isNullOrBlank() || fromEncoding.equals("auto", ignoreCase = true)) {
            detectEncoding(bytes, listOf("ASCII", "UTF-8", "ISO-8859-1"), strict = true) ?: "UTF-8"
        } else {
            fromEncoding
        }
        val cps = decodeCodePoints(bytes, from)
        return encodeCodePoints(cps, toEncoding)
    }

    fun codePointWidth(cp: Int): Int {
        if (cp < 0x20 || (cp in 0x7F..0x9F)) return 0
        if (isEastAsianWide(cp)) return 2
        return 1
    }

    fun stringWidth(bytes: ByteArray, encoding: String?): Int {
        val cps = decodeCodePoints(bytes, encoding)
        var w = 0
        for (cp in cps) w += codePointWidth(cp)
        return w
    }

    fun strimwidth(bytes: ByteArray, start: Int, width: Int, trimMarkerBytes: ByteArray, encoding: String?): ByteArray {
        val cps = decodeCodePoints(bytes, encoding)
        val normStart = if (start < 0) (cps.size + start).coerceAtLeast(0) else start.coerceAtMost(cps.size)
        val slice = cps.copyOfRange(normStart, cps.size)
        var total = 0
        for (cp in slice) total += codePointWidth(cp)
        if (total <= width) return encodeCodePoints(slice, encoding)

        val markerCps = decodeCodePoints(trimMarkerBytes, encoding)
        var markerWidth = 0
        for (cp in markerCps) markerWidth += codePointWidth(cp)
        val targetWidth = (width - markerWidth).coerceAtLeast(0)

        val out = mutableListOf<Int>()
        var acc = 0
        for (cp in slice) {
            val cw = codePointWidth(cp)
            if (acc + cw > targetWidth) break
            out.add(cp)
            acc += cw
        }
        for (cp in markerCps) out.add(cp)
        return encodeCodePoints(out.toIntArray(), encoding)
    }

    fun strcut(bytes: ByteArray, start: Int, length: Int?, encoding: String?): ByteArray {
        val enc = normalizeEncoding(encoding)
        if (bytes.isEmpty()) return ByteArray(0)
        val rawStart = if (start < 0) (bytes.size + start).coerceAtLeast(0) else start.coerceAtMost(bytes.size)
        val isUtf16 = enc == "UTF-16LE" || enc == "UTF-16BE" || enc == "UTF-16"
        val isSingleByte = enc == "ASCII" || enc == "ISO-8859-1" || enc == "Windows-1252"

        var startPos = when {
            isSingleByte -> rawStart
            isUtf16 -> rawStart and 1.inv()
            else -> {
                var p = rawStart
                while (p > 0 && ((bytes[p].toInt() and 0xC0) == 0x80)) p--
                p
            }
        }
        val rawEnd = when {
            length == null -> bytes.size
            length < 0 -> (bytes.size + length).coerceAtLeast(startPos)
            else -> (startPos + length).coerceAtMost(bytes.size)
        }
        if (startPos >= rawEnd) return ByteArray(0)
        if (isSingleByte) {
            return bytes.copyOfRange(startPos, rawEnd)
        }
        if (isUtf16) {
            val alignedE = rawEnd and 1.inv()
            return if (startPos >= alignedE) ByteArray(0) else bytes.copyOfRange(startPos, alignedE)
        }
        var endPos = rawEnd
        if (endPos < bytes.size && ((bytes[endPos].toInt() and 0xC0) == 0x80)) {
            while (endPos > startPos && ((bytes[endPos].toInt() and 0xC0) == 0x80)) {
                endPos--
            }
        }
        return if (startPos >= endPos) ByteArray(0) else bytes.copyOfRange(startPos, endPos)
    }

    fun codePointsToString(cps: IntArray): String {
        val sb = StringBuilder(cps.size)
        for (cp in cps) appendCodePoint(sb, cp)
        return sb.toString()
    }

    fun convertCase(bytes: ByteArray, mode: Int, encoding: String?): ByteArray {
        val cps = decodeCodePoints(bytes, encoding)
        val text = codePointsToString(cps)
        val transformed = when (mode) {
            MB_CASE_UPPER -> text.uppercase()
            MB_CASE_LOWER, MB_CASE_FOLD -> text.lowercase()
            MB_CASE_TITLE -> buildString(text.length) {
                var newWord = true
                for (ch in text) {
                    if (ch.isLetterOrDigit()) {
                        append(if (newWord) ch.uppercaseChar() else ch.lowercaseChar())
                        newWord = false
                    } else {
                        append(ch)
                        newWord = true
                    }
                }
            }
            else -> text
        }
        val outCps = decodeUtf8CodePoints(transformed.encodeToByteArray())
        return encodeCodePoints(outCps, encoding)
    }

    fun indexOfCodePoints(haystack: IntArray, needle: IntArray, startOffset: Int, ignoreCase: Boolean): Int {
        if (needle.isEmpty()) return if (startOffset in 0..haystack.size) startOffset else -1
        val start = if (startOffset < 0) (haystack.size + startOffset).coerceAtLeast(0) else startOffset
        if (start > haystack.size - needle.size) return -1
        val h = if (ignoreCase) decodeUtf8CodePoints(codePointsToString(haystack).lowercase().encodeToByteArray()) else haystack
        val n = if (ignoreCase) decodeUtf8CodePoints(codePointsToString(needle).lowercase().encodeToByteArray()) else needle
        if (n.isEmpty() || start > h.size - n.size) return -1
        outer@ for (i in start..(h.size - n.size)) {
            for (j in n.indices) {
                if (h[i + j] != n[j]) continue@outer
            }
            return i
        }
        return -1
    }

    fun lastIndexOfCodePoints(haystack: IntArray, needle: IntArray, offset: Int, ignoreCase: Boolean): Int {
        if (needle.isEmpty()) return haystack.size
        val h = if (ignoreCase) decodeUtf8CodePoints(codePointsToString(haystack).lowercase().encodeToByteArray()) else haystack
        val n = if (ignoreCase) decodeUtf8CodePoints(codePointsToString(needle).lowercase().encodeToByteArray()) else needle
        if (n.isEmpty() || n.size > h.size) return -1
        val minStart: Int
        val maxStart: Int
        if (offset >= 0) {
            minStart = offset
            maxStart = h.size - n.size
        } else {
            minStart = 0
            maxStart = (h.size + offset).coerceAtMost(h.size - n.size)
        }
        if (maxStart < minStart) return -1
        outer@ for (i in maxStart downTo minStart) {
            for (j in n.indices) {
                if (h[i + j] != n[j]) continue@outer
            }
            return i
        }
        return -1
    }

    private fun isValidUtf8(bytes: ByteArray): Boolean {
        var i = 0
        while (i < bytes.size) {
            val b0 = bytes[i].toInt() and 0xFF
            if (b0 <= 0x7F) {
                i++
                continue
            }
            val needed: Int
            var cp: Int
            val minCp: Int
            when {
                b0 in 0xC2..0xDF -> { needed = 1; cp = b0 and 0x1F; minCp = 0x80 }
                b0 in 0xE0..0xEF -> { needed = 2; cp = b0 and 0x0F; minCp = 0x800 }
                b0 in 0xF0..0xF4 -> { needed = 3; cp = b0 and 0x07; minCp = 0x10000 }
                else -> return false
            }
            if (i + needed >= bytes.size) return false
            for (k in 1..needed) {
                val bk = bytes[i + k].toInt() and 0xFF
                if ((bk and 0xC0) != 0x80) return false
                cp = (cp shl 6) or (bk and 0x3F)
            }
            if (cp < minCp || cp > 0x10FFFF || cp in 0xD800..0xDFFF) return false
            i += needed + 1
        }
        return true
    }

    private fun isValidUtf16(bytes: ByteArray, littleEndian: Boolean): Boolean {
        if ((bytes.size and 1) != 0) return false
        var i = 0
        while (i < bytes.size) {
            val u1 = readU16(bytes, i, littleEndian)
            i += 2
            if (u1 in 0xD800..0xDBFF) {
                if (i >= bytes.size) return false
                val u2 = readU16(bytes, i, littleEndian)
                if (u2 !in 0xDC00..0xDFFF) return false
                i += 2
            } else if (u1 in 0xDC00..0xDFFF) {
                return false
            }
        }
        return true
    }

    private fun decodeUtf8CodePoints(bytes: ByteArray): IntArray {
        val out = ArrayList<Int>(bytes.size)
        var i = 0
        while (i < bytes.size) {
            val b0 = bytes[i].toInt() and 0xFF
            if (b0 <= 0x7F) {
                out.add(b0)
                i++
                continue
            }
            val needed: Int
            var cp: Int
            val minCp: Int
            when {
                b0 in 0xC2..0xDF -> { needed = 1; cp = b0 and 0x1F; minCp = 0x80 }
                b0 in 0xE0..0xEF -> { needed = 2; cp = b0 and 0x0F; minCp = 0x800 }
                b0 in 0xF0..0xF4 -> { needed = 3; cp = b0 and 0x07; minCp = 0x10000 }
                else -> { out.add(0xFFFD); i++; continue }
            }
            if (i + needed >= bytes.size) {
                out.add(0xFFFD)
                i++
                continue
            }
            var valid = true
            for (k in 1..needed) {
                val bk = bytes[i + k].toInt() and 0xFF
                if ((bk and 0xC0) != 0x80) {
                    valid = false
                    break
                }
                cp = (cp shl 6) or (bk and 0x3F)
            }
            if (!valid || cp < minCp || cp > 0x10FFFF || cp in 0xD800..0xDFFF) {
                out.add(0xFFFD)
                i++
            } else {
                out.add(cp)
                i += needed + 1
            }
        }
        return out.toIntArray()
    }

    private fun encodeUtf8CodePoints(cps: IntArray): ByteArray {
        val out = ArrayList<Byte>(cps.size)
        for (cp in cps) {
            when {
                cp < 0 || cp > 0x10FFFF -> {
                    out.add(0xEF.toByte()); out.add(0xBF.toByte()); out.add(0xBD.toByte())
                }
                cp <= 0x7F -> out.add(cp.toByte())
                cp <= 0x7FF -> {
                    out.add((0xC0 or (cp ushr 6)).toByte())
                    out.add((0x80 or (cp and 0x3F)).toByte())
                }
                cp <= 0xFFFF -> {
                    out.add((0xE0 or (cp ushr 12)).toByte())
                    out.add((0x80 or ((cp ushr 6) and 0x3F)).toByte())
                    out.add((0x80 or (cp and 0x3F)).toByte())
                }
                else -> {
                    out.add((0xF0 or (cp ushr 18)).toByte())
                    out.add((0x80 or ((cp ushr 12) and 0x3F)).toByte())
                    out.add((0x80 or ((cp ushr 6) and 0x3F)).toByte())
                    out.add((0x80 or (cp and 0x3F)).toByte())
                }
            }
        }
        return out.toByteArray()
    }

    private fun decodeUtf16(bytes: ByteArray, littleEndian: Boolean): IntArray {
        val out = ArrayList<Int>(bytes.size / 2)
        var i = 0
        while (i + 1 < bytes.size) {
            val u1 = readU16(bytes, i, littleEndian)
            i += 2
            if (u1 in 0xD800..0xDBFF && i + 1 < bytes.size) {
                val u2 = readU16(bytes, i, littleEndian)
                if (u2 in 0xDC00..0xDFFF) {
                    i += 2
                    out.add(0x10000 + (((u1 - 0xD800) shl 10) or (u2 - 0xDC00)))
                    continue
                }
            }
            out.add(u1)
        }
        return out.toIntArray()
    }

    private fun encodeUtf16(cps: IntArray, littleEndian: Boolean): ByteArray {
        val out = ArrayList<Byte>(cps.size * 2)
        fun emitU16(v: Int) {
            if (littleEndian) {
                out.add((v and 0xFF).toByte())
                out.add(((v ushr 8) and 0xFF).toByte())
            } else {
                out.add(((v ushr 8) and 0xFF).toByte())
                out.add((v and 0xFF).toByte())
            }
        }
        for (cp in cps) {
            if (cp <= 0xFFFF) {
                emitU16(cp)
            } else {
                val u = cp - 0x10000
                emitU16(0xD800 + (u ushr 10))
                emitU16(0xDC00 + (u and 0x3FF))
            }
        }
        return out.toByteArray()
    }

    private fun readU16(bytes: ByteArray, offset: Int, littleEndian: Boolean): Int {
        val b0 = bytes[offset].toInt() and 0xFF
        val b1 = bytes[offset + 1].toInt() and 0xFF
        return if (littleEndian) (b1 shl 8) or b0 else (b0 shl 8) or b1
    }

    private fun appendCodePoint(sb: StringBuilder, cp: Int) {
        if (cp <= 0xFFFF) {
            sb.append(cp.toChar())
        } else {
            val u = cp - 0x10000
            sb.append((0xD800 + (u ushr 10)).toChar())
            sb.append((0xDC00 + (u and 0x3FF)).toChar())
        }
    }

    private fun decodeHtmlEntities(s: String): IntArray {
        val out = ArrayList<Int>(s.length)
        var i = 0
        while (i < s.length) {
            if (s[i] == '&') {
                val semi = s.indexOf(';', i + 1)
                if (semi > i + 1 && semi - i <= 12) {
                    val entity = s.substring(i + 1, semi)
                    val cp = when {
                        entity.startsWith("#x") || entity.startsWith("#X") -> entity.substring(2).toIntOrNull(16)
                        entity.startsWith("#") -> entity.substring(1).toIntOrNull(10)
                        entity == "amp" -> '&'.code
                        entity == "lt" -> '<'.code
                        entity == "gt" -> '>'.code
                        entity == "quot" -> '"'.code
                        entity == "apos" -> '\''.code
                        entity == "nbsp" -> 0xA0
                        else -> null
                    }
                    if (cp != null && cp in 0..0x10FFFF) {
                        out.add(cp)
                        i = semi + 1
                        continue
                    }
                }
            }
            val ch = s[i]
            if (ch.isHighSurrogate() && i + 1 < s.length && s[i + 1].isLowSurrogate()) {
                out.add(0x10000 + (((ch.code - 0xD800) shl 10) or (s[i + 1].code - 0xDC00)))
                i += 2
            } else {
                out.add(ch.code)
                i++
            }
        }
        return out.toIntArray()
    }

    private val WIN1252_EXTRA = intArrayOf(
        0x20AC, 0x0081, 0x201A, 0x0192, 0x201E, 0x2026, 0x2020, 0x2021,
        0x02C6, 0x2030, 0x0160, 0x2039, 0x0152, 0x008D, 0x017D, 0x008F,
        0x0090, 0x2018, 0x2019, 0x201C, 0x201D, 0x2022, 0x2013, 0x2014,
        0x02DC, 0x2122, 0x0161, 0x203A, 0x0153, 0x009D, 0x017E, 0x0178
    )

    private fun decodeWin1252(b: Int): Int =
        if (b in 0x80..0x9F) WIN1252_EXTRA[b - 0x80] else b

    private fun encodeWin1252(cp: Int): Byte {
        if (cp in 0..0xFF && cp !in 0x80..0x9F) return cp.toByte()
        val idx = WIN1252_EXTRA.indexOf(cp)
        return if (idx >= 0) (0x80 + idx).toByte() else '?'.code.toByte()
    }

    private fun isEastAsianWide(cp: Int): Boolean =
        (cp in 0x1100..0x115F) ||
            (cp in 0x2E80..0xA4CF && cp != 0x303F) ||
            (cp in 0xAC00..0xD7A3) ||
            (cp in 0xF900..0xFAFF) ||
            (cp in 0xFE10..0xFE19) ||
            (cp in 0xFE30..0xFE6F) ||
            (cp in 0xFF00..0xFF60) ||
            (cp in 0xFFE0..0xFFE6) ||
            (cp in 0x1F300..0x1FAFF) ||
            (cp in 0x20000..0x3FFFF)
}

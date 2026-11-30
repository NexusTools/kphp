package com.nexustools.kphp.optimizer

import com.nexustools.kphp.optimizer.PhpCompileTimeValue.*

/**
 * Pure-Kotlin compile-time RFC 8259 JSON encoder/decoder over [PhpCompileTimeValue]
 * for Stage 1 / Stage 2 folding of `json_encode` and `json_decode`.
 */
object PhpCompileTimeJson {
    const val JSON_HEX_TAG: Int = 1
    const val JSON_HEX_AMP: Int = 2
    const val JSON_HEX_APOS: Int = 4
    const val JSON_HEX_QUOT: Int = 8
    const val JSON_FORCE_OBJECT: Int = 16
    const val JSON_NUMERIC_CHECK: Int = 32
    const val JSON_UNESCAPED_SLASHES: Int = 64
    const val JSON_PRETTY_PRINT: Int = 128
    const val JSON_UNESCAPED_UNICODE: Int = 256
    const val JSON_THROW_ON_ERROR: Int = 4194304

    fun encode(value: PhpCompileTimeValue, flags: Int = 0, depth: Int = 512): String? {
        if (depth <= 0) return null
        val sb = StringBuilder()
        if (!appendValue(sb, value, flags, depth, indent = 0)) return null
        return sb.toString()
    }

    fun decodeAssociative(json: String, maxDepth: Int = 512): PhpCompileTimeValue? {
        val parser = JsonParser(json, maxDepth)
        val parsed = parser.parseValue(0) ?: return null
        parser.skipWs()
        return if (parser.pos == json.length) parsed else null
    }

    private fun appendValue(
        sb: StringBuilder,
        v: PhpCompileTimeValue,
        flags: Int,
        depth: Int,
        indent: Int
    ): Boolean {
        if (depth < 0) return false
        return when (v) {
            NullVal -> {
                sb.append("null")
                true
            }
            is BoolVal -> {
                sb.append(if (v.value) "true" else "false")
                true
            }
            is IntVal -> {
                sb.append(v.value)
                true
            }
            is FloatVal -> {
                if (v.value.isNaN() || v.value.isInfinite()) {
                    false
                } else {
                    val str = v.value.toString()
                    sb.append(if (str.endsWith(".0")) str.dropLast(2) else str)
                    true
                }
            }
            is StrVal -> {
                if ((flags and JSON_NUMERIC_CHECK) != 0) {
                    val num = PhpCompileTimeValue.parseNumericString(v.value)
                    if (num != null) {
                        val trimmed = v.value.trim()
                        val asLong = if (!trimmed.contains('.') && !trimmed.contains('e', true)) trimmed.toLongOrNull() else null
                        if (asLong != null) {
                            sb.append(asLong)
                            return true
                        }
                    }
                }
                appendJsonString(sb, v.value, flags)
                true
            }
            is ArrayVal -> appendArray(sb, v, flags, depth, indent)
        }
    }

    private fun appendArray(
        sb: StringBuilder,
        arr: ArrayVal,
        flags: Int,
        depth: Int,
        indent: Int
    ): Boolean {
        if (depth <= 0) return false
        val pretty = (flags and JSON_PRETTY_PRINT) != 0
        val forceObj = (flags and JSON_FORCE_OBJECT) != 0
        val isList = !forceObj && isSequentialZeroList(arr)

        if (arr.entries.isEmpty()) {
            sb.append(if (forceObj) "{}" else "[]")
            return true
        }

        if (isList) {
            sb.append('[')
            var first = true
            for ((_, elem) in arr.entries) {
                if (!first) sb.append(',')
                first = false
                if (pretty) {
                    sb.append('\n')
                    repeat(indent + 4) { sb.append(' ') }
                }
                if (!appendValue(sb, elem, flags, depth - 1, indent + 4)) return false
            }
            if (pretty) {
                sb.append('\n')
                repeat(indent) { sb.append(' ') }
            }
            sb.append(']')
            return true
        }

        sb.append('{')
        var first = true
        for ((k, elem) in arr.entries) {
            if (!first) sb.append(',')
            first = false
            if (pretty) {
                sb.append('\n')
                repeat(indent + 4) { sb.append(' ') }
            }
            val keyStr = when (k) {
                is IntKey -> k.value.toString()
                is StrKey -> k.value
            }
            appendJsonString(sb, keyStr, flags)
            sb.append(if (pretty) ": " else ":")
            if (!appendValue(sb, elem, flags, depth - 1, indent + 4)) return false
        }
        if (pretty) {
            sb.append('\n')
            repeat(indent) { sb.append(' ') }
        }
        sb.append('}')
        return true
    }

    private fun isSequentialZeroList(arr: ArrayVal): Boolean {
        var idx = 0L
        for (k in arr.entries.keys) {
            if (k != IntKey(idx)) return false
            idx++
        }
        return true
    }

    private fun appendJsonString(sb: StringBuilder, s: String, flags: Int) {
        val unescapedSlashes = (flags and JSON_UNESCAPED_SLASHES) != 0
        val unescapedUnicode = (flags and JSON_UNESCAPED_UNICODE) != 0
        val hexTag = (flags and JSON_HEX_TAG) != 0
        val hexAmp = (flags and JSON_HEX_AMP) != 0
        val hexApos = (flags and JSON_HEX_APOS) != 0
        val hexQuot = (flags and JSON_HEX_QUOT) != 0

        sb.append('"')
        var i = 0
        while (i < s.length) {
            val ch = s[i]
            when (ch) {
                '"' -> sb.append(if (hexQuot) "\\u0022" else "\\\"")
                '\\' -> sb.append("\\\\")
                '/' -> sb.append(if (unescapedSlashes) "/" else "\\/")
                '\b' -> sb.append("\\b")
                '\u000C' -> sb.append("\\f")
                '\n' -> sb.append("\\n")
                '\r' -> sb.append("\\r")
                '\t' -> sb.append("\\t")
                '<' -> if (hexTag) sb.append("\\u003C") else sb.append('<')
                '>' -> if (hexTag) sb.append("\\u003E") else sb.append('>')
                '&' -> if (hexAmp) sb.append("\\u0026") else sb.append('&')
                '\'' -> if (hexApos) sb.append("\\u0027") else sb.append('\'')
                else -> {
                    val code = ch.code
                    if (code < 0x20) {
                        sb.append("\\u").append(code.toString(16).padStart(4, '0'))
                    } else if (code >= 0x80 && !unescapedUnicode) {
                        sb.append("\\u").append(code.toString(16).padStart(4, '0'))
                    } else {
                        sb.append(ch)
                    }
                }
            }
            i++
        }
        sb.append('"')
    }

    private class JsonParser(private val src: String, private val maxDepth: Int) {
        var pos: Int = 0

        fun skipWs() {
            while (pos < src.length) {
                when (src[pos]) {
                    ' ', '\t', '\n', '\r' -> pos++
                    else -> return
                }
            }
        }

        fun parseValue(depth: Int): PhpCompileTimeValue? {
            if (depth > maxDepth) return null
            skipWs()
            if (pos >= src.length) return null
            return when (src[pos]) {
                '{' -> parseObject(depth)
                '[' -> parseArray(depth)
                '"' -> parseString()?.let { StrVal(it) }
                't' -> parseLiteral("true", BoolVal(true))
                'f' -> parseLiteral("false", BoolVal(false))
                'n' -> parseLiteral("null", NullVal)
                '-', in '0'..'9' -> parseNumber()
                else -> null
            }
        }

        private fun parseLiteral(lit: String, value: PhpCompileTimeValue): PhpCompileTimeValue? {
            if (src.startsWith(lit, pos)) {
                pos += lit.length
                return value
            }
            return null
        }

        private fun parseString(): String? {
            if (pos >= src.length || src[pos] != '"') return null
            pos++
            val sb = StringBuilder()
            while (pos < src.length) {
                val c = src[pos++]
                when (c) {
                    '"' -> return sb.toString()
                    '\\' -> {
                        if (pos >= src.length) return null
                        when (val esc = src[pos++]) {
                            '"' -> sb.append('"')
                            '\\' -> sb.append('\\')
                            '/' -> sb.append('/')
                            'b' -> sb.append('\b')
                            'f' -> sb.append('\u000C')
                            'n' -> sb.append('\n')
                            'r' -> sb.append('\r')
                            't' -> sb.append('\t')
                            'u' -> {
                                if (pos + 4 > src.length) return null
                                val code = src.substring(pos, pos + 4).toIntOrNull(16) ?: return null
                                sb.append(code.toChar())
                                pos += 4
                            }
                            else -> return null
                        }
                    }
                    else -> {
                        if (c.code < 0x20) return null
                        sb.append(c)
                    }
                }
            }
            return null
        }

        private fun parseNumber(): PhpCompileTimeValue? {
            val start = pos
            if (src[pos] == '-') pos++
            if (pos >= src.length || src[pos] !in '0'..'9') return null
            if (src[pos] == '0') {
                pos++
            } else {
                while (pos < src.length && src[pos] in '0'..'9') pos++
            }
            var isFloat = false
            if (pos < src.length && src[pos] == '.') {
                isFloat = true
                pos++
                if (pos >= src.length || src[pos] !in '0'..'9') return null
                while (pos < src.length && src[pos] in '0'..'9') pos++
            }
            if (pos < src.length && (src[pos] == 'e' || src[pos] == 'E')) {
                isFloat = true
                pos++
                if (pos < src.length && (src[pos] == '+' || src[pos] == '-')) pos++
                if (pos >= src.length || src[pos] !in '0'..'9') return null
                while (pos < src.length && src[pos] in '0'..'9') pos++
            }
            val token = src.substring(start, pos)
            return if (!isFloat) {
                token.toLongOrNull()?.let { IntVal(it) }
                    ?: token.toDoubleOrNull()?.let { FloatVal(it) }
            } else {
                token.toDoubleOrNull()?.let { FloatVal(it) }
            }
        }

        private fun parseArray(depth: Int): PhpCompileTimeValue? {
            pos++ // '['
            skipWs()
            val map = LinkedHashMap<ArrayKey, PhpCompileTimeValue>()
            if (pos < src.length && src[pos] == ']') {
                pos++
                return ArrayVal(map)
            }
            var idx = 0L
            while (pos < src.length) {
                val elem = parseValue(depth + 1) ?: return null
                map[IntKey(idx++)] = elem
                skipWs()
                if (pos >= src.length) return null
                if (src[pos] == ',') {
                    pos++
                    continue
                }
                if (src[pos] == ']') {
                    pos++
                    return ArrayVal(map)
                }
                return null
            }
            return null
        }

        private fun parseObject(depth: Int): PhpCompileTimeValue? {
            pos++ // '{'
            skipWs()
            val map = LinkedHashMap<ArrayKey, PhpCompileTimeValue>()
            if (pos < src.length && src[pos] == '}') {
                pos++
                return ArrayVal(map)
            }
            while (pos < src.length) {
                skipWs()
                val rawKey = parseString() ?: return null
                skipWs()
                if (pos >= src.length || src[pos] != ':') return null
                pos++
                val elem = parseValue(depth + 1) ?: return null
                val normKey = PhpCompileTimeValue.normalizeArrayKey(StrVal(rawKey)) ?: StrKey(rawKey)
                map[normKey] = elem
                skipWs()
                if (pos >= src.length) return null
                if (src[pos] == ',') {
                    pos++
                    continue
                }
                if (src[pos] == '}') {
                    pos++
                    return ArrayVal(map)
                }
                return null
            }
            return null
        }
    }
}

package com.nexustools.kphp.extensions.json

import com.nexustools.kphp.runtime.PhpContext
import com.nexustools.kphp.runtime.PhpThrowable
import com.nexustools.kphp.runtime.PhpValue
import kotlin.math.floor

/**
 * RFC 8259 compliant JSON encoder, decoder, and validator supporting all standard PHP
 * `JSON_*` flags, `JsonSerializable`, `BackedEnum`, UTF-8 validation, and depth limits.
 */
object JsonCodec {
    const val JSON_ERROR_NONE = 0
    const val JSON_ERROR_DEPTH = 1
    const val JSON_ERROR_STATE_MISMATCH = 2
    const val JSON_ERROR_CTRL_CHAR = 3
    const val JSON_ERROR_SYNTAX = 4
    const val JSON_ERROR_UTF8 = 5
    const val JSON_ERROR_RECURSION = 6
    const val JSON_ERROR_INF_OR_NAN = 7
    const val JSON_ERROR_UNSUPPORTED_TYPE = 8
    const val JSON_ERROR_INVALID_PROPERTY_NAME = 9
    const val JSON_ERROR_UTF16 = 10

    const val JSON_HEX_TAG = 1
    const val JSON_HEX_AMP = 2
    const val JSON_HEX_APOS = 4
    const val JSON_HEX_QUOT = 8
    const val JSON_FORCE_OBJECT = 16
    const val JSON_NUMERIC_CHECK = 32
    const val JSON_UNESCAPED_SLASHES = 64
    const val JSON_PRETTY_PRINT = 128
    const val JSON_UNESCAPED_UNICODE = 256
    const val JSON_PARTIAL_OUTPUT_ON_ERROR = 512
    const val JSON_PRESERVE_ZERO_FRACTION = 1024
    const val JSON_UNESCAPED_LINE_TERMINATORS = 2048
    const val JSON_OBJECT_AS_ARRAY = 1
    const val JSON_INVALID_UTF8_IGNORE = 1048576
    const val JSON_INVALID_UTF8_SUBSTITUTE = 2097152
    const val JSON_THROW_ON_ERROR = 4194304

    private const val ERR_KEY = "json_last_error"
    private const val MSG_KEY = "json_last_error_msg"

    fun getLastError(ctx: PhpContext): Int = (ctx.internalVars[ERR_KEY] as? Int) ?: JSON_ERROR_NONE

    fun getLastErrorMessage(ctx: PhpContext): String = (ctx.internalVars[MSG_KEY] as? String) ?: "No error"

    private fun setError(ctx: PhpContext, code: Int, message: String = errorMessageFor(code)) {
        ctx.internalVars[ERR_KEY] = code
        ctx.internalVars[MSG_KEY] = message
    }

    private fun clearError(ctx: PhpContext) {
        setError(ctx, JSON_ERROR_NONE, "No error")
    }

    fun errorMessageFor(code: Int): String = when (code) {
        JSON_ERROR_NONE -> "No error"
        JSON_ERROR_DEPTH -> "Maximum stack depth exceeded"
        JSON_ERROR_STATE_MISMATCH -> "State mismatch (invalid or malformed JSON)"
        JSON_ERROR_CTRL_CHAR -> "Control character error, possibly incorrectly encoded"
        JSON_ERROR_SYNTAX -> "Syntax error"
        JSON_ERROR_UTF8 -> "Malformed UTF-8 characters, possibly incorrectly encoded"
        JSON_ERROR_RECURSION -> "Recursion detected"
        JSON_ERROR_INF_OR_NAN -> "Inf and NaN cannot be JSON encoded"
        JSON_ERROR_UNSUPPORTED_TYPE -> "Type is not supported"
        JSON_ERROR_INVALID_PROPERTY_NAME -> "The decoded property name is invalid"
        JSON_ERROR_UTF16 -> "Single unpaired UTF-16 surrogate in unicode escape"
        else -> "Unknown error"
    }

    private class JsonEncodeFailure(val code: Int, override val message: String = errorMessageFor(code)) : RuntimeException(message)

    fun encode(ctx: PhpContext, value: PhpValue, flags: Int = 0, maxDepth: Int = 512): PhpValue {
        clearError(ctx)
        if (maxDepth < 1) {
            return failEncode(ctx, JSON_ERROR_DEPTH, flags)
        }
        val state = EncodeState(ctx, flags, maxDepth)
        return try {
            val encoded = state.encodeValue(value, 0)
            if (state.firstError != JSON_ERROR_NONE) {
                setError(ctx, state.firstError, errorMessageFor(state.firstError))
                if ((flags and JSON_THROW_ON_ERROR) != 0) {
                    throw throwJsonException(ctx, state.firstError)
                }
                if ((flags and JSON_PARTIAL_OUTPUT_ON_ERROR) != 0) {
                    PhpValue.PhpString.fromString(encoded)
                } else {
                    PhpValue.PhpBool.FALSE
                }
            } else {
                PhpValue.PhpString.fromString(encoded)
            }
        } catch (e: JsonEncodeFailure) {
            setError(ctx, e.code, e.message)
            if ((flags and JSON_THROW_ON_ERROR) != 0) {
                throw throwJsonException(ctx, e.code)
            }
            PhpValue.PhpBool.FALSE
        }
    }

    fun decode(ctx: PhpContext, raw: PhpValue.PhpString, associative: Boolean?, maxDepth: Int = 512, flags: Int = 0): PhpValue {
        clearError(ctx)
        if (maxDepth < 1) {
            return failDecode(ctx, JSON_ERROR_DEPTH, flags)
        }
        val bytes = raw.asBytes()
        val utf8 = validateOrRepairUtf8(bytes, flags) ?: return failDecode(ctx, JSON_ERROR_UTF8, flags)
        val useAssoc = associative ?: ((flags and JSON_OBJECT_AS_ARRAY) != 0)
        val parser = Rfc8259Parser(ctx, utf8, useAssoc, maxDepth, flags)
        return try {
            val result = parser.parseDocument()
            result
        } catch (e: JsonEncodeFailure) {
            setError(ctx, e.code, e.message)
            if ((flags and JSON_THROW_ON_ERROR) != 0) {
                throw throwJsonException(ctx, e.code)
            }
            PhpValue.PhpNull
        }
    }

    fun validate(ctx: PhpContext, raw: PhpValue.PhpString, maxDepth: Int = 512, flags: Int = 0): Boolean {
        clearError(ctx)
        if (maxDepth < 1) {
            failDecode(ctx, JSON_ERROR_DEPTH, flags)
            return false
        }
        val bytes = raw.asBytes()
        val utf8 = validateOrRepairUtf8(bytes, flags) ?: run {
            failDecode(ctx, JSON_ERROR_UTF8, flags)
            return false
        }
        val parser = Rfc8259Parser(ctx, utf8, associative = true, maxDepth = maxDepth, flags = flags, validateOnly = true)
        return try {
            parser.parseDocument()
            true
        } catch (e: JsonEncodeFailure) {
            setError(ctx, e.code, e.message)
            if ((flags and JSON_THROW_ON_ERROR) != 0) {
                throw throwJsonException(ctx, e.code)
            }
            false
        }
    }

    fun encodeConstantOrNull(value: PhpValue, flags: Int = 0, maxDepth: Int = 512): String? {
        if (maxDepth < 1) return null
        val state = EncodeState(null, flags, maxDepth)
        return try {
            val encoded = state.encodeValue(value, 0)
            if (state.firstError != JSON_ERROR_NONE) null else encoded
        } catch (_: JsonEncodeFailure) {
            null
        }
    }

    fun decodeConstantOrNull(raw: String, associative: Boolean? = null, maxDepth: Int = 512, flags: Int = 0): PhpValue? {
        if (maxDepth < 1) return null
        val utf8 = validateOrRepairUtf8(raw.encodeToByteArray(), flags) ?: return null
        val useAssoc = associative ?: ((flags and JSON_OBJECT_AS_ARRAY) != 0)
        val parser = Rfc8259Parser(null, utf8, useAssoc, maxDepth, flags)
        return try {
            parser.parseDocument()
        } catch (_: JsonEncodeFailure) {
            null
        }
    }

    fun validateConstantOrNull(raw: String, maxDepth: Int = 512, flags: Int = 0): Boolean? {
        if (maxDepth < 1) return null
        val utf8 = validateOrRepairUtf8(raw.encodeToByteArray(), flags) ?: return false
        val parser = Rfc8259Parser(null, utf8, associative = true, maxDepth = maxDepth, flags = flags, validateOnly = true)
        return try {
            parser.parseDocument()
            true
        } catch (_: JsonEncodeFailure) {
            if ((flags and JSON_THROW_ON_ERROR) != 0) null else false
        }
    }

    private fun failEncode(ctx: PhpContext, code: Int, flags: Int): PhpValue {
        setError(ctx, code, errorMessageFor(code))
        if ((flags and JSON_THROW_ON_ERROR) != 0) {
            throw throwJsonException(ctx, code)
        }
        return PhpValue.PhpBool.FALSE
    }

    private fun failDecode(ctx: PhpContext, code: Int, flags: Int): PhpValue {
        setError(ctx, code, errorMessageFor(code))
        if ((flags and JSON_THROW_ON_ERROR) != 0) {
            throw throwJsonException(ctx, code)
        }
        return PhpValue.PhpNull
    }

    private fun throwJsonException(ctx: PhpContext, code: Int): PhpThrowable {
        val msg = errorMessageFor(code)
        val cls = ctx.tryResolveClass("jsonexception")
        return if (cls != null) {
            val exc = PhpValue.PhpObject(cls, ctx)
            exc.writePropertyRaw("message", PhpValue.PhpString.fromString(msg))
            exc.writePropertyRaw("code", PhpValue.PhpInt(code.toLong()))
            com.nexustools.kphp.runtime.PhpException(msg, code.toLong(), ctx.currentFile, ctx.currentLine, ctx.getPhpBacktrace())
        } else {
            com.nexustools.kphp.runtime.PhpException(msg, code.toLong(), ctx.currentFile, ctx.currentLine, ctx.getPhpBacktrace())
        }
    }

    private class EncodeState(
        val ctx: PhpContext?,
        val flags: Int,
        val maxDepth: Int
    ) {
        val activeObjects = LinkedHashSet<Int>()
        val activeArrays = LinkedHashSet<Any>()
        var firstError: Int = JSON_ERROR_NONE

        private val partial: Boolean get() = (flags and JSON_PARTIAL_OUTPUT_ON_ERROR) != 0
        private val pretty: Boolean get() = (flags and JSON_PRETTY_PRINT) != 0

        private fun recordError(code: Int) {
            if (firstError == JSON_ERROR_NONE) firstError = code
            if (!partial) throw JsonEncodeFailure(code)
        }

        fun encodeValue(value: PhpValue, depth: Int): String {
            return when (value) {
                PhpValue.PhpNull -> "null"
                is PhpValue.PhpBool -> if (value.value) "true" else "false"
                is PhpValue.PhpInt -> value.value.toString()
                is PhpValue.PhpFloat -> encodeFloat(value.value)
                is PhpValue.PhpString -> encodePhpString(value)
                is PhpValue.PhpArray -> encodeArray(value, depth)
                is PhpValue.PhpObject -> encodeObject(value, depth)
                is PhpValue.PhpEnumCase -> {
                    val backing = value.backingValue
                    if (backing != null) encodeValue(backing, depth)
                    else {
                        recordError(JSON_ERROR_UNSUPPORTED_TYPE)
                        "null"
                    }
                }
                is PhpValue.PhpResource,
                is PhpValue.PhpClosure,
                is PhpValue.PhpGenerator,
                is PhpValue.PhpFiber -> {
                    recordError(JSON_ERROR_UNSUPPORTED_TYPE)
                    "null"
                }
            }
        }

        private fun encodeFloat(d: Double): String {
            if (d.isNaN() || d.isInfinite()) {
                recordError(JSON_ERROR_INF_OR_NAN)
                return "0"
            }
            val raw = if (d == 0.0) "0.0" else d.toString()
            return if ((flags and JSON_PRESERVE_ZERO_FRACTION) != 0) {
                if ('.' !in raw && 'e' !in raw && 'E' !in raw) "$raw.0" else raw
            } else {
                if (raw.endsWith(".0")) raw.dropLast(2) else raw
            }
        }

        private fun encodePhpString(str: PhpValue.PhpString): String {
            val validated = validateOrRepairUtf8(str.asBytes(), flags)
            if (validated == null) {
                recordError(JSON_ERROR_UTF8)
                return "null"
            }
            if ((flags and JSON_NUMERIC_CHECK) != 0) {
                val numeric = str.parseStrictNumericDouble()
                if (numeric != null && !numeric.isNaN() && !numeric.isInfinite()) {
                    val trimmed = validated.trim()
                    val asLong = trimmed.toLongOrNull()
                    return if (asLong != null && '.' !in trimmed && 'e' !in trimmed && 'E' !in trimmed) {
                        asLong.toString()
                    } else {
                        encodeFloat(numeric)
                    }
                }
            }
            return encodeJsonString(validated)
        }

        private fun encodeArray(arr: PhpValue.PhpArray, depth: Int): String {
            if (depth >= maxDepth) {
                recordError(JSON_ERROR_DEPTH)
                return "null"
            }
            val token = arr.storageToken
            if (!activeArrays.add(token)) {
                recordError(JSON_ERROR_RECURSION)
                return "null"
            }
            try {
                val entries = arr.entriesList()
                if (entries.isEmpty()) {
                    return if ((flags and JSON_FORCE_OBJECT) != 0) "{}" else "[]"
                }
                val asObject = (flags and JSON_FORCE_OBJECT) != 0 || !arr.isList()
                val indent = if (pretty) "\n" + "    ".repeat(depth + 1) else ""
                val closeIndent = if (pretty) "\n" + "    ".repeat(depth) else ""
                val sep = if (pretty) ",\n" + "    ".repeat(depth + 1) else ","
                val colon = if (pretty) ": " else ":"

                val sb = StringBuilder()
                if (asObject) {
                    sb.append('{')
                    if (pretty) sb.append(indent)
                    entries.forEachIndexed { idx, (k, v) ->
                        if (idx > 0) sb.append(sep)
                        sb.append(encodeJsonString(k.toString()))
                        sb.append(colon)
                        sb.append(encodeValue(v, depth + 1))
                    }
                    if (pretty) sb.append(closeIndent)
                    sb.append('}')
                } else {
                    sb.append('[')
                    if (pretty) sb.append(indent)
                    entries.forEachIndexed { idx, (_, v) ->
                        if (idx > 0) sb.append(sep)
                        sb.append(encodeValue(v, depth + 1))
                    }
                    if (pretty) sb.append(closeIndent)
                    sb.append(']')
                }
                return sb.toString()
            } finally {
                activeArrays.remove(token)
            }
        }

        private fun encodeObject(obj: PhpValue.PhpObject, depth: Int): String {
            if (depth >= maxDepth) {
                recordError(JSON_ERROR_DEPTH)
                return "null"
            }
            if (!activeObjects.add(obj.objectId)) {
                recordError(JSON_ERROR_RECURSION)
                return "null"
            }
            try {
                if (obj.classMeta.implementsInterface("jsonserializable")) {
                    val activeCtx = ctx ?: throw JsonEncodeFailure(JSON_ERROR_UNSUPPORTED_TYPE)
                    val serialized = activeCtx.callMethod(obj, "jsonserialize")
                    return encodeValue(serialized, depth)
                }
                val props = obj.publicPropertyEntries()
                if (props.isEmpty()) return "{}"
                val indent = if (pretty) "\n" + "    ".repeat(depth + 1) else ""
                val closeIndent = if (pretty) "\n" + "    ".repeat(depth) else ""
                val sep = if (pretty) ",\n" + "    ".repeat(depth + 1) else ","
                val colon = if (pretty) ": " else ":"
                val sb = StringBuilder()
                sb.append('{')
                if (pretty) sb.append(indent)
                props.forEachIndexed { idx, (k, v) ->
                    if (idx > 0) sb.append(sep)
                    sb.append(encodeJsonString(k))
                    sb.append(colon)
                    sb.append(encodeValue(v, depth + 1))
                }
                if (pretty) sb.append(closeIndent)
                sb.append('}')
                return sb.toString()
            } finally {
                activeObjects.remove(obj.objectId)
            }
        }

        private fun encodeJsonString(s: String): String {
            val unescapedSlashes = (flags and JSON_UNESCAPED_SLASHES) != 0
            val unescapedUnicode = (flags and JSON_UNESCAPED_UNICODE) != 0
            val unescapedLineTerm = (flags and JSON_UNESCAPED_LINE_TERMINATORS) != 0
            val hexTag = (flags and JSON_HEX_TAG) != 0
            val hexAmp = (flags and JSON_HEX_AMP) != 0
            val hexApos = (flags and JSON_HEX_APOS) != 0
            val hexQuot = (flags and JSON_HEX_QUOT) != 0

            val sb = StringBuilder(s.length + 2)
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
                    '<' -> sb.append(if (hexTag) "\\u003C" else "<")
                    '>' -> sb.append(if (hexTag) "\\u003E" else ">")
                    '&' -> sb.append(if (hexAmp) "\\u0026" else "&")
                    '\'' -> sb.append(if (hexApos) "\\u0027" else "'")
                    else -> {
                        val code = ch.code
                        if (code < 0x20) {
                            appendUnicodeEscape(sb, code)
                        } else if (code >= 0x80) {
                            val isLineTerm = code == 0x2028 || code == 0x2029
                            if (unescapedUnicode && (!isLineTerm || unescapedLineTerm)) {
                                sb.append(ch)
                            } else if (ch.isHighSurrogate() && i + 1 < s.length && s[i + 1].isLowSurrogate()) {
                                if (unescapedUnicode) {
                                    sb.append(ch).append(s[i + 1])
                                } else {
                                    appendUnicodeEscape(sb, ch.code)
                                    appendUnicodeEscape(sb, s[i + 1].code)
                                }
                                i++
                            } else {
                                appendUnicodeEscape(sb, code)
                            }
                        } else {
                            sb.append(ch)
                        }
                    }
                }
                i++
            }
            sb.append('"')
            return sb.toString()
        }

        private fun appendUnicodeEscape(sb: StringBuilder, codeUnit: Int) {
            sb.append("\\u")
            sb.append(HEX_CHARS[(codeUnit ushr 12) and 0xF])
            sb.append(HEX_CHARS[(codeUnit ushr 8) and 0xF])
            sb.append(HEX_CHARS[(codeUnit ushr 4) and 0xF])
            sb.append(HEX_CHARS[codeUnit and 0xF])
        }
    }

    private class Rfc8259Parser(
        val ctx: PhpContext?,
        val input: String,
        val associative: Boolean,
        val maxDepth: Int,
        val flags: Int,
        val validateOnly: Boolean = false
    ) {
        private var pos = 0

        fun parseDocument(): PhpValue {
            skipWhitespace()
            if (pos >= input.length) {
                throw JsonEncodeFailure(JSON_ERROR_SYNTAX)
            }
            val value = parseValue(0)
            skipWhitespace()
            if (pos < input.length) {
                val ch = input[pos]
                if (ch == ']' || ch == '}') throw JsonEncodeFailure(JSON_ERROR_STATE_MISMATCH)
                throw JsonEncodeFailure(JSON_ERROR_SYNTAX)
            }
            return value
        }

        private fun parseValue(depth: Int): PhpValue {
            skipWhitespace()
            if (pos >= input.length) throw JsonEncodeFailure(JSON_ERROR_SYNTAX)
            return when (val ch = input[pos]) {
                '{' -> parseObject(depth)
                '[' -> parseArray(depth)
                '"' -> PhpValue.PhpString.fromString(parseString())
                't' -> parseLiteral("true", PhpValue.PhpBool.TRUE)
                'f' -> parseLiteral("false", PhpValue.PhpBool.FALSE)
                'n' -> parseLiteral("null", PhpValue.PhpNull)
                '-', in '0'..'9' -> parseNumber()
                ']', '}' -> throw JsonEncodeFailure(JSON_ERROR_STATE_MISMATCH)
                else -> throw JsonEncodeFailure(JSON_ERROR_SYNTAX)
            }
        }

        private fun parseObject(depth: Int): PhpValue {
            if (depth >= maxDepth) throw JsonEncodeFailure(JSON_ERROR_DEPTH)
            pos++ // '{'
            skipWhitespace()
            val arr = if (validateOnly || !associative) null else PhpValue.PhpArray()
            val obj = if (validateOnly || associative) {
                null
            } else {
                val activeCtx = ctx ?: throw JsonEncodeFailure(JSON_ERROR_UNSUPPORTED_TYPE)
                PhpValue.PhpObject(activeCtx.resolveClass("stdclass", "stdClass"), activeCtx)
            }
            if (pos < input.length && input[pos] == '}') {
                pos++
                return arr ?: obj ?: PhpValue.PhpNull
            }
            while (true) {
                skipWhitespace()
                if (pos >= input.length || input[pos] != '"') {
                    if (pos < input.length && input[pos] == ']') throw JsonEncodeFailure(JSON_ERROR_STATE_MISMATCH)
                    throw JsonEncodeFailure(JSON_ERROR_SYNTAX)
                }
                val key = parseString()
                skipWhitespace()
                if (pos >= input.length || input[pos] != ':') throw JsonEncodeFailure(JSON_ERROR_SYNTAX)
                pos++
                val v = parseValue(depth + 1)
                if (!validateOnly) {
                    if (arr != null) {
                        arr[key] = v
                    } else if (obj != null) {
                        if (key.isEmpty() || key[0] == '\u0000') {
                            throw JsonEncodeFailure(JSON_ERROR_INVALID_PROPERTY_NAME)
                        }
                        obj.writePropertyRaw(key, v)
                    }
                }
                skipWhitespace()
                if (pos >= input.length) throw JsonEncodeFailure(JSON_ERROR_SYNTAX)
                when (input[pos]) {
                    ',' -> pos++
                    '}' -> {
                        pos++
                        return arr ?: obj ?: PhpValue.PhpNull
                    }
                    ']' -> throw JsonEncodeFailure(JSON_ERROR_STATE_MISMATCH)
                    else -> throw JsonEncodeFailure(JSON_ERROR_SYNTAX)
                }
            }
        }

        private fun parseArray(depth: Int): PhpValue {
            if (depth >= maxDepth) throw JsonEncodeFailure(JSON_ERROR_DEPTH)
            pos++ // '['
            skipWhitespace()
            val arr = if (validateOnly) null else PhpValue.PhpArray()
            if (pos < input.length && input[pos] == ']') {
                pos++
                return arr ?: PhpValue.PhpNull
            }
            while (true) {
                val v = parseValue(depth + 1)
                arr?.append(v)
                skipWhitespace()
                if (pos >= input.length) throw JsonEncodeFailure(JSON_ERROR_SYNTAX)
                when (input[pos]) {
                    ',' -> pos++
                    ']' -> {
                        pos++
                        return arr ?: PhpValue.PhpNull
                    }
                    '}' -> throw JsonEncodeFailure(JSON_ERROR_STATE_MISMATCH)
                    else -> throw JsonEncodeFailure(JSON_ERROR_SYNTAX)
                }
            }
        }

        private fun parseString(): String {
            pos++ // opening '"'
            val sb = StringBuilder()
            while (pos < input.length) {
                val ch = input[pos++]
                when {
                    ch == '"' -> return sb.toString()
                    ch.code < 0x20 -> throw JsonEncodeFailure(JSON_ERROR_CTRL_CHAR)
                    ch == '\\' -> {
                        if (pos >= input.length) throw JsonEncodeFailure(JSON_ERROR_SYNTAX)
                        val esc = input[pos++]
                        when (esc) {
                            '"' -> sb.append('"')
                            '\\' -> sb.append('\\')
                            '/' -> sb.append('/')
                            'b' -> sb.append('\b')
                            'f' -> sb.append('\u000C')
                            'n' -> sb.append('\n')
                            'r' -> sb.append('\r')
                            't' -> sb.append('\t')
                            'u' -> {
                                val u1 = readHex4()
                                if (u1 in 0xD800..0xDBFF) {
                                    if (pos + 6 <= input.length && input[pos] == '\\' && input[pos + 1] == 'u') {
                                        pos += 2
                                        val u2 = readHex4()
                                        if (u2 in 0xDC00..0xDFFF) {
                                            sb.append(u1.toChar()).append(u2.toChar())
                                        } else {
                                            throw JsonEncodeFailure(JSON_ERROR_UTF16)
                                        }
                                    } else {
                                        throw JsonEncodeFailure(JSON_ERROR_UTF16)
                                    }
                                } else if (u1 in 0xDC00..0xDFFF) {
                                    throw JsonEncodeFailure(JSON_ERROR_UTF16)
                                } else {
                                    sb.append(u1.toChar())
                                }
                            }
                            else -> throw JsonEncodeFailure(JSON_ERROR_SYNTAX)
                        }
                    }
                    else -> sb.append(ch)
                }
            }
            throw JsonEncodeFailure(JSON_ERROR_SYNTAX)
        }

        private fun readHex4(): Int {
            if (pos + 4 > input.length) throw JsonEncodeFailure(JSON_ERROR_SYNTAX)
            var v = 0
            for (i in 0 until 4) {
                val ch = input[pos++]
                val d = when (ch) {
                    in '0'..'9' -> ch.code - '0'.code
                    in 'a'..'f' -> ch.code - 'a'.code + 10
                    in 'A'..'F' -> ch.code - 'A'.code + 10
                    else -> throw JsonEncodeFailure(JSON_ERROR_SYNTAX)
                }
                v = (v shl 4) or d
            }
            return v
        }

        private fun parseLiteral(literal: String, value: PhpValue): PhpValue {
            if (!input.startsWith(literal, pos)) throw JsonEncodeFailure(JSON_ERROR_SYNTAX)
            pos += literal.length
            return value
        }

        private fun parseNumber(): PhpValue {
            val start = pos
            if (input[pos] == '-') pos++
            if (pos >= input.length) throw JsonEncodeFailure(JSON_ERROR_SYNTAX)
            if (input[pos] == '0') {
                pos++
                if (pos < input.length && input[pos] in '0'..'9') {
                    throw JsonEncodeFailure(JSON_ERROR_SYNTAX)
                }
            } else if (input[pos] in '1'..'9') {
                while (pos < input.length && input[pos] in '0'..'9') pos++
            } else {
                throw JsonEncodeFailure(JSON_ERROR_SYNTAX)
            }
            var isFloat = false
            if (pos < input.length && input[pos] == '.') {
                isFloat = true
                pos++
                if (pos >= input.length || input[pos] !in '0'..'9') throw JsonEncodeFailure(JSON_ERROR_SYNTAX)
                while (pos < input.length && input[pos] in '0'..'9') pos++
            }
            if (pos < input.length && (input[pos] == 'e' || input[pos] == 'E')) {
                isFloat = true
                pos++
                if (pos < input.length && (input[pos] == '+' || input[pos] == '-')) pos++
                if (pos >= input.length || input[pos] !in '0'..'9') throw JsonEncodeFailure(JSON_ERROR_SYNTAX)
                while (pos < input.length && input[pos] in '0'..'9') pos++
            }
            if (validateOnly) return PhpValue.PhpNull
            val slice = input.substring(start, pos)
            if (!isFloat) {
                val asLong = slice.toLongOrNull()
                if (asLong != null) return PhpValue.PhpInt(asLong)
            }
            val asDouble = slice.toDoubleOrNull() ?: throw JsonEncodeFailure(JSON_ERROR_SYNTAX)
            if (!isFloat && floor(asDouble) == asDouble && asDouble >= Long.MIN_VALUE.toDouble() && asDouble <= Long.MAX_VALUE.toDouble()) {
                return PhpValue.PhpInt(asDouble.toLong())
            }
            return PhpValue.PhpFloat(asDouble)
        }

        private fun skipWhitespace() {
            while (pos < input.length) {
                val ch = input[pos]
                if (ch == ' ' || ch == '\t' || ch == '\n' || ch == '\r') pos++ else break
            }
        }
    }

    private fun validateOrRepairUtf8(bytes: ByteArray, flags: Int): String? {
        val ignore = (flags and JSON_INVALID_UTF8_IGNORE) != 0
        val substitute = (flags and JSON_INVALID_UTF8_SUBSTITUTE) != 0
        val out = StringBuilder(bytes.size)
        var i = 0
        while (i < bytes.size) {
            val b0 = bytes[i].toInt() and 0xFF
            if (b0 <= 0x7F) {
                out.append(b0.toChar())
                i++
                continue
            }
            val needed: Int
            var cp: Int
            val minCp: Int
            when {
                b0 in 0xC2..0xDF -> {
                    needed = 1
                    cp = b0 and 0x1F
                    minCp = 0x80
                }
                b0 in 0xE0..0xEF -> {
                    needed = 2
                    cp = b0 and 0x0F
                    minCp = 0x800
                }
                b0 in 0xF0..0xF4 -> {
                    needed = 3
                    cp = b0 and 0x07
                    minCp = 0x10000
                }
                else -> {
                    if (ignore) {
                        i++
                        continue
                    }
                    if (substitute) {
                        out.append('\uFFFD')
                        i++
                        continue
                    }
                    return null
                }
            }
            if (i + needed >= bytes.size) {
                if (ignore) {
                    i++
                    continue
                }
                if (substitute) {
                    out.append('\uFFFD')
                    i++
                    continue
                }
                return null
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
            if (!valid || cp < minCp || cp > 0x10FFFF || (cp in 0xD800..0xDFFF)) {
                if (ignore) {
                    i++
                    continue
                }
                if (substitute) {
                    out.append('\uFFFD')
                    i++
                    continue
                }
                return null
            }
            if (cp <= 0xFFFF) {
                out.append(cp.toChar())
            } else {
                val u = cp - 0x10000
                out.append((0xD800 + (u ushr 10)).toChar())
                out.append((0xDC00 + (u and 0x3FF)).toChar())
            }
            i += needed + 1
        }
        return out.toString()
    }

    private const val HEX_CHARS = "0123456789abcdef"
}

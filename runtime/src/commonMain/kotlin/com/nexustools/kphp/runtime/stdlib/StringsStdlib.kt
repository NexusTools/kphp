package com.nexustools.kphp.runtime.stdlib

import com.nexustools.knode.buffer.KNodeBuffer
import com.nexustools.knode.buffer.KNodeBufferEncoding
import com.nexustools.knode.modules.crypto.KNodeCrypto
import com.nexustools.kphp.optimizer.PhpCompileTimeValue
import com.nexustools.kphp.optimizer.PhpOptResult
import com.nexustools.kphp.runtime.PhpContext
import com.nexustools.kphp.runtime.PhpEngine
import com.nexustools.kphp.runtime.PhpError
import com.nexustools.kphp.runtime.PhpFunction
import com.nexustools.kphp.runtime.PhpParameterMeta
import com.nexustools.kphp.runtime.PhpValue
import com.nexustools.kphp.runtime.PhpValueError
import com.nexustools.kphp.runtime.PhpWarning
import kotlin.math.abs
import kotlin.math.ceil
import kotlin.math.floor
import kotlin.math.pow
import kotlin.math.roundToLong

/**
 * Complete binary-safe PHP 8.5 string manipulation stdlib (`strlen`, `substr*`, `str*pos`,
 * `str_replace`/`str_ireplace`/`strtr`, `sprintf`/`printf`/`vsprintf`/`vprintf`, `pack`/`unpack`,
 * `parse_str`, `version_compare`, `number_format`, `explode`/`implode`, `trim*`, `strip_tags`,
 * `htmlspecialchars*`/`htmlentities*`, `base64_*`, `bin2hex`/`hex2bin`, etc.).
 */
object StringsStdlib {
    private val NEWLINE_REGEX = Regex("(\r\n|\n\r|\r|\n)")
    private val PARSE_STR_BRACKET_REGEX = Regex("\\[([^\\]]*)\\]")
    private val ALLOWED_TAG_REGEX = Regex("<([a-zA-Z0-9:-]+)>")

    const val STR_PAD_LEFT: Int = 0
    const val STR_PAD_RIGHT: Int = 1
    const val STR_PAD_BOTH: Int = 2
    const val ENT_NOQUOTES: Int = 0
    const val ENT_COMPAT: Int = 2
    const val ENT_QUOTES: Int = 3
    const val ENT_HTML401: Int = 0
    const val ENT_SUBSTITUTE: Int = 8

    private const val DEFAULT_TRIM_CHARS = " \n\r\t\u000B\u0000"

    val functions: List<PhpFunction> = listOf(
        PhpFunction("strlen", astOptimizer = { _, args ->
            val str = (args.firstOrNull() as? PhpCompileTimeValue.StrVal)?.value ?: return@PhpFunction PhpOptResult.Leave
            PhpOptResult.Value(PhpCompileTimeValue.IntVal(str.encodeToByteArray().size.toLong()))
        }) { ctx, args ->
            val v = args.getOrNull(0)?.get() ?: PhpValue.PhpNull
            val len = if (v is PhpValue.PhpString) v.byteLength else v.toPhpString(ctx).encodeToByteArray().size
            PhpValue.PhpInt(len.toLong())
        },
        PhpFunction("substr") { ctx, args ->
            val strVal = toPhpStringValue(ctx, args.getOrNull(0)?.get() ?: PhpValue.PhpNull)
            val bytes = strVal.unsafeBytes()
            val len = bytes.size
            var offset = args.getOrNull(1)?.get()?.toPhpInt()?.toInt() ?: 0
            val lengthArg = args.getOrNull(2)?.get()
            if (offset < 0) offset = maxOf(0, len + offset)
            if (offset > len) return@PhpFunction PhpValue.PhpString.EMPTY
            val end = if (lengthArg == null || lengthArg is PhpValue.PhpNull) {
                len
            } else {
                val req = lengthArg.toPhpInt().toInt()
                if (req < 0) maxOf(offset, len + req) else minOf(len, offset + req)
            }
            strVal.sliceBytes(offset, end)
        },
        PhpFunction("substr_count") { ctx, args ->
            val haystack = toPhpStringValue(ctx, args.getOrNull(0)?.get() ?: PhpValue.PhpNull).asUtf8String()
            val needle = (args.getOrNull(1)?.get() ?: PhpValue.PhpNull).toPhpString(ctx)
            if (needle.isEmpty()) throw PhpValueError("substr_count(): Argument #2 (\$needle) must not be empty")
            val offsetRaw = args.getOrNull(2)?.get()?.toPhpInt()?.toInt() ?: 0
            val offset = if (offsetRaw < 0) maxOf(0, haystack.length + offsetRaw) else offsetRaw
            if (offset > haystack.length) return@PhpFunction PhpValue.PhpInt(0L)
            val lengthArg = args.getOrNull(3)?.get()
            val end = if (lengthArg == null || lengthArg is PhpValue.PhpNull) {
                haystack.length
            } else {
                val l = lengthArg.toPhpInt().toInt()
                if (l < 0) maxOf(offset, haystack.length + l) else minOf(haystack.length, offset + l)
            }
            val sub = haystack.substring(offset, end)
            var count = 0L
            var pos = 0
            while (true) {
                val found = sub.indexOf(needle, pos)
                if (found < 0) break
                count++
                pos = found + needle.length
            }
            PhpValue.PhpInt(count)
        },
        PhpFunction("substr_compare") { ctx, args ->
            val mainStr = (args.getOrNull(0)?.get() ?: PhpValue.PhpNull).toPhpString(ctx)
            val str = (args.getOrNull(1)?.get() ?: PhpValue.PhpNull).toPhpString(ctx)
            var offset = args.getOrNull(2)?.get()?.toPhpInt()?.toInt() ?: 0
            if (offset < 0) offset += mainStr.length
            if (offset < 0 || offset > mainStr.length) {
                throw PhpValueError("substr_compare(): Argument #3 (\$offset) must be contained in argument #1 (\$haystack)")
            }
            val lengthArg = args.getOrNull(3)?.get()
            val length = if (lengthArg == null || lengthArg is PhpValue.PhpNull) {
                maxOf(mainStr.length - offset, str.length)
            } else {
                lengthArg.toPhpInt().toInt().coerceAtLeast(0)
            }
            val ci = args.getOrNull(4)?.get()?.isTruthy() == true
            val sub1 = mainStr.substring(offset, minOf(mainStr.length, offset + length))
            val sub2 = str.substring(0, minOf(str.length, length))
            val cmp = if (ci) sub1.lowercase().compareTo(sub2.lowercase()) else sub1.compareTo(sub2)
            PhpValue.PhpInt(cmp.toLong())
        },
        PhpFunction("substr_replace") { ctx, args ->
            val subject = args.getOrNull(0)?.get() ?: PhpValue.PhpNull
            val replacement = args.getOrNull(1)?.get() ?: PhpValue.PhpString.EMPTY
            val offset = args.getOrNull(2)?.get() ?: PhpValue.PhpInt(0L)
            val length = args.getOrNull(3)?.get()
            if (subject is PhpValue.PhpArray) {
                val out = PhpValue.PhpArray()
                val reps = (replacement as? PhpValue.PhpArray)?.values()
                val offs = (offset as? PhpValue.PhpArray)?.values()
                val lens = (length as? PhpValue.PhpArray)?.values()
                subject.entriesList().forEachIndexed { idx, (k, v) ->
                    val r = reps?.getOrNull(idx) ?: if (replacement is PhpValue.PhpArray) PhpValue.PhpString.EMPTY else replacement
                    val o = offs?.getOrNull(idx) ?: if (offset is PhpValue.PhpArray) PhpValue.PhpInt(0L) else offset
                    val l = lens?.getOrNull(idx) ?: if (length is PhpValue.PhpArray) null else length
                    out[k] = PhpValue.PhpString.fromString(
                        substrReplaceSingle(v.toPhpString(ctx), r.toPhpString(ctx), o.toPhpInt().toInt(), l?.takeIf { it !is PhpValue.PhpNull }?.toPhpInt()?.toInt())
                    )
                }
                out
            } else {
                val repStr = if (replacement is PhpValue.PhpArray) replacement.values().firstOrNull()?.toPhpString(ctx) ?: "" else replacement.toPhpString(ctx)
                val offInt = if (offset is PhpValue.PhpArray) offset.values().firstOrNull()?.toPhpInt()?.toInt() ?: 0 else offset.toPhpInt().toInt()
                val lenInt = when {
                    length == null || length is PhpValue.PhpNull -> null
                    length is PhpValue.PhpArray -> length.values().firstOrNull()?.toPhpInt()?.toInt()
                    else -> length.toPhpInt().toInt()
                }
                PhpValue.PhpString.fromString(substrReplaceSingle(subject.toPhpString(ctx), repStr, offInt, lenInt))
            }
        },
        PhpFunction("strpos") { ctx, args ->
            findPos(ctx, args, ignoreCase = false, reverse = false)
        },
        PhpFunction("stripos") { ctx, args ->
            findPos(ctx, args, ignoreCase = true, reverse = false)
        },
        PhpFunction("strrpos") { ctx, args ->
            findPos(ctx, args, ignoreCase = false, reverse = true)
        },
        PhpFunction("strripos") { ctx, args ->
            findPos(ctx, args, ignoreCase = true, reverse = true)
        },
        PhpFunction("strstr") { ctx, args ->
            findSubstring(ctx, args, ignoreCase = false)
        },
        PhpFunction("strchr") { ctx, args ->
            findSubstring(ctx, args, ignoreCase = false)
        },
        PhpFunction("stristr") { ctx, args ->
            findSubstring(ctx, args, ignoreCase = true)
        },
        PhpFunction("strrchr") { ctx, args ->
            val haystack = (args.getOrNull(0)?.get() ?: PhpValue.PhpNull).toPhpString(ctx)
            val needleVal = args.getOrNull(1)?.get() ?: PhpValue.PhpNull
            val ch = if (needleVal is PhpValue.PhpInt) {
                (needleVal.value and 0xFF).toInt().toChar().toString()
            } else {
                needleVal.toPhpString(ctx).take(1)
            }
            if (ch.isEmpty()) return@PhpFunction PhpValue.PhpBool.FALSE
            val idx = haystack.lastIndexOf(ch)
            if (idx < 0) PhpValue.PhpBool.FALSE else PhpValue.PhpString.fromString(haystack.substring(idx))
        },
        PhpFunction("str_replace", parameters = listOf(
            PhpParameterMeta("search", 0),
            PhpParameterMeta("replace", 1),
            PhpParameterMeta("subject", 2),
            PhpParameterMeta("count", 3, isOptional = true, hasDefault = true, byRef = true)
        )) { ctx, args ->
            val search = args.getOrNull(0)?.get() ?: PhpValue.PhpNull
            val replace = args.getOrNull(1)?.get() ?: PhpValue.PhpNull
            val subject = args.getOrNull(2)?.get() ?: PhpValue.PhpNull
            val countRef = args.getOrNull(3)
            var totalCount = 0L
            val res = replaceInSubject(ctx, search, replace, subject, ignoreCase = false) { totalCount += it }
            countRef?.set(PhpValue.PhpInt(totalCount))
            res
        },
        PhpFunction("str_ireplace", parameters = listOf(
            PhpParameterMeta("search", 0),
            PhpParameterMeta("replace", 1),
            PhpParameterMeta("subject", 2),
            PhpParameterMeta("count", 3, isOptional = true, hasDefault = true, byRef = true)
        )) { ctx, args ->
            val search = args.getOrNull(0)?.get() ?: PhpValue.PhpNull
            val replace = args.getOrNull(1)?.get() ?: PhpValue.PhpNull
            val subject = args.getOrNull(2)?.get() ?: PhpValue.PhpNull
            val countRef = args.getOrNull(3)
            var totalCount = 0L
            val res = replaceInSubject(ctx, search, replace, subject, ignoreCase = true) { totalCount += it }
            countRef?.set(PhpValue.PhpInt(totalCount))
            res
        },
        PhpFunction("strtr") { ctx, args ->
            val subject = (args.getOrNull(0)?.get() ?: PhpValue.PhpNull).toPhpString(ctx)
            val from = args.getOrNull(1)?.get() ?: PhpValue.PhpNull
            val to = args.getOrNull(2)?.get()
            if (from is PhpValue.PhpArray) {
                val pairs = from.entriesList()
                    .map { (k, v) -> k.toString() to v.toPhpString(ctx) }
                    .filter { it.first.isNotEmpty() }
                    .sortedByDescending { it.first.length }
                if (pairs.isEmpty()) return@PhpFunction PhpValue.PhpString.fromString(subject)
                val sb = StringBuilder(subject.length)
                var i = 0
                while (i < subject.length) {
                    var matched = false
                    for ((needle, rep) in pairs) {
                        if (subject.startsWith(needle, i)) {
                            sb.append(rep)
                            i += needle.length
                            matched = true
                            break
                        }
                    }
                    if (!matched) {
                        sb.append(subject[i])
                        i++
                    }
                }
                PhpValue.PhpString.fromString(sb.toString())
            } else {
                val fromStr = from.toPhpString(ctx)
                val toStr = to?.toPhpString(ctx) ?: ""
                val len = minOf(fromStr.length, toStr.length)
                val map = HashMap<Char, Char>(len)
                for (i in 0 until len) map[fromStr[i]] = toStr[i]
                val sb = StringBuilder(subject.length)
                for (ch in subject) sb.append(map[ch] ?: ch)
                PhpValue.PhpString.fromString(sb.toString())
            }
        },
        PhpFunction("str_starts_with") { ctx, args ->
            val haystack = (args.getOrNull(0)?.get() ?: PhpValue.PhpNull).toPhpString(ctx)
            val needle = (args.getOrNull(1)?.get() ?: PhpValue.PhpNull).toPhpString(ctx)
            PhpValue.PhpBool.of(haystack.startsWith(needle))
        },
        PhpFunction("str_ends_with") { ctx, args ->
            val haystack = (args.getOrNull(0)?.get() ?: PhpValue.PhpNull).toPhpString(ctx)
            val needle = (args.getOrNull(1)?.get() ?: PhpValue.PhpNull).toPhpString(ctx)
            PhpValue.PhpBool.of(haystack.endsWith(needle))
        },
        PhpFunction("str_contains") { ctx, args ->
            val haystack = (args.getOrNull(0)?.get() ?: PhpValue.PhpNull).toPhpString(ctx)
            val needle = (args.getOrNull(1)?.get() ?: PhpValue.PhpNull).toPhpString(ctx)
            PhpValue.PhpBool.of(haystack.contains(needle))
        },
        PhpFunction("sprintf") { ctx, args ->
            val fmt = (args.getOrNull(0)?.get() ?: PhpValue.PhpNull).toPhpString(ctx)
            val values = if (args.size > 1) args.subList(1, args.size).map { it.get() } else emptyList()
            PhpValue.PhpString.fromString(formatSprintf(ctx, fmt, values))
        },
        PhpFunction("printf") { ctx, args ->
            val fmt = (args.getOrNull(0)?.get() ?: PhpValue.PhpNull).toPhpString(ctx)
            val values = if (args.size > 1) args.subList(1, args.size).map { it.get() } else emptyList()
            val formatted = formatSprintf(ctx, fmt, values)
            ctx.echo(formatted)
            PhpValue.PhpInt(formatted.encodeToByteArray().size.toLong())
        },
        PhpFunction("vsprintf") { ctx, args ->
            val fmt = (args.getOrNull(0)?.get() ?: PhpValue.PhpNull).toPhpString(ctx)
            val arr = args.getOrNull(1)?.get() as? PhpValue.PhpArray
            val values = arr?.values() ?: emptyList()
            PhpValue.PhpString.fromString(formatSprintf(ctx, fmt, values))
        },
        PhpFunction("vprintf") { ctx, args ->
            val fmt = (args.getOrNull(0)?.get() ?: PhpValue.PhpNull).toPhpString(ctx)
            val arr = args.getOrNull(1)?.get() as? PhpValue.PhpArray
            val values = arr?.values() ?: emptyList()
            val formatted = formatSprintf(ctx, fmt, values)
            ctx.echo(formatted)
            PhpValue.PhpInt(formatted.encodeToByteArray().size.toLong())
        },
        PhpFunction("number_format") { ctx, args ->
            val num = (args.getOrNull(0)?.get() ?: PhpValue.PhpInt(0L)).toPhpFloat()
            val decimals = (args.getOrNull(1)?.get()?.toPhpInt()?.toInt() ?: 0).coerceAtLeast(0)
            val decSep = args.getOrNull(2)?.get()?.takeIf { it !is PhpValue.PhpNull }?.toPhpString(ctx) ?: "."
            val thousandsSep = args.getOrNull(3)?.get()?.takeIf { it !is PhpValue.PhpNull }?.toPhpString(ctx) ?: ","
            PhpValue.PhpString.fromString(formatNumber(num, decimals, decSep, thousandsSep))
        },
        PhpFunction("pack") { ctx, args ->
            val format = (args.getOrNull(0)?.get() ?: PhpValue.PhpNull).toPhpString(ctx)
            val values = if (args.size > 1) args.subList(1, args.size).map { it.get() } else emptyList()
            PhpValue.PhpString.fromBytes(packBytes(ctx, format, values))
        },
        PhpFunction("unpack") { ctx, args ->
            val format = (args.getOrNull(0)?.get() ?: PhpValue.PhpNull).toPhpString(ctx)
            val dataVal = args.getOrNull(1)?.get() ?: PhpValue.PhpNull
            val offset = args.getOrNull(2)?.get()?.toPhpInt()?.toInt() ?: 0
            val bytes = if (dataVal is PhpValue.PhpString) dataVal.unsafeBytes() else dataVal.toPhpBytes()
            unpackBytes(ctx, format, bytes, offset)
        },
        PhpFunction("parse_str", parameters = listOf(
            PhpParameterMeta("string", 0),
            PhpParameterMeta("result", 1, isOptional = true, hasDefault = true, byRef = true)
        )) { ctx, args ->
            val query = (args.getOrNull(0)?.get() ?: PhpValue.PhpNull).toPhpString(ctx)
            val parsed = parseQueryStringToPhpArray(query)
            val resultRef = args.getOrNull(1)
            if (resultRef != null) {
                resultRef.set(parsed)
            } else {
                for ((k, v) in parsed.entriesList()) {
                    ctx.setVar(k.toString(), v)
                }
            }
            PhpValue.PhpNull
        },
        PhpFunction("version_compare") { ctx, args ->
            val v1 = (args.getOrNull(0)?.get() ?: PhpValue.PhpNull).toPhpString(ctx)
            val v2 = (args.getOrNull(1)?.get() ?: PhpValue.PhpNull).toPhpString(ctx)
            val opArg = args.getOrNull(2)?.get()
            val cmp = compareVersions(v1, v2)
            if (opArg == null || opArg is PhpValue.PhpNull) {
                PhpValue.PhpInt(cmp.toLong())
            } else {
                val op = opArg.toPhpString(ctx)
                val res = when (op) {
                    "<", "lt" -> cmp < 0
                    "<=", "le" -> cmp <= 0
                    ">", "gt" -> cmp > 0
                    ">=", "ge" -> cmp >= 0
                    "==", "=", "eq" -> cmp == 0
                    "!=", "<>", "ne" -> cmp != 0
                    else -> return@PhpFunction PhpValue.PhpNull
                }
                PhpValue.PhpBool.of(res)
            }
        },
        PhpFunction("explode") { ctx, args ->
            val delimiter = (args.getOrNull(0)?.get() ?: PhpValue.PhpNull).toPhpString(ctx)
            val str = (args.getOrNull(1)?.get() ?: PhpValue.PhpNull).toPhpString(ctx)
            if (delimiter.isEmpty()) throw PhpValueError("explode(): Argument #1 (\$separator) must not be empty")
            val limitArg = args.getOrNull(2)?.get()
            val limit = if (limitArg == null || limitArg is PhpValue.PhpNull) Int.MAX_VALUE else limitArg.toPhpInt().toInt()
            val parts = str.split(delimiter)
            val result = PhpValue.PhpArray()
            when {
                limit > 0 -> {
                    if (parts.size <= limit) {
                        for (p in parts) result.append(PhpValue.PhpString.fromString(p))
                    } else {
                        for (i in 0 until limit - 1) result.append(PhpValue.PhpString.fromString(parts[i]))
                        result.append(PhpValue.PhpString.fromString(parts.subList(limit - 1, parts.size).joinToString(delimiter)))
                    }
                }
                limit < 0 -> {
                    val keep = (parts.size + limit).coerceAtLeast(0)
                    for (i in 0 until keep) result.append(PhpValue.PhpString.fromString(parts[i]))
                }
                else -> {
                    result.append(PhpValue.PhpString.fromString(str))
                }
            }
            result
        },
        PhpFunction("implode") { ctx, args ->
            implodeImpl(ctx, args)
        },
        PhpFunction("join") { ctx, args ->
            implodeImpl(ctx, args)
        },
        PhpFunction("trim") { ctx, args ->
            val str = (args.getOrNull(0)?.get() ?: PhpValue.PhpNull).toPhpString(ctx)
            val mask = args.getOrNull(1)?.get()?.takeIf { it !is PhpValue.PhpNull }?.toPhpString(ctx)
            val chars = expandCharMask(mask ?: DEFAULT_TRIM_CHARS)
            PhpValue.PhpString.fromString(str.trim { it in chars })
        },
        PhpFunction("ltrim") { ctx, args ->
            val str = (args.getOrNull(0)?.get() ?: PhpValue.PhpNull).toPhpString(ctx)
            val mask = args.getOrNull(1)?.get()?.takeIf { it !is PhpValue.PhpNull }?.toPhpString(ctx)
            val chars = expandCharMask(mask ?: DEFAULT_TRIM_CHARS)
            PhpValue.PhpString.fromString(str.trimStart { it in chars })
        },
        PhpFunction("rtrim") { ctx, args ->
            val str = (args.getOrNull(0)?.get() ?: PhpValue.PhpNull).toPhpString(ctx)
            val mask = args.getOrNull(1)?.get()?.takeIf { it !is PhpValue.PhpNull }?.toPhpString(ctx)
            val chars = expandCharMask(mask ?: DEFAULT_TRIM_CHARS)
            PhpValue.PhpString.fromString(str.trimEnd { it in chars })
        },
        PhpFunction("chop") { ctx, args ->
            val str = (args.getOrNull(0)?.get() ?: PhpValue.PhpNull).toPhpString(ctx)
            val mask = args.getOrNull(1)?.get()?.takeIf { it !is PhpValue.PhpNull }?.toPhpString(ctx)
            val chars = expandCharMask(mask ?: DEFAULT_TRIM_CHARS)
            PhpValue.PhpString.fromString(str.trimEnd { it in chars })
        },
        PhpFunction("strip_tags") { ctx, args ->
            val str = (args.getOrNull(0)?.get() ?: PhpValue.PhpNull).toPhpString(ctx)
            val allowedArg = args.getOrNull(1)?.get()
            PhpValue.PhpString.fromString(stripTagsImpl(ctx, str, allowedArg))
        },
        PhpFunction("strtolower") { ctx, args ->
            PhpValue.PhpString.fromString((args.getOrNull(0)?.get() ?: PhpValue.PhpNull).toPhpString(ctx).lowercase())
        },
        PhpFunction("strtoupper") { ctx, args ->
            PhpValue.PhpString.fromString((args.getOrNull(0)?.get() ?: PhpValue.PhpNull).toPhpString(ctx).uppercase())
        },
        PhpFunction("ucfirst") { ctx, args ->
            val s = (args.getOrNull(0)?.get() ?: PhpValue.PhpNull).toPhpString(ctx)
            if (s.isEmpty()) PhpValue.PhpString.EMPTY
            else PhpValue.PhpString.fromString(s[0].uppercaseChar() + s.substring(1))
        },
        PhpFunction("lcfirst") { ctx, args ->
            val s = (args.getOrNull(0)?.get() ?: PhpValue.PhpNull).toPhpString(ctx)
            if (s.isEmpty()) PhpValue.PhpString.EMPTY
            else PhpValue.PhpString.fromString(s[0].lowercaseChar() + s.substring(1))
        },
        PhpFunction("ucwords") { ctx, args ->
            val s = (args.getOrNull(0)?.get() ?: PhpValue.PhpNull).toPhpString(ctx)
            val seps = args.getOrNull(1)?.get()?.takeIf { it !is PhpValue.PhpNull }?.toPhpString(ctx) ?: " \t\r\n\u000C\u000B"
            val sepSet = seps.toHashSet()
            val sb = StringBuilder(s.length)
            var nextUpper = true
            for (ch in s) {
                if (ch in sepSet) {
                    sb.append(ch)
                    nextUpper = true
                } else if (nextUpper) {
                    sb.append(ch.uppercaseChar())
                    nextUpper = false
                } else {
                    sb.append(ch)
                }
            }
            PhpValue.PhpString.fromString(sb.toString())
        },
        PhpFunction("strcmp") { ctx, args ->
            val b1 = toPhpStringValue(ctx, args.getOrNull(0)?.get() ?: PhpValue.PhpNull).unsafeBytes()
            val b2 = toPhpStringValue(ctx, args.getOrNull(1)?.get() ?: PhpValue.PhpNull).unsafeBytes()
            PhpValue.PhpInt(compareByteArrays(b1, b2).toLong())
        },
        PhpFunction("strncmp") { ctx, args ->
            val b1 = toPhpStringValue(ctx, args.getOrNull(0)?.get() ?: PhpValue.PhpNull).unsafeBytes()
            val b2 = toPhpStringValue(ctx, args.getOrNull(1)?.get() ?: PhpValue.PhpNull).unsafeBytes()
            val len = args.getOrNull(2)?.get()?.toPhpInt()?.toInt() ?: 0
            if (len < 0) throw PhpValueError("strncmp(): Argument #3 (\$length) must be greater than or equal to 0")
            val s1 = b1.copyOf(minOf(len, b1.size))
            val s2 = b2.copyOf(minOf(len, b2.size))
            PhpValue.PhpInt(compareByteArrays(s1, s2).toLong())
        },
        PhpFunction("strcasecmp") { ctx, args ->
            val s1 = (args.getOrNull(0)?.get() ?: PhpValue.PhpNull).toPhpString(ctx).lowercase()
            val s2 = (args.getOrNull(1)?.get() ?: PhpValue.PhpNull).toPhpString(ctx).lowercase()
            PhpValue.PhpInt(s1.compareTo(s2).toLong())
        },
        PhpFunction("strncasecmp") { ctx, args ->
            val s1 = (args.getOrNull(0)?.get() ?: PhpValue.PhpNull).toPhpString(ctx).lowercase()
            val s2 = (args.getOrNull(1)?.get() ?: PhpValue.PhpNull).toPhpString(ctx).lowercase()
            val len = args.getOrNull(2)?.get()?.toPhpInt()?.toInt() ?: 0
            if (len < 0) throw PhpValueError("strncasecmp(): Argument #3 (\$length) must be greater than or equal to 0")
            val p1 = s1.substring(0, minOf(len, s1.length))
            val p2 = s2.substring(0, minOf(len, s2.length))
            PhpValue.PhpInt(p1.compareTo(p2).toLong())
        },
        PhpFunction("strnatcmp") { ctx, args ->
            val s1 = (args.getOrNull(0)?.get() ?: PhpValue.PhpNull).toPhpString(ctx)
            val s2 = (args.getOrNull(1)?.get() ?: PhpValue.PhpNull).toPhpString(ctx)
            PhpValue.PhpInt(naturalCompare(s1, s2, caseInsensitive = false).toLong())
        },
        PhpFunction("strnatcasecmp") { ctx, args ->
            val s1 = (args.getOrNull(0)?.get() ?: PhpValue.PhpNull).toPhpString(ctx)
            val s2 = (args.getOrNull(1)?.get() ?: PhpValue.PhpNull).toPhpString(ctx)
            PhpValue.PhpInt(naturalCompare(s1, s2, caseInsensitive = true).toLong())
        },
        PhpFunction("addslashes") { ctx, args ->
            val s = (args.getOrNull(0)?.get() ?: PhpValue.PhpNull).toPhpString(ctx)
            val sb = StringBuilder(s.length)
            for (ch in s) {
                when (ch) {
                    '\\', '\'', '"' -> { sb.append('\\'); sb.append(ch) }
                    '\u0000' -> sb.append("\\0")
                    else -> sb.append(ch)
                }
            }
            PhpValue.PhpString.fromString(sb.toString())
        },
        PhpFunction("stripslashes") { ctx, args ->
            val s = (args.getOrNull(0)?.get() ?: PhpValue.PhpNull).toPhpString(ctx)
            PhpValue.PhpString.fromString(stripSlashesImpl(s))
        },
        PhpFunction("addcslashes") { ctx, args ->
            val s = (args.getOrNull(0)?.get() ?: PhpValue.PhpNull).toPhpString(ctx)
            val chars = expandCharMask((args.getOrNull(1)?.get() ?: PhpValue.PhpNull).toPhpString(ctx))
            val sb = StringBuilder(s.length)
            for (ch in s) {
                if (ch in chars) {
                    when (ch) {
                        '\n' -> sb.append("\\n")
                        '\r' -> sb.append("\\r")
                        '\t' -> sb.append("\\t")
                        '\u0007' -> sb.append("\\a")
                        '\b' -> sb.append("\\b")
                        '\u000C' -> sb.append("\\f")
                        '\u000B' -> sb.append("\\v")
                        else -> {
                            if (ch.code < 32 || ch.code >= 127) {
                                sb.append('\\').append(ch.code.toString(8).padStart(3, '0'))
                            } else {
                                sb.append('\\').append(ch)
                            }
                        }
                    }
                } else {
                    sb.append(ch)
                }
            }
            PhpValue.PhpString.fromString(sb.toString())
        },
        PhpFunction("stripcslashes") { ctx, args ->
            val s = (args.getOrNull(0)?.get() ?: PhpValue.PhpNull).toPhpString(ctx)
            PhpValue.PhpString.fromString(stripCSlashesImpl(s))
        },
        PhpFunction("htmlspecialchars") { ctx, args ->
            val s = (args.getOrNull(0)?.get() ?: PhpValue.PhpNull).toPhpString(ctx)
            val flags = args.getOrNull(1)?.get()?.toPhpInt()?.toInt() ?: (ENT_QUOTES or ENT_SUBSTITUTE)
            val doubleEncode = args.getOrNull(3)?.get()?.isTruthy() ?: true
            PhpValue.PhpString.fromString(htmlSpecialCharsImpl(s, flags, doubleEncode))
        },
        PhpFunction("htmlspecialchars_decode") { ctx, args ->
            val s = (args.getOrNull(0)?.get() ?: PhpValue.PhpNull).toPhpString(ctx)
            val flags = args.getOrNull(1)?.get()?.toPhpInt()?.toInt() ?: ENT_QUOTES
            PhpValue.PhpString.fromString(htmlSpecialCharsDecodeImpl(s, flags))
        },
        PhpFunction("htmlentities") { ctx, args ->
            val s = (args.getOrNull(0)?.get() ?: PhpValue.PhpNull).toPhpString(ctx)
            val flags = args.getOrNull(1)?.get()?.toPhpInt()?.toInt() ?: (ENT_QUOTES or ENT_SUBSTITUTE)
            val doubleEncode = args.getOrNull(3)?.get()?.isTruthy() ?: true
            PhpValue.PhpString.fromString(htmlSpecialCharsImpl(s, flags, doubleEncode))
        },
        PhpFunction("html_entity_decode") { ctx, args ->
            val s = (args.getOrNull(0)?.get() ?: PhpValue.PhpNull).toPhpString(ctx)
            val flags = args.getOrNull(1)?.get()?.toPhpInt()?.toInt() ?: ENT_QUOTES
            PhpValue.PhpString.fromString(htmlSpecialCharsDecodeImpl(s, flags))
        },
        PhpFunction("strtok") { ctx, args ->
            val arg0 = (args.getOrNull(0)?.get() ?: PhpValue.PhpNull).toPhpString(ctx)
            val arg1 = args.getOrNull(1)?.get()
            val delimiters: String
            if (arg1 != null && arg1 !is PhpValue.PhpNull) {
                ctx.strtokSource = arg0
                ctx.strtokIndex = 0
                delimiters = arg1.toPhpString(ctx)
            } else {
                delimiters = arg0
            }
            val src = ctx.strtokSource ?: return@PhpFunction PhpValue.PhpBool.FALSE
            var idx = ctx.strtokIndex
            val sepSet = delimiters.toHashSet()
            while (idx < src.length && src[idx] in sepSet) idx++
            if (idx >= src.length) {
                ctx.strtokIndex = idx
                return@PhpFunction PhpValue.PhpBool.FALSE
            }
            val start = idx
            while (idx < src.length && src[idx] !in sepSet) idx++
            ctx.strtokIndex = idx
            PhpValue.PhpString.fromString(src.substring(start, idx))
        },
        PhpFunction("nl2br") { ctx, args ->
            val s = (args.getOrNull(0)?.get() ?: PhpValue.PhpNull).toPhpString(ctx)
            val isXhtml = args.getOrNull(1)?.get()?.isTruthy() ?: true
            val tag = if (isXhtml) "<br />" else "<br>"
            val out = s.replace(NEWLINE_REGEX) { match -> tag + match.value }
            PhpValue.PhpString.fromString(out)
        },
        PhpFunction("str_repeat") { ctx, args ->
            val input = toPhpStringValue(ctx, args.getOrNull(0)?.get() ?: PhpValue.PhpNull)
            val times = args.getOrNull(1)?.get()?.toPhpInt()?.toInt() ?: 0
            if (times < 0) throw PhpValueError("str_repeat(): Argument #2 (\$times) must be greater than or equal to 0")
            if (times == 0 || input.isEmpty()) return@PhpFunction PhpValue.PhpString.EMPTY
            if (times > 10_000_000) throw PhpWarning("str_repeat(): Repeat multiplier is too large")
            val src = input.unsafeBytes()
            val out = ByteArray(src.size * times)
            var offset = 0
            repeat(times) {
                src.copyInto(out, offset)
                offset += src.size
            }
            PhpValue.PhpString.fromBytes(out)
        },
        PhpFunction("str_pad") { ctx, args ->
            val s = (args.getOrNull(0)?.get() ?: PhpValue.PhpNull).toPhpString(ctx)
            val length = args.getOrNull(1)?.get()?.toPhpInt()?.toInt() ?: 0
            val padStr = args.getOrNull(2)?.get()?.takeIf { it !is PhpValue.PhpNull }?.toPhpString(ctx) ?: " "
            val padType = args.getOrNull(3)?.get()?.toPhpInt()?.toInt() ?: STR_PAD_RIGHT
            if (padStr.isEmpty()) throw PhpValueError("str_pad(): Argument #3 (\$pad_string) must not be empty")
            if (s.length >= length) return@PhpFunction PhpValue.PhpString.fromString(s)
            val needed = length - s.length
            fun makePad(n: Int): String = buildString(n) {
                var i = 0
                while (i < n) {
                    append(padStr[i % padStr.length])
                    i++
                }
            }
            val res = when (padType) {
                STR_PAD_LEFT -> makePad(needed) + s
                STR_PAD_BOTH -> {
                    val left = needed / 2
                    val right = needed - left
                    makePad(left) + s + makePad(right)
                }
                STR_PAD_RIGHT -> s + makePad(needed)
                else -> throw PhpValueError("str_pad(): Argument #4 (\$pad_type) must be STR_PAD_LEFT, STR_PAD_RIGHT, or STR_PAD_BOTH")
            }
            PhpValue.PhpString.fromString(res)
        },
        PhpFunction("str_split") { ctx, args ->
            val str = toPhpStringValue(ctx, args.getOrNull(0)?.get() ?: PhpValue.PhpNull)
            val length = args.getOrNull(1)?.get()?.toPhpInt()?.toInt() ?: 1
            if (length < 1) throw PhpValueError("str_split(): Argument #2 (\$length) must be greater than 0")
            val bytes = str.unsafeBytes()
            val arr = PhpValue.PhpArray()
            if (bytes.isEmpty()) {
                arr.append(PhpValue.PhpString.EMPTY)
                return@PhpFunction arr
            }
            var i = 0
            while (i < bytes.size) {
                val end = minOf(bytes.size, i + length)
                arr.append(str.sliceBytes(i, end))
                i += length
            }
            arr
        },
        PhpFunction("chunk_split") { ctx, args ->
            val s = (args.getOrNull(0)?.get() ?: PhpValue.PhpNull).toPhpString(ctx)
            val len = args.getOrNull(1)?.get()?.toPhpInt()?.toInt() ?: 76
            val sep = args.getOrNull(2)?.get()?.takeIf { it !is PhpValue.PhpNull }?.toPhpString(ctx) ?: "\r\n"
            if (len < 1) throw PhpValueError("chunk_split(): Argument #2 (\$length) must be greater than 0")
            if (s.isEmpty()) return@PhpFunction PhpValue.PhpString.fromString(sep)
            val sb = StringBuilder()
            var i = 0
            while (i < s.length) {
                val end = minOf(s.length, i + len)
                sb.append(s, i, end).append(sep)
                i += len
            }
            PhpValue.PhpString.fromString(sb.toString())
        },
        PhpFunction("strrev") { ctx, args ->
            val str = toPhpStringValue(ctx, args.getOrNull(0)?.get() ?: PhpValue.PhpNull)
            val bytes = str.unsafeBytes()
            val rev = ByteArray(bytes.size) { i -> bytes[bytes.size - 1 - i] }
            PhpValue.PhpString.fromBytes(rev)
        },
        PhpFunction("str_shuffle") { ctx, args ->
            val str = toPhpStringValue(ctx, args.getOrNull(0)?.get() ?: PhpValue.PhpNull)
            val bytes = str.asBytes()
            for (i in bytes.size - 1 downTo 1) {
                val j = KNodeCrypto.randomInt(0, i + 1)
                val tmp = bytes[i]
                bytes[i] = bytes[j]
                bytes[j] = tmp
            }
            PhpValue.PhpString.fromBytes(bytes)
        },
        PhpFunction("wordwrap") { ctx, args ->
            val str = (args.getOrNull(0)?.get() ?: PhpValue.PhpNull).toPhpString(ctx)
            val width = args.getOrNull(1)?.get()?.toPhpInt()?.toInt() ?: 75
            val breakStr = args.getOrNull(2)?.get()?.takeIf { it !is PhpValue.PhpNull }?.toPhpString(ctx) ?: "\n"
            val cutLong = args.getOrNull(3)?.get()?.isTruthy() == true
            PhpValue.PhpString.fromString(wordWrapImpl(str, width, breakStr, cutLong))
        },
        PhpFunction("chr") { _, args ->
            val code = (args.getOrNull(0)?.get()?.toPhpInt()?.toInt() ?: 0) and 0xFF
            PhpValue.PhpString.fromBytes(byteArrayOf(code.toByte()))
        },
        PhpFunction("ord") { ctx, args ->
            val v = args.getOrNull(0)?.get() ?: PhpValue.PhpNull
            val byte = when (v) {
                is PhpValue.PhpString -> if (v.isEmpty()) 0 else v.getByte(0)
                else -> {
                    val s = v.toPhpString(ctx).encodeToByteArray()
                    if (s.isEmpty()) 0 else s[0].toInt() and 0xFF
                }
            }
            PhpValue.PhpInt(byte.toLong())
        },
        PhpFunction("bin2hex") { ctx, args ->
            val v = toPhpStringValue(ctx, args.getOrNull(0)?.get() ?: PhpValue.PhpNull)
            val bytes = v.unsafeBytes()
            val hex = KNodeBuffer.wrap(bytes).toString(KNodeBufferEncoding.HEX)
            PhpValue.PhpString.fromString(hex)
        },
        PhpFunction("hex2bin") { ctx, args ->
            val hex = (args.getOrNull(0)?.get() ?: PhpValue.PhpNull).toPhpString(ctx)
            if (hex.length % 2 != 0) {
                ctx.triggerError("hex2bin(): Hexadecimal input string must have an even length", PhpError.E_WARNING)
                return@PhpFunction PhpValue.PhpBool.FALSE
            }
            val out = ByteArray(hex.length / 2)
            for (i in out.indices) {
                val hi = hexDigit(hex[i * 2])
                val lo = hexDigit(hex[i * 2 + 1])
                if (hi < 0 || lo < 0) {
                    ctx.triggerError("hex2bin(): Input string must be hexadecimal string", PhpError.E_WARNING)
                    return@PhpFunction PhpValue.PhpBool.FALSE
                }
                out[i] = ((hi shl 4) or lo).toByte()
            }
            PhpValue.PhpString.fromBytes(out)
        },
        PhpFunction("base64_encode") { ctx, args ->
            val v = toPhpStringValue(ctx, args.getOrNull(0)?.get() ?: PhpValue.PhpNull)
            val b64 = KNodeBuffer.wrap(v.unsafeBytes()).toString(KNodeBufferEncoding.BASE64)
            PhpValue.PhpString.fromString(b64)
        },
        PhpFunction("base64_decode") { ctx, args ->
            val str = (args.getOrNull(0)?.get() ?: PhpValue.PhpNull).toPhpString(ctx)
            val strict = args.getOrNull(1)?.get()?.isTruthy() == true
            val decoded = decodeBase64(str, strict) ?: return@PhpFunction PhpValue.PhpBool.FALSE
            PhpValue.PhpString.fromBytes(decoded)
        },
        PhpFunction("strspn") { ctx, args ->
            PhpValue.PhpInt(strSpnImpl(ctx, args, complement = false).toLong())
        },
        PhpFunction("strcspn") { ctx, args ->
            PhpValue.PhpInt(strSpnImpl(ctx, args, complement = true).toLong())
        },
        PhpFunction("strpbrk") { ctx, args ->
            val str = (args.getOrNull(0)?.get() ?: PhpValue.PhpNull).toPhpString(ctx)
            val charlist = (args.getOrNull(1)?.get() ?: PhpValue.PhpNull).toPhpString(ctx)
            val set = charlist.toHashSet()
            for (i in str.indices) {
                if (str[i] in set) {
                    return@PhpFunction PhpValue.PhpString.fromString(str.substring(i))
                }
            }
            PhpValue.PhpBool.FALSE
        }
    )

    fun register(engine: PhpEngine) {
        engine.registerConstant("STR_PAD_LEFT", PhpValue.PhpInt(STR_PAD_LEFT.toLong()))
        engine.registerConstant("STR_PAD_RIGHT", PhpValue.PhpInt(STR_PAD_RIGHT.toLong()))
        engine.registerConstant("STR_PAD_BOTH", PhpValue.PhpInt(STR_PAD_BOTH.toLong()))
        engine.registerConstant("ENT_NOQUOTES", PhpValue.PhpInt(ENT_NOQUOTES.toLong()))
        engine.registerConstant("ENT_COMPAT", PhpValue.PhpInt(ENT_COMPAT.toLong()))
        engine.registerConstant("ENT_QUOTES", PhpValue.PhpInt(ENT_QUOTES.toLong()))
        engine.registerConstant("ENT_HTML401", PhpValue.PhpInt(ENT_HTML401.toLong()))
        engine.registerConstant("ENT_SUBSTITUTE", PhpValue.PhpInt(ENT_SUBSTITUTE.toLong()))
        engine.registerFunctions(functions)
    }

    private fun toPhpStringValue(ctx: PhpContext, value: PhpValue): PhpValue.PhpString =
        if (value is PhpValue.PhpString) value else PhpValue.PhpString.fromString(value.toPhpString(ctx))

    private fun substrReplaceSingle(src: String, rep: String, offsetRaw: Int, lengthRaw: Int?): String {
        val len = src.length
        val start = (if (offsetRaw < 0) len + offsetRaw else offsetRaw).coerceIn(0, len)
        val end = when {
            lengthRaw == null -> len
            lengthRaw < 0 -> (len + lengthRaw).coerceIn(start, len)
            else -> (start + lengthRaw).coerceIn(start, len)
        }
        return src.substring(0, start) + rep + src.substring(end)
    }

    private fun findPos(
        ctx: PhpContext,
        args: List<com.nexustools.kphp.runtime.PhpReference>,
        ignoreCase: Boolean,
        reverse: Boolean
    ): PhpValue {
        val haystack = (args.getOrNull(0)?.get() ?: PhpValue.PhpNull).toPhpString(ctx)
        val needle = (args.getOrNull(1)?.get() ?: PhpValue.PhpNull).toPhpString(ctx)
        val offsetArg = args.getOrNull(2)?.get()
        val offsetRaw = offsetArg?.takeIf { it !is PhpValue.PhpNull }?.toPhpInt()?.toInt() ?: 0

        if (!reverse) {
            val offset = if (offsetRaw < 0) haystack.length + offsetRaw else offsetRaw
            if (offset < 0 || offset > haystack.length) {
                throw PhpValueError("strpos(): Argument #3 (\$offset) must be contained in argument #1 (\$haystack)")
            }
            val idx = if (ignoreCase) {
                haystack.lowercase().indexOf(needle.lowercase(), offset)
            } else {
                haystack.indexOf(needle, offset)
            }
            return if (idx < 0) PhpValue.PhpBool.FALSE else PhpValue.PhpInt(idx.toLong())
        } else {
            val h = if (ignoreCase) haystack.lowercase() else haystack
            val n = if (ignoreCase) needle.lowercase() else needle
            val idx = if (offsetArg == null || offsetArg is PhpValue.PhpNull) {
                h.lastIndexOf(n)
            } else if (offsetRaw >= 0) {
                if (offsetRaw > h.length) return PhpValue.PhpBool.FALSE
                h.lastIndexOf(n, startIndex = h.length).let { _ ->
                    val sub = h.substring(offsetRaw)
                    val found = sub.lastIndexOf(n)
                    if (found < 0) -1 else found + offsetRaw
                }
            } else {
                val maxStart = h.length + offsetRaw
                if (maxStart < 0) -1 else h.lastIndexOf(n, maxStart)
            }
            return if (idx < 0) PhpValue.PhpBool.FALSE else PhpValue.PhpInt(idx.toLong())
        }
    }

    private fun findSubstring(
        ctx: PhpContext,
        args: List<com.nexustools.kphp.runtime.PhpReference>,
        ignoreCase: Boolean
    ): PhpValue {
        val haystack = (args.getOrNull(0)?.get() ?: PhpValue.PhpNull).toPhpString(ctx)
        val needle = (args.getOrNull(1)?.get() ?: PhpValue.PhpNull).toPhpString(ctx)
        val beforeNeedle = args.getOrNull(2)?.get()?.isTruthy() == true
        val idx = if (ignoreCase) haystack.lowercase().indexOf(needle.lowercase()) else haystack.indexOf(needle)
        if (idx < 0) return PhpValue.PhpBool.FALSE
        return PhpValue.PhpString.fromString(if (beforeNeedle) haystack.substring(0, idx) else haystack.substring(idx))
    }

    private fun replaceInSubject(
        ctx: PhpContext,
        search: PhpValue,
        replace: PhpValue,
        subject: PhpValue,
        ignoreCase: Boolean,
        onCount: (Long) -> Unit
    ): PhpValue {
        if (subject is PhpValue.PhpArray) {
            val out = PhpValue.PhpArray()
            for ((k, v) in subject.entriesList()) {
                out[k] = replaceInSubject(ctx, search, replace, v, ignoreCase, onCount)
            }
            return out
        }
        var current = subject.toPhpString(ctx)
        val searches = if (search is PhpValue.PhpArray) search.values().map { it.toPhpString(ctx) } else listOf(search.toPhpString(ctx))
        val replaces = if (replace is PhpValue.PhpArray) replace.values().map { it.toPhpString(ctx) } else null
        searches.forEachIndexed { idx, needle ->
            val rep = when {
                replaces != null -> replaces.getOrNull(idx) ?: ""
                replace is PhpValue.PhpArray -> ""
                else -> replace.toPhpString(ctx)
            }
            if (needle.isNotEmpty()) {
                var hits = 0L
                val sb = StringBuilder(current.length)
                var pos = 0
                val haystackNorm = if (ignoreCase) current.lowercase() else current
                val needleNorm = if (ignoreCase) needle.lowercase() else needle
                while (true) {
                    val found = haystackNorm.indexOf(needleNorm, pos)
                    if (found < 0) {
                        sb.append(current, pos, current.length)
                        break
                    }
                    sb.append(current, pos, found)
                    sb.append(rep)
                    pos = found + needle.length
                    hits++
                }
                current = sb.toString()
                onCount(hits)
            }
        }
        return PhpValue.PhpString.fromString(current)
    }

    private fun implodeImpl(ctx: PhpContext, args: List<com.nexustools.kphp.runtime.PhpReference>): PhpValue.PhpString {
        val a0 = args.getOrNull(0)?.get() ?: PhpValue.PhpNull
        val a1 = args.getOrNull(1)?.get()
        val glue: String
        val pieces: PhpValue.PhpArray
        when {
            a0 is PhpValue.PhpArray -> {
                pieces = a0
                glue = a1?.takeIf { it !is PhpValue.PhpNull }?.toPhpString(ctx) ?: ""
            }
            a1 is PhpValue.PhpArray -> {
                glue = a0.toPhpString(ctx)
                pieces = a1
            }
            else -> return PhpValue.PhpString.EMPTY
        }
        return PhpValue.PhpString.fromString(pieces.values().joinToString(glue) { it.toPhpString(ctx) })
    }

    internal fun formatSprintf(ctx: PhpContext, fmt: String, values: List<PhpValue>): String {
        val out = StringBuilder(fmt.length)
        var i = 0
        var nextArgIdx = 0
        while (i < fmt.length) {
            val ch = fmt[i]
            if (ch != '%') {
                out.append(ch)
                i++
                continue
            }
            if (i + 1 < fmt.length && fmt[i + 1] == '%') {
                out.append('%')
                i += 2
                continue
            }
            var cursor = i + 1
            // Optional positional arg N$
            var explicitIdx: Int? = null
            var digitEnd = cursor
            while (digitEnd < fmt.length && fmt[digitEnd] in '0'..'9') digitEnd++
            if (digitEnd > cursor && digitEnd < fmt.length && fmt[digitEnd] == '$') {
                explicitIdx = fmt.substring(cursor, digitEnd).toInt() - 1
                cursor = digitEnd + 1
            }
            // Flags
            var forceSign = false
            var leftAlign = false
            var padChar = ' '
            while (cursor < fmt.length) {
                when (fmt[cursor]) {
                    '+' -> { forceSign = true; cursor++ }
                    '-' -> { leftAlign = true; cursor++ }
                    '0' -> { padChar = '0'; cursor++ }
                    ' ' -> { padChar = ' '; cursor++ }
                    '\'' -> {
                        if (cursor + 1 < fmt.length) {
                            padChar = fmt[cursor + 1]
                            cursor += 2
                        } else {
                            cursor++
                        }
                    }
                    else -> break
                }
            }
            // Width
            var width = 0
            if (cursor < fmt.length && fmt[cursor] == '*') {
                val wArg = values.getOrNull(nextArgIdx++) ?: PhpValue.PhpInt(0L)
                width = wArg.toPhpInt().toInt().coerceAtLeast(0)
                cursor++
            } else {
                val wStart = cursor
                while (cursor < fmt.length && fmt[cursor] in '0'..'9') cursor++
                if (cursor > wStart) width = fmt.substring(wStart, cursor).toInt()
            }
            // Precision
            var precision: Int? = null
            if (cursor < fmt.length && fmt[cursor] == '.') {
                cursor++
                if (cursor < fmt.length && fmt[cursor] == '*') {
                    val pArg = values.getOrNull(nextArgIdx++) ?: PhpValue.PhpInt(0L)
                    precision = pArg.toPhpInt().toInt().coerceAtLeast(0)
                    cursor++
                } else {
                    val pStart = cursor
                    while (cursor < fmt.length && fmt[cursor] in '0'..'9') cursor++
                    precision = if (cursor > pStart) fmt.substring(pStart, cursor).toInt() else 0
                }
            }
            if (cursor >= fmt.length) {
                out.append(fmt.substring(i))
                break
            }
            val spec = fmt[cursor++]
            val argIdx = explicitIdx ?: nextArgIdx++
            val argVal = values.getOrNull(argIdx) ?: PhpValue.PhpNull

            var formatted = when (spec) {
                's' -> {
                    val s = argVal.toPhpString(ctx)
                    if (precision != null && precision < s.length) s.substring(0, precision) else s
                }
                'd', 'i' -> {
                    val n = argVal.toPhpInt()
                    if (forceSign && n >= 0) "+$n" else n.toString()
                }
                'u' -> {
                    val n = argVal.toPhpInt().toULong()
                    n.toString()
                }
                'f', 'F' -> {
                    val d = argVal.toPhpFloat()
                    val prec = precision ?: 6
                    val raw = formatFixed(d, prec)
                    if (forceSign && d >= 0 && !raw.startsWith("+")) "+$raw" else raw
                }
                'e', 'E' -> {
                    val d = argVal.toPhpFloat()
                    val prec = precision ?: 6
                    val raw = formatScientific(d, prec, uppercase = (spec == 'E'))
                    if (forceSign && d >= 0 && !raw.startsWith("+")) "+$raw" else raw
                }
                'g', 'G' -> {
                    val d = argVal.toPhpFloat()
                    val prec = (precision ?: 6).coerceAtLeast(1)
                    formatGeneralFloat(d, prec, uppercase = (spec == 'G'))
                }
                'x' -> argVal.toPhpInt().toULong().toString(16)
                'X' -> argVal.toPhpInt().toULong().toString(16).uppercase()
                'o' -> argVal.toPhpInt().toULong().toString(8)
                'b' -> argVal.toPhpInt().toULong().toString(2)
                'c' -> ((argVal.toPhpInt().toInt()) and 0xFF).toChar().toString()
                else -> argVal.toPhpString(ctx)
            }

            if (formatted.length < width) {
                val padLen = width - formatted.length
                if (padLen > 1_000_000) throw PhpValueError("sprintf(): Width is too large")
                if (leftAlign) {
                    formatted += padChar.toString().repeat(padLen)
                } else if (padChar == '0' && (formatted.startsWith("-") || formatted.startsWith("+"))) {
                    formatted = formatted[0] + "0".repeat(padLen) + formatted.substring(1)
                } else {
                    formatted = padChar.toString().repeat(padLen) + formatted
                }
            }
            out.append(formatted)
            i = cursor
        }
        return out.toString()
    }

    private fun formatFixed(value: Double, decimals: Int): String {
        if (value.isNaN()) return "NAN"
        if (value == Double.POSITIVE_INFINITY) return "INF"
        if (value == Double.NEGATIVE_INFINITY) return "-INF"
        val neg = value < 0.0 || (value == 0.0 && (1.0 / value) < 0.0)
        val absVal = abs(value)
        val factor = 10.0.pow(decimals)
        val scaled = absVal * factor
        val rounded = (scaled + 0.5).toLong()
        val intPart = if (decimals == 0) rounded else rounded / factor.toLong()
        val fracPart = if (decimals == 0) 0L else rounded % factor.toLong()
        val prefix = if (neg) "-" else ""
        return if (decimals == 0) {
            "$prefix$intPart"
        } else {
            "$prefix$intPart.${fracPart.toString().padStart(decimals, '0')}"
        }
    }

    private fun formatScientific(value: Double, decimals: Int, uppercase: Boolean): String {
        if (value.isNaN()) return "NAN"
        if (value == Double.POSITIVE_INFINITY) return "INF"
        if (value == Double.NEGATIVE_INFINITY) return "-INF"
        val eChar = if (uppercase) 'E' else 'e'
        if (value == 0.0) {
            val frac = if (decimals > 0) "." + "0".repeat(decimals) else ""
            return "0$frac${eChar}+0"
        }
        val neg = value < 0.0
        var mag = abs(value)
        var exp = 0
        while (mag >= 10.0) { mag /= 10.0; exp++ }
        while (mag < 1.0) { mag *= 10.0; exp-- }
        val mantissa = formatFixed(mag, decimals)
        val expSign = if (exp >= 0) "+" else "-"
        return "${if (neg) "-" else ""}$mantissa$eChar$expSign${abs(exp)}"
    }

    private fun formatGeneralFloat(value: Double, sigDigits: Int, uppercase: Boolean): String {
        if (value.isNaN()) return "NAN"
        if (value == Double.POSITIVE_INFINITY) return "INF"
        if (value == Double.NEGATIVE_INFINITY) return "-INF"
        if (value == 0.0) return "0"
        val absVal = abs(value)
        val exp = floor(kotlin.math.log10(absVal)).toInt()
        return if (exp < -4 || exp >= sigDigits) {
            formatScientific(value, (sigDigits - 1).coerceAtLeast(0), uppercase)
        } else {
            val dec = (sigDigits - 1 - exp).coerceAtLeast(0)
            val fixed = formatFixed(value, dec)
            if (fixed.contains('.')) fixed.trimEnd('0').trimEnd('.') else fixed
        }
    }

    private fun formatNumber(num: Double, decimals: Int, decSep: String, thousandsSep: String): String {
        val fixed = formatFixed(num, decimals)
        val neg = fixed.startsWith("-")
        val body = if (neg) fixed.substring(1) else fixed
        val dotIdx = body.indexOf('.')
        val intPart = if (dotIdx >= 0) body.substring(0, dotIdx) else body
        val fracPart = if (dotIdx >= 0) body.substring(dotIdx + 1) else ""
        val grouped = buildString {
            for (idx in intPart.indices) {
                if (idx > 0 && (intPart.length - idx) % 3 == 0) append(thousandsSep)
                append(intPart[idx])
            }
        }
        val sign = if (neg) "-" else ""
        return if (decimals > 0) "$sign$grouped$decSep$fracPart" else "$sign$grouped"
    }

    private fun packBytes(ctx: PhpContext, format: String, values: List<PhpValue>): ByteArray {
        val buf = ArrayList<Byte>(values.size * 4)
        var argIdx = 0
        var i = 0
        while (i < format.length) {
            val code = format[i++]
            var repeatStar = false
            var repeatCount = 1
            if (i < format.length && format[i] == '*') {
                repeatStar = true
                i++
            } else if (i < format.length && format[i] in '0'..'9') {
                val start = i
                while (i < format.length && format[i] in '0'..'9') i++
                repeatCount = format.substring(start, i).toInt()
            }

            fun writeIntBE(v: Long, byteCount: Int) {
                for (b in byteCount - 1 downTo 0) buf.add(((v ushr (b * 8)) and 0xFFL).toByte())
            }
            fun writeIntLE(v: Long, byteCount: Int) {
                for (b in 0 until byteCount) buf.add(((v ushr (b * 8)) and 0xFFL).toByte())
            }

            when (code) {
                'a', 'A', 'Z' -> {
                    val raw = (values.getOrNull(argIdx++) ?: PhpValue.PhpString.EMPTY).toPhpBytes()
                    val padByte: Byte = if (code == 'A') ' '.code.toByte() else 0
                    val targetLen = if (repeatStar) raw.size + (if (code == 'Z') 1 else 0) else repeatCount
                    for (k in 0 until targetLen) {
                        if (code == 'Z' && k == targetLen - 1 && repeatStar) {
                            buf.add(0)
                        } else if (k < raw.size) {
                            buf.add(raw[k])
                        } else {
                            buf.add(padByte)
                        }
                    }
                }
                'h', 'H' -> {
                    val hex = (values.getOrNull(argIdx++) ?: PhpValue.PhpString.EMPTY).toPhpString(ctx)
                    val nibbles = if (repeatStar) hex.length else minOf(repeatCount, hex.length)
                    var k = 0
                    while (k < nibbles) {
                        val n1 = hexDigit(hex[k]).coerceAtLeast(0)
                        val n2 = if (k + 1 < nibbles) hexDigit(hex[k + 1]).coerceAtLeast(0) else 0
                        val byte = if (code == 'H') ((n1 shl 4) or n2) else ((n2 shl 4) or n1)
                        buf.add(byte.toByte())
                        k += 2
                    }
                }
                'x' -> repeat(if (repeatStar) 0 else repeatCount) { buf.add(0) }
                'X' -> {
                    val drop = if (repeatStar) buf.size else minOf(repeatCount, buf.size)
                    repeat(drop) { buf.removeAt(buf.lastIndex) }
                }
                '@' -> {
                    val target = if (repeatStar) buf.size else repeatCount
                    while (buf.size < target) buf.add(0)
                    while (buf.size > target) buf.removeAt(buf.lastIndex)
                }
                else -> {
                    val count = if (repeatStar) (values.size - argIdx).coerceAtLeast(0) else repeatCount
                    repeat(count) {
                        val v = values.getOrNull(argIdx++) ?: PhpValue.PhpInt(0L)
                        when (code) {
                            'c', 'C' -> buf.add((v.toPhpInt() and 0xFFL).toByte())
                            's', 'S', 'v' -> writeIntLE(v.toPhpInt(), 2)
                            'n' -> writeIntBE(v.toPhpInt(), 2)
                            'i', 'I', 'l', 'L', 'V' -> writeIntLE(v.toPhpInt(), 4)
                            'N' -> writeIntBE(v.toPhpInt(), 4)
                            'q', 'Q', 'P' -> writeIntLE(v.toPhpInt(), 8)
                            'J' -> writeIntBE(v.toPhpInt(), 8)
                            'f', 'g' -> writeIntLE(v.toPhpFloat().toFloat().toRawBits().toLong(), 4)
                            'G' -> writeIntBE(v.toPhpFloat().toFloat().toRawBits().toLong(), 4)
                            'd', 'e' -> writeIntLE(v.toPhpFloat().toRawBits(), 8)
                            'E' -> writeIntBE(v.toPhpFloat().toRawBits(), 8)
                            else -> Unit
                        }
                    }
                }
            }
        }
        return buf.toByteArray()
    }

    private fun unpackBytes(ctx: PhpContext, format: String, bytes: ByteArray, initialOffset: Int): PhpValue {
        if (initialOffset < 0 || initialOffset > bytes.size) return PhpValue.PhpBool.FALSE
        val result = PhpValue.PhpArray()
        var pos = initialOffset
        val segments = format.split('/')
        for (segment in segments) {
            if (segment.isEmpty()) continue
            val code = segment[0]
            var idx = 1
            var repeatStar = false
            var repeatCount = 1
            var hasRepeat = false
            if (idx < segment.length && segment[idx] == '*') {
                repeatStar = true
                hasRepeat = true
                idx++
            } else if (idx < segment.length && segment[idx] in '0'..'9') {
                val start = idx
                while (idx < segment.length && segment[idx] in '0'..'9') idx++
                repeatCount = segment.substring(start, idx).toInt()
                hasRepeat = true
            }
            val labelBase = if (idx < segment.length) segment.substring(idx) else ""

            fun readUnsignedLE(n: Int): Long {
                var acc = 0L
                for (b in 0 until n) acc = acc or ((bytes[pos + b].toLong() and 0xFFL) shl (b * 8))
                pos += n
                return acc
            }
            fun readUnsignedBE(n: Int): Long {
                var acc = 0L
                for (b in 0 until n) acc = (acc shl 8) or (bytes[pos + b].toLong() and 0xFFL)
                pos += n
                return acc
            }

            when (code) {
                'a', 'A', 'Z' -> {
                    val avail = bytes.size - pos
                    val take = if (repeatStar) avail else minOf(repeatCount, avail)
                    var slice = bytes.copyOfRange(pos, pos + take)
                    pos += take
                    if (code == 'A') {
                        var end = slice.size
                        while (end > 0 && (slice[end - 1].toInt() == ' '.code || slice[end - 1].toInt() == 0)) end--
                        slice = slice.copyOf(end)
                    } else if (code == 'Z') {
                        val nul = slice.indexOf(0.toByte())
                        if (nul >= 0) slice = slice.copyOf(nul)
                    }
                    val key = labelBase.ifEmpty { "1" }
                    result[key] = PhpValue.PhpString.fromBytes(slice)
                }
                'h', 'H' -> {
                    val avail = (bytes.size - pos) * 2
                    val nibbles = if (repeatStar) avail else minOf(repeatCount, avail)
                    val sb = StringBuilder(nibbles)
                    var k = 0
                    while (k < nibbles && pos < bytes.size) {
                        val b = bytes[pos++].toInt() and 0xFF
                        val hi = (b ushr 4) and 0xF
                        val lo = b and 0xF
                        if (code == 'H') {
                            sb.append(HEX_LOWER[hi])
                            if (k + 1 < nibbles) sb.append(HEX_LOWER[lo])
                        } else {
                            sb.append(HEX_LOWER[lo])
                            if (k + 1 < nibbles) sb.append(HEX_LOWER[hi])
                        }
                        k += 2
                    }
                    val key = labelBase.ifEmpty { "1" }
                    result[key] = PhpValue.PhpString.fromString(sb.toString())
                }
                'x' -> {
                    pos = if (repeatStar) bytes.size else minOf(bytes.size, pos + repeatCount)
                }
                'X' -> {
                    pos = if (repeatStar) 0 else maxOf(0, pos - repeatCount)
                }
                '@' -> {
                    pos = minOf(bytes.size, repeatCount)
                }
                else -> {
                    val unitSize = when (code) {
                        'c', 'C' -> 1
                        's', 'S', 'n', 'v' -> 2
                        'i', 'I', 'l', 'L', 'N', 'V', 'f', 'g', 'G' -> 4
                        'q', 'Q', 'J', 'P', 'd', 'e', 'E' -> 8
                        else -> 0
                    }
                    if (unitSize == 0) continue
                    val count = if (repeatStar) (bytes.size - pos) / unitSize else repeatCount
                    for (iter in 1..count) {
                        if (pos + unitSize > bytes.size) {
                            ctx.triggerError("unpack(): Type $code: not enough input values, need $unitSize values, got ${bytes.size - pos}", PhpError.E_WARNING)
                            return PhpValue.PhpBool.FALSE
                        }
                        val v: PhpValue = when (code) {
                            'c' -> PhpValue.PhpInt(bytes[pos++].toLong())
                            'C' -> PhpValue.PhpInt((bytes[pos++].toInt() and 0xFF).toLong())
                            's' -> PhpValue.PhpInt(readUnsignedLE(2).toShort().toLong())
                            'S', 'v' -> PhpValue.PhpInt(readUnsignedLE(2))
                            'n' -> PhpValue.PhpInt(readUnsignedBE(2))
                            'i', 'l' -> PhpValue.PhpInt(readUnsignedLE(4).toInt().toLong())
                            'I', 'L', 'V' -> PhpValue.PhpInt(readUnsignedLE(4))
                            'N' -> PhpValue.PhpInt(readUnsignedBE(4))
                            'q', 'Q', 'P' -> PhpValue.PhpInt(readUnsignedLE(8))
                            'J' -> PhpValue.PhpInt(readUnsignedBE(8))
                            'f', 'g' -> PhpValue.PhpFloat(Float.fromBits(readUnsignedLE(4).toInt()).toDouble())
                            'G' -> PhpValue.PhpFloat(Float.fromBits(readUnsignedBE(4).toInt()).toDouble())
                            'd', 'e' -> PhpValue.PhpFloat(Double.fromBits(readUnsignedLE(8)))
                            'E' -> PhpValue.PhpFloat(Double.fromBits(readUnsignedBE(8)))
                            else -> PhpValue.PhpNull
                        }
                        val key = when {
                            labelBase.isEmpty() -> iter.toString()
                            hasRepeat -> "$labelBase$iter"
                            else -> labelBase
                        }
                        result[key] = v
                    }
                }
            }
        }
        return result
    }

    private fun parseQueryStringToPhpArray(query: String): PhpValue.PhpArray {
        val root = PhpValue.PhpArray()
        if (query.isEmpty()) return root
        for (pair in query.split('&')) {
            if (pair.isEmpty()) continue
            val eq = pair.indexOf('=')
            val rawName = decodeFormUrl(if (eq >= 0) pair.substring(0, eq) else pair)
            val rawVal = decodeFormUrl(if (eq >= 0) pair.substring(eq + 1) else "")
            if (rawName.isEmpty()) continue

            val bracketStart = rawName.indexOf('[')
            val rawBase = if (bracketStart < 0) rawName else rawName.substring(0, bracketStart)
            val base = rawBase.replace(' ', '_').replace('.', '_')
            if (base.isEmpty()) continue

            val subKeys = if (bracketStart >= 0) {
                PARSE_STR_BRACKET_REGEX.findAll(rawName.substring(bracketStart)).map { it.groupValues[1] }.toList()
            } else {
                emptyList()
            }
            val fullPath = listOf(base) + subKeys
            setNestedQueryPath(root, fullPath, PhpValue.PhpString.fromString(rawVal))
        }
        return root
    }

    private fun setNestedQueryPath(target: PhpValue.PhpArray, path: List<String>, value: PhpValue) {
        var current = target
        for (i in 0 until path.size - 1) {
            val part = path[i]
            current = if (part.isEmpty()) {
                current.appendNestedArray()
            } else {
                current.getOrPutNestedArray(PhpValue.PhpArray.normalizeStringKey(part))
            }
        }
        val leaf = path.last()
        if (leaf.isEmpty()) current.append(value) else current[leaf] = value
    }

    private fun decodeFormUrl(raw: String): String {
        val s = raw.replace('+', ' ')
        val out = ArrayList<Byte>(s.length)
        var i = 0
        while (i < s.length) {
            if (s[i] == '%' && i + 2 < s.length) {
                val hi = hexDigit(s[i + 1])
                val lo = hexDigit(s[i + 2])
                if (hi >= 0 && lo >= 0) {
                    out.add(((hi shl 4) or lo).toByte())
                    i += 3
                    continue
                }
            }
            for (b in s[i].toString().encodeToByteArray()) out.add(b)
            i++
        }
        return out.toByteArray().decodeToString()
    }

    private fun compareVersions(v1: String, v2: String): Int {
        fun canonicalize(v: String): List<String> {
            val replaced = v.replace('_', '.').replace('-', '.').replace('+', '.')
            val tokens = mutableListOf<String>()
            val sb = StringBuilder()
            var prevType = 0 // 0=none, 1=digit, 2=alpha
            for (ch in replaced) {
                if (ch == '.') {
                    if (sb.isNotEmpty()) { tokens.add(sb.toString()); sb.clear() }
                    prevType = 0
                } else {
                    val t = if (ch in '0'..'9') 1 else 2
                    if (prevType != 0 && prevType != t && sb.isNotEmpty()) {
                        tokens.add(sb.toString())
                        sb.clear()
                    }
                    sb.append(ch)
                    prevType = t
                }
            }
            if (sb.isNotEmpty()) tokens.add(sb.toString())
            return tokens
        }

        fun specialRank(token: String): Int = when (token.lowercase()) {
            "dev" -> -6
            "alpha", "a" -> -5
            "beta", "b" -> -4
            "rc" -> -3
            "#" -> -2
            "pl", "p" -> 1
            else -> 0
        }

        val p1 = canonicalize(v1)
        val p2 = canonicalize(v2)
        val max = maxOf(p1.size, p2.size)
        for (i in 0 until max) {
            val t1 = p1.getOrNull(i) ?: "0"
            val t2 = p2.getOrNull(i) ?: "0"
            val n1 = t1.toLongOrNull()
            val n2 = t2.toLongOrNull()
            val cmp = when {
                n1 != null && n2 != null -> n1.compareTo(n2)
                n1 != null -> 0.compareTo(specialRank(t2)).let { if (it != 0) it else 1 }
                n2 != null -> specialRank(t1).compareTo(0).let { if (it != 0) it else -1 }
                else -> {
                    val r1 = specialRank(t1)
                    val r2 = specialRank(t2)
                    if (r1 != r2) r1.compareTo(r2) else t1.compareTo(t2)
                }
            }
            if (cmp != 0) return cmp.coerceIn(-1, 1)
        }
        return 0
    }

    private fun expandCharMask(mask: String): Set<Char> {
        val chars = HashSet<Char>()
        var i = 0
        while (i < mask.length) {
            if (i + 3 < mask.length && mask[i + 1] == '.' && mask[i + 2] == '.') {
                val start = mask[i].code
                val end = mask[i + 3].code
                if (start <= end) {
                    for (c in start..end) chars.add(c.toChar())
                }
                i += 4
            } else {
                chars.add(mask[i])
                i++
            }
        }
        return chars
    }

    private fun stripTagsImpl(ctx: PhpContext, html: String, allowedArg: PhpValue?): String {
        val allowed: Set<String> = when (allowedArg) {
            null, PhpValue.PhpNull -> emptySet()
            is PhpValue.PhpArray -> allowedArg.values().mapTo(HashSet()) { it.toPhpString(ctx).trim('<', '>', '/').lowercase() }
            else -> ALLOWED_TAG_REGEX.findAll(allowedArg.toPhpString(ctx)).mapTo(HashSet()) {
                it.groupValues[1].lowercase()
            }
        }
        val len = html.length
        if (len == 0) return ""
        val sb = StringBuilder(len)
        var i = 0
        while (i < len) {
            val ch = html[i]
            if (ch != '<') {
                sb.append(ch)
                i++
                continue
            }
            if (i + 1 >= len) {
                sb.append('<')
                break
            }
            val next = html[i + 1]
            // HTML comment: <!-- ... -->
            if (next == '!' && i + 3 < len && html[i + 2] == '-' && html[i + 3] == '-') {
                val close = html.indexOf("-->", i + 4)
                i = if (close >= 0) close + 3 else len
                continue
            }
            // PHP / processing instruction: <? ... ?> (quote-aware)
            if (next == '?') {
                i += 2
                var quote = '\u0000'
                while (i < len) {
                    val c = html[i]
                    if (quote != '\u0000') {
                        if (c == '\\' && i + 1 < len) {
                            i += 2
                            continue
                        }
                        if (c == quote) {
                            quote = '\u0000'
                        }
                        i++
                    } else if (c == '\'' || c == '"') {
                        quote = c
                        i++
                    } else if (c == '?' && i + 1 < len && html[i + 1] == '>') {
                        i += 2
                        break
                    } else {
                        i++
                    }
                }
                continue
            }
            // SGML declaration / DOCTYPE: <! ... >
            if (next == '!') {
                i += 2
                var quote = '\u0000'
                while (i < len) {
                    val c = html[i]
                    if (quote != '\u0000') {
                        if (c == quote) quote = '\u0000'
                    } else if (c == '\'' || c == '"') {
                        quote = c
                    } else if (c == '>') {
                        i++
                        break
                    }
                    i++
                }
                continue
            }
            // Regular / closing / self-closing HTML tag: </?name ... >
            var nameStart = i + 1
            if (next == '/') {
                nameStart++
            }
            if (nameStart >= len || !isHtmlTagNameStart(html[nameStart])) {
                sb.append('<')
                i++
                continue
            }
            var nameEnd = nameStart + 1
            while (nameEnd < len && isHtmlTagNamePart(html[nameEnd])) {
                nameEnd++
            }
            if (nameEnd < len) {
                val afterName = html[nameEnd]
                if (afterName != '>' && afterName != '/' && !afterName.isWhitespace()) {
                    sb.append('<')
                    i++
                    continue
                }
            }
            var j = nameEnd
            var quote = '\u0000'
            var closed = false
            while (j < len) {
                val c = html[j]
                if (quote != '\u0000') {
                    if (c == quote) quote = '\u0000'
                } else if (c == '\'' || c == '"') {
                    quote = c
                } else if (c == '>') {
                    j++
                    closed = true
                    break
                }
                j++
            }
            if (closed && allowed.isNotEmpty()) {
                val tagName = html.substring(nameStart, nameEnd).lowercase()
                if (tagName in allowed) {
                    sb.append(html, i, j)
                }
            }
            i = j
        }
        return sb.toString()
    }

    private fun isHtmlTagNameStart(c: Char): Boolean = c in 'a'..'z' || c in 'A'..'Z'

    private fun isHtmlTagNamePart(c: Char): Boolean =
        isHtmlTagNameStart(c) || c in '0'..'9' || c == '-' || c == ':'

    private fun naturalCompare(a: String, b: String, caseInsensitive: Boolean): Int {
        var ia = 0
        var ib = 0
        while (ia < a.length && ib < b.length) {
            val ca = a[ia]
            val cb = b[ib]
            if (ca in '0'..'9' && cb in '0'..'9') {
                val sa = ia
                while (ia < a.length && a[ia] in '0'..'9') ia++
                val sb = ib
                while (ib < b.length && b[ib] in '0'..'9') ib++
                val numA = a.substring(sa, ia).trimStart('0').ifEmpty { "0" }
                val numB = b.substring(sb, ib).trimStart('0').ifEmpty { "0" }
                val cmp = if (numA.length != numB.length) numA.length.compareTo(numB.length) else numA.compareTo(numB)
                if (cmp != 0) return cmp
                // Tie-break by original digit length (leading zeros)
                val lenCmp = (ia - sa).compareTo(ib - sb)
                if (lenCmp != 0) return lenCmp
            } else {
                val x = if (caseInsensitive) ca.lowercaseChar() else ca
                val y = if (caseInsensitive) cb.lowercaseChar() else cb
                if (x != y) return x.compareTo(y)
                ia++
                ib++
            }
        }
        return (a.length - ia).compareTo(b.length - ib)
    }

    private fun stripSlashesImpl(s: String): String {
        val sb = StringBuilder(s.length)
        var i = 0
        while (i < s.length) {
            if (s[i] == '\\' && i + 1 < s.length) {
                val next = s[i + 1]
                when (next) {
                    '0' -> sb.append('\u0000')
                    else -> sb.append(next)
                }
                i += 2
            } else {
                sb.append(s[i])
                i++
            }
        }
        return sb.toString()
    }

    private fun stripCSlashesImpl(s: String): String {
        val sb = StringBuilder(s.length)
        var i = 0
        while (i < s.length) {
            if (s[i] == '\\' && i + 1 < s.length) {
                when (val next = s[i + 1]) {
                    'n' -> { sb.append('\n'); i += 2 }
                    'r' -> { sb.append('\r'); i += 2 }
                    't' -> { sb.append('\t'); i += 2 }
                    'a' -> { sb.append('\u0007'); i += 2 }
                    'b' -> { sb.append('\b'); i += 2 }
                    'f' -> { sb.append('\u000C'); i += 2 }
                    'v' -> { sb.append('\u000B'); i += 2 }
                    'x' -> {
                        if (i + 3 < s.length) {
                            val hi = hexDigit(s[i + 2])
                            val lo = hexDigit(s[i + 3])
                            if (hi >= 0 && lo >= 0) {
                                sb.append(((hi shl 4) or lo).toChar())
                                i += 4
                                continue
                            }
                        }
                        sb.append('x'); i += 2
                    }
                    in '0'..'7' -> {
                        var oct = 0
                        var k = i + 1
                        while (k < s.length && k < i + 4 && s[k] in '0'..'7') {
                            oct = oct * 8 + (s[k].code - '0'.code)
                            k++
                        }
                        sb.append((oct and 0xFF).toChar())
                        i = k
                    }
                    else -> { sb.append(next); i += 2 }
                }
            } else {
                sb.append(s[i])
                i++
            }
        }
        return sb.toString()
    }

    private fun htmlSpecialCharsImpl(s: String, flags: Int, doubleEncode: Boolean): String {
        val encodeDouble = (flags and 2) != 0 || (flags and 1) != 0
        val encodeSingle = (flags and 1) != 0
        val input = if (doubleEncode) s else s
        val sb = StringBuilder(input.length)
        var i = 0
        while (i < input.length) {
            val ch = input[i]
            if (!doubleEncode && ch == '&') {
                val semi = input.indexOf(';', i + 1)
                if (semi > i + 1 && semi - i <= 10) {
                    sb.append('&')
                    i++
                    continue
                }
            }
            when (ch) {
                '&' -> sb.append("&amp;")
                '<' -> sb.append("&lt;")
                '>' -> sb.append("&gt;")
                '"' -> if (encodeDouble) sb.append("&quot;") else sb.append('"')
                '\'' -> if (encodeSingle) sb.append("&#039;") else sb.append('\'')
                else -> sb.append(ch)
            }
            i++
        }
        return sb.toString()
    }

    private fun htmlSpecialCharsDecodeImpl(s: String, flags: Int): String {
        var out = s
            .replace("&lt;", "<")
            .replace("&gt;", ">")
            .replace("&amp;", "&")
        if ((flags and 2) != 0 || (flags and 1) != 0) {
            out = out.replace("&quot;", "\"")
        }
        if ((flags and 1) != 0) {
            out = out.replace("&#039;", "'").replace("&#39;", "'").replace("&apos;", "'")
        }
        return out
    }

    private fun wordWrapImpl(str: String, width: Int, breakStr: String, cutLong: Boolean): String {
        if (width <= 0) return str
        val lines = str.split('\n')
        return lines.joinToString("\n") { line ->
            val sb = StringBuilder()
            var col = 0
            for (word in line.split(' ')) {
                if (col > 0) {
                    if (col + 1 + word.length > width) {
                        sb.append(breakStr)
                        col = 0
                    } else {
                        sb.append(' ')
                        col++
                    }
                }
                if (cutLong && word.length > width) {
                    var pos = 0
                    while (pos < word.length) {
                        val space = width - col
                        val take = minOf(space, word.length - pos)
                        sb.append(word, pos, pos + take)
                        pos += take
                        col += take
                        if (pos < word.length) {
                            sb.append(breakStr)
                            col = 0
                        }
                    }
                } else {
                    sb.append(word)
                    col += word.length
                }
            }
            sb.toString()
        }
    }

    private fun strSpnImpl(ctx: PhpContext, args: List<com.nexustools.kphp.runtime.PhpReference>, complement: Boolean): Int {
        val str = (args.getOrNull(0)?.get() ?: PhpValue.PhpNull).toPhpString(ctx)
        val mask = (args.getOrNull(1)?.get() ?: PhpValue.PhpNull).toPhpString(ctx)
        var offset = args.getOrNull(2)?.get()?.toPhpInt()?.toInt() ?: 0
        if (offset < 0) offset = maxOf(0, str.length + offset)
        if (offset >= str.length) return 0
        val lengthArg = args.getOrNull(3)?.get()
        val end = if (lengthArg == null || lengthArg is PhpValue.PhpNull) {
            str.length
        } else {
            val l = lengthArg.toPhpInt().toInt()
            if (l < 0) maxOf(offset, str.length + l) else minOf(str.length, offset + l)
        }
        val maskSet = mask.toHashSet()
        var count = 0
        for (i in offset until end) {
            val inMask = str[i] in maskSet
            if (if (complement) !inMask else inMask) count++ else break
        }
        return count
    }

    private fun decodeBase64(input: String, strict: Boolean): ByteArray? {
        val clean = buildString(input.length) {
            for (ch in input) {
                if (ch.isWhitespace()) {
                    if (strict) return null
                } else {
                    append(ch)
                }
            }
        }
        if (clean.isEmpty()) return ByteArray(0)
        if (strict && clean.length % 4 != 0) return null
        val out = ArrayList<Byte>((clean.length * 3) / 4)
        var i = 0
        while (i < clean.length) {
            val c0 = base64Val(clean[i])
            val c1 = if (i + 1 < clean.length) base64Val(clean[i + 1]) else -1
            val c2Char = clean.getOrNull(i + 2) ?: '='
            val c3Char = clean.getOrNull(i + 3) ?: '='
            if (c0 < 0 || c1 < 0) return null
            val c2 = if (c2Char == '=') -2 else base64Val(c2Char)
            val c3 = if (c3Char == '=') -2 else base64Val(c3Char)
            if (c2 == -1 || c3 == -1) return null
            out.add(((c0 shl 2) or (c1 ushr 4)).toByte())
            if (c2 >= 0) {
                out.add((((c1 and 0xF) shl 4) or (c2 ushr 2)).toByte())
                if (c3 >= 0) {
                    out.add((((c2 and 0x3) shl 6) or c3).toByte())
                }
            }
            i += 4
        }
        return out.toByteArray()
    }

    private fun base64Val(ch: Char): Int = when (ch) {
        in 'A'..'Z' -> ch.code - 'A'.code
        in 'a'..'z' -> ch.code - 'a'.code + 26
        in '0'..'9' -> ch.code - '0'.code + 52
        '+' -> 62
        '/' -> 63
        else -> -1
    }

    private fun compareByteArrays(a: ByteArray, b: ByteArray): Int {
        val min = minOf(a.size, b.size)
        for (i in 0 until min) {
            val cmp = (a[i].toInt() and 0xFF).compareTo(b[i].toInt() and 0xFF)
            if (cmp != 0) return cmp
        }
        return a.size.compareTo(b.size)
    }

    private fun hexDigit(ch: Char): Int = when (ch) {
        in '0'..'9' -> ch.code - '0'.code
        in 'a'..'f' -> ch.code - 'a'.code + 10
        in 'A'..'F' -> ch.code - 'A'.code + 10
        else -> -1
    }

    private const val HEX_LOWER = "0123456789abcdef"
}

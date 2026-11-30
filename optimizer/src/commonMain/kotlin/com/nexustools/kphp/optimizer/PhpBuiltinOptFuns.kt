package com.nexustools.kphp.optimizer

import com.nexustools.kphp.optimizer.PhpCompileTimeValue.*
import kotlin.math.abs
import kotlin.math.ceil
import kotlin.math.floor
import kotlin.math.pow
import kotlin.math.round
import kotlin.math.sqrt

/**
 * Standard PHP compile-time optimization hooks (`PhpAstOptFun`).
 * Contains strictly standard PHP functions and zero framework-specific fast-paths.
 */
object PhpBuiltinOptFuns {
    private const val ENT_NOQUOTES = 0
    private const val ENT_COMPAT = 2
    private const val ENT_QUOTES = 3

    private const val PHP_ROUND_HALF_UP = 1L
    private const val PHP_ROUND_HALF_DOWN = 2L
    private const val PHP_ROUND_HALF_EVEN = 3L
    private const val PHP_ROUND_HALF_ODD = 4L

    private const val STR_PAD_LEFT = 0L
    private const val STR_PAD_RIGHT = 1L
    private const val STR_PAD_BOTH = 2L

    private const val PATHINFO_DIRNAME = 1L
    private const val PATHINFO_BASENAME = 2L
    private const val PATHINFO_EXTENSION = 4L
    private const val PATHINFO_FILENAME = 8L
    private const val PATHINFO_ALL = 15L

    private const val BASE64_ALPHABET = "ABCDEFGHIJKLMNOPQRSTUVWXYZabcdefghijklmnopqrstuvwxyz0123456789+/"
    private const val HEX_LOWER = "0123456789abcdef"
    private const val HEX_UPPER = "0123456789ABCDEF"

    fun defaultOptFuns(): Map<String, PhpAstOptFun> = mapOf(
        // ---- Introspection & Environment ----
        "defined" to PhpAstOptFun { ctx, args ->
            if (args.size != 1) return@PhpAstOptFun PhpOptResult.Leave
            val name = (args[0] as? StrVal)?.value ?: return@PhpAstOptFun PhpOptResult.Leave
            when (val res = ctx.isDefined(name)) {
                true -> PhpOptResult.Value(BoolVal(true))
                false -> PhpOptResult.Value(BoolVal(false))
                null -> PhpOptResult.Leave
            }
        },
        "extension_loaded" to PhpAstOptFun { ctx, args ->
            if (args.size != 1) return@PhpAstOptFun PhpOptResult.Leave
            val name = (args[0] as? StrVal)?.value ?: return@PhpAstOptFun PhpOptResult.Leave
            PhpOptResult.Value(BoolVal(ctx.isExtensionLoaded(name)))
        },
        "class_exists" to PhpAstOptFun { ctx, args ->
            if (args.isEmpty() || args.size > 2) return@PhpAstOptFun PhpOptResult.Leave
            val name = (args[0] as? StrVal)?.value ?: return@PhpAstOptFun PhpOptResult.Leave
            when (val res = ctx.isClassDefined(name)) {
                true -> PhpOptResult.Value(BoolVal(true))
                false -> PhpOptResult.Value(BoolVal(false))
                null -> PhpOptResult.Leave
            }
        },
        "interface_exists" to PhpAstOptFun { ctx, args ->
            if (args.isEmpty() || args.size > 2) return@PhpAstOptFun PhpOptResult.Leave
            val name = (args[0] as? StrVal)?.value ?: return@PhpAstOptFun PhpOptResult.Leave
            when (val res = ctx.isInterfaceDefined(name)) {
                true -> PhpOptResult.Value(BoolVal(true))
                false -> PhpOptResult.Value(BoolVal(false))
                null -> PhpOptResult.Leave
            }
        },
        "trait_exists" to PhpAstOptFun { ctx, args ->
            if (args.isEmpty() || args.size > 2) return@PhpAstOptFun PhpOptResult.Leave
            val name = (args[0] as? StrVal)?.value ?: return@PhpAstOptFun PhpOptResult.Leave
            when (val res = ctx.isTraitDefined(name)) {
                true -> PhpOptResult.Value(BoolVal(true))
                false -> PhpOptResult.Value(BoolVal(false))
                null -> PhpOptResult.Leave
            }
        },
        "enum_exists" to PhpAstOptFun { ctx, args ->
            if (args.isEmpty() || args.size > 2) return@PhpAstOptFun PhpOptResult.Leave
            val name = (args[0] as? StrVal)?.value ?: return@PhpAstOptFun PhpOptResult.Leave
            when (val res = ctx.isEnumDefined(name)) {
                true -> PhpOptResult.Value(BoolVal(true))
                false -> PhpOptResult.Value(BoolVal(false))
                null -> PhpOptResult.Leave
            }
        },
        "function_exists" to PhpAstOptFun { ctx, args ->
            if (args.size != 1) return@PhpAstOptFun PhpOptResult.Leave
            val name = (args[0] as? StrVal)?.value ?: return@PhpAstOptFun PhpOptResult.Leave
            when (val res = ctx.isFunctionDefined(name)) {
                true -> PhpOptResult.Value(BoolVal(true))
                false -> PhpOptResult.Value(BoolVal(false))
                null -> PhpOptResult.Leave
            }
        },
        "phpversion" to PhpAstOptFun { ctx, args ->
            if (args.isEmpty() || (args.size == 1 && args[0] is NullVal)) {
                PhpOptResult.Value(StrVal(ctx.config.phpVersion))
            } else {
                PhpOptResult.Leave
            }
        },
        "version_compare" to PhpAstOptFun { _, args ->
            if (args.size !in 2..3) return@PhpAstOptFun PhpOptResult.Leave
            val v1 = (args[0] as? StrVal)?.value ?: return@PhpAstOptFun PhpOptResult.Leave
            val v2 = (args[1] as? StrVal)?.value ?: return@PhpAstOptFun PhpOptResult.Leave
            val cmp = phpVersionCompare(v1, v2)
            if (args.size == 2) {
                PhpOptResult.Value(IntVal(cmp.toLong()))
            } else {
                val op = (args[2] as? StrVal)?.value ?: return@PhpAstOptFun PhpOptResult.Leave
                val res = when (op) {
                    "<", "lt" -> cmp < 0
                    "<=", "le" -> cmp <= 0
                    ">", "gt" -> cmp > 0
                    ">=", "ge" -> cmp >= 0
                    "==", "=", "eq" -> cmp == 0
                    "!=", "<>", "ne" -> cmp != 0
                    else -> return@PhpAstOptFun PhpOptResult.Leave
                }
                PhpOptResult.Value(BoolVal(res))
            }
        },

        // ---- Strings ----
        "strlen" to PhpAstOptFun { _, args ->
            if (args.size != 1) return@PhpAstOptFun PhpOptResult.Leave
            val s = scalarStr(args[0]) ?: return@PhpAstOptFun PhpOptResult.Leave
            PhpOptResult.Value(IntVal(s.encodeToByteArray().size.toLong()))
        },
        "strtolower" to PhpAstOptFun { _, args ->
            if (args.size != 1) return@PhpAstOptFun PhpOptResult.Leave
            val s = scalarStr(args[0]) ?: return@PhpAstOptFun PhpOptResult.Leave
            PhpOptResult.Value(StrVal(asciiLower(s)))
        },
        "strtoupper" to PhpAstOptFun { _, args ->
            if (args.size != 1) return@PhpAstOptFun PhpOptResult.Leave
            val s = scalarStr(args[0]) ?: return@PhpAstOptFun PhpOptResult.Leave
            PhpOptResult.Value(StrVal(asciiUpper(s)))
        },
        "ucfirst" to PhpAstOptFun { _, args ->
            if (args.size != 1) return@PhpAstOptFun PhpOptResult.Leave
            val s = scalarStr(args[0]) ?: return@PhpAstOptFun PhpOptResult.Leave
            if (s.isEmpty()) return@PhpAstOptFun PhpOptResult.Value(StrVal(""))
            val first = s[0]
            val res = if (first in 'a'..'z') ((first.code - 32).toChar() + s.substring(1)) else s
            PhpOptResult.Value(StrVal(res))
        },
        "lcfirst" to PhpAstOptFun { _, args ->
            if (args.size != 1) return@PhpAstOptFun PhpOptResult.Leave
            val s = scalarStr(args[0]) ?: return@PhpAstOptFun PhpOptResult.Leave
            if (s.isEmpty()) return@PhpAstOptFun PhpOptResult.Value(StrVal(""))
            val first = s[0]
            val res = if (first in 'A'..'Z') ((first.code + 32).toChar() + s.substring(1)) else s
            PhpOptResult.Value(StrVal(res))
        },
        "trim" to PhpAstOptFun { _, args -> foldTrim(args, trimLeft = true, trimRight = true) },
        "ltrim" to PhpAstOptFun { _, args -> foldTrim(args, trimLeft = true, trimRight = false) },
        "rtrim" to PhpAstOptFun { _, args -> foldTrim(args, trimLeft = false, trimRight = true) },
        "substr" to PhpAstOptFun { _, args ->
            if (args.size !in 2..3) return@PhpAstOptFun PhpOptResult.Leave
            val s = scalarStr(args[0]) ?: return@PhpAstOptFun PhpOptResult.Leave
            val offsetArg = (args[1] as? IntVal)?.value ?: return@PhpAstOptFun PhpOptResult.Leave
            val lenArg = if (args.size == 3) {
                when (val a2 = args[2]) {
                    is IntVal -> a2.value
                    NullVal -> null
                    else -> return@PhpAstOptFun PhpOptResult.Leave
                }
            } else {
                null
            }
            PhpOptResult.Value(StrVal(phpSubstr(s, offsetArg.toInt(), lenArg?.toInt())))
        },
        "strpos" to PhpAstOptFun { _, args -> foldStrPos(args, ignoreCase = false, reverse = false) },
        "stripos" to PhpAstOptFun { _, args -> foldStrPos(args, ignoreCase = true, reverse = false) },
        "strrpos" to PhpAstOptFun { _, args -> foldStrPos(args, ignoreCase = false, reverse = true) },
        "str_starts_with" to PhpAstOptFun { _, args ->
            if (args.size != 2) return@PhpAstOptFun PhpOptResult.Leave
            val hay = scalarStr(args[0]) ?: return@PhpAstOptFun PhpOptResult.Leave
            val needle = scalarStr(args[1]) ?: return@PhpAstOptFun PhpOptResult.Leave
            PhpOptResult.Value(BoolVal(hay.startsWith(needle)))
        },
        "str_ends_with" to PhpAstOptFun { _, args ->
            if (args.size != 2) return@PhpAstOptFun PhpOptResult.Leave
            val hay = scalarStr(args[0]) ?: return@PhpAstOptFun PhpOptResult.Leave
            val needle = scalarStr(args[1]) ?: return@PhpAstOptFun PhpOptResult.Leave
            PhpOptResult.Value(BoolVal(hay.endsWith(needle)))
        },
        "str_contains" to PhpAstOptFun { _, args ->
            if (args.size != 2) return@PhpAstOptFun PhpOptResult.Leave
            val hay = scalarStr(args[0]) ?: return@PhpAstOptFun PhpOptResult.Leave
            val needle = scalarStr(args[1]) ?: return@PhpAstOptFun PhpOptResult.Leave
            PhpOptResult.Value(BoolVal(hay.contains(needle)))
        },
        "str_replace" to PhpAstOptFun { _, args ->
            if (args.size != 3) return@PhpAstOptFun PhpOptResult.Leave
            val subject = scalarStr(args[2]) ?: return@PhpAstOptFun PhpOptResult.Leave
            val res = foldStrReplace(args[0], args[1], subject) ?: return@PhpAstOptFun PhpOptResult.Leave
            PhpOptResult.Value(StrVal(res))
        },
        "str_repeat" to PhpAstOptFun { _, args ->
            if (args.size != 2) return@PhpAstOptFun PhpOptResult.Leave
            val str = scalarStr(args[0]) ?: return@PhpAstOptFun PhpOptResult.Leave
            val times = (args[1] as? IntVal)?.value ?: return@PhpAstOptFun PhpOptResult.Leave
            if (times < 0L || times > 100_000L || str.length.toLong() * times > 1_000_000L) {
                return@PhpAstOptFun PhpOptResult.Leave
            }
            PhpOptResult.Value(StrVal(str.repeat(times.toInt())))
        },
        "str_pad" to PhpAstOptFun { _, args ->
            if (args.size !in 2..4) return@PhpAstOptFun PhpOptResult.Leave
            val input = scalarStr(args[0]) ?: return@PhpAstOptFun PhpOptResult.Leave
            val targetLen = (args[1] as? IntVal)?.value ?: return@PhpAstOptFun PhpOptResult.Leave
            if (targetLen < 0L || targetLen > 1_000_000L) return@PhpAstOptFun PhpOptResult.Leave
            val padStr = if (args.size >= 3) (scalarStr(args[2]) ?: return@PhpAstOptFun PhpOptResult.Leave) else " "
            if (padStr.isEmpty()) return@PhpAstOptFun PhpOptResult.Leave
            val padType = if (args.size == 4) ((args[3] as? IntVal)?.value ?: return@PhpAstOptFun PhpOptResult.Leave) else STR_PAD_RIGHT
            if (padType != STR_PAD_LEFT && padType != STR_PAD_RIGHT && padType != STR_PAD_BOTH) {
                return@PhpAstOptFun PhpOptResult.Leave
            }
            PhpOptResult.Value(StrVal(phpStrPad(input, targetLen.toInt(), padStr, padType)))
        },
        "strrev" to PhpAstOptFun { _, args ->
            if (args.size != 1) return@PhpAstOptFun PhpOptResult.Leave
            val s = scalarStr(args[0]) ?: return@PhpAstOptFun PhpOptResult.Leave
            PhpOptResult.Value(StrVal(s.reversed()))
        },
        "implode" to PhpAstOptFun { _, args -> foldImplode(args) },
        "join" to PhpAstOptFun { _, args -> foldImplode(args) },
        "explode" to PhpAstOptFun { _, args ->
            if (args.size !in 2..3) return@PhpAstOptFun PhpOptResult.Leave
            val delim = scalarStr(args[0]) ?: return@PhpAstOptFun PhpOptResult.Leave
            if (delim.isEmpty()) return@PhpAstOptFun PhpOptResult.Leave
            val subject = scalarStr(args[1]) ?: return@PhpAstOptFun PhpOptResult.Leave
            val limit = if (args.size == 3) ((args[2] as? IntVal)?.value ?: return@PhpAstOptFun PhpOptResult.Leave) else Long.MAX_VALUE
            val parts = phpExplode(delim, subject, limit)
            val entries = LinkedHashMap<ArrayKey, PhpCompileTimeValue>(parts.size)
            for ((idx, p) in parts.withIndex()) {
                entries[IntKey(idx.toLong())] = StrVal(p)
            }
            PhpOptResult.Value(ArrayVal(entries))
        },
        "sprintf" to PhpAstOptFun { _, args ->
            if (args.isEmpty()) return@PhpAstOptFun PhpOptResult.Leave
            val fmt = (args[0] as? StrVal)?.value ?: return@PhpAstOptFun PhpOptResult.Leave
            val formatted = phpSprintf(fmt, args.drop(1)) ?: return@PhpAstOptFun PhpOptResult.Leave
            PhpOptResult.Value(StrVal(formatted))
        },
        "ord" to PhpAstOptFun { _, args ->
            if (args.size != 1) return@PhpAstOptFun PhpOptResult.Leave
            val s = scalarStr(args[0]) ?: return@PhpAstOptFun PhpOptResult.Leave
            val bytes = s.encodeToByteArray()
            val v = if (bytes.isEmpty()) 0L else (bytes[0].toInt() and 0xFF).toLong()
            PhpOptResult.Value(IntVal(v))
        },
        "chr" to PhpAstOptFun { _, args ->
            if (args.size != 1) return@PhpAstOptFun PhpOptResult.Leave
            val code = (args[0] as? IntVal)?.value ?: return@PhpAstOptFun PhpOptResult.Leave
            val b = (code.toInt() and 0xFF)
            if (b > 0x7F) return@PhpAstOptFun PhpOptResult.Leave
            PhpOptResult.Value(StrVal(b.toChar().toString()))
        },
        "bin2hex" to PhpAstOptFun { _, args ->
            if (args.size != 1) return@PhpAstOptFun PhpOptResult.Leave
            val s = scalarStr(args[0]) ?: return@PhpAstOptFun PhpOptResult.Leave
            PhpOptResult.Value(StrVal(PhpCompileTimeCrypto.toHex(s.encodeToByteArray())))
        },
        "hex2bin" to PhpAstOptFun { _, args ->
            if (args.size != 1) return@PhpAstOptFun PhpOptResult.Leave
            val hex = scalarStr(args[0]) ?: return@PhpAstOptFun PhpOptResult.Leave
            if (hex.length % 2 != 0) return@PhpAstOptFun PhpOptResult.Value(BoolVal(false))
            val out = ByteArray(hex.length / 2)
            for (i in out.indices) {
                val hi = hexDigit(hex[i * 2])
                val lo = hexDigit(hex[i * 2 + 1])
                if (hi < 0 || lo < 0) return@PhpAstOptFun PhpOptResult.Value(BoolVal(false))
                out[i] = ((hi shl 4) or lo).toByte()
            }
            if (!PhpCompileTimePack.isLosslessUtf8(out)) return@PhpAstOptFun PhpOptResult.Leave
            PhpOptResult.Value(StrVal(out.decodeToString()))
        },
        "substr_count" to PhpAstOptFun { _, args ->
            if (args.size !in 2..4) return@PhpAstOptFun PhpOptResult.Leave
            val hay = scalarStr(args[0]) ?: return@PhpAstOptFun PhpOptResult.Leave
            val needle = scalarStr(args[1]) ?: return@PhpAstOptFun PhpOptResult.Leave
            if (needle.isEmpty()) return@PhpAstOptFun PhpOptResult.Leave
            val rawOff = if (args.size >= 3) ((args[2] as? IntVal)?.value?.toInt() ?: return@PhpAstOptFun PhpOptResult.Leave) else 0
            val off = if (rawOff < 0) hay.length + rawOff else rawOff
            if (off < 0 || off > hay.length) return@PhpAstOptFun PhpOptResult.Leave
            val end = if (args.size == 4 && args[3] !is NullVal) {
                val rawLen = (args[3] as? IntVal)?.value?.toInt() ?: return@PhpAstOptFun PhpOptResult.Leave
                val computed = if (rawLen < 0) hay.length + rawLen else off + rawLen
                if (computed < off || computed > hay.length) return@PhpAstOptFun PhpOptResult.Leave
                computed
            } else {
                hay.length
            }
            val sub = hay.substring(off, end)
            var count = 0L
            var idx = 0
            while (true) {
                val found = sub.indexOf(needle, idx)
                if (found < 0) break
                count++
                idx = found + needle.length
            }
            PhpOptResult.Value(IntVal(count))
        },

        // ---- Encoding / Hash / JSON / Pack ----
        "base64_encode" to PhpAstOptFun { _, args ->
            if (args.size != 1) return@PhpAstOptFun PhpOptResult.Leave
            val s = scalarStr(args[0]) ?: return@PhpAstOptFun PhpOptResult.Leave
            PhpOptResult.Value(StrVal(base64Encode(s.encodeToByteArray())))
        },
        "base64_decode" to PhpAstOptFun { _, args ->
            if (args.size !in 1..2) return@PhpAstOptFun PhpOptResult.Leave
            val s = scalarStr(args[0]) ?: return@PhpAstOptFun PhpOptResult.Leave
            val strict = if (args.size == 2) args[1].isTruthy() else false
            val decoded = base64Decode(s, strict) ?: return@PhpAstOptFun PhpOptResult.Value(BoolVal(false))
            if (!PhpCompileTimePack.isLosslessUtf8(decoded)) return@PhpAstOptFun PhpOptResult.Leave
            PhpOptResult.Value(StrVal(decoded.decodeToString()))
        },
        "urlencode" to PhpAstOptFun { _, args ->
            if (args.size != 1) return@PhpAstOptFun PhpOptResult.Leave
            val s = scalarStr(args[0]) ?: return@PhpAstOptFun PhpOptResult.Leave
            PhpOptResult.Value(StrVal(urlEncode(s, spaceAsPlus = true)))
        },
        "rawurlencode" to PhpAstOptFun { _, args ->
            if (args.size != 1) return@PhpAstOptFun PhpOptResult.Leave
            val s = scalarStr(args[0]) ?: return@PhpAstOptFun PhpOptResult.Leave
            PhpOptResult.Value(StrVal(urlEncode(s, spaceAsPlus = false)))
        },
        "urldecode" to PhpAstOptFun { _, args ->
            if (args.size != 1) return@PhpAstOptFun PhpOptResult.Leave
            val s = scalarStr(args[0]) ?: return@PhpAstOptFun PhpOptResult.Leave
            val decoded = urlDecode(s, plusAsSpace = true) ?: return@PhpAstOptFun PhpOptResult.Leave
            PhpOptResult.Value(StrVal(decoded))
        },
        "rawurldecode" to PhpAstOptFun { _, args ->
            if (args.size != 1) return@PhpAstOptFun PhpOptResult.Leave
            val s = scalarStr(args[0]) ?: return@PhpAstOptFun PhpOptResult.Leave
            val decoded = urlDecode(s, plusAsSpace = false) ?: return@PhpAstOptFun PhpOptResult.Leave
            PhpOptResult.Value(StrVal(decoded))
        },
        "htmlspecialchars" to PhpAstOptFun { _, args -> foldHtmlEscape(args) },
        "htmlentities" to PhpAstOptFun { _, args -> foldHtmlEscape(args) },
        "md5" to PhpAstOptFun { _, args ->
            if (args.size !in 1..2) return@PhpAstOptFun PhpOptResult.Leave
            val s = scalarStr(args[0]) ?: return@PhpAstOptFun PhpOptResult.Leave
            val rawOutput = if (args.size == 2) args[1].isTruthy() else false
            val digest = PhpCompileTimeCrypto.md5Bytes(s.encodeToByteArray())
            if (rawOutput) return@PhpAstOptFun PhpOptResult.Leave
            PhpOptResult.Value(StrVal(PhpCompileTimeCrypto.toHex(digest)))
        },
        "sha1" to PhpAstOptFun { _, args ->
            if (args.size !in 1..2) return@PhpAstOptFun PhpOptResult.Leave
            val s = scalarStr(args[0]) ?: return@PhpAstOptFun PhpOptResult.Leave
            val rawOutput = if (args.size == 2) args[1].isTruthy() else false
            val digest = PhpCompileTimeCrypto.sha1Bytes(s.encodeToByteArray())
            if (rawOutput) return@PhpAstOptFun PhpOptResult.Leave
            PhpOptResult.Value(StrVal(PhpCompileTimeCrypto.toHex(digest)))
        },
        "crc32" to PhpAstOptFun { _, args ->
            if (args.size != 1) return@PhpAstOptFun PhpOptResult.Leave
            val s = scalarStr(args[0]) ?: return@PhpAstOptFun PhpOptResult.Leave
            PhpOptResult.Value(IntVal(PhpCompileTimeCrypto.crc32(s.encodeToByteArray())))
        },
        "hash" to PhpAstOptFun { _, args ->
            if (args.size !in 2..3) return@PhpAstOptFun PhpOptResult.Leave
            val algo = (args[0] as? StrVal)?.value ?: return@PhpAstOptFun PhpOptResult.Leave
            val data = scalarStr(args[1]) ?: return@PhpAstOptFun PhpOptResult.Leave
            val binary = if (args.size == 3) args[2].isTruthy() else false
            if (binary) return@PhpAstOptFun PhpOptResult.Leave
            val digest = PhpCompileTimeCrypto.hashBytes(algo, data.encodeToByteArray())
                ?: return@PhpAstOptFun PhpOptResult.Leave
            PhpOptResult.Value(StrVal(PhpCompileTimeCrypto.toHex(digest)))
        },
        "hash_hmac" to PhpAstOptFun { _, args ->
            if (args.size !in 3..4) return@PhpAstOptFun PhpOptResult.Leave
            val algo = (args[0] as? StrVal)?.value ?: return@PhpAstOptFun PhpOptResult.Leave
            val data = scalarStr(args[1]) ?: return@PhpAstOptFun PhpOptResult.Leave
            val key = scalarStr(args[2]) ?: return@PhpAstOptFun PhpOptResult.Leave
            val binary = if (args.size == 4) args[3].isTruthy() else false
            if (binary) return@PhpAstOptFun PhpOptResult.Leave
            val digest = PhpCompileTimeCrypto.hmacBytes(algo, data.encodeToByteArray(), key.encodeToByteArray())
                ?: return@PhpAstOptFun PhpOptResult.Leave
            PhpOptResult.Value(StrVal(PhpCompileTimeCrypto.toHex(digest)))
        },
        "json_encode" to PhpAstOptFun { _, args ->
            if (args.size !in 1..3) return@PhpAstOptFun PhpOptResult.Leave
            val flags = if (args.size >= 2) ((args[1] as? IntVal)?.value?.toInt() ?: return@PhpAstOptFun PhpOptResult.Leave) else 0
            val depth = if (args.size == 3) ((args[2] as? IntVal)?.value?.toInt() ?: return@PhpAstOptFun PhpOptResult.Leave) else 512
            val encoded = PhpCompileTimeJson.encode(args[0], flags, depth) ?: return@PhpAstOptFun PhpOptResult.Leave
            PhpOptResult.Value(StrVal(encoded))
        },
        "json_decode" to PhpAstOptFun { _, args ->
            if (args.size !in 1..4) return@PhpAstOptFun PhpOptResult.Leave
            val raw = (args[0] as? StrVal)?.value ?: return@PhpAstOptFun PhpOptResult.Leave
            val assoc = if (args.size >= 2) {
                when (val a1 = args[1]) {
                    is BoolVal -> a1.value
                    NullVal -> false
                    else -> a1.isTruthy()
                }
            } else false
            val depth = if (args.size >= 3) ((args[2] as? IntVal)?.value?.toInt() ?: return@PhpAstOptFun PhpOptResult.Leave) else 512
            val decoded = PhpCompileTimeJson.decodeAssociative(raw, depth) ?: return@PhpAstOptFun PhpOptResult.Leave
            if (!assoc && containsJsonObjectLike(decoded)) return@PhpAstOptFun PhpOptResult.Leave
            PhpOptResult.Value(decoded)
        },
        "http_build_query" to PhpAstOptFun { _, args ->
            if (args.size !in 1..4) return@PhpAstOptFun PhpOptResult.Leave
            val arr = args[0] as? ArrayVal ?: return@PhpAstOptFun PhpOptResult.Leave
            val numPrefix = if (args.size >= 2 && args[1] !is NullVal) {
                scalarStr(args[1]) ?: return@PhpAstOptFun PhpOptResult.Leave
            } else ""
            val sep = if (args.size >= 3 && args[2] !is NullVal) {
                scalarStr(args[2]) ?: return@PhpAstOptFun PhpOptResult.Leave
            } else "&"
            val encType = if (args.size == 4) {
                (args[3] as? IntVal)?.value ?: return@PhpAstOptFun PhpOptResult.Leave
            } else 1L
            val spaceAsPlus = encType != 2L
            val pairs = mutableListOf<String>()
            appendQueryPairs(arr, "", numPrefix, spaceAsPlus, pairs)
            PhpOptResult.Value(StrVal(pairs.joinToString(sep)))
        },
        "pack" to PhpAstOptFun { _, args ->
            if (args.isEmpty()) return@PhpAstOptFun PhpOptResult.Leave
            val fmt = (args[0] as? StrVal)?.value ?: return@PhpAstOptFun PhpOptResult.Leave
            val bytes = PhpCompileTimePack.pack(fmt, args.drop(1)) ?: return@PhpAstOptFun PhpOptResult.Leave
            if (!PhpCompileTimePack.isLosslessUtf8(bytes)) return@PhpAstOptFun PhpOptResult.Leave
            PhpOptResult.Value(StrVal(bytes.decodeToString()))
        },

        // ---- Math ----
        "abs" to PhpAstOptFun { _, args ->
            if (args.size != 1) return@PhpAstOptFun PhpOptResult.Leave
            val v = args[0]
            when (v) {
                is IntVal -> if (v.value == Long.MIN_VALUE) FloatVal(-(v.value.toDouble())) else IntVal(abs(v.value))
                is FloatVal -> FloatVal(abs(v.value))
                is StrVal -> {
                    val trimmed = v.value.trim()
                    if (PhpCompileTimeValue.parseNumericString(trimmed) == null) return@PhpAstOptFun PhpOptResult.Leave
                    if (!trimmed.contains('.') && !trimmed.contains('e', true)) {
                        trimmed.toLongOrNull()?.let { if (it == Long.MIN_VALUE) FloatVal(-(it.toDouble())) else IntVal(abs(it)) }
                            ?: FloatVal(abs(v.toPhpFloat()))
                    } else {
                        FloatVal(abs(v.toPhpFloat()))
                    }
                }
                is BoolVal, NullVal -> IntVal(abs(v.toPhpInt()))
                is ArrayVal -> return@PhpAstOptFun PhpOptResult.Leave
            }.let { PhpOptResult.Value(it) }
        },
        "min" to PhpAstOptFun { _, args -> foldMinMax(args, findMax = false) },
        "max" to PhpAstOptFun { _, args -> foldMinMax(args, findMax = true) },
        "floor" to PhpAstOptFun { _, args ->
            if (args.size != 1 || args[0] is ArrayVal) return@PhpAstOptFun PhpOptResult.Leave
            PhpOptResult.Value(FloatVal(floor(args[0].toPhpFloat())))
        },
        "ceil" to PhpAstOptFun { _, args ->
            if (args.size != 1 || args[0] is ArrayVal) return@PhpAstOptFun PhpOptResult.Leave
            PhpOptResult.Value(FloatVal(ceil(args[0].toPhpFloat())))
        },
        "round" to PhpAstOptFun { _, args ->
            if (args.size !in 1..3 || args[0] is ArrayVal) return@PhpAstOptFun PhpOptResult.Leave
            val num = args[0].toPhpFloat()
            val precision = if (args.size >= 2) ((args[1] as? IntVal)?.value?.toInt() ?: return@PhpAstOptFun PhpOptResult.Leave) else 0
            val mode = if (args.size == 3) ((args[2] as? IntVal)?.value ?: return@PhpAstOptFun PhpOptResult.Leave) else PHP_ROUND_HALF_UP
            val rounded = phpRound(num, precision, mode) ?: return@PhpAstOptFun PhpOptResult.Leave
            PhpOptResult.Value(FloatVal(rounded))
        },
        "pow" to PhpAstOptFun { _, args ->
            if (args.size != 2 || args[0] is ArrayVal || args[1] is ArrayVal) return@PhpAstOptFun PhpOptResult.Leave
            val base = args[0]
            val exp = args[1]
            val resD = base.toPhpFloat().pow(exp.toPhpFloat())
            val bi = asExactInt(base)
            val ei = asExactInt(exp)
            if (bi != null && ei != null && ei >= 0L && resD >= Long.MIN_VALUE.toDouble() && resD <= Long.MAX_VALUE.toDouble() && resD == resD.toLong().toDouble()) {
                PhpOptResult.Value(IntVal(resD.toLong()))
            } else {
                PhpOptResult.Value(FloatVal(resD))
            }
        },
        "sqrt" to PhpAstOptFun { _, args ->
            if (args.size != 1 || args[0] is ArrayVal) return@PhpAstOptFun PhpOptResult.Leave
            PhpOptResult.Value(FloatVal(sqrt(args[0].toPhpFloat())))
        },
        "intdiv" to PhpAstOptFun { _, args ->
            if (args.size != 2 || args[0] is ArrayVal || args[1] is ArrayVal) return@PhpAstOptFun PhpOptResult.Leave
            val a = args[0].toPhpInt()
            val b = args[1].toPhpInt()
            if (b == 0L || (a == Long.MIN_VALUE && b == -1L)) return@PhpAstOptFun PhpOptResult.Leave
            PhpOptResult.Value(IntVal(a / b))
        },
        "fmod" to PhpAstOptFun { _, args ->
            if (args.size != 2 || args[0] is ArrayVal || args[1] is ArrayVal) return@PhpAstOptFun PhpOptResult.Leave
            val a = args[0].toPhpFloat()
            val b = args[1].toPhpFloat()
            PhpOptResult.Value(FloatVal(a % b))
        },
        "bindec" to PhpAstOptFun { _, args ->
            if (args.size != 1) return@PhpAstOptFun PhpOptResult.Leave
            val s = scalarStr(args[0]) ?: return@PhpAstOptFun PhpOptResult.Leave
            val v = parseRadixLong(s, 2) ?: return@PhpAstOptFun PhpOptResult.Leave
            PhpOptResult.Value(IntVal(v))
        },
        "decbin" to PhpAstOptFun { _, args ->
            if (args.size != 1 || args[0] is ArrayVal) return@PhpAstOptFun PhpOptResult.Leave
            PhpOptResult.Value(StrVal(args[0].toPhpInt().toULong().toString(2)))
        },
        "dechex" to PhpAstOptFun { _, args ->
            if (args.size != 1 || args[0] is ArrayVal) return@PhpAstOptFun PhpOptResult.Leave
            PhpOptResult.Value(StrVal(args[0].toPhpInt().toULong().toString(16)))
        },
        "hexdec" to PhpAstOptFun { _, args ->
            if (args.size != 1) return@PhpAstOptFun PhpOptResult.Leave
            val s = scalarStr(args[0]) ?: return@PhpAstOptFun PhpOptResult.Leave
            val v = parseRadixLong(s, 16) ?: return@PhpAstOptFun PhpOptResult.Leave
            PhpOptResult.Value(IntVal(v))
        },

        // ---- Types ----
        "is_string" to PhpAstOptFun { _, args ->
            if (args.size != 1) return@PhpAstOptFun PhpOptResult.Leave
            PhpOptResult.Value(BoolVal(args[0] is StrVal))
        },
        "is_bool" to PhpAstOptFun { _, args ->
            if (args.size != 1) return@PhpAstOptFun PhpOptResult.Leave
            PhpOptResult.Value(BoolVal(args[0] is BoolVal))
        },
        "is_int" to PhpAstOptFun { _, args ->
            if (args.size != 1) return@PhpAstOptFun PhpOptResult.Leave
            PhpOptResult.Value(BoolVal(args[0] is IntVal))
        },
        "is_integer" to PhpAstOptFun { _, args ->
            if (args.size != 1) return@PhpAstOptFun PhpOptResult.Leave
            PhpOptResult.Value(BoolVal(args[0] is IntVal))
        },
        "is_long" to PhpAstOptFun { _, args ->
            if (args.size != 1) return@PhpAstOptFun PhpOptResult.Leave
            PhpOptResult.Value(BoolVal(args[0] is IntVal))
        },
        "is_float" to PhpAstOptFun { _, args ->
            if (args.size != 1) return@PhpAstOptFun PhpOptResult.Leave
            PhpOptResult.Value(BoolVal(args[0] is FloatVal))
        },
        "is_double" to PhpAstOptFun { _, args ->
            if (args.size != 1) return@PhpAstOptFun PhpOptResult.Leave
            PhpOptResult.Value(BoolVal(args[0] is FloatVal))
        },
        "is_null" to PhpAstOptFun { _, args ->
            if (args.size != 1) return@PhpAstOptFun PhpOptResult.Leave
            PhpOptResult.Value(BoolVal(args[0] is NullVal))
        },
        "is_numeric" to PhpAstOptFun { _, args ->
            if (args.size != 1) return@PhpAstOptFun PhpOptResult.Leave
            val res = when (val v = args[0]) {
                is IntVal -> true
                is FloatVal -> !v.value.isNaN()
                is StrVal -> PhpCompileTimeValue.parseNumericString(v.value) != null
                else -> false
            }
            PhpOptResult.Value(BoolVal(res))
        },
        "is_array" to PhpAstOptFun { _, args ->
            if (args.size != 1) return@PhpAstOptFun PhpOptResult.Leave
            PhpOptResult.Value(BoolVal(args[0] is ArrayVal))
        },
        "is_object" to PhpAstOptFun { _, args ->
            if (args.size != 1) return@PhpAstOptFun PhpOptResult.Leave
            PhpOptResult.Value(BoolVal(false))
        },
        "is_scalar" to PhpAstOptFun { _, args ->
            if (args.size != 1) return@PhpAstOptFun PhpOptResult.Leave
            val v = args[0]
            PhpOptResult.Value(BoolVal(v is BoolVal || v is IntVal || v is FloatVal || v is StrVal))
        },
        "intval" to PhpAstOptFun { _, args ->
            if (args.size != 1) return@PhpAstOptFun PhpOptResult.Leave
            PhpOptResult.Value(IntVal(args[0].toPhpInt()))
        },
        "floatval" to PhpAstOptFun { _, args ->
            if (args.size != 1) return@PhpAstOptFun PhpOptResult.Leave
            PhpOptResult.Value(FloatVal(args[0].toPhpFloat()))
        },
        "boolval" to PhpAstOptFun { _, args ->
            if (args.size != 1) return@PhpAstOptFun PhpOptResult.Leave
            PhpOptResult.Value(BoolVal(args[0].isTruthy()))
        },
        "strval" to PhpAstOptFun { _, args ->
            if (args.size != 1 || args[0] is ArrayVal) return@PhpAstOptFun PhpOptResult.Leave
            PhpOptResult.Value(StrVal(args[0].toPhpString()))
        },

        // ---- Arrays ----
        "count" to PhpAstOptFun { _, args -> foldCount(args) },
        "sizeof" to PhpAstOptFun { _, args -> foldCount(args) },
        "array_keys" to PhpAstOptFun { _, args ->
            if (args.size !in 1..3) return@PhpAstOptFun PhpOptResult.Leave
            val arr = args[0] as? ArrayVal ?: return@PhpAstOptFun PhpOptResult.Leave
            val hasFilter = args.size >= 2
            val filterVal = if (hasFilter) args[1] else NullVal
            val strict = if (args.size == 3) args[2].isTruthy() else false
            val out = LinkedHashMap<ArrayKey, PhpCompileTimeValue>(arr.entries.size)
            var idx = 0L
            for ((k, v) in arr.entries) {
                val matches = !hasFilter || (if (strict) v.strictEquals(filterVal) else v.looseEquals(filterVal))
                if (matches) {
                    out[IntKey(idx++)] = when (k) {
                        is IntKey -> IntVal(k.value)
                        is StrKey -> StrVal(k.value)
                    }
                }
            }
            PhpOptResult.Value(ArrayVal(out))
        },
        "array_values" to PhpAstOptFun { _, args ->
            if (args.size != 1) return@PhpAstOptFun PhpOptResult.Leave
            val arr = args[0] as? ArrayVal ?: return@PhpAstOptFun PhpOptResult.Leave
            val out = LinkedHashMap<ArrayKey, PhpCompileTimeValue>(arr.entries.size)
            var idx = 0L
            for (v in arr.entries.values) {
                out[IntKey(idx++)] = v
            }
            PhpOptResult.Value(ArrayVal(out))
        },
        "array_flip" to PhpAstOptFun { _, args ->
            if (args.size != 1) return@PhpAstOptFun PhpOptResult.Leave
            val arr = args[0] as? ArrayVal ?: return@PhpAstOptFun PhpOptResult.Leave
            val out = LinkedHashMap<ArrayKey, PhpCompileTimeValue>(arr.entries.size)
            for ((k, v) in arr.entries) {
                val newKey = when (v) {
                    is IntVal -> IntKey(v.value)
                    is StrVal -> PhpCompileTimeValue.normalizeArrayKey(v) ?: StrKey(v.value)
                    else -> return@PhpAstOptFun PhpOptResult.Leave
                }
                val newVal = when (k) {
                    is IntKey -> IntVal(k.value)
                    is StrKey -> StrVal(k.value)
                }
                out[newKey] = newVal
            }
            PhpOptResult.Value(ArrayVal(out))
        },
        "array_merge" to PhpAstOptFun { _, args ->
            val out = LinkedHashMap<ArrayKey, PhpCompileTimeValue>()
            var nextInt = 0L
            for (arg in args) {
                val arr = arg as? ArrayVal ?: return@PhpAstOptFun PhpOptResult.Leave
                for ((k, v) in arr.entries) {
                    when (k) {
                        is IntKey -> out[IntKey(nextInt++)] = v
                        is StrKey -> out[k] = v
                    }
                }
            }
            PhpOptResult.Value(ArrayVal(out))
        },
        "array_reverse" to PhpAstOptFun { _, args ->
            if (args.size !in 1..2) return@PhpAstOptFun PhpOptResult.Leave
            val arr = args[0] as? ArrayVal ?: return@PhpAstOptFun PhpOptResult.Leave
            val preserveKeys = if (args.size == 2) args[1].isTruthy() else false
            val out = LinkedHashMap<ArrayKey, PhpCompileTimeValue>(arr.entries.size)
            var nextInt = 0L
            for ((k, v) in arr.entries.entries.toList().asReversed()) {
                when {
                    preserveKeys -> out[k] = v
                    k is IntKey -> out[IntKey(nextInt++)] = v
                    else -> out[k] = v
                }
            }
            PhpOptResult.Value(ArrayVal(out))
        },
        "array_key_exists" to PhpAstOptFun { _, args -> foldArrayKeyExists(args) },
        "key_exists" to PhpAstOptFun { _, args -> foldArrayKeyExists(args) },
        "in_array" to PhpAstOptFun { _, args ->
            if (args.size !in 2..3) return@PhpAstOptFun PhpOptResult.Leave
            val needle = args[0]
            val haystack = args[1] as? ArrayVal ?: return@PhpAstOptFun PhpOptResult.Leave
            val strict = if (args.size == 3) args[2].isTruthy() else false
            val found = haystack.entries.values.any { elem ->
                if (strict) elem.strictEquals(needle) else elem.looseEquals(needle)
            }
            PhpOptResult.Value(BoolVal(found))
        },

        // ---- Paths ----
        "dirname" to PhpAstOptFun { _, args ->
            if (args.isEmpty() || args.size > 2) return@PhpAstOptFun PhpOptResult.Leave
            val path = (args[0] as? StrVal)?.value ?: return@PhpAstOptFun PhpOptResult.Leave
            val levels = if (args.size == 2) (args[1] as? IntVal)?.value?.toInt() ?: return@PhpAstOptFun PhpOptResult.Leave else 1
            if (levels < 1) return@PhpAstOptFun PhpOptResult.Leave
            PhpOptResult.Value(StrVal(phpDirname(path, levels)))
        },
        "basename" to PhpAstOptFun { _, args ->
            if (args.isEmpty() || args.size > 2) return@PhpAstOptFun PhpOptResult.Leave
            val path = (args[0] as? StrVal)?.value ?: return@PhpAstOptFun PhpOptResult.Leave
            val suffix = if (args.size == 2) (args[1] as? StrVal)?.value ?: return@PhpAstOptFun PhpOptResult.Leave else ""
            PhpOptResult.Value(StrVal(phpBasename(path, suffix)))
        },
        "pathinfo" to PhpAstOptFun { _, args ->
            if (args.size !in 1..2) return@PhpAstOptFun PhpOptResult.Leave
            val path = (args[0] as? StrVal)?.value ?: return@PhpAstOptFun PhpOptResult.Leave
            val flags = if (args.size == 2) ((args[1] as? IntVal)?.value ?: return@PhpAstOptFun PhpOptResult.Leave) else PATHINFO_ALL
            PhpOptResult.Value(phpPathinfo(path, flags))
        }
    )

    private fun scalarStr(v: PhpCompileTimeValue): String? =
        if (v is ArrayVal) null else v.toPhpString()

    private fun foldCount(args: List<PhpCompileTimeValue>): PhpOptResult {
        if (args.isEmpty() || args.size > 2) return PhpOptResult.Leave
        val arr = args[0] as? ArrayVal ?: return PhpOptResult.Leave
        val mode = if (args.size == 2) (args[1] as? IntVal)?.value ?: return PhpOptResult.Leave else 0L
        if (mode != 0L && mode != 1L) return PhpOptResult.Leave
        return PhpOptResult.Value(IntVal(countArray(arr, recursive = mode == 1L)))
    }

    private fun foldArrayKeyExists(args: List<PhpCompileTimeValue>): PhpOptResult {
        if (args.size != 2) return PhpOptResult.Leave
        val arr = args[1] as? ArrayVal ?: return PhpOptResult.Leave
        val key = PhpCompileTimeValue.normalizeArrayKey(args[0]) ?: return PhpOptResult.Leave
        return PhpOptResult.Value(BoolVal(arr.entries.containsKey(key)))
    }

    private fun foldStrPos(args: List<PhpCompileTimeValue>, ignoreCase: Boolean, reverse: Boolean): PhpOptResult {
        if (args.size !in 2..3) return PhpOptResult.Leave
        val hay = scalarStr(args[0]) ?: return PhpOptResult.Leave
        val needle = scalarStr(args[1]) ?: return PhpOptResult.Leave
        if (needle.isEmpty()) return PhpOptResult.Leave
        val rawOff = if (args.size == 3) ((args[2] as? IntVal)?.value?.toInt() ?: return PhpOptResult.Leave) else 0
        val start = if (rawOff < 0) (hay.length + rawOff) else rawOff
        if (start < 0 || start > hay.length) return PhpOptResult.Leave

        val idx = if (reverse) {
            if (rawOff < 0) {
                val limit = (hay.length + rawOff).coerceAtLeast(0)
                hay.lastIndexOf(needle, startIndex = limit, ignoreCase = ignoreCase)
            } else {
                val found = hay.lastIndexOf(needle, startIndex = hay.length, ignoreCase = ignoreCase)
                if (found >= start) found else -1
            }
        } else {
            hay.indexOf(needle, startIndex = start, ignoreCase = ignoreCase)
        }
        return if (idx >= 0) PhpOptResult.Value(IntVal(idx.toLong())) else PhpOptResult.Value(BoolVal(false))
    }

    private fun foldStrReplace(search: PhpCompileTimeValue, replace: PhpCompileTimeValue, subject: String): String? {
        if (search is ArrayVal) {
            val searches = search.entries.values.toList()
            val replacements = when (replace) {
                is ArrayVal -> replace.entries.values.toList()
                else -> List(searches.size) { replace }
            }
            var cur = subject
            for (i in searches.indices) {
                val s = scalarStr(searches[i]) ?: return null
                if (s.isEmpty()) continue
                val r = replacements.getOrNull(i)?.let { scalarStr(it) ?: return null } ?: ""
                cur = cur.replace(s, r)
            }
            return cur
        }
        if (replace is ArrayVal) return null
        val s = scalarStr(search) ?: return null
        if (s.isEmpty()) return subject
        val r = scalarStr(replace) ?: return null
        return subject.replace(s, r)
    }

    private fun foldImplode(args: List<PhpCompileTimeValue>): PhpOptResult {
        val (sep, arr) = when (args.size) {
            1 -> "" to (args[0] as? ArrayVal ?: return PhpOptResult.Leave)
            2 -> {
                val a0 = args[0]
                val a1 = args[1]
                when {
                    a1 is ArrayVal && a0 !is ArrayVal -> a0.toPhpString() to a1
                    a0 is ArrayVal && a1 !is ArrayVal -> a1.toPhpString() to a0
                    else -> return PhpOptResult.Leave
                }
            }
            else -> return PhpOptResult.Leave
        }
        val sb = StringBuilder()
        var first = true
        for (v in arr.entries.values) {
            val s = scalarStr(v) ?: return PhpOptResult.Leave
            if (!first) sb.append(sep)
            first = false
            sb.append(s)
        }
        return PhpOptResult.Value(StrVal(sb.toString()))
    }

    private fun phpExplode(delim: String, subject: String, limit: Long): List<String> {
        val effLimit = if (limit == 0L) 1L else limit
        if (effLimit > 0L) {
            val out = mutableListOf<String>()
            var pos = 0
            while (out.size + 1 < effLimit) {
                val idx = subject.indexOf(delim, pos)
                if (idx < 0) break
                out.add(subject.substring(pos, idx))
                pos = idx + delim.length
            }
            out.add(subject.substring(pos))
            return out
        }
        val all = subject.split(delim)
        val dropCount = (-effLimit).coerceAtMost(all.size.toLong()).toInt()
        return all.dropLast(dropCount)
    }

    private fun phpStrPad(input: String, targetLen: Int, padStr: String, padType: Long): String {
        val needed = targetLen - input.length
        if (needed <= 0) return input
        fun makePad(n: Int): String {
            if (n <= 0) return ""
            val sb = StringBuilder(n)
            var idx = 0
            while (sb.length < n) {
                sb.append(padStr[idx % padStr.length])
                idx++
            }
            return sb.toString()
        }
        return when (padType) {
            STR_PAD_LEFT -> makePad(needed) + input
            STR_PAD_BOTH -> {
                val left = needed / 2
                val right = needed - left
                makePad(left) + input + makePad(right)
            }
            else -> input + makePad(needed)
        }
    }

    private fun foldHtmlEscape(args: List<PhpCompileTimeValue>): PhpOptResult {
        if (args.size !in 1..4) return PhpOptResult.Leave
        val s = scalarStr(args[0]) ?: return PhpOptResult.Leave
        val flags = if (args.size >= 2) ((args[1] as? IntVal)?.value?.toInt() ?: return PhpOptResult.Leave) else ENT_QUOTES
        val escapeDouble = (flags and 2) != 0
        val escapeSingle = (flags and 1) != 0
        val out = buildString(s.length) {
            for (c in s) {
                when (c) {
                    '&' -> append("&amp;")
                    '<' -> append("&lt;")
                    '>' -> append("&gt;")
                    '"' -> if (escapeDouble) append("&quot;") else append('"')
                    '\'' -> if (escapeSingle) append("&#039;") else append('\'')
                    else -> append(c)
                }
            }
        }
        return PhpOptResult.Value(StrVal(out))
    }

    private fun base64Encode(bytes: ByteArray): String {
        if (bytes.isEmpty()) return ""
        val sb = StringBuilder(((bytes.size + 2) / 3) * 4)
        var i = 0
        while (i < bytes.size) {
            val b0 = bytes[i].toInt() and 0xFF
            val has1 = i + 1 < bytes.size
            val has2 = i + 2 < bytes.size
            val b1 = if (has1) bytes[i + 1].toInt() and 0xFF else 0
            val b2 = if (has2) bytes[i + 2].toInt() and 0xFF else 0
            val triple = (b0 shl 16) or (b1 shl 8) or b2
            sb.append(BASE64_ALPHABET[(triple ushr 18) and 0x3F])
            sb.append(BASE64_ALPHABET[(triple ushr 12) and 0x3F])
            sb.append(if (has1) BASE64_ALPHABET[(triple ushr 6) and 0x3F] else '=')
            sb.append(if (has2) BASE64_ALPHABET[triple and 0x3F] else '=')
            i += 3
        }
        return sb.toString()
    }

    private fun base64Decode(input: String, strict: Boolean): ByteArray? {
        val clean = if (strict) {
            input
        } else {
            buildString(input.length) {
                for (c in input) {
                    if (c in 'A'..'Z' || c in 'a'..'z' || c in '0'..'9' || c == '+' || c == '/' || c == '=') {
                        append(c)
                    }
                }
            }
        }
        if (clean.isEmpty()) return ByteArray(0)
        if (clean.length % 4 != 0) return null
        val out = ArrayList<Byte>((clean.length / 4) * 3)
        var i = 0
        while (i < clean.length) {
            val c0 = base64Val(clean[i])
            val c1 = base64Val(clean[i + 1])
            val ch2 = clean[i + 2]
            val ch3 = clean[i + 3]
            if (c0 < 0 || c1 < 0) return null
            if (ch2 == '=') {
                if (ch3 != '=' || i + 4 != clean.length) return null
                val b0 = (c0 shl 2) or (c1 ushr 4)
                out.add(b0.toByte())
            } else if (ch3 == '=') {
                if (i + 4 != clean.length) return null
                val c2 = base64Val(ch2)
                if (c2 < 0) return null
                val triple = (c0 shl 12) or (c1 shl 6) or c2
                out.add(((triple ushr 10) and 0xFF).toByte())
                out.add(((triple ushr 2) and 0xFF).toByte())
            } else {
                val c2 = base64Val(ch2)
                val c3 = base64Val(ch3)
                if (c2 < 0 || c3 < 0) return null
                val triple = (c0 shl 18) or (c1 shl 12) or (c2 shl 6) or c3
                out.add(((triple ushr 16) and 0xFF).toByte())
                out.add(((triple ushr 8) and 0xFF).toByte())
                out.add((triple and 0xFF).toByte())
            }
            i += 4
        }
        return out.toByteArray()
    }

    private fun base64Val(c: Char): Int = when (c) {
        in 'A'..'Z' -> c.code - 'A'.code
        in 'a'..'z' -> c.code - 'a'.code + 26
        in '0'..'9' -> c.code - '0'.code + 52
        '+' -> 62
        '/' -> 63
        else -> -1
    }

    private fun urlEncode(s: String, spaceAsPlus: Boolean): String {
        val bytes = s.encodeToByteArray()
        val sb = StringBuilder(bytes.size)
        for (raw in bytes) {
            val b = raw.toInt() and 0xFF
            val c = b.toChar()
            when {
                c in 'a'..'z' || c in 'A'..'Z' || c in '0'..'9' || c == '-' || c == '_' || c == '.' -> sb.append(c)
                c == '~' && !spaceAsPlus -> sb.append('~')
                c == ' ' && spaceAsPlus -> sb.append('+')
                else -> {
                    sb.append('%')
                    sb.append(HEX_UPPER[b ushr 4])
                    sb.append(HEX_UPPER[b and 0x0F])
                }
            }
        }
        return sb.toString()
    }

    private fun urlDecode(s: String, plusAsSpace: Boolean): String? {
        val out = ArrayList<Byte>(s.length)
        var i = 0
        while (i < s.length) {
            val c = s[i]
            when {
                c == '+' && plusAsSpace -> {
                    out.add(' '.code.toByte())
                    i++
                }
                c == '%' && i + 2 < s.length -> {
                    val hi = hexDigit(s[i + 1])
                    val lo = hexDigit(s[i + 2])
                    if (hi >= 0 && lo >= 0) {
                        out.add(((hi shl 4) or lo).toByte())
                        i += 3
                    } else {
                        for (b in c.toString().encodeToByteArray()) out.add(b)
                        i++
                    }
                }
                else -> {
                    for (b in c.toString().encodeToByteArray()) out.add(b)
                    i++
                }
            }
        }
        val arr = out.toByteArray()
        if (!PhpCompileTimePack.isLosslessUtf8(arr)) return null
        return arr.decodeToString()
    }

    private fun appendQueryPairs(
        arr: ArrayVal,
        prefix: String,
        numericPrefix: String,
        spaceAsPlus: Boolean,
        out: MutableList<String>
    ) {
        for ((k, v) in arr.entries) {
            val rawKey = when (k) {
                is IntKey -> if (prefix.isEmpty()) "$numericPrefix${k.value}" else k.value.toString()
                is StrKey -> k.value
            }
            val fullKey = if (prefix.isEmpty()) rawKey else "$prefix[$rawKey]"
            when (v) {
                is NullVal -> Unit
                is ArrayVal -> appendQueryPairs(v, fullKey, numericPrefix, spaceAsPlus, out)
                else -> {
                    val encKey = urlEncode(fullKey, spaceAsPlus)
                    val encVal = urlEncode(v.toPhpString(), spaceAsPlus)
                    out.add("$encKey=$encVal")
                }
            }
        }
    }

    private fun containsJsonObjectLike(v: PhpCompileTimeValue): Boolean = when (v) {
        is ArrayVal -> {
            var idx = 0L
            for ((k, elem) in v.entries) {
                if (k != IntKey(idx++) || containsJsonObjectLike(elem)) return true
            }
            false
        }
        else -> false
    }

    private fun foldMinMax(args: List<PhpCompileTimeValue>, findMax: Boolean): PhpOptResult {
        val candidates = if (args.size == 1 && args[0] is ArrayVal) {
            val arr = args[0] as ArrayVal
            if (arr.entries.isEmpty()) return PhpOptResult.Leave
            arr.entries.values.toList()
        } else if (args.size >= 2) {
            args
        } else {
            return PhpOptResult.Leave
        }
        var best = candidates[0]
        for (i in 1 until candidates.size) {
            val cur = candidates[i]
            val cmp = cur.phpCompare(best) ?: return PhpOptResult.Leave
            if (if (findMax) cmp > 0 else cmp < 0) {
                best = cur
            }
        }
        return PhpOptResult.Value(best)
    }

    private fun phpRound(value: Double, precision: Int, mode: Long): Double? {
        if (value.isNaN() || value.isInfinite()) return value
        val factor = 10.0.pow(precision.toDouble())
        if (factor == 0.0 || factor.isInfinite()) return null
        val scaled = value * factor
        if (scaled.isInfinite() || abs(scaled) > 4.5e15) return value
        val roundedScaled = when (mode) {
            PHP_ROUND_HALF_UP -> if (scaled >= 0) floor(scaled + 0.5) else ceil(scaled - 0.5)
            PHP_ROUND_HALF_DOWN -> if (scaled >= 0) ceil(scaled - 0.5) else floor(scaled + 0.5)
            PHP_ROUND_HALF_EVEN -> round(scaled)
            PHP_ROUND_HALF_ODD -> {
                val f = floor(scaled)
                val frac = scaled - f
                if (abs(frac - 0.5) < 1e-12) {
                    if ((f.toLong() and 1L) != 0L) f else f + 1.0
                } else {
                    round(scaled)
                }
            }
            else -> return null
        }
        val res = roundedScaled / factor
        return if (res == -0.0) 0.0 else res
    }

    private fun asExactInt(v: PhpCompileTimeValue): Long? = when (v) {
        is IntVal -> v.value
        is BoolVal, NullVal -> v.toPhpInt()
        is StrVal -> {
            val t = v.value.trim()
            if (PhpCompileTimeValue.parseNumericString(t) != null && !t.contains('.') && !t.contains('e', true)) t.toLongOrNull() else null
        }
        else -> null
    }

    private fun parseRadixLong(raw: String, radix: Int): Long? {
        var acc = 0L
        var any = false
        for (c in raw) {
            val digit = when {
                radix == 2 && (c == '0' || c == '1') -> c.code - '0'.code
                radix == 16 -> hexDigit(c)
                else -> -1
            }
            if (digit >= 0) {
                any = true
                if (acc > (Long.MAX_VALUE - digit) / radix) return null
                acc = acc * radix + digit
            }
        }
        return if (any) acc else 0L
    }

    private fun phpPathinfo(path: String, flags: Long): PhpCompileTimeValue {
        val dir = phpDirname(path, 1)
        val base = phpBasename(path, "")
        val dot = base.lastIndexOf('.')
        val ext = if (dot >= 0) base.substring(dot + 1) else null
        val filename = if (dot >= 0) base.substring(0, dot) else base
        return when (flags) {
            PATHINFO_DIRNAME -> StrVal(dir)
            PATHINFO_BASENAME -> StrVal(base)
            PATHINFO_EXTENSION -> StrVal(ext ?: "")
            PATHINFO_FILENAME -> StrVal(filename)
            else -> {
                val map = LinkedHashMap<ArrayKey, PhpCompileTimeValue>(4)
                if ((flags and PATHINFO_DIRNAME) != 0L) map[StrKey("dirname")] = StrVal(dir)
                if ((flags and PATHINFO_BASENAME) != 0L) map[StrKey("basename")] = StrVal(base)
                if ((flags and PATHINFO_EXTENSION) != 0L && ext != null) map[StrKey("extension")] = StrVal(ext)
                if ((flags and PATHINFO_FILENAME) != 0L) map[StrKey("filename")] = StrVal(filename)
                ArrayVal(map)
            }
        }
    }

    private fun hexDigit(c: Char): Int = when (c) {
        in '0'..'9' -> c.code - '0'.code
        in 'a'..'f' -> c.code - 'a'.code + 10
        in 'A'..'F' -> c.code - 'A'.code + 10
        else -> -1
    }

    private fun countArray(arr: ArrayVal, recursive: Boolean): Long {
        if (!recursive) return arr.entries.size.toLong()
        var total = 0L
        for (v in arr.entries.values) {
            total++
            if (v is ArrayVal) {
                total += countArray(v, recursive = true)
            }
        }
        return total
    }

    private fun asciiLower(s: String): String = buildString(s.length) {
        for (c in s) append(if (c in 'A'..'Z') (c.code + 32).toChar() else c)
    }

    private fun asciiUpper(s: String): String = buildString(s.length) {
        for (c in s) append(if (c in 'a'..'z') (c.code - 32).toChar() else c)
    }

    private fun phpSubstr(s: String, offset: Int, length: Int?): String {
        val n = s.length
        var start = if (offset < 0) n + offset else offset
        if (start < 0) start = 0
        if (start >= n) return ""
        val end = if (length == null) {
            n
        } else if (length < 0) {
            (n + length).coerceAtLeast(0)
        } else {
            (start.toLong() + length.toLong()).coerceAtMost(n.toLong()).toInt()
        }
        if (end <= start) return ""
        return s.substring(start, end)
    }

    private fun foldTrim(args: List<PhpCompileTimeValue>, trimLeft: Boolean, trimRight: Boolean): PhpOptResult {
        if (args.isEmpty() || args.size > 2) return PhpOptResult.Leave
        val s = (args[0] as? StrVal)?.value ?: return PhpOptResult.Leave
        val maskStr = if (args.size == 2) {
            (args[1] as? StrVal)?.value ?: return PhpOptResult.Leave
        } else {
            " \n\r\t\u000B\u0000"
        }
        val mask = expandCharMask(maskStr)
        var start = 0
        var end = s.length
        if (trimLeft) {
            while (start < end && mask.contains(s[start])) start++
        }
        if (trimRight) {
            while (end > start && mask.contains(s[end - 1])) end--
        }
        return PhpOptResult.Value(StrVal(s.substring(start, end)))
    }

    private fun expandCharMask(mask: String): Set<Char> {
        val set = HashSet<Char>()
        var i = 0
        while (i < mask.length) {
            if (i + 3 < mask.length && mask[i + 1] == '.' && mask[i + 2] == '.') {
                val from = mask[i].code
                val to = mask[i + 3].code
                if (from <= to) {
                    for (code in from..to) set.add(code.toChar())
                }
                i += 4
            } else {
                set.add(mask[i])
                i++
            }
        }
        return set
    }

    fun phpDirname(path: String, levels: Int = 1): String {
        if (path.isEmpty()) return ""
        var cur = path
        repeat(levels) {
            cur = singleDirname(cur)
        }
        return cur
    }

    private fun singleDirname(rawPath: String): String {
        if (rawPath.isEmpty()) return ""
        var end = rawPath.length
        while (end > 1 && (rawPath[end - 1] == '/' || rawPath[end - 1] == '\\')) {
            end--
        }
        if (end == 1 && (rawPath[0] == '/' || rawPath[0] == '\\')) {
            return rawPath.substring(0, 1)
        }
        val slash = maxOf(
            rawPath.lastIndexOf('/', end - 1),
            rawPath.lastIndexOf('\\', end - 1)
        )
        if (slash < 0) return "."
        if (slash == 0) return rawPath.substring(0, 1)
        var dirEnd = slash
        while (dirEnd > 1 && (rawPath[dirEnd - 1] == '/' || rawPath[dirEnd - 1] == '\\')) {
            dirEnd--
        }
        return rawPath.substring(0, dirEnd)
    }

    fun phpBasename(rawPath: String, suffix: String = ""): String {
        if (rawPath.isEmpty()) return ""
        var end = rawPath.length
        while (end > 0 && (rawPath[end - 1] == '/' || rawPath[end - 1] == '\\')) {
            end--
        }
        if (end == 0) return ""
        val slash = maxOf(
            rawPath.lastIndexOf('/', end - 1),
            rawPath.lastIndexOf('\\', end - 1)
        )
        val base = rawPath.substring(slash + 1, end)
        return if (suffix.isNotEmpty() && base.endsWith(suffix) && base != suffix) {
            base.substring(0, base.length - suffix.length)
        } else {
            base
        }
    }

    private fun phpVersionCompare(v1: String, v2: String): Int {
        val parts1 = canonicalizeVersion(v1)
        val parts2 = canonicalizeVersion(v2)
        val maxLen = maxOf(parts1.size, parts2.size)
        for (i in 0 until maxLen) {
            val a = if (i < parts1.size) parts1[i] else "0"
            val b = if (i < parts2.size) parts2[i] else "0"
            val cmp = compareVersionSegment(a, b)
            if (cmp != 0) return cmp
        }
        return 0
    }

    private fun canonicalizeVersion(raw: String): List<String> {
        val norm = buildString {
            for (i in raw.indices) {
                val c = raw[i]
                if (c == '-' || c == '_' || c == '+') {
                    append('.')
                } else {
                    if (i > 0) {
                        val prev = raw[i - 1]
                        val prevDigit = prev in '0'..'9'
                        val curDigit = c in '0'..'9'
                        if (prev != '.' && prev != '-' && prev != '_' && prev != '+' && prevDigit != curDigit) {
                            append('.')
                        }
                    }
                    append(c)
                }
            }
        }
        return norm.split('.').filter { it.isNotEmpty() }
    }

    private fun compareVersionSegment(a: String, b: String): Int {
        val aNum = a.toLongOrNull()
        val bNum = b.toLongOrNull()
        if (aNum != null && bNum != null) return aNum.compareTo(bNum)
        val aRank = specialVersionRank(a)
        val bRank = specialVersionRank(b)
        if (aNum != null && bRank != null) return 1
        if (aRank != null && bNum != null) return -1
        if (aRank != null && bRank != null) return aRank.compareTo(bRank)
        return a.compareTo(b)
    }

    private fun specialVersionRank(token: String): Int? = when (token.lowercase()) {
        "dev" -> 0
        "alpha", "a" -> 1
        "beta", "b" -> 2
        "rc" -> 3
        "#" -> 4
        "pl", "p" -> 5
        else -> null
    }

    private fun phpSprintf(format: String, args: List<PhpCompileTimeValue>): String? {
        val out = StringBuilder()
        var i = 0
        var nextArgIdx = 0

        while (i < format.length) {
            val c = format[i]
            if (c != '%') {
                out.append(c)
                i++
                continue
            }
            if (i + 1 >= format.length) return null
            if (format[i + 1] == '%') {
                out.append('%')
                i += 2
                continue
            }

            var pos = i + 1
            var explicitIndex: Int? = null
            val digitStart = pos
            while (pos < format.length && format[pos] in '0'..'9') pos++
            if (pos > digitStart && pos < format.length && format[pos] == '$') {
                explicitIndex = format.substring(digitStart, pos).toIntOrNull()?.minus(1)
                pos++
            } else {
                pos = digitStart
            }

            var leftAlign = false
            var forceSign = false
            var padChar = ' '
            while (pos < format.length) {
                when (format[pos]) {
                    '-' -> {
                        leftAlign = true
                        pos++
                    }
                    '+' -> {
                        forceSign = true
                        pos++
                    }
                    ' ' -> {
                        padChar = ' '
                        pos++
                    }
                    '0' -> {
                        padChar = '0'
                        pos++
                    }
                    '\'' -> {
                        pos++
                        if (pos >= format.length) return null
                        padChar = format[pos++]
                    }
                    else -> break
                }
            }

            val wStart = pos
            while (pos < format.length && format[pos] in '0'..'9') pos++
            val width = if (pos > wStart) format.substring(wStart, pos).toIntOrNull() ?: 0 else 0

            var precision: Int? = null
            if (pos < format.length && format[pos] == '.') {
                pos++
                val pStart = pos
                while (pos < format.length && format[pos] in '0'..'9') pos++
                precision = if (pos > pStart) format.substring(pStart, pos).toIntOrNull() ?: 0 else 0
            }

            if (pos >= format.length) return null
            val spec = format[pos++]
            val argIdx = explicitIndex ?: nextArgIdx++
            if (argIdx !in args.indices) return null
            val arg = args[argIdx]

            val rawFormatted: String = when (spec) {
                's' -> {
                    val s = arg.toPhpString()
                    if (precision != null && precision < s.length) s.substring(0, precision) else s
                }
                'd', 'i' -> {
                    val n = arg.toPhpInt()
                    val sign = if (n < 0) "-" else if (forceSign) "+" else ""
                    sign + abs(n).toString()
                }
                'u' -> arg.toPhpInt().toULong().toString()
                'x' -> arg.toPhpInt().toULong().toString(16)
                'X' -> arg.toPhpInt().toULong().toString(16).uppercase()
                'o' -> arg.toPhpInt().toULong().toString(8)
                'b' -> arg.toPhpInt().toULong().toString(2)
                'c' -> (arg.toPhpInt().toInt() and 0xFF).toChar().toString()
                'f', 'F' -> {
                    val d = arg.toPhpFloat()
                    formatFixedFloat(d, precision ?: 6, forceSign)
                }
                else -> return null
            }

            if (width > rawFormatted.length) {
                val padCount = width - rawFormatted.length
                val pad = padChar.toString().repeat(padCount)
                if (leftAlign) {
                    out.append(rawFormatted).append(pad)
                } else {
                    out.append(pad).append(rawFormatted)
                }
            } else {
                out.append(rawFormatted)
            }
            i = pos
        }
        return out.toString()
    }

    private fun formatFixedFloat(value: Double, precision: Int, forceSign: Boolean): String {
        if (value.isNaN()) return "NAN"
        if (value.isInfinite()) return if (value > 0) "INF" else "-INF"
        val sign = if (value < 0.0) "-" else if (forceSign) "+" else ""
        val absVal = abs(value)
        if (precision == 0) {
            return sign + round(absVal).toLong().toString()
        }
        var scale = 1.0
        repeat(precision) { scale *= 10.0 }
        val scaled = round(absVal * scale).toLong()
        val intPart = scaled / scale.toLong()
        val fracPart = (scaled % scale.toLong()).toString().padStart(precision, '0')
        return "$sign$intPart.$fracPart"
    }
}

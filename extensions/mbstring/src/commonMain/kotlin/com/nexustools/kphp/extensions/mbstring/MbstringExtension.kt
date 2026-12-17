package com.nexustools.kphp.extensions.mbstring

import com.nexustools.knode.runtime.KNodePlatformLock
import com.nexustools.kphp.abi.KphpAbiValue
import com.nexustools.kphp.abi.KphpExtensionDescriptor
import com.nexustools.kphp.abi.KphpExtensionProvider
import com.nexustools.kphp.abi.KphpExtensionRegistrar
import com.nexustools.kphp.runtime.PhpContext
import com.nexustools.kphp.runtime.PhpEngine
import com.nexustools.kphp.runtime.PhpExitSignal
import com.nexustools.kphp.runtime.PhpExtension
import com.nexustools.kphp.runtime.PhpFunction
import com.nexustools.kphp.runtime.PhpLiteralCell
import com.nexustools.kphp.runtime.PhpValue
import kotlin.coroutines.cancellation.CancellationException

/**
 * PHP `mbstring` extension providing multi-byte string operations across UTF-8, UTF-16,
 * ISO-8859-1, Windows-1252, and ASCII.
 */
class MbstringExtension : PhpExtension(), KphpExtensionProvider {
    override val name: String = "mbstring"

    override val descriptor: KphpExtensionDescriptor = KphpExtensionDescriptor(
        name = "mbstring",
        version = PhpEngine.VERSION,
        description = "Multi-byte character encoding & string manipulation extension"
    )

    private companion object {
        const val INTERNAL_ENC_KEY = "mbstring_internal_encoding"
        const val REGEX_ENC_KEY = "mbstring_regex_encoding"
        const val SPLIT_REGEX_CACHE_MAX = 128
        val splitRegexLock = KNodePlatformLock()
        val splitRegexCache = LinkedHashMap<String, Regex>(32)

        fun getOrCompileSplitRegex(pattern: String): Regex {
            splitRegexLock.withLock {
                splitRegexCache.remove(pattern)?.let { hit ->
                    splitRegexCache[pattern] = hit
                    return hit
                }
            }
            val compiled = Regex(pattern)
            splitRegexLock.withLock {
                splitRegexCache.remove(pattern)
                splitRegexCache[pattern] = compiled
                while (splitRegexCache.size > SPLIT_REGEX_CACHE_MAX) {
                    val eldest = splitRegexCache.keys.firstOrNull() ?: break
                    splitRegexCache.remove(eldest)
                }
            }
            return compiled
        }
    }

    override fun register(registrar: KphpExtensionRegistrar) {
        registrar.registerExtensionMetadata(descriptor)
        val engine = registrar.runtimeEngineHandle as? PhpEngine
        if (engine != null) {
            engine.registerExtension(this)
            return
        }
        val initEngine = PhpEngine()
        try {
            onInit(initEngine)
        } finally {
            initEngine.close()
        }
        for ((k, v) in constants) {
            when (v) {
                PhpValue.PhpNull -> registrar.registerConstantNull(k)
                is PhpValue.PhpBool -> registrar.registerConstantBool(k, v.value)
                is PhpValue.PhpInt -> registrar.registerConstantInt(k, v.value)
                is PhpValue.PhpFloat -> registrar.registerConstantFloat(k, v.value)
                is PhpValue.PhpString -> {
                    val b = v.asBytes()
                    if (b.any { it == 0.toByte() } || !KphpAbiValue.isValidUtf8(b)) registrar.registerConstantBytes(k, b)
                    else registrar.registerConstantString(k, v.asUtf8String())
                }
                else -> registrar.registerConstantString(k, v.toPhpString())
            }
        }
        var fallbackEngine: PhpEngine? = null
        var fallbackCtx: PhpContext? = null
        registrar.registerShutdownHook {
            fallbackCtx?.close()
            fallbackCtx = null
            fallbackEngine?.close()
            fallbackEngine = null
        }
        for ((_, fn) in functions) {
            registrar.registerFunction(fn.name, fn.astOptimizer) { callCtx, abiArgs ->
                val activeCtx = (callCtx.runtimeContextHandle as? PhpContext) ?: run {
                    val eng = fallbackEngine ?: PhpEngine().also {
                        it.registerExtension(this)
                        fallbackEngine = it
                    }
                    fallbackCtx ?: eng.createContext().also { fallbackCtx = it }
                }
                val refs = abiArgs.map { arg ->
                    val pv = when (arg) {
                        KphpAbiValue.Null -> PhpValue.PhpNull
                        is KphpAbiValue.Bool -> PhpValue.PhpBool.of(arg.value)
                        is KphpAbiValue.IntVal -> PhpValue.PhpInt(arg.value)
                        is KphpAbiValue.FloatVal -> PhpValue.PhpFloat(arg.value)
                        is KphpAbiValue.Str -> PhpValue.PhpString.fromString(arg.value)
                        is KphpAbiValue.Bytes -> PhpValue.PhpString.fromBytes(arg.value)
                    }
                    PhpLiteralCell(pv)
                }
                when (val res = fn.invoke(activeCtx, refs)) {
                    PhpValue.PhpNull -> KphpAbiValue.Null
                    is PhpValue.PhpBool -> KphpAbiValue.Bool(res.value)
                    is PhpValue.PhpInt -> KphpAbiValue.IntVal(res.value)
                    is PhpValue.PhpFloat -> KphpAbiValue.FloatVal(res.value)
                    is PhpValue.PhpString -> {
                        val b = res.asBytes()
                        if (b.any { it == 0.toByte() } || !KphpAbiValue.isValidUtf8(b)) KphpAbiValue.Bytes(b) else KphpAbiValue.Str(res.asUtf8String())
                    }
                    else -> KphpAbiValue.Str(res.toPhpString(activeCtx))
                }
            }
        }
    }

    override fun onInit(engine: PhpEngine) {
        registerConstant("MB_CASE_UPPER", PhpValue.PhpInt(MbstringCodec.MB_CASE_UPPER.toLong()))
        registerConstant("MB_CASE_LOWER", PhpValue.PhpInt(MbstringCodec.MB_CASE_LOWER.toLong()))
        registerConstant("MB_CASE_TITLE", PhpValue.PhpInt(MbstringCodec.MB_CASE_TITLE.toLong()))
        registerConstant("MB_CASE_FOLD", PhpValue.PhpInt(MbstringCodec.MB_CASE_FOLD.toLong()))

        registerFunction("mb_internal_encoding", PhpFunction("mb_internal_encoding") { ctx, args ->
            val encArg = args.getOrNull(0)?.get()
            if (encArg == null || encArg is PhpValue.PhpNull) {
                PhpValue.PhpString.fromString(currentInternalEncoding(ctx))
            } else {
                val enc = MbstringCodec.normalizeEncoding(encArg.toPhpString(ctx))
                if (enc !in MbstringCodec.supportedEncodings()) {
                    PhpValue.PhpBool.FALSE
                } else {
                    ctx.internalVars[INTERNAL_ENC_KEY] = enc
                    PhpValue.PhpBool.TRUE
                }
            }
        })

        registerFunction("mb_regex_encoding", PhpFunction("mb_regex_encoding") { ctx, args ->
            val encArg = args.getOrNull(0)?.get()
            if (encArg == null || encArg is PhpValue.PhpNull) {
                PhpValue.PhpString.fromString((ctx.internalVars[REGEX_ENC_KEY] as? String) ?: "UTF-8")
            } else {
                ctx.internalVars[REGEX_ENC_KEY] = MbstringCodec.normalizeEncoding(encArg.toPhpString(ctx))
                PhpValue.PhpBool.TRUE
            }
        })

        registerFunction("mb_list_encodings", PhpFunction("mb_list_encodings") { _, _ ->
            PhpValue.PhpArray().apply {
                for (enc in MbstringCodec.supportedEncodings()) {
                    append(PhpValue.PhpString.fromString(enc))
                }
            }
        })

        registerFunction("mb_strlen", PhpFunction("mb_strlen") { ctx, args ->
            val bytes = (args.getOrNull(0)?.get() ?: PhpValue.PhpString.EMPTY).toPhpBytes()
            val enc = resolveEncoding(ctx, args.getOrNull(1)?.get())
            PhpValue.PhpInt(MbstringCodec.decodeCodePoints(bytes, enc).size.toLong())
        })

        registerFunction("mb_substr", PhpFunction("mb_substr") { ctx, args ->
            val bytes = (args.getOrNull(0)?.get() ?: PhpValue.PhpString.EMPTY).toPhpBytes()
            val start = args.getOrNull(1)?.get()?.toPhpInt()?.toInt() ?: 0
            val lengthVal = args.getOrNull(2)?.get()
            val length = lengthVal?.takeIf { it !is PhpValue.PhpNull }?.toPhpInt()?.toInt()
            val enc = resolveEncoding(ctx, args.getOrNull(3)?.get())
            val cps = MbstringCodec.decodeCodePoints(bytes, enc)
            val s = if (start < 0) (cps.size + start).coerceAtLeast(0) else start.coerceAtMost(cps.size)
            val e = when {
                length == null -> cps.size
                length < 0 -> (cps.size + length).coerceAtLeast(s)
                else -> (s + length).coerceAtMost(cps.size)
            }
            val sliced = if (s >= e) IntArray(0) else cps.copyOfRange(s, e)
            PhpValue.PhpString.fromBytes(MbstringCodec.encodeCodePoints(sliced, enc))
        })

        registerFunction("mb_strcut", PhpFunction("mb_strcut") { ctx, args ->
            val bytes = (args.getOrNull(0)?.get() ?: PhpValue.PhpString.EMPTY).toPhpBytes()
            val start = args.getOrNull(1)?.get()?.toPhpInt()?.toInt() ?: 0
            val lengthVal = args.getOrNull(2)?.get()
            val length = lengthVal?.takeIf { it !is PhpValue.PhpNull }?.toPhpInt()?.toInt()
            val enc = resolveEncoding(ctx, args.getOrNull(3)?.get())
            PhpValue.PhpString.fromBytes(MbstringCodec.strcut(bytes, start, length, enc))
        })

        registerFunction("mb_strpos", PhpFunction("mb_strpos") { ctx, args ->
            mbPosImpl(ctx, args, ignoreCase = false, reverse = false)
        })

        registerFunction("mb_strrpos", PhpFunction("mb_strrpos") { ctx, args ->
            mbPosImpl(ctx, args, ignoreCase = false, reverse = true)
        })

        registerFunction("mb_stripos", PhpFunction("mb_stripos") { ctx, args ->
            mbPosImpl(ctx, args, ignoreCase = true, reverse = false)
        })

        registerFunction("mb_strripos", PhpFunction("mb_strripos") { ctx, args ->
            mbPosImpl(ctx, args, ignoreCase = true, reverse = true)
        })

        registerFunction("mb_strtolower", PhpFunction("mb_strtolower") { ctx, args ->
            val bytes = (args.getOrNull(0)?.get() ?: PhpValue.PhpString.EMPTY).toPhpBytes()
            val enc = resolveEncoding(ctx, args.getOrNull(1)?.get())
            PhpValue.PhpString.fromBytes(MbstringCodec.convertCase(bytes, MbstringCodec.MB_CASE_LOWER, enc))
        })

        registerFunction("mb_strtoupper", PhpFunction("mb_strtoupper") { ctx, args ->
            val bytes = (args.getOrNull(0)?.get() ?: PhpValue.PhpString.EMPTY).toPhpBytes()
            val enc = resolveEncoding(ctx, args.getOrNull(1)?.get())
            PhpValue.PhpString.fromBytes(MbstringCodec.convertCase(bytes, MbstringCodec.MB_CASE_UPPER, enc))
        })

        registerFunction("mb_convert_case", PhpFunction("mb_convert_case") { ctx, args ->
            val bytes = (args.getOrNull(0)?.get() ?: PhpValue.PhpString.EMPTY).toPhpBytes()
            val mode = args.getOrNull(1)?.get()?.toPhpInt()?.toInt() ?: MbstringCodec.MB_CASE_LOWER
            val enc = resolveEncoding(ctx, args.getOrNull(2)?.get())
            PhpValue.PhpString.fromBytes(MbstringCodec.convertCase(bytes, mode, enc))
        })

        registerFunction("mb_convert_encoding", PhpFunction("mb_convert_encoding") { ctx, args ->
            val input = args.getOrNull(0)?.get() ?: PhpValue.PhpNull
            val toEnc = (args.getOrNull(1)?.get() ?: PhpValue.PhpString.fromString("UTF-8")).toPhpString(ctx)
            val fromEncArg = args.getOrNull(2)?.get()
            val fromEnc = when (fromEncArg) {
                null, PhpValue.PhpNull -> null
                is PhpValue.PhpArray -> fromEncArg.values().firstOrNull()?.toPhpString(ctx)
                else -> fromEncArg.toPhpString(ctx)
            }
            convertRecursive(ctx, input, toEnc, fromEnc)
        })

        registerFunction("mb_detect_encoding", PhpFunction("mb_detect_encoding") { ctx, args ->
            val bytes = (args.getOrNull(0)?.get() ?: PhpValue.PhpString.EMPTY).toPhpBytes()
            val encArg = args.getOrNull(1)?.get()
            val candidates = when (encArg) {
                null, PhpValue.PhpNull -> listOf("ASCII", "UTF-8")
                is PhpValue.PhpArray -> encArg.values().map { it.toPhpString(ctx) }
                else -> encArg.toPhpString(ctx).split(',').map { it.trim() }.filter { it.isNotEmpty() }
            }
            val strict = args.getOrNull(2)?.get()?.isTruthy() == true
            val detected = MbstringCodec.detectEncoding(bytes, candidates, strict)
            if (detected != null) PhpValue.PhpString.fromString(detected) else PhpValue.PhpBool.FALSE
        })

        registerFunction("mb_check_encoding", PhpFunction("mb_check_encoding") { ctx, args ->
            val valArg = args.getOrNull(0)?.get()
            if (valArg == null || valArg is PhpValue.PhpNull) return@PhpFunction PhpValue.PhpBool.TRUE
            val enc = resolveEncoding(ctx, args.getOrNull(1)?.get())
            fun checkVal(v: PhpValue): Boolean = when (v) {
                is PhpValue.PhpArray -> v.values().all { checkVal(it) }
                else -> MbstringCodec.checkEncoding(v.toPhpBytes(), enc)
            }
            PhpValue.PhpBool.of(checkVal(valArg))
        })

        registerFunction("mb_strwidth", PhpFunction("mb_strwidth") { ctx, args ->
            val bytes = (args.getOrNull(0)?.get() ?: PhpValue.PhpString.EMPTY).toPhpBytes()
            val enc = resolveEncoding(ctx, args.getOrNull(1)?.get())
            PhpValue.PhpInt(MbstringCodec.stringWidth(bytes, enc).toLong())
        })

        registerFunction("mb_strimwidth", PhpFunction("mb_strimwidth") { ctx, args ->
            val bytes = (args.getOrNull(0)?.get() ?: PhpValue.PhpString.EMPTY).toPhpBytes()
            val start = args.getOrNull(1)?.get()?.toPhpInt()?.toInt() ?: 0
            val width = args.getOrNull(2)?.get()?.toPhpInt()?.toInt() ?: 0
            val marker = (args.getOrNull(3)?.get() ?: PhpValue.PhpString.EMPTY).toPhpBytes()
            val enc = resolveEncoding(ctx, args.getOrNull(4)?.get())
            PhpValue.PhpString.fromBytes(MbstringCodec.strimwidth(bytes, start, width, marker, enc))
        })

        registerFunction("mb_split", PhpFunction("mb_split") { ctx, args ->
            val pattern = (args.getOrNull(0)?.get() ?: PhpValue.PhpString.EMPTY).toPhpString(ctx)
            val str = (args.getOrNull(1)?.get() ?: PhpValue.PhpString.EMPTY).toPhpString(ctx)
            val limit = args.getOrNull(2)?.get()?.toPhpInt()?.toInt() ?: -1
            val regex = try {
                getOrCompileSplitRegex(pattern)
            } catch (t: Throwable) {
                if (t is CancellationException || t is Error || t is PhpExitSignal) throw t
                return@PhpFunction PhpValue.PhpBool.FALSE
            }
            val parts = if (limit > 0) str.split(regex, limit) else str.split(regex)
            PhpValue.PhpArray().apply {
                for (p in parts) append(PhpValue.PhpString.fromString(p))
            }
        })

        registerFunction("mb_substr_count", PhpFunction("mb_substr_count") { ctx, args ->
            val hay = (args.getOrNull(0)?.get() ?: PhpValue.PhpString.EMPTY).toPhpBytes()
            val needle = (args.getOrNull(1)?.get() ?: PhpValue.PhpString.EMPTY).toPhpBytes()
            val enc = resolveEncoding(ctx, args.getOrNull(2)?.get())
            val hCps = MbstringCodec.decodeCodePoints(hay, enc)
            val nCps = MbstringCodec.decodeCodePoints(needle, enc)
            if (nCps.isEmpty()) return@PhpFunction PhpValue.PhpInt(0L)
            var count = 0L
            var idx = 0
            while (idx <= hCps.size - nCps.size) {
                val found = MbstringCodec.indexOfCodePoints(hCps, nCps, idx, ignoreCase = false)
                if (found < 0) break
                count++
                idx = found + nCps.size
            }
            PhpValue.PhpInt(count)
        })

        registerFunction("mb_ord", PhpFunction("mb_ord") { ctx, args ->
            val bytes = (args.getOrNull(0)?.get() ?: PhpValue.PhpString.EMPTY).toPhpBytes()
            val enc = resolveEncoding(ctx, args.getOrNull(1)?.get())
            val cps = MbstringCodec.decodeCodePoints(bytes, enc)
            if (cps.isEmpty()) PhpValue.PhpBool.FALSE else PhpValue.PhpInt(cps[0].toLong())
        })

        registerFunction("mb_chr", PhpFunction("mb_chr") { ctx, args ->
            val cp = args.getOrNull(0)?.get()?.toPhpInt()?.toInt() ?: return@PhpFunction PhpValue.PhpBool.FALSE
            if (cp < 0 || cp > 0x10FFFF) return@PhpFunction PhpValue.PhpBool.FALSE
            val enc = resolveEncoding(ctx, args.getOrNull(1)?.get())
            PhpValue.PhpString.fromBytes(MbstringCodec.encodeCodePoints(intArrayOf(cp), enc))
        })
    }

    private fun currentInternalEncoding(ctx: PhpContext): String =
        (ctx.internalVars[INTERNAL_ENC_KEY] as? String) ?: "UTF-8"

    private fun resolveEncoding(ctx: PhpContext, arg: PhpValue?): String {
        val raw = arg?.takeIf { it !is PhpValue.PhpNull }?.toPhpString(ctx)
        return MbstringCodec.normalizeEncoding(raw ?: currentInternalEncoding(ctx))
    }

    private fun mbPosImpl(
        ctx: PhpContext,
        args: List<com.nexustools.kphp.runtime.PhpReference>,
        ignoreCase: Boolean,
        reverse: Boolean
    ): PhpValue {
        val hay = (args.getOrNull(0)?.get() ?: PhpValue.PhpString.EMPTY).toPhpBytes()
        val needle = (args.getOrNull(1)?.get() ?: PhpValue.PhpString.EMPTY).toPhpBytes()
        val offset = args.getOrNull(2)?.get()?.toPhpInt()?.toInt() ?: 0
        val enc = resolveEncoding(ctx, args.getOrNull(3)?.get())
        val hCps = MbstringCodec.decodeCodePoints(hay, enc)
        val nCps = MbstringCodec.decodeCodePoints(needle, enc)
        val pos = if (reverse) {
            MbstringCodec.lastIndexOfCodePoints(hCps, nCps, offset, ignoreCase)
        } else {
            MbstringCodec.indexOfCodePoints(hCps, nCps, offset, ignoreCase)
        }
        return if (pos < 0) PhpValue.PhpBool.FALSE else PhpValue.PhpInt(pos.toLong())
    }

    private fun convertRecursive(ctx: PhpContext, value: PhpValue, toEnc: String, fromEnc: String?): PhpValue =
        when (value) {
            is PhpValue.PhpArray -> {
                val out = PhpValue.PhpArray(value.size)
                for ((k, v) in value.entriesList()) {
                    out[k] = convertRecursive(ctx, v, toEnc, fromEnc)
                }
                out
            }
            else -> {
                val bytes = value.toPhpBytes()
                PhpValue.PhpString.fromBytes(MbstringCodec.convertEncoding(bytes, toEnc, fromEnc))
            }
        }
}

package com.nexustools.kphp.extensions.pcre

import com.nexustools.jitdynamo.ir.DynamoFunctionEffects
import com.nexustools.jitdynamo.ir.opt.DynamoConstantEvalResult
import com.nexustools.jitdynamo.ir.opt.DynamoPureIntrinsicEvaluator
import com.nexustools.kphp.abi.KphpAbiValue
import com.nexustools.kphp.abi.KphpArtifactMaterializer
import com.nexustools.kphp.abi.KphpExtensionDescriptor
import com.nexustools.kphp.abi.KphpExtensionProvider
import com.nexustools.kphp.abi.KphpExtensionRegistrar
import com.nexustools.kphp.abi.KphpOptimizationRegistrar
import com.nexustools.kphp.abi.KphpOptimizingExtension
import com.nexustools.kphp.optimizer.PhpAstOptFun
import com.nexustools.kphp.optimizer.PhpCompileTimeValue
import com.nexustools.kphp.optimizer.PhpOptResult
import com.nexustools.kphp.runtime.PhpContext
import com.nexustools.kphp.runtime.PhpEngine
import com.nexustools.kphp.runtime.PhpError
import com.nexustools.kphp.runtime.PhpExitSignal
import com.nexustools.kphp.runtime.PhpExtension
import com.nexustools.kphp.runtime.PhpFunction
import com.nexustools.kphp.runtime.PhpLiteralCell
import com.nexustools.kphp.runtime.PhpParameterMeta
import com.nexustools.kphp.runtime.PhpReference
import com.nexustools.kphp.runtime.PhpValue
import com.nexustools.kphp.runtime.PhpVariableCell
import kotlin.coroutines.cancellation.CancellationException

/**
 * PHP `pcre` extension backed by a pure-Kotlin PCRE compiler, backtracking NFA engine,
 * bounded 256-entry LRU pattern cache, and [PcreIrOptimizationPass].
 */
class PcreExtension : PhpExtension(), KphpExtensionProvider, KphpOptimizingExtension {
    override val name: String = "pcre"

    override val descriptor: KphpExtensionDescriptor = KphpExtensionDescriptor(
        name = "pcre",
        version = PhpEngine.VERSION,
        description = "Pure-Kotlin PCRE regular expression extension"
    )

    val patternCache: PcrePatternCache = PcrePatternCache(PcrePatternCache.DEFAULT_MAX_ENTRIES)

    class ReplaceOutcome(
        val bytes: ByteArray,
        val anyMatched: Boolean,
        val replacementCount: Long
    )

    companion object {
        const val PREG_PATTERN_ORDER = 1
        const val PREG_SET_ORDER = 2
        const val PREG_OFFSET_CAPTURE = 256
        const val PREG_UNMATCHED_AS_NULL = 512
        const val PREG_SPLIT_NO_EMPTY = 1
        const val PREG_SPLIT_DELIM_CAPTURE = 2
        const val PREG_SPLIT_OFFSET_CAPTURE = 4
        const val PREG_GREP_INVERT = 1

        const val PREG_NO_ERROR = 0
        const val PREG_INTERNAL_ERROR = 1
        const val PREG_BACKTRACK_LIMIT_ERROR = 2
        const val PREG_RECURSION_LIMIT_ERROR = 3
        const val PREG_BAD_UTF8_ERROR = 4
        const val PREG_JIT_STACKLIMIT_ERROR = 6

        const val ARTIFACT_KIND_PATTERN = "kphp.pcre.pattern"
        private const val LAST_ERR_KEY = "pcre_last_error"

        fun flagsToString(flags: Int): String = buildString {
            if ((flags and PcrePattern.FLAG_CASELESS) != 0) append('i')
            if ((flags and PcrePattern.FLAG_MULTILINE) != 0) append('m')
            if ((flags and PcrePattern.FLAG_DOTALL) != 0) append('s')
            if ((flags and PcrePattern.FLAG_EXTENDED) != 0) append('x')
            if ((flags and PcrePattern.FLAG_UTF8) != 0) append('u')
            if ((flags and PcrePattern.FLAG_DOLLAR_ENDONLY) != 0) append('D')
            if ((flags and PcrePattern.FLAG_UNGREEDY) != 0) append('U')
            if ((flags and PcrePattern.FLAG_ANCHORED) != 0) append('A')
            if ((flags and PcrePattern.FLAG_DUPNAMES) != 0) append('J')
        }

        fun quoteRegex(str: String, delimiter: Char?): String {
            val special = ".\\+*?[^]$(){}=!<>|:-#"
            val sb = StringBuilder(str.length)
            for (ch in str) {
                if (ch in special || ch == delimiter) {
                    sb.append('\\')
                }
                sb.append(ch)
            }
            return sb.toString()
        }

        fun replaceBytes(
            compiled: PcrePattern,
            repStr: String,
            subjBytes: ByteArray,
            limit: Int
        ): ReplaceOutcome {
            val matches = PcreMatcher(compiled, subjBytes).findAll(0)
            if (matches.isEmpty()) return ReplaceOutcome(subjBytes, anyMatched = false, replacementCount = 0L)
            val applied = if (limit >= 0 && matches.size > limit) matches.take(limit) else matches
            if (applied.isEmpty()) return ReplaceOutcome(subjBytes, anyMatched = false, replacementCount = 0L)
            val out = ArrayList<Byte>(subjBytes.size)
            var lastByte = 0
            for (m in applied) {
                for (b in lastByte until m.startByte) out.add(subjBytes[b])
                val expanded = expandReplacement(repStr, m)
                for (b in expanded) out.add(b)
                lastByte = m.endByte
            }
            for (b in lastByte until subjBytes.size) out.add(subjBytes[b])
            return ReplaceOutcome(out.toByteArray(), anyMatched = true, replacementCount = applied.size.toLong())
        }

        fun splitBytes(
            compiled: PcrePattern,
            subjBytes: ByteArray,
            limit: Int,
            flags: Int
        ): List<Pair<ByteArray, Int>> {
            val noEmpty = (flags and PREG_SPLIT_NO_EMPTY) != 0
            val delimCap = (flags and PREG_SPLIT_DELIM_CAPTURE) != 0
            val matches = PcreMatcher(compiled, subjBytes).findAll(0)
            val chunks = mutableListOf<Pair<ByteArray, Int>>()
            var lastByte = 0
            var producedPieces = 0

            for (m in matches) {
                if (limit > 0 && producedPieces + 1 >= limit) break
                val piece = subjBytes.copyOfRange(lastByte, m.startByte)
                if (!noEmpty || piece.isNotEmpty()) {
                    chunks.add(piece to lastByte)
                    producedPieces++
                }
                if (delimCap) {
                    for (g in 1..compiled.groupCount) {
                        val gBytes = m.groupBytes(g)
                        val gStart = m.groupByteStart(g)
                        if (gBytes != null && (!noEmpty || gBytes.isNotEmpty())) {
                            chunks.add(gBytes to gStart)
                        }
                    }
                }
                lastByte = m.endByte
            }
            val tail = subjBytes.copyOfRange(lastByte, subjBytes.size)
            if (!noEmpty || tail.isNotEmpty()) {
                chunks.add(tail to lastByte)
            }
            return chunks
        }

        private fun expandReplacement(rep: String, match: PcreMatcher.PcreMatch): ByteArray {
            val out = ArrayList<Byte>(rep.length)
            var i = 0
            while (i < rep.length) {
                val ch = rep[i]
                if (ch == '\\' && i + 1 < rep.length) {
                    val next = rep[i + 1]
                    if (next == '\\' || next == '$') {
                        out.add(next.code.toByte())
                        i += 2
                        continue
                    }
                    if (next in '0'..'9') {
                        var idx = next.code - '0'.code
                        i += 2
                        if (i < rep.length && rep[i] in '0'..'9') {
                            val two = idx * 10 + (rep[i].code - '0'.code)
                            if (two < match.groups.size) {
                                idx = two
                                i++
                            }
                        }
                        match.groupBytes(idx)?.let { for (b in it) out.add(b) }
                        continue
                    }
                } else if (ch == '$' && i + 1 < rep.length) {
                    if (rep[i + 1] == '{') {
                        val close = rep.indexOf('}', i + 2)
                        if (close > i + 2) {
                            val idx = rep.substring(i + 2, close).toIntOrNull()
                            if (idx != null) {
                                match.groupBytes(idx)?.let { for (b in it) out.add(b) }
                                i = close + 1
                                continue
                            }
                        }
                    } else if (rep[i + 1] in '0'..'9') {
                        var idx = rep[i + 1].code - '0'.code
                        i += 2
                        if (i < rep.length && rep[i] in '0'..'9') {
                            val two = idx * 10 + (rep[i].code - '0'.code)
                            if (two < match.groups.size) {
                                idx = two
                                i++
                            }
                        }
                        match.groupBytes(idx)?.let { for (b in it) out.add(b) }
                        continue
                    }
                }
                for (b in ch.toString().encodeToByteArray()) out.add(b)
                i++
            }
            return out.toByteArray()
        }
    }

    override fun registerOptimizations(registrar: KphpOptimizationRegistrar) {
        registrar.registerIrPass(PcreIrOptimizationPass(patternCache))
        registrar.registerArtifactMaterializer(
            ARTIFACT_KIND_PATTERN,
            KphpArtifactMaterializer { descriptor, _ -> patternCache.getOrCompile(descriptor.key) }
        )

        val pureLeaf = DynamoFunctionEffects(
            isPure = true,
            isReadOnly = true,
            isNoThrow = true,
            isLeaf = true,
            mayMutateGlobals = false,
            mayEscapeArgs = false
        )
        val readOnlyLeaf = DynamoFunctionEffects(
            isReadOnly = true,
            isNoThrow = true,
            isLeaf = true,
            mayMutateGlobals = false,
            mayEscapeArgs = false
        )
        val noThrowLeaf = DynamoFunctionEffects(
            isNoThrow = true,
            isLeaf = true,
            mayMutateGlobals = false
        )

        registrar.registerFunctionEffects("preg_quote", pureLeaf)
        registrar.registerFunctionEffects("preg_last_error", readOnlyLeaf)
        registrar.registerFunctionEffects("preg_last_error_msg", readOnlyLeaf)
        for (fnName in listOf(
            "preg_match", "preg_match_all", "preg_replace", "preg_filter",
            "preg_split", "preg_grep",
            "__kphp_pcre_match_precompiled", "__kphp_pcre_match_all_precompiled",
            "__kphp_pcre_replace_precompiled", "__kphp_pcre_filter_precompiled",
            "__kphp_pcre_split_precompiled", "__kphp_pcre_grep_precompiled"
        )) {
            registrar.registerFunctionEffects(fnName, noThrowLeaf)
        }

        registrar.registerPureIntrinsicEvaluator("preg_quote", DynamoPureIntrinsicEvaluator { _, args ->
            if (args.isEmpty() || args.size > 2) return@DynamoPureIntrinsicEvaluator DynamoConstantEvalResult.Leave
            val str = args[0]?.toString() ?: ""
            val delim = args.getOrNull(1)?.toString()?.firstOrNull()
            DynamoConstantEvalResult.Value(quoteRegex(str, delim))
        })

        registrar.registerPureIntrinsicEvaluator("preg_match", DynamoPureIntrinsicEvaluator { _, args ->
            if (args.size != 2) return@DynamoPureIntrinsicEvaluator DynamoConstantEvalResult.Leave
            val pat = args[0] as? String ?: return@DynamoPureIntrinsicEvaluator DynamoConstantEvalResult.Leave
            val subj = args[1] as? String ?: return@DynamoPureIntrinsicEvaluator DynamoConstantEvalResult.Leave
            val compiled = try {
                patternCache.getOrCompile(pat)
            } catch (_: PcreCompiler.PcreCompileException) {
                return@DynamoPureIntrinsicEvaluator DynamoConstantEvalResult.Leave
            }
            val matched = try {
                PcreMatcher(compiled, subj.encodeToByteArray()).find(0) != null
            } catch (t: Throwable) {
                if (t is CancellationException || t is Error || t is PhpExitSignal) throw t
                return@DynamoPureIntrinsicEvaluator DynamoConstantEvalResult.Leave
            }
            DynamoConstantEvalResult.Value(if (matched) 1L else 0L)
        })

        registrar.registerPureIntrinsicEvaluator("preg_match_all", DynamoPureIntrinsicEvaluator { _, args ->
            if (args.size != 2) return@DynamoPureIntrinsicEvaluator DynamoConstantEvalResult.Leave
            val pat = args[0] as? String ?: return@DynamoPureIntrinsicEvaluator DynamoConstantEvalResult.Leave
            val subj = args[1] as? String ?: return@DynamoPureIntrinsicEvaluator DynamoConstantEvalResult.Leave
            val compiled = try {
                patternCache.getOrCompile(pat)
            } catch (_: PcreCompiler.PcreCompileException) {
                return@DynamoPureIntrinsicEvaluator DynamoConstantEvalResult.Leave
            }
            val count = try {
                PcreMatcher(compiled, subj.encodeToByteArray()).findAll(0).size.toLong()
            } catch (t: Throwable) {
                if (t is CancellationException || t is Error || t is PhpExitSignal) throw t
                return@DynamoPureIntrinsicEvaluator DynamoConstantEvalResult.Leave
            }
            DynamoConstantEvalResult.Value(count)
        })

        val replaceEvaluator = DynamoPureIntrinsicEvaluator { fnName, args ->
            if (args.size !in 3..4) return@DynamoPureIntrinsicEvaluator DynamoConstantEvalResult.Leave
            val pat = args[0] as? String ?: return@DynamoPureIntrinsicEvaluator DynamoConstantEvalResult.Leave
            val rep = args[1] as? String ?: return@DynamoPureIntrinsicEvaluator DynamoConstantEvalResult.Leave
            val subj = args[2] as? String ?: return@DynamoPureIntrinsicEvaluator DynamoConstantEvalResult.Leave
            val limit = when (val l = args.getOrNull(3)) {
                null -> -1
                is Long -> l.toInt()
                is Int -> l
                else -> return@DynamoPureIntrinsicEvaluator DynamoConstantEvalResult.Leave
            }
            val compiled = try {
                patternCache.getOrCompile(pat)
            } catch (_: PcreCompiler.PcreCompileException) {
                return@DynamoPureIntrinsicEvaluator DynamoConstantEvalResult.Leave
            }
            val outcome = try {
                replaceBytes(compiled, rep, subj.encodeToByteArray(), limit)
            } catch (t: Throwable) {
                if (t is CancellationException || t is Error || t is PhpExitSignal) throw t
                return@DynamoPureIntrinsicEvaluator DynamoConstantEvalResult.Leave
            }
            if (fnName == "preg_filter" && !outcome.anyMatched) {
                DynamoConstantEvalResult.Value(null)
            } else {
                DynamoConstantEvalResult.Value(outcome.bytes.decodeToString())
            }
        }
        registrar.registerPureIntrinsicEvaluator("preg_replace", replaceEvaluator)
        registrar.registerPureIntrinsicEvaluator("preg_filter", replaceEvaluator)

        registrar.registerAstOptFun("preg_quote", pregQuoteAstOpt())
        registrar.registerAstOptFun("preg_match", pregMatchAstOpt(matchAll = false))
        registrar.registerAstOptFun("preg_match_all", pregMatchAstOpt(matchAll = true))
        registrar.registerAstOptFun("preg_replace", pregReplaceAstOpt(filterOnly = false))
        registrar.registerAstOptFun("preg_filter", pregReplaceAstOpt(filterOnly = true))
        registrar.registerAstOptFun("preg_split", pregSplitAstOpt())
    }

    override fun register(registrar: KphpExtensionRegistrar) {
        registrar.registerExtensionMetadata(descriptor)
        val engine = registrar.runtimeEngineHandle as? PhpEngine
        if (engine != null) {
            engine.registerExtension(this)
            registrar.optimizationRegistrar?.let { registerOptimizations(it) }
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
        registrar.optimizationRegistrar?.let { registerOptimizations(it) }
    }

    override fun onInit(engine: PhpEngine) {
        registerConstant("PREG_PATTERN_ORDER", PhpValue.PhpInt(PREG_PATTERN_ORDER.toLong()))
        registerConstant("PREG_SET_ORDER", PhpValue.PhpInt(PREG_SET_ORDER.toLong()))
        registerConstant("PREG_OFFSET_CAPTURE", PhpValue.PhpInt(PREG_OFFSET_CAPTURE.toLong()))
        registerConstant("PREG_UNMATCHED_AS_NULL", PhpValue.PhpInt(PREG_UNMATCHED_AS_NULL.toLong()))
        registerConstant("PREG_SPLIT_NO_EMPTY", PhpValue.PhpInt(PREG_SPLIT_NO_EMPTY.toLong()))
        registerConstant("PREG_SPLIT_DELIM_CAPTURE", PhpValue.PhpInt(PREG_SPLIT_DELIM_CAPTURE.toLong()))
        registerConstant("PREG_SPLIT_OFFSET_CAPTURE", PhpValue.PhpInt(PREG_SPLIT_OFFSET_CAPTURE.toLong()))
        registerConstant("PREG_GREP_INVERT", PhpValue.PhpInt(PREG_GREP_INVERT.toLong()))
        registerConstant("PREG_NO_ERROR", PhpValue.PhpInt(PREG_NO_ERROR.toLong()))
        registerConstant("PREG_INTERNAL_ERROR", PhpValue.PhpInt(PREG_INTERNAL_ERROR.toLong()))
        registerConstant("PREG_BACKTRACK_LIMIT_ERROR", PhpValue.PhpInt(PREG_BACKTRACK_LIMIT_ERROR.toLong()))
        registerConstant("PREG_RECURSION_LIMIT_ERROR", PhpValue.PhpInt(PREG_RECURSION_LIMIT_ERROR.toLong()))
        registerConstant("PREG_BAD_UTF8_ERROR", PhpValue.PhpInt(PREG_BAD_UTF8_ERROR.toLong()))
        registerConstant("PREG_JIT_STACKLIMIT_ERROR", PhpValue.PhpInt(PREG_JIT_STACKLIMIT_ERROR.toLong()))

        val matchParams = listOf(
            PhpParameterMeta("pattern", 0),
            PhpParameterMeta("subject", 1),
            PhpParameterMeta("matches", 2, isOptional = true, hasDefault = true, defaultValue = PhpValue.PhpNull, byRef = true),
            PhpParameterMeta("flags", 3, isOptional = true, hasDefault = true, defaultValue = PhpValue.PhpInt(0L)),
            PhpParameterMeta("offset", 4, isOptional = true, hasDefault = true, defaultValue = PhpValue.PhpInt(0L))
        )
        registerFunction(
            "preg_match",
            PhpFunction(
                name = "preg_match",
                parameters = matchParams,
                astOptimizer = pregMatchAstOpt(matchAll = false)
            ) { ctx, args ->
                pregMatchImpl(ctx, args, matchAll = false, precompiled = false)
            }
        )
        registerFunction(
            "__kphp_pcre_match_precompiled",
            PhpFunction(
                name = "__kphp_pcre_match_precompiled",
                parameters = matchParams
            ) { ctx, args ->
                pregMatchImpl(ctx, args, matchAll = false, precompiled = true)
            }
        )

        val matchAllParams = listOf(
            PhpParameterMeta("pattern", 0),
            PhpParameterMeta("subject", 1),
            PhpParameterMeta("matches", 2, isOptional = true, hasDefault = true, defaultValue = PhpValue.PhpNull, byRef = true),
            PhpParameterMeta("flags", 3, isOptional = true, hasDefault = true, defaultValue = PhpValue.PhpInt(PREG_PATTERN_ORDER.toLong())),
            PhpParameterMeta("offset", 4, isOptional = true, hasDefault = true, defaultValue = PhpValue.PhpInt(0L))
        )
        registerFunction(
            "preg_match_all",
            PhpFunction(
                name = "preg_match_all",
                parameters = matchAllParams,
                astOptimizer = pregMatchAstOpt(matchAll = true)
            ) { ctx, args ->
                pregMatchImpl(ctx, args, matchAll = true, precompiled = false)
            }
        )
        registerFunction(
            "__kphp_pcre_match_all_precompiled",
            PhpFunction(
                name = "__kphp_pcre_match_all_precompiled",
                parameters = matchAllParams
            ) { ctx, args ->
                pregMatchImpl(ctx, args, matchAll = true, precompiled = true)
            }
        )

        val replaceParams = listOf(
            PhpParameterMeta("pattern", 0),
            PhpParameterMeta("replacement", 1),
            PhpParameterMeta("subject", 2),
            PhpParameterMeta("limit", 3, isOptional = true, hasDefault = true, defaultValue = PhpValue.PhpInt(-1L)),
            PhpParameterMeta("count", 4, isOptional = true, hasDefault = true, defaultValue = PhpValue.PhpNull, byRef = true)
        )
        registerFunction(
            "preg_replace",
            PhpFunction(
                name = "preg_replace",
                parameters = replaceParams,
                astOptimizer = pregReplaceAstOpt(filterOnly = false)
            ) { ctx, args ->
                pregReplaceImpl(ctx, args, filterOnly = false, precompiled = false)
            }
        )
        registerFunction(
            "__kphp_pcre_replace_precompiled",
            PhpFunction(
                name = "__kphp_pcre_replace_precompiled",
                parameters = replaceParams
            ) { ctx, args ->
                pregReplaceImpl(ctx, args, filterOnly = false, precompiled = true)
            }
        )

        registerFunction(
            "preg_filter",
            PhpFunction(
                name = "preg_filter",
                parameters = replaceParams,
                astOptimizer = pregReplaceAstOpt(filterOnly = true)
            ) { ctx, args ->
                pregReplaceImpl(ctx, args, filterOnly = true, precompiled = false)
            }
        )
        registerFunction(
            "__kphp_pcre_filter_precompiled",
            PhpFunction(
                name = "__kphp_pcre_filter_precompiled",
                parameters = replaceParams
            ) { ctx, args ->
                pregReplaceImpl(ctx, args, filterOnly = true, precompiled = true)
            }
        )

        val callbackParams = listOf(
            PhpParameterMeta("pattern", 0),
            PhpParameterMeta("callback", 1),
            PhpParameterMeta("subject", 2),
            PhpParameterMeta("limit", 3, isOptional = true, hasDefault = true, defaultValue = PhpValue.PhpInt(-1L)),
            PhpParameterMeta("count", 4, isOptional = true, hasDefault = true, defaultValue = PhpValue.PhpNull, byRef = true),
            PhpParameterMeta("flags", 5, isOptional = true, hasDefault = true, defaultValue = PhpValue.PhpInt(0L))
        )
        registerFunction(
            "preg_replace_callback",
            PhpFunction(
                name = "preg_replace_callback",
                parameters = callbackParams
            ) { ctx, args ->
                pregReplaceCallbackImpl(ctx, args, precompiled = false)
            }
        )
        registerFunction(
            "__kphp_pcre_replace_callback_precompiled",
            PhpFunction(
                name = "__kphp_pcre_replace_callback_precompiled",
                parameters = callbackParams
            ) { ctx, args ->
                pregReplaceCallbackImpl(ctx, args, precompiled = true)
            }
        )

        registerFunction(
            "preg_replace_callback_array",
            PhpFunction(
                name = "preg_replace_callback_array",
                parameters = listOf(
                    PhpParameterMeta("pattern", 0),
                    PhpParameterMeta("subject", 1),
                    PhpParameterMeta("limit", 2, isOptional = true, hasDefault = true, defaultValue = PhpValue.PhpInt(-1L)),
                    PhpParameterMeta("count", 3, isOptional = true, hasDefault = true, defaultValue = PhpValue.PhpNull, byRef = true),
                    PhpParameterMeta("flags", 4, isOptional = true, hasDefault = true, defaultValue = PhpValue.PhpInt(0L))
                )
            ) { ctx, args ->
                val map = args.getOrNull(0)?.get() as? PhpValue.PhpArray ?: return@PhpFunction PhpValue.PhpNull
                var subj = args.getOrNull(1)?.get() ?: PhpValue.PhpNull
                val limit = args.getOrNull(2)?.get()?.toPhpInt()?.toInt() ?: -1
                val countRef = args.getOrNull(3)
                val flags = args.getOrNull(4)?.get()?.toPhpInt()?.toInt() ?: 0
                var totalCount = 0L
                for ((patKey, cbVal) in map.entriesList()) {
                    val cVar = PhpVariableCell(PhpValue.PhpInt(0L))
                    subj = pregReplaceCallbackImpl(
                        ctx,
                        listOf(
                            PhpLiteralCell(PhpValue.PhpString.fromString(patKey.toString())),
                            PhpLiteralCell(cbVal),
                            PhpLiteralCell(subj),
                            PhpLiteralCell(PhpValue.PhpInt(limit.toLong())),
                            cVar,
                            PhpLiteralCell(PhpValue.PhpInt(flags.toLong()))
                        ),
                        precompiled = false
                    )
                    totalCount += cVar.get().toPhpInt()
                }
                countRef?.set(PhpValue.PhpInt(totalCount))
                subj
            }
        )

        registerFunction(
            "preg_split",
            PhpFunction("preg_split", astOptimizer = pregSplitAstOpt()) { ctx, args ->
                pregSplitImpl(ctx, args, precompiled = false)
            }
        )
        registerFunction(
            "__kphp_pcre_split_precompiled",
            PhpFunction("__kphp_pcre_split_precompiled") { ctx, args ->
                pregSplitImpl(ctx, args, precompiled = true)
            }
        )

        registerFunction(
            "preg_quote",
            PhpFunction("preg_quote", astOptimizer = pregQuoteAstOpt()) { ctx, args ->
                val str = (args.getOrNull(0)?.get() ?: PhpValue.PhpString.EMPTY).toPhpString(ctx)
                val delim = args.getOrNull(1)?.get()?.takeIf { it !is PhpValue.PhpNull }?.toPhpString(ctx)?.firstOrNull()
                PhpValue.PhpString.fromString(quoteRegex(str, delim))
            }
        )

        registerFunction("preg_grep", PhpFunction("preg_grep") { ctx, args ->
            pregGrepImpl(ctx, args, precompiled = false)
        })
        registerFunction("__kphp_pcre_grep_precompiled", PhpFunction("__kphp_pcre_grep_precompiled") { ctx, args ->
            pregGrepImpl(ctx, args, precompiled = true)
        })

        registerFunction("preg_last_error", PhpFunction("preg_last_error") { ctx, _ ->
            PhpValue.PhpInt(getLastError(ctx).toLong())
        })

        registerFunction("preg_last_error_msg", PhpFunction("preg_last_error_msg") { ctx, _ ->
            val msg = when (getLastError(ctx)) {
                PREG_NO_ERROR -> "No error"
                PREG_INTERNAL_ERROR -> "Internal error"
                PREG_BACKTRACK_LIMIT_ERROR -> "Backtrack limit exhausted"
                PREG_RECURSION_LIMIT_ERROR -> "Recursion limit exhausted"
                PREG_BAD_UTF8_ERROR -> "Malformed UTF-8 characters, possibly incorrectly encoded"
                PREG_JIT_STACKLIMIT_ERROR -> "JIT stack limit exhausted"
                else -> "Unknown error"
            }
            PhpValue.PhpString.fromString(msg)
        })
    }

    private fun pregQuoteAstOpt(): PhpAstOptFun = PhpAstOptFun { _, args ->
        if (args.isEmpty() || args.size > 2) return@PhpAstOptFun PhpOptResult.Leave
        val str = (args[0] as? PhpCompileTimeValue.StrVal)?.value ?: return@PhpAstOptFun PhpOptResult.Leave
        val delimArg = args.getOrNull(1)
        val delim = when (delimArg) {
            null, PhpCompileTimeValue.NullVal -> null
            is PhpCompileTimeValue.StrVal -> delimArg.value.firstOrNull()
            else -> return@PhpAstOptFun PhpOptResult.Leave
        }
        PhpOptResult.Value(PhpCompileTimeValue.StrVal(quoteRegex(str, delim)))
    }

    private fun pregMatchAstOpt(matchAll: Boolean): PhpAstOptFun = PhpAstOptFun { _, args ->
        if (args.size != 2) return@PhpAstOptFun PhpOptResult.Leave
        val pat = (args[0] as? PhpCompileTimeValue.StrVal)?.value ?: return@PhpAstOptFun PhpOptResult.Leave
        val subj = (args[1] as? PhpCompileTimeValue.StrVal)?.value ?: return@PhpAstOptFun PhpOptResult.Leave
        val compiled = try {
            patternCache.getOrCompile(pat)
        } catch (_: PcreCompiler.PcreCompileException) {
            return@PhpAstOptFun PhpOptResult.Leave
        }
        try {
            val matcher = PcreMatcher(compiled, subj.encodeToByteArray())
            val res = if (matchAll) matcher.findAll(0).size.toLong() else if (matcher.find(0) != null) 1L else 0L
            PhpOptResult.Value(PhpCompileTimeValue.IntVal(res))
        } catch (t: Throwable) {
            if (t is CancellationException || t is Error || t is PhpExitSignal) throw t
            PhpOptResult.Leave
        }
    }

    private fun pregReplaceAstOpt(filterOnly: Boolean): PhpAstOptFun = PhpAstOptFun { _, args ->
        if (args.size !in 3..4) return@PhpAstOptFun PhpOptResult.Leave
        val pat = (args[0] as? PhpCompileTimeValue.StrVal)?.value ?: return@PhpAstOptFun PhpOptResult.Leave
        val rep = (args[1] as? PhpCompileTimeValue.StrVal)?.value ?: return@PhpAstOptFun PhpOptResult.Leave
        val subj = (args[2] as? PhpCompileTimeValue.StrVal)?.value ?: return@PhpAstOptFun PhpOptResult.Leave
        val limit = if (args.size == 4) {
            (args[3] as? PhpCompileTimeValue.IntVal)?.value?.toInt() ?: return@PhpAstOptFun PhpOptResult.Leave
        } else -1
        val compiled = try {
            patternCache.getOrCompile(pat)
        } catch (_: PcreCompiler.PcreCompileException) {
            return@PhpAstOptFun PhpOptResult.Leave
        }
        val outcome = try {
            replaceBytes(compiled, rep, subj.encodeToByteArray(), limit)
        } catch (t: Throwable) {
            if (t is CancellationException || t is Error || t is PhpExitSignal) throw t
            return@PhpAstOptFun PhpOptResult.Leave
        }
        if (filterOnly && !outcome.anyMatched) {
            PhpOptResult.Value(PhpCompileTimeValue.NullVal)
        } else {
            PhpOptResult.Value(PhpCompileTimeValue.StrVal(outcome.bytes.decodeToString()))
        }
    }

    private fun pregSplitAstOpt(): PhpAstOptFun = PhpAstOptFun { _, args ->
        if (args.size !in 2..4) return@PhpAstOptFun PhpOptResult.Leave
        val pat = (args[0] as? PhpCompileTimeValue.StrVal)?.value ?: return@PhpAstOptFun PhpOptResult.Leave
        val subj = (args[1] as? PhpCompileTimeValue.StrVal)?.value ?: return@PhpAstOptFun PhpOptResult.Leave
        val limit = if (args.size >= 3) {
            (args[2] as? PhpCompileTimeValue.IntVal)?.value?.toInt() ?: return@PhpAstOptFun PhpOptResult.Leave
        } else -1
        val flags = if (args.size >= 4) {
            (args[3] as? PhpCompileTimeValue.IntVal)?.value?.toInt() ?: return@PhpAstOptFun PhpOptResult.Leave
        } else 0
        if ((flags and PREG_SPLIT_OFFSET_CAPTURE) != 0) return@PhpAstOptFun PhpOptResult.Leave
        val compiled = try {
            patternCache.getOrCompile(pat)
        } catch (_: PcreCompiler.PcreCompileException) {
            return@PhpAstOptFun PhpOptResult.Leave
        }
        val chunks = try {
            splitBytes(compiled, subj.encodeToByteArray(), limit, flags)
        } catch (t: Throwable) {
            if (t is CancellationException || t is Error || t is PhpExitSignal) throw t
            return@PhpAstOptFun PhpOptResult.Leave
        }
        val map = LinkedHashMap<PhpCompileTimeValue.ArrayKey, PhpCompileTimeValue>(chunks.size)
        chunks.forEachIndexed { idx, (bytes, _) ->
            map[PhpCompileTimeValue.IntKey(idx.toLong())] = PhpCompileTimeValue.StrVal(bytes.decodeToString())
        }
        PhpOptResult.Value(PhpCompileTimeValue.ArrayVal(map))
    }

    private fun setLastError(ctx: PhpContext, code: Int) {
        ctx.internalVars[LAST_ERR_KEY] = code
    }

    private fun getLastError(ctx: PhpContext): Int = (ctx.internalVars[LAST_ERR_KEY] as? Int) ?: PREG_NO_ERROR

    private fun compileOrError(ctx: PhpContext, raw: String): PcrePattern? {
        return try {
            patternCache.getOrCompile(raw)
        } catch (e: PcreCompiler.PcreCompileException) {
            setLastError(ctx, PREG_INTERNAL_ERROR)
            ctx.triggerError("preg_match(): ${e.message}", PhpError.E_WARNING)
            null
        }
    }

    private fun resolvePrecompiledPattern(ctx: PhpContext, arg: PhpValue?): PcrePattern? {
        if (arg is PhpValue.PhpObject) {
            val pat = arg.nativeData as? PcrePattern
            if (pat != null) return pat
        }
        if (arg is PhpValue.PhpArray) {
            val raw = arg["rawPattern"]?.toPhpString(ctx)
            if (raw != null) return compileOrError(ctx, raw)
        }
        return compileOrError(ctx, (arg ?: PhpValue.PhpString.EMPTY).toPhpString(ctx))
    }

    private fun buildCaptureArray(pattern: PcrePattern, match: PcreMatcher.PcreMatch, flags: Int): PhpValue.PhpArray {
        val offsetCap = (flags and PREG_OFFSET_CAPTURE) != 0
        val unmatchedNull = (flags and PREG_UNMATCHED_AS_NULL) != 0
        val out = PhpValue.PhpArray()

        fun formatSlot(bytes: ByteArray?, startByte: Int): PhpValue {
            val content: PhpValue = if (bytes == null) {
                if (unmatchedNull) PhpValue.PhpNull else PhpValue.PhpString.EMPTY
            } else {
                PhpValue.PhpString.fromBytes(bytes)
            }
            return if (offsetCap) {
                PhpValue.PhpArray.listOf(content, PhpValue.PhpInt(if (bytes == null) -1L else startByte.toLong()))
            } else {
                content
            }
        }

        var maxMatchedGroup = 0
        for (i in 0..pattern.groupCount) {
            if (match.groups.getOrNull(i) != null) maxMatchedGroup = i
        }
        val emitUpTo = if (unmatchedNull) pattern.groupCount else maxMatchedGroup

        for (i in 0..pattern.groupCount) {
            val bytes = match.groupBytes(i)
            val start = match.groupByteStart(i)
            val groupName = pattern.groupNames[i]
            if (groupName != null && (i <= emitUpTo || unmatchedNull)) {
                out[groupName] = formatSlot(bytes, start)
            }
            if (i <= emitUpTo) {
                out[i.toLong()] = formatSlot(bytes, start)
            }
        }
        return out
    }

    private fun pregMatchImpl(
        ctx: PhpContext,
        args: List<PhpReference>,
        matchAll: Boolean,
        precompiled: Boolean
    ): PhpValue {
        val patArg = args.getOrNull(0)?.get()
        val subjBytes = (args.getOrNull(1)?.get() ?: PhpValue.PhpString.EMPTY).toPhpBytes()
        val matchesRef = args.getOrNull(2)
        val flags = args.getOrNull(3)?.get()?.toPhpInt()?.toInt() ?: if (matchAll) PREG_PATTERN_ORDER else 0
        val offset = args.getOrNull(4)?.get()?.toPhpInt()?.toInt() ?: 0

        val compiled = if (precompiled) {
            resolvePrecompiledPattern(ctx, patArg)
        } else {
            compileOrError(ctx, (patArg ?: PhpValue.PhpString.EMPTY).toPhpString(ctx))
        } ?: run {
            matchesRef?.set(PhpValue.PhpArray())
            return PhpValue.PhpBool.FALSE
        }

        return try {
            val matcher = PcreMatcher(compiled, subjBytes)
            if (!matchAll) {
                val m = matcher.find(offset)
                val outArr = if (m != null) buildCaptureArray(compiled, m, flags) else PhpValue.PhpArray()
                matchesRef?.set(outArr)
                setLastError(ctx, PREG_NO_ERROR)
                PhpValue.PhpInt(if (m != null) 1L else 0L)
            } else {
                val all = matcher.findAll(offset)
                val setOrder = (flags and PREG_SET_ORDER) != 0
                val outArr = PhpValue.PhpArray()
                if (setOrder) {
                    for (m in all) {
                        outArr.append(buildCaptureArray(compiled, m, flags))
                    }
                } else {
                    val columns = LinkedHashMap<PhpValue.PhpArray.Key, PhpValue.PhpArray>()
                    for (i in 0..compiled.groupCount) {
                        val gName = compiled.groupNames[i]
                        if (gName != null) columns[PhpValue.PhpArray.StrKey(gName)] = PhpValue.PhpArray()
                        columns[PhpValue.PhpArray.IntKey(i.toLong())] = PhpValue.PhpArray()
                    }
                    val offsetCap = (flags and PREG_OFFSET_CAPTURE) != 0
                    val unmatchedNull = (flags and PREG_UNMATCHED_AS_NULL) != 0
                    for (m in all) {
                        for (i in 0..compiled.groupCount) {
                            val b = m.groupBytes(i)
                            val st = m.groupByteStart(i)
                            val content: PhpValue = if (b == null) {
                                if (unmatchedNull) PhpValue.PhpNull else PhpValue.PhpString.EMPTY
                            } else {
                                PhpValue.PhpString.fromBytes(b)
                            }
                            val slotVal = if (offsetCap) {
                                PhpValue.PhpArray.listOf(content, PhpValue.PhpInt(if (b == null) -1L else st.toLong()))
                            } else {
                                content
                            }
                            compiled.groupNames[i]?.let { gn ->
                                columns[PhpValue.PhpArray.StrKey(gn)]?.append(slotVal)
                            }
                            columns[PhpValue.PhpArray.IntKey(i.toLong())]?.append(slotVal)
                        }
                    }
                    for ((k, col) in columns) {
                        outArr[k] = col
                    }
                }
                matchesRef?.set(outArr)
                setLastError(ctx, PREG_NO_ERROR)
                PhpValue.PhpInt(all.size.toLong())
            }
        } catch (_: PcreMatcher.BadUtf8Exception) {
            setLastError(ctx, PREG_BAD_UTF8_ERROR)
            matchesRef?.set(PhpValue.PhpArray())
            PhpValue.PhpBool.FALSE
        } catch (_: PcreMatcher.BacktrackLimitExceededException) {
            setLastError(ctx, PREG_BACKTRACK_LIMIT_ERROR)
            matchesRef?.set(PhpValue.PhpArray())
            PhpValue.PhpBool.FALSE
        }
    }

    private fun pregReplaceImpl(
        ctx: PhpContext,
        args: List<PhpReference>,
        filterOnly: Boolean,
        precompiled: Boolean
    ): PhpValue {
        val patArg = args.getOrNull(0)?.get() ?: PhpValue.PhpNull
        val repArg = args.getOrNull(1)?.get() ?: PhpValue.PhpString.EMPTY
        val subjArg = args.getOrNull(2)?.get() ?: PhpValue.PhpNull
        val limit = args.getOrNull(3)?.get()?.toPhpInt()?.toInt() ?: -1
        val countRef = args.getOrNull(4)

        val compiledPatterns: List<PcrePattern> = if (precompiled) {
            listOf(resolvePrecompiledPattern(ctx, patArg) ?: return PhpValue.PhpNull)
        } else if (patArg is PhpValue.PhpArray) {
            patArg.values().map { compileOrError(ctx, it.toPhpString(ctx)) ?: return PhpValue.PhpNull }
        } else {
            listOf(compileOrError(ctx, patArg.toPhpString(ctx)) ?: return PhpValue.PhpNull)
        }
        val replacements = if (repArg is PhpValue.PhpArray) {
            repArg.values().map { it.toPhpString(ctx) }
        } else {
            listOf(repArg.toPhpString(ctx))
        }

        var totalReplacements = 0L
        fun replaceOneSubject(subjBytes: ByteArray): Pair<ByteArray, Boolean>? {
            var current = subjBytes
            var anyMatched = false
            for (idx in compiledPatterns.indices) {
                val repStr = replacements.getOrNull(idx) ?: ""
                val outcome = try {
                    replaceBytes(compiledPatterns[idx], repStr, current, limit)
                } catch (_: PcreMatcher.BadUtf8Exception) {
                    setLastError(ctx, PREG_BAD_UTF8_ERROR)
                    return null
                } catch (_: PcreMatcher.BacktrackLimitExceededException) {
                    setLastError(ctx, PREG_BACKTRACK_LIMIT_ERROR)
                    return null
                }
                if (outcome.anyMatched) {
                    anyMatched = true
                    totalReplacements += outcome.replacementCount
                    current = outcome.bytes
                }
            }
            setLastError(ctx, PREG_NO_ERROR)
            return current to anyMatched
        }

        val result = if (subjArg is PhpValue.PhpArray) {
            val out = PhpValue.PhpArray()
            for ((k, v) in subjArg.entriesList()) {
                val res = replaceOneSubject(v.toPhpBytes()) ?: return PhpValue.PhpNull
                if (!filterOnly || res.second) {
                    out[k] = PhpValue.PhpString.fromBytes(res.first)
                }
            }
            out
        } else {
            val res = replaceOneSubject(subjArg.toPhpBytes()) ?: return PhpValue.PhpNull
            if (filterOnly && !res.second) PhpValue.PhpNull else PhpValue.PhpString.fromBytes(res.first)
        }
        countRef?.set(PhpValue.PhpInt(totalReplacements))
        return result
    }

    private fun pregReplaceCallbackImpl(
        ctx: PhpContext,
        args: List<PhpReference>,
        precompiled: Boolean
    ): PhpValue {
        val patArg = args.getOrNull(0)?.get() ?: PhpValue.PhpNull
        val callback = args.getOrNull(1)?.get() ?: PhpValue.PhpNull
        val subjArg = args.getOrNull(2)?.get() ?: PhpValue.PhpNull
        val limit = args.getOrNull(3)?.get()?.toPhpInt()?.toInt() ?: -1
        val countRef = args.getOrNull(4)
        val flags = args.getOrNull(5)?.get()?.toPhpInt()?.toInt() ?: 0

        val compiledPatterns: List<PcrePattern> = if (precompiled) {
            listOf(resolvePrecompiledPattern(ctx, patArg) ?: return PhpValue.PhpNull)
        } else if (patArg is PhpValue.PhpArray) {
            patArg.values().map { compileOrError(ctx, it.toPhpString(ctx)) ?: return PhpValue.PhpNull }
        } else {
            listOf(compileOrError(ctx, patArg.toPhpString(ctx)) ?: return PhpValue.PhpNull)
        }
        var totalReplacements = 0L

        fun replaceOne(subjBytes: ByteArray): ByteArray? {
            var current = subjBytes
            for (compiled in compiledPatterns) {
                val matches = try {
                    PcreMatcher(compiled, current).findAll(0)
                } catch (_: PcreMatcher.BadUtf8Exception) {
                    setLastError(ctx, PREG_BAD_UTF8_ERROR)
                    return null
                } catch (_: PcreMatcher.BacktrackLimitExceededException) {
                    setLastError(ctx, PREG_BACKTRACK_LIMIT_ERROR)
                    return null
                }
                if (matches.isEmpty()) continue
                val applied = if (limit >= 0 && matches.size > limit) matches.take(limit) else matches
                if (applied.isEmpty()) continue
                totalReplacements += applied.size
                val out = ArrayList<Byte>(current.size)
                var lastByte = 0
                for (m in applied) {
                    for (b in lastByte until m.startByte) out.add(current[b])
                    val capArr = buildCaptureArray(compiled, m, flags)
                    val repVal = ctx.callCallable(callback, listOf(PhpLiteralCell(capArr)))
                    val repBytes = repVal.toPhpString(ctx).encodeToByteArray()
                    for (b in repBytes) out.add(b)
                    lastByte = m.endByte
                }
                for (b in lastByte until current.size) out.add(current[b])
                current = out.toByteArray()
            }
            setLastError(ctx, PREG_NO_ERROR)
            return current
        }

        val result = if (subjArg is PhpValue.PhpArray) {
            val out = PhpValue.PhpArray()
            for ((k, v) in subjArg.entriesList()) {
                val replaced = replaceOne(v.toPhpBytes()) ?: return PhpValue.PhpNull
                out[k] = PhpValue.PhpString.fromBytes(replaced)
            }
            out
        } else {
            val replaced = replaceOne(subjArg.toPhpBytes()) ?: return PhpValue.PhpNull
            PhpValue.PhpString.fromBytes(replaced)
        }
        countRef?.set(PhpValue.PhpInt(totalReplacements))
        return result
    }

    private fun pregSplitImpl(
        ctx: PhpContext,
        args: List<PhpReference>,
        precompiled: Boolean
    ): PhpValue {
        val patArg = args.getOrNull(0)?.get()
        val subjBytes = (args.getOrNull(1)?.get() ?: PhpValue.PhpString.EMPTY).toPhpBytes()
        val limit = args.getOrNull(2)?.get()?.toPhpInt()?.toInt() ?: -1
        val flags = args.getOrNull(3)?.get()?.toPhpInt()?.toInt() ?: 0
        val offsetCap = (flags and PREG_SPLIT_OFFSET_CAPTURE) != 0

        val compiled = if (precompiled) {
            resolvePrecompiledPattern(ctx, patArg)
        } else {
            compileOrError(ctx, (patArg ?: PhpValue.PhpString.EMPTY).toPhpString(ctx))
        } ?: return PhpValue.PhpBool.FALSE

        val chunks = try {
            splitBytes(compiled, subjBytes, limit, flags)
        } catch (_: PcreMatcher.BadUtf8Exception) {
            setLastError(ctx, PREG_BAD_UTF8_ERROR)
            return PhpValue.PhpBool.FALSE
        } catch (_: PcreMatcher.BacktrackLimitExceededException) {
            setLastError(ctx, PREG_BACKTRACK_LIMIT_ERROR)
            return PhpValue.PhpBool.FALSE
        }
        setLastError(ctx, PREG_NO_ERROR)

        val out = PhpValue.PhpArray()
        for ((bytes, off) in chunks) {
            val s = PhpValue.PhpString.fromBytes(bytes)
            if (offsetCap) {
                out.append(PhpValue.PhpArray.listOf(s, PhpValue.PhpInt(off.toLong())))
            } else {
                out.append(s)
            }
        }
        return out
    }

    private fun pregGrepImpl(
        ctx: PhpContext,
        args: List<PhpReference>,
        precompiled: Boolean
    ): PhpValue {
        val patArg = args.getOrNull(0)?.get()
        val input = args.getOrNull(1)?.get() as? PhpValue.PhpArray ?: return PhpValue.PhpArray()
        val flags = args.getOrNull(2)?.get()?.toPhpInt()?.toInt() ?: 0
        val invert = (flags and PREG_GREP_INVERT) != 0
        val compiled = if (precompiled) {
            resolvePrecompiledPattern(ctx, patArg)
        } else {
            compileOrError(ctx, (patArg ?: PhpValue.PhpString.EMPTY).toPhpString(ctx))
        } ?: return PhpValue.PhpBool.FALSE

        val out = PhpValue.PhpArray()
        for ((k, v) in input.entriesList()) {
            val bytes = v.toPhpBytes()
            val matched = try {
                PcreMatcher(compiled, bytes).find(0) != null
            } catch (_: PcreMatcher.BadUtf8Exception) {
                setLastError(ctx, PREG_BAD_UTF8_ERROR)
                return PhpValue.PhpBool.FALSE
            } catch (_: PcreMatcher.BacktrackLimitExceededException) {
                setLastError(ctx, PREG_BACKTRACK_LIMIT_ERROR)
                return PhpValue.PhpBool.FALSE
            }
            if (matched != invert) {
                out[k] = v
            }
        }
        setLastError(ctx, PREG_NO_ERROR)
        return out
    }
}

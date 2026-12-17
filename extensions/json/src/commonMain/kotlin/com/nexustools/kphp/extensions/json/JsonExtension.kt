package com.nexustools.kphp.extensions.json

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
import com.nexustools.kphp.runtime.PhpClassMeta
import com.nexustools.kphp.runtime.PhpContext
import com.nexustools.kphp.runtime.PhpEngine
import com.nexustools.kphp.runtime.PhpExtension
import com.nexustools.kphp.runtime.PhpFunction
import com.nexustools.kphp.runtime.PhpLiteralCell
import com.nexustools.kphp.runtime.PhpParameterMeta
import com.nexustools.kphp.runtime.PhpValue

/**
 * PHP `json` extension providing RFC 8259 `json_encode`, `json_decode`, `json_validate`,
 * `json_last_error`, `json_last_error_msg`, `JsonSerializable`, `JsonException`, and
 * [JsonIrOptimizationPass].
 */
class JsonExtension : PhpExtension(), KphpExtensionProvider, KphpOptimizingExtension {
    override val name: String = "json"

    override val descriptor: KphpExtensionDescriptor = KphpExtensionDescriptor(
        name = "json",
        version = PhpEngine.VERSION,
        description = "RFC 8259 JSON encoder/decoder extension"
    )

    companion object {
        const val ARTIFACT_KIND_PLAN: String = "kphp.json.plan"
    }

    override fun registerOptimizations(registrar: KphpOptimizationRegistrar) {
        registrar.registerIrPass(JsonIrOptimizationPass())
        registrar.registerArtifactMaterializer(
            ARTIFACT_KIND_PLAN,
            KphpArtifactMaterializer { descriptor, _ ->
                val p = descriptor.payload
                JsonCodecPlan(
                    operation = p["operation"]?.toString() ?: "json_encode",
                    flags = (p["flags"] as? Number)?.toInt() ?: 0,
                    maxDepth = (p["maxDepth"] as? Number)?.toInt() ?: 512,
                    associative = p["associative"] as? Boolean
                )
            }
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

        registrar.registerFunctionEffects("json_last_error", readOnlyLeaf)
        registrar.registerFunctionEffects("json_last_error_msg", readOnlyLeaf)
        for (fnName in listOf(
            "json_encode", "json_decode", "json_validate",
            "__kphp_json_encode_planned", "__kphp_json_decode_planned", "__kphp_json_validate_planned"
        )) {
            registrar.registerFunctionEffects(fnName, noThrowLeaf)
        }

        registrar.registerPureIntrinsicEvaluator("json_encode", DynamoPureIntrinsicEvaluator { _, args ->
            if (args.isEmpty() || args.size > 3) return@DynamoPureIntrinsicEvaluator DynamoConstantEvalResult.Leave
            val phpVal = rawToPhpScalar(args[0]) ?: return@DynamoPureIntrinsicEvaluator DynamoConstantEvalResult.Leave
            val flags = (args.getOrNull(1) as? Number)?.toInt() ?: 0
            val depth = (args.getOrNull(2) as? Number)?.toInt() ?: 512
            val encoded = JsonCodec.encodeConstantOrNull(phpVal, flags, depth)
                ?: return@DynamoPureIntrinsicEvaluator DynamoConstantEvalResult.Leave
            DynamoConstantEvalResult.Value(encoded)
        })

        registrar.registerPureIntrinsicEvaluator("json_decode", DynamoPureIntrinsicEvaluator { _, args ->
            if (args.isEmpty() || args.size > 4) return@DynamoPureIntrinsicEvaluator DynamoConstantEvalResult.Leave
            val raw = args[0] as? String ?: return@DynamoPureIntrinsicEvaluator DynamoConstantEvalResult.Leave
            val assoc = args.getOrNull(1) as? Boolean
            val depth = (args.getOrNull(2) as? Number)?.toInt() ?: 512
            val flags = (args.getOrNull(3) as? Number)?.toInt() ?: 0
            val decoded = JsonCodec.decodeConstantOrNull(raw, assoc, depth, flags)
                ?: return@DynamoPureIntrinsicEvaluator DynamoConstantEvalResult.Leave
            when (decoded) {
                PhpValue.PhpNull -> DynamoConstantEvalResult.Value(null)
                is PhpValue.PhpBool -> DynamoConstantEvalResult.Value(decoded.value)
                is PhpValue.PhpInt -> DynamoConstantEvalResult.Value(decoded.value)
                is PhpValue.PhpFloat -> DynamoConstantEvalResult.Value(decoded.value)
                is PhpValue.PhpString -> DynamoConstantEvalResult.Value(decoded.asUtf8String())
                else -> DynamoConstantEvalResult.Leave
            }
        })

        registrar.registerPureIntrinsicEvaluator("json_validate", DynamoPureIntrinsicEvaluator { _, args ->
            if (args.isEmpty() || args.size > 3) return@DynamoPureIntrinsicEvaluator DynamoConstantEvalResult.Leave
            val raw = args[0] as? String ?: return@DynamoPureIntrinsicEvaluator DynamoConstantEvalResult.Leave
            val depth = (args.getOrNull(1) as? Number)?.toInt() ?: 512
            val flags = (args.getOrNull(2) as? Number)?.toInt() ?: 0
            val valid = JsonCodec.validateConstantOrNull(raw, depth, flags)
                ?: return@DynamoPureIntrinsicEvaluator DynamoConstantEvalResult.Leave
            DynamoConstantEvalResult.Value(valid)
        })

        registrar.registerAstOptFun("json_encode", jsonEncodeAstOpt())
        registrar.registerAstOptFun("json_decode", jsonDecodeAstOpt())
        registrar.registerAstOptFun("json_validate", jsonValidateAstOpt())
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
        registerConstant("JSON_ERROR_NONE", PhpValue.PhpInt(JsonCodec.JSON_ERROR_NONE.toLong()))
        registerConstant("JSON_ERROR_DEPTH", PhpValue.PhpInt(JsonCodec.JSON_ERROR_DEPTH.toLong()))
        registerConstant("JSON_ERROR_STATE_MISMATCH", PhpValue.PhpInt(JsonCodec.JSON_ERROR_STATE_MISMATCH.toLong()))
        registerConstant("JSON_ERROR_CTRL_CHAR", PhpValue.PhpInt(JsonCodec.JSON_ERROR_CTRL_CHAR.toLong()))
        registerConstant("JSON_ERROR_SYNTAX", PhpValue.PhpInt(JsonCodec.JSON_ERROR_SYNTAX.toLong()))
        registerConstant("JSON_ERROR_UTF8", PhpValue.PhpInt(JsonCodec.JSON_ERROR_UTF8.toLong()))
        registerConstant("JSON_ERROR_RECURSION", PhpValue.PhpInt(JsonCodec.JSON_ERROR_RECURSION.toLong()))
        registerConstant("JSON_ERROR_INF_OR_NAN", PhpValue.PhpInt(JsonCodec.JSON_ERROR_INF_OR_NAN.toLong()))
        registerConstant("JSON_ERROR_UNSUPPORTED_TYPE", PhpValue.PhpInt(JsonCodec.JSON_ERROR_UNSUPPORTED_TYPE.toLong()))
        registerConstant("JSON_ERROR_INVALID_PROPERTY_NAME", PhpValue.PhpInt(JsonCodec.JSON_ERROR_INVALID_PROPERTY_NAME.toLong()))
        registerConstant("JSON_ERROR_UTF16", PhpValue.PhpInt(JsonCodec.JSON_ERROR_UTF16.toLong()))

        registerConstant("JSON_HEX_TAG", PhpValue.PhpInt(JsonCodec.JSON_HEX_TAG.toLong()))
        registerConstant("JSON_HEX_AMP", PhpValue.PhpInt(JsonCodec.JSON_HEX_AMP.toLong()))
        registerConstant("JSON_HEX_APOS", PhpValue.PhpInt(JsonCodec.JSON_HEX_APOS.toLong()))
        registerConstant("JSON_HEX_QUOT", PhpValue.PhpInt(JsonCodec.JSON_HEX_QUOT.toLong()))
        registerConstant("JSON_FORCE_OBJECT", PhpValue.PhpInt(JsonCodec.JSON_FORCE_OBJECT.toLong()))
        registerConstant("JSON_NUMERIC_CHECK", PhpValue.PhpInt(JsonCodec.JSON_NUMERIC_CHECK.toLong()))
        registerConstant("JSON_UNESCAPED_SLASHES", PhpValue.PhpInt(JsonCodec.JSON_UNESCAPED_SLASHES.toLong()))
        registerConstant("JSON_PRETTY_PRINT", PhpValue.PhpInt(JsonCodec.JSON_PRETTY_PRINT.toLong()))
        registerConstant("JSON_UNESCAPED_UNICODE", PhpValue.PhpInt(JsonCodec.JSON_UNESCAPED_UNICODE.toLong()))
        registerConstant("JSON_PARTIAL_OUTPUT_ON_ERROR", PhpValue.PhpInt(JsonCodec.JSON_PARTIAL_OUTPUT_ON_ERROR.toLong()))
        registerConstant("JSON_PRESERVE_ZERO_FRACTION", PhpValue.PhpInt(JsonCodec.JSON_PRESERVE_ZERO_FRACTION.toLong()))
        registerConstant("JSON_UNESCAPED_LINE_TERMINATORS", PhpValue.PhpInt(JsonCodec.JSON_UNESCAPED_LINE_TERMINATORS.toLong()))
        registerConstant("JSON_OBJECT_AS_ARRAY", PhpValue.PhpInt(JsonCodec.JSON_OBJECT_AS_ARRAY.toLong()))
        registerConstant("JSON_INVALID_UTF8_IGNORE", PhpValue.PhpInt(JsonCodec.JSON_INVALID_UTF8_IGNORE.toLong()))
        registerConstant("JSON_INVALID_UTF8_SUBSTITUTE", PhpValue.PhpInt(JsonCodec.JSON_INVALID_UTF8_SUBSTITUTE.toLong()))
        registerConstant("JSON_THROW_ON_ERROR", PhpValue.PhpInt(JsonCodec.JSON_THROW_ON_ERROR.toLong()))

        val exceptionMeta = engine.classes["exception"]
        registerClass(PhpClassMeta(name = "JsonException", parentClass = exceptionMeta))

        registerFunction(
            "json_encode",
            PhpFunction(
                name = "json_encode",
                parameters = listOf(
                    PhpParameterMeta("value", 0),
                    PhpParameterMeta("flags", 1, isOptional = true, hasDefault = true, defaultValue = PhpValue.PhpInt(0L)),
                    PhpParameterMeta("depth", 2, isOptional = true, hasDefault = true, defaultValue = PhpValue.PhpInt(512L))
                ),
                astOptimizer = jsonEncodeAstOpt()
            ) { ctx, args ->
                val value = args.getOrNull(0)?.get() ?: PhpValue.PhpNull
                val flags = args.getOrNull(1)?.get()?.toPhpInt()?.toInt() ?: 0
                val depth = args.getOrNull(2)?.get()?.toPhpInt()?.toInt() ?: 512
                JsonCodec.encode(ctx, value, flags, depth)
            }
        )

        registerFunction(
            "__kphp_json_encode_planned",
            PhpFunction(
                name = "__kphp_json_encode_planned",
                parameters = listOf(PhpParameterMeta("plan", 0), PhpParameterMeta("value", 1))
            ) { ctx, args ->
                val plan = extractPlan(ctx, args.getOrNull(0)?.get(), defaultOp = "json_encode")
                val value = args.getOrNull(1)?.get() ?: PhpValue.PhpNull
                JsonCodec.encode(ctx, value, plan.flags, plan.maxDepth)
            }
        )

        registerFunction(
            "json_decode",
            PhpFunction(
                name = "json_decode",
                parameters = listOf(
                    PhpParameterMeta("json", 0),
                    PhpParameterMeta("associative", 1, isOptional = true, hasDefault = true, defaultValue = PhpValue.PhpNull),
                    PhpParameterMeta("depth", 2, isOptional = true, hasDefault = true, defaultValue = PhpValue.PhpInt(512L)),
                    PhpParameterMeta("flags", 3, isOptional = true, hasDefault = true, defaultValue = PhpValue.PhpInt(0L))
                ),
                astOptimizer = jsonDecodeAstOpt()
            ) { ctx, args ->
                val jsonArg = args.getOrNull(0)?.get() ?: PhpValue.PhpString.EMPTY
                val phpStr = if (jsonArg is PhpValue.PhpString) jsonArg else PhpValue.PhpString.fromString(jsonArg.toPhpString(ctx))
                val assocArg = args.getOrNull(1)?.get()
                val assoc = if (assocArg == null || assocArg is PhpValue.PhpNull) null else assocArg.isTruthy()
                val depth = args.getOrNull(2)?.get()?.toPhpInt()?.toInt() ?: 512
                val flags = args.getOrNull(3)?.get()?.toPhpInt()?.toInt() ?: 0
                JsonCodec.decode(ctx, phpStr, assoc, depth, flags)
            }
        )

        registerFunction(
            "__kphp_json_decode_planned",
            PhpFunction(
                name = "__kphp_json_decode_planned",
                parameters = listOf(PhpParameterMeta("plan", 0), PhpParameterMeta("json", 1))
            ) { ctx, args ->
                val plan = extractPlan(ctx, args.getOrNull(0)?.get(), defaultOp = "json_decode")
                val jsonArg = args.getOrNull(1)?.get() ?: PhpValue.PhpString.EMPTY
                val phpStr = if (jsonArg is PhpValue.PhpString) jsonArg else PhpValue.PhpString.fromString(jsonArg.toPhpString(ctx))
                JsonCodec.decode(ctx, phpStr, plan.associative, plan.maxDepth, plan.flags)
            }
        )

        registerFunction(
            "json_validate",
            PhpFunction(
                name = "json_validate",
                parameters = listOf(
                    PhpParameterMeta("json", 0),
                    PhpParameterMeta("depth", 1, isOptional = true, hasDefault = true, defaultValue = PhpValue.PhpInt(512L)),
                    PhpParameterMeta("flags", 2, isOptional = true, hasDefault = true, defaultValue = PhpValue.PhpInt(0L))
                ),
                astOptimizer = jsonValidateAstOpt()
            ) { ctx, args ->
                val jsonArg = args.getOrNull(0)?.get() ?: PhpValue.PhpString.EMPTY
                val phpStr = if (jsonArg is PhpValue.PhpString) jsonArg else PhpValue.PhpString.fromString(jsonArg.toPhpString(ctx))
                val depth = args.getOrNull(1)?.get()?.toPhpInt()?.toInt() ?: 512
                val flags = args.getOrNull(2)?.get()?.toPhpInt()?.toInt() ?: 0
                PhpValue.PhpBool.of(JsonCodec.validate(ctx, phpStr, depth, flags))
            }
        )

        registerFunction(
            "__kphp_json_validate_planned",
            PhpFunction(
                name = "__kphp_json_validate_planned",
                parameters = listOf(PhpParameterMeta("plan", 0), PhpParameterMeta("json", 1))
            ) { ctx, args ->
                val plan = extractPlan(ctx, args.getOrNull(0)?.get(), defaultOp = "json_validate")
                val jsonArg = args.getOrNull(1)?.get() ?: PhpValue.PhpString.EMPTY
                val phpStr = if (jsonArg is PhpValue.PhpString) jsonArg else PhpValue.PhpString.fromString(jsonArg.toPhpString(ctx))
                PhpValue.PhpBool.of(JsonCodec.validate(ctx, phpStr, plan.maxDepth, plan.flags))
            }
        )

        registerFunction(
            "json_last_error",
            PhpFunction("json_last_error") { ctx, _ ->
                PhpValue.PhpInt(JsonCodec.getLastError(ctx).toLong())
            }
        )

        registerFunction(
            "json_last_error_msg",
            PhpFunction("json_last_error_msg") { ctx, _ ->
                PhpValue.PhpString.fromString(JsonCodec.getLastErrorMessage(ctx))
            }
        )
    }

    private fun extractPlan(ctx: PhpContext, arg: PhpValue?, defaultOp: String): JsonCodecPlan {
        if (arg is PhpValue.PhpObject && arg.nativeData is JsonCodecPlan) {
            return arg.nativeData as JsonCodecPlan
        }
        if (arg is PhpValue.PhpArray) {
            val op = arg["operation"]?.toPhpString(ctx) ?: defaultOp
            val flags = arg["flags"]?.toPhpInt()?.toInt() ?: 0
            val depth = arg["maxDepth"]?.toPhpInt()?.toInt() ?: 512
            val assocVal = arg["associative"]
            val assoc = if (assocVal == null || assocVal is PhpValue.PhpNull) null else assocVal.isTruthy()
            return JsonCodecPlan(op, flags, depth, assoc)
        }
        if (arg is PhpValue.PhpString) {
            parseSerializedPlan(arg.asUtf8String())?.let { return it }
        }
        return JsonCodecPlan(defaultOp, 0, 512, null)
    }

    private fun parseSerializedPlan(raw: String): JsonCodecPlan? {
        if (!raw.startsWith("JsonCodecPlan(") || !raw.endsWith(")")) return null
        val body = raw.substring("JsonCodecPlan(".length, raw.length - 1)
        var op: String? = null
        var flags: Int? = null
        var maxDepth: Int? = null
        var assoc: Boolean? = null
        for (part in body.split(", ")) {
            val eq = part.indexOf('=')
            if (eq <= 0) continue
            val k = part.substring(0, eq)
            val v = part.substring(eq + 1)
            when (k) {
                "operation" -> op = v
                "flags" -> flags = v.toIntOrNull()
                "maxDepth" -> maxDepth = v.toIntOrNull()
                "associative" -> assoc = when (v) {
                    "true" -> true
                    "false" -> false
                    else -> null
                }
            }
        }
        val finalOp = op ?: return null
        return JsonCodecPlan(finalOp, flags ?: 0, maxDepth ?: 512, assoc)
    }

    private fun rawToPhpScalar(raw: Any?): PhpValue? = when (raw) {
        null -> PhpValue.PhpNull
        is Boolean -> PhpValue.PhpBool.of(raw)
        is Int -> PhpValue.PhpInt(raw.toLong())
        is Long -> PhpValue.PhpInt(raw)
        is Float -> PhpValue.PhpFloat(raw.toDouble())
        is Double -> PhpValue.PhpFloat(raw)
        is String -> PhpValue.PhpString.fromString(raw)
        else -> null
    }

    private fun compileTimeToPhpValue(v: PhpCompileTimeValue): PhpValue = when (v) {
        PhpCompileTimeValue.NullVal -> PhpValue.PhpNull
        is PhpCompileTimeValue.BoolVal -> PhpValue.PhpBool.of(v.value)
        is PhpCompileTimeValue.IntVal -> PhpValue.PhpInt(v.value)
        is PhpCompileTimeValue.FloatVal -> PhpValue.PhpFloat(v.value)
        is PhpCompileTimeValue.StrVal -> PhpValue.PhpString.fromString(v.value)
        is PhpCompileTimeValue.ArrayVal -> PhpValue.PhpArray().apply {
            for ((k, elem) in v.entries) {
                val key = when (k) {
                    is PhpCompileTimeValue.IntKey -> PhpValue.PhpArray.IntKey(k.value)
                    is PhpCompileTimeValue.StrKey -> PhpValue.PhpArray.StrKey(k.value)
                }
                set(key, compileTimeToPhpValue(elem))
            }
        }
    }

    private fun phpValueToCompileTime(v: PhpValue): PhpCompileTimeValue? = when (v) {
        PhpValue.PhpNull -> PhpCompileTimeValue.NullVal
        is PhpValue.PhpBool -> PhpCompileTimeValue.BoolVal(v.value)
        is PhpValue.PhpInt -> PhpCompileTimeValue.IntVal(v.value)
        is PhpValue.PhpFloat -> PhpCompileTimeValue.FloatVal(v.value)
        is PhpValue.PhpString -> PhpCompileTimeValue.StrVal(v.asUtf8String())
        is PhpValue.PhpArray -> {
            val out = LinkedHashMap<PhpCompileTimeValue.ArrayKey, PhpCompileTimeValue>(v.size)
            for ((k, elem) in v.entriesList()) {
                val ck = when (k) {
                    is PhpValue.PhpArray.IntKey -> PhpCompileTimeValue.IntKey(k.value)
                    is PhpValue.PhpArray.StrKey -> PhpCompileTimeValue.StrKey(k.value)
                }
                val cv = phpValueToCompileTime(elem) ?: return null
                out[ck] = cv
            }
            PhpCompileTimeValue.ArrayVal(out)
        }
        else -> null
    }

    private fun jsonEncodeAstOpt(): PhpAstOptFun = PhpAstOptFun { _, args ->
        if (args.isEmpty() || args.size > 3) return@PhpAstOptFun PhpOptResult.Leave
        val flags = when (val f = args.getOrNull(1)) {
            null -> 0
            is PhpCompileTimeValue.IntVal -> f.value.toInt()
            else -> return@PhpAstOptFun PhpOptResult.Leave
        }
        val depth = when (val d = args.getOrNull(2)) {
            null -> 512
            is PhpCompileTimeValue.IntVal -> d.value.toInt()
            else -> return@PhpAstOptFun PhpOptResult.Leave
        }
        val encoded = JsonCodec.encodeConstantOrNull(compileTimeToPhpValue(args[0]), flags, depth)
            ?: return@PhpAstOptFun PhpOptResult.Leave
        PhpOptResult.Value(PhpCompileTimeValue.StrVal(encoded))
    }

    private fun jsonDecodeAstOpt(): PhpAstOptFun = PhpAstOptFun { _, args ->
        if (args.isEmpty() || args.size > 4) return@PhpAstOptFun PhpOptResult.Leave
        val raw = (args[0] as? PhpCompileTimeValue.StrVal)?.value ?: return@PhpAstOptFun PhpOptResult.Leave
        val assoc = when (val a = args.getOrNull(1)) {
            null, PhpCompileTimeValue.NullVal -> null
            is PhpCompileTimeValue.BoolVal -> a.value
            is PhpCompileTimeValue.IntVal -> a.value != 0L
            else -> return@PhpAstOptFun PhpOptResult.Leave
        }
        val depth = when (val d = args.getOrNull(2)) {
            null -> 512
            is PhpCompileTimeValue.IntVal -> d.value.toInt()
            else -> return@PhpAstOptFun PhpOptResult.Leave
        }
        val flags = when (val f = args.getOrNull(3)) {
            null -> 0
            is PhpCompileTimeValue.IntVal -> f.value.toInt()
            else -> return@PhpAstOptFun PhpOptResult.Leave
        }
        val effectiveAssoc = assoc ?: ((flags and JsonCodec.JSON_OBJECT_AS_ARRAY) != 0)
        // Only fold non-associative objects at runtime when PhpContext exists; arrays/scalars fold here.
        val decoded = JsonCodec.decodeConstantOrNull(raw, effectiveAssoc, depth, flags)
            ?: return@PhpAstOptFun PhpOptResult.Leave
        if (assoc != true && (flags and JsonCodec.JSON_OBJECT_AS_ARRAY) == 0 && raw.trimStart().startsWith("{")) {
            return@PhpAstOptFun PhpOptResult.Leave
        }
        val ct = phpValueToCompileTime(decoded) ?: return@PhpAstOptFun PhpOptResult.Leave
        PhpOptResult.Value(ct)
    }

    private fun jsonValidateAstOpt(): PhpAstOptFun = PhpAstOptFun { _, args ->
        if (args.isEmpty() || args.size > 3) return@PhpAstOptFun PhpOptResult.Leave
        val raw = (args[0] as? PhpCompileTimeValue.StrVal)?.value ?: return@PhpAstOptFun PhpOptResult.Leave
        val depth = when (val d = args.getOrNull(1)) {
            null -> 512
            is PhpCompileTimeValue.IntVal -> d.value.toInt()
            else -> return@PhpAstOptFun PhpOptResult.Leave
        }
        val flags = when (val f = args.getOrNull(2)) {
            null -> 0
            is PhpCompileTimeValue.IntVal -> f.value.toInt()
            else -> return@PhpAstOptFun PhpOptResult.Leave
        }
        val valid = JsonCodec.validateConstantOrNull(raw, depth, flags) ?: return@PhpAstOptFun PhpOptResult.Leave
        PhpOptResult.Value(PhpCompileTimeValue.BoolVal(valid))
    }
}

package com.nexustools.kphp.extensions.hash

import com.nexustools.jitdynamo.ir.DynamoFunctionEffects
import com.nexustools.jitdynamo.ir.opt.DynamoConstantEvalResult
import com.nexustools.jitdynamo.ir.opt.DynamoPureIntrinsicEvaluator
import com.nexustools.knode.buffer.KNodeBuffer
import com.nexustools.knode.modules.crypto.KNodeCrypto
import com.nexustools.knode.modules.fs.KNodeFs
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
import com.nexustools.kphp.runtime.PhpError
import com.nexustools.kphp.runtime.PhpExitSignal
import com.nexustools.kphp.runtime.PhpExtension
import com.nexustools.kphp.runtime.PhpFunction
import com.nexustools.kphp.runtime.PhpLiteralCell
import com.nexustools.kphp.runtime.PhpMethodMeta
import com.nexustools.kphp.runtime.PhpParameterMeta
import com.nexustools.kphp.runtime.PhpValue
import com.nexustools.kphp.runtime.PhpVisibility
import kotlin.coroutines.cancellation.CancellationException

/**
 * PHP `hash` and password-hashing extension providing MD2/MD4/MD5/SHA1/SHA224/SHA256/SHA384/SHA512,
 * HMAC, PBKDF2, HKDF, incremental `HashContext`, CRC32, `hash_equals`, OpenBSD BCrypt, and
 * [HashIrOptimizationPass].
 */
class HashExtension : PhpExtension(), KphpExtensionProvider, KphpOptimizingExtension {
    override val name: String = "hash"

    override val descriptor: KphpExtensionDescriptor = KphpExtensionDescriptor(
        name = "hash",
        version = PhpEngine.VERSION,
        description = "Cryptographic hashing, HMAC, PBKDF2, HKDF, and OpenBSD BCrypt extension"
    )

    companion object {
        const val ARTIFACT_KIND_ALGO: String = "kphp.hash.algo"
    }

    private class IncrementalHashState(
        val algo: String,
        val isHmac: Boolean,
        val key: ByteArray?,
        val buffer: MutableList<Byte> = mutableListOf()
    )

    override fun registerOptimizations(registrar: KphpOptimizationRegistrar) {
        registrar.registerIrPass(HashIrOptimizationPass())
        registrar.registerArtifactMaterializer(
            ARTIFACT_KIND_ALGO,
            KphpArtifactMaterializer { descriptor, _ ->
                val algo = HashDigestSupport.normalizeAlgo(descriptor.key)
                HashAlgoPlan(
                    normalizedAlgo = algo,
                    digestLengthBytes = HashDigestSupport.defaultDigestBytes(algo),
                    isSupported = HashDigestSupport.isSupportedAlgo(algo)
                )
            }
        )

        val pureLeaf = DynamoFunctionEffects(
            isPure = true,
            isReadOnly = true,
            isNoThrow = true,
            isLeaf = true,
            mayMutateGlobals = false,
            mayEscapeArgs = false
        )
        for (fnName in listOf(
            "md5", "sha1", "crc32", "hash", "hash_hmac",
            "hash_equals", "hash_algos", "hash_hmac_algos", "password_algos",
            "__kphp_hash_planned", "__kphp_hash_hmac_planned"
        )) {
            registrar.registerFunctionEffects(fnName, pureLeaf)
        }

        registrar.registerPureIntrinsicEvaluator("md5", digestIntrinsicEvaluator("md5"))
        registrar.registerPureIntrinsicEvaluator("sha1", digestIntrinsicEvaluator("sha1"))
        registrar.registerPureIntrinsicEvaluator("crc32", DynamoPureIntrinsicEvaluator { _, args ->
            if (args.size != 1) return@DynamoPureIntrinsicEvaluator DynamoConstantEvalResult.Leave
            val bytes = rawToBytes(args[0]) ?: return@DynamoPureIntrinsicEvaluator DynamoConstantEvalResult.Leave
            DynamoConstantEvalResult.Value(LegacyDigests.crc32(bytes))
        })
        registrar.registerPureIntrinsicEvaluator("hash", DynamoPureIntrinsicEvaluator { _, args ->
            if (args.size !in 2..3) return@DynamoPureIntrinsicEvaluator DynamoConstantEvalResult.Leave
            val algo = args[0] as? String ?: return@DynamoPureIntrinsicEvaluator DynamoConstantEvalResult.Leave
            val bytes = rawToBytes(args[1]) ?: return@DynamoPureIntrinsicEvaluator DynamoConstantEvalResult.Leave
            val raw = rawToBool(args.getOrNull(2), defaultVal = false)
                ?: return@DynamoPureIntrinsicEvaluator DynamoConstantEvalResult.Leave
            val digest = HashDigestSupport.computeDigestBytes(algo, bytes)
                ?: return@DynamoPureIntrinsicEvaluator DynamoConstantEvalResult.Leave
            DynamoConstantEvalResult.Value(if (raw) digest else HashDigestSupport.toHex(digest))
        })
        registrar.registerPureIntrinsicEvaluator("hash_hmac", DynamoPureIntrinsicEvaluator { _, args ->
            if (args.size !in 3..4) return@DynamoPureIntrinsicEvaluator DynamoConstantEvalResult.Leave
            val algo = args[0] as? String ?: return@DynamoPureIntrinsicEvaluator DynamoConstantEvalResult.Leave
            val data = rawToBytes(args[1]) ?: return@DynamoPureIntrinsicEvaluator DynamoConstantEvalResult.Leave
            val key = rawToBytes(args[2]) ?: return@DynamoPureIntrinsicEvaluator DynamoConstantEvalResult.Leave
            val raw = rawToBool(args.getOrNull(3), defaultVal = false)
                ?: return@DynamoPureIntrinsicEvaluator DynamoConstantEvalResult.Leave
            val mac = HashDigestSupport.computeHmacBytes(algo, data, key)
                ?: return@DynamoPureIntrinsicEvaluator DynamoConstantEvalResult.Leave
            DynamoConstantEvalResult.Value(if (raw) mac else HashDigestSupport.toHex(mac))
        })

        registrar.registerAstOptFun("md5", digestAstOpt("md5"))
        registrar.registerAstOptFun("sha1", digestAstOpt("sha1"))
        registrar.registerAstOptFun("crc32", crc32AstOpt())
        registrar.registerAstOptFun("hash", hashAstOpt())
        registrar.registerAstOptFun("hash_hmac", hashHmacAstOpt())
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
        registerConstant("PASSWORD_DEFAULT", PhpValue.PhpString.fromString("2y"))
        registerConstant("PASSWORD_BCRYPT", PhpValue.PhpString.fromString("2y"))
        registerConstant("PASSWORD_BCRYPT_DEFAULT_COST", PhpValue.PhpInt(BcryptCodec.DEFAULT_COST.toLong()))
        registerConstant("PASSWORD_ARGON2I", PhpValue.PhpString.fromString("argon2i"))
        registerConstant("PASSWORD_ARGON2ID", PhpValue.PhpString.fromString("argon2id"))
        registerConstant("HASH_HMAC", PhpValue.PhpInt(1L))

        val hashCtxMeta = PhpClassMeta(
            name = "HashContext",
            ownMethods = mapOf(
                "__construct" to PhpMethodMeta("__construct", PhpVisibility.PRIVATE) { _, _, _ -> PhpValue.PhpNull }
            )
        )
        registerClass(hashCtxMeta)

        registerFunction("md5", PhpFunction("md5", astOptimizer = digestAstOpt("md5")) { _, args ->
            val bytes = (args.getOrNull(0)?.get() ?: PhpValue.PhpString.EMPTY).toPhpBytes()
            val raw = args.getOrNull(1)?.get()?.isTruthy() == true
            formatDigest(HashDigestSupport.computeDigestBytesNormalized("md5", bytes)!!, raw)
        })

        registerFunction("md5_file", PhpFunction("md5_file") { ctx, args ->
            val path = ctx.resolveFilePath((args.getOrNull(0)?.get() ?: PhpValue.PhpNull).toPhpString(ctx))
            val raw = args.getOrNull(1)?.get()?.isTruthy() == true
            try {
                val bytes = KNodeFs.readFileSync(path).toByteArray()
                formatDigest(HashDigestSupport.computeDigestBytesNormalized("md5", bytes)!!, raw)
            } catch (t: Throwable) {
                if (t is CancellationException || t is Error || t is PhpExitSignal) throw t
                ctx.triggerError("md5_file($path): Failed to open stream", PhpError.E_WARNING)
                PhpValue.PhpBool.FALSE
            }
        })

        registerFunction("sha1", PhpFunction("sha1", astOptimizer = digestAstOpt("sha1")) { _, args ->
            val bytes = (args.getOrNull(0)?.get() ?: PhpValue.PhpString.EMPTY).toPhpBytes()
            val raw = args.getOrNull(1)?.get()?.isTruthy() == true
            formatDigest(HashDigestSupport.computeDigestBytesNormalized("sha1", bytes)!!, raw)
        })

        registerFunction("sha1_file", PhpFunction("sha1_file") { ctx, args ->
            val path = ctx.resolveFilePath((args.getOrNull(0)?.get() ?: PhpValue.PhpNull).toPhpString(ctx))
            val raw = args.getOrNull(1)?.get()?.isTruthy() == true
            try {
                val bytes = KNodeFs.readFileSync(path).toByteArray()
                formatDigest(HashDigestSupport.computeDigestBytesNormalized("sha1", bytes)!!, raw)
            } catch (t: Throwable) {
                if (t is CancellationException || t is Error || t is PhpExitSignal) throw t
                ctx.triggerError("sha1_file($path): Failed to open stream", PhpError.E_WARNING)
                PhpValue.PhpBool.FALSE
            }
        })

        registerFunction("crc32", PhpFunction("crc32", astOptimizer = crc32AstOpt()) { _, args ->
            val bytes = (args.getOrNull(0)?.get() ?: PhpValue.PhpString.EMPTY).toPhpBytes()
            PhpValue.PhpInt(LegacyDigests.crc32(bytes))
        })

        registerFunction("hash", PhpFunction("hash", astOptimizer = hashAstOpt()) { ctx, args ->
            val algo = (args.getOrNull(0)?.get() ?: PhpValue.PhpNull).toPhpString(ctx)
            val data = (args.getOrNull(1)?.get() ?: PhpValue.PhpString.EMPTY).toPhpBytes()
            val raw = args.getOrNull(2)?.get()?.isTruthy() == true
            val digest = HashDigestSupport.computeDigestBytes(algo, data) ?: return@PhpFunction PhpValue.PhpBool.FALSE
            formatDigest(digest, raw)
        })

        registerFunction("__kphp_hash_planned", PhpFunction("__kphp_hash_planned") { ctx, args ->
            val plan = extractAlgoPlan(ctx, args.getOrNull(0)?.get()) ?: return@PhpFunction PhpValue.PhpBool.FALSE
            val data = (args.getOrNull(1)?.get() ?: PhpValue.PhpString.EMPTY).toPhpBytes()
            val raw = args.getOrNull(2)?.get()?.isTruthy() == true
            val digest = HashDigestSupport.computeDigestBytesNormalized(plan.normalizedAlgo, data)
                ?: return@PhpFunction PhpValue.PhpBool.FALSE
            formatDigest(digest, raw)
        })

        registerFunction("hash_file", PhpFunction("hash_file") { ctx, args ->
            val algo = (args.getOrNull(0)?.get() ?: PhpValue.PhpNull).toPhpString(ctx)
            val path = ctx.resolveFilePath((args.getOrNull(1)?.get() ?: PhpValue.PhpNull).toPhpString(ctx))
            val raw = args.getOrNull(2)?.get()?.isTruthy() == true
            val bytes = try {
                KNodeFs.readFileSync(path).toByteArray()
            } catch (t: Throwable) {
                if (t is CancellationException || t is Error || t is PhpExitSignal) throw t
                ctx.triggerError("hash_file($path): Failed to open stream", PhpError.E_WARNING)
                return@PhpFunction PhpValue.PhpBool.FALSE
            }
            val digest = HashDigestSupport.computeDigestBytes(algo, bytes) ?: return@PhpFunction PhpValue.PhpBool.FALSE
            formatDigest(digest, raw)
        })

        registerFunction("__kphp_hash_file_planned", PhpFunction("__kphp_hash_file_planned") { ctx, args ->
            val plan = extractAlgoPlan(ctx, args.getOrNull(0)?.get()) ?: return@PhpFunction PhpValue.PhpBool.FALSE
            val path = ctx.resolveFilePath((args.getOrNull(1)?.get() ?: PhpValue.PhpNull).toPhpString(ctx))
            val raw = args.getOrNull(2)?.get()?.isTruthy() == true
            val bytes = try {
                KNodeFs.readFileSync(path).toByteArray()
            } catch (t: Throwable) {
                if (t is CancellationException || t is Error || t is PhpExitSignal) throw t
                ctx.triggerError("hash_file($path): Failed to open stream", PhpError.E_WARNING)
                return@PhpFunction PhpValue.PhpBool.FALSE
            }
            val digest = HashDigestSupport.computeDigestBytesNormalized(plan.normalizedAlgo, bytes)
                ?: return@PhpFunction PhpValue.PhpBool.FALSE
            formatDigest(digest, raw)
        })

        registerFunction("hash_hmac", PhpFunction("hash_hmac", astOptimizer = hashHmacAstOpt()) { ctx, args ->
            val algo = (args.getOrNull(0)?.get() ?: PhpValue.PhpNull).toPhpString(ctx)
            val data = (args.getOrNull(1)?.get() ?: PhpValue.PhpString.EMPTY).toPhpBytes()
            val key = (args.getOrNull(2)?.get() ?: PhpValue.PhpString.EMPTY).toPhpBytes()
            val raw = args.getOrNull(3)?.get()?.isTruthy() == true
            val mac = HashDigestSupport.computeHmacBytes(algo, data, key) ?: return@PhpFunction PhpValue.PhpBool.FALSE
            formatDigest(mac, raw)
        })

        registerFunction("__kphp_hash_hmac_planned", PhpFunction("__kphp_hash_hmac_planned") { ctx, args ->
            val plan = extractAlgoPlan(ctx, args.getOrNull(0)?.get()) ?: return@PhpFunction PhpValue.PhpBool.FALSE
            val data = (args.getOrNull(1)?.get() ?: PhpValue.PhpString.EMPTY).toPhpBytes()
            val key = (args.getOrNull(2)?.get() ?: PhpValue.PhpString.EMPTY).toPhpBytes()
            val raw = args.getOrNull(3)?.get()?.isTruthy() == true
            val mac = HashDigestSupport.computeHmacBytesNormalized(plan.normalizedAlgo, data, key)
                ?: return@PhpFunction PhpValue.PhpBool.FALSE
            formatDigest(mac, raw)
        })

        registerFunction("hash_hmac_file", PhpFunction("hash_hmac_file") { ctx, args ->
            val algo = (args.getOrNull(0)?.get() ?: PhpValue.PhpNull).toPhpString(ctx)
            val path = ctx.resolveFilePath((args.getOrNull(1)?.get() ?: PhpValue.PhpNull).toPhpString(ctx))
            val key = (args.getOrNull(2)?.get() ?: PhpValue.PhpString.EMPTY).toPhpBytes()
            val raw = args.getOrNull(3)?.get()?.isTruthy() == true
            val bytes = try {
                KNodeFs.readFileSync(path).toByteArray()
            } catch (t: Throwable) {
                if (t is CancellationException || t is Error || t is PhpExitSignal) throw t
                return@PhpFunction PhpValue.PhpBool.FALSE
            }
            val mac = HashDigestSupport.computeHmacBytes(algo, bytes, key) ?: return@PhpFunction PhpValue.PhpBool.FALSE
            formatDigest(mac, raw)
        })

        registerFunction("__kphp_hash_hmac_file_planned", PhpFunction("__kphp_hash_hmac_file_planned") { ctx, args ->
            val plan = extractAlgoPlan(ctx, args.getOrNull(0)?.get()) ?: return@PhpFunction PhpValue.PhpBool.FALSE
            val path = ctx.resolveFilePath((args.getOrNull(1)?.get() ?: PhpValue.PhpNull).toPhpString(ctx))
            val key = (args.getOrNull(2)?.get() ?: PhpValue.PhpString.EMPTY).toPhpBytes()
            val raw = args.getOrNull(3)?.get()?.isTruthy() == true
            val bytes = try {
                KNodeFs.readFileSync(path).toByteArray()
            } catch (t: Throwable) {
                if (t is CancellationException || t is Error || t is PhpExitSignal) throw t
                return@PhpFunction PhpValue.PhpBool.FALSE
            }
            val mac = HashDigestSupport.computeHmacBytesNormalized(plan.normalizedAlgo, bytes, key)
                ?: return@PhpFunction PhpValue.PhpBool.FALSE
            formatDigest(mac, raw)
        })

        registerFunction("hash_pbkdf2", PhpFunction("hash_pbkdf2") { ctx, args ->
            val algo = HashDigestSupport.normalizeAlgo((args.getOrNull(0)?.get() ?: PhpValue.PhpNull).toPhpString(ctx))
            pbkdf2Impl(
                algo = algo,
                defaultOutBytes = HashDigestSupport.defaultDigestBytes(algo),
                password = (args.getOrNull(1)?.get() ?: PhpValue.PhpString.EMPTY).toPhpBytes(),
                salt = (args.getOrNull(2)?.get() ?: PhpValue.PhpString.EMPTY).toPhpBytes(),
                iterations = (args.getOrNull(3)?.get()?.toPhpInt() ?: 0L).toInt(),
                length = (args.getOrNull(4)?.get()?.toPhpInt() ?: 0L).toInt(),
                raw = args.getOrNull(5)?.get()?.isTruthy() == true
            )
        })

        registerFunction("__kphp_hash_pbkdf2_planned", PhpFunction("__kphp_hash_pbkdf2_planned") { ctx, args ->
            val plan = extractAlgoPlan(ctx, args.getOrNull(0)?.get()) ?: return@PhpFunction PhpValue.PhpBool.FALSE
            pbkdf2Impl(
                algo = plan.normalizedAlgo,
                defaultOutBytes = plan.digestLengthBytes,
                password = (args.getOrNull(1)?.get() ?: PhpValue.PhpString.EMPTY).toPhpBytes(),
                salt = (args.getOrNull(2)?.get() ?: PhpValue.PhpString.EMPTY).toPhpBytes(),
                iterations = (args.getOrNull(3)?.get()?.toPhpInt() ?: 0L).toInt(),
                length = (args.getOrNull(4)?.get()?.toPhpInt() ?: 0L).toInt(),
                raw = args.getOrNull(5)?.get()?.isTruthy() == true
            )
        })

        registerFunction("hash_hkdf", PhpFunction("hash_hkdf") { ctx, args ->
            val algo = HashDigestSupport.normalizeAlgo((args.getOrNull(0)?.get() ?: PhpValue.PhpNull).toPhpString(ctx))
            hkdfImpl(
                algo = algo,
                defaultLen = HashDigestSupport.defaultDigestBytes(algo),
                key = (args.getOrNull(1)?.get() ?: PhpValue.PhpString.EMPTY).toPhpBytes(),
                length = (args.getOrNull(2)?.get()?.toPhpInt() ?: 0L).toInt(),
                info = (args.getOrNull(3)?.get() ?: PhpValue.PhpString.EMPTY).toPhpBytes(),
                salt = (args.getOrNull(4)?.get() ?: PhpValue.PhpString.EMPTY).toPhpBytes()
            )
        })

        registerFunction("__kphp_hash_hkdf_planned", PhpFunction("__kphp_hash_hkdf_planned") { ctx, args ->
            val plan = extractAlgoPlan(ctx, args.getOrNull(0)?.get()) ?: return@PhpFunction PhpValue.PhpBool.FALSE
            hkdfImpl(
                algo = plan.normalizedAlgo,
                defaultLen = plan.digestLengthBytes,
                key = (args.getOrNull(1)?.get() ?: PhpValue.PhpString.EMPTY).toPhpBytes(),
                length = (args.getOrNull(2)?.get()?.toPhpInt() ?: 0L).toInt(),
                info = (args.getOrNull(3)?.get() ?: PhpValue.PhpString.EMPTY).toPhpBytes(),
                salt = (args.getOrNull(4)?.get() ?: PhpValue.PhpString.EMPTY).toPhpBytes()
            )
        })

        registerFunction("hash_equals", PhpFunction("hash_equals") { _, args ->
            val a = (args.getOrNull(0)?.get() ?: PhpValue.PhpNull).toPhpBytes()
            val b = (args.getOrNull(1)?.get() ?: PhpValue.PhpNull).toPhpBytes()
            if (a.size != b.size) return@PhpFunction PhpValue.PhpBool.FALSE
            PhpValue.PhpBool.of(KNodeCrypto.timingSafeEqual(KNodeBuffer.wrap(a), KNodeBuffer.wrap(b)))
        })

        registerFunction("hash_algos", PhpFunction("hash_algos") { _, _ ->
            val list = HashDigestSupport.supportedAlgos()
            PhpValue.PhpArray().apply {
                for (a in list) append(PhpValue.PhpString.fromString(a))
            }
        })

        registerFunction("hash_hmac_algos", PhpFunction("hash_hmac_algos") { _, _ ->
            val list = KNodeCrypto.getHashes().map { it.lowercase() }.distinct()
            PhpValue.PhpArray().apply {
                for (a in list) append(PhpValue.PhpString.fromString(a))
            }
        })

        registerFunction("hash_init", PhpFunction("hash_init") { ctx, args ->
            val algo = HashDigestSupport.normalizeAlgo((args.getOrNull(0)?.get() ?: PhpValue.PhpNull).toPhpString(ctx))
            val flags = args.getOrNull(1)?.get()?.toPhpInt()?.toInt() ?: 0
            val key = (args.getOrNull(2)?.get() ?: PhpValue.PhpString.EMPTY).toPhpBytes()
            val isHmac = (flags and 1) != 0
            if (!HashDigestSupport.isSupportedAlgo(algo)) return@PhpFunction PhpValue.PhpBool.FALSE
            val obj = PhpValue.PhpObject(hashCtxMeta, ctx)
            obj.nativeData = IncrementalHashState(algo, isHmac, if (isHmac) key else null)
            obj
        })

        registerFunction("__kphp_hash_init_planned", PhpFunction("__kphp_hash_init_planned") { ctx, args ->
            val plan = extractAlgoPlan(ctx, args.getOrNull(0)?.get()) ?: return@PhpFunction PhpValue.PhpBool.FALSE
            if (!plan.isSupported) return@PhpFunction PhpValue.PhpBool.FALSE
            val flags = args.getOrNull(1)?.get()?.toPhpInt()?.toInt() ?: 0
            val key = (args.getOrNull(2)?.get() ?: PhpValue.PhpString.EMPTY).toPhpBytes()
            val isHmac = (flags and 1) != 0
            val obj = PhpValue.PhpObject(hashCtxMeta, ctx)
            obj.nativeData = IncrementalHashState(plan.normalizedAlgo, isHmac, if (isHmac) key else null)
            obj
        })

        registerFunction("hash_update", PhpFunction("hash_update") { _, args ->
            val obj = args.getOrNull(0)?.get() as? PhpValue.PhpObject ?: return@PhpFunction PhpValue.PhpBool.FALSE
            val state = obj.nativeData as? IncrementalHashState ?: return@PhpFunction PhpValue.PhpBool.FALSE
            val data = (args.getOrNull(1)?.get() ?: PhpValue.PhpString.EMPTY).toPhpBytes()
            for (b in data) state.buffer.add(b)
            PhpValue.PhpBool.TRUE
        })

        registerFunction("hash_final", PhpFunction("hash_final") { _, args ->
            val obj = args.getOrNull(0)?.get() as? PhpValue.PhpObject ?: return@PhpFunction PhpValue.PhpBool.FALSE
            val state = obj.nativeData as? IncrementalHashState ?: return@PhpFunction PhpValue.PhpBool.FALSE
            val raw = args.getOrNull(1)?.get()?.isTruthy() == true
            val data = state.buffer.toByteArray()
            val out = if (state.isHmac) {
                HashDigestSupport.computeHmacBytesNormalized(state.algo, data, state.key ?: ByteArray(0))
            } else {
                HashDigestSupport.computeDigestBytesNormalized(state.algo, data)
            } ?: return@PhpFunction PhpValue.PhpBool.FALSE
            formatDigest(out, raw)
        })

        registerFunction("hash_copy", PhpFunction("hash_copy") { ctx, args ->
            val obj = args.getOrNull(0)?.get() as? PhpValue.PhpObject ?: return@PhpFunction PhpValue.PhpBool.FALSE
            val state = obj.nativeData as? IncrementalHashState ?: return@PhpFunction PhpValue.PhpBool.FALSE
            val copy = PhpValue.PhpObject(hashCtxMeta, ctx)
            copy.nativeData = IncrementalHashState(
                algo = state.algo,
                isHmac = state.isHmac,
                key = state.key?.copyOf(),
                buffer = state.buffer.toMutableList()
            )
            copy
        })

        registerFunction(
            "password_hash",
            PhpFunction(
                name = "password_hash",
                parameters = listOf(
                    PhpParameterMeta("password", 0),
                    PhpParameterMeta("algo", 1),
                    PhpParameterMeta("options", 2, isOptional = true, hasDefault = true, defaultValue = PhpValue.PhpArray())
                )
            ) { ctx, args ->
                val pwd = (args.getOrNull(0)?.get() ?: PhpValue.PhpString.EMPTY).toPhpString(ctx)
                val algoArg = args.getOrNull(1)?.get()
                val algo = if (algoArg == null || algoArg is PhpValue.PhpNull) "2y" else algoArg.toPhpString(ctx)
                if (algo != "2y" && algo != "2a" && algo != "2b" && algo != "1") {
                    ctx.triggerError("Unsupported password hashing algorithm: $algo", PhpError.E_WARNING)
                    return@PhpFunction PhpValue.PhpBool.FALSE
                }
                val opts = args.getOrNull(2)?.get() as? PhpValue.PhpArray
                val cost = opts?.get("cost")?.toPhpInt()?.toInt() ?: BcryptCodec.DEFAULT_COST
                val customSalt = opts?.get("salt")?.takeIf { it !is PhpValue.PhpNull }?.toPhpString(ctx)
                val setting = if (customSalt != null && customSalt.length >= 22) {
                    "\$2y\$${cost.coerceIn(4, 31).toString().padStart(2, '0')}\$${customSalt.substring(0, 22)}"
                } else null
                PhpValue.PhpString.fromString(BcryptCodec.hashPassword(pwd, cost, setting))
            }
        )

        registerFunction("password_verify", PhpFunction("password_verify") { ctx, args ->
            val pwd = (args.getOrNull(0)?.get() ?: PhpValue.PhpString.EMPTY).toPhpString(ctx)
            val hash = (args.getOrNull(1)?.get() ?: PhpValue.PhpString.EMPTY).toPhpString(ctx)
            PhpValue.PhpBool.of(BcryptCodec.verifyPassword(pwd, hash))
        })

        registerFunction("password_needs_rehash", PhpFunction("password_needs_rehash") { ctx, args ->
            val hash = (args.getOrNull(0)?.get() ?: PhpValue.PhpString.EMPTY).toPhpString(ctx)
            val algoArg = args.getOrNull(1)?.get()
            val algo = if (algoArg == null || algoArg is PhpValue.PhpNull) "2y" else algoArg.toPhpString(ctx)
            val opts = args.getOrNull(2)?.get() as? PhpValue.PhpArray
            val targetCost = opts?.get("cost")?.toPhpInt()?.toInt() ?: BcryptCodec.DEFAULT_COST
            if (algo != "2y" && algo != "1") return@PhpFunction PhpValue.PhpBool.TRUE
            if (!BcryptCodec.isBcryptHash(hash)) return@PhpFunction PhpValue.PhpBool.TRUE
            val currentCost = BcryptCodec.parseCost(hash) ?: return@PhpFunction PhpValue.PhpBool.TRUE
            PhpValue.PhpBool.of(currentCost != targetCost)
        })

        registerFunction("password_get_info", PhpFunction("password_get_info") { ctx, args ->
            val hash = (args.getOrNull(0)?.get() ?: PhpValue.PhpString.EMPTY).toPhpString(ctx)
            if (BcryptCodec.isBcryptHash(hash)) {
                val cost = BcryptCodec.parseCost(hash) ?: BcryptCodec.DEFAULT_COST
                PhpValue.PhpArray.assocOf(
                    "algo" to PhpValue.PhpString.fromString("2y"),
                    "algoName" to PhpValue.PhpString.fromString("bcrypt"),
                    "options" to PhpValue.PhpArray.assocOf("cost" to PhpValue.PhpInt(cost.toLong()))
                )
            } else {
                PhpValue.PhpArray.assocOf(
                    "algo" to PhpValue.PhpNull,
                    "algoName" to PhpValue.PhpString.fromString("unknown"),
                    "options" to PhpValue.PhpArray()
                )
            }
        })

        registerFunction("password_algos", PhpFunction("password_algos") { _, _ ->
            PhpValue.PhpArray.listOf(PhpValue.PhpString.fromString("2y"))
        })

        registerFunction("crypt", PhpFunction("crypt") { ctx, args ->
            val str = (args.getOrNull(0)?.get() ?: PhpValue.PhpString.EMPTY).toPhpString(ctx)
            val salt = (args.getOrNull(1)?.get() ?: PhpValue.PhpString.EMPTY).toPhpString(ctx)
            if (salt.startsWith("\$2")) {
                val res = BcryptCodec.cryptBcrypt(str, salt)
                return@PhpFunction PhpValue.PhpString.fromString(res ?: "*0")
            }
            if (salt.startsWith("\$1\$")) {
                val parts = salt.split('$')
                val realSalt = (parts.getOrNull(2) ?: "").take(8)
                val digest = KNodeCrypto.createHash("md5").update("$str\$1\$$realSalt").digest().toByteArray()
                return@PhpFunction PhpValue.PhpString.fromString("\$1\$$realSalt\$${BcryptCodec.encodeBase64(digest, 16)}")
            }
            if (salt.startsWith("\$5\$") || salt.startsWith("\$6\$")) {
                val algo = if (salt.startsWith("\$5\$")) "sha256" else "sha512"
                val parts = salt.split('$')
                val realSalt = (parts.getOrNull(2) ?: "").take(16)
                val digest = KNodeCrypto.createHash(algo).update("$str$salt").digest().toByteArray()
                return@PhpFunction PhpValue.PhpString.fromString("\$${parts[1]}\$$realSalt\$${BcryptCodec.encodeBase64(digest, digest.size)}")
            }
            val s2 = salt.take(2)
            val digest = KNodeCrypto.createHash("sha256").update("$str$s2").digest().toByteArray()
            PhpValue.PhpString.fromString(s2 + BcryptCodec.encodeBase64(digest, 8).take(11))
        })
    }

    private fun extractAlgoPlan(ctx: PhpContext, arg: PhpValue?): HashAlgoPlan? {
        if (arg is PhpValue.PhpObject && arg.nativeData is HashAlgoPlan) {
            return arg.nativeData as HashAlgoPlan
        }
        if (arg is PhpValue.PhpArray) {
            val rawAlgo = arg["algo"]?.toPhpString(ctx) ?: return null
            val norm = HashDigestSupport.normalizeAlgo(rawAlgo)
            val digestBytes = arg["digestBytes"]?.toPhpInt()?.toInt()
                ?: HashDigestSupport.defaultDigestBytes(norm)
            val supported = arg["supported"]?.isTruthy() ?: HashDigestSupport.isSupportedAlgo(norm)
            return HashAlgoPlan(norm, digestBytes, supported)
        }
        if (arg == null || arg is PhpValue.PhpNull) return null
        if (arg is PhpValue.PhpString) {
            parseSerializedAlgoPlan(arg.asUtf8String())?.let { return it }
        }
        val norm = HashDigestSupport.normalizeAlgo(arg.toPhpString(ctx))
        return HashAlgoPlan(
            normalizedAlgo = norm,
            digestLengthBytes = HashDigestSupport.defaultDigestBytes(norm),
            isSupported = HashDigestSupport.isSupportedAlgo(norm)
        )
    }

    private fun parseSerializedAlgoPlan(raw: String): HashAlgoPlan? {
        if (!raw.startsWith("HashAlgoPlan(") || !raw.endsWith(")")) return null
        val body = raw.substring("HashAlgoPlan(".length, raw.length - 1)
        var algo: String? = null
        var digestBytes: Int? = null
        var supported: Boolean? = null
        for (part in body.split(", ")) {
            val eq = part.indexOf('=')
            if (eq <= 0) continue
            val k = part.substring(0, eq)
            val v = part.substring(eq + 1)
            when (k) {
                "normalizedAlgo" -> algo = v
                "digestLengthBytes" -> digestBytes = v.toIntOrNull()
                "isSupported" -> supported = v.toBooleanStrictOrNull()
            }
        }
        val norm = algo ?: return null
        return HashAlgoPlan(
            normalizedAlgo = norm,
            digestLengthBytes = digestBytes ?: HashDigestSupport.defaultDigestBytes(norm),
            isSupported = supported ?: HashDigestSupport.isSupportedAlgo(norm)
        )
    }

    private fun pbkdf2Impl(
        algo: String,
        defaultOutBytes: Int,
        password: ByteArray,
        salt: ByteArray,
        iterations: Int,
        length: Int,
        raw: Boolean
    ): PhpValue {
        if (iterations < 1) return PhpValue.PhpBool.FALSE
        val requestedBytes = if (length <= 0) defaultOutBytes else if (raw) length else (length + 1) / 2
        return try {
            val derived = KNodeCrypto.pbkdf2Sync(
                KNodeBuffer.wrap(password),
                KNodeBuffer.wrap(salt),
                iterations,
                requestedBytes,
                algo
            ).toByteArray()
            if (raw) {
                PhpValue.PhpString.fromBytes(if (length > 0 && derived.size > length) derived.copyOf(length) else derived)
            } else {
                val hex = HashDigestSupport.toHex(derived)
                PhpValue.PhpString.fromString(if (length > 0 && hex.length > length) hex.substring(0, length) else hex)
            }
        } catch (t: Throwable) {
            if (t is CancellationException || t is Error || t is PhpExitSignal) throw t
            PhpValue.PhpBool.FALSE
        }
    }

    private fun hkdfImpl(
        algo: String,
        defaultLen: Int,
        key: ByteArray,
        length: Int,
        info: ByteArray,
        salt: ByteArray
    ): PhpValue {
        val keylen = if (length <= 0) defaultLen else length
        return try {
            val out = KNodeCrypto.hkdfSync(
                digest = algo,
                ikm = KNodeBuffer.wrap(key),
                salt = KNodeBuffer.wrap(salt),
                info = KNodeBuffer.wrap(info),
                keylen = keylen
            ).toByteArray()
            PhpValue.PhpString.fromBytes(out)
        } catch (t: Throwable) {
            if (t is CancellationException || t is Error || t is PhpExitSignal) throw t
            PhpValue.PhpBool.FALSE
        }
    }

    private fun digestIntrinsicEvaluator(algo: String): DynamoPureIntrinsicEvaluator =
        DynamoPureIntrinsicEvaluator { _, args ->
            if (args.isEmpty() || args.size > 2) return@DynamoPureIntrinsicEvaluator DynamoConstantEvalResult.Leave
            val bytes = rawToBytes(args[0]) ?: return@DynamoPureIntrinsicEvaluator DynamoConstantEvalResult.Leave
            val raw = rawToBool(args.getOrNull(1), defaultVal = false)
                ?: return@DynamoPureIntrinsicEvaluator DynamoConstantEvalResult.Leave
            val digest = HashDigestSupport.computeDigestBytesNormalized(algo, bytes)
                ?: return@DynamoPureIntrinsicEvaluator DynamoConstantEvalResult.Leave
            DynamoConstantEvalResult.Value(if (raw) digest else HashDigestSupport.toHex(digest))
        }

    private fun rawToBytes(v: Any?): ByteArray? = when (v) {
        is ByteArray -> v
        is String -> v.encodeToByteArray()
        null -> ByteArray(0)
        is Boolean -> if (v) "1".encodeToByteArray() else ByteArray(0)
        is Long -> v.toString().encodeToByteArray()
        is Int -> v.toString().encodeToByteArray()
        else -> null
    }

    private fun rawToBool(v: Any?, defaultVal: Boolean): Boolean? = when (v) {
        null -> defaultVal
        is Boolean -> v
        is Long -> v != 0L
        is Int -> v != 0
        is String -> v.isNotEmpty() && v != "0"
        else -> null
    }

    private fun digestAstOpt(algo: String): PhpAstOptFun = PhpAstOptFun { _, args ->
        if (args.isEmpty() || args.size > 2) return@PhpAstOptFun PhpOptResult.Leave
        val bytes = when (val a = args[0]) {
            is PhpCompileTimeValue.StrVal -> a.value.encodeToByteArray()
            PhpCompileTimeValue.NullVal, is PhpCompileTimeValue.BoolVal,
            is PhpCompileTimeValue.IntVal, is PhpCompileTimeValue.FloatVal -> a.toPhpString().encodeToByteArray()
            else -> return@PhpAstOptFun PhpOptResult.Leave
        }
        val raw = args.getOrNull(1)?.isTruthy() == true
        if (raw) return@PhpAstOptFun PhpOptResult.Leave
        val digest = HashDigestSupport.computeDigestBytesNormalized(algo, bytes) ?: return@PhpAstOptFun PhpOptResult.Leave
        PhpOptResult.Value(PhpCompileTimeValue.StrVal(HashDigestSupport.toHex(digest)))
    }

    private fun crc32AstOpt(): PhpAstOptFun = PhpAstOptFun { _, args ->
        if (args.size != 1) return@PhpAstOptFun PhpOptResult.Leave
        val bytes = when (val a = args[0]) {
            is PhpCompileTimeValue.StrVal -> a.value.encodeToByteArray()
            PhpCompileTimeValue.NullVal, is PhpCompileTimeValue.BoolVal,
            is PhpCompileTimeValue.IntVal, is PhpCompileTimeValue.FloatVal -> a.toPhpString().encodeToByteArray()
            else -> return@PhpAstOptFun PhpOptResult.Leave
        }
        PhpOptResult.Value(PhpCompileTimeValue.IntVal(LegacyDigests.crc32(bytes)))
    }

    private fun hashAstOpt(): PhpAstOptFun = PhpAstOptFun { _, args ->
        if (args.size !in 2..3) return@PhpAstOptFun PhpOptResult.Leave
        val algo = (args[0] as? PhpCompileTimeValue.StrVal)?.value ?: return@PhpAstOptFun PhpOptResult.Leave
        val bytes = when (val d = args[1]) {
            is PhpCompileTimeValue.StrVal -> d.value.encodeToByteArray()
            PhpCompileTimeValue.NullVal, is PhpCompileTimeValue.BoolVal,
            is PhpCompileTimeValue.IntVal, is PhpCompileTimeValue.FloatVal -> d.toPhpString().encodeToByteArray()
            else -> return@PhpAstOptFun PhpOptResult.Leave
        }
        val raw = args.getOrNull(2)?.isTruthy() == true
        if (raw) return@PhpAstOptFun PhpOptResult.Leave
        val digest = HashDigestSupport.computeDigestBytes(algo, bytes) ?: return@PhpAstOptFun PhpOptResult.Leave
        PhpOptResult.Value(PhpCompileTimeValue.StrVal(HashDigestSupport.toHex(digest)))
    }

    private fun hashHmacAstOpt(): PhpAstOptFun = PhpAstOptFun { _, args ->
        if (args.size !in 3..4) return@PhpAstOptFun PhpOptResult.Leave
        val algo = (args[0] as? PhpCompileTimeValue.StrVal)?.value ?: return@PhpAstOptFun PhpOptResult.Leave
        val data = when (val d = args[1]) {
            is PhpCompileTimeValue.StrVal -> d.value.encodeToByteArray()
            PhpCompileTimeValue.NullVal, is PhpCompileTimeValue.BoolVal,
            is PhpCompileTimeValue.IntVal, is PhpCompileTimeValue.FloatVal -> d.toPhpString().encodeToByteArray()
            else -> return@PhpAstOptFun PhpOptResult.Leave
        }
        val key = when (val k = args[2]) {
            is PhpCompileTimeValue.StrVal -> k.value.encodeToByteArray()
            PhpCompileTimeValue.NullVal, is PhpCompileTimeValue.BoolVal,
            is PhpCompileTimeValue.IntVal, is PhpCompileTimeValue.FloatVal -> k.toPhpString().encodeToByteArray()
            else -> return@PhpAstOptFun PhpOptResult.Leave
        }
        val raw = args.getOrNull(3)?.isTruthy() == true
        if (raw) return@PhpAstOptFun PhpOptResult.Leave
        val mac = HashDigestSupport.computeHmacBytes(algo, data, key) ?: return@PhpAstOptFun PhpOptResult.Leave
        PhpOptResult.Value(PhpCompileTimeValue.StrVal(HashDigestSupport.toHex(mac)))
    }

    private fun formatDigest(bytes: ByteArray, raw: Boolean): PhpValue.PhpString =
        if (raw) PhpValue.PhpString.fromBytes(bytes) else PhpValue.PhpString.fromString(HashDigestSupport.toHex(bytes))
}

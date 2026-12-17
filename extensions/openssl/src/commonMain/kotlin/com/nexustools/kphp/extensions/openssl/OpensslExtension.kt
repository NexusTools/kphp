package com.nexustools.kphp.extensions.openssl

import com.nexustools.knode.buffer.KNodeBuffer
import com.nexustools.knode.buffer.KNodeBufferEncoding
import com.nexustools.knode.model.KNodeCryptoKeyPair
import com.nexustools.knode.model.KNodeKeyPairOptions
import com.nexustools.knode.modules.crypto.KNodeCrypto
import com.nexustools.kphp.abi.KphpAbiValue
import com.nexustools.kphp.abi.KphpExtensionDescriptor
import com.nexustools.kphp.abi.KphpExtensionProvider
import com.nexustools.kphp.abi.KphpExtensionRegistrar
import com.nexustools.kphp.runtime.KphpAsyncBridge
import com.nexustools.kphp.runtime.PhpClassMeta
import com.nexustools.kphp.runtime.PhpContext
import com.nexustools.kphp.runtime.PhpEngine
import com.nexustools.kphp.runtime.PhpError
import com.nexustools.kphp.runtime.PhpExitSignal
import com.nexustools.kphp.runtime.PhpExtension
import com.nexustools.kphp.runtime.PhpFunction
import com.nexustools.kphp.runtime.PhpLiteralCell
import com.nexustools.kphp.runtime.PhpParameterMeta
import com.nexustools.kphp.runtime.PhpValue
import kotlin.coroutines.cancellation.CancellationException

/**
 * PHP `openssl` extension backed by `KNodeCrypto` and `X509CertificateParser`.
 */
class OpensslExtension : PhpExtension(), KphpExtensionProvider {
    override val name: String = "openssl"

    override val descriptor: KphpExtensionDescriptor = KphpExtensionDescriptor(
        name = "openssl",
        version = PhpEngine.VERSION,
        description = "OpenSSL symmetric ciphers, digests, CSPRNG, asymmetric keys, signing, and X.509 parsing"
    )

    companion object {
        const val OPENSSL_RAW_DATA = 1
        const val OPENSSL_ZERO_PADDING = 2
        const val OPENSSL_NO_PADDING = 3

        const val OPENSSL_ALGO_SHA1 = 1
        const val OPENSSL_ALGO_MD5 = 2
        const val OPENSSL_ALGO_SHA224 = 6
        const val OPENSSL_ALGO_SHA256 = 7
        const val OPENSSL_ALGO_SHA384 = 8
        const val OPENSSL_ALGO_SHA512 = 9

        const val OPENSSL_KEYTYPE_RSA = 0
        const val OPENSSL_KEYTYPE_EC = 3

        private const val ERR_QUEUE_KEY = "openssl_error_queue"
    }

    private data class KeyHolder(
        val privateKeyPem: String?,
        val publicKeyPem: String?,
        val type: Int,
        val bits: Int
    )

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
        registerConstant("OPENSSL_RAW_DATA", PhpValue.PhpInt(OPENSSL_RAW_DATA.toLong()))
        registerConstant("OPENSSL_ZERO_PADDING", PhpValue.PhpInt(OPENSSL_ZERO_PADDING.toLong()))
        registerConstant("OPENSSL_NO_PADDING", PhpValue.PhpInt(OPENSSL_NO_PADDING.toLong()))
        registerConstant("OPENSSL_ALGO_SHA1", PhpValue.PhpInt(OPENSSL_ALGO_SHA1.toLong()))
        registerConstant("OPENSSL_ALGO_MD5", PhpValue.PhpInt(OPENSSL_ALGO_MD5.toLong()))
        registerConstant("OPENSSL_ALGO_SHA224", PhpValue.PhpInt(OPENSSL_ALGO_SHA224.toLong()))
        registerConstant("OPENSSL_ALGO_SHA256", PhpValue.PhpInt(OPENSSL_ALGO_SHA256.toLong()))
        registerConstant("OPENSSL_ALGO_SHA384", PhpValue.PhpInt(OPENSSL_ALGO_SHA384.toLong()))
        registerConstant("OPENSSL_ALGO_SHA512", PhpValue.PhpInt(OPENSSL_ALGO_SHA512.toLong()))
        registerConstant("OPENSSL_KEYTYPE_RSA", PhpValue.PhpInt(OPENSSL_KEYTYPE_RSA.toLong()))
        registerConstant("OPENSSL_KEYTYPE_EC", PhpValue.PhpInt(OPENSSL_KEYTYPE_EC.toLong()))

        val asymKeyMeta = PhpClassMeta("OpenSSLAsymmetricKey")
        val x509CertMeta = PhpClassMeta("OpenSSLCertificate")
        registerClass(asymKeyMeta)
        registerClass(x509CertMeta)

        registerFunction("openssl_cipher_iv_length", PhpFunction("openssl_cipher_iv_length") { ctx, args ->
            val cipher = (args.getOrNull(0)?.get() ?: PhpValue.PhpString.EMPTY).toPhpString(ctx)
            val len = ivLengthForCipher(cipher)
            if (len < 0) {
                pushError(ctx, "Unknown cipher algorithm '$cipher'")
                PhpValue.PhpBool.FALSE
            } else {
                PhpValue.PhpInt(len.toLong())
            }
        })

        registerFunction("openssl_get_cipher_methods", PhpFunction("openssl_get_cipher_methods") { _, _ ->
            PhpValue.PhpArray().apply {
                for (c in KNodeCrypto.getCiphers()) append(PhpValue.PhpString.fromString(c))
            }
        })

        registerFunction("openssl_get_md_methods", PhpFunction("openssl_get_md_methods") { _, _ ->
            PhpValue.PhpArray().apply {
                for (h in KNodeCrypto.getHashes()) append(PhpValue.PhpString.fromString(h))
            }
        })

        registerFunction("openssl_digest", PhpFunction("openssl_digest") { ctx, args ->
            val data = (args.getOrNull(0)?.get() ?: PhpValue.PhpString.EMPTY).toPhpBytes()
            val algo = (args.getOrNull(1)?.get() ?: PhpValue.PhpString.EMPTY).toPhpString(ctx).lowercase()
            val raw = args.getOrNull(2)?.get()?.isTruthy() == true
            try {
                val h = KNodeCrypto.createHash(algo).update(KNodeBuffer.wrap(data))
                if (raw) PhpValue.PhpString.fromBytes(h.digest().toByteArray())
                else PhpValue.PhpString.fromString(h.digest(KNodeBufferEncoding.HEX))
            } catch (t: Throwable) {
                if (t is CancellationException || t is Error || t is PhpExitSignal) throw t
                pushError(ctx, t.message ?: "Digest failed")
                PhpValue.PhpBool.FALSE
            }
        })

        registerFunction(
            "openssl_random_pseudo_bytes",
            PhpFunction(
                name = "openssl_random_pseudo_bytes",
                parameters = listOf(
                    PhpParameterMeta("length", 0),
                    PhpParameterMeta("strong_result", 1, isOptional = true, hasDefault = true, defaultValue = PhpValue.PhpNull, byRef = true)
                )
            ) { _, args ->
                val len = args.getOrNull(0)?.get()?.toPhpInt()?.toInt() ?: 0
                if (len < 1) {
                    args.getOrNull(1)?.set(PhpValue.PhpBool.FALSE)
                    return@PhpFunction PhpValue.PhpBool.FALSE
                }
                val bytes = KNodeCrypto.randomBytes(len).toByteArray()
                args.getOrNull(1)?.set(PhpValue.PhpBool.TRUE)
                PhpValue.PhpString.fromBytes(bytes)
            }
        )

        registerFunction(
            "openssl_encrypt",
            PhpFunction(
                name = "openssl_encrypt",
                parameters = listOf(
                    PhpParameterMeta("data", 0),
                    PhpParameterMeta("cipher_algo", 1),
                    PhpParameterMeta("passphrase", 2),
                    PhpParameterMeta("options", 3, isOptional = true, hasDefault = true, defaultValue = PhpValue.PhpInt(0L)),
                    PhpParameterMeta("iv", 4, isOptional = true, hasDefault = true, defaultValue = PhpValue.PhpString.EMPTY),
                    PhpParameterMeta("tag", 5, isOptional = true, hasDefault = true, defaultValue = PhpValue.PhpNull, byRef = true),
                    PhpParameterMeta("aad", 6, isOptional = true, hasDefault = true, defaultValue = PhpValue.PhpString.EMPTY),
                    PhpParameterMeta("tag_length", 7, isOptional = true, hasDefault = true, defaultValue = PhpValue.PhpInt(16L))
                )
            ) { ctx, args ->
                val data = (args.getOrNull(0)?.get() ?: PhpValue.PhpString.EMPTY).toPhpBytes()
                val cipherName = (args.getOrNull(1)?.get() ?: PhpValue.PhpString.EMPTY).toPhpString(ctx).lowercase()
                val keyBytes = (args.getOrNull(2)?.get() ?: PhpValue.PhpString.EMPTY).toPhpBytes()
                val options = args.getOrNull(3)?.get()?.toPhpInt()?.toInt() ?: 0
                val ivBytes = (args.getOrNull(4)?.get() ?: PhpValue.PhpString.EMPTY).toPhpBytes()
                val tagRef = args.getOrNull(5)
                val aadBytes = (args.getOrNull(6)?.get() ?: PhpValue.PhpString.EMPTY).toPhpBytes()
                val tagLen = args.getOrNull(7)?.get()?.toPhpInt()?.toInt() ?: 16

                val expectedKeyLen = keyLengthForCipher(cipherName)
                val expectedIvLen = ivLengthForCipher(cipherName)
                if (expectedKeyLen < 0 || expectedIvLen < 0) {
                    pushError(ctx, "Unknown cipher algorithm '$cipherName'")
                    return@PhpFunction PhpValue.PhpBool.FALSE
                }
                val fittedKey = fitBytes(keyBytes, expectedKeyLen)
                val fittedIv = if (expectedIvLen == 0) ByteArray(0) else fitBytes(ivBytes, expectedIvLen)
                val isAead = cipherName.endsWith("-gcm") || cipherName == "chacha20-poly1305"

                try {
                    val cipher = KNodeCrypto.createCipheriv(
                        cipherName,
                        KNodeBuffer.wrap(fittedKey),
                        KNodeBuffer.wrap(fittedIv),
                        if (isAead) tagLen else null
                    )
                    if ((options and OPENSSL_ZERO_PADDING) != 0 || options == OPENSSL_NO_PADDING) {
                        cipher.setAutoPadding(false)
                    }
                    if (isAead && aadBytes.isNotEmpty()) {
                        cipher.setAAD(KNodeBuffer.wrap(aadBytes))
                    }
                    val p1 = cipher.update(KNodeBuffer.wrap(data)).toByteArray()
                    val p2 = cipher.final().toByteArray()
                    val out = p1 + p2
                    if (isAead && tagRef != null) {
                        tagRef.set(PhpValue.PhpString.fromBytes(cipher.getAuthTag().toByteArray()))
                    }
                    if ((options and OPENSSL_RAW_DATA) != 0) {
                        PhpValue.PhpString.fromBytes(out)
                    } else {
                        PhpValue.PhpString.fromString(KNodeBuffer.wrap(out).toString(KNodeBufferEncoding.BASE64))
                    }
                } catch (t: Throwable) {
                    if (t is CancellationException || t is Error || t is PhpExitSignal) throw t
                    pushError(ctx, t.message ?: "openssl_encrypt failed")
                    PhpValue.PhpBool.FALSE
                }
            }
        )

        registerFunction("openssl_decrypt", PhpFunction("openssl_decrypt") { ctx, args ->
            val rawInput = (args.getOrNull(0)?.get() ?: PhpValue.PhpString.EMPTY)
            val cipherName = (args.getOrNull(1)?.get() ?: PhpValue.PhpString.EMPTY).toPhpString(ctx).lowercase()
            val keyBytes = (args.getOrNull(2)?.get() ?: PhpValue.PhpString.EMPTY).toPhpBytes()
            val options = args.getOrNull(3)?.get()?.toPhpInt()?.toInt() ?: 0
            val ivBytes = (args.getOrNull(4)?.get() ?: PhpValue.PhpString.EMPTY).toPhpBytes()
            val tagArg = args.getOrNull(5)?.get()
            val aadBytes = (args.getOrNull(6)?.get() ?: PhpValue.PhpString.EMPTY).toPhpBytes()

            val expectedKeyLen = keyLengthForCipher(cipherName)
            val expectedIvLen = ivLengthForCipher(cipherName)
            if (expectedKeyLen < 0 || expectedIvLen < 0) {
                pushError(ctx, "Unknown cipher algorithm '$cipherName'")
                return@PhpFunction PhpValue.PhpBool.FALSE
            }
            val cipherBytes = if ((options and OPENSSL_RAW_DATA) != 0) {
                rawInput.toPhpBytes()
            } else {
                decodeBase64Strict(rawInput.toPhpString(ctx)) ?: run {
                    pushError(ctx, "Failed to base64 decode the input")
                    return@PhpFunction PhpValue.PhpBool.FALSE
                }
            }
            val fittedKey = fitBytes(keyBytes, expectedKeyLen)
            val fittedIv = if (expectedIvLen == 0) ByteArray(0) else fitBytes(ivBytes, expectedIvLen)
            val isAead = cipherName.endsWith("-gcm") || cipherName == "chacha20-poly1305"

            try {
                val decipher = KNodeCrypto.createDecipheriv(
                    cipherName,
                    KNodeBuffer.wrap(fittedKey),
                    KNodeBuffer.wrap(fittedIv),
                    if (isAead && tagArg != null && tagArg !is PhpValue.PhpNull) tagArg.toPhpBytes().size else null
                )
                if ((options and OPENSSL_ZERO_PADDING) != 0 || options == OPENSSL_NO_PADDING) {
                    decipher.setAutoPadding(false)
                }
                if (isAead && aadBytes.isNotEmpty()) {
                    decipher.setAAD(KNodeBuffer.wrap(aadBytes))
                }
                if (isAead && tagArg != null && tagArg !is PhpValue.PhpNull) {
                    decipher.setAuthTag(KNodeBuffer.wrap(tagArg.toPhpBytes()))
                }
                val p1 = decipher.update(KNodeBuffer.wrap(cipherBytes)).toByteArray()
                val p2 = decipher.final().toByteArray()
                PhpValue.PhpString.fromBytes(p1 + p2)
            } catch (t: Throwable) {
                if (t is CancellationException || t is Error || t is PhpExitSignal) throw t
                pushError(ctx, t.message ?: "openssl_decrypt failed")
                PhpValue.PhpBool.FALSE
            }
        })

        registerFunction("openssl_pkey_new", PhpFunction("openssl_pkey_new") { ctx, args ->
            val opts = args.getOrNull(0)?.get() as? PhpValue.PhpArray
            val keyType = opts?.get("private_key_type")?.toPhpInt()?.toInt() ?: OPENSSL_KEYTYPE_RSA
            val bits = opts?.get("private_key_bits")?.toPhpInt()?.toInt() ?: 2048
            val curve = opts?.get("curve_name")?.takeIf { it !is PhpValue.PhpNull }?.toPhpString(ctx) ?: "prime256v1"
            val knodeType = if (keyType == OPENSSL_KEYTYPE_EC) "ec" else "rsa"
            try {
                val pair: KNodeCryptoKeyPair = KphpAsyncBridge.awaitPromise(
                    KNodeCrypto.generateKeyPair(
                        knodeType,
                        KNodeKeyPairOptions(
                            modulusLength = bits,
                            namedCurve = if (knodeType == "ec") curve else null
                        )
                    )
                )
                val obj = PhpValue.PhpObject(asymKeyMeta, ctx)
                obj.nativeData = KeyHolder(pair.privateKeyPem, pair.publicKeyPem, keyType, bits)
                obj
            } catch (t: Throwable) {
                if (t is CancellationException || t is Error || t is PhpExitSignal) throw t
                pushError(ctx, t.message ?: "openssl_pkey_new failed")
                PhpValue.PhpBool.FALSE
            }
        })

        registerFunction(
            "openssl_pkey_export",
            PhpFunction(
                name = "openssl_pkey_export",
                parameters = listOf(
                    PhpParameterMeta("key", 0),
                    PhpParameterMeta("output", 1, byRef = true)
                )
            ) { ctx, args ->
                val holder = extractKeyHolder(ctx, args.getOrNull(0)?.get())
                val priv = holder?.privateKeyPem
                if (priv == null) {
                    pushError(ctx, "Cannot export private key")
                    return@PhpFunction PhpValue.PhpBool.FALSE
                }
                args.getOrNull(1)?.set(PhpValue.PhpString.fromString(priv))
                PhpValue.PhpBool.TRUE
            }
        )

        val getPubFn = PhpFunction("openssl_pkey_get_public") { ctx, args ->
            val arg0 = args.getOrNull(0)?.get() ?: return@PhpFunction PhpValue.PhpBool.FALSE
            val holder = extractKeyHolder(ctx, arg0) ?: return@PhpFunction PhpValue.PhpBool.FALSE
            val pub = holder.publicKeyPem ?: return@PhpFunction PhpValue.PhpBool.FALSE
            val obj = PhpValue.PhpObject(asymKeyMeta, ctx)
            obj.nativeData = holder.copy(privateKeyPem = null, publicKeyPem = pub)
            obj
        }
        registerFunction("openssl_pkey_get_public", getPubFn)
        registerFunction("openssl_get_publickey", PhpFunction("openssl_get_publickey", invoker = getPubFn.invoker))

        val getPrivFn = PhpFunction("openssl_pkey_get_private") { ctx, args ->
            val arg0 = args.getOrNull(0)?.get() ?: return@PhpFunction PhpValue.PhpBool.FALSE
            val holder = extractKeyHolder(ctx, arg0) ?: return@PhpFunction PhpValue.PhpBool.FALSE
            val priv = holder.privateKeyPem ?: return@PhpFunction PhpValue.PhpBool.FALSE
            val obj = PhpValue.PhpObject(asymKeyMeta, ctx)
            obj.nativeData = holder
            obj
        }
        registerFunction("openssl_pkey_get_private", getPrivFn)
        registerFunction("openssl_get_privatekey", PhpFunction("openssl_get_privatekey", invoker = getPrivFn.invoker))

        registerFunction("openssl_pkey_get_details", PhpFunction("openssl_pkey_get_details") { ctx, args ->
            val holder = extractKeyHolder(ctx, args.getOrNull(0)?.get()) ?: return@PhpFunction PhpValue.PhpBool.FALSE
            PhpValue.PhpArray.assocOf(
                "bits" to PhpValue.PhpInt(holder.bits.toLong()),
                "key" to PhpValue.PhpString.fromString(holder.publicKeyPem ?: ""),
                "type" to PhpValue.PhpInt(holder.type.toLong())
            )
        })

        registerFunction("openssl_pkey_free", PhpFunction("openssl_pkey_free") { _, _ -> PhpValue.PhpNull })

        registerFunction(
            "openssl_sign",
            PhpFunction(
                name = "openssl_sign",
                parameters = listOf(
                    PhpParameterMeta("data", 0),
                    PhpParameterMeta("signature", 1, byRef = true),
                    PhpParameterMeta("private_key", 2),
                    PhpParameterMeta("algorithm", 3, isOptional = true, hasDefault = true, defaultValue = PhpValue.PhpInt(OPENSSL_ALGO_SHA1.toLong()))
                )
            ) { ctx, args ->
                val data = (args.getOrNull(0)?.get() ?: PhpValue.PhpString.EMPTY).toPhpBytes()
                val sigRef = args.getOrNull(1)
                val holder = extractKeyHolder(ctx, args.getOrNull(2)?.get())
                val privPem = holder?.privateKeyPem
                if (privPem == null) {
                    pushError(ctx, "Invalid private key")
                    return@PhpFunction PhpValue.PhpBool.FALSE
                }
                val algo = resolveSignAlgorithm(ctx, args.getOrNull(3)?.get())
                try {
                    val sig = KNodeCrypto.sign(algo, KNodeBuffer.wrap(data), privPem).toByteArray()
                    sigRef?.set(PhpValue.PhpString.fromBytes(sig))
                    PhpValue.PhpBool.TRUE
                } catch (t: Throwable) {
                    if (t is CancellationException || t is Error || t is PhpExitSignal) throw t
                    pushError(ctx, t.message ?: "openssl_sign failed")
                    PhpValue.PhpBool.FALSE
                }
            }
        )

        registerFunction("openssl_verify", PhpFunction("openssl_verify") { ctx, args ->
            val data = (args.getOrNull(0)?.get() ?: PhpValue.PhpString.EMPTY).toPhpBytes()
            val sig = (args.getOrNull(1)?.get() ?: PhpValue.PhpString.EMPTY).toPhpBytes()
            val holder = extractKeyHolder(ctx, args.getOrNull(2)?.get())
            val pubPem = holder?.publicKeyPem
            if (pubPem == null) {
                pushError(ctx, "Invalid public key")
                return@PhpFunction PhpValue.PhpInt(-1L)
            }
            val algo = resolveSignAlgorithm(ctx, args.getOrNull(3)?.get())
            try {
                val ok = KNodeCrypto.verify(algo, KNodeBuffer.wrap(data), pubPem, KNodeBuffer.wrap(sig))
                PhpValue.PhpInt(if (ok) 1L else 0L)
            } catch (t: Throwable) {
                if (t is CancellationException || t is Error || t is PhpExitSignal) throw t
                pushError(ctx, t.message ?: "openssl_verify failed")
                PhpValue.PhpInt(-1L)
            }
        })

        registerFunction("openssl_x509_read", PhpFunction("openssl_x509_read") { ctx, args ->
            val raw = (args.getOrNull(0)?.get() ?: PhpValue.PhpString.EMPTY).toPhpBytes()
            val parsed = X509CertificateParser.parsePemOrDer(raw) ?: return@PhpFunction PhpValue.PhpBool.FALSE
            val obj = PhpValue.PhpObject(x509CertMeta, ctx)
            obj.nativeData = parsed
            obj
        })

        registerFunction("openssl_x509_parse", PhpFunction("openssl_x509_parse") { ctx, args ->
            val certArg = args.getOrNull(0)?.get()
            val parsed = if (certArg is PhpValue.PhpObject && certArg.nativeData is X509CertificateParser.ParsedCertificate) {
                certArg.nativeData as X509CertificateParser.ParsedCertificate
            } else {
                X509CertificateParser.parsePemOrDer((certArg ?: PhpValue.PhpString.EMPTY).toPhpBytes())
            } ?: return@PhpFunction PhpValue.PhpBool.FALSE

            val subjectArr = PhpValue.PhpArray().apply {
                for ((k, v) in parsed.subject) set(k, PhpValue.PhpString.fromString(v))
            }
            val issuerArr = PhpValue.PhpArray().apply {
                for ((k, v) in parsed.issuer) set(k, PhpValue.PhpString.fromString(v))
            }
            PhpValue.PhpArray.assocOf(
                "name" to PhpValue.PhpString.fromString(parsed.name),
                "subject" to subjectArr,
                "issuer" to issuerArr,
                "version" to PhpValue.PhpInt(parsed.version.toLong()),
                "serialNumber" to PhpValue.PhpString.fromString(parsed.serialNumber),
                "serialNumberHex" to PhpValue.PhpString.fromString(parsed.serialNumberHex),
                "validFrom" to PhpValue.PhpString.fromString(parsed.validFromRaw),
                "validTo" to PhpValue.PhpString.fromString(parsed.validToRaw),
                "validFrom_time_t" to PhpValue.PhpInt(parsed.validFromEpoch),
                "validTo_time_t" to PhpValue.PhpInt(parsed.validToEpoch),
                "signatureTypeSN" to PhpValue.PhpString.fromString(parsed.signatureAlg),
                "signatureTypeLN" to PhpValue.PhpString.fromString(parsed.signatureAlg)
            )
        })

        registerFunction("openssl_error_string", PhpFunction("openssl_error_string") { ctx, _ ->
            @Suppress("UNCHECKED_CAST")
            val queue = ctx.internalVars[ERR_QUEUE_KEY] as? MutableList<String>
            if (queue.isNullOrEmpty()) PhpValue.PhpBool.FALSE
            else PhpValue.PhpString.fromString(queue.removeAt(0))
        })
    }

    private fun decodeBase64Strict(raw: String): ByteArray? {
        if (raw.isEmpty()) return ByteArray(0)
        val cleaned = buildString(raw.length) {
            for (ch in raw) {
                if (ch == ' ' || ch == '\t' || ch == '\r' || ch == '\n') continue
                append(ch)
            }
        }
        if (cleaned.isEmpty()) return ByteArray(0)
        if (cleaned.length % 4 != 0) return null
        var seenPad = false
        var padCount = 0
        for (ch in cleaned) {
            if (ch == '=') {
                seenPad = true
                padCount++
                if (padCount > 2) return null
            } else {
                if (seenPad) return null
                val validChar = ch in 'A'..'Z' || ch in 'a'..'z' || ch in '0'..'9' || ch == '+' || ch == '/'
                if (!validChar) return null
            }
        }
        return try {
            KNodeBuffer.from(cleaned, KNodeBufferEncoding.BASE64).toByteArray()
        } catch (t: Throwable) {
            if (t is CancellationException || t is Error || t is PhpExitSignal) throw t
            null
        }
    }

    private fun pushError(ctx: PhpContext, msg: String) {
        @Suppress("UNCHECKED_CAST")
        val queue = (ctx.internalVars[ERR_QUEUE_KEY] as? MutableList<String>) ?: mutableListOf<String>().also {
            ctx.internalVars[ERR_QUEUE_KEY] = it
        }
        queue.add("error:00000000:lib(0):func(0):$msg")
    }

    private fun extractKeyHolder(ctx: PhpContext, arg: PhpValue?): KeyHolder? {
        if (arg == null || arg is PhpValue.PhpNull) return null
        if (arg is PhpValue.PhpObject && arg.nativeData is KeyHolder) {
            return arg.nativeData as KeyHolder
        }
        val pem = arg.toPhpString(ctx)
        if ("PRIVATE KEY" in pem) {
            return KeyHolder(privateKeyPem = pem, publicKeyPem = null, type = OPENSSL_KEYTYPE_RSA, bits = 2048)
        }
        if ("PUBLIC KEY" in pem) {
            return KeyHolder(privateKeyPem = null, publicKeyPem = pem, type = OPENSSL_KEYTYPE_RSA, bits = 2048)
        }
        return null
    }

    private fun resolveSignAlgorithm(ctx: PhpContext, arg: PhpValue?): String {
        if (arg == null || arg is PhpValue.PhpNull) return "sha1"
        if (arg is PhpValue.PhpInt) {
            return when (arg.value.toInt()) {
                OPENSSL_ALGO_MD5 -> "md5"
                OPENSSL_ALGO_SHA1 -> "sha1"
                OPENSSL_ALGO_SHA224 -> "sha224"
                OPENSSL_ALGO_SHA256 -> "sha256"
                OPENSSL_ALGO_SHA384 -> "sha384"
                OPENSSL_ALGO_SHA512 -> "sha512"
                else -> "sha256"
            }
        }
        return arg.toPhpString(ctx).lowercase()
    }

    private fun keyLengthForCipher(cipher: String): Int = when (cipher.lowercase()) {
        "aes-128-cbc", "aes-128-ctr", "aes-128-gcm", "aes-128-ecb" -> 16
        "aes-192-cbc", "aes-192-ctr", "aes-192-gcm", "aes-192-ecb" -> 24
        "aes-256-cbc", "aes-256-ctr", "aes-256-gcm", "aes-256-ecb", "chacha20-poly1305" -> 32
        else -> -1
    }

    private fun ivLengthForCipher(cipher: String): Int = when (cipher.lowercase()) {
        "aes-128-cbc", "aes-192-cbc", "aes-256-cbc",
        "aes-128-ctr", "aes-192-ctr", "aes-256-ctr" -> 16
        "aes-128-gcm", "aes-192-gcm", "aes-256-gcm", "chacha20-poly1305" -> 12
        "aes-128-ecb", "aes-192-ecb", "aes-256-ecb" -> 0
        else -> -1
    }

    private fun fitBytes(src: ByteArray, len: Int): ByteArray {
        val out = ByteArray(len)
        src.copyInto(out, 0, 0, minOf(src.size, len))
        return out
    }
}

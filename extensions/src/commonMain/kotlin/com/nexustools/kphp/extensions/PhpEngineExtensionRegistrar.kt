package com.nexustools.kphp.extensions

import com.nexustools.jitdynamo.ir.DynamoPrecompiledArtifactDescriptor
import com.nexustools.kphp.abi.KphpAbiCallContext
import com.nexustools.kphp.abi.KphpAbiFunctionEffectFlags
import com.nexustools.kphp.abi.KphpAbiValue
import com.nexustools.kphp.abi.KphpDefaultOptimizationRegistrar
import com.nexustools.kphp.abi.KphpExtensionDescriptor
import com.nexustools.kphp.abi.KphpExtensionRegistrar
import com.nexustools.kphp.abi.KphpLowercaseContractValidator
import com.nexustools.kphp.optimizer.PhpAstOptFun
import com.nexustools.kphp.runtime.PhpContext
import com.nexustools.kphp.runtime.PhpEngine
import com.nexustools.kphp.runtime.PhpError
import com.nexustools.kphp.runtime.PhpIdentifiers
import com.nexustools.kphp.runtime.PhpValue

/**
 * [KphpExtensionRegistrar] adapter bound to a live [PhpEngine], allowing modular
 * [com.nexustools.kphp.abi.KphpExtensionProvider] implementations and native C ABI plugins
 * to register extensions, constants, functions, optimization metadata, INI defaults, and
 * diagnostics directly onto an engine.
 */
class PhpEngineExtensionRegistrar(
    val engine: PhpEngine
) : KphpExtensionRegistrar {
    private val descriptors: LinkedHashMap<String, KphpExtensionDescriptor> = LinkedHashMap()
    private val iniDefaultsMap: LinkedHashMap<String, String> = LinkedHashMap()
    private val optimizationDescriptorsList: MutableList<DynamoPrecompiledArtifactDescriptor> = mutableListOf()
    private val shutdownHooksList: MutableList<() -> Unit> = mutableListOf()
    private var lastErr: String? = null

    override val optimizationRegistrar: KphpDefaultOptimizationRegistrar = KphpDefaultOptimizationRegistrar()

    override val registeredDescriptors: Map<String, KphpExtensionDescriptor>
        get() = descriptors

    override val lastError: String?
        get() = lastErr

    override val runtimeEngineHandle: Any?
        get() = engine

    val iniDefaults: Map<String, String>
        get() = iniDefaultsMap

    val optimizationDescriptors: List<DynamoPrecompiledArtifactDescriptor>
        get() = optimizationDescriptorsList.toList()

    override fun registerExtensionMetadata(descriptor: KphpExtensionDescriptor) {
        descriptors[descriptor.name.lowercase()] = descriptor
    }

    override fun registerConstantNull(name: String) {
        engine.registerConstant(name, PhpValue.PhpNull)
    }

    override fun registerConstantBool(name: String, value: Boolean) {
        engine.registerConstant(name, PhpValue.PhpBool.of(value))
    }

    override fun registerConstantInt(name: String, value: Long) {
        engine.registerConstant(name, PhpValue.PhpInt(value))
    }

    override fun registerConstantFloat(name: String, value: Double) {
        engine.registerConstant(name, PhpValue.PhpFloat(value))
    }

    override fun registerConstantString(name: String, value: String) {
        engine.registerConstant(name, PhpValue.PhpString.fromString(value))
    }

    override fun registerConstantBytes(name: String, value: ByteArray) {
        engine.registerConstant(name, PhpValue.PhpString.fromBytes(value))
    }

    override fun registerFunction(
        name: String,
        astOptimizer: PhpAstOptFun?,
        handler: (KphpAbiCallContext, List<KphpAbiValue>) -> KphpAbiValue
    ) {
        registerFunctionWithEffects(name, KphpAbiFunctionEffectFlags.NONE, astOptimizer, handler)
    }

    override fun registerFunctionWithEffects(
        name: String,
        effectFlags: Int,
        astOptimizer: PhpAstOptFun?,
        handler: (KphpAbiCallContext, List<KphpAbiValue>) -> KphpAbiValue
    ) {
        val canonical = if (KphpLowercaseContractValidator.isCanonicalLowercaseKey(name)) {
            name
        } else {
            PhpIdentifiers.normalizeRegistryName(name)
        }
        engine.registerFunction(name, astOptimizer = astOptimizer) { ctx, args ->
            val abiArgs = args.map { ref -> toAbiValue(ctx, ref.get()) }
            val callCtx = object : KphpAbiCallContext {
                override val lastError: String?
                    get() = this@PhpEngineExtensionRegistrar.lastErr

                override fun log(level: Int, message: String) {
                    val phpLevel = when (level) {
                        0, 1 -> PhpError.E_NOTICE
                        2 -> PhpError.E_WARNING
                        else -> PhpError.E_USER_ERROR
                    }
                    ctx.triggerError(message, phpLevel)
                }

                override fun setLastError(message: String) {
                    this@PhpEngineExtensionRegistrar.setLastError(message)
                }
            }
            fromAbiValue(handler(callCtx, abiArgs))
        }
        if (astOptimizer != null) {
            optimizationRegistrar.registerAstOptFun(canonical, astOptimizer)
        }
        if (effectFlags != KphpAbiFunctionEffectFlags.NONE) {
            optimizationRegistrar.registerFunctionEffects(
                canonical,
                KphpAbiFunctionEffectFlags.toDynamoEffects(effectFlags)
            )
        }
    }

    override fun registerOptimizationDescriptor(
        kindTag: String,
        key: String,
        payload: ByteArray
    ) {
        val descriptor = DynamoPrecompiledArtifactDescriptor(
            kindTag = kindTag,
            key = key,
            binaryPayload = payload.copyOf()
        )
        optimizationDescriptorsList.add(descriptor)
        engine.internalVars["kphp_opt_descriptors"] = optimizationDescriptorsList.toList()
    }

    override fun registerIniDefault(key: String, value: String) {
        val canonicalKey = if (KphpLowercaseContractValidator.isCanonicalLowercaseKey(key)) {
            key
        } else {
            PhpIdentifiers.normalizeRegistryName(key)
        }
        iniDefaultsMap[canonicalKey] = value
        engine.internalVars["ini_default:$canonicalKey"] = value
    }

    override fun logMessage(level: Int, message: String) {
        engine.internalVars["last_log_level"] = level
        engine.internalVars["last_log_message"] = message
    }

    override fun setLastError(message: String) {
        lastErr = message
        engine.internalVars["last_abi_error"] = message
    }

    override fun registerShutdownHook(hook: () -> Unit) {
        shutdownHooksList.add(hook)
    }

    fun runShutdownHooks() {
        for (hook in shutdownHooksList.asReversed()) {
            hook()
        }
        shutdownHooksList.clear()
    }

    private fun toAbiValue(ctx: PhpContext, value: PhpValue): KphpAbiValue = when (value) {
        PhpValue.PhpNull -> KphpAbiValue.Null
        is PhpValue.PhpBool -> KphpAbiValue.Bool(value.value)
        is PhpValue.PhpInt -> KphpAbiValue.IntVal(value.value)
        is PhpValue.PhpFloat -> KphpAbiValue.FloatVal(value.value)
        is PhpValue.PhpString -> {
            val bytes = value.asBytes()
            if (isValidUtf8(bytes)) KphpAbiValue.Str(value.asUtf8String()) else KphpAbiValue.Bytes(bytes)
        }
        else -> KphpAbiValue.Str(value.toPhpString(ctx))
    }

    private fun isValidUtf8(bytes: ByteArray): Boolean {
        var i = 0
        val n = bytes.size
        while (i < n) {
            val b0 = bytes[i].toInt() and 0xFF
            if (b0 < 0x80) {
                i++
                continue
            }
            val expectedBytes: Int
            var codePoint: Int
            when {
                (b0 and 0xE0) == 0xC0 -> {
                    expectedBytes = 2
                    codePoint = b0 and 0x1F
                    if (codePoint < 2) return false // overlong
                }
                (b0 and 0xF0) == 0xE0 -> {
                    expectedBytes = 3
                    codePoint = b0 and 0x0F
                }
                (b0 and 0xF8) == 0xF0 -> {
                    expectedBytes = 4
                    codePoint = b0 and 0x07
                }
                else -> return false
            }
            if (i + expectedBytes > n) return false
            for (j in 1 until expectedBytes) {
                val bx = bytes[i + j].toInt() and 0xFF
                if ((bx and 0xC0) != 0x80) return false
                codePoint = (codePoint shl 6) or (bx and 0x3F)
            }
            if (expectedBytes == 3 && (codePoint < 0x800 || codePoint in 0xD800..0xDFFF)) return false
            if (expectedBytes == 4 && (codePoint < 0x10000 || codePoint > 0x10FFFF)) return false
            i += expectedBytes
        }
        return true
    }

    private fun fromAbiValue(value: KphpAbiValue): PhpValue = when (value) {
        KphpAbiValue.Null -> PhpValue.PhpNull
        is KphpAbiValue.Bool -> PhpValue.PhpBool.of(value.value)
        is KphpAbiValue.IntVal -> PhpValue.PhpInt(value.value)
        is KphpAbiValue.FloatVal -> PhpValue.PhpFloat(value.value)
        is KphpAbiValue.Str -> PhpValue.PhpString.fromString(value.value)
        is KphpAbiValue.Bytes -> PhpValue.PhpString.fromBytes(value.value)
    }
}

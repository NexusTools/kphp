package com.nexustools.kphp.abi

import com.nexustools.kphp.optimizer.PhpAstOptFun

/**
 * Host registrar contract passed into [KphpExtensionProvider.register] and bridged
 * to native consumer libraries through [KphpNativeHostAbiBridge].
 */
interface KphpExtensionRegistrar {
    val abiVersion: Int
        get() = KphpExtensionAbiVersion.ABI_VERSION

    val registeredDescriptors: Map<String, KphpExtensionDescriptor>

    val lastError: String?

    val runtimeEngineHandle: Any?
        get() = null

    val optimizationRegistrar: KphpOptimizationRegistrar?
        get() = null

    fun registerExtensionMetadata(descriptor: KphpExtensionDescriptor)

    fun registerConstantNull(name: String)

    fun registerConstantBool(name: String, value: Boolean)

    fun registerConstantInt(name: String, value: Long)

    fun registerConstantFloat(name: String, value: Double)

    fun registerConstantString(name: String, value: String)

    fun registerConstantBytes(name: String, value: ByteArray)

    fun registerFunction(
        name: String,
        astOptimizer: PhpAstOptFun? = null,
        handler: (KphpAbiCallContext, List<KphpAbiValue>) -> KphpAbiValue
    )

    fun registerFunctionWithEffects(
        name: String,
        effectFlags: Int,
        astOptimizer: PhpAstOptFun? = null,
        handler: (KphpAbiCallContext, List<KphpAbiValue>) -> KphpAbiValue
    ) {
        registerFunction(name, astOptimizer, handler)
        if (effectFlags != KphpAbiFunctionEffectFlags.NONE) {
            val canonical = name.trimStart('\\').replace("\\", "$$").lowercase()
            optimizationRegistrar?.registerFunctionEffects(
                canonical,
                KphpAbiFunctionEffectFlags.toDynamoEffects(effectFlags)
            )
        }
    }

    fun registerOptimizationDescriptor(
        kindTag: String,
        key: String,
        payload: ByteArray = ByteArray(0)
    ) {}

    fun registerIniDefault(key: String, value: String)

    fun logMessage(level: Int, message: String)

    fun setLastError(message: String)

    fun registerShutdownHook(hook: () -> Unit)
}

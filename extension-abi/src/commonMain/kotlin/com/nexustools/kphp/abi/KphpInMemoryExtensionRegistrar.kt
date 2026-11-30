package com.nexustools.kphp.abi

import com.nexustools.jitdynamo.ir.DynamoPrecompiledArtifactDescriptor
import com.nexustools.kphp.optimizer.PhpAstOptFun

/**
 * Standalone in-memory [KphpExtensionRegistrar] implementation suitable for host
 * inspection, cross-ABI testing, and consumer plugin verification.
 */
class KphpInMemoryExtensionRegistrar : KphpExtensionRegistrar {
    private val descriptors = LinkedHashMap<String, KphpExtensionDescriptor>()
    private val constantsMap = LinkedHashMap<String, KphpAbiValue>()
    private val functionsMap = LinkedHashMap<String, RegisteredFunction>()
    private val iniDefaultsMap = LinkedHashMap<String, String>()
    private val optimizationDescriptorsList = mutableListOf<DynamoPrecompiledArtifactDescriptor>()
    private val logEntries = mutableListOf<Pair<Int, String>>()
    private val shutdownHooks = mutableListOf<() -> Unit>()
    private var lastErrorMessage: String? = null

    override val optimizationRegistrar: KphpDefaultOptimizationRegistrar = KphpDefaultOptimizationRegistrar()

    data class RegisteredFunction(
        val name: String,
        val astOptimizer: PhpAstOptFun?,
        val handler: (KphpAbiCallContext, List<KphpAbiValue>) -> KphpAbiValue,
        val effectFlags: Int = KphpAbiFunctionEffectFlags.NONE
    )

    private val callContext = object : KphpAbiCallContext {
        override val lastError: String?
            get() = lastErrorMessage

        override fun log(level: Int, message: String) {
            logMessage(level, message)
        }

        override fun setLastError(message: String) {
            this@KphpInMemoryExtensionRegistrar.setLastError(message)
        }
    }

    override val registeredDescriptors: Map<String, KphpExtensionDescriptor>
        get() = descriptors.toMap()

    override val lastError: String?
        get() = lastErrorMessage

    val constants: Map<String, KphpAbiValue>
        get() = constantsMap.toMap()

    val functions: Map<String, RegisteredFunction>
        get() = functionsMap.toMap()

    val iniDefaults: Map<String, String>
        get() = iniDefaultsMap.toMap()

    val optimizationDescriptors: List<DynamoPrecompiledArtifactDescriptor>
        get() = optimizationDescriptorsList.toList()

    val logs: List<Pair<Int, String>>
        get() = logEntries.toList()

    override fun registerExtensionMetadata(descriptor: KphpExtensionDescriptor) {
        KphpExtensionAbiVersion.requireCompatible(descriptor.name, descriptor.abiVersion)
        descriptors[descriptor.name.trimStart('\\').replace("\\", "$$").lowercase()] = descriptor
    }

    private fun canonicalConstantKey(name: String): String {
        val clean = name.trimStart('\\').replace("\\", "$$")
        val sep = clean.lastIndexOf("$$")
        if (sep < 0) return clean
        return clean.substring(0, sep).lowercase() + "$$" + clean.substring(sep + 2)
    }

    override fun registerConstantNull(name: String) {
        constantsMap[canonicalConstantKey(name)] = KphpAbiValue.Null
    }

    override fun registerConstantBool(name: String, value: Boolean) {
        constantsMap[canonicalConstantKey(name)] = KphpAbiValue.Bool(value)
    }

    override fun registerConstantInt(name: String, value: Long) {
        constantsMap[canonicalConstantKey(name)] = KphpAbiValue.IntVal(value)
    }

    override fun registerConstantFloat(name: String, value: Double) {
        constantsMap[canonicalConstantKey(name)] = KphpAbiValue.FloatVal(value)
    }

    override fun registerConstantString(name: String, value: String) {
        constantsMap[canonicalConstantKey(name)] = KphpAbiValue.Str(value)
    }

    override fun registerConstantBytes(name: String, value: ByteArray) {
        constantsMap[canonicalConstantKey(name)] = KphpAbiValue.Bytes(value.copyOf())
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
        val raw = name.trimStart('\\')
        val clean = raw.replace("\\", "$$").lowercase()
        functionsMap[clean] = RegisteredFunction(raw, astOptimizer, handler, effectFlags)
        if (astOptimizer != null) {
            optimizationRegistrar.registerAstOptFun(clean, astOptimizer)
        }
        if (effectFlags != KphpAbiFunctionEffectFlags.NONE) {
            optimizationRegistrar.registerFunctionEffects(
                clean,
                KphpAbiFunctionEffectFlags.toDynamoEffects(effectFlags)
            )
        }
    }

    override fun registerOptimizationDescriptor(
        kindTag: String,
        key: String,
        payload: ByteArray
    ) {
        optimizationDescriptorsList.add(
            DynamoPrecompiledArtifactDescriptor(
                kindTag = kindTag,
                key = key,
                binaryPayload = payload.copyOf()
            )
        )
    }

    override fun registerIniDefault(key: String, value: String) {
        iniDefaultsMap[key.trimStart('\\').replace("\\", "$$").lowercase()] = value
    }

    override fun logMessage(level: Int, message: String) {
        logEntries.add(level to message)
    }

    override fun setLastError(message: String) {
        lastErrorMessage = message
    }

    override fun registerShutdownHook(hook: () -> Unit) {
        shutdownHooks.add(hook)
    }

    fun invokeFunction(name: String, args: List<KphpAbiValue> = emptyList()): KphpAbiValue {
        val fn = functionsMap[name.trimStart('\\').lowercase()]
            ?: throw KphpExtensionLoadException("Function '$name' is not registered in registrar")
        return fn.handler(callContext, args)
    }

    fun shutdown() {
        for (hook in shutdownHooks.asReversed()) {
            hook()
        }
        shutdownHooks.clear()
    }
}

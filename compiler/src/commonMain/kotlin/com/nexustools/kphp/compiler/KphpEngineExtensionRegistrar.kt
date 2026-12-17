package com.nexustools.kphp.compiler

import com.nexustools.jitdynamo.ir.DynamoFunctionEffects
import com.nexustools.kphp.abi.KphpAbiCallContext
import com.nexustools.kphp.abi.KphpAbiFunctionEffectFlags
import com.nexustools.kphp.abi.KphpAbiValue
import com.nexustools.kphp.abi.KphpDefaultOptimizationRegistrar
import com.nexustools.kphp.abi.KphpExtensionAbiVersion
import com.nexustools.kphp.abi.KphpExtensionDescriptor
import com.nexustools.kphp.abi.KphpExtensionLoader
import com.nexustools.kphp.abi.KphpExtensionProvider
import com.nexustools.kphp.abi.KphpExtensionRegistrar
import com.nexustools.kphp.abi.KphpLoadedExtension
import com.nexustools.kphp.abi.KphpOptimizationRegistrar
import com.nexustools.kphp.abi.KphpOptimizingExtension
import com.nexustools.kphp.optimizer.PhpAstOptFun
import com.nexustools.kphp.runtime.PhpContext
import com.nexustools.kphp.runtime.PhpEngine
import com.nexustools.kphp.runtime.PhpExtension
import com.nexustools.kphp.runtime.PhpFunction
import com.nexustools.kphp.runtime.PhpIdentifiers
import com.nexustools.kphp.runtime.PhpValue

/**
 * Bridges [KphpExtensionRegistrar] and [KphpExtensionLoader] directly onto a live [PhpEngine],
 * registering dynamic native/JVM/bundled extensions' constants, functions, optimization hooks,
 * INI defaults, and shutdown hooks into PHP execution contexts.
 */
class KphpEngineExtensionRegistrar(
    val engine: PhpEngine,
    override val optimizationRegistrar: KphpOptimizationRegistrar = KphpDefaultOptimizationRegistrar()
) : KphpExtensionRegistrar {
    private val descriptors = LinkedHashMap<String, KphpExtensionDescriptor>()
    private val iniDefaultsMap = LinkedHashMap<String, String>()
    private val optimizationDescriptorsList = mutableListOf<Triple<String, String, ByteArray>>()
    private val shutdownHooks = mutableListOf<() -> Unit>()
    private val loadedExtensions = mutableListOf<KphpLoadedExtension>()
    private var lastErrorMessage: String? = null

    var configVersion: Long = 0L
        private set

    val optimizationDescriptors: List<Triple<String, String, ByteArray>>
        get() = optimizationDescriptorsList.toList()

    private val abiCallContext = object : KphpAbiCallContext {
        override val lastError: String?
            get() = lastErrorMessage

        override fun log(level: Int, message: String) {
            logMessage(level, message)
        }

        override fun setLastError(message: String) {
            this@KphpEngineExtensionRegistrar.setLastError(message)
        }
    }

    override val registeredDescriptors: Map<String, KphpExtensionDescriptor>
        get() = descriptors.toMap()

    override val lastError: String?
        get() = lastErrorMessage

    override val runtimeEngineHandle: Any?
        get() = engine

    val iniDefaults: Map<String, String>
        get() = iniDefaultsMap.toMap()

    override fun registerExtensionMetadata(descriptor: KphpExtensionDescriptor) {
        KphpExtensionAbiVersion.requireCompatible(descriptor.name, descriptor.abiVersion)
        val key = descriptor.name.lowercase()
        descriptors[key] = descriptor
        if (!engine.extensions.containsKey(key)) {
            engine.extensions[key] = object : PhpExtension() {
                override val name: String = descriptor.name
                override val version: String = descriptor.version
                override fun onInit(engine: PhpEngine) = Unit
            }
        }
        configVersion++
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
        val clean = name.trimStart('\\')
        val fn = PhpFunction(name = clean, astOptimizer = astOptimizer) { ctx, refs ->
            val abiArgs = refs.map { toAbiValue(it.get(), ctx) }
            val res = handler(abiCallContext, abiArgs)
            fromAbiValue(res)
        }
        engine.registerFunction(fn)
        if (astOptimizer != null) {
            optimizationRegistrar.registerAstOptFun(fn.registryName, astOptimizer)
        }
        configVersion++
    }

    override fun registerFunctionWithEffects(
        name: String,
        effectFlags: Int,
        astOptimizer: PhpAstOptFun?,
        handler: (KphpAbiCallContext, List<KphpAbiValue>) -> KphpAbiValue
    ) {
        registerFunction(name, astOptimizer, handler)
        if (effectFlags != KphpAbiFunctionEffectFlags.NONE) {
            val canonical = PhpIdentifiers.normalizeRegistryName(name)
            val effects: DynamoFunctionEffects = KphpAbiFunctionEffectFlags.toDynamoEffects(effectFlags)
            optimizationRegistrar.registerFunctionEffects(canonical, effects)
            configVersion++
        }
    }

    override fun registerOptimizationDescriptor(
        kindTag: String,
        key: String,
        payload: ByteArray
    ) {
        optimizationDescriptorsList.add(Triple(kindTag, key, payload.copyOf()))
        @Suppress("UNCHECKED_CAST")
        val existing = engine.internalVars.getOrPut("ext_optimization_descriptors") {
            mutableListOf<Triple<String, String, ByteArray>>()
        } as MutableList<Triple<String, String, ByteArray>>
        existing.add(Triple(kindTag, key, payload.copyOf()))
        configVersion++
    }

    override fun registerIniDefault(key: String, value: String) {
        val normKey = key.lowercase()
        iniDefaultsMap[normKey] = value
        @Suppress("UNCHECKED_CAST")
        val map = engine.internalVars.getOrPut("ext_ini_defaults") { LinkedHashMap<String, String>() } as MutableMap<String, String>
        map[normKey] = value
        configVersion++
    }

    override fun logMessage(level: Int, message: String) {
        @Suppress("UNCHECKED_CAST")
        val logs = engine.internalVars.getOrPut("ext_logs") { mutableListOf<Pair<Int, String>>() } as MutableList<Pair<Int, String>>
        logs.add(level to message)
    }

    override fun setLastError(message: String) {
        lastErrorMessage = message
    }

    override fun registerShutdownHook(hook: () -> Unit) {
        shutdownHooks.add(hook)
    }

    fun registerProvider(provider: KphpExtensionProvider): KphpLoadedExtension {
        registerExtensionMetadata(provider.descriptor)
        provider.register(this)
        provider.registerOptimizations(optimizationRegistrar)
        val ext = engine.extensions[provider.descriptor.name.lowercase()]
        if (ext is KphpOptimizingExtension) {
            ext.registerOptimizations(optimizationRegistrar)
        }
        val loaded = KphpLoadedExtension(provider.descriptor, source = "provider:${provider.descriptor.name}")
        loadedExtensions.add(loaded)
        configVersion++
        return loaded
    }

    fun loadAllBundled(): List<KphpLoadedExtension> {
        val loaded = KphpExtensionLoader.loadAllBundled(this)
        loadedExtensions.addAll(loaded)
        configVersion++
        return loaded
    }

    fun loadDynamicLibrary(
        path: String,
        extensionName: String,
        entryClassName: String? = null
    ): KphpLoadedExtension {
        val loaded = KphpExtensionLoader.loadDynamicLibrary(path, extensionName, this, entryClassName)
        loadedExtensions.add(loaded)
        configVersion++
        return loaded
    }

    fun shutdownAll() {
        for (ext in loadedExtensions.asReversed()) {
            ext.unload()
        }
        loadedExtensions.clear()
        for (hook in shutdownHooks.asReversed()) {
            hook()
        }
        shutdownHooks.clear()
        configVersion++
    }

    companion object {
        fun toAbiValue(value: PhpValue, ctx: PhpContext? = null): KphpAbiValue = when (value) {
            PhpValue.PhpNull -> KphpAbiValue.Null
            is PhpValue.PhpBool -> KphpAbiValue.Bool(value.value)
            is PhpValue.PhpInt -> KphpAbiValue.IntVal(value.value)
            is PhpValue.PhpFloat -> KphpAbiValue.FloatVal(value.value)
            is PhpValue.PhpString -> KphpAbiValue.Bytes(value.asBytes())
            else -> KphpAbiValue.Str(if (ctx != null) value.toPhpString(ctx) else value.toPhpString())
        }

        fun fromAbiValue(value: KphpAbiValue): PhpValue = when (value) {
            KphpAbiValue.Null -> PhpValue.PhpNull
            is KphpAbiValue.Bool -> PhpValue.PhpBool.of(value.value)
            is KphpAbiValue.IntVal -> PhpValue.PhpInt(value.value)
            is KphpAbiValue.FloatVal -> PhpValue.PhpFloat(value.value)
            is KphpAbiValue.Str -> PhpValue.PhpString.fromString(value.value)
            is KphpAbiValue.Bytes -> PhpValue.PhpString.fromBytes(value.value)
        }
    }
}

package com.nexustools.kphp.runtime

import com.nexustools.knode.buffer.KNodeBufferEncoding
import com.nexustools.knode.modules.crypto.KNodeCrypto
import com.nexustools.knode.modules.os.KNodeOs
import com.nexustools.knode.modules.path.KNodePath
import com.nexustools.knode.runtime.KNodePlatformLock
import com.nexustools.knode.runtime.KNodeProcess
import kotlin.concurrent.Volatile
import kotlin.coroutines.cancellation.CancellationException
import com.nexustools.kphp.optimizer.PhpAstOptFun
import com.nexustools.kphp.optimizer.PhpBuiltinOptFuns
import com.nexustools.kphp.optimizer.PhpCompileTimeValue
import com.nexustools.kphp.optimizer.PhpEngineCompileConfig
import com.nexustools.kphp.runtime.stdlib.ArraysStdlib
import com.nexustools.kphp.runtime.stdlib.CoreStdlib
import com.nexustools.kphp.runtime.stdlib.DateTimeStdlib
import com.nexustools.kphp.runtime.stdlib.EnumStdlib
import com.nexustools.kphp.runtime.stdlib.ErrorHandlingStdlib
import com.nexustools.kphp.runtime.stdlib.ExecStdlib
import com.nexustools.kphp.runtime.stdlib.FiberStdlib
import com.nexustools.kphp.runtime.stdlib.FileSystemStdlib
import com.nexustools.kphp.runtime.stdlib.MathStdlib
import com.nexustools.kphp.runtime.stdlib.NetworkingStdlib
import com.nexustools.kphp.runtime.stdlib.OutputBufferStdlib
import com.nexustools.kphp.runtime.stdlib.ReflectionStdlib
import com.nexustools.kphp.runtime.stdlib.StreamsStdlib
import com.nexustools.kphp.runtime.stdlib.StringsStdlib
import com.nexustools.kphp.runtime.stdlib.VariablesStdlib

/**
 * Shared PHP 8.5 engine managing canonical builtin & extension registries, PHP 8 exact constants,
 * class autoload resolvers, compile-time [PhpAstOptFun] hooks, [AutoCloseable] engine/file-cache
 * scopes, and [PhpContext] request instances.
 */
class PhpEngine(
    extensions: List<PhpExtension> = emptyList(),
    extraConstants: Map<String, PhpValue> = emptyMap(),
    extraFunctions: Map<String, PhpFunction> = emptyMap(),
    extraClasses: Map<String, PhpClassMeta> = emptyMap()
) : AutoCloseable {
    val extensions: LinkedHashMap<String, PhpExtension> = LinkedHashMap()
    val constants: LinkedHashMap<String, PhpValue> = LinkedHashMap()
    val defines: LinkedHashMap<String, Boolean> = LinkedHashMap()
    val constantOriginalNames: LinkedHashMap<String, String> = LinkedHashMap()
    val functions: LinkedHashMap<String, PhpFunction> = LinkedHashMap()
    val classes: LinkedHashMap<String, PhpClassMeta> = LinkedHashMap()
    val interfaces: LinkedHashMap<String, PhpInterfaceMeta> = LinkedHashMap()
    val traits: LinkedHashMap<String, PhpTraitMeta> = LinkedHashMap()
    val enums: LinkedHashMap<String, PhpEnumMeta> = LinkedHashMap()
    val iniDefaults: LinkedHashMap<String, String> = LinkedHashMap()
    val internalVars: LinkedHashMap<String, Any?> = LinkedHashMap()
    val contexts: LinkedHashSet<PhpContext> = LinkedHashSet()

    private val engineLock = KNodePlatformLock()

    @Volatile
    private var _configVersion: Long = 1L

    /**
     * Monotonically incremented whenever constants, functions, classes, interfaces, traits,
     * enums, INI defaults, or extensions are registered, enabling downstream bundle caching.
     */
    val configVersion: Long
        get() = _configVersion

    private val classResolvers: MutableList<(PhpContext, String) -> Unit> = mutableListOf()
    private val resolvingByContext: MutableMap<PhpContext, MutableSet<String>> = LinkedHashMap()
    private val engineScopes: LinkedHashMap<String, AutoCloseable> = LinkedHashMap()
    private val fileInvalidationListeners: MutableList<(Collection<String>) -> Unit> = mutableListOf()
    private val shutdownHooks: MutableList<() -> Unit> = mutableListOf()

    init {
        registerCoreConstants()
        registerCoreInterfaces()
        registerCoreClasses()
        registerStdlibModules()

        for ((k, v) in extraConstants) registerConstant(k, v)
        for ((_, fn) in extraFunctions) registerFunction(fn)
        for ((_, cls) in extraClasses) registerClass(cls)
        for (ext in extensions) registerExtension(ext)
    }

    private fun registerCoreConstants() {
        val osName = when (KNodeOs.platform()) {
            "win32" -> "WINNT"
            "darwin" -> "Darwin"
            else -> "Linux"
        }
        val osFamily = when (KNodeOs.platform()) {
            "win32" -> "Windows"
            "darwin" -> "Darwin"
            else -> "Linux"
        }
        registerConstant("PHP_VERSION", PhpValue.PhpString.fromString(VERSION))
        registerConstant("PHP_MAJOR_VERSION", PhpValue.PhpInt.of(8L))
        registerConstant("PHP_MINOR_VERSION", PhpValue.PhpInt.of(5L))
        registerConstant("PHP_RELEASE_VERSION", PhpValue.PhpInt.ZERO)
        registerConstant("PHP_VERSION_ID", PhpValue.PhpInt(80500L))
        registerConstant("PHP_ENGINE", PhpValue.PhpString.fromString("kphp"))
        registerConstant("PHP_OS", PhpValue.PhpString.fromString(osName))
        registerConstant("PHP_OS_FAMILY", PhpValue.PhpString.fromString(osFamily))
        registerConstant("PHP_SAPI", PhpValue.PhpString.fromString("cli"))
        registerConstant("PHP_EOL", PhpValue.PhpString.fromString(KNodeOs.eol))
        registerConstant("PHP_INT_SIZE", PhpValue.PhpInt.of(8L))
        registerConstant("PHP_INT_MAX", PhpValue.PhpInt(Long.MAX_VALUE))
        registerConstant("PHP_INT_MIN", PhpValue.PhpInt(Long.MIN_VALUE))
        registerConstant("PHP_FLOAT_MAX", PhpValue.PhpFloat(Double.MAX_VALUE))
        registerConstant("PHP_FLOAT_MIN", PhpValue.PhpFloat(Double.MIN_VALUE))
        registerConstant("DIRECTORY_SEPARATOR", PhpValue.PhpString.fromString(KNodePath.sep))
        registerConstant("PATH_SEPARATOR", PhpValue.PhpString.fromString(KNodePath.delimiter))
        registerConstant("TRUE", PhpValue.PhpBool.TRUE)
        registerConstant("FALSE", PhpValue.PhpBool.FALSE)
        registerConstant("NULL", PhpValue.PhpNull)

        registerConstant("E_ERROR", PhpValue.PhpInt.of(PhpError.E_ERROR))
        registerConstant("E_WARNING", PhpValue.PhpInt.of(PhpError.E_WARNING))
        registerConstant("E_PARSE", PhpValue.PhpInt.of(PhpError.E_PARSE))
        registerConstant("E_NOTICE", PhpValue.PhpInt.of(PhpError.E_NOTICE))
        registerConstant("E_CORE_ERROR", PhpValue.PhpInt.of(PhpError.E_CORE_ERROR))
        registerConstant("E_CORE_WARNING", PhpValue.PhpInt.of(PhpError.E_CORE_WARNING))
        registerConstant("E_COMPILE_ERROR", PhpValue.PhpInt.of(PhpError.E_COMPILE_ERROR))
        registerConstant("E_COMPILE_WARNING", PhpValue.PhpInt.of(PhpError.E_COMPILE_WARNING))
        registerConstant("E_USER_ERROR", PhpValue.PhpInt.of(PhpError.E_USER_ERROR))
        registerConstant("E_USER_WARNING", PhpValue.PhpInt.of(PhpError.E_USER_WARNING))
        registerConstant("E_USER_NOTICE", PhpValue.PhpInt.of(PhpError.E_USER_NOTICE))
        registerConstant("E_STRICT", PhpValue.PhpInt.of(PhpError.E_STRICT))
        registerConstant("E_RECOVERABLE_ERROR", PhpValue.PhpInt.of(PhpError.E_RECOVERABLE_ERROR))
        registerConstant("E_DEPRECATED", PhpValue.PhpInt.of(PhpError.E_DEPRECATED))
        registerConstant("E_USER_DEPRECATED", PhpValue.PhpInt.of(PhpError.E_USER_DEPRECATED))
        registerConstant("E_ALL", PhpValue.PhpInt(PhpError.E_ALL.toLong()))
    }

    private fun registerCoreInterfaces() {
        val traversable = PhpInterfaceMeta("Traversable")
        val iterator = PhpInterfaceMeta("Iterator", listOf(traversable))
        val iteratorAggregate = PhpInterfaceMeta("IteratorAggregate", listOf(traversable))
        val arrayAccess = PhpInterfaceMeta("ArrayAccess")
        val countable = PhpInterfaceMeta("Countable")
        val serializable = PhpInterfaceMeta("Serializable")
        val jsonSerializable = PhpInterfaceMeta("JsonSerializable")
        val stringable = PhpInterfaceMeta("Stringable")
        val throwable = PhpInterfaceMeta("Throwable", listOf(stringable))
        val unitEnum = PhpInterfaceMeta("UnitEnum")
        val backedEnum = PhpInterfaceMeta("BackedEnum", listOf(unitEnum))
        val dateTimeInterface = PhpInterfaceMeta("DateTimeInterface")

        listOf(
            traversable, iterator, iteratorAggregate, arrayAccess, countable,
            serializable, jsonSerializable, stringable, throwable, unitEnum, backedEnum, dateTimeInterface
        ).forEach(::registerInterface)
    }

    private fun registerCoreClasses() {
        registerClass(PhpClassMeta("stdClass"))
        registerClass(PhpClassMeta("__PHP_Incomplete_Class"))
    }

    private fun registerStdlibModules() {
        CoreStdlib.register(this)
        StringsStdlib.register(this)
        ArraysStdlib.register(this)
        VariablesStdlib.register(this)
        FileSystemStdlib.register(this)
        StreamsStdlib.register(this)
        DateTimeStdlib.register(this)
        MathStdlib.register(this)
        NetworkingStdlib.register(this)
        OutputBufferStdlib.register(this)
        ErrorHandlingStdlib.register(this)
        ReflectionStdlib.register(this)
        ExecStdlib.register(this)
        FiberStdlib.register(this)
        EnumStdlib.register(this)
    }

    fun registerConstant(name: String, value: PhpValue) {
        val canonical = PhpIdentifiers.normalizeConstantName(name)
        require(canonical.isNotEmpty() && PhpIdentifiers.isCanonicalConstantKey(canonical)) {
            "Invalid PHP constant key '$name' -> '$canonical'"
        }
        val origName = PhpIdentifiers.normalizeQualifiedName(name)
        engineLock.withLock {
            constants[canonical] = value
            defines[canonical] = true
            constantOriginalNames[canonical] = origName
            _configVersion++
        }
    }

    fun registerConstants(map: Map<String, PhpValue>) {
        if (map.isEmpty()) return
        for ((k, v) in map) registerConstant(k, v)
    }

    fun registerFunction(fn: PhpFunction) {
        require(PhpIdentifiers.isCanonicalLowercaseKey(fn.registryName)) {
            "PhpFunction registryName '${fn.registryName}' must be canonical lowercase"
        }
        engineLock.withLock {
            functions[fn.registryName] = fn
            _configVersion++
        }
    }

    fun registerFunction(
        name: String,
        parameters: List<PhpParameterMeta> = emptyList(),
        astOptimizer: PhpAstOptFun? = null,
        invoker: (PhpContext, List<PhpReference>) -> PhpValue
    ): PhpFunction {
        val fn = PhpFunction(name = name, parameters = parameters, astOptimizer = astOptimizer, invoker = invoker)
        registerFunction(fn)
        return fn
    }

    fun registerFunctions(list: Iterable<PhpFunction>) {
        for (fn in list) registerFunction(fn)
    }

    fun withAstOptimizer(functionName: String, optFun: PhpAstOptFun): PhpEngine {
        val norm = PhpIdentifiers.normalizeRegistryName(functionName)
        engineLock.withLock {
            val existing = functions[norm]
            if (existing != null) {
                functions[norm] = existing.withAstOptimizer(optFun)
            } else {
                functions[norm] = PhpFunction(name = functionName, astOptimizer = optFun) { _, _ -> PhpValue.PhpNull }
            }
            _configVersion++
        }
        return this
    }

    fun registerClass(meta: PhpClassMeta) {
        require(PhpIdentifiers.isCanonicalLowercaseKey(meta.registryName)) {
            "PhpClassMeta registryName '${meta.registryName}' must be canonical lowercase"
        }
        engineLock.withLock {
            classes[meta.registryName] = meta
            _configVersion++
        }
    }

    fun registerClasses(list: Iterable<PhpClassMeta>) {
        for (cls in list) registerClass(cls)
    }

    fun registerInterface(meta: PhpInterfaceMeta) {
        require(PhpIdentifiers.isCanonicalLowercaseKey(meta.registryName)) {
            "PhpInterfaceMeta registryName '${meta.registryName}' must be canonical lowercase"
        }
        engineLock.withLock {
            interfaces[meta.registryName] = meta
            _configVersion++
        }
    }

    fun registerTrait(meta: PhpTraitMeta) {
        require(PhpIdentifiers.isCanonicalLowercaseKey(meta.registryName)) {
            "PhpTraitMeta registryName '${meta.registryName}' must be canonical lowercase"
        }
        engineLock.withLock {
            traits[meta.registryName] = meta
            _configVersion++
        }
    }

    fun registerEnum(meta: PhpEnumMeta) {
        require(PhpIdentifiers.isCanonicalLowercaseKey(meta.registryName)) {
            "PhpEnumMeta registryName '${meta.registryName}' must be canonical lowercase"
        }
        engineLock.withLock {
            enums[meta.registryName] = meta
            _configVersion++
        }
    }

    fun registerIniDefault(key: String, value: String) {
        val canonical = PhpIdentifiers.toLowercaseAsciiIfNeeded(key)
        require(PhpIdentifiers.isCanonicalLowercaseKey(canonical)) {
            "INI setting key '$key' must be canonical lowercase"
        }
        engineLock.withLock {
            iniDefaults[canonical] = value
            _configVersion++
        }
    }

    fun registerExtension(extension: PhpExtension) {
        val extKey = PhpIdentifiers.toLowercaseAsciiIfNeeded(extension.name)
        require(PhpIdentifiers.isCanonicalLowercaseKey(extKey)) {
            "Extension name '${extension.name}' must produce a canonical lowercase key"
        }
        engineLock.withLock {
            extensions[extKey] = extension
            _configVersion++
        }
        extension.onInit(this)
        registerConstants(extension.constants)
        for ((fnKey, fn) in extension.functions) {
            require(PhpIdentifiers.isCanonicalLowercaseKey(fnKey)) {
                "Extension '${extension.name}' registered non-canonical function key '$fnKey'"
            }
            registerFunction(fn)
        }
        for ((clsKey, cls) in extension.classes) {
            require(PhpIdentifiers.isCanonicalLowercaseKey(clsKey)) {
                "Extension '${extension.name}' registered non-canonical class key '$clsKey'"
            }
            registerClass(cls)
        }
        for ((ifaceKey, iface) in extension.interfaces) {
            require(PhpIdentifiers.isCanonicalLowercaseKey(ifaceKey)) {
                "Extension '${extension.name}' registered non-canonical interface key '$ifaceKey'"
            }
            registerInterface(iface)
        }
    }

    /**
     * Registers a deterministic shutdown callback invoked in LIFO order when [close] runs.
     */
    fun registerShutdownHook(hook: () -> Unit): AutoCloseable {
        engineLock.withLock {
            shutdownHooks.add(hook)
        }
        return AutoCloseable {
            engineLock.withLock {
                shutdownHooks.remove(hook)
            }
        }
    }

    fun registerClassResolver(resolver: (PhpContext, String) -> Unit) {
        engineLock.withLock {
            classResolvers.add(resolver)
        }
    }

    /**
     * Resolves a class using an already canonicalized lowercase key (`ns$$sub$$name`) with zero normalization.
     */
    fun resolveClassCanonical(
        canonicalName: String,
        ctx: PhpContext,
        originalName: String = canonicalName
    ): PhpClassMeta? {
        ctx.classes[canonicalName]?.let { return it }
        if (!canonicalName.contains("$$")) {
            val suffix = "$$" + canonicalName
            for ((k, v) in ctx.classes) {
                if (k.endsWith(suffix)) return v
            }
        }

        val resolversSnapshot = engineLock.withLock {
            val active = resolvingByContext.getOrPut(ctx) { LinkedHashSet() }
            if (!active.add(canonicalName)) return null
            classResolvers.toList()
        }
        try {
            for (resolver in resolversSnapshot) {
                resolver(ctx, originalName)
                ctx.classes[canonicalName]?.let { return it }
            }
        } finally {
            engineLock.withLock {
                val active = resolvingByContext[ctx]
                if (active != null) {
                    active.remove(canonicalName)
                    if (active.isEmpty()) resolvingByContext.remove(ctx)
                }
            }
        }
        return null
    }

    fun resolveClass(name: String, ctx: PhpContext): PhpClassMeta? {
        val canonical = PhpIdentifiers.normalizeRegistryName(name)
        return resolveClassCanonical(canonical, ctx, name)
    }

    fun createContext(
        cwd: String = KNodeProcess.cwd(),
        root: String = KNodeProcess.cwd(),
        env: Map<String, String> = KNodeProcess.env,
        superglobals: Superglobals? = null,
        errorReporting: Int = PhpError.E_ALL,
        iniOverrides: Map<String, String> = emptyMap(),
        hasServerResponseHandler: Boolean = false,
        stdoutSink: ((String) -> Unit)? = null,
        stderrSink: ((String) -> Unit)? = null
    ): PhpContext {
        val ctx = PhpContext(
            engine = this,
            cwd = cwd,
            root = root,
            env = env,
            superglobals = superglobals,
            errorReporting = errorReporting,
            iniOverrides = iniOverrides,
            hasServerResponseHandler = hasServerResponseHandler,
            stdoutSink = stdoutSink,
            stderrSink = stderrSink
        )
        engineLock.withLock {
            contexts.add(ctx)
        }
        return ctx
    }

    internal fun removeContext(ctx: PhpContext) {
        engineLock.withLock {
            contexts.remove(ctx)
            resolvingByContext.remove(ctx)
        }
    }

    fun registerEngineScope(key: String, scope: AutoCloseable) {
        val existing = engineLock.withLock {
            engineScopes.put(key, scope)
        }
        if (existing != null && existing !== scope) {
            existing.close()
        }
    }

    fun getEngineScope(key: String): AutoCloseable? = engineLock.withLock { engineScopes[key] }

    fun evictEngineScope(key: String): Boolean {
        val removed = engineLock.withLock {
            engineScopes.remove(key)
        } ?: return false
        removed.close()
        return true
    }

    fun addFileInvalidationListener(listener: (Collection<String>) -> Unit) {
        engineLock.withLock {
            if (listener !in fileInvalidationListeners) {
                fileInvalidationListeners.add(listener)
            }
        }
    }

    fun removeFileInvalidationListener(listener: (Collection<String>) -> Unit) {
        engineLock.withLock {
            fileInvalidationListeners.remove(listener)
        }
    }

    fun invalidateFiles(changedPaths: Collection<String>) {
        if (changedPaths.isEmpty()) return
        val snapshot = engineLock.withLock { fileInvalidationListeners.toList() }
        for (listener in snapshot) {
            listener(changedPaths)
        }
    }

    fun getConfigurationSha1(): String {
        val sortedExts = engineLock.withLock {
            extensions.keys.sorted().joinToString(",") { key ->
                "$key@${extensions[key]?.version ?: VERSION}"
            }
        }
        val hash = KNodeCrypto.createHash("sha1")
        hash.update("v$REVISION|$sortedExts")
        return hash.digest(KNodeBufferEncoding.HEX)
    }

    fun toCompileConfig(): PhpEngineCompileConfig = engineLock.withLock {
        val compileConstants = LinkedHashMap<String, PhpCompileTimeValue>(constants.size)
        for ((k, v) in constants) {
            toCompileTimeValue(v)?.let { compileConstants[k] = it }
        }
        val optFuns = LinkedHashMap<String, PhpAstOptFun>(PhpBuiltinOptFuns.defaultOptFuns())
        for ((k, fn) in functions) {
            fn.astOptimizer?.let { optFuns[k] = it }
        }
        PhpEngineCompileConfig(
            phpVersion = VERSION,
            constants = compileConstants,
            defines = defines.toMap(),
            loadedExtensions = setOf("core", "standard", "date", "reflection", "spl") + extensions.keys,
            builtinClasses = classes.keys.toSet(),
            builtinInterfaces = interfaces.keys.toSet(),
            builtinFunctions = functions.keys.toSet(),
            optFuns = optFuns,
            builtinTraits = traits.keys.toSet(),
            builtinEnums = enums.keys.toSet()
        )
    }

    override fun close() {
        var firstError: Throwable? = null
        val contextsSnapshot: List<PhpContext>
        val scopesSnapshot: List<AutoCloseable>
        val extensionsSnapshot: List<PhpExtension>
        val hooksSnapshot: List<() -> Unit>
        engineLock.withLock {
            contextsSnapshot = contexts.toList()
            contexts.clear()
            resolvingByContext.clear()
            scopesSnapshot = engineScopes.values.toList()
            engineScopes.clear()
            fileInvalidationListeners.clear()
            extensionsSnapshot = extensions.values.toList()
            hooksSnapshot = shutdownHooks.toList()
            shutdownHooks.clear()
        }

        for (ctx in contextsSnapshot) {
            try {
                ctx.close()
            } catch (t: Throwable) {
                if (t is CancellationException || t is Error || t is PhpExitSignal) throw t
                if (firstError == null) firstError = t else firstError.addSuppressed(t)
            }
        }

        for (i in scopesSnapshot.indices.reversed()) {
            try {
                scopesSnapshot[i].close()
            } catch (t: Throwable) {
                if (t is CancellationException || t is Error || t is PhpExitSignal) throw t
                if (firstError == null) firstError = t else firstError.addSuppressed(t)
            }
        }

        for (i in extensionsSnapshot.indices.reversed()) {
            try {
                extensionsSnapshot[i].onClose(this)
            } catch (t: Throwable) {
                if (t is CancellationException || t is Error || t is PhpExitSignal) throw t
                if (firstError == null) firstError = t else firstError.addSuppressed(t)
            }
        }

        for (i in hooksSnapshot.indices.reversed()) {
            try {
                hooksSnapshot[i].invoke()
            } catch (t: Throwable) {
                if (t is CancellationException || t is Error || t is PhpExitSignal) throw t
                if (firstError == null) firstError = t else firstError.addSuppressed(t)
            }
        }
        if (firstError != null) throw firstError
    }

    private fun toCompileTimeValue(v: PhpValue): PhpCompileTimeValue? = when (v) {
        PhpValue.PhpNull -> PhpCompileTimeValue.NullVal
        is PhpValue.PhpBool -> PhpCompileTimeValue.BoolVal(v.value)
        is PhpValue.PhpInt -> PhpCompileTimeValue.IntVal(v.value)
        is PhpValue.PhpFloat -> PhpCompileTimeValue.FloatVal(v.value)
        is PhpValue.PhpString -> PhpCompileTimeValue.StrVal(v.asUtf8String())
        is PhpValue.PhpArray -> {
            val map = LinkedHashMap<PhpCompileTimeValue.ArrayKey, PhpCompileTimeValue>(v.size)
            var valid = true
            v.forEachEntry { k, elem ->
                if (!valid) return@forEachEntry
                val ck = when (k) {
                    is PhpValue.PhpArray.IntKey -> PhpCompileTimeValue.IntKey(k.value)
                    is PhpValue.PhpArray.StrKey -> PhpCompileTimeValue.StrKey(k.value)
                }
                val cv = toCompileTimeValue(elem)
                if (cv == null) {
                    valid = false
                } else {
                    map[ck] = cv
                }
            }
            if (valid) PhpCompileTimeValue.ArrayVal(map) else null
        }
        else -> null
    }

    companion object {
        const val REVISION: Int = 448
        const val VERSION: String = "8.5.0"
    }
}

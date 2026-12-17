package com.nexustools.kphp.compiler

import com.nexustools.jitdynamo.ir.DynamoModule
import com.nexustools.jitdynamo.spi.DynamoExecutionTier
import com.nexustools.jitdynamo.spi.DynamoTieringPolicy
import com.nexustools.jitdynamo.wrapper.DynamoClassController
import com.nexustools.jitdynamo.wrapper.DynamoWrapperMode
import com.nexustools.jitdynamo.wrapper.JavaClassWrapperGenerator
import com.nexustools.jitdynamo.wrapper.KotlinClassWrapperGenerator
import com.nexustools.knode.buffer.KNodeBufferEncoding
import com.nexustools.knode.modules.fs.KNodeFs
import com.nexustools.knode.runtime.KNodePlatformLock
import com.nexustools.kphp.abi.KphpExtensionProvider
import com.nexustools.kphp.abi.KphpLoadedExtension
import com.nexustools.kphp.abi.KphpOptimizationRegistrar
import com.nexustools.kphp.optimizer.PhpDeclaredSymbolCollector
import com.nexustools.kphp.optimizer.PhpEngineCompileConfig
import com.nexustools.kphp.optimizer.PhpFileLoader
import com.nexustools.kphp.optimizer.PhpIntraFileOptimizer
import com.nexustools.kphp.optimizer.PhpLinkedProgram
import com.nexustools.kphp.optimizer.PhpNoopReason
import com.nexustools.kphp.optimizer.PhpOptimizationReport
import com.nexustools.kphp.optimizer.PhpStandaloneNoopAnalyzer
import com.nexustools.kphp.optimizer.PhpStandaloneNoopResult
import com.nexustools.kphp.optimizer.PhpWholeProgramOptimizer
import com.nexustools.kphp.optimizer.PhpWholeProgramOptions
import com.nexustools.kphp.parser.PhpParser
import com.nexustools.kphp.parser.ast.PhpProgram
import com.nexustools.kphp.runtime.PhpContext
import com.nexustools.kphp.runtime.PhpEngine
import com.nexustools.kphp.runtime.PhpFatalError
import com.nexustools.kphp.runtime.PhpValue

/**
 * Main PHP 8.5 compiler driving parsing, Stage 1 intra-file optimization, Stage 2 whole-program
 * static-import linking, standalone no-op dismissal, two-layer incremental IR caching with
 * engine/request scope invalidation, Dynamo IR lowering + optimization at `O3` default, and
 * execution/bundle emission across Interpreter, JVM Bytecode, and Native JIT tiers.
 */
class KphpCompiler(
    val engine: PhpEngine = PhpEngine(),
    val options: KphpCompilerOptions = KphpCompilerOptions(),
    val registrar: KphpEngineExtensionRegistrar = KphpEngineExtensionRegistrar(engine),
    private val lowerer: PhpToDynamoIrLowerer = PhpToDynamoIrLowerer(),
    val perFileCache: PhpPerFileIrCache = options.perFileCache ?: PhpPerFileIrCache(),
    val wholeProgramCache: PhpWholeProgramCache = options.wholeProgramCache ?: PhpWholeProgramCache(perFileCache)
) {
    private data class BundleCacheKey(
        val engineConfigVersion: Long,
        val registrarConfigVersion: Long,
        val optimizationLevelName: String,
        val tierName: String?,
        val optimizeStage1: Boolean,
        val optimizeStage2: Boolean,
        val strictTypesDefault: Boolean,
        val optionsRegistrar: KphpOptimizationRegistrar?,
        val regCounts: Long
    )

    private val lock = KNodePlatformLock()
    private val engineBackendHandles = LinkedHashMap<String, KphpClassLoaderHandle>()
    private val optBundleCache = LinkedHashMap<BundleCacheKey, Pair<KphpOptimizationBundle, PhpEngineCompileConfig>>()
    private val dynamicUnitCache: PhpDynamicUnitCache = resolveOrCreateDynamicUnitCache()
    private var ephemeralModuleSeq: Long = 0L

    init {
        if (engine.getEngineScope(WHOLE_PROGRAM_CACHE_SCOPE_KEY) == null) {
            engine.registerEngineScope(WHOLE_PROGRAM_CACHE_SCOPE_KEY, wholeProgramCache)
        }
        engine.addFileInvalidationListener { changedPaths ->
            wholeProgramCache.invalidateFiles(changedPaths)
            dynamicUnitCache.invalidateFiles(changedPaths)
            val handles = lock.withLock { engineBackendHandles.values.toList() }
            for (handle in handles) {
                for (path in changedPaths) {
                    handle.invalidateFile(path)
                }
            }
        }
    }

    private fun resolveOrCreateDynamicUnitCache(): PhpDynamicUnitCache {
        val existing = engine.getEngineScope(DYNAMIC_UNIT_SCOPE_KEY) as? PhpDynamicUnitCache
        if (existing != null) return existing
        val created = PhpDynamicUnitCache()
        engine.registerEngineScope(DYNAMIC_UNIT_SCOPE_KEY, created)
        return created
    }

    private fun registrarEntryChecksum(reg: KphpOptimizationRegistrar?): Long {
        if (reg == null) return 0L
        var h = reg.irPasses.size.toLong()
        h = h * 31L + reg.pureIntrinsicEvaluators.size
        h = h * 31L + reg.namedPureIntrinsicEvaluators.size
        h = h * 31L + reg.astOptFuns.size
        h = h * 31L + reg.astPasses.size
        h = h * 31L + reg.functionEffects.size
        h = h * 31L + reg.artifactMaterializers.size
        return h
    }

    private fun getOrCollectOptimizationBundle(opts: KphpCompilerOptions): Pair<KphpOptimizationBundle, PhpEngineCompileConfig> {
        val regCounts = registrarEntryChecksum(registrar.optimizationRegistrar) * 31L +
            registrarEntryChecksum(opts.optimizationRegistrar)
        val key = BundleCacheKey(
            engineConfigVersion = engine.configVersion,
            registrarConfigVersion = registrar.configVersion,
            optimizationLevelName = opts.optimizationLevel.name,
            tierName = opts.tier?.name,
            optimizeStage1 = opts.optimizeStage1,
            optimizeStage2 = opts.optimizeStage2,
            strictTypesDefault = opts.strictTypesDefault,
            optionsRegistrar = opts.optimizationRegistrar,
            regCounts = regCounts
        )
        lock.withLock {
            optBundleCache[key]?.let { return it }
        }
        val bundle = KphpOptimizationBundle.collect(engine, opts, registrar)
        val compileConfig = bundle.buildCompileConfig(engine)
        val entry = bundle to compileConfig
        return lock.withLock {
            optBundleCache.getOrPut(key) { entry }
        }
    }

    private fun getOrCreateEngineHandle(
        opts: KphpCompilerOptions,
        bundle: KphpOptimizationBundle
    ): KphpClassLoaderHandle = lock.withLock {
        val scopeKey = "kphp_backend:${bundle.signature}"
        val existing = engine.getEngineScope(scopeKey) as? KphpClassLoaderHandle
        if (existing != null) {
            engineBackendHandles[scopeKey] = existing
            return existing
        }
        val created = KphpClassLoaderHandle(engine, opts, bundle)
        engine.registerEngineScope(scopeKey, created)
        engineBackendHandles[scopeKey] = created
        created
    }

    companion object {
        private const val DYNAMIC_UNIT_SCOPE_KEY: String = "kphp_dynamic_units"
        private const val WHOLE_PROGRAM_CACHE_SCOPE_KEY: String = "kphp_whole_program_cache"

        fun defaultTier(): DynamoExecutionTier = KphpCompilerBackend.defaultTier()

        fun supportedTiers(): Set<DynamoExecutionTier> = KphpCompilerBackend.supportedTiers()
    }

    fun registerExtension(provider: KphpExtensionProvider): KphpLoadedExtension =
        registrar.registerProvider(provider)

    fun loadBundledExtensions(): List<KphpLoadedExtension> =
        registrar.loadAllBundled()

    fun loadDynamicExtension(
        path: String,
        extensionName: String,
        entryClassName: String? = null
    ): KphpLoadedExtension = registrar.loadDynamicLibrary(path, extensionName, entryClassName)

    fun createDefaultFileLoader(): PhpFileLoader = PhpFileLoader { path ->
        val normalized = PhpFileLoader.canonicalizePath(path)
        when {
            KNodeFs.existsSync(normalized) -> KNodeFs.readTextFileSync(normalized, KNodeBufferEncoding.UTF8)
            KNodeFs.existsSync(path) -> KNodeFs.readTextFileSync(path, KNodeBufferEncoding.UTF8)
            else -> null
        }
    }

    fun compileSource(
        source: String,
        filePath: String = "<inline>",
        contextTemplate: PhpContext? = null,
        overrideOptions: KphpCompilerOptions? = null
    ): PhpCompilationResult {
        val opts = overrideOptions ?: options
        val (optBundle, compileConfig) = getOrCollectOptimizationBundle(opts)
        val canonicalEntry = if (filePath.startsWith("<")) filePath else PhpFileLoader.canonicalizePath(filePath)

        if (opts.optimizeStage2 && opts.fileLoader != null) {
            val baseLoader = opts.fileLoader
            val overlaidLoader = PhpFileLoader { requested ->
                val reqNorm = PhpFileLoader.canonicalizePath(requested)
                if (reqNorm == canonicalEntry || requested == filePath) source else baseLoader.load(requested)
            }
            return compileLinkedEntry(canonicalEntry, overlaidLoader, contextTemplate, opts, optBundle, compileConfig, useWholeProgramCache = false)
        }

        val parsed = PhpParser(source, filePath).parse()
        val optimized = if (opts.optimizeStage1) {
            PhpIntraFileOptimizer(compileConfig).optimize(parsed)
        } else {
            parsed
        }

        if (opts.enableNoopBypass && opts.isStandaloneEntrypoint) {
            val analyzer = PhpStandaloneNoopAnalyzer(compileConfig)
            var noopRes = analyzer.analyze(optimized)
            if (noopRes is PhpStandaloneNoopResult.Noop &&
                noopRes.reason == PhpNoopReason.EMPTY_FILE &&
                parsed.statements.isNotEmpty()
            ) {
                val parsedRes = analyzer.analyze(parsed)
                if (parsedRes is PhpStandaloneNoopResult.Noop) {
                    noopRes = parsedRes
                }
            }
            when (noopRes) {
                is PhpStandaloneNoopResult.Noop -> {
                    val unit = PhpSharedNoopUnit.forReason(noopRes.reason)
                    return PhpCompilationResult(
                        module = PhpSharedNoopUnit.SHARED_IR_MODULE,
                        compiledModule = PhpSharedNoopUnit.SHARED_COMPILED_MODULE,
                        hooks = null,
                        isNoop = true,
                        noopUnit = unit,
                        optimizationReport = null,
                        entryFilePath = filePath,
                        options = opts
                    )
                }
                PhpStandaloneNoopResult.NotNoop -> Unit
            }
        }

        val module = lowerer.lowerProgram(
            program = optimized,
            moduleName = opts.moduleName,
            packageName = opts.packageName,
            strictTypesDefault = opts.strictTypesDefault
        )
        return finishCompilation(
            module = module,
            report = null,
            entryFilePath = filePath,
            contextTemplate = contextTemplate,
            opts = opts,
            fileLoader = opts.fileLoader,
            optBundle = optBundle
        )
    }

    fun compileFile(
        entryFilePath: String,
        fileLoader: PhpFileLoader? = null,
        contextTemplate: PhpContext? = null,
        overrideOptions: KphpCompilerOptions? = null
    ): PhpCompilationResult {
        val opts = overrideOptions ?: options
        val (optBundle, compileConfig) = getOrCollectOptimizationBundle(opts)
        val customLoader = fileLoader ?: opts.fileLoader
        val effectiveLoader = customLoader ?: createDefaultFileLoader()
        val canonicalEntry = PhpFileLoader.canonicalizePath(entryFilePath)
        val wpCache = opts.wholeProgramCache ?: wholeProgramCache
        val wpKey = "$canonicalEntry|pkg=${opts.packageName}|mod=${opts.moduleName}|noop=${opts.enableNoopBypass}"

        wpCache.getIfValid(wpKey, optBundle.signature, customLoader)?.let { hit ->
            return hit.compilationResult
        }

        if (opts.optimizeStage2) {
            val result = compileLinkedEntry(
                entryFilePath = canonicalEntry,
                loader = effectiveLoader,
                contextTemplate = contextTemplate,
                opts = opts,
                optBundle = optBundle,
                compileConfig = compileConfig,
                useWholeProgramCache = true,
                customLoaderForCache = customLoader
            )
            return result
        }

        val fileCache = opts.perFileCache ?: perFileCache
        val cachedEntry = fileCache.getIfFresh(canonicalEntry, optBundle.signature, customLoader)
        val module = if (cachedEntry != null) {
            cachedEntry.perFileModule
        } else {
            val loadedPair = if (customLoader == null) {
                PhpFileFingerprint.readFromDisk(canonicalEntry)
            } else {
                val txt = customLoader.load(canonicalEntry) ?: customLoader.load(entryFilePath)
                txt?.let { PhpFileFingerprint.fromText(canonicalEntry, -1L, it) to it }
            } ?: throw PhpFatalError("Failed to open stream: No such file or directory '$entryFilePath'")
            val (fp, src) = loadedPair
            val parsed = PhpParser(src, canonicalEntry).parse()
            val optimized = if (opts.optimizeStage1) PhpIntraFileOptimizer(compileConfig).optimize(parsed) else parsed
            val symbols = PhpDeclaredSymbolCollector.collect(optimized)
            val loweredMod = lowerer.lowerProgram(
                program = optimized,
                moduleName = opts.moduleName,
                packageName = opts.packageName,
                strictTypesDefault = opts.strictTypesDefault
            )
            fileCache.put(
                PhpFileIrCacheEntry(
                    fingerprint = fp,
                    stage1Signature = optBundle.signature,
                    parsedProgram = parsed,
                    optimizedProgram = optimized,
                    declaredSymbols = symbols,
                    perFileModule = loweredMod
                )
            )
            loweredMod
        }
        val fp = fileCache.peek(canonicalEntry)?.fingerprint
        val result = finishCompilation(
            module = module,
            report = null,
            entryFilePath = canonicalEntry,
            contextTemplate = contextTemplate,
            opts = opts.copy(fileLoader = effectiveLoader),
            fileLoader = effectiveLoader,
            optBundle = optBundle,
            isEngineCached = true
        )
        if (fp != null) {
            wpCache.put(
                PhpWholeProgramCacheEntry(
                    cacheKey = wpKey,
                    entryFile = canonicalEntry,
                    configSignature = optBundle.signature,
                    compilationResult = result,
                    includedFiles = mapOf(canonicalEntry to fp)
                )
            )
        }
        return result
    }

    fun emitBundle(
        source: String,
        outputPath: String,
        filePath: String = "<inline>",
        overrideOptions: KphpCompilerOptions? = null
    ): KphpBundleArtifact {
        val compiled = compileSource(
            source = source,
            filePath = filePath,
            overrideOptions = overrideOptions
        )
        return try {
            emitModuleBundle(compiled, outputPath, overrideOptions)
        } finally {
            compiled.close()
        }
    }

    fun emitFileBundle(
        entryFilePath: String,
        outputPath: String,
        fileLoader: PhpFileLoader? = null,
        overrideOptions: KphpCompilerOptions? = null
    ): KphpBundleArtifact {
        val compiled = compileFile(
            entryFilePath = entryFilePath,
            fileLoader = fileLoader,
            overrideOptions = overrideOptions
        )
        return try {
            emitModuleBundle(compiled, outputPath, overrideOptions)
        } finally {
            compiled.close()
        }
    }

    fun emitModuleBundle(
        result: PhpCompilationResult,
        outputPath: String,
        overrideOptions: KphpCompilerOptions? = null
    ): KphpBundleArtifact {
        val opts = overrideOptions ?: result.options
        return KphpCompilerBackend.emitBundle(
            module = result.module,
            compiledModule = result.compiledModule,
            outputPath = outputPath,
            options = opts,
            isNoop = result.isNoop,
            optimizationReport = result.optimizationReport
        )
    }

    fun createClassController(
        result: PhpCompilationResult,
        tier: DynamoExecutionTier = result.tier
    ): DynamoClassController {
        val activeHooks = result.hooks ?: KphpDynamoRuntimeHooks(
            context = engine.createContext(),
            strictTypes = result.options.strictTypesDefault
        )
        val policy = DynamoTieringPolicy(
            invocationThreshold = 1,
            loopBackEdgeThreshold = 1,
            allowInterpreterFallback = result.options.allowInterpreterFallback,
            forceTier = tier
        )
        return DynamoClassController(
            initialModule = result.module,
            hooks = activeHooks,
            initialTier = tier,
            tieringPolicy = policy
        )
    }

    fun generateKotlinWrappers(
        module: DynamoModule,
        mode: DynamoWrapperMode = DynamoWrapperMode.COMPILED_BACKED
    ): Map<String, String> = KotlinClassWrapperGenerator().generate(module, mode)

    fun generateJavaWrappers(
        module: DynamoModule,
        mode: DynamoWrapperMode = DynamoWrapperMode.COMPILED_BACKED
    ): Map<String, String> = JavaClassWrapperGenerator().generate(module, mode)

    private fun compileLinkedEntry(
        entryFilePath: String,
        loader: PhpFileLoader,
        contextTemplate: PhpContext?,
        opts: KphpCompilerOptions,
        optBundle: KphpOptimizationBundle = KphpOptimizationBundle.collect(engine, opts, registrar),
        compileConfig: com.nexustools.kphp.optimizer.PhpEngineCompileConfig = optBundle.buildCompileConfig(engine),
        useWholeProgramCache: Boolean = true,
        customLoaderForCache: PhpFileLoader? = opts.fileLoader
    ): PhpCompilationResult {
        val canonicalEntry = PhpFileLoader.canonicalizePath(entryFilePath)
        val fileCache = opts.perFileCache ?: perFileCache
        val wpCache = opts.wholeProgramCache ?: wholeProgramCache
        val seenFingerprints = LinkedHashMap<String, PhpFileFingerprint>()
        val missingProbes = LinkedHashSet<String>()

        val linked: PhpLinkedProgram = PhpWholeProgramOptimizer(
            PhpWholeProgramOptions(
                engineConfig = compileConfig,
                policy = opts.importPolicy,
                stripDeadDefines = opts.stripDeadDefines,
                treeShakeDeadSymbols = opts.treeShakeDeadSymbols,
                cachedProgramProvider = { path ->
                    val entry = fileCache.getIfFresh(path, optBundle.signature, customLoaderForCache)
                    if (entry != null) {
                        seenFingerprints[entry.fingerprint.canonicalPath] = entry.fingerprint
                        entry.optimizedProgram
                    } else {
                        null
                    }
                },
                onProgramParsed = { path, sourceText, parsedProg ->
                    val normPath = PhpFileLoader.canonicalizePath(path)
                    val diskStat = if (customLoaderForCache == null) PhpFileFingerprint.statDisk(normPath) else null
                    val fp = PhpFileFingerprint.fromText(normPath, diskStat?.first ?: -1L, sourceText)
                    seenFingerprints[normPath] = fp
                    val stage1Ast = if (opts.optimizeStage1) PhpIntraFileOptimizer(compileConfig).optimize(parsedProg) else parsedProg
                    val symbols = PhpDeclaredSymbolCollector.collect(stage1Ast)
                    val perFileMod = lowerer.lowerProgram(
                        program = stage1Ast,
                        moduleName = "${opts.moduleName}_${normPath.substringAfterLast('/').substringBeforeLast('.')}",
                        packageName = opts.packageName,
                        strictTypesDefault = opts.strictTypesDefault
                    )
                    fileCache.put(
                        PhpFileIrCacheEntry(
                            fingerprint = fp,
                            stage1Signature = optBundle.signature,
                            parsedProgram = parsedProg,
                            optimizedProgram = stage1Ast,
                            declaredSymbols = symbols,
                            perFileModule = perFileMod
                        )
                    )
                },
                onMissingProbe = { missingPath ->
                    missingProbes.add(PhpFileLoader.canonicalizePath(missingPath))
                }
            )
        ).optimize(canonicalEntry, loader)

        val noopPaths = LinkedHashSet<String>()
        if (opts.enableNoopBypass && opts.isStandaloneEntrypoint && linked.helperUnits.isEmpty()) {
            val optimizedProgram = PhpProgram(filePath = linked.entryFilePath, statements = linked.statements)
            when (val noopRes = PhpStandaloneNoopAnalyzer(compileConfig).analyze(optimizedProgram)) {
                is PhpStandaloneNoopResult.Noop -> {
                    val unit = PhpSharedNoopUnit.forReason(noopRes.reason)
                    noopPaths.addAll(seenFingerprints.keys)
                    val res = PhpCompilationResult(
                        module = PhpSharedNoopUnit.SHARED_IR_MODULE,
                        compiledModule = PhpSharedNoopUnit.SHARED_COMPILED_MODULE,
                        hooks = null,
                        isNoop = true,
                        noopUnit = unit,
                        optimizationReport = linked.report,
                        entryFilePath = linked.entryFilePath,
                        options = opts
                    )
                    if (useWholeProgramCache && seenFingerprints.isNotEmpty()) {
                        wpCache.put(
                            PhpWholeProgramCacheEntry(
                                cacheKey = "$canonicalEntry|pkg=${opts.packageName}|mod=${opts.moduleName}|noop=${opts.enableNoopBypass}",
                                entryFile = canonicalEntry,
                                configSignature = optBundle.signature,
                                compilationResult = res,
                                includedFiles = seenFingerprints,
                                missingIncludeProbes = missingProbes,
                                noopUnitPaths = noopPaths
                            )
                        )
                    }
                    return res
                }
                PhpStandaloneNoopResult.NotNoop -> Unit
            }
        }

        val module = lowerer.lowerLinkedProgram(
            linked = linked,
            moduleName = opts.moduleName,
            packageName = opts.packageName,
            strictTypesDefault = opts.strictTypesDefault
        )
        val result = finishCompilation(
            module = module,
            report = linked.report,
            entryFilePath = linked.entryFilePath,
            contextTemplate = contextTemplate,
            opts = opts,
            fileLoader = loader,
            optBundle = optBundle,
            isEngineCached = useWholeProgramCache
        )
        if (useWholeProgramCache && seenFingerprints.isNotEmpty()) {
            wpCache.put(
                PhpWholeProgramCacheEntry(
                    cacheKey = "$canonicalEntry|pkg=${opts.packageName}|mod=${opts.moduleName}|noop=${opts.enableNoopBypass}",
                    entryFile = canonicalEntry,
                    configSignature = optBundle.signature,
                    compilationResult = result,
                    includedFiles = seenFingerprints,
                    missingIncludeProbes = missingProbes,
                    noopUnitPaths = noopPaths
                )
            )
        }
        return result
    }

    private fun finishCompilation(
        module: DynamoModule,
        report: PhpOptimizationReport?,
        entryFilePath: String,
        contextTemplate: PhpContext?,
        opts: KphpCompilerOptions,
        fileLoader: PhpFileLoader?,
        optBundle: KphpOptimizationBundle = KphpOptimizationBundle.collect(engine, opts, registrar),
        isEngineCached: Boolean = false
    ): PhpCompilationResult {
        val baseContext = contextTemplate ?: engine.createContext()
        val hooks = KphpDynamoRuntimeHooks(
            context = baseContext,
            strictTypes = opts.strictTypesDefault,
            optimizationBundle = optBundle
        )
        val handle = getOrCreateEngineHandle(opts, optBundle)
        val normalizedEntry = entryFilePath.takeIf { it.isNotBlank() && !it.startsWith("<") }
            ?.let { PhpFileLoader.canonicalizePath(it) }
        val moduleKey = if (isEngineCached && normalizedEntry != null) {
            "${module.packageName}.${module.name}@$normalizedEntry"
        } else {
            val seq = lock.withLock { ++ephemeralModuleSeq }
            "${module.packageName}.${module.name}@ephemeral#$seq"
        }
        val compiledModule = KphpCompilerBackend.compileModule(
            module = module,
            hooks = hooks,
            options = opts,
            optimizationBundle = optBundle,
            classLoaderHandle = handle,
            moduleKey = moduleKey
        )
        hooks.compiledModule = compiledModule
        val ephemeralEvict: (() -> Unit)? = if (!isEngineCached) {
            var evicted = false
            {
                lock.withLock {
                    if (!evicted) {
                        evicted = true
                        handle.evictModule(moduleKey)
                    }
                }
            }
        } else {
            null
        }
        if (!isEngineCached && contextTemplate != null) {
            contextTemplate.registerRequestScope(
                AutoCloseable {
                    (compiledModule as? AutoCloseable)?.close()
                    ephemeralEvict?.invoke()
                }
            )
        }

        val dynamicOpts = opts.copy(
            optimizeStage2 = false,
            enableNoopBypass = false,
            isStandaloneEntrypoint = false,
            fileLoader = fileLoader
        )
        val customDynamicLoader = fileLoader

        val dynamicFileExecutor: (PhpContext, String) -> PhpValue = { ctx, path ->
            val unitResult = dynamicUnitCache.getOrCompile(
                canonicalPath = path,
                configSignature = optBundle.signature,
                loader = customDynamicLoader
            ) { normPath, src ->
                compileSource(
                    source = src,
                    filePath = normPath,
                    contextTemplate = ctx,
                    overrideOptions = dynamicOpts
                )
            }
            unitResult.execute(ctx)
        }

        val dynamicCodeExecutor: (PhpContext, String, String) -> PhpValue = { ctx, code, label ->
            val wrapped = if (code.contains("<?php") || code.contains("<?=")) code else "<?php\n$code"
            val unitResult = compileSource(
                source = wrapped,
                filePath = label,
                contextTemplate = ctx,
                overrideOptions = dynamicOpts
            )
            try {
                unitResult.execute(ctx)
            } finally {
                unitResult.close()
            }
        }

        return PhpCompilationResult(
            module = module,
            compiledModule = compiledModule,
            hooks = hooks,
            isNoop = false,
            noopUnit = null,
            optimizationReport = report,
            entryFilePath = entryFilePath,
            options = opts,
            dynamicFileExecutor = dynamicFileExecutor,
            dynamicCodeExecutor = dynamicCodeExecutor,
            onClose = ephemeralEvict
        )
    }
}

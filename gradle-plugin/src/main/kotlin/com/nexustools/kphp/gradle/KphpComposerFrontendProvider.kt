package com.nexustools.kphp.gradle

import com.nexustools.jitdynamo.gradle.JitDynamoBridgeGenerator
import com.nexustools.jitdynamo.gradle.JitDynamoLibraryFrontendProvider
import com.nexustools.jitdynamo.ir.DynamoModule
import com.nexustools.jitdynamo.ir.opt.DynamoOptimizationLevel
import com.nexustools.jitdynamo.wrapper.DynamoWrapperMode
import com.nexustools.jitdynamo.wrapper.JavaClassWrapperGenerator
import com.nexustools.jitdynamo.wrapper.KotlinClassWrapperGenerator
import com.nexustools.kphp.compiler.KphpCompiler
import com.nexustools.kphp.compiler.KphpCompilerOptions
import com.nexustools.kphp.optimizer.PhpFileLoader
import com.nexustools.kphp.optimizer.StaticImportPolicy
import com.nexustools.kphp.runtime.PhpEngine
import java.io.File

/**
 * [JitDynamoLibraryFrontendProvider] for PHP Composer packages (`composer.json`), linking PSR-4
 * namespaces and autoloaded files via [KphpCompiler] Stage 2 at [DynamoOptimizationLevel.O3]
 * into 1:1 Kotlin/Java package [DynamoModule]s (`STANDALONE_AOT` / `COMPILED_BACKED` +
 * `<Lib>Runtime` + optional GenericUI `Pair<String, Any>` bridges via [JitDynamoBridgeGenerator]).
 */
class KphpComposerFrontendProvider(
    private val optimizationLevel: DynamoOptimizationLevel = DynamoOptimizationLevel.O3
) : JitDynamoLibraryFrontendProvider {
    override val id: String = "composer"

    override val manifestFileNames: Set<String> = setOf("composer.json")

    override val fileExtensions: Set<String> = setOf("php", "phtml")

    override fun compileLibrary(rootDir: File, basePackage: String): List<DynamoModule> {
        require(rootDir.isDirectory) { "Composer root directory does not exist: ${rootDir.absolutePath}" }
        val manifest = KphpComposerManifest.parse(rootDir)
        val orderedPhpFiles = collectOrderedLibraryFiles(rootDir, manifest)
        if (orderedPhpFiles.isEmpty()) return emptyList()

        val loader = createComposerFileLoader(rootDir, manifest)
        val stem = manifest.deriveModuleStem()
        val modules = mutableListOf<DynamoModule>()
        val linkedFiles = HashSet<String>()

        val engine = PhpEngine()
        try {
            val compiler = KphpCompiler(engine = engine)
            compiler.loadBundledExtensions()

            // When PSR-4 library has multiple source files without a single root index.php importing
            // all of them, synthesize a library aggregator index so Stage 2 links the entire PSR-4
            // hierarchy into a cohesive module while preserving each file's exact PHP namespace -> JVM pkg.
            val explicitIndex = orderedPhpFiles.firstOrNull { it.name == "index.php" }
            if (orderedPhpFiles.size == 1) {
                val single = orderedPhpFiles[0]
                val opts = libraryOptions(basePackage, stem, loader)
                val res = compiler.compileFile(single.absolutePath, loader, overrideOptions = opts)
                try {
                    modules.add(decorateComposerModule(res.module, manifest))
                } finally {
                    res.close()
                }
                return modules
            }

            if (explicitIndex != null) {
                val opts = libraryOptions(basePackage, stem, loader)
                val res = compiler.compileFile(explicitIndex.absolutePath, loader, overrideOptions = opts)
                try {
                    modules.add(decorateComposerModule(res.module, manifest))
                    res.optimizationReport?.loadedFiles?.forEach { linkedFiles.add(PhpFileLoader.canonicalizePath(it)) }
                } finally {
                    res.close()
                }
            }

            val remaining = orderedPhpFiles.filter {
                PhpFileLoader.canonicalizePath(it.absolutePath) !in linkedFiles
            }
            if (remaining.isNotEmpty()) {
                val syntheticPath = PhpFileLoader.canonicalizePath(File(rootDir, "__composer_library_entry.php").absolutePath)
                val aggregatorSource = buildString {
                    appendLine("<?php")
                    for (f in remaining) {
                        val esc = f.invariantSeparatorsPath.replace("'", "\\'")
                        appendLine("require_once '$esc';")
                    }
                }
                val combinedLoader = PhpFileLoader { requested ->
                    val canon = PhpFileLoader.canonicalizePath(requested)
                    if (canon == syntheticPath) aggregatorSource else loader.load(requested)
                }
                val libModName = if (explicitIndex == null) stem else "${stem}Autoload"
                val opts = libraryOptions(basePackage, libModName, combinedLoader)
                val res = compiler.compileSource(
                    source = aggregatorSource,
                    filePath = syntheticPath,
                    overrideOptions = opts
                )
                try {
                    modules.add(decorateComposerModule(res.module, manifest))
                } finally {
                    res.close()
                }
            }
        } finally {
            engine.close()
        }
        return modules
    }

    /**
     * Emits 1:1 Kotlin wrappers (`STANDALONE_AOT` or `COMPILED_BACKED` + `<Lib>Runtime`),
     * optional Java wrappers, and GenericUI `Pair<String, Any>` bridges into [outputDir] (when
     * provided), returning all generated relative path -> source contents.
     */
    fun emitWrappersAndBridge(
        rootDir: File,
        basePackage: String,
        mode: DynamoWrapperMode = DynamoWrapperMode.COMPILED_BACKED,
        emitGenericUiBridge: Boolean = false,
        emitJavaWrappers: Boolean = false,
        outputDir: File? = null
    ): Map<String, String> {
        val modules = compileLibrary(rootDir, basePackage)
        val emitted = LinkedHashMap<String, String>()
        val ktGen = KotlinClassWrapperGenerator(optimizationLevel = optimizationLevel)
        val javaGen = JavaClassWrapperGenerator(optimizationLevel = optimizationLevel)
        val bridgeGen = JitDynamoBridgeGenerator()

        for (mod in modules) {
            val ktFiles = ktGen.generate(mod, mode)
            emitted.putAll(ktFiles)
            if (emitJavaWrappers) {
                emitted.putAll(javaGen.generate(mod, mode))
            }
            if (emitGenericUiBridge) {
                val bridgePair = bridgeGen.generateBridge(mod, mode, ktFiles)
                if (bridgePair != null) {
                    emitted[bridgePair.first] = bridgePair.second
                }
            }
        }

        if (outputDir != null) {
            outputDir.mkdirs()
            for ((rel, text) in emitted) {
                val target = File(outputDir, rel)
                target.parentFile?.mkdirs()
                target.writeText(text, Charsets.UTF_8)
            }
        }
        return emitted
    }

    private fun libraryOptions(
        basePackage: String,
        moduleName: String,
        loader: PhpFileLoader
    ): KphpCompilerOptions = KphpCompilerOptions(
        importPolicy = StaticImportPolicy.HYBRID_BOUNDARY,
        optimizeStage1 = true,
        optimizeStage2 = true,
        enableNoopBypass = false,
        isStandaloneEntrypoint = false,
        treeShakeDeadSymbols = false,
        stripDeadDefines = false,
        packageName = basePackage,
        moduleName = moduleName,
        fileLoader = loader,
        optimizationLevel = optimizationLevel
    )

    private fun decorateComposerModule(module: DynamoModule, manifest: KphpComposerManifest): DynamoModule {
        val updatedMeta = LinkedHashMap(module.metadata)
        updatedMeta["kphp.frontend"] = id
        updatedMeta["kphp.composerPackage"] = manifest.packageName
        if (manifest.description.isNotBlank()) {
            updatedMeta["kphp.composerDescription"] = manifest.description
        }
        return module.copy(metadata = updatedMeta)
    }

    private fun createComposerFileLoader(rootDir: File, manifest: KphpComposerManifest): PhpFileLoader {
        return PhpFileLoader { rawPath ->
            val direct = File(rawPath)
            if (direct.isFile) {
                return@PhpFileLoader direct.readText(Charsets.UTF_8)
            }
            val relRoot = File(rootDir, rawPath.trimStart('/', '\\'))
            if (relRoot.isFile) {
                return@PhpFileLoader relRoot.readText(Charsets.UTF_8)
            }
            val psr4File = manifest.resolvePsr4File(rootDir, rawPath.removeSuffix(".php"))
            if (psr4File != null && psr4File.isFile) {
                return@PhpFileLoader psr4File.readText(Charsets.UTF_8)
            }
            null
        }
    }

    private fun collectOrderedLibraryFiles(rootDir: File, manifest: KphpComposerManifest): List<File> {
        val out = LinkedHashMap<String, File>()
        fun addIfPhp(file: File) {
            if (!file.isFile) return
            val ext = file.extension.lowercase()
            if (ext !in fileExtensions) return
            out.putIfAbsent(PhpFileLoader.canonicalizePath(file.absolutePath), file)
        }

        for (rel in manifest.autoloadFiles) {
            addIfPhp(File(rootDir, rel))
        }
        for (dirs in manifest.psr4.values) {
            for (d in dirs) {
                val baseDir = File(rootDir, d)
                if (baseDir.isDirectory) {
                    baseDir.walkTopDown().sortedBy { it.invariantSeparatorsPath }.forEach(::addIfPhp)
                }
            }
        }
        for (cm in manifest.classmapDirs) {
            val target = File(rootDir, cm)
            if (target.isFile) addIfPhp(target)
            else if (target.isDirectory) {
                target.walkTopDown().sortedBy { it.invariantSeparatorsPath }.forEach(::addIfPhp)
            }
        }
        for (bin in manifest.binFiles) {
            addIfPhp(File(rootDir, bin))
        }
        if (out.isEmpty()) {
            val defaultSrc = File(rootDir, "src")
            val scanRoot = if (defaultSrc.isDirectory) defaultSrc else rootDir
            scanRoot.walkTopDown()
                .filter { it.isFile && !it.invariantSeparatorsPath.contains("/vendor/") && !it.invariantSeparatorsPath.contains("/build/") }
                .sortedBy { it.invariantSeparatorsPath }
                .forEach(::addIfPhp)
        }
        return out.values.toList()
    }
}

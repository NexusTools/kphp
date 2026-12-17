package com.nexustools.kphp.gradle

import com.nexustools.jitdynamo.gradle.JitDynamoBridgeGenerator
import com.nexustools.jitdynamo.ir.opt.DynamoOptimizationLevel
import com.nexustools.jitdynamo.wrapper.DynamoWrapperMode
import com.nexustools.kphp.compiler.KphpBundleTarget
import com.nexustools.kphp.compiler.KphpCompiler
import com.nexustools.kphp.compiler.KphpCompilerOptions
import com.nexustools.kphp.optimizer.PhpFileLoader
import com.nexustools.kphp.optimizer.StaticImportPolicy
import com.nexustools.kphp.runtime.PhpEngine
import org.gradle.api.DefaultTask
import org.gradle.api.file.DirectoryProperty
import org.gradle.api.provider.Property
import org.gradle.api.tasks.Input
import org.gradle.api.tasks.InputDirectory
import org.gradle.api.tasks.Optional
import org.gradle.api.tasks.OutputDirectory
import org.gradle.api.tasks.TaskAction
import org.gradle.work.DisableCachingByDefault
import java.io.File
import java.util.Locale

/**
 * Gradle task running [KphpCompiler] Stage 1/Stage 2 transpilation (default `O3`) and emitting
 * a runnable JAR, native binary bundle, or 1:1 Kotlin/Java wrapper sources + GenericUI bridges
 * into [outputDirectory].
 */
@DisableCachingByDefault(because = "Outputs PHP bundle artifacts derived from dynamic workspace inputs")
abstract class KphpTranspileTask : DefaultTask() {
    @get:Input
    @get:Optional
    abstract val entrypointPath: Property<String>

    @get:InputDirectory
    @get:Optional
    abstract val sourceDirectory: DirectoryProperty

    @get:Input
    abstract val packageName: Property<String>

    @get:Input
    abstract val moduleName: Property<String>

    @get:Input
    abstract val bundleTarget: Property<String>

    @get:Input
    abstract val wrapperMode: Property<String>

    @get:Input
    abstract val optimizationLevel: Property<String>

    @get:Input
    abstract val genericUiBridge: Property<Boolean>

    @get:Input
    abstract val stage2Linking: Property<Boolean>

    @get:Input
    abstract val enableNoopBypass: Property<Boolean>

    @get:Input
    abstract val treeShakeDeadSymbols: Property<Boolean>

    @get:OutputDirectory
    abstract val outputDirectory: DirectoryProperty

    init {
        packageName.convention("com.nexustools.kphp.generated")
        moduleName.convention("PhpApp")
        bundleTarget.convention("jar")
        wrapperMode.convention("COMPILED_BACKED")
        optimizationLevel.convention("O3")
        genericUiBridge.convention(false)
        stage2Linking.convention(true)
        enableNoopBypass.convention(true)
        treeShakeDeadSymbols.convention(true)
    }

    @TaskAction
    fun transpile() {
        val outDir = outputDirectory.get().asFile
        outDir.mkdirs()
        val canonicalOutRoot = outDir.canonicalFile.toPath()

        val srcDir = sourceDirectory.orNull?.asFile
        val canonicalSrcRoot = srcDir?.canonicalFile?.toPath()
        val entryRaw = entrypointPath.orNull?.takeIf { it.isNotBlank() }
        if (entryRaw != null) {
            require('\u0000' !in entryRaw) { "Invalid entrypoint path containing NUL byte" }
        }
        val resolvedEntry = when {
            entryRaw != null -> {
                val f = File(entryRaw)
                if (f.isAbsolute || srcDir == null) {
                    f
                } else {
                    val candidate = File(srcDir, entryRaw)
                    require(candidate.canonicalFile.toPath().startsWith(canonicalSrcRoot!!)) {
                        "Entrypoint path escapes source directory: $entryRaw"
                    }
                    candidate
                }
            }
            srcDir != null && File(srcDir, "index.php").isFile -> File(srcDir, "index.php")
            else -> null
        }

        val target = parseTarget(bundleTarget.get())
        val optLevel = parseOptimizationLevel(optimizationLevel.get())
        val wMode = parseWrapperMode(wrapperMode.get())
        val loader = PhpFileLoader { path ->
            if ('\u0000' in path) return@PhpFileLoader null
            val direct = File(path)
            if (direct.isFile) {
                if (canonicalSrcRoot == null || direct.canonicalFile.toPath().startsWith(canonicalSrcRoot)) {
                    return@PhpFileLoader direct.readText(Charsets.UTF_8)
                }
            }
            if (srcDir != null && canonicalSrcRoot != null) {
                val rel = File(srcDir, path.trimStart('/'))
                if (rel.canonicalFile.toPath().startsWith(canonicalSrcRoot) && rel.isFile) {
                    return@PhpFileLoader rel.readText(Charsets.UTF_8)
                }
            }
            null
        }

        if (resolvedEntry == null || !resolvedEntry.isFile) {
            File(outDir, "kphp-build-report.properties").writeText(
                "status=SKIPPED_NO_ENTRYPOINT\ntarget=${target.name}\n",
                Charsets.UTF_8
            )
            return
        }

        val opts = KphpCompilerOptions(
            importPolicy = StaticImportPolicy.HYBRID_BOUNDARY,
            optimizeStage1 = true,
            optimizeStage2 = stage2Linking.get(),
            enableNoopBypass = enableNoopBypass.get(),
            isStandaloneEntrypoint = true,
            treeShakeDeadSymbols = treeShakeDeadSymbols.get(),
            packageName = packageName.get(),
            moduleName = moduleName.get(),
            fileLoader = loader,
            bundleTarget = target,
            optimizationLevel = optLevel,
            wrapperMode = wMode
        )
        val engine = PhpEngine()
        try {
            val compiler = KphpCompiler(engine = engine, options = opts)
            compiler.loadBundledExtensions()

            val compiled = compiler.compileFile(
                entryFilePath = resolvedEntry.absolutePath,
                fileLoader = loader,
                overrideOptions = opts
            )
            try {
                val artifact = compiler.emitModuleBundle(
                    result = compiled,
                    outputPath = outDir.absolutePath,
                    overrideOptions = opts
                )
                if (genericUiBridge.get() && artifact.target == KphpBundleTarget.KOTLIN_WRAPPERS) {
                    val bridgePair = JitDynamoBridgeGenerator().generateBridge(compiled.module, wMode, artifact.textSources)
                    if (bridgePair != null) {
                        require('\u0000' !in bridgePair.first) { "Invalid bridge path containing NUL byte" }
                        val bFile = File(outDir, bridgePair.first)
                        require(bFile.canonicalFile.toPath().startsWith(canonicalOutRoot)) {
                            "Bridge output path escapes output directory: ${bridgePair.first}"
                        }
                        bFile.parentFile?.mkdirs()
                        bFile.writeText(bridgePair.second, Charsets.UTF_8)
                    }
                }
                val report = buildString {
                    appendLine("status=OK")
                    appendLine("entrypoint=${resolvedEntry.invariantSeparatorsPath}")
                    appendLine("target=${artifact.target.name}")
                    appendLine("optimizationLevel=${optLevel.name}")
                    appendLine("noop=${artifact.isNoop}")
                    appendLine("binaries=${artifact.binaryEntries.size}")
                    appendLine("sources=${artifact.textSources.size}")
                    artifact.mainClassName?.let { appendLine("mainClass=$it") }
                }
                File(outDir, "kphp-build-report.properties").writeText(report, Charsets.UTF_8)
            } finally {
                compiled.close()
            }
        } finally {
            engine.close()
        }
    }

    private fun parseTarget(raw: String): KphpBundleTarget = when (raw.trim().lowercase(Locale.ROOT)) {
        "jar", "jvm" -> KphpBundleTarget.JAR
        "native", "executable" -> KphpBundleTarget.NATIVE_EXECUTABLE
        "kotlin", "kt" -> KphpBundleTarget.KOTLIN_WRAPPERS
        "java" -> KphpBundleTarget.JAVA_WRAPPERS
        else -> KphpBundleTarget.JAR
    }

    private fun parseWrapperMode(raw: String): DynamoWrapperMode = when (raw.trim().uppercase(Locale.ROOT)) {
        "STANDALONE_AOT", "STANDALONE" -> DynamoWrapperMode.STANDALONE_AOT
        else -> DynamoWrapperMode.COMPILED_BACKED
    }

    private fun parseOptimizationLevel(raw: String): DynamoOptimizationLevel = when (raw.trim().uppercase(Locale.ROOT)) {
        "O0", "NONE" -> DynamoOptimizationLevel.O0
        "O1" -> DynamoOptimizationLevel.O1
        "O2" -> DynamoOptimizationLevel.O2
        else -> DynamoOptimizationLevel.O3
    }
}

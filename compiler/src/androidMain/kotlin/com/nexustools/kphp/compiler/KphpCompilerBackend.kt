package com.nexustools.kphp.compiler

import com.nexustools.jitdynamo.interpreter.DynamoInterpreter
import com.nexustools.jitdynamo.ir.DynamoModule
import com.nexustools.jitdynamo.ir.opt.DynamoOptimizationLevel
import com.nexustools.jitdynamo.ir.opt.DynamoOptimizationPipeline
import com.nexustools.jitdynamo.ir.opt.DynamoPureIntrinsicRegistry
import com.nexustools.jitdynamo.spi.DynamoCompiledModule
import com.nexustools.jitdynamo.spi.DynamoExecutionTier
import com.nexustools.jitdynamo.spi.DynamoRuntimeHooks
import com.nexustools.jitdynamo.spi.DynamoTieringPolicy
import com.nexustools.jitdynamo.wrapper.JavaClassWrapperGenerator
import com.nexustools.jitdynamo.wrapper.KotlinClassWrapperGenerator
import com.nexustools.kphp.optimizer.PhpOptimizationReport
import java.io.File

internal actual object KphpCompilerBackend {
    actual fun defaultTier(): DynamoExecutionTier = DynamoExecutionTier.INTERPRETER

    actual fun supportedTiers(): Set<DynamoExecutionTier> =
        setOf(DynamoExecutionTier.INTERPRETER)

    actual fun compileModule(
        module: DynamoModule,
        hooks: DynamoRuntimeHooks,
        options: KphpCompilerOptions,
        optimizationBundle: KphpOptimizationBundle?,
        classLoaderHandle: KphpClassLoaderHandle?,
        moduleKey: String?
    ): DynamoCompiledModule {
        if (classLoaderHandle != null) {
            val effectiveKey = moduleKey ?: "${module.packageName}.${module.name}"
            return classLoaderHandle.compileModule(module, hooks, effectiveKey)
        }

        val level = optimizationBundle?.level ?: options.optimizationLevel
        val registry = optimizationBundle?.intrinsicRegistry ?: DynamoPureIntrinsicRegistry.DEFAULT
        val passes = optimizationBundle?.irPasses ?: emptyList()

        val targetTier = options.tier ?: defaultTier()
        if (targetTier != DynamoExecutionTier.INTERPRETER && !options.allowInterpreterFallback) {
            throw UnsupportedOperationException("Execution tier $targetTier is not available on Android target")
        }
        val optimizedModule = DynamoOptimizationPipeline(
            level = level,
            intrinsicRegistry = registry,
            customPasses = passes
        ).optimizeModule(module)
        val policy = DynamoTieringPolicy(
            invocationThreshold = 1,
            loopBackEdgeThreshold = 1,
            allowInterpreterFallback = true,
            forceTier = DynamoExecutionTier.INTERPRETER
        )
        return DynamoInterpreter(
            hooks = hooks,
            tieringPolicy = policy,
            optimizationLevel = DynamoOptimizationLevel.O0
        ).compileModule(optimizedModule)
    }

    actual fun emitBundle(
        module: DynamoModule,
        compiledModule: DynamoCompiledModule,
        outputPath: String,
        options: KphpCompilerOptions,
        isNoop: Boolean,
        optimizationReport: PhpOptimizationReport?
    ): KphpBundleArtifact {
        return when (options.bundleTarget) {
            KphpBundleTarget.KOTLIN_WRAPPERS -> {
                val sources = KotlinClassWrapperGenerator().generate(module, options.wrapperMode)
                writeTextSources(outputPath, sources)
                KphpBundleArtifact(
                    target = KphpBundleTarget.KOTLIN_WRAPPERS,
                    textSources = sources,
                    isNoop = isNoop,
                    optimizationReport = optimizationReport
                )
            }
            KphpBundleTarget.JAVA_WRAPPERS -> {
                val sources = JavaClassWrapperGenerator().generate(module, options.wrapperMode)
                writeTextSources(outputPath, sources)
                KphpBundleArtifact(
                    target = KphpBundleTarget.JAVA_WRAPPERS,
                    textSources = sources,
                    isNoop = isNoop,
                    optimizationReport = optimizationReport
                )
            }
            KphpBundleTarget.JAR,
            KphpBundleTarget.NATIVE_EXECUTABLE -> {
                throw UnsupportedOperationException("Bundle target ${options.bundleTarget} is not supported on Android")
            }
        }
    }

    private fun writeTextSources(outputPath: String, sources: Map<String, String>) {
        if (outputPath.isBlank()) return
        require('\u0000' !in outputPath) { "Invalid output path containing NUL byte" }
        val baseDir = File(outputPath)
        baseDir.mkdirs()
        val canonicalBase = baseDir.canonicalFile.toPath()
        for ((relPath, content) in sources) {
            require('\u0000' !in relPath) { "Invalid relative source path containing NUL byte" }
            val outFile = File(baseDir, relPath)
            val canonicalOut = outFile.canonicalFile.toPath()
            require(canonicalOut.startsWith(canonicalBase)) {
                "Path traversal detected outside output root: $relPath"
            }
            outFile.parentFile?.mkdirs()
            outFile.writeText(content, Charsets.UTF_8)
        }
    }
}

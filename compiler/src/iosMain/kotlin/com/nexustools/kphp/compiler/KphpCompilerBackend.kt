package com.nexustools.kphp.compiler

import com.nexustools.jitdynamo.interpreter.DynamoInterpreter
import com.nexustools.jitdynamo.ir.DynamoModule
import com.nexustools.jitdynamo.ir.opt.DynamoOptimizationPipeline
import com.nexustools.jitdynamo.ir.opt.DynamoPureIntrinsicRegistry
import com.nexustools.jitdynamo.spi.DynamoCompiledModule
import com.nexustools.jitdynamo.spi.DynamoExecutionTier
import com.nexustools.jitdynamo.spi.DynamoRuntimeHooks
import com.nexustools.jitdynamo.spi.DynamoTieringPolicy
import com.nexustools.jitdynamo.wrapper.JavaClassWrapperGenerator
import com.nexustools.jitdynamo.wrapper.KotlinClassWrapperGenerator
import com.nexustools.knode.model.KNodeFsMkdirOptions
import com.nexustools.knode.modules.fs.KNodeFs
import com.nexustools.knode.modules.path.KNodePath
import com.nexustools.kphp.optimizer.PhpOptimizationReport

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
        val level = optimizationBundle?.level ?: options.optimizationLevel
        val registry = optimizationBundle?.intrinsicRegistry ?: DynamoPureIntrinsicRegistry.DEFAULT
        val passes = optimizationBundle?.irPasses ?: emptyList()
        val optimizedModule = DynamoOptimizationPipeline(
            level = level,
            intrinsicRegistry = registry,
            customPasses = passes
        ).optimizeModule(module)

        if (classLoaderHandle != null) {
            val effectiveKey = moduleKey ?: "${optimizedModule.packageName}.${optimizedModule.name}"
            return classLoaderHandle.compileModule(optimizedModule, hooks, effectiveKey)
        }

        val targetTier = options.tier ?: defaultTier()
        if (targetTier != DynamoExecutionTier.INTERPRETER && !options.allowInterpreterFallback) {
            throw UnsupportedOperationException("Execution tier $targetTier is not available on iOS target")
        }
        val policy = DynamoTieringPolicy(
            invocationThreshold = 1,
            loopBackEdgeThreshold = 1,
            allowInterpreterFallback = true,
            forceTier = DynamoExecutionTier.INTERPRETER
        )
        return DynamoInterpreter(
            hooks = hooks,
            tieringPolicy = policy,
            optimizationLevel = level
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
                throw UnsupportedOperationException("Bundle target ${options.bundleTarget} is not supported on iOS")
            }
        }
    }

    private fun writeTextSources(outputPath: String, sources: Map<String, String>) {
        if (outputPath.isBlank()) return
        KNodeFs.mkdirSync(outputPath, KNodeFsMkdirOptions(recursive = true))
        for ((relPath, content) in sources) {
            val fullPath = KNodePath.join(outputPath, relPath)
            KNodeFs.mkdirSync(KNodePath.dirname(fullPath), KNodeFsMkdirOptions(recursive = true))
            KNodeFs.writeTextFileSync(fullPath, content)
        }
    }

    actual fun readCompiledObjectField(target: Any, name: String): Pair<Boolean, Any?> = false to null

    actual fun writeCompiledObjectField(target: Any, name: String, value: Any?): Boolean = false
}

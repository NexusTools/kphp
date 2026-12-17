package com.nexustools.kphp.compiler

import com.nexustools.jitdynamo.interpreter.DynamoInterpreter
import com.nexustools.jitdynamo.ir.DynamoModule
import com.nexustools.jitdynamo.ir.opt.DynamoOptimizationLevel
import com.nexustools.jitdynamo.ir.opt.DynamoOptimizationPipeline
import com.nexustools.jitdynamo.ir.opt.DynamoPureIntrinsicRegistry
import com.nexustools.jitdynamo.native.NativeArchitecture
import com.nexustools.jitdynamo.native.NativeIrCompiler
import com.nexustools.jitdynamo.native.NativeJitEngine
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
    actual fun defaultTier(): DynamoExecutionTier = DynamoExecutionTier.NATIVE_JIT

    actual fun supportedTiers(): Set<DynamoExecutionTier> =
        setOf(DynamoExecutionTier.NATIVE_JIT, DynamoExecutionTier.INTERPRETER)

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
        val policy = DynamoTieringPolicy(
            invocationThreshold = 1,
            loopBackEdgeThreshold = 1,
            allowInterpreterFallback = options.allowInterpreterFallback,
            forceTier = targetTier
        )
        return when (targetTier) {
            DynamoExecutionTier.INTERPRETER -> {
                val optimizedModule = DynamoOptimizationPipeline(
                    level = level,
                    intrinsicRegistry = registry,
                    customPasses = passes
                ).optimizeModule(module)
                DynamoInterpreter(
                    hooks = hooks,
                    tieringPolicy = policy,
                    optimizationLevel = DynamoOptimizationLevel.O0
                ).compileModule(optimizedModule)
            }
            DynamoExecutionTier.NATIVE_JIT -> {
                NativeJitEngine(
                    policy = policy,
                    optimizationLevel = level,
                    intrinsicRegistry = registry,
                    customPasses = passes
                ).compileModule(module, hooks)
            }
            DynamoExecutionTier.JVM_BYTECODE,
            DynamoExecutionTier.JVM_JAVAC -> {
                if (!options.allowInterpreterFallback) {
                    throw UnsupportedOperationException("Execution tier $targetTier is not supported on Desktop Native target")
                }
                val optimizedModule = DynamoOptimizationPipeline(
                    level = level,
                    intrinsicRegistry = registry,
                    customPasses = passes
                ).optimizeModule(module)
                DynamoInterpreter(
                    hooks = hooks,
                    tieringPolicy = policy,
                    optimizationLevel = DynamoOptimizationLevel.O0
                ).compileModule(optimizedModule)
            }
        }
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
            KphpBundleTarget.NATIVE_EXECUTABLE -> {
                val arch = NativeArchitecture.currentHost()
                val abi = NativeArchitecture.defaultAbiFor(arch)
                val irCompiler = NativeIrCompiler(abi, optimizationLevel = options.optimizationLevel)
                val binaries = LinkedHashMap<String, ByteArray>()
                val manifestBuilder = StringBuilder()
                manifestBuilder.appendLine("module=${module.name}")
                manifestBuilder.appendLine("arch=${arch.name}")
                manifestBuilder.appendLine("abi=${abi.name}")
                manifestBuilder.appendLine("noop=$isNoop")
                val optimizedModule = irCompiler.optimizeModule(module)
                val codegenCompiler = if (options.optimizationLevel == DynamoOptimizationLevel.O0) {
                    irCompiler
                } else {
                    NativeIrCompiler(abi, optimizationLevel = DynamoOptimizationLevel.O0)
                }
                val seenIds = HashSet<String>()
                val allFns = optimizedModule.allFunctions().filter { fn ->
                    fn.blocks.isNotEmpty() && !fn.isGenerator && seenIds.add(fn.id)
                }
                val compiledChunks = ArrayList<ByteArray>(allFns.size)
                var totalBytes = 0
                for (fn in allFns) {
                    val unit = codegenCompiler.compile(fn)
                    val code = unit.machineCode
                    binaries["${fn.id}.bin"] = code
                    manifestBuilder.appendLine("fn=${fn.id};offset=$totalBytes;size=${code.size}")
                    compiledChunks.add(code)
                    totalBytes += code.size
                }
                val bundleKey = "${module.name.ifBlank { "PhpScript" }}.kphpbin"
                val combinedArray = ByteArray(totalBytes)
                var writePos = 0
                for (chunk in compiledChunks) {
                    chunk.copyInto(combinedArray, destinationOffset = writePos)
                    writePos += chunk.size
                }
                binaries[bundleKey] = combinedArray
                val textSources = mapOf("kphp-native-manifest.txt" to manifestBuilder.toString())
                if (outputPath.isNotBlank()) {
                    if (outputPath.endsWith(".kphpbin", ignoreCase = true) ||
                        outputPath.endsWith(".bin", ignoreCase = true) ||
                        outputPath.endsWith(".exe", ignoreCase = true)
                    ) {
                        KNodeFs.mkdirSync(KNodePath.dirname(outputPath), KNodeFsMkdirOptions(recursive = true))
                        KNodeFs.writeFileSync(outputPath, com.nexustools.knode.buffer.KNodeBuffer.wrap(combinedArray))
                    } else {
                        KNodeFs.mkdirSync(outputPath, KNodeFsMkdirOptions(recursive = true))
                        for ((name, bytes) in binaries) {
                            val target = KNodePath.join(outputPath, name.replace(':', '_'))
                            KNodeFs.mkdirSync(KNodePath.dirname(target), KNodeFsMkdirOptions(recursive = true))
                            KNodeFs.writeFileSync(target, com.nexustools.knode.buffer.KNodeBuffer.wrap(bytes))
                        }
                        for ((name, text) in textSources) {
                            val target = KNodePath.join(outputPath, name)
                            KNodeFs.writeTextFileSync(target, text)
                        }
                    }
                }
                KphpBundleArtifact(
                    target = KphpBundleTarget.NATIVE_EXECUTABLE,
                    binaryEntries = binaries,
                    textSources = textSources,
                    isNoop = isNoop,
                    optimizationReport = optimizationReport
                )
            }
            KphpBundleTarget.JAR -> {
                throw UnsupportedOperationException("JAR bundle emission requires JVM target")
            }
        }
    }

    private fun writeTextSources(outputPath: String, sources: Map<String, String>) {
        if (outputPath.isBlank()) return
        require('\u0000' !in outputPath) { "Invalid output path containing NUL byte" }
        KNodeFs.mkdirSync(outputPath, KNodeFsMkdirOptions(recursive = true))
        val baseNorm = KNodePath.resolve(outputPath).replace('\\', '/').trimEnd('/')
        for ((relPath, content) in sources) {
            require('\u0000' !in relPath) { "Invalid relative source path containing NUL byte" }
            val fullPath = KNodePath.join(outputPath, relPath)
            val resolvedNorm = KNodePath.resolve(fullPath).replace('\\', '/')
            require(resolvedNorm == baseNorm || resolvedNorm.startsWith("$baseNorm/")) {
                "Path traversal detected outside output root: $relPath"
            }
            KNodeFs.mkdirSync(KNodePath.dirname(fullPath), KNodeFsMkdirOptions(recursive = true))
            KNodeFs.writeTextFileSync(fullPath, content)
        }
    }
}

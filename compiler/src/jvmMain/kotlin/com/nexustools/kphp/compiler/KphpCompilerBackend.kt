package com.nexustools.kphp.compiler

import com.nexustools.jitdynamo.interpreter.DynamoInterpreter
import com.nexustools.jitdynamo.ir.DynamoModule
import com.nexustools.jitdynamo.ir.opt.DynamoOptimizationPipeline
import com.nexustools.jitdynamo.ir.opt.DynamoPureIntrinsicRegistry
import com.nexustools.jitdynamo.jvm.JvmCompiledModule
import com.nexustools.jitdynamo.jvm.JvmDynamoEngine
import com.nexustools.jitdynamo.spi.DynamoCompiledModule
import com.nexustools.jitdynamo.spi.DynamoExecutionTier
import com.nexustools.jitdynamo.spi.DynamoRuntimeHooks
import com.nexustools.jitdynamo.spi.DynamoTieringPolicy
import com.nexustools.jitdynamo.wrapper.JavaClassWrapperGenerator
import com.nexustools.jitdynamo.wrapper.KotlinClassWrapperGenerator
import com.nexustools.kphp.optimizer.PhpOptimizationReport
import com.nexustools.kphp.runtime.PhpEngine
import java.io.ByteArrayOutputStream
import java.io.File
import java.util.jar.Attributes
import java.util.jar.JarEntry
import java.util.jar.JarOutputStream
import java.util.jar.Manifest

internal actual object KphpCompilerBackend {
    actual fun defaultTier(): DynamoExecutionTier = DynamoExecutionTier.JVM_BYTECODE

    actual fun supportedTiers(): Set<DynamoExecutionTier> =
        setOf(DynamoExecutionTier.JVM_BYTECODE, DynamoExecutionTier.INTERPRETER)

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
        val policy = DynamoTieringPolicy(
            invocationThreshold = 1,
            loopBackEdgeThreshold = 1,
            allowInterpreterFallback = options.allowInterpreterFallback,
            forceTier = targetTier
        )
        return when (targetTier) {
            DynamoExecutionTier.INTERPRETER -> {
                DynamoInterpreter(
                    hooks = hooks,
                    tieringPolicy = policy,
                    optimizationLevel = level
                ).compileModule(optimizedModule)
            }
            DynamoExecutionTier.JVM_BYTECODE,
            DynamoExecutionTier.JVM_JAVAC -> {
                JvmDynamoEngine(
                    policy = policy,
                    optimizationLevel = level,
                    intrinsicRegistry = registry,
                    customPasses = passes
                ).compileModule(optimizedModule, hooks)
            }
            DynamoExecutionTier.NATIVE_JIT -> {
                if (!options.allowInterpreterFallback) {
                    throw UnsupportedOperationException("Execution tier $targetTier is not supported on JVM target")
                }
                DynamoInterpreter(
                    hooks = hooks,
                    tieringPolicy = policy,
                    optimizationLevel = level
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
            KphpBundleTarget.JAR -> {
                val jarModule = KphpStandaloneJarRewriter.rewrite(module)
                val needsRecompile = jarModule !== module || compiledModule !is JvmCompiledModule
                val ownedEngine = if (!needsRecompile) null else PhpEngine()
                val tempJvmModule: JvmCompiledModule? = if (!needsRecompile) null else {
                    val tempEngine = ownedEngine!!
                    tempEngine.createContext().use { tempCtx ->
                        JvmDynamoEngine(
                            policy = DynamoTieringPolicy(
                                allowInterpreterFallback = false,
                                forceTier = DynamoExecutionTier.JVM_BYTECODE
                            ),
                            optimizationLevel = options.optimizationLevel
                        ).compileModule(jarModule, KphpDynamoRuntimeHooks(tempCtx))
                    }
                }
                val jvmModule = if (needsRecompile) tempJvmModule!! else compiledModule as JvmCompiledModule
                try {
                    val classEntries = LinkedHashMap<String, ByteArray>()
                    var mainClassName: String? = null
                    for ((internalName, bytes) in jvmModule.classBytes) {
                        val normalized = internalName.replace('.', '/')
                        if (mainClassName == null || normalized.endsWith("Module")) {
                            mainClassName = normalized.replace('/', '.')
                        }
                        classEntries["$normalized.class"] = bytes
                    }
                    val manifest = Manifest().apply {
                        mainAttributes[Attributes.Name.MANIFEST_VERSION] = "1.0"
                        mainAttributes[Attributes.Name("Kphp-Module")] = module.name
                        mainAttributes[Attributes.Name("Kphp-Noop")] = isNoop.toString()
                        if (mainClassName != null) {
                            mainAttributes[Attributes.Name.MAIN_CLASS] = mainClassName
                        }
                    }
                    val baos = ByteArrayOutputStream()
                    JarOutputStream(baos, manifest).use { jos ->
                        for ((entryName, bytes) in classEntries) {
                            jos.putNextEntry(JarEntry(entryName))
                            jos.write(bytes)
                            jos.closeEntry()
                        }
                        val metadataText = buildString {
                            appendLine("module=${module.name}")
                            appendLine("package=${module.packageName}")
                            appendLine("source=${module.sourceFile}")
                            appendLine("noop=$isNoop")
                            appendLine("classes=${jvmModule.classBytes.size}")
                        }
                        jos.putNextEntry(JarEntry("META-INF/kphp-bundle.properties"))
                        jos.write(metadataText.toByteArray(Charsets.UTF_8))
                        jos.closeEntry()
                    }
                    val jarBytes = baos.toByteArray()
                    val jarFileName = "${module.name.ifBlank { "PhpScript" }}.jar"
                    if (outputPath.isNotBlank()) {
                        val target = File(outputPath)
                        if (outputPath.endsWith(".jar", ignoreCase = true)) {
                            target.parentFile?.mkdirs()
                            target.writeBytes(jarBytes)
                        } else {
                            target.mkdirs()
                            File(target, jarFileName).writeBytes(jarBytes)
                        }
                    }
                    val binaries = LinkedHashMap<String, ByteArray>()
                    binaries[jarFileName] = jarBytes
                    binaries.putAll(classEntries)
                    KphpBundleArtifact(
                        target = KphpBundleTarget.JAR,
                        binaryEntries = binaries,
                        mainClassName = mainClassName,
                        isNoop = isNoop,
                        optimizationReport = optimizationReport
                    )
                } finally {
                    tempJvmModule?.close()
                    ownedEngine?.close()
                }
            }
            KphpBundleTarget.NATIVE_EXECUTABLE -> {
                throw UnsupportedOperationException(
                    "NATIVE_EXECUTABLE bundle emission requires a native target; emit JAR, KOTLIN_WRAPPERS, or JAVA_WRAPPERS on JVM"
                )
            }
        }
    }

    private fun writeTextSources(outputPath: String, sources: Map<String, String>) {
        if (outputPath.isBlank()) return
        val baseDir = File(outputPath)
        baseDir.mkdirs()
        for ((relPath, content) in sources) {
            val outFile = File(baseDir, relPath)
            outFile.parentFile?.mkdirs()
            outFile.writeText(content, Charsets.UTF_8)
        }
    }

    actual fun readCompiledObjectField(target: Any, name: String): Pair<Boolean, Any?> {
        var cls: Class<*>? = target.javaClass
        while (cls != null && cls != Any::class.java) {
            try {
                val f = cls.getDeclaredField(name)
                f.isAccessible = true
                return true to f.get(target)
            } catch (_: NoSuchFieldException) {
                cls = cls.superclass
            }
        }
        return false to null
    }

    actual fun writeCompiledObjectField(target: Any, name: String, value: Any?): Boolean {
        var cls: Class<*>? = target.javaClass
        while (cls != null && cls != Any::class.java) {
            try {
                val f = cls.getDeclaredField(name)
                f.isAccessible = true
                f.set(target, value)
                return true
            } catch (_: NoSuchFieldException) {
                cls = cls.superclass
            }
        }
        return false
    }
}

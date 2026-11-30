package com.nexustools.kphp.compiler

import com.nexustools.jitdynamo.interpreter.DynamoInterpreter
import com.nexustools.jitdynamo.ir.DynamoModule
import com.nexustools.jitdynamo.ir.opt.DynamoOptimizationLevel
import com.nexustools.jitdynamo.jvm.JvmBytecodeCache
import com.nexustools.jitdynamo.jvm.JvmCompiledModule
import com.nexustools.jitdynamo.jvm.JvmDynamoEngine
import com.nexustools.jitdynamo.spi.DynamoCompiledModule
import com.nexustools.jitdynamo.spi.DynamoExecutionTier
import com.nexustools.jitdynamo.spi.DynamoRuntimeHooks
import com.nexustools.jitdynamo.spi.DynamoTieringPolicy
import com.nexustools.kphp.optimizer.PhpFileLoader
import com.nexustools.kphp.runtime.PhpEngine
import java.util.concurrent.ConcurrentHashMap

/**
 * JVM implementation managing a scoped [JvmDynamoEngine], [JvmBytecodeCache], and tracked
 * unloadable [JvmCompiledModule] (`DynamoClassLoader`) instances.
 */
actual class KphpClassLoaderHandle actual constructor(
    private val engine: PhpEngine,
    private val options: KphpCompilerOptions,
    private val optimizationBundle: KphpOptimizationBundle
) : AutoCloseable {
    actual val optimizationLevel: DynamoOptimizationLevel = options.optimizationLevel

    private val bytecodeCache = JvmBytecodeCache()
    private val targetTier: DynamoExecutionTier = options.tier ?: DynamoExecutionTier.JVM_BYTECODE
    private val policy = DynamoTieringPolicy(
        invocationThreshold = 1,
        loopBackEdgeThreshold = 1,
        allowInterpreterFallback = options.allowInterpreterFallback,
        forceTier = targetTier
    )
    val jvmEngine: JvmDynamoEngine = JvmDynamoEngine(
        policy = policy,
        bytecodeCache = bytecodeCache,
        optimizationLevel = optimizationLevel,
        intrinsicRegistry = optimizationBundle.intrinsicRegistry,
        customPasses = optimizationBundle.irPasses
    )
    private val activeModules = ConcurrentHashMap<String, DynamoCompiledModule>()
    private val keysByFile = ConcurrentHashMap<String, MutableSet<String>>()
    private var closed: Boolean = false

    actual fun compileModule(
        module: DynamoModule,
        hooks: DynamoRuntimeHooks,
        moduleKey: String
    ): DynamoCompiledModule {
        check(!closed) { "Cannot compile module into closed KphpClassLoaderHandle" }
        val compiled: DynamoCompiledModule = when (targetTier) {
            DynamoExecutionTier.INTERPRETER -> {
                DynamoInterpreter(
                    hooks = hooks,
                    tieringPolicy = policy,
                    optimizationLevel = optimizationLevel
                ).compileModule(module)
            }
            DynamoExecutionTier.JVM_BYTECODE,
            DynamoExecutionTier.JVM_JAVAC -> {
                jvmEngine.compileModule(module, hooks)
            }
            DynamoExecutionTier.NATIVE_JIT -> {
                if (!options.allowInterpreterFallback) {
                    throw UnsupportedOperationException("Execution tier $targetTier is not supported on JVM target")
                }
                DynamoInterpreter(
                    hooks = hooks,
                    tieringPolicy = policy,
                    optimizationLevel = optimizationLevel
                ).compileModule(module)
            }
        }
        activeModules.put(moduleKey, compiled)?.let { old ->
            (old as? AutoCloseable)?.close()
        }
        if (module.sourceFile.isNotBlank() && !module.sourceFile.startsWith("<")) {
            val canonical = PhpFileLoader.canonicalizePath(module.sourceFile)
            keysByFile.computeIfAbsent(canonical) { ConcurrentHashMap.newKeySet() }.add(moduleKey)
        }
        return compiled
    }

    actual fun evictModule(key: String): Boolean {
        val removedModule = activeModules.remove(key)
        (removedModule as? AutoCloseable)?.close()
        val engineEvicted = jvmEngine.evictModule(key)
        for (set in keysByFile.values) set.remove(key)
        return removedModule != null || engineEvicted
    }

    actual fun invalidateFile(path: String): Int {
        val canonical = PhpFileLoader.canonicalizePath(path)
        var evicted = jvmEngine.invalidateFile(canonical)
        val raw = path.replace('\\', '/')
        if (raw != canonical) {
            evicted += jvmEngine.invalidateFile(raw)
        }
        val keys = keysByFile.remove(canonical)?.toList().orEmpty()
        for (k in keys) {
            val removed = activeModules.remove(k)
            if (removed != null) {
                (removed as? AutoCloseable)?.close()
                evicted++
            }
        }
        return evicted
    }

    actual fun activeModuleCount(): Int = activeModules.size

    actual fun clear() {
        for (mod in activeModules.values.toList()) {
            (mod as? AutoCloseable)?.close()
        }
        activeModules.clear()
        keysByFile.clear()
        jvmEngine.clearCache()
    }

    actual override fun close() {
        if (closed) return
        closed = true
        clear()
    }
}

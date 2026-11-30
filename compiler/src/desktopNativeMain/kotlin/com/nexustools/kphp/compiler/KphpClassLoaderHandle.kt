package com.nexustools.kphp.compiler

import com.nexustools.jitdynamo.interpreter.DynamoInterpreter
import com.nexustools.jitdynamo.ir.DynamoModule
import com.nexustools.jitdynamo.ir.opt.DynamoOptimizationLevel
import com.nexustools.jitdynamo.native.NativeJitEngine
import com.nexustools.jitdynamo.spi.DynamoCompiledModule
import com.nexustools.jitdynamo.spi.DynamoExecutionTier
import com.nexustools.jitdynamo.spi.DynamoRuntimeHooks
import com.nexustools.jitdynamo.spi.DynamoTieringPolicy
import com.nexustools.kphp.optimizer.PhpFileLoader
import com.nexustools.kphp.runtime.PhpEngine

/**
 * Desktop Native implementation managing a scoped [NativeJitEngine] whose [close] and
 * [invalidateFile] hooks release `NativeCompiledModule` executable memory.
 */
actual class KphpClassLoaderHandle actual constructor(
    private val engine: PhpEngine,
    private val options: KphpCompilerOptions,
    private val optimizationBundle: KphpOptimizationBundle
) : AutoCloseable {
    actual val optimizationLevel: DynamoOptimizationLevel = options.optimizationLevel

    private val targetTier: DynamoExecutionTier = options.tier ?: DynamoExecutionTier.NATIVE_JIT
    private val policy = DynamoTieringPolicy(
        invocationThreshold = 1,
        loopBackEdgeThreshold = 1,
        allowInterpreterFallback = options.allowInterpreterFallback,
        forceTier = targetTier
    )
    private val nativeEngine = NativeJitEngine(
        policy = policy,
        optimizationLevel = optimizationLevel,
        intrinsicRegistry = optimizationBundle.intrinsicRegistry,
        customPasses = optimizationBundle.irPasses
    )
    private val activeModules = LinkedHashMap<String, DynamoCompiledModule>()
    private val keysByFile = LinkedHashMap<String, MutableSet<String>>()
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
            DynamoExecutionTier.NATIVE_JIT -> {
                nativeEngine.compileModule(module, hooks, moduleKey)
            }
            DynamoExecutionTier.JVM_BYTECODE,
            DynamoExecutionTier.JVM_JAVAC -> {
                if (!options.allowInterpreterFallback) {
                    throw UnsupportedOperationException("Execution tier $targetTier is not supported on Desktop Native target")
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
            keysByFile.getOrPut(canonical) { LinkedHashSet() }.add(moduleKey)
        }
        return compiled
    }

    actual fun evictModule(key: String): Boolean {
        val removed = activeModules.remove(key)
        (removed as? AutoCloseable)?.close()
        val nativeEvicted = nativeEngine.evictModule(key)
        for (set in keysByFile.values) set.remove(key)
        return removed != null || nativeEvicted
    }

    actual fun invalidateFile(path: String): Int {
        val canonical = PhpFileLoader.canonicalizePath(path)
        var evicted = nativeEngine.invalidateFile(canonical)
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
        for (key in activeModules.keys.toList()) {
            evictModule(key)
        }
        activeModules.clear()
        keysByFile.clear()
    }

    actual override fun close() {
        if (closed) return
        closed = true
        clear()
        nativeEngine.close()
    }
}

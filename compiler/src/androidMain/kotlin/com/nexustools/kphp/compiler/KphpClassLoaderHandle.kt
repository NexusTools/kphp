package com.nexustools.kphp.compiler

import com.nexustools.jitdynamo.interpreter.DynamoInterpreter
import com.nexustools.jitdynamo.ir.DynamoModule
import com.nexustools.jitdynamo.ir.opt.DynamoOptimizationLevel
import com.nexustools.jitdynamo.spi.DynamoCompiledModule
import com.nexustools.jitdynamo.spi.DynamoExecutionTier
import com.nexustools.jitdynamo.spi.DynamoRuntimeHooks
import com.nexustools.jitdynamo.spi.DynamoTieringPolicy
import com.nexustools.kphp.optimizer.PhpFileLoader
import com.nexustools.kphp.runtime.PhpEngine

/**
 * Android implementation managing interpreter-tier compiled module lifetimes.
 */
actual class KphpClassLoaderHandle actual constructor(
    private val engine: PhpEngine,
    private val options: KphpCompilerOptions,
    private val optimizationBundle: KphpOptimizationBundle
) : AutoCloseable {
    actual val optimizationLevel: DynamoOptimizationLevel = options.optimizationLevel

    private val policy = DynamoTieringPolicy(
        invocationThreshold = 1,
        loopBackEdgeThreshold = 1,
        allowInterpreterFallback = true,
        forceTier = DynamoExecutionTier.INTERPRETER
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
        val targetTier = options.tier ?: DynamoExecutionTier.INTERPRETER
        if (targetTier != DynamoExecutionTier.INTERPRETER && !options.allowInterpreterFallback) {
            throw UnsupportedOperationException("Execution tier $targetTier is not available on Android target")
        }
        val compiled = DynamoInterpreter(
            hooks = hooks,
            tieringPolicy = policy,
            optimizationLevel = optimizationLevel
        ).compileModule(module)
        activeModules.put(moduleKey, compiled)?.let { (it as? AutoCloseable)?.close() }
        if (module.sourceFile.isNotBlank() && !module.sourceFile.startsWith("<")) {
            keysByFile.getOrPut(PhpFileLoader.canonicalizePath(module.sourceFile)) { LinkedHashSet() }.add(moduleKey)
        }
        return compiled
    }

    actual fun evictModule(key: String): Boolean {
        val removed = activeModules.remove(key)
        (removed as? AutoCloseable)?.close()
        for (set in keysByFile.values) set.remove(key)
        return removed != null
    }

    actual fun invalidateFile(path: String): Int {
        val canonical = PhpFileLoader.canonicalizePath(path)
        val keys = keysByFile.remove(canonical)?.toList().orEmpty()
        var evicted = 0
        for (k in keys) {
            if (evictModule(k)) evicted++
        }
        return evicted
    }

    actual fun activeModuleCount(): Int = activeModules.size

    actual fun clear() {
        for (m in activeModules.values.toList()) (m as? AutoCloseable)?.close()
        activeModules.clear()
        keysByFile.clear()
    }

    actual override fun close() {
        if (closed) return
        closed = true
        clear()
    }
}

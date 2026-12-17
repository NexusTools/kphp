package com.nexustools.kphp.compiler

import com.nexustools.jitdynamo.interpreter.DynamoInterpreter
import com.nexustools.jitdynamo.ir.DynamoModule
import com.nexustools.jitdynamo.ir.opt.DynamoOptimizationLevel
import com.nexustools.jitdynamo.ir.opt.DynamoOptimizationPipeline
import com.nexustools.jitdynamo.spi.DynamoCompiledModule
import com.nexustools.jitdynamo.spi.DynamoExecutionTier
import com.nexustools.jitdynamo.spi.DynamoRuntimeHooks
import com.nexustools.jitdynamo.spi.DynamoTieringPolicy
import com.nexustools.knode.runtime.KNodePlatformLock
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
    actual val optimizationLevel: DynamoOptimizationLevel = optimizationBundle.level

    private val lock = KNodePlatformLock()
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
        lock.withLock {
            check(!closed) { "Cannot compile module into closed KphpClassLoaderHandle" }
        }
        val targetTier = options.tier ?: DynamoExecutionTier.INTERPRETER
        if (targetTier != DynamoExecutionTier.INTERPRETER && !options.allowInterpreterFallback) {
            throw UnsupportedOperationException("Execution tier $targetTier is not available on Android target")
        }
        val optimizedModule = DynamoOptimizationPipeline(
            level = optimizationLevel,
            intrinsicRegistry = optimizationBundle.intrinsicRegistry,
            customPasses = optimizationBundle.irPasses
        ).optimizeModule(module)
        val compiled = DynamoInterpreter(
            hooks = hooks,
            tieringPolicy = policy,
            optimizationLevel = DynamoOptimizationLevel.O0
        ).compileModule(optimizedModule)
        val displaced = lock.withLock {
            if (closed) {
                (compiled as? AutoCloseable)?.close()
                throw IllegalStateException("Cannot compile module into closed KphpClassLoaderHandle")
            }
            val old = activeModules.put(moduleKey, compiled)
            if (module.sourceFile.isNotBlank() && !module.sourceFile.startsWith("<")) {
                keysByFile.getOrPut(PhpFileLoader.canonicalizePath(module.sourceFile)) { LinkedHashSet() }.add(moduleKey)
            }
            old
        }
        (displaced as? AutoCloseable)?.close()
        return compiled
    }

    actual fun evictModule(key: String): Boolean {
        val removed = lock.withLock {
            val rem = activeModules.remove(key)
            for (set in keysByFile.values) set.remove(key)
            rem
        }
        (removed as? AutoCloseable)?.close()
        return removed != null
    }

    actual fun invalidateFile(path: String): Int {
        val canonical = PhpFileLoader.canonicalizePath(path)
        val keys = lock.withLock {
            keysByFile.remove(canonical)?.toList().orEmpty()
        }
        var evicted = 0
        for (k in keys) {
            if (evictModule(k)) evicted++
        }
        return evicted
    }

    actual fun activeModuleCount(): Int = lock.withLock { activeModules.size }

    actual fun clear() {
        val snapshot = lock.withLock {
            val list = activeModules.values.toList()
            activeModules.clear()
            keysByFile.clear()
            list
        }
        for (m in snapshot) (m as? AutoCloseable)?.close()
    }

    actual override fun close() {
        val shouldClear = lock.withLock {
            if (closed) return@withLock false
            closed = true
            true
        }
        if (shouldClear) {
            clear()
        }
    }
}

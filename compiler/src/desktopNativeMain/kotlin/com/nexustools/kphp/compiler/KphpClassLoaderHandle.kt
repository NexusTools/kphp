package com.nexustools.kphp.compiler

import com.nexustools.jitdynamo.interpreter.DynamoInterpreter
import com.nexustools.jitdynamo.ir.DynamoModule
import com.nexustools.jitdynamo.ir.opt.DynamoOptimizationLevel
import com.nexustools.jitdynamo.ir.opt.DynamoOptimizationPipeline
import com.nexustools.jitdynamo.native.NativeJitEngine
import com.nexustools.jitdynamo.spi.DynamoCompiledModule
import com.nexustools.jitdynamo.spi.DynamoExecutionTier
import com.nexustools.jitdynamo.spi.DynamoRuntimeHooks
import com.nexustools.jitdynamo.spi.DynamoTieringPolicy
import com.nexustools.knode.runtime.KNodePlatformLock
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
    actual val optimizationLevel: DynamoOptimizationLevel = optimizationBundle.level

    private val lock = KNodePlatformLock()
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
        lock.withLock {
            check(!closed) { "Cannot compile module into closed KphpClassLoaderHandle" }
        }
        val compiled: DynamoCompiledModule = when (targetTier) {
            DynamoExecutionTier.INTERPRETER -> {
                val optimizedModule = DynamoOptimizationPipeline(
                    level = optimizationLevel,
                    intrinsicRegistry = optimizationBundle.intrinsicRegistry,
                    customPasses = optimizationBundle.irPasses
                ).optimizeModule(module)
                DynamoInterpreter(
                    hooks = hooks,
                    tieringPolicy = policy,
                    optimizationLevel = DynamoOptimizationLevel.O0
                ).compileModule(optimizedModule)
            }
            DynamoExecutionTier.NATIVE_JIT -> {
                nativeEngine.compileModule(module, hooks, moduleKey)
            }
            DynamoExecutionTier.JVM_BYTECODE,
            DynamoExecutionTier.JVM_JAVAC -> {
                if (!options.allowInterpreterFallback) {
                    throw UnsupportedOperationException("Execution tier $targetTier is not supported on Desktop Native target")
                }
                val optimizedModule = DynamoOptimizationPipeline(
                    level = optimizationLevel,
                    intrinsicRegistry = optimizationBundle.intrinsicRegistry,
                    customPasses = optimizationBundle.irPasses
                ).optimizeModule(module)
                DynamoInterpreter(
                    hooks = hooks,
                    tieringPolicy = policy,
                    optimizationLevel = DynamoOptimizationLevel.O0
                ).compileModule(optimizedModule)
            }
        }
        val displaced = lock.withLock {
            if (closed) {
                (compiled as? AutoCloseable)?.close()
                throw IllegalStateException("Cannot compile module into closed KphpClassLoaderHandle")
            }
            val old = activeModules.put(moduleKey, compiled)
            if (module.sourceFile.isNotBlank() && !module.sourceFile.startsWith("<")) {
                val canonical = PhpFileLoader.canonicalizePath(module.sourceFile)
                keysByFile.getOrPut(canonical) { LinkedHashSet() }.add(moduleKey)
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
        val nativeEvicted = nativeEngine.evictModule(key)
        return removed != null || nativeEvicted
    }

    actual fun invalidateFile(path: String): Int {
        val canonical = PhpFileLoader.canonicalizePath(path)
        var evicted = nativeEngine.invalidateFile(canonical)
        val removedModules = lock.withLock {
            val keys = keysByFile.remove(canonical)?.toList().orEmpty()
            buildList {
                for (k in keys) {
                    activeModules.remove(k)?.let { add(it) }
                }
            }
        }
        for (removed in removedModules) {
            (removed as? AutoCloseable)?.close()
            evicted++
        }
        return evicted
    }

    actual fun activeModuleCount(): Int = lock.withLock { activeModules.size }

    actual fun clear() {
        val keys = lock.withLock { activeModules.keys.toList() }
        for (key in keys) {
            evictModule(key)
        }
        lock.withLock {
            activeModules.clear()
            keysByFile.clear()
        }
    }

    actual override fun close() {
        val shouldClose = lock.withLock {
            if (closed) return@withLock false
            closed = true
            true
        }
        if (shouldClose) {
            clear()
            nativeEngine.close()
        }
    }
}

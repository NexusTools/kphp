package com.nexustools.kphp.compiler

import com.nexustools.jitdynamo.interpreter.DynamoInterpreter
import com.nexustools.jitdynamo.ir.DynamoModule
import com.nexustools.jitdynamo.ir.opt.DynamoOptimizationLevel
import com.nexustools.jitdynamo.ir.opt.DynamoOptimizationPipeline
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
import java.util.concurrent.locks.ReentrantLock
import kotlin.concurrent.withLock

/**
 * JVM implementation managing a scoped [JvmDynamoEngine], [JvmBytecodeCache], and tracked
 * unloadable [JvmCompiledModule] (`DynamoClassLoader`) instances.
 */
actual class KphpClassLoaderHandle actual constructor(
    private val engine: PhpEngine,
    private val options: KphpCompilerOptions,
    private val optimizationBundle: KphpOptimizationBundle
) : AutoCloseable {
    actual val optimizationLevel: DynamoOptimizationLevel = optimizationBundle.level

    private val lock = ReentrantLock()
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
    @Volatile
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
            DynamoExecutionTier.JVM_BYTECODE,
            DynamoExecutionTier.JVM_JAVAC -> {
                jvmEngine.compileModule(module, hooks)
            }
            DynamoExecutionTier.NATIVE_JIT -> {
                if (!options.allowInterpreterFallback) {
                    throw UnsupportedOperationException("Execution tier $targetTier is not supported on JVM target")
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
                keysByFile.computeIfAbsent(canonical) { ConcurrentHashMap.newKeySet() }.add(moduleKey)
            }
            old
        }
        (displaced as? AutoCloseable)?.close()
        return compiled
    }

    actual fun evictModule(key: String): Boolean {
        val removedModule = lock.withLock {
            val rem = activeModules.remove(key)
            for (set in keysByFile.values) set.remove(key)
            rem
        }
        (removedModule as? AutoCloseable)?.close()
        val engineEvicted = jvmEngine.evictModule(key)
        return removedModule != null || engineEvicted
    }

    actual fun invalidateFile(path: String): Int {
        val canonical = PhpFileLoader.canonicalizePath(path)
        var evicted = jvmEngine.invalidateFile(canonical)
        val raw = path.replace('\\', '/')
        if (raw != canonical) {
            evicted += jvmEngine.invalidateFile(raw)
        }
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

    actual fun activeModuleCount(): Int = activeModules.size

    actual fun clear() {
        val snapshot = lock.withLock {
            val list = activeModules.values.toList()
            activeModules.clear()
            keysByFile.clear()
            list
        }
        for (mod in snapshot) {
            (mod as? AutoCloseable)?.close()
        }
        jvmEngine.clearCache()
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

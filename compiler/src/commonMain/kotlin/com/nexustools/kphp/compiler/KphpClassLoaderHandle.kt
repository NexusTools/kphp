package com.nexustools.kphp.compiler

import com.nexustools.jitdynamo.ir.DynamoModule
import com.nexustools.jitdynamo.ir.opt.DynamoOptimizationLevel
import com.nexustools.jitdynamo.spi.DynamoCompiledModule
import com.nexustools.jitdynamo.spi.DynamoRuntimeHooks
import com.nexustools.kphp.runtime.PhpEngine

/**
 * Platform-specific unloadable JIT/classloader lifetime handle bound to a [PhpEngine] or
 * per-request [com.nexustools.kphp.runtime.PhpContext] via `AutoCloseable`.
 *
 * Evicting a module or closing the handle immediately unloads its child `DynamoClassLoader`
 * (JVM) or releases native code memory (`NativeJitEngine` / `NativeCompiledModule` on Native).
 */
expect class KphpClassLoaderHandle(
    engine: PhpEngine,
    options: KphpCompilerOptions = KphpCompilerOptions(),
    optimizationBundle: KphpOptimizationBundle = KphpOptimizationBundle.collect(engine, options, null)
) : AutoCloseable {
    val optimizationLevel: DynamoOptimizationLevel

    fun compileModule(
        module: DynamoModule,
        hooks: DynamoRuntimeHooks,
        moduleKey: String = module.name
    ): DynamoCompiledModule

    fun evictModule(key: String): Boolean

    fun invalidateFile(path: String): Int

    fun activeModuleCount(): Int

    fun clear()

    override fun close()
}

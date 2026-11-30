package com.nexustools.kphp.compiler

import com.nexustools.jitdynamo.ir.DynamoModule
import com.nexustools.jitdynamo.spi.DynamoCompiledModule
import com.nexustools.jitdynamo.spi.DynamoExecutionTier
import com.nexustools.jitdynamo.spi.DynamoRuntimeHooks
import com.nexustools.kphp.optimizer.PhpOptimizationReport

internal expect object KphpCompilerBackend {
    fun defaultTier(): DynamoExecutionTier

    fun supportedTiers(): Set<DynamoExecutionTier>

    fun compileModule(
        module: DynamoModule,
        hooks: DynamoRuntimeHooks,
        options: KphpCompilerOptions,
        optimizationBundle: KphpOptimizationBundle? = null,
        classLoaderHandle: KphpClassLoaderHandle? = null,
        moduleKey: String? = null
    ): DynamoCompiledModule

    fun emitBundle(
        module: DynamoModule,
        compiledModule: DynamoCompiledModule,
        outputPath: String,
        options: KphpCompilerOptions,
        isNoop: Boolean,
        optimizationReport: PhpOptimizationReport?
    ): KphpBundleArtifact

    fun readCompiledObjectField(target: Any, name: String): Pair<Boolean, Any?>

    fun writeCompiledObjectField(target: Any, name: String, value: Any?): Boolean
}

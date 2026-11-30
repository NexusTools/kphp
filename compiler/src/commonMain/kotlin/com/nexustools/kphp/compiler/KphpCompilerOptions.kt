package com.nexustools.kphp.compiler

import com.nexustools.jitdynamo.ir.opt.DynamoOptimizationLevel
import com.nexustools.jitdynamo.spi.DynamoExecutionTier
import com.nexustools.jitdynamo.wrapper.DynamoWrapperMode
import com.nexustools.kphp.abi.KphpOptimizationRegistrar
import com.nexustools.kphp.optimizer.PhpFileLoader
import com.nexustools.kphp.optimizer.StaticImportPolicy

/**
 * Compilation options controlling execution tier, interpreter fallback policy, optimization level
 * (defaulting to [DynamoOptimizationLevel.O3]), two-stage PHP optimization, incremental caches,
 * standalone no-op dismissal, and wrapper/bundle generation.
 */
data class KphpCompilerOptions(
    val tier: DynamoExecutionTier? = null,
    val allowInterpreterFallback: Boolean = false,
    val strictTypesDefault: Boolean = false,
    val importPolicy: StaticImportPolicy = StaticImportPolicy.HYBRID_BOUNDARY,
    val optimizeStage1: Boolean = true,
    val optimizeStage2: Boolean = true,
    val enableNoopBypass: Boolean = true,
    val isStandaloneEntrypoint: Boolean = true,
    val treeShakeDeadSymbols: Boolean = true,
    val stripDeadDefines: Boolean = true,
    val packageName: String = "com.nexustools.kphp.generated",
    val moduleName: String = "PhpScript",
    val fileLoader: PhpFileLoader? = null,
    val bundleTarget: KphpBundleTarget = KphpBundleTarget.JAR,
    val optimizationLevel: DynamoOptimizationLevel = DynamoOptimizationLevel.O3,
    val optimizationRegistrar: KphpOptimizationRegistrar? = null,
    val perFileCache: PhpPerFileIrCache? = null,
    val wholeProgramCache: PhpWholeProgramCache? = null,
    val wrapperMode: DynamoWrapperMode = DynamoWrapperMode.COMPILED_BACKED
)

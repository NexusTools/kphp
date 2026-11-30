package com.nexustools.kphp.optimizer

import com.nexustools.kphp.parser.ast.PhpProgram

/**
 * Configuration options for Stage 2 [PhpWholeProgramOptimizer].
 */
data class PhpWholeProgramOptions(
    val engineConfig: PhpEngineCompileConfig = PhpEngineCompileConfig.default(),
    val policy: StaticImportPolicy = StaticImportPolicy.STRICT,
    val maxFixedPointIterations: Int = 8,
    val stripDeadDefines: Boolean = true,
    val treeShakeDeadSymbols: Boolean = true,
    val cachedProgramProvider: ((String) -> PhpProgram?)? = null,
    val onProgramParsed: ((String, String, PhpProgram) -> Unit)? = null,
    val onMissingProbe: ((String) -> Unit)? = null
)

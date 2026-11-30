package com.nexustools.kphp.optimizer

/**
 * Diagnostic summary produced by Stage 2 [PhpWholeProgramOptimizer].
 */
data class PhpOptimizationReport(
    val entryFilePath: String,
    val loadedFiles: List<String>,
    val prunedFiles: List<String>,
    val elidedOnceIncludes: List<String>,
    val dynamicBoundaries: List<String>,
    val foldedConstants: Map<String, PhpCompileTimeValue>,
    val strippedDefines: List<String>,
    val treeShakenSymbols: List<String>,
    val fixedPointIterations: Int,
    val isClosedWorld: Boolean
)

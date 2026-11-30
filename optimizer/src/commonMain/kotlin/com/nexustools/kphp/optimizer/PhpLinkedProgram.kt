package com.nexustools.kphp.optimizer

import com.nexustools.kphp.parser.ast.PhpStatement

/**
 * Whole-program linked and optimized AST output produced by Stage 2 [PhpWholeProgramOptimizer].
 */
data class PhpLinkedProgram(
    val entryFilePath: String,
    val statements: List<PhpStatement>,
    val helperUnits: List<PhpLinkedHelperUnit>,
    val report: PhpOptimizationReport
)

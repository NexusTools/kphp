package com.nexustools.kphp.optimizer

import com.nexustools.kphp.parser.ast.PhpProgram

/**
 * Pluggable Stage 1 / Stage 2 AST optimization pass registered via [PhpEngineCompileConfig]
 * or extension optimization registrars.
 */
interface PhpAstOptimizationPass {
    val id: String

    val priority: Int
        get() = 0

    fun optimize(program: PhpProgram, context: PhpOptimizationContext): PhpProgram
}

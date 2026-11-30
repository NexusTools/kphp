package com.nexustools.kphp.abi

import com.nexustools.kphp.optimizer.PhpOptimizationContext
import com.nexustools.kphp.parser.ast.PhpProgram

/**
 * Pluggable PHP AST optimization pass registered by built-in or consumer KPHP extensions
 * via [KphpOptimizationRegistrar.registerAstPass].
 */
fun interface KphpAstOptimizationPass {
    val id: String
        get() = this::class.simpleName ?: "kphp.ast.pass"

    val priority: Int
        get() = 0

    fun optimize(program: PhpProgram): PhpProgram

    fun optimize(program: PhpProgram, context: PhpOptimizationContext): PhpProgram = optimize(program)
}

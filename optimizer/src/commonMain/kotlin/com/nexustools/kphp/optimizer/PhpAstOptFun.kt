package com.nexustools.kphp.optimizer

/**
 * Synchronous AST call-folding hook attached to standard or custom PHP functions.
 */
fun interface PhpAstOptFun {
    fun optimize(context: PhpOptimizationContext, args: List<PhpCompileTimeValue>): PhpOptResult
}

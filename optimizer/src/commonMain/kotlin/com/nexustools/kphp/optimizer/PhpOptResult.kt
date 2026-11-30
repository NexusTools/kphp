package com.nexustools.kphp.optimizer

/**
 * Result returned by a [PhpAstOptFun] hook: either a folded compile-time [Value] or [Leave] to preserve the call.
 */
sealed class PhpOptResult {
    data class Value(val value: PhpCompileTimeValue) : PhpOptResult()
    data object Leave : PhpOptResult()
}

package com.nexustools.kphp.optimizer

/**
 * Result of [PhpStandaloneNoopAnalyzer] indicating whether a PHP file executed standalone
 * is a provable zero-side-effect no-op or may produce observable behavior.
 */
sealed class PhpStandaloneNoopResult {
    data object NotNoop : PhpStandaloneNoopResult()
    data class Noop(val reason: PhpNoopReason) : PhpStandaloneNoopResult()
}

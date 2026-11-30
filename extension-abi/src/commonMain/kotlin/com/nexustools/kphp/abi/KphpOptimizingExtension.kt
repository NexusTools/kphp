package com.nexustools.kphp.abi

/**
 * Capability interface implemented by KPHP extensions that register AST or `jitdynamo`
 * IR optimization passes, pure intrinsic evaluators, function effect descriptors, or
 * precompiled artifact materializers.
 */
interface KphpOptimizingExtension {
    fun registerOptimizations(registrar: KphpOptimizationRegistrar)
}

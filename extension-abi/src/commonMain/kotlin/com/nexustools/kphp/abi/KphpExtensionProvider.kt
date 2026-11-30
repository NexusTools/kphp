package com.nexustools.kphp.abi

/**
 * Service provider contract implemented by every modular KPHP extension and third-party
 * JVM JAR or bundled mobile extension.
 */
interface KphpExtensionProvider {
    val descriptor: KphpExtensionDescriptor

    fun register(registrar: KphpExtensionRegistrar)

    fun registerOptimizations(registrar: KphpOptimizationRegistrar) {}
}

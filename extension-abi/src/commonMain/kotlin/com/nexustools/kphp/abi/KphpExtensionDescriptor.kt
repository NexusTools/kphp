package com.nexustools.kphp.abi

/**
 * Immutable metadata describing a loadable KPHP extension module.
 */
data class KphpExtensionDescriptor(
    val name: String,
    val version: String = "1.0.0",
    val abiVersion: Int = KphpExtensionAbiVersion.ABI_VERSION,
    val description: String = "",
    val dependencies: List<String> = emptyList()
)

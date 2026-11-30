package com.nexustools.kphp.abi

/**
 * Exception raised when a dynamic JVM or native extension reports an incompatible ABI version.
 */
class KphpExtensionAbiMismatchException(
    val extensionName: String,
    val expectedVersion: Int,
    val actualVersion: Int,
    message: String = "ABI version mismatch for extension '$extensionName': expected $expectedVersion, got $actualVersion"
) : KphpExtensionLoadException(message)

package com.nexustools.kphp.abi

/**
 * ABI version contract shared across KPHP host binaries, JVM JAR plugins,
 * and native `.dll`/`.so`/`.dylib` extension libraries.
 */
object KphpExtensionAbiVersion {
    const val ABI_VERSION_V1: Int = 1
    const val ABI_VERSION: Int = 2

    fun isCompatible(version: Int): Boolean =
        version == ABI_VERSION_V1 || version == ABI_VERSION

    fun requireCompatible(extensionName: String, actualVersion: Int) {
        if (!isCompatible(actualVersion)) {
            throw KphpExtensionAbiMismatchException(
                extensionName = extensionName,
                expectedVersion = ABI_VERSION,
                actualVersion = actualVersion
            )
        }
    }
}

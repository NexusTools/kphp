package com.nexustools.kphp.abi

actual object KphpNativeHostAbiBridge {
    actual fun isNativeHostAbiSupported(): Boolean = false

    actual fun abiVersion(): Int = KphpExtensionAbiVersion.ABI_VERSION
}

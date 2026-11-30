package com.nexustools.kphp.abi

/**
 * Platform bridge connecting [KphpExtensionRegistrar] with the C ABI defined in
 * `kphp_extension_abi.h` (`kphp_c_abi` cinterop on desktop native platforms).
 */
expect object KphpNativeHostAbiBridge {
    fun isNativeHostAbiSupported(): Boolean

    fun abiVersion(): Int
}

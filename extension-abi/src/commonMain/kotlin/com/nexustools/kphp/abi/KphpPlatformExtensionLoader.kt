package com.nexustools.kphp.abi

/**
 * Target-specific provider discovery and dynamic library loading hook for [KphpExtensionLoader].
 */
internal expect object KphpPlatformExtensionLoader {
    fun discoverProviders(): List<KphpExtensionProvider>

    fun loadDynamicLibrary(
        path: String,
        extensionName: String,
        registrar: KphpExtensionRegistrar,
        entryClassName: String?
    ): KphpLoadedExtension
}

package com.nexustools.kphp.abi

import kotlinx.cinterop.ExperimentalForeignApi

@OptIn(ExperimentalForeignApi::class)
actual object KphpExtensionLoader {
    actual fun registerBundledProvider(provider: KphpExtensionProvider) {
        KphpBundledProviderRegistry.register(provider)
    }

    actual fun unregisterBundledProvider(name: String): Boolean =
        KphpBundledProviderRegistry.unregister(name)

    actual fun getBundledProviders(): List<KphpExtensionProvider> =
        KphpBundledProviderRegistry.all()

    actual fun clearBundledProviders() {
        KphpBundledProviderRegistry.clear()
    }

    actual fun discoverProviders(): List<KphpExtensionProvider> =
        KphpBundledProviderRegistry.all()

    actual fun loadBundled(name: String, registrar: KphpExtensionRegistrar): KphpLoadedExtension =
        KphpBundledProviderRegistry.loadSingle(name, registrar)

    actual fun loadAllBundled(registrar: KphpExtensionRegistrar): List<KphpLoadedExtension> =
        KphpBundledProviderRegistry.loadAll(registrar)

    actual fun loadDynamicLibrary(
        path: String,
        extensionName: String,
        registrar: KphpExtensionRegistrar,
        entryClassName: String?
    ): KphpLoadedExtension {
        val handle = KphpNativeLibrarySupport.open(path)
        var closeOnError = true
        try {
            val cleanName = extensionName.lowercase().replace('-', '_')
            val abiVersionSym = KphpNativeLibrarySupport.symbol(handle, "kphp_ext_${cleanName}_abi_version")
                ?: KphpNativeLibrarySupport.symbol(handle, "kphp_ext_abi_version")
            val initSym = KphpNativeLibrarySupport.symbol(handle, "kphp_ext_${cleanName}_init")
                ?: KphpNativeLibrarySupport.symbol(handle, "kphp_extension_init")
                ?: throw KphpExtensionLoadException(
                    "Native library '$path' does not export 'kphp_ext_${cleanName}_init' or 'kphp_extension_init'"
                )
            val shutdownSym = KphpNativeLibrarySupport.symbol(handle, "kphp_ext_${cleanName}_shutdown")
                ?: KphpNativeLibrarySupport.symbol(handle, "kphp_extension_shutdown")

            val loaded = KphpNativeHostAbiBridge.invokeNativeExtensionInit(
                extensionName = extensionName,
                sourcePath = path,
                abiVersionSymbol = abiVersionSym,
                initSymbol = initSym,
                shutdownSymbol = shutdownSym,
                registrar = registrar,
                onLibraryClose = { KphpNativeLibrarySupport.close(handle) }
            )
            closeOnError = false
            return loaded
        } finally {
            if (closeOnError) {
                KphpNativeLibrarySupport.close(handle)
            }
        }
    }
}

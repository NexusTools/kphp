package com.nexustools.kphp.abi

internal actual object KphpPlatformExtensionLoader {
    actual fun discoverProviders(): List<KphpExtensionProvider> =
        KphpBundledProviderRegistry.all()

    actual fun loadDynamicLibrary(
        path: String,
        extensionName: String,
        registrar: KphpExtensionRegistrar,
        entryClassName: String?
    ): KphpLoadedExtension {
        if (KphpBundledProviderRegistry.get(extensionName) != null) {
            return KphpBundledProviderRegistry.loadSingle(extensionName, registrar)
        }
        throw KphpExtensionLoadException(
            "Dynamic library loading from '$path' is not supported on iOS; use registerBundledProvider()"
        )
    }
}

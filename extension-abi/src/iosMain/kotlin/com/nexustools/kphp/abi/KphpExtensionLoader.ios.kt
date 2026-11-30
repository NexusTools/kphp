package com.nexustools.kphp.abi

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
        if (KphpBundledProviderRegistry.get(extensionName) != null) {
            return loadBundled(extensionName, registrar)
        }
        throw KphpExtensionLoadException(
            "Dynamic library loading from '$path' is not supported on iOS; use registerBundledProvider()"
        )
    }
}

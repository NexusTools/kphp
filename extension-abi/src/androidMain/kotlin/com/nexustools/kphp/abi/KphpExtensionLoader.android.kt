package com.nexustools.kphp.abi

import java.util.ServiceLoader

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

    actual fun discoverProviders(): List<KphpExtensionProvider> {
        val discovered = LinkedHashMap<String, KphpExtensionProvider>()
        for (p in KphpBundledProviderRegistry.all()) {
            KphpExtensionAbiVersion.requireCompatible(p.descriptor.name, p.descriptor.abiVersion)
            discovered[p.descriptor.name.lowercase()] = p
        }
        val loader = KphpExtensionProvider::class.java.classLoader
        for (p in ServiceLoader.load(KphpExtensionProvider::class.java, loader)) {
            KphpExtensionAbiVersion.requireCompatible(p.descriptor.name, p.descriptor.abiVersion)
            if (!discovered.containsKey(p.descriptor.name.lowercase())) {
                discovered[p.descriptor.name.lowercase()] = p
            }
        }
        return discovered.values.toList()
    }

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
            "Dynamic library loading from '$path' is not supported on Android; use registerBundledProvider()"
        )
    }
}

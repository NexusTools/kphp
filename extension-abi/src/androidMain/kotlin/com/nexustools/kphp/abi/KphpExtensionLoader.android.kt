package com.nexustools.kphp.abi

import java.util.ServiceLoader

internal actual object KphpPlatformExtensionLoader {
    actual fun discoverProviders(): List<KphpExtensionProvider> {
        val discovered = LinkedHashMap<String, KphpExtensionProvider>()
        for (p in KphpBundledProviderRegistry.all()) {
            KphpExtensionAbiVersion.requireCompatible(p.descriptor.name, p.descriptor.abiVersion)
            discovered[p.descriptor.name.lowercase()] = p
        }
        val loader = KphpExtensionProvider::class.java.classLoader
        for (p in ServiceLoader.load(KphpExtensionProvider::class.java, loader)) {
            KphpExtensionAbiVersion.requireCompatible(p.descriptor.name, p.descriptor.abiVersion)
            discovered.putIfAbsent(p.descriptor.name.lowercase(), p)
        }
        return discovered.values.toList()
    }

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
            "Dynamic library loading from '$path' is not supported on Android; use registerBundledProvider()"
        )
    }
}

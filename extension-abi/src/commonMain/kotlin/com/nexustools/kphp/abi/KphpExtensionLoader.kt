package com.nexustools.kphp.abi

/**
 * Multiplatform extension loader handling:
 * - Windows (`LoadLibraryW`/`GetProcAddress`/`FreeLibrary`),
 * - Linux/macOS (`dlopen`/`dlsym`/`dlclose`),
 * - JVM (`ServiceLoader<KphpExtensionProvider>`, `URLClassLoader`, `Class.forName`),
 * - Android/iOS (in-process bundled provider registry).
 */
object KphpExtensionLoader {
    fun registerBundledProvider(provider: KphpExtensionProvider) {
        KphpBundledProviderRegistry.register(provider)
    }

    fun unregisterBundledProvider(name: String): Boolean =
        KphpBundledProviderRegistry.unregister(name)

    fun getBundledProviders(): List<KphpExtensionProvider> =
        KphpBundledProviderRegistry.all()

    fun clearBundledProviders() {
        KphpBundledProviderRegistry.clear()
    }

    fun discoverProviders(): List<KphpExtensionProvider> =
        KphpPlatformExtensionLoader.discoverProviders()

    fun loadBundled(name: String, registrar: KphpExtensionRegistrar): KphpLoadedExtension =
        KphpBundledProviderRegistry.loadSingle(name, registrar)

    fun loadAllBundled(registrar: KphpExtensionRegistrar): List<KphpLoadedExtension> =
        KphpBundledProviderRegistry.loadAll(registrar)

    fun loadDynamicLibrary(
        path: String,
        extensionName: String,
        registrar: KphpExtensionRegistrar,
        entryClassName: String? = null
    ): KphpLoadedExtension =
        KphpPlatformExtensionLoader.loadDynamicLibrary(path, extensionName, registrar, entryClassName)
}

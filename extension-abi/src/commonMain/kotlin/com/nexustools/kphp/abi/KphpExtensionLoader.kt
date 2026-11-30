package com.nexustools.kphp.abi

/**
 * Multiplatform extension loader handling:
 * - Windows (`LoadLibraryA`/`GetProcAddress`/`FreeLibrary`),
 * - Linux/macOS (`dlopen`/`dlsym`/`dlclose`),
 * - JVM (`ServiceLoader<KphpExtensionProvider>`, `URLClassLoader`, `Class.forName`),
 * - Android/iOS (in-process bundled provider registry).
 */
expect object KphpExtensionLoader {
    fun registerBundledProvider(provider: KphpExtensionProvider)

    fun unregisterBundledProvider(name: String): Boolean

    fun getBundledProviders(): List<KphpExtensionProvider>

    fun clearBundledProviders()

    fun discoverProviders(): List<KphpExtensionProvider>

    fun loadBundled(name: String, registrar: KphpExtensionRegistrar): KphpLoadedExtension

    fun loadAllBundled(registrar: KphpExtensionRegistrar): List<KphpLoadedExtension>

    fun loadDynamicLibrary(
        path: String,
        extensionName: String,
        registrar: KphpExtensionRegistrar,
        entryClassName: String? = null
    ): KphpLoadedExtension
}

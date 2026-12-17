package com.nexustools.kphp.abi

import com.nexustools.knode.runtime.KNodePlatformLock

/**
 * Thread-safe in-process registry for statically linked / bundled [KphpExtensionProvider]s.
 */
internal object KphpBundledProviderRegistry {
    private val lock = KNodePlatformLock()
    private val providers = LinkedHashMap<String, KphpExtensionProvider>()

    fun register(provider: KphpExtensionProvider) {
        KphpExtensionAbiVersion.requireCompatible(provider.descriptor.name, provider.descriptor.abiVersion)
        lock.withLock {
            providers[provider.descriptor.name.lowercase()] = provider
        }
    }

    fun unregister(name: String): Boolean = lock.withLock {
        providers.remove(name.lowercase()) != null
    }

    fun get(name: String): KphpExtensionProvider? = lock.withLock {
        providers[name.lowercase()]
    }

    fun all(): List<KphpExtensionProvider> = lock.withLock {
        providers.values.toList()
    }

    fun clear() {
        lock.withLock {
            providers.clear()
        }
    }

    fun loadSingle(name: String, registrar: KphpExtensionRegistrar): KphpLoadedExtension {
        val provider = get(name)
            ?: throw KphpExtensionLoadException("Bundled extension '$name' is not registered")
        KphpExtensionAbiVersion.requireCompatible(provider.descriptor.name, provider.descriptor.abiVersion)
        provider.register(registrar)
        registrar.optimizationRegistrar?.let { optReg ->
            provider.registerOptimizations(optReg)
        }
        return KphpLoadedExtension(
            descriptor = provider.descriptor,
            source = "bundled:${provider.descriptor.name}"
        )
    }

    fun loadAll(registrar: KphpExtensionRegistrar): List<KphpLoadedExtension> =
        all().map { provider ->
            KphpExtensionAbiVersion.requireCompatible(provider.descriptor.name, provider.descriptor.abiVersion)
            provider.register(registrar)
            registrar.optimizationRegistrar?.let { optReg ->
                provider.registerOptimizations(optReg)
            }
            KphpLoadedExtension(
                descriptor = provider.descriptor,
                source = "bundled:${provider.descriptor.name}"
            )
        }
}

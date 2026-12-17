package com.nexustools.kphp.abi

import java.io.File
import java.net.URLClassLoader
import java.util.ServiceLoader
import kotlin.coroutines.cancellation.CancellationException

internal actual object KphpPlatformExtensionLoader {
    actual fun discoverProviders(): List<KphpExtensionProvider> {
        val discovered = LinkedHashMap<String, KphpExtensionProvider>()
        for (p in KphpBundledProviderRegistry.all()) {
            KphpExtensionAbiVersion.requireCompatible(p.descriptor.name, p.descriptor.abiVersion)
            discovered[p.descriptor.name.lowercase()] = p
        }
        val loader = KphpExtensionProvider::class.java.classLoader ?: Thread.currentThread().contextClassLoader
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
        val file = File(path)
        if (!file.exists()) {
            throw KphpExtensionLoadException("Extension JAR '$path' does not exist")
        }
        val parentLoader = KphpExtensionProvider::class.java.classLoader
        val urlLoader = URLClassLoader(arrayOf(file.toURI().toURL()), parentLoader)
        try {
            val providers = if (entryClassName != null) {
                val clazz = Class.forName(entryClassName, true, urlLoader)
                if (!KphpExtensionProvider::class.java.isAssignableFrom(clazz)) {
                    throw KphpExtensionLoadException(
                        "Class '$entryClassName' in '$path' does not implement KphpExtensionProvider"
                    )
                }
                val ctor = clazz.getDeclaredConstructor()
                listOf(ctor.newInstance() as KphpExtensionProvider)
            } else {
                ServiceLoader.load(KphpExtensionProvider::class.java, urlLoader).toList()
            }
            if (providers.isEmpty()) {
                throw KphpExtensionLoadException(
                    "No KphpExtensionProvider implementations found in '$path'"
                )
            }
            val target = providers.firstOrNull {
                it.descriptor.name.equals(extensionName, ignoreCase = true)
            } ?: if (entryClassName != null || providers.size == 1) {
                providers.first()
            } else {
                throw KphpExtensionLoadException(
                    "Extension '$extensionName' not found in '$path' (found: ${providers.joinToString { it.descriptor.name }})"
                )
            }
            KphpExtensionAbiVersion.requireCompatible(target.descriptor.name, target.descriptor.abiVersion)
            target.register(registrar)
            registrar.optimizationRegistrar?.let { optReg ->
                target.registerOptimizations(optReg)
            }
            return KphpLoadedExtension(
                descriptor = target.descriptor,
                source = path
            ) {
                urlLoader.close()
            }
        } catch (t: Throwable) {
            try {
                urlLoader.close()
            } catch (closeErr: Throwable) {
                if (closeErr is CancellationException || closeErr is Error) throw closeErr
                t.addSuppressed(closeErr)
            }
            if (t is CancellationException || t is Error || t is KphpExtensionLoadException) throw t
            throw KphpExtensionLoadException("Failed to load JVM extension '$extensionName' from '$path': ${t.message}", t)
        }
    }
}

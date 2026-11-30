package com.nexustools.kphp.extensions

import com.nexustools.kphp.abi.KphpDefaultOptimizationRegistrar
import com.nexustools.kphp.abi.KphpExtensionLoader
import com.nexustools.kphp.abi.KphpExtensionProvider
import com.nexustools.kphp.abi.KphpOptimizationRegistrar
import com.nexustools.kphp.extensions.curl.CurlExtension
import com.nexustools.kphp.extensions.gd.GdExtension
import com.nexustools.kphp.extensions.hash.HashExtension
import com.nexustools.kphp.extensions.json.JsonExtension
import com.nexustools.kphp.extensions.mbstring.MbstringExtension
import com.nexustools.kphp.extensions.mysqli.MysqliExtension
import com.nexustools.kphp.extensions.openssl.OpensslExtension
import com.nexustools.kphp.extensions.pcre.PcreExtension
import com.nexustools.kphp.extensions.pdo.PdoExtension
import com.nexustools.kphp.extensions.session.SessionExtension
import com.nexustools.kphp.extensions.spl.SplExtension
import com.nexustools.kphp.extensions.xml.XmlExtension
import com.nexustools.kphp.runtime.PhpEngine

/**
 * Umbrella registry assembling KPHP's 12 default modular PHP extensions
 * (`curl`, `gd`, `hash`, `json`, `mbstring`, `mysqli`, `openssl`, `pcre`, `pdo`, `session`, `spl`, `xml`).
 */
object KphpDefaultExtensions {
    val DEFAULT_EXTENSION_NAMES: List<String> = listOf(
        "curl",
        "gd",
        "hash",
        "json",
        "mbstring",
        "mysqli",
        "openssl",
        "pcre",
        "pdo",
        "session",
        "spl",
        "xml"
    )

    fun providers(): List<KphpExtensionProvider> = listOf(
        CurlExtension(),
        GdExtension(),
        HashExtension(),
        JsonExtension(),
        MbstringExtension(),
        MysqliExtension(),
        OpensslExtension(),
        PcreExtension(),
        PdoExtension(),
        SessionExtension(),
        SplExtension(),
        XmlExtension()
    )

    fun registerBundled() {
        for (provider in providers()) {
            KphpExtensionLoader.registerBundledProvider(provider)
        }
    }

    fun registerAll(
        engine: PhpEngine,
        exclude: Set<String> = emptySet(),
        only: Set<String>? = null
    ): PhpEngineExtensionRegistrar {
        val excludedLower = exclude.map { it.lowercase() }.toSet()
        val onlyLower = only?.map { it.lowercase() }?.toSet()
        val registrar = PhpEngineExtensionRegistrar(engine)
        for (provider in providers()) {
            val extName = provider.descriptor.name
            if (extName in excludedLower) continue
            if (onlyLower != null && extName !in onlyLower) continue
            provider.register(registrar)
            provider.registerOptimizations(registrar.optimizationRegistrar)
        }
        return registrar
    }

    fun discoverAndRegister(
        engine: PhpEngine,
        exclude: Set<String> = emptySet()
    ): PhpEngineExtensionRegistrar {
        registerBundled()
        val excludedLower = exclude.map { it.lowercase() }.toSet()
        val registrar = PhpEngineExtensionRegistrar(engine)
        val seen = LinkedHashSet<String>()
        for (provider in KphpExtensionLoader.discoverProviders()) {
            val extName = provider.descriptor.name.lowercase()
            if (extName in excludedLower || !seen.add(extName)) continue
            provider.register(registrar)
            provider.registerOptimizations(registrar.optimizationRegistrar)
        }
        return registrar
    }

    fun registerOptimizations(
        registrar: KphpOptimizationRegistrar,
        exclude: Set<String> = emptySet(),
        only: Set<String>? = null
    ) {
        val excludedLower = exclude.map { it.lowercase() }.toSet()
        val onlyLower = only?.map { it.lowercase() }?.toSet()
        for (provider in providers()) {
            val extName = provider.descriptor.name
            if (extName in excludedLower) continue
            if (onlyLower != null && extName !in onlyLower) continue
            provider.registerOptimizations(registrar)
        }
    }

    fun createOptimizationRegistrar(
        exclude: Set<String> = emptySet(),
        only: Set<String>? = null
    ): KphpDefaultOptimizationRegistrar = KphpDefaultOptimizationRegistrar().also {
        registerOptimizations(it, exclude = exclude, only = only)
    }
}

package com.nexustools.kphp.gradle

import org.gradle.api.Action

/**
 * Gradle DSL extension (`kphp { ... }`) configuring PHP transpilation, `composer { ... }` 1:1
 * Kotlin/Java library compilation, GenericUI companion bridge generation, optimization level
 * (`O3` default), Stage 1/Stage 2 static-import linking, standalone no-op dismissal, and native
 * shared library splitting.
 */
open class KphpGradleExtension {
    var sourceDir: String = "src/main/php"
    var entrypoint: String = ""
    var outputDir: String = "build/generated/kphp"
    var packageName: String = "com.nexustools.kphp.generated"
    var moduleName: String = "PhpApp"
    var bundleTarget: String = "jar"
    var wrapperMode: String = "COMPILED_BACKED"
    var optimizationLevel: String = "O3"
    var stage2Linking: Boolean = true
    var enableNoopBypass: Boolean = true
    var treeShakeDeadSymbols: Boolean = true
    var splitNativeSharedLibs: Boolean = true
    var lazyLoadExtensions: Boolean = false
    var bundleJitDynamoIntoCore: Boolean = true
    var genericUiBridge: Boolean = false
    var multiFrontendActive: Boolean = false
    val includedExtensions: MutableSet<String> = KphpNativeSharedLibraryCatalog.DEFAULT_EXTENSIONS.toMutableSet()
    val composerLibraries: MutableList<KphpComposerConfig> = mutableListOf()

    fun composer(action: Action<KphpComposerConfig>) {
        val cfg = KphpComposerConfig()
        action.execute(cfg)
        composerLibraries.add(cfg)
        bundleJitDynamoIntoCore = false
    }

    fun composer(configure: KphpComposerConfig.() -> Unit) {
        val cfg = KphpComposerConfig()
        cfg.configure()
        composerLibraries.add(cfg)
        bundleJitDynamoIntoCore = false
    }

    fun effectiveBundleJitDynamoIntoCore(): Boolean =
        if (genericUiBridge || multiFrontendActive || composerLibraries.isNotEmpty()) {
            false
        } else {
            bundleJitDynamoIntoCore
        }

    fun packagingModeForTarget(targetName: String): KphpPackagingMode =
        KphpNativeSharedLibraryCatalog(
            bundleJitDynamoWithCore = effectiveBundleJitDynamoIntoCore(),
            enabledExtensionNames = includedExtensions.toSet()
        ).classifyPackagingMode(targetName)

    companion object {
        const val EXTENSION_NAME: String = "kphp"
    }
}

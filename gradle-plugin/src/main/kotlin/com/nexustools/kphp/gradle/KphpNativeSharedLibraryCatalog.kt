package com.nexustools.kphp.gradle

import com.nexustools.knode.gradle.KNodeKlibManifestInfo
import com.nexustools.knode.gradle.KNodeNativeSharedLibraryCatalog
import com.nexustools.knode.gradle.KNodeSharedLibraryGroupPlan
import com.nexustools.knode.gradle.KNodeSharedLibraryPlan
import java.io.File
import java.util.Locale

/**
 * Native shared library and target-packaging catalog extending [KNodeNativeSharedLibraryCatalog].
 *
 * - On Desktop Native targets (`mingwX64`, `linuxX64`, `linuxArm64`, `macosX64`, `macosArm64`):
 *   - Core KPHP modules (`parser`, `optimizer`, `runtime`, `extension-abi`, `compiler`,
 *     `extensions`, `sapi`, and optionally bundled `jitdynamo` klibs) are grouped into `kphp`
 *     (`kphp.dll` + `kphp.dll.a` on Windows with NO `lib` prefix, `libkphp.so` on Linux,
 *     `libkphp.dylib` on macOS).
 *   - Each of the 12 default extensions (`com.nexustools.kphp.extensions:<name>`) is classified
 *     into its own separate shared library (`kphp-ext-<name>.dll` / `libkphp-ext-<name>.so` /
 *     `libkphp-ext-<name>.dylib`) with forced `@CName` ABI symbol exports.
 * - On JVM: single runnable JAR ([KphpPackagingMode.JVM_SINGLE_JAR]).
 * - On Android / iOS / Web: single portable package ([KphpPackagingMode.SINGLE_PORTABLE_PACKAGE])
 *   with zero `.so`/`.dll` split.
 */
open class KphpNativeSharedLibraryCatalog(
    private val bundleJitDynamoWithCore: Boolean = true,
    private val enabledExtensionNames: Set<String> = DEFAULT_EXTENSIONS.toSet()
) : KNodeNativeSharedLibraryCatalog() {

    open fun classifyPackagingMode(targetName: String): KphpPackagingMode {
        val norm = targetName.trim().lowercase(Locale.ROOT)
        return when {
            isNativeDesktopKonanTarget(norm) -> KphpPackagingMode.DESKTOP_SPLIT_SHARED_LIBS
            norm == "jvm" || norm.startsWith("jvm") -> KphpPackagingMode.JVM_SINGLE_JAR
            else -> KphpPackagingMode.SINGLE_PORTABLE_PACKAGE
        }
    }

    override fun classifyKlibGroup(
        manifest: KNodeKlibManifestInfo,
        konanTarget: String
    ): KNodeSharedLibraryGroupPlan? {
        if (!isNativeDesktopKonanTarget(konanTarget)) {
            return null
        }

        val lowerUnique = manifest.uniqueName.trim().lowercase(Locale.ROOT)
        val lowerShort = manifest.libraryShortName.trim().lowercase(Locale.ROOT)

        if (isKphpCoreKlib(lowerUnique, lowerShort)) {
            return KNodeSharedLibraryGroupPlan(
                stem = KPHP_CORE_STEM,
                tierOrder = TIER_KPHP_CORE,
                isCoreRuntime = true
            )
        }

        val extStem = resolveKphpExtensionStem(lowerUnique, lowerShort)
        if (extStem != null) {
            return KNodeSharedLibraryGroupPlan(
                stem = extStem,
                tierOrder = TIER_KPHP_EXT,
                isExtension = true
            )
        }

        return super.classifyKlibGroup(manifest, konanTarget)
    }

    override fun forcedExportSymbolsForGroup(plan: KNodeSharedLibraryPlan): List<String> {
        if (plan.stem == KPHP_CORE_STEM) {
            return listOf("kphp_abi_get_version", "kphp_engine_create")
        }
        if (plan.isExtension && plan.stem.startsWith(KPHP_EXT_PREFIX)) {
            val extSuffix = plan.stem.removePrefix(KPHP_EXT_PREFIX).replace('-', '_')
            return listOf(
                "kphp_ext_${extSuffix}_init",
                "kphp_ext_${extSuffix}_shutdown",
                "kphp_ext_${extSuffix}_describe"
            )
        }
        return super.forcedExportSymbolsForGroup(plan)
    }

    open fun buildCanonicalKphpManifestSet(
        konanTarget: String,
        includedExtensions: Set<String> = enabledExtensionNames,
        includeSapi: Boolean = true,
        includeJitDynamo: Boolean = bundleJitDynamoWithCore,
        includeKNodeCore: Boolean = true
    ): List<KNodeKlibManifestInfo> {
        val result = mutableListOf<KNodeKlibManifestInfo>()
        if (includeKNodeCore) {
            result.addAll(
                buildCanonicalManifestSet(
                    konanTarget = konanTarget,
                    includeDesktop = true,
                    includeAllModules = false,
                    includedExtensions = emptySet(),
                    includeJest = false
                )
            )
        }

        val coreBaseDeps = if (includeKNodeCore) listOf("com.nexustools.knode:common", "com.nexustools.knode:system") else emptyList()

        if (includeJitDynamo) {
            result.add(KNodeKlibManifestInfo(File("jitdynamo-ir.klib"), "com.nexustools.jitdynamo:ir", depends = coreBaseDeps))
            result.add(KNodeKlibManifestInfo(File("jitdynamo-runtime-spi.klib"), "com.nexustools.jitdynamo:runtime-spi", depends = listOf("com.nexustools.jitdynamo:ir")))
            result.add(KNodeKlibManifestInfo(File("jitdynamo-interpreter.klib"), "com.nexustools.jitdynamo:interpreter", depends = listOf("com.nexustools.jitdynamo:runtime-spi")))
            result.add(KNodeKlibManifestInfo(File("jitdynamo-native.klib"), "com.nexustools.jitdynamo:native", depends = listOf("com.nexustools.jitdynamo:runtime-spi")))
            result.add(KNodeKlibManifestInfo(File("jitdynamo-aot-java.klib"), "com.nexustools.jitdynamo:aot-java", depends = listOf("com.nexustools.jitdynamo:ir")))
            result.add(KNodeKlibManifestInfo(File("jitdynamo-aot-kotlin.klib"), "com.nexustools.jitdynamo:aot-kotlin", depends = listOf("com.nexustools.jitdynamo:ir")))
            result.add(KNodeKlibManifestInfo(File("jitdynamo-classwrapper.klib"), "com.nexustools.jitdynamo:classwrapper", depends = listOf("com.nexustools.jitdynamo:aot-java", "com.nexustools.jitdynamo:aot-kotlin")))
        }

        result.add(KNodeKlibManifestInfo(File("kphp-parser.klib"), "com.nexustools.kphp:parser", depends = coreBaseDeps))
        result.add(KNodeKlibManifestInfo(File("kphp-optimizer.klib"), "com.nexustools.kphp:optimizer", depends = listOf("com.nexustools.kphp:parser")))
        result.add(KNodeKlibManifestInfo(File("kphp-runtime.klib"), "com.nexustools.kphp:runtime", depends = listOf("com.nexustools.kphp:optimizer") + coreBaseDeps))
        result.add(KNodeKlibManifestInfo(File("kphp-extension-abi.klib"), "com.nexustools.kphp:extension-abi", depends = listOf("com.nexustools.kphp:optimizer") + coreBaseDeps))
        val compilerDeps = buildList {
            add("com.nexustools.kphp:parser")
            add("com.nexustools.kphp:optimizer")
            add("com.nexustools.kphp:runtime")
            add("com.nexustools.kphp:extension-abi")
            if (includeJitDynamo) {
                add("com.nexustools.jitdynamo:native")
                add("com.nexustools.jitdynamo:interpreter")
                add("com.nexustools.jitdynamo:classwrapper")
            }
        }
        result.add(KNodeKlibManifestInfo(File("kphp-compiler.klib"), "com.nexustools.kphp:compiler", depends = compilerDeps))
        result.add(KNodeKlibManifestInfo(File("kphp-extensions.klib"), "com.nexustools.kphp:extensions", depends = listOf("com.nexustools.kphp:runtime", "com.nexustools.kphp:extension-abi")))

        for (extName in DEFAULT_EXTENSIONS) {
            if (extName in includedExtensions) {
                result.add(
                    KNodeKlibManifestInfo(
                        klibFile = File("kphp-ext-$extName.klib"),
                        uniqueName = "com.nexustools.kphp.extensions:$extName",
                        depends = listOf("com.nexustools.kphp:extension-abi", "com.nexustools.kphp:runtime")
                    )
                )
            }
        }

        if (includeSapi) {
            result.add(
                KNodeKlibManifestInfo(
                    klibFile = File("kphp-sapi.klib"),
                    uniqueName = "com.nexustools.kphp:sapi",
                    depends = listOf("com.nexustools.kphp:compiler", "com.nexustools.kphp:extensions")
                )
            )
        }
        return result
    }

    private fun isKphpCoreKlib(lowerUnique: String, lowerShort: String): Boolean {
        if (lowerUnique in KPHP_CORE_UNIQUE_NAMES || lowerShort in KPHP_CORE_SHORT_NAMES) {
            return true
        }
        if (bundleJitDynamoWithCore && (lowerUnique in JITDYNAMO_UNIQUE_NAMES || lowerShort.startsWith("jitdynamo"))) {
            return true
        }
        return false
    }

    private fun resolveKphpExtensionStem(lowerUnique: String, lowerShort: String): String? {
        if (lowerUnique.startsWith("com.nexustools.kphp.extensions:")) {
            val name = lowerUnique.substringAfter(':').trim()
            if (name.isNotEmpty() && (enabledExtensionNames.isEmpty() || name in enabledExtensionNames)) {
                return "$KPHP_EXT_PREFIX$name"
            }
        }
        val aliasName = when {
            lowerUnique.startsWith("kphp.extensions:") -> lowerUnique.substringAfter(':').trim()
            lowerShort.startsWith("kphp-ext-") -> lowerShort.removePrefix("kphp-ext-").trim()
            else -> null
        }
        if (!aliasName.isNullOrEmpty() && (enabledExtensionNames.isEmpty() || aliasName in enabledExtensionNames)) {
            return "$KPHP_EXT_PREFIX$aliasName"
        }
        return null
    }

    companion object {
        const val KPHP_CORE_STEM: String = "kphp"
        const val KPHP_EXT_PREFIX: String = "kphp-ext-"
        const val TIER_KPHP_CORE: Int = 35
        const val TIER_KPHP_EXT: Int = 40

        val DEFAULT_EXTENSIONS: List<String> = listOf(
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

        private val KPHP_CORE_UNIQUE_NAMES: Set<String> = setOf(
            "com.nexustools.kphp:parser",
            "com.nexustools.kphp:optimizer",
            "com.nexustools.kphp:runtime",
            "com.nexustools.kphp:extension-abi",
            "com.nexustools.kphp:compiler",
            "com.nexustools.kphp:extensions",
            "com.nexustools.kphp:sapi",
            "kphp:parser",
            "kphp:optimizer",
            "kphp:runtime",
            "kphp:extension-abi",
            "kphp:compiler",
            "kphp:extensions",
            "kphp:sapi"
        )

        private val KPHP_CORE_SHORT_NAMES: Set<String> = setOf(
            "kphp-parser",
            "kphp-optimizer",
            "kphp-runtime",
            "kphp-extension-abi",
            "kphp-compiler",
            "kphp-extensions",
            "kphp-sapi"
        )

        private val JITDYNAMO_UNIQUE_NAMES: Set<String> = setOf(
            "com.nexustools.jitdynamo:ir",
            "com.nexustools.jitdynamo:runtime-spi",
            "com.nexustools.jitdynamo:interpreter",
            "com.nexustools.jitdynamo:native",
            "com.nexustools.jitdynamo:aot-java",
            "com.nexustools.jitdynamo:aot-kotlin",
            "com.nexustools.jitdynamo:classwrapper"
        )
    }
}

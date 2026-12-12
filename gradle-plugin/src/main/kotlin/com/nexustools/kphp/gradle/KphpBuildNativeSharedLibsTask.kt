package com.nexustools.kphp.gradle

import com.nexustools.knode.gradle.KNodeBuildNativeSharedLibsTask
import com.nexustools.knode.gradle.KNodeNativeSharedLibraryCatalog
import org.gradle.api.provider.Property
import org.gradle.api.provider.SetProperty
import org.gradle.api.tasks.Input
import org.gradle.work.DisableCachingByDefault

/**
 * Gradle task compiling KPHP core (`kphp.dll` / `libkphp.so` / `libkphp.dylib`) and each of the
 * 12 PHP extensions (`kphp-ext-<name>.dll` / `libkphp-ext-<name>.so` / `libkphp-ext-<name>.dylib`)
 * alongside KNode modular shared libraries via Stage A `dynamic_cache` and Stage B shared linking.
 */
@DisableCachingByDefault(
    because = "Reuses cross-project content-addressed dynamic_cache artifacts under Gradle user home"
)
abstract class KphpBuildNativeSharedLibsTask : KNodeBuildNativeSharedLibsTask() {
    @get:Input
    abstract val includedKphpExtensions: SetProperty<String>

    @get:Input
    abstract val bundleJitDynamoIntoCore: Property<Boolean>

    init {
        includedKphpExtensions.convention(KphpNativeSharedLibraryCatalog.DEFAULT_EXTENSIONS.toSet())
        bundleJitDynamoIntoCore.convention(true)
    }

    override fun createCatalog(): KNodeNativeSharedLibraryCatalog = KphpNativeSharedLibraryCatalog(
        bundleJitDynamoWithCore = bundleJitDynamoIntoCore.get(),
        enabledExtensionNames = includedKphpExtensions.get()
    )

    companion object {
        private val KPHP_SHARED_LIB_REGEX = Regex(
            "^(lib)?(klib|kphp|knode)([.-][^.]*)?\\.(dylib|so|dll)$",
            RegexOption.IGNORE_CASE
        )

        fun isManagedKphpSharedLibraryFileName(name: String): Boolean =
            KPHP_SHARED_LIB_REGEX.matches(name)
    }
}

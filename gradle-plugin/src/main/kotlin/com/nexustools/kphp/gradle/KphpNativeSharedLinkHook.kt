package com.nexustools.kphp.gradle

import com.nexustools.knode.gradle.KNodeBuildNativeSharedLibsTask
import com.nexustools.knode.gradle.KNodeKonanCompilerShim
import com.nexustools.knode.gradle.KNodeNativeSharedLibraryCatalog
import com.nexustools.knode.gradle.KNodeSymlinkPreservingCopy
import org.gradle.api.Action
import org.gradle.api.Project
import org.gradle.api.Task
import org.gradle.api.file.Directory
import org.gradle.api.file.RegularFile
import org.gradle.api.provider.Provider
import org.gradle.api.tasks.Input
import org.gradle.api.tasks.InputFile
import org.gradle.api.tasks.InputFiles
import org.gradle.api.tasks.PathSensitive
import org.gradle.api.tasks.PathSensitivity
import org.gradle.process.CommandLineArgumentProvider
import org.jetbrains.kotlin.gradle.dsl.KotlinMultiplatformExtension
import org.jetbrains.kotlin.gradle.plugin.mpp.DisableCacheInKotlinVersion
import org.jetbrains.kotlin.gradle.plugin.mpp.KotlinNativeCacheApi
import org.jetbrains.kotlin.gradle.plugin.mpp.KotlinNativeTarget
import org.jetbrains.kotlin.gradle.tasks.KotlinNativeLink
import org.jetbrains.kotlin.gradle.utils.NativeCompilerDownloader
import java.io.File
import java.nio.charset.StandardCharsets
import java.nio.file.Files
import java.nio.file.LinkOption
import java.security.MessageDigest
import java.util.Locale

/**
 * Hooks Desktop Kotlin/Native `EXECUTABLE` and `TEST` [KotlinNativeLink] tasks to build modular
 * `kphp` and `kphp-ext-*` shared libraries via [KphpBuildNativeSharedLibsTask], inject
 * `-Xcached-library` flags for Stage A dynamic caches via [CommandLineArgumentProvider], and
 * stage `.dll`/`.so`/`.dylib` (without `.dll.a` import libraries) beside the output binary.
 *
 * Non-desktop targets (`android`, `ios*`, `js`, `wasmJs`, `jvm`) are explicitly untouched so they
 * remain single portable packages/JARs.
 */
class KphpNativeSharedLinkHook {
    internal class NativeSharedLinkArgumentProvider(
        @get:InputFiles
        @get:PathSensitive(PathSensitivity.RELATIVE)
        val sharedLibsDir: Provider<Directory>,
        @get:InputFile
        @get:PathSensitive(PathSensitivity.RELATIVE)
        val manifestFile: Provider<RegularFile>,
        @get:Input
        val targetName: String,
        @get:Input
        val isOptimized: Boolean
    ) : CommandLineArgumentProvider {
        override fun asArguments(): Iterable<String> {
            val out = mutableListOf<String>()
            val manifest = manifestFile.get().asFile
            if (manifest.isFile) {
                manifest.readLines(StandardCharsets.UTF_8)
                    .map { it.trim() }
                    .filter { it.isNotEmpty() }
                    .forEach { line ->
                        val tabParts = line.split('\t', limit = 2)
                        if (tabParts.size == 2) {
                            if (tabParts[0] == KNodeBuildNativeSharedLibsTask.EXTRA_LINK_LIB_MARKER) {
                                out.add("-linker-option")
                                out.add(tabParts[1])
                            } else {
                                out.add("-Xcached-library=${tabParts[0]},${tabParts[1]}")
                            }
                        } else if (line.contains('=')) {
                            out.add("-Xcached-library=$line")
                        }
                    }
            }

            val shim = KNodeKonanCompilerShim()
            val hostKonan = KNodeKonanCompilerShim.hostKonanTargetName()
            out.add(
                "-Xoverride-konan-properties=${shim.buildKonanOverrideArg(hostKonan, targetName, includeLinuxLinkerOverride = true)}"
            )
            if (KNodeNativeSharedLibraryCatalog.isWindowsKonanTarget(targetName)) {
                out.add("-linker-option")
                out.add("-Wl,--allow-multiple-definition")
                out.add("-linker-option")
                out.add("-Wl,--gc-sections")
                for (winLib in KNodeBuildNativeSharedLibsTask.WINDOWS_SYSTEM_LIBS) {
                    out.add("-linker-option")
                    out.add("-l$winLib")
                }
            }
            if (isOptimized) {
                out.add("-Xbinary=enableReleaseBinaryCache=true")
            }
            return out
        }
    }

    @OptIn(KotlinNativeCacheApi::class)
    fun configureProject(project: Project, extension: KphpGradleExtension) {
        if (!extension.splitNativeSharedLibs) return
        val projectExtras = project.extensions.extraProperties
        if (projectExtras.has(EXTRA_LINKING_REGISTERED)) return
        projectExtras.set(EXTRA_LINKING_REGISTERED, true)

        val kmp = project.extensions.findByType(KotlinMultiplatformExtension::class.java) ?: return
        val gradleUserHomePathValue = project.gradle.gradleUserHomeDir.absolutePath
        val buildDirProp = project.layout.buildDirectory
        val providers = project.providers

        val konanHomeDefault = project.provider { NativeCompilerDownloader(project).compilerDirectory.absolutePath }
        val konanDataDirDefault = System.getenv("KONAN_DATA_DIR")?.takeIf { it.isNotBlank() }
            ?: File(System.getProperty("user.home"), ".konan").absolutePath
        val resolvedKonanHomeProvider = providers.gradleProperty("kotlin.native.home")
            .orElse(konanHomeDefault)
        val resolvedKonanDataDirProvider = providers.gradleProperty("konan.data.dir")
            .orElse(konanDataDirDefault)

        kmp.targets.withType(KotlinNativeTarget::class.java).configureEach {
            val nativeTarget = this
            val targetName = nativeTarget.konanTarget.name
            if (!KNodeNativeSharedLibraryCatalog.isNativeDesktopKonanTarget(targetName)) {
                return@configureEach
            }

            nativeTarget.binaries.configureEach {
                val binary = this
                val kindName = binary.outputKind.name
                if (kindName != "EXECUTABLE" && kindName != "TEST") {
                    return@configureEach
                }

                binary.disableNativeCache(
                    DisableCacheInKotlinVersion.`2_5_0`,
                    "KPHP links kphp and 12 kphp-ext-* klibs as desktop native shared libraries",
                    null
                )

                val linkTaskName = binary.linkTaskName
                val linkTaskProvider = binary.linkTaskProvider
                val capLinkTaskName = linkTaskName.replaceFirstChar { it.uppercaseChar() }
                val sharedTaskName = "buildKphpSharedLibsFor$capLinkTaskName"

                val sharedLibsTask = project.tasks.register(sharedTaskName, KphpBuildNativeSharedLibsTask::class.java) {
                    group = KphpGradlePlugin.TASK_GROUP
                    description = "Builds kphp and kphp-ext-* shared libraries for $linkTaskName."
                    inputKlibs.from(binary.compilation.compileDependencyFiles)
                    konanTarget.set(targetName)
                    lazyLoadModules.set(extension.lazyLoadExtensions)
                    optimized.set(providers.provider { binary.optimized })
                    debuggable.set(providers.provider { binary.debuggable })
                    includedModuleStems.set(emptySet())
                    includedKphpExtensions.set(providers.provider { extension.includedExtensions.toSet() })
                    bundleJitDynamoIntoCore.set(extension.bundleJitDynamoIntoCore)
                    konanHomePath.set(resolvedKonanHomeProvider)
                    konanDataDirPath.set(resolvedKonanDataDirProvider)
                    gradleUserHomePath.set(gradleUserHomePathValue)
                    stagingDirectories.set(emptyList())
                    val shortKey = sha256Hex(linkTaskName.toByteArray(StandardCharsets.UTF_8)).take(8)
                    outputSharedLibsDir.set(buildDirProp.dir("kphp-sh/$shortKey/l"))
                    facadeCacheRootDir.set(buildDirProp.dir("kphp-sh/$shortKey/f"))
                    cachedLibrariesManifestFile.set(buildDirProp.file("kphp-sh/$shortKey/m.txt"))
                }

                val sharedLibsDirProvider = sharedLibsTask.flatMap { it.outputSharedLibsDir }
                val manifestFileProvider = sharedLibsTask.flatMap { it.cachedLibrariesManifestFile }

                linkTaskProvider.configure {
                    val linkTask = this
                    val taskExtras = linkTask.extensions.extraProperties
                    if (taskExtras.has(EXTRA_TASK_CONFIGURED)) return@configure
                    taskExtras.set(EXTRA_TASK_CONFIGURED, true)

                    linkTask.dependsOn(sharedLibsTask)
                    linkTask.inputs.files(sharedLibsDirProvider)
                    linkTask.inputs.file(manifestFileProvider)

                    val isOptimized = linkTask.optimized
                    val argProvider = NativeSharedLinkArgumentProvider(
                        sharedLibsDir = sharedLibsDirProvider,
                        manifestFile = manifestFileProvider,
                        targetName = targetName,
                        isOptimized = isOptimized
                    )
                    linkTask.toolOptions.freeCompilerArgs.addAll(
                        providers.provider { argProvider.asArguments().toList() }
                    )

                    val outFileProvider = linkTask.outputFile
                    val destDirProvider = linkTask.destinationDirectory
                    linkTask.doLast(
                        Action<Task> {
                            stageSharedLibraries(
                                targetName = targetName,
                                sharedLibsDir = sharedLibsDirProvider.get().asFile,
                                outFile = outFileProvider.get(),
                                destDir = destDirProvider.get().asFile
                            )
                        }
                    )
                }
            }
        }
    }

    private fun stageSharedLibraries(
        targetName: String,
        sharedLibsDir: File,
        outFile: File,
        destDir: File
    ) {
        destDir.mkdirs()
        val isMac = KNodeNativeSharedLibraryCatalog.isMacOsKonanTarget(targetName)
        val isWin = KNodeNativeSharedLibraryCatalog.isWindowsKonanTarget(targetName)

        sharedLibsDir.listFiles()
            ?.filter {
                val p = it.toPath()
                (Files.isSymbolicLink(p) || Files.isRegularFile(p, LinkOption.NOFOLLOW_LINKS)) &&
                    !it.name.lowercase(Locale.ROOT).endsWith(".dll.a") &&
                    KphpBuildNativeSharedLibsTask.isManagedKphpSharedLibraryFileName(it.name)
            }
            ?.forEach { src ->
                val dst = File(destDir, src.name)
                KNodeSymlinkPreservingCopy.copyEntryPreservingSymlinks(
                    src = src,
                    dst = dst,
                    sourceRoot = sharedLibsDir,
                    setExecutableOnBinaries = !isWin
                )
                if (isMac && !Files.isSymbolicLink(dst.toPath())) {
                    KNodeBuildNativeSharedLibsTask.signMacBinary(dst)
                }
            }

        if (isMac && outFile.isFile) {
            KNodeBuildNativeSharedLibsTask.signMacBinary(outFile)
        }
    }

    private fun sha256Hex(bytes: ByteArray): String =
        MessageDigest.getInstance("SHA-256").digest(bytes).joinToString("") { "%02x".format(it) }

    companion object {
        private const val EXTRA_LINKING_REGISTERED = "kphpNativeSharedLinkingRegistered"
        private const val EXTRA_TASK_CONFIGURED = "kphpNativeSharedTaskConfigured"
    }
}

package com.nexustools.kphp.gradle

import com.nexustools.knode.gradle.KNodeBuildNativeSharedLibsTask
import com.nexustools.knode.gradle.KNodeKonanCompilerShim
import com.nexustools.knode.gradle.KNodeNativeSharedLibraryCatalog
import com.nexustools.knode.gradle.KNodeSymlinkPreservingCopy
import org.gradle.api.Action
import org.gradle.api.Project
import org.gradle.api.Task
import org.gradle.api.provider.Provider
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
 * `-Xcached-library` flags for Stage A dynamic caches, and stage `.dll`/`.so`/`.dylib` (without
 * `.dll.a` import libraries) beside the output binary.
 *
 * Non-desktop targets (`android`, `ios*`, `js`, `wasmJs`, `jvm`) are explicitly untouched so they
 * remain single portable packages/JARs.
 */
class KphpNativeSharedLinkHook {
    @OptIn(KotlinNativeCacheApi::class)
    fun configureProject(project: Project, extension: KphpGradleExtension) {
        if (!extension.splitNativeSharedLibs) return
        val projectExtras = project.extensions.extraProperties
        if (projectExtras.has(EXTRA_LINKING_REGISTERED)) return
        projectExtras.set(EXTRA_LINKING_REGISTERED, true)

        val kmp = project.extensions.findByType(KotlinMultiplatformExtension::class.java) ?: return
        val gradleUserHomePathValue = project.gradle.gradleUserHomeDir.absolutePath
        val buildDirProp = project.layout.buildDirectory

        val konanHomeDefault = NativeCompilerDownloader(project).compilerDirectory.absolutePath
        val konanDataDirDefault = System.getenv("KONAN_DATA_DIR")?.takeIf { it.isNotBlank() }
            ?: File(System.getProperty("user.home"), ".konan").absolutePath
        val resolvedKonanHomeProvider = project.providers.gradleProperty("kotlin.native.home")
            .orElse(konanHomeDefault)
        val resolvedKonanDataDirProvider = project.providers.gradleProperty("konan.data.dir")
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
                    optimized.set(project.provider { binary.optimized })
                    debuggable.set(project.provider { binary.debuggable })
                    includedModuleStems.set(emptySet())
                    includedKphpExtensions.set(project.provider { extension.includedExtensions.toSet() })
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

                    val konanHomeProvider = readKonanHomeProvider(linkTask, resolvedKonanHomeProvider)
                    val konanDataDirProvider = readKonanDataDirProvider(linkTask, resolvedKonanDataDirProvider)

                    linkTask.dependsOn(sharedLibsTask)
                    linkTask.inputs.files(sharedLibsDirProvider)
                    linkTask.inputs.file(manifestFileProvider)

                    val isOptimized = linkTask.optimized
                    val outFileProvider = linkTask.outputFile
                    val destDirProvider = linkTask.destinationDirectory

                    linkTask.setActions(emptyList())
                    linkTask.doLast(
                        Action<Task> {
                            executeDynamicSharedLink(
                                linkTask = this as KotlinNativeLink,
                                targetName = targetName,
                                isOptimized = isOptimized,
                                konanHomeDir = File(konanHomeProvider.get()),
                                konanDataDir = konanDataDirProvider.orNull?.takeIf { it.isNotBlank() }?.let { File(it) },
                                gradleUserHomePathValue = gradleUserHomePathValue,
                                sharedLibsDir = sharedLibsDirProvider.get().asFile,
                                manifestFile = manifestFileProvider.get().asFile,
                                outFile = outFileProvider.get(),
                                destDir = destDirProvider.get().asFile
                            )
                        }
                    )
                }
            }
        }
    }

    private fun executeDynamicSharedLink(
        linkTask: KotlinNativeLink,
        targetName: String,
        isOptimized: Boolean,
        konanHomeDir: File,
        konanDataDir: File?,
        gradleUserHomePathValue: String,
        sharedLibsDir: File,
        manifestFile: File,
        outFile: File,
        destDir: File
    ) {
        val baseArgs = buildBaseCompilerArgs(linkTask)
        val filteredArgs = mutableListOf<String>()
        var skipNext = false
        for (arg in baseArgs) {
            if (skipNext) {
                skipNext = false
                continue
            }
            when {
                arg == "-Xcached-library" ||
                    arg == "-Xcache-directory" ||
                    arg == "-Xauto-cache-from" ||
                    arg == "-Xoverride-konan-properties" -> skipNext = true
                arg.startsWith("-Xcached-library=") ||
                    arg.startsWith("-Xcache-directory=") ||
                    arg.startsWith("-Xauto-cache-from=") ||
                    arg.startsWith("-Xoverride-konan-properties=") ||
                    arg == "-Xmake-per-file-cache" -> Unit
                else -> filteredArgs.add(arg)
            }
        }

        if (manifestFile.isFile) {
            manifestFile.readLines(Charsets.UTF_8)
                .map { it.trim() }
                .filter { it.isNotEmpty() }
                .forEach { line ->
                    val parts = line.split('\t', limit = 2)
                    if (parts.size == 2) {
                        filteredArgs.add("-Xcached-library=${parts[0]},${parts[1]}")
                    }
                }
        }

        val shim = KNodeKonanCompilerShim()
        val hostKonan = KNodeKonanCompilerShim.hostKonanTargetName()
        filteredArgs.add(
            "-Xoverride-konan-properties=${shim.buildKonanOverrideArg(hostKonan, targetName, includeLinuxLinkerOverride = true)}"
        )
        if (KNodeNativeSharedLibraryCatalog.isWindowsKonanTarget(targetName)) {
            filteredArgs.add("-linker-option")
            filteredArgs.add("-Wl,--allow-multiple-definition")
            filteredArgs.add("-linker-option")
            filteredArgs.add("-Wl,--gc-sections")
            for (winLib in KNodeBuildNativeSharedLibsTask.WINDOWS_SYSTEM_LIBS) {
                filteredArgs.add("-linker-option")
                filteredArgs.add("-l$winLib")
            }
        }
        if (isOptimized) {
            filteredArgs.add("-Xbinary=enableReleaseBinaryCache=true")
        }

        outFile.parentFile?.mkdirs()
        destDir.mkdirs()
        if (outFile.exists()) outFile.delete()

        val shimDir = File(gradleUserHomePathValue, "caches/kphp-native-shared/shims/${konanHomeDir.name}")
        val shimJar = shim.ensureShimJar(konanHomeDir, shimDir)
        shim.runKonanc(
            konanHomeDir = konanHomeDir,
            shimJar = shimJar,
            konanDataDir = konanDataDir,
            args = filteredArgs
        )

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

    @Suppress("UNCHECKED_CAST")
    private fun buildBaseCompilerArgs(linkTask: KotlinNativeLink): List<String> {
        val ctxClass = Class.forName(
            "org.jetbrains.kotlin.gradle.plugin.KotlinCompilerArgumentsProducer\$CreateCompilerArgumentsContext"
        )
        val companionObj = ctxClass.getField("Companion").get(null)
        val defaultCtx = companionObj.javaClass.getMethod("getDefault").invoke(companionObj)
        val argsObj = linkTask.javaClass.getMethod("createCompilerArguments", ctxClass).invoke(linkTask, defaultCtx)
        val commonToolArgsClass = Class.forName("org.jetbrains.kotlin.cli.common.arguments.CommonToolArguments")
        val argUtilsClass = Class.forName("org.jetbrains.kotlin.compilerRunner.ArgumentUtils")
        return argUtilsClass.getMethod("convertArgumentsToStringList", commonToolArgsClass)
            .invoke(null, argsObj) as List<String>
    }

    @Suppress("UNCHECKED_CAST")
    private fun readKonanHomeProvider(linkTask: KotlinNativeLink, fallback: Provider<String>): Provider<String> {
        val legacyMethod = linkTask.javaClass.methods.firstOrNull {
            it.name == "getKonanHome" && it.parameterCount == 0
        }
        if (legacyMethod != null) {
            return (legacyMethod.invoke(linkTask) as Provider<String>).orElse(fallback)
        }
        val npMethod = linkTask.javaClass.methods.firstOrNull {
            it.parameterCount == 0 && (it.name == "getKotlinNativeProvider" || it.name.startsWith("getKotlinNativeProvider\$"))
        }
        val npProvider = npMethod?.invoke(linkTask) as? Provider<*>
        return if (npProvider != null) {
            npProvider.flatMap { np ->
                val bundleMethod = np.javaClass.methods.firstOrNull {
                    it.parameterCount == 0 && (it.name == "getBundleDirectory" || it.name.startsWith("getBundleDirectory\$"))
                }
                (bundleMethod?.invoke(np) as? Provider<String>) ?: fallback
            }.orElse(fallback)
        } else {
            fallback
        }
    }

    @Suppress("UNCHECKED_CAST")
    private fun readKonanDataDirProvider(linkTask: KotlinNativeLink, fallback: Provider<String>): Provider<String> {
        val legacyMethod = linkTask.javaClass.methods.firstOrNull {
            it.name == "getKonanDataDir" && it.parameterCount == 0
        }
        if (legacyMethod != null) {
            val raw = legacyMethod.invoke(linkTask) as Provider<*>
            return raw.map { it.toString() }.orElse(fallback)
        }
        val npMethod = linkTask.javaClass.methods.firstOrNull {
            it.parameterCount == 0 && (it.name == "getKotlinNativeProvider" || it.name.startsWith("getKotlinNativeProvider\$"))
        }
        val npProvider = npMethod?.invoke(linkTask) as? Provider<*>
        return if (npProvider != null) {
            npProvider.flatMap { np ->
                val ddMethod = np.javaClass.methods.firstOrNull {
                    it.name == "getKonanDataDir" && it.parameterCount == 0
                }
                (ddMethod?.invoke(np) as? Provider<*>)?.map { it.toString() } ?: fallback
            }.orElse(fallback)
        } else {
            fallback
        }
    }

    private fun sha256Hex(bytes: ByteArray): String =
        MessageDigest.getInstance("SHA-256").digest(bytes).joinToString("") { "%02x".format(it) }

    companion object {
        private const val EXTRA_LINKING_REGISTERED = "kphpNativeSharedLinkingRegistered"
        private const val EXTRA_TASK_CONFIGURED = "kphpNativeSharedTaskConfigured"
    }
}

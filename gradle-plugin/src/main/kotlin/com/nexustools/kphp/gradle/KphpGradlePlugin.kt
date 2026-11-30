package com.nexustools.kphp.gradle

import com.nexustools.jitdynamo.ir.opt.DynamoOptimizationLevel
import com.nexustools.jitdynamo.wrapper.DynamoWrapperMode
import org.gradle.api.Plugin
import org.gradle.api.Project
import java.io.File
import java.util.Locale

/**
 * Gradle plugin (`com.nexustools.kphp`) wiring PHP Stage 1/Stage 2 transpilation ([KphpTranspileTask]),
 * Composer PSR-4 1:1 library compilation (`composer { ... }`), GenericUI `Pair<String, Any>` companion
 * bridge emission, desktop native split shared libraries (`kphp.dll`/`libkphp.so`/`libkphp.dylib` +
 * `kphp-ext-*.dll` libraries via [KphpNativeSharedLinkHook]), single JAR packaging on JVM, and
 * single portable packaging on Android/iOS/Web targets.
 */
class KphpGradlePlugin : Plugin<Project> {
    override fun apply(project: Project) {
        val extension = project.extensions.create(
            KphpGradleExtension.EXTENSION_NAME,
            KphpGradleExtension::class.java
        )

        val transpileTask = project.tasks.register(TASK_TRANSPILE_PHP, KphpTranspileTask::class.java) {
            group = TASK_GROUP
            description = "Compiles PHP sources via KphpCompiler Stage 1/2 into JAR, native bundle, or Kotlin/Java wrappers."
            packageName.set(project.provider { extension.packageName })
            moduleName.set(project.provider { extension.moduleName })
            bundleTarget.set(project.provider { extension.bundleTarget })
            wrapperMode.set(project.provider { extension.wrapperMode })
            optimizationLevel.set(project.provider { extension.optimizationLevel })
            genericUiBridge.set(project.provider { extension.genericUiBridge })
            stage2Linking.set(project.provider { extension.stage2Linking })
            enableNoopBypass.set(project.provider { extension.enableNoopBypass })
            treeShakeDeadSymbols.set(project.provider { extension.treeShakeDeadSymbols })
            entrypointPath.set(project.provider { extension.entrypoint })
            outputDirectory.set(project.layout.buildDirectory.dir(extension.outputDir.removePrefix("build/")))
            val srcDir = File(project.projectDir, extension.sourceDir)
            if (srcDir.isDirectory) {
                sourceDirectory.set(srcDir)
            }
        }

        project.afterEvaluate {
            if (extension.genericUiBridge || extension.multiFrontendActive || extension.composerLibraries.isNotEmpty()) {
                extension.bundleJitDynamoIntoCore = false
            }
            val srcDir = File(project.projectDir, extension.sourceDir)
            if (srcDir.isDirectory) {
                transpileTask.configure {
                    sourceDirectory.set(srcDir)
                }
            }
            if (extension.composerLibraries.isNotEmpty()) {
                val composerTask = project.tasks.register(TASK_TRANSPILE_COMPOSER) {
                    group = TASK_GROUP
                    description = "Compiles configured Composer PSR-4 libraries into 1:1 Kotlin/Java packages and GenericUI bridges."
                    doLast {
                        for (cfg in extension.composerLibraries) {
                            val root = File(cfg.rootDir).let { f -> if (f.isAbsolute) f else File(project.projectDir, cfg.rootDir) }
                            val out = File(cfg.outputDir).let { f -> if (f.isAbsolute) f else File(project.projectDir, cfg.outputDir) }
                            val opt = when (cfg.optimizationLevel.trim().uppercase(Locale.ROOT)) {
                                "O0", "NONE" -> DynamoOptimizationLevel.O0
                                "O1" -> DynamoOptimizationLevel.O1
                                "O2" -> DynamoOptimizationLevel.O2
                                else -> DynamoOptimizationLevel.O3
                            }
                            val wMode = when (cfg.wrapperMode.trim().uppercase(Locale.ROOT)) {
                                "STANDALONE_AOT", "STANDALONE" -> DynamoWrapperMode.STANDALONE_AOT
                                else -> DynamoWrapperMode.COMPILED_BACKED
                            }
                            KphpComposerFrontendProvider(opt).emitWrappersAndBridge(
                                rootDir = root,
                                basePackage = cfg.basePackage,
                                mode = wMode,
                                emitGenericUiBridge = cfg.genericUiBridge || extension.genericUiBridge,
                                emitJavaWrappers = cfg.emitJavaWrappers,
                                outputDir = out
                            )
                        }
                    }
                }
                transpileTask.configure { dependsOn(composerTask) }
            }
            if (extension.splitNativeSharedLibs) {
                KphpNativeSharedLinkHook().configureProject(project, extension)
            }
        }
    }

    companion object {
        const val TASK_GROUP: String = "kphp"
        const val TASK_TRANSPILE_PHP: String = "transpilePhp"
        const val TASK_TRANSPILE_COMPOSER: String = "transpileComposer"
    }
}

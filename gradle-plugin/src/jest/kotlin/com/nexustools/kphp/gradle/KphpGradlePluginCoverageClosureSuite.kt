package com.nexustools.kphp.gradle

import com.nexustools.jitdynamo.wrapper.DynamoWrapperMode
import com.nexustools.knode.gradle.KNodeBuildNativeSharedLibsTask
import com.nexustools.knode.gradle.KNodeKlibManifestInfo
import com.nexustools.knode.gradle.KNodeSharedLibraryPlan
import com.nexustools.knode.jest.dsl.JestSuite
import com.nexustools.knode.jest.dsl.JestSuiteNode
import com.nexustools.knode.jest.dsl.expect
import com.nexustools.knode.jest.dsl.jestSuite
import org.gradle.api.Action
import org.gradle.api.internal.project.ProjectInternal
import org.gradle.testfixtures.ProjectBuilder
import org.jetbrains.kotlin.gradle.dsl.KotlinMultiplatformExtension
import org.jetbrains.kotlin.gradle.tasks.KotlinNativeLink
import java.io.File
import java.nio.file.Files

@JestSuite
val kphpGradlePluginCoverageClosureSuite: JestSuiteNode = jestSuite("KphpGradlePluginCoverageClosureSuite") {
    describe("KphpNativeSharedLinkHook, KphpBuildNativeSharedLibsTask, and KphpNativeSharedLibraryCatalog") {
        it("renders NativeSharedLinkArgumentProvider flags for manifest entries, Windows, macOS, Linux, and optimized modes") {
            val tmpDir = Files.createTempDirectory("kphp-arg-provider").toFile()
            try {
                val project = ProjectBuilder.builder().withProjectDir(tmpDir).build()
                val sharedDir = project.layout.projectDirectory.dir("libs").also { it.asFile.mkdirs() }
                val missingManifest = project.layout.projectDirectory.file("missing.txt")

                val missingWinArgs = KphpNativeSharedLinkHook.NativeSharedLinkArgumentProvider(
                    sharedLibsDir = project.provider { sharedDir },
                    manifestFile = project.provider { missingManifest },
                    targetName = "mingwX64",
                    isOptimized = false
                ).asArguments().toList()
                expect(missingWinArgs.any { it.startsWith("-Xoverride-konan-properties=") }).toBe(true)
                expect(missingWinArgs).toContain("-Wl,--allow-multiple-definition")
                expect(missingWinArgs).toContain("-Wl,--gc-sections")
                expect(missingWinArgs).toContain("-lws2_32")
                expect(missingWinArgs.contains("-Xbinary=enableReleaseBinaryCache=true")).toBe(false)

                val manifestFile = File(tmpDir, "cached-manifest.txt")
                manifestFile.writeText(
                    listOf(
                        "",
                        "  ${KNodeBuildNativeSharedLibsTask.EXTRA_LINK_LIB_MARKER}\t-lcustom_dep  ",
                        "com.nexustools.kphp:runtime\t/opt/cache/kphp-runtime",
                        "com.nexustools.knode:common=/opt/cache/knode-common",
                        "ignored_entry_without_delimiter"
                    ).joinToString("\n"),
                    Charsets.UTF_8
                )
                val regularManifest = project.layout.projectDirectory.file("cached-manifest.txt")
                val macOptArgs = KphpNativeSharedLinkHook.NativeSharedLinkArgumentProvider(
                    sharedLibsDir = project.provider { sharedDir },
                    manifestFile = project.provider { regularManifest },
                    targetName = "macosArm64",
                    isOptimized = true
                ).asArguments().toList()
                expect(macOptArgs).toContain("-linker-option")
                expect(macOptArgs).toContain("-lcustom_dep")
                expect(macOptArgs).toContain("-Xcached-library=com.nexustools.kphp:runtime,/opt/cache/kphp-runtime")
                expect(macOptArgs).toContain("-Xcached-library=com.nexustools.knode:common=/opt/cache/knode-common")
                expect(macOptArgs).toContain("-Xbinary=enableReleaseBinaryCache=true")
                expect(macOptArgs.contains("-Wl,--allow-multiple-definition")).toBe(false)
            } finally {
                tmpDir.deleteRecursively()
            }
        }

        it("skips hook registration when splitNativeSharedLibs=false or non-KMP, and wires KMP desktop executables/tests") {
            val tmpDir = Files.createTempDirectory("kphp-hook-kmp").toFile()
            try {
                // 1. splitNativeSharedLibs = false early return
                val disabledProject = ProjectBuilder.builder().withName("disabled").withProjectDir(tmpDir).build()
                val disabledExt = KphpGradleExtension().apply { splitNativeSharedLibs = false }
                KphpNativeSharedLinkHook().configureProject(disabledProject, disabledExt)
                expect(disabledProject.tasks.findByName("buildKphpSharedLibsForLinkDebugExecutableMacosArm64")).toBeNull()

                // 2. Non-KMP project early return
                val plainProject = ProjectBuilder.builder().withName("plain").withProjectDir(tmpDir).build()
                KphpNativeSharedLinkHook().configureProject(plainProject, KphpGradleExtension())
                expect(plainProject.tasks.findByName("buildKphpSharedLibsForLinkDebugExecutableMacosArm64")).toBeNull()

                // 3. Full KMP project with desktop + non-desktop targets
                val kmpDir = File(tmpDir, "kmp").apply { mkdirs() }
                val project = ProjectBuilder.builder().withName("kmpApp").withProjectDir(kmpDir).build()
                project.plugins.apply("org.jetbrains.kotlin.multiplatform")
                project.plugins.apply(KphpGradlePlugin::class.java)

                val ext = project.extensions.getByType(KphpGradleExtension::class.java)
                ext.lazyLoadExtensions = true
                ext.multiFrontendActive = true
                expect(ext.effectiveBundleJitDynamoIntoCore()).toBe(false)
                expect(ext.packagingModeForTarget("macosArm64")).toBe(KphpPackagingMode.DESKTOP_SPLIT_SHARED_LIBS)
                expect(ext.packagingModeForTarget("jvm")).toBe(KphpPackagingMode.JVM_SINGLE_JAR)

                val kmp = project.extensions.getByType(KotlinMultiplatformExtension::class.java)
                kmp.jvm()
                kmp.iosArm64()
                kmp.linuxX64 {
                    binaries {
                        executable()
                        sharedLib()
                        test("extra")
                    }
                }
                kmp.mingwX64 {
                    binaries {
                        executable()
                    }
                }
                kmp.macosArm64 {
                    binaries {
                        executable()
                    }
                }

                (project as ProjectInternal).evaluate()

                // Second configureProject call must be idempotent
                KphpNativeSharedLinkHook().configureProject(project, ext)

                // Desktop executable & test link tasks get buildKphpSharedLibsFor* tasks; sharedLib & non-desktop do not
                val linuxSharedTask = project.tasks.getByName("buildKphpSharedLibsForLinkDebugExecutableLinuxX64") as KphpBuildNativeSharedLibsTask
                expect(linuxSharedTask.lazyLoadModules.get()).toBe(true)
                expect(linuxSharedTask.bundleJitDynamoIntoCore.get()).toBe(false)
                expect(linuxSharedTask.includedKphpExtensions.get().contains("json")).toBe(true)
                val catalog = linuxSharedTask.createCatalog() as KphpNativeSharedLibraryCatalog
                expect(catalog.classifyPackagingMode("linuxX64")).toBe(KphpPackagingMode.DESKTOP_SPLIT_SHARED_LIBS)

                expect(project.tasks.findByName("buildKphpSharedLibsForLinkDebugTestLinuxX64")).toBeNotNull()
                expect(project.tasks.findByName("buildKphpSharedLibsForLinkDebugSharedLinuxX64")).toBeNull()
                expect(project.tasks.findByName("buildKphpSharedLibsForLinkDebugExecutableIosArm64")).toBeNull()

                val linuxLink = project.tasks.getByName("linkDebugExecutableLinuxX64") as KotlinNativeLink
                val winLink = project.tasks.getByName("linkDebugExecutableMingwX64") as KotlinNativeLink
                val macLink = project.tasks.getByName("linkDebugExecutableMacosArm64") as KotlinNativeLink

                // Populate shared libs & execute doLast staging action for Linux (with symlink preservation)
                val linuxSharedDir = linuxSharedTask.outputSharedLibsDir.get().asFile.apply { mkdirs() }
                val linuxManifest = linuxSharedTask.cachedLibrariesManifestFile.get().asFile.apply {
                    parentFile.mkdirs()
                    writeText("${KNodeBuildNativeSharedLibsTask.EXTRA_LINK_LIB_MARKER}\t-ldl\n", Charsets.UTF_8)
                }
                expect(linuxManifest.isFile).toBe(true)
                val freeArgs = linuxLink.toolOptions.freeCompilerArgs.get()
                expect(freeArgs.any { it.startsWith("-Xoverride-konan-properties=") }).toBe(true)
                expect(freeArgs).toContain("-ldl")

                val realSo = File(linuxSharedDir, "libkphp.so.1").apply { writeText("ELF-SO", Charsets.UTF_8) }
                File(linuxSharedDir, "libkphp.so").let { link ->
                    Files.createSymbolicLink(link.toPath(), realSo.toPath().fileName)
                }
                File(linuxSharedDir, "libkphp-ext-json.so").writeText("EXT-SO", Charsets.UTF_8)
                File(linuxSharedDir, "unmanaged.txt").writeText("ignore", Charsets.UTF_8)
                File(linuxSharedDir, "libkphp.dll.a").writeText("ignore-imp", Charsets.UTF_8)
                linuxLink.actions.last().execute(linuxLink)

                val linuxDestDir = linuxLink.destinationDirectory.get().asFile
                expect(Files.isSymbolicLink(File(linuxDestDir, "libkphp.so").toPath())).toBe(true)
                expect(File(linuxDestDir, "libkphp-ext-json.so").isFile).toBe(true)
                expect(File(linuxDestDir, "unmanaged.txt").exists()).toBe(false)
                expect(File(linuxDestDir, "libkphp.dll.a").exists()).toBe(false)

                // Windows staging filters out .dll.a import libraries
                val winSharedTask = project.tasks.getByName("buildKphpSharedLibsForLinkDebugExecutableMingwX64") as KphpBuildNativeSharedLibsTask
                val winSharedDir = winSharedTask.outputSharedLibsDir.get().asFile.apply { mkdirs() }
                winSharedTask.cachedLibrariesManifestFile.get().asFile.apply {
                    parentFile.mkdirs()
                    writeText("", Charsets.UTF_8)
                }
                File(winSharedDir, "kphp.dll").writeText("PE-DLL", Charsets.UTF_8)
                File(winSharedDir, "kphp.dll.a").writeText("IMP-LIB", Charsets.UTF_8)
                winLink.actions.last().execute(winLink)
                val winDestDir = winLink.destinationDirectory.get().asFile
                expect(File(winDestDir, "kphp.dll").isFile).toBe(true)
                expect(File(winDestDir, "kphp.dll.a").exists()).toBe(false)

                // macOS staging & ad-hoc codesign when clang is available
                val clang = File("/usr/bin/clang")
                if (clang.canExecute() && System.getProperty("os.name").lowercase().contains("mac")) {
                    val macSharedTask = project.tasks.getByName("buildKphpSharedLibsForLinkDebugExecutableMacosArm64") as KphpBuildNativeSharedLibsTask
                    val macSharedDir = macSharedTask.outputSharedLibsDir.get().asFile.apply { mkdirs() }
                    macSharedTask.cachedLibrariesManifestFile.get().asFile.apply {
                        parentFile.mkdirs()
                        writeText("", Charsets.UTF_8)
                    }
                    val srcC = File(tmpDir, "tiny.c").apply { writeText("int kphp_tiny(void) { return 1; }\nint main(void) { return 0; }\n", Charsets.UTF_8) }
                    val dylib = File(macSharedDir, "libkphp.dylib")
                    val macExe = macLink.outputFile.get().apply { parentFile.mkdirs() }
                    ProcessBuilder(clang.absolutePath, "-shared", srcC.absolutePath, "-o", dylib.absolutePath).start().waitFor()
                    ProcessBuilder(clang.absolutePath, srcC.absolutePath, "-o", macExe.absolutePath).start().waitFor()
                    macLink.actions.last().execute(macLink)
                    expect(File(macLink.destinationDirectory.get().asFile, "libkphp.dylib").isFile).toBe(true)
                }
            } finally {
                tmpDir.deleteRecursively()
            }
        }

        it("covers KphpNativeSharedLibraryCatalog symbol exports and legacy extension stem aliases") {
            val catalog = KphpNativeSharedLibraryCatalog(bundleJitDynamoWithCore = true, enabledExtensionNames = setOf("json", "pcre"))
            val corePlan = KNodeSharedLibraryPlan(
                stem = KphpNativeSharedLibraryCatalog.KPHP_CORE_STEM,
                tierOrder = KphpNativeSharedLibraryCatalog.TIER_KPHP_CORE,
                sharedLibraryFileName = "libkphp.dylib",
                importLibraryFileName = null,
                konanTarget = "macosArm64",
                klibFiles = listOf(File("kphp-runtime.klib")),
                uniqueNames = listOf("com.nexustools.kphp:runtime"),
                dependencyStems = emptyList(),
                isCoreRuntime = true,
                isDynamicModule = false,
                isExtension = false,
                isTestingFramework = false,
                linkDirectlyIntoConsumer = true,
                stageBesideExecutable = true
            )
            expect(catalog.forcedExportSymbolsForGroup(corePlan)).toEqual(listOf("kphp_abi_get_version", "kphp_engine_create"))

            val otherPlan = KNodeSharedLibraryPlan(
                stem = "knode",
                tierOrder = corePlan.tierOrder,
                sharedLibraryFileName = corePlan.sharedLibraryFileName,
                importLibraryFileName = corePlan.importLibraryFileName,
                konanTarget = corePlan.konanTarget,
                klibFiles = corePlan.klibFiles,
                uniqueNames = corePlan.uniqueNames,
                dependencyStems = corePlan.dependencyStems,
                isCoreRuntime = false,
                isDynamicModule = false,
                isExtension = false,
                isTestingFramework = false,
                linkDirectlyIntoConsumer = true,
                stageBesideExecutable = true
            )
            expect(catalog.forcedExportSymbolsForGroup(otherPlan).isEmpty()).toBe(true)

            val aliasExt1 = KNodeKlibManifestInfo(File("ext.klib"), "kphp.extensions:pcre")
            val aliasExt2 = KNodeKlibManifestInfo(File("ext2.klib"), "org.other:custom", libraryShortName = "kphp-ext-json")
            val disabledExt = KNodeKlibManifestInfo(File("ext3.klib"), "kphp.extensions:gd")
            expect(catalog.classifyKlibGroup(aliasExt1, "linuxX64")?.stem).toBe("kphp-ext-pcre")
            expect(catalog.classifyKlibGroup(aliasExt2, "linuxX64")?.stem).toBe("kphp-ext-json")
            expect(catalog.classifyKlibGroup(disabledExt, "linuxX64")).toBeNull()
        }
    }

    describe("KphpGradlePlugin composer evaluation, KphpTranspileTask validation, and KphpComposerManifest") {
        it("evaluates KphpGradlePlugin with composer DSL (O0..O3, STANDALONE_AOT, Action overload) and executes transpileComposer") {
            val tmpDir = Files.createTempDirectory("kphp-plugin-composer").toFile()
            try {
                val lib1 = File(tmpDir, "lib-one").apply { mkdirs() }
                File(lib1, "composer.json").writeText(
                    """
                    {
                      "name": "acme/tools",
                      "autoload": {
                        "psr-4": { "Acme\\Tools\\": ["src/", "alt/"] },
                        "classmap": ["extra/Helper.php", "classmap-dir"],
                        "files": ["boot.php"]
                      },
                      "bin": "bin/cli.php"
                    }
                    """.trimIndent(),
                    Charsets.UTF_8
                )
                File(lib1, "boot.php").writeText("<?php\nfunction bootTag(): string { return 'boot'; }\n", Charsets.UTF_8)
                File(lib1, "src").mkdirs()
                File(lib1, "src/Greeter.php").writeText(
                    """
                    <?php
                    namespace Acme\Tools;
                    class Greeter {
                        public function hi(): string { return 'hi'; }
                    }
                    """.trimIndent(),
                    Charsets.UTF_8
                )
                File(lib1, "extra").mkdirs()
                File(lib1, "extra/Helper.php").writeText("<?php\nclass ClassmapHelper { public function id(): int { return 7; } }\n", Charsets.UTF_8)
                File(lib1, "classmap-dir").mkdirs()
                File(lib1, "classmap-dir/Sub.php").writeText("<?php\nclass SubClassmap { public function ok(): bool { return true; } }\n", Charsets.UTF_8)
                File(lib1, "bin").mkdirs()
                File(lib1, "bin/cli.php").writeText("<?php\nfunction binRun(): int { return 1; }\n", Charsets.UTF_8)

                val absOut = File(tmpDir, "abs-composer-out")
                val project = ProjectBuilder.builder().withProjectDir(tmpDir).build()
                project.plugins.apply(KphpGradlePlugin::class.java)

                val ext = project.extensions.getByType(KphpGradleExtension::class.java)
                ext.genericUiBridge = true
                ext.composer(Action<KphpComposerConfig> {
                    rootDir = "lib-one"
                    outputDir = "build/rel-composer-out"
                    basePackage = "com.acme.rel"
                    optimizationLevel = "O1"
                    wrapperMode = "STANDALONE_AOT"
                    emitJavaWrappers = true
                })
                ext.composer {
                    rootDir = lib1.absolutePath
                    outputDir = absOut.absolutePath
                    basePackage = "com.acme.abs"
                    optimizationLevel = "O0"
                    wrapperMode = "COMPILED_BACKED"
                    genericUiBridge = false
                }
                ext.composer {
                    rootDir = lib1.absolutePath
                    outputDir = File(tmpDir, "o2-out").absolutePath
                    basePackage = "com.acme.o2"
                    optimizationLevel = "O2"
                }

                (project as ProjectInternal).evaluate()
                expect(ext.bundleJitDynamoIntoCore).toBe(false)

                val composerTask = project.tasks.getByName(KphpGradlePlugin.TASK_TRANSPILE_COMPOSER)
                composerTask.actions.forEach { it.execute(composerTask) }

                expect(File(tmpDir, "build/rel-composer-out").walkTopDown().any { it.name.endsWith("Bridge.kt") }).toBe(true)
                expect(File(tmpDir, "build/rel-composer-out").walkTopDown().any { it.name.endsWith(".java") }).toBe(true)
                expect(absOut.walkTopDown().any { it.name.endsWith("Greeter.kt") }).toBe(true)
            } finally {
                tmpDir.deleteRecursively()
            }
        }

        it("validates KphpTranspileTask NUL/traversal rejections, missing entrypoint report, targets, and GenericUI bridge emission") {
            val tmpDir = Files.createTempDirectory("kphp-transpile-cov").toFile()
            try {
                val project = ProjectBuilder.builder().withProjectDir(tmpDir).build()
                project.plugins.apply(KphpGradlePlugin::class.java)
                val task = project.tasks.getByName(KphpGradlePlugin.TASK_TRANSPILE_PHP) as KphpTranspileTask

                // 1. Missing entrypoint -> SKIPPED_NO_ENTRYPOINT
                val emptySrc = File(tmpDir, "empty-src").apply { mkdirs() }
                val out1 = File(tmpDir, "out-skip")
                task.sourceDirectory.set(emptySrc)
                task.outputDirectory.set(out1)
                task.entrypointPath.set("")
                task.transpile()
                expect(File(out1, "kphp-build-report.properties").readText(Charsets.UTF_8)).toContain("status=SKIPPED_NO_ENTRYPOINT")

                // 2. NUL byte rejection
                task.entrypointPath.set("bad\u0000.php")
                var nulThrown = false
                try {
                    task.transpile()
                } catch (e: IllegalArgumentException) {
                    nulThrown = e.message?.contains("NUL") == true
                }
                expect(nulThrown).toBe(true)

                // 3. Path traversal rejection
                val phpDir = File(tmpDir, "src/main/php").apply { mkdirs() }
                File(tmpDir, "outside.php").writeText("<?php echo 'x';", Charsets.UTF_8)
                task.sourceDirectory.set(phpDir)
                task.entrypointPath.set("../../outside.php")
                var escapeThrown = false
                try {
                    task.transpile()
                } catch (e: IllegalArgumentException) {
                    escapeThrown = e.message?.contains("escapes") == true
                }
                expect(escapeThrown).toBe(true)

                // 4. Kotlin target + GenericUI bridge + O2 + STANDALONE_AOT + include inside srcDir
                File(phpDir, "inc.php").writeText("<?php\nfunction incVal(): int { return 9; }\n", Charsets.UTF_8)
                File(phpDir, "app.php").writeText(
                    """
                    <?php
                    require_once 'inc.php';
                    class BridgeItem {
                        public function compute(int ${'$'}v): int { return ${'$'}v + incVal(); }
                    }
                    echo (new BridgeItem())->compute(1);
                    """.trimIndent(),
                    Charsets.UTF_8
                )
                val outKt = File(tmpDir, "out-kt")
                task.entrypointPath.set("app.php")
                task.outputDirectory.set(outKt)
                task.bundleTarget.set("kotlin")
                task.wrapperMode.set("STANDALONE_AOT")
                task.optimizationLevel.set("O2")
                task.genericUiBridge.set(true)
                task.transpile()
                val ktReport = File(outKt, "kphp-build-report.properties").readText(Charsets.UTF_8)
                expect(ktReport).toContain("target=KOTLIN_WRAPPERS")
                expect(ktReport).toContain("optimizationLevel=O2")
                expect(outKt.walkTopDown().any { it.name.endsWith("Bridge.kt") }).toBe(true)

                // 5. Java target + O1 + absolute entrypoint
                val outJava = File(tmpDir, "out-java")
                task.entrypointPath.set(File(phpDir, "app.php").absolutePath)
                task.outputDirectory.set(outJava)
                task.bundleTarget.set("java")
                task.optimizationLevel.set("O1")
                task.genericUiBridge.set(false)
                task.transpile()
                expect(File(outJava, "kphp-build-report.properties").readText(Charsets.UTF_8)).toContain("target=JAVA_WRAPPERS")

                // 6. Unknown target falls back to JAR + O0
                val outDefault = File(tmpDir, "out-default")
                task.outputDirectory.set(outDefault)
                task.bundleTarget.set("custom-unknown")
                task.optimizationLevel.set("O0")
                task.transpile()
                expect(File(outDefault, "kphp-build-report.properties").readText(Charsets.UTF_8)).toContain("target=JAR")

                // 7. Native target throws UnsupportedOperationException on JVM
                task.bundleTarget.set("native")
                var nativeUnsupported = false
                try {
                    task.transpile()
                } catch (_: UnsupportedOperationException) {
                    nativeUnsupported = true
                }
                expect(nativeUnsupported).toBe(true)
            } finally {
                tmpDir.deleteRecursively()
            }
        }

        it("parses edge-case KphpComposerManifests and resolves PSR-4 files") {
            val tmpDir = Files.createTempDirectory("kphp-manifest-cov").toFile()
            try {
                // Missing composer.json -> default src/ psr-4
                val missingRoot = File(tmpDir, "no-json").apply { mkdirs() }
                val fallback = KphpComposerManifest.parse(missingRoot)
                expect(fallback.packageName).toBe("no-json")
                expect(fallback.psr4[""]).toEqual(listOf("src/"))

                // Invalid non-object composer.json
                val badJsonRoot = File(tmpDir, "bad-json").apply { mkdirs() }
                File(badJsonRoot, "composer.json").writeText("123", Charsets.UTF_8)
                expect(KphpComposerManifest.parse(badJsonRoot).packageName).toBe("bad-json")

                // Array bin + PSR-4 lookup
                val validRoot = File(tmpDir, "valid").apply { mkdirs() }
                File(validRoot, "composer.json").writeText(
                    """{"name": "---", "autoload": {"psr-4": {"Demo\\": "src/"}}, "bin": ["bin/a.php", "bin/b.php"]}""",
                    Charsets.UTF_8
                )
                val srcDir = File(validRoot, "src").apply { mkdirs() }
                File(srcDir, "Widget.php").writeText("<?php\nnamespace Demo;\nclass Widget {}\n", Charsets.UTF_8)
                val parsed = KphpComposerManifest.parse(validRoot)
                expect(parsed.deriveModuleStem()).toBe("PhpComposerLib")
                expect(parsed.binFiles).toEqual(listOf("bin/a.php", "bin/b.php"))
                expect(parsed.resolvePsr4File(validRoot, "")).toBeNull()
                expect(parsed.resolvePsr4File(validRoot, "Other\\Foo")).toBeNull()
                expect(parsed.resolvePsr4File(validRoot, "\\Demo\\Widget")?.name).toBe("Widget.php")
                expect(parsed.resolvePsr4File(validRoot, "Demo\\Missing")).toBeNull()
            } finally {
                tmpDir.deleteRecursively()
            }
        }
    }
}

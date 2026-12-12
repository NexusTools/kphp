package com.nexustools.kphp.gradle

import com.nexustools.knode.gradle.KNodeKlibManifestInfo
import com.nexustools.knode.jest.dsl.JestSuite
import com.nexustools.knode.jest.dsl.JestSuiteNode
import com.nexustools.knode.jest.dsl.expect
import com.nexustools.knode.jest.dsl.jestSuite
import org.gradle.testfixtures.ProjectBuilder
import java.io.ByteArrayInputStream
import java.io.File
import java.nio.file.Files
import java.util.jar.JarInputStream

@JestSuite
val kphpGradlePluginTestSuite: JestSuiteNode = jestSuite("KphpGradlePluginTestSuite") {
    describe("KphpNativeSharedLibraryCatalog classification across Desktop Native, JVM, Android, and iOS") {
        val catalog = KphpNativeSharedLibraryCatalog()

        it("classifies core KPHP into kphp.dll (Windows without lib prefix) and 12 separate kphp-ext-*.dll libraries") {
            val manifests = catalog.buildCanonicalKphpManifestSet("mingwX64")
            val plans = catalog.planSharedLibraries(manifests, "mingwX64")

            val corePlan = plans.firstOrNull { it.stem == "kphp" }
            expect(corePlan != null).toBe(true)
            expect(corePlan!!.sharedLibraryFileName).toBe("kphp.dll")
            expect(corePlan.importLibraryFileName).toBe("kphp.dll.a")
            expect(corePlan.uniqueNames.contains("com.nexustools.kphp:runtime")).toBe(true)
            expect(corePlan.uniqueNames.contains("com.nexustools.kphp:compiler")).toBe(true)
            expect(corePlan.uniqueNames.contains("com.nexustools.kphp:sapi")).toBe(true)
            expect(corePlan.uniqueNames.contains("com.nexustools.jitdynamo:native")).toBe(true)

            val extPlans = plans.filter { it.stem.startsWith("kphp-ext-") }
            expect(extPlans.size).toBe(12)
            for (extName in KphpNativeSharedLibraryCatalog.DEFAULT_EXTENSIONS) {
                val p = extPlans.first { it.stem == "kphp-ext-$extName" }
                expect(p.sharedLibraryFileName).toBe("kphp-ext-$extName.dll")
                expect(p.importLibraryFileName).toBe("kphp-ext-$extName.dll.a")
                expect(p.isExtension).toBe(true)
                expect(catalog.forcedExportSymbolsForGroup(p)).toEqual(
                    listOf(
                        "kphp_ext_${extName}_init",
                        "kphp_ext_${extName}_shutdown",
                        "kphp_ext_${extName}_describe"
                    )
                )
            }

            val klibPlan = plans.firstOrNull { it.stem == "klib" }
            expect(klibPlan != null).toBe(true)
            expect(klibPlan!!.sharedLibraryFileName).toBe("klib.dll")
            expect(klibPlan.importLibraryFileName).toBe("klib.dll.a")
            expect("stdlib" in klibPlan.uniqueNames).toBe(true)

            val stems = plans.map { it.stem }
            expect(stems.indexOf("klib") < stems.indexOf("knode")).toBe(true)
            expect(stems.indexOf("knode") < stems.indexOf("kphp")).toBe(true)
            expect(stems.indexOf("kphp") < stems.indexOf("kphp-ext-json")).toBe(true)
            expect(KphpBuildNativeSharedLibsTask.isManagedKphpSharedLibraryFileName("klib.dll")).toBe(true)
            expect(KphpBuildNativeSharedLibsTask.isManagedKphpSharedLibraryFileName("libklib.so")).toBe(true)
            expect(KphpBuildNativeSharedLibsTask.isManagedKphpSharedLibraryFileName("libklib.dylib")).toBe(true)
        }

        it("formats libkphp.so / libkphp-ext-*.so on Linux and libkphp.dylib / libkphp-ext-*.dylib on macOS") {
            val linuxPlans = catalog.planSharedLibraries(
                catalog.buildCanonicalKphpManifestSet("linuxX64"),
                "linuxX64"
            )
            expect(linuxPlans.first { it.stem == "kphp" }.sharedLibraryFileName).toBe("libkphp.so")
            expect(linuxPlans.first { it.stem == "kphp-ext-pdo" }.sharedLibraryFileName).toBe("libkphp-ext-pdo.so")
            expect(linuxPlans.first { it.stem == "kphp" }.importLibraryFileName).toBeNull()

            val macPlans = catalog.planSharedLibraries(
                catalog.buildCanonicalKphpManifestSet("macosArm64"),
                "macosArm64"
            )
            expect(macPlans.first { it.stem == "kphp" }.sharedLibraryFileName).toBe("libkphp.dylib")
            expect(macPlans.first { it.stem == "kphp-ext-openssl" }.sharedLibraryFileName).toBe("libkphp-ext-openssl.dylib")
            expect(macPlans.first { it.stem == "kphp" }.importLibraryFileName).toBeNull()
        }

        it("keeps JVM as single JAR and Android/iOS/Web as single portable package with zero .so/.dll split") {
            expect(catalog.classifyPackagingMode("mingwX64")).toBe(KphpPackagingMode.DESKTOP_SPLIT_SHARED_LIBS)
            expect(catalog.classifyPackagingMode("linuxX64")).toBe(KphpPackagingMode.DESKTOP_SPLIT_SHARED_LIBS)
            expect(catalog.classifyPackagingMode("macosArm64")).toBe(KphpPackagingMode.DESKTOP_SPLIT_SHARED_LIBS)
            expect(catalog.classifyPackagingMode("jvm")).toBe(KphpPackagingMode.JVM_SINGLE_JAR)
            expect(catalog.classifyPackagingMode("android")).toBe(KphpPackagingMode.SINGLE_PORTABLE_PACKAGE)
            expect(catalog.classifyPackagingMode("iosArm64")).toBe(KphpPackagingMode.SINGLE_PORTABLE_PACKAGE)
            expect(catalog.classifyPackagingMode("iosSimulatorArm64")).toBe(KphpPackagingMode.SINGLE_PORTABLE_PACKAGE)
            expect(catalog.classifyPackagingMode("wasmJs")).toBe(KphpPackagingMode.SINGLE_PORTABLE_PACKAGE)

            val runtimeManifest = KNodeKlibManifestInfo(File("kphp-runtime.klib"), "com.nexustools.kphp:runtime")
            val extManifest = KNodeKlibManifestInfo(File("kphp-ext-json.klib"), "com.nexustools.kphp.extensions:json")
            expect(catalog.classifyKlibGroup(runtimeManifest, "iosArm64")).toBeNull()
            expect(catalog.classifyKlibGroup(extManifest, "iosArm64")).toBeNull()
            expect(catalog.classifyKlibGroup(runtimeManifest, "androidArm64")).toBeNull()
            expect(catalog.classifyKlibGroup(extManifest, "androidArm64")).toBeNull()
        }
    }

    describe("KphpGradlePlugin and KphpTranspileTask execution") {
        it("applies plugin, configures DSL extension, and emits a Stage 2 runnable JAR via transpilePhp") {
            val tempRoot = Files.createTempDirectory("kphp-gradle-plugin-test").toFile()
            try {
                val phpDir = File(tempRoot, "src/main/php").apply { mkdirs() }
                File(phpDir, "helper.php").writeText(
                    """
                    <?php
                    function pluginGreet(string ${'$'}name): string {
                        return "Gradle:" . ${'$'}name;
                    }
                    """.trimIndent(),
                    Charsets.UTF_8
                )
                File(phpDir, "index.php").writeText(
                    """
                    <?php
                    require_once __DIR__ . '/helper.php';
                    echo pluginGreet('KPHP');
                    """.trimIndent(),
                    Charsets.UTF_8
                )

                val project = ProjectBuilder.builder().withProjectDir(tempRoot).build()
                project.plugins.apply(KphpGradlePlugin::class.java)

                val ext = project.extensions.getByType(KphpGradleExtension::class.java)
                ext.entrypoint = "index.php"
                ext.moduleName = "GradleDemo"
                ext.bundleTarget = "jar"
                ext.packageName = "com.example.kphpdemo"

                val task = project.tasks.getByName(KphpGradlePlugin.TASK_TRANSPILE_PHP) as KphpTranspileTask
                task.sourceDirectory.set(phpDir)
                task.outputDirectory.set(File(tempRoot, "build/kphp-out"))
                task.transpile()

                val outDir = task.outputDirectory.get().asFile
                val report = File(outDir, "kphp-build-report.properties").readText(Charsets.UTF_8)
                expect(report).toContain("status=OK")
                expect(report).toContain("target=JAR")
                expect(report).toContain("noop=false")

                val jarFile = File(outDir, "GradleDemo.jar")
                expect(jarFile.isFile).toBe(true)
                JarInputStream(ByteArrayInputStream(jarFile.readBytes())).use { jis ->
                    expect(jis.manifest != null).toBe(true)
                }
            } finally {
                tempRoot.deleteRecursively()
            }
        }
    }
}

package com.nexustools.kphp.gradle

import com.nexustools.jitdynamo.gradle.JitDynamoLibraryFrontendProvider
import com.nexustools.jitdynamo.wrapper.DynamoWrapperMode
import com.nexustools.knode.jest.dsl.JestSuite
import com.nexustools.knode.jest.dsl.JestSuiteNode
import com.nexustools.knode.jest.dsl.expect
import com.nexustools.knode.jest.dsl.jestSuite
import java.io.File
import java.nio.file.Files
import java.util.ServiceLoader

@JestSuite
val kphpComposerProviderTestSuite: JestSuiteNode = jestSuite("KphpComposerProviderTestSuite") {
    describe("KphpComposerFrontendProvider PSR-4 -> 1:1 Kotlin/Java packages, GenericUI bridge, and Gradle DSL") {
        it("discovers KphpComposerFrontendProvider via ServiceLoader and parses composer.json PSR-4 autoloading") {
            val providers = ServiceLoader.load(JitDynamoLibraryFrontendProvider::class.java).toList()
            expect(providers.any { it.id == "composer" }).toBe(true)

            val dir = Files.createTempDirectory("kphp_composer_test").toFile()
            try {
                File(dir, "composer.json").writeText(
                    """
                    {
                      "name": "acme/math-kit",
                      "description": "Sample math package",
                      "autoload": {
                        "psr-4": {
                          "Acme\\Math\\": "src/"
                        },
                        "files": ["src/helpers.php"]
                      }
                    }
                    """.trimIndent(),
                    Charsets.UTF_8
                )
                val srcDir = File(dir, "src")
                srcDir.mkdirs()
                File(srcDir, "helpers.php").writeText(
                    """
                    <?php
                    namespace Acme\Math;
                    function square(int ${'$'}x): int {
                        return ${'$'}x * ${'$'}x;
                    }
                    """.trimIndent(),
                    Charsets.UTF_8
                )
                File(srcDir, "Vector2.php").writeText(
                    """
                    <?php
                    namespace Acme\Math;
                    class Vector2 {
                        public int ${'$'}x = 0;
                        public int ${'$'}y = 0;
                        public function __construct(int ${'$'}x = 0, int ${'$'}y = 0) {
                            ${'$'}this->x = ${'$'}x;
                            ${'$'}this->y = ${'$'}y;
                        }
                        public function dot(int ${'$'}ox, int ${'$'}oy): int {
                            return ${'$'}this->x * ${'$'}ox + ${'$'}this->y * ${'$'}oy;
                        }
                    }
                    """.trimIndent(),
                    Charsets.UTF_8
                )

                val provider = KphpComposerFrontendProvider()
                expect(provider.canCompileDirectory(dir)).toBe(true)
                val modules = provider.compileLibrary(dir, "com.example.vendor")
                expect(modules.size).toBe(1)
                val mod = modules[0]
                expect(mod.metadata["kphp.frontend"]).toBe("composer")
                expect(mod.metadata["kphp.composerPackage"]).toBe("acme/math-kit")
                val vecCls = mod.classes.first { it.name == "Vector2" }
                expect(vecCls.packageName).toBe("com.example.vendor.acme.math")

                val outDir = File(dir, "out")
                val emittedBacked = provider.emitWrappersAndBridge(
                    rootDir = dir,
                    basePackage = "com.example.vendor",
                    mode = DynamoWrapperMode.COMPILED_BACKED,
                    emitGenericUiBridge = true,
                    emitJavaWrappers = true,
                    outputDir = outDir
                )
                expect(emittedBacked.keys.any { it.endsWith("Vector2.kt") }).toBe(true)
                expect(emittedBacked.keys.any { it.endsWith("Vector2.java") }).toBe(true)
                expect(emittedBacked.keys.any { it.endsWith("Runtime.kt") }).toBe(true)
                expect(emittedBacked.keys.any { it.endsWith("Bridge.kt") }).toBe(true)
                val bridgeCode = emittedBacked.entries.first { it.key.endsWith("Bridge.kt") }.value
                expect(bridgeCode).toContain("Pair<String, Any>")

                val emittedStandalone = provider.emitWrappersAndBridge(
                    rootDir = dir,
                    basePackage = "com.example.vendor",
                    mode = DynamoWrapperMode.STANDALONE_AOT,
                    emitGenericUiBridge = false
                )
                expect(emittedStandalone.keys.any { it.endsWith("Vector2.kt") }).toBe(true)
            } finally {
                dir.deleteRecursively()
            }
        }

        it("disables bundleJitDynamoIntoCore automatically when composer, multiFrontendActive, or genericUiBridge is active") {
            val ext = KphpGradleExtension()
            expect(ext.effectiveBundleJitDynamoIntoCore()).toBe(true)

            ext.genericUiBridge = true
            expect(ext.effectiveBundleJitDynamoIntoCore()).toBe(false)

            val extComposer = KphpGradleExtension()
            extComposer.composer {
                rootDir = "php-lib"
                basePackage = "com.demo.lib"
                genericUiBridge = true
            }
            expect(extComposer.composerLibraries.size).toBe(1)
            expect(extComposer.bundleJitDynamoIntoCore).toBe(false)
            expect(extComposer.effectiveBundleJitDynamoIntoCore()).toBe(false)
        }
    }
}

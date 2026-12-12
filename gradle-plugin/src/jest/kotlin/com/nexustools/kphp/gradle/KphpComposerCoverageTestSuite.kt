package com.nexustools.kphp.gradle

import com.nexustools.jitdynamo.wrapper.DynamoWrapperMode
import com.nexustools.knode.jest.dsl.JestSuite
import com.nexustools.knode.jest.dsl.JestSuiteNode
import com.nexustools.knode.jest.dsl.expect
import com.nexustools.knode.jest.dsl.jestSuite
import java.io.File
import java.nio.file.Files

@JestSuite
val kphpComposerCoverageTestSuite: JestSuiteNode = jestSuite("KphpComposerCoverageTestSuite") {
    describe("KphpComposerFrontendProvider single-file, empty, and index.php + PSR-4 autoload branches") {
        it("returns empty list for composer package with no PHP files and false for non-composer directories") {
            val dir = Files.createTempDirectory("kphp_comp_empty").toFile()
            try {
                val provider = KphpComposerFrontendProvider()
                expect(provider.canCompileDirectory(dir)).toBe(false)
                File(dir, "composer.json").writeText("""{"name": "acme/empty"}""", Charsets.UTF_8)
                expect(provider.canCompileDirectory(dir)).toBe(true)
                expect(provider.compileLibrary(dir, "com.acme.empty").isEmpty()).toBe(true)
            } finally {
                dir.deleteRecursively()
            }
        }

        it("compiles single-file composer package and explicit index.php plus remaining PSR-4 classes") {
            val singleDir = Files.createTempDirectory("kphp_comp_single").toFile()
            val multiDir = Files.createTempDirectory("kphp_comp_multi").toFile()
            try {
                File(singleDir, "composer.json").writeText(
                    """{"name": "acme/single-lib", "autoload": {"files": ["only.php"]}}""",
                    Charsets.UTF_8
                )
                File(singleDir, "only.php").writeText(
                    """
                    <?php
                    namespace Acme\Single;
                    function ping(): string { return "pong"; }
                    """.trimIndent(),
                    Charsets.UTF_8
                )
                val provider = KphpComposerFrontendProvider()
                val singleMods = provider.compileLibrary(singleDir, "com.acme.single")
                expect(singleMods.size).toBe(1)
                expect(singleMods[0].metadata["kphp.composerPackage"]).toBe("acme/single-lib")

                File(multiDir, "composer.json").writeText(
                    """
                    {
                      "name": "acme/hybrid-lib",
                      "autoload": {
                        "psr-4": { "Acme\\Hybrid\\": "src/" }
                      }
                    }
                    """.trimIndent(),
                    Charsets.UTF_8
                )
                val src = File(multiDir, "src").apply { mkdirs() }
                File(src, "index.php").writeText(
                    """
                    <?php
                    namespace Acme\Hybrid;
                    function entryFn(): int { return 10; }
                    """.trimIndent(),
                    Charsets.UTF_8
                )
                File(src, "ExtraTool.php").writeText(
                    """
                    <?php
                    namespace Acme\Hybrid;
                    class ExtraTool {
                        public function twice(int ${'$'}x): int { return ${'$'}x * 2; }
                    }
                    """.trimIndent(),
                    Charsets.UTF_8
                )
                val emitted = provider.emitWrappersAndBridge(
                    rootDir = multiDir,
                    basePackage = "com.acme.hybrid",
                    mode = DynamoWrapperMode.STANDALONE_AOT,
                    emitGenericUiBridge = false,
                    emitJavaWrappers = false,
                    outputDir = null
                )
                expect(emitted.keys.any { it.endsWith("ExtraTool.kt") }).toBe(true)
                expect(emitted.keys.any { it.endsWith("Bridge.kt") }).toBe(false)
                expect(emitted.keys.any { it.endsWith(".java") }).toBe(false)
            } finally {
                singleDir.deleteRecursively()
                multiDir.deleteRecursively()
            }
        }
    }
}

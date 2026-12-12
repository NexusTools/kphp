package com.nexustools.kphp.compiler

import com.nexustools.jitdynamo.wrapper.JvmClassWrapperFactory
import com.nexustools.knode.jest.dsl.JestSuite
import com.nexustools.knode.jest.dsl.JestSuiteNode
import com.nexustools.knode.jest.dsl.expect
import com.nexustools.knode.jest.dsl.jestSuite
import com.nexustools.kphp.runtime.PhpEngine
import com.nexustools.kphp.runtime.PhpValue
import java.io.ByteArrayInputStream
import java.util.jar.JarInputStream

@JestSuite
val jvmWrapperAndJarBundleTestSuite: JestSuiteNode = jestSuite("JvmWrapperAndJarBundleTestSuite") {
    describe("JVM runtime class wrapper proxy and runnable JAR emission") {
        val php = """
            <?php
            class PhpGreeter {
                public string ${'$'}prefix = "Hello, ";
                public function greet(string ${'$'}name): string {
                    return ${'$'}this->prefix . ${'$'}name . "!";
                }
            }
        """.trimIndent()

        it("wraps a compiled PHP class into a live JVM interface via JvmClassWrapperFactory") {
            val engine = PhpEngine()
            val compiler = KphpCompiler(engine = engine)
            val result = compiler.compileSource(
                php,
                filePath = "/app/PhpGreeter.php",
                overrideOptions = KphpCompilerOptions(enableNoopBypass = false)
            )
            try {
                val ctx = engine.createContext()
                result.execute(ctx)
                val controller = compiler.createClassController(result)
                val clsDecl = result.module.classes.first { it.name.endsWith("PhpGreeter") }
                val proxy = JvmClassWrapperFactory().wrapInterfaceOrClass(
                    PhpGreeterContract::class.java,
                    controller,
                    clsDecl
                )
                val reply = proxy.greet(PhpValue.PhpString.fromString("Nexus"))
                expect(reply.toString()).toBe("Hello, Nexus!")
            } finally {
                result.close()
            }
        }

        it("emits a valid JAR archive containing compiled .class bytecode and manifest") {
            val compiler = KphpCompiler(engine = PhpEngine())
            val bundle = compiler.emitBundle(
                source = php,
                outputPath = "",
                filePath = "/app/PhpGreeter.php",
                overrideOptions = KphpCompilerOptions(
                    enableNoopBypass = false,
                    bundleTarget = KphpBundleTarget.JAR,
                    moduleName = "GreeterApp"
                )
            )
            expect(bundle.target).toBe(KphpBundleTarget.JAR)
            val jarBytes = bundle.binaryEntries["GreeterApp.jar"]
            expect(jarBytes != null).toBe(true)
            val entryNames = mutableListOf<String>()
            JarInputStream(ByteArrayInputStream(jarBytes!!)).use { jis ->
                expect(jis.manifest != null).toBe(true)
                var entry = jis.nextJarEntry
                while (entry != null) {
                    entryNames.add(entry.name)
                    entry = jis.nextJarEntry
                }
            }
            expect(entryNames.any { it.endsWith(".class") }).toBe(true)
            expect(entryNames.contains("META-INF/kphp-bundle.properties")).toBe(true)
        }
    }
}

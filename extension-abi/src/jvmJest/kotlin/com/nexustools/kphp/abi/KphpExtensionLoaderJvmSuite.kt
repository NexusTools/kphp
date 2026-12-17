package com.nexustools.kphp.abi

import com.nexustools.knode.jest.dsl.JestSuite
import com.nexustools.knode.jest.dsl.JestSuiteNode
import com.nexustools.knode.jest.dsl.expect
import com.nexustools.knode.jest.dsl.jestSuite
import java.io.File
import java.nio.file.Files
import java.util.jar.JarEntry
import java.util.jar.JarOutputStream

@JestSuite
val kphpExtensionLoaderJvmSuite: JestSuiteNode = jestSuite("KphpExtensionLoaderJvmSuite") {
    describe("JVM URLClassLoader & ServiceLoader dynamic extension loading") {
        it("loads providers by entryClassName and ServiceLoader and handles all error cases") {
            val tempDir = Files.createTempDirectory("kphp_abi_jvm_").toFile()
            try {
                val emptyJar = File(tempDir, "empty.jar")
                JarOutputStream(emptyJar.outputStream()).use { jos ->
                    jos.putNextEntry(JarEntry("META-INF/MANIFEST.MF"))
                    jos.write("Manifest-Version: 1.0\n".toByteArray(Charsets.UTF_8))
                    jos.closeEntry()
                }

                // 1. Empty JAR with no ServiceLoader entries
                var emptyThrew = false
                try {
                    KphpExtensionLoader.loadDynamicLibrary(
                        path = emptyJar.absolutePath,
                        extensionName = "missing",
                        registrar = KphpInMemoryExtensionRegistrar()
                    )
                } catch (e: KphpExtensionLoadException) {
                    emptyThrew = e.message?.contains("No KphpExtensionProvider") == true
                }
                expect(emptyThrew).toBe(true)

                // 2. Non-provider entryClassName
                var nonProviderThrew = false
                try {
                    KphpExtensionLoader.loadDynamicLibrary(
                        path = emptyJar.absolutePath,
                        extensionName = "bad",
                        registrar = KphpInMemoryExtensionRegistrar(),
                        entryClassName = "java.lang.String"
                    )
                } catch (e: KphpExtensionLoadException) {
                    nonProviderThrew = e.message?.contains("does not implement KphpExtensionProvider") == true
                }
                expect(nonProviderThrew).toBe(true)

                // 3. Missing entryClassName wraps ClassNotFoundException
                var missingClassThrew = false
                try {
                    KphpExtensionLoader.loadDynamicLibrary(
                        path = emptyJar.absolutePath,
                        extensionName = "bad",
                        registrar = KphpInMemoryExtensionRegistrar(),
                        entryClassName = "com.example.NoSuchExtensionProvider"
                    )
                } catch (e: KphpExtensionLoadException) {
                    missingClassThrew = e.message?.contains("Failed to load JVM extension") == true
                }
                expect(missingClassThrew).toBe(true)

                // 4. Valid entryClassName
                val regDirect = KphpInMemoryExtensionRegistrar()
                val loadedDirect = KphpExtensionLoader.loadDynamicLibrary(
                    path = emptyJar.absolutePath,
                    extensionName = "other_name",
                    registrar = regDirect,
                    entryClassName = JvmTestAlphaProvider::class.java.name
                )
                expect(loadedDirect.descriptor.name).toBe("jvm_alpha")
                expect(regDirect.constants["JVM_ALPHA"]).toEqual(KphpAbiValue.Str("ok"))
                loadedDirect.close()

                // 5. ServiceLoader JAR with multiple providers
                val multiJar = File(tempDir, "multi.jar")
                JarOutputStream(multiJar.outputStream()).use { jos ->
                    jos.putNextEntry(JarEntry("META-INF/services/com.nexustools.kphp.abi.KphpExtensionProvider"))
                    val svc = "${JvmTestAlphaProvider::class.java.name}\n${JvmTestBetaProvider::class.java.name}\n"
                    jos.write(svc.toByteArray(Charsets.UTF_8))
                    jos.closeEntry()
                }
                val regSvc = KphpInMemoryExtensionRegistrar()
                val loadedBeta = KphpExtensionLoader.loadDynamicLibrary(
                    path = multiJar.absolutePath,
                    extensionName = "jvm_beta",
                    registrar = regSvc
                )
                expect(loadedBeta.descriptor.name).toBe("jvm_beta")
                expect(regSvc.constants["JVM_BETA"]).toEqual(KphpAbiValue.Str("ok"))
                loadedBeta.close()

                // 6. Multi-provider ServiceLoader JAR with non-matching extensionName
                var notFoundThrew = false
                try {
                    KphpExtensionLoader.loadDynamicLibrary(
                        path = multiJar.absolutePath,
                        extensionName = "jvm_gamma",
                        registrar = KphpInMemoryExtensionRegistrar()
                    )
                } catch (e: KphpExtensionLoadException) {
                    notFoundThrew = e.message?.contains("not found in") == true
                }
                expect(notFoundThrew).toBe(true)
            } finally {
                tempDir.deleteRecursively()
            }
        }
    }
}

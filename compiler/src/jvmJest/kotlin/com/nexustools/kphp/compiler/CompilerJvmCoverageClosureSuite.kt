package com.nexustools.kphp.compiler

import com.nexustools.jitdynamo.ir.DynamoEnumDecl
import com.nexustools.jitdynamo.ir.DynamoEnumEntryDecl
import com.nexustools.jitdynamo.ir.DynamoFormatTemplateKind
import com.nexustools.jitdynamo.ir.DynamoIrBuilder
import com.nexustools.jitdynamo.ir.DynamoMethodDecl
import com.nexustools.jitdynamo.ir.DynamoModule
import com.nexustools.jitdynamo.ir.DynamoNamespaceDecl
import com.nexustools.jitdynamo.ir.DynamoRegexDescriptor
import com.nexustools.jitdynamo.ir.DynamoRegexDialect
import com.nexustools.jitdynamo.ir.DynamoType
import com.nexustools.jitdynamo.ir.opt.DynamoOptimizationLevel
import com.nexustools.jitdynamo.jvm.JvmDynamoEngine
import com.nexustools.jitdynamo.spi.DynamoExecutionTier
import com.nexustools.jitdynamo.spi.DynamoTieringPolicy
import com.nexustools.knode.jest.dsl.JestSuite
import com.nexustools.knode.jest.dsl.JestSuiteNode
import com.nexustools.knode.jest.dsl.expect
import com.nexustools.knode.jest.dsl.jestSuite
import com.nexustools.kphp.runtime.PhpEngine
import com.nexustools.kphp.runtime.PhpValue
import java.io.File
import java.net.URLClassLoader
import java.nio.file.Files
import java.nio.file.attribute.FileTime
import java.util.jar.JarInputStream

@JestSuite
val compilerJvmCoverageClosureSuite: JestSuiteNode = jestSuite("CompilerJvmCoverageClosureSuite") {
    describe("KphpStandaloneJarRewriter and KphpCompilerBackend emitBundle across JAR, KOTLIN_WRAPPERS, JAVA_WRAPPERS, and NATIVE_EXECUTABLE") {
        it("rewrites CONST_BYTES, LOAD_PRECOMPILED_OBJECT, LOAD_FORMAT_TEMPLATE, LOAD_PRECOMPILED_REGEX, enums, and namespaces and runs via JvmDynamoEngine") {
            val b = DynamoIrBuilder(id = "__kphp_module_init", name = "__kphp_module_init", params = emptyList(), returnType = DynamoType.Dynamic)
            b.createBlock("entry")
            val rBytes = b.allocReg(DynamoType.Dynamic).also { b.constBytes(it, byteArrayOf(0x48, 0x69)) }
            val rFmt = b.allocReg(DynamoType.Dynamic).also {
                b.loadFormatTemplate(it, KphpFormatTemplateParser.buildDescriptor(DynamoFormatTemplateKind.SPRINTF, "%s:%d"))
            }
            val rRx = b.allocReg(DynamoType.Dynamic).also {
                b.loadPrecompiledRegex(it, DynamoRegexDescriptor("abc", "i", DynamoRegexDialect.PCRE, '/'))
            }
            val rObj = b.allocReg(DynamoType.Dynamic).also {
                b.loadPrecompiledObject(it, KphpArtifactKinds.precompiledStringDescriptor("pre"))
            }
            b.callDirect(b.allocReg(DynamoType.Dynamic), KphpIntrinsicOp.ECHO_BYTES.symbol, intArrayOf(rBytes))
            b.ret(rObj)
            val initFn = b.build()

            val nestedChild = DynamoIrBuilder(id = "nested_child", name = "nested_child", params = emptyList(), returnType = DynamoType.Dynamic).apply {
                createBlock("entry")
                val r = allocReg(DynamoType.Dynamic).also { constBytes(it, byteArrayOf(0x41)) }
                ret(r)
            }.build()
            val parentWithNested = DynamoIrBuilder(id = "parent_fn", name = "parent_fn", params = emptyList(), returnType = DynamoType.Dynamic).apply {
                addNestedFunction(nestedChild)
                createBlock("entry")
                ret(allocReg(DynamoType.Dynamic).also { constNull(it) })
            }.build()
            val plainMethodFn = DynamoIrBuilder(id = "plain_m", name = "plain_m", params = emptyList(), returnType = DynamoType.Void).apply {
                createBlock("entry")
                retVoid()
            }.build()

            val mod = DynamoModule(
                name = "RewriteMod",
                packageName = "com.rewrite.test",
                topLevelInit = initFn,
                functions = listOf(parentWithNested),
                enums = listOf(
                    DynamoEnumDecl(
                        name = "RewEnum",
                        packageName = "com.rewrite.test",
                        entries = listOf(DynamoEnumEntryDecl("One")),
                        methods = listOf(DynamoMethodDecl(name = "m", function = plainMethodFn)),
                        staticMethods = listOf(DynamoMethodDecl(name = "sm", function = parentWithNested))
                    )
                ),
                namespaces = listOf(
                    DynamoNamespaceDecl(
                        name = "sub",
                        functions = listOf(parentWithNested)
                    )
                )
            )

            expect(KphpStandaloneJarRewriter.needsRewrite(mod)).toBe(true)
            val rewritten = KphpStandaloneJarRewriter.rewrite(mod)
            expect(KphpStandaloneJarRewriter.needsRewrite(rewritten)).toBe(false)

            val engine = PhpEngine()
            engine.createContext().use { ctx ->
                val hooks = KphpDynamoRuntimeHooks(ctx)
                JvmDynamoEngine(
                    policy = DynamoTieringPolicy(allowInterpreterFallback = false, forceTier = DynamoExecutionTier.JVM_BYTECODE),
                    optimizationLevel = DynamoOptimizationLevel.O0
                ).compileModule(rewritten, hooks).use { compiled ->
                    hooks.compiledModule = compiled
                    val retVal = hooks.toPhpValue(compiled.executeTopLevelInit())
                    expect(ctx.outputText).toBe("Hi")
                    expect(retVal.toPhpString(ctx)).toBe("pre")
                }
            }
            engine.close()
        }

        it("emits JAR, KOTLIN_WRAPPERS, and JAVA_WRAPPERS across O0..O3, rejects NATIVE_EXECUTABLE and NUL paths, and loads JAR via URLClassLoader") {
            val tmpDir = Files.createTempDirectory("kphp-backend-cov").toFile()
            try {
                val phpFile = File(tmpDir, "app.php").apply {
                    writeText(
                        """
                        <?php
                        class JarService {
                            public function greet(string ${'$'}who): string {
                                return sprintf("Hello,%s", ${'$'}who);
                            }
                        }
                        echo (new JarService())->greet("JAR");
                        """.trimIndent(),
                        Charsets.UTF_8
                    )
                }

                val engine = PhpEngine()
                val compiler = KphpCompiler(engine = engine)

                // emitFileBundle -> JAR directory output
                val jarOutDir = File(tmpDir, "jar-dir")
                val jarArt = compiler.emitFileBundle(
                    entryFilePath = phpFile.absolutePath,
                    outputPath = jarOutDir.absolutePath,
                    overrideOptions = KphpCompilerOptions(
                        bundleTarget = KphpBundleTarget.JAR,
                        moduleName = "FileBundleApp",
                        optimizationLevel = DynamoOptimizationLevel.O2
                    )
                )
                val emittedJar = File(jarOutDir, "FileBundleApp.jar")
                expect(emittedJar.isFile).toBe(true)
                expect(jarArt.mainClassName != null).toBe(true)
                JarInputStream(emittedJar.inputStream()).use { jis ->
                    expect(jis.manifest?.mainAttributes?.getValue("Kphp-Module")).toBe("FileBundleApp")
                }
                URLClassLoader(arrayOf(emittedJar.toURI().toURL())).use { cl ->
                    val mainCls = cl.loadClass(jarArt.mainClassName!!)
                    expect(mainCls.name).toBe(jarArt.mainClassName)
                }

                // emitBundle -> explicit .jar file path with INTERPRETER-compiled module (recompiles for JAR)
                val directJarFile = File(tmpDir, "sub/custom.jar")
                compiler.emitBundle(
                    source = "<?php echo 'interp-jar';",
                    outputPath = directJarFile.absolutePath,
                    filePath = "/app/interp.php",
                    overrideOptions = KphpCompilerOptions(
                        tier = DynamoExecutionTier.INTERPRETER,
                        bundleTarget = KphpBundleTarget.JAR,
                        optimizationLevel = DynamoOptimizationLevel.O1
                    )
                )
                expect(directJarFile.isFile).toBe(true)

                // emitBundle -> KOTLIN_WRAPPERS & JAVA_WRAPPERS into directory + NUL rejection
                val ktDir = File(tmpDir, "kt-wrap")
                val ktArt = compiler.emitBundle(
                    source = phpFile.readText(Charsets.UTF_8),
                    outputPath = ktDir.absolutePath,
                    filePath = phpFile.absolutePath,
                    overrideOptions = KphpCompilerOptions(
                        bundleTarget = KphpBundleTarget.KOTLIN_WRAPPERS,
                        optimizationLevel = DynamoOptimizationLevel.O0
                    )
                )
                expect(ktArt.textSources.keys.any { it.endsWith(".kt") }).toBe(true)
                expect(ktDir.walkTopDown().any { it.name.endsWith(".kt") }).toBe(true)

                val javaDir = File(tmpDir, "java-wrap")
                val javaArt = compiler.emitBundle(
                    source = phpFile.readText(Charsets.UTF_8),
                    outputPath = javaDir.absolutePath,
                    filePath = phpFile.absolutePath,
                    overrideOptions = KphpCompilerOptions(
                        bundleTarget = KphpBundleTarget.JAVA_WRAPPERS,
                        optimizationLevel = DynamoOptimizationLevel.O3
                    )
                )
                expect(javaArt.textSources.keys.any { it.endsWith(".java") }).toBe(true)
                expect(javaDir.walkTopDown().any { it.name.endsWith(".java") }).toBe(true)

                var nulErr = false
                try {
                    compiler.emitBundle(
                        source = "<?php echo 1;",
                        outputPath = "bad\u0000dir",
                        overrideOptions = KphpCompilerOptions(bundleTarget = KphpBundleTarget.KOTLIN_WRAPPERS)
                    )
                } catch (_: IllegalArgumentException) {
                    nulErr = true
                }
                expect(nulErr).toBe(true)

                var nativeErr = false
                try {
                    compiler.emitBundle(
                        source = "<?php echo 1;",
                        outputPath = "",
                        overrideOptions = KphpCompilerOptions(bundleTarget = KphpBundleTarget.NATIVE_EXECUTABLE)
                    )
                } catch (_: UnsupportedOperationException) {
                    nativeErr = true
                }
                expect(nativeErr).toBe(true)
                engine.close()
            } finally {
                tmpDir.deleteRecursively()
            }
        }
    }

    describe("KphpClassLoaderHandle lifecycle, @ephemeral# eviction, and disk-stat Stage-1/Stage-2 cache validation") {
        it("manages module counts, eviction, file invalidation, INTERPRETER/NATIVE_JIT tiers, and closed-handle errors") {
            val engine = PhpEngine()
            val b = DynamoIrBuilder(id = "__kphp_module_init", name = "__kphp_module_init", params = emptyList(), returnType = DynamoType.Dynamic).apply {
                createBlock("entry")
                ret(allocReg(DynamoType.Dynamic).also { constI64(it, 7L) })
            }.build()
            val mod = DynamoModule(name = "HandleMod", packageName = "com.handle", sourceFile = "/app/handle.php", topLevelInit = b)

            engine.createContext().use { ctx ->
                val hooks = KphpDynamoRuntimeHooks(ctx)

                // NATIVE_JIT with allowInterpreterFallback=false throws
                val strictNativeHandle = KphpClassLoaderHandle(
                    engine = engine,
                    options = KphpCompilerOptions(tier = DynamoExecutionTier.NATIVE_JIT, allowInterpreterFallback = false),
                    optimizationBundle = KphpOptimizationBundle.collect(engine, KphpCompilerOptions(), KphpEngineExtensionRegistrar(engine))
                )
                var nativeRejected = false
                try {
                    strictNativeHandle.compileModule(mod, hooks, "k1")
                } catch (_: UnsupportedOperationException) {
                    nativeRejected = true
                }
                expect(nativeRejected).toBe(true)
                strictNativeHandle.close()

                // NATIVE_JIT with allowInterpreterFallback=true falls back to interpreter
                val fbHandle = KphpClassLoaderHandle(
                    engine = engine,
                    options = KphpCompilerOptions(tier = DynamoExecutionTier.NATIVE_JIT, allowInterpreterFallback = true),
                    optimizationBundle = KphpOptimizationBundle.collect(engine, KphpCompilerOptions(), KphpEngineExtensionRegistrar(engine))
                )
                fbHandle.compileModule(mod, hooks, "fb1")
                expect(fbHandle.activeModuleCount()).toBe(1)
                expect(fbHandle.evictModule("fb1")).toBe(true)
                expect(fbHandle.activeModuleCount()).toBe(0)
                fbHandle.compileModule(mod, hooks, "fb2")
                expect(fbHandle.invalidateFile("/app/handle.php")).toBe(1)
                fbHandle.close()
                fbHandle.close() // idempotent

                var closedErr = false
                try {
                    fbHandle.compileModule(mod, hooks, "after_close")
                } catch (_: IllegalStateException) {
                    closedErr = true
                }
                expect(closedErr).toBe(true)
            }

            // Ephemeral @ephemeral# eviction on context close
            val compiler = KphpCompiler(engine = engine)
            val ctx2 = engine.createContext()
            val ephemRes = compiler.compileSource(
                source = "<?php echo 'ephem';",
                filePath = "<inline>",
                contextTemplate = ctx2
            )
            ephemRes.execute(ctx2)
            expect(ctx2.outputText).toBe("ephem")
            ctx2.close()
            ephemRes.close()
            engine.close()
        }

        it("covers Stage-1 optimizeStage2=false disk caching, mtime-only touch refresh, and deleted file invalidation") {
            val tmpDir = Files.createTempDirectory("kphp-disk-stat-cov").toFile()
            try {
                val entry = File(tmpDir, "s1.php").apply {
                    writeText("<?php echo 's1-val';", Charsets.UTF_8)
                }
                val engine = PhpEngine()
                val compiler = KphpCompiler(
                    engine = engine,
                    options = KphpCompilerOptions(optimizeStage2 = false)
                )

                val r1 = compiler.compileFile(entry.absolutePath)
                engine.createContext().use { ctx ->
                    r1.execute(ctx)
                    expect(ctx.outputText).toBe("s1-val")
                }

                // Touch mtime without changing content -> PhpPerFileIrCache matchesContent refreshes entry
                val nextTime = FileTime.fromMillis(System.currentTimeMillis() + 5000L)
                Files.setLastModifiedTime(entry.toPath(), nextTime)
                val cachedEntry = compiler.perFileCache.getIfFresh(entry.absolutePath, compiler.perFileCache.peek(entry.absolutePath)!!.stage1Signature)
                expect(cachedEntry != null).toBe(true)

                // Signature mismatch evicts entry
                expect(compiler.perFileCache.getIfFresh(entry.absolutePath, "wrong-sig")).toBeNull()

                // Re-populate Stage-1 perFileCache (using fresh wholeProgramCache) then delete file -> stat == null evicts entry
                val r2 = compiler.compileFile(
                    entry.absolutePath,
                    overrideOptions = KphpCompilerOptions(
                        optimizeStage2 = false,
                        wholeProgramCache = PhpWholeProgramCache(compiler.perFileCache)
                    )
                )
                expect(r2 !== r1).toBe(true)
                entry.delete()
                expect(compiler.perFileCache.getIfFresh(entry.absolutePath, compiler.perFileCache.peek(entry.absolutePath)!!.stage1Signature)).toBeNull()

                engine.close()
            } finally {
                tmpDir.deleteRecursively()
            }
        }
    }
}

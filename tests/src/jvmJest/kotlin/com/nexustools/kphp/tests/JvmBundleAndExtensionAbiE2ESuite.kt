package com.nexustools.kphp.tests

import com.nexustools.jitdynamo.ir.DynamoFunctionDecl
import com.nexustools.jitdynamo.ir.DynamoIrBuilder
import com.nexustools.jitdynamo.ir.DynamoModule
import com.nexustools.jitdynamo.ir.DynamoType
import com.nexustools.jitdynamo.jvm.JvmHooksContext
import com.nexustools.jitdynamo.spi.DynamoCompiledFunction
import com.nexustools.jitdynamo.spi.DynamoCompiledModule
import com.nexustools.jitdynamo.spi.DynamoExecutionTier
import com.nexustools.jitdynamo.spi.DynamoPolymorphicIC
import com.nexustools.knode.jest.dsl.JestSuite
import com.nexustools.knode.jest.dsl.JestSuiteNode
import com.nexustools.knode.jest.dsl.expect
import com.nexustools.knode.jest.dsl.jestSuite
import com.nexustools.kphp.abi.KphpExtensionProvider
import com.nexustools.kphp.compiler.KphpBundleTarget
import com.nexustools.kphp.compiler.KphpCompiler
import com.nexustools.kphp.compiler.KphpCompilerOptions
import com.nexustools.kphp.compiler.KphpDynamoRuntimeHooks
import com.nexustools.kphp.optimizer.PhpFileLoader
import com.nexustools.kphp.runtime.PhpEngine
import java.io.File
import java.net.URLClassLoader
import java.nio.file.Files
import java.util.jar.JarEntry
import java.util.jar.JarInputStream
import java.util.jar.JarOutputStream
import javax.tools.ToolProvider

@JestSuite
val jvmBundleAndExtensionAbiE2ESuite: JestSuiteNode = jestSuite("JvmBundleAndExtensionAbiE2ESuite") {
    describe("JVM Single JAR Bundle Emission & Direct Bytecode Execution without Re-parsing") {
        it("emits a Stage 2 runnable JAR and executes its compiled .class bytecode via URLClassLoader") {
            val tempDir = Files.createTempDirectory("kphp_jvm_jar_e2e_").toFile()
            try {
                val files = mapOf(
                    "/bundle/helper.php" to """
                        <?php
                        function bundleCompute(int ${'$'}x): int {
                            return ${'$'}x * 3 + 7;
                        }
                    """.trimIndent(),
                    "/bundle/main.php" to """
                        <?php
                        require_once __DIR__ . '/helper.php';
                        echo 'jar-exec:' . bundleCompute(10);
                    """.trimIndent()
                )
                val loader = PhpFileLoader.inMemory(files)
                val outJar = File(tempDir, "BundledPhpApp.jar")
                val compiler = KphpCompiler(
                    engine = PhpEngine(),
                    options = KphpCompilerOptions(
                        tier = DynamoExecutionTier.JVM_BYTECODE,
                        allowInterpreterFallback = false,
                        optimizeStage2 = true,
                        bundleTarget = KphpBundleTarget.JAR,
                        moduleName = "BundledPhpApp",
                        packageName = "com.example.kphpbundle",
                        fileLoader = loader
                    )
                )
                val bundle = compiler.emitFileBundle(
                    entryFilePath = "/bundle/main.php",
                    outputPath = outJar.absolutePath,
                    fileLoader = loader
                )
                expect(bundle.target).toBe(KphpBundleTarget.JAR)
                expect(outJar.isFile).toBe(true)
                val mainClassName = bundle.mainClassName!!
                expect(mainClassName.isNotEmpty()).toBe(true)

                val jarEntries = mutableListOf<String>()
                JarInputStream(outJar.inputStream()).use { jis ->
                    expect(jis.manifest != null).toBe(true)
                    var entry = jis.nextJarEntry
                    while (entry != null) {
                        jarEntries.add(entry.name)
                        entry = jis.nextJarEntry
                    }
                }
                expect(jarEntries.contains("META-INF/kphp-bundle.properties")).toBe(true)
                expect(jarEntries.any { it.endsWith(".class") }).toBe(true)

                // Load and execute directly from the emitted JAR without parsing any PHP source
                val freshEngine = PhpEngine()
                val freshCtx = freshEngine.createContext()
                val freshHooks = KphpDynamoRuntimeHooks(freshCtx)
                URLClassLoader(arrayOf(outJar.toURI().toURL()), PhpEngine::class.java.classLoader).use { cl ->
                    val mainCls = Class.forName(mainClassName, true, cl)
                    val dummyDecl = DynamoIrBuilder("jar_entry", "jar_entry", returnType = DynamoType.Dynamic).apply {
                        createBlock("entry")
                        val r = allocReg(DynamoType.Dynamic)
                        constNull(r)
                        ret(r)
                    }.build()
                    val dummyModule = DynamoModule("BundledPhpApp", "com.example.kphpbundle", "<jar>", topLevelInit = dummyDecl)
                    val methodsMap = mainCls.methods.associateBy { it.name.lowercase() }
                    val jarModuleAdapter = object : DynamoCompiledModule {
                        override val declaration: DynamoModule = dummyModule
                        override val tier: DynamoExecutionTier = DynamoExecutionTier.JVM_BYTECODE
                        override val functions: Map<String, DynamoCompiledFunction> = emptyMap()
                        override fun getFunction(idOrName: String): DynamoCompiledFunction? {
                            val method = methodsMap[idOrName.lowercase()] ?: return null
                            return object : DynamoCompiledFunction {
                                override val declaration: DynamoFunctionDecl = dummyDecl
                                override val tier: DynamoExecutionTier = DynamoExecutionTier.JVM_BYTECODE
                                override val invocationCount: Long = 0L
                                override val backEdgeCount: Long = 0L
                                override val icSlots: List<DynamoPolymorphicIC> = emptyList()
                                override fun invoke(args: Array<Any?>, receiver: Any?): Any? =
                                    JvmHooksContext.withHooks(freshHooks) { method.invoke(null, *args) }
                            }
                        }
                        override fun invokeFunction(idOrName: String, args: Array<Any?>, receiver: Any?): Any? =
                            getFunction(idOrName)?.invoke(args, receiver)
                                ?: throw NoSuchElementException("Function '$idOrName' not found in JAR")
                        override fun executeTopLevelInit(): Any? =
                            getFunction("__topLevelInit")?.invoke(emptyArray(), null)
                    }
                    freshHooks.compiledModule = jarModuleAdapter
                    val initMethod = mainCls.getMethod("__topLevelInit")
                    JvmHooksContext.withHooks(freshHooks) {
                        initMethod.invoke(null)
                    }
                }
                expect(freshCtx.outputText).toBe("jar-exec:37")
            } finally {
                tempDir.deleteRecursively()
            }
        }
    }

    describe("JVM ServiceLoader Consumer JAR Extension ABI E2E") {
        it("compiles a Java KphpExtensionProvider into a JAR, loads it via ServiceLoader, and calls it from JVM bytecode PHP") {
            val tempDir = Files.createTempDirectory("kphp_jvm_ext_abi_").toFile()
            try {
                val srcDir = File(tempDir, "src/com/example/kphpext").apply { mkdirs() }
                val classesDir = File(tempDir, "classes").apply { mkdirs() }
                val javaFile = File(srcDir, "ConsumerJvmExtension.java")
                javaFile.writeText(
                    """
                    package com.example.kphpext;

                    import com.nexustools.kphp.abi.KphpAbiCallContext;
                    import com.nexustools.kphp.abi.KphpAbiValue;
                    import com.nexustools.kphp.abi.KphpExtensionAbiVersion;
                    import com.nexustools.kphp.abi.KphpExtensionDescriptor;
                    import com.nexustools.kphp.abi.KphpExtensionProvider;
                    import com.nexustools.kphp.abi.KphpExtensionRegistrar;
                    import java.util.Collections;
                    import java.util.List;

                    public final class ConsumerJvmExtension implements KphpExtensionProvider {
                        private final KphpExtensionDescriptor descriptor = new KphpExtensionDescriptor(
                            "consumer_jvm_ext",
                            "1.2.0",
                            KphpExtensionAbiVersion.ABI_VERSION,
                            "Consumer ServiceLoader JVM extension",
                            Collections.<String>emptyList()
                        );

                        @Override
                        public KphpExtensionDescriptor getDescriptor() {
                            return descriptor;
                        }

                        @Override
                        public void register(KphpExtensionRegistrar registrar) {
                            registrar.registerExtensionMetadata(descriptor);
                            registrar.registerConstantString("CONSUMER_JVM_TAG", "jar-serviceloader-ok");
                            registrar.registerConstantInt("CONSUMER_JVM_FACTOR", 12L);
                            registrar.registerIniDefault("consumer_jvm.mode", "enabled");
                            registrar.registerFunction("consumer_jvm_greet", null, (ctx, args) -> {
                                String who = args.isEmpty() ? "world" : args.get(0).asString();
                                long mult = args.size() > 1 ? args.get(1).asLong() : 1L;
                                ctx.log(0, "consumer_jvm_greet:" + who);
                                return new KphpAbiValue.Str("jvm-hi:" + who + ":" + (mult * 12L));
                            });
                        }
                    }
                    """.trimIndent(),
                    Charsets.UTF_8
                )

                val classpathParts = linkedSetOf<String>()
                classpathParts.addAll(System.getProperty("java.class.path").split(File.pathSeparator).filter { it.isNotBlank() })
                listOf(
                    KphpExtensionProvider::class.java,
                    Function2::class.java,
                    com.nexustools.kphp.optimizer.PhpAstOptFun::class.java
                ).forEach { cls ->
                    cls.protectionDomain?.codeSource?.location?.toURI()?.let { uri ->
                        classpathParts.add(File(uri).absolutePath)
                    }
                }
                val javac = ToolProvider.getSystemJavaCompiler()
                expect(javac != null).toBe(true)
                val errStream = java.io.ByteArrayOutputStream()
                val rc = javac!!.run(
                    null,
                    null,
                    errStream,
                    "-classpath",
                    classpathParts.joinToString(File.pathSeparator),
                    "-d",
                    classesDir.absolutePath,
                    javaFile.absolutePath
                )
                if (rc != 0) {
                    throw AssertionError("javac failed ($rc): ${errStream.toString(Charsets.UTF_8.name())}")
                }
                expect(rc).toBe(0)

                val extJar = File(tempDir, "consumer-jvm-ext.jar")
                JarOutputStream(extJar.outputStream()).use { jos ->
                    classesDir.walkTopDown().filter { it.isFile }.forEach { clsFile ->
                        val rel = clsFile.relativeTo(classesDir).invariantSeparatorsPath
                        jos.putNextEntry(JarEntry(rel))
                        jos.write(clsFile.readBytes())
                        jos.closeEntry()
                    }
                    jos.putNextEntry(JarEntry("META-INF/services/com.nexustools.kphp.abi.KphpExtensionProvider"))
                    jos.write("com.example.kphpext.ConsumerJvmExtension\n".toByteArray(Charsets.UTF_8))
                    jos.closeEntry()
                }

                val engine = PhpEngine()
                val compiler = KphpCompiler(
                    engine = engine,
                    options = KphpCompilerOptions(
                        tier = DynamoExecutionTier.JVM_BYTECODE,
                        allowInterpreterFallback = false
                    )
                )
                val loaded = compiler.loadDynamicExtension(
                    path = extJar.absolutePath,
                    extensionName = "consumer_jvm_ext"
                )
                expect(loaded.descriptor.name).toBe("consumer_jvm_ext")
                expect(loaded.isLoaded).toBe(true)

                val php = """
                    <?php
                    echo implode('|', [
                        extension_loaded('consumer_jvm_ext') ? 'ext-yes' : 'ext-no',
                        CONSUMER_JVM_TAG,
                        CONSUMER_JVM_FACTOR,
                        ini_get('consumer_jvm.mode'),
                        consumer_jvm_greet('Nexus', 3),
                    ]);
                """.trimIndent()
                val compiled = compiler.compileSource(php, filePath = "/app/jvm_ext_e2e.php")
                try {
                    expect(compiled.tier).toBe(DynamoExecutionTier.JVM_BYTECODE)
                    val ctx = engine.createContext()
                    compiled.execute(ctx)
                    expect(ctx.outputText).toBe("ext-yes|jar-serviceloader-ok|12|enabled|jvm-hi:Nexus:36")
                } finally {
                    compiled.close()
                    compiler.registrar.shutdownAll()
                }
                expect(loaded.isLoaded).toBe(false)
            } finally {
                tempDir.deleteRecursively()
            }
        }
    }
}

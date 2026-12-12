package com.nexustools.kphp.tests

import com.nexustools.knode.jest.dsl.JestSuite
import com.nexustools.knode.jest.dsl.JestSuiteNode
import com.nexustools.knode.jest.dsl.expect
import com.nexustools.knode.jest.dsl.jestSuite
import com.nexustools.kphp.abi.KphpAbiCallContext
import com.nexustools.kphp.abi.KphpAbiValue
import com.nexustools.kphp.abi.KphpExtensionAbiMismatchException
import com.nexustools.kphp.abi.KphpExtensionAbiVersion
import com.nexustools.kphp.abi.KphpExtensionDescriptor
import com.nexustools.kphp.abi.KphpExtensionProvider
import com.nexustools.kphp.abi.KphpExtensionRegistrar
import com.nexustools.kphp.compiler.KphpCompiler
import com.nexustools.kphp.compiler.KphpCompilerOptions
import com.nexustools.kphp.optimizer.PhpCompileTimeValue
import com.nexustools.kphp.optimizer.PhpOptResult
import com.nexustools.kphp.runtime.PhpEngine

@JestSuite
val extensionAbiE2ESuite: JestSuiteNode = jestSuite("ExtensionAbiE2ESuite") {
    describe("Portable KphpExtensionProvider registration, AST optfun folding, and ABI safety across all tiers") {
        it("registers consumer KphpExtensionProvider constants, functions, INI defaults, and shutdown hooks into compiled PHP") {
            for (tier in KphpCompiler.supportedTiers()) {
                var shutdownInvoked = false
                val engine = PhpEngine()
                val compiler = KphpCompiler(
                    engine = engine,
                    options = KphpCompilerOptions(
                        tier = tier,
                        allowInterpreterFallback = false
                    )
                )
                val provider = object : KphpExtensionProvider {
                    override val descriptor: KphpExtensionDescriptor = KphpExtensionDescriptor(
                        name = "portable_consumer",
                        version = "1.4.0",
                        description = "Portable consumer ABI extension"
                    )

                    override fun register(registrar: KphpExtensionRegistrar) {
                        registrar.registerExtensionMetadata(descriptor)
                        registrar.registerConstantString("PORTABLE_TAG", "abi-v1")
                        registrar.registerConstantInt("PORTABLE_LIMIT", 100L)
                        registrar.registerIniDefault("portable.mode", "strict")
                        registrar.registerFunction(
                            name = "portable_double_plus",
                            astOptimizer = { _, args ->
                                val n = (args.getOrNull(0) as? PhpCompileTimeValue.IntVal)?.value
                                    ?: return@registerFunction PhpOptResult.Leave
                                val bonus = (args.getOrNull(1) as? PhpCompileTimeValue.IntVal)?.value ?: 0L
                                PhpOptResult.Value(PhpCompileTimeValue.IntVal(n * 2L + bonus))
                            }
                        ) { ctx: KphpAbiCallContext, args: List<KphpAbiValue> ->
                            val n = args.getOrNull(0)?.asLong() ?: 0L
                            val bonus = args.getOrNull(1)?.asLong() ?: 0L
                            ctx.log(0, "portable_double_plus:$n,$bonus")
                            KphpAbiValue.IntVal(n * 2L + bonus)
                        }
                        registrar.registerShutdownHook {
                            shutdownInvoked = true
                        }
                    }
                }

                val loaded = compiler.registerExtension(provider)
                expect(loaded.isLoaded).toBe(true)

                val php = """
                    <?php
                    ${'$'}dyn = 15;
                    ${'$'}folded = portable_double_plus(10, 5);
                    ${'$'}runtime = portable_double_plus(${'$'}dyn, 3);
                    echo implode('|', [
                        extension_loaded('portable_consumer') ? 'loaded' : 'no',
                        PORTABLE_TAG,
                        PORTABLE_LIMIT,
                        ini_get('portable.mode'),
                        ${'$'}folded,
                        ${'$'}runtime,
                    ]);
                """.trimIndent()
                val compiled = compiler.compileSource(php, filePath = "/app/ext_abi.php")
                try {
                    expect(compiled.tier).toBe(tier)
                    val ctx = engine.createContext()
                    compiled.execute(ctx)
                    expect(ctx.outputText).toBe("loaded|abi-v1|100|strict|25|33")
                } finally {
                    compiled.close()
                    compiler.registrar.shutdownAll()
                }
                expect(shutdownInvoked).toBe(true)
            }
        }

        it("rejects mismatched consumer ABI versions deterministically") {
            val badProvider = object : KphpExtensionProvider {
                override val descriptor: KphpExtensionDescriptor = KphpExtensionDescriptor(
                    name = "bad_consumer",
                    abiVersion = KphpExtensionAbiVersion.ABI_VERSION + 7
                )

                override fun register(registrar: KphpExtensionRegistrar) {}
            }
            val compiler = KphpCompiler(PhpEngine())
            var threw = false
            try {
                compiler.registerExtension(badProvider)
            } catch (e: KphpExtensionAbiMismatchException) {
                threw = true
                expect(e.extensionName).toBe("bad_consumer")
            }
            expect(threw).toBe(true)
        }
    }
}

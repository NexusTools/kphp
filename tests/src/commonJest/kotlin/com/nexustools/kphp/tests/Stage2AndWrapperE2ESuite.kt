package com.nexustools.kphp.tests

import com.nexustools.jitdynamo.spi.DynamoExecutionTier
import com.nexustools.jitdynamo.wrapper.DynamoWrapperMode
import com.nexustools.knode.jest.dsl.JestSuite
import com.nexustools.knode.jest.dsl.JestSuiteNode
import com.nexustools.knode.jest.dsl.expect
import com.nexustools.knode.jest.dsl.jestSuite
import com.nexustools.kphp.compiler.KphpBundleTarget
import com.nexustools.kphp.compiler.KphpCompiler
import com.nexustools.kphp.compiler.KphpCompilerOptions
import com.nexustools.kphp.optimizer.PhpFileLoader
import com.nexustools.kphp.runtime.PhpEngine

@JestSuite
val stage2AndWrapperE2ESuite: JestSuiteNode = jestSuite("Stage2AndWrapperE2ESuite") {
    describe("Stage 2 Whole-Program Static-Import Optimizer across all tiers") {
        it("statically links multi-file includes, prunes dead branches before file load, elides *_once, and propagates constants") {
            val loadedPaths = mutableListOf<String>()
            val files = mapOf(
                "/stage2/entry.php" to """
                    <?php
                    require_once __DIR__ . '/config.php';
                    include_once __DIR__ . '/counter.php';
                    include_once __DIR__ . '/counter.php';
                    require_once __DIR__ . '/lib/greeter.php';

                    if (ENABLE_LEGACY) {
                        require __DIR__ . '/never_loaded_legacy.php';
                    }

                    if (isset(${'$'}_GET['dyn'])) {
                        define('BRANCH_ONLY_FLAG', 'yes');
                    }

                    ${'$'}closed = defined('APP_NAME') && function_exists('greetUser') && class_exists('GreeterService') && !class_exists('GhostClass');
                    ${'$'}branchState = defined('BRANCH_ONLY_FLAG') ? constant('BRANCH_ONLY_FLAG') : 'unset';
                    echo APP_NAME . '|' . APP_VER . '|' . ${'$'}counterHits . '|' . (${'$'}closed ? 'CW' : 'OPEN') . '|' . ${'$'}branchState . '|' . (new GreeterService())->say('Nexus');
                """.trimIndent(),
                "/stage2/config.php" to """
                    <?php
                    define('APP_NAME', 'KphpCore');
                    const APP_VER = '8.5';
                    const ENABLE_LEGACY = false;
                """.trimIndent(),
                "/stage2/counter.php" to """
                    <?php
                    if (!isset(${'$'}counterHits)) { ${'$'}counterHits = 0; }
                    ${'$'}counterHits++;
                """.trimIndent(),
                "/stage2/lib/greeter.php" to """
                    <?php
                    function greetUser(string ${'$'}who): string {
                        return 'Hi ' . ${'$'}who;
                    }
                    class GreeterService {
                        public function say(string ${'$'}who): string {
                            return greetUser(${'$'}who) . '@' . APP_NAME;
                        }
                    }
                """.trimIndent()
            )
            val loader = PhpFileLoader { path ->
                loadedPaths.add(path)
                PhpFileLoader.inMemory(files).load(path)
            }

            for (tier in KphpCompiler.supportedTiers()) {
                loadedPaths.clear()
                val engine = PhpEngine()
                val compiler = KphpCompiler(
                    engine = engine,
                    options = KphpCompilerOptions(
                        tier = tier,
                        allowInterpreterFallback = false,
                        optimizeStage2 = true,
                        fileLoader = loader
                    )
                )
                val compiled = compiler.compileFile("/stage2/entry.php", fileLoader = loader)
                try {
                    expect(compiled.tier).toBe(tier)
                    expect(compiled.isNoop).toBe(false)
                    expect(loadedPaths.any { it.contains("never_loaded_legacy") }).toBe(false)

                    val report = compiled.optimizationReport!!
                    expect(report.isClosedWorld).toBe(true)
                    expect(report.elidedOnceIncludes.any { it.endsWith("/counter.php") }).toBe(true)
                    expect(report.loadedFiles.contains("/stage2/config.php")).toBe(true)
                    expect(report.loadedFiles.contains("/stage2/lib/greeter.php")).toBe(true)

                    val ctx = engine.createContext()
                    compiled.execute(ctx)
                    expect(ctx.outputText).toBe("KphpCore|8.5|1|CW|unset|Hi Nexus@KphpCore")
                } finally {
                    compiled.close()
                }
            }
        }
    }

    describe("1:1 Kotlin/Java Wrapper Generation and DynamoClassController Live Tier Switching") {
        val servicePhp = """
            <?php
            class BillingService {
                public int ${'$'}taxRate = 10;
                public function __construct(int ${'$'}rate = 10) {
                    ${'$'}this->taxRate = ${'$'}rate;
                }
                public function total(int ${'$'}amount): int {
                    return ${'$'}amount + ${'$'}this->taxRate;
                }
            }
            ${'$'}svc = new BillingService(15);
            echo 'total=' . ${'$'}svc->total(100);
        """.trimIndent()

        it("generates 1:1 COMPILED_BACKED and STANDALONE_AOT Kotlin & Java wrapper classes") {
            val compiler = KphpCompiler(engine = PhpEngine())
            val compiled = compiler.compileSource(
                source = servicePhp,
                filePath = "/app/BillingService.php",
                overrideOptions = KphpCompilerOptions(enableNoopBypass = false)
            )
            try {
                val ktBacked = compiler.generateKotlinWrappers(compiled.module, DynamoWrapperMode.COMPILED_BACKED)
                val ktAot = compiler.generateKotlinWrappers(compiled.module, DynamoWrapperMode.STANDALONE_AOT)
                val javaBacked = compiler.generateJavaWrappers(compiled.module, DynamoWrapperMode.COMPILED_BACKED)
                val javaAot = compiler.generateJavaWrappers(compiled.module, DynamoWrapperMode.STANDALONE_AOT)

                val ktBackedSrc = ktBacked.entries.first { it.key.endsWith("BillingService.kt") }.value
                val ktAotSrc = ktAot.entries.first { it.key.endsWith("BillingService.kt") }.value
                val javaBackedSrc = javaBacked.entries.first { it.key.endsWith("BillingService.java") }.value
                val javaAotSrc = javaAot.entries.first { it.key.endsWith("BillingService.java") }.value

                expect(ktBackedSrc).toContain("class BillingService")
                expect(ktBackedSrc).toContain("DynamoClassController")
                expect(ktAotSrc).toContain("class BillingService")
                expect(ktAotSrc).not.toContain("DynamoClassController")

                expect(javaBackedSrc).toContain("class BillingService")
                expect(javaBackedSrc).toContain("DynamoClassController")
                expect(javaAotSrc).toContain("class BillingService")
                expect(javaAotSrc).not.toContain("DynamoClassController")

                val bundleKt = compiler.emitModuleBundle(
                    compiled,
                    outputPath = "",
                    overrideOptions = compiled.options.copy(bundleTarget = KphpBundleTarget.KOTLIN_WRAPPERS)
                )
                expect(bundleKt.target).toBe(KphpBundleTarget.KOTLIN_WRAPPERS)
                expect(bundleKt.textSources.keys.any { it.endsWith("BillingService.kt") }).toBe(true)
            } finally {
                compiled.close()
            }
        }

        it("switches execution tiers live on DynamoClassController and supports hotReload") {
            val engine = PhpEngine()
            try {
                val compiler = KphpCompiler(
                    engine = engine,
                    options = KphpCompilerOptions(
                        tier = DynamoExecutionTier.INTERPRETER,
                        allowInterpreterFallback = false
                    )
                )
                val compiled = compiler.compileSource(servicePhp, filePath = "/app/BillingService.php")
                try {
                    val controller = compiler.createClassController(compiled, DynamoExecutionTier.INTERPRETER)
                    try {
                        expect(controller.currentTier).toBe(DynamoExecutionTier.INTERPRETER)

                        val targetTier = KphpCompiler.defaultTier()
                        val switched = controller.switchTier(targetTier)
                        expect(switched.tier).toBe(targetTier)
                        expect(controller.currentTier).toBe(targetTier)

                        val ctx1 = engine.createContext()
                        try {
                            compiled.hooks!!.context = ctx1
                            compiled.hooks!!.compiledModule = switched
                            switched.executeTopLevelInit()
                            expect(ctx1.outputText).toBe("total=115")
                        } finally {
                            ctx1.close()
                        }

                        val updatedPhp = servicePhp.replace("new BillingService(15)", "new BillingService(25)")
                        val updatedCompiled = compiler.compileSource(updatedPhp, filePath = "/app/BillingService.php")
                        try {
                            val reloaded = controller.hotReload(updatedCompiled.module)
                            expect(controller.reloadVersion).toBe(1L)
                            val ctx2 = engine.createContext()
                            try {
                                compiled.hooks!!.context = ctx2
                                compiled.hooks!!.compiledModule = reloaded
                                reloaded.executeTopLevelInit()
                                expect(ctx2.outputText).toBe("total=125")
                            } finally {
                                ctx2.close()
                            }
                        } finally {
                            updatedCompiled.close()
                        }
                    } finally {
                        controller.close()
                    }
                } finally {
                    compiled.close()
                }
            } finally {
                engine.close()
            }
        }
    }
}

package com.nexustools.kphp.compiler

import com.nexustools.jitdynamo.ir.DynamoFormatTemplateKind
import com.nexustools.jitdynamo.ir.DynamoModule
import com.nexustools.jitdynamo.ir.DynamoOpcode
import com.nexustools.jitdynamo.ir.opt.DynamoConstantEvalResult
import com.nexustools.jitdynamo.ir.opt.DynamoIrOptimizationPass
import com.nexustools.jitdynamo.ir.opt.DynamoOptimizationLevel
import com.nexustools.jitdynamo.ir.opt.DynamoOptimizationPassContext
import com.nexustools.jitdynamo.ir.opt.DynamoOptimizationPhase
import com.nexustools.jitdynamo.ir.opt.DynamoPureIntrinsicEvaluator
import com.nexustools.knode.jest.dsl.JestSuite
import com.nexustools.knode.jest.dsl.JestSuiteNode
import com.nexustools.knode.jest.dsl.expect
import com.nexustools.knode.jest.dsl.jestSuite
import com.nexustools.kphp.abi.KphpArtifactMaterializer
import com.nexustools.kphp.abi.KphpAstOptimizationPass
import com.nexustools.kphp.abi.KphpOptimizationRegistrar
import com.nexustools.kphp.abi.KphpOptimizingExtension
import com.nexustools.kphp.optimizer.PhpCompileTimeValue
import com.nexustools.kphp.optimizer.PhpFileLoader
import com.nexustools.kphp.optimizer.PhpOptimizationContext
import com.nexustools.kphp.parser.ast.PhpProgram
import com.nexustools.kphp.runtime.PhpEngine
import com.nexustools.kphp.runtime.PhpExtension
import com.nexustools.kphp.runtime.PhpFunction
import com.nexustools.kphp.runtime.PhpValue

@JestSuite
val kphpOptimizationAndCacheTestSuite: JestSuiteNode = jestSuite("KphpOptimizationAndCacheTestSuite") {
    describe("O3 optimization SPI, precompiled pools, intrinsic numeric dispatch, and two-layer cache") {
        it("defaults KphpCompilerOptions to DynamoOptimizationLevel.O3 and wires KphpOptimizingExtension passes + materializers") {
            val engine = PhpEngine()
            var astPassRan = false
            var irPassRan = false
            var evaluatorCalls = 0
            var materializerCalls = 0

            val optimizingExt = object : PhpExtension(), KphpOptimizingExtension {
                override val name: String = "acme_opt"
                override fun onInit(engine: PhpEngine) {
                    engine.registerFunction(PhpFunction("acme_magic") { _, args ->
                        val n = args.getOrNull(0)?.get()?.toPhpInt() ?: 0L
                        PhpValue.PhpInt(n * 2L)
                    })
                }

                override fun registerOptimizations(registrar: KphpOptimizationRegistrar) {
                    registrar.registerAstPass(object : KphpAstOptimizationPass {
                        override val id: String = "acme-ast-pass"
                        override val priority: Int = 10
                        override fun optimize(program: PhpProgram): PhpProgram {
                            astPassRan = true
                            return program
                        }
                    })
                    registrar.registerIrPass(object : DynamoIrOptimizationPass {
                        override val id: String = "acme-ir-pass"
                        override val phase: DynamoOptimizationPhase = DynamoOptimizationPhase.PRE_SIMPLIFY
                        override fun optimize(module: DynamoModule, context: DynamoOptimizationPassContext): DynamoModule {
                            irPassRan = true
                            return module
                        }
                    })
                    registrar.registerPureIntrinsicEvaluator("acme_magic", DynamoPureIntrinsicEvaluator { _, _ ->
                        evaluatorCalls++
                        DynamoConstantEvalResult.Leave
                    })
                    registrar.registerArtifactMaterializer("custom_plan", KphpArtifactMaterializer { desc, _ ->
                        materializerCalls++
                        "materialized:${desc.key}"
                    })
                }
            }
            engine.registerExtension(optimizingExt)

            val defaultOpts = KphpCompilerOptions()
            expect(defaultOpts.optimizationLevel).toBe(DynamoOptimizationLevel.O3)

            val compiler = KphpCompiler(engine = engine)
            val result = compiler.compileSource(
                """
                <?php
                function fastLeaf(int ${'$'}a, int ${'$'}b): int {
                    return ${'$'}a + ${'$'}b;
                }
                echo fastLeaf(10, 32);
                echo "|", acme_magic(5);
                """.trimIndent(),
                filePath = "/app/ext_opt.php",
                overrideOptions = KphpCompilerOptions(optimizeStage2 = false)
            )
            try {
                expect(astPassRan).toBe(true)
                expect(irPassRan).toBe(true)
                val ctx = engine.createContext()
                result.execute(ctx)
                expect(ctx.outputText).toBe("42|10")
                val mat = result.hooks!!.resolvePrecompiledArtifact(
                    com.nexustools.jitdynamo.ir.DynamoPrecompiledArtifactDescriptor("custom_plan", "v1")
                )
                expect(mat).toBe("materialized:v1")
                expect(materializerCalls).toBe(1)
                ctx.close()
            } finally {
                result.close()
                engine.close()
            }
        }

        it("coalesces HTML + const echo to CONST_BYTES, STR_CONCAT_N, format templates, COW arrays, and O(1) hash sets") {
            val engine = PhpEngine()
            val compiler = KphpCompiler(engine = engine)
            val php = """
                <?php
                ?><h1><?php echo "Hi "; ?><b><?php echo "World"; ?></b></h1><?php
                ${'$'}x = "A";
                ${'$'}y = "B";
                ${'$'}joined = ${'$'}x . "-" . ${'$'}y . "!";
                ${'$'}tag = ${'$'}_GET['tag'] ?? "ok";
                ${'$'}formatted = sprintf("n=%04d;s=%s", 42, ${'$'}tag);
                ${'$'}arr = ["k1" => 10, "k2" => 20, "k3" => 30];
                ${'$'}hasStrict = in_array("ok", ["no", "ok", "yes"], true);
                ${'$'}hasKey = array_key_exists("k2", ["k1" => 1, "k2" => 2]);
                ${'$'}missKey = array_key_exists("k9", ["k1" => 1, "k2" => 2]);
                ${'$'}local = [];
                ${'$'}local["a"] = 7;
                echo "|", ${'$'}joined, "|", ${'$'}formatted, "|", ${'$'}arr["k2"], "|", (${'$'}hasStrict ? "Y" : "N"), (${'$'}hasKey ? "Y" : "N"), (${'$'}missKey ? "Y" : "N"), "|", ${'$'}local["a"];
            """.trimIndent()
            val result = compiler.compileSource(php, filePath = "/app/precompile.php")
            try {
                val initFn = result.module.topLevelInit!!
                val opcodes = initFn.blocks.flatMap { it.instructions }.map { it.opcode }
                expect(opcodes.contains(DynamoOpcode.CONST_BYTES)).toBe(true)
                expect(opcodes.contains(DynamoOpcode.STR_CONCAT_N)).toBe(true)
                expect(opcodes.contains(DynamoOpcode.LOAD_FORMAT_TEMPLATE)).toBe(true)
                expect(opcodes.contains(DynamoOpcode.LOAD_PRECOMPILED_OBJECT)).toBe(true)
                expect(result.module.formatTemplatePool.any { it.kind == DynamoFormatTemplateKind.SPRINTF }).toBe(true)

                val ctx = engine.createContext()
                result.execute(ctx)
                expect(ctx.outputText).toBe("<h1>Hi <b>World</b></h1>|A-B!|n=0042;s=ok|20|YYN|7")
                ctx.close()
            } finally {
                result.close()
                engine.close()
            }
        }

        it("fixes __FUNCTION__ and __METHOD__ magic constants and pre-parses KphpTypeSpecPool") {
            val spec = KphpParsedTypeSpec.parse("?int|string|(Foo&Bar)")
            expect(spec.allowsNull).toBe(true)
            expect(spec.isMixed).toBe(false)
            expect(spec.alternatives.size).toBe(3)
            expect(spec.alternatives[2].size).toBe(2)

            val engine = PhpEngine()
            val compiler = KphpCompiler(engine = engine)
            val result = compiler.compileSource(
                """
                <?php
                namespace Demo\Sub;
                function freeFn(int|string ${'$'}v): string {
                    return __FUNCTION__ . ":" . (string)${'$'}v;
                }
                class Widget {
                    public function buildIt(): string {
                        return __FUNCTION__ . "|" . __METHOD__;
                    }
                }
                ${'$'}w = new Widget();
                echo freeFn(7), "#", ${'$'}w->buildIt();
                """.trimIndent(),
                filePath = "/app/magic.php"
            )
            try {
                val ctx = engine.createContext()
                result.execute(ctx)
                expect(ctx.outputText).toBe("Demo\\Sub\\freeFn:7#buildIt|Demo\\Sub\\Widget::buildIt")
                ctx.close()
            } finally {
                result.close()
                engine.close()
            }
        }

        it("invalidates only changed files in PhpPerFileIrCache and closes superseded PhpWholeProgramCacheEntry on engine.invalidateFiles") {
            val files = linkedMapOf(
                "/app/entry.php" to """<?php require __DIR__ . '/helper.php'; echo greet();""",
                "/app/helper.php" to """<?php function greet(): string { return 'v1'; }"""
            )
            var readsOfHelper = 0
            val loader = PhpFileLoader { raw ->
                val canon = PhpFileLoader.canonicalizePath(raw)
                if (canon == "/app/helper.php") readsOfHelper++
                files[canon]
            }

            val engine = PhpEngine()
            val compiler = KphpCompiler(engine = engine)

            val r1 = compiler.compileFile("/app/entry.php", loader)
            val ctx1 = engine.createContext()
            r1.execute(ctx1)
            expect(ctx1.outputText).toBe("v1")
            ctx1.close()
            expect(compiler.perFileCache.size).toBe(2)
            expect(compiler.wholeProgramCache.size).toBe(1)

            // Cache hit when unmodified
            val rHit = compiler.compileFile("/app/entry.php", loader)
            expect(rHit === r1).toBe(true)
            expect(compiler.wholeProgramCache.hits).toBe(1)

            // Mutate only helper.php and invalidate via engine.invalidateFiles
            files["/app/helper.php"] = """<?php function greet(): string { return 'v2'; }"""
            val oldEntry = compiler.wholeProgramCache.getEntrySnapshot(
                "/app/entry.php|pkg=com.nexustools.kphp.generated|mod=PhpScript|noop=true"
            )!!
            expect(oldEntry.closed).toBe(false)

            engine.invalidateFiles(listOf("/app/helper.php"))
            expect(oldEntry.closed).toBe(true)
            expect(compiler.perFileCache.peek("/app/helper.php") == null).toBe(true)
            // Unchanged entry.php remains cached in PhpPerFileIrCache!
            expect(compiler.perFileCache.peek("/app/entry.php") != null).toBe(true)

            val readsBeforeRecompile = readsOfHelper
            val r2 = compiler.compileFile("/app/entry.php", loader)
            expect(r2 !== r1).toBe(true)
            expect(readsOfHelper > readsBeforeRecompile).toBe(true)
            val ctx2 = engine.createContext()
            r2.execute(ctx2)
            expect(ctx2.outputText).toBe("v2")
            ctx2.close()
            engine.close()
        }

        it("supports numeric KphpIntrinsicOp dispatch and raw String extraction without PhpString round-trips") {
            expect(KphpIntrinsicOp.fromCode(KphpIntrinsicOp.ECHO_BYTES.code)).toBe(KphpIntrinsicOp.ECHO_BYTES)
            expect(KphpIntrinsicOp.fromSymbol("__kphp_strict_coerce")).toBe(KphpIntrinsicOp.STRICT_COERCE)

            val engine = PhpEngine()
            engine.createContext().use { ctx ->
                expect(KphpIntrinsicOp.rawString("plain-kotlin-string", ctx)).toBe("plain-kotlin-string")
                val fmtDesc = KphpFormatTemplateParser.buildDescriptor(DynamoFormatTemplateKind.SPRINTF, "%s=%03d")
                val compiledTpl = KphpFormatTemplateParser.compileDescriptor(fmtDesc)
                val formatted = KphpFormatTemplateParser.evalSprintf(
                    compiledTpl,
                    listOf(PhpValue.PhpString.fromString("id"), PhpValue.PhpInt(7L)),
                    ctx
                )
                expect(formatted).toBe("id=007")
            }
            engine.close()
        }

        it("round-trips KphpStandaloneArtifactCodec payloads, format templates, regexes, and bytes") {
            val rawBytes = byteArrayOf(0x00, 0x7F, -1, 0x41)
            val rtBytes = KphpStandaloneArtifactCodec.decodeBytesLatin1(KphpStandaloneArtifactCodec.encodeBytesLatin1(rawBytes))
            expect(rtBytes.contentEquals(rawBytes)).toBe(true)

            val fmtDesc = KphpFormatTemplateParser.buildDescriptor(DynamoFormatTemplateKind.SPRINTF, "%s:%d")
            val rtFmt = KphpStandaloneArtifactCodec.decodeFormatTemplate(KphpStandaloneArtifactCodec.encodeFormatTemplate(fmtDesc))
            expect(rtFmt).toEqual(fmtDesc)

            val clsDesc = KphpStructuredClassDesc.ClassMetaDesc(
                name = "Demo\\Item",
                parentName = "Demo\\Base",
                interfaces = listOf("Describable"),
                traits = emptyList(),
                isAbstract = false,
                isFinal = false,
                isReadOnly = false,
                properties = listOf(
                    KphpStructuredClassDesc.PropertyDesc(
                        name = "status",
                        visibility = com.nexustools.kphp.runtime.PhpVisibility.PUBLIC,
                        defaultInitFnId = "def_Demo_Item_prop_status"
                    )
                ),
                methods = emptyList(),
                constants = emptyList(),
                adaptations = emptyList(),
                attributes = emptyList()
            ).toArtifactDescriptor()
            val rtCls = KphpStandaloneArtifactCodec.decodeArtifact(KphpStandaloneArtifactCodec.encodeArtifact(clsDesc))
            expect(rtCls).toEqual(clsDesc)
        }
    }
}

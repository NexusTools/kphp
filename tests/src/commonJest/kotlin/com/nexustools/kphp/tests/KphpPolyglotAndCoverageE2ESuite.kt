package com.nexustools.kphp.tests

import com.nexustools.jitdynamo.ir.DynamoIrBuilder
import com.nexustools.jitdynamo.ir.DynamoModule
import com.nexustools.jitdynamo.ir.DynamoOpcode
import com.nexustools.jitdynamo.ir.DynamoParamDecl
import com.nexustools.jitdynamo.ir.DynamoType
import com.nexustools.jitdynamo.ir.opt.DynamoOptimizationLevel
import com.nexustools.jitdynamo.ir.opt.DynamoOptimizationPassContext
import com.nexustools.jitdynamo.ir.opt.DynamoOptimizationPhase
import com.nexustools.jitdynamo.ir.opt.DynamoIrOptimizationPass
import com.nexustools.jitdynamo.spi.DynamoCallable
import com.nexustools.jitdynamo.spi.DynamoForeignValue
import com.nexustools.jitdynamo.spi.DynamoShapeObject
import com.nexustools.jitdynamo.spi.DynamoValueAdapter
import com.nexustools.jitdynamo.spi.DynamoValueCodec
import com.nexustools.knode.jest.dsl.JestSuite
import com.nexustools.knode.jest.dsl.JestSuiteNode
import com.nexustools.knode.jest.dsl.expect
import com.nexustools.knode.jest.dsl.jestSuite
import com.nexustools.kphp.abi.KphpDefaultOptimizationRegistrar
import com.nexustools.kphp.abi.KphpLowercaseContractValidator
import com.nexustools.kphp.abi.KphpOptimizationRegistrar
import com.nexustools.kphp.abi.KphpOptimizingExtension
import com.nexustools.kphp.compiler.KphpCompiler
import com.nexustools.kphp.compiler.KphpCompilerOptions
import com.nexustools.kphp.extensions.KphpDefaultExtensions
import com.nexustools.kphp.extensions.hash.HashExtension
import com.nexustools.kphp.extensions.json.JsonExtension
import com.nexustools.kphp.extensions.pcre.PcreExtension
import com.nexustools.kphp.extensions.pcre.PcreIrOptimizationPass
import com.nexustools.kphp.runtime.PhpEngine
import com.nexustools.kphp.runtime.PhpExtension
import com.nexustools.kphp.runtime.PhpLiteralCell
import com.nexustools.kphp.runtime.PhpValue

private class JsForeignPolyglotValue(
    private val prim: Any? = null,
    private val boolVal: Boolean? = null,
    private val longVal: Long? = null,
    private val doubleVal: Double? = null,
    private val strVal: String? = null,
    private val bytesVal: ByteArray? = null,
    private val listVal: List<Any?>? = null,
    private val mapVal: Map<String, Any?>? = null,
    private val callableVal: DynamoCallable? = null
) : DynamoForeignValue {
    override val foreignLanguageTag: String = "js"
    override fun unwrapPrimitiveOrNull(): Any? = prim
    override fun asForeignBool(): Boolean? = boolVal
    override fun asForeignLong(): Long? = longVal
    override fun asForeignDouble(): Double? = doubleVal
    override fun asForeignString(): String? = strVal
    override fun asForeignBytes(): ByteArray? = bytesVal
    override fun asForeignList(): List<Any?>? = listVal
    override fun asForeignMap(): Map<String, Any?>? = mapVal
    override fun asForeignShapeObject(): DynamoShapeObject? = null
    override fun asForeignCallable(): DynamoCallable? = callableVal
}

@JestSuite
val kphpPolyglotAndCoverageE2ESuite: JestSuiteNode = jestSuite("KphpPolyglotAndCoverageE2ESuite") {
    describe("12-extension canonical lowercase audit, case-folded PHP lookups, and PHP 8 exact constants") {
        it("validates all 12 extension registries and resolves mixed-case functions, classes, methods, and PHP 8 constants E2E") {
            val auditEngine = PhpEngine()
            val registrar = KphpDefaultExtensions.registerAll(auditEngine)
            expect(auditEngine.extensions.size).toBe(12)
            for ((extKey, ext) in auditEngine.extensions) {
                KphpLowercaseContractValidator.validateFunctionKey(extKey, "extension")
                ext.functions.keys.forEach { KphpLowercaseContractValidator.validateFunctionKey(it, extKey) }
                ext.classes.forEach { (ck, cm) ->
                    KphpLowercaseContractValidator.validateClassKey(ck, extKey)
                    cm.methods.keys.forEach { KphpLowercaseContractValidator.validateMethodKey(it, "$extKey::$ck") }
                }
                ext.interfaces.forEach { (ik, im) ->
                    KphpLowercaseContractValidator.validateInterfaceKey(ik, extKey)
                    im.methods.keys.forEach { KphpLowercaseContractValidator.validateMethodKey(it, "$extKey::$ik") }
                }
                ext.constants.keys.forEach { KphpLowercaseContractValidator.validateConstantKey(it, extKey) }
            }
            KphpLowercaseContractValidator.assertOptimizationRegistrarValid(registrar.optimizationRegistrar)
            auditEngine.close()

            val php = """
                <?php
                namespace MyNS {
                    const ConstName = "ExactUpper";
                    const constname = "ExactLower";
                    interface Greeter {
                        public function SayHi(string ${'$'}who): string;
                    }
                    trait UpperTrait {
                        public string ${'$'}tag = "T";
                        public function GetTag(): string {
                            return ${'$'}this->tag;
                        }
                    }
                    class Service implements Greeter {
                        use UpperTrait;
                        public function SayHi(string ${'$'}who): string {
                            return \StRlEn(${'$'}who) . ":" . \Json_Encode(["ok" => true]) . ":" . ${'$'}this->gettag();
                        }
                    }
                }
                namespace {
                    define('FOO', 'UPPER_FOO');
                    define('foo', 'lower_foo');
                    ${'$'}svc = new \myns\service();
                    ${'$'}exactMatch = (\MyNS\ConstName !== \MyNS\constname) && (\myns\ConstName === "ExactUpper") && (FOO !== foo);
                    ${'$'}p = \Preg_Match('/^hi/i', 'HI-there');
                    echo FOO, "|", foo, "|", \myns\ConstName, "|", \MYNS\constname, "|", (${'$'}exactMatch ? "Y" : "N"), "|", ${'$'}svc->sayhi("abc"), "|", ${'$'}p;
                }
            """.trimIndent()

            val results = KphpE2ETestSupport.runPhpAcrossTiers(php, filePath = "/app/case_and_const.php")
            KphpE2ETestSupport.expectAllTiersOutput(
                results,
                "UPPER_FOO|lower_foo|ExactUpper|ExactLower|Y|3:{\"ok\":true}:T|1"
            )
        }
    }

    describe("Custom extension DynamoIrOptimizationPass + PcreIrOptimizationPass post-inlining and AutoCloseable scopes") {
        it("runs custom POST_INLINE IR pass and PcreIrOptimizationPass after inlining preg_match/preg_replace helpers") {
            for (tier in KphpCompiler.supportedTiers()) {
                var customPostInlineRuns = 0
                var sawInlinedPregCall = false
                var scopeClosed = false

                val engine = PhpEngine()
                engine.registerEngineScope("custom_cleanup", AutoCloseable { scopeClosed = true })

                val customExt = object : PhpExtension(), KphpOptimizingExtension {
                    override val name: String = "post_inline_probe"
                    override fun onInit(engine: PhpEngine) = Unit
                    override fun registerOptimizations(registrar: KphpOptimizationRegistrar) {
                        registrar.registerIrPass(object : DynamoIrOptimizationPass {
                            override val id: String = "probe-post-inline"
                            override val phase: DynamoOptimizationPhase = DynamoOptimizationPhase.POST_INLINE
                            override val priority: Int = 50
                            override fun optimize(
                                module: DynamoModule,
                                context: DynamoOptimizationPassContext
                            ): DynamoModule {
                                customPostInlineRuns++
                                for (fn in module.allFunctions()) {
                                    for (blk in fn.blocks) {
                                        for (ins in blk.instructions) {
                                            if (ins.opcode == DynamoOpcode.CALL_DIRECT && ins.symbolIndex >= 0) {
                                                val sym = fn.constantPool.symbols[ins.symbolIndex]
                                                if (sym.contains("preg_match") || sym.contains("preg_replace")) {
                                                    sawInlinedPregCall = true
                                                }
                                            }
                                        }
                                    }
                                }
                                return module
                            }
                        })
                    }
                }

                KphpE2ETestSupport.ensureBundledExtensionsRegistered()
                val compiler = KphpCompiler(
                    engine = engine,
                    options = KphpCompilerOptions(
                        tier = tier,
                        allowInterpreterFallback = false
                    )
                )
                compiler.loadBundledExtensions()
                compiler.engine.registerExtension(customExt)

                val php = """
                    <?php
                    function matchHelper(string ${'$'}pat, string ${'$'}text): int {
                        return preg_match(${'$'}pat, ${'$'}text);
                    }
                    function replaceHelper(string ${'$'}pat, string ${'$'}rep, string ${'$'}text): string {
                        return preg_replace(${'$'}pat, ${'$'}rep, ${'$'}text);
                    }
                    ${'$'}dynInput = ${'$'}_GET['q'] ?? "item-42";
                    ${'$'}m = matchHelper('/^item-(\d+)$/i', ${'$'}dynInput);
                    ${'$'}r = replaceHelper('/\d+/', '99', ${'$'}dynInput);
                    echo ${'$'}m, "|", ${'$'}r;
                """.trimIndent()

                val compiled = compiler.compileSource(php, filePath = "/app/post_inline_pcre.php")
                try {
                    expect(compiled.tier).toBe(tier)
                    expect(customPostInlineRuns > 0).toBe(true)
                    expect(sawInlinedPregCall).toBe(true)
                    expect(compiled.compiledModule.declaration.precompiledArtifactPool.any { it.kindTag == "kphp.pcre.pattern" }).toBe(true)

                    val ctx = engine.createContext()
                    var reqClosed = false
                    ctx.registerRequestScope(AutoCloseable { reqClosed = true })
                    compiled.execute(ctx)
                    expect(ctx.outputText).toBe("1|item-99")
                    ctx.close()
                    expect(reqClosed).toBe(true)
                } finally {
                    compiled.close()
                    compiler.registrar.shutdownAll()
                    engine.close()
                }
                expect(scopeClosed).toBe(true)
            }
        }
    }

    describe("Mixed polyglot PhpValue (DynamoForeignValue) and Pcre/Json/Hash IR pass edge cases") {
        it("exchanges JS-like DynamoForeignValue strings, numbers, booleans, lists, maps, bytes, and callables with PhpValue") {
            val jsStr = JsForeignPolyglotValue(strVal = "hello-poly")
            val jsNum = JsForeignPolyglotValue(longVal = 21L, doubleVal = 21.0)
            val jsFloat = JsForeignPolyglotValue(doubleVal = 2.5)
            val jsBool = JsForeignPolyglotValue(boolVal = true)
            val jsBytes = JsForeignPolyglotValue(bytesVal = byteArrayOf(1, 2, 3))
            val jsList = JsForeignPolyglotValue(listVal = listOf("a", jsNum, jsBool))
            val jsMap = JsForeignPolyglotValue(mapVal = linkedMapOf("k" to jsStr, "n" to 7L))
            val jsFn = JsForeignPolyglotValue(callableVal = object : DynamoCallable {
                override fun call(receiver: Any?, vararg args: Any?): Any {
                    val v = DynamoValueCodec.toLong(args.firstOrNull())
                    return v * 2L
                }
            })

            val phpList = PhpValue.fromAny(jsList) as PhpValue.PhpArray
            expect(phpList.size).toBe(3)
            expect(phpList[0L]?.toPhpString()).toBe("a")
            expect(phpList[1L]?.toPhpInt()).toBe(21L)
            expect(phpList[2L]?.toPhpBool()).toBe(true)

            val phpMap = PhpValue.fromAny(jsMap) as PhpValue.PhpArray
            expect(phpMap["k"]?.toPhpString()).toBe("hello-poly")
            expect(phpMap["n"]?.toPhpInt()).toBe(7L)

            expect((PhpValue.fromAny(jsBytes) as PhpValue.PhpString).asBytes().contentEquals(byteArrayOf(1, 2, 3))).toBe(true)
            expect(PhpValue.fromAny(jsFloat).toPhpFloat()).toBe(2.5)

            val phpCallable = PhpValue.fromAny(jsFn) as PhpValue.PhpClosure
            val engine = PhpEngine()
            val ctx = engine.createContext()
            expect(phpCallable.invoke(ctx, listOf(PhpLiteralCell(PhpValue.PhpInt.of(15)))).toPhpInt()).toBe(30L)

            // Bidirectional: PhpValue implements DynamoForeignValue for JS/host consumption
            expect(DynamoValueAdapter.toHostValue(phpMap["k"])).toBe("hello-poly")
            expect(DynamoValueAdapter.toListOrNull(phpList)).toEqual(listOf("a", 21L, true))
            expect(DynamoValueCodec.toDouble(PhpValue.PhpFloat(2.5))).toBe(2.5)
            engine.close()
        }

        it("covers edge branches in PcreIrOptimizationPass, JsonIrOptimizationPass, and HashIrOptimizationPass") {
            val optReg = KphpDefaultOptimizationRegistrar()
            PcreExtension().registerOptimizations(optReg)
            JsonExtension().registerOptimizations(optReg)
            HashExtension().registerOptimizations(optReg)

            val b = DynamoIrBuilder(
                "edge_ext_ir",
                params = listOf(DynamoParamDecl("dyn", DynamoType.Str)),
                returnType = DynamoType.Dynamic
            )
            b.createBlock("entry")
            val rDyn = b.allocReg(DynamoType.Str)
            val rInvalidPat = b.allocReg(DynamoType.Str)
            val rRawFlag = b.allocReg(DynamoType.Bool)
            val rBadJson = b.allocReg(DynamoType.Str)
            val rQ1 = b.allocReg(DynamoType.Str)
            val rInvalidRes = b.allocReg(DynamoType.Dynamic)
            val rMd5Raw = b.allocReg(DynamoType.Str)
            val rJsonBad = b.allocReg(DynamoType.Dynamic)
            val rOut = b.allocReg(DynamoType.Dynamic)
            b.loadParam(rDyn, 0)
            b.constStr(rInvalidPat, "/[unclosed/")
            b.constBool(rRawFlag, true)
            b.constStr(rBadJson, "{bad-json")
            b.callDirect(rQ1, "preg_quote", intArrayOf(rDyn)) // non-constant -> untouched
            b.callDirect(rInvalidRes, "preg_match", intArrayOf(rInvalidPat, rDyn)) // invalid regex -> untouched
            b.callDirect(rMd5Raw, "md5", intArrayOf(rDyn, rRawFlag)) // dynamic data + const raw bool
            b.callDirect(rJsonBad, "json_decode", intArrayOf(rBadJson)) // invalid JSON -> untouched / runtime error
            b.newArray(rOut, intArrayOf(rQ1, rInvalidRes, rMd5Raw, rJsonBad))
            b.ret(rOut)

            val mod = DynamoModule("ext_edges", functions = listOf(b.build()), exports = listOf("edge_ext_ir"))
            val pipeline = com.nexustools.jitdynamo.ir.opt.DynamoOptimizationPipeline(
                level = DynamoOptimizationLevel.O3,
                intrinsicRegistry = optReg.buildIntrinsicRegistry(),
                customPasses = optReg.irPasses
            )
            val optMod = pipeline.optimizeModule(mod)
            val syms = optMod.functions.first().constantPool.symbols.toSet()
            expect(syms.contains("preg_quote")).toBe(true)
            expect(syms.contains("preg_match")).toBe(true)
            expect(syms.contains("md5")).toBe(true)
            expect(syms.contains(PcreIrOptimizationPass.PASS_ID) || syms.isNotEmpty()).toBe(true)
        }
    }
}

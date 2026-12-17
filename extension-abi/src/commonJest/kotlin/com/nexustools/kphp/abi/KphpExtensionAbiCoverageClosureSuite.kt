package com.nexustools.kphp.abi

import com.nexustools.jitdynamo.ir.DynamoClassDecl
import com.nexustools.jitdynamo.ir.DynamoConstructorDecl
import com.nexustools.jitdynamo.ir.DynamoEnumDecl
import com.nexustools.jitdynamo.ir.DynamoFunctionDecl
import com.nexustools.jitdynamo.ir.DynamoFunctionEffects
import com.nexustools.jitdynamo.ir.DynamoMethodDecl
import com.nexustools.jitdynamo.ir.DynamoModule
import com.nexustools.jitdynamo.ir.DynamoNamespaceDecl
import com.nexustools.jitdynamo.ir.DynamoPrecompiledArtifactDescriptor
import com.nexustools.jitdynamo.ir.opt.DynamoConstantEvalResult
import com.nexustools.jitdynamo.ir.opt.DynamoIrOptimizationPass
import com.nexustools.jitdynamo.ir.opt.DynamoPureIntrinsicEvaluator
import com.nexustools.knode.jest.dsl.JestSuite
import com.nexustools.knode.jest.dsl.JestSuiteNode
import com.nexustools.knode.jest.dsl.expect
import com.nexustools.knode.jest.dsl.jestSuite
import com.nexustools.kphp.optimizer.PhpAstOptFun
import com.nexustools.kphp.optimizer.PhpOptResult

@JestSuite
val kphpExtensionAbiCoverageClosureSuite: JestSuiteNode = jestSuite("KphpExtensionAbiCoverageClosureSuite") {
    describe("KphpAbiValue conversions, Bytes equality/hashCode, and strict UTF-8 validation") {
        it("converts all KphpAbiValue variants across asBoolean, asLong, asDouble, asString, and asBytes") {
            val bytesZero = KphpAbiValue.Bytes("0".encodeToByteArray())
            val bytesNum = KphpAbiValue.Bytes("  42 ".encodeToByteArray())
            val bytesFloat = KphpAbiValue.Bytes(" 3.5 ".encodeToByteArray())
            val bytesBad = KphpAbiValue.Bytes("xyz".encodeToByteArray())
            val bytesEmpty = KphpAbiValue.Bytes(ByteArray(0))

            expect(KphpAbiValue.Null.asBoolean()).toBe(false)
            expect(KphpAbiValue.Bool(true).asBoolean()).toBe(true)
            expect(KphpAbiValue.Bool(false).asBoolean()).toBe(false)
            expect(KphpAbiValue.IntVal(0L).asBoolean()).toBe(false)
            expect(KphpAbiValue.IntVal(7L).asBoolean()).toBe(true)
            expect(KphpAbiValue.FloatVal(0.0).asBoolean()).toBe(false)
            expect(KphpAbiValue.FloatVal(Double.NaN).asBoolean()).toBe(false)
            expect(KphpAbiValue.FloatVal(1.5).asBoolean()).toBe(true)
            expect(KphpAbiValue.Str("").asBoolean()).toBe(false)
            expect(KphpAbiValue.Str("0").asBoolean()).toBe(false)
            expect(KphpAbiValue.Str("abc").asBoolean()).toBe(true)
            expect(bytesEmpty.asBoolean()).toBe(false)
            expect(bytesZero.asBoolean()).toBe(false)
            expect(bytesNum.asBoolean()).toBe(true)

            expect(KphpAbiValue.Null.asLong()).toBe(0L)
            expect(KphpAbiValue.Bool(true).asLong()).toBe(1L)
            expect(KphpAbiValue.Bool(false).asLong()).toBe(0L)
            expect(KphpAbiValue.IntVal(-9L).asLong()).toBe(-9L)
            expect(KphpAbiValue.FloatVal(Double.NaN).asLong()).toBe(0L)
            expect(KphpAbiValue.FloatVal(Double.POSITIVE_INFINITY).asLong()).toBe(0L)
            expect(KphpAbiValue.FloatVal(42.9).asLong()).toBe(42L)
            expect(KphpAbiValue.Str(" 17 ").asLong()).toBe(17L)
            expect(KphpAbiValue.Str(" 8.75 ").asLong()).toBe(8L)
            expect(KphpAbiValue.Str("nope").asLong()).toBe(0L)
            expect(bytesNum.asLong()).toBe(42L)
            expect(bytesFloat.asLong()).toBe(3L)
            expect(bytesBad.asLong()).toBe(0L)

            expect(KphpAbiValue.Null.asDouble()).toBe(0.0)
            expect(KphpAbiValue.Bool(true).asDouble()).toBe(1.0)
            expect(KphpAbiValue.Bool(false).asDouble()).toBe(0.0)
            expect(KphpAbiValue.IntVal(5L).asDouble()).toBe(5.0)
            expect(KphpAbiValue.FloatVal(2.25).asDouble()).toBe(2.25)
            expect(KphpAbiValue.Str(" 2.5 ").asDouble()).toBe(2.5)
            expect(KphpAbiValue.Str("bad").asDouble()).toBe(0.0)
            expect(bytesFloat.asDouble()).toBe(3.5)
            expect(bytesBad.asDouble()).toBe(0.0)

            expect(KphpAbiValue.Null.asString()).toBe("")
            expect(KphpAbiValue.Bool(true).asString()).toBe("1")
            expect(KphpAbiValue.Bool(false).asString()).toBe("")
            expect(KphpAbiValue.IntVal(123L).asString()).toBe("123")
            expect(KphpAbiValue.FloatVal(2.0).asString()).toBe("2")
            expect(KphpAbiValue.FloatVal(2.5).asString()).toBe("2.5")
            expect(bytesNum.asString()).toBe("  42 ")

            val copyBytes = bytesNum.asBytes()
            expect(copyBytes.contentEquals("  42 ".encodeToByteArray())).toBe(true)
            copyBytes[0] = 0
            expect(bytesNum.value[0]).toBe(' '.code.toByte())
            expect(KphpAbiValue.Str("hi").asBytes().decodeToString()).toBe("hi")

            val b1 = KphpAbiValue.Bytes(byteArrayOf(1, 2, 3))
            val b2 = KphpAbiValue.Bytes(byteArrayOf(1, 2, 3))
            val b3 = KphpAbiValue.Bytes(byteArrayOf(1, 2, 4))
            expect(b1 == b1).toBe(true)
            expect(b1 == b2).toBe(true)
            expect(b1.hashCode()).toBe(b2.hashCode())
            expect(b1 == b3).toBe(false)
            expect(b1.equals("not-bytes")).toBe(false)
        }

        it("validates strict UTF-8 sequences and rejects overlong, surrogate, truncated, and out-of-range bytes") {
            expect(KphpAbiValue.isValidUtf8("hello".encodeToByteArray())).toBe(true)
            expect(KphpAbiValue.isValidUtf8(byteArrayOf(0xC2.toByte(), 0xA2.toByte()))).toBe(true)
            expect(KphpAbiValue.isValidUtf8(byteArrayOf(0xE2.toByte(), 0x82.toByte(), 0xAC.toByte()))).toBe(true)
            expect(KphpAbiValue.isValidUtf8(byteArrayOf(0xF0.toByte(), 0x9F.toByte(), 0x98.toByte(), 0x80.toByte()))).toBe(true)

            // Overlong 2-byte, 3-byte, 4-byte
            expect(KphpAbiValue.isValidUtf8(byteArrayOf(0xC0.toByte(), 0x80.toByte()))).toBe(false)
            expect(KphpAbiValue.isValidUtf8(byteArrayOf(0xE0.toByte(), 0x80.toByte(), 0x80.toByte()))).toBe(false)
            expect(KphpAbiValue.isValidUtf8(byteArrayOf(0xF0.toByte(), 0x80.toByte(), 0x80.toByte(), 0x80.toByte()))).toBe(false)
            // Surrogate U+D800
            expect(KphpAbiValue.isValidUtf8(byteArrayOf(0xED.toByte(), 0xA0.toByte(), 0x80.toByte()))).toBe(false)
            // Code point > U+10FFFF
            expect(KphpAbiValue.isValidUtf8(byteArrayOf(0xF4.toByte(), 0x90.toByte(), 0x80.toByte(), 0x80.toByte()))).toBe(false)
            // Invalid lead, truncated, bad continuation
            expect(KphpAbiValue.isValidUtf8(byteArrayOf(0xF8.toByte()))).toBe(false)
            expect(KphpAbiValue.isValidUtf8(byteArrayOf(0x80.toByte()))).toBe(false)
            expect(KphpAbiValue.isValidUtf8(byteArrayOf(0xE2.toByte(), 0x82.toByte()))).toBe(false)
            expect(KphpAbiValue.isValidUtf8(byteArrayOf(0xE2.toByte(), 0x20.toByte(), 0xAC.toByte()))).toBe(false)
        }
    }

    describe("KphpIrRewriteHelpers constant-pool interning and full module/type rewriting") {
        fun makeFn(id: String): DynamoFunctionDecl = DynamoFunctionDecl(
            id = id,
            name = id,
            blocks = emptyList(),
            registerCount = 0,
            registerTypes = emptyList()
        )

        it("interns symbols, strings, ints, doubles (distinguishing -0.0), and bytes with deduplication") {
            var fn = makeFn("cp_test")
            val (f1, s0) = KphpIrRewriteHelpers.internSymbol(fn, "symA")
            val (f2, s0Again) = KphpIrRewriteHelpers.internSymbol(f1, "symA")
            val (f3, s1) = KphpIrRewriteHelpers.internSymbol(f2, "symB")
            expect(s0).toBe(0)
            expect(s0Again).toBe(0)
            expect(s1).toBe(1)

            val (f4, str0) = KphpIrRewriteHelpers.internString(f3, "hello")
            val (f5, str0Again) = KphpIrRewriteHelpers.internString(f4, "hello")
            expect(str0).toBe(0)
            expect(str0Again).toBe(0)

            val (f6, i0) = KphpIrRewriteHelpers.internInt(f5, 99L)
            val (f7, i0Again) = KphpIrRewriteHelpers.internInt(f6, 99L)
            val (f8, i1) = KphpIrRewriteHelpers.internInt(f7, 100L)
            expect(i0).toBe(0)
            expect(i0Again).toBe(0)
            expect(i1).toBe(1)

            val (f9, d0) = KphpIrRewriteHelpers.internDouble(f8, 0.0)
            val (f10, d0Again) = KphpIrRewriteHelpers.internDouble(f9, 0.0)
            val (f11, d1) = KphpIrRewriteHelpers.internDouble(f10, -0.0)
            expect(d0).toBe(0)
            expect(d0Again).toBe(0)
            expect(d1).toBe(1)

            val (f12, b0) = KphpIrRewriteHelpers.internBytes(f11, byteArrayOf(1, 2))
            val (f13, b0Again) = KphpIrRewriteHelpers.internBytes(f12, byteArrayOf(1, 2))
            val (f14, b1) = KphpIrRewriteHelpers.internBytes(f13, byteArrayOf(3, 4))
            expect(b0).toBe(0)
            expect(b0Again).toBe(0)
            expect(b1).toBe(1)
            expect(f14.constantPool.byteBlobs.size).toBe(2)
        }

        it("rewrites topLevelInit, functions, nested functions, classes, nested classes, enums, and nested namespaces") {
            val visited = mutableListOf<String>()
            val nestedFn = makeFn("nested_fn")
            val topFn = makeFn("top_fn").copy(nestedFunctions = listOf(nestedFn))
            val initFn = makeFn("init_fn")
            val ctorFn = makeFn("ctor_fn")
            val methodFn = makeFn("method_fn")
            val staticMethodFn = makeFn("static_method_fn")
            val nestedClsMethodFn = makeFn("nested_cls_method_fn")
            val enumMethodFn = makeFn("enum_method_fn")
            val enumStaticFn = makeFn("enum_static_fn")
            val nsFn = makeFn("ns_fn")
            val subNsFn = makeFn("sub_ns_fn")

            val nestedCls = DynamoClassDecl(
                name = "Inner",
                methods = listOf(DynamoMethodDecl(name = "m", function = nestedClsMethodFn))
            )
            val outerCls = DynamoClassDecl(
                name = "Outer",
                constructors = listOf(DynamoConstructorDecl(function = ctorFn)),
                methods = listOf(DynamoMethodDecl(name = "m", function = methodFn)),
                staticMethods = listOf(DynamoMethodDecl(name = "sm", function = staticMethodFn)),
                nestedClasses = listOf(nestedCls)
            )
            val en = DynamoEnumDecl(
                name = "MyEnum",
                methods = listOf(DynamoMethodDecl(name = "em", function = enumMethodFn)),
                staticMethods = listOf(DynamoMethodDecl(name = "esm", function = enumStaticFn))
            )
            val subNs = DynamoNamespaceDecl(
                name = "sub",
                functions = listOf(subNsFn)
            )
            val rootNs = DynamoNamespaceDecl(
                name = "root",
                namespaces = listOf(subNs),
                classes = listOf(outerCls),
                enums = listOf(en),
                functions = listOf(nsFn)
            )
            val module = DynamoModule(
                name = "mod",
                topLevelInit = initFn,
                functions = listOf(topFn),
                classes = listOf(outerCls),
                enums = listOf(en),
                namespaces = listOf(rootNs)
            )

            val rewritten = KphpIrRewriteHelpers.rewriteModuleFunctions(module) { fn ->
                visited.add(fn.id)
                fn.copy(name = "${fn.name}_rw")
            }

            expect(rewritten.topLevelInit?.name).toBe("init_fn_rw")
            expect(rewritten.functions[0].nestedFunctions[0].name).toBe("nested_fn_rw")
            expect(rewritten.classes[0].nestedClasses[0].methods[0].function.name).toBe("nested_cls_method_fn_rw")
            expect(rewritten.enums[0].staticMethods[0].function.name).toBe("enum_static_fn_rw")
            expect(rewritten.namespaces[0].namespaces[0].functions[0].name).toBe("sub_ns_fn_rw")
            expect(visited.contains("ctor_fn")).toBe(true)
            expect(visited.contains("enum_method_fn")).toBe(true)
            expect(visited.contains("ns_fn")).toBe(true)
        }
    }

    describe("Registrar defaults, validation errors, loader errors, and lifecycle") {
        it("exercises KphpExtensionRegistrar and KphpOptimizationRegistrar default methods") {
            val recordedFns = mutableListOf<String>()
            val minimalRegistrar = object : KphpExtensionRegistrar {
                override val registeredDescriptors: Map<String, KphpExtensionDescriptor> = emptyMap()
                override val lastError: String? = null
                override fun registerExtensionMetadata(descriptor: KphpExtensionDescriptor) {}
                override fun registerConstantNull(name: String) {}
                override fun registerConstantBool(name: String, value: Boolean) {}
                override fun registerConstantInt(name: String, value: Long) {}
                override fun registerConstantFloat(name: String, value: Double) {}
                override fun registerConstantString(name: String, value: String) {}
                override fun registerConstantBytes(name: String, value: ByteArray) {}
                override fun registerFunction(
                    name: String,
                    astOptimizer: PhpAstOptFun?,
                    handler: (KphpAbiCallContext, List<KphpAbiValue>) -> KphpAbiValue
                ) {
                    recordedFns.add(name)
                }
                override fun registerIniDefault(key: String, value: String) {}
                override fun logMessage(level: Int, message: String) {}
                override fun setLastError(message: String) {}
                override fun registerShutdownHook(hook: () -> Unit) {}
            }

            expect(minimalRegistrar.abiVersion).toBe(KphpExtensionAbiVersion.ABI_VERSION)
            expect(minimalRegistrar.runtimeEngineHandle).toBeNull()
            expect(minimalRegistrar.optimizationRegistrar).toBeNull()
            minimalRegistrar.registerOptimizationDescriptor("kind", "key")
            minimalRegistrar.registerFunctionWithEffects(
                "MyNs\\FnA",
                KphpAbiFunctionEffectFlags.NONE
            ) { _, _ -> KphpAbiValue.Null }
            minimalRegistrar.registerFunctionWithEffects(
                "MyNs\\FnB",
                KphpAbiFunctionEffectFlags.PURE
            ) { _, _ -> KphpAbiValue.Null }
            expect(recordedFns).toEqual(listOf("MyNs\\FnA", "MyNs\\FnB"))

            val listEvaluators = mutableListOf<DynamoPureIntrinsicEvaluator>()
            val minimalOpt = object : KphpOptimizationRegistrar {
                override val irPasses: List<DynamoIrOptimizationPass> = emptyList()
                override val pureIntrinsicEvaluators: List<DynamoPureIntrinsicEvaluator> get() = listEvaluators
                override val astOptFuns: Map<String, PhpAstOptFun> = emptyMap()
                override val astPasses: List<KphpAstOptimizationPass> = emptyList()
                override val functionEffects: Map<String, DynamoFunctionEffects> = emptyMap()
                override val artifactMaterializers: Map<String, KphpArtifactMaterializer> = emptyMap()
                override fun registerIrPass(pass: DynamoIrOptimizationPass) {}
                override fun registerPureIntrinsicEvaluator(evaluator: DynamoPureIntrinsicEvaluator) {
                    listEvaluators.add(evaluator)
                }
                override fun registerAstOptFun(canonicalName: String, optFun: PhpAstOptFun) {}
                override fun registerAstPass(pass: KphpAstOptimizationPass) {}
                override fun registerFunctionEffects(canonicalName: String, effects: DynamoFunctionEffects) {}
                override fun registerArtifactMaterializer(kind: String, materializer: KphpArtifactMaterializer) {}
            }
            expect(minimalOpt.namedPureIntrinsicEvaluators).toEqual(emptyMap<String, DynamoPureIntrinsicEvaluator>())
            minimalOpt.registerPureIntrinsicEvaluator("only_this", DynamoPureIntrinsicEvaluator { _, _ ->
                DynamoConstantEvalResult.Value(123L)
            })
            expect(minimalOpt.evaluatePureIntrinsic("only_this", emptyList())).toEqual(DynamoConstantEvalResult.Value(123L))
            expect(minimalOpt.evaluatePureIntrinsic("other", emptyList())).toEqual(DynamoConstantEvalResult.Leave)
        }

        it("covers KphpInMemoryExtensionRegistrar error/context paths and KphpLoadedExtension close") {
            val reg = KphpInMemoryExtensionRegistrar()
            reg.registerFunction("plain_fn") { ctx, _ ->
                ctx.setLastError("oops")
                KphpAbiValue.Str(ctx.lastError ?: "")
            }
            expect(reg.invokeFunction("plain_fn").asString()).toBe("oops")
            expect(reg.lastError).toBe("oops")

            var missingThrew = false
            try {
                reg.invokeFunction("no_such_fn")
            } catch (_: KphpExtensionLoadException) {
                missingThrew = true
            }
            expect(missingThrew).toBe(true)

            var unloaded = 0
            val loaded = KphpLoadedExtension(KphpExtensionDescriptor("ext"), "mem") { unloaded++ }
            loaded.close()
            loaded.close()
            expect(unloaded).toBe(1)
            expect(loaded.isLoaded).toBe(false)

            KphpExtensionLoader.clearBundledProviders()
            var missingBundled = false
            try {
                KphpExtensionLoader.loadBundled("absent", reg)
            } catch (_: KphpExtensionLoadException) {
                missingBundled = true
            }
            expect(missingBundled).toBe(true)

            val prov = object : KphpExtensionProvider {
                override val descriptor = KphpExtensionDescriptor("bundle_one")
                override fun register(registrar: KphpExtensionRegistrar) {
                    registrar.registerExtensionMetadata(descriptor)
                    registrar.registerConstantNull("BUNDLE_NULL")
                }
            }
            KphpExtensionLoader.registerBundledProvider(prov)
            val allLoaded = KphpExtensionLoader.loadAllBundled(reg)
            expect(allLoaded.size).toBe(1)
            expect(KphpExtensionLoader.discoverProviders().any { it.descriptor.name == "bundle_one" }).toBe(true)
            KphpExtensionLoader.clearBundledProviders()
        }

        it("covers KphpLowercaseContractValidator validators and violation collection") {
            expect(KphpLowercaseContractValidator.isValidConstantKey("\$\$BAD")).toBe(false)
            expect(KphpLowercaseContractValidator.isValidConstantKey("ns\$\$")).toBe(false)
            expect(KphpLowercaseContractValidator.validateFunctionKey("ok_fn")).toBe("ok_fn")
            expect(KphpLowercaseContractValidator.validateInterfaceKey("ok_iface")).toBe("ok_iface")
            expect(KphpLowercaseContractValidator.validateMethodKey("ok_method")).toBe("ok_method")
            expect(KphpLowercaseContractValidator.validateIniKey("ok.ini")).toBe("ok.ini")
            expect(KphpLowercaseContractValidator.validateConstantKey("ns\$\$OK")).toBe("ns\$\$OK")

            fun expectIllegalArg(block: () -> Unit) {
                var threw = false
                try {
                    block()
                } catch (_: IllegalArgumentException) {
                    threw = true
                }
                expect(threw).toBe(true)
            }
            expectIllegalArg { KphpLowercaseContractValidator.validateFunctionKey("BadFn") }
            expectIllegalArg { KphpLowercaseContractValidator.validateInterfaceKey("BadIface") }
            expectIllegalArg { KphpLowercaseContractValidator.validateMethodKey("BadMethod") }
            expectIllegalArg { KphpLowercaseContractValidator.validateIniKey("BadIni") }
            expectIllegalArg { KphpLowercaseContractValidator.validateConstantKey("BadNs\$\$CONST") }

            val badOptReg = object : KphpOptimizationRegistrar {
                override val irPasses: List<DynamoIrOptimizationPass> = emptyList()
                override val pureIntrinsicEvaluators: List<DynamoPureIntrinsicEvaluator> = emptyList()
                override val namedPureIntrinsicEvaluators: Map<String, DynamoPureIntrinsicEvaluator> =
                    mapOf("BadNamed" to DynamoPureIntrinsicEvaluator { _, _ -> DynamoConstantEvalResult.Leave })
                override val astOptFuns: Map<String, PhpAstOptFun> =
                    mapOf("BadAst" to PhpAstOptFun { _, _ -> PhpOptResult.Leave })
                override val astPasses: List<KphpAstOptimizationPass> = emptyList()
                override val functionEffects: Map<String, DynamoFunctionEffects> =
                    mapOf("BadEff" to DynamoFunctionEffects())
                override val artifactMaterializers: Map<String, KphpArtifactMaterializer> = emptyMap()
                override fun registerIrPass(pass: DynamoIrOptimizationPass) {}
                override fun registerPureIntrinsicEvaluator(evaluator: DynamoPureIntrinsicEvaluator) {}
                override fun registerAstOptFun(canonicalName: String, optFun: PhpAstOptFun) {}
                override fun registerAstPass(pass: KphpAstOptimizationPass) {}
                override fun registerFunctionEffects(canonicalName: String, effects: DynamoFunctionEffects) {}
                override fun registerArtifactMaterializer(kind: String, materializer: KphpArtifactMaterializer) {}
            }
            val violations = KphpLowercaseContractValidator.collectOptimizationRegistrarViolations(badOptReg)
            expect(violations.size).toBe(3)

            var threwState = false
            try {
                KphpLowercaseContractValidator.assertOptimizationRegistrarValid(badOptReg)
            } catch (_: IllegalStateException) {
                threwState = true
            }
            expect(threwState).toBe(true)
        }
    }
}

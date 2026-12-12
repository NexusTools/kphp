package com.nexustools.kphp.abi

import com.nexustools.jitdynamo.ir.DynamoFunctionEffects
import com.nexustools.jitdynamo.ir.DynamoIrBuilder
import com.nexustools.jitdynamo.ir.DynamoModule
import com.nexustools.jitdynamo.ir.DynamoPrecompiledArtifactDescriptor
import com.nexustools.jitdynamo.ir.DynamoType
import com.nexustools.jitdynamo.ir.opt.DynamoConstantEvalResult
import com.nexustools.jitdynamo.ir.opt.DynamoIrOptimizationPass
import com.nexustools.jitdynamo.ir.opt.DynamoOptimizationPassContext
import com.nexustools.jitdynamo.ir.opt.DynamoOptimizationPhase
import com.nexustools.jitdynamo.ir.opt.DynamoPureIntrinsicEvaluator
import com.nexustools.knode.jest.dsl.JestSuite
import com.nexustools.knode.jest.dsl.JestSuiteNode
import com.nexustools.knode.jest.dsl.expect
import com.nexustools.knode.jest.dsl.jestSuite
import com.nexustools.kphp.optimizer.PhpCompileTimeValue
import com.nexustools.kphp.optimizer.PhpOptResult
import com.nexustools.kphp.parser.ast.PhpProgram

@JestSuite
val kphpExtensionAbiTestSuite: JestSuiteNode = jestSuite("KphpExtensionAbiSuite") {
    describe("ABI version compatibility and mismatch detection") {
        it("supports v1 and v2 ABI versions and throws KphpExtensionAbiMismatchException on mismatch") {
            expect(KphpExtensionAbiVersion.ABI_VERSION_V1).toBe(1)
            expect(KphpExtensionAbiVersion.ABI_VERSION).toBe(2)
            expect(KphpExtensionAbiVersion.isCompatible(1)).toBe(true)
            expect(KphpExtensionAbiVersion.isCompatible(2)).toBe(true)
            expect(KphpExtensionAbiVersion.isCompatible(3)).toBe(false)
            expect(KphpNativeHostAbiBridge.abiVersion()).toBe(2)

            var caught: KphpExtensionAbiMismatchException? = null
            try {
                KphpExtensionAbiVersion.requireCompatible("sample", 99)
            } catch (e: KphpExtensionAbiMismatchException) {
                caught = e
            }
            expect(caught).toBeNotNull()
            expect(caught!!.extensionName).toBe("sample")
            expect(caught.expectedVersion).toBe(2)
            expect(caught.actualVersion).toBe(99)
        }
    }

    describe("KphpInMemoryExtensionRegistrar, C ABI effect flags, and KphpExtensionLoader") {
        it("registers constants, functions with effects, AST optimizers, optimization descriptors, INI defaults, and shutdown hooks") {
            val registrar = KphpInMemoryExtensionRegistrar()
            val provider = object : KphpExtensionProvider, KphpOptimizingExtension {
                override val descriptor: KphpExtensionDescriptor = KphpExtensionDescriptor(
                    name = "acme",
                    version = "2.1.0",
                    description = "Sample ABI extension"
                )

                override fun register(registrar: KphpExtensionRegistrar) {
                    registrar.registerExtensionMetadata(descriptor)
                    registrar.registerConstantNull("ACME_NULL")
                    registrar.registerConstantBool("ACME_ENABLED", true)
                    registrar.registerConstantInt("ACME_LIMIT", 42L)
                    registrar.registerConstantFloat("ACME_RATIO", 3.5)
                    registrar.registerConstantString("ACME_TAG", "v2")
                    registrar.registerConstantBytes("ACME_BIN", byteArrayOf(0x01, 0x00, 0x7F))
                    registrar.registerConstantString("\\Acme\\Sub\\MixedConst", "ok")
                    registrar.registerIniDefault("acme.timeout", "15")
                    registrar.registerFunctionWithEffects(
                        name = "acme_greet",
                        effectFlags = KphpAbiFunctionEffectFlags.PURE or
                            KphpAbiFunctionEffectFlags.NO_THROW or
                            KphpAbiFunctionEffectFlags.IDEMPOTENT or
                            KphpAbiFunctionEffectFlags.LEAF,
                        astOptimizer = { _, args ->
                            val who = (args.firstOrNull() as? PhpCompileTimeValue.StrVal)?.value
                                ?: return@registerFunctionWithEffects PhpOptResult.Leave
                            PhpOptResult.Value(PhpCompileTimeValue.StrVal("hi:$who"))
                        }
                    ) { ctx, args ->
                        val name = args.firstOrNull()?.asString() ?: "world"
                        ctx.log(0, "greet:$name")
                        KphpAbiValue.Str("hello $name")
                    }
                    registrar.registerOptimizationDescriptor("acme.plan", "default", byteArrayOf(1, 2, 3))
                    registrar.registerShutdownHook {
                        registrar.logMessage(1, "shutdown")
                    }
                }

                override fun registerOptimizations(registrar: KphpOptimizationRegistrar) {
                    registrar.registerArtifactMaterializer("acme.plan") { desc, payload ->
                        "${desc.key}:${payload ?: "none"}"
                    }
                }
            }

            KphpExtensionLoader.clearBundledProviders()
            KphpExtensionLoader.registerBundledProvider(provider)
            val loaded = KphpExtensionLoader.loadBundled("acme", registrar)
            expect(loaded.descriptor.name).toBe("acme")
            expect(loaded.isLoaded).toBe(true)

            expect(registrar.constants["ACME_NULL"]).toEqual(KphpAbiValue.Null)
            expect(registrar.constants["ACME_ENABLED"]).toEqual(KphpAbiValue.Bool(true))
            expect(registrar.constants["ACME_LIMIT"]).toEqual(KphpAbiValue.IntVal(42L))
            expect(registrar.constants["ACME_RATIO"]).toEqual(KphpAbiValue.FloatVal(3.5))
            expect(registrar.constants["ACME_TAG"]).toEqual(KphpAbiValue.Str("v2"))
            expect(registrar.constants["acme\$\$sub\$\$MixedConst"]).toEqual(KphpAbiValue.Str("ok"))
            expect(registrar.iniDefaults["acme.timeout"]).toBe("15")
            expect(registrar.optimizationDescriptors.size).toBe(1)
            expect(registrar.optimizationDescriptors[0].kindTag).toBe("acme.plan")

            val fnEntry = registrar.functions["acme_greet"]!!
            expect(fnEntry.effectFlags).toBe(
                KphpAbiFunctionEffectFlags.PURE or
                    KphpAbiFunctionEffectFlags.NO_THROW or
                    KphpAbiFunctionEffectFlags.IDEMPOTENT or
                    KphpAbiFunctionEffectFlags.LEAF
            )
            val recordedEffects = registrar.optimizationRegistrar.getFunctionEffects("acme_greet")!!
            expect(recordedEffects.isPure).toBe(true)
            expect(recordedEffects.isNoThrow).toBe(true)
            expect(recordedEffects.isReadOnly).toBe(true)
            expect(recordedEffects.isLeaf).toBe(true)

            val materialized = registrar.optimizationRegistrar.materializeArtifact(
                DynamoPrecompiledArtifactDescriptor("acme.plan", "fast"),
                payload = "v1"
            )
            expect(materialized).toBe("fast:v1")

            expect(KphpLowercaseContractValidator.collectInMemoryRegistrarViolations(registrar)).toEqual(emptyList<String>())

            val res = registrar.invokeFunction("acme_greet", listOf(KphpAbiValue.Str("kphp")))
            expect(res.asString()).toBe("hello kphp")
            expect(registrar.logs.any { it.second == "greet:kphp" }).toBe(true)

            registrar.shutdown()
            expect(registrar.logs.any { it.second == "shutdown" }).toBe(true)

            loaded.unload()
            expect(loaded.isLoaded).toBe(false)
            KphpExtensionLoader.unregisterBundledProvider("acme")
        }

        it("rejects incompatible bundled providers and missing dynamic libraries cleanly") {
            val badProvider = object : KphpExtensionProvider {
                override val descriptor: KphpExtensionDescriptor = KphpExtensionDescriptor(
                    name = "broken_abi",
                    abiVersion = 999
                )

                override fun register(registrar: KphpExtensionRegistrar) {}
            }
            var mismatchThrown = false
            try {
                KphpExtensionLoader.registerBundledProvider(badProvider)
            } catch (_: KphpExtensionAbiMismatchException) {
                mismatchThrown = true
            }
            expect(mismatchThrown).toBe(true)

            var loadThrown = false
            try {
                KphpExtensionLoader.loadDynamicLibrary(
                    path = "/nonexistent/path/kphp-ext-missing.bin",
                    extensionName = "missing",
                    registrar = KphpInMemoryExtensionRegistrar()
                )
            } catch (_: KphpExtensionLoadException) {
                loadThrown = true
            }
            expect(loadThrown).toBe(true)
        }
    }

    describe("KphpDefaultOptimizationRegistrar, C ABI effect conversion, and KphpLowercaseContractValidator") {
        it("registers and orders IR passes, AST passes, pure evaluators, effects, and materializers") {
            val optReg = KphpDefaultOptimizationRegistrar()

            val passB = object : DynamoIrOptimizationPass {
                override val id: String = "pass.b"
                override val phase: DynamoOptimizationPhase = DynamoOptimizationPhase.POST_IPSCCP
                override val priority: Int = 200
                override fun optimize(module: DynamoModule, context: DynamoOptimizationPassContext): DynamoModule = module
            }
            val passA = object : DynamoIrOptimizationPass {
                override val id: String = "pass.a"
                override val phase: DynamoOptimizationPhase = DynamoOptimizationPhase.POST_IPSCCP
                override val priority: Int = 50
                override fun optimize(module: DynamoModule, context: DynamoOptimizationPassContext): DynamoModule = module
            }
            val passPre = object : DynamoIrOptimizationPass {
                override val id: String = "pass.pre"
                override val phase: DynamoOptimizationPhase = DynamoOptimizationPhase.PRE_SIMPLIFY
                override val priority: Int = 100
                override fun optimize(module: DynamoModule, context: DynamoOptimizationPassContext): DynamoModule = module
            }

            optReg.registerIrPass(passB)
            optReg.registerIrPass(passA)
            optReg.registerIrPass(passPre)
            expect(optReg.irPasses.map { it.id }).toEqual(listOf("pass.pre", "pass.a", "pass.b"))

            optReg.registerPureIntrinsicEvaluator("acme_double", DynamoPureIntrinsicEvaluator { _, args ->
                val v = (args.firstOrNull() as? Number)?.toLong() ?: return@DynamoPureIntrinsicEvaluator DynamoConstantEvalResult.Leave
                DynamoConstantEvalResult.Value(v * 2L)
            })
            optReg.registerPureIntrinsicEvaluator(DynamoPureIntrinsicEvaluator { fnName, args ->
                if (fnName == "acme_inc" && args.size == 1 && args[0] is Long) {
                    DynamoConstantEvalResult.Value((args[0] as Long) + 1L)
                } else {
                    DynamoConstantEvalResult.Leave
                }
            })

            val intrinsicReg = optReg.buildIntrinsicRegistry()
            expect(intrinsicReg.evaluate("acme_double", listOf(21L))).toEqual(DynamoConstantEvalResult.Value(42L))
            expect(optReg.evaluatePureIntrinsic("acme_inc", listOf(9L))).toEqual(DynamoConstantEvalResult.Value(10L))
            expect(optReg.evaluatePureIntrinsic("unknown_fn", emptyList())).toEqual(DynamoConstantEvalResult.Leave)

            val astPass = KphpAstOptimizationPass { prog -> prog.copy(filePath = "/optimized.php") }
            optReg.registerAstPass(astPass)
            expect(astPass.priority).toBe(0)
            val optimizedProg = optReg.optimizeAst(PhpProgram(emptyList(), "/raw.php"))
            expect(optimizedProg.filePath).toBe("/optimized.php")
            val ctxOptProg = optReg.optimizeAst(
                PhpProgram(emptyList(), "/raw2.php"),
                com.nexustools.kphp.optimizer.PhpOptimizationContext(com.nexustools.kphp.optimizer.PhpEngineCompileConfig.default())
            )
            expect(ctxOptProg.filePath).toBe("/optimized.php")

            val effects = DynamoFunctionEffects(isPure = true, isNoThrow = true, isReadOnly = true, isNoAlloc = true, isLeaf = true)
            val mask = KphpAbiFunctionEffectFlags.fromDynamoEffects(effects)
            val roundTrip = KphpAbiFunctionEffectFlags.toDynamoEffects(mask)
            expect(roundTrip.isPure).toBe(true)
            expect(roundTrip.isNoThrow).toBe(true)
            expect(roundTrip.isReadOnly).toBe(true)
            expect(roundTrip.isNoAlloc).toBe(true)
            expect(roundTrip.isLeaf).toBe(true)

            val b = DynamoIrBuilder("noop")
            val r = b.allocReg(DynamoType.I64)
            b.constI64(r, 1L)
            b.ret(r)
            val mod = DynamoModule("test", functions = listOf(b.build()))
            expect(optReg.irPasses[0].optimize(mod, DynamoOptimizationPassContext(mod, com.nexustools.jitdynamo.ir.opt.DynamoOptimizationLevel.O3, intrinsicReg))).toEqual(mod)
        }

        it("enforces strict lowercase contract on function/class/interface/method/INI keys and PHP 8 namespace-prefix constants") {
            expect(KphpLowercaseContractValidator.isCanonicalLowercaseKey("preg_match")).toBe(true)
            expect(KphpLowercaseContractValidator.isCanonicalLowercaseKey("ns\$\$sub\$\$fn")).toBe(true)
            expect(KphpLowercaseContractValidator.isCanonicalLowercaseKey("Preg_Match")).toBe(false)
            expect(KphpLowercaseContractValidator.isCanonicalLowercaseKey("\\preg_match")).toBe(false)
            expect(KphpLowercaseContractValidator.isCanonicalLowercaseKey("ns\\fn")).toBe(false)

            expect(KphpLowercaseContractValidator.isValidConstantKey("PREG_PATTERN_ORDER")).toBe(true)
            expect(KphpLowercaseContractValidator.isValidConstantKey("ns\$\$MY_CONST")).toBe(true)
            expect(KphpLowercaseContractValidator.isValidConstantKey("Ns\$\$MY_CONST")).toBe(false)
            expect(KphpLowercaseContractValidator.isValidConstantKey("\\PREG_PATTERN_ORDER")).toBe(false)
            expect(KphpLowercaseContractValidator.isValidConstantKey("ns\\MY_CONST")).toBe(false)

            val reg = KphpDefaultOptimizationRegistrar()
            var threw = false
            try {
                reg.registerFunctionEffects("BadCaseFn", DynamoFunctionEffects(isPure = true))
            } catch (_: IllegalArgumentException) {
                threw = true
            }
            expect(threw).toBe(true)

            var classThrew = false
            try {
                KphpLowercaseContractValidator.validateClassKey("SplHeap")
            } catch (_: IllegalArgumentException) {
                classThrew = true
            }
            expect(classThrew).toBe(true)

            KphpLowercaseContractValidator.assertOptimizationRegistrarValid(reg)
        }
    }
}

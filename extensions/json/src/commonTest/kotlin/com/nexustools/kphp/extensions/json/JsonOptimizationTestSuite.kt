package com.nexustools.kphp.extensions.json

import com.nexustools.jitdynamo.ir.DynamoIrBuilder
import com.nexustools.jitdynamo.ir.DynamoIrVerifier
import com.nexustools.jitdynamo.ir.DynamoModule
import com.nexustools.jitdynamo.ir.DynamoOpcode
import com.nexustools.jitdynamo.ir.DynamoParamDecl
import com.nexustools.jitdynamo.ir.DynamoPrecompiledArtifactDescriptor
import com.nexustools.jitdynamo.ir.DynamoType
import com.nexustools.jitdynamo.ir.opt.DynamoConstantEvalResult
import com.nexustools.jitdynamo.ir.opt.DynamoOptimizationLevel
import com.nexustools.jitdynamo.ir.opt.DynamoOptimizationPipeline
import com.nexustools.knode.jest.dsl.JestSuite
import com.nexustools.knode.jest.dsl.JestSuiteNode
import com.nexustools.knode.jest.dsl.expect
import com.nexustools.knode.jest.dsl.jestSuite
import com.nexustools.kphp.abi.KphpDefaultOptimizationRegistrar
import com.nexustools.kphp.optimizer.PhpCompileTimeValue
import com.nexustools.kphp.optimizer.PhpEngineCompileConfig
import com.nexustools.kphp.optimizer.PhpOptResult
import com.nexustools.kphp.optimizer.PhpOptimizationContext
import com.nexustools.kphp.runtime.PhpEngine
import com.nexustools.kphp.runtime.PhpLiteralCell
import com.nexustools.kphp.runtime.PhpValue

@JestSuite
val jsonOptimizationTestSuite: JestSuiteNode = jestSuite("JsonOptimizationSuite") {
    describe("JsonIrOptimizationPass constant folding and precompiled plan hoisting") {
        it("folds constant json_encode, json_decode scalars, and json_validate calls including via IPSCCP/inlining") {
            val ext = JsonExtension()
            val optReg = KphpDefaultOptimizationRegistrar()
            ext.registerOptimizations(optReg)

            val hb = DynamoIrBuilder(
                "encode_helper",
                params = listOf(DynamoParamDecl("v", DynamoType.Dynamic)),
                returnType = DynamoType.Dynamic
            )
            hb.createBlock("entry")
            val hv = hb.allocReg(DynamoType.Dynamic)
            val hFlags = hb.allocReg(DynamoType.I64)
            val hOut = hb.allocReg(DynamoType.Dynamic)
            hb.loadParam(hv, 0)
            hb.constI64(hFlags, JsonCodec.JSON_UNESCAPED_SLASHES.toLong())
            hb.callDirect(hOut, "json_encode", intArrayOf(hv, hFlags))
            hb.ret(hOut)

            val mb = DynamoIrBuilder("main_json", returnType = DynamoType.Dynamic)
            mb.createBlock("entry")
            val sArg = mb.allocReg(DynamoType.Str)
            val encOut = mb.allocReg(DynamoType.Dynamic)
            mb.constStr(sArg, "https://kphp.dev/a")
            mb.callDirect(encOut, "encode_helper", intArrayOf(sArg))

            val jLit = mb.allocReg(DynamoType.Str)
            val decOut = mb.allocReg(DynamoType.Dynamic)
            mb.constStr(jLit, "42")
            mb.callDirect(decOut, "json_decode", intArrayOf(jLit))

            val valOut = mb.allocReg(DynamoType.Bool)
            mb.callDirect(valOut, "json_validate", intArrayOf(encOut))

            val outArr = mb.allocReg(DynamoType.Dynamic)
            mb.newArray(outArr, intArrayOf(encOut, decOut, valOut))
            mb.ret(outArr)

            val module = DynamoModule("json_fold", functions = listOf(hb.build(), mb.build()), exports = listOf("main_json"))
            val optimized = DynamoOptimizationPipeline(
                level = DynamoOptimizationLevel.O3,
                intrinsicRegistry = optReg.buildIntrinsicRegistry(),
                customPasses = optReg.irPasses
            ).optimizeModule(module)
            DynamoIrVerifier().verifyModule(optimized)

            val mainFn = optimized.functions.first { it.id == "main_json" }
            val instrs = mainFn.blocks.flatMap { it.instructions }
            expect(instrs.none { it.opcode == DynamoOpcode.CALL_DIRECT }).toBe(true)
            expect(mainFn.constantPool.strings.contains("\"https://kphp.dev/a\"")).toBe(true)
            expect(mainFn.constantPool.ints.contains(42L)).toBe(true)
        }

        it("hoists precompiled kphp.json.plan descriptors for dynamic inputs and executes planned entrypoints") {
            val ext = JsonExtension()
            val optReg = KphpDefaultOptimizationRegistrar()
            ext.registerOptimizations(optReg)

            val b = DynamoIrBuilder(
                "dyn_json",
                params = listOf(DynamoParamDecl("raw", DynamoType.Str)),
                returnType = DynamoType.Dynamic
            )
            b.createBlock("entry")
            val rawReg = b.allocReg(DynamoType.Str)
            val assocReg = b.allocReg(DynamoType.Bool)
            val depthReg = b.allocReg(DynamoType.I64)
            val flagsReg = b.allocReg(DynamoType.I64)
            val outReg = b.allocReg(DynamoType.Dynamic)
            b.loadParam(rawReg, 0)
            b.constBool(assocReg, true)
            b.constI64(depthReg, 64L)
            b.constI64(flagsReg, JsonCodec.JSON_THROW_ON_ERROR.toLong())
            b.callDirect(outReg, "json_decode", intArrayOf(rawReg, assocReg, depthReg, flagsReg))
            b.ret(outReg)

            val module = DynamoModule("json_plan_mod", functions = listOf(b.build()), exports = listOf("dyn_json"))
            val optimized = DynamoOptimizationPipeline(
                level = DynamoOptimizationLevel.O3,
                intrinsicRegistry = optReg.buildIntrinsicRegistry(),
                customPasses = optReg.irPasses
            ).optimizeModule(module)
            DynamoIrVerifier().verifyModule(optimized)

            val fn = optimized.functions.first()
            val instrs = fn.blocks.flatMap { it.instructions }
            expect(instrs.any { it.opcode == DynamoOpcode.LOAD_PRECOMPILED_OBJECT }).toBe(true)
            expect(instrs.any {
                it.opcode == DynamoOpcode.CALL_DIRECT &&
                    fn.constantPool.symbols.getOrNull(it.symbolIndex) == "__kphp_json_decode_planned"
            }).toBe(true)
            expect(optimized.precompiledArtifactPool.any { it.kindTag == JsonExtension.ARTIFACT_KIND_PLAN }).toBe(true)

            // Materializer + Pure evaluator + AST opt + Runtime planned entrypoint
            val desc = DynamoPrecompiledArtifactDescriptor(
                JsonExtension.ARTIFACT_KIND_PLAN,
                "json_decode:0:64:true",
                payload = mapOf("operation" to "json_decode", "flags" to 0, "maxDepth" to 64, "associative" to true)
            )
            val plan = optReg.materializeArtifact(desc) as JsonCodecPlan
            expect(plan.maxDepth).toBe(64)
            expect(plan.associative).toBe(true)

            val reg = optReg.buildIntrinsicRegistry()
            expect(reg.evaluate("json_encode", listOf("hi"))).toEqual(DynamoConstantEvalResult.Value("\"hi\""))
            expect(reg.evaluate("json_decode", listOf("123"))).toEqual(DynamoConstantEvalResult.Value(123L))
            expect(reg.evaluate("json_validate", listOf("[1,2]"))).toEqual(DynamoConstantEvalResult.Value(true))
            expect(reg.evaluate("json_validate", listOf("[1,"))).toEqual(DynamoConstantEvalResult.Value(false))

            val astCtx = PhpOptimizationContext(PhpEngineCompileConfig.default())
            val astEnc = optReg.astOptFuns["json_encode"]!!.optimize(
                astCtx,
                listOf(PhpCompileTimeValue.IntVal(7L))
            )
            expect(astEnc).toEqual(PhpOptResult.Value(PhpCompileTimeValue.StrVal("7")))

            val engine = PhpEngine(extensions = listOf(ext))
            val ctx = engine.createContext()
            val planObj = PhpValue.PhpObject(engine.classes["stdclass"]!!, ctx, plan)
            val decoded = ctx.callFunction(
                "__kphp_json_decode_planned",
                listOf(PhpLiteralCell(planObj), PhpLiteralCell(PhpValue.PhpString.fromString("{\"k\":9}")))
            ) as PhpValue.PhpArray
            expect(decoded["k"]?.toPhpInt()).toBe(9L)
            expect(
                ctx.callFunction(
                    "__kphp_json_validate_planned",
                    listOf(PhpLiteralCell(planObj), PhpLiteralCell(PhpValue.PhpString.fromString("[1,2]")))
                ).isTruthy()
            ).toBe(true)
            expect(
                ctx.callFunction(
                    "__kphp_json_encode_planned",
                    listOf(PhpLiteralCell(planObj), PhpLiteralCell(PhpValue.PhpArray.listOf(PhpValue.PhpInt(1L))))
                ).toPhpString()
            ).toBe("[1]")
        }
    }
}

package com.nexustools.kphp.extensions.hash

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
val hashOptimizationTestSuite: JestSuiteNode = jestSuite("HashOptimizationSuite") {
    describe("HashIrOptimizationPass constant folding and algorithm plan precompilation") {
        it("folds constant md5, sha1, crc32, hash, and hash_hmac calls at compile time including across inlined helpers") {
            val ext = HashExtension()
            val optReg = KphpDefaultOptimizationRegistrar()
            ext.registerOptimizations(optReg)

            val hb = DynamoIrBuilder(
                "hash_helper",
                params = listOf(DynamoParamDecl("algo", DynamoType.Str), DynamoParamDecl("data", DynamoType.Str)),
                returnType = DynamoType.Str
            )
            hb.createBlock("entry")
            val hAlgo = hb.allocReg(DynamoType.Str)
            val hData = hb.allocReg(DynamoType.Str)
            val hOut = hb.allocReg(DynamoType.Str)
            hb.loadParam(hAlgo, 0)
            hb.loadParam(hData, 1)
            hb.callDirect(hOut, "hash", intArrayOf(hAlgo, hData))
            hb.ret(hOut)

            val mb = DynamoIrBuilder("main_hash", returnType = DynamoType.Str)
            mb.createBlock("entry")
            val abc = mb.allocReg(DynamoType.Str)
            val shaAlgo = mb.allocReg(DynamoType.Str)
            val key = mb.allocReg(DynamoType.Str)
            val md5Out = mb.allocReg(DynamoType.Str)
            val sha1Out = mb.allocReg(DynamoType.Str)
            val crcOut = mb.allocReg(DynamoType.I64)
            val hashOut = mb.allocReg(DynamoType.Str)
            val hmacOut = mb.allocReg(DynamoType.Str)
            mb.constStr(abc, "abc")
            mb.constStr(shaAlgo, "SHA-256")
            mb.constStr(key, "secret")
            mb.callDirect(md5Out, "md5", intArrayOf(abc))
            mb.callDirect(sha1Out, "sha1", intArrayOf(abc))
            mb.callDirect(crcOut, "crc32", intArrayOf(abc))
            mb.callDirect(hashOut, "hash_helper", intArrayOf(shaAlgo, abc))
            mb.callDirect(hmacOut, "hash_hmac", intArrayOf(shaAlgo, abc, key))
            val outArr = mb.allocReg(DynamoType.Dynamic)
            mb.newArray(outArr, intArrayOf(md5Out, sha1Out, crcOut, hashOut, hmacOut))
            mb.ret(outArr)

            val module = DynamoModule("hash_fold", functions = listOf(hb.build(), mb.build()), exports = listOf("main_hash"))
            val optimized = DynamoOptimizationPipeline(
                level = DynamoOptimizationLevel.O3,
                intrinsicRegistry = optReg.buildIntrinsicRegistry(),
                customPasses = optReg.irPasses
            ).optimizeModule(module)
            DynamoIrVerifier().verifyModule(optimized)

            val mainFn = optimized.functions.first { it.id == "main_hash" }
            val instrs = mainFn.blocks.flatMap { it.instructions }
            expect(instrs.none { it.opcode == DynamoOpcode.CALL_DIRECT }).toBe(true)
            expect(mainFn.constantPool.strings.contains("900150983cd24fb0d6963f7d28e17f72")).toBe(true)
            expect(mainFn.constantPool.strings.contains("a9993e364706816aba3e25717850c26c9cd0d89d")).toBe(true)
            expect(
                mainFn.constantPool.strings.contains(
                    "ba7816bf8f01cfea414140de5dae2223b00361a396177a9cb410ff61f20015ad"
                )
            ).toBe(true)
        }

        it("hoists kphp.hash.algo precompiled descriptors for dynamic data and runs planned runtime entrypoints") {
            val ext = HashExtension()
            val optReg = KphpDefaultOptimizationRegistrar()
            ext.registerOptimizations(optReg)

            val b = DynamoIrBuilder(
                "dyn_hash",
                params = listOf(DynamoParamDecl("payload", DynamoType.Str)),
                returnType = DynamoType.Str
            )
            b.createBlock("entry")
            val algoReg = b.allocReg(DynamoType.Str)
            val dataReg = b.allocReg(DynamoType.Str)
            val outReg = b.allocReg(DynamoType.Str)
            b.constStr(algoReg, "  SHA-256 ")
            b.loadParam(dataReg, 0)
            b.callDirect(outReg, "hash", intArrayOf(algoReg, dataReg))
            b.ret(outReg)

            val module = DynamoModule("hash_plan_mod", functions = listOf(b.build()), exports = listOf("dyn_hash"))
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
                    fn.constantPool.symbols.getOrNull(it.symbolIndex) == "__kphp_hash_planned"
            }).toBe(true)
            expect(optimized.precompiledArtifactPool.any {
                it.kindTag == HashExtension.ARTIFACT_KIND_ALGO && it.key == "sha256"
            }).toBe(true)

            // Unknown algorithm stays untouched
            val badB = DynamoIrBuilder(
                "bad_hash",
                params = listOf(DynamoParamDecl("payload", DynamoType.Str)),
                returnType = DynamoType.Dynamic
            )
            badB.createBlock("entry")
            val badAlgo = badB.allocReg(DynamoType.Str)
            val badData = badB.allocReg(DynamoType.Str)
            val badOut = badB.allocReg(DynamoType.Dynamic)
            badB.constStr(badAlgo, "nonexistent-algo")
            badB.loadParam(badData, 0)
            badB.callDirect(badOut, "hash", intArrayOf(badAlgo, badData))
            badB.ret(badOut)
            val badOpt = DynamoOptimizationPipeline(
                level = DynamoOptimizationLevel.O3,
                intrinsicRegistry = optReg.buildIntrinsicRegistry(),
                customPasses = optReg.irPasses
            ).optimizeModule(DynamoModule("bad_hash_mod", functions = listOf(badB.build()), exports = listOf("bad_hash")))
            val badCall = badOpt.functions.first().blocks.first().instructions.first { it.opcode == DynamoOpcode.CALL_DIRECT }
            expect(badOpt.functions.first().constantPool.symbols[badCall.symbolIndex]).toBe("hash")

            // Materializer, pure intrinsic evaluator, AST optimizer, and planned runtime entrypoints
            val plan = optReg.materializeArtifact(
                DynamoPrecompiledArtifactDescriptor(HashExtension.ARTIFACT_KIND_ALGO, "SHA-256")
            ) as HashAlgoPlan
            expect(plan.normalizedAlgo).toBe("sha256")
            expect(plan.digestLengthBytes).toBe(32)
            expect(plan.isSupported).toBe(true)

            val reg = optReg.buildIntrinsicRegistry()
            expect(reg.evaluate("md5", listOf("abc"))).toEqual(DynamoConstantEvalResult.Value("900150983cd24fb0d6963f7d28e17f72"))
            expect(reg.evaluate("sha1", listOf("abc"))).toEqual(DynamoConstantEvalResult.Value("a9993e364706816aba3e25717850c26c9cd0d89d"))
            expect(reg.evaluate("crc32", listOf("123456789"))).toEqual(DynamoConstantEvalResult.Value(0xCBF43926L))
            expect(reg.evaluate("hash", listOf("SHA-256", "abc"))).toEqual(
                DynamoConstantEvalResult.Value("ba7816bf8f01cfea414140de5dae2223b00361a396177a9cb410ff61f20015ad")
            )

            val astCtx = PhpOptimizationContext(PhpEngineCompileConfig.default())
            expect(optReg.astOptFuns["md5"]!!.optimize(astCtx, listOf(PhpCompileTimeValue.StrVal("abc"))))
                .toEqual(PhpOptResult.Value(PhpCompileTimeValue.StrVal("900150983cd24fb0d6963f7d28e17f72")))

            val engine = PhpEngine(extensions = listOf(ext))
            val ctx = engine.createContext()
            val planObj = PhpValue.PhpObject(engine.classes["stdclass"]!!, ctx, plan)
            expect(
                ctx.callFunction(
                    "__kphp_hash_planned",
                    listOf(PhpLiteralCell(planObj), PhpLiteralCell(PhpValue.PhpString.fromString("abc")))
                ).toPhpString()
            ).toBe("ba7816bf8f01cfea414140de5dae2223b00361a396177a9cb410ff61f20015ad")

            val hctx = ctx.callFunction("__kphp_hash_init_planned", listOf(PhpLiteralCell(planObj)))
            ctx.callFunction("hash_update", listOf(PhpLiteralCell(hctx), PhpLiteralCell(PhpValue.PhpString.fromString("abc"))))
            expect(ctx.callFunction("hash_final", listOf(PhpLiteralCell(hctx))).toPhpString())
                .toBe("ba7816bf8f01cfea414140de5dae2223b00361a396177a9cb410ff61f20015ad")
        }
    }
}

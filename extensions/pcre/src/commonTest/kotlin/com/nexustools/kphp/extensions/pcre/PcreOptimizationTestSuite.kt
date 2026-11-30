package com.nexustools.kphp.extensions.pcre

import com.nexustools.jitdynamo.ir.DynamoCmpPredicate
import com.nexustools.jitdynamo.ir.DynamoIrBuilder
import com.nexustools.jitdynamo.ir.DynamoIrVerifier
import com.nexustools.jitdynamo.ir.DynamoModule
import com.nexustools.jitdynamo.ir.DynamoOpcode
import com.nexustools.jitdynamo.ir.DynamoParamDecl
import com.nexustools.jitdynamo.ir.DynamoPrecompiledArtifactDescriptor
import com.nexustools.jitdynamo.ir.DynamoRegexDialect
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
import com.nexustools.kphp.runtime.PhpVariableCell

@JestSuite
val pcreOptimizationTestSuite: JestSuiteNode = jestSuite("PcreOptimizationSuite") {
    describe("PcrePatternCache bounded 256-entry LRU cache") {
        it("evicts least-recently-used patterns on overflow and promotes MRU entries on hit") {
            val smallCache = PcrePatternCache(maxEntries = 3)
            smallCache.getOrCompile("/a/")
            smallCache.getOrCompile("/b/")
            smallCache.getOrCompile("/c/")
            expect(smallCache.size).toBe(3)
            expect(smallCache.missCount).toBe(3L)

            // Hit /a/ so /b/ becomes LRU
            expect(smallCache.getOrCompile("/a/").rawPattern).toBe("/a/")
            expect(smallCache.hitCount).toBe(1L)

            // Insert /d/ -> /b/ must be evicted
            smallCache.getOrCompile("/d/")
            expect(smallCache.size).toBe(3)
            expect(smallCache.evictionCount).toBe(1L)
            expect(smallCache.getIfPresent("/b/")).toBeNull()
            expect(smallCache.getIfPresent("/a/")).toBeNotNull()
            expect(smallCache.getIfPresent("/c/")).toBeNotNull()
            expect(smallCache.getIfPresent("/d/")).toBeNotNull()

            // Default 256-entry bound test
            val defaultCache = PcrePatternCache()
            expect(defaultCache.maxEntries).toBe(256)
            for (i in 0 until 260) {
                defaultCache.getOrCompile("/p$i/")
            }
            expect(defaultCache.size).toBe(256)
            expect(defaultCache.evictionCount).toBe(4L)
            expect(defaultCache.getIfPresent("/p0/")).toBeNull()
            expect(defaultCache.getIfPresent("/p259/")).toBeNotNull()

            defaultCache.clear()
            expect(defaultCache.size).toBe(0)
        }
    }

    describe("PcreIrOptimizationPass constant folding, IPSCCP/inlining propagation, and LICM hoisting") {
        it("folds constant preg_quote, preg_match, preg_match_all, preg_replace, preg_filter, and preg_split at compile time") {
            val ext = PcreExtension()
            val optReg = KphpDefaultOptimizationRegistrar()
            ext.registerOptimizations(optReg)

            val b = DynamoIrBuilder("test_fold", returnType = DynamoType.Str)
            b.createBlock("entry")

            val qStr = b.allocReg(DynamoType.Str)
            val qDelim = b.allocReg(DynamoType.Str)
            val qRes = b.allocReg(DynamoType.Str)
            b.constStr(qStr, "a/b.c")
            b.constStr(qDelim, "/")
            b.callDirect(qRes, "preg_quote", intArrayOf(qStr, qDelim))

            val pat1 = b.allocReg(DynamoType.Str)
            val subj1 = b.allocReg(DynamoType.Str)
            val mRes = b.allocReg(DynamoType.I64)
            b.constStr(pat1, "/^id-(\\d+)$/i")
            b.constStr(subj1, "ID-42")
            b.callDirect(mRes, "preg_match", intArrayOf(pat1, subj1))

            val pat2 = b.allocReg(DynamoType.Str)
            val subj2 = b.allocReg(DynamoType.Str)
            val mAllRes = b.allocReg(DynamoType.I64)
            b.constStr(pat2, "/\\d+/")
            b.constStr(subj2, "a1 b22 c333")
            b.callDirect(mAllRes, "preg_match_all", intArrayOf(pat2, subj2))

            val pat3 = b.allocReg(DynamoType.Str)
            val rep3 = b.allocReg(DynamoType.Str)
            val subj3 = b.allocReg(DynamoType.Str)
            val rRes = b.allocReg(DynamoType.Str)
            b.constStr(pat3, "/(\\w+)=(\\d+)/")
            b.constStr(rep3, "$2:$1")
            b.constStr(subj3, "x=9")
            b.callDirect(rRes, "preg_replace", intArrayOf(pat3, rep3, subj3))

            val pat4 = b.allocReg(DynamoType.Str)
            val subj4 = b.allocReg(DynamoType.Str)
            val sRes = b.allocReg(DynamoType.Dynamic)
            b.constStr(pat4, "/,\\s*/")
            b.constStr(subj4, "one, two, three")
            b.callDirect(sRes, "preg_split", intArrayOf(pat4, subj4))

            val outArr = b.allocReg(DynamoType.Dynamic)
            b.newArray(outArr, intArrayOf(qRes, mRes, mAllRes, rRes, sRes))
            b.ret(outArr)

            val module = DynamoModule("pcre_fold", functions = listOf(b.build()), exports = listOf("test_fold"))
            val pipeline = DynamoOptimizationPipeline(
                level = DynamoOptimizationLevel.O3,
                intrinsicRegistry = optReg.buildIntrinsicRegistry(),
                customPasses = optReg.irPasses
            )
            val optimized = pipeline.optimizeModule(module)
            DynamoIrVerifier().verifyModule(optimized)

            val fn = optimized.functions.first()
            val allInstrs = fn.blocks.flatMap { it.instructions }
            expect(allInstrs.none { it.opcode == DynamoOpcode.CALL_DIRECT }).toBe(true)
            expect(fn.constantPool.strings.contains("a\\/b\\.c")).toBe(true)
            expect(fn.constantPool.strings.contains("9:x")).toBe(true)
            expect(fn.constantPool.strings.contains("one")).toBe(true)
            expect(fn.constantPool.strings.contains("three")).toBe(true)
            expect(fn.constantPool.ints.contains(3L)).toBe(true)
        }

        it("hoists precompiled regex via LOAD_PRECOMPILED_OBJECT across inlined helper wrappers and loops") {
            val ext = PcreExtension()
            val optReg = KphpDefaultOptimizationRegistrar()
            ext.registerOptimizations(optReg)

            // Helper function: helper_match(pattern, subject) -> preg_match(pattern, subject)
            val hb = DynamoIrBuilder(
                "helper_match",
                params = listOf(
                    DynamoParamDecl("pattern", DynamoType.Str),
                    DynamoParamDecl("subject", DynamoType.Str)
                ),
                returnType = DynamoType.Dynamic
            )
            hb.createBlock("entry")
            val hPat = hb.allocReg(DynamoType.Str)
            val hSubj = hb.allocReg(DynamoType.Str)
            val hOut = hb.allocReg(DynamoType.Dynamic)
            hb.loadParam(hPat, 0)
            hb.loadParam(hSubj, 1)
            hb.callDirect(hOut, "preg_match", intArrayOf(hPat, hSubj))
            hb.ret(hOut)

            // Caller with a loop calling helper_match("#(?P<num>\\d+)#i", paramSubj)
            val cb = DynamoIrBuilder(
                "caller_loop",
                params = listOf(DynamoParamDecl("subj", DynamoType.Str)),
                returnType = DynamoType.Dynamic
            )
            val entry = cb.createBlock("entry")
            val header = cb.createBlock("loop_header")
            val body = cb.createBlock("loop_body")
            val exit = cb.createBlock("exit")

            cb.switchToBlock(entry)
            val subjReg = cb.allocReg(DynamoType.Str)
            val patReg = cb.allocReg(DynamoType.Str)
            val iReg = cb.allocReg(DynamoType.I64)
            val limitReg = cb.allocReg(DynamoType.I64)
            val oneReg = cb.allocReg(DynamoType.I64)
            val accReg = cb.allocReg(DynamoType.Dynamic)
            cb.loadParam(subjReg, 0)
            cb.constStr(patReg, "#(?P<num>\\d+)#i")
            cb.constI64(iReg, 0L)
            cb.constI64(limitReg, 4L)
            cb.constI64(oneReg, 1L)
            cb.constI64(accReg, 0L)
            cb.jump(header)

            cb.switchToBlock(header)
            val condReg = cb.allocReg(DynamoType.Bool)
            cb.cmpI64(condReg, iReg, limitReg, DynamoCmpPredicate.LT)
            cb.branchIfTrue(condReg, body, exit)

            cb.switchToBlock(body)
            val callDst = cb.allocReg(DynamoType.Dynamic)
            cb.callDirect(callDst, "helper_match", intArrayOf(patReg, subjReg))
            cb.move(accReg, callDst)
            cb.addI64(iReg, iReg, oneReg)
            cb.jump(header)

            cb.switchToBlock(exit)
            cb.ret(accReg)

            val module = DynamoModule(
                name = "pcre_inline_licm",
                functions = listOf(hb.build(), cb.build()),
                exports = listOf("caller_loop")
            )
            val pipeline = DynamoOptimizationPipeline(
                level = DynamoOptimizationLevel.O3,
                intrinsicRegistry = optReg.buildIntrinsicRegistry(),
                customPasses = optReg.irPasses
            )
            val optimized = pipeline.optimizeModule(module)
            DynamoIrVerifier().verifyModule(optimized)

            val callerFn = optimized.functions.first { it.id == "caller_loop" }
            val allInstrs = callerFn.blocks.flatMap { it.instructions }

            // Inlined helper + PcreIrOptimizationPass rewrote preg_match -> __kphp_pcre_match_precompiled
            val hasPrecompiledCall = allInstrs.any {
                it.opcode == DynamoOpcode.CALL_DIRECT &&
                    callerFn.constantPool.symbols.getOrNull(it.symbolIndex) == "__kphp_pcre_match_precompiled"
            }
            expect(hasPrecompiledCall).toBe(true)

            // LOAD_PRECOMPILED_OBJECT hoisted into entry preheader (outside the loop)
            expect(callerFn.blocks[0].instructions.any { it.opcode == DynamoOpcode.LOAD_PRECOMPILED_OBJECT }).toBe(true)
            expect(callerFn.blocks.drop(1).all { blk ->
                blk.instructions.none { it.opcode == DynamoOpcode.LOAD_PRECOMPILED_OBJECT }
            }).toBe(true)

            expect(optimized.compiledRegexPool.any {
                it.dialect == DynamoRegexDialect.PCRE && it.delimiter == '#' && it.flags == "i" && it.namedGroups["num"] == 1
            }).toBe(true)
            expect(optimized.precompiledArtifactPool.any {
                it.kindTag == PcreExtension.ARTIFACT_KIND_PATTERN && it.key == "#(?P<num>\\d+)#i"
            }).toBe(true)
        }

        it("leaves invalid PCRE patterns untouched in IR and supports materializer, pure evaluators, AST optimizers, and precompiled runtime calls") {
            val ext = PcreExtension()
            val optReg = KphpDefaultOptimizationRegistrar()
            ext.registerOptimizations(optReg)

            // Materializer produces a genuine compiled PcrePattern
            val mat = optReg.materializeArtifact(
                DynamoPrecompiledArtifactDescriptor(PcreExtension.ARTIFACT_KIND_PATTERN, "/([a-z]+)/i")
            )
            expect(mat is PcrePattern).toBe(true)
            val compiledMat = mat as PcrePattern
            expect(compiledMat.groupCount).toBe(1)

            // Pure intrinsic evaluators
            val reg = optReg.buildIntrinsicRegistry()
            expect(reg.evaluate("preg_quote", listOf("a/b?", "/"))).toEqual(DynamoConstantEvalResult.Value("a\\/b\\?"))
            expect(reg.evaluate("preg_match", listOf("/^ok$/", "ok"))).toEqual(DynamoConstantEvalResult.Value(1L))
            expect(reg.evaluate("preg_match_all", listOf("/\\d/", "1a2b3"))).toEqual(DynamoConstantEvalResult.Value(3L))
            expect(reg.evaluate("preg_replace", listOf("/foo/", "bar", "foo1"))).toEqual(DynamoConstantEvalResult.Value("bar1"))
            expect(reg.evaluate("preg_filter", listOf("/zzz/", "bar", "foo1"))).toEqual(DynamoConstantEvalResult.Value(null))

            // PhpAstOptFun folding
            val astCtx = PhpOptimizationContext(PhpEngineCompileConfig.default())
            val astMatch = optReg.astOptFuns["preg_match"]!!.optimize(
                astCtx,
                listOf(PhpCompileTimeValue.StrVal("/^a/"), PhpCompileTimeValue.StrVal("abc"))
            )
            expect(astMatch).toEqual(PhpOptResult.Value(PhpCompileTimeValue.IntVal(1L)))

            val astSplit = optReg.astOptFuns["preg_split"]!!.optimize(
                astCtx,
                listOf(PhpCompileTimeValue.StrVal("/-/"), PhpCompileTimeValue.StrVal("a-b"))
            )
            expect(astSplit is PhpOptResult.Value).toBe(true)

            // Invalid pattern stays untouched in IR
            val badB = DynamoIrBuilder("bad_pcre", returnType = DynamoType.Dynamic)
            badB.createBlock("entry")
            val pReg = badB.allocReg(DynamoType.Str)
            val sReg = badB.allocReg(DynamoType.Str)
            val dReg = badB.allocReg(DynamoType.Dynamic)
            badB.constStr(pReg, "/[unclosed/")
            badB.constStr(sReg, "abc")
            badB.callDirect(dReg, "preg_match", intArrayOf(pReg, sReg))
            badB.ret(dReg)
            val badMod = DynamoModule("bad_mod", functions = listOf(badB.build()), exports = listOf("bad_pcre"))
            val badOpt = DynamoOptimizationPipeline(
                level = DynamoOptimizationLevel.O3,
                intrinsicRegistry = reg,
                customPasses = optReg.irPasses
            ).optimizeModule(badMod)
            val call = badOpt.functions.first().blocks.first().instructions.first { it.opcode == DynamoOpcode.CALL_DIRECT }
            expect(badOpt.functions.first().constantPool.symbols[call.symbolIndex]).toBe("preg_match")

            // Direct execution of precompiled runtime entrypoints on PhpEngine
            val engine = PhpEngine(extensions = listOf(ext))
            val ctx = engine.createContext()
            val patObj = PhpValue.PhpObject(engine.classes["stdclass"]!!, ctx, compiledMat)
            val outMatches = PhpVariableCell(PhpValue.PhpNull)
            val hit = ctx.callFunction(
                "__kphp_pcre_match_precompiled",
                listOf(PhpLiteralCell(patObj), PhpLiteralCell(PhpValue.PhpString.fromString("Hello")), outMatches)
            )
            expect(hit.toPhpInt()).toBe(1L)
            expect((outMatches.get() as PhpValue.PhpArray)[1L]?.toPhpString()).toBe("Hello")

            val replaced = ctx.callFunction(
                "__kphp_pcre_replace_precompiled",
                listOf(
                    PhpLiteralCell(PhpValue.PhpArray.assocOf("rawPattern" to PhpValue.PhpString.fromString("/\\d+/"))),
                    PhpLiteralCell(PhpValue.PhpString.fromString("#")),
                    PhpLiteralCell(PhpValue.PhpString.fromString("a12b34"))
                )
            ).toPhpString()
            expect(replaced).toBe("a#b#")
        }
    }
}

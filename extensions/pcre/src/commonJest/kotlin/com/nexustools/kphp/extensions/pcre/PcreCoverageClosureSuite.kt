package com.nexustools.kphp.extensions.pcre

import com.nexustools.jitdynamo.ir.DynamoIrBuilder
import com.nexustools.jitdynamo.ir.DynamoIrVerifier
import com.nexustools.jitdynamo.ir.DynamoModule
import com.nexustools.jitdynamo.ir.DynamoOpcode
import com.nexustools.jitdynamo.ir.DynamoParamDecl
import com.nexustools.jitdynamo.ir.DynamoType
import com.nexustools.jitdynamo.ir.opt.DynamoConstantEvalResult
import com.nexustools.jitdynamo.ir.opt.DynamoOptimizationLevel
import com.nexustools.jitdynamo.ir.opt.DynamoOptimizationPipeline
import com.nexustools.knode.jest.dsl.JestSuite
import com.nexustools.knode.jest.dsl.JestSuiteNode
import com.nexustools.knode.jest.dsl.expect
import com.nexustools.knode.jest.dsl.jestSuite
import com.nexustools.kphp.abi.KphpAbiValue
import com.nexustools.kphp.abi.KphpDefaultOptimizationRegistrar
import com.nexustools.kphp.abi.KphpInMemoryExtensionRegistrar
import com.nexustools.kphp.optimizer.PhpCompileTimeValue
import com.nexustools.kphp.optimizer.PhpEngineCompileConfig
import com.nexustools.kphp.optimizer.PhpOptResult
import com.nexustools.kphp.optimizer.PhpOptimizationContext
import com.nexustools.kphp.runtime.PhpEngine
import com.nexustools.kphp.runtime.PhpLiteralCell
import com.nexustools.kphp.runtime.PhpValue
import com.nexustools.kphp.runtime.PhpVariableCell

@JestSuite
val pcreCoverageClosureSuite: JestSuiteNode = jestSuite("PcreCoverageClosureSuite") {
    describe("PcreCompiler syntax features, PcreMatcher POSIX/backref/UTF-8/backtrack errors, and preg_* edge cases") {
        it("covers atomic groups, inline flags, lookarounds, POSIX classes, \\Q..\\E, \\g/\\k/\\x/\\u/octal escapes, and named captures") {
            val engine = PhpEngine(extensions = listOf(PcreExtension()))
            val ctx = engine.createContext()

            val m = PhpVariableCell(PhpValue.PhpNull)
            // Atomic group + inline modifier (?i:...) + (?#comment) + \Q...\E + \x{...} + octal + named group (?<tag>...) + \k<tag> + (?P=tag)
            expect(ctx.callFunction("preg_match", listOf(
                PhpLiteralCell(PhpValue.PhpString.fromString("/(?>a+)(?i:bc)(?#cmt)\\Q.*\\E(?<tag>[a-z]+)-\\k<tag>-(?P=tag)/")),
                PhpLiteralCell(PhpValue.PhpString.fromString("aaaBC.*xy-xy-xy")),
                m,
                PhpLiteralCell(PhpValue.PhpInt(PcreExtension.PREG_UNMATCHED_AS_NULL.toLong()))
            )).toPhpInt()).toBe(1L)
            expect((m.get() as PhpValue.PhpArray)["tag"]?.toPhpString()).toBe("xy")

            // Lookarounds (?=...), (?!...), (?<=...), (?<!...)
            expect(ctx.callFunction("preg_match", listOf(
                PhpLiteralCell(PhpValue.PhpString.fromString("/(?<!no-)\\b(ok)(?=\\d)/")),
                PhpLiteralCell(PhpValue.PhpString.fromString("no-ok1 ok2"))
            )).toPhpInt()).toBe(1L)

            // POSIX classes inside character classes
            expect(ctx.callFunction("preg_match", listOf(
                PhpLiteralCell(PhpValue.PhpString.fromString("/^[[:xdigit:]]+[[:blank:]]+[[:punct:]]+[[:cntrl:]]?$/")),
                PhpLiteralCell(PhpValue.PhpString.fromString("deadBEEF \t!?"))
            )).toPhpInt()).toBe(1L)

            // \g{1}, \g{-1}, \x41, \u0042, \u{1F600}, [\103], \041, \h, \v, \R, \A, \Z, \z
            expect(ctx.callFunction("preg_match", listOf(
                PhpLiteralCell(PhpValue.PhpString.fromString("/\\A(\\x41\\u0042[\\103]\\041)\\h+\\g{1}\\g{-1}\\R\\z/u")),
                PhpLiteralCell(PhpValue.PhpString.fromString("ABC! ABC!ABC!\n"))
            )).toPhpInt()).toEqual(1L)

            // preg_replace_callback_array & preg_filter & array subjects
            val cbCount = PhpVariableCell(PhpValue.PhpNull)
            val arrMap = PhpValue.PhpArray.assocOf(
                "/\\d+/" to PhpValue.PhpClosure { _, args ->
                    val cap = args[0].get() as PhpValue.PhpArray
                    PhpValue.PhpString.fromString("[${cap[0L]!!.toPhpString()}]")
                },
                "/[a-z]+/" to PhpValue.PhpClosure { _, args ->
                    val cap = args[0].get() as PhpValue.PhpArray
                    PhpValue.PhpString.fromString(cap[0L]!!.toPhpString().uppercase())
                }
            )
            val cbArrayOut = ctx.callFunction("preg_replace_callback_array", listOf(
                PhpLiteralCell(arrMap),
                PhpLiteralCell(PhpValue.PhpArray.listOf(PhpValue.PhpString.fromString("a1"), PhpValue.PhpString.fromString("b22"))),
                PhpLiteralCell(PhpValue.PhpInt(-1L)),
                cbCount
            )) as PhpValue.PhpArray
            expect(cbArrayOut[0L]?.toPhpString()).toBe("A[1]")
            expect(cbCount.get().toPhpInt()).toBe(4L)

            // preg_filter on array & scalar non-match
            val filtered = ctx.callFunction("preg_filter", listOf(
                PhpLiteralCell(PhpValue.PhpString.fromString("/\\d+/")),
                PhpLiteralCell(PhpValue.PhpString.fromString("N")),
                PhpLiteralCell(PhpValue.PhpArray.listOf(PhpValue.PhpString.fromString("a1"), PhpValue.PhpString.fromString("no")))
            )) as PhpValue.PhpArray
            expect(filtered.size).toBe(1)
            expect(filtered[0L]?.toPhpString()).toBe("aN")
            expect(ctx.callFunction("preg_filter", listOf(
                PhpLiteralCell(PhpValue.PhpString.fromString("/\\d+/")),
                PhpLiteralCell(PhpValue.PhpString.fromString("N")),
                PhpLiteralCell(PhpValue.PhpString.fromString("no-digits"))
            ))).toBe(PhpValue.PhpNull)

            // preg_grep normal & PREG_GREP_INVERT
            val grepInv = ctx.callFunction("preg_grep", listOf(
                PhpLiteralCell(PhpValue.PhpString.fromString("/\\d+/")),
                PhpLiteralCell(PhpValue.PhpArray.listOf(PhpValue.PhpString.fromString("1a"), PhpValue.PhpString.fromString("bc"))),
                PhpLiteralCell(PhpValue.PhpInt(PcreExtension.PREG_GREP_INVERT.toLong()))
            )) as PhpValue.PhpArray
            expect(grepInv[1L]?.toPhpString()).toBe("bc")

            // preg_split with PREG_SPLIT_OFFSET_CAPTURE & limit
            val splitOut = ctx.callFunction("preg_split", listOf(
                PhpLiteralCell(PhpValue.PhpString.fromString("/,/")),
                PhpLiteralCell(PhpValue.PhpString.fromString("a,,b,c")),
                PhpLiteralCell(PhpValue.PhpInt(2L)),
                PhpLiteralCell(PhpValue.PhpInt(PcreExtension.PREG_SPLIT_OFFSET_CAPTURE.toLong()))
            )) as PhpValue.PhpArray
            expect((splitOut[1L] as PhpValue.PhpArray)[0L]?.toPhpString()).toBe(",b,c")

            // preg_match_all default PREG_PATTERN_ORDER with optional unmatched group + PREG_UNMATCHED_AS_NULL + PREG_OFFSET_CAPTURE
            val allPatOrder = PhpVariableCell(PhpValue.PhpNull)
            expect(ctx.callFunction("preg_match_all", listOf(
                PhpLiteralCell(PhpValue.PhpString.fromString("/(?<k>[a-z])(\\d)?/")),
                PhpLiteralCell(PhpValue.PhpString.fromString("a1 b")),
                allPatOrder,
                PhpLiteralCell(PhpValue.PhpInt((PcreExtension.PREG_PATTERN_ORDER or PcreExtension.PREG_UNMATCHED_AS_NULL or PcreExtension.PREG_OFFSET_CAPTURE).toLong()))
            )).toPhpInt()).toBe(2L)
            val patCols = allPatOrder.get() as PhpValue.PhpArray
            expect((patCols[2L] as PhpValue.PhpArray)[1L] as PhpValue.PhpArray).toBeNotNull()

            // Error states: compile error, bad UTF-8, backtrack limit exceeded, preg_last_error + preg_last_error_msg
            val warnings = mutableListOf<String>()
            ctx.setErrorHandler(
                PhpValue.PhpClosure { _, callArgs ->
                    warnings.add(callArgs[1].get().toPhpString())
                    PhpValue.PhpBool.TRUE
                }
            )
            expect(ctx.callFunction("preg_match", listOf(PhpLiteralCell(PhpValue.PhpString.fromString("/[unclosed")), PhpLiteralCell(PhpValue.PhpString.fromString("a"))))).toBe(PhpValue.PhpBool.FALSE)
            expect(ctx.callFunction("preg_last_error").toPhpInt()).toBe(PcreExtension.PREG_INTERNAL_ERROR.toLong())
            expect(ctx.callFunction("preg_last_error_msg").toPhpString()).toBe("Internal error")

            val badUtf8 = PhpValue.PhpString.fromBytes(byteArrayOf(0xFF.toByte(), 0xFE.toByte()))
            expect(ctx.callFunction("preg_match", listOf(PhpLiteralCell(PhpValue.PhpString.fromString("/a/u")), PhpLiteralCell(badUtf8)))).toBe(PhpValue.PhpBool.FALSE)
            expect(ctx.callFunction("preg_last_error").toPhpInt()).toBe(PcreExtension.PREG_BAD_UTF8_ERROR.toLong())
            expect(ctx.callFunction("preg_last_error_msg").toPhpString()).toContain("UTF-8")

            expect(ctx.callFunction("preg_match", listOf(PhpLiteralCell(PhpValue.PhpString.fromString("/(a+)+b/")), PhpLiteralCell(PhpValue.PhpString.fromString("aaaaaaaaaaaaaaaaaaaaaa!"))))).toBe(PhpValue.PhpBool.FALSE)
            expect(ctx.callFunction("preg_last_error").toPhpInt()).toBe(PcreExtension.PREG_BACKTRACK_LIMIT_ERROR.toLong())
            expect(ctx.callFunction("preg_last_error_msg").toPhpString()).toContain("Backtrack")

            // Compile errors directly in PcreCompiler
            for (badPat in listOf("", "/abc", "/(?<x>a)(?<x>b)/", "/\\g{/", "/\\kx/", "/\\x{/", "/\\u12/", "/(?z)/")) {
                var threw = false
                try {
                    PcreCompiler.compile(badPat)
                } catch (_: PcreCompiler.PcreCompileException) {
                    threw = true
                }
                expect(threw).toBe(true)
            }

            ctx.close()
            engine.close()
        }
    }

    describe("PcreExtension standalone ABI, AST optimizers, and PcreIrOptimizationPass edge cases") {
        it("registers in KphpInMemoryExtensionRegistrar and exercises AST/IR optimization edge paths") {
            val reg = KphpInMemoryExtensionRegistrar()
            PcreExtension().register(reg)
            expect(reg.invokeFunction("preg_quote", listOf(KphpAbiValue.Str("a/b"), KphpAbiValue.Str("/"))).asString()).toBe("a\\/b")
            reg.shutdown()

            val optReg = KphpDefaultOptimizationRegistrar()
            PcreExtension().registerOptimizations(optReg)

            expect(optReg.evaluatePureIntrinsic("preg_quote", listOf("a.b"))).toEqual(DynamoConstantEvalResult.Value("a\\.b"))
            expect(optReg.evaluatePureIntrinsic("preg_match", listOf("/bad", "a"))).toEqual(DynamoConstantEvalResult.Leave)
            expect(optReg.evaluatePureIntrinsic("preg_match_all", listOf("/bad", "a"))).toEqual(DynamoConstantEvalResult.Leave)
            expect(optReg.evaluatePureIntrinsic("preg_filter", listOf("/\\d+/", "X", "abc"))).toEqual(DynamoConstantEvalResult.Value(null))

            val astCtx = PhpOptimizationContext(PhpEngineCompileConfig.default())
            expect(optReg.astOptFuns["preg_quote"]!!.optimize(astCtx, listOf(PhpCompileTimeValue.StrVal("a/b"), PhpCompileTimeValue.NullVal)) is PhpOptResult.Value).toBe(true)
            expect(optReg.astOptFuns["preg_match"]!!.optimize(astCtx, listOf(PhpCompileTimeValue.StrVal("/a/"), PhpCompileTimeValue.StrVal("ba"))) is PhpOptResult.Value).toBe(true)
            expect(optReg.astOptFuns["preg_match_all"]!!.optimize(astCtx, listOf(PhpCompileTimeValue.StrVal("/a/"), PhpCompileTimeValue.StrVal("aba"))) is PhpOptResult.Value).toBe(true)
            expect(optReg.astOptFuns["preg_filter"]!!.optimize(astCtx, listOf(PhpCompileTimeValue.StrVal("/9/"), PhpCompileTimeValue.StrVal("x"), PhpCompileTimeValue.StrVal("abc")))).toEqual(PhpOptResult.Value(PhpCompileTimeValue.NullVal))
            expect(optReg.astOptFuns["preg_split"]!!.optimize(astCtx, listOf(PhpCompileTimeValue.StrVal("/,/"), PhpCompileTimeValue.StrVal("a,b"), PhpCompileTimeValue.IntVal(2L), PhpCompileTimeValue.IntVal(0L))) is PhpOptResult.Value).toBe(true)

            // IR optimization pass: preg_quote fold + preg_filter null fold + preg_split array fold + preg_grep/preg_replace_callback precompiled rewrite
            val b = DynamoIrBuilder("pcre_ir_cov", params = listOf(DynamoParamDecl("dyn", DynamoType.Dynamic)), returnType = DynamoType.Dynamic)
            b.createBlock("entry")
            val pDyn = b.allocReg(DynamoType.Dynamic); b.loadParam(pDyn, 0)
            val sPat = b.allocReg(DynamoType.Str); b.constStr(sPat, "/\\d+/")
            val sSplitPat = b.allocReg(DynamoType.Str); b.constStr(sSplitPat, "/,/")
            val sQ = b.allocReg(DynamoType.Str); b.constStr(sQ, "a.b")
            val sSubjNoMatch = b.allocReg(DynamoType.Str); b.constStr(sSubjNoMatch, "abc")
            val sSplitSubj = b.allocReg(DynamoType.Str); b.constStr(sSplitSubj, "x,y")
            val sRep = b.allocReg(DynamoType.Str); b.constStr(sRep, "N")
            val sNull = b.allocReg(DynamoType.Dynamic); b.constNull(sNull)

            val rQ = b.allocReg(DynamoType.Dynamic); b.callDirect(rQ, "preg_quote", intArrayOf(sQ, sNull))
            val rFilt = b.allocReg(DynamoType.Dynamic); b.callDirect(rFilt, "preg_filter", intArrayOf(sPat, sRep, sSubjNoMatch))
            val rSplit = b.allocReg(DynamoType.Dynamic); b.callDirect(rSplit, "preg_split", intArrayOf(sSplitPat, sSplitSubj))
            val rGrep = b.allocReg(DynamoType.Dynamic); b.callDirect(rGrep, "preg_grep", intArrayOf(sPat, pDyn))
            val rCb = b.allocReg(DynamoType.Dynamic); b.callDirect(rCb, "preg_replace_callback", intArrayOf(sPat, pDyn, pDyn))
            val out = b.allocReg(DynamoType.Dynamic)
            b.newArray(out, intArrayOf(rQ, rFilt, rSplit, rGrep, rCb))
            b.ret(out)

            val mod = DynamoModule("pcre_cov_mod", functions = listOf(b.build()), exports = listOf("pcre_ir_cov"))
            val optimized = DynamoOptimizationPipeline(
                level = DynamoOptimizationLevel.O3,
                intrinsicRegistry = optReg.buildIntrinsicRegistry(),
                customPasses = optReg.irPasses
            ).optimizeModule(mod)
            val fn = optimized.functions.first()
            val callees = fn.blocks.flatMap { it.instructions }
                .filter { it.opcode == DynamoOpcode.CALL_DIRECT }
                .mapNotNull { fn.constantPool.symbols.getOrNull(it.symbolIndex) }
            expect(callees.contains("__kphp_pcre_grep_precompiled")).toBe(true)
            expect(callees.contains("__kphp_pcre_replace_callback_precompiled")).toBe(true)
        }

        it("covers PcreCompiler paired delimiters, modifiers, escapes, and PcreMatcher UTF-8/POSIX/anchor edge cases") {
            val engine = PhpEngine(extensions = listOf(PcreExtension()))
            val ctx = engine.createContext()
            ctx.setErrorHandler(PhpValue.PhpClosure { _, _ -> PhpValue.PhpBool.TRUE })

            expect(ctx.callFunction("preg_last_error_msg").toPhpString()).toBe("No error")

            // Paired delimiters (), [], {}, <> with nested delimiters + modifiers m, D, A, J, whitespace
            expect(ctx.callFunction("preg_match", listOf(
                PhpLiteralCell(PhpValue.PhpString.fromString("(a(b)c)")),
                PhpLiteralCell(PhpValue.PhpString.fromString("xabcy"))
            )).toPhpInt()).toBe(1L)
            expect(ctx.callFunction("preg_match", listOf(
                PhpLiteralCell(PhpValue.PhpString.fromString("[a[0-9]]mDA J ")),
                PhpLiteralCell(PhpValue.PhpString.fromString("a5"))
            )).toPhpInt()).toBe(1L)
            expect(ctx.callFunction("preg_match", listOf(
                PhpLiteralCell(PhpValue.PhpString.fromString("{^(?<dup>a)|(?<dup>b)$}mJ")),
                PhpLiteralCell(PhpValue.PhpString.fromString("x\nb"))
            )).toPhpInt()).toBe(1L)
            expect(ctx.callFunction("preg_match", listOf(
                PhpLiteralCell(PhpValue.PhpString.fromString("<^ab$>D")),
                PhpLiteralCell(PhpValue.PhpString.fromString("ab\n"))
            )).toPhpInt()).toBe(0L)
            expect(ctx.callFunction("preg_match", listOf(
                PhpLiteralCell(PhpValue.PhpString.fromString("<^ab$>")),
                PhpLiteralCell(PhpValue.PhpString.fromString("ab\n"))
            )).toPhpInt()).toBe(1L)

            // Alternation with empty branch, inline flags (?-i) / (?msxU:...), lazy + ungreedy U, non-quantifier braces, \Q\E, \Qa\E
            expect(ctx.callFunction("preg_match", listOf(
                PhpLiteralCell(PhpValue.PhpString.fromString("/(a|)/")),
                PhpLiteralCell(PhpValue.PhpString.fromString(""))
            )).toPhpInt()).toBe(1L)
            expect(ctx.callFunction("preg_match", listOf(
                PhpLiteralCell(PhpValue.PhpString.fromString("/(?i)ab(?-i)CD/")),
                PhpLiteralCell(PhpValue.PhpString.fromString("AbCD"))
            )).toPhpInt()).toBe(1L)
            expect(ctx.callFunction("preg_match", listOf(
                PhpLiteralCell(PhpValue.PhpString.fromString("/(?msxU:^a .+? b$)/")),
                PhpLiteralCell(PhpValue.PhpString.fromString("a\nxb"))
            )).toPhpInt()).toBe(1L)
            expect(ctx.callFunction("preg_match", listOf(
                PhpLiteralCell(PhpValue.PhpString.fromString("/a{foo}\\Q\\E\\Qx\\E/")),
                PhpLiteralCell(PhpValue.PhpString.fromString("a{foo}x"))
            )).toPhpInt()).toBe(1L)
            expect(ctx.callFunction("preg_match", listOf(
                PhpLiteralCell(PhpValue.PhpString.fromString("/a+?/U")),
                PhpLiteralCell(PhpValue.PhpString.fromString("aaa"))
            )).toPhpInt()).toBe(1L)

            // \g{name}, \g1, \k'tag', \k{tag}, \x{4a}, \u{1f600}, surrogate pair literal in /u, [a-\d]
            expect(ctx.callFunction("preg_match", listOf(
                PhpLiteralCell(PhpValue.PhpString.fromString("/(?<t>[a-z])\\g{t}\\g1\\k't'\\k{t}\\x{4A}\\u{1f600}/u")),
                PhpLiteralCell(PhpValue.PhpString.fromString("aaaaaJ\uD83D\uDE00"))
            )).toPhpInt()).toBe(1L)
            expect(ctx.callFunction("preg_match", listOf(
                PhpLiteralCell(PhpValue.PhpString.fromString("/\uD83D\uDE00/u")),
                PhpLiteralCell(PhpValue.PhpString.fromString("\uD83D\uDE00"))
            )).toPhpInt()).toBe(1L)
            expect(ctx.callFunction("preg_match", listOf(
                PhpLiteralCell(PhpValue.PhpString.fromString("/[a-\\d]+/")),
                PhpLiteralCell(PhpValue.PhpString.fromString("a-9"))
            )).toPhpInt()).toBe(1L)

            // PcreMatcher anchors/shorthands/POSIX/CRLF/atomic fail/zero-len findAll/UTF-8 error modes
            expect(ctx.callFunction("preg_match", listOf(
                PhpLiteralCell(PhpValue.PhpString.fromString("/.\\R\\Z/")),
                PhpLiteralCell(PhpValue.PhpString.fromString("x\r\n"))
            )).toPhpInt()).toBe(1L)
            expect(ctx.callFunction("preg_match", listOf(
                PhpLiteralCell(PhpValue.PhpString.fromString("/\\G\\Ba\\D\\W\\S\\H\\v\\V/")),
                PhpLiteralCell(PhpValue.PhpString.fromString("xaZ!x!\nx"))
            )).toPhpInt()).toBe(0L)
            expect(ctx.callFunction("preg_match", listOf(
                PhpLiteralCell(PhpValue.PhpString.fromString("/\\Ba\\D\\W\\S\\H\\v\\V/")),
                PhpLiteralCell(PhpValue.PhpString.fromString("xaZ!x!\nx"))
            )).toPhpInt()).toBe(1L)
            expect(ctx.callFunction("preg_match", listOf(
                PhpLiteralCell(PhpValue.PhpString.fromString("/[[:alnum:]][[:alpha:]][[:ascii:]][[:digit:]][[:graph:]][[:lower:]][[:print:]][[:space:]][[:upper:]][[:word:]]/")),
                PhpLiteralCell(PhpValue.PhpString.fromString("1a~9!z \tA_"))
            )).toPhpInt()).toBe(1L)
            expect(ctx.callFunction("preg_match", listOf(
                PhpLiteralCell(PhpValue.PhpString.fromString("/[[:nope:]]/")),
                PhpLiteralCell(PhpValue.PhpString.fromString("a"))
            )).toPhpInt()).toBe(0L)
            expect(ctx.callFunction("preg_match", listOf(
                PhpLiteralCell(PhpValue.PhpString.fromString("/(?>a+)ab/")),
                PhpLiteralCell(PhpValue.PhpString.fromString("aab"))
            )).toPhpInt()).toBe(0L)
            expect(ctx.callFunction("preg_match", listOf(
                PhpLiteralCell(PhpValue.PhpString.fromString("/./")),
                PhpLiteralCell(PhpValue.PhpString.fromString("\n"))
            )).toPhpInt()).toBe(0L)
            expect(ctx.callFunction("preg_match_all", listOf(
                PhpLiteralCell(PhpValue.PhpString.fromString("/a*/u")),
                PhpLiteralCell(PhpValue.PhpString.fromString("b"))
            )).toPhpInt()).toBe(2L)

            val patSimple = PcreCompiler.compile("/\\d/")
            expect(PcreMatcher(patSimple, "a1b2".encodeToByteArray()).find(-2)?.startByte).toBe(3)
            expect(PcreMatcher(PcreCompiler.compile("/(a|)/"), "b".encodeToByteArray()).findAll().size).toBe(2)

            // Malformed UTF-8 variants: truncated 2/3/4-byte, bad continuation, overlong
            for (badBytes in listOf(
                byteArrayOf(0xC2.toByte()),
                byteArrayOf(0xE2.toByte(), 0x82.toByte()),
                byteArrayOf(0xE2.toByte(), 0x28.toByte(), 0xA1.toByte()),
                byteArrayOf(0xC0.toByte(), 0xAF.toByte()),
                byteArrayOf(0xED.toByte(), 0xA0.toByte(), 0x80.toByte())
            )) {
                expect(ctx.callFunction("preg_match", listOf(
                    PhpLiteralCell(PhpValue.PhpString.fromString("/a/u")),
                    PhpLiteralCell(PhpValue.PhpString.fromBytes(badBytes))
                ))).toBe(PhpValue.PhpBool.FALSE)
                expect(ctx.callFunction("preg_last_error").toPhpInt()).toBe(PcreExtension.PREG_BAD_UTF8_ERROR.toLong())
            }

            // Additional PcreCompileException branches
            for (badPat in listOf(
                "abc", "/a/Z", "/a)/", "/+/", "/(abc/", "/(?-z)a/", "/(?-i/", "/[z-a]/",
                "/\\g/", "/\\u12Z4/", "/\\u{/", "/\\x{/"
            )) {
                var threw = false
                try {
                    PcreCompiler.compile(badPat)
                } catch (_: PcreCompiler.PcreCompileException) {
                    threw = true
                }
                expect(threw).toBe(true)
            }

            ctx.close()
            engine.close()
        }

        it("covers preg_* replacement backrefs, precompiled entrypoints, AST/pure intrinsic error paths, and PcreIrOptimizationPass folding") {
            val reg = KphpInMemoryExtensionRegistrar()
            PcreExtension().register(reg)
            expect(reg.invokeFunction("preg_quote", listOf(KphpAbiValue.FloatVal(1.5), KphpAbiValue.Null)).asString()).toBe("1\\.5")
            expect(reg.invokeFunction("preg_quote", listOf(KphpAbiValue.Bool(true))).asString()).toBe("1")
            expect(reg.invokeFunction("preg_replace", listOf(
                KphpAbiValue.Str("/a/"),
                KphpAbiValue.Bytes(byteArrayOf(0x00, 0x01)),
                KphpAbiValue.Str("a")
            )) is KphpAbiValue.Bytes).toBe(true)
            expect(reg.invokeFunction("preg_split", listOf(
                KphpAbiValue.Str("/,/"),
                KphpAbiValue.Str("x,y")
            )).asString().isNotEmpty()).toBe(true)
            reg.shutdown()

            val optReg = KphpDefaultOptimizationRegistrar()
            PcreExtension().registerOptimizations(optReg)
            // Pure intrinsic error / edge paths
            val catast = "aaaaaaaaaaaaaaaaaaaaaa!"
            expect(optReg.evaluatePureIntrinsic("preg_match", listOf("/(a+)+b/", catast))).toEqual(DynamoConstantEvalResult.Leave)
            expect(optReg.evaluatePureIntrinsic("preg_match_all", listOf("/(a+)+b/", catast))).toEqual(DynamoConstantEvalResult.Leave)
            expect(optReg.evaluatePureIntrinsic("preg_replace", listOf("/bad", "x", "y"))).toEqual(DynamoConstantEvalResult.Leave)
            expect(optReg.evaluatePureIntrinsic("preg_replace", listOf("/(a+)+b/", "x", catast, 1))).toEqual(DynamoConstantEvalResult.Leave)
            expect(optReg.evaluatePureIntrinsic("preg_replace", listOf("/a/", "b", "a", "badLimit"))).toEqual(DynamoConstantEvalResult.Leave)
            expect(optReg.evaluatePureIntrinsic("preg_replace", listOf("/a/", "b", "a", 1L))).toEqual(DynamoConstantEvalResult.Value("b"))

            val astCtx = PhpOptimizationContext(PhpEngineCompileConfig.default())
            expect(optReg.astOptFuns["preg_quote"]!!.optimize(astCtx, listOf(PhpCompileTimeValue.StrVal("a"), PhpCompileTimeValue.IntVal(1L)))).toEqual(PhpOptResult.Leave)
            expect(optReg.astOptFuns["preg_match"]!!.optimize(astCtx, listOf(PhpCompileTimeValue.StrVal("/bad"), PhpCompileTimeValue.StrVal("a")))).toEqual(PhpOptResult.Leave)
            expect(optReg.astOptFuns["preg_match"]!!.optimize(astCtx, listOf(PhpCompileTimeValue.StrVal("/(a+)+b/"), PhpCompileTimeValue.StrVal(catast)))).toEqual(PhpOptResult.Leave)
            expect(optReg.astOptFuns["preg_replace"]!!.optimize(astCtx, listOf(PhpCompileTimeValue.StrVal("/a/"), PhpCompileTimeValue.StrVal("b"), PhpCompileTimeValue.StrVal("aa"), PhpCompileTimeValue.IntVal(1L)))).toEqual(PhpOptResult.Value(PhpCompileTimeValue.StrVal("ba")))
            expect(optReg.astOptFuns["preg_replace"]!!.optimize(astCtx, listOf(PhpCompileTimeValue.StrVal("/bad"), PhpCompileTimeValue.StrVal("b"), PhpCompileTimeValue.StrVal("a")))).toEqual(PhpOptResult.Leave)
            expect(optReg.astOptFuns["preg_replace"]!!.optimize(astCtx, listOf(PhpCompileTimeValue.StrVal("/(a+)+b/"), PhpCompileTimeValue.StrVal("b"), PhpCompileTimeValue.StrVal(catast)))).toEqual(PhpOptResult.Leave)
            expect(optReg.astOptFuns["preg_split"]!!.optimize(astCtx, listOf(PhpCompileTimeValue.StrVal("/bad"), PhpCompileTimeValue.StrVal("a")))).toEqual(PhpOptResult.Leave)
            expect(optReg.astOptFuns["preg_split"]!!.optimize(astCtx, listOf(PhpCompileTimeValue.StrVal("/(a+)+b/"), PhpCompileTimeValue.StrVal(catast)))).toEqual(PhpOptResult.Leave)

            val engine = PhpEngine(extensions = listOf(PcreExtension()))
            val ctx = engine.createContext()
            ctx.setErrorHandler(PhpValue.PhpClosure { _, _ -> PhpValue.PhpBool.TRUE })

            // Replacement backrefs: \\, \$, \1, \10, ${1}, ${x}, $1, $11
            val repBack = ctx.callFunction("preg_replace", listOf(
                PhpLiteralCell(PhpValue.PhpString.fromString("/(a)(b)(c)(d)(e)(f)(g)(h)(i)(j)(k)/")),
                PhpLiteralCell(PhpValue.PhpString.fromString("\\\\\\\$\\10-\\1-\${1}-\${x}-\$11-\$2")),
                PhpLiteralCell(PhpValue.PhpString.fromString("abcdefghijk"))
            ))
            expect(repBack.toPhpString()).toBe("\\\$j-a-a-\${x}-k-b")

            // preg_replace array of patterns & replacements + BadUtf8/BacktrackLimit in preg_replace/preg_replace_callback/preg_split/preg_grep
            val arrRep = ctx.callFunction("preg_replace", listOf(
                PhpLiteralCell(PhpValue.PhpArray.listOf(PhpValue.PhpString.fromString("/a/"), PhpValue.PhpString.fromString("/b/"))),
                PhpLiteralCell(PhpValue.PhpArray.listOf(PhpValue.PhpString.fromString("A"), PhpValue.PhpString.fromString("B"))),
                PhpLiteralCell(PhpValue.PhpString.fromString("ab"))
            ))
            expect(arrRep.toPhpString()).toBe("AB")

            val arrCb = ctx.callFunction("preg_replace_callback", listOf(
                PhpLiteralCell(PhpValue.PhpArray.listOf(PhpValue.PhpString.fromString("/a/"), PhpValue.PhpString.fromString("/b/"))),
                PhpLiteralCell(PhpValue.PhpClosure { _, a -> PhpValue.PhpString.fromString((a[0].get() as PhpValue.PhpArray)[0L]!!.toPhpString().uppercase()) }),
                PhpLiteralCell(PhpValue.PhpString.fromString("ab"))
            ))
            expect(arrCb.toPhpString()).toBe("AB")

            // preg_match_all PREG_PATTERN_ORDER without PREG_OFFSET_CAPTURE
            val pmAll = PhpVariableCell(PhpValue.PhpNull)
            expect(ctx.callFunction("preg_match_all", listOf(
                PhpLiteralCell(PhpValue.PhpString.fromString("/(?<ch>[a-z])/")),
                PhpLiteralCell(PhpValue.PhpString.fromString("xy")),
                pmAll
            )).toPhpInt()).toBe(2L)
            expect(((pmAll.get() as PhpValue.PhpArray)["ch"] as PhpValue.PhpArray)[0L]?.toPhpString()).toBe("x")

            val badUtf8 = PhpValue.PhpString.fromBytes(byteArrayOf(0xFF.toByte()))
            expect(ctx.callFunction("preg_replace", listOf(PhpLiteralCell(PhpValue.PhpString.fromString("/a/u")), PhpLiteralCell(PhpValue.PhpString.fromString("b")), PhpLiteralCell(badUtf8)))).toBe(PhpValue.PhpNull)
            expect(ctx.callFunction("preg_replace", listOf(PhpLiteralCell(PhpValue.PhpString.fromString("/(a+)+b/")), PhpLiteralCell(PhpValue.PhpString.fromString("x")), PhpLiteralCell(PhpValue.PhpString.fromString(catast))))).toBe(PhpValue.PhpNull)
            expect(ctx.callFunction("preg_replace_callback", listOf(PhpLiteralCell(PhpValue.PhpString.fromString("/a/u")), PhpLiteralCell(PhpValue.PhpClosure { _, _ -> PhpValue.PhpString.EMPTY }), PhpLiteralCell(badUtf8)))).toBe(PhpValue.PhpNull)
            expect(ctx.callFunction("preg_replace_callback", listOf(PhpLiteralCell(PhpValue.PhpString.fromString("/(a+)+b/")), PhpLiteralCell(PhpValue.PhpClosure { _, _ -> PhpValue.PhpString.EMPTY }), PhpLiteralCell(PhpValue.PhpString.fromString(catast))))).toBe(PhpValue.PhpNull)
            expect(ctx.callFunction("preg_split", listOf(PhpLiteralCell(PhpValue.PhpString.fromString("/a/u")), PhpLiteralCell(badUtf8)))).toBe(PhpValue.PhpBool.FALSE)
            expect(ctx.callFunction("preg_split", listOf(PhpLiteralCell(PhpValue.PhpString.fromString("/(a+)+b/")), PhpLiteralCell(PhpValue.PhpString.fromString(catast))))).toBe(PhpValue.PhpBool.FALSE)
            expect(ctx.callFunction("preg_grep", listOf(PhpLiteralCell(PhpValue.PhpString.fromString("/a/u")), PhpLiteralCell(PhpValue.PhpArray.listOf(badUtf8))))).toBe(PhpValue.PhpBool.FALSE)
            expect(ctx.callFunction("preg_grep", listOf(PhpLiteralCell(PhpValue.PhpString.fromString("/(a+)+b/")), PhpLiteralCell(PhpValue.PhpArray.listOf(PhpValue.PhpString.fromString(catast)))))).toBe(PhpValue.PhpBool.FALSE)

            // Precompiled entrypoints with PhpObject(PcrePattern), PhpArray(rawPattern), and raw String
            val patObj = ctx.createObject("stdClass").apply { nativeData = PcreCompiler.compile("/\\d+/") }
            val patArr = PhpValue.PhpArray.assocOf("rawPattern" to PhpValue.PhpString.fromString("/\\d+/"))
            val mPre = PhpVariableCell(PhpValue.PhpNull)
            expect(ctx.callFunction("__kphp_pcre_match_all_precompiled", listOf(PhpLiteralCell(patObj), PhpLiteralCell(PhpValue.PhpString.fromString("a1b2")), mPre)).toPhpInt()).toBe(2L)
            expect(ctx.callFunction("__kphp_pcre_filter_precompiled", listOf(PhpLiteralCell(patArr), PhpLiteralCell(PhpValue.PhpString.fromString("N")), PhpLiteralCell(PhpValue.PhpString.fromString("a1")))).toPhpString()).toBe("aN")
            expect((ctx.callFunction("__kphp_pcre_split_precompiled", listOf(PhpLiteralCell(PhpValue.PhpString.fromString("/,/")), PhpLiteralCell(PhpValue.PhpString.fromString("a,b")))) as PhpValue.PhpArray).size).toBe(2)
            expect((ctx.callFunction("__kphp_pcre_grep_precompiled", listOf(PhpLiteralCell(patObj), PhpLiteralCell(PhpValue.PhpArray.listOf(PhpValue.PhpString.fromString("a1"), PhpValue.PhpString.fromString("b"))))) as PhpValue.PhpArray).size).toBe(1)

            ctx.close()
            engine.close()

            // Run PcreIrOptimizationPass WITHOUT intrinsicRegistry so POST_IPSCCP exercises its own constant folders and edge cases
            val ir = DynamoIrBuilder("pcre_pass_direct", params = listOf(DynamoParamDecl("dyn", DynamoType.Dynamic)), returnType = DynamoType.Dynamic)
            ir.createBlock("entry")
            val rDyn = ir.allocReg(DynamoType.Dynamic); ir.loadParam(rDyn, 0)
            val rNull = ir.allocReg(DynamoType.Dynamic); ir.constNull(rNull)
            val rMovedNull = ir.allocReg(DynamoType.Dynamic); ir.move(rMovedNull, rNull)
            val rDelim = ir.allocReg(DynamoType.Str); ir.constStr(rDelim, "/")
            val rQIn = ir.allocReg(DynamoType.Str); ir.constStr(rQIn, "a/b")
            val rLim = ir.allocReg(DynamoType.I64); ir.constI64(rLim, 1L)
            val rMovedLim = ir.allocReg(DynamoType.I64); ir.move(rMovedLim, rLim)
            val rZero = ir.allocReg(DynamoType.I64); ir.constI64(rZero, 0L)
            val rOffFlag = ir.allocReg(DynamoType.I64); ir.constI64(rOffFlag, PcreExtension.PREG_SPLIT_OFFSET_CAPTURE.toLong())
            val rPatDigit = ir.allocReg(DynamoType.Str); ir.constStr(rPatDigit, "/\\d+/")
            val rPatComma = ir.allocReg(DynamoType.Str); ir.constStr(rPatComma, "/,/")
            val rPatBack = ir.allocReg(DynamoType.Str); ir.constStr(rPatBack, "/(a+)+b/")
            val rSubjHit = ir.allocReg(DynamoType.Str); ir.constStr(rSubjHit, "a1b2")
            val rSubjMiss = ir.allocReg(DynamoType.Str); ir.constStr(rSubjMiss, "abc")
            val rSubjSplit = ir.allocReg(DynamoType.Str); ir.constStr(rSubjSplit, "a,b,c")
            val rSubjCatast = ir.allocReg(DynamoType.Str); ir.constStr(rSubjCatast, catast)
            val rRep = ir.allocReg(DynamoType.Str); ir.constStr(rRep, "N")

            val q1 = ir.allocReg(DynamoType.Dynamic); ir.callDirect(q1, "preg_quote", intArrayOf(rQIn))
            val q2 = ir.allocReg(DynamoType.Dynamic); ir.callDirect(q2, "preg_quote", intArrayOf(rQIn, rMovedNull))
            val q3 = ir.allocReg(DynamoType.Dynamic); ir.callDirect(q3, "preg_quote", intArrayOf(rQIn, rDelim))
            val q4 = ir.allocReg(DynamoType.Dynamic); ir.callDirect(q4, "preg_quote", intArrayOf(rQIn, rDyn))
            val m1 = ir.allocReg(DynamoType.Dynamic); ir.callDirect(m1, "preg_match", intArrayOf(rPatDigit, rSubjHit))
            val m2 = ir.allocReg(DynamoType.Dynamic); ir.callDirect(m2, "preg_match", intArrayOf(rPatBack, rSubjCatast))
            val ma1 = ir.allocReg(DynamoType.Dynamic); ir.callDirect(ma1, "preg_match_all", intArrayOf(rPatDigit, rSubjHit))
            val ma2 = ir.allocReg(DynamoType.Dynamic); ir.callDirect(ma2, "preg_match_all", intArrayOf(rPatBack, rSubjCatast))
            val rp1 = ir.allocReg(DynamoType.Dynamic); ir.callDirect(rp1, "preg_replace", intArrayOf(rPatDigit, rRep, rSubjHit, rMovedLim))
            val rp2 = ir.allocReg(DynamoType.Dynamic); ir.callDirect(rp2, "preg_replace", intArrayOf(rPatBack, rRep, rSubjCatast))
            val fl1 = ir.allocReg(DynamoType.Dynamic); ir.callDirect(fl1, "preg_filter", intArrayOf(rPatDigit, rRep, rSubjMiss))
            val sp1 = ir.allocReg(DynamoType.Dynamic); ir.callDirect(sp1, "preg_split", intArrayOf(rPatComma, rSubjSplit, rMovedLim, rZero))
            val sp2 = ir.allocReg(DynamoType.Dynamic); ir.callDirect(sp2, "preg_split", intArrayOf(rPatComma, rSubjSplit, rMovedLim, rOffFlag))
            val sp3 = ir.allocReg(DynamoType.Dynamic); ir.callDirect(sp3, "preg_split", intArrayOf(rPatBack, rSubjCatast))
            val unkn = ir.allocReg(DynamoType.Dynamic); ir.callDirect(unkn, "strlen", intArrayOf(rQIn))
            val arrOut = ir.allocReg(DynamoType.Dynamic)
            ir.newArray(arrOut, intArrayOf(q1, q2, q3, q4, m1, m2, ma1, ma2, rp1, rp2, fl1, sp1, sp2, sp3, unkn))
            ir.ret(arrOut)

            val rawMod = DynamoModule("pcre_direct_pass_mod", functions = listOf(ir.build()), exports = listOf("pcre_pass_direct"))
            val passOnlyOpt = DynamoOptimizationPipeline(
                level = DynamoOptimizationLevel.O3,
                customPasses = listOf(PcreIrOptimizationPass())
            ).optimizeModule(rawMod)
            DynamoIrVerifier().verifyModule(passOnlyOpt)
            val passFn = passOnlyOpt.functions.first()
            expect(passFn.constantPool.strings.contains("a\\/b")).toBe(true)
            expect(passFn.constantPool.strings.contains("aNb2")).toBe(true)
            expect(passFn.constantPool.ints.contains(2L)).toBe(true)
        }
    }
}

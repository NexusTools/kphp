package com.nexustools.kphp.optimizer

import com.nexustools.knode.jest.dsl.JestSuite
import com.nexustools.knode.jest.dsl.JestSuiteNode
import com.nexustools.knode.jest.dsl.expect
import com.nexustools.knode.jest.dsl.jestSuite
import com.nexustools.kphp.optimizer.PhpCompileTimeValue.*
import com.nexustools.kphp.parser.PhpParser
import com.nexustools.kphp.parser.ast.*

@JestSuite
val phpOptimizerCoverageClosureSuite: JestSuiteNode = jestSuite("PhpOptimizerCoverageClosureSuite") {
    describe("PhpEngineCompileConfig, PhpFileLoader, PhpStaticEnv, and PhpOptimizationContext") {
        it("exercises config builders, path canonicalization, and relative path resolution") {
            val defaultCfg = PhpEngineCompileConfig()
            val cfg = defaultCfg
                .withConstants(mapOf("App\\Cfg\\PORT" to IntVal(8080L)))
                .withDefines(mapOf("App\\Cfg\\FEATURE" to false))
                .withBuiltinClasses("CustomObj")
                .withBuiltinInterfaces("CustomIface")
                .withBuiltinFunctions("custom_builtin")
            expect(cfg.constants["app$$" + "cfg$$" + "PORT"]).toEqual(IntVal(8080L))
            expect(cfg.defines["app$$" + "cfg$$" + "FEATURE"]).toBe(false)
            expect(cfg.builtinClasses.contains("customobj")).toBe(true)
            expect(cfg.builtinInterfaces.contains("customiface")).toBe(true)
            expect(cfg.builtinFunctions.contains("custom_builtin")).toBe(true)

            expect(PhpFileLoader.canonicalizePath("")).toBe(".")
            expect(PhpFileLoader.canonicalizePath("a/b/../c/./d.php")).toBe("a/c/d.php")
            expect(PhpFileLoader.canonicalizePath("../../x.php")).toBe("../../x.php")
            expect(PhpFileLoader.canonicalizePath("C:\\srv\\app\\..\\idx.php")).toBe("C:/srv/idx.php")
            expect(PhpFileLoader.canonicalizePath("C:rel\\file.php")).toBe("C:rel/file.php")
            expect(PhpFileLoader.resolveRelativePath("/a/b/main.php", "D:\\lib\\x.php")).toBe("D:/lib/x.php")
            expect(PhpFileLoader.resolveRelativePath("main.php", "sub/inc.php")).toBe("sub/inc.php")
            expect(PhpFileLoader.resolveRelativePath("/a/b/main.php", "../c.php")).toBe("/a/c.php")
        }

        it("covers PhpOptimizationContext symbol/constant normalization and staticEnv lookups") {
            expect(PhpOptimizationContext.normalizeSymbolName("\\")).toBe("")
            expect(PhpOptimizationContext.normalizeSymbolName("already_norm")).toBe("already_norm")
            expect(PhpOptimizationContext.normalizeSymbolName("\\Éclair\\Cls")).toBe("éclair$$" + "cls")
            expect(PhpOptimizationContext.normalizeConstantName("\\")).toBe("")
            expect(PhpOptimizationContext.normalizeConstantName("\\ROOT_C")).toBe("ROOT_C")
            expect(PhpOptimizationContext.normalizeConstantName("ns$$" + "CONST")).toBe("ns$$" + "CONST")
            expect(PhpOptimizationContext.normalizeConstantName("\\Éclair\\VAL")).toBe("éclair$$" + "VAL")

            val env = PhpStaticEnv(isSequentialTopLevel = false)
            env.constants["KNOWN_C"] = PhpStaticEnv.ConstBinding.Known(IntVal(7L))
            env.constants["DYN_C"] = PhpStaticEnv.ConstBinding.DynamicUnknown
            env.definitelyDeclaredClasses.add("mycls")
            env.maybeDeclaredClasses.add("maybecls")
            env.definitelyDeclaredInterfaces.add("myiface")
            env.maybeDeclaredInterfaces.add("maybeiface")
            env.definitelyDeclaredTraits.add("mytrait")
            env.maybeDeclaredTraits.add("maybetrait")
            env.definitelyDeclaredEnums.add("myenum")
            env.maybeDeclaredEnums.add("maybeenum")
            env.definitelyDeclaredFunctions.add("myfn")
            env.maybeDeclaredFunctions.add("maybefn")
            env.classConstants["mycls"] = mutableMapOf(
                "C1" to PhpStaticEnv.ConstBinding.Known(StrVal("ok")),
                "C2" to PhpStaticEnv.ConstBinding.DynamicUnknown
            )

            val cfg = PhpEngineCompileConfig.default()
                .withDefines(mapOf("DEF_FALSE" to false))
                .withBuiltinClasses("BuiltinC")
                .withBuiltinInterfaces("BuiltinI")
                .withBuiltinTraits("BuiltinT")
                .withBuiltinEnums("BuiltinE")
            val ctx = PhpOptimizationContext(cfg, env, "/f.php", "", inFunctionScope = true)

            expect(ctx.lookupConstant("KNOWN_C")).toEqual(IntVal(7L))
            expect(ctx.lookupConstant("DYN_C")).toBeNull()
            expect(ctx.lookupConstant("PHP_MAJOR_VERSION")).toEqual(IntVal(8L))

            expect(ctx.isDefined("KNOWN_C")).toBe(true)
            expect(ctx.isDefined("DYN_C")).toBeNull()
            expect(ctx.isDefined("DEF_FALSE")).toBe(false)
            expect(ctx.isDefined("PHP_MAJOR_VERSION")).toBe(true)
            expect(ctx.isDefined("MISSING_CLOSED")).toBe(false)

            expect(ctx.isClassDefined("BuiltinC")).toBe(true)
            expect(ctx.isClassDefined("MyCls")).toBe(true)
            expect(ctx.isClassDefined("MaybeCls")).toBeNull()
            expect(ctx.isClassDefined("MissingCls")).toBe(false)

            expect(ctx.isInterfaceDefined("BuiltinI")).toBe(true)
            expect(ctx.isInterfaceDefined("MyIface")).toBe(true)
            expect(ctx.isInterfaceDefined("MaybeIface")).toBeNull()
            expect(ctx.isInterfaceDefined("MissingIface")).toBe(false)

            expect(ctx.isTraitDefined("BuiltinT")).toBe(true)
            expect(ctx.isTraitDefined("MyTrait")).toBe(true)
            expect(ctx.isTraitDefined("MaybeTrait")).toBeNull()
            expect(ctx.isTraitDefined("MissingTrait")).toBe(false)

            expect(ctx.isEnumDefined("BuiltinE")).toBe(true)
            expect(ctx.isEnumDefined("MyEnum")).toBe(true)
            expect(ctx.isEnumDefined("MaybeEnum")).toBeNull()
            expect(ctx.isEnumDefined("MissingEnum")).toBe(false)

            expect(ctx.isFunctionDefined("strlen")).toBe(true)
            expect(ctx.isFunctionDefined("MyFn")).toBe(true)
            expect(ctx.isFunctionDefined("MaybeFn")).toBeNull()
            expect(ctx.isFunctionDefined("MissingFn")).toBe(false)

            expect(ctx.lookupClassConstant("MyCls", "C1")).toEqual(StrVal("ok"))
            expect(ctx.lookupClassConstant("MyCls", "C2")).toBeNull()
            expect(ctx.lookupClassConstant("OtherCls", "C1")).toBeNull()

            // Open-world (staticEnv == null) returns null for unknown symbols
            val openCtx = PhpOptimizationContext(cfg, staticEnv = null)
            expect(openCtx.isDefined("UNKNOWN_OPEN")).toBeNull()
            expect(openCtx.isClassDefined("UnknownCls")).toBeNull()
            expect(openCtx.isInterfaceDefined("UnknownIface")).toBeNull()
            expect(openCtx.isTraitDefined("UnknownTrait")).toBeNull()
            expect(openCtx.isEnumDefined("UnknownEnum")).toBeNull()
            expect(openCtx.isFunctionDefined("UnknownFn")).toBeNull()

            // PhpStaticEnv branch join with empty list and class constants disagreement
            env.joinBranches(emptyList())
            val b1 = env.fork()
            val b2 = env.fork()
            b1.classConstants["mycls"]!!["C3"] = PhpStaticEnv.ConstBinding.Known(IntVal(1L))
            b2.classConstants["mycls"]!!["C3"] = PhpStaticEnv.ConstBinding.Known(IntVal(2L))
            b1.classConstants["mycls"]!!["C4"] = PhpStaticEnv.ConstBinding.Known(IntVal(9L))
            b2.classConstants["mycls"]!!["C4"] = PhpStaticEnv.ConstBinding.Known(IntVal(9L))
            b2.hasDynamicBoundary = true
            env.joinBranches(listOf(b1, b2))
            expect(env.hasDynamicBoundary).toBe(true)
            expect(env.classConstants["mycls"]!!["C3"]).toBe(PhpStaticEnv.ConstBinding.DynamicUnknown)
            expect(env.classConstants["mycls"]!!["C4"]).toEqual(PhpStaticEnv.ConstBinding.Known(IntVal(9L)))
        }
    }

    describe("PhpCompileTimeValue, PhpCompileTimePack, PhpCompileTimeJson, and PhpCompileTimeCrypto") {
        it("covers PhpCompileTimeValue conversions, equality, comparison, AST lowering, and key normalization") {
            expect(NullVal.isTruthy()).toBe(false)
            expect(FloatVal(0.0).isTruthy()).toBe(false)
            expect(FloatVal(Double.NaN).isTruthy()).toBe(false)
            expect(FloatVal(1.5).isTruthy()).toBe(true)
            expect(StrVal("0").isTruthy()).toBe(false)
            expect(ArrayVal(emptyMap()).isTruthy()).toBe(false)
            expect(ArrayVal(mapOf(IntKey(0L) to NullVal)).isTruthy()).toBe(true)

            expect(NullVal.toPhpString()).toBe("")
            expect(BoolVal(true).toPhpString()).toBe("1")
            expect(BoolVal(false).toPhpString()).toBe("")
            expect(FloatVal(0.0).toPhpString()).toBe("0")
            expect(FloatVal(2.5).toPhpString()).toBe("2.5")
            expect(ArrayVal(emptyMap()).toPhpString()).toBe("Array")

            expect(NullVal.toPhpInt()).toBe(0L)
            expect(BoolVal(true).toPhpInt()).toBe(1L)
            expect(FloatVal(Double.NaN).toPhpInt()).toBe(0L)
            expect(FloatVal(Double.POSITIVE_INFINITY).toPhpInt()).toBe(0L)
            expect(FloatVal(3.9).toPhpInt()).toBe(3L)
            expect(StrVal("  -12.5e1px").toPhpInt()).toBe(-125L)
            expect(StrVal("1e").toPhpInt()).toBe(1L)
            expect(StrVal("abc").toPhpInt()).toBe(0L)
            expect(ArrayVal(emptyMap()).toPhpInt()).toBe(0L)
            expect(ArrayVal(mapOf(IntKey(0L) to IntVal(1L))).toPhpInt()).toBe(1L)

            expect(NullVal.toPhpFloat()).toBe(0.0)
            expect(BoolVal(false).toPhpFloat()).toBe(0.0)
            expect(BoolVal(true).toPhpFloat()).toBe(1.0)
            expect(ArrayVal(emptyMap()).toPhpFloat()).toBe(0.0)
            expect(ArrayVal(mapOf(IntKey(0L) to IntVal(1L))).toPhpFloat()).toBe(1.0)

            // strictEquals
            val arrA = ArrayVal(mapOf(IntKey(0L) to IntVal(1L), StrKey("k") to StrVal("v")))
            val arrB = ArrayVal(mapOf(IntKey(0L) to IntVal(1L), StrKey("k") to StrVal("v")))
            val arrC = ArrayVal(mapOf(IntKey(0L) to IntVal(1L)))
            val arrD = ArrayVal(mapOf(IntKey(0L) to IntVal(2L), StrKey("k") to StrVal("v")))
            expect(NullVal.strictEquals(NullVal)).toBe(true)
            expect(FloatVal(1.5).strictEquals(FloatVal(1.5))).toBe(true)
            expect(arrA.strictEquals(arrB)).toBe(true)
            expect(arrA.strictEquals(arrC)).toBe(false)
            expect(arrA.strictEquals(arrD)).toBe(false)
            expect(IntVal(1L).strictEquals(StrVal("1"))).toBe(false)

            // looseEquals
            expect(NullVal.looseEquals(NullVal)).toBe(true)
            expect(NullVal.looseEquals(StrVal(""))).toBe(true)
            expect(StrVal("").looseEquals(NullVal)).toBe(true)
            expect(IntVal(1L).looseEquals(FloatVal(1.0))).toBe(true)
            expect(StrVal("01").looseEquals(StrVal("1.0"))).toBe(true)
            expect(StrVal("abc").looseEquals(StrVal("abc"))).toBe(true)
            expect(IntVal(5L).looseEquals(StrVal("5"))).toBe(true)
            expect(IntVal(5L).looseEquals(StrVal("nope"))).toBe(false)
            expect(StrVal("5").looseEquals(IntVal(5L))).toBe(true)
            expect(StrVal("nope").looseEquals(IntVal(5L))).toBe(false)
            expect(arrA.looseEquals(arrB)).toBe(true)
            expect(arrA.looseEquals(arrC)).toBe(false)
            expect(arrA.looseEquals(arrD)).toBe(false)
            expect(IntVal(1L).looseEquals(arrA)).toBe(false)

            // phpCompare
            expect(BoolVal(true).phpCompare(BoolVal(false))).toBe(1)
            expect(FloatVal(Double.NaN).phpCompare(IntVal(1L))).toBeNull()
            expect(StrVal("10").phpCompare(StrVal("2"))).toBe(1)
            expect((StrVal("abc").phpCompare(StrVal("def")) ?: 0) < 0).toBe(true)
            expect(IntVal(10L).phpCompare(StrVal("2"))).toBe(1)
            expect((IntVal(10L).phpCompare(StrVal("z")) ?: 0) < 0).toBe(true)
            expect(StrVal("2").phpCompare(IntVal(10L))).toBe(-1)
            expect((StrVal("z").phpCompare(IntVal(10L)) ?: 0) > 0).toBe(true)
            expect(arrA.phpCompare(arrB)).toBeNull()

            // toAstNode & normalizeArrayKey & parseNumericString
            expect((FloatVal(Double.NaN).toAstNode() as PhpNameExpr).name).toBe("NAN")
            expect((FloatVal(Double.POSITIVE_INFINITY).toAstNode() as PhpNameExpr).name).toBe("INF")
            expect(FloatVal(Double.NEGATIVE_INFINITY).toAstNode()).toBeInstanceOf(PhpUnaryExpr::class)
            val assocAst = ArrayVal(mapOf(IntKey(2L) to IntVal(10L), StrKey("a") to StrVal("b"))).toAstNode() as PhpArrayExpr
            expect(assocAst.items.size).toBe(2)

            expect(PhpCompileTimeValue.normalizeArrayKey(FloatVal(Double.NaN))).toEqual(IntKey(0L))
            expect(PhpCompileTimeValue.normalizeArrayKey(FloatVal(3.8))).toEqual(IntKey(3L))
            expect(PhpCompileTimeValue.normalizeArrayKey(BoolVal(true))).toEqual(IntKey(1L))
            expect(PhpCompileTimeValue.normalizeArrayKey(BoolVal(false))).toEqual(IntKey(0L))
            expect(PhpCompileTimeValue.normalizeArrayKey(NullVal)).toEqual(StrKey(""))
            expect(PhpCompileTimeValue.normalizeArrayKey(StrVal("0"))).toEqual(IntKey(0L))
            expect(PhpCompileTimeValue.normalizeArrayKey(StrVal("01"))).toEqual(StrKey("01"))
            expect(PhpCompileTimeValue.normalizeArrayKey(StrVal("+1"))).toEqual(StrKey("+1"))
            expect(PhpCompileTimeValue.normalizeArrayKey(StrVal("-0"))).toEqual(StrKey("-0"))
            expect(PhpCompileTimeValue.normalizeArrayKey(arrA)).toBeNull()
            expect(PhpCompileTimeValue.fromRawItems(listOf(arrA to IntVal(1L)))).toBeNull()

            expect(PhpCompileTimeValue.parseNumericString("")).toBeNull()
            expect(PhpCompileTimeValue.parseNumericString("+")).toBeNull()
            expect(PhpCompileTimeValue.parseNumericString(".")).toBeNull()
            expect(PhpCompileTimeValue.parseNumericString("+.5e+1")).toBe(5.0)
            expect(PhpCompileTimeValue.parseNumericString("1e")).toBeNull()
            expect(PhpCompileTimeValue.parseNumericString("1px")).toBeNull()
        }

        it("covers all PhpCompileTimePack format specifiers and error branches") {
            val packed = PhpCompileTimePack.pack(
                " a3 A3 h4 H3 c C s n v l N V q J P x2 X @4",
                listOf(
                    StrVal("x"),
                    StrVal("y"),
                    StrVal("1234"),
                    StrVal("abc"),
                    IntVal(-1L),
                    IntVal(0x41L),
                    IntVal(0x1234L),
                    IntVal(0x1234L),
                    IntVal(0x1234L),
                    IntVal(0x12345678L),
                    IntVal(0x12345678L),
                    IntVal(0x12345678L),
                    IntVal(1L),
                    IntVal(2L),
                    IntVal(3L)
                )
            )
            expect(packed?.size).toBe(4)

            val starPacked = PhpCompileTimePack.pack(
                "a* h* c* n* N* J*",
                listOf(StrVal("ok"), StrVal("41"), IntVal(65L), IntVal(0x4142L), IntVal(0x41424344L), IntVal(0x4142434445464748L))
            )
            expect(starPacked != null).toBe(true)
            expect(PhpCompileTimePack.pack("@10 @2", emptyList())?.size).toBe(2)
            expect(PhpCompileTimePack.isLosslessUtf8(byteArrayOf(0x41))).toBe(true)
            expect(PhpCompileTimePack.isLosslessUtf8(byteArrayOf(0xFF.toByte()))).toBe(false)

            expect(PhpCompileTimePack.pack("x*", emptyList())).toBeNull()
            expect(PhpCompileTimePack.pack("X*", emptyList())).toBeNull()
            expect(PhpCompileTimePack.pack("@*", emptyList())).toBeNull()
            expect(PhpCompileTimePack.pack("X", emptyList())).toBeNull()
            expect(PhpCompileTimePack.pack("Z", emptyList())).toBeNull()
            expect(PhpCompileTimePack.pack("h2", listOf(StrVal("zz")))).toBeNull()
            expect(PhpCompileTimePack.pack("h2", listOf(StrVal("az")))).toBeNull()
            expect(PhpCompileTimePack.pack("a99999999999999999999", listOf(StrVal("a")))).toBeNull()
        }

        it("covers PhpCompileTimeJson encode flags and RFC 8259 decode edge cases") {
            val sample = ArrayVal(
                mapOf(
                    IntKey(0L) to IntVal(1L),
                    IntKey(1L) to FloatVal(2.5),
                    IntKey(2L) to StrVal("42"),
                    IntKey(3L) to StrVal("<>&'\"/\\\b\u000C\n\r\t\u0001é")
                )
            )
            val allFlags = PhpCompileTimeJson.JSON_HEX_TAG or
                PhpCompileTimeJson.JSON_HEX_AMP or
                PhpCompileTimeJson.JSON_HEX_APOS or
                PhpCompileTimeJson.JSON_HEX_QUOT or
                PhpCompileTimeJson.JSON_FORCE_OBJECT or
                PhpCompileTimeJson.JSON_NUMERIC_CHECK or
                PhpCompileTimeJson.JSON_PRETTY_PRINT or
                PhpCompileTimeJson.JSON_UNESCAPED_SLASHES or
                PhpCompileTimeJson.JSON_UNESCAPED_UNICODE
            val encoded = PhpCompileTimeJson.encode(sample, allFlags)!!
            expect(encoded).toContain("\\u003C")
            expect(encoded).toContain("\\u0026")
            expect(encoded).toContain("\\u0027")
            expect(encoded).toContain("\\u0022")
            expect(encoded).toContain("42")
            expect(encoded).toContain("é")

            val prettyList = PhpCompileTimeJson.encode(
                ArrayVal(mapOf(IntKey(0L) to BoolVal(false), IntKey(1L) to NullVal)),
                PhpCompileTimeJson.JSON_PRETTY_PRINT
            )!!
            expect(prettyList).toContain("\n")
            expect(PhpCompileTimeJson.encode(ArrayVal(emptyMap()), PhpCompileTimeJson.JSON_FORCE_OBJECT)).toBe("{}")
            expect(PhpCompileTimeJson.encode(FloatVal(Double.NaN))).toBeNull()
            expect(PhpCompileTimeJson.encode(sample, depth = 0)).toBeNull()
            expect(PhpCompileTimeJson.encode(ArrayVal(mapOf(IntKey(0L) to sample)), depth = 1)).toBeNull()

            val decoded = PhpCompileTimeJson.decodeAssociative(
                "{\"0\":-1.25e+2,\"b\":\"\\\"\\\\\\/\\b\\f\\n\\r\\t\\u0041\",\"t\":true,\"f\":false,\"n\":null,\"arr\":[],\"obj\":{},\"big\":99999999999999999999999}"
            ) as ArrayVal
            expect((decoded.entries[IntKey(0L)] as FloatVal).value).toBeCloseTo(-125.0, 4)
            expect((decoded.entries[StrKey("b")] as StrVal).value).toBe("\"\\/\b\u000C\n\r\tA")
            expect(decoded.entries[StrKey("t")]).toEqual(BoolVal(true))
            expect(decoded.entries[StrKey("f")]).toEqual(BoolVal(false))
            expect(decoded.entries[StrKey("n")]).toEqual(NullVal)
            expect(decoded.entries[StrKey("big")]).toBeInstanceOf(FloatVal::class)

            val malformed = listOf(
                "", "   ", "tru", "\"unclosed", "\"\\x\"", "\"\\u12\"", "\"\\uZZZZ\"",
                "\"\u0001\"", "-", "1.", "1e", "[1", "[1 x]", "{\"a\" 1}", "{\"a\":1", "{\"a\":1 x}", "1 2"
            )
            for (bad in malformed) {
                expect(PhpCompileTimeJson.decodeAssociative(bad)).toBeNull()
            }
            expect(PhpCompileTimeJson.decodeAssociative("[[1]]", maxDepth = 1)).toBeNull()
        }

        it("covers PhpCompileTimeCrypto digests, hashBytes, and hmacBytes including long keys") {
            val msg = "message".encodeToByteArray()
            val longKey = "K".repeat(140).encodeToByteArray()
            expect(PhpCompileTimeCrypto.hashBytes("crc32b", msg)?.size).toBe(4)
            expect(PhpCompileTimeCrypto.hashBytes("sha512", msg)?.size).toBe(64)
            expect(PhpCompileTimeCrypto.hashBytes("unknown", msg)).toBeNull()
            expect(PhpCompileTimeCrypto.hmacBytes("md5", msg, longKey)?.size).toBe(16)
            expect(PhpCompileTimeCrypto.hmacBytes("sha1", msg, longKey)?.size).toBe(20)
            expect(PhpCompileTimeCrypto.hmacBytes("sha512", msg, longKey)?.size).toBe(64)
            expect(PhpCompileTimeCrypto.hmacBytes("unknown", msg, longKey)).toBeNull()
        }
    }

    describe("PhpBuiltinOptFuns complete branch & Leave coverage") {
        val optFuns = PhpBuiltinOptFuns.defaultOptFuns()
        val cfg = PhpEngineCompileConfig.default()
            .withBuiltinTraits("MyTrait")
            .withBuiltinEnums("MyEnum")
            .withBuiltinInterfaces("MyIface")
        val env = PhpStaticEnv(isSequentialTopLevel = false)
        val closedCtx = PhpOptimizationContext(cfg, env)
        val openCtx = PhpOptimizationContext(cfg, null)

        it("covers introspection Leave/false/true and version_compare special ranks") {
            val symChecks = listOf("class_exists", "interface_exists", "trait_exists", "enum_exists")
            for (fn in symChecks) {
                expect(optFuns[fn]!!.optimize(closedCtx, emptyList())).toBe(PhpOptResult.Leave)
                expect(optFuns[fn]!!.optimize(closedCtx, listOf(IntVal(1L)))).toBe(PhpOptResult.Leave)
                expect(optFuns[fn]!!.optimize(closedCtx, listOf(StrVal("Nope")))).toEqual(PhpOptResult.Value(BoolVal(false)))
                expect(optFuns[fn]!!.optimize(openCtx, listOf(StrVal("Nope")))).toBe(PhpOptResult.Leave)
            }
            expect(optFuns["interface_exists"]!!.optimize(closedCtx, listOf(StrVal("MyIface")))).toEqual(PhpOptResult.Value(BoolVal(true)))
            expect(optFuns["function_exists"]!!.optimize(closedCtx, emptyList())).toBe(PhpOptResult.Leave)
            expect(optFuns["function_exists"]!!.optimize(closedCtx, listOf(IntVal(1L)))).toBe(PhpOptResult.Leave)
            expect(optFuns["function_exists"]!!.optimize(closedCtx, listOf(StrVal("strlen")))).toEqual(PhpOptResult.Value(BoolVal(true)))
            expect(optFuns["function_exists"]!!.optimize(closedCtx, listOf(StrVal("missing_fn")))).toEqual(PhpOptResult.Value(BoolVal(false)))
            expect(optFuns["function_exists"]!!.optimize(openCtx, listOf(StrVal("missing_fn")))).toBe(PhpOptResult.Leave)
            expect(optFuns["defined"]!!.optimize(closedCtx, listOf(IntVal(1L)))).toBe(PhpOptResult.Leave)
            expect(optFuns["extension_loaded"]!!.optimize(closedCtx, emptyList())).toBe(PhpOptResult.Leave)
            expect(optFuns["extension_loaded"]!!.optimize(closedCtx, listOf(IntVal(1L)))).toBe(PhpOptResult.Leave)

            expect(optFuns["version_compare"]!!.optimize(closedCtx, listOf(StrVal("1.0")))).toBe(PhpOptResult.Leave)
            expect(optFuns["version_compare"]!!.optimize(closedCtx, listOf(StrVal("1.0-dev"), StrVal("1.0-alpha1"), StrVal("lt")))).toEqual(PhpOptResult.Value(BoolVal(true)))
            expect(optFuns["version_compare"]!!.optimize(closedCtx, listOf(StrVal("1.0-beta"), StrVal("1.0-rc1"), StrVal("<=")))).toEqual(PhpOptResult.Value(BoolVal(true)))
            expect(optFuns["version_compare"]!!.optimize(closedCtx, listOf(StrVal("1.0-pl1"), StrVal("1.0#"), StrVal("gt")))).toEqual(PhpOptResult.Value(BoolVal(true)))
            expect(optFuns["version_compare"]!!.optimize(closedCtx, listOf(StrVal("1.0"), StrVal("1.0-alpha"), StrVal(">")))).toEqual(PhpOptResult.Value(BoolVal(true)))
            expect(optFuns["version_compare"]!!.optimize(closedCtx, listOf(StrVal("1.0-alpha"), StrVal("1.0"), StrVal("ne")))).toEqual(PhpOptResult.Value(BoolVal(true)))
            expect(optFuns["version_compare"]!!.optimize(closedCtx, listOf(StrVal("1.0"), StrVal("1.0"), StrVal("ge")))).toEqual(PhpOptResult.Value(BoolVal(true)))
        }

        it("covers string, encoding, crypto, json, http_build_query, pack, math, type, array, and path edge branches") {
            val arr = ArrayVal(mapOf(IntKey(0L) to IntVal(1L)))
            expect(optFuns["strlen"]!!.optimize(closedCtx, listOf(arr))).toBe(PhpOptResult.Leave)
            expect(optFuns["strtolower"]!!.optimize(closedCtx, listOf(arr))).toBe(PhpOptResult.Leave)
            expect(optFuns["strtoupper"]!!.optimize(closedCtx, listOf(arr))).toBe(PhpOptResult.Leave)
            expect(optFuns["ucfirst"]!!.optimize(closedCtx, listOf(arr))).toBe(PhpOptResult.Leave)
            expect(optFuns["lcfirst"]!!.optimize(closedCtx, listOf(arr))).toBe(PhpOptResult.Leave)
            expect(optFuns["trim"]!!.optimize(closedCtx, listOf(StrVal("a1b"), StrVal("a..z")))).toEqual(PhpOptResult.Value(StrVal("1")))
            expect(optFuns["trim"]!!.optimize(closedCtx, emptyList())).toBe(PhpOptResult.Leave)
            expect(optFuns["substr"]!!.optimize(closedCtx, listOf(StrVal("abc"), IntVal(1L), NullVal))).toEqual(PhpOptResult.Value(StrVal("bc")))
            expect(optFuns["substr"]!!.optimize(closedCtx, listOf(StrVal("abc"), IntVal(-10L), IntVal(-1L)))).toEqual(PhpOptResult.Value(StrVal("ab")))
            expect(optFuns["substr"]!!.optimize(closedCtx, listOf(StrVal("abc"), IntVal(10L)))).toEqual(PhpOptResult.Value(StrVal("")))
            expect(optFuns["substr"]!!.optimize(closedCtx, listOf(StrVal("abc"), IntVal(2L), IntVal(-3L)))).toEqual(PhpOptResult.Value(StrVal("")))
            expect(optFuns["strpos"]!!.optimize(closedCtx, listOf(StrVal("abc"), StrVal("z")))).toEqual(PhpOptResult.Value(BoolVal(false)))
            expect(optFuns["strrpos"]!!.optimize(closedCtx, listOf(StrVal("ababa"), StrVal("ba"), IntVal(-2L)))).toEqual(PhpOptResult.Value(IntVal(3L)))
            expect(optFuns["strrpos"]!!.optimize(closedCtx, listOf(StrVal("ababa"), StrVal("ab"), IntVal(2L)))).toEqual(PhpOptResult.Value(IntVal(2L)))
            expect(optFuns["strpos"]!!.optimize(closedCtx, listOf(StrVal("abc"), StrVal("")))).toBe(PhpOptResult.Leave)
            expect(optFuns["str_starts_with"]!!.optimize(closedCtx, listOf(arr))).toBe(PhpOptResult.Leave)
            expect(optFuns["str_ends_with"]!!.optimize(closedCtx, listOf(arr))).toBe(PhpOptResult.Leave)
            expect(optFuns["str_contains"]!!.optimize(closedCtx, listOf(arr))).toBe(PhpOptResult.Leave)
            expect(optFuns["str_replace"]!!.optimize(
                closedCtx,
                listOf(
                    ArrayVal(mapOf(IntKey(0L) to StrVal("a"), IntKey(1L) to StrVal(""))),
                    ArrayVal(mapOf(IntKey(0L) to StrVal("o"))),
                    StrVal("aba")
                )
            )).toEqual(PhpOptResult.Value(StrVal("obo")))
            expect(optFuns["str_replace"]!!.optimize(closedCtx, listOf(StrVal("a"), arr, StrVal("a")))).toBe(PhpOptResult.Leave)
            expect(optFuns["str_repeat"]!!.optimize(closedCtx, listOf(StrVal("a"), IntVal(-1L)))).toBe(PhpOptResult.Leave)
            expect(optFuns["str_pad"]!!.optimize(closedCtx, listOf(StrVal("abcd"), IntVal(2L), StrVal(""), IntVal(9L)))).toBe(PhpOptResult.Leave)
            expect(optFuns["str_pad"]!!.optimize(closedCtx, listOf(StrVal("abcd"), IntVal(2L)))).toEqual(PhpOptResult.Value(StrVal("abcd")))
            expect(optFuns["str_pad"]!!.optimize(closedCtx, listOf(StrVal("x"), IntVal(3L), StrVal("0"), IntVal(99L)))).toBe(PhpOptResult.Leave)
            expect(optFuns["strrev"]!!.optimize(closedCtx, listOf(arr))).toBe(PhpOptResult.Leave)
            expect(optFuns["implode"]!!.optimize(closedCtx, listOf(arr, StrVal("-")))).toEqual(PhpOptResult.Value(StrVal("1")))
            expect(optFuns["implode"]!!.optimize(closedCtx, listOf(arr))).toEqual(PhpOptResult.Value(StrVal("1")))
            expect(optFuns["implode"]!!.optimize(closedCtx, listOf(arr, arr))).toBe(PhpOptResult.Leave)
            expect(optFuns["explode"]!!.optimize(closedCtx, listOf(StrVal(""), StrVal("a")))).toBe(PhpOptResult.Leave)
            expect(optFuns["explode"]!!.optimize(closedCtx, listOf(StrVal(","), StrVal("a,b,c"), IntVal(2L)))).toBeInstanceOf(PhpOptResult.Value::class)
            expect(optFuns["explode"]!!.optimize(closedCtx, listOf(StrVal(","), StrVal("a,b,c"), IntVal(-1L)))).toBeInstanceOf(PhpOptResult.Value::class)
            expect(optFuns["explode"]!!.optimize(closedCtx, listOf(StrVal(","), StrVal("a,b"), IntVal(0L)))).toBeInstanceOf(PhpOptResult.Value::class)
            expect(optFuns["sprintf"]!!.optimize(
                closedCtx,
                listOf(
                    StrVal("%2${'$'}s %+d %u %x %X %o %b %c %.2f %5s %-5s %'*-5s %%"),
                    IntVal(255L),
                    StrVal("hello")
                )
            )).toBe(PhpOptResult.Leave)
            val sp = optFuns["sprintf"]!!.optimize(
                closedCtx,
                listOf(
                    StrVal("%11${'$'}.3s %+d %u %x %X %o %b %c %.2f %-4s %'04d %%"),
                    IntVal(65L),
                    IntVal(255L),
                    IntVal(255L),
                    IntVal(255L),
                    IntVal(8L),
                    IntVal(5L),
                    IntVal(65L),
                    FloatVal(1.5),
                    StrVal("ok"),
                    IntVal(7L),
                    StrVal("hello")
                )
            ) as PhpOptResult.Value
            expect((sp.value as StrVal).value).toContain("hel")
            expect(optFuns["sprintf"]!!.optimize(closedCtx, listOf(StrVal("%f %F %.0f"), FloatVal(Double.NaN), FloatVal(Double.NEGATIVE_INFINITY), FloatVal(2.6)))).toEqual(
                PhpOptResult.Value(StrVal("NAN -INF 3"))
            )
            expect(optFuns["sprintf"]!!.optimize(closedCtx, listOf(StrVal("%")))).toBe(PhpOptResult.Leave)
            expect(optFuns["sprintf"]!!.optimize(closedCtx, listOf(StrVal("%q"), IntVal(1L)))).toBe(PhpOptResult.Leave)
            expect(optFuns["ord"]!!.optimize(closedCtx, listOf(StrVal("")))).toEqual(PhpOptResult.Value(IntVal(0L)))
            expect(optFuns["chr"]!!.optimize(closedCtx, listOf(IntVal(200L)))).toBe(PhpOptResult.Leave)
            expect(optFuns["bin2hex"]!!.optimize(closedCtx, listOf(arr))).toBe(PhpOptResult.Leave)
            expect(optFuns["hex2bin"]!!.optimize(closedCtx, listOf(StrVal("abc")))).toEqual(PhpOptResult.Value(BoolVal(false)))
            expect(optFuns["hex2bin"]!!.optimize(closedCtx, listOf(StrVal("zz")))).toEqual(PhpOptResult.Value(BoolVal(false)))
            expect(optFuns["hex2bin"]!!.optimize(closedCtx, listOf(StrVal("ff")))).toBe(PhpOptResult.Leave)
            expect(optFuns["substr_count"]!!.optimize(closedCtx, listOf(StrVal("ababab"), StrVal("ab"), IntVal(-4L), IntVal(-1L)))).toEqual(PhpOptResult.Value(IntVal(1L)))
            expect(optFuns["substr_count"]!!.optimize(closedCtx, listOf(StrVal("ab"), StrVal("")))).toBe(PhpOptResult.Leave)

            expect(optFuns["base64_encode"]!!.optimize(closedCtx, listOf(StrVal("a")))).toEqual(PhpOptResult.Value(StrVal("YQ==")))
            expect(optFuns["base64_encode"]!!.optimize(closedCtx, listOf(StrVal("ab")))).toEqual(PhpOptResult.Value(StrVal("YWI=")))
            expect(optFuns["base64_encode"]!!.optimize(closedCtx, listOf(StrVal("")))).toEqual(PhpOptResult.Value(StrVal("")))
            expect(optFuns["base64_decode"]!!.optimize(closedCtx, listOf(StrVal("YQ=="), BoolVal(true)))).toEqual(PhpOptResult.Value(StrVal("a")))
            expect(optFuns["base64_decode"]!!.optimize(closedCtx, listOf(StrVal("YWI="), BoolVal(true)))).toEqual(PhpOptResult.Value(StrVal("ab")))
            expect(optFuns["base64_decode"]!!.optimize(closedCtx, listOf(StrVal("bad!"), BoolVal(true)))).toEqual(PhpOptResult.Value(BoolVal(false)))
            expect(optFuns["base64_decode"]!!.optimize(closedCtx, listOf(StrVal("/w==")))).toBe(PhpOptResult.Leave)
            expect(optFuns["urldecode"]!!.optimize(closedCtx, listOf(StrVal("%ZZ%FF")))).toBe(PhpOptResult.Leave)
            expect(optFuns["htmlspecialchars"]!!.optimize(closedCtx, listOf(StrVal("\"'"), IntVal(0L)))).toEqual(PhpOptResult.Value(StrVal("\"'")))
            expect(optFuns["md5"]!!.optimize(closedCtx, listOf(StrVal("a"), BoolVal(true)))).toBe(PhpOptResult.Leave)
            expect(optFuns["sha1"]!!.optimize(closedCtx, listOf(StrVal("a"), BoolVal(true)))).toBe(PhpOptResult.Leave)
            expect(optFuns["hash"]!!.optimize(closedCtx, listOf(StrVal("sha256"), StrVal("a"), BoolVal(true)))).toBe(PhpOptResult.Leave)
            expect(optFuns["hash_hmac"]!!.optimize(closedCtx, listOf(StrVal("sha256"), StrVal("a"), StrVal("k"), BoolVal(true)))).toBe(PhpOptResult.Leave)
            expect(optFuns["json_decode"]!!.optimize(closedCtx, listOf(StrVal("{\"a\":1}")))).toBe(PhpOptResult.Leave)
            expect(optFuns["json_decode"]!!.optimize(closedCtx, listOf(StrVal("[1,2]"), NullVal))).toBeInstanceOf(PhpOptResult.Value::class)
            expect(optFuns["http_build_query"]!!.optimize(
                closedCtx,
                listOf(
                    ArrayVal(mapOf(IntKey(0L) to StrVal("a b"), StrKey("n") to NullVal, StrKey("sub") to ArrayVal(mapOf(IntKey(0L) to StrVal("z"))))),
                    StrVal("p_"),
                    StrVal(";"),
                    IntVal(2L)
                )
            )).toEqual(PhpOptResult.Value(StrVal("p_0=a%20b;sub%5B0%5D=z")))
            expect(optFuns["pack"]!!.optimize(closedCtx, listOf(StrVal("C"), IntVal(0xFFL)))).toBe(PhpOptResult.Leave)

            // Math, types, arrays, paths
            expect(optFuns["abs"]!!.optimize(closedCtx, listOf(IntVal(Long.MIN_VALUE)))).toEqual(PhpOptResult.Value(FloatVal(-(Long.MIN_VALUE.toDouble()))))
            expect(optFuns["abs"]!!.optimize(closedCtx, listOf(FloatVal(-1.5)))).toEqual(PhpOptResult.Value(FloatVal(1.5)))
            expect(optFuns["abs"]!!.optimize(closedCtx, listOf(StrVal("-5")))).toEqual(PhpOptResult.Value(IntVal(5L)))
            expect(optFuns["abs"]!!.optimize(closedCtx, listOf(StrVal("-5.5")))).toEqual(PhpOptResult.Value(FloatVal(5.5)))
            expect(optFuns["abs"]!!.optimize(closedCtx, listOf(BoolVal(true)))).toEqual(PhpOptResult.Value(IntVal(1L)))
            expect(optFuns["abs"]!!.optimize(closedCtx, listOf(arr))).toBe(PhpOptResult.Leave)
            expect(optFuns["min"]!!.optimize(closedCtx, listOf(ArrayVal(emptyMap())))).toBe(PhpOptResult.Leave)
            expect(optFuns["min"]!!.optimize(closedCtx, listOf(ArrayVal(mapOf(IntKey(0L) to IntVal(9L), IntKey(1L) to IntVal(3L)))))).toEqual(PhpOptResult.Value(IntVal(3L)))
            expect(optFuns["round"]!!.optimize(closedCtx, listOf(FloatVal(Double.NaN)))).toBeInstanceOf(PhpOptResult.Value::class)
            expect(optFuns["round"]!!.optimize(closedCtx, listOf(FloatVal(1.0), IntVal(0L), IntVal(99L)))).toBe(PhpOptResult.Leave)
            expect(optFuns["pow"]!!.optimize(closedCtx, listOf(IntVal(2L), IntVal(100L)))).toBeInstanceOf(PhpOptResult.Value::class)
            expect(optFuns["intdiv"]!!.optimize(closedCtx, listOf(IntVal(Long.MIN_VALUE), IntVal(-1L)))).toBe(PhpOptResult.Leave)
            expect(optFuns["bindec"]!!.optimize(closedCtx, listOf(StrVal("1".repeat(65))))).toBe(PhpOptResult.Leave)
            expect(optFuns["hexdec"]!!.optimize(closedCtx, listOf(StrVal("g")))).toEqual(PhpOptResult.Value(IntVal(0L)))
            expect(optFuns["is_numeric"]!!.optimize(closedCtx, listOf(FloatVal(Double.NaN)))).toEqual(PhpOptResult.Value(BoolVal(false)))
            expect(optFuns["is_numeric"]!!.optimize(closedCtx, listOf(BoolVal(true)))).toEqual(PhpOptResult.Value(BoolVal(false)))
            expect(optFuns["is_object"]!!.optimize(closedCtx, listOf(arr))).toEqual(PhpOptResult.Value(BoolVal(false)))
            expect(optFuns["count"]!!.optimize(closedCtx, listOf(ArrayVal(mapOf(IntKey(0L) to arr)), IntVal(1L)))).toEqual(PhpOptResult.Value(IntVal(2L)))
            expect(optFuns["count"]!!.optimize(closedCtx, listOf(arr, IntVal(9L)))).toBe(PhpOptResult.Leave)
            expect(optFuns["array_keys"]!!.optimize(closedCtx, listOf(ArrayVal(mapOf(IntKey(0L) to StrVal("1"), StrKey("k") to IntVal(1L))), IntVal(1L), BoolVal(true)))).toBeInstanceOf(PhpOptResult.Value::class)
            expect(optFuns["array_flip"]!!.optimize(closedCtx, listOf(ArrayVal(mapOf(IntKey(0L) to BoolVal(true)))))).toBe(PhpOptResult.Leave)
            expect(optFuns["array_reverse"]!!.optimize(closedCtx, listOf(ArrayVal(mapOf(IntKey(0L) to StrVal("a"))), BoolVal(true)))).toBeInstanceOf(PhpOptResult.Value::class)
            expect(optFuns["dirname"]!!.optimize(closedCtx, listOf(StrVal(""), IntVal(1L)))).toEqual(PhpOptResult.Value(StrVal("")))
            expect(optFuns["dirname"]!!.optimize(closedCtx, listOf(StrVal("/"), IntVal(1L)))).toEqual(PhpOptResult.Value(StrVal("/")))
            expect(optFuns["dirname"]!!.optimize(closedCtx, listOf(StrVal("file.php"), IntVal(1L)))).toEqual(PhpOptResult.Value(StrVal(".")))
            expect(optFuns["dirname"]!!.optimize(closedCtx, listOf(StrVal("/a"), IntVal(0L)))).toBe(PhpOptResult.Leave)
            expect(optFuns["basename"]!!.optimize(closedCtx, listOf(StrVal("/")))).toEqual(PhpOptResult.Value(StrVal("")))
            expect(optFuns["basename"]!!.optimize(closedCtx, listOf(StrVal(".php"), StrVal(".php")))).toEqual(PhpOptResult.Value(StrVal(".php")))
            expect(optFuns["pathinfo"]!!.optimize(closedCtx, listOf(StrVal("/dir/noext"), IntVal(4L)))).toEqual(PhpOptResult.Value(StrVal("")))
        }
    }

    describe("Stage 1 PhpIntraFileOptimizer arithmetic, short-circuit, control-flow, and scope closure") {
        it("promotes Long overflow to Double and folds unary/binary/cast/pipe/array-offset/match/switch/magic constants") {
            val code = """
                <?php
                namespace Demo\Sub;
                use function strlen as slen;
                use const PHP_MAJOR_VERSION as MAJ;
                trait T {
                    public function tMeth(): array {
                        return [__TRAIT__, __METHOD__, __PROPERTY__];
                    }
                }
                interface I { public const IC = 1; }
                enum E: int { case A = 1 + 1; }
                class Box {
                    public int ${'$'}p = 1 + 2 {
                        get => 3 + 4;
                        set(int ${'$'}v) { ${'$'}x = 5 + 6; }
                    }
                    public function calc(): array {
                        ${'$'}addOv = PHP_INT_MAX + 1;
                        ${'$'}subOv = PHP_INT_MIN - 1;
                        ${'$'}mulOv = PHP_INT_MIN * -1;
                        ${'$'}negMin = -PHP_INT_MIN;
                        ${'$'}uStr = +"42" + (-"-3") + (~1) + (!0) + (+"abc");
                        ${'$'}div0 = 1 / 0;
                        ${'$'}mod0 = 1 % 0;
                        ${'$'}powOv = 2 ** 100;
                        ${'$'}arrAdd = [1 => 'a'] + [1 => 'b', 2 => 'c'];
                        ${'$'}cmp = (1 <=> 2) + (1 xor 0) + (2 & 3) + (1 | 2) + (3 ^ 1) + (1 << 2) + (8 >> 1);
                        ${'$'}sc1 = (false && ${'$'}dyn) || (true || ${'$'}dyn);
                        ${'$'}sc2 = (null ?? ${'$'}dyn) . ("ok" ?? ${'$'}dyn);
                        ${'$'}concat = (${'$'}dyn . "a") . "b";
                        ${'$'}casts = [(int)"9", (bool)1, (float)2, (string)3, (unset)${'$'}dyn, (array)5, (object)5];
                        ${'$'}tern = (true ? 10 : 20) + (false ? 10 : 30);
                        ${'$'}m1 = match(2) { 1 => 'one', 2 => 'two', default => 'd' };
                        ${'$'}m2 = match(99) { 1 => 'one', default => 'd' };
                        ${'$'}pipe = "  hi  " |> trim(...);
                        ${'$'}strOff = "hello"[-1];
                        ${'$'}spread = [...[10, 20], 'k' => 30]['k'];
                        ${'$'}enc = "v=" . MAJ;
                        ${'$'}encNonConst = "hi ${'$'}dyn";
                        ${'$'}bt = `echo ${'$'}dyn`;
                        ${'$'}magic = [__FILE__, __LINE__, __NAMESPACE__, __CLASS__, __FUNCTION__, slen("ab")];
                        return [${'$'}addOv, ${'$'}subOv, ${'$'}mulOv, ${'$'}negMin];
                    }
                }
                while (false) { echo "dead"; }
                for (; false;) { echo "dead"; }
                if (false) {
                    echo "a";
                } elseif (${'$'}dyn) {
                    echo "b";
                } elseif (true) {
                    echo "c";
                } else {
                    echo "d";
                }
                if (${'$'}dyn2) {
                    echo 1;
                } elseif (false) {
                    echo 2;
                } elseif (true) {
                    echo 3;
                } else {
                    echo 4;
                }
                switch (2) {
                    case 1:
                        echo "one";
                        break;
                    case 2:
                        echo "two";
                        break;
                }
                switch (9) {
                    case 1:
                        echo "one";
                        break;
                }
                {
                    ${'$'}blk = 1 + 1;
                }
                do { echo 1; } while (${'$'}dyn3);
                foreach ([1 + 1] as ${'$'}v) { echo ${'$'}v; }
                try { throw new \Exception(); } catch (\Throwable ${'$'}e) { echo 1; } finally { echo 2; }
                declare(ticks=1) { echo 3; }
                ${'$'}cl = static function (${'$'}a = 1 + 1) { return ${'$'}a; };
                ${'$'}ar = fn(${'$'}b = 2 + 2) => ${'$'}b;
                ${'$'}an = new class { public int ${'$'}q = 1 + 1; };
            """.trimIndent()

            val parsed = PhpParser(code, "/app/test.php").parse()
            val opt = PhpIntraFileOptimizer().optimize(parsed)
            val ns = opt.statements[0] as PhpNamespaceStmt
            val cls = ns.statements.filterIsInstance<PhpClassDecl>().single()
            val calc = cls.members.filterIsInstance<PhpMethodDecl>().single()
            val body = calc.body!!
            fun rhs(varName: String): PhpExpression = body
                .filterIsInstance<PhpExpressionStmt>()
                .mapNotNull { it.expression as? PhpAssignExpr }
                .first { (it.target as PhpVariableExpr).name == varName }.value

            expect(rhs("addOv")).toBeInstanceOf(PhpFloatLit::class)
            expect(rhs("subOv")).toBeInstanceOf(PhpFloatLit::class)
            expect(rhs("mulOv")).toBeInstanceOf(PhpFloatLit::class)
            expect(rhs("negMin")).toBeInstanceOf(PhpFloatLit::class)
            expect((rhs("sc1") as PhpBoolLit).value).toBe(true)
            expect((rhs("m1") as PhpStringLit).value).toBe("two")
            expect((rhs("m2") as PhpStringLit).value).toBe("d")
            expect((rhs("pipe") as PhpStringLit).value).toBe("hi")
            expect((rhs("strOff") as PhpStringLit).value).toBe("o")
            expect((rhs("spread") as PhpIntLit).value).toBe(30L)
            expect((rhs("enc") as PhpStringLit).value).toBe("v=8")
            expect(rhs("encNonConst")).toBeInstanceOf(PhpEncapsedStringExpr::class)
            expect(rhs("bt")).toBeInstanceOf(PhpEncapsedStringExpr::class)
            expect(ns.statements.any { it is PhpWhileStmt }).toBe(false)
            expect(ns.statements.any { it is PhpForStmt }).toBe(false)
            expect(ns.statements.any { it is PhpSwitchStmt }).toBe(false)

            // Direct AST encapsed string with constant PhpNameExpr folds to PhpStringLit
            val encFoldProg = PhpIntraFileOptimizer().optimize(
                PhpProgram(
                    listOf(
                        PhpExpressionStmt(
                            PhpAssignExpr(
                                PhpVariableExpr("ef"),
                                PhpEncapsedStringExpr(
                                    listOf(PhpStringLit("php="), PhpNameExpr("PHP_MAJOR_VERSION")),
                                    "double_quote"
                                )
                            )
                        )
                    ),
                    "/enc.php"
                )
            )
            val efVal = ((encFoldProg.statements[0] as PhpExpressionStmt).expression as PhpAssignExpr).value
            expect((efVal as PhpStringLit).value).toBe("php=8")
        }
    }

    describe("Stage 2 PhpWholeProgramOptimizer, PhpDeclaredSymbolCollector, and PhpStandaloneNoopAnalyzer") {
        it("handles use aliases, constant joins, cyclic/missing/unresolvable imports, fixed-point convergence, and tree-shaking") {
            val parsedPaths = mutableListOf<String>()
            val missingPaths = mutableListOf<String>()
            val files = mapOf(
                "/app/entry.php" to """
                    <?php
                    namespace App\Main;
                    use App\Lib as L;
                    use function strlen as my_strlen;
                    define('A_CONST', 'x');
                    define('A_CONST', 'ignored');
                    define('NON_CONST', ${'$'}runtime);
                    const NS_CONST = 10;
                    if (false) {
                        require_once __DIR__ . '/dead_branch.php';
                    } elseif (${'$'}dyn) {
                        require_once __DIR__ . '/helper.php';
                        define('BRANCH_ONLY', 1);
                    } else {
                        define('BRANCH_AGREE', 99);
                    }
                    if (${'$'}dyn2) {
                        echo 1;
                    } elseif (false) {
                        require_once __DIR__ . '/dead_ei.php';
                    } elseif (true) {
                        echo BRANCH_AGREE ?? 0;
                    }
                    class UsedBase {}
                    interface UsedIface {}
                    trait UsedTrait {}
                    enum UsedEnum implements UsedIface { case One; }
                    class Child extends UsedBase implements UsedIface {
                        use UsedTrait;
                        public const C = 7;
                        public UsedEnum ${'$'}e;
                        public function go(?UsedBase ${'$'}b): UsedIface|UsedBase {
                            ${'$'}f = function () { return helper_used(); };
                            return ${'$'}b;
                        }
                    }
                    class UnusedCls {}
                    interface UnusedIface {}
                    trait UnusedTrait {}
                    enum UnusedEnum { case X; }
                    function helper_used(): int { return Child::C + FORWARD_C; }
                    function unused_fn(): int { return 1; }
                    define('FORWARD_C', 5);
                    define('UNUSED_DEF', 123);
                    ${'$'}len = my_strlen('abcd');
                    ${'$'}obj = new Child(null);
                    echo ${'$'}obj->go(null);
                    ${'$'}mExpr = require '/missing_expr.php';
                    require __DIR__ . '/early_ret.php';
                """.trimIndent(),
                "/app/early_ret.php" to """
                    <?php
                    if (${'$'}dyn) { return 1; }
                    return 2;
                """.trimIndent(),
                "/app/helper.php" to """
                    <?php
                    require __DIR__ . '/cyc.php';
                    define('BRANCH_AGREE', 99);
                    return ['x' => ${'$'}dyn];
                """.trimIndent(),
                "/app/cyc.php" to """
                    <?php
                    require __DIR__ . '/cyc.php';
                """.trimIndent()
            )
            val loader = PhpFileLoader.inMemory(files)

            // STRICT throws on missing entry
            expect {
                PhpWholeProgramOptimizer().optimize("/app/missing_entry.php", loader)
            }.toThrow(UnresolvableDynamicImportException::class)

            // STRICT throws on cyclic non-*_once include
            expect {
                PhpWholeProgramOptimizer(PhpWholeProgramOptions(policy = StaticImportPolicy.STRICT))
                    .optimize("/app/cyc.php", loader)
            }.toThrow(UnresolvableDynamicImportException::class)

            // STRICT throws on missing static import
            val missingLoader = PhpFileLoader.inMemory(mapOf("/m.php" to "<?php require '/nope.php';"))
            expect {
                PhpWholeProgramOptimizer(PhpWholeProgramOptions(policy = StaticImportPolicy.STRICT))
                    .optimize("/m.php", missingLoader)
            }.toThrow(UnresolvableDynamicImportException::class)

            val missingExprLoader = PhpFileLoader.inMemory(mapOf("/me.php" to "<?php ${'$'}x = require '/nope.php';"))
            expect {
                PhpWholeProgramOptimizer(PhpWholeProgramOptions(policy = StaticImportPolicy.STRICT))
                    .optimize("/me.php", missingExprLoader)
            }.toThrow(UnresolvableDynamicImportException::class)

            val dynExprLoader = PhpFileLoader.inMemory(mapOf("/de.php" to "<?php ${'$'}x = require ${'$'}p;"))
            expect {
                PhpWholeProgramOptimizer(PhpWholeProgramOptions(policy = StaticImportPolicy.STRICT))
                    .optimize("/de.php", dynExprLoader)
            }.toThrow(UnresolvableDynamicImportException::class)

            // HYBRID_BOUNDARY succeeds on cyclic/missing/dynamic
            val hybrid = PhpWholeProgramOptimizer(
                PhpWholeProgramOptions(
                    policy = StaticImportPolicy.HYBRID_BOUNDARY,
                    onProgramParsed = { p, _, _ -> parsedPaths.add(p) },
                    onMissingProbe = { p -> missingPaths.add(p) }
                )
            ).optimize("/app/entry.php", loader)
            expect(hybrid.report.isClosedWorld).toBe(false)
            expect(hybrid.report.prunedFiles).toContain("/app/dead_branch.php")
            expect(hybrid.report.prunedFiles).toContain("/app/dead_ei.php")
            expect(parsedPaths).toContain("/app/entry.php")

            // Closed-world multi-pass fixed-point + AST pass + tree-shaking + define stripping
            val pass = object : PhpAstOptimizationPass {
                override val id: String = "noop_pass"
                override fun optimize(program: PhpProgram, context: PhpOptimizationContext): PhpProgram = program
            }
            val closedFiles = mapOf(
                "/c/index.php" to """
                    <?php
                    namespace App;
                    class Base {}
                    interface Iface {}
                    trait Tr {}
                    enum En: int implements Iface { case V = 1; }
                    class Used extends Base implements Iface {
                        use Tr;
                        public const K = 3;
                        public function m(En ${'$'}e): Base { return new Base(); }
                    }
                    class Dead {}
                    function forward_caller(): int { return LATER_CONST; }
                    define('LATER_CONST', 11);
                    define('DEAD_DEFINE', 42);
                    echo (new Used())->m(En::V);
                    echo forward_caller();
                    echo Used::K;
                """.trimIndent()
            )
            val closedLinked = PhpWholeProgramOptimizer(
                PhpWholeProgramOptions(
                    engineConfig = PhpEngineCompileConfig.default().withAstPass(pass),
                    maxFixedPointIterations = 4
                )
            ).optimize("/c/index.php", PhpFileLoader.inMemory(closedFiles))
            expect(closedLinked.report.isClosedWorld).toBe(true)
            expect(closedLinked.report.strippedDefines).toContain("DEAD_DEFINE")
            expect(closedLinked.report.treeShakenSymbols).toContain("app$$" + "dead")
            expect(closedLinked.report.treeShakenSymbols.contains("app$$" + "used")).toBe(false)
        }

        it("covers PhpDeclaredSymbolCollector namespace resolution and PhpStandaloneNoopAnalyzer branches") {
            val code = """
                <?php
                namespace App\Core;
                use function Vendor\vfn as aliasFn;
                function localFn() {}
                function strlen() {}
                if (true) { define('IF_C', 1); } else { define('EL_C', 2); }
                while (false) { define('W_C', 1); }
                do { define('DW_C', 1); } while (false);
                for (;;) { define('F_C', 1); break; }
                foreach ([] as ${'$'}x) { define('FE_C', 1); }
                switch (1) { case 1: define('SW_C', 1); break; }
                try { define('TR_C', 1); } catch (\Throwable ${'$'}e) { define('CA_C', 1); } finally { define('FI_C', 1); }
                declare(ticks=1) { define('DC_C', 1); }
                { define('BL_C', 1); }
                define('B_L', 1) && define('B_R', 2);
            """.trimIndent()
            val collector = PhpDeclaredSymbolCollector.collect(PhpParser(code, "sym.php").parse())
            expect(collector.resolveCandidateFunctionNames("strlen", true, false, "App\\Core", emptyMap())).toEqual(listOf("strlen"))
            expect(collector.resolveCandidateFunctionNames("localFn", false, true, "App\\Core", emptyMap())).toEqual(emptyList<String>())
            expect(collector.resolveCandidateFunctionNames("aliasFn", false, false, "App\\Core", mapOf("aliasfn" to "vendor$$" + "vfn"))).toEqual(listOf("vendor$$" + "vfn"))
            expect(collector.resolveCandidateFunctionNames("Sub\\x", false, false, "App\\Core", mapOf("sub" to "vendor$$" + "sub"))).toEqual(listOf("vendor$$" + "sub$$" + "x"))
            expect(collector.resolveCandidateFunctionNames("strlen", false, false, "App\\Core", emptyMap())).toEqual(emptyList<String>())
            expect(collector.resolveCandidateFunctionNames("strtolower", false, false, "App\\Core", emptyMap())).toEqual(
                listOf("app$$" + "core$$" + "strtolower", "strtolower")
            )

            val noopCfg = PhpEngineCompileConfig.default()
                .withBuiltinInterfaces("KnownIface")
                .withBuiltinTraits("KnownTrait")
                .withBuiltinEnums("KnownEnum")
            val analyzer = PhpStandaloneNoopAnalyzer(noopCfg)
            val noopGuard = """
                <?php
                declare(strict_types=1) { }
                { if (false) { echo 1; } elseif (true) { } }
                while (false) { echo 1; }
                if (!interface_exists('KnownIface') || trait_exists('MissingTrait') || enum_exists('MissingEnum') || !extension_loaded('json') || function_exists('missing_fn')) {
                    exit(0);
                }
                defined('KNOWN') || (true && true);
                if (false && ${'$'}x) { echo 1; }
                return [1, +1, -1, !false];
                __halt_compiler();
            """.trimIndent()
            expect(analyzer.analyze(PhpParser(noopGuard, "g.php").parse())).toEqual(
                PhpStandaloneNoopResult.Noop(PhpNoopReason.GUARD_EXIT)
            )
            expect(analyzer.analyze(PhpParser("<?php return ${'$'}dyn;", "r.php").parse())).toBe(PhpStandaloneNoopResult.NotNoop)
            expect(analyzer.analyze(PhpParser("<?php while (${'$'}dyn) {}", "w.php").parse())).toBe(PhpStandaloneNoopResult.NotNoop)
            expect(analyzer.analyze(PhpParser("<?php for (;;) {}", "f.php").parse())).toBe(PhpStandaloneNoopResult.NotNoop)
        }

        it("covers remaining PhpIntraFileOptimizer branches, operators, switches, defaults, and array/name literals") {
            val intra = PhpIntraFileOptimizer()
            val emptyCollector = PhpDeclaredSymbolCollector.collect(PhpProgram(emptyList(), "/empty.php"))

            // Default-arg entry points optimizeStatements(...) & evaluateExpression(...)
            val stmtsDefault = intra.optimizeStatements(
                listOf(PhpReturnStmt(PhpIntLit(1L)), PhpEchoStmt(listOf(PhpIntLit(2L)))),
                "/def.php",
                emptyCollector
            )
            expect(stmtsDefault.size).toEqual(1)
            val throwFirst = intra.optimizeStatements(
                listOf(PhpExpressionStmt(PhpThrowExpr(PhpVariableExpr("e"))), PhpEchoStmt(listOf(PhpIntLit(2L)))),
                "/throw_first.php",
                emptyCollector
            )
            expect(throwFirst.size).toEqual(1)
            val throwAfterChanged = intra.optimizeStatements(
                listOf(
                    PhpExpressionStmt(PhpBinaryExpr(PhpIntLit(1L), "+", PhpIntLit(2L))),
                    PhpExpressionStmt(PhpThrowExpr(PhpVariableExpr("e"))),
                    PhpEchoStmt(listOf(PhpIntLit(3L)))
                ),
                "/throw_after.php",
                emptyCollector
            )
            expect(throwAfterChanged.size).toEqual(2)
            expect(intra.evaluateExpression(PhpNameExpr("true"))).toEqual(BoolVal(true))
            expect(intra.evaluateExpression(PhpNameExpr("false"))).toEqual(BoolVal(false))
            expect(intra.evaluateExpression(PhpNameExpr("null"))).toEqual(NullVal)
            expect(PhpOptimizationContext.normalizeConstantName("\\FOO")).toEqual("FOO")
            expect(IntVal(1L).looseEquals(BoolVal(true))).toBe(true)

            // PhpCompileTimeJson remaining edge branches
            expect(PhpCompileTimeJson.encode(StrVal("\u00e9"), 0, 512)).toEqual("\"\\u00e9\"")
            expect(PhpCompileTimeJson.decodeAssociative("xyz")).toBeNull()
            expect(PhpCompileTimeJson.decodeAssociative("0")).toEqual(IntVal(0L))
            expect(PhpCompileTimeJson.decodeAssociative("[1")).toBeNull()
            expect(PhpCompileTimeJson.decodeAssociative("{\"a\":1")).toBeNull()

            // PhpBuiltinOptFuns remaining Leave / edge branches
            val optFuns = PhpBuiltinOptFuns.defaultOptFuns()
            val bCtx = PhpOptimizationContext(PhpEngineCompileConfig.default())
            expect(optFuns["substr"]!!.optimize(bCtx, listOf(StrVal("abc"), IntVal(1L), StrVal("bad")))).toBe(PhpOptResult.Leave)
            expect(optFuns["hash"]!!.optimize(bCtx, listOf(StrVal("no_such_algo"), StrVal("abc")))).toBe(PhpOptResult.Leave)
            expect(optFuns["hash_hmac"]!!.optimize(bCtx, listOf(StrVal("no_such_algo"), StrVal("abc"), StrVal("k")))).toBe(PhpOptResult.Leave)
            expect(optFuns["json_decode"]!!.optimize(bCtx, listOf(StrVal("{\"a\":1}"), IntVal(1L)))).toEqual(
                PhpOptResult.Value(ArrayVal(mapOf(StrKey("a") to IntVal(1L))))
            )
            expect(optFuns["abs"]!!.optimize(bCtx, listOf(StrVal("99999999999999999999999999")))).toEqual(
                PhpOptResult.Value(FloatVal("99999999999999999999999999".toDouble()))
            )
            expect(optFuns["is_int"]!!.optimize(bCtx, listOf(IntVal(1L)))).toEqual(PhpOptResult.Value(BoolVal(true)))
            expect(optFuns["is_long"]!!.optimize(bCtx, listOf(IntVal(1L)))).toEqual(PhpOptResult.Value(BoolVal(true)))
            expect(optFuns["is_float"]!!.optimize(bCtx, listOf(FloatVal(1.5)))).toEqual(PhpOptResult.Value(BoolVal(true)))
            expect(optFuns["array_reverse"]!!.optimize(bCtx, listOf(ArrayVal(mapOf(StrKey("a") to IntVal(1L), StrKey("b") to IntVal(2L))), BoolVal(false)))).toEqual(
                PhpOptResult.Value(ArrayVal(mapOf(StrKey("b") to IntVal(2L), StrKey("a") to IntVal(1L))))
            )
            expect(optFuns["str_replace"]!!.optimize(bCtx, listOf(ArrayVal(mapOf(IntKey(0L) to StrVal("a"))), StrVal("x"), StrVal("aba")))).toEqual(
                PhpOptResult.Value(StrVal("xbx"))
            )
            expect(optFuns["implode"]!!.optimize(bCtx, listOf(IntVal(123L)))).toBe(PhpOptResult.Leave)
            expect(optFuns["implode"]!!.optimize(bCtx, listOf(StrVal(","), ArrayVal(emptyMap()), IntVal(1L)))).toBe(PhpOptResult.Leave)
            expect(optFuns["min"]!!.optimize(bCtx, listOf(IntVal(1L)))).toBe(PhpOptResult.Leave)
            expect(optFuns["round"]!!.optimize(bCtx, listOf(FloatVal(2.4), IntVal(0L), IntVal(4L)))).toEqual(PhpOptResult.Value(FloatVal(2.0)))
            expect(optFuns["intdiv"]!!.optimize(bCtx, listOf(BoolVal(true), StrVal("1")))).toEqual(PhpOptResult.Value(IntVal(1L)))
            expect(optFuns["intdiv"]!!.optimize(bCtx, listOf(ArrayVal(emptyMap()), IntVal(1L)))).toBe(PhpOptResult.Leave)
            expect(optFuns["intdiv"]!!.optimize(bCtx, listOf(IntVal(1L), IntVal(0L)))).toBe(PhpOptResult.Leave)
            expect(optFuns["intdiv"]!!.optimize(bCtx, listOf(IntVal(Long.MIN_VALUE), IntVal(-1L)))).toBe(PhpOptResult.Leave)
            expect(optFuns["hexdec"]!!.optimize(bCtx, listOf(StrVal("z")))).toEqual(PhpOptResult.Value(IntVal(0L)))
            expect(optFuns["dirname"]!!.optimize(bCtx, listOf(StrVal("/a/b//")))).toEqual(PhpOptResult.Value(StrVal("/a")))
            expect(optFuns["dirname"]!!.optimize(bCtx, listOf(StrVal("/a//b")))).toEqual(PhpOptResult.Value(StrVal("/a")))
            expect(PhpBuiltinOptFuns.phpBasename("foo.txt")).toEqual("foo.txt")
            expect(optFuns["version_compare"]!!.optimize(bCtx, listOf(StrVal("1.0foo"), StrVal("1.0bar"), StrVal(">")))).toEqual(
                PhpOptResult.Value(BoolVal(true))
            )
            expect(optFuns["sprintf"]!!.optimize(bCtx, listOf(StrVal("% d"), IntVal(5L)))).toEqual(PhpOptResult.Value(StrVal("5")))

            // PhpIntraFileOptimizer code exercising remaining operators, control-flow, aliases, casts, and AST variants
            val stage1Code = """
                <?php
                namespace Demo\Ns;
                use Vendor\Pkg as P;
                use const Vendor\Pkg\OUTER as OUTER_C;
                function f_flow(${'$'}dyn, ${'$'}k, ${'$'}cls) {
                    ${'$'}x = 1;
                    ${'$'}x = throw new \Exception('boom');
                    echo "dead after throw";
                }
                function f_if_switch(${'$'}dyn) {
                    if (false) {
                        echo 1;
                    } elseif (false) {
                        echo 2;
                    } elseif (true) {
                        echo 3;
                    }
                    switch (99) {
                        case 1:
                            echo 1;
                            break;
                        default:
                            echo 2;
                    }
                    switch (1) {
                        case ${'$'}dyn:
                            echo 9;
                            break;
                    }
                    switch (1) {
                        case 1:
                            return 10;
                    }
                }
                ${'$'}c1 = P\Sub::class;
                ${'$'}c2 = Other\Sub::class;
                ${'$'}c3 = P\VAL;
                ${'$'}c4 = Other\VAL;
                ${'$'}sp = (${'$'}cls)::prop;
                ${'$'}u = [
                    +"1.5", +[], -"99999999999999999999999999", -"1.5", -"abc", -[],
                    ~1.5, ~"ab", ~true, +[1 + 2]
                ];
                ${'$'}b = [
                    1 !== 2, 1 == "1", 1 != 2, 1 <> 2, 1 < 2, 1 <= 1, 2 > 1, 2 >= 2,
                    3 & 1, 1 | 2, 8 >> 1, 8 >> -1, [1 + 1] - 1,
                    5 - 2, 1.5 + 2.5, 5.5 - 2.0, 6 / 2, 5 / 2, 2 ** 3,
                    " 42 " + 1, "1.5" + 1
                ];
                ${'$'}m_nomatch = match (99) { 1 => 'a', 2 => 'b' };
                ${'$'}named_call = strlen(string: "abc");
                ${'$'}pipe_leave = "json" |> phpversion(...);
                ${'$'}dim_num = (42)[0];
                ${'$'}arr_ref = [&${'$'}x];
                ${'$'}arr_dyn_spread = [...${'$'}x];
                ${'$'}arr_dyn_key = [${'$'}k => 1];
                ${'$'}arr_str_spread = [...['a' => 1, 'b' => 2]];
            """.trimIndent()
            val optProg = intra.optimize(PhpParser(stage1Code, "/s1_extra.php").parse())
            val ns = optProg.statements[0] as PhpNamespaceStmt
            val fnIf = ns.statements.filterIsInstance<PhpFunctionDecl>().first { it.name == "f_if_switch" }
            expect(fnIf.body.any { it is PhpIfStmt }).toBe(false)
            expect(fnIf.body.filterIsInstance<PhpSwitchStmt>().size).toEqual(2)

            // Direct AST nodes not produced by syntax or for exact branch: PhpCastExpr("unset") on literal, PhpThrowExpr
            val directUnset = intra.optimize(
                PhpProgram(listOf(PhpExpressionStmt(PhpAssignExpr(PhpVariableExpr("u"), PhpCastExpr("unset", PhpIntLit(5L))))), "/u.php")
            )
            expect(((directUnset.statements[0] as PhpExpressionStmt).expression as PhpAssignExpr).value).toEqual(PhpNullLit())
            val directThrow = intra.optimize(
                PhpProgram(listOf(PhpExpressionStmt(PhpThrowExpr(PhpBinaryExpr(PhpStringLit("a"), ".", PhpStringLit("b"))))), "/t.php")
            )
            expect(((directThrow.statements[0] as PhpExpressionStmt).expression as PhpThrowExpr).expression).toEqual(PhpStringLit("ab"))

            // PhpDeclaredSymbolCollector remaining branch: Sub\fn in namespace + non-literal class const
            val symCode = """
                <?php
                namespace App;
                class K { public const COMP = 1 + 2; }
            """.trimIndent()
            val symCollector = PhpDeclaredSymbolCollector.collect(PhpParser(symCode, "/sym2.php").parse())
            expect(symCollector.resolveCandidateFunctionNames("Sub\\fn", false, false, "App", emptyMap())).toEqual(listOf("app$$" + "sub$$" + "fn"))
        }

        it("covers remaining PhpWholeProgramOptimizer and PhpStandaloneNoopAnalyzer branches") {
            val defaultPriorityPass = object : PhpAstOptimizationPass {
                override val id: String = "default_prio"
                override fun optimize(program: PhpProgram, context: PhpOptimizationContext): PhpProgram = program
            }
            val customPriorityPass = object : PhpAstOptimizationPass {
                override val id: String = "custom_prio"
                override val priority: Int = 10
                override fun optimize(program: PhpProgram, context: PhpOptimizationContext): PhpProgram = program
            }
            val files = mapOf(
                "/wp/main.php" to """
                    <?php
                    namespace App;
                    {
                        require __DIR__ . '/blk.php';
                    }
                    define(${'$'}dynConst, 1);
                    while (false) {
                        require '/dead_while.php';
                    }
                    while (${'$'}cond) {
                        define('IN_WHILE', 1);
                        break;
                    }
                    if (false) {
                        require '/dead_1.php';
                    } elseif (true) {
                        echo 'chosen';
                    } elseif (false) {
                        require '/dead_2.php';
                    } else {
                        require '/dead_3.php';
                    }
                    if (false) {
                        require '/dead_4.php';
                    } else {
                        echo 'else_ok';
                    }
                    if (${'$'}d) {
                        echo 1;
                    } elseif (true) {
                        echo 2;
                    } elseif (false) {
                        require '/dead_5.php';
                    } else {
                        require '/dead_6.php';
                    }
                    define('PURE_FOLD', 1);
                    defined('PURE_FOLD') || define('PURE_FOLD', 2);
                    ${'$'}orPrune = true || (require '/dead_or.php');
                    ${'$'}andPrune = false && (require '/dead_and.php');
                    ${'$'}t1 = true ? 1 : (require '/dead_t1.php');
                    ${'$'}t2 = false ? (require '/dead_t2.php') : 2;
                    require __DIR__ . '/nonlit_ret.php';
                    require __DIR__ . '/early_ret2.php';
                    require __DIR__ . '/dead_ns_after_ret.php';
                    ${'$'}ro = require_once __DIR__ . '/blk.php';
                    ${'$'}dynInc = require ${'$'}dynPath;
                    require '/missing_stmt.php';
                    ${'$'}cycE = require __DIR__ . '/cyc_expr.php';
                    if (false) {
                        while (${'$'}x) { require '/dead_w.php'; }
                        do { require '/dead_dw.php'; } while (${'$'}x);
                        for (;;) { require '/dead_f.php'; }
                        foreach (${'$'}xs as ${'$'}v) { require '/dead_fe.php'; }
                        switch (${'$'}s) { case 1: require '/dead_sw.php'; }
                        try { require '/dead_try.php'; } catch (\Throwable ${'$'}e) { require '/dead_catch.php'; } finally { require '/dead_fin.php'; }
                        echo (require '/dead_echo.php');
                        ${'$'}deadBin = (require '/dead_bl.php') + (require '/dead_br.php');
                        ${'$'}deadTern = (${'$'}x ? require '/dead_tt.php' : require '/dead_te.php');
                    }
                    class A {}
                    class B {}
                    enum E implements I { case C; }
                    interface I {}
                    class RefHolder {
                        public int ${'$'}p = 1 {
                            get { return CONST_IN_HOOK; }
                            set(int ${'$'}v) { ${'$'}this->p = ${'$'}v + CONST_IN_HOOK; }
                        }
                        public function m(A&B ${'$'}ab): void {
                            ${'$'}x =& ${'$'}y;
                            ${'$'}x += CONST_IN_HOOK;
                            ${'$'}arr = [CONST_IN_HOOK => 1];
                            list(${'$'}a, , ${'$'}b) = [${'$'}x, 2, 3];
                            ${'$'}this?->foo(CONST_IN_HOOK);
                            ${'$'}mv = match (${'$'}v) { CONST_IN_HOOK => 1, default => 2 };
                            ${'$'}pv = ${'$'}v |> fn(${'$'}z) => ${'$'}z;
                            while (${'$'}v) { ${'$'}v = CONST_IN_HOOK; }
                            do { ${'$'}v = CONST_IN_HOOK; } while (${'$'}v);
                            for (${'$'}i = 0; ${'$'}i < 1; ${'$'}i++) { echo ${'$'}i; }
                            switch (${'$'}v) { case 1: echo 1; default: break; }
                            try { ${'$'}v = 1; } catch (A ${'$'}e) { echo 1; } finally { echo 2; }
                            { echo helper_sym(); }
                            ${'$'}ab?->ping();
                            A::stat();
                            if (${'$'}ab instanceof B) { echo 1; }
                        }
                    }
                    function helper_sym(): int { return 1; }
                    echo (new RefHolder())->m(${'$'}x);
                    return;
                    require '/dead_after_ret.php';
                    function hoisted_fn() {}
                    class HoistedCls {}
                    interface HoistedIface {}
                    trait HoistedTrait {}
                    enum HoistedEnum { case Z; }
                    lbl_after:
                """.trimIndent(),
                "/wp/blk.php" to """
                    <?php
                    function blk_fn(): int { return 7; }
                """.trimIndent(),
                "/wp/nonlit_ret.php" to """
                    <?php
                    return ${'$'}dyn + 1;
                """.trimIndent(),
                "/wp/early_ret2.php" to """
                    <?php
                    if (${'$'}dyn) { return blk_fn(); }
                    return 0;
                """.trimIndent(),
                "/wp/cyc_expr.php" to """
                    <?php
                    ${'$'}r = require __DIR__ . '/cyc_expr.php';
                """.trimIndent(),
                "/wp/dead_ns_after_ret.php" to """
                    <?php
                    return;
                    namespace Sub;
                    require '/dead_ns.php';
                """.trimIndent()
            )
            val loader = PhpFileLoader.inMemory(files)

            // Cyclic non-*_once inside expression throws in STRICT
            expect {
                PhpWholeProgramOptimizer(PhpWholeProgramOptions(policy = StaticImportPolicy.STRICT))
                    .optimize("/wp/cyc_expr.php", loader)
            }.toThrow(UnresolvableDynamicImportException::class)

            // HYBRID_BOUNDARY with two AST passes (covers default priority + helperUnits pass loop + collectPrunedIncludes + treeShake)
            val linked = PhpWholeProgramOptimizer(
                PhpWholeProgramOptions(
                    policy = StaticImportPolicy.HYBRID_BOUNDARY,
                    engineConfig = PhpEngineCompileConfig.default()
                        .withAstPass(defaultPriorityPass)
                        .withAstPass(customPriorityPass)
                )
            ).optimize("/wp/main.php", loader)
            expect(linked.report.isClosedWorld).toBe(false)
            expect(linked.report.prunedFiles).toContain("/dead_while.php")
            expect(linked.report.prunedFiles).toContain("/dead_or.php")
            expect(linked.report.prunedFiles).toContain("/dead_and.php")
            expect(linked.report.prunedFiles).toContain("/dead_t1.php")
            expect(linked.report.prunedFiles).toContain("/dead_t2.php")
            expect(linked.report.prunedFiles).toContain("/dead_ns.php")
            expect(linked.report.prunedFiles).toContain("/dead_after_ret.php")
            expect(linked.report.elidedOnceIncludes).toContain("/wp/blk.php")

            // Closed-world run with stripDeadDefines enabled so scanConstRefsInExpr / scanConstRefsInStatements run on every node kind
            val closedScanFiles = mapOf(
                "/scan/index.php" to """
                    <?php
                    define('CONST_IN_HOOK', 1);
                    define('CONST_IN_EXPR_HOOK', 2);
                    define('CONST_UNUSED', 3);
                    class HookAndScan {
                        public int ${'$'}p = 1 {
                            get { return CONST_IN_HOOK; }
                            set(int ${'$'}v) { ${'$'}this->p = ${'$'}v + CONST_IN_EXPR_HOOK; }
                        }
                        public int ${'$'}q = 2 {
                            get => CONST_IN_EXPR_HOOK;
                        }
                        public function run(${'$'}v, ${'$'}y): void {
                            ${'$'}x =& ${'$'}y;
                            ${'$'}x += CONST_IN_HOOK;
                            ${'$'}arr = [CONST_IN_HOOK => 1];
                            list(${'$'}a, , ${'$'}b) = [${'$'}x, 2, 3];
                            ${'$'}this?->foo(CONST_IN_HOOK);
                            ${'$'}mv = match (${'$'}v) { CONST_IN_HOOK => 1, default => 2 };
                            ${'$'}pv = ${'$'}v |> fn(${'$'}z) => ${'$'}z;
                            while (${'$'}v) { ${'$'}v = CONST_IN_HOOK; }
                            do { ${'$'}v = CONST_IN_HOOK; } while (${'$'}v);
                            for (${'$'}i = 0; ${'$'}i < 1; ${'$'}i++) { echo ${'$'}i; }
                            foreach (${'$'}arr as ${'$'}item) { echo ${'$'}item; }
                            switch (${'$'}v) { case 1: echo 1; default: break; }
                            try { ${'$'}v = 1; } catch (\Throwable ${'$'}e) { echo 1; } finally { echo 2; }
                        }
                    }
                    echo (new HookAndScan())->run(${'$'}dynA, ${'$'}dynB);
                """.trimIndent()
            )
            val closedScan = PhpWholeProgramOptimizer(
                PhpWholeProgramOptions(policy = StaticImportPolicy.STRICT, stripDeadDefines = true)
            ).optimize("/scan/index.php", PhpFileLoader.inMemory(closedScanFiles))
            expect(closedScan.report.isClosedWorld).toBe(true)
            expect(closedScan.report.strippedDefines).toContain("CONST_UNUSED")

            // PhpStandaloneNoopAnalyzer remaining branches
            val noopCfg = PhpEngineCompileConfig.default()
            val noop = PhpStandaloneNoopAnalyzer(noopCfg)
            expect(noop.analyze(PhpParser("<?php echo 1;", "e.php").parse())).toBe(PhpStandaloneNoopResult.NotNoop)
            expect(noop.analyze(PhpParser("<?php if (false) { echo 1; } else { }", "el.php").parse())).toEqual(
                PhpStandaloneNoopResult.Noop(PhpNoopReason.CONSTANT_BRANCH_NOOP)
            )
            expect(noop.analyze(PhpParser("<?php true || echo_missing(); false && echo_missing();", "sc.php").parse())).toEqual(
                PhpStandaloneNoopResult.Noop(PhpNoopReason.CONSTANT_BRANCH_NOOP)
            )
            expect(noop.analyze(PhpParser("<?php +true; -true; 1 === 1; 1 !== 2; 1 == 1; 1 != 2; 'a' . 'b'; strlen('abc');", "ops.php").parse())).toEqual(
                PhpStandaloneNoopResult.Noop(PhpNoopReason.EMPTY_FILE)
            )
            expect(noop.analyze(PhpParser("<?php defined(123);", "d_bad.php").parse())).toBe(PhpStandaloneNoopResult.NotNoop)
            expect(noop.analyze(PhpParser("<?php function_exists(123);", "f_bad.php").parse())).toBe(PhpStandaloneNoopResult.NotNoop)
            expect(noop.analyze(PhpParser("<?php class_exists(123);", "c_bad.php").parse())).toBe(PhpStandaloneNoopResult.NotNoop)
            expect(noop.analyze(PhpParser("<?php interface_exists(123);", "i_bad.php").parse())).toBe(PhpStandaloneNoopResult.NotNoop)
            expect(noop.analyze(PhpParser("<?php trait_exists(123);", "t_bad.php").parse())).toBe(PhpStandaloneNoopResult.NotNoop)
            expect(noop.analyze(PhpParser("<?php enum_exists(123);", "en_bad.php").parse())).toBe(PhpStandaloneNoopResult.NotNoop)
            expect(noop.analyze(PhpParser("<?php substr('abc', ${'$'}dyn);", "leave.php").parse())).toBe(PhpStandaloneNoopResult.NotNoop)
        }
    }
}

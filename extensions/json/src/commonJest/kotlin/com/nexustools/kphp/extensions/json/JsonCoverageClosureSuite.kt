package com.nexustools.kphp.extensions.json

import com.nexustools.jitdynamo.ir.DynamoIrBuilder
import com.nexustools.jitdynamo.ir.DynamoModule
import com.nexustools.jitdynamo.ir.DynamoOpcode
import com.nexustools.jitdynamo.ir.DynamoParamDecl
import com.nexustools.jitdynamo.ir.DynamoType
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
import com.nexustools.kphp.runtime.PhpClassMeta
import com.nexustools.kphp.runtime.PhpEngine
import com.nexustools.kphp.runtime.PhpEnumMeta
import com.nexustools.kphp.runtime.PhpLiteralCell
import com.nexustools.kphp.runtime.PhpValue

@JestSuite
val jsonCoverageClosureSuite: JestSuiteNode = jestSuite("JsonCoverageClosureSuite") {
    describe("JsonCodec encoding flags, error paths, JsonException, UTF-8 repair, and RFC 8259 edge cases") {
        it("covers all JSON_ERROR_* codes, partial output, hex/pretty/preserve_zero_fraction flags, enums, and recursion") {
            val engine = PhpEngine(extensions = listOf(JsonExtension()))
            val ctx = engine.createContext()

            expect(ctx.callFunction("json_last_error").toPhpInt()).toBe(JsonCodec.JSON_ERROR_NONE.toLong())
            expect(ctx.callFunction("json_last_error_msg").toPhpString()).toBe("No error")

            // Error messages table
            for (code in 0..11) {
                expect(JsonCodec.errorMessageFor(code).isNotEmpty()).toBe(true)
            }

            // Encode flags: HEX_TAG, HEX_AMP, HEX_APOS, HEX_QUOT, PRETTY_PRINT, PRESERVE_ZERO_FRACTION, UNESCAPED_LINE_TERMINATORS
            val allEscapes = PhpValue.PhpArray.assocOf(
                "html" to PhpValue.PhpString.fromString("<a & 'b' \"c\">\b\u000C\n\r\t\u0001\u2028\uD83D\uDE00"),
                "zero" to PhpValue.PhpFloat(0.0),
                "whole" to PhpValue.PhpFloat(3.0),
                "emptyArr" to PhpValue.PhpArray(),
                "list" to PhpValue.PhpArray.listOf(PhpValue.PhpInt(1L), PhpValue.PhpInt(2L))
            )
            val hexPrettyFlags = JsonCodec.JSON_HEX_TAG or JsonCodec.JSON_HEX_AMP or
                JsonCodec.JSON_HEX_APOS or JsonCodec.JSON_HEX_QUOT or
                JsonCodec.JSON_PRETTY_PRINT or JsonCodec.JSON_PRESERVE_ZERO_FRACTION or
                JsonCodec.JSON_UNESCAPED_UNICODE or JsonCodec.JSON_UNESCAPED_LINE_TERMINATORS or
                JsonCodec.JSON_UNESCAPED_SLASHES
            val encodedRich = ctx.callFunction(
                "json_encode",
                listOf(PhpLiteralCell(allEscapes), PhpLiteralCell(PhpValue.PhpInt(hexPrettyFlags.toLong())))
            ).toPhpString()
            expect(encodedRich).toContain("\\u003C")
            expect(encodedRich).toContain("\\u0026")
            expect(encodedRich).toContain("\\u0027")
            expect(encodedRich).toContain("\\u0022")
            expect(encodedRich).toContain("0.0")
            expect(encodedRich).toContain("3.0")

            // Backed enum vs unit enum
            val backedEnumMeta = PhpEnumMeta("StatusEnum", backingType = "string")
            val unitEnumMeta = PhpEnumMeta("UnitEnum", backingType = null)
            expect(ctx.callFunction("json_encode", listOf(PhpLiteralCell(PhpValue.PhpEnumCase(backedEnumMeta, "OK", PhpValue.PhpString.fromString("ok"))))).toPhpString()).toBe("\"ok\"")
            expect(ctx.callFunction("json_encode", listOf(PhpLiteralCell(PhpValue.PhpEnumCase(unitEnumMeta, "NONE", null))))).toBe(PhpValue.PhpBool.FALSE)
            expect(ctx.callFunction("json_last_error").toPhpInt()).toBe(JsonCodec.JSON_ERROR_UNSUPPORTED_TYPE.toLong())

            // Unsupported resource + partial output on error + INF/NaN
            val resVal = PhpValue.PhpResource(1, "stream", null)
            val partial = ctx.callFunction(
                "json_encode",
                listOf(
                    PhpLiteralCell(PhpValue.PhpArray.listOf(resVal, PhpValue.PhpFloat(Double.NaN))),
                    PhpLiteralCell(PhpValue.PhpInt(JsonCodec.JSON_PARTIAL_OUTPUT_ON_ERROR.toLong()))
                )
            ).toPhpString()
            expect(partial).toBe("[null,0]")

            // Recursion in array and object
            val selfArr = PhpValue.PhpArray()
            selfArr[0L] = selfArr
            expect(ctx.callFunction("json_encode", listOf(PhpLiteralCell(selfArr)))).toBe(PhpValue.PhpBool.FALSE)
            expect(ctx.callFunction("json_last_error").toPhpInt()).toBe(JsonCodec.JSON_ERROR_RECURSION.toLong())

            val objCls = PhpClassMeta("PlainBox")
            val box = objCls.instantiate(ctx)
            box.writePropertyRaw("self", box)
            expect(ctx.callFunction("json_encode", listOf(PhpLiteralCell(box)))).toBe(PhpValue.PhpBool.FALSE)
            expect(ctx.callFunction("json_last_error").toPhpInt()).toBe(JsonCodec.JSON_ERROR_RECURSION.toLong())

            // Empty object & depth errors
            val emptyObj = objCls.instantiate(ctx)
            expect(ctx.callFunction("json_encode", listOf(PhpLiteralCell(emptyObj))).toPhpString()).toBe("{}")
            expect(ctx.callFunction("json_encode", listOf(PhpLiteralCell(PhpValue.PhpInt(1L)), PhpLiteralCell(PhpValue.PhpInt(0L)), PhpLiteralCell(PhpValue.PhpInt(0L))))).toBe(PhpValue.PhpBool.FALSE)
            expect(ctx.callFunction("json_last_error").toPhpInt()).toBe(JsonCodec.JSON_ERROR_DEPTH.toLong())

            // JSON_THROW_ON_ERROR on encode -> JsonException
            var caughtEncode: JsonException? = null
            try {
                ctx.callFunction(
                    "json_encode",
                    listOf(
                        PhpLiteralCell(PhpValue.PhpFloat(Double.POSITIVE_INFINITY)),
                        PhpLiteralCell(PhpValue.PhpInt(JsonCodec.JSON_THROW_ON_ERROR.toLong()))
                    )
                )
            } catch (e: JsonException) {
                caughtEncode = e
            }
            expect(caughtEncode).toBeNotNull()
            expect(caughtEncode!!.phpClassName).toBe("JsonException")
            expect(caughtEncode.phpCode).toBe(JsonCodec.JSON_ERROR_INF_OR_NAN.toLong())

            // Invalid UTF-8: fail, ignore, substitute
            val badUtf8 = PhpValue.PhpString.fromBytes(byteArrayOf('a'.code.toByte(), 0xFF.toByte(), 0xC2.toByte(), 'b'.code.toByte()))
            expect(ctx.callFunction("json_encode", listOf(PhpLiteralCell(badUtf8)))).toBe(PhpValue.PhpBool.FALSE)
            expect(ctx.callFunction("json_last_error").toPhpInt()).toBe(JsonCodec.JSON_ERROR_UTF8.toLong())
            expect(ctx.callFunction("json_encode", listOf(PhpLiteralCell(badUtf8), PhpLiteralCell(PhpValue.PhpInt(JsonCodec.JSON_INVALID_UTF8_IGNORE.toLong())))).toPhpString()).toBe("\"ab\"")
            expect(ctx.callFunction("json_encode", listOf(PhpLiteralCell(badUtf8), PhpLiteralCell(PhpValue.PhpInt(JsonCodec.JSON_INVALID_UTF8_SUBSTITUTE.toLong())))).toPhpString()).toContain("\\ufffd")

            // Decode errors: depth, state mismatch, ctrl char, UTF-16 surrogates, invalid property name, syntax
            expect(ctx.callFunction("json_decode", listOf(PhpLiteralCell(PhpValue.PhpString.fromString("[]")), PhpLiteralCell(PhpValue.PhpBool.TRUE), PhpLiteralCell(PhpValue.PhpInt(0L))))).toBe(PhpValue.PhpNull)
            expect(ctx.callFunction("json_last_error").toPhpInt()).toBe(JsonCodec.JSON_ERROR_DEPTH.toLong())

            val badInputs = listOf(
                "" to JsonCodec.JSON_ERROR_SYNTAX,
                "[1}" to JsonCodec.JSON_ERROR_STATE_MISMATCH,
                "{\"a\":1]" to JsonCodec.JSON_ERROR_STATE_MISMATCH,
                "1]" to JsonCodec.JSON_ERROR_STATE_MISMATCH,
                "\"a\nb\"" to JsonCodec.JSON_ERROR_CTRL_CHAR,
                "\"\\uD800\"" to JsonCodec.JSON_ERROR_UTF16,
                "\"\\uD800\\u0041\"" to JsonCodec.JSON_ERROR_UTF16,
                "\"\\uDC00\"" to JsonCodec.JSON_ERROR_UTF16,
                "\"\\x\"" to JsonCodec.JSON_ERROR_SYNTAX,
                "\"\\u12G4\"" to JsonCodec.JSON_ERROR_SYNTAX,
                "01" to JsonCodec.JSON_ERROR_SYNTAX,
                "1." to JsonCodec.JSON_ERROR_SYNTAX,
                "1e" to JsonCodec.JSON_ERROR_SYNTAX
            )
            for ((rawJson, expectedErr) in badInputs) {
                expect(ctx.callFunction("json_decode", listOf(PhpLiteralCell(PhpValue.PhpString.fromString(rawJson))))).toBe(PhpValue.PhpNull)
                expect(ctx.callFunction("json_last_error").toPhpInt()).toBe(expectedErr.toLong())
            }

            // Invalid property name (\0 or empty) when decoding as stdClass
            expect(ctx.callFunction("json_decode", listOf(PhpLiteralCell(PhpValue.PhpString.fromString("{\"\\u0000x\":1}"))))).toBe(PhpValue.PhpNull)
            expect(ctx.callFunction("json_last_error").toPhpInt()).toBe(JsonCodec.JSON_ERROR_INVALID_PROPERTY_NAME.toLong())

            // Valid UTF-16 surrogate pair + scientific notation + big integer
            val validDecoded = ctx.callFunction(
                "json_decode",
                listOf(PhpLiteralCell(PhpValue.PhpString.fromString("{\"e\":\"\\uD83D\\uDE00\",\"sci\":1.5e-2,\"big\":99999999999999999999}")), PhpLiteralCell(PhpValue.PhpBool.TRUE))
            ) as PhpValue.PhpArray
            expect(validDecoded["sci"]?.toPhpFloat()).toBe(0.015)

            // json_validate error branches including JSON_THROW_ON_ERROR and depth < 1
            expect(ctx.callFunction("json_validate", listOf(PhpLiteralCell(PhpValue.PhpString.fromString("[]")), PhpLiteralCell(PhpValue.PhpInt(0L))))).toBe(PhpValue.PhpBool.FALSE)
            expect(ctx.callFunction("json_validate", listOf(PhpLiteralCell(badUtf8)))).toBe(PhpValue.PhpBool.FALSE)
            var validateThrew = false
            try {
                ctx.callFunction(
                    "json_validate",
                    listOf(
                        PhpLiteralCell(PhpValue.PhpString.fromString("{bad")),
                        PhpLiteralCell(PhpValue.PhpInt(512L)),
                        PhpLiteralCell(PhpValue.PhpInt(JsonCodec.JSON_THROW_ON_ERROR.toLong()))
                    )
                )
            } catch (_: JsonException) {
                validateThrew = true
            }
            expect(validateThrew).toBe(true)

            // Planned entrypoints with array & serialized string plans
            val arrPlan = PhpValue.PhpArray.assocOf(
                "operation" to PhpValue.PhpString.fromString("json_decode"),
                "flags" to PhpValue.PhpInt(JsonCodec.JSON_OBJECT_AS_ARRAY.toLong()),
                "maxDepth" to PhpValue.PhpInt(64L),
                "associative" to PhpValue.PhpBool.TRUE
            )
            val strPlan = PhpValue.PhpString.fromString("JsonCodecPlan(operation=json_validate, flags=0, maxDepth=64, associative=false)")
            val decodedPlanned = ctx.callFunction("__kphp_json_decode_planned", listOf(PhpLiteralCell(arrPlan), PhpLiteralCell(PhpValue.PhpString.fromString("{\"k\":7}")))) as PhpValue.PhpArray
            expect(decodedPlanned["k"]?.toPhpInt()).toBe(7L)
            expect(ctx.callFunction("__kphp_json_validate_planned", listOf(PhpLiteralCell(strPlan), PhpLiteralCell(PhpValue.PhpString.fromString("[1,2]"))))).toBe(PhpValue.PhpBool.TRUE)
            expect(ctx.callFunction("__kphp_json_encode_planned", listOf(PhpLiteralCell(PhpValue.PhpNull), PhpLiteralCell(PhpValue.PhpInt(9L)))).toPhpString()).toBe("9")

            ctx.close()
            engine.close()
        }
    }

    describe("JsonExtension standalone ABI, AST optimizers, and JsonIrOptimizationPass edges") {
        it("exercises standalone registration, AST opt edge cases, and IR pass plan hoisting & folding") {
            val reg = KphpInMemoryExtensionRegistrar()
            JsonExtension().register(reg)
            expect(reg.invokeFunction("json_encode", listOf(KphpAbiValue.Str("hi"))).asString()).toBe("\"hi\"")
            reg.shutdown()

            val optReg = KphpDefaultOptimizationRegistrar()
            JsonExtension().registerOptimizations(optReg)
            val astCtx = PhpOptimizationContext(PhpEngineCompileConfig.default())

            val encAst = optReg.astOptFuns["json_encode"]!!
            expect(encAst.optimize(astCtx, listOf(PhpCompileTimeValue.ArrayVal(mapOf(PhpCompileTimeValue.StrKey("a") to PhpCompileTimeValue.IntVal(1L))))) is PhpOptResult.Value).toBe(true)
            expect(encAst.optimize(astCtx, listOf(PhpCompileTimeValue.IntVal(1L), PhpCompileTimeValue.StrVal("bad")))).toBe(PhpOptResult.Leave)

            val decAst = optReg.astOptFuns["json_decode"]!!
            expect(decAst.optimize(astCtx, listOf(PhpCompileTimeValue.StrVal("[1,2]"), PhpCompileTimeValue.BoolVal(true))) is PhpOptResult.Value).toBe(true)
            expect(decAst.optimize(astCtx, listOf(PhpCompileTimeValue.StrVal("{\"a\":1}"), PhpCompileTimeValue.BoolVal(false)))).toBe(PhpOptResult.Leave)

            val valAst = optReg.astOptFuns["json_validate"]!!
            expect(valAst.optimize(astCtx, listOf(PhpCompileTimeValue.StrVal("[1]"), PhpCompileTimeValue.IntVal(8L), PhpCompileTimeValue.IntVal(0L))) is PhpOptResult.Value).toBe(true)

            // IR pass with dynamic args and scalar fold cases (null/bool/float/str/int)
            val b = DynamoIrBuilder("json_ir_cov", params = listOf(DynamoParamDecl("dyn", DynamoType.Dynamic)), returnType = DynamoType.Dynamic)
            b.createBlock("entry")
            val pDyn = b.allocReg(DynamoType.Dynamic)
            b.loadParam(pDyn, 0)
            val sBool = b.allocReg(DynamoType.Str); b.constStr(sBool, "true")
            val sFloat = b.allocReg(DynamoType.Str); b.constStr(sFloat, "2.5")
            val sStr = b.allocReg(DynamoType.Str); b.constStr(sStr, "\"ok\"")
            val sNull = b.allocReg(DynamoType.Str); b.constStr(sNull, "null")
            val iFlags = b.allocReg(DynamoType.I64); b.constI64(iFlags, 0L)
            val iDepth = b.allocReg(DynamoType.I64); b.constI64(iDepth, 16L)
            val bTrue = b.allocReg(DynamoType.Bool); b.constBool(bTrue, true)

            val d1 = b.allocReg(DynamoType.Dynamic); b.callDirect(d1, "json_decode", intArrayOf(sBool))
            val d2 = b.allocReg(DynamoType.Dynamic); b.callDirect(d2, "json_decode", intArrayOf(sFloat))
            val d3 = b.allocReg(DynamoType.Dynamic); b.callDirect(d3, "json_decode", intArrayOf(sStr))
            val d4 = b.allocReg(DynamoType.Dynamic); b.callDirect(d4, "json_decode", intArrayOf(sNull))
            val p1 = b.allocReg(DynamoType.Dynamic); b.callDirect(p1, "json_encode", intArrayOf(pDyn, iFlags, iDepth))
            val p2 = b.allocReg(DynamoType.Dynamic); b.callDirect(p2, "json_decode", intArrayOf(pDyn, bTrue, iDepth, iFlags))
            val p3 = b.allocReg(DynamoType.Dynamic); b.callDirect(p3, "json_validate", intArrayOf(pDyn, iDepth, iFlags))
            val out = b.allocReg(DynamoType.Dynamic)
            b.newArray(out, intArrayOf(d1, d2, d3, d4, p1, p2, p3))
            b.ret(out)

            val mod = DynamoModule("json_cov_mod", functions = listOf(b.build()), exports = listOf("json_ir_cov"))
            val optimized = DynamoOptimizationPipeline(
                level = DynamoOptimizationLevel.O3,
                intrinsicRegistry = optReg.buildIntrinsicRegistry(),
                customPasses = optReg.irPasses
            ).optimizeModule(mod)
            val fn = optimized.functions.first()
            val callees = fn.blocks.flatMap { it.instructions }
                .filter { it.opcode == DynamoOpcode.CALL_DIRECT }
                .mapNotNull { fn.constantPool.symbols.getOrNull(it.symbolIndex) }
            expect(callees.contains("__kphp_json_encode_planned")).toBe(true)
            expect(callees.contains("__kphp_json_decode_planned")).toBe(true)
            expect(callees.contains("__kphp_json_validate_planned")).toBe(true)
        }
    }
}

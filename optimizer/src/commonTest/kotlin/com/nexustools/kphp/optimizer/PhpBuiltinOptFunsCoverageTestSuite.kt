package com.nexustools.kphp.optimizer

import com.nexustools.knode.jest.dsl.JestSuite
import com.nexustools.knode.jest.dsl.JestSuiteNode
import com.nexustools.knode.jest.dsl.expect
import com.nexustools.knode.jest.dsl.jestSuite
import com.nexustools.kphp.optimizer.PhpCompileTimeValue.*

@JestSuite
val phpBuiltinOptFunsCoverageTestSuite: JestSuiteNode = jestSuite("PhpBuiltinOptFunsCoverageTestSuite") {
    describe("PhpBuiltinOptFuns edge branches, Leave paths, and formatting options") {
        val optFuns = PhpBuiltinOptFuns.defaultOptFuns()
        val ctx = PhpOptimizationContext(
            config = PhpEngineCompileConfig.default()
                .withExtensions("json")
                .withConstant("MY_CONST", IntVal(1))
        )

        it("covers Leave fallback paths and optional-flag variants across introspection, string, math, and path functions") {
            expect(optFuns["defined"]!!.optimize(ctx, emptyList())).toBe(PhpOptResult.Leave)
            expect(optFuns["defined"]!!.optimize(ctx, listOf(StrVal("MY_CONST")))).toEqual(PhpOptResult.Value(BoolVal(true)))
            expect(optFuns["extension_loaded"]!!.optimize(ctx, listOf(StrVal("json")))).toEqual(PhpOptResult.Value(BoolVal(true)))
            expect(optFuns["extension_loaded"]!!.optimize(ctx, listOf(StrVal("missing_ext")))).toEqual(PhpOptResult.Value(BoolVal(false)))
            expect(optFuns["phpversion"]!!.optimize(ctx, listOf(StrVal("json")))).toBe(PhpOptResult.Leave)
            expect(optFuns["phpversion"]!!.optimize(ctx, listOf(NullVal))).toEqual(PhpOptResult.Value(StrVal(ctx.config.phpVersion)))

            expect(optFuns["version_compare"]!!.optimize(ctx, listOf(StrVal("8.5.0"), StrVal("8.4.0")))).toEqual(PhpOptResult.Value(IntVal(1L)))
            expect(optFuns["version_compare"]!!.optimize(ctx, listOf(StrVal("8.4.0"), StrVal("8.5.0"), StrVal("<")))).toEqual(PhpOptResult.Value(BoolVal(true)))
            expect(optFuns["version_compare"]!!.optimize(ctx, listOf(StrVal("8.4.0"), StrVal("8.4.0"), StrVal("==")))).toEqual(PhpOptResult.Value(BoolVal(true)))
            expect(optFuns["version_compare"]!!.optimize(ctx, listOf(StrVal("8.4.0"), StrVal("8.4.0"), StrVal("invalid_op")))).toBe(PhpOptResult.Leave)

            expect(optFuns["ucfirst"]!!.optimize(ctx, listOf(StrVal("")))).toEqual(PhpOptResult.Value(StrVal("")))
            expect(optFuns["lcfirst"]!!.optimize(ctx, listOf(StrVal("")))).toEqual(PhpOptResult.Value(StrVal("")))
            expect(optFuns["ucfirst"]!!.optimize(ctx, listOf(StrVal("1abc")))).toEqual(PhpOptResult.Value(StrVal("1abc")))
            expect(optFuns["lcfirst"]!!.optimize(ctx, listOf(StrVal("1abc")))).toEqual(PhpOptResult.Value(StrVal("1abc")))

            expect(optFuns["str_pad"]!!.optimize(ctx, listOf(StrVal("x"), IntVal(4), StrVal("0"), IntVal(1)))).toEqual(PhpOptResult.Value(StrVal("x000")))
            expect(optFuns["str_pad"]!!.optimize(ctx, listOf(StrVal("x"), IntVal(4), StrVal("0"), IntVal(2)))).toEqual(PhpOptResult.Value(StrVal("0x00")))

            expect(optFuns["round"]!!.optimize(ctx, listOf(FloatVal(2.5), IntVal(0), IntVal(1)))).toEqual(PhpOptResult.Value(FloatVal(3.0)))
            expect(optFuns["round"]!!.optimize(ctx, listOf(FloatVal(2.5), IntVal(0), IntVal(2)))).toEqual(PhpOptResult.Value(FloatVal(2.0)))
            expect(optFuns["round"]!!.optimize(ctx, listOf(FloatVal(2.5), IntVal(0), IntVal(3)))).toEqual(PhpOptResult.Value(FloatVal(2.0)))
            expect(optFuns["round"]!!.optimize(ctx, listOf(FloatVal(2.5), IntVal(0), IntVal(4)))).toEqual(PhpOptResult.Value(FloatVal(3.0)))

            expect(optFuns["dirname"]!!.optimize(ctx, listOf(StrVal("/a/b/c.php"), IntVal(2)))).toEqual(PhpOptResult.Value(StrVal("/a")))
            expect(optFuns["basename"]!!.optimize(ctx, listOf(StrVal("/a/b/c.php"), StrVal(".php")))).toEqual(PhpOptResult.Value(StrVal("c")))
            expect(optFuns["pathinfo"]!!.optimize(ctx, listOf(StrVal("/a/b/c.php"), IntVal(1)))).toEqual(PhpOptResult.Value(StrVal("/a/b")))
            expect(optFuns["pathinfo"]!!.optimize(ctx, listOf(StrVal("/a/b/c.php"), IntVal(2)))).toEqual(PhpOptResult.Value(StrVal("c.php")))
            expect(optFuns["pathinfo"]!!.optimize(ctx, listOf(StrVal("/a/b/c.php"), IntVal(8)))).toEqual(PhpOptResult.Value(StrVal("c")))

            expect(optFuns["is_string"]!!.optimize(ctx, listOf(StrVal("a")))).toEqual(PhpOptResult.Value(BoolVal(true)))
            expect(optFuns["is_bool"]!!.optimize(ctx, listOf(BoolVal(false)))).toEqual(PhpOptResult.Value(BoolVal(true)))
            expect(optFuns["is_null"]!!.optimize(ctx, listOf(NullVal))).toEqual(PhpOptResult.Value(BoolVal(true)))
            expect(optFuns["is_numeric"]!!.optimize(ctx, listOf(StrVal("42.5")))).toEqual(PhpOptResult.Value(BoolVal(true)))
            expect(optFuns["is_array"]!!.optimize(ctx, listOf(ArrayVal(emptyMap())))).toEqual(PhpOptResult.Value(BoolVal(true)))
            expect(optFuns["is_scalar"]!!.optimize(ctx, listOf(ArrayVal(emptyMap())))).toEqual(PhpOptResult.Value(BoolVal(false)))
            expect(optFuns["floatval"]!!.optimize(ctx, listOf(StrVal("3.25")))).toEqual(PhpOptResult.Value(FloatVal(3.25)))
            expect(optFuns["boolval"]!!.optimize(ctx, listOf(StrVal("0")))).toEqual(PhpOptResult.Value(BoolVal(false)))
            expect(optFuns["strval"]!!.optimize(ctx, listOf(IntVal(77)))).toEqual(PhpOptResult.Value(StrVal("77")))
            expect(optFuns["in_array"]!!.optimize(ctx, listOf(StrVal("1"), ArrayVal(mapOf(IntKey(0) to IntVal(1))), BoolVal(true)))).toEqual(PhpOptResult.Value(BoolVal(false)))
        }
    }
}

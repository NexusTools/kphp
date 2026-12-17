package com.nexustools.kphp.runtime

import com.nexustools.knode.jest.dsl.JestSuite
import com.nexustools.knode.jest.dsl.JestSuiteNode
import com.nexustools.knode.jest.dsl.expect
import com.nexustools.knode.jest.dsl.jestSuite
import com.nexustools.kphp.optimizer.PhpCompileTimeValue
import com.nexustools.kphp.optimizer.PhpOptResult
import com.nexustools.kphp.optimizer.PhpOptimizationContext
import com.nexustools.kphp.runtime.stdlib.ArraysStdlib
import com.nexustools.kphp.runtime.stdlib.StringsStdlib
import com.nexustools.kphp.runtime.stdlib.VariablesStdlib

@JestSuite
val runtimeStdlibStringsArraysVarsSuite: JestSuiteNode = jestSuite("RuntimeStdlibStringsArraysVarsSuite") {
    describe("StringsStdlib full function & edge-case coverage") {
        it("covers strlen, substr, substr_count, substr_compare, substr_replace, and search functions") {
            val ctx = PhpEngine().createContext()
            expect(ctx.callFunction("strlen", listOf(PhpLiteralCell(PhpValue.PhpString.fromString("hello")))).toPhpInt()).toBe(5L)
            expect(ctx.callFunction("substr", listOf(PhpLiteralCell(PhpValue.PhpString.fromString("abcdef")), PhpLiteralCell(PhpValue.PhpInt.of(1)), PhpLiteralCell(PhpValue.PhpInt.of(-1)))).toPhpString()).toBe("bcde")
            expect(ctx.callFunction("substr", listOf(PhpLiteralCell(PhpValue.PhpString.fromString("abc")), PhpLiteralCell(PhpValue.PhpInt.of(10)))).toPhpString()).toBe("")

            expect(ctx.callFunction("substr_count", listOf(PhpLiteralCell(PhpValue.PhpString.fromString("abababa")), PhpLiteralCell(PhpValue.PhpString.fromString("aba")), PhpLiteralCell(PhpValue.PhpInt.of(1)), PhpLiteralCell(PhpValue.PhpInt.of(5)))).toPhpInt()).toBe(1L)
            val emptyNeedleErr = try {
                ctx.callFunction("substr_count", listOf(PhpLiteralCell(PhpValue.PhpString.fromString("a")), PhpLiteralCell(PhpValue.PhpString.EMPTY)))
                false
            } catch (_: PhpValueError) { true }
            expect(emptyNeedleErr).toBe(true)

            expect(ctx.callFunction("substr_compare", listOf(PhpLiteralCell(PhpValue.PhpString.fromString("abcde")), PhpLiteralCell(PhpValue.PhpString.fromString("BC")), PhpLiteralCell(PhpValue.PhpInt.of(1)), PhpLiteralCell(PhpValue.PhpInt.of(2)), PhpLiteralCell(PhpValue.PhpBool.TRUE))).toPhpInt()).toBe(0L)
            val badCmpOffset = try {
                ctx.callFunction("substr_compare", listOf(PhpLiteralCell(PhpValue.PhpString.fromString("ab")), PhpLiteralCell(PhpValue.PhpString.fromString("a")), PhpLiteralCell(PhpValue.PhpInt.of(99))))
                false
            } catch (_: PhpValueError) { true }
            expect(badCmpOffset).toBe(true)

            expect(ctx.callFunction("substr_replace", listOf(PhpLiteralCell(PhpValue.PhpString.fromString("hello world")), PhpLiteralCell(PhpValue.PhpString.fromString("kphp")), PhpLiteralCell(PhpValue.PhpInt.of(6)))).toPhpString()).toBe("hello kphp")
            val srArr = ctx.callFunction("substr_replace", listOf(
                PhpLiteralCell(PhpValue.PhpArray.listOf(PhpValue.PhpString.fromString("foo"), PhpValue.PhpString.fromString("bar"))),
                PhpLiteralCell(PhpValue.PhpArray.listOf(PhpValue.PhpString.fromString("X"))),
                PhpLiteralCell(PhpValue.PhpInt.of(1)),
                PhpLiteralCell(PhpValue.PhpInt.of(1))
            )) as PhpValue.PhpArray
            expect(srArr[0]?.toPhpString()).toBe("fXo")
            expect(srArr[1]?.toPhpString()).toBe("br")

            expect(ctx.callFunction("strpos", listOf(PhpLiteralCell(PhpValue.PhpString.fromString("abcabc")), PhpLiteralCell(PhpValue.PhpString.fromString("b")), PhpLiteralCell(PhpValue.PhpInt.of(2)))).toPhpInt()).toBe(4L)
            expect(ctx.callFunction("stripos", listOf(PhpLiteralCell(PhpValue.PhpString.fromString("AbCaBc")), PhpLiteralCell(PhpValue.PhpString.fromString("B")), PhpLiteralCell(PhpValue.PhpInt.of(-4)))).toPhpInt()).toBe(4L)
            expect(ctx.callFunction("strrpos", listOf(PhpLiteralCell(PhpValue.PhpString.fromString("abcabc")), PhpLiteralCell(PhpValue.PhpString.fromString("b")), PhpLiteralCell(PhpValue.PhpInt.of(2)))).toPhpInt()).toBe(4L)
            expect(ctx.callFunction("strripos", listOf(PhpLiteralCell(PhpValue.PhpString.fromString("AbCaBc")), PhpLiteralCell(PhpValue.PhpString.fromString("B")), PhpLiteralCell(PhpValue.PhpInt.of(-3)))).toPhpInt()).toBe(1L)
            expect(ctx.callFunction("strstr", listOf(PhpLiteralCell(PhpValue.PhpString.fromString("a@b.c")), PhpLiteralCell(PhpValue.PhpString.fromString("@")), PhpLiteralCell(PhpValue.PhpBool.TRUE))).toPhpString()).toBe("a")
            expect(ctx.callFunction("strchr", listOf(PhpLiteralCell(PhpValue.PhpString.fromString("a@b.c")), PhpLiteralCell(PhpValue.PhpString.fromString("@")))).toPhpString()).toBe("@b.c")
            expect(ctx.callFunction("stristr", listOf(PhpLiteralCell(PhpValue.PhpString.fromString("HelloWorld")), PhpLiteralCell(PhpValue.PhpString.fromString("world")))).toPhpString()).toBe("World")
            expect(ctx.callFunction("strrchr", listOf(PhpLiteralCell(PhpValue.PhpString.fromString("a/b/c")), PhpLiteralCell(PhpValue.PhpInt.of('/'.code.toLong())))).toPhpString()).toBe("/c")
            expect(ctx.callFunction("strrchr", listOf(PhpLiteralCell(PhpValue.PhpString.fromString("abc")), PhpLiteralCell(PhpValue.PhpString.EMPTY))).isTruthy()).toBe(false)

            val countCell = PhpVariableCell()
            val repArr = ctx.callFunction("str_replace", listOf(
                PhpLiteralCell(PhpValue.PhpArray.listOf(PhpValue.PhpString.fromString("a"), PhpValue.PhpString.fromString("b"))),
                PhpLiteralCell(PhpValue.PhpArray.listOf(PhpValue.PhpString.fromString("A"))),
                PhpLiteralCell(PhpValue.PhpArray.listOf(PhpValue.PhpString.fromString("ab"), PhpValue.PhpString.fromString("ba"))),
                countCell
            )) as PhpValue.PhpArray
            expect(repArr[0]?.toPhpString()).toBe("A")
            expect(countCell.get().toPhpInt()).toBe(4L)
            expect(ctx.callFunction("str_ireplace", listOf(PhpLiteralCell(PhpValue.PhpString.fromString("FOO")), PhpLiteralCell(PhpValue.PhpString.fromString("bar")), PhpLiteralCell(PhpValue.PhpString.fromString("foo FOO")))).toPhpString()).toBe("bar bar")
            expect(ctx.callFunction("strtr", listOf(PhpLiteralCell(PhpValue.PhpString.fromString("hello world")), PhpLiteralCell(PhpValue.PhpArray.assocOf("hello" to PhpValue.PhpString.fromString("hi"), "world" to PhpValue.PhpString.fromString("kphp"))))).toPhpString()).toBe("hi kphp")
            expect(ctx.callFunction("strtr", listOf(PhpLiteralCell(PhpValue.PhpString.fromString("abc")), PhpLiteralCell(PhpValue.PhpString.fromString("ac")), PhpLiteralCell(PhpValue.PhpString.fromString("AC")))).toPhpString()).toBe("AbC")
            expect(ctx.callFunction("str_starts_with", listOf(PhpLiteralCell(PhpValue.PhpString.fromString("kphp")), PhpLiteralCell(PhpValue.PhpString.fromString("kp")))).isTruthy()).toBe(true)
            expect(ctx.callFunction("str_ends_with", listOf(PhpLiteralCell(PhpValue.PhpString.fromString("kphp")), PhpLiteralCell(PhpValue.PhpString.fromString("hp")))).isTruthy()).toBe(true)
            expect(ctx.callFunction("str_contains", listOf(PhpLiteralCell(PhpValue.PhpString.fromString("kphp")), PhpLiteralCell(PhpValue.PhpString.fromString("ph")))).isTruthy()).toBe(true)
        }

        it("covers sprintf/printf/vsprintf/vprintf, pack/unpack, strip_tags HTML state machine, and encoding/trimming") {
            val ctx = PhpEngine().createContext()
            val formatted = ctx.callFunction("sprintf", listOf(
                PhpLiteralCell(PhpValue.PhpString.fromString("%+d %u %e %E %g %G %X %o %b %c %% %'*5s %-5s %.3s")),
                PhpLiteralCell(PhpValue.PhpInt.of(7)),
                PhpLiteralCell(PhpValue.PhpInt.of(42)),
                PhpLiteralCell(PhpValue.PhpFloat(1234.5)),
                PhpLiteralCell(PhpValue.PhpFloat(-0.00001)),
                PhpLiteralCell(PhpValue.PhpFloat(123.45)),
                PhpLiteralCell(PhpValue.PhpFloat(1000000.0)),
                PhpLiteralCell(PhpValue.PhpInt.of(255)),
                PhpLiteralCell(PhpValue.PhpInt.of(64)),
                PhpLiteralCell(PhpValue.PhpInt.of(5)),
                PhpLiteralCell(PhpValue.PhpInt.of(65)),
                PhpLiteralCell(PhpValue.PhpString.fromString("x")),
                PhpLiteralCell(PhpValue.PhpString.fromString("y")),
                PhpLiteralCell(PhpValue.PhpString.fromString("abcdef"))
            )).toPhpString()
            expect(formatted.contains("+7 42")).toBe(true)
            expect(formatted.contains("FF 100 101 A % ****x y     abc")).toBe(true)

            expect(ctx.callFunction("printf", listOf(PhpLiteralCell(PhpValue.PhpString.fromString("%*.*f")), PhpLiteralCell(PhpValue.PhpInt.of(6)), PhpLiteralCell(PhpValue.PhpInt.of(1)), PhpLiteralCell(PhpValue.PhpFloat(3.2)))).toPhpInt()).toBe(6L)
            expect(ctx.callFunction("vsprintf", listOf(PhpLiteralCell(PhpValue.PhpString.fromString("%s-%d")), PhpLiteralCell(PhpValue.PhpArray.listOf(PhpValue.PhpString.fromString("v"), PhpValue.PhpInt.of(9))))).toPhpString()).toBe("v-9")
            expect(ctx.callFunction("vprintf", listOf(PhpLiteralCell(PhpValue.PhpString.fromString("%s")), PhpLiteralCell(PhpValue.PhpArray.listOf(PhpValue.PhpString.fromString("!"))))).toPhpInt()).toBe(1L)

            // pack / unpack comprehensive format codes
            val packed = ctx.callFunction("pack", listOf(
                PhpLiteralCell(PhpValue.PhpString.fromString("a4A4Z*h4H4cCsSvViIlLqQPJfgdeE")),
                PhpLiteralCell(PhpValue.PhpString.fromString("ab")),
                PhpLiteralCell(PhpValue.PhpString.fromString("cd")),
                PhpLiteralCell(PhpValue.PhpString.fromString("ef")),
                PhpLiteralCell(PhpValue.PhpString.fromString("12ab")),
                PhpLiteralCell(PhpValue.PhpString.fromString("cd34")),
                PhpLiteralCell(PhpValue.PhpInt.of(-5)),
                PhpLiteralCell(PhpValue.PhpInt.of(250)),
                PhpLiteralCell(PhpValue.PhpInt.of(-100)),
                PhpLiteralCell(PhpValue.PhpInt.of(500)),
                PhpLiteralCell(PhpValue.PhpInt.of(600)),
                PhpLiteralCell(PhpValue.PhpInt.of(700)),
                PhpLiteralCell(PhpValue.PhpInt.of(-1000)),
                PhpLiteralCell(PhpValue.PhpInt.of(2000)),
                PhpLiteralCell(PhpValue.PhpInt.of(-3000)),
                PhpLiteralCell(PhpValue.PhpInt.of(4000)),
                PhpLiteralCell(PhpValue.PhpInt.of(5000)),
                PhpLiteralCell(PhpValue.PhpInt.of(6000)),
                PhpLiteralCell(PhpValue.PhpInt.of(7000)),
                PhpLiteralCell(PhpValue.PhpInt.of(8000)),
                PhpLiteralCell(PhpValue.PhpFloat(1.5)),
                PhpLiteralCell(PhpValue.PhpFloat(2.5)),
                PhpLiteralCell(PhpValue.PhpFloat(3.5)),
                PhpLiteralCell(PhpValue.PhpFloat(4.5)),
                PhpLiteralCell(PhpValue.PhpFloat(5.5))
            )) as PhpValue.PhpString
            val unpacked = ctx.callFunction("unpack", listOf(
                PhpLiteralCell(PhpValue.PhpString.fromString("a4a/A4b/Z3c/h4h1/H4h2/cc1/Cc2/ss1/SS1/vv1/VV1/ii1/II1/ll1/LL1/qq1/QQ1/PP1/JJ1/ff1/gg1/dd1/ee1/EE1")),
                PhpLiteralCell(packed)
            )) as PhpValue.PhpArray
            expect(unpacked["b"]?.toPhpString()).toBe("cd")
            expect(unpacked["c"]?.toPhpString()).toBe("ef")
            expect(unpacked["h1"]?.toPhpString()).toBe("12ab")
            expect(unpacked["h2"]?.toPhpString()).toBe("cd34")
            expect(unpacked["c1"]?.toPhpInt()).toBe(-5L)
            expect(unpacked["c2"]?.toPhpInt()).toBe(250L)
            expect(unpacked["s1"]?.toPhpInt()).toBe(-100L)
            expect(unpacked["S1"]?.toPhpInt()).toBe(500L)
            expect(unpacked["v1"]?.toPhpInt()).toBe(600L)
            expect(unpacked["V1"]?.toPhpInt()).toBe(700L)
            expect(unpacked["i1"]?.toPhpInt()).toBe(-1000L)
            expect(unpacked["I1"]?.toPhpInt()).toBe(2000L)
            expect(unpacked["l1"]?.toPhpInt()).toBe(-3000L)
            expect(unpacked["L1"]?.toPhpInt()).toBe(4000L)
            expect(unpacked["q1"]?.toPhpInt()).toBe(5000L)
            expect(unpacked["Q1"]?.toPhpInt()).toBe(6000L)
            expect(unpacked["P1"]?.toPhpInt()).toBe(7000L)
            expect(unpacked["J1"]?.toPhpInt()).toBe(8000L)
            val padAt = ctx.callFunction("pack", listOf(PhpLiteralCell(PhpValue.PhpString.fromString("x2X1@4C")), PhpLiteralCell(PhpValue.PhpInt.of(65)))) as PhpValue.PhpString
            expect(padAt.asBytes().size).toBe(5)
            expect(padAt.asBytes()[4].toInt()).toBe(65)
            expect(ctx.callFunction("unpack", listOf(PhpLiteralCell(PhpValue.PhpString.fromString("N")), PhpLiteralCell(PhpValue.PhpString.fromString("x")))).isTruthy()).toBe(false)

            // strip_tags HTML state-machine edge cases
            val html = "<!-- comment -->a<?php echo '?>'; ?>b<!DOCTYPE html \"x>y\">c<b title='a>b'>bold</b><1bad><i>it</i><br/><div"
            expect(ctx.callFunction("strip_tags", listOf(PhpLiteralCell(PhpValue.PhpString.fromString(html)), PhpLiteralCell(PhpValue.PhpString.fromString("<b><br>")))).toPhpString())
                .toBe("abc<b title='a>b'>bold</b><1bad>it<br/>")
            expect(ctx.callFunction("strip_tags", listOf(PhpLiteralCell(PhpValue.PhpString.fromString("<p>hi</p><em>no</em>")), PhpLiteralCell(PhpValue.PhpArray.listOf(PhpValue.PhpString.fromString("p"))))).toPhpString())
                .toBe("<p>hi</p>no")
            expect(ctx.callFunction("strip_tags", listOf(PhpLiteralCell(PhpValue.PhpString.fromString("a<")))).toPhpString()).toBe("a<")

            // explode/implode/join/trim/case/cmp/slashes/htmlspecialchars/strtok/nl2br/repeat/pad/split/wordwrap/chr/ord/hex/base64/spn
            expect((ctx.callFunction("explode", listOf(PhpLiteralCell(PhpValue.PhpString.fromString(",")), PhpLiteralCell(PhpValue.PhpString.fromString("a,b,c,d")), PhpLiteralCell(PhpValue.PhpInt.of(2)))) as PhpValue.PhpArray).size).toBe(2)
            expect((ctx.callFunction("explode", listOf(PhpLiteralCell(PhpValue.PhpString.fromString(",")), PhpLiteralCell(PhpValue.PhpString.fromString("a,b,c")), PhpLiteralCell(PhpValue.PhpInt.of(-1)))) as PhpValue.PhpArray).size).toBe(2)
            expect((ctx.callFunction("explode", listOf(PhpLiteralCell(PhpValue.PhpString.fromString(",")), PhpLiteralCell(PhpValue.PhpString.fromString("a,b")), PhpLiteralCell(PhpValue.PhpInt.of(0)))) as PhpValue.PhpArray).size).toBe(1)
            expect(ctx.callFunction("join", listOf(PhpLiteralCell(PhpValue.PhpString.fromString("-")), PhpLiteralCell(PhpValue.PhpArray.listOf(PhpValue.PhpString.fromString("a"), PhpValue.PhpString.fromString("b"))))).toPhpString()).toBe("a-b")
            expect(ctx.callFunction("trim", listOf(PhpLiteralCell(PhpValue.PhpString.fromString("..hi..")), PhpLiteralCell(PhpValue.PhpString.fromString(".")))).toPhpString()).toBe("hi")
            expect(ctx.callFunction("ltrim", listOf(PhpLiteralCell(PhpValue.PhpString.fromString("  hi")), PhpLiteralCell(PhpValue.PhpNull))).toPhpString()).toBe("hi")
            expect(ctx.callFunction("rtrim", listOf(PhpLiteralCell(PhpValue.PhpString.fromString("hi  ")), PhpLiteralCell(PhpValue.PhpNull))).toPhpString()).toBe("hi")
            expect(ctx.callFunction("chop", listOf(PhpLiteralCell(PhpValue.PhpString.fromString("hi!!")), PhpLiteralCell(PhpValue.PhpString.fromString("!")))).toPhpString()).toBe("hi")
            expect(ctx.callFunction("strtolower", listOf(PhpLiteralCell(PhpValue.PhpString.fromString("ABC")))).toPhpString()).toBe("abc")
            expect(ctx.callFunction("strtoupper", listOf(PhpLiteralCell(PhpValue.PhpString.fromString("abc")))).toPhpString()).toBe("ABC")
            expect(ctx.callFunction("ucfirst", listOf(PhpLiteralCell(PhpValue.PhpString.fromString("abc")))).toPhpString()).toBe("Abc")
            expect(ctx.callFunction("lcfirst", listOf(PhpLiteralCell(PhpValue.PhpString.fromString("ABC")))).toPhpString()).toBe("aBC")
            expect(ctx.callFunction("ucwords", listOf(PhpLiteralCell(PhpValue.PhpString.fromString("hello|world")), PhpLiteralCell(PhpValue.PhpString.fromString("|")))).toPhpString()).toBe("Hello|World")

            expect(ctx.callFunction("strcmp", listOf(PhpLiteralCell(PhpValue.PhpString.fromString("a")), PhpLiteralCell(PhpValue.PhpString.fromString("b")))).toPhpInt() < 0).toBe(true)
            expect(ctx.callFunction("strncmp", listOf(PhpLiteralCell(PhpValue.PhpString.fromString("abc")), PhpLiteralCell(PhpValue.PhpString.fromString("abd")), PhpLiteralCell(PhpValue.PhpInt.of(2)))).toPhpInt()).toBe(0L)
            expect(ctx.callFunction("strcasecmp", listOf(PhpLiteralCell(PhpValue.PhpString.fromString("Abc")), PhpLiteralCell(PhpValue.PhpString.fromString("aBC")))).toPhpInt()).toBe(0L)
            expect(ctx.callFunction("strncasecmp", listOf(PhpLiteralCell(PhpValue.PhpString.fromString("Abc")), PhpLiteralCell(PhpValue.PhpString.fromString("aBd")), PhpLiteralCell(PhpValue.PhpInt.of(2)))).toPhpInt()).toBe(0L)
            expect(ctx.callFunction("strnatcmp", listOf(PhpLiteralCell(PhpValue.PhpString.fromString("img2")), PhpLiteralCell(PhpValue.PhpString.fromString("img10")))).toPhpInt() < 0).toBe(true)
            expect(ctx.callFunction("strnatcasecmp", listOf(PhpLiteralCell(PhpValue.PhpString.fromString("IMG02")), PhpLiteralCell(PhpValue.PhpString.fromString("img2")))).toPhpInt() > 0).toBe(true)

            val slashed = ctx.callFunction("addslashes", listOf(PhpLiteralCell(PhpValue.PhpString.fromString("a'b\"c\\d\u0000")))).toPhpString()
            expect(ctx.callFunction("stripslashes", listOf(PhpLiteralCell(PhpValue.PhpString.fromString(slashed)))).toPhpString()).toBe("a'b\"c\\d\u0000")
            val cslashed = ctx.callFunction("addcslashes", listOf(PhpLiteralCell(PhpValue.PhpString.fromString("a\n\r\t\b\u0007\u000C\u000B\u0001")), PhpLiteralCell(PhpValue.PhpString.fromString("\u0000..\u001F")))).toPhpString()
            expect(ctx.callFunction("stripcslashes", listOf(PhpLiteralCell(PhpValue.PhpString.fromString("$cslashed\\x41")))).toPhpString()).toBe("a\n\r\t\b\u0007\u000C\u000B\u0001A")

            val esc = ctx.callFunction("htmlentities", listOf(PhpLiteralCell(PhpValue.PhpString.fromString("<b>'a' &amp; \"b\"</b>")), PhpLiteralCell(PhpValue.PhpInt.of(StringsStdlib.ENT_QUOTES.toLong())), PhpLiteralCell(PhpValue.PhpString.fromString("UTF-8")), PhpLiteralCell(PhpValue.PhpBool.FALSE))).toPhpString()
            expect(esc).toBe("&lt;b&gt;&#039;a&#039; &amp; &quot;b&quot;&lt;/b&gt;")
            expect(ctx.callFunction("html_entity_decode", listOf(PhpLiteralCell(PhpValue.PhpString.fromString(esc)), PhpLiteralCell(PhpValue.PhpInt.of(StringsStdlib.ENT_QUOTES.toLong())))).toPhpString()).toBe("<b>'a' & \"b\"</b>")
            expect(ctx.callFunction("htmlspecialchars", listOf(PhpLiteralCell(PhpValue.PhpString.fromString("<a&>")))).toPhpString()).toBe("&lt;a&amp;&gt;")
            expect(ctx.callFunction("htmlspecialchars_decode", listOf(PhpLiteralCell(PhpValue.PhpString.fromString("&lt;a&amp;&gt;")))).toPhpString()).toBe("<a&>")

            expect(ctx.callFunction("strtok", listOf(PhpLiteralCell(PhpValue.PhpString.fromString("a,b;c")), PhpLiteralCell(PhpValue.PhpString.fromString(",;")))).toPhpString()).toBe("a")
            expect(ctx.callFunction("strtok", listOf(PhpLiteralCell(PhpValue.PhpString.fromString(",;")))).toPhpString()).toBe("b")
            expect(ctx.callFunction("strtok", listOf(PhpLiteralCell(PhpValue.PhpString.fromString(",;")))).toPhpString()).toBe("c")
            expect(ctx.callFunction("strtok", listOf(PhpLiteralCell(PhpValue.PhpString.fromString(",;")))).isTruthy()).toBe(false)

            expect(ctx.callFunction("nl2br", listOf(PhpLiteralCell(PhpValue.PhpString.fromString("a\nb")), PhpLiteralCell(PhpValue.PhpBool.FALSE))).toPhpString()).toBe("a<br>\nb")
            expect(ctx.callFunction("str_repeat", listOf(PhpLiteralCell(PhpValue.PhpString.fromString("ab")), PhpLiteralCell(PhpValue.PhpInt.of(3)))).toPhpString()).toBe("ababab")
            expect(ctx.callFunction("str_pad", listOf(PhpLiteralCell(PhpValue.PhpString.fromString("x")), PhpLiteralCell(PhpValue.PhpInt.of(4)), PhpLiteralCell(PhpValue.PhpString.fromString("-")), PhpLiteralCell(PhpValue.PhpInt.of(StringsStdlib.STR_PAD_BOTH.toLong())))).toPhpString()).toBe("-x--")
            expect(ctx.callFunction("str_pad", listOf(PhpLiteralCell(PhpValue.PhpString.fromString("x")), PhpLiteralCell(PhpValue.PhpInt.of(3)), PhpLiteralCell(PhpValue.PhpString.fromString("0")), PhpLiteralCell(PhpValue.PhpInt.of(StringsStdlib.STR_PAD_LEFT.toLong())))).toPhpString()).toBe("00x")
            expect((ctx.callFunction("str_split", listOf(PhpLiteralCell(PhpValue.PhpString.fromString("abcd")), PhpLiteralCell(PhpValue.PhpInt.of(2)))) as PhpValue.PhpArray).size).toBe(2)
            expect(ctx.callFunction("chunk_split", listOf(PhpLiteralCell(PhpValue.PhpString.fromString("abcd")), PhpLiteralCell(PhpValue.PhpInt.of(2)), PhpLiteralCell(PhpValue.PhpString.fromString("-")))).toPhpString()).toBe("ab-cd-")
            expect(ctx.callFunction("strrev", listOf(PhpLiteralCell(PhpValue.PhpString.fromString("abc")))).toPhpString()).toBe("cba")
            expect(ctx.callFunction("str_shuffle", listOf(PhpLiteralCell(PhpValue.PhpString.fromString("abcd")))).toPhpString().length).toBe(4)
            expect(ctx.callFunction("wordwrap", listOf(PhpLiteralCell(PhpValue.PhpString.fromString("superlongword ok")), PhpLiteralCell(PhpValue.PhpInt.of(5)), PhpLiteralCell(PhpValue.PhpString.fromString("|")), PhpLiteralCell(PhpValue.PhpBool.TRUE))).toPhpString()).toBe("super|longw|ord|ok")
            expect(ctx.callFunction("chr", listOf(PhpLiteralCell(PhpValue.PhpInt.of(66)))).toPhpString()).toBe("B")
            expect(ctx.callFunction("ord", listOf(PhpLiteralCell(PhpValue.PhpString.fromString("B")))).toPhpInt()).toBe(66L)
            expect(ctx.callFunction("hex2bin", listOf(PhpLiteralCell(PhpValue.PhpString.fromString("abc")))).isTruthy()).toBe(false)
            expect(ctx.callFunction("hex2bin", listOf(PhpLiteralCell(PhpValue.PhpString.fromString("zz")))).isTruthy()).toBe(false)
            expect(ctx.callFunction("base64_decode", listOf(PhpLiteralCell(PhpValue.PhpString.fromString("ab c")), PhpLiteralCell(PhpValue.PhpBool.TRUE))).isTruthy()).toBe(false)
            expect(ctx.callFunction("strspn", listOf(PhpLiteralCell(PhpValue.PhpString.fromString("123abc")), PhpLiteralCell(PhpValue.PhpString.fromString("0123456789")))).toPhpInt()).toBe(3L)
            expect(ctx.callFunction("strcspn", listOf(PhpLiteralCell(PhpValue.PhpString.fromString("abc123")), PhpLiteralCell(PhpValue.PhpString.fromString("0123456789")))).toPhpInt()).toBe(3L)
            expect(ctx.callFunction("strpbrk", listOf(PhpLiteralCell(PhpValue.PhpString.fromString("hello")), PhpLiteralCell(PhpValue.PhpString.fromString("lo")))).toPhpString()).toBe("llo")
            expect(ctx.callFunction("strpbrk", listOf(PhpLiteralCell(PhpValue.PhpString.fromString("hello")), PhpLiteralCell(PhpValue.PhpString.fromString("xyz")))).isTruthy()).toBe(false)

            expect(ctx.callFunction("version_compare", listOf(PhpLiteralCell(PhpValue.PhpString.fromString("1.0-alpha")), PhpLiteralCell(PhpValue.PhpString.fromString("1.0-beta")), PhpLiteralCell(PhpValue.PhpString.fromString("lt")))).isTruthy()).toBe(true)
            expect(ctx.callFunction("version_compare", listOf(PhpLiteralCell(PhpValue.PhpString.fromString("1.0-pl1")), PhpLiteralCell(PhpValue.PhpString.fromString("1.0")), PhpLiteralCell(PhpValue.PhpString.fromString(">")))).isTruthy()).toBe(true)
            expect(ctx.callFunction("version_compare", listOf(PhpLiteralCell(PhpValue.PhpString.fromString("1.0")), PhpLiteralCell(PhpValue.PhpString.fromString("1.0")), PhpLiteralCell(PhpValue.PhpString.fromString("eq")))).isTruthy()).toBe(true)
            expect(ctx.callFunction("version_compare", listOf(PhpLiteralCell(PhpValue.PhpString.fromString("1.0")), PhpLiteralCell(PhpValue.PhpString.fromString("2.0")), PhpLiteralCell(PhpValue.PhpString.fromString("ne")))).isTruthy()).toBe(true)
            expect(ctx.callFunction("version_compare", listOf(PhpLiteralCell(PhpValue.PhpString.fromString("1.0")), PhpLiteralCell(PhpValue.PhpString.fromString("1.0")), PhpLiteralCell(PhpValue.PhpString.fromString("le")))).isTruthy()).toBe(true)
            expect(ctx.callFunction("version_compare", listOf(PhpLiteralCell(PhpValue.PhpString.fromString("2.0")), PhpLiteralCell(PhpValue.PhpString.fromString("1.0")), PhpLiteralCell(PhpValue.PhpString.fromString("ge")))).isTruthy()).toBe(true)
            expect(ctx.callFunction("version_compare", listOf(PhpLiteralCell(PhpValue.PhpString.fromString("1.0")), PhpLiteralCell(PhpValue.PhpString.fromString("1.0")))).toPhpInt()).toBe(0L)
        }
    }

    describe("ArraysStdlib complete stdlib coverage") {
        it("covers set ops, merge/replace recursive, slice/splice, pad/chunk/unique/column, math aggregations, and iterators") {
            val engine = PhpEngine()
            val ctx = engine.createContext()

            val a1 = PhpValue.PhpArray.assocOf("a" to PhpValue.PhpInt.of(1), "b" to PhpValue.PhpInt.of(2), "c" to PhpValue.PhpInt.of(3))
            val a2 = PhpValue.PhpArray.assocOf("b" to PhpValue.PhpInt.of(2), "d" to PhpValue.PhpInt.of(4))
            expect(ctx.callFunction("sizeof", listOf(PhpLiteralCell(a1))).toPhpInt()).toBe(3L)
            expect(ctx.callFunction("count", listOf(PhpLiteralCell(PhpValue.PhpArray.listOf(a1)), PhpLiteralCell(PhpValue.PhpInt.of(ArraysStdlib.COUNT_RECURSIVE.toLong())))).toPhpInt()).toBe(4L)
            expect((ctx.callFunction("array_keys", listOf(PhpLiteralCell(a1), PhpLiteralCell(PhpValue.PhpInt.of(2)))) as PhpValue.PhpArray)[0]?.toPhpString()).toBe("b")
            expect((ctx.callFunction("array_values", listOf(PhpLiteralCell(a1))) as PhpValue.PhpArray).size).toBe(3)
            expect((ctx.callFunction("array_flip", listOf(PhpLiteralCell(a1))) as PhpValue.PhpArray)[2L]?.toPhpString()).toBe("b")
            expect((ctx.callFunction("array_reverse", listOf(PhpLiteralCell(a1), PhpLiteralCell(PhpValue.PhpBool.TRUE))) as PhpValue.PhpArray).keys().first().toString()).toBe("c")
            expect(ctx.callFunction("in_array", listOf(PhpLiteralCell(PhpValue.PhpString.fromString("2")), PhpLiteralCell(a1), PhpLiteralCell(PhpValue.PhpBool.TRUE))).isTruthy()).toBe(false)
            expect(ctx.callFunction("array_search", listOf(PhpLiteralCell(PhpValue.PhpInt.of(3)), PhpLiteralCell(a1))).toPhpString()).toBe("c")
            expect(ctx.callFunction("key_exists", listOf(PhpLiteralCell(PhpValue.PhpString.fromString("a")), PhpLiteralCell(a1))).isTruthy()).toBe(true)

            val mr = ctx.callFunction("array_merge_recursive", listOf(
                PhpLiteralCell(PhpValue.PhpArray.assocOf("x" to PhpValue.PhpInt.of(1))),
                PhpLiteralCell(PhpValue.PhpArray.assocOf("x" to PhpValue.PhpInt.of(2)))
            )) as PhpValue.PhpArray
            expect((mr["x"] as PhpValue.PhpArray).size).toBe(2)

            val rr = ctx.callFunction("array_replace_recursive", listOf(
                PhpLiteralCell(PhpValue.PhpArray.assocOf("x" to PhpValue.PhpArray.assocOf("k" to PhpValue.PhpInt.of(1), "m" to PhpValue.PhpInt.of(9)))),
                PhpLiteralCell(PhpValue.PhpArray.assocOf("x" to PhpValue.PhpArray.assocOf("k" to PhpValue.PhpInt.of(2))))
            )) as PhpValue.PhpArray
            expect((rr["x"] as PhpValue.PhpArray)["k"]?.toPhpInt()).toBe(2L)
            expect((rr["x"] as PhpValue.PhpArray)["m"]?.toPhpInt()).toBe(9L)

            expect((ctx.callFunction("array_replace", listOf(PhpLiteralCell(a1), PhpLiteralCell(a2))) as PhpValue.PhpArray)["d"]?.toPhpInt()).toBe(4L)
            expect((ctx.callFunction("array_combine", listOf(PhpLiteralCell(PhpValue.PhpArray.listOf(PhpValue.PhpString.fromString("k1"))), PhpLiteralCell(PhpValue.PhpArray.listOf(PhpValue.PhpInt.of(9))))) as PhpValue.PhpArray)["k1"]?.toPhpInt()).toBe(9L)
            expect((ctx.callFunction("array_fill", listOf(PhpLiteralCell(PhpValue.PhpInt.of(3)), PhpLiteralCell(PhpValue.PhpInt.of(2)), PhpLiteralCell(PhpValue.PhpString.fromString("z")))) as PhpValue.PhpArray)[4L]?.toPhpString()).toBe("z")
            expect((ctx.callFunction("array_fill_keys", listOf(PhpLiteralCell(PhpValue.PhpArray.listOf(PhpValue.PhpString.fromString("p"))), PhpLiteralCell(PhpValue.PhpInt.ONE))) as PhpValue.PhpArray)["p"]?.toPhpInt()).toBe(1L)
            expect((ctx.callFunction("range", listOf(PhpLiteralCell(PhpValue.PhpString.fromString("c")), PhpLiteralCell(PhpValue.PhpString.fromString("a")))) as PhpValue.PhpArray).values().map { it.toPhpString() }).toEqual(listOf("c", "b", "a"))
            expect((ctx.callFunction("range", listOf(PhpLiteralCell(PhpValue.PhpFloat(1.0)), PhpLiteralCell(PhpValue.PhpFloat(2.0)), PhpLiteralCell(PhpValue.PhpFloat(0.5)))) as PhpValue.PhpArray).size).toBe(3)

            expect((ctx.callFunction("array_intersect", listOf(PhpLiteralCell(a1), PhpLiteralCell(a2))) as PhpValue.PhpArray).size).toBe(1)
            expect((ctx.callFunction("array_intersect_key", listOf(PhpLiteralCell(a1), PhpLiteralCell(a2))) as PhpValue.PhpArray).size).toBe(1)
            expect((ctx.callFunction("array_intersect_assoc", listOf(PhpLiteralCell(a1), PhpLiteralCell(a2))) as PhpValue.PhpArray).size).toBe(1)
            expect((ctx.callFunction("array_diff", listOf(PhpLiteralCell(a1), PhpLiteralCell(a2))) as PhpValue.PhpArray).size).toBe(2)
            expect((ctx.callFunction("array_diff_key", listOf(PhpLiteralCell(a1), PhpLiteralCell(a2))) as PhpValue.PhpArray).size).toBe(2)
            expect((ctx.callFunction("array_diff_assoc", listOf(PhpLiteralCell(a1), PhpLiteralCell(a2))) as PhpValue.PhpArray).size).toBe(2)

            expect((ctx.callFunction("array_slice", listOf(PhpLiteralCell(a1), PhpLiteralCell(PhpValue.PhpInt.of(-2)), PhpLiteralCell(PhpValue.PhpInt.of(1)))) as PhpValue.PhpArray)["b"]?.toPhpInt()).toBe(2L)
            val spliceRef = PhpVariableCell(PhpValue.PhpArray.listOf(PhpValue.PhpInt.of(1), PhpValue.PhpInt.of(2), PhpValue.PhpInt.of(3)))
            val spliced = ctx.callFunction("array_splice", listOf(spliceRef, PhpLiteralCell(PhpValue.PhpInt.of(1)), PhpLiteralCell(PhpValue.PhpInt.of(1)), PhpLiteralCell(PhpValue.PhpArray.listOf(PhpValue.PhpInt.of(99))))) as PhpValue.PhpArray
            expect(spliced[0]?.toPhpInt()).toBe(2L)
            expect((spliceRef.get() as PhpValue.PhpArray)[1]?.toPhpInt()).toBe(99L)

            val stackRef = PhpVariableCell(PhpValue.PhpArray.listOf(PhpValue.PhpInt.of(1)))
            expect(ctx.callFunction("array_push", listOf(stackRef, PhpLiteralCell(PhpValue.PhpInt.of(2)))).toPhpInt()).toBe(2L)
            expect(ctx.callFunction("array_pop", listOf(stackRef)).toPhpInt()).toBe(2L)
            expect(ctx.callFunction("array_unshift", listOf(stackRef, PhpLiteralCell(PhpValue.PhpInt.of(0)))).toPhpInt()).toBe(2L)
            expect(ctx.callFunction("array_shift", listOf(stackRef)).toPhpInt()).toBe(0L)

            expect((ctx.callFunction("array_pad", listOf(PhpLiteralCell(PhpValue.PhpArray.listOf(PhpValue.PhpInt.of(1))), PhpLiteralCell(PhpValue.PhpInt.of(-3)), PhpLiteralCell(PhpValue.PhpInt.of(0)))) as PhpValue.PhpArray).size).toBe(3)
            expect((ctx.callFunction("array_chunk", listOf(PhpLiteralCell(a1), PhpLiteralCell(PhpValue.PhpInt.of(2)), PhpLiteralCell(PhpValue.PhpBool.TRUE))) as PhpValue.PhpArray).size).toBe(2)
            expect((ctx.callFunction("array_unique", listOf(PhpLiteralCell(PhpValue.PhpArray.listOf(PhpValue.PhpInt.of(1), PhpValue.PhpString.fromString("1"), PhpValue.PhpInt.of(2))), PhpLiteralCell(PhpValue.PhpInt.of(ArraysStdlib.SORT_NUMERIC.toLong())))) as PhpValue.PhpArray).size).toBe(2)

            val rows = PhpValue.PhpArray.listOf(
                PhpValue.PhpArray.assocOf("id" to PhpValue.PhpInt.of(10), "name" to PhpValue.PhpString.fromString("Ada")),
                PhpValue.PhpArray.assocOf("id" to PhpValue.PhpInt.of(20), "name" to PhpValue.PhpString.fromString("Bob"))
            )
            val col = ctx.callFunction("array_column", listOf(PhpLiteralCell(rows), PhpLiteralCell(PhpValue.PhpString.fromString("name")), PhpLiteralCell(PhpValue.PhpString.fromString("id")))) as PhpValue.PhpArray
            expect(col[10L]?.toPhpString()).toBe("Ada")

            expect((ctx.callFunction("array_change_key_case", listOf(PhpLiteralCell(a1), PhpLiteralCell(PhpValue.PhpInt.of(ArraysStdlib.CASE_UPPER.toLong())))) as PhpValue.PhpArray).containsKey(PhpValue.PhpArray.StrKey("A"))).toBe(true)
            expect(ctx.callFunction("array_key_first", listOf(PhpLiteralCell(a1))).toPhpString()).toBe("a")
            expect(ctx.callFunction("array_key_last", listOf(PhpLiteralCell(a1))).toPhpString()).toBe("c")
            expect(ctx.callFunction("array_is_list", listOf(PhpLiteralCell(PhpValue.PhpArray.listOf(PhpValue.PhpInt.ONE)))).isTruthy()).toBe(true)
            expect(ctx.callFunction("array_sum", listOf(PhpLiteralCell(PhpValue.PhpArray.listOf(PhpValue.PhpInt.of(2), PhpValue.PhpFloat(1.5))))).toPhpFloat()).toBe(3.5)
            expect(ctx.callFunction("array_product", listOf(PhpLiteralCell(PhpValue.PhpArray.listOf(PhpValue.PhpInt.of(2), PhpValue.PhpFloat(1.5))))).toPhpFloat()).toBe(3.0)
            expect((ctx.callFunction("array_count_values", listOf(PhpLiteralCell(PhpValue.PhpArray.listOf(PhpValue.PhpString.fromString("a"), PhpValue.PhpString.fromString("a"), PhpValue.PhpInt.of(1))))) as PhpValue.PhpArray)["a"]?.toPhpInt()).toBe(2L)
        }

        it("covers sort, rsort, asort, arsort, ksort, krsort, natsort, natcasesort, usort, uasort, uksort, functional combinators, and cursor functions") {
            val ctx = PhpEngine().createContext()

            val sRef = PhpVariableCell(PhpValue.PhpArray.listOf(PhpValue.PhpInt.of(3), PhpValue.PhpInt.of(1), PhpValue.PhpInt.of(2)))
            ctx.callFunction("sort", listOf(sRef))
            expect((sRef.get() as PhpValue.PhpArray).values().map { it.toPhpInt() }).toEqual(listOf(1L, 2L, 3L))
            ctx.callFunction("rsort", listOf(sRef))
            expect((sRef.get() as PhpValue.PhpArray).values().map { it.toPhpInt() }).toEqual(listOf(3L, 2L, 1L))

            val assocRef = PhpVariableCell(PhpValue.PhpArray.assocOf("b" to PhpValue.PhpInt.of(20), "a" to PhpValue.PhpInt.of(10)))
            ctx.callFunction("asort", listOf(assocRef))
            expect((assocRef.get() as PhpValue.PhpArray).keys().map { it.toString() }).toEqual(listOf("a", "b"))
            ctx.callFunction("arsort", listOf(assocRef))
            expect((assocRef.get() as PhpValue.PhpArray).keys().map { it.toString() }).toEqual(listOf("b", "a"))
            ctx.callFunction("ksort", listOf(assocRef))
            expect((assocRef.get() as PhpValue.PhpArray).keys().map { it.toString() }).toEqual(listOf("a", "b"))
            ctx.callFunction("krsort", listOf(assocRef))
            expect((assocRef.get() as PhpValue.PhpArray).keys().map { it.toString() }).toEqual(listOf("b", "a"))

            val natRef = PhpVariableCell(PhpValue.PhpArray.listOf(PhpValue.PhpString.fromString("img10"), PhpValue.PhpString.fromString("IMG2")))
            ctx.callFunction("natsort", listOf(natRef))
            ctx.callFunction("natcasesort", listOf(natRef))
            expect((natRef.get() as PhpValue.PhpArray).values().first().toPhpString()).toBe("IMG2")

            val cmpDesc = PhpValue.PhpClosure { _, args ->
                PhpValue.PhpInt.of(args[1].get().toPhpInt().compareTo(args[0].get().toPhpInt()).toLong())
            }
            val uRef = PhpVariableCell(PhpValue.PhpArray.assocOf("x" to PhpValue.PhpInt.of(1), "y" to PhpValue.PhpInt.of(5)))
            ctx.callFunction("uasort", listOf(uRef, PhpLiteralCell(cmpDesc)))
            expect((uRef.get() as PhpValue.PhpArray).keys().first().toString()).toBe("y")
            ctx.callFunction("usort", listOf(uRef, PhpLiteralCell(cmpDesc)))
            expect((uRef.get() as PhpValue.PhpArray)[0]?.toPhpInt()).toBe(5L)

            val ukRef = PhpVariableCell(PhpValue.PhpArray.assocOf("aa" to PhpValue.PhpInt.of(1), "b" to PhpValue.PhpInt.of(2)))
            ctx.callFunction("uksort", listOf(ukRef, PhpLiteralCell(PhpValue.PhpClosure { _, args ->
                PhpValue.PhpInt.of(args[0].get().toPhpString().length.compareTo(args[1].get().toPhpString().length).toLong())
            })))
            expect((ukRef.get() as PhpValue.PhpArray).keys().first().toString()).toBe("b")

            // array_map (null zip + multi-array), array_filter (USE_KEY / USE_BOTH), array_reduce, array_all/any/find/find_key, array_walk(_recursive)
            val zipped = ctx.callFunction("array_map", listOf(
                PhpLiteralCell(PhpValue.PhpNull),
                PhpLiteralCell(PhpValue.PhpArray.listOf(PhpValue.PhpInt.of(1), PhpValue.PhpInt.of(2))),
                PhpLiteralCell(PhpValue.PhpArray.listOf(PhpValue.PhpString.fromString("a"), PhpValue.PhpString.fromString("b")))
            )) as PhpValue.PhpArray
            expect((zipped[0] as PhpValue.PhpArray)[1]?.toPhpString()).toBe("a")

            val mapped = ctx.callFunction("array_map", listOf(
                PhpLiteralCell(PhpValue.PhpClosure { _, args -> PhpValue.PhpInt.of(args[0].get().toPhpInt() + args[1].get().toPhpInt()) }),
                PhpLiteralCell(PhpValue.PhpArray.listOf(PhpValue.PhpInt.of(1))),
                PhpLiteralCell(PhpValue.PhpArray.listOf(PhpValue.PhpInt.of(2)))
            )) as PhpValue.PhpArray
            expect(mapped[0]?.toPhpInt()).toBe(3L)

            val fMap = PhpValue.PhpArray.assocOf("keep" to PhpValue.PhpInt.of(1), "drop" to PhpValue.PhpInt.of(2))
            val fRes = ctx.callFunction("array_filter", listOf(
                PhpLiteralCell(fMap),
                PhpLiteralCell(PhpValue.PhpClosure { _, args -> PhpValue.PhpBool.of(args[0].get().toPhpString() == "keep") }),
                PhpLiteralCell(PhpValue.PhpInt.of(ArraysStdlib.ARRAY_FILTER_USE_KEY.toLong()))
            )) as PhpValue.PhpArray
            expect(fRes.size).toBe(1)

            val reduced = ctx.callFunction("array_reduce", listOf(
                PhpLiteralCell(PhpValue.PhpArray.listOf(PhpValue.PhpInt.of(1), PhpValue.PhpInt.of(2), PhpValue.PhpInt.of(3))),
                PhpLiteralCell(PhpValue.PhpClosure { _, args -> PhpValue.PhpInt.of(args[0].get().toPhpInt() + args[1].get().toPhpInt()) }),
                PhpLiteralCell(PhpValue.PhpInt.of(10))
            ))
            expect(reduced.toPhpInt()).toBe(16L)

            val predEven = PhpValue.PhpClosure { _, args -> PhpValue.PhpBool.of(args[0].get().toPhpInt() % 2L == 0L) }
            val numList = PhpValue.PhpArray.listOf(PhpValue.PhpInt.of(2), PhpValue.PhpInt.of(4))
            expect(ctx.callFunction("array_all", listOf(PhpLiteralCell(numList), PhpLiteralCell(predEven))).isTruthy()).toBe(true)
            expect(ctx.callFunction("array_any", listOf(PhpLiteralCell(numList), PhpLiteralCell(predEven))).isTruthy()).toBe(true)
            expect(ctx.callFunction("array_find", listOf(PhpLiteralCell(numList), PhpLiteralCell(predEven))).toPhpInt()).toBe(2L)
            expect(ctx.callFunction("array_find_key", listOf(PhpLiteralCell(numList), PhpLiteralCell(predEven))).toPhpInt()).toBe(0L)

            val walkRef = PhpVariableCell(PhpValue.PhpArray.listOf(PhpValue.PhpInt.of(1), PhpValue.PhpArray.listOf(PhpValue.PhpInt.of(2))))
            ctx.callFunction("array_walk_recursive", listOf(walkRef, PhpLiteralCell(PhpValue.PhpClosure { _, args ->
                args[0].set(PhpValue.PhpInt.of(args[0].get().toPhpInt() + args[2].get().toPhpInt()))
                PhpValue.PhpNull
            }), PhpLiteralCell(PhpValue.PhpInt.of(10))))
            expect(((walkRef.get() as PhpValue.PhpArray)[1] as PhpValue.PhpArray)[0]?.toPhpInt()).toBe(12L)

            val flatWalkRef = PhpVariableCell(PhpValue.PhpArray.listOf(PhpValue.PhpInt.of(5)))
            ctx.callFunction("array_walk", listOf(flatWalkRef, PhpLiteralCell(PhpValue.PhpClosure { _, args ->
                args[0].set(PhpValue.PhpInt.of(args[0].get().toPhpInt() * 2L))
                PhpValue.PhpNull
            })))
            expect((flatWalkRef.get() as PhpValue.PhpArray)[0]?.toPhpInt()).toBe(10L)

            // Cursor functions & iterator_to_array
            val cursorRef = PhpVariableCell(PhpValue.PhpArray.assocOf("first" to PhpValue.PhpInt.of(10), "second" to PhpValue.PhpInt.of(20)))
            expect(ctx.callFunction("pos", listOf(cursorRef)).toPhpInt()).toBe(10L)
            expect(ctx.callFunction("key", listOf(cursorRef)).toPhpString()).toBe("first")
            expect(ctx.callFunction("next", listOf(cursorRef)).toPhpInt()).toBe(20L)
            expect(ctx.callFunction("prev", listOf(cursorRef)).toPhpInt()).toBe(10L)
            expect(ctx.callFunction("end", listOf(cursorRef)).toPhpInt()).toBe(20L)
            expect(ctx.callFunction("reset", listOf(cursorRef)).toPhpInt()).toBe(10L)
            val eachRes = ctx.callFunction("each", listOf(cursorRef)) as PhpValue.PhpArray
            expect(eachRes["key"]?.toPhpString()).toBe("first")
            expect(eachRes["value"]?.toPhpInt()).toBe(10L)

            val gen = PhpValue.PhpGenerator(ctx) {
                yieldValue(PhpValue.PhpInt.of(100), PhpValue.PhpString.fromString("g"))
                PhpValue.PhpNull
            }
            val genArr = ctx.callFunction("iterator_to_array", listOf(PhpLiteralCell(gen))) as PhpValue.PhpArray
            expect(genArr["g"]?.toPhpInt()).toBe(100L)
        }
    }

    describe("VariablesStdlib serialize/unserialize security guards, type checks, env, compact, and extract") {
        it("enforces unserialize_max_depth, oversized count DoS guard, and allowed_classes on O, C, and E") {
            val engine = PhpEngine()
            val enumMeta = PhpEnumMeta("App\\Status", backingType = "string").apply {
                addCase("OK", PhpValue.PhpString.fromString("ok"))
            }
            engine.registerEnum(enumMeta)

            val serCls = PhpClassMeta(
                name = "App\\CustomSer",
                interfaces = listOf(engine.interfaces[PhpProtocolNames.SERIALIZABLE]!!),
                ownMethods = mapOf(
                    "serialize" to PhpMethodMeta("serialize", PhpVisibility.PUBLIC) { _, _, _ -> PhpValue.PhpString.fromString("raw") },
                    "unserialize" to PhpMethodMeta("unserialize", PhpVisibility.PUBLIC) { _, self, args ->
                        self?.writePropertyRaw("restored", args[0].get())
                        PhpValue.PhpNull
                    }
                )
            )
            val sleepCls = PhpClassMeta(
                name = "App\\SleepObj",
                ownProperties = mapOf(
                    "pub" to PhpPropertyMeta("pub", PhpVisibility.PUBLIC, defaultValue = PhpValue.PhpInt.of(1)),
                    "prot" to PhpPropertyMeta("prot", PhpVisibility.PROTECTED, defaultValue = PhpValue.PhpInt.of(2)),
                    "priv" to PhpPropertyMeta("priv", PhpVisibility.PRIVATE, defaultValue = PhpValue.PhpInt.of(3), declaringClassName = "App\\SleepObj")
                ),
                ownMethods = mapOf(
                    "__sleep" to PhpMethodMeta("__sleep", PhpVisibility.PUBLIC) { _, _, _ ->
                        PhpValue.PhpArray.listOf(PhpValue.PhpString.fromString("pub"), PhpValue.PhpString.fromString("prot"), PhpValue.PhpString.fromString("priv"))
                    },
                    "__wakeup" to PhpMethodMeta("__wakeup", PhpVisibility.PUBLIC) { _, self, _ ->
                        self?.writePropertyRaw("woke", PhpValue.PhpBool.TRUE)
                        PhpValue.PhpNull
                    }
                )
            )
            val magicSerCls = PhpClassMeta(
                name = "App\\MagicSer",
                ownMethods = mapOf(
                    "__serialize" to PhpMethodMeta("__serialize", PhpVisibility.PUBLIC) { _, _, _ ->
                        PhpValue.PhpArray.assocOf("x" to PhpValue.PhpInt.of(42))
                    },
                    "__unserialize" to PhpMethodMeta("__unserialize", PhpVisibility.PUBLIC) { _, self, args ->
                        self?.writePropertyRaw("data", args[0].get())
                        PhpValue.PhpNull
                    }
                )
            )
            engine.registerClasses(listOf(serCls, sleepCls, magicSerCls))
            val ctx = engine.createContext()

            // Round-trip O (__sleep/__wakeup + mangled visibility), O (__serialize/__unserialize), C (Serializable), E (Enum), and r: backreference
            val sleepObj = ctx.createObject("App\\SleepObj")
            val serObj = ctx.createObject("App\\CustomSer")
            val magicObj = ctx.createObject("App\\MagicSer")
            val statusCase = enumMeta.getCase("OK")!!
            val bundle = PhpValue.PhpArray.listOf(
                sleepObj, sleepObj, serObj, magicObj, statusCase,
                PhpValue.PhpFloat(Double.NaN), PhpValue.PhpFloat(Double.POSITIVE_INFINITY), PhpValue.PhpFloat(Double.NEGATIVE_INFINITY),
                PhpValue.PhpResource(1, "mem", null)
            )
            val payload = ctx.callFunction("serialize", listOf(PhpLiteralCell(bundle)))
            val restored = ctx.callFunction("unserialize", listOf(PhpLiteralCell(payload))) as PhpValue.PhpArray
            expect((restored[0] as PhpValue.PhpObject).readPropertyRaw("woke")?.isTruthy()).toBe(true)
            expect(restored[1] === restored[0]).toBe(true)
            expect((restored[2] as PhpValue.PhpObject).readPropertyRaw("restored")?.toPhpString()).toBe("raw")
            expect(((restored[3] as PhpValue.PhpObject).readPropertyRaw("data") as PhpValue.PhpArray)["x"]?.toPhpInt()).toBe(42L)
            expect(restored[4]).toBe(statusCase)

            // Closure/Generator/Fiber serialize errors
            val serClosureErr = try {
                ctx.callFunction("serialize", listOf(PhpLiteralCell(PhpValue.PhpClosure { _, _ -> PhpValue.PhpNull })))
                false
            } catch (_: PhpTypeError) { true }
            expect(serClosureErr).toBe(true)

            // allowed_classes = false blocks O, C, and E -> __PHP_Incomplete_Class with __PHP_Incomplete_Class_Name
            val disallowOpts = PhpValue.PhpArray.assocOf("allowed_classes" to PhpValue.PhpBool.FALSE)
            val blocked = ctx.callFunction("unserialize", listOf(PhpLiteralCell(payload), PhpLiteralCell(disallowOpts))) as PhpValue.PhpArray
            val blockedO = blocked[0] as PhpValue.PhpObject
            val blockedC = blocked[2] as PhpValue.PhpObject
            val blockedE = blocked[4] as PhpValue.PhpObject
            expect(blockedO.classMeta.name).toBe("__PHP_Incomplete_Class")
            expect(blockedO.readPropertyRaw("__PHP_Incomplete_Class_Name")?.toPhpString()).toBe("App\\SleepObj")
            expect(blockedC.classMeta.name).toBe("__PHP_Incomplete_Class")
            expect(blockedC.readPropertyRaw("__PHP_Incomplete_Class_Name")?.toPhpString()).toBe("App\\CustomSer")
            expect(blockedE.classMeta.name).toBe("__PHP_Incomplete_Class")
            expect(blockedE.readPropertyRaw("__PHP_Incomplete_Class_Name")?.toPhpString()).toBe("App\\Status")

            // Allowed class list permits only specified class
            val allowListOpts = PhpValue.PhpArray.assocOf("allowed_classes" to PhpValue.PhpArray.listOf(PhpValue.PhpString.fromString("App\\Status")))
            val partial = ctx.callFunction("unserialize", listOf(PhpLiteralCell(payload), PhpLiteralCell(allowListOpts))) as PhpValue.PhpArray
            expect((partial[0] as PhpValue.PhpObject).classMeta.name).toBe("__PHP_Incomplete_Class")
            expect(partial[4]).toBe(statusCase)

            // Oversized array count DoS guard
            val dosArr = ctx.callFunction("unserialize", listOf(PhpLiteralCell(PhpValue.PhpString.fromString("a:1000000000:{}"))))
            expect(dosArr).toBe(PhpValue.PhpBool.FALSE)

            // unserialize_max_depth enforcement via INI and options
            val deep = "a:1:{i:0;a:1:{i:0;a:1:{i:0;i:1;}}}"
            val depthFail = ctx.callFunction("unserialize", listOf(
                PhpLiteralCell(PhpValue.PhpString.fromString(deep)),
                PhpLiteralCell(PhpValue.PhpArray.assocOf("max_depth" to PhpValue.PhpInt.of(2)))
            ))
            expect(depthFail).toBe(PhpValue.PhpBool.FALSE)
            ctx.ini.set("unserialize_max_depth", "2")
            expect(ctx.callFunction("unserialize", listOf(PhpLiteralCell(PhpValue.PhpString.fromString(deep))))).toBe(PhpValue.PhpBool.FALSE)
        }

        it("covers var_dump, debug_zval_dump, print_r, var_export, type predicates, settype, class introspection, env, compact, and extract") {
            val engine = PhpEngine()
            val parentCls = PhpClassMeta("App\\ParentCls", ownProperties = mapOf("p" to PhpPropertyMeta("p", PhpVisibility.PUBLIC, defaultValue = PhpValue.PhpInt.ONE)))
            val childCls = PhpClassMeta(
                name = "App\\ChildCls",
                parentClass = parentCls,
                interfaces = listOf(engine.interfaces[PhpProtocolNames.COUNTABLE]!!),
                ownMethods = mapOf("count" to PhpMethodMeta("count", PhpVisibility.PUBLIC) { _, _, _ -> PhpValue.PhpInt.of(3L) })
            )
            engine.registerClasses(listOf(parentCls, childCls))
            val ctx = engine.createContext()
            val obj = ctx.createObject("App\\ChildCls")

            ctx.callFunction("var_dump", listOf(PhpLiteralCell(PhpValue.PhpArray.assocOf("k" to obj, "n" to PhpValue.PhpNull, "f" to PhpValue.PhpFloat(1.5)))))
            ctx.callFunction("debug_zval_dump", listOf(PhpLiteralCell(PhpValue.PhpString.fromString("abc"))))
            expect(ctx.callFunction("print_r", listOf(PhpLiteralCell(obj), PhpLiteralCell(PhpValue.PhpBool.TRUE))).toPhpString().contains("App\\ChildCls Object")).toBe(true)
            expect(ctx.callFunction("var_export", listOf(PhpLiteralCell(PhpValue.PhpArray.assocOf("a'b" to obj)), PhpLiteralCell(PhpValue.PhpBool.TRUE))).toPhpString().contains("__set_state")).toBe(true)

            expect(ctx.callFunction("is_double", listOf(PhpLiteralCell(PhpValue.PhpFloat(1.0)))).isTruthy()).toBe(true)
            expect(ctx.callFunction("is_integer", listOf(PhpLiteralCell(PhpValue.PhpInt.ONE))).isTruthy()).toBe(true)
            expect(ctx.callFunction("is_long", listOf(PhpLiteralCell(PhpValue.PhpInt.ONE))).isTruthy()).toBe(true)
            expect(ctx.callFunction("is_null", listOf(PhpLiteralCell(PhpValue.PhpNull))).isTruthy()).toBe(true)
            expect(ctx.callFunction("is_numeric", listOf(PhpLiteralCell(PhpValue.PhpString.fromString("42.5")))).isTruthy()).toBe(true)
            expect(ctx.callFunction("is_object", listOf(PhpLiteralCell(obj))).isTruthy()).toBe(true)
            expect(ctx.callFunction("is_scalar", listOf(PhpLiteralCell(PhpValue.PhpBool.TRUE))).isTruthy()).toBe(true)
            expect(ctx.callFunction("is_string", listOf(PhpLiteralCell(PhpValue.PhpString.EMPTY))).isTruthy()).toBe(true)
            expect(ctx.callFunction("is_iterable", listOf(PhpLiteralCell(PhpValue.PhpArray()))).isTruthy()).toBe(true)
            expect(ctx.callFunction("is_countable", listOf(PhpLiteralCell(obj))).isTruthy()).toBe(true)
            val res = PhpValue.PhpResource(10, "stream", null)
            expect(ctx.callFunction("is_resource", listOf(PhpLiteralCell(res))).isTruthy()).toBe(true)
            expect(ctx.callFunction("gettype", listOf(PhpLiteralCell(res))).toPhpString()).toBe("resource")
            expect(ctx.callFunction("get_debug_type", listOf(PhpLiteralCell(obj))).toPhpString()).toBe("App\\ChildCls")

            val setCell = PhpVariableCell(PhpValue.PhpString.fromString("12"))
            expect(ctx.callFunction("settype", listOf(setCell, PhpLiteralCell(PhpValue.PhpString.fromString("int")))).isTruthy()).toBe(true)
            expect(setCell.get().toPhpInt()).toBe(12L)
            expect(ctx.callFunction("settype", listOf(setCell, PhpLiteralCell(PhpValue.PhpString.fromString("array")))).isTruthy()).toBe(true)
            expect(setCell.get() is PhpValue.PhpArray).toBe(true)

            expect(ctx.callFunction("get_class", listOf(PhpLiteralCell(obj))).toPhpString()).toBe("App\\ChildCls")
            expect(ctx.callFunction("get_parent_class", listOf(PhpLiteralCell(obj))).toPhpString()).toBe("App\\ParentCls")
            expect(ctx.callFunction("is_a", listOf(PhpLiteralCell(PhpValue.PhpString.fromString("App\\ChildCls")), PhpLiteralCell(PhpValue.PhpString.fromString("App\\ParentCls")), PhpLiteralCell(PhpValue.PhpBool.TRUE))).isTruthy()).toBe(true)
            expect(ctx.callFunction("is_subclass_of", listOf(PhpLiteralCell(obj), PhpLiteralCell(PhpValue.PhpString.fromString("Countable")))).isTruthy()).toBe(true)
            expect((ctx.callFunction("get_object_vars", listOf(PhpLiteralCell(obj))) as PhpValue.PhpArray)["p"]?.toPhpInt()).toBe(1L)
            expect((ctx.callFunction("get_class_methods", listOf(PhpLiteralCell(obj))) as PhpValue.PhpArray)[0]?.toPhpString()).toBe("count")
            expect((ctx.callFunction("get_class_vars", listOf(PhpLiteralCell(PhpValue.PhpString.fromString("App\\ChildCls")))) as PhpValue.PhpArray)["p"]?.toPhpInt()).toBe(1L)

            expect(ctx.callFunction("uniqid", listOf(PhpLiteralCell(PhpValue.PhpString.fromString("p_")), PhpLiteralCell(PhpValue.PhpBool.TRUE))).toPhpString().startsWith("p_")).toBe(true)
            expect(ctx.callFunction("intval", listOf(PhpLiteralCell(PhpValue.PhpString.fromString("0xff")), PhpLiteralCell(PhpValue.PhpInt.of(16)))).toPhpInt()).toBe(255L)
            expect(ctx.callFunction("floatval", listOf(PhpLiteralCell(PhpValue.PhpString.fromString("2.5")))).toPhpFloat()).toBe(2.5)
            expect(ctx.callFunction("doubleval", listOf(PhpLiteralCell(PhpValue.PhpInt.of(3)))).toPhpFloat()).toBe(3.0)
            expect(ctx.callFunction("strval", listOf(PhpLiteralCell(PhpValue.PhpInt.of(9)))).toPhpString()).toBe("9")
            expect(ctx.callFunction("boolval", listOf(PhpLiteralCell(PhpValue.PhpInt.of(1)))).isTruthy()).toBe(true)

            ctx.callFunction("putenv", listOf(PhpLiteralCell(PhpValue.PhpString.fromString("KPHP_TEST_ENV=ok"))))
            expect(ctx.callFunction("getenv", listOf(PhpLiteralCell(PhpValue.PhpString.fromString("KPHP_TEST_ENV")))).toPhpString()).toBe("ok")
            expect((ctx.callFunction("getenv") as PhpValue.PhpArray)["KPHP_TEST_ENV"]?.toPhpString()).toBe("ok")
            ctx.callFunction("putenv", listOf(PhpLiteralCell(PhpValue.PhpString.fromString("KPHP_TEST_ENV"))))
            expect(ctx.callFunction("getenv", listOf(PhpLiteralCell(PhpValue.PhpString.fromString("KPHP_TEST_ENV")))).isTruthy()).toBe(false)

            // compact & extract inside an active caller scope
            ctx.pushScope("testScope")
            ctx.setVar("foo", PhpValue.PhpString.fromString("bar"))
            val compacted = ctx.callFunction("compact", listOf(PhpLiteralCell(PhpValue.PhpArray.listOf(PhpValue.PhpString.fromString("foo"))))) as PhpValue.PhpArray
            expect(compacted["foo"]?.toPhpString()).toBe("bar")
            val extractedCount = ctx.callFunction("extract", listOf(
                PhpLiteralCell(PhpValue.PhpArray.assocOf("foo" to PhpValue.PhpString.fromString("new"), "1bad" to PhpValue.PhpInt.of(7))),
                PhpLiteralCell(PhpValue.PhpInt.of((VariablesStdlib.EXTR_PREFIX_SAME or VariablesStdlib.EXTR_REFS).toLong())),
                PhpLiteralCell(PhpValue.PhpString.fromString("pre"))
            )).toPhpInt()
            expect(extractedCount).toBe(1L)
            expect(ctx.getVar("pre_foo").toPhpString()).toBe("new")
            ctx.popScope()
        }

        it("covers remaining VariablesStdlib type predicates, astOptimizers, formatting, extract modes, serialize/unserialize errors, and scope introspection") {
            val engine = PhpEngine()
            val badSerCls = PhpClassMeta(
                name = "App\\BadSer",
                ownMethods = mapOf("__serialize" to PhpMethodMeta("__serialize", PhpVisibility.PUBLIC) { _, _, _ -> PhpValue.PhpInt.ONE })
            )
            val badSleepCls = PhpClassMeta(
                name = "App\\BadSleep",
                ownMethods = mapOf("__sleep" to PhpMethodMeta("__sleep", PhpVisibility.PUBLIC) { _, _, _ -> PhpValue.PhpInt.ONE })
            )
            val parentCls = PhpClassMeta("App\\VarParent")
            val childCls = PhpClassMeta(
                name = "App\\VarChild",
                parentClass = parentCls,
                ownProperties = mapOf("x" to PhpPropertyMeta("x", PhpVisibility.PUBLIC, defaultValue = PhpValue.PhpInt.of(7))),
                ownMethods = mapOf("m" to PhpMethodMeta("m", PhpVisibility.PUBLIC) { _, _, _ -> PhpValue.PhpNull })
            )
            val vEnum = PhpEnumMeta("App\\VarEnum", backingType = "string").apply { addCase("OK", PhpValue.PhpString.fromString("ok")) }
            engine.registerClasses(listOf(badSerCls, badSleepCls, parentCls, childCls))
            engine.registerEnum(vEnum)
            val ctx = engine.createContext()

            val closure = PhpValue.PhpClosure { _, _ -> PhpValue.PhpNull }
            val gen = PhpValue.PhpGenerator(ctx) { PhpValue.PhpNull }
            val fiber = PhpValue.PhpFiber(ctx) { _ -> PhpValue.PhpNull }
            val enumCase = vEnum.getCase("OK")!!
            val openRes = PhpValue.PhpResource(77, "mem", null)
            val closedRes = PhpValue.PhpResource(78, "mem", null).apply { close() }
            val childObj = ctx.createObject("App\\VarChild")

            // print_r / var_export (echo + return), var_dump on closure/generator/fiber/enum/resource
            expect(ctx.callFunction("print_r", listOf(PhpLiteralCell(PhpValue.PhpArray.listOf(PhpValue.PhpInt.of(1))), PhpLiteralCell(PhpValue.PhpBool.FALSE)))).toBe(PhpValue.PhpBool.TRUE)
            expect(ctx.callFunction("print_r", listOf(PhpLiteralCell(enumCase), PhpLiteralCell(PhpValue.PhpBool.TRUE))).toPhpString()).toBe("OK")
            expect(ctx.callFunction("var_export", listOf(PhpLiteralCell(PhpValue.PhpBool.TRUE), PhpLiteralCell(PhpValue.PhpBool.FALSE)))).toBe(PhpValue.PhpNull)
            expect(ctx.callFunction("var_export", listOf(PhpLiteralCell(enumCase), PhpLiteralCell(PhpValue.PhpBool.TRUE))).toPhpString()).toBe("\\App\\VarEnum::OK")
            expect(ctx.callFunction("var_export", listOf(PhpLiteralCell(closure), PhpLiteralCell(PhpValue.PhpBool.TRUE))).toPhpString()).toBe("NULL")
            ctx.callFunction("var_dump", listOf(PhpLiteralCell(enumCase), PhpLiteralCell(openRes), PhpLiteralCell(closure), PhpLiteralCell(gen), PhpLiteralCell(fiber)))
            expect(ctx.outputText.contains("enum(App\\VarEnum::OK)")).toBe(true)

            // Type predicates + gettype + settype
            expect(ctx.callFunction("is_numeric", listOf(PhpLiteralCell(PhpValue.PhpNull))).isTruthy()).toBe(false)
            expect(ctx.callFunction("is_object", listOf(PhpLiteralCell(closure))).isTruthy()).toBe(true)
            expect(ctx.callFunction("is_object", listOf(PhpLiteralCell(gen))).isTruthy()).toBe(true)
            expect(ctx.callFunction("is_object", listOf(PhpLiteralCell(fiber))).isTruthy()).toBe(true)
            expect(ctx.callFunction("is_object", listOf(PhpLiteralCell(enumCase))).isTruthy()).toBe(true)
            expect(ctx.callFunction("is_iterable", listOf(PhpLiteralCell(gen))).isTruthy()).toBe(true)
            expect(ctx.callFunction("gettype", listOf(PhpLiteralCell(closure))).toPhpString()).toBe("object")
            expect(ctx.callFunction("gettype", listOf(PhpLiteralCell(gen))).toPhpString()).toBe("object")
            expect(ctx.callFunction("gettype", listOf(PhpLiteralCell(fiber))).toPhpString()).toBe("object")
            expect(ctx.callFunction("gettype", listOf(PhpLiteralCell(enumCase))).toPhpString()).toBe("object")
            expect(ctx.callFunction("gettype", listOf(PhpLiteralCell(closedRes))).toPhpString()).toBe("resource (closed)")

            val stCell = PhpVariableCell(PhpValue.PhpInt.of(1))
            expect(ctx.callFunction("settype", listOf(stCell, PhpLiteralCell(PhpValue.PhpString.fromString("bool")))).isTruthy()).toBe(true)
            expect(stCell.get()).toBe(PhpValue.PhpBool.TRUE)
            expect(ctx.callFunction("settype", listOf(stCell, PhpLiteralCell(PhpValue.PhpString.fromString("float")))).isTruthy()).toBe(true)
            expect(stCell.get().toPhpFloat()).toBe(1.0)
            expect(ctx.callFunction("settype", listOf(stCell, PhpLiteralCell(PhpValue.PhpString.fromString("string")))).isTruthy()).toBe(true)
            expect(stCell.get().toPhpString()).toBe("1")
            stCell.set(childObj)
            expect(ctx.callFunction("settype", listOf(stCell, PhpLiteralCell(PhpValue.PhpString.fromString("array")))).isTruthy()).toBe(true)
            expect((stCell.get() as PhpValue.PhpArray)["x"]?.toPhpInt()).toBe(7L)
            expect(ctx.callFunction("settype", listOf(stCell, PhpLiteralCell(PhpValue.PhpString.fromString("null")))).isTruthy()).toBe(true)
            expect(stCell.get()).toBe(PhpValue.PhpNull)
            expect(ctx.callFunction("settype", listOf(stCell, PhpLiteralCell(PhpValue.PhpString.fromString("bogus")))).isTruthy()).toBe(false)

            // get_class, get_parent_class, is_a, is_subclass_of, get_object_vars, get_class_methods, get_class_vars
            expect(ctx.callFunction("get_class")).toBe(PhpValue.PhpBool.FALSE)
            ctx.pushLightweightFrame(PhpFrameMetadata("in_cls", originalFunctionName = "in_cls"), currentClass = childCls)
            expect(ctx.callFunction("get_class").toPhpString()).toBe("App\\VarChild")
            ctx.popLightweightFrame()
            expect(ctx.callFunction("get_class", listOf(PhpLiteralCell(closure))).toPhpString()).toBe("Closure")
            expect(ctx.callFunction("get_class", listOf(PhpLiteralCell(gen))).toPhpString()).toBe("Generator")
            expect(ctx.callFunction("get_class", listOf(PhpLiteralCell(fiber))).toPhpString()).toBe("Fiber")
            expect(ctx.callFunction("get_class", listOf(PhpLiteralCell(enumCase))).toPhpString()).toBe("App\\VarEnum")
            expect(try { ctx.callFunction("get_class", listOf(PhpLiteralCell(PhpValue.PhpInt.ONE))); false } catch (_: PhpTypeError) { true }).toBe(true)

            expect(ctx.callFunction("get_parent_class", listOf(PhpLiteralCell(PhpValue.PhpString.fromString("App\\VarChild")))).toPhpString()).toBe("App\\VarParent")
            expect(ctx.callFunction("get_parent_class", listOf(PhpLiteralCell(PhpValue.PhpInt.ONE)))).toBe(PhpValue.PhpBool.FALSE)
            expect(ctx.callFunction("is_a", listOf(PhpLiteralCell(enumCase), PhpLiteralCell(PhpValue.PhpString.fromString("App\\VarEnum")))).isTruthy()).toBe(true)
            expect(ctx.callFunction("is_a", listOf(PhpLiteralCell(PhpValue.PhpInt.ONE), PhpLiteralCell(PhpValue.PhpString.fromString("stdClass")))).isTruthy()).toBe(false)
            expect(ctx.callFunction("is_subclass_of", listOf(PhpLiteralCell(PhpValue.PhpString.fromString("App\\VarChild")), PhpLiteralCell(PhpValue.PhpString.fromString("App\\VarParent")))).isTruthy()).toBe(true)
            expect(ctx.callFunction("is_subclass_of", listOf(PhpLiteralCell(PhpValue.PhpString.fromString("App\\NoSuchCls")), PhpLiteralCell(PhpValue.PhpString.fromString("App\\VarParent")))).isTruthy()).toBe(false)
            expect(try { ctx.callFunction("get_object_vars", listOf(PhpLiteralCell(PhpValue.PhpInt.ONE))); false } catch (_: PhpTypeError) { true }).toBe(true)
            expect((ctx.callFunction("get_class_methods", listOf(PhpLiteralCell(PhpValue.PhpString.fromString("App\\VarChild")))) as PhpValue.PhpArray).size).toBe(1)
            expect(ctx.callFunction("get_class_methods", listOf(PhpLiteralCell(PhpValue.PhpInt.ONE)))).toBe(PhpValue.PhpNull)
            expect(ctx.callFunction("get_class_vars", listOf(PhpLiteralCell(PhpValue.PhpString.fromString("App\\NoSuchCls"))))).toBe(PhpValue.PhpBool.FALSE)

            // uniqid, intval, putenv(""), compact, extract modes
            expect(ctx.callFunction("uniqid", listOf(PhpLiteralCell(PhpValue.PhpString.fromString("u_")), PhpLiteralCell(PhpValue.PhpBool.FALSE))).toPhpString().startsWith("u_")).toBe(true)
            expect(ctx.callFunction("intval", listOf(PhpLiteralCell(PhpValue.PhpFloat(9.8)))).toPhpInt()).toBe(9L)
            expect(ctx.callFunction("putenv", listOf(PhpLiteralCell(PhpValue.PhpString.EMPTY)))).toBe(PhpValue.PhpBool.FALSE)

            ctx.pushScope("vars_scope")
            ctx.setVar("ex", PhpValue.PhpString.fromString("orig"))
            val comp = ctx.callFunction("compact", listOf(PhpLiteralCell(PhpValue.PhpString.fromString("ex")), PhpLiteralCell(PhpValue.PhpInt.ONE))) as PhpValue.PhpArray
            expect(comp["ex"]?.toPhpString()).toBe("orig")
            val exArr = PhpValue.PhpArray.assocOf("ex" to PhpValue.PhpString.fromString("v1"), "fresh" to PhpValue.PhpString.fromString("v2"), "bad-name" to PhpValue.PhpInt.of(9))
            expect(ctx.callFunction("extract", listOf(PhpLiteralCell(exArr), PhpLiteralCell(PhpValue.PhpInt.of(VariablesStdlib.EXTR_SKIP.toLong())))).toPhpInt()).toBe(1L)
            expect(ctx.callFunction("extract", listOf(PhpLiteralCell(exArr), PhpLiteralCell(PhpValue.PhpInt.of(VariablesStdlib.EXTR_PREFIX_ALL.toLong())), PhpLiteralCell(PhpValue.PhpString.EMPTY))).toPhpInt()).toBe(2L)
            expect(ctx.callFunction("extract", listOf(PhpLiteralCell(exArr), PhpLiteralCell(PhpValue.PhpInt.of(VariablesStdlib.EXTR_PREFIX_ALL.toLong())), PhpLiteralCell(PhpValue.PhpString.fromString("p")))).toPhpInt()).toBe(2L)
            expect(ctx.callFunction("extract", listOf(PhpLiteralCell(exArr), PhpLiteralCell(PhpValue.PhpInt.of(VariablesStdlib.EXTR_PREFIX_INVALID.toLong())), PhpLiteralCell(PhpValue.PhpString.fromString("inv")))).toPhpInt()).toBe(2L)
            expect(ctx.callFunction("extract", listOf(PhpLiteralCell(exArr), PhpLiteralCell(PhpValue.PhpInt.of(VariablesStdlib.EXTR_IF_EXISTS.toLong())))).toPhpInt()).toBe(2L)
            expect(ctx.callFunction("extract", listOf(PhpLiteralCell(exArr), PhpLiteralCell(PhpValue.PhpInt.of(VariablesStdlib.EXTR_PREFIX_IF_EXISTS.toLong())), PhpLiteralCell(PhpValue.PhpString.fromString("pe")))).toPhpInt()).toBe(2L)
            ctx.popScope()

            // serialize error paths + unserialize malformed/incomplete cases
            expect(try { ctx.callFunction("serialize", listOf(PhpLiteralCell(ctx.createObject("App\\BadSer")))); false } catch (_: PhpTypeError) { true }).toBe(true)
            expect(ctx.callFunction("serialize", listOf(PhpLiteralCell(ctx.createObject("App\\BadSleep")))).toPhpString().contains("BadSleep")).toBe(true)
            expect(VariablesStdlib.unserializeValue(null, PhpValue.PhpString.fromString("O:3:\"Foo\":0:{}"), PhpValue.PhpArray.assocOf("allowed_classes" to PhpValue.PhpBool.FALSE)) is PhpValue.PhpObject).toBe(true)
            expect(VariablesStdlib.unserializeValue(ctx, PhpValue.PhpInt.of(123))).toBe(PhpValue.PhpBool.FALSE)
            val badPayloads = listOf(
                "O:3:\"Foo\":1000000:{}",
                "O:8:\"stdClass\":1:{a:0:{};i:1;}",
                "C:3:\"Foo\":100:{x}",
                "E:5:\"NoSep\";",
                "E:12:\"App\\NoEnum:X\";",
                "E:16:\"App\\VarEnum:MISS\";",
                "r:999;",
                "z:1;",
                "a:1:{b:1;i:2;}",
                "s:-1:\"\";",
                "i:123",
                "i;1;"
            )
            for (bad in badPayloads) {
                expect(ctx.callFunction("unserialize", listOf(PhpLiteralCell(PhpValue.PhpString.fromString(bad))))).toBe(PhpValue.PhpBool.FALSE)
            }

            // VariablesStdlib astOptimizers
            val optCtx = PhpOptimizationContext(engine.toCompileConfig())
            expect(ctx.functions["is_array"]?.astOptimizer?.optimize(optCtx, listOf(PhpCompileTimeValue.IntVal(1L)))).toEqual(PhpOptResult.Value(PhpCompileTimeValue.BoolVal(false)))
            expect(ctx.functions["is_bool"]?.astOptimizer?.optimize(optCtx, listOf(PhpCompileTimeValue.BoolVal(true)))).toEqual(PhpOptResult.Value(PhpCompileTimeValue.BoolVal(true)))
            expect(ctx.functions["is_float"]?.astOptimizer?.optimize(optCtx, listOf(PhpCompileTimeValue.FloatVal(1.5)))).toEqual(PhpOptResult.Value(PhpCompileTimeValue.BoolVal(true)))
            expect(ctx.functions["is_int"]?.astOptimizer?.optimize(optCtx, listOf(PhpCompileTimeValue.IntVal(1L)))).toEqual(PhpOptResult.Value(PhpCompileTimeValue.BoolVal(true)))
            expect(ctx.functions["is_null"]?.astOptimizer?.optimize(optCtx, listOf(PhpCompileTimeValue.NullVal))).toEqual(PhpOptResult.Value(PhpCompileTimeValue.BoolVal(true)))
            expect(ctx.functions["is_numeric"]?.astOptimizer?.optimize(optCtx, listOf(PhpCompileTimeValue.BoolVal(true)))).toEqual(PhpOptResult.Value(PhpCompileTimeValue.BoolVal(false)))
            expect(ctx.functions["is_scalar"]?.astOptimizer?.optimize(optCtx, listOf(PhpCompileTimeValue.StrVal("hi")))).toEqual(PhpOptResult.Value(PhpCompileTimeValue.BoolVal(true)))
            expect(ctx.functions["is_scalar"]?.astOptimizer?.optimize(optCtx, listOf(PhpCompileTimeValue.NullVal))).toEqual(PhpOptResult.Value(PhpCompileTimeValue.BoolVal(false)))
            expect(ctx.functions["is_string"]?.astOptimizer?.optimize(optCtx, listOf(PhpCompileTimeValue.StrVal("hi")))).toEqual(PhpOptResult.Value(PhpCompileTimeValue.BoolVal(true)))
        }
    }
}

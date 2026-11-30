package com.nexustools.kphp.extensions.pcre

import com.nexustools.knode.jest.dsl.JestSuite
import com.nexustools.knode.jest.dsl.JestSuiteNode
import com.nexustools.knode.jest.dsl.expect
import com.nexustools.knode.jest.dsl.jestSuite
import com.nexustools.kphp.runtime.PhpEngine
import com.nexustools.kphp.runtime.PhpLiteralCell
import com.nexustools.kphp.runtime.PhpValue
import com.nexustools.kphp.runtime.PhpVariableCell

@JestSuite
val pcreExtensionTestSuite: JestSuiteNode = jestSuite("PcreExtensionSuite") {
    describe("Pure-Kotlin PCRE compiler, lookarounds, backreferences, and modifiers") {
        it("matches delimiters, named groups, backreferences, lookaheads/lookbehinds, and flags") {
            val engine = PhpEngine(extensions = listOf(PcreExtension()))
            val ctx = engine.createContext()

            val matchesCell = PhpVariableCell(PhpValue.PhpNull)
            val ok = ctx.callFunction(
                "preg_match",
                listOf(
                    PhpLiteralCell(PhpValue.PhpString.fromString("#(?P<word>\\w+)\\s+\\1#i")),
                    PhpLiteralCell(PhpValue.PhpString.fromString("Hello hello world")),
                    matchesCell
                )
            )
            expect(ok.toPhpInt()).toBe(1L)
            val m = matchesCell.get() as PhpValue.PhpArray
            expect(m[0L]?.toPhpString()).toBe("Hello hello")
            expect(m["word"]?.toPhpString()).toBe("Hello")
            expect(m[1L]?.toPhpString()).toBe("Hello")

            // Variable-length positive lookbehind + negative lookahead
            val lbMatches = PhpVariableCell(PhpValue.PhpNull)
            val lbRes = ctx.callFunction(
                "preg_match",
                listOf(
                    PhpLiteralCell(PhpValue.PhpString.fromString("~(?<=id:\\s{1,3})(\\d++)(?!px)~")),
                    PhpLiteralCell(PhpValue.PhpString.fromString("id:  12px id:  456;")),
                    lbMatches
                )
            )
            expect(lbRes.toPhpInt()).toBe(1L)
            expect((lbMatches.get() as PhpValue.PhpArray)[1L]?.toPhpString()).toBe("456")

            // Extended /x mode with comments + ungreedy U flag + UTF-8 u flag
            val xMatches = PhpVariableCell(PhpValue.PhpNull)
            val xRes = ctx.callFunction(
                "preg_match",
                listOf(
                    PhpLiteralCell(PhpValue.PhpString.fromString("/ <tag> .* <\\/tag> # match shortest \n /xUs")),
                    PhpLiteralCell(PhpValue.PhpString.fromString("<tag>one\n</tag><tag>two</tag>")),
                    xMatches
                )
            )
            expect(xRes.toPhpInt()).toBe(1L)
            expect((xMatches.get() as PhpValue.PhpArray)[0L]?.toPhpString()).toBe("<tag>one\n</tag>")
        }

        it("supports preg_match_all, preg_replace, preg_replace_callback, preg_split, preg_grep, and preg_quote") {
            val engine = PhpEngine(extensions = listOf(PcreExtension()))
            val ctx = engine.createContext()

            val allCell = PhpVariableCell(PhpValue.PhpNull)
            val count = ctx.callFunction(
                "preg_match_all",
                listOf(
                    PhpLiteralCell(PhpValue.PhpString.fromString("/([a-z]+)=(\\d+)/")),
                    PhpLiteralCell(PhpValue.PhpString.fromString("a=1 b=22 c=333")),
                    allCell,
                    PhpLiteralCell(PhpValue.PhpInt((PcreExtension.PREG_SET_ORDER or PcreExtension.PREG_OFFSET_CAPTURE).toLong()))
                )
            )
            expect(count.toPhpInt()).toBe(3L)
            val setArr = allCell.get() as PhpValue.PhpArray
            val secondMatch = setArr[1L] as PhpValue.PhpArray
            expect((secondMatch[1L] as PhpValue.PhpArray)[0L]?.toPhpString()).toBe("b")
            expect((secondMatch[1L] as PhpValue.PhpArray)[1L]?.toPhpInt()).toBe(4L)

            val replaced = ctx.callFunction(
                "preg_replace",
                listOf(
                    PhpLiteralCell(PhpValue.PhpString.fromString("/(\\w+)=(\\d+)/")),
                    PhpLiteralCell(PhpValue.PhpString.fromString("$2:$1")),
                    PhpLiteralCell(PhpValue.PhpString.fromString("x=10 y=20"))
                )
            ).toPhpString()
            expect(replaced).toBe("10:x 20:y")

            val cbReplaced = ctx.callFunction(
                "preg_replace_callback",
                listOf(
                    PhpLiteralCell(PhpValue.PhpString.fromString("/\\b(\\w+)/")),
                    PhpLiteralCell(PhpValue.PhpClosure { _, args ->
                        val cap = args[0].get() as PhpValue.PhpArray
                        PhpValue.PhpString.fromString(cap[1L]!!.toPhpString().uppercase())
                    }),
                    PhpLiteralCell(PhpValue.PhpString.fromString("hello world"))
                )
            ).toPhpString()
            expect(cbReplaced).toBe("HELLO WORLD")

            val split = ctx.callFunction(
                "preg_split",
                listOf(
                    PhpLiteralCell(PhpValue.PhpString.fromString("/([,\\s]+)/")),
                    PhpLiteralCell(PhpValue.PhpString.fromString("a, b  c")),
                    PhpLiteralCell(PhpValue.PhpInt(-1L)),
                    PhpLiteralCell(PhpValue.PhpInt((PcreExtension.PREG_SPLIT_NO_EMPTY or PcreExtension.PREG_SPLIT_DELIM_CAPTURE).toLong()))
                )
            ) as PhpValue.PhpArray
            expect(split.values().map { it.toPhpString() }).toEqual(listOf("a", ", ", "b", "  ", "c"))

            val grepped = ctx.callFunction(
                "preg_grep",
                listOf(
                    PhpLiteralCell(PhpValue.PhpString.fromString("/^app_/")),
                    PhpLiteralCell(PhpValue.PhpArray.listOf(
                        PhpValue.PhpString.fromString("app_one"),
                        PhpValue.PhpString.fromString("sys_two"),
                        PhpValue.PhpString.fromString("app_three")
                    ))
                )
            ) as PhpValue.PhpArray
            expect(grepped.values().map { it.toPhpString() }).toEqual(listOf("app_one", "app_three"))

            expect(
                ctx.callFunction(
                    "preg_quote",
                    listOf(PhpLiteralCell(PhpValue.PhpString.fromString("a/b+c?")), PhpLiteralCell(PhpValue.PhpString.fromString("/")))
                ).toPhpString()
            ).toBe("a\\/b\\+c\\?")
        }
    }
}

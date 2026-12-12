package com.nexustools.kphp.extensions.mbstring

import com.nexustools.knode.jest.dsl.JestSuite
import com.nexustools.knode.jest.dsl.JestSuiteNode
import com.nexustools.knode.jest.dsl.expect
import com.nexustools.knode.jest.dsl.jestSuite
import com.nexustools.kphp.runtime.PhpEngine
import com.nexustools.kphp.runtime.PhpLiteralCell
import com.nexustools.kphp.runtime.PhpValue

@JestSuite
val mbstringExtensionTestSuite: JestSuiteNode = jestSuite("MbstringExtensionSuite") {
    describe("Multi-byte UTF-8, UTF-16, ISO-8859-1, and ASCII operations") {
        it("counts codepoints, slices with negative offsets, searches, and converts case") {
            val engine = PhpEngine(extensions = listOf(MbstringExtension()))
            val ctx = engine.createContext()

            val sample = PhpValue.PhpString.fromString("héllo 世界!")
            expect(ctx.callFunction("mb_strlen", listOf(PhpLiteralCell(sample))).toPhpInt()).toBe(9L)
            expect(ctx.callFunction("mb_substr", listOf(PhpLiteralCell(sample), PhpLiteralCell(PhpValue.PhpInt(6L)), PhpLiteralCell(PhpValue.PhpInt(2L)))).toPhpString()).toBe("世界")
            expect(ctx.callFunction("mb_substr", listOf(PhpLiteralCell(sample), PhpLiteralCell(PhpValue.PhpInt(-3L)), PhpLiteralCell(PhpValue.PhpInt(2L)))).toPhpString()).toBe("世界")
            expect(ctx.callFunction("mb_strpos", listOf(PhpLiteralCell(sample), PhpLiteralCell(PhpValue.PhpString.fromString("世")))).toPhpInt()).toBe(6L)
            expect(ctx.callFunction("mb_strrpos", listOf(PhpLiteralCell(PhpValue.PhpString.fromString("café café")), PhpLiteralCell(PhpValue.PhpString.fromString("café")))).toPhpInt()).toBe(5L)
            expect(ctx.callFunction("mb_strtoupper", listOf(PhpLiteralCell(PhpValue.PhpString.fromString("café")))).toPhpString()).toBe("CAFÉ")
            expect(ctx.callFunction("mb_strtolower", listOf(PhpLiteralCell(PhpValue.PhpString.fromString("CAFÉ")))).toPhpString()).toBe("café")
            expect(ctx.callFunction("mb_strwidth", listOf(PhpLiteralCell(PhpValue.PhpString.fromString("a界")))).toPhpInt()).toBe(3L)
        }

        it("validates, detects, converts encodings, cuts safely, and splits patterns") {
            val engine = PhpEngine(extensions = listOf(MbstringExtension()))
            val ctx = engine.createContext()

            val validUtf8 = PhpValue.PhpString.fromString("héllo")
            val invalidUtf8 = PhpValue.PhpString.fromBytes(byteArrayOf(0xFF.toByte(), 0xFE.toByte(), 0x41))
            expect(ctx.callFunction("mb_check_encoding", listOf(PhpLiteralCell(validUtf8), PhpLiteralCell(PhpValue.PhpString.fromString("UTF-8")))).isTruthy()).toBe(true)
            expect(ctx.callFunction("mb_check_encoding", listOf(PhpLiteralCell(invalidUtf8), PhpLiteralCell(PhpValue.PhpString.fromString("UTF-8")))).isTruthy()).toBe(false)
            expect(ctx.callFunction("mb_check_encoding", listOf(PhpLiteralCell(PhpValue.PhpString.fromString("abc")), PhpLiteralCell(PhpValue.PhpString.fromString("ASCII")))).isTruthy()).toBe(true)

            val utf16 = ctx.callFunction(
                "mb_convert_encoding",
                listOf(
                    PhpLiteralCell(PhpValue.PhpString.fromString("Aé")),
                    PhpLiteralCell(PhpValue.PhpString.fromString("UTF-16LE")),
                    PhpLiteralCell(PhpValue.PhpString.fromString("UTF-8"))
                )
            ) as PhpValue.PhpString
            expect(utf16.asBytes().toList()).toEqual(listOf(0x41, 0x00, 0xE9.toByte(), 0x00))

            val backToUtf8 = ctx.callFunction(
                "mb_convert_encoding",
                listOf(
                    PhpLiteralCell(utf16),
                    PhpLiteralCell(PhpValue.PhpString.fromString("UTF-8")),
                    PhpLiteralCell(PhpValue.PhpString.fromString("UTF-16LE"))
                )
            ).toPhpString()
            expect(backToUtf8).toBe("Aé")

            // mb_strcut cuts without splitting multi-byte UTF-8 sequence ("é" is 2 bytes: C3 A9)
            val cut = ctx.callFunction(
                "mb_strcut",
                listOf(
                    PhpLiteralCell(PhpValue.PhpString.fromString("aéb")),
                    PhpLiteralCell(PhpValue.PhpInt(0L)),
                    PhpLiteralCell(PhpValue.PhpInt(2L))
                )
            ).toPhpString()
            expect(cut).toBe("a")

            val parts = ctx.callFunction(
                "mb_split",
                listOf(PhpLiteralCell(PhpValue.PhpString.fromString("\\s+")), PhpLiteralCell(PhpValue.PhpString.fromString("one  two\tthree")))
            ) as PhpValue.PhpArray
            expect(parts.values().map { it.toPhpString() }).toEqual(listOf("one", "two", "three"))
        }
    }
}

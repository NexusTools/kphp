package com.nexustools.kphp.extensions.mbstring

import com.nexustools.knode.jest.dsl.JestSuite
import com.nexustools.knode.jest.dsl.JestSuiteNode
import com.nexustools.knode.jest.dsl.expect
import com.nexustools.knode.jest.dsl.jestSuite
import com.nexustools.kphp.abi.KphpAbiValue
import com.nexustools.kphp.abi.KphpInMemoryExtensionRegistrar
import com.nexustools.kphp.runtime.PhpEngine
import com.nexustools.kphp.runtime.PhpLiteralCell
import com.nexustools.kphp.runtime.PhpValue

@JestSuite
val mbstringCoverageClosureSuite: JestSuiteNode = jestSuite("MbstringCoverageClosureSuite") {
    describe("MbstringCodec encodings, BOMs, HTML entities, case folding, strcut, strimwidth, and mb_split") {
        it("exercises ASCII, ISO-8859-1, Windows-1252, UTF-16LE/BE/BOM, HTML-ENTITIES, and UTF-8 error replacement") {
            val engine = PhpEngine(extensions = listOf(MbstringExtension()))
            val ctx = engine.createContext()

            // Internal & regex encoding get/set & invalid rejection
            expect(ctx.callFunction("mb_internal_encoding").toPhpString()).toBe("UTF-8")
            expect(ctx.callFunction("mb_internal_encoding", listOf(PhpLiteralCell(PhpValue.PhpString.fromString("ISO-8859-1"))))).toBe(PhpValue.PhpBool.TRUE)
            expect(ctx.callFunction("mb_internal_encoding").toPhpString()).toBe("ISO-8859-1")
            expect(ctx.callFunction("mb_internal_encoding", listOf(PhpLiteralCell(PhpValue.PhpString.fromString("NO-SUCH-ENC"))))).toBe(PhpValue.PhpBool.FALSE)
            expect(ctx.callFunction("mb_internal_encoding", listOf(PhpLiteralCell(PhpValue.PhpString.fromString("UTF-8"))))).toBe(PhpValue.PhpBool.TRUE)

            expect(ctx.callFunction("mb_regex_encoding").toPhpString()).toBe("UTF-8")
            expect(ctx.callFunction("mb_regex_encoding", listOf(PhpLiteralCell(PhpValue.PhpString.fromString("ASCII"))))).toBe(PhpValue.PhpBool.TRUE)
            expect(ctx.callFunction("mb_regex_encoding").toPhpString()).toBe("ASCII")
            expect((ctx.callFunction("mb_list_encodings") as PhpValue.PhpArray).size).toBe(8)

            // Conversions across all supported encodings (including array recursive conversion & auto detection)
            val utf8Sample = "€é😀"
            val winBytes = MbstringCodec.convertEncoding(utf8Sample.encodeToByteArray(), "Windows-1252", "UTF-8")
            expect(winBytes[0].toInt() and 0xFF).toBe(0x80)
            expect(winBytes[1].toInt() and 0xFF).toBe(0xE9)
            expect(winBytes[2].toInt() and 0xFF).toBe('?'.code)
            expect(MbstringCodec.decodeCodePoints(byteArrayOf(0x80.toByte()), "Windows-1252")[0]).toBe(0x20AC)

            val utf16Le = MbstringCodec.convertEncoding("A😀".encodeToByteArray(), "UTF-16LE", "UTF-8")
            val utf16LeWithBom = byteArrayOf(0xFF.toByte(), 0xFE.toByte()) + utf16Le
            val utf16BeWithBom = byteArrayOf(0xFE.toByte(), 0xFF.toByte()) + MbstringCodec.convertEncoding("A😀".encodeToByteArray(), "UTF-16BE", "UTF-8")
            expect(MbstringCodec.decodeCodePoints(utf16LeWithBom, "UTF-16").toList()).toEqual(listOf('A'.code, 0x1F600))
            expect(MbstringCodec.decodeCodePoints(utf16BeWithBom, "UTF-16").toList()).toEqual(listOf('A'.code, 0x1F600))
            expect(MbstringCodec.checkEncoding(utf16Le, "UTF-16LE")).toBe(true)
            expect(MbstringCodec.checkEncoding(byteArrayOf(0x00, 0xD8.toByte()), "UTF-16LE")).toBe(false)
            expect(MbstringCodec.checkEncoding(byteArrayOf(0x01), "UTF-16BE")).toBe(false)
            expect(MbstringCodec.checkEncoding(byteArrayOf(0x41), "UNKNOWN")).toBe(false)

            // HTML-ENTITIES decode & encode
            val htmlBytes = MbstringCodec.convertEncoding("a&amp;&lt;&gt;&quot;&apos;&nbsp;&#65;&#x1F600;".encodeToByteArray(), "UTF-8", "HTML-ENTITIES")
            expect(htmlBytes.decodeToString()).toBe("a&<>\"'\u00A0A😀")
            val toHtml = MbstringCodec.convertEncoding("aé😀".encodeToByteArray(), "HTML-ENTITIES", "UTF-8").decodeToString()
            expect(toHtml).toBe("a&#233;&#128512;")

            // Recursive mb_convert_encoding on array + auto fromEncoding
            val arrIn = PhpValue.PhpArray.assocOf(
                "k" to PhpValue.PhpString.fromString("hello"),
                "latin" to PhpValue.PhpString.fromBytes(byteArrayOf(0xE9.toByte()))
            )
            val arrOut = ctx.callFunction("mb_convert_encoding", listOf(
                PhpLiteralCell(arrIn),
                PhpLiteralCell(PhpValue.PhpString.fromString("UTF-8")),
                PhpLiteralCell(PhpValue.PhpArray.listOf(PhpValue.PhpString.fromString("auto")))
            )) as PhpValue.PhpArray
            expect(arrOut["latin"]?.toPhpString()).toBe("é")

            // mb_detect_encoding strict vs non-strict + comma list + array list
            val badUtf8 = PhpValue.PhpString.fromBytes(byteArrayOf(0xFF.toByte()))
            expect(ctx.callFunction("mb_detect_encoding", listOf(PhpLiteralCell(badUtf8), PhpLiteralCell(PhpValue.PhpString.fromString("ASCII, UTF-8")), PhpLiteralCell(PhpValue.PhpBool.TRUE)))).toBe(PhpValue.PhpBool.FALSE)
            expect(ctx.callFunction("mb_detect_encoding", listOf(PhpLiteralCell(badUtf8), PhpLiteralCell(PhpValue.PhpArray.listOf(PhpValue.PhpString.fromString("ASCII"))), PhpLiteralCell(PhpValue.PhpBool.FALSE))).toPhpString()).toBe("ASCII")

            // mb_check_encoding on array & null
            expect(ctx.callFunction("mb_check_encoding")).toBe(PhpValue.PhpBool.TRUE)
            expect(ctx.callFunction("mb_check_encoding", listOf(PhpLiteralCell(PhpValue.PhpArray.listOf(PhpValue.PhpString.fromString("ok"), badUtf8)), PhpLiteralCell(PhpValue.PhpString.fromString("UTF-8"))))).toBe(PhpValue.PhpBool.FALSE)

            // mb_strcut across UTF-8, UTF-16, ASCII, negative start/length
            expect(ctx.callFunction("mb_strcut", listOf(PhpLiteralCell(PhpValue.PhpString.fromString("a😀b")), PhpLiteralCell(PhpValue.PhpInt(2L)), PhpLiteralCell(PhpValue.PhpInt(4L)))).toPhpString()).toBe("😀")
            expect(ctx.callFunction("mb_strcut", listOf(PhpLiteralCell(PhpValue.PhpString.fromString("a😀b")), PhpLiteralCell(PhpValue.PhpInt(0L)), PhpLiteralCell(PhpValue.PhpInt(4L)))).toPhpString()).toBe("a")
            expect(ctx.callFunction("mb_strcut", listOf(PhpLiteralCell(PhpValue.PhpString.fromBytes(utf16Le)), PhpLiteralCell(PhpValue.PhpInt(1L)), PhpLiteralCell(PhpValue.PhpInt(-1L)), PhpLiteralCell(PhpValue.PhpString.fromString("UTF-16LE")))) as PhpValue.PhpString).toBeNotNull()
            expect(ctx.callFunction("mb_strcut", listOf(PhpLiteralCell(PhpValue.PhpString.fromString("abcdef")), PhpLiteralCell(PhpValue.PhpInt(-3L)), PhpLiteralCell(PhpValue.PhpInt(2L)), PhpLiteralCell(PhpValue.PhpString.fromString("ASCII")))).toPhpString()).toBe("de")

            // mb_convert_case TITLE & FOLD + mb_substr negative
            expect(ctx.callFunction("mb_convert_case", listOf(PhpLiteralCell(PhpValue.PhpString.fromString("hELLO wORLD-test")), PhpLiteralCell(PhpValue.PhpInt(MbstringCodec.MB_CASE_TITLE.toLong())))).toPhpString()).toBe("Hello World-Test")
            expect(ctx.callFunction("mb_convert_case", listOf(PhpLiteralCell(PhpValue.PhpString.fromString("AbC")), PhpLiteralCell(PhpValue.PhpInt(MbstringCodec.MB_CASE_FOLD.toLong())))).toPhpString()).toBe("abc")
            expect(ctx.callFunction("mb_substr", listOf(PhpLiteralCell(PhpValue.PhpString.fromString("abcde")), PhpLiteralCell(PhpValue.PhpInt(-3L)), PhpLiteralCell(PhpValue.PhpInt(-1L)))).toPhpString()).toBe("cd")

            // mb_strwidth & mb_strimwidth (East Asian wide + control char + marker)
            expect(ctx.callFunction("mb_strwidth", listOf(PhpLiteralCell(PhpValue.PhpString.fromString("\t日本語a")))).toPhpInt()).toBe(7L)
            expect(ctx.callFunction("mb_strimwidth", listOf(
                PhpLiteralCell(PhpValue.PhpString.fromString("Hello日本語World")),
                PhpLiteralCell(PhpValue.PhpInt(0L)),
                PhpLiteralCell(PhpValue.PhpInt(8L)),
                PhpLiteralCell(PhpValue.PhpString.fromString("..."))
            )).toPhpString()).toBe("Hello...")
            expect(ctx.callFunction("mb_strimwidth", listOf(
                PhpLiteralCell(PhpValue.PhpString.fromString("abc")),
                PhpLiteralCell(PhpValue.PhpInt(-2L)),
                PhpLiteralCell(PhpValue.PhpInt(10L)),
                PhpLiteralCell(PhpValue.PhpString.fromString("..."))
            )).toPhpString()).toBe("bc")

            // mb_strpos / mb_strrpos / mb_stripos / mb_strripos / mb_substr_count
            expect(ctx.callFunction("mb_stripos", listOf(PhpLiteralCell(PhpValue.PhpString.fromString("Hello HELLO")), PhpLiteralCell(PhpValue.PhpString.fromString("hello")), PhpLiteralCell(PhpValue.PhpInt(2L)))).toPhpInt()).toBe(6L)
            expect(ctx.callFunction("mb_strripos", listOf(PhpLiteralCell(PhpValue.PhpString.fromString("Hello HELLO")), PhpLiteralCell(PhpValue.PhpString.fromString("hello")))).toPhpInt()).toBe(6L)
            expect(ctx.callFunction("mb_strrpos", listOf(PhpLiteralCell(PhpValue.PhpString.fromString("ababa")), PhpLiteralCell(PhpValue.PhpString.fromString("ba")), PhpLiteralCell(PhpValue.PhpInt(-2L)))).toPhpInt()).toBe(3L)
            expect(ctx.callFunction("mb_strpos", listOf(PhpLiteralCell(PhpValue.PhpString.fromString("abc")), PhpLiteralCell(PhpValue.PhpString.fromString("z"))))).toBe(PhpValue.PhpBool.FALSE)
            expect(ctx.callFunction("mb_substr_count", listOf(PhpLiteralCell(PhpValue.PhpString.fromString("banana")), PhpLiteralCell(PhpValue.PhpString.fromString("na")))).toPhpInt()).toBe(2L)
            expect(ctx.callFunction("mb_substr_count", listOf(PhpLiteralCell(PhpValue.PhpString.fromString("banana")), PhpLiteralCell(PhpValue.PhpString.EMPTY))).toPhpInt()).toBe(0L)

            // mb_split + invalid regex + mb_ord + mb_chr
            val parts = ctx.callFunction("mb_split", listOf(
                PhpLiteralCell(PhpValue.PhpString.fromString("[,;]+")),
                PhpLiteralCell(PhpValue.PhpString.fromString("a,b;c,d")),
                PhpLiteralCell(PhpValue.PhpInt(3L))
            )) as PhpValue.PhpArray
            expect(parts.size).toBe(3)
            expect(parts[2L]?.toPhpString()).toBe("c,d")
            expect(ctx.callFunction("mb_split", listOf(PhpLiteralCell(PhpValue.PhpString.fromString("[unclosed")), PhpLiteralCell(PhpValue.PhpString.fromString("a"))))).toBe(PhpValue.PhpBool.FALSE)

            expect(ctx.callFunction("mb_ord", listOf(PhpLiteralCell(PhpValue.PhpString.EMPTY)))).toBe(PhpValue.PhpBool.FALSE)
            expect(ctx.callFunction("mb_ord", listOf(PhpLiteralCell(PhpValue.PhpString.fromString("😀")))).toPhpInt()).toBe(0x1F600L)
            expect(ctx.callFunction("mb_chr", listOf(PhpLiteralCell(PhpValue.PhpInt(-1L))))).toBe(PhpValue.PhpBool.FALSE)
            expect(ctx.callFunction("mb_chr", listOf(PhpLiteralCell(PhpValue.PhpInt(0x1F600L)))).toPhpString()).toBe("😀")

            ctx.close()
            engine.close()
        }

        it("registers cleanly in KphpInMemoryExtensionRegistrar") {
            val reg = KphpInMemoryExtensionRegistrar()
            MbstringExtension().register(reg)
            expect(reg.invokeFunction("mb_strlen", listOf(KphpAbiValue.Str("café"))).asLong()).toBe(4L)
            reg.shutdown()
        }
    }
}

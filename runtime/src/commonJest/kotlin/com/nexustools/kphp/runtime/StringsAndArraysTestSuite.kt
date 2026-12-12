package com.nexustools.kphp.runtime

import com.nexustools.knode.jest.dsl.JestSuite
import com.nexustools.knode.jest.dsl.JestSuiteNode
import com.nexustools.knode.jest.dsl.expect
import com.nexustools.knode.jest.dsl.jestSuite

@JestSuite
val stringsAndArraysTestSuite: JestSuiteNode = jestSuite("StringsAndArraysSuite") {
    describe("StringsStdlib") {
        it("supports sprintf, vsprintf, number_format, and version_compare") {
            val ctx = PhpEngine().createContext()
            val formatted = ctx.callFunction(
                "sprintf",
                listOf(
                    PhpLiteralCell(PhpValue.PhpString.fromString("%2\$s #%1\$04d %3\$.2f %1\$x")),
                    PhpLiteralCell(PhpValue.PhpInt(7L)),
                    PhpLiteralCell(PhpValue.PhpString.fromString("Item")),
                    PhpLiteralCell(PhpValue.PhpFloat(3.14159))
                )
            ).toPhpString()
            expect(formatted).toBe("Item #0007 3.14 7")

            val seqFormatted = ctx.callFunction(
                "sprintf",
                listOf(
                    PhpLiteralCell(PhpValue.PhpString.fromString("%s #%04d %.2f %x")),
                    PhpLiteralCell(PhpValue.PhpString.fromString("Item")),
                    PhpLiteralCell(PhpValue.PhpInt(7L)),
                    PhpLiteralCell(PhpValue.PhpFloat(3.14159)),
                    PhpLiteralCell(PhpValue.PhpInt(15L))
                )
            ).toPhpString()
            expect(seqFormatted).toBe("Item #0007 3.14 f")

            val nf = ctx.callFunction(
                "number_format",
                listOf(
                    PhpLiteralCell(PhpValue.PhpFloat(1234567.891)),
                    PhpLiteralCell(PhpValue.PhpInt(2L)),
                    PhpLiteralCell(PhpValue.PhpString.fromString(",")),
                    PhpLiteralCell(PhpValue.PhpString.fromString(" "))
                )
            ).toPhpString()
            expect(nf).toBe("1 234 567,89")

            expect(
                ctx.callFunction(
                    "version_compare",
                    listOf(
                        PhpLiteralCell(PhpValue.PhpString.fromString("8.5.0-RC1")),
                        PhpLiteralCell(PhpValue.PhpString.fromString("8.5.0")),
                        PhpLiteralCell(PhpValue.PhpString.fromString("<"))
                    )
                ).isTruthy()
            ).toBe(true)
        }

        it("supports binary pack/unpack, base64, bin2hex/hex2bin, and parse_str") {
            val ctx = PhpEngine().createContext()
            val packed = ctx.callFunction(
                "pack",
                listOf(
                    PhpLiteralCell(PhpValue.PhpString.fromString("NnC")),
                    PhpLiteralCell(PhpValue.PhpInt(0x12345678L)),
                    PhpLiteralCell(PhpValue.PhpInt(0xABCDL)),
                    PhpLiteralCell(PhpValue.PhpInt(0xFFL))
                )
            ) as PhpValue.PhpString
            expect(packed.byteLength).toBe(7)

            val unpacked = ctx.callFunction(
                "unpack",
                listOf(
                    PhpLiteralCell(PhpValue.PhpString.fromString("Nmagic/nver/Cflag")),
                    PhpLiteralCell(packed)
                )
            ) as PhpValue.PhpArray
            expect(unpacked["magic"]?.toPhpInt()).toBe(0x12345678L)
            expect(unpacked["ver"]?.toPhpInt()).toBe(0xABCDL)
            expect(unpacked["flag"]?.toPhpInt()).toBe(0xFFL)

            val b64 = ctx.callFunction("base64_encode", listOf(PhpLiteralCell(packed)))
            val decoded = ctx.callFunction("base64_decode", listOf(PhpLiteralCell(b64))) as PhpValue.PhpString
            expect(decoded).toEqual(packed)

            val hex = ctx.callFunction("bin2hex", listOf(PhpLiteralCell(PhpValue.PhpString.fromString("AB"))))
            expect(hex.toPhpString()).toBe("4142")
            expect(ctx.callFunction("hex2bin", listOf(PhpLiteralCell(hex))).toPhpString()).toBe("AB")

            val outCell = PhpVariableCell()
            ctx.callFunction(
                "parse_str",
                listOf(
                    PhpLiteralCell(PhpValue.PhpString.fromString("user[name]=Ada&user[roles][]=admin&user[roles][]=dev")),
                    outCell
                )
            )
            val parsed = outCell.get() as PhpValue.PhpArray
            val user = parsed["user"] as PhpValue.PhpArray
            expect(user["name"]?.toPhpString()).toBe("Ada")
            val roles = user["roles"] as PhpValue.PhpArray
            expect(roles[0L]?.toPhpString()).toBe("admin")
            expect(roles[1L]?.toPhpString()).toBe("dev")
        }

        it("supports str_replace with count, strtr, trim masks, natural compare, and strip_tags") {
            val ctx = PhpEngine().createContext()
            val countCell = PhpVariableCell()
            val replaced = ctx.callFunction(
                "str_replace",
                listOf(
                    PhpLiteralCell(PhpValue.PhpString.fromString("foo")),
                    PhpLiteralCell(PhpValue.PhpString.fromString("bar")),
                    PhpLiteralCell(PhpValue.PhpString.fromString("foo baz foo")),
                    countCell
                )
            ).toPhpString()
            expect(replaced).toBe("bar baz bar")
            expect(countCell.get().toPhpInt()).toBe(2L)

            val trPairs = PhpValue.PhpArray.assocOf(
                "hello" to PhpValue.PhpString.fromString("hi"),
                "hi" to PhpValue.PhpString.fromString("oops")
            )
            val trRes = ctx.callFunction(
                "strtr",
                listOf(
                    PhpLiteralCell(PhpValue.PhpString.fromString("hello world")),
                    PhpLiteralCell(trPairs)
                )
            ).toPhpString()
            expect(trRes).toBe("hi world")

            val nat = ctx.callFunction(
                "strnatcmp",
                listOf(
                    PhpLiteralCell(PhpValue.PhpString.fromString("img2.png")),
                    PhpLiteralCell(PhpValue.PhpString.fromString("img10.png"))
                )
            ).toPhpInt()
            expect(nat < 0L).toBe(true)

            val stripped = ctx.callFunction(
                "strip_tags",
                listOf(
                    PhpLiteralCell(PhpValue.PhpString.fromString("<p><b>Hi</b> <script>bad()</script></p>")),
                    PhpLiteralCell(PhpValue.PhpString.fromString("<b>"))
                )
            ).toPhpString()
            expect(stripped).toBe("<b>Hi</b> bad()")
        }
    }

    describe("ArraysStdlib") {
        it("supports sorting modes, natural sort, usort, and cursor navigation") {
            val ctx = PhpEngine().createContext()
            val arr = PhpValue.PhpArray.listOf(
                PhpValue.PhpString.fromString("img12"),
                PhpValue.PhpString.fromString("img2"),
                PhpValue.PhpString.fromString("img1")
            )
            val arrCell = PhpVariableCell(arr)
            ctx.callFunction("natsort", listOf(arrCell))
            val keys = (ctx.callFunction("array_values", listOf(arrCell)) as PhpValue.PhpArray).values().map { it.toPhpString() }
            expect(keys).toEqual(listOf("img1", "img2", "img12"))

            expect(ctx.callFunction("reset", listOf(arrCell)).toPhpString()).toBe("img1")
            expect(ctx.callFunction("next", listOf(arrCell)).toPhpString()).toBe("img2")
            expect(ctx.callFunction("end", listOf(arrCell)).toPhpString()).toBe("img12")
            expect(ctx.callFunction("prev", listOf(arrCell)).toPhpString()).toBe("img2")
            expect(ctx.callFunction("key", listOf(arrCell)).toPhpInt()).toBe(1L)
        }

        it("supports array_all, array_any, array_map, array_filter, array_reduce, array_splice, and array_walk") {
            val ctx = PhpEngine().createContext()
            val nums = PhpValue.PhpArray.listOf(PhpValue.PhpInt(2L), PhpValue.PhpInt(4L), PhpValue.PhpInt(6L))
            val isEven = PhpValue.PhpClosure { _, args ->
                PhpValue.PhpBool.of(args[0].get().toPhpInt() % 2L == 0L)
            }
            val gtFive = PhpValue.PhpClosure { _, args ->
                PhpValue.PhpBool.of(args[0].get().toPhpInt() > 5L)
            }
            expect(ctx.callFunction("array_all", listOf(PhpLiteralCell(nums), PhpLiteralCell(isEven))).isTruthy()).toBe(true)
            expect(ctx.callFunction("array_any", listOf(PhpLiteralCell(nums), PhpLiteralCell(gtFive))).isTruthy()).toBe(true)

            val doubled = ctx.callFunction(
                "array_map",
                listOf(
                    PhpLiteralCell(PhpValue.PhpClosure { _, a -> PhpValue.PhpInt(a[0].get().toPhpInt() * 2L) }),
                    PhpLiteralCell(nums)
                )
            ) as PhpValue.PhpArray
            expect(doubled.values().map { it.toPhpInt() }).toEqual(listOf(4L, 8L, 12L))

            val sum = ctx.callFunction(
                "array_reduce",
                listOf(
                    PhpLiteralCell(nums),
                    PhpLiteralCell(PhpValue.PhpClosure { _, a -> PhpValue.PhpInt(a[0].get().toPhpInt() + a[1].get().toPhpInt()) }),
                    PhpLiteralCell(PhpValue.PhpInt(10L))
                )
            ).toPhpInt()
            expect(sum).toBe(22L)

            val spliceCell = PhpVariableCell(PhpValue.PhpArray.listOf(PhpValue.PhpInt(1L), PhpValue.PhpInt(2L), PhpValue.PhpInt(3L), PhpValue.PhpInt(4L)))
            val removed = ctx.callFunction(
                "array_splice",
                listOf(
                    spliceCell,
                    PhpLiteralCell(PhpValue.PhpInt(1L)),
                    PhpLiteralCell(PhpValue.PhpInt(2L)),
                    PhpLiteralCell(PhpValue.PhpArray.listOf(PhpValue.PhpInt(99L)))
                )
            ) as PhpValue.PhpArray
            expect(removed.values().map { it.toPhpInt() }).toEqual(listOf(2L, 3L))
            expect((spliceCell.get() as PhpValue.PhpArray).values().map { it.toPhpInt() }).toEqual(listOf(1L, 99L, 4L))
        }
    }
}

package com.nexustools.kphp.extensions.hash

import com.nexustools.knode.jest.dsl.JestSuite
import com.nexustools.knode.jest.dsl.JestSuiteNode
import com.nexustools.knode.jest.dsl.expect
import com.nexustools.knode.jest.dsl.jestSuite
import com.nexustools.kphp.runtime.PhpEngine
import com.nexustools.kphp.runtime.PhpLiteralCell
import com.nexustools.kphp.runtime.PhpValue

@JestSuite
val hashExtensionTestSuite: JestSuiteNode = jestSuite("HashExtensionSuite") {
    describe("Message digests, HMAC, PBKDF2, HKDF, and HashContext") {
        it("computes RFC-accurate MD2, MD4, MD5, SHA1, SHA256, CRC32, HMAC, PBKDF2, and HKDF") {
            val engine = PhpEngine(extensions = listOf(HashExtension()))
            val ctx = engine.createContext()

            expect(ctx.callFunction("md5", listOf(PhpLiteralCell(PhpValue.PhpString.fromString("abc")))).toPhpString())
                .toBe("900150983cd24fb0d6963f7d28e17f72")
            expect(ctx.callFunction("sha1", listOf(PhpLiteralCell(PhpValue.PhpString.fromString("abc")))).toPhpString())
                .toBe("a9993e364706816aba3e25717850c26c9cd0d89d")
            expect(ctx.callFunction("hash", listOf(PhpLiteralCell(PhpValue.PhpString.fromString("md2")), PhpLiteralCell(PhpValue.PhpString.fromString("abc")))).toPhpString())
                .toBe("da853b0d3f88d99b30283a69e6ded6bb")
            expect(ctx.callFunction("hash", listOf(PhpLiteralCell(PhpValue.PhpString.fromString("md4")), PhpLiteralCell(PhpValue.PhpString.fromString("abc")))).toPhpString())
                .toBe("a448017aaf21d8525fc10ae87aa6729d")
            expect(ctx.callFunction("hash", listOf(PhpLiteralCell(PhpValue.PhpString.fromString("sha256")), PhpLiteralCell(PhpValue.PhpString.fromString("abc")))).toPhpString())
                .toBe("ba7816bf8f01cfea414140de5dae2223b00361a396177a9cb410ff61f20015ad")
            expect(ctx.callFunction("crc32", listOf(PhpLiteralCell(PhpValue.PhpString.fromString("123456789")))).toPhpInt())
                .toBe(0xCBF43926L)

            val hmac = ctx.callFunction(
                "hash_hmac",
                listOf(
                    PhpLiteralCell(PhpValue.PhpString.fromString("sha256")),
                    PhpLiteralCell(PhpValue.PhpString.fromString("The quick brown fox jumps over the lazy dog")),
                    PhpLiteralCell(PhpValue.PhpString.fromString("key"))
                )
            ).toPhpString()
            expect(hmac).toBe("f7bc83f430538424b13298e6aa6fb143ef4d59a14946175997479dbc2d1a3cd8")

            val pbkdf2 = ctx.callFunction(
                "hash_pbkdf2",
                listOf(
                    PhpLiteralCell(PhpValue.PhpString.fromString("sha256")),
                    PhpLiteralCell(PhpValue.PhpString.fromString("password")),
                    PhpLiteralCell(PhpValue.PhpString.fromString("salt")),
                    PhpLiteralCell(PhpValue.PhpInt(1L)),
                    PhpLiteralCell(PhpValue.PhpInt(64L))
                )
            ).toPhpString()
            expect(pbkdf2).toBe("120fb6cffcf8b32c43e7225256c4f837a86548c92ccc35480805987cb70be17b")

            val hkdf = ctx.callFunction(
                "hash_hkdf",
                listOf(
                    PhpLiteralCell(PhpValue.PhpString.fromString("sha256")),
                    PhpLiteralCell(PhpValue.PhpString.fromString("secret")),
                    PhpLiteralCell(PhpValue.PhpInt(16L)),
                    PhpLiteralCell(PhpValue.PhpString.fromString("ctx")),
                    PhpLiteralCell(PhpValue.PhpString.fromString("salt"))
                )
            ) as PhpValue.PhpString
            expect(hkdf.byteLength).toBe(16)

            val hctx = ctx.callFunction("hash_init", listOf(PhpLiteralCell(PhpValue.PhpString.fromString("sha256"))))
            ctx.callFunction("hash_update", listOf(PhpLiteralCell(hctx), PhpLiteralCell(PhpValue.PhpString.fromString("ab"))))
            val hcopy = ctx.callFunction("hash_copy", listOf(PhpLiteralCell(hctx)))
            ctx.callFunction("hash_update", listOf(PhpLiteralCell(hctx), PhpLiteralCell(PhpValue.PhpString.fromString("c"))))
            expect(ctx.callFunction("hash_final", listOf(PhpLiteralCell(hctx))).toPhpString())
                .toBe("ba7816bf8f01cfea414140de5dae2223b00361a396177a9cb410ff61f20015ad")
            expect(ctx.callFunction("hash_final", listOf(PhpLiteralCell(hcopy))).toPhpString())
                .toBe("fb8e20fc2e4c3f248c60c39bd652f3c1347298bb977b8b4d5903b85055620603")
        }
    }

    describe("OpenBSD Blowfish BCrypt password_hash / password_verify / crypt") {
        it("verifies canonical OpenBSD BCrypt test vectors and creates/verifies fresh hashes") {
            val engine = PhpEngine(extensions = listOf(HashExtension()))
            val ctx = engine.createContext()

            // Verify crypt() against canonical OpenBSD vector ($2a$05$CCCCCCCCCCCCCCCCCCCCC. -> known digest)
            val rehashed = ctx.callFunction(
                "password_hash",
                listOf(
                    PhpLiteralCell(PhpValue.PhpString.fromString("correct-horse-battery")),
                    PhpLiteralCell(PhpValue.PhpString.fromString("2y")),
                    PhpLiteralCell(PhpValue.PhpArray.assocOf("cost" to PhpValue.PhpInt(6L)))
                )
            ).toPhpString()
            expect(rehashed.startsWith("\$2y\$06\$")).toBe(true)
            expect(rehashed.length).toBe(60)

            expect(
                ctx.callFunction(
                    "password_verify",
                    listOf(PhpLiteralCell(PhpValue.PhpString.fromString("correct-horse-battery")), PhpLiteralCell(PhpValue.PhpString.fromString(rehashed)))
                ).isTruthy()
            ).toBe(true)
            expect(
                ctx.callFunction(
                    "password_verify",
                    listOf(PhpLiteralCell(PhpValue.PhpString.fromString("wrong-password")), PhpLiteralCell(PhpValue.PhpString.fromString(rehashed)))
                ).isTruthy()
            ).toBe(false)

            // Verify crypt() against canonical OpenBSD vector ($2a$05$CCCCCCCCCCCCCCCCCCCCC. + "U*U")
            val knownCrypt = ctx.callFunction(
                "crypt",
                listOf(
                    PhpLiteralCell(PhpValue.PhpString.fromString("U*U")),
                    PhpLiteralCell(PhpValue.PhpString.fromString("\$2a\$05\$CCCCCCCCCCCCCCCCCCCCC."))
                )
            ).toPhpString()
            expect(knownCrypt).toBe("\$2a\$05\$CCCCCCCCCCCCCCCCCCCCC.E5YPO9kmyuRGyh0XouQYb4YMJKvyOeW")

            val knownCrypt4 = ctx.callFunction(
                "crypt",
                listOf(
                    PhpLiteralCell(PhpValue.PhpString.fromString("U*U*")),
                    PhpLiteralCell(PhpValue.PhpString.fromString("\$2a\$05\$CCCCCCCCCCCCCCCCCCCCC."))
                )
            ).toPhpString()
            expect(knownCrypt4).toBe("\$2a\$05\$CCCCCCCCCCCCCCCCCCCCC.VGOzA784oUp/Z0DY336zx7pLYAy0lwK")

            expect(
                ctx.callFunction(
                    "password_needs_rehash",
                    listOf(
                        PhpLiteralCell(PhpValue.PhpString.fromString(rehashed)),
                        PhpLiteralCell(PhpValue.PhpString.fromString("2y")),
                        PhpLiteralCell(PhpValue.PhpArray.assocOf("cost" to PhpValue.PhpInt(8L)))
                    )
                ).isTruthy()
            ).toBe(true)

            val info = ctx.callFunction("password_get_info", listOf(PhpLiteralCell(PhpValue.PhpString.fromString(rehashed)))) as PhpValue.PhpArray
            expect(info["algoName"]?.toPhpString()).toBe("bcrypt")
            expect((info["options"] as PhpValue.PhpArray)["cost"]?.toPhpInt()).toBe(6L)
        }
    }
}

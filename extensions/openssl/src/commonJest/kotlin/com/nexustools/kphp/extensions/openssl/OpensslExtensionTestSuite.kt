package com.nexustools.kphp.extensions.openssl

import com.nexustools.knode.jest.dsl.JestSuite
import com.nexustools.knode.jest.dsl.JestSuiteNode
import com.nexustools.knode.jest.dsl.expect
import com.nexustools.knode.jest.dsl.jestSuite
import com.nexustools.kphp.runtime.PhpEngine
import com.nexustools.kphp.runtime.PhpLiteralCell
import com.nexustools.kphp.runtime.PhpValue
import com.nexustools.kphp.runtime.PhpVariableCell

@JestSuite
val opensslExtensionTestSuite: JestSuiteNode = jestSuite("OpensslExtensionSuite") {
    describe("Symmetric ciphers, digests, CSPRNG, RSA signing, and X.509 parsing") {
        it("encrypts and decrypts AES-256-CBC and AES-256-GCM with AAD and auth tags") {
            val engine = PhpEngine(extensions = listOf(OpensslExtension()))
            val ctx = engine.createContext()

            expect(ctx.callFunction("openssl_cipher_iv_length", listOf(PhpLiteralCell(PhpValue.PhpString.fromString("aes-256-cbc")))).toPhpInt()).toBe(16L)
            expect(ctx.callFunction("openssl_cipher_iv_length", listOf(PhpLiteralCell(PhpValue.PhpString.fromString("aes-256-gcm")))).toPhpInt()).toBe(12L)

            val strongRef = PhpVariableCell(PhpValue.PhpNull)
            val key = ctx.callFunction("openssl_random_pseudo_bytes", listOf(PhpLiteralCell(PhpValue.PhpInt(32L)), strongRef)) as PhpValue.PhpString
            expect(key.byteLength).toBe(32)
            expect(strongRef.get().isTruthy()).toBe(true)

            val ivCbc = ctx.callFunction("openssl_random_pseudo_bytes", listOf(PhpLiteralCell(PhpValue.PhpInt(16L))))
            val cipherText = ctx.callFunction(
                "openssl_encrypt",
                listOf(
                    PhpLiteralCell(PhpValue.PhpString.fromString("secret-message-cbc")),
                    PhpLiteralCell(PhpValue.PhpString.fromString("aes-256-cbc")),
                    PhpLiteralCell(key),
                    PhpLiteralCell(PhpValue.PhpInt(0L)),
                    PhpLiteralCell(ivCbc)
                )
            )
            val plainCbc = ctx.callFunction(
                "openssl_decrypt",
                listOf(
                    PhpLiteralCell(cipherText),
                    PhpLiteralCell(PhpValue.PhpString.fromString("aes-256-cbc")),
                    PhpLiteralCell(key),
                    PhpLiteralCell(PhpValue.PhpInt(0L)),
                    PhpLiteralCell(ivCbc)
                )
            ).toPhpString()
            expect(plainCbc).toBe("secret-message-cbc")

            val ivGcm = ctx.callFunction("openssl_random_pseudo_bytes", listOf(PhpLiteralCell(PhpValue.PhpInt(12L))))
            val tagRef = PhpVariableCell(PhpValue.PhpNull)
            val gcmEnc = ctx.callFunction(
                "openssl_encrypt",
                listOf(
                    PhpLiteralCell(PhpValue.PhpString.fromString("aead-payload")),
                    PhpLiteralCell(PhpValue.PhpString.fromString("aes-256-gcm")),
                    PhpLiteralCell(key),
                    PhpLiteralCell(PhpValue.PhpInt(OpensslExtension.OPENSSL_RAW_DATA.toLong())),
                    PhpLiteralCell(ivGcm),
                    tagRef,
                    PhpLiteralCell(PhpValue.PhpString.fromString("header-aad"))
                )
            )
            expect((tagRef.get() as PhpValue.PhpString).byteLength).toBe(16)
            val gcmDec = ctx.callFunction(
                "openssl_decrypt",
                listOf(
                    PhpLiteralCell(gcmEnc),
                    PhpLiteralCell(PhpValue.PhpString.fromString("aes-256-gcm")),
                    PhpLiteralCell(key),
                    PhpLiteralCell(PhpValue.PhpInt(OpensslExtension.OPENSSL_RAW_DATA.toLong())),
                    PhpLiteralCell(ivGcm),
                    PhpLiteralCell(tagRef.get()),
                    PhpLiteralCell(PhpValue.PhpString.fromString("header-aad"))
                )
            ).toPhpString()
            expect(gcmDec).toBe("aead-payload")
        }

        it("generates RSA keys, signs/verifies payloads, and parses X.509 DER certificates") {
            val engine = PhpEngine(extensions = listOf(OpensslExtension()))
            val ctx = engine.createContext()

            val pkey = ctx.callFunction(
                "openssl_pkey_new",
                listOf(PhpLiteralCell(PhpValue.PhpArray.assocOf(
                    "private_key_type" to PhpValue.PhpInt(OpensslExtension.OPENSSL_KEYTYPE_RSA.toLong()),
                    "private_key_bits" to PhpValue.PhpInt(2048L)
                )))
            )
            val pemOut = PhpVariableCell(PhpValue.PhpNull)
            expect(ctx.callFunction("openssl_pkey_export", listOf(PhpLiteralCell(pkey), pemOut)).isTruthy()).toBe(true)
            expect(pemOut.get().toPhpString()).toContain("BEGIN PRIVATE KEY")

            val details = ctx.callFunction("openssl_pkey_get_details", listOf(PhpLiteralCell(pkey))) as PhpValue.PhpArray
            val pubPem = details["key"]!!
            expect(pubPem.toPhpString()).toContain("BEGIN PUBLIC KEY")

            val sigCell = PhpVariableCell(PhpValue.PhpNull)
            val signed = ctx.callFunction(
                "openssl_sign",
                listOf(
                    PhpLiteralCell(PhpValue.PhpString.fromString("verify-this-data")),
                    sigCell,
                    PhpLiteralCell(pkey),
                    PhpLiteralCell(PhpValue.PhpInt(OpensslExtension.OPENSSL_ALGO_SHA256.toLong()))
                )
            )
            expect(signed.isTruthy()).toBe(true)
            val verified = ctx.callFunction(
                "openssl_verify",
                listOf(
                    PhpLiteralCell(PhpValue.PhpString.fromString("verify-this-data")),
                    PhpLiteralCell(sigCell.get()),
                    PhpLiteralCell(pubPem),
                    PhpLiteralCell(PhpValue.PhpInt(OpensslExtension.OPENSSL_ALGO_SHA256.toLong()))
                )
            )
            expect(verified.toPhpInt()).toBe(1L)

            // Minimal valid X.509 v3 DER certificate encoded cleanly for ASN.1 parser verification
            val derCert = buildTestDerCertificate()
            val parsed = ctx.callFunction("openssl_x509_parse", listOf(PhpLiteralCell(PhpValue.PhpString.fromBytes(derCert)))) as PhpValue.PhpArray
            expect((parsed["subject"] as PhpValue.PhpArray)["CN"]?.toPhpString()).toBe("kphp.local")
            expect((parsed["issuer"] as PhpValue.PhpArray)["O"]?.toPhpString()).toBe("NexusTools")
            expect(parsed["serialNumber"]?.toPhpString()).toBe("42")
            expect(parsed["signatureTypeSN"]?.toPhpString()).toBe("sha256WithRSAEncryption")
        }
    }
}

private fun derTlv(tag: Int, content: ByteArray): ByteArray {
    val lenBytes = if (content.size < 128) byteArrayOf(content.size.toByte())
    else byteArrayOf(0x81.toByte(), content.size.toByte())
    return byteArrayOf(tag.toByte()) + lenBytes + content
}

private fun buildTestDerCertificate(): ByteArray {
    // CN=kphp.local, O=NexusTools
    val oidO = byteArrayOf(0x55, 0x04, 0x0A)
    val oidCn = byteArrayOf(0x55, 0x04, 0x03)
    val rdnO = derTlv(0x31, derTlv(0x30, derTlv(0x06, oidO) + derTlv(0x0C, "NexusTools".encodeToByteArray())))
    val rdnCn = derTlv(0x31, derTlv(0x30, derTlv(0x06, oidCn) + derTlv(0x0C, "kphp.local".encodeToByteArray())))
    val name = derTlv(0x30, rdnO + rdnCn)
    val version = derTlv(0xA0, derTlv(0x02, byteArrayOf(2)))
    val serial = derTlv(0x02, byteArrayOf(42))
    val sha256RsaOid = byteArrayOf(0x2A, 0x86.toByte(), 0x48, 0x86.toByte(), 0xF7.toByte(), 0x0D, 0x01, 0x01, 0x0B)
    val sigAlg = derTlv(0x30, derTlv(0x06, sha256RsaOid) + derTlv(0x05, ByteArray(0)))
    val validity = derTlv(
        0x30,
        derTlv(0x17, "250101000000Z".encodeToByteArray()) +
            derTlv(0x17, "350101000000Z".encodeToByteArray())
    )
    val spki = derTlv(0x30, sigAlg + derTlv(0x03, byteArrayOf(0x00, 0x05)))
    val tbs = derTlv(0x30, version + serial + sigAlg + name + validity + name + spki)
    return derTlv(0x30, tbs + sigAlg + derTlv(0x03, byteArrayOf(0x00, 0x01)))
}

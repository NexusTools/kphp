package com.nexustools.kphp.extensions.openssl

import com.nexustools.knode.buffer.KNodeBuffer
import com.nexustools.knode.buffer.KNodeBufferEncoding
import com.nexustools.knode.jest.dsl.JestSuite
import com.nexustools.knode.jest.dsl.JestSuiteNode
import com.nexustools.knode.jest.dsl.expect
import com.nexustools.knode.jest.dsl.jestSuite
import com.nexustools.kphp.abi.KphpAbiValue
import com.nexustools.kphp.abi.KphpInMemoryExtensionRegistrar
import com.nexustools.kphp.runtime.PhpEngine
import com.nexustools.kphp.runtime.PhpLiteralCell
import com.nexustools.kphp.runtime.PhpValue
import com.nexustools.kphp.runtime.PhpVariableCell

@JestSuite
val opensslCoverageClosureSuite: JestSuiteNode = jestSuite("OpensslCoverageClosureSuite") {
    describe("Symmetric ciphers, strict Base64 rejection, digests, random bytes, EC/RSA keys, and X.509 parsing") {
        it("covers cipher methods, digests, strict Base64 rejection, zero/no-padding, ECB, GCM AAD errors, and random_pseudo_bytes edge cases") {
            val engine = PhpEngine(extensions = listOf(OpensslExtension()))
            val ctx = engine.createContext()

            // Initial empty error queue
            expect(ctx.callFunction("openssl_error_string")).toBe(PhpValue.PhpBool.FALSE)

            // cipher_iv_length valid & unknown
            expect(ctx.callFunction("openssl_cipher_iv_length", listOf(PhpLiteralCell(PhpValue.PhpString.fromString("aes-128-ecb")))).toPhpInt()).toBe(0L)
            expect(ctx.callFunction("openssl_cipher_iv_length", listOf(PhpLiteralCell(PhpValue.PhpString.fromString("no-such-cipher"))))).toBe(PhpValue.PhpBool.FALSE)
            expect(ctx.callFunction("openssl_error_string").toPhpString()).toContain("Unknown cipher")

            // cipher & md methods
            expect((ctx.callFunction("openssl_get_cipher_methods") as PhpValue.PhpArray).size > 0).toBe(true)
            expect((ctx.callFunction("openssl_get_md_methods") as PhpValue.PhpArray).size > 0).toBe(true)

            // digest raw & hex & invalid algo
            val rawDigest = ctx.callFunction("openssl_digest", listOf(
                PhpLiteralCell(PhpValue.PhpString.fromString("abc")),
                PhpLiteralCell(PhpValue.PhpString.fromString("sha256")),
                PhpLiteralCell(PhpValue.PhpBool.TRUE)
            )) as PhpValue.PhpString
            expect(rawDigest.asBytes().size).toBe(32)
            expect(ctx.callFunction("openssl_digest", listOf(
                PhpLiteralCell(PhpValue.PhpString.fromString("abc")),
                PhpLiteralCell(PhpValue.PhpString.fromString("unknown_digest_xyz"))
            ))).toBe(PhpValue.PhpBool.FALSE)
            expect(ctx.callFunction("openssl_error_string")).toBeNotNull()

            // openssl_random_pseudo_bytes invalid length
            val strongRef = PhpVariableCell(PhpValue.PhpNull)
            expect(ctx.callFunction("openssl_random_pseudo_bytes", listOf(PhpLiteralCell(PhpValue.PhpInt(0L)), strongRef))).toBe(PhpValue.PhpBool.FALSE)
            expect(strongRef.get()).toBe(PhpValue.PhpBool.FALSE)

            // openssl_encrypt / decrypt with ECB + OPENSSL_RAW_DATA + OPENSSL_ZERO_PADDING
            val block16 = "1234567890abcdef"
            val encRaw = ctx.callFunction("openssl_encrypt", listOf(
                PhpLiteralCell(PhpValue.PhpString.fromString(block16)),
                PhpLiteralCell(PhpValue.PhpString.fromString("aes-128-ecb")),
                PhpLiteralCell(PhpValue.PhpString.fromString("secret-key-16-by")),
                PhpLiteralCell(PhpValue.PhpInt((OpensslExtension.OPENSSL_RAW_DATA or OpensslExtension.OPENSSL_ZERO_PADDING).toLong()))
            )) as PhpValue.PhpString
            val decRaw = ctx.callFunction("openssl_decrypt", listOf(
                PhpLiteralCell(encRaw),
                PhpLiteralCell(PhpValue.PhpString.fromString("aes-128-ecb")),
                PhpLiteralCell(PhpValue.PhpString.fromString("secret-key-16-by")),
                PhpLiteralCell(PhpValue.PhpInt((OpensslExtension.OPENSSL_RAW_DATA or OpensslExtension.OPENSSL_ZERO_PADDING).toLong()))
            )).toPhpString()
            expect(decRaw).toBe(block16)

            // Invalid Base64 inputs in openssl_decrypt must return FALSE
            for (badB64 in listOf("abc", "ab!d", "a=bc", "a===")) {
                expect(ctx.callFunction("openssl_decrypt", listOf(
                    PhpLiteralCell(PhpValue.PhpString.fromString(badB64)),
                    PhpLiteralCell(PhpValue.PhpString.fromString("aes-256-cbc")),
                    PhpLiteralCell(PhpValue.PhpString.fromString("key")),
                    PhpLiteralCell(PhpValue.PhpInt(0L)),
                    PhpLiteralCell(PhpValue.PhpString.fromString("0123456789abcdef"))
                ))).toBe(PhpValue.PhpBool.FALSE)
            }
            // Unknown cipher in encrypt & decrypt
            expect(ctx.callFunction("openssl_encrypt", listOf(
                PhpLiteralCell(PhpValue.PhpString.fromString("hi")),
                PhpLiteralCell(PhpValue.PhpString.fromString("bad-cipher")),
                PhpLiteralCell(PhpValue.PhpString.fromString("k"))
            ))).toBe(PhpValue.PhpBool.FALSE)
            expect(ctx.callFunction("openssl_decrypt", listOf(
                PhpLiteralCell(PhpValue.PhpString.fromString("AAAA")),
                PhpLiteralCell(PhpValue.PhpString.fromString("bad-cipher")),
                PhpLiteralCell(PhpValue.PhpString.fromString("k"))
            ))).toBe(PhpValue.PhpBool.FALSE)

            // GCM wrong tag fails cleanly
            val gcmTag = PhpVariableCell(PhpValue.PhpNull)
            val gcmCt = ctx.callFunction("openssl_encrypt", listOf(
                PhpLiteralCell(PhpValue.PhpString.fromString("secret")),
                PhpLiteralCell(PhpValue.PhpString.fromString("aes-192-gcm")),
                PhpLiteralCell(PhpValue.PhpString.fromString("key-192")),
                PhpLiteralCell(PhpValue.PhpInt(0L)),
                PhpLiteralCell(PhpValue.PhpString.fromString("123456789012")),
                gcmTag,
                PhpLiteralCell(PhpValue.PhpString.fromString("aad-1"))
            )).toPhpString()
            expect(ctx.callFunction("openssl_decrypt", listOf(
                PhpLiteralCell(PhpValue.PhpString.fromString(gcmCt)),
                PhpLiteralCell(PhpValue.PhpString.fromString("aes-192-gcm")),
                PhpLiteralCell(PhpValue.PhpString.fromString("key-192")),
                PhpLiteralCell(PhpValue.PhpInt(0L)),
                PhpLiteralCell(PhpValue.PhpString.fromString("123456789012")),
                PhpLiteralCell(PhpValue.PhpString.fromBytes(ByteArray(16) { 0x55 })),
                PhpLiteralCell(PhpValue.PhpString.fromString("aad-1"))
            ))).toBe(PhpValue.PhpBool.FALSE)

            ctx.close()
            engine.close()
        }

        it("exercises EC keypairs, export/aliases, signing algorithm constants, error paths, and X.509 DER/PEM parsing") {
            val engine = PhpEngine(extensions = listOf(OpensslExtension()))
            val ctx = engine.createContext()

            val ecKey = ctx.callFunction("openssl_pkey_new", listOf(
                PhpLiteralCell(PhpValue.PhpArray.assocOf(
                    "private_key_type" to PhpValue.PhpInt(OpensslExtension.OPENSSL_KEYTYPE_EC.toLong()),
                    "curve_name" to PhpValue.PhpString.fromString("prime256v1")
                ))
            ))
            val privPemRef = PhpVariableCell(PhpValue.PhpNull)
            expect(ctx.callFunction("openssl_pkey_export", listOf(PhpLiteralCell(ecKey), privPemRef))).toBe(PhpValue.PhpBool.TRUE)
            val privPem = privPemRef.get().toPhpString()
            expect(privPem).toContain("PRIVATE KEY")

            val pubAlias = ctx.callFunction("openssl_get_publickey", listOf(PhpLiteralCell(ecKey)))
            val privAlias = ctx.callFunction("openssl_get_privatekey", listOf(PhpLiteralCell(PhpValue.PhpString.fromString(privPem))))
            val details = ctx.callFunction("openssl_pkey_get_details", listOf(PhpLiteralCell(pubAlias))) as PhpValue.PhpArray
            expect(details["type"]?.toPhpInt()).toBe(OpensslExtension.OPENSSL_KEYTYPE_EC.toLong())
            ctx.callFunction("openssl_pkey_free", listOf(PhpLiteralCell(privAlias)))

            // Sign & verify across supported algorithm constants, and verify unsupported digest error path
            for (algoConst in listOf(
                OpensslExtension.OPENSSL_ALGO_MD5,
                OpensslExtension.OPENSSL_ALGO_SHA1,
                OpensslExtension.OPENSSL_ALGO_SHA224,
                OpensslExtension.OPENSSL_ALGO_SHA256,
                OpensslExtension.OPENSSL_ALGO_SHA384,
                OpensslExtension.OPENSSL_ALGO_SHA512
            )) {
                val sigRef = PhpVariableCell(PhpValue.PhpNull)
                if (algoConst != OpensslExtension.OPENSSL_ALGO_MD5 && algoConst != OpensslExtension.OPENSSL_ALGO_SHA224) {
                    expect(ctx.callFunction("openssl_sign", listOf(
                        PhpLiteralCell(PhpValue.PhpString.fromString("payload")),
                        sigRef,
                        PhpLiteralCell(ecKey),
                        PhpLiteralCell(PhpValue.PhpInt(algoConst.toLong()))
                    ))).toBe(PhpValue.PhpBool.TRUE)
                    expect(ctx.callFunction("openssl_verify", listOf(
                        PhpLiteralCell(PhpValue.PhpString.fromString("payload")),
                        PhpLiteralCell(sigRef.get()),
                        PhpLiteralCell(pubAlias),
                        PhpLiteralCell(PhpValue.PhpInt(algoConst.toLong()))
                    )).toPhpInt()).toEqual(1L)
                } else if (algoConst == OpensslExtension.OPENSSL_ALGO_SHA224) {
                    expect(ctx.callFunction("openssl_sign", listOf(
                        PhpLiteralCell(PhpValue.PhpString.fromString("payload")),
                        sigRef,
                        PhpLiteralCell(ecKey),
                        PhpLiteralCell(PhpValue.PhpInt(algoConst.toLong()))
                    ))).toBe(PhpValue.PhpBool.FALSE)
                    expect(ctx.callFunction("openssl_error_string", emptyList()).toPhpString()).toContain("sha224")
                }
            }
            expect(ctx.callFunction("openssl_verify", listOf(
                PhpLiteralCell(PhpValue.PhpString.fromString("payload")),
                PhpLiteralCell(PhpValue.PhpString.fromString("bad-sig")),
                PhpLiteralCell(pubAlias),
                PhpLiteralCell(PhpValue.PhpString.fromString("sha256"))
            )).toPhpInt()).toBe(0L)

            // Key error cases
            expect(ctx.callFunction("openssl_pkey_export", listOf(PhpLiteralCell(PhpValue.PhpString.fromString("not-a-key")), PhpVariableCell(PhpValue.PhpNull)))).toBe(PhpValue.PhpBool.FALSE)
            expect(ctx.callFunction("openssl_sign", listOf(PhpLiteralCell(PhpValue.PhpString.fromString("d")), PhpVariableCell(PhpValue.PhpNull), PhpLiteralCell(pubAlias)))).toBe(PhpValue.PhpBool.FALSE)
            expect(ctx.callFunction("openssl_verify", listOf(PhpLiteralCell(PhpValue.PhpString.fromString("d")), PhpLiteralCell(PhpValue.PhpString.fromString("s")), PhpLiteralCell(PhpValue.PhpString.fromString("invalid")))).toPhpInt()).toBe(-1L)

            // Build synthetic ASN.1 DER X.509 certificate with v3, 8-byte serial, OIDs, GeneralizedTime
            fun tlv(tag: Int, content: ByteArray): ByteArray {
                val len = content.size
                val lenBytes = if (len < 128) byteArrayOf(len.toByte())
                else byteArrayOf(0x82.toByte(), ((len ushr 8) and 0xFF).toByte(), (len and 0xFF).toByte())
                return byteArrayOf(tag.toByte()) + lenBytes + content
            }
            fun rdn(oidBytes: ByteArray, value: String): ByteArray =
                tlv(0x31, tlv(0x30, tlv(0x06, oidBytes) + tlv(0x0C, value.encodeToByteArray())))

            val ver = tlv(0xA0, tlv(0x02, byteArrayOf(0x02)))
            val serial = tlv(0x02, byteArrayOf(1, 2, 3, 4, 5, 6, 7, 8))
            val sigAlg = tlv(0x30, tlv(0x06, byteArrayOf(0x2A, 0x86.toByte(), 0x48, 0xCE.toByte(), 0x3D, 0x04, 0x03, 0x02))) // 1.2.840.10045.4.3.2
            val issuer = tlv(0x30,
                rdn(byteArrayOf(0x55, 0x04, 0x06), "US") +
                    rdn(byteArrayOf(0x55, 0x04, 0x07), "Austin") +
                    rdn(byteArrayOf(0x55, 0x04, 0x08), "TX") +
                    rdn(byteArrayOf(0x55, 0x04, 0x0A), "Nexus") +
                    rdn(byteArrayOf(0x55, 0x04, 0x0B), "Eng") +
                    rdn(byteArrayOf(0x2A, 0x86.toByte(), 0x48, 0x86.toByte(), 0xF7.toByte(), 0x0D, 0x01, 0x09, 0x01), "a@b.c")
            )
            val validity = tlv(0x30, tlv(0x18, "20260101000000Z".encodeToByteArray()) + tlv(0x17, "750101000000Z".encodeToByteArray()))
            val subject = tlv(0x30, rdn(byteArrayOf(0x55, 0x04, 0x03), "example.com"))
            val tbs = tlv(0x30, ver + serial + sigAlg + issuer + validity + subject)
            val certDer = tlv(0x30, tbs)

            val certObj = ctx.callFunction("openssl_x509_read", listOf(PhpLiteralCell(PhpValue.PhpString.fromBytes(certDer))))
            val parsed = ctx.callFunction("openssl_x509_parse", listOf(PhpLiteralCell(certObj))) as PhpValue.PhpArray
            expect(parsed["version"]?.toPhpInt()).toBe(2L)
            expect(parsed["serialNumber"]?.toPhpString()).toBe("0x0102030405060708")
            expect(parsed["signatureTypeSN"]?.toPhpString()).toBe("ecdsa-with-SHA256")
            expect((parsed["issuer"] as PhpValue.PhpArray)["OU"]?.toPhpString()).toBe("Eng")
            expect((parsed["subject"] as PhpValue.PhpArray)["CN"]?.toPhpString()).toBe("example.com")

            // PEM wrapped cert + invalid cert
            val b64Cert = KNodeBuffer.wrap(certDer).toString(KNodeBufferEncoding.BASE64)
            val pemCert = "-----BEGIN CERTIFICATE-----\n$b64Cert\n-----END CERTIFICATE-----\n"
            val parsedPem = ctx.callFunction("openssl_x509_parse", listOf(PhpLiteralCell(PhpValue.PhpString.fromString(pemCert)))) as PhpValue.PhpArray
            expect(parsedPem["name"]?.toPhpString()).toBe("/CN=example.com")
            expect(ctx.callFunction("openssl_x509_read", listOf(PhpLiteralCell(PhpValue.PhpString.fromString("-----BEGIN CERTIFICATE-----\nbad"))))).toBe(PhpValue.PhpBool.FALSE)
            expect(ctx.callFunction("openssl_x509_parse", listOf(PhpLiteralCell(PhpValue.PhpString.fromBytes(byteArrayOf(0x01, 0x02)))))).toBe(PhpValue.PhpBool.FALSE)

            ctx.close()
            engine.close()
        }

        it("registers cleanly in KphpInMemoryExtensionRegistrar and executes via ABI bridge") {
            val reg = KphpInMemoryExtensionRegistrar()
            OpensslExtension().register(reg)
            expect(reg.invokeFunction("openssl_cipher_iv_length", listOf(KphpAbiValue.Str("aes-256-cbc"))).asLong()).toBe(16L)
            expect(reg.invokeFunction("openssl_digest", listOf(KphpAbiValue.Str("abc"), KphpAbiValue.Str("sha256"), KphpAbiValue.Bool(true))) is KphpAbiValue.Bytes).toBe(true)
            reg.shutdown()
        }
    }
}

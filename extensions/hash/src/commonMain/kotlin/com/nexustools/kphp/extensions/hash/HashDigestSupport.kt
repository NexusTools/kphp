package com.nexustools.kphp.extensions.hash

import com.nexustools.knode.buffer.KNodeBuffer
import com.nexustools.knode.modules.crypto.KNodeCrypto
import com.nexustools.kphp.runtime.PhpExitSignal
import kotlin.coroutines.cancellation.CancellationException

/**
 * Shared pure digest, HMAC, algorithm normalization, and hex formatting helpers
 * used by [HashExtension] at runtime and [HashIrOptimizationPass] at compile time.
 */
object HashDigestSupport {
    private const val HEX_DIGITS = "0123456789abcdef"

    fun normalizeAlgo(raw: String): String = when (val lower = raw.trim().lowercase()) {
        "sha-1" -> "sha1"
        "sha-224" -> "sha224"
        "sha-256" -> "sha256"
        "sha-384" -> "sha384"
        "sha-512" -> "sha512"
        else -> lower
    }

    fun supportedAlgos(): List<String> {
        val base = linkedSetOf(
            "md2", "md4", "md5", "sha1", "sha224", "sha256",
            "sha384", "sha512", "crc32", "crc32b", "adler32"
        )
        for (h in KNodeCrypto.getHashes()) {
            base.add(h.lowercase())
        }
        return base.toList()
    }

    fun isSupportedAlgo(normalizedAlgo: String): Boolean = normalizedAlgo in supportedAlgos()

    fun defaultDigestBytes(normalizedAlgo: String): Int = when (normalizedAlgo) {
        "crc32", "crc32b", "adler32" -> 4
        "md2", "md4", "md5" -> 16
        "sha1" -> 20
        "sha224" -> 28
        "sha256" -> 32
        "sha384" -> 48
        "sha512" -> 64
        else -> 32
    }

    fun computeDigestBytesNormalized(normalizedAlgo: String, data: ByteArray): ByteArray? =
        when (normalizedAlgo) {
            "md2" -> LegacyDigests.md2(data)
            "md4" -> LegacyDigests.md4(data)
            "sha224" -> LegacyDigests.sha224(data)
            "crc32", "crc32b" -> LegacyDigests.crc32BytesBE(data)
            "adler32" -> LegacyDigests.adler32BytesBE(data)
            else -> try {
                KNodeCrypto.createHash(normalizedAlgo).update(KNodeBuffer.wrap(data)).digest().toByteArray()
            } catch (t: Throwable) {
                if (t is CancellationException || t is Error || t is PhpExitSignal) throw t
                null
            }
        }

    fun computeDigestBytes(algoRaw: String, data: ByteArray): ByteArray? =
        computeDigestBytesNormalized(normalizeAlgo(algoRaw), data)

    fun computeHmacBytesNormalized(normalizedAlgo: String, data: ByteArray, key: ByteArray): ByteArray? =
        if (normalizedAlgo == "sha224") {
            val blockKey = ByteArray(64)
            val normKey = if (key.size > 64) LegacyDigests.sha224(key) else key
            normKey.copyInto(blockKey)
            val iPad = ByteArray(64 + data.size)
            val oPad = ByteArray(64 + 28)
            for (i in 0 until 64) {
                iPad[i] = (blockKey[i].toInt() xor 0x36).toByte()
                oPad[i] = (blockKey[i].toInt() xor 0x5c).toByte()
            }
            data.copyInto(iPad, 64)
            LegacyDigests.sha224(iPad).copyInto(oPad, 64)
            LegacyDigests.sha224(oPad)
        } else {
            try {
                KNodeCrypto.createHmac(normalizedAlgo, KNodeBuffer.wrap(key))
                    .update(KNodeBuffer.wrap(data))
                    .digest()
                    .toByteArray()
            } catch (t: Throwable) {
                if (t is CancellationException || t is Error || t is PhpExitSignal) throw t
                null
            }
        }

    fun computeHmacBytes(algoRaw: String, data: ByteArray, key: ByteArray): ByteArray? =
        computeHmacBytesNormalized(normalizeAlgo(algoRaw), data, key)

    fun toHex(bytes: ByteArray): String {
        val sb = StringBuilder(bytes.size * 2)
        for (b in bytes) {
            val v = b.toInt() and 0xFF
            sb.append(HEX_DIGITS[v ushr 4])
            sb.append(HEX_DIGITS[v and 0x0F])
        }
        return sb.toString()
    }
}

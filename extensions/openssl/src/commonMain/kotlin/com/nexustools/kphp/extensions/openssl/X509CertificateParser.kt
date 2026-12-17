package com.nexustools.kphp.extensions.openssl

import com.nexustools.knode.buffer.KNodeBuffer
import com.nexustools.knode.buffer.KNodeBufferEncoding
import com.nexustools.kphp.runtime.PhpExitSignal
import kotlin.coroutines.cancellation.CancellationException

/**
 * Pure-Kotlin ASN.1 DER / PEM X.509 certificate parser backing `openssl_x509_parse`.
 */
object X509CertificateParser {
    data class ParsedCertificate(
        val version: Int,
        val serialNumber: String,
        val serialNumberHex: String,
        val issuer: Map<String, String>,
        val subject: Map<String, String>,
        val validFromRaw: String,
        val validToRaw: String,
        val validFromEpoch: Long,
        val validToEpoch: Long,
        val signatureAlg: String
    ) {
        val name: String
            get() = subject.entries.joinToString("") { "/${it.key}=${it.value}" }
    }

    private data class DerTlv(
        val tag: Int,
        val constructed: Boolean,
        val valueStart: Int,
        val valueEnd: Int,
        val nextOffset: Int
    )

    fun parsePemOrDer(input: ByteArray): ParsedCertificate? {
        val text = input.decodeToString()
        val derBytes = if ("-----BEGIN CERTIFICATE-----" in text) {
            val start = text.indexOf("-----BEGIN CERTIFICATE-----") + "-----BEGIN CERTIFICATE-----".length
            val end = text.indexOf("-----END CERTIFICATE-----", start)
            if (end < 0) return null
            val b64 = text.substring(start, end).filter { !it.isWhitespace() }
            KNodeBuffer.from(b64, KNodeBufferEncoding.BASE64).toByteArray()
        } else {
            input
        }
        return parseDer(derBytes)
    }

    fun parseDer(der: ByteArray): ParsedCertificate? {
        return try {
            val certSeq = readTlv(der, 0) ?: return null
            if (certSeq.tag != 0x30) return null
            val tbsSeq = readTlv(der, certSeq.valueStart) ?: return null
            if (tbsSeq.tag != 0x30) return null

            var pos = tbsSeq.valueStart
            var version = 0
            val firstTlv = readTlv(der, pos) ?: return null
            if (firstTlv.tag == 0xA0) {
                val verInt = readTlv(der, firstTlv.valueStart) ?: return null
                version = if (verInt.valueEnd > verInt.valueStart) (der[verInt.valueStart].toInt() and 0xFF) else 0
                pos = firstTlv.nextOffset
            }

            val serialTlv = readTlv(der, pos) ?: return null
            val serialBytes = der.copyOfRange(serialTlv.valueStart, serialTlv.valueEnd)
            val serialHex = toHexUpper(serialBytes)
            val serialDec = serialToDecimal(serialBytes)
            pos = serialTlv.nextOffset

            val sigAlgTlv = readTlv(der, pos) ?: return null
            val sigOidTlv = readTlv(der, sigAlgTlv.valueStart)
            val sigAlgName = if (sigOidTlv != null && sigOidTlv.tag == 0x06) {
                oidName(decodeOid(der, sigOidTlv.valueStart, sigOidTlv.valueEnd))
            } else "unknown"
            pos = sigAlgTlv.nextOffset

            val issuerTlv = readTlv(der, pos) ?: return null
            val issuerMap = parseName(der, issuerTlv.valueStart, issuerTlv.valueEnd)
            pos = issuerTlv.nextOffset

            val validityTlv = readTlv(der, pos) ?: return null
            val notBeforeTlv = readTlv(der, validityTlv.valueStart) ?: return null
            val notAfterTlv = readTlv(der, notBeforeTlv.nextOffset) ?: return null
            val validFromStr = der.decodeToString(notBeforeTlv.valueStart, notBeforeTlv.valueEnd)
            val validToStr = der.decodeToString(notAfterTlv.valueStart, notAfterTlv.valueEnd)
            pos = validityTlv.nextOffset

            val subjectTlv = readTlv(der, pos) ?: return null
            val subjectMap = parseName(der, subjectTlv.valueStart, subjectTlv.valueEnd)

            ParsedCertificate(
                version = version,
                serialNumber = serialDec,
                serialNumberHex = serialHex,
                issuer = issuerMap,
                subject = subjectMap,
                validFromRaw = validFromStr,
                validToRaw = validToStr,
                validFromEpoch = parseAsn1TimeToEpoch(validFromStr),
                validToEpoch = parseAsn1TimeToEpoch(validToStr),
                signatureAlg = sigAlgName
            )
        } catch (t: Throwable) {
            if (t is CancellationException || t is Error || t is PhpExitSignal) throw t
            null
        }
    }

    private fun readTlv(data: ByteArray, offset: Int): DerTlv? {
        if (offset < 0 || offset >= data.size) return null
        val first = data[offset].toInt() and 0xFF
        val constructed = (first and 0x20) != 0
        var pos = offset + 1
        val tag = if ((first and 0x1F) == 0x1F) {
            var t = 0
            while (pos < data.size) {
                val b = data[pos++].toInt() and 0xFF
                t = (t shl 7) or (b and 0x7F)
                if ((b and 0x80) == 0) break
            }
            t
        } else {
            first
        }
        if (pos >= data.size) return null
        val lenByte = data[pos++].toInt() and 0xFF
        val len = if ((lenByte and 0x80) == 0) {
            lenByte
        } else {
            val numBytes = lenByte and 0x7F
            if (numBytes == 0 || pos + numBytes > data.size) return null
            var l = 0
            for (i in 0 until numBytes) {
                l = (l shl 8) or (data[pos++].toInt() and 0xFF)
            }
            l
        }
        if (pos + len > data.size) return null
        return DerTlv(tag, constructed, pos, pos + len, pos + len)
    }

    private fun parseName(der: ByteArray, start: Int, end: Int): Map<String, String> {
        val out = LinkedHashMap<String, String>()
        var pos = start
        while (pos < end) {
            val rdnSet = readTlv(der, pos) ?: break
            var setPos = rdnSet.valueStart
            while (setPos < rdnSet.valueEnd) {
                val atvSeq = readTlv(der, setPos) ?: break
                val oidTlv = readTlv(der, atvSeq.valueStart)
                val valTlv = oidTlv?.let { readTlv(der, it.nextOffset) }
                if (oidTlv != null && valTlv != null && oidTlv.tag == 0x06) {
                    val oid = decodeOid(der, oidTlv.valueStart, oidTlv.valueEnd)
                    val key = oidName(oid)
                    val value = der.decodeToString(valTlv.valueStart, valTlv.valueEnd)
                    out[key] = value
                }
                setPos = atvSeq.nextOffset
            }
            pos = rdnSet.nextOffset
        }
        return out
    }

    private fun decodeOid(data: ByteArray, start: Int, end: Int): String {
        if (start >= end) return ""
        val first = data[start].toInt() and 0xFF
        val parts = mutableListOf<Long>((first / 40).toLong(), (first % 40).toLong())
        var pos = start + 1
        var acc = 0L
        while (pos < end) {
            val b = data[pos++].toInt() and 0xFF
            acc = (acc shl 7) or (b and 0x7F).toLong()
            if ((b and 0x80) == 0) {
                parts.add(acc)
                acc = 0L
            }
        }
        return parts.joinToString(".")
    }

    private fun oidName(oid: String): String = when (oid) {
        "2.5.4.3" -> "CN"
        "2.5.4.6" -> "C"
        "2.5.4.7" -> "L"
        "2.5.4.8" -> "ST"
        "2.5.4.10" -> "O"
        "2.5.4.11" -> "OU"
        "1.2.840.113549.1.9.1" -> "emailAddress"
        "1.2.840.113549.1.1.5" -> "sha1WithRSAEncryption"
        "1.2.840.113549.1.1.11" -> "sha256WithRSAEncryption"
        "1.2.840.113549.1.1.12" -> "sha384WithRSAEncryption"
        "1.2.840.113549.1.1.13" -> "sha512WithRSAEncryption"
        "1.2.840.10045.4.3.2" -> "ecdsa-with-SHA256"
        "1.2.840.10045.4.3.3" -> "ecdsa-with-SHA384"
        else -> oid
    }

    private fun parseAsn1TimeToEpoch(raw: String): Long {
        val clean = raw.trimEnd('Z')
        val year: Int
        val restOffset: Int
        if (raw.length >= 15 && clean.length >= 14) {
            year = clean.substring(0, 4).toIntOrNull() ?: return 0L
            restOffset = 4
        } else if (clean.length >= 12) {
            val yy = clean.substring(0, 2).toIntOrNull() ?: return 0L
            year = if (yy >= 50) 1900 + yy else 2000 + yy
            restOffset = 2
        } else {
            return 0L
        }
        val month = clean.substring(restOffset, restOffset + 2).toIntOrNull() ?: 1
        val day = clean.substring(restOffset + 2, restOffset + 4).toIntOrNull() ?: 1
        val hour = clean.substring(restOffset + 4, restOffset + 6).toIntOrNull() ?: 0
        val min = clean.substring(restOffset + 6, restOffset + 8).toIntOrNull() ?: 0
        val sec = clean.substring(restOffset + 8, restOffset + 10).toIntOrNull() ?: 0
        val days = daysFromCivil(year, month, day)
        return days * 86400L + hour * 3600L + min * 60L + sec
    }

    private fun daysFromCivil(yRaw: Int, m: Int, d: Int): Long {
        val y = if (m <= 2) yRaw.toLong() - 1L else yRaw.toLong()
        val era = if (y >= 0) y / 400L else (y - 399L) / 400L
        val yoe = y - era * 400L
        val doy = (153L * (m + if (m > 2) -3 else 9) + 2L) / 5L + d - 1L
        val doe = yoe * 365L + yoe / 4L - yoe / 100L + doy
        return era * 146097L + doe - 719468L
    }

    private fun toHexUpper(bytes: ByteArray): String {
        val hex = "0123456789ABCDEF"
        return buildString(bytes.size * 2) {
            for (b in bytes) {
                val v = b.toInt() and 0xFF
                append(hex[v ushr 4])
                append(hex[v and 0x0F])
            }
        }
    }

    private fun serialToDecimal(bytes: ByteArray): String {
        if (bytes.isEmpty()) return "0"
        if (bytes.size <= 7) {
            var v = 0L
            for (b in bytes) v = (v shl 8) or (b.toInt() and 0xFF).toLong()
            return v.toString()
        }
        return "0x" + toHexUpper(bytes)
    }
}

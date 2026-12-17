package com.nexustools.kphp.extensions.hash

/**
 * Pure-Kotlin implementations of legacy/checksum algorithms (`md2`, `md4`, `crc32`, `crc32b`, `adler32`)
 * guaranteed to work identically across JVM, Android, iOS, and Desktop Native.
 */
object LegacyDigests {
    private val MD2_S = intArrayOf(
        41, 46, 67, 201, 162, 216, 124, 1, 61, 54, 84, 161, 236, 240, 6, 19,
        98, 167, 5, 243, 192, 199, 115, 140, 152, 147, 43, 217, 188, 76, 130, 202,
        30, 155, 87, 60, 253, 212, 224, 22, 103, 66, 111, 24, 138, 23, 229, 18,
        190, 78, 196, 214, 218, 158, 222, 73, 160, 251, 245, 142, 187, 47, 238, 122,
        169, 104, 121, 145, 21, 178, 7, 63, 148, 194, 16, 137, 11, 34, 95, 33,
        128, 127, 93, 154, 90, 144, 50, 39, 53, 62, 204, 231, 191, 247, 151, 3,
        255, 25, 48, 179, 72, 165, 181, 209, 215, 94, 146, 42, 172, 86, 170, 198,
        79, 184, 56, 210, 150, 164, 125, 182, 118, 252, 107, 226, 156, 116, 4, 241,
        69, 157, 112, 89, 100, 113, 135, 32, 134, 91, 207, 101, 230, 45, 168, 2,
        27, 96, 37, 173, 174, 176, 185, 246, 28, 70, 97, 105, 52, 64, 126, 15,
        85, 71, 163, 35, 221, 81, 175, 58, 195, 92, 249, 206, 186, 197, 234, 38,
        44, 83, 13, 110, 133, 40, 132, 9, 211, 223, 205, 244, 65, 129, 77, 82,
        106, 220, 55, 200, 108, 193, 171, 250, 36, 225, 123, 8, 12, 189, 177, 74,
        120, 136, 149, 139, 227, 99, 232, 109, 233, 203, 213, 254, 59, 0, 29, 57,
        242, 239, 183, 14, 102, 88, 208, 228, 166, 119, 114, 248, 235, 117, 75, 10,
        49, 68, 80, 180, 143, 237, 31, 26, 219, 153, 141, 51, 159, 17, 131, 20
    )

    private val CRC32_TABLE = IntArray(256).apply {
        for (i in 0 until 256) {
            var c = i
            for (k in 0 until 8) {
                c = if ((c and 1) != 0) (0xEDB88320.toInt() xor (c ushr 1)) else (c ushr 1)
            }
            this[i] = c
        }
    }

    private val SHA224_K = intArrayOf(
        0x428a2f98, 0x71374491, 0xb5c0fbcf.toInt(), 0xe9b5dba5.toInt(),
        0x3956c25b, 0x59f111f1, 0x923f82a4.toInt(), 0xab1c5ed5.toInt(),
        0xd807aa98.toInt(), 0x12835b01, 0x243185be, 0x550c7dc3,
        0x72be5d74, 0x80deb1fe.toInt(), 0x9bdc06a7.toInt(), 0xc19bf174.toInt(),
        0xe49b69c1.toInt(), 0xefbe4786.toInt(), 0x0fc19dc6, 0x240ca1cc,
        0x2de92c6f, 0x4a7484aa, 0x5cb0a9dc, 0x76f988da,
        0x983e5152.toInt(), 0xa831c66d.toInt(), 0xb00327c8.toInt(), 0xbf597fc7.toInt(),
        0xc6e00bf3.toInt(), 0xd5a79147.toInt(), 0x06ca6351, 0x14292967,
        0x27b70a85, 0x2e1b2138, 0x4d2c6dfc, 0x53380d13,
        0x650a7354, 0x766a0abb, 0x81c2c92e.toInt(), 0x92722c85.toInt(),
        0xa2bfe8a1.toInt(), 0xa81a664b.toInt(), 0xc24b8b70.toInt(), 0xc76c51a3.toInt(),
        0xd192e819.toInt(), 0xd6990624.toInt(), 0xf40e3585.toInt(), 0x106aa070,
        0x19a4c116, 0x1e376c08, 0x2748774c, 0x34b0bcb5,
        0x391c0cb3, 0x4ed8aa4a, 0x5b9cca4f, 0x682e6ff3,
        0x748f82ee, 0x78a5636f, 0x84c87814.toInt(), 0x8cc70208.toInt(),
        0x90befffa.toInt(), 0xa4506ceb.toInt(), 0xbef9a3f7.toInt(), 0xc67178f2.toInt()
    )

    fun crc32(data: ByteArray): Long {
        var crc = 0xFFFFFFFF.toInt()
        for (b in data) {
            crc = CRC32_TABLE[(crc xor (b.toInt() and 0xFF)) and 0xFF] xor (crc ushr 8)
        }
        return (crc xor 0xFFFFFFFF.toInt()).toLong() and 0xFFFFFFFFL
    }

    fun crc32BytesBE(data: ByteArray): ByteArray {
        val v = crc32(data)
        return byteArrayOf(
            ((v ushr 24) and 0xFF).toByte(),
            ((v ushr 16) and 0xFF).toByte(),
            ((v ushr 8) and 0xFF).toByte(),
            (v and 0xFF).toByte()
        )
    }

    fun adler32BytesBE(data: ByteArray): ByteArray {
        var a = 1L
        var b = 0L
        for (byte in data) {
            a = (a + (byte.toInt() and 0xFF)) % 65521L
            b = (b + a) % 65521L
        }
        val v = (b shl 16) or a
        return byteArrayOf(
            ((v ushr 24) and 0xFF).toByte(),
            ((v ushr 16) and 0xFF).toByte(),
            ((v ushr 8) and 0xFF).toByte(),
            (v and 0xFF).toByte()
        )
    }

    fun md2(data: ByteArray): ByteArray {
        val padLen = 16 - (data.size % 16)
        val padded = ByteArray(data.size + padLen + 16)
        data.copyInto(padded)
        for (i in data.size until data.size + padLen) {
            padded[i] = padLen.toByte()
        }
        val checksum = IntArray(16)
        var l = 0
        var off = 0
        while (off < data.size + padLen) {
            for (j in 0 until 16) {
                val c = padded[off + j].toInt() and 0xFF
                l = MD2_S[(c xor l) and 0xFF] xor checksum[j]
                checksum[j] = l
            }
            off += 16
        }
        for (j in 0 until 16) {
            padded[data.size + padLen + j] = checksum[j].toByte()
        }

        val state = IntArray(48)
        off = 0
        while (off < padded.size) {
            for (j in 0 until 16) {
                val b = padded[off + j].toInt() and 0xFF
                state[16 + j] = b
                state[32 + j] = b xor state[j]
            }
            var t = 0
            for (round in 0 until 18) {
                for (k in 0 until 48) {
                    t = state[k] xor MD2_S[t and 0xFF]
                    state[k] = t
                }
                t = (t + round) and 0xFF
            }
            off += 16
        }
        return ByteArray(16) { i -> state[i].toByte() }
    }

    fun md4(data: ByteArray): ByteArray {
        val bitLen = data.size.toLong() * 8L
        val mod64 = data.size % 64
        val padLen = if (mod64 < 56) 56 - mod64 else 120 - mod64
        val padded = ByteArray(data.size + padLen + 8)
        data.copyInto(padded)
        padded[data.size] = 0x80.toByte()
        for (i in 0 until 8) {
            padded[data.size + padLen + i] = ((bitLen ushr (i * 8)) and 0xFFL).toByte()
        }

        var a = 0x67452301
        var b = 0xEFCDAB89.toInt()
        var c = 0x98BADCFE.toInt()
        var d = 0x10325476
        val x = IntArray(16)

        var off = 0
        while (off < padded.size) {
            for (i in 0 until 16) {
                val p = off + i * 4
                x[i] = (padded[p].toInt() and 0xFF) or
                    ((padded[p + 1].toInt() and 0xFF) shl 8) or
                    ((padded[p + 2].toInt() and 0xFF) shl 16) or
                    ((padded[p + 3].toInt() and 0xFF) shl 24)
            }
            val aa = a
            val bb = b
            val cc = c
            val dd = d

            fun f(u: Int, v: Int, w: Int): Int = (u and v) or (u.inv() and w)
            fun g(u: Int, v: Int, w: Int): Int = (u and v) or (u and w) or (v and w)
            fun h(u: Int, v: Int, w: Int): Int = u xor v xor w
            fun rotl(v: Int, n: Int): Int = (v shl n) or (v ushr (32 - n))

            val r1Shifts = intArrayOf(3, 7, 11, 19)
            for (i in 0 until 16 step 4) {
                a = rotl(a + f(b, c, d) + x[i], r1Shifts[0])
                d = rotl(d + f(a, b, c) + x[i + 1], r1Shifts[1])
                c = rotl(c + f(d, a, b) + x[i + 2], r1Shifts[2])
                b = rotl(b + f(c, d, a) + x[i + 3], r1Shifts[3])
            }
            for (i in 0 until 4) {
                a = rotl(a + g(b, c, d) + x[i] + 0x5A827999, 3)
                d = rotl(d + g(a, b, c) + x[i + 4] + 0x5A827999, 5)
                c = rotl(c + g(d, a, b) + x[i + 8] + 0x5A827999, 9)
                b = rotl(b + g(c, d, a) + x[i + 12] + 0x5A827999, 13)
            }
            val r3Order = intArrayOf(0, 8, 4, 12, 2, 10, 6, 14, 1, 9, 5, 13, 3, 11, 7, 15)
            for (i in 0 until 16 step 4) {
                a = rotl(a + h(b, c, d) + x[r3Order[i]] + 0x6ED9EBA1, 3)
                d = rotl(d + h(a, b, c) + x[r3Order[i + 1]] + 0x6ED9EBA1, 9)
                c = rotl(c + h(d, a, b) + x[r3Order[i + 2]] + 0x6ED9EBA1, 11)
                b = rotl(b + h(c, d, a) + x[r3Order[i + 3]] + 0x6ED9EBA1, 15)
            }

            a += aa
            b += bb
            c += cc
            d += dd
            off += 64
        }

        val out = ByteArray(16)
        val words = intArrayOf(a, b, c, d)
        for (i in 0 until 4) {
            val w = words[i]
            out[i * 4] = (w and 0xFF).toByte()
            out[i * 4 + 1] = ((w ushr 8) and 0xFF).toByte()
            out[i * 4 + 2] = ((w ushr 16) and 0xFF).toByte()
            out[i * 4 + 3] = ((w ushr 24) and 0xFF).toByte()
        }
        return out
    }

    /**
     * FIPS 180-4 SHA-224 digest (28 bytes / 224 bits).
     */
    fun sha224(data: ByteArray): ByteArray {
        val bitLen = data.size.toLong() * 8L
        val zeroPadLen = (56 - ((data.size + 1) % 64) + 64) % 64
        val padded = ByteArray(data.size + 1 + zeroPadLen + 8)
        data.copyInto(padded)
        padded[data.size] = 0x80.toByte()
        for (i in 0 until 8) {
            padded[padded.size - 1 - i] = ((bitLen ushr (i * 8)) and 0xFFL).toByte()
        }

        var h0 = 0xc1059ed8.toInt()
        var h1 = 0x367cd507
        var h2 = 0x3070dd17
        var h3 = 0xf70e5939.toInt()
        var h4 = 0xffc00b31.toInt()
        var h5 = 0x68581511
        var h6 = 0x64f98fa7
        var h7 = 0xbefa4fa4.toInt()
        val w = IntArray(64)

        var off = 0
        while (off < padded.size) {
            for (i in 0 until 16) {
                val p = off + i * 4
                w[i] = ((padded[p].toInt() and 0xFF) shl 24) or
                    ((padded[p + 1].toInt() and 0xFF) shl 16) or
                    ((padded[p + 2].toInt() and 0xFF) shl 8) or
                    (padded[p + 3].toInt() and 0xFF)
            }
            for (i in 16 until 64) {
                val v15 = w[i - 15]
                val s0 = ((v15 ushr 7) or (v15 shl 25)) xor ((v15 ushr 18) or (v15 shl 14)) xor (v15 ushr 3)
                val v2 = w[i - 2]
                val s1 = ((v2 ushr 17) or (v2 shl 15)) xor ((v2 ushr 19) or (v2 shl 13)) xor (v2 ushr 10)
                w[i] = w[i - 16] + s0 + w[i - 7] + s1
            }

            var a = h0; var b = h1; var c = h2; var d = h3
            var e = h4; var f = h5; var g = h6; var h = h7
            for (i in 0 until 64) {
                val s1 = ((e ushr 6) or (e shl 26)) xor ((e ushr 11) or (e shl 21)) xor ((e ushr 25) or (e shl 7))
                val ch = (e and f) xor (e.inv() and g)
                val temp1 = h + s1 + ch + SHA224_K[i] + w[i]
                val s0 = ((a ushr 2) or (a shl 30)) xor ((a ushr 13) or (a shl 19)) xor ((a ushr 22) or (a shl 10))
                val maj = (a and b) xor (a and c) xor (b and c)
                val temp2 = s0 + maj

                h = g; g = f; f = e; e = d + temp1
                d = c; c = b; b = a; a = temp1 + temp2
            }
            h0 += a; h1 += b; h2 += c; h3 += d
            h4 += e; h5 += f; h6 += g; h7 += h
            off += 64
        }

        val out = ByteArray(28)
        val hs = intArrayOf(h0, h1, h2, h3, h4, h5, h6)
        for (i in 0 until 7) {
            val v = hs[i]
            out[i * 4] = ((v ushr 24) and 0xFF).toByte()
            out[i * 4 + 1] = ((v ushr 16) and 0xFF).toByte()
            out[i * 4 + 2] = ((v ushr 8) and 0xFF).toByte()
            out[i * 4 + 3] = (v and 0xFF).toByte()
        }
        return out
    }
}

package com.nexustools.kphp.optimizer

/**
 * Pure-Kotlin compile-time `pack(format, ...)` evaluator for Stage 1 / Stage 2 CTFE.
 * Returns raw packed bytes only if they round-trip losslessly as UTF-8 strings (so AST
 * [com.nexustools.kphp.parser.ast.PhpStringLit] folding never alters binary bytes).
 */
object PhpCompileTimePack {
    fun pack(format: String, args: List<PhpCompileTimeValue>): ByteArray? {
        val out = ArrayList<Byte>()
        var argIdx = 0
        var i = 0

        while (i < format.length) {
            val code = format[i++]
            if (code == ' ' || code == '\t' || code == '\n' || code == '\r') continue

            var repeatAll = false
            var count = 1
            if (i < format.length && format[i] == '*') {
                repeatAll = true
                i++
            } else {
                val start = i
                while (i < format.length && format[i] in '0'..'9') i++
                if (i > start) {
                    count = format.substring(start, i).toIntOrNull() ?: return null
                }
            }

            when (code) {
                'a', 'A' -> {
                    val str = args.getOrNull(argIdx++)?.toPhpString()?.encodeToByteArray() ?: return null
                    val targetLen = if (repeatAll) str.size else count
                    val padByte: Byte = if (code == 'a') 0 else 0x20
                    for (k in 0 until targetLen) {
                        out.add(if (k < str.size) str[k] else padByte)
                    }
                }
                'h', 'H' -> {
                    val str = args.getOrNull(argIdx++)?.toPhpString() ?: return null
                    val nibbles = if (repeatAll) str.length else count
                    val limit = minOf(nibbles, str.length)
                    var nIdx = 0
                    while (nIdx < limit) {
                        val n1 = hexVal(str[nIdx]) ?: return null
                        val n2 = if (nIdx + 1 < limit) (hexVal(str[nIdx + 1]) ?: return null) else 0
                        val b = if (code == 'h') ((n2 shl 4) or n1) else ((n1 shl 4) or n2)
                        out.add(b.toByte())
                        nIdx += 2
                    }
                }
                'c', 'C' -> {
                    val reps = if (repeatAll) (args.size - argIdx).coerceAtLeast(0) else count
                    repeat(reps) {
                        val v = args.getOrNull(argIdx++)?.toPhpInt() ?: return null
                        out.add((v and 0xFFL).toByte())
                    }
                }
                's', 'S', 'n', 'v' -> {
                    val reps = if (repeatAll) (args.size - argIdx).coerceAtLeast(0) else count
                    val bigEndian = (code == 'n')
                    repeat(reps) {
                        val v = args.getOrNull(argIdx++)?.toPhpInt() ?: return null
                        writeIntBytes(out, v, 2, bigEndian)
                    }
                }
                'l', 'L', 'N', 'V' -> {
                    val reps = if (repeatAll) (args.size - argIdx).coerceAtLeast(0) else count
                    val bigEndian = (code == 'N')
                    repeat(reps) {
                        val v = args.getOrNull(argIdx++)?.toPhpInt() ?: return null
                        writeIntBytes(out, v, 4, bigEndian)
                    }
                }
                'q', 'Q', 'J', 'P' -> {
                    val reps = if (repeatAll) (args.size - argIdx).coerceAtLeast(0) else count
                    val bigEndian = (code == 'J')
                    repeat(reps) {
                        val v = args.getOrNull(argIdx++)?.toPhpInt() ?: return null
                        writeIntBytes(out, v, 8, bigEndian)
                    }
                }
                'x' -> {
                    if (repeatAll) return null
                    repeat(count) { out.add(0) }
                }
                'X' -> {
                    if (repeatAll) return null
                    repeat(count) {
                        if (out.isEmpty()) return null
                        out.removeAt(out.lastIndex)
                    }
                }
                '@' -> {
                    if (repeatAll) return null
                    while (out.size < count) out.add(0)
                    while (out.size > count) out.removeAt(out.lastIndex)
                }
                else -> return null
            }
        }
        return out.toByteArray()
    }

    fun isLosslessUtf8(bytes: ByteArray): Boolean {
        val decoded = bytes.decodeToString()
        return decoded.encodeToByteArray().contentEquals(bytes)
    }

    private fun writeIntBytes(out: MutableList<Byte>, value: Long, byteCount: Int, bigEndian: Boolean) {
        if (bigEndian) {
            for (b in byteCount - 1 downTo 0) {
                out.add(((value ushr (b * 8)) and 0xFFL).toByte())
            }
        } else {
            for (b in 0 until byteCount) {
                out.add(((value ushr (b * 8)) and 0xFFL).toByte())
            }
        }
    }

    private fun hexVal(ch: Char): Int? = when (ch) {
        in '0'..'9' -> ch.code - '0'.code
        in 'a'..'f' -> ch.code - 'a'.code + 10
        in 'A'..'F' -> ch.code - 'A'.code + 10
        else -> null
    }
}

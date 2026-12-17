package com.nexustools.kphp.abi

/**
 * Portable ABI value representation exchanged across [KphpExtensionRegistrar]
 * and the C-ABI `KphpCValue` bridge without coupling `:extension-abi` to `:runtime`.
 */
sealed class KphpAbiValue {
    data object Null : KphpAbiValue()

    data class Bool(val value: Boolean) : KphpAbiValue()

    data class IntVal(val value: Long) : KphpAbiValue()

    data class FloatVal(val value: Double) : KphpAbiValue()

    data class Str(val value: String) : KphpAbiValue()

    data class Bytes(val value: ByteArray) : KphpAbiValue() {
        override fun equals(other: Any?): Boolean {
            if (this === other) return true
            if (other !is Bytes) return false
            return value.contentEquals(other.value)
        }

        override fun hashCode(): Int = value.contentHashCode()
    }

    fun asBoolean(): Boolean = when (this) {
        Null -> false
        is Bool -> value
        is IntVal -> value != 0L
        is FloatVal -> value != 0.0 && !value.isNaN()
        is Str -> value.isNotEmpty() && value != "0"
        is Bytes -> value.isNotEmpty() && !(value.size == 1 && value[0] == '0'.code.toByte())
    }

    fun asLong(): Long = when (this) {
        Null -> 0L
        is Bool -> if (value) 1L else 0L
        is IntVal -> value
        is FloatVal -> if (value.isNaN() || value.isInfinite()) 0L else value.toLong()
        is Str -> value.trim().toLongOrNull() ?: value.trim().toDoubleOrNull()?.toLong() ?: 0L
        is Bytes -> asString().let { s -> s.trim().toLongOrNull() ?: s.trim().toDoubleOrNull()?.toLong() ?: 0L }
    }

    fun asDouble(): Double = when (this) {
        Null -> 0.0
        is Bool -> if (value) 1.0 else 0.0
        is IntVal -> value.toDouble()
        is FloatVal -> value
        is Str -> value.trim().toDoubleOrNull() ?: 0.0
        is Bytes -> asString().trim().toDoubleOrNull() ?: 0.0
    }

    fun asString(): String = when (this) {
        Null -> ""
        is Bool -> if (value) "1" else ""
        is IntVal -> value.toString()
        is FloatVal -> {
            val s = value.toString()
            if (s.endsWith(".0")) s.dropLast(2) else s
        }
        is Str -> value
        is Bytes -> value.decodeToString()
    }

    fun asBytes(): ByteArray = when (this) {
        is Bytes -> value.copyOf()
        else -> asString().encodeToByteArray()
    }

    companion object {
        /**
         * Returns true when [bytes] forms strictly valid UTF-8 with no overlong,
         * surrogate, truncated, or invalid lead/continuation byte sequences.
         */
        fun isValidUtf8(bytes: ByteArray): Boolean {
            var i = 0
            val n = bytes.size
            while (i < n) {
                val b0 = bytes[i].toInt() and 0xFF
                if (b0 < 0x80) {
                    i++
                    continue
                }
                val expectedBytes: Int
                var codePoint: Int
                when {
                    (b0 and 0xE0) == 0xC0 -> {
                        expectedBytes = 2
                        codePoint = b0 and 0x1F
                        if (codePoint < 2) return false
                    }
                    (b0 and 0xF0) == 0xE0 -> {
                        expectedBytes = 3
                        codePoint = b0 and 0x0F
                    }
                    (b0 and 0xF8) == 0xF0 -> {
                        expectedBytes = 4
                        codePoint = b0 and 0x07
                    }
                    else -> return false
                }
                if (i + expectedBytes > n) return false
                for (j in 1 until expectedBytes) {
                    val bx = bytes[i + j].toInt() and 0xFF
                    if ((bx and 0xC0) != 0x80) return false
                    codePoint = (codePoint shl 6) or (bx and 0x3F)
                }
                if (expectedBytes == 3 && (codePoint < 0x800 || codePoint in 0xD800..0xDFFF)) return false
                if (expectedBytes == 4 && (codePoint < 0x10000 || codePoint > 0x10FFFF)) return false
                i += expectedBytes
            }
            return true
        }
    }
}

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
}

package com.nexustools.kphp.optimizer

import com.nexustools.kphp.parser.PhpSourceSpan
import com.nexustools.kphp.parser.ast.*

/**
 * Represents a compile-time constant PHP value produced and consumed by the two-stage optimizer.
 */
sealed class PhpCompileTimeValue {
    sealed interface ArrayKey

    data class IntKey(val value: Long) : ArrayKey
    data class StrKey(val value: String) : ArrayKey

    data object NullVal : PhpCompileTimeValue()
    data class BoolVal(val value: Boolean) : PhpCompileTimeValue()
    data class IntVal(val value: Long) : PhpCompileTimeValue()
    data class FloatVal(val value: Double) : PhpCompileTimeValue()
    data class StrVal(val value: String) : PhpCompileTimeValue()
    data class ArrayVal(val entries: Map<ArrayKey, PhpCompileTimeValue>) : PhpCompileTimeValue()

    /**
     * Exact PHP truthiness semantics: `false`, `0`, `0.0`, `""`, `"0"`, `[]`, `null` are falsy.
     */
    fun isTruthy(): Boolean = when (this) {
        NullVal -> false
        is BoolVal -> value
        is IntVal -> value != 0L
        is FloatVal -> value != 0.0 && !value.isNaN()
        is StrVal -> value.isNotEmpty() && value != "0"
        is ArrayVal -> entries.isNotEmpty()
    }

    fun toPhpBool(): Boolean = isTruthy()

    fun toPhpString(): String = when (this) {
        NullVal -> ""
        is BoolVal -> if (value) "1" else ""
        is IntVal -> value.toString()
        is FloatVal -> formatFloat(value)
        is StrVal -> value
        is ArrayVal -> "Array"
    }

    fun toPhpInt(): Long = when (this) {
        NullVal -> 0L
        is BoolVal -> if (value) 1L else 0L
        is IntVal -> value
        is FloatVal -> if (value.isNaN() || value.isInfinite()) 0L else value.toLong()
        is StrVal -> parsePhpLeadingDouble(value).toLong()
        is ArrayVal -> if (entries.isEmpty()) 0L else 1L
    }

    fun toPhpFloat(): Double = when (this) {
        NullVal -> 0.0
        is BoolVal -> if (value) 1.0 else 0.0
        is IntVal -> value.toDouble()
        is FloatVal -> value
        is StrVal -> parsePhpLeadingDouble(value)
        is ArrayVal -> if (entries.isEmpty()) 0.0 else 1.0
    }

    fun strictEquals(other: PhpCompileTimeValue): Boolean = when {
        this is NullVal && other is NullVal -> true
        this is BoolVal && other is BoolVal -> value == other.value
        this is IntVal && other is IntVal -> value == other.value
        this is FloatVal && other is FloatVal -> value == other.value
        this is StrVal && other is StrVal -> value == other.value
        this is ArrayVal && other is ArrayVal -> {
            if (entries.size != other.entries.size) false
            else {
                val itA = entries.entries.iterator()
                val itB = other.entries.entries.iterator()
                var same = true
                while (itA.hasNext() && itB.hasNext()) {
                    val a = itA.next()
                    val b = itB.next()
                    if (a.key != b.key || !a.value.strictEquals(b.value)) {
                        same = false
                        break
                    }
                }
                same
            }
        }
        else -> false
    }

    fun looseEquals(other: PhpCompileTimeValue): Boolean {
        if (this is BoolVal || other is BoolVal) {
            return this.toPhpBool() == other.toPhpBool()
        }
        if (this is NullVal && other is NullVal) return true
        if (this is NullVal) return !other.isTruthy()
        if (other is NullVal) return !this.isTruthy()

        if (this is IntVal && other is IntVal) return value == other.value
        if ((this is IntVal || this is FloatVal) && (other is IntVal || other is FloatVal)) {
            return this.toPhpFloat() == other.toPhpFloat()
        }
        if (this is StrVal && other is StrVal) {
            val n1 = parseNumericString(value)
            val n2 = parseNumericString(other.value)
            if (n1 != null && n2 != null) return n1 == n2
            return value == other.value
        }
        if ((this is IntVal || this is FloatVal) && other is StrVal) {
            val n = parseNumericString(other.value) ?: return false
            return this.toPhpFloat() == n
        }
        if (this is StrVal && (other is IntVal || other is FloatVal)) {
            val n = parseNumericString(value) ?: return false
            return n == other.toPhpFloat()
        }
        if (this is ArrayVal && other is ArrayVal) {
            if (entries.size != other.entries.size) return false
            return entries.all { (k, v) ->
                val ov = other.entries[k] ?: return@all false
                v.looseEquals(ov)
            }
        }
        return false
    }

    fun phpCompare(other: PhpCompileTimeValue): Int? {
        if (this is BoolVal || other is BoolVal || this is NullVal || other is NullVal) {
            val a = if (this.toPhpBool()) 1 else 0
            val b = if (other.toPhpBool()) 1 else 0
            return a.compareTo(b)
        }
        if ((this is IntVal || this is FloatVal) && (other is IntVal || other is FloatVal)) {
            val da = this.toPhpFloat()
            val db = other.toPhpFloat()
            if (da.isNaN() || db.isNaN()) return null
            return da.compareTo(db)
        }
        if (this is StrVal && other is StrVal) {
            val n1 = parseNumericString(value)
            val n2 = parseNumericString(other.value)
            if (n1 != null && n2 != null) return n1.compareTo(n2)
            return value.compareTo(other.value)
        }
        if ((this is IntVal || this is FloatVal) && other is StrVal) {
            val n = parseNumericString(other.value)
            if (n != null) return this.toPhpFloat().compareTo(n)
            // PHP 8: number compared to non-numeric string
            return this.toPhpString().compareTo(other.value)
        }
        if (this is StrVal && (other is IntVal || other is FloatVal)) {
            val n = parseNumericString(value)
            if (n != null) return n.compareTo(other.toPhpFloat())
            return value.compareTo(other.toPhpString())
        }
        return null
    }

    fun toAstNode(span: PhpSourceSpan = PhpSourceSpan.UNKNOWN): PhpExpression = when (this) {
        NullVal -> PhpNullLit(span)
        is BoolVal -> PhpBoolLit(value, span)
        is IntVal -> PhpIntLit(value, value.toString(), span)
        is FloatVal -> when {
            value.isNaN() -> PhpNameExpr("NAN", span = span)
            value == Double.POSITIVE_INFINITY -> PhpNameExpr("INF", span = span)
            value == Double.NEGATIVE_INFINITY -> PhpUnaryExpr("-", PhpNameExpr("INF", span = span), span = span)
            else -> PhpFloatLit(value, formatFloat(value), span)
        }
        is StrVal -> PhpStringLit(value, span = span)
        is ArrayVal -> {
            var sequential = true
            var idx = 0L
            for (k in entries.keys) {
                if (k != IntKey(idx)) {
                    sequential = false
                    break
                }
                idx++
            }
            val items = entries.entries.map { (k, v) ->
                val keyNode = if (sequential) {
                    null
                } else {
                    when (k) {
                        is IntKey -> PhpIntLit(k.value, k.value.toString(), span)
                        is StrKey -> PhpStringLit(k.value, span = span)
                    }
                }
                PhpArrayItemNode(key = keyNode, value = v.toAstNode(span), span = span)
            }
            PhpArrayExpr(items = items, isShortSyntax = true, span = span)
        }
    }

    companion object {
        fun normalizeArrayKey(key: PhpCompileTimeValue): ArrayKey? = when (key) {
            is IntVal -> IntKey(key.value)
            is FloatVal -> if (key.value.isNaN() || key.value.isInfinite()) IntKey(0L) else IntKey(key.value.toLong())
            is BoolVal -> IntKey(if (key.value) 1L else 0L)
            NullVal -> StrKey("")
            is StrVal -> parseCanonicalIntKey(key.value)?.let { IntKey(it) } ?: StrKey(key.value)
            is ArrayVal -> null
        }

        fun fromRawItems(rawEntries: List<Pair<PhpCompileTimeValue?, PhpCompileTimeValue>>): ArrayVal? {
            val map = LinkedHashMap<ArrayKey, PhpCompileTimeValue>()
            var nextAutoIndex = 0L
            for ((rawKey, value) in rawEntries) {
                val key: ArrayKey = if (rawKey == null) {
                    val assigned = IntKey(nextAutoIndex)
                    nextAutoIndex++
                    assigned
                } else {
                    val normalized = normalizeArrayKey(rawKey) ?: return null
                    if (normalized is IntKey && normalized.value >= nextAutoIndex) {
                        nextAutoIndex = normalized.value + 1L
                    }
                    normalized
                }
                map[key] = value
            }
            return ArrayVal(map)
        }

        fun parseNumericString(raw: String): Double? {
            val s = raw.trim()
            if (s.isEmpty()) return null
            var i = 0
            if (s[i] == '+' || s[i] == '-') i++
            if (i >= s.length) return null
            var hasDigits = false
            while (i < s.length && s[i] in '0'..'9') {
                hasDigits = true
                i++
            }
            if (i < s.length && s[i] == '.') {
                i++
                while (i < s.length && s[i] in '0'..'9') {
                    hasDigits = true
                    i++
                }
            }
            if (!hasDigits) return null
            if (i < s.length && (s[i] == 'e' || s[i] == 'E')) {
                i++
                if (i < s.length && (s[i] == '+' || s[i] == '-')) i++
                var expDigits = false
                while (i < s.length && s[i] in '0'..'9') {
                    expDigits = true
                    i++
                }
                if (!expDigits) return null
            }
            if (i != s.length) return null
            return s.toDoubleOrNull()
        }

        private fun parsePhpLeadingDouble(raw: String): Double {
            val s = raw.trimStart()
            if (s.isEmpty()) return 0.0
            var i = 0
            if (s[i] == '+' || s[i] == '-') i++
            var hasDigits = false
            while (i < s.length && s[i] in '0'..'9') {
                hasDigits = true
                i++
            }
            if (i < s.length && s[i] == '.') {
                i++
                while (i < s.length && s[i] in '0'..'9') {
                    hasDigits = true
                    i++
                }
            }
            if (!hasDigits) return 0.0
            if (i < s.length && (s[i] == 'e' || s[i] == 'E')) {
                val expStart = i
                i++
                if (i < s.length && (s[i] == '+' || s[i] == '-')) i++
                var expDigits = false
                while (i < s.length && s[i] in '0'..'9') {
                    expDigits = true
                    i++
                }
                if (!expDigits) i = expStart
            }
            return s.substring(0, i).toDoubleOrNull() ?: 0.0
        }

        private fun parseCanonicalIntKey(s: String): Long? {
            if (s.isEmpty()) return null
            if (s == "0") return 0L
            if (s[0] == '0' || s[0] == '+') return null
            if (s.startsWith("-0")) return null
            return s.toLongOrNull()
        }

        private fun formatFloat(d: Double): String {
            if (d == 0.0) return "0"
            val str = d.toString()
            return if (str.endsWith(".0")) str.dropLast(2) else str
        }
    }
}

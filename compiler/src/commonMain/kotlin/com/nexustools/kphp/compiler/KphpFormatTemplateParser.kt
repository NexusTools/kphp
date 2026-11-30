package com.nexustools.kphp.compiler

import com.nexustools.jitdynamo.ir.DynamoFormatTemplateDescriptor
import com.nexustools.jitdynamo.ir.DynamoFormatTemplateKind
import com.nexustools.kphp.runtime.PhpContext
import com.nexustools.kphp.runtime.PhpLiteralCell
import com.nexustools.kphp.runtime.PhpReference
import com.nexustools.kphp.runtime.PhpValue
import kotlin.math.abs
import kotlin.math.roundToLong

/**
 * Compile-time pre-parser and runtime evaluator for constant `sprintf`/`printf`/`vsprintf`,
 * `pack`/`unpack`, and `date`/`gmdate` format strings, producing [DynamoFormatTemplateDescriptor]s
 * for IR embedding (`LOAD_FORMAT_TEMPLATE`) and zero-reparse runtime execution.
 */
object KphpFormatTemplateParser {
    sealed class SprintfOp {
        data class Literal(val text: String) : SprintfOp()
        data class Placeholder(
            val argIndex: Int?,
            val plusSign: Boolean,
            val leftAlign: Boolean,
            val padChar: Char,
            val width: Int?,
            val precision: Int?,
            val specifier: Char
        ) : SprintfOp()
    }

    data class PackOp(
        val code: Char,
        val count: Int,
        val isStar: Boolean
    )

    sealed class DateOp {
        data class Literal(val text: String) : DateOp()
        data class Token(val code: Char) : DateOp()
    }

    fun buildDescriptor(kind: DynamoFormatTemplateKind, rawPattern: String): DynamoFormatTemplateDescriptor {
        val segments = when (kind) {
            DynamoFormatTemplateKind.SPRINTF -> encodeSprintfSegments(parseSprintf(rawPattern))
            DynamoFormatTemplateKind.PACK -> encodePackSegments(parsePack(rawPattern))
            DynamoFormatTemplateKind.DATE -> encodeDateSegments(parseDate(rawPattern))
        }
        return DynamoFormatTemplateDescriptor(
            kind = kind,
            rawPattern = rawPattern,
            segments = segments
        )
    }

    fun compileDescriptor(descriptor: DynamoFormatTemplateDescriptor): KphpCompiledTemplateObject =
        when (descriptor.kind) {
            DynamoFormatTemplateKind.SPRINTF -> KphpCompiledTemplateObject(
                kind = descriptor.kind,
                rawPattern = descriptor.rawPattern,
                sprintfOps = parseSprintf(descriptor.rawPattern)
            )
            DynamoFormatTemplateKind.PACK -> KphpCompiledTemplateObject(
                kind = descriptor.kind,
                rawPattern = descriptor.rawPattern,
                packOps = parsePack(descriptor.rawPattern)
            )
            DynamoFormatTemplateKind.DATE -> KphpCompiledTemplateObject(
                kind = descriptor.kind,
                rawPattern = descriptor.rawPattern,
                dateOps = parseDate(descriptor.rawPattern)
            )
        }

    fun parseSprintf(pattern: String): List<SprintfOp> {
        val ops = mutableListOf<SprintfOp>()
        val literal = StringBuilder()
        var i = 0
        while (i < pattern.length) {
            val ch = pattern[i]
            if (ch != '%') {
                literal.append(ch)
                i++
                continue
            }
            if (i + 1 < pattern.length && pattern[i + 1] == '%') {
                literal.append('%')
                i += 2
                continue
            }
            if (literal.isNotEmpty()) {
                ops.add(SprintfOp.Literal(literal.toString()))
                literal.setLength(0)
            }
            var j = i + 1
            var argPos: Int? = null
            val dollarIdx = findArgIndexEnd(pattern, j)
            if (dollarIdx > 0) {
                argPos = pattern.substring(j, dollarIdx).toIntOrNull()?.minus(1)
                j = dollarIdx + 1
            }
            var plusSign = false
            var leftAlign = false
            var padChar = ' '
            while (j < pattern.length) {
                when (pattern[j]) {
                    '+' -> { plusSign = true; j++ }
                    '-' -> { leftAlign = true; j++ }
                    '0' -> { padChar = '0'; j++ }
                    ' ' -> { padChar = ' '; j++ }
                    '\'' -> {
                        if (j + 1 < pattern.length) {
                            padChar = pattern[j + 1]
                            j += 2
                        } else {
                            j++
                        }
                    }
                    else -> break
                }
            }
            var width: Int? = null
            val wStart = j
            while (j < pattern.length && pattern[j].isDigit()) j++
            if (j > wStart) {
                width = pattern.substring(wStart, j).toIntOrNull()
            }
            var precision: Int? = null
            if (j < pattern.length && pattern[j] == '.') {
                j++
                val pStart = j
                while (j < pattern.length && pattern[j].isDigit()) j++
                precision = if (j > pStart) pattern.substring(pStart, j).toIntOrNull() ?: 0 else 0
            }
            val spec = if (j < pattern.length) pattern[j++] else '%'
            ops.add(SprintfOp.Placeholder(argPos, plusSign, leftAlign, padChar, width, precision, spec))
            i = j
        }
        if (literal.isNotEmpty()) {
            ops.add(SprintfOp.Literal(literal.toString()))
        }
        return ops
    }

    fun evalSprintf(compiled: KphpCompiledTemplateObject, args: List<PhpValue>, context: PhpContext): String {
        val sb = StringBuilder()
        var nextArgIdx = 0
        for (op in compiled.sprintfOps) {
            when (op) {
                is SprintfOp.Literal -> sb.append(op.text)
                is SprintfOp.Placeholder -> {
                    val idx = op.argIndex ?: nextArgIdx++
                    val arg = args.getOrNull(idx) ?: PhpValue.PhpNull
                    sb.append(formatPlaceholder(op, arg, context))
                }
            }
        }
        return sb.toString()
    }

    fun parsePack(format: String): List<PackOp> {
        val ops = mutableListOf<PackOp>()
        var i = 0
        while (i < format.length) {
            val code = format[i++]
            if (code.isWhitespace()) continue
            var isStar = false
            var count = 1
            if (i < format.length && format[i] == '*') {
                isStar = true
                i++
            } else if (i < format.length && format[i].isDigit()) {
                val start = i
                while (i < format.length && format[i].isDigit()) i++
                count = format.substring(start, i).toIntOrNull() ?: 1
            }
            ops.add(PackOp(code, count, isStar))
        }
        return ops
    }

    fun evalPack(compiled: KphpCompiledTemplateObject, args: List<PhpValue>, context: PhpContext): ByteArray {
        val full = ArrayList<PhpReference>(1 + args.size)
        full.add(PhpLiteralCell(PhpValue.PhpString.fromString(compiled.rawPattern)))
        for (a in args) {
            full.add(PhpLiteralCell(a))
        }
        val packed = context.callFunction("pack", full)
        return (packed as? PhpValue.PhpString)?.asBytes() ?: packed.toPhpString(context).encodeToByteArray()
    }

    fun parseDate(format: String): List<DateOp> {
        val ops = mutableListOf<DateOp>()
        val literal = StringBuilder()
        var i = 0
        while (i < format.length) {
            val ch = format[i]
            if (ch == '\\' && i + 1 < format.length) {
                literal.append(format[i + 1])
                i += 2
                continue
            }
            if (isDateToken(ch)) {
                if (literal.isNotEmpty()) {
                    ops.add(DateOp.Literal(literal.toString()))
                    literal.setLength(0)
                }
                ops.add(DateOp.Token(ch))
            } else {
                literal.append(ch)
            }
            i++
        }
        if (literal.isNotEmpty()) {
            ops.add(DateOp.Literal(literal.toString()))
        }
        return ops
    }

    fun evalDate(compiled: KphpCompiledTemplateObject, timestamp: Long?, isGmt: Boolean, context: PhpContext): String {
        val args = mutableListOf<PhpReference>(
            PhpLiteralCell(PhpValue.PhpString.fromString(compiled.rawPattern))
        )
        if (timestamp != null) {
            args.add(PhpLiteralCell(PhpValue.PhpInt(timestamp)))
        }
        val res = context.callFunction(if (isGmt) "gmdate" else "date", args)
        return res.toPhpString(context)
    }

    private fun formatPlaceholder(op: SprintfOp.Placeholder, arg: PhpValue, context: PhpContext): String {
        val raw = when (op.specifier) {
            's' -> {
                val s = arg.toPhpString(context)
                val p = op.precision
                if (p != null && p < s.length) s.substring(0, p) else s
            }
            'd', 'i' -> {
                val n = arg.toPhpInt()
                if (op.plusSign && n >= 0L) "+$n" else n.toString()
            }
            'u' -> arg.toPhpInt().toULong().toString()
            'x' -> arg.toPhpInt().toULong().toString(16)
            'X' -> arg.toPhpInt().toULong().toString(16).uppercase()
            'o' -> arg.toPhpInt().toULong().toString(8)
            'b' -> arg.toPhpInt().toULong().toString(2)
            'c' -> (arg.toPhpInt().toInt() and 0xFF).toChar().toString()
            'f', 'F' -> formatFloat(arg.toPhpFloat(), op.precision ?: 6, op.plusSign)
            else -> arg.toPhpString(context)
        }
        val w = op.width ?: return raw
        if (raw.length >= w) return raw
        val padCount = w - raw.length
        val padStr = op.padChar.toString().repeat(padCount)
        return if (op.leftAlign) {
            raw + " ".repeat(padCount)
        } else if (op.padChar == '0' && (raw.startsWith("-") || raw.startsWith("+"))) {
            raw[0] + padStr + raw.substring(1)
        } else {
            padStr + raw
        }
    }

    private fun formatFloat(value: Double, precision: Int, plusSign: Boolean): String {
        val p = precision.coerceIn(0, 12)
        val sign = when {
            value < 0.0 -> "-"
            plusSign -> "+"
            else -> ""
        }
        val absVal = abs(value)
        if (p == 0) {
            return sign + absVal.roundToLong().toString()
        }
        var scale = 1.0
        repeat(p) { scale *= 10.0 }
        val scaled = (absVal * scale).roundToLong()
        val intPart = scaled / scale.toLong()
        val fracPart = (scaled % scale.toLong()).toString().padStart(p, '0')
        return "$sign$intPart.$fracPart"
    }

    private fun findArgIndexEnd(pattern: String, start: Int): Int {
        var j = start
        while (j < pattern.length && pattern[j].isDigit()) j++
        return if (j > start && j < pattern.length && pattern[j] == '$') j else -1
    }

    private fun isDateToken(ch: Char): Boolean = ch in "dDjlNSwzWFmMntLoXxYyaABgGhHisuvceIOPTZcrU"

    private fun encodeSprintfSegments(ops: List<SprintfOp>): List<String> = ops.map { op ->
        when (op) {
            is SprintfOp.Literal -> "L:${op.text}"
            is SprintfOp.Placeholder -> "P:${op.argIndex ?: -1}:${op.specifier}:${op.width ?: -1}:${op.precision ?: -1}"
        }
    }

    private fun encodePackSegments(ops: List<PackOp>): List<String> = ops.map { op ->
        "${op.code}:${if (op.isStar) "*" else op.count.toString()}"
    }

    private fun encodeDateSegments(ops: List<DateOp>): List<String> = ops.map { op ->
        when (op) {
            is DateOp.Literal -> "L:${op.text}"
            is DateOp.Token -> "T:${op.code}"
        }
    }
}

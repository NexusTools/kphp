package com.nexustools.kphp.extensions.session

import com.nexustools.kphp.runtime.PhpContext
import com.nexustools.kphp.runtime.PhpLiteralCell
import com.nexustools.kphp.runtime.PhpValue

/**
 * Pure-Kotlin PHP `php` session handler serializer (`key|serialized_value`) and
 * `php_serialize` codec delegating value serialization to `serialize()` / `unserialize()`
 * while preserving exact raw byte payloads.
 */
object PhpSessionSerializer {
    fun encodeBytes(ctx: PhpContext, sessionArray: PhpValue.PhpArray): ByteArray {
        val out = ArrayList<Byte>(64)
        for ((key, value) in sessionArray.entriesList()) {
            val keyStr = key.toString()
            if ('|' in keyStr || '!' in keyStr) continue
            for (b in keyStr.encodeToByteArray()) out.add(b)
            out.add('|'.code.toByte())
            val serializedBytes = ctx.callFunction("serialize", listOf(PhpLiteralCell(value))).toPhpBytes()
            for (b in serializedBytes) out.add(b)
        }
        return out.toByteArray()
    }

    fun encode(ctx: PhpContext, sessionArray: PhpValue.PhpArray): String =
        encodeBytes(ctx, sessionArray).decodeToString()

    fun decodeBytes(ctx: PhpContext, raw: ByteArray, target: PhpValue.PhpArray): Boolean {
        if (raw.isEmpty()) return true
        var pos = 0
        val pipeByte = '|'.code.toByte()
        while (pos < raw.size) {
            var pipe = pos
            while (pipe < raw.size && raw[pipe] != pipeByte) pipe++
            if (pipe >= raw.size) return false
            val key = raw.decodeToString(pos, pipe)
            pos = pipe + 1
            val valueEnd = findSerializedValueEnd(raw, pos) ?: return false
            val chunk = raw.copyOfRange(pos, valueEnd)
            val valDecoded = ctx.callFunction("unserialize", listOf(PhpLiteralCell(PhpValue.PhpString.fromBytes(chunk))))
            target[key] = valDecoded
            pos = valueEnd
        }
        return true
    }

    fun decode(ctx: PhpContext, raw: String, target: PhpValue.PhpArray): Boolean =
        decodeBytes(ctx, raw.encodeToByteArray(), target)

    private fun findSerializedValueEnd(s: ByteArray, start: Int): Int? {
        if (start >= s.size) return null
        return when (s[start].toInt().toChar()) {
            'N' -> {
                if (start + 1 < s.size && s[start + 1] == ';'.code.toByte()) start + 2 else null
            }
            'b', 'i', 'd' -> {
                var semi = start + 2
                while (semi < s.size && s[semi] != ';'.code.toByte()) semi++
                if (semi >= s.size) null else semi + 1
            }
            's' -> {
                val colon1 = indexOfByte(s, ':'.code.toByte(), start + 2) ?: return null
                val len = s.decodeToString(start + 2, colon1).toIntOrNull() ?: return null
                if (len < 0) return null
                val quoteStart = colon1 + 1
                if (quoteStart >= s.size || s[quoteStart] != '"'.code.toByte()) return null
                val closePos = quoteStart + 1 + len
                if (closePos + 1 >= s.size || s[closePos] != '"'.code.toByte() || s[closePos + 1] != ';'.code.toByte()) return null
                closePos + 2
            }
            'a' -> {
                val colon1 = indexOfByte(s, ':'.code.toByte(), start + 2) ?: return null
                val count = s.decodeToString(start + 2, colon1).toIntOrNull() ?: return null
                if (count < 0) return null
                var cur = colon1 + 1
                if (cur >= s.size || s[cur] != '{'.code.toByte()) return null
                cur++
                for (i in 0 until count * 2) {
                    cur = findSerializedValueEnd(s, cur) ?: return null
                }
                if (cur >= s.size || s[cur] != '}'.code.toByte()) return null
                cur + 1
            }
            'O' -> {
                val c1 = indexOfByte(s, ':'.code.toByte(), start + 2) ?: return null
                val nameLen = s.decodeToString(start + 2, c1).toIntOrNull() ?: return null
                if (nameLen < 0) return null
                val q1 = c1 + 1
                if (q1 >= s.size || s[q1] != '"'.code.toByte()) return null
                val nameEnd = q1 + 1 + nameLen
                if (nameEnd + 1 >= s.size || s[nameEnd] != '"'.code.toByte() || s[nameEnd + 1] != ':'.code.toByte()) return null
                val propCountStart = nameEnd + 2
                val c2 = indexOfByte(s, ':'.code.toByte(), propCountStart) ?: return null
                val propCount = s.decodeToString(propCountStart, c2).toIntOrNull() ?: return null
                if (propCount < 0) return null
                var cur = c2 + 1
                if (cur >= s.size || s[cur] != '{'.code.toByte()) return null
                cur++
                for (i in 0 until propCount * 2) {
                    cur = findSerializedValueEnd(s, cur) ?: return null
                }
                if (cur >= s.size || s[cur] != '}'.code.toByte()) return null
                cur + 1
            }
            else -> null
        }
    }

    private fun indexOfByte(bytes: ByteArray, target: Byte, fromIndex: Int): Int? {
        var i = fromIndex
        while (i < bytes.size) {
            if (bytes[i] == target) return i
            i++
        }
        return null
    }
}

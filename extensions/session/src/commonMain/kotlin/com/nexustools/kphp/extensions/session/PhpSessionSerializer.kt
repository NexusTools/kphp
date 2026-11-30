package com.nexustools.kphp.extensions.session

import com.nexustools.kphp.runtime.PhpContext
import com.nexustools.kphp.runtime.PhpLiteralCell
import com.nexustools.kphp.runtime.PhpValue

/**
 * Pure-Kotlin PHP `php` session handler serializer (`key|serialized_value`) and
 * `php_serialize` codec delegating value serialization to `serialize()` / `unserialize()`.
 */
object PhpSessionSerializer {
    fun encode(ctx: PhpContext, sessionArray: PhpValue.PhpArray): String {
        val sb = StringBuilder()
        for ((key, value) in sessionArray.entriesList()) {
            val keyStr = key.toString()
            if ('|' in keyStr || '!' in keyStr) continue
            val serialized = ctx.callFunction("serialize", listOf(PhpLiteralCell(value))).toPhpString(ctx)
            sb.append(keyStr).append('|').append(serialized)
        }
        return sb.toString()
    }

    fun decode(ctx: PhpContext, raw: String, target: PhpValue.PhpArray): Boolean {
        if (raw.isEmpty()) return true
        var pos = 0
        while (pos < raw.length) {
            val pipe = raw.indexOf('|', pos)
            if (pipe < 0) return false
            val key = raw.substring(pos, pipe)
            pos = pipe + 1
            val valueEnd = findSerializedValueEnd(raw, pos) ?: return false
            val chunk = raw.substring(pos, valueEnd)
            val valDecoded = ctx.callFunction("unserialize", listOf(PhpLiteralCell(PhpValue.PhpString.fromString(chunk))))
            target[key] = valDecoded
            pos = valueEnd
        }
        return true
    }

    private fun findSerializedValueEnd(s: String, start: Int): Int? {
        if (start >= s.length) return null
        return when (s[start]) {
            'N' -> {
                if (start + 1 < s.length && s[start + 1] == ';') start + 2 else null
            }
            'b', 'i', 'd' -> {
                val semi = s.indexOf(';', start + 2)
                if (semi < 0) null else semi + 1
            }
            's' -> {
                val colon1 = s.indexOf(':', start + 2)
                if (colon1 < 0) return null
                val len = s.substring(start + 2, colon1).toIntOrNull() ?: return null
                // Format: s:LEN:"BYTES";
                val quoteStart = colon1 + 1
                if (quoteStart >= s.length || s[quoteStart] != '"') return null
                val closePos = findStringCloseByByteLen(s, quoteStart + 1, len) ?: return null
                if (closePos + 1 >= s.length || s[closePos] != '"' || s[closePos + 1] != ';') return null
                closePos + 2
            }
            'a' -> {
                val colon1 = s.indexOf(':', start + 2)
                if (colon1 < 0) return null
                val count = s.substring(start + 2, colon1).toIntOrNull() ?: return null
                var cur = colon1 + 1
                if (cur >= s.length || s[cur] != '{') return null
                cur++
                for (i in 0 until count * 2) {
                    cur = findSerializedValueEnd(s, cur) ?: return null
                }
                if (cur >= s.length || s[cur] != '}') return null
                cur + 1
            }
            'O' -> {
                val c1 = s.indexOf(':', start + 2)
                if (c1 < 0) return null
                val nameLen = s.substring(start + 2, c1).toIntOrNull() ?: return null
                val q1 = c1 + 1
                if (q1 >= s.length || s[q1] != '"') return null
                val nameEnd = findStringCloseByByteLen(s, q1 + 1, nameLen) ?: return null
                if (nameEnd + 1 >= s.length || s[nameEnd] != '"' || s[nameEnd + 1] != ':') return null
                val propCountStart = nameEnd + 2
                val c2 = s.indexOf(':', propCountStart)
                if (c2 < 0) return null
                val propCount = s.substring(propCountStart, c2).toIntOrNull() ?: return null
                var cur = c2 + 1
                if (cur >= s.length || s[cur] != '{') return null
                cur++
                for (i in 0 until propCount * 2) {
                    cur = findSerializedValueEnd(s, cur) ?: return null
                }
                if (cur >= s.length || s[cur] != '}') return null
                cur + 1
            }
            else -> null
        }
    }

    private fun findStringCloseByByteLen(s: String, startCharIdx: Int, byteLen: Int): Int? {
        var idx = startCharIdx
        var bytesSeen = 0
        while (idx < s.length && bytesSeen < byteLen) {
            val ch = s[idx]
            val cpBytes: Int
            if (ch.isHighSurrogate() && idx + 1 < s.length && s[idx + 1].isLowSurrogate()) {
                cpBytes = 4
                idx += 2
            } else {
                val c = ch.code
                cpBytes = when {
                    c <= 0x7F -> 1
                    c <= 0x7FF -> 2
                    else -> 3
                }
                idx++
            }
            bytesSeen += cpBytes
        }
        return if (bytesSeen == byteLen) idx else null
    }
}

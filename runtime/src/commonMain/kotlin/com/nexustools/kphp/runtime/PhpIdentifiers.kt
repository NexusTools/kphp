package com.nexustools.kphp.runtime

/**
 * Reversible PHP identifier, namespace (`$$`), method, and property name encoding helpers.
 */
object PhpIdentifiers {
    private const val HEX_CHARS = "0123456789ABCDEF"

    /**
     * Normalizes a PHP symbol name (class, interface, trait, enum, function) for case-insensitive
     * registry lookup, stripping leading `\` and converting `\` namespace separators to `$$`.
     * Intended strictly for dynamic runtime lookups; static call sites should pre-canonicalize.
     */
    fun normalizeRegistryName(name: String): String {
        val len = name.length
        var start = 0
        while (start < len && name[start] == '\\') start++
        if (start >= len) return ""

        var needsTransform = false
        var hasNonAsciiUpper = false
        for (i in start until len) {
            val ch = name[i]
            if (ch == '\\' || ch in 'A'..'Z') {
                needsTransform = true
            } else if (ch.code > 0x7F && ch.lowercaseChar() != ch) {
                needsTransform = true
                hasNonAsciiUpper = true
            }
        }
        if (!needsTransform) {
            return if (start == 0) name else name.substring(start)
        }
        val sb = StringBuilder(len - start + 8)
        for (i in start until len) {
            val ch = name[i]
            when {
                ch == '\\' -> sb.append("$$")
                ch in 'A'..'Z' -> sb.append((ch.code + 32).toChar())
                hasNonAsciiUpper && ch.code > 0x7F -> sb.append(ch.lowercaseChar())
                else -> sb.append(ch)
            }
        }
        return sb.toString()
    }

    /**
     * Normalizes a PHP 8 exact case-sensitive constant name: if a namespace prefix exists
     * (`\` or `$$`), lowercases ONLY the namespace prefix segments and converts `\` to `$$`
     * while preserving exact casing of the short constant name.
     */
    fun normalizeConstantName(name: String): String {
        val len = name.length
        var start = 0
        while (start < len && name[start] == '\\') start++
        if (start >= len) return ""

        var lastSepEnd = -1
        var prefixEnd = -1
        var i = start
        while (i < len) {
            val ch = name[i]
            if (ch == '\\') {
                prefixEnd = i
                lastSepEnd = i + 1
            } else if (ch == '$' && i + 1 < len && name[i + 1] == '$') {
                prefixEnd = i
                lastSepEnd = i + 2
                i += 2
                continue
            }
            i++
        }
        if (lastSepEnd < 0) {
            return if (start == 0) name else name.substring(start)
        }
        if (prefixEnd <= start) {
            return name.substring(lastSepEnd)
        }

        var needsPrefixTransform = false
        var hasNonAsciiUpper = false
        for (p in start until prefixEnd) {
            val ch = name[p]
            if (ch == '\\' || ch in 'A'..'Z') {
                needsPrefixTransform = true
            } else if (ch.code > 0x7F && ch.lowercaseChar() != ch) {
                needsPrefixTransform = true
                hasNonAsciiUpper = true
            }
        }
        if (!needsPrefixTransform && lastSepEnd - prefixEnd == 2 && name[prefixEnd] == '$') {
            return if (start == 0) name else name.substring(start)
        }

        val sb = StringBuilder(len - start + 4)
        for (p in start until prefixEnd) {
            val ch = name[p]
            when {
                ch == '\\' -> sb.append("$$")
                ch in 'A'..'Z' -> sb.append((ch.code + 32).toChar())
                hasNonAsciiUpper && ch.code > 0x7F -> sb.append(ch.lowercaseChar())
                else -> sb.append(ch)
            }
        }
        sb.append("$$")
        sb.append(name, lastSepEnd, len)
        return sb.toString()
    }

    /**
     * Returns true if [key] is already in canonical lowercase registry form (`ns$$sub$$name` or `name`)
     * with no leading or embedded `\` separators and no uppercase characters.
     */
    fun isCanonicalLowercaseKey(key: String): Boolean {
        if (key.isEmpty()) return false
        for (i in 0 until key.length) {
            val ch = key[i]
            if (ch == '\\' || ch in 'A'..'Z') return false
            if (ch.code > 0x7F && ch.lowercaseChar() != ch) return false
        }
        return true
    }

    /**
     * Returns true if [key] is a canonical PHP 8 constant key (lowercase namespace prefix with `$$`
     * separators if scoped, and no `\` characters).
     */
    fun isCanonicalConstantKey(key: String): Boolean {
        if (key.isEmpty()) return false
        if (key.indexOf('\\') >= 0) return false
        val dollarIdx = key.lastIndexOf("$$")
        if (dollarIdx < 0) return true
        for (i in 0 until dollarIdx) {
            val ch = key[i]
            if (ch in 'A'..'Z') return false
            if (ch.code > 0x7F && ch.lowercaseChar() != ch) return false
        }
        return true
    }

    /**
     * Returns [value] unchanged without allocation when it contains no uppercase characters.
     */
    fun toLowercaseAsciiIfNeeded(value: String): String {
        val len = value.length
        var firstUpper = -1
        for (i in 0 until len) {
            val ch = value[i]
            if (ch in 'A'..'Z') {
                if (firstUpper < 0) firstUpper = i
            } else if (ch.code > 0x7F && ch.lowercaseChar() != ch) {
                return value.lowercase()
            }
        }
        if (firstUpper < 0) return value
        val chars = CharArray(len)
        for (i in 0 until firstUpper) chars[i] = value[i]
        for (i in firstUpper until len) {
            val ch = value[i]
            chars[i] = if (ch in 'A'..'Z') (ch.code + 32).toChar() else ch
        }
        return chars.concatToString()
    }

    /**
     * Normalizes a PHP namespace-qualified display name, stripping leading `\`.
     */
    fun normalizeQualifiedName(name: String): String =
        if (name.startsWith('\\')) name.trimStart('\\') else name

    /**
     * Extracts the short (unqualified) name from a namespace-qualified PHP symbol name.
     */
    fun shortName(name: String): String {
        val clean = normalizeQualifiedName(name)
        val slash = clean.lastIndexOf('\\')
        if (slash >= 0) return clean.substring(slash + 1)
        val dollar = clean.lastIndexOf("$$")
        return if (dollar >= 0) clean.substring(dollar + 2) else clean
    }

    /**
     * Extracts the namespace prefix (without trailing `\`) from a PHP symbol name.
     */
    fun namespaceName(name: String): String {
        val clean = normalizeQualifiedName(name)
        val slash = clean.lastIndexOf('\\')
        if (slash > 0) return clean.substring(0, slash)
        val dollar = clean.lastIndexOf("$$")
        return if (dollar > 0) clean.substring(0, dollar).replace("$$", "\\") else ""
    }

    /**
     * Encodes an arbitrary PHP identifier into a reversible ASCII-safe representation
     * using UTF-8 `$HH` byte escapes for characters outside `[A-Za-z0-9_]`.
     */
    fun encodeIdentifier(name: String): String {
        val sb = StringBuilder(name.length)
        var i = 0
        while (i < name.length) {
            val ch = name[i]
            if (isAsciiIdentifierChar(ch)) {
                sb.append(ch)
                i++
                continue
            }
            val cpEnd = if (ch.isHighSurrogate() && i + 1 < name.length && name[i + 1].isLowSurrogate()) {
                i + 2
            } else {
                i + 1
            }
            val utf8 = name.substring(i, cpEnd).encodeToByteArray()
            for (b in utf8) {
                val v = b.toInt() and 0xFF
                sb.append('$')
                sb.append(HEX_CHARS[v ushr 4])
                sb.append(HEX_CHARS[v and 0x0F])
            }
            i = cpEnd
        }
        return sb.toString()
    }

    /**
     * Decodes a `$HH`-encoded PHP identifier back to its original UTF-8 string.
     */
    fun decodeIdentifier(encoded: String): String {
        val out = ArrayList<Byte>(encoded.length)
        var i = 0
        while (i < encoded.length) {
            if (encoded[i] == '$' && i + 2 < encoded.length) {
                val hi = hexDigit(encoded[i + 1])
                val lo = hexDigit(encoded[i + 2])
                if (hi >= 0 && lo >= 0) {
                    out.add(((hi shl 4) or lo).toByte())
                    i += 3
                    continue
                }
            }
            val ch = encoded[i]
            val cpEnd = if (ch.isHighSurrogate() && i + 1 < encoded.length && encoded[i + 1].isLowSurrogate()) {
                i + 2
            } else {
                i + 1
            }
            val utf8 = encoded.substring(i, cpEnd).encodeToByteArray()
            for (b in utf8) out.add(b)
            i = cpEnd
        }
        return out.toByteArray().decodeToString()
    }

    /**
     * Encodes a PHP method name (case-insensitive) for runtime/target dispatch.
     */
    fun encodeMethodName(name: String, isStatic: Boolean = false): String {
        val lower = name.lowercase()
        return if (isStatic) "static\$${encodeIdentifier(lower)}" else encodeIdentifier(lower)
    }

    /**
     * Decodes an encoded PHP method name back to lowercase PHP method identifier.
     */
    fun decodeMethodName(encoded: String): String {
        val stripped = encoded.removePrefix("static\$")
        return decodeIdentifier(stripped)
    }

    /**
     * Encodes a PHP property name with a leading `$` prefix (case-sensitive).
     */
    fun encodePropertyName(name: String): String {
        val clean = name.removePrefix("$")
        return "\$${encodeIdentifier(clean)}"
    }

    /**
     * Decodes an encoded PHP property name back to its unprefixed PHP property name.
     */
    fun decodePropertyName(encoded: String): String {
        val clean = encoded.removePrefix("$")
        return decodeIdentifier(clean)
    }

    /**
     * Returns true if [key] matches an encoded PHP method key.
     */
    fun isEncodedMethodKey(key: String): Boolean =
        key.startsWith("$") && encodeIdentifier(decodeIdentifier(key).lowercase()) == key

    private fun isAsciiIdentifierChar(ch: Char): Boolean =
        (ch in 'A'..'Z') || (ch in 'a'..'z') || (ch in '0'..'9') || ch == '_'

    private fun hexDigit(ch: Char): Int = when (ch) {
        in '0'..'9' -> ch.code - '0'.code
        in 'a'..'f' -> ch.code - 'a'.code + 10
        in 'A'..'F' -> ch.code - 'A'.code + 10
        else -> -1
    }
}

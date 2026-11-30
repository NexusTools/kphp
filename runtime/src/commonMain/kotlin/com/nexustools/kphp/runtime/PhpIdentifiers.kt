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
        val clean = if (name.startsWith('\\')) name.trimStart('\\') else name
        if (clean.isEmpty()) return ""
        if (isCanonicalLowercaseKey(clean)) return clean
        return clean.replace("\\", "$$").lowercase()
    }

    /**
     * Normalizes a PHP 8 exact case-sensitive constant name: if a namespace prefix exists
     * (`\` or `$$`), lowercases ONLY the namespace prefix segments and converts `\` to `$$`
     * while preserving exact casing of the short constant name.
     */
    fun normalizeConstantName(name: String): String {
        val clean = if (name.startsWith('\\')) name.trimStart('\\') else name
        if (clean.isEmpty()) return ""
        val slashIdx = clean.lastIndexOf('\\')
        val dollarIdx = clean.lastIndexOf("$$")
        if (slashIdx < 0 && dollarIdx < 0) return clean
        return if (slashIdx > dollarIdx) {
            val prefix = clean.substring(0, slashIdx)
            val shortName = clean.substring(slashIdx + 1)
            if (prefix.isEmpty()) shortName else prefix.replace("\\", "$$").lowercase() + "$$" + shortName
        } else {
            val prefix = clean.substring(0, dollarIdx)
            val shortName = clean.substring(dollarIdx + 2)
            if (prefix.isEmpty()) shortName else prefix.replace("\\", "$$").lowercase() + "$$" + shortName
        }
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
        for (i in 0 until value.length) {
            val ch = value[i]
            if (ch in 'A'..'Z' || (ch.code > 0x7F && ch.lowercaseChar() != ch)) {
                return value.lowercase()
            }
        }
        return value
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

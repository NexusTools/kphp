package com.nexustools.kphp.compiler

import com.nexustools.kphp.runtime.PhpIdentifiers

/**
 * Compile-time pre-parsed PHP 8.5 type specification supporting nullable (`?T`), union (`A|B`),
 * intersection (`A&B`), and DNF (`(A&B)|C`) types without per-call string splitting/lowercasing.
 */
class KphpParsedTypeSpec(
    val rawSpec: String,
    val isMixed: Boolean,
    val allowsNull: Boolean,
    val alternatives: List<List<TypeAtom>>
) {
    enum class AtomKind {
        MIXED,
        NULL,
        INT,
        FLOAT,
        BOOL,
        STRING,
        ARRAY,
        OBJECT,
        CALLABLE,
        ITERABLE,
        VOID,
        NEVER,
        CLASS_OR_INTERFACE
    }

    data class TypeAtom(
        val kind: AtomKind,
        val rawClassName: String = "",
        val normalizedKey: String = ""
    )

    override fun equals(other: Any?): Boolean {
        if (this === other) return true
        if (other !is KphpParsedTypeSpec) return false
        return rawSpec == other.rawSpec &&
            isMixed == other.isMixed &&
            allowsNull == other.allowsNull &&
            alternatives == other.alternatives
    }

    override fun hashCode(): Int {
        var result = rawSpec.hashCode()
        result = 31 * result + isMixed.hashCode()
        result = 31 * result + allowsNull.hashCode()
        result = 31 * result + alternatives.hashCode()
        return result
    }

    companion object {
        val MIXED: KphpParsedTypeSpec = KphpParsedTypeSpec(
            rawSpec = "mixed",
            isMixed = true,
            allowsNull = true,
            alternatives = listOf(listOf(TypeAtom(AtomKind.MIXED)))
        )

        fun parse(raw: String): KphpParsedTypeSpec {
            val clean = raw.trim()
            if (clean.isEmpty() || clean.equals("mixed", ignoreCase = true)) {
                return MIXED
            }
            var nullable = clean.startsWith("?")
            val body = if (nullable) clean.substring(1).trim() else clean
            val unionParts = splitTopLevelUnion(body)
            val alternatives = ArrayList<List<TypeAtom>>(unionParts.size)
            for (part in unionParts) {
                val stripped = stripOuterParens(part.trim())
                if (stripped.isEmpty()) continue
                if (stripped.equals("null", ignoreCase = true)) {
                    nullable = true
                    alternatives.add(listOf(TypeAtom(AtomKind.NULL)))
                    continue
                }
                if (stripped.equals("mixed", ignoreCase = true)) {
                    return MIXED
                }
                val intersectionParts = stripped.split('&').map { it.trim() }.filter { it.isNotEmpty() }
                val atoms = ArrayList<TypeAtom>(intersectionParts.size)
                for (ip in intersectionParts) {
                    atoms.add(parseAtom(ip))
                }
                if (atoms.isNotEmpty()) {
                    alternatives.add(atoms)
                }
            }
            return KphpParsedTypeSpec(
                rawSpec = clean,
                isMixed = false,
                allowsNull = nullable,
                alternatives = alternatives
            )
        }

        private fun splitTopLevelUnion(text: String): List<String> {
            val out = ArrayList<String>()
            var depth = 0
            var start = 0
            for (i in text.indices) {
                when (text[i]) {
                    '(' -> depth++
                    ')' -> if (depth > 0) depth--
                    '|' -> if (depth == 0) {
                        out.add(text.substring(start, i))
                        start = i + 1
                    }
                }
            }
            out.add(text.substring(start))
            return out
        }

        private fun stripOuterParens(s: String): String =
            if (s.startsWith("(") && s.endsWith(")")) s.substring(1, s.length - 1).trim() else s

        private fun parseAtom(rawAtom: String): TypeAtom = when (rawAtom.lowercase()) {
            "mixed" -> TypeAtom(AtomKind.MIXED)
            "null" -> TypeAtom(AtomKind.NULL)
            "int", "integer" -> TypeAtom(AtomKind.INT)
            "float", "double", "real" -> TypeAtom(AtomKind.FLOAT)
            "bool", "boolean", "false", "true" -> TypeAtom(AtomKind.BOOL, rawClassName = rawAtom.lowercase())
            "string" -> TypeAtom(AtomKind.STRING)
            "array" -> TypeAtom(AtomKind.ARRAY)
            "object" -> TypeAtom(AtomKind.OBJECT)
            "callable" -> TypeAtom(AtomKind.CALLABLE)
            "iterable" -> TypeAtom(AtomKind.ITERABLE)
            "void" -> TypeAtom(AtomKind.VOID)
            "never" -> TypeAtom(AtomKind.NEVER)
            else -> {
                val cleanClass = rawAtom.removePrefix("\\")
                val norm = when (val lc = cleanClass.lowercase()) {
                    "self", "static", "parent" -> lc
                    else -> PhpIdentifiers.normalizeRegistryName(cleanClass)
                }
                TypeAtom(
                    kind = AtomKind.CLASS_OR_INTERFACE,
                    rawClassName = cleanClass,
                    normalizedKey = norm
                )
            }
        }
    }
}

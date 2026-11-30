package com.nexustools.kphp.extensions.pcre

/**
 * Compiled PHP PCRE regular expression pattern with delimiter metadata, flags,
 * group table, and AST root node.
 */
class PcrePattern(
    val rawPattern: String,
    val source: String,
    val flags: Int,
    val groupCount: Int,
    val groupNames: Map<Int, String>,
    val namedGroupIndices: Map<String, List<Int>>,
    val root: PcreNode
) {
    override fun toString(): String = rawPattern

    companion object {
        const val FLAG_CASELESS = 1 shl 0     // i
        const val FLAG_MULTILINE = 1 shl 1    // m
        const val FLAG_DOTALL = 1 shl 2       // s
        const val FLAG_EXTENDED = 1 shl 3     // x
        const val FLAG_UTF8 = 1 shl 4         // u
        const val FLAG_DOLLAR_ENDONLY = 1 shl 5 // D
        const val FLAG_UNGREEDY = 1 shl 6     // U
        const val FLAG_ANCHORED = 1 shl 7     // A
        const val FLAG_DUPNAMES = 1 shl 8     // J
    }
}

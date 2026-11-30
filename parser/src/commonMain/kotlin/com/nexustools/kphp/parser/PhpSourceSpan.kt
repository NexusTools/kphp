package com.nexustools.kphp.parser

/**
 * Source location span in a PHP source file.
 */
data class PhpSourceSpan(
    val file: String = "<unknown>",
    val startLine: Int = 1,
    val startColumn: Int = 1,
    val endLine: Int = 1,
    val endColumn: Int = 1,
    val startOffset: Int = 0,
    val endOffset: Int = 0
) {
    fun merge(other: PhpSourceSpan): PhpSourceSpan {
        if (this == UNKNOWN) return other
        if (other == UNKNOWN) return this
        val startFirst = startOffset <= other.startOffset
        val endLast = endOffset >= other.endOffset
        return PhpSourceSpan(
            file = if (file != "<unknown>") file else other.file,
            startLine = if (startFirst) startLine else other.startLine,
            startColumn = if (startFirst) startColumn else other.startColumn,
            endLine = if (endLast) endLine else other.endLine,
            endColumn = if (endLast) endColumn else other.endColumn,
            startOffset = minOf(startOffset, other.startOffset),
            endOffset = maxOf(endOffset, other.endOffset)
        )
    }

    companion object {
        val UNKNOWN: PhpSourceSpan = PhpSourceSpan()
    }
}

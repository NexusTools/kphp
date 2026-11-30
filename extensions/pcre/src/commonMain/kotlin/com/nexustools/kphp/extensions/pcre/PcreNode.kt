package com.nexustools.kphp.extensions.pcre

/**
 * AST node hierarchy for compiled PHP PCRE regular expressions.
 */
sealed class PcreNode {
    enum class QuantMode { GREEDY, LAZY, POSSESSIVE }

    enum class AnchorKind { LINE_START, LINE_END, WORD_BOUNDARY, NON_WORD_BOUNDARY, INPUT_START, INPUT_END_OPT_NL, INPUT_END, MATCH_START }

    enum class ShorthandKind { DIGIT, NON_DIGIT, WORD, NON_WORD, SPACE, NON_SPACE, HSPACE, NON_HSPACE, VSPACE, NON_VSPACE, NEWLINE_SEQ }

    data object Empty : PcreNode()

    data class Seq(val items: List<PcreNode>) : PcreNode()

    data class Alt(val branches: List<PcreNode>) : PcreNode()

    data class Literal(val codePoint: Int) : PcreNode()

    data object AnyChar : PcreNode()

    data class Anchor(val kind: AnchorKind) : PcreNode()

    data class Shorthand(val kind: ShorthandKind) : PcreNode()

    data class CharRange(val start: Int, val end: Int)

    data class CharClass(
        val negated: Boolean,
        val ranges: List<CharRange>,
        val shorthands: List<ShorthandKind>,
        val posixClasses: List<String>
    ) : PcreNode()

    data class Group(
        val captureIndex: Int?,
        val name: String?,
        val atomic: Boolean,
        val setFlags: Int,
        val clearFlags: Int,
        val body: PcreNode
    ) : PcreNode()

    data class Quantifier(
        val child: PcreNode,
        val min: Int,
        val max: Int?,
        val mode: QuantMode
    ) : PcreNode()

    data class Backref(val index: Int?, val name: String?) : PcreNode()

    data class Lookaround(val positive: Boolean, val ahead: Boolean, val body: PcreNode) : PcreNode()
}

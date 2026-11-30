package com.nexustools.kphp.parser.ast

import com.nexustools.kphp.parser.PhpSourceSpan

/**
 * Lexical variable captured in a closure `use ($a, &$b)` clause.
 */
data class PhpClosureUseNode(
    val name: String,
    val byRef: Boolean = false,
    override val span: PhpSourceSpan = PhpSourceSpan.UNKNOWN
) : PhpNode

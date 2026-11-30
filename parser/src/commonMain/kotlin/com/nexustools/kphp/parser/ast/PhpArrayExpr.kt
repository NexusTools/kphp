package com.nexustools.kphp.parser.ast

import com.nexustools.kphp.parser.PhpSourceSpan

/**
 * Array literal (`[...]` or `array(...)`).
 */
data class PhpArrayExpr(
    val items: List<PhpArrayItemNode> = emptyList(),
    val isShortSyntax: Boolean = true,
    override val span: PhpSourceSpan = PhpSourceSpan.UNKNOWN
) : PhpExpression

package com.nexustools.kphp.parser.ast

import com.nexustools.kphp.parser.PhpSourceSpan

/**
 * Array destructuring target (`list($a, , $b)` or `[$a, $b]`).
 */
data class PhpListExpr(
    val items: List<PhpArrayItemNode?>,
    val isShortSyntax: Boolean = false,
    override val span: PhpSourceSpan = PhpSourceSpan.UNKNOWN
) : PhpExpression

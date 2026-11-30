package com.nexustools.kphp.parser.ast

import com.nexustools.kphp.parser.PhpSourceSpan

/**
 * `isset($a, $b['k'])` language construct expression.
 */
data class PhpIssetExpr(
    val expressions: List<PhpExpression>,
    override val span: PhpSourceSpan = PhpSourceSpan.UNKNOWN
) : PhpExpression

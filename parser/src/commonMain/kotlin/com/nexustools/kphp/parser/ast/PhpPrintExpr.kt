package com.nexustools.kphp.parser.ast

import com.nexustools.kphp.parser.PhpSourceSpan

/**
 * `print $expr` expression.
 */
data class PhpPrintExpr(
    val expression: PhpExpression,
    override val span: PhpSourceSpan = PhpSourceSpan.UNKNOWN
) : PhpExpression

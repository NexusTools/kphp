package com.nexustools.kphp.parser.ast

import com.nexustools.kphp.parser.PhpSourceSpan

/**
 * Ternary (`cond ? then : else`) or Elvis (`cond ?: else`, where `thenExpr == null`) expression.
 */
data class PhpTernaryExpr(
    val condition: PhpExpression,
    val thenExpr: PhpExpression?,
    val elseExpr: PhpExpression,
    override val span: PhpSourceSpan = PhpSourceSpan.UNKNOWN
) : PhpExpression

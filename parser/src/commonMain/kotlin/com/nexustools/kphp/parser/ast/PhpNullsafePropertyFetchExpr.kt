package com.nexustools.kphp.parser.ast

import com.nexustools.kphp.parser.PhpSourceSpan

/**
 * Nullsafe object property fetch (`$obj?->prop`).
 */
data class PhpNullsafePropertyFetchExpr(
    val target: PhpExpression,
    val property: PhpExpression,
    override val span: PhpSourceSpan = PhpSourceSpan.UNKNOWN
) : PhpExpression

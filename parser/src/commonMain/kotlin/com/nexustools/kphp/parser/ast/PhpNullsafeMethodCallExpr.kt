package com.nexustools.kphp.parser.ast

import com.nexustools.kphp.parser.PhpSourceSpan

/**
 * Nullsafe object instance method call (`$obj?->method(...)`).
 */
data class PhpNullsafeMethodCallExpr(
    val target: PhpExpression,
    val method: PhpExpression,
    val arguments: List<PhpArgumentNode> = emptyList(),
    val isFirstClassCallable: Boolean = false,
    override val span: PhpSourceSpan = PhpSourceSpan.UNKNOWN
) : PhpExpression

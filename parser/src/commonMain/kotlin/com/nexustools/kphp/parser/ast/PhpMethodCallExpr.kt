package com.nexustools.kphp.parser.ast

import com.nexustools.kphp.parser.PhpSourceSpan

/**
 * Object instance method call (`$obj->method(...)`).
 */
data class PhpMethodCallExpr(
    val target: PhpExpression,
    val method: PhpExpression,
    val arguments: List<PhpArgumentNode> = emptyList(),
    val isFirstClassCallable: Boolean = false,
    override val span: PhpSourceSpan = PhpSourceSpan.UNKNOWN
) : PhpExpression

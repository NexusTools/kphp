package com.nexustools.kphp.parser.ast

import com.nexustools.kphp.parser.PhpSourceSpan

/**
 * Static class method invocation (`Foo::bar(...)`).
 */
data class PhpStaticCallExpr(
    val classRef: PhpExpression,
    val method: PhpExpression,
    val arguments: List<PhpArgumentNode> = emptyList(),
    val isFirstClassCallable: Boolean = false,
    override val span: PhpSourceSpan = PhpSourceSpan.UNKNOWN
) : PhpExpression

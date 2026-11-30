package com.nexustools.kphp.parser.ast

import com.nexustools.kphp.parser.PhpSourceSpan

/**
 * Function or callable invocation expression (`foo(...)`, `$fn(1, name: 2, ...$args)`).
 */
data class PhpCallExpr(
    val callee: PhpExpression,
    val arguments: List<PhpArgumentNode> = emptyList(),
    val isFirstClassCallable: Boolean = false,
    override val span: PhpSourceSpan = PhpSourceSpan.UNKNOWN
) : PhpExpression

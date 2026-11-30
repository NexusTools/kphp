package com.nexustools.kphp.parser.ast

import com.nexustools.kphp.parser.PhpSourceSpan

/**
 * `$obj instanceof ClassName` type-check expression.
 */
data class PhpInstanceofExpr(
    val left: PhpExpression,
    val classRef: PhpExpression,
    override val span: PhpSourceSpan = PhpSourceSpan.UNKNOWN
) : PhpExpression

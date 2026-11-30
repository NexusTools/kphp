package com.nexustools.kphp.parser.ast

import com.nexustools.kphp.parser.PhpSourceSpan

/**
 * Explicit type cast expression (`(int)`, `(bool)`, `(float)`, `(string)`, `(array)`, `(object)`, `(unset)`).
 */
data class PhpCastExpr(
    val targetType: String,
    val expression: PhpExpression,
    override val span: PhpSourceSpan = PhpSourceSpan.UNKNOWN
) : PhpExpression

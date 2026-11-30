package com.nexustools.kphp.parser.ast

import com.nexustools.kphp.parser.PhpSourceSpan

/**
 * `@expr` error-suppression expression.
 */
data class PhpSilenceExpr(
    val expression: PhpExpression,
    override val span: PhpSourceSpan = PhpSourceSpan.UNKNOWN
) : PhpExpression

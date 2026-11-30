package com.nexustools.kphp.parser.ast

import com.nexustools.kphp.parser.PhpSourceSpan

/**
 * `exit` / `die` expression with optional status/message argument.
 */
data class PhpExitExpr(
    val expression: PhpExpression? = null,
    override val span: PhpSourceSpan = PhpSourceSpan.UNKNOWN
) : PhpExpression

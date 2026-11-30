package com.nexustools.kphp.parser.ast

import com.nexustools.kphp.parser.PhpSourceSpan

/**
 * Variable-variable reference (`$$name` or `${expr}`).
 */
data class PhpVariableVariableExpr(
    val nameExpression: PhpExpression,
    override val span: PhpSourceSpan = PhpSourceSpan.UNKNOWN
) : PhpExpression

package com.nexustools.kphp.parser.ast

import com.nexustools.kphp.parser.PhpSourceSpan

/**
 * Variable reference (`$foo`).
 */
data class PhpVariableExpr(
    val name: String,
    override val span: PhpSourceSpan = PhpSourceSpan.UNKNOWN
) : PhpExpression

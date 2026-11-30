package com.nexustools.kphp.parser.ast

import com.nexustools.kphp.parser.PhpSourceSpan

/**
 * PHP 8.5 pipe operator expression (`$value |> fn(...)`).
 */
data class PhpPipeExpr(
    val left: PhpExpression,
    val right: PhpExpression,
    override val span: PhpSourceSpan = PhpSourceSpan.UNKNOWN
) : PhpExpression

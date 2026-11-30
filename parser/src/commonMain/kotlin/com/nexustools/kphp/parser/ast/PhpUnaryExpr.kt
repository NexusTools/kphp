package com.nexustools.kphp.parser.ast

import com.nexustools.kphp.parser.PhpSourceSpan

/**
 * Prefix or postfix unary expression (`!`, `~`, `+`, `-`, `++`, `--`).
 */
data class PhpUnaryExpr(
    val operator: String,
    val operand: PhpExpression,
    val isPrefix: Boolean = true,
    override val span: PhpSourceSpan = PhpSourceSpan.UNKNOWN
) : PhpExpression

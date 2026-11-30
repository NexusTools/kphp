package com.nexustools.kphp.parser.ast

import com.nexustools.kphp.parser.PhpSourceSpan

/**
 * Binary expression (`+`, `-`, `.`, `==`, `===`, `&&`, `||`, `??`, `<=>`, etc.).
 */
data class PhpBinaryExpr(
    val left: PhpExpression,
    val operator: String,
    val right: PhpExpression,
    override val span: PhpSourceSpan = PhpSourceSpan.UNKNOWN
) : PhpExpression

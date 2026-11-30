package com.nexustools.kphp.parser.ast

import com.nexustools.kphp.parser.PhpSourceSpan

/**
 * IEEE 754 double-precision floating-point literal expression.
 */
data class PhpFloatLit(
    val value: Double,
    val raw: String = value.toString(),
    override val span: PhpSourceSpan = PhpSourceSpan.UNKNOWN
) : PhpExpression

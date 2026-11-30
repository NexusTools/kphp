package com.nexustools.kphp.parser.ast

import com.nexustools.kphp.parser.PhpSourceSpan

/**
 * 64-bit signed integer literal expression.
 */
data class PhpIntLit(
    val value: Long,
    val raw: String = value.toString(),
    override val span: PhpSourceSpan = PhpSourceSpan.UNKNOWN
) : PhpExpression

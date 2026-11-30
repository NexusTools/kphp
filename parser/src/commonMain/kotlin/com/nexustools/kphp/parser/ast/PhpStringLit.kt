package com.nexustools.kphp.parser.ast

import com.nexustools.kphp.parser.PhpSourceSpan

/**
 * Non-interpolated string literal expression.
 */
data class PhpStringLit(
    val value: String,
    val isBinary: Boolean = false,
    override val span: PhpSourceSpan = PhpSourceSpan.UNKNOWN
) : PhpExpression

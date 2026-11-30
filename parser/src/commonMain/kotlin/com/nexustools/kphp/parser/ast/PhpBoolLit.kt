package com.nexustools.kphp.parser.ast

import com.nexustools.kphp.parser.PhpSourceSpan

/**
 * `true` or `false` boolean literal expression.
 */
data class PhpBoolLit(
    val value: Boolean,
    override val span: PhpSourceSpan = PhpSourceSpan.UNKNOWN
) : PhpExpression

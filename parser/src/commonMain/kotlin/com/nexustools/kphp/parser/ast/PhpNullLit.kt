package com.nexustools.kphp.parser.ast

import com.nexustools.kphp.parser.PhpSourceSpan

/**
 * `null` literal expression.
 */
data class PhpNullLit(
    override val span: PhpSourceSpan = PhpSourceSpan.UNKNOWN
) : PhpExpression

package com.nexustools.kphp.parser.ast

import com.nexustools.kphp.parser.PhpSourceSpan

/**
 * Generator `yield` expression (`yield`, `yield $v`, `yield $k => $v`).
 */
data class PhpYieldExpr(
    val key: PhpExpression? = null,
    val value: PhpExpression? = null,
    override val span: PhpSourceSpan = PhpSourceSpan.UNKNOWN
) : PhpExpression

package com.nexustools.kphp.parser.ast

import com.nexustools.kphp.parser.PhpSourceSpan

/**
 * Array or string offset fetch (`$arr[$i]` or append target `$arr[]` with `index == null`).
 */
data class PhpArrayDimFetchExpr(
    val target: PhpExpression,
    val index: PhpExpression? = null,
    override val span: PhpSourceSpan = PhpSourceSpan.UNKNOWN
) : PhpExpression

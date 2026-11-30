package com.nexustools.kphp.parser.ast

import com.nexustools.kphp.parser.PhpSourceSpan

/**
 * Value assignment expression (`$target = $value`).
 */
data class PhpAssignExpr(
    val target: PhpExpression,
    val value: PhpExpression,
    override val span: PhpSourceSpan = PhpSourceSpan.UNKNOWN
) : PhpExpression

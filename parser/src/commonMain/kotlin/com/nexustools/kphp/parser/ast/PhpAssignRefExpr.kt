package com.nexustools.kphp.parser.ast

import com.nexustools.kphp.parser.PhpSourceSpan

/**
 * By-reference assignment expression (`$target =& $value`).
 */
data class PhpAssignRefExpr(
    val target: PhpExpression,
    val value: PhpExpression,
    override val span: PhpSourceSpan = PhpSourceSpan.UNKNOWN
) : PhpExpression

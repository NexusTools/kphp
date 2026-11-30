package com.nexustools.kphp.parser.ast

import com.nexustools.kphp.parser.PhpSourceSpan

/**
 * `foreach ($iterable as $k => &$v)` loop statement (braced or alternate `:`/`endforeach;`).
 */
data class PhpForeachStmt(
    val iterable: PhpExpression,
    val keyVar: PhpExpression? = null,
    val valueVar: PhpExpression,
    val byRef: Boolean = false,
    val body: List<PhpStatement>,
    val isAlternateSyntax: Boolean = false,
    override val span: PhpSourceSpan = PhpSourceSpan.UNKNOWN
) : PhpStatement

package com.nexustools.kphp.parser.ast

import com.nexustools.kphp.parser.PhpSourceSpan

/**
 * `for (init; cond; update)` loop statement (braced or alternate `:`/`endfor;`).
 */
data class PhpForStmt(
    val init: List<PhpExpression> = emptyList(),
    val condition: List<PhpExpression> = emptyList(),
    val update: List<PhpExpression> = emptyList(),
    val body: List<PhpStatement>,
    val isAlternateSyntax: Boolean = false,
    override val span: PhpSourceSpan = PhpSourceSpan.UNKNOWN
) : PhpStatement

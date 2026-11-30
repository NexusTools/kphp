package com.nexustools.kphp.parser.ast

import com.nexustools.kphp.parser.PhpSourceSpan

/**
 * `while` loop statement (braced or alternate `:`/`endwhile;`).
 */
data class PhpWhileStmt(
    val condition: PhpExpression,
    val body: List<PhpStatement>,
    val isAlternateSyntax: Boolean = false,
    override val span: PhpSourceSpan = PhpSourceSpan.UNKNOWN
) : PhpStatement

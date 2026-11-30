package com.nexustools.kphp.parser.ast

import com.nexustools.kphp.parser.PhpSourceSpan

/**
 * `if` / `elseif` / `else` conditional statement (standard braced or alternate `:`/`endif;`).
 */
data class PhpIfStmt(
    val condition: PhpExpression,
    val thenStatements: List<PhpStatement>,
    val elseIfs: List<PhpElseIfNode> = emptyList(),
    val elseStatements: List<PhpStatement>? = null,
    val isAlternateSyntax: Boolean = false,
    override val span: PhpSourceSpan = PhpSourceSpan.UNKNOWN
) : PhpStatement

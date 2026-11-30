package com.nexustools.kphp.parser.ast

import com.nexustools.kphp.parser.PhpSourceSpan

/**
 * `switch` statement (braced or alternate `:`/`endswitch;`).
 */
data class PhpSwitchStmt(
    val subject: PhpExpression,
    val cases: List<PhpSwitchCaseNode>,
    val isAlternateSyntax: Boolean = false,
    override val span: PhpSourceSpan = PhpSourceSpan.UNKNOWN
) : PhpStatement

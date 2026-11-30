package com.nexustools.kphp.parser.ast

import com.nexustools.kphp.parser.PhpSourceSpan

/**
 * `declare(directives)` statement (standalone `;`, braced `{ ... }`, or alternate `:`/`enddeclare;`).
 */
data class PhpDeclareStmt(
    val directives: List<PhpDeclareDirectiveNode>,
    val body: List<PhpStatement>? = null,
    val isAlternateSyntax: Boolean = false,
    override val span: PhpSourceSpan = PhpSourceSpan.UNKNOWN
) : PhpStatement

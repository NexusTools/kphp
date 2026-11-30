package com.nexustools.kphp.parser.ast

import com.nexustools.kphp.parser.PhpSourceSpan

/**
 * `break` statement with optional nesting level expression.
 */
data class PhpBreakStmt(
    val level: PhpExpression? = null,
    override val span: PhpSourceSpan = PhpSourceSpan.UNKNOWN
) : PhpStatement

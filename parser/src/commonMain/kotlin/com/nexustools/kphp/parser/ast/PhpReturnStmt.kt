package com.nexustools.kphp.parser.ast

import com.nexustools.kphp.parser.PhpSourceSpan

/**
 * `return` statement with optional return value expression.
 */
data class PhpReturnStmt(
    val expression: PhpExpression? = null,
    override val span: PhpSourceSpan = PhpSourceSpan.UNKNOWN
) : PhpStatement

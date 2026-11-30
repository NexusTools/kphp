package com.nexustools.kphp.parser.ast

import com.nexustools.kphp.parser.PhpSourceSpan

/**
 * Expression evaluated as a statement (`$a = 1;`, `foo();`, etc.).
 */
data class PhpExpressionStmt(
    val expression: PhpExpression,
    override val span: PhpSourceSpan = PhpSourceSpan.UNKNOWN
) : PhpStatement

package com.nexustools.kphp.parser.ast

import com.nexustools.kphp.parser.PhpSourceSpan

/**
 * `do { ... } while ($cond);` loop statement.
 */
data class PhpDoWhileStmt(
    val body: List<PhpStatement>,
    val condition: PhpExpression,
    override val span: PhpSourceSpan = PhpSourceSpan.UNKNOWN
) : PhpStatement

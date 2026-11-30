package com.nexustools.kphp.parser.ast

import com.nexustools.kphp.parser.PhpSourceSpan

/**
 * `global $a, $b;` statement.
 */
data class PhpGlobalStmt(
    val variables: List<PhpExpression>,
    override val span: PhpSourceSpan = PhpSourceSpan.UNKNOWN
) : PhpStatement

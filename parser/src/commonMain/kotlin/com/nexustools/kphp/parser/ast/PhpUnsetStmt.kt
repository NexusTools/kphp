package com.nexustools.kphp.parser.ast

import com.nexustools.kphp.parser.PhpSourceSpan

/**
 * `unset($a, $b['k']);` statement.
 */
data class PhpUnsetStmt(
    val variables: List<PhpExpression>,
    override val span: PhpSourceSpan = PhpSourceSpan.UNKNOWN
) : PhpStatement

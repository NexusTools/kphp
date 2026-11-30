package com.nexustools.kphp.parser.ast

import com.nexustools.kphp.parser.PhpSourceSpan

/**
 * `try` / `catch` (including multi-catch `A|B`) / `finally` statement.
 */
data class PhpTryStmt(
    val tryStatements: List<PhpStatement>,
    val catches: List<PhpCatchClauseNode> = emptyList(),
    val finallyStatements: List<PhpStatement>? = null,
    override val span: PhpSourceSpan = PhpSourceSpan.UNKNOWN
) : PhpStatement

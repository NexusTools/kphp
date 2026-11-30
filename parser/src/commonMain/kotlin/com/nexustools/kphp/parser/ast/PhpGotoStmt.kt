package com.nexustools.kphp.parser.ast

import com.nexustools.kphp.parser.PhpSourceSpan

/**
 * `goto label;` jump statement.
 */
data class PhpGotoStmt(
    val label: String,
    override val span: PhpSourceSpan = PhpSourceSpan.UNKNOWN
) : PhpStatement

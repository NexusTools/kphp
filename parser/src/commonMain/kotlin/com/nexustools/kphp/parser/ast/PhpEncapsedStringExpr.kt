package com.nexustools.kphp.parser.ast

import com.nexustools.kphp.parser.PhpSourceSpan

/**
 * Interpolated string, heredoc, or backtick shell-execution expression.
 */
data class PhpEncapsedStringExpr(
    val parts: List<PhpExpression>,
    val kind: String = "double_quote",
    override val span: PhpSourceSpan = PhpSourceSpan.UNKNOWN
) : PhpExpression

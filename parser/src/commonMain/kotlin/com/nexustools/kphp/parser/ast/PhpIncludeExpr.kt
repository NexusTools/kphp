package com.nexustools.kphp.parser.ast

import com.nexustools.kphp.parser.PhpSourceSpan

/**
 * File inclusion expression (`include`, `include_once`, `require`, `require_once`).
 */
data class PhpIncludeExpr(
    val kind: PhpIncludeKind,
    val expression: PhpExpression,
    override val span: PhpSourceSpan = PhpSourceSpan.UNKNOWN
) : PhpExpression

package com.nexustools.kphp.parser.ast

import com.nexustools.kphp.parser.PhpSourceSpan

/**
 * PHP 8 `match ($subject) { ... }` expression.
 */
data class PhpMatchExpr(
    val subject: PhpExpression,
    val arms: List<PhpMatchArmNode>,
    override val span: PhpSourceSpan = PhpSourceSpan.UNKNOWN
) : PhpExpression

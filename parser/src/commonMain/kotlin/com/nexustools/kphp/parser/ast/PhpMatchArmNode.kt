package com.nexustools.kphp.parser.ast

import com.nexustools.kphp.parser.PhpSourceSpan

/**
 * Single arm inside a PHP 8 `match` expression (`$a, $b => expr` or `default => expr`).
 */
data class PhpMatchArmNode(
    val conditions: List<PhpExpression>?,
    val body: PhpExpression,
    override val span: PhpSourceSpan = PhpSourceSpan.UNKNOWN
) : PhpNode

package com.nexustools.kphp.parser.ast

import com.nexustools.kphp.parser.PhpSourceSpan

/**
 * PHP 7.4+ arrow function expression (`fn($x): int => $x + 1`).
 */
data class PhpArrowFunctionExpr(
    val params: List<PhpParamNode> = emptyList(),
    val returnType: PhpTypeNode? = null,
    val body: PhpExpression,
    val isStatic: Boolean = false,
    val byRef: Boolean = false,
    val attributes: List<PhpAttributeNode> = emptyList(),
    override val span: PhpSourceSpan = PhpSourceSpan.UNKNOWN
) : PhpExpression

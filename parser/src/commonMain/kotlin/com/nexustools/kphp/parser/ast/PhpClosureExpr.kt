package com.nexustools.kphp.parser.ast

import com.nexustools.kphp.parser.PhpSourceSpan

/**
 * Anonymous function closure expression (`function ($x) use ($y): int { ... }`).
 */
data class PhpClosureExpr(
    val params: List<PhpParamNode> = emptyList(),
    val uses: List<PhpClosureUseNode> = emptyList(),
    val returnType: PhpTypeNode? = null,
    val body: List<PhpStatement> = emptyList(),
    val isStatic: Boolean = false,
    val byRef: Boolean = false,
    val attributes: List<PhpAttributeNode> = emptyList(),
    override val span: PhpSourceSpan = PhpSourceSpan.UNKNOWN
) : PhpExpression

package com.nexustools.kphp.parser.ast

import com.nexustools.kphp.parser.PhpSourceSpan

/**
 * PHP 8.4/8.5 property hook (`get` / `set`).
 */
data class PhpPropertyHookNode(
    val name: String,
    val byRef: Boolean = false,
    val isFinal: Boolean = false,
    val params: List<PhpParamNode> = emptyList(),
    val body: List<PhpStatement>? = null,
    val expressionBody: PhpExpression? = null,
    val attributes: List<PhpAttributeNode> = emptyList(),
    override val span: PhpSourceSpan = PhpSourceSpan.UNKNOWN
) : PhpNode

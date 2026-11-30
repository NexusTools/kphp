package com.nexustools.kphp.parser.ast

import com.nexustools.kphp.parser.PhpSourceSpan

/**
 * Function, method, closure, or promoted constructor parameter declaration.
 */
data class PhpParamNode(
    val name: String,
    val type: PhpTypeNode? = null,
    val defaultValue: PhpExpression? = null,
    val byRef: Boolean = false,
    val variadic: Boolean = false,
    val visibility: String? = null,
    val setVisibility: String? = null,
    val isReadonly: Boolean = false,
    val isFinal: Boolean = false,
    val attributes: List<PhpAttributeNode> = emptyList(),
    val hooks: List<PhpPropertyHookNode> = emptyList(),
    override val span: PhpSourceSpan = PhpSourceSpan.UNKNOWN
) : PhpNode

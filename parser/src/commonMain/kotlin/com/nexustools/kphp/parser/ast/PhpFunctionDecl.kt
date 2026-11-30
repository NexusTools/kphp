package com.nexustools.kphp.parser.ast

import com.nexustools.kphp.parser.PhpSourceSpan

/**
 * Top-level or namespace-scoped function declaration.
 */
data class PhpFunctionDecl(
    val name: String,
    val params: List<PhpParamNode> = emptyList(),
    val returnType: PhpTypeNode? = null,
    val byRef: Boolean = false,
    val body: List<PhpStatement> = emptyList(),
    val attributes: List<PhpAttributeNode> = emptyList(),
    override val span: PhpSourceSpan = PhpSourceSpan.UNKNOWN
) : PhpStatement

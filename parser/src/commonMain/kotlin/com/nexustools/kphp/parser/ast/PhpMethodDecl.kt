package com.nexustools.kphp.parser.ast

import com.nexustools.kphp.parser.PhpSourceSpan

/**
 * Class, interface, trait, or enum method declaration.
 */
data class PhpMethodDecl(
    val name: String,
    val visibility: String = "public",
    val isStatic: Boolean = false,
    val isAbstract: Boolean = false,
    val isFinal: Boolean = false,
    val params: List<PhpParamNode> = emptyList(),
    val returnType: PhpTypeNode? = null,
    val byRef: Boolean = false,
    val body: List<PhpStatement>? = null,
    val attributes: List<PhpAttributeNode> = emptyList(),
    override val span: PhpSourceSpan = PhpSourceSpan.UNKNOWN
) : PhpStatement

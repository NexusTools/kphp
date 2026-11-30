package com.nexustools.kphp.parser.ast

import com.nexustools.kphp.parser.PhpSourceSpan

/**
 * Named or anonymous PHP class declaration.
 */
data class PhpClassDecl(
    val name: String? = null,
    val modifiers: Set<String> = emptySet(),
    val extendsName: String? = null,
    val implementsNames: List<String> = emptyList(),
    val members: List<PhpStatement> = emptyList(),
    val attributes: List<PhpAttributeNode> = emptyList(),
    override val span: PhpSourceSpan = PhpSourceSpan.UNKNOWN
) : PhpStatement

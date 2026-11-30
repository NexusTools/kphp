package com.nexustools.kphp.parser.ast

import com.nexustools.kphp.parser.PhpSourceSpan

/**
 * Trait declaration (`trait Foo { ... }`).
 */
data class PhpTraitDecl(
    val name: String,
    val members: List<PhpStatement> = emptyList(),
    val attributes: List<PhpAttributeNode> = emptyList(),
    override val span: PhpSourceSpan = PhpSourceSpan.UNKNOWN
) : PhpStatement

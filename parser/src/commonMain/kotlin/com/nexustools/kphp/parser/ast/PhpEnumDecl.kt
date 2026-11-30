package com.nexustools.kphp.parser.ast

import com.nexustools.kphp.parser.PhpSourceSpan

/**
 * PHP 8.1+ enum declaration (`enum Status: int implements HasLabel { ... }`).
 */
data class PhpEnumDecl(
    val name: String,
    val backingType: PhpTypeNode? = null,
    val implementsNames: List<String> = emptyList(),
    val members: List<PhpStatement> = emptyList(),
    val attributes: List<PhpAttributeNode> = emptyList(),
    override val span: PhpSourceSpan = PhpSourceSpan.UNKNOWN
) : PhpStatement

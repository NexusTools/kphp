package com.nexustools.kphp.parser.ast

import com.nexustools.kphp.parser.PhpSourceSpan

/**
 * Class, interface, trait, or enum constant declaration (supports PHP 8.3 typed class constants).
 */
data class PhpClassConstDecl(
    val visibility: String = "public",
    val isFinal: Boolean = false,
    val type: PhpTypeNode? = null,
    val entries: List<PhpConstItemNode>,
    val attributes: List<PhpAttributeNode> = emptyList(),
    override val span: PhpSourceSpan = PhpSourceSpan.UNKNOWN
) : PhpStatement

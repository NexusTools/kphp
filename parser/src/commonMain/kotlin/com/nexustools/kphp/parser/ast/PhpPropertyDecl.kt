package com.nexustools.kphp.parser.ast

import com.nexustools.kphp.parser.PhpSourceSpan

/**
 * Class/trait/interface property declaration with optional PHP 8.4+ property hooks and asymmetric visibility.
 */
data class PhpPropertyDecl(
    val visibility: String = "public",
    val setVisibility: String? = null,
    val isStatic: Boolean = false,
    val isReadonly: Boolean = false,
    val isFinal: Boolean = false,
    val isAbstract: Boolean = false,
    val type: PhpTypeNode? = null,
    val entries: List<PhpPropertyItemNode>,
    val hooks: List<PhpPropertyHookNode> = emptyList(),
    val attributes: List<PhpAttributeNode> = emptyList(),
    override val span: PhpSourceSpan = PhpSourceSpan.UNKNOWN
) : PhpStatement

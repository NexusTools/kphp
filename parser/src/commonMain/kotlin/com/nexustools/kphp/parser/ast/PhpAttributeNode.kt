package com.nexustools.kphp.parser.ast

import com.nexustools.kphp.parser.PhpSourceSpan

/**
 * PHP 8 attribute (`#[Attr(arg1, name: arg2)]`).
 */
data class PhpAttributeNode(
    val name: String,
    val isFullyQualified: Boolean = false,
    val arguments: List<PhpArgumentNode> = emptyList(),
    override val span: PhpSourceSpan = PhpSourceSpan.UNKNOWN
) : PhpNode

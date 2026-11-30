package com.nexustools.kphp.parser.ast

import com.nexustools.kphp.parser.PhpSourceSpan

/**
 * Nullable PHP type (`?T`).
 */
data class PhpNullableTypeNode(
    val inner: PhpTypeNode,
    override val span: PhpSourceSpan = PhpSourceSpan.UNKNOWN
) : PhpTypeNode

package com.nexustools.kphp.parser.ast

import com.nexustools.kphp.parser.PhpSourceSpan

/**
 * Intersection PHP type (`A&B`).
 */
data class PhpIntersectionTypeNode(
    val types: List<PhpTypeNode>,
    override val span: PhpSourceSpan = PhpSourceSpan.UNKNOWN
) : PhpTypeNode

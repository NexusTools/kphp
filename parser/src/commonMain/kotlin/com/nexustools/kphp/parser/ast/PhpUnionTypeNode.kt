package com.nexustools.kphp.parser.ast

import com.nexustools.kphp.parser.PhpSourceSpan

/**
 * Union PHP type (`A|B` or DNF `(A&B)|C`).
 */
data class PhpUnionTypeNode(
    val types: List<PhpTypeNode>,
    override val span: PhpSourceSpan = PhpSourceSpan.UNKNOWN
) : PhpTypeNode

package com.nexustools.kphp.parser.ast

import com.nexustools.kphp.parser.PhpSourceSpan

/**
 * Trait conflict resolution (`insteadof`) or visibility/alias (`as`) adaptation.
 */
data class PhpTraitAdaptationNode(
    val traitName: String?,
    val methodName: String,
    val kind: String,
    val insteadOfTraits: List<String> = emptyList(),
    val alias: String? = null,
    val newVisibility: String? = null,
    override val span: PhpSourceSpan = PhpSourceSpan.UNKNOWN
) : PhpNode

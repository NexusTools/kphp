package com.nexustools.kphp.parser.ast

import com.nexustools.kphp.parser.PhpSourceSpan

/**
 * Trait inclusion inside a class, trait, or enum (`use TraitA, TraitB { ... }`).
 */
data class PhpTraitUseStmt(
    val traits: List<String>,
    val adaptations: List<PhpTraitAdaptationNode> = emptyList(),
    override val span: PhpSourceSpan = PhpSourceSpan.UNKNOWN
) : PhpStatement

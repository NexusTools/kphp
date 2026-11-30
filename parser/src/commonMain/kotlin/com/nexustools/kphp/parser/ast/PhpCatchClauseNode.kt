package com.nexustools.kphp.parser.ast

import com.nexustools.kphp.parser.PhpSourceSpan

/**
 * Catch clause inside a `try` statement (`catch (A|B $e) { ... }` or non-capturing `catch (A) { ... }`).
 */
data class PhpCatchClauseNode(
    val types: List<PhpTypeNode>,
    val variable: String? = null,
    val body: List<PhpStatement>,
    override val span: PhpSourceSpan = PhpSourceSpan.UNKNOWN
) : PhpNode

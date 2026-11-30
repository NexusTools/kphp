package com.nexustools.kphp.parser.ast

import com.nexustools.kphp.parser.PhpSourceSpan

/**
 * Single alias entry inside a `use` import statement.
 */
data class PhpUseAliasNode(
    val name: String,
    val alias: String? = null,
    val kind: String = "class",
    override val span: PhpSourceSpan = PhpSourceSpan.UNKNOWN
) : PhpNode

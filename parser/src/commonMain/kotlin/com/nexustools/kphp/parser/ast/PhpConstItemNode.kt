package com.nexustools.kphp.parser.ast

import com.nexustools.kphp.parser.PhpSourceSpan

/**
 * Individual constant name and value in a `const` declaration.
 */
data class PhpConstItemNode(
    val name: String,
    val value: PhpExpression,
    override val span: PhpSourceSpan = PhpSourceSpan.UNKNOWN
) : PhpNode

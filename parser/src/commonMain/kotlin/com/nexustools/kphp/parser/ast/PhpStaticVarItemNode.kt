package com.nexustools.kphp.parser.ast

import com.nexustools.kphp.parser.PhpSourceSpan

/**
 * Individual variable and optional initializer in a `static` variable declaration.
 */
data class PhpStaticVarItemNode(
    val name: String,
    val defaultValue: PhpExpression? = null,
    override val span: PhpSourceSpan = PhpSourceSpan.UNKNOWN
) : PhpNode

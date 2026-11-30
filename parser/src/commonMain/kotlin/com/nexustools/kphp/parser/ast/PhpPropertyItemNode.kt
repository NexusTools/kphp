package com.nexustools.kphp.parser.ast

import com.nexustools.kphp.parser.PhpSourceSpan

/**
 * Individual property name and optional default value in a property declaration.
 */
data class PhpPropertyItemNode(
    val name: String,
    val defaultValue: PhpExpression? = null,
    override val span: PhpSourceSpan = PhpSourceSpan.UNKNOWN
) : PhpNode

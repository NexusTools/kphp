package com.nexustools.kphp.parser.ast

import com.nexustools.kphp.parser.PhpSourceSpan

/**
 * Argument passed to a function, method, constructor, or attribute invocation.
 */
data class PhpArgumentNode(
    val value: PhpExpression,
    val name: String? = null,
    val unpack: Boolean = false,
    val byRef: Boolean = false,
    override val span: PhpSourceSpan = PhpSourceSpan.UNKNOWN
) : PhpNode

package com.nexustools.kphp.parser.ast

import com.nexustools.kphp.parser.PhpSourceSpan

/**
 * Entry inside an array literal or destructuring `list(...)` / `[...]` target.
 */
data class PhpArrayItemNode(
    val key: PhpExpression? = null,
    val value: PhpExpression,
    val byRef: Boolean = false,
    val unpack: Boolean = false,
    override val span: PhpSourceSpan = PhpSourceSpan.UNKNOWN
) : PhpNode

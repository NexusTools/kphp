package com.nexustools.kphp.parser.ast

import com.nexustools.kphp.parser.PhpSourceSpan

/**
 * Directive entry in a `declare(...)` statement (e.g. `strict_types=1`, `ticks=1`).
 */
data class PhpDeclareDirectiveNode(
    val key: String,
    val value: PhpExpression,
    override val span: PhpSourceSpan = PhpSourceSpan.UNKNOWN
) : PhpNode

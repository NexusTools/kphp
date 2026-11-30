package com.nexustools.kphp.parser.ast

import com.nexustools.kphp.parser.PhpSourceSpan

/**
 * `elseif` branch inside an `if` statement.
 */
data class PhpElseIfNode(
    val condition: PhpExpression,
    val statements: List<PhpStatement>,
    override val span: PhpSourceSpan = PhpSourceSpan.UNKNOWN
) : PhpNode

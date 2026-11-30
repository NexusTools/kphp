package com.nexustools.kphp.parser.ast

import com.nexustools.kphp.parser.PhpSourceSpan

/**
 * Single `case` or `default` branch inside a `switch` statement.
 */
data class PhpSwitchCaseNode(
    val condition: PhpExpression?,
    val statements: List<PhpStatement>,
    override val span: PhpSourceSpan = PhpSourceSpan.UNKNOWN
) : PhpNode

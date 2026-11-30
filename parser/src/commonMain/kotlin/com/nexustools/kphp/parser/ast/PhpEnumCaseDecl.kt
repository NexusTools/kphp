package com.nexustools.kphp.parser.ast

import com.nexustools.kphp.parser.PhpSourceSpan

/**
 * Enum case declaration (`case Hearts;` or `case Ok = 200;`).
 */
data class PhpEnumCaseDecl(
    val name: String,
    val value: PhpExpression? = null,
    val attributes: List<PhpAttributeNode> = emptyList(),
    override val span: PhpSourceSpan = PhpSourceSpan.UNKNOWN
) : PhpStatement

package com.nexustools.kphp.parser.ast

import com.nexustools.kphp.parser.PhpSourceSpan

/**
 * Unqualified, qualified, relative (`namespace\foo`), or fully qualified (`\Foo\Bar`) symbol name.
 */
data class PhpNameExpr(
    val name: String,
    val isFullyQualified: Boolean = false,
    val isRelativeNamespace: Boolean = false,
    override val span: PhpSourceSpan = PhpSourceSpan.UNKNOWN
) : PhpExpression

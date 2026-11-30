package com.nexustools.kphp.parser.ast

import com.nexustools.kphp.parser.PhpSourceSpan

/**
 * Top-level or namespace-scoped `const FOO = 1, BAR = 2;` declaration.
 */
data class PhpConstStmt(
    val entries: List<PhpConstItemNode>,
    override val span: PhpSourceSpan = PhpSourceSpan.UNKNOWN
) : PhpStatement

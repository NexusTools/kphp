package com.nexustools.kphp.parser.ast

import com.nexustools.kphp.parser.PhpSourceSpan

/**
 * `namespace Foo\Bar;` or braced `namespace Foo\Bar { ... }` declaration.
 */
data class PhpNamespaceStmt(
    val name: String? = null,
    val statements: List<PhpStatement> = emptyList(),
    val isBraced: Boolean = false,
    override val span: PhpSourceSpan = PhpSourceSpan.UNKNOWN
) : PhpStatement

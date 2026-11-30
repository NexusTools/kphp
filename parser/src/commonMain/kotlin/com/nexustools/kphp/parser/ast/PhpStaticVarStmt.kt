package com.nexustools.kphp.parser.ast

import com.nexustools.kphp.parser.PhpSourceSpan

/**
 * `static $x = 0, $y;` function-local static variable declaration.
 */
data class PhpStaticVarStmt(
    val entries: List<PhpStaticVarItemNode>,
    override val span: PhpSourceSpan = PhpSourceSpan.UNKNOWN
) : PhpStatement

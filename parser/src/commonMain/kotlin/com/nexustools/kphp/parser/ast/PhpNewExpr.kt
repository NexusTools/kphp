package com.nexustools.kphp.parser.ast

import com.nexustools.kphp.parser.PhpSourceSpan

/**
 * Class instantiation expression (`new Foo(...)` or `new class(...) extends Bar { ... }`).
 */
data class PhpNewExpr(
    val classRef: PhpExpression? = null,
    val arguments: List<PhpArgumentNode> = emptyList(),
    val anonymousClass: PhpClassDecl? = null,
    override val span: PhpSourceSpan = PhpSourceSpan.UNKNOWN
) : PhpExpression

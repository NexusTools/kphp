package com.nexustools.kphp.parser.ast

import com.nexustools.kphp.parser.PhpSourceSpan

/**
 * Static class property access (`Foo::$bar` or `$cls::${$name}`).
 */
data class PhpStaticPropertyFetchExpr(
    val classRef: PhpExpression,
    val property: PhpExpression,
    override val span: PhpSourceSpan = PhpSourceSpan.UNKNOWN
) : PhpExpression

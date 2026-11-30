package com.nexustools.kphp.parser.ast

import com.nexustools.kphp.parser.PhpSourceSpan

/**
 * Class constant or `::class` fetch (`Foo::BAR`, `Foo::class`, `Foo::{$name}`).
 */
data class PhpClassConstFetchExpr(
    val classRef: PhpExpression,
    val constant: PhpExpression,
    override val span: PhpSourceSpan = PhpSourceSpan.UNKNOWN
) : PhpExpression

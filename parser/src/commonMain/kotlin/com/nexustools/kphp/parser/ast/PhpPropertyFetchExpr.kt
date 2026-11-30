package com.nexustools.kphp.parser.ast

import com.nexustools.kphp.parser.PhpSourceSpan

/**
 * Object instance property fetch (`$obj->prop` or `$obj->{$expr}`).
 */
data class PhpPropertyFetchExpr(
    val target: PhpExpression,
    val property: PhpExpression,
    override val span: PhpSourceSpan = PhpSourceSpan.UNKNOWN
) : PhpExpression

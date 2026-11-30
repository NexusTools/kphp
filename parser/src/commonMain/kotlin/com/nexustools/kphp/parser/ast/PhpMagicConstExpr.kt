package com.nexustools.kphp.parser.ast

import com.nexustools.kphp.parser.PhpSourceSpan

/**
 * PHP compile-time magic constant (`__FILE__`, `__DIR__`, `__LINE__`, `__FUNCTION__`,
 * `__CLASS__`, `__TRAIT__`, `__METHOD__`, `__NAMESPACE__`, `__PROPERTY__`).
 */
data class PhpMagicConstExpr(
    val name: String,
    override val span: PhpSourceSpan = PhpSourceSpan.UNKNOWN
) : PhpExpression

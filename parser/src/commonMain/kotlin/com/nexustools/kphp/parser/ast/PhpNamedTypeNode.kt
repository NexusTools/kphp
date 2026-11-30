package com.nexustools.kphp.parser.ast

import com.nexustools.kphp.parser.PhpSourceSpan

/**
 * Named PHP type (e.g. `int`, `string`, `self`, `static`, `parent`, `mixed`, `void`, `never`, `Foo\Bar`).
 */
data class PhpNamedTypeNode(
    val name: String,
    val isFullyQualified: Boolean = false,
    val isRelativeNamespace: Boolean = false,
    override val span: PhpSourceSpan = PhpSourceSpan.UNKNOWN
) : PhpTypeNode

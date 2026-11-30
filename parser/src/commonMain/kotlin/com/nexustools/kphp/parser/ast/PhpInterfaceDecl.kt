package com.nexustools.kphp.parser.ast

import com.nexustools.kphp.parser.PhpSourceSpan

/**
 * Interface declaration (`interface Foo extends A, B { ... }`).
 */
data class PhpInterfaceDecl(
    val name: String,
    val extendsNames: List<String> = emptyList(),
    val members: List<PhpStatement> = emptyList(),
    val attributes: List<PhpAttributeNode> = emptyList(),
    override val span: PhpSourceSpan = PhpSourceSpan.UNKNOWN
) : PhpStatement

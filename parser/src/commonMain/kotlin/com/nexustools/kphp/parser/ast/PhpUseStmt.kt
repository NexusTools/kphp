package com.nexustools.kphp.parser.ast

import com.nexustools.kphp.parser.PhpSourceSpan

/**
 * Namespace `use` import statement (supports `function`, `const`, and grouped `A\{B, C as D}`).
 */
data class PhpUseStmt(
    val kind: String = "class",
    val prefix: String? = null,
    val aliases: List<PhpUseAliasNode>,
    override val span: PhpSourceSpan = PhpSourceSpan.UNKNOWN
) : PhpStatement

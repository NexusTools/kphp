package com.nexustools.kphp.parser.ast

import com.nexustools.kphp.parser.PhpSourceSpan

/**
 * Braced compound statement `{ ... }`.
 */
data class PhpBlockStmt(
    val statements: List<PhpStatement>,
    override val span: PhpSourceSpan = PhpSourceSpan.UNKNOWN
) : PhpStatement

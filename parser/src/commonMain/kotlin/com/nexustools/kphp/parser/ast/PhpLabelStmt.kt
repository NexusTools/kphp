package com.nexustools.kphp.parser.ast

import com.nexustools.kphp.parser.PhpSourceSpan

/**
 * `label:` target statement for `goto`.
 */
data class PhpLabelStmt(
    val label: String,
    override val span: PhpSourceSpan = PhpSourceSpan.UNKNOWN
) : PhpStatement

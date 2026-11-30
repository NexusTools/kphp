package com.nexustools.kphp.parser

/**
 * A single lexical token produced by [PhpLexer].
 */
data class PhpToken(
    val type: PhpTokenType,
    val lexeme: String,
    val value: String = lexeme,
    val span: PhpSourceSpan = PhpSourceSpan.UNKNOWN,
    val isBinaryString: Boolean = false
)

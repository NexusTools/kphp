package com.nexustools.kphp.parser

/**
 * Lexer mode states for PHP tokenization including string interpolation and heredocs.
 */
enum class PhpLexerState {
    INITIAL,
    IN_SCRIPTING,
    DOUBLE_QUOTES,
    BACKTICK,
    HEREDOC,
    NOWDOC,
    VAR_OFFSET,
    LOOKING_FOR_PROPERTY,
    CURLY_INTERP
}

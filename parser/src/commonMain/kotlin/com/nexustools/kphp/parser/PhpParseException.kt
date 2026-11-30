package com.nexustools.kphp.parser

/**
 * Thrown when lexical analysis or parsing encounters invalid PHP syntax.
 */
class PhpParseException(
    message: String,
    val span: PhpSourceSpan = PhpSourceSpan.UNKNOWN,
    cause: Throwable? = null
) : RuntimeException(
    "${span.file}:${span.startLine}:${span.startColumn}: $message",
    cause
)

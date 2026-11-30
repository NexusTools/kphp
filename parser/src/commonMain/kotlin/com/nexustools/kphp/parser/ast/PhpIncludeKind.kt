package com.nexustools.kphp.parser.ast

/**
 * Kind of PHP file inclusion expression.
 */
enum class PhpIncludeKind {
    INCLUDE,
    INCLUDE_ONCE,
    REQUIRE,
    REQUIRE_ONCE
}

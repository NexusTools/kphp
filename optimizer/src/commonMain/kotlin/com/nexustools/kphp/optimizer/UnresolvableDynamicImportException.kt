package com.nexustools.kphp.optimizer

import com.nexustools.kphp.parser.PhpSourceSpan

/**
 * Thrown in [StaticImportPolicy.STRICT] mode when a reachable `include`/`require` target
 * cannot be statically resolved or loaded.
 */
class UnresolvableDynamicImportException(
    val includePathExpression: String,
    val containingFile: String,
    val span: PhpSourceSpan,
    message: String
) : RuntimeException(message)

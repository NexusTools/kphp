package com.nexustools.kphp.parser.ast

import com.nexustools.kphp.parser.PhpSourceSpan

/**
 * Base interface for all PHP AST nodes.
 */
sealed interface PhpNode {
    val span: PhpSourceSpan
}

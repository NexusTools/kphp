package com.nexustools.kphp.parser.ast

import com.nexustools.kphp.parser.PhpSourceSpan

/**
 * Root AST node representing a parsed PHP file or linked program.
 */
data class PhpProgram(
    val statements: List<PhpStatement>,
    val filePath: String = "<unknown>",
    override val span: PhpSourceSpan = PhpSourceSpan.UNKNOWN
) : PhpNode

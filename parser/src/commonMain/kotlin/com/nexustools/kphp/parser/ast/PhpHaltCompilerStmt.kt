package com.nexustools.kphp.parser.ast

import com.nexustools.kphp.parser.PhpSourceSpan

/**
 * `__halt_compiler();` statement marking the end of PHP compilation in the file.
 */
data class PhpHaltCompilerStmt(
    val remainingContent: String = "",
    override val span: PhpSourceSpan = PhpSourceSpan.UNKNOWN
) : PhpStatement

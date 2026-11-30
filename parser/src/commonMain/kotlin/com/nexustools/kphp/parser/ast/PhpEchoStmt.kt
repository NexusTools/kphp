package com.nexustools.kphp.parser.ast

import com.nexustools.kphp.parser.PhpSourceSpan

/**
 * `echo expr1, expr2;` or `<?= expr1, expr2 ?>` output statement.
 */
data class PhpEchoStmt(
    val expressions: List<PhpExpression>,
    override val span: PhpSourceSpan = PhpSourceSpan.UNKNOWN
) : PhpStatement

package com.nexustools.kphp.parser.ast

import com.nexustools.kphp.parser.PhpSourceSpan

/**
 * Inline HTML text outside `<?php ... ?>` tags.
 */
data class PhpInlineHtmlStmt(
    val html: String,
    override val span: PhpSourceSpan = PhpSourceSpan.UNKNOWN
) : PhpStatement

package com.nexustools.kphp.optimizer

import com.nexustools.kphp.parser.ast.PhpStatement

/**
 * Linked helper unit representing a value-returning or non-inlineable included PHP file.
 */
data class PhpLinkedHelperUnit(
    val id: String,
    val sourcePath: String,
    val statements: List<PhpStatement>
)

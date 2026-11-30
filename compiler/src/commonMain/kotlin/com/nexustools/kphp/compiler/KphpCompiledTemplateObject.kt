package com.nexustools.kphp.compiler

import com.nexustools.jitdynamo.ir.DynamoFormatTemplateKind

/**
 * Materialized pre-parsed format template object returned by
 * [KphpDynamoRuntimeHooks.resolveFormatTemplate] and cached once per module load.
 */
class KphpCompiledTemplateObject(
    val kind: DynamoFormatTemplateKind,
    val rawPattern: String,
    val sprintfOps: List<KphpFormatTemplateParser.SprintfOp> = emptyList(),
    val packOps: List<KphpFormatTemplateParser.PackOp> = emptyList(),
    val dateOps: List<KphpFormatTemplateParser.DateOp> = emptyList()
)

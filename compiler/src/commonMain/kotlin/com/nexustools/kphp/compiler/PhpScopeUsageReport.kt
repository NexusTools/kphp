package com.nexustools.kphp.compiler

/**
 * Scope usage and capture analysis summary for a PHP function, method, closure, arrow function,
 * or top-level script block.
 */
data class PhpScopeUsageReport(
    val parameters: List<String>,
    val byRefParameters: Set<String>,
    val locals: Set<String>,
    val readVars: Set<String>,
    val writtenVars: Set<String>,
    val byRefVars: Set<String>,
    val capturedValues: List<String>,
    val capturedByRef: Set<String>,
    val superglobalsUsed: Set<String>,
    val globalBindings: Set<String>,
    val staticVars: Set<String>,
    val usesThis: Boolean,
    val usesEval: Boolean,
    val usesExtract: Boolean,
    val usesCompact: Boolean,
    val usesVariableVariables: Boolean,
    val usesFuncGetArgs: Boolean,
    val isGenerator: Boolean,
    val isLeaf: Boolean = false,
    val isNoThrow: Boolean = false
) {
    val deoptRequired: Boolean
        get() = usesEval || usesExtract || usesCompact || usesVariableVariables

    fun isCapturedByRef(name: String): Boolean = name in capturedByRef

    fun needsCell(name: String): Boolean =
        name in byRefVars ||
            name in capturedByRef ||
            name in globalBindings ||
            name in staticVars
}

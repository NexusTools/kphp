package com.nexustools.kphp.compiler

import com.nexustools.kphp.parser.ast.*

/**
 * Analyzes PHP AST bodies (functions, methods, closures, arrow functions, property hooks, and
 * top-level statement lists) for local variables, by-reference cells, explicit/implicit captures,
 * superglobals, `$this`, generator yields, and `eval`/`extract`/`compact`/variable-variable
 * deoptimization requirements.
 */
class PhpScopeUsageAnalyzer {
    fun analyzeFunction(decl: PhpFunctionDecl): PhpScopeUsageReport {
        val state = AnalysisState()
        for (p in decl.params) {
            state.parameters.add(p.name)
            state.locals.add(p.name)
            if (p.byRef) {
                state.byRefParameters.add(p.name)
                state.byRefVars.add(p.name)
            }
            p.defaultValue?.let { visitExpr(it, state, isWrite = false, isByRefTarget = false) }
        }
        visitStatements(decl.body, state)
        return state.toReport()
    }

    fun analyzeMethod(decl: PhpMethodDecl): PhpScopeUsageReport {
        val state = AnalysisState()
        for (p in decl.params) {
            state.parameters.add(p.name)
            state.locals.add(p.name)
            if (p.byRef) {
                state.byRefParameters.add(p.name)
                state.byRefVars.add(p.name)
            }
            p.defaultValue?.let { visitExpr(it, state, isWrite = false, isByRefTarget = false) }
        }
        decl.body?.let { visitStatements(it, state) }
        return state.toReport()
    }

    fun analyzeClosure(expr: PhpClosureExpr): PhpScopeUsageReport {
        val state = AnalysisState()
        for (p in expr.params) {
            state.parameters.add(p.name)
            state.locals.add(p.name)
            if (p.byRef) {
                state.byRefParameters.add(p.name)
                state.byRefVars.add(p.name)
            }
            p.defaultValue?.let { visitExpr(it, state, isWrite = false, isByRefTarget = false) }
        }
        for (useNode in expr.uses) {
            if (useNode.name !in state.capturedValues) {
                state.capturedValues.add(useNode.name)
            }
            state.locals.add(useNode.name)
            if (useNode.byRef) {
                state.capturedByRef.add(useNode.name)
                state.byRefVars.add(useNode.name)
            }
        }
        visitStatements(expr.body, state)
        return state.toReport()
    }

    fun analyzeArrowFunction(expr: PhpArrowFunctionExpr): PhpScopeUsageReport {
        val state = AnalysisState()
        val paramNames = HashSet<String>()
        for (p in expr.params) {
            paramNames.add(p.name)
            state.parameters.add(p.name)
            state.locals.add(p.name)
            if (p.byRef) {
                state.byRefParameters.add(p.name)
                state.byRefVars.add(p.name)
            }
            p.defaultValue?.let { visitExpr(it, state, isWrite = false, isByRefTarget = false) }
        }
        visitExpr(expr.body, state, isWrite = false, isByRefTarget = false)
        // Arrow functions automatically capture free variables read in the expression body by value
        for (v in state.readVars) {
            if (v !in paramNames && v !in SUPERGLOBALS && v != "this" && v !in state.capturedValues) {
                state.capturedValues.add(v)
                state.locals.add(v)
            }
        }
        return state.toReport()
    }

    fun analyzeStatements(statements: List<PhpStatement>): PhpScopeUsageReport {
        val state = AnalysisState()
        visitStatements(statements, state)
        return state.toReport()
    }

    private class AnalysisState {
        val parameters = mutableListOf<String>()
        val byRefParameters = LinkedHashSet<String>()
        val locals = LinkedHashSet<String>()
        val readVars = LinkedHashSet<String>()
        val writtenVars = LinkedHashSet<String>()
        val byRefVars = LinkedHashSet<String>()
        val capturedValues = mutableListOf<String>()
        val capturedByRef = LinkedHashSet<String>()
        val superglobalsUsed = LinkedHashSet<String>()
        val globalBindings = LinkedHashSet<String>()
        val staticVars = LinkedHashSet<String>()
        var usesThis = false
        var usesEval = false
        var usesExtract = false
        var usesCompact = false
        var usesVariableVariables = false
        var usesFuncGetArgs = false
        var isGenerator = false
        var hasCalls = false
        var mayThrow = false

        fun toReport(): PhpScopeUsageReport {
            val deopt = usesEval || usesExtract || usesCompact || usesVariableVariables
            return PhpScopeUsageReport(
                parameters = parameters.toList(),
                byRefParameters = byRefParameters.toSet(),
                locals = locals.toSet(),
                readVars = readVars.toSet(),
                writtenVars = writtenVars.toSet(),
                byRefVars = byRefVars.toSet(),
                capturedValues = capturedValues.toList(),
                capturedByRef = capturedByRef.toSet(),
                superglobalsUsed = superglobalsUsed.toSet(),
                globalBindings = globalBindings.toSet(),
                staticVars = staticVars.toSet(),
                usesThis = usesThis,
                usesEval = usesEval,
                usesExtract = usesExtract,
                usesCompact = usesCompact,
                usesVariableVariables = usesVariableVariables,
                usesFuncGetArgs = usesFuncGetArgs,
                isGenerator = isGenerator,
                isLeaf = !hasCalls && !isGenerator && !deopt,
                isNoThrow = !mayThrow && !hasCalls && !deopt && !usesFuncGetArgs
            )
        }
    }

    private fun visitStatements(statements: List<PhpStatement>, state: AnalysisState) {
        for (stmt in statements) {
            visitStatement(stmt, state)
        }
    }

    private fun visitStatement(stmt: PhpStatement, state: AnalysisState) {
        when (stmt) {
            is PhpBlockStmt -> visitStatements(stmt.statements, state)
            is PhpNamespaceStmt -> visitStatements(stmt.statements, state)
            is PhpDeclareStmt -> {
                for (d in stmt.directives) visitExpr(d.value, state, isWrite = false, isByRefTarget = false)
                stmt.body?.let { visitStatements(it, state) }
            }
            is PhpExpressionStmt -> visitExpr(stmt.expression, state, isWrite = false, isByRefTarget = false)
            is PhpEchoStmt -> {
                for (e in stmt.expressions) visitExpr(e, state, isWrite = false, isByRefTarget = false)
            }
            is PhpReturnStmt -> stmt.expression?.let { visitExpr(it, state, isWrite = false, isByRefTarget = false) }
            is PhpThrowStmt -> {
                state.mayThrow = true
                visitExpr(stmt.expression, state, isWrite = false, isByRefTarget = false)
            }
            is PhpIfStmt -> {
                visitExpr(stmt.condition, state, isWrite = false, isByRefTarget = false)
                visitStatements(stmt.thenStatements, state)
                for (ei in stmt.elseIfs) {
                    visitExpr(ei.condition, state, isWrite = false, isByRefTarget = false)
                    visitStatements(ei.statements, state)
                }
                stmt.elseStatements?.let { visitStatements(it, state) }
            }
            is PhpWhileStmt -> {
                visitExpr(stmt.condition, state, isWrite = false, isByRefTarget = false)
                visitStatements(stmt.body, state)
            }
            is PhpDoWhileStmt -> {
                visitStatements(stmt.body, state)
                visitExpr(stmt.condition, state, isWrite = false, isByRefTarget = false)
            }
            is PhpForStmt -> {
                for (e in stmt.init) visitExpr(e, state, isWrite = false, isByRefTarget = false)
                for (e in stmt.condition) visitExpr(e, state, isWrite = false, isByRefTarget = false)
                for (e in stmt.update) visitExpr(e, state, isWrite = false, isByRefTarget = false)
                visitStatements(stmt.body, state)
            }
            is PhpForeachStmt -> {
                visitExpr(stmt.iterable, state, isWrite = false, isByRefTarget = false)
                stmt.keyVar?.let { visitExpr(it, state, isWrite = true, isByRefTarget = false) }
                visitExpr(stmt.valueVar, state, isWrite = true, isByRefTarget = stmt.byRef)
                visitStatements(stmt.body, state)
            }
            is PhpSwitchStmt -> {
                visitExpr(stmt.subject, state, isWrite = false, isByRefTarget = false)
                for (c in stmt.cases) {
                    c.condition?.let { visitExpr(it, state, isWrite = false, isByRefTarget = false) }
                    visitStatements(c.statements, state)
                }
            }
            is PhpTryStmt -> {
                visitStatements(stmt.tryStatements, state)
                for (c in stmt.catches) {
                    c.variable?.let {
                        state.locals.add(it)
                        state.writtenVars.add(it)
                    }
                    visitStatements(c.body, state)
                }
                stmt.finallyStatements?.let { visitStatements(it, state) }
            }
            is PhpGlobalStmt -> {
                for (v in stmt.variables) {
                    when (v) {
                        is PhpVariableExpr -> {
                            state.globalBindings.add(v.name)
                            state.byRefVars.add(v.name)
                            state.locals.add(v.name)
                        }
                        is PhpVariableVariableExpr -> {
                            state.usesVariableVariables = true
                            visitExpr(v.nameExpression, state, isWrite = false, isByRefTarget = false)
                        }
                        else -> visitExpr(v, state, isWrite = true, isByRefTarget = true)
                    }
                }
            }
            is PhpStaticVarStmt -> {
                for (entry in stmt.entries) {
                    state.staticVars.add(entry.name)
                    state.byRefVars.add(entry.name)
                    state.locals.add(entry.name)
                    entry.defaultValue?.let { visitExpr(it, state, isWrite = false, isByRefTarget = false) }
                }
            }
            is PhpUnsetStmt -> {
                for (v in stmt.variables) visitExpr(v, state, isWrite = true, isByRefTarget = false)
            }
            is PhpBreakStmt -> stmt.level?.let { visitExpr(it, state, isWrite = false, isByRefTarget = false) }
            is PhpContinueStmt -> stmt.level?.let { visitExpr(it, state, isWrite = false, isByRefTarget = false) }
            is PhpConstStmt -> {
                for (e in stmt.entries) visitExpr(e.value, state, isWrite = false, isByRefTarget = false)
            }
            // Nested declarations have their own scope; do not leak their locals/yields into enclosing scope
            is PhpFunctionDecl,
            is PhpClassDecl,
            is PhpInterfaceDecl,
            is PhpTraitDecl,
            is PhpEnumDecl,
            is PhpClassConstDecl,
            is PhpEnumCaseDecl,
            is PhpMethodDecl,
            is PhpPropertyDecl,
            is PhpTraitUseStmt,
            is PhpUseStmt,
            is PhpInlineHtmlStmt,
            is PhpGotoStmt,
            is PhpLabelStmt,
            is PhpHaltCompilerStmt -> Unit
        }
    }

    private fun visitExpr(
        expr: PhpExpression,
        state: AnalysisState,
        isWrite: Boolean,
        isByRefTarget: Boolean
    ) {
        when (expr) {
            is PhpVariableExpr -> {
                val name = expr.name
                if (name == "this") {
                    state.usesThis = true
                    return
                }
                if (name in SUPERGLOBALS) {
                    state.superglobalsUsed.add(name)
                    return
                }
                state.locals.add(name)
                if (isWrite) state.writtenVars.add(name) else state.readVars.add(name)
                if (isByRefTarget) state.byRefVars.add(name)
            }
            is PhpVariableVariableExpr -> {
                state.usesVariableVariables = true
                visitExpr(expr.nameExpression, state, isWrite = false, isByRefTarget = false)
            }
            is PhpEvalExpr -> {
                state.usesEval = true
                visitExpr(expr.expression, state, isWrite = false, isByRefTarget = false)
            }
            is PhpYieldExpr -> {
                state.isGenerator = true
                expr.key?.let { visitExpr(it, state, isWrite = false, isByRefTarget = false) }
                expr.value?.let { visitExpr(it, state, isWrite = false, isByRefTarget = false) }
            }
            is PhpYieldFromExpr -> {
                state.isGenerator = true
                visitExpr(expr.expression, state, isWrite = false, isByRefTarget = false)
            }
            is PhpAssignExpr -> {
                visitExpr(expr.value, state, isWrite = false, isByRefTarget = false)
                visitExpr(expr.target, state, isWrite = true, isByRefTarget = false)
            }
            is PhpAssignRefExpr -> {
                visitExpr(expr.value, state, isWrite = false, isByRefTarget = true)
                visitExpr(expr.target, state, isWrite = true, isByRefTarget = true)
            }
            is PhpCompoundAssignExpr -> {
                if (expr.operator == "/=" || expr.operator == "%=") state.mayThrow = true
                visitExpr(expr.target, state, isWrite = false, isByRefTarget = false)
                visitExpr(expr.target, state, isWrite = true, isByRefTarget = false)
                visitExpr(expr.value, state, isWrite = false, isByRefTarget = false)
            }
            is PhpUnaryExpr -> {
                val mutates = expr.operator == "++" || expr.operator == "--"
                visitExpr(expr.operand, state, isWrite = mutates, isByRefTarget = false)
            }
            is PhpBinaryExpr -> {
                if (expr.operator == "/" || expr.operator == "%") state.mayThrow = true
                visitExpr(expr.left, state, isWrite = false, isByRefTarget = false)
                visitExpr(expr.right, state, isWrite = false, isByRefTarget = false)
            }
            is PhpTernaryExpr -> {
                visitExpr(expr.condition, state, isWrite = false, isByRefTarget = false)
                expr.thenExpr?.let { visitExpr(it, state, isWrite = false, isByRefTarget = false) }
                visitExpr(expr.elseExpr, state, isWrite = false, isByRefTarget = false)
            }
            is PhpMatchExpr -> {
                if (expr.arms.none { it.conditions == null }) state.mayThrow = true
                visitExpr(expr.subject, state, isWrite = false, isByRefTarget = false)
                for (arm in expr.arms) {
                    arm.conditions?.forEach { visitExpr(it, state, isWrite = false, isByRefTarget = false) }
                    visitExpr(arm.body, state, isWrite = false, isByRefTarget = false)
                }
            }
            is PhpEncapsedStringExpr -> {
                for (p in expr.parts) visitExpr(p, state, isWrite = false, isByRefTarget = false)
            }
            is PhpArrayExpr -> {
                for (item in expr.items) {
                    item.key?.let { visitExpr(it, state, isWrite = false, isByRefTarget = false) }
                    visitExpr(item.value, state, isWrite = false, isByRefTarget = item.byRef)
                }
            }
            is PhpListExpr -> {
                for (item in expr.items) {
                    if (item != null) {
                        item.key?.let { visitExpr(it, state, isWrite = false, isByRefTarget = false) }
                        visitExpr(item.value, state, isWrite = true, isByRefTarget = item.byRef)
                    }
                }
            }
            is PhpArrayDimFetchExpr -> {
                visitExpr(expr.target, state, isWrite = isWrite, isByRefTarget = isByRefTarget)
                expr.index?.let { visitExpr(it, state, isWrite = false, isByRefTarget = false) }
            }
            is PhpPropertyFetchExpr -> {
                visitExpr(expr.target, state, isWrite = false, isByRefTarget = false)
                if (expr.property !is PhpNameExpr) {
                    visitExpr(expr.property, state, isWrite = false, isByRefTarget = false)
                }
            }
            is PhpNullsafePropertyFetchExpr -> {
                visitExpr(expr.target, state, isWrite = false, isByRefTarget = false)
                if (expr.property !is PhpNameExpr) {
                    visitExpr(expr.property, state, isWrite = false, isByRefTarget = false)
                }
            }
            is PhpStaticPropertyFetchExpr -> {
                visitExpr(expr.classRef, state, isWrite = false, isByRefTarget = false)
                if (expr.property !is PhpNameExpr) {
                    visitExpr(expr.property, state, isWrite = false, isByRefTarget = false)
                }
            }
            is PhpClassConstFetchExpr -> {
                visitExpr(expr.classRef, state, isWrite = false, isByRefTarget = false)
                if (expr.constant !is PhpNameExpr) {
                    visitExpr(expr.constant, state, isWrite = false, isByRefTarget = false)
                }
            }
            is PhpCallExpr -> {
                state.hasCalls = true
                state.mayThrow = true
                var byRefArgIndices: Set<Int> = emptySet()
                if (expr.callee is PhpNameExpr) {
                    val fnLower = (expr.callee as PhpNameExpr).name.removePrefix("\\").lowercase()
                    when (fnLower) {
                        "extract" -> state.usesExtract = true
                        "compact" -> state.usesCompact = true
                        "func_get_args", "func_get_arg", "func_num_args" -> state.usesFuncGetArgs = true
                    }
                    byRefArgIndices = STDLIB_BYREF_ARGS[fnLower].orEmpty()
                } else {
                    visitExpr(expr.callee, state, isWrite = false, isByRefTarget = false)
                }
                for ((idx, arg) in expr.arguments.withIndex()) {
                    val isByRef = arg.byRef || idx in byRefArgIndices
                    visitExpr(arg.value, state, isWrite = isByRef, isByRefTarget = isByRef)
                }
            }
            is PhpMethodCallExpr -> {
                state.hasCalls = true
                state.mayThrow = true
                visitExpr(expr.target, state, isWrite = false, isByRefTarget = false)
                if (expr.method !is PhpNameExpr) visitExpr(expr.method, state, isWrite = false, isByRefTarget = false)
                for (arg in expr.arguments) visitExpr(arg.value, state, isWrite = false, isByRefTarget = arg.byRef)
            }
            is PhpNullsafeMethodCallExpr -> {
                state.hasCalls = true
                state.mayThrow = true
                visitExpr(expr.target, state, isWrite = false, isByRefTarget = false)
                if (expr.method !is PhpNameExpr) visitExpr(expr.method, state, isWrite = false, isByRefTarget = false)
                for (arg in expr.arguments) visitExpr(arg.value, state, isWrite = false, isByRefTarget = arg.byRef)
            }
            is PhpStaticCallExpr -> {
                state.hasCalls = true
                state.mayThrow = true
                visitExpr(expr.classRef, state, isWrite = false, isByRefTarget = false)
                if (expr.method !is PhpNameExpr) visitExpr(expr.method, state, isWrite = false, isByRefTarget = false)
                for (arg in expr.arguments) visitExpr(arg.value, state, isWrite = false, isByRefTarget = arg.byRef)
            }
            is PhpNewExpr -> {
                state.hasCalls = true
                state.mayThrow = true
                expr.classRef?.let { visitExpr(it, state, isWrite = false, isByRefTarget = false) }
                for (arg in expr.arguments) visitExpr(arg.value, state, isWrite = false, isByRefTarget = arg.byRef)
            }
            is PhpPipeExpr -> {
                state.hasCalls = true
                state.mayThrow = true
                visitExpr(expr.left, state, isWrite = false, isByRefTarget = false)
                visitExpr(expr.right, state, isWrite = false, isByRefTarget = false)
            }
            is PhpClosureExpr -> {
                if (!expr.isStatic && !state.usesThis) {
                    val inner = analyzeClosure(expr)
                    if (inner.usesThis) state.usesThis = true
                }
                for (useNode in expr.uses) {
                    if (useNode.name in SUPERGLOBALS) {
                        state.superglobalsUsed.add(useNode.name)
                    } else {
                        state.locals.add(useNode.name)
                        state.readVars.add(useNode.name)
                        if (useNode.byRef) state.byRefVars.add(useNode.name)
                    }
                }
            }
            is PhpArrowFunctionExpr -> {
                val inner = analyzeArrowFunction(expr)
                if (!expr.isStatic && inner.usesThis) state.usesThis = true
                for (cap in inner.capturedValues) {
                    if (cap in SUPERGLOBALS) {
                        state.superglobalsUsed.add(cap)
                    } else {
                        state.locals.add(cap)
                        state.readVars.add(cap)
                    }
                }
            }
            is PhpCastExpr -> visitExpr(expr.expression, state, isWrite = false, isByRefTarget = false)
            is PhpIssetExpr -> {
                for (e in expr.expressions) visitExpr(e, state, isWrite = false, isByRefTarget = false)
            }
            is PhpEmptyExpr -> visitExpr(expr.expression, state, isWrite = false, isByRefTarget = false)
            is PhpIncludeExpr -> {
                state.hasCalls = true
                state.mayThrow = true
                visitExpr(expr.expression, state, isWrite = false, isByRefTarget = false)
            }
            is PhpExitExpr -> {
                state.mayThrow = true
                expr.expression?.let { visitExpr(it, state, isWrite = false, isByRefTarget = false) }
            }
            is PhpPrintExpr -> {
                state.hasCalls = true
                visitExpr(expr.expression, state, isWrite = false, isByRefTarget = false)
            }
            is PhpCloneExpr -> {
                state.hasCalls = true
                state.mayThrow = true
                visitExpr(expr.expression, state, isWrite = false, isByRefTarget = false)
            }
            is PhpInstanceofExpr -> {
                visitExpr(expr.left, state, isWrite = false, isByRefTarget = false)
                visitExpr(expr.classRef, state, isWrite = false, isByRefTarget = false)
            }
            is PhpSilenceExpr -> visitExpr(expr.expression, state, isWrite = false, isByRefTarget = false)
            is PhpThrowExpr -> {
                state.mayThrow = true
                visitExpr(expr.expression, state, isWrite = false, isByRefTarget = false)
            }
            is PhpNullLit, is PhpBoolLit, is PhpIntLit, is PhpFloatLit, is PhpStringLit,
            is PhpNameExpr, is PhpMagicConstExpr -> Unit
        }
    }

    companion object {
        val SUPERGLOBALS: Set<String> = setOf(
            "_GET", "_POST", "_SERVER", "_COOKIE", "_FILES", "_ENV", "_REQUEST", "_SESSION", "GLOBALS"
        )

        val STDLIB_BYREF_ARGS: Map<String, Set<Int>> = mapOf(
            "sort" to setOf(0),
            "rsort" to setOf(0),
            "asort" to setOf(0),
            "arsort" to setOf(0),
            "ksort" to setOf(0),
            "krsort" to setOf(0),
            "usort" to setOf(0),
            "uasort" to setOf(0),
            "uksort" to setOf(0),
            "shuffle" to setOf(0),
            "natsort" to setOf(0),
            "natcasesort" to setOf(0),
            "array_pop" to setOf(0),
            "array_push" to setOf(0),
            "array_shift" to setOf(0),
            "array_unshift" to setOf(0),
            "array_splice" to setOf(0),
            "array_walk" to setOf(0),
            "array_walk_recursive" to setOf(0),
            "reset" to setOf(0),
            "end" to setOf(0),
            "next" to setOf(0),
            "prev" to setOf(0),
            "preg_match" to setOf(2),
            "preg_match_all" to setOf(2),
            "preg_replace" to setOf(4),
            "preg_replace_callback" to setOf(4),
            "preg_filter" to setOf(4),
            "str_replace" to setOf(3),
            "str_ireplace" to setOf(3),
            "parse_str" to setOf(1),
            "settype" to setOf(0),
            "exec" to setOf(1, 2),
            "system" to setOf(1),
            "passthru" to setOf(1),
            "flock" to setOf(2),
            "fsockopen" to setOf(2, 3),
            "pfsockopen" to setOf(2, 3),
            "stream_select" to setOf(0, 1, 2),
            "openssl_sign" to setOf(1),
            "openssl_public_encrypt" to setOf(1),
            "openssl_private_decrypt" to setOf(1),
            "openssl_random_pseudo_bytes" to setOf(1),
            "openssl_encrypt" to setOf(5),
            "openssl_pkey_export" to setOf(1),
            "openssl_csr_export" to setOf(1),
            "openssl_x509_export" to setOf(1),
            "openssl_pkcs12_export" to setOf(1),
            "openssl_pkcs12_read" to setOf(1),
            "openssl_seal" to setOf(1, 2, 5),
            "openssl_open" to setOf(1),
            "curl_multi_exec" to setOf(1),
            "xml_parse_into_struct" to setOf(2, 3),
            "preg_replace_callback_array" to setOf(3),
            "similar_text" to setOf(2)
        )
    }
}

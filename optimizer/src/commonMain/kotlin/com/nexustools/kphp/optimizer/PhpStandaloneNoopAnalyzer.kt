package com.nexustools.kphp.optimizer

import com.nexustools.kphp.optimizer.PhpCompileTimeValue.BoolVal
import com.nexustools.kphp.optimizer.PhpCompileTimeValue.IntVal
import com.nexustools.kphp.optimizer.PhpCompileTimeValue.StrVal
import com.nexustools.kphp.parser.ast.*

/**
 * Generic standalone no-op analyzer for a Stage-1-optimized [PhpProgram] assuming direct
 * standalone entrypoint execution (no prior PHP file has executed; only [PhpEngineCompileConfig]
 * constants, defines, extensions, and builtin symbols exist initially).
 */
class PhpStandaloneNoopAnalyzer(
    private val config: PhpEngineCompileConfig = PhpEngineCompileConfig.default()
) {
    private class StandaloneState(
        val declaredConstants: MutableSet<String> = LinkedHashSet(),
        val declaredFunctions: MutableSet<String> = LinkedHashSet(),
        val declaredClasses: MutableSet<String> = LinkedHashSet(),
        val declaredInterfaces: MutableSet<String> = LinkedHashSet(),
        val declaredTraits: MutableSet<String> = LinkedHashSet(),
        val declaredEnums: MutableSet<String> = LinkedHashSet(),
        var hasDynamicBoundary: Boolean = false,
        var hasDeclarations: Boolean = false,
        var hasConstantBranchPruned: Boolean = false,
        var sawTerminatingGuardExit: Boolean = false
    )

    fun analyze(program: PhpProgram): PhpStandaloneNoopResult {
        val state = StandaloneState()
        val outcome = analyzeStatements(program.statements, "", state)
        if (!outcome) return PhpStandaloneNoopResult.NotNoop
        return when {
            state.sawTerminatingGuardExit -> PhpStandaloneNoopResult.Noop(PhpNoopReason.GUARD_EXIT)
            state.hasConstantBranchPruned && !state.hasDeclarations -> PhpStandaloneNoopResult.Noop(PhpNoopReason.CONSTANT_BRANCH_NOOP)
            state.hasDeclarations -> PhpStandaloneNoopResult.Noop(PhpNoopReason.DECLARATIONS_ONLY)
            else -> PhpStandaloneNoopResult.Noop(PhpNoopReason.EMPTY_FILE)
        }
    }

    private fun analyzeStatements(
        statements: List<PhpStatement>,
        namespace: String,
        state: StandaloneState
    ): Boolean {
        for (stmt in statements) {
            if (state.sawTerminatingGuardExit) return true
            if (!analyzeStatement(stmt, namespace, state)) {
                return false
            }
        }
        return true
    }

    private fun analyzeStatement(
        stmt: PhpStatement,
        namespace: String,
        state: StandaloneState
    ): Boolean = when (stmt) {
        is PhpInlineHtmlStmt -> stmt.html.isEmpty()
        is PhpUseStmt -> {
            state.hasDeclarations = true
            true
        }
        is PhpDeclareStmt -> {
            state.hasDeclarations = true
            val body = stmt.body
            if (body != null) analyzeStatements(body, namespace, state) else true
        }
        is PhpNamespaceStmt -> {
            state.hasDeclarations = true
            val nextNs = stmt.name?.removePrefix("\\") ?: ""
            analyzeStatements(stmt.statements, nextNs, state)
        }
        is PhpFunctionDecl -> {
            state.hasDeclarations = true
            state.declaredFunctions.add(PhpDeclaredSymbolCollector.qualifyLower(namespace, stmt.name))
            true
        }
        is PhpClassDecl -> {
            state.hasDeclarations = true
            stmt.name?.let { state.declaredClasses.add(PhpDeclaredSymbolCollector.qualifyLower(namespace, it)) }
            true
        }
        is PhpInterfaceDecl -> {
            state.hasDeclarations = true
            state.declaredInterfaces.add(PhpDeclaredSymbolCollector.qualifyLower(namespace, stmt.name))
            true
        }
        is PhpTraitDecl -> {
            state.hasDeclarations = true
            state.declaredTraits.add(PhpDeclaredSymbolCollector.qualifyLower(namespace, stmt.name))
            true
        }
        is PhpEnumDecl -> {
            state.hasDeclarations = true
            val fqn = PhpDeclaredSymbolCollector.qualifyLower(namespace, stmt.name)
            state.declaredClasses.add(fqn)
            state.declaredEnums.add(fqn)
            true
        }
        is PhpConstStmt -> {
            state.hasDeclarations = true
            for (entry in stmt.entries) {
                state.declaredConstants.add(PhpDeclaredSymbolCollector.qualifyExact(namespace, entry.name))
            }
            true
        }
        is PhpHaltCompilerStmt -> true
        is PhpBlockStmt -> analyzeStatements(stmt.statements, namespace, state)
        is PhpReturnStmt -> {
            val retExpr = stmt.expression
            if (retExpr == null || isPureLiteralWithoutOutput(retExpr, namespace, state)) {
                state.sawTerminatingGuardExit = true
                true
            } else {
                false
            }
        }
        is PhpIfStmt -> analyzeIfStatement(stmt, namespace, state)
        is PhpWhileStmt -> {
            val condVal = evalStandaloneConst(stmt.condition, namespace, state)
            if (condVal != null && !condVal.isTruthy()) {
                state.hasConstantBranchPruned = true
                true
            } else {
                false
            }
        }
        is PhpExpressionStmt -> analyzeExpressionStatement(stmt.expression, namespace, state)
        is PhpEchoStmt, is PhpThrowStmt, is PhpForStmt, is PhpForeachStmt, is PhpDoWhileStmt,
        is PhpSwitchStmt, is PhpTryStmt, is PhpGlobalStmt, is PhpStaticVarStmt, is PhpUnsetStmt,
        is PhpGotoStmt, is PhpLabelStmt, is PhpBreakStmt, is PhpContinueStmt,
        is PhpClassConstDecl, is PhpEnumCaseDecl, is PhpMethodDecl, is PhpPropertyDecl,
        is PhpTraitUseStmt -> false
    }

    private fun analyzeIfStatement(
        stmt: PhpIfStmt,
        namespace: String,
        state: StandaloneState
    ): Boolean {
        val condVal = evalStandaloneConst(stmt.condition, namespace, state) ?: return false
        if (condVal.isTruthy()) {
            state.hasConstantBranchPruned = true
            return analyzeStatements(stmt.thenStatements, namespace, state)
        }
        state.hasConstantBranchPruned = true
        for (ei in stmt.elseIfs) {
            val eiVal = evalStandaloneConst(ei.condition, namespace, state) ?: return false
            if (eiVal.isTruthy()) {
                return analyzeStatements(ei.statements, namespace, state)
            }
        }
        val elseStmts = stmt.elseStatements ?: return true
        return analyzeStatements(elseStmts, namespace, state)
    }

    private fun analyzeExpressionStatement(
        expr: PhpExpression,
        namespace: String,
        state: StandaloneState
    ): Boolean {
        return when (expr) {
            is PhpExitExpr -> isSilentZeroExit(expr, namespace, state).also {
                if (it) state.sawTerminatingGuardExit = true
            }
            is PhpBinaryExpr -> {
                val op = expr.operator
                if (op == "||" || op == "or") {
                    val lv = evalStandaloneConst(expr.left, namespace, state) ?: return false
                    if (lv.isTruthy()) {
                        state.hasConstantBranchPruned = true
                        true
                    } else {
                        analyzeExpressionStatement(expr.right, namespace, state)
                    }
                } else if (op == "&&" || op == "and") {
                    val lv = evalStandaloneConst(expr.left, namespace, state) ?: return false
                    if (!lv.isTruthy()) {
                        state.hasConstantBranchPruned = true
                        true
                    } else {
                        analyzeExpressionStatement(expr.right, namespace, state)
                    }
                } else {
                    isPureLiteralWithoutOutput(expr, namespace, state)
                }
            }
            else -> isPureLiteralWithoutOutput(expr, namespace, state)
        }
    }

    private fun isSilentZeroExit(
        exitExpr: PhpExitExpr,
        namespace: String,
        state: StandaloneState
    ): Boolean {
        val arg = exitExpr.expression ?: return true
        val v = evalStandaloneConst(arg, namespace, state) ?: return false
        // In PHP, exit("msg") outputs "msg"; exit(1) sets non-zero exit status; only exit(0) is silent zero-exit.
        return v is IntVal && v.value == 0L
    }

    private fun isPureLiteralWithoutOutput(
        expr: PhpExpression,
        namespace: String,
        state: StandaloneState
    ): Boolean = when (expr) {
        is PhpNullLit, is PhpBoolLit, is PhpIntLit, is PhpFloatLit, is PhpStringLit -> true
        is PhpUnaryExpr -> expr.isPrefix && expr.operator in setOf("!", "+", "-", "~") &&
            isPureLiteralWithoutOutput(expr.operand, namespace, state)
        is PhpArrayExpr -> expr.items.all { item ->
            val key = item.key
            !item.byRef && !item.unpack &&
                (key == null || isPureLiteralWithoutOutput(key, namespace, state)) &&
                isPureLiteralWithoutOutput(item.value, namespace, state)
        }
        else -> evalStandaloneConst(expr, namespace, state) != null
    }

    private fun evalStandaloneConst(
        expr: PhpExpression,
        namespace: String,
        state: StandaloneState
    ): PhpCompileTimeValue? = when (expr) {
        is PhpNullLit -> PhpCompileTimeValue.NullVal
        is PhpBoolLit -> BoolVal(expr.value)
        is PhpIntLit -> IntVal(expr.value)
        is PhpFloatLit -> PhpCompileTimeValue.FloatVal(expr.value)
        is PhpStringLit -> StrVal(expr.value)
        is PhpNameExpr -> {
            val clean = expr.name.removePrefix("\\")
            when {
                !expr.isFullyQualified && !expr.isRelativeNamespace && clean.equals("true", true) -> BoolVal(true)
                !expr.isFullyQualified && !expr.isRelativeNamespace && clean.equals("false", true) -> BoolVal(false)
                !expr.isFullyQualified && !expr.isRelativeNamespace && clean.equals("null", true) -> PhpCompileTimeValue.NullVal
                else -> config.constants[PhpOptimizationContext.normalizeConstantName(clean)]
            }
        }
        is PhpUnaryExpr -> {
            if (!expr.isPrefix) null
            else {
                val inner = evalStandaloneConst(expr.operand, namespace, state) ?: return null
                when (expr.operator) {
                    "!" -> BoolVal(!inner.isTruthy())
                    "+" -> IntVal(inner.toPhpInt())
                    "-" -> IntVal(-inner.toPhpInt())
                    else -> null
                }
            }
        }
        is PhpBinaryExpr -> {
            val op = expr.operator
            val lv = evalStandaloneConst(expr.left, namespace, state)
            when (op) {
                "&&", "and" -> {
                    if (lv != null && !lv.isTruthy()) BoolVal(false)
                    else if (lv != null) evalStandaloneConst(expr.right, namespace, state)?.let { BoolVal(it.isTruthy()) }
                    else null
                }
                "||", "or" -> {
                    if (lv != null && lv.isTruthy()) BoolVal(true)
                    else if (lv != null) evalStandaloneConst(expr.right, namespace, state)?.let { BoolVal(it.isTruthy()) }
                    else null
                }
                else -> {
                    val rv = evalStandaloneConst(expr.right, namespace, state)
                    if (lv == null || rv == null) null
                    else when (op) {
                        "===" -> BoolVal(lv.strictEquals(rv))
                        "!==" -> BoolVal(!lv.strictEquals(rv))
                        "==" -> BoolVal(lv.looseEquals(rv))
                        "!=", "<>" -> BoolVal(!lv.looseEquals(rv))
                        "." -> StrVal(lv.toPhpString() + rv.toPhpString())
                        else -> null
                    }
                }
            }
        }
        is PhpCallExpr -> evalStandaloneBuiltinPredicate(expr, namespace, state)
        else -> null
    }

    private fun evalStandaloneBuiltinPredicate(
        call: PhpCallExpr,
        namespace: String,
        state: StandaloneState
    ): PhpCompileTimeValue? {
        if (call.isFirstClassCallable) return null
        val nameExpr = call.callee as? PhpNameExpr ?: return null
        val fnName = nameExpr.name.removePrefix("\\").lowercase()
        if (state.hasDynamicBoundary) return null

        val argValues = ArrayList<PhpCompileTimeValue>(call.arguments.size)
        for (a in call.arguments) {
            if (a.unpack || a.byRef || a.name != null) return null
            val v = evalStandaloneConst(a.value, namespace, state) ?: return null
            argValues.add(v)
        }

        return when (fnName) {
            "defined" -> {
                val target = (argValues.singleOrNull() as? StrVal)?.value?.let {
                    PhpOptimizationContext.normalizeConstantName(it)
                } ?: return null
                val known = state.declaredConstants.contains(target) ||
                    config.defines[target] == true ||
                    config.constants.containsKey(target)
                BoolVal(known)
            }
            "function_exists" -> {
                val target = (argValues.singleOrNull() as? StrVal)?.value?.let {
                    PhpOptimizationContext.normalizeSymbolName(it)
                } ?: return null
                val known = state.declaredFunctions.contains(target) ||
                    config.builtinFunctions.contains(target) ||
                    config.optFuns.containsKey(target)
                BoolVal(known)
            }
            "class_exists" -> {
                if (argValues.isEmpty() || argValues.size > 2) return null
                val target = (argValues[0] as? StrVal)?.value?.let {
                    PhpOptimizationContext.normalizeSymbolName(it)
                } ?: return null
                val known = state.declaredClasses.contains(target) || config.builtinClasses.contains(target) ||
                    state.declaredEnums.contains(target) || config.builtinEnums.contains(target)
                BoolVal(known)
            }
            "interface_exists" -> {
                if (argValues.isEmpty() || argValues.size > 2) return null
                val target = (argValues[0] as? StrVal)?.value?.let {
                    PhpOptimizationContext.normalizeSymbolName(it)
                } ?: return null
                val known = state.declaredInterfaces.contains(target) || config.builtinInterfaces.contains(target)
                BoolVal(known)
            }
            "trait_exists" -> {
                if (argValues.isEmpty() || argValues.size > 2) return null
                val target = (argValues[0] as? StrVal)?.value?.let {
                    PhpOptimizationContext.normalizeSymbolName(it)
                } ?: return null
                BoolVal(state.declaredTraits.contains(target) || config.builtinTraits.contains(target))
            }
            "enum_exists" -> {
                if (argValues.isEmpty() || argValues.size > 2) return null
                val target = (argValues[0] as? StrVal)?.value?.let {
                    PhpOptimizationContext.normalizeSymbolName(it)
                } ?: return null
                BoolVal(state.declaredEnums.contains(target) || config.builtinEnums.contains(target))
            }
            "extension_loaded" -> {
                val target = (argValues.singleOrNull() as? StrVal)?.value?.lowercase() ?: return null
                BoolVal(config.loadedExtensions.contains(target))
            }
            else -> {
                val optFun = config.optFuns[fnName] ?: return null
                val ctx = PhpOptimizationContext(
                    config = config,
                    staticEnv = null,
                    currentNamespace = namespace
                )
                when (val res = optFun.optimize(ctx, argValues)) {
                    is PhpOptResult.Value -> res.value
                    PhpOptResult.Leave -> null
                }
            }
        }
    }
}

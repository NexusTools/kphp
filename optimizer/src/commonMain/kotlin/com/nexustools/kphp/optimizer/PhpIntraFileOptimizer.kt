package com.nexustools.kphp.optimizer

import com.nexustools.kphp.optimizer.PhpCompileTimeValue.*
import com.nexustools.kphp.parser.ast.*
import kotlin.math.pow

/**
 * Stage 1 intra-file AST optimizer.
 * Collects file-local declarations to prevent shadowing, folds magic constants,
 * engine constants, synchronous [PhpAstOptFun] calls, pure expressions, literal offsets,
 * and prunes dead branches / unreachable statements.
 */
class PhpIntraFileOptimizer(
    private val config: PhpEngineCompileConfig = PhpEngineCompileConfig.default(),
    private val staticEnv: PhpStaticEnv? = null
) {
    private enum class ArithOp {
        ADD,
        SUB,
        MUL
    }

    var isDirty: Boolean = false
        private set

    fun resetDirty() {
        isDirty = false
    }

    internal data class Scope(
        val filePath: String,
        val namespace: String = "",
        val className: String? = null,
        val traitName: String? = null,
        val inTrait: Boolean = false,
        val functionName: String? = null,
        val methodName: String? = null,
        val inFunctionScope: Boolean = false,
        val useClassAliases: MutableMap<String, String> = HashMap(),
        val useFunctionAliases: MutableMap<String, String> = HashMap(),
        val useConstAliases: MutableMap<String, String> = HashMap()
    ) {
        fun copyForBlock(): Scope = copy(
            useClassAliases = HashMap(useClassAliases),
            useFunctionAliases = HashMap(useFunctionAliases),
            useConstAliases = HashMap(useConstAliases)
        )
    }

    internal fun newScope(
        filePath: String,
        namespace: String = "",
        inFunctionScope: Boolean = false
    ): Scope = Scope(
        filePath = filePath,
        namespace = namespace,
        inFunctionScope = inFunctionScope
    )

    internal fun optimizeStatementInScope(
        stmt: PhpStatement,
        scope: Scope,
        collector: PhpDeclaredSymbolCollector
    ): List<PhpStatement> {
        val optimized = optimizeStatement(stmt, scope, collector)
        if (optimized.size != 1 || optimized[0] !== stmt) {
            isDirty = true
        }
        return optimized
    }

    internal fun optimizeExpressionInScope(
        expr: PhpExpression,
        scope: Scope,
        collector: PhpDeclaredSymbolCollector
    ): PhpExpression = optimizeExpr(expr, scope, collector)

    internal fun evaluateExpressionInScope(
        expr: PhpExpression,
        scope: Scope,
        collector: PhpDeclaredSymbolCollector
    ): PhpCompileTimeValue? = literalValue(expr, scope, collector)

    fun optimize(program: PhpProgram): PhpProgram {
        val collector = PhpDeclaredSymbolCollector.collect(program)
        val rootScope = Scope(filePath = program.filePath)
        val optStmts = optimizeStatementList(program.statements, rootScope, collector)
        var current = if (optStmts === program.statements) program else program.copy(statements = optStmts)
        if (config.astPasses.isNotEmpty()) {
            val ctx = PhpOptimizationContext(
                config = config,
                staticEnv = staticEnv,
                currentFile = program.filePath
            )
            val sortedPasses = config.astPasses.sortedWith(compareBy<PhpAstOptimizationPass>({ it.priority }, { it.id }))
            var changed = false
            for (pass in sortedPasses) {
                val next = pass.optimize(current, ctx)
                if (next !== current && next != current) {
                    current = next
                    changed = true
                }
            }
            if (changed) {
                isDirty = true
                val nextCollector = PhpDeclaredSymbolCollector.collect(current)
                val reopt = optimizeStatementList(current.statements, Scope(filePath = current.filePath), nextCollector)
                if (reopt !== current.statements) {
                    current = current.copy(statements = reopt)
                }
            }
        }
        return current
    }

    fun optimizeStatements(
        statements: List<PhpStatement>,
        filePath: String,
        collector: PhpDeclaredSymbolCollector,
        initialNamespace: String = "",
        inFunctionScope: Boolean = false
    ): List<PhpStatement> {
        val scope = Scope(
            filePath = filePath,
            namespace = initialNamespace,
            inFunctionScope = inFunctionScope
        )
        return optimizeStatementList(statements, scope, collector)
    }

    fun evaluateExpression(
        expr: PhpExpression,
        filePath: String = "<unknown>",
        namespace: String = "",
        inFunctionScope: Boolean = false
    ): PhpCompileTimeValue? {
        val scope = Scope(filePath = filePath, namespace = namespace, inFunctionScope = inFunctionScope)
        return literalValue(expr, scope, EMPTY_COLLECTOR)
    }

    private fun optimizeStatementList(
        statements: List<PhpStatement>,
        scope: Scope,
        collector: PhpDeclaredSymbolCollector
    ): List<PhpStatement> {
        if (statements.isEmpty()) return statements
        var out: MutableList<PhpStatement>? = null
        var terminated = false

        for (i in 0 until statements.size) {
            val stmt = statements[i]
            if (terminated && !isHoistedOrLabel(stmt)) {
                isDirty = true
                if (out == null) {
                    out = ArrayList<PhpStatement>(statements.size).apply {
                        for (j in 0 until i) add(statements[j])
                    }
                }
                continue
            }
            val optimized = optimizeStatement(stmt, scope, collector)
            val unchanged = optimized.size == 1 && optimized[0] === stmt
            if (!unchanged) {
                isDirty = true
                if (out == null) {
                    out = ArrayList<PhpStatement>(statements.size).apply {
                        for (j in 0 until i) add(statements[j])
                    }
                }
            }
            if (out != null) {
                for (s in optimized) {
                    out.add(s)
                    if (s is PhpReturnStmt || s is PhpThrowStmt || s is PhpBreakStmt || s is PhpContinueStmt) {
                        terminated = true
                    } else if (s is PhpExpressionStmt && s.expression is PhpThrowExpr) {
                        terminated = true
                    }
                }
            } else {
                if (stmt is PhpReturnStmt || stmt is PhpThrowStmt || stmt is PhpBreakStmt || stmt is PhpContinueStmt) {
                    terminated = true
                } else if (stmt is PhpExpressionStmt && stmt.expression is PhpThrowExpr) {
                    terminated = true
                }
            }
        }
        return out ?: statements
    }

    private fun isHoistedOrLabel(stmt: PhpStatement): Boolean = when (stmt) {
        is PhpFunctionDecl,
        is PhpClassDecl,
        is PhpInterfaceDecl,
        is PhpTraitDecl,
        is PhpEnumDecl,
        is PhpLabelStmt -> true
        else -> false
    }

    private fun optimizeStatement(
        stmt: PhpStatement,
        scope: Scope,
        collector: PhpDeclaredSymbolCollector
    ): List<PhpStatement> = when (stmt) {
        is PhpNamespaceStmt -> {
            val nsName = stmt.name?.removePrefix("\\") ?: ""
            val nsScope = Scope(
                filePath = scope.filePath,
                namespace = nsName,
                inFunctionScope = scope.inFunctionScope
            )
            val body = optimizeStatementList(stmt.statements, nsScope, collector)
            if (body === stmt.statements) listOf(stmt) else { isDirty = true; listOf(stmt.copy(statements = body)) }
        }
        is PhpUseStmt -> {
            recordUseAliases(stmt, scope)
            listOf(stmt)
        }
        is PhpBlockStmt -> {
            val body = optimizeStatementList(stmt.statements, scope, collector)
            if (body === stmt.statements) listOf(stmt) else { isDirty = true; listOf(stmt.copy(statements = body)) }
        }
        is PhpFunctionDecl -> {
            val fnFqn = qualifyOriginal(scope.namespace, stmt.name)
            val fnScope = scope.copyForBlock().copy(
                className = null,
                traitName = null,
                inTrait = false,
                functionName = fnFqn,
                methodName = null,
                inFunctionScope = true
            )
            val params = stmt.params.map { p ->
                p.copy(defaultValue = p.defaultValue?.let { optimizeExpr(it, scope, collector) })
            }
            val body = optimizeStatementList(stmt.body, fnScope, collector)
            listOf(stmt.copy(params = params, body = body))
        }
        is PhpClassDecl -> {
            val clsFqn = stmt.name?.let { qualifyOriginal(scope.namespace, it) }
            val clsScope = scope.copyForBlock().copy(
                className = clsFqn,
                traitName = null,
                inTrait = false
            )
            val members = stmt.members.flatMap { optimizeStatement(it, clsScope, collector) }
            listOf(stmt.copy(members = members))
        }
        is PhpInterfaceDecl -> {
            val ifaceFqn = qualifyOriginal(scope.namespace, stmt.name)
            val ifaceScope = scope.copyForBlock().copy(className = ifaceFqn, traitName = null, inTrait = false)
            val members = stmt.members.flatMap { optimizeStatement(it, ifaceScope, collector) }
            listOf(stmt.copy(members = members))
        }
        is PhpTraitDecl -> {
            val trFqn = qualifyOriginal(scope.namespace, stmt.name)
            val trScope = scope.copyForBlock().copy(className = null, traitName = trFqn, inTrait = true)
            val members = stmt.members.flatMap { optimizeStatement(it, trScope, collector) }
            listOf(stmt.copy(members = members))
        }
        is PhpEnumDecl -> {
            val enumFqn = qualifyOriginal(scope.namespace, stmt.name)
            val enumScope = scope.copyForBlock().copy(className = enumFqn, traitName = null, inTrait = false)
            val members = stmt.members.flatMap { optimizeStatement(it, enumScope, collector) }
            listOf(stmt.copy(members = members))
        }
        is PhpEnumCaseDecl -> {
            listOf(stmt.copy(value = stmt.value?.let { optimizeExpr(it, scope, collector) }))
        }
        is PhpPropertyDecl -> {
            val entries = stmt.entries.map { e ->
                e.copy(defaultValue = e.defaultValue?.let { optimizeExpr(it, scope, collector) })
            }
            val hooks = stmt.hooks.map { h ->
                val hScope = scope.copyForBlock().copy(inFunctionScope = true)
                h.copy(
                    body = h.body?.let { optimizeStatementList(it, hScope, collector) },
                    expressionBody = h.expressionBody?.let { optimizeExpr(it, hScope, collector) }
                )
            }
            listOf(stmt.copy(entries = entries, hooks = hooks))
        }
        is PhpClassConstDecl -> {
            val entries = stmt.entries.map { e ->
                e.copy(value = optimizeExpr(e.value, scope, collector))
            }
            listOf(stmt.copy(entries = entries))
        }
        is PhpMethodDecl -> {
            val owner = scope.className ?: scope.traitName
            val methodFqn = if (owner != null) "$owner::${stmt.name}" else null
            val mScope = scope.copyForBlock().copy(
                functionName = stmt.name,
                methodName = methodFqn,
                inFunctionScope = true
            )
            val params = stmt.params.map { p ->
                p.copy(defaultValue = p.defaultValue?.let { optimizeExpr(it, scope, collector) })
            }
            val body = stmt.body?.let { optimizeStatementList(it, mScope, collector) }
            listOf(stmt.copy(params = params, body = body))
        }
        is PhpConstStmt -> {
            val entries = stmt.entries.map { e ->
                e.copy(value = optimizeExpr(e.value, scope, collector))
            }
            listOf(stmt.copy(entries = entries))
        }
        is PhpEchoStmt -> {
            listOf(stmt.copy(expressions = stmt.expressions.map { optimizeExpr(it, scope, collector) }))
        }
        is PhpStaticVarStmt -> {
            val entries = stmt.entries.map { e ->
                e.copy(defaultValue = e.defaultValue?.let { optimizeExpr(it, scope, collector) })
            }
            listOf(stmt.copy(entries = entries))
        }
        is PhpUnsetStmt -> {
            listOf(stmt.copy(variables = stmt.variables.map { optimizeExpr(it, scope, collector) }))
        }
        is PhpIfStmt -> optimizeIfStatement(stmt, scope, collector)
        is PhpWhileStmt -> {
            val cond = optimizeExpr(stmt.condition, scope, collector)
            val condVal = literalValue(cond, scope, collector)
            if (condVal != null && !condVal.isTruthy()) {
                isDirty = true
                emptyList()
            } else {
                val body = optimizeStatementList(stmt.body, scope, collector)
                if (cond === stmt.condition && body === stmt.body) listOf(stmt)
                else { isDirty = true; listOf(stmt.copy(condition = cond, body = body)) }
            }
        }
        is PhpDoWhileStmt -> {
            val body = optimizeStatementList(stmt.body, scope, collector)
            val cond = optimizeExpr(stmt.condition, scope, collector)
            listOf(stmt.copy(body = body, condition = cond))
        }
        is PhpForStmt -> {
            val init = stmt.init.map { optimizeExpr(it, scope, collector) }
            val cond = stmt.condition.map { optimizeExpr(it, scope, collector) }
            val update = stmt.update.map { optimizeExpr(it, scope, collector) }
            val lastCondVal = cond.lastOrNull()?.let { literalValue(it, scope, collector) }
            if (lastCondVal != null && !lastCondVal.isTruthy() && init.isEmpty()) {
                isDirty = true
                emptyList()
            } else {
                val body = optimizeStatementList(stmt.body, scope, collector)
                listOf(stmt.copy(init = init, condition = cond, update = update, body = body))
            }
        }
        is PhpForeachStmt -> {
            val iterable = optimizeExpr(stmt.iterable, scope, collector)
            val body = optimizeStatementList(stmt.body, scope, collector)
            listOf(stmt.copy(iterable = iterable, body = body))
        }
        is PhpSwitchStmt -> optimizeSwitchStatement(stmt, scope, collector)
        is PhpBreakStmt -> listOf(stmt.copy(level = stmt.level?.let { optimizeExpr(it, scope, collector) }))
        is PhpContinueStmt -> listOf(stmt.copy(level = stmt.level?.let { optimizeExpr(it, scope, collector) }))
        is PhpReturnStmt -> listOf(stmt.copy(expression = stmt.expression?.let { optimizeExpr(it, scope, collector) }))
        is PhpTryStmt -> {
            val tryBody = optimizeStatementList(stmt.tryStatements, scope, collector)
            val catches = stmt.catches.map { c ->
                c.copy(body = optimizeStatementList(c.body, scope, collector))
            }
            val finallyBody = stmt.finallyStatements?.let { optimizeStatementList(it, scope, collector) }
            listOf(stmt.copy(tryStatements = tryBody, catches = catches, finallyStatements = finallyBody))
        }
        is PhpThrowStmt -> listOf(stmt.copy(expression = optimizeExpr(stmt.expression, scope, collector)))
        is PhpDeclareStmt -> {
            val dirs = stmt.directives.map { it.copy(value = optimizeExpr(it.value, scope, collector)) }
            val body = stmt.body?.let { optimizeStatementList(it, scope, collector) }
            listOf(stmt.copy(directives = dirs, body = body))
        }
        is PhpExpressionStmt -> {
            val optExpr = optimizeExpr(stmt.expression, scope, collector)
            if (optExpr === stmt.expression) listOf(stmt) else { isDirty = true; listOf(stmt.copy(expression = optExpr)) }
        }
        is PhpInlineHtmlStmt,
        is PhpGlobalStmt,
        is PhpTraitUseStmt,
        is PhpGotoStmt,
        is PhpLabelStmt,
        is PhpHaltCompilerStmt -> listOf(stmt)
    }

    private fun optimizeIfStatement(
        stmt: PhpIfStmt,
        scope: Scope,
        collector: PhpDeclaredSymbolCollector
    ): List<PhpStatement> {
        val cond = optimizeExpr(stmt.condition, scope, collector)
        val condVal = literalValue(cond, scope, collector)
        if (condVal != null) {
            isDirty = true
            if (condVal.isTruthy()) {
                return optimizeStatementList(stmt.thenStatements, scope, collector)
            }
            // Primary `if` is false: examine elseif chain
            var idx = 0
            while (idx < stmt.elseIfs.size) {
                val ei = stmt.elseIfs[idx]
                val eiCond = optimizeExpr(ei.condition, scope, collector)
                val eiVal = literalValue(eiCond, scope, collector)
                if (eiVal != null) {
                    if (eiVal.isTruthy()) {
                        return optimizeStatementList(ei.statements, scope, collector)
                    }
                    idx++
                } else {
                    val thenStmts = optimizeStatementList(ei.statements, scope, collector)
                    val remainingElseIfs = stmt.elseIfs.drop(idx + 1).map { rem ->
                        rem.copy(
                            condition = optimizeExpr(rem.condition, scope, collector),
                            statements = optimizeStatementList(rem.statements, scope, collector)
                        )
                    }
                    val elseStmts = stmt.elseStatements?.let { optimizeStatementList(it, scope, collector) }
                    return listOf(
                        PhpIfStmt(
                            condition = eiCond,
                            thenStatements = thenStmts,
                            elseIfs = remainingElseIfs,
                            elseStatements = elseStmts,
                            isAlternateSyntax = stmt.isAlternateSyntax,
                            span = stmt.span
                        )
                    )
                }
            }
            return stmt.elseStatements?.let { optimizeStatementList(it, scope, collector) } ?: emptyList()
        }

        val thenStmts = optimizeStatementList(stmt.thenStatements, scope, collector)
        val newElseIfs = mutableListOf<PhpElseIfNode>()
        var trailingElse: List<PhpStatement>? = stmt.elseStatements?.let { optimizeStatementList(it, scope, collector) }
        var cutRemaining = false

        for (ei in stmt.elseIfs) {
            if (cutRemaining) break
            val eiCond = optimizeExpr(ei.condition, scope, collector)
            val eiVal = literalValue(eiCond, scope, collector)
            if (eiVal != null) {
                if (!eiVal.isTruthy()) {
                    continue
                } else {
                    // Always-true elseif becomes the final else branch!
                    trailingElse = optimizeStatementList(ei.statements, scope, collector)
                    cutRemaining = true
                }
            } else {
                newElseIfs.add(
                    ei.copy(
                        condition = eiCond,
                        statements = optimizeStatementList(ei.statements, scope, collector)
                    )
                )
            }
        }
        return listOf(
            stmt.copy(
                condition = cond,
                thenStatements = thenStmts,
                elseIfs = newElseIfs,
                elseStatements = trailingElse
            )
        )
    }

    private fun optimizeSwitchStatement(
        stmt: PhpSwitchStmt,
        scope: Scope,
        collector: PhpDeclaredSymbolCollector
    ): List<PhpStatement> {
        val subject = optimizeExpr(stmt.subject, scope, collector)
        val cases = stmt.cases.map { c ->
            c.copy(
                condition = c.condition?.let { optimizeExpr(it, scope, collector) },
                statements = optimizeStatementList(c.statements, scope, collector)
            )
        }
        val subjVal = literalValue(subject, scope, collector) ?: return listOf(stmt.copy(subject = subject, cases = cases))
        // If all case conditions are constant, prune cases before the matching one if no earlier fallthrough applies
        var allConst = true
        var matchedIdx = -1
        var defaultIdx = -1
        for ((idx, c) in cases.withIndex()) {
            val cond = c.condition
            if (cond == null) {
                if (defaultIdx < 0) defaultIdx = idx
            } else {
                val cVal = literalValue(cond, scope, collector)
                if (cVal == null) {
                    allConst = false
                    break
                }
                if (matchedIdx < 0 && subjVal.looseEquals(cVal)) {
                    matchedIdx = idx
                }
            }
        }
        if (!allConst) return listOf(stmt.copy(subject = subject, cases = cases))
        val targetIdx = if (matchedIdx >= 0) matchedIdx else defaultIdx
        if (targetIdx < 0) {
            isDirty = true
            return emptyList()
        }

        // Collect statements from targetIdx until an unconditional break/return/throw
        val keptStatements = mutableListOf<PhpStatement>()
        for (i in targetIdx until cases.size) {
            val stmts = cases[i].statements
            var hitBreak = false
            for (s in stmts) {
                if (s is PhpBreakStmt && s.level == null) {
                    hitBreak = true
                    break
                }
                keptStatements.add(s)
                if (s is PhpReturnStmt || s is PhpThrowStmt) {
                    isDirty = true
                    return keptStatements
                }
            }
            if (hitBreak) {
                isDirty = true
                return keptStatements
            }
        }
        return listOf(stmt.copy(subject = subject, cases = cases))
    }

    internal fun recordUseAliases(stmt: PhpUseStmt, scope: Scope) {
        val prefix = stmt.prefix?.removePrefix("\\")
        for (aliasNode in stmt.aliases) {
            val fullName = if (prefix != null) "$prefix\\${aliasNode.name}" else aliasNode.name.removePrefix("\\")
            val shortName = aliasNode.alias ?: fullName.substringAfterLast('\\')
            when (aliasNode.kind) {
                "function" -> scope.useFunctionAliases[shortName.lowercase()] = PhpOptimizationContext.normalizeSymbolName(fullName)
                "const" -> scope.useConstAliases[shortName] = PhpOptimizationContext.normalizeConstantName(fullName)
                else -> scope.useClassAliases[shortName.lowercase()] = fullName
            }
        }
    }

    private fun optimizeExpr(
        expr: PhpExpression,
        scope: Scope,
        collector: PhpDeclaredSymbolCollector
    ): PhpExpression = when (expr) {
        is PhpNullLit, is PhpBoolLit, is PhpIntLit, is PhpFloatLit, is PhpStringLit, is PhpVariableExpr -> expr
        is PhpMagicConstExpr -> optimizeMagicConstant(expr, scope)?.also { isDirty = true } ?: expr
        is PhpNameExpr -> {
            val constVal = lookupConstantByNameExpr(expr, scope, collector)
            if (constVal != null) {
                isDirty = true
                constVal.toAstNode(expr.span)
            } else {
                expr
            }
        }
        is PhpVariableVariableExpr -> expr.copy(nameExpression = optimizeExpr(expr.nameExpression, scope, collector))
        is PhpEncapsedStringExpr -> {
            val optParts = expr.parts.map { optimizeExpr(it, scope, collector) }
            if (expr.kind != "backtick" && optParts.all { it is PhpStringLit || it is PhpIntLit || it is PhpFloatLit || it is PhpBoolLit || it is PhpNullLit }) {
                val folded = buildString {
                    for (p in optParts) {
                        append(literalValue(p, scope, collector)?.toPhpString() ?: "")
                    }
                }
                isDirty = true
                PhpStringLit(folded, span = expr.span)
            } else {
                expr.copy(parts = optParts)
            }
        }
        is PhpArrayExpr -> {
            val optItems = expr.items.map { item ->
                item.copy(
                    key = item.key?.let { optimizeExpr(it, scope, collector) },
                    value = optimizeExpr(item.value, scope, collector)
                )
            }
            expr.copy(items = optItems)
        }
        is PhpAssignExpr -> expr.copy(
            target = optimizeExpr(expr.target, scope, collector),
            value = optimizeExpr(expr.value, scope, collector)
        )
        is PhpAssignRefExpr -> expr.copy(
            target = optimizeExpr(expr.target, scope, collector),
            value = optimizeExpr(expr.value, scope, collector)
        )
        is PhpCompoundAssignExpr -> expr.copy(
            target = optimizeExpr(expr.target, scope, collector),
            value = optimizeExpr(expr.value, scope, collector)
        )
        is PhpUnaryExpr -> optimizeUnaryExpr(expr, scope, collector)
        is PhpCastExpr -> optimizeCastExpr(expr, scope, collector)
        is PhpBinaryExpr -> optimizeBinaryExpr(expr, scope, collector)
        is PhpTernaryExpr -> optimizeTernaryExpr(expr, scope, collector)
        is PhpMatchExpr -> optimizeMatchExpr(expr, scope, collector)
        is PhpCallExpr -> optimizeCallExpr(expr, scope, collector)
        is PhpPipeExpr -> optimizePipeExpr(expr, scope, collector)
        is PhpArrayDimFetchExpr -> optimizeArrayDimFetchExpr(expr, scope, collector)
        is PhpClassConstFetchExpr -> optimizeClassConstFetch(expr, scope, collector)
        is PhpNewExpr -> expr.copy(
            classRef = expr.classRef?.let { if (it is PhpNameExpr) it else optimizeExpr(it, scope, collector) },
            arguments = expr.arguments.map { it.copy(value = optimizeExpr(it.value, scope, collector)) },
            anonymousClass = expr.anonymousClass?.let { cls ->
                val clsScope = scope.copyForBlock().copy(className = null, traitName = null, inTrait = false)
                cls.copy(members = cls.members.flatMap { optimizeStatement(it, clsScope, collector) })
            }
        )
        is PhpPropertyFetchExpr -> expr.copy(
            target = optimizeExpr(expr.target, scope, collector),
            property = if (expr.property is PhpNameExpr) expr.property else optimizeExpr(expr.property, scope, collector)
        )
        is PhpNullsafePropertyFetchExpr -> expr.copy(
            target = optimizeExpr(expr.target, scope, collector),
            property = if (expr.property is PhpNameExpr) expr.property else optimizeExpr(expr.property, scope, collector)
        )
        is PhpMethodCallExpr -> expr.copy(
            target = optimizeExpr(expr.target, scope, collector),
            method = if (expr.method is PhpNameExpr) expr.method else optimizeExpr(expr.method, scope, collector),
            arguments = expr.arguments.map { it.copy(value = optimizeExpr(it.value, scope, collector)) }
        )
        is PhpNullsafeMethodCallExpr -> expr.copy(
            target = optimizeExpr(expr.target, scope, collector),
            method = if (expr.method is PhpNameExpr) expr.method else optimizeExpr(expr.method, scope, collector),
            arguments = expr.arguments.map { it.copy(value = optimizeExpr(it.value, scope, collector)) }
        )
        is PhpStaticPropertyFetchExpr -> expr.copy(
            classRef = if (expr.classRef is PhpNameExpr) expr.classRef else optimizeExpr(expr.classRef, scope, collector),
            property = optimizeExpr(expr.property, scope, collector)
        )
        is PhpStaticCallExpr -> expr.copy(
            classRef = if (expr.classRef is PhpNameExpr) expr.classRef else optimizeExpr(expr.classRef, scope, collector),
            method = if (expr.method is PhpNameExpr) expr.method else optimizeExpr(expr.method, scope, collector),
            arguments = expr.arguments.map { it.copy(value = optimizeExpr(it.value, scope, collector)) }
        )
        is PhpClosureExpr -> {
            val cScope = scope.copyForBlock().copy(
                functionName = null,
                methodName = null,
                inFunctionScope = true
            )
            expr.copy(
                params = expr.params.map { p -> p.copy(defaultValue = p.defaultValue?.let { optimizeExpr(it, scope, collector) }) },
                body = optimizeStatementList(expr.body, cScope, collector)
            )
        }
        is PhpArrowFunctionExpr -> {
            val aScope = scope.copyForBlock().copy(
                functionName = null,
                methodName = null,
                inFunctionScope = true
            )
            expr.copy(
                params = expr.params.map { p -> p.copy(defaultValue = p.defaultValue?.let { optimizeExpr(it, scope, collector) }) },
                body = optimizeExpr(expr.body, aScope, collector)
            )
        }
        is PhpListExpr -> expr.copy(
            items = expr.items.map { item ->
                item?.copy(
                    key = item.key?.let { optimizeExpr(it, scope, collector) },
                    value = optimizeExpr(item.value, scope, collector)
                )
            }
        )
        is PhpIssetExpr -> {
            val optExprs = expr.expressions.map { optimizeExpr(it, scope, collector) }
            val vals = optExprs.map { literalValue(it, scope, collector) }
            if (optExprs.isNotEmpty() && vals.all { it != null }) {
                isDirty = true
                PhpBoolLit(vals.none { it is NullVal }, expr.span)
            } else {
                expr.copy(expressions = optExprs)
            }
        }
        is PhpEmptyExpr -> {
            val inner = optimizeExpr(expr.expression, scope, collector)
            val v = literalValue(inner, scope, collector)
            if (v != null) {
                isDirty = true
                PhpBoolLit(!v.isTruthy(), expr.span)
            } else if (inner === expr.expression) {
                expr
            } else {
                expr.copy(expression = inner)
            }
        }
        is PhpIncludeExpr -> expr.copy(expression = optimizeExpr(expr.expression, scope, collector))
        is PhpEvalExpr -> expr.copy(expression = optimizeExpr(expr.expression, scope, collector))
        is PhpExitExpr -> expr.copy(expression = expr.expression?.let { optimizeExpr(it, scope, collector) })
        is PhpPrintExpr -> expr.copy(expression = optimizeExpr(expr.expression, scope, collector))
        is PhpCloneExpr -> expr.copy(expression = optimizeExpr(expr.expression, scope, collector))
        is PhpInstanceofExpr -> expr.copy(
            left = optimizeExpr(expr.left, scope, collector),
            classRef = expr.classRef
        )
        is PhpSilenceExpr -> expr.copy(expression = optimizeExpr(expr.expression, scope, collector))
        is PhpYieldExpr -> expr.copy(
            key = expr.key?.let { optimizeExpr(it, scope, collector) },
            value = expr.value?.let { optimizeExpr(it, scope, collector) }
        )
        is PhpYieldFromExpr -> expr.copy(expression = optimizeExpr(expr.expression, scope, collector))
        is PhpThrowExpr -> expr.copy(expression = optimizeExpr(expr.expression, scope, collector))
    }

    private fun optimizeMagicConstant(expr: PhpMagicConstExpr, scope: Scope): PhpExpression? {
        return when (expr.name.uppercase()) {
            "__FILE__" -> if (scope.filePath != "<unknown>") PhpStringLit(scope.filePath, span = expr.span) else null
            "__DIR__" -> if (scope.filePath != "<unknown>") PhpStringLit(PhpBuiltinOptFuns.phpDirname(scope.filePath), span = expr.span) else null
            "__LINE__" -> if (expr.span.startLine > 0) PhpIntLit(expr.span.startLine.toLong(), expr.span.startLine.toString(), expr.span) else null
            "__NAMESPACE__" -> PhpStringLit(scope.namespace, span = expr.span)
            "__TRAIT__" -> if (scope.inTrait) PhpStringLit(scope.traitName ?: "", span = expr.span) else PhpStringLit("", span = expr.span)
            "__CLASS__" -> if (!scope.inTrait && scope.className != null) PhpStringLit(scope.className, span = expr.span) else null
            "__FUNCTION__" -> scope.functionName?.let { PhpStringLit(it, span = expr.span) }
            "__METHOD__" -> scope.methodName?.let { PhpStringLit(it, span = expr.span) }
            else -> null
        }
    }

    private fun optimizeClassConstFetch(
        expr: PhpClassConstFetchExpr,
        scope: Scope,
        collector: PhpDeclaredSymbolCollector
    ): PhpExpression {
        val cName = (expr.constant as? PhpNameExpr)?.name
        val classRefName = expr.classRef as? PhpNameExpr
        if (cName != null && classRefName != null) {
            val rawRef = classRefName.name
            val resolved: String? = when (rawRef.lowercase()) {
                "self" -> if (!scope.inTrait) scope.className else null
                "static", "parent" -> null
                else -> resolveClassFqn(
                    rawRef,
                    classRefName.isFullyQualified,
                    classRefName.isRelativeNamespace,
                    scope
                )
            }
            if (resolved != null) {
                if (cName.equals("class", ignoreCase = true)) {
                    isDirty = true
                    return PhpStringLit(resolved, span = expr.span)
                }
                val classKey = PhpOptimizationContext.normalizeSymbolName(resolved)
                val envBinding = staticEnv?.classConstants?.get(classKey)?.get(cName)
                if (envBinding is PhpStaticEnv.ConstBinding.Known) {
                    isDirty = true
                    return envBinding.value.toAstNode(expr.span)
                }
                if (staticEnv == null) {
                    val localVal = collector.classConstants[classKey]?.get(cName)
                    if (localVal != null) {
                        isDirty = true
                        return localVal.toAstNode(expr.span)
                    }
                }
            }
        }
        return expr
    }

    private fun resolveClassFqn(
        rawName: String,
        isFq: Boolean,
        isRel: Boolean,
        scope: Scope
    ): String {
        val clean = rawName.removePrefix("\\")
        if (isFq) return clean
        if (isRel) return qualifyOriginal(scope.namespace, clean)
        if (clean.contains('\\')) {
            val first = clean.substringBefore('\\').lowercase()
            val alias = scope.useClassAliases[first]
            return if (alias != null) {
                alias + "\\" + clean.substringAfter('\\')
            } else {
                qualifyOriginal(scope.namespace, clean)
            }
        }
        val alias = scope.useClassAliases[clean.lowercase()]
        if (alias != null) return alias
        return qualifyOriginal(scope.namespace, clean)
    }

    private fun qualifyOriginal(namespace: String, name: String): String {
        val cleanNs = namespace.trim('\\')
        val cleanName = name.trimStart('\\')
        return if (cleanNs.isEmpty()) cleanName else "$cleanNs\\$cleanName"
    }

    private fun optimizeUnaryExpr(
        expr: PhpUnaryExpr,
        scope: Scope,
        collector: PhpDeclaredSymbolCollector
    ): PhpExpression {
        val operand = optimizeExpr(expr.operand, scope, collector)
        if (!expr.isPrefix) return expr.copy(operand = operand)
        val v = literalValue(operand, scope, collector) ?: return expr.copy(operand = operand)
        val folded: PhpCompileTimeValue? = when (expr.operator) {
            "!" -> BoolVal(!v.isTruthy())
            "+" -> when (v) {
                is IntVal, is FloatVal -> v
                is BoolVal, NullVal -> IntVal(v.toPhpInt())
                is StrVal -> {
                    val d = PhpCompileTimeValue.parseNumericString(v.value)
                    if (d != null && !v.value.contains('.') && !v.value.contains('e', true)) {
                        v.value.trim().toLongOrNull()?.let { IntVal(it) } ?: FloatVal(d)
                    } else if (d != null) {
                        FloatVal(d)
                    } else {
                        null
                    }
                }
                is ArrayVal -> null
            }
            "-" -> when (v) {
                is IntVal -> if (v.value == Long.MIN_VALUE) FloatVal(-(v.value.toDouble())) else IntVal(-v.value)
                is FloatVal -> FloatVal(-v.value)
                is BoolVal, NullVal -> IntVal(-v.toPhpInt())
                is StrVal -> {
                    val d = PhpCompileTimeValue.parseNumericString(v.value)
                    if (d != null && !v.value.contains('.') && !v.value.contains('e', true)) {
                        val l = v.value.trim().toLongOrNull()
                        if (l != null) {
                            if (l == Long.MIN_VALUE) FloatVal(-(l.toDouble())) else IntVal(-l)
                        } else {
                            FloatVal(-d)
                        }
                    } else if (d != null) {
                        FloatVal(-d)
                    } else {
                        null
                    }
                }
                is ArrayVal -> null
            }
            "~" -> when (v) {
                is IntVal -> IntVal(v.value.inv())
                is FloatVal -> IntVal(v.value.toLong().inv())
                is StrVal -> StrVal(v.value.map { ((it.code xor 0xFF) and 0xFF).toChar() }.joinToString(""))
                else -> null
            }
            else -> null
        }
        return if (folded != null) {
            isDirty = true
            folded.toAstNode(expr.span)
        } else if (operand === expr.operand) {
            expr
        } else {
            expr.copy(operand = operand)
        }
    }

    private fun optimizeCastExpr(
        expr: PhpCastExpr,
        scope: Scope,
        collector: PhpDeclaredSymbolCollector
    ): PhpExpression {
        val inner = optimizeExpr(expr.expression, scope, collector)
        val v = literalValue(inner, scope, collector) ?: return expr.copy(expression = inner)
        val folded: PhpCompileTimeValue? = when (expr.targetType) {
            "int" -> IntVal(v.toPhpInt())
            "bool" -> BoolVal(v.isTruthy())
            "float" -> FloatVal(v.toPhpFloat())
            "string" -> StrVal(v.toPhpString())
            "unset" -> NullVal
            "array" -> when (v) {
                is ArrayVal -> v
                NullVal -> ArrayVal(emptyMap())
                else -> ArrayVal(mapOf(IntKey(0L) to v))
            }
            else -> null
        }
        return if (folded != null) {
            isDirty = true
            folded.toAstNode(expr.span)
        } else if (inner === expr.expression) {
            expr
        } else {
            expr.copy(expression = inner)
        }
    }

    private fun optimizeBinaryExpr(
        expr: PhpBinaryExpr,
        scope: Scope,
        collector: PhpDeclaredSymbolCollector
    ): PhpExpression {
        val left = optimizeExpr(expr.left, scope, collector)
        val right = optimizeExpr(expr.right, scope, collector)
        val op = expr.operator

        val lv = literalValue(left, scope, collector)

        // Short-circuit logical operators
        if (op == "&&" || op == "and") {
            if (lv != null) {
                if (!lv.isTruthy()) {
                    isDirty = true
                    return PhpBoolLit(false, expr.span)
                }
                val rv = literalValue(right, scope, collector)
                if (rv != null) {
                    isDirty = true
                    return PhpBoolLit(rv.isTruthy(), expr.span)
                }
            }
            return if (left === expr.left && right === expr.right) expr else expr.copy(left = left, right = right)
        }
        if (op == "||" || op == "or") {
            if (lv != null) {
                if (lv.isTruthy()) {
                    isDirty = true
                    return PhpBoolLit(true, expr.span)
                }
                val rv = literalValue(right, scope, collector)
                if (rv != null) {
                    isDirty = true
                    return PhpBoolLit(rv.isTruthy(), expr.span)
                }
            }
            return if (left === expr.left && right === expr.right) expr else expr.copy(left = left, right = right)
        }
        if (op == "??") {
            if (lv != null) {
                isDirty = true
                return if (lv is NullVal) right else left
            }
            return if (left === expr.left && right === expr.right) expr else expr.copy(left = left, right = right)
        }

        // Partial concatenation association folding: ($x . "a") . "b" -> $x . "ab"
        if (op == "." && left is PhpBinaryExpr && left.operator == ".") {
            val lrVal = literalValue(left.right, scope, collector)
            val rVal = literalValue(right, scope, collector)
            if (lrVal != null && rVal != null) {
                isDirty = true
                return PhpBinaryExpr(
                    left = left.left,
                    operator = ".",
                    right = PhpStringLit(lrVal.toPhpString() + rVal.toPhpString(), span = left.right.span.merge(right.span)),
                    span = expr.span
                )
            }
        }

        val rv = literalValue(right, scope, collector)
        if (lv == null || rv == null) {
            return if (left === expr.left && right === expr.right) expr else expr.copy(left = left, right = right)
        }

        val folded: PhpCompileTimeValue? = when (op) {
            "." -> StrVal(lv.toPhpString() + rv.toPhpString())
            "xor" -> BoolVal(lv.isTruthy() != rv.isTruthy())
            "===" -> BoolVal(lv.strictEquals(rv))
            "!==" -> BoolVal(!lv.strictEquals(rv))
            "==" -> BoolVal(lv.looseEquals(rv))
            "!=", "<>" -> BoolVal(!lv.looseEquals(rv))
            "<" -> lv.phpCompare(rv)?.let { BoolVal(it < 0) }
            "<=" -> lv.phpCompare(rv)?.let { BoolVal(it <= 0) }
            ">" -> lv.phpCompare(rv)?.let { BoolVal(it > 0) }
            ">=" -> lv.phpCompare(rv)?.let { BoolVal(it >= 0) }
            "<=>" -> lv.phpCompare(rv)?.let { IntVal(it.toLong()) }
            "+" -> evalNumericBinary(lv, rv, ArithOp.ADD, allowArrayAdd = true)
            "-" -> evalNumericBinary(lv, rv, ArithOp.SUB)
            "*" -> evalNumericBinary(lv, rv, ArithOp.MUL)
            "/" -> evalDivide(lv, rv)
            "%" -> {
                val b = rv.toPhpInt()
                if (b == 0L) null else IntVal(lv.toPhpInt() % b)
            }
            "**" -> evalPower(lv, rv)
            "&" -> IntVal(lv.toPhpInt() and rv.toPhpInt())
            "|" -> IntVal(lv.toPhpInt() or rv.toPhpInt())
            "^" -> IntVal(lv.toPhpInt() xor rv.toPhpInt())
            "<<" -> {
                val shift = rv.toPhpInt()
                if (shift < 0) null else IntVal(lv.toPhpInt() shl (shift.toInt() and 63))
            }
            ">>" -> {
                val shift = rv.toPhpInt()
                if (shift < 0) null else IntVal(lv.toPhpInt() shr (shift.toInt() and 63))
            }
            else -> null
        }
        return if (folded != null) {
            isDirty = true
            folded.toAstNode(expr.span)
        } else if (left === expr.left && right === expr.right) {
            expr
        } else {
            expr.copy(left = left, right = right)
        }
    }

    private fun evalNumericBinary(
        lv: PhpCompileTimeValue,
        rv: PhpCompileTimeValue,
        op: ArithOp,
        allowArrayAdd: Boolean = false
    ): PhpCompileTimeValue? {
        if (allowArrayAdd && lv is ArrayVal && rv is ArrayVal) {
            val merged = LinkedHashMap(lv.entries)
            for ((k, v) in rv.entries) {
                if (!merged.containsKey(k)) merged[k] = v
            }
            return ArrayVal(merged)
        }
        if (lv is ArrayVal || rv is ArrayVal) return null
        val li = asIntIfExact(lv)
        val ri = asIntIfExact(rv)
        if (li != null && ri != null) {
            return when (op) {
                ArithOp.ADD -> {
                    val r = li + ri
                    if (((li xor r) and (ri xor r)) < 0L) {
                        FloatVal(li.toDouble() + ri.toDouble())
                    } else {
                        IntVal(r)
                    }
                }
                ArithOp.SUB -> {
                    val r = li - ri
                    if (((li xor ri) and (li xor r)) < 0L) {
                        FloatVal(li.toDouble() - ri.toDouble())
                    } else {
                        IntVal(r)
                    }
                }
                ArithOp.MUL -> {
                    if (li == 0L || ri == 0L) return IntVal(0L)
                    val r = li * ri
                    if ((li == Long.MIN_VALUE && ri == -1L) || (ri == Long.MIN_VALUE && li == -1L) || r / li != ri) {
                        FloatVal(li.toDouble() * ri.toDouble())
                    } else {
                        IntVal(r)
                    }
                }
            }
        }
        val ld = lv.toPhpFloat()
        val rd = rv.toPhpFloat()
        return FloatVal(
            when (op) {
                ArithOp.ADD -> ld + rd
                ArithOp.SUB -> ld - rd
                ArithOp.MUL -> ld * rd
            }
        )
    }

    private fun evalDivide(lv: PhpCompileTimeValue, rv: PhpCompileTimeValue): PhpCompileTimeValue? {
        if (lv is ArrayVal || rv is ArrayVal) return null
        val dRight = rv.toPhpFloat()
        if (dRight == 0.0) return null
        val li = asIntIfExact(lv)
        val ri = asIntIfExact(rv)
        if (li != null && ri != null && ri != 0L && !(li == Long.MIN_VALUE && ri == -1L) && li % ri == 0L) {
            return IntVal(li / ri)
        }
        return FloatVal(lv.toPhpFloat() / dRight)
    }

    private fun evalPower(lv: PhpCompileTimeValue, rv: PhpCompileTimeValue): PhpCompileTimeValue? {
        if (lv is ArrayVal || rv is ArrayVal) return null
        val d = lv.toPhpFloat().pow(rv.toPhpFloat())
        val li = asIntIfExact(lv)
        val ri = asIntIfExact(rv)
        if (li != null && ri != null && ri >= 0L && d >= Long.MIN_VALUE.toDouble() && d <= Long.MAX_VALUE.toDouble() && d == d.toLong().toDouble()) {
            return IntVal(d.toLong())
        }
        return FloatVal(d)
    }

    private fun asIntIfExact(v: PhpCompileTimeValue): Long? = when (v) {
        is IntVal -> v.value
        is BoolVal, NullVal -> v.toPhpInt()
        is StrVal -> {
            val trimmed = v.value.trim()
            if (PhpCompileTimeValue.parseNumericString(trimmed) != null && !trimmed.contains('.') && !trimmed.contains('e', true)) {
                trimmed.toLongOrNull()
            } else {
                null
            }
        }
        is FloatVal, is ArrayVal -> null
    }

    private fun optimizeTernaryExpr(
        expr: PhpTernaryExpr,
        scope: Scope,
        collector: PhpDeclaredSymbolCollector
    ): PhpExpression {
        val cond = optimizeExpr(expr.condition, scope, collector)
        val thenExpr = expr.thenExpr?.let { optimizeExpr(it, scope, collector) }
        val elseExpr = optimizeExpr(expr.elseExpr, scope, collector)
        val condVal = literalValue(cond, scope, collector) ?: return if (cond === expr.condition && thenExpr === expr.thenExpr && elseExpr === expr.elseExpr) expr else expr.copy(condition = cond, thenExpr = thenExpr, elseExpr = elseExpr)
        isDirty = true
        return if (condVal.isTruthy()) {
            thenExpr ?: cond
        } else {
            elseExpr
        }
    }

    private fun optimizeMatchExpr(
        expr: PhpMatchExpr,
        scope: Scope,
        collector: PhpDeclaredSymbolCollector
    ): PhpExpression {
        val subj = optimizeExpr(expr.subject, scope, collector)
        val arms = expr.arms.map { arm ->
            arm.copy(
                conditions = arm.conditions?.map { optimizeExpr(it, scope, collector) },
                body = optimizeExpr(arm.body, scope, collector)
            )
        }
        val subjVal = literalValue(subj, scope, collector) ?: return expr.copy(subject = subj, arms = arms)

        for (arm in arms) {
            val conds = arm.conditions
            if (conds == null) {
                isDirty = true
                return arm.body
            }
            for (c in conds) {
                val cVal = literalValue(c, scope, collector) ?: return expr.copy(subject = subj, arms = arms)
                if (subjVal.strictEquals(cVal)) {
                    isDirty = true
                    return arm.body
                }
            }
        }
        return expr.copy(subject = subj, arms = arms)
    }

    private fun optimizeCallExpr(
        call: PhpCallExpr,
        scope: Scope,
        collector: PhpDeclaredSymbolCollector
    ): PhpExpression {
        val optCallee = if (call.callee is PhpNameExpr) call.callee else optimizeExpr(call.callee, scope, collector)
        val optArgs = call.arguments.map { it.copy(value = optimizeExpr(it.value, scope, collector)) }
        if (call.isFirstClassCallable) {
            return call.copy(callee = optCallee, arguments = optArgs)
        }
        val nameExpr = optCallee as? PhpNameExpr ?: return call.copy(callee = optCallee, arguments = optArgs)
        val candidates = collector.resolveCandidateFunctionNames(
            rawName = nameExpr.name,
            isFullyQualified = nameExpr.isFullyQualified,
            isRelativeNamespace = nameExpr.isRelativeNamespace,
            currentNamespace = scope.namespace,
            useFunctionAliases = scope.useFunctionAliases
        )
        val optFun = candidates.firstNotNullOfOrNull { config.optFuns[it] }
            ?: return call.copy(callee = optCallee, arguments = optArgs)

        val argValues = ArrayList<PhpCompileTimeValue>(optArgs.size)
        for (arg in optArgs) {
            if (arg.unpack || arg.byRef || arg.name != null) {
                return call.copy(callee = optCallee, arguments = optArgs)
            }
            val v = literalValue(arg.value, scope, collector)
                ?: return call.copy(callee = optCallee, arguments = optArgs)
            argValues.add(v)
        }

        val ctx = PhpOptimizationContext(
            config = config,
            staticEnv = staticEnv,
            currentFile = scope.filePath,
            currentNamespace = scope.namespace,
            inFunctionScope = scope.inFunctionScope
        )
        return when (val result = optFun.optimize(ctx, argValues)) {
            is PhpOptResult.Value -> {
                isDirty = true
                result.value.toAstNode(call.span)
            }
            PhpOptResult.Leave -> call.copy(callee = optCallee, arguments = optArgs)
        }
    }

    private fun optimizePipeExpr(
        pipe: PhpPipeExpr,
        scope: Scope,
        collector: PhpDeclaredSymbolCollector
    ): PhpExpression {
        val left = optimizeExpr(pipe.left, scope, collector)
        val right = optimizeExpr(pipe.right, scope, collector)
        val lv = literalValue(left, scope, collector) ?: return pipe.copy(left = left, right = right)
        val nameExpr = (right as? PhpCallExpr)?.takeIf { it.isFirstClassCallable }?.callee as? PhpNameExpr
        if (nameExpr != null) {
            val candidates = collector.resolveCandidateFunctionNames(
                rawName = nameExpr.name,
                isFullyQualified = nameExpr.isFullyQualified,
                isRelativeNamespace = nameExpr.isRelativeNamespace,
                currentNamespace = scope.namespace,
                useFunctionAliases = scope.useFunctionAliases
            )
            val optFun = candidates.firstNotNullOfOrNull { config.optFuns[it] }
            if (optFun != null) {
                val ctx = PhpOptimizationContext(
                    config = config,
                    staticEnv = staticEnv,
                    currentFile = scope.filePath,
                    currentNamespace = scope.namespace,
                    inFunctionScope = scope.inFunctionScope
                )
                when (val result = optFun.optimize(ctx, listOf(lv))) {
                    is PhpOptResult.Value -> {
                        isDirty = true
                        return result.value.toAstNode(pipe.span)
                    }
                    PhpOptResult.Leave -> Unit
                }
            }
        }
        return pipe.copy(left = left, right = right)
    }

    private fun optimizeArrayDimFetchExpr(
        expr: PhpArrayDimFetchExpr,
        scope: Scope,
        collector: PhpDeclaredSymbolCollector
    ): PhpExpression {
        val target = optimizeExpr(expr.target, scope, collector)
        val index = expr.index?.let { optimizeExpr(it, scope, collector) }
        if (index == null) return expr.copy(target = target, index = null)

        val targetVal = literalValue(target, scope, collector)
        val indexVal = literalValue(index, scope, collector)
        if (targetVal != null && indexVal != null) {
            when (targetVal) {
                is ArrayVal -> {
                    val key = PhpCompileTimeValue.normalizeArrayKey(indexVal)
                    if (key != null && targetVal.entries.containsKey(key)) {
                        isDirty = true
                        return targetVal.entries.getValue(key).toAstNode(expr.span)
                    }
                }
                is StrVal -> {
                    if (indexVal is IntVal || (indexVal is StrVal && PhpCompileTimeValue.parseNumericString(indexVal.value) != null)) {
                        val idx = indexVal.toPhpInt().toInt()
                        val norm = if (idx < 0) targetVal.value.length + idx else idx
                        if (norm in targetVal.value.indices) {
                            isDirty = true
                            return PhpStringLit(targetVal.value[norm].toString(), span = expr.span)
                        }
                    }
                }
                else -> Unit
            }
        }
        return expr.copy(target = target, index = index)
    }

    private fun literalValue(
        expr: PhpExpression,
        scope: Scope,
        collector: PhpDeclaredSymbolCollector
    ): PhpCompileTimeValue? = when (expr) {
        is PhpNullLit -> NullVal
        is PhpBoolLit -> BoolVal(expr.value)
        is PhpIntLit -> IntVal(expr.value)
        is PhpFloatLit -> FloatVal(expr.value)
        is PhpStringLit -> StrVal(expr.value)
        is PhpNameExpr -> lookupConstantByNameExpr(expr, scope, collector)
        is PhpArrayExpr -> {
            val raw = mutableListOf<Pair<PhpCompileTimeValue?, PhpCompileTimeValue>>()
            var ok = true
            for (item in expr.items) {
                if (item.byRef) {
                    ok = false
                    break
                }
                if (item.unpack) {
                    val spread = literalValue(item.value, scope, collector) as? ArrayVal
                    if (spread == null) {
                        ok = false
                        break
                    }
                    for ((k, v) in spread.entries) {
                        when (k) {
                            is IntKey -> raw.add(null to v)
                            is StrKey -> raw.add(StrVal(k.value) to v)
                        }
                    }
                } else {
                    val v = literalValue(item.value, scope, collector)
                    if (v == null) {
                        ok = false
                        break
                    }
                    val itemKey = item.key
                    val k = if (itemKey == null) null else literalValue(itemKey, scope, collector)
                    if (itemKey != null && k == null) {
                        ok = false
                        break
                    }
                    raw.add(k to v)
                }
            }
            if (ok) PhpCompileTimeValue.fromRawItems(raw) else null
        }
        else -> null
    }

    private fun lookupConstantByNameExpr(
        expr: PhpNameExpr,
        scope: Scope,
        collector: PhpDeclaredSymbolCollector
    ): PhpCompileTimeValue? {
        val raw = expr.name.removePrefix("\\")
        if (!expr.isFullyQualified && !expr.isRelativeNamespace && !raw.contains('\\')) {
            when (raw.lowercase()) {
                "true" -> return BoolVal(true)
                "false" -> return BoolVal(false)
                "null" -> return NullVal
            }
        }

        val candidates: List<String> = when {
            expr.isFullyQualified -> listOf(PhpOptimizationContext.normalizeConstantName(raw))
            expr.isRelativeNamespace -> listOf(PhpDeclaredSymbolCollector.qualifyExact(scope.namespace, raw))
            raw.contains('\\') -> {
                val first = raw.substringBefore('\\')
                val aliased = scope.useConstAliases[first]
                if (aliased != null) {
                    listOf(PhpOptimizationContext.normalizeConstantName(aliased + "\\" + raw.substringAfter('\\')))
                } else {
                    listOf(PhpDeclaredSymbolCollector.qualifyExact(scope.namespace, raw))
                }
            }
            else -> {
                val aliased = scope.useConstAliases[raw]
                if (aliased != null) {
                    listOf(aliased)
                } else if (scope.namespace.isEmpty()) {
                    listOf(raw)
                } else {
                    listOf(PhpDeclaredSymbolCollector.qualifyExact(scope.namespace, raw), raw)
                }
            }
        }

        for (candidate in candidates) {
            if (staticEnv != null) {
                when (val b = staticEnv.constants[candidate]) {
                    is PhpStaticEnv.ConstBinding.Known -> return b.value
                    PhpStaticEnv.ConstBinding.DynamicUnknown -> return null
                    null -> if (collector.declaredConstants.contains(candidate)) return null
                }
            } else if (collector.declaredConstants.contains(candidate)) {
                return null
            }
            config.constants[candidate]?.let { return it }
        }
        return null
    }

    companion object {
        private val EMPTY_COLLECTOR = PhpDeclaredSymbolCollector(emptySet(), emptySet(), emptySet())
    }
}

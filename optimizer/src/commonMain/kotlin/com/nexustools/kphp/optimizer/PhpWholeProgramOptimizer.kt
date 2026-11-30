package com.nexustools.kphp.optimizer

import com.nexustools.kphp.optimizer.PhpCompileTimeValue.StrVal
import com.nexustools.kphp.parser.PhpParser
import com.nexustools.kphp.parser.ast.*

/**
 * Stage 2 entry-file whole-program static-import optimizer.
 * Drives analysis from [entryFilePath], evaluates branch conditions BEFORE loading/parsing
 * branch targets, propagates `define()`/`const` with sound dynamic-branch joins, elides
 * duplicate `*_once` includes, enforces [StaticImportPolicy], runs fixed-point closed-world
 * optimization, strips dead `define()`s, and tree-shakes unreachable declarations.
 */
class PhpWholeProgramOptimizer(
    private val options: PhpWholeProgramOptions = PhpWholeProgramOptions()
) {
    fun optimize(entryFilePath: String, fileLoader: PhpFileLoader): PhpLinkedProgram {
        val state = OptimizerState(fileLoader, options)
        val canonicalEntry = PhpFileLoader.canonicalizePath(entryFilePath)
        val env = PhpStaticEnv(isSequentialTopLevel = true)
        for ((k, v) in options.engineConfig.constants) {
            env.constants[PhpOptimizationContext.normalizeConstantName(k)] = PhpStaticEnv.ConstBinding.Known(v)
        }

        val entryProgram = state.loadAndParse(canonicalEntry)
            ?: throw UnresolvableDynamicImportException(
                includePathExpression = canonicalEntry,
                containingFile = canonicalEntry,
                span = com.nexustools.kphp.parser.PhpSourceSpan(canonicalEntry),
                message = "Entry file not found: $canonicalEntry"
            )

        env.activeIncludeStack.add(canonicalEntry)
        var linkedStatements = processStatements(
            statements = entryProgram.statements,
            currentFile = canonicalEntry,
            currentNamespace = "",
            env = env,
            state = state
        )
        env.activeIncludeStack.removeAt(env.activeIncludeStack.lastIndex)

        // Stage 2 Fixed-Point Pass: now all reachable top-level symbols and constants are known.
        env.isSequentialTopLevel = false
        var helperUnits = state.helperUnits.toList()
        var iterations = 0
        val maxIter = options.maxFixedPointIterations.coerceAtLeast(1)

        for (iter in 1..maxIter) {
            iterations = iter
            val fpOptimizer = PhpIntraFileOptimizer(options.engineConfig, env)
            val collector = PhpDeclaredSymbolCollector.collect(
                PhpProgram(linkedStatements, canonicalEntry)
            )
            val nextStatements = fpOptimizer.optimizeStatements(
                statements = linkedStatements,
                filePath = canonicalEntry,
                collector = collector,
                initialNamespace = "",
                inFunctionScope = false
            )
            val nextHelpers = helperUnits.map { unit ->
                val uCollector = PhpDeclaredSymbolCollector.collect(
                    PhpProgram(unit.statements, unit.sourcePath)
                )
                unit.copy(
                    statements = fpOptimizer.optimizeStatements(
                        statements = unit.statements,
                        filePath = unit.sourcePath,
                        collector = uCollector,
                        initialNamespace = "",
                        inFunctionScope = false
                    )
                )
            }
            val changed = nextStatements != linkedStatements || nextHelpers != helperUnits
            linkedStatements = nextStatements
            helperUnits = nextHelpers
            if (!changed) break
        }

        val sortedAstPasses = options.engineConfig.astPasses
            .sortedWith(compareBy<PhpAstOptimizationPass>({ it.priority }, { it.id }))
        if (sortedAstPasses.isNotEmpty()) {
            val astCtx = PhpOptimizationContext(
                config = options.engineConfig,
                staticEnv = env,
                currentFile = canonicalEntry
            )
            var linkedProg = PhpProgram(linkedStatements, canonicalEntry)
            for (pass in sortedAstPasses) {
                linkedProg = pass.optimize(linkedProg, astCtx)
            }
            linkedStatements = linkedProg.statements
            helperUnits = helperUnits.map { unit ->
                val uCtx = astCtx.copy(currentFile = unit.sourcePath)
                var uProg = PhpProgram(unit.statements, unit.sourcePath)
                for (pass in sortedAstPasses) {
                    uProg = pass.optimize(uProg, uCtx)
                }
                unit.copy(statements = uProg.statements)
            }
            val postPassOptimizer = PhpIntraFileOptimizer(options.engineConfig, env)
            val collector = PhpDeclaredSymbolCollector.collect(PhpProgram(linkedStatements, canonicalEntry))
            linkedStatements = postPassOptimizer.optimizeStatements(
                statements = linkedStatements,
                filePath = canonicalEntry,
                collector = collector,
                initialNamespace = "",
                inFunctionScope = false
            )
        }

        val strippedDefines = mutableListOf<String>()
        if (options.stripDeadDefines && !env.hasDynamicBoundary) {
            val remainingConstRefs = collectRemainingConstantReferences(linkedStatements, helperUnits)
            linkedStatements = stripUnusedDefines(linkedStatements, env, remainingConstRefs, strippedDefines)
            helperUnits = helperUnits.map { u ->
                u.copy(statements = stripUnusedDefines(u.statements, env, remainingConstRefs, strippedDefines))
            }
        }

        val treeShakenSymbols = mutableListOf<String>()
        if (options.treeShakeDeadSymbols && !env.hasDynamicBoundary) {
            val shaken = treeShakeProgram(linkedStatements, helperUnits, treeShakenSymbols)
            linkedStatements = shaken.first
            helperUnits = shaken.second
        }

        val foldedConstants = LinkedHashMap<String, PhpCompileTimeValue>()
        val configNormKeys = options.engineConfig.constants.keys.mapTo(HashSet()) {
            PhpOptimizationContext.normalizeConstantName(it)
        }
        for ((k, binding) in env.constants) {
            if (binding is PhpStaticEnv.ConstBinding.Known && !configNormKeys.contains(k)) {
                foldedConstants[k] = binding.value
            }
        }

        val report = PhpOptimizationReport(
            entryFilePath = canonicalEntry,
            loadedFiles = state.loadedFiles.toList(),
            prunedFiles = state.prunedFiles.distinct(),
            elidedOnceIncludes = state.elidedOnceIncludes.toList(),
            dynamicBoundaries = state.dynamicBoundaries.toList(),
            foldedConstants = foldedConstants,
            strippedDefines = strippedDefines,
            treeShakenSymbols = treeShakenSymbols,
            fixedPointIterations = iterations,
            isClosedWorld = !env.hasDynamicBoundary
        )

        return PhpLinkedProgram(
            entryFilePath = canonicalEntry,
            statements = linkedStatements,
            helperUnits = helperUnits,
            report = report
        )
    }

    private class OptimizerState(
        val fileLoader: PhpFileLoader,
        private val options: PhpWholeProgramOptions
    ) {
        val loadedFiles = LinkedHashSet<String>()
        val parsedCache = HashMap<String, PhpProgram>()
        val prunedFiles = mutableListOf<String>()
        val elidedOnceIncludes = mutableListOf<String>()
        val dynamicBoundaries = mutableListOf<String>()
        val helperUnits = mutableListOf<PhpLinkedHelperUnit>()
        var helperCounter = 0

        fun loadAndParse(canonicalPath: String): PhpProgram? {
            parsedCache[canonicalPath]?.let { return it }
            options.cachedProgramProvider?.invoke(canonicalPath)?.let { cached ->
                loadedFiles.add(canonicalPath)
                parsedCache[canonicalPath] = cached
                return cached
            }
            val text = fileLoader.load(canonicalPath)
            if (text == null) {
                options.onMissingProbe?.invoke(canonicalPath)
                return null
            }
            loadedFiles.add(canonicalPath)
            val parsed = PhpParser(text, canonicalPath).parse()
            options.onProgramParsed?.invoke(canonicalPath, text, parsed)
            parsedCache[canonicalPath] = parsed
            return parsed
        }
    }

    private fun processStatements(
        statements: List<PhpStatement>,
        currentFile: String,
        currentNamespace: String,
        env: PhpStaticEnv,
        state: OptimizerState
    ): List<PhpStatement> {
        val out = mutableListOf<PhpStatement>()
        var terminated = false

        for (stmt in statements) {
            if (terminated && !isHoistedOrLabel(stmt)) {
                collectPrunedIncludes(listOf(stmt), currentFile, currentNamespace, env, state)
                continue
            }
            val processed = processStatement(stmt, currentFile, currentNamespace, env, state)
            for (p in processed) {
                out.add(p)
                if (p is PhpReturnStmt || p is PhpThrowStmt || p is PhpBreakStmt || p is PhpContinueStmt) {
                    terminated = true
                }
            }
        }
        return out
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

    private fun processStatement(
        stmt: PhpStatement,
        currentFile: String,
        currentNamespace: String,
        env: PhpStaticEnv,
        state: OptimizerState
    ): List<PhpStatement> {
        val intra = PhpIntraFileOptimizer(options.engineConfig, env)
        val collector = EMPTY_COLLECTOR

        return when (stmt) {
            is PhpNamespaceStmt -> {
                val nextNs = stmt.name?.removePrefix("\\") ?: ""
                val inner = processStatements(stmt.statements, currentFile, nextNs, env, state)
                listOf(stmt.copy(statements = inner))
            }
            is PhpBlockStmt -> {
                val inner = processStatements(stmt.statements, currentFile, currentNamespace, env, state)
                listOf(stmt.copy(statements = inner))
            }
            is PhpFunctionDecl -> {
                val fqn = PhpDeclaredSymbolCollector.qualifyLower(currentNamespace, stmt.name)
                env.definitelyDeclaredFunctions.add(fqn)
                env.maybeDeclaredFunctions.add(fqn)
                val optFn = intra.optimizeStatements(listOf(stmt), currentFile, collector, currentNamespace, inFunctionScope = true)
                optFn
            }
            is PhpClassDecl -> {
                stmt.name?.let {
                    val fqn = PhpDeclaredSymbolCollector.qualifyLower(currentNamespace, it)
                    env.definitelyDeclaredClasses.add(fqn)
                    env.maybeDeclaredClasses.add(fqn)
                    recordClassConstantsInEnv(fqn, stmt.members, currentFile, currentNamespace, env, state)
                }
                intra.optimizeStatements(listOf(stmt), currentFile, collector, currentNamespace, inFunctionScope = false)
            }
            is PhpInterfaceDecl -> {
                val fqn = PhpDeclaredSymbolCollector.qualifyLower(currentNamespace, stmt.name)
                env.definitelyDeclaredInterfaces.add(fqn)
                env.maybeDeclaredInterfaces.add(fqn)
                recordClassConstantsInEnv(fqn, stmt.members, currentFile, currentNamespace, env, state)
                intra.optimizeStatements(listOf(stmt), currentFile, collector, currentNamespace, inFunctionScope = false)
            }
            is PhpTraitDecl -> {
                val fqn = PhpDeclaredSymbolCollector.qualifyLower(currentNamespace, stmt.name)
                env.definitelyDeclaredTraits.add(fqn)
                env.maybeDeclaredTraits.add(fqn)
                intra.optimizeStatements(listOf(stmt), currentFile, collector, currentNamespace, inFunctionScope = false)
            }
            is PhpEnumDecl -> {
                val fqn = PhpDeclaredSymbolCollector.qualifyLower(currentNamespace, stmt.name)
                env.definitelyDeclaredClasses.add(fqn)
                env.maybeDeclaredClasses.add(fqn)
                env.definitelyDeclaredEnums.add(fqn)
                env.maybeDeclaredEnums.add(fqn)
                recordClassConstantsInEnv(fqn, stmt.members, currentFile, currentNamespace, env, state)
                intra.optimizeStatements(listOf(stmt), currentFile, collector, currentNamespace, inFunctionScope = false)
            }
            is PhpConstStmt -> {
                val newEntries = stmt.entries.map { entry ->
                    val optVal = optimizeExprInEnv(entry.value, currentFile, currentNamespace, env, state)
                    val constName = PhpDeclaredSymbolCollector.qualifyExact(currentNamespace, entry.name)
                    val cVal = intra.evaluateExpression(optVal, currentFile, currentNamespace)
                    if (!env.constants.containsKey(constName)) {
                        env.constants[constName] = if (cVal != null) {
                            PhpStaticEnv.ConstBinding.Known(cVal)
                        } else {
                            PhpStaticEnv.ConstBinding.DynamicUnknown
                        }
                    }
                    entry.copy(value = optVal)
                }
                listOf(stmt.copy(entries = newEntries))
            }
            is PhpIfStmt -> processIfStatement(stmt, currentFile, currentNamespace, env, state)
            is PhpWhileStmt -> {
                val cond = optimizeExprInEnv(stmt.condition, currentFile, currentNamespace, env, state)
                val condVal = intra.evaluateExpression(cond, currentFile, currentNamespace)
                if (condVal != null && !condVal.isTruthy()) {
                    collectPrunedIncludes(stmt.body, currentFile, currentNamespace, env, state)
                    emptyList()
                } else {
                    val bodyEnv = env.fork()
                    val optBody = processStatements(stmt.body, currentFile, currentNamespace, bodyEnv, state)
                    env.joinBranches(listOf(env.fork(), bodyEnv))
                    listOf(stmt.copy(condition = cond, body = optBody))
                }
            }
            is PhpExpressionStmt -> processExpressionStatement(stmt, currentFile, currentNamespace, env, state)
            else -> intra.optimizeStatements(listOf(stmt), currentFile, collector, currentNamespace, inFunctionScope = false)
        }
    }

    private fun processIfStatement(
        stmt: PhpIfStmt,
        currentFile: String,
        currentNamespace: String,
        env: PhpStaticEnv,
        state: OptimizerState
    ): List<PhpStatement> {
        val intra = PhpIntraFileOptimizer(options.engineConfig, env)
        val cond = optimizeExprInEnv(stmt.condition, currentFile, currentNamespace, env, state)
        val condVal = intra.evaluateExpression(cond, currentFile, currentNamespace)

        if (condVal != null) {
            if (condVal.isTruthy()) {
                for (ei in stmt.elseIfs) collectPrunedIncludes(ei.statements, currentFile, currentNamespace, env, state)
                stmt.elseStatements?.let { collectPrunedIncludes(it, currentFile, currentNamespace, env, state) }
                return processStatements(stmt.thenStatements, currentFile, currentNamespace, env, state)
            }

            // Primary `if` is compile-time falsy
            collectPrunedIncludes(stmt.thenStatements, currentFile, currentNamespace, env, state)
            var idx = 0
            while (idx < stmt.elseIfs.size) {
                val ei = stmt.elseIfs[idx]
                val eiIntra = PhpIntraFileOptimizer(options.engineConfig, env)
                val eiCond = optimizeExprInEnv(ei.condition, currentFile, currentNamespace, env, state)
                val eiVal = eiIntra.evaluateExpression(eiCond, currentFile, currentNamespace)
                if (eiVal != null) {
                    if (eiVal.isTruthy()) {
                        for (rem in stmt.elseIfs.drop(idx + 1)) {
                            collectPrunedIncludes(rem.statements, currentFile, currentNamespace, env, state)
                        }
                        stmt.elseStatements?.let { collectPrunedIncludes(it, currentFile, currentNamespace, env, state) }
                        return processStatements(ei.statements, currentFile, currentNamespace, env, state)
                    }
                    collectPrunedIncludes(ei.statements, currentFile, currentNamespace, env, state)
                    idx++
                } else {
                    // Remaining elseif chain starting at idx is dynamic
                    val syntheticIf = PhpIfStmt(
                        condition = eiCond,
                        thenStatements = ei.statements,
                        elseIfs = stmt.elseIfs.drop(idx + 1),
                        elseStatements = stmt.elseStatements,
                        isAlternateSyntax = stmt.isAlternateSyntax,
                        span = stmt.span
                    )
                    return processDynamicIf(syntheticIf, eiCond, currentFile, currentNamespace, env, state)
                }
            }
            return stmt.elseStatements?.let {
                processStatements(it, currentFile, currentNamespace, env, state)
            } ?: emptyList()
        }

        return processDynamicIf(stmt, cond, currentFile, currentNamespace, env, state)
    }

    private fun processDynamicIf(
        stmt: PhpIfStmt,
        optimizedCond: PhpExpression,
        currentFile: String,
        currentNamespace: String,
        env: PhpStaticEnv,
        state: OptimizerState
    ): List<PhpStatement> {
        val branchEnvs = mutableListOf<PhpStaticEnv>()

        val thenEnv = env.fork()
        val optThen = processStatements(stmt.thenStatements, currentFile, currentNamespace, thenEnv, state)
        branchEnvs.add(thenEnv)

        val optElseIfs = mutableListOf<PhpElseIfNode>()
        var trailingElse: List<PhpStatement>? = null
        var hasGuaranteedElse = false

        for ((idx, ei) in stmt.elseIfs.withIndex()) {
            val eiIntra = PhpIntraFileOptimizer(options.engineConfig, env)
            val eiCond = optimizeExprInEnv(ei.condition, currentFile, currentNamespace, env, state)
            val eiVal = eiIntra.evaluateExpression(eiCond, currentFile, currentNamespace)
            if (eiVal != null && !eiVal.isTruthy()) {
                collectPrunedIncludes(ei.statements, currentFile, currentNamespace, env, state)
                continue
            }
            val eiEnv = env.fork()
            val eiBody = processStatements(ei.statements, currentFile, currentNamespace, eiEnv, state)
            branchEnvs.add(eiEnv)
            if (eiVal != null && eiVal.isTruthy()) {
                trailingElse = eiBody
                hasGuaranteedElse = true
                for (rem in stmt.elseIfs.drop(idx + 1)) {
                    collectPrunedIncludes(rem.statements, currentFile, currentNamespace, env, state)
                }
                stmt.elseStatements?.let { collectPrunedIncludes(it, currentFile, currentNamespace, env, state) }
                break
            }
            optElseIfs.add(ei.copy(condition = eiCond, statements = eiBody))
        }

        if (!hasGuaranteedElse) {
            val elseStmts = stmt.elseStatements
            if (elseStmts != null) {
                val elseEnv = env.fork()
                trailingElse = processStatements(elseStmts, currentFile, currentNamespace, elseEnv, state)
                branchEnvs.add(elseEnv)
            } else {
                // Implicit fallthrough path where no branch executed
                branchEnvs.add(env.fork())
            }
        }

        env.joinBranches(branchEnvs)
        return listOf(
            stmt.copy(
                condition = optimizedCond,
                thenStatements = optThen,
                elseIfs = optElseIfs,
                elseStatements = trailingElse
            )
        )
    }

    private fun processExpressionStatement(
        stmt: PhpExpressionStmt,
        currentFile: String,
        currentNamespace: String,
        env: PhpStaticEnv,
        state: OptimizerState
    ): List<PhpStatement> {
        val expr = stmt.expression
        if (expr is PhpIncludeExpr) {
            return processStatementInclude(expr, currentFile, currentNamespace, env, state)
        }
        val optExpr = optimizeExprInEnv(expr, currentFile, currentNamespace, env, state)
        if (optExpr is PhpBoolLit || optExpr is PhpNullLit || optExpr is PhpIntLit || optExpr is PhpFloatLit || optExpr is PhpStringLit) {
            // Pure folded expression statement (e.g. `defined('X') || define('X', 1);` where X was already defined)
            return emptyList()
        }
        return listOf(stmt.copy(expression = optExpr))
    }

    private fun processStatementInclude(
        includeExpr: PhpIncludeExpr,
        currentFile: String,
        currentNamespace: String,
        env: PhpStaticEnv,
        state: OptimizerState
    ): List<PhpStatement> {
        val optPathExpr = optimizeExprInEnv(includeExpr.expression, currentFile, currentNamespace, env, state)
        val intra = PhpIntraFileOptimizer(options.engineConfig, env)
        val pathVal = intra.evaluateExpression(optPathExpr, currentFile, currentNamespace) as? StrVal
            ?: return handleUnresolvableImportAsStatements(includeExpr.copy(expression = optPathExpr), currentFile, env, state)

        val canonicalTarget = PhpFileLoader.resolveRelativePath(currentFile, pathVal.value)
        val isOnce = includeExpr.kind == PhpIncludeKind.INCLUDE_ONCE || includeExpr.kind == PhpIncludeKind.REQUIRE_ONCE

        if (isOnce && (env.definitelyIncludedFiles.contains(canonicalTarget) || env.activeIncludeStack.contains(canonicalTarget))) {
            state.elidedOnceIncludes.add(canonicalTarget)
            return emptyList()
        }

        if (env.activeIncludeStack.contains(canonicalTarget)) {
            if (options.policy == StaticImportPolicy.STRICT) {
                throw UnresolvableDynamicImportException(
                    includePathExpression = canonicalTarget,
                    containingFile = currentFile,
                    span = includeExpr.span,
                    message = "Cyclic non-*_once include detected in STRICT mode: $canonicalTarget"
                )
            }
            state.dynamicBoundaries.add("$currentFile:${includeExpr.span.startLine} (cyclic $canonicalTarget)")
            env.hasDynamicBoundary = true
            return listOf(PhpExpressionStmt(includeExpr.copy(expression = PhpStringLit(canonicalTarget, span = optPathExpr.span)), includeExpr.span))
        }

        val targetProgram = state.loadAndParse(canonicalTarget)
            ?: return handleMissingStaticImportAsStatements(includeExpr, canonicalTarget, currentFile, env, state)

        env.activeIncludeStack.add(canonicalTarget)
        val includedStmts = processStatements(targetProgram.statements, canonicalTarget, "", env, state)
        env.activeIncludeStack.removeAt(env.activeIncludeStack.lastIndex)
        env.definitelyIncludedFiles.add(canonicalTarget)
        env.maybeIncludedFiles.add(canonicalTarget)

        // If the included file has a top-level return, check if it's purely trailing (spliceable) or early return (helper unit)
        val hasNestedReturn = includedStmts.dropLast(1).any { containsTopLevelReturn(it) }
        if (!hasNestedReturn) {
            val last = includedStmts.lastOrNull()
            if (last is PhpReturnStmt) {
                val base = includedStmts.dropLast(1)
                val retExpr = last.expression
                return if (retExpr == null || isPureLiteral(retExpr)) {
                    base
                } else {
                    base + PhpExpressionStmt(retExpr, last.span)
                }
            }
            return includedStmts
        }

        val unitId = "__kphp_unit_${state.helperCounter++}"
        state.helperUnits.add(PhpLinkedHelperUnit(unitId, canonicalTarget, includedStmts))
        return listOf(
            PhpExpressionStmt(
                PhpIncludeExpr(includeExpr.kind, PhpStringLit(canonicalTarget, span = optPathExpr.span), includeExpr.span),
                includeExpr.span
            )
        )
    }

    private fun optimizeExprInEnv(
        expr: PhpExpression,
        currentFile: String,
        currentNamespace: String,
        env: PhpStaticEnv,
        state: OptimizerState
    ): PhpExpression {
        val intra = PhpIntraFileOptimizer(options.engineConfig, env)
        return when (expr) {
            is PhpCallExpr -> {
                val optCallee = optimizeExprInEnv(expr.callee, currentFile, currentNamespace, env, state)
                val optArgs = expr.arguments.map {
                    it.copy(value = optimizeExprInEnv(it.value, currentFile, currentNamespace, env, state))
                }
                val updatedCall = expr.copy(callee = optCallee, arguments = optArgs)
                if (optCallee is PhpNameExpr && optCallee.name.removePrefix("\\").equals("define", ignoreCase = true) && !expr.isFirstClassCallable) {
                    handleDefineCall(updatedCall, currentFile, currentNamespace, env, state)
                }
                intra.optimizeStatements(
                    listOf(PhpExpressionStmt(updatedCall, expr.span)),
                    currentFile,
                    EMPTY_COLLECTOR,
                    currentNamespace,
                    inFunctionScope = false
                ).firstOrNull()?.let { (it as? PhpExpressionStmt)?.expression } ?: updatedCall
            }
            is PhpBinaryExpr -> {
                val op = expr.operator
                if (op == "||" || op == "or" || op == "&&" || op == "and") {
                    val left = optimizeExprInEnv(expr.left, currentFile, currentNamespace, env, state)
                    val lv = intra.evaluateExpression(left, currentFile, currentNamespace)
                    val isOr = op == "||" || op == "or"
                    if (lv != null) {
                        if (isOr && lv.isTruthy()) {
                            collectPrunedIncludesInExpr(expr.right, currentFile, currentNamespace, env, state)
                            return PhpBoolLit(true, expr.span)
                        }
                        if (!isOr && !lv.isTruthy()) {
                            collectPrunedIncludesInExpr(expr.right, currentFile, currentNamespace, env, state)
                            return PhpBoolLit(false, expr.span)
                        }
                        val right = optimizeExprInEnv(expr.right, currentFile, currentNamespace, env, state)
                        val rv = intra.evaluateExpression(right, currentFile, currentNamespace)
                        return if (rv != null) PhpBoolLit(rv.isTruthy(), expr.span) else expr.copy(left = left, right = right)
                    }
                    val rightEnv = env.fork()
                    val right = optimizeExprInEnv(expr.right, currentFile, currentNamespace, rightEnv, state)
                    env.joinBranches(listOf(env.fork(), rightEnv))
                    return expr.copy(left = left, right = right)
                }
                val left = optimizeExprInEnv(expr.left, currentFile, currentNamespace, env, state)
                val right = optimizeExprInEnv(expr.right, currentFile, currentNamespace, env, state)
                intra.optimizeStatements(
                    listOf(PhpExpressionStmt(expr.copy(left = left, right = right), expr.span)),
                    currentFile,
                    EMPTY_COLLECTOR,
                    currentNamespace,
                    inFunctionScope = false
                ).firstOrNull()?.let { (it as? PhpExpressionStmt)?.expression } ?: expr.copy(left = left, right = right)
            }
            is PhpAssignExpr -> {
                val optTarget = optimizeExprInEnv(expr.target, currentFile, currentNamespace, env, state)
                val optValue = optimizeExprInEnv(expr.value, currentFile, currentNamespace, env, state)
                expr.copy(target = optTarget, value = optValue)
            }
            is PhpIncludeExpr -> processExpressionInclude(expr, currentFile, currentNamespace, env, state)
            is PhpTernaryExpr -> {
                val cond = optimizeExprInEnv(expr.condition, currentFile, currentNamespace, env, state)
                val cv = intra.evaluateExpression(cond, currentFile, currentNamespace)
                if (cv != null) {
                    if (cv.isTruthy()) {
                        expr.elseExpr.let { collectPrunedIncludesInExpr(it, currentFile, currentNamespace, env, state) }
                        expr.thenExpr?.let { optimizeExprInEnv(it, currentFile, currentNamespace, env, state) } ?: cond
                    } else {
                        expr.thenExpr?.let { collectPrunedIncludesInExpr(it, currentFile, currentNamespace, env, state) }
                        optimizeExprInEnv(expr.elseExpr, currentFile, currentNamespace, env, state)
                    }
                } else {
                    val thenEnv = env.fork()
                    val elseEnv = env.fork()
                    val optThen = expr.thenExpr?.let { optimizeExprInEnv(it, currentFile, currentNamespace, thenEnv, state) }
                    val optElse = optimizeExprInEnv(expr.elseExpr, currentFile, currentNamespace, elseEnv, state)
                    env.joinBranches(listOf(thenEnv, elseEnv))
                    expr.copy(condition = cond, thenExpr = optThen, elseExpr = optElse)
                }
            }
            else -> {
                intra.optimizeStatements(
                    listOf(PhpExpressionStmt(expr, expr.span)),
                    currentFile,
                    EMPTY_COLLECTOR,
                    currentNamespace,
                    inFunctionScope = false
                ).firstOrNull()?.let { (it as? PhpExpressionStmt)?.expression } ?: expr
            }
        }
    }

    private fun processExpressionInclude(
        includeExpr: PhpIncludeExpr,
        currentFile: String,
        currentNamespace: String,
        env: PhpStaticEnv,
        state: OptimizerState
    ): PhpExpression {
        val optPathExpr = optimizeExprInEnv(includeExpr.expression, currentFile, currentNamespace, env, state)
        val intra = PhpIntraFileOptimizer(options.engineConfig, env)
        val pathVal = intra.evaluateExpression(optPathExpr, currentFile, currentNamespace) as? StrVal
            ?: return handleUnresolvableImportAsExpression(includeExpr.copy(expression = optPathExpr), currentFile, env, state)

        val canonicalTarget = PhpFileLoader.resolveRelativePath(currentFile, pathVal.value)
        val isOnce = includeExpr.kind == PhpIncludeKind.INCLUDE_ONCE || includeExpr.kind == PhpIncludeKind.REQUIRE_ONCE
        if (isOnce && (env.definitelyIncludedFiles.contains(canonicalTarget) || env.activeIncludeStack.contains(canonicalTarget))) {
            state.elidedOnceIncludes.add(canonicalTarget)
            return PhpBoolLit(true, includeExpr.span)
        }

        if (env.activeIncludeStack.contains(canonicalTarget)) {
            if (options.policy == StaticImportPolicy.STRICT) {
                throw UnresolvableDynamicImportException(
                    includePathExpression = canonicalTarget,
                    containingFile = currentFile,
                    span = includeExpr.span,
                    message = "Cyclic non-*_once include detected in STRICT mode: $canonicalTarget"
                )
            }
            state.dynamicBoundaries.add("$currentFile:${includeExpr.span.startLine} (cyclic $canonicalTarget)")
            env.hasDynamicBoundary = true
            return includeExpr.copy(expression = PhpStringLit(canonicalTarget, span = optPathExpr.span))
        }

        val targetProgram = state.loadAndParse(canonicalTarget)
            ?: return handleMissingStaticImportAsExpression(includeExpr, canonicalTarget, currentFile, env, state)

        env.activeIncludeStack.add(canonicalTarget)
        val includedStmts = processStatements(targetProgram.statements, canonicalTarget, "", env, state)
        env.activeIncludeStack.removeAt(env.activeIncludeStack.lastIndex)
        env.definitelyIncludedFiles.add(canonicalTarget)
        env.maybeIncludedFiles.add(canonicalTarget)

        // If included file is a pure `return <const>;`, fold the include expression directly!
        if (includedStmts.size == 1 && includedStmts[0] is PhpReturnStmt) {
            val retExpr = (includedStmts[0] as PhpReturnStmt).expression
            if (retExpr != null && isPureLiteral(retExpr)) {
                return retExpr
            }
        }

        val unitId = "__kphp_unit_${state.helperCounter++}"
        state.helperUnits.add(PhpLinkedHelperUnit(unitId, canonicalTarget, includedStmts))
        return includeExpr.copy(expression = PhpStringLit(canonicalTarget, span = optPathExpr.span))
    }

    private fun handleDefineCall(
        call: PhpCallExpr,
        currentFile: String,
        currentNamespace: String,
        env: PhpStaticEnv,
        state: OptimizerState
    ) {
        if (call.arguments.size < 2) return
        val intra = PhpIntraFileOptimizer(options.engineConfig, env)
        val nameVal = intra.evaluateExpression(call.arguments[0].value, currentFile, currentNamespace) as? StrVal
        if (nameVal == null) {
            env.hasDynamicBoundary = true
            state.dynamicBoundaries.add("$currentFile:${call.span.startLine} (dynamic define)")
            return
        }
        val constName = PhpOptimizationContext.normalizeConstantName(nameVal.value)
        if (env.constants.containsKey(constName)) {
            // In PHP, redefining an already-defined constant is ignored; keep existing binding (or DynamicUnknown).
            return
        }
        val valConst = intra.evaluateExpression(call.arguments[1].value, currentFile, currentNamespace)
        env.constants[constName] = if (valConst != null) {
            PhpStaticEnv.ConstBinding.Known(valConst)
        } else {
            PhpStaticEnv.ConstBinding.DynamicUnknown
        }
    }

    private fun recordClassConstantsInEnv(
        classKey: String,
        members: List<PhpStatement>,
        currentFile: String,
        currentNamespace: String,
        env: PhpStaticEnv,
        state: OptimizerState
    ) {
        val intra = PhpIntraFileOptimizer(options.engineConfig, env)
        val map = env.classConstants.getOrPut(classKey) { LinkedHashMap() }
        for (m in members) {
            if (m is PhpClassConstDecl) {
                for (entry in m.entries) {
                    val optVal = optimizeExprInEnv(entry.value, currentFile, currentNamespace, env, state)
                    val cVal = intra.evaluateExpression(optVal, currentFile, currentNamespace)
                    map[entry.name] = if (cVal != null) {
                        PhpStaticEnv.ConstBinding.Known(cVal)
                    } else {
                        PhpStaticEnv.ConstBinding.DynamicUnknown
                    }
                }
            }
        }
    }

    private fun handleUnresolvableImportAsStatements(
        includeExpr: PhpIncludeExpr,
        currentFile: String,
        env: PhpStaticEnv,
        state: OptimizerState
    ): List<PhpStatement> {
        if (options.policy == StaticImportPolicy.STRICT) {
            throw UnresolvableDynamicImportException(
                includePathExpression = includeExpr.expression.toString(),
                containingFile = currentFile,
                span = includeExpr.span,
                message = "Unresolvable dynamic import in STRICT mode at $currentFile:${includeExpr.span.startLine}"
            )
        }
        state.dynamicBoundaries.add("$currentFile:${includeExpr.span.startLine}")
        env.hasDynamicBoundary = true
        return listOf(PhpExpressionStmt(includeExpr, includeExpr.span))
    }

    private fun handleUnresolvableImportAsExpression(
        includeExpr: PhpIncludeExpr,
        currentFile: String,
        env: PhpStaticEnv,
        state: OptimizerState
    ): PhpExpression {
        if (options.policy == StaticImportPolicy.STRICT) {
            throw UnresolvableDynamicImportException(
                includePathExpression = includeExpr.expression.toString(),
                containingFile = currentFile,
                span = includeExpr.span,
                message = "Unresolvable dynamic import in STRICT mode at $currentFile:${includeExpr.span.startLine}"
            )
        }
        state.dynamicBoundaries.add("$currentFile:${includeExpr.span.startLine}")
        env.hasDynamicBoundary = true
        return includeExpr
    }

    private fun handleMissingStaticImportAsStatements(
        includeExpr: PhpIncludeExpr,
        canonicalTarget: String,
        currentFile: String,
        env: PhpStaticEnv,
        state: OptimizerState
    ): List<PhpStatement> {
        if (options.policy == StaticImportPolicy.STRICT) {
            throw UnresolvableDynamicImportException(
                includePathExpression = canonicalTarget,
                containingFile = currentFile,
                span = includeExpr.span,
                message = "Static import target not found in STRICT mode: $canonicalTarget (from $currentFile)"
            )
        }
        state.dynamicBoundaries.add("$currentFile:${includeExpr.span.startLine} (missing $canonicalTarget)")
        env.hasDynamicBoundary = true
        return listOf(PhpExpressionStmt(includeExpr.copy(expression = PhpStringLit(canonicalTarget, span = includeExpr.expression.span)), includeExpr.span))
    }

    private fun handleMissingStaticImportAsExpression(
        includeExpr: PhpIncludeExpr,
        canonicalTarget: String,
        currentFile: String,
        env: PhpStaticEnv,
        state: OptimizerState
    ): PhpExpression {
        if (options.policy == StaticImportPolicy.STRICT) {
            throw UnresolvableDynamicImportException(
                includePathExpression = canonicalTarget,
                containingFile = currentFile,
                span = includeExpr.span,
                message = "Static import target not found in STRICT mode: $canonicalTarget (from $currentFile)"
            )
        }
        state.dynamicBoundaries.add("$currentFile:${includeExpr.span.startLine} (missing $canonicalTarget)")
        env.hasDynamicBoundary = true
        return includeExpr.copy(expression = PhpStringLit(canonicalTarget, span = includeExpr.expression.span))
    }

    private fun collectPrunedIncludes(
        statements: List<PhpStatement>,
        currentFile: String,
        currentNamespace: String,
        env: PhpStaticEnv,
        state: OptimizerState
    ) {
        for (stmt in statements) {
            when (stmt) {
                is PhpNamespaceStmt -> collectPrunedIncludes(stmt.statements, currentFile, stmt.name ?: "", env, state)
                is PhpBlockStmt -> collectPrunedIncludes(stmt.statements, currentFile, currentNamespace, env, state)
                is PhpIfStmt -> {
                    collectPrunedIncludesInExpr(stmt.condition, currentFile, currentNamespace, env, state)
                    collectPrunedIncludes(stmt.thenStatements, currentFile, currentNamespace, env, state)
                    for (ei in stmt.elseIfs) {
                        collectPrunedIncludesInExpr(ei.condition, currentFile, currentNamespace, env, state)
                        collectPrunedIncludes(ei.statements, currentFile, currentNamespace, env, state)
                    }
                    stmt.elseStatements?.let { collectPrunedIncludes(it, currentFile, currentNamespace, env, state) }
                }
                is PhpWhileStmt -> collectPrunedIncludes(stmt.body, currentFile, currentNamespace, env, state)
                is PhpDoWhileStmt -> collectPrunedIncludes(stmt.body, currentFile, currentNamespace, env, state)
                is PhpForStmt -> collectPrunedIncludes(stmt.body, currentFile, currentNamespace, env, state)
                is PhpForeachStmt -> collectPrunedIncludes(stmt.body, currentFile, currentNamespace, env, state)
                is PhpSwitchStmt -> for (c in stmt.cases) collectPrunedIncludes(c.statements, currentFile, currentNamespace, env, state)
                is PhpTryStmt -> {
                    collectPrunedIncludes(stmt.tryStatements, currentFile, currentNamespace, env, state)
                    for (c in stmt.catches) collectPrunedIncludes(c.body, currentFile, currentNamespace, env, state)
                    stmt.finallyStatements?.let { collectPrunedIncludes(it, currentFile, currentNamespace, env, state) }
                }
                is PhpExpressionStmt -> collectPrunedIncludesInExpr(stmt.expression, currentFile, currentNamespace, env, state)
                is PhpReturnStmt -> stmt.expression?.let { collectPrunedIncludesInExpr(it, currentFile, currentNamespace, env, state) }
                is PhpEchoStmt -> for (e in stmt.expressions) collectPrunedIncludesInExpr(e, currentFile, currentNamespace, env, state)
                else -> Unit
            }
        }
    }

    private fun collectPrunedIncludesInExpr(
        expr: PhpExpression,
        currentFile: String,
        currentNamespace: String,
        env: PhpStaticEnv,
        state: OptimizerState
    ) {
        when (expr) {
            is PhpIncludeExpr -> {
                val intra = PhpIntraFileOptimizer(options.engineConfig, env)
                val optPath = intra.optimizeStatements(
                    listOf(PhpExpressionStmt(expr.expression, expr.span)),
                    currentFile,
                    EMPTY_COLLECTOR,
                    currentNamespace,
                    inFunctionScope = false
                ).firstOrNull()?.let { (it as? PhpExpressionStmt)?.expression } ?: expr.expression
                val pathVal = intra.evaluateExpression(optPath, currentFile, currentNamespace) as? StrVal
                if (pathVal != null) {
                    state.prunedFiles.add(PhpFileLoader.resolveRelativePath(currentFile, pathVal.value))
                }
            }
            is PhpAssignExpr -> collectPrunedIncludesInExpr(expr.value, currentFile, currentNamespace, env, state)
            is PhpBinaryExpr -> {
                collectPrunedIncludesInExpr(expr.left, currentFile, currentNamespace, env, state)
                collectPrunedIncludesInExpr(expr.right, currentFile, currentNamespace, env, state)
            }
            is PhpTernaryExpr -> {
                collectPrunedIncludesInExpr(expr.condition, currentFile, currentNamespace, env, state)
                expr.thenExpr?.let { collectPrunedIncludesInExpr(it, currentFile, currentNamespace, env, state) }
                collectPrunedIncludesInExpr(expr.elseExpr, currentFile, currentNamespace, env, state)
            }
            else -> Unit
        }
    }

    private fun containsTopLevelReturn(stmt: PhpStatement): Boolean = when (stmt) {
        is PhpReturnStmt -> true
        is PhpBlockStmt -> stmt.statements.any { containsTopLevelReturn(it) }
        is PhpIfStmt -> stmt.thenStatements.any { containsTopLevelReturn(it) } ||
            stmt.elseIfs.any { ei -> ei.statements.any { containsTopLevelReturn(it) } } ||
            (stmt.elseStatements?.any { containsTopLevelReturn(it) } == true)
        is PhpWhileStmt -> stmt.body.any { containsTopLevelReturn(it) }
        is PhpDoWhileStmt -> stmt.body.any { containsTopLevelReturn(it) }
        is PhpForStmt -> stmt.body.any { containsTopLevelReturn(it) }
        is PhpForeachStmt -> stmt.body.any { containsTopLevelReturn(it) }
        is PhpSwitchStmt -> stmt.cases.any { c -> c.statements.any { containsTopLevelReturn(it) } }
        is PhpTryStmt -> stmt.tryStatements.any { containsTopLevelReturn(it) } ||
            stmt.catches.any { c -> c.body.any { containsTopLevelReturn(it) } } ||
            (stmt.finallyStatements?.any { containsTopLevelReturn(it) } == true)
        else -> false
    }

    private fun isPureLiteral(expr: PhpExpression): Boolean = when (expr) {
        is PhpNullLit, is PhpBoolLit, is PhpIntLit, is PhpFloatLit, is PhpStringLit -> true
        is PhpArrayExpr -> expr.items.all { item ->
            val key = item.key
            !item.byRef && !item.unpack && (key == null || isPureLiteral(key)) && isPureLiteral(item.value)
        }
        else -> false
    }

    private fun collectRemainingConstantReferences(
        statements: List<PhpStatement>,
        helpers: List<PhpLinkedHelperUnit>
    ): Set<String> {
        val refs = HashSet<String>()
        scanConstRefsInStatements(statements, refs)
        for (h in helpers) scanConstRefsInStatements(h.statements, refs)
        return refs
    }

    private fun scanConstRefsInExpr(e: PhpExpression?, refs: MutableSet<String>) {
        if (e == null) return
        when (e) {
            is PhpNameExpr -> refs.add(PhpOptimizationContext.normalizeConstantName(e.name))
            is PhpCallExpr -> {
                val calleeName = (e.callee as? PhpNameExpr)?.name?.removePrefix("\\")?.lowercase()
                if (calleeName == "defined" || calleeName == "constant") {
                    val arg0 = e.arguments.firstOrNull()?.value
                    if (arg0 is PhpStringLit) refs.add(PhpOptimizationContext.normalizeConstantName(arg0.value))
                    else refs.add("*")
                }
                if (calleeName != "define") {
                    scanConstRefsInExpr(e.callee, refs)
                    for (a in e.arguments) scanConstRefsInExpr(a.value, refs)
                } else {
                    for (a in e.arguments.drop(1)) scanConstRefsInExpr(a.value, refs)
                }
            }
            is PhpBinaryExpr -> {
                scanConstRefsInExpr(e.left, refs)
                scanConstRefsInExpr(e.right, refs)
            }
            is PhpUnaryExpr -> scanConstRefsInExpr(e.operand, refs)
            is PhpCastExpr -> scanConstRefsInExpr(e.expression, refs)
            is PhpAssignExpr -> {
                scanConstRefsInExpr(e.target, refs)
                scanConstRefsInExpr(e.value, refs)
            }
            is PhpAssignRefExpr -> {
                scanConstRefsInExpr(e.target, refs)
                scanConstRefsInExpr(e.value, refs)
            }
            is PhpCompoundAssignExpr -> {
                scanConstRefsInExpr(e.target, refs)
                scanConstRefsInExpr(e.value, refs)
            }
            is PhpTernaryExpr -> {
                scanConstRefsInExpr(e.condition, refs)
                scanConstRefsInExpr(e.thenExpr, refs)
                scanConstRefsInExpr(e.elseExpr, refs)
            }
            is PhpArrayExpr -> for (i in e.items) {
                scanConstRefsInExpr(i.key, refs)
                scanConstRefsInExpr(i.value, refs)
            }
            is PhpListExpr -> for (i in e.items) {
                if (i != null) {
                    scanConstRefsInExpr(i.key, refs)
                    scanConstRefsInExpr(i.value, refs)
                }
            }
            is PhpArrayDimFetchExpr -> {
                scanConstRefsInExpr(e.target, refs)
                scanConstRefsInExpr(e.index, refs)
            }
            is PhpMethodCallExpr -> {
                scanConstRefsInExpr(e.target, refs)
                for (a in e.arguments) scanConstRefsInExpr(a.value, refs)
            }
            is PhpNullsafeMethodCallExpr -> {
                scanConstRefsInExpr(e.target, refs)
                for (a in e.arguments) scanConstRefsInExpr(a.value, refs)
            }
            is PhpStaticCallExpr -> for (a in e.arguments) scanConstRefsInExpr(a.value, refs)
            is PhpNewExpr -> for (a in e.arguments) scanConstRefsInExpr(a.value, refs)
            is PhpEncapsedStringExpr -> for (p in e.parts) scanConstRefsInExpr(p, refs)
            is PhpMatchExpr -> {
                scanConstRefsInExpr(e.subject, refs)
                for (arm in e.arms) {
                    arm.conditions?.forEach { scanConstRefsInExpr(it, refs) }
                    scanConstRefsInExpr(arm.body, refs)
                }
            }
            is PhpClosureExpr -> scanConstRefsInStatements(e.body, refs)
            is PhpArrowFunctionExpr -> scanConstRefsInExpr(e.body, refs)
            is PhpPipeExpr -> {
                scanConstRefsInExpr(e.left, refs)
                scanConstRefsInExpr(e.right, refs)
            }
            is PhpPrintExpr -> scanConstRefsInExpr(e.expression, refs)
            is PhpThrowExpr -> scanConstRefsInExpr(e.expression, refs)
            is PhpIncludeExpr -> scanConstRefsInExpr(e.expression, refs)
            is PhpIssetExpr -> e.expressions.forEach { scanConstRefsInExpr(it, refs) }
            is PhpEmptyExpr -> scanConstRefsInExpr(e.expression, refs)
            else -> Unit
        }
    }

    private fun scanConstRefsInStatements(list: List<PhpStatement>, refs: MutableSet<String>) {
        for (s in list) {
            when (s) {
                is PhpNamespaceStmt -> scanConstRefsInStatements(s.statements, refs)
                is PhpBlockStmt -> scanConstRefsInStatements(s.statements, refs)
                is PhpFunctionDecl -> scanConstRefsInStatements(s.body, refs)
                is PhpClassDecl -> scanConstRefsInStatements(s.members, refs)
                is PhpInterfaceDecl -> scanConstRefsInStatements(s.members, refs)
                is PhpTraitDecl -> scanConstRefsInStatements(s.members, refs)
                is PhpEnumDecl -> scanConstRefsInStatements(s.members, refs)
                is PhpEnumCaseDecl -> scanConstRefsInExpr(s.value, refs)
                is PhpMethodDecl -> s.body?.let { scanConstRefsInStatements(it, refs) }
                is PhpPropertyDecl -> {
                    for (e in s.entries) scanConstRefsInExpr(e.defaultValue, refs)
                    for (h in s.hooks) {
                        h.body?.let { scanConstRefsInStatements(it, refs) }
                        scanConstRefsInExpr(h.expressionBody, refs)
                    }
                }
                is PhpClassConstDecl -> for (e in s.entries) scanConstRefsInExpr(e.value, refs)
                is PhpConstStmt -> for (e in s.entries) scanConstRefsInExpr(e.value, refs)
                is PhpEchoStmt -> s.expressions.forEach { scanConstRefsInExpr(it, refs) }
                is PhpReturnStmt -> scanConstRefsInExpr(s.expression, refs)
                is PhpThrowStmt -> scanConstRefsInExpr(s.expression, refs)
                is PhpExpressionStmt -> scanConstRefsInExpr(s.expression, refs)
                is PhpIfStmt -> {
                    scanConstRefsInExpr(s.condition, refs)
                    scanConstRefsInStatements(s.thenStatements, refs)
                    for (ei in s.elseIfs) {
                        scanConstRefsInExpr(ei.condition, refs)
                        scanConstRefsInStatements(ei.statements, refs)
                    }
                    s.elseStatements?.let { scanConstRefsInStatements(it, refs) }
                }
                is PhpWhileStmt -> {
                    scanConstRefsInExpr(s.condition, refs)
                    scanConstRefsInStatements(s.body, refs)
                }
                is PhpDoWhileStmt -> {
                    scanConstRefsInStatements(s.body, refs)
                    scanConstRefsInExpr(s.condition, refs)
                }
                is PhpForStmt -> {
                    s.init.forEach { scanConstRefsInExpr(it, refs) }
                    s.condition.forEach { scanConstRefsInExpr(it, refs) }
                    s.update.forEach { scanConstRefsInExpr(it, refs) }
                    scanConstRefsInStatements(s.body, refs)
                }
                is PhpForeachStmt -> {
                    scanConstRefsInExpr(s.iterable, refs)
                    scanConstRefsInStatements(s.body, refs)
                }
                is PhpSwitchStmt -> {
                    scanConstRefsInExpr(s.subject, refs)
                    for (c in s.cases) {
                        scanConstRefsInExpr(c.condition, refs)
                        scanConstRefsInStatements(c.statements, refs)
                    }
                }
                is PhpTryStmt -> {
                    scanConstRefsInStatements(s.tryStatements, refs)
                    for (c in s.catches) scanConstRefsInStatements(c.body, refs)
                    s.finallyStatements?.let { scanConstRefsInStatements(it, refs) }
                }
                else -> Unit
            }
        }
    }

    private fun stripUnusedDefines(
        statements: List<PhpStatement>,
        env: PhpStaticEnv,
        remainingRefs: Set<String>,
        strippedDefines: MutableList<String>
    ): List<PhpStatement> {
        if (remainingRefs.contains("*")) return statements
        val out = mutableListOf<PhpStatement>()
        for (stmt in statements) {
            when (stmt) {
                is PhpNamespaceStmt -> out.add(stmt.copy(statements = stripUnusedDefines(stmt.statements, env, remainingRefs, strippedDefines)))
                is PhpBlockStmt -> out.add(stmt.copy(statements = stripUnusedDefines(stmt.statements, env, remainingRefs, strippedDefines)))
                is PhpExpressionStmt -> {
                    val call = stmt.expression as? PhpCallExpr
                    val calleeName = (call?.callee as? PhpNameExpr)?.name?.removePrefix("\\")?.lowercase()
                    if (call != null && calleeName == "define" && call.arguments.size == 2) {
                        val nameArg = call.arguments[0].value as? PhpStringLit
                        val valArg = call.arguments[1].value
                        val constName = nameArg?.value?.let { PhpOptimizationContext.normalizeConstantName(it) }
                        if (constName != null &&
                            env.constants[constName] is PhpStaticEnv.ConstBinding.Known &&
                            isPureLiteral(valArg) &&
                            !remainingRefs.contains(constName)
                        ) {
                            strippedDefines.add(constName)
                            continue
                        }
                    }
                    out.add(stmt)
                }
                else -> out.add(stmt)
            }
        }
        return out
    }

    private fun treeShakeProgram(
        statements: List<PhpStatement>,
        helpers: List<PhpLinkedHelperUnit>,
        shakenOut: MutableList<String>
    ): Pair<List<PhpStatement>, List<PhpLinkedHelperUnit>> {
        val declMap = LinkedHashMap<String, PhpStatement>()
        collectTopLevelDecls(statements, "", declMap)
        if (declMap.isEmpty()) return statements to helpers

        val referenced = HashSet<String>()
        // Walk non-declaration statements to seed initial references
        collectSymbolRefsInStatements(statements, "", includeDeclBodies = false, out = referenced)
        for (h in helpers) {
            collectSymbolRefsInStatements(h.statements, "", includeDeclBodies = false, out = referenced)
        }

        // Fixed-point reachability over declared symbols
        val visited = HashSet<String>()
        val queue = ArrayDeque<String>(referenced)
        while (queue.isNotEmpty()) {
            val sym = queue.removeFirst()
            if (!visited.add(sym)) continue
            val decl = declMap[sym] ?: continue
            val newRefs = HashSet<String>()
            collectSymbolRefsInDecl(decl, sym.substringBeforeLast("$$", ""), newRefs)
            for (r in newRefs) {
                if (!visited.contains(r)) queue.addLast(r)
            }
        }

        val kept = filterTreeShakenStatements(statements, "", visited, shakenOut)
        return kept to helpers
    }

    private fun collectTopLevelDecls(statements: List<PhpStatement>, ns: String, out: MutableMap<String, PhpStatement>) {
        for (s in statements) {
            when (s) {
                is PhpNamespaceStmt -> collectTopLevelDecls(s.statements, s.name?.removePrefix("\\")?.lowercase() ?: "", out)
                is PhpFunctionDecl -> out[PhpDeclaredSymbolCollector.qualifyLower(ns, s.name)] = s
                is PhpClassDecl -> s.name?.let { out[PhpDeclaredSymbolCollector.qualifyLower(ns, it)] = s }
                is PhpInterfaceDecl -> out[PhpDeclaredSymbolCollector.qualifyLower(ns, s.name)] = s
                is PhpTraitDecl -> out[PhpDeclaredSymbolCollector.qualifyLower(ns, s.name)] = s
                is PhpEnumDecl -> out[PhpDeclaredSymbolCollector.qualifyLower(ns, s.name)] = s
                else -> Unit
            }
        }
    }

    private fun filterTreeShakenStatements(
        statements: List<PhpStatement>,
        ns: String,
        reachable: Set<String>,
        shakenOut: MutableList<String>
    ): List<PhpStatement> {
        val out = mutableListOf<PhpStatement>()
        for (s in statements) {
            when (s) {
                is PhpNamespaceStmt -> {
                    val nextNs = s.name?.removePrefix("\\")?.lowercase() ?: ""
                    out.add(s.copy(statements = filterTreeShakenStatements(s.statements, nextNs, reachable, shakenOut)))
                }
                is PhpFunctionDecl -> {
                    val fqn = PhpDeclaredSymbolCollector.qualifyLower(ns, s.name)
                    if (reachable.contains(fqn)) out.add(s) else shakenOut.add(fqn)
                }
                is PhpClassDecl -> {
                    val fqn = s.name?.let { PhpDeclaredSymbolCollector.qualifyLower(ns, it) }
                    if (fqn == null || reachable.contains(fqn)) out.add(s) else shakenOut.add(fqn)
                }
                is PhpInterfaceDecl -> {
                    val fqn = PhpDeclaredSymbolCollector.qualifyLower(ns, s.name)
                    if (reachable.contains(fqn)) out.add(s) else shakenOut.add(fqn)
                }
                is PhpTraitDecl -> {
                    val fqn = PhpDeclaredSymbolCollector.qualifyLower(ns, s.name)
                    if (reachable.contains(fqn)) out.add(s) else shakenOut.add(fqn)
                }
                is PhpEnumDecl -> {
                    val fqn = PhpDeclaredSymbolCollector.qualifyLower(ns, s.name)
                    if (reachable.contains(fqn)) out.add(s) else shakenOut.add(fqn)
                }
                else -> out.add(s)
            }
        }
        return out
    }

    private fun collectSymbolRefsInDecl(decl: PhpStatement, ns: String, out: MutableSet<String>) {
        when (decl) {
            is PhpFunctionDecl -> {
                decl.params.forEach { p ->
                    p.type?.let { collectTypeRefs(it, ns, out) }
                    p.defaultValue?.let { collectExprSymbolRefs(it, ns, out) }
                }
                decl.returnType?.let { collectTypeRefs(it, ns, out) }
                collectSymbolRefsInStatements(decl.body, ns, includeDeclBodies = true, out = out)
            }
            is PhpClassDecl -> {
                decl.extendsName?.let { addPossibleSymbolRef(it, ns, out) }
                decl.implementsNames.forEach { addPossibleSymbolRef(it, ns, out) }
                collectSymbolRefsInStatements(decl.members, ns, includeDeclBodies = true, out = out)
            }
            is PhpInterfaceDecl -> {
                decl.extendsNames.forEach { addPossibleSymbolRef(it, ns, out) }
                collectSymbolRefsInStatements(decl.members, ns, includeDeclBodies = true, out = out)
            }
            is PhpTraitDecl -> collectSymbolRefsInStatements(decl.members, ns, includeDeclBodies = true, out = out)
            is PhpEnumDecl -> {
                decl.implementsNames.forEach { addPossibleSymbolRef(it, ns, out) }
                collectSymbolRefsInStatements(decl.members, ns, includeDeclBodies = true, out = out)
            }
            else -> Unit
        }
    }

    private fun collectSymbolRefsInStatements(
        statements: List<PhpStatement>,
        ns: String,
        includeDeclBodies: Boolean,
        out: MutableSet<String>
    ) {
        for (s in statements) {
            when (s) {
                is PhpNamespaceStmt -> collectSymbolRefsInStatements(
                    s.statements,
                    s.name?.removePrefix("\\")?.lowercase() ?: "",
                    includeDeclBodies,
                    out
                )
                is PhpFunctionDecl, is PhpClassDecl, is PhpInterfaceDecl, is PhpTraitDecl, is PhpEnumDecl -> {
                    if (includeDeclBodies) collectSymbolRefsInDecl(s, ns, out)
                }
                is PhpTraitUseStmt -> s.traits.forEach { addPossibleSymbolRef(it, ns, out) }
                is PhpMethodDecl -> {
                    s.params.forEach { p ->
                        p.type?.let { collectTypeRefs(it, ns, out) }
                        p.defaultValue?.let { collectExprSymbolRefs(it, ns, out) }
                    }
                    s.returnType?.let { collectTypeRefs(it, ns, out) }
                    s.body?.let { collectSymbolRefsInStatements(it, ns, includeDeclBodies = true, out = out) }
                }
                is PhpPropertyDecl -> {
                    s.type?.let { collectTypeRefs(it, ns, out) }
                    s.entries.forEach { it.defaultValue?.let { dv -> collectExprSymbolRefs(dv, ns, out) } }
                }
                is PhpClassConstDecl -> s.entries.forEach { collectExprSymbolRefs(it.value, ns, out) }
                is PhpBlockStmt -> collectSymbolRefsInStatements(s.statements, ns, includeDeclBodies, out)
                is PhpIfStmt -> {
                    collectExprSymbolRefs(s.condition, ns, out)
                    collectSymbolRefsInStatements(s.thenStatements, ns, includeDeclBodies, out)
                    s.elseIfs.forEach {
                        collectExprSymbolRefs(it.condition, ns, out)
                        collectSymbolRefsInStatements(it.statements, ns, includeDeclBodies, out)
                    }
                    s.elseStatements?.let { collectSymbolRefsInStatements(it, ns, includeDeclBodies, out) }
                }
                is PhpWhileStmt -> {
                    collectExprSymbolRefs(s.condition, ns, out)
                    collectSymbolRefsInStatements(s.body, ns, includeDeclBodies, out)
                }
                is PhpDoWhileStmt -> {
                    collectSymbolRefsInStatements(s.body, ns, includeDeclBodies, out)
                    collectExprSymbolRefs(s.condition, ns, out)
                }
                is PhpForStmt -> {
                    s.init.forEach { collectExprSymbolRefs(it, ns, out) }
                    s.condition.forEach { collectExprSymbolRefs(it, ns, out) }
                    s.update.forEach { collectExprSymbolRefs(it, ns, out) }
                    collectSymbolRefsInStatements(s.body, ns, includeDeclBodies, out)
                }
                is PhpForeachStmt -> {
                    collectExprSymbolRefs(s.iterable, ns, out)
                    collectSymbolRefsInStatements(s.body, ns, includeDeclBodies, out)
                }
                is PhpSwitchStmt -> {
                    collectExprSymbolRefs(s.subject, ns, out)
                    s.cases.forEach {
                        it.condition?.let { c -> collectExprSymbolRefs(c, ns, out) }
                        collectSymbolRefsInStatements(it.statements, ns, includeDeclBodies, out)
                    }
                }
                is PhpTryStmt -> {
                    collectSymbolRefsInStatements(s.tryStatements, ns, includeDeclBodies, out)
                    s.catches.forEach { c ->
                        c.types.forEach { collectTypeRefs(it, ns, out) }
                        collectSymbolRefsInStatements(c.body, ns, includeDeclBodies, out)
                    }
                    s.finallyStatements?.let { collectSymbolRefsInStatements(it, ns, includeDeclBodies, out) }
                }
                is PhpEchoStmt -> s.expressions.forEach { collectExprSymbolRefs(it, ns, out) }
                is PhpReturnStmt -> s.expression?.let { collectExprSymbolRefs(it, ns, out) }
                is PhpThrowStmt -> collectExprSymbolRefs(s.expression, ns, out)
                is PhpExpressionStmt -> collectExprSymbolRefs(s.expression, ns, out)
                is PhpConstStmt -> s.entries.forEach { collectExprSymbolRefs(it.value, ns, out) }
                else -> Unit
            }
        }
    }

    private fun collectExprSymbolRefs(expr: PhpExpression, ns: String, out: MutableSet<String>) {
        when (expr) {
            is PhpNameExpr -> addPossibleSymbolRef(expr.name, ns, out)
            is PhpStringLit -> addPossibleSymbolRef(expr.value, "", out)
            is PhpCallExpr -> {
                collectExprSymbolRefs(expr.callee, ns, out)
                expr.arguments.forEach { collectExprSymbolRefs(it.value, ns, out) }
            }
            is PhpNewExpr -> {
                expr.classRef?.let { collectExprSymbolRefs(it, ns, out) }
                expr.arguments.forEach { collectExprSymbolRefs(it.value, ns, out) }
                expr.anonymousClass?.let { collectSymbolRefsInDecl(it, ns, out) }
            }
            is PhpStaticCallExpr -> {
                collectExprSymbolRefs(expr.classRef, ns, out)
                expr.arguments.forEach { collectExprSymbolRefs(it.value, ns, out) }
            }
            is PhpClassConstFetchExpr -> collectExprSymbolRefs(expr.classRef, ns, out)
            is PhpStaticPropertyFetchExpr -> collectExprSymbolRefs(expr.classRef, ns, out)
            is PhpInstanceofExpr -> {
                collectExprSymbolRefs(expr.left, ns, out)
                collectExprSymbolRefs(expr.classRef, ns, out)
            }
            is PhpMethodCallExpr -> {
                collectExprSymbolRefs(expr.target, ns, out)
                expr.arguments.forEach { collectExprSymbolRefs(it.value, ns, out) }
            }
            is PhpNullsafeMethodCallExpr -> {
                collectExprSymbolRefs(expr.target, ns, out)
                expr.arguments.forEach { collectExprSymbolRefs(it.value, ns, out) }
            }
            is PhpPropertyFetchExpr -> collectExprSymbolRefs(expr.target, ns, out)
            is PhpNullsafePropertyFetchExpr -> collectExprSymbolRefs(expr.target, ns, out)
            is PhpArrayExpr -> expr.items.forEach {
                it.key?.let { k -> collectExprSymbolRefs(k, ns, out) }
                collectExprSymbolRefs(it.value, ns, out)
            }
            is PhpListExpr -> expr.items.forEach { item ->
                if (item != null) {
                    item.key?.let { k -> collectExprSymbolRefs(k, ns, out) }
                    collectExprSymbolRefs(item.value, ns, out)
                }
            }
            is PhpArrayDimFetchExpr -> {
                collectExprSymbolRefs(expr.target, ns, out)
                expr.index?.let { collectExprSymbolRefs(it, ns, out) }
            }
            is PhpBinaryExpr -> {
                collectExprSymbolRefs(expr.left, ns, out)
                collectExprSymbolRefs(expr.right, ns, out)
            }
            is PhpUnaryExpr -> collectExprSymbolRefs(expr.operand, ns, out)
            is PhpCastExpr -> collectExprSymbolRefs(expr.expression, ns, out)
            is PhpAssignExpr -> {
                collectExprSymbolRefs(expr.target, ns, out)
                collectExprSymbolRefs(expr.value, ns, out)
            }
            is PhpTernaryExpr -> {
                collectExprSymbolRefs(expr.condition, ns, out)
                expr.thenExpr?.let { collectExprSymbolRefs(it, ns, out) }
                collectExprSymbolRefs(expr.elseExpr, ns, out)
            }
            is PhpMatchExpr -> {
                collectExprSymbolRefs(expr.subject, ns, out)
                expr.arms.forEach { arm ->
                    arm.conditions?.forEach { collectExprSymbolRefs(it, ns, out) }
                    collectExprSymbolRefs(arm.body, ns, out)
                }
            }
            is PhpClosureExpr -> collectSymbolRefsInStatements(expr.body, ns, includeDeclBodies = true, out = out)
            is PhpArrowFunctionExpr -> collectExprSymbolRefs(expr.body, ns, out)
            is PhpPipeExpr -> {
                collectExprSymbolRefs(expr.left, ns, out)
                collectExprSymbolRefs(expr.right, ns, out)
            }
            is PhpEncapsedStringExpr -> expr.parts.forEach { collectExprSymbolRefs(it, ns, out) }
            is PhpPrintExpr -> collectExprSymbolRefs(expr.expression, ns, out)
            is PhpThrowExpr -> collectExprSymbolRefs(expr.expression, ns, out)
            is PhpIncludeExpr -> collectExprSymbolRefs(expr.expression, ns, out)
            is PhpIssetExpr -> expr.expressions.forEach { collectExprSymbolRefs(it, ns, out) }
            is PhpEmptyExpr -> collectExprSymbolRefs(expr.expression, ns, out)
            else -> Unit
        }
    }

    private fun collectTypeRefs(type: PhpTypeNode, ns: String, out: MutableSet<String>) {
        when (type) {
            is PhpNamedTypeNode -> addPossibleSymbolRef(type.name, if (type.isFullyQualified) "" else ns, out)
            is PhpNullableTypeNode -> collectTypeRefs(type.inner, ns, out)
            is PhpUnionTypeNode -> type.types.forEach { collectTypeRefs(it, ns, out) }
            is PhpIntersectionTypeNode -> type.types.forEach { collectTypeRefs(it, ns, out) }
        }
    }

    private fun addPossibleSymbolRef(rawName: String, ns: String, out: MutableSet<String>) {
        val clean = PhpOptimizationContext.normalizeSymbolName(rawName)
        if (clean.isEmpty()) return
        out.add(clean)
        val normNs = PhpOptimizationContext.normalizeSymbolName(ns)
        if (normNs.isNotEmpty() && !clean.contains("$$")) {
            out.add("$normNs$$$clean")
        }
    }

    companion object {
        private val EMPTY_COLLECTOR = PhpDeclaredSymbolCollector(emptySet(), emptySet(), emptySet())
    }
}

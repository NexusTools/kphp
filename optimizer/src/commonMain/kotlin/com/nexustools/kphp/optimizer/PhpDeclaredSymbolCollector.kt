package com.nexustools.kphp.optimizer

import com.nexustools.kphp.parser.ast.*

/**
 * Collects file-local userland declarations (functions, classes, interfaces, traits, enums, constants)
 * with namespace awareness so Stage 1 does not fold calls or constants shadowed by user code.
 */
class PhpDeclaredSymbolCollector(
    val declaredFunctions: Set<String>,
    val declaredClasses: Set<String>,
    val declaredConstants: Set<String>,
    val declaredTraits: Set<String> = emptySet(),
    val declaredEnums: Set<String> = emptySet(),
    val classConstants: Map<String, Map<String, PhpCompileTimeValue>> = emptyMap()
) {
    fun resolveCandidateFunctionNames(
        rawName: String,
        isFullyQualified: Boolean,
        isRelativeNamespace: Boolean,
        currentNamespace: String,
        useFunctionAliases: Map<String, String>
    ): List<String> {
        val clean = rawName.trimStart('\\')
        val normDirect = PhpOptimizationContext.normalizeSymbolName(clean)
        if (isFullyQualified) {
            return if (declaredFunctions.contains(normDirect)) emptyList() else listOf(normDirect)
        }
        if (isRelativeNamespace) {
            val fqn = qualifyLower(currentNamespace, clean)
            return if (declaredFunctions.contains(fqn)) emptyList() else listOf(fqn)
        }
        if (clean.contains('\\')) {
            val firstSeg = clean.substringBefore('\\').lowercase()
            val aliasedPrefix = useFunctionAliases[firstSeg]
            val resolved = if (aliasedPrefix != null) {
                qualifyLower(aliasedPrefix, clean.substringAfter('\\'))
            } else {
                qualifyLower(currentNamespace, clean)
            }
            return if (declaredFunctions.contains(resolved)) emptyList() else listOf(resolved)
        }
        val aliased = useFunctionAliases[normDirect]
        if (aliased != null) {
            val aliasedNorm = PhpOptimizationContext.normalizeSymbolName(aliased)
            return if (declaredFunctions.contains(aliasedNorm)) emptyList() else listOf(aliasedNorm)
        }
        if (currentNamespace.isEmpty()) {
            return if (declaredFunctions.contains(normDirect)) emptyList() else listOf(normDirect)
        }
        val nsName = qualifyLower(currentNamespace, clean)
        if (declaredFunctions.contains(nsName)) return emptyList()
        return if (declaredFunctions.contains(normDirect)) listOf(nsName) else listOf(nsName, normDirect)
    }

    companion object {
        fun collect(program: PhpProgram): PhpDeclaredSymbolCollector {
            val funcs = HashSet<String>()
            val classes = HashSet<String>()
            val consts = HashSet<String>()
            val traits = HashSet<String>()
            val enums = HashSet<String>()
            val classConsts = LinkedHashMap<String, MutableMap<String, PhpCompileTimeValue>>()
            visitStatements(program.statements, "", funcs, classes, consts, traits, enums, classConsts)
            return PhpDeclaredSymbolCollector(funcs, classes, consts, traits, enums, classConsts)
        }

        private fun visitStatements(
            statements: List<PhpStatement>,
            namespace: String,
            funcs: MutableSet<String>,
            classes: MutableSet<String>,
            consts: MutableSet<String>,
            traits: MutableSet<String>,
            enums: MutableSet<String>,
            classConsts: MutableMap<String, MutableMap<String, PhpCompileTimeValue>>
        ) {
            for (stmt in statements) {
                when (stmt) {
                    is PhpNamespaceStmt -> {
                        val nextNs = stmt.name?.trimStart('\\') ?: ""
                        visitStatements(stmt.statements, nextNs, funcs, classes, consts, traits, enums, classConsts)
                    }
                    is PhpFunctionDecl -> {
                        funcs.add(qualifyLower(namespace, stmt.name))
                    }
                    is PhpClassDecl -> {
                        stmt.name?.let {
                            val key = qualifyLower(namespace, it)
                            classes.add(key)
                            collectMemberClassConstants(key, stmt.members, classConsts)
                        }
                    }
                    is PhpInterfaceDecl -> {
                        val key = qualifyLower(namespace, stmt.name)
                        classes.add(key)
                        collectMemberClassConstants(key, stmt.members, classConsts)
                    }
                    is PhpTraitDecl -> {
                        val key = qualifyLower(namespace, stmt.name)
                        classes.add(key)
                        traits.add(key)
                    }
                    is PhpEnumDecl -> {
                        val key = qualifyLower(namespace, stmt.name)
                        classes.add(key)
                        enums.add(key)
                        collectMemberClassConstants(key, stmt.members, classConsts)
                    }
                    is PhpConstStmt -> {
                        for (entry in stmt.entries) {
                            consts.add(qualifyExact(namespace, entry.name))
                        }
                    }
                    is PhpBlockStmt -> visitStatements(stmt.statements, namespace, funcs, classes, consts, traits, enums, classConsts)
                    is PhpIfStmt -> {
                        visitStatements(stmt.thenStatements, namespace, funcs, classes, consts, traits, enums, classConsts)
                        for (ei in stmt.elseIfs) visitStatements(ei.statements, namespace, funcs, classes, consts, traits, enums, classConsts)
                        stmt.elseStatements?.let { visitStatements(it, namespace, funcs, classes, consts, traits, enums, classConsts) }
                    }
                    is PhpWhileStmt -> visitStatements(stmt.body, namespace, funcs, classes, consts, traits, enums, classConsts)
                    is PhpDoWhileStmt -> visitStatements(stmt.body, namespace, funcs, classes, consts, traits, enums, classConsts)
                    is PhpForStmt -> visitStatements(stmt.body, namespace, funcs, classes, consts, traits, enums, classConsts)
                    is PhpForeachStmt -> visitStatements(stmt.body, namespace, funcs, classes, consts, traits, enums, classConsts)
                    is PhpSwitchStmt -> for (c in stmt.cases) visitStatements(c.statements, namespace, funcs, classes, consts, traits, enums, classConsts)
                    is PhpTryStmt -> {
                        visitStatements(stmt.tryStatements, namespace, funcs, classes, consts, traits, enums, classConsts)
                        for (c in stmt.catches) visitStatements(c.body, namespace, funcs, classes, consts, traits, enums, classConsts)
                        stmt.finallyStatements?.let { visitStatements(it, namespace, funcs, classes, consts, traits, enums, classConsts) }
                    }
                    is PhpDeclareStmt -> stmt.body?.let { visitStatements(it, namespace, funcs, classes, consts, traits, enums, classConsts) }
                    is PhpExpressionStmt -> collectDefinesInExpression(stmt.expression, consts)
                    else -> Unit
                }
            }
        }

        private fun collectMemberClassConstants(
            classKey: String,
            members: List<PhpStatement>,
            classConsts: MutableMap<String, MutableMap<String, PhpCompileTimeValue>>
        ) {
            val map = classConsts.getOrPut(classKey) { LinkedHashMap() }
            for (m in members) {
                if (m is PhpClassConstDecl) {
                    for (entry in m.entries) {
                        val lit = extractLiteralConst(entry.value)
                        if (lit != null) {
                            map[entry.name] = lit
                        }
                    }
                }
            }
        }

        private fun extractLiteralConst(expr: PhpExpression): PhpCompileTimeValue? = when (expr) {
            is PhpNullLit -> PhpCompileTimeValue.NullVal
            is PhpBoolLit -> PhpCompileTimeValue.BoolVal(expr.value)
            is PhpIntLit -> PhpCompileTimeValue.IntVal(expr.value)
            is PhpFloatLit -> PhpCompileTimeValue.FloatVal(expr.value)
            is PhpStringLit -> PhpCompileTimeValue.StrVal(expr.value)
            else -> null
        }

        private fun collectDefinesInExpression(expr: PhpExpression, consts: MutableSet<String>) {
            val callee = (expr as? PhpCallExpr)?.callee as? PhpNameExpr
            if (expr is PhpCallExpr && callee != null) {
                val calleeName = callee.name.trimStart('\\').lowercase()
                if (calleeName == "define" && expr.arguments.isNotEmpty()) {
                    val arg0 = expr.arguments[0].value
                    if (arg0 is PhpStringLit) {
                        consts.add(PhpOptimizationContext.normalizeConstantName(arg0.value))
                    }
                }
            } else if (expr is PhpBinaryExpr) {
                collectDefinesInExpression(expr.left, consts)
                collectDefinesInExpression(expr.right, consts)
            }
        }

        fun qualifyLower(namespace: String, name: String): String {
            val ns = PhpOptimizationContext.normalizeSymbolName(namespace)
            val sym = PhpOptimizationContext.normalizeSymbolName(name)
            return if (ns.isEmpty()) sym else "$ns$$$sym"
        }

        fun qualifyExact(namespace: String, name: String): String {
            val cleanNs = namespace.trim('\\')
            val cleanName = name.trimStart('\\')
            val qualified = if (cleanNs.isEmpty()) cleanName else "$cleanNs\\$cleanName"
            return PhpOptimizationContext.normalizeConstantName(qualified)
        }
    }
}

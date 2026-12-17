package com.nexustools.kphp.compiler

import com.nexustools.jitdynamo.ir.DynamoAnnotation
import com.nexustools.jitdynamo.ir.DynamoBasicBlock
import com.nexustools.jitdynamo.ir.DynamoClassDecl
import com.nexustools.jitdynamo.ir.DynamoCmpPredicate
import com.nexustools.jitdynamo.ir.DynamoConstructorDecl
import com.nexustools.jitdynamo.ir.DynamoEnumDecl
import com.nexustools.jitdynamo.ir.DynamoEnumEntryDecl
import com.nexustools.jitdynamo.ir.DynamoFieldDecl
import com.nexustools.jitdynamo.ir.DynamoFormatTemplateDescriptor
import com.nexustools.jitdynamo.ir.DynamoFormatTemplateKind
import com.nexustools.jitdynamo.ir.DynamoFunctionDecl
import com.nexustools.jitdynamo.ir.DynamoInterfaceDecl
import com.nexustools.jitdynamo.ir.DynamoIrBuilder
import com.nexustools.jitdynamo.ir.DynamoIrVerifier
import com.nexustools.jitdynamo.ir.DynamoMethodDecl
import com.nexustools.jitdynamo.ir.DynamoModifier
import com.nexustools.jitdynamo.ir.DynamoModule
import com.nexustools.jitdynamo.ir.DynamoOpcode
import com.nexustools.jitdynamo.ir.DynamoParamDecl
import com.nexustools.jitdynamo.ir.DynamoPrecompiledArtifactDescriptor
import com.nexustools.jitdynamo.ir.DynamoSourceSpan
import com.nexustools.jitdynamo.ir.DynamoStackFrameDescriptor
import com.nexustools.jitdynamo.ir.DynamoType
import com.nexustools.jitdynamo.ir.DynamoVisibility
import com.nexustools.kphp.optimizer.PhpBuiltinOptFuns
import com.nexustools.kphp.optimizer.PhpDeclaredSymbolCollector
import com.nexustools.kphp.optimizer.PhpLinkedHelperUnit
import com.nexustools.kphp.optimizer.PhpLinkedProgram
import com.nexustools.kphp.parser.PhpSourceSpan
import com.nexustools.kphp.parser.ast.*
import com.nexustools.kphp.runtime.PhpIdentifiers

/**
 * Lowers Stage-1-optimized [PhpProgram]s and Stage-2-linked [PhpLinkedProgram]s into verified
 * [DynamoModule] IR supporting all PHP 7.4-8.5 control flow, operators, strings, arrays,
 * destructuring, functions, closures (`use (&$x)`), arrow functions, generators (`yield`/`yield from`),
 * direct PHP->JVM/Kotlin classes with bridged builtins & flattened traits, native `NEW_INSTANCE`/
 * `instanceof`/`catch`, precompiled constant pools, typed IR registers, and numeric-ID intrinsics.
 */
class PhpToDynamoIrLowerer(
    private val scopeAnalyzer: PhpScopeUsageAnalyzer = PhpScopeUsageAnalyzer(),
    private val verifier: DynamoIrVerifier = DynamoIrVerifier()
) {
    fun lowerProgram(
        program: PhpProgram,
        moduleName: String = "PhpScript",
        packageName: String = "com.nexustools.kphp.generated",
        strictTypesDefault: Boolean = false
    ): DynamoModule {
        val state = ModuleLoweringState(
            moduleName = moduleName,
            packageName = packageName,
            sourceFile = program.filePath,
            helperUnitIdsByPath = emptyMap(),
            strictTypesDefault = strictTypesDefault
        )
        val topInit = lowerTopLevelUnit(
            id = "__kphp_module_init",
            name = "__kphp_module_init",
            statements = program.statements,
            filePath = program.filePath,
            state = state
        )
        val module = DynamoModule(
            name = moduleName,
            packageName = packageName,
            sourceFile = program.filePath,
            classes = state.classes.toList(),
            interfaces = state.interfaces.toList(),
            enums = state.enums.toList(),
            functions = state.functions.toList(),
            topLevelInit = topInit,
            constants = state.constants.toMap(),
            exports = state.exports.toList(),
            formatTemplatePool = state.formatTemplates.toList(),
            byteBlobs = state.byteBlobs.toList(),
            precompiledArtifactPool = state.precompiledArtifacts.toList(),
            metadata = mapOf(
                "kphp.sourceFile" to program.filePath,
                "kphp.precompiledStringsCount" to state.precompiledStrings.size.toString()
            )
        )
        verifier.verifyModule(module)
        return module
    }

    fun lowerLinkedProgram(
        linked: PhpLinkedProgram,
        moduleName: String = "PhpScript",
        packageName: String = "com.nexustools.kphp.generated",
        strictTypesDefault: Boolean = false
    ): DynamoModule {
        val helperMap = LinkedHashMap<String, PhpLinkedHelperUnit>()
        for (unit in linked.helperUnits) {
            helperMap[normalizePathKey(unit.sourcePath)] = unit
        }
        val state = ModuleLoweringState(
            moduleName = moduleName,
            packageName = packageName,
            sourceFile = linked.entryFilePath,
            helperUnitIdsByPath = helperMap,
            strictTypesDefault = strictTypesDefault
        )
        val topInit = lowerTopLevelUnit(
            id = "__kphp_module_init",
            name = "__kphp_module_init",
            statements = linked.statements,
            filePath = linked.entryFilePath,
            state = state
        )
        for (unit in linked.helperUnits) {
            val unitFn = lowerTopLevelUnit(
                id = unit.id,
                name = unit.id,
                statements = unit.statements,
                filePath = unit.sourcePath,
                state = state
            )
            state.functions.add(unitFn)
        }
        val module = DynamoModule(
            name = moduleName,
            packageName = packageName,
            sourceFile = linked.entryFilePath,
            classes = state.classes.toList(),
            interfaces = state.interfaces.toList(),
            enums = state.enums.toList(),
            functions = state.functions.toList(),
            topLevelInit = topInit,
            constants = state.constants.toMap(),
            exports = state.exports.toList(),
            formatTemplatePool = state.formatTemplates.toList(),
            byteBlobs = state.byteBlobs.toList(),
            precompiledArtifactPool = state.precompiledArtifacts.toList(),
            metadata = mapOf(
                "kphp.sourceFile" to linked.entryFilePath,
                "kphp.closedWorld" to linked.report.isClosedWorld.toString(),
                "kphp.loadedFilesCount" to linked.report.loadedFiles.size.toString(),
                "kphp.precompiledStringsCount" to state.precompiledStrings.size.toString()
            )
        )
        verifier.verifyModule(module)
        return module
    }

    private class ModuleLoweringState(
        val moduleName: String,
        val packageName: String,
        val sourceFile: String,
        val helperUnitIdsByPath: Map<String, PhpLinkedHelperUnit>,
        val strictTypesDefault: Boolean
    ) {
        val classes = mutableListOf<DynamoClassDecl>()
        val interfaces = mutableListOf<DynamoInterfaceDecl>()
        val enums = mutableListOf<DynamoEnumDecl>()
        val functions = mutableListOf<DynamoFunctionDecl>()
        val constants = LinkedHashMap<String, Any?>()
        val exports = mutableListOf<String>()

        val userFunctionsByFqn = LinkedHashMap<String, Triple<String, PhpFunctionDecl, PhpScopeUsageReport>>()
        val declaredInterfaceNames = HashSet<String>()
        val declaredClassNames = HashSet<String>()
        val declaredInterfacesByCanonical = LinkedHashMap<String, PhpInterfaceDecl>()
        val declaredTraitsByCanonical = LinkedHashMap<String, PhpTraitDecl>()
        val declaredTraitsNamespaceByCanonical = LinkedHashMap<String, String>()
        val declaredClassesByCanonical = LinkedHashMap<String, PhpClassDecl>()
        val declaredClassFqnByCanonical = LinkedHashMap<String, String>()
        val declaredInterfaceFqnByCanonical = LinkedHashMap<String, String>()
        val declaredEnumFqnByCanonical = LinkedHashMap<String, String>()
        val classesWithZeroArgCtor = HashSet<String>()
        val deoptFunctionIds = HashSet<String>()

        val precompiledStrings = LinkedHashMap<String, Int>()
        val formatTemplates = LinkedHashSet<DynamoFormatTemplateDescriptor>()
        val precompiledArtifacts = LinkedHashSet<DynamoPrecompiledArtifactDescriptor>()
        val byteBlobs = mutableListOf<ByteArray>()
        val typeSpecPool = KphpTypeSpecPool()
        val synthesizedBuiltinInterfaces = HashSet<String>()

        var nextId = 0
        fun freshId(prefix: String): String = "${prefix}_${nextId++}"

        fun recordPrecompiledString(s: String): Int =
            precompiledStrings.getOrPut(s) { precompiledStrings.size }
    }

    private data class LoopContext(
        val breakBlock: Int,
        val continueBlock: Int,
        val finallyDepth: Int
    )

    private data class FinallyEntry(
        val statements: List<PhpStatement>,
        val finallyBlock: Int,
        val kindReg: Int,
        val valReg: Int,
        val afterBlock: Int
    )

    private class FnLoweringContext(
        val builder: DynamoIrBuilder,
        val moduleState: ModuleLoweringState,
        val isTopLevel: Boolean,
        val report: PhpScopeUsageReport,
        var namespace: String = "",
        val currentClassName: String? = null,
        val currentTraitName: String? = null,
        val isStaticMethod: Boolean = false,
        val useClassAliases: MutableMap<String, String> = HashMap(),
        val useFunctionAliases: MutableMap<String, String> = HashMap(),
        val useConstAliases: MutableMap<String, String> = HashMap(),
        val localValRegs: MutableMap<String, Int> = LinkedHashMap(),
        val localCellRegs: MutableMap<String, Int> = LinkedHashMap(),
        val labelBlocks: MutableMap<String, Int> = LinkedHashMap(),
        val loopStack: MutableList<LoopContext> = mutableListOf(),
        val finallyStack: MutableList<FinallyEntry> = mutableListOf(),
        val hoistedFns: HashSet<PhpFunctionDecl> = HashSet(),
        val hoistedClasses: HashSet<PhpClassDecl> = HashSet(),
        val hoistedInterfaces: HashSet<PhpInterfaceDecl> = HashSet(),
        val hoistedTraits: HashSet<PhpTraitDecl> = HashSet(),
        val hoistedEnums: HashSet<PhpEnumDecl> = HashSet(),
        val localRegTypes: MutableMap<String, DynamoType> = LinkedHashMap(),
        val regScalarTypes: MutableMap<Int, DynamoType> = HashMap(),
        var thisReg: Int = -1,
        var generatorMode: Boolean = false,
        var genIdReg: Int = -1,
        var genStateReg: Int = -1,
        var genSentReg: Int = -1,
        var genThrownReg: Int = -1,
        val yieldResumeBlocks: MutableList<Pair<Int, Int>> = mutableListOf()
    ) {
        fun copyAliases(): Triple<MutableMap<String, String>, MutableMap<String, String>, MutableMap<String, String>> =
            Triple(HashMap(useClassAliases), HashMap(useFunctionAliases), HashMap(useConstAliases))

        fun qualify(raw: String): String {
            val clean = raw.removePrefix("\\")
            return if (namespace.isEmpty()) clean else "$namespace\\$clean"
        }

        fun resolveClassName(
            raw: String,
            isFullyQualified: Boolean = false,
            isRelativeNamespace: Boolean = false
        ): String {
            val clean = raw.removePrefix("\\")
            val lower = clean.lowercase()
            if (lower == "self" || lower == "static" || lower == "parent") return clean
            if (isFullyQualified || raw.startsWith("\\")) return clean
            if (isRelativeNamespace) return qualify(clean)
            val head = clean.substringBefore('\\').lowercase()
            val alias = useClassAliases[head]
            if (alias != null) {
                return if (clean.contains('\\')) "$alias\\${clean.substringAfter('\\')}" else alias
            }
            return qualify(clean)
        }

        fun resolveClassName(expr: PhpNameExpr): String =
            resolveClassName(expr.name, expr.isFullyQualified, expr.isRelativeNamespace)

        fun resolveClassName(node: PhpNamedTypeNode): String =
            resolveClassName(node.name, node.isFullyQualified, node.isRelativeNamespace)

        fun resolveFunctionName(expr: PhpNameExpr): String {
            val clean = expr.name.removePrefix("\\")
            if (expr.isFullyQualified) return clean
            if (expr.isRelativeNamespace) return qualify(clean)
            if (clean.contains('\\')) {
                val head = clean.substringBefore('\\').lowercase()
                val alias = useClassAliases[head]
                return if (alias != null) "$alias\\${clean.substringAfter('\\')}" else qualify(clean)
            }
            val alias = useFunctionAliases[clean.lowercase()]
            if (alias != null) return alias
            if (namespace.isNotEmpty()) {
                val nsFqn = "$namespace\\$clean".lowercase()
                if (nsFqn in moduleState.userFunctionsByFqn) return "$namespace\\$clean"
            }
            return clean
        }

        fun resolveConstNames(expr: PhpNameExpr): Pair<String, String> {
            val clean = expr.name.removePrefix("\\")
            if (expr.isFullyQualified) return PhpIdentifiers.normalizeConstantName(clean) to ""
            if (expr.isRelativeNamespace) return PhpIdentifiers.normalizeConstantName(qualify(clean)) to ""
            val alias = useConstAliases[clean]
            if (alias != null) return PhpIdentifiers.normalizeConstantName(alias) to ""
            return if (namespace.isNotEmpty()) {
                PhpIdentifiers.normalizeConstantName(qualify(clean)) to PhpIdentifiers.normalizeConstantName(clean)
            } else {
                PhpIdentifiers.normalizeConstantName(clean) to ""
            }
        }
    }

    private fun lowerTopLevelUnit(
        id: String,
        name: String,
        statements: List<PhpStatement>,
        filePath: String,
        state: ModuleLoweringState
    ): DynamoFunctionDecl {
        val report = scopeAnalyzer.analyzeStatements(statements)
        val builder = DynamoIrBuilder(
            id = id,
            name = name,
            params = emptyList(),
            returnType = DynamoType.Dynamic,
            sourceSpan = toDynamoSpan(PhpSourceSpan(filePath))
        )
        builder.frameDescriptor = DynamoStackFrameDescriptor(
            canonicalId = id,
            originalFunctionName = name,
            sourceFile = filePath,
            isStatic = true,
            callKind = "script"
        )
        builder.createBlock("entry")
        val ctx = FnLoweringContext(
            builder = builder,
            moduleState = state,
            isTopLevel = true,
            report = report
        )
        preallocateLabels(statements, ctx)
        preScanDeclarations(statements, "", state)
        if (state.strictTypesDefault) {
            emitIntrinsicOp(ctx, KphpIntrinsicOp.DECLARE_STRICT, listOf(emitConstBool(ctx, true)))
        }

        // First pass: register hoisted top-level interfaces, traits, classes, enums, and functions
        emitHoistedTopLevelDeclarations(statements, "", ctx)

        // Second pass: lower executable statements (including HTML/const echo coalescing)
        lowerStatements(statements, ctx)

        if (!builder.blockHasTerminator()) {
            val rNull = emitConstNull(ctx)
            builder.ret(rNull)
        }
        return builder.build()
    }

    private fun preScanDeclarations(
        statements: List<PhpStatement>,
        namespace: String,
        state: ModuleLoweringState
    ) {
        for (stmt in statements) {
            when (stmt) {
                is PhpNamespaceStmt -> {
                    val nextNs = stmt.name?.removePrefix("\\") ?: ""
                    preScanDeclarations(stmt.statements, nextNs, state)
                }
                is PhpInterfaceDecl -> {
                    val fqn = if (namespace.isEmpty()) stmt.name else "$namespace\\${stmt.name}"
                    val canon = PhpIdentifiers.normalizeRegistryName(fqn)
                    state.declaredInterfaceNames.add(fqn)
                    state.declaredInterfaceFqnByCanonical[canon] = fqn
                    state.declaredInterfacesByCanonical[canon] = stmt
                }
                is PhpTraitDecl -> {
                    val fqn = if (namespace.isEmpty()) stmt.name else "$namespace\\${stmt.name}"
                    val canon = PhpIdentifiers.normalizeRegistryName(fqn)
                    state.declaredTraitsByCanonical[canon] = stmt
                    state.declaredTraitsNamespaceByCanonical[canon] = namespace
                }
                is PhpClassDecl -> {
                    val raw = stmt.name ?: continue
                    val fqn = if (namespace.isEmpty()) raw else "$namespace\\$raw"
                    val canon = PhpIdentifiers.normalizeRegistryName(fqn)
                    state.declaredClassNames.add(fqn)
                    state.declaredClassFqnByCanonical[canon] = fqn
                    state.declaredClassesByCanonical[canon] = stmt
                    state.classesWithZeroArgCtor.add(fqn)
                }
                is PhpEnumDecl -> {
                    val fqn = if (namespace.isEmpty()) stmt.name else "$namespace\\${stmt.name}"
                    val canon = PhpIdentifiers.normalizeRegistryName(fqn)
                    state.declaredEnumFqnByCanonical[canon] = fqn
                }
                else -> Unit
            }
        }
    }

    private fun emitHoistedTopLevelDeclarations(
        statements: List<PhpStatement>,
        namespace: String,
        ctx: FnLoweringContext
    ) {
        val prevNs = ctx.namespace
        ctx.namespace = namespace
        for (stmt in statements) {
            when (stmt) {
                is PhpUseStmt -> recordUseAliases(stmt, ctx)
                is PhpNamespaceStmt -> {
                    val nextNs = stmt.name?.removePrefix("\\") ?: ""
                    emitHoistedTopLevelDeclarations(stmt.statements, nextNs, ctx)
                }
                is PhpInterfaceDecl -> {
                    ctx.hoistedInterfaces.add(stmt)
                    lowerInterfaceDecl(stmt, ctx)
                }
                is PhpTraitDecl -> {
                    ctx.hoistedTraits.add(stmt)
                    lowerTraitDecl(stmt, ctx)
                }
                is PhpClassDecl -> {
                    ctx.hoistedClasses.add(stmt)
                    lowerClassDecl(stmt, ctx)
                }
                is PhpEnumDecl -> {
                    ctx.hoistedEnums.add(stmt)
                    lowerEnumDecl(stmt, ctx)
                }
                is PhpFunctionDecl -> {
                    ctx.hoistedFns.add(stmt)
                    lowerFunctionDecl(stmt, ctx, addToModule = true)
                }
                else -> Unit
            }
        }
        ctx.namespace = prevNs
    }

    private fun preallocateLabels(statements: List<PhpStatement>, ctx: FnLoweringContext) {
        for (stmt in statements) {
            when (stmt) {
                is PhpLabelStmt -> ctx.labelBlocks.getOrPut(stmt.label) {
                    ctx.builder.createBlock("label_${stmt.label}")
                }
                is PhpBlockStmt -> preallocateLabels(stmt.statements, ctx)
                is PhpNamespaceStmt -> preallocateLabels(stmt.statements, ctx)
                is PhpDeclareStmt -> stmt.body?.let { preallocateLabels(it, ctx) }
                is PhpIfStmt -> {
                    preallocateLabels(stmt.thenStatements, ctx)
                    stmt.elseIfs.forEach { preallocateLabels(it.statements, ctx) }
                    stmt.elseStatements?.let { preallocateLabels(it, ctx) }
                }
                is PhpWhileStmt -> preallocateLabels(stmt.body, ctx)
                is PhpDoWhileStmt -> preallocateLabels(stmt.body, ctx)
                is PhpForStmt -> preallocateLabels(stmt.body, ctx)
                is PhpForeachStmt -> preallocateLabels(stmt.body, ctx)
                is PhpSwitchStmt -> stmt.cases.forEach { preallocateLabels(it.statements, ctx) }
                is PhpTryStmt -> {
                    preallocateLabels(stmt.tryStatements, ctx)
                    stmt.catches.forEach { preallocateLabels(it.body, ctx) }
                    stmt.finallyStatements?.let { preallocateLabels(it, ctx) }
                }
                else -> Unit
            }
        }
    }

    private fun lowerStatements(statements: List<PhpStatement>, ctx: FnLoweringContext) {
        val sb = StringBuilder()
        var pendingLine = -1

        fun flushCoalescedOutput() {
            if (sb.isEmpty()) return
            val text = sb.toString()
            sb.setLength(0)
            ctx.moduleState.recordPrecompiledString(text)
            val bytes = text.encodeToByteArray()
            ctx.moduleState.byteBlobs.add(bytes)
            val bytesReg = ctx.builder.allocReg(DynamoType.Dynamic)
            ctx.builder.constBytes(bytesReg, bytes, pendingLine)
            emitIntrinsicOp(ctx, KphpIntrinsicOp.ECHO_BYTES, listOf(bytesReg), pendingLine)
            pendingLine = -1
        }

        for (stmt in statements) {
            if (ctx.builder.blockHasTerminator()) {
                flushCoalescedOutput()
                if (stmt is PhpLabelStmt) {
                    val lblBlock = ctx.labelBlocks.getValue(stmt.label)
                    ctx.builder.switchToBlock(lblBlock)
                }
                continue
            }
            when (stmt) {
                is PhpInlineHtmlStmt -> {
                    if (stmt.html.isNotEmpty()) {
                        if (pendingLine < 0) pendingLine = stmt.span.startLine
                        sb.append(stmt.html)
                    }
                    continue
                }
                is PhpEchoStmt -> {
                    val constText = extractConstEchoTextOrNull(stmt.expressions)
                    if (constText != null) {
                        if (constText.isNotEmpty()) {
                            if (pendingLine < 0) pendingLine = stmt.span.startLine
                            sb.append(constText)
                        }
                        continue
                    }
                    flushCoalescedOutput()
                    lowerStatement(stmt, ctx)
                }
                else -> {
                    flushCoalescedOutput()
                    lowerStatement(stmt, ctx)
                }
            }
        }
        flushCoalescedOutput()
    }

    private fun extractConstEchoTextOrNull(expressions: List<PhpExpression>): String? {
        val out = StringBuilder()
        for (expr in expressions) {
            val s = extractConstScalarString(expr) ?: return null
            out.append(s)
        }
        return out.toString()
    }

    private fun extractConstScalarString(expr: PhpExpression): String? = when (expr) {
        is PhpStringLit -> expr.value
        is PhpIntLit -> expr.value.toString()
        is PhpFloatLit -> expr.value.toString()
        is PhpBoolLit -> if (expr.value) "1" else ""
        is PhpNullLit -> ""
        is PhpBinaryExpr -> {
            if (expr.operator == ".") {
                val l = extractConstScalarString(expr.left) ?: return null
                val r = extractConstScalarString(expr.right) ?: return null
                l + r
            } else {
                null
            }
        }
        else -> null
    }

    private fun lowerStatement(stmt: PhpStatement, ctx: FnLoweringContext) {
        val b = ctx.builder
        val line = stmt.span.startLine
        when (stmt) {
            is PhpNamespaceStmt -> {
                val prevNs = ctx.namespace
                val (cA, fA, kA) = ctx.copyAliases()
                ctx.namespace = stmt.name?.removePrefix("\\") ?: ""
                ctx.useClassAliases.clear()
                ctx.useFunctionAliases.clear()
                ctx.useConstAliases.clear()
                lowerStatements(stmt.statements, ctx)
                ctx.namespace = prevNs
                ctx.useClassAliases.clear(); ctx.useClassAliases.putAll(cA)
                ctx.useFunctionAliases.clear(); ctx.useFunctionAliases.putAll(fA)
                ctx.useConstAliases.clear(); ctx.useConstAliases.putAll(kA)
            }
            is PhpUseStmt -> recordUseAliases(stmt, ctx)
            is PhpDeclareStmt -> {
                for (d in stmt.directives) {
                    if (d.key.equals("strict_types", ignoreCase = true)) {
                        val vReg = lowerExpr(d.value, ctx)
                        val isStrict = isTruthyValueReg(ctx, vReg)
                        emitIntrinsic(ctx, "__kphp_declare_strict", listOf(isStrict), line)
                    }
                }
                stmt.body?.let { lowerStatements(it, ctx) }
            }
            is PhpBlockStmt -> lowerStatements(stmt.statements, ctx)
            is PhpInlineHtmlStmt -> {
                if (stmt.html.isNotEmpty()) {
                    val sReg = emitConstStr(ctx, stmt.html, line)
                    emitIntrinsic(ctx, "__kphp_echo", listOf(sReg), line)
                }
            }
            is PhpEchoStmt -> {
                val regs = stmt.expressions.map { lowerExpr(it, ctx) }
                emitIntrinsic(ctx, "__kphp_echo", regs, line)
            }
            is PhpExpressionStmt -> {
                lowerExpr(stmt.expression, ctx)
            }
            is PhpConstStmt -> {
                for (entry in stmt.entries) {
                    val fqn = ctx.qualify(entry.name)
                    val vReg = lowerExpr(entry.value, ctx)
                    val nameReg = emitConstStr(ctx, fqn, line)
                    emitIntrinsic(ctx, "__kphp_define_const", listOf(nameReg, vReg), line)
                    extractLiteralConstant(entry.value)?.let { ctx.moduleState.constants[fqn] = it }
                }
            }
            is PhpFunctionDecl -> {
                if (stmt !in ctx.hoistedFns) {
                    lowerFunctionDecl(stmt, ctx, addToModule = true)
                }
            }
            is PhpInterfaceDecl -> {
                if (stmt !in ctx.hoistedInterfaces) {
                    lowerInterfaceDecl(stmt, ctx)
                }
            }
            is PhpTraitDecl -> {
                if (stmt !in ctx.hoistedTraits) {
                    lowerTraitDecl(stmt, ctx)
                }
            }
            is PhpClassDecl -> {
                if (stmt !in ctx.hoistedClasses) {
                    lowerClassDecl(stmt, ctx)
                }
            }
            is PhpEnumDecl -> {
                if (stmt !in ctx.hoistedEnums) {
                    lowerEnumDecl(stmt, ctx)
                }
            }
            is PhpReturnStmt -> {
                val retReg = stmt.expression?.let { lowerExpr(it, ctx) } ?: emitConstNull(ctx, line)
                emitReturnWithCleanup(ctx, retReg, line)
            }
            is PhpThrowStmt -> {
                val exReg = lowerExpr(stmt.expression, ctx)
                b.throwEx(exReg, line)
            }
            is PhpIfStmt -> lowerIfStmt(stmt, ctx)
            is PhpWhileStmt -> lowerWhileStmt(stmt, ctx)
            is PhpDoWhileStmt -> lowerDoWhileStmt(stmt, ctx)
            is PhpForStmt -> lowerForStmt(stmt, ctx)
            is PhpForeachStmt -> lowerForeachStmt(stmt, ctx)
            is PhpSwitchStmt -> lowerSwitchStmt(stmt, ctx)
            is PhpTryStmt -> lowerTryStmt(stmt, ctx)
            is PhpBreakStmt -> lowerBreakOrContinue(stmt.level, isBreak = true, ctx = ctx, line = line)
            is PhpContinueStmt -> lowerBreakOrContinue(stmt.level, isBreak = false, ctx = ctx, line = line)
            is PhpGotoStmt -> {
                val targetBlock = ctx.labelBlocks[stmt.label]
                    ?: throw IllegalStateException("Undefined goto label '${stmt.label}'")
                b.jump(targetBlock, line)
            }
            is PhpLabelStmt -> {
                val lblBlock = ctx.labelBlocks.getValue(stmt.label)
                if (b.currentBlock() != lblBlock && !b.blockHasTerminator()) {
                    b.jump(lblBlock, line)
                }
                b.switchToBlock(lblBlock)
            }
            is PhpGlobalStmt -> {
                if (!ctx.isTopLevel) {
                    for (v in stmt.variables) {
                        val varNameReg = when (v) {
                            is PhpVariableExpr -> emitConstStr(ctx, v.name, line)
                            is PhpVariableVariableExpr -> lowerExpr(v.nameExpression, ctx)
                            else -> continue
                        }
                        val cellReg = emitIntrinsic(ctx, "__kphp_bind_global", listOf(varNameReg), line)
                        if (v is PhpVariableExpr && !ctx.report.deoptRequired) {
                            ctx.localCellRegs[v.name] = cellReg
                        }
                    }
                }
            }
            is PhpStaticVarStmt -> {
                val scopeKey = "${ctx.builder.id}@${stmt.span.startLine}"
                for (entry in stmt.entries) {
                    val defReg = entry.defaultValue?.let { lowerExpr(it, ctx) } ?: emitConstNull(ctx, line)
                    val cellReg = emitIntrinsic(
                        ctx,
                        "__kphp_init_static",
                        listOf(emitConstStr(ctx, scopeKey, line), emitConstStr(ctx, entry.name, line), defReg),
                        line
                    )
                    if (!ctx.isTopLevel && !ctx.report.deoptRequired) {
                        ctx.localCellRegs[entry.name] = cellReg
                    } else if (!ctx.isTopLevel) {
                        emitIntrinsic(ctx, "__kphp_bind_param", listOf(emitConstStr(ctx, entry.name, line), cellReg, emitConstBool(ctx, true, line)), line)
                    } else {
                        emitIntrinsic(ctx, "__kphp_set_var_ref", listOf(emitConstStr(ctx, entry.name, line), cellReg), line)
                    }
                }
            }
            is PhpUnsetStmt -> {
                for (target in stmt.variables) {
                    lowerUnsetTarget(target, ctx, line)
                }
            }
            is PhpHaltCompilerStmt -> {
                val rNull = emitConstNull(ctx, line)
                emitReturnWithCleanup(ctx, rNull, line)
            }
            is PhpClassConstDecl,
            is PhpEnumCaseDecl,
            is PhpMethodDecl,
            is PhpPropertyDecl,
            is PhpTraitUseStmt -> Unit
        }
    }

    private fun lowerIfStmt(stmt: PhpIfStmt, ctx: FnLoweringContext) {
        val b = ctx.builder
        val line = stmt.span.startLine
        val mergeBlock = b.createBlock("if_end")

        val condReg = lowerExpr(stmt.condition, ctx)
        val thenBlock = b.createBlock("if_then")
        val nextCheckBlock = b.createBlock("if_next")
        b.branchIfFalse(condReg, nextCheckBlock, thenBlock, line)

        b.switchToBlock(thenBlock)
        lowerStatements(stmt.thenStatements, ctx)
        if (!b.blockHasTerminator()) b.jump(mergeBlock, line)

        b.switchToBlock(nextCheckBlock)
        for ((idx, ei) in stmt.elseIfs.withIndex()) {
            val eiCond = lowerExpr(ei.condition, ctx)
            val eiThen = b.createBlock("elseif_then_$idx")
            val eiNext = b.createBlock("elseif_next_$idx")
            b.branchIfFalse(eiCond, eiNext, eiThen, ei.span.startLine)

            b.switchToBlock(eiThen)
            lowerStatements(ei.statements, ctx)
            if (!b.blockHasTerminator()) b.jump(mergeBlock, ei.span.startLine)

            b.switchToBlock(eiNext)
        }
        if (stmt.elseStatements != null) {
            lowerStatements(stmt.elseStatements!!, ctx)
        }
        if (!b.blockHasTerminator()) b.jump(mergeBlock, line)
        b.switchToBlock(mergeBlock)
    }

    private fun lowerWhileStmt(stmt: PhpWhileStmt, ctx: FnLoweringContext) {
        val b = ctx.builder
        val line = stmt.span.startLine
        val condBlock = b.createBlock("while_cond")
        val bodyBlock = b.createBlock("while_body")
        val endBlock = b.createBlock("while_end")

        b.jump(condBlock, line)
        b.switchToBlock(condBlock)
        val condReg = lowerExpr(stmt.condition, ctx)
        b.branchIfFalse(condReg, endBlock, bodyBlock, line)

        ctx.loopStack.add(LoopContext(breakBlock = endBlock, continueBlock = condBlock, finallyDepth = ctx.finallyStack.size))
        b.switchToBlock(bodyBlock)
        lowerStatements(stmt.body, ctx)
        if (!b.blockHasTerminator()) b.jump(condBlock, line)
        ctx.loopStack.removeAt(ctx.loopStack.lastIndex)

        b.switchToBlock(endBlock)
    }

    private fun lowerDoWhileStmt(stmt: PhpDoWhileStmt, ctx: FnLoweringContext) {
        val b = ctx.builder
        val line = stmt.span.startLine
        val bodyBlock = b.createBlock("dowhile_body")
        val condBlock = b.createBlock("dowhile_cond")
        val endBlock = b.createBlock("dowhile_end")

        b.jump(bodyBlock, line)
        ctx.loopStack.add(LoopContext(breakBlock = endBlock, continueBlock = condBlock, finallyDepth = ctx.finallyStack.size))
        b.switchToBlock(bodyBlock)
        lowerStatements(stmt.body, ctx)
        if (!b.blockHasTerminator()) b.jump(condBlock, line)
        ctx.loopStack.removeAt(ctx.loopStack.lastIndex)

        b.switchToBlock(condBlock)
        val condReg = lowerExpr(stmt.condition, ctx)
        b.branchIfTrue(condReg, bodyBlock, endBlock, line)

        b.switchToBlock(endBlock)
    }

    private fun lowerForStmt(stmt: PhpForStmt, ctx: FnLoweringContext) {
        val b = ctx.builder
        val line = stmt.span.startLine
        for (initExpr in stmt.init) {
            lowerExpr(initExpr, ctx)
        }
        val condBlock = b.createBlock("for_cond")
        val bodyBlock = b.createBlock("for_body")
        val updateBlock = b.createBlock("for_update")
        val endBlock = b.createBlock("for_end")

        b.jump(condBlock, line)
        b.switchToBlock(condBlock)
        if (stmt.condition.isEmpty()) {
            b.jump(bodyBlock, line)
        } else {
            var lastCond = -1
            for (c in stmt.condition) {
                lastCond = lowerExpr(c, ctx)
            }
            b.branchIfFalse(lastCond, endBlock, bodyBlock, line)
        }

        ctx.loopStack.add(LoopContext(breakBlock = endBlock, continueBlock = updateBlock, finallyDepth = ctx.finallyStack.size))
        b.switchToBlock(bodyBlock)
        lowerStatements(stmt.body, ctx)
        if (!b.blockHasTerminator()) b.jump(updateBlock, line)
        ctx.loopStack.removeAt(ctx.loopStack.lastIndex)

        b.switchToBlock(updateBlock)
        for (u in stmt.update) {
            lowerExpr(u, ctx)
        }
        if (!b.blockHasTerminator()) b.jump(condBlock, line)

        b.switchToBlock(endBlock)
    }

    private fun lowerForeachStmt(stmt: PhpForeachStmt, ctx: FnLoweringContext) {
        val b = ctx.builder
        val line = stmt.span.startLine
        val iterableReg = lowerExpr(stmt.iterable, ctx)
        val entriesInit = emitIntrinsic(
            ctx,
            "__kphp_foreach_entries",
            listOf(iterableReg, emitConstBool(ctx, stmt.byRef, line)),
            line
        )
        val sizeInit = emitIntrinsic(ctx, "__kphp_foreach_size", listOf(entriesInit), line)
        val uid = ctx.moduleState.nextId++
        val entriesName = "__kphp_fe_ent_$uid"
        val sizeName = "__kphp_fe_sz_$uid"
        val idxName = "__kphp_fe_idx_$uid"
        val entriesReg = allocateTempOrStateSlot(ctx, entriesName, entriesInit, line)
        val sizeReg = allocateTempOrStateSlot(ctx, sizeName, sizeInit, line)
        val idxReg = allocateTempOrStateSlot(ctx, idxName, emitConstI64(ctx, 0L, line), line)

        val condBlock = b.createBlock("foreach_cond")
        val bodyBlock = b.createBlock("foreach_body")
        val stepBlock = b.createBlock("foreach_step")
        val endBlock = b.createBlock("foreach_end")

        b.jump(condBlock, line)
        b.switchToBlock(condBlock)
        val curIdx = readTempOrStateSlot(ctx, idxName, idxReg, line)
        val curSize = readTempOrStateSlot(ctx, sizeName, sizeReg, line)
        val hasMoreReg = b.allocReg(DynamoType.Dynamic)
        b.dynBinary(DynamoOpcode.DYN_LT, hasMoreReg, curIdx, curSize, line)
        b.branchIfFalse(hasMoreReg, endBlock, bodyBlock, line)

        b.switchToBlock(bodyBlock)
        val curIdxBody = readTempOrStateSlot(ctx, idxName, idxReg, line)
        val curEntriesBody = readTempOrStateSlot(ctx, entriesName, entriesReg, line)
        val valReg = emitIntrinsic(ctx, "__kphp_foreach_val", listOf(curEntriesBody, curIdxBody), line)
        if (stmt.keyVar != null) {
            val keyReg = emitIntrinsic(ctx, "__kphp_foreach_key", listOf(curEntriesBody, curIdxBody), line)
            assignTarget(stmt.keyVar!!, keyReg, byRef = false, ctx = ctx, line = line)
        }
        assignTarget(stmt.valueVar, valReg, byRef = stmt.byRef, ctx = ctx, line = line)

        ctx.loopStack.add(LoopContext(breakBlock = endBlock, continueBlock = stepBlock, finallyDepth = ctx.finallyStack.size))
        lowerStatements(stmt.body, ctx)
        if (!b.blockHasTerminator()) b.jump(stepBlock, line)
        ctx.loopStack.removeAt(ctx.loopStack.lastIndex)

        b.switchToBlock(stepBlock)
        val oneReg = emitConstI64(ctx, 1L, line)
        val prevIdx = readTempOrStateSlot(ctx, idxName, idxReg, line)
        val nextIdx = b.allocReg(DynamoType.Dynamic)
        b.dynBinary(DynamoOpcode.DYN_ADD, nextIdx, prevIdx, oneReg, line)
        writeTempOrStateSlot(ctx, idxName, idxReg, nextIdx, line)
        b.jump(condBlock, line)

        b.switchToBlock(endBlock)
    }

    private fun lowerSwitchStmt(stmt: PhpSwitchStmt, ctx: FnLoweringContext) {
        val b = ctx.builder
        val line = stmt.span.startLine
        val subjReg = lowerExpr(stmt.subject, ctx)
        val endBlock = b.createBlock("switch_end")
        val caseBodyBlocks = stmt.cases.mapIndexed { idx, _ -> b.createBlock("sw_case_$idx") }
        val defaultIdx = stmt.cases.indexOfFirst { it.condition == null }

        val intCases = mutableListOf<Pair<Long, Int>>()
        var allConstInts = stmt.cases.any { it.condition != null }
        for ((idx, c) in stmt.cases.withIndex()) {
            val cond = c.condition ?: continue
            if (cond is PhpIntLit) {
                intCases.add(cond.value to caseBodyBlocks[idx])
            } else {
                allConstInts = false
                break
            }
        }
        if (allConstInts && intCases.size >= 2 && ctx.regScalarTypes[subjReg] == DynamoType.I64) {
            val defaultTarget = if (defaultIdx >= 0) caseBodyBlocks[defaultIdx] else endBlock
            val dedup = LinkedHashMap<Long, Int>()
            for ((k, blk) in intCases) {
                if (k !in dedup) dedup[k] = blk
            }
            b.switchTable(
                scrutineeReg = subjReg,
                keys = dedup.keys.toLongArray(),
                targets = dedup.values.toIntArray(),
                defaultBlock = defaultTarget,
                line = line
            )
        } else {
            for ((idx, c) in stmt.cases.withIndex()) {
                val condExpr = c.condition ?: continue
                val cValReg = lowerExpr(condExpr, ctx)
                val eqReg = b.allocReg(DynamoType.Dynamic)
                b.dynBinary(DynamoOpcode.DYN_EQ, eqReg, subjReg, cValReg, c.span.startLine)
                val nextCaseCheck = b.createBlock("sw_chk_$idx")
                b.branchIfTrue(eqReg, caseBodyBlocks[idx], nextCaseCheck, c.span.startLine)
                b.switchToBlock(nextCaseCheck)
            }
            if (defaultIdx >= 0) {
                b.jump(caseBodyBlocks[defaultIdx], line)
            } else {
                b.jump(endBlock, line)
            }
        }

        ctx.loopStack.add(LoopContext(breakBlock = endBlock, continueBlock = endBlock, finallyDepth = ctx.finallyStack.size))
        for ((idx, c) in stmt.cases.withIndex()) {
            b.switchToBlock(caseBodyBlocks[idx])
            lowerStatements(c.statements, ctx)
            if (!b.blockHasTerminator()) {
                val nextTarget = caseBodyBlocks.getOrNull(idx + 1) ?: endBlock
                b.jump(nextTarget, c.span.startLine)
            }
        }
        ctx.loopStack.removeAt(ctx.loopStack.lastIndex)
        b.switchToBlock(endBlock)
    }

    private fun lowerTryStmt(stmt: PhpTryStmt, ctx: FnLoweringContext) {
        val b = ctx.builder
        val line = stmt.span.startLine
        val hasFinally = stmt.finallyStatements != null
        val afterBlock = b.createBlock("try_after")

        var finallyKindReg = -1
        var finallyValReg = -1
        var finallyBlock = -1
        var finallyExcCatchBlock = -1

        if (hasFinally) {
            finallyKindReg = b.allocReg(DynamoType.Dynamic)
            finallyValReg = b.allocReg(DynamoType.Dynamic)
            b.constI64(finallyKindReg, 0L, line)
            b.constNull(finallyValReg, line)
            finallyBlock = b.createBlock("finally_body")
            finallyExcCatchBlock = b.createBlock("finally_exc_catch")
            ctx.finallyStack.add(
                FinallyEntry(
                    statements = stmt.finallyStatements!!,
                    finallyBlock = finallyBlock,
                    kindReg = finallyKindReg,
                    valReg = finallyValReg,
                    afterBlock = afterBlock
                )
            )
        }

        val savedScopeDepthReg = emitIntrinsic(ctx, "__kphp_scope_depth", emptyList(), line)
        val tryStartBlock = b.createBlock("try_start")
        b.jump(tryStartBlock, line)
        b.switchToBlock(tryStartBlock)
        lowerStatements(stmt.tryStatements, ctx)
        val tryEndBlock = b.blockCount - 1
        if (!b.blockHasTerminator()) {
            if (hasFinally) {
                b.constI64(finallyKindReg, 0L, line)
                b.jump(finallyBlock, line)
            } else {
                b.jump(afterBlock, line)
            }
        }

        // Lower catch blocks AFTER tryEndBlock so tryStartBlock..tryEndBlock never overlaps catches
        var catchEndBlock = tryEndBlock
        for ((idx, catchClause) in stmt.catches.withIndex()) {
            val catchBlock = b.createBlock("catch_$idx")
            val excReg = b.allocReg(DynamoType.Dynamic)
            val typeFqn = if (catchClause.types.size == 1) {
                val raw = formatTypeNodeName(catchClause.types[0], ctx)
                resolveNativeJvmCatchType(raw, ctx) ?: raw.lowercase()
            } else {
                catchClause.types.joinToString("|") { formatTypeNodeName(it, ctx).lowercase() }.ifEmpty { null }
            }
            b.addTryRegion(
                tryStartBlock = tryStartBlock,
                tryEndBlock = tryEndBlock,
                catchBlock = catchBlock,
                catchReg = excReg,
                catchTypeFqn = typeFqn
            )
            b.switchToBlock(catchBlock)
            b.catchException(excReg, catchClause.span.startLine)
            emitIntrinsic(ctx, "__kphp_restore_scope_depth", listOf(savedScopeDepthReg), catchClause.span.startLine)
            if (catchClause.variable != null) {
                assignLocalByName(catchClause.variable!!, excReg, byRef = false, ctx = ctx, line = catchClause.span.startLine)
            }
            lowerStatements(catchClause.body, ctx)
            catchEndBlock = maxOf(catchEndBlock, b.blockCount - 1)
            if (!b.blockHasTerminator()) {
                if (hasFinally) {
                    b.constI64(finallyKindReg, 0L, catchClause.span.startLine)
                    b.jump(finallyBlock, catchClause.span.startLine)
                } else {
                    b.jump(afterBlock, catchClause.span.startLine)
                }
            }
        }

        if (hasFinally) {
            ctx.finallyStack.removeAt(ctx.finallyStack.lastIndex)
            b.addTryRegion(
                tryStartBlock = tryStartBlock,
                tryEndBlock = maxOf(tryEndBlock, catchEndBlock),
                catchBlock = finallyExcCatchBlock,
                catchReg = finallyValReg,
                catchTypeFqn = null
            )

            b.switchToBlock(finallyExcCatchBlock)
            b.catchException(finallyValReg, line)
            emitIntrinsic(ctx, "__kphp_restore_scope_depth", listOf(savedScopeDepthReg), line)
            b.constI64(finallyKindReg, 2L, line)
            b.jump(finallyBlock, line)

            b.switchToBlock(finallyBlock)
            lowerStatements(stmt.finallyStatements!!, ctx)
            if (!b.blockHasTerminator()) {
                val isRetBlock = b.createBlock("fin_chk_ret")
                val isThrowBlock = b.createBlock("fin_chk_throw")
                val doRetBlock = b.createBlock("fin_do_ret")
                val doThrowBlock = b.createBlock("fin_do_throw")

                val oneReg = emitConstI64(ctx, 1L, line)
                val eqRet = b.allocReg(DynamoType.Dynamic)
                b.dynBinary(DynamoOpcode.DYN_EQ, eqRet, finallyKindReg, oneReg, line)
                b.branchIfTrue(eqRet, doRetBlock, isThrowBlock, line)

                b.switchToBlock(isRetBlock) // unreachable alias guard
                b.jump(isThrowBlock, line)

                b.switchToBlock(doRetBlock)
                emitReturnWithCleanup(ctx, finallyValReg, line)

                b.switchToBlock(isThrowBlock)
                val twoReg = emitConstI64(ctx, 2L, line)
                val eqThrow = b.allocReg(DynamoType.Dynamic)
                b.dynBinary(DynamoOpcode.DYN_EQ, eqThrow, finallyKindReg, twoReg, line)
                b.branchIfTrue(eqThrow, doThrowBlock, afterBlock, line)

                b.switchToBlock(doThrowBlock)
                b.throwEx(finallyValReg, line)
            }
        }

        b.switchToBlock(afterBlock)
    }

    private fun lowerBreakOrContinue(
        levelExpr: PhpExpression?,
        isBreak: Boolean,
        ctx: FnLoweringContext,
        line: Int
    ) {
        val level = when (levelExpr) {
            null -> 1
            is PhpIntLit -> levelExpr.value.toInt().coerceAtLeast(1)
            else -> 1
        }
        val idx = (ctx.loopStack.size - level).coerceIn(0, ctx.loopStack.lastIndex)
        val target = ctx.loopStack[idx]
        if (ctx.finallyStack.size > target.finallyDepth) {
            for (i in ctx.finallyStack.lastIndex downTo target.finallyDepth) {
                lowerStatements(ctx.finallyStack[i].statements, ctx)
                if (ctx.builder.blockHasTerminator()) return
            }
        }
        val dest = if (isBreak) target.breakBlock else target.continueBlock
        ctx.builder.jump(dest, line)
    }

    private fun emitReturnWithCleanup(ctx: FnLoweringContext, valueReg: Int, line: Int) {
        val b = ctx.builder
        if (ctx.finallyStack.isNotEmpty()) {
            val fin = ctx.finallyStack.last()
            b.move(fin.valReg, valueReg, line)
            b.constI64(fin.kindReg, 1L, line)
            b.jump(fin.finallyBlock, line)
            return
        }
        if (ctx.generatorMode) {
            val retReg = emitIntrinsic(ctx, "__kphp_gen_done", listOf(ctx.genIdReg, valueReg), line)
            b.ret(retReg, line)
            return
        }
        if (ctx.report.deoptRequired && !ctx.isTopLevel) {
            emitIntrinsic(ctx, "__kphp_exit_frame", emptyList(), line)
        }
        b.ret(valueReg, line)
    }

    private fun lowerExpr(expr: PhpExpression, ctx: FnLoweringContext): Int {
        val b = ctx.builder
        val line = expr.span.startLine
        return when (expr) {
            is PhpNullLit -> emitConstNull(ctx, line)
            is PhpBoolLit -> emitConstBool(ctx, expr.value, line)
            is PhpIntLit -> emitConstI64(ctx, expr.value, line)
            is PhpFloatLit -> emitConstF64(ctx, expr.value, line)
            is PhpStringLit -> emitConstStr(ctx, expr.value, line)
            is PhpMagicConstExpr -> emitMagicConstant(expr, ctx, line)
            is PhpVariableExpr -> lowerVariableRead(expr.name, ctx, line)
            is PhpVariableVariableExpr -> {
                val nameReg = lowerExpr(expr.nameExpression, ctx)
                emitIntrinsic(ctx, "__kphp_get_var_var", listOf(nameReg), line)
            }
            is PhpNameExpr -> {
                val lower = expr.name.removePrefix("\\").lowercase()
                when {
                    !expr.isFullyQualified && !expr.isRelativeNamespace && lower == "true" -> emitConstBool(ctx, true, line)
                    !expr.isFullyQualified && !expr.isRelativeNamespace && lower == "false" -> emitConstBool(ctx, false, line)
                    !expr.isFullyQualified && !expr.isRelativeNamespace && lower == "null" -> emitConstNull(ctx, line)
                    else -> {
                        val (primary, fallback) = ctx.resolveConstNames(expr)
                        emitIntrinsic(
                            ctx,
                            "__kphp_const_fetch",
                            listOf(emitConstStr(ctx, primary, line), emitConstStr(ctx, fallback, line)),
                            line
                        )
                    }
                }
            }
            is PhpEncapsedStringExpr -> {
                if (expr.kind == "backtick") {
                    val cmdReg = lowerEncapsedParts(expr.parts, ctx, line)
                    emitIntrinsic(ctx, "__kphp_backtick", listOf(cmdReg), line)
                } else {
                    lowerEncapsedParts(expr.parts, ctx, line)
                }
            }
            is PhpArrayExpr -> lowerArrayExpr(expr, ctx, line)
            is PhpAssignExpr -> {
                val rhsReg = lowerExpr(expr.value, ctx)
                val sharedReg = if (expr.target !is PhpListExpr && !cannotBePhpArray(expr.value)) {
                    emitIntrinsicOp(ctx, KphpIntrinsicOp.SHARE_VAL, listOf(rhsReg), line)
                } else {
                    rhsReg
                }
                assignTarget(expr.target, sharedReg, byRef = false, ctx = ctx, line = line)
                if (expr.target is PhpVariableExpr) {
                    val varName = (expr.target as PhpVariableExpr).name
                    val t = ctx.regScalarTypes[rhsReg]
                    if (t != null) {
                        ctx.localRegTypes[varName] = t
                    } else {
                        ctx.localRegTypes.remove(varName)
                    }
                }
                sharedReg
            }
            is PhpAssignRefExpr -> {
                val refReg = lowerLvalueRef(expr.value, ctx, line)
                assignTarget(expr.target, refReg, byRef = true, ctx = ctx, line = line)
                val valReg = b.allocReg(DynamoType.Dynamic)
                b.loadCell(valReg, refReg, line)
                valReg
            }
            is PhpCompoundAssignExpr -> lowerCompoundAssign(expr, ctx, line)
            is PhpUnaryExpr -> lowerUnaryExpr(expr, ctx, line)
            is PhpCastExpr -> {
                val inner = lowerExpr(expr.expression, ctx)
                emitIntrinsic(ctx, "__kphp_cast", listOf(emitConstStr(ctx, expr.targetType, line), inner), line)
            }
            is PhpBinaryExpr -> lowerBinaryExpr(expr, ctx, line)
            is PhpTernaryExpr -> lowerTernaryExpr(expr, ctx, line)
            is PhpMatchExpr -> lowerMatchExpr(expr, ctx, line)
            is PhpCallExpr -> lowerCallExpr(expr, ctx, line)
            is PhpPipeExpr -> {
                val leftReg = lowerExpr(expr.left, ctx)
                val rightExpr = expr.right
                when (rightExpr) {
                    is PhpCallExpr -> {
                        if (rightExpr.isFirstClassCallable) {
                            val fnReg = lowerFirstClassCallable(rightExpr, ctx, line)
                            emitIntrinsic(ctx, "__kphp_pipe_call", listOf(leftReg, fnReg), line)
                        } else {
                            val fnReg = lowerExpr(rightExpr.callee, ctx)
                            emitIntrinsic(ctx, "__kphp_pipe_call", listOf(leftReg, fnReg), line)
                        }
                    }
                    else -> {
                        val fnReg = lowerExpr(rightExpr, ctx)
                        emitIntrinsic(ctx, "__kphp_pipe_call", listOf(leftReg, fnReg), line)
                    }
                }
            }
            is PhpArrayDimFetchExpr -> {
                val containerReg = lowerExpr(expr.target, ctx)
                val keyReg = expr.index?.let { lowerExpr(it, ctx) } ?: emitConstNull(ctx, line)
                val dst = b.allocReg(DynamoType.Dynamic)
                b.getIndex(dst, containerReg, keyReg, line)
                dst
            }
            is PhpPropertyFetchExpr -> {
                val targetReg = lowerExpr(expr.target, ctx)
                if (expr.property is PhpNameExpr) {
                    val dst = b.allocReg(DynamoType.Dynamic)
                    b.getPropIc(dst, targetReg, (expr.property as PhpNameExpr).name, line = line)
                    dst
                } else {
                    val propNameReg = lowerExpr(expr.property, ctx)
                    emitIntrinsic(ctx, "__kphp_nullsafe_prop", listOf(targetReg, propNameReg), line)
                }
            }
            is PhpNullsafePropertyFetchExpr -> {
                val targetReg = lowerExpr(expr.target, ctx)
                val propNameReg = when (expr.property) {
                    is PhpNameExpr -> emitConstStr(ctx, (expr.property as PhpNameExpr).name, line)
                    else -> lowerExpr(expr.property, ctx)
                }
                emitIntrinsic(ctx, "__kphp_nullsafe_prop", listOf(targetReg, propNameReg), line)
            }
            is PhpStaticPropertyFetchExpr -> {
                val clsReg = lowerClassRefAsString(expr.classRef, ctx, line)
                val propReg = when (expr.property) {
                    is PhpNameExpr -> emitConstStr(ctx, (expr.property as PhpNameExpr).name, line)
                    is PhpVariableExpr -> emitConstStr(ctx, (expr.property as PhpVariableExpr).name, line)
                    else -> lowerExpr(expr.property, ctx)
                }
                val ref = emitIntrinsic(ctx, "__kphp_static_prop_ref", listOf(clsReg, propReg), line)
                val dst = b.allocReg(DynamoType.Dynamic)
                b.loadCell(dst, ref, line)
                dst
            }
            is PhpClassConstFetchExpr -> {
                val clsReg = lowerClassRefAsString(expr.classRef, ctx, line)
                val constReg = when (expr.constant) {
                    is PhpNameExpr -> emitConstStr(ctx, (expr.constant as PhpNameExpr).name, line)
                    else -> lowerExpr(expr.constant, ctx)
                }
                emitIntrinsic(ctx, "__kphp_class_const_fetch", listOf(clsReg, constReg), line)
            }
            is PhpMethodCallExpr -> lowerMethodCallExpr(expr.target, expr.method, expr.arguments, expr.isFirstClassCallable, nullsafe = false, ctx = ctx, line = line)
            is PhpNullsafeMethodCallExpr -> lowerMethodCallExpr(expr.target, expr.method, expr.arguments, isFirstClass = false, nullsafe = true, ctx = ctx, line = line)
            is PhpStaticCallExpr -> lowerStaticCallExpr(expr, ctx, line)
            is PhpNewExpr -> lowerNewExpr(expr, ctx, line)
            is PhpClosureExpr -> lowerClosureExpr(expr, ctx, line)
            is PhpArrowFunctionExpr -> lowerArrowFunctionExpr(expr, ctx, line)
            is PhpListExpr -> emitConstNull(ctx, line)
            is PhpIssetExpr -> lowerIssetExpr(expr, ctx, line)
            is PhpEmptyExpr -> lowerEmptyExpr(expr, ctx, line)
            is PhpIncludeExpr -> lowerIncludeExpr(expr, ctx, line)
            is PhpEvalExpr -> {
                val codeReg = lowerExpr(expr.expression, ctx)
                emitIntrinsic(ctx, "__kphp_eval", listOf(codeReg), line)
            }
            is PhpExitExpr -> {
                val statusReg = expr.expression?.let { lowerExpr(it, ctx) } ?: emitConstI64(ctx, 0L, line)
                emitIntrinsic(ctx, "__kphp_exit", listOf(statusReg), line)
            }
            is PhpPrintExpr -> {
                val valReg = lowerExpr(expr.expression, ctx)
                emitIntrinsic(ctx, "__kphp_print", listOf(valReg), line)
            }
            is PhpCloneExpr -> {
                val valReg = lowerExpr(expr.expression, ctx)
                emitIntrinsic(ctx, "__kphp_clone", listOf(valReg), line)
            }
            is PhpInstanceofExpr -> {
                val lhsReg = lowerExpr(expr.left, ctx)
                val dst = b.allocReg(DynamoType.Bool)
                if (expr.classRef is PhpNameExpr) {
                    val resolved = ctx.resolveClassName(expr.classRef as PhpNameExpr)
                    val nativeFqn = resolveNativeJvmTypeName(resolved, ctx)
                    val lhsRefType = ctx.regScalarTypes[lhsReg] as? DynamoType.Ref
                        ?: (expr.left as? PhpVariableExpr)?.let { v ->
                            if (!ctx.isTopLevel && !ctx.report.deoptRequired &&
                                v.name !in PhpScopeUsageAnalyzer.SUPERGLOBALS &&
                                v.name !in ctx.localCellRegs
                            ) {
                                ctx.localRegTypes[v.name] as? DynamoType.Ref
                            } else {
                                null
                            }
                        }
                    val targetTypeName = if (nativeFqn != null && lhsRefType != null) nativeFqn else resolved.lowercase()
                    b.dynInstanceOf(dst, lhsReg, typeName = targetTypeName, line = line)
                } else {
                    val targetReg = lowerExpr(expr.classRef, ctx)
                    b.dynInstanceOf(dst, lhsReg, targetReg = targetReg, line = line)
                }
                val boxed = b.allocReg(DynamoType.Dynamic)
                b.box(boxed, dst, DynamoType.Bool, line)
                ctx.regScalarTypes[boxed] = DynamoType.Bool
                boxed
            }
            is PhpSilenceExpr -> {
                emitIntrinsic(ctx, "__kphp_silence_enter", emptyList(), line)
                val res = lowerExpr(expr.expression, ctx)
                emitIntrinsic(ctx, "__kphp_silence_exit", emptyList(), line)
                res
            }
            is PhpYieldExpr -> lowerYieldExpr(expr, ctx, line)
            is PhpYieldFromExpr -> lowerYieldFromExpr(expr, ctx, line)
            is PhpThrowExpr -> {
                val exReg = lowerExpr(expr.expression, ctx)
                b.throwEx(exReg, line)
                val deadBlock = b.createBlock("throw_expr_dead")
                b.switchToBlock(deadBlock)
                emitConstNull(ctx, line)
            }
        }
    }

    private fun lowerVariableRead(name: String, ctx: FnLoweringContext, line: Int): Int {
        val b = ctx.builder
        if (name == "this") {
            if (ctx.thisReg >= 0) return ctx.thisReg
            return emitIntrinsic(ctx, "__kphp_current_this", emptyList(), line)
        }
        if (ctx.isTopLevel || ctx.report.deoptRequired || name in PhpScopeUsageAnalyzer.SUPERGLOBALS) {
            val dst = b.allocReg(DynamoType.Dynamic)
            b.loadEnv(dst, name, line)
            return dst
        }
        val cellReg = ctx.localCellRegs[name]
        if (cellReg != null) {
            val dst = b.allocReg(DynamoType.Dynamic)
            b.loadCell(dst, cellReg, line)
            return dst
        }
        val valReg = ctx.localValRegs[name]
        if (valReg != null) return valReg
        if (name in ctx.report.capturedValues) {
            val dst = b.allocReg(DynamoType.Dynamic)
            b.loadEnv(dst, name, line)
            return dst
        }
        return emitConstNull(ctx, line)
    }

    private fun lowerLvalueRef(expr: PhpExpression, ctx: FnLoweringContext, line: Int): Int {
        val b = ctx.builder
        return when (expr) {
            is PhpVariableExpr -> {
                val name = expr.name
                if (name == "this") {
                    val thisVal = if (ctx.thisReg >= 0) ctx.thisReg else emitIntrinsic(ctx, "__kphp_current_this", emptyList(), line)
                    return emitIntrinsic(ctx, "__kphp_ensure_cell", listOf(thisVal), line)
                }
                if (ctx.isTopLevel || ctx.report.deoptRequired || name in PhpScopeUsageAnalyzer.SUPERGLOBALS) {
                    emitIntrinsic(ctx, "__kphp_get_var_ref", listOf(emitConstStr(ctx, name, line)), line)
                } else {
                    ctx.localCellRegs[name] ?: run {
                        val existing = ctx.localValRegs[name] ?: emitConstNull(ctx, line)
                        val cell = b.allocReg(DynamoType.Dynamic)
                        b.allocCell(cell, existing, line)
                        ctx.localCellRegs[name] = cell
                        cell
                    }
                }
            }
            is PhpPropertyFetchExpr -> {
                val targetRef = lowerLvalueRef(expr.target, ctx, line)
                val propName = when (expr.property) {
                    is PhpNameExpr -> emitConstStr(ctx, (expr.property as PhpNameExpr).name, line)
                    else -> lowerExpr(expr.property, ctx)
                }
                emitIntrinsic(ctx, "__kphp_prop_ref", listOf(targetRef, propName), line)
            }
            is PhpArrayDimFetchExpr -> {
                val containerRef = lowerLvalueRef(expr.target, ctx, line)
                val keyReg = expr.index?.let { lowerExpr(it, ctx) }
                if (keyReg != null) {
                    emitIntrinsic(ctx, "__kphp_idx_ref", listOf(containerRef, keyReg), line)
                } else {
                    emitIntrinsic(ctx, "__kphp_idx_ref", listOf(containerRef), line)
                }
            }
            is PhpStaticPropertyFetchExpr -> {
                val clsReg = lowerClassRefAsString(expr.classRef, ctx, line)
                val propReg = when (expr.property) {
                    is PhpNameExpr -> emitConstStr(ctx, (expr.property as PhpNameExpr).name, line)
                    is PhpVariableExpr -> emitConstStr(ctx, (expr.property as PhpVariableExpr).name, line)
                    else -> lowerExpr(expr.property, ctx)
                }
                emitIntrinsic(ctx, "__kphp_static_prop_ref", listOf(clsReg, propReg), line)
            }
            else -> {
                val v = lowerExpr(expr, ctx)
                emitIntrinsic(ctx, "__kphp_ensure_cell", listOf(v), line)
            }
        }
    }

    private fun assignTarget(
        target: PhpExpression,
        valOrRefReg: Int,
        byRef: Boolean,
        ctx: FnLoweringContext,
        line: Int
    ) {
        val b = ctx.builder
        when (target) {
            is PhpVariableExpr -> assignLocalByName(target.name, valOrRefReg, byRef, ctx, line)
            is PhpVariableVariableExpr -> {
                val nameReg = lowerExpr(target.nameExpression, ctx)
                if (byRef) {
                    emitIntrinsic(ctx, "__kphp_set_var_ref", listOf(nameReg, valOrRefReg), line)
                } else {
                    emitIntrinsic(ctx, "__kphp_set_var_var", listOf(nameReg, valOrRefReg), line)
                }
            }
            is PhpPropertyFetchExpr -> {
                val objReg = lowerExpr(target.target, ctx)
                if (byRef) {
                    val ref = lowerLvalueRef(target, ctx, line)
                    b.storeCell(ref, valOrRefReg, line)
                } else if (target.property is PhpNameExpr) {
                    b.setPropIc(objReg, (target.property as PhpNameExpr).name, valOrRefReg, line = line)
                } else {
                    val propReg = lowerExpr(target.property, ctx)
                    val objRef = emitIntrinsic(ctx, "__kphp_ensure_cell", listOf(objReg), line)
                    val pRef = emitIntrinsic(ctx, "__kphp_prop_ref", listOf(objRef, propReg), line)
                    b.storeCell(pRef, valOrRefReg, line)
                }
            }
            is PhpStaticPropertyFetchExpr -> {
                val clsReg = lowerClassRefAsString(target.classRef, ctx, line)
                val propReg = when (target.property) {
                    is PhpNameExpr -> emitConstStr(ctx, (target.property as PhpNameExpr).name, line)
                    is PhpVariableExpr -> emitConstStr(ctx, (target.property as PhpVariableExpr).name, line)
                    else -> lowerExpr(target.property, ctx)
                }
                val ref = emitIntrinsic(ctx, "__kphp_static_prop_ref", listOf(clsReg, propReg), line)
                if (byRef) {
                    val loaded = b.allocReg(DynamoType.Dynamic)
                    b.loadCell(loaded, valOrRefReg, line)
                    b.storeCell(ref, loaded, line)
                } else {
                    b.storeCell(ref, valOrRefReg, line)
                }
            }
            is PhpArrayDimFetchExpr -> {
                val directVar = (target.target as? PhpVariableExpr)?.name
                val keyReg = target.index?.let { lowerExpr(it, ctx) }
                if (!byRef && directVar != null && !ctx.report.needsCell(directVar) &&
                    directVar != "this" && directVar !in PhpScopeUsageAnalyzer.SUPERGLOBALS
                ) {
                    val localReg = ctx.localValRegs[directVar]
                    if (localReg != null) {
                        val arrReg = emitIntrinsicOp(ctx, KphpIntrinsicOp.ENSURE_ARRAY, listOf(localReg), line)
                        if (arrReg != localReg) {
                            b.move(localReg, arrReg, line)
                        }
                        if (keyReg == null) {
                            emitIntrinsicOp(ctx, KphpIntrinsicOp.ARRAY_APPEND, listOf(localReg, valOrRefReg), line)
                        } else {
                            b.setIndex(localReg, keyReg, valOrRefReg, line)
                        }
                        return
                    }
                }
                val containerRef = lowerLvalueRef(target.target, ctx, line)
                if (byRef) {
                    val slotRef = if (keyReg != null) {
                        emitIntrinsic(ctx, "__kphp_idx_ref", listOf(containerRef, keyReg), line)
                    } else {
                        emitIntrinsic(ctx, "__kphp_idx_ref", listOf(containerRef), line)
                    }
                    val loaded = b.allocReg(DynamoType.Dynamic)
                    b.loadCell(loaded, valOrRefReg, line)
                    b.storeCell(slotRef, loaded, line)
                } else {
                    val kReg = keyReg ?: emitConstNull(ctx, line)
                    b.setIndex(containerRef, kReg, valOrRefReg, line)
                }
            }
            is PhpListExpr -> assignDestructureItems(target.items, valOrRefReg, byRef, ctx, line)
            is PhpArrayExpr -> assignDestructureItems(target.items, valOrRefReg, byRef, ctx, line)
            else -> Unit
        }
    }

    private fun assignDestructureItems(
        items: List<PhpArrayItemNode?>,
        valOrRefReg: Int,
        byRef: Boolean,
        ctx: FnLoweringContext,
        line: Int
    ) {
        val b = ctx.builder
        val srcValReg = if (byRef) {
            val tmp = b.allocReg(DynamoType.Dynamic)
            b.loadCell(tmp, valOrRefReg, line)
            tmp
        } else {
            valOrRefReg
        }
        var autoIdx = 0L
        for (item in items) {
            if (item == null) {
                autoIdx++
                continue
            }
            val keyReg = item.key?.let { lowerExpr(it, ctx) } ?: emitConstI64(ctx, autoIdx++, line)
            val elemVal = b.allocReg(DynamoType.Dynamic)
            b.getIndex(elemVal, srcValReg, keyReg, item.span.startLine)
            if (item.value is PhpListExpr || item.value is PhpArrayExpr) {
                assignTarget(item.value, elemVal, byRef = false, ctx = ctx, line = item.span.startLine)
            } else if (item.byRef) {
                val srcCell = emitIntrinsic(ctx, "__kphp_ensure_cell", listOf(srcValReg), item.span.startLine)
                val elemRef = emitIntrinsic(ctx, "__kphp_idx_ref", listOf(srcCell, keyReg), item.span.startLine)
                assignTarget(item.value, elemRef, byRef = true, ctx = ctx, line = item.span.startLine)
            } else {
                assignTarget(item.value, elemVal, byRef = false, ctx = ctx, line = item.span.startLine)
            }
        }
    }

    private fun assignLocalByName(
        name: String,
        valOrRefReg: Int,
        byRef: Boolean,
        ctx: FnLoweringContext,
        line: Int
    ) {
        val b = ctx.builder
        if (ctx.isTopLevel || ctx.report.deoptRequired || name in PhpScopeUsageAnalyzer.SUPERGLOBALS) {
            if (byRef) {
                emitIntrinsic(ctx, "__kphp_set_var_ref", listOf(emitConstStr(ctx, name, line), valOrRefReg), line)
            } else {
                b.storeEnv(name, valOrRefReg, line)
            }
            return
        }
        if (byRef) {
            ctx.localCellRegs[name] = valOrRefReg
            return
        }
        val cellReg = ctx.localCellRegs[name]
        if (cellReg != null) {
            b.storeCell(cellReg, valOrRefReg, line)
            return
        }
        val reg = ctx.localValRegs.getOrPut(name) { b.allocReg(DynamoType.Dynamic) }
        b.move(reg, valOrRefReg, line)
    }

    private fun lowerCompoundAssign(expr: PhpCompoundAssignExpr, ctx: FnLoweringContext, line: Int): Int {
        val b = ctx.builder
        if (expr.operator == "??=") {
            val checkBlock = b.createBlock("coa_chk")
            val assignBlock = b.createBlock("coa_set")
            val doneBlock = b.createBlock("coa_done")
            val outReg = b.allocReg(DynamoType.Dynamic)
            b.jump(checkBlock, line)
            b.switchToBlock(checkBlock)
            val issetReg = lowerSingleIsset(expr.target, ctx, line)
            val existingReg = lowerExpr(expr.target, ctx)
            b.move(outReg, existingReg, line)
            b.branchIfTrue(issetReg, doneBlock, assignBlock, line)

            b.switchToBlock(assignBlock)
            val rhsReg = lowerExpr(expr.value, ctx)
            assignTarget(expr.target, rhsReg, byRef = false, ctx = ctx, line = line)
            b.move(outReg, rhsReg, line)
            b.jump(doneBlock, line)
            b.switchToBlock(doneBlock)
            return outReg
        }
        if (expr.operator == ".=") {
            val curReg = lowerExpr(expr.target, ctx)
            val rhsReg = lowerExpr(expr.value, ctx)
            val resReg = b.allocReg(DynamoType.Str)
            b.strConcatN(resReg, intArrayOf(curReg, rhsReg), line)
            ctx.regScalarTypes[resReg] = DynamoType.Str
            assignTarget(expr.target, resReg, byRef = false, ctx = ctx, line = line)
            return resReg
        }
        val curReg = lowerExpr(expr.target, ctx)
        val rhsReg = lowerExpr(expr.value, ctx)
        val resReg = b.allocReg(DynamoType.Dynamic)
        val op = when (expr.operator) {
            "+=" -> DynamoOpcode.DYN_ADD
            "-=" -> DynamoOpcode.DYN_SUB
            "*=" -> DynamoOpcode.DYN_MUL
            "/=" -> DynamoOpcode.DYN_DIV
            "%=" -> DynamoOpcode.DYN_MOD
            "**=" -> DynamoOpcode.DYN_POW
            "&=" -> DynamoOpcode.DYN_BIT_AND
            "|=" -> DynamoOpcode.DYN_BIT_OR
            "^=" -> DynamoOpcode.DYN_BIT_XOR
            "<<=" -> DynamoOpcode.DYN_SHL
            ">>=" -> DynamoOpcode.DYN_SHR
            else -> throw UnsupportedOperationException("Unsupported compound assignment operator: ${expr.operator}")
        }
        b.dynBinary(op, resReg, curReg, rhsReg, line)
        assignTarget(expr.target, resReg, byRef = false, ctx = ctx, line = line)
        return resReg
    }

    private fun lowerUnaryExpr(expr: PhpUnaryExpr, ctx: FnLoweringContext, line: Int): Int {
        val b = ctx.builder
        if (expr.operator == "++" || expr.operator == "--") {
            val oldReg = lowerExpr(expr.operand, ctx)
            val oneReg = emitConstI64(ctx, 1L, line)
            val newReg = b.allocReg(DynamoType.Dynamic)
            val op = if (expr.operator == "++") DynamoOpcode.DYN_ADD else DynamoOpcode.DYN_SUB
            b.dynBinary(op, newReg, oldReg, oneReg, line)
            assignTarget(expr.operand, newReg, byRef = false, ctx = ctx, line = line)
            return if (expr.isPrefix) newReg else oldReg
        }
        val operandReg = lowerExpr(expr.operand, ctx)
        val dst = b.allocReg(DynamoType.Dynamic)
        when (expr.operator) {
            "!" -> b.dynUnary(DynamoOpcode.DYN_NOT, dst, operandReg, line)
            "-" -> b.dynUnary(DynamoOpcode.DYN_NEG, dst, operandReg, line)
            "+" -> b.dynUnary(DynamoOpcode.DYN_POS, dst, operandReg, line)
            "~" -> b.dynUnary(DynamoOpcode.DYN_BIT_NOT, dst, operandReg, line)
            else -> throw UnsupportedOperationException("Unsupported unary operator: ${expr.operator}")
        }
        return dst
    }

    private fun lowerBinaryExpr(expr: PhpBinaryExpr, ctx: FnLoweringContext, line: Int): Int {
        val b = ctx.builder
        val op = expr.operator
        if (op == "&&" || op == "and") {
            val outReg = b.allocReg(DynamoType.Dynamic)
            val leftReg = lowerExpr(expr.left, ctx)
            val rhsBlock = b.createBlock("and_rhs")
            val falseBlock = b.createBlock("and_false")
            val endBlock = b.createBlock("and_end")
            b.branchIfFalse(leftReg, falseBlock, rhsBlock, line)

            b.switchToBlock(rhsBlock)
            val rightReg = lowerExpr(expr.right, ctx)
            val rBool = isTruthyValueReg(ctx, rightReg, line)
            b.move(outReg, rBool, line)
            b.jump(endBlock, line)

            b.switchToBlock(falseBlock)
            b.constBool(outReg, false, line)
            b.jump(endBlock, line)

            b.switchToBlock(endBlock)
            return outReg
        }
        if (op == "||" || op == "or") {
            val outReg = b.allocReg(DynamoType.Dynamic)
            val leftReg = lowerExpr(expr.left, ctx)
            val trueBlock = b.createBlock("or_true")
            val rhsBlock = b.createBlock("or_rhs")
            val endBlock = b.createBlock("or_end")
            b.branchIfTrue(leftReg, trueBlock, rhsBlock, line)

            b.switchToBlock(trueBlock)
            b.constBool(outReg, true, line)
            b.jump(endBlock, line)

            b.switchToBlock(rhsBlock)
            val rightReg = lowerExpr(expr.right, ctx)
            val rBool = isTruthyValueReg(ctx, rightReg, line)
            b.move(outReg, rBool, line)
            b.jump(endBlock, line)

            b.switchToBlock(endBlock)
            return outReg
        }
        if (op == "??") {
            val outReg = b.allocReg(DynamoType.Dynamic)
            val issetReg = lowerSingleIsset(expr.left, ctx, line)
            val thenBlock = b.createBlock("coal_lhs")
            val elseBlock = b.createBlock("coal_rhs")
            val endBlock = b.createBlock("coal_end")
            b.branchIfTrue(issetReg, thenBlock, elseBlock, line)

            b.switchToBlock(thenBlock)
            val lVal = lowerExpr(expr.left, ctx)
            b.move(outReg, lVal, line)
            b.jump(endBlock, line)

            b.switchToBlock(elseBlock)
            val rVal = lowerExpr(expr.right, ctx)
            b.move(outReg, rVal, line)
            b.jump(endBlock, line)

            b.switchToBlock(endBlock)
            return outReg
        }
        if (op == "xor") {
            val lReg = lowerExpr(expr.left, ctx)
            val rReg = lowerExpr(expr.right, ctx)
            val lb = isTruthyValueReg(ctx, lReg, line)
            val rb = isTruthyValueReg(ctx, rReg, line)
            val dst = b.allocReg(DynamoType.Dynamic)
            b.dynBinary(DynamoOpcode.DYN_STRICT_NE, dst, lb, rb, line)
            return dst
        }

        if (op == ".") {
            return lowerConcatExprChain(expr, ctx, line)
        }
        val leftReg = lowerExpr(expr.left, ctx)
        val rightReg = lowerExpr(expr.right, ctx)
        val lType = ctx.regScalarTypes[leftReg]
        val rType = ctx.regScalarTypes[rightReg]
        if (lType == DynamoType.I64 && rType == DynamoType.I64) {
            val cmpPred = when (op) {
                "==", "===" -> DynamoCmpPredicate.EQ
                "!=", "<>", "!==" -> DynamoCmpPredicate.NE
                "<" -> DynamoCmpPredicate.LT
                "<=" -> DynamoCmpPredicate.LE
                ">" -> DynamoCmpPredicate.GT
                ">=" -> DynamoCmpPredicate.GE
                else -> null
            }
            if (cmpPred != null) {
                val dst = b.allocReg(DynamoType.Bool)
                b.cmpI64(dst, leftReg, rightReg, cmpPred, line)
                ctx.regScalarTypes[dst] = DynamoType.Bool
                return dst
            }
            when (op) {
                "&" -> return b.allocReg(DynamoType.I64).also { dst -> b.andI64(dst, leftReg, rightReg, line); ctx.regScalarTypes[dst] = DynamoType.I64 }
                "|" -> return b.allocReg(DynamoType.I64).also { dst -> b.orI64(dst, leftReg, rightReg, line); ctx.regScalarTypes[dst] = DynamoType.I64 }
                "^" -> return b.allocReg(DynamoType.I64).also { dst -> b.xorI64(dst, leftReg, rightReg, line); ctx.regScalarTypes[dst] = DynamoType.I64 }
                "<<" -> if (expr.right is PhpIntLit && (expr.right as PhpIntLit).value >= 0L) {
                    return b.allocReg(DynamoType.I64).also { dst -> b.shlI64(dst, leftReg, rightReg, line); ctx.regScalarTypes[dst] = DynamoType.I64 }
                }
                ">>" -> if (expr.right is PhpIntLit && (expr.right as PhpIntLit).value >= 0L) {
                    return b.allocReg(DynamoType.I64).also { dst -> b.shrI64(dst, leftReg, rightReg, line); ctx.regScalarTypes[dst] = DynamoType.I64 }
                }
            }
        }
        if (lType == DynamoType.F64 && rType == DynamoType.F64) {
            val cmpPred = when (op) {
                "==", "===" -> DynamoCmpPredicate.EQ
                "!=", "<>", "!==" -> DynamoCmpPredicate.NE
                "<" -> DynamoCmpPredicate.LT
                "<=" -> DynamoCmpPredicate.LE
                ">" -> DynamoCmpPredicate.GT
                ">=" -> DynamoCmpPredicate.GE
                else -> null
            }
            if (cmpPred != null) {
                val dst = b.allocReg(DynamoType.Bool)
                b.cmpF64(dst, leftReg, rightReg, cmpPred, line)
                ctx.regScalarTypes[dst] = DynamoType.Bool
                return dst
            }
            when (op) {
                "+" -> return b.allocReg(DynamoType.F64).also { dst -> b.addF64(dst, leftReg, rightReg, line); ctx.regScalarTypes[dst] = DynamoType.F64 }
                "-" -> return b.allocReg(DynamoType.F64).also { dst -> b.subF64(dst, leftReg, rightReg, line); ctx.regScalarTypes[dst] = DynamoType.F64 }
                "*" -> return b.allocReg(DynamoType.F64).also { dst -> b.mulF64(dst, leftReg, rightReg, line); ctx.regScalarTypes[dst] = DynamoType.F64 }
            }
        }

        val dst = b.allocReg(DynamoType.Dynamic)
        val dynOp = when (op) {
            "+" -> DynamoOpcode.DYN_ADD
            "-" -> DynamoOpcode.DYN_SUB
            "*" -> DynamoOpcode.DYN_MUL
            "/" -> DynamoOpcode.DYN_DIV
            "%" -> DynamoOpcode.DYN_MOD
            "**" -> DynamoOpcode.DYN_POW
            "&" -> DynamoOpcode.DYN_BIT_AND
            "|" -> DynamoOpcode.DYN_BIT_OR
            "^" -> DynamoOpcode.DYN_BIT_XOR
            "<<" -> DynamoOpcode.DYN_SHL
            ">>" -> DynamoOpcode.DYN_SHR
            "==" -> DynamoOpcode.DYN_EQ
            "!=", "<>" -> DynamoOpcode.DYN_NE
            "===" -> DynamoOpcode.DYN_STRICT_EQ
            "!==" -> DynamoOpcode.DYN_STRICT_NE
            "<" -> DynamoOpcode.DYN_LT
            "<=" -> DynamoOpcode.DYN_LE
            ">" -> DynamoOpcode.DYN_GT
            ">=" -> DynamoOpcode.DYN_GE
            "<=>" -> DynamoOpcode.DYN_SPACESHIP
            else -> throw UnsupportedOperationException("Unsupported binary operator: $op")
        }
        b.dynBinary(dynOp, dst, leftReg, rightReg, line)
        return dst
    }

    private fun lowerConcatExprChain(expr: PhpBinaryExpr, ctx: FnLoweringContext, line: Int): Int {
        val parts = mutableListOf<PhpExpression>()
        fun collect(e: PhpExpression) {
            if (e is PhpBinaryExpr && e.operator == ".") {
                collect(e.left)
                collect(e.right)
            } else {
                parts.add(e)
            }
        }
        collect(expr)
        return lowerCollapsedStringParts(parts, ctx, line)
    }

    private fun lowerCollapsedStringParts(parts: List<PhpExpression>, ctx: FnLoweringContext, line: Int): Int {
        val b = ctx.builder
        val collapsedRegs = mutableListOf<Int>()
        val pendingLit = StringBuilder()
        var hasPendingLit = false

        fun flushLit() {
            if (!hasPendingLit) return
            collapsedRegs.add(emitConstStr(ctx, pendingLit.toString(), line))
            pendingLit.setLength(0)
            hasPendingLit = false
        }

        for (p in parts) {
            val constStr = extractConstScalarString(p)
            if (constStr != null) {
                pendingLit.append(constStr)
                hasPendingLit = true
            } else {
                flushLit()
                collapsedRegs.add(lowerExpr(p, ctx))
            }
        }
        flushLit()

        return when {
            collapsedRegs.isEmpty() -> emitConstStr(ctx, "", line)
            collapsedRegs.size == 1 -> {
                val r = collapsedRegs[0]
                if (ctx.regScalarTypes[r] == DynamoType.Str) r
                else {
                    val dst = b.allocReg(DynamoType.Str)
                    b.strConcatN(dst, intArrayOf(r), line)
                    ctx.regScalarTypes[dst] = DynamoType.Str
                    dst
                }
            }
            collapsedRegs.size == 2 -> {
                val dst = b.allocReg(DynamoType.Str)
                b.strConcatN(dst, collapsedRegs.toIntArray(), line)
                ctx.regScalarTypes[dst] = DynamoType.Str
                dst
            }
            else -> {
                val dst = b.allocReg(DynamoType.Str)
                b.strConcatN(dst, collapsedRegs.toIntArray(), line)
                ctx.regScalarTypes[dst] = DynamoType.Str
                dst
            }
        }
    }

    private fun lowerTernaryExpr(expr: PhpTernaryExpr, ctx: FnLoweringContext, line: Int): Int {
        val b = ctx.builder
        val outReg = b.allocReg(DynamoType.Dynamic)
        val condReg = lowerExpr(expr.condition, ctx)
        val thenBlock = b.createBlock("tern_then")
        val elseBlock = b.createBlock("tern_else")
        val endBlock = b.createBlock("tern_end")
        b.branchIfFalse(condReg, elseBlock, thenBlock, line)

        b.switchToBlock(thenBlock)
        val thenReg = expr.thenExpr?.let { lowerExpr(it, ctx) } ?: condReg
        b.move(outReg, thenReg, line)
        b.jump(endBlock, line)

        b.switchToBlock(elseBlock)
        val elseReg = lowerExpr(expr.elseExpr, ctx)
        b.move(outReg, elseReg, line)
        b.jump(endBlock, line)

        b.switchToBlock(endBlock)
        return outReg
    }

    private fun lowerMatchExpr(expr: PhpMatchExpr, ctx: FnLoweringContext, line: Int): Int {
        val b = ctx.builder
        val subjReg = lowerExpr(expr.subject, ctx)
        val outReg = b.allocReg(DynamoType.Dynamic)
        val endBlock = b.createBlock("match_end")
        var defaultArm: PhpMatchArmNode? = null

        for ((idx, arm) in expr.arms.withIndex()) {
            val conds = arm.conditions
            if (conds == null) {
                defaultArm = arm
                continue
            }
            val bodyBlock = b.createBlock("match_arm_$idx")
            val nextArmBlock = b.createBlock("match_next_$idx")
            for ((cIdx, condExpr) in conds.withIndex()) {
                val cReg = lowerExpr(condExpr, ctx)
                val eqReg = b.allocReg(DynamoType.Dynamic)
                b.dynBinary(DynamoOpcode.DYN_STRICT_EQ, eqReg, subjReg, cReg, arm.span.startLine)
                val nextCond = if (cIdx == conds.lastIndex) nextArmBlock else b.createBlock("match_c_${idx}_$cIdx")
                b.branchIfTrue(eqReg, bodyBlock, nextCond, arm.span.startLine)
                if (cIdx < conds.lastIndex) {
                    b.switchToBlock(nextCond)
                }
            }
            b.switchToBlock(bodyBlock)
            val bodyReg = lowerExpr(arm.body, ctx)
            b.move(outReg, bodyReg, arm.span.startLine)
            b.jump(endBlock, arm.span.startLine)
            b.switchToBlock(nextArmBlock)
        }

        if (defaultArm != null) {
            val defReg = lowerExpr(defaultArm.body, ctx)
            b.move(outReg, defReg, defaultArm.span.startLine)
            b.jump(endBlock, defaultArm.span.startLine)
        } else {
            emitIntrinsic(ctx, "__kphp_match_error", listOf(subjReg), line)
            b.constNull(outReg, line)
            b.jump(endBlock, line)
        }
        b.switchToBlock(endBlock)
        return outReg
    }

    private fun lowerCallExpr(expr: PhpCallExpr, ctx: FnLoweringContext, line: Int): Int {
        val b = ctx.builder
        if (expr.isFirstClassCallable) {
            return lowerFirstClassCallable(expr, ctx, line)
        }
        val hasNamedOrUnpack = expr.arguments.any { it.name != null || it.unpack }
        if (expr.callee is PhpNameExpr) {
            val resolvedName = ctx.resolveFunctionName(expr.callee as PhpNameExpr)
            val lowerName = resolvedName.lowercase()
            val canonicalCallTarget = PhpDeclaredSymbolCollector.qualifyLower("", resolvedName)
            if (hasNamedOrUnpack) {
                return emitNamedCallIntrinsic(0, emitConstStr(ctx, canonicalCallTarget, line), emitConstNull(ctx, line), expr.arguments, ctx, line)
            }
            val userPair = ctx.moduleState.userFunctionsByFqn[canonicalCallTarget] ?: ctx.moduleState.userFunctionsByFqn[lowerName]
            if (userPair != null) {
                val (fnId, fnDecl, targetReport) = userPair
                val variadicIdx = fnDecl.params.indexOfFirst { it.variadic }
                if (variadicIdx >= 0 || expr.arguments.size <= fnDecl.params.size) {
                    val passedArgRegs = expr.arguments.mapIndexed { idx, a ->
                        val p = fnDecl.params.getOrNull(if (variadicIdx >= 0 && idx >= variadicIdx) variadicIdx else idx)
                        if (p?.byRef == true || a.byRef) lowerLvalueRef(a.value, ctx, line) else lowerExpr(a.value, ctx)
                    }
                    val argRegs = ArrayList<Int>(fnDecl.params.size)
                    if (variadicIdx >= 0) {
                        for (i in 0 until variadicIdx) {
                            if (i < passedArgRegs.size) {
                                argRegs.add(passedArgRegs[i])
                            } else {
                                val defExpr = fnDecl.params[i].defaultValue
                                argRegs.add(if (defExpr != null) lowerExpr(defExpr, ctx) else emitConstNull(ctx, line))
                            }
                        }
                        val tailRegs = if (variadicIdx < passedArgRegs.size) {
                            passedArgRegs.subList(variadicIdx, passedArgRegs.size).toIntArray()
                        } else {
                            IntArray(0)
                        }
                        val varArrReg = b.allocReg(DynamoType.Dynamic)
                        b.newArray(varArrReg, tailRegs, line)
                        argRegs.add(varArrReg)
                    } else {
                        for (i in fnDecl.params.indices) {
                            if (i < passedArgRegs.size) {
                                argRegs.add(passedArgRegs[i])
                            } else {
                                val defExpr = fnDecl.params[i].defaultValue
                                argRegs.add(if (defExpr != null) lowerExpr(defExpr, ctx) else emitConstNull(ctx, line))
                            }
                        }
                    }
                    val skipFrame = targetReport.isLeaf && targetReport.isNoThrow
                    val dst = b.allocReg(DynamoType.Dynamic)
                    if (skipFrame) {
                        b.callDirect(dst, fnId, argRegs.toIntArray(), line)
                    } else {
                        val op = if (targetReport.deoptRequired) KphpIntrinsicOp.ENTER_FRAME else KphpIntrinsicOp.ENTER_LIGHTWEIGHT_FRAME
                        val frameArgs = if (targetReport.deoptRequired) {
                            listOf(emitConstStr(ctx, canonicalCallTarget, line)) + passedArgRegs
                        } else {
                            listOf(emitConstStr(ctx, canonicalCallTarget, line), emitConstI64(ctx, line.toLong(), line)) + passedArgRegs
                        }
                        emitIntrinsicOp(ctx, op, frameArgs, line)
                        val exitOp = if (targetReport.deoptRequired) KphpIntrinsicOp.EXIT_FRAME else KphpIntrinsicOp.EXIT_LIGHTWEIGHT_FRAME
                        val callTryBlock = b.createBlock("call_frame_try")
                        val callAfterBlock = b.createBlock("call_frame_after")
                        val callCatchBlock = b.createBlock("call_frame_unwind")
                        b.jump(callTryBlock, line)
                        b.switchToBlock(callTryBlock)
                        b.callDirect(dst, fnId, argRegs.toIntArray(), line)
                        b.jump(callAfterBlock, line)
                        val excReg = b.allocReg(DynamoType.Dynamic)
                        b.addTryRegion(
                            tryStartBlock = callTryBlock,
                            tryEndBlock = callTryBlock,
                            catchBlock = callCatchBlock,
                            catchReg = excReg,
                            catchTypeFqn = null
                        )
                        b.switchToBlock(callCatchBlock)
                        b.catchException(excReg, line)
                        emitIntrinsicOp(ctx, exitOp, emptyList(), line)
                        b.throwEx(excReg, line)
                        b.switchToBlock(callAfterBlock)
                        emitIntrinsicOp(ctx, exitOp, emptyList(), line)
                    }
                    return dst
                }
            }
            tryLowerFastBuiltinCall(lowerName, expr.arguments, ctx, line)?.let { return it }
            val byRefPositions = PhpScopeUsageAnalyzer.STDLIB_BYREF_ARGS[lowerName].orEmpty()
            val argRegs = expr.arguments.mapIndexed { idx, arg ->
                if (arg.byRef || idx in byRefPositions) lowerLvalueRef(arg.value, ctx, line) else lowerExpr(arg.value, ctx)
            }
            val dst = b.allocReg(DynamoType.Dynamic)
            b.callDirect(dst, canonicalCallTarget, argRegs.toIntArray(), line)
            return dst
        }

        if (hasNamedOrUnpack) {
            val calleeReg = lowerExpr(expr.callee, ctx)
            return emitNamedCallIntrinsic(4, calleeReg, emitConstNull(ctx, line), expr.arguments, ctx, line)
        }
        val calleeReg = lowerExpr(expr.callee, ctx)
        val argRegs = expr.arguments.map { if (it.byRef) lowerLvalueRef(it.value, ctx, line) else lowerExpr(it.value, ctx) }
        val dst = b.allocReg(DynamoType.Dynamic)
        b.callDynamic(dst, calleeReg, argRegs.toIntArray(), line = line)
        return dst
    }

    private fun lowerFirstClassCallable(expr: PhpCallExpr, ctx: FnLoweringContext, line: Int): Int {
        val (kind, targetReg) = when (val c = expr.callee) {
            is PhpNameExpr -> 0 to emitConstStr(ctx, ctx.resolveFunctionName(c), line)
            else -> 3 to lowerExpr(c, ctx)
        }
        return emitIntrinsic(
            ctx,
            "__kphp_first_class_callable",
            listOf(emitConstI64(ctx, kind.toLong(), line), targetReg, emitConstNull(ctx, line)),
            line
        )
    }

    private fun lowerMethodCallExpr(
        target: PhpExpression,
        methodExpr: PhpExpression,
        arguments: List<PhpArgumentNode>,
        isFirstClass: Boolean,
        nullsafe: Boolean,
        ctx: FnLoweringContext,
        line: Int
    ): Int {
        val b = ctx.builder
        val recvReg = lowerExpr(target, ctx)
        if (isFirstClass) {
            val mReg = when (methodExpr) {
                is PhpNameExpr -> emitConstStr(ctx, methodExpr.name, line)
                else -> lowerExpr(methodExpr, ctx)
            }
            return emitIntrinsic(ctx, "__kphp_first_class_callable", listOf(emitConstI64(ctx, 1L, line), recvReg, mReg), line)
        }
        if (nullsafe) {
            val mReg = when (methodExpr) {
                is PhpNameExpr -> emitConstStr(ctx, methodExpr.name, line)
                else -> lowerExpr(methodExpr, ctx)
            }
            val argRegs = arguments.map { if (it.byRef) lowerLvalueRef(it.value, ctx, line) else lowerExpr(it.value, ctx) }
            return emitIntrinsic(ctx, "__kphp_nullsafe_call", listOf(recvReg, mReg) + argRegs, line)
        }
        if (arguments.any { it.name != null || it.unpack }) {
            val mReg = when (methodExpr) {
                is PhpNameExpr -> emitConstStr(ctx, methodExpr.name, line)
                else -> lowerExpr(methodExpr, ctx)
            }
            return emitNamedCallIntrinsic(1, recvReg, mReg, arguments, ctx, line)
        }
        val argRegs = arguments.map { if (it.byRef) lowerLvalueRef(it.value, ctx, line) else lowerExpr(it.value, ctx) }
        val dst = b.allocReg(DynamoType.Dynamic)
        if (methodExpr is PhpNameExpr) {
            b.callMethodIc(dst, recvReg, methodExpr.name.lowercase(), argRegs.toIntArray(), line = line)
        } else {
            val mReg = lowerExpr(methodExpr, ctx)
            b.callDynamic(dst, mReg, argRegs.toIntArray(), receiverReg = recvReg, line = line)
        }
        return dst
    }

    private fun lowerStaticCallExpr(expr: PhpStaticCallExpr, ctx: FnLoweringContext, line: Int): Int {
        val clsReg = lowerClassRefAsString(expr.classRef, ctx, line)
        val mReg = when (expr.method) {
            is PhpNameExpr -> emitConstStr(ctx, (expr.method as PhpNameExpr).name.lowercase(), line)
            else -> lowerExpr(expr.method, ctx)
        }
        if (expr.isFirstClassCallable) {
            return emitIntrinsicOp(ctx, KphpIntrinsicOp.FIRST_CLASS_CALLABLE, listOf(emitConstI64(ctx, 2L, line), clsReg, mReg), line)
        }
        if (expr.arguments.any { it.name != null || it.unpack }) {
            return emitNamedCallIntrinsic(2, clsReg, mReg, expr.arguments, ctx, line)
        }
        val argRegs = expr.arguments.map { if (it.byRef) lowerLvalueRef(it.value, ctx, line) else lowerExpr(it.value, ctx) }
        return emitIntrinsicOp(ctx, KphpIntrinsicOp.STATIC_CALL, listOf(clsReg, mReg) + argRegs, line)
    }

    private fun lowerNewExpr(expr: PhpNewExpr, ctx: FnLoweringContext, line: Int): Int {
        val b = ctx.builder
        val anon = expr.anonymousClass
        if (anon != null) {
            val anonName = "AnonymousClass_${ctx.moduleState.nextId++}"
            val namedDecl = anon.copy(name = anonName)
            lowerClassDecl(namedDecl, ctx)
            val argRegs = expr.arguments.map { if (it.byRef) lowerLvalueRef(it.value, ctx, line) else lowerExpr(it.value, ctx) }
            return emitIntrinsicOp(ctx, KphpIntrinsicOp.NEW_ANON_CLASS, listOf(emitConstStr(ctx, anonName, line)) + argRegs, line)
        }
        val classRef = expr.classRef ?: throw IllegalStateException("PhpNewExpr missing classRef")
        if (expr.arguments.any { it.name != null || it.unpack }) {
            val clsReg = lowerClassRefAsString(classRef, ctx, line)
            return emitNamedCallIntrinsic(3, clsReg, emitConstNull(ctx, line), expr.arguments, ctx, line)
        }
        val argRegs = expr.arguments.map { if (it.byRef) lowerLvalueRef(it.value, ctx, line) else lowerExpr(it.value, ctx) }
        if (classRef is PhpNameExpr) {
            val resolved = ctx.resolveClassName(classRef)
            val canon = PhpIdentifiers.normalizeRegistryName(resolved)
            val declClass = ctx.moduleState.declaredClassesByCanonical[canon]
            if (declClass != null && !requiresPhpObjectRuntime(declClass)) {
                val ctorMethod = declClass.members.filterIsInstance<PhpMethodDecl>()
                    .firstOrNull { it.name.equals("__construct", ignoreCase = true) }
                val ctorParams = ctorMethod?.params.orEmpty()
                val hasVariadic = ctorParams.any { it.variadic }
                val hasByRefCtorParam = ctorParams.any { it.byRef }
                if (!hasVariadic && !hasByRefCtorParam && argRegs.size <= ctorParams.size) {
                    val paddedArgs = ArrayList<Int>(ctorParams.size)
                    for (i in ctorParams.indices) {
                        if (i < argRegs.size) {
                            paddedArgs.add(argRegs[i])
                        } else {
                            val defExpr = ctorParams[i].defaultValue
                            paddedArgs.add(if (defExpr != null) lowerExpr(defExpr, ctx) else emitConstNull(ctx, line))
                        }
                    }
                    val fqn = ctx.moduleState.declaredClassFqnByCanonical[canon] ?: resolved
                    val dynamoType = toDynamoTypeName(fqn, ctx.moduleState.packageName)
                    val dst = b.allocReg(DynamoType.Ref(dynamoType))
                    ctx.regScalarTypes[dst] = DynamoType.Ref(dynamoType)
                    b.newInstance(dst, dynamoType, paddedArgs.toIntArray(), line)
                    return dst
                }
            }
            val preLoweredClassName = if (canon in setOf("self", "static", "parent")) canon else resolved
            val clsNameReg = emitConstStr(ctx, preLoweredClassName, line)
            return emitIntrinsicOp(ctx, KphpIntrinsicOp.NEW_INSTANCE, listOf(clsNameReg) + argRegs, line)
        }
        val clsNameReg = lowerExpr(classRef, ctx)
        return emitIntrinsicOp(ctx, KphpIntrinsicOp.NEW_INSTANCE, listOf(clsNameReg) + argRegs, line)
    }

    private fun emitNamedCallIntrinsic(
        kind: Int,
        targetA: Int,
        targetB: Int,
        arguments: List<PhpArgumentNode>,
        ctx: FnLoweringContext,
        line: Int
    ): Int {
        val packed = ArrayList<Int>(3 + arguments.size * 3)
        packed.add(emitConstI64(ctx, kind.toLong(), line))
        packed.add(targetA)
        packed.add(targetB)
        for (arg in arguments) {
            packed.add(arg.name?.let { emitConstStr(ctx, it, line) } ?: emitConstNull(ctx, line))
            packed.add(emitConstBool(ctx, arg.unpack, line))
            packed.add(if (arg.byRef) lowerLvalueRef(arg.value, ctx, line) else lowerExpr(arg.value, ctx))
        }
        return emitIntrinsic(ctx, "__kphp_call_named", packed, line)
    }

    private fun lowerArrayExpr(expr: PhpArrayExpr, ctx: FnLoweringContext, line: Int): Int {
        val b = ctx.builder
        if (expr.items.isEmpty()) {
            val dst = b.allocReg(DynamoType.Dynamic)
            b.newArray(dst, IntArray(0), line)
            return dst
        }
        extractConstantArrayPayload(expr)?.let { (payload, cacheKey) ->
            val desc = KphpArtifactKinds.constArrayTemplateDescriptor(cacheKey, payload.entries)
            ctx.moduleState.precompiledArtifacts.add(desc)
            val dst = b.allocReg(DynamoType.Dynamic)
            b.loadPrecompiledObject(dst, desc, line)
            return dst
        }
        val hasKeysOrSpecial = expr.items.any { it.key != null || it.byRef || it.unpack }
        if (!hasKeysOrSpecial) {
            val elemRegs = expr.items.map { lowerExpr(it.value, ctx) }
            val dst = b.allocReg(DynamoType.Dynamic)
            b.newArray(dst, elemRegs.toIntArray(), line)
            return dst
        }
        val packed = ArrayList<Int>(expr.items.size * 3)
        for (item in expr.items) {
            val mode = when {
                item.unpack -> 2
                item.byRef && item.key != null -> 4
                item.byRef -> 3
                item.key != null -> 1
                else -> 0
            }
            packed.add(emitConstI64(ctx, mode.toLong(), item.span.startLine))
            packed.add(item.key?.let { lowerExpr(it, ctx) } ?: emitConstNull(ctx, item.span.startLine))
            val valReg = if (item.byRef) lowerLvalueRef(item.value, ctx, item.span.startLine) else lowerExpr(item.value, ctx)
            packed.add(valReg)
        }
        return emitIntrinsicOp(ctx, KphpIntrinsicOp.ARRAY_BUILD, packed, line)
    }

    private fun lowerIssetExpr(expr: PhpIssetExpr, ctx: FnLoweringContext, line: Int): Int {
        val b = ctx.builder
        if (expr.expressions.isEmpty()) return emitConstBool(ctx, false, line)
        if (expr.expressions.size == 1) return lowerSingleIsset(expr.expressions[0], ctx, line)
        val outReg = b.allocReg(DynamoType.Dynamic)
        val endBlock = b.createBlock("isset_end")
        val failBlock = b.createBlock("isset_false")
        for ((idx, arg) in expr.expressions.withIndex()) {
            val ok = lowerSingleIsset(arg, ctx, line)
            val next = if (idx == expr.expressions.lastIndex) endBlock else b.createBlock("isset_next_$idx")
            if (idx == expr.expressions.lastIndex) {
                b.move(outReg, ok, line)
                b.jump(endBlock, line)
            } else {
                b.branchIfFalse(ok, failBlock, next, line)
                b.switchToBlock(next)
            }
        }
        b.switchToBlock(failBlock)
        b.constBool(outReg, false, line)
        b.jump(endBlock, line)
        b.switchToBlock(endBlock)
        return outReg
    }

    private fun lowerSingleIsset(target: PhpExpression, ctx: FnLoweringContext, line: Int): Int {
        val b = ctx.builder
        return when (target) {
            is PhpVariableExpr -> {
                val name = target.name
                if (ctx.isTopLevel || ctx.report.deoptRequired || name in PhpScopeUsageAnalyzer.SUPERGLOBALS) {
                    emitIntrinsic(ctx, "__kphp_isset_var", listOf(emitConstStr(ctx, name, line)), line)
                } else {
                    val v = lowerVariableRead(name, ctx, line)
                    val nullReg = emitConstNull(ctx, line)
                    val res = b.allocReg(DynamoType.Dynamic)
                    b.dynBinary(DynamoOpcode.DYN_STRICT_NE, res, v, nullReg, line)
                    res
                }
            }
            is PhpVariableVariableExpr -> {
                val nReg = lowerExpr(target.nameExpression, ctx)
                emitIntrinsic(ctx, "__kphp_isset_var_var", listOf(nReg), line)
            }
            is PhpArrayDimFetchExpr -> {
                val cReg = lowerSilentChain(target.target, ctx, line)
                val kReg = target.index?.let { lowerExpr(it, ctx) } ?: emitConstNull(ctx, line)
                emitIntrinsic(ctx, "__kphp_isset_idx", listOf(cReg, kReg), line)
            }
            is PhpPropertyFetchExpr -> {
                val tReg = lowerSilentChain(target.target, ctx, line)
                val pReg = when (target.property) {
                    is PhpNameExpr -> emitConstStr(ctx, (target.property as PhpNameExpr).name, line)
                    else -> lowerExpr(target.property, ctx)
                }
                emitIntrinsic(ctx, "__kphp_isset_prop", listOf(tReg, pReg), line)
            }
            is PhpStaticPropertyFetchExpr -> {
                val clsReg = lowerClassRefAsString(target.classRef, ctx, line)
                val pReg = when (target.property) {
                    is PhpNameExpr -> emitConstStr(ctx, (target.property as PhpNameExpr).name, line)
                    is PhpVariableExpr -> emitConstStr(ctx, (target.property as PhpVariableExpr).name, line)
                    else -> lowerExpr(target.property, ctx)
                }
                emitIntrinsic(ctx, "__kphp_isset_static", listOf(clsReg, pReg), line)
            }
            else -> {
                val v = lowerExpr(target, ctx)
                val nullReg = emitConstNull(ctx, line)
                val res = b.allocReg(DynamoType.Dynamic)
                b.dynBinary(DynamoOpcode.DYN_STRICT_NE, res, v, nullReg, line)
                res
            }
        }
    }

    private fun lowerSilentChain(expr: PhpExpression, ctx: FnLoweringContext, line: Int): Int = when (expr) {
        is PhpPropertyFetchExpr -> {
            val tReg = lowerSilentChain(expr.target, ctx, line)
            val pReg = when (expr.property) {
                is PhpNameExpr -> emitConstStr(ctx, (expr.property as PhpNameExpr).name, line)
                else -> lowerExpr(expr.property, ctx)
            }
            emitIntrinsic(ctx, "__kphp_silent_get_prop", listOf(tReg, pReg), line)
        }
        is PhpArrayDimFetchExpr -> {
            val cReg = lowerSilentChain(expr.target, ctx, line)
            val kReg = expr.index?.let { lowerExpr(it, ctx) } ?: emitConstNull(ctx, line)
            emitIntrinsic(ctx, "__kphp_silent_get_idx", listOf(cReg, kReg), line)
        }
        else -> lowerExpr(expr, ctx)
    }

    private fun lowerEmptyExpr(expr: PhpEmptyExpr, ctx: FnLoweringContext, line: Int): Int {
        val b = ctx.builder
        val outReg = b.allocReg(DynamoType.Dynamic)
        val issetReg = lowerSingleIsset(expr.expression, ctx, line)
        val checkValBlock = b.createBlock("empty_val")
        val isEmptyBlock = b.createBlock("empty_true")
        val endBlock = b.createBlock("empty_end")
        b.branchIfFalse(issetReg, isEmptyBlock, checkValBlock, line)

        b.switchToBlock(checkValBlock)
        val vReg = lowerExpr(expr.expression, ctx)
        val notReg = b.allocReg(DynamoType.Dynamic)
        b.dynUnary(DynamoOpcode.DYN_NOT, notReg, vReg, line)
        b.move(outReg, notReg, line)
        b.jump(endBlock, line)

        b.switchToBlock(isEmptyBlock)
        b.constBool(outReg, true, line)
        b.jump(endBlock, line)

        b.switchToBlock(endBlock)
        return outReg
    }

    private fun lowerUnsetTarget(target: PhpExpression, ctx: FnLoweringContext, line: Int) {
        val b = ctx.builder
        when (target) {
            is PhpVariableExpr -> {
                val name = target.name
                if (ctx.isTopLevel || ctx.report.deoptRequired || name in PhpScopeUsageAnalyzer.SUPERGLOBALS) {
                    emitIntrinsic(ctx, "__kphp_unset_var", listOf(emitConstStr(ctx, name, line)), line)
                } else {
                    ctx.localCellRegs.remove(name)
                    val nullReg = emitConstNull(ctx, line)
                    assignLocalByName(name, nullReg, byRef = false, ctx = ctx, line = line)
                }
            }
            is PhpVariableVariableExpr -> {
                val nReg = lowerExpr(target.nameExpression, ctx)
                emitIntrinsic(ctx, "__kphp_unset_var_var", listOf(nReg), line)
            }
            is PhpArrayDimFetchExpr -> {
                val cReg = lowerExpr(target.target, ctx)
                val kReg = target.index?.let { lowerExpr(it, ctx) } ?: emitConstNull(ctx, line)
                val dst = b.allocReg(DynamoType.Bool)
                b.deleteIndex(dst, cReg, kReg, line)
            }
            is PhpPropertyFetchExpr -> {
                val tReg = lowerExpr(target.target, ctx)
                if (target.property is PhpNameExpr) {
                    val dst = b.allocReg(DynamoType.Bool)
                    b.deleteProp(dst, tReg, (target.property as PhpNameExpr).name, line)
                }
            }
            else -> Unit
        }
    }

    private fun lowerIncludeExpr(expr: PhpIncludeExpr, ctx: FnLoweringContext, line: Int): Int {
        val b = ctx.builder
        val litPath = (expr.expression as? PhpStringLit)?.value
        if (litPath != null) {
            val helperUnit = ctx.moduleState.helperUnitIdsByPath[normalizePathKey(litPath)]
            if (helperUnit != null) {
                val isOnce = expr.kind == PhpIncludeKind.INCLUDE_ONCE || expr.kind == PhpIncludeKind.REQUIRE_ONCE
                if (isOnce) {
                    val shouldRun = emitIntrinsic(ctx, "__kphp_mark_included", listOf(emitConstStr(ctx, helperUnit.sourcePath, line)), line)
                    val runBlock = b.createBlock("inc_run")
                    val skipBlock = b.createBlock("inc_skip")
                    val endBlock = b.createBlock("inc_end")
                    val outReg = b.allocReg(DynamoType.Dynamic)
                    b.branchIfFalse(shouldRun, skipBlock, runBlock, line)

                    b.switchToBlock(runBlock)
                    val res = b.allocReg(DynamoType.Dynamic)
                    b.callDirect(res, helperUnit.id, IntArray(0), line)
                    b.move(outReg, res, line)
                    b.jump(endBlock, line)

                    b.switchToBlock(skipBlock)
                    b.constBool(outReg, true, line)
                    b.jump(endBlock, line)

                    b.switchToBlock(endBlock)
                    return outReg
                }
                val dst = b.allocReg(DynamoType.Dynamic)
                b.callDirect(dst, helperUnit.id, IntArray(0), line)
                return dst
            }
        }
        val pathReg = lowerExpr(expr.expression, ctx)
        val intrinsic = when (expr.kind) {
            PhpIncludeKind.INCLUDE -> "__kphp_include"
            PhpIncludeKind.INCLUDE_ONCE -> "__kphp_include_once"
            PhpIncludeKind.REQUIRE -> "__kphp_require"
            PhpIncludeKind.REQUIRE_ONCE -> "__kphp_require_once"
        }
        return emitIntrinsic(ctx, intrinsic, listOf(pathReg), line)
    }

    private fun lowerEncapsedParts(parts: List<PhpExpression>, ctx: FnLoweringContext, line: Int): Int {
        if (parts.isEmpty()) return emitConstStr(ctx, "", line)
        return lowerCollapsedStringParts(parts, ctx, line)
    }

    private fun lowerFunctionDecl(decl: PhpFunctionDecl, parentCtx: FnLoweringContext, addToModule: Boolean): DynamoFunctionDecl {
        val fqn = parentCtx.qualify(decl.name)
        val canonicalKey = PhpDeclaredSymbolCollector.qualifyLower("", fqn)
        val fnId = if (canonicalKey !in parentCtx.moduleState.userFunctionsByFqn) {
            canonicalKey
        } else {
            parentCtx.moduleState.freshId("fn_${sanitizeSymbol(fqn)}")
        }
        val report = scopeAnalyzer.analyzeFunction(decl)
        if (addToModule) {
            parentCtx.moduleState.userFunctionsByFqn[canonicalKey] = Triple(fnId, decl, report)
            parentCtx.moduleState.userFunctionsByFqn[fqn.lowercase()] = Triple(fnId, decl, report)
        }
        val compiledFn = lowerCallableBody(
            id = fnId,
            name = decl.name,
            params = decl.params,
            body = decl.body,
            report = report,
            parentCtx = parentCtx,
            ownerClassName = null,
            isStatic = true,
            captureNames = emptyList(),
            captureIsByRef = BooleanArray(0),
            span = decl.span
        )
        if (addToModule) {
            parentCtx.moduleState.functions.add(compiledFn)
            parentCtx.moduleState.exports.add(fqn)
            val paramDescs = decl.params.mapIndexed { idx, p ->
                val rawType = p.type?.let { formatTypeNodeName(it, parentCtx) }
                val (defLit, defInitFn) = compileDefaultInitExpr(null, "${fqn}_${p.name}", p.defaultValue, parentCtx)
                KphpStructuredClassDesc.ParamDesc(
                    name = p.name,
                    position = idx,
                    byRef = p.byRef,
                    isVariadic = p.variadic,
                    hasDefault = p.defaultValue != null,
                    defaultLiteral = defLit,
                    typeSpec = rawType?.let { parentCtx.moduleState.typeSpecPool.intern(it) },
                    defaultInitFnId = defInitFn
                )
            }
            val fnDesc = KphpStructuredClassDesc.FunctionMetaDesc(
                phpName = fqn,
                registryName = canonicalKey,
                compiledFnId = fnId,
                params = paramDescs,
                declFile = decl.span.file,
                declLine = decl.span.startLine
            )
            val artDesc = fnDesc.toArtifactDescriptor()
            parentCtx.moduleState.precompiledArtifacts.add(artDesc)
            val descReg = parentCtx.builder.allocReg(DynamoType.Dynamic)
            parentCtx.builder.loadPrecompiledObject(descReg, artDesc, decl.span.startLine)
            emitIntrinsicOp(parentCtx, KphpIntrinsicOp.REGISTER_FN_DESC, listOf(descReg), decl.span.startLine)
        }
        return compiledFn
    }

    private fun lowerClosureExpr(expr: PhpClosureExpr, parentCtx: FnLoweringContext, line: Int): Int {
        val report = scopeAnalyzer.analyzeClosure(expr)
        val captureNames = report.capturedValues
        val captureIsByRef = BooleanArray(captureNames.size) { i -> report.isCapturedByRef(captureNames[i]) }
        val fnId = parentCtx.moduleState.freshId("closure")
        val fnDecl = lowerCallableBody(
            id = fnId,
            name = fnId,
            params = expr.params,
            body = expr.body,
            report = report,
            parentCtx = parentCtx,
            ownerClassName = parentCtx.currentClassName,
            isStatic = expr.isStatic,
            captureNames = captureNames,
            captureIsByRef = captureIsByRef,
            span = expr.span
        )
        parentCtx.builder.addNestedFunction(fnDecl)

        val capRegs = IntArray(captureNames.size) { idx ->
            val capName = captureNames[idx]
            if (captureIsByRef[idx]) {
                lowerLvalueRef(PhpVariableExpr(capName, expr.span), parentCtx, line)
            } else {
                val v = lowerVariableRead(capName, parentCtx, line)
                emitIntrinsic(parentCtx, "__kphp_share_val", listOf(v), line)
            }
        }
        val dst = parentCtx.builder.allocReg(DynamoType.Dynamic)
        parentCtx.builder.makeClosure(dst, fnId, capRegs, line)
        return dst
    }

    private fun lowerArrowFunctionExpr(expr: PhpArrowFunctionExpr, parentCtx: FnLoweringContext, line: Int): Int {
        val report = scopeAnalyzer.analyzeArrowFunction(expr)
        val captureNames = report.capturedValues
        val captureIsByRef = BooleanArray(captureNames.size) { false }
        val fnId = parentCtx.moduleState.freshId("arrow")
        val retBody = listOf(PhpReturnStmt(expr.body, expr.span))
        val fnDecl = lowerCallableBody(
            id = fnId,
            name = fnId,
            params = expr.params,
            body = retBody,
            report = report,
            parentCtx = parentCtx,
            ownerClassName = parentCtx.currentClassName,
            isStatic = expr.isStatic,
            captureNames = captureNames,
            captureIsByRef = captureIsByRef,
            span = expr.span
        )
        parentCtx.builder.addNestedFunction(fnDecl)

        val capRegs = IntArray(captureNames.size) { idx ->
            val v = lowerVariableRead(captureNames[idx], parentCtx, line)
            emitIntrinsic(parentCtx, "__kphp_share_val", listOf(v), line)
        }
        val dst = parentCtx.builder.allocReg(DynamoType.Dynamic)
        parentCtx.builder.makeClosure(dst, fnId, capRegs, line)
        return dst
    }

    private fun lowerCallableBody(
        id: String,
        name: String,
        params: List<PhpParamNode>,
        body: List<PhpStatement>,
        report: PhpScopeUsageReport,
        parentCtx: FnLoweringContext,
        ownerClassName: String?,
        isStatic: Boolean,
        captureNames: List<String>,
        captureIsByRef: BooleanArray,
        span: PhpSourceSpan,
        passThisAsParam0: Boolean = false
    ): DynamoFunctionDecl {
        if (report.isGenerator) {
            return lowerGeneratorCallable(
                id = id,
                name = name,
                params = params,
                body = body,
                report = report,
                parentCtx = parentCtx,
                ownerClassName = ownerClassName,
                isStatic = isStatic,
                captureNames = captureNames,
                captureIsByRef = captureIsByRef,
                span = span,
                passThisAsParam0 = passThisAsParam0
            )
        }

        val hasExplicitThisParam = passThisAsParam0 && !isStatic && ownerClassName != null
        val paramOffset = if (hasExplicitThisParam) 1 else 0
        val dynamoParams = buildList {
            if (hasExplicitThisParam) {
                add(DynamoParamDecl(name = "__php_this", type = DynamoType.Dynamic))
            }
            for (p in params) {
                add(
                    DynamoParamDecl(
                        name = p.name,
                        type = DynamoType.Dynamic,
                        isVariadic = p.variadic,
                        isByRef = p.byRef
                    )
                )
            }
        }
        val builder = DynamoIrBuilder(
            id = id,
            name = name,
            params = dynamoParams,
            returnType = DynamoType.Dynamic,
            captureNames = captureNames,
            captureIsByRef = captureIsByRef,
            sourceSpan = toDynamoSpan(span)
        )
        builder.frameDescriptor = DynamoStackFrameDescriptor(
            canonicalId = id,
            originalClassName = ownerClassName,
            originalFunctionName = name,
            originalNamespace = parentCtx.namespace,
            sourceFile = span.file.takeIf { it != "<unknown>" } ?: parentCtx.moduleState.sourceFile,
            isStatic = isStatic,
            callKind = if (ownerClassName != null) "method" else "function"
        )
        builder.createBlock("entry")

        val fnCtx = FnLoweringContext(
            builder = builder,
            moduleState = parentCtx.moduleState,
            isTopLevel = false,
            report = report,
            namespace = parentCtx.namespace,
            currentClassName = ownerClassName,
            isStaticMethod = isStatic,
            useClassAliases = HashMap(parentCtx.useClassAliases),
            useFunctionAliases = HashMap(parentCtx.useFunctionAliases),
            useConstAliases = HashMap(parentCtx.useConstAliases)
        )
        preallocateLabels(body, fnCtx)

        if (hasExplicitThisParam) {
            val thisReg = builder.allocReg(DynamoType.Dynamic)
            builder.loadParam(thisReg, 0, span.startLine)
            fnCtx.thisReg = thisReg
        } else if (!isStatic && ownerClassName != null) {
            fnCtx.thisReg = emitIntrinsic(fnCtx, "__kphp_current_this", emptyList(), span.startLine)
        }

        var deoptTryStartBlock = -1
        if (report.deoptRequired) {
            parentCtx.moduleState.deoptFunctionIds.add(id)
            val loadedArgs = params.indices.map { idx ->
                val r = builder.allocReg(DynamoType.Dynamic)
                builder.loadParam(r, paramOffset + idx, span.startLine)
                r
            }
            emitIntrinsic(fnCtx, "__kphp_enter_frame", listOf(emitConstStr(fnCtx, name, span.startLine)) + loadedArgs, span.startLine)
            deoptTryStartBlock = builder.createBlock("deopt_try_start")
            builder.jump(deoptTryStartBlock, span.startLine)
            builder.switchToBlock(deoptTryStartBlock)
            for ((idx, p) in params.withIndex()) {
                val pReg = loadedArgs[idx]
                val effective = applyDefaultAndTypeCheck(pReg, idx, p, fnCtx, span.startLine)
                emitIntrinsic(fnCtx, "__kphp_bind_param", listOf(emitConstStr(fnCtx, p.name, span.startLine), effective, emitConstBool(fnCtx, p.byRef, span.startLine)), span.startLine)
            }
            for ((capIdx, capName) in captureNames.withIndex()) {
                val cReg = builder.allocReg(DynamoType.Dynamic)
                builder.loadParam(cReg, paramOffset + params.size + capIdx, span.startLine)
                emitIntrinsic(fnCtx, "__kphp_bind_param", listOf(emitConstStr(fnCtx, capName, span.startLine), cReg, emitConstBool(fnCtx, captureIsByRef[capIdx], span.startLine)), span.startLine)
            }
        } else {
            for ((idx, p) in params.withIndex()) {
                val pReg = builder.allocReg(DynamoType.Dynamic)
                builder.loadParam(pReg, paramOffset + idx, span.startLine)
                if (p.byRef) {
                    val cellReg = emitIntrinsic(fnCtx, "__kphp_ensure_cell", listOf(pReg), span.startLine)
                    val curValReg = builder.allocReg(DynamoType.Dynamic)
                    builder.loadCell(curValReg, cellReg, span.startLine)
                    val checked = applyDefaultAndTypeCheck(curValReg, idx, p, fnCtx, span.startLine)
                    builder.storeCell(cellReg, checked, span.startLine)
                    fnCtx.localCellRegs[p.name] = cellReg
                } else {
                    val effective = applyDefaultAndTypeCheck(pReg, idx, p, fnCtx, span.startLine)
                    if (report.needsCell(p.name)) {
                        val c = builder.allocReg(DynamoType.Dynamic)
                        builder.allocCell(c, effective, span.startLine)
                        fnCtx.localCellRegs[p.name] = c
                    } else {
                        fnCtx.localValRegs[p.name] = effective
                    }
                }
            }
            for ((capIdx, capName) in captureNames.withIndex()) {
                val rawCap = builder.allocReg(DynamoType.Dynamic)
                builder.loadParam(rawCap, paramOffset + params.size + capIdx, span.startLine)
                if (captureIsByRef[capIdx]) {
                    fnCtx.localCellRegs[capName] = rawCap
                } else if (report.needsCell(capName)) {
                    val c = builder.allocReg(DynamoType.Dynamic)
                    builder.allocCell(c, rawCap, span.startLine)
                    fnCtx.localCellRegs[capName] = c
                } else {
                    fnCtx.localValRegs[capName] = rawCap
                }
            }
            for (localName in report.locals) {
                if (localName !in fnCtx.localValRegs && localName !in fnCtx.localCellRegs) {
                    if (report.needsCell(localName)) {
                        val c = builder.allocReg(DynamoType.Dynamic)
                        val n = emitConstNull(fnCtx, span.startLine)
                        builder.allocCell(c, n, span.startLine)
                        fnCtx.localCellRegs[localName] = c
                    } else {
                        val r = builder.allocReg(DynamoType.Dynamic)
                        builder.constNull(r, span.startLine)
                        fnCtx.localValRegs[localName] = r
                    }
                }
            }
        }

        lowerStatements(body, fnCtx)
        if (!builder.blockHasTerminator()) {
            val rNull = emitConstNull(fnCtx, span.startLine)
            emitReturnWithCleanup(fnCtx, rNull, span.startLine)
        }
        if (deoptTryStartBlock >= 0) {
            val deoptTryEndBlock = builder.blockCount - 1
            val unwindCatchBlock = builder.createBlock("deopt_unwind_catch")
            val excReg = builder.allocReg(DynamoType.Dynamic)
            builder.addTryRegion(
                tryStartBlock = deoptTryStartBlock,
                tryEndBlock = deoptTryEndBlock,
                catchBlock = unwindCatchBlock,
                catchReg = excReg,
                catchTypeFqn = null
            )
            builder.switchToBlock(unwindCatchBlock)
            builder.catchException(excReg, span.startLine)
            emitIntrinsic(fnCtx, "__kphp_exit_frame", emptyList(), span.startLine)
            builder.throwEx(excReg, span.startLine)
        }
        return builder.build()
    }

    private fun lowerGeneratorCallable(
        id: String,
        name: String,
        params: List<PhpParamNode>,
        body: List<PhpStatement>,
        report: PhpScopeUsageReport,
        parentCtx: FnLoweringContext,
        ownerClassName: String?,
        isStatic: Boolean,
        captureNames: List<String>,
        captureIsByRef: BooleanArray,
        span: PhpSourceSpan,
        passThisAsParam0: Boolean = false
    ): DynamoFunctionDecl {
        val stepFnId = "${id}_genstep_${parentCtx.moduleState.nextId++}"
        val stepParams = listOf(
            DynamoParamDecl("__genId", DynamoType.Dynamic),
            DynamoParamDecl("__state", DynamoType.Dynamic),
            DynamoParamDecl("__sent", DynamoType.Dynamic),
            DynamoParamDecl("__thrown", DynamoType.Dynamic)
        )
        val stepBuilder = DynamoIrBuilder(
            id = stepFnId,
            name = stepFnId,
            params = stepParams,
            returnType = DynamoType.Dynamic,
            sourceSpan = toDynamoSpan(span)
        )
        val entryBlock = stepBuilder.createBlock("entry")
        val stepCtx = FnLoweringContext(
            builder = stepBuilder,
            moduleState = parentCtx.moduleState,
            isTopLevel = false,
            report = report,
            namespace = parentCtx.namespace,
            currentClassName = ownerClassName,
            isStaticMethod = isStatic,
            useClassAliases = HashMap(parentCtx.useClassAliases),
            useFunctionAliases = HashMap(parentCtx.useFunctionAliases),
            useConstAliases = HashMap(parentCtx.useConstAliases),
            generatorMode = true
        )
        stepCtx.genIdReg = stepBuilder.allocReg(DynamoType.Dynamic).also { stepBuilder.loadParam(it, 0, span.startLine) }
        stepCtx.genStateReg = stepBuilder.allocReg(DynamoType.Dynamic).also { stepBuilder.loadParam(it, 1, span.startLine) }
        stepCtx.genSentReg = stepBuilder.allocReg(DynamoType.Dynamic).also { stepBuilder.loadParam(it, 2, span.startLine) }
        stepCtx.genThrownReg = stepBuilder.allocReg(DynamoType.Dynamic).also { stepBuilder.loadParam(it, 3, span.startLine) }

        if (!isStatic && ownerClassName != null) {
            val thisKey = emitConstStr(stepCtx, "__this", span.startLine)
            val tReg = stepBuilder.allocReg(DynamoType.Dynamic)
            stepBuilder.getIndex(tReg, stepCtx.genStateReg, thisKey, span.startLine)
            stepCtx.thisReg = tReg
        }
        for (localName in report.locals) {
            val cell = emitIntrinsic(
                stepCtx,
                "__kphp_idx_ref",
                listOf(stepCtx.genStateReg, emitConstStr(stepCtx, "var:$localName", span.startLine)),
                span.startLine
            )
            stepCtx.localCellRegs[localName] = cell
        }

        val startBodyBlock = stepBuilder.createBlock("gen_start")
        preallocateLabels(body, stepCtx)
        stepBuilder.switchToBlock(startBodyBlock)
        lowerStatements(body, stepCtx)
        if (!stepBuilder.blockHasTerminator()) {
            val rNull = emitConstNull(stepCtx, span.startLine)
            emitReturnWithCleanup(stepCtx, rNull, span.startLine)
        }

        // Now patch entry block to dispatch statePc to startBodyBlock or resume blocks
        stepBuilder.switchToBlock(entryBlock)
        val pcKey = emitConstStr(stepCtx, "__pc", span.startLine)
        val pcReg = stepBuilder.allocReg(DynamoType.Dynamic)
        stepBuilder.getIndex(pcReg, stepCtx.genStateReg, pcKey, span.startLine)
        for ((stateId, resumeBlock) in stepCtx.yieldResumeBlocks) {
            val idLit = emitConstI64(stepCtx, stateId.toLong(), span.startLine)
            val eqReg = stepBuilder.allocReg(DynamoType.Dynamic)
            stepBuilder.dynBinary(DynamoOpcode.DYN_EQ, eqReg, pcReg, idLit, span.startLine)
            val nextChk = stepBuilder.createBlock("gen_chk_$stateId")
            stepBuilder.branchIfTrue(eqReg, resumeBlock, nextChk, span.startLine)
            stepBuilder.switchToBlock(nextChk)
        }
        stepBuilder.jump(startBodyBlock, span.startLine)

        val stepDecl = stepBuilder.build()
        parentCtx.moduleState.functions.add(stepDecl)

        // Outer generator factory function
        val hasExplicitThisParam = passThisAsParam0 && !isStatic && ownerClassName != null
        val paramOffset = if (hasExplicitThisParam) 1 else 0
        val outerParams = buildList {
            if (hasExplicitThisParam) {
                add(DynamoParamDecl(name = "__php_this", type = DynamoType.Dynamic))
            }
            for (p in params) {
                add(
                    DynamoParamDecl(
                        name = p.name,
                        type = DynamoType.Dynamic,
                        isVariadic = p.variadic,
                        isByRef = p.byRef
                    )
                )
            }
        }
        val outerBuilder = DynamoIrBuilder(
            id = id,
            name = name,
            params = outerParams,
            returnType = DynamoType.Dynamic,
            captureNames = captureNames,
            captureIsByRef = captureIsByRef,
            sourceSpan = toDynamoSpan(span)
        )
        outerBuilder.createBlock("entry")
        val outerCtx = FnLoweringContext(
            builder = outerBuilder,
            moduleState = parentCtx.moduleState,
            isTopLevel = false,
            report = report,
            namespace = parentCtx.namespace,
            currentClassName = ownerClassName,
            isStaticMethod = isStatic
        )
        val stateArrReg = emitIntrinsic(outerCtx, "__kphp_array_new", emptyList(), span.startLine)
        outerBuilder.setIndex(stateArrReg, emitConstStr(outerCtx, "__pc", span.startLine), emitConstI64(outerCtx, 0L, span.startLine), span.startLine)
        if (hasExplicitThisParam) {
            val thisReg = outerBuilder.allocReg(DynamoType.Dynamic)
            outerBuilder.loadParam(thisReg, 0, span.startLine)
            outerBuilder.setIndex(stateArrReg, emitConstStr(outerCtx, "__this", span.startLine), thisReg, span.startLine)
        } else if (!isStatic && ownerClassName != null) {
            val thisReg = emitIntrinsic(outerCtx, "__kphp_current_this", emptyList(), span.startLine)
            outerBuilder.setIndex(stateArrReg, emitConstStr(outerCtx, "__this", span.startLine), thisReg, span.startLine)
        }
        for ((idx, p) in params.withIndex()) {
            val pReg = outerBuilder.allocReg(DynamoType.Dynamic)
            outerBuilder.loadParam(pReg, paramOffset + idx, span.startLine)
            val eff = applyDefaultAndTypeCheck(pReg, idx, p, outerCtx, span.startLine)
            outerBuilder.setIndex(stateArrReg, emitConstStr(outerCtx, "var:${p.name}", span.startLine), eff, span.startLine)
        }
        for ((capIdx, capName) in captureNames.withIndex()) {
            val cReg = outerBuilder.allocReg(DynamoType.Dynamic)
            outerBuilder.loadParam(cReg, paramOffset + params.size + capIdx, span.startLine)
            if (captureIsByRef[capIdx]) {
                val cellVal = outerBuilder.allocReg(DynamoType.Dynamic)
                outerBuilder.loadCell(cellVal, cReg, span.startLine)
                outerBuilder.setIndex(stateArrReg, emitConstStr(outerCtx, "var:$capName", span.startLine), cellVal, span.startLine)
            } else {
                outerBuilder.setIndex(stateArrReg, emitConstStr(outerCtx, "var:$capName", span.startLine), cReg, span.startLine)
            }
        }
        val genObjReg = emitIntrinsic(outerCtx, "__kphp_make_generator", listOf(emitConstStr(outerCtx, stepFnId, span.startLine), stateArrReg), span.startLine)
        outerBuilder.ret(genObjReg, span.startLine)
        return outerBuilder.build()
    }

    private fun lowerYieldExpr(expr: PhpYieldExpr, ctx: FnLoweringContext, line: Int): Int {
        val b = ctx.builder
        val keyReg = expr.key?.let { lowerExpr(it, ctx) } ?: emitConstNull(ctx, line)
        val valReg = expr.value?.let { lowerExpr(it, ctx) } ?: emitConstNull(ctx, line)
        val nextStateId = ctx.yieldResumeBlocks.size + 1
        val resumeBlock = b.createBlock("gen_resume_$nextStateId")
        val checkThrowBlock = b.createBlock("gen_throwchk_$nextStateId")
        val throwBlock = b.createBlock("gen_dothrow_$nextStateId")
        val contBlock = b.createBlock("gen_cont_$nextStateId")
        ctx.yieldResumeBlocks.add(nextStateId to resumeBlock)

        b.setIndex(ctx.genStateReg, emitConstStr(ctx, "__pc", line), emitConstI64(ctx, nextStateId.toLong(), line), line)
        emitIntrinsic(ctx, "__kphp_gen_yield", listOf(ctx.genIdReg, keyReg, valReg), line)
        b.ret(valReg, line)

        b.switchToBlock(resumeBlock)
        val nullReg = emitConstNull(ctx, line)
        val hasThrown = b.allocReg(DynamoType.Dynamic)
        b.dynBinary(DynamoOpcode.DYN_STRICT_NE, hasThrown, ctx.genThrownReg, nullReg, line)
        b.branchIfTrue(hasThrown, throwBlock, checkThrowBlock, line)

        b.switchToBlock(throwBlock)
        b.throwEx(ctx.genThrownReg, line)

        b.switchToBlock(checkThrowBlock)
        b.jump(contBlock, line)

        b.switchToBlock(contBlock)
        val sentOut = b.allocReg(DynamoType.Dynamic)
        b.move(sentOut, ctx.genSentReg, line)
        return sentOut
    }

    private fun lowerYieldFromExpr(expr: PhpYieldFromExpr, ctx: FnLoweringContext, line: Int): Int {
        val b = ctx.builder
        val iterReg = lowerExpr(expr.expression, ctx)
        val entriesArr = emitIntrinsic(ctx, "__kphp_gen_yield_from_entries", listOf(iterReg), line)
        val sizeReg = emitIntrinsic(ctx, "count", listOf(entriesArr), line)
        val uid = ctx.moduleState.nextId++
        val idxKey = "__yf_idx_$uid"
        val entriesKey = "__yf_ent_$uid"
        val sizeKey = "__yf_sz_$uid"
        b.setIndex(ctx.genStateReg, emitConstStr(ctx, entriesKey, line), entriesArr, line)
        b.setIndex(ctx.genStateReg, emitConstStr(ctx, sizeKey, line), sizeReg, line)
        b.setIndex(ctx.genStateReg, emitConstStr(ctx, idxKey, line), emitConstI64(ctx, 0L, line), line)

        val condBlock = b.createBlock("yf_cond_$uid")
        val bodyBlock = b.createBlock("yf_body_$uid")
        val endBlock = b.createBlock("yf_end_$uid")

        b.jump(condBlock, line)
        b.switchToBlock(condBlock)
        val curIdx = b.allocReg(DynamoType.Dynamic)
        b.getIndex(curIdx, ctx.genStateReg, emitConstStr(ctx, idxKey, line), line)
        val curSize = b.allocReg(DynamoType.Dynamic)
        b.getIndex(curSize, ctx.genStateReg, emitConstStr(ctx, sizeKey, line), line)
        val cond = b.allocReg(DynamoType.Dynamic)
        b.dynBinary(DynamoOpcode.DYN_LT, cond, curIdx, curSize, line)
        b.branchIfFalse(cond, endBlock, bodyBlock, line)

        b.switchToBlock(bodyBlock)
        val curEntries = b.allocReg(DynamoType.Dynamic)
        b.getIndex(curEntries, ctx.genStateReg, emitConstStr(ctx, entriesKey, line), line)
        val curIdx2 = b.allocReg(DynamoType.Dynamic)
        b.getIndex(curIdx2, ctx.genStateReg, emitConstStr(ctx, idxKey, line), line)
        val pairReg = b.allocReg(DynamoType.Dynamic)
        b.getIndex(pairReg, curEntries, curIdx2, line)
        val kReg = b.allocReg(DynamoType.Dynamic)
        val vReg = b.allocReg(DynamoType.Dynamic)
        b.getIndex(kReg, pairReg, emitConstI64(ctx, 0L, line), line)
        b.getIndex(vReg, pairReg, emitConstI64(ctx, 1L, line), line)

        val nextIdx = b.allocReg(DynamoType.Dynamic)
        b.dynBinary(DynamoOpcode.DYN_ADD, nextIdx, curIdx2, emitConstI64(ctx, 1L, line), line)
        b.setIndex(ctx.genStateReg, emitConstStr(ctx, idxKey, line), nextIdx, line)

        val nextStateId = ctx.yieldResumeBlocks.size + 1
        val resumeBlock = b.createBlock("yf_resume_$nextStateId")
        ctx.yieldResumeBlocks.add(nextStateId to resumeBlock)
        b.setIndex(ctx.genStateReg, emitConstStr(ctx, "__pc", line), emitConstI64(ctx, nextStateId.toLong(), line), line)
        emitIntrinsic(ctx, "__kphp_gen_yield", listOf(ctx.genIdReg, kReg, vReg), line)
        b.ret(vReg, line)

        b.switchToBlock(resumeBlock)
        b.jump(condBlock, line)

        b.switchToBlock(endBlock)
        return emitConstNull(ctx, line)
    }

    private fun lowerInterfaceDecl(decl: PhpInterfaceDecl, ctx: FnLoweringContext) {
        val fqn = ctx.qualify(decl.name)
        val line = decl.span.startLine
        ctx.moduleState.declaredInterfaceNames.add(fqn)
        ctx.moduleState.declaredInterfaceFqnByCanonical[PhpIdentifiers.normalizeRegistryName(fqn)] = fqn
        val extendsNames = decl.extendsNames.map { ctx.resolveClassName(it) }
        val dynamoConsts = LinkedHashMap<String, Any?>()
        val dynamoMethods = mutableListOf<DynamoMethodDecl>()
        val constDescs = mutableListOf<KphpStructuredClassDesc.ConstDesc>()

        for (member in decl.members) {
            when (member) {
                is PhpClassConstDecl -> {
                    for (entry in member.entries) {
                        val (lit, defInitFn) = compileDefaultInitExpr(fqn, "const_${entry.name}", entry.value, ctx)
                        extractLiteralConstant(entry.value)?.let { dynamoConsts[entry.name] = it }
                        constDescs.add(
                            KphpStructuredClassDesc.ConstDesc(
                                name = entry.name,
                                literalValue = lit,
                                visibility = mapPhpVisibilityEnum(member.visibility),
                                isFinal = member.isFinal,
                                defaultInitFnId = defInitFn
                            )
                        )
                    }
                }
                is PhpMethodDecl -> dynamoMethods.add(lowerMethodSignatureOnly(fqn, member, ctx))
                else -> Unit
            }
        }

        val superIfaces = extendsNames.mapNotNull { resolveNativeJvmTypeName(it, ctx) }.distinct()
        ctx.moduleState.interfaces.add(
            DynamoInterfaceDecl(
                name = sanitizeSimpleName(fqn),
                packageName = toPackageName(fqn, ctx.moduleState.packageName),
                superInterfaces = superIfaces,
                methods = dynamoMethods,
                constants = dynamoConsts,
                sourceSpan = toDynamoSpan(decl.span)
            )
        )
        val ifaceDesc = KphpStructuredClassDesc.InterfaceMetaDesc(
            name = fqn,
            parentInterfaces = extendsNames,
            constants = constDescs
        )
        emitStructuredMetaDesc(ctx, ifaceDesc, line)
    }

    private fun lowerTraitDecl(decl: PhpTraitDecl, ctx: FnLoweringContext) {
        val fqn = ctx.qualify(decl.name)
        val line = decl.span.startLine
        val canon = PhpIdentifiers.normalizeRegistryName(fqn)
        ctx.moduleState.declaredTraitsByCanonical[canon] = decl
        ctx.moduleState.declaredTraitsNamespaceByCanonical[canon] = ctx.namespace
        val usedTraits = mutableListOf<String>()
        val adaptations = mutableListOf<PhpTraitAdaptationNode>()
        val propDecls = mutableListOf<PhpPropertyDecl>()
        val methodDecls = mutableListOf<PhpMethodDecl>()
        val constDecls = mutableListOf<PhpClassConstDecl>()

        for (m in decl.members) {
            when (m) {
                is PhpTraitUseStmt -> {
                    usedTraits.addAll(m.traits.map { ctx.resolveClassName(it) })
                    adaptations.addAll(m.adaptations)
                }
                is PhpPropertyDecl -> propDecls.add(m)
                is PhpMethodDecl -> methodDecls.add(m)
                is PhpClassConstDecl -> constDecls.add(m)
                else -> Unit
            }
        }

        val propDescs = buildPropertyDescs(fqn, propDecls, emptyList(), ctx)
        val (methodDescs, _) = buildCompiledMethods(fqn, methodDecls, ctx, traitName = fqn)
        val (constDescs, _) = buildConstDescs(fqn, constDecls, ctx)
        val adaptDescs = buildAdaptDescs(adaptations, ctx)

        val traitDesc = KphpStructuredClassDesc.TraitMetaDesc(
            name = fqn,
            usedTraits = usedTraits,
            properties = propDescs,
            methods = methodDescs,
            constants = constDescs,
            adaptations = adaptDescs
        )
        emitStructuredMetaDesc(ctx, traitDesc, line)
    }

    private fun lowerClassDecl(decl: PhpClassDecl, ctx: FnLoweringContext) {
        val rawName = decl.name ?: return
        val fqn = ctx.qualify(rawName)
        val line = decl.span.startLine
        val canon = PhpIdentifiers.normalizeRegistryName(fqn)
        ctx.moduleState.declaredClassNames.add(fqn)
        ctx.moduleState.declaredClassFqnByCanonical[canon] = fqn
        ctx.moduleState.declaredClassesByCanonical[canon] = decl

        val parentName = decl.extendsName?.let { ctx.resolveClassName(it) }
        val implNames = decl.implementsNames.map { ctx.resolveClassName(it) }
        val usedTraits = mutableListOf<String>()
        val adaptations = mutableListOf<PhpTraitAdaptationNode>()
        val propDecls = mutableListOf<PhpPropertyDecl>()
        val methodDecls = mutableListOf<PhpMethodDecl>()
        val constDecls = mutableListOf<PhpClassConstDecl>()

        for (m in decl.members) {
            when (m) {
                is PhpTraitUseStmt -> {
                    usedTraits.addAll(m.traits.map { ctx.resolveClassName(it) })
                    adaptations.addAll(m.adaptations)
                }
                is PhpPropertyDecl -> propDecls.add(m)
                is PhpMethodDecl -> methodDecls.add(m)
                is PhpClassConstDecl -> constDecls.add(m)
                else -> Unit
            }
        }

        val ctorMethod = methodDecls.firstOrNull { it.name.equals("__construct", ignoreCase = true) }
        val promotedProps = ctorMethod?.params?.filter { it.visibility != null } ?: emptyList()

        val propDescs = buildPropertyDescs(fqn, propDecls, promotedProps, ctx)
        val (methodDescs, loweredMethods) = buildCompiledMethods(fqn, methodDecls, ctx)
        val (constDescs, dynamoConstsMutable) = buildConstDescs(fqn, constDecls, ctx)
        val dynamoConsts = dynamoConstsMutable.toMutableMap()
        val adaptDescs = buildAdaptDescs(adaptations, ctx)
        val attrDescs = decl.attributes.map { attr ->
            KphpStructuredClassDesc.AttributeDesc(
                name = ctx.resolveClassName(attr.name),
                rawArgs = attr.arguments.map { extractConstMetaLiteral(it.value) }
            )
        }

        val classDesc = KphpStructuredClassDesc.ClassMetaDesc(
            name = fqn,
            parentName = parentName,
            interfaces = implNames,
            traits = usedTraits,
            isAbstract = "abstract" in decl.modifiers,
            isFinal = "final" in decl.modifiers,
            isReadOnly = "readonly" in decl.modifiers,
            properties = propDescs,
            methods = methodDescs,
            constants = constDescs,
            adaptations = adaptDescs,
            attributes = attrDescs
        )
        emitStructuredMetaDesc(ctx, classDesc, line)

        // Build direct DynamoClassDecl for JVM bytecode / Native JIT / 1:1 Kotlin & Java wrappers
        val dynamoFields = mutableListOf<DynamoFieldDecl>()
        val dynamoStaticFields = mutableListOf<DynamoFieldDecl>()
        val declaredFieldNames = HashSet<String>()
        fun collectPropDecls(sourceProps: List<PhpPropertyDecl>) {
            for (pd in sourceProps) {
                val vis = mapDynamoVisibility(pd.visibility)
                val mods = buildSet {
                    if (pd.isStatic) add(DynamoModifier.STATIC)
                    if (pd.isReadonly) add(DynamoModifier.READONLY)
                }
                for (entry in pd.entries) {
                    if (!declaredFieldNames.add("${pd.isStatic}:${entry.name}")) continue
                    val lit = entry.defaultValue?.let { extractLiteralConstant(it) }
                    val fieldDecl = DynamoFieldDecl(
                        name = entry.name,
                        type = DynamoType.Dynamic,
                        visibility = vis,
                        modifiers = mods,
                        initialValue = lit,
                        hasExplicitInitializer = lit != null
                    )
                    if (pd.isStatic) dynamoStaticFields.add(fieldDecl) else dynamoFields.add(fieldDecl)
                }
            }
        }
        collectPropDecls(propDecls)
        for (pp in promotedProps) {
            if (!declaredFieldNames.add("false:${pp.name}")) continue
            val lit = pp.defaultValue?.let { extractLiteralConstant(it) }
            dynamoFields.add(
                DynamoFieldDecl(
                    name = pp.name,
                    type = DynamoType.Dynamic,
                    visibility = mapDynamoVisibility(pp.visibility ?: "public"),
                    modifiers = if (pp.isReadonly) setOf(DynamoModifier.READONLY) else emptySet(),
                    initialValue = lit,
                    hasExplicitInitializer = lit != null
                )
            )
        }

        // Flatten trait properties, constants, and methods directly into DynamoClassDecl
        val flattenedTraitMethods = flattenTraitsIntoClass(
            ownerFqn = fqn,
            usedTraits = usedTraits,
            adaptations = adaptations,
            existingMethodNames = methodDecls.map { it.name.lowercase() }.toSet(),
            collectPropDecls = ::collectPropDecls,
            dynamoConsts = dynamoConsts,
            ctx = ctx
        )

        val instanceMethods = mutableListOf<DynamoMethodDecl>()
        val staticMethods = mutableListOf<DynamoMethodDecl>()
        val constructors = mutableListOf<DynamoConstructorDecl>()
        for ((mAst, dMethod) in loweredMethods + flattenedTraitMethods) {
            if (mAst.name.equals("__construct", ignoreCase = true)) {
                constructors.add(DynamoConstructorDecl(visibility = mapDynamoVisibility(mAst.visibility), function = dMethod.function))
                instanceMethods.add(dMethod)
            } else if (mAst.isStatic) {
                staticMethods.add(dMethod)
            } else {
                instanceMethods.add(dMethod)
            }
        }

        val isExceptionSub = isExceptionSubclassCanonical(canon, ctx.moduleState)
        if (isExceptionSub && constructors.isEmpty()) {
            constructors.addAll(synthesizeExceptionConstructors(fqn, ctx))
        }
        if (constructors.isNotEmpty() && constructors.none { it.function.params.isEmpty() }) {
            val zeroB = DynamoIrBuilder(
                id = ctx.moduleState.freshId("ctor0_${sanitizeSymbol(fqn)}"),
                name = "<init>",
                params = emptyList(),
                returnType = DynamoType.Void
            )
            zeroB.createBlock("entry")
            zeroB.retVoid(line)
            constructors.add(
                DynamoConstructorDecl(
                    visibility = DynamoVisibility.PUBLIC,
                    function = zeroB.build(),
                    superArgCount = 0
                )
            )
        }
        if (constructors.isEmpty() || constructors.any { it.function.params.isEmpty() }) {
            ctx.moduleState.classesWithZeroArgCtor.add(fqn)
        }
        val dynamoSuper = parentName?.let { resolveNativeJvmTypeName(it, ctx) }
        val dynamoIfaces = implNames.mapNotNull { resolveNativeJvmTypeName(it, ctx) }.distinct()
        val classMods = buildSet {
            if ("abstract" in decl.modifiers) add(DynamoModifier.ABSTRACT)
            if ("final" in decl.modifiers) add(DynamoModifier.FINAL) else add(DynamoModifier.OPEN)
        }

        ctx.moduleState.classes.add(
            DynamoClassDecl(
                name = sanitizeSimpleName(fqn),
                packageName = toPackageName(fqn, ctx.moduleState.packageName),
                superClass = dynamoSuper,
                interfaces = dynamoIfaces,
                modifiers = classMods,
                fields = dynamoFields,
                staticFields = dynamoStaticFields,
                constructors = constructors,
                methods = instanceMethods,
                staticMethods = staticMethods,
                constants = dynamoConsts,
                sourceSpan = toDynamoSpan(decl.span)
            )
        )
    }

    private fun lowerEnumDecl(decl: PhpEnumDecl, ctx: FnLoweringContext) {
        val fqn = ctx.qualify(decl.name)
        val line = decl.span.startLine
        ctx.moduleState.declaredEnumFqnByCanonical[PhpIdentifiers.normalizeRegistryName(fqn)] = fqn
        val backingTypeStr = (decl.backingType as? PhpNamedTypeNode)?.name
        val implNames = decl.implementsNames.map { ctx.resolveClassName(it) }
        val usedTraits = mutableListOf<String>()
        val adaptations = mutableListOf<PhpTraitAdaptationNode>()
        val caseDecls = mutableListOf<PhpEnumCaseDecl>()
        val methodDecls = mutableListOf<PhpMethodDecl>()
        val constDecls = mutableListOf<PhpClassConstDecl>()

        for (m in decl.members) {
            when (m) {
                is PhpTraitUseStmt -> {
                    usedTraits.addAll(m.traits.map { ctx.resolveClassName(it) })
                    adaptations.addAll(m.adaptations)
                }
                is PhpEnumCaseDecl -> caseDecls.add(m)
                is PhpMethodDecl -> methodDecls.add(m)
                is PhpClassConstDecl -> constDecls.add(m)
                else -> Unit
            }
        }

        val dynamoEntries = mutableListOf<DynamoEnumEntryDecl>()
        val caseDescs = ArrayList<KphpStructuredClassDesc.EnumCaseDesc>(caseDecls.size)
        for (c in caseDecls) {
            val bvLit = c.value?.let { extractConstMetaLiteral(it) }
            caseDescs.add(KphpStructuredClassDesc.EnumCaseDesc(c.name, bvLit))
            dynamoEntries.add(DynamoEnumEntryDecl(name = c.name, backingValue = c.value?.let { extractLiteralConstant(it) }))
        }

        val (methodDescs, loweredMethods) = buildCompiledMethods(fqn, methodDecls, ctx)
        val (constDescs, dynamoConsts) = buildConstDescs(fqn, constDecls, ctx)
        val adaptDescs = buildAdaptDescs(adaptations, ctx)
        val attrDescs = decl.attributes.map { attr ->
            KphpStructuredClassDesc.AttributeDesc(
                name = ctx.resolveClassName(attr.name),
                rawArgs = attr.arguments.map { extractConstMetaLiteral(it.value) }
            )
        }

        val enumDesc = KphpStructuredClassDesc.EnumMetaDesc(
            name = fqn,
            backingType = backingTypeStr,
            interfaces = implNames,
            traits = usedTraits,
            cases = caseDescs,
            methods = methodDescs,
            constants = constDescs,
            adaptations = adaptDescs,
            attributes = attrDescs
        )
        emitStructuredMetaDesc(ctx, enumDesc, line)

        val dBackingType = when (backingTypeStr?.lowercase()) {
            "int" -> DynamoType.I64
            "string" -> DynamoType.Str
            else -> null
        }
        val flattenedTraitMethods = flattenTraitsIntoClass(
            ownerFqn = fqn,
            usedTraits = usedTraits,
            adaptations = adaptations,
            existingMethodNames = methodDecls.map { it.name.lowercase() }.toSet(),
            collectPropDecls = {},
            dynamoConsts = dynamoConsts.toMutableMap(),
            ctx = ctx
        )
        val allMethods = loweredMethods + flattenedTraitMethods
        val instMethods = allMethods.filter { !it.first.isStatic }.map { it.second }
        val statMethods = allMethods.filter { it.first.isStatic }.map { it.second }
        val builtinEnumIface = if (dBackingType != null) "BackedEnum" else "UnitEnum"
        val dynamoIfaces = (implNames + builtinEnumIface).mapNotNull { resolveNativeJvmTypeName(it, ctx) }.distinct()

        ctx.moduleState.enums.add(
            DynamoEnumDecl(
                name = sanitizeSimpleName(fqn),
                packageName = toPackageName(fqn, ctx.moduleState.packageName),
                backingType = dBackingType,
                interfaces = dynamoIfaces,
                entries = dynamoEntries,
                methods = instMethods,
                staticMethods = statMethods,
                constants = dynamoConsts,
                sourceSpan = toDynamoSpan(decl.span)
            )
        )
    }

    private fun emitStructuredMetaDesc(
        ctx: FnLoweringContext,
        desc: KphpStructuredClassDesc,
        line: Int
    ) {
        val artDesc = desc.toArtifactDescriptor()
        ctx.moduleState.precompiledArtifacts.add(artDesc)
        val reg = ctx.builder.allocReg(DynamoType.Dynamic)
        ctx.builder.loadPrecompiledObject(reg, artDesc, line)
        emitIntrinsicOp(ctx, KphpIntrinsicOp.REGISTER_META_DESC, listOf(reg), line)
    }

    private fun mapPhpVisibilityEnum(raw: String): com.nexustools.kphp.runtime.PhpVisibility = when (raw.lowercase()) {
        "private" -> com.nexustools.kphp.runtime.PhpVisibility.PRIVATE
        "protected" -> com.nexustools.kphp.runtime.PhpVisibility.PROTECTED
        else -> com.nexustools.kphp.runtime.PhpVisibility.PUBLIC
    }

    private fun buildPropertyDescs(
        ownerFqn: String,
        propDecls: List<PhpPropertyDecl>,
        promotedParams: List<PhpParamNode>,
        ctx: FnLoweringContext
    ): List<KphpStructuredClassDesc.PropertyDesc> {
        val out = mutableListOf<KphpStructuredClassDesc.PropertyDesc>()
        fun addProp(
            pName: String,
            vis: String,
            isStatic: Boolean,
            isReadOnly: Boolean,
            defExpr: PhpExpression?,
            hooks: List<PhpPropertyHookNode>
        ) {
            var getHookId: String? = null
            var setHookId: String? = null
            for (h in hooks) {
                val hBody: List<PhpStatement> = h.body ?: h.expressionBody?.let { listOf(PhpReturnStmt(it, h.span)) } ?: emptyList()
                val hId = ctx.moduleState.freshId("hook_${sanitizeSymbol(ownerFqn)}_${pName}_${h.name}")
                val hReport = scopeAnalyzer.analyzeStatements(hBody)
                val hFn = lowerCallableBody(
                    id = hId,
                    name = h.name,
                    params = h.params,
                    body = hBody,
                    report = hReport,
                    parentCtx = ctx,
                    ownerClassName = ownerFqn,
                    isStatic = false,
                    captureNames = emptyList(),
                    captureIsByRef = BooleanArray(0),
                    span = h.span,
                    passThisAsParam0 = true
                )
                ctx.moduleState.functions.add(hFn)
                if (h.name.equals("get", ignoreCase = true)) getHookId = hId
                if (h.name.equals("set", ignoreCase = true)) setHookId = hId
            }
            val (defLit, defInitFn) = compileDefaultInitExpr(ownerFqn, "prop_$pName", defExpr, ctx)
            out.add(
                KphpStructuredClassDesc.PropertyDesc(
                    name = pName,
                    visibility = mapPhpVisibilityEnum(vis),
                    isStatic = isStatic,
                    isReadOnly = isReadOnly,
                    defaultLiteral = defLit,
                    getHookFnId = getHookId,
                    setHookFnId = setHookId,
                    defaultInitFnId = defInitFn
                )
            )
        }
        for (pd in propDecls) {
            for (entry in pd.entries) {
                addProp(entry.name, pd.visibility, pd.isStatic, pd.isReadonly, entry.defaultValue, pd.hooks)
            }
        }
        for (pp in promotedParams) {
            addProp(pp.name, pp.visibility ?: "public", isStatic = false, isReadOnly = pp.isReadonly, defExpr = null, hooks = pp.hooks)
        }
        return out
    }

    private fun buildCompiledMethods(
        ownerFqn: String,
        methodDecls: List<PhpMethodDecl>,
        ctx: FnLoweringContext,
        traitName: String? = null
    ): Pair<List<KphpStructuredClassDesc.MethodDesc>, List<Pair<PhpMethodDecl, DynamoMethodDecl>>> {
        val descs = ArrayList<KphpStructuredClassDesc.MethodDesc>(methodDecls.size)
        val lowered = ArrayList<Pair<PhpMethodDecl, DynamoMethodDecl>>(methodDecls.size)
        for (m in methodDecls) {
            val methodFnId = ctx.moduleState.freshId("m_${sanitizeSymbol(ownerFqn)}_${m.name}")
            val isCtor = m.name.equals("__construct", ignoreCase = true)
            val bodyStmts: List<PhpStatement> = if (m.body != null) {
                if (isCtor) {
                    val promotedAssigns = m.params.filter { it.visibility != null }.map { pp ->
                        PhpExpressionStmt(
                            PhpAssignExpr(
                                target = PhpPropertyFetchExpr(PhpVariableExpr("this", pp.span), PhpNameExpr(pp.name, span = pp.span), pp.span),
                                value = PhpVariableExpr(pp.name, pp.span),
                                span = pp.span
                            ),
                            pp.span
                        )
                    }
                    promotedAssigns + m.body!!
                } else {
                    m.body!!
                }
            } else {
                emptyList()
            }
            val isAbstractOrStub = m.isAbstract || m.body == null
            val flattenDirect = traitName == null && (m.isStatic || isAbstractOrStub)
            val methodTargetFn = if (isAbstractOrStub) {
                lowerAbstractStubFunction(methodFnId, m.name, m.params, m.span)
            } else {
                val report = scopeAnalyzer.analyzeStatements(bodyStmts)
                lowerCallableBody(
                    id = methodFnId,
                    name = m.name,
                    params = m.params,
                    body = bodyStmts,
                    report = report,
                    parentCtx = ctx,
                    ownerClassName = ownerFqn,
                    isStatic = m.isStatic,
                    captureNames = emptyList(),
                    captureIsByRef = BooleanArray(0),
                    span = m.span,
                    passThisAsParam0 = !m.isStatic
                )
            }
            if (!flattenDirect) {
                ctx.moduleState.functions.add(methodTargetFn)
            }

            val declMethodFn = if (flattenDirect) {
                methodTargetFn
            } else {
                buildMethodWrapperFunction(
                    wrapperId = "cls_$methodFnId",
                    wrapperName = m.name,
                    helperFnId = methodFnId,
                    params = m.params,
                    isStatic = m.isStatic,
                    span = m.span
                )
            }
            val mods = buildSet {
                if (m.isStatic) add(DynamoModifier.STATIC)
                if (m.isAbstract) add(DynamoModifier.ABSTRACT)
                if (m.isFinal) add(DynamoModifier.FINAL) else add(DynamoModifier.OPEN)
            }
            lowered.add(
                m to DynamoMethodDecl(
                    name = m.name,
                    visibility = mapDynamoVisibility(m.visibility),
                    modifiers = mods,
                    function = declMethodFn
                )
            )
            val paramDescs = m.params.mapIndexed { idx, p ->
                val rawType = p.type?.let { formatTypeNodeName(it, ctx) }
                val (defLit, defInitFn) = compileDefaultInitExpr(ownerFqn, "${m.name}_${p.name}", p.defaultValue, ctx)
                KphpStructuredClassDesc.ParamDesc(
                    name = p.name,
                    position = idx,
                    byRef = p.byRef,
                    isVariadic = p.variadic,
                    hasDefault = p.defaultValue != null,
                    defaultLiteral = defLit,
                    typeSpec = rawType?.let { ctx.moduleState.typeSpecPool.intern(it) },
                    defaultInitFnId = defInitFn
                )
            }
            descs.add(
                KphpStructuredClassDesc.MethodDesc(
                    name = m.name,
                    canonicalLowerName = m.name.lowercase(),
                    compiledFnId = methodFnId,
                    visibility = mapPhpVisibilityEnum(m.visibility),
                    isStatic = m.isStatic,
                    isAbstract = m.isAbstract,
                    isFinal = m.isFinal,
                    params = paramDescs,
                    declFile = m.span.file,
                    declLine = m.span.startLine
                )
            )
        }
        return descs to lowered
    }

    private fun buildConstDescs(
        ownerFqn: String,
        constDecls: List<PhpClassConstDecl>,
        ctx: FnLoweringContext
    ): Pair<List<KphpStructuredClassDesc.ConstDesc>, Map<String, Any?>> {
        val out = mutableListOf<KphpStructuredClassDesc.ConstDesc>()
        val dynamoConsts = LinkedHashMap<String, Any?>()
        for (cd in constDecls) {
            for (entry in cd.entries) {
                val (lit, defInitFn) = compileDefaultInitExpr(ownerFqn, "const_${entry.name}", entry.value, ctx)
                extractLiteralConstant(entry.value)?.let { dynamoConsts[entry.name] = it }
                out.add(
                    KphpStructuredClassDesc.ConstDesc(
                        name = entry.name,
                        literalValue = lit,
                        visibility = mapPhpVisibilityEnum(cd.visibility),
                        isFinal = cd.isFinal,
                        defaultInitFnId = defInitFn
                    )
                )
            }
        }
        return out to dynamoConsts
    }

    private fun buildAdaptDescs(
        adaptations: List<PhpTraitAdaptationNode>,
        ctx: FnLoweringContext
    ): List<KphpStructuredClassDesc.TraitAdaptDesc> = adaptations.map { ad ->
        if (ad.kind == "insteadof") {
            KphpStructuredClassDesc.TraitAdaptDesc.InsteadOf(
                traitName = ad.traitName?.let { ctx.resolveClassName(it) },
                methodName = ad.methodName,
                excludedTraits = ad.insteadOfTraits.map { ctx.resolveClassName(it) }
            )
        } else {
            KphpStructuredClassDesc.TraitAdaptDesc.Alias(
                traitName = ad.traitName?.let { ctx.resolveClassName(it) },
                methodName = ad.methodName,
                alias = ad.alias,
                newVisibility = ad.newVisibility?.let { mapPhpVisibilityEnum(it) }
            )
        }
    }

    private fun flattenTraitsIntoClass(
        ownerFqn: String,
        usedTraits: List<String>,
        adaptations: List<PhpTraitAdaptationNode>,
        existingMethodNames: Set<String>,
        collectPropDecls: (List<PhpPropertyDecl>) -> Unit,
        dynamoConsts: MutableMap<String, Any?>,
        ctx: FnLoweringContext
    ): List<Pair<PhpMethodDecl, DynamoMethodDecl>> {
        if (usedTraits.isEmpty()) return emptyList()
        val collectedTraits = LinkedHashMap<String, PhpTraitDecl>()
        fun collectRec(traitName: String) {
            val canon = PhpIdentifiers.normalizeRegistryName(traitName)
            if (canon in collectedTraits) return
            val tDecl = ctx.moduleState.declaredTraitsByCanonical[canon] ?: return
            collectedTraits[canon] = tDecl
            for (m in tDecl.members) {
                if (m is PhpTraitUseStmt) {
                    for (sub in m.traits) collectRec(ctx.resolveClassName(sub))
                }
            }
        }
        usedTraits.forEach { collectRec(it) }

        val excludedByTrait = HashMap<String, MutableSet<String>>()
        for (ad in adaptations) {
            if (ad.kind == "insteadof") {
                val mLower = ad.methodName.lowercase()
                for (ex in ad.insteadOfTraits) {
                    val exCanon = PhpIdentifiers.normalizeRegistryName(ctx.resolveClassName(ex))
                    excludedByTrait.getOrPut(exCanon) { HashSet() }.add(mLower)
                }
            }
        }
        val out = mutableListOf<Pair<PhpMethodDecl, DynamoMethodDecl>>()
        val seenMethods = existingMethodNames.toMutableSet()
        for ((tCanon, tDecl) in collectedTraits) {
            val tProps = tDecl.members.filterIsInstance<PhpPropertyDecl>()
            collectPropDecls(tProps)
            for (cd in tDecl.members.filterIsInstance<PhpClassConstDecl>()) {
                for (entry in cd.entries) {
                    if (entry.name !in dynamoConsts) {
                        extractLiteralConstant(entry.value)?.let { dynamoConsts[entry.name] = it }
                    }
                }
            }
            val tMethods = tDecl.members.filterIsInstance<PhpMethodDecl>()
            val excluded = excludedByTrait[tCanon].orEmpty()
            for (m in tMethods) {
                val mLower = m.name.lowercase()
                if (mLower in excluded) continue
                val aliasAd = adaptations.firstOrNull {
                    it.kind == "as" &&
                        it.methodName.equals(m.name, ignoreCase = true) &&
                        (it.traitName == null || PhpIdentifiers.normalizeRegistryName(ctx.resolveClassName(it.traitName!!)) == tCanon)
                }
                val targetName = aliasAd?.alias ?: m.name
                val targetVis = aliasAd?.newVisibility ?: m.visibility
                if (!seenMethods.add(targetName.lowercase())) continue
                val effectiveM = m.copy(name = targetName, visibility = targetVis)
                val (_, loweredList) = buildCompiledMethods(ownerFqn, listOf(effectiveM), ctx, traitName = tDecl.name)
                out.addAll(loweredList)
            }
        }
        return out
    }

    private fun synthesizeExceptionConstructors(
        ownerFqn: String,
        ctx: FnLoweringContext
    ): List<DynamoConstructorDecl> {
        val out = mutableListOf<DynamoConstructorDecl>()
        for (arity in 0..2) {
            val params = buildList {
                if (arity >= 1) add(DynamoParamDecl("message", DynamoType.Dynamic))
                if (arity >= 2) add(DynamoParamDecl("code", DynamoType.Dynamic))
            }
            val id = ctx.moduleState.freshId("ex_ctor_${arity}_${sanitizeSymbol(ownerFqn)}")
            val b = DynamoIrBuilder(id = id, name = "<init>", params = params, returnType = DynamoType.Void)
            b.createBlock("entry")
            if (arity >= 1) {
                val thisReg = b.allocReg(DynamoType.Dynamic)
                b.loadThis(thisReg)
                val msgReg = b.allocReg(DynamoType.Dynamic)
                b.loadParam(msgReg, 0)
                b.setPropIc(thisReg, "phpMessageOverride", msgReg)
                if (arity >= 2) {
                    val codeReg = b.allocReg(DynamoType.Dynamic)
                    b.loadParam(codeReg, 1)
                    b.setPropIc(thisReg, "phpCodeOverride", codeReg)
                }
            }
            b.retVoid()
            out.add(DynamoConstructorDecl(visibility = DynamoVisibility.PUBLIC, function = b.build(), superArgCount = 0))
        }
        return out
    }

    private fun lowerMethodSignatureOnly(ownerFqn: String, m: PhpMethodDecl, ctx: FnLoweringContext): DynamoMethodDecl {
        val id = ctx.moduleState.freshId("iface_${sanitizeSymbol(ownerFqn)}_${m.name}")
        val fn = lowerAbstractStubFunction(id, m.name, m.params, m.span)
        return DynamoMethodDecl(
            name = m.name,
            visibility = mapDynamoVisibility(m.visibility),
            modifiers = setOf(DynamoModifier.ABSTRACT),
            function = fn
        )
    }

    private fun lowerAbstractStubFunction(
        id: String,
        name: String,
        params: List<PhpParamNode>,
        span: PhpSourceSpan
    ): DynamoFunctionDecl {
        val builder = DynamoIrBuilder(
            id = id,
            name = name,
            params = params.map {
                DynamoParamDecl(
                    name = it.name,
                    type = DynamoType.Dynamic,
                    isVariadic = it.variadic,
                    isByRef = it.byRef
                )
            },
            returnType = DynamoType.Dynamic,
            sourceSpan = toDynamoSpan(span)
        )
        builder.createBlock("entry")
        val rNull = builder.allocReg(DynamoType.Dynamic)
        builder.constNull(rNull, span.startLine)
        builder.ret(rNull, span.startLine)
        return builder.build()
    }

    private fun buildMethodWrapperFunction(
        wrapperId: String,
        wrapperName: String,
        helperFnId: String,
        params: List<PhpParamNode>,
        isStatic: Boolean,
        span: PhpSourceSpan
    ): DynamoFunctionDecl {
        val line = span.startLine
        val dynamoParams = params.map {
            DynamoParamDecl(
                name = it.name,
                type = DynamoType.Dynamic,
                isVariadic = it.variadic,
                isByRef = it.byRef
            )
        }
        val builder = DynamoIrBuilder(
            id = wrapperId,
            name = wrapperName,
            params = dynamoParams,
            returnType = DynamoType.Dynamic,
            sourceSpan = toDynamoSpan(span)
        )
        builder.createBlock("entry")
        val callRegs = ArrayList<Int>(params.size + (if (isStatic) 0 else 1))
        if (!isStatic) {
            val rThis = builder.allocReg(DynamoType.Dynamic)
            builder.loadThis(rThis, line)
            callRegs.add(rThis)
        }
        for (i in params.indices) {
            val rArg = builder.allocReg(DynamoType.Dynamic)
            builder.loadParam(rArg, i, line)
            callRegs.add(rArg)
        }
        val dst = builder.allocReg(DynamoType.Dynamic)
        builder.callDirect(dst, helperFnId, callRegs.toIntArray(), line)
        builder.ret(dst, line)
        return builder.build()
    }

    private fun applyDefaultAndTypeCheck(
        paramReg: Int,
        paramIdx: Int,
        p: PhpParamNode,
        ctx: FnLoweringContext,
        line: Int
    ): Int {
        val b = ctx.builder
        var working = paramReg
        if (p.defaultValue != null) {
            val outReg = b.allocReg(DynamoType.Dynamic)
            val nullReg = emitConstNull(ctx, line)
            val isNullReg = b.allocReg(DynamoType.Dynamic)
            b.dynBinary(DynamoOpcode.DYN_STRICT_EQ, isNullReg, paramReg, nullReg, line)
            val useDefaultBlock = b.createBlock("pdef_use_$paramIdx")
            val keepBlock = b.createBlock("pdef_keep_$paramIdx")
            val doneBlock = b.createBlock("pdef_done_$paramIdx")
            b.branchIfTrue(isNullReg, useDefaultBlock, keepBlock, line)

            b.switchToBlock(useDefaultBlock)
            val defVal = lowerExpr(p.defaultValue!!, ctx)
            b.move(outReg, defVal, line)
            b.jump(doneBlock, line)

            b.switchToBlock(keepBlock)
            b.move(outReg, paramReg, line)
            b.jump(doneBlock, line)

            b.switchToBlock(doneBlock)
            working = outReg
        }
        if (p.variadic) {
            return emitIntrinsic(ctx, "__kphp_variadic_pack", listOf(working), line)
        }
        val typeSpec = p.type?.let { formatTypeNodeName(it, ctx) }
        if (typeSpec != null && !typeSpec.equals("mixed", ignoreCase = true) && !p.variadic) {
            val desc = ctx.moduleState.typeSpecPool.toArtifactDescriptor(typeSpec)
            ctx.moduleState.precompiledArtifacts.add(desc)
            val specReg = b.allocReg(DynamoType.Dynamic)
            b.loadPrecompiledObject(specReg, desc, line)
            return emitIntrinsicOp(
                ctx,
                KphpIntrinsicOp.STRICT_COERCE,
                listOf(
                    specReg,
                    emitConstStr(ctx, "${paramIdx + 1} (\$${p.name})", line),
                    working
                ),
                line
            )
        }
        return working
    }

    private fun lowerClassRefAsString(classRef: PhpExpression, ctx: FnLoweringContext, line: Int): Int {
        return when (classRef) {
            is PhpNameExpr -> emitConstStr(ctx, ctx.resolveClassName(classRef), line)
            else -> lowerExpr(classRef, ctx)
        }
    }

    private fun emitMagicConstant(expr: PhpMagicConstExpr, ctx: FnLoweringContext, line: Int): Int {
        val value = when (expr.name.uppercase()) {
            "__FILE__" -> expr.span.file.takeIf { it != "<unknown>" } ?: ctx.moduleState.sourceFile
            "__DIR__" -> {
                val f = expr.span.file.takeIf { it != "<unknown>" } ?: ctx.moduleState.sourceFile
                val norm = f.replace('\\', '/')
                val idx = norm.lastIndexOf('/')
                if (idx > 0) norm.substring(0, idx) else "."
            }
            "__LINE__" -> return emitConstI64(ctx, expr.span.startLine.toLong(), line)
            "__NAMESPACE__" -> ctx.namespace
            "__CLASS__" -> ctx.currentClassName ?: ""
            "__TRAIT__" -> ctx.currentTraitName ?: ""
            "__FUNCTION__" -> ctx.builder.name
            "__METHOD__" -> if (ctx.currentClassName != null) "${ctx.currentClassName}::${ctx.builder.name}" else ctx.builder.name
            else -> ""
        }
        return emitConstStr(ctx, value, line)
    }

    private fun recordUseAliases(stmt: PhpUseStmt, ctx: FnLoweringContext) {
        val prefix = stmt.prefix?.removePrefix("\\")
        for (aliasNode in stmt.aliases) {
            val fullName = if (prefix != null) "$prefix\\${aliasNode.name}" else aliasNode.name.removePrefix("\\")
            val shortName = aliasNode.alias ?: fullName.substringAfterLast('\\')
            when (aliasNode.kind) {
                "function" -> ctx.useFunctionAliases[shortName.lowercase()] = fullName
                "const" -> ctx.useConstAliases[shortName] = fullName
                else -> ctx.useClassAliases[shortName.lowercase()] = fullName
            }
        }
    }

    private fun allocateTempOrStateSlot(ctx: FnLoweringContext, key: String, initReg: Int, line: Int): Int {
        if (ctx.generatorMode) {
            ctx.builder.setIndex(ctx.genStateReg, emitConstStr(ctx, key, line), initReg, line)
            return -1
        }
        return initReg
    }

    private fun readTempOrStateSlot(ctx: FnLoweringContext, key: String, reg: Int, line: Int): Int {
        if (ctx.generatorMode) {
            val r = ctx.builder.allocReg(DynamoType.Dynamic)
            ctx.builder.getIndex(r, ctx.genStateReg, emitConstStr(ctx, key, line), line)
            return r
        }
        return reg
    }

    private fun writeTempOrStateSlot(ctx: FnLoweringContext, key: String, reg: Int, valReg: Int, line: Int) {
        if (ctx.generatorMode) {
            ctx.builder.setIndex(ctx.genStateReg, emitConstStr(ctx, key, line), valReg, line)
        } else {
            ctx.builder.move(reg, valReg, line)
        }
    }

    private fun emitIntrinsicOp(ctx: FnLoweringContext, op: KphpIntrinsicOp, argRegs: List<Int>, line: Int = -1): Int {
        val dst = ctx.builder.allocReg(DynamoType.Dynamic)
        val opCodeReg = emitConstI64(ctx, op.code.toLong(), line)
        val packed = IntArray(1 + argRegs.size)
        packed[0] = opCodeReg
        for (i in argRegs.indices) packed[i + 1] = argRegs[i]
        ctx.builder.callDirect(dst, KphpIntrinsicOp.CODE_SYMBOL, packed, line)
        return dst
    }

    private fun emitIntrinsic(ctx: FnLoweringContext, fnName: String, argRegs: List<Int>, line: Int = -1): Int {
        val op = KphpIntrinsicOp.fromSymbol(fnName)
        if (op != null) {
            return emitIntrinsicOp(ctx, op, argRegs, line)
        }
        val dst = ctx.builder.allocReg(DynamoType.Dynamic)
        ctx.builder.callDirect(dst, fnName, argRegs.toIntArray(), line)
        return dst
    }

    private fun cannotBePhpArray(expr: PhpExpression): Boolean = when (expr) {
        is PhpNullLit,
        is PhpBoolLit,
        is PhpIntLit,
        is PhpFloatLit,
        is PhpStringLit,
        is PhpMagicConstExpr,
        is PhpEncapsedStringExpr,
        is PhpIssetExpr,
        is PhpEmptyExpr,
        is PhpInstanceofExpr,
        is PhpNewExpr,
        is PhpClosureExpr,
        is PhpArrowFunctionExpr,
        is PhpPrintExpr -> true
        is PhpCastExpr -> !expr.targetType.equals("array", ignoreCase = true)
        is PhpUnaryExpr -> expr.operator in setOf("!", "~", "+", "-")
        is PhpBinaryExpr -> expr.operator != "??"
        else -> false
    }

    private fun extractConstantArrayPayload(expr: PhpArrayExpr): Pair<KphpArtifactKinds.ConstArrayPayload, String>? {
        val entries = ArrayList<KphpArtifactKinds.ConstArrayEntry>(expr.items.size)
        val keySig = StringBuilder("[")
        for ((idx, item) in expr.items.withIndex()) {
            if (item.byRef || item.unpack) return null
            if (idx > 0) keySig.append(',')
            val rawVal = extractConstArrayElem(item.value, keySig) ?: return null
            val kExpr = item.key
            if (kExpr == null) {
                entries.add(KphpArtifactKinds.ConstArrayEntry(value = rawVal))
            } else {
                when (kExpr) {
                    is PhpIntLit -> {
                        keySig.append('#').append(kExpr.value)
                        entries.add(KphpArtifactKinds.ConstArrayEntry(intKey = kExpr.value, value = rawVal))
                    }
                    is PhpStringLit -> {
                        val intKey = parseCanonicalPhpIntKey(kExpr.value)
                        if (intKey != null) {
                            keySig.append('#').append(intKey)
                            entries.add(KphpArtifactKinds.ConstArrayEntry(intKey = intKey, value = rawVal))
                        } else {
                            keySig.append('$').append(kExpr.value)
                            entries.add(KphpArtifactKinds.ConstArrayEntry(strKey = kExpr.value, value = rawVal))
                        }
                    }
                    else -> return null
                }
            }
        }
        keySig.append(']')
        return KphpArtifactKinds.ConstArrayPayload(entries) to keySig.toString()
    }

    private fun extractConstArrayElem(expr: PhpExpression, sig: StringBuilder): Any? = when (expr) {
        is PhpNullLit -> { sig.append("null"); null }
        is PhpBoolLit -> { sig.append(if (expr.value) 'T' else 'F'); expr.value }
        is PhpIntLit -> { sig.append("i").append(expr.value); expr.value }
        is PhpFloatLit -> { sig.append("d").append(expr.value); expr.value }
        is PhpStringLit -> { sig.append("s").append(expr.value.length).append(':').append(expr.value); expr.value }
        is PhpArrayExpr -> {
            val nested = extractConstantArrayPayload(expr) ?: return null
            sig.append(nested.second)
            nested.first
        }
        else -> null
    }

    private fun parseCanonicalPhpIntKey(s: String): Long? {
        if (s.isEmpty()) return null
        if (s == "0") return 0L
        if (s[0] == '0' || s[0] == '+') return null
        if (s.startsWith("-0")) return null
        return s.toLongOrNull()
    }

    private fun extractConstMetaLiteral(expr: PhpExpression): Any? = when (expr) {
        is PhpNullLit -> null
        is PhpBoolLit -> expr.value
        is PhpIntLit -> expr.value
        is PhpFloatLit -> expr.value
        is PhpStringLit -> expr.value
        is PhpArrayExpr -> extractConstantArrayPayload(expr)?.first
        else -> null
    }

    private fun compileDefaultInitExpr(
        ownerFqn: String?,
        label: String,
        defExpr: PhpExpression?,
        ctx: FnLoweringContext
    ): Pair<Any?, String?> {
        if (defExpr == null) return null to null
        val lit = extractConstMetaLiteral(defExpr)
        if (lit != null || defExpr is PhpNullLit) return lit to null
        val initId = ctx.moduleState.freshId("def_${sanitizeSymbol(ownerFqn ?: "global")}_$label")
        val initBody = listOf(PhpReturnStmt(defExpr, defExpr.span))
        val report = scopeAnalyzer.analyzeStatements(initBody)
        val initFn = lowerCallableBody(
            id = initId,
            name = initId,
            params = emptyList(),
            body = initBody,
            report = report,
            parentCtx = ctx,
            ownerClassName = ownerFqn,
            isStatic = true,
            captureNames = emptyList(),
            captureIsByRef = BooleanArray(0),
            span = defExpr.span
        )
        ctx.moduleState.functions.add(initFn)
        return null to initId
    }

    private fun tryLowerFastBuiltinCall(
        lowerName: String,
        arguments: List<PhpArgumentNode>,
        ctx: FnLoweringContext,
        line: Int
    ): Int? {
        if (arguments.any { it.byRef || it.unpack || it.name != null }) return null
        when (lowerName) {
            "in_array" -> {
                if (arguments.size == 3 &&
                    arguments[1].value is PhpArrayExpr &&
                    arguments[2].value is PhpBoolLit &&
                    (arguments[2].value as PhpBoolLit).value
                ) {
                    val payload = extractConstantArrayPayload(arguments[1].value as PhpArrayExpr)?.first ?: return null
                    val scalarVals = ArrayList<Any?>(payload.entries.size)
                    for (e in payload.entries) {
                        if (e.value is KphpArtifactKinds.ConstArrayPayload) return null
                        scalarVals.add(e.value)
                    }
                    val desc = KphpPrecompiledHashSet.descriptorForStrictValues(
                        key = "in_${arguments[1].value.span.startLine}_${scalarVals.joinToString(",")}",
                        elements = scalarVals
                    )
                    ctx.moduleState.precompiledArtifacts.add(desc)
                    val setReg = ctx.builder.allocReg(DynamoType.Dynamic)
                    ctx.builder.loadPrecompiledObject(setReg, desc, line)
                    val needleReg = lowerExpr(arguments[0].value, ctx)
                    return emitIntrinsicOp(ctx, KphpIntrinsicOp.HASH_SET_CONTAINS, listOf(setReg, needleReg), line)
                }
            }
            "array_key_exists", "key_exists" -> {
                if (arguments.size == 2 && arguments[1].value is PhpArrayExpr) {
                    val payload = extractConstantArrayPayload(arguments[1].value as PhpArrayExpr)?.first ?: return null
                    val intKeys = ArrayList<Long>()
                    val strKeys = ArrayList<String>()
                    var nextAuto = 0L
                    for (e in payload.entries) {
                        when {
                            e.intKey != null -> {
                                intKeys.add(e.intKey)
                                if (e.intKey >= nextAuto) nextAuto = e.intKey + 1L
                            }
                            e.strKey != null -> strKeys.add(e.strKey)
                            else -> intKeys.add(nextAuto++)
                        }
                    }
                    val desc = KphpPrecompiledHashSet.descriptorForArrayKeys(
                        key = "ak_${arguments[1].value.span.startLine}_${intKeys.size}_${strKeys.joinToString(",")}",
                        intKeys = intKeys,
                        strKeys = strKeys
                    )
                    ctx.moduleState.precompiledArtifacts.add(desc)
                    val setReg = ctx.builder.allocReg(DynamoType.Dynamic)
                    ctx.builder.loadPrecompiledObject(setReg, desc, line)
                    val keyReg = lowerExpr(arguments[0].value, ctx)
                    return emitIntrinsicOp(ctx, KphpIntrinsicOp.HASH_SET_CONTAINS, listOf(setReg, keyReg), line)
                }
            }
            "sprintf", "printf" -> {
                val fmtLit = arguments.firstOrNull()?.value as? PhpStringLit ?: return null
                val tplDesc = KphpFormatTemplateParser.buildDescriptor(DynamoFormatTemplateKind.SPRINTF, fmtLit.value)
                ctx.moduleState.formatTemplates.add(tplDesc)
                val tplReg = ctx.builder.allocReg(DynamoType.Dynamic)
                ctx.builder.loadFormatTemplate(tplReg, tplDesc, line)
                val restRegs = arguments.drop(1).map { lowerExpr(it.value, ctx) }
                val op = if (lowerName == "printf") KphpIntrinsicOp.FORMAT_PRINTF else KphpIntrinsicOp.FORMAT_EVAL
                return emitIntrinsicOp(ctx, op, listOf(tplReg) + restRegs, line)
            }
            "pack" -> {
                val fmtLit = arguments.firstOrNull()?.value as? PhpStringLit ?: return null
                val tplDesc = KphpFormatTemplateParser.buildDescriptor(DynamoFormatTemplateKind.PACK, fmtLit.value)
                ctx.moduleState.formatTemplates.add(tplDesc)
                val tplReg = ctx.builder.allocReg(DynamoType.Dynamic)
                ctx.builder.loadFormatTemplate(tplReg, tplDesc, line)
                val restRegs = arguments.drop(1).map { lowerExpr(it.value, ctx) }
                return emitIntrinsicOp(ctx, KphpIntrinsicOp.FORMAT_PACK, listOf(tplReg) + restRegs, line)
            }
            "date", "gmdate" -> {
                val fmtLit = arguments.firstOrNull()?.value as? PhpStringLit ?: return null
                val tplDesc = KphpFormatTemplateParser.buildDescriptor(DynamoFormatTemplateKind.DATE, fmtLit.value)
                ctx.moduleState.formatTemplates.add(tplDesc)
                val tplReg = ctx.builder.allocReg(DynamoType.Dynamic)
                ctx.builder.loadFormatTemplate(tplReg, tplDesc, line)
                val isGmtReg = emitConstBool(ctx, lowerName == "gmdate", line)
                val tsReg = if (arguments.size >= 2) lowerExpr(arguments[1].value, ctx) else emitConstNull(ctx, line)
                return emitIntrinsicOp(ctx, KphpIntrinsicOp.FORMAT_DATE, listOf(tplReg, isGmtReg, tsReg), line)
            }
        }
        return null
    }

    private fun resolveNativeJvmTypeName(rawPhpName: String, ctx: FnLoweringContext): String? {
        val clean = rawPhpName.removePrefix("\\")
        val canon = PhpIdentifiers.normalizeRegistryName(clean)
        ctx.moduleState.declaredClassFqnByCanonical[canon]?.let { return toDynamoTypeName(it, ctx.moduleState.packageName) }
        ctx.moduleState.declaredInterfaceFqnByCanonical[canon]?.let { return toDynamoTypeName(it, ctx.moduleState.packageName) }
        ctx.moduleState.declaredEnumFqnByCanonical[canon]?.let { return toDynamoTypeName(it, ctx.moduleState.packageName) }
        return resolveBuiltinJvmTypeOrInterface(canon, ctx.moduleState)
    }

    private fun requiresPhpObjectRuntime(decl: PhpClassDecl): Boolean {
        for (m in decl.members) {
            when (m) {
                is PhpMethodDecl -> {
                    val lower = m.name.lowercase()
                    if (lower in MAGIC_RUNTIME_OBJECT_METHODS) return true
                }
                is PhpPropertyDecl -> {
                    if (m.hooks.isNotEmpty() || m.setVisibility != null) return true
                    for (entry in m.entries) {
                        val def = entry.defaultValue
                        if (def != null && extractLiteralConstant(def) == null && def !is PhpNullLit) {
                            return true
                        }
                    }
                }
                else -> Unit
            }
        }
        return false
    }

    private fun resolveNativeJvmCatchType(rawPhpName: String, ctx: FnLoweringContext): String? {
        // Route all catch clauses through hooks.matchesExceptionType so both DynamoException(PhpObject)
        // and native JVM Throwable subclasses (as well as Generator::throw and multi-catch unions) match uniformly.
        return null
    }

    private fun resolveBuiltinJvmTypeOrInterface(canon: String, state: ModuleLoweringState): String? {
        BUILTIN_BASE_CLASSES[canon]?.let { return it }
        if (canon == "throwable") return "com.nexustools.kphp.runtime.PhpThrowable"
        val builtinSimple = BUILTIN_INTERFACES[canon] ?: return null
        val fqn = if (state.packageName.isEmpty()) builtinSimple else "${state.packageName}.$builtinSimple"
        if (state.synthesizedBuiltinInterfaces.add(canon)) {
            state.interfaces.add(
                DynamoInterfaceDecl(
                    name = builtinSimple,
                    packageName = state.packageName,
                    superInterfaces = emptyList(),
                    methods = emptyList(),
                    constants = emptyMap()
                )
            )
        }
        return fqn
    }

    private fun isBuiltinExceptionClassCanonical(canon: String): Boolean = canon in BUILTIN_BASE_CLASSES

    private fun isExceptionSubclassCanonical(canon: String, state: ModuleLoweringState): Boolean {
        var cur: String? = canon
        val visited = HashSet<String>()
        while (cur != null && visited.add(cur)) {
            if (isBuiltinExceptionClassCanonical(cur)) return true
            val clsDecl = state.declaredClassesByCanonical[cur] ?: return false
            val parent = clsDecl.extendsName ?: return false
            cur = PhpIdentifiers.normalizeRegistryName(parent.removePrefix("\\"))
        }
        return false
    }

    private fun isTruthyValueReg(ctx: FnLoweringContext, valueReg: Int, line: Int = -1): Int {
        val b = ctx.builder
        val boolReg = b.allocReg(DynamoType.Bool)
        b.dynUnary(DynamoOpcode.DYN_TO_BOOL, boolReg, valueReg, line)
        val boxed = b.allocReg(DynamoType.Dynamic)
        b.box(boxed, boolReg, DynamoType.Bool, line)
        ctx.regScalarTypes[boxed] = DynamoType.Bool
        return boxed
    }

    private fun emitConstNull(ctx: FnLoweringContext, line: Int = -1): Int {
        val r = ctx.builder.allocReg(DynamoType.Dynamic)
        ctx.builder.constNull(r, line)
        return r
    }

    private fun emitConstBool(ctx: FnLoweringContext, value: Boolean, line: Int = -1): Int {
        val r = ctx.builder.allocReg(DynamoType.Bool)
        ctx.builder.constBool(r, value, line)
        ctx.regScalarTypes[r] = DynamoType.Bool
        return r
    }

    private fun emitConstI64(ctx: FnLoweringContext, value: Long, line: Int = -1): Int {
        val r = ctx.builder.allocReg(DynamoType.I64)
        ctx.builder.constI64(r, value, line)
        ctx.regScalarTypes[r] = DynamoType.I64
        return r
    }

    private fun emitConstF64(ctx: FnLoweringContext, value: Double, line: Int = -1): Int {
        val r = ctx.builder.allocReg(DynamoType.F64)
        ctx.builder.constF64(r, value, line)
        ctx.regScalarTypes[r] = DynamoType.F64
        return r
    }

    private fun emitConstStr(ctx: FnLoweringContext, value: String, line: Int = -1): Int {
        ctx.moduleState.recordPrecompiledString(value)
        val r = ctx.builder.allocReg(DynamoType.Str)
        ctx.builder.constStr(r, value, line)
        ctx.regScalarTypes[r] = DynamoType.Str
        return r
    }

    private fun formatTypeNodeName(node: PhpTypeNode, ctx: FnLoweringContext): String = when (node) {
        is PhpNamedTypeNode -> {
            val lower = node.name.lowercase()
            if (lower in PRIMITIVE_PHP_TYPES) lower else ctx.resolveClassName(node)
        }
        is PhpNullableTypeNode -> "?${formatTypeNodeName(node.inner, ctx)}"
        is PhpUnionTypeNode -> node.types.joinToString("|") { formatTypeNodeName(it, ctx) }
        is PhpIntersectionTypeNode -> node.types.joinToString("&") { formatTypeNodeName(it, ctx) }
    }

    private fun extractLiteralConstant(expr: PhpExpression): Any? = when (expr) {
        is PhpNullLit -> null
        is PhpBoolLit -> expr.value
        is PhpIntLit -> expr.value
        is PhpFloatLit -> expr.value
        is PhpStringLit -> expr.value
        else -> null
    }

    private fun mapDynamoVisibility(raw: String): DynamoVisibility = when (raw.lowercase()) {
        "private" -> DynamoVisibility.PRIVATE
        "protected" -> DynamoVisibility.PROTECTED
        else -> DynamoVisibility.PUBLIC
    }

    private fun toDynamoSpan(span: PhpSourceSpan): DynamoSourceSpan? =
        if (span == PhpSourceSpan.UNKNOWN) null
        else DynamoSourceSpan(
            file = span.file,
            startLine = span.startLine,
            startColumn = span.startColumn,
            endLine = span.endLine,
            endColumn = span.endColumn
        )

    private fun sanitizeSymbol(raw: String): String =
        raw.replace(Regex("[^A-Za-z0-9_]"), "_")

    private fun sanitizeSimpleName(fqn: String): String =
        fqn.substringAfterLast('\\').replace(Regex("[^A-Za-z0-9_$]"), "_").ifEmpty { "PhpType" }

    private fun toPackageName(fqn: String, defaultPackage: String): String {
        val dir = fqn.substringBeforeLast('\\', "")
        return if (dir.isEmpty()) defaultPackage
        else "$defaultPackage.${dir.lowercase().replace('\\', '.')}"
    }

    private fun toDynamoTypeName(fqn: String, defaultPackage: String): String {
        val pkg = toPackageName(fqn, defaultPackage)
        val simple = sanitizeSimpleName(fqn)
        return if (pkg.isEmpty()) simple else "$pkg.$simple"
    }

    private fun normalizePathKey(path: String): String =
        path.replace('\\', '/').lowercase()

    companion object {
        private val PRIMITIVE_PHP_TYPES = setOf(
            "int", "float", "bool", "string", "array", "object", "callable", "iterable",
            "void", "never", "null", "mixed", "self", "parent", "static", "true", "false"
        )

        private val BUILTIN_BASE_CLASSES: Map<String, String> = mapOf(
            "exception" to "com.nexustools.kphp.compiler.KphpPhpExceptionBase",
            "runtimeexception" to "com.nexustools.kphp.compiler.KphpRuntimeExceptionBase",
            "unexpectedvalueexception" to "com.nexustools.kphp.compiler.KphpRuntimeExceptionBase",
            "overflowexception" to "com.nexustools.kphp.compiler.KphpRuntimeExceptionBase",
            "underflowexception" to "com.nexustools.kphp.compiler.KphpRuntimeExceptionBase",
            "outofboundsexception" to "com.nexustools.kphp.compiler.KphpRuntimeExceptionBase",
            "rangeexception" to "com.nexustools.kphp.compiler.KphpRuntimeExceptionBase",
            "logicexception" to "com.nexustools.kphp.compiler.KphpLogicExceptionBase",
            "invalidargumentexception" to "com.nexustools.kphp.compiler.KphpLogicExceptionBase",
            "domainexception" to "com.nexustools.kphp.compiler.KphpLogicExceptionBase",
            "lengthexception" to "com.nexustools.kphp.compiler.KphpLogicExceptionBase",
            "outofrangeexception" to "com.nexustools.kphp.compiler.KphpLogicExceptionBase",
            "badfunctioncallexception" to "com.nexustools.kphp.compiler.KphpLogicExceptionBase",
            "badmethodcallexception" to "com.nexustools.kphp.compiler.KphpLogicExceptionBase",
            "error" to "com.nexustools.kphp.compiler.KphpPhpErrorBase",
            "typeerror" to "com.nexustools.kphp.compiler.KphpPhpErrorBase",
            "valueerror" to "com.nexustools.kphp.compiler.KphpPhpErrorBase",
            "arithmeticerror" to "com.nexustools.kphp.compiler.KphpPhpErrorBase",
            "divisionbyzeroerror" to "com.nexustools.kphp.compiler.KphpPhpErrorBase",
            "parseerror" to "com.nexustools.kphp.compiler.KphpPhpErrorBase",
            "assertionerror" to "com.nexustools.kphp.compiler.KphpPhpErrorBase"
        )

        private val BUILTIN_INTERFACES: Map<String, String> = mapOf(
            "traversable" to "Traversable",
            "iterator" to "Iterator",
            "iteratoraggregate" to "IteratorAggregate",
            "arrayaccess" to "ArrayAccess",
            "countable" to "Countable",
            "serializable" to "Serializable",
            "jsonserializable" to "JsonSerializable",
            "stringable" to "Stringable",
            "unitenum" to "UnitEnum",
            "backedenum" to "BackedEnum",
            "datetimeinterface" to "DateTimeInterface"
        )

        private val MAGIC_RUNTIME_OBJECT_METHODS: Set<String> = setOf(
            "__get", "__set", "__isset", "__unset", "__call", "__clone", "__destruct"
        )
    }
}

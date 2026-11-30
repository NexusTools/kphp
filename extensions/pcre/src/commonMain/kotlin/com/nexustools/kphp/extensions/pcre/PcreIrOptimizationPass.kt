package com.nexustools.kphp.extensions.pcre

import com.nexustools.jitdynamo.ir.DynamoBasicBlock
import com.nexustools.jitdynamo.ir.DynamoClassDecl
import com.nexustools.jitdynamo.ir.DynamoConstantPool
import com.nexustools.jitdynamo.ir.DynamoEnumDecl
import com.nexustools.jitdynamo.ir.DynamoFunctionDecl
import com.nexustools.jitdynamo.ir.DynamoInstruction
import com.nexustools.jitdynamo.ir.DynamoModule
import com.nexustools.jitdynamo.ir.DynamoNamespaceDecl
import com.nexustools.jitdynamo.ir.DynamoOpcode
import com.nexustools.jitdynamo.ir.DynamoPrecompiledArtifactDescriptor
import com.nexustools.jitdynamo.ir.DynamoRegexDescriptor
import com.nexustools.jitdynamo.ir.DynamoRegexDialect
import com.nexustools.jitdynamo.ir.DynamoType
import com.nexustools.jitdynamo.ir.opt.DynamoIrOptimizationPass
import com.nexustools.jitdynamo.ir.opt.DynamoOptimizationPassContext
import com.nexustools.jitdynamo.ir.opt.DynamoOptimizationPhase

/**
 * Pluggable `jitdynamo` IR optimization pass for the `pcre` extension.
 *
 * Runs at [DynamoOptimizationPhase.POST_IPSCCP] so it optimizes both direct regex literals
 * and pattern literals propagated across helper inlining / IPSCCP:
 * - Folds pure constant `preg_quote`, `preg_match` (2-arg), `preg_match_all` (2-arg),
 *   `preg_replace`/`preg_filter` (constant scalar subject/replacement), and `preg_split`
 *   (when offset capture is disabled) directly at compile time.
 * - Pre-parses PCRE delimiter, flags, and named capture groups via [PcreCompiler], interns
 *   [DynamoRegexDescriptor] + [DynamoPrecompiledArtifactDescriptor] (`kphp.pcre.pattern`),
 *   emits `LOAD_PRECOMPILED_OBJECT`, and rewrites `preg_*` calls to fast precompiled
 *   entrypoints (`__kphp_pcre_*_precompiled`) that LICM can hoist out of loops.
 */
class PcreIrOptimizationPass(
    private val patternCache: PcrePatternCache = PcrePatternCache()
) : DynamoIrOptimizationPass {
    override val id: String = PASS_ID
    override val phase: DynamoOptimizationPhase = DynamoOptimizationPhase.POST_IPSCCP
    override val priority: Int = 100

    override fun optimize(module: DynamoModule, context: DynamoOptimizationPassContext): DynamoModule {
        var currentModule = module
        var anyModuleChanged = false

        fun transformFn(fn: DynamoFunctionDecl): DynamoFunctionDecl {
            val (updatedModule, updatedFn, fnChanged) = optimizeFunction(currentModule, fn, context)
            if (fnChanged) {
                currentModule = updatedModule
                anyModuleChanged = true
            }
            return updatedFn
        }

        val rewritten = rewriteModuleFunctions(currentModule, ::transformFn)
        return if (anyModuleChanged) {
            rewritten.copy(
                compiledRegexPool = currentModule.compiledRegexPool,
                precompiledArtifactPool = currentModule.precompiledArtifactPool
            )
        } else {
            module
        }
    }

    private fun optimizeFunction(
        initialModule: DynamoModule,
        initialFn: DynamoFunctionDecl,
        context: DynamoOptimizationPassContext
    ): Triple<DynamoModule, DynamoFunctionDecl, Boolean> {
        if (initialFn.blocks.isEmpty()) return Triple(initialModule, initialFn, false)

        var currentModule = initialModule
        var currentFn = initialFn
        var regCount = initialFn.registerCount
        val regTypes = initialFn.registerTypes.toMutableList()
        var changed = false

        val newBlocks = ArrayList<DynamoBasicBlock>(initialFn.blocks.size)
        for (block in initialFn.blocks) {
            val localConsts = HashMap<Int, Any?>()
            val outInstrs = ArrayList<DynamoInstruction>(block.instructions.size)

            for (instr in block.instructions) {
                trackLocalConstant(currentFn, context, instr, localConsts)

                if (instr.opcode != DynamoOpcode.CALL_DIRECT) {
                    outInstrs.add(instr)
                    continue
                }

                val callee = currentFn.constantPool.symbols.getOrNull(instr.symbolIndex)
                if (callee == null) {
                    outInstrs.add(instr)
                    continue
                }

                val canon = callee.trimStart('\\').lowercase()
                if (canon == "preg_quote") {
                    val folded = tryFoldPregQuote(currentFn, instr, localConsts, context)
                    if (folded != null) {
                        currentFn = folded.first
                        outInstrs.add(folded.second)
                        localConsts[folded.second.dst] = currentFn.constantPool.strings[folded.second.constIndex]
                        changed = true
                        continue
                    }
                    outInstrs.add(instr)
                    continue
                }

                val precompiledCallee = PRECOMPILED_ENTRYPOINTS[canon]
                if (precompiledCallee == null || instr.argRegs.isEmpty()) {
                    outInstrs.add(instr)
                    continue
                }

                val patReg = instr.argRegs[0]
                val rawPattern = resolveConstString(currentFn, context, localConsts, patReg)
                if (rawPattern == null) {
                    outInstrs.add(instr)
                    continue
                }

                val compiled = try {
                    patternCache.getOrCompile(rawPattern)
                } catch (_: PcreCompiler.PcreCompileException) {
                    outInstrs.add(instr)
                    continue
                }

                // Attempt full compile-time constant folding when safe.
                val foldedResult = tryFoldPurePcreCall(
                    canon = canon,
                    compiled = compiled,
                    fn = currentFn,
                    instr = instr,
                    localConsts = localConsts,
                    context = context,
                    allocReg = { type ->
                        val r = regCount++
                        regTypes.add(type)
                        r
                    }
                )
                if (foldedResult != null) {
                    currentFn = foldedResult.fn
                    outInstrs.addAll(foldedResult.instructions)
                    if (foldedResult.foldedScalar != SENTINEL_UNSET && instr.dst >= 0) {
                        localConsts[instr.dst] = foldedResult.foldedScalar
                    }
                    changed = true
                    continue
                }

                // Hoist precompiled regex & artifact descriptor and rewrite call to precompiled entrypoint.
                val regexDesc = DynamoRegexDescriptor(
                    pattern = compiled.source,
                    flags = PcreExtension.flagsToString(compiled.flags),
                    dialect = DynamoRegexDialect.PCRE,
                    delimiter = rawPattern[0],
                    namedGroups = compiled.namedGroupIndices.mapValues { it.value.first() }
                )
                val (m1, _) = context.internRegex(currentModule, regexDesc)
                currentModule = m1
                val (f1, _) = context.internRegex(currentFn, regexDesc)
                currentFn = f1

                val artifactDesc = DynamoPrecompiledArtifactDescriptor(
                    kindTag = PcreExtension.ARTIFACT_KIND_PATTERN,
                    key = rawPattern,
                    payload = mapOf(
                        "rawPattern" to rawPattern,
                        "source" to compiled.source,
                        "flags" to compiled.flags,
                        "groupCount" to compiled.groupCount,
                        "delimiter" to rawPattern[0].toString()
                    )
                )
                val (m2, _) = context.internPrecompiledArtifact(currentModule, artifactDesc)
                currentModule = m2

                val precompReg = regCount++
                regTypes.add(DynamoType.Dynamic)
                val (f2, loadInstr) = context.buildLoadPrecompiledObject(currentFn, precompReg, artifactDesc, instr.line)
                currentFn = f2

                val (f3, symIdx) = internSymbol(currentFn, precompiledCallee)
                currentFn = f3

                val rewrittenArgs = instr.argRegs.copyOf()
                rewrittenArgs[0] = precompReg

                outInstrs.add(loadInstr)
                outInstrs.add(
                    instr.copy(
                        symbolIndex = symIdx,
                        argRegs = rewrittenArgs
                    )
                )
                changed = true
            }

            newBlocks.add(block.copy(instructions = outInstrs))
        }

        if (!changed) return Triple(initialModule, initialFn, false)
        val finalFn = currentFn.copy(
            blocks = newBlocks,
            registerCount = regCount,
            registerTypes = regTypes
        )
        return Triple(currentModule, finalFn, true)
    }

    private fun tryFoldPregQuote(
        fn: DynamoFunctionDecl,
        instr: DynamoInstruction,
        localConsts: Map<Int, Any?>,
        context: DynamoOptimizationPassContext
    ): Pair<DynamoFunctionDecl, DynamoInstruction>? {
        if (instr.dst < 0 || instr.argRegs.isEmpty() || instr.argRegs.size > 2) return null
        val input = resolveConstString(fn, context, localConsts, instr.argRegs[0]) ?: return null
        val delim: Char? = if (instr.argRegs.size == 2) {
            val dReg = instr.argRegs[1]
            if (isKnownNull(fn, context, localConsts, dReg)) {
                null
            } else {
                val dStr = resolveConstString(fn, context, localConsts, dReg) ?: return null
                dStr.firstOrNull()
            }
        } else {
            null
        }
        val quoted = PcreExtension.quoteRegex(input, delim)
        val (updatedFn, strIdx) = internString(fn, quoted)
        return updatedFn to DynamoInstruction(
            opcode = DynamoOpcode.CONST_STR,
            dst = instr.dst,
            constIndex = strIdx,
            line = instr.line
        )
    }

    private class FoldOutcome(
        val fn: DynamoFunctionDecl,
        val instructions: List<DynamoInstruction>,
        val foldedScalar: Any?
    )

    private fun tryFoldPurePcreCall(
        canon: String,
        compiled: PcrePattern,
        fn: DynamoFunctionDecl,
        instr: DynamoInstruction,
        localConsts: Map<Int, Any?>,
        context: DynamoOptimizationPassContext,
        allocReg: (DynamoType) -> Int
    ): FoldOutcome? {
        if (instr.dst < 0) return null
        return when (canon) {
            "preg_match" -> {
                if (instr.argRegs.size != 2) return null
                val subject = resolveConstString(fn, context, localConsts, instr.argRegs[1]) ?: return null
                val matched = try {
                    PcreMatcher(compiled, subject.encodeToByteArray()).find(0) != null
                } catch (_: PcreMatcher.BadUtf8Exception) {
                    return null
                } catch (_: PcreMatcher.BacktrackLimitExceededException) {
                    return null
                }
                val count = if (matched) 1L else 0L
                val (updatedFn, intIdx) = internInt(fn, count)
                FoldOutcome(
                    updatedFn,
                    listOf(
                        DynamoInstruction(
                            opcode = DynamoOpcode.CONST_I64,
                            dst = instr.dst,
                            constIndex = intIdx,
                            immLong = count,
                            line = instr.line
                        )
                    ),
                    count
                )
            }
            "preg_match_all" -> {
                if (instr.argRegs.size != 2) return null
                val subject = resolveConstString(fn, context, localConsts, instr.argRegs[1]) ?: return null
                val count = try {
                    PcreMatcher(compiled, subject.encodeToByteArray()).findAll(0).size.toLong()
                } catch (_: PcreMatcher.BadUtf8Exception) {
                    return null
                } catch (_: PcreMatcher.BacktrackLimitExceededException) {
                    return null
                }
                val (updatedFn, intIdx) = internInt(fn, count)
                FoldOutcome(
                    updatedFn,
                    listOf(
                        DynamoInstruction(
                            opcode = DynamoOpcode.CONST_I64,
                            dst = instr.dst,
                            constIndex = intIdx,
                            immLong = count,
                            line = instr.line
                        )
                    ),
                    count
                )
            }
            "preg_replace", "preg_filter" -> {
                if (instr.argRegs.size !in 3..4) return null
                val rep = resolveConstString(fn, context, localConsts, instr.argRegs[1]) ?: return null
                val subject = resolveConstString(fn, context, localConsts, instr.argRegs[2]) ?: return null
                val limit = if (instr.argRegs.size == 4) {
                    resolveConstInt(fn, context, localConsts, instr.argRegs[3])?.toInt() ?: return null
                } else {
                    -1
                }
                val result = try {
                    PcreExtension.replaceBytes(compiled, rep, subject.encodeToByteArray(), limit)
                } catch (_: PcreMatcher.BadUtf8Exception) {
                    return null
                } catch (_: PcreMatcher.BacktrackLimitExceededException) {
                    return null
                }
                if (canon == "preg_filter" && result.replacementCount == 0L) {
                    FoldOutcome(
                        fn,
                        listOf(DynamoInstruction(opcode = DynamoOpcode.CONST_NULL, dst = instr.dst, line = instr.line)),
                        null
                    )
                } else {
                    val outStr = result.bytes.decodeToString()
                    val (updatedFn, strIdx) = internString(fn, outStr)
                    FoldOutcome(
                        updatedFn,
                        listOf(
                            DynamoInstruction(
                                opcode = DynamoOpcode.CONST_STR,
                                dst = instr.dst,
                                constIndex = strIdx,
                                line = instr.line
                            )
                        ),
                        outStr
                    )
                }
            }
            "preg_split" -> {
                if (instr.argRegs.size !in 2..4) return null
                val subject = resolveConstString(fn, context, localConsts, instr.argRegs[1]) ?: return null
                val limit = if (instr.argRegs.size >= 3) {
                    resolveConstInt(fn, context, localConsts, instr.argRegs[2])?.toInt() ?: return null
                } else {
                    -1
                }
                val flags = if (instr.argRegs.size >= 4) {
                    resolveConstInt(fn, context, localConsts, instr.argRegs[3])?.toInt() ?: return null
                } else {
                    0
                }
                if ((flags and PcreExtension.PREG_SPLIT_OFFSET_CAPTURE) != 0) return null
                val pieces = try {
                    PcreExtension.splitBytes(compiled, subject.encodeToByteArray(), limit, flags)
                } catch (_: PcreMatcher.BadUtf8Exception) {
                    return null
                } catch (_: PcreMatcher.BacktrackLimitExceededException) {
                    return null
                }
                var curFn = fn
                val emitted = ArrayList<DynamoInstruction>(pieces.size + 1)
                val elemRegs = IntArray(pieces.size)
                for (i in pieces.indices) {
                    val reg = allocReg(DynamoType.Str)
                    val (fNext, strIdx) = internString(curFn, pieces[i].first.decodeToString())
                    curFn = fNext
                    elemRegs[i] = reg
                    emitted.add(
                        DynamoInstruction(
                            opcode = DynamoOpcode.CONST_STR,
                            dst = reg,
                            constIndex = strIdx,
                            line = instr.line
                        )
                    )
                }
                emitted.add(
                    DynamoInstruction(
                        opcode = DynamoOpcode.NEW_ARRAY,
                        dst = instr.dst,
                        argRegs = elemRegs,
                        line = instr.line
                    )
                )
                FoldOutcome(curFn, emitted, SENTINEL_UNSET)
            }
            else -> null
        }
    }

    private fun trackLocalConstant(
        fn: DynamoFunctionDecl,
        context: DynamoOptimizationPassContext,
        instr: DynamoInstruction,
        localConsts: MutableMap<Int, Any?>
    ) {
        if (instr.dst < 0) return
        when (instr.opcode) {
            DynamoOpcode.CONST_STR -> localConsts[instr.dst] = fn.constantPool.strings.getOrNull(instr.constIndex)
            DynamoOpcode.CONST_I32, DynamoOpcode.CONST_I64 -> localConsts[instr.dst] = instr.immLong
            DynamoOpcode.CONST_F64 -> localConsts[instr.dst] = instr.immDouble
            DynamoOpcode.CONST_BOOL -> localConsts[instr.dst] = instr.immBool
            DynamoOpcode.CONST_NULL -> localConsts[instr.dst] = null
            DynamoOpcode.MOVE -> {
                if (localConsts.containsKey(instr.srcA)) {
                    localConsts[instr.dst] = localConsts[instr.srcA]
                } else if (context.hasConstant(fn.id, instr.srcA)) {
                    localConsts[instr.dst] = context.constantOf(fn.id, instr.srcA)
                } else {
                    localConsts.remove(instr.dst)
                }
            }
            else -> localConsts.remove(instr.dst)
        }
    }

    private fun resolveConstString(
        fn: DynamoFunctionDecl,
        context: DynamoOptimizationPassContext,
        localConsts: Map<Int, Any?>,
        reg: Int
    ): String? {
        if (reg < 0) return null
        if (context.hasConstant(fn.id, reg)) {
            val v = context.constantOf(fn.id, reg)
            if (v is String) return v
        }
        return localConsts[reg] as? String
    }

    private fun resolveConstInt(
        fn: DynamoFunctionDecl,
        context: DynamoOptimizationPassContext,
        localConsts: Map<Int, Any?>,
        reg: Int
    ): Long? {
        if (reg < 0) return null
        val v = if (context.hasConstant(fn.id, reg)) context.constantOf(fn.id, reg) else localConsts[reg]
        return when (v) {
            is Long -> v
            is Int -> v.toLong()
            else -> null
        }
    }

    private fun isKnownNull(
        fn: DynamoFunctionDecl,
        context: DynamoOptimizationPassContext,
        localConsts: Map<Int, Any?>,
        reg: Int
    ): Boolean {
        if (reg < 0) return false
        if (context.hasConstant(fn.id, reg)) return context.constantOf(fn.id, reg) == null
        return localConsts.containsKey(reg) && localConsts[reg] == null
    }

    companion object {
        const val PASS_ID: String = "kphp.pcre.ir"
        private val SENTINEL_UNSET = Any()

        private val PRECOMPILED_ENTRYPOINTS = mapOf(
            "preg_match" to "__kphp_pcre_match_precompiled",
            "preg_match_all" to "__kphp_pcre_match_all_precompiled",
            "preg_replace" to "__kphp_pcre_replace_precompiled",
            "preg_filter" to "__kphp_pcre_filter_precompiled",
            "preg_replace_callback" to "__kphp_pcre_replace_callback_precompiled",
            "preg_split" to "__kphp_pcre_split_precompiled",
            "preg_grep" to "__kphp_pcre_grep_precompiled"
        )
    }
}

private fun internSymbol(fn: DynamoFunctionDecl, symbol: String): Pair<DynamoFunctionDecl, Int> {
    val existing = fn.constantPool.symbols
    for (i in existing.indices) {
        if (existing[i] == symbol) return fn to i
    }
    val pool = fn.constantPool
    val updatedPool = DynamoConstantPool(
        ints = pool.ints,
        doubles = pool.doubles,
        strings = pool.strings,
        symbols = existing + symbol,
        byteBlobs = pool.byteBlobs,
        regexDescriptors = pool.regexDescriptors,
        formatTemplates = pool.formatTemplates,
        precompiledArtifacts = pool.precompiledArtifacts
    )
    return fn.copy(constantPool = updatedPool) to existing.size
}

private fun internString(fn: DynamoFunctionDecl, value: String): Pair<DynamoFunctionDecl, Int> {
    val existing = fn.constantPool.strings
    for (i in existing.indices) {
        if (existing[i] == value) return fn to i
    }
    val pool = fn.constantPool
    val updatedPool = DynamoConstantPool(
        ints = pool.ints,
        doubles = pool.doubles,
        strings = existing + value,
        symbols = pool.symbols,
        byteBlobs = pool.byteBlobs,
        regexDescriptors = pool.regexDescriptors,
        formatTemplates = pool.formatTemplates,
        precompiledArtifacts = pool.precompiledArtifacts
    )
    return fn.copy(constantPool = updatedPool) to existing.size
}

private fun internInt(fn: DynamoFunctionDecl, value: Long): Pair<DynamoFunctionDecl, Int> {
    val existing = fn.constantPool.ints
    for (i in existing.indices) {
        if (existing[i] == value) return fn to i
    }
    val pool = fn.constantPool
    val updatedPool = DynamoConstantPool(
        ints = existing + value,
        doubles = pool.doubles,
        strings = pool.strings,
        symbols = pool.symbols,
        byteBlobs = pool.byteBlobs,
        regexDescriptors = pool.regexDescriptors,
        formatTemplates = pool.formatTemplates,
        precompiledArtifacts = pool.precompiledArtifacts
    )
    return fn.copy(constantPool = updatedPool) to existing.size
}

private fun rewriteFnAndNested(
    fn: DynamoFunctionDecl,
    transform: (DynamoFunctionDecl) -> DynamoFunctionDecl
): DynamoFunctionDecl {
    val transformedSelf = transform(fn)
    if (transformedSelf.nestedFunctions.isEmpty()) return transformedSelf
    return transformedSelf.copy(
        nestedFunctions = transformedSelf.nestedFunctions.map { rewriteFnAndNested(it, transform) }
    )
}

private fun rewriteClassFunctions(
    cls: DynamoClassDecl,
    transform: (DynamoFunctionDecl) -> DynamoFunctionDecl
): DynamoClassDecl = cls.copy(
    constructors = cls.constructors.map { it.copy(function = rewriteFnAndNested(it.function, transform)) },
    methods = cls.methods.map { it.copy(function = rewriteFnAndNested(it.function, transform)) },
    staticMethods = cls.staticMethods.map { it.copy(function = rewriteFnAndNested(it.function, transform)) },
    nestedClasses = cls.nestedClasses.map { rewriteClassFunctions(it, transform) }
)

private fun rewriteEnumFunctions(
    en: DynamoEnumDecl,
    transform: (DynamoFunctionDecl) -> DynamoFunctionDecl
): DynamoEnumDecl = en.copy(
    methods = en.methods.map { it.copy(function = rewriteFnAndNested(it.function, transform)) },
    staticMethods = en.staticMethods.map { it.copy(function = rewriteFnAndNested(it.function, transform)) }
)

private fun rewriteNamespaceFunctions(
    ns: DynamoNamespaceDecl,
    transform: (DynamoFunctionDecl) -> DynamoFunctionDecl
): DynamoNamespaceDecl = ns.copy(
    namespaces = ns.namespaces.map { rewriteNamespaceFunctions(it, transform) },
    classes = ns.classes.map { rewriteClassFunctions(it, transform) },
    enums = ns.enums.map { rewriteEnumFunctions(it, transform) },
    functions = ns.functions.map { rewriteFnAndNested(it, transform) }
)

private fun rewriteModuleFunctions(
    module: DynamoModule,
    transform: (DynamoFunctionDecl) -> DynamoFunctionDecl
): DynamoModule = module.copy(
    topLevelInit = module.topLevelInit?.let { rewriteFnAndNested(it, transform) },
    functions = module.functions.map { rewriteFnAndNested(it, transform) },
    classes = module.classes.map { rewriteClassFunctions(it, transform) },
    enums = module.enums.map { rewriteEnumFunctions(it, transform) },
    namespaces = module.namespaces.map { rewriteNamespaceFunctions(it, transform) }
)

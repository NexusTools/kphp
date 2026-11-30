package com.nexustools.kphp.extensions.hash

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
import com.nexustools.jitdynamo.ir.DynamoType
import com.nexustools.jitdynamo.ir.opt.DynamoIrOptimizationPass
import com.nexustools.jitdynamo.ir.opt.DynamoOptimizationPassContext
import com.nexustools.jitdynamo.ir.opt.DynamoOptimizationPhase

/**
 * Pluggable `jitdynamo` IR optimization pass for the `hash` extension.
 *
 * - Folds constant `md5`, `sha1`, `crc32`, `hash`, and `hash_hmac` calls directly at
 *   compile time (including constants resolved via IPSCCP / inlining).
 * - Pre-normalizes and validates constant algorithm strings into `kphp.hash.algo`
 *   [DynamoPrecompiledArtifactDescriptor]s hoisted via `LOAD_PRECOMPILED_OBJECT`,
 *   rewriting calls to `__kphp_hash*_planned` so runtime calls never re-normalize or
 *   re-validate algorithm names.
 */
class HashIrOptimizationPass : DynamoIrOptimizationPass {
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
            rewritten.copy(precompiledArtifactPool = currentModule.precompiledArtifactPool)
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
                trackLocalConstant(currentFn, instr, localConsts)

                if (instr.opcode != DynamoOpcode.CALL_DIRECT || instr.dst < 0 || instr.argRegs.isEmpty()) {
                    outInstrs.add(instr)
                    continue
                }

                val callee = currentFn.constantPool.symbols.getOrNull(instr.symbolIndex)
                if (callee == null) {
                    outInstrs.add(instr)
                    continue
                }

                val canon = callee.trimStart('\\').lowercase()
                when (canon) {
                    "md5", "sha1" -> {
                        if (instr.argRegs.size > 2) {
                            outInstrs.add(instr)
                            continue
                        }
                        val dataBytes = resolveConstBytes(currentFn, context, localConsts, instr.argRegs[0])
                        val raw = resolveConstBool(currentFn, context, localConsts, instr.argRegs.getOrNull(1), false)
                        if (dataBytes == null || raw == null) {
                            outInstrs.add(instr)
                            continue
                        }
                        val digest = HashDigestSupport.computeDigestBytesNormalized(canon, dataBytes)
                        if (digest == null) {
                            outInstrs.add(instr)
                            continue
                        }
                        val emitted = emitDigestResult(currentFn, instr.dst, digest, raw, instr.line, localConsts)
                        currentFn = emitted.first
                        outInstrs.add(emitted.second)
                        changed = true
                    }

                    "crc32" -> {
                        if (instr.argRegs.size != 1) {
                            outInstrs.add(instr)
                            continue
                        }
                        val dataBytes = resolveConstBytes(currentFn, context, localConsts, instr.argRegs[0])
                        if (dataBytes == null) {
                            outInstrs.add(instr)
                            continue
                        }
                        val crc = LegacyDigests.crc32(dataBytes)
                        val (fNext, intIdx) = internInt(currentFn, crc)
                        currentFn = fNext
                        outInstrs.add(
                            DynamoInstruction(
                                opcode = DynamoOpcode.CONST_I64,
                                dst = instr.dst,
                                constIndex = intIdx,
                                immLong = crc,
                                line = instr.line
                            )
                        )
                        localConsts[instr.dst] = crc
                        changed = true
                    }

                    "hash" -> {
                        val algoRaw = resolveConstString(currentFn, context, localConsts, instr.argRegs[0])
                        if (algoRaw == null) {
                            outInstrs.add(instr)
                            continue
                        }
                        val normAlgo = HashDigestSupport.normalizeAlgo(algoRaw)
                        if (!HashDigestSupport.isSupportedAlgo(normAlgo)) {
                            outInstrs.add(instr)
                            continue
                        }
                        val dataBytes = if (instr.argRegs.size >= 2) {
                            resolveConstBytes(currentFn, context, localConsts, instr.argRegs[1])
                        } else null
                        val raw = resolveConstBool(currentFn, context, localConsts, instr.argRegs.getOrNull(2), false)
                        if (dataBytes != null && raw != null && instr.argRegs.size in 2..3) {
                            val digest = HashDigestSupport.computeDigestBytesNormalized(normAlgo, dataBytes)
                            if (digest != null) {
                                val emitted = emitDigestResult(currentFn, instr.dst, digest, raw, instr.line, localConsts)
                                currentFn = emitted.first
                                outInstrs.add(emitted.second)
                                changed = true
                                continue
                            }
                        }
                        val (mNext, fNext, rewrittenCall) = rewriteWithAlgoPlan(
                            currentModule,
                            currentFn,
                            context,
                            instr,
                            normAlgo,
                            "__kphp_hash_planned"
                        ) {
                            val r = regCount++
                            regTypes.add(DynamoType.Dynamic)
                            r
                        }
                        currentModule = mNext
                        currentFn = fNext
                        outInstrs.addAll(rewrittenCall)
                        changed = true
                    }

                    "hash_hmac" -> {
                        val algoRaw = resolveConstString(currentFn, context, localConsts, instr.argRegs[0])
                        if (algoRaw == null) {
                            outInstrs.add(instr)
                            continue
                        }
                        val normAlgo = HashDigestSupport.normalizeAlgo(algoRaw)
                        if (!HashDigestSupport.isSupportedAlgo(normAlgo)) {
                            outInstrs.add(instr)
                            continue
                        }
                        val dataBytes = if (instr.argRegs.size >= 2) {
                            resolveConstBytes(currentFn, context, localConsts, instr.argRegs[1])
                        } else null
                        val keyBytes = if (instr.argRegs.size >= 3) {
                            resolveConstBytes(currentFn, context, localConsts, instr.argRegs[2])
                        } else null
                        val raw = resolveConstBool(currentFn, context, localConsts, instr.argRegs.getOrNull(3), false)
                        if (dataBytes != null && keyBytes != null && raw != null && instr.argRegs.size in 3..4) {
                            val mac = HashDigestSupport.computeHmacBytesNormalized(normAlgo, dataBytes, keyBytes)
                            if (mac != null) {
                                val emitted = emitDigestResult(currentFn, instr.dst, mac, raw, instr.line, localConsts)
                                currentFn = emitted.first
                                outInstrs.add(emitted.second)
                                changed = true
                                continue
                            }
                        }
                        val (mNext, fNext, rewrittenCall) = rewriteWithAlgoPlan(
                            currentModule,
                            currentFn,
                            context,
                            instr,
                            normAlgo,
                            "__kphp_hash_hmac_planned"
                        ) {
                            val r = regCount++
                            regTypes.add(DynamoType.Dynamic)
                            r
                        }
                        currentModule = mNext
                        currentFn = fNext
                        outInstrs.addAll(rewrittenCall)
                        changed = true
                    }

                    "hash_file", "hash_hmac_file", "hash_init", "hash_pbkdf2", "hash_hkdf" -> {
                        val algoRaw = resolveConstString(currentFn, context, localConsts, instr.argRegs[0])
                        if (algoRaw == null) {
                            outInstrs.add(instr)
                            continue
                        }
                        val normAlgo = HashDigestSupport.normalizeAlgo(algoRaw)
                        if (!HashDigestSupport.isSupportedAlgo(normAlgo)) {
                            outInstrs.add(instr)
                            continue
                        }
                        val plannedCallee = PLANNED_ENTRYPOINTS[canon]!!
                        val (mNext, fNext, rewrittenCall) = rewriteWithAlgoPlan(
                            currentModule,
                            currentFn,
                            context,
                            instr,
                            normAlgo,
                            plannedCallee
                        ) {
                            val r = regCount++
                            regTypes.add(DynamoType.Dynamic)
                            r
                        }
                        currentModule = mNext
                        currentFn = fNext
                        outInstrs.addAll(rewrittenCall)
                        changed = true
                    }

                    else -> outInstrs.add(instr)
                }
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

    private fun rewriteWithAlgoPlan(
        module: DynamoModule,
        fn: DynamoFunctionDecl,
        context: DynamoOptimizationPassContext,
        instr: DynamoInstruction,
        normalizedAlgo: String,
        plannedCallee: String,
        allocReg: () -> Int
    ): Triple<DynamoModule, DynamoFunctionDecl, List<DynamoInstruction>> {
        val digestBytes = HashDigestSupport.defaultDigestBytes(normalizedAlgo)
        val descriptor = DynamoPrecompiledArtifactDescriptor(
            kindTag = HashExtension.ARTIFACT_KIND_ALGO,
            key = normalizedAlgo,
            payload = mapOf(
                "algo" to normalizedAlgo,
                "digestBytes" to digestBytes,
                "supported" to true
            )
        )
        val (mNext, _) = context.internPrecompiledArtifact(module, descriptor)
        val planReg = allocReg()
        val (f1, loadPlan) = context.buildLoadPrecompiledObject(fn, planReg, descriptor, instr.line)
        val (f2, symIdx) = internSymbol(f1, plannedCallee)
        val newArgs = instr.argRegs.copyOf()
        newArgs[0] = planReg
        return Triple(
            mNext,
            f2,
            listOf(
                loadPlan,
                instr.copy(symbolIndex = symIdx, argRegs = newArgs)
            )
        )
    }

    private fun emitDigestResult(
        fn: DynamoFunctionDecl,
        dst: Int,
        bytes: ByteArray,
        raw: Boolean,
        line: Int,
        localConsts: MutableMap<Int, Any?>
    ): Pair<DynamoFunctionDecl, DynamoInstruction> = if (raw) {
        localConsts[dst] = bytes
        val (fNext, bIdx) = internBytes(fn, bytes)
        fNext to DynamoInstruction(opcode = DynamoOpcode.CONST_BYTES, dst = dst, constIndex = bIdx, line = line)
    } else {
        val hex = HashDigestSupport.toHex(bytes)
        localConsts[dst] = hex
        val (fNext, sIdx) = internString(fn, hex)
        fNext to DynamoInstruction(opcode = DynamoOpcode.CONST_STR, dst = dst, constIndex = sIdx, line = line)
    }

    private fun trackLocalConstant(
        fn: DynamoFunctionDecl,
        instr: DynamoInstruction,
        localConsts: MutableMap<Int, Any?>
    ) {
        if (instr.dst < 0) return
        when (instr.opcode) {
            DynamoOpcode.CONST_STR -> localConsts[instr.dst] = fn.constantPool.strings.getOrNull(instr.constIndex)
            DynamoOpcode.CONST_BYTES -> localConsts[instr.dst] = fn.constantPool.byteBlobs.getOrNull(instr.constIndex)
            DynamoOpcode.CONST_I32, DynamoOpcode.CONST_I64 -> localConsts[instr.dst] = instr.immLong
            DynamoOpcode.CONST_F64 -> localConsts[instr.dst] = instr.immDouble
            DynamoOpcode.CONST_BOOL -> localConsts[instr.dst] = instr.immBool
            DynamoOpcode.CONST_NULL -> localConsts[instr.dst] = null
            DynamoOpcode.MOVE -> {
                if (localConsts.containsKey(instr.srcA)) localConsts[instr.dst] = localConsts[instr.srcA]
                else localConsts.remove(instr.dst)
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
        val v = if (context.hasConstant(fn.id, reg)) context.constantOf(fn.id, reg) else localConsts[reg]
        return v as? String
    }

    private fun resolveConstBytes(
        fn: DynamoFunctionDecl,
        context: DynamoOptimizationPassContext,
        localConsts: Map<Int, Any?>,
        reg: Int
    ): ByteArray? {
        if (reg < 0) return null
        val has = context.hasConstant(fn.id, reg) || localConsts.containsKey(reg)
        if (!has) return null
        return when (val v = if (context.hasConstant(fn.id, reg)) context.constantOf(fn.id, reg) else localConsts[reg]) {
            is ByteArray -> v
            is String -> v.encodeToByteArray()
            null -> ByteArray(0)
            is Boolean -> if (v) "1".encodeToByteArray() else ByteArray(0)
            is Long -> v.toString().encodeToByteArray()
            is Int -> v.toString().encodeToByteArray()
            else -> null
        }
    }

    private fun resolveConstBool(
        fn: DynamoFunctionDecl,
        context: DynamoOptimizationPassContext,
        localConsts: Map<Int, Any?>,
        reg: Int?,
        defaultVal: Boolean
    ): Boolean? {
        if (reg == null || reg < 0) return defaultVal
        val has = context.hasConstant(fn.id, reg) || localConsts.containsKey(reg)
        if (!has) return null
        return when (val v = if (context.hasConstant(fn.id, reg)) context.constantOf(fn.id, reg) else localConsts[reg]) {
            is Boolean -> v
            is Long -> v != 0L
            is Int -> v != 0
            is String -> v.isNotEmpty() && v != "0"
            null -> false
            else -> null
        }
    }

    companion object {
        const val PASS_ID: String = "kphp.hash.ir"

        private val PLANNED_ENTRYPOINTS = mapOf(
            "hash_file" to "__kphp_hash_file_planned",
            "hash_hmac_file" to "__kphp_hash_hmac_file_planned",
            "hash_init" to "__kphp_hash_init_planned",
            "hash_pbkdf2" to "__kphp_hash_pbkdf2_planned",
            "hash_hkdf" to "__kphp_hash_hkdf_planned"
        )
    }
}

private fun internSymbol(fn: DynamoFunctionDecl, symbol: String): Pair<DynamoFunctionDecl, Int> {
    val existing = fn.constantPool.symbols
    for (i in existing.indices) {
        if (existing[i] == symbol) return fn to i
    }
    val pool = fn.constantPool
    val updated = DynamoConstantPool(
        ints = pool.ints,
        doubles = pool.doubles,
        strings = pool.strings,
        symbols = existing + symbol,
        byteBlobs = pool.byteBlobs,
        regexDescriptors = pool.regexDescriptors,
        formatTemplates = pool.formatTemplates,
        precompiledArtifacts = pool.precompiledArtifacts
    )
    return fn.copy(constantPool = updated) to existing.size
}

private fun internString(fn: DynamoFunctionDecl, value: String): Pair<DynamoFunctionDecl, Int> {
    val existing = fn.constantPool.strings
    for (i in existing.indices) {
        if (existing[i] == value) return fn to i
    }
    val pool = fn.constantPool
    val updated = DynamoConstantPool(
        ints = pool.ints,
        doubles = pool.doubles,
        strings = existing + value,
        symbols = pool.symbols,
        byteBlobs = pool.byteBlobs,
        regexDescriptors = pool.regexDescriptors,
        formatTemplates = pool.formatTemplates,
        precompiledArtifacts = pool.precompiledArtifacts
    )
    return fn.copy(constantPool = updated) to existing.size
}

private fun internInt(fn: DynamoFunctionDecl, value: Long): Pair<DynamoFunctionDecl, Int> {
    val existing = fn.constantPool.ints
    for (i in existing.indices) {
        if (existing[i] == value) return fn to i
    }
    val pool = fn.constantPool
    val updated = DynamoConstantPool(
        ints = existing + value,
        doubles = pool.doubles,
        strings = pool.strings,
        symbols = pool.symbols,
        byteBlobs = pool.byteBlobs,
        regexDescriptors = pool.regexDescriptors,
        formatTemplates = pool.formatTemplates,
        precompiledArtifacts = pool.precompiledArtifacts
    )
    return fn.copy(constantPool = updated) to existing.size
}

private fun internBytes(fn: DynamoFunctionDecl, bytes: ByteArray): Pair<DynamoFunctionDecl, Int> {
    val existing = fn.constantPool.byteBlobs
    for (i in existing.indices) {
        if (existing[i].contentEquals(bytes)) return fn to i
    }
    val pool = fn.constantPool
    val updated = DynamoConstantPool(
        ints = pool.ints,
        doubles = pool.doubles,
        strings = pool.strings,
        symbols = pool.symbols,
        byteBlobs = existing + bytes,
        regexDescriptors = pool.regexDescriptors,
        formatTemplates = pool.formatTemplates,
        precompiledArtifacts = pool.precompiledArtifacts
    )
    return fn.copy(constantPool = updated) to existing.size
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

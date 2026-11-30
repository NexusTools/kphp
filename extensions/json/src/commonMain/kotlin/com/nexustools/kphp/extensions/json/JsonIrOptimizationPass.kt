package com.nexustools.kphp.extensions.json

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
import com.nexustools.kphp.runtime.PhpValue

/**
 * Pluggable `jitdynamo` IR optimization pass for the `json` extension.
 *
 * - Folds constant `json_encode`, `json_decode` (scalar results), and `json_validate`
 *   calls directly at compile time (including constants discovered via IPSCCP / inlining).
 * - Hoists constant JSON flags/depth/associative option plans into `LOAD_PRECOMPILED_OBJECT`
 *   (`kphp.json.plan`) and rewrites dynamic calls to `__kphp_json_*_planned`.
 */
class JsonIrOptimizationPass : DynamoIrOptimizationPass {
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

        val knownPlans = HashMap<Int, JsonCodecPlan>()
        for (block in initialFn.blocks) {
            for (instr in block.instructions) {
                if (instr.opcode == DynamoOpcode.LOAD_PRECOMPILED_OBJECT && instr.dst >= 0) {
                    val artifact = initialFn.constantPool.precompiledArtifacts.getOrNull(instr.constIndex) ?: continue
                    if (artifact.kindTag == JsonExtension.ARTIFACT_KIND_PLAN) {
                        descriptorToPlan(artifact)?.let { knownPlans[instr.dst] = it }
                    }
                }
            }
        }

        val newBlocks = ArrayList<DynamoBasicBlock>(initialFn.blocks.size)
        for (block in initialFn.blocks) {
            val localConsts = HashMap<Int, Any?>()
            val outInstrs = ArrayList<DynamoInstruction>(block.instructions.size)

            for (instr in block.instructions) {
                trackLocalConstant(currentFn, instr, localConsts)
                if (instr.opcode == DynamoOpcode.MOVE && instr.dst >= 0) {
                    val copiedPlan = knownPlans[instr.srcA]
                    if (copiedPlan != null) knownPlans[instr.dst] = copiedPlan else knownPlans.remove(instr.dst)
                }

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
                    "json_encode" -> {
                        val flags = resolveConstInt(currentFn, context, localConsts, instr.argRegs.getOrNull(1), 0L)
                        val depth = resolveConstInt(currentFn, context, localConsts, instr.argRegs.getOrNull(2), 512L)
                        if (flags == null || depth == null) {
                            outInstrs.add(instr)
                            continue
                        }
                        val arg0Reg = instr.argRegs[0]
                        val folded = tryFoldJsonEncode(currentFn, context, localConsts, instr.dst, arg0Reg, flags.toInt(), depth.toInt(), instr.line)
                        if (folded != null) {
                            currentFn = folded.first
                            outInstrs.add(folded.second)
                            changed = true
                            continue
                        }
                        val planDesc = DynamoPrecompiledArtifactDescriptor(
                            kindTag = JsonExtension.ARTIFACT_KIND_PLAN,
                            key = "json_encode:${flags.toInt()}:${depth.toInt()}:null",
                            payload = mapOf(
                                "operation" to "json_encode",
                                "flags" to flags.toInt(),
                                "maxDepth" to depth.toInt()
                            )
                        )
                        val (mNext, _) = context.internPrecompiledArtifact(currentModule, planDesc)
                        currentModule = mNext
                        val planReg = regCount++
                        regTypes.add(DynamoType.Dynamic)
                        knownPlans[planReg] = JsonCodecPlan("json_encode", flags.toInt(), depth.toInt(), null)
                        val (f1, loadPlan) = context.buildLoadPrecompiledObject(currentFn, planReg, planDesc, instr.line)
                        val (f2, symIdx) = internSymbol(f1, "__kphp_json_encode_planned")
                        currentFn = f2
                        outInstrs.add(loadPlan)
                        outInstrs.add(
                            instr.copy(
                                symbolIndex = symIdx,
                                argRegs = intArrayOf(planReg, arg0Reg)
                            )
                        )
                        changed = true
                    }

                    "__kphp_json_encode_planned" -> {
                        val plan = instr.argRegs.getOrNull(0)?.let { knownPlans[it] }
                        val arg0Reg = instr.argRegs.getOrNull(1)
                        val folded = if (plan != null && plan.operation == "json_encode" && arg0Reg != null) {
                            tryFoldJsonEncode(currentFn, context, localConsts, instr.dst, arg0Reg, plan.flags, plan.maxDepth, instr.line)
                        } else null
                        if (folded != null) {
                            currentFn = folded.first
                            outInstrs.add(folded.second)
                            changed = true
                        } else {
                            outInstrs.add(instr)
                        }
                    }

                    "json_decode" -> {
                        val assoc = resolveConstOptionalBool(currentFn, context, localConsts, instr.argRegs.getOrNull(1))
                        val depth = resolveConstInt(currentFn, context, localConsts, instr.argRegs.getOrNull(2), 512L)
                        val flags = resolveConstInt(currentFn, context, localConsts, instr.argRegs.getOrNull(3), 0L)
                        if (assoc === INVALID_OPT || depth == null || flags == null) {
                            outInstrs.add(instr)
                            continue
                        }
                        val assocBool = assoc as Boolean?
                        val arg0Reg = instr.argRegs[0]
                        val folded = tryFoldJsonDecode(currentFn, context, localConsts, instr.dst, arg0Reg, assocBool, depth.toInt(), flags.toInt(), instr.line)
                        if (folded != null) {
                            currentFn = folded.first
                            outInstrs.add(folded.second)
                            changed = true
                            continue
                        }
                        val planDesc = DynamoPrecompiledArtifactDescriptor(
                            kindTag = JsonExtension.ARTIFACT_KIND_PLAN,
                            key = "json_decode:${flags.toInt()}:${depth.toInt()}:$assocBool",
                            payload = mapOf(
                                "operation" to "json_decode",
                                "flags" to flags.toInt(),
                                "maxDepth" to depth.toInt(),
                                "associative" to assocBool
                            )
                        )
                        val (mNext, _) = context.internPrecompiledArtifact(currentModule, planDesc)
                        currentModule = mNext
                        val planReg = regCount++
                        regTypes.add(DynamoType.Dynamic)
                        knownPlans[planReg] = JsonCodecPlan("json_decode", flags.toInt(), depth.toInt(), assocBool)
                        val (f1, loadPlan) = context.buildLoadPrecompiledObject(currentFn, planReg, planDesc, instr.line)
                        val (f2, symIdx) = internSymbol(f1, "__kphp_json_decode_planned")
                        currentFn = f2
                        outInstrs.add(loadPlan)
                        outInstrs.add(
                            instr.copy(
                                symbolIndex = symIdx,
                                argRegs = intArrayOf(planReg, arg0Reg)
                            )
                        )
                        changed = true
                    }

                    "__kphp_json_decode_planned" -> {
                        val plan = instr.argRegs.getOrNull(0)?.let { knownPlans[it] }
                        val arg0Reg = instr.argRegs.getOrNull(1)
                        val folded = if (plan != null && plan.operation == "json_decode" && arg0Reg != null) {
                            tryFoldJsonDecode(currentFn, context, localConsts, instr.dst, arg0Reg, plan.associative, plan.maxDepth, plan.flags, instr.line)
                        } else null
                        if (folded != null) {
                            currentFn = folded.first
                            outInstrs.add(folded.second)
                            changed = true
                        } else {
                            outInstrs.add(instr)
                        }
                    }

                    "json_validate" -> {
                        val depth = resolveConstInt(currentFn, context, localConsts, instr.argRegs.getOrNull(1), 512L)
                        val flags = resolveConstInt(currentFn, context, localConsts, instr.argRegs.getOrNull(2), 0L)
                        if (depth == null || flags == null) {
                            outInstrs.add(instr)
                            continue
                        }
                        val arg0Reg = instr.argRegs[0]
                        val folded = tryFoldJsonValidate(currentFn, context, localConsts, instr.dst, arg0Reg, depth.toInt(), flags.toInt(), instr.line)
                        if (folded != null) {
                            outInstrs.add(folded)
                            changed = true
                            continue
                        }
                        val planDesc = DynamoPrecompiledArtifactDescriptor(
                            kindTag = JsonExtension.ARTIFACT_KIND_PLAN,
                            key = "json_validate:${flags.toInt()}:${depth.toInt()}:true",
                            payload = mapOf(
                                "operation" to "json_validate",
                                "flags" to flags.toInt(),
                                "maxDepth" to depth.toInt()
                            )
                        )
                        val (mNext, _) = context.internPrecompiledArtifact(currentModule, planDesc)
                        currentModule = mNext
                        val planReg = regCount++
                        regTypes.add(DynamoType.Dynamic)
                        knownPlans[planReg] = JsonCodecPlan("json_validate", flags.toInt(), depth.toInt(), true)
                        val (f1, loadPlan) = context.buildLoadPrecompiledObject(currentFn, planReg, planDesc, instr.line)
                        val (f2, symIdx) = internSymbol(f1, "__kphp_json_validate_planned")
                        currentFn = f2
                        outInstrs.add(loadPlan)
                        outInstrs.add(
                            instr.copy(
                                symbolIndex = symIdx,
                                argRegs = intArrayOf(planReg, arg0Reg)
                            )
                        )
                        changed = true
                    }

                    "__kphp_json_validate_planned" -> {
                        val plan = instr.argRegs.getOrNull(0)?.let { knownPlans[it] }
                        val arg0Reg = instr.argRegs.getOrNull(1)
                        val folded = if (plan != null && plan.operation == "json_validate" && arg0Reg != null) {
                            tryFoldJsonValidate(currentFn, context, localConsts, instr.dst, arg0Reg, plan.maxDepth, plan.flags, instr.line)
                        } else null
                        if (folded != null) {
                            outInstrs.add(folded)
                            changed = true
                        } else {
                            outInstrs.add(instr)
                        }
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

    private fun descriptorToPlan(descriptor: DynamoPrecompiledArtifactDescriptor): JsonCodecPlan? {
        val payload = descriptor.payload as? Map<*, *> ?: return null
        val op = payload["operation"] as? String ?: return null
        val flags = (payload["flags"] as? Number)?.toInt() ?: 0
        val maxDepth = (payload["maxDepth"] as? Number)?.toInt() ?: 512
        val assoc = payload["associative"] as? Boolean
        return JsonCodecPlan(op, flags, maxDepth, assoc)
    }

    private fun tryFoldJsonEncode(
        fn: DynamoFunctionDecl,
        context: DynamoOptimizationPassContext,
        localConsts: MutableMap<Int, Any?>,
        dst: Int,
        arg0Reg: Int,
        flags: Int,
        depth: Int,
        line: Int
    ): Pair<DynamoFunctionDecl, DynamoInstruction>? {
        val constVal = resolveKnownScalar(fn, context, localConsts, arg0Reg)
        if (constVal === UNSET_CONST) return null
        val phpVal = toScalarPhpValue(constVal) ?: return null
        val encoded = JsonCodec.encodeConstantOrNull(phpVal, flags, depth) ?: return null
        val (fNext, strIdx) = internString(fn, encoded)
        localConsts[dst] = encoded
        return fNext to DynamoInstruction(
            opcode = DynamoOpcode.CONST_STR,
            dst = dst,
            constIndex = strIdx,
            line = line
        )
    }

    private fun tryFoldJsonDecode(
        fn: DynamoFunctionDecl,
        context: DynamoOptimizationPassContext,
        localConsts: MutableMap<Int, Any?>,
        dst: Int,
        arg0Reg: Int,
        assoc: Boolean?,
        depth: Int,
        flags: Int,
        line: Int
    ): Pair<DynamoFunctionDecl, DynamoInstruction>? {
        val jsonStr = resolveKnownScalar(fn, context, localConsts, arg0Reg) as? String ?: return null
        val decoded = JsonCodec.decodeConstantOrNull(jsonStr, assoc, depth, flags) ?: return null
        return emitScalarPhpConstant(fn, dst, decoded, line, localConsts)
    }

    private fun tryFoldJsonValidate(
        fn: DynamoFunctionDecl,
        context: DynamoOptimizationPassContext,
        localConsts: MutableMap<Int, Any?>,
        dst: Int,
        arg0Reg: Int,
        depth: Int,
        flags: Int,
        line: Int
    ): DynamoInstruction? {
        val jsonStr = resolveKnownScalar(fn, context, localConsts, arg0Reg) as? String ?: return null
        val valid = JsonCodec.validateConstantOrNull(jsonStr, depth, flags) ?: return null
        localConsts[dst] = valid
        return DynamoInstruction(
            opcode = DynamoOpcode.CONST_BOOL,
            dst = dst,
            immBool = valid,
            line = line
        )
    }

    private fun emitScalarPhpConstant(
        fn: DynamoFunctionDecl,
        dst: Int,
        value: PhpValue,
        line: Int,
        localConsts: MutableMap<Int, Any?>
    ): Pair<DynamoFunctionDecl, DynamoInstruction>? = when (value) {
        PhpValue.PhpNull -> {
            localConsts[dst] = null
            fn to DynamoInstruction(opcode = DynamoOpcode.CONST_NULL, dst = dst, line = line)
        }
        is PhpValue.PhpBool -> {
            localConsts[dst] = value.value
            fn to DynamoInstruction(opcode = DynamoOpcode.CONST_BOOL, dst = dst, immBool = value.value, line = line)
        }
        is PhpValue.PhpInt -> {
            localConsts[dst] = value.value
            val (f1, idx) = internInt(fn, value.value)
            f1 to DynamoInstruction(opcode = DynamoOpcode.CONST_I64, dst = dst, constIndex = idx, immLong = value.value, line = line)
        }
        is PhpValue.PhpFloat -> {
            localConsts[dst] = value.value
            val (f1, idx) = internDouble(fn, value.value)
            f1 to DynamoInstruction(opcode = DynamoOpcode.CONST_F64, dst = dst, constIndex = idx, immDouble = value.value, line = line)
        }
        is PhpValue.PhpString -> {
            val s = value.asUtf8String()
            localConsts[dst] = s
            val (f1, idx) = internString(fn, s)
            f1 to DynamoInstruction(opcode = DynamoOpcode.CONST_STR, dst = dst, constIndex = idx, line = line)
        }
        else -> null
    }

    private fun toScalarPhpValue(raw: Any?): PhpValue? = when (raw) {
        null -> PhpValue.PhpNull
        is Boolean -> PhpValue.PhpBool.of(raw)
        is Long -> PhpValue.PhpInt(raw)
        is Int -> PhpValue.PhpInt(raw.toLong())
        is Double -> PhpValue.PhpFloat(raw)
        is Float -> PhpValue.PhpFloat(raw.toDouble())
        is String -> PhpValue.PhpString.fromString(raw)
        else -> null
    }

    private fun trackLocalConstant(
        fn: DynamoFunctionDecl,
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
                if (localConsts.containsKey(instr.srcA)) localConsts[instr.dst] = localConsts[instr.srcA]
                else localConsts.remove(instr.dst)
            }
            else -> localConsts.remove(instr.dst)
        }
    }

    private fun resolveKnownScalar(
        fn: DynamoFunctionDecl,
        context: DynamoOptimizationPassContext,
        localConsts: Map<Int, Any?>,
        reg: Int
    ): Any? {
        if (reg < 0) return UNSET_CONST
        if (context.hasConstant(fn.id, reg)) return context.constantOf(fn.id, reg)
        if (localConsts.containsKey(reg)) return localConsts[reg]
        return UNSET_CONST
    }

    private fun resolveConstInt(
        fn: DynamoFunctionDecl,
        context: DynamoOptimizationPassContext,
        localConsts: Map<Int, Any?>,
        reg: Int?,
        defaultVal: Long
    ): Long? {
        if (reg == null || reg < 0) return defaultVal
        val v = resolveKnownScalar(fn, context, localConsts, reg)
        if (v === UNSET_CONST) return null
        return when (v) {
            is Long -> v
            is Int -> v.toLong()
            else -> null
        }
    }

    private fun resolveConstOptionalBool(
        fn: DynamoFunctionDecl,
        context: DynamoOptimizationPassContext,
        localConsts: Map<Int, Any?>,
        reg: Int?
    ): Any? {
        if (reg == null || reg < 0) return null
        val v = resolveKnownScalar(fn, context, localConsts, reg)
        if (v === UNSET_CONST) return INVALID_OPT
        return when (v) {
            null -> null
            is Boolean -> v
            is Long -> v != 0L
            is Int -> v != 0
            else -> INVALID_OPT
        }
    }

    companion object {
        const val PASS_ID: String = "kphp.json.ir"
        private val UNSET_CONST = Any()
        private val INVALID_OPT = Any()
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

private fun internDouble(fn: DynamoFunctionDecl, value: Double): Pair<DynamoFunctionDecl, Int> {
    val existing = fn.constantPool.doubles
    val bits = value.toRawBits()
    for (i in existing.indices) {
        if (existing[i].toRawBits() == bits) return fn to i
    }
    val pool = fn.constantPool
    val updated = DynamoConstantPool(
        ints = pool.ints,
        doubles = existing + value,
        strings = pool.strings,
        symbols = pool.symbols,
        byteBlobs = pool.byteBlobs,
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

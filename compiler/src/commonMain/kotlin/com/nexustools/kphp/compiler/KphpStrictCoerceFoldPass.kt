package com.nexustools.kphp.compiler

import com.nexustools.jitdynamo.ir.DynamoBasicBlock
import com.nexustools.jitdynamo.ir.DynamoClassDecl
import com.nexustools.jitdynamo.ir.DynamoEnumDecl
import com.nexustools.jitdynamo.ir.DynamoFunctionDecl
import com.nexustools.jitdynamo.ir.DynamoInstruction
import com.nexustools.jitdynamo.ir.DynamoModule
import com.nexustools.jitdynamo.ir.DynamoNamespaceDecl
import com.nexustools.jitdynamo.ir.DynamoOpcode
import com.nexustools.jitdynamo.ir.opt.DynamoIrOptimizationPass
import com.nexustools.jitdynamo.ir.opt.DynamoOptimizationPassContext
import com.nexustools.jitdynamo.ir.opt.DynamoOptimizationPhase

/**
 * Eliminates redundant [KphpIntrinsicOp.STRICT_COERCE] typed-parameter guard calls after
 * IPSCCP / function inlining when both the interned [KphpTypeSpecPool] descriptor and
 * the argument register are compile-time constants that already satisfy the target type.
 *
 * Rewriting such checks to `MOVE` exposes the constant argument directly to downstream
 * extension optimization passes such as `PcreIrOptimizationPass`, `JsonIrOptimizationPass`,
 * and `HashIrOptimizationPass` in the same [DynamoOptimizationPhase.POST_IPSCCP] phase.
 */
class KphpStrictCoerceFoldPass : DynamoIrOptimizationPass {
    override val id: String = "kphp.strict_coerce_fold"
    override val phase: DynamoOptimizationPhase = DynamoOptimizationPhase.POST_IPSCCP
    override val priority: Int = 10

    override fun optimize(module: DynamoModule, context: DynamoOptimizationPassContext): DynamoModule {
        var changed = false

        fun transformFn(fn: DynamoFunctionDecl): DynamoFunctionDecl {
            val updated = optimizeFunction(fn, context)
            if (updated !== fn) changed = true
            return updated
        }

        val newTop = module.topLevelInit?.let { rewriteFnRecursive(it, ::transformFn) }
        val newFns = module.functions.map { rewriteFnRecursive(it, ::transformFn) }
        val newClasses = module.classes.map { rewriteClassRecursive(it, ::transformFn) }
        val newEnums = module.enums.map { en ->
            if (en.methods.isEmpty() && en.staticMethods.isEmpty()) en else en.copy(
                methods = en.methods.map { m -> m.copy(function = rewriteFnRecursive(m.function, ::transformFn)) },
                staticMethods = en.staticMethods.map { m -> m.copy(function = rewriteFnRecursive(m.function, ::transformFn)) }
            )
        }
        val newNamespaces = module.namespaces.map { rewriteNamespaceRecursive(it, ::transformFn) }

        return if (!changed) {
            module
        } else {
            module.copy(
                topLevelInit = newTop,
                functions = newFns,
                classes = newClasses,
                enums = newEnums,
                namespaces = newNamespaces
            )
        }
    }

    private fun optimizeFunction(fn: DynamoFunctionDecl, context: DynamoOptimizationPassContext): DynamoFunctionDecl {
        if (fn.blocks.isEmpty()) return fn

        val defCount = HashMap<Int, Int>()
        val singleConsts = HashMap<Int, Any?>()
        val typeSpecByReg = HashMap<Int, String>()

        for (blk in fn.blocks) {
            for (instr in blk.instructions) {
                val dst = instr.dst
                if (dst < 0) continue
                defCount[dst] = (defCount[dst] ?: 0) + 1
                when (instr.opcode) {
                    DynamoOpcode.CONST_STR -> singleConsts[dst] = fn.constantPool.strings.getOrNull(instr.constIndex)
                    DynamoOpcode.CONST_I32, DynamoOpcode.CONST_I64 -> singleConsts[dst] = instr.immLong
                    DynamoOpcode.CONST_F64 -> singleConsts[dst] = instr.immDouble
                    DynamoOpcode.CONST_BOOL -> singleConsts[dst] = instr.immBool
                    DynamoOpcode.CONST_NULL -> singleConsts[dst] = NULL_SENTINEL
                    DynamoOpcode.LOAD_PRECOMPILED_OBJECT -> {
                        val desc = fn.constantPool.precompiledArtifacts.getOrNull(instr.constIndex)
                        if (desc != null && desc.kindTag == KphpTypeSpecPool.ARTIFACT_KIND) {
                            typeSpecByReg[dst] = desc.key
                        }
                    }
                    else -> Unit
                }
            }
        }
        val immutableConsts = HashMap<Int, Any?>()
        for ((reg, value) in singleConsts) {
            if ((defCount[reg] ?: 0) == 1) immutableConsts[reg] = value
        }

        var fnChanged = false
        val newBlocks = ArrayList<DynamoBasicBlock>(fn.blocks.size)
        for (blk in fn.blocks) {
            val blockConsts = HashMap<Int, Any?>(immutableConsts)
            val blockSpecs = HashMap<Int, String>(typeSpecByReg)
            val outInstrs = ArrayList<DynamoInstruction>(blk.instructions.size)
            var blkChanged = false

            for (instr in blk.instructions) {
                if (instr.dst >= 0) {
                    when (instr.opcode) {
                        DynamoOpcode.CONST_STR -> blockConsts[instr.dst] = fn.constantPool.strings.getOrNull(instr.constIndex)
                        DynamoOpcode.CONST_I32, DynamoOpcode.CONST_I64 -> blockConsts[instr.dst] = instr.immLong
                        DynamoOpcode.CONST_F64 -> blockConsts[instr.dst] = instr.immDouble
                        DynamoOpcode.CONST_BOOL -> blockConsts[instr.dst] = instr.immBool
                        DynamoOpcode.CONST_NULL -> blockConsts[instr.dst] = NULL_SENTINEL
                        DynamoOpcode.LOAD_PRECOMPILED_OBJECT -> {
                            val desc = fn.constantPool.precompiledArtifacts.getOrNull(instr.constIndex)
                            if (desc != null && desc.kindTag == KphpTypeSpecPool.ARTIFACT_KIND) {
                                blockSpecs[instr.dst] = desc.key
                            }
                            blockConsts.remove(instr.dst)
                        }
                        DynamoOpcode.MOVE -> {
                            if (blockConsts.containsKey(instr.srcA)) {
                                blockConsts[instr.dst] = blockConsts[instr.srcA]
                            } else if (context.hasConstant(fn.id, instr.srcA)) {
                                blockConsts[instr.dst] = context.constantOf(fn.id, instr.srcA) ?: NULL_SENTINEL
                            } else {
                                blockConsts.remove(instr.dst)
                            }
                            val forwardedSpec = blockSpecs[instr.srcA]
                            if (forwardedSpec != null) blockSpecs[instr.dst] = forwardedSpec else blockSpecs.remove(instr.dst)
                        }
                        else -> {
                            blockConsts.remove(instr.dst)
                            blockSpecs.remove(instr.dst)
                        }
                    }
                }

                if (instr.opcode == DynamoOpcode.CALL_DIRECT &&
                    instr.dst >= 0 &&
                    instr.argRegs.size == 4 &&
                    fn.constantPool.symbols.getOrNull(instr.symbolIndex) == KphpIntrinsicOp.CODE_SYMBOL
                ) {
                    val opCode = resolveConstInt(fn, context, blockConsts, instr.argRegs[0])
                    val typeSpec = blockSpecs[instr.argRegs[1]]
                    val valReg = instr.argRegs[3]
                    if (opCode == KphpIntrinsicOp.STRICT_COERCE.code && typeSpec != null) {
                        val hasKnownVal = blockConsts.containsKey(valReg) || context.hasConstant(fn.id, valReg)
                        if (hasKnownVal) {
                            val rawVal = if (blockConsts.containsKey(valReg)) {
                                blockConsts[valReg]
                            } else {
                                context.constantOf(fn.id, valReg) ?: NULL_SENTINEL
                            }
                            val unwrapped = if (rawVal === NULL_SENTINEL) null else rawVal
                            if (constantMatchesTypeSpec(unwrapped, typeSpec)) {
                                val move = DynamoInstruction(
                                    opcode = DynamoOpcode.MOVE,
                                    dst = instr.dst,
                                    srcA = valReg,
                                    line = instr.line
                                )
                                outInstrs.add(move)
                                blockConsts[instr.dst] = rawVal
                                blkChanged = true
                                fnChanged = true
                                continue
                            }
                        }
                    }
                }

                outInstrs.add(instr)
            }

            newBlocks.add(if (blkChanged) blk.copy(instructions = outInstrs) else blk)
        }

        return if (fnChanged) fn.copy(blocks = newBlocks) else fn
    }

    private fun resolveConstInt(
        fn: DynamoFunctionDecl,
        context: DynamoOptimizationPassContext,
        blockConsts: Map<Int, Any?>,
        reg: Int
    ): Int? {
        if (reg < 0) return null
        val v = when {
            blockConsts.containsKey(reg) -> blockConsts[reg]
            context.hasConstant(fn.id, reg) -> context.constantOf(fn.id, reg)
            else -> return null
        }
        return (v as? Number)?.toInt()
    }

    private fun constantMatchesTypeSpec(value: Any?, rawSpec: String): Boolean {
        val norm = rawSpec.trim().lowercase()
        if (norm == "mixed") return true
        if (value == null) return norm == "null" || norm.startsWith("?") || norm.split('|').any { it.trim() == "null" }
        val parts = if (norm.startsWith("?")) listOf(norm.substring(1)) else norm.split('|').map { it.trim() }
        return when (value) {
            is String -> parts.any { it == "string" }
            is Long, is Int -> parts.any { it == "int" || it == "float" }
            is Double, is Float -> parts.any { it == "float" }
            is Boolean -> parts.any { it == "bool" }
            else -> false
        }
    }

    private fun rewriteFnRecursive(
        fn: DynamoFunctionDecl,
        transform: (DynamoFunctionDecl) -> DynamoFunctionDecl
    ): DynamoFunctionDecl {
        val next = transform(fn)
        if (next.nestedFunctions.isEmpty()) return next
        var nestedChanged = false
        val newNested = next.nestedFunctions.map { child ->
            val updated = rewriteFnRecursive(child, transform)
            if (updated !== child) nestedChanged = true
            updated
        }
        return if (nestedChanged) next.copy(nestedFunctions = newNested) else next
    }

    private fun rewriteClassRecursive(
        cls: DynamoClassDecl,
        transform: (DynamoFunctionDecl) -> DynamoFunctionDecl
    ): DynamoClassDecl = cls.copy(
        constructors = cls.constructors.map { it.copy(function = rewriteFnRecursive(it.function, transform)) },
        methods = cls.methods.map { it.copy(function = rewriteFnRecursive(it.function, transform)) },
        staticMethods = cls.staticMethods.map { it.copy(function = rewriteFnRecursive(it.function, transform)) },
        nestedClasses = cls.nestedClasses.map { rewriteClassRecursive(it, transform) }
    )

    private fun rewriteNamespaceRecursive(
        ns: DynamoNamespaceDecl,
        transform: (DynamoFunctionDecl) -> DynamoFunctionDecl
    ): DynamoNamespaceDecl = ns.copy(
        functions = ns.functions.map { rewriteFnRecursive(it, transform) },
        classes = ns.classes.map { rewriteClassRecursive(it, transform) },
        enums = ns.enums.map { en ->
            en.copy(
                methods = en.methods.map { it.copy(function = rewriteFnRecursive(it.function, transform)) },
                staticMethods = en.staticMethods.map { it.copy(function = rewriteFnRecursive(it.function, transform)) }
            )
        },
        namespaces = ns.namespaces.map { rewriteNamespaceRecursive(it, transform) }
    )

    private companion object {
        private val NULL_SENTINEL = Any()
    }
}

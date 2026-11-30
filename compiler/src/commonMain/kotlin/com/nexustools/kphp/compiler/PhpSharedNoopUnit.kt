package com.nexustools.kphp.compiler

import com.nexustools.jitdynamo.ir.DynamoIrBuilder
import com.nexustools.jitdynamo.ir.DynamoModule
import com.nexustools.jitdynamo.ir.DynamoType
import com.nexustools.jitdynamo.spi.DynamoCompiledFunction
import com.nexustools.jitdynamo.spi.DynamoCompiledModule
import com.nexustools.jitdynamo.spi.DynamoExecutionTier
import com.nexustools.kphp.optimizer.PhpNoopReason
import com.nexustools.kphp.runtime.PhpContext
import com.nexustools.kphp.runtime.PhpValue

/**
 * Shared singleton compilation unit returned when [com.nexustools.kphp.optimizer.PhpStandaloneNoopAnalyzer]
 * proves a standalone PHP entrypoint produces zero output and zero observable side effects,
 * bypassing IR lowering and JIT compilation while preserving `isNoop = true` metadata.
 */
class PhpSharedNoopUnit private constructor(
    val reason: PhpNoopReason
) {
    val isNoop: Boolean = true

    fun execute(ctx: PhpContext): PhpValue = PhpValue.PhpNull

    companion object {
        val SHARED_IR_MODULE: DynamoModule by lazy {
            val initFn = DynamoIrBuilder(
                id = "__kphp_shared_noop_init",
                name = "__kphp_shared_noop_init",
                returnType = DynamoType.Dynamic
            ).apply {
                createBlock("entry")
                val rNull = allocReg(DynamoType.Dynamic)
                constNull(rNull)
                ret(rNull)
            }.build()
            DynamoModule(
                name = "PhpSharedNoop",
                packageName = "com.nexustools.kphp.generated",
                sourceFile = "<noop>",
                topLevelInit = initFn,
                metadata = mapOf("kphp.noop" to "true")
            )
        }

        val SHARED_COMPILED_MODULE: DynamoCompiledModule by lazy {
            object : DynamoCompiledModule {
                override val declaration: DynamoModule = SHARED_IR_MODULE
                override val tier: DynamoExecutionTier = DynamoExecutionTier.INTERPRETER
                override val functions: Map<String, DynamoCompiledFunction> = emptyMap()
                override fun getFunction(idOrName: String): DynamoCompiledFunction? = null
                override fun invokeFunction(idOrName: String, args: Array<Any?>, receiver: Any?): Any? = null
                override fun executeTopLevelInit(): Any? = PhpValue.PhpNull
            }
        }

        private val EMPTY_UNIT = PhpSharedNoopUnit(PhpNoopReason.EMPTY_FILE)
        private val DECL_UNIT = PhpSharedNoopUnit(PhpNoopReason.DECLARATIONS_ONLY)
        private val GUARD_UNIT = PhpSharedNoopUnit(PhpNoopReason.GUARD_EXIT)
        private val BRANCH_UNIT = PhpSharedNoopUnit(PhpNoopReason.CONSTANT_BRANCH_NOOP)

        fun forReason(reason: PhpNoopReason): PhpSharedNoopUnit = when (reason) {
            PhpNoopReason.EMPTY_FILE -> EMPTY_UNIT
            PhpNoopReason.DECLARATIONS_ONLY -> DECL_UNIT
            PhpNoopReason.GUARD_EXIT -> GUARD_UNIT
            PhpNoopReason.CONSTANT_BRANCH_NOOP -> BRANCH_UNIT
        }
    }
}

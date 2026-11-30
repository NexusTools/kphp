package com.nexustools.kphp.abi

import com.nexustools.jitdynamo.ir.DynamoFunctionEffects

/**
 * Native C ABI function effect bitmask flags mirroring `KPHP_FN_*` in `kphp_extension_abi.h`.
 */
object KphpAbiFunctionEffectFlags {
    const val NONE: Int = 0
    const val PURE: Int = 1 shl 0
    const val NO_THROW: Int = 1 shl 1
    const val IDEMPOTENT: Int = 1 shl 2
    const val READ_ONLY: Int = 1 shl 3
    const val NO_ALLOC: Int = 1 shl 4
    const val LEAF: Int = 1 shl 5

    fun toDynamoEffects(flags: Int): DynamoFunctionEffects {
        val isPure = (flags and PURE) != 0
        val isIdempotent = (flags and IDEMPOTENT) != 0
        val isReadOnly = isPure || isIdempotent || (flags and READ_ONLY) != 0
        val isNoThrow = (flags and NO_THROW) != 0
        val isNoAlloc = (flags and NO_ALLOC) != 0
        val isLeaf = (flags and LEAF) != 0
        return DynamoFunctionEffects(
            isPure = isPure,
            isReadOnly = isReadOnly,
            isNoThrow = isNoThrow,
            isNoAlloc = isNoAlloc,
            isLeaf = isLeaf,
            mayMutateGlobals = !isPure && !isReadOnly,
            mayEscapeArgs = !isPure
        )
    }

    fun fromDynamoEffects(effects: DynamoFunctionEffects): Int {
        var flags = NONE
        if (effects.isPure) flags = flags or PURE or IDEMPOTENT
        if (effects.isNoThrow) flags = flags or NO_THROW
        if (effects.isReadOnly) flags = flags or READ_ONLY
        if (effects.isNoAlloc) flags = flags or NO_ALLOC
        if (effects.isLeaf) flags = flags or LEAF
        return flags
    }
}

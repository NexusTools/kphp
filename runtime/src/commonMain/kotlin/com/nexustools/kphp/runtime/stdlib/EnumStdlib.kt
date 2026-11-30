package com.nexustools.kphp.runtime.stdlib

import com.nexustools.kphp.runtime.PhpEngine
import com.nexustools.kphp.runtime.PhpEnumMeta
import com.nexustools.kphp.runtime.PhpFunction
import com.nexustools.kphp.runtime.PhpIdentifiers
import com.nexustools.kphp.runtime.PhpValue

/**
 * PHP 8.1+ `UnitEnum` / `BackedEnum` stdlib helpers and `enum_exists()`.
 */
object EnumStdlib {
    val functions: List<PhpFunction> = listOf(
        PhpFunction("enum_exists") { ctx, args ->
            val name = (args.getOrNull(0)?.get() ?: PhpValue.PhpNull).toPhpString(ctx)
            val autoload = args.getOrNull(1)?.get()?.isTruthy() ?: true
            val norm = PhpIdentifiers.normalizeRegistryName(name)
            var exists = ctx.enums.containsKey(norm)
            if (!exists && autoload) {
                ctx.engine.resolveClassCanonical(norm, ctx, name)
                exists = ctx.enums.containsKey(norm)
            }
            PhpValue.PhpBool.of(exists)
        }
    )

    fun register(engine: PhpEngine) {
        engine.registerFunctions(functions)
    }

    fun from(enumMeta: PhpEnumMeta, value: PhpValue): PhpValue.PhpEnumCase =
        enumMeta.from(value)

    fun tryFrom(enumMeta: PhpEnumMeta, value: PhpValue): PhpValue.PhpEnumCase? =
        enumMeta.tryFrom(value)

    fun cases(enumMeta: PhpEnumMeta): PhpValue.PhpArray =
        enumMeta.casesArray()
}

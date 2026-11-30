package com.nexustools.kphp.compiler

import com.nexustools.jitdynamo.ir.DynamoPrecompiledArtifactDescriptor
import com.nexustools.kphp.runtime.PhpContext
import com.nexustools.kphp.runtime.PhpTypeError
import com.nexustools.kphp.runtime.PhpValue

/**
 * Module-level precompiled pool and runtime matcher for [KphpParsedTypeSpec]s, eliminating
 * per-call `.split('|').trim().lowercase()` allocations on typed PHP functions and properties.
 */
class KphpTypeSpecPool {
    private val byRaw = LinkedHashMap<String, KphpParsedTypeSpec>()

    val size: Int
        get() = byRaw.size

    fun intern(rawSpec: String): KphpParsedTypeSpec {
        val clean = rawSpec.trim()
        return byRaw.getOrPut(clean) { KphpParsedTypeSpec.parse(clean) }
    }

    fun toArtifactDescriptor(rawSpec: String): DynamoPrecompiledArtifactDescriptor {
        val parsed = intern(rawSpec)
        return DynamoPrecompiledArtifactDescriptor(
            kindTag = ARTIFACT_KIND,
            key = parsed.rawSpec,
            payload = mapOf("rawSpec" to parsed.rawSpec)
        )
    }

    fun coerce(
        spec: KphpParsedTypeSpec,
        value: PhpValue,
        paramName: String,
        context: PhpContext,
        strictTypes: Boolean
    ): PhpValue {
        if (spec.isMixed) return value
        if (spec.allowsNull && value is PhpValue.PhpNull) return PhpValue.PhpNull
        for (conjunction in spec.alternatives) {
            if (matchesConjunction(value, conjunction, context)) return value
        }
        if (!strictTypes) {
            for (conjunction in spec.alternatives) {
                if (conjunction.size == 1) {
                    val coerced = tryWeakCoerceAtom(value, conjunction[0], context)
                    if (coerced != null) return coerced
                }
            }
        }
        throw PhpTypeError(
            "Argument #$paramName must be of type ${spec.rawSpec}, ${context.getDebugType(value)} given"
        )
    }

    private fun matchesConjunction(
        value: PhpValue,
        atoms: List<KphpParsedTypeSpec.TypeAtom>,
        context: PhpContext
    ): Boolean {
        for (atom in atoms) {
            if (!matchesAtom(value, atom, context)) return false
        }
        return true
    }

    private fun matchesAtom(
        value: PhpValue,
        atom: KphpParsedTypeSpec.TypeAtom,
        context: PhpContext
    ): Boolean = when (atom.kind) {
        KphpParsedTypeSpec.AtomKind.MIXED -> true
        KphpParsedTypeSpec.AtomKind.NULL -> value is PhpValue.PhpNull
        KphpParsedTypeSpec.AtomKind.INT -> value is PhpValue.PhpInt
        KphpParsedTypeSpec.AtomKind.FLOAT -> value is PhpValue.PhpFloat || value is PhpValue.PhpInt
        KphpParsedTypeSpec.AtomKind.BOOL -> when (atom.rawClassName) {
            "true" -> value is PhpValue.PhpBool && value.value
            "false" -> value is PhpValue.PhpBool && !value.value
            else -> value is PhpValue.PhpBool
        }
        KphpParsedTypeSpec.AtomKind.STRING -> value is PhpValue.PhpString
        KphpParsedTypeSpec.AtomKind.ARRAY -> value is PhpValue.PhpArray
        KphpParsedTypeSpec.AtomKind.OBJECT -> value is PhpValue.PhpObject || value is PhpValue.PhpClosure ||
            value is PhpValue.PhpGenerator || value is PhpValue.PhpFiber || value is PhpValue.PhpEnumCase
        KphpParsedTypeSpec.AtomKind.CALLABLE -> context.isCallable(value)
        KphpParsedTypeSpec.AtomKind.ITERABLE -> value is PhpValue.PhpArray || value is PhpValue.PhpGenerator ||
            (value is PhpValue.PhpObject && value.classMeta.implementsInterface("Traversable"))
        KphpParsedTypeSpec.AtomKind.VOID,
        KphpParsedTypeSpec.AtomKind.NEVER -> false
        KphpParsedTypeSpec.AtomKind.CLASS_OR_INTERFACE -> {
            val resolved = when (atom.normalizedKey) {
                "self" -> context.currentClass?.name ?: atom.rawClassName
                "static" -> context.currentScope()?.calledClass?.name ?: context.currentClass?.name ?: atom.rawClassName
                "parent" -> context.currentClass?.parentClass?.name ?: atom.rawClassName
                else -> atom.rawClassName
            }
            context.isInstanceOf(value, resolved)
        }
    }

    private fun tryWeakCoerceAtom(
        value: PhpValue,
        atom: KphpParsedTypeSpec.TypeAtom,
        context: PhpContext
    ): PhpValue? = when (atom.kind) {
        KphpParsedTypeSpec.AtomKind.INT -> when (value) {
            is PhpValue.PhpInt -> value
            is PhpValue.PhpFloat -> PhpValue.PhpInt(value.value.toLong())
            is PhpValue.PhpBool -> PhpValue.PhpInt(if (value.value) 1L else 0L)
            is PhpValue.PhpString -> if (value.isNumericStrict()) PhpValue.PhpInt(value.parseLeadingLong()) else null
            else -> null
        }
        KphpParsedTypeSpec.AtomKind.FLOAT -> when (value) {
            is PhpValue.PhpFloat -> value
            is PhpValue.PhpInt -> PhpValue.PhpFloat(value.value.toDouble())
            is PhpValue.PhpBool -> PhpValue.PhpFloat(if (value.value) 1.0 else 0.0)
            is PhpValue.PhpString -> value.parseStrictNumericDouble()?.let { PhpValue.PhpFloat(it) }
            else -> null
        }
        KphpParsedTypeSpec.AtomKind.BOOL -> when (value) {
            is PhpValue.PhpBool, is PhpValue.PhpInt, is PhpValue.PhpFloat, is PhpValue.PhpString ->
                when (atom.rawClassName) {
                    "true" -> if (value.isTruthy()) PhpValue.PhpBool.TRUE else null
                    "false" -> if (!value.isTruthy()) PhpValue.PhpBool.FALSE else null
                    else -> PhpValue.PhpBool.of(value.isTruthy())
                }
            else -> null
        }
        KphpParsedTypeSpec.AtomKind.STRING -> when (value) {
            is PhpValue.PhpString -> value
            is PhpValue.PhpInt, is PhpValue.PhpFloat, is PhpValue.PhpBool ->
                PhpValue.PhpString.fromString(value.toPhpString(context))
            is PhpValue.PhpObject -> if (value.classMeta.hasMagicToString) {
                PhpValue.PhpString.fromString(value.toPhpString(context))
            } else {
                null
            }
            else -> null
        }
        else -> null
    }

    companion object {
        const val ARTIFACT_KIND: String = "kphp_type_spec"
    }
}

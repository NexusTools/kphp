package com.nexustools.kphp.compiler

import com.nexustools.jitdynamo.ir.DynamoPrecompiledArtifactDescriptor
import com.nexustools.kphp.runtime.PhpValue

/**
 * Prebuilt O(1) lookup structure materialized once per module via `LOAD_PRECOMPILED_OBJECT` for
 * `in_array($needle, <constArray>, true)` and `array_key_exists($key, <constArray>)`.
 */
class KphpPrecompiledHashSet private constructor(
    val isKeySet: Boolean,
    private val intKeys: Set<Long>,
    private val strKeys: Set<String>,
    private val strictValues: Set<Any?>
) {
    fun containsStrictValue(needle: PhpValue): Boolean = when (needle) {
        PhpValue.PhpNull -> strictValues.contains(null)
        is PhpValue.PhpBool -> strictValues.contains(needle.value)
        is PhpValue.PhpInt -> strictValues.contains(needle.value)
        is PhpValue.PhpFloat -> strictValues.contains(needle.value)
        is PhpValue.PhpString -> strictValues.contains(needle.asUtf8String())
        else -> strictValues.contains(needle)
    }

    fun containsArrayKey(key: PhpValue): Boolean {
        val norm = PhpValue.PhpArray.normalizeKey(key) ?: return false
        return when (norm) {
            is PhpValue.PhpArray.IntKey -> intKeys.contains(norm.value)
            is PhpValue.PhpArray.StrKey -> strKeys.contains(norm.value)
        }
    }

    companion object {
        const val KIND_STRICT_VALUE_SET: String = "kphp_const_value_set"
        const val KIND_ARRAY_KEY_SET: String = "kphp_const_key_set"

        fun descriptorForStrictValues(key: String, elements: List<Any?>): DynamoPrecompiledArtifactDescriptor =
            DynamoPrecompiledArtifactDescriptor(
                kindTag = KIND_STRICT_VALUE_SET,
                key = key,
                payload = mapOf("values" to elements)
            )

        fun descriptorForArrayKeys(
            key: String,
            intKeys: List<Long>,
            strKeys: List<String>
        ): DynamoPrecompiledArtifactDescriptor = DynamoPrecompiledArtifactDescriptor(
            kindTag = KIND_ARRAY_KEY_SET,
            key = key,
            payload = mapOf("intKeys" to intKeys, "strKeys" to strKeys)
        )

        fun materialize(descriptor: DynamoPrecompiledArtifactDescriptor): KphpPrecompiledHashSet =
            when (descriptor.kindTag) {
                KIND_ARRAY_KEY_SET -> {
                    @Suppress("UNCHECKED_CAST")
                    val ints = (descriptor.payload["intKeys"] as? List<Long>).orEmpty().toHashSet()
                    @Suppress("UNCHECKED_CAST")
                    val strs = (descriptor.payload["strKeys"] as? List<String>).orEmpty().toHashSet()
                    KphpPrecompiledHashSet(
                        isKeySet = true,
                        intKeys = ints,
                        strKeys = strs,
                        strictValues = emptySet()
                    )
                }
                else -> {
                    @Suppress("UNCHECKED_CAST")
                    val rawVals = (descriptor.payload["values"] as? List<Any?>).orEmpty().toHashSet()
                    KphpPrecompiledHashSet(
                        isKeySet = false,
                        intKeys = emptySet(),
                        strKeys = emptySet(),
                        strictValues = rawVals
                    )
                }
            }
    }
}

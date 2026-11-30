package com.nexustools.kphp.compiler

import com.nexustools.jitdynamo.ir.DynamoPrecompiledArtifactDescriptor
import com.nexustools.kphp.runtime.PhpValue

/**
 * Canonical artifact `kindTag` constants and builders for precompiled strings, COW template
 * arrays, pre-parsed type specs, hash sets, and structured metadata descriptors loaded via
 * `LOAD_PRECOMPILED_OBJECT`.
 */
object KphpArtifactKinds {
    const val PRECOMPILED_STRING: String = "kphp_precompiled_string"
    const val CONST_ARRAY_TEMPLATE: String = "kphp_const_array_template"
    const val TYPE_SPEC: String = KphpTypeSpecPool.ARTIFACT_KIND
    const val STRICT_VALUE_SET: String = KphpPrecompiledHashSet.KIND_STRICT_VALUE_SET
    const val ARRAY_KEY_SET: String = KphpPrecompiledHashSet.KIND_ARRAY_KEY_SET

    fun precompiledStringDescriptor(value: String): DynamoPrecompiledArtifactDescriptor =
        DynamoPrecompiledArtifactDescriptor(
            kindTag = PRECOMPILED_STRING,
            key = value,
            payload = mapOf("text" to value),
            binaryPayload = value.encodeToByteArray()
        )

    /**
     * Entry pair `(intKeyOrNull, strKeyOrNull, rawValue)` where nested arrays are represented
     * recursively as [ConstArrayEntryList].
     */
    data class ConstArrayEntry(
        val intKey: Long? = null,
        val strKey: String? = null,
        val value: Any?
    )

    data class ConstArrayPayload(
        val entries: List<ConstArrayEntry>
    )

    fun constArrayTemplateDescriptor(
        key: String,
        entries: List<ConstArrayEntry>
    ): DynamoPrecompiledArtifactDescriptor = DynamoPrecompiledArtifactDescriptor(
        kindTag = CONST_ARRAY_TEMPLATE,
        key = key,
        payload = mapOf("entries" to ConstArrayPayload(entries))
    )

    fun buildTemplatePhpArray(payload: ConstArrayPayload): PhpValue.PhpArray {
        val arr = PhpValue.PhpArray(payload.entries.size)
        for (entry in payload.entries) {
            val valPhp = materializeConstElement(entry.value)
            when {
                entry.intKey != null -> arr[entry.intKey] = valPhp
                entry.strKey != null -> arr[entry.strKey] = valPhp
                else -> arr.append(valPhp)
            }
        }
        arr.asTemplate()
        return arr
    }

    private fun materializeConstElement(raw: Any?): PhpValue = when (raw) {
        null -> PhpValue.PhpNull
        is Boolean -> PhpValue.PhpBool.of(raw)
        is Long -> PhpValue.PhpInt(raw)
        is Int -> PhpValue.PhpInt(raw.toLong())
        is Double -> PhpValue.PhpFloat(raw)
        is String -> PhpValue.PhpString.fromPreencodedBytes(raw.encodeToByteArray(), utf8String = raw, precomputeMetadata = true)
        is ConstArrayPayload -> buildTemplatePhpArray(raw)
        is PhpValue -> raw
        else -> PhpValue.fromAny(raw)
    }
}

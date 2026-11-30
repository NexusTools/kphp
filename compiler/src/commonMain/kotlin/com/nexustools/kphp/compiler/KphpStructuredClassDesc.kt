package com.nexustools.kphp.compiler

import com.nexustools.jitdynamo.ir.DynamoPrecompiledArtifactDescriptor
import com.nexustools.kphp.runtime.PhpParameterMeta
import com.nexustools.kphp.runtime.PhpValue
import com.nexustools.kphp.runtime.PhpVisibility

/**
 * Structured compile-time metadata descriptor for declared PHP functions, interfaces, traits,
 * classes, and enums materialized via `LOAD_PRECOMPILED_OBJECT`, replacing slow nested [PhpValue.PhpArray]
 * construction and CSV `.split(',')` parsing during module initialization.
 */
sealed class KphpStructuredClassDesc {
    abstract val artifactKind: String
    abstract val canonicalKey: String

    data class ParamDesc(
        val name: String,
        val position: Int,
        val byRef: Boolean = false,
        val isVariadic: Boolean = false,
        val hasDefault: Boolean = false,
        val defaultLiteral: Any? = null,
        val typeSpec: KphpParsedTypeSpec? = null,
        val defaultInitFnId: String? = null
    ) {
        fun toPhpParameterMeta(defaultVal: PhpValue): PhpParameterMeta = PhpParameterMeta(
            name = name,
            position = position,
            isOptional = hasDefault || isVariadic,
            hasDefault = hasDefault,
            defaultValue = defaultVal,
            type = typeSpec?.rawSpec,
            allowsNull = typeSpec == null || typeSpec.isMixed || typeSpec.allowsNull,
            byRef = byRef,
            isVariadic = isVariadic
        )
    }

    data class PropertyDesc(
        val name: String,
        val visibility: PhpVisibility,
        val isStatic: Boolean = false,
        val isReadOnly: Boolean = false,
        val defaultLiteral: Any? = null,
        val getHookFnId: String? = null,
        val setHookFnId: String? = null,
        val defaultInitFnId: String? = null
    )

    data class MethodDesc(
        val name: String,
        val canonicalLowerName: String,
        val compiledFnId: String,
        val visibility: PhpVisibility,
        val isStatic: Boolean = false,
        val isAbstract: Boolean = false,
        val isFinal: Boolean = false,
        val params: List<ParamDesc> = emptyList(),
        val declFile: String = "",
        val declLine: Int = 0
    )

    data class ConstDesc(
        val name: String,
        val literalValue: Any?,
        val visibility: PhpVisibility = PhpVisibility.PUBLIC,
        val isFinal: Boolean = false,
        val defaultInitFnId: String? = null
    )

    data class AttributeDesc(
        val name: String,
        val rawArgs: List<Any?> = emptyList()
    )

    sealed class TraitAdaptDesc {
        data class InsteadOf(
            val traitName: String?,
            val methodName: String,
            val excludedTraits: List<String>
        ) : TraitAdaptDesc()

        data class Alias(
            val traitName: String?,
            val methodName: String,
            val alias: String?,
            val newVisibility: PhpVisibility?
        ) : TraitAdaptDesc()
    }

    data class EnumCaseDesc(
        val name: String,
        val backingLiteral: Any? = null
    )

    data class FunctionMetaDesc(
        val phpName: String,
        val registryName: String,
        val compiledFnId: String,
        val params: List<ParamDesc>,
        val declFile: String = "",
        val declLine: Int = 0
    ) : KphpStructuredClassDesc() {
        override val artifactKind: String = KIND_FUNCTION
        override val canonicalKey: String = "$registryName@$compiledFnId"
    }

    data class InterfaceMetaDesc(
        val name: String,
        val parentInterfaces: List<String>,
        val constants: List<ConstDesc>
    ) : KphpStructuredClassDesc() {
        override val artifactKind: String = KIND_INTERFACE
        override val canonicalKey: String = name.lowercase()
    }

    data class TraitMetaDesc(
        val name: String,
        val usedTraits: List<String>,
        val properties: List<PropertyDesc>,
        val methods: List<MethodDesc>,
        val constants: List<ConstDesc>,
        val adaptations: List<TraitAdaptDesc>
    ) : KphpStructuredClassDesc() {
        override val artifactKind: String = KIND_TRAIT
        override val canonicalKey: String = name.lowercase()
    }

    data class ClassMetaDesc(
        val name: String,
        val parentName: String?,
        val interfaces: List<String>,
        val traits: List<String>,
        val isAbstract: Boolean,
        val isFinal: Boolean,
        val isReadOnly: Boolean,
        val properties: List<PropertyDesc>,
        val methods: List<MethodDesc>,
        val constants: List<ConstDesc>,
        val adaptations: List<TraitAdaptDesc>,
        val attributes: List<AttributeDesc>
    ) : KphpStructuredClassDesc() {
        override val artifactKind: String = KIND_CLASS
        override val canonicalKey: String = name.lowercase()
    }

    data class EnumMetaDesc(
        val name: String,
        val backingType: String?,
        val interfaces: List<String>,
        val traits: List<String>,
        val cases: List<EnumCaseDesc>,
        val methods: List<MethodDesc>,
        val constants: List<ConstDesc>,
        val adaptations: List<TraitAdaptDesc>,
        val attributes: List<AttributeDesc>
    ) : KphpStructuredClassDesc() {
        override val artifactKind: String = KIND_ENUM
        override val canonicalKey: String = name.lowercase()
    }

    fun toArtifactDescriptor(): DynamoPrecompiledArtifactDescriptor =
        DynamoPrecompiledArtifactDescriptor(
            kindTag = artifactKind,
            key = canonicalKey,
            payload = mapOf(PAYLOAD_KEY to this)
        )

    companion object {
        const val PAYLOAD_KEY: String = "desc"
        const val KIND_FUNCTION: String = "kphp_meta_fn"
        const val KIND_INTERFACE: String = "kphp_meta_iface"
        const val KIND_TRAIT: String = "kphp_meta_trait"
        const val KIND_CLASS: String = "kphp_meta_class"
        const val KIND_ENUM: String = "kphp_meta_enum"
    }
}

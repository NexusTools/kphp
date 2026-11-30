package com.nexustools.kphp.runtime

/**
 * Runtime metadata for a PHP class, interface, trait, or enum constant.
 */
data class PhpConstantMeta(
    val name: String,
    val value: PhpValue,
    val visibility: PhpVisibility = PhpVisibility.PUBLIC,
    val isFinal: Boolean = false,
    val type: String? = null,
    val declaringClassName: String = "",
    val attributes: List<PhpAttributeMeta> = emptyList()
) {
    val canonicalName: String = PhpIdentifiers.normalizeConstantName(name)
    val originalName: String = PhpIdentifiers.normalizeQualifiedName(name)
    val originalClassName: String = PhpIdentifiers.normalizeQualifiedName(declaringClassName)
    val originalNamespace: String = PhpIdentifiers.namespaceName(
        if (originalClassName.isNotEmpty()) originalClassName else originalName
    )
    val reflectionMetadata: PhpReflectionMetadata by lazy(LazyThreadSafetyMode.NONE) {
        PhpReflectionMetadata(
            originalName = originalName,
            originalClassName = originalClassName,
            originalNamespace = originalNamespace,
            canonicalName = canonicalName
        )
    }
}

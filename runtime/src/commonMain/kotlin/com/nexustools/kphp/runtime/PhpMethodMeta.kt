package com.nexustools.kphp.runtime

/**
 * Runtime metadata and executable invoker for a PHP class, interface, trait, or enum method.
 */
data class PhpMethodMeta(
    val name: String,
    val visibility: PhpVisibility = PhpVisibility.PUBLIC,
    val isStatic: Boolean = false,
    val isAbstract: Boolean = false,
    val isFinal: Boolean = false,
    val returnType: String? = null,
    val returnAllowsNull: Boolean = true,
    val returnsByRef: Boolean = false,
    val parameters: List<PhpParameterMeta> = emptyList(),
    val declaringClassName: String = "",
    val attributes: List<PhpAttributeMeta> = emptyList(),
    val invoker: ((PhpContext, PhpValue.PhpObject?, List<PhpReference>) -> PhpValue)? = null
) {
    val originalName: String = name
    val originalClassName: String = PhpIdentifiers.normalizeQualifiedName(declaringClassName)
    val originalNamespace: String = PhpIdentifiers.namespaceName(originalClassName)
    val canonicalName: String = PhpIdentifiers.toLowercaseAsciiIfNeeded(name)

    val reflectionMetadata: PhpReflectionMetadata by lazy(LazyThreadSafetyMode.NONE) {
        PhpReflectionMetadata(
            originalName = originalName,
            originalClassName = originalClassName,
            originalNamespace = originalNamespace,
            canonicalName = canonicalName
        )
    }

    val frameMetadata: PhpFrameMetadata = PhpFrameMetadata(
        canonicalId = if (originalClassName.isEmpty()) {
            canonicalName
        } else {
            "${PhpIdentifiers.normalizeRegistryName(originalClassName)}::$canonicalName"
        },
        originalClassName = PhpIdentifiers.shortName(originalClassName),
        originalFunctionName = originalName,
        originalNamespace = originalNamespace,
        callKind = if (isStatic) "::" else "->"
    )

    val numberOfParameters: Int
        get() = parameters.size

    val numberOfRequiredParameters: Int
        get() = parameters.count { !it.isOptional && !it.hasDefault && !it.isVariadic }
}

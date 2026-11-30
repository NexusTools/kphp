package com.nexustools.kphp.runtime

/**
 * Runtime metadata for a PHP `trait` declaration supporting nested traits, methods, properties, and constants.
 */
class PhpTraitMeta(
    val name: String,
    val usedTraits: List<PhpTraitMeta> = emptyList(),
    val adaptations: List<PhpTraitAdaptation> = emptyList(),
    val constants: Map<String, PhpConstantMeta> = emptyMap(),
    val properties: Map<String, PhpPropertyMeta> = emptyMap(),
    methods: Map<String, PhpMethodMeta> = emptyMap(),
    val attributes: List<PhpAttributeMeta> = emptyList()
) {
    val registryName: String = PhpIdentifiers.normalizeRegistryName(name)
    val originalName: String = PhpIdentifiers.normalizeQualifiedName(name)
    val originalClassName: String = PhpIdentifiers.shortName(originalName)
    val originalNamespace: String = PhpIdentifiers.namespaceName(originalName)

    val reflectionMetadata: PhpReflectionMetadata by lazy(LazyThreadSafetyMode.NONE) {
        PhpReflectionMetadata(
            originalName = originalName,
            originalClassName = originalClassName,
            originalNamespace = originalNamespace,
            canonicalName = registryName
        )
    }

    val ownMethods: Map<String, PhpMethodMeta> = LinkedHashMap<String, PhpMethodMeta>(methods.size).apply {
        for ((k, v) in methods) {
            put(PhpIdentifiers.toLowercaseAsciiIfNeeded(k), v)
        }
    }

    internal var cachedFlattened: PhpTraitComposer.ComposedMembers? = null
}

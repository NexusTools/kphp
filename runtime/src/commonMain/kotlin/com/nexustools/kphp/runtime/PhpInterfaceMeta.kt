package com.nexustools.kphp.runtime

/**
 * Runtime metadata for a PHP interface including inherited interfaces, constants, and method signatures.
 */
class PhpInterfaceMeta(
    val name: String,
    val parentInterfaces: List<PhpInterfaceMeta> = emptyList(),
    constants: Map<String, PhpConstantMeta> = emptyMap(),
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

    val ancestorCanonicalSet: Set<String> = HashSet<String>(4 + parentInterfaces.size * 2).apply {
        add(registryName)
        for (parent in parentInterfaces) {
            addAll(parent.ancestorCanonicalSet)
        }
    }

    val constants: MutableMap<String, PhpConstantMeta> = LinkedHashMap()
    val methods: MutableMap<String, PhpMethodMeta> = LinkedHashMap()

    init {
        for (parent in parentInterfaces) {
            this.constants.putAll(parent.constants)
            this.methods.putAll(parent.methods)
        }
        this.constants.putAll(constants)
        for ((k, v) in methods) {
            this.methods[PhpIdentifiers.toLowercaseAsciiIfNeeded(k)] = v
        }
    }

    fun isSubinterfaceOfCanonical(canonicalName: String): Boolean =
        ancestorCanonicalSet.contains(canonicalName)

    fun isSubinterfaceOf(interfaceName: String): Boolean =
        ancestorCanonicalSet.contains(PhpIdentifiers.normalizeRegistryName(interfaceName))

    fun getConstant(name: String): PhpConstantMeta? = constants[name]

    fun hasMethodCanonical(canonicalName: String): Boolean = methods.containsKey(canonicalName)

    fun getMethodCanonical(canonicalName: String): PhpMethodMeta? = methods[canonicalName]

    fun hasMethod(name: String): Boolean = methods.containsKey(PhpIdentifiers.toLowercaseAsciiIfNeeded(name))

    fun getMethod(name: String): PhpMethodMeta? = methods[PhpIdentifiers.toLowercaseAsciiIfNeeded(name)]
}

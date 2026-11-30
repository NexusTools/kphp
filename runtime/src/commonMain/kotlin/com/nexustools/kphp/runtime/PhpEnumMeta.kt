package com.nexustools.kphp.runtime

/**
 * Runtime metadata for a PHP 8.1+ `UnitEnum` or `BackedEnum` declaration.
 */
class PhpEnumMeta(
    val name: String,
    val backingType: String? = null,
    val interfaces: List<PhpInterfaceMeta> = emptyList(),
    val traits: List<PhpTraitMeta> = emptyList(),
    val traitAdaptations: List<PhpTraitAdaptation> = emptyList(),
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

    val isBacked: Boolean get() = backingType != null

    val interfaceCanonicalSet: Set<String> = HashSet<String>(4 + interfaces.size * 2).apply {
        add(PhpProtocolNames.UNIT_ENUM)
        if (backingType != null) {
            add(PhpProtocolNames.BACKED_ENUM)
        }
        for (iface in interfaces) {
            addAll(iface.ancestorCanonicalSet)
        }
    }

    val cases: LinkedHashMap<String, PhpValue.PhpEnumCase> = LinkedHashMap()
    val constants: LinkedHashMap<String, PhpConstantMeta> = LinkedHashMap()
    val methods: LinkedHashMap<String, PhpMethodMeta> = LinkedHashMap()

    private var cachedClassMeta: PhpClassMeta? = null

    init {
        val normalizedOwnMethods = LinkedHashMap<String, PhpMethodMeta>(methods.size)
        for ((k, v) in methods) {
            normalizedOwnMethods[PhpIdentifiers.toLowercaseAsciiIfNeeded(k)] = v
        }
        val composed = PhpTraitComposer.compose(
            hostName = name,
            traits = traits,
            adaptations = traitAdaptations,
            ownMethods = normalizedOwnMethods,
            ownProperties = emptyMap(),
            ownConstants = constants
        )
        this.constants.putAll(composed.constants)
        this.methods.putAll(composed.methods)
    }

    fun addCase(caseName: String, backingValue: PhpValue? = null): PhpValue.PhpEnumCase {
        if (isBacked && backingValue == null) {
            throw PhpFatalError("Enum case $name::$caseName must specify a backing value")
        }
        if (!isBacked && backingValue != null) {
            throw PhpFatalError("Non-backed enum case $name::$caseName cannot have a backing value")
        }
        val enumCase = PhpValue.PhpEnumCase(this, caseName, backingValue)
        cases[caseName] = enumCase
        constants[caseName] = PhpConstantMeta(caseName, enumCase, PhpVisibility.PUBLIC, declaringClassName = name)
        cachedClassMeta = null
        return enumCase
    }

    fun casesList(): List<PhpValue.PhpEnumCase> = cases.values.toList()

    fun casesArray(): PhpValue.PhpArray {
        val arr = PhpValue.PhpArray(cases.size)
        for (c in cases.values) {
            arr.append(c)
        }
        return arr
    }

    fun getCase(caseName: String): PhpValue.PhpEnumCase? = cases[caseName]

    fun getMethodCanonical(canonicalName: String): PhpMethodMeta? = methods[canonicalName]

    fun getMethod(methodName: String): PhpMethodMeta? =
        methods[PhpIdentifiers.toLowercaseAsciiIfNeeded(methodName)]

    fun asClassMeta(): PhpClassMeta {
        cachedClassMeta?.let { return it }
        val built = PhpClassMeta(
            name = name,
            interfaces = interfaces,
            ownProperties = linkedMapOf(
                "name" to PhpPropertyMeta("name", PhpVisibility.PUBLIC, isReadOnly = true, declaringClassName = name),
                "value" to PhpPropertyMeta("value", PhpVisibility.PUBLIC, isReadOnly = true, declaringClassName = name)
            ),
            ownConstants = constants,
            ownMethods = methods,
            attributes = attributes
        )
        cachedClassMeta = built
        return built
    }

    fun from(value: PhpValue): PhpValue.PhpEnumCase {
        if (!isBacked) {
            throw PhpFatalError("Call to undefined method $name::from()")
        }
        return tryFrom(value)
            ?: throw PhpValueError("${value.toPhpString()} is not a valid backing value for enum $name")
    }

    fun tryFrom(value: PhpValue): PhpValue.PhpEnumCase? {
        if (!isBacked) {
            throw PhpFatalError("Call to undefined method $name::tryFrom()")
        }
        for (c in cases.values) {
            val bv = c.backingValue ?: continue
            if (backingType == "int" && value is PhpValue.PhpInt && bv is PhpValue.PhpInt && bv.value == value.value) {
                return c
            }
            if (backingType == "string" && value is PhpValue.PhpString && bv is PhpValue.PhpString && bv == value) {
                return c
            }
            if (bv.strictEquals(value)) {
                return c
            }
        }
        return null
    }

    fun implementsInterfaceCanonical(canonicalName: String): Boolean =
        interfaceCanonicalSet.contains(canonicalName)

    fun implementsInterface(interfaceName: String): Boolean =
        interfaceCanonicalSet.contains(PhpIdentifiers.normalizeRegistryName(interfaceName))
}

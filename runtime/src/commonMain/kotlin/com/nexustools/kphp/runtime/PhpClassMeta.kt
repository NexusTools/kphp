package com.nexustools.kphp.runtime

/**
 * Runtime metadata for a PHP class including inheritance, interfaces, composed traits,
 * properties, methods, static cells, magic-method flags, precomputed O(1) hierarchy sets,
 * precomputed default property slot templates, and [PhpShape] for PIC slot access.
 */
class PhpClassMeta(
    val name: String,
    val parentClass: PhpClassMeta? = null,
    val interfaces: List<PhpInterfaceMeta> = emptyList(),
    val traits: List<PhpTraitMeta> = emptyList(),
    val traitAdaptations: List<PhpTraitAdaptation> = emptyList(),
    ownConstants: Map<String, PhpConstantMeta> = emptyMap(),
    ownProperties: Map<String, PhpPropertyMeta> = emptyMap(),
    ownMethods: Map<String, PhpMethodMeta> = emptyMap(),
    val attributes: List<PhpAttributeMeta> = emptyList(),
    val isAbstract: Boolean = false,
    val isFinal: Boolean = false,
    val isReadOnly: Boolean = false,
    val customAllocator: ((PhpContext, PhpClassMeta, List<PhpReference>) -> PhpValue.PhpObject)? = null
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

    val interfaceCanonicalSet: Set<String>
    val ancestorCanonicalSet: Set<String>

    val constants: LinkedHashMap<String, PhpConstantMeta> = LinkedHashMap()
    val properties: LinkedHashMap<String, PhpPropertyMeta> = LinkedHashMap()
    val methods: LinkedHashMap<String, PhpMethodMeta> = LinkedHashMap()
    val staticProperties: LinkedHashMap<String, PhpVariableCell> = LinkedHashMap()

    val baseShape: PhpShape
    val defaultSlots: Array<Any?>
    val hasArrayDefaultSlots: Boolean
    val hasHookedProperties: Boolean
    val hookedPropertyNames: Set<String>

    val hasMagicGet: Boolean
    val hasMagicSet: Boolean
    val hasMagicIsset: Boolean
    val hasMagicUnset: Boolean
    val hasMagicCall: Boolean
    val hasMagicCallStatic: Boolean
    val hasMagicToString: Boolean
    val hasMagicInvoke: Boolean
    val hasMagicClone: Boolean
    val hasMagicSleep: Boolean
    val hasMagicWakeup: Boolean
    val hasMagicSerialize: Boolean
    val hasMagicUnserialize: Boolean
    val hasMagicDebugInfo: Boolean
    val hasMagicMethods: Boolean

    init {
        val ifaceSet = HashSet<String>(4 + interfaces.size * 2)
        if (parentClass != null) {
            ifaceSet.addAll(parentClass.interfaceCanonicalSet)
            constants.putAll(parentClass.constants)
            properties.putAll(parentClass.properties)
            methods.putAll(parentClass.methods)
            for ((propName, cell) in parentClass.staticProperties) {
                staticProperties[propName] = cell
            }
        }
        for (iface in interfaces) {
            ifaceSet.addAll(iface.ancestorCanonicalSet)
        }
        interfaceCanonicalSet = ifaceSet

        val ancSet = HashSet<String>(4 + ifaceSet.size)
        ancSet.add(registryName)
        if (parentClass != null) {
            ancSet.addAll(parentClass.ancestorCanonicalSet)
        }
        ancSet.addAll(ifaceSet)
        ancestorCanonicalSet = ancSet

        val normalizedOwnMethods = LinkedHashMap<String, PhpMethodMeta>(ownMethods.size)
        for ((k, v) in ownMethods) {
            normalizedOwnMethods[PhpIdentifiers.toLowercaseAsciiIfNeeded(k)] = v
        }

        val composed = PhpTraitComposer.compose(
            hostName = name,
            traits = traits,
            adaptations = traitAdaptations,
            ownMethods = normalizedOwnMethods,
            ownProperties = ownProperties,
            ownConstants = ownConstants
        )

        constants.putAll(composed.constants)
        properties.putAll(composed.properties)
        methods.putAll(composed.methods)

        for ((propName, propMeta) in properties) {
            if (propMeta.isStatic && !staticProperties.containsKey(propName)) {
                staticProperties[propName] = PhpVariableCell(propMeta.defaultValue)
            } else if (propMeta.isStatic && ownProperties.containsKey(propName)) {
                staticProperties[propName] = PhpVariableCell(propMeta.defaultValue)
            }
        }

        val instancePropNames = ArrayList<String>(properties.size)
        var hookedSet: HashSet<String>? = null
        for (prop in properties.values) {
            if (prop.hasHooks) {
                (hookedSet ?: HashSet<String>(2).also { hookedSet = it }).add(prop.name.removePrefix("$"))
            }
            if (!prop.isStatic) {
                instancePropNames.add(prop.name)
            }
        }
        hasHookedProperties = hookedSet != null
        hookedPropertyNames = hookedSet ?: emptySet()

        baseShape = PhpShape.createRoot(name, instancePropNames)

        val initSlots = arrayOfNulls<Any?>(maxOf(4, baseShape.slotCount))
        var anyArrayDefault = false
        for (prop in properties.values) {
            if (prop.isStatic) continue
            val slot = baseShape.resolveSlot(prop.name)
            if (slot >= 0) {
                val def = prop.defaultValue
                if (def is PhpValue.PhpArray) anyArrayDefault = true
                initSlots[slot] = def
            }
        }
        defaultSlots = initSlots
        hasArrayDefaultSlots = anyArrayDefault

        hasMagicGet = methods.containsKey(PhpProtocolNames.GET)
        hasMagicSet = methods.containsKey(PhpProtocolNames.SET)
        hasMagicIsset = methods.containsKey(PhpProtocolNames.ISSET)
        hasMagicUnset = methods.containsKey(PhpProtocolNames.UNSET)
        hasMagicCall = methods.containsKey(PhpProtocolNames.CALL)
        hasMagicCallStatic = methods.containsKey(PhpProtocolNames.CALL_STATIC)
        hasMagicToString = methods.containsKey(PhpProtocolNames.TO_STRING)
        hasMagicInvoke = methods.containsKey(PhpProtocolNames.INVOKE)
        hasMagicClone = methods.containsKey(PhpProtocolNames.CLONE)
        hasMagicSleep = methods.containsKey(PhpProtocolNames.SLEEP)
        hasMagicWakeup = methods.containsKey(PhpProtocolNames.WAKEUP)
        hasMagicSerialize = methods.containsKey(PhpProtocolNames.SERIALIZE)
        hasMagicUnserialize = methods.containsKey(PhpProtocolNames.UNSERIALIZE)
        hasMagicDebugInfo = methods.containsKey(PhpProtocolNames.DEBUG_INFO)
        hasMagicMethods = hasMagicGet || hasMagicSet || hasMagicIsset || hasMagicUnset ||
            hasMagicCall || hasMagicToString || hasMagicInvoke || hasMagicClone
    }

    /**
     * Clones precomputed default property slot values for O(1) object initialization.
     */
    fun cloneDefaultSlots(): Array<Any?> {
        val cloned = defaultSlots.copyOf()
        if (hasArrayDefaultSlots) {
            for (i in 0 until cloned.size) {
                val v = cloned[i]
                if (v is PhpValue.PhpArray) {
                    cloned[i] = v.share()
                }
            }
        }
        return cloned
    }

    fun isHookedProperty(name: String): Boolean {
        if (!hasHookedProperties) return false
        val clean = if (name.startsWith('$')) name.substring(1) else name
        return hookedPropertyNames.contains(clean)
    }

    fun isSubclassOfCanonical(canonicalName: String): Boolean =
        ancestorCanonicalSet.contains(canonicalName)

    fun isSubclassOf(targetName: String): Boolean =
        ancestorCanonicalSet.contains(PhpIdentifiers.normalizeRegistryName(targetName))

    fun implementsInterfaceCanonical(canonicalName: String): Boolean =
        interfaceCanonicalSet.contains(canonicalName)

    fun implementsInterface(interfaceName: String): Boolean =
        interfaceCanonicalSet.contains(PhpIdentifiers.normalizeRegistryName(interfaceName))

    fun getConstant(name: String): PhpConstantMeta? = constants[name]

    fun getMethodCanonical(canonicalName: String): PhpMethodMeta? = methods[canonicalName]

    fun getMethod(name: String): PhpMethodMeta? =
        methods[PhpIdentifiers.toLowercaseAsciiIfNeeded(name)]

    fun getProperty(name: String): PhpPropertyMeta? =
        properties[if (name.startsWith('$')) name.substring(1) else name]

    fun getStaticPropertyCell(name: String): PhpVariableCell? {
        val clean = if (name.startsWith('$')) name.substring(1) else name
        staticProperties[clean]?.let { return it }
        return parentClass?.getStaticPropertyCell(clean)
    }

    fun instantiate(ctx: PhpContext, args: List<PhpReference> = emptyList()): PhpValue.PhpObject {
        if (isAbstract) {
            throw PhpFatalError("Cannot instantiate abstract class $name")
        }
        customAllocator?.let { return it(ctx, this, args) }
        val instance = PhpValue.PhpObject(this, ctx)
        val ctor = getMethodCanonical(PhpProtocolNames.CONSTRUCT)
        if (ctor?.invoker != null) {
            ctx.pushLightweightFrame(
                meta = ctor.frameMetadata,
                line = ctx.currentLine,
                args = if (args.isEmpty()) null else Array(args.size) { args[it].get() },
                currentClass = this,
                calledClass = this,
                targetObject = instance
            )
            try {
                ctor.invoker.invoke(ctx, instance, args)
            } finally {
                ctx.popLightweightFrame()
            }
        }
        return instance
    }

    fun instantiateWithoutConstructor(ctx: PhpContext): PhpValue.PhpObject {
        if (isAbstract) {
            throw PhpFatalError("Cannot instantiate abstract class $name")
        }
        return PhpValue.PhpObject(this, ctx)
    }
}

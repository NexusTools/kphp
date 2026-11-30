package com.nexustools.kphp.runtime

/**
 * Full PHP trait flattening engine handling nested traits, `insteadof` precedence,
 * `as` aliasing/visibility changes, collision errors, property compatibility, and trait constants.
 */
object PhpTraitComposer {
    data class ComposedMembers(
        val methods: LinkedHashMap<String, PhpMethodMeta>,
        val properties: LinkedHashMap<String, PhpPropertyMeta>,
        val constants: LinkedHashMap<String, PhpConstantMeta>
    )

    fun flattenTrait(trait: PhpTraitMeta, visited: MutableSet<String> = LinkedHashSet()): ComposedMembers {
        if (!visited.add(trait.registryName)) {
            throw PhpFatalError("Circular trait dependency detected involving '${trait.name}'")
        }
        trait.cachedFlattened?.let { cached ->
            visited.remove(trait.registryName)
            return cached
        }
        val composed = compose(
            hostName = trait.name,
            traits = trait.usedTraits,
            adaptations = trait.adaptations,
            ownMethods = trait.ownMethods,
            ownProperties = trait.properties,
            ownConstants = trait.constants,
            visited = visited
        )
        visited.remove(trait.registryName)
        trait.cachedFlattened = composed
        return composed
    }

    fun compose(
        hostName: String,
        traits: List<PhpTraitMeta>,
        adaptations: List<PhpTraitAdaptation>,
        ownMethods: Map<String, PhpMethodMeta>,
        ownProperties: Map<String, PhpPropertyMeta>,
        ownConstants: Map<String, PhpConstantMeta>,
        visited: MutableSet<String> = LinkedHashSet()
    ): ComposedMembers {
        val resultMethods = LinkedHashMap<String, PhpMethodMeta>()
        val resultProperties = LinkedHashMap<String, PhpPropertyMeta>()
        val resultConstants = LinkedHashMap<String, PhpConstantMeta>()

        if (traits.isNotEmpty()) {
            val flattenedByTrait = LinkedHashMap<String, ComposedMembers>()
            val traitDisplayByRegistry = LinkedHashMap<String, String>()
            for (trait in traits) {
                traitDisplayByRegistry[trait.registryName] = trait.name
                flattenedByTrait[trait.registryName] = flattenTrait(trait, visited)
            }

            // Collect excluded (traitRegistry, methodLower) pairs from `insteadof` rules.
            val excluded = HashSet<Pair<String, String>>()
            val preferredByMethod = HashMap<String, MutableSet<String>>()
            for (adaptation in adaptations) {
                if (adaptation is PhpTraitAdaptation.InsteadOf) {
                    val methodLower = adaptation.methodName.lowercase()
                    val preferredNorm = adaptation.traitName?.let { PhpIdentifiers.normalizeRegistryName(it) }
                    if (preferredNorm != null) {
                        preferredByMethod.getOrPut(methodLower) { LinkedHashSet() }.add(preferredNorm)
                    }
                    for (excludedTrait in adaptation.excludedTraits) {
                        val exclNorm = PhpIdentifiers.normalizeRegistryName(excludedTrait)
                        excluded.add(exclNorm to methodLower)
                    }
                }
            }

            // Gather candidate methods per lowercase name across non-excluded traits.
            data class MethodCandidate(val traitRegistry: String, val meta: PhpMethodMeta)
            val candidatesByMethod = LinkedHashMap<String, MutableList<MethodCandidate>>()

            for ((traitReg, members) in flattenedByTrait) {
                for ((methodLower, meta) in members.methods) {
                    if ((traitReg to methodLower) in excluded) continue
                    candidatesByMethod.getOrPut(methodLower) { mutableListOf() }
                        .add(MethodCandidate(traitReg, meta))
                }
            }

            // Detect unresolved collisions when host doesn't override the method.
            for ((methodLower, candidates) in candidatesByMethod) {
                val concreteCandidates = candidates.filter { !it.meta.isAbstract }
                val effective = if (concreteCandidates.isNotEmpty()) concreteCandidates else candidates
                val chosen = if (effective.size == 1) {
                    effective.first()
                } else {
                    val hostOverrides = ownMethods.containsKey(methodLower)
                    if (hostOverrides) {
                        null
                    } else {
                        val preferredSet = preferredByMethod[methodLower]
                        val preferredMatch = if (preferredSet != null && preferredSet.size == 1) {
                            effective.firstOrNull { it.traitRegistry == preferredSet.first() }
                        } else null
                        preferredMatch ?: throw PhpFatalError(
                            "Trait method ${effective.first().meta.name} has not been applied as ${hostName}::$methodLower, " +
                                "because of collision with ${effective.drop(1).joinToString(", ") { it.traitRegistry }}"
                        )
                    }
                }
                if (chosen != null) {
                    resultMethods[methodLower] = chosen.meta
                }
            }

            // Apply `as` alias / visibility adaptations.
            for (adaptation in adaptations) {
                if (adaptation !is PhpTraitAdaptation.Alias) continue
                val methodLower = adaptation.methodName.lowercase()
                val sourceMeta = resolveAdaptationSource(
                    adaptation.traitName,
                    methodLower,
                    flattenedByTrait,
                    resultMethods
                ) ?: throw PhpFatalError(
                    "An alias was defined for method ${adaptation.methodName} which does not exist in traits used by $hostName"
                )

                val targetName = adaptation.alias ?: sourceMeta.name
                val targetKey = targetName.lowercase()
                val updated = sourceMeta.copy(
                    name = targetName,
                    visibility = adaptation.newVisibility ?: sourceMeta.visibility
                )
                resultMethods[targetKey] = updated
            }

            // Merge trait properties and validate compatibility.
            for ((_, members) in flattenedByTrait) {
                for ((propName, propMeta) in members.properties) {
                    val existing = resultProperties[propName]
                    if (existing != null && !arePropertiesCompatible(existing, propMeta)) {
                        throw PhpFatalError(
                            "$hostName and ${propMeta.declaringClassName} define the same property (\$$propName) " +
                                "in the composition of $hostName. However, the definition differs and is considered incompatible."
                        )
                    }
                    if (existing == null) {
                        resultProperties[propName] = propMeta
                    }
                }
                for ((constName, constMeta) in members.constants) {
                    val existing = resultConstants[constName]
                    if (existing != null && !areConstantsCompatible(existing, constMeta)) {
                        throw PhpFatalError(
                            "$hostName and ${constMeta.declaringClassName} define the same constant ($constName) " +
                                "in the composition of $hostName. However, the definition differs and is considered incompatible."
                        )
                    }
                    if (existing == null) {
                        resultConstants[constName] = constMeta
                    }
                }
            }
        }

        // Own properties/constants/methods override or validate against trait members.
        for ((constName, constMeta) in ownConstants) {
            val fromTrait = resultConstants[constName]
            if (fromTrait != null && !areConstantsCompatible(fromTrait, constMeta)) {
                throw PhpFatalError(
                    "$hostName and ${fromTrait.declaringClassName} define the same constant ($constName) " +
                        "in the composition of $hostName. However, the definition differs and is considered incompatible."
                )
            }
            resultConstants[constName] = constMeta
        }
        for ((propName, propMeta) in ownProperties) {
            val fromTrait = resultProperties[propName]
            if (fromTrait != null && !arePropertiesCompatible(fromTrait, propMeta)) {
                throw PhpFatalError(
                    "$hostName and ${fromTrait.declaringClassName} define the same property (\$$propName) " +
                        "in the composition of $hostName. However, the definition differs and is considered incompatible."
                )
            }
            resultProperties[propName] = propMeta
        }
        for ((methodLower, methodMeta) in ownMethods) {
            resultMethods[methodLower] = methodMeta
        }

        return ComposedMembers(
            methods = resultMethods,
            properties = resultProperties,
            constants = resultConstants
        )
    }

    private fun resolveAdaptationSource(
        traitName: String?,
        methodLower: String,
        flattenedByTrait: Map<String, ComposedMembers>,
        resultMethods: Map<String, PhpMethodMeta>
    ): PhpMethodMeta? {
        if (traitName != null) {
            val norm = PhpIdentifiers.normalizeRegistryName(traitName)
            return flattenedByTrait[norm]?.methods?.get(methodLower)
        }
        resultMethods[methodLower]?.let { return it }
        val matches = flattenedByTrait.values.mapNotNull { it.methods[methodLower] }
        return if (matches.size == 1) matches.first() else matches.firstOrNull()
    }

    private fun arePropertiesCompatible(a: PhpPropertyMeta, b: PhpPropertyMeta): Boolean =
        a.visibility == b.visibility &&
            a.isStatic == b.isStatic &&
            a.isReadOnly == b.isReadOnly &&
            a.defaultValue.strictEquals(b.defaultValue)

    private fun areConstantsCompatible(a: PhpConstantMeta, b: PhpConstantMeta): Boolean =
        a.visibility == b.visibility &&
            a.isFinal == b.isFinal &&
            a.value.strictEquals(b.value)
}

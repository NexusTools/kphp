package com.nexustools.kphp.optimizer

/**
 * Sound multistate compile-time environment propagated across files and branches in Stage 2.
 */
class PhpStaticEnv(
    val constants: MutableMap<String, ConstBinding> = LinkedHashMap(),
    val definitelyIncludedFiles: MutableSet<String> = LinkedHashSet(),
    val maybeIncludedFiles: MutableSet<String> = LinkedHashSet(),
    val activeIncludeStack: MutableList<String> = mutableListOf(),
    val definitelyDeclaredFunctions: MutableSet<String> = LinkedHashSet(),
    val maybeDeclaredFunctions: MutableSet<String> = LinkedHashSet(),
    val definitelyDeclaredClasses: MutableSet<String> = LinkedHashSet(),
    val maybeDeclaredClasses: MutableSet<String> = LinkedHashSet(),
    val definitelyDeclaredInterfaces: MutableSet<String> = LinkedHashSet(),
    val maybeDeclaredInterfaces: MutableSet<String> = LinkedHashSet(),
    val definitelyDeclaredTraits: MutableSet<String> = LinkedHashSet(),
    val maybeDeclaredTraits: MutableSet<String> = LinkedHashSet(),
    var hasDynamicBoundary: Boolean = false,
    var isSequentialTopLevel: Boolean = true,
    val definitelyDeclaredEnums: MutableSet<String> = LinkedHashSet(),
    val maybeDeclaredEnums: MutableSet<String> = LinkedHashSet(),
    val classConstants: MutableMap<String, MutableMap<String, ConstBinding>> = LinkedHashMap()
) {
    sealed class ConstBinding {
        data class Known(val value: PhpCompileTimeValue) : ConstBinding()
        data object DynamicUnknown : ConstBinding()
    }

    fun isClosedWorldForLookup(inFunctionScope: Boolean): Boolean {
        if (hasDynamicBoundary) return false
        // In Pass 1 sequential top-level traversal, absence before a point means not yet defined.
        // Inside function bodies, wait until Pass 2+ (!isSequentialTopLevel) after all top-level defs are known.
        return if (inFunctionScope) !isSequentialTopLevel else true
    }

    fun fork(): PhpStaticEnv = PhpStaticEnv(
        constants = LinkedHashMap(constants),
        definitelyIncludedFiles = LinkedHashSet(definitelyIncludedFiles),
        maybeIncludedFiles = LinkedHashSet(maybeIncludedFiles),
        activeIncludeStack = activeIncludeStack.toMutableList(),
        definitelyDeclaredFunctions = LinkedHashSet(definitelyDeclaredFunctions),
        maybeDeclaredFunctions = LinkedHashSet(maybeDeclaredFunctions),
        definitelyDeclaredClasses = LinkedHashSet(definitelyDeclaredClasses),
        maybeDeclaredClasses = LinkedHashSet(maybeDeclaredClasses),
        definitelyDeclaredInterfaces = LinkedHashSet(definitelyDeclaredInterfaces),
        maybeDeclaredInterfaces = LinkedHashSet(maybeDeclaredInterfaces),
        definitelyDeclaredTraits = LinkedHashSet(definitelyDeclaredTraits),
        maybeDeclaredTraits = LinkedHashSet(maybeDeclaredTraits),
        hasDynamicBoundary = hasDynamicBoundary,
        isSequentialTopLevel = isSequentialTopLevel,
        definitelyDeclaredEnums = LinkedHashSet(definitelyDeclaredEnums),
        maybeDeclaredEnums = LinkedHashSet(maybeDeclaredEnums),
        classConstants = LinkedHashMap<String, MutableMap<String, ConstBinding>>().apply {
            for ((k, v) in classConstants) put(k, LinkedHashMap(v))
        }
    )

    fun joinBranches(branches: List<PhpStaticEnv>) {
        if (branches.isEmpty()) return
        hasDynamicBoundary = hasDynamicBoundary || branches.any { it.hasDynamicBoundary }

        val allConstKeys = LinkedHashSet<String>()
        for (b in branches) allConstKeys.addAll(b.constants.keys)
        val joinedConstants = LinkedHashMap<String, ConstBinding>()
        for (key in allConstKeys) {
            val bindings = branches.map { it.constants[key] }
            val first = bindings.first()
            val allSameKnown = first is ConstBinding.Known && bindings.all {
                it is ConstBinding.Known && it.value.strictEquals(first.value)
            }
            joinedConstants[key] = if (allSameKnown) first else ConstBinding.DynamicUnknown
        }
        constants.clear()
        constants.putAll(joinedConstants)

        val allClassKeys = LinkedHashSet<String>()
        for (b in branches) allClassKeys.addAll(b.classConstants.keys)
        val joinedClassConstants = LinkedHashMap<String, MutableMap<String, ConstBinding>>()
        for (clsKey in allClassKeys) {
            val constKeys = LinkedHashSet<String>()
            for (b in branches) b.classConstants[clsKey]?.keys?.let { constKeys.addAll(it) }
            val clsOut = LinkedHashMap<String, ConstBinding>()
            for (cKey in constKeys) {
                val bindings = branches.map { it.classConstants[clsKey]?.get(cKey) }
                val first = bindings.first()
                val allSameKnown = first is ConstBinding.Known && bindings.all {
                    it is ConstBinding.Known && it.value.strictEquals(first.value)
                }
                clsOut[cKey] = if (allSameKnown) first else ConstBinding.DynamicUnknown
            }
            joinedClassConstants[clsKey] = clsOut
        }
        classConstants.clear()
        classConstants.putAll(joinedClassConstants)

        val defIncludes = LinkedHashSet(branches.first().definitelyIncludedFiles)
        for (b in branches.drop(1)) defIncludes.retainAll(b.definitelyIncludedFiles)
        val mayIncludes = LinkedHashSet<String>()
        for (b in branches) {
            mayIncludes.addAll(b.definitelyIncludedFiles)
            mayIncludes.addAll(b.maybeIncludedFiles)
        }
        definitelyIncludedFiles.clear()
        definitelyIncludedFiles.addAll(defIncludes)
        maybeIncludedFiles.clear()
        maybeIncludedFiles.addAll(mayIncludes)

        joinSymbolSets(branches.map { it.definitelyDeclaredFunctions }, branches.map { it.maybeDeclaredFunctions }, definitelyDeclaredFunctions, maybeDeclaredFunctions)
        joinSymbolSets(branches.map { it.definitelyDeclaredClasses }, branches.map { it.maybeDeclaredClasses }, definitelyDeclaredClasses, maybeDeclaredClasses)
        joinSymbolSets(branches.map { it.definitelyDeclaredInterfaces }, branches.map { it.maybeDeclaredInterfaces }, definitelyDeclaredInterfaces, maybeDeclaredInterfaces)
        joinSymbolSets(branches.map { it.definitelyDeclaredTraits }, branches.map { it.maybeDeclaredTraits }, definitelyDeclaredTraits, maybeDeclaredTraits)
        joinSymbolSets(branches.map { it.definitelyDeclaredEnums }, branches.map { it.maybeDeclaredEnums }, definitelyDeclaredEnums, maybeDeclaredEnums)
    }

    private fun joinSymbolSets(
        defLists: List<Set<String>>,
        mayLists: List<Set<String>>,
        outDef: MutableSet<String>,
        outMay: MutableSet<String>
    ) {
        val def = LinkedHashSet(defLists.first())
        for (s in defLists.drop(1)) def.retainAll(s)
        val may = LinkedHashSet<String>()
        for (s in defLists) may.addAll(s)
        for (s in mayLists) may.addAll(s)
        outDef.clear()
        outDef.addAll(def)
        outMay.clear()
        outMay.addAll(may)
    }
}

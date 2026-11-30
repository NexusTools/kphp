package com.nexustools.kphp.optimizer

/**
 * Context passed to [PhpAstOptFun] hooks during Stage 1 and Stage 2 AST optimization.
 */
data class PhpOptimizationContext(
    val config: PhpEngineCompileConfig,
    val staticEnv: PhpStaticEnv? = null,
    val currentFile: String = "<unknown>",
    val currentNamespace: String = "",
    val inFunctionScope: Boolean = false
) {
    fun lookupConstant(name: String): PhpCompileTimeValue? {
        val clean = normalizeConstantName(name)
        if (staticEnv != null) {
            when (val binding = staticEnv.constants[clean]) {
                is PhpStaticEnv.ConstBinding.Known -> return binding.value
                PhpStaticEnv.ConstBinding.DynamicUnknown -> return null
                null -> Unit
            }
        }
        return config.constants[clean]
    }

    fun isDefined(name: String): Boolean? {
        val clean = normalizeConstantName(name)
        if (staticEnv != null) {
            when (staticEnv.constants[clean]) {
                is PhpStaticEnv.ConstBinding.Known -> return true
                PhpStaticEnv.ConstBinding.DynamicUnknown -> return null
                null -> Unit
            }
        }
        config.defines[clean]?.let { return it }
        if (config.constants.containsKey(clean)) return true
        // In Stage 2 closed-world (without dynamic boundary and outside deferred function bodies during pass 1),
        // absence means definitely not defined.
        if (staticEnv != null && staticEnv.isClosedWorldForLookup(inFunctionScope)) {
            return false
        }
        return null
    }

    fun isExtensionLoaded(name: String): Boolean =
        config.loadedExtensions.contains(name.lowercase())

    fun isClassDefined(name: String): Boolean? {
        val norm = normalizeSymbolName(name)
        if (config.builtinClasses.contains(norm) || config.builtinEnums.contains(norm)) return true
        if (staticEnv != null) {
            if (staticEnv.definitelyDeclaredClasses.contains(norm) ||
                staticEnv.definitelyDeclaredEnums.contains(norm)
            ) return true
            if (staticEnv.maybeDeclaredClasses.contains(norm) ||
                staticEnv.maybeDeclaredEnums.contains(norm)
            ) return null
            if (staticEnv.isClosedWorldForLookup(inFunctionScope)) return false
        }
        return null
    }

    fun isInterfaceDefined(name: String): Boolean? {
        val norm = normalizeSymbolName(name)
        if (config.builtinInterfaces.contains(norm)) return true
        if (staticEnv != null) {
            if (staticEnv.definitelyDeclaredInterfaces.contains(norm)) return true
            if (staticEnv.maybeDeclaredInterfaces.contains(norm)) return null
            if (staticEnv.isClosedWorldForLookup(inFunctionScope)) return false
        }
        return null
    }

    fun isTraitDefined(name: String): Boolean? {
        val norm = normalizeSymbolName(name)
        if (config.builtinTraits.contains(norm)) return true
        if (staticEnv != null) {
            if (staticEnv.definitelyDeclaredTraits.contains(norm)) return true
            if (staticEnv.maybeDeclaredTraits.contains(norm)) return null
            if (staticEnv.isClosedWorldForLookup(inFunctionScope)) return false
        }
        return null
    }

    fun isEnumDefined(name: String): Boolean? {
        val norm = normalizeSymbolName(name)
        if (config.builtinEnums.contains(norm)) return true
        if (staticEnv != null) {
            if (staticEnv.definitelyDeclaredEnums.contains(norm)) return true
            if (staticEnv.maybeDeclaredEnums.contains(norm)) return null
            if (staticEnv.isClosedWorldForLookup(inFunctionScope)) return false
        }
        return null
    }

    fun isFunctionDefined(name: String): Boolean? {
        val norm = normalizeSymbolName(name)
        if (config.builtinFunctions.contains(norm) || config.optFuns.containsKey(norm)) return true
        if (staticEnv != null) {
            if (staticEnv.definitelyDeclaredFunctions.contains(norm)) return true
            if (staticEnv.maybeDeclaredFunctions.contains(norm)) return null
            if (staticEnv.isClosedWorldForLookup(inFunctionScope)) return false
        }
        return null
    }

    fun lookupClassConstant(className: String, constName: String): PhpCompileTimeValue? {
        val normCls = normalizeSymbolName(className)
        val envConsts = staticEnv?.classConstants?.get(normCls) ?: return null
        return when (val binding = envConsts[constName]) {
            is PhpStaticEnv.ConstBinding.Known -> binding.value
            else -> null
        }
    }

    companion object {
        fun normalizeSymbolName(name: String): String =
            name.trimStart('\\').replace("\\", "$$").lowercase()

        fun normalizeConstantName(name: String): String {
            val clean = if (name.startsWith('\\')) name.trimStart('\\') else name
            if (clean.isEmpty()) return ""
            val slashIdx = clean.lastIndexOf('\\')
            val dollarIdx = clean.lastIndexOf("$$")
            if (slashIdx < 0 && dollarIdx < 0) return clean
            return if (slashIdx > dollarIdx) {
                val prefix = clean.substring(0, slashIdx)
                val shortName = clean.substring(slashIdx + 1)
                if (prefix.isEmpty()) shortName else prefix.replace("\\", "$$").lowercase() + "$$" + shortName
            } else {
                val prefix = clean.substring(0, dollarIdx)
                val shortName = clean.substring(dollarIdx + 2)
                if (prefix.isEmpty()) shortName else prefix.replace("\\", "$$").lowercase() + "$$" + shortName
            }
        }
    }
}

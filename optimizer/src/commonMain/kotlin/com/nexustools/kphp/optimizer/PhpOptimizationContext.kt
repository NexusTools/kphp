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
        fun normalizeSymbolName(name: String): String {
            val len = name.length
            var start = 0
            while (start < len && name[start] == '\\') start++
            if (start >= len) return ""

            var needsTransform = false
            var hasNonAsciiUpper = false
            for (i in start until len) {
                val ch = name[i]
                if (ch == '\\' || ch in 'A'..'Z') {
                    needsTransform = true
                } else if (ch.code > 0x7F && ch.lowercaseChar() != ch) {
                    needsTransform = true
                    hasNonAsciiUpper = true
                }
            }
            if (!needsTransform) {
                return if (start == 0) name else name.substring(start)
            }
            val sb = StringBuilder(len - start + 8)
            for (i in start until len) {
                val ch = name[i]
                when {
                    ch == '\\' -> sb.append("$$")
                    ch in 'A'..'Z' -> sb.append((ch.code + 32).toChar())
                    hasNonAsciiUpper && ch.code > 0x7F -> sb.append(ch.lowercaseChar())
                    else -> sb.append(ch)
                }
            }
            return sb.toString()
        }

        fun normalizeConstantName(name: String): String {
            val len = name.length
            var start = 0
            while (start < len && name[start] == '\\') start++
            if (start >= len) return ""

            var lastSepEnd = -1
            var prefixEnd = -1
            var i = start
            while (i < len) {
                val ch = name[i]
                if (ch == '\\') {
                    prefixEnd = i
                    lastSepEnd = i + 1
                } else if (ch == '$' && i + 1 < len && name[i + 1] == '$') {
                    prefixEnd = i
                    lastSepEnd = i + 2
                    i += 2
                    continue
                }
                i++
            }
            if (lastSepEnd < 0) {
                return if (start == 0) name else name.substring(start)
            }
            if (prefixEnd <= start) {
                return name.substring(lastSepEnd)
            }

            var needsPrefixTransform = false
            var hasNonAsciiUpper = false
            for (p in start until prefixEnd) {
                val ch = name[p]
                if (ch == '\\' || ch in 'A'..'Z') {
                    needsPrefixTransform = true
                } else if (ch.code > 0x7F && ch.lowercaseChar() != ch) {
                    needsPrefixTransform = true
                    hasNonAsciiUpper = true
                }
            }
            if (!needsPrefixTransform && lastSepEnd - prefixEnd == 2 && name[prefixEnd] == '$') {
                return if (start == 0) name else name.substring(start)
            }

            val sb = StringBuilder(len - start + 4)
            for (p in start until prefixEnd) {
                val ch = name[p]
                when {
                    ch == '\\' -> sb.append("$$")
                    ch in 'A'..'Z' -> sb.append((ch.code + 32).toChar())
                    hasNonAsciiUpper && ch.code > 0x7F -> sb.append(ch.lowercaseChar())
                    else -> sb.append(ch)
                }
            }
            sb.append("$$")
            sb.append(name, lastSepEnd, len)
            return sb.toString()
        }
    }
}

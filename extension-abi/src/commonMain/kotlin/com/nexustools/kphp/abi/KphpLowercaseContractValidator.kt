package com.nexustools.kphp.abi

/**
 * Runtime and test audit validator enforcing KPHP's Section 2.1 lowercase symbol contract:
 * - Functions, classes, interfaces, methods, and INI defaults must be strictly pre-lowercased
 *   with canonical `$$` namespace separators (no leading `\` or raw `\`).
 * - Constants follow PHP 8 exact case-sensitive leaf names with a pre-lowercased namespace
 *   prefix only (`ns$$CONST_NAME` or `CONST_NAME`).
 */
object KphpLowercaseContractValidator {
    fun isCanonicalLowercaseKey(key: String): Boolean =
        key.isNotEmpty() && !key.startsWith("\\") && !key.contains('\\') && key == key.lowercase()

    fun isValidConstantKey(key: String): Boolean {
        if (key.isEmpty() || key.startsWith("\\") || key.contains('\\')) return false
        val sep = key.lastIndexOf("$$")
        if (sep < 0) return true
        if (sep == 0) return false
        val nsPrefix = key.substring(0, sep)
        val leaf = key.substring(sep + 2)
        return leaf.isNotEmpty() && nsPrefix == nsPrefix.lowercase()
    }

    fun validateFunctionKey(key: String, source: String = "extension"): String {
        require(isCanonicalLowercaseKey(key)) {
            "Lowercase contract violation in $source: function key '$key' must be pre-lowercased canonical"
        }
        return key
    }

    fun validateClassKey(key: String, source: String = "extension"): String {
        require(isCanonicalLowercaseKey(key)) {
            "Lowercase contract violation in $source: class key '$key' must be pre-lowercased canonical"
        }
        return key
    }

    fun validateInterfaceKey(key: String, source: String = "extension"): String {
        require(isCanonicalLowercaseKey(key)) {
            "Lowercase contract violation in $source: interface key '$key' must be pre-lowercased canonical"
        }
        return key
    }

    fun validateMethodKey(key: String, source: String = "extension"): String {
        require(isCanonicalLowercaseKey(key)) {
            "Lowercase contract violation in $source: method key '$key' must be pre-lowercased canonical"
        }
        return key
    }

    fun validateIniKey(key: String, source: String = "extension"): String {
        require(isCanonicalLowercaseKey(key)) {
            "Lowercase contract violation in $source: INI key '$key' must be pre-lowercased canonical"
        }
        return key
    }

    fun validateConstantKey(key: String, source: String = "extension"): String {
        require(isValidConstantKey(key)) {
            "Constant contract violation in $source: constant key '$key' must use canonical lowercase namespace prefix and non-empty leaf"
        }
        return key
    }

    fun collectInMemoryRegistrarViolations(registrar: KphpInMemoryExtensionRegistrar): List<String> {
        val violations = ArrayList<String>()
        for (extKey in registrar.registeredDescriptors.keys) {
            if (!isCanonicalLowercaseKey(extKey)) {
                violations.add("descriptor key '$extKey' is not canonical lowercase")
            }
        }
        for (fnKey in registrar.functions.keys) {
            if (!isCanonicalLowercaseKey(fnKey)) {
                violations.add("function key '$fnKey' is not canonical lowercase")
            }
        }
        for (iniKey in registrar.iniDefaults.keys) {
            if (!isCanonicalLowercaseKey(iniKey)) {
                violations.add("ini key '$iniKey' is not canonical lowercase")
            }
        }
        for (constKey in registrar.constants.keys) {
            if (!isValidConstantKey(constKey)) {
                violations.add("constant key '$constKey' violates PHP 8 namespace-lowercase contract")
            }
        }
        violations.addAll(collectOptimizationRegistrarViolations(registrar.optimizationRegistrar))
        return violations
    }

    fun collectOptimizationRegistrarViolations(registrar: KphpOptimizationRegistrar): List<String> {
        val violations = ArrayList<String>()
        for (fnKey in registrar.astOptFuns.keys) {
            if (!isCanonicalLowercaseKey(fnKey)) {
                violations.add("astOptFun key '$fnKey' is not canonical lowercase")
            }
        }
        for (fnKey in registrar.functionEffects.keys) {
            if (!isCanonicalLowercaseKey(fnKey)) {
                violations.add("functionEffects key '$fnKey' is not canonical lowercase")
            }
        }
        for (fnKey in registrar.namedPureIntrinsicEvaluators.keys) {
            if (!isCanonicalLowercaseKey(fnKey)) {
                violations.add("namedPureIntrinsicEvaluator key '$fnKey' is not canonical lowercase")
            }
        }
        return violations
    }

    fun assertOptimizationRegistrarValid(registrar: KphpOptimizationRegistrar) {
        val violations = collectOptimizationRegistrarViolations(registrar)
        if (violations.isNotEmpty()) {
            throw IllegalStateException("Optimization registrar contract violations: ${violations.joinToString("; ")}")
        }
    }
}

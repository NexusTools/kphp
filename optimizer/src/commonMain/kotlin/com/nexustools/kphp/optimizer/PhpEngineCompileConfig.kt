package com.nexustools.kphp.optimizer

/**
 * Engine compile-time configuration supplying known PHP constants, defines, extensions,
 * builtin symbols, and synchronous [PhpAstOptFun] hooks for Stage 1 and Stage 2 optimization.
 */
data class PhpEngineCompileConfig(
    val phpVersion: String = "8.5.0",
    val constants: Map<String, PhpCompileTimeValue> = defaultConstants("8.5.0"),
    val defines: Map<String, Boolean> = emptyMap(),
    val loadedExtensions: Set<String> = defaultExtensions(),
    val builtinClasses: Set<String> = defaultBuiltinClasses(),
    val builtinInterfaces: Set<String> = defaultBuiltinInterfaces(),
    val builtinFunctions: Set<String> = PhpBuiltinOptFuns.defaultOptFuns().keys,
    val optFuns: Map<String, PhpAstOptFun> = PhpBuiltinOptFuns.defaultOptFuns(),
    val builtinTraits: Set<String> = emptySet(),
    val builtinEnums: Set<String> = emptySet(),
    val astPasses: List<PhpAstOptimizationPass> = emptyList()
) {
    fun withAstOptimizer(functionName: String, optFun: PhpAstOptFun): PhpEngineCompileConfig {
        val norm = PhpOptimizationContext.normalizeSymbolName(functionName)
        return copy(
            builtinFunctions = builtinFunctions + norm,
            optFuns = optFuns + (norm to optFun)
        )
    }

    fun withAstPass(pass: PhpAstOptimizationPass): PhpEngineCompileConfig =
        copy(astPasses = astPasses + pass)

    fun withConstant(name: String, value: PhpCompileTimeValue): PhpEngineCompileConfig {
        val norm = PhpOptimizationContext.normalizeConstantName(name)
        return copy(
            constants = constants + (norm to value),
            defines = defines + (norm to true)
        )
    }

    fun withConstants(extra: Map<String, PhpCompileTimeValue>): PhpEngineCompileConfig {
        val cleaned = extra.mapKeys { PhpOptimizationContext.normalizeConstantName(it.key) }
        return copy(
            constants = constants + cleaned,
            defines = defines + cleaned.keys.associateWith { true }
        )
    }

    fun withDefines(extra: Map<String, Boolean>): PhpEngineCompileConfig =
        copy(defines = defines + extra.mapKeys { PhpOptimizationContext.normalizeConstantName(it.key) })

    fun withExtensions(vararg extensions: String): PhpEngineCompileConfig =
        copy(loadedExtensions = loadedExtensions + extensions.map { it.lowercase() })

    fun withBuiltinClasses(vararg classes: String): PhpEngineCompileConfig =
        copy(builtinClasses = builtinClasses + classes.map { PhpOptimizationContext.normalizeSymbolName(it) })

    fun withBuiltinInterfaces(vararg interfaces: String): PhpEngineCompileConfig =
        copy(builtinInterfaces = builtinInterfaces + interfaces.map { PhpOptimizationContext.normalizeSymbolName(it) })

    fun withBuiltinTraits(vararg traits: String): PhpEngineCompileConfig =
        copy(builtinTraits = builtinTraits + traits.map { PhpOptimizationContext.normalizeSymbolName(it) })

    fun withBuiltinEnums(vararg enums: String): PhpEngineCompileConfig =
        copy(builtinEnums = builtinEnums + enums.map { PhpOptimizationContext.normalizeSymbolName(it) })

    fun withBuiltinFunctions(vararg functions: String): PhpEngineCompileConfig =
        copy(builtinFunctions = builtinFunctions + functions.map { PhpOptimizationContext.normalizeSymbolName(it) })

    companion object {
        fun default(phpVersion: String = "8.5.0"): PhpEngineCompileConfig =
            PhpEngineCompileConfig(
                phpVersion = phpVersion,
                constants = defaultConstants(phpVersion)
            )

        private fun defaultConstants(phpVersion: String): Map<String, PhpCompileTimeValue> = mapOf(
            "PHP_VERSION" to PhpCompileTimeValue.StrVal(phpVersion),
            "PHP_MAJOR_VERSION" to PhpCompileTimeValue.IntVal(8L),
            "PHP_MINOR_VERSION" to PhpCompileTimeValue.IntVal(5L),
            "PHP_RELEASE_VERSION" to PhpCompileTimeValue.IntVal(0L),
            "PHP_VERSION_ID" to PhpCompileTimeValue.IntVal(80500L),
            "PHP_INT_MAX" to PhpCompileTimeValue.IntVal(Long.MAX_VALUE),
            "PHP_INT_MIN" to PhpCompileTimeValue.IntVal(Long.MIN_VALUE),
            "PHP_INT_SIZE" to PhpCompileTimeValue.IntVal(8L),
            "PHP_FLOAT_MAX" to PhpCompileTimeValue.FloatVal(Double.MAX_VALUE),
            "PHP_FLOAT_MIN" to PhpCompileTimeValue.FloatVal(Double.MIN_VALUE),
            "PHP_EOL" to PhpCompileTimeValue.StrVal("\n"),
            "PHP_SAPI" to PhpCompileTimeValue.StrVal("cli"),
            "DIRECTORY_SEPARATOR" to PhpCompileTimeValue.StrVal("/"),
            "PATH_SEPARATOR" to PhpCompileTimeValue.StrVal(":"),
            "PHP_OS" to PhpCompileTimeValue.StrVal("Linux"),
            "PHP_OS_FAMILY" to PhpCompileTimeValue.StrVal("Linux"),
            "TRUE" to PhpCompileTimeValue.BoolVal(true),
            "FALSE" to PhpCompileTimeValue.BoolVal(false),
            "NULL" to PhpCompileTimeValue.NullVal,
            "COUNT_NORMAL" to PhpCompileTimeValue.IntVal(0L),
            "COUNT_RECURSIVE" to PhpCompileTimeValue.IntVal(1L)
        )

        private fun defaultExtensions(): Set<String> = setOf(
            "core",
            "standard",
            "spl",
            "pcre",
            "json",
            "ctype",
            "date"
        )

        private fun defaultBuiltinClasses(): Set<String> = setOf(
            "stdclass",
            "exception",
            "error",
            "throwable",
            "runtimeexception",
            "invalidargumentexception",
            "logicexception",
            "typeerror",
            "valueerror",
            "closure",
            "generator",
            "arrayobject",
            "splfixedarray"
        )

        private fun defaultBuiltinInterfaces(): Set<String> = setOf(
            "traversable",
            "iterator",
            "iteratoraggregate",
            "countable",
            "arrayaccess",
            "serializable",
            "stringable",
            "jsonserializable",
            "throwable"
        )
    }
}

package com.nexustools.kphp.abi

import com.nexustools.jitdynamo.ir.DynamoClassDecl
import com.nexustools.jitdynamo.ir.DynamoConstantPool
import com.nexustools.jitdynamo.ir.DynamoEnumDecl
import com.nexustools.jitdynamo.ir.DynamoFunctionDecl
import com.nexustools.jitdynamo.ir.DynamoModule
import com.nexustools.jitdynamo.ir.DynamoNamespaceDecl

/**
 * Shared `jitdynamo` IR constant-pool interning and module/function tree rewriting helpers
 * reused across extension [com.nexustools.jitdynamo.ir.opt.DynamoIrOptimizationPass] passes.
 */
object KphpIrRewriteHelpers {
    private fun copyPool(
        cp: DynamoConstantPool,
        ints: LongArray = cp.ints,
        doubles: DoubleArray = cp.doubles,
        strings: Array<String> = cp.strings,
        symbols: Array<String> = cp.symbols,
        byteBlobs: Array<ByteArray> = cp.byteBlobs
    ): DynamoConstantPool = DynamoConstantPool(
        ints = ints,
        doubles = doubles,
        strings = strings,
        symbols = symbols,
        byteBlobs = byteBlobs,
        regexDescriptors = cp.regexDescriptors,
        formatTemplates = cp.formatTemplates,
        precompiledArtifacts = cp.precompiledArtifacts
    )

    fun internSymbol(fn: DynamoFunctionDecl, symbol: String): Pair<DynamoFunctionDecl, Int> {
        val existing = fn.constantPool.symbols
        for (i in existing.indices) {
            if (existing[i] == symbol) return fn to i
        }
        return fn.copy(constantPool = copyPool(fn.constantPool, symbols = existing + symbol)) to existing.size
    }

    fun internString(fn: DynamoFunctionDecl, value: String): Pair<DynamoFunctionDecl, Int> {
        val existing = fn.constantPool.strings
        for (i in existing.indices) {
            if (existing[i] == value) return fn to i
        }
        return fn.copy(constantPool = copyPool(fn.constantPool, strings = existing + value)) to existing.size
    }

    fun internInt(fn: DynamoFunctionDecl, value: Long): Pair<DynamoFunctionDecl, Int> {
        val existing = fn.constantPool.ints
        for (i in existing.indices) {
            if (existing[i] == value) return fn to i
        }
        return fn.copy(constantPool = copyPool(fn.constantPool, ints = existing + value)) to existing.size
    }

    fun internDouble(fn: DynamoFunctionDecl, value: Double): Pair<DynamoFunctionDecl, Int> {
        val existing = fn.constantPool.doubles
        val bits = value.toRawBits()
        for (i in existing.indices) {
            if (existing[i].toRawBits() == bits) return fn to i
        }
        return fn.copy(constantPool = copyPool(fn.constantPool, doubles = existing + value)) to existing.size
    }

    fun internBytes(fn: DynamoFunctionDecl, bytes: ByteArray): Pair<DynamoFunctionDecl, Int> {
        val existing = fn.constantPool.byteBlobs
        for (i in existing.indices) {
            if (existing[i].contentEquals(bytes)) return fn to i
        }
        return fn.copy(constantPool = copyPool(fn.constantPool, byteBlobs = existing + bytes)) to existing.size
    }

    fun rewriteFnAndNested(
        fn: DynamoFunctionDecl,
        transform: (DynamoFunctionDecl) -> DynamoFunctionDecl
    ): DynamoFunctionDecl {
        val transformedSelf = transform(fn)
        if (transformedSelf.nestedFunctions.isEmpty()) return transformedSelf
        return transformedSelf.copy(
            nestedFunctions = transformedSelf.nestedFunctions.map { rewriteFnAndNested(it, transform) }
        )
    }

    fun rewriteClassFunctions(
        cls: DynamoClassDecl,
        transform: (DynamoFunctionDecl) -> DynamoFunctionDecl
    ): DynamoClassDecl = cls.copy(
        constructors = cls.constructors.map { it.copy(function = rewriteFnAndNested(it.function, transform)) },
        methods = cls.methods.map { it.copy(function = rewriteFnAndNested(it.function, transform)) },
        staticMethods = cls.staticMethods.map { it.copy(function = rewriteFnAndNested(it.function, transform)) },
        nestedClasses = cls.nestedClasses.map { rewriteClassFunctions(it, transform) }
    )

    fun rewriteEnumFunctions(
        en: DynamoEnumDecl,
        transform: (DynamoFunctionDecl) -> DynamoFunctionDecl
    ): DynamoEnumDecl = en.copy(
        methods = en.methods.map { it.copy(function = rewriteFnAndNested(it.function, transform)) },
        staticMethods = en.staticMethods.map { it.copy(function = rewriteFnAndNested(it.function, transform)) }
    )

    fun rewriteNamespaceFunctions(
        ns: DynamoNamespaceDecl,
        transform: (DynamoFunctionDecl) -> DynamoFunctionDecl
    ): DynamoNamespaceDecl = ns.copy(
        namespaces = ns.namespaces.map { rewriteNamespaceFunctions(it, transform) },
        classes = ns.classes.map { rewriteClassFunctions(it, transform) },
        enums = ns.enums.map { rewriteEnumFunctions(it, transform) },
        functions = ns.functions.map { rewriteFnAndNested(it, transform) }
    )

    fun rewriteModuleFunctions(
        module: DynamoModule,
        transform: (DynamoFunctionDecl) -> DynamoFunctionDecl
    ): DynamoModule = module.copy(
        topLevelInit = module.topLevelInit?.let { rewriteFnAndNested(it, transform) },
        functions = module.functions.map { rewriteFnAndNested(it, transform) },
        classes = module.classes.map { rewriteClassFunctions(it, transform) },
        enums = module.enums.map { rewriteEnumFunctions(it, transform) },
        namespaces = module.namespaces.map { rewriteNamespaceFunctions(it, transform) }
    )
}

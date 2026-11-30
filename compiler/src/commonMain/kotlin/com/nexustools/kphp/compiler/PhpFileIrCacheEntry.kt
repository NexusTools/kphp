package com.nexustools.kphp.compiler

import com.nexustools.jitdynamo.ir.DynamoModule
import com.nexustools.kphp.optimizer.PhpDeclaredSymbolCollector
import com.nexustools.kphp.parser.ast.PhpProgram

/**
 * Cached Stage-1 compilation unit for a single PHP source file, storing its parsed AST,
 * Stage-1 optimized AST, declared symbol table, lowered per-file [DynamoModule], and direct
 * static dependency paths.
 */
data class PhpFileIrCacheEntry(
    val fingerprint: PhpFileFingerprint,
    val stage1Signature: String,
    val parsedProgram: PhpProgram,
    val optimizedProgram: PhpProgram,
    val declaredSymbols: PhpDeclaredSymbolCollector,
    val perFileModule: DynamoModule,
    val includedDependencies: Set<String> = emptySet(),
    val precompiledStrings: List<String> = emptyList()
)

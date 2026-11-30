package com.nexustools.kphp.compiler

/**
 * Cached Layer-2 whole-program compilation entry tracking the complete transitive dependency set,
 * probed missing include paths, and dismissed [PhpSharedNoopUnit] paths. Closing an entry releases
 * its underlying compiled module, child `DynamoClassLoader`, or native JIT code memory.
 */
class PhpWholeProgramCacheEntry(
    val cacheKey: String,
    val entryFile: String,
    val configSignature: String,
    val compilationResult: PhpCompilationResult,
    val includedFiles: Map<String, PhpFileFingerprint>,
    val missingIncludeProbes: Set<String> = emptySet(),
    val noopUnitPaths: Set<String> = emptySet()
) : AutoCloseable {
    var closed: Boolean = false
        private set

    override fun close() {
        if (closed) return
        closed = true
        compilationResult.close()
    }
}

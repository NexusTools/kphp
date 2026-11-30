package com.nexustools.kphp.compiler

import com.nexustools.kphp.optimizer.PhpFileLoader

/**
 * Engine-scoped cache for dynamically `require`/`include`-ed PHP compilation units keyed by
 * `(canonicalPath, tierSignature)`, validating against [PhpFileFingerprint] and releasing closed
 * child classloaders / native modules automatically upon file modification or eviction.
 */
class PhpDynamicUnitCache : AutoCloseable {
    private data class Entry(
        val fingerprint: PhpFileFingerprint,
        val configSignature: String,
        val result: PhpCompilationResult
    )

    private val entries = LinkedHashMap<String, Entry>()

    val size: Int
        get() = entries.size

    fun getOrCompile(
        canonicalPath: String,
        configSignature: String,
        loader: PhpFileLoader?,
        compiler: (String, String) -> PhpCompilationResult
    ): PhpCompilationResult {
        val normPath = PhpFileLoader.canonicalizePath(canonicalPath)
        val existing = entries[normPath]
        if (existing != null && existing.configSignature == configSignature) {
            if (loader == null) {
                val stat = PhpFileFingerprint.statDisk(normPath)
                if (stat != null && existing.fingerprint.matchesStatOnly(stat.first, stat.second)) {
                    return existing.result
                }
            } else {
                val text = loader.load(normPath) ?: loader.load(canonicalPath)
                if (text != null) {
                    val fp = PhpFileFingerprint.fromText(normPath, existing.fingerprint.mtimeMs, text)
                    if (existing.fingerprint.matchesContent(fp)) {
                        return existing.result
                    }
                }
            }
        }
        val text: String
        val fp: PhpFileFingerprint
        if (loader == null) {
            val loaded = PhpFileFingerprint.readFromDisk(normPath)
                ?: throw com.nexustools.kphp.runtime.PhpFatalError("Failed to open stream: No such file or directory '$canonicalPath'")
            fp = loaded.first
            text = loaded.second
        } else {
            text = loader.load(normPath) ?: loader.load(canonicalPath)
                ?: throw com.nexustools.kphp.runtime.PhpFatalError("Failed to open stream: No such file or directory '$canonicalPath'")
            val diskStat = PhpFileFingerprint.statDisk(normPath)
            fp = PhpFileFingerprint.fromText(normPath, diskStat?.first ?: -1L, text)
        }
        val compiled = compiler(normPath, text)
        val old = entries.put(normPath, Entry(fp, configSignature, compiled))
        old?.result?.close()
        return compiled
    }

    fun invalidateFiles(paths: Collection<String>): Int {
        var count = 0
        for (p in paths) {
            val norm = PhpFileLoader.canonicalizePath(p)
            val removed = entries.remove(norm)
            if (removed != null) {
                removed.result.close()
                count++
            }
        }
        return count
    }

    override fun close() {
        val all = entries.values.toList()
        entries.clear()
        for (e in all) {
            e.result.close()
        }
    }
}

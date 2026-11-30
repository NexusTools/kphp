package com.nexustools.kphp.compiler

import com.nexustools.kphp.optimizer.PhpFileLoader

/**
 * Layer-1 per-file IR cache keyed by canonical file path and verified against
 * `(canonicalPath, mtimeMs, byteLength, contentSha256)` plus the active Stage-1 signature.
 *
 * Unchanged files on disk are validated with a metadata `stat` only and never re-read,
 * re-parsed, or Stage-1 re-optimized.
 */
class PhpPerFileIrCache {
    private val entries = LinkedHashMap<String, PhpFileIrCacheEntry>()

    var statChecks: Int = 0
        private set
    var cacheHits: Int = 0
        private set
    var diskReadsAvoided: Int = 0
        private set

    val size: Int
        get() = entries.size

    fun cachedPaths(): Set<String> = entries.keys.toSet()

    fun peek(path: String): PhpFileIrCacheEntry? =
        entries[PhpFileLoader.canonicalizePath(path)]

    /**
     * Fast path for disk-backed compilation: performs a stat-only check when [customLoader] is
     * null. If `mtimeMs` and `byteLength` match the cached [PhpFileFingerprint], returns the
     * cached entry immediately without reading the file bytes or computing SHA-256.
     */
    fun getIfFresh(
        path: String,
        stage1Signature: String,
        customLoader: PhpFileLoader? = null
    ): PhpFileIrCacheEntry? {
        val canonical = PhpFileLoader.canonicalizePath(path)
        val existing = entries[canonical] ?: return null
        if (existing.stage1Signature != stage1Signature) {
            entries.remove(canonical)
            return null
        }
        if (customLoader == null) {
            statChecks++
            val stat = PhpFileFingerprint.statDisk(canonical)
            if (stat == null) {
                entries.remove(canonical)
                return null
            }
            if (existing.fingerprint.matchesStatOnly(stat.first, stat.second)) {
                cacheHits++
                diskReadsAvoided++
                return existing
            }
            val reloaded = PhpFileFingerprint.readFromDisk(canonical)
            if (reloaded == null) {
                entries.remove(canonical)
                return null
            }
            val (newFp, _) = reloaded
            if (existing.fingerprint.matchesContent(newFp)) {
                val refreshed = existing.copy(fingerprint = newFp)
                entries[canonical] = refreshed
                cacheHits++
                return refreshed
            }
            entries.remove(canonical)
            return null
        }

        val currentSource = customLoader.load(canonical) ?: customLoader.load(path)
        if (currentSource == null) {
            entries.remove(canonical)
            return null
        }
        val currentFp = PhpFileFingerprint.fromText(canonical, existing.fingerprint.mtimeMs, currentSource)
        if (existing.fingerprint.matchesContent(currentFp)) {
            cacheHits++
            return existing
        }
        entries.remove(canonical)
        return null
    }

    fun put(entry: PhpFileIrCacheEntry) {
        entries[entry.fingerprint.canonicalPath] = entry
    }

    fun invalidateFile(path: String): Boolean {
        val canonical = PhpFileLoader.canonicalizePath(path)
        return entries.remove(canonical) != null
    }

    fun invalidateFiles(paths: Collection<String>): Int {
        var removed = 0
        for (p in paths) {
            if (invalidateFile(p)) removed++
        }
        return removed
    }

    fun clear() {
        entries.clear()
    }
}

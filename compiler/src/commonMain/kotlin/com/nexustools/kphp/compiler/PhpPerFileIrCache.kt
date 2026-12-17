package com.nexustools.kphp.compiler

import com.nexustools.knode.runtime.KNodePlatformLock
import com.nexustools.kphp.optimizer.PhpFileLoader

/**
 * Layer-1 per-file IR cache keyed by canonical file path and verified against
 * `(canonicalPath, mtimeMs, byteLength, contentSha256)` plus the active Stage-1 signature.
 *
 * Unchanged files on disk are validated with a metadata `stat` only and never re-read,
 * re-parsed, or Stage-1 re-optimized.
 */
class PhpPerFileIrCache {
    private val lock = KNodePlatformLock()
    private val entries = LinkedHashMap<String, PhpFileIrCacheEntry>()

    var statChecks: Int = 0
        private set
    var cacheHits: Int = 0
        private set
    var diskReadsAvoided: Int = 0
        private set

    val size: Int
        get() = lock.withLock { entries.size }

    fun cachedPaths(): Set<String> = lock.withLock { entries.keys.toSet() }

    fun peek(path: String): PhpFileIrCacheEntry? =
        lock.withLock { entries[PhpFileLoader.canonicalizePath(path)] }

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
        val existing = lock.withLock {
            val found = entries[canonical] ?: return null
            if (found.stage1Signature != stage1Signature) {
                entries.remove(canonical)
                return null
            }
            found
        }
        if (customLoader == null) {
            val stat = PhpFileFingerprint.statDisk(canonical)
            if (stat == null) {
                lock.withLock {
                    statChecks++
                    entries.remove(canonical)
                }
                return null
            }
            if (existing.fingerprint.matchesStatOnly(stat.first, stat.second)) {
                lock.withLock {
                    statChecks++
                    cacheHits++
                    diskReadsAvoided++
                }
                return existing
            }
            val reloaded = PhpFileFingerprint.readFromDisk(canonical)
            if (reloaded == null) {
                lock.withLock {
                    statChecks++
                    entries.remove(canonical)
                }
                return null
            }
            val (newFp, _) = reloaded
            if (existing.fingerprint.matchesContent(newFp)) {
                val refreshed = existing.copy(fingerprint = newFp)
                lock.withLock {
                    statChecks++
                    entries[canonical] = refreshed
                    cacheHits++
                }
                return refreshed
            }
            lock.withLock {
                statChecks++
                entries.remove(canonical)
            }
            return null
        }

        val currentSource = customLoader.load(canonical) ?: customLoader.load(path)
        if (currentSource == null) {
            lock.withLock { entries.remove(canonical) }
            return null
        }
        val currentFp = PhpFileFingerprint.fromText(canonical, existing.fingerprint.mtimeMs, currentSource)
        if (existing.fingerprint.matchesContent(currentFp)) {
            lock.withLock { cacheHits++ }
            return existing
        }
        lock.withLock { entries.remove(canonical) }
        return null
    }

    fun put(entry: PhpFileIrCacheEntry) {
        lock.withLock {
            entries[entry.fingerprint.canonicalPath] = entry
        }
    }

    fun invalidateFile(path: String): Boolean {
        val canonical = PhpFileLoader.canonicalizePath(path)
        return lock.withLock { entries.remove(canonical) != null }
    }

    fun invalidateFiles(paths: Collection<String>): Int = lock.withLock {
        var removed = 0
        for (p in paths) {
            if (invalidateFile(p)) removed++
        }
        removed
    }

    fun clear() {
        lock.withLock { entries.clear() }
    }
}

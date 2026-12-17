package com.nexustools.kphp.compiler

import com.nexustools.knode.modules.fs.KNodeFs
import com.nexustools.knode.runtime.KNodePlatformLock
import com.nexustools.kphp.optimizer.PhpFileLoader

/**
 * Layer-2 whole-program cache keyed by entry file and compiler configuration signature, storing
 * transitive `includedFiles` fingerprints and [PhpSharedNoopUnit] paths.
 *
 * When any transitive include/require file changes on disk, in a custom loader, or via
 * [invalidateFiles], the superseded [PhpWholeProgramCacheEntry] is immediately evicted and closed
 * (releasing its unloadable `DynamoClassLoader` / `NativeCompiledModule`), while ONLY changed
 * files are removed from [perFileCache] so unchanged dependencies reuse their cached Stage-1 IR.
 */
class PhpWholeProgramCache(
    val perFileCache: PhpPerFileIrCache = PhpPerFileIrCache(),
    private val backendInvalidator: ((String) -> Unit)? = null
) : AutoCloseable {
    private val lock = KNodePlatformLock()
    private val entries = LinkedHashMap<String, PhpWholeProgramCacheEntry>()
    private val listenerHooks = mutableListOf<(Collection<String>) -> Unit>()

    var hits: Int = 0
        private set
    var evictions: Int = 0
        private set

    val size: Int
        get() = lock.withLock { entries.size }

    fun addEvictionListener(listener: (Collection<String>) -> Unit) {
        lock.withLock { listenerHooks.add(listener) }
    }

    fun getIfValid(
        cacheKey: String,
        configSignature: String,
        customLoader: PhpFileLoader? = null
    ): PhpWholeProgramCacheEntry? {
        val entry = lock.withLock { entries[cacheKey] } ?: return null
        if (entry.closed || entry.configSignature != configSignature) {
            evictEntry(cacheKey, emptyList())
            return null
        }
        val changedPaths = mutableListOf<String>()
        for ((path, expectedFp) in entry.includedFiles) {
            if (!isFingerprintStillValid(path, expectedFp, customLoader)) {
                changedPaths.add(path)
            }
        }
        for (missingProbe in entry.missingIncludeProbes) {
            val nowExists = if (customLoader == null) {
                KNodeFs.existsSync(missingProbe)
            } else {
                customLoader.load(missingProbe) != null
            }
            if (nowExists) {
                changedPaths.add(missingProbe)
            }
        }
        if (changedPaths.isNotEmpty()) {
            evictEntry(cacheKey, changedPaths)
            return null
        }
        lock.withLock { hits++ }
        return entry
    }

    fun put(entry: PhpWholeProgramCacheEntry) {
        val prior = lock.withLock {
            val prev = entries.put(entry.cacheKey, entry)
            if (prev != null && prev !== entry) {
                evictions++
                prev
            } else {
                null
            }
        }
        prior?.close()
    }

    fun invalidateFiles(changedPaths: Collection<String>): Int {
        if (changedPaths.isEmpty()) return 0
        val normalized = changedPaths.map { PhpFileLoader.canonicalizePath(it) }.toSet()
        for (path in normalized) {
            perFileCache.invalidateFile(path)
            backendInvalidator?.invoke(path)
        }
        val evictedEntries = lock.withLock {
            val keysToEvict = entries.entries
                .filter { (_, entry) ->
                    normalized.any { p ->
                        entry.includedFiles.containsKey(p) ||
                            entry.missingIncludeProbes.contains(p) ||
                            entry.noopUnitPaths.contains(p) ||
                            PhpFileLoader.canonicalizePath(entry.entryFile) == p
                    }
                }
                .map { it.key }
            val removedList = ArrayList<PhpWholeProgramCacheEntry>(keysToEvict.size)
            for (key in keysToEvict) {
                val removed = entries.remove(key)
                if (removed != null) {
                    evictions++
                    removedList.add(removed)
                }
            }
            removedList
        }
        for (removed in evictedEntries) {
            removed.close()
        }
        val listeners = lock.withLock { listenerHooks.toList() }
        if (normalized.isNotEmpty()) {
            for (listener in listeners) {
                listener(normalized)
            }
        }
        return evictedEntries.size
    }

    fun getEntrySnapshot(cacheKey: String): PhpWholeProgramCacheEntry? =
        lock.withLock { entries[cacheKey] }

    private fun evictEntry(cacheKey: String, changedPaths: Collection<String>): Boolean {
        val removed = lock.withLock {
            val rem = entries.remove(cacheKey) ?: return false
            evictions++
            rem
        }
        for (path in changedPaths) {
            perFileCache.invalidateFile(path)
            backendInvalidator?.invoke(path)
        }
        if (changedPaths.isEmpty()) {
            backendInvalidator?.invoke(removed.entryFile)
        }
        removed.close()
        return true
    }

    private fun isFingerprintStillValid(
        canonicalPath: String,
        expected: PhpFileFingerprint,
        customLoader: PhpFileLoader?
    ): Boolean {
        if (customLoader == null) {
            val stat = PhpFileFingerprint.statDisk(canonicalPath) ?: return false
            if (expected.matchesStatOnly(stat.first, stat.second)) return true
            val reloaded = PhpFileFingerprint.readFromDisk(canonicalPath) ?: return false
            return expected.matchesContent(reloaded.first)
        }
        val text = customLoader.load(canonicalPath) ?: return false
        val actual = PhpFileFingerprint.fromText(canonicalPath, expected.mtimeMs, text)
        return expected.matchesContent(actual)
    }

    override fun close() {
        val all = lock.withLock {
            val list = entries.values.toList()
            entries.clear()
            evictions += list.size
            list
        }
        for (entry in all) {
            entry.close()
        }
        perFileCache.clear()
    }
}

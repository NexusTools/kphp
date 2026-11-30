package com.nexustools.kphp.extensions.pcre

import com.nexustools.knode.runtime.KNodePlatformLock

/**
 * Thread-safe bounded LRU cache for compiled [PcrePattern] instances used both for
 * dynamic runtime patterns and compile-time precompilation materialization.
 */
class PcrePatternCache(
    val maxEntries: Int = DEFAULT_MAX_ENTRIES
) {
    init {
        require(maxEntries >= 1) { "maxEntries must be >= 1, got $maxEntries" }
    }

    private val lock = KNodePlatformLock()
    private val entries = LinkedHashMap<String, PcrePattern>(minOf(maxEntries, 64))
    private var hits: Long = 0L
    private var misses: Long = 0L
    private var evictions: Long = 0L

    val size: Int
        get() = lock.withLock { entries.size }

    val hitCount: Long
        get() = lock.withLock { hits }

    val missCount: Long
        get() = lock.withLock { misses }

    val evictionCount: Long
        get() = lock.withLock { evictions }

    fun getIfPresent(rawPattern: String): PcrePattern? = lock.withLock {
        val existing = entries.remove(rawPattern) ?: return@withLock null
        entries[rawPattern] = existing
        hits++
        existing
    }

    fun getOrCompile(rawPattern: String): PcrePattern {
        val cached = lock.withLock {
            val existing = entries.remove(rawPattern)
            if (existing != null) {
                entries[rawPattern] = existing
                hits++
                existing
            } else {
                misses++
                null
            }
        }
        if (cached != null) return cached
        val compiled = PcreCompiler.compile(rawPattern)
        put(rawPattern, compiled)
        return compiled
    }

    fun put(rawPattern: String, compiled: PcrePattern) {
        lock.withLock {
            entries.remove(rawPattern)
            entries[rawPattern] = compiled
            while (entries.size > maxEntries) {
                val eldestKey = entries.keys.firstOrNull() ?: break
                entries.remove(eldestKey)
                evictions++
            }
        }
    }

    fun clear() {
        lock.withLock {
            entries.clear()
        }
    }

    companion object {
        const val DEFAULT_MAX_ENTRIES: Int = 256
    }
}

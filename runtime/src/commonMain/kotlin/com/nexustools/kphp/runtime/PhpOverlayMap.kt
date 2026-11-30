package com.nexustools.kphp.runtime

/**
 * Copy-on-write per-request mutable overlay backed by a shared read-only engine [base] map.
 * Constructing an overlay performs zero entry copies; mutations allocate a local map lazily.
 */
class PhpOverlayMap<K, V>(
    private val base: Map<K, V>
) : AbstractMutableMap<K, V>() {
    private var overlay: LinkedHashMap<K, V>? = null
    private var tombstones: HashSet<K>? = null
    private var baseCleared: Boolean = false

    override val size: Int
        get() {
            val ov = overlay
            if (baseCleared) return ov?.size ?: 0
            val ts = tombstones
            if (ov == null && ts == null) return base.size
            var count = base.size - (ts?.size ?: 0)
            if (ov != null) {
                for (k in ov.keys) {
                    if (!base.containsKey(k)) count++
                }
            }
            return count
        }

    override fun isEmpty(): Boolean = size == 0

    override fun containsKey(key: K): Boolean {
        val ov = overlay
        if (ov != null && ov.containsKey(key)) return true
        if (baseCleared) return false
        if (tombstones?.contains(key) == true) return false
        return base.containsKey(key)
    }

    override operator fun get(key: K): V? {
        val ov = overlay
        if (ov != null && ov.containsKey(key)) return ov[key]
        if (baseCleared) return null
        if (tombstones?.contains(key) == true) return null
        return base[key]
    }

    override fun put(key: K, value: V): V? {
        val prev = get(key)
        tombstones?.remove(key)
        val map = overlay ?: LinkedHashMap<K, V>(4).also { overlay = it }
        map[key] = value
        return prev
    }

    override fun remove(key: K): V? {
        val ov = overlay
        val hadInOverlay = ov != null && ov.containsKey(key)
        val oldFromOverlay = if (hadInOverlay) ov!!.remove(key) else null
        val inBase = !baseCleared && base.containsKey(key) && tombstones?.contains(key) != true
        if (!hadInOverlay && !inBase) return null
        val prev = if (hadInOverlay) oldFromOverlay else base[key]
        if (!baseCleared && base.containsKey(key)) {
            val ts = tombstones ?: HashSet<K>(4).also { tombstones = it }
            ts.add(key)
        }
        return prev
    }

    override fun clear() {
        overlay?.clear()
        tombstones?.clear()
        baseCleared = true
    }

    /**
     * Returns only entries written directly into this request overlay.
     */
    fun localEntries(): Map<K, V> = overlay ?: emptyMap()

    /**
     * Returns true if [key] currently resolves unmodified from the shared [base] map.
     */
    fun isUnmodifiedBaseKey(key: K): Boolean {
        if (baseCleared) return false
        if (overlay?.containsKey(key) == true) return false
        if (tombstones?.contains(key) == true) return false
        return base.containsKey(key)
    }

    override val entries: MutableSet<MutableMap.MutableEntry<K, V>> = EntrySet()

    private inner class EntrySet : AbstractMutableSet<MutableMap.MutableEntry<K, V>>() {
        override val size: Int
            get() = this@PhpOverlayMap.size

        override fun clear() {
            this@PhpOverlayMap.clear()
        }

        override fun add(element: MutableMap.MutableEntry<K, V>): Boolean {
            val existed = this@PhpOverlayMap.containsKey(element.key)
            val old = this@PhpOverlayMap.put(element.key, element.value)
            return !existed || old != element.value
        }

        override fun iterator(): MutableIterator<MutableMap.MutableEntry<K, V>> = OverlayIterator()
    }

    private inner class OverlayEntry(
        override val key: K,
        private var currentValue: V
    ) : MutableMap.MutableEntry<K, V> {
        override val value: V
            get() = currentValue

        override fun setValue(newValue: V): V {
            val prev = currentValue
            currentValue = newValue
            this@PhpOverlayMap.put(key, newValue)
            return prev
        }
    }

    private inner class OverlayIterator : MutableIterator<MutableMap.MutableEntry<K, V>> {
        private val items: ArrayList<MutableMap.MutableEntry<K, V>> = ArrayList<MutableMap.MutableEntry<K, V>>(this@PhpOverlayMap.size).apply {
            val ov = overlay
            val ts = tombstones
            if (!baseCleared) {
                for ((k, v) in base) {
                    if (ts != null && ts.contains(k)) continue
                    val effective = if (ov != null && ov.containsKey(k)) ov[k] as V else v
                    add(OverlayEntry(k, effective))
                }
            }
            if (ov != null) {
                for ((k, v) in ov) {
                    if (baseCleared || !base.containsKey(k)) {
                        add(OverlayEntry(k, v))
                    }
                }
            }
        }
        private var cursor: Int = 0
        private var lastReturnedKey: K? = null
        private var canRemove: Boolean = false

        override fun hasNext(): Boolean = cursor < items.size

        override fun next(): MutableMap.MutableEntry<K, V> {
            val entry = items[cursor++]
            lastReturnedKey = entry.key
            canRemove = true
            return entry
        }

        override fun remove() {
            check(canRemove) { "next() must be called before remove()" }
            canRemove = false
            @Suppress("UNCHECKED_CAST")
            this@PhpOverlayMap.remove(lastReturnedKey as K)
        }
    }
}

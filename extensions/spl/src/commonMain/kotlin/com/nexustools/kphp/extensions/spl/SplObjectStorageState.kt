package com.nexustools.kphp.extensions.spl

import com.nexustools.kphp.runtime.PhpValue

/**
 * Backing state for `SplObjectStorage`, mapping object instances (by runtime `objectId`)
 * to arbitrary PHP data payloads in deterministic insertion order.
 */
class SplObjectStorageState {
    data class Slot(
        val obj: PhpValue.PhpObject,
        var data: PhpValue
    )

    private val entries: LinkedHashMap<Int, Slot> = LinkedHashMap()
    private var keysSnapshot: List<Int> = emptyList()
    private var cursor: Int = 0

    fun attach(obj: PhpValue.PhpObject, data: PhpValue = PhpValue.PhpNull) {
        entries[obj.objectId] = Slot(obj, data)
    }

    fun detach(obj: PhpValue.PhpObject) {
        entries.remove(obj.objectId)
    }

    fun contains(obj: PhpValue.PhpObject): Boolean = entries.containsKey(obj.objectId)

    fun getInfo(): PhpValue {
        val key = keysSnapshot.getOrNull(cursor) ?: return PhpValue.PhpNull
        return entries[key]?.data ?: PhpValue.PhpNull
    }

    fun setInfo(data: PhpValue) {
        val key = keysSnapshot.getOrNull(cursor) ?: return
        entries[key]?.data = data
    }

    fun getData(obj: PhpValue.PhpObject): PhpValue? = entries[obj.objectId]?.data

    fun count(): Int = entries.size

    fun addAll(other: SplObjectStorageState) {
        for ((id, slot) in other.entries) {
            entries[id] = Slot(slot.obj, slot.data)
        }
    }

    fun removeAll(other: SplObjectStorageState): Int {
        var removed = 0
        for (id in other.entries.keys) {
            if (entries.remove(id) != null) removed++
        }
        return removed
    }

    fun removeAllExcept(other: SplObjectStorageState): Int {
        val toRemove = entries.keys.filter { !other.entries.containsKey(it) }
        for (id in toRemove) entries.remove(id)
        return toRemove.size
    }

    fun getHash(obj: PhpValue.PhpObject): String {
        val hex = obj.objectId.toString(16).padStart(16, '0')
        return "00000000$hex" + "00000000"
    }

    fun rewind() {
        keysSnapshot = entries.keys.toList()
        cursor = 0
    }

    fun valid(): Boolean = cursor in keysSnapshot.indices && entries.containsKey(keysSnapshot[cursor])

    fun current(): PhpValue = keysSnapshot.getOrNull(cursor)?.let { entries[it]?.obj } ?: PhpValue.PhpNull

    fun key(): Int = cursor

    fun next() {
        cursor++
    }
}

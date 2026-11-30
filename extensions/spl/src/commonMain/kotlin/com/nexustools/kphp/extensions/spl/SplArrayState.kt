package com.nexustools.kphp.extensions.spl

import com.nexustools.kphp.runtime.PhpContext
import com.nexustools.kphp.runtime.PhpReference
import com.nexustools.kphp.runtime.PhpValue
import com.nexustools.kphp.runtime.PhpLiteralCell

/**
 * Backing state for `ArrayObject`, `ArrayIterator`, `RecursiveArrayIterator`, and `SplFixedArray`.
 */
class SplArrayState(
    var storage: PhpValue.PhpArray = PhpValue.PhpArray(),
    var flags: Int = 0,
    var iteratorClass: String = "ArrayIterator",
    val isFixedArray: Boolean = false,
    var fixedSize: Int = 0
) {
    companion object {
        const val STD_PROP_LIST = 1
        const val ARRAY_AS_PROPS = 2
    }

    private var keysSnapshot: List<PhpValue.PhpArray.Key> = storage.keys()
    private var cursor: Int = 0

    init {
        if (isFixedArray && fixedSize > 0 && storage.size == 0) {
            for (i in 0 until fixedSize) {
                storage[i.toLong()] = PhpValue.PhpNull
            }
            keysSnapshot = storage.keys()
        }
    }

    fun setFixedLength(newSize: Int) {
        if (newSize < 0) throw IllegalArgumentException("Fixed array size must be non-negative")
        val next = PhpValue.PhpArray()
        for (i in 0 until newSize) {
            val v = storage.get(i.toLong()) ?: PhpValue.PhpNull
            next[i.toLong()] = v
        }
        storage = next
        fixedSize = newSize
        rewind()
    }

    fun count(): Int = if (isFixedArray) fixedSize else storage.size

    fun rewind() {
        keysSnapshot = storage.keys()
        cursor = 0
    }

    fun seek(position: Int) {
        keysSnapshot = storage.keys()
        if (position < 0 || position >= keysSnapshot.size) {
            throw IndexOutOfBoundsException("Seek position $position is out of range")
        }
        cursor = position
    }

    fun valid(): Boolean = cursor in keysSnapshot.indices

    fun current(): PhpValue {
        val k = keysSnapshot.getOrNull(cursor) ?: return PhpValue.PhpNull
        return storage.get(k) ?: PhpValue.PhpNull
    }

    fun key(): PhpValue {
        val k = keysSnapshot.getOrNull(cursor) ?: return PhpValue.PhpNull
        return when (k) {
            is PhpValue.PhpArray.IntKey -> PhpValue.PhpInt(k.value)
            is PhpValue.PhpArray.StrKey -> PhpValue.PhpString.fromString(k.value)
        }
    }

    fun next() {
        cursor++
    }

    fun offsetExists(key: PhpValue): Boolean = storage.containsKey(key)

    fun offsetGet(key: PhpValue): PhpValue {
        return when (key) {
            is PhpValue.PhpInt -> storage.get(key.value) ?: PhpValue.PhpNull
            else -> storage.get(key.toPhpString()) ?: PhpValue.PhpNull
        }
    }

    fun offsetSet(key: PhpValue?, value: PhpValue) {
        if (key == null || key is PhpValue.PhpNull) {
            if (isFixedArray) throw IndexOutOfBoundsException("Index invalid or out of range")
            storage.append(value)
        } else if (key is PhpValue.PhpInt) {
            if (isFixedArray && (key.value < 0 || key.value >= fixedSize)) {
                throw IndexOutOfBoundsException("Index invalid or out of range")
            }
            storage[key.value] = value
        } else {
            val s = key.toPhpString()
            if (isFixedArray) {
                val idx = s.toLongOrNull()
                if (idx == null || idx < 0 || idx >= fixedSize) {
                    throw IndexOutOfBoundsException("Index invalid or out of range")
                }
                storage[idx] = value
            } else {
                storage[s] = value
            }
        }
    }

    fun offsetUnset(key: PhpValue) {
        if (isFixedArray) {
            val idx = key.toPhpInt()
            if (idx in 0 until fixedSize) storage[idx] = PhpValue.PhpNull
            return
        }
        when (key) {
            is PhpValue.PhpInt -> storage.remove(PhpValue.PhpArray.IntKey(key.value))
            else -> storage.remove(PhpValue.PhpArray.StrKey(key.toPhpString()))
        }
    }

    fun asort(ctx: PhpContext) {
        val sorted = storage.entriesList().sortedWith { a, b ->
            compareValues(a.second.toPhpString(ctx), b.second.toPhpString(ctx))
        }
        rebuildFromEntries(sorted)
    }

    fun ksort() {
        val sorted = storage.entriesList().sortedWith { a, b ->
            compareValues(a.first.toString(), b.first.toString())
        }
        rebuildFromEntries(sorted)
    }

    fun uasort(ctx: PhpContext, callback: PhpValue) {
        val sorted = storage.entriesList().sortedWith { a, b ->
            ctx.callCallable(callback, listOf<PhpReference>(PhpLiteralCell(a.second), PhpLiteralCell(b.second)))
                .toPhpInt().toInt()
        }
        rebuildFromEntries(sorted)
    }

    fun uksort(ctx: PhpContext, callback: PhpValue) {
        val sorted = storage.entriesList().sortedWith { a, b ->
            val ka = when (val k = a.first) {
                is PhpValue.PhpArray.IntKey -> PhpValue.PhpInt(k.value)
                is PhpValue.PhpArray.StrKey -> PhpValue.PhpString.fromString(k.value)
            }
            val kb = when (val k = b.first) {
                is PhpValue.PhpArray.IntKey -> PhpValue.PhpInt(k.value)
                is PhpValue.PhpArray.StrKey -> PhpValue.PhpString.fromString(k.value)
            }
            ctx.callCallable(callback, listOf<PhpReference>(PhpLiteralCell(ka), PhpLiteralCell(kb)))
                .toPhpInt().toInt()
        }
        rebuildFromEntries(sorted)
    }

    fun natsort(ctx: PhpContext, caseInsensitive: Boolean) {
        val sorted = storage.entriesList().sortedWith { a, b ->
            val sa = a.second.toPhpString(ctx).let { if (caseInsensitive) it.lowercase() else it }
            val sb = b.second.toPhpString(ctx).let { if (caseInsensitive) it.lowercase() else it }
            naturalCompare(sa, sb)
        }
        rebuildFromEntries(sorted)
    }

    private fun rebuildFromEntries(entries: List<Pair<PhpValue.PhpArray.Key, PhpValue>>) {
        val next = PhpValue.PhpArray()
        for ((k, v) in entries) {
            next[k] = v
        }
        storage = next
        rewind()
    }

    private fun naturalCompare(a: String, b: String): Int {
        var ia = 0
        var ib = 0
        while (ia < a.length && ib < b.length) {
            val ca = a[ia]
            val cb = b[ib]
            if (ca.isDigit() && cb.isDigit()) {
                var ea = ia
                while (ea < a.length && a[ea].isDigit()) ea++
                var eb = ib
                while (eb < b.length && b[eb].isDigit()) eb++
                val na = a.substring(ia, ea).toLongOrNull() ?: 0L
                val nb = b.substring(ib, eb).toLongOrNull() ?: 0L
                if (na != nb) return na.compareTo(nb)
                ia = ea
                ib = eb
            } else {
                if (ca != cb) return ca.compareTo(cb)
                ia++
                ib++
            }
        }
        return a.length.compareTo(b.length)
    }
}

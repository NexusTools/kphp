package com.nexustools.kphp.extensions.spl

import com.nexustools.kphp.runtime.PhpContext
import com.nexustools.kphp.runtime.PhpReference
import com.nexustools.kphp.runtime.PhpValue
import com.nexustools.kphp.runtime.PhpLiteralCell

/**
 * Backing state for SPL binary heap structures (`SplHeap`, `SplMinHeap`, `SplMaxHeap`, `SplPriorityQueue`).
 */
class SplHeapState(
    val kind: Kind
) {
    enum class Kind {
        MIN_HEAP,
        MAX_HEAP,
        USER_HEAP,
        PRIORITY_QUEUE
    }

    companion object {
        const val EXTR_DATA = 1
        const val EXTR_PRIORITY = 2
        const val EXTR_BOTH = 3
    }

    data class Entry(
        val value: PhpValue,
        val priority: PhpValue,
        val serial: Long
    )

    private val heap: MutableList<Entry> = mutableListOf()
    private var nextSerial: Long = 0L
    var extractFlags: Int = EXTR_DATA
    var isCorrupted: Boolean = false

    fun count(): Int = heap.size

    fun isEmpty(): Boolean = heap.isEmpty()

    fun insert(ctx: PhpContext, self: PhpValue.PhpObject?, value: PhpValue, priority: PhpValue = PhpValue.PhpNull) {
        val entry = Entry(value = value, priority = priority, serial = nextSerial++)
        heap.add(entry)
        siftUp(ctx, self, heap.lastIndex)
    }

    fun top(): PhpValue {
        if (heap.isEmpty()) throw IllegalStateException("Can't peek at an empty heap")
        return formatEntry(heap[0])
    }

    fun extract(ctx: PhpContext, self: PhpValue.PhpObject?): PhpValue {
        if (heap.isEmpty()) throw IllegalStateException("Can't extract from an empty heap")
        val topEntry = heap[0]
        val last = heap.removeAt(heap.lastIndex)
        if (heap.isNotEmpty()) {
            heap[0] = last
            siftDown(ctx, self, 0)
        }
        return formatEntry(topEntry)
    }

    fun formatEntry(entry: Entry): PhpValue {
        if (kind != Kind.PRIORITY_QUEUE) return entry.value
        return when (extractFlags) {
            EXTR_PRIORITY -> entry.priority
            EXTR_BOTH -> PhpValue.PhpArray().apply {
                set("data", entry.value)
                set("priority", entry.priority)
            }
            else -> entry.value
        }
    }

    fun recoverFromCorruption() {
        isCorrupted = false
    }

    private fun siftUp(ctx: PhpContext, self: PhpValue.PhpObject?, startIdx: Int) {
        var idx = startIdx
        while (idx > 0) {
            val parent = (idx - 1) / 2
            if (compareEntries(ctx, self, heap[idx], heap[parent]) > 0) {
                val tmp = heap[idx]
                heap[idx] = heap[parent]
                heap[parent] = tmp
                idx = parent
            } else {
                break
            }
        }
    }

    private fun siftDown(ctx: PhpContext, self: PhpValue.PhpObject?, startIdx: Int) {
        var idx = startIdx
        val n = heap.size
        while (true) {
            val left = 2 * idx + 1
            val right = left + 1
            var best = idx
            if (left < n && compareEntries(ctx, self, heap[left], heap[best]) > 0) {
                best = left
            }
            if (right < n && compareEntries(ctx, self, heap[right], heap[best]) > 0) {
                best = right
            }
            if (best == idx) break
            val tmp = heap[idx]
            heap[idx] = heap[best]
            heap[best] = tmp
            idx = best
        }
    }

    private fun compareEntries(ctx: PhpContext, self: PhpValue.PhpObject?, a: Entry, b: Entry): Int {
        val cmp = when (kind) {
            Kind.MAX_HEAP -> comparePhpValues(ctx, a.value, b.value)
            Kind.MIN_HEAP -> comparePhpValues(ctx, b.value, a.value)
            Kind.PRIORITY_QUEUE -> {
                val c = if (self != null && hasCustomCompare(self, "compare")) {
                    ctx.callMethod(
                        self,
                        "compare",
                        listOf<PhpReference>(PhpLiteralCell(a.priority), PhpLiteralCell(b.priority))
                    ).toPhpInt().toInt()
                } else {
                    comparePhpValues(ctx, a.priority, b.priority)
                }
                if (c != 0) c else b.serial.compareTo(a.serial)
            }
            Kind.USER_HEAP -> {
                if (self != null && hasCustomCompare(self, "compare")) {
                    ctx.callMethod(
                        self,
                        "compare",
                        listOf<PhpReference>(PhpLiteralCell(a.value), PhpLiteralCell(b.value))
                    ).toPhpInt().toInt()
                } else {
                    comparePhpValues(ctx, a.value, b.value)
                }
            }
        }
        return cmp
    }

    private fun hasCustomCompare(self: PhpValue.PhpObject, methodName: String): Boolean {
        val method = self.classMeta.methods[methodName] ?: return false
        val decl = method.declaringClassName
        return !method.isAbstract &&
            decl != "SplHeap" &&
            decl != "splheap" &&
            decl != "SplPriorityQueue" &&
            decl != "splpriorityqueue"
    }

    private fun comparePhpValues(ctx: PhpContext, a: PhpValue, b: PhpValue): Int {
        return when {
            (a is PhpValue.PhpInt || a is PhpValue.PhpFloat) && (b is PhpValue.PhpInt || b is PhpValue.PhpFloat) -> {
                a.toPhpFloat().compareTo(b.toPhpFloat())
            }
            else -> a.toPhpString(ctx).compareTo(b.toPhpString(ctx))
        }
    }
}

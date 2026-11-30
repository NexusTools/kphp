package com.nexustools.kphp.extensions.spl

import com.nexustools.kphp.runtime.PhpValue

/**
 * Backing state for SPL doubly-linked list structures (`SplDoublyLinkedList`, `SplStack`, `SplQueue`).
 */
class SplListState(
    var mode: Int = IT_MODE_FIFO or IT_MODE_KEEP
) {
    companion object {
        const val IT_MODE_LIFO = 2
        const val IT_MODE_FIFO = 0
        const val IT_MODE_DELETE = 1
        const val IT_MODE_KEEP = 0
    }

    val items: MutableList<PhpValue> = mutableListOf()
    var cursor: Int = 0

    fun isLifo(): Boolean = (mode and IT_MODE_LIFO) != 0

    fun isDelete(): Boolean = (mode and IT_MODE_DELETE) != 0

    fun push(value: PhpValue) {
        items.add(value)
    }

    fun pop(): PhpValue {
        if (items.isEmpty()) throw IllegalStateException("Can't pop from an empty datastructure")
        return items.removeAt(items.lastIndex)
    }

    fun shift(): PhpValue {
        if (items.isEmpty()) throw IllegalStateException("Can't shift from an empty datastructure")
        return items.removeAt(0)
    }

    fun unshift(value: PhpValue) {
        items.add(0, value)
    }

    fun bottom(): PhpValue {
        if (items.isEmpty()) throw IllegalStateException("Can't peek at an empty datastructure")
        return items.first()
    }

    fun top(): PhpValue {
        if (items.isEmpty()) throw IllegalStateException("Can't peek at an empty datastructure")
        return items.last()
    }

    fun add(index: Int, value: PhpValue) {
        if (index < 0 || index > items.size) {
            throw IndexOutOfBoundsException("Offset invalid or out of range")
        }
        items.add(index, value)
    }

    fun rewind() {
        cursor = if (isLifo()) items.lastIndex else 0
        if (isDelete() && valid()) {
            // Iteration in delete mode consumes on next(), starting at first element.
        }
    }

    fun valid(): Boolean = cursor in 0 until items.size

    fun current(): PhpValue = if (valid()) items[cursor] else PhpValue.PhpNull

    fun key(): Int = cursor

    fun next() {
        if (!valid()) return
        if (isDelete()) {
            items.removeAt(cursor)
            if (isLifo()) {
                cursor--
            }
            // In FIFO delete mode, elements shift left so cursor stays at the same index.
        } else {
            if (isLifo()) cursor-- else cursor++
        }
    }
}

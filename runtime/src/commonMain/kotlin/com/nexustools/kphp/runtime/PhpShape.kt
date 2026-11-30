@file:OptIn(kotlin.concurrent.atomics.ExperimentalAtomicApi::class)

package com.nexustools.kphp.runtime

import com.nexustools.knode.runtime.KNodePlatformLock
import kotlin.concurrent.atomics.AtomicInt

/**
 * Hidden-class shape descriptor mapping property names to dense slot indices for [PhpObject]
 * and [com.nexustools.jitdynamo.spi.DynamoPolymorphicIC] fast slot caching.
 */
class PhpShape private constructor(
    val shapeId: Int,
    val className: String,
    private val slotByName: LinkedHashMap<String, Int>,
    private val namesBySlot: List<String>
) {
    private val transitionLock = KNodePlatformLock()
    private val addTransitions = HashMap<String, PhpShape>()

    val slotCount: Int
        get() = namesBySlot.size

    val propertyNames: List<String>
        get() = namesBySlot

    fun resolveSlot(name: String): Int {
        val clean = if (name.startsWith('$')) name.substring(1) else name
        return slotByName[clean] ?: -1
    }

    fun slotName(slot: Int): String? =
        if (slot in namesBySlot.indices) namesBySlot[slot] else null

    fun transitionAdd(name: String): PhpShape {
        val clean = if (name.startsWith('$')) name.substring(1) else name
        slotByName[clean]?.let { return this }
        return transitionLock.withLock {
            addTransitions.getOrPut(clean) {
                val nextMap = LinkedHashMap(slotByName)
                nextMap[clean] = namesBySlot.size
                val nextList = namesBySlot + clean
                PhpShape(allocateShapeId(), className, nextMap, nextList)
            }
        }
    }

    companion object {
        private val nextShapeId = AtomicInt(1)

        private fun allocateShapeId(): Int = nextShapeId.fetchAndAdd(1)

        fun createRoot(className: String, declaredProperties: Iterable<String>): PhpShape {
            val map = LinkedHashMap<String, Int>()
            val list = mutableListOf<String>()
            for (raw in declaredProperties) {
                val clean = if (raw.startsWith('$')) raw.substring(1) else raw
                if (!map.containsKey(clean)) {
                    map[clean] = list.size
                    list.add(clean)
                }
            }
            return PhpShape(allocateShapeId(), className, map, list)
        }
    }
}

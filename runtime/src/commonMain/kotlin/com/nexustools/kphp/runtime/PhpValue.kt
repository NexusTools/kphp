@file:OptIn(kotlin.concurrent.atomics.ExperimentalAtomicApi::class)

package com.nexustools.kphp.runtime

import com.nexustools.jitdynamo.spi.DynamoCallable
import com.nexustools.jitdynamo.spi.DynamoForeignValue
import com.nexustools.jitdynamo.spi.DynamoShapeObject
import kotlin.concurrent.atomics.AtomicInt
import kotlin.concurrent.atomics.AtomicLong
import kotlin.coroutines.Continuation
import kotlin.coroutines.CoroutineContext
import kotlin.coroutines.EmptyCoroutineContext
import kotlin.coroutines.createCoroutine
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException
import kotlin.coroutines.suspendCoroutine
import kotlin.math.truncate

/**
 * Complete PHP 8.5 runtime value hierarchy implementing [DynamoForeignValue] for zero-copy
 * cross-runtime interchange, supporting binary-safe strings, dual-mode packed/map COW arrays,
 * [DynamoShapeObject]-backed objects for 4-way PIC slot access, resources, [DynamoCallable]
 * closures, coroutine-backed generators & fibers, and enum cases.
 */
sealed class PhpValue : DynamoForeignValue {
    override val foreignLanguageTag: String
        get() = "php"

    override fun unwrapPrimitiveOrNull(): Any? = null

    override fun asForeignBool(): Boolean? = null

    override fun asForeignLong(): Long? = null

    override fun asForeignDouble(): Double? = null

    override fun asForeignString(): String? = null

    data object PhpNull : PhpValue() {
        override fun toString(): String = "null"
    }

    data class PhpBool(val value: Boolean) : PhpValue() {
        override fun unwrapPrimitiveOrNull(): Any = value

        override fun asForeignBool(): Boolean = value

        companion object {
            val TRUE: PhpBool = PhpBool(true)
            val FALSE: PhpBool = PhpBool(false)

            fun of(value: Boolean): PhpBool = if (value) TRUE else FALSE
        }

        override fun toString(): String = if (value) "true" else "false"
    }

    data class PhpInt(val value: Long) : PhpValue() {
        override fun unwrapPrimitiveOrNull(): Any = value

        override fun asForeignLong(): Long = value

        override fun toString(): String = value.toString()

        companion object {
            const val CACHE_MIN: Long = -256L
            const val CACHE_MAX: Long = 4096L

            private val CACHE: Array<PhpInt> = Array((CACHE_MAX - CACHE_MIN + 1L).toInt()) { idx ->
                PhpInt(CACHE_MIN + idx.toLong())
            }

            val ZERO: PhpInt = CACHE[(0L - CACHE_MIN).toInt()]
            val ONE: PhpInt = CACHE[(1L - CACHE_MIN).toInt()]

            fun of(value: Long): PhpInt =
                if (value in CACHE_MIN..CACHE_MAX) CACHE[(value - CACHE_MIN).toInt()] else PhpInt(value)

            fun of(value: Int): PhpInt = of(value.toLong())
        }
    }

    data class PhpFloat(val value: Double) : PhpValue() {
        override fun unwrapPrimitiveOrNull(): Any = value

        override fun asForeignDouble(): Double = value

        override fun toString(): String = formatPhpFloat(value)
    }

    /**
     * Binary-safe PHP string backed by an immutable byte buffer with cached UTF-8 string view,
     * cached hash code, fast numeric-prefix guard, and precompiled pool factory.
     */
    class PhpString private constructor(
        private val bytes: ByteArray,
        private var cachedUtf8: String?,
        private var cachedHashCode: Int = 0,
        private var hasCachedHash: Boolean = false,
        private var numericPrefixState: Byte = -1,
        private var strictNumericState: Byte = -1,
        private var cachedStrictDouble: Double = 0.0
    ) : PhpValue() {
        val byteLength: Int
            get() = bytes.size

        val isNumericPrefix: Boolean
            get() {
                val st = numericPrefixState
                if (st >= 0) return st == 1.toByte()
                val res = computeNumericPrefixBytes(bytes)
                numericPrefixState = if (res) 1 else 0
                return res
            }

        fun isEmpty(): Boolean = bytes.isEmpty()

        fun getByte(index: Int): Int = bytes[index].toInt() and 0xFF

        fun asBytes(): ByteArray = bytes.copyOf()

        fun rawBytesUnsafe(): ByteArray = bytes

        internal fun unsafeBytes(): ByteArray = bytes

        fun asUtf8String(): String {
            var s = cachedUtf8
            if (s == null) {
                s = bytes.decodeToString()
                cachedUtf8 = s
            }
            return s
        }

        override fun unwrapPrimitiveOrNull(): Any = asUtf8String()

        override fun asForeignString(): String = asUtf8String()

        override fun asForeignBytes(): ByteArray = bytes

        fun asBinaryString(): String = buildString(bytes.size) {
            for (b in bytes) {
                append((b.toInt() and 0xFF).toChar())
            }
        }

        fun sliceBytes(start: Int, endExclusive: Int): PhpString {
            val s = start.coerceIn(0, bytes.size)
            val e = endExclusive.coerceIn(s, bytes.size)
            if (s == 0 && e == bytes.size) return this
            if (s == e) return EMPTY
            return fromPreencodedBytes(bytes.copyOfRange(s, e), utf8String = null, precomputeMetadata = false)
        }

        fun isNumericStrict(): Boolean = parseStrictNumericDouble() != null

        fun parseStrictNumericDouble(): Double? {
            val st = strictNumericState
            if (st == 0.toByte()) return null
            if (st == 1.toByte()) return cachedStrictDouble
            if (!isNumericPrefix) {
                strictNumericState = 0
                return null
            }
            val parsed = parseStrictNumeric(asUtf8String())
            if (parsed == null) {
                strictNumericState = 0
                return null
            }
            cachedStrictDouble = parsed
            strictNumericState = 1
            return parsed
        }

        fun parseLeadingDouble(): Double {
            if (!isNumericPrefix) return 0.0
            return parseLeadingPhpDouble(asUtf8String())
        }

        fun parseLeadingLong(): Long {
            if (!isNumericPrefix) return 0L
            val s = asUtf8String().trimStart()
            if (s.isEmpty()) return 0L
            val d = parseLeadingPhpDouble(s)
            if (d.isNaN() || d.isInfinite()) return 0L
            return d.toLong()
        }

        override fun equals(other: Any?): Boolean {
            if (this === other) return true
            if (other !is PhpString) return false
            if (bytes.size != other.bytes.size) return false
            if (hasCachedHash && other.hasCachedHash && cachedHashCode != other.cachedHashCode) return false
            return bytes.contentEquals(other.bytes)
        }

        override fun hashCode(): Int {
            if (!hasCachedHash) {
                cachedHashCode = bytes.contentHashCode()
                hasCachedHash = true
            }
            return cachedHashCode
        }

        override fun toString(): String = asUtf8String()

        companion object {
            val EMPTY: PhpString = PhpString(
                bytes = ByteArray(0),
                cachedUtf8 = "",
                cachedHashCode = 1,
                hasCachedHash = true,
                numericPrefixState = 0,
                strictNumericState = 0
            )

            fun fromString(text: String): PhpString =
                if (text.isEmpty()) EMPTY else PhpString(text.encodeToByteArray(), text)

            fun fromBytes(bytes: ByteArray): PhpString =
                if (bytes.isEmpty()) EMPTY else PhpString(bytes.copyOf(), null)

            /**
             * Wraps pre-encoded immutable UTF-8/binary [bytes] directly without defensive copying,
             * optionally precomputing hash and numeric metadata at module load time.
             */
            fun fromPreencodedBytes(
                bytes: ByteArray,
                utf8String: String? = null,
                precomputeMetadata: Boolean = true
            ): PhpString {
                if (bytes.isEmpty()) return EMPTY
                if (!precomputeMetadata) {
                    return PhpString(bytes, utf8String)
                }
                val hash = bytes.contentHashCode()
                val hasNumPrefix = computeNumericPrefixBytes(bytes)
                val strictVal = if (hasNumPrefix) parseStrictNumeric(utf8String ?: bytes.decodeToString()) else null
                return PhpString(
                    bytes = bytes,
                    cachedUtf8 = utf8String,
                    cachedHashCode = hash,
                    hasCachedHash = true,
                    numericPrefixState = if (hasNumPrefix) 1 else 0,
                    strictNumericState = if (strictVal != null) 1 else 0,
                    cachedStrictDouble = strictVal ?: 0.0
                )
            }

            fun fromBinaryString(binary: String): PhpString {
                if (binary.isEmpty()) return EMPTY
                val arr = ByteArray(binary.length) { i -> (binary[i].code and 0xFF).toByte() }
                return PhpString(arr, null)
            }

            private fun computeNumericPrefixBytes(bytes: ByteArray): Boolean {
                var i = 0
                val n = bytes.size
                while (i < n) {
                    val b = bytes[i].toInt() and 0xFF
                    if (b == ' '.code || b == '\t'.code || b == '\n'.code || b == '\r'.code || b == 0x0B || b == 0x0C) {
                        i++
                    } else {
                        break
                    }
                }
                if (i >= n) return false
                var b = bytes[i].toInt() and 0xFF
                if (b == '+'.code || b == '-'.code) {
                    i++
                    if (i >= n) return false
                    b = bytes[i].toInt() and 0xFF
                }
                if (b in '0'.code..'9'.code) return true
                if (b == '.'.code && i + 1 < n) {
                    val next = bytes[i + 1].toInt() and 0xFF
                    return next in '0'.code..'9'.code
                }
                return false
            }
        }
    }

    /**
     * Dual-mode PHP array:
     * - **Packed mode**: dense `Array<PhpValue?>` vector for `0..N-1` lists with O(1) append,
     *   O(1) cursor navigation, O(1) `popLast`, and zero-copy `foreach`.
     * - **Map mode**: ordered `LinkedHashMap<Key, Entry>` automatically promoted on sparse
     *   integer keys, string keys, or out-of-order removals.
     * Supports shallow Copy-On-Write (COW) sharing and [fromTemplate] constant-array templates.
     */
    class PhpArray private constructor(
        private var storage: ArrayStorage
    ) : PhpValue() {
        sealed interface Key

        data class IntKey(val value: Long) : Key {
            override fun toString(): String = value.toString()
        }

        data class StrKey(val value: String) : Key {
            override fun toString(): String = value
        }

        class Entry(
            val key: Key,
            var value: PhpValue,
            var refCell: PhpReference? = null
        )

        private class ArrayStorage(
            var packed: Array<PhpValue?>? = null,
            var packedRefs: Array<PhpReference?>? = null,
            var packedSize: Int = 0,
            var map: LinkedHashMap<Key, Entry>? = null,
            var mapOrder: ArrayList<Entry>? = null,
            var nextIntKey: Long = 0L,
            val refCount: AtomicInt = AtomicInt(1),
            var pointerIndex: Int = 0,
            val isImmutableTemplate: Boolean = false
        ) {
            val isPacked: Boolean
                get() = map == null
        }

        constructor() : this(ArrayStorage())

        constructor(initialCapacity: Int) : this(
            ArrayStorage(packed = if (initialCapacity > 0) arrayOfNulls(initialCapacity) else null)
        )

        val size: Int
            get() {
                val s = storage
                val m = s.map
                return m?.size ?: s.packedSize
            }

        val isPackedMode: Boolean
            get() = storage.isPacked

        val isShared: Boolean
            get() = storage.isImmutableTemplate || storage.refCount.load() > 1

        val currentRefCount: Int
            get() = storage.refCount.load()

        val storageToken: Any
            get() = storage

        var pointerIndex: Int
            get() = storage.pointerIndex
            set(value) {
                if (storage.isImmutableTemplate) {
                    ensureUnique()
                }
                storage.pointerIndex = value
            }

        var nextIntKey: Long
            get() = storage.nextIntKey
            set(value) {
                ensureUnique()
                storage.nextIntKey = value
            }

        fun isEmpty(): Boolean = size == 0

        fun isNotEmpty(): Boolean = size > 0

        fun isList(): Boolean {
            val s = storage
            val m = s.map ?: return true
            var expected = 0L
            for (k in m.keys) {
                if (k !is IntKey || k.value != expected) return false
                expected++
            }
            return true
        }

        /**
         * Returns a shallow COW handle sharing the underlying storage until either handle mutates.
         */
        fun share(): PhpArray {
            if (!storage.isImmutableTemplate) {
                storage.refCount.fetchAndAdd(1)
            }
            return PhpArray(storage)
        }

        /**
         * Marks this array's storage as shared immutable template storage so callers via [fromTemplate]
         * share without copying or atomic refCount contention until mutated.
         */
        fun asTemplate(): PhpArray {
            val cur = storage
            if (cur.isImmutableTemplate) return this
            ensureUnique()
            val s = storage
            val order = s.map?.let { m -> s.mapOrder ?: ArrayList(m.values) }
            storage = ArrayStorage(
                packed = s.packed,
                packedRefs = s.packedRefs,
                packedSize = s.packedSize,
                map = s.map,
                mapOrder = order,
                nextIntKey = s.nextIntKey,
                refCount = AtomicInt(1),
                pointerIndex = s.pointerIndex,
                isImmutableTemplate = true
            )
            return this
        }

        /**
         * Forces an independent deep-cloned array copy (used for `clone` or detached snapshots).
         */
        fun copyDetached(): PhpArray {
            val s = storage
            val m = s.map
            if (m == null) {
                val n = s.packedSize
                val newPacked = if (n > 0) {
                    val p = s.packed!!
                    val refs = s.packedRefs
                    Array<PhpValue?>(p.size) { idx ->
                        if (idx < n) {
                            val resolved = refs?.get(idx)?.get() ?: p[idx] ?: PhpNull
                            if (resolved is PhpArray) resolved.share() else resolved
                        } else {
                            null
                        }
                    }
                } else null
                return PhpArray(
                    ArrayStorage(
                        packed = newPacked,
                        packedRefs = null,
                        packedSize = n,
                        map = null,
                        nextIntKey = s.nextIntKey,
                        refCount = AtomicInt(1),
                        pointerIndex = 0
                    )
                )
            }
            val newMap = LinkedHashMap<Key, Entry>(m.size)
            for ((k, e) in m) {
                val resolved = e.refCell?.get() ?: e.value
                val copiedVal = if (resolved is PhpArray) resolved.share() else resolved
                newMap[k] = Entry(k, copiedVal, null)
            }
            return PhpArray(
                ArrayStorage(
                    map = newMap,
                    nextIntKey = s.nextIntKey,
                    refCount = AtomicInt(1),
                    pointerIndex = 0
                )
            )
        }

        private fun ensureUnique() {
            val old = storage
            if (!old.isImmutableTemplate) {
                if (old.refCount.load() <= 1) return
                old.refCount.fetchAndAdd(-1)
            }
            val oldMap = old.map
            if (oldMap == null) {
                val n = old.packedSize
                val oldPacked = old.packed
                val newPacked = if (oldPacked != null) {
                    Array<PhpValue?>(oldPacked.size) { idx ->
                        if (idx < n) {
                            val v = oldPacked[idx]
                            if (v is PhpArray) v.share() else v
                        } else {
                            null
                        }
                    }
                } else null
                val newRefs = old.packedRefs?.copyOf()
                storage = ArrayStorage(
                    packed = newPacked,
                    packedRefs = newRefs,
                    packedSize = n,
                    map = null,
                    nextIntKey = old.nextIntKey,
                    refCount = AtomicInt(1),
                    pointerIndex = old.pointerIndex
                )
            } else {
                val clonedMap = LinkedHashMap<Key, Entry>(oldMap.size)
                for ((k, entry) in oldMap) {
                    val v = entry.value
                    val copiedVal = if (v is PhpArray) v.share() else v
                    clonedMap[k] = Entry(k, copiedVal, entry.refCell)
                }
                storage = ArrayStorage(
                    map = clonedMap,
                    nextIntKey = old.nextIntKey,
                    refCount = AtomicInt(1),
                    pointerIndex = old.pointerIndex
                )
            }
        }

        private fun ensurePackedCapacity(minCapacity: Int) {
            val s = storage
            val cur = s.packed
            if (cur == null) {
                val cap = maxOf(8, minCapacity)
                s.packed = arrayOfNulls(cap)
                return
            }
            if (minCapacity <= cur.size) return
            val newCap = maxOf(minCapacity, cur.size * 2)
            s.packed = cur.copyOf(newCap)
            s.packedRefs?.let { s.packedRefs = it.copyOf(newCap) }
        }

        private fun promoteToMap(): LinkedHashMap<Key, Entry> {
            val s = storage
            s.map?.let { return it }
            val n = s.packedSize
            val m = LinkedHashMap<Key, Entry>(maxOf(8, n * 2))
            val p = s.packed
            val refs = s.packedRefs
            if (p != null) {
                for (i in 0 until n) {
                    val k = IntKey(i.toLong())
                    val v = p[i] ?: PhpNull
                    m[k] = Entry(k, v, refs?.get(i))
                }
            }
            s.map = m
            s.packed = null
            s.packedRefs = null
            s.packedSize = 0
            return m
        }

        fun containsKey(key: Key): Boolean {
            val s = storage
            val m = s.map
            if (m != null) return m.containsKey(key)
            return key is IntKey && key.value >= 0L && key.value < s.packedSize.toLong()
        }

        fun containsKey(key: PhpValue): Boolean {
            val norm = normalizeKey(key) ?: return false
            return containsKey(norm)
        }

        operator fun get(key: Key): PhpValue? {
            val s = storage
            val m = s.map
            if (m != null) {
                val entry = m[key] ?: return null
                return entry.refCell?.get() ?: entry.value
            }
            if (key !is IntKey) return null
            val idx = key.value
            if (idx < 0L || idx >= s.packedSize.toLong()) return null
            val i = idx.toInt()
            val ref = s.packedRefs?.get(i)
            return if (ref != null) ref.get() else s.packed!![i]
        }

        operator fun get(index: Long): PhpValue? {
            val s = storage
            val m = s.map
            if (m == null) {
                if (index < 0L || index >= s.packedSize.toLong()) return null
                val i = index.toInt()
                val ref = s.packedRefs?.get(i)
                return if (ref != null) ref.get() else s.packed!![i]
            }
            val entry = m[IntKey(index)] ?: return null
            return entry.refCell?.get() ?: entry.value
        }

        operator fun get(index: Int): PhpValue? = get(index.toLong())

        operator fun get(key: String): PhpValue? = get(normalizeStringKey(key))

        fun getByPhpKey(key: PhpValue): PhpValue? {
            if (key is PhpInt) return get(key.value)
            val norm = normalizeKey(key) ?: return null
            return get(norm)
        }

        fun getOrCreateRef(key: Key): PhpReference {
            ensureUnique()
            val s = storage
            if (s.isPacked && key is IntKey && key.value >= 0L && key.value < s.packedSize.toLong()) {
                val i = key.value.toInt()
                val refs = s.packedRefs ?: arrayOfNulls<PhpReference?>(s.packed!!.size).also { s.packedRefs = it }
                refs[i]?.let { return it }
                val cell = PhpVariableCell(s.packed!![i] ?: PhpNull)
                refs[i] = cell
                return cell
            }
            val m = promoteToMap()
            val existing = m[key]
            if (existing != null) {
                val existingRef = existing.refCell
                if (existingRef != null) return existingRef
                val cell = PhpVariableCell(existing.value)
                existing.refCell = cell
                return cell
            }
            val cell = PhpVariableCell(PhpNull)
            if (key is IntKey && key.value >= s.nextIntKey) {
                s.nextIntKey = key.value + 1L
            }
            val newEntry = Entry(key, PhpNull, cell)
            m[key] = newEntry
            s.mapOrder?.add(newEntry)
            return cell
        }

        operator fun set(key: Key, value: PhpValue) {
            if (key is IntKey) {
                set(key.value, value)
                return
            }
            ensureUnique()
            val s = storage
            val stored = if (value is PhpArray) value.share() else value
            val m = promoteToMap()
            val existing = m[key]
            if (existing != null) {
                val cell = existing.refCell
                if (cell != null) {
                    cell.set(stored)
                } else {
                    existing.value = stored
                }
            } else {
                val newEntry = Entry(key, stored, null)
                m[key] = newEntry
                s.mapOrder?.add(newEntry)
            }
        }

        operator fun set(index: Long, value: PhpValue) {
            ensureUnique()
            val s = storage
            val stored = if (value is PhpArray) value.share() else value
            if (s.isPacked) {
                val n = s.packedSize
                if (index in 0L until n.toLong()) {
                    val i = index.toInt()
                    val cell = s.packedRefs?.get(i)
                    if (cell != null) cell.set(stored) else s.packed!![i] = stored
                    return
                }
                if (index == n.toLong() && s.nextIntKey == n.toLong()) {
                    ensurePackedCapacity(n + 1)
                    s.packed!![n] = stored
                    s.packedSize = n + 1
                    s.nextIntKey = (n + 1).toLong()
                    return
                }
            }
            val m = promoteToMap()
            val key = IntKey(index)
            val existing = m[key]
            if (existing != null) {
                val cell = existing.refCell
                if (cell != null) {
                    cell.set(stored)
                } else {
                    existing.value = stored
                }
            } else {
                val newEntry = Entry(key, stored, null)
                m[key] = newEntry
                s.mapOrder?.add(newEntry)
            }
            if (index >= s.nextIntKey) {
                s.nextIntKey = index + 1L
            }
        }

        operator fun set(index: Int, value: PhpValue) {
            set(index.toLong(), value)
        }

        operator fun set(key: String, value: PhpValue) {
            set(normalizeStringKey(key), value)
        }

        fun setRef(key: Key, ref: PhpReference) {
            ensureUnique()
            val s = storage
            val currentVal = ref.get()
            if (s.isPacked && key is IntKey && key.value >= 0L && key.value <= s.packedSize.toLong() &&
                (key.value < s.packedSize.toLong() || s.nextIntKey == s.packedSize.toLong())
            ) {
                val i = key.value.toInt()
                if (i == s.packedSize) {
                    ensurePackedCapacity(i + 1)
                    s.packedSize = i + 1
                    s.nextIntKey = (i + 1).toLong()
                }
                s.packed!![i] = currentVal
                val refs = s.packedRefs ?: arrayOfNulls<PhpReference?>(s.packed!!.size).also { s.packedRefs = it }
                refs[i] = ref
                return
            }
            val m = promoteToMap()
            val existing = m[key]
            if (existing != null) {
                existing.value = currentVal
                existing.refCell = ref
            } else {
                val newEntry = Entry(key, currentVal, ref)
                m[key] = newEntry
                s.mapOrder?.add(newEntry)
            }
            if (key is IntKey && key.value >= s.nextIntKey) {
                s.nextIntKey = key.value + 1L
            }
        }

        fun append(value: PhpValue): Key {
            ensureUnique()
            val s = storage
            val stored = if (value is PhpArray) value.share() else value
            if (s.isPacked && s.nextIntKey == s.packedSize.toLong()) {
                val idx = s.packedSize
                ensurePackedCapacity(idx + 1)
                s.packed!![idx] = stored
                s.packedSize = idx + 1
                s.nextIntKey = (idx + 1).toLong()
                return IntKey(idx.toLong())
            }
            val m = promoteToMap()
            val key = IntKey(s.nextIntKey)
            s.nextIntKey++
            val newEntry = Entry(key, stored, null)
            m[key] = newEntry
            s.mapOrder?.add(newEntry)
            return key
        }

        fun appendRef(ref: PhpReference): Key {
            ensureUnique()
            val s = storage
            if (s.isPacked && s.nextIntKey == s.packedSize.toLong()) {
                val idx = s.packedSize
                ensurePackedCapacity(idx + 1)
                s.packed!![idx] = ref.get()
                val refs = s.packedRefs ?: arrayOfNulls<PhpReference?>(s.packed!!.size).also { s.packedRefs = it }
                refs[idx] = ref
                s.packedSize = idx + 1
                s.nextIntKey = (idx + 1).toLong()
                return IntKey(idx.toLong())
            }
            val m = promoteToMap()
            val key = IntKey(s.nextIntKey)
            s.nextIntKey++
            val newEntry = Entry(key, ref.get(), ref)
            m[key] = newEntry
            s.mapOrder?.add(newEntry)
            return key
        }

        internal fun getOrPutNestedArray(key: Key): PhpArray {
            ensureUnique()
            val s = storage
            if (s.isPacked && key is IntKey && key.value >= 0L && key.value <= s.packedSize.toLong() &&
                (key.value < s.packedSize.toLong() || s.nextIntKey == s.packedSize.toLong())
            ) {
                val i = key.value.toInt()
                if (i < s.packedSize) {
                    val ref = s.packedRefs?.get(i)
                    val curVal = ref?.get() ?: s.packed!![i]
                    if (curVal is PhpArray) return curVal
                    val created = PhpArray()
                    if (ref != null) {
                        ref.set(created)
                        return ref.get() as PhpArray
                    }
                    s.packed!![i] = created
                    return created
                } else {
                    val created = PhpArray()
                    ensurePackedCapacity(i + 1)
                    s.packed!![i] = created
                    s.packedSize = i + 1
                    s.nextIntKey = (i + 1).toLong()
                    return created
                }
            }
            val m = promoteToMap()
            val existing = m[key]
            val currentVal = existing?.refCell?.get() ?: existing?.value
            if (currentVal is PhpArray) return currentVal
            val created = PhpArray()
            if (existing?.refCell != null) {
                existing.refCell!!.set(created)
                return existing.refCell!!.get() as PhpArray
            }
            val newEntry = Entry(key, created, null)
            m[key] = newEntry
            s.mapOrder?.add(newEntry)
            if (key is IntKey && key.value >= s.nextIntKey) {
                s.nextIntKey = key.value + 1L
            }
            return created
        }

        internal fun appendNestedArray(): PhpArray {
            ensureUnique()
            val created = PhpArray()
            append(created)
            return created
        }

        fun remove(key: Key): PhpValue? {
            if (!containsKey(key)) return null
            ensureUnique()
            val s = storage
            val m = promoteToMap()
            val removed = m.remove(key) ?: return null
            s.mapOrder = null
            if (s.pointerIndex >= m.size && m.isNotEmpty()) {
                s.pointerIndex = m.size
            } else if (m.isEmpty()) {
                s.pointerIndex = 0
            }
            return removed.refCell?.get() ?: removed.value
        }

        fun clear() {
            ensureUnique()
            val s = storage
            s.map?.clear()
            s.map = null
            s.mapOrder = null
            s.packed?.fill(null, 0, s.packedSize)
            s.packedRefs?.fill(null, 0, s.packedSize)
            s.packedSize = 0
            s.nextIntKey = 0L
            s.pointerIndex = 0
        }

        fun replaceAllEntries(entries: List<Pair<Key, PhpValue>>, preserveNextIntKey: Boolean = false) {
            ensureUnique()
            val s = storage
            var isSequentialPacked = !preserveNextIntKey
            if (isSequentialPacked) {
                for (i in 0 until entries.size) {
                    val k = entries[i].first
                    if (k !is IntKey || k.value != i.toLong()) {
                        isSequentialPacked = false
                        break
                    }
                }
            }
            if (isSequentialPacked) {
                s.map = null
                s.mapOrder = null
                val n = entries.size
                if (n == 0) {
                    s.packed?.fill(null, 0, s.packedSize)
                    s.packedRefs = null
                    s.packedSize = 0
                    s.nextIntKey = 0L
                    s.pointerIndex = 0
                    return
                }
                ensurePackedCapacity(n)
                s.packedRefs = null
                val p = s.packed!!
                for (i in 0 until n) {
                    val v = entries[i].second
                    p[i] = if (v is PhpArray) v.share() else v
                }
                if (n < s.packedSize) {
                    p.fill(null, n, s.packedSize)
                }
                s.packedSize = n
                s.nextIntKey = n.toLong()
                s.pointerIndex = 0
                return
            }

            val m = s.map ?: LinkedHashMap<Key, Entry>(maxOf(8, entries.size)).also {
                s.map = it
                s.packed = null
                s.packedRefs = null
                s.packedSize = 0
            }
            s.mapOrder = null
            m.clear()
            var nextIdx = 0L
            for ((k, v) in entries) {
                val stored = if (v is PhpArray) v.share() else v
                m[k] = Entry(k, stored, null)
                if (k is IntKey && k.value >= nextIdx) {
                    nextIdx = k.value + 1L
                }
            }
            if (!preserveNextIntKey) {
                s.nextIntKey = nextIdx
            } else if (nextIdx > s.nextIntKey) {
                s.nextIntKey = nextIdx
            }
            s.pointerIndex = 0
        }

        /**
         * Zero-copy iteration over packed or map entries without allocating intermediate lists.
         */
        fun forEachEntry(action: (Key, PhpValue) -> Unit) {
            val s = storage
            val m = s.map
            if (m == null) {
                val n = s.packedSize
                val p = s.packed ?: return
                val refs = s.packedRefs
                for (i in 0 until n) {
                    val v = refs?.get(i)?.get() ?: p[i] ?: PhpNull
                    action(IntKey(i.toLong()), v)
                }
            } else {
                for ((k, e) in m) {
                    action(k, e.refCell?.get() ?: e.value)
                }
            }
        }

        /**
         * Zero-copy fast path for packed `0..N-1` lists. Returns true if handled in packed mode,
         * or false if the array is in map mode.
         */
        fun forEachPackedValue(action: (Int, PhpValue) -> Unit): Boolean {
            val s = storage
            if (s.map != null) return false
            val n = s.packedSize
            val p = s.packed ?: return true
            val refs = s.packedRefs
            for (i in 0 until n) {
                val v = refs?.get(i)?.get() ?: p[i] ?: PhpNull
                action(i, v)
            }
            return true
        }

        fun keys(): List<Key> {
            val s = storage
            val m = s.map
            if (m != null) return m.keys.toList()
            val n = s.packedSize
            if (n == 0) return emptyList()
            return List(n) { i -> IntKey(i.toLong()) }
        }

        fun values(): List<PhpValue> {
            val s = storage
            val m = s.map
            if (m != null) return m.values.map { it.refCell?.get() ?: it.value }
            val n = s.packedSize
            if (n == 0) return emptyList()
            val p = s.packed!!
            val refs = s.packedRefs
            return List(n) { i -> refs?.get(i)?.get() ?: p[i] ?: PhpNull }
        }

        fun entriesList(): List<Pair<Key, PhpValue>> {
            val s = storage
            val m = s.map
            if (m != null) return m.values.map { it.key to (it.refCell?.get() ?: it.value) }
            val n = s.packedSize
            if (n == 0) return emptyList()
            val p = s.packed!!
            val refs = s.packedRefs
            return List(n) { i -> IntKey(i.toLong()) to (refs?.get(i)?.get() ?: p[i] ?: PhpNull) }
        }

        fun keysAsPhpValues(): List<PhpValue> {
            val s = storage
            val m = s.map
            if (m != null) return m.keys.map { keyToPhpValue(it) }
            val n = s.packedSize
            if (n == 0) return emptyList()
            return List(n) { i -> PhpInt.of(i) }
        }

        fun currentEntry(): Pair<Key, PhpValue>? {
            val s = storage
            val idx = s.pointerIndex
            val m = s.map
            if (m == null) {
                if (idx < 0 || idx >= s.packedSize) return null
                val v = s.packedRefs?.get(idx)?.get() ?: s.packed!![idx] ?: PhpNull
                return IntKey(idx.toLong()) to v
            }
            if (idx < 0 || idx >= m.size) return null
            val order = s.mapOrder ?: ArrayList(m.values).also { s.mapOrder = it }
            val entry = order[idx]
            return entry.key to (entry.refCell?.get() ?: entry.value)
        }

        fun resetPointer(): PhpValue? {
            pointerIndex = 0
            return currentEntry()?.second
        }

        fun endPointer(): PhpValue? {
            val len = size
            if (len == 0) {
                pointerIndex = 0
                return null
            }
            pointerIndex = len - 1
            return currentEntry()?.second
        }

        fun nextPointer(): PhpValue? {
            val len = size
            if (len == 0) return null
            if (storage.pointerIndex < len) {
                pointerIndex = storage.pointerIndex + 1
            }
            return currentEntry()?.second
        }

        fun prevPointer(): PhpValue? {
            if (isEmpty()) return null
            if (storage.pointerIndex >= 0) {
                pointerIndex = storage.pointerIndex - 1
            }
            return currentEntry()?.second
        }

        fun popLast(): PhpValue? {
            if (isEmpty()) return null
            ensureUnique()
            val s = storage
            val m = s.map
            if (m == null) {
                val idx = s.packedSize - 1
                val removedVal = s.packedRefs?.get(idx)?.get() ?: s.packed!![idx]
                s.packed!![idx] = null
                s.packedRefs?.set(idx, null)
                s.packedSize = idx
                s.nextIntKey = idx.toLong()
                s.pointerIndex = 0
                return removedVal
            }
            val lastKey = m.keys.last()
            val removed = m.remove(lastKey) ?: return null
            s.mapOrder?.let { if (it.isNotEmpty()) it.removeAt(it.lastIndex) }
            if (lastKey is IntKey && lastKey.value + 1L == s.nextIntKey) {
                var maxInt = -1L
                for (k in m.keys) {
                    if (k is IntKey && k.value > maxInt) maxInt = k.value
                }
                s.nextIntKey = maxInt + 1L
            }
            s.pointerIndex = 0
            return removed.refCell?.get() ?: removed.value
        }

        fun shiftFirst(): PhpValue? {
            if (isEmpty()) return null
            ensureUnique()
            val s = storage
            val m = s.map
            if (m == null) {
                val n = s.packedSize
                val p = s.packed!!
                val refs = s.packedRefs
                val shiftedValue = refs?.get(0)?.get() ?: p[0]
                for (i in 0 until n - 1) {
                    p[i] = p[i + 1]
                    if (refs != null) refs[i] = refs[i + 1]
                }
                p[n - 1] = null
                if (refs != null) refs[n - 1] = null
                s.packedSize = n - 1
                s.nextIntKey = (n - 1).toLong()
                s.pointerIndex = 0
                return shiftedValue
            }
            val iterator = m.entries.iterator()
            val first = iterator.next().value
            val shiftedValue = first.refCell?.get() ?: first.value
            val rebuilt = LinkedHashMap<Key, Entry>(m.size)
            var nextIdx = 0L
            while (iterator.hasNext()) {
                val entry = iterator.next().value
                when (entry.key) {
                    is IntKey -> {
                        val newKey = IntKey(nextIdx++)
                        rebuilt[newKey] = Entry(newKey, entry.value, entry.refCell)
                    }
                    is StrKey -> {
                        rebuilt[entry.key] = entry
                    }
                }
            }
            m.clear()
            m.putAll(rebuilt)
            s.mapOrder = null
            s.nextIntKey = nextIdx
            s.pointerIndex = 0
            return shiftedValue
        }

        fun unshiftAll(items: List<PhpValue>): Int {
            ensureUnique()
            val s = storage
            val m = s.map
            if (m == null) {
                val oldN = s.packedSize
                val addN = items.size
                val newN = oldN + addN
                if (newN == 0) {
                    s.pointerIndex = 0
                    return 0
                }
                ensurePackedCapacity(newN)
                val p = s.packed!!
                val refs = s.packedRefs
                for (i in oldN - 1 downTo 0) {
                    p[i + addN] = p[i]
                    if (refs != null) refs[i + addN] = refs[i]
                }
                for (i in 0 until addN) {
                    val item = items[i]
                    p[i] = if (item is PhpArray) item.share() else item
                    if (refs != null) refs[i] = null
                }
                s.packedSize = newN
                s.nextIntKey = newN.toLong()
                s.pointerIndex = 0
                return newN
            }
            val existing = m.values.toList()
            s.mapOrder = null
            m.clear()
            var nextIdx = 0L
            for (item in items) {
                val k = IntKey(nextIdx++)
                val stored = if (item is PhpArray) item.share() else item
                m[k] = Entry(k, stored, null)
            }
            for (entry in existing) {
                when (entry.key) {
                    is IntKey -> {
                        val k = IntKey(nextIdx++)
                        m[k] = Entry(k, entry.value, entry.refCell)
                    }
                    is StrKey -> {
                        m[entry.key] = entry
                    }
                }
            }
            s.nextIntKey = nextIdx
            s.pointerIndex = 0
            return m.size
        }

        override fun asForeignList(): List<Any?>? {
            if (!isList()) return null
            val self = this
            return object : AbstractList<Any?>() {
                override val size: Int
                    get() = self.size

                override fun get(index: Int): Any? {
                    if (index < 0 || index >= self.size) throw IndexOutOfBoundsException("Index $index out of bounds for size ${self.size}")
                    return toForeignViewValue(self[index.toLong()])
                }
            }
        }

        override fun asForeignMap(): Map<String, Any?> {
            val self = this
            return object : AbstractMap<String, Any?>() {
                override val size: Int
                    get() = self.size

                override fun containsKey(key: String): Boolean =
                    self.containsKey(normalizeStringKey(key))

                override fun get(key: String): Any? {
                    val v = self[key] ?: return null
                    return toForeignViewValue(v)
                }

                override val entries: Set<Map.Entry<String, Any?>>
                    get() {
                        val set = LinkedHashSet<Map.Entry<String, Any?>>(self.size)
                        self.forEachEntry { k, v ->
                            val sk = k.toString()
                            val fv = toForeignViewValue(v)
                            set.add(object : Map.Entry<String, Any?> {
                                override val key: String = sk
                                override val value: Any? = fv
                            })
                        }
                        return set
                    }
            }
        }

        override fun equals(other: Any?): Boolean {
            if (this === other) return true
            if (other !is PhpArray) return false
            return strictEquals(other)
        }

        override fun hashCode(): Int {
            var h = 1
            forEachEntry { k, v ->
                h = 31 * h + k.hashCode()
                h = 31 * h + v.hashCode()
            }
            return h
        }

        override fun toString(): String = "Array"

        companion object {
            fun normalizeStringKey(raw: String): Key {
                val intKey = parseCanonicalIntKey(raw)
                return if (intKey != null) IntKey(intKey) else StrKey(raw)
            }

            fun normalizeKey(key: PhpValue): Key? = when (key) {
                is PhpInt -> IntKey(key.value)
                is PhpFloat -> if (key.value.isNaN() || key.value.isInfinite()) IntKey(0L) else IntKey(key.value.toLong())
                is PhpBool -> IntKey(if (key.value) 1L else 0L)
                is PhpNull -> StrKey("")
                is PhpString -> normalizeStringKey(key.asUtf8String())
                is PhpResource -> IntKey(key.id.toLong())
                is PhpArray,
                is PhpObject,
                is PhpClosure,
                is PhpGenerator,
                is PhpFiber,
                is PhpEnumCase -> null
            }

            fun keyToPhpValue(key: Key): PhpValue = when (key) {
                is IntKey -> PhpInt.of(key.value)
                is StrKey -> PhpString.fromString(key.value)
            }

            fun listOf(vararg values: PhpValue): PhpArray {
                val n = values.size
                if (n == 0) return PhpArray()
                val packed = Array<PhpValue?>(n) { idx ->
                    val v = values[idx]
                    if (v is PhpArray) v.share() else v
                }
                return PhpArray(
                    ArrayStorage(
                        packed = packed,
                        packedSize = n,
                        nextIntKey = n.toLong(),
                        refCount = AtomicInt(1),
                        pointerIndex = 0
                    )
                )
            }

            fun fromPacked(values: Array<PhpValue?>, count: Int = values.size): PhpArray {
                if (count <= 0) return PhpArray()
                val packed = Array<PhpValue?>(count) { idx ->
                    val v = values[idx]
                    if (v is PhpArray) v.share() else v
                }
                return PhpArray(
                    ArrayStorage(
                        packed = packed,
                        packedSize = count,
                        nextIntKey = count.toLong(),
                        refCount = AtomicInt(1),
                        pointerIndex = 0
                    )
                )
            }

            /**
             * Returns a COW-shared handle to a constant [template] array without copying its storage.
             */
            fun fromTemplate(template: PhpArray): PhpArray {
                template.asTemplate()
                return template.share()
            }

            /**
             * Creates a COW-shared packed array directly from template elements.
             */
            fun fromTemplate(vararg values: PhpValue): PhpArray =
                listOf(*values).asTemplate()

            fun assocOf(vararg pairs: Pair<String, PhpValue>): PhpArray {
                val arr = PhpArray(pairs.size)
                for ((k, v) in pairs) arr[k] = v
                return arr
            }

            private fun parseCanonicalIntKey(s: String): Long? {
                if (s.isEmpty()) return null
                if (s == "0") return 0L
                if (s[0] == '0' || s[0] == '+') return null
                if (s.startsWith("-0")) return null
                return s.toLongOrNull()
            }
        }
    }

    /**
     * PHP object instance implementing [DynamoShapeObject] for 4-way PIC fast property slot access,
     * dynamic property shape transitions, PHP 8.4 hooked property IC bypass, lock-free object IDs,
     * lazy magic-recursion guards, and precomputed default slot cloning.
     */
    class PhpObject(
        val classMeta: PhpClassMeta,
        val context: PhpContext? = null,
        var nativeData: Any? = null
    ) : PhpValue(), DynamoShapeObject {
        val objectIdLong: Long = allocateObjectId()
        val objectId: Int = objectIdLong.toInt()
        private var shape: PhpShape = classMeta.baseShape
        private var slots: Array<Any?> = classMeta.cloneDefaultSlots()
        private var _gettingProperties: MutableSet<String>? = null
        private var _settingProperties: MutableSet<String>? = null

        internal val gettingProperties: MutableSet<String>
            get() = _gettingProperties ?: HashSet<String>(2).also { _gettingProperties = it }

        internal val settingProperties: MutableSet<String>
            get() = _settingProperties ?: HashSet<String>(2).also { _settingProperties = it }

        internal fun isGettingProperty(name: String): Boolean =
            _gettingProperties?.contains(name) == true

        internal fun isSettingProperty(name: String): Boolean =
            _settingProperties?.contains(name) == true

        val hasHookedProperties: Boolean
            get() = classMeta.hasHookedProperties

        fun bypassesPropertyIc(name: String): Boolean = classMeta.isHookedProperty(name)

        override val dynamoShapeId: Int
            get() = shape.shapeId

        val currentShape: PhpShape
            get() = shape

        override fun resolveDynamoSlot(name: String): Int {
            if (classMeta.isHookedProperty(name)) return -1
            return shape.resolveSlot(name)
        }

        override fun readDynamoSlot(slot: Int): Any? {
            if (slot < 0 || slot >= shape.slotCount) return null
            val raw = slots[slot]
            return if (raw is PhpReference) raw.get() else raw
        }

        override fun writeDynamoSlot(slot: Int, value: Any?) {
            if (slot < 0 || slot >= shape.slotCount) {
                throw PhpFatalError("Invalid property slot index $slot on ${classMeta.name}")
            }
            val phpVal = fromAny(value)
            val stored = if (phpVal is PhpArray) phpVal.share() else phpVal
            val existing = slots[slot]
            if (existing is PhpReference) {
                existing.set(stored)
            } else {
                slots[slot] = stored
            }
        }

        override fun asForeignShapeObject(): DynamoShapeObject = this

        override fun asForeignCallable(): DynamoCallable? {
            if (!classMeta.hasMagicInvoke) return null
            val self = this
            return object : DynamoCallable {
                override fun call(receiver: Any?, vararg args: Any?): Any? {
                    val ctx = (receiver as? PhpContext)
                        ?: self.context
                        ?: currentPhpContextOrNull()
                        ?: throw IllegalStateException("Cannot invoke __invoke() on PhpObject(${self.classMeta.name}) without an active PhpContext")
                    val refs = if (args.isEmpty()) emptyList() else List(args.size) { i -> PhpLiteralCell(fromAny(args[i])) }
                    return ctx.callMethodCanonical(self, PhpProtocolNames.INVOKE, refs)
                }
            }
        }

        fun hasProperty(name: String): Boolean {
            val clean = if (name.startsWith('$')) name.substring(1) else name
            return shape.resolveSlot(clean) >= 0
        }

        fun readPropertyRaw(name: String): PhpValue? {
            val slot = shape.resolveSlot(name)
            if (slot < 0) return null
            val raw = slots[slot]
            return when (raw) {
                null -> null
                is PhpReference -> raw.get()
                is PhpValue -> raw
                else -> fromAny(raw)
            }
        }

        fun writePropertyRaw(name: String, value: PhpValue) {
            val clean = if (name.startsWith('$')) name.substring(1) else name
            var slot = shape.resolveSlot(clean)
            if (slot < 0) {
                shape = shape.transitionAdd(clean)
                slot = shape.resolveSlot(clean)
                ensureSlotCapacity(shape.slotCount)
            }
            val stored = if (value is PhpArray) value.share() else value
            val existing = slots[slot]
            if (existing is PhpReference) {
                existing.set(stored)
            } else {
                slots[slot] = stored
            }
        }

        fun getOrCreatePropertyCell(name: String): PhpReference {
            val clean = if (name.startsWith('$')) name.substring(1) else name
            var slot = shape.resolveSlot(clean)
            if (slot < 0) {
                shape = shape.transitionAdd(clean)
                slot = shape.resolveSlot(clean)
                ensureSlotCapacity(shape.slotCount)
            }
            val existing = slots[slot]
            if (existing is PhpReference) return existing
            val initial = when (existing) {
                is PhpValue -> existing
                null -> PhpNull
                else -> fromAny(existing)
            }
            val cell = PhpVariableCell(initial)
            slots[slot] = cell
            return cell
        }

        fun deletePropertyRaw(name: String): Boolean {
            val slot = shape.resolveSlot(name)
            if (slot < 0) return false
            slots[slot] = null
            return true
        }

        fun allSlotEntries(): List<Pair<String, PhpValue>> {
            val result = ArrayList<Pair<String, PhpValue>>(shape.slotCount)
            for ((idx, propName) in shape.propertyNames.withIndex()) {
                val raw = slots[idx] ?: continue
                val value = when (raw) {
                    is PhpReference -> raw.get()
                    is PhpValue -> raw
                    else -> fromAny(raw)
                }
                result.add(propName to value)
            }
            return result
        }

        fun publicPropertyEntries(): List<Pair<String, PhpValue>> {
            val result = ArrayList<Pair<String, PhpValue>>(shape.slotCount)
            for ((propName, value) in allSlotEntries()) {
                val meta = classMeta.properties[propName]
                if (meta != null && (meta.visibility != PhpVisibility.PUBLIC || meta.isStatic)) {
                    continue
                }
                result.add(propName to value)
            }
            return result
        }

        fun cloneInstance(ctx: PhpContext): PhpObject {
            val copy = PhpObject(classMeta, ctx, nativeData)
            copy.shape = shape
            copy.slots = arrayOfNulls(slots.size)
            for (i in 0 until shape.slotCount) {
                val raw = slots[i]
                copy.slots[i] = when (raw) {
                    is PhpReference -> {
                        val v = raw.get()
                        if (v is PhpArray) v.share() else v
                    }
                    is PhpArray -> raw.share()
                    else -> raw
                }
            }
            if (classMeta.hasMagicClone) {
                classMeta.getMethodCanonical(PhpProtocolNames.CLONE)?.invoker?.invoke(ctx, copy, emptyList())
            }
            return copy
        }

        private fun ensureSlotCapacity(required: Int) {
            if (required <= slots.size) return
            slots = slots.copyOf(maxOf(required, slots.size * 2))
        }

        override fun toString(): String = "Object(${classMeta.name})#$objectId"

        companion object {
            private val nextId = AtomicLong(1L)

            private fun allocateObjectId(): Long = nextId.fetchAndAdd(1L)
        }
    }

    /**
     * Native PHP resource handle (file handles, directory handles, streams, processes, etc.).
     */
    class PhpResource(
        val id: Int,
        val type: String,
        val payload: Any?,
        var isOpen: Boolean = true,
        private val closeHandler: (() -> Unit)? = null
    ) : PhpValue() {
        fun close() {
            if (isOpen) {
                isOpen = false
                closeHandler?.invoke()
            }
        }

        override fun toString(): String = "Resource id #$id ($type)"

        companion object {
            private val nextResourceId = AtomicInt(1)

            fun nextId(): Int = nextResourceId.fetchAndAdd(1)
        }
    }

    /**
     * PHP closure / first-class callable with captured references, optional bound `$this` / scope,
     * and [DynamoCallable] implementation for zero-copy cross-runtime invocation.
     */
    class PhpClosure(
        val name: String? = null,
        val parameters: List<PhpParameterMeta> = emptyList(),
        val returnType: String? = null,
        val isStatic: Boolean = false,
        val boundThis: PhpObject? = null,
        val boundScope: PhpClassMeta? = null,
        val captures: MutableMap<String, PhpReference> = LinkedHashMap(),
        val context: PhpContext? = null,
        val invoker: (PhpContext, List<PhpReference>) -> PhpValue
    ) : PhpValue(), DynamoCallable {
        private var cachedFrameMetadata: PhpFrameMetadata? = null

        fun frameMetadata(): PhpFrameMetadata {
            cachedFrameMetadata?.let { return it }
            val fnName = name ?: "{closure}"
            val meta = PhpFrameMetadata(
                canonicalId = PhpIdentifiers.toLowercaseAsciiIfNeeded(fnName),
                originalClassName = boundScope?.originalClassName ?: "",
                originalFunctionName = fnName,
                originalNamespace = boundScope?.originalNamespace ?: "",
                filePath = "",
                callKind = if (boundThis != null) "->" else if (boundScope != null) "::" else ""
            )
            cachedFrameMetadata = meta
            return meta
        }

        fun invoke(ctx: PhpContext, args: List<PhpReference> = emptyList()): PhpValue =
            invoker(ctx, args)

        override fun call(receiver: Any?, vararg args: Any?): Any? {
            val ctx = (receiver as? PhpContext)
                ?: boundThis?.context
                ?: context
                ?: currentPhpContextOrNull()
                ?: throw IllegalStateException("Cannot invoke PhpClosure without an active PhpContext")
            val refs = if (args.isEmpty()) {
                emptyList()
            } else {
                List(args.size) { idx -> PhpLiteralCell(fromAny(args[idx])) }
            }
            return invoke(ctx, refs)
        }

        override fun asForeignCallable(): DynamoCallable = this

        fun bindTo(newThis: PhpObject?, newScope: PhpClassMeta? = boundScope): PhpClosure =
            PhpClosure(
                name = name,
                parameters = parameters,
                returnType = returnType,
                isStatic = newThis == null && isStatic,
                boundThis = newThis,
                boundScope = newScope,
                captures = captures,
                context = newThis?.context ?: context,
                invoker = invoker
            )

        override fun toString(): String = name?.let { "Closure($it)" } ?: "Closure"
    }

    /**
     * Coroutine-backed PHP `Generator` supporting lazy execution, `yield key => value`,
     * `send()`, `throw()`, `rewind()`, and `getReturn()`.
     */
    class PhpGenerator(
        private val context: PhpContext,
        private val body: suspend GeneratorScope.() -> PhpValue
    ) : PhpValue() {
        interface GeneratorScope {
            suspend fun yieldValue(value: PhpValue, key: PhpValue? = null): PhpValue
            suspend fun yieldFrom(values: Iterable<Pair<PhpValue, PhpValue>>)
        }

        private var started = false
        private var finished = false
        private var hasCurrent = false
        private var currentKey: PhpValue = PhpNull
        private var currentValue: PhpValue = PhpNull
        private var returnValue: PhpValue = PhpNull
        private var nextAutoKey: Long = 0L
        private var pendingError: Throwable? = null
        private var nextContinuation: Continuation<PhpValue>? = null

        private val scope = object : GeneratorScope {
            override suspend fun yieldValue(value: PhpValue, key: PhpValue?): PhpValue {
                val resolvedKey = if (key != null) {
                    if (key is PhpInt && key.value >= nextAutoKey) {
                        nextAutoKey = key.value + 1L
                    }
                    key
                } else {
                    PhpInt.of(nextAutoKey++)
                }
                return suspendCoroutine { cont ->
                    currentKey = resolvedKey
                    currentValue = value
                    hasCurrent = true
                    nextContinuation = cont
                }
            }

            override suspend fun yieldFrom(values: Iterable<Pair<PhpValue, PhpValue>>) {
                for ((k, v) in values) {
                    yieldValue(v, k)
                }
            }
        }

        private fun ensureStarted() {
            if (started) return
            started = true
            val completion = object : Continuation<PhpValue> {
                override val context: CoroutineContext = EmptyCoroutineContext
                override fun resumeWith(result: Result<PhpValue>) {
                    finished = true
                    hasCurrent = false
                    nextContinuation = null
                    result.fold(
                        onSuccess = { returnValue = it },
                        onFailure = { pendingError = it }
                    )
                }
            }
            val initial = suspend { body(scope) }.createCoroutine(completion)
            initial.resume(Unit)
            rethrowIfPending()
        }

        fun rewind() {
            if (!started) {
                ensureStarted()
            } else if (!finished && nextAutoKey > 1L) {
                throw PhpException("Cannot rewind a generator that was already run")
            }
        }

        fun valid(): Boolean {
            ensureStarted()
            return hasCurrent && !finished
        }

        fun current(): PhpValue {
            ensureStarted()
            return if (hasCurrent) currentValue else PhpNull
        }

        fun key(): PhpValue {
            ensureStarted()
            return if (hasCurrent) currentKey else PhpNull
        }

        fun next() {
            send(PhpNull)
        }

        fun send(value: PhpValue): PhpValue {
            ensureStarted()
            val cont = nextContinuation ?: return PhpNull
            nextContinuation = null
            hasCurrent = false
            cont.resume(value)
            rethrowIfPending()
            return if (hasCurrent) currentValue else PhpNull
        }

        fun throwException(error: Throwable): PhpValue {
            ensureStarted()
            val cont = nextContinuation ?: throw error
            nextContinuation = null
            hasCurrent = false
            cont.resumeWithException(error)
            rethrowIfPending()
            return if (hasCurrent) currentValue else PhpNull
        }

        fun getReturn(): PhpValue {
            ensureStarted()
            if (!finished) {
                throw PhpException("Cannot get return value of a generator that hasn't returned")
            }
            return returnValue
        }

        private fun rethrowIfPending() {
            val err = pendingError
            if (err != null) {
                pendingError = null
                throw err
            }
        }

        override fun toString(): String = "Generator"
    }

    /**
     * Coroutine-backed PHP 8.1+ `Fiber` supporting genuine suspension and resumption across call frames.
     */
    class PhpFiber(
        val callback: PhpValue,
        val context: PhpContext
    ) : PhpValue() {
        private var started = false
        private var running = false
        private var suspended = false
        private var terminated = false
        private var returnValue: PhpValue = PhpNull
        private var yieldedValue: PhpValue = PhpNull
        private var pendingError: Throwable? = null
        private var resumeContinuation: Continuation<PhpValue>? = null
        private var suspendBlock: (suspend (List<PhpReference>) -> PhpValue)? = null

        constructor(
            context: PhpContext,
            suspendBlock: suspend (List<PhpReference>) -> PhpValue
        ) : this(PhpNull, context) {
            this.suspendBlock = suspendBlock
        }

        fun isStarted(): Boolean = started
        fun isRunning(): Boolean = running
        fun isSuspended(): Boolean = suspended
        fun isTerminated(): Boolean = terminated

        fun getReturn(): PhpValue {
            if (!terminated) {
                throw PhpError("Cannot get return value of a fiber that has not terminated")
            }
            return returnValue
        }

        fun start(args: List<PhpReference> = emptyList()): PhpValue {
            if (started) {
                throw PhpError("Fiber has already been started")
            }
            started = true
            running = true
            yieldedValue = PhpNull
            pendingError = null

            val completion = object : Continuation<PhpValue> {
                override val context: CoroutineContext = EmptyCoroutineContext
                override fun resumeWith(result: Result<PhpValue>) {
                    running = false
                    suspended = false
                    terminated = true
                    resumeContinuation = null
                    result.fold(
                        onSuccess = {
                            returnValue = it
                            yieldedValue = PhpNull
                        },
                        onFailure = {
                            pendingError = it
                        }
                    )
                }
            }

            val coroutine = suspend {
                val block = suspendBlock
                if (block != null) {
                    block(args)
                } else {
                    context.callCallable(callback, args)
                }
            }.createCoroutine(completion)

            context.pushActiveFiber(this)
            try {
                coroutine.resume(Unit)
            } finally {
                context.popActiveFiber()
            }

            val err = pendingError
            if (err != null) {
                pendingError = null
                throw err
            }
            return yieldedValue
        }

        fun resume(value: PhpValue = PhpNull): PhpValue {
            if (!suspended) {
                throw PhpError("Cannot resume a fiber that is not suspended")
            }
            val cont = resumeContinuation
                ?: throw PhpError("Fiber has no active continuation to resume")
            resumeContinuation = null
            suspended = false
            running = true
            yieldedValue = PhpNull
            pendingError = null

            context.pushActiveFiber(this)
            try {
                cont.resume(value)
            } finally {
                context.popActiveFiber()
            }

            val err = pendingError
            if (err != null) {
                pendingError = null
                throw err
            }
            return yieldedValue
        }

        fun throwException(exception: Throwable): PhpValue {
            if (!suspended) {
                throw PhpError("Cannot throw into a fiber that is not suspended")
            }
            val cont = resumeContinuation
                ?: throw PhpError("Fiber has no active continuation to throw into")
            resumeContinuation = null
            suspended = false
            running = true
            yieldedValue = PhpNull
            pendingError = null

            context.pushActiveFiber(this)
            try {
                cont.resumeWithException(exception)
            } finally {
                context.popActiveFiber()
            }

            val err = pendingError
            if (err != null) {
                pendingError = null
                throw err
            }
            return yieldedValue
        }

        suspend fun suspendCurrent(value: PhpValue = PhpNull): PhpValue {
            if (!running) {
                throw PhpError("Cannot suspend outside of a running fiber")
            }
            return suspendCoroutine { cont ->
                running = false
                suspended = true
                yieldedValue = value
                resumeContinuation = cont
            }
        }

        override fun toString(): String = "Fiber"
    }

    /**
     * PHP 8.1+ `UnitEnum` / `BackedEnum` case value.
     */
    class PhpEnumCase(
        val enumMeta: PhpEnumMeta,
        val caseName: String,
        val backingValue: PhpValue? = null
    ) : PhpValue() {
        val isBacked: Boolean
            get() = backingValue != null

        override fun asForeignString(): String = caseName

        override fun asForeignLong(): Long? = (backingValue as? PhpInt)?.value

        override fun asForeignDouble(): Double? = (backingValue as? PhpFloat)?.value

        override fun equals(other: Any?): Boolean =
            this === other || (other is PhpEnumCase && enumMeta.registryName == other.enumMeta.registryName && caseName == other.caseName)

        override fun hashCode(): Int = 31 * enumMeta.registryName.hashCode() + caseName.hashCode()

        override fun toString(): String = "${enumMeta.name}::$caseName"
    }

    fun isTruthy(): Boolean = when (this) {
        PhpNull -> false
        is PhpBool -> value
        is PhpInt -> value != 0L
        is PhpFloat -> value != 0.0 && !value.isNaN()
        is PhpString -> byteLength > 0 && !(byteLength == 1 && getByte(0) == '0'.code)
        is PhpArray -> isNotEmpty()
        is PhpObject,
        is PhpResource,
        is PhpClosure,
        is PhpGenerator,
        is PhpFiber,
        is PhpEnumCase -> true
    }

    fun toPhpBool(): Boolean = isTruthy()

    fun toPhpInt(): Long = when (this) {
        PhpNull -> 0L
        is PhpBool -> if (value) 1L else 0L
        is PhpInt -> value
        is PhpFloat -> if (value.isNaN() || value.isInfinite()) 0L else value.toLong()
        is PhpString -> parseLeadingLong()
        is PhpArray -> if (isEmpty()) 0L else 1L
        is PhpResource -> id.toLong()
        is PhpObject,
        is PhpClosure,
        is PhpGenerator,
        is PhpFiber,
        is PhpEnumCase -> 1L
    }

    fun toPhpFloat(): Double = when (this) {
        PhpNull -> 0.0
        is PhpBool -> if (value) 1.0 else 0.0
        is PhpInt -> value.toDouble()
        is PhpFloat -> value
        is PhpString -> parseLeadingDouble()
        is PhpArray -> if (isEmpty()) 0.0 else 1.0
        is PhpResource -> id.toDouble()
        is PhpObject,
        is PhpClosure,
        is PhpGenerator,
        is PhpFiber,
        is PhpEnumCase -> 1.0
    }

    fun toPhpString(): String = when (this) {
        PhpNull -> ""
        is PhpBool -> if (value) "1" else ""
        is PhpInt -> value.toString()
        is PhpFloat -> formatPhpFloat(value)
        is PhpString -> asUtf8String()
        is PhpArray -> "Array"
        is PhpObject -> toString()
        is PhpResource -> "Resource id #$id"
        is PhpClosure -> toString()
        is PhpGenerator -> "Generator"
        is PhpFiber -> "Fiber"
        is PhpEnumCase -> caseName
    }

    fun toPhpString(ctx: PhpContext): String = when (this) {
        is PhpObject -> {
            if (classMeta.hasMagicToString) {
                val method = classMeta.getMethodCanonical(PhpProtocolNames.TO_STRING)
                method?.invoker?.invoke(ctx, this, emptyList())?.toPhpString(ctx) ?: toString()
            } else {
                toString()
            }
        }
        else -> toPhpString()
    }

    fun toPhpBytes(): ByteArray = when (this) {
        is PhpString -> asBytes()
        else -> toPhpString().encodeToByteArray()
    }

    fun strictEquals(other: PhpValue): Boolean = when {
        this === other -> true
        this is PhpNull && other is PhpNull -> true
        this is PhpBool && other is PhpBool -> value == other.value
        this is PhpInt && other is PhpInt -> value == other.value
        this is PhpFloat && other is PhpFloat -> value == other.value
        this is PhpString && other is PhpString -> this == other
        this is PhpArray && other is PhpArray -> {
            if (size != other.size) false
            else if (isPackedMode && other.isPackedMode) {
                val n = size
                var same = true
                for (i in 0 until n) {
                    val av = this[i] ?: PhpNull
                    val bv = other[i] ?: PhpNull
                    if (!av.strictEquals(bv)) {
                        same = false
                        break
                    }
                }
                same
            } else {
                val a = entriesList()
                val b = other.entriesList()
                var same = true
                for (i in a.indices) {
                    if (a[i].first != b[i].first || !a[i].second.strictEquals(b[i].second)) {
                        same = false
                        break
                    }
                }
                same
            }
        }
        this is PhpObject && other is PhpObject -> this === other
        this is PhpResource && other is PhpResource -> this === other
        this is PhpClosure && other is PhpClosure -> this === other
        this is PhpEnumCase && other is PhpEnumCase -> this == other
        else -> false
    }

    fun looseEquals(other: PhpValue): Boolean {
        if (this is PhpBool || other is PhpBool) {
            return toPhpBool() == other.toPhpBool()
        }
        if (this is PhpNull && other is PhpNull) return true
        if (this is PhpNull) return !other.isTruthy()
        if (other is PhpNull) return !isTruthy()

        if (this is PhpInt && other is PhpInt) return value == other.value
        if ((this is PhpInt || this is PhpFloat) && (other is PhpInt || other is PhpFloat)) {
            return toPhpFloat() == other.toPhpFloat()
        }
        if (this is PhpString && other is PhpString) {
            val n1 = parseStrictNumericDouble()
            val n2 = other.parseStrictNumericDouble()
            if (n1 != null && n2 != null) return n1 == n2
            return this == other
        }
        if ((this is PhpInt || this is PhpFloat) && other is PhpString) {
            val n = other.parseStrictNumericDouble() ?: return false
            return toPhpFloat() == n
        }
        if (this is PhpString && (other is PhpInt || other is PhpFloat)) {
            val n = parseStrictNumericDouble() ?: return false
            return n == other.toPhpFloat()
        }
        if (this is PhpArray && other is PhpArray) {
            if (size != other.size) return false
            var equal = true
            forEachEntry { k, v ->
                if (!equal) return@forEachEntry
                val ov = other[k]
                if (ov == null || !v.looseEquals(ov)) {
                    equal = false
                }
            }
            return equal
        }
        if (this is PhpObject && other is PhpObject) {
            if (this === other) return true
            if (classMeta.registryName != other.classMeta.registryName) return false
            val a = allSlotEntries().toMap()
            val b = other.allSlotEntries().toMap()
            if (a.size != b.size) return false
            for ((k, v) in a) {
                val ov = b[k] ?: return false
                if (!v.looseEquals(ov)) return false
            }
            return true
        }
        return this === other
    }

    fun phpCompare(other: PhpValue): Int {
        if (this is PhpBool || other is PhpBool) {
            return toPhpBool().compareTo(other.toPhpBool())
        }
        if (this is PhpNull && other is PhpNull) return 0
        if (this is PhpNull) return if (other.isTruthy()) -1 else 0
        if (other is PhpNull) return if (isTruthy()) 1 else 0

        if (this is PhpInt && other is PhpInt) return value.compareTo(other.value)
        if ((this is PhpInt || this is PhpFloat) && (other is PhpInt || other is PhpFloat)) {
            val da = toPhpFloat()
            val db = other.toPhpFloat()
            if (da.isNaN() || db.isNaN()) return 1
            return da.compareTo(db)
        }
        if (this is PhpString && other is PhpString) {
            val n1 = parseStrictNumericDouble()
            val n2 = other.parseStrictNumericDouble()
            if (n1 != null && n2 != null) return n1.compareTo(n2)
            return compareBytes(unsafeBytes(), other.unsafeBytes())
        }
        if ((this is PhpInt || this is PhpFloat) && other is PhpString) {
            val n = other.parseStrictNumericDouble()
            if (n != null) return toPhpFloat().compareTo(n)
            // PHP 8: number compared against non-numeric string compares lexicographically
            return toPhpString().compareTo(other.asUtf8String())
        }
        if (this is PhpString && (other is PhpInt || other is PhpFloat)) {
            val n = parseStrictNumericDouble()
            if (n != null) return n.compareTo(other.toPhpFloat())
            return asUtf8String().compareTo(other.toPhpString())
        }
        if (this is PhpArray && other is PhpArray) {
            if (size != other.size) return size.compareTo(other.size)
            var cmpResult = 0
            forEachEntry { k, v ->
                if (cmpResult != 0) return@forEachEntry
                val ov = other[k]
                if (ov == null) {
                    cmpResult = 1
                } else {
                    val cmp = v.phpCompare(ov)
                    if (cmp != 0) cmpResult = cmp
                }
            }
            return cmpResult
        }
        return toPhpString().compareTo(other.toPhpString())
    }

    companion object {
        private fun toForeignViewValue(v: PhpValue?): Any? = when (v) {
            null, PhpNull -> null
            is PhpBool -> v.value
            is PhpInt -> v.value
            is PhpFloat -> v.value
            is PhpString -> v.asUtf8String()
            else -> v
        }

        fun fromAny(value: Any?): PhpValue = when (value) {
            null -> PhpNull
            is PhpValue -> value
            is PhpReference -> value.get()
            is Boolean -> PhpBool.of(value)
            is Byte -> PhpInt.of(value.toLong())
            is Short -> PhpInt.of(value.toLong())
            is Int -> PhpInt.of(value.toLong())
            is Long -> PhpInt.of(value)
            is Float -> PhpFloat(value.toDouble())
            is Double -> PhpFloat(value)
            is Char -> PhpString.fromString(value.toString())
            is String -> PhpString.fromString(value)
            is ByteArray -> PhpString.fromBytes(value)
            is DynamoForeignValue -> fromForeignValue(value)
            is List<*> -> PhpArray(value.size).apply {
                for (item in value) append(fromAny(item))
            }
            is Map<*, *> -> PhpArray(value.size).apply {
                for ((k, v) in value) {
                    val phpKey = when (k) {
                        is Long -> PhpArray.IntKey(k)
                        is Int -> PhpArray.IntKey(k.toLong())
                        else -> PhpArray.normalizeStringKey(k?.toString() ?: "")
                    }
                    set(phpKey, fromAny(v))
                }
            }
            else -> PhpString.fromString(value.toString())
        }

        private fun fromForeignValue(value: DynamoForeignValue): PhpValue {
            if (value is PhpValue) return value
            val prim = value.unwrapPrimitiveOrNull()
            if (prim != null && prim !== value) return fromAny(prim)
            value.asForeignBytes()?.let { return PhpString.fromBytes(it) }
            value.asForeignList()?.let { list ->
                return PhpArray(list.size).apply {
                    for (item in list) append(fromAny(item))
                }
            }
            value.asForeignMap()?.let { map ->
                return PhpArray(map.size).apply {
                    for ((k, v) in map) {
                        set(PhpArray.normalizeStringKey(k), fromAny(v))
                    }
                }
            }
            value.asForeignCallable()?.let { callable ->
                return PhpClosure { _, refs ->
                    val callArgs = Array<Any?>(refs.size) { idx -> refs[idx].get() }
                    fromAny(callable.call(null, *callArgs))
                }
            }
            value.asForeignBool()?.let { return PhpBool.of(it) }
            value.asForeignLong()?.let { return PhpInt.of(it) }
            value.asForeignDouble()?.let { return PhpFloat(it) }
            value.asForeignString()?.let { return PhpString.fromString(it) }
            return PhpString.fromString(value.toString())
        }

        internal fun formatPhpFloat(d: Double): String {
            if (d.isNaN()) return "NAN"
            if (d == Double.POSITIVE_INFINITY) return "INF"
            if (d == Double.NEGATIVE_INFINITY) return "-INF"
            if (d == 0.0) return "0"
            val str = d.toString()
            return if (str.endsWith(".0")) str.dropLast(2) else str
        }

        internal fun parseStrictNumeric(raw: String): Double? {
            val s = raw.trim()
            if (s.isEmpty()) return null
            var i = 0
            if (s[i] == '+' || s[i] == '-') i++
            if (i >= s.length) return null
            var hasDigits = false
            while (i < s.length && s[i] in '0'..'9') {
                hasDigits = true
                i++
            }
            if (i < s.length && s[i] == '.') {
                i++
                while (i < s.length && s[i] in '0'..'9') {
                    hasDigits = true
                    i++
                }
            }
            if (!hasDigits) return null
            if (i < s.length && (s[i] == 'e' || s[i] == 'E')) {
                i++
                if (i < s.length && (s[i] == '+' || s[i] == '-')) i++
                var expDigits = false
                while (i < s.length && s[i] in '0'..'9') {
                    expDigits = true
                    i++
                }
                if (!expDigits) return null
            }
            if (i != s.length) return null
            return s.toDoubleOrNull()
        }

        internal fun parseLeadingPhpDouble(raw: String): Double {
            val s = raw.trimStart()
            if (s.isEmpty()) return 0.0
            var i = 0
            if (s[i] == '+' || s[i] == '-') i++
            var hasDigits = false
            while (i < s.length && s[i] in '0'..'9') {
                hasDigits = true
                i++
            }
            if (i < s.length && s[i] == '.') {
                i++
                while (i < s.length && s[i] in '0'..'9') {
                    hasDigits = true
                    i++
                }
            }
            if (!hasDigits) return 0.0
            if (i < s.length && (s[i] == 'e' || s[i] == 'E')) {
                val expStart = i
                i++
                if (i < s.length && (s[i] == '+' || s[i] == '-')) i++
                var expDigits = false
                while (i < s.length && s[i] in '0'..'9') {
                    expDigits = true
                    i++
                }
                if (!expDigits) i = expStart
            }
            return s.substring(0, i).toDoubleOrNull() ?: 0.0
        }

        internal fun parseLeadingPhpInt(raw: String, base: Int = 10): Long {
            val s = raw.trimStart()
            if (s.isEmpty()) return 0L
            var idx = 0
            var negative = false
            if (s[idx] == '-') {
                negative = true
                idx++
            } else if (s[idx] == '+') {
                idx++
            }
            var effectiveBase = base
            if (effectiveBase == 0) {
                if (idx + 1 < s.length && s[idx] == '0' && (s[idx + 1] == 'x' || s[idx + 1] == 'X')) {
                    effectiveBase = 16
                    idx += 2
                } else if (idx + 1 < s.length && s[idx] == '0' && (s[idx + 1] == 'b' || s[idx + 1] == 'B')) {
                    effectiveBase = 2
                    idx += 2
                } else if (idx + 1 < s.length && s[idx] == '0' && (s[idx + 1] == 'o' || s[idx + 1] == 'O')) {
                    effectiveBase = 8
                    idx += 2
                } else if (idx < s.length && s[idx] == '0') {
                    effectiveBase = 8
                } else {
                    effectiveBase = 10
                }
            } else if (effectiveBase == 16 && idx + 1 < s.length && s[idx] == '0' && (s[idx + 1] == 'x' || s[idx + 1] == 'X')) {
                idx += 2
            }
            if (effectiveBase < 2 || effectiveBase > 36) return 0L
            var acc = 0L
            var any = false
            while (idx < s.length) {
                val digit = digitValue(s[idx])
                if (digit < 0 || digit >= effectiveBase) break
                any = true
                acc = acc * effectiveBase + digit
                idx++
            }
            if (!any) return 0L
            return if (negative) -acc else acc
        }

        private fun digitValue(ch: Char): Int = when (ch) {
            in '0'..'9' -> ch.code - '0'.code
            in 'a'..'z' -> ch.code - 'a'.code + 10
            in 'A'..'Z' -> ch.code - 'A'.code + 10
            else -> -1
        }

        private fun compareBytes(a: ByteArray, b: ByteArray): Int {
            val minLen = minOf(a.size, b.size)
            for (i in 0 until minLen) {
                val ua = a[i].toInt() and 0xFF
                val ub = b[i].toInt() and 0xFF
                if (ua != ub) return ua.compareTo(ub)
            }
            return a.size.compareTo(b.size)
        }
    }
}

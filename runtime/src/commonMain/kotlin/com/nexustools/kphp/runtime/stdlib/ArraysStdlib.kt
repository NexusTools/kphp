package com.nexustools.kphp.runtime.stdlib

import com.nexustools.kphp.runtime.PhpContext
import com.nexustools.kphp.runtime.PhpEngine
import com.nexustools.kphp.runtime.PhpFunction
import com.nexustools.kphp.runtime.PhpLiteralCell
import com.nexustools.kphp.runtime.PhpParameterMeta
import com.nexustools.kphp.runtime.PhpProtocolNames
import com.nexustools.kphp.runtime.PhpReference
import com.nexustools.kphp.runtime.PhpValue
import com.nexustools.kphp.runtime.PhpValueError

/**
 * Complete PHP 8.5 array stdlib (55+ functions) operating on COW [PhpValue.PhpArray] containers,
 * including sorting flags, internal cursor manipulation, functional combinators, set ops, and splicing.
 */
object ArraysStdlib {
    const val CASE_LOWER: Int = 0
    const val CASE_UPPER: Int = 1

    const val COUNT_NORMAL: Int = 0
    const val COUNT_RECURSIVE: Int = 1

    const val SORT_REGULAR: Int = 0
    const val SORT_NUMERIC: Int = 1
    const val SORT_STRING: Int = 2
    const val SORT_LOCALE_STRING: Int = 5
    const val SORT_NATURAL: Int = 6
    const val SORT_FLAG_CASE: Int = 8
    const val SORT_ASC: Int = 4
    const val SORT_DESC: Int = 3

    const val ARRAY_FILTER_USE_BOTH: Int = 1
    const val ARRAY_FILTER_USE_KEY: Int = 2

    val functions: List<PhpFunction> = listOf(
        PhpFunction("count") { ctx, args ->
            countImpl(ctx, args)
        },
        PhpFunction("sizeof") { ctx, args ->
            countImpl(ctx, args)
        },
        PhpFunction("array_keys") { _, args ->
            val arr = args.getOrNull(0)?.get() as? PhpValue.PhpArray ?: return@PhpFunction PhpValue.PhpArray()
            val filterVal = args.getOrNull(1)?.get()
            val strict = args.getOrNull(2)?.get()?.isTruthy() == true
            val out = PhpValue.PhpArray()
            for ((k, v) in arr.entriesList()) {
                val match = when {
                    filterVal == null || args.size < 2 -> true
                    strict -> v.strictEquals(filterVal)
                    else -> v.looseEquals(filterVal)
                }
                if (match) out.append(PhpValue.PhpArray.keyToPhpValue(k))
            }
            out
        },
        PhpFunction("array_values") { _, args ->
            val arr = args.getOrNull(0)?.get() as? PhpValue.PhpArray ?: return@PhpFunction PhpValue.PhpArray()
            val out = PhpValue.PhpArray(arr.size)
            for (v in arr.values()) out.append(v)
            out
        },
        PhpFunction("array_flip") { ctx, args ->
            val arr = args.getOrNull(0)?.get() as? PhpValue.PhpArray ?: return@PhpFunction PhpValue.PhpArray()
            val out = PhpValue.PhpArray(arr.size)
            for ((k, v) in arr.entriesList()) {
                val flippedKey = when (v) {
                    is PhpValue.PhpInt -> PhpValue.PhpArray.IntKey(v.value)
                    is PhpValue.PhpString -> PhpValue.PhpArray.normalizeStringKey(v.asUtf8String())
                    else -> {
                        ctx.triggerError("array_flip(): Can only flip string and integer values", com.nexustools.kphp.runtime.PhpError.E_WARNING)
                        continue
                    }
                }
                out[flippedKey] = PhpValue.PhpArray.keyToPhpValue(k)
            }
            out
        },
        PhpFunction("array_reverse") { _, args ->
            val arr = args.getOrNull(0)?.get() as? PhpValue.PhpArray ?: return@PhpFunction PhpValue.PhpArray()
            val preserveKeys = args.getOrNull(1)?.get()?.isTruthy() == true
            val out = PhpValue.PhpArray(arr.size)
            val entries = arr.entriesList()
            for (i in entries.indices.reversed()) {
                val (k, v) = entries[i]
                if (preserveKeys || k is PhpValue.PhpArray.StrKey) {
                    out[k] = v
                } else {
                    out.append(v)
                }
            }
            out
        },
        PhpFunction("in_array") { _, args ->
            val needle = args.getOrNull(0)?.get() ?: PhpValue.PhpNull
            val haystack = args.getOrNull(1)?.get() as? PhpValue.PhpArray ?: return@PhpFunction PhpValue.PhpBool.FALSE
            val strict = args.getOrNull(2)?.get()?.isTruthy() == true
            val found = haystack.values().any { if (strict) it.strictEquals(needle) else it.looseEquals(needle) }
            PhpValue.PhpBool.of(found)
        },
        PhpFunction("array_search") { _, args ->
            val needle = args.getOrNull(0)?.get() ?: PhpValue.PhpNull
            val haystack = args.getOrNull(1)?.get() as? PhpValue.PhpArray ?: return@PhpFunction PhpValue.PhpBool.FALSE
            val strict = args.getOrNull(2)?.get()?.isTruthy() == true
            for ((k, v) in haystack.entriesList()) {
                if (if (strict) v.strictEquals(needle) else v.looseEquals(needle)) {
                    return@PhpFunction PhpValue.PhpArray.keyToPhpValue(k)
                }
            }
            PhpValue.PhpBool.FALSE
        },
        PhpFunction("array_key_exists") { _, args ->
            keyExistsImpl(args)
        },
        PhpFunction("key_exists") { _, args ->
            keyExistsImpl(args)
        },
        PhpFunction("array_merge") { _, args ->
            val out = PhpValue.PhpArray()
            for (arg in args) {
                val arr = arg.get() as? PhpValue.PhpArray ?: continue
                for ((k, v) in arr.entriesList()) {
                    when (k) {
                        is PhpValue.PhpArray.IntKey -> out.append(v)
                        is PhpValue.PhpArray.StrKey -> out[k] = v
                    }
                }
            }
            out
        },
        PhpFunction("array_merge_recursive") { _, args ->
            var out = PhpValue.PhpArray()
            for (arg in args) {
                val arr = arg.get() as? PhpValue.PhpArray ?: continue
                out = mergeRecursivePair(out, arr)
            }
            out
        },
        PhpFunction("array_replace") { _, args ->
            val first = args.getOrNull(0)?.get() as? PhpValue.PhpArray ?: return@PhpFunction PhpValue.PhpArray()
            val out = first.copyDetached()
            for (i in 1 until args.size) {
                val next = args[i].get() as? PhpValue.PhpArray ?: continue
                for ((k, v) in next.entriesList()) out[k] = v
            }
            out
        },
        PhpFunction("array_replace_recursive") { _, args ->
            val first = args.getOrNull(0)?.get() as? PhpValue.PhpArray ?: return@PhpFunction PhpValue.PhpArray()
            var out = first.copyDetached()
            for (i in 1 until args.size) {
                val next = args[i].get() as? PhpValue.PhpArray ?: continue
                out = replaceRecursivePair(out, next)
            }
            out
        },
        PhpFunction("array_combine") { _, args ->
            val keys = args.getOrNull(0)?.get() as? PhpValue.PhpArray ?: return@PhpFunction PhpValue.PhpBool.FALSE
            val vals = args.getOrNull(1)?.get() as? PhpValue.PhpArray ?: return@PhpFunction PhpValue.PhpBool.FALSE
            if (keys.size != vals.size) {
                throw PhpValueError("array_combine(): Argument #1 (\$keys) and argument #2 (\$values) must have the same number of elements")
            }
            val out = PhpValue.PhpArray(keys.size)
            val kList = keys.values()
            val vList = vals.values()
            for (i in kList.indices) {
                val key = PhpValue.PhpArray.normalizeKey(kList[i]) ?: PhpValue.PhpArray.StrKey(kList[i].toPhpString())
                out[key] = vList[i]
            }
            out
        },
        PhpFunction("array_fill") { _, args ->
            val startIndex = args.getOrNull(0)?.get()?.toPhpInt() ?: 0L
            val count = args.getOrNull(1)?.get()?.toPhpInt()?.toInt() ?: 0
            val value = args.getOrNull(2)?.get() ?: PhpValue.PhpNull
            if (count < 0) throw PhpValueError("array_fill(): Argument #2 (\$count) must be greater than or equal to 0")
            val out = PhpValue.PhpArray(count)
            if (count == 0) return@PhpFunction out
            out[PhpValue.PhpArray.IntKey(startIndex)] = value
            for (i in 1 until count) {
                out.append(value)
            }
            out
        },
        PhpFunction("array_fill_keys") { _, args ->
            val keys = args.getOrNull(0)?.get() as? PhpValue.PhpArray ?: return@PhpFunction PhpValue.PhpArray()
            val value = args.getOrNull(1)?.get() ?: PhpValue.PhpNull
            val out = PhpValue.PhpArray(keys.size)
            for (kVal in keys.values()) {
                val k = PhpValue.PhpArray.normalizeKey(kVal) ?: PhpValue.PhpArray.StrKey(kVal.toPhpString())
                out[k] = value
            }
            out
        },
        PhpFunction("range") { ctx, args ->
            val startVal = args.getOrNull(0)?.get() ?: PhpValue.PhpInt(0L)
            val endVal = args.getOrNull(1)?.get() ?: PhpValue.PhpInt(0L)
            val stepVal = args.getOrNull(2)?.get()
            rangeImpl(ctx, startVal, endVal, stepVal)
        },
        PhpFunction("array_intersect") { ctx, args ->
            val first = args.getOrNull(0)?.get() as? PhpValue.PhpArray ?: return@PhpFunction PhpValue.PhpArray()
            val others = args.drop(1).mapNotNull { it.get() as? PhpValue.PhpArray }
            val out = PhpValue.PhpArray()
            for ((k, v) in first.entriesList()) {
                val s = v.toPhpString(ctx)
                if (others.all { other -> other.values().any { it.toPhpString(ctx) == s } }) {
                    out[k] = v
                }
            }
            out
        },
        PhpFunction("array_intersect_key") { _, args ->
            val first = args.getOrNull(0)?.get() as? PhpValue.PhpArray ?: return@PhpFunction PhpValue.PhpArray()
            val others = args.drop(1).mapNotNull { it.get() as? PhpValue.PhpArray }
            val out = PhpValue.PhpArray()
            for ((k, v) in first.entriesList()) {
                if (others.all { it.containsKey(k) }) out[k] = v
            }
            out
        },
        PhpFunction("array_intersect_assoc") { ctx, args ->
            val first = args.getOrNull(0)?.get() as? PhpValue.PhpArray ?: return@PhpFunction PhpValue.PhpArray()
            val others = args.drop(1).mapNotNull { it.get() as? PhpValue.PhpArray }
            val out = PhpValue.PhpArray()
            for ((k, v) in first.entriesList()) {
                val s = v.toPhpString(ctx)
                if (others.all { other -> other[k]?.toPhpString(ctx) == s }) out[k] = v
            }
            out
        },
        PhpFunction("array_diff") { ctx, args ->
            val first = args.getOrNull(0)?.get() as? PhpValue.PhpArray ?: return@PhpFunction PhpValue.PhpArray()
            val excluded = args.drop(1).mapNotNull { it.get() as? PhpValue.PhpArray }
                .flatMapTo(HashSet()) { arr -> arr.values().map { it.toPhpString(ctx) } }
            val out = PhpValue.PhpArray()
            for ((k, v) in first.entriesList()) {
                if (v.toPhpString(ctx) !in excluded) out[k] = v
            }
            out
        },
        PhpFunction("array_diff_key") { _, args ->
            val first = args.getOrNull(0)?.get() as? PhpValue.PhpArray ?: return@PhpFunction PhpValue.PhpArray()
            val others = args.drop(1).mapNotNull { it.get() as? PhpValue.PhpArray }
            val out = PhpValue.PhpArray()
            for ((k, v) in first.entriesList()) {
                if (others.none { it.containsKey(k) }) out[k] = v
            }
            out
        },
        PhpFunction("array_diff_assoc") { ctx, args ->
            val first = args.getOrNull(0)?.get() as? PhpValue.PhpArray ?: return@PhpFunction PhpValue.PhpArray()
            val others = args.drop(1).mapNotNull { it.get() as? PhpValue.PhpArray }
            val out = PhpValue.PhpArray()
            for ((k, v) in first.entriesList()) {
                val s = v.toPhpString(ctx)
                if (others.none { it[k]?.toPhpString(ctx) == s }) out[k] = v
            }
            out
        },
        PhpFunction("array_slice") { _, args ->
            val arr = args.getOrNull(0)?.get() as? PhpValue.PhpArray ?: return@PhpFunction PhpValue.PhpArray()
            val offsetRaw = args.getOrNull(1)?.get()?.toPhpInt()?.toInt() ?: 0
            val lengthArg = args.getOrNull(2)?.get()
            val preserveKeys = args.getOrNull(3)?.get()?.isTruthy() == true
            val entries = arr.entriesList()
            val total = entries.size
            val start = (if (offsetRaw < 0) total + offsetRaw else offsetRaw).coerceIn(0, total)
            val end = when {
                lengthArg == null || lengthArg is PhpValue.PhpNull -> total
                else -> {
                    val len = lengthArg.toPhpInt().toInt()
                    if (len < 0) (total + len).coerceIn(start, total) else (start + len).coerceIn(start, total)
                }
            }
            val out = PhpValue.PhpArray(end - start)
            for (i in start until end) {
                val (k, v) = entries[i]
                if (preserveKeys || k is PhpValue.PhpArray.StrKey) {
                    out[k] = v
                } else {
                    out.append(v)
                }
            }
            out
        },
        PhpFunction("array_splice", parameters = listOf(
            PhpParameterMeta("array", 0, byRef = true),
            PhpParameterMeta("offset", 1),
            PhpParameterMeta("length", 2, isOptional = true, hasDefault = true),
            PhpParameterMeta("replacement", 3, isOptional = true, hasDefault = true)
        )) { _, args ->
            val ref = args.getOrNull(0) ?: return@PhpFunction PhpValue.PhpArray()
            val arr = ref.get() as? PhpValue.PhpArray ?: return@PhpFunction PhpValue.PhpArray()
            val entries = arr.entriesList()
            val total = entries.size
            val offsetRaw = args.getOrNull(1)?.get()?.toPhpInt()?.toInt() ?: 0
            val start = (if (offsetRaw < 0) total + offsetRaw else offsetRaw).coerceIn(0, total)
            val lengthArg = args.getOrNull(2)?.get()
            val end = when {
                lengthArg == null || lengthArg is PhpValue.PhpNull -> total
                else -> {
                    val len = lengthArg.toPhpInt().toInt()
                    if (len < 0) (total + len).coerceIn(start, total) else (start + len).coerceIn(start, total)
                }
            }
            val replacementVal = args.getOrNull(3)?.get()
            val replacementList: List<Pair<PhpValue.PhpArray.Key, PhpValue>> = when (replacementVal) {
                null, PhpValue.PhpNull -> emptyList()
                is PhpValue.PhpArray -> replacementVal.entriesList()
                else -> listOf(PhpValue.PhpArray.IntKey(0L) to replacementVal)
            }

            val removed = PhpValue.PhpArray(end - start)
            for (i in start until end) {
                val (k, v) = entries[i]
                if (k is PhpValue.PhpArray.StrKey) removed[k] = v else removed.append(v)
            }

            val rebuilt = ArrayList<Pair<PhpValue.PhpArray.Key, PhpValue>>()
            var nextInt = 0L
            fun addReindexed(k: PhpValue.PhpArray.Key, v: PhpValue) {
                when (k) {
                    is PhpValue.PhpArray.IntKey -> rebuilt.add(PhpValue.PhpArray.IntKey(nextInt++) to v)
                    is PhpValue.PhpArray.StrKey -> rebuilt.add(k to v)
                }
            }
            for (i in 0 until start) addReindexed(entries[i].first, entries[i].second)
            for ((_, rv) in replacementList) rebuilt.add(PhpValue.PhpArray.IntKey(nextInt++) to rv)
            for (i in end until total) addReindexed(entries[i].first, entries[i].second)

            arr.replaceAllEntries(rebuilt)
            removed
        },
        PhpFunction("array_push", parameters = listOf(PhpParameterMeta("array", 0, byRef = true))) { _, args ->
            val ref = args.getOrNull(0) ?: return@PhpFunction PhpValue.PhpInt(0L)
            val arr = ref.get() as? PhpValue.PhpArray ?: return@PhpFunction PhpValue.PhpInt(0L)
            for (i in 1 until args.size) {
                arr.append(args[i].get())
            }
            PhpValue.PhpInt(arr.size.toLong())
        },
        PhpFunction("array_pop", parameters = listOf(PhpParameterMeta("array", 0, byRef = true))) { _, args ->
            val ref = args.getOrNull(0) ?: return@PhpFunction PhpValue.PhpNull
            val arr = ref.get() as? PhpValue.PhpArray ?: return@PhpFunction PhpValue.PhpNull
            arr.popLast() ?: PhpValue.PhpNull
        },
        PhpFunction("array_shift", parameters = listOf(PhpParameterMeta("array", 0, byRef = true))) { _, args ->
            val ref = args.getOrNull(0) ?: return@PhpFunction PhpValue.PhpNull
            val arr = ref.get() as? PhpValue.PhpArray ?: return@PhpFunction PhpValue.PhpNull
            arr.shiftFirst() ?: PhpValue.PhpNull
        },
        PhpFunction("array_unshift", parameters = listOf(PhpParameterMeta("array", 0, byRef = true))) { _, args ->
            val ref = args.getOrNull(0) ?: return@PhpFunction PhpValue.PhpInt(0L)
            val arr = ref.get() as? PhpValue.PhpArray ?: return@PhpFunction PhpValue.PhpInt(0L)
            val toAdd = if (args.size > 1) args.subList(1, args.size).map { it.get() } else emptyList()
            PhpValue.PhpInt(arr.unshiftAll(toAdd).toLong())
        },
        PhpFunction("array_pad") { _, args ->
            val arr = args.getOrNull(0)?.get() as? PhpValue.PhpArray ?: return@PhpFunction PhpValue.PhpArray()
            val length = args.getOrNull(1)?.get()?.toPhpInt()?.toInt() ?: 0
            val value = args.getOrNull(2)?.get() ?: PhpValue.PhpNull
            val targetSize = kotlin.math.abs(length)
            if (targetSize <= arr.size) return@PhpFunction arr.copyDetached()
            val padCount = targetSize - arr.size
            val out = PhpValue.PhpArray(targetSize)
            if (length < 0) {
                repeat(padCount) { out.append(value) }
                for ((k, v) in arr.entriesList()) {
                    if (k is PhpValue.PhpArray.StrKey) out[k] = v else out.append(v)
                }
            } else {
                for ((k, v) in arr.entriesList()) {
                    if (k is PhpValue.PhpArray.StrKey) out[k] = v else out.append(v)
                }
                repeat(padCount) { out.append(value) }
            }
            out
        },
        PhpFunction("array_chunk") { _, args ->
            val arr = args.getOrNull(0)?.get() as? PhpValue.PhpArray ?: return@PhpFunction PhpValue.PhpArray()
            val length = args.getOrNull(1)?.get()?.toPhpInt()?.toInt() ?: 1
            if (length < 1) throw PhpValueError("array_chunk(): Argument #2 (\$length) must be greater than 0")
            val preserveKeys = args.getOrNull(2)?.get()?.isTruthy() == true
            val out = PhpValue.PhpArray()
            val entries = arr.entriesList()
            var i = 0
            while (i < entries.size) {
                val chunk = PhpValue.PhpArray(length)
                val end = minOf(entries.size, i + length)
                for (j in i until end) {
                    val (k, v) = entries[j]
                    if (preserveKeys) chunk[k] = v else chunk.append(v)
                }
                out.append(chunk)
                i += length
            }
            out
        },
        PhpFunction("array_unique") { ctx, args ->
            val arr = args.getOrNull(0)?.get() as? PhpValue.PhpArray ?: return@PhpFunction PhpValue.PhpArray()
            val flags = args.getOrNull(1)?.get()?.toPhpInt()?.toInt() ?: SORT_STRING
            val out = PhpValue.PhpArray()
            val seenStrings = HashSet<String>()
            val seenNumbers = HashSet<Double>()
            val seenValues = mutableListOf<PhpValue>()
            for ((k, v) in arr.entriesList()) {
                val isDup = when (flags) {
                    SORT_NUMERIC -> !seenNumbers.add(v.toPhpFloat())
                    SORT_REGULAR -> {
                        val dup = seenValues.any { it.looseEquals(v) }
                        if (!dup) seenValues.add(v)
                        dup
                    }
                    else -> !seenStrings.add(v.toPhpString(ctx))
                }
                if (!isDup) out[k] = v
            }
            out
        },
        PhpFunction("array_column") { ctx, args ->
            val arr = args.getOrNull(0)?.get() as? PhpValue.PhpArray ?: return@PhpFunction PhpValue.PhpArray()
            val columnKeyVal = args.getOrNull(1)?.get()
            val indexKeyVal = args.getOrNull(2)?.get()
            val out = PhpValue.PhpArray()
            for (row in arr.values()) {
                val extracted: PhpValue? = when {
                    columnKeyVal == null || columnKeyVal is PhpValue.PhpNull -> row
                    row is PhpValue.PhpArray -> row.getByPhpKey(columnKeyVal)
                    row is PhpValue.PhpObject -> row.readPropertyRaw(columnKeyVal.toPhpString(ctx))
                    else -> null
                }
                if (extracted == null) continue
                val targetKeyVal = when {
                    indexKeyVal == null || indexKeyVal is PhpValue.PhpNull -> null
                    row is PhpValue.PhpArray -> row.getByPhpKey(indexKeyVal)
                    row is PhpValue.PhpObject -> row.readPropertyRaw(indexKeyVal.toPhpString(ctx))
                    else -> null
                }
                if (targetKeyVal != null) {
                    val key = PhpValue.PhpArray.normalizeKey(targetKeyVal) ?: PhpValue.PhpArray.StrKey(targetKeyVal.toPhpString(ctx))
                    out[key] = extracted
                } else {
                    out.append(extracted)
                }
            }
            out
        },
        PhpFunction("array_change_key_case") { _, args ->
            val arr = args.getOrNull(0)?.get() as? PhpValue.PhpArray ?: return@PhpFunction PhpValue.PhpArray()
            val toUpper = (args.getOrNull(1)?.get()?.toPhpInt()?.toInt() ?: CASE_LOWER) == CASE_UPPER
            val out = PhpValue.PhpArray(arr.size)
            for ((k, v) in arr.entriesList()) {
                val newKey = when (k) {
                    is PhpValue.PhpArray.IntKey -> k
                    is PhpValue.PhpArray.StrKey -> PhpValue.PhpArray.StrKey(if (toUpper) k.value.uppercase() else k.value.lowercase())
                }
                out[newKey] = v
            }
            out
        },
        PhpFunction("array_key_first") { _, args ->
            val arr = args.getOrNull(0)?.get() as? PhpValue.PhpArray ?: return@PhpFunction PhpValue.PhpNull
            val first = arr.keys().firstOrNull() ?: return@PhpFunction PhpValue.PhpNull
            PhpValue.PhpArray.keyToPhpValue(first)
        },
        PhpFunction("array_key_last") { _, args ->
            val arr = args.getOrNull(0)?.get() as? PhpValue.PhpArray ?: return@PhpFunction PhpValue.PhpNull
            val last = arr.keys().lastOrNull() ?: return@PhpFunction PhpValue.PhpNull
            PhpValue.PhpArray.keyToPhpValue(last)
        },
        PhpFunction("array_is_list") { _, args ->
            val arr = args.getOrNull(0)?.get() as? PhpValue.PhpArray ?: return@PhpFunction PhpValue.PhpBool.FALSE
            PhpValue.PhpBool.of(arr.isList())
        },
        PhpFunction("array_sum") { _, args ->
            val arr = args.getOrNull(0)?.get() as? PhpValue.PhpArray ?: return@PhpFunction PhpValue.PhpInt(0L)
            var intSum = 0L
            var floatSum = 0.0
            var useFloat = false
            for (v in arr.values()) {
                if (v is PhpValue.PhpFloat || (v is PhpValue.PhpString && v.asUtf8String().contains('.'))) {
                    if (!useFloat) {
                        floatSum = intSum.toDouble()
                        useFloat = true
                    }
                    floatSum += v.toPhpFloat()
                } else {
                    if (useFloat) floatSum += v.toPhpFloat() else intSum += v.toPhpInt()
                }
            }
            if (useFloat) PhpValue.PhpFloat(floatSum) else PhpValue.PhpInt(intSum)
        },
        PhpFunction("array_product") { _, args ->
            val arr = args.getOrNull(0)?.get() as? PhpValue.PhpArray ?: return@PhpFunction PhpValue.PhpInt(1L)
            var intProd = 1L
            var floatProd = 1.0
            var useFloat = false
            for (v in arr.values()) {
                if (v is PhpValue.PhpFloat) {
                    if (!useFloat) {
                        floatProd = intProd.toDouble()
                        useFloat = true
                    }
                    floatProd *= v.toPhpFloat()
                } else {
                    if (useFloat) floatProd *= v.toPhpFloat() else intProd *= v.toPhpInt()
                }
            }
            if (useFloat) PhpValue.PhpFloat(floatProd) else PhpValue.PhpInt(intProd)
        },
        PhpFunction("array_count_values") { ctx, args ->
            val arr = args.getOrNull(0)?.get() as? PhpValue.PhpArray ?: return@PhpFunction PhpValue.PhpArray()
            val counts = PhpValue.PhpArray()
            for (v in arr.values()) {
                val key = when (v) {
                    is PhpValue.PhpInt -> PhpValue.PhpArray.IntKey(v.value)
                    is PhpValue.PhpString -> PhpValue.PhpArray.normalizeStringKey(v.asUtf8String())
                    else -> {
                        ctx.triggerError("array_count_values(): Can only count string and integer values", com.nexustools.kphp.runtime.PhpError.E_WARNING)
                        continue
                    }
                }
                val prev = counts[key]?.toPhpInt() ?: 0L
                counts[key] = PhpValue.PhpInt(prev + 1L)
            }
            counts
        },
        // Sorting functions
        PhpFunction("sort", parameters = listOf(PhpParameterMeta("array", 0, byRef = true))) { ctx, args ->
            sortValues(ctx, args, descending = false, maintainAssociation = false)
        },
        PhpFunction("rsort", parameters = listOf(PhpParameterMeta("array", 0, byRef = true))) { ctx, args ->
            sortValues(ctx, args, descending = true, maintainAssociation = false)
        },
        PhpFunction("asort", parameters = listOf(PhpParameterMeta("array", 0, byRef = true))) { ctx, args ->
            sortValues(ctx, args, descending = false, maintainAssociation = true)
        },
        PhpFunction("arsort", parameters = listOf(PhpParameterMeta("array", 0, byRef = true))) { ctx, args ->
            sortValues(ctx, args, descending = true, maintainAssociation = true)
        },
        PhpFunction("ksort", parameters = listOf(PhpParameterMeta("array", 0, byRef = true))) { ctx, args ->
            sortKeys(ctx, args, descending = false)
        },
        PhpFunction("krsort", parameters = listOf(PhpParameterMeta("array", 0, byRef = true))) { ctx, args ->
            sortKeys(ctx, args, descending = true)
        },
        PhpFunction("natsort", parameters = listOf(PhpParameterMeta("array", 0, byRef = true))) { ctx, args ->
            sortValues(ctx, args, descending = false, maintainAssociation = true, forcedFlags = SORT_NATURAL)
        },
        PhpFunction("natcasesort", parameters = listOf(PhpParameterMeta("array", 0, byRef = true))) { ctx, args ->
            sortValues(ctx, args, descending = false, maintainAssociation = true, forcedFlags = SORT_NATURAL or SORT_FLAG_CASE)
        },
        PhpFunction("usort", parameters = listOf(PhpParameterMeta("array", 0, byRef = true), PhpParameterMeta("callback", 1))) { ctx, args ->
            userSortValues(ctx, args, maintainAssociation = false)
        },
        PhpFunction("uasort", parameters = listOf(PhpParameterMeta("array", 0, byRef = true), PhpParameterMeta("callback", 1))) { ctx, args ->
            userSortValues(ctx, args, maintainAssociation = true)
        },
        PhpFunction("uksort", parameters = listOf(PhpParameterMeta("array", 0, byRef = true), PhpParameterMeta("callback", 1))) { ctx, args ->
            userSortKeys(ctx, args)
        },
        // Functional combinators
        PhpFunction("array_map") { ctx, args ->
            val callback = args.getOrNull(0)?.get() ?: PhpValue.PhpNull
            val arrays = args.drop(1).map { it.get() as? PhpValue.PhpArray ?: PhpValue.PhpArray() }
            if (arrays.isEmpty()) return@PhpFunction PhpValue.PhpArray()
            if (arrays.size == 1 && callback is PhpValue.PhpNull) {
                return@PhpFunction arrays[0].copyDetached()
            }
            if (arrays.size == 1) {
                val arr = arrays[0]
                val out = PhpValue.PhpArray(arr.size)
                for ((k, v) in arr.entriesList()) {
                    val mapped = if (callback is PhpValue.PhpNull) v else ctx.callCallable(callback, listOf(PhpLiteralCell(v)))
                    out[k] = mapped
                }
                return@PhpFunction out
            }
            val iterators = arrays.map { it.values() }
            val maxLen = iterators.maxOf { it.size }
            val out = PhpValue.PhpArray(maxLen)
            for (i in 0 until maxLen) {
                val callArgs = iterators.map { list -> PhpLiteralCell(list.getOrNull(i) ?: PhpValue.PhpNull) }
                val mapped = if (callback is PhpValue.PhpNull) {
                    PhpValue.PhpArray().apply { for (a in callArgs) append(a.get()) }
                } else {
                    ctx.callCallable(callback, callArgs)
                }
                out.append(mapped)
            }
            out
        },
        PhpFunction("array_filter") { ctx, args ->
            val arr = args.getOrNull(0)?.get() as? PhpValue.PhpArray ?: return@PhpFunction PhpValue.PhpArray()
            val callback = args.getOrNull(1)?.get()
            val mode = args.getOrNull(2)?.get()?.toPhpInt()?.toInt() ?: 0
            val out = PhpValue.PhpArray()
            for ((k, v) in arr.entriesList()) {
                val keep = if (callback == null || callback is PhpValue.PhpNull) {
                    v.isTruthy()
                } else {
                    val kVal = PhpValue.PhpArray.keyToPhpValue(k)
                    val callArgs = when (mode) {
                        ARRAY_FILTER_USE_KEY -> listOf(PhpLiteralCell(kVal))
                        ARRAY_FILTER_USE_BOTH -> listOf(PhpLiteralCell(v), PhpLiteralCell(kVal))
                        else -> listOf(PhpLiteralCell(v))
                    }
                    ctx.callCallable(callback, callArgs).isTruthy()
                }
                if (keep) out[k] = v
            }
            out
        },
        PhpFunction("array_reduce") { ctx, args ->
            val arr = args.getOrNull(0)?.get() as? PhpValue.PhpArray ?: return@PhpFunction PhpValue.PhpNull
            val callback = args.getOrNull(1)?.get() ?: PhpValue.PhpNull
            var carry = args.getOrNull(2)?.get() ?: PhpValue.PhpNull
            for (v in arr.values()) {
                carry = ctx.callCallable(callback, listOf(PhpLiteralCell(carry), PhpLiteralCell(v)))
            }
            carry
        },
        PhpFunction("array_all") { ctx, args ->
            val arr = args.getOrNull(0)?.get() as? PhpValue.PhpArray ?: return@PhpFunction PhpValue.PhpBool.TRUE
            val callback = args.getOrNull(1)?.get() ?: PhpValue.PhpNull
            for ((k, v) in arr.entriesList()) {
                val ok = ctx.callCallable(callback, listOf(PhpLiteralCell(v), PhpLiteralCell(PhpValue.PhpArray.keyToPhpValue(k)))).isTruthy()
                if (!ok) return@PhpFunction PhpValue.PhpBool.FALSE
            }
            PhpValue.PhpBool.TRUE
        },
        PhpFunction("array_any") { ctx, args ->
            val arr = args.getOrNull(0)?.get() as? PhpValue.PhpArray ?: return@PhpFunction PhpValue.PhpBool.FALSE
            val callback = args.getOrNull(1)?.get() ?: PhpValue.PhpNull
            for ((k, v) in arr.entriesList()) {
                val ok = ctx.callCallable(callback, listOf(PhpLiteralCell(v), PhpLiteralCell(PhpValue.PhpArray.keyToPhpValue(k)))).isTruthy()
                if (ok) return@PhpFunction PhpValue.PhpBool.TRUE
            }
            PhpValue.PhpBool.FALSE
        },
        PhpFunction("array_find") { ctx, args ->
            val arr = args.getOrNull(0)?.get() as? PhpValue.PhpArray ?: return@PhpFunction PhpValue.PhpNull
            val callback = args.getOrNull(1)?.get() ?: PhpValue.PhpNull
            for ((k, v) in arr.entriesList()) {
                val ok = ctx.callCallable(callback, listOf(PhpLiteralCell(v), PhpLiteralCell(PhpValue.PhpArray.keyToPhpValue(k)))).isTruthy()
                if (ok) return@PhpFunction v
            }
            PhpValue.PhpNull
        },
        PhpFunction("array_find_key") { ctx, args ->
            val arr = args.getOrNull(0)?.get() as? PhpValue.PhpArray ?: return@PhpFunction PhpValue.PhpNull
            val callback = args.getOrNull(1)?.get() ?: PhpValue.PhpNull
            for ((k, v) in arr.entriesList()) {
                val kVal = PhpValue.PhpArray.keyToPhpValue(k)
                val ok = ctx.callCallable(callback, listOf(PhpLiteralCell(v), PhpLiteralCell(kVal))).isTruthy()
                if (ok) return@PhpFunction kVal
            }
            PhpValue.PhpNull
        },
        PhpFunction("array_walk", parameters = listOf(PhpParameterMeta("array", 0, byRef = true), PhpParameterMeta("callback", 1))) { ctx, args ->
            val arr = args.getOrNull(0)?.get() as? PhpValue.PhpArray ?: return@PhpFunction PhpValue.PhpBool.FALSE
            val callback = args.getOrNull(1)?.get() ?: return@PhpFunction PhpValue.PhpBool.FALSE
            val userData = args.getOrNull(2)?.get()
            for (k in arr.keys()) {
                val valRef = arr.getOrCreateRef(k)
                val kCell = PhpLiteralCell(PhpValue.PhpArray.keyToPhpValue(k))
                val callArgs = if (userData != null) listOf(valRef, kCell, PhpLiteralCell(userData)) else listOf(valRef, kCell)
                ctx.callCallable(callback, callArgs)
            }
            PhpValue.PhpBool.TRUE
        },
        PhpFunction("array_walk_recursive", parameters = listOf(PhpParameterMeta("array", 0, byRef = true), PhpParameterMeta("callback", 1))) { ctx, args ->
            val arr = args.getOrNull(0)?.get() as? PhpValue.PhpArray ?: return@PhpFunction PhpValue.PhpBool.FALSE
            val callback = args.getOrNull(1)?.get() ?: return@PhpFunction PhpValue.PhpBool.FALSE
            val userData = args.getOrNull(2)?.get()
            fun walk(target: PhpValue.PhpArray) {
                for (k in target.keys()) {
                    val v = target[k] ?: continue
                    if (v is PhpValue.PhpArray) {
                        walk(v)
                    } else {
                        val valRef = target.getOrCreateRef(k)
                        val kCell = PhpLiteralCell(PhpValue.PhpArray.keyToPhpValue(k))
                        val callArgs = if (userData != null) listOf(valRef, kCell, PhpLiteralCell(userData)) else listOf(valRef, kCell)
                        ctx.callCallable(callback, callArgs)
                    }
                }
            }
            walk(arr)
            PhpValue.PhpBool.TRUE
        },
        PhpFunction("iterator_to_array") { ctx, args ->
            val iterator = args.getOrNull(0)?.get() ?: PhpValue.PhpNull
            val preserveKeys = args.getOrNull(1)?.get()?.isTruthy() ?: true
            when (iterator) {
                is PhpValue.PhpArray -> if (preserveKeys) iterator.copyDetached() else PhpValue.PhpArray().apply {
                    for (v in iterator.values()) append(v)
                }
                is PhpValue.PhpGenerator -> {
                    val out = PhpValue.PhpArray()
                    iterator.rewind()
                    while (iterator.valid()) {
                        val v = iterator.current()
                        if (preserveKeys) {
                            val k = PhpValue.PhpArray.normalizeKey(iterator.key()) ?: PhpValue.PhpArray.StrKey(iterator.key().toPhpString(ctx))
                            out[k] = v
                        } else {
                            out.append(v)
                        }
                        iterator.next()
                    }
                    out
                }
                is PhpValue.PhpObject -> {
                    val out = PhpValue.PhpArray()
                    if (iterator.classMeta.implementsInterfaceCanonical(PhpProtocolNames.ITERATOR)) {
                        ctx.callMethodCanonical(iterator, PhpProtocolNames.REWIND, emptyList())
                        while (ctx.callMethodCanonical(iterator, PhpProtocolNames.VALID, emptyList()).isTruthy()) {
                            val v = ctx.callMethodCanonical(iterator, PhpProtocolNames.CURRENT, emptyList())
                            if (preserveKeys) {
                                val rawKey = ctx.callMethodCanonical(iterator, PhpProtocolNames.KEY, emptyList())
                                val k = PhpValue.PhpArray.normalizeKey(rawKey) ?: PhpValue.PhpArray.StrKey(rawKey.toPhpString(ctx))
                                out[k] = v
                            } else {
                                out.append(v)
                            }
                            ctx.callMethodCanonical(iterator, PhpProtocolNames.NEXT, emptyList())
                        }
                    } else {
                        for ((k, v) in iterator.publicPropertyEntries()) {
                            if (preserveKeys) out[k] = v else out.append(v)
                        }
                    }
                    out
                }
                else -> PhpValue.PhpArray()
            }
        },
        // Internal array cursor functions
        PhpFunction("current", parameters = listOf(PhpParameterMeta("array", 0, byRef = true))) { _, args ->
            val arr = args.getOrNull(0)?.get() as? PhpValue.PhpArray ?: return@PhpFunction PhpValue.PhpBool.FALSE
            arr.currentEntry()?.second ?: PhpValue.PhpBool.FALSE
        },
        PhpFunction("pos", parameters = listOf(PhpParameterMeta("array", 0, byRef = true))) { _, args ->
            val arr = args.getOrNull(0)?.get() as? PhpValue.PhpArray ?: return@PhpFunction PhpValue.PhpBool.FALSE
            arr.currentEntry()?.second ?: PhpValue.PhpBool.FALSE
        },
        PhpFunction("key", parameters = listOf(PhpParameterMeta("array", 0, byRef = true))) { _, args ->
            val arr = args.getOrNull(0)?.get() as? PhpValue.PhpArray ?: return@PhpFunction PhpValue.PhpNull
            val entry = arr.currentEntry() ?: return@PhpFunction PhpValue.PhpNull
            PhpValue.PhpArray.keyToPhpValue(entry.first)
        },
        PhpFunction("reset", parameters = listOf(PhpParameterMeta("array", 0, byRef = true))) { _, args ->
            val arr = args.getOrNull(0)?.get() as? PhpValue.PhpArray ?: return@PhpFunction PhpValue.PhpBool.FALSE
            arr.resetPointer() ?: PhpValue.PhpBool.FALSE
        },
        PhpFunction("end", parameters = listOf(PhpParameterMeta("array", 0, byRef = true))) { _, args ->
            val arr = args.getOrNull(0)?.get() as? PhpValue.PhpArray ?: return@PhpFunction PhpValue.PhpBool.FALSE
            arr.endPointer() ?: PhpValue.PhpBool.FALSE
        },
        PhpFunction("next", parameters = listOf(PhpParameterMeta("array", 0, byRef = true))) { _, args ->
            val arr = args.getOrNull(0)?.get() as? PhpValue.PhpArray ?: return@PhpFunction PhpValue.PhpBool.FALSE
            arr.nextPointer() ?: PhpValue.PhpBool.FALSE
        },
        PhpFunction("prev", parameters = listOf(PhpParameterMeta("array", 0, byRef = true))) { _, args ->
            val arr = args.getOrNull(0)?.get() as? PhpValue.PhpArray ?: return@PhpFunction PhpValue.PhpBool.FALSE
            arr.prevPointer() ?: PhpValue.PhpBool.FALSE
        },
        PhpFunction("each", parameters = listOf(PhpParameterMeta("array", 0, byRef = true))) { _, args ->
            val arr = args.getOrNull(0)?.get() as? PhpValue.PhpArray ?: return@PhpFunction PhpValue.PhpBool.FALSE
            val (k, v) = arr.currentEntry() ?: return@PhpFunction PhpValue.PhpBool.FALSE
            arr.nextPointer()
            val kVal = PhpValue.PhpArray.keyToPhpValue(k)
            val res = PhpValue.PhpArray()
            res[1L] = v
            res["value"] = v
            res[0L] = kVal
            res["key"] = kVal
            res
        }
    )

    fun register(engine: PhpEngine) {
        engine.registerConstant("CASE_LOWER", PhpValue.PhpInt(CASE_LOWER.toLong()))
        engine.registerConstant("CASE_UPPER", PhpValue.PhpInt(CASE_UPPER.toLong()))
        engine.registerConstant("COUNT_NORMAL", PhpValue.PhpInt(COUNT_NORMAL.toLong()))
        engine.registerConstant("COUNT_RECURSIVE", PhpValue.PhpInt(COUNT_RECURSIVE.toLong()))
        engine.registerConstant("SORT_REGULAR", PhpValue.PhpInt(SORT_REGULAR.toLong()))
        engine.registerConstant("SORT_NUMERIC", PhpValue.PhpInt(SORT_NUMERIC.toLong()))
        engine.registerConstant("SORT_STRING", PhpValue.PhpInt(SORT_STRING.toLong()))
        engine.registerConstant("SORT_LOCALE_STRING", PhpValue.PhpInt(SORT_LOCALE_STRING.toLong()))
        engine.registerConstant("SORT_NATURAL", PhpValue.PhpInt(SORT_NATURAL.toLong()))
        engine.registerConstant("SORT_FLAG_CASE", PhpValue.PhpInt(SORT_FLAG_CASE.toLong()))
        engine.registerConstant("SORT_ASC", PhpValue.PhpInt(SORT_ASC.toLong()))
        engine.registerConstant("SORT_DESC", PhpValue.PhpInt(SORT_DESC.toLong()))
        engine.registerConstant("ARRAY_FILTER_USE_BOTH", PhpValue.PhpInt(ARRAY_FILTER_USE_BOTH.toLong()))
        engine.registerConstant("ARRAY_FILTER_USE_KEY", PhpValue.PhpInt(ARRAY_FILTER_USE_KEY.toLong()))
        engine.registerFunctions(functions)
    }

    private fun countImpl(ctx: PhpContext, args: List<PhpReference>): PhpValue.PhpInt {
        val target = args.getOrNull(0)?.get() ?: PhpValue.PhpNull
        val mode = args.getOrNull(1)?.get()?.toPhpInt()?.toInt() ?: COUNT_NORMAL
        fun countRecursive(arr: PhpValue.PhpArray): Long {
            var total = 0L
            for (v in arr.values()) {
                total++
                if (v is PhpValue.PhpArray) total += countRecursive(v)
            }
            return total
        }
        val n = when (target) {
            is PhpValue.PhpArray -> if (mode == COUNT_RECURSIVE) countRecursive(target) else target.size.toLong()
            is PhpValue.PhpObject -> {
                if (target.classMeta.implementsInterfaceCanonical(PhpProtocolNames.COUNTABLE)) {
                    ctx.callMethodCanonical(target, "count", emptyList()).toPhpInt()
                } else {
                    1L
                }
            }
            PhpValue.PhpNull -> 0L
            else -> 1L
        }
        return PhpValue.PhpInt.of(n)
    }

    private fun keyExistsImpl(args: List<PhpReference>): PhpValue.PhpBool {
        val keyVal = args.getOrNull(0)?.get() ?: PhpValue.PhpNull
        val search = args.getOrNull(1)?.get()
        if (search is PhpValue.PhpArray) {
            return PhpValue.PhpBool.of(search.containsKey(keyVal))
        }
        if (search is PhpValue.PhpObject) {
            return PhpValue.PhpBool.of(search.hasProperty(keyVal.toPhpString()))
        }
        return PhpValue.PhpBool.FALSE
    }

    private fun mergeRecursivePair(left: PhpValue.PhpArray, right: PhpValue.PhpArray): PhpValue.PhpArray {
        val out = left.copyDetached()
        for ((k, v) in right.entriesList()) {
            when (k) {
                is PhpValue.PhpArray.IntKey -> out.append(v)
                is PhpValue.PhpArray.StrKey -> {
                    val existing = out[k]
                    if (existing is PhpValue.PhpArray && v is PhpValue.PhpArray) {
                        out[k] = mergeRecursivePair(existing, v)
                    } else if (existing != null) {
                        val combined = if (existing is PhpValue.PhpArray) existing.copyDetached() else PhpValue.PhpArray.listOf(existing)
                        if (v is PhpValue.PhpArray) {
                            for ((ck, cv) in v.entriesList()) {
                                if (ck is PhpValue.PhpArray.StrKey) combined[ck] = cv else combined.append(cv)
                            }
                        } else {
                            combined.append(v)
                        }
                        out[k] = combined
                    } else {
                        out[k] = v
                    }
                }
            }
        }
        return out
    }

    private fun replaceRecursivePair(left: PhpValue.PhpArray, right: PhpValue.PhpArray): PhpValue.PhpArray {
        val out = left.copyDetached()
        for ((k, v) in right.entriesList()) {
            val existing = out[k]
            out[k] = if (existing is PhpValue.PhpArray && v is PhpValue.PhpArray) {
                replaceRecursivePair(existing, v)
            } else {
                v
            }
        }
        return out
    }

    private fun rangeImpl(ctx: PhpContext, start: PhpValue, end: PhpValue, stepArg: PhpValue?): PhpValue.PhpArray {
        val out = PhpValue.PhpArray()
        if (start is PhpValue.PhpString && end is PhpValue.PhpString &&
            start.byteLength == 1 && end.byteLength == 1 &&
            !start.isNumericStrict() && !end.isNumericStrict()
        ) {
            val s = start.getByte(0)
            val e = end.getByte(0)
            val step = (stepArg?.takeIf { it !is PhpValue.PhpNull }?.toPhpInt()?.toInt() ?: 1).let { kotlin.math.abs(it).coerceAtLeast(1) }
            if (s <= e) {
                var c = s
                while (c <= e) { out.append(PhpValue.PhpString.fromBytes(byteArrayOf(c.toByte()))); c += step }
            } else {
                var c = s
                while (c >= e) { out.append(PhpValue.PhpString.fromBytes(byteArrayOf(c.toByte()))); c -= step }
            }
            return out
        }
        val isFloat = start is PhpValue.PhpFloat || end is PhpValue.PhpFloat || stepArg is PhpValue.PhpFloat
        if (isFloat) {
            val s = start.toPhpFloat()
            val e = end.toPhpFloat()
            val step = kotlin.math.abs(stepArg?.takeIf { it !is PhpValue.PhpNull }?.toPhpFloat() ?: 1.0)
            if (step == 0.0) throw PhpValueError("range(): Argument #3 (\$step) must not be 0")
            if (s <= e) {
                var cur = s
                while (cur <= e + 1e-12) { out.append(PhpValue.PhpFloat(cur)); cur += step }
            } else {
                var cur = s
                while (cur >= e - 1e-12) { out.append(PhpValue.PhpFloat(cur)); cur -= step }
            }
        } else {
            val s = start.toPhpInt()
            val e = end.toPhpInt()
            val step = kotlin.math.abs(stepArg?.takeIf { it !is PhpValue.PhpNull }?.toPhpInt() ?: 1L)
            if (step == 0L) throw PhpValueError("range(): Argument #3 (\$step) must not be 0")
            if (s <= e) {
                var cur = s
                while (cur <= e) { out.append(PhpValue.PhpInt(cur)); cur += step }
            } else {
                var cur = s
                while (cur >= e) { out.append(PhpValue.PhpInt(cur)); cur -= step }
            }
        }
        return out
    }

    private fun sortValues(
        ctx: PhpContext,
        args: List<PhpReference>,
        descending: Boolean,
        maintainAssociation: Boolean,
        forcedFlags: Int? = null
    ): PhpValue.PhpBool {
        val arr = args.getOrNull(0)?.get() as? PhpValue.PhpArray ?: return PhpValue.PhpBool.FALSE
        val flags = forcedFlags ?: (args.getOrNull(1)?.get()?.toPhpInt()?.toInt() ?: SORT_REGULAR)
        val sorted = arr.entriesList().sortedWith { a, b ->
            val cmp = compareByFlags(ctx, a.second, b.second, flags)
            if (descending) -cmp else cmp
        }
        if (maintainAssociation) {
            arr.replaceAllEntries(sorted, preserveNextIntKey = true)
        } else {
            val reindexed = sorted.mapIndexed { idx, (_, v) -> PhpValue.PhpArray.IntKey(idx.toLong()) to v }
            arr.replaceAllEntries(reindexed)
        }
        return PhpValue.PhpBool.TRUE
    }

    private fun sortKeys(
        ctx: PhpContext,
        args: List<PhpReference>,
        descending: Boolean
    ): PhpValue.PhpBool {
        val arr = args.getOrNull(0)?.get() as? PhpValue.PhpArray ?: return PhpValue.PhpBool.FALSE
        val flags = args.getOrNull(1)?.get()?.toPhpInt()?.toInt() ?: SORT_REGULAR
        val sorted = arr.entriesList().sortedWith { a, b ->
            val ka = PhpValue.PhpArray.keyToPhpValue(a.first)
            val kb = PhpValue.PhpArray.keyToPhpValue(b.first)
            val cmp = compareByFlags(ctx, ka, kb, flags)
            if (descending) -cmp else cmp
        }
        arr.replaceAllEntries(sorted, preserveNextIntKey = true)
        return PhpValue.PhpBool.TRUE
    }

    private fun userSortValues(
        ctx: PhpContext,
        args: List<PhpReference>,
        maintainAssociation: Boolean
    ): PhpValue.PhpBool {
        val arr = args.getOrNull(0)?.get() as? PhpValue.PhpArray ?: return PhpValue.PhpBool.FALSE
        val callback = args.getOrNull(1)?.get() ?: return PhpValue.PhpBool.FALSE
        val sorted = arr.entriesList().sortedWith { a, b ->
            ctx.callCallable(callback, listOf(PhpLiteralCell(a.second), PhpLiteralCell(b.second))).toPhpInt().toInt()
        }
        if (maintainAssociation) {
            arr.replaceAllEntries(sorted, preserveNextIntKey = true)
        } else {
            val reindexed = sorted.mapIndexed { idx, (_, v) -> PhpValue.PhpArray.IntKey(idx.toLong()) to v }
            arr.replaceAllEntries(reindexed)
        }
        return PhpValue.PhpBool.TRUE
    }

    private fun userSortKeys(ctx: PhpContext, args: List<PhpReference>): PhpValue.PhpBool {
        val arr = args.getOrNull(0)?.get() as? PhpValue.PhpArray ?: return PhpValue.PhpBool.FALSE
        val callback = args.getOrNull(1)?.get() ?: return PhpValue.PhpBool.FALSE
        val sorted = arr.entriesList().sortedWith { a, b ->
            val ka = PhpValue.PhpArray.keyToPhpValue(a.first)
            val kb = PhpValue.PhpArray.keyToPhpValue(b.first)
            ctx.callCallable(callback, listOf(PhpLiteralCell(ka), PhpLiteralCell(kb))).toPhpInt().toInt()
        }
        arr.replaceAllEntries(sorted, preserveNextIntKey = true)
        return PhpValue.PhpBool.TRUE
    }

    private fun compareByFlags(ctx: PhpContext, a: PhpValue, b: PhpValue, flags: Int): Int {
        val base = flags and 7
        val caseInsensitive = (flags and SORT_FLAG_CASE) != 0
        return when (base) {
            SORT_NUMERIC -> a.toPhpFloat().compareTo(b.toPhpFloat())
            SORT_STRING, SORT_LOCALE_STRING -> {
                val sa = a.toPhpString(ctx)
                val sb = b.toPhpString(ctx)
                if (caseInsensitive) sa.lowercase().compareTo(sb.lowercase()) else sa.compareTo(sb)
            }
            SORT_NATURAL -> naturalCmp(a.toPhpString(ctx), b.toPhpString(ctx), caseInsensitive)
            else -> a.phpCompare(b)
        }
    }

    private fun naturalCmp(a: String, b: String, caseInsensitive: Boolean): Int {
        var ia = 0
        var ib = 0
        while (ia < a.length && ib < b.length) {
            val ca = a[ia]
            val cb = b[ib]
            if (ca in '0'..'9' && cb in '0'..'9') {
                val sa = ia
                while (ia < a.length && a[ia] in '0'..'9') ia++
                val sb = ib
                while (ib < b.length && b[ib] in '0'..'9') ib++
                val numA = a.substring(sa, ia).trimStart('0').ifEmpty { "0" }
                val numB = b.substring(sb, ib).trimStart('0').ifEmpty { "0" }
                val cmp = if (numA.length != numB.length) numA.length.compareTo(numB.length) else numA.compareTo(numB)
                if (cmp != 0) return cmp
            } else {
                val x = if (caseInsensitive) ca.lowercaseChar() else ca
                val y = if (caseInsensitive) cb.lowercaseChar() else cb
                if (x != y) return x.compareTo(y)
                ia++
                ib++
            }
        }
        return (a.length - ia).compareTo(b.length - ib)
    }
}

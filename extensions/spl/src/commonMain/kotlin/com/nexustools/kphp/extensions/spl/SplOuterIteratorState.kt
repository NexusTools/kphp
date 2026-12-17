package com.nexustools.kphp.extensions.spl

import com.nexustools.knode.runtime.KNodePlatformLock
import com.nexustools.kphp.runtime.PhpContext
import com.nexustools.kphp.runtime.PhpExitSignal
import com.nexustools.kphp.runtime.PhpLiteralCell
import com.nexustools.kphp.runtime.PhpReference
import com.nexustools.kphp.runtime.PhpValue
import kotlin.coroutines.cancellation.CancellationException

/**
 * Backing state for outer/meta SPL iterators (`RecursiveIteratorIterator`, `FilterIterator`,
 * `RegexIterator`, and `RecursiveRegexIterator`).
 */
class SplOuterIteratorState(
    val kind: Kind,
    val innerIterator: PhpValue.PhpObject,
    val mode: Int = LEAVES_ONLY,
    val flags: Int = 0,
    val regexPattern: String = "",
    val regexMode: Int = REGEX_MATCH,
    val regexFlags: Int = 0,
    var pregFlags: Int = 0,
    var replacement: String = "",
    val allowRecursiveChildren: Boolean = false
) {
    enum class Kind {
        RECURSIVE_ITERATOR_ITERATOR,
        FILTER_ITERATOR,
        REGEX_ITERATOR
    }

    companion object {
        const val LEAVES_ONLY = 0
        const val SELF_FIRST = 1
        const val CHILD_FIRST = 2
        const val CATCH_GET_CHILD = 16

        const val REGEX_MATCH = 0
        const val REGEX_GET_MATCH = 1
        const val REGEX_ALL_MATCHES = 2
        const val REGEX_SPLIT = 3
        const val REGEX_REPLACE = 4
        const val USE_KEY = 1
        const val INVERT_MATCH = 2

        private const val REGEX_CACHE_MAX_ENTRIES = 256
        private val regexCacheLock = KNodePlatformLock()
        private val regexCache = LinkedHashMap<String, Regex>(64)

        private fun getOrCompilePhpRegex(pattern: String): Regex {
            regexCacheLock.withLock {
                regexCache.remove(pattern)?.let { hit ->
                    regexCache[pattern] = hit
                    return hit
                }
            }
            val compiled = compilePhpRegexUncached(pattern)
            regexCacheLock.withLock {
                regexCache.remove(pattern)
                regexCache[pattern] = compiled
                while (regexCache.size > REGEX_CACHE_MAX_ENTRIES) {
                    val eldest = regexCache.keys.firstOrNull() ?: break
                    regexCache.remove(eldest)
                }
            }
            return compiled
        }

        private fun compilePhpRegexUncached(pattern: String): Regex {
            if (pattern.length < 2) return Regex(pattern)
            val delim = pattern[0]
            val endDelim = when (delim) {
                '(' -> ')'
                '[' -> ']'
                '{' -> '}'
                '<' -> '>'
                else -> delim
            }
            var lastIdx = -1
            var i = 1
            while (i < pattern.length) {
                val ch = pattern[i]
                if (ch == '\\') {
                    i += 2
                    continue
                }
                if (ch == endDelim) {
                    lastIdx = i
                }
                i++
            }
            if (lastIdx <= 0) return Regex(pattern)
            val body = pattern.substring(1, lastIdx)
            val mods = pattern.substring(lastIdx + 1)
            val options = mutableSetOf<RegexOption>()
            if ('i' in mods) options.add(RegexOption.IGNORE_CASE)
            if ('m' in mods) options.add(RegexOption.MULTILINE)
            if ('s' in mods) options.add(RegexOption.DOT_MATCHES_ALL)
            return Regex(body, options)
        }
    }

    private var cachedCompiledRegexPattern: String? = null
    private var cachedCompiledRegex: Regex? = null

    data class Frame(
        val iterator: PhpValue.PhpObject,
        var yieldedSelf: Boolean = false,
        var visitedChildren: Boolean = false
    )

    var maxDepth: Int = -1
    private val stack: MutableList<Frame> = mutableListOf()
    private var currentVal: PhpValue = PhpValue.PhpNull
    private var currentKey: PhpValue = PhpValue.PhpNull
    private var isValidState: Boolean = false

    fun getDepth(): Int = (stack.size - 1).coerceAtLeast(0)

    fun getSubIterator(level: Int? = null): PhpValue.PhpObject? {
        val target = level ?: (stack.size - 1)
        return stack.getOrNull(target)?.iterator
    }

    fun rewind(ctx: PhpContext, self: PhpValue.PhpObject) {
        when (kind) {
            Kind.RECURSIVE_ITERATOR_ITERATOR -> {
                stack.clear()
                ctx.callMethod(innerIterator, "rewind")
                stack.add(Frame(innerIterator))
                advanceRecursive(ctx, isInitial = true)
            }
            Kind.FILTER_ITERATOR -> {
                ctx.callMethod(innerIterator, "rewind")
                advanceFilter(ctx, self)
            }
            Kind.REGEX_ITERATOR -> {
                ctx.callMethod(innerIterator, "rewind")
                advanceRegex(ctx)
            }
        }
    }

    fun valid(): Boolean = isValidState

    fun current(): PhpValue = currentVal

    fun key(): PhpValue = currentKey

    fun next(ctx: PhpContext, self: PhpValue.PhpObject) {
        when (kind) {
            Kind.RECURSIVE_ITERATOR_ITERATOR -> advanceRecursive(ctx, isInitial = false)
            Kind.FILTER_ITERATOR -> {
                ctx.callMethod(innerIterator, "next")
                advanceFilter(ctx, self)
            }
            Kind.REGEX_ITERATOR -> {
                ctx.callMethod(innerIterator, "next")
                advanceRegex(ctx)
            }
        }
    }

    private fun advanceRecursive(ctx: PhpContext, isInitial: Boolean) {
        var first = isInitial
        while (stack.isNotEmpty()) {
            val top = stack.last()
            val it = top.iterator
            val valid = ctx.callMethod(it, "valid").isTruthy()
            if (!valid) {
                stack.removeAt(stack.lastIndex)
                if (stack.isNotEmpty()) {
                    val parent = stack.last()
                    if (mode == CHILD_FIRST && !parent.yieldedSelf) {
                        parent.yieldedSelf = true
                        currentVal = ctx.callMethod(parent.iterator, "current")
                        currentKey = ctx.callMethod(parent.iterator, "key")
                        isValidState = true
                        return
                    }
                    ctx.callMethod(parent.iterator, "next")
                    parent.yieldedSelf = false
                    parent.visitedChildren = false
                }
                first = true
                continue
            }

            if (!first) {
                if (mode != CHILD_FIRST && !top.visitedChildren && canDescend(ctx, it)) {
                    top.visitedChildren = true
                    val child = try {
                        ctx.callMethod(it, "getchildren") as? PhpValue.PhpObject
                    } catch (t: Throwable) {
                        if (t is CancellationException || t is Error || t is PhpExitSignal) throw t
                        if ((flags and CATCH_GET_CHILD) != 0) null else throw t
                    }
                    if (child != null) {
                        ctx.callMethod(child, "rewind")
                        stack.add(Frame(child))
                        first = true
                        continue
                    }
                }
                ctx.callMethod(it, "next")
                top.yieldedSelf = false
                top.visitedChildren = false
                first = true
                continue
            }

            val hasChildren = canDescend(ctx, it)
            if (hasChildren) {
                if (mode == SELF_FIRST && !top.yieldedSelf) {
                    top.yieldedSelf = true
                    currentVal = ctx.callMethod(it, "current")
                    currentKey = ctx.callMethod(it, "key")
                    isValidState = true
                    return
                }
                if (!top.visitedChildren) {
                    top.visitedChildren = true
                    val child = try {
                        ctx.callMethod(it, "getchildren") as? PhpValue.PhpObject
                    } catch (t: Throwable) {
                        if (t is CancellationException || t is Error || t is PhpExitSignal) throw t
                        if ((flags and CATCH_GET_CHILD) != 0) null else throw t
                    }
                    if (child != null) {
                        ctx.callMethod(child, "rewind")
                        stack.add(Frame(child))
                        first = true
                        continue
                    }
                }
                if (mode == CHILD_FIRST && !top.yieldedSelf) {
                    top.yieldedSelf = true
                    currentVal = ctx.callMethod(it, "current")
                    currentKey = ctx.callMethod(it, "key")
                    isValidState = true
                    return
                }
                ctx.callMethod(it, "next")
                top.yieldedSelf = false
                top.visitedChildren = false
                first = true
                continue
            }

            // Leaf node
            currentVal = ctx.callMethod(it, "current")
            currentKey = ctx.callMethod(it, "key")
            isValidState = true
            return
        }
        isValidState = false
        currentVal = PhpValue.PhpNull
        currentKey = PhpValue.PhpNull
    }

    private fun hasInnerChildren(ctx: PhpContext, it: PhpValue.PhpObject): Boolean =
        try {
            ctx.callMethod(it, "haschildren").isTruthy()
        } catch (t: Throwable) {
            if (t is CancellationException || t is Error || t is PhpExitSignal) throw t
            false
        }

    private fun canDescend(ctx: PhpContext, it: PhpValue.PhpObject): Boolean {
        val currentDepth = stack.size - 1
        if (maxDepth >= 0 && currentDepth >= maxDepth) return false
        return hasInnerChildren(ctx, it)
    }

    private fun advanceFilter(ctx: PhpContext, self: PhpValue.PhpObject) {
        while (ctx.callMethod(innerIterator, "valid").isTruthy()) {
            val accepted = ctx.callMethod(self, "accept").isTruthy()
            if (accepted) {
                currentVal = ctx.callMethod(innerIterator, "current")
                currentKey = ctx.callMethod(innerIterator, "key")
                isValidState = true
                return
            }
            ctx.callMethod(innerIterator, "next")
        }
        isValidState = false
        currentVal = PhpValue.PhpNull
        currentKey = PhpValue.PhpNull
    }

    private fun advanceRegex(ctx: PhpContext) {
        val compiled = compilePhpRegex(regexPattern)
        val invert = (regexFlags and INVERT_MATCH) != 0
        val useKey = (regexFlags and USE_KEY) != 0
        while (ctx.callMethod(innerIterator, "valid").isTruthy()) {
            val cur = ctx.callMethod(innerIterator, "current")
            val key = ctx.callMethod(innerIterator, "key")
            if (allowRecursiveChildren && hasInnerChildren(ctx, innerIterator)) {
                currentKey = key
                currentVal = cur
                isValidState = true
                return
            }
            val subjectVal = if (useKey) key else cur
            val subject = subjectVal.toPhpString(ctx)
            val matched = compiled.containsMatchIn(subject)
            val pass = if (invert) !matched else matched
            if (pass) {
                currentKey = key
                currentVal = computeRegexValue(ctx, compiled, subject, cur)
                isValidState = true
                return
            }
            ctx.callMethod(innerIterator, "next")
        }
        isValidState = false
        currentVal = PhpValue.PhpNull
        currentKey = PhpValue.PhpNull
    }

    private fun computeRegexValue(ctx: PhpContext, regex: Regex, subject: String, original: PhpValue): PhpValue {
        return when (regexMode) {
            REGEX_GET_MATCH -> {
                val m = regex.find(subject) ?: return PhpValue.PhpArray()
                PhpValue.PhpArray().apply {
                    for (g in m.groupValues) append(PhpValue.PhpString.fromString(g))
                }
            }
            REGEX_ALL_MATCHES -> {
                val all = regex.findAll(subject).toList()
                val out = PhpValue.PhpArray()
                if (all.isEmpty()) return out
                val groupCount = all.first().groupValues.size
                for (gi in 0 until groupCount) {
                    val col = PhpValue.PhpArray()
                    for (m in all) {
                        col.append(PhpValue.PhpString.fromString(m.groupValues.getOrElse(gi) { "" }))
                    }
                    out.append(col)
                }
                out
            }
            REGEX_SPLIT -> {
                val parts = regex.split(subject)
                PhpValue.PhpArray().apply {
                    for (p in parts) append(PhpValue.PhpString.fromString(p))
                }
            }
            REGEX_REPLACE -> {
                val replaced = regex.replace(subject, replacement)
                PhpValue.PhpString.fromString(replaced)
            }
            else -> original
        }
    }

    private fun compilePhpRegex(pattern: String): Regex {
        if (cachedCompiledRegexPattern == pattern) {
            cachedCompiledRegex?.let { return it }
        }
        return getOrCompilePhpRegex(pattern).also {
            cachedCompiledRegexPattern = pattern
            cachedCompiledRegex = it
        }
    }
}

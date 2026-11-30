package com.nexustools.kphp.extensions.pcre

/**
 * Pure-Kotlin backtracking NFA/DFA matcher for [PcrePattern] supporting greedy, lazy,
 * and possessive quantifiers, backreferences, lookaheads, lookbehinds, atomic groups,
 * byte/UTF-8 offsets, and backtrack limits.
 */
class PcreMatcher(
    private val pattern: PcrePattern,
    subjectBytes: ByteArray,
    private val backtrackLimit: Int = 1_000_000
) {
    class PcreMatch(
        val startByte: Int,
        val endByte: Int,
        val groups: Array<Pair<Int, Int>?>,
        val rawBytes: ByteArray
    ) {
        fun groupBytes(index: Int): ByteArray? {
            val span = groups.getOrNull(index) ?: return null
            return rawBytes.copyOfRange(span.first, span.second)
        }

        fun groupByteStart(index: Int): Int = groups.getOrNull(index)?.first ?: -1
    }

    class BacktrackLimitExceededException : RuntimeException("Backtrack limit exceeded")
    class BadUtf8Exception : RuntimeException("Invalid UTF-8 subject")

    private val utf8Mode = (pattern.flags and PcrePattern.FLAG_UTF8) != 0
    private val rawBytes: ByteArray = subjectBytes
    private val units: IntArray
    private val unitByteOffsets: IntArray // length = units.size + 1

    init {
        if (utf8Mode) {
            val cps = mutableListOf<Int>()
            val offs = mutableListOf<Int>()
            var i = 0
            while (i < subjectBytes.size) {
                val b0 = subjectBytes[i].toInt() and 0xFF
                offs.add(i)
                if (b0 <= 0x7F) {
                    cps.add(b0)
                    i++
                    continue
                }
                val needed: Int
                var cp: Int
                val minCp: Int
                when {
                    b0 in 0xC2..0xDF -> { needed = 1; cp = b0 and 0x1F; minCp = 0x80 }
                    b0 in 0xE0..0xEF -> { needed = 2; cp = b0 and 0x0F; minCp = 0x800 }
                    b0 in 0xF0..0xF4 -> { needed = 3; cp = b0 and 0x07; minCp = 0x10000 }
                    else -> throw BadUtf8Exception()
                }
                if (i + needed >= subjectBytes.size) throw BadUtf8Exception()
                for (k in 1..needed) {
                    val bk = subjectBytes[i + k].toInt() and 0xFF
                    if ((bk and 0xC0) != 0x80) throw BadUtf8Exception()
                    cp = (cp shl 6) or (bk and 0x3F)
                }
                if (cp < minCp || cp > 0x10FFFF || cp in 0xD800..0xDFFF) throw BadUtf8Exception()
                cps.add(cp)
                i += needed + 1
            }
            offs.add(subjectBytes.size)
            units = cps.toIntArray()
            unitByteOffsets = offs.toIntArray()
        } else {
            units = IntArray(subjectBytes.size) { idx -> subjectBytes[idx].toInt() and 0xFF }
            unitByteOffsets = IntArray(subjectBytes.size + 1) { idx -> idx }
        }
    }

    private var steps = 0

    fun find(startByteOffset: Int = 0): PcreMatch? {
        val normByte = normalizeByteOffset(startByteOffset)
        val startUnit = byteOffsetToUnitIndex(normByte)
        val anchored = (pattern.flags and PcrePattern.FLAG_ANCHORED) != 0
        val limit = if (anchored) startUnit else units.size

        for (pos in startUnit..limit) {
            val captures = arrayOfNulls<Pair<Int, Int>>(pattern.groupCount + 1)
            val endPos = matchRootAt(pos, startUnit, captures)
            if (endPos != null) {
                captures[0] = pos to endPos
                val byteGroups = Array<Pair<Int, Int>?>(captures.size) { idx ->
                    captures[idx]?.let { (s, e) -> unitByteOffsets[s] to unitByteOffsets[e] }
                }
                return PcreMatch(
                    startByte = unitByteOffsets[pos],
                    endByte = unitByteOffsets[endPos],
                    groups = byteGroups,
                    rawBytes = rawBytes
                )
            }
        }
        return null
    }

    fun findAll(startByteOffset: Int = 0): List<PcreMatch> {
        val matches = mutableListOf<PcreMatch>()
        var bytePos = normalizeByteOffset(startByteOffset)
        while (bytePos <= rawBytes.size) {
            val m = find(bytePos) ?: break
            matches.add(m)
            if (m.endByte > m.startByte) {
                bytePos = m.endByte
            } else {
                val curUnit = byteOffsetToUnitIndex(m.endByte)
                if (curUnit >= units.size) break
                bytePos = unitByteOffsets[curUnit + 1]
            }
            if ((pattern.flags and PcrePattern.FLAG_ANCHORED) != 0) break
        }
        return matches
    }

    private fun normalizeByteOffset(offset: Int): Int {
        val raw = if (offset < 0) (rawBytes.size + offset).coerceAtLeast(0) else offset
        return raw.coerceIn(0, rawBytes.size)
    }

    private fun byteOffsetToUnitIndex(byteOffset: Int): Int {
        if (!utf8Mode) return byteOffset
        var lo = 0
        var hi = units.size
        while (lo < hi) {
            val mid = (lo + hi) ushr 1
            if (unitByteOffsets[mid] < byteOffset) lo = mid + 1 else hi = mid
        }
        return lo
    }

    private fun matchRootAt(pos: Int, searchStartUnit: Int, captures: Array<Pair<Int, Int>?>): Int? {
        var result: Int? = null
        matchNode(pattern.root, pos, pattern.flags, searchStartUnit, captures) { endPos ->
            result = endPos
            true
        }
        return result
    }

    private fun matchNode(
        node: PcreNode,
        pos: Int,
        flags: Int,
        searchStartUnit: Int,
        captures: Array<Pair<Int, Int>?>,
        cont: (Int) -> Boolean
    ): Boolean {
        if (++steps > backtrackLimit) throw BacktrackLimitExceededException()

        return when (node) {
            PcreNode.Empty -> cont(pos)
            is PcreNode.Literal -> {
                if (pos < units.size && charsEqual(units[pos], node.codePoint, flags)) {
                    cont(pos + 1)
                } else {
                    false
                }
            }
            PcreNode.AnyChar -> {
                if (pos < units.size && ((flags and PcrePattern.FLAG_DOTALL) != 0 || units[pos] != '\n'.code)) {
                    cont(pos + 1)
                } else {
                    false
                }
            }
            is PcreNode.Anchor -> {
                if (matchesAnchor(node.kind, pos, flags, searchStartUnit)) cont(pos) else false
            }
            is PcreNode.Shorthand -> {
                if (node.kind == PcreNode.ShorthandKind.NEWLINE_SEQ) {
                    if (pos + 1 < units.size && units[pos] == '\r'.code && units[pos + 1] == '\n'.code) {
                        if (cont(pos + 2)) return true
                    }
                    if (pos < units.size && isVSpace(units[pos])) cont(pos + 1) else false
                } else if (pos < units.size && matchesShorthand(node.kind, units[pos])) {
                    cont(pos + 1)
                } else {
                    false
                }
            }
            is PcreNode.CharClass -> {
                if (pos < units.size && matchesCharClass(node, units[pos], flags)) {
                    cont(pos + 1)
                } else {
                    false
                }
            }
            is PcreNode.Seq -> matchSeq(node.items, 0, pos, flags, searchStartUnit, captures, cont)
            is PcreNode.Alt -> {
                val saved = captures.copyOf()
                for (branch in node.branches) {
                    if (matchNode(branch, pos, flags, searchStartUnit, captures, cont)) return true
                    saved.copyInto(captures)
                }
                false
            }
            is PcreNode.Group -> {
                val nextFlags = (flags or node.setFlags) and node.clearFlags.inv()
                val idx = node.captureIndex
                if (node.atomic) {
                    var innerEnd: Int? = null
                    val saved = captures.copyOf()
                    val innerMatched = matchNode(node.body, pos, nextFlags, searchStartUnit, captures) { endPos ->
                        innerEnd = endPos
                        true
                    }
                    if (!innerMatched) {
                        saved.copyInto(captures)
                        return false
                    }
                    if (idx != null) captures[idx] = pos to innerEnd!!
                    if (cont(innerEnd!!)) return true
                    saved.copyInto(captures)
                    false
                } else if (idx != null) {
                    val prevCap = captures[idx]
                    matchNode(node.body, pos, nextFlags, searchStartUnit, captures) { endPos ->
                        val prevDuringCont = captures[idx]
                        captures[idx] = pos to endPos
                        if (cont(endPos)) {
                            true
                        } else {
                            captures[idx] = prevDuringCont
                            false
                        }
                    }.also { ok ->
                        if (!ok) captures[idx] = prevCap
                    }
                } else {
                    matchNode(node.body, pos, nextFlags, searchStartUnit, captures, cont)
                }
            }
            is PcreNode.Quantifier -> matchQuantifier(node, pos, flags, searchStartUnit, captures, cont)
            is PcreNode.Backref -> {
                val idx = resolveBackrefIndex(node, captures) ?: return false
                val cap = captures.getOrNull(idx) ?: return false
                val len = cap.second - cap.first
                if (pos + len > units.size) return false
                for (k in 0 until len) {
                    if (!charsEqual(units[pos + k], units[cap.first + k], flags)) return false
                }
                cont(pos + len)
            }
            is PcreNode.Lookaround -> matchLookaround(node, pos, flags, searchStartUnit, captures, cont)
        }
    }

    private fun matchSeq(
        items: List<PcreNode>,
        itemIdx: Int,
        pos: Int,
        flags: Int,
        searchStartUnit: Int,
        captures: Array<Pair<Int, Int>?>,
        cont: (Int) -> Boolean
    ): Boolean {
        if (itemIdx >= items.size) return cont(pos)
        var activeFlags = flags
        val item = items[itemIdx]
        if (item is PcreNode.Group && item.body === PcreNode.Empty && (item.setFlags != 0 || item.clearFlags != 0)) {
            activeFlags = (activeFlags or item.setFlags) and item.clearFlags.inv()
            return matchSeq(items, itemIdx + 1, pos, activeFlags, searchStartUnit, captures, cont)
        }
        return matchNode(item, pos, activeFlags, searchStartUnit, captures) { nextPos ->
            matchSeq(items, itemIdx + 1, nextPos, activeFlags, searchStartUnit, captures, cont)
        }
    }

    private fun matchQuantifier(
        q: PcreNode.Quantifier,
        pos: Int,
        flags: Int,
        searchStartUnit: Int,
        captures: Array<Pair<Int, Int>?>,
        cont: (Int) -> Boolean
    ): Boolean {
        fun step(count: Int, curPos: Int): Boolean {
            if (q.max != null && count >= q.max) {
                return cont(curPos)
            }
            if (q.mode == PcreNode.QuantMode.LAZY && count >= q.min) {
                if (cont(curPos)) return true
                val saved = captures.copyOf()
                val ok = matchNode(q.child, curPos, flags, searchStartUnit, captures) { nextPos ->
                    if (nextPos == curPos && count >= q.min) false else step(count + 1, nextPos)
                }
                if (!ok) saved.copyInto(captures)
                return ok
            }
            if (q.mode == PcreNode.QuantMode.POSSESSIVE) {
                var bestCount = count
                var bestPos = curPos
                var bestCaptures = captures.copyOf()
                while (q.max == null || bestCount < q.max) {
                    var advanced = false
                    var nextP = bestPos
                    val attemptCaps = bestCaptures.copyOf()
                    val matched = matchNode(q.child, bestPos, flags, searchStartUnit, attemptCaps) { p ->
                        nextP = p
                        true
                    }
                    if (!matched || (nextP == bestPos && bestCount >= q.min)) break
                    bestCount++
                    bestPos = nextP
                    bestCaptures = attemptCaps
                    advanced = true
                    if (!advanced) break
                }
                if (bestCount < q.min) return false
                bestCaptures.copyInto(captures)
                return cont(bestPos)
            }
            // GREEDY
            val saved = captures.copyOf()
            val triedChild = matchNode(q.child, curPos, flags, searchStartUnit, captures) { nextPos ->
                if (nextPos == curPos && count >= q.min) {
                    false
                } else {
                    step(count + 1, nextPos)
                }
            }
            if (triedChild) return true
            saved.copyInto(captures)
            return if (count >= q.min) cont(curPos) else false
        }
        return step(0, pos)
    }

    private fun matchLookaround(
        la: PcreNode.Lookaround,
        pos: Int,
        flags: Int,
        searchStartUnit: Int,
        captures: Array<Pair<Int, Int>?>,
        cont: (Int) -> Boolean
    ): Boolean {
        val saved = captures.copyOf()
        val matched = if (la.ahead) {
            matchNode(la.body, pos, flags, searchStartUnit, captures) { true }
        } else {
            var found = false
            for (start in pos downTo 0) {
                val attemptCaps = captures.copyOf()
                val ok = matchNode(la.body, start, flags, searchStartUnit, attemptCaps) { endPos ->
                    endPos == pos
                }
                if (ok) {
                    attemptCaps.copyInto(captures)
                    found = true
                    break
                }
            }
            found
        }
        return if (la.positive) {
            if (!matched) {
                saved.copyInto(captures)
                false
            } else {
                val ok = cont(pos)
                if (!ok) saved.copyInto(captures)
                ok
            }
        } else {
            saved.copyInto(captures)
            if (matched) false else cont(pos)
        }
    }

    private fun resolveBackrefIndex(ref: PcreNode.Backref, captures: Array<Pair<Int, Int>?>): Int? {
        if (ref.index != null) return ref.index
        val indices = ref.name?.let { pattern.namedGroupIndices[it] } ?: return null
        return indices.firstOrNull { captures.getOrNull(it) != null } ?: indices.firstOrNull()
    }

    private fun matchesAnchor(kind: PcreNode.AnchorKind, pos: Int, flags: Int, searchStartUnit: Int): Boolean {
        val multiline = (flags and PcrePattern.FLAG_MULTILINE) != 0
        val dollarEndOnly = (flags and PcrePattern.FLAG_DOLLAR_ENDONLY) != 0
        return when (kind) {
            PcreNode.AnchorKind.LINE_START -> pos == 0 || (multiline && units[pos - 1] == '\n'.code)
            PcreNode.AnchorKind.LINE_END -> {
                if (pos == units.size) return true
                if (multiline) return units[pos] == '\n'.code
                if (!dollarEndOnly && pos == units.size - 1 && units[pos] == '\n'.code) return true
                false
            }
            PcreNode.AnchorKind.INPUT_START -> pos == 0
            PcreNode.AnchorKind.INPUT_END -> pos == units.size
            PcreNode.AnchorKind.INPUT_END_OPT_NL -> pos == units.size || (pos == units.size - 1 && units[pos] == '\n'.code)
            PcreNode.AnchorKind.MATCH_START -> pos == searchStartUnit
            PcreNode.AnchorKind.WORD_BOUNDARY -> {
                val left = pos > 0 && isWordChar(units[pos - 1])
                val right = pos < units.size && isWordChar(units[pos])
                left != right
            }
            PcreNode.AnchorKind.NON_WORD_BOUNDARY -> {
                val left = pos > 0 && isWordChar(units[pos - 1])
                val right = pos < units.size && isWordChar(units[pos])
                left == right
            }
        }
    }

    private fun matchesCharClass(cls: PcreNode.CharClass, cp: Int, flags: Int): Boolean {
        var hit = false
        for (r in cls.ranges) {
            if (r.start == r.end) {
                if (charsEqual(cp, r.start, flags)) { hit = true; break }
            } else if ((flags and PcrePattern.FLAG_CASELESS) != 0) {
                val lowerCp = toLowerCp(cp)
                val upperCp = toUpperCp(cp)
                if (cp in r.start..r.end || lowerCp in r.start..r.end || upperCp in r.start..r.end) {
                    hit = true
                    break
                }
            } else if (cp in r.start..r.end) {
                hit = true
                break
            }
        }
        if (!hit) {
            for (sh in cls.shorthands) {
                if (matchesShorthand(sh, cp)) { hit = true; break }
            }
        }
        if (!hit) {
            for (px in cls.posixClasses) {
                if (matchesPosixClass(px, cp)) { hit = true; break }
            }
        }
        return if (cls.negated) !hit else hit
    }

    private fun matchesShorthand(kind: PcreNode.ShorthandKind, cp: Int): Boolean = when (kind) {
        PcreNode.ShorthandKind.DIGIT -> cp in '0'.code..'9'.code
        PcreNode.ShorthandKind.NON_DIGIT -> cp !in '0'.code..'9'.code
        PcreNode.ShorthandKind.WORD -> isWordChar(cp)
        PcreNode.ShorthandKind.NON_WORD -> !isWordChar(cp)
        PcreNode.ShorthandKind.SPACE -> isSpaceChar(cp)
        PcreNode.ShorthandKind.NON_SPACE -> !isSpaceChar(cp)
        PcreNode.ShorthandKind.HSPACE -> cp == ' '.code || cp == '\t'.code || cp == 0xA0
        PcreNode.ShorthandKind.NON_HSPACE -> !(cp == ' '.code || cp == '\t'.code || cp == 0xA0)
        PcreNode.ShorthandKind.VSPACE -> isVSpace(cp)
        PcreNode.ShorthandKind.NON_VSPACE -> !isVSpace(cp)
        PcreNode.ShorthandKind.NEWLINE_SEQ -> isVSpace(cp)
    }

    private fun matchesPosixClass(name: String, cp: Int): Boolean = when (name.lowercase()) {
        "alnum" -> isAlpha(cp) || cp in '0'.code..'9'.code
        "alpha" -> isAlpha(cp)
        "ascii" -> cp in 0..127
        "blank" -> cp == ' '.code || cp == '\t'.code
        "cntrl" -> cp in 0..31 || cp == 127
        "digit" -> cp in '0'.code..'9'.code
        "graph" -> cp in 33..126
        "lower" -> cp in 'a'.code..'z'.code
        "print" -> cp in 32..126
        "punct" -> cp in 33..47 || cp in 58..64 || cp in 91..96 || cp in 123..126
        "space" -> isSpaceChar(cp)
        "upper" -> cp in 'A'.code..'Z'.code
        "word" -> isWordChar(cp)
        "xdigit" -> cp in '0'.code..'9'.code || cp in 'a'.code..'f'.code || cp in 'A'.code..'F'.code
        else -> false
    }

    private fun charsEqual(a: Int, b: Int, flags: Int): Boolean {
        if (a == b) return true
        if ((flags and PcrePattern.FLAG_CASELESS) == 0) return false
        return toLowerCp(a) == toLowerCp(b) || toUpperCp(a) == toUpperCp(b)
    }

    private fun toLowerCp(cp: Int): Int =
        if (cp in 'A'.code..'Z'.code) cp + 32
        else if (cp <= 0xFFFF) cp.toChar().lowercaseChar().code
        else cp

    private fun toUpperCp(cp: Int): Int =
        if (cp in 'a'.code..'z'.code) cp - 32
        else if (cp <= 0xFFFF) cp.toChar().uppercaseChar().code
        else cp

    private fun isAlpha(cp: Int): Boolean =
        cp in 'a'.code..'z'.code || cp in 'A'.code..'Z'.code

    private fun isWordChar(cp: Int): Boolean =
        isAlpha(cp) || cp in '0'.code..'9'.code || cp == '_'.code

    private fun isSpaceChar(cp: Int): Boolean =
        cp == ' '.code || cp == '\t'.code || cp == '\n'.code || cp == '\r'.code || cp == 0x0B || cp == 0x0C

    private fun isVSpace(cp: Int): Boolean =
        cp == '\n'.code || cp == '\r'.code || cp == 0x0B || cp == 0x0C || cp == 0x85 || cp == 0x2028 || cp == 0x2029
}

package com.nexustools.kphp.extensions.pcre

/**
 * Pure-Kotlin compiler translating PHP PCRE pattern strings (`/.../imsxU`) into [PcrePattern] ASTs.
 */
object PcreCompiler {
    class PcreCompileException(message: String) : RuntimeException(message)

    fun compile(rawPattern: String): PcrePattern {
        if (rawPattern.length < 2) {
            throw PcreCompileException("Empty or invalid regular expression")
        }
        val openDelim = rawPattern[0]
        if (openDelim.isLetterOrDigit() || openDelim == '\\' || openDelim.isWhitespace()) {
            throw PcreCompileException("Delimiter must not be alphanumeric, backslash, or whitespace")
        }
        val closeDelim = when (openDelim) {
            '(' -> ')'
            '[' -> ']'
            '{' -> '}'
            '<' -> '>'
            else -> openDelim
        }
        val paired = openDelim != closeDelim
        var delimEnd = -1
        var depth = 1
        var i = 1
        while (i < rawPattern.length) {
            val ch = rawPattern[i]
            if (ch == '\\') {
                i += 2
                continue
            }
            if (paired) {
                if (ch == openDelim) depth++
                else if (ch == closeDelim) {
                    depth--
                    if (depth == 0) {
                        delimEnd = i
                        break
                    }
                }
            } else if (ch == closeDelim) {
                delimEnd = i
                break
            }
            i++
        }
        if (delimEnd < 1) {
            throw PcreCompileException("No ending delimiter '$closeDelim' found")
        }

        var source = rawPattern.substring(1, delimEnd)
        if (!paired && openDelim != '\\') {
            source = unescapeDelimiter(source, closeDelim)
        }
        val modStr = rawPattern.substring(delimEnd + 1)
        var flags = 0
        for (m in modStr) {
            flags = flags or when (m) {
                'i' -> PcrePattern.FLAG_CASELESS
                'm' -> PcrePattern.FLAG_MULTILINE
                's' -> PcrePattern.FLAG_DOTALL
                'x' -> PcrePattern.FLAG_EXTENDED
                'u' -> PcrePattern.FLAG_UTF8
                'D' -> PcrePattern.FLAG_DOLLAR_ENDONLY
                'U' -> PcrePattern.FLAG_UNGREEDY
                'A' -> PcrePattern.FLAG_ANCHORED
                'J' -> PcrePattern.FLAG_DUPNAMES
                ' ', '\t', '\n', '\r' -> 0
                else -> throw PcreCompileException("Unknown modifier '$m'")
            }
        }

        val parser = Parser(source, flags)
        val root = parser.parseAlternation(stopAtCloseParen = false)
        return PcrePattern(
            rawPattern = rawPattern,
            source = source,
            flags = flags,
            groupCount = parser.nextGroupIndex - 1,
            groupNames = parser.groupNames.toMap(),
            namedGroupIndices = parser.namedGroupIndices.mapValues { it.value.toList() },
            root = root
        )
    }

    private fun unescapeDelimiter(source: String, delim: Char): String {
        val sb = StringBuilder(source.length)
        var i = 0
        while (i < source.length) {
            val ch = source[i]
            if (ch == '\\' && i + 1 < source.length) {
                val next = source[i + 1]
                if (next == delim) {
                    sb.append(delim)
                    i += 2
                    continue
                }
                sb.append('\\').append(next)
                i += 2
            } else {
                sb.append(ch)
                i++
            }
        }
        return sb.toString()
    }

    private class Parser(
        private val src: String,
        private val initialFlags: Int
    ) {
        var pos = 0
        var nextGroupIndex = 1
        val groupNames = LinkedHashMap<Int, String>()
        val namedGroupIndices = LinkedHashMap<String, MutableList<Int>>()
        private val flagStack = mutableListOf(initialFlags)

        private val currentFlags: Int
            get() = flagStack.last()

        private val extendedMode: Boolean
            get() = (currentFlags and PcrePattern.FLAG_EXTENDED) != 0

        private val ungreedyMode: Boolean
            get() = (currentFlags and PcrePattern.FLAG_UNGREEDY) != 0

        fun parseAlternation(stopAtCloseParen: Boolean): PcreNode {
            val branches = mutableListOf<PcreNode>()
            branches.add(parseSequence(stopAtCloseParen))
            while (pos < src.length && src[pos] == '|') {
                pos++
                branches.add(parseSequence(stopAtCloseParen))
            }
            return if (branches.size == 1) branches[0] else PcreNode.Alt(branches)
        }

        private fun parseSequence(stopAtCloseParen: Boolean): PcreNode {
            val items = mutableListOf<PcreNode>()
            while (pos < src.length) {
                if (extendedMode) {
                    skipExtendedTrivia()
                    if (pos >= src.length) break
                }
                val ch = src[pos]
                if (ch == '|') break
                if (ch == ')' && stopAtCloseParen) break
                if (ch == ')' && !stopAtCloseParen) {
                    throw PcreCompileException("Unmatched closing parenthesis at $pos")
                }

                val atom = parseAtom()
                if (atom == null) continue
                val quantified = parseQuantifierIfPresent(atom)
                items.add(quantified)
            }
            return when (items.size) {
                0 -> PcreNode.Empty
                1 -> items[0]
                else -> PcreNode.Seq(items)
            }
        }

        private fun skipExtendedTrivia() {
            while (pos < src.length) {
                val ch = src[pos]
                if (ch == ' ' || ch == '\t' || ch == '\n' || ch == '\r' || ch == '\u000B' || ch == '\u000C') {
                    pos++
                } else if (ch == '#') {
                    while (pos < src.length && src[pos] != '\n') pos++
                } else {
                    break
                }
            }
        }

        private fun parseAtom(): PcreNode? {
            if (pos >= src.length) return null
            val ch = src[pos]
            return when (ch) {
                '.' -> { pos++; PcreNode.AnyChar }
                '^' -> { pos++; PcreNode.Anchor(PcreNode.AnchorKind.LINE_START) }
                '$' -> { pos++; PcreNode.Anchor(PcreNode.AnchorKind.LINE_END) }
                '[' -> parseCharClass()
                '(' -> parseGroup()
                '\\' -> parseEscapeOutsideClass()
                '*', '+', '?' -> throw PcreCompileException("Nothing to repeat at $pos")
                '{' -> {
                    val saved = pos
                    if (tryParseBraceQuantifier() != null) {
                        throw PcreCompileException("Nothing to repeat at $saved")
                    }
                    pos = saved
                    PcreNode.Literal(readCodePoint())
                }
                else -> PcreNode.Literal(readCodePoint())
            }
        }

        private fun parseQuantifierIfPresent(atom: PcreNode): PcreNode {
            if (extendedMode) skipExtendedTrivia()
            if (pos >= src.length) return atom
            val ch = src[pos]
            var min: Int
            var max: Int?
            when (ch) {
                '*' -> { pos++; min = 0; max = null }
                '+' -> { pos++; min = 1; max = null }
                '?' -> { pos++; min = 0; max = 1 }
                '{' -> {
                    val saved = pos
                    val parsed = tryParseBraceQuantifier()
                    if (parsed == null) {
                        pos = saved
                        return atom
                    }
                    min = parsed.first
                    max = parsed.second
                }
                else -> return atom
            }
            var mode = if (ungreedyMode) PcreNode.QuantMode.LAZY else PcreNode.QuantMode.GREEDY
            if (pos < src.length) {
                when (src[pos]) {
                    '?' -> {
                        pos++
                        mode = if (ungreedyMode) PcreNode.QuantMode.GREEDY else PcreNode.QuantMode.LAZY
                    }
                    '+' -> {
                        pos++
                        mode = PcreNode.QuantMode.POSSESSIVE
                    }
                }
            }
            return PcreNode.Quantifier(atom, min, max, mode)
        }

        private fun tryParseBraceQuantifier(): Pair<Int, Int?>? {
            pos++ // '{'
            val minStart = pos
            while (pos < src.length && src[pos] in '0'..'9') pos++
            if (pos == minStart || pos >= src.length) return null
            val min = src.substring(minStart, pos).toIntOrNull() ?: return null
            var max: Int? = min
            if (src[pos] == ',') {
                pos++
                val maxStart = pos
                while (pos < src.length && src[pos] in '0'..'9') pos++
                max = if (pos == maxStart) null else src.substring(maxStart, pos).toIntOrNull() ?: return null
            }
            if (pos >= src.length || src[pos] != '}') return null
            pos++
            if (max != null && max < min) throw PcreCompileException("Numbers out of order in {} quantifier")
            return min to max
        }

        private fun parseGroup(): PcreNode {
            pos++ // '('
            if (pos >= src.length) throw PcreCompileException("Unclosed group")
            if (src[pos] != '?') {
                val idx = nextGroupIndex++
                val body = parseAlternation(stopAtCloseParen = true)
                expectCloseParen()
                return PcreNode.Group(idx, null, atomic = false, setFlags = 0, clearFlags = 0, body = body)
            }
            pos++ // '?'
            if (pos >= src.length) throw PcreCompileException("Unclosed group")
            return when {
                src[pos] == ':' -> {
                    pos++
                    val body = parseAlternation(stopAtCloseParen = true)
                    expectCloseParen()
                    PcreNode.Group(null, null, atomic = false, setFlags = 0, clearFlags = 0, body = body)
                }
                src[pos] == '>' -> {
                    pos++
                    val body = parseAlternation(stopAtCloseParen = true)
                    expectCloseParen()
                    PcreNode.Group(null, null, atomic = true, setFlags = 0, clearFlags = 0, body = body)
                }
                src[pos] == '=' -> {
                    pos++
                    val body = parseAlternation(stopAtCloseParen = true)
                    expectCloseParen()
                    PcreNode.Lookaround(positive = true, ahead = true, body = body)
                }
                src[pos] == '!' -> {
                    pos++
                    val body = parseAlternation(stopAtCloseParen = true)
                    expectCloseParen()
                    PcreNode.Lookaround(positive = false, ahead = true, body = body)
                }
                src.startsWith("<=", pos) -> {
                    pos += 2
                    val body = parseAlternation(stopAtCloseParen = true)
                    expectCloseParen()
                    PcreNode.Lookaround(positive = true, ahead = false, body = body)
                }
                src.startsWith("<!", pos) -> {
                    pos += 2
                    val body = parseAlternation(stopAtCloseParen = true)
                    expectCloseParen()
                    PcreNode.Lookaround(positive = false, ahead = false, body = body)
                }
                src.startsWith("P<", pos) || src[pos] == '<' || src[pos] == '\'' -> {
                    val endDelim = if (src[pos] == '\'') '\'' else '>'
                    pos += if (src[pos] == 'P') 2 else 1
                    val nameStart = pos
                    while (pos < src.length && src[pos] != endDelim) pos++
                    if (pos >= src.length) throw PcreCompileException("Unterminated group name")
                    val gName = src.substring(nameStart, pos)
                    pos++
                    val idx = registerNamedGroup(gName)
                    val body = parseAlternation(stopAtCloseParen = true)
                    expectCloseParen()
                    PcreNode.Group(idx, gName, atomic = false, setFlags = 0, clearFlags = 0, body = body)
                }
                src.startsWith("P=", pos) -> {
                    pos += 2
                    val nameStart = pos
                    while (pos < src.length && src[pos] != ')') pos++
                    val gName = src.substring(nameStart, pos)
                    expectCloseParen()
                    PcreNode.Backref(null, gName)
                }
                src[pos] == '#' -> {
                    while (pos < src.length && src[pos] != ')') pos++
                    expectCloseParen()
                    PcreNode.Empty
                }
                else -> {
                    var setF = 0
                    var clearF = 0
                    var clearing = false
                    while (pos < src.length && src[pos] != ':' && src[pos] != ')') {
                        val fch = src[pos++]
                        if (fch == '-') {
                            clearing = true
                            continue
                        }
                        val bit = when (fch) {
                            'i' -> PcrePattern.FLAG_CASELESS
                            'm' -> PcrePattern.FLAG_MULTILINE
                            's' -> PcrePattern.FLAG_DOTALL
                            'x' -> PcrePattern.FLAG_EXTENDED
                            'U' -> PcrePattern.FLAG_UNGREEDY
                            else -> throw PcreCompileException("Unknown inline flag '$fch'")
                        }
                        if (clearing) clearF = clearF or bit else setF = setF or bit
                    }
                    if (pos >= src.length) throw PcreCompileException("Unclosed inline modifier group")
                    if (src[pos] == ')') {
                        pos++
                        val newTop = (currentFlags or setF) and clearF.inv()
                        flagStack[flagStack.lastIndex] = newTop
                        PcreNode.Group(null, null, atomic = false, setFlags = setF, clearFlags = clearF, body = PcreNode.Empty)
                    } else {
                        pos++ // ':'
                        flagStack.add((currentFlags or setF) and clearF.inv())
                        val body = try {
                            parseAlternation(stopAtCloseParen = true)
                        } finally {
                            flagStack.removeAt(flagStack.lastIndex)
                        }
                        expectCloseParen()
                        PcreNode.Group(null, null, atomic = false, setFlags = setF, clearFlags = clearF, body = body)
                    }
                }
            }
        }

        private fun registerNamedGroup(name: String): Int {
            val dupNames = (currentFlags and PcrePattern.FLAG_DUPNAMES) != 0
            if (!dupNames && namedGroupIndices.containsKey(name)) {
                throw PcreCompileException("Two named subpatterns have the same name '$name'")
            }
            val idx = nextGroupIndex++
            groupNames[idx] = name
            namedGroupIndices.getOrPut(name) { mutableListOf() }.add(idx)
            return idx
        }

        private fun expectCloseParen() {
            if (pos >= src.length || src[pos] != ')') {
                throw PcreCompileException("Missing closing parenthesis at $pos")
            }
            pos++
        }

        private fun parseCharClass(): PcreNode {
            pos++ // '['
            var negated = false
            if (pos < src.length && src[pos] == '^') {
                negated = true
                pos++
            }
            val ranges = mutableListOf<PcreNode.CharRange>()
            val shorthands = mutableListOf<PcreNode.ShorthandKind>()
            val posixClasses = mutableListOf<String>()
            var first = true
            while (pos < src.length) {
                val ch = src[pos]
                if (ch == ']' && !first) {
                    pos++
                    return PcreNode.CharClass(negated, ranges, shorthands, posixClasses)
                }
                first = false
                if (ch == '[' && pos + 1 < src.length && src[pos + 1] == ':') {
                    val close = src.indexOf(":]", pos + 2)
                    if (close > pos + 2) {
                        posixClasses.add(src.substring(pos + 2, close))
                        pos = close + 2
                        continue
                    }
                }
                val item = parseClassItem()
                if (item is ClassItem.Shorthand) {
                    shorthands.add(item.kind)
                    continue
                }
                val startCp = (item as ClassItem.CodePoint).cp
                if (pos + 1 < src.length && src[pos] == '-' && src[pos + 1] != ']') {
                    pos++ // '-'
                    val endItem = parseClassItem()
                    if (endItem is ClassItem.CodePoint) {
                        if (endItem.cp < startCp) throw PcreCompileException("Range out of order in character class")
                        ranges.add(PcreNode.CharRange(startCp, endItem.cp))
                    } else {
                        ranges.add(PcreNode.CharRange(startCp, startCp))
                        ranges.add(PcreNode.CharRange('-'.code, '-'.code))
                        shorthands.add((endItem as ClassItem.Shorthand).kind)
                    }
                } else {
                    ranges.add(PcreNode.CharRange(startCp, startCp))
                }
            }
            throw PcreCompileException("Missing terminating ] for character class")
        }

        private sealed class ClassItem {
            data class CodePoint(val cp: Int) : ClassItem()
            data class Shorthand(val kind: PcreNode.ShorthandKind) : ClassItem()
        }

        private fun parseClassItem(): ClassItem {
            if (src[pos] != '\\') return ClassItem.CodePoint(readCodePoint())
            pos++
            if (pos >= src.length) throw PcreCompileException("Trailing backslash in character class")
            val ch = src[pos++]
            return when (ch) {
                'd' -> ClassItem.Shorthand(PcreNode.ShorthandKind.DIGIT)
                'D' -> ClassItem.Shorthand(PcreNode.ShorthandKind.NON_DIGIT)
                'w' -> ClassItem.Shorthand(PcreNode.ShorthandKind.WORD)
                'W' -> ClassItem.Shorthand(PcreNode.ShorthandKind.NON_WORD)
                's' -> ClassItem.Shorthand(PcreNode.ShorthandKind.SPACE)
                'S' -> ClassItem.Shorthand(PcreNode.ShorthandKind.NON_SPACE)
                'h' -> ClassItem.Shorthand(PcreNode.ShorthandKind.HSPACE)
                'H' -> ClassItem.Shorthand(PcreNode.ShorthandKind.NON_HSPACE)
                'v' -> ClassItem.Shorthand(PcreNode.ShorthandKind.VSPACE)
                'V' -> ClassItem.Shorthand(PcreNode.ShorthandKind.NON_VSPACE)
                'n' -> ClassItem.CodePoint('\n'.code)
                'r' -> ClassItem.CodePoint('\r'.code)
                't' -> ClassItem.CodePoint('\t'.code)
                'f' -> ClassItem.CodePoint('\u000C'.code)
                'a' -> ClassItem.CodePoint(0x07)
                'e' -> ClassItem.CodePoint(0x1B)
                'b' -> ClassItem.CodePoint('\b'.code)
                'x' -> ClassItem.CodePoint(parseHexEscape())
                'u' -> ClassItem.CodePoint(parseUnicodeEscape())
                in '0'..'7' -> ClassItem.CodePoint(parseOctalEscape(ch))
                else -> ClassItem.CodePoint(ch.code)
            }
        }

        private fun parseEscapeOutsideClass(): PcreNode {
            pos++ // '\'
            if (pos >= src.length) throw PcreCompileException("Trailing backslash in pattern")
            val ch = src[pos++]
            return when (ch) {
                'd' -> PcreNode.Shorthand(PcreNode.ShorthandKind.DIGIT)
                'D' -> PcreNode.Shorthand(PcreNode.ShorthandKind.NON_DIGIT)
                'w' -> PcreNode.Shorthand(PcreNode.ShorthandKind.WORD)
                'W' -> PcreNode.Shorthand(PcreNode.ShorthandKind.NON_WORD)
                's' -> PcreNode.Shorthand(PcreNode.ShorthandKind.SPACE)
                'S' -> PcreNode.Shorthand(PcreNode.ShorthandKind.NON_SPACE)
                'h' -> PcreNode.Shorthand(PcreNode.ShorthandKind.HSPACE)
                'H' -> PcreNode.Shorthand(PcreNode.ShorthandKind.NON_HSPACE)
                'v' -> PcreNode.Shorthand(PcreNode.ShorthandKind.VSPACE)
                'V' -> PcreNode.Shorthand(PcreNode.ShorthandKind.NON_VSPACE)
                'R' -> PcreNode.Shorthand(PcreNode.ShorthandKind.NEWLINE_SEQ)
                'b' -> PcreNode.Anchor(PcreNode.AnchorKind.WORD_BOUNDARY)
                'B' -> PcreNode.Anchor(PcreNode.AnchorKind.NON_WORD_BOUNDARY)
                'A' -> PcreNode.Anchor(PcreNode.AnchorKind.INPUT_START)
                'Z' -> PcreNode.Anchor(PcreNode.AnchorKind.INPUT_END_OPT_NL)
                'z' -> PcreNode.Anchor(PcreNode.AnchorKind.INPUT_END)
                'G' -> PcreNode.Anchor(PcreNode.AnchorKind.MATCH_START)
                'n' -> PcreNode.Literal('\n'.code)
                'r' -> PcreNode.Literal('\r'.code)
                't' -> PcreNode.Literal('\t'.code)
                'f' -> PcreNode.Literal('\u000C'.code)
                'a' -> PcreNode.Literal(0x07)
                'e' -> PcreNode.Literal(0x1B)
                'x' -> PcreNode.Literal(parseHexEscape())
                'u' -> PcreNode.Literal(parseUnicodeEscape())
                'Q' -> parseQuoteLiteral()
                'g' -> parseGBackref()
                'k' -> parseKBackref()
                in '1'..'9' -> {
                    val start = pos - 1
                    while (pos < src.length && src[pos] in '0'..'9') pos++
                    val num = src.substring(start, pos).toInt()
                    PcreNode.Backref(num, null)
                }
                '0' -> PcreNode.Literal(parseOctalEscape('0'))
                else -> PcreNode.Literal(ch.code)
            }
        }

        private fun parseQuoteLiteral(): PcreNode {
            val items = mutableListOf<PcreNode>()
            while (pos < src.length) {
                if (src[pos] == '\\' && pos + 1 < src.length && src[pos + 1] == 'E') {
                    pos += 2
                    break
                }
                items.add(PcreNode.Literal(readCodePoint()))
            }
            return when (items.size) {
                0 -> PcreNode.Empty
                1 -> items[0]
                else -> PcreNode.Seq(items)
            }
        }

        private fun parseGBackref(): PcreNode {
            if (pos < src.length && src[pos] == '{') {
                val close = src.indexOf('}', pos + 1)
                if (close < 0) throw PcreCompileException("Unclosed \\g{...}")
                val inner = src.substring(pos + 1, close)
                pos = close + 1
                val num = inner.toIntOrNull()
                if (num != null) {
                    val resolved = if (num < 0) nextGroupIndex + num else num
                    return PcreNode.Backref(resolved, null)
                }
                return PcreNode.Backref(null, inner)
            }
            val start = pos
            while (pos < src.length && src[pos] in '0'..'9') pos++
            val num = src.substring(start, pos).toIntOrNull() ?: throw PcreCompileException("Invalid \\g reference")
            return PcreNode.Backref(num, null)
        }

        private fun parseKBackref(): PcreNode {
            if (pos >= src.length) throw PcreCompileException("Invalid \\k reference")
            val open = src[pos]
            val close = when (open) {
                '<' -> '>'
                '\'' -> '\''
                '{' -> '}'
                else -> throw PcreCompileException("Invalid \\k delimiter")
            }
            pos++
            val end = src.indexOf(close, pos)
            if (end < 0) throw PcreCompileException("Unclosed \\k reference")
            val name = src.substring(pos, end)
            pos = end + 1
            return PcreNode.Backref(null, name)
        }

        private fun parseHexEscape(): Int {
            if (pos < src.length && src[pos] == '{') {
                val close = src.indexOf('}', pos + 1)
                if (close < 0) throw PcreCompileException("Unclosed \\x{...}")
                val hex = src.substring(pos + 1, close)
                pos = close + 1
                return hex.toInt(16)
            }
            var v = 0
            var digits = 0
            while (digits < 2 && pos < src.length) {
                val d = hexDigit(src[pos])
                if (d < 0) break
                v = (v shl 4) or d
                pos++
                digits++
            }
            return v
        }

        private fun parseUnicodeEscape(): Int {
            if (pos < src.length && src[pos] == '{') {
                val close = src.indexOf('}', pos + 1)
                if (close < 0) throw PcreCompileException("Unclosed \\u{...}")
                val hex = src.substring(pos + 1, close)
                pos = close + 1
                return hex.toInt(16)
            }
            if (pos + 4 > src.length) throw PcreCompileException("Incomplete \\uXXXX escape")
            var v = 0
            for (k in 0 until 4) {
                val d = hexDigit(src[pos++])
                if (d < 0) throw PcreCompileException("Invalid hex digit in \\uXXXX")
                v = (v shl 4) or d
            }
            return v
        }

        private fun parseOctalEscape(firstDigit: Char): Int {
            var v = firstDigit.code - '0'.code
            var count = 1
            while (count < 3 && pos < src.length && src[pos] in '0'..'7') {
                v = (v shl 3) or (src[pos].code - '0'.code)
                pos++
                count++
            }
            return v and 0xFF
        }

        private fun readCodePoint(): Int {
            val ch = src[pos++]
            if ((currentFlags and PcrePattern.FLAG_UTF8) != 0 && ch.isHighSurrogate() && pos < src.length && src[pos].isLowSurrogate()) {
                val lo = src[pos++]
                return 0x10000 + (((ch.code - 0xD800) shl 10) or (lo.code - 0xDC00))
            }
            return ch.code
        }

        private fun hexDigit(ch: Char): Int = when (ch) {
            in '0'..'9' -> ch.code - '0'.code
            in 'a'..'f' -> ch.code - 'a'.code + 10
            in 'A'..'F' -> ch.code - 'A'.code + 10
            else -> -1
        }
    }
}

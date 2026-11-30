package com.nexustools.kphp.parser

/**
 * Pure-Kotlin PHP 8.5 lexical analyzer supporting inline HTML, PHP tags (`<?php`, `<?=`, `<?`, `?>`
 * with trailing-newline stripping), all numeric literals, comments, attributes (`#[`),
 * single/double-quoted strings with full escape sequences and interpolation, backtick shell
 * execution, and PHP 7.3+ flexible heredoc/nowdoc.
 */
class PhpLexer(
    private val source: String,
    private val filePath: String = "<unknown>",
    private val shortOpenTag: Boolean = true
) {
    private var offset: Int = 0
    private var line: Int = 1
    private var column: Int = 1

    private val stateStack: MutableList<StateEntry> = mutableListOf(StateEntry(PhpLexerState.INITIAL))
    private val pendingTokens: ArrayDeque<PhpToken> = ArrayDeque()
    private var halted: Boolean = false

    private data class StateEntry(
        val state: PhpLexerState,
        var braceDepth: Int = 0,
        var propertyStage: Int = 0,
        var varOffsetBrackets: Int = 0
    )

    private val currentEntry: StateEntry
        get() = stateStack.last()

    private val currentState: PhpLexerState
        get() = currentEntry.state

    fun tokenizeAll(): List<PhpToken> {
        val tokens = mutableListOf<PhpToken>()
        while (true) {
            val tok = nextToken()
            tokens.add(tok)
            if (tok.type == PhpTokenType.EOF) break
        }
        return tokens
    }

    fun haltAt(endOffset: Int) {
        offset = endOffset.coerceIn(0, source.length)
        pendingTokens.clear()
        halted = true
    }

    fun nextToken(): PhpToken {
        if (pendingTokens.isNotEmpty()) {
            return pendingTokens.removeFirst()
        }
        if (halted || offset >= source.length) {
            return PhpToken(PhpTokenType.EOF, "", "", pointSpan())
        }

        return when (currentState) {
            PhpLexerState.INITIAL -> lexInitial()
            PhpLexerState.IN_SCRIPTING -> lexScripting()
            PhpLexerState.CURLY_INTERP -> lexScripting()
            PhpLexerState.DOUBLE_QUOTES -> lexQuotedBody(isBacktick = false)
            PhpLexerState.BACKTICK -> lexQuotedBody(isBacktick = true)
            PhpLexerState.VAR_OFFSET -> lexVarOffset()
            PhpLexerState.LOOKING_FOR_PROPERTY -> lexLookingForProperty()
            PhpLexerState.HEREDOC, PhpLexerState.NOWDOC -> lexScripting()
        }
    }

    private fun lexInitial(): PhpToken {
        val startOffset = offset
        val startLine = line
        val startCol = column
        val sb = StringBuilder()

        while (offset < source.length) {
            val tag = matchOpenTagAt(offset)
            if (tag != null) {
                if (sb.isNotEmpty()) {
                    return PhpToken(
                        type = PhpTokenType.INLINE_HTML,
                        lexeme = sb.toString(),
                        value = sb.toString(),
                        span = makeSpan(startLine, startCol, startOffset)
                    )
                }
                val tagStartOffset = offset
                val tagStartLine = line
                val tagStartCol = column
                advanceBy(tag.length)
                stateStack.add(StateEntry(PhpLexerState.IN_SCRIPTING))
                val type = if (tag == "<?=") PhpTokenType.OPEN_TAG_ECHO else PhpTokenType.OPEN_TAG
                return PhpToken(
                    type = type,
                    lexeme = tag,
                    value = tag,
                    span = makeSpan(tagStartLine, tagStartCol, tagStartOffset)
                )
            }
            sb.append(advanceChar())
        }

        if (sb.isNotEmpty()) {
            return PhpToken(
                type = PhpTokenType.INLINE_HTML,
                lexeme = sb.toString(),
                value = sb.toString(),
                span = makeSpan(startLine, startCol, startOffset)
            )
        }
        return PhpToken(PhpTokenType.EOF, "", "", pointSpan())
    }

    private fun matchOpenTagAt(pos: Int): String? {
        if (pos + 1 >= source.length || source[pos] != '<' || source[pos + 1] != '?') return null
        if (pos + 2 < source.length && source[pos + 2] == '=') {
            return "<?="
        }
        if (pos + 4 < source.length &&
            source.regionMatches(pos + 2, "php", 0, 3, ignoreCase = true)
        ) {
            val after = pos + 5
            if (after >= source.length || isWhitespace(source[after])) {
                // Consume the single whitespace char after <?php if it's a space/tab/newline, matching PHP
                return source.substring(pos, after)
            }
        }
        if (shortOpenTag) {
            return "<?"
        }
        return null
    }

    private fun lexScripting(): PhpToken {
        skipWhitespaceAndComments()
        if (offset >= source.length) {
            return PhpToken(PhpTokenType.EOF, "", "", pointSpan())
        }

        val startOffset = offset
        val startLine = line
        val startCol = column
        val c = source[offset]

        // Close tag ?>
        if (currentState == PhpLexerState.IN_SCRIPTING && c == '?' && peek(1) == '>') {
            advanceBy(2)
            // PHP rule: a single trailing newline immediately after ?> is stripped
            if (offset < source.length) {
                if (source[offset] == '\r' && peek(1) == '\n') {
                    advanceBy(2)
                } else if (source[offset] == '\n' || source[offset] == '\r') {
                    advanceChar()
                }
            }
            popToInitial()
            return PhpToken(
                type = PhpTokenType.CLOSE_TAG,
                lexeme = "?>",
                value = "?>",
                span = makeSpan(startLine, startCol, startOffset)
            )
        }

        // Brace depth tracking for CURLY_INTERP
        if (currentState == PhpLexerState.CURLY_INTERP) {
            if (c == '{') {
                currentEntry.braceDepth++
                advanceChar()
                return PhpToken(PhpTokenType.LBRACE, "{", "{", makeSpan(startLine, startCol, startOffset))
            }
            if (c == '}') {
                currentEntry.braceDepth--
                advanceChar()
                val tok = PhpToken(PhpTokenType.RBRACE, "}", "}", makeSpan(startLine, startCol, startOffset))
                if (currentEntry.braceDepth <= 0) {
                    stateStack.removeAt(stateStack.lastIndex)
                }
                return tok
            }
        }

        // Attribute opener #[
        if (c == '#' && peek(1) == '[') {
            advanceBy(2)
            return PhpToken(PhpTokenType.HASH_LBRACKET, "#[", "#[", makeSpan(startLine, startCol, startOffset))
        }

        // Binary string literal b'...' or b"..."
        if ((c == 'b' || c == 'B') && (peek(1) == '\'' || peek(1) == '"')) {
            val quote = peek(1)
            advanceChar() // consume b/B
            return if (quote == '\'') {
                lexSingleQuotedString(startLine, startCol, startOffset, isBinary = true)
            } else {
                lexDoubleQuotedOrEnterMode(startLine, startCol, startOffset, isBinary = true)
            }
        }

        if (c == '\'') {
            return lexSingleQuotedString(startLine, startCol, startOffset, isBinary = false)
        }

        if (c == '"') {
            return lexDoubleQuotedOrEnterMode(startLine, startCol, startOffset, isBinary = false)
        }

        if (c == '`') {
            advanceChar()
            stateStack.add(StateEntry(PhpLexerState.BACKTICK))
            return PhpToken(PhpTokenType.BACKTICK, "`", "`", makeSpan(startLine, startCol, startOffset))
        }

        // Heredoc / Nowdoc <<<
        if (c == '<' && peek(1) == '<' && peek(2) == '<') {
            val heredocTok = tryLexHeredoc(startLine, startCol, startOffset)
            if (heredocTok != null) return heredocTok
        }

        // Variable $name or bare $
        if (c == '$') {
            if (offset + 1 < source.length && isIdentStart(source[offset + 1])) {
                advanceChar() // $
                val nameStart = offset
                while (offset < source.length && isIdentPart(source[offset])) {
                    advanceChar()
                }
                val varName = source.substring(nameStart, offset)
                val lexeme = "$$varName"
                return PhpToken(PhpTokenType.VARIABLE, lexeme, varName, makeSpan(startLine, startCol, startOffset))
            }
            advanceChar()
            return PhpToken(PhpTokenType.DOLLAR, "$", "$", makeSpan(startLine, startCol, startOffset))
        }

        // Numbers
        if (isDigit(c) || (c == '.' && isDigit(peek(1)))) {
            return lexNumber(startLine, startCol, startOffset)
        }

        // Identifiers & Keywords
        if (isIdentStart(c)) {
            while (offset < source.length && isIdentPart(source[offset])) {
                advanceChar()
            }
            val ident = source.substring(startOffset, offset)
            val span = makeSpan(startLine, startCol, startOffset)
            // yield from? No, `yield` is KW_YIELD, `from` is handled contextually by parser
            val type = KEYWORDS[ident.lowercase()] ?: PhpTokenType.IDENT
            return PhpToken(type, ident, ident, span)
        }

        // Multi-character operators (longest match first)
        return lexOperatorOrPunctuation(startLine, startCol, startOffset)
    }

    private fun skipWhitespaceAndComments() {
        while (offset < source.length) {
            val c = source[offset]
            if (isWhitespace(c)) {
                advanceChar()
                continue
            }
            if (c == '/' && peek(1) == '/') {
                advanceBy(2)
                while (offset < source.length && source[offset] != '\n' && source[offset] != '\r') {
                    if (currentState == PhpLexerState.IN_SCRIPTING && source[offset] == '?' && peek(1) == '>') {
                        break
                    }
                    advanceChar()
                }
                continue
            }
            if (c == '#' && peek(1) != '[') {
                advanceChar()
                while (offset < source.length && source[offset] != '\n' && source[offset] != '\r') {
                    if (currentState == PhpLexerState.IN_SCRIPTING && source[offset] == '?' && peek(1) == '>') {
                        break
                    }
                    advanceChar()
                }
                continue
            }
            if (c == '/' && peek(1) == '*') {
                advanceBy(2)
                while (offset < source.length) {
                    if (source[offset] == '*' && peek(1) == '/') {
                        advanceBy(2)
                        break
                    }
                    advanceChar()
                }
                continue
            }
            break
        }
    }

    private fun lexSingleQuotedString(
        startLine: Int,
        startCol: Int,
        startOffset: Int,
        isBinary: Boolean
    ): PhpToken {
        advanceChar() // opening '
        val sb = StringBuilder()
        while (offset < source.length) {
            val c = advanceChar()
            when (c) {
                '\\' -> {
                    if (offset < source.length) {
                        val next = source[offset]
                        if (next == '\\' || next == '\'') {
                            sb.append(advanceChar())
                        } else {
                            sb.append('\\')
                        }
                    } else {
                        sb.append('\\')
                    }
                }
                '\'' -> {
                    val lexeme = source.substring(startOffset, offset)
                    return PhpToken(
                        type = PhpTokenType.STRING_LITERAL,
                        lexeme = lexeme,
                        value = sb.toString(),
                        span = makeSpan(startLine, startCol, startOffset),
                        isBinaryString = isBinary
                    )
                }
                else -> sb.append(c)
            }
        }
        throw PhpParseException("Unterminated single-quoted string literal", makeSpan(startLine, startCol, startOffset))
    }

    private fun lexDoubleQuotedOrEnterMode(
        startLine: Int,
        startCol: Int,
        startOffset: Int,
        isBinary: Boolean
    ): PhpToken {
        advanceChar() // opening "
        // Fast path: check if there is any interpolation before closing "
        if (!hasInterpolationInDoubleQuoted(offset)) {
            val sb = StringBuilder()
            while (offset < source.length) {
                val c = source[offset]
                if (c == '"') {
                    advanceChar()
                    return PhpToken(
                        type = PhpTokenType.STRING_LITERAL,
                        lexeme = source.substring(startOffset, offset),
                        value = sb.toString(),
                        span = makeSpan(startLine, startCol, startOffset),
                        isBinaryString = isBinary
                    )
                }
                if (c == '\\') {
                    sb.append(readDoubleQuoteEscape(allowBacktick = false))
                } else {
                    sb.append(advanceChar())
                }
            }
            throw PhpParseException("Unterminated double-quoted string literal", makeSpan(startLine, startCol, startOffset))
        }

        stateStack.add(StateEntry(PhpLexerState.DOUBLE_QUOTES))
        return PhpToken(
            type = PhpTokenType.DOUBLE_QUOTE,
            lexeme = source.substring(startOffset, offset),
            value = "\"",
            span = makeSpan(startLine, startCol, startOffset),
            isBinaryString = isBinary
        )
    }

    private fun hasInterpolationInDoubleQuoted(fromPos: Int): Boolean {
        var i = fromPos
        while (i < source.length) {
            val c = source[i]
            if (c == '"') return false
            if (c == '\\') {
                i += 2
                continue
            }
            if (c == '{' && i + 1 < source.length && source[i + 1] == '$') {
                return true
            }
            if (c == '$') {
                val next = if (i + 1 < source.length) source[i + 1] else '\u0000'
                if (next == '{' || isIdentStart(next)) {
                    return true
                }
            }
            i++
        }
        return false
    }

    private fun lexQuotedBody(isBacktick: Boolean): PhpToken {
        val delimiter = if (isBacktick) '`' else '"'
        if (offset >= source.length) {
            throw PhpParseException(
                if (isBacktick) "Unterminated backtick expression" else "Unterminated string literal",
                pointSpan()
            )
        }

        val startOffset = offset
        val startLine = line
        val startCol = column
        val c = source[offset]

        if (c == delimiter) {
            advanceChar()
            stateStack.removeAt(stateStack.lastIndex)
            return PhpToken(
                type = if (isBacktick) PhpTokenType.END_BACKTICK else PhpTokenType.DOUBLE_QUOTE,
                lexeme = delimiter.toString(),
                value = delimiter.toString(),
                span = makeSpan(startLine, startCol, startOffset)
            )
        }

        if (c == '{' && peek(1) == '$') {
            advanceBy(2)
            stateStack.add(StateEntry(PhpLexerState.CURLY_INTERP, braceDepth = 1))
            return PhpToken(
                type = PhpTokenType.CURLY_OPEN,
                lexeme = "{\$" ,
                value = "{\$" ,
                span = makeSpan(startLine, startCol, startOffset)
            )
        }

        if (c == '$') {
            val next = peek(1)
            if (next == '{') {
                advanceBy(2)
                stateStack.add(StateEntry(PhpLexerState.CURLY_INTERP, braceDepth = 1))
                return PhpToken(
                    type = PhpTokenType.DOLLAR_OPEN_CURLY,
                    lexeme = "\${",
                    value = "\${",
                    span = makeSpan(startLine, startCol, startOffset)
                )
            }
            if (isIdentStart(next)) {
                advanceChar() // $
                val nameStart = offset
                while (offset < source.length && isIdentPart(source[offset])) {
                    advanceChar()
                }
                val varName = source.substring(nameStart, offset)
                // Check immediate follow-up in PHP simple interpolation: $a[idx], $a->prop, $a?->prop
                if (offset < source.length) {
                    if (source[offset] == '[') {
                        stateStack.add(StateEntry(PhpLexerState.VAR_OFFSET, varOffsetBrackets = 0))
                    } else if (source[offset] == '-' && peek(1) == '>' && isIdentStart(peek(2))) {
                        stateStack.add(StateEntry(PhpLexerState.LOOKING_FOR_PROPERTY, propertyStage = 0))
                    } else if (source[offset] == '?' && peek(1) == '-' && peek(2) == '>' && isIdentStart(peek(3))) {
                        stateStack.add(StateEntry(PhpLexerState.LOOKING_FOR_PROPERTY, propertyStage = 0))
                    }
                }
                return PhpToken(
                    type = PhpTokenType.VARIABLE,
                    lexeme = "$$varName",
                    value = varName,
                    span = makeSpan(startLine, startCol, startOffset)
                )
            }
        }

        val sb = StringBuilder()
        while (offset < source.length) {
            val ch = source[offset]
            if (ch == delimiter) break
            if (ch == '{' && peek(1) == '$') break
            if (ch == '$' && (peek(1) == '{' || isIdentStart(peek(1)))) break
            if (ch == '\\') {
                sb.append(readDoubleQuoteEscape(allowBacktick = isBacktick))
            } else {
                sb.append(advanceChar())
            }
        }
        return PhpToken(
            type = PhpTokenType.ENCAPSED_AND_WHITESPACE,
            lexeme = source.substring(startOffset, offset),
            value = sb.toString(),
            span = makeSpan(startLine, startCol, startOffset)
        )
    }

    private fun lexVarOffset(): PhpToken {
        val startOffset = offset
        val startLine = line
        val startCol = column
        if (offset >= source.length) {
            stateStack.removeAt(stateStack.lastIndex)
            return nextToken()
        }
        val c = source[offset]
        return when {
            c == '[' -> {
                advanceChar()
                currentEntry.varOffsetBrackets++
                PhpToken(PhpTokenType.LBRACKET, "[", "[", makeSpan(startLine, startCol, startOffset))
            }
            c == ']' -> {
                advanceChar()
                currentEntry.varOffsetBrackets--
                if (currentEntry.varOffsetBrackets <= 0) {
                    stateStack.removeAt(stateStack.lastIndex)
                }
                PhpToken(PhpTokenType.RBRACKET, "]", "]", makeSpan(startLine, startCol, startOffset))
            }
            c == '-' -> {
                advanceChar()
                PhpToken(PhpTokenType.MINUS, "-", "-", makeSpan(startLine, startCol, startOffset))
            }
            c == '$' && isIdentStart(peek(1)) -> {
                advanceChar()
                val nameStart = offset
                while (offset < source.length && isIdentPart(source[offset])) advanceChar()
                val name = source.substring(nameStart, offset)
                PhpToken(PhpTokenType.VARIABLE, "$$name", name, makeSpan(startLine, startCol, startOffset))
            }
            isDigit(c) -> lexNumber(startLine, startCol, startOffset)
            isIdentStart(c) -> {
                while (offset < source.length && isIdentPart(source[offset])) advanceChar()
                val ident = source.substring(startOffset, offset)
                PhpToken(PhpTokenType.IDENT, ident, ident, makeSpan(startLine, startCol, startOffset))
            }
            else -> {
                stateStack.removeAt(stateStack.lastIndex)
                nextToken()
            }
        }
    }

    private fun lexLookingForProperty(): PhpToken {
        val startOffset = offset
        val startLine = line
        val startCol = column
        if (currentEntry.propertyStage == 0) {
            currentEntry.propertyStage = 1
            if (source[offset] == '?' && peek(1) == '-' && peek(2) == '>') {
                advanceBy(3)
                return PhpToken(PhpTokenType.NULLSAFE_ARROW, "?->", "?->", makeSpan(startLine, startCol, startOffset))
            }
            if (source[offset] == '-' && peek(1) == '>') {
                advanceBy(2)
                return PhpToken(PhpTokenType.ARROW, "->", "->", makeSpan(startLine, startCol, startOffset))
            }
        }
        stateStack.removeAt(stateStack.lastIndex)
        if (offset < source.length && isIdentStart(source[offset])) {
            while (offset < source.length && isIdentPart(source[offset])) advanceChar()
            val ident = source.substring(startOffset, offset)
            return PhpToken(PhpTokenType.IDENT, ident, ident, makeSpan(startLine, startCol, startOffset))
        }
        return nextToken()
    }

    private fun tryLexHeredoc(startLine: Int, startCol: Int, startOffset: Int): PhpToken? {
        var pos = offset + 3
        while (pos < source.length && (source[pos] == ' ' || source[pos] == '\t')) pos++
        if (pos >= source.length) return null

        val isNowdoc: Boolean
        val label: String
        when (source[pos]) {
            '\'' -> {
                isNowdoc = true
                pos++
                val lStart = pos
                if (pos >= source.length || !isIdentStart(source[pos])) return null
                while (pos < source.length && isIdentPart(source[pos])) pos++
                if (pos >= source.length || source[pos] != '\'') return null
                label = source.substring(lStart, pos)
                pos++
            }
            '"' -> {
                isNowdoc = false
                pos++
                val lStart = pos
                if (pos >= source.length || !isIdentStart(source[pos])) return null
                while (pos < source.length && isIdentPart(source[pos])) pos++
                if (pos >= source.length || source[pos] != '"') return null
                label = source.substring(lStart, pos)
                pos++
            }
            else -> {
                isNowdoc = false
                if (!isIdentStart(source[pos])) return null
                val lStart = pos
                while (pos < source.length && isIdentPart(source[pos])) pos++
                label = source.substring(lStart, pos)
            }
        }

        // Must be followed by newline
        if (pos < source.length && source[pos] == '\r' && pos + 1 < source.length && source[pos + 1] == '\n') {
            pos += 2
        } else if (pos < source.length && (source[pos] == '\n' || source[pos] == '\r')) {
            pos += 1
        } else {
            return null
        }

        val bodyStartOffset = pos
        advanceBy(bodyStartOffset - offset)
        val bodyStartLine = line
        val bodyStartCol = column

        // Scan line-by-line until closing marker ^[ \t]*LABEL(?![a-zA-Z0-9_\x80-\xff])
        var closingIndent = ""
        var closingLineStart = -1
        var closingEndOffset = -1
        var scanPos = bodyStartOffset

        while (scanPos <= source.length) {
            val lineStart = scanPos
            var indentEnd = lineStart
            while (indentEnd < source.length && (source[indentEnd] == ' ' || source[indentEnd] == '\t')) {
                indentEnd++
            }
            if (indentEnd + label.length <= source.length &&
                source.regionMatches(indentEnd, label, 0, label.length, ignoreCase = false)
            ) {
                val afterLabel = indentEnd + label.length
                if (afterLabel >= source.length || !isIdentPart(source[afterLabel])) {
                    closingIndent = source.substring(lineStart, indentEnd)
                    closingLineStart = lineStart
                    closingEndOffset = afterLabel
                    break
                }
            }
            // Advance to next line
            val nl = findNextLineStart(scanPos)
            if (nl < 0) break
            scanPos = nl
        }

        if (closingLineStart < 0) {
            throw PhpParseException("Unterminated heredoc/nowdoc '$label'", makeSpan(startLine, startCol, startOffset))
        }

        // Raw body excludes the single newline immediately preceding closingLineStart
        var rawBodyEnd = closingLineStart
        if (rawBodyEnd > bodyStartOffset) {
            if (source[rawBodyEnd - 1] == '\n') {
                rawBodyEnd--
                if (rawBodyEnd > bodyStartOffset && source[rawBodyEnd - 1] == '\r') {
                    rawBodyEnd--
                }
            } else if (source[rawBodyEnd - 1] == '\r') {
                rawBodyEnd--
            }
        }
        val rawBody = source.substring(bodyStartOffset, rawBodyEnd)

        // Advance lexer state to closingEndOffset
        advanceBy(closingEndOffset - offset)
        val endSpan = makeSpan(startLine, startCol, startOffset)

        val strippedBody = stripFlexibleHeredocIndentation(rawBody, closingIndent, label, endSpan)
        val startToken = PhpToken(
            type = PhpTokenType.START_HEREDOC,
            lexeme = source.substring(startOffset, bodyStartOffset),
            value = label,
            span = PhpSourceSpan(filePath, startLine, startCol, bodyStartLine, bodyStartCol, startOffset, bodyStartOffset)
        )

        if (isNowdoc) {
            if (strippedBody.isNotEmpty()) {
                pendingTokens.addLast(
                    PhpToken(
                        type = PhpTokenType.ENCAPSED_AND_WHITESPACE,
                        lexeme = strippedBody,
                        value = strippedBody,
                        span = endSpan
                    )
                )
            }
            pendingTokens.addLast(PhpToken(PhpTokenType.END_HEREDOC, label, label, endSpan))
            return startToken
        }

        // Tokenize heredoc body with an inner sub-lexer in DOUBLE_QUOTES mode
        if (strippedBody.isNotEmpty()) {
            val subTokens = tokenizeHeredocBody(strippedBody, bodyStartLine, bodyStartCol)
            for (t in subTokens) {
                pendingTokens.addLast(t)
            }
        }
        pendingTokens.addLast(PhpToken(PhpTokenType.END_HEREDOC, label, label, endSpan))
        return startToken
    }

    private fun tokenizeHeredocBody(body: String, baseLine: Int, baseCol: Int): List<PhpToken> {
        // Append a synthetic sentinel quote only via sub-lexer in DOUBLE_QUOTES mode?
        // Better: drive a sub-lexer initialized directly in DOUBLE_QUOTES on `body + "\u0000"`? No, `body` might contain `"`.
        // Sub-lexer with HEREDOC mode where `delimiter` doesn't close on `"`, only EOF!
        val result = mutableListOf<PhpToken>()
        val sub = PhpLexer(body, filePath, shortOpenTag)
        sub.line = baseLine
        sub.column = baseCol
        sub.stateStack.clear()
        sub.stateStack.add(StateEntry(PhpLexerState.HEREDOC))
        while (sub.offset < body.length) {
            val tok = sub.nextHeredocBodyToken()
            if (tok.type == PhpTokenType.EOF) break
            result.add(tok)
        }
        return result
    }

    private fun nextHeredocBodyToken(): PhpToken {
        if (pendingTokens.isNotEmpty()) return pendingTokens.removeFirst()
        if (offset >= source.length) return PhpToken(PhpTokenType.EOF, "", "", pointSpan())
        return when (currentState) {
            PhpLexerState.HEREDOC -> lexHeredocSegment()
            PhpLexerState.CURLY_INTERP -> lexScripting()
            PhpLexerState.VAR_OFFSET -> lexVarOffset()
            PhpLexerState.LOOKING_FOR_PROPERTY -> lexLookingForProperty()
            else -> lexScripting()
        }
    }

    private fun lexHeredocSegment(): PhpToken {
        val startOffset = offset
        val startLine = line
        val startCol = column
        val c = source[offset]

        if (c == '{' && peek(1) == '$') {
            advanceBy(2)
            stateStack.add(StateEntry(PhpLexerState.CURLY_INTERP, braceDepth = 1))
            return PhpToken(PhpTokenType.CURLY_OPEN, "{\$" , "{\$" , makeSpan(startLine, startCol, startOffset))
        }

        if (c == '$') {
            val next = peek(1)
            if (next == '{') {
                advanceBy(2)
                stateStack.add(StateEntry(PhpLexerState.CURLY_INTERP, braceDepth = 1))
                return PhpToken(PhpTokenType.DOLLAR_OPEN_CURLY, "\${", "\${", makeSpan(startLine, startCol, startOffset))
            }
            if (isIdentStart(next)) {
                advanceChar()
                val nameStart = offset
                while (offset < source.length && isIdentPart(source[offset])) advanceChar()
                val varName = source.substring(nameStart, offset)
                if (offset < source.length) {
                    if (source[offset] == '[') {
                        stateStack.add(StateEntry(PhpLexerState.VAR_OFFSET, varOffsetBrackets = 0))
                    } else if (source[offset] == '-' && peek(1) == '>' && isIdentStart(peek(2))) {
                        stateStack.add(StateEntry(PhpLexerState.LOOKING_FOR_PROPERTY, propertyStage = 0))
                    } else if (source[offset] == '?' && peek(1) == '-' && peek(2) == '>' && isIdentStart(peek(3))) {
                        stateStack.add(StateEntry(PhpLexerState.LOOKING_FOR_PROPERTY, propertyStage = 0))
                    }
                }
                return PhpToken(PhpTokenType.VARIABLE, "$$varName", varName, makeSpan(startLine, startCol, startOffset))
            }
        }

        val sb = StringBuilder()
        while (offset < source.length) {
            val ch = source[offset]
            if (ch == '{' && peek(1) == '$') break
            if (ch == '$' && (peek(1) == '{' || isIdentStart(peek(1)))) break
            if (ch == '\\') {
                sb.append(readDoubleQuoteEscape(allowBacktick = false, keepDoubleQuoteLiteral = true))
            } else {
                sb.append(advanceChar())
            }
        }
        return PhpToken(
            type = PhpTokenType.ENCAPSED_AND_WHITESPACE,
            lexeme = source.substring(startOffset, offset),
            value = sb.toString(),
            span = makeSpan(startLine, startCol, startOffset)
        )
    }

    private fun stripFlexibleHeredocIndentation(
        rawBody: String,
        indent: String,
        label: String,
        span: PhpSourceSpan
    ): String {
        if (rawBody.isEmpty() || indent.isEmpty()) return rawBody
        val sb = StringBuilder(rawBody.length)
        var i = 0
        while (i <= rawBody.length) {
            var lineEnd = i
            while (lineEnd < rawBody.length && rawBody[lineEnd] != '\n' && rawBody[lineEnd] != '\r') {
                lineEnd++
            }
            val lineText = rawBody.substring(i, lineEnd)
            val nlStart = lineEnd
            if (lineEnd < rawBody.length) {
                if (rawBody[lineEnd] == '\r' && lineEnd + 1 < rawBody.length && rawBody[lineEnd + 1] == '\n') {
                    lineEnd += 2
                } else {
                    lineEnd += 1
                }
            }
            val lineBreak = rawBody.substring(nlStart, lineEnd)
            if (lineText.isEmpty()) {
                sb.append(lineBreak)
            } else {
                if (!lineText.startsWith(indent)) {
                    throw PhpParseException(
                        "Invalid body indentation level in heredoc/nowdoc '$label'",
                        span
                    )
                }
                sb.append(lineText.substring(indent.length))
                sb.append(lineBreak)
            }
            if (lineEnd >= rawBody.length && nlStart == rawBody.length) break
            i = lineEnd
            if (i == rawBody.length) break
        }
        return sb.toString()
    }

    private fun findNextLineStart(from: Int): Int {
        var p = from
        while (p < source.length) {
            if (source[p] == '\r') {
                return if (p + 1 < source.length && source[p + 1] == '\n') p + 2 else p + 1
            }
            if (source[p] == '\n') {
                return p + 1
            }
            p++
        }
        return -1
    }

    private fun readDoubleQuoteEscape(
        allowBacktick: Boolean,
        keepDoubleQuoteLiteral: Boolean = false
    ): String {
        advanceChar() // consume '\'
        if (offset >= source.length) return "\\"
        val c = advanceChar()
        return when (c) {
            'n' -> "\n"
            'r' -> "\r"
            't' -> "\t"
            'v' -> "\u000B"
            'e' -> "\u001B"
            'f' -> "\u000C"
            '\\' -> "\\"
            '$' -> "$"
            '"' -> if (keepDoubleQuoteLiteral) "\\\"" else "\""
            '`' -> if (allowBacktick) "`" else "\\`"
            'x' -> {
                val hex = StringBuilder()
                while (hex.length < 2 && offset < source.length && isHexDigit(source[offset])) {
                    hex.append(advanceChar())
                }
                if (hex.isEmpty()) "\\x" else hex.toString().toInt(16).toChar().toString()
            }
            'u' -> {
                if (offset < source.length && source[offset] == '{') {
                    val savedOffset = offset
                    val savedLine = line
                    val savedCol = column
                    advanceChar() // '{'
                    val hex = StringBuilder()
                    while (offset < source.length && isHexDigit(source[offset])) {
                        hex.append(advanceChar())
                    }
                    if (hex.isNotEmpty() && offset < source.length && source[offset] == '}') {
                        advanceChar() // '}'
                        val cp = hex.toString().toIntOrNull(16)
                        if (cp != null && cp in 0..0x10FFFF) {
                            return codePointToString(cp)
                        }
                    }
                    offset = savedOffset
                    line = savedLine
                    column = savedCol
                }
                "\\u"
            }
            in '0'..'7' -> {
                val oct = StringBuilder().append(c)
                while (oct.length < 3 && offset < source.length && source[offset] in '0'..'7') {
                    oct.append(advanceChar())
                }
                (oct.toString().toInt(8) and 0xFF).toChar().toString()
            }
            else -> "\\$c"
        }
    }

    private fun codePointToString(cp: Int): String {
        if (cp <= 0xFFFF) return cp.toChar().toString()
        val u = cp - 0x10000
        val high = ((u ushr 10) + 0xD800).toChar()
        val low = ((u and 0x3FF) + 0xDC00).toChar()
        return charArrayOf(high, low).concatToString()
    }

    private fun lexNumber(startLine: Int, startCol: Int, startOffset: Int): PhpToken {
        val c = source[offset]
        if (c == '0' && offset + 1 < source.length) {
            val next = source[offset + 1]
            if (next == 'x' || next == 'X') {
                advanceBy(2)
                consumeDigitsWithUnderscores(::isHexDigit, startLine, startCol, startOffset)
                val lexeme = source.substring(startOffset, offset)
                val clean = lexeme.substring(2).replace("_", "")
                val parsed = clean.toLongOrNull(16)
                val span = makeSpan(startLine, startCol, startOffset)
                return if (parsed != null) {
                    PhpToken(PhpTokenType.INT_LITERAL, lexeme, parsed.toString(), span)
                } else {
                    val dbl = clean.fold(0.0) { acc, ch -> acc * 16.0 + ch.digitToInt(16) }
                    PhpToken(PhpTokenType.FLOAT_LITERAL, lexeme, dbl.toString(), span)
                }
            }
            if (next == 'b' || next == 'B') {
                advanceBy(2)
                consumeDigitsWithUnderscores({ it == '0' || it == '1' }, startLine, startCol, startOffset)
                val lexeme = source.substring(startOffset, offset)
                val clean = lexeme.substring(2).replace("_", "")
                val parsed = clean.toLongOrNull(2)
                val span = makeSpan(startLine, startCol, startOffset)
                return if (parsed != null) {
                    PhpToken(PhpTokenType.INT_LITERAL, lexeme, parsed.toString(), span)
                } else {
                    val dbl = clean.fold(0.0) { acc, ch -> acc * 2.0 + (ch - '0') }
                    PhpToken(PhpTokenType.FLOAT_LITERAL, lexeme, dbl.toString(), span)
                }
            }
            if (next == 'o' || next == 'O') {
                advanceBy(2)
                consumeDigitsWithUnderscores({ it in '0'..'7' }, startLine, startCol, startOffset)
                val lexeme = source.substring(startOffset, offset)
                val clean = lexeme.substring(2).replace("_", "")
                val parsed = clean.toLongOrNull(8)
                val span = makeSpan(startLine, startCol, startOffset)
                return if (parsed != null) {
                    PhpToken(PhpTokenType.INT_LITERAL, lexeme, parsed.toString(), span)
                } else {
                    val dbl = clean.fold(0.0) { acc, ch -> acc * 8.0 + (ch - '0') }
                    PhpToken(PhpTokenType.FLOAT_LITERAL, lexeme, dbl.toString(), span)
                }
            }
        }

        // Decimal or legacy octal or float
        if (c != '.') {
            consumeDigitsWithUnderscores(::isDigit, startLine, startCol, startOffset)
        }
        var isFloat = false
        if (offset < source.length && source[offset] == '.') {
            // Check that '.' isn't part of '..' or object/concat? In PHP `1.` IS a float!
            isFloat = true
            advanceChar()
            if (offset < source.length && isDigit(source[offset])) {
                consumeDigitsWithUnderscores(::isDigit, startLine, startCol, startOffset)
            }
        }
        if (offset < source.length && (source[offset] == 'e' || source[offset] == 'E')) {
            val expNext = peek(1)
            val hasDigits = isDigit(expNext) || ((expNext == '+' || expNext == '-') && isDigit(peek(2)))
            if (hasDigits) {
                isFloat = true
                advanceChar() // e/E
                if (source[offset] == '+' || source[offset] == '-') {
                    advanceChar()
                }
                consumeDigitsWithUnderscores(::isDigit, startLine, startCol, startOffset)
            }
        }

        val lexeme = source.substring(startOffset, offset)
        val clean = lexeme.replace("_", "")
        val span = makeSpan(startLine, startCol, startOffset)
        if (isFloat) {
            return PhpToken(PhpTokenType.FLOAT_LITERAL, lexeme, clean, span)
        }

        // Legacy octal: starts with 0 and length > 1
        if (clean.length > 1 && clean[0] == '0') {
            for (i in 1 until clean.length) {
                if (clean[i] !in '0'..'7') {
                    throw PhpParseException("Invalid numeric literal '$lexeme'", span)
                }
            }
            val octVal = clean.substring(1).toLongOrNull(8)
            return if (octVal != null) {
                PhpToken(PhpTokenType.INT_LITERAL, lexeme, octVal.toString(), span)
            } else {
                val dbl = clean.substring(1).fold(0.0) { acc, ch -> acc * 8.0 + (ch - '0') }
                PhpToken(PhpTokenType.FLOAT_LITERAL, lexeme, dbl.toString(), span)
            }
        }

        val intVal = clean.toLongOrNull()
        return if (intVal != null) {
            PhpToken(PhpTokenType.INT_LITERAL, lexeme, intVal.toString(), span)
        } else {
            PhpToken(PhpTokenType.FLOAT_LITERAL, lexeme, clean, span)
        }
    }

    private inline fun consumeDigitsWithUnderscores(
        predicate: (Char) -> Boolean,
        startLine: Int,
        startCol: Int,
        startOffset: Int
    ) {
        if (offset >= source.length || !predicate(source[offset])) {
            throw PhpParseException("Invalid numeric literal", makeSpan(startLine, startCol, startOffset))
        }
        while (offset < source.length) {
            val ch = source[offset]
            if (predicate(ch)) {
                advanceChar()
            } else if (ch == '_' && offset + 1 < source.length && predicate(source[offset + 1])) {
                advanceChar()
            } else {
                break
            }
        }
    }

    private fun lexOperatorOrPunctuation(startLine: Int, startCol: Int, startOffset: Int): PhpToken {
        val c0 = source[offset]
        val c1 = peek(1)
        val c2 = peek(2)

        fun emit(type: PhpTokenType, count: Int): PhpToken {
            val lexeme = source.substring(startOffset, startOffset + count)
            advanceBy(count)
            return PhpToken(type, lexeme, lexeme, makeSpan(startLine, startCol, startOffset))
        }

        // 3-char operators
        if (c0 == '.' && c1 == '.' && c2 == '.') return emit(PhpTokenType.ELLIPSIS, 3)
        if (c0 == '=' && c1 == '=' && c2 == '=') return emit(PhpTokenType.IDENTICAL, 3)
        if (c0 == '!' && c1 == '=' && c2 == '=') return emit(PhpTokenType.NOT_IDENTICAL, 3)
        if (c0 == '<' && c1 == '=' && c2 == '>') return emit(PhpTokenType.SPACESHIP, 3)
        if (c0 == '?' && c1 == '-' && c2 == '>') return emit(PhpTokenType.NULLSAFE_ARROW, 3)
        if (c0 == '?' && c1 == '?' && c2 == '=') return emit(PhpTokenType.COALESCE_ASSIGN, 3)
        if (c0 == '*' && c1 == '*' && c2 == '=') return emit(PhpTokenType.POW_ASSIGN, 3)
        if (c0 == '<' && c1 == '<' && c2 == '=') return emit(PhpTokenType.SHIFT_LEFT_ASSIGN, 3)
        if (c0 == '>' && c1 == '>' && c2 == '=') return emit(PhpTokenType.SHIFT_RIGHT_ASSIGN, 3)

        // 2-char operators
        if (c0 == ':' && c1 == ':') return emit(PhpTokenType.DOUBLE_COLON, 2)
        if (c0 == '-' && c1 == '>') return emit(PhpTokenType.ARROW, 2)
        if (c0 == '=' && c1 == '>') return emit(PhpTokenType.DOUBLE_ARROW, 2)
        if (c0 == '*' && c1 == '*') return emit(PhpTokenType.POW, 2)
        if (c0 == '+' && c1 == '+') return emit(PhpTokenType.PLUS_PLUS, 2)
        if (c0 == '-' && c1 == '-') return emit(PhpTokenType.MINUS_MINUS, 2)
        if (c0 == '<' && c1 == '<') return emit(PhpTokenType.SHIFT_LEFT, 2)
        if (c0 == '>' && c1 == '>') return emit(PhpTokenType.SHIFT_RIGHT, 2)
        if (c0 == '&' && c1 == '&') return emit(PhpTokenType.AMP_AMP, 2)
        if (c0 == '|' && c1 == '|') return emit(PhpTokenType.PIPE_PIPE, 2)
        if (c0 == '|' && c1 == '>') return emit(PhpTokenType.PIPE_OP, 2)
        if (c0 == '?' && c1 == '?') return emit(PhpTokenType.COALESCE, 2)
        if (c0 == '=' && c1 == '=') return emit(PhpTokenType.EQ, 2)
        if (c0 == '!' && c1 == '=') return emit(PhpTokenType.NEQ, 2)
        if (c0 == '<' && c1 == '>') return emit(PhpTokenType.NEQ, 2)
        if (c0 == '<' && c1 == '=') return emit(PhpTokenType.LTE, 2)
        if (c0 == '>' && c1 == '=') return emit(PhpTokenType.GTE, 2)
        if (c0 == '+' && c1 == '=') return emit(PhpTokenType.PLUS_ASSIGN, 2)
        if (c0 == '-' && c1 == '=') return emit(PhpTokenType.MINUS_ASSIGN, 2)
        if (c0 == '*' && c1 == '=') return emit(PhpTokenType.STAR_ASSIGN, 2)
        if (c0 == '/' && c1 == '=') return emit(PhpTokenType.SLASH_ASSIGN, 2)
        if (c0 == '%' && c1 == '=') return emit(PhpTokenType.PERCENT_ASSIGN, 2)
        if (c0 == '.' && c1 == '=') return emit(PhpTokenType.DOT_ASSIGN, 2)
        if (c0 == '&' && c1 == '=') return emit(PhpTokenType.AMP_ASSIGN, 2)
        if (c0 == '|' && c1 == '=') return emit(PhpTokenType.PIPE_ASSIGN, 2)
        if (c0 == '^' && c1 == '=') return emit(PhpTokenType.CARET_ASSIGN, 2)

        // 1-char operators & punctuation
        return when (c0) {
            '(' -> emit(PhpTokenType.LPAREN, 1)
            ')' -> emit(PhpTokenType.RPAREN, 1)
            '{' -> emit(PhpTokenType.LBRACE, 1)
            '}' -> emit(PhpTokenType.RBRACE, 1)
            '[' -> emit(PhpTokenType.LBRACKET, 1)
            ']' -> emit(PhpTokenType.RBRACKET, 1)
            ',' -> emit(PhpTokenType.COMMA, 1)
            ';' -> emit(PhpTokenType.SEMICOLON, 1)
            ':' -> emit(PhpTokenType.COLON, 1)
            '?' -> emit(PhpTokenType.QUESTION, 1)
            '@' -> emit(PhpTokenType.AT, 1)
            '\\' -> emit(PhpTokenType.NS_SEPARATOR, 1)
            '+' -> emit(PhpTokenType.PLUS, 1)
            '-' -> emit(PhpTokenType.MINUS, 1)
            '*' -> emit(PhpTokenType.STAR, 1)
            '/' -> emit(PhpTokenType.SLASH, 1)
            '%' -> emit(PhpTokenType.PERCENT, 1)
            '.' -> emit(PhpTokenType.DOT, 1)
            '&' -> emit(PhpTokenType.AMP, 1)
            '|' -> emit(PhpTokenType.PIPE, 1)
            '^' -> emit(PhpTokenType.CARET, 1)
            '~' -> emit(PhpTokenType.TILDE, 1)
            '!' -> emit(PhpTokenType.BANG, 1)
            '=' -> emit(PhpTokenType.ASSIGN, 1)
            '<' -> emit(PhpTokenType.LT, 1)
            '>' -> emit(PhpTokenType.GT, 1)
            else -> throw PhpParseException("Unexpected character '$c0'", makeSpan(startLine, startCol, startOffset))
        }
    }

    private fun popToInitial() {
        while (stateStack.size > 1) {
            stateStack.removeAt(stateStack.lastIndex)
        }
        stateStack[0] = StateEntry(PhpLexerState.INITIAL)
    }

    private fun peek(delta: Int): Char {
        val idx = offset + delta
        return if (idx in source.indices) source[idx] else '\u0000'
    }

    private fun advanceChar(): Char {
        val c = source[offset++]
        if (c == '\n') {
            line++
            column = 1
        } else if (c == '\r') {
            if (offset < source.length && source[offset] == '\n') {
                // Next advance will increment line; keep line accurate on \r alone too
                column++
            } else {
                line++
                column = 1
            }
        } else {
            column++
        }
        return c
    }

    private fun advanceBy(count: Int) {
        repeat(count) {
            if (offset < source.length) advanceChar()
        }
    }

    private fun pointSpan(): PhpSourceSpan = PhpSourceSpan(filePath, line, column, line, column, offset, offset)

    private fun makeSpan(startLine: Int, startCol: Int, startOffset: Int): PhpSourceSpan =
        PhpSourceSpan(filePath, startLine, startCol, line, column, startOffset, offset)

    private fun isWhitespace(c: Char): Boolean = c == ' ' || c == '\t' || c == '\n' || c == '\r'
    private fun isDigit(c: Char): Boolean = c in '0'..'9'
    private fun isHexDigit(c: Char): Boolean = c in '0'..'9' || c in 'a'..'f' || c in 'A'..'F'
    private fun isIdentStart(c: Char): Boolean =
        c == '_' || c in 'a'..'z' || c in 'A'..'Z' || c.code >= 0x80

    private fun isIdentPart(c: Char): Boolean = isIdentStart(c) || isDigit(c)

    companion object {
        private val KEYWORDS: Map<String, PhpTokenType> = mapOf(
            "__file__" to PhpTokenType.MAGIC_FILE,
            "__dir__" to PhpTokenType.MAGIC_DIR,
            "__line__" to PhpTokenType.MAGIC_LINE,
            "__function__" to PhpTokenType.MAGIC_FUNCTION,
            "__class__" to PhpTokenType.MAGIC_CLASS,
            "__trait__" to PhpTokenType.MAGIC_TRAIT,
            "__method__" to PhpTokenType.MAGIC_METHOD,
            "__namespace__" to PhpTokenType.MAGIC_NAMESPACE,
            "__property__" to PhpTokenType.MAGIC_PROPERTY,
            "abstract" to PhpTokenType.KW_ABSTRACT,
            "and" to PhpTokenType.KW_AND,
            "array" to PhpTokenType.KW_ARRAY,
            "as" to PhpTokenType.KW_AS,
            "break" to PhpTokenType.KW_BREAK,
            "callable" to PhpTokenType.KW_CALLABLE,
            "case" to PhpTokenType.KW_CASE,
            "catch" to PhpTokenType.KW_CATCH,
            "class" to PhpTokenType.KW_CLASS,
            "clone" to PhpTokenType.KW_CLONE,
            "const" to PhpTokenType.KW_CONST,
            "continue" to PhpTokenType.KW_CONTINUE,
            "declare" to PhpTokenType.KW_DECLARE,
            "default" to PhpTokenType.KW_DEFAULT,
            "do" to PhpTokenType.KW_DO,
            "echo" to PhpTokenType.KW_ECHO,
            "else" to PhpTokenType.KW_ELSE,
            "elseif" to PhpTokenType.KW_ELSEIF,
            "empty" to PhpTokenType.KW_EMPTY,
            "enddeclare" to PhpTokenType.KW_ENDDECLARE,
            "endfor" to PhpTokenType.KW_ENDFOR,
            "endforeach" to PhpTokenType.KW_ENDFOREACH,
            "endif" to PhpTokenType.KW_ENDIF,
            "endswitch" to PhpTokenType.KW_ENDSWITCH,
            "endwhile" to PhpTokenType.KW_ENDWHILE,
            "enum" to PhpTokenType.KW_ENUM,
            "eval" to PhpTokenType.KW_EVAL,
            "exit" to PhpTokenType.KW_EXIT,
            "die" to PhpTokenType.KW_EXIT,
            "extends" to PhpTokenType.KW_EXTENDS,
            "final" to PhpTokenType.KW_FINAL,
            "finally" to PhpTokenType.KW_FINALLY,
            "fn" to PhpTokenType.KW_FN,
            "for" to PhpTokenType.KW_FOR,
            "foreach" to PhpTokenType.KW_FOREACH,
            "function" to PhpTokenType.KW_FUNCTION,
            "global" to PhpTokenType.KW_GLOBAL,
            "goto" to PhpTokenType.KW_GOTO,
            "__halt_compiler" to PhpTokenType.KW_HALT_COMPILER,
            "if" to PhpTokenType.KW_IF,
            "implements" to PhpTokenType.KW_IMPLEMENTS,
            "include" to PhpTokenType.KW_INCLUDE,
            "include_once" to PhpTokenType.KW_INCLUDE_ONCE,
            "instanceof" to PhpTokenType.KW_INSTANCEOF,
            "insteadof" to PhpTokenType.KW_INSTEADOF,
            "interface" to PhpTokenType.KW_INTERFACE,
            "isset" to PhpTokenType.KW_ISSET,
            "list" to PhpTokenType.KW_LIST,
            "match" to PhpTokenType.KW_MATCH,
            "namespace" to PhpTokenType.KW_NAMESPACE,
            "new" to PhpTokenType.KW_NEW,
            "or" to PhpTokenType.KW_OR,
            "print" to PhpTokenType.KW_PRINT,
            "private" to PhpTokenType.KW_PRIVATE,
            "protected" to PhpTokenType.KW_PROTECTED,
            "public" to PhpTokenType.KW_PUBLIC,
            "readonly" to PhpTokenType.KW_READONLY,
            "require" to PhpTokenType.KW_REQUIRE,
            "require_once" to PhpTokenType.KW_REQUIRE_ONCE,
            "return" to PhpTokenType.KW_RETURN,
            "static" to PhpTokenType.KW_STATIC,
            "switch" to PhpTokenType.KW_SWITCH,
            "throw" to PhpTokenType.KW_THROW,
            "trait" to PhpTokenType.KW_TRAIT,
            "try" to PhpTokenType.KW_TRY,
            "unset" to PhpTokenType.KW_UNSET,
            "use" to PhpTokenType.KW_USE,
            "var" to PhpTokenType.KW_VAR,
            "while" to PhpTokenType.KW_WHILE,
            "xor" to PhpTokenType.KW_XOR,
            "yield" to PhpTokenType.KW_YIELD
        )
    }
}

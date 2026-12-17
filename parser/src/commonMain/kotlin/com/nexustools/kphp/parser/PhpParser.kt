package com.nexustools.kphp.parser

import com.nexustools.kphp.parser.ast.*

/**
 * Pure-Kotlin recursive-descent and Pratt precedence parser for PHP 7.4–8.5.
 */
class PhpParser(
    private val source: String,
    private val filePath: String = "<unknown>",
    shortOpenTag: Boolean = true
) {
    private val lexer: PhpLexer = PhpLexer(source, filePath, shortOpenTag)
    private val lookahead: ArrayDeque<PhpToken> = ArrayDeque()

    fun parse(): PhpProgram {
        val statements = mutableListOf<PhpStatement>()
        var startSpan: PhpSourceSpan? = null
        var endSpan: PhpSourceSpan = PhpSourceSpan.UNKNOWN

        while (!check(PhpTokenType.EOF)) {
            val before = peek()
            if (startSpan == null) startSpan = before.span
            val stmt = parseTopLevelStatement()
            if (stmt != null) {
                statements.add(stmt)
                endSpan = stmt.span
            }
        }
        val programSpan = if (startSpan != null) startSpan.merge(endSpan) else PhpSourceSpan(filePath)
        return PhpProgram(statements = statements, filePath = filePath, span = programSpan)
    }

    private fun parseTopLevelStatement(): PhpStatement? {
        while (match(PhpTokenType.OPEN_TAG) || match(PhpTokenType.CLOSE_TAG) || match(PhpTokenType.SEMICOLON)) {
            // Skip scripting delimiters and empty statements
        }
        if (check(PhpTokenType.EOF)) return null

        if (check(PhpTokenType.KW_NAMESPACE) && peek(1).type != PhpTokenType.NS_SEPARATOR) {
            return parseNamespaceStatement()
        }
        return parseStatement()
    }

    private fun parseNamespaceStatement(): PhpStatement {
        val nsTok = expect(PhpTokenType.KW_NAMESPACE)
        val name: String? = if (!check(PhpTokenType.LBRACE)) {
            parseQualifiedNameString()
        } else {
            null
        }
        if (match(PhpTokenType.LBRACE)) {
            val stmts = mutableListOf<PhpStatement>()
            while (!check(PhpTokenType.RBRACE) && !check(PhpTokenType.EOF)) {
                val stmt = parseTopLevelStatementInBlock()
                if (stmt != null) stmts.add(stmt)
            }
            val rbrace = expect(PhpTokenType.RBRACE)
            return PhpNamespaceStmt(
                name = name,
                statements = stmts,
                isBraced = true,
                span = nsTok.span.merge(rbrace.span)
            )
        }
        expectStatementEnd()
        val stmts = mutableListOf<PhpStatement>()
        var lastSpan = nsTok.span
        while (!check(PhpTokenType.EOF)) {
            while (match(PhpTokenType.OPEN_TAG) || match(PhpTokenType.CLOSE_TAG) || match(PhpTokenType.SEMICOLON)) {
                // Skip tags and empty statements
            }
            if (check(PhpTokenType.EOF)) break
            if (check(PhpTokenType.KW_NAMESPACE) && peek(1).type != PhpTokenType.NS_SEPARATOR) {
                break
            }
            val stmt = parseStatement()
            if (stmt != null) {
                stmts.add(stmt)
                lastSpan = stmt.span
            }
        }
        return PhpNamespaceStmt(
            name = name,
            statements = stmts,
            isBraced = false,
            span = nsTok.span.merge(lastSpan)
        )
    }

    private fun parseTopLevelStatementInBlock(): PhpStatement? {
        while (match(PhpTokenType.OPEN_TAG) || match(PhpTokenType.CLOSE_TAG) || match(PhpTokenType.SEMICOLON)) {
            // Skip tags and empty statements
        }
        if (check(PhpTokenType.RBRACE) || check(PhpTokenType.EOF)) return null
        return parseStatement()
    }

    private fun parseStatement(): PhpStatement? {
        while (match(PhpTokenType.OPEN_TAG) || match(PhpTokenType.CLOSE_TAG) || match(PhpTokenType.SEMICOLON)) {
            // Skip tags and empty statements
        }
        if (check(PhpTokenType.EOF)) return null

        val tok = peek()
        return when (tok.type) {
            PhpTokenType.INLINE_HTML -> {
                advance()
                PhpInlineHtmlStmt(tok.value, tok.span)
            }
            PhpTokenType.OPEN_TAG_ECHO -> parseEchoTagStatement()
            PhpTokenType.LBRACE -> parseBlockStatement()
            PhpTokenType.HASH_LBRACKET -> parseAttributedStatement()
            PhpTokenType.KW_USE -> parseUseStatement()
            PhpTokenType.KW_FUNCTION -> parseFunctionOrClosureStatement(emptyList())
            PhpTokenType.KW_ABSTRACT, PhpTokenType.KW_FINAL, PhpTokenType.KW_READONLY, PhpTokenType.KW_CLASS ->
                parseClassDeclaration(emptyList())
            PhpTokenType.KW_INTERFACE -> parseInterfaceDeclaration(emptyList())
            PhpTokenType.KW_TRAIT -> parseTraitDeclaration(emptyList())
            PhpTokenType.KW_ENUM -> parseEnumOrExpressionStatement(emptyList())
            PhpTokenType.KW_CONST -> parseConstStatement()
            PhpTokenType.KW_ECHO -> parseEchoStatement()
            PhpTokenType.KW_GLOBAL -> parseGlobalStatement()
            PhpTokenType.KW_STATIC -> parseStaticStatement()
            PhpTokenType.KW_UNSET -> parseUnsetStatement()
            PhpTokenType.KW_IF -> parseIfStatement()
            PhpTokenType.KW_WHILE -> parseWhileStatement()
            PhpTokenType.KW_DO -> parseDoWhileStatement()
            PhpTokenType.KW_FOR -> parseForStatement()
            PhpTokenType.KW_FOREACH -> parseForeachStatement()
            PhpTokenType.KW_SWITCH -> parseSwitchStatement()
            PhpTokenType.KW_BREAK -> parseBreakStatement()
            PhpTokenType.KW_CONTINUE -> parseContinueStatement()
            PhpTokenType.KW_RETURN -> parseReturnStatement()
            PhpTokenType.KW_TRY -> parseTryStatement()
            PhpTokenType.KW_THROW -> parseThrowStatement()
            PhpTokenType.KW_DECLARE -> parseDeclareStatement()
            PhpTokenType.KW_GOTO -> parseGotoStatement()
            PhpTokenType.KW_HALT_COMPILER -> parseHaltCompilerStatement()
            PhpTokenType.IDENT -> {
                if (peek(1).type == PhpTokenType.COLON) {
                    val labelTok = advance()
                    val colon = advance()
                    PhpLabelStmt(labelTok.value, labelTok.span.merge(colon.span))
                } else {
                    parseExpressionStatement()
                }
            }
            else -> parseExpressionStatement()
        }
    }

    private fun parseAttributedStatement(): PhpStatement {
        val attrs = parseAttributes()
        return when (peek().type) {
            PhpTokenType.KW_FUNCTION -> parseFunctionOrClosureStatement(attrs)
            PhpTokenType.KW_FN -> parseClosureOrArrowStatement(attrs)
            PhpTokenType.KW_STATIC -> {
                val next = peek(1).type
                if (next == PhpTokenType.KW_FUNCTION || next == PhpTokenType.KW_FN) {
                    parseClosureOrArrowStatement(attrs)
                } else {
                    throw PhpParseException("Unexpected 'static' after attribute", peek().span)
                }
            }
            PhpTokenType.KW_ABSTRACT, PhpTokenType.KW_FINAL, PhpTokenType.KW_READONLY, PhpTokenType.KW_CLASS ->
                parseClassDeclaration(attrs)
            PhpTokenType.KW_INTERFACE -> parseInterfaceDeclaration(attrs)
            PhpTokenType.KW_TRAIT -> parseTraitDeclaration(attrs)
            PhpTokenType.KW_ENUM -> parseEnumOrExpressionStatement(attrs)
            else -> throw PhpParseException("Expected declaration after attributes", peek().span)
        }
    }

    private fun parseClosureOrArrowStatement(attrs: List<PhpAttributeNode>): PhpStatement {
        val expr = parseExpressionWithAttributes(attrs)
        val endSpan = expectStatementEnd()
        return PhpExpressionStmt(expr, expr.span.merge(endSpan))
    }

    private fun parseEchoTagStatement(): PhpStatement {
        val openTok = expect(PhpTokenType.OPEN_TAG_ECHO)
        val exprs = mutableListOf<PhpExpression>()
        exprs.add(parseExpression())
        while (match(PhpTokenType.COMMA)) {
            exprs.add(parseExpression())
        }
        val endSpan = expectStatementEnd()
        return PhpEchoStmt(exprs, openTok.span.merge(endSpan))
    }

    private fun parseBlockStatement(): PhpBlockStmt {
        val lbrace = expect(PhpTokenType.LBRACE)
        val stmts = parseStatementsUntil(TERM_RBRACE)
        val rbrace = expect(PhpTokenType.RBRACE)
        return PhpBlockStmt(stmts, lbrace.span.merge(rbrace.span))
    }

    private fun parseUseStatement(): PhpUseStmt {
        val useTok = expect(PhpTokenType.KW_USE)
        val kind = when {
            match(PhpTokenType.KW_FUNCTION) -> "function"
            match(PhpTokenType.KW_CONST) -> "const"
            else -> "class"
        }
        // Optional leading backslash
        match(PhpTokenType.NS_SEPARATOR)
        val firstName = parseQualifiedNameString()
        if (match(PhpTokenType.NS_SEPARATOR)) {
            expect(PhpTokenType.LBRACE)
            val aliases = mutableListOf<PhpUseAliasNode>()
            while (!check(PhpTokenType.RBRACE) && !check(PhpTokenType.EOF)) {
                val itemStart = peek().span
                val itemKind = when {
                    match(PhpTokenType.KW_FUNCTION) -> "function"
                    match(PhpTokenType.KW_CONST) -> "const"
                    else -> kind
                }
                val itemName = parseQualifiedNameString()
                val alias = if (match(PhpTokenType.KW_AS)) parseIdentOrSemiReserved().value else null
                aliases.add(PhpUseAliasNode(itemName, alias, itemKind, itemStart.merge(lastConsumedSpan(itemStart))))
                if (!match(PhpTokenType.COMMA)) break
            }
            val rbrace = expect(PhpTokenType.RBRACE)
            val endSpan = expectStatementEnd()
            return PhpUseStmt(kind = kind, prefix = firstName, aliases = aliases, span = useTok.span.merge(rbrace.span).merge(endSpan))
        }

        val aliases = mutableListOf<PhpUseAliasNode>()
        val firstAlias = if (match(PhpTokenType.KW_AS)) parseIdentOrSemiReserved().value else null
        aliases.add(PhpUseAliasNode(firstName, firstAlias, kind, useTok.span))
        while (match(PhpTokenType.COMMA)) {
            val itemStart = peek().span
            match(PhpTokenType.NS_SEPARATOR)
            val itemName = parseQualifiedNameString()
            val alias = if (match(PhpTokenType.KW_AS)) parseIdentOrSemiReserved().value else null
            aliases.add(PhpUseAliasNode(itemName, alias, kind, itemStart.merge(lastConsumedSpan(itemStart))))
        }
        val endSpan = expectStatementEnd()
        return PhpUseStmt(kind = kind, prefix = null, aliases = aliases, span = useTok.span.merge(endSpan))
    }

    private fun parseFunctionOrClosureStatement(attrs: List<PhpAttributeNode>): PhpStatement {
        val next = peek(1).type
        if (next == PhpTokenType.LPAREN || (next == PhpTokenType.AMP && peek(2).type == PhpTokenType.LPAREN)) {
            val expr = parseExpressionWithAttributes(attrs)
            val endSpan = expectStatementEnd()
            return PhpExpressionStmt(expr, expr.span.merge(endSpan))
        }
        val fnTok = expect(PhpTokenType.KW_FUNCTION)
        val byRef = match(PhpTokenType.AMP)
        val nameTok = parseIdentOrSemiReserved()
        expect(PhpTokenType.LPAREN)
        val params = parseParameterList(allowPromotion = false)
        expect(PhpTokenType.RPAREN)
        val returnType = if (match(PhpTokenType.COLON)) parseType() else null
        expect(PhpTokenType.LBRACE)
        val body = parseStatementsUntil(TERM_RBRACE)
        val rbrace = expect(PhpTokenType.RBRACE)
        val startSpan = attrs.firstOrNull()?.span ?: fnTok.span
        return PhpFunctionDecl(
            name = nameTok.value,
            params = params,
            returnType = returnType,
            byRef = byRef,
            body = body,
            attributes = attrs,
            span = startSpan.merge(rbrace.span)
        )
    }

    private fun parseClassDeclaration(attrs: List<PhpAttributeNode>): PhpClassDecl {
        val startSpan = attrs.firstOrNull()?.span ?: peek().span
        val modifiers = mutableSetOf<String>()
        while (check(PhpTokenType.KW_ABSTRACT) || check(PhpTokenType.KW_FINAL) || check(PhpTokenType.KW_READONLY)) {
            modifiers.add(advance().value.lowercase())
        }
        expect(PhpTokenType.KW_CLASS)
        val name = parseIdentOrSemiReserved().value
        val extendsName = if (match(PhpTokenType.KW_EXTENDS)) parsePossiblyQualifiedTypeName() else null
        val implementsNames = if (match(PhpTokenType.KW_IMPLEMENTS)) {
            parseCommaSeparatedTypeNames()
        } else {
            emptyList()
        }
        expect(PhpTokenType.LBRACE)
        val members = parseClassMembers()
        val rbrace = expect(PhpTokenType.RBRACE)
        return PhpClassDecl(
            name = name,
            modifiers = modifiers,
            extendsName = extendsName,
            implementsNames = implementsNames,
            members = members,
            attributes = attrs,
            span = startSpan.merge(rbrace.span)
        )
    }

    private fun parseInterfaceDeclaration(attrs: List<PhpAttributeNode>): PhpInterfaceDecl {
        val startSpan = attrs.firstOrNull()?.span ?: peek().span
        expect(PhpTokenType.KW_INTERFACE)
        val name = parseIdentOrSemiReserved().value
        val extendsNames = if (match(PhpTokenType.KW_EXTENDS)) {
            parseCommaSeparatedTypeNames()
        } else {
            emptyList()
        }
        expect(PhpTokenType.LBRACE)
        val members = parseClassMembers()
        val rbrace = expect(PhpTokenType.RBRACE)
        return PhpInterfaceDecl(
            name = name,
            extendsNames = extendsNames,
            members = members,
            attributes = attrs,
            span = startSpan.merge(rbrace.span)
        )
    }

    private fun parseTraitDeclaration(attrs: List<PhpAttributeNode>): PhpTraitDecl {
        val startSpan = attrs.firstOrNull()?.span ?: peek().span
        expect(PhpTokenType.KW_TRAIT)
        val name = parseIdentOrSemiReserved().value
        expect(PhpTokenType.LBRACE)
        val members = parseClassMembers()
        val rbrace = expect(PhpTokenType.RBRACE)
        return PhpTraitDecl(
            name = name,
            members = members,
            attributes = attrs,
            span = startSpan.merge(rbrace.span)
        )
    }

    private fun parseEnumOrExpressionStatement(attrs: List<PhpAttributeNode>): PhpStatement {
        if (attrs.isEmpty() && !peek(1).type.isSemiReservedKeyword()) {
            return parseExpressionStatement()
        }
        val startSpan = attrs.firstOrNull()?.span ?: peek().span
        expect(PhpTokenType.KW_ENUM)
        val name = parseIdentOrSemiReserved().value
        val backingType = if (match(PhpTokenType.COLON)) parseType() else null
        val implementsNames = if (match(PhpTokenType.KW_IMPLEMENTS)) {
            parseCommaSeparatedTypeNames()
        } else {
            emptyList()
        }
        expect(PhpTokenType.LBRACE)
        val members = parseClassMembers()
        val rbrace = expect(PhpTokenType.RBRACE)
        return PhpEnumDecl(
            name = name,
            backingType = backingType,
            implementsNames = implementsNames,
            members = members,
            attributes = attrs,
            span = startSpan.merge(rbrace.span)
        )
    }

    private fun parseClassMembers(): List<PhpStatement> {
        val members = mutableListOf<PhpStatement>()
        while (!check(PhpTokenType.RBRACE) && !check(PhpTokenType.EOF)) {
            while (match(PhpTokenType.SEMICOLON)) {
                // Allow stray semicolons inside class body
            }
            if (check(PhpTokenType.RBRACE) || check(PhpTokenType.EOF)) break
            members.add(parseClassMember())
        }
        return members
    }

    private fun parseClassMember(): PhpStatement {
        val attrs = if (check(PhpTokenType.HASH_LBRACKET)) parseAttributes() else emptyList()
        val startSpan = attrs.firstOrNull()?.span ?: peek().span

        if (attrs.isEmpty() && check(PhpTokenType.KW_USE)) {
            return parseTraitUseStatement()
        }

        if (check(PhpTokenType.KW_CASE)) {
            val caseTok = advance()
            val caseName = parseIdentOrSemiReserved().value
            val caseVal = if (match(PhpTokenType.ASSIGN)) parseExpression() else null
            val endSpan = expectStatementEnd()
            return PhpEnumCaseDecl(
                name = caseName,
                value = caseVal,
                attributes = attrs,
                span = startSpan.merge(caseTok.span).merge(endSpan)
            )
        }

        var visibility = "public"
        var setVisibility: String? = null
        var isStatic = false
        var isAbstract = false
        var isFinal = false
        var isReadonly = false

        loop@ while (true) {
            when (peek().type) {
                PhpTokenType.KW_PUBLIC, PhpTokenType.KW_PROTECTED, PhpTokenType.KW_PRIVATE -> {
                    val visTok = advance()
                    val vis = visTok.value.lowercase()
                    if (check(PhpTokenType.LPAREN) && peek(1).type == PhpTokenType.IDENT &&
                        peek(1).value.equals("set", ignoreCase = true) && peek(2).type == PhpTokenType.RPAREN
                    ) {
                        advance() // (
                        advance() // set
                        advance() // )
                        setVisibility = vis
                    } else {
                        visibility = vis
                    }
                }
                PhpTokenType.KW_VAR -> {
                    advance()
                    visibility = "public"
                }
                PhpTokenType.KW_STATIC -> {
                    advance()
                    isStatic = true
                }
                PhpTokenType.KW_ABSTRACT -> {
                    advance()
                    isAbstract = true
                }
                PhpTokenType.KW_FINAL -> {
                    advance()
                    isFinal = true
                }
                PhpTokenType.KW_READONLY -> {
                    advance()
                    isReadonly = true
                }
                else -> break@loop
            }
        }

        if (check(PhpTokenType.KW_CONST)) {
            advance()
            val constType = if (!isConstEntryStart()) parseType() else null
            val entries = mutableListOf<PhpConstItemNode>()
            do {
                val cNameTok = parseIdentOrSemiReserved()
                expect(PhpTokenType.ASSIGN)
                val cVal = parseExpression()
                entries.add(PhpConstItemNode(cNameTok.value, cVal, cNameTok.span.merge(cVal.span)))
            } while (match(PhpTokenType.COMMA))
            val endSpan = expectStatementEnd()
            return PhpClassConstDecl(
                visibility = visibility,
                isFinal = isFinal,
                type = constType,
                entries = entries,
                attributes = attrs,
                span = startSpan.merge(endSpan)
            )
        }

        if (check(PhpTokenType.KW_FUNCTION)) {
            advance()
            val byRef = match(PhpTokenType.AMP)
            val mName = parseIdentOrSemiReserved().value
            expect(PhpTokenType.LPAREN)
            val params = parseParameterList(allowPromotion = (mName.equals("__construct", ignoreCase = true)))
            expect(PhpTokenType.RPAREN)
            val returnType = if (match(PhpTokenType.COLON)) parseType() else null
            val body: List<PhpStatement>?
            val endSpan: PhpSourceSpan
            if (match(PhpTokenType.LBRACE)) {
                body = parseStatementsUntil(TERM_RBRACE)
                endSpan = expect(PhpTokenType.RBRACE).span
            } else {
                body = null
                endSpan = expectStatementEnd()
            }
            return PhpMethodDecl(
                name = mName,
                visibility = visibility,
                isStatic = isStatic,
                isAbstract = isAbstract,
                isFinal = isFinal,
                params = params,
                returnType = returnType,
                byRef = byRef,
                body = body,
                attributes = attrs,
                span = startSpan.merge(endSpan)
            )
        }

        // Property declaration: optional type followed by $var [= default] (, $var [= default])* (; | { hooks })
        val propType = if (!check(PhpTokenType.VARIABLE)) parseType() else null
        val entries = mutableListOf<PhpPropertyItemNode>()
        do {
            val varTok = expect(PhpTokenType.VARIABLE)
            val defVal = if (match(PhpTokenType.ASSIGN)) parseExpression() else null
            entries.add(PhpPropertyItemNode(varTok.value, defVal, varTok.span.merge(defVal?.span ?: varTok.span)))
        } while (match(PhpTokenType.COMMA))

        val hooks: List<PhpPropertyHookNode>
        val endSpan: PhpSourceSpan
        if (check(PhpTokenType.LBRACE)) {
            val hookPair = parsePropertyHooks()
            hooks = hookPair.first
            endSpan = hookPair.second
        } else {
            hooks = emptyList()
            endSpan = expectStatementEnd()
        }

        return PhpPropertyDecl(
            visibility = visibility,
            setVisibility = setVisibility,
            isStatic = isStatic,
            isReadonly = isReadonly,
            isFinal = isFinal,
            isAbstract = isAbstract,
            type = propType,
            entries = entries,
            hooks = hooks,
            attributes = attrs,
            span = startSpan.merge(endSpan)
        )
    }

    private fun isConstEntryStart(): Boolean {
        return peek().type.isSemiReservedKeyword() && peek(1).type == PhpTokenType.ASSIGN
    }

    private fun parsePropertyHooks(): Pair<List<PhpPropertyHookNode>, PhpSourceSpan> {
        expect(PhpTokenType.LBRACE)
        val hooks = mutableListOf<PhpPropertyHookNode>()
        while (!check(PhpTokenType.RBRACE) && !check(PhpTokenType.EOF)) {
            val attrs = if (check(PhpTokenType.HASH_LBRACKET)) parseAttributes() else emptyList()
            val hookStart = attrs.firstOrNull()?.span ?: peek().span
            val isFinal = match(PhpTokenType.KW_FINAL)
            val byRef = match(PhpTokenType.AMP)
            val nameTok = parseIdentOrSemiReserved()
            val params = if (match(PhpTokenType.LPAREN)) {
                val p = parseParameterList(allowPromotion = false)
                expect(PhpTokenType.RPAREN)
                p
            } else {
                emptyList()
            }
            var body: List<PhpStatement>? = null
            var exprBody: PhpExpression? = null
            val hookEnd: PhpSourceSpan
            when {
                match(PhpTokenType.DOUBLE_ARROW) -> {
                    exprBody = parseExpression()
                    hookEnd = expectStatementEnd()
                }
                match(PhpTokenType.LBRACE) -> {
                    body = parseStatementsUntil(TERM_RBRACE)
                    hookEnd = expect(PhpTokenType.RBRACE).span
                }
                else -> {
                    hookEnd = expectStatementEnd()
                }
            }
            hooks.add(
                PhpPropertyHookNode(
                    name = nameTok.value.lowercase(),
                    byRef = byRef,
                    isFinal = isFinal,
                    params = params,
                    body = body,
                    expressionBody = exprBody,
                    attributes = attrs,
                    span = hookStart.merge(hookEnd)
                )
            )
        }
        val rbrace = expect(PhpTokenType.RBRACE)
        return hooks to rbrace.span
    }

    private fun parseTraitUseStatement(): PhpTraitUseStmt {
        val useTok = expect(PhpTokenType.KW_USE)
        val traits = parseCommaSeparatedTypeNames()
        val adaptations = mutableListOf<PhpTraitAdaptationNode>()
        val endSpan: PhpSourceSpan
        if (match(PhpTokenType.LBRACE)) {
            while (!check(PhpTokenType.RBRACE) && !check(PhpTokenType.EOF)) {
                val adaptStart = peek().span
                val first = parsePossiblyQualifiedTypeName()
                val traitName: String?
                val methodName: String
                if (match(PhpTokenType.DOUBLE_COLON)) {
                    traitName = first
                    methodName = parseIdentOrSemiReserved().value
                } else {
                    traitName = null
                    methodName = first
                }
                if (match(PhpTokenType.KW_INSTEADOF)) {
                    val targets = parseCommaSeparatedTypeNames()
                    val end = expectStatementEnd()
                    adaptations.add(
                        PhpTraitAdaptationNode(
                            traitName = traitName,
                            methodName = methodName,
                            kind = "insteadof",
                            insteadOfTraits = targets,
                            span = adaptStart.merge(end)
                        )
                    )
                } else if (match(PhpTokenType.KW_AS)) {
                    var vis: String? = null
                    if (check(PhpTokenType.KW_PUBLIC) || check(PhpTokenType.KW_PROTECTED) || check(PhpTokenType.KW_PRIVATE)) {
                        vis = advance().value.lowercase()
                    }
                    val alias = if (!check(PhpTokenType.SEMICOLON)) parseIdentOrSemiReserved().value else null
                    val end = expectStatementEnd()
                    adaptations.add(
                        PhpTraitAdaptationNode(
                            traitName = traitName,
                            methodName = methodName,
                            kind = "as",
                            alias = alias,
                            newVisibility = vis,
                            span = adaptStart.merge(end)
                        )
                    )
                } else {
                    throw PhpParseException("Expected 'insteadof' or 'as' in trait adaptation", peek().span)
                }
            }
            endSpan = expect(PhpTokenType.RBRACE).span
        } else {
            endSpan = expectStatementEnd()
        }
        return PhpTraitUseStmt(traits, adaptations, useTok.span.merge(endSpan))
    }

    private fun parseConstStatement(): PhpConstStmt {
        val constTok = expect(PhpTokenType.KW_CONST)
        val entries = mutableListOf<PhpConstItemNode>()
        do {
            val nameTok = parseIdentOrSemiReserved()
            expect(PhpTokenType.ASSIGN)
            val value = parseExpression()
            entries.add(PhpConstItemNode(nameTok.value, value, nameTok.span.merge(value.span)))
        } while (match(PhpTokenType.COMMA))
        val endSpan = expectStatementEnd()
        return PhpConstStmt(entries, constTok.span.merge(endSpan))
    }

    private fun parseEchoStatement(): PhpEchoStmt {
        val echoTok = expect(PhpTokenType.KW_ECHO)
        val exprs = mutableListOf<PhpExpression>()
        do {
            exprs.add(parseExpression())
        } while (match(PhpTokenType.COMMA))
        val endSpan = expectStatementEnd()
        return PhpEchoStmt(exprs, echoTok.span.merge(endSpan))
    }

    private fun parseGlobalStatement(): PhpGlobalStmt {
        val globalTok = expect(PhpTokenType.KW_GLOBAL)
        val vars = mutableListOf<PhpExpression>()
        do {
            vars.add(parseVariableOnly())
        } while (match(PhpTokenType.COMMA))
        val endSpan = expectStatementEnd()
        return PhpGlobalStmt(vars, globalTok.span.merge(endSpan))
    }

    private fun parseStaticStatement(): PhpStatement {
        if (peek(1).type != PhpTokenType.VARIABLE) {
            return parseExpressionStatement()
        }
        val staticTok = expect(PhpTokenType.KW_STATIC)
        val entries = mutableListOf<PhpStaticVarItemNode>()
        do {
            val vTok = expect(PhpTokenType.VARIABLE)
            val init = if (match(PhpTokenType.ASSIGN)) parseExpression() else null
            entries.add(PhpStaticVarItemNode(vTok.value, init, vTok.span.merge(init?.span ?: vTok.span)))
        } while (match(PhpTokenType.COMMA))
        val endSpan = expectStatementEnd()
        return PhpStaticVarStmt(entries, staticTok.span.merge(endSpan))
    }

    private fun parseUnsetStatement(): PhpUnsetStmt {
        val unsetTok = expect(PhpTokenType.KW_UNSET)
        expect(PhpTokenType.LPAREN)
        val vars = mutableListOf<PhpExpression>()
        if (!check(PhpTokenType.RPAREN)) {
            do {
                if (check(PhpTokenType.RPAREN)) break
                vars.add(parseExpression())
            } while (match(PhpTokenType.COMMA))
        }
        expect(PhpTokenType.RPAREN)
        val endSpan = expectStatementEnd()
        return PhpUnsetStmt(vars, unsetTok.span.merge(endSpan))
    }

    private fun parseIfStatement(): PhpIfStmt {
        val ifTok = expect(PhpTokenType.KW_IF)
        expect(PhpTokenType.LPAREN)
        val cond = parseExpression()
        expect(PhpTokenType.RPAREN)

        if (match(PhpTokenType.COLON)) {
            val thenStmts = parseStatementsUntil(TERM_IF_BODY)
            val elseIfs = mutableListOf<PhpElseIfNode>()
            while (check(PhpTokenType.KW_ELSEIF)) {
                val eiTok = advance()
                expect(PhpTokenType.LPAREN)
                val eiCond = parseExpression()
                expect(PhpTokenType.RPAREN)
                expect(PhpTokenType.COLON)
                val eiBody = parseStatementsUntil(TERM_IF_BODY)
                elseIfs.add(PhpElseIfNode(eiCond, eiBody, eiTok.span.merge(eiBody.lastOrNull()?.span ?: eiCond.span)))
            }
            val elseStmts = if (match(PhpTokenType.KW_ELSE)) {
                expect(PhpTokenType.COLON)
                parseStatementsUntil(TERM_KW_ENDIF)
            } else {
                null
            }
            val endIfTok = expect(PhpTokenType.KW_ENDIF)
            val endSpan = expectStatementEnd()
            return PhpIfStmt(
                condition = cond,
                thenStatements = thenStmts,
                elseIfs = elseIfs,
                elseStatements = elseStmts,
                isAlternateSyntax = true,
                span = ifTok.span.merge(endIfTok.span).merge(endSpan)
            )
        }

        val thenStmts = parseSingleOrBracedBody()
        val elseIfs = mutableListOf<PhpElseIfNode>()
        while (check(PhpTokenType.KW_ELSEIF)) {
            val eiTok = advance()
            expect(PhpTokenType.LPAREN)
            val eiCond = parseExpression()
            expect(PhpTokenType.RPAREN)
            val eiBody = parseSingleOrBracedBody()
            elseIfs.add(PhpElseIfNode(eiCond, eiBody, eiTok.span.merge(eiBody.lastOrNull()?.span ?: eiCond.span)))
        }
        val elseStmts = if (match(PhpTokenType.KW_ELSE)) {
            parseSingleOrBracedBody()
        } else {
            null
        }
        val lastSpan = elseStmts?.lastOrNull()?.span
            ?: elseIfs.lastOrNull()?.span
            ?: thenStmts.lastOrNull()?.span
            ?: cond.span
        return PhpIfStmt(
            condition = cond,
            thenStatements = thenStmts,
            elseIfs = elseIfs,
            elseStatements = elseStmts,
            isAlternateSyntax = false,
            span = ifTok.span.merge(lastSpan)
        )
    }

    private fun parseWhileStatement(): PhpWhileStmt {
        val whileTok = expect(PhpTokenType.KW_WHILE)
        expect(PhpTokenType.LPAREN)
        val cond = parseExpression()
        expect(PhpTokenType.RPAREN)
        if (match(PhpTokenType.COLON)) {
            val body = parseStatementsUntil(TERM_KW_ENDWHILE)
            val endTok = expect(PhpTokenType.KW_ENDWHILE)
            val endSpan = expectStatementEnd()
            return PhpWhileStmt(cond, body, isAlternateSyntax = true, span = whileTok.span.merge(endTok.span).merge(endSpan))
        }
        val body = parseSingleOrBracedBody()
        return PhpWhileStmt(cond, body, isAlternateSyntax = false, span = whileTok.span.merge(body.lastOrNull()?.span ?: cond.span))
    }

    private fun parseDoWhileStatement(): PhpDoWhileStmt {
        val doTok = expect(PhpTokenType.KW_DO)
        val body = parseSingleOrBracedBody()
        expect(PhpTokenType.KW_WHILE)
        expect(PhpTokenType.LPAREN)
        val cond = parseExpression()
        expect(PhpTokenType.RPAREN)
        val endSpan = expectStatementEnd()
        return PhpDoWhileStmt(body, cond, doTok.span.merge(endSpan))
    }

    private fun parseForStatement(): PhpForStmt {
        val forTok = expect(PhpTokenType.KW_FOR)
        expect(PhpTokenType.LPAREN)
        val init = parseCommaExpressionList(PhpTokenType.SEMICOLON)
        expect(PhpTokenType.SEMICOLON)
        val cond = parseCommaExpressionList(PhpTokenType.SEMICOLON)
        expect(PhpTokenType.SEMICOLON)
        val update = parseCommaExpressionList(PhpTokenType.RPAREN)
        expect(PhpTokenType.RPAREN)
        if (match(PhpTokenType.COLON)) {
            val body = parseStatementsUntil(TERM_KW_ENDFOR)
            val endTok = expect(PhpTokenType.KW_ENDFOR)
            val endSpan = expectStatementEnd()
            return PhpForStmt(init, cond, update, body, isAlternateSyntax = true, span = forTok.span.merge(endTok.span).merge(endSpan))
        }
        val body = parseSingleOrBracedBody()
        return PhpForStmt(init, cond, update, body, isAlternateSyntax = false, span = forTok.span.merge(body.lastOrNull()?.span ?: forTok.span))
    }

    private fun parseForeachStatement(): PhpForeachStmt {
        val feTok = expect(PhpTokenType.KW_FOREACH)
        expect(PhpTokenType.LPAREN)
        val iterable = parseExpression()
        expect(PhpTokenType.KW_AS)
        var byRef = match(PhpTokenType.AMP)
        val first = parseExpression()
        val keyVar: PhpExpression?
        val valueVar: PhpExpression
        if (match(PhpTokenType.DOUBLE_ARROW)) {
            if (byRef) {
                throw PhpParseException("Foreach key cannot be taken by reference", first.span)
            }
            keyVar = first
            byRef = match(PhpTokenType.AMP)
            valueVar = normalizeAssignableTarget(parseExpression())
        } else {
            keyVar = null
            valueVar = normalizeAssignableTarget(first)
        }
        expect(PhpTokenType.RPAREN)
        if (match(PhpTokenType.COLON)) {
            val body = parseStatementsUntil(TERM_KW_ENDFOREACH)
            val endTok = expect(PhpTokenType.KW_ENDFOREACH)
            val endSpan = expectStatementEnd()
            return PhpForeachStmt(
                iterable = iterable,
                keyVar = keyVar,
                valueVar = valueVar,
                byRef = byRef,
                body = body,
                isAlternateSyntax = true,
                span = feTok.span.merge(endTok.span).merge(endSpan)
            )
        }
        val body = parseSingleOrBracedBody()
        return PhpForeachStmt(
            iterable = iterable,
            keyVar = keyVar,
            valueVar = valueVar,
            byRef = byRef,
            body = body,
            isAlternateSyntax = false,
            span = feTok.span.merge(body.lastOrNull()?.span ?: valueVar.span)
        )
    }

    private fun parseSwitchStatement(): PhpSwitchStmt {
        val swTok = expect(PhpTokenType.KW_SWITCH)
        expect(PhpTokenType.LPAREN)
        val subject = parseExpression()
        expect(PhpTokenType.RPAREN)

        val isAlternate = match(PhpTokenType.COLON)
        if (!isAlternate) expect(PhpTokenType.LBRACE)
        val endToken = if (isAlternate) PhpTokenType.KW_ENDSWITCH else PhpTokenType.RBRACE

        // PHP permits an optional semicolon right after switch(...) { ; case ...
        match(PhpTokenType.SEMICOLON)

        val cases = mutableListOf<PhpSwitchCaseNode>()
        while (!check(endToken) && !check(PhpTokenType.EOF)) {
            while (match(PhpTokenType.OPEN_TAG) || match(PhpTokenType.CLOSE_TAG)) {
                // Skip tags between switch cases
            }
            if (check(endToken) || check(PhpTokenType.EOF)) break
            val caseTok = peek()
            val condition: PhpExpression? = when {
                match(PhpTokenType.KW_CASE) -> parseExpression()
                match(PhpTokenType.KW_DEFAULT) -> null
                else -> throw PhpParseException("Expected 'case' or 'default' in switch", peek().span)
            }
            if (!match(PhpTokenType.COLON)) {
                expect(PhpTokenType.SEMICOLON)
            }
            val caseMask = TERM_KW_CASE or TERM_KW_DEFAULT or (if (isAlternate) TERM_KW_ENDSWITCH else TERM_RBRACE)
            val caseStmts = parseStatementsUntil(caseMask)
            cases.add(
                PhpSwitchCaseNode(
                    condition = condition,
                    statements = caseStmts,
                    span = caseTok.span.merge(caseStmts.lastOrNull()?.span ?: condition?.span ?: caseTok.span)
                )
            )
        }

        val endTok = expect(endToken)
        val finalSpan = if (isAlternate) {
            expectStatementEnd()
        } else {
            endTok.span
        }
        return PhpSwitchStmt(subject, cases, isAlternate, swTok.span.merge(finalSpan))
    }

    private fun parseBreakStatement(): PhpBreakStmt {
        val tok = expect(PhpTokenType.KW_BREAK)
        val level = if (!isStatementEnd()) parseExpression() else null
        val endSpan = expectStatementEnd()
        return PhpBreakStmt(level, tok.span.merge(endSpan))
    }

    private fun parseContinueStatement(): PhpContinueStmt {
        val tok = expect(PhpTokenType.KW_CONTINUE)
        val level = if (!isStatementEnd()) parseExpression() else null
        val endSpan = expectStatementEnd()
        return PhpContinueStmt(level, tok.span.merge(endSpan))
    }

    private fun parseReturnStatement(): PhpReturnStmt {
        val tok = expect(PhpTokenType.KW_RETURN)
        val expr = if (!isStatementEnd()) parseExpression() else null
        val endSpan = expectStatementEnd()
        return PhpReturnStmt(expr, tok.span.merge(endSpan))
    }

    private fun parseTryStatement(): PhpTryStmt {
        val tryTok = expect(PhpTokenType.KW_TRY)
        expect(PhpTokenType.LBRACE)
        val tryBody = parseStatementsUntil(TERM_TRY_BODY)
        val rbrace = expect(PhpTokenType.RBRACE)
        var lastSpan = rbrace.span

        val catches = mutableListOf<PhpCatchClauseNode>()
        while (check(PhpTokenType.KW_CATCH)) {
            val cTok = advance()
            expect(PhpTokenType.LPAREN)
            val types = mutableListOf<PhpTypeNode>()
            do {
                types.add(parseSingleNamedType())
            } while (match(PhpTokenType.PIPE))
            val varName = if (check(PhpTokenType.VARIABLE)) advance().value else null
            expect(PhpTokenType.RPAREN)
            expect(PhpTokenType.LBRACE)
            val cBody = parseStatementsUntil(TERM_RBRACE)
            val cEnd = expect(PhpTokenType.RBRACE)
            lastSpan = cEnd.span
            catches.add(PhpCatchClauseNode(types, varName, cBody, cTok.span.merge(cEnd.span)))
        }

        val finallyStmts = if (match(PhpTokenType.KW_FINALLY)) {
            expect(PhpTokenType.LBRACE)
            val fBody = parseStatementsUntil(TERM_RBRACE)
            lastSpan = expect(PhpTokenType.RBRACE).span
            fBody
        } else {
            null
        }

        if (catches.isEmpty() && finallyStmts == null) {
            throw PhpParseException("Cannot use try without catch or finally", tryTok.span)
        }
        return PhpTryStmt(tryBody, catches, finallyStmts, tryTok.span.merge(lastSpan))
    }

    private fun parseThrowStatement(): PhpThrowStmt {
        val tok = expect(PhpTokenType.KW_THROW)
        val expr = parseExpression()
        val endSpan = expectStatementEnd()
        return PhpThrowStmt(expr, tok.span.merge(endSpan))
    }

    private fun parseDeclareStatement(): PhpDeclareStmt {
        val declTok = expect(PhpTokenType.KW_DECLARE)
        expect(PhpTokenType.LPAREN)
        val directives = mutableListOf<PhpDeclareDirectiveNode>()
        do {
            val keyTok = parseIdentOrSemiReserved()
            expect(PhpTokenType.ASSIGN)
            val valExpr = parseExpression()
            directives.add(PhpDeclareDirectiveNode(keyTok.value, valExpr, keyTok.span.merge(valExpr.span)))
        } while (match(PhpTokenType.COMMA))
        expect(PhpTokenType.RPAREN)

        return when {
            match(PhpTokenType.COLON) -> {
                val body = parseStatementsUntil(TERM_KW_ENDDECLARE)
                val endTok = expect(PhpTokenType.KW_ENDDECLARE)
                val endSpan = expectStatementEnd()
                PhpDeclareStmt(directives, body, isAlternateSyntax = true, span = declTok.span.merge(endTok.span).merge(endSpan))
            }
            check(PhpTokenType.LBRACE) -> {
                expect(PhpTokenType.LBRACE)
                val body = parseStatementsUntil(TERM_RBRACE)
                val rbrace = expect(PhpTokenType.RBRACE)
                PhpDeclareStmt(directives, body, isAlternateSyntax = false, span = declTok.span.merge(rbrace.span))
            }
            isStatementEnd() -> {
                val endSpan = expectStatementEnd()
                PhpDeclareStmt(directives, body = null, isAlternateSyntax = false, span = declTok.span.merge(endSpan))
            }
            else -> {
                val stmt = parseStatement()
                val body = if (stmt != null) listOf(stmt) else emptyList()
                PhpDeclareStmt(directives, body, isAlternateSyntax = false, span = declTok.span.merge(stmt?.span ?: declTok.span))
            }
        }
    }

    private fun parseGotoStatement(): PhpGotoStmt {
        val gotoTok = expect(PhpTokenType.KW_GOTO)
        val labelTok = parseIdentOrSemiReserved()
        val endSpan = expectStatementEnd()
        return PhpGotoStmt(labelTok.value, gotoTok.span.merge(endSpan))
    }

    private fun parseHaltCompilerStatement(): PhpHaltCompilerStmt {
        val haltTok = expect(PhpTokenType.KW_HALT_COMPILER)
        expect(PhpTokenType.LPAREN)
        expect(PhpTokenType.RPAREN)
        val semi = expect(PhpTokenType.SEMICOLON)
        val remaining = if (semi.span.endOffset in 0..source.length) {
            source.substring(semi.span.endOffset)
        } else {
            ""
        }
        lookahead.clear()
        lexer.haltAt(source.length)
        return PhpHaltCompilerStmt(remaining, haltTok.span.merge(semi.span))
    }

    private fun parseExpressionStatement(): PhpExpressionStmt {
        val expr = parseExpression()
        val endSpan = expectStatementEnd()
        return PhpExpressionStmt(expr, expr.span.merge(endSpan))
    }

    private fun parseSingleOrBracedBody(): List<PhpStatement> {
        if (match(PhpTokenType.LBRACE)) {
            val stmts = parseStatementsUntil(TERM_RBRACE)
            expect(PhpTokenType.RBRACE)
            return stmts
        }
        if (match(PhpTokenType.SEMICOLON)) {
            return emptyList()
        }
        val stmt = parseStatement() ?: return emptyList()
        return listOf(stmt)
    }

    private fun parseStatementsUntil(terminatorMask: Long): List<PhpStatement> {
        val stmts = mutableListOf<PhpStatement>()
        while (true) {
            while (match(PhpTokenType.OPEN_TAG) || match(PhpTokenType.CLOSE_TAG) || match(PhpTokenType.SEMICOLON)) {
                // Skip tags/empty statements
            }
            val curType = peek().type
            if (curType == PhpTokenType.EOF || (terminatorBit(curType) and terminatorMask) != 0L) break
            val stmt = parseStatement()
            if (stmt != null) stmts.add(stmt)
        }
        return stmts
    }

    // ==================== Attributes, Parameters, & Types ====================

    private fun parseAttributes(): List<PhpAttributeNode> {
        val attrs = mutableListOf<PhpAttributeNode>()
        while (match(PhpTokenType.HASH_LBRACKET)) {
            while (!check(PhpTokenType.RBRACKET) && !check(PhpTokenType.EOF)) {
                val startSpan = peek().span
                val isFq = match(PhpTokenType.NS_SEPARATOR)
                val name = parseQualifiedNameString()
                val args = if (match(PhpTokenType.LPAREN)) {
                    val list = parseArgumentList()
                    expect(PhpTokenType.RPAREN)
                    list
                } else {
                    emptyList()
                }
                attrs.add(PhpAttributeNode(name, isFq, args, startSpan.merge(lastConsumedSpan(startSpan))))
                if (!match(PhpTokenType.COMMA)) break
            }
            expect(PhpTokenType.RBRACKET)
        }
        return attrs
    }

    private fun parseParameterList(allowPromotion: Boolean): List<PhpParamNode> {
        val params = mutableListOf<PhpParamNode>()
        while (!check(PhpTokenType.RPAREN) && !check(PhpTokenType.EOF)) {
            val attrs = if (check(PhpTokenType.HASH_LBRACKET)) parseAttributes() else emptyList()
            val startSpan = attrs.firstOrNull()?.span ?: peek().span

            var visibility: String? = null
            var setVisibility: String? = null
            var isReadonly = false
            var isFinal = false

            if (allowPromotion) {
                loop@ while (true) {
                    when (peek().type) {
                        PhpTokenType.KW_PUBLIC, PhpTokenType.KW_PROTECTED, PhpTokenType.KW_PRIVATE -> {
                            val vis = advance().value.lowercase()
                            if (check(PhpTokenType.LPAREN) && peek(1).type == PhpTokenType.IDENT &&
                                peek(1).value.equals("set", ignoreCase = true) && peek(2).type == PhpTokenType.RPAREN
                            ) {
                                advance()
                                advance()
                                advance()
                                setVisibility = vis
                            } else {
                                visibility = vis
                            }
                        }
                        PhpTokenType.KW_READONLY -> {
                            advance()
                            isReadonly = true
                        }
                        PhpTokenType.KW_FINAL -> {
                            advance()
                            isFinal = true
                        }
                        else -> break@loop
                    }
                }
            }

            val paramType = if (!check(PhpTokenType.AMP) && !check(PhpTokenType.ELLIPSIS) && !check(PhpTokenType.VARIABLE)) {
                parseType()
            } else {
                null
            }
            val byRef = match(PhpTokenType.AMP)
            val variadic = match(PhpTokenType.ELLIPSIS)
            val varTok = expect(PhpTokenType.VARIABLE)
            val defaultVal = if (match(PhpTokenType.ASSIGN)) parseExpression() else null
            val hooks = if (allowPromotion && check(PhpTokenType.LBRACE)) {
                parsePropertyHooks().first
            } else {
                emptyList()
            }

            params.add(
                PhpParamNode(
                    name = varTok.value,
                    type = paramType,
                    defaultValue = defaultVal,
                    byRef = byRef,
                    variadic = variadic,
                    visibility = visibility,
                    setVisibility = setVisibility,
                    isReadonly = isReadonly,
                    isFinal = isFinal,
                    attributes = attrs,
                    hooks = hooks,
                    span = startSpan.merge(lastConsumedSpan(varTok.span))
                )
            )
            if (!match(PhpTokenType.COMMA)) break
        }
        return params
    }

    private fun parseType(): PhpTypeNode {
        if (match(PhpTokenType.QUESTION)) {
            val qSpan = lastConsumedSpan(PhpSourceSpan.UNKNOWN)
            val inner = parseSingleNamedType()
            return PhpNullableTypeNode(inner, qSpan.merge(inner.span))
        }

        val unionParts = mutableListOf<PhpTypeNode>()
        unionParts.add(parseIntersectionOrDNFAtom())
        while (match(PhpTokenType.PIPE)) {
            unionParts.add(parseIntersectionOrDNFAtom())
        }
        if (unionParts.size == 1) return unionParts[0]
        return PhpUnionTypeNode(unionParts, unionParts.first().span.merge(unionParts.last().span))
    }

    private fun parseIntersectionOrDNFAtom(): PhpTypeNode {
        if (match(PhpTokenType.LPAREN)) {
            val startSpan = lastConsumedSpan(PhpSourceSpan.UNKNOWN)
            val parts = mutableListOf<PhpTypeNode>()
            parts.add(parseSingleNamedType())
            while (match(PhpTokenType.AMP)) {
                parts.add(parseSingleNamedType())
            }
            val rparen = expect(PhpTokenType.RPAREN)
            return if (parts.size == 1) {
                parts[0]
            } else {
                PhpIntersectionTypeNode(parts, startSpan.merge(rparen.span))
            }
        }

        val first = parseSingleNamedType()
        if (check(PhpTokenType.AMP) && canStartTypeAfterAmp(peek(1))) {
            val parts = mutableListOf(first)
            while (check(PhpTokenType.AMP) && canStartTypeAfterAmp(peek(1))) {
                advance() // &
                parts.add(parseSingleNamedType())
            }
            return PhpIntersectionTypeNode(parts, first.span.merge(parts.last().span))
        }
        return first
    }

    private fun canStartTypeAfterAmp(tok: PhpToken): Boolean = when (tok.type) {
        PhpTokenType.IDENT,
        PhpTokenType.NS_SEPARATOR,
        PhpTokenType.KW_ARRAY,
        PhpTokenType.KW_CALLABLE,
        PhpTokenType.KW_STATIC,
        PhpTokenType.KW_NAMESPACE -> true
        else -> false
    }

    private fun parseSingleNamedType(): PhpNamedTypeNode {
        val startSpan = peek().span
        var isFq = false
        var isRel = false
        if (match(PhpTokenType.NS_SEPARATOR)) {
            isFq = true
        } else if (check(PhpTokenType.KW_NAMESPACE) && peek(1).type == PhpTokenType.NS_SEPARATOR) {
            advance()
            advance()
            isRel = true
        }

        val name = when (peek().type) {
            PhpTokenType.KW_ARRAY, PhpTokenType.KW_CALLABLE, PhpTokenType.KW_STATIC -> advance().value.lowercase()
            else -> parseQualifiedNameString()
        }
        return PhpNamedTypeNode(
            name = name,
            isFullyQualified = isFq,
            isRelativeNamespace = isRel,
            span = startSpan.merge(lastConsumedSpan(startSpan))
        )
    }

    // ==================== Expressions (Pratt Parser) ====================

    fun parseExpression(minBp: Int = 0): PhpExpression {
        var left = parsePrefix()

        while (true) {
            left = parsePostfix(left)
            val op = peek()
            val bp = infixBindingPower(op.type)
            if (bp < 0) break
            val leftBp = bp ushr 16
            if (leftBp < minBp) break
            val rightBp = bp and 0xFFFF

            left = when (op.type) {
                PhpTokenType.QUESTION -> parseTernaryInfix(left, rightBp)
                PhpTokenType.KW_INSTANCEOF -> {
                    advance()
                    val classRef = parseInstanceofTarget()
                    PhpInstanceofExpr(left, classRef, left.span.merge(classRef.span))
                }
                PhpTokenType.PIPE_OP -> {
                    advance()
                    val right = parseExpression(rightBp)
                    PhpPipeExpr(left, right, left.span.merge(right.span))
                }
                PhpTokenType.ASSIGN -> {
                    advance()
                    val target = normalizeAssignableTarget(left)
                    if (match(PhpTokenType.AMP)) {
                        val right = parseExpression(rightBp)
                        PhpAssignRefExpr(target, right, target.span.merge(right.span))
                    } else {
                        val right = parseExpression(rightBp)
                        PhpAssignExpr(target, right, target.span.merge(right.span))
                    }
                }
                PhpTokenType.PLUS_ASSIGN, PhpTokenType.MINUS_ASSIGN, PhpTokenType.STAR_ASSIGN,
                PhpTokenType.SLASH_ASSIGN, PhpTokenType.PERCENT_ASSIGN, PhpTokenType.POW_ASSIGN,
                PhpTokenType.DOT_ASSIGN, PhpTokenType.AMP_ASSIGN, PhpTokenType.PIPE_ASSIGN,
                PhpTokenType.CARET_ASSIGN, PhpTokenType.SHIFT_LEFT_ASSIGN, PhpTokenType.SHIFT_RIGHT_ASSIGN,
                PhpTokenType.COALESCE_ASSIGN -> {
                    val opTok = advance()
                    val right = parseExpression(rightBp)
                    PhpCompoundAssignExpr(left, opTok.lexeme, right, left.span.merge(right.span))
                }
                else -> {
                    val opTok = advance()
                    val opName = if (opTok.type == PhpTokenType.KW_AND || opTok.type == PhpTokenType.KW_OR || opTok.type == PhpTokenType.KW_XOR) {
                        opTok.value.lowercase()
                    } else {
                        opTok.lexeme
                    }
                    val right = parseExpression(rightBp)
                    PhpBinaryExpr(left, opName, right, left.span.merge(right.span))
                }
            }
        }
        return left
    }

    private fun parseTernaryInfix(condition: PhpExpression, rightBp: Int): PhpExpression {
        advance() // ?
        val thenExpr = if (check(PhpTokenType.COLON)) null else parseExpression(0)
        expect(PhpTokenType.COLON)
        val elseExpr = parseExpression(rightBp)
        return PhpTernaryExpr(condition, thenExpr, elseExpr, condition.span.merge(elseExpr.span))
    }

    private fun parseInstanceofTarget(): PhpExpression {
        val expr = parsePrefixAtomForStaticOrNew()
        return parsePostfix(expr, allowCalls = false)
    }

    private fun parsePrefix(): PhpExpression {
        val tok = peek()
        return when (tok.type) {
            PhpTokenType.HASH_LBRACKET -> {
                val attrs = parseAttributes()
                parseExpressionWithAttributes(attrs)
            }
            PhpTokenType.INT_LITERAL -> {
                advance()
                PhpIntLit(tok.value.toLongOrNull() ?: 0L, tok.lexeme, tok.span)
            }
            PhpTokenType.FLOAT_LITERAL -> {
                advance()
                PhpFloatLit(tok.value.toDoubleOrNull() ?: 0.0, tok.lexeme, tok.span)
            }
            PhpTokenType.STRING_LITERAL -> {
                advance()
                PhpStringLit(tok.value, tok.isBinaryString, tok.span)
            }
            PhpTokenType.DOUBLE_QUOTE -> parseEncapsedString(PhpTokenType.DOUBLE_QUOTE, "double_quote")
            PhpTokenType.START_HEREDOC -> parseEncapsedString(PhpTokenType.END_HEREDOC, "heredoc")
            PhpTokenType.BACKTICK -> parseEncapsedString(PhpTokenType.END_BACKTICK, "backtick")
            PhpTokenType.MAGIC_FILE, PhpTokenType.MAGIC_DIR, PhpTokenType.MAGIC_LINE,
            PhpTokenType.MAGIC_FUNCTION, PhpTokenType.MAGIC_CLASS, PhpTokenType.MAGIC_TRAIT,
            PhpTokenType.MAGIC_METHOD, PhpTokenType.MAGIC_NAMESPACE, PhpTokenType.MAGIC_PROPERTY -> {
                advance()
                PhpMagicConstExpr(tok.value.uppercase(), tok.span)
            }
            PhpTokenType.VARIABLE -> {
                advance()
                PhpVariableExpr(tok.value, tok.span)
            }
            PhpTokenType.DOLLAR -> parseVariableVariable()
            PhpTokenType.NS_SEPARATOR, PhpTokenType.IDENT, PhpTokenType.KW_STATIC,
            PhpTokenType.KW_NAMESPACE, PhpTokenType.KW_ENUM -> {
                parseNameOrBooleanOrNull()
            }
            PhpTokenType.LBRACKET -> parseShortArray()
            PhpTokenType.KW_ARRAY -> parseLongArray()
            PhpTokenType.KW_LIST -> parseListExpr()
            PhpTokenType.LPAREN -> parseParenOrCast()
            PhpTokenType.KW_NEW -> parseNewExpression()
            PhpTokenType.KW_CLONE -> {
                advance()
                val expr = parseExpression(205)
                PhpCloneExpr(expr, tok.span.merge(expr.span))
            }
            PhpTokenType.KW_FUNCTION -> parseClosureExpr(isStatic = false, attrs = emptyList())
            PhpTokenType.KW_FN -> parseArrowFunctionExpr(isStatic = false, attrs = emptyList())
            PhpTokenType.KW_MATCH -> parseMatchExpr()
            PhpTokenType.KW_ISSET -> parseIssetExpr()
            PhpTokenType.KW_EMPTY -> parseEmptyExpr()
            PhpTokenType.KW_EVAL -> parseEvalExpr()
            PhpTokenType.KW_EXIT -> parseExitExpr()
            PhpTokenType.KW_PRINT -> {
                advance()
                val expr = parseExpression(45)
                PhpPrintExpr(expr, tok.span.merge(expr.span))
            }
            PhpTokenType.KW_INCLUDE, PhpTokenType.KW_INCLUDE_ONCE,
            PhpTokenType.KW_REQUIRE, PhpTokenType.KW_REQUIRE_ONCE -> parseIncludeExpr()
            PhpTokenType.KW_THROW -> {
                advance()
                val expr = parseExpression(45)
                PhpThrowExpr(expr, tok.span.merge(expr.span))
            }
            PhpTokenType.KW_YIELD -> parseYieldExpr()
            PhpTokenType.AT -> {
                advance()
                val expr = parseExpression(200)
                PhpSilenceExpr(expr, tok.span.merge(expr.span))
            }
            PhpTokenType.BANG, PhpTokenType.TILDE, PhpTokenType.PLUS, PhpTokenType.MINUS,
            PhpTokenType.PLUS_PLUS, PhpTokenType.MINUS_MINUS -> {
                advance()
                val expr = parseExpression(200)
                PhpUnaryExpr(tok.lexeme, expr, isPrefix = true, span = tok.span.merge(expr.span))
            }
            else -> throw PhpParseException("Unexpected token '${tok.lexeme}' (${tok.type}) in expression", tok.span)
        }
    }

    private fun parseExpressionWithAttributes(attrs: List<PhpAttributeNode>): PhpExpression {
        val isStatic = match(PhpTokenType.KW_STATIC)
        return when (peek().type) {
            PhpTokenType.KW_FUNCTION -> parseClosureExpr(isStatic, attrs)
            PhpTokenType.KW_FN -> parseArrowFunctionExpr(isStatic, attrs)
            else -> throw PhpParseException("Expected closure or arrow function after attributes", peek().span)
        }
    }

    private fun parseVariableVariable(): PhpExpression {
        val dollarTok = expect(PhpTokenType.DOLLAR)
        val inner: PhpExpression = when {
            check(PhpTokenType.LBRACE) -> {
                advance()
                val e = parseExpression()
                expect(PhpTokenType.RBRACE)
                e
            }
            check(PhpTokenType.DOLLAR) -> parseVariableVariable()
            check(PhpTokenType.VARIABLE) -> {
                val v = advance()
                PhpVariableExpr(v.value, v.span)
            }
            else -> throw PhpParseException("Expected variable or '{expr}' after '$'", peek().span)
        }
        return PhpVariableVariableExpr(inner, dollarTok.span.merge(inner.span))
    }

    private fun parseNameOrBooleanOrNull(): PhpExpression {
        val startSpan = peek().span
        if (check(PhpTokenType.KW_STATIC)) {
            if (peek(1).type == PhpTokenType.KW_FUNCTION) {
                advance()
                return parseClosureExpr(isStatic = true, attrs = emptyList())
            }
            if (peek(1).type == PhpTokenType.KW_FN) {
                advance()
                return parseArrowFunctionExpr(isStatic = true, attrs = emptyList())
            }
            val tok = advance()
            return PhpNameExpr("static", span = tok.span)
        }

        var isFq = false
        var isRel = false
        if (match(PhpTokenType.NS_SEPARATOR)) {
            isFq = true
        } else if (check(PhpTokenType.KW_NAMESPACE) && peek(1).type == PhpTokenType.NS_SEPARATOR) {
            advance()
            advance()
            isRel = true
        }

        val name = parseQualifiedNameString()
        val span = startSpan.merge(lastConsumedSpan(startSpan))
        if (!isFq && !isRel && !name.contains('\\')) {
            when (name.lowercase()) {
                "true" -> if (!check(PhpTokenType.DOUBLE_COLON) && !check(PhpTokenType.LPAREN)) return PhpBoolLit(true, span)
                "false" -> if (!check(PhpTokenType.DOUBLE_COLON) && !check(PhpTokenType.LPAREN)) return PhpBoolLit(false, span)
                "null" -> if (!check(PhpTokenType.DOUBLE_COLON) && !check(PhpTokenType.LPAREN)) return PhpNullLit(span)
            }
        }
        return PhpNameExpr(name, isFullyQualified = isFq, isRelativeNamespace = isRel, span = span)
    }

    private fun parseEncapsedString(endType: PhpTokenType, kind: String): PhpExpression {
        val startTok = advance()
        val parts = mutableListOf<PhpExpression>()
        while (!check(endType) && !check(PhpTokenType.EOF)) {
            val cur = peek()
            when (cur.type) {
                PhpTokenType.ENCAPSED_AND_WHITESPACE -> {
                    advance()
                    parts.add(PhpStringLit(cur.value, span = cur.span))
                }
                PhpTokenType.VARIABLE -> {
                    val vTok = advance()
                    var expr: PhpExpression = PhpVariableExpr(vTok.value, vTok.span)
                    if (match(PhpTokenType.LBRACKET)) {
                        val neg = match(PhpTokenType.MINUS)
                        val idxTok = peek()
                        val idxExpr: PhpExpression = when (idxTok.type) {
                            PhpTokenType.INT_LITERAL -> {
                                advance()
                                val rawVal = idxTok.value.toLongOrNull() ?: 0L
                                if (neg) PhpIntLit(-rawVal, "-${idxTok.lexeme}", idxTok.span)
                                else PhpIntLit(rawVal, idxTok.lexeme, idxTok.span)
                            }
                            PhpTokenType.VARIABLE -> {
                                advance()
                                PhpVariableExpr(idxTok.value, idxTok.span)
                            }
                            PhpTokenType.IDENT -> {
                                advance()
                                PhpStringLit(idxTok.value, span = idxTok.span)
                            }
                            else -> throw PhpParseException("Invalid array offset inside interpolated string", idxTok.span)
                        }
                        val rb = expect(PhpTokenType.RBRACKET)
                        expr = PhpArrayDimFetchExpr(expr, idxExpr, vTok.span.merge(rb.span))
                    } else if (match(PhpTokenType.ARROW)) {
                        val propTok = expect(PhpTokenType.IDENT)
                        expr = PhpPropertyFetchExpr(expr, PhpNameExpr(propTok.value, span = propTok.span), vTok.span.merge(propTok.span))
                    } else if (match(PhpTokenType.NULLSAFE_ARROW)) {
                        val propTok = expect(PhpTokenType.IDENT)
                        expr = PhpNullsafePropertyFetchExpr(expr, PhpNameExpr(propTok.value, span = propTok.span), vTok.span.merge(propTok.span))
                    }
                    parts.add(expr)
                }
                PhpTokenType.CURLY_OPEN -> {
                    advance()
                    parts.add(parseExpression())
                    expect(PhpTokenType.RBRACE)
                }
                PhpTokenType.DOLLAR_OPEN_CURLY -> {
                    val dTok = advance()
                    if (check(PhpTokenType.IDENT) && (peek(1).type == PhpTokenType.RBRACE || peek(1).type == PhpTokenType.LBRACKET)) {
                        val nameTok = advance()
                        var expr: PhpExpression = PhpVariableExpr(nameTok.value, dTok.span.merge(nameTok.span))
                        if (match(PhpTokenType.LBRACKET)) {
                            val idx = parseExpression()
                            val rb = expect(PhpTokenType.RBRACKET)
                            expr = PhpArrayDimFetchExpr(expr, idx, dTok.span.merge(rb.span))
                        }
                        expect(PhpTokenType.RBRACE)
                        parts.add(expr)
                    } else {
                        val nameExpr = parseExpression()
                        val rb = expect(PhpTokenType.RBRACE)
                        parts.add(PhpVariableVariableExpr(nameExpr, dTok.span.merge(rb.span)))
                    }
                }
                else -> throw PhpParseException("Unexpected token '${cur.lexeme}' inside interpolated string", cur.span)
            }
        }
        val endTok = expect(endType)
        if (kind == "heredoc" && parts.isEmpty()) {
            return PhpStringLit("", span = startTok.span.merge(endTok.span))
        }
        if (kind == "heredoc" && parts.size == 1 && parts[0] is PhpStringLit) {
            return (parts[0] as PhpStringLit).copy(span = startTok.span.merge(endTok.span))
        }
        return PhpEncapsedStringExpr(parts, kind, startTok.span.merge(endTok.span))
    }

    private fun parseShortArray(): PhpExpression {
        val lb = expect(PhpTokenType.LBRACKET)
        val (items, hasOmitted) = parseShortArrayItems(PhpTokenType.RBRACKET)
        val rb = expect(PhpTokenType.RBRACKET)
        val span = lb.span.merge(rb.span)
        if (hasOmitted) {
            return PhpListExpr(items, isShortSyntax = true, span = span)
        }
        return PhpArrayExpr(items.filterNotNull(), isShortSyntax = true, span = span)
    }

    private fun parseLongArray(): PhpArrayExpr {
        val arrTok = expect(PhpTokenType.KW_ARRAY)
        expect(PhpTokenType.LPAREN)
        val items = parseArrayItems(PhpTokenType.RPAREN)
        val rp = expect(PhpTokenType.RPAREN)
        return PhpArrayExpr(items, isShortSyntax = false, span = arrTok.span.merge(rp.span))
    }

    private fun parseShortArrayItems(endToken: PhpTokenType): Pair<List<PhpArrayItemNode?>, Boolean> {
        val items = mutableListOf<PhpArrayItemNode?>()
        var hasOmitted = false
        while (!check(endToken) && !check(PhpTokenType.EOF)) {
            if (match(PhpTokenType.COMMA)) {
                items.add(null)
                hasOmitted = true
                continue
            }
            val itemStart = peek().span
            if (match(PhpTokenType.ELLIPSIS)) {
                val valExpr = parseExpression()
                items.add(PhpArrayItemNode(key = null, value = valExpr, unpack = true, span = itemStart.merge(valExpr.span)))
            } else {
                var byRef = match(PhpTokenType.AMP)
                val first = parseExpression()
                if (match(PhpTokenType.DOUBLE_ARROW)) {
                    if (byRef) throw PhpParseException("Array key cannot be by-reference", itemStart)
                    byRef = match(PhpTokenType.AMP)
                    val value = parseExpression()
                    items.add(PhpArrayItemNode(key = first, value = value, byRef = byRef, span = itemStart.merge(value.span)))
                } else {
                    items.add(PhpArrayItemNode(key = null, value = first, byRef = byRef, span = itemStart.merge(first.span)))
                }
            }
            if (!match(PhpTokenType.COMMA)) break
        }
        return items to hasOmitted
    }

    private fun parseArrayItems(endToken: PhpTokenType): List<PhpArrayItemNode> {
        val items = mutableListOf<PhpArrayItemNode>()
        while (!check(endToken) && !check(PhpTokenType.EOF)) {
            val itemStart = peek().span
            if (match(PhpTokenType.ELLIPSIS)) {
                val valExpr = parseExpression()
                items.add(PhpArrayItemNode(key = null, value = valExpr, unpack = true, span = itemStart.merge(valExpr.span)))
            } else {
                var byRef = match(PhpTokenType.AMP)
                val first = parseExpression()
                if (match(PhpTokenType.DOUBLE_ARROW)) {
                    if (byRef) throw PhpParseException("Array key cannot be by-reference", itemStart)
                    byRef = match(PhpTokenType.AMP)
                    val value = parseExpression()
                    items.add(PhpArrayItemNode(key = first, value = value, byRef = byRef, span = itemStart.merge(value.span)))
                } else {
                    items.add(PhpArrayItemNode(key = null, value = first, byRef = byRef, span = itemStart.merge(first.span)))
                }
            }
            if (!match(PhpTokenType.COMMA)) break
        }
        return items
    }

    private fun parseListExpr(): PhpListExpr {
        val listTok = expect(PhpTokenType.KW_LIST)
        expect(PhpTokenType.LPAREN)
        val items = mutableListOf<PhpArrayItemNode?>()
        while (!check(PhpTokenType.RPAREN) && !check(PhpTokenType.EOF)) {
            if (match(PhpTokenType.COMMA)) {
                items.add(null)
                continue
            }
            val itemStart = peek().span
            var byRef = match(PhpTokenType.AMP)
            val first = parseExpression()
            if (match(PhpTokenType.DOUBLE_ARROW)) {
                if (byRef) throw PhpParseException("List key cannot be by-reference", itemStart)
                byRef = match(PhpTokenType.AMP)
                val valExpr = normalizeAssignableTarget(parseExpression())
                items.add(PhpArrayItemNode(key = first, value = valExpr, byRef = byRef, span = itemStart.merge(valExpr.span)))
            } else {
                val targetExpr = normalizeAssignableTarget(first)
                items.add(PhpArrayItemNode(key = null, value = targetExpr, byRef = byRef, span = itemStart.merge(targetExpr.span)))
            }
            if (!match(PhpTokenType.COMMA)) break
        }
        val rp = expect(PhpTokenType.RPAREN)
        return PhpListExpr(items, isShortSyntax = false, span = listTok.span.merge(rp.span))
    }

    private fun normalizeAssignableTarget(expr: PhpExpression): PhpExpression {
        if (expr is PhpArrayExpr && expr.isShortSyntax) {
            return PhpListExpr(
                items = expr.items.map { item ->
                    item.copy(value = normalizeAssignableTarget(item.value))
                },
                isShortSyntax = true,
                span = expr.span
            )
        }
        if (expr is PhpListExpr) {
            return expr.copy(
                items = expr.items.map { item ->
                    item?.copy(value = normalizeAssignableTarget(item.value))
                }
            )
        }
        return expr
    }

    private fun parseParenOrCast(): PhpExpression {
        val lparen = expect(PhpTokenType.LPAREN)
        val castType = detectCastType()
        if (castType != null) {
            advance() // type token
            expect(PhpTokenType.RPAREN)
            val operand = parseExpression(200)
            return PhpCastExpr(castType, operand, lparen.span.merge(operand.span))
        }
        val inner = parseExpression()
        expect(PhpTokenType.RPAREN)
        return inner
    }

    private fun detectCastType(): String? {
        if (peek(1).type != PhpTokenType.RPAREN) return null
        val t = peek()
        val raw = when (t.type) {
            PhpTokenType.IDENT -> t.value.lowercase()
            PhpTokenType.KW_ARRAY -> "array"
            PhpTokenType.KW_UNSET -> "unset"
            else -> return null
        }
        return when (raw) {
            "int", "integer" -> "int"
            "bool", "boolean" -> "bool"
            "float", "double", "real" -> "float"
            "string", "binary" -> "string"
            "array" -> "array"
            "object" -> "object"
            "unset" -> "unset"
            else -> null
        }
    }

    private fun parseNewExpression(): PhpExpression {
        val newTok = expect(PhpTokenType.KW_NEW)
        if (check(PhpTokenType.HASH_LBRACKET) || check(PhpTokenType.KW_CLASS) ||
            (check(PhpTokenType.KW_READONLY) && peek(1).type == PhpTokenType.KW_CLASS)
        ) {
            val attrs = if (check(PhpTokenType.HASH_LBRACKET)) parseAttributes() else emptyList()
            val modifiers = mutableSetOf<String>()
            while (check(PhpTokenType.KW_READONLY)) {
                modifiers.add(advance().value.lowercase())
            }
            expect(PhpTokenType.KW_CLASS)
            val ctorArgs = if (match(PhpTokenType.LPAREN)) {
                val list = parseArgumentList()
                expect(PhpTokenType.RPAREN)
                list
            } else {
                emptyList()
            }
            val extendsName = if (match(PhpTokenType.KW_EXTENDS)) parsePossiblyQualifiedTypeName() else null
            val implementsNames = if (match(PhpTokenType.KW_IMPLEMENTS)) parseCommaSeparatedTypeNames() else emptyList()
            expect(PhpTokenType.LBRACE)
            val members = parseClassMembers()
            val rbrace = expect(PhpTokenType.RBRACE)
            val anonClass = PhpClassDecl(
                name = null,
                modifiers = modifiers,
                extendsName = extendsName,
                implementsNames = implementsNames,
                members = members,
                attributes = attrs,
                span = newTok.span.merge(rbrace.span)
            )
            return PhpNewExpr(null, ctorArgs, anonClass, newTok.span.merge(rbrace.span))
        }

        val classRef = parseNewClassRef()
        val args = if (match(PhpTokenType.LPAREN)) {
            val list = parseArgumentList()
            val rp = expect(PhpTokenType.RPAREN)
            list to rp.span
        } else {
            emptyList<PhpArgumentNode>() to classRef.span
        }
        return PhpNewExpr(classRef, args.first, null, newTok.span.merge(args.second))
    }

    private fun parseNewClassRef(): PhpExpression {
        var expr = parsePrefixAtomForStaticOrNew()
        while (true) {
            expr = when {
                match(PhpTokenType.ARROW) -> {
                    val m = parseMemberNameExpr()
                    PhpPropertyFetchExpr(expr, m, expr.span.merge(m.span))
                }
                match(PhpTokenType.NULLSAFE_ARROW) -> {
                    val m = parseMemberNameExpr()
                    PhpNullsafePropertyFetchExpr(expr, m, expr.span.merge(m.span))
                }
                match(PhpTokenType.DOUBLE_COLON) -> parseStaticSuffix(expr, allowCalls = false)
                match(PhpTokenType.LBRACKET) -> {
                    val idx = if (check(PhpTokenType.RBRACKET)) null else parseExpression()
                    val rb = expect(PhpTokenType.RBRACKET)
                    PhpArrayDimFetchExpr(expr, idx, expr.span.merge(rb.span))
                }
                else -> break
            }
        }
        return expr
    }

    private fun parsePrefixAtomForStaticOrNew(): PhpExpression {
        val tok = peek()
        return when (tok.type) {
            PhpTokenType.LPAREN -> {
                advance()
                val inner = parseExpression()
                expect(PhpTokenType.RPAREN)
                inner
            }
            PhpTokenType.VARIABLE -> {
                advance()
                PhpVariableExpr(tok.value, tok.span)
            }
            PhpTokenType.DOLLAR -> parseVariableVariable()
            PhpTokenType.NS_SEPARATOR, PhpTokenType.IDENT, PhpTokenType.KW_STATIC,
            PhpTokenType.KW_NAMESPACE, PhpTokenType.KW_ENUM -> {
                parseNameOrBooleanOrNull()
            }
            else -> throw PhpParseException("Expected class name or expression", tok.span)
        }
    }

    private fun parseClosureExpr(isStatic: Boolean, attrs: List<PhpAttributeNode>): PhpClosureExpr {
        val fnTok = expect(PhpTokenType.KW_FUNCTION)
        val startSpan = attrs.firstOrNull()?.span ?: fnTok.span
        val byRef = match(PhpTokenType.AMP)
        expect(PhpTokenType.LPAREN)
        val params = parseParameterList(allowPromotion = false)
        expect(PhpTokenType.RPAREN)
        val uses = if (match(PhpTokenType.KW_USE)) {
            expect(PhpTokenType.LPAREN)
            val list = mutableListOf<PhpClosureUseNode>()
            while (!check(PhpTokenType.RPAREN) && !check(PhpTokenType.EOF)) {
                val uStart = peek().span
                val uByRef = match(PhpTokenType.AMP)
                val vTok = expect(PhpTokenType.VARIABLE)
                list.add(PhpClosureUseNode(vTok.value, uByRef, uStart.merge(vTok.span)))
                if (!match(PhpTokenType.COMMA)) break
            }
            expect(PhpTokenType.RPAREN)
            list
        } else {
            emptyList()
        }
        val returnType = if (match(PhpTokenType.COLON)) parseType() else null
        expect(PhpTokenType.LBRACE)
        val body = parseStatementsUntil(TERM_RBRACE)
        val rbrace = expect(PhpTokenType.RBRACE)
        return PhpClosureExpr(params, uses, returnType, body, isStatic, byRef, attrs, startSpan.merge(rbrace.span))
    }

    private fun parseArrowFunctionExpr(isStatic: Boolean, attrs: List<PhpAttributeNode>): PhpArrowFunctionExpr {
        val fnTok = expect(PhpTokenType.KW_FN)
        val startSpan = attrs.firstOrNull()?.span ?: fnTok.span
        val byRef = match(PhpTokenType.AMP)
        expect(PhpTokenType.LPAREN)
        val params = parseParameterList(allowPromotion = false)
        expect(PhpTokenType.RPAREN)
        val returnType = if (match(PhpTokenType.COLON)) parseType() else null
        expect(PhpTokenType.DOUBLE_ARROW)
        val body = parseExpression()
        return PhpArrowFunctionExpr(params, returnType, body, isStatic, byRef, attrs, startSpan.merge(body.span))
    }

    private fun parseMatchExpr(): PhpMatchExpr {
        val matchTok = expect(PhpTokenType.KW_MATCH)
        expect(PhpTokenType.LPAREN)
        val subject = parseExpression()
        expect(PhpTokenType.RPAREN)
        expect(PhpTokenType.LBRACE)
        val arms = mutableListOf<PhpMatchArmNode>()
        while (!check(PhpTokenType.RBRACE) && !check(PhpTokenType.EOF)) {
            val armStart = peek().span
            val conditions: List<PhpExpression>? = if (match(PhpTokenType.KW_DEFAULT)) {
                match(PhpTokenType.COMMA) // PHP allows trailing comma after `default,`
                null
            } else {
                val list = mutableListOf<PhpExpression>()
                do {
                    if (check(PhpTokenType.DOUBLE_ARROW)) break
                    list.add(parseExpression())
                } while (match(PhpTokenType.COMMA))
                list
            }
            expect(PhpTokenType.DOUBLE_ARROW)
            val body = parseExpression()
            arms.add(PhpMatchArmNode(conditions, body, armStart.merge(body.span)))
            if (!match(PhpTokenType.COMMA)) break
        }
        val rbrace = expect(PhpTokenType.RBRACE)
        return PhpMatchExpr(subject, arms, matchTok.span.merge(rbrace.span))
    }

    private fun parseIssetExpr(): PhpIssetExpr {
        val tok = expect(PhpTokenType.KW_ISSET)
        expect(PhpTokenType.LPAREN)
        val exprs = mutableListOf<PhpExpression>()
        do {
            if (check(PhpTokenType.RPAREN)) break
            exprs.add(parseExpression())
        } while (match(PhpTokenType.COMMA))
        val rp = expect(PhpTokenType.RPAREN)
        return PhpIssetExpr(exprs, tok.span.merge(rp.span))
    }

    private fun parseEmptyExpr(): PhpEmptyExpr {
        val tok = expect(PhpTokenType.KW_EMPTY)
        expect(PhpTokenType.LPAREN)
        val expr = parseExpression()
        val rp = expect(PhpTokenType.RPAREN)
        return PhpEmptyExpr(expr, tok.span.merge(rp.span))
    }

    private fun parseEvalExpr(): PhpEvalExpr {
        val tok = expect(PhpTokenType.KW_EVAL)
        expect(PhpTokenType.LPAREN)
        val expr = parseExpression()
        val rp = expect(PhpTokenType.RPAREN)
        return PhpEvalExpr(expr, tok.span.merge(rp.span))
    }

    private fun parseExitExpr(): PhpExitExpr {
        val tok = expect(PhpTokenType.KW_EXIT)
        if (match(PhpTokenType.LPAREN)) {
            val expr = if (check(PhpTokenType.RPAREN)) null else parseExpression()
            val rp = expect(PhpTokenType.RPAREN)
            return PhpExitExpr(expr, tok.span.merge(rp.span))
        }
        return PhpExitExpr(null, tok.span)
    }

    private fun parseIncludeExpr(): PhpIncludeExpr {
        val tok = advance()
        val kind = when (tok.type) {
            PhpTokenType.KW_INCLUDE -> PhpIncludeKind.INCLUDE
            PhpTokenType.KW_INCLUDE_ONCE -> PhpIncludeKind.INCLUDE_ONCE
            PhpTokenType.KW_REQUIRE -> PhpIncludeKind.REQUIRE
            PhpTokenType.KW_REQUIRE_ONCE -> PhpIncludeKind.REQUIRE_ONCE
            else -> throw PhpParseException("Invalid include keyword", tok.span)
        }
        val expr = parseExpression(45)
        return PhpIncludeExpr(kind, expr, tok.span.merge(expr.span))
    }

    private fun parseYieldExpr(): PhpExpression {
        val tok = expect(PhpTokenType.KW_YIELD)
        if (check(PhpTokenType.IDENT) && peek().value.equals("from", ignoreCase = true)) {
            advance()
            val expr = parseExpression(45)
            return PhpYieldFromExpr(expr, tok.span.merge(expr.span))
        }
        if (isExpressionEndForYield()) {
            return PhpYieldExpr(null, null, tok.span)
        }
        val first = parseExpression(45)
        if (match(PhpTokenType.DOUBLE_ARROW)) {
            val valExpr = parseExpression(45)
            return PhpYieldExpr(key = first, value = valExpr, span = tok.span.merge(valExpr.span))
        }
        return PhpYieldExpr(key = null, value = first, span = tok.span.merge(first.span))
    }

    private fun isExpressionEndForYield(): Boolean = when (peek().type) {
        PhpTokenType.SEMICOLON, PhpTokenType.CLOSE_TAG, PhpTokenType.RPAREN,
        PhpTokenType.RBRACKET, PhpTokenType.RBRACE, PhpTokenType.COMMA, PhpTokenType.EOF -> true
        else -> false
    }

    private fun parsePostfix(initial: PhpExpression, allowCalls: Boolean = true): PhpExpression {
        var expr = initial
        while (true) {
            expr = when {
                allowCalls && match(PhpTokenType.LPAREN) -> {
                    if (check(PhpTokenType.ELLIPSIS) && peek(1).type == PhpTokenType.RPAREN) {
                        advance()
                        val rp = expect(PhpTokenType.RPAREN)
                        PhpCallExpr(expr, emptyList(), isFirstClassCallable = true, span = expr.span.merge(rp.span))
                    } else {
                        val args = parseArgumentList()
                        val rp = expect(PhpTokenType.RPAREN)
                        PhpCallExpr(expr, args, isFirstClassCallable = false, span = expr.span.merge(rp.span))
                    }
                }
                match(PhpTokenType.LBRACKET) -> {
                    val idx = if (check(PhpTokenType.RBRACKET)) null else parseExpression()
                    val rb = expect(PhpTokenType.RBRACKET)
                    PhpArrayDimFetchExpr(expr, idx, expr.span.merge(rb.span))
                }
                match(PhpTokenType.ARROW) -> {
                    val member = parseMemberNameExpr()
                    if (allowCalls && match(PhpTokenType.LPAREN)) {
                        if (check(PhpTokenType.ELLIPSIS) && peek(1).type == PhpTokenType.RPAREN) {
                            advance()
                            val rp = expect(PhpTokenType.RPAREN)
                            PhpMethodCallExpr(expr, member, emptyList(), isFirstClassCallable = true, span = expr.span.merge(rp.span))
                        } else {
                            val args = parseArgumentList()
                            val rp = expect(PhpTokenType.RPAREN)
                            PhpMethodCallExpr(expr, member, args, isFirstClassCallable = false, span = expr.span.merge(rp.span))
                        }
                    } else {
                        PhpPropertyFetchExpr(expr, member, expr.span.merge(member.span))
                    }
                }
                match(PhpTokenType.NULLSAFE_ARROW) -> {
                    val member = parseMemberNameExpr()
                    if (allowCalls && match(PhpTokenType.LPAREN)) {
                        if (check(PhpTokenType.ELLIPSIS) && peek(1).type == PhpTokenType.RPAREN) {
                            advance()
                            val rp = expect(PhpTokenType.RPAREN)
                            PhpNullsafeMethodCallExpr(expr, member, emptyList(), isFirstClassCallable = true, span = expr.span.merge(rp.span))
                        } else {
                            val args = parseArgumentList()
                            val rp = expect(PhpTokenType.RPAREN)
                            PhpNullsafeMethodCallExpr(expr, member, args, isFirstClassCallable = false, span = expr.span.merge(rp.span))
                        }
                    } else {
                        PhpNullsafePropertyFetchExpr(expr, member, expr.span.merge(member.span))
                    }
                }
                match(PhpTokenType.DOUBLE_COLON) -> parseStaticSuffix(expr, allowCalls)
                allowCalls && (check(PhpTokenType.PLUS_PLUS) || check(PhpTokenType.MINUS_MINUS)) -> {
                    val opTok = advance()
                    PhpUnaryExpr(opTok.lexeme, expr, isPrefix = false, span = expr.span.merge(opTok.span))
                }
                else -> break
            }
        }
        return expr
    }

    private fun parseStaticSuffix(classRef: PhpExpression, allowCalls: Boolean): PhpExpression {
        if (check(PhpTokenType.VARIABLE)) {
            val vTok = advance()
            val prop = PhpVariableExpr(vTok.value, vTok.span)
            return if (allowCalls && match(PhpTokenType.LPAREN)) {
                if (check(PhpTokenType.ELLIPSIS) && peek(1).type == PhpTokenType.RPAREN) {
                    advance()
                    val rp = expect(PhpTokenType.RPAREN)
                    PhpStaticCallExpr(classRef, prop, emptyList(), isFirstClassCallable = true, span = classRef.span.merge(rp.span))
                } else {
                    val args = parseArgumentList()
                    val rp = expect(PhpTokenType.RPAREN)
                    PhpStaticCallExpr(classRef, prop, args, isFirstClassCallable = false, span = classRef.span.merge(rp.span))
                }
            } else {
                PhpStaticPropertyFetchExpr(classRef, prop, classRef.span.merge(vTok.span))
            }
        }
        if (check(PhpTokenType.DOLLAR)) {
            val vVar = parseVariableVariable()
            return if (allowCalls && match(PhpTokenType.LPAREN)) {
                val args = parseArgumentList()
                val rp = expect(PhpTokenType.RPAREN)
                PhpStaticCallExpr(classRef, vVar, args, isFirstClassCallable = false, span = classRef.span.merge(rp.span))
            } else {
                PhpStaticPropertyFetchExpr(classRef, vVar, classRef.span.merge(vVar.span))
            }
        }
        if (match(PhpTokenType.LBRACE)) {
            val memberExpr = parseExpression()
            val rb = expect(PhpTokenType.RBRACE)
            return if (allowCalls && match(PhpTokenType.LPAREN)) {
                val args = parseArgumentList()
                val rp = expect(PhpTokenType.RPAREN)
                PhpStaticCallExpr(classRef, memberExpr, args, isFirstClassCallable = false, span = classRef.span.merge(rp.span))
            } else {
                PhpClassConstFetchExpr(classRef, memberExpr, classRef.span.merge(rb.span))
            }
        }
        val memberTok = parseIdentOrSemiReserved()
        val memberName = if (memberTok.type == PhpTokenType.KW_CLASS) "class" else memberTok.value
        val memberExpr = PhpNameExpr(memberName, span = memberTok.span)
        if (allowCalls && match(PhpTokenType.LPAREN)) {
            return if (check(PhpTokenType.ELLIPSIS) && peek(1).type == PhpTokenType.RPAREN) {
                advance()
                val rp = expect(PhpTokenType.RPAREN)
                PhpStaticCallExpr(classRef, memberExpr, emptyList(), isFirstClassCallable = true, span = classRef.span.merge(rp.span))
            } else {
                val args = parseArgumentList()
                val rp = expect(PhpTokenType.RPAREN)
                PhpStaticCallExpr(classRef, memberExpr, args, isFirstClassCallable = false, span = classRef.span.merge(rp.span))
            }
        }
        return PhpClassConstFetchExpr(classRef, memberExpr, classRef.span.merge(memberTok.span))
    }

    private fun parseMemberNameExpr(): PhpExpression {
        return when {
            match(PhpTokenType.LBRACE) -> {
                val e = parseExpression()
                expect(PhpTokenType.RBRACE)
                e
            }
            check(PhpTokenType.VARIABLE) -> {
                val v = advance()
                PhpVariableExpr(v.value, v.span)
            }
            check(PhpTokenType.DOLLAR) -> parseVariableVariable()
            else -> {
                val tok = parseIdentOrSemiReserved()
                PhpNameExpr(tok.value, span = tok.span)
            }
        }
    }

    private fun parseArgumentList(): List<PhpArgumentNode> {
        val args = mutableListOf<PhpArgumentNode>()
        while (!check(PhpTokenType.RPAREN) && !check(PhpTokenType.EOF)) {
            val argStart = peek().span
            var argName: String? = null
            if (peek().type.isSemiReservedKeyword() && peek(1).type == PhpTokenType.COLON) {
                argName = advance().value
                advance() // :
            }
            val unpack = match(PhpTokenType.ELLIPSIS)
            val byRef = !unpack && match(PhpTokenType.AMP)
            val valExpr = parseExpression()
            args.add(PhpArgumentNode(valExpr, argName, unpack, byRef, argStart.merge(valExpr.span)))
            if (!match(PhpTokenType.COMMA)) break
        }
        return args
    }

    private fun parseVariableOnly(): PhpExpression {
        return when {
            check(PhpTokenType.VARIABLE) -> {
                val v = advance()
                PhpVariableExpr(v.value, v.span)
            }
            check(PhpTokenType.DOLLAR) -> parseVariableVariable()
            else -> throw PhpParseException("Expected variable", peek().span)
        }
    }

    private fun parseCommaExpressionList(stopToken: PhpTokenType): List<PhpExpression> {
        val list = mutableListOf<PhpExpression>()
        if (check(stopToken)) return list
        do {
            list.add(parseExpression())
        } while (match(PhpTokenType.COMMA))
        return list
    }

    private fun parseQualifiedNameString(): String {
        val sb = StringBuilder()
        sb.append(parseIdentOrSemiReserved().value)
        while (check(PhpTokenType.NS_SEPARATOR) && peek(1).type != PhpTokenType.LBRACE) {
            advance() // \
            sb.append('\\').append(parseIdentOrSemiReserved().value)
        }
        return sb.toString()
    }

    private fun parsePossiblyQualifiedTypeName(): String {
        val prefix = if (match(PhpTokenType.NS_SEPARATOR)) {
            "\\"
        } else if (check(PhpTokenType.KW_NAMESPACE) && peek(1).type == PhpTokenType.NS_SEPARATOR) {
            advance()
            advance()
            "namespace\\"
        } else {
            ""
        }
        return prefix + parseQualifiedNameString()
    }

    private fun parseCommaSeparatedTypeNames(): List<String> {
        val names = mutableListOf<String>()
        do {
            names.add(parsePossiblyQualifiedTypeName())
        } while (match(PhpTokenType.COMMA))
        return names
    }

    private fun parseIdentOrSemiReserved(): PhpToken {
        val tok = peek()
        if (tok.type.isSemiReservedKeyword()) {
            return advance()
        }
        throw PhpParseException("Expected identifier, found '${tok.lexeme}' (${tok.type})", tok.span)
    }

    private fun infixBindingPower(type: PhpTokenType): Int = when (type) {
        PhpTokenType.KW_OR -> (10 shl 16) or 11
        PhpTokenType.KW_XOR -> (20 shl 16) or 21
        PhpTokenType.KW_AND -> (30 shl 16) or 31
        PhpTokenType.ASSIGN, PhpTokenType.PLUS_ASSIGN, PhpTokenType.MINUS_ASSIGN,
        PhpTokenType.STAR_ASSIGN, PhpTokenType.SLASH_ASSIGN, PhpTokenType.PERCENT_ASSIGN,
        PhpTokenType.POW_ASSIGN, PhpTokenType.DOT_ASSIGN, PhpTokenType.AMP_ASSIGN,
        PhpTokenType.PIPE_ASSIGN, PhpTokenType.CARET_ASSIGN, PhpTokenType.SHIFT_LEFT_ASSIGN,
        PhpTokenType.SHIFT_RIGHT_ASSIGN, PhpTokenType.COALESCE_ASSIGN -> (50 shl 16) or 49
        PhpTokenType.QUESTION -> (60 shl 16) or 60
        PhpTokenType.COALESCE -> (70 shl 16) or 69
        PhpTokenType.PIPE_PIPE -> (80 shl 16) or 81
        PhpTokenType.AMP_AMP -> (90 shl 16) or 91
        PhpTokenType.PIPE -> (100 shl 16) or 101
        PhpTokenType.CARET -> (110 shl 16) or 111
        PhpTokenType.AMP -> (120 shl 16) or 121
        PhpTokenType.EQ, PhpTokenType.NEQ, PhpTokenType.IDENTICAL,
        PhpTokenType.NOT_IDENTICAL, PhpTokenType.SPACESHIP -> (130 shl 16) or 131
        PhpTokenType.LT, PhpTokenType.LTE, PhpTokenType.GT, PhpTokenType.GTE -> (140 shl 16) or 141
        PhpTokenType.PIPE_OP -> (150 shl 16) or 151
        PhpTokenType.SHIFT_LEFT, PhpTokenType.SHIFT_RIGHT -> (160 shl 16) or 161
        PhpTokenType.PLUS, PhpTokenType.MINUS, PhpTokenType.DOT -> (170 shl 16) or 171
        PhpTokenType.STAR, PhpTokenType.SLASH, PhpTokenType.PERCENT -> (180 shl 16) or 181
        PhpTokenType.KW_INSTANCEOF -> (195 shl 16) or 196
        PhpTokenType.POW -> (210 shl 16) or 209
        else -> -1
    }

    private fun terminatorBit(type: PhpTokenType): Long = when (type) {
        PhpTokenType.RBRACE -> TERM_RBRACE
        PhpTokenType.KW_ELSEIF -> TERM_KW_ELSEIF
        PhpTokenType.KW_ELSE -> TERM_KW_ELSE
        PhpTokenType.KW_ENDIF -> TERM_KW_ENDIF
        PhpTokenType.KW_ENDWHILE -> TERM_KW_ENDWHILE
        PhpTokenType.KW_ENDFOR -> TERM_KW_ENDFOR
        PhpTokenType.KW_ENDFOREACH -> TERM_KW_ENDFOREACH
        PhpTokenType.KW_CASE -> TERM_KW_CASE
        PhpTokenType.KW_DEFAULT -> TERM_KW_DEFAULT
        PhpTokenType.KW_ENDSWITCH -> TERM_KW_ENDSWITCH
        PhpTokenType.KW_CATCH -> TERM_KW_CATCH
        PhpTokenType.KW_FINALLY -> TERM_KW_FINALLY
        PhpTokenType.KW_ENDDECLARE -> TERM_KW_ENDDECLARE
        else -> 0L
    }

    private fun isStatementEnd(): Boolean =
        check(PhpTokenType.SEMICOLON) || check(PhpTokenType.CLOSE_TAG) || check(PhpTokenType.EOF)

    private fun expectStatementEnd(): PhpSourceSpan {
        if (check(PhpTokenType.SEMICOLON)) return advance().span
        if (check(PhpTokenType.CLOSE_TAG)) return advance().span
        if (check(PhpTokenType.EOF)) return peek().span
        throw PhpParseException("Expected ';' or '?>', found '${peek().lexeme}'", peek().span)
    }

    private var lastSpan: PhpSourceSpan = PhpSourceSpan.UNKNOWN

    private fun lastConsumedSpan(fallback: PhpSourceSpan): PhpSourceSpan =
        if (lastSpan != PhpSourceSpan.UNKNOWN) lastSpan else fallback

    private fun peek(offset: Int = 0): PhpToken {
        while (lookahead.size <= offset) {
            lookahead.addLast(lexer.nextToken())
        }
        return lookahead[offset]
    }

    private fun check(type: PhpTokenType): Boolean = peek().type == type

    private fun advance(): PhpToken {
        val tok = if (lookahead.isNotEmpty()) lookahead.removeFirst() else lexer.nextToken()
        lastSpan = tok.span
        return tok
    }

    private fun match(type: PhpTokenType): Boolean {
        if (!check(type)) return false
        advance()
        return true
    }

    private fun expect(type: PhpTokenType): PhpToken {
        val tok = peek()
        if (tok.type != type) {
            throw PhpParseException("Expected $type, found '${tok.lexeme}' (${tok.type})", tok.span)
        }
        return advance()
    }

    private companion object {
        private const val TERM_RBRACE: Long = 1L shl 0
        private const val TERM_KW_ELSEIF: Long = 1L shl 1
        private const val TERM_KW_ELSE: Long = 1L shl 2
        private const val TERM_KW_ENDIF: Long = 1L shl 3
        private const val TERM_KW_ENDWHILE: Long = 1L shl 4
        private const val TERM_KW_ENDFOR: Long = 1L shl 5
        private const val TERM_KW_ENDFOREACH: Long = 1L shl 6
        private const val TERM_KW_CASE: Long = 1L shl 7
        private const val TERM_KW_DEFAULT: Long = 1L shl 8
        private const val TERM_KW_ENDSWITCH: Long = 1L shl 9
        private const val TERM_KW_CATCH: Long = 1L shl 10
        private const val TERM_KW_FINALLY: Long = 1L shl 11
        private const val TERM_KW_ENDDECLARE: Long = 1L shl 12
        private const val TERM_IF_BODY: Long = TERM_KW_ELSEIF or TERM_KW_ELSE or TERM_KW_ENDIF
        private const val TERM_TRY_BODY: Long = TERM_KW_CATCH or TERM_KW_FINALLY or TERM_RBRACE
    }
}

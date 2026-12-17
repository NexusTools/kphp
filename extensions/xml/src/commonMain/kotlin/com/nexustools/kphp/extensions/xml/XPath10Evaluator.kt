package com.nexustools.kphp.extensions.xml

/**
 * Pure-Kotlin XPath 1.0 evaluator supporting location paths, axes, predicates, node-set unions,
 * boolean/comparison operators, and standard XPath core functions.
 */
class XPath10Evaluator(
    private val namespaces: Map<String, String> = emptyMap()
) {
    sealed class XPathValue {
        data class NodeSet(val nodes: List<XmlNodeModel>) : XPathValue()
        data class Bool(val value: Boolean) : XPathValue()
        data class Num(val value: Double) : XPathValue()
        data class Str(val value: String) : XPathValue()

        fun asString(): String = when (this) {
            is Str -> value
            is Bool -> if (value) "true" else "false"
            is Num -> if (value % 1.0 == 0.0) value.toLong().toString() else value.toString()
            is NodeSet -> nodes.firstOrNull()?.textContent() ?: ""
        }

        fun asBool(): Boolean = when (this) {
            is Bool -> value
            is Str -> value.isNotEmpty()
            is Num -> value != 0.0 && !value.isNaN()
            is NodeSet -> nodes.isNotEmpty()
        }

        fun asNumber(): Double = when (this) {
            is Num -> value
            is Bool -> if (value) 1.0 else 0.0
            is Str -> value.trim().toDoubleOrNull() ?: Double.NaN
            is NodeSet -> asString().trim().toDoubleOrNull() ?: Double.NaN
        }
    }

    fun evaluateNodes(expr: String, contextNode: XmlNodeModel): List<XmlNodeModel> {
        val result = evaluate(expr, contextNode)
        return (result as? XPathValue.NodeSet)?.nodes ?: emptyList()
    }

    fun evaluate(expr: String, contextNode: XmlNodeModel): XPathValue {
        val trimmed = expr.trim()
        if (trimmed.isEmpty()) return XPathValue.NodeSet(emptyList())

        val unionParts = splitTopLevel(trimmed, '|')
        if (unionParts.size > 1) {
            val combined = LinkedHashSet<XmlNodeModel>()
            for (part in unionParts) {
                val res = evaluate(part, contextNode)
                if (res is XPathValue.NodeSet) combined.addAll(res.nodes)
            }
            return XPathValue.NodeSet(combined.toList())
        }

        // Top-level scalar function calls like count(...) or string(...)
        val callMatch = CALL_EXPR_REGEX.matchEntire(trimmed)
        if (callMatch != null && !trimmed.contains('/')) {
            val fn = callMatch.groupValues[1]
            val argRaw = callMatch.groupValues[2]
            return evaluateFunction(fn, argRaw, contextNode, 1, 1)
        }

        return evalExpr(trimmed, contextNode, 1, 1)
    }

    private fun evalExpr(raw: String, ctx: XmlNodeModel, pos: Int, size: Int): XPathValue {
        val expr = unwrapParens(raw.trim())
        if (expr.isEmpty()) return XPathValue.Str("")

        val orParts = splitTopLevelKeyword(expr, "or")
        if (orParts.size > 1) {
            return XPathValue.Bool(orParts.any { evalExpr(it, ctx, pos, size).asBool() })
        }

        val andParts = splitTopLevelKeyword(expr, "and")
        if (andParts.size > 1) {
            return XPathValue.Bool(andParts.all { evalExpr(it, ctx, pos, size).asBool() })
        }

        for (op in listOf("!=", "=", "<=", ">=", "<", ">")) {
            val idx = findTopLevelOperator(expr, op)
            if (idx > 0) {
                val lhs = evalExpr(expr.substring(0, idx), ctx, pos, size)
                val rhs = evalExpr(expr.substring(idx + op.length), ctx, pos, size)
                return XPathValue.Bool(compareValues(lhs, rhs, op))
            }
        }

        if ((expr.startsWith('\'') && expr.endsWith('\'')) || (expr.startsWith('"') && expr.endsWith('"'))) {
            return XPathValue.Str(expr.substring(1, expr.length - 1))
        }
        expr.toDoubleOrNull()?.let { return XPathValue.Num(it) }

        val callMatch = CALL_EXPR_REGEX.matchEntire(expr)
        if (callMatch != null && !expr.startsWith('/')) {
            return evaluateFunction(callMatch.groupValues[1], callMatch.groupValues[2], ctx, pos, size)
        }

        return XPathValue.NodeSet(evalLocationPath(expr, ctx))
    }

    private fun evaluateFunction(
        fn: String,
        argRaw: String,
        ctx: XmlNodeModel,
        pos: Int,
        size: Int
    ): XPathValue {
        val args = if (argRaw.trim().isEmpty()) emptyList() else splitTopLevel(argRaw, ',')
        return when (fn) {
            "position" -> XPathValue.Num(pos.toDouble())
            "last" -> XPathValue.Num(size.toDouble())
            "count" -> {
                val ns = args.getOrNull(0)?.let { evalExpr(it, ctx, pos, size) } as? XPathValue.NodeSet
                XPathValue.Num((ns?.nodes?.size ?: 0).toDouble())
            }
            "string" -> {
                val v = args.getOrNull(0)?.let { evalExpr(it, ctx, pos, size).asString() } ?: ctx.textContent()
                XPathValue.Str(v)
            }
            "number" -> {
                val v = args.getOrNull(0)?.let { evalExpr(it, ctx, pos, size).asNumber() } ?: XPathValue.Str(ctx.textContent()).asNumber()
                XPathValue.Num(v)
            }
            "boolean" -> {
                val v = args.getOrNull(0)?.let { evalExpr(it, ctx, pos, size).asBool() } ?: false
                XPathValue.Bool(v)
            }
            "not" -> {
                val v = args.getOrNull(0)?.let { evalExpr(it, ctx, pos, size).asBool() } ?: false
                XPathValue.Bool(!v)
            }
            "true" -> XPathValue.Bool(true)
            "false" -> XPathValue.Bool(false)
            "contains" -> {
                val haystack = args.getOrNull(0)?.let { evalExpr(it, ctx, pos, size).asString() } ?: ""
                val needle = args.getOrNull(1)?.let { evalExpr(it, ctx, pos, size).asString() } ?: ""
                XPathValue.Bool(haystack.contains(needle))
            }
            "starts-with" -> {
                val haystack = args.getOrNull(0)?.let { evalExpr(it, ctx, pos, size).asString() } ?: ""
                val needle = args.getOrNull(1)?.let { evalExpr(it, ctx, pos, size).asString() } ?: ""
                XPathValue.Bool(haystack.startsWith(needle))
            }
            "string-length" -> {
                val s = args.getOrNull(0)?.let { evalExpr(it, ctx, pos, size).asString() } ?: ctx.textContent()
                XPathValue.Num(s.length.toDouble())
            }
            "normalize-space" -> {
                val s = args.getOrNull(0)?.let { evalExpr(it, ctx, pos, size).asString() } ?: ctx.textContent()
                XPathValue.Str(s.trim().replace(WHITESPACE_REGEX, " "))
            }
            "concat" -> {
                XPathValue.Str(args.joinToString("") { evalExpr(it, ctx, pos, size).asString() })
            }
            "substring" -> {
                val s = args.getOrNull(0)?.let { evalExpr(it, ctx, pos, size).asString() } ?: ""
                val start1 = args.getOrNull(1)?.let { evalExpr(it, ctx, pos, size).asNumber().toInt() } ?: 1
                val start0 = (start1 - 1).coerceIn(0, s.length)
                val len = args.getOrNull(2)?.let { evalExpr(it, ctx, pos, size).asNumber().toInt() }
                val out = if (len == null) s.substring(start0) else s.substring(start0, (start0 + len).coerceIn(start0, s.length))
                XPathValue.Str(out)
            }
            "name" -> {
                val node = (args.getOrNull(0)?.let { evalExpr(it, ctx, pos, size) } as? XPathValue.NodeSet)?.nodes?.firstOrNull() ?: ctx
                XPathValue.Str(if (node.nodeType == XmlNodeModel.ELEMENT_NODE || node.nodeType == XmlNodeModel.ATTRIBUTE_NODE) node.nodeName else "")
            }
            "local-name" -> {
                val node = (args.getOrNull(0)?.let { evalExpr(it, ctx, pos, size) } as? XPathValue.NodeSet)?.nodes?.firstOrNull() ?: ctx
                XPathValue.Str(if (node.nodeType == XmlNodeModel.ELEMENT_NODE || node.nodeType == XmlNodeModel.ATTRIBUTE_NODE) node.localName else "")
            }
            "namespace-uri" -> {
                val node = (args.getOrNull(0)?.let { evalExpr(it, ctx, pos, size) } as? XPathValue.NodeSet)?.nodes?.firstOrNull() ?: ctx
                XPathValue.Str(node.namespaceUri ?: "")
            }
            else -> XPathValue.Str("")
        }
    }

    private fun evalLocationPath(rawPath: String, startNode: XmlNodeModel): List<XmlNodeModel> {
        val path = rawPath.trim()
        if (path == "/") {
            return listOf(startNode.rootDocument())
        }
        val steps = tokenizeSteps(path)
        var current: List<XmlNodeModel> = if (path.startsWith('/')) {
            listOf(startNode.rootDocument())
        } else {
            listOf(startNode)
        }
        for (step in steps) {
            val nextSet = LinkedHashSet<XmlNodeModel>()
            for (node in current) {
                nextSet.addAll(evalStep(step, node))
            }
            current = nextSet.toList()
        }
        return current
    }

    private data class StepToken(
        val descendantOrSelf: Boolean,
        val rawStep: String
    )

    private fun tokenizeSteps(path: String): List<StepToken> {
        val out = mutableListOf<StepToken>()
        var i = 0
        while (i < path.length) {
            var desc = false
            if (path.startsWith("//", i)) {
                desc = true
                i += 2
            } else if (path[i] == '/') {
                i++
            }
            val start = i
            var bracketDepth = 0
            var parenDepth = 0
            var quote: Char? = null
            while (i < path.length) {
                val ch = path[i]
                if (quote != null) {
                    if (ch == quote) quote = null
                } else {
                    when (ch) {
                        '\'', '"' -> quote = ch
                        '[' -> bracketDepth++
                        ']' -> if (bracketDepth > 0) bracketDepth--
                        '(' -> parenDepth++
                        ')' -> if (parenDepth > 0) parenDepth--
                        '/' -> if (bracketDepth == 0 && parenDepth == 0) break
                    }
                }
                i++
            }
            val raw = path.substring(start, i).trim()
            if (raw.isNotEmpty()) {
                out.add(StepToken(desc, raw))
            }
        }
        return out
    }

    private fun evalStep(step: StepToken, context: XmlNodeModel): List<XmlNodeModel> {
        val predicates = mutableListOf<String>()
        var body = step.rawStep
        val firstBracket = findTopLevelChar(body, '[')
        if (firstBracket >= 0) {
            val rest = body.substring(firstBracket)
            body = body.substring(0, firstBracket).trim()
            var i = 0
            while (i < rest.length) {
                if (rest[i] == '[') {
                    var depth = 0
                    var q: Char? = null
                    val start = i + 1
                    while (i < rest.length) {
                        val c = rest[i]
                        if (q != null) {
                            if (c == q) q = null
                        } else {
                            when (c) {
                                '\'', '"' -> q = c
                                '[' -> depth++
                                ']' -> {
                                    depth--
                                    if (depth == 0) break
                                }
                            }
                        }
                        i++
                    }
                    predicates.add(rest.substring(start, i).trim())
                }
                i++
            }
        }

        val axisSplit = body.indexOf("::")
        val axis: String
        val nodeTest: String
        when {
            axisSplit >= 0 -> {
                axis = body.substring(0, axisSplit).trim()
                nodeTest = body.substring(axisSplit + 2).trim()
            }
            body.startsWith("@") -> {
                axis = "attribute"
                nodeTest = body.substring(1).trim()
            }
            body == "." -> {
                axis = "self"
                nodeTest = "node()"
            }
            body == ".." -> {
                axis = "parent"
                nodeTest = "node()"
            }
            else -> {
                axis = "child"
                nodeTest = body
            }
        }

        val isAttr = axis == "attribute"
        fun evalForParent(parentCtx: XmlNodeModel): List<XmlNodeModel> {
            var filtered = collectAxis(axis, parentCtx).filter { matchesNodeTest(it, nodeTest, isAttr) }
            for (pred in predicates) {
                val total = filtered.size
                val next = mutableListOf<XmlNodeModel>()
                for ((idx, node) in filtered.withIndex()) {
                    val pos1 = idx + 1
                    val valPred = evalExpr(pred, node, pos1, total)
                    val keep = when (valPred) {
                        is XPathValue.Num -> valPred.value.toInt() == pos1
                        else -> valPred.asBool()
                    }
                    if (keep) next.add(node)
                }
                filtered = next
            }
            return filtered
        }

        if (!step.descendantOrSelf) {
            return evalForParent(context)
        }
        val combined = LinkedHashSet<XmlNodeModel>()
        for (descCtx in collectDescendantsAndSelf(context)) {
            combined.addAll(evalForParent(descCtx))
        }
        return combined.toList()
    }

    private fun collectAxis(axis: String, ctx: XmlNodeModel): List<XmlNodeModel> = when (axis) {
        "child" -> ctx.children.toList()
        "descendant" -> collectDescendants(ctx)
        "descendant-or-self" -> collectDescendantsAndSelf(ctx)
        "self" -> listOf(ctx)
        "parent" -> listOfNotNull(ctx.parent)
        "ancestor" -> buildList {
            var p = ctx.parent
            while (p != null) {
                add(p)
                p = p.parent
            }
        }
        "following-sibling" -> {
            val p = ctx.parent ?: return emptyList()
            val idx = p.children.indexOf(ctx)
            if (idx >= 0 && idx + 1 < p.children.size) p.children.subList(idx + 1, p.children.size).toList() else emptyList()
        }
        "preceding-sibling" -> {
            val p = ctx.parent ?: return emptyList()
            val idx = p.children.indexOf(ctx)
            if (idx > 0) p.children.subList(0, idx).reversed() else emptyList()
        }
        "attribute" -> attributeNodes(ctx)
        else -> emptyList()
    }

    private fun attributeNodes(node: XmlNodeModel): List<XmlNodeModel> {
        if (node.nodeType != XmlNodeModel.ELEMENT_NODE) return emptyList()
        return node.attributes.values.map { attr ->
            XmlNodeModel(
                nodeType = XmlNodeModel.ATTRIBUTE_NODE,
                nodeName = attr.name,
                nodeValue = attr.value,
                namespaceUri = attr.namespaceUri,
                prefix = attr.prefix,
                localName = attr.localName,
                ownerDocument = node.ownerDocument
            ).also { it.parent = node }
        }
    }

    private fun collectDescendants(node: XmlNodeModel): List<XmlNodeModel> {
        val out = mutableListOf<XmlNodeModel>()
        fun walk(cur: XmlNodeModel) {
            for (c in cur.children) {
                out.add(c)
                walk(c)
            }
        }
        walk(node)
        return out
    }

    private fun collectDescendantsAndSelf(node: XmlNodeModel): List<XmlNodeModel> =
        listOf(node) + collectDescendants(node)

    private fun matchesNodeTest(node: XmlNodeModel, test: String, isAttributeAxis: Boolean): Boolean {
        return when (test) {
            "node()" -> true
            "text()" -> node.nodeType == XmlNodeModel.TEXT_NODE || node.nodeType == XmlNodeModel.CDATA_SECTION_NODE
            "comment()" -> node.nodeType == XmlNodeModel.COMMENT_NODE
            "*" -> if (isAttributeAxis) node.nodeType == XmlNodeModel.ATTRIBUTE_NODE else node.nodeType == XmlNodeModel.ELEMENT_NODE
            else -> {
                val expectedType = if (isAttributeAxis) XmlNodeModel.ATTRIBUTE_NODE else XmlNodeModel.ELEMENT_NODE
                if (node.nodeType != expectedType) return false
                val colon = test.indexOf(':')
                if (colon > 0) {
                    val pfx = test.substring(0, colon)
                    val loc = test.substring(colon + 1)
                    val mappedNs = namespaces[pfx]
                    if (mappedNs != null) {
                        node.namespaceUri == mappedNs && (loc == "*" || node.localName == loc)
                    } else {
                        node.nodeName == test
                    }
                } else {
                    node.nodeName == test || (node.localName == test && node.namespaceUri == null)
                }
            }
        }
    }

    private fun compareValues(lhs: XPathValue, rhs: XPathValue, op: String): Boolean {
        if (lhs is XPathValue.NodeSet && rhs !is XPathValue.NodeSet) {
            return lhs.nodes.any { node -> compareScalar(XPathValue.Str(node.textContent()), rhs, op) }
        }
        if (rhs is XPathValue.NodeSet && lhs !is XPathValue.NodeSet) {
            return rhs.nodes.any { node -> compareScalar(lhs, XPathValue.Str(node.textContent()), op) }
        }
        if (lhs is XPathValue.NodeSet && rhs is XPathValue.NodeSet) {
            for (a in lhs.nodes) {
                for (b in rhs.nodes) {
                    if (compareScalar(XPathValue.Str(a.textContent()), XPathValue.Str(b.textContent()), op)) return true
                }
            }
            return false
        }
        return compareScalar(lhs, rhs, op)
    }

    private fun compareScalar(lhs: XPathValue, rhs: XPathValue, op: String): Boolean {
        if (lhs is XPathValue.Num || rhs is XPathValue.Num || op in listOf("<", "<=", ">", ">=")) {
            val a = lhs.asNumber()
            val b = rhs.asNumber()
            return when (op) {
                "=" -> a == b
                "!=" -> a != b
                "<" -> a < b
                "<=" -> a <= b
                ">" -> a > b
                ">=" -> a >= b
                else -> false
            }
        }
        if (lhs is XPathValue.Bool || rhs is XPathValue.Bool) {
            val a = lhs.asBool()
            val b = rhs.asBool()
            return if (op == "=") a == b else a != b
        }
        val a = lhs.asString()
        val b = rhs.asString()
        return if (op == "=") a == b else a != b
    }

    private fun unwrapParens(s: String): String {
        var cur = s
        while (cur.startsWith('(') && cur.endsWith(')')) {
            var depth = 0
            var q: Char? = null
            var wrapsWhole = true
            for (i in 0 until cur.length - 1) {
                val c = cur[i]
                if (q != null) {
                    if (c == q) q = null
                } else {
                    when (c) {
                        '\'', '"' -> q = c
                        '(' -> depth++
                        ')' -> {
                            depth--
                            if (depth == 0) {
                                wrapsWhole = false
                                break
                            }
                        }
                    }
                }
            }
            if (!wrapsWhole) break
            cur = cur.substring(1, cur.length - 1).trim()
        }
        return cur
    }

    private fun splitTopLevel(input: String, delimiter: Char): List<String> {
        val out = mutableListOf<String>()
        var start = 0
        var p = 0
        var b = 0
        var q: Char? = null
        for (i in input.indices) {
            val c = input[i]
            if (q != null) {
                if (c == q) q = null
            } else {
                when (c) {
                    '\'', '"' -> q = c
                    '(' -> p++
                    ')' -> if (p > 0) p--
                    '[' -> b++
                    ']' -> if (b > 0) b--
                    delimiter -> if (p == 0 && b == 0) {
                        out.add(input.substring(start, i).trim())
                        start = i + 1
                    }
                }
            }
        }
        out.add(input.substring(start).trim())
        return out
    }

    private fun splitTopLevelKeyword(input: String, keyword: String): List<String> {
        val out = mutableListOf<String>()
        var start = 0
        var p = 0
        var b = 0
        var q: Char? = null
        var i = 0
        while (i < input.length) {
            val c = input[i]
            if (q != null) {
                if (c == q) q = null
                i++
                continue
            }
            when (c) {
                '\'', '"' -> q = c
                '(' -> p++
                ')' -> if (p > 0) p--
                '[' -> b++
                ']' -> if (b > 0) b--
                else -> if (p == 0 && b == 0 && input.startsWith(keyword, i)) {
                    val prevOk = i > 0 && input[i - 1].isWhitespace()
                    val nextIdx = i + keyword.length
                    val nextOk = nextIdx < input.length && input[nextIdx].isWhitespace()
                    if (prevOk && nextOk) {
                        out.add(input.substring(start, i).trim())
                        start = nextIdx
                        i = nextIdx
                        continue
                    }
                }
            }
            i++
        }
        out.add(input.substring(start).trim())
        return out
    }

    private fun findTopLevelOperator(input: String, op: String): Int {
        var p = 0
        var b = 0
        var q: Char? = null
        for (i in input.indices) {
            val c = input[i]
            if (q != null) {
                if (c == q) q = null
            } else {
                when (c) {
                    '\'', '"' -> q = c
                    '(' -> p++
                    ')' -> if (p > 0) p--
                    '[' -> b++
                    ']' -> if (b > 0) b--
                    else -> if (p == 0 && b == 0 && input.startsWith(op, i)) {
                        if (op == "=" && i > 0 && (input[i - 1] == '!' || input[i - 1] == '<' || input[i - 1] == '>')) continue
                        if ((op == "<" || op == ">") && i + 1 < input.length && input[i + 1] == '=') continue
                        return i
                    }
                }
            }
        }
        return -1
    }

    private fun findTopLevelChar(input: String, target: Char): Int {
        var p = 0
        var q: Char? = null
        for (i in input.indices) {
            val c = input[i]
            if (q != null) {
                if (c == q) q = null
            } else {
                when (c) {
                    '\'', '"' -> q = c
                    '(' -> p++
                    ')' -> if (p > 0) p--
                    target -> if (p == 0) return i
                }
            }
        }
        return -1
    }

    companion object {
        private val CALL_EXPR_REGEX = Regex("""^([a-zA-Z_-]+)\((.*)\)$""", RegexOption.DOT_MATCHES_ALL)
        private val WHITESPACE_REGEX = Regex("\\s+")
    }
}

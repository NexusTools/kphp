package com.nexustools.kphp.extensions.xml

/**
 * Pure-Kotlin strict XML 1.0 + Namespaces recursive parser with line/column diagnostics
 * compatible with PHP's `libxml_*` error reporting and `DOMDocument`/`SimpleXMLElement`.
 */
class Xml10Parser {
    data class LibXmlErrorEntry(
        val level: Int,
        val code: Int,
        val column: Int,
        val message: String,
        val file: String,
        val line: Int
    )

    data class ParseResult(
        val document: XmlNodeModel?,
        val errors: List<LibXmlErrorEntry>
    )

    companion object {
        const val ERR_NONE = 0
        const val ERR_WARNING = 1
        const val ERR_ERROR = 2
        const val ERR_FATAL = 3

        const val LIBXML_NOBLANKS = 256
        const val LIBXML_NOCDATA = 16384

        private val XML_VERSION_REGEX = Regex("""version\s*=\s*(['"])(.*?)\1""")
        private val XML_ENCODING_REGEX = Regex("""encoding\s*=\s*(['"])(.*?)\1""")

        fun decodeEntities(raw: String): String {
            if ('&' !in raw) return raw
            val sb = StringBuilder(raw.length)
            var i = 0
            while (i < raw.length) {
                val ch = raw[i]
                if (ch == '&') {
                    val semi = raw.indexOf(';', i + 1)
                    if (semi > i + 1) {
                        val entity = raw.substring(i + 1, semi)
                        val decoded = resolveEntity(entity)
                        if (decoded != null) {
                            sb.append(decoded)
                            i = semi + 1
                            continue
                        }
                    }
                }
                sb.append(ch)
                i++
            }
            return sb.toString()
        }

        private fun resolveEntity(entity: String): String? = when {
            entity == "amp" -> "&"
            entity == "lt" -> "<"
            entity == "gt" -> ">"
            entity == "quot" -> "\""
            entity == "apos" -> "'"
            entity.startsWith("#x") || entity.startsWith("#X") -> {
                val code = entity.substring(2).toIntOrNull(16)
                code?.let { codePointToString(it) }
            }
            entity.startsWith("#") -> {
                val code = entity.substring(1).toIntOrNull(10)
                code?.let { codePointToString(it) }
            }
            else -> null
        }

        private fun codePointToString(cp: Int): String {
            if (cp in 0..0xFFFF) return cp.toChar().toString()
            if (cp <= 0x10FFFF) {
                val adj = cp - 0x10000
                val high = (0xD800 + (adj ushr 10)).toChar()
                val low = (0xDC00 + (adj and 0x3FF)).toChar()
                return charArrayOf(high, low).concatToString()
            }
            return "\uFFFD"
        }
    }

    fun parse(input: String, options: Int = 0, sourceFile: String = ""): ParseResult {
        val errors = mutableListOf<LibXmlErrorEntry>()
        val noBlanks = (options and LIBXML_NOBLANKS) != 0
        val noCdata = (options and LIBXML_NOCDATA) != 0

        val src = if (input.startsWith('\uFEFF')) input.substring(1) else input
        val doc = XmlNodeModel.createDocument()
        val nsStack = ArrayDeque<MutableMap<String, String>>()
        nsStack.addLast(mutableMapOf("xml" to "http://www.w3.org/XML/1998/namespace"))
        val elemStack = ArrayDeque<XmlNodeModel>()

        var pos = 0
        var line = 1
        var col = 1

        fun advance(n: Int = 1) {
            repeat(n) {
                if (pos < src.length) {
                    if (src[pos] == '\n') {
                        line++
                        col = 1
                    } else {
                        col++
                    }
                    pos++
                }
            }
        }

        fun recordError(code: Int, msg: String, errLine: Int = line, errCol: Int = col) {
            errors.add(LibXmlErrorEntry(ERR_FATAL, code, errCol, msg, sourceFile, errLine))
        }

        fun currentParent(): XmlNodeModel = elemStack.lastOrNull() ?: doc

        fun skipWs() {
            while (pos < src.length && src[pos].isXmlSpace()) advance()
        }

        var rootElementSeen = false

        while (pos < src.length) {
            if (src[pos] == '<') {
                when {
                    src.startsWith("<!--", pos) -> {
                        val startLine = line
                        val startCol = col
                        advance(4)
                        val end = src.indexOf("-->", pos)
                        if (end < 0) {
                            recordError(45, "Comment not terminated", startLine, startCol)
                            return ParseResult(null, errors)
                        }
                        val data = src.substring(pos, end)
                        repeat(end - pos + 3) { advance() }
                        currentParent().appendChild(XmlNodeModel(XmlNodeModel.COMMENT_NODE, "#comment", nodeValue = data, ownerDocument = doc))
                    }
                    src.startsWith("<![CDATA[", pos) -> {
                        val startLine = line
                        val startCol = col
                        advance(9)
                        val end = src.indexOf("]]>", pos)
                        if (end < 0) {
                            recordError(62, "Sequence ']]>' not allowed or CDATA not terminated", startLine, startCol)
                            return ParseResult(null, errors)
                        }
                        val data = src.substring(pos, end)
                        repeat(end - pos + 3) { advance() }
                        if (elemStack.isEmpty()) {
                            recordError(4, "Start tag expected, '<' not found", startLine, startCol)
                            return ParseResult(null, errors)
                        }
                        val nodeType = if (noCdata) XmlNodeModel.TEXT_NODE else XmlNodeModel.CDATA_SECTION_NODE
                        val nodeName = if (noCdata) "#text" else "#cdata-section"
                        currentParent().appendChild(XmlNodeModel(nodeType, nodeName, nodeValue = data, ownerDocument = doc))
                    }
                    src.startsWith("<?", pos) -> {
                        val startLine = line
                        val startCol = col
                        advance(2)
                        val end = src.indexOf("?>", pos)
                        if (end < 0) {
                            recordError(47, "ParsePI: PI processing instruction never terminated", startLine, startCol)
                            return ParseResult(null, errors)
                        }
                        val content = src.substring(pos, end).trim()
                        repeat(end - pos + 2) { advance() }
                        val spaceIdx = content.indexOfFirst { it.isXmlSpace() }
                        val target = if (spaceIdx >= 0) content.substring(0, spaceIdx) else content
                        val data = if (spaceIdx >= 0) content.substring(spaceIdx + 1).trim() else ""
                        if (target.equals("xml", ignoreCase = true)) {
                            val ver = XML_VERSION_REGEX.find(data)?.groupValues?.get(2)
                            val enc = XML_ENCODING_REGEX.find(data)?.groupValues?.get(2)
                            if (ver != null) doc.xmlVersion = ver
                            if (enc != null) doc.xmlEncoding = enc
                        } else {
                            currentParent().appendChild(
                                XmlNodeModel(XmlNodeModel.PROCESSING_INSTRUCTION_NODE, target, nodeValue = data, ownerDocument = doc)
                            )
                        }
                    }
                    src.startsWith("<!DOCTYPE", pos, ignoreCase = true) -> {
                        val startLine = line
                        val startCol = col
                        advance(9)
                        val contentStart = pos
                        var bracketDepth = 0
                        var inQuote: Char? = null
                        while (pos < src.length) {
                            val c = src[pos]
                            if (inQuote != null) {
                                if (c == inQuote) inQuote = null
                            } else {
                                when (c) {
                                    '\'', '"' -> inQuote = c
                                    '[' -> bracketDepth++
                                    ']' -> if (bracketDepth > 0) bracketDepth--
                                    '>' -> if (bracketDepth == 0) break
                                }
                            }
                            advance()
                        }
                        if (pos >= src.length) {
                            recordError(4, "DOCTYPE not terminated", startLine, startCol)
                            return ParseResult(null, errors)
                        }
                        val doctypeBody = src.substring(contentStart, pos).trim()
                        advance()
                        val dtName = doctypeBody.takeWhile { !it.isXmlSpace() }
                        doc.appendChild(XmlNodeModel(XmlNodeModel.DOCUMENT_TYPE_NODE, dtName, nodeValue = doctypeBody, ownerDocument = doc))
                    }
                    src.startsWith("</", pos) -> {
                        val startLine = line
                        val startCol = col
                        advance(2)
                        val nameStart = pos
                        while (pos < src.length && !src[pos].isXmlSpace() && src[pos] != '>') advance()
                        val closeName = src.substring(nameStart, pos)
                        skipWs()
                        if (pos >= src.length || src[pos] != '>') {
                            recordError(73, "expected '>' for closing tag </$closeName>", startLine, startCol)
                            return ParseResult(null, errors)
                        }
                        advance()
                        val open = elemStack.lastOrNull()
                        if (open == null || open.nodeName != closeName) {
                            val expected = open?.nodeName ?: "EOF"
                            recordError(76, "Opening and ending tag mismatch: $expected line $startLine and $closeName", startLine, startCol)
                            return ParseResult(null, errors)
                        }
                        elemStack.removeLast()
                        nsStack.removeLast()
                    }
                    else -> {
                        val startLine = line
                        val startCol = col
                        advance() // '<'
                        val nameStart = pos
                        while (pos < src.length && !src[pos].isXmlSpace() && src[pos] != '>' && src[pos] != '/') {
                            advance()
                        }
                        val qName = src.substring(nameStart, pos)
                        if (qName.isEmpty() || !qName.first().isXmlNameStart()) {
                            recordError(68, "StartTag: invalid element name", startLine, startCol)
                            return ParseResult(null, errors)
                        }
                        if (elemStack.isEmpty()) {
                            if (rootElementSeen) {
                                recordError(5, "Extra content at the end of the document", startLine, startCol)
                                return ParseResult(null, errors)
                            }
                            rootElementSeen = true
                        }

                        val rawAttrs = LinkedHashMap<String, String>()
                        while (pos < src.length) {
                            skipWs()
                            if (pos >= src.length) break
                            if (src[pos] == '>' || src.startsWith("/>", pos)) break
                            val attrLine = line
                            val attrCol = col
                            val aNameStart = pos
                            while (pos < src.length && !src[pos].isXmlSpace() && src[pos] != '=' && src[pos] != '>' && src[pos] != '/') {
                                advance()
                            }
                            val attrName = src.substring(aNameStart, pos)
                            if (attrName.isEmpty()) {
                                recordError(40, "AttValue: expected attribute name", attrLine, attrCol)
                                return ParseResult(null, errors)
                            }
                            skipWs()
                            if (pos >= src.length || src[pos] != '=') {
                                recordError(41, "Specification mandate value for attribute $attrName", attrLine, attrCol)
                                return ParseResult(null, errors)
                            }
                            advance() // '='
                            skipWs()
                            if (pos >= src.length || (src[pos] != '"' && src[pos] != '\'')) {
                                recordError(39, "AttValue: \" or ' expected", attrLine, attrCol)
                                return ParseResult(null, errors)
                            }
                            val quote = src[pos]
                            advance()
                            val valStart = pos
                            while (pos < src.length && src[pos] != quote) {
                                if (src[pos] == '<') {
                                    recordError(38, "Unescaped '<' not allowed in attributes values", line, col)
                                    return ParseResult(null, errors)
                                }
                                advance()
                            }
                            if (pos >= src.length) {
                                recordError(39, "AttValue not terminated", attrLine, attrCol)
                                return ParseResult(null, errors)
                            }
                            val rawVal = src.substring(valStart, pos)
                            advance()
                            if (rawAttrs.containsKey(attrName)) {
                                recordError(42, "Attribute $attrName redefined", attrLine, attrCol)
                                return ParseResult(null, errors)
                            }
                            rawAttrs[attrName] = decodeEntities(rawVal)
                        }

                        if (pos >= src.length) {
                            recordError(73, "Couldn't find end of Start Tag $qName", startLine, startCol)
                            return ParseResult(null, errors)
                        }
                        val selfClosing = src.startsWith("/>", pos)
                        if (selfClosing) advance(2) else advance()

                        val nsFrame = LinkedHashMap(nsStack.last())
                        for ((k, v) in rawAttrs) {
                            if (k == "xmlns") nsFrame[""] = v
                            else if (k.startsWith("xmlns:")) nsFrame[k.substring(6)] = v
                        }

                        val colon = qName.indexOf(':')
                        val pfx = if (colon > 0) qName.substring(0, colon) else ""
                        val loc = if (colon >= 0) qName.substring(colon + 1) else qName
                        val elemNs = nsFrame[pfx]
                        val el = XmlNodeModel(
                            nodeType = XmlNodeModel.ELEMENT_NODE,
                            nodeName = qName,
                            namespaceUri = elemNs?.ifEmpty { null },
                            prefix = pfx,
                            localName = loc,
                            ownerDocument = doc
                        )
                        for ((k, v) in rawAttrs) {
                            val ac = k.indexOf(':')
                            val apfx = if (ac > 0) k.substring(0, ac) else ""
                            val aloc = if (ac >= 0) k.substring(ac + 1) else k
                            val ans = when {
                                k == "xmlns" || apfx == "xmlns" -> "http://www.w3.org/2000/xmlns/"
                                apfx.isNotEmpty() -> nsFrame[apfx]
                                else -> null
                            }
                            el.attributes[k] = XmlNodeModel.AttrEntry(k, v, ans, apfx, aloc)
                        }
                        currentParent().appendChild(el)
                        if (!selfClosing) {
                            elemStack.addLast(el)
                            nsStack.addLast(nsFrame)
                        }
                    }
                }
            } else {
                val textStart = pos
                val startLine = line
                val startCol = col
                while (pos < src.length && src[pos] != '<') advance()
                val rawText = src.substring(textStart, pos)
                if (elemStack.isEmpty()) {
                    if (rawText.any { !it.isXmlSpace() }) {
                        recordError(4, "Start tag expected, '<' not found", startLine, startCol)
                        return ParseResult(null, errors)
                    }
                } else {
                    if (!noBlanks || rawText.any { !it.isXmlSpace() }) {
                        currentParent().appendChild(
                            XmlNodeModel(XmlNodeModel.TEXT_NODE, "#text", nodeValue = decodeEntities(rawText), ownerDocument = doc)
                        )
                    }
                }
            }
        }

        if (elemStack.isNotEmpty()) {
            val unclosed = elemStack.last()
            recordError(77, "Premature end of data in tag ${unclosed.nodeName}", line, col)
            return ParseResult(null, errors)
        }
        if (!rootElementSeen) {
            recordError(4, "Document is empty", 1, 1)
            return ParseResult(null, errors)
        }
        return ParseResult(doc, errors)
    }

    private fun Char.isXmlSpace(): Boolean = this == ' ' || this == '\t' || this == '\r' || this == '\n'

    private fun Char.isXmlNameStart(): Boolean = isLetter() || this == '_' || this == ':'
}

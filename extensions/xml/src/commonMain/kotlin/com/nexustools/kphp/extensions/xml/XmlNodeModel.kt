package com.nexustools.kphp.extensions.xml

import com.nexustools.knode.htmlparser.DomCdata
import com.nexustools.knode.htmlparser.DomComment
import com.nexustools.knode.htmlparser.DomDocument
import com.nexustools.knode.htmlparser.DomElement
import com.nexustools.knode.htmlparser.DomNode
import com.nexustools.knode.htmlparser.DomProcessingInstruction
import com.nexustools.knode.htmlparser.DomText

/**
 * Unified mutable XML/DOM node model backing `DOMNode`, `DOMDocument`, `DOMElement`,
 * `DOMAttr`, `DOMText`, `SimpleXMLElement`, and HTML DOM interop.
 */
class XmlNodeModel(
    val nodeType: Int,
    var nodeName: String,
    var nodeValue: String? = null,
    var namespaceUri: String? = null,
    var prefix: String = "",
    var localName: String = nodeName.substringAfter(':', nodeName),
    var ownerDocument: XmlNodeModel? = null
) {
    data class AttrEntry(
        val name: String,
        var value: String,
        val namespaceUri: String? = null,
        val prefix: String = "",
        val localName: String = name.substringAfter(':', name)
    )

    companion object {
        const val ELEMENT_NODE = 1
        const val ATTRIBUTE_NODE = 2
        const val TEXT_NODE = 3
        const val CDATA_SECTION_NODE = 4
        const val PROCESSING_INSTRUCTION_NODE = 7
        const val COMMENT_NODE = 8
        const val DOCUMENT_NODE = 9
        const val DOCUMENT_TYPE_NODE = 10
        const val DOCUMENT_FRAGMENT_NODE = 11

        fun createDocument(version: String = "1.0", encoding: String? = "UTF-8"): XmlNodeModel {
            return XmlNodeModel(DOCUMENT_NODE, "#document").apply {
                this.ownerDocument = this
                this.xmlVersion = version
                this.xmlEncoding = encoding
            }
        }

        fun fromHtmlDomDocument(doc: DomDocument): XmlNodeModel {
            val xmlDoc = createDocument(encoding = "UTF-8")
            for (child in doc.children) {
                convertHtmlNode(child, xmlDoc)?.let { xmlDoc.appendChild(it) }
            }
            return xmlDoc
        }

        private fun convertHtmlNode(node: DomNode, doc: XmlNodeModel): XmlNodeModel? {
            return when (node) {
                is DomElement -> {
                    val el = XmlNodeModel(ELEMENT_NODE, node.name, ownerDocument = doc)
                    for ((k, v) in node.attribs) {
                        el.setAttribute(k, v)
                    }
                    for (c in node.children) {
                        convertHtmlNode(c, doc)?.let { el.appendChild(it) }
                    }
                    el
                }
                is DomText -> {
                    XmlNodeModel(TEXT_NODE, "#text", nodeValue = node.data, ownerDocument = doc)
                }
                is DomComment -> {
                    XmlNodeModel(COMMENT_NODE, "#comment", nodeValue = node.data, ownerDocument = doc)
                }
                is DomCdata -> {
                    val text = node.children.filterIsInstance<DomText>().joinToString("") { it.data }
                    XmlNodeModel(CDATA_SECTION_NODE, "#cdata-section", nodeValue = text, ownerDocument = doc)
                }
                is DomProcessingInstruction -> {
                    if (node.name.equals("!doctype", ignoreCase = true)) {
                        XmlNodeModel(DOCUMENT_TYPE_NODE, node.name, nodeValue = node.data, ownerDocument = doc)
                    } else {
                        XmlNodeModel(PROCESSING_INSTRUCTION_NODE, node.name, nodeValue = node.data, ownerDocument = doc)
                    }
                }
                else -> null
            }
        }

        fun escapeXmlText(raw: String): String {
            val sb = StringBuilder(raw.length)
            for (ch in raw) {
                when (ch) {
                    '&' -> sb.append("&amp;")
                    '<' -> sb.append("&lt;")
                    '>' -> sb.append("&gt;")
                    else -> sb.append(ch)
                }
            }
            return sb.toString()
        }

        fun escapeXmlAttr(raw: String): String {
            val sb = StringBuilder(raw.length)
            for (ch in raw) {
                when (ch) {
                    '&' -> sb.append("&amp;")
                    '<' -> sb.append("&lt;")
                    '>' -> sb.append("&gt;")
                    '"' -> sb.append("&quot;")
                    else -> sb.append(ch)
                }
            }
            return sb.toString()
        }
    }

    var xmlVersion: String = "1.0"
    var xmlEncoding: String? = "UTF-8"
    var formatOutput: Boolean = false
    var preserveWhiteSpace: Boolean = true

    var parent: XmlNodeModel? = null
    val children: MutableList<XmlNodeModel> = mutableListOf()
    val attributes: LinkedHashMap<String, AttrEntry> = LinkedHashMap()
    val idAttributeNames: LinkedHashSet<String> = LinkedHashSet()

    fun rootDocument(): XmlNodeModel {
        if (nodeType == DOCUMENT_NODE) return this
        return ownerDocument ?: parent?.rootDocument() ?: this
    }

    fun documentElement(): XmlNodeModel? =
        children.firstOrNull { it.nodeType == ELEMENT_NODE }

    fun firstChild(): XmlNodeModel? = children.firstOrNull()

    fun lastChild(): XmlNodeModel? = children.lastOrNull()

    fun previousSibling(): XmlNodeModel? {
        val p = parent ?: return null
        val idx = p.children.indexOf(this)
        return if (idx > 0) p.children[idx - 1] else null
    }

    fun nextSibling(): XmlNodeModel? {
        val p = parent ?: return null
        val idx = p.children.indexOf(this)
        return if (idx >= 0 && idx + 1 < p.children.size) p.children[idx + 1] else null
    }

    fun appendChild(child: XmlNodeModel): XmlNodeModel {
        if (child.nodeType == DOCUMENT_FRAGMENT_NODE) {
            val moved = child.children.toList()
            child.children.clear()
            for (c in moved) {
                c.parent = null
                appendChild(c)
            }
            return child
        }
        child.parent?.removeChild(child)
        child.parent = this
        child.ownerDocument = rootDocument()
        propagateOwnerDoc(child, child.ownerDocument)
        children.add(child)
        return child
    }

    fun insertBefore(newNode: XmlNodeModel, refNode: XmlNodeModel?): XmlNodeModel {
        if (refNode == null) return appendChild(newNode)
        val idx = children.indexOf(refNode)
        if (idx < 0) throw IllegalArgumentException("Not Found Error: reference node is not a child")
        if (newNode.nodeType == DOCUMENT_FRAGMENT_NODE) {
            val moved = newNode.children.toList()
            newNode.children.clear()
            var insertAt = idx
            for (c in moved) {
                if (c.parent != null && c.parent !== newNode) {
                    c.parent?.removeChild(c)
                }
                c.parent = this
                propagateOwnerDoc(c, rootDocument())
                children.add(insertAt++, c)
            }
            return newNode
        }
        newNode.parent?.removeChild(newNode)
        newNode.parent = this
        propagateOwnerDoc(newNode, rootDocument())
        val updatedIdx = children.indexOf(refNode)
        children.add(updatedIdx, newNode)
        return newNode
    }

    fun removeChild(child: XmlNodeModel): XmlNodeModel {
        if (!children.remove(child)) {
            throw IllegalArgumentException("Not Found Error: child not found")
        }
        child.parent = null
        return child
    }

    fun replaceChild(newNode: XmlNodeModel, oldNode: XmlNodeModel): XmlNodeModel {
        val idx = children.indexOf(oldNode)
        if (idx < 0) throw IllegalArgumentException("Not Found Error: old child not found")
        insertBefore(newNode, oldNode)
        removeChild(oldNode)
        return oldNode
    }

    fun cloneNode(deep: Boolean, targetOwner: XmlNodeModel? = ownerDocument): XmlNodeModel {
        val copy = XmlNodeModel(
            nodeType = nodeType,
            nodeName = nodeName,
            nodeValue = nodeValue,
            namespaceUri = namespaceUri,
            prefix = prefix,
            localName = localName,
            ownerDocument = targetOwner
        )
        copy.xmlVersion = xmlVersion
        copy.xmlEncoding = xmlEncoding
        for ((k, attr) in attributes) {
            copy.attributes[k] = attr.copy()
        }
        copy.idAttributeNames.addAll(idAttributeNames)
        if (deep) {
            for (child in children) {
                val clonedChild = child.cloneNode(true, targetOwner)
                clonedChild.parent = copy
                copy.children.add(clonedChild)
            }
        }
        return copy
    }

    fun setAttribute(name: String, value: String) {
        val colon = name.indexOf(':')
        val pfx = if (colon > 0) name.substring(0, colon) else ""
        val loc = if (colon >= 0) name.substring(colon + 1) else name
        attributes[name] = AttrEntry(name = name, value = value, namespaceUri = null, prefix = pfx, localName = loc)
    }

    fun setAttributeNS(namespaceUri: String?, qualifiedName: String, value: String) {
        val colon = qualifiedName.indexOf(':')
        val pfx = if (colon > 0) qualifiedName.substring(0, colon) else ""
        val loc = if (colon >= 0) qualifiedName.substring(colon + 1) else qualifiedName
        attributes[qualifiedName] = AttrEntry(
            name = qualifiedName,
            value = value,
            namespaceUri = namespaceUri?.ifEmpty { null },
            prefix = pfx,
            localName = loc
        )
    }

    fun getAttribute(name: String): String = attributes[name]?.value ?: ""

    fun getAttributeNS(namespaceUri: String?, localName: String): String {
        val targetNs = namespaceUri?.ifEmpty { null }
        for (attr in attributes.values) {
            if (attr.localName == localName && attr.namespaceUri == targetNs) {
                return attr.value
            }
        }
        return ""
    }

    fun hasAttribute(name: String): Boolean = attributes.containsKey(name)

    fun hasAttributeNS(namespaceUri: String?, localName: String): Boolean {
        val targetNs = namespaceUri?.ifEmpty { null }
        return attributes.values.any { it.localName == localName && it.namespaceUri == targetNs }
    }

    fun removeAttribute(name: String): Boolean {
        idAttributeNames.remove(name)
        return attributes.remove(name) != null
    }

    fun setIdAttribute(name: String, isId: Boolean): Boolean {
        if (!attributes.containsKey(name)) return false
        if (isId) idAttributeNames.add(name) else idAttributeNames.remove(name)
        return true
    }

    fun setIdAttributeNS(namespaceUri: String?, localName: String, isId: Boolean): Boolean {
        val targetNs = namespaceUri?.ifEmpty { null }
        val attr = attributes.values.firstOrNull { it.localName == localName && it.namespaceUri == targetNs }
            ?: return false
        if (isId) idAttributeNames.add(attr.name) else idAttributeNames.remove(attr.name)
        return true
    }

    fun getElementById(id: String): XmlNodeModel? {
        if (id.isEmpty()) return null
        fun walk(node: XmlNodeModel): XmlNodeModel? {
            for (c in node.children) {
                if (c.nodeType == ELEMENT_NODE) {
                    val isMatch = c.attributes.values.any { attr ->
                        (attr.name == "id" || attr.name == "xml:id" || attr.name in c.idAttributeNames) && attr.value == id
                    }
                    if (isMatch) return c
                    walk(c)?.let { return it }
                }
            }
            return null
        }
        return walk(this)
    }

    fun textContent(): String {
        return when (nodeType) {
            TEXT_NODE, CDATA_SECTION_NODE, COMMENT_NODE, PROCESSING_INSTRUCTION_NODE, ATTRIBUTE_NODE -> nodeValue ?: ""
            else -> buildString {
                for (c in children) {
                    if (c.nodeType != COMMENT_NODE && c.nodeType != PROCESSING_INSTRUCTION_NODE) {
                        append(c.textContent())
                    }
                }
            }
        }
    }

    fun setTextContent(text: String) {
        when (nodeType) {
            TEXT_NODE, CDATA_SECTION_NODE, COMMENT_NODE, PROCESSING_INSTRUCTION_NODE, ATTRIBUTE_NODE -> nodeValue = text
            ELEMENT_NODE, DOCUMENT_FRAGMENT_NODE -> {
                children.forEach { it.parent = null }
                children.clear()
                if (text.isNotEmpty()) {
                    appendChild(XmlNodeModel(TEXT_NODE, "#text", nodeValue = text, ownerDocument = rootDocument()))
                }
            }
        }
    }

    fun getElementsByTagName(tagName: String): List<XmlNodeModel> {
        val out = mutableListOf<XmlNodeModel>()
        val wildcard = tagName == "*"
        fun walk(node: XmlNodeModel) {
            for (c in node.children) {
                if (c.nodeType == ELEMENT_NODE) {
                    if (wildcard || c.nodeName == tagName) out.add(c)
                    walk(c)
                }
            }
        }
        walk(this)
        return out
    }

    fun getElementsByTagNameNS(namespaceUri: String?, localName: String): List<XmlNodeModel> {
        val out = mutableListOf<XmlNodeModel>()
        val anyNs = namespaceUri == "*"
        val anyLocal = localName == "*"
        val nsTarget = namespaceUri?.ifEmpty { null }
        fun walk(node: XmlNodeModel) {
            for (c in node.children) {
                if (c.nodeType == ELEMENT_NODE) {
                    val nsOk = anyNs || c.namespaceUri == nsTarget
                    val localOk = anyLocal || c.localName == localName
                    if (nsOk && localOk) out.add(c)
                    walk(c)
                }
            }
        }
        walk(this)
        return out
    }

    fun lookupNamespaceUri(prefixArg: String?): String? {
        val pfx = prefixArg?.trim() ?: ""
        val attrName = if (pfx.isEmpty()) "xmlns" else "xmlns:$pfx"
        attributes[attrName]?.let { return it.value }
        return parent?.lookupNamespaceUri(prefixArg)
    }

    fun collectDeclaredNamespaces(recursive: Boolean): LinkedHashMap<String, String> {
        val out = LinkedHashMap<String, String>()
        fun scan(node: XmlNodeModel) {
            for ((k, v) in node.attributes) {
                if (k == "xmlns") {
                    out[""] = v.value
                } else if (k.startsWith("xmlns:")) {
                    out[k.substring(6)] = v.value
                }
            }
            if (recursive) {
                for (c in node.children) {
                    if (c.nodeType == ELEMENT_NODE) scan(c)
                }
            }
        }
        scan(this)
        return out
    }

    fun toXmlString(pretty: Boolean = formatOutput, includeDeclaration: Boolean = true): String {
        val sb = StringBuilder()
        if (nodeType == DOCUMENT_NODE) {
            if (includeDeclaration) {
                sb.append("<?xml version=\"").append(escapeXmlAttr(xmlVersion)).append("\"")
                val enc = xmlEncoding
                if (!enc.isNullOrEmpty()) {
                    sb.append(" encoding=\"").append(escapeXmlAttr(enc)).append("\"")
                }
                sb.append("?>\n")
            }
            for (child in children) {
                appendXmlNode(child, sb, pretty, 0)
                if (pretty && sb.isNotEmpty() && sb.last() != '\n') sb.append('\n')
            }
            return sb.toString()
        }
        appendXmlNode(this, sb, pretty, 0)
        return sb.toString()
    }

    fun toHtmlString(): String {
        val sb = StringBuilder()
        if (nodeType == DOCUMENT_NODE) {
            for (child in children) {
                appendHtmlNode(child, sb)
            }
            return sb.toString()
        }
        appendHtmlNode(this, sb)
        return sb.toString()
    }

    private fun appendXmlNode(node: XmlNodeModel, sb: StringBuilder, pretty: Boolean, depth: Int) {
        when (node.nodeType) {
            TEXT_NODE -> sb.append(escapeXmlText(node.nodeValue ?: ""))
            CDATA_SECTION_NODE -> sb.append("<![CDATA[").append(node.nodeValue ?: "").append("]]>")
            COMMENT_NODE -> sb.append("<!--").append(node.nodeValue ?: "").append("-->")
            PROCESSING_INSTRUCTION_NODE -> {
                sb.append("<?").append(node.nodeName)
                val data = node.nodeValue
                if (!data.isNullOrEmpty()) sb.append(' ').append(data)
                sb.append("?>")
            }
            DOCUMENT_TYPE_NODE -> sb.append("<!DOCTYPE ").append(node.nodeValue ?: "").append(">")
            DOCUMENT_FRAGMENT_NODE -> {
                for (c in node.children) appendXmlNode(c, sb, pretty, depth)
            }
            ELEMENT_NODE -> {
                if (pretty && depth > 0) {
                    sb.append('\n').append("  ".repeat(depth))
                }
                sb.append('<').append(node.nodeName)
                for (attr in node.attributes.values) {
                    sb.append(' ').append(attr.name).append("=\"").append(escapeXmlAttr(attr.value)).append('"')
                }
                if (node.children.isEmpty()) {
                    sb.append("/>")
                } else {
                    sb.append('>')
                    val hasElementChild = node.children.any { it.nodeType == ELEMENT_NODE }
                    for (c in node.children) {
                        appendXmlNode(c, sb, pretty, depth + 1)
                    }
                    if (pretty && hasElementChild) {
                        sb.append('\n').append("  ".repeat(depth))
                    }
                    sb.append("</").append(node.nodeName).append('>')
                }
            }
        }
    }

    private fun appendHtmlNode(node: XmlNodeModel, sb: StringBuilder) {
        val voidTags = setOf(
            "area", "base", "br", "col", "embed", "hr", "img", "input",
            "link", "meta", "param", "source", "track", "wbr"
        )
        when (node.nodeType) {
            TEXT_NODE -> sb.append(escapeXmlText(node.nodeValue ?: ""))
            CDATA_SECTION_NODE -> sb.append("<![CDATA[").append(node.nodeValue ?: "").append("]]>")
            COMMENT_NODE -> sb.append("<!--").append(node.nodeValue ?: "").append("-->")
            DOCUMENT_TYPE_NODE -> sb.append("<!DOCTYPE ").append(node.nodeValue ?: "").append(">")
            DOCUMENT_FRAGMENT_NODE -> for (c in node.children) appendHtmlNode(c, sb)
            ELEMENT_NODE -> {
                sb.append('<').append(node.nodeName)
                for (attr in node.attributes.values) {
                    sb.append(' ').append(attr.name).append("=\"").append(escapeXmlAttr(attr.value)).append('"')
                }
                sb.append('>')
                if (node.nodeName.lowercase() in voidTags && node.children.isEmpty()) {
                    return
                }
                for (c in node.children) appendHtmlNode(c, sb)
                sb.append("</").append(node.nodeName).append('>')
            }
        }
    }

    private fun propagateOwnerDoc(node: XmlNodeModel, doc: XmlNodeModel?) {
        node.ownerDocument = doc
        for (c in node.children) propagateOwnerDoc(c, doc)
    }
}

package com.nexustools.kphp.extensions.xml

/**
 * Backing state for `SimpleXMLElement` and `SimpleXMLIterator`, wrapping an [XmlNodeModel],
 * namespace context, and iteration cursor over child elements.
 */
class XmlSimpleXmlState(
    val node: XmlNodeModel,
    val namespaces: LinkedHashMap<String, String> = LinkedHashMap(),
    val isAttributeView: Boolean = false
) {
    private var iterItems: List<XmlNodeModel> = emptyList()
    private var iterIdx: Int = 0

    fun elementChildren(ns: String? = null, isPrefix: Boolean = false): List<XmlNodeModel> {
        val elems = node.children.filter { it.nodeType == XmlNodeModel.ELEMENT_NODE }
        if (ns.isNullOrEmpty()) return elems
        return if (isPrefix) {
            elems.filter { it.prefix == ns }
        } else {
            elems.filter { it.namespaceUri == ns }
        }
    }

    fun rewind() {
        iterItems = elementChildren()
        iterIdx = 0
    }

    fun valid(): Boolean = iterIdx in iterItems.indices

    fun currentNode(): XmlNodeModel? = iterItems.getOrNull(iterIdx)

    fun currentKey(): String = iterItems.getOrNull(iterIdx)?.nodeName ?: ""

    fun next() {
        iterIdx++
    }
}

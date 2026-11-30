package com.nexustools.kphp.extensions.xml

import com.nexustools.kphp.runtime.PhpContext
import com.nexustools.kphp.runtime.PhpLiteralCell
import com.nexustools.kphp.runtime.PhpValue

/**
 * Backing state for PHP SAX `xml_parser_*` functions (`XMLParser` object).
 */
class XmlSaxParserState(
    val encoding: String = "UTF-8",
    val namespaceAware: Boolean = false,
    val nsSeparator: String = ":"
) {
    var caseFolding: Boolean = true
    var skipWhite: Boolean = false
    var targetObject: PhpValue.PhpObject? = null
    var startElementHandler: PhpValue? = null
    var endElementHandler: PhpValue? = null
    var charDataHandler: PhpValue? = null
    var defaultHandler: PhpValue? = null
    var piHandler: PhpValue? = null

    var errorCode: Int = 0
    var errorLine: Int = 1
    var errorColumn: Int = 1
    var byteIndex: Int = 0
    val buffer: StringBuilder = StringBuilder()

    fun parseChunk(ctx: PhpContext, parserObj: PhpValue.PhpObject, data: String, isFinal: Boolean): Boolean {
        buffer.append(data)
        byteIndex += data.encodeToByteArray().size
        if (!isFinal) {
            return true
        }
        val parsed = Xml10Parser().parse(buffer.toString())
        if (parsed.errors.isNotEmpty() || parsed.document == null) {
            val first = parsed.errors.firstOrNull()
            errorCode = first?.code ?: 1
            errorLine = first?.line ?: 1
            errorColumn = first?.column ?: 1
            return false
        }
        errorCode = 0
        dispatchNode(ctx, parserObj, parsed.document)
        return true
    }

    fun parseIntoStruct(input: String): Pair<List<PhpValue.PhpArray>, List<Int>>? {
        val parsed = Xml10Parser().parse(input)
        val doc = parsed.document ?: run {
            val first = parsed.errors.firstOrNull()
            errorCode = first?.code ?: 1
            errorLine = first?.line ?: 1
            errorColumn = first?.column ?: 1
            return null
        }
        errorCode = 0
        val values = mutableListOf<PhpValue.PhpArray>()
        fun walk(node: XmlNodeModel, level: Int) {
            when (node.nodeType) {
                XmlNodeModel.DOCUMENT_NODE -> {
                    for (c in node.children) walk(c, 1)
                }
                XmlNodeModel.ELEMENT_NODE -> {
                    val tag = if (caseFolding) node.nodeName.uppercase() else node.nodeName
                    val attrs = PhpValue.PhpArray()
                    for (a in node.attributes.values) {
                        val ak = if (caseFolding) a.name.uppercase() else a.name
                        attrs[ak] = PhpValue.PhpString.fromString(a.value)
                    }
                    val elemChildren = node.children.filter { it.nodeType == XmlNodeModel.ELEMENT_NODE }
                    val directText = node.children.filter {
                        it.nodeType == XmlNodeModel.TEXT_NODE || it.nodeType == XmlNodeModel.CDATA_SECTION_NODE
                    }.joinToString("") { it.nodeValue ?: "" }

                    if (elemChildren.isEmpty()) {
                        values.add(buildStructEntry(tag, "complete", level, attrs, directText.takeIf { it.isNotEmpty() }))
                    } else {
                        values.add(buildStructEntry(tag, "open", level, attrs, directText.takeIf { it.isNotBlank() }))
                        for (c in node.children) {
                            if (c.nodeType == XmlNodeModel.ELEMENT_NODE) walk(c, level + 1)
                        }
                        values.add(buildStructEntry(tag, "close", level, null, null))
                    }
                }
            }
        }
        walk(doc, 1)
        return values to emptyList()
    }

    private fun buildStructEntry(
        tag: String,
        type: String,
        level: Int,
        attrs: PhpValue.PhpArray?,
        value: String?
    ): PhpValue.PhpArray = PhpValue.PhpArray().apply {
        set("tag", PhpValue.PhpString.fromString(tag))
        set("type", PhpValue.PhpString.fromString(type))
        set("level", PhpValue.PhpInt(level.toLong()))
        if (attrs != null && attrs.size > 0) set("attributes", attrs)
        if (value != null) set("value", PhpValue.PhpString.fromString(value))
    }

    private fun dispatchNode(ctx: PhpContext, parserObj: PhpValue.PhpObject, node: XmlNodeModel) {
        when (node.nodeType) {
            XmlNodeModel.DOCUMENT_NODE -> {
                for (c in node.children) dispatchNode(ctx, parserObj, c)
            }
            XmlNodeModel.ELEMENT_NODE -> {
                val rawName = if (namespaceAware && !node.namespaceUri.isNullOrEmpty()) {
                    "${node.namespaceUri}$nsSeparator${node.localName}"
                } else {
                    node.nodeName
                }
                val tag = if (caseFolding) rawName.uppercase() else rawName
                val attrsArr = PhpValue.PhpArray()
                for (a in node.attributes.values) {
                    val ak = if (caseFolding) a.name.uppercase() else a.name
                    attrsArr[ak] = PhpValue.PhpString.fromString(a.value)
                }
                startElementHandler?.let { cb ->
                    invokeSaxCallback(
                        ctx,
                        cb,
                        listOf(
                            PhpLiteralCell(parserObj),
                            PhpLiteralCell(PhpValue.PhpString.fromString(tag)),
                            PhpLiteralCell(attrsArr)
                        )
                    )
                }
                for (c in node.children) dispatchNode(ctx, parserObj, c)
                endElementHandler?.let { cb ->
                    invokeSaxCallback(
                        ctx,
                        cb,
                        listOf(
                            PhpLiteralCell(parserObj),
                            PhpLiteralCell(PhpValue.PhpString.fromString(tag))
                        )
                    )
                }
            }
            XmlNodeModel.TEXT_NODE, XmlNodeModel.CDATA_SECTION_NODE -> {
                val text = node.nodeValue ?: ""
                if (skipWhite && text.isBlank()) return
                charDataHandler?.let { cb ->
                    invokeSaxCallback(
                        ctx,
                        cb,
                        listOf(
                            PhpLiteralCell(parserObj),
                            PhpLiteralCell(PhpValue.PhpString.fromString(text))
                        )
                    )
                } ?: defaultHandler?.let { cb ->
                    invokeSaxCallback(
                        ctx,
                        cb,
                        listOf(
                            PhpLiteralCell(parserObj),
                            PhpLiteralCell(PhpValue.PhpString.fromString(text))
                        )
                    )
                }
            }
            XmlNodeModel.PROCESSING_INSTRUCTION_NODE -> {
                piHandler?.let { cb ->
                    invokeSaxCallback(
                        ctx,
                        cb,
                        listOf(
                            PhpLiteralCell(parserObj),
                            PhpLiteralCell(PhpValue.PhpString.fromString(node.nodeName)),
                            PhpLiteralCell(PhpValue.PhpString.fromString(node.nodeValue ?: ""))
                        )
                    )
                }
            }
            XmlNodeModel.COMMENT_NODE -> {
                defaultHandler?.let { cb ->
                    invokeSaxCallback(
                        ctx,
                        cb,
                        listOf(
                            PhpLiteralCell(parserObj),
                            PhpLiteralCell(PhpValue.PhpString.fromString("<!--${node.nodeValue ?: ""}-->"))
                        )
                    )
                }
            }
        }
    }

    private fun invokeSaxCallback(
        ctx: PhpContext,
        cb: PhpValue,
        args: List<com.nexustools.kphp.runtime.PhpReference>
    ) {
        val target = targetObject
        if (target != null && cb is PhpValue.PhpString) {
            ctx.callMethod(target, cb.asUtf8String(), args)
        } else {
            ctx.callCallable(cb, args)
        }
    }
}

package com.nexustools.kphp.extensions.xml

import com.nexustools.knode.buffer.KNodeBuffer
import com.nexustools.knode.htmlparser.DomHandler
import com.nexustools.knode.htmlparser.HtmlParserOptions
import com.nexustools.knode.modules.fs.KNodeFs
import com.nexustools.kphp.abi.KphpAbiValue
import com.nexustools.kphp.abi.KphpExtensionDescriptor
import com.nexustools.kphp.abi.KphpExtensionProvider
import com.nexustools.kphp.abi.KphpExtensionRegistrar
import com.nexustools.kphp.runtime.PhpClassMeta
import com.nexustools.kphp.runtime.PhpConstantMeta
import com.nexustools.kphp.runtime.PhpContext
import com.nexustools.kphp.runtime.PhpEngine
import com.nexustools.kphp.runtime.PhpError
import com.nexustools.kphp.runtime.PhpException
import com.nexustools.kphp.runtime.PhpExitSignal
import com.nexustools.kphp.runtime.PhpExtension
import com.nexustools.kphp.runtime.PhpFunction
import com.nexustools.kphp.runtime.PhpLiteralCell
import com.nexustools.kphp.runtime.PhpMethodMeta
import com.nexustools.kphp.runtime.PhpPropertyMeta
import com.nexustools.kphp.runtime.PhpValue
import com.nexustools.kphp.runtime.PhpVisibility
import kotlin.coroutines.cancellation.CancellationException

/**
 * PHP `xml` extension providing `SimpleXMLElement`, `SimpleXMLIterator`, full `DOMDocument` /
 * `DOMNode` / `DOMElement` / `DOMXPath` hierarchy, HTML DOM parsing via `knode:extensions:htmlparser`,
 * `xml_parser_*` SAX parser, and `libxml_*` structured diagnostics.
 */
class XmlExtension : PhpExtension(), KphpExtensionProvider {
    override val name: String = "xml"

    override val descriptor: KphpExtensionDescriptor = KphpExtensionDescriptor(
        name = "xml",
        version = PhpEngine.VERSION,
        description = "XML, SimpleXML, DOM, XPath, and HTML parser extension"
    )

    companion object {
        const val LIBXML_NOERROR = 32
        const val LIBXML_NOWARNING = 64
        const val LIBXML_NOBLANKS = 256
        const val LIBXML_NOCDATA = 16384
        const val LIBXML_NOEMPTYTAG = 4
        const val LIBXML_HTML_NOIMPLIED = 8192
        const val LIBXML_HTML_NODEFDTD = 4
        const val LIBXML_ERR_NONE = 0
        const val LIBXML_ERR_WARNING = 1
        const val LIBXML_ERR_ERROR = 2
        const val LIBXML_ERR_FATAL = 3

        const val XML_OPTION_CASE_FOLDING = 1
        const val XML_OPTION_TARGET_ENCODING = 2
        const val XML_OPTION_SKIP_TAGSTART = 3
        const val XML_OPTION_SKIP_WHITE = 4

        const val XML_ERROR_NONE = 0
        const val XML_ERROR_SYNTAX = 2

        private const val CTX_LIBXML_INTERNAL_KEY = "__libxml_internal_errors"
        private const val CTX_LIBXML_ERRORS_KEY = "__libxml_errors"
    }

    private lateinit var domNodeMeta: PhpClassMeta
    private lateinit var domElementMeta: PhpClassMeta
    private lateinit var domAttrMeta: PhpClassMeta
    private lateinit var domTextMeta: PhpClassMeta
    private lateinit var domCommentMeta: PhpClassMeta
    private lateinit var domCdataMeta: PhpClassMeta
    private lateinit var domPiMeta: PhpClassMeta
    private lateinit var domFragMeta: PhpClassMeta
    private lateinit var domDocumentMeta: PhpClassMeta
    private lateinit var domNodeListMeta: PhpClassMeta
    private lateinit var domNamedNodeMapMeta: PhpClassMeta
    private lateinit var domXPathMeta: PhpClassMeta
    private lateinit var domExceptionMeta: PhpClassMeta
    private lateinit var simpleXmlMeta: PhpClassMeta
    private lateinit var simpleXmlIterMeta: PhpClassMeta
    private lateinit var libxmlErrorMeta: PhpClassMeta
    private lateinit var xmlParserMeta: PhpClassMeta

    override fun register(registrar: KphpExtensionRegistrar) {
        registrar.registerExtensionMetadata(descriptor)
        val engine = registrar.runtimeEngineHandle as? PhpEngine
        if (engine != null) {
            engine.registerExtension(this)
            return
        }
        val initEngine = PhpEngine()
        try {
            onInit(initEngine)
        } finally {
            initEngine.close()
        }
        for ((k, v) in constants) {
            when (v) {
                PhpValue.PhpNull -> registrar.registerConstantNull(k)
                is PhpValue.PhpBool -> registrar.registerConstantBool(k, v.value)
                is PhpValue.PhpInt -> registrar.registerConstantInt(k, v.value)
                is PhpValue.PhpFloat -> registrar.registerConstantFloat(k, v.value)
                is PhpValue.PhpString -> {
                    val b = v.asBytes()
                    if (b.any { it == 0.toByte() } || !KphpAbiValue.isValidUtf8(b)) registrar.registerConstantBytes(k, b)
                    else registrar.registerConstantString(k, v.asUtf8String())
                }
                else -> registrar.registerConstantString(k, v.toPhpString())
            }
        }
        var fallbackEngine: PhpEngine? = null
        var fallbackCtx: PhpContext? = null
        registrar.registerShutdownHook {
            fallbackCtx?.close()
            fallbackCtx = null
            fallbackEngine?.close()
            fallbackEngine = null
        }
        for ((_, fn) in functions) {
            registrar.registerFunction(fn.name, fn.astOptimizer) { callCtx, abiArgs ->
                val activeCtx = (callCtx.runtimeContextHandle as? PhpContext) ?: run {
                    val eng = fallbackEngine ?: PhpEngine().also {
                        it.registerExtension(this)
                        fallbackEngine = it
                    }
                    fallbackCtx ?: eng.createContext().also { fallbackCtx = it }
                }
                val refs = abiArgs.map { arg ->
                    val pv = when (arg) {
                        KphpAbiValue.Null -> PhpValue.PhpNull
                        is KphpAbiValue.Bool -> PhpValue.PhpBool.of(arg.value)
                        is KphpAbiValue.IntVal -> PhpValue.PhpInt(arg.value)
                        is KphpAbiValue.FloatVal -> PhpValue.PhpFloat(arg.value)
                        is KphpAbiValue.Str -> PhpValue.PhpString.fromString(arg.value)
                        is KphpAbiValue.Bytes -> PhpValue.PhpString.fromBytes(arg.value)
                    }
                    PhpLiteralCell(pv)
                }
                when (val res = fn.invoke(activeCtx, refs)) {
                    PhpValue.PhpNull -> KphpAbiValue.Null
                    is PhpValue.PhpBool -> KphpAbiValue.Bool(res.value)
                    is PhpValue.PhpInt -> KphpAbiValue.IntVal(res.value)
                    is PhpValue.PhpFloat -> KphpAbiValue.FloatVal(res.value)
                    is PhpValue.PhpString -> {
                        val b = res.asBytes()
                        if (b.any { it == 0.toByte() } || !KphpAbiValue.isValidUtf8(b)) KphpAbiValue.Bytes(b) else KphpAbiValue.Str(res.asUtf8String())
                    }
                    else -> KphpAbiValue.Str(res.toPhpString(activeCtx))
                }
            }
        }
    }

    override fun onInit(engine: PhpEngine) {
        registerConstants()
        registerDomClasses(engine)
        registerSimpleXmlClasses(engine)
        registerSaxAndLibXmlClasses(engine)
        registerProceduralFunctions()
    }

    private fun registerConstants() {
        registerConstant("LIBXML_NOERROR", PhpValue.PhpInt(LIBXML_NOERROR.toLong()))
        registerConstant("LIBXML_NOWARNING", PhpValue.PhpInt(LIBXML_NOWARNING.toLong()))
        registerConstant("LIBXML_NOBLANKS", PhpValue.PhpInt(LIBXML_NOBLANKS.toLong()))
        registerConstant("LIBXML_NOCDATA", PhpValue.PhpInt(LIBXML_NOCDATA.toLong()))
        registerConstant("LIBXML_NOEMPTYTAG", PhpValue.PhpInt(LIBXML_NOEMPTYTAG.toLong()))
        registerConstant("LIBXML_HTML_NOIMPLIED", PhpValue.PhpInt(LIBXML_HTML_NOIMPLIED.toLong()))
        registerConstant("LIBXML_HTML_NODEFDTD", PhpValue.PhpInt(LIBXML_HTML_NODEFDTD.toLong()))
        registerConstant("LIBXML_ERR_NONE", PhpValue.PhpInt(LIBXML_ERR_NONE.toLong()))
        registerConstant("LIBXML_ERR_WARNING", PhpValue.PhpInt(LIBXML_ERR_WARNING.toLong()))
        registerConstant("LIBXML_ERR_ERROR", PhpValue.PhpInt(LIBXML_ERR_ERROR.toLong()))
        registerConstant("LIBXML_ERR_FATAL", PhpValue.PhpInt(LIBXML_ERR_FATAL.toLong()))

        registerConstant("XML_OPTION_CASE_FOLDING", PhpValue.PhpInt(XML_OPTION_CASE_FOLDING.toLong()))
        registerConstant("XML_OPTION_TARGET_ENCODING", PhpValue.PhpInt(XML_OPTION_TARGET_ENCODING.toLong()))
        registerConstant("XML_OPTION_SKIP_TAGSTART", PhpValue.PhpInt(XML_OPTION_SKIP_TAGSTART.toLong()))
        registerConstant("XML_OPTION_SKIP_WHITE", PhpValue.PhpInt(XML_OPTION_SKIP_WHITE.toLong()))

        registerConstant("XML_ERROR_NONE", PhpValue.PhpInt(XML_ERROR_NONE.toLong()))
        registerConstant("XML_ERROR_SYNTAX", PhpValue.PhpInt(XML_ERROR_SYNTAX.toLong()))

        registerConstant("XML_ELEMENT_NODE", PhpValue.PhpInt(XmlNodeModel.ELEMENT_NODE.toLong()))
        registerConstant("XML_ATTRIBUTE_NODE", PhpValue.PhpInt(XmlNodeModel.ATTRIBUTE_NODE.toLong()))
        registerConstant("XML_TEXT_NODE", PhpValue.PhpInt(XmlNodeModel.TEXT_NODE.toLong()))
        registerConstant("XML_CDATA_SECTION_NODE", PhpValue.PhpInt(XmlNodeModel.CDATA_SECTION_NODE.toLong()))
        registerConstant("XML_PI_NODE", PhpValue.PhpInt(XmlNodeModel.PROCESSING_INSTRUCTION_NODE.toLong()))
        registerConstant("XML_COMMENT_NODE", PhpValue.PhpInt(XmlNodeModel.COMMENT_NODE.toLong()))
        registerConstant("XML_DOCUMENT_NODE", PhpValue.PhpInt(XmlNodeModel.DOCUMENT_NODE.toLong()))
        registerConstant("XML_DOCUMENT_TYPE_NODE", PhpValue.PhpInt(XmlNodeModel.DOCUMENT_TYPE_NODE.toLong()))
        registerConstant("XML_DOCUMENT_FRAG_NODE", PhpValue.PhpInt(XmlNodeModel.DOCUMENT_FRAGMENT_NODE.toLong()))
    }

    private fun registerDomClasses(engine: PhpEngine) {
        val iterator = engine.interfaces["iterator"]
        val countable = engine.interfaces["countable"]
        val listIfaces = listOfNotNull(iterator, countable)

        domExceptionMeta = PhpClassMeta(
            name = "DOMException",
            parentClass = engine.classes["exception"]
        )
        registerClass(domExceptionMeta)

        domNodeListMeta = PhpClassMeta(
            name = "DOMNodeList",
            interfaces = listIfaces,
            ownProperties = linkedMapOf(
                "length" to PhpPropertyMeta("length", PhpVisibility.PUBLIC, defaultValue = PhpValue.PhpInt(0L))
            ),
            ownMethods = linkedMapOf(
                "__get" to PhpMethodMeta("__get", PhpVisibility.PUBLIC) { _, self, args ->
                    val prop = args.getOrNull(0)?.get()?.toPhpString()
                    val nodes = nodeListData(self)
                    if (prop == "length") PhpValue.PhpInt(nodes.size.toLong()) else PhpValue.PhpNull
                },
                "item" to PhpMethodMeta("item", PhpVisibility.PUBLIC) { ctx, self, args ->
                    val idx = args.getOrNull(0)?.get()?.toPhpInt()?.toInt() ?: -1
                    val node = nodeListData(self).getOrNull(idx)
                    if (node != null) wrapDomNode(ctx, node) else PhpValue.PhpNull
                },
                "count" to PhpMethodMeta("count", PhpVisibility.PUBLIC) { _, self, _ ->
                    PhpValue.PhpInt(nodeListData(self).size.toLong())
                },
                "rewind" to PhpMethodMeta("rewind", PhpVisibility.PUBLIC) { _, self, _ ->
                    if (self != null) self.writePropertyRaw("__cursor", PhpValue.PhpInt(0L))
                    PhpValue.PhpNull
                },
                "valid" to PhpMethodMeta("valid", PhpVisibility.PUBLIC) { _, self, _ ->
                    val c = self?.readPropertyRaw("__cursor")?.toPhpInt()?.toInt() ?: 0
                    PhpValue.PhpBool.of(c in nodeListData(self).indices)
                },
                "current" to PhpMethodMeta("current", PhpVisibility.PUBLIC) { ctx, self, _ ->
                    val c = self?.readPropertyRaw("__cursor")?.toPhpInt()?.toInt() ?: 0
                    val node = nodeListData(self).getOrNull(c)
                    if (node != null) wrapDomNode(ctx, node) else PhpValue.PhpNull
                },
                "key" to PhpMethodMeta("key", PhpVisibility.PUBLIC) { _, self, _ ->
                    PhpValue.PhpInt(self?.readPropertyRaw("__cursor")?.toPhpInt() ?: 0L)
                },
                "next" to PhpMethodMeta("next", PhpVisibility.PUBLIC) { _, self, _ ->
                    val c = self?.readPropertyRaw("__cursor")?.toPhpInt() ?: 0L
                    if (self != null) self.writePropertyRaw("__cursor", PhpValue.PhpInt(c + 1L))
                    PhpValue.PhpNull
                }
            )
        )
        registerClass(domNodeListMeta)

        domNamedNodeMapMeta = PhpClassMeta(
            name = "DOMNamedNodeMap",
            interfaces = listIfaces,
            ownMethods = linkedMapOf(
                "__get" to PhpMethodMeta("__get", PhpVisibility.PUBLIC) { _, self, args ->
                    val prop = args.getOrNull(0)?.get()?.toPhpString()
                    if (prop == "length") PhpValue.PhpInt(namedNodeMapData(self).size.toLong()) else PhpValue.PhpNull
                },
                "item" to PhpMethodMeta("item", PhpVisibility.PUBLIC) { ctx, self, args ->
                    val idx = args.getOrNull(0)?.get()?.toPhpInt()?.toInt() ?: -1
                    val attr = namedNodeMapData(self).getOrNull(idx)
                    if (attr != null) wrapDomNode(ctx, attr) else PhpValue.PhpNull
                },
                "getnameditem" to PhpMethodMeta("getNamedItem", PhpVisibility.PUBLIC) { ctx, self, args ->
                    val name = args.getOrNull(0)?.get()?.toPhpString(ctx) ?: ""
                    val attr = namedNodeMapData(self).firstOrNull { it.nodeName == name }
                    if (attr != null) wrapDomNode(ctx, attr) else PhpValue.PhpNull
                },
                "getnameditemns" to PhpMethodMeta("getNamedItemNS", PhpVisibility.PUBLIC) { ctx, self, args ->
                    val ns = args.getOrNull(0)?.get()?.takeIf { it !is PhpValue.PhpNull }?.toPhpString(ctx)?.ifEmpty { null }
                    val local = args.getOrNull(1)?.get()?.toPhpString(ctx) ?: ""
                    val attr = namedNodeMapData(self).firstOrNull { it.namespaceUri == ns && it.localName == local }
                    if (attr != null) wrapDomNode(ctx, attr) else PhpValue.PhpNull
                },
                "count" to PhpMethodMeta("count", PhpVisibility.PUBLIC) { _, self, _ ->
                    PhpValue.PhpInt(namedNodeMapData(self).size.toLong())
                },
                "rewind" to PhpMethodMeta("rewind", PhpVisibility.PUBLIC) { _, self, _ ->
                    if (self != null) self.writePropertyRaw("__cursor", PhpValue.PhpInt(0L))
                    PhpValue.PhpNull
                },
                "valid" to PhpMethodMeta("valid", PhpVisibility.PUBLIC) { _, self, _ ->
                    val c = self?.readPropertyRaw("__cursor")?.toPhpInt()?.toInt() ?: 0
                    PhpValue.PhpBool.of(c in namedNodeMapData(self).indices)
                },
                "current" to PhpMethodMeta("current", PhpVisibility.PUBLIC) { ctx, self, _ ->
                    val c = self?.readPropertyRaw("__cursor")?.toPhpInt()?.toInt() ?: 0
                    val attr = namedNodeMapData(self).getOrNull(c)
                    if (attr != null) wrapDomNode(ctx, attr) else PhpValue.PhpNull
                },
                "key" to PhpMethodMeta("key", PhpVisibility.PUBLIC) { _, self, _ ->
                    val c = self?.readPropertyRaw("__cursor")?.toPhpInt()?.toInt() ?: 0
                    val attr = namedNodeMapData(self).getOrNull(c)
                    if (attr != null) PhpValue.PhpString.fromString(attr.nodeName) else PhpValue.PhpNull
                },
                "next" to PhpMethodMeta("next", PhpVisibility.PUBLIC) { _, self, _ ->
                    val c = self?.readPropertyRaw("__cursor")?.toPhpInt() ?: 0L
                    if (self != null) self.writePropertyRaw("__cursor", PhpValue.PhpInt(c + 1L))
                    PhpValue.PhpNull
                }
            )
        )
        registerClass(domNamedNodeMapMeta)

        domNodeMeta = PhpClassMeta(
            name = "DOMNode",
            ownMethods = linkedMapOf(
                "__get" to PhpMethodMeta("__get", PhpVisibility.PUBLIC) { ctx, self, args ->
                    val node = self?.nativeData as? XmlNodeModel ?: return@PhpMethodMeta PhpValue.PhpNull
                    readDomNodeProperty(ctx, node, args.getOrNull(0)?.get()?.toPhpString(ctx) ?: "")
                },
                "__set" to PhpMethodMeta("__set", PhpVisibility.PUBLIC) { ctx, self, args ->
                    val node = self?.nativeData as? XmlNodeModel ?: return@PhpMethodMeta PhpValue.PhpNull
                    val prop = args.getOrNull(0)?.get()?.toPhpString(ctx) ?: ""
                    val valItem = args.getOrNull(1)?.get() ?: PhpValue.PhpNull
                    writeDomNodeProperty(ctx, node, prop, valItem)
                    PhpValue.PhpNull
                },
                "appendchild" to PhpMethodMeta("appendChild", PhpVisibility.PUBLIC) { ctx, self, args ->
                    val parent = self?.nativeData as? XmlNodeModel ?: return@PhpMethodMeta PhpValue.PhpBool.FALSE
                    val childObj = args.getOrNull(0)?.get() as? PhpValue.PhpObject ?: return@PhpMethodMeta PhpValue.PhpBool.FALSE
                    val child = childObj.nativeData as? XmlNodeModel ?: return@PhpMethodMeta PhpValue.PhpBool.FALSE
                    parent.appendChild(child)
                    childObj
                },
                "insertbefore" to PhpMethodMeta("insertBefore", PhpVisibility.PUBLIC) { _, self, args ->
                    val parent = self?.nativeData as? XmlNodeModel ?: return@PhpMethodMeta PhpValue.PhpBool.FALSE
                    val newObj = args.getOrNull(0)?.get() as? PhpValue.PhpObject ?: return@PhpMethodMeta PhpValue.PhpBool.FALSE
                    val newNode = newObj.nativeData as? XmlNodeModel ?: return@PhpMethodMeta PhpValue.PhpBool.FALSE
                    val refNode = (args.getOrNull(1)?.get() as? PhpValue.PhpObject)?.nativeData as? XmlNodeModel
                    parent.insertBefore(newNode, refNode)
                    newObj
                },
                "removechild" to PhpMethodMeta("removeChild", PhpVisibility.PUBLIC) { _, self, args ->
                    val parent = self?.nativeData as? XmlNodeModel ?: return@PhpMethodMeta PhpValue.PhpBool.FALSE
                    val childObj = args.getOrNull(0)?.get() as? PhpValue.PhpObject ?: return@PhpMethodMeta PhpValue.PhpBool.FALSE
                    val child = childObj.nativeData as? XmlNodeModel ?: return@PhpMethodMeta PhpValue.PhpBool.FALSE
                    parent.removeChild(child)
                    childObj
                },
                "replacechild" to PhpMethodMeta("replaceChild", PhpVisibility.PUBLIC) { _, self, args ->
                    val parent = self?.nativeData as? XmlNodeModel ?: return@PhpMethodMeta PhpValue.PhpBool.FALSE
                    val newObj = args.getOrNull(0)?.get() as? PhpValue.PhpObject ?: return@PhpMethodMeta PhpValue.PhpBool.FALSE
                    val oldObj = args.getOrNull(1)?.get() as? PhpValue.PhpObject ?: return@PhpMethodMeta PhpValue.PhpBool.FALSE
                    val newNode = newObj.nativeData as? XmlNodeModel ?: return@PhpMethodMeta PhpValue.PhpBool.FALSE
                    val oldNode = oldObj.nativeData as? XmlNodeModel ?: return@PhpMethodMeta PhpValue.PhpBool.FALSE
                    parent.replaceChild(newNode, oldNode)
                    oldObj
                },
                "clonenode" to PhpMethodMeta("cloneNode", PhpVisibility.PUBLIC) { ctx, self, args ->
                    val node = self?.nativeData as? XmlNodeModel ?: return@PhpMethodMeta PhpValue.PhpBool.FALSE
                    val deep = args.getOrNull(0)?.get()?.isTruthy() == true
                    wrapDomNode(ctx, node.cloneNode(deep))
                },
                "haschildnodes" to PhpMethodMeta("hasChildNodes", PhpVisibility.PUBLIC) { _, self, _ ->
                    val node = self?.nativeData as? XmlNodeModel ?: return@PhpMethodMeta PhpValue.PhpBool.FALSE
                    PhpValue.PhpBool.of(node.children.isNotEmpty())
                },
                "hasattributes" to PhpMethodMeta("hasAttributes", PhpVisibility.PUBLIC) { _, self, _ ->
                    val node = self?.nativeData as? XmlNodeModel ?: return@PhpMethodMeta PhpValue.PhpBool.FALSE
                    PhpValue.PhpBool.of(node.attributes.isNotEmpty())
                },
                "lookupnamespaceuri" to PhpMethodMeta("lookupNamespaceURI", PhpVisibility.PUBLIC) { ctx, self, args ->
                    val node = self?.nativeData as? XmlNodeModel ?: return@PhpMethodMeta PhpValue.PhpNull
                    val pfx = args.getOrNull(0)?.get()?.takeIf { it !is PhpValue.PhpNull }?.toPhpString(ctx)
                    val uri = node.lookupNamespaceUri(pfx)
                    if (uri != null) PhpValue.PhpString.fromString(uri) else PhpValue.PhpNull
                },
                "c14n" to PhpMethodMeta("C14N", PhpVisibility.PUBLIC) { _, self, _ ->
                    val node = self?.nativeData as? XmlNodeModel ?: return@PhpMethodMeta PhpValue.PhpBool.FALSE
                    PhpValue.PhpString.fromString(node.toXmlString(pretty = false, includeDeclaration = false))
                }
            )
        )
        registerClass(domNodeMeta)

        domElementMeta = PhpClassMeta(
            name = "DOMElement",
            parentClass = domNodeMeta,
            ownMethods = linkedMapOf(
                "__construct" to PhpMethodMeta("__construct", PhpVisibility.PUBLIC) { ctx, self, args ->
                    val name = (args.getOrNull(0)?.get() ?: PhpValue.PhpString.EMPTY).toPhpString(ctx)
                    val value = args.getOrNull(1)?.get()?.takeIf { it !is PhpValue.PhpNull }?.toPhpString(ctx)
                    val ns = args.getOrNull(2)?.get()?.takeIf { it !is PhpValue.PhpNull }?.toPhpString(ctx)
                    val colon = name.indexOf(':')
                    val pfx = if (colon > 0) name.substring(0, colon) else ""
                    val loc = if (colon >= 0) name.substring(colon + 1) else name
                    val el = XmlNodeModel(XmlNodeModel.ELEMENT_NODE, name, namespaceUri = ns, prefix = pfx, localName = loc)
                    if (value != null) el.setTextContent(value)
                    if (self != null) self.nativeData = el
                    PhpValue.PhpNull
                },
                "getattribute" to PhpMethodMeta("getAttribute", PhpVisibility.PUBLIC) { ctx, self, args ->
                    val el = self?.nativeData as? XmlNodeModel ?: return@PhpMethodMeta PhpValue.PhpString.EMPTY
                    PhpValue.PhpString.fromString(el.getAttribute((args.getOrNull(0)?.get() ?: PhpValue.PhpNull).toPhpString(ctx)))
                },
                "setattribute" to PhpMethodMeta("setAttribute", PhpVisibility.PUBLIC) { ctx, self, args ->
                    val el = self?.nativeData as? XmlNodeModel ?: return@PhpMethodMeta PhpValue.PhpBool.FALSE
                    val name = (args.getOrNull(0)?.get() ?: PhpValue.PhpNull).toPhpString(ctx)
                    val value = (args.getOrNull(1)?.get() ?: PhpValue.PhpString.EMPTY).toPhpString(ctx)
                    el.setAttribute(name, value)
                    val attrNode = XmlNodeModel(XmlNodeModel.ATTRIBUTE_NODE, name, nodeValue = value, ownerDocument = el.ownerDocument).also { it.parent = el }
                    wrapDomNode(ctx, attrNode)
                },
                "hasattribute" to PhpMethodMeta("hasAttribute", PhpVisibility.PUBLIC) { ctx, self, args ->
                    val el = self?.nativeData as? XmlNodeModel ?: return@PhpMethodMeta PhpValue.PhpBool.FALSE
                    PhpValue.PhpBool.of(el.hasAttribute((args.getOrNull(0)?.get() ?: PhpValue.PhpNull).toPhpString(ctx)))
                },
                "removeattribute" to PhpMethodMeta("removeAttribute", PhpVisibility.PUBLIC) { ctx, self, args ->
                    val el = self?.nativeData as? XmlNodeModel ?: return@PhpMethodMeta PhpValue.PhpBool.FALSE
                    PhpValue.PhpBool.of(el.removeAttribute((args.getOrNull(0)?.get() ?: PhpValue.PhpNull).toPhpString(ctx)))
                },
                "getattributens" to PhpMethodMeta("getAttributeNS", PhpVisibility.PUBLIC) { ctx, self, args ->
                    val el = self?.nativeData as? XmlNodeModel ?: return@PhpMethodMeta PhpValue.PhpString.EMPTY
                    val ns = args.getOrNull(0)?.get()?.takeIf { it !is PhpValue.PhpNull }?.toPhpString(ctx)
                    val loc = (args.getOrNull(1)?.get() ?: PhpValue.PhpNull).toPhpString(ctx)
                    PhpValue.PhpString.fromString(el.getAttributeNS(ns, loc))
                },
                "setattributens" to PhpMethodMeta("setAttributeNS", PhpVisibility.PUBLIC) { ctx, self, args ->
                    val el = self?.nativeData as? XmlNodeModel ?: return@PhpMethodMeta PhpValue.PhpNull
                    val ns = args.getOrNull(0)?.get()?.takeIf { it !is PhpValue.PhpNull }?.toPhpString(ctx)
                    val qName = (args.getOrNull(1)?.get() ?: PhpValue.PhpNull).toPhpString(ctx)
                    val value = (args.getOrNull(2)?.get() ?: PhpValue.PhpString.EMPTY).toPhpString(ctx)
                    el.setAttributeNS(ns, qName, value)
                    PhpValue.PhpNull
                },
                "hasattributens" to PhpMethodMeta("hasAttributeNS", PhpVisibility.PUBLIC) { ctx, self, args ->
                    val el = self?.nativeData as? XmlNodeModel ?: return@PhpMethodMeta PhpValue.PhpBool.FALSE
                    val ns = args.getOrNull(0)?.get()?.takeIf { it !is PhpValue.PhpNull }?.toPhpString(ctx)
                    val loc = (args.getOrNull(1)?.get() ?: PhpValue.PhpNull).toPhpString(ctx)
                    PhpValue.PhpBool.of(el.hasAttributeNS(ns, loc))
                },
                "getelementsbytagname" to PhpMethodMeta("getElementsByTagName", PhpVisibility.PUBLIC) { ctx, self, args ->
                    val el = self?.nativeData as? XmlNodeModel ?: return@PhpMethodMeta wrapNodeList(ctx, emptyList())
                    val name = (args.getOrNull(0)?.get() ?: PhpValue.PhpString.EMPTY).toPhpString(ctx)
                    wrapNodeList(ctx, el.getElementsByTagName(name))
                },
                "getelementsbytagnamens" to PhpMethodMeta("getElementsByTagNameNS", PhpVisibility.PUBLIC) { ctx, self, args ->
                    val el = self?.nativeData as? XmlNodeModel ?: return@PhpMethodMeta wrapNodeList(ctx, emptyList())
                    val ns = args.getOrNull(0)?.get()?.takeIf { it !is PhpValue.PhpNull }?.toPhpString(ctx)
                    val loc = (args.getOrNull(1)?.get() ?: PhpValue.PhpString.EMPTY).toPhpString(ctx)
                    wrapNodeList(ctx, el.getElementsByTagNameNS(ns, loc))
                },
                "setidattribute" to PhpMethodMeta("setIdAttribute", PhpVisibility.PUBLIC) { ctx, self, args ->
                    val el = self?.nativeData as? XmlNodeModel ?: return@PhpMethodMeta PhpValue.PhpNull
                    val name = (args.getOrNull(0)?.get() ?: PhpValue.PhpString.EMPTY).toPhpString(ctx)
                    val isId = args.getOrNull(1)?.get()?.isTruthy() == true
                    if (!el.setIdAttribute(name, isId)) {
                        ctx.triggerError("DOMElement::setIdAttribute(): Attribute '$name' not found", PhpError.E_WARNING)
                    }
                    PhpValue.PhpNull
                },
                "setidattributens" to PhpMethodMeta("setIdAttributeNS", PhpVisibility.PUBLIC) { ctx, self, args ->
                    val el = self?.nativeData as? XmlNodeModel ?: return@PhpMethodMeta PhpValue.PhpNull
                    val ns = args.getOrNull(0)?.get()?.takeIf { it !is PhpValue.PhpNull }?.toPhpString(ctx)
                    val localName = (args.getOrNull(1)?.get() ?: PhpValue.PhpString.EMPTY).toPhpString(ctx)
                    val isId = args.getOrNull(2)?.get()?.isTruthy() == true
                    if (!el.setIdAttributeNS(ns, localName, isId)) {
                        ctx.triggerError("DOMElement::setIdAttributeNS(): Attribute '$localName' not found", PhpError.E_WARNING)
                    }
                    PhpValue.PhpNull
                }
            )
        )
        registerClass(domElementMeta)

        domAttrMeta = PhpClassMeta(
            name = "DOMAttr",
            parentClass = domNodeMeta,
            ownMethods = linkedMapOf(
                "__construct" to PhpMethodMeta("__construct", PhpVisibility.PUBLIC) { ctx, self, args ->
                    val name = (args.getOrNull(0)?.get() ?: PhpValue.PhpString.EMPTY).toPhpString(ctx)
                    val value = args.getOrNull(1)?.get()?.takeIf { it !is PhpValue.PhpNull }?.toPhpString(ctx) ?: ""
                    if (self != null) self.nativeData = XmlNodeModel(XmlNodeModel.ATTRIBUTE_NODE, name, nodeValue = value)
                    PhpValue.PhpNull
                }
            )
        )
        registerClass(domAttrMeta)

        domTextMeta = PhpClassMeta(
            name = "DOMText",
            parentClass = domNodeMeta,
            ownMethods = linkedMapOf(
                "__construct" to PhpMethodMeta("__construct", PhpVisibility.PUBLIC) { ctx, self, args ->
                    val value = args.getOrNull(0)?.get()?.takeIf { it !is PhpValue.PhpNull }?.toPhpString(ctx) ?: ""
                    if (self != null) self.nativeData = XmlNodeModel(XmlNodeModel.TEXT_NODE, "#text", nodeValue = value)
                    PhpValue.PhpNull
                }
            )
        )
        registerClass(domTextMeta)

        domCommentMeta = PhpClassMeta(
            name = "DOMComment",
            parentClass = domNodeMeta,
            ownMethods = linkedMapOf(
                "__construct" to PhpMethodMeta("__construct", PhpVisibility.PUBLIC) { ctx, self, args ->
                    val value = args.getOrNull(0)?.get()?.takeIf { it !is PhpValue.PhpNull }?.toPhpString(ctx) ?: ""
                    if (self != null) self.nativeData = XmlNodeModel(XmlNodeModel.COMMENT_NODE, "#comment", nodeValue = value)
                    PhpValue.PhpNull
                }
            )
        )
        registerClass(domCommentMeta)

        domCdataMeta = PhpClassMeta(
            name = "DOMCdataSection",
            parentClass = domTextMeta,
            ownMethods = linkedMapOf(
                "__construct" to PhpMethodMeta("__construct", PhpVisibility.PUBLIC) { ctx, self, args ->
                    val value = args.getOrNull(0)?.get()?.takeIf { it !is PhpValue.PhpNull }?.toPhpString(ctx) ?: ""
                    if (self != null) self.nativeData = XmlNodeModel(XmlNodeModel.CDATA_SECTION_NODE, "#cdata-section", nodeValue = value)
                    PhpValue.PhpNull
                }
            )
        )
        registerClass(domCdataMeta)

        domPiMeta = PhpClassMeta(
            name = "DOMProcessingInstruction",
            parentClass = domNodeMeta,
            ownMethods = linkedMapOf(
                "__construct" to PhpMethodMeta("__construct", PhpVisibility.PUBLIC) { ctx, self, args ->
                    val name = (args.getOrNull(0)?.get() ?: PhpValue.PhpString.EMPTY).toPhpString(ctx)
                    val value = args.getOrNull(1)?.get()?.takeIf { it !is PhpValue.PhpNull }?.toPhpString(ctx) ?: ""
                    if (self != null) self.nativeData = XmlNodeModel(XmlNodeModel.PROCESSING_INSTRUCTION_NODE, name, nodeValue = value)
                    PhpValue.PhpNull
                }
            )
        )
        registerClass(domPiMeta)

        domFragMeta = PhpClassMeta(
            name = "DOMDocumentFragment",
            parentClass = domNodeMeta,
            ownMethods = linkedMapOf(
                "__construct" to PhpMethodMeta("__construct", PhpVisibility.PUBLIC) { _, self, _ ->
                    if (self != null) self.nativeData = XmlNodeModel(XmlNodeModel.DOCUMENT_FRAGMENT_NODE, "#document-fragment")
                    PhpValue.PhpNull
                },
                "appendxml" to PhpMethodMeta("appendXML", PhpVisibility.PUBLIC) { ctx, self, args ->
                    val frag = self?.nativeData as? XmlNodeModel ?: return@PhpMethodMeta PhpValue.PhpBool.FALSE
                    val xml = (args.getOrNull(0)?.get() ?: PhpValue.PhpString.EMPTY).toPhpString(ctx)
                    val parsed = Xml10Parser().parse("<__frag__>$xml</__frag__>")
                    val root = parsed.document?.documentElement() ?: return@PhpMethodMeta PhpValue.PhpBool.FALSE
                    for (c in root.children.toList()) {
                        c.parent = null
                        frag.appendChild(c)
                    }
                    PhpValue.PhpBool.TRUE
                }
            )
        )
        registerClass(domFragMeta)

        domDocumentMeta = PhpClassMeta(
            name = "DOMDocument",
            parentClass = domNodeMeta,
            ownMethods = linkedMapOf(
                "__construct" to PhpMethodMeta("__construct", PhpVisibility.PUBLIC) { ctx, self, args ->
                    val version = args.getOrNull(0)?.get()?.takeIf { it !is PhpValue.PhpNull }?.toPhpString(ctx) ?: "1.0"
                    val encoding = args.getOrNull(1)?.get()?.takeIf { it !is PhpValue.PhpNull }?.toPhpString(ctx) ?: "UTF-8"
                    if (self != null) self.nativeData = XmlNodeModel.createDocument(version, encoding)
                    PhpValue.PhpNull
                },
                "loadxml" to PhpMethodMeta("loadXML", PhpVisibility.PUBLIC) { ctx, self, args ->
                    val doc = self?.nativeData as? XmlNodeModel ?: return@PhpMethodMeta PhpValue.PhpBool.FALSE
                    val source = (args.getOrNull(0)?.get() ?: PhpValue.PhpString.EMPTY).toPhpString(ctx)
                    val opts = args.getOrNull(1)?.get()?.toPhpInt()?.toInt() ?: 0
                    val parsed = parseXmlWithLibXml(ctx, source, opts, "") ?: return@PhpMethodMeta PhpValue.PhpBool.FALSE
                    replaceDocumentContents(doc, parsed)
                    PhpValue.PhpBool.TRUE
                },
                "load" to PhpMethodMeta("load", PhpVisibility.PUBLIC) { ctx, self, args ->
                    val doc = self?.nativeData as? XmlNodeModel ?: return@PhpMethodMeta PhpValue.PhpBool.FALSE
                    val path = (args.getOrNull(0)?.get() ?: PhpValue.PhpString.EMPTY).toPhpString(ctx)
                    val opts = args.getOrNull(1)?.get()?.toPhpInt()?.toInt() ?: 0
                    val source = try {
                        KNodeFs.readFileSync(ctx.resolveFilePath(path)).toByteArray().decodeToString()
                    } catch (t: Throwable) {
                        if (t is CancellationException || t is Error || t is PhpExitSignal) throw t
                        ctx.triggerError("DOMDocument::load($path): ${t.message}", PhpError.E_WARNING)
                        return@PhpMethodMeta PhpValue.PhpBool.FALSE
                    }
                    val parsed = parseXmlWithLibXml(ctx, source, opts, path) ?: return@PhpMethodMeta PhpValue.PhpBool.FALSE
                    replaceDocumentContents(doc, parsed)
                    PhpValue.PhpBool.TRUE
                },
                "loadhtml" to PhpMethodMeta("loadHTML", PhpVisibility.PUBLIC) { ctx, self, args ->
                    val doc = self?.nativeData as? XmlNodeModel ?: return@PhpMethodMeta PhpValue.PhpBool.FALSE
                    val html = (args.getOrNull(0)?.get() ?: PhpValue.PhpString.EMPTY).toPhpString(ctx)
                    val parsedDom = DomHandler.parseDocument(
                        html,
                        HtmlParserOptions(xmlMode = false, decodeEntities = true)
                    )
                    val converted = XmlNodeModel.fromHtmlDomDocument(parsedDom)
                    replaceDocumentContents(doc, converted)
                    PhpValue.PhpBool.TRUE
                },
                "loadhtmlfile" to PhpMethodMeta("loadHTMLFile", PhpVisibility.PUBLIC) { ctx, self, args ->
                    val doc = self?.nativeData as? XmlNodeModel ?: return@PhpMethodMeta PhpValue.PhpBool.FALSE
                    val path = (args.getOrNull(0)?.get() ?: PhpValue.PhpString.EMPTY).toPhpString(ctx)
                    val html = try {
                        KNodeFs.readFileSync(ctx.resolveFilePath(path)).toByteArray().decodeToString()
                    } catch (t: Throwable) {
                        if (t is CancellationException || t is Error || t is PhpExitSignal) throw t
                        return@PhpMethodMeta PhpValue.PhpBool.FALSE
                    }
                    val parsedDom = DomHandler.parseDocument(html, HtmlParserOptions(xmlMode = false, decodeEntities = true))
                    replaceDocumentContents(doc, XmlNodeModel.fromHtmlDomDocument(parsedDom))
                    PhpValue.PhpBool.TRUE
                },
                "savexml" to PhpMethodMeta("saveXML", PhpVisibility.PUBLIC) { _, self, args ->
                    val doc = self?.nativeData as? XmlNodeModel ?: return@PhpMethodMeta PhpValue.PhpBool.FALSE
                    val target = (args.getOrNull(0)?.get() as? PhpValue.PhpObject)?.nativeData as? XmlNodeModel
                    val xml = if (target != null) {
                        target.toXmlString(pretty = doc.formatOutput, includeDeclaration = false)
                    } else {
                        doc.toXmlString(pretty = doc.formatOutput, includeDeclaration = true)
                    }
                    PhpValue.PhpString.fromString(xml)
                },
                "save" to PhpMethodMeta("save", PhpVisibility.PUBLIC) { ctx, self, args ->
                    val doc = self?.nativeData as? XmlNodeModel ?: return@PhpMethodMeta PhpValue.PhpBool.FALSE
                    val path = (args.getOrNull(0)?.get() ?: PhpValue.PhpString.EMPTY).toPhpString(ctx)
                    val bytes = doc.toXmlString(pretty = doc.formatOutput, includeDeclaration = true).encodeToByteArray()
                    KNodeFs.writeFileSync(ctx.resolveFilePath(path), KNodeBuffer.wrap(bytes), 0b110100100)
                    PhpValue.PhpInt(bytes.size.toLong())
                },
                "savehtml" to PhpMethodMeta("saveHTML", PhpVisibility.PUBLIC) { _, self, args ->
                    val doc = self?.nativeData as? XmlNodeModel ?: return@PhpMethodMeta PhpValue.PhpBool.FALSE
                    val target = (args.getOrNull(0)?.get() as? PhpValue.PhpObject)?.nativeData as? XmlNodeModel
                    PhpValue.PhpString.fromString((target ?: doc).toHtmlString())
                },
                "savehtmlfile" to PhpMethodMeta("saveHTMLFile", PhpVisibility.PUBLIC) { ctx, self, args ->
                    val doc = self?.nativeData as? XmlNodeModel ?: return@PhpMethodMeta PhpValue.PhpBool.FALSE
                    val path = (args.getOrNull(0)?.get() ?: PhpValue.PhpString.EMPTY).toPhpString(ctx)
                    val bytes = doc.toHtmlString().encodeToByteArray()
                    KNodeFs.writeFileSync(ctx.resolveFilePath(path), KNodeBuffer.wrap(bytes), 0b110100100)
                    PhpValue.PhpInt(bytes.size.toLong())
                },
                "createelement" to PhpMethodMeta("createElement", PhpVisibility.PUBLIC) { ctx, self, args ->
                    val doc = self?.nativeData as? XmlNodeModel
                    val name = (args.getOrNull(0)?.get() ?: PhpValue.PhpString.EMPTY).toPhpString(ctx)
                    val value = args.getOrNull(1)?.get()?.takeIf { it !is PhpValue.PhpNull }?.toPhpString(ctx)
                    val el = XmlNodeModel(XmlNodeModel.ELEMENT_NODE, name, ownerDocument = doc)
                    if (value != null) el.setTextContent(value)
                    wrapDomNode(ctx, el)
                },
                "createelementns" to PhpMethodMeta("createElementNS", PhpVisibility.PUBLIC) { ctx, self, args ->
                    val doc = self?.nativeData as? XmlNodeModel
                    val ns = args.getOrNull(0)?.get()?.takeIf { it !is PhpValue.PhpNull }?.toPhpString(ctx)
                    val qName = (args.getOrNull(1)?.get() ?: PhpValue.PhpString.EMPTY).toPhpString(ctx)
                    val value = args.getOrNull(2)?.get()?.takeIf { it !is PhpValue.PhpNull }?.toPhpString(ctx)
                    val colon = qName.indexOf(':')
                    val pfx = if (colon > 0) qName.substring(0, colon) else ""
                    val loc = if (colon >= 0) qName.substring(colon + 1) else qName
                    val el = XmlNodeModel(XmlNodeModel.ELEMENT_NODE, qName, namespaceUri = ns, prefix = pfx, localName = loc, ownerDocument = doc)
                    if (!ns.isNullOrEmpty()) {
                        val xmlnsAttr = if (pfx.isEmpty()) "xmlns" else "xmlns:$pfx"
                        el.setAttribute(xmlnsAttr, ns)
                    }
                    if (value != null) el.setTextContent(value)
                    wrapDomNode(ctx, el)
                },
                "createtextnode" to PhpMethodMeta("createTextNode", PhpVisibility.PUBLIC) { ctx, self, args ->
                    val doc = self?.nativeData as? XmlNodeModel
                    val data = (args.getOrNull(0)?.get() ?: PhpValue.PhpString.EMPTY).toPhpString(ctx)
                    wrapDomNode(ctx, XmlNodeModel(XmlNodeModel.TEXT_NODE, "#text", nodeValue = data, ownerDocument = doc))
                },
                "createcomment" to PhpMethodMeta("createComment", PhpVisibility.PUBLIC) { ctx, self, args ->
                    val doc = self?.nativeData as? XmlNodeModel
                    val data = (args.getOrNull(0)?.get() ?: PhpValue.PhpString.EMPTY).toPhpString(ctx)
                    wrapDomNode(ctx, XmlNodeModel(XmlNodeModel.COMMENT_NODE, "#comment", nodeValue = data, ownerDocument = doc))
                },
                "createcdatasection" to PhpMethodMeta("createCDATASection", PhpVisibility.PUBLIC) { ctx, self, args ->
                    val doc = self?.nativeData as? XmlNodeModel
                    val data = (args.getOrNull(0)?.get() ?: PhpValue.PhpString.EMPTY).toPhpString(ctx)
                    wrapDomNode(ctx, XmlNodeModel(XmlNodeModel.CDATA_SECTION_NODE, "#cdata-section", nodeValue = data, ownerDocument = doc))
                },
                "createdocumentfragment" to PhpMethodMeta("createDocumentFragment", PhpVisibility.PUBLIC) { ctx, self, _ ->
                    val doc = self?.nativeData as? XmlNodeModel
                    wrapDomNode(ctx, XmlNodeModel(XmlNodeModel.DOCUMENT_FRAGMENT_NODE, "#document-fragment", ownerDocument = doc))
                },
                "createattribute" to PhpMethodMeta("createAttribute", PhpVisibility.PUBLIC) { ctx, self, args ->
                    val doc = self?.nativeData as? XmlNodeModel
                    val name = (args.getOrNull(0)?.get() ?: PhpValue.PhpString.EMPTY).toPhpString(ctx)
                    wrapDomNode(ctx, XmlNodeModel(XmlNodeModel.ATTRIBUTE_NODE, name, nodeValue = "", ownerDocument = doc))
                },
                "createprocessinginstruction" to PhpMethodMeta("createProcessingInstruction", PhpVisibility.PUBLIC) { ctx, self, args ->
                    val doc = self?.nativeData as? XmlNodeModel
                    val target = (args.getOrNull(0)?.get() ?: PhpValue.PhpString.EMPTY).toPhpString(ctx)
                    val data = args.getOrNull(1)?.get()?.takeIf { it !is PhpValue.PhpNull }?.toPhpString(ctx) ?: ""
                    wrapDomNode(ctx, XmlNodeModel(XmlNodeModel.PROCESSING_INSTRUCTION_NODE, target, nodeValue = data, ownerDocument = doc))
                },
                "getelementsbytagname" to PhpMethodMeta("getElementsByTagName", PhpVisibility.PUBLIC) { ctx, self, args ->
                    val doc = self?.nativeData as? XmlNodeModel ?: return@PhpMethodMeta wrapNodeList(ctx, emptyList())
                    val name = (args.getOrNull(0)?.get() ?: PhpValue.PhpString.EMPTY).toPhpString(ctx)
                    wrapNodeList(ctx, doc.getElementsByTagName(name))
                },
                "getelementsbytagnamens" to PhpMethodMeta("getElementsByTagNameNS", PhpVisibility.PUBLIC) { ctx, self, args ->
                    val doc = self?.nativeData as? XmlNodeModel ?: return@PhpMethodMeta wrapNodeList(ctx, emptyList())
                    val ns = args.getOrNull(0)?.get()?.takeIf { it !is PhpValue.PhpNull }?.toPhpString(ctx)
                    val loc = (args.getOrNull(1)?.get() ?: PhpValue.PhpString.EMPTY).toPhpString(ctx)
                    wrapNodeList(ctx, doc.getElementsByTagNameNS(ns, loc))
                },
                "getelementbyid" to PhpMethodMeta("getElementById", PhpVisibility.PUBLIC) { ctx, self, args ->
                    val doc = self?.nativeData as? XmlNodeModel ?: return@PhpMethodMeta PhpValue.PhpNull
                    val id = (args.getOrNull(0)?.get() ?: PhpValue.PhpString.EMPTY).toPhpString(ctx)
                    val match = doc.getElementById(id)
                    if (match != null) wrapDomNode(ctx, match) else PhpValue.PhpNull
                },
                "importnode" to PhpMethodMeta("importNode", PhpVisibility.PUBLIC) { ctx, self, args ->
                    val doc = self?.nativeData as? XmlNodeModel ?: return@PhpMethodMeta PhpValue.PhpBool.FALSE
                    val src = (args.getOrNull(0)?.get() as? PhpValue.PhpObject)?.nativeData as? XmlNodeModel
                        ?: return@PhpMethodMeta PhpValue.PhpBool.FALSE
                    val deep = args.getOrNull(1)?.get()?.isTruthy() == true
                    wrapDomNode(ctx, src.cloneNode(deep, doc))
                }
            )
        )
        registerClass(domDocumentMeta)

        domXPathMeta = PhpClassMeta(
            name = "DOMXPath",
            ownMethods = linkedMapOf(
                "__construct" to PhpMethodMeta("__construct", PhpVisibility.PUBLIC) { _, self, args ->
                    val docObj = args.getOrNull(0)?.get() as? PhpValue.PhpObject
                    val doc = docObj?.nativeData as? XmlNodeModel
                        ?: throw IllegalArgumentException("DOMXPath::__construct(): Argument #1 must be DOMDocument")
                    if (self != null) {
                        self.nativeData = doc
                        self.writePropertyRaw("__namespaces", PhpValue.PhpArray())
                    }
                    PhpValue.PhpNull
                },
                "registernamespace" to PhpMethodMeta("registerNamespace", PhpVisibility.PUBLIC) { ctx, self, args ->
                    val pfx = (args.getOrNull(0)?.get() ?: PhpValue.PhpString.EMPTY).toPhpString(ctx)
                    val uri = (args.getOrNull(1)?.get() ?: PhpValue.PhpString.EMPTY).toPhpString(ctx)
                    val nsArr = (self?.readPropertyRaw("__namespaces") as? PhpValue.PhpArray) ?: PhpValue.PhpArray().also {
                        self?.writePropertyRaw("__namespaces", it)
                    }
                    nsArr[pfx] = PhpValue.PhpString.fromString(uri)
                    PhpValue.PhpBool.TRUE
                },
                "query" to PhpMethodMeta("query", PhpVisibility.PUBLIC) { ctx, self, args ->
                    val doc = self?.nativeData as? XmlNodeModel ?: return@PhpMethodMeta PhpValue.PhpBool.FALSE
                    val expr = (args.getOrNull(0)?.get() ?: PhpValue.PhpString.EMPTY).toPhpString(ctx)
                    val contextNode = (args.getOrNull(1)?.get() as? PhpValue.PhpObject)?.nativeData as? XmlNodeModel ?: doc
                    val nsMap = extractXPathNamespaces(self, contextNode)
                    val nodes = XPath10Evaluator(nsMap).evaluateNodes(expr, contextNode)
                    wrapNodeList(ctx, nodes)
                },
                "evaluate" to PhpMethodMeta("evaluate", PhpVisibility.PUBLIC) { ctx, self, args ->
                    val doc = self?.nativeData as? XmlNodeModel ?: return@PhpMethodMeta PhpValue.PhpBool.FALSE
                    val expr = (args.getOrNull(0)?.get() ?: PhpValue.PhpString.EMPTY).toPhpString(ctx)
                    val contextNode = (args.getOrNull(1)?.get() as? PhpValue.PhpObject)?.nativeData as? XmlNodeModel ?: doc
                    val nsMap = extractXPathNamespaces(self, contextNode)
                    when (val res = XPath10Evaluator(nsMap).evaluate(expr, contextNode)) {
                        is XPath10Evaluator.XPathValue.NodeSet -> wrapNodeList(ctx, res.nodes)
                        is XPath10Evaluator.XPathValue.Bool -> PhpValue.PhpBool.of(res.value)
                        is XPath10Evaluator.XPathValue.Num -> PhpValue.PhpFloat(res.value)
                        is XPath10Evaluator.XPathValue.Str -> PhpValue.PhpString.fromString(res.value)
                    }
                }
            )
        )
        registerClass(domXPathMeta)
    }

    private fun registerSimpleXmlClasses(engine: PhpEngine) {
        val traversable = engine.interfaces["traversable"]
        val iterator = engine.interfaces["iterator"]
        val countable = engine.interfaces["countable"]
        val stringable = engine.interfaces["stringable"]

        simpleXmlMeta = PhpClassMeta(
            name = "SimpleXMLElement",
            interfaces = listOfNotNull(traversable, countable, stringable),
            ownMethods = linkedMapOf(
                "__construct" to PhpMethodMeta("__construct", PhpVisibility.PUBLIC) { ctx, self, args ->
                    val data = (args.getOrNull(0)?.get() ?: PhpValue.PhpString.EMPTY).toPhpString(ctx)
                    val opts = args.getOrNull(1)?.get()?.toPhpInt()?.toInt() ?: 0
                    val isUrl = args.getOrNull(2)?.get()?.isTruthy() == true
                    val xmlText = if (isUrl) {
                        KNodeFs.readFileSync(ctx.resolveFilePath(data)).toByteArray().decodeToString()
                    } else {
                        data
                    }
                    val doc = parseXmlWithLibXml(ctx, xmlText, opts, if (isUrl) data else "")
                        ?: throw PhpException("String could not be parsed as XML")
                    val root = doc.documentElement() ?: throw PhpException("String could not be parsed as XML")
                    if (self != null) self.nativeData = XmlSimpleXmlState(root)
                    PhpValue.PhpNull
                },
                "getname" to PhpMethodMeta("getName", PhpVisibility.PUBLIC) { _, self, _ ->
                    PhpValue.PhpString.fromString(simpleXmlState(self).node.localName)
                },
                "asxml" to PhpMethodMeta("asXML", PhpVisibility.PUBLIC) { ctx, self, args ->
                    val st = simpleXmlState(self)
                    val node = st.node
                    val xml = if (node.parent?.nodeType == XmlNodeModel.DOCUMENT_NODE) {
                        node.rootDocument().toXmlString(pretty = false, includeDeclaration = true)
                    } else {
                        node.toXmlString(pretty = false, includeDeclaration = false)
                    }
                    val filename = args.getOrNull(0)?.get()?.takeIf { it !is PhpValue.PhpNull }?.toPhpString(ctx)
                    if (filename != null) {
                        KNodeFs.writeFileSync(ctx.resolveFilePath(filename), KNodeBuffer.wrap(xml.encodeToByteArray()), 0b110100100)
                        PhpValue.PhpBool.TRUE
                    } else {
                        PhpValue.PhpString.fromString(xml)
                    }
                },
                "savexml" to PhpMethodMeta("saveXML", PhpVisibility.PUBLIC) { ctx, self, args ->
                    simpleXmlMeta.methods["asxml"]!!.invoker!!.invoke(ctx, self, args)
                },
                "children" to PhpMethodMeta("children", PhpVisibility.PUBLIC) { ctx, self, args ->
                    val st = simpleXmlState(self)
                    val ns = args.getOrNull(0)?.get()?.takeIf { it !is PhpValue.PhpNull }?.toPhpString(ctx)
                    val isPrefix = args.getOrNull(1)?.get()?.isTruthy() == true
                    val matches = st.elementChildren(ns, isPrefix)
                    val arr = PhpValue.PhpArray()
                    for (m in matches) {
                        val wrapped = wrapSimpleXml(ctx, m, st.namespaces)
                        val existing = arr.get(m.localName)
                        if (existing == null) {
                            arr[m.localName] = wrapped
                        } else if (existing is PhpValue.PhpArray) {
                            existing.append(wrapped)
                        } else {
                            arr[m.localName] = PhpValue.PhpArray.listOf(existing, wrapped)
                        }
                    }
                    arr
                },
                "attributes" to PhpMethodMeta("attributes", PhpVisibility.PUBLIC) { ctx, self, args ->
                    val st = simpleXmlState(self)
                    val ns = args.getOrNull(0)?.get()?.takeIf { it !is PhpValue.PhpNull }?.toPhpString(ctx)
                    val isPrefix = args.getOrNull(1)?.get()?.isTruthy() == true
                    val arr = PhpValue.PhpArray()
                    for (attr in st.node.attributes.values) {
                        if (attr.name == "xmlns" || attr.prefix == "xmlns") continue
                        val nsOk = when {
                            ns.isNullOrEmpty() -> attr.namespaceUri == null
                            isPrefix -> attr.prefix == ns
                            else -> attr.namespaceUri == ns
                        }
                        if (nsOk) {
                            arr[attr.localName] = PhpValue.PhpString.fromString(attr.value)
                        }
                    }
                    arr
                },
                "addchild" to PhpMethodMeta("addChild", PhpVisibility.PUBLIC) { ctx, self, args ->
                    val st = simpleXmlState(self)
                    val name = (args.getOrNull(0)?.get() ?: PhpValue.PhpString.EMPTY).toPhpString(ctx)
                    val value = args.getOrNull(1)?.get()?.takeIf { it !is PhpValue.PhpNull }?.toPhpString(ctx)
                    val ns = args.getOrNull(2)?.get()?.takeIf { it !is PhpValue.PhpNull }?.toPhpString(ctx)
                    val colon = name.indexOf(':')
                    val pfx = if (colon > 0) name.substring(0, colon) else ""
                    val loc = if (colon >= 0) name.substring(colon + 1) else name
                    val child = XmlNodeModel(
                        nodeType = XmlNodeModel.ELEMENT_NODE,
                        nodeName = name,
                        namespaceUri = ns,
                        prefix = pfx,
                        localName = loc,
                        ownerDocument = st.node.rootDocument()
                    )
                    if (value != null) child.setTextContent(value)
                    st.node.appendChild(child)
                    wrapSimpleXml(ctx, child, st.namespaces)
                },
                "addattribute" to PhpMethodMeta("addAttribute", PhpVisibility.PUBLIC) { ctx, self, args ->
                    val st = simpleXmlState(self)
                    val name = (args.getOrNull(0)?.get() ?: PhpValue.PhpString.EMPTY).toPhpString(ctx)
                    val value = args.getOrNull(1)?.get()?.takeIf { it !is PhpValue.PhpNull }?.toPhpString(ctx) ?: ""
                    val ns = args.getOrNull(2)?.get()?.takeIf { it !is PhpValue.PhpNull }?.toPhpString(ctx)
                    if (ns != null) st.node.setAttributeNS(ns, name, value) else st.node.setAttribute(name, value)
                    PhpValue.PhpNull
                },
                "registerxpathnamespace" to PhpMethodMeta("registerXPathNamespace", PhpVisibility.PUBLIC) { ctx, self, args ->
                    val st = simpleXmlState(self)
                    val pfx = (args.getOrNull(0)?.get() ?: PhpValue.PhpString.EMPTY).toPhpString(ctx)
                    val ns = (args.getOrNull(1)?.get() ?: PhpValue.PhpString.EMPTY).toPhpString(ctx)
                    st.namespaces[pfx] = ns
                    PhpValue.PhpBool.TRUE
                },
                "xpath" to PhpMethodMeta("xpath", PhpVisibility.PUBLIC) { ctx, self, args ->
                    val st = simpleXmlState(self)
                    val expr = (args.getOrNull(0)?.get() ?: PhpValue.PhpString.EMPTY).toPhpString(ctx)
                    val nsMap = LinkedHashMap(st.node.rootDocument().documentElement()?.collectDeclaredNamespaces(true) ?: emptyMap())
                    nsMap.putAll(st.node.collectDeclaredNamespaces(true))
                    nsMap.putAll(st.namespaces)
                    val nodes = XPath10Evaluator(nsMap).evaluateNodes(expr, st.node)
                    PhpValue.PhpArray().apply {
                        for (n in nodes) append(wrapSimpleXml(ctx, n, st.namespaces))
                    }
                },
                "getnamespaces" to PhpMethodMeta("getNamespaces", PhpVisibility.PUBLIC) { _, self, args ->
                    val st = simpleXmlState(self)
                    val recursive = args.getOrNull(0)?.get()?.isTruthy() == true
                    val map = st.node.collectDeclaredNamespaces(recursive)
                    PhpValue.PhpArray().apply {
                        for ((k, v) in map) set(k, PhpValue.PhpString.fromString(v))
                    }
                },
                "getdocnamespaces" to PhpMethodMeta("getDocNamespaces", PhpVisibility.PUBLIC) { _, self, args ->
                    val st = simpleXmlState(self)
                    val recursive = args.getOrNull(0)?.get()?.isTruthy() == true
                    val root = st.node.rootDocument().documentElement() ?: st.node
                    val map = root.collectDeclaredNamespaces(recursive)
                    PhpValue.PhpArray().apply {
                        for ((k, v) in map) set(k, PhpValue.PhpString.fromString(v))
                    }
                },
                "count" to PhpMethodMeta("count", PhpVisibility.PUBLIC) { _, self, _ ->
                    PhpValue.PhpInt(simpleXmlState(self).elementChildren().size.toLong())
                },
                "__get" to PhpMethodMeta("__get", PhpVisibility.PUBLIC) { ctx, self, args ->
                    val st = simpleXmlState(self)
                    val prop = (args.getOrNull(0)?.get() ?: PhpValue.PhpNull).toPhpString(ctx)
                    val matches = st.elementChildren().filter { it.localName == prop || it.nodeName == prop }
                    when {
                        matches.isEmpty() -> PhpValue.PhpNull
                        matches.size == 1 -> wrapSimpleXml(ctx, matches[0], st.namespaces)
                        else -> PhpValue.PhpArray().apply {
                            for (m in matches) append(wrapSimpleXml(ctx, m, st.namespaces))
                        }
                    }
                },
                "__set" to PhpMethodMeta("__set", PhpVisibility.PUBLIC) { ctx, self, args ->
                    val st = simpleXmlState(self)
                    val prop = (args.getOrNull(0)?.get() ?: PhpValue.PhpNull).toPhpString(ctx)
                    val value = (args.getOrNull(1)?.get() ?: PhpValue.PhpNull).toPhpString(ctx)
                    val existing = st.elementChildren().firstOrNull { it.localName == prop || it.nodeName == prop }
                    if (existing != null) {
                        existing.setTextContent(value)
                    } else {
                        val child = XmlNodeModel(XmlNodeModel.ELEMENT_NODE, prop, ownerDocument = st.node.rootDocument())
                        child.setTextContent(value)
                        st.node.appendChild(child)
                    }
                    PhpValue.PhpNull
                },
                "__isset" to PhpMethodMeta("__isset", PhpVisibility.PUBLIC) { ctx, self, args ->
                    val st = simpleXmlState(self)
                    val prop = (args.getOrNull(0)?.get() ?: PhpValue.PhpNull).toPhpString(ctx)
                    PhpValue.PhpBool.of(st.elementChildren().any { it.localName == prop || it.nodeName == prop })
                },
                "__tostring" to PhpMethodMeta("__toString", PhpVisibility.PUBLIC) { _, self, _ ->
                    val node = simpleXmlState(self).node
                    if (node.nodeType == XmlNodeModel.ATTRIBUTE_NODE) {
                        PhpValue.PhpString.fromString(node.nodeValue ?: "")
                    } else {
                        val directText = node.children.filter {
                            it.nodeType == XmlNodeModel.TEXT_NODE || it.nodeType == XmlNodeModel.CDATA_SECTION_NODE
                        }.joinToString("") { it.nodeValue ?: "" }
                        PhpValue.PhpString.fromString(directText)
                    }
                }
            )
        )
        registerClass(simpleXmlMeta)

        simpleXmlIterMeta = PhpClassMeta(
            name = "SimpleXMLIterator",
            parentClass = simpleXmlMeta,
            interfaces = listOfNotNull(iterator),
            ownMethods = linkedMapOf(
                "rewind" to PhpMethodMeta("rewind", PhpVisibility.PUBLIC) { _, self, _ ->
                    simpleXmlState(self).rewind()
                    PhpValue.PhpNull
                },
                "valid" to PhpMethodMeta("valid", PhpVisibility.PUBLIC) { _, self, _ ->
                    PhpValue.PhpBool.of(simpleXmlState(self).valid())
                },
                "current" to PhpMethodMeta("current", PhpVisibility.PUBLIC) { ctx, self, _ ->
                    val st = simpleXmlState(self)
                    val cur = st.currentNode() ?: return@PhpMethodMeta PhpValue.PhpNull
                    wrapSimpleXml(ctx, cur, st.namespaces, isIterator = true)
                },
                "key" to PhpMethodMeta("key", PhpVisibility.PUBLIC) { _, self, _ ->
                    PhpValue.PhpString.fromString(simpleXmlState(self).currentKey())
                },
                "next" to PhpMethodMeta("next", PhpVisibility.PUBLIC) { _, self, _ ->
                    simpleXmlState(self).next()
                    PhpValue.PhpNull
                },
                "haschildren" to PhpMethodMeta("hasChildren", PhpVisibility.PUBLIC) { _, self, _ ->
                    val cur = simpleXmlState(self).currentNode() ?: return@PhpMethodMeta PhpValue.PhpBool.FALSE
                    PhpValue.PhpBool.of(cur.children.any { it.nodeType == XmlNodeModel.ELEMENT_NODE })
                },
                "getchildren" to PhpMethodMeta("getChildren", PhpVisibility.PUBLIC) { ctx, self, _ ->
                    val st = simpleXmlState(self)
                    val cur = st.currentNode() ?: return@PhpMethodMeta PhpValue.PhpNull
                    wrapSimpleXml(ctx, cur, st.namespaces, isIterator = true)
                }
            )
        )
        registerClass(simpleXmlIterMeta)
    }

    private fun registerSaxAndLibXmlClasses(engine: PhpEngine) {
        libxmlErrorMeta = PhpClassMeta(
            name = "LibXMLError",
            ownProperties = linkedMapOf(
                "level" to PhpPropertyMeta("level", PhpVisibility.PUBLIC, defaultValue = PhpValue.PhpInt(0L)),
                "code" to PhpPropertyMeta("code", PhpVisibility.PUBLIC, defaultValue = PhpValue.PhpInt(0L)),
                "column" to PhpPropertyMeta("column", PhpVisibility.PUBLIC, defaultValue = PhpValue.PhpInt(0L)),
                "message" to PhpPropertyMeta("message", PhpVisibility.PUBLIC, defaultValue = PhpValue.PhpString.EMPTY),
                "file" to PhpPropertyMeta("file", PhpVisibility.PUBLIC, defaultValue = PhpValue.PhpString.EMPTY),
                "line" to PhpPropertyMeta("line", PhpVisibility.PUBLIC, defaultValue = PhpValue.PhpInt(0L))
            )
        )
        registerClass(libxmlErrorMeta)

        xmlParserMeta = PhpClassMeta(name = "XMLParser")
        registerClass(xmlParserMeta)
    }

    private fun registerProceduralFunctions() {
        registerFunction("simplexml_load_string", PhpFunction("simplexml_load_string") { ctx, args ->
                val data = (args.getOrNull(0)?.get() ?: PhpValue.PhpString.EMPTY).toPhpString(ctx)
                val className = args.getOrNull(1)?.get()?.takeIf { it !is PhpValue.PhpNull }?.toPhpString(ctx) ?: "SimpleXMLElement"
                val opts = args.getOrNull(2)?.get()?.toPhpInt()?.toInt() ?: 0
                val doc = parseXmlWithLibXml(ctx, data, opts, "") ?: return@PhpFunction PhpValue.PhpBool.FALSE
                val root = doc.documentElement() ?: return@PhpFunction PhpValue.PhpBool.FALSE
                val isIter = className == "SimpleXMLIterator" ||
                    className == "simplexmliterator" ||
                    com.nexustools.kphp.runtime.PhpIdentifiers.normalizeRegistryName(className) == "simplexmliterator"
                wrapSimpleXml(ctx, root, LinkedHashMap(), isIterator = isIter)
            }
        )

        registerFunction("simplexml_load_file", PhpFunction("simplexml_load_file") { ctx, args ->
                val path = (args.getOrNull(0)?.get() ?: PhpValue.PhpString.EMPTY).toPhpString(ctx)
                val className = args.getOrNull(1)?.get()?.takeIf { it !is PhpValue.PhpNull }?.toPhpString(ctx) ?: "SimpleXMLElement"
                val opts = args.getOrNull(2)?.get()?.toPhpInt()?.toInt() ?: 0
                val xml = try {
                    KNodeFs.readFileSync(ctx.resolveFilePath(path)).toByteArray().decodeToString()
                } catch (t: Throwable) {
                    if (t is CancellationException || t is Error || t is PhpExitSignal) throw t
                    return@PhpFunction PhpValue.PhpBool.FALSE
                }
                val doc = parseXmlWithLibXml(ctx, xml, opts, path) ?: return@PhpFunction PhpValue.PhpBool.FALSE
                val root = doc.documentElement() ?: return@PhpFunction PhpValue.PhpBool.FALSE
                val isIter = className == "SimpleXMLIterator" ||
                    className == "simplexmliterator" ||
                    com.nexustools.kphp.runtime.PhpIdentifiers.normalizeRegistryName(className) == "simplexmliterator"
                wrapSimpleXml(ctx, root, LinkedHashMap(), isIterator = isIter)
            }
        )

        registerFunction("simplexml_import_dom", PhpFunction("simplexml_import_dom") { ctx, args ->
                val nodeObj = args.getOrNull(0)?.get() as? PhpValue.PhpObject ?: return@PhpFunction PhpValue.PhpNull
                val node = nodeObj.nativeData as? XmlNodeModel ?: return@PhpFunction PhpValue.PhpNull
                val target = if (node.nodeType == XmlNodeModel.DOCUMENT_NODE) node.documentElement() ?: return@PhpFunction PhpValue.PhpNull else node
                wrapSimpleXml(ctx, target, LinkedHashMap())
            }
        )

        registerFunction("dom_import_simplexml", PhpFunction("dom_import_simplexml") { ctx, args ->
                val sxeObj = args.getOrNull(0)?.get() as? PhpValue.PhpObject ?: return@PhpFunction PhpValue.PhpNull
                val st = sxeObj.nativeData as? XmlSimpleXmlState ?: return@PhpFunction PhpValue.PhpNull
                wrapDomNode(ctx, st.node)
            }
        )

        registerFunction("libxml_use_internal_errors", PhpFunction("libxml_use_internal_errors") { ctx, args ->
                val prev = (ctx.internalVars[CTX_LIBXML_INTERNAL_KEY] as? Boolean) ?: false
                val nextArg = args.getOrNull(0)?.get()
                if (nextArg != null && nextArg !is PhpValue.PhpNull) {
                    ctx.internalVars[CTX_LIBXML_INTERNAL_KEY] = nextArg.isTruthy()
                }
                PhpValue.PhpBool.of(prev)
            }
        )

        registerFunction("libxml_get_errors", PhpFunction("libxml_get_errors") { ctx, _ ->
                val errors = libxmlErrorsList(ctx)
                PhpValue.PhpArray().apply {
                    for (err in errors) append(wrapLibXmlError(ctx, err))
                }
            }
        )

        registerFunction("libxml_get_last_error", PhpFunction("libxml_get_last_error") { ctx, _ ->
                val last = libxmlErrorsList(ctx).lastOrNull() ?: return@PhpFunction PhpValue.PhpBool.FALSE
                wrapLibXmlError(ctx, last)
            }
        )

        registerFunction("libxml_clear_errors", PhpFunction("libxml_clear_errors") { ctx, _ ->
                libxmlErrorsList(ctx).clear()
                PhpValue.PhpNull
            }
        )

        registerFunction("xml_parser_create", PhpFunction("xml_parser_create") { ctx, args ->
                val enc = args.getOrNull(0)?.get()?.takeIf { it !is PhpValue.PhpNull }?.toPhpString(ctx) ?: "UTF-8"
                createSaxParser(ctx, enc, namespaceAware = false, separator = ":")
            }
        )

        registerFunction("xml_parser_create_ns", PhpFunction("xml_parser_create_ns") { ctx, args ->
                val enc = args.getOrNull(0)?.get()?.takeIf { it !is PhpValue.PhpNull }?.toPhpString(ctx) ?: "UTF-8"
                val sep = args.getOrNull(1)?.get()?.takeIf { it !is PhpValue.PhpNull }?.toPhpString(ctx) ?: ":"
                createSaxParser(ctx, enc, namespaceAware = true, separator = sep)
            }
        )

        registerFunction("xml_parser_free", PhpFunction("xml_parser_free") { _, args ->
                val obj = args.getOrNull(0)?.get() as? PhpValue.PhpObject ?: return@PhpFunction PhpValue.PhpBool.FALSE
                (obj.nativeData as? XmlSaxParserState)?.buffer?.clear()
                PhpValue.PhpBool.TRUE
            }
        )

        registerFunction("xml_set_element_handler", PhpFunction("xml_set_element_handler") { _, args ->
                val st = saxState(args.getOrNull(0)?.get()) ?: return@PhpFunction PhpValue.PhpBool.FALSE
                st.startElementHandler = args.getOrNull(1)?.get()?.takeIf { it !is PhpValue.PhpNull && it !is PhpValue.PhpBool }
                st.endElementHandler = args.getOrNull(2)?.get()?.takeIf { it !is PhpValue.PhpNull && it !is PhpValue.PhpBool }
                PhpValue.PhpBool.TRUE
            }
        )

        registerFunction("xml_set_character_data_handler", PhpFunction("xml_set_character_data_handler") { _, args ->
                val st = saxState(args.getOrNull(0)?.get()) ?: return@PhpFunction PhpValue.PhpBool.FALSE
                st.charDataHandler = args.getOrNull(1)?.get()?.takeIf { it !is PhpValue.PhpNull && it !is PhpValue.PhpBool }
                PhpValue.PhpBool.TRUE
            }
        )

        registerFunction("xml_set_default_handler", PhpFunction("xml_set_default_handler") { _, args ->
                val st = saxState(args.getOrNull(0)?.get()) ?: return@PhpFunction PhpValue.PhpBool.FALSE
                st.defaultHandler = args.getOrNull(1)?.get()?.takeIf { it !is PhpValue.PhpNull && it !is PhpValue.PhpBool }
                PhpValue.PhpBool.TRUE
            }
        )

        registerFunction("xml_set_processing_instruction_handler", PhpFunction("xml_set_processing_instruction_handler") { _, args ->
                val st = saxState(args.getOrNull(0)?.get()) ?: return@PhpFunction PhpValue.PhpBool.FALSE
                st.piHandler = args.getOrNull(1)?.get()?.takeIf { it !is PhpValue.PhpNull && it !is PhpValue.PhpBool }
                PhpValue.PhpBool.TRUE
            }
        )

        registerFunction("xml_set_object", PhpFunction("xml_set_object") { _, args ->
                val st = saxState(args.getOrNull(0)?.get()) ?: return@PhpFunction PhpValue.PhpBool.FALSE
                st.targetObject = args.getOrNull(1)?.get() as? PhpValue.PhpObject
                PhpValue.PhpBool.TRUE
            }
        )

        registerFunction("xml_parser_set_option", PhpFunction("xml_parser_set_option") { _, args ->
                val st = saxState(args.getOrNull(0)?.get()) ?: return@PhpFunction PhpValue.PhpBool.FALSE
                val option = args.getOrNull(1)?.get()?.toPhpInt()?.toInt() ?: 0
                val value = args.getOrNull(2)?.get() ?: PhpValue.PhpNull
                when (option) {
                    XML_OPTION_CASE_FOLDING -> st.caseFolding = value.isTruthy()
                    XML_OPTION_SKIP_WHITE -> st.skipWhite = value.isTruthy()
                    else -> return@PhpFunction PhpValue.PhpBool.FALSE
                }
                PhpValue.PhpBool.TRUE
            }
        )

        registerFunction("xml_parser_get_option", PhpFunction("xml_parser_get_option") { _, args ->
                val st = saxState(args.getOrNull(0)?.get()) ?: return@PhpFunction PhpValue.PhpBool.FALSE
                val option = args.getOrNull(1)?.get()?.toPhpInt()?.toInt() ?: 0
                when (option) {
                    XML_OPTION_CASE_FOLDING -> PhpValue.PhpInt(if (st.caseFolding) 1L else 0L)
                    XML_OPTION_SKIP_WHITE -> PhpValue.PhpInt(if (st.skipWhite) 1L else 0L)
                    XML_OPTION_TARGET_ENCODING -> PhpValue.PhpString.fromString(st.encoding)
                    else -> PhpValue.PhpBool.FALSE
                }
            }
        )

        registerFunction("xml_parse", PhpFunction("xml_parse") { ctx, args ->
                val obj = args.getOrNull(0)?.get() as? PhpValue.PhpObject ?: return@PhpFunction PhpValue.PhpInt(0L)
                val st = obj.nativeData as? XmlSaxParserState ?: return@PhpFunction PhpValue.PhpInt(0L)
                val data = (args.getOrNull(1)?.get() ?: PhpValue.PhpString.EMPTY).toPhpString(ctx)
                val isFinal = args.getOrNull(2)?.get()?.isTruthy() ?: true
                PhpValue.PhpInt(if (st.parseChunk(ctx, obj, data, isFinal)) 1L else 0L)
            }
        )

        registerFunction("xml_parse_into_struct", PhpFunction("xml_parse_into_struct") { ctx, args ->
                val obj = args.getOrNull(0)?.get() as? PhpValue.PhpObject ?: return@PhpFunction PhpValue.PhpInt(0L)
                val st = obj.nativeData as? XmlSaxParserState ?: return@PhpFunction PhpValue.PhpInt(0L)
                val data = (args.getOrNull(1)?.get() ?: PhpValue.PhpString.EMPTY).toPhpString(ctx)
                val parsed = st.parseIntoStruct(data) ?: return@PhpFunction PhpValue.PhpInt(0L)
                val outArr = PhpValue.PhpArray().apply {
                    for (entry in parsed.first) append(entry)
                }
                args.getOrNull(2)?.set(outArr)
                val builders = LinkedHashMap<String, PhpValue.PhpArray>()
                parsed.first.forEachIndexed { idx, entry ->
                    val tag = entry.get("tag")?.toPhpString() ?: ""
                    builders.getOrPut(tag) { PhpValue.PhpArray() }.append(PhpValue.PhpInt(idx.toLong()))
                }
                val indexMap = PhpValue.PhpArray()
                for ((tag, list) in builders) {
                    indexMap[tag] = list
                }
                args.getOrNull(3)?.set(indexMap)
                PhpValue.PhpInt(1L)
            }
        )

        registerFunction("xml_get_error_code", PhpFunction("xml_get_error_code") { _, args ->
                val st = saxState(args.getOrNull(0)?.get()) ?: return@PhpFunction PhpValue.PhpBool.FALSE
                PhpValue.PhpInt(st.errorCode.toLong())
            }
        )

        registerFunction("xml_error_string", PhpFunction("xml_error_string") { _, args ->
                val code = args.getOrNull(0)?.get()?.toPhpInt()?.toInt() ?: 0
                val msg = if (code == 0) "No error" else "XML error code $code"
                PhpValue.PhpString.fromString(msg)
            }
        )

        registerFunction("xml_get_current_line_number", PhpFunction("xml_get_current_line_number") { _, args ->
                val st = saxState(args.getOrNull(0)?.get()) ?: return@PhpFunction PhpValue.PhpBool.FALSE
                PhpValue.PhpInt(st.errorLine.toLong())
            }
        )

        registerFunction("xml_get_current_column_number", PhpFunction("xml_get_current_column_number") { _, args ->
                val st = saxState(args.getOrNull(0)?.get()) ?: return@PhpFunction PhpValue.PhpBool.FALSE
                PhpValue.PhpInt(st.errorColumn.toLong())
            }
        )

        registerFunction("xml_get_current_byte_index", PhpFunction("xml_get_current_byte_index") { _, args ->
                val st = saxState(args.getOrNull(0)?.get()) ?: return@PhpFunction PhpValue.PhpBool.FALSE
                PhpValue.PhpInt(st.byteIndex.toLong())
            }
        )
    }

    private fun parseXmlWithLibXml(ctx: PhpContext, source: String, options: Int, file: String): XmlNodeModel? {
        val result = Xml10Parser().parse(source, options, file)
        if (result.errors.isNotEmpty()) {
            val useInternal = (ctx.internalVars[CTX_LIBXML_INTERNAL_KEY] as? Boolean) == true
            if (useInternal) {
                libxmlErrorsList(ctx).addAll(result.errors)
            } else {
                val first = result.errors.first()
                ctx.triggerError("${first.message} in ${file.ifEmpty { "Entity" }}, line: ${first.line}", PhpError.E_WARNING)
            }
        }
        return result.document
    }

    @Suppress("UNCHECKED_CAST")
    private fun libxmlErrorsList(ctx: PhpContext): MutableList<Xml10Parser.LibXmlErrorEntry> {
        val existing = ctx.internalVars[CTX_LIBXML_ERRORS_KEY] as? MutableList<Xml10Parser.LibXmlErrorEntry>
        if (existing != null) return existing
        return mutableListOf<Xml10Parser.LibXmlErrorEntry>().also { ctx.internalVars[CTX_LIBXML_ERRORS_KEY] = it }
    }

    private fun wrapLibXmlError(ctx: PhpContext, err: Xml10Parser.LibXmlErrorEntry): PhpValue.PhpObject {
        val obj = libxmlErrorMeta.instantiateWithoutConstructor(ctx)
        obj.writePropertyRaw("level", PhpValue.PhpInt(err.level.toLong()))
        obj.writePropertyRaw("code", PhpValue.PhpInt(err.code.toLong()))
        obj.writePropertyRaw("column", PhpValue.PhpInt(err.column.toLong()))
        obj.writePropertyRaw("message", PhpValue.PhpString.fromString(err.message))
        obj.writePropertyRaw("file", PhpValue.PhpString.fromString(err.file))
        obj.writePropertyRaw("line", PhpValue.PhpInt(err.line.toLong()))
        return obj
    }

    private fun replaceDocumentContents(target: XmlNodeModel, parsed: XmlNodeModel) {
        target.children.clear()
        target.xmlVersion = parsed.xmlVersion
        target.xmlEncoding = parsed.xmlEncoding
        for (c in parsed.children.toList()) {
            c.parent = null
            target.appendChild(c)
        }
    }

    private fun wrapDomNode(ctx: PhpContext, node: XmlNodeModel): PhpValue.PhpObject {
        val meta = when (node.nodeType) {
            XmlNodeModel.DOCUMENT_NODE -> domDocumentMeta
            XmlNodeModel.ELEMENT_NODE -> domElementMeta
            XmlNodeModel.ATTRIBUTE_NODE -> domAttrMeta
            XmlNodeModel.TEXT_NODE -> domTextMeta
            XmlNodeModel.CDATA_SECTION_NODE -> domCdataMeta
            XmlNodeModel.COMMENT_NODE -> domCommentMeta
            XmlNodeModel.PROCESSING_INSTRUCTION_NODE -> domPiMeta
            XmlNodeModel.DOCUMENT_FRAGMENT_NODE -> domFragMeta
            else -> domNodeMeta
        }
        return meta.instantiateWithoutConstructor(ctx).also { it.nativeData = node }
    }

    private fun wrapNodeList(ctx: PhpContext, nodes: List<XmlNodeModel>): PhpValue.PhpObject {
        return domNodeListMeta.instantiateWithoutConstructor(ctx).also {
            it.nativeData = nodes
            it.writePropertyRaw("length", PhpValue.PhpInt(nodes.size.toLong()))
        }
    }

    private fun wrapNamedNodeMap(ctx: PhpContext, nodes: List<XmlNodeModel>): PhpValue.PhpObject {
        return domNamedNodeMapMeta.instantiateWithoutConstructor(ctx).also {
            it.nativeData = nodes
            it.writePropertyRaw("length", PhpValue.PhpInt(nodes.size.toLong()))
        }
    }

    private fun wrapSimpleXml(
        ctx: PhpContext,
        node: XmlNodeModel,
        namespaces: LinkedHashMap<String, String>,
        isIterator: Boolean = false
    ): PhpValue.PhpObject {
        val meta = if (isIterator) simpleXmlIterMeta else simpleXmlMeta
        return meta.instantiateWithoutConstructor(ctx).also {
            it.nativeData = XmlSimpleXmlState(node, LinkedHashMap(namespaces))
        }
    }

    private fun readDomNodeProperty(ctx: PhpContext, node: XmlNodeModel, prop: String): PhpValue = when (prop) {
        "nodeType" -> PhpValue.PhpInt(node.nodeType.toLong())
        "nodeName" -> PhpValue.PhpString.fromString(node.nodeName)
        "localName" -> PhpValue.PhpString.fromString(node.localName)
        "prefix" -> PhpValue.PhpString.fromString(node.prefix)
        "namespaceURI" -> node.namespaceUri?.let { PhpValue.PhpString.fromString(it) } ?: PhpValue.PhpNull
        "nodeValue" -> node.nodeValue?.let { PhpValue.PhpString.fromString(it) } ?: PhpValue.PhpNull
        "textContent" -> PhpValue.PhpString.fromString(node.textContent())
        "tagName" -> PhpValue.PhpString.fromString(node.nodeName)
        "name" -> PhpValue.PhpString.fromString(node.nodeName)
        "value" -> PhpValue.PhpString.fromString(node.nodeValue ?: "")
        "data" -> PhpValue.PhpString.fromString(node.nodeValue ?: "")
        "target" -> PhpValue.PhpString.fromString(node.nodeName)
        "parentNode" -> node.parent?.let { wrapDomNode(ctx, it) } ?: PhpValue.PhpNull
        "ownerDocument" -> if (node.nodeType == XmlNodeModel.DOCUMENT_NODE) PhpValue.PhpNull else node.ownerDocument?.let { wrapDomNode(ctx, it) } ?: PhpValue.PhpNull
        "documentElement" -> node.documentElement()?.let { wrapDomNode(ctx, it) } ?: PhpValue.PhpNull
        "firstChild" -> node.firstChild()?.let { wrapDomNode(ctx, it) } ?: PhpValue.PhpNull
        "lastChild" -> node.lastChild()?.let { wrapDomNode(ctx, it) } ?: PhpValue.PhpNull
        "previousSibling" -> node.previousSibling()?.let { wrapDomNode(ctx, it) } ?: PhpValue.PhpNull
        "nextSibling" -> node.nextSibling()?.let { wrapDomNode(ctx, it) } ?: PhpValue.PhpNull
        "childNodes" -> wrapNodeList(ctx, node.children.toList())
        "attributes" -> wrapNamedNodeMap(
            ctx,
            node.attributes.values.map { attr ->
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
        )
        "formatOutput" -> PhpValue.PhpBool.of(node.formatOutput)
        "preserveWhiteSpace" -> PhpValue.PhpBool.of(node.preserveWhiteSpace)
        "version" -> PhpValue.PhpString.fromString(node.xmlVersion)
        "encoding" -> node.xmlEncoding?.let { PhpValue.PhpString.fromString(it) } ?: PhpValue.PhpNull
        else -> PhpValue.PhpNull
    }

    private fun writeDomNodeProperty(ctx: PhpContext, node: XmlNodeModel, prop: String, value: PhpValue) {
        when (prop) {
            "nodeValue" -> node.nodeValue = value.toPhpString(ctx)
            "textContent" -> node.setTextContent(value.toPhpString(ctx))
            "formatOutput" -> node.formatOutput = value.isTruthy()
            "preserveWhiteSpace" -> node.preserveWhiteSpace = value.isTruthy()
            "version" -> node.xmlVersion = value.toPhpString(ctx)
            "encoding" -> node.xmlEncoding = value.toPhpString(ctx)
        }
    }

    private fun extractXPathNamespaces(self: PhpValue.PhpObject?, contextNode: XmlNodeModel): Map<String, String> {
        val out = LinkedHashMap<String, String>()
        contextNode.rootDocument().documentElement()?.collectDeclaredNamespaces(true)?.let { out.putAll(it) }
        val reg = self?.readPropertyRaw("__namespaces") as? PhpValue.PhpArray
        if (reg != null) {
            for (k in reg.keys()) {
                val keyStr = when (k) {
                    is PhpValue.PhpArray.StrKey -> k.value
                    is PhpValue.PhpArray.IntKey -> k.value.toString()
                }
                out[keyStr] = reg.get(keyStr)?.toPhpString() ?: ""
            }
        }
        return out
    }

    private fun createSaxParser(ctx: PhpContext, encoding: String, namespaceAware: Boolean, separator: String): PhpValue.PhpObject {
        return xmlParserMeta.instantiateWithoutConstructor(ctx).also {
            it.nativeData = XmlSaxParserState(encoding, namespaceAware, separator)
        }
    }

    private fun saxState(v: PhpValue?): XmlSaxParserState? =
        (v as? PhpValue.PhpObject)?.nativeData as? XmlSaxParserState

    @Suppress("UNCHECKED_CAST")
    private fun nodeListData(self: PhpValue.PhpObject?): List<XmlNodeModel> =
        (self?.nativeData as? List<XmlNodeModel>) ?: emptyList()

    @Suppress("UNCHECKED_CAST")
    private fun namedNodeMapData(self: PhpValue.PhpObject?): List<XmlNodeModel> =
        (self?.nativeData as? List<XmlNodeModel>) ?: emptyList()

    private fun simpleXmlState(self: PhpValue.PhpObject?): XmlSimpleXmlState {
        val obj = self ?: throw IllegalStateException("SimpleXMLElement method called without object")
        return obj.nativeData as? XmlSimpleXmlState ?: throw IllegalStateException("SimpleXMLElement not initialized")
    }
}

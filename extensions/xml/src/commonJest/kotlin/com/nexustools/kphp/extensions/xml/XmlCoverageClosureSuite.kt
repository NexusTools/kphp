package com.nexustools.kphp.extensions.xml

import com.nexustools.knode.buffer.KNodeBuffer
import com.nexustools.knode.jest.dsl.JestSuite
import com.nexustools.knode.jest.dsl.JestSuiteNode
import com.nexustools.knode.jest.dsl.expect
import com.nexustools.knode.jest.dsl.jestSuite
import com.nexustools.knode.model.KNodeFsRmOptions
import com.nexustools.knode.modules.fs.KNodeFs
import com.nexustools.knode.modules.os.KNodeOs
import com.nexustools.knode.modules.path.KNodePath
import com.nexustools.kphp.abi.KphpAbiValue
import com.nexustools.kphp.abi.KphpInMemoryExtensionRegistrar
import com.nexustools.kphp.runtime.PhpClassMeta
import com.nexustools.kphp.runtime.PhpEngine
import com.nexustools.kphp.runtime.PhpLiteralCell
import com.nexustools.kphp.runtime.PhpMethodMeta
import com.nexustools.kphp.runtime.PhpValue
import com.nexustools.kphp.runtime.PhpVariableCell
import com.nexustools.kphp.runtime.PhpVisibility

@JestSuite
val xmlCoverageClosureSuite: JestSuiteNode = jestSuite("XmlCoverageClosureSuite") {
    describe("Xml10Parser strict diagnostics, DOMDocument/DOMElement/DOMNode tree API, and DOMXPath 1.0") {
        it("covers Xml10Parser entities, BOM, DOCTYPE, CDATA, PI, comments, and all malformed-XML error paths") {
            val parser = Xml10Parser()
            val richXml = "\uFEFF<?xml version='1.0' encoding='UTF-8'?><!DOCTYPE note [<!ENTITY x 'y'>]><note><!--c--><?pi arg?><![CDATA[a<b]]> &amp;&lt;&gt;&quot;&apos;&#65;&#x1F600; </note>"
            val ok = parser.parse(richXml, options = Xml10Parser.LIBXML_NOBLANKS or Xml10Parser.LIBXML_NOCDATA, sourceFile = "rich.xml")
            expect(ok.errors.isEmpty()).toBe(true)
            val doc = ok.document!!
            expect(doc.documentElement()?.textContent()).toContain("a<b")
            expect(doc.documentElement()?.textContent()).toContain("&<>\"'A😀")

            val badCases = listOf(
                "",
                "text outside",
                "<root><!-- unclosed",
                "<root><![CDATA[unclosed",
                "<![CDATA[outside]]><root/>",
                "<root><?pi unclosed",
                "<!DOCTYPE unclosed",
                "<root><1bad/></root>",
                "<a/><b/>",
                "<root =\"v\"/>",
                "<root attr/>",
                "<root attr=noquote/>",
                "<root attr=\"a<b\"/>",
                "<root attr=\"unclosed/>",
                "<root a=\"1\" a=\"2\"/>",
                "<root a=\"1\"",
                "<root></root extra",
                "<root></wrong>",
                "<root>"
            )
            for (bad in badCases) {
                val res = parser.parse(bad, sourceFile = "bad.xml")
                expect(res.document).toBeNull()
                expect(res.errors.isNotEmpty()).toBe(true)
            }
        }

        it("covers DOM tree mutation, node properties, setIdAttribute/NS, DOMNodeList/DOMNamedNodeMap, and file save/load") {
            val tempDir = KNodeFs.mkdtempSync(KNodePath.join(KNodeOs.tmpdir(), "kphp_xml_cov_"))
            val xmlFile = KNodePath.join(tempDir, "doc.xml")
            val htmlFile = KNodePath.join(tempDir, "doc.html")
            try {
                val engine = PhpEngine(extensions = listOf(XmlExtension()))
                val ctx = engine.createContext()
                val warnings = mutableListOf<String>()
                ctx.setErrorHandler(
                    PhpValue.PhpClosure { _, callArgs ->
                        warnings.add(callArgs[1].get().toPhpString())
                        PhpValue.PhpBool.TRUE
                    }
                )

                val dom = ctx.createObject("DOMDocument", listOf(PhpLiteralCell(PhpValue.PhpString.fromString("1.0")), PhpLiteralCell(PhpValue.PhpString.fromString("UTF-8"))))
                ctx.callMethod(dom, "__set", listOf(PhpLiteralCell(PhpValue.PhpString.fromString("formatOutput")), PhpLiteralCell(PhpValue.PhpBool.TRUE)))
                ctx.callMethod(dom, "__set", listOf(PhpLiteralCell(PhpValue.PhpString.fromString("preserveWhiteSpace")), PhpLiteralCell(PhpValue.PhpBool.FALSE)))
                expect(ctx.callMethod(dom, "__get", listOf(PhpLiteralCell(PhpValue.PhpString.fromString("formatOutput"))))).toBe(PhpValue.PhpBool.TRUE)
                expect(ctx.callMethod(dom, "__get", listOf(PhpLiteralCell(PhpValue.PhpString.fromString("version")))).toPhpString()).toBe("1.0")
                expect(ctx.callMethod(dom, "__get", listOf(PhpLiteralCell(PhpValue.PhpString.fromString("encoding")))).toPhpString()).toBe("UTF-8")

                val root = ctx.callMethod(dom, "createElementNS", listOf(
                    PhpLiteralCell(PhpValue.PhpString.fromString("urn:app")),
                    PhpLiteralCell(PhpValue.PhpString.fromString("app:root"))
                )) as PhpValue.PhpObject
                ctx.callMethod(dom, "appendChild", listOf(PhpLiteralCell(root)))

                val elA = ctx.callMethod(dom, "createElement", listOf(PhpLiteralCell(PhpValue.PhpString.fromString("item")), PhpLiteralCell(PhpValue.PhpString.fromString("first"))))
                val elB = ctx.callMethod(dom, "createElement", listOf(PhpLiteralCell(PhpValue.PhpString.fromString("item")), PhpLiteralCell(PhpValue.PhpString.fromString("second"))))
                val elC = ctx.callMethod(dom, "createElement", listOf(PhpLiteralCell(PhpValue.PhpString.fromString("br"))))
                val txt = ctx.callMethod(dom, "createTextNode", listOf(PhpLiteralCell(PhpValue.PhpString.fromString("txt"))))
                val cmt = ctx.callMethod(dom, "createComment", listOf(PhpLiteralCell(PhpValue.PhpString.fromString("note"))))
                val cdata = ctx.callMethod(dom, "createCDATASection", listOf(PhpLiteralCell(PhpValue.PhpString.fromString("<raw>"))))
                val pi = ctx.callMethod(dom, "createProcessingInstruction", listOf(PhpLiteralCell(PhpValue.PhpString.fromString("target")), PhpLiteralCell(PhpValue.PhpString.fromString("val"))))
                val attrNode = ctx.callMethod(dom, "createAttribute", listOf(PhpLiteralCell(PhpValue.PhpString.fromString("k"))))
                ctx.callMethod(attrNode, "__set", listOf(PhpLiteralCell(PhpValue.PhpString.fromString("nodeValue")), PhpLiteralCell(PhpValue.PhpString.fromString("v"))))

                val frag = ctx.callMethod(dom, "createDocumentFragment")
                expect(ctx.callMethod(frag, "appendXML", listOf(PhpLiteralCell(PhpValue.PhpString.fromString("<fragOne/><fragTwo/>"))))).toBe(PhpValue.PhpBool.TRUE)

                ctx.callMethod(root, "appendChild", listOf(PhpLiteralCell(elA)))
                ctx.callMethod(root, "insertBefore", listOf(PhpLiteralCell(elB), PhpLiteralCell(elA)))
                ctx.callMethod(root, "replaceChild", listOf(PhpLiteralCell(elC), PhpLiteralCell(elB)))
                ctx.callMethod(root, "insertBefore", listOf(PhpLiteralCell(frag), PhpLiteralCell(elA)))
                ctx.callMethod(root, "appendChild", listOf(PhpLiteralCell(txt)))
                ctx.callMethod(root, "appendChild", listOf(PhpLiteralCell(cmt)))
                ctx.callMethod(root, "appendChild", listOf(PhpLiteralCell(cdata)))
                ctx.callMethod(root, "appendChild", listOf(PhpLiteralCell(pi)))
                ctx.callMethod(root, "removeChild", listOf(PhpLiteralCell(elC)))

                // setAttribute, setAttributeNS, setIdAttribute, setIdAttributeNS, getElementById
                ctx.callMethod(elA, "setAttribute", listOf(PhpLiteralCell(PhpValue.PhpString.fromString("xml-ref")), PhpLiteralCell(PhpValue.PhpString.fromString("ref-42"))))
                ctx.callMethod(elA, "setIdAttribute", listOf(PhpLiteralCell(PhpValue.PhpString.fromString("xml-ref")), PhpLiteralCell(PhpValue.PhpBool.TRUE)))
                expect((ctx.callMethod(dom, "getElementById", listOf(PhpLiteralCell(PhpValue.PhpString.fromString("ref-42")))) as PhpValue.PhpObject).nativeData).toBe((elA as PhpValue.PhpObject).nativeData)

                ctx.callMethod(elA, "setAttributeNS", listOf(PhpLiteralCell(PhpValue.PhpString.fromString("urn:id")), PhpLiteralCell(PhpValue.PhpString.fromString("x:uid")), PhpLiteralCell(PhpValue.PhpString.fromString("u-99"))))
                expect(ctx.callMethod(elA, "hasAttributeNS", listOf(PhpLiteralCell(PhpValue.PhpString.fromString("urn:id")), PhpLiteralCell(PhpValue.PhpString.fromString("uid"))))).toBe(PhpValue.PhpBool.TRUE)
                expect(ctx.callMethod(elA, "getAttributeNS", listOf(PhpLiteralCell(PhpValue.PhpString.fromString("urn:id")), PhpLiteralCell(PhpValue.PhpString.fromString("uid")))).toPhpString()).toBe("u-99")
                ctx.callMethod(elA, "setIdAttributeNS", listOf(PhpLiteralCell(PhpValue.PhpString.fromString("urn:id")), PhpLiteralCell(PhpValue.PhpString.fromString("uid")), PhpLiteralCell(PhpValue.PhpBool.TRUE)))
                expect((ctx.callMethod(dom, "getElementById", listOf(PhpLiteralCell(PhpValue.PhpString.fromString("u-99")))) as PhpValue.PhpObject).nativeData).toBe(elA.nativeData)

                // Missing attr warnings + removeAttribute
                ctx.callMethod(elA, "setIdAttribute", listOf(PhpLiteralCell(PhpValue.PhpString.fromString("missing")), PhpLiteralCell(PhpValue.PhpBool.TRUE)))
                ctx.callMethod(elA, "setIdAttributeNS", listOf(PhpLiteralCell(PhpValue.PhpString.fromString("urn:id")), PhpLiteralCell(PhpValue.PhpString.fromString("missing")), PhpLiteralCell(PhpValue.PhpBool.TRUE)))
                expect(warnings.size >= 2).toBe(true)
                expect(ctx.callMethod(elA, "hasAttribute", listOf(PhpLiteralCell(PhpValue.PhpString.fromString("xml-ref"))))).toBe(PhpValue.PhpBool.TRUE)
                expect(ctx.callMethod(elA, "removeAttribute", listOf(PhpLiteralCell(PhpValue.PhpString.fromString("xml-ref"))))).toBe(PhpValue.PhpBool.TRUE)

                // Node traversal, properties, cloneNode, importNode, C14N, lookupNamespaceURI
                expect(ctx.callMethod(root, "hasChildNodes")).toBe(PhpValue.PhpBool.TRUE)
                expect(ctx.callMethod(elA, "hasAttributes")).toBe(PhpValue.PhpBool.TRUE)
                expect(ctx.callMethod(elA, "lookupNamespaceURI", listOf(PhpLiteralCell(PhpValue.PhpString.fromString("app")))).toPhpString()).toBe("urn:app")
                expect(ctx.callMethod(elA, "C14N").toPhpString()).toContain("x:uid=\"u-99\"")
                expect(ctx.callMethod(root, "__get", listOf(PhpLiteralCell(PhpValue.PhpString.fromString("firstChild"))))).toBeNotNull()
                expect(ctx.callMethod(root, "__get", listOf(PhpLiteralCell(PhpValue.PhpString.fromString("lastChild"))))).toBeNotNull()
                expect(ctx.callMethod(elA, "__get", listOf(PhpLiteralCell(PhpValue.PhpString.fromString("previousSibling"))))).toBeNotNull()
                expect(ctx.callMethod(elA, "__get", listOf(PhpLiteralCell(PhpValue.PhpString.fromString("nextSibling"))))).toBeNotNull()
                expect(ctx.callMethod(elA, "__get", listOf(PhpLiteralCell(PhpValue.PhpString.fromString("parentNode"))))).toBeNotNull()
                expect(ctx.callMethod(elA, "__get", listOf(PhpLiteralCell(PhpValue.PhpString.fromString("ownerDocument"))))).toBeNotNull()

                val cloned = ctx.callMethod(elA, "cloneNode", listOf(PhpLiteralCell(PhpValue.PhpBool.TRUE)))
                val imported = ctx.callMethod(dom, "importNode", listOf(PhpLiteralCell(cloned), PhpLiteralCell(PhpValue.PhpBool.TRUE)))
                expect(ctx.callMethod(imported, "getAttributeNS", listOf(PhpLiteralCell(PhpValue.PhpString.fromString("urn:id")), PhpLiteralCell(PhpValue.PhpString.fromString("uid")))).toPhpString()).toBe("u-99")

                // DOMNodeList & DOMNamedNodeMap iteration + getNamedItem*
                val nl = ctx.callMethod(dom, "getElementsByTagName", listOf(PhpLiteralCell(PhpValue.PhpString.fromString("*"))))
                expect(ctx.callMethod(nl, "__get", listOf(PhpLiteralCell(PhpValue.PhpString.fromString("length")))).toPhpInt() >= 3L).toBe(true)
                ctx.callMethod(nl, "rewind")
                expect(ctx.callMethod(nl, "valid")).toBe(PhpValue.PhpBool.TRUE)
                expect(ctx.callMethod(nl, "key").toPhpInt()).toBe(0L)
                expect(ctx.callMethod(nl, "current")).toBeNotNull()
                ctx.callMethod(nl, "next")
                expect(ctx.callMethod(dom, "getElementsByTagNameNS", listOf(PhpLiteralCell(PhpValue.PhpString.fromString("urn:app")), PhpLiteralCell(PhpValue.PhpString.fromString("root"))))).toBeNotNull()

                val attrs = ctx.callMethod(elA, "__get", listOf(PhpLiteralCell(PhpValue.PhpString.fromString("attributes"))))
                expect(ctx.callMethod(attrs, "count").toPhpInt()).toBe(1L)
                expect(ctx.callMethod(attrs, "getNamedItem", listOf(PhpLiteralCell(PhpValue.PhpString.fromString("x:uid"))))).toBeNotNull()
                expect(ctx.callMethod(attrs, "getNamedItemNS", listOf(PhpLiteralCell(PhpValue.PhpString.fromString("urn:id")), PhpLiteralCell(PhpValue.PhpString.fromString("uid"))))).toBeNotNull()
                ctx.callMethod(attrs, "rewind")
                expect(ctx.callMethod(attrs, "valid")).toBe(PhpValue.PhpBool.TRUE)
                expect(ctx.callMethod(attrs, "key").toPhpString()).toBe("x:uid")
                expect(ctx.callMethod(attrs, "current")).toBeNotNull()
                ctx.callMethod(attrs, "next")

                // Direct DOM* class constructors
                ctx.createObject("DOMElement", listOf(PhpLiteralCell(PhpValue.PhpString.fromString("ns:tag")), PhpLiteralCell(PhpValue.PhpString.fromString("v")), PhpLiteralCell(PhpValue.PhpString.fromString("urn:t"))))
                ctx.createObject("DOMAttr", listOf(PhpLiteralCell(PhpValue.PhpString.fromString("a")), PhpLiteralCell(PhpValue.PhpString.fromString("1"))))
                ctx.createObject("DOMText", listOf(PhpLiteralCell(PhpValue.PhpString.fromString("t"))))
                ctx.createObject("DOMComment", listOf(PhpLiteralCell(PhpValue.PhpString.fromString("c"))))
                ctx.createObject("DOMCdataSection", listOf(PhpLiteralCell(PhpValue.PhpString.fromString("cd"))))
                ctx.createObject("DOMProcessingInstruction", listOf(PhpLiteralCell(PhpValue.PhpString.fromString("p")), PhpLiteralCell(PhpValue.PhpString.fromString("d"))))

                // save / load / saveHTMLFile / loadHTMLFile
                expect(ctx.callMethod(dom, "save", listOf(PhpLiteralCell(PhpValue.PhpString.fromString(xmlFile)))).toPhpInt() > 0L).toBe(true)
                val dom2 = ctx.createObject("DOMDocument")
                expect(ctx.callMethod(dom2, "load", listOf(PhpLiteralCell(PhpValue.PhpString.fromString(xmlFile))))).toBe(PhpValue.PhpBool.TRUE)
                expect(ctx.callMethod(dom2, "load", listOf(PhpLiteralCell(PhpValue.PhpString.fromString("$tempDir/missing.xml"))))).toBe(PhpValue.PhpBool.FALSE)

                ctx.callMethod(dom2, "loadHTML", listOf(PhpLiteralCell(PhpValue.PhpString.fromString("<html><body><br><p>Hi</p></body></html>"))))
                expect(ctx.callMethod(dom2, "saveHTMLFile", listOf(PhpLiteralCell(PhpValue.PhpString.fromString(htmlFile)))).toPhpInt() > 0L).toBe(true)
                val dom3 = ctx.createObject("DOMDocument")
                expect(ctx.callMethod(dom3, "loadHTMLFile", listOf(PhpLiteralCell(PhpValue.PhpString.fromString(htmlFile))))).toBe(PhpValue.PhpBool.TRUE)
                expect(ctx.callMethod(dom3, "loadHTMLFile", listOf(PhpLiteralCell(PhpValue.PhpString.fromString("$tempDir/missing.html"))))).toBe(PhpValue.PhpBool.FALSE)

                // DOMXPath axes, predicates, unions, boolean/numeric/string functions
                val xpDoc = ctx.createObject("DOMDocument")
                ctx.callMethod(xpDoc, "loadXML", listOf(PhpLiteralCell(PhpValue.PhpString.fromString("""
                    <lib xmlns:b="urn:b">
                      <!-- top -->
                      <b:sec n="1"><b:item code="A1">  Alpha  </b:item><b:item code="B2">Beta</b:item></b:sec>
                      <b:sec n="2"><b:item code="C3">Gamma</b:item></b:sec>
                    </lib>
                """.trimIndent()))))
                val xp = ctx.createObject("DOMXPath", listOf(PhpLiteralCell(xpDoc)))
                ctx.callMethod(xp, "registerNamespace", listOf(PhpLiteralCell(PhpValue.PhpString.fromString("bk")), PhpLiteralCell(PhpValue.PhpString.fromString("urn:b"))))

                expect(ctx.callMethod(xp, "evaluate", listOf(PhpLiteralCell(PhpValue.PhpString.fromString("count(//bk:item)")))).toPhpFloat()).toEqual(3.0)
                expect(ctx.callMethod(xp, "evaluate", listOf(PhpLiteralCell(PhpValue.PhpString.fromString("normalize-space(//bk:item[1])")))).toPhpString()).toBe("Alpha")
                expect(ctx.callMethod(xp, "evaluate", listOf(PhpLiteralCell(PhpValue.PhpString.fromString("contains(//bk:item[2], 'et') and starts-with(//bk:item[2]/@code, 'B')"))))).toBe(PhpValue.PhpBool.TRUE)
                expect(ctx.callMethod(xp, "evaluate", listOf(PhpLiteralCell(PhpValue.PhpString.fromString("not(false()) or true()"))))).toBe(PhpValue.PhpBool.TRUE)
                expect(ctx.callMethod(xp, "evaluate", listOf(PhpLiteralCell(PhpValue.PhpString.fromString("concat(substring('abcdef', 2, 3), '-', string-length('hi'))")))).toPhpString()).toBe("bcd-2")
                expect(ctx.callMethod(xp, "evaluate", listOf(PhpLiteralCell(PhpValue.PhpString.fromString("number(//bk:sec[2]/@n) >= 2 and boolean(1)"))))).toBe(PhpValue.PhpBool.TRUE)
                expect(ctx.callMethod(xp, "evaluate", listOf(PhpLiteralCell(PhpValue.PhpString.fromString("name(//bk:sec[1])")))).toPhpString()).toBe("b:sec")
                expect(ctx.callMethod(xp, "evaluate", listOf(PhpLiteralCell(PhpValue.PhpString.fromString("local-name(//bk:sec[1])")))).toPhpString()).toBe("sec")
                expect(ctx.callMethod(xp, "evaluate", listOf(PhpLiteralCell(PhpValue.PhpString.fromString("namespace-uri(//bk:sec[1])")))).toPhpString()).toBe("urn:b")

                val unionNodes = ctx.callMethod(xp, "query", listOf(PhpLiteralCell(PhpValue.PhpString.fromString("//bk:item[position()=last()] | //comment()"))))
                expect(ctx.callMethod(unionNodes, "count").toPhpInt()).toBe(3L)

                val sec1 = ctx.callMethod(ctx.callMethod(xp, "query", listOf(PhpLiteralCell(PhpValue.PhpString.fromString("//bk:sec[1]")))), "item", listOf(PhpLiteralCell(PhpValue.PhpInt(0L))))
                expect(ctx.callMethod(ctx.callMethod(xp, "query", listOf(PhpLiteralCell(PhpValue.PhpString.fromString("following-sibling::bk:sec")), PhpLiteralCell(sec1))), "count").toPhpInt()).toBe(1L)
                val sec2 = ctx.callMethod(ctx.callMethod(xp, "query", listOf(PhpLiteralCell(PhpValue.PhpString.fromString("//bk:sec[2]")))), "item", listOf(PhpLiteralCell(PhpValue.PhpInt(0L))))
                expect(ctx.callMethod(ctx.callMethod(xp, "query", listOf(PhpLiteralCell(PhpValue.PhpString.fromString("preceding-sibling::bk:sec")), PhpLiteralCell(sec2))), "count").toPhpInt()).toBe(1L)
                expect(ctx.callMethod(ctx.callMethod(xp, "query", listOf(PhpLiteralCell(PhpValue.PhpString.fromString("ancestor::lib")), PhpLiteralCell(sec2))), "count").toPhpInt()).toBe(1L)
                expect(ctx.callMethod(ctx.callMethod(xp, "query", listOf(PhpLiteralCell(PhpValue.PhpString.fromString("../bk:sec/attribute::*")), PhpLiteralCell(sec2))), "count").toPhpInt()).toBe(2L)

                ctx.close()
                engine.close()
            } finally {
                KNodeFs.rmSync(tempDir, KNodeFsRmOptions(recursive = true, force = true))
            }
        }
    }

    describe("SimpleXMLElement, SimpleXMLIterator, DOM bridge, libxml_*, and SAX xml_parser_*") {
        it("covers SimpleXML file/DOM bridge/namespaces/iteration and SAX handlers, options, and parse_into_struct") {
            val tempDir = KNodeFs.mkdtempSync(KNodePath.join(KNodeOs.tmpdir(), "kphp_sxe_cov_"))
            val sxeFile = KNodePath.join(tempDir, "sxe.xml")
            try {
                val engine = PhpEngine(extensions = listOf(XmlExtension()))
                val ctx = engine.createContext()

                val xmlStr = """
                    <root xmlns:x="urn:x" a="1" x:b="2">
                      <?pi hello?>
                      <!-- comment -->
                      <item>one</item>
                      <item>two</item>
                      <x:tag x:k="v"><sub/></x:tag>
                    </root>
                """.trimIndent()
                KNodeFs.writeFileSync(sxeFile, KNodeBuffer.from(xmlStr))

                // SimpleXMLElement constructor + saveXML(file) + simplexml_load_file + SimpleXMLIterator
                val sxe = ctx.createObject("SimpleXMLElement", listOf(PhpLiteralCell(PhpValue.PhpString.fromString(sxeFile)), PhpLiteralCell(PhpValue.PhpInt(0L)), PhpLiteralCell(PhpValue.PhpBool.TRUE)))
                expect(ctx.callMethod(sxe, "saveXML", listOf(PhpLiteralCell(PhpValue.PhpString.fromString(sxeFile))))).toBe(PhpValue.PhpBool.TRUE)
                expect((ctx.callMethod(sxe, "children", listOf(PhpLiteralCell(PhpValue.PhpString.fromString("x")), PhpLiteralCell(PhpValue.PhpBool.TRUE))) as PhpValue.PhpArray).size).toBe(1)
                expect((ctx.callMethod(sxe, "attributes", listOf(PhpLiteralCell(PhpValue.PhpString.fromString("urn:x")), PhpLiteralCell(PhpValue.PhpBool.FALSE))) as PhpValue.PhpArray)["b"]?.toPhpString()).toBe("2")
                expect((ctx.callMethod(sxe, "getNamespaces", listOf(PhpLiteralCell(PhpValue.PhpBool.TRUE))) as PhpValue.PhpArray)["x"]?.toPhpString()).toBe("urn:x")
                expect((ctx.callMethod(sxe, "getDocNamespaces", listOf(PhpLiteralCell(PhpValue.PhpBool.TRUE))) as PhpValue.PhpArray)["x"]?.toPhpString()).toBe("urn:x")

                expect(ctx.callMethod(sxe, "__isset", listOf(PhpLiteralCell(PhpValue.PhpString.fromString("item"))))).toBe(PhpValue.PhpBool.TRUE)
                expect((ctx.callMethod(sxe, "__get", listOf(PhpLiteralCell(PhpValue.PhpString.fromString("item")))) as PhpValue.PhpArray).size).toBe(2)
                ctx.callMethod(sxe, "__set", listOf(PhpLiteralCell(PhpValue.PhpString.fromString("added")), PhpLiteralCell(PhpValue.PhpString.fromString("val"))))
                expect(ctx.callMethod(ctx.callMethod(sxe, "__get", listOf(PhpLiteralCell(PhpValue.PhpString.fromString("added")))), "__toString").toPhpString()).toBe("val")

                // SimpleXMLIterator
                val sxi = ctx.callFunction("simplexml_load_file", listOf(PhpLiteralCell(PhpValue.PhpString.fromString(sxeFile)), PhpLiteralCell(PhpValue.PhpString.fromString("SimpleXMLIterator"))))
                ctx.callMethod(sxi, "rewind")
                var sawChildIter = false
                while (ctx.callMethod(sxi, "valid").isTruthy()) {
                    val key = ctx.callMethod(sxi, "key").toPhpString()
                    if (ctx.callMethod(sxi, "hasChildren").isTruthy()) {
                        sawChildIter = true
                        expect(ctx.callMethod(sxi, "getChildren")).toBeNotNull()
                    }
                    if (key == "item") expect(ctx.callMethod(sxi, "current")).toBeNotNull()
                    ctx.callMethod(sxi, "next")
                }
                expect(sawChildIter).toBe(true)

                // DOM <-> SimpleXML bridge
                val domEl = ctx.callFunction("dom_import_simplexml", listOf(PhpLiteralCell(sxe)))
                val roundSxe = ctx.callFunction("simplexml_import_dom", listOf(PhpLiteralCell(domEl)))
                expect(ctx.callMethod(roundSxe, "getName").toPhpString()).toBe("root")
                expect(ctx.callFunction("simplexml_load_file", listOf(PhpLiteralCell(PhpValue.PhpString.fromString("$tempDir/nope.xml"))))).toBe(PhpValue.PhpBool.FALSE)

                // libxml_get_last_error
                ctx.callFunction("libxml_use_internal_errors", listOf(PhpLiteralCell(PhpValue.PhpBool.TRUE)))
                ctx.callFunction("simplexml_load_string", listOf(PhpLiteralCell(PhpValue.PhpString.fromString("<bad>"))))
                val lastErr = ctx.callFunction("libxml_get_last_error") as PhpValue.PhpObject
                expect(ctx.getProperty(lastErr, "code").toPhpInt() > 0L).toBe(true)
                ctx.callFunction("libxml_clear_errors")
                expect(ctx.callFunction("libxml_get_last_error")).toBe(PhpValue.PhpBool.FALSE)

                // SAX xml_parser_create_ns, options, xml_set_object, PI/default handlers, chunked xml_parse, xml_parse_into_struct
                val saxTargetCls = PhpClassMeta(
                    name = "SaxReceiver",
                    ownMethods = linkedMapOf(
                        "onStart" to PhpMethodMeta("onStart", PhpVisibility.PUBLIC) { _, self, args ->
                            self?.writePropertyRaw("lastTag", args[1].get())
                            PhpValue.PhpNull
                        }
                    )
                )
                engine.registerClass(saxTargetCls)
                val saxTarget = ctx.createObject("SaxReceiver")

                val nsParser = ctx.callFunction("xml_parser_create_ns", listOf(PhpLiteralCell(PhpValue.PhpString.fromString("UTF-8")), PhpLiteralCell(PhpValue.PhpString.fromString("|"))))
                ctx.callFunction("xml_set_object", listOf(PhpLiteralCell(nsParser), PhpLiteralCell(saxTarget)))
                ctx.callFunction("xml_parser_set_option", listOf(PhpLiteralCell(nsParser), PhpLiteralCell(PhpValue.PhpInt(XmlExtension.XML_OPTION_CASE_FOLDING.toLong())), PhpLiteralCell(PhpValue.PhpInt(0L))))
                ctx.callFunction("xml_parser_set_option", listOf(PhpLiteralCell(nsParser), PhpLiteralCell(PhpValue.PhpInt(XmlExtension.XML_OPTION_SKIP_WHITE.toLong())), PhpLiteralCell(PhpValue.PhpInt(1L))))
                expect(ctx.callFunction("xml_parser_get_option", listOf(PhpLiteralCell(nsParser), PhpLiteralCell(PhpValue.PhpInt(XmlExtension.XML_OPTION_CASE_FOLDING.toLong())))).toPhpInt()).toBe(0L)
                expect(ctx.callFunction("xml_parser_get_option", listOf(PhpLiteralCell(nsParser), PhpLiteralCell(PhpValue.PhpInt(XmlExtension.XML_OPTION_SKIP_WHITE.toLong())))).toPhpInt()).toBe(1L)
                expect(ctx.callFunction("xml_parser_get_option", listOf(PhpLiteralCell(nsParser), PhpLiteralCell(PhpValue.PhpInt(XmlExtension.XML_OPTION_TARGET_ENCODING.toLong())))).toPhpString()).toBe("UTF-8")
                expect(ctx.callFunction("xml_parser_get_option", listOf(PhpLiteralCell(nsParser), PhpLiteralCell(PhpValue.PhpInt(999L))))).toBe(PhpValue.PhpBool.FALSE)

                val piSeen = mutableListOf<String>()
                val defSeen = mutableListOf<String>()
                ctx.callFunction("xml_set_element_handler", listOf(PhpLiteralCell(nsParser), PhpLiteralCell(PhpValue.PhpString.fromString("onStart")), PhpLiteralCell(PhpValue.PhpNull)))
                ctx.callFunction("xml_set_processing_instruction_handler", listOf(PhpLiteralCell(nsParser), PhpLiteralCell(PhpValue.PhpClosure { _, a -> piSeen.add(a[1].get().toPhpString()); PhpValue.PhpNull })))
                ctx.callFunction("xml_set_default_handler", listOf(PhpLiteralCell(nsParser), PhpLiteralCell(PhpValue.PhpClosure { _, a -> defSeen.add(a[1].get().toPhpString()); PhpValue.PhpNull })))

                expect(ctx.callFunction("xml_parse", listOf(PhpLiteralCell(nsParser), PhpLiteralCell(PhpValue.PhpString.fromString("<n:root xmlns:n=\"urn:n\"><?p d?><!--cm-->")), PhpLiteralCell(PhpValue.PhpBool.FALSE))).toPhpInt()).toBe(1L)
                expect(ctx.callFunction("xml_parse", listOf(PhpLiteralCell(nsParser), PhpLiteralCell(PhpValue.PhpString.fromString("<n:child a=\"1\">hi</n:child></n:root>")), PhpLiteralCell(PhpValue.PhpBool.TRUE))).toPhpInt()).toBe(1L)
                expect(piSeen).toEqual(listOf("p"))
                expect(defSeen.any { it.contains("cm") }).toBe(true)
                expect(ctx.getProperty(saxTarget, "lastTag").toPhpString()).toBe("urn:n|child")

                val valsRef = PhpVariableCell(PhpValue.PhpNull)
                val idxRef = PhpVariableCell(PhpValue.PhpNull)
                expect(ctx.callFunction("xml_parse_into_struct", listOf(PhpLiteralCell(nsParser), PhpLiteralCell(PhpValue.PhpString.fromString("<wrap><k a='1'>v</k></wrap>")), valsRef, idxRef)).toPhpInt()).toBe(1L)
                expect((valsRef.get() as PhpValue.PhpArray).size).toBe(3)
                expect(((idxRef.get() as PhpValue.PhpArray)["k"] as PhpValue.PhpArray).size).toBe(1)

                // SAX error reporting
                expect(ctx.callFunction("xml_parse", listOf(PhpLiteralCell(nsParser), PhpLiteralCell(PhpValue.PhpString.fromString("<broken>")), PhpLiteralCell(PhpValue.PhpBool.TRUE))).toPhpInt()).toBe(0L)
                val errCode = ctx.callFunction("xml_get_error_code", listOf(PhpLiteralCell(nsParser))).toPhpInt()
                expect(errCode > 0L).toBe(true)
                expect(ctx.callFunction("xml_error_string", listOf(PhpLiteralCell(PhpValue.PhpInt(errCode)))).toPhpString()).toContain("XML error code")
                expect(ctx.callFunction("xml_get_current_line_number", listOf(PhpLiteralCell(nsParser))).toPhpInt() >= 1L).toBe(true)
                expect(ctx.callFunction("xml_get_current_column_number", listOf(PhpLiteralCell(nsParser))).toPhpInt() >= 1L).toBe(true)
                expect(ctx.callFunction("xml_get_current_byte_index", listOf(PhpLiteralCell(nsParser))).toPhpInt() > 0L).toBe(true)
                expect(ctx.callFunction("xml_parser_free", listOf(PhpLiteralCell(nsParser)))).toBe(PhpValue.PhpBool.TRUE)

                ctx.close()
                engine.close()
            } finally {
                KNodeFs.rmSync(tempDir, KNodeFsRmOptions(recursive = true, force = true))
            }
        }

        it("registers cleanly in KphpInMemoryExtensionRegistrar") {
            val reg = KphpInMemoryExtensionRegistrar()
            XmlExtension().register(reg)
            expect(reg.invokeFunction("xml_error_string", listOf(KphpAbiValue.IntVal(0L))).asString()).toBe("No error")
            reg.shutdown()
        }
    }
}

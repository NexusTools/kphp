package com.nexustools.kphp.extensions.xml

import com.nexustools.knode.jest.dsl.JestSuite
import com.nexustools.knode.jest.dsl.JestSuiteNode
import com.nexustools.knode.jest.dsl.expect
import com.nexustools.knode.jest.dsl.jestSuite
import com.nexustools.kphp.runtime.PhpEngine
import com.nexustools.kphp.runtime.PhpLiteralCell
import com.nexustools.kphp.runtime.PhpValue

@JestSuite
val xmlExtensionTestSuite: JestSuiteNode = jestSuite("XmlExtensionSuite") {
    describe("XML 1.0 parser, SimpleXMLElement, DOMDocument, HTML bridge, DOMXPath, SAX, and libxml errors") {
        it("parses XML with SimpleXMLElement, attributes, namespaces, XPath, and mutation") {
            val engine = PhpEngine(extensions = listOf(XmlExtension()))
            val ctx = engine.createContext()

            val xml = """
                <?xml version="1.0" encoding="UTF-8"?>
                <catalog xmlns:bk="urn:books">
                  <bk:book id="1" price="12.50"><bk:title>Kotlin Systems</bk:title></bk:book>
                  <bk:book id="2" price="25.00"><bk:title>PHP Internals</bk:title></bk:book>
                </catalog>
            """.trimIndent()

            val sxe = ctx.callFunction("simplexml_load_string", listOf(PhpLiteralCell(PhpValue.PhpString.fromString(xml)))) as PhpValue.PhpObject
            expect(ctx.callMethod(sxe, "getName").toPhpString()).toBe("catalog")
            expect(ctx.callMethod(sxe, "count").toPhpInt()).toBe(2L)

            ctx.callMethod(sxe, "registerXPathNamespace", listOf(
                PhpLiteralCell(PhpValue.PhpString.fromString("b")),
                PhpLiteralCell(PhpValue.PhpString.fromString("urn:books"))
            ))
            val titles = ctx.callMethod(sxe, "xpath", listOf(PhpLiteralCell(PhpValue.PhpString.fromString("//b:book[@id='2']/b:title")))) as PhpValue.PhpArray
            expect(titles.size).toBe(1)
            expect(titles.values().first().toPhpString(ctx)).toBe("PHP Internals")

            val added = ctx.callMethod(sxe, "addChild", listOf(
                PhpLiteralCell(PhpValue.PhpString.fromString("note")),
                PhpLiteralCell(PhpValue.PhpString.fromString("checked & verified"))
            )) as PhpValue.PhpObject
            ctx.callMethod(added, "addAttribute", listOf(
                PhpLiteralCell(PhpValue.PhpString.fromString("status")),
                PhpLiteralCell(PhpValue.PhpString.fromString("ok"))
            ))
            val serialized = ctx.callMethod(sxe, "asXML").toPhpString()
            expect(serialized).toContain("<note status=\"ok\">checked &amp; verified</note>")
        }

        it("loads HTML via knode:extensions:htmlparser, supports DOMDocument mutations & DOMXPath") {
            val engine = PhpEngine(extensions = listOf(XmlExtension()))
            val ctx = engine.createContext()

            val dom = ctx.createObject("DOMDocument")
            val ok = ctx.callMethod(
                dom,
                "loadHTML",
                listOf(PhpLiteralCell(PhpValue.PhpString.fromString("<html><body><div id='hero' class='box'><span>Hello</span><b>World</b></div></body></html>")))
            )
            expect(ok.isTruthy()).toBe(true)

            val hero = ctx.callMethod(dom, "getElementById", listOf(PhpLiteralCell(PhpValue.PhpString.fromString("hero")))) as PhpValue.PhpObject
            expect(ctx.callMethod(hero, "getAttribute", listOf(PhpLiteralCell(PhpValue.PhpString.fromString("class")))).toPhpString()).toBe("box")
            expect(hero.readPropertyRaw("textContent")?.toPhpString(ctx) ?: ctx.callMethod(hero, "__get", listOf(PhpLiteralCell(PhpValue.PhpString.fromString("textContent")))).toPhpString()).toBe("HelloWorld")

            val xpath = ctx.createObject("DOMXPath", listOf(PhpLiteralCell(dom)))
            val matched = ctx.callMethod(xpath, "query", listOf(PhpLiteralCell(PhpValue.PhpString.fromString("//div[@id='hero']/b")))) as PhpValue.PhpObject
            expect(ctx.callMethod(matched, "count").toPhpInt()).toBe(1L)
            val bold = ctx.callMethod(matched, "item", listOf(PhpLiteralCell(PhpValue.PhpInt(0L)))) as PhpValue.PhpObject
            expect(ctx.callMethod(bold, "__get", listOf(PhpLiteralCell(PhpValue.PhpString.fromString("tagName")))).toPhpString()).toBe("b")

            val created = ctx.callMethod(dom, "createElement", listOf(
                PhpLiteralCell(PhpValue.PhpString.fromString("p")),
                PhpLiteralCell(PhpValue.PhpString.fromString("Appended"))
            )) as PhpValue.PhpObject
            ctx.callMethod(hero, "appendChild", listOf(PhpLiteralCell(created)))
            expect(ctx.callMethod(dom, "saveHTML").toPhpString()).toContain("<p>Appended</p>")
        }

        it("supports SAX xml_parse callbacks and structured libxml_use_internal_errors diagnostics") {
            val engine = PhpEngine(extensions = listOf(XmlExtension()))
            val ctx = engine.createContext()

            val events = mutableListOf<String>()
            val parser = ctx.callFunction("xml_parser_create") as PhpValue.PhpObject
            val startCb = PhpValue.PhpClosure { _, args ->
                val tag = args.getOrNull(1)?.get()?.toPhpString() ?: ""
                events.add("+$tag")
                PhpValue.PhpNull
            }
            val endCb = PhpValue.PhpClosure { _, args ->
                val tag = args.getOrNull(1)?.get()?.toPhpString() ?: ""
                events.add("-$tag")
                PhpValue.PhpNull
            }
            val dataCb = PhpValue.PhpClosure { _, args ->
                val text = args.getOrNull(1)?.get()?.toPhpString()?.trim() ?: ""
                if (text.isNotEmpty()) events.add("=$text")
                PhpValue.PhpNull
            }
            ctx.callFunction("xml_set_element_handler", listOf(PhpLiteralCell(parser), PhpLiteralCell(startCb), PhpLiteralCell(endCb)))
            ctx.callFunction("xml_set_character_data_handler", listOf(PhpLiteralCell(parser), PhpLiteralCell(dataCb)))
            val saxOk = ctx.callFunction("xml_parse", listOf(
                PhpLiteralCell(parser),
                PhpLiteralCell(PhpValue.PhpString.fromString("<root><item>abc</item></root>")),
                PhpLiteralCell(PhpValue.PhpBool.TRUE)
            ))
            expect(saxOk.toPhpInt()).toBe(1L)
            expect(events).toEqual(listOf("+ROOT", "+ITEM", "=abc", "-ITEM", "-ROOT"))

            ctx.callFunction("libxml_use_internal_errors", listOf(PhpLiteralCell(PhpValue.PhpBool.TRUE)))
            ctx.callFunction("libxml_clear_errors")
            val badDom = ctx.createObject("DOMDocument")
            val loadOk = ctx.callMethod(badDom, "loadXML", listOf(PhpLiteralCell(PhpValue.PhpString.fromString("<root><broken></wrong></root>"))))
            expect(loadOk.isTruthy()).toBe(false)
            val errors = ctx.callFunction("libxml_get_errors") as PhpValue.PhpArray
            expect(errors.size).toBe(1)
        }
    }
}

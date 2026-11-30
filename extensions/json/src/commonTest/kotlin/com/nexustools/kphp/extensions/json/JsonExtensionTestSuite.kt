package com.nexustools.kphp.extensions.json

import com.nexustools.knode.jest.dsl.JestSuite
import com.nexustools.knode.jest.dsl.JestSuiteNode
import com.nexustools.knode.jest.dsl.expect
import com.nexustools.knode.jest.dsl.jestSuite
import com.nexustools.kphp.runtime.PhpClassMeta
import com.nexustools.kphp.runtime.PhpEngine
import com.nexustools.kphp.runtime.PhpLiteralCell
import com.nexustools.kphp.runtime.PhpMethodMeta
import com.nexustools.kphp.runtime.PhpThrowable
import com.nexustools.kphp.runtime.PhpValue
import com.nexustools.kphp.runtime.PhpVisibility

@JestSuite
val jsonExtensionTestSuite: JestSuiteNode = jestSuite("JsonExtensionSuite") {
    describe("RFC 8259 json_encode, json_decode, json_validate, and JsonSerializable") {
        it("encodes arrays, objects, numeric checks, slashes, unicode, hex flags, and JsonSerializable") {
            val engine = PhpEngine(extensions = listOf(JsonExtension()))
            val ctx = engine.createContext()

            val arr = PhpValue.PhpArray.assocOf(
                "url" to PhpValue.PhpString.fromString("https://example.com/a<b&c>"),
                "num" to PhpValue.PhpString.fromString("42"),
                "emoji" to PhpValue.PhpString.fromString("café")
            )
            val encodedDefault = ctx.callFunction("json_encode", listOf(PhpLiteralCell(arr))).toPhpString()
            expect(encodedDefault).toContain("https:\\/\\/example.com")
            expect(encodedDefault).toContain("\\u00e9")

            val flags = JsonCodec.JSON_UNESCAPED_SLASHES or JsonCodec.JSON_UNESCAPED_UNICODE or JsonCodec.JSON_NUMERIC_CHECK
            val encodedFlags = ctx.callFunction(
                "json_encode",
                listOf(PhpLiteralCell(arr), PhpLiteralCell(PhpValue.PhpInt(flags.toLong())))
            ).toPhpString()
            expect(encodedFlags).toContain("https://example.com")
            expect(encodedFlags).toContain("\"num\":42")
            expect(encodedFlags).toContain("café")

            val forcedObj = ctx.callFunction(
                "json_encode",
                listOf(
                    PhpLiteralCell(PhpValue.PhpArray.listOf(PhpValue.PhpInt(10L), PhpValue.PhpInt(20L))),
                    PhpLiteralCell(PhpValue.PhpInt(JsonCodec.JSON_FORCE_OBJECT.toLong()))
                )
            ).toPhpString()
            expect(forcedObj).toBe("{\"0\":10,\"1\":20}")

            val jsonSerIface = engine.interfaces["jsonserializable"]!!
            val itemCls = PhpClassMeta(
                name = "JsonItem",
                interfaces = listOf(jsonSerIface),
                ownMethods = mapOf(
                    "jsonserialize" to PhpMethodMeta("jsonSerialize", PhpVisibility.PUBLIC) { _, _, _ ->
                        PhpValue.PhpArray.assocOf("kind" to PhpValue.PhpString.fromString("custom"))
                    }
                )
            )
            val itemObj = itemCls.instantiate(ctx)
            expect(ctx.callFunction("json_encode", listOf(PhpLiteralCell(itemObj))).toPhpString()).toBe("{\"kind\":\"custom\"}")
        }

        it("decodes JSON into associative arrays or stdClass objects and validates errors") {
            val engine = PhpEngine(extensions = listOf(JsonExtension()))
            val ctx = engine.createContext()

            val input = "{\"name\":\"Ada\",\"scores\":[10,20.5],\"ok\":true,\"nil\":null}"
            val decodedAssoc = ctx.callFunction(
                "json_decode",
                listOf(PhpLiteralCell(PhpValue.PhpString.fromString(input)), PhpLiteralCell(PhpValue.PhpBool.TRUE))
            ) as PhpValue.PhpArray
            expect(decodedAssoc["name"]?.toPhpString()).toBe("Ada")
            expect((decodedAssoc["scores"] as PhpValue.PhpArray)[1L]?.toPhpFloat()).toBe(20.5)
            expect(decodedAssoc["ok"]?.isTruthy()).toBe(true)
            expect(decodedAssoc["nil"]).toBe(PhpValue.PhpNull)
            expect(ctx.callFunction("json_last_error").toPhpInt()).toBe(0L)

            val decodedObj = ctx.callFunction(
                "json_decode",
                listOf(PhpLiteralCell(PhpValue.PhpString.fromString(input)))
            ) as PhpValue.PhpObject
            expect(ctx.getProperty(decodedObj, "name").toPhpString()).toBe("Ada")

            expect(ctx.callFunction("json_validate", listOf(PhpLiteralCell(PhpValue.PhpString.fromString(input)))).isTruthy()).toBe(true)
            expect(ctx.callFunction("json_validate", listOf(PhpLiteralCell(PhpValue.PhpString.fromString("{bad,}")))).isTruthy()).toBe(false)
            expect(ctx.callFunction("json_last_error").toPhpInt()).toBe(JsonCodec.JSON_ERROR_SYNTAX.toLong())

            var threw = false
            try {
                ctx.callFunction(
                    "json_decode",
                    listOf(
                        PhpLiteralCell(PhpValue.PhpString.fromString("{bad")),
                        PhpLiteralCell(PhpValue.PhpBool.TRUE),
                        PhpLiteralCell(PhpValue.PhpInt(512L)),
                        PhpLiteralCell(PhpValue.PhpInt(JsonCodec.JSON_THROW_ON_ERROR.toLong()))
                    )
                )
            } catch (_: PhpThrowable) {
                threw = true
            }
            expect(threw).toBe(true)
        }
    }
}

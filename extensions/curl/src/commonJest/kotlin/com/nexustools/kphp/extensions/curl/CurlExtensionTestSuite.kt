package com.nexustools.kphp.extensions.curl

import com.nexustools.knode.buffer.KNodeBuffer
import com.nexustools.knode.jest.dsl.JestSuite
import com.nexustools.knode.jest.dsl.JestSuiteNode
import com.nexustools.knode.jest.dsl.expect
import com.nexustools.knode.jest.dsl.jestSuite
import com.nexustools.knode.loop.KNodeEventLoop
import com.nexustools.knode.modules.http.KNodeHttp
import com.nexustools.knode.promise.KNodePromise
import com.nexustools.kphp.runtime.KphpAsyncBridge
import com.nexustools.kphp.runtime.PhpEngine
import com.nexustools.kphp.runtime.PhpLiteralCell
import com.nexustools.kphp.runtime.PhpValue
import com.nexustools.kphp.runtime.PhpVariableCell

@JestSuite
val curlExtensionTestSuite: JestSuiteNode = jestSuite("CurlExtensionSuite") {
    describe("cURL HTTP client against real local KNodeHttp loopback server") {
        it("supports GET, POST, custom headers, cookies, redirects, curl_getinfo, and curl_multi_*") {
            val server = KNodeHttp.createServer { req, res ->
                val path = req.url ?: "/"
                val bodyChunks = mutableListOf<String>()
                req.onData { chunk -> bodyChunks.add(chunk.toString()) }
                req.onEnd {
                    when (path) {
                        "/hello" -> {
                            res.writeHead(200, headers = mapOf("Content-Type" to "text/plain"))
                            res.end(KNodeBuffer.from("hello-curl:${req.headers["x-custom"] ?: ""}:${req.headers["cookie"] ?: ""}"))
                        }
                        "/redirect" -> {
                            res.writeHead(302, headers = mapOf(
                                "Location" to "/final",
                                "Set-Cookie" to "session=abc123; Path=/"
                            ))
                            res.end()
                        }
                        "/final" -> {
                            res.writeHead(200, headers = mapOf("Content-Type" to "application/json"))
                            res.end(KNodeBuffer.from("{\"cookie\":\"${req.headers["cookie"] ?: ""}\"}"))
                        }
                        "/post" -> {
                            res.writeHead(201, headers = mapOf("Content-Type" to "text/plain"))
                            res.end(KNodeBuffer.from("${req.method}:${bodyChunks.joinToString("")}"))
                        }
                        else -> {
                            res.writeHead(404)
                            res.end(KNodeBuffer.from("not-found"))
                        }
                    }
                }
            }

            val loop = KNodeEventLoop.current()
            var listening = false
            val listenPromise = KNodePromise<Unit>(loop) { resolve, _ ->
                loop.withCurrent {
                    server.listen(0, "127.0.0.1") {
                        listening = true
                        resolve(Unit)
                    }
                }
            }
            KphpAsyncBridge.awaitPromise(listenPromise, 5_000L)
            expect(listening).toBe(true)

            val port = server.address()!!.port
            val baseUrl = "http://127.0.0.1:$port"

            try {
                val engine = PhpEngine(extensions = listOf(CurlExtension()))
                val ctx = engine.createContext()

                // 1. GET with custom header and cookie
                val ch1 = ctx.callFunction("curl_init", listOf(PhpLiteralCell(PhpValue.PhpString.fromString("$baseUrl/hello"))))
                ctx.callFunction("curl_setopt_array", listOf(
                    PhpLiteralCell(ch1),
                    PhpLiteralCell(PhpValue.PhpArray().apply {
                        set(CurlExtension.CURLOPT_RETURNTRANSFER.toLong(), PhpValue.PhpBool.TRUE)
                        set(CurlExtension.CURLOPT_HTTPHEADER.toLong(), PhpValue.PhpArray.listOf(PhpValue.PhpString.fromString("X-Custom: kphp")))
                        set(CurlExtension.CURLOPT_COOKIE.toLong(), PhpValue.PhpString.fromString("lang=en"))
                    })
                ))
                val r1 = ctx.callFunction("curl_exec", listOf(PhpLiteralCell(ch1))).toPhpString()
                expect(r1).toBe("hello-curl:kphp:lang=en")
                expect(ctx.callFunction("curl_getinfo", listOf(PhpLiteralCell(ch1), PhpLiteralCell(PhpValue.PhpInt(CurlExtension.CURLINFO_HTTP_CODE.toLong())))).toPhpInt()).toBe(200L)
                expect(ctx.callFunction("curl_errno", listOf(PhpLiteralCell(ch1))).toPhpInt()).toBe(0L)
                ctx.callFunction("curl_close", listOf(PhpLiteralCell(ch1)))

                // 2. Follow 302 redirect preserving Set-Cookie
                val ch2 = ctx.callFunction("curl_init", listOf(PhpLiteralCell(PhpValue.PhpString.fromString("$baseUrl/redirect"))))
                ctx.callFunction("curl_setopt", listOf(PhpLiteralCell(ch2), PhpLiteralCell(PhpValue.PhpInt(CurlExtension.CURLOPT_RETURNTRANSFER.toLong())), PhpLiteralCell(PhpValue.PhpBool.TRUE)))
                ctx.callFunction("curl_setopt", listOf(PhpLiteralCell(ch2), PhpLiteralCell(PhpValue.PhpInt(CurlExtension.CURLOPT_FOLLOWLOCATION.toLong())), PhpLiteralCell(PhpValue.PhpBool.TRUE)))
                val r2 = ctx.callFunction("curl_exec", listOf(PhpLiteralCell(ch2))).toPhpString()
                expect(r2).toBe("{\"cookie\":\"session=abc123\"}")
                expect(ctx.callFunction("curl_getinfo", listOf(PhpLiteralCell(ch2), PhpLiteralCell(PhpValue.PhpInt(CurlExtension.CURLINFO_EFFECTIVE_URL.toLong())))).toPhpString()).toBe("$baseUrl/final")
                expect(ctx.callFunction("curl_getinfo", listOf(PhpLiteralCell(ch2), PhpLiteralCell(PhpValue.PhpInt(CurlExtension.CURLINFO_REDIRECT_COUNT.toLong())))).toPhpInt()).toBe(1L)
                ctx.callFunction("curl_close", listOf(PhpLiteralCell(ch2)))

                // 3. POST with array fields
                val ch3 = ctx.callFunction("curl_init", listOf(PhpLiteralCell(PhpValue.PhpString.fromString("$baseUrl/post"))))
                ctx.callFunction("curl_setopt", listOf(PhpLiteralCell(ch3), PhpLiteralCell(PhpValue.PhpInt(CurlExtension.CURLOPT_RETURNTRANSFER.toLong())), PhpLiteralCell(PhpValue.PhpBool.TRUE)))
                ctx.callFunction("curl_setopt", listOf(PhpLiteralCell(ch3), PhpLiteralCell(PhpValue.PhpInt(CurlExtension.CURLOPT_POST.toLong())), PhpLiteralCell(PhpValue.PhpBool.TRUE)))
                ctx.callFunction("curl_setopt", listOf(
                    PhpLiteralCell(ch3),
                    PhpLiteralCell(PhpValue.PhpInt(CurlExtension.CURLOPT_POSTFIELDS.toLong())),
                    PhpLiteralCell(PhpValue.PhpArray.assocOf("a" to PhpValue.PhpString.fromString("1"), "b" to PhpValue.PhpString.fromString("two")))
                ))
                val r3 = ctx.callFunction("curl_exec", listOf(PhpLiteralCell(ch3))).toPhpString()
                expect(r3).toBe("POST:a=1&b=two")
                expect(ctx.callFunction("curl_getinfo", listOf(PhpLiteralCell(ch3), PhpLiteralCell(PhpValue.PhpInt(CurlExtension.CURLINFO_HTTP_CODE.toLong())))).toPhpInt()).toBe(201L)

                // 4. curl_multi_* batch execution
                val mChA = ctx.callFunction("curl_init", listOf(PhpLiteralCell(PhpValue.PhpString.fromString("$baseUrl/hello"))))
                ctx.callFunction("curl_setopt", listOf(PhpLiteralCell(mChA), PhpLiteralCell(PhpValue.PhpInt(CurlExtension.CURLOPT_RETURNTRANSFER.toLong())), PhpLiteralCell(PhpValue.PhpBool.TRUE)))
                val mChB = ctx.callFunction("curl_init", listOf(PhpLiteralCell(PhpValue.PhpString.fromString("$baseUrl/missing"))))
                ctx.callFunction("curl_setopt", listOf(PhpLiteralCell(mChB), PhpLiteralCell(PhpValue.PhpInt(CurlExtension.CURLOPT_RETURNTRANSFER.toLong())), PhpLiteralCell(PhpValue.PhpBool.TRUE)))

                val mh = ctx.callFunction("curl_multi_init")
                ctx.callFunction("curl_multi_add_handle", listOf(PhpLiteralCell(mh), PhpLiteralCell(mChA)))
                ctx.callFunction("curl_multi_add_handle", listOf(PhpLiteralCell(mh), PhpLiteralCell(mChB)))
                val runningRef = PhpVariableCell(PhpValue.PhpInt(0L))
                ctx.callFunction("curl_multi_exec", listOf(PhpLiteralCell(mh), runningRef))
                expect(runningRef.get().toPhpInt()).toBe(0L)
                expect(ctx.callFunction("curl_multi_getcontent", listOf(PhpLiteralCell(mChA))).toPhpString()).toBe("hello-curl::")
                expect(ctx.callFunction("curl_multi_getcontent", listOf(PhpLiteralCell(mChB))).toPhpString()).toBe("not-found")
                val info1 = ctx.callFunction("curl_multi_info_read", listOf(PhpLiteralCell(mh))) as PhpValue.PhpArray
                expect(info1["result"]?.toPhpInt()).toBe(0L)
                ctx.callFunction("curl_multi_close", listOf(PhpLiteralCell(mh)))
            } finally {
                val closePromise = server.close()
                KphpAsyncBridge.awaitPromise(closePromise, 5_000L)
            }
        }
    }
}

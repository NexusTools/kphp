package com.nexustools.kphp.extensions.curl

import com.nexustools.knode.buffer.KNodeBuffer
import com.nexustools.knode.jest.dsl.JestSuite
import com.nexustools.knode.jest.dsl.JestSuiteNode
import com.nexustools.knode.jest.dsl.expect
import com.nexustools.knode.jest.dsl.jestSuite
import com.nexustools.knode.loop.KNodeEventLoop
import com.nexustools.knode.modules.http.KNodeHttp
import com.nexustools.knode.modules.zlib.KNodeZlib
import com.nexustools.knode.promise.KNodePromise
import com.nexustools.kphp.abi.KphpAbiValue
import com.nexustools.kphp.abi.KphpInMemoryExtensionRegistrar
import com.nexustools.kphp.runtime.KphpAsyncBridge
import com.nexustools.kphp.runtime.PhpEngine
import com.nexustools.kphp.runtime.PhpLiteralCell
import com.nexustools.kphp.runtime.PhpValue
import com.nexustools.kphp.runtime.PhpVariableCell

@JestSuite
val curlCoverageClosureSuite: JestSuiteNode = jestSuite("CurlCoverageClosureSuite") {
    describe("CurlExtension security rejections, error codes, redirects, compression, callbacks, and multi handle ops") {
        it("rejects CR/LF/NUL injection, non-HTTP schemes, unsafe redirects, and covers options, zlib, callbacks, and timeouts") {
            val server = KNodeHttp.createServer { req, res ->
                val path = req.url ?: "/"
                val bodyChunks = mutableListOf<String>()
                req.onData { chunk -> bodyChunks.add(chunk.toString()) }
                req.onEnd {
                    when (path) {
                        "/echo" -> {
                            res.writeHead(200, headers = mapOf(
                                "Content-Type" to "text/plain",
                                "X-Method" to (req.method ?: "GET"),
                                "X-Auth" to (req.headers["authorization"] ?: "")
                            ))
                            res.end(KNodeBuffer.from("${req.method}|${req.headers["user-agent"] ?: ""}|${req.headers["referer"] ?: ""}|${req.headers["authorization"] ?: ""}|${bodyChunks.joinToString("")}"))
                        }
                        "/gzip" -> {
                            res.writeHead(200, headers = mapOf("Content-Encoding" to "gzip", "Content-Type" to "text/plain"))
                            res.end(KNodeZlib.gzipSync(KNodeBuffer.from("gzipped-ok")))
                        }
                        "/deflate" -> {
                            res.writeHead(200, headers = mapOf("Content-Encoding" to "deflate", "Content-Type" to "text/plain"))
                            res.end(KNodeZlib.deflateSync(KNodeBuffer.from("deflated-ok")))
                        }
                        "/unsafe-redirect" -> {
                            res.writeHead(302, headers = mapOf("Location" to "file:///etc/passwd"))
                            res.end()
                        }
                        "/loop-1" -> {
                            res.writeHead(302, headers = mapOf("Location" to "/loop-2"))
                            res.end()
                        }
                        "/loop-2" -> {
                            res.writeHead(302, headers = mapOf("Location" to "/echo"))
                            res.end()
                        }
                        "/post-redir" -> {
                            res.writeHead(302, headers = mapOf("Location" to "/echo"))
                            res.end()
                        }
                        "/slow" -> {
                            KNodeEventLoop.current().setTimeout(400L) {
                                res.writeHead(200)
                                res.end(KNodeBuffer.from("late"))
                            }.unref()
                        }
                        else -> {
                            res.writeHead(404)
                            res.end(KNodeBuffer.from("missing"))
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

                // curl_version & curl_strerror across all error codes
                val ver = ctx.callFunction("curl_version") as PhpValue.PhpArray
                expect(ver["version"]?.toPhpString()).toBe("8.5.0-knode")
                for (code in listOf(
                    CurlExtension.CURLE_OK,
                    CurlExtension.CURLE_UNSUPPORTED_PROTOCOL,
                    CurlExtension.CURLE_URL_MALFORMAT,
                    CurlExtension.CURLE_COULDNT_RESOLVE_HOST,
                    CurlExtension.CURLE_COULDNT_CONNECT,
                    CurlExtension.CURLE_OPERATION_TIMEDOUT,
                    CurlExtension.CURLE_TOO_MANY_REDIRECTS,
                    999
                )) {
                    expect(ctx.callFunction("curl_strerror", listOf(PhpLiteralCell(PhpValue.PhpInt(code.toLong())))).toPhpString().isNotEmpty()).toBe(true)
                }

                // CR/LF/NUL URL rejection on curl_init and curl_setopt
                val badInit = ctx.callFunction("curl_init", listOf(PhpLiteralCell(PhpValue.PhpString.fromString("http://127.0.0.1/a\r\nb"))))
                expect(ctx.callFunction("curl_errno", listOf(PhpLiteralCell(badInit))).toPhpInt()).toBe(CurlExtension.CURLE_URL_MALFORMAT.toLong())
                expect(ctx.callFunction("curl_error", listOf(PhpLiteralCell(badInit))).toPhpString()).toContain("control")
                expect(ctx.callFunction("curl_exec", listOf(PhpLiteralCell(badInit)))).toBe(PhpValue.PhpBool.FALSE)

                val ch = ctx.callFunction("curl_init", listOf(PhpLiteralCell(PhpValue.PhpString.fromString("$baseUrl/echo"))))
                expect(ctx.callFunction("curl_setopt", listOf(PhpLiteralCell(ch), PhpLiteralCell(PhpValue.PhpInt(CurlExtension.CURLOPT_URL.toLong())), PhpLiteralCell(PhpValue.PhpString.fromString("http://127.0.0.1/\u0000"))))).toBe(PhpValue.PhpBool.FALSE)
                expect(ctx.callFunction("curl_setopt", listOf(PhpLiteralCell(ch), PhpLiteralCell(PhpValue.PhpInt(CurlExtension.CURLOPT_HTTPHEADER.toLong())), PhpLiteralCell(PhpValue.PhpArray.listOf(PhpValue.PhpString.fromString("X-Bad: a\r\nInjected: b")))))).toBe(PhpValue.PhpBool.FALSE)
                expect(ctx.callFunction("curl_setopt", listOf(PhpLiteralCell(ch), PhpLiteralCell(PhpValue.PhpInt(CurlExtension.CURLOPT_CUSTOMREQUEST.toLong())), PhpLiteralCell(PhpValue.PhpString.fromString("GET\r\n"))))).toBe(PhpValue.PhpBool.FALSE)
                expect(ctx.callFunction("curl_setopt", listOf(PhpLiteralCell(ch), PhpLiteralCell(PhpValue.PhpInt(CurlExtension.CURLOPT_USERAGENT.toLong())), PhpLiteralCell(PhpValue.PhpString.fromString("ua\n"))))).toBe(PhpValue.PhpBool.FALSE)
                expect(ctx.callFunction("curl_setopt", listOf(PhpLiteralCell(ch), PhpLiteralCell(PhpValue.PhpInt(CurlExtension.CURLOPT_REFERER.toLong())), PhpLiteralCell(PhpValue.PhpString.fromString("ref\r"))))).toBe(PhpValue.PhpBool.FALSE)
                expect(ctx.callFunction("curl_setopt", listOf(PhpLiteralCell(ch), PhpLiteralCell(PhpValue.PhpInt(CurlExtension.CURLOPT_COOKIE.toLong())), PhpLiteralCell(PhpValue.PhpString.fromString("c=1\n"))))).toBe(PhpValue.PhpBool.FALSE)
                expect(ctx.callFunction("curl_setopt", listOf(PhpLiteralCell(ch), PhpLiteralCell(PhpValue.PhpInt(CurlExtension.CURLOPT_USERPWD.toLong())), PhpLiteralCell(PhpValue.PhpString.fromString("u:p\r"))))).toBe(PhpValue.PhpBool.FALSE)
                expect(ctx.callFunction("curl_setopt", listOf(PhpLiteralCell(ch), PhpLiteralCell(PhpValue.PhpInt(CurlExtension.CURLOPT_ENCODING.toLong())), PhpLiteralCell(PhpValue.PhpString.fromString("gzip\n"))))).toBe(PhpValue.PhpBool.FALSE)

                // Non-HTTP scheme rejection
                val fileCh = ctx.callFunction("curl_init", listOf(PhpLiteralCell(PhpValue.PhpString.fromString("file:///etc/passwd"))))
                expect(ctx.callFunction("curl_exec", listOf(PhpLiteralCell(fileCh)))).toBe(PhpValue.PhpBool.FALSE)
                expect(ctx.callFunction("curl_errno", listOf(PhpLiteralCell(fileCh))).toPhpInt()).toBe(CurlExtension.CURLE_UNSUPPORTED_PROTOCOL.toLong())

                // Unsafe redirect to file:// blocked
                val redirUnsafe = ctx.callFunction("curl_init", listOf(PhpLiteralCell(PhpValue.PhpString.fromString("$baseUrl/unsafe-redirect"))))
                ctx.callFunction("curl_setopt", listOf(PhpLiteralCell(redirUnsafe), PhpLiteralCell(PhpValue.PhpInt(CurlExtension.CURLOPT_FOLLOWLOCATION.toLong())), PhpLiteralCell(PhpValue.PhpBool.TRUE)))
                expect(ctx.callFunction("curl_exec", listOf(PhpLiteralCell(redirUnsafe)))).toBe(PhpValue.PhpBool.FALSE)
                expect(ctx.callFunction("curl_errno", listOf(PhpLiteralCell(redirUnsafe))).toPhpInt()).toBe(CurlExtension.CURLE_UNSUPPORTED_PROTOCOL.toLong())

                // Too many redirects
                val redirLoop = ctx.callFunction("curl_init", listOf(PhpLiteralCell(PhpValue.PhpString.fromString("$baseUrl/loop-1"))))
                ctx.callFunction("curl_setopt_array", listOf(PhpLiteralCell(redirLoop), PhpLiteralCell(PhpValue.PhpArray.assocOf(
                    CurlExtension.CURLOPT_FOLLOWLOCATION.toString() to PhpValue.PhpBool.TRUE,
                    CurlExtension.CURLOPT_MAXREDIRS.toString() to PhpValue.PhpInt(1L),
                    CurlExtension.CURLOPT_RETURNTRANSFER.toString() to PhpValue.PhpBool.TRUE
                ))))
                expect(ctx.callFunction("curl_exec", listOf(PhpLiteralCell(redirLoop)))).toBe(PhpValue.PhpBool.FALSE)
                expect(ctx.callFunction("curl_errno", listOf(PhpLiteralCell(redirLoop))).toPhpInt()).toBe(CurlExtension.CURLE_TOO_MANY_REDIRECTS.toLong())

                // POST 302 redirect converts to GET
                val postRedir = ctx.callFunction("curl_init", listOf(PhpLiteralCell(PhpValue.PhpString.fromString("$baseUrl/post-redir"))))
                ctx.callFunction("curl_setopt_array", listOf(PhpLiteralCell(postRedir), PhpLiteralCell(PhpValue.PhpArray.assocOf(
                    CurlExtension.CURLOPT_POST.toString() to PhpValue.PhpBool.TRUE,
                    CurlExtension.CURLOPT_POSTFIELDS.toString() to PhpValue.PhpString.fromString("raw-body"),
                    CurlExtension.CURLOPT_FOLLOWLOCATION.toString() to PhpValue.PhpBool.TRUE,
                    CurlExtension.CURLOPT_RETURNTRANSFER.toString() to PhpValue.PhpBool.TRUE
                ))))
                expect(ctx.callFunction("curl_exec", listOf(PhpLiteralCell(postRedir))).toPhpString().startsWith("GET|")).toBe(true)

                // Custom request + header/write callbacks + includeHeader + basic auth + UA + referer + encoding + getinfo all
                val seenHeaders = mutableListOf<String>()
                val seenBodies = mutableListOf<String>()
                ctx.callFunction("curl_setopt_array", listOf(PhpLiteralCell(ch), PhpLiteralCell(PhpValue.PhpArray.assocOf(
                    CurlExtension.CURLOPT_RETURNTRANSFER.toString() to PhpValue.PhpBool.TRUE,
                    CurlExtension.CURLOPT_HEADER.toString() to PhpValue.PhpBool.TRUE,
                    CurlExtension.CURLOPT_CUSTOMREQUEST.toString() to PhpValue.PhpString.fromString("PUT"),
                    CurlExtension.CURLOPT_POSTFIELDS.toString() to PhpValue.PhpString.fromString("payload"),
                    CurlExtension.CURLOPT_USERAGENT.toString() to PhpValue.PhpString.fromString("KphpAgent/1"),
                    CurlExtension.CURLOPT_REFERER.toString() to PhpValue.PhpString.fromString("https://ref.test/"),
                    CurlExtension.CURLOPT_USERPWD.toString() to PhpValue.PhpString.fromString("ada:secret"),
                    CurlExtension.CURLOPT_ENCODING.toString() to PhpValue.PhpString.fromString("gzip, deflate"),
                    CurlExtension.CURLOPT_TIMEOUT.toString() to PhpValue.PhpInt(5L),
                    CurlExtension.CURLOPT_CONNECTTIMEOUT.toString() to PhpValue.PhpInt(5L),
                    CurlExtension.CURLOPT_SSL_VERIFYPEER.toString() to PhpValue.PhpBool.FALSE,
                    CurlExtension.CURLOPT_SSL_VERIFYHOST.toString() to PhpValue.PhpBool.FALSE,
                    CurlExtension.CURLOPT_HEADERFUNCTION.toString() to PhpValue.PhpClosure { _, args ->
                        seenHeaders.add(args[1].get().toPhpString())
                        PhpValue.PhpInt(args[1].get().toPhpString().length.toLong())
                    },
                    CurlExtension.CURLOPT_WRITEFUNCTION.toString() to PhpValue.PhpClosure { _, args ->
                        seenBodies.add(args[1].get().toPhpString())
                        PhpValue.PhpInt(args[1].get().toPhpString().length.toLong())
                    }
                ))))
                val putRes = ctx.callFunction("curl_exec", listOf(PhpLiteralCell(ch))).toPhpString()
                expect(putRes).toContain("HTTP/1.1 200")
                expect(putRes).toContain("PUT|KphpAgent/1|https://ref.test/|Basic ")
                expect(putRes).toContain("|payload")
                expect(seenHeaders.isNotEmpty()).toBe(true)
                expect(seenBodies.single()).toContain("PUT|KphpAgent/1")

                val infoAll = ctx.callFunction("curl_getinfo", listOf(PhpLiteralCell(ch))) as PhpValue.PhpArray
                expect(infoAll["http_code"]?.toPhpInt()).toBe(200L)
                expect(ctx.callFunction("curl_getinfo", listOf(PhpLiteralCell(ch), PhpLiteralCell(PhpValue.PhpInt(CurlExtension.CURLINFO_HEADER_SIZE.toLong())))).toPhpInt() > 0L).toBe(true)
                expect(ctx.callFunction("curl_getinfo", listOf(PhpLiteralCell(ch), PhpLiteralCell(PhpValue.PhpInt(CurlExtension.CURLINFO_SIZE_DOWNLOAD.toLong())))).toPhpInt() > 0L).toBe(true)
                expect(ctx.callFunction("curl_getinfo", listOf(PhpLiteralCell(ch), PhpLiteralCell(PhpValue.PhpInt(CurlExtension.CURLINFO_CONTENT_TYPE.toLong())))).toPhpString()).toBe("text/plain")
                expect(ctx.callFunction("curl_getinfo", listOf(PhpLiteralCell(ch), PhpLiteralCell(PhpValue.PhpInt(CurlExtension.CURLINFO_TOTAL_TIME.toLong())))).toPhpFloat() >= 0.0).toBe(true)
                expect(ctx.callFunction("curl_getinfo", listOf(PhpLiteralCell(ch), PhpLiteralCell(PhpValue.PhpInt(999999L))))).toBe(PhpValue.PhpBool.FALSE)

                // Copy handle, reset handle, NOBODY (HEAD), RETURNTRANSFER=false (echoes), gzip & deflate
                val copied = ctx.callFunction("curl_copy_handle", listOf(PhpLiteralCell(ch)))
                ctx.callFunction("curl_setopt", listOf(PhpLiteralCell(copied), PhpLiteralCell(PhpValue.PhpInt(CurlExtension.CURLOPT_URL.toLong())), PhpLiteralCell(PhpValue.PhpString.fromString("$baseUrl/gzip"))))
                ctx.callFunction("curl_setopt", listOf(PhpLiteralCell(copied), PhpLiteralCell(PhpValue.PhpInt(CurlExtension.CURLOPT_CUSTOMREQUEST.toLong())), PhpLiteralCell(PhpValue.PhpNull)))
                ctx.callFunction("curl_setopt", listOf(PhpLiteralCell(copied), PhpLiteralCell(PhpValue.PhpInt(CurlExtension.CURLOPT_HEADER.toLong())), PhpLiteralCell(PhpValue.PhpBool.FALSE)))
                expect(ctx.callFunction("curl_exec", listOf(PhpLiteralCell(copied))).toPhpString()).toBe("gzipped-ok")

                ctx.callFunction("curl_setopt", listOf(PhpLiteralCell(copied), PhpLiteralCell(PhpValue.PhpInt(CurlExtension.CURLOPT_URL.toLong())), PhpLiteralCell(PhpValue.PhpString.fromString("$baseUrl/deflate"))))
                ctx.callFunction("curl_setopt", listOf(PhpLiteralCell(copied), PhpLiteralCell(PhpValue.PhpInt(CurlExtension.CURLOPT_RETURNTRANSFER.toLong())), PhpLiteralCell(PhpValue.PhpBool.FALSE)))
                expect(ctx.callFunction("curl_exec", listOf(PhpLiteralCell(copied)))).toBe(PhpValue.PhpBool.TRUE)
                expect(ctx.outputText).toBe("deflated-ok")

                ctx.callFunction("curl_reset", listOf(PhpLiteralCell(copied)))
                expect(ctx.callFunction("curl_exec", listOf(PhpLiteralCell(copied)))).toBe(PhpValue.PhpBool.FALSE)
                ctx.callFunction("curl_setopt", listOf(PhpLiteralCell(copied), PhpLiteralCell(PhpValue.PhpInt(CurlExtension.CURLOPT_URL.toLong())), PhpLiteralCell(PhpValue.PhpString.fromString("$baseUrl/echo"))))
                ctx.callFunction("curl_setopt", listOf(PhpLiteralCell(copied), PhpLiteralCell(PhpValue.PhpInt(CurlExtension.CURLOPT_NOBODY.toLong())), PhpLiteralCell(PhpValue.PhpBool.TRUE)))
                ctx.callFunction("curl_setopt", listOf(PhpLiteralCell(copied), PhpLiteralCell(PhpValue.PhpInt(CurlExtension.CURLOPT_RETURNTRANSFER.toLong())), PhpLiteralCell(PhpValue.PhpBool.TRUE)))
                expect(ctx.callFunction("curl_exec", listOf(PhpLiteralCell(copied))).toPhpString()).toBe("")
                expect(ctx.callFunction("curl_getinfo", listOf(PhpLiteralCell(copied), PhpLiteralCell(PhpValue.PhpInt(CurlExtension.CURLINFO_HTTP_CODE.toLong())))).toPhpInt()).toBe(200L)

                // Timeout via CURLOPT_TIMEOUT_MS
                val slowCh = ctx.callFunction("curl_init", listOf(PhpLiteralCell(PhpValue.PhpString.fromString("$baseUrl/slow"))))
                ctx.callFunction("curl_setopt", listOf(PhpLiteralCell(slowCh), PhpLiteralCell(PhpValue.PhpInt(CurlExtension.CURLOPT_TIMEOUT_MS.toLong())), PhpLiteralCell(PhpValue.PhpInt(50L))))
                ctx.callFunction("curl_setopt", listOf(PhpLiteralCell(slowCh), PhpLiteralCell(PhpValue.PhpInt(CurlExtension.CURLOPT_CONNECTTIMEOUT_MS.toLong())), PhpLiteralCell(PhpValue.PhpInt(50L))))
                expect(ctx.callFunction("curl_exec", listOf(PhpLiteralCell(slowCh)))).toBe(PhpValue.PhpBool.FALSE)
                expect(ctx.callFunction("curl_errno", listOf(PhpLiteralCell(slowCh))).toPhpInt()).toBe(CurlExtension.CURLE_OPERATION_TIMEDOUT.toLong())

                // curl_multi empty & remove_handle & select
                val mh = ctx.callFunction("curl_multi_init")
                ctx.callFunction("curl_multi_add_handle", listOf(PhpLiteralCell(mh), PhpLiteralCell(ch)))
                ctx.callFunction("curl_multi_remove_handle", listOf(PhpLiteralCell(mh), PhpLiteralCell(ch)))
                val stillRunning = PhpVariableCell(PhpValue.PhpInt(1L))
                expect(ctx.callFunction("curl_multi_exec", listOf(PhpLiteralCell(mh), stillRunning)).toPhpInt()).toBe(CurlExtension.CURLM_OK.toLong())
                expect(stillRunning.get().toPhpInt()).toBe(0L)
                expect(ctx.callFunction("curl_multi_select", listOf(PhpLiteralCell(mh))).toPhpInt()).toBe(0L)
                ctx.callFunction("curl_multi_close", listOf(PhpLiteralCell(mh)))

                ctx.close()
                engine.close()
            } finally {
                KphpAsyncBridge.awaitPromise(server.close(), 5_000L)
            }
        }

        it("registers cleanly in KphpInMemoryExtensionRegistrar") {
            val reg = KphpInMemoryExtensionRegistrar()
            CurlExtension().register(reg)
            expect(reg.invokeFunction("curl_strerror", listOf(KphpAbiValue.IntVal(CurlExtension.CURLE_OPERATION_TIMEDOUT.toLong()))).asString())
                .toBe("Timeout was reached")
            reg.shutdown()
        }
    }
}

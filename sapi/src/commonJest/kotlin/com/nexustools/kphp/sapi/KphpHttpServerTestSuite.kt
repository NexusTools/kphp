package com.nexustools.kphp.sapi

import com.nexustools.knode.buffer.KNodeBuffer
import com.nexustools.knode.jest.dsl.JestSuite
import com.nexustools.knode.jest.dsl.JestSuiteNode
import com.nexustools.knode.jest.dsl.expect
import com.nexustools.knode.jest.dsl.jestSuite
import com.nexustools.knode.loop.KNodeEventLoop
import com.nexustools.knode.model.KNodeHttpRequestOptions
import com.nexustools.knode.modules.http.KNodeHttp
import com.nexustools.kphp.compiler.KphpCompiler
import com.nexustools.kphp.optimizer.PhpFileLoader
import com.nexustools.kphp.runtime.PhpEngine
import kotlin.time.TimeSource

@JestSuite
val kphpHttpServerTestSuite: JestSuiteNode = jestSuite("KphpHttpServerTestSuite") {
    describe("KphpHttpServer HTTP/1.1 embedded PHP & static server") {
        it("serves PHP endpoints with query/headers/status, static files, and X-Kphp-Noop metadata") {
            val loader = PhpFileLoader.inMemory(
                mapOf(
                    "/srv/doc/index.php" to """
                        <?php
                        http_response_code(201);
                        header('X-Custom: ok');
                        echo 'user=' . (${'$'}_GET['user'] ?? '') . ';posted=' . (${'$'}_POST['msg'] ?? '');
                    """.trimIndent(),
                    "/srv/doc/assets/style.css" to "body { color: #111; }",
                    "/srv/doc/noop.php" to "<?php const NOOP_FLAG = 1;"
                )
            )
            val server = KphpHttpServer(
                documentRoot = "/srv/doc",
                compiler = KphpCompiler(PhpEngine()),
                fileLoader = loader
            )
            val loop = KNodeEventLoop.current()
            var phpStatus = 0
            var phpCustomHeader: String? = null
            var phpBody = ""
            var cssStatus = 0
            var cssMime: String? = null
            var cssBody = ""
            var noopHeader: String? = null
            var done = false
            var failure: Throwable? = null

            fun finishWith(err: Throwable? = null) {
                if (err != null && failure == null) failure = err
                done = true
            }

            try {
                loop.withCurrent {
                    server.onError { err -> finishWith(err) }
                    server.listen(port = 0, host = "127.0.0.1") { port ->
                        fun doCssRequest() {
                            val cssReq = KNodeHttp.request(
                                url = "http://127.0.0.1:$port/assets/style.css",
                                options = KNodeHttpRequestOptions(
                                    method = "GET",
                                    headers = mapOf("Connection" to "close")
                                )
                            ) { resp ->
                                cssStatus = resp.statusCode ?: 0
                                cssMime = resp.headers["content-type"]
                                resp.onData { buf -> cssBody += buf.toString() }
                                resp.onError { err -> finishWith(err) }
                                resp.onEnd {
                                    val noopReq = KNodeHttp.request(
                                        url = "http://127.0.0.1:$port/noop.php",
                                        options = KNodeHttpRequestOptions(
                                            method = "GET",
                                            headers = mapOf("Connection" to "close")
                                        )
                                    ) { noopResp ->
                                        noopHeader = noopResp.headers["x-kphp-noop"]
                                        noopResp.onData { }
                                        noopResp.onError { err -> finishWith(err) }
                                        noopResp.onEnd { finishWith(null) }
                                    }
                                    noopReq.onError { err -> finishWith(err) }
                                    noopReq.end()
                                }
                            }
                            cssReq.onError { err -> finishWith(err) }
                            cssReq.end()
                        }

                        val phpReq = KNodeHttp.request(
                            url = "http://127.0.0.1:$port/?user=alice",
                            options = KNodeHttpRequestOptions(
                                method = "POST",
                                headers = mapOf(
                                    "Content-Type" to "application/x-www-form-urlencoded",
                                    "Connection" to "close"
                                )
                            )
                        ) { resp ->
                            phpStatus = resp.statusCode ?: 0
                            phpCustomHeader = resp.headers["x-custom"]
                            resp.onData { buf -> phpBody += buf.toString() }
                            resp.onError { err -> finishWith(err) }
                            resp.onEnd { doCssRequest() }
                        }
                        phpReq.onError { err -> finishWith(err) }
                        phpReq.end(KNodeBuffer.from("msg=hi"))
                    }
                }

                val deadline = TimeSource.Monotonic.markNow()
                while (!done && failure == null && deadline.elapsedNow().inWholeMilliseconds < 10_000L) {
                    loop.runOnce()
                }
            } finally {
                server.close()
                repeat(5) { loop.runOnce() }
            }

            failure?.let { throw it }
            expect(done).toBe(true)
            expect(phpStatus).toBe(201)
            expect(phpCustomHeader).toBe("ok")
            expect(phpBody).toBe("user=alice;posted=hi")
            expect(cssStatus).toBe(200)
            expect(cssMime ?: "").toContain("text/css")
            expect(cssBody).toBe("body { color: #111; }")
            expect(noopHeader).toBe("true")
        }
    }
}

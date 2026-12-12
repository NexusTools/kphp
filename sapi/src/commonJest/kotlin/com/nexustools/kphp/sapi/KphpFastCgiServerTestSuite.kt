package com.nexustools.kphp.sapi

import com.nexustools.knode.api.KNodeNetSocket
import com.nexustools.knode.buffer.KNodeBuffer
import com.nexustools.knode.jest.dsl.JestSuite
import com.nexustools.knode.jest.dsl.JestSuiteNode
import com.nexustools.knode.jest.dsl.expect
import com.nexustools.knode.jest.dsl.jestSuite
import com.nexustools.knode.loop.KNodeEventLoop
import com.nexustools.knode.modules.net.KNodeNet
import com.nexustools.kphp.compiler.KphpCompiler
import com.nexustools.kphp.optimizer.PhpFileLoader
import com.nexustools.kphp.runtime.PhpEngine
import kotlin.time.TimeSource

@JestSuite
val kphpFastCgiServerTestSuite: JestSuiteNode = jestSuite("KphpFastCgiServerTestSuite") {
    describe("KphpFastCgiServer FastCGI 1.0 protocol and request roundtrip") {
        it("serves GET/POST FastCGI requests, multiplexed request IDs, and noop headers over loopback TCP") {
            val files = mapOf(
                "/srv/www/hello.php" to """
                    <?php
                    header('X-Engine: KPHP-FCGI');
                    ${'$'}body = file_get_contents('php://input');
                    echo 'name=' . (${'$'}_GET['name'] ?? '') . '|method=' . ${'$'}_SERVER['REQUEST_METHOD'] . '|body=' . ${'$'}body;
                """.trimIndent(),
                "/srv/www/noop.php" to """
                    <?php
                    function unusedDecl(): string { return 'noop'; }
                """.trimIndent()
            )
            val loader = PhpFileLoader.inMemory(files)
            val server = KphpFastCgiServer(
                compiler = KphpCompiler(PhpEngine()),
                documentRoot = "/srv/www",
                fileLoader = loader
            )

            val loop = KNodeEventLoop.current()
            val stdout1 = mutableListOf<Byte>()
            val stdout2 = mutableListOf<Byte>()
            var endCount = 0
            var done = false
            var failure: Throwable? = null
            var activeClient: KNodeNetSocket? = null

            fun finishWith(err: Throwable? = null) {
                if (err != null && failure == null) failure = err
                done = true
            }

            try {
                loop.withCurrent {
                    server.onError { err -> finishWith(err) }
                    server.listen(port = 0, host = "127.0.0.1") { port ->
                        var rx = ByteArray(0)
                        lateinit var client: KNodeNetSocket
                        client = KNodeNet.connect(port = port, host = "127.0.0.1") {
                            fun sendRequest(
                                requestId: Int,
                                params: Map<String, String>,
                                stdin: ByteArray,
                                keepConn: Boolean
                            ) {
                                val begin = KphpFastCgiRecord.encodeRecord(
                                    KphpFastCgiRecord.FCGI_BEGIN_REQUEST,
                                    requestId,
                                    KphpFastCgiRecord.encodeBeginRequest(
                                        role = KphpFastCgiRecord.FCGI_RESPONDER,
                                        keepConnection = keepConn
                                    )
                                )
                                val pBytes = KphpFastCgiRecord.encodeNameValuePairs(params)
                                val pRec = KphpFastCgiRecord.encodeRecord(KphpFastCgiRecord.FCGI_PARAMS, requestId, pBytes)
                                val pEnd = KphpFastCgiRecord.encodeRecord(KphpFastCgiRecord.FCGI_PARAMS, requestId)
                                val inRec = if (stdin.isNotEmpty()) {
                                    KphpFastCgiRecord.encodeRecord(KphpFastCgiRecord.FCGI_STDIN, requestId, stdin)
                                } else {
                                    null
                                }
                                val inEnd = KphpFastCgiRecord.encodeRecord(KphpFastCgiRecord.FCGI_STDIN, requestId)

                                client.write(KNodeBuffer.from(begin))
                                client.write(KNodeBuffer.from(pRec))
                                client.write(KNodeBuffer.from(pEnd))
                                if (inRec != null) client.write(KNodeBuffer.from(inRec))
                                client.write(KNodeBuffer.from(inEnd))
                            }

                            // Multiplexed request #1 (kept open) and #2 (closes connection)
                            sendRequest(
                                requestId = 1,
                                params = mapOf(
                                    "SCRIPT_FILENAME" to "/srv/www/hello.php",
                                    "REQUEST_URI" to "/hello.php?name=World",
                                    "QUERY_STRING" to "name=World",
                                    "REQUEST_METHOD" to "POST",
                                    "CONTENT_TYPE" to "text/plain"
                                ),
                                stdin = "payload123".encodeToByteArray(),
                                keepConn = true
                            )
                            sendRequest(
                                requestId = 2,
                                params = mapOf(
                                    "SCRIPT_FILENAME" to "/srv/www/noop.php",
                                    "REQUEST_URI" to "/noop.php",
                                    "REQUEST_METHOD" to "GET"
                                ),
                                stdin = ByteArray(0),
                                keepConn = false
                            )
                        }
                        activeClient = client

                        client.onError { err -> finishWith(err) }
                        client.onData { chunk ->
                            val arr = chunk.toByteArray()
                            val merged = ByteArray(rx.size + arr.size)
                            rx.copyInto(merged)
                            arr.copyInto(merged, destinationOffset = rx.size)
                            var off = 0
                            while (true) {
                                val decoded = KphpFastCgiRecord.tryDecode(merged, off, merged.size) ?: break
                                off += decoded.totalBytesConsumed
                                val rec = decoded.record
                                when (rec.type) {
                                    KphpFastCgiRecord.FCGI_STDOUT -> {
                                        val target = if (rec.requestId == 1) stdout1 else stdout2
                                        for (b in rec.content) target.add(b)
                                    }
                                    KphpFastCgiRecord.FCGI_END_REQUEST -> {
                                        endCount++
                                        if (endCount == 2) {
                                            finishWith(null)
                                        }
                                    }
                                }
                            }
                            rx = if (off < merged.size) merged.copyOfRange(off, merged.size) else ByteArray(0)
                        }
                    }
                }

                val deadline = TimeSource.Monotonic.markNow()
                while (!done && failure == null && deadline.elapsedNow().inWholeMilliseconds < 10_000L) {
                    loop.runOnce()
                }
            } finally {
                activeClient?.destroy()
                server.close()
                repeat(5) { loop.runOnce() }
            }

            failure?.let { throw it }
            expect(done).toBe(true)
            expect(endCount).toBe(2)

            val resp1 = stdout1.toByteArray().decodeToString()
            expect(resp1).toContain("X-Engine: KPHP-FCGI")
            expect(resp1).toContain("name=World|method=POST|body=payload123")

            val resp2 = stdout2.toByteArray().decodeToString()
            expect(resp2).toContain("X-Kphp-Noop: true")
        }
    }
}

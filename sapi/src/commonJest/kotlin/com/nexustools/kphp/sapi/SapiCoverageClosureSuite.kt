package com.nexustools.kphp.sapi

import com.nexustools.jitdynamo.spi.DynamoExecutionTier
import com.nexustools.knode.api.KNodeNetSocket
import com.nexustools.knode.buffer.KNodeBuffer
import com.nexustools.knode.jest.dsl.JestSuite
import com.nexustools.knode.jest.dsl.JestSuiteNode
import com.nexustools.knode.jest.dsl.expect
import com.nexustools.knode.jest.dsl.jestSuite
import com.nexustools.knode.loop.KNodeEventLoop
import com.nexustools.knode.model.KNodeFsMkdirOptions
import com.nexustools.knode.model.KNodeFsRmOptions
import com.nexustools.knode.model.KNodeHttpRequestOptions
import com.nexustools.knode.modules.fs.KNodeFs
import com.nexustools.knode.modules.http.KNodeHttp
import com.nexustools.knode.modules.net.KNodeNet
import com.nexustools.knode.modules.os.KNodeOs
import com.nexustools.knode.modules.path.KNodePath
import com.nexustools.kphp.compiler.KphpCompiler
import com.nexustools.kphp.compiler.KphpCompilerOptions
import com.nexustools.kphp.optimizer.PhpFileLoader
import com.nexustools.kphp.runtime.PhpEngine
import com.nexustools.kphp.runtime.PhpFunction
import com.nexustools.kphp.runtime.PhpValue
import com.nexustools.kphp.runtime.Superglobals
import kotlin.time.TimeSource

@JestSuite
val sapiCoverageClosureSuite: JestSuiteNode = jestSuite("SapiCoverageClosureSuite") {
    describe("KphpSapiRequestSupport multipart uploads, temp cleanup, URI decoding, MIME/status tables, and error paths") {
        it("parses multipart/form-data files, exposes readable tmp_name during execution, and cleans up after executePhpRequest") {
            val engine = PhpEngine()
            val compiler = KphpCompiler(engine = engine)
            val boundary = "----KphpBoundary7788"
            val binaryPayload = byteArrayOf(0x00, 0x01, 0x7F, -1, -2, 0x41, 0x42)
            val partHead1 = (
                "--$boundary\r\n" +
                    "Content-Disposition: form-data; name=\"title\"\r\n" +
                    "\r\n" +
                    "hello-upload\r\n" +
                    "--$boundary\r\n" +
                    "Content-Disposition: form-data; name=\"doc\"; filename=\"sample.bin\"\r\n" +
                    "Content-Type: application/octet-stream\r\n" +
                    "\r\n"
                ).encodeToByteArray()
            val partTail1 = (
                "\r\n--$boundary\n" +
                    "Content-Disposition: form-data; name=\"lf_field\"\n\n" +
                    "lf_val\n" +
                    "--$boundary--\r\n"
                ).encodeToByteArray()
            val bodyBytes = partHead1 + binaryPayload + partTail1

            val superglobals = KphpSapiRequestSupport.buildHttpSuperglobals(
                method = "POST",
                requestUri = "/upload.php?tag[]=a&tag[]=b&empty=&flag",
                scriptName = "/upload.php",
                scriptFilename = "<upload>",
                documentRoot = "/srv",
                queryString = "tag[]=a&tag[]=b&empty=&flag",
                headers = mapOf(
                    "Content-Type" to "multipart/form-data; boundary=\"$boundary\"",
                    "Content-Length" to bodyBytes.size.toString(),
                    "Cookie" to "sid=abc123; theme=dark; invalid; empty=",
                    "X-Custom-Client" to "kphp-test"
                ),
                bodyBytes = bodyBytes,
                extraServerParams = mapOf(
                    "HTTP_X_EXTRA" to "extra-val"
                )
            )

            val filesEntry = superglobals.filesArray["doc"] as PhpValue.PhpArray
            val tmpPath = (filesEntry["tmp_name"] as PhpValue.PhpString).asUtf8String()
            expect(tmpPath.isNotBlank()).toBe(true)
            expect(KNodeFs.existsSync(tmpPath)).toBe(true)

            val phpSrc = """
                <?php
                ${'$'}data = file_get_contents(${'$'}_FILES['doc']['tmp_name']);
                echo ${'$'}_POST['title'] . '|' . ${'$'}_POST['lf_field'] . '|' . strlen(${'$'}data) . '|' . bin2hex(${'$'}data) . '|' . ${'$'}_COOKIE['sid'] . '|' . implode(',', ${'$'}_GET['tag']);
            """.trimIndent()

            val execRes = KphpSapiRequestSupport.executePhpRequest(
                compiler = compiler,
                scriptFilename = "<upload>",
                source = phpSrc,
                superglobals = superglobals,
                phpInputBytes = bodyBytes,
                useIncrementalCache = false
            )
            expect(execRes.statusCode).toBe(200)
            expect(execRes.body.decodeToString()).toBe("hello-upload|lf_val|7|00017ffffe4142|abc123|a,b")
            // Uploaded temp file and temp directory must be removed after executePhpRequest completes
            expect(KNodeFs.existsSync(tmpPath)).toBe(false)
            expect(KNodeFs.existsSync(KNodePath.dirname(tmpPath))).toBe(false)
            engine.close()
        }

        it("covers decodeUriComponent, isValidOutgoingHeader, reasonPhrase, guessMimeType, real fs load, and PHP exit/throwable handling") {
            expect(KphpSapiRequestSupport.decodeUriComponent("a+b%20c%ZZ%C3%A9", plusAsSpace = true)).toBe("a b c%ZZé")
            expect(KphpSapiRequestSupport.decodeUriComponent("a+b%2B%F0%9F%9A%80", plusAsSpace = false)).toBe("a+b+🚀")

            expect(KphpSapiRequestSupport.isValidOutgoingHeader("Content-Type", "text/plain")).toBe(true)
            expect(KphpSapiRequestSupport.isValidOutgoingHeader("", "v")).toBe(false)
            expect(KphpSapiRequestSupport.isValidOutgoingHeader("Bad:Name", "v")).toBe(false)
            expect(KphpSapiRequestSupport.isValidOutgoingHeader("Bad\rName", "v")).toBe(false)
            expect(KphpSapiRequestSupport.isValidOutgoingHeader("Bad\nName", "v")).toBe(false)
            expect(KphpSapiRequestSupport.isValidOutgoingHeader("Bad\u0000Name", "v")).toBe(false)
            expect(KphpSapiRequestSupport.isValidOutgoingHeader("X-Ok", "bad\rval")).toBe(false)
            expect(KphpSapiRequestSupport.isValidOutgoingHeader("X-Ok", "bad\nval")).toBe(false)
            expect(KphpSapiRequestSupport.isValidOutgoingHeader("X-Ok", "bad\u0000val")).toBe(false)

            expect(KphpSapiRequestSupport.parseCookies(null).isEmpty()).toBe(true)
            expect(KphpSapiRequestSupport.parsePostParams(null, byteArrayOf(1)).first.isEmpty()).toBe(true)
            expect(KphpSapiRequestSupport.parsePostParams("multipart/form-data", "x".encodeToByteArray()).first.isEmpty()).toBe(true)
            expect(KphpSapiRequestSupport.parsePostParams("multipart/form-data; boundary=abc", "no-boundary".encodeToByteArray()).first.isEmpty()).toBe(true)

            val codes = mapOf(
                200 to "OK", 201 to "Created", 204 to "No Content", 301 to "Moved Permanently",
                302 to "Found", 304 to "Not Modified", 400 to "Bad Request", 401 to "Unauthorized",
                403 to "Forbidden", 404 to "Not Found", 405 to "Method Not Allowed",
                500 to "Internal Server Error", 502 to "Bad Gateway", 503 to "Service Unavailable", 418 to "OK"
            )
            for ((code, phrase) in codes) {
                expect(KphpSapiRequestSupport.reasonPhrase(code)).toBe(phrase)
            }

            expect(KphpSapiRequestSupport.guessMimeType("a.html")).toBe("text/html; charset=UTF-8")
            expect(KphpSapiRequestSupport.guessMimeType("a.js")).toBe("application/javascript; charset=UTF-8")
            expect(KphpSapiRequestSupport.guessMimeType("a.json")).toBe("application/json; charset=UTF-8")
            expect(KphpSapiRequestSupport.guessMimeType("a.xml")).toBe("application/xml; charset=UTF-8")
            expect(KphpSapiRequestSupport.guessMimeType("a.txt")).toBe("text/plain; charset=UTF-8")
            expect(KphpSapiRequestSupport.guessMimeType("a.svg")).toBe("image/svg+xml")
            expect(KphpSapiRequestSupport.guessMimeType("a.png")).toBe("image/png")
            expect(KphpSapiRequestSupport.guessMimeType("a.jpg")).toBe("image/jpeg")
            expect(KphpSapiRequestSupport.guessMimeType("a.gif")).toBe("image/gif")
            expect(KphpSapiRequestSupport.guessMimeType("a.webp")).toBe("image/webp")
            expect(KphpSapiRequestSupport.guessMimeType("a.ico")).toBe("image/x-icon")
            expect(KphpSapiRequestSupport.guessMimeType("a.wasm")).toBe("application/wasm")
            expect(KphpSapiRequestSupport.guessMimeType("a.pdf")).toBe("application/pdf")
            expect(KphpSapiRequestSupport.guessMimeType("a.bin")).toBe("application/octet-stream")

            val tmpDir = KNodeFs.mkdtempSync(KNodePath.join(KNodeOs.tmpdir(), "kphp-sapi-fs-"))
            try {
                val diskScript = KNodePath.join(tmpDir, "disk.php")
                KNodeFs.writeTextFileSync(diskScript, "<?php echo 'from-disk';")
                expect(KphpSapiRequestSupport.fileExists(diskScript, null)).toBe(true)
                expect(KphpSapiRequestSupport.loadFileText(diskScript, null)).toContain("from-disk")
                expect(KphpSapiRequestSupport.loadFileText(KNodePath.join(tmpDir, "missing.php"), null)).toBeNull()

                val engine = PhpEngine()
                val compiler = KphpCompiler(engine = engine)
                val diskRes = KphpSapiRequestSupport.executePhpRequest(
                    compiler = compiler,
                    scriptFilename = diskScript,
                    source = null,
                    superglobals = Superglobals(),
                    useIncrementalCache = false
                )
                expect(diskRes.body.decodeToString()).toBe("from-disk")

                val exitRes = KphpSapiRequestSupport.executePhpRequest(
                    compiler = compiler,
                    scriptFilename = "<exit>",
                    source = "<?php echo 'before'; exit(7);",
                    superglobals = Superglobals(),
                    useIncrementalCache = false
                )
                expect(exitRes.exitCode).toBe(7)
                expect(exitRes.body.decodeToString()).toBe("before")

                val throwRes = KphpSapiRequestSupport.executePhpRequest(
                    compiler = compiler,
                    scriptFilename = "<throw>",
                    source = "<?php throw new Exception('boom');",
                    superglobals = Superglobals(),
                    useIncrementalCache = false
                )
                expect(throwRes.statusCode).toBe(500)
                expect(throwRes.exitCode).toBe(255)
                expect(throwRes.stderr).toContain("Uncaught")
                engine.close()
            } finally {
                KNodeFs.rmSync(tmpDir, KNodeFsRmOptions(recursive = true, force = true))
            }
        }
    }

    describe("KphpHttpServer security guards, router fallback, static MIME types, symlink containment, and binary responses") {
        it("rejects path traversal, NUL bytes, symlink escape, and CRLF headers; serves index.html, static binary, router fallback, and binary PHP output") {
            val baseDir = KNodeFs.mkdtempSync(KNodePath.join(KNodeOs.tmpdir(), "kphp-http-cov-"))
            val docRoot = KNodePath.join(baseDir, "docroot")
            val outsideFile = KNodePath.join(baseDir, "secret.txt")
            KNodeFs.mkdirSync(docRoot, KNodeFsMkdirOptions(recursive = true))
            KNodeFs.mkdirSync(KNodePath.join(docRoot, "sub"), KNodeFsMkdirOptions(recursive = true))
            KNodeFs.writeTextFileSync(outsideFile, "SECRET")
            KNodeFs.writeTextFileSync(KNodePath.join(docRoot, "sub/index.html"), "<h1>Sub</h1>")
            KNodeFs.writeTextFileSync(KNodePath.join(docRoot, "data.json"), "{\"ok\":true}")
            KNodeFs.writeFileSync(KNodePath.join(docRoot, "empty.txt"), KNodeBuffer.from(ByteArray(0)))
            KNodeFs.writeTextFileSync(KNodePath.join(docRoot, "router.php"), "<?php echo 'routed:' . ${'$'}_SERVER['REQUEST_URI'];")
            KNodeFs.writeTextFileSync(
                KNodePath.join(docRoot, "bin.php"),
                "<?php\nheader('Content-Type: application/octet-stream');\necho pack('C*', 0, 255, 254, 128);\n"
            )
            KNodeFs.writeTextFileSync(
                KNodePath.join(docRoot, "badhdr.php"),
                "<?php\ninject_bad_header();\necho 'bad';\n"
            )
            var symlinkCreated = false
            try {
                KNodeFs.symlinkSync(outsideFile, KNodePath.join(docRoot, "escape.txt"))
                symlinkCreated = true
            } catch (_: Throwable) {
                symlinkCreated = false
            }

            val engine = PhpEngine()
            engine.registerFunction(PhpFunction("inject_bad_header") { ctx, _ ->
                ctx.response.setHeader("X-Evil", "one\r\ntwo")
                PhpValue.PhpNull
            })
            val compiler = KphpCompiler(engine = engine)
            val server = KphpHttpServer(
                documentRoot = docRoot,
                compiler = compiler,
                routerScript = KNodePath.join(docRoot, "router.php")
            )

            // Verify close() before listen()
            val preClose = KphpHttpServer(documentRoot = docRoot).close()
            expect(preClose != null).toBe(true)

            val loop = KNodeEventLoop.current()
            val results = LinkedHashMap<String, Pair<Int, ByteArray>>()
            val contentTypes = LinkedHashMap<String, String?>()
            var capturedError: Throwable? = null
            var done = false

            fun finish(err: Throwable? = null) {
                if (err != null && capturedError == null) capturedError = err
                done = true
            }

            val requests = mutableListOf(
                "traversal" to "/../secret.txt",
                "encoded_traversal" to "/%2e%2e/secret.txt",
                "nul" to "/bad%00.php",
                "sub_index" to "/sub/",
                "json" to "/data.json",
                "empty" to "/empty.txt",
                "router" to "/virtual/route",
                "binary_php" to "/bin.php",
                "bad_hdr" to "/badhdr.php"
            )
            if (symlinkCreated) {
                requests.add("symlink_escape" to "/escape.txt")
            }

            try {
                loop.withCurrent {
                    server.onError { err ->
                        if (err.message?.contains("Invalid outgoing HTTP header") != true) {
                            finish(err)
                        }
                    }
                    server.listen(port = 0, host = "127.0.0.1") { port ->
                        expect(server.boundPort).toBe(port)
                        fun sendNext(idx: Int) {
                            if (idx >= requests.size) {
                                server.invalidateFiles(listOf(KNodePath.join(docRoot, "router.php")))
                                finish(null)
                                return
                            }
                            val (label, path) = requests[idx]
                            val req = KNodeHttp.request(
                                url = "http://127.0.0.1:$port$path",
                                options = KNodeHttpRequestOptions(
                                    method = "GET",
                                    headers = mapOf("Connection" to "close")
                                )
                            ) { resp ->
                                val chunks = mutableListOf<KNodeBuffer>()
                                resp.onData { buf -> chunks.add(buf) }
                                resp.onError { err -> finish(err) }
                                resp.onEnd {
                                    results[label] = (resp.statusCode ?: 0) to KphpFastCgiRecord.combineBuffers(chunks)
                                    contentTypes[label] = resp.headers["content-type"]
                                    sendNext(idx + 1)
                                }
                            }
                            req.onError { err -> finish(err) }
                            req.end()
                        }
                        sendNext(0)
                    }
                }
                val deadline = TimeSource.Monotonic.markNow()
                while (!done && capturedError == null && deadline.elapsedNow().inWholeMilliseconds < 10_000L) {
                    loop.runOnce()
                }
            } finally {
                server.close()
                repeat(5) { loop.runOnce() }
                KNodeFs.rmSync(baseDir, KNodeFsRmOptions(recursive = true, force = true))
            }

            capturedError?.let { throw it }
            expect(done).toBe(true)
            expect(results["traversal"]?.first).toBe(403)
            expect(results["encoded_traversal"]?.first).toBe(403)
            expect(results["nul"]?.first).toBe(400)
            expect(results["sub_index"]?.first).toBe(200)
            expect(results["sub_index"]?.second?.decodeToString()).toBe("<h1>Sub</h1>")
            expect(results["json"]?.first).toBe(200)
            expect(contentTypes["json"] ?: "").toContain("application/json")
            expect(results["empty"]?.first).toBe(200)
            expect(results["empty"]?.second?.size).toBe(0)
            expect(results["router"]?.first).toBe(200)
            expect(results["router"]?.second?.decodeToString()).toBe("routed:/virtual/route")
            expect(results["binary_php"]?.first).toBe(200)
            expect(results["binary_php"]?.second?.contentEquals(byteArrayOf(0, -1, -2, -128))).toBe(true)
            expect(results["bad_hdr"]?.first).toBe(500)
            if (symlinkCreated) {
                expect(results["symlink_escape"]?.first).toBe(403)
            }
        }

        it("returns 404 when no routerScript is configured and target is missing") {
            val docRoot = KNodeFs.mkdtempSync(KNodePath.join(KNodeOs.tmpdir(), "kphp-http-404-"))
            val server = KphpHttpServer(documentRoot = docRoot, compiler = KphpCompiler(PhpEngine()))
            val loop = KNodeEventLoop.current()
            var status = 0
            var done = false
            var failure: Throwable? = null
            try {
                loop.withCurrent {
                    server.onError { failure = it; done = true }
                    server.listen(port = 0, host = "127.0.0.1") { port ->
                        val req = KNodeHttp.request(
                            url = "http://127.0.0.1:$port/does-not-exist.php",
                            options = KNodeHttpRequestOptions(method = "GET", headers = mapOf("Connection" to "close"))
                        ) { resp ->
                            status = resp.statusCode ?: 0
                            resp.onData {}
                            resp.onEnd { done = true }
                        }
                        req.onError { failure = it; done = true }
                        req.end()
                    }
                }
                val deadline = TimeSource.Monotonic.markNow()
                while (!done && failure == null && deadline.elapsedNow().inWholeMilliseconds < 10_000L) {
                    loop.runOnce()
                }
            } finally {
                server.close()
                repeat(5) { loop.runOnce() }
                KNodeFs.rmSync(docRoot, KNodeFsRmOptions(recursive = true, force = true))
            }
            failure?.let { throw it }
            expect(status).toBe(404)
        }
    }

    describe("KphpFastCgiRecord framing and KphpFastCgiServer protocol edge cases") {
        it("encodes/decodes >65KB chunked FastCGI records and >128-byte name-value pairs") {
            val r1 = KphpFastCgiRecord(1, KphpFastCgiRecord.FCGI_STDOUT, 7, byteArrayOf(1, 2, 3))
            val r2 = KphpFastCgiRecord(1, KphpFastCgiRecord.FCGI_STDOUT, 7, byteArrayOf(1, 2, 3))
            val r3 = KphpFastCgiRecord(1, KphpFastCgiRecord.FCGI_STDERR, 7, byteArrayOf(1, 2, 3))
            expect(r1 == r2).toBe(true)
            expect(r1.hashCode()).toBe(r2.hashCode())
            expect(r1 == r3).toBe(false)

            var tooBigThrown = false
            try {
                KphpFastCgiRecord.encodeRecord(KphpFastCgiRecord.FCGI_STDIN, 1, ByteArray(65536))
            } catch (_: IllegalArgumentException) {
                tooBigThrown = true
            }
            expect(tooBigThrown).toBe(true)

            val largePayload = ByteArray(70_000) { idx -> (idx and 0xFF).toByte() }
            val frames = KphpFastCgiRecord.encodeChunkedStream(KphpFastCgiRecord.FCGI_STDOUT, 42, largePayload)
            expect(frames.size).toBe(2)
            expect(KphpFastCgiRecord.tryDecode(frames[0], 0, 4)).toBeNull()
            val d1 = KphpFastCgiRecord.tryDecode(frames[0])!!
            val d2 = KphpFastCgiRecord.tryDecode(frames[1])!!
            expect((d1.record.content + d2.record.content).contentEquals(largePayload)).toBe(true)

            val longParams = mapOf(
                "SHORT" to "val",
                "LONG_KEY_" + "K".repeat(140) to "LONG_VAL_" + "V".repeat(160)
            )
            val encodedPairs = KphpFastCgiRecord.encodeNameValuePairs(longParams)
            val decodedPairs = KphpFastCgiRecord.decodeNameValuePairs(encodedPairs)
            expect(decodedPairs).toEqual(longParams)
            expect(KphpFastCgiRecord.encodeNameValuePairs(emptyMap()).isEmpty()).toBe(true)
        }

        it("handles FCGI_GET_VALUES, unknown role, unknown record type, FCGI_ABORT_REQUEST, missing script 404, binary I/O, and CRLF header rejection") {
            val engine = PhpEngine()
            engine.registerFunction(PhpFunction("fcgi_inject_bad_hdr") { ctx, _ ->
                ctx.response.setHeader("X-Bad", "ok\r\nevil")
                PhpValue.PhpNull
            })
            val loader = PhpFileLoader.inMemory(
                mapOf(
                    "/fcgi/bin.php" to "<?php\nerror_log('fcgi-err-msg');\necho file_get_contents('php://input');\n",
                    "/fcgi/badhdr.php" to "<?php\nfcgi_inject_bad_hdr();\n"
                )
            )
            val server = KphpFastCgiServer(
                compiler = KphpCompiler(engine = engine),
                documentRoot = "/fcgi",
                fileLoader = loader
            )
            expect(KphpFastCgiServer().close() != null).toBe(true)

            val loop = KNodeEventLoop.current()
            val decodedRecords = mutableListOf<KphpFastCgiRecord>()
            var endCount = 0
            var done = false
            var failure: Throwable? = null
            var clientSock: KNodeNetSocket? = null
            val largeBinaryInput = ByteArray(1024) { idx -> (idx and 0xFF).toByte() }

            fun finish(err: Throwable? = null) {
                if (err != null && failure == null) failure = err
                done = true
            }

            try {
                loop.withCurrent {
                    server.onError { err ->
                        if (err.message?.contains("Invalid outgoing FastCGI header") != true) {
                            finish(err)
                        }
                    }
                    server.listen(port = 0, host = "127.0.0.1") { port ->
                        expect(server.boundPort).toBe(port)
                        var rx = ByteArray(0)
                        lateinit var sock: KNodeNetSocket
                        sock = KNodeNet.connect(port = port, host = "127.0.0.1") {
                            // 1. FCGI_GET_VALUES
                            val gv = KphpFastCgiRecord.encodeRecord(
                                KphpFastCgiRecord.FCGI_GET_VALUES,
                                0,
                                KphpFastCgiRecord.encodeNameValuePairs(
                                    mapOf("FCGI_MAX_CONNS" to "", "FCGI_MAX_REQS" to "", "FCGI_MPXS_CONNS" to "")
                                )
                            )
                            // 2. Unknown record type 99
                            val unk = KphpFastCgiRecord.encodeRecord(99, 10, ByteArray(0))
                            // 3. Authorizer role -> FCGI_UNKNOWN_ROLE (keepConn = true)
                            val badRole = KphpFastCgiRecord.encodeRecord(
                                KphpFastCgiRecord.FCGI_BEGIN_REQUEST,
                                11,
                                KphpFastCgiRecord.encodeBeginRequest(role = KphpFastCgiRecord.FCGI_AUTHORIZER, keepConnection = true)
                            )
                            // 4. Begin + abort request 12
                            val beginAbort = KphpFastCgiRecord.encodeRecord(
                                KphpFastCgiRecord.FCGI_BEGIN_REQUEST,
                                12,
                                KphpFastCgiRecord.encodeBeginRequest(keepConnection = true)
                            )
                            val abortRec = KphpFastCgiRecord.encodeRecord(KphpFastCgiRecord.FCGI_ABORT_REQUEST, 12)
                            // 5. Missing script -> 404 + FCGI_STDERR
                            val beginMiss = KphpFastCgiRecord.encodeRecord(
                                KphpFastCgiRecord.FCGI_BEGIN_REQUEST,
                                13,
                                KphpFastCgiRecord.encodeBeginRequest(keepConnection = true)
                            )
                            val paramsMiss = KphpFastCgiRecord.encodeRecord(
                                KphpFastCgiRecord.FCGI_PARAMS,
                                13,
                                KphpFastCgiRecord.encodeNameValuePairs(mapOf("REQUEST_URI" to "/missing.php"))
                            )
                            val paramsMissEnd = KphpFastCgiRecord.encodeRecord(KphpFastCgiRecord.FCGI_PARAMS, 13)
                            val stdinMissEnd = KphpFastCgiRecord.encodeRecord(KphpFastCgiRecord.FCGI_STDIN, 13)
                            // 6. Binary echo + stderr + HTTP_* headers
                            val beginBin = KphpFastCgiRecord.encodeRecord(
                                KphpFastCgiRecord.FCGI_BEGIN_REQUEST,
                                14,
                                KphpFastCgiRecord.encodeBeginRequest(keepConnection = true)
                            )
                            val paramsBin = KphpFastCgiRecord.encodeRecord(
                                KphpFastCgiRecord.FCGI_PARAMS,
                                14,
                                KphpFastCgiRecord.encodeNameValuePairs(
                                    mapOf(
                                        "SCRIPT_FILENAME" to "/fcgi/bin.php",
                                        "REQUEST_METHOD" to "POST",
                                        "HTTP_X_TRACE" to "trace-1",
                                        "CONTENT_LENGTH" to largeBinaryInput.size.toString()
                                    )
                                )
                            )
                            val paramsBinEnd = KphpFastCgiRecord.encodeRecord(KphpFastCgiRecord.FCGI_PARAMS, 14)
                            val stdinBin = KphpFastCgiRecord.encodeRecord(KphpFastCgiRecord.FCGI_STDIN, 14, largeBinaryInput)
                            val stdinBinEnd = KphpFastCgiRecord.encodeRecord(KphpFastCgiRecord.FCGI_STDIN, 14)
                            // 7. CRLF header rejection (closes connection)
                            val beginBadHdr = KphpFastCgiRecord.encodeRecord(
                                KphpFastCgiRecord.FCGI_BEGIN_REQUEST,
                                15,
                                KphpFastCgiRecord.encodeBeginRequest(keepConnection = false)
                            )
                            val paramsBadHdr = KphpFastCgiRecord.encodeRecord(
                                KphpFastCgiRecord.FCGI_PARAMS,
                                15,
                                KphpFastCgiRecord.encodeNameValuePairs(mapOf("SCRIPT_FILENAME" to "/fcgi/badhdr.php"))
                            )
                            val paramsBadHdrEnd = KphpFastCgiRecord.encodeRecord(KphpFastCgiRecord.FCGI_PARAMS, 15)
                            val stdinBadHdrEnd = KphpFastCgiRecord.encodeRecord(KphpFastCgiRecord.FCGI_STDIN, 15)

                            for (pkt in listOf(
                                gv, unk, badRole, beginAbort, abortRec,
                                beginMiss, paramsMiss, paramsMissEnd, stdinMissEnd,
                                beginBin, paramsBin, paramsBinEnd, stdinBin, stdinBinEnd,
                                beginBadHdr, paramsBadHdr, paramsBadHdrEnd, stdinBadHdrEnd
                            )) {
                                sock.write(KNodeBuffer.from(pkt))
                            }
                        }
                        clientSock = sock
                        sock.onError { err -> finish(err) }
                        sock.onData { chunk ->
                            val arr = chunk.toByteArray()
                            val merged = rx + arr
                            var off = 0
                            while (true) {
                                val dec = KphpFastCgiRecord.tryDecode(merged, off, merged.size) ?: break
                                off += dec.totalBytesConsumed
                                decodedRecords.add(dec.record)
                                if (dec.record.type == KphpFastCgiRecord.FCGI_END_REQUEST) {
                                    endCount++
                                    if (endCount >= 5) {
                                        server.invalidateFiles(listOf("/fcgi/bin.php"))
                                        finish(null)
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
                clientSock?.destroy()
                server.close()
                repeat(5) { loop.runOnce() }
            }

            failure?.let { throw it }
            expect(done).toBe(true)

            val gvResult = decodedRecords.first { it.type == KphpFastCgiRecord.FCGI_GET_VALUES_RESULT }
            expect(KphpFastCgiRecord.decodeNameValuePairs(gvResult.content)["FCGI_MPXS_CONNS"]).toBe("1")
            expect(decodedRecords.any { it.type == KphpFastCgiRecord.FCGI_UNKNOWN_TYPE && it.requestId == 10 }).toBe(true)
            val unknownRoleEnd = decodedRecords.first { it.type == KphpFastCgiRecord.FCGI_END_REQUEST && it.requestId == 11 }
            expect(unknownRoleEnd.content[4].toInt()).toBe(KphpFastCgiRecord.FCGI_UNKNOWN_ROLE)

            val missStdout = decodedRecords.filter { it.type == KphpFastCgiRecord.FCGI_STDOUT && it.requestId == 13 }
                .flatMap { it.content.toList() }.toByteArray().decodeToString()
            expect(missStdout).toContain("Status: 404 Not Found")

            val binStdout = decodedRecords.filter { it.type == KphpFastCgiRecord.FCGI_STDOUT && it.requestId == 14 }
                .flatMap { it.content.toList() }.toByteArray()
            val sep = "\r\n\r\n".encodeToByteArray()
            val hdrEndIdx = binStdout.indices.first { idx ->
                idx + sep.size <= binStdout.size && (0 until sep.size).all { j -> binStdout[idx + j] == sep[j] }
            }
            val actualBinBody = binStdout.copyOfRange(hdrEndIdx + sep.size, binStdout.size)
            expect(actualBinBody.contentEquals(largeBinaryInput)).toBe(true)

            val badHdrStdout = decodedRecords.filter { it.type == KphpFastCgiRecord.FCGI_STDOUT && it.requestId == 15 }
                .flatMap { it.content.toList() }.toByteArray().decodeToString()
            expect(badHdrStdout).toContain("500 Internal Server Error")
        }
    }

    describe("KphpCli and KphpCompileCli option validation, error handling, and engine disposal") {
        it("covers KphpCli help, option errors, -d inline/extension warnings, --tier, stdin lint, runtime errors, and engine disposal") {
            var createdCount = 0
            var closedCount = 0
            val cli = KphpCli(engineFactory = {
                createdCount++
                PhpEngine().also { eng -> eng.registerShutdownHook { closedCount++ } }
            })

            val defaultParsed = cli.parseArgs(emptyList())
            expect(defaultParsed.allowInterpreterFallback).toBe(false)
            expect(defaultParsed.readStdinAsScript).toBe(true)

            val help = cli.execute(listOf("--help"))
            expect(help.exitCode).toBe(0)
            expect(help.stdout).toContain("Usage: kphp")

            for (badArgs in listOf(
                listOf("-r"),
                listOf("-f"),
                listOf("-S"),
                listOf("-t"),
                listOf("-d"),
                listOf("--extension"),
                listOf("--tier"),
                listOf("--tier=invalid"),
                listOf("--unknown-flag")
            )) {
                val r = cli.execute(badArgs)
                expect(r.exitCode).toBe(1)
                expect(r.stderr).toContain("Error:")
            }

            // -d inline, -d flag without '=', -d extension=..., --extension=..., --allow-fallback, --tier=interpreter
            val extWarn = cli.execute(
                args = listOf(
                    "-ddisplay_errors",
                    "-d", "extension=/nonexistent/libkphp-ext-acme.dylib",
                    "--extension=/nonexistent/kphp-ext-beta.so",
                    "--extension", "gamma=/nonexistent/gamma.dll",
                    "--tier=interpreter",
                    "--allow-fallback",
                    "-r", "echo ini_get('display_errors') . ':' . 'ok';"
                )
            )
            expect(extWarn.exitCode).toBe(0)
            expect(extWarn.stdout).toBe("1:ok")
            expect(extWarn.stderr).toContain("Warning: Failed to load extension")
            expect(KphpCli.deriveExtensionName("/path/to/libkphp-ext-custom.dylib")).toBe("custom")
            expect(KphpCli.deriveExtensionName("/.so")).toBe("extension")

            // -l stdin lint & missing file lint
            val lintStdin = cli.execute(args = listOf("-l"), stdinContent = "<?php echo 1;")
            expect(lintStdin.exitCode).toBe(0)
            expect(lintStdin.lintValid).toBe(true)
            expect(cli.execute(args = listOf("-l", "/no/such/file.php")).exitCode).toBe(1)
            expect(cli.execute(args = listOf("-f", "/no/such/file.php")).exitCode).toBe(1)

            // Parse error, uncaught PhpThrowable, exit(5)
            val parseErr = cli.execute(args = listOf("-r", "function broken( {"))
            expect(parseErr.exitCode).toBe(255)
            expect(parseErr.stderr).toContain("Parse error:")

            val uncaught = cli.execute(args = listOf("-r", "throw new RuntimeException('cli-fail');"))
            expect(uncaught.exitCode).toBe(255)
            expect(uncaught.stderr).toContain("Uncaught")

            val exitRes = cli.execute(args = listOf("-r", "echo 'hi'; exit(5);"))
            expect(exitRes.exitCode).toBe(5)
            expect(exitRes.stdout).toBe("hi")

            // Every created PhpEngine must be closed cleanly after execute()
            expect(createdCount > 0).toBe(true)
            expect(closedCount).toBe(createdCount)
        }

        it("covers KphpCompileCli help, validation errors, all optimization/target/tier flags, and engine disposal") {
            var createdCompileEngines = 0
            var closedCompileEngines = 0
            val compileCli = KphpCompileCli(engineFactory = {
                createdCompileEngines++
                PhpEngine().also { eng -> eng.registerShutdownHook { closedCompileEngines++ } }
            })

            val help = compileCli.run(emptyList())
            expect(help.exitCode).toBe(0)
            expect(help.stdout).toContain("Usage: kphp-compile")

            for (badArgs in listOf(
                listOf("-o"),
                listOf("--target"),
                listOf("--tier"),
                listOf("--unknown-opt"),
                listOf("--stage1")
            )) {
                expect(compileCli.run(badArgs).exitCode).toBe(1)
            }

            val tmpOut = KNodeFs.mkdtempSync(KNodePath.join(KNodeOs.tmpdir(), "kphp-compile-cli-"))
            try {
                val loader = PhpFileLoader.inMemory(
                    mapOf("/app/hello.php" to "<?php echo 'compiled';")
                )
                val res = compileCli.run(
                    args = listOf(
                        "-o", tmpOut,
                        "--target", "kotlin",
                        "--tier", "interpreter",
                        "--opt=O1",
                        "--package=com.demo.cli",
                        "--module=CliDemo",
                        "--stage1",
                        "--stage2",
                        "--no-noop-bypass",
                        "--no-tree-shake",
                        "/app/hello.php"
                    ),
                    fileLoader = loader
                )
                expect(res.exitCode).toBe(0)
                expect(res.stdout).toContain("opt=O1")
                expect(res.stdout).toContain("output=$tmpOut")

                val resO2 = compileCli.run(listOf("--target=kotlin", "-O2", "/app/hello.php"), fileLoader = loader)
                expect(resO2.exitCode).toBe(0)
                expect(resO2.stdout).toContain("opt=O2")

                val resErr = compileCli.run(listOf("--target=kotlin", "/app/missing.php"), fileLoader = loader)
                expect(resErr.exitCode).toBe(1)
                expect(resErr.stderr).toContain("Compilation error:")
            } finally {
                KNodeFs.rmSync(tmpOut, KNodeFsRmOptions(recursive = true, force = true))
            }

            expect(createdCompileEngines > 0).toBe(true)
            expect(closedCompileEngines).toBe(createdCompileEngines)
        }
    }
}

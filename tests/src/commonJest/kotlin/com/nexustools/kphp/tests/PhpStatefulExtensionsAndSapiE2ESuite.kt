package com.nexustools.kphp.tests

import com.nexustools.knode.api.KNodeNetSocket
import com.nexustools.knode.buffer.KNodeBuffer
import com.nexustools.knode.jest.dsl.JestSuite
import com.nexustools.knode.jest.dsl.JestSuiteNode
import com.nexustools.knode.jest.dsl.expect
import com.nexustools.knode.jest.dsl.jestSuite
import com.nexustools.knode.loop.KNodeEventLoop
import com.nexustools.knode.model.KNodeFsRmOptions
import com.nexustools.knode.model.KNodeHttpRequestOptions
import com.nexustools.knode.modules.fs.KNodeFs
import com.nexustools.knode.modules.http.KNodeHttp
import com.nexustools.knode.modules.net.KNodeNet
import com.nexustools.knode.mysql.MysqlWireCodec
import com.nexustools.knode.modules.os.KNodeOs
import com.nexustools.knode.modules.path.KNodePath
import com.nexustools.kphp.compiler.KphpCompiler
import com.nexustools.kphp.compiler.KphpCompilerOptions
import com.nexustools.kphp.optimizer.PhpFileLoader
import com.nexustools.kphp.runtime.PhpEngine
import com.nexustools.kphp.runtime.Superglobals
import com.nexustools.kphp.sapi.KphpCli
import com.nexustools.kphp.sapi.KphpCompileCli
import com.nexustools.kphp.sapi.KphpFastCgiRecord
import com.nexustools.kphp.sapi.KphpFastCgiServer
import com.nexustools.kphp.sapi.KphpHttpServer
import kotlin.time.TimeSource

@JestSuite
val phpStatefulExtensionsAndSapiE2ESuite: JestSuiteNode = jestSuite("PhpStatefulExtensionsAndSapiE2ESuite") {
    describe("Session, cURL, MySQLi, and PDO compiled PHP E2E across all tiers") {
        it("persists sessions across compiled PHP requests with Set-Cookie and regeneration") {
            val tempDir = KNodeFs.mkdtempSync(KNodePath.join(KNodeOs.tmpdir(), "kphp_e2e_sess_"))
            try {
                val escapedDir = tempDir.replace("\\", "\\\\")
                val phpReq1 = """
                    <?php
                    session_save_path('$escapedDir');
                    session_start();
                    ${'$'}_SESSION['user'] = 'ada';
                    ${'$'}_SESSION['count'] = 3;
                    ${'$'}sid = session_id();
                    ${'$'}enc = session_encode();
                    session_write_close();
                    echo ${'$'}sid . '|' . (strpos(${'$'}enc, 'user|s:3:"ada"') !== false ? 'enc-ok' : 'enc-bad');
                """.trimIndent()

                val res1 = KphpE2ETestSupport.runPhpAcrossTiers(
                    source = phpReq1,
                    hasServerResponseHandler = true
                )
                for (r in res1) {
                    val parts = r.output.split('|')
                    expect(parts.size).toBe(2)
                    val sid = parts[0]
                    expect(sid.length).toBe(32)
                    expect(parts[1]).toBe("enc-ok")
                    expect(r.headers.any { it.name.equals("Set-Cookie", true) && it.value.contains("PHPSESSID=$sid") }).toBe(true)

                    val phpReq2 = """
                        <?php
                        session_save_path('$escapedDir');
                        session_start();
                        ${'$'}before = ${'$'}_SESSION['user'] . ':' . ${'$'}_SESSION['count'];
                        ${'$'}oldSid = session_id();
                        session_regenerate_id(true);
                        ${'$'}newSid = session_id();
                        session_destroy();
                        echo ${'$'}before . '|' . (${'$'}oldSid === '$sid' ? 'same' : 'diff') . '|' . (${'$'}newSid !== ${'$'}oldSid ? 'regen' : 'no');
                    """.trimIndent()
                    val res2 = KphpE2ETestSupport.runPhpAcrossTiers(
                        source = phpReq2,
                        hasServerResponseHandler = true,
                        tiers = listOf(r.tier),
                        superglobalsFactory = { Superglobals(cookie = mapOf("PHPSESSID" to sid)) }
                    )
                    expect(res2.single().output).toBe("ada:3|same|regen")
                }
            } finally {
                KNodeFs.rmSync(tempDir, KNodeFsRmOptions(recursive = true, force = true))
            }
        }

        it("executes cURL easy and multi handles from compiled PHP against live KNodeHttp loopback server") {
            val (server, port) = KphpE2ETestSupport.startLoopbackHttpServer { req, res ->
                val url = req.url ?: "/"
                val bodyChunks = mutableListOf<String>()
                req.onData { chunk -> bodyChunks.add(chunk.toString()) }
                req.onEnd {
                    when (url) {
                        "/ping" -> {
                            res.writeHead(200, headers = mapOf("Content-Type" to "text/plain"))
                            res.end(KNodeBuffer.from("pong:${req.headers["x-token"] ?: ""}"))
                        }
                        "/echo" -> {
                            res.writeHead(201, headers = mapOf("Content-Type" to "text/plain"))
                            res.end(KNodeBuffer.from("${req.method}:${bodyChunks.joinToString("")}"))
                        }
                        else -> {
                            res.writeHead(404)
                            res.end(KNodeBuffer.from("missing"))
                        }
                    }
                }
            }
            try {
                val baseUrl = "http://127.0.0.1:$port"
                val php = """
                    <?php
                    ${'$'}ch1 = curl_init('$baseUrl/ping');
                    curl_setopt_array(${'$'}ch1, [
                        CURLOPT_RETURNTRANSFER => true,
                        CURLOPT_HTTPHEADER => ['X-Token: nexus'],
                    ]);
                    ${'$'}r1 = curl_exec(${'$'}ch1);
                    ${'$'}c1 = curl_getinfo(${'$'}ch1, CURLINFO_HTTP_CODE);
                    curl_close(${'$'}ch1);

                    ${'$'}ch2 = curl_init('$baseUrl/echo');
                    curl_setopt(${'$'}ch2, CURLOPT_RETURNTRANSFER, true);
                    curl_setopt(${'$'}ch2, CURLOPT_POST, true);
                    curl_setopt(${'$'}ch2, CURLOPT_POSTFIELDS, ['k' => 'v']);
                    ${'$'}r2 = curl_exec(${'$'}ch2);
                    ${'$'}c2 = curl_getinfo(${'$'}ch2, CURLINFO_HTTP_CODE);
                    curl_close(${'$'}ch2);

                    ${'$'}m1 = curl_init('$baseUrl/ping');
                    curl_setopt(${'$'}m1, CURLOPT_RETURNTRANSFER, true);
                    ${'$'}mh = curl_multi_init();
                    curl_multi_add_handle(${'$'}mh, ${'$'}m1);
                    ${'$'}running = 0;
                    curl_multi_exec(${'$'}mh, ${'$'}running);
                    ${'$'}mr = curl_multi_getcontent(${'$'}m1);
                    curl_multi_close(${'$'}mh);

                    echo "${'$'}c1:${'$'}r1|${'$'}c2:${'$'}r2|${'$'}running:${'$'}mr";
                """.trimIndent()
                val results = KphpE2ETestSupport.runPhpAcrossTiers(php)
                KphpE2ETestSupport.expectAllTiersOutput(
                    results,
                    "200:pong:nexus|201:POST:k=v|0:pong:"
                )
            } finally {
                KphpE2ETestSupport.awaitLoopPromise(server.close(), 5_000L)
            }
        }

        it("executes MySQLi and PDO queries, prepared statements, and transactions against live MySQL wire server") {
            val queriesSeen = mutableListOf<String>()
            val preparedSqlSeen = mutableListOf<String>()
            val (server, port) = KphpE2ETestSupport.startLoopbackMysqlServer(
                onQuery = { sql, socket, nextSeq ->
                    queriesSeen.add(sql)
                    when {
                        sql.trim().uppercase().startsWith("INSERT") -> {
                            socket.write(KNodeBuffer.wrap(MysqlWireCodec.framePayload(KphpE2ETestSupport.buildMysqlOkPacket(2L, 77L), nextSeq).first))
                        }
                        sql.trim().uppercase().startsWith("SELECT") -> {
                            KphpE2ETestSupport.sendMysqlTwoColRows(
                                socket = socket,
                                startSeq = nextSeq,
                                table = "items",
                                col1Name = "id",
                                col2Name = "title",
                                rows = listOf(1 to "Alpha", 2 to "Beta"),
                                binaryMode = false
                            )
                        }
                        else -> {
                            socket.write(KNodeBuffer.wrap(MysqlWireCodec.framePayload(KphpE2ETestSupport.buildMysqlOkPacket(0L, 0L), nextSeq).first))
                        }
                    }
                },
                onPrepare = { sql, socket, nextSeq ->
                    preparedSqlSeen.add(sql)
                    KphpE2ETestSupport.sendMysqlPrepareOk(
                        socket = socket,
                        startSeq = nextSeq,
                        stmtId = 1,
                        table = "items",
                        paramCount = 1,
                        colNames = listOf("id", "title")
                    )
                },
                onStmtExecute = { socket, nextSeq ->
                    KphpE2ETestSupport.sendMysqlTwoColRows(
                        socket = socket,
                        startSeq = nextSeq,
                        table = "items",
                        col1Name = "id",
                        col2Name = "title",
                        rows = listOf(77 to "PreparedRow"),
                        binaryMode = true
                    )
                }
            )
            try {
                val php = """
                    <?php
                    ${'$'}conn = mysqli_connect('127.0.0.1', 'root', '', 'app', $port);
                    ${'$'}esc = mysqli_real_escape_string(${'$'}conn, "O'Brien");
                    mysqli_begin_transaction(${'$'}conn);
                    mysqli_query(${'$'}conn, "INSERT INTO items (title) VALUES ('Alpha')");
                    ${'$'}insId = mysqli_insert_id(${'$'}conn);
                    mysqli_commit(${'$'}conn);

                    ${'$'}res = mysqli_query(${'$'}conn, "SELECT id, title FROM items");
                    ${'$'}r1 = mysqli_fetch_assoc(${'$'}res);

                    ${'$'}stmt = mysqli_prepare(${'$'}conn, "SELECT id, title FROM items WHERE id = ?");
                    ${'$'}idParam = 77;
                    mysqli_stmt_bind_param(${'$'}stmt, 'i', ${'$'}idParam);
                    mysqli_stmt_execute(${'$'}stmt);
                    ${'$'}stmtRes = mysqli_stmt_get_result(${'$'}stmt);
                    ${'$'}stmtRow = mysqli_fetch_assoc(${'$'}stmtRes);
                    mysqli_stmt_close(${'$'}stmt);
                    mysqli_close(${'$'}conn);

                    ${'$'}pdo = new PDO("mysql:host=127.0.0.1;port=$port;dbname=app", 'root', '');
                    ${'$'}drivers = implode(',', pdo_drivers());
                    ${'$'}pdo->beginTransaction();
                    ${'$'}aff = ${'$'}pdo->exec("INSERT INTO items (title) VALUES ('PdoA'),('PdoB')");
                    ${'$'}pdoLast = ${'$'}pdo->lastInsertId();
                    ${'$'}pdo->commit();

                    ${'$'}pStmt = ${'$'}pdo->prepare("SELECT id, title FROM items WHERE id = :target");
                    ${'$'}pStmt->execute([':target' => 77]);
                    ${'$'}pAssoc = ${'$'}pStmt->fetchAll(PDO::FETCH_ASSOC);

                    ${'$'}qPair = ${'$'}pdo->query("SELECT id, title FROM items")->fetchAll(PDO::FETCH_KEY_PAIR);
                    ${'$'}qObj = ${'$'}pdo->query("SELECT id, title FROM items")->fetch(PDO::FETCH_OBJ);

                    echo implode('|', [
                        ${'$'}esc,
                        ${'$'}insId,
                        ${'$'}r1['id'] . ':' . ${'$'}r1['title'],
                        ${'$'}stmtRow['id'] . ':' . ${'$'}stmtRow['title'],
                        ${'$'}drivers,
                        ${'$'}aff . ':' . ${'$'}pdoLast,
                        ${'$'}pAssoc[0]['id'] . ':' . ${'$'}pAssoc[0]['title'],
                        ${'$'}qPair[2],
                        ${'$'}qObj->title,
                    ]);
                """.trimIndent()
                val results = KphpE2ETestSupport.runPhpAcrossTiers(php)
                KphpE2ETestSupport.expectAllTiersOutput(
                    results,
                    "O\\'Brien|77|1:Alpha|77:PreparedRow|mysql|2:77|77:PreparedRow|Beta|Alpha"
                )
                expect(preparedSqlSeen.any { it == "SELECT id, title FROM items WHERE id = ?" }).toBe(true)
                expect(queriesSeen.contains("START TRANSACTION")).toBe(true)
                expect(queriesSeen.contains("COMMIT")).toBe(true)
            } finally {
                KphpE2ETestSupport.awaitLoopPromise(server.close(), 5_000L)
            }
        }
    }

    describe("KPHP SAPI: HTTP Server, FastCGI (FPM), KphpCli, and KphpCompileCli") {
        it("runs KphpCli (-r, -f, -l, -m, -v, -d) and KphpCompileCli") {
            KphpE2ETestSupport.ensureBundledExtensionsRegistered()
            val cli = KphpCli()
            val loader = PhpFileLoader.inMemory(
                mapOf(
                    "/sapi/app.php" to "<?php echo 'cli:' . (${'$'}argv[1] ?? 'none') . ':' . ini_get('memory_limit');",
                    "/sapi/bad.php" to "<?php function broken( {}"
                )
            )
            val rInline = cli.execute(listOf("-r", "echo 'inline:' . (20 + 22);"))
            expect(rInline.exitCode).toBe(0)
            expect(rInline.stdout).toBe("inline:42")

            val rFile = cli.execute(listOf("-d", "memory_limit=384M", "-f", "/sapi/app.php", "world"), fileLoader = loader)
            expect(rFile.exitCode).toBe(0)
            expect(rFile.stdout).toBe("cli:world:384M")

            val rLintOk = cli.execute(listOf("-l", "/sapi/app.php"), fileLoader = loader)
            expect(rLintOk.exitCode).toBe(0)
            expect(rLintOk.lintValid).toBe(true)

            val rLintBad = cli.execute(listOf("-l", "/sapi/bad.php"), fileLoader = loader)
            expect(rLintBad.exitCode).toBe(255)
            expect(rLintBad.lintValid).toBe(false)

            val rMods = cli.execute(listOf("-m"))
            expect(rMods.exitCode).toBe(0)
            expect(rMods.stdout).toContain("json")
            expect(rMods.stdout).toContain("pdo")

            val compileCli = KphpCompileCli()
            val cLoader = PhpFileLoader.inMemory(
                mapOf("/sapi/Svc.php" to "<?php class Svc { public function ok(): string { return 'ok'; } } echo (new Svc())->ok();")
            )
            val cRes = compileCli.run(listOf("--target=kotlin", "/sapi/Svc.php"), fileLoader = cLoader)
            expect(cRes.exitCode).toBe(0)
            expect(cRes.stdout).toContain("KOTLIN_WRAPPERS")
        }

        it("serves HTTP/1.1 requests on KphpHttpServer and FastCGI requests on KphpFastCgiServer") {
            KphpE2ETestSupport.ensureBundledExtensionsRegistered()
            val files = mapOf(
                "/srv/doc/index.php" to """
                    <?php
                    http_response_code(201);
                    header('X-Sapi: KPHP-HTTP');
                    echo 'q=' . (${'$'}_GET['q'] ?? '') . '|p=' . (${'$'}_POST['p'] ?? '');
                """.trimIndent(),
                "/srv/doc/app.css" to "body { margin: 0; }",
                "/srv/doc/noop.php" to "<?php const SAPI_NOOP = 1;"
            )
            val loader = PhpFileLoader.inMemory(files)
            val engine = PhpEngine()
            val compiler = KphpCompiler(engine, KphpCompilerOptions(fileLoader = loader))
            compiler.loadBundledExtensions()

            val httpServer = KphpHttpServer(
                documentRoot = "/srv/doc",
                compiler = compiler,
                fileLoader = loader
            )
            val fcgiServer = KphpFastCgiServer(
                compiler = compiler,
                documentRoot = "/srv/doc",
                fileLoader = loader
            )

            val loop = KNodeEventLoop.current()
            var httpStatus = 0
            var httpBody = ""
            var noopHeader: String? = null
            var cssBody = ""
            val fcgiOut = mutableListOf<Byte>()
            var httpDone = false
            var fcgiDone = false
            var failure: Throwable? = null
            var fcgiClient: KNodeNetSocket? = null

            try {
                loop.withCurrent {
                    httpServer.onError { if (failure == null) failure = it }
                    fcgiServer.onError { if (failure == null) failure = it }

                    httpServer.listen(0, "127.0.0.1") { httpPort ->
                        val req1 = KNodeHttp.request(
                            url = "http://127.0.0.1:$httpPort/?q=v1",
                            options = KNodeHttpRequestOptions(
                                method = "POST",
                                headers = mapOf("Content-Type" to "application/x-www-form-urlencoded", "Connection" to "close")
                            )
                        ) { resp ->
                            httpStatus = resp.statusCode ?: 0
                            resp.onData { httpBody += it.toString() }
                            resp.onEnd {
                                val req2 = KNodeHttp.request(
                                    url = "http://127.0.0.1:$httpPort/app.css",
                                    options = KNodeHttpRequestOptions(method = "GET", headers = mapOf("Connection" to "close"))
                                ) { r2 ->
                                    r2.onData { cssBody += it.toString() }
                                    r2.onEnd {
                                        val req3 = KNodeHttp.request(
                                            url = "http://127.0.0.1:$httpPort/noop.php",
                                            options = KNodeHttpRequestOptions(method = "GET", headers = mapOf("Connection" to "close"))
                                        ) { r3 ->
                                            noopHeader = r3.headers["x-kphp-noop"]
                                            r3.onData { }
                                            r3.onEnd { httpDone = true }
                                        }
                                        req3.onError { if (failure == null) failure = it }
                                        req3.end()
                                    }
                                }
                                req2.onError { if (failure == null) failure = it }
                                req2.end()
                            }
                        }
                        req1.onError { if (failure == null) failure = it }
                        req1.end(KNodeBuffer.from("p=ok"))
                    }

                    fcgiServer.listen(0, "127.0.0.1") { fcgiPort ->
                        var rx = ByteArray(0)
                        lateinit var client: KNodeNetSocket
                        client = KNodeNet.connect(fcgiPort, "127.0.0.1") {
                            val reqId = 1
                            val begin = KphpFastCgiRecord.encodeRecord(
                                KphpFastCgiRecord.FCGI_BEGIN_REQUEST,
                                reqId,
                                KphpFastCgiRecord.encodeBeginRequest(KphpFastCgiRecord.FCGI_RESPONDER, keepConnection = false)
                            )
                            val pBytes = KphpFastCgiRecord.encodeNameValuePairs(
                                mapOf(
                                    "SCRIPT_FILENAME" to "/srv/doc/index.php",
                                    "REQUEST_URI" to "/?q=fcgi",
                                    "QUERY_STRING" to "q=fcgi",
                                    "REQUEST_METHOD" to "GET"
                                )
                            )
                            client.write(KNodeBuffer.from(begin))
                            client.write(KNodeBuffer.from(KphpFastCgiRecord.encodeRecord(KphpFastCgiRecord.FCGI_PARAMS, reqId, pBytes)))
                            client.write(KNodeBuffer.from(KphpFastCgiRecord.encodeRecord(KphpFastCgiRecord.FCGI_PARAMS, reqId)))
                            client.write(KNodeBuffer.from(KphpFastCgiRecord.encodeRecord(KphpFastCgiRecord.FCGI_STDIN, reqId)))
                        }
                        fcgiClient = client
                        client.onError { if (failure == null) failure = it }
                        client.onData { chunk ->
                            val arr = chunk.toByteArray()
                            val merged = rx + arr
                            var off = 0
                            while (true) {
                                val dec = KphpFastCgiRecord.tryDecode(merged, off, merged.size) ?: break
                                off += dec.totalBytesConsumed
                                when (dec.record.type) {
                                    KphpFastCgiRecord.FCGI_STDOUT -> for (b in dec.record.content) fcgiOut.add(b)
                                    KphpFastCgiRecord.FCGI_END_REQUEST -> fcgiDone = true
                                }
                            }
                            rx = if (off < merged.size) merged.copyOfRange(off, merged.size) else ByteArray(0)
                        }
                    }
                }

                val deadline = TimeSource.Monotonic.markNow()
                while ((!httpDone || !fcgiDone) && failure == null && deadline.elapsedNow().inWholeMilliseconds < 10_000L) {
                    loop.runOnce()
                }
            } finally {
                fcgiClient?.destroy()
                httpServer.close()
                fcgiServer.close()
                repeat(5) { loop.runOnce() }
            }

            failure?.let { throw it }
            expect(httpDone).toBe(true)
            expect(fcgiDone).toBe(true)
            expect(httpStatus).toBe(201)
            expect(httpBody).toBe("q=v1|p=ok")
            expect(cssBody).toBe("body { margin: 0; }")
            expect(noopHeader).toBe("true")
            expect(fcgiOut.toByteArray().decodeToString()).toContain("q=fcgi|p=")
        }
    }
}

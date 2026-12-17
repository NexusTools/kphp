package com.nexustools.kphp.extensions.pdo

import com.nexustools.knode.buffer.KNodeBuffer
import com.nexustools.knode.jest.dsl.JestSuite
import com.nexustools.knode.jest.dsl.JestSuiteNode
import com.nexustools.knode.jest.dsl.expect
import com.nexustools.knode.jest.dsl.jestSuite
import com.nexustools.knode.loop.KNodeEventLoop
import com.nexustools.knode.model.KNodeFsRmOptions
import com.nexustools.knode.modules.fs.KNodeFs
import com.nexustools.knode.modules.net.KNodeNet
import com.nexustools.knode.modules.os.KNodeOs
import com.nexustools.knode.modules.path.KNodePath
import com.nexustools.knode.mysql.MysqlCapabilities
import com.nexustools.knode.mysql.MysqlCharset
import com.nexustools.knode.mysql.MysqlColumnType
import com.nexustools.knode.mysql.MysqlWireCodec
import com.nexustools.knode.promise.KNodePromise
import com.nexustools.kphp.abi.KphpAbiValue
import com.nexustools.kphp.abi.KphpInMemoryExtensionRegistrar
import com.nexustools.kphp.runtime.KphpAsyncBridge
import com.nexustools.kphp.runtime.PhpClassMeta
import com.nexustools.kphp.runtime.PhpEngine
import com.nexustools.kphp.runtime.PhpLiteralCell
import com.nexustools.kphp.runtime.PhpThrowable
import com.nexustools.kphp.runtime.PhpValue
import com.nexustools.kphp.runtime.PhpVariableCell

@JestSuite
val pdoCoverageClosureSuite: JestSuiteNode = jestSuite("PdoCoverageClosureSuite") {
    describe("PdoSqlRewriter edge cases, DSN parsing, PDO error modes, transactions, and all PDOStatement fetch/bind modes") {
        it("rewrites SQL ignoring #, --, /* */, single/double/backtick quotes, and parses localhost/charset DSNs") {
            val dsn = PdoSqlRewriter.parseDsn("mysql:host=localhost;port=3307;dbname=mydb;charset=utf8mb4")
            expect(dsn.host).toBe("127.0.0.1")
            expect(dsn.port).toBe(3307)
            expect(dsn.database).toBe("mydb")
            expect(dsn.charset).toBe("utf8mb4")

            var badDsn = false
            try {
                PdoSqlRewriter.parseDsn("invalid_no_colon")
            } catch (_: IllegalArgumentException) {
                badDsn = true
            }
            expect(badDsn).toBe(true)

            val sql = """
                SELECT ':not_param', ''':still_no''', "?1", `col:name`, :real_a
                -- :comment_param ?
                # :hash_param ?
                /* :block_param ? */
                WHERE x = ? AND y = :real_b
            """.trimIndent()
            val rw = PdoSqlRewriter.rewriteNamedParams(sql)
            expect(rw.namedParams).toEqual(listOf(":real_a", ":real_b"))
            expect(rw.positionalCount).toBe(1)
            expect(rw.sql).toContain("':not_param'")
            expect(rw.sql).toContain("`col:name`")
            expect(rw.sql).toContain("WHERE x = ? AND y = ?")
        }

        it("covers bindParam/bindValue, FETCH_NUM/BOTH/COLUMN/CLASS, Iterator, CASE_UPPER/LOWER, rollBack, quote, and ERR_Packet modes") {
            val server = KNodeNet.createServer { socket ->
                val assembler = MysqlWireCodec.FrameAssembler()
                var phase = 0
                socket.write(KNodeBuffer.wrap(MysqlWireCodec.framePayload(buildCovPdoHandshake(), 0).first))

                socket.onData { chunk ->
                    assembler.feed(chunk.toByteArray())
                    while (true) {
                        val pkt = assembler.nextPacket() ?: break
                        val nextSeq = (pkt.sequenceId + 1) and 0xFF
                        if (phase == 0) {
                            phase = 1
                            socket.write(KNodeBuffer.wrap(MysqlWireCodec.framePayload(buildCovPdoOk(0L, 0L), nextSeq).first))
                        } else {
                            when (pkt.headerByte(0)) {
                                0x01 -> socket.end()
                                0x03 -> {
                                    val sql = pkt.payload.decodeToString(1, pkt.payload.size)
                                    if (sql.contains("BAD_SQL")) {
                                        socket.write(KNodeBuffer.wrap(MysqlWireCodec.framePayload(buildCovPdoErr(1064, "42000", "Bad SQL"), nextSeq).first))
                                    } else if (sql.trim().uppercase().startsWith("SELECT")) {
                                        sendCovPdoRows(socket, nextSeq, binaryMode = false)
                                    } else {
                                        socket.write(KNodeBuffer.wrap(MysqlWireCodec.framePayload(buildCovPdoOk(1L, 12L), nextSeq).first))
                                    }
                                }
                                0x16 -> {
                                    val sql = pkt.payload.decodeToString(1, pkt.payload.size)
                                    if (sql.contains("BAD_PREP")) {
                                        socket.write(KNodeBuffer.wrap(MysqlWireCodec.framePayload(buildCovPdoErr(1064, "42000", "Bad prepare"), nextSeq).first))
                                    } else {
                                        sendCovPdoPrepareOk(socket, nextSeq, 1, 2, 2)
                                    }
                                }
                                0x17 -> sendCovPdoRows(socket, nextSeq, binaryMode = true)
                                else -> socket.write(KNodeBuffer.wrap(MysqlWireCodec.framePayload(buildCovPdoOk(0L, 0L), nextSeq).first))
                            }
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

            try {
                val engine = PhpEngine(extensions = listOf(PdoExtension()))
                engine.registerClass(PhpClassMeta("RowItem"))
                val ctx = engine.createContext()
                val warnings = mutableListOf<String>()
                ctx.setErrorHandler(
                    PhpValue.PhpClosure { _, callArgs ->
                        warnings.add(callArgs[1].get().toPhpString())
                        PhpValue.PhpBool.TRUE
                    }
                )

                expect((ctx.callMethod(ctx.createObject("PDO", listOf(
                    PhpLiteralCell(PhpValue.PhpString.fromString("mysql:host=localhost;port=$port;dbname=app")),
                    PhpLiteralCell(PhpValue.PhpString.fromString("root")),
                    PhpLiteralCell(PhpValue.PhpString.fromString("")),
                    PhpLiteralCell(PhpValue.PhpArray.assocOf(
                        PdoExtension.ATTR_ERRMODE.toString() to PhpValue.PhpInt(PdoExtension.ERRMODE_SILENT.toLong())
                    ))
                )), "getAvailableDrivers") as PhpValue.PhpArray).size).toBe(1)

                val pdo = ctx.createObject(
                    "PDO",
                    listOf(
                        PhpLiteralCell(PhpValue.PhpString.fromString("mysql:host=localhost;port=$port;dbname=app")),
                        PhpLiteralCell(PhpValue.PhpString.fromString("root")),
                        PhpLiteralCell(PhpValue.PhpString.fromString("")),
                        PhpLiteralCell(PhpValue.PhpArray.assocOf(
                            PdoExtension.ATTR_ERRMODE.toString() to PhpValue.PhpInt(PdoExtension.ERRMODE_SILENT.toLong()),
                            PdoExtension.ATTR_CASE.toString() to PhpValue.PhpInt(PdoExtension.CASE_UPPER.toLong()),
                            PdoExtension.ATTR_DEFAULT_FETCH_MODE.toString() to PhpValue.PhpInt(PdoExtension.FETCH_BOTH.toLong()),
                            PdoExtension.ATTR_EMULATE_PREPARES.toString() to PhpValue.PhpBool.TRUE
                        ))
                    )
                )

                // getAttribute / setAttribute / quote
                expect(ctx.callMethod(pdo, "getAttribute", listOf(PhpLiteralCell(PhpValue.PhpInt(PdoExtension.ATTR_ERRMODE.toLong())))).toPhpInt()).toBe(PdoExtension.ERRMODE_SILENT.toLong())
                expect(ctx.callMethod(pdo, "getAttribute", listOf(PhpLiteralCell(PhpValue.PhpInt(PdoExtension.ATTR_CASE.toLong())))).toPhpInt()).toBe(PdoExtension.CASE_UPPER.toLong())
                expect(ctx.callMethod(pdo, "getAttribute", listOf(PhpLiteralCell(PhpValue.PhpInt(PdoExtension.ATTR_DEFAULT_FETCH_MODE.toLong())))).toPhpInt()).toBe(PdoExtension.FETCH_BOTH.toLong())
                expect(ctx.callMethod(pdo, "getAttribute", listOf(PhpLiteralCell(PhpValue.PhpInt(PdoExtension.ATTR_EMULATE_PREPARES.toLong()))))).toBe(PhpValue.PhpBool.TRUE)
                expect(ctx.callMethod(pdo, "getAttribute", listOf(PhpLiteralCell(PhpValue.PhpInt(9999L))))).toBe(PhpValue.PhpNull)
                expect(ctx.callMethod(pdo, "quote", listOf(PhpLiteralCell(PhpValue.PhpString.fromString("a'b\\c\n\r\u0000\"")))).toPhpString()).toContain("\\'")

                // Transaction rollBack & double beginTransaction / commit error under ERRMODE_SILENT
                expect(ctx.callMethod(pdo, "commit")).toBe(PhpValue.PhpBool.FALSE)
                expect(ctx.callMethod(pdo, "rollBack")).toBe(PhpValue.PhpBool.FALSE)
                expect(ctx.callMethod(pdo, "beginTransaction")).toBe(PhpValue.PhpBool.TRUE)
                expect(ctx.callMethod(pdo, "beginTransaction")).toBe(PhpValue.PhpBool.FALSE)
                expect(ctx.callMethod(pdo, "rollBack")).toBe(PhpValue.PhpBool.TRUE)

                // bindParam + bindValue positional & named
                val stmtPos = ctx.callMethod(pdo, "prepare", listOf(PhpLiteralCell(PhpValue.PhpString.fromString("SELECT id, title FROM items WHERE id = ? AND flag = ?"))))
                val p1 = PhpVariableCell(PhpValue.PhpInt(1L))
                expect(ctx.callMethod(stmtPos, "bindParam", listOf(PhpLiteralCell(PhpValue.PhpInt(1L)), p1, PhpLiteralCell(PhpValue.PhpInt(PdoExtension.PARAM_INT.toLong()))))).toBe(PhpValue.PhpBool.TRUE)
                expect(ctx.callMethod(stmtPos, "bindValue", listOf(PhpLiteralCell(PhpValue.PhpInt(2L)), PhpLiteralCell(PhpValue.PhpBool.TRUE), PhpLiteralCell(PhpValue.PhpInt(PdoExtension.PARAM_BOOL.toLong()))))).toBe(PhpValue.PhpBool.TRUE)
                expect(ctx.callMethod(stmtPos, "execute")).toBe(PhpValue.PhpBool.TRUE)
                expect(ctx.callMethod(stmtPos, "columnCount").toPhpInt()).toBe(2L)
                val colMeta = ctx.callMethod(stmtPos, "getColumnMeta", listOf(PhpLiteralCell(PhpValue.PhpInt(0L)))) as PhpValue.PhpArray
                expect(colMeta["name"]?.toPhpString()).toBe("id")
                expect(ctx.callMethod(stmtPos, "getColumnMeta", listOf(PhpLiteralCell(PhpValue.PhpInt(99L))))).toBe(PhpValue.PhpBool.FALSE)

                // Fetch modes: FETCH_NUM, FETCH_BOTH (CASE_UPPER), fetchColumn, fetchObject, FETCH_CLASS, Iterator
                val rowNum = ctx.callMethod(stmtPos, "fetch", listOf(PhpLiteralCell(PhpValue.PhpInt(PdoExtension.FETCH_NUM.toLong())))) as PhpValue.PhpArray
                expect(rowNum[1L]?.toPhpString()).toBe("First")
                expect(ctx.callMethod(stmtPos, "fetchColumn", listOf(PhpLiteralCell(PhpValue.PhpInt(1L)))).toPhpString()).toBe("Second")
                expect(ctx.callMethod(stmtPos, "fetchColumn", listOf(PhpLiteralCell(PhpValue.PhpInt(0L))))).toBe(PhpValue.PhpBool.FALSE)
                expect(ctx.callMethod(stmtPos, "closeCursor")).toBe(PhpValue.PhpBool.TRUE)

                // Iterator rewind/valid/current/key/next + setFetchMode(FETCH_CLASS)
                ctx.callMethod(stmtPos, "setFetchMode", listOf(PhpLiteralCell(PhpValue.PhpInt(PdoExtension.FETCH_CLASS.toLong())), PhpLiteralCell(PhpValue.PhpString.fromString("RowItem"))))
                ctx.callMethod(stmtPos, "rewind")
                expect(ctx.callMethod(stmtPos, "valid")).toBe(PhpValue.PhpBool.TRUE)
                expect(ctx.callMethod(stmtPos, "key").toPhpInt()).toBe(0L)
                val clsObj = ctx.callMethod(stmtPos, "current") as PhpValue.PhpObject
                expect(ctx.getProperty(clsObj, "TITLE").toPhpString()).toBe("First")
                ctx.callMethod(stmtPos, "next")
                expect(ctx.callMethod(stmtPos, "key").toPhpInt()).toBe(1L)

                ctx.callMethod(stmtPos, "rewind")
                val fetchedObj = ctx.callMethod(stmtPos, "fetchObject", listOf(PhpLiteralCell(PhpValue.PhpString.fromString("RowItem")))) as PhpValue.PhpObject
                expect(ctx.getProperty(fetchedObj, "ID").toPhpInt()).toBe(1L)
                expect(ctx.callMethod(stmtPos, "errorCode").toPhpString()).toBe("00000")
                expect((ctx.callMethod(stmtPos, "errorInfo") as PhpValue.PhpArray)[0L]?.toPhpString()).toBe("00000")

                // Named params with bindValue + PARAM_LOB / PARAM_NULL + CASE_LOWER + FETCH_BOTH + FETCH_COLUMN
                ctx.callMethod(pdo, "setAttribute", listOf(PhpLiteralCell(PhpValue.PhpInt(PdoExtension.ATTR_CASE.toLong())), PhpLiteralCell(PhpValue.PhpInt(PdoExtension.CASE_LOWER.toLong()))))
                val stmtNamed = ctx.callMethod(pdo, "prepare", listOf(PhpLiteralCell(PhpValue.PhpString.fromString("SELECT id, title FROM items WHERE a = :a AND b = :b"))))
                ctx.callMethod(stmtNamed, "bindValue", listOf(PhpLiteralCell(PhpValue.PhpString.fromString("a")), PhpLiteralCell(PhpValue.PhpString.fromString("blob")), PhpLiteralCell(PhpValue.PhpInt(PdoExtension.PARAM_LOB.toLong()))))
                ctx.callMethod(stmtNamed, "bindValue", listOf(PhpLiteralCell(PhpValue.PhpString.fromString(":b")), PhpLiteralCell(PhpValue.PhpNull), PhpLiteralCell(PhpValue.PhpInt(PdoExtension.PARAM_NULL.toLong()))))
                expect(ctx.callMethod(stmtNamed, "execute")).toBe(PhpValue.PhpBool.TRUE)
                val allCols = ctx.callMethod(stmtNamed, "fetchAll", listOf(PhpLiteralCell(PhpValue.PhpInt(PdoExtension.FETCH_COLUMN.toLong())), PhpLiteralCell(PhpValue.PhpInt(1L)))) as PhpValue.PhpArray
                expect(allCols[0L]?.toPhpString()).toBe("First")

                // Error modes: SILENT -> WARNING -> EXCEPTION
                expect(ctx.callMethod(pdo, "query", listOf(PhpLiteralCell(PhpValue.PhpString.fromString("BAD_SQL"))))).toBe(PhpValue.PhpBool.FALSE)
                expect(ctx.callMethod(pdo, "errorCode").toPhpString()).toBe("42000")
                expect((ctx.callMethod(pdo, "errorInfo") as PhpValue.PhpArray)[1L]?.toPhpInt()).toBe(1064L)

                ctx.callMethod(pdo, "setAttribute", listOf(PhpLiteralCell(PhpValue.PhpInt(PdoExtension.ATTR_ERRMODE.toLong())), PhpLiteralCell(PhpValue.PhpInt(PdoExtension.ERRMODE_WARNING.toLong()))))
                expect(ctx.callMethod(pdo, "exec", listOf(PhpLiteralCell(PhpValue.PhpString.fromString("BAD_SQL"))))).toBe(PhpValue.PhpBool.FALSE)
                expect(warnings.isNotEmpty()).toBe(true)

                ctx.callMethod(pdo, "setAttribute", listOf(PhpLiteralCell(PhpValue.PhpInt(PdoExtension.ATTR_ERRMODE.toLong())), PhpLiteralCell(PhpValue.PhpInt(PdoExtension.ERRMODE_EXCEPTION.toLong()))))
                var threwPrep = false
                try {
                    ctx.callMethod(pdo, "prepare", listOf(PhpLiteralCell(PhpValue.PhpString.fromString("BAD_PREP"))))
                } catch (_: PhpThrowable) {
                    threwPrep = true
                }
                expect(threwPrep).toBe(true)

                ctx.close()
                engine.close()
            } finally {
                KphpAsyncBridge.awaitPromise(server.close(), 5_000L)
            }
        }

        it("registers cleanly in KphpInMemoryExtensionRegistrar") {
            val reg = KphpInMemoryExtensionRegistrar()
            PdoExtension().register(reg)
            expect(reg.invokeFunction("pdo_drivers").asString().isNotEmpty()).toBe(true)
            expect(reg.invokeFunction("pdo_drivers", listOf(
                KphpAbiValue.Null,
                KphpAbiValue.Bool(true),
                KphpAbiValue.IntVal(1L),
                KphpAbiValue.FloatVal(1.5),
                KphpAbiValue.Str("s"),
                KphpAbiValue.Bytes(byteArrayOf(0x01))
            )).asString().isNotEmpty()).toBe(true)
            reg.shutdown()
        }

        it("covers DSN/SSL/connect error branches, tx server errors, FETCH_BOTH/CASE_LOWER, numeric string bind, and quote fallback") {
            var failStartTx = false
            var failCommit = false
            var failRollback = false
            var failExec = false
            var rejectHandshake = false

            val server = KNodeNet.createServer { socket ->
                if (rejectHandshake) {
                    socket.write(KNodeBuffer.wrap(MysqlWireCodec.framePayload(buildCovPdoErr(1045, "28000", "Access denied"), 0).first))
                    socket.end()
                    return@createServer
                }
                val assembler = MysqlWireCodec.FrameAssembler()
                var phase = 0
                socket.write(KNodeBuffer.wrap(MysqlWireCodec.framePayload(buildCovPdoHandshake(), 0).first))

                socket.onData { chunk ->
                    assembler.feed(chunk.toByteArray())
                    while (true) {
                        val pkt = assembler.nextPacket() ?: break
                        val nextSeq = (pkt.sequenceId + 1) and 0xFF
                        if (phase == 0) {
                            phase = 1
                            socket.write(KNodeBuffer.wrap(MysqlWireCodec.framePayload(buildCovPdoOk(0L, 0L), nextSeq).first))
                        } else {
                            when (pkt.headerByte(0)) {
                                0x01 -> socket.end()
                                0x03 -> {
                                    val sql = pkt.payload.decodeToString(1, pkt.payload.size).trim().uppercase()
                                    when {
                                        (failStartTx && sql == "START TRANSACTION") ||
                                            (failCommit && sql == "COMMIT") ||
                                            (failRollback && sql == "ROLLBACK") -> {
                                            socket.write(KNodeBuffer.wrap(MysqlWireCodec.framePayload(buildCovPdoErr(1205, "HY000", "Tx error"), nextSeq).first))
                                        }
                                        sql.startsWith("SELECT") -> sendCovPdoRows(socket, nextSeq, binaryMode = false)
                                        else -> socket.write(KNodeBuffer.wrap(MysqlWireCodec.framePayload(buildCovPdoOk(1L, 12L), nextSeq).first))
                                    }
                                }
                                0x16 -> {
                                    val sql = pkt.payload.decodeToString(1, pkt.payload.size)
                                    if (sql.contains("BAD_PREP")) {
                                        socket.write(KNodeBuffer.wrap(MysqlWireCodec.framePayload(buildCovPdoErr(1064, "42000", "Bad prepare"), nextSeq).first))
                                    } else {
                                        sendCovPdoPrepareOk(socket, nextSeq, 1, 1, 2)
                                    }
                                }
                                0x17 -> {
                                    if (failExec) {
                                        socket.write(KNodeBuffer.wrap(MysqlWireCodec.framePayload(buildCovPdoErr(1210, "HY000", "Execute error"), nextSeq).first))
                                    } else {
                                        sendCovPdoRows(socket, nextSeq, binaryMode = true)
                                    }
                                }
                                else -> socket.write(KNodeBuffer.wrap(MysqlWireCodec.framePayload(buildCovPdoOk(0L, 0L), nextSeq).first))
                            }
                        }
                    }
                }
            }

            val loop = KNodeEventLoop.current()
            val listenPromise = KNodePromise<Unit>(loop) { resolve, _ ->
                loop.withCurrent { server.listen(0, "127.0.0.1") { resolve(Unit) } }
            }
            KphpAsyncBridge.awaitPromise(listenPromise, 5_000L)
            val port = server.address()!!.port

            val tempDir = KNodeFs.mkdtempSync(KNodePath.join(KNodeOs.tmpdir(), "kphp_pdo_ssl_"))
            val caFile = KNodePath.join(tempDir, "ca.pem")
            val certFile = KNodePath.join(tempDir, "cert.pem")
            val keyFile = KNodePath.join(tempDir, "key.pem")
            KNodeFs.writeFileSync(caFile, KNodeBuffer.from("dummy-ca"))
            KNodeFs.writeFileSync(certFile, KNodeBuffer.from("dummy-cert"))
            KNodeFs.writeFileSync(keyFile, KNodeBuffer.from("dummy-key"))

            try {
                val engine = PhpEngine(extensions = listOf(PdoExtension()))
                val ctx = engine.createContext()

                // 1. Constructor error branches: invalid DSN, non-mysql driver, missing SSL CA file, SSL config + handshake error
                for (badCall in listOf<() -> Unit>(
                    { ctx.createObject("PDO", listOf(PhpLiteralCell(PhpValue.PhpString.fromString("no_colon")))) },
                    { ctx.createObject("PDO", listOf(PhpLiteralCell(PhpValue.PhpString.fromString("sqlite::memory:")))) },
                    {
                        ctx.createObject("PDO", listOf(
                            PhpLiteralCell(PhpValue.PhpString.fromString("mysql:host=127.0.0.1;port=$port")),
                            PhpLiteralCell(PhpValue.PhpString.fromString("root")),
                            PhpLiteralCell(PhpValue.PhpString.EMPTY),
                            PhpLiteralCell(PhpValue.PhpArray.assocOf(
                                PdoExtension.MYSQL_ATTR_SSL_CA.toString() to PhpValue.PhpString.fromString(KNodePath.join(tempDir, "missing.pem"))
                            ))
                        ))
                    },
                    {
                        ctx.createObject("PDO", listOf(
                            PhpLiteralCell(PhpValue.PhpString.fromString("mysql:host=127.0.0.1;port=$port")),
                            PhpLiteralCell(PhpValue.PhpString.fromString("root")),
                            PhpLiteralCell(PhpValue.PhpString.EMPTY),
                            PhpLiteralCell(PhpValue.PhpArray.assocOf(
                                PdoExtension.MYSQL_ATTR_SSL_CA.toString() to PhpValue.PhpString.fromString(caFile),
                                PdoExtension.MYSQL_ATTR_SSL_CERT.toString() to PhpValue.PhpString.fromString(certFile),
                                PdoExtension.MYSQL_ATTR_SSL_KEY.toString() to PhpValue.PhpString.fromString(keyFile),
                                PdoExtension.MYSQL_ATTR_SSL_VERIFY_SERVER_CERT.toString() to PhpValue.PhpBool.TRUE
                            ))
                        ))
                    },
                    {
                        ctx.createObject("PDO", listOf(
                            PhpLiteralCell(PhpValue.PhpString.fromString("mysql:host=127.0.0.1;port=$port")),
                            PhpLiteralCell(PhpValue.PhpString.fromString("root")),
                            PhpLiteralCell(PhpValue.PhpString.EMPTY),
                            PhpLiteralCell(PhpValue.PhpArray.assocOf(
                                PdoExtension.MYSQL_ATTR_SSL_VERIFY_SERVER_CERT.toString() to PhpValue.PhpBool.FALSE
                            ))
                        ))
                    }
                )) {
                    var threw = false
                    try {
                        badCall()
                    } catch (_: PhpThrowable) {
                        threw = true
                    }
                    expect(threw).toBe(true)
                }

                rejectHandshake = true
                var handshakeThrew = false
                try {
                    ctx.createObject("PDO", listOf(PhpLiteralCell(PhpValue.PhpString.fromString("mysql:host=127.0.0.1;port=$port"))))
                } catch (_: PhpThrowable) {
                    handshakeThrew = true
                }
                expect(handshakeThrew).toBe(true)
                rejectHandshake = false

                // 2. Uninitialized PDO quote fallback (escapeSqlStringLiteral)
                val rawPdo = PhpValue.PhpObject(engine.classes["pdo"]!!, ctx)
                expect(ctx.callMethod(rawPdo, "quote", listOf(PhpLiteralCell(PhpValue.PhpString.fromString("a\u0000\n\r\\'\"\u001Ab")))).toPhpString())
                    .toBe("'a\\0\\n\\r\\\\\\'\\\"\\Zb'")

                // 3. Connected PDO in ERRMODE_SILENT: unknown attribute, prepare fail, tx server errors, FETCH_BOTH, CASE_LOWER, numeric string bindParam, stmt execute fail
                val pdo = ctx.createObject(
                    "PDO",
                    listOf(
                        PhpLiteralCell(PhpValue.PhpString.fromString("mysql:host=127.0.0.1;port=$port;dbname=app")),
                        PhpLiteralCell(PhpValue.PhpString.fromString("root")),
                        PhpLiteralCell(PhpValue.PhpString.EMPTY),
                        PhpLiteralCell(PhpValue.PhpArray.assocOf(
                            PdoExtension.ATTR_ERRMODE.toString() to PhpValue.PhpInt(PdoExtension.ERRMODE_SILENT.toLong()),
                            PdoExtension.ATTR_CASE.toString() to PhpValue.PhpInt(PdoExtension.CASE_LOWER.toLong())
                        ))
                    )
                )

                expect(ctx.callMethod(pdo, "setAttribute", listOf(PhpLiteralCell(PhpValue.PhpInt(9999L)), PhpLiteralCell(PhpValue.PhpInt(1L))))).toBe(PhpValue.PhpBool.TRUE)
                expect(ctx.callMethod(pdo, "prepare", listOf(PhpLiteralCell(PhpValue.PhpString.fromString("BAD_PREP"))))).toBe(PhpValue.PhpBool.FALSE)

                failStartTx = true
                expect(ctx.callMethod(pdo, "beginTransaction")).toBe(PhpValue.PhpBool.FALSE)
                failStartTx = false

                expect(ctx.callMethod(pdo, "beginTransaction")).toBe(PhpValue.PhpBool.TRUE)
                failCommit = true
                expect(ctx.callMethod(pdo, "commit")).toBe(PhpValue.PhpBool.FALSE)
                failCommit = false
                failRollback = true
                expect(ctx.callMethod(pdo, "rollBack")).toBe(PhpValue.PhpBool.FALSE)
                failRollback = false
                expect(ctx.callMethod(pdo, "rollBack")).toBe(PhpValue.PhpBool.TRUE)

                val stmt = ctx.callMethod(pdo, "prepare", listOf(PhpLiteralCell(PhpValue.PhpString.fromString("SELECT id, title FROM items WHERE id = ?"))))
                val pv = PhpVariableCell(PhpValue.PhpInt(1L))
                expect(ctx.callMethod(stmt, "bindParam", listOf(PhpLiteralCell(PhpValue.PhpString.fromString("1")), pv))).toBe(PhpValue.PhpBool.TRUE)
                expect(ctx.callMethod(stmt, "execute")).toBe(PhpValue.PhpBool.TRUE)

                val both = ctx.callMethod(stmt, "fetch", listOf(PhpLiteralCell(PhpValue.PhpInt(PdoExtension.FETCH_BOTH.toLong())))) as PhpValue.PhpArray
                expect(both[0L]?.toPhpInt()).toBe(1L)
                expect(both["title"]?.toPhpString()).toBe("First")

                failExec = true
                expect(ctx.callMethod(stmt, "execute")).toBe(PhpValue.PhpBool.FALSE)
                expect(ctx.callMethod(stmt, "errorCode").toPhpString()).toBe("HY000")
                failExec = false

                ctx.close()
                engine.close()
            } finally {
                KNodeFs.rmSync(tempDir, KNodeFsRmOptions(recursive = true, force = true))
                KphpAsyncBridge.awaitPromise(server.close(), 5_000L)
            }
        }
    }
}

private fun buildCovPdoHandshake(): ByteArray {
    val pkt = mutableListOf<Byte>()
    pkt.add(10)
    MysqlWireCodec.writeNullTerminatedString(pkt, "8.4.0-kphp-pdo")
    MysqlWireCodec.appendInt32LE(pkt, 2)
    for (i in 1..8) pkt.add(i.toByte())
    pkt.add(0)
    val caps = MysqlCapabilities.CLIENT_PROTOCOL_41 or
        MysqlCapabilities.CLIENT_SECURE_CONNECTION or
        MysqlCapabilities.CLIENT_PLUGIN_AUTH or
        MysqlCapabilities.CLIENT_TRANSACTIONS or
        MysqlCapabilities.CLIENT_DEPRECATE_EOF
    MysqlWireCodec.appendInt16LE(pkt, caps and 0xFFFF)
    pkt.add(MysqlCharset.UTF8MB4_0900_AI_CI.id.toByte())
    MysqlWireCodec.appendInt16LE(pkt, MysqlCapabilities.SERVER_STATUS_AUTOCOMMIT)
    MysqlWireCodec.appendInt16LE(pkt, (caps ushr 16) and 0xFFFF)
    pkt.add(21)
    for (i in 0 until 10) pkt.add(0)
    for (i in 9..20) pkt.add(i.toByte())
    pkt.add(0)
    MysqlWireCodec.writeNullTerminatedString(pkt, "mysql_native_password")
    return pkt.toByteArray()
}

private fun buildCovPdoOk(affected: Long, insertId: Long, headerByte: Int = 0x00): ByteArray {
    val out = mutableListOf<Byte>()
    out.add(headerByte.toByte())
    MysqlWireCodec.writeLenEncInt(out, affected)
    MysqlWireCodec.writeLenEncInt(out, insertId)
    MysqlWireCodec.appendInt16LE(out, MysqlCapabilities.SERVER_STATUS_AUTOCOMMIT)
    MysqlWireCodec.appendInt16LE(out, 0)
    return out.toByteArray()
}

private fun buildCovPdoErr(code: Int, sqlState: String, msg: String): ByteArray {
    val out = mutableListOf<Byte>()
    out.add(0xFF.toByte())
    MysqlWireCodec.appendInt16LE(out, code)
    out.add('#'.code.toByte())
    for (b in sqlState.take(5).padEnd(5, '0').encodeToByteArray()) out.add(b)
    for (b in msg.encodeToByteArray()) out.add(b)
    return out.toByteArray()
}

private fun buildCovPdoCol(name: String, type: MysqlColumnType): ByteArray {
    val out = mutableListOf<Byte>()
    MysqlWireCodec.writeLenEncString(out, "def")
    MysqlWireCodec.writeLenEncString(out, "app")
    MysqlWireCodec.writeLenEncString(out, "items")
    MysqlWireCodec.writeLenEncString(out, "items")
    MysqlWireCodec.writeLenEncString(out, name)
    MysqlWireCodec.writeLenEncString(out, name)
    out.add(0x0C)
    MysqlWireCodec.appendInt16LE(out, 255)
    MysqlWireCodec.appendInt32LE(out, 255)
    out.add(type.code.toByte())
    MysqlWireCodec.appendInt16LE(out, 0)
    out.add(0)
    MysqlWireCodec.appendInt16LE(out, 0)
    return out.toByteArray()
}

private fun sendCovPdoRows(socket: com.nexustools.knode.api.KNodeNetSocket, startSeq: Int, binaryMode: Boolean) {
    var seq = startSeq
    val packets = mutableListOf<Byte>()
    fun addPkt(payload: ByteArray) {
        val (framed, next) = MysqlWireCodec.framePayload(payload, seq)
        for (b in framed) packets.add(b)
        seq = next
    }
    addPkt(byteArrayOf(2))
    addPkt(buildCovPdoCol("id", MysqlColumnType.LONG))
    addPkt(buildCovPdoCol("title", MysqlColumnType.VAR_STRING))

    val rows = listOf(1 to "First", 2 to "Second")
    for ((id, title) in rows) {
        val row = mutableListOf<Byte>()
        if (binaryMode) {
            row.add(0x00)
            row.add(0x00)
            MysqlWireCodec.appendInt32LE(row, id)
            MysqlWireCodec.writeLenEncString(row, title)
        } else {
            MysqlWireCodec.writeLenEncString(row, id.toString())
            MysqlWireCodec.writeLenEncString(row, title)
        }
        addPkt(row.toByteArray())
    }
    addPkt(buildCovPdoOk(0L, 0L, headerByte = 0xFE))
    socket.write(KNodeBuffer.wrap(packets.toByteArray()))
}

private fun sendCovPdoPrepareOk(socket: com.nexustools.knode.api.KNodeNetSocket, startSeq: Int, stmtId: Int, paramCount: Int, colCount: Int) {
    var seq = startSeq
    val packets = mutableListOf<Byte>()
    fun addPkt(payload: ByteArray) {
        val (framed, next) = MysqlWireCodec.framePayload(payload, seq)
        for (b in framed) packets.add(b)
        seq = next
    }
    val ok = mutableListOf<Byte>()
    ok.add(0x00)
    MysqlWireCodec.appendInt32LE(ok, stmtId)
    MysqlWireCodec.appendInt16LE(ok, colCount)
    MysqlWireCodec.appendInt16LE(ok, paramCount)
    ok.add(0x00)
    MysqlWireCodec.appendInt16LE(ok, 0)
    addPkt(ok.toByteArray())
    for (i in 0 until paramCount) addPkt(buildCovPdoCol("p$i", MysqlColumnType.VAR_STRING))
    for (i in 0 until colCount) addPkt(buildCovPdoCol(if (i == 0) "id" else "title", if (i == 0) MysqlColumnType.LONG else MysqlColumnType.VAR_STRING))
    socket.write(KNodeBuffer.wrap(packets.toByteArray()))
}

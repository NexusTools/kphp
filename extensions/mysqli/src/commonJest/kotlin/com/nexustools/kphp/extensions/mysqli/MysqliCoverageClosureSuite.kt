package com.nexustools.kphp.extensions.mysqli

import com.nexustools.knode.buffer.KNodeBuffer
import com.nexustools.knode.jest.dsl.JestSuite
import com.nexustools.knode.jest.dsl.JestSuiteNode
import com.nexustools.knode.jest.dsl.expect
import com.nexustools.knode.jest.dsl.jestSuite
import com.nexustools.knode.loop.KNodeEventLoop
import com.nexustools.knode.modules.net.KNodeNet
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
import com.nexustools.kphp.runtime.PhpException
import com.nexustools.kphp.runtime.PhpLiteralCell
import com.nexustools.kphp.runtime.PhpValue
import com.nexustools.kphp.runtime.PhpVariableCell

@JestSuite
val mysqliCoverageClosureSuite: JestSuiteNode = jestSuite("MysqliCoverageClosureSuite") {
    describe("mysqli OOP/procedural methods, multi_query, fetch modes, stmt bind_result, and strict error reporting") {
        it("exercises multi_query/more_results/next_result/store_result, fetch_row/array/all/object/field, stmt bind_result/reset, and errors") {
            val server = KNodeNet.createServer { socket ->
                val assembler = MysqlWireCodec.FrameAssembler()
                var phase = 0
                socket.write(KNodeBuffer.wrap(MysqlWireCodec.framePayload(buildCovMysqliHandshake(), 0).first))

                socket.onData { chunk ->
                    assembler.feed(chunk.toByteArray())
                    while (true) {
                        val pkt = assembler.nextPacket() ?: break
                        val nextSeq = (pkt.sequenceId + 1) and 0xFF
                        if (phase == 0) {
                            phase = 1
                            socket.write(KNodeBuffer.wrap(MysqlWireCodec.framePayload(buildCovMysqliOk(0L, 0L), nextSeq).first))
                        } else {
                            when (pkt.headerByte(0)) {
                                0x01 -> socket.end()
                                0x02 -> { // COM_INIT_DB
                                    val db = pkt.payload.decodeToString(1, pkt.payload.size)
                                    if (db == "missing_db") {
                                        socket.write(KNodeBuffer.wrap(MysqlWireCodec.framePayload(buildCovMysqliErr(1049, "42000", "Unknown database"), nextSeq).first))
                                    } else {
                                        socket.write(KNodeBuffer.wrap(MysqlWireCodec.framePayload(buildCovMysqliOk(0L, 0L), nextSeq).first))
                                    }
                                }
                                0x0E -> socket.write(KNodeBuffer.wrap(MysqlWireCodec.framePayload(buildCovMysqliOk(0L, 0L), nextSeq).first))
                                0x03 -> { // COM_QUERY
                                    val sql = pkt.payload.decodeToString(1, pkt.payload.size)
                                    when {
                                        sql.contains("ERR_SQL") -> {
                                            socket.write(KNodeBuffer.wrap(MysqlWireCodec.framePayload(buildCovMysqliErr(1064, "42000", "Syntax error"), nextSeq).first))
                                        }
                                        sql.contains("MULTI") -> {
                                            sendMultiResultSets(socket, nextSeq)
                                        }
                                        sql.trim().uppercase().startsWith("SELECT") -> {
                                            sendCovMysqliSelect(socket, nextSeq, binaryMode = false, rowId = 10L)
                                        }
                                        else -> {
                                            socket.write(KNodeBuffer.wrap(MysqlWireCodec.framePayload(buildCovMysqliOk(0L, 0L), nextSeq).first))
                                        }
                                    }
                                }
                                0x16 -> { // COM_STMT_PREPARE
                                    val sql = pkt.payload.decodeToString(1, pkt.payload.size)
                                    if (sql.contains("BAD_PREP")) {
                                        socket.write(KNodeBuffer.wrap(MysqlWireCodec.framePayload(buildCovMysqliErr(1064, "42000", "Bad prepare"), nextSeq).first))
                                    } else {
                                        sendCovStmtPrepareOk(socket, nextSeq, 1, 2, 2)
                                    }
                                }
                                0x17 -> sendCovMysqliSelect(socket, nextSeq, binaryMode = true, rowId = 99L)
                                0x19 -> Unit // COM_STMT_CLOSE sends no wire response in MySQL protocol
                                0x1A -> socket.write(KNodeBuffer.wrap(MysqlWireCodec.framePayload(buildCovMysqliOk(0L, 0L), nextSeq).first))
                                else -> socket.write(KNodeBuffer.wrap(MysqlWireCodec.framePayload(buildCovMysqliOk(0L, 0L), nextSeq).first))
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
                val engine = PhpEngine(extensions = listOf(MysqliExtension()))
                engine.registerClass(PhpClassMeta("UserDto"))
                val ctx = engine.createContext()

                // Procedural init + options + real_connect
                val conn = ctx.callFunction("mysqli_init")
                expect(ctx.callFunction("mysqli_options", listOf(PhpLiteralCell(conn), PhpLiteralCell(PhpValue.PhpInt(MysqliExtension.MYSQLI_OPT_CONNECT_TIMEOUT.toLong())), PhpLiteralCell(PhpValue.PhpInt(3L))))).toBe(PhpValue.PhpBool.TRUE)
                expect(ctx.callFunction("mysqli_options", listOf(PhpLiteralCell(conn), PhpLiteralCell(PhpValue.PhpInt(MysqliExtension.MYSQLI_OPT_READ_TIMEOUT.toLong())), PhpLiteralCell(PhpValue.PhpInt(5L))))).toBe(PhpValue.PhpBool.TRUE)
                expect(ctx.callFunction("mysqli_real_connect", listOf(
                    PhpLiteralCell(conn),
                    PhpLiteralCell(PhpValue.PhpString.fromString("localhost:$port")),
                    PhpLiteralCell(PhpValue.PhpString.fromString("root")),
                    PhpLiteralCell(PhpValue.PhpString.fromString("")),
                    PhpLiteralCell(PhpValue.PhpString.fromString("app"))
                ))).toBe(PhpValue.PhpBool.TRUE)

                expect(ctx.callFunction("mysqli_connect_errno").toPhpInt()).toBe(0L)
                expect(ctx.callFunction("mysqli_connect_error")).toBe(PhpValue.PhpNull)
                expect(ctx.callFunction("mysqli_get_server_info", listOf(PhpLiteralCell(conn))).toPhpString().isNotEmpty()).toBe(true)
                expect(ctx.callFunction("mysqli_get_server_version", listOf(PhpLiteralCell(conn))).toPhpInt()).toBe(80400L)
                expect(ctx.callFunction("mysqli_get_client_info").toPhpString()).toContain("mysqlnd")
                expect(ctx.callFunction("mysqli_get_client_version").toPhpInt()).toBe(80500L)

                // select_db, set_charset, character_set_name, escape_string, real_query, rollback, autocommit
                expect(ctx.callFunction("mysqli_select_db", listOf(PhpLiteralCell(conn), PhpLiteralCell(PhpValue.PhpString.fromString("app"))))).toBe(PhpValue.PhpBool.TRUE)
                expect(ctx.callFunction("mysqli_select_db", listOf(PhpLiteralCell(conn), PhpLiteralCell(PhpValue.PhpString.fromString("missing_db"))))).toBe(PhpValue.PhpBool.FALSE)
                expect(ctx.callFunction("mysqli_errno", listOf(PhpLiteralCell(conn))).toPhpInt()).toBe(1049L)
                expect(ctx.callFunction("mysqli_error", listOf(PhpLiteralCell(conn))).toPhpString()).toContain("Unknown database")
                expect(ctx.callFunction("mysqli_sqlstate", listOf(PhpLiteralCell(conn))).toPhpString()).toBe("42000")

                expect(ctx.callFunction("mysqli_set_charset", listOf(PhpLiteralCell(conn), PhpLiteralCell(PhpValue.PhpString.fromString("utf8mb4"))))).toBe(PhpValue.PhpBool.TRUE)
                expect(ctx.callFunction("mysqli_character_set_name", listOf(PhpLiteralCell(conn))).toPhpString()).toBe("utf8mb4")
                expect(ctx.callFunction("mysqli_escape_string", listOf(PhpLiteralCell(conn), PhpLiteralCell(PhpValue.PhpString.fromString("a\u0000\n\r\"'\\")))).toPhpString()).toContain("\\0\\n\\r")
                expect(ctx.callFunction("mysqli_real_query", listOf(PhpLiteralCell(conn), PhpLiteralCell(PhpValue.PhpString.fromString("DO 1"))))).toBe(PhpValue.PhpBool.TRUE)
                expect(ctx.callFunction("mysqli_rollback", listOf(PhpLiteralCell(conn)))).toBe(PhpValue.PhpBool.TRUE)
                expect(ctx.callFunction("mysqli_autocommit", listOf(PhpLiteralCell(conn), PhpLiteralCell(PhpValue.PhpBool.FALSE)))).toBe(PhpValue.PhpBool.TRUE)

                // multi_query + store_result + more_results + next_result + use_result
                expect(ctx.callFunction("mysqli_multi_query", listOf(PhpLiteralCell(conn), PhpLiteralCell(PhpValue.PhpString.fromString("SELECT MULTI"))))).toBe(PhpValue.PhpBool.TRUE)
                val firstRs = ctx.callFunction("mysqli_store_result", listOf(PhpLiteralCell(conn)))
                expect(ctx.callFunction("mysqli_fetch_row", listOf(PhpLiteralCell(firstRs))) is PhpValue.PhpArray).toBe(true)
                expect(ctx.callFunction("mysqli_more_results", listOf(PhpLiteralCell(conn)))).toBe(PhpValue.PhpBool.TRUE)
                expect(ctx.callFunction("mysqli_next_result", listOf(PhpLiteralCell(conn)))).toBe(PhpValue.PhpBool.TRUE)
                expect(ctx.callFunction("mysqli_field_count", listOf(PhpLiteralCell(conn))).toPhpInt()).toBe(2L)
                val secondRs = ctx.callFunction("mysqli_use_result", listOf(PhpLiteralCell(conn)))
                val allBoth = ctx.callFunction("mysqli_fetch_all", listOf(PhpLiteralCell(secondRs), PhpLiteralCell(PhpValue.PhpInt(MysqliExtension.MYSQLI_BOTH.toLong())))) as PhpValue.PhpArray
                expect(allBoth.size).toBe(1)
                expect(ctx.callFunction("mysqli_more_results", listOf(PhpLiteralCell(conn)))).toBe(PhpValue.PhpBool.FALSE)
                expect(ctx.callFunction("mysqli_next_result", listOf(PhpLiteralCell(conn)))).toBe(PhpValue.PhpBool.FALSE)

                // Result seek, fetch_array, fetch_all ASSOC/NUM, fetch_object, fetch_field, fetch_fields, num_fields, free_result
                val selRs = ctx.callFunction("mysqli_query", listOf(PhpLiteralCell(conn), PhpLiteralCell(PhpValue.PhpString.fromString("SELECT id, name FROM users"))))
                expect(ctx.callFunction("mysqli_num_fields", listOf(PhpLiteralCell(selRs))).toPhpInt()).toBe(2L)
                val rowArr = ctx.callFunction("mysqli_fetch_array", listOf(PhpLiteralCell(selRs), PhpLiteralCell(PhpValue.PhpInt(MysqliExtension.MYSQLI_NUM.toLong())))) as PhpValue.PhpArray
                expect(rowArr[0L]?.toPhpInt()).toBe(10L)
                expect(ctx.callFunction("mysqli_data_seek", listOf(PhpLiteralCell(selRs), PhpLiteralCell(PhpValue.PhpInt(0L))))).toBe(PhpValue.PhpBool.TRUE)
                val dto = ctx.callFunction("mysqli_fetch_object", listOf(PhpLiteralCell(selRs), PhpLiteralCell(PhpValue.PhpString.fromString("UserDto")))) as PhpValue.PhpObject
                expect(ctx.getProperty(dto, "name").toPhpString()).toBe("Ada")
                expect(ctx.callFunction("mysqli_data_seek", listOf(PhpLiteralCell(selRs), PhpLiteralCell(PhpValue.PhpInt(0L))))).toBe(PhpValue.PhpBool.TRUE)
                expect((ctx.callFunction("mysqli_fetch_all", listOf(PhpLiteralCell(selRs), PhpLiteralCell(PhpValue.PhpInt(MysqliExtension.MYSQLI_ASSOC.toLong())))) as PhpValue.PhpArray).size).toBe(1)
                val f1 = ctx.callFunction("mysqli_fetch_field", listOf(PhpLiteralCell(selRs))) as PhpValue.PhpObject
                expect(ctx.getProperty(f1, "name").toPhpString()).toBe("id")
                expect((ctx.callFunction("mysqli_fetch_fields", listOf(PhpLiteralCell(selRs))) as PhpValue.PhpArray).size).toBe(2)
                ctx.callFunction("mysqli_free_result", listOf(PhpLiteralCell(selRs)))
                expect(ctx.callFunction("mysqli_fetch_row", listOf(PhpLiteralCell(selRs)))).toBe(PhpValue.PhpNull)

                // mysqli_stmt_init + mysqli_stmt_prepare + store_result + bind_result + fetch + reset + metrics
                val stmt = ctx.callFunction("mysqli_stmt_init", listOf(PhpLiteralCell(conn)))
                expect(ctx.callMethod(stmt, "prepare", listOf(PhpLiteralCell(PhpValue.PhpString.fromString("SELECT id, name FROM users WHERE id = ? AND score = ?"))))).toBe(PhpValue.PhpBool.TRUE)
                val pInt = PhpVariableCell(PhpValue.PhpInt(99L))
                val pDbl = PhpVariableCell(PhpValue.PhpFloat(1.5))
                ctx.callFunction("mysqli_stmt_bind_param", listOf(PhpLiteralCell(stmt), PhpLiteralCell(PhpValue.PhpString.fromString("id")), pInt, pDbl))
                expect(ctx.callFunction("mysqli_stmt_execute", listOf(PhpLiteralCell(stmt)))).toBe(PhpValue.PhpBool.TRUE)
                expect(ctx.callFunction("mysqli_stmt_store_result", listOf(PhpLiteralCell(stmt)))).toBe(PhpValue.PhpBool.TRUE)
                val outId = PhpVariableCell(PhpValue.PhpNull)
                val outName = PhpVariableCell(PhpValue.PhpNull)
                ctx.callFunction("mysqli_stmt_bind_result", listOf(PhpLiteralCell(stmt), outId, outName))
                expect(ctx.callFunction("mysqli_stmt_fetch", listOf(PhpLiteralCell(stmt)))).toBe(PhpValue.PhpBool.TRUE)
                expect(outId.get().toPhpInt()).toBe(99L)
                expect(outName.get().toPhpString()).toBe("Ada")
                expect(ctx.callFunction("mysqli_stmt_num_rows", listOf(PhpLiteralCell(stmt))).toPhpInt()).toBe(1L)
                expect(ctx.callFunction("mysqli_stmt_affected_rows", listOf(PhpLiteralCell(stmt))).toPhpInt()).toBe(0L)
                expect(ctx.callFunction("mysqli_stmt_insert_id", listOf(PhpLiteralCell(stmt))).toPhpInt()).toBe(0L)
                expect(ctx.callFunction("mysqli_stmt_errno", listOf(PhpLiteralCell(stmt))).toPhpInt()).toBe(0L)
                expect(ctx.callFunction("mysqli_stmt_error", listOf(PhpLiteralCell(stmt))).toPhpString()).toBe("")
                expect(ctx.callFunction("mysqli_stmt_reset", listOf(PhpLiteralCell(stmt)))).toBe(PhpValue.PhpBool.TRUE)
                ctx.callFunction("mysqli_stmt_close", listOf(PhpLiteralCell(stmt)))

                // Strict mode throws PhpException on query/prepare errors
                ctx.callFunction("mysqli_report", listOf(PhpLiteralCell(PhpValue.PhpInt(MysqliExtension.MYSQLI_REPORT_STRICT.toLong()))))
                var threwQuery = false
                try {
                    ctx.callFunction("mysqli_query", listOf(PhpLiteralCell(conn), PhpLiteralCell(PhpValue.PhpString.fromString("ERR_SQL"))))
                } catch (_: PhpException) {
                    threwQuery = true
                }
                expect(threwQuery).toBe(true)

                var threwPrep = false
                try {
                    ctx.callFunction("mysqli_prepare", listOf(PhpLiteralCell(conn), PhpLiteralCell(PhpValue.PhpString.fromString("BAD_PREP"))))
                } catch (_: PhpException) {
                    threwPrep = true
                }
                expect(threwPrep).toBe(true)

                ctx.callFunction("mysqli_close", listOf(PhpLiteralCell(conn)))
                ctx.close()
                engine.close()
            } finally {
                KphpAsyncBridge.awaitPromise(server.close(), 5_000L)
            }
        }

        it("registers cleanly in KphpInMemoryExtensionRegistrar") {
            val reg = KphpInMemoryExtensionRegistrar()
            MysqliExtension().register(reg)
            expect(reg.invokeFunction("mysqli_get_client_version").asLong()).toBe(80500L)
            expect(reg.invokeFunction("mysqli_get_client_info").asString()).toContain("mysqlnd")
            expect(reg.invokeFunction("mysqli_connect_error")).toBe(KphpAbiValue.Null)
            expect(reg.invokeFunction("mysqli_report", listOf(KphpAbiValue.IntVal(0L)))).toEqual(KphpAbiValue.Bool(true))
            expect(reg.invokeFunction("mysqli_options", listOf(KphpAbiValue.Null, KphpAbiValue.Bool(false), KphpAbiValue.FloatVal(1.0)))).toEqual(KphpAbiValue.Bool(false))
            expect(reg.invokeFunction("mysqli_escape_string", listOf(KphpAbiValue.Null, KphpAbiValue.Bytes(byteArrayOf(0x41, 0x1A)))).asString()).toBe("A\\Z")
            reg.shutdown()
        }

        it("covers OOP mysqli/result/stmt methods, tx/charset/ping/execute error paths, and connect failure") {
            var failPing = false
            var failTx = false
            var failExec = false
            var failReset = false
            var rejectHandshake = false

            val server = KNodeNet.createServer { socket ->
                if (rejectHandshake) {
                    socket.write(KNodeBuffer.wrap(MysqlWireCodec.framePayload(buildCovMysqliErr(1045, "28000", "Access denied"), 0).first))
                    socket.end()
                    return@createServer
                }
                val assembler = MysqlWireCodec.FrameAssembler()
                var phase = 0
                socket.write(KNodeBuffer.wrap(MysqlWireCodec.framePayload(buildCovMysqliHandshake(), 0).first))

                socket.onData { chunk ->
                    assembler.feed(chunk.toByteArray())
                    while (true) {
                        val pkt = assembler.nextPacket() ?: break
                        val nextSeq = (pkt.sequenceId + 1) and 0xFF
                        if (phase == 0) {
                            phase = 1
                            socket.write(KNodeBuffer.wrap(MysqlWireCodec.framePayload(buildCovMysqliOk(0L, 0L), nextSeq).first))
                        } else {
                            when (pkt.headerByte(0)) {
                                0x01 -> socket.end()
                                0x0E -> { // COM_PING
                                    val payload = if (failPing) buildCovMysqliErr(2006, "HY000", "Ping failed") else buildCovMysqliOk(0L, 0L)
                                    socket.write(KNodeBuffer.wrap(MysqlWireCodec.framePayload(payload, nextSeq).first))
                                }
                                0x03 -> { // COM_QUERY
                                    val sql = pkt.payload.decodeToString(1, pkt.payload.size)
                                    when {
                                        sql.contains("ERR_SQL") || sql.contains("badcs") || (failTx && sql.contains("START TRANSACTION")) -> {
                                            socket.write(KNodeBuffer.wrap(MysqlWireCodec.framePayload(buildCovMysqliErr(1064, "42000", "Query error"), nextSeq).first))
                                        }
                                        sql.contains("MULTI") -> sendMultiResultSets(socket, nextSeq)
                                        sql.trim().uppercase().startsWith("SELECT") -> sendCovMysqliSelect(socket, nextSeq, binaryMode = false, rowId = 10L)
                                        else -> socket.write(KNodeBuffer.wrap(MysqlWireCodec.framePayload(buildCovMysqliOk(0L, 0L), nextSeq).first))
                                    }
                                }
                                0x16 -> sendCovStmtPrepareOk(socket, nextSeq, 1, 2, 2)
                                0x17 -> {
                                    if (failExec) {
                                        socket.write(KNodeBuffer.wrap(MysqlWireCodec.framePayload(buildCovMysqliErr(1210, "HY000", "Exec error"), nextSeq).first))
                                    } else {
                                        sendCovMysqliSelect(socket, nextSeq, binaryMode = true, rowId = 77L)
                                    }
                                }
                                0x19 -> Unit
                                0x1A -> {
                                    val payload = if (failReset) buildCovMysqliErr(1210, "HY000", "Reset error") else buildCovMysqliOk(0L, 0L)
                                    socket.write(KNodeBuffer.wrap(MysqlWireCodec.framePayload(payload, nextSeq).first))
                                }
                                else -> socket.write(KNodeBuffer.wrap(MysqlWireCodec.framePayload(buildCovMysqliOk(0L, 0L), nextSeq).first))
                            }
                        }
                    }
                }
            }

            val loop = KNodeEventLoop.current()
            val listenPromise = KNodePromise<Unit>(loop) { resolve, _ ->
                loop.withCurrent {
                    server.listen(0, "127.0.0.1") { resolve(Unit) }
                }
            }
            KphpAsyncBridge.awaitPromise(listenPromise, 5_000L)
            val port = server.address()!!.port

            try {
                val engine = PhpEngine(extensions = listOf(MysqliExtension()))
                val ctx = engine.createContext()

                // Failed handshake connect sets connect_error / connect_errno / error / errno
                rejectHandshake = true
                val failedConn = ctx.createObject("mysqli", listOf(
                    PhpLiteralCell(PhpValue.PhpString.fromString("localhost:$port")),
                    PhpLiteralCell(PhpValue.PhpString.fromString("root")),
                    PhpLiteralCell(PhpValue.PhpString.fromString("")),
                    PhpLiteralCell(PhpValue.PhpString.fromString("app"))
                ))
                expect(ctx.getProperty(failedConn, "connect_errno").toPhpInt() != 0L).toBe(true)
                expect(ctx.getProperty(failedConn, "connect_error").toPhpString().isNotEmpty()).toBe(true)
                rejectHandshake = false

                // Uninitialized mysqli nativeData path via ensureConnState
                val uninitMysqli = PhpValue.PhpObject(engine.classes["mysqli"]!!, ctx)
                expect(ctx.callFunction("mysqli_ping", listOf(PhpLiteralCell(uninitMysqli)))).toBe(PhpValue.PhpBool.FALSE)

                // OOP constructor with args + OOP real_connect on empty mysqli
                val connCtor = ctx.createObject("mysqli", listOf(
                    PhpLiteralCell(PhpValue.PhpString.fromString("127.0.0.1")),
                    PhpLiteralCell(PhpValue.PhpString.fromString("root")),
                    PhpLiteralCell(PhpValue.PhpString.fromString("")),
                    PhpLiteralCell(PhpValue.PhpString.fromString("app")),
                    PhpLiteralCell(PhpValue.PhpInt(port.toLong()))
                ))
                expect(ctx.callMethod(connCtor, "ping")).toBe(PhpValue.PhpBool.TRUE)
                failPing = true
                expect(ctx.callMethod(connCtor, "ping")).toBe(PhpValue.PhpBool.FALSE)
                failPing = false

                // OOP escape_string, real_escape_string, transactions, set_charset error, query/multi_query errors
                expect(ctx.callMethod(connCtor, "real_escape_string", listOf(PhpLiteralCell(PhpValue.PhpString.fromString("a\u001Ab")))).toPhpString()).toBe("a\\Zb")
                expect(ctx.callMethod(connCtor, "escape_string", listOf(PhpLiteralCell(PhpValue.PhpString.fromString("a'b")))).toPhpString()).toBe("a\\'b")
                expect(ctx.callMethod(connCtor, "begin_transaction")).toBe(PhpValue.PhpBool.TRUE)
                expect(ctx.callMethod(connCtor, "commit")).toBe(PhpValue.PhpBool.TRUE)
                expect(ctx.callMethod(connCtor, "rollback")).toBe(PhpValue.PhpBool.TRUE)
                expect(ctx.callMethod(connCtor, "autocommit", listOf(PhpLiteralCell(PhpValue.PhpBool.TRUE)))).toBe(PhpValue.PhpBool.TRUE)

                failTx = true
                expect(ctx.callMethod(connCtor, "begin_transaction")).toBe(PhpValue.PhpBool.FALSE)
                failTx = false

                expect(ctx.callMethod(connCtor, "set_charset", listOf(PhpLiteralCell(PhpValue.PhpString.fromString("badcs"))))).toBe(PhpValue.PhpBool.FALSE)
                expect(ctx.callMethod(connCtor, "query", listOf(PhpLiteralCell(PhpValue.PhpString.fromString("ERR_SQL"))))).toBe(PhpValue.PhpBool.FALSE)
                expect(ctx.callMethod(connCtor, "multi_query", listOf(PhpLiteralCell(PhpValue.PhpString.fromString("ERR_SQL"))))).toBe(PhpValue.PhpBool.FALSE)

                // OOP multi_query / store_result / more_results / next_result / use_result
                expect(ctx.callMethod(connCtor, "multi_query", listOf(PhpLiteralCell(PhpValue.PhpString.fromString("SELECT MULTI"))))).toBe(PhpValue.PhpBool.TRUE)
                expect(ctx.callMethod(connCtor, "store_result") is PhpValue.PhpObject).toBe(true)
                expect(ctx.callMethod(connCtor, "more_results")).toBe(PhpValue.PhpBool.TRUE)
                expect(ctx.callMethod(connCtor, "next_result")).toBe(PhpValue.PhpBool.TRUE)
                expect(ctx.callMethod(connCtor, "use_result") is PhpValue.PhpObject).toBe(true)

                // OOP mysqli_result methods
                val rs = ctx.callMethod(connCtor, "query", listOf(PhpLiteralCell(PhpValue.PhpString.fromString("SELECT id, name FROM users"))))
                expect((ctx.callMethod(rs, "fetch_assoc") as PhpValue.PhpArray)["name"]?.toPhpString()).toBe("Ada")
                expect(ctx.callMethod(rs, "data_seek", listOf(PhpLiteralCell(PhpValue.PhpInt(0L))))).toBe(PhpValue.PhpBool.TRUE)
                expect((ctx.callMethod(rs, "fetch_row") as PhpValue.PhpArray)[0L]?.toPhpInt()).toBe(10L)
                ctx.callMethod(rs, "data_seek", listOf(PhpLiteralCell(PhpValue.PhpInt(0L))))
                expect((ctx.callMethod(rs, "fetch_array", listOf(PhpLiteralCell(PhpValue.PhpInt(MysqliExtension.MYSQLI_ASSOC.toLong())))) as PhpValue.PhpArray)["id"]?.toPhpInt()).toBe(10L)
                ctx.callMethod(rs, "data_seek", listOf(PhpLiteralCell(PhpValue.PhpInt(0L))))
                val bothRow = ctx.callMethod(rs, "fetch_array") as PhpValue.PhpArray
                expect(bothRow[0L]?.toPhpInt()).toBe(10L)
                expect(bothRow["name"]?.toPhpString()).toBe("Ada")
                ctx.callMethod(rs, "data_seek", listOf(PhpLiteralCell(PhpValue.PhpInt(0L))))
                expect(ctx.getProperty(ctx.callMethod(rs, "fetch_object") as PhpValue.PhpObject, "name").toPhpString()).toBe("Ada")
                ctx.callMethod(rs, "data_seek", listOf(PhpLiteralCell(PhpValue.PhpInt(0L))))
                expect((ctx.callMethod(rs, "fetch_all") as PhpValue.PhpArray).size).toBe(1)
                expect(ctx.getProperty(ctx.callMethod(rs, "fetch_field") as PhpValue.PhpObject, "name").toPhpString()).toBe("id")
                expect((ctx.callMethod(rs, "fetch_fields") as PhpValue.PhpArray).size).toBe(2)
                ctx.callMethod(rs, "free")
                ctx.callMethod(rs, "free_result")
                ctx.callMethod(rs, "close")

                // Empty mysqli + OOP real_connect + mysqli_stmt_prepare + execute(inlineParams) + execute/reset error
                val connEmpty = ctx.createObject("mysqli")
                expect(ctx.callMethod(connEmpty, "real_connect", listOf(
                    PhpLiteralCell(PhpValue.PhpString.fromString("127.0.0.1")),
                    PhpLiteralCell(PhpValue.PhpString.fromString("root")),
                    PhpLiteralCell(PhpValue.PhpString.fromString("")),
                    PhpLiteralCell(PhpValue.PhpString.fromString("app")),
                    PhpLiteralCell(PhpValue.PhpInt(port.toLong()))
                ))).toBe(PhpValue.PhpBool.TRUE)

                val st = ctx.callFunction("mysqli_stmt_init", listOf(PhpLiteralCell(connEmpty)))
                expect(ctx.callFunction("mysqli_stmt_prepare", listOf(PhpLiteralCell(st), PhpLiteralCell(PhpValue.PhpString.fromString("SELECT id, name FROM users WHERE a=? AND b=?"))))).toBe(PhpValue.PhpBool.TRUE)
                ctx.callMethod(st, "bind_param", listOf(
                    PhpLiteralCell(PhpValue.PhpString.fromString("bs")),
                    PhpLiteralCell(PhpValue.PhpString.fromString("blob")),
                    PhpLiteralCell(PhpValue.PhpString.fromString("txt"))
                ))
                expect(ctx.callMethod(st, "execute")).toBe(PhpValue.PhpBool.TRUE)
                expect(ctx.callMethod(st, "execute", listOf(PhpLiteralCell(PhpValue.PhpArray.listOf(
                    PhpValue.PhpBool.TRUE,
                    PhpValue.PhpInt(5L),
                    PhpValue.PhpFloat(3.5),
                    PhpValue.PhpString.fromString("str"),
                    PhpValue.PhpArray.listOf()
                ))))).toBe(PhpValue.PhpBool.TRUE)

                failExec = true
                expect(ctx.callMethod(st, "execute")).toBe(PhpValue.PhpBool.FALSE)
                failExec = false

                failReset = true
                expect(ctx.callMethod(st, "reset")).toBe(PhpValue.PhpBool.FALSE)
                failReset = false

                ctx.callMethod(st, "close")
                ctx.callMethod(connEmpty, "close")
                ctx.callMethod(connCtor, "close")
                ctx.close()
                engine.close()
            } finally {
                KphpAsyncBridge.awaitPromise(server.close(), 5_000L)
            }
        }
    }
}

private fun buildCovMysqliHandshake(): ByteArray {
    val pkt = mutableListOf<Byte>()
    pkt.add(10)
    MysqlWireCodec.writeNullTerminatedString(pkt, "8.4.0-kphp-mock")
    MysqlWireCodec.appendInt32LE(pkt, 1)
    for (i in 1..8) pkt.add(i.toByte())
    pkt.add(0)
    val caps = MysqlCapabilities.CLIENT_PROTOCOL_41 or
        MysqlCapabilities.CLIENT_SECURE_CONNECTION or
        MysqlCapabilities.CLIENT_PLUGIN_AUTH or
        MysqlCapabilities.CLIENT_TRANSACTIONS or
        MysqlCapabilities.CLIENT_MULTI_RESULTS or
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

private fun buildCovMysqliOk(affected: Long, insertId: Long, headerByte: Int = 0x00, statusFlags: Int = MysqlCapabilities.SERVER_STATUS_AUTOCOMMIT): ByteArray {
    val out = mutableListOf<Byte>()
    out.add(headerByte.toByte())
    MysqlWireCodec.writeLenEncInt(out, affected)
    MysqlWireCodec.writeLenEncInt(out, insertId)
    MysqlWireCodec.appendInt16LE(out, statusFlags)
    MysqlWireCodec.appendInt16LE(out, 0)
    return out.toByteArray()
}

private fun buildCovMysqliErr(code: Int, sqlState: String, msg: String): ByteArray {
    val out = mutableListOf<Byte>()
    out.add(0xFF.toByte())
    MysqlWireCodec.appendInt16LE(out, code)
    out.add('#'.code.toByte())
    for (b in sqlState.take(5).padEnd(5, '0').encodeToByteArray()) out.add(b)
    for (b in msg.encodeToByteArray()) out.add(b)
    return out.toByteArray()
}

private fun buildCovMysqliCol(name: String, type: MysqlColumnType): ByteArray {
    val out = mutableListOf<Byte>()
    MysqlWireCodec.writeLenEncString(out, "def")
    MysqlWireCodec.writeLenEncString(out, "app")
    MysqlWireCodec.writeLenEncString(out, "users")
    MysqlWireCodec.writeLenEncString(out, "users")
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

private fun sendCovMysqliSelect(socket: com.nexustools.knode.api.KNodeNetSocket, startSeq: Int, binaryMode: Boolean, rowId: Long) {
    var seq = startSeq
    val packets = mutableListOf<Byte>()
    fun addPkt(payload: ByteArray) {
        val (framed, next) = MysqlWireCodec.framePayload(payload, seq)
        for (b in framed) packets.add(b)
        seq = next
    }
    addPkt(byteArrayOf(2))
    addPkt(buildCovMysqliCol("id", MysqlColumnType.LONG))
    addPkt(buildCovMysqliCol("name", MysqlColumnType.VAR_STRING))
    val row = mutableListOf<Byte>()
    if (binaryMode) {
        row.add(0x00); row.add(0x00)
        MysqlWireCodec.appendInt32LE(row, rowId.toInt())
        MysqlWireCodec.writeLenEncString(row, "Ada")
    } else {
        MysqlWireCodec.writeLenEncString(row, rowId.toString())
        MysqlWireCodec.writeLenEncString(row, "Ada")
    }
    addPkt(row.toByteArray())
    addPkt(buildCovMysqliOk(0L, 0L, headerByte = 0xFE))
    socket.write(KNodeBuffer.wrap(packets.toByteArray()))
}

private fun sendMultiResultSets(socket: com.nexustools.knode.api.KNodeNetSocket, startSeq: Int) {
    var seq = startSeq
    val packets = mutableListOf<Byte>()
    fun addPkt(payload: ByteArray) {
        val (framed, next) = MysqlWireCodec.framePayload(payload, seq)
        for (b in framed) packets.add(b)
        seq = next
    }
    // Result set 1 with SERVER_MORE_RESULTS_EXISTS
    addPkt(byteArrayOf(2))
    addPkt(buildCovMysqliCol("id", MysqlColumnType.LONG))
    addPkt(buildCovMysqliCol("name", MysqlColumnType.VAR_STRING))
    val row1 = mutableListOf<Byte>()
    MysqlWireCodec.writeLenEncString(row1, "1")
    MysqlWireCodec.writeLenEncString(row1, "First")
    addPkt(row1.toByteArray())
    addPkt(buildCovMysqliOk(0L, 0L, headerByte = 0xFE, statusFlags = MysqlCapabilities.SERVER_STATUS_AUTOCOMMIT or MysqlCapabilities.SERVER_MORE_RESULTS_EXISTS))

    // Result set 2 (final)
    addPkt(byteArrayOf(2))
    addPkt(buildCovMysqliCol("id", MysqlColumnType.LONG))
    addPkt(buildCovMysqliCol("name", MysqlColumnType.VAR_STRING))
    val row2 = mutableListOf<Byte>()
    MysqlWireCodec.writeLenEncString(row2, "2")
    MysqlWireCodec.writeLenEncString(row2, "Second")
    addPkt(row2.toByteArray())
    addPkt(buildCovMysqliOk(0L, 0L, headerByte = 0xFE))
    socket.write(KNodeBuffer.wrap(packets.toByteArray()))
}

private fun sendCovStmtPrepareOk(socket: com.nexustools.knode.api.KNodeNetSocket, startSeq: Int, stmtId: Int, paramCount: Int, colCount: Int) {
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
    for (i in 0 until paramCount) addPkt(buildCovMysqliCol("p$i", MysqlColumnType.LONG))
    for (i in 0 until colCount) addPkt(buildCovMysqliCol(if (i == 0) "id" else "name", if (i == 0) MysqlColumnType.LONG else MysqlColumnType.VAR_STRING))
    socket.write(KNodeBuffer.wrap(packets.toByteArray()))
}

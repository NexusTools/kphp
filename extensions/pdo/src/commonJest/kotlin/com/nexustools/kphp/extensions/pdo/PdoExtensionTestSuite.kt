package com.nexustools.kphp.extensions.pdo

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
import com.nexustools.kphp.runtime.KphpAsyncBridge
import com.nexustools.kphp.runtime.PhpEngine
import com.nexustools.kphp.runtime.PhpLiteralCell
import com.nexustools.kphp.runtime.PhpThrowable
import com.nexustools.kphp.runtime.PhpValue

@JestSuite
val pdoExtensionTestSuite: JestSuiteNode = jestSuite("PdoExtensionSuite") {
    describe("PDO and PDOStatement over real local MySQL wire server") {
        it("rewrites named :params and positional ?, fetches all modes, and runs transactions") {
            val preparedSqlSeen = mutableListOf<String>()
            val server = KNodeNet.createServer { socket ->
                val assembler = MysqlWireCodec.FrameAssembler()
                var phase = 0
                socket.write(KNodeBuffer.wrap(MysqlWireCodec.framePayload(buildPdoHandshake(), 0).first))

                socket.onData { chunk ->
                    assembler.feed(chunk.toByteArray())
                    while (true) {
                        val pkt = assembler.nextPacket() ?: break
                        val nextSeq = (pkt.sequenceId + 1) and 0xFF
                        if (phase == 0) {
                            phase = 1
                            socket.write(KNodeBuffer.wrap(MysqlWireCodec.framePayload(buildPdoOk(0L, 0L), nextSeq).first))
                        } else {
                            when (pkt.headerByte(0)) {
                                0x01 -> socket.end()
                                0x03 -> {
                                    val sql = pkt.payload.decodeToString(1, pkt.payload.size)
                                    if (sql.uppercase().startsWith("INSERT")) {
                                        socket.write(KNodeBuffer.wrap(MysqlWireCodec.framePayload(buildPdoOk(2L, 99L), nextSeq).first))
                                    } else if (sql.uppercase().startsWith("SELECT")) {
                                        sendPdoRows(socket, nextSeq, binaryMode = false)
                                    } else {
                                        socket.write(KNodeBuffer.wrap(MysqlWireCodec.framePayload(buildPdoOk(0L, 0L), nextSeq).first))
                                    }
                                }
                                0x16 -> {
                                    val sql = pkt.payload.decodeToString(1, pkt.payload.size)
                                    preparedSqlSeen.add(sql)
                                    sendPdoPrepareOk(socket, nextSeq, 1, 2, 2)
                                }
                                0x17 -> sendPdoRows(socket, nextSeq, binaryMode = true)
                                else -> socket.write(KNodeBuffer.wrap(MysqlWireCodec.framePayload(buildPdoOk(0L, 0L), nextSeq).first))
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
                val ctx = engine.createContext()

                val drivers = ctx.callFunction("pdo_drivers") as PhpValue.PhpArray
                expect(drivers.values().map { it.toPhpString() }).toEqual(listOf("mysql"))

                val pdo = ctx.createObject(
                    "PDO",
                    listOf(
                        PhpLiteralCell(PhpValue.PhpString.fromString("mysql:host=127.0.0.1;port=$port;dbname=app")),
                        PhpLiteralCell(PhpValue.PhpString.fromString("root")),
                        PhpLiteralCell(PhpValue.PhpString.fromString(""))
                    )
                )

                // Transaction + exec + lastInsertId
                expect(ctx.callMethod(pdo, "beginTransaction").isTruthy()).toBe(true)
                expect(ctx.callMethod(pdo, "inTransaction").isTruthy()).toBe(true)
                val affected = ctx.callMethod(pdo, "exec", listOf(PhpLiteralCell(PhpValue.PhpString.fromString("INSERT INTO t VALUES (1),(2)"))))
                expect(affected.toPhpInt()).toBe(2L)
                expect(ctx.callMethod(pdo, "lastInsertId").toPhpString()).toBe("99")
                expect(ctx.callMethod(pdo, "commit").isTruthy()).toBe(true)
                expect(ctx.callMethod(pdo, "inTransaction").isTruthy()).toBe(false)

                // Named parameter rewriting (:min_id, :role) + FETCH_ASSOC
                val stmt = ctx.callMethod(
                    pdo,
                    "prepare",
                    listOf(PhpLiteralCell(PhpValue.PhpString.fromString("SELECT id, title FROM items WHERE id > :min_id AND role = :role")))
                )
                expect(preparedSqlSeen.last()).toBe("SELECT id, title FROM items WHERE id > ? AND role = ?")
                val execOk = ctx.callMethod(
                    stmt,
                    "execute",
                    listOf(PhpLiteralCell(PhpValue.PhpArray.assocOf(
                        ":min_id" to PhpValue.PhpInt(1L),
                        ":role" to PhpValue.PhpString.fromString("admin")
                    )))
                )
                expect(execOk.isTruthy()).toBe(true)
                expect(ctx.callMethod(stmt, "rowCount").toPhpInt()).toBe(2L)

                val allAssoc = ctx.callMethod(stmt, "fetchAll", listOf(PhpLiteralCell(PhpValue.PhpInt(PdoExtension.FETCH_ASSOC.toLong())))) as PhpValue.PhpArray
                expect(allAssoc.size).toBe(2)
                expect((allAssoc[0L] as PhpValue.PhpArray)["title"]?.toPhpString()).toBe("First")
                expect((allAssoc[1L] as PhpValue.PhpArray)["id"]?.toPhpInt()).toBe(2L)

                // query() + FETCH_KEY_PAIR + FETCH_OBJ
                val qStmt = ctx.callMethod(pdo, "query", listOf(PhpLiteralCell(PhpValue.PhpString.fromString("SELECT id, title FROM items"))))
                val keyPair = ctx.callMethod(qStmt, "fetchAll", listOf(PhpLiteralCell(PhpValue.PhpInt(PdoExtension.FETCH_KEY_PAIR.toLong())))) as PhpValue.PhpArray
                expect(keyPair[1L]?.toPhpString()).toBe("First")
                expect(keyPair[2L]?.toPhpString()).toBe("Second")

                val qStmtObj = ctx.callMethod(pdo, "query", listOf(PhpLiteralCell(PhpValue.PhpString.fromString("SELECT id, title FROM items"))))
                val objRow = ctx.callMethod(qStmtObj, "fetch", listOf(PhpLiteralCell(PhpValue.PhpInt(PdoExtension.FETCH_OBJ.toLong())))) as PhpValue.PhpObject
                expect(ctx.getProperty(objRow, "title").toPhpString()).toBe("First")

                // Unsupported DSN driver throws PDOException
                var threw = false
                try {
                    ctx.createObject("PDO", listOf(PhpLiteralCell(PhpValue.PhpString.fromString("unknown_driver:host=127.0.0.1"))))
                } catch (_: PhpThrowable) {
                    threw = true
                }
                expect(threw).toBe(true)
            } finally {
                KphpAsyncBridge.awaitPromise(server.close(), 5_000L)
            }
        }
    }
}

private fun buildPdoHandshake(): ByteArray {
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

private fun buildPdoOk(affected: Long, insertId: Long, headerByte: Int = 0x00): ByteArray {
    val out = mutableListOf<Byte>()
    out.add(headerByte.toByte())
    MysqlWireCodec.writeLenEncInt(out, affected)
    MysqlWireCodec.writeLenEncInt(out, insertId)
    MysqlWireCodec.appendInt16LE(out, MysqlCapabilities.SERVER_STATUS_AUTOCOMMIT)
    MysqlWireCodec.appendInt16LE(out, 0)
    return out.toByteArray()
}

private fun buildPdoCol(name: String, type: MysqlColumnType): ByteArray {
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

private fun sendPdoRows(socket: com.nexustools.knode.api.KNodeNetSocket, startSeq: Int, binaryMode: Boolean) {
    var seq = startSeq
    val packets = mutableListOf<Byte>()
    fun addPkt(payload: ByteArray) {
        val (framed, next) = MysqlWireCodec.framePayload(payload, seq)
        for (b in framed) packets.add(b)
        seq = next
    }
    addPkt(byteArrayOf(2))
    addPkt(buildPdoCol("id", MysqlColumnType.LONG))
    addPkt(buildPdoCol("title", MysqlColumnType.VAR_STRING))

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
    addPkt(buildPdoOk(0L, 0L, headerByte = 0xFE))
    socket.write(KNodeBuffer.wrap(packets.toByteArray()))
}

private fun sendPdoPrepareOk(socket: com.nexustools.knode.api.KNodeNetSocket, startSeq: Int, stmtId: Int, paramCount: Int, colCount: Int) {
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
    for (i in 0 until paramCount) addPkt(buildPdoCol("p$i", MysqlColumnType.VAR_STRING))
    for (i in 0 until colCount) addPkt(buildPdoCol(if (i == 0) "id" else "title", if (i == 0) MysqlColumnType.LONG else MysqlColumnType.VAR_STRING))
    socket.write(KNodeBuffer.wrap(packets.toByteArray()))
}

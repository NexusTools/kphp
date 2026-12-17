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
import com.nexustools.kphp.runtime.KphpAsyncBridge
import com.nexustools.kphp.runtime.PhpEngine
import com.nexustools.kphp.runtime.PhpLiteralCell
import com.nexustools.kphp.runtime.PhpValue
import com.nexustools.kphp.runtime.PhpVariableCell

@JestSuite
val mysqliExtensionTestSuite: JestSuiteNode = jestSuite("MysqliExtensionSuite") {
    describe("mysqli and mysqli_stmt over real local TCP MySQL wire server") {
        it("connects, executes queries, prepared statements, transactions, and escapes strings") {
            val queriesSeen = mutableListOf<String>()
            val server = KNodeNet.createServer { socket ->
                val assembler = MysqlWireCodec.FrameAssembler()
                var phase = 0
                // Send HandshakeV10
                val hs = buildTestHandshakeV10()
                socket.write(KNodeBuffer.wrap(MysqlWireCodec.framePayload(hs, 0).first))

                socket.onData { chunk ->
                    assembler.feed(chunk.toByteArray())
                    while (true) {
                        val pkt = assembler.nextPacket() ?: break
                        val nextSeq = (pkt.sequenceId + 1) and 0xFF
                        if (phase == 0) {
                            // Auth response -> send OK
                            phase = 1
                            socket.write(KNodeBuffer.wrap(MysqlWireCodec.framePayload(buildOkPacket(0L, 0L), nextSeq).first))
                        } else {
                            val cmd = pkt.headerByte(0)
                            when (cmd) {
                                0x01 -> socket.end() // COM_QUIT
                                0x0E -> socket.write(KNodeBuffer.wrap(MysqlWireCodec.framePayload(buildOkPacket(0L, 0L), nextSeq).first)) // COM_PING
                                0x03 -> { // COM_QUERY
                                    val sql = pkt.payload.decodeToString(1, pkt.payload.size)
                                    queriesSeen.add(sql)
                                    if (sql.trim().uppercase().startsWith("INSERT")) {
                                        socket.write(KNodeBuffer.wrap(MysqlWireCodec.framePayload(buildOkPacket(1L, 77L), nextSeq).first))
                                    } else if (sql.trim().uppercase().startsWith("SELECT")) {
                                        sendSelectResultSet(socket, nextSeq, binaryMode = false, filterId = null)
                                    } else {
                                        socket.write(KNodeBuffer.wrap(MysqlWireCodec.framePayload(buildOkPacket(0L, 0L), nextSeq).first))
                                    }
                                }
                                0x16 -> { // COM_STMT_PREPARE
                                    val sql = pkt.payload.decodeToString(1, pkt.payload.size)
                                    queriesSeen.add("PREPARE:$sql")
                                    sendStmtPrepareOk(socket, nextSeq, stmtId = 1, paramCount = 1, colCount = 2)
                                }
                                0x17 -> { // COM_STMT_EXECUTE
                                    sendSelectResultSet(socket, nextSeq, binaryMode = true, filterId = 77L)
                                }
                                0x19 -> Unit // COM_STMT_CLOSE
                                else -> socket.write(KNodeBuffer.wrap(MysqlWireCodec.framePayload(buildOkPacket(0L, 0L), nextSeq).first))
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
                val ctx = engine.createContext()

                val conn = ctx.callFunction(
                    "mysqli_connect",
                    listOf(
                        PhpLiteralCell(PhpValue.PhpString.fromString("127.0.0.1")),
                        PhpLiteralCell(PhpValue.PhpString.fromString("root")),
                        PhpLiteralCell(PhpValue.PhpString.fromString("")),
                        PhpLiteralCell(PhpValue.PhpString.fromString("app")),
                        PhpLiteralCell(PhpValue.PhpInt(port.toLong()))
                    )
                )
                expect(conn is PhpValue.PhpObject).toBe(true)
                expect(ctx.callFunction("mysqli_ping", listOf(PhpLiteralCell(conn))).isTruthy()).toBe(true)

                val escaped = ctx.callFunction("mysqli_real_escape_string", listOf(PhpLiteralCell(conn), PhpLiteralCell(PhpValue.PhpString.fromString("O'Brien\\")))).toPhpString()
                expect(escaped).toBe("O\\'Brien\\\\")

                // DML INSERT checks insert_id & affected_rows
                ctx.callFunction("mysqli_begin_transaction", listOf(PhpLiteralCell(conn)))
                val insOk = ctx.callFunction("mysqli_query", listOf(PhpLiteralCell(conn), PhpLiteralCell(PhpValue.PhpString.fromString("INSERT INTO users (name) VALUES ('Ada')"))))
                expect(insOk.isTruthy()).toBe(true)
                expect(ctx.callFunction("mysqli_insert_id", listOf(PhpLiteralCell(conn))).toPhpInt()).toBe(77L)
                expect(ctx.callFunction("mysqli_affected_rows", listOf(PhpLiteralCell(conn))).toPhpInt()).toBe(1L)
                ctx.callFunction("mysqli_commit", listOf(PhpLiteralCell(conn)))

                // Text SELECT + fetch_assoc / fetch_row / fetch_array
                val res = ctx.callFunction("mysqli_query", listOf(PhpLiteralCell(conn), PhpLiteralCell(PhpValue.PhpString.fromString("SELECT id, name FROM users"))))
                expect(ctx.callFunction("mysqli_num_rows", listOf(PhpLiteralCell(res))).toPhpInt()).toBe(1L)
                val rowAssoc = ctx.callFunction("mysqli_fetch_assoc", listOf(PhpLiteralCell(res))) as PhpValue.PhpArray
                expect(rowAssoc["id"]?.toPhpInt()).toBe(10L)
                expect(rowAssoc["name"]?.toPhpString()).toBe("Ada")

                // Prepared statement + bind_param + execute + get_result
                val stmt = ctx.callFunction("mysqli_prepare", listOf(PhpLiteralCell(conn), PhpLiteralCell(PhpValue.PhpString.fromString("SELECT id, name FROM users WHERE id = ?"))))
                val idParam = PhpVariableCell(PhpValue.PhpInt(77L))
                ctx.callFunction("mysqli_stmt_bind_param", listOf(PhpLiteralCell(stmt), PhpLiteralCell(PhpValue.PhpString.fromString("i")), idParam))
                expect(ctx.callFunction("mysqli_stmt_execute", listOf(PhpLiteralCell(stmt))).isTruthy()).toBe(true)
                val stmtRes = ctx.callFunction("mysqli_stmt_get_result", listOf(PhpLiteralCell(stmt)))
                val stmtRow = ctx.callFunction("mysqli_fetch_assoc", listOf(PhpLiteralCell(stmtRes))) as PhpValue.PhpArray
                expect(stmtRow["id"]?.toPhpInt()).toBe(77L)
                expect(stmtRow["name"]?.toPhpString()).toBe("Ada")

                ctx.callFunction("mysqli_stmt_close", listOf(PhpLiteralCell(stmt)))
                ctx.callFunction("mysqli_close", listOf(PhpLiteralCell(conn)))
                expect(queriesSeen.contains("START TRANSACTION")).toBe(true)
                expect(queriesSeen.contains("COMMIT")).toBe(true)
            } finally {
                KphpAsyncBridge.awaitPromise(server.close(), 5_000L)
            }
        }
    }
}

private fun buildTestHandshakeV10(): ByteArray {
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

private fun buildOkPacket(affected: Long, insertId: Long, headerByte: Int = 0x00): ByteArray {
    val out = mutableListOf<Byte>()
    out.add(headerByte.toByte())
    MysqlWireCodec.writeLenEncInt(out, affected)
    MysqlWireCodec.writeLenEncInt(out, insertId)
    MysqlWireCodec.appendInt16LE(out, MysqlCapabilities.SERVER_STATUS_AUTOCOMMIT)
    MysqlWireCodec.appendInt16LE(out, 0)
    return out.toByteArray()
}

private fun buildColumnDef(name: String, type: MysqlColumnType): ByteArray {
    val out = mutableListOf<Byte>()
    MysqlWireCodec.writeLenEncString(out, "def")
    MysqlWireCodec.writeLenEncString(out, "app")
    MysqlWireCodec.writeLenEncString(out, "users")
    MysqlWireCodec.writeLenEncString(out, "users")
    MysqlWireCodec.writeLenEncString(out, name)
    MysqlWireCodec.writeLenEncString(out, name)
    out.add(0x0C) // fixed len fields
    MysqlWireCodec.appendInt16LE(out, 255)
    MysqlWireCodec.appendInt32LE(out, 255)
    out.add(type.code.toByte())
    MysqlWireCodec.appendInt16LE(out, 0)
    out.add(0)
    MysqlWireCodec.appendInt16LE(out, 0)
    return out.toByteArray()
}

private fun sendSelectResultSet(socket: com.nexustools.knode.api.KNodeNetSocket, startSeq: Int, binaryMode: Boolean, filterId: Long?) {
    var seq = startSeq
    val packets = mutableListOf<Byte>()
    fun addPkt(payload: ByteArray) {
        val (framed, next) = MysqlWireCodec.framePayload(payload, seq)
        for (b in framed) packets.add(b)
        seq = next
    }
    addPkt(byteArrayOf(2)) // 2 columns
    addPkt(buildColumnDef("id", MysqlColumnType.LONG))
    addPkt(buildColumnDef("name", MysqlColumnType.VAR_STRING))

    val rowId = filterId ?: 10L
    if (binaryMode) {
        val row = mutableListOf<Byte>()
        row.add(0x00)
        row.add(0x00) // no nulls
        MysqlWireCodec.appendInt32LE(row, rowId.toInt())
        MysqlWireCodec.writeLenEncString(row, "Ada")
        addPkt(row.toByteArray())
    } else {
        val row = mutableListOf<Byte>()
        MysqlWireCodec.writeLenEncString(row, rowId.toString())
        MysqlWireCodec.writeLenEncString(row, "Ada")
        addPkt(row.toByteArray())
    }
    addPkt(buildOkPacket(0L, 0L, headerByte = 0xFE))
    socket.write(KNodeBuffer.wrap(packets.toByteArray()))
}

private fun sendStmtPrepareOk(socket: com.nexustools.knode.api.KNodeNetSocket, startSeq: Int, stmtId: Int, paramCount: Int, colCount: Int) {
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
    for (i in 0 until paramCount) addPkt(buildColumnDef("param$i", MysqlColumnType.LONG))
    for (i in 0 until colCount) addPkt(buildColumnDef(if (i == 0) "id" else "name", if (i == 0) MysqlColumnType.LONG else MysqlColumnType.VAR_STRING))
    socket.write(KNodeBuffer.wrap(packets.toByteArray()))
}

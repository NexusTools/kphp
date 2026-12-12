package com.nexustools.kphp.tests

import com.nexustools.jitdynamo.spi.DynamoExecutionTier
import com.nexustools.knode.buffer.KNodeBuffer
import com.nexustools.knode.jest.dsl.expect
import com.nexustools.knode.loop.KNodeEventLoop
import com.nexustools.knode.modules.http.KNodeHttp
import com.nexustools.knode.modules.net.KNodeNet
import com.nexustools.knode.mysql.MysqlCapabilities
import com.nexustools.knode.mysql.MysqlCharset
import com.nexustools.knode.mysql.MysqlColumnType
import com.nexustools.knode.mysql.MysqlWireCodec
import com.nexustools.knode.promise.KNodePromise
import com.nexustools.kphp.compiler.KphpCompiler
import com.nexustools.kphp.compiler.KphpCompilerOptions
import com.nexustools.kphp.extensions.KphpDefaultExtensions
import com.nexustools.kphp.optimizer.PhpFileLoader
import com.nexustools.kphp.runtime.PhpContext
import com.nexustools.kphp.runtime.PhpEngine
import com.nexustools.kphp.runtime.PhpResponse
import com.nexustools.kphp.runtime.PhpValue
import com.nexustools.kphp.runtime.Superglobals
import kotlin.time.TimeSource

/**
 * Shared multi-tier execution, extension bootstrap, and local loopback server harness for KPHP E2E suites.
 */
object KphpE2ETestSupport {
    data class TierExecutionResult(
        val tier: DynamoExecutionTier,
        val output: String,
        val returnValue: PhpValue,
        val statusCode: Int,
        val headers: List<PhpResponse.HeaderEntry>,
        val isNoop: Boolean
    )

    fun ensureBundledExtensionsRegistered() {
        KphpDefaultExtensions.registerBundled()
    }

    fun runPhpAcrossTiers(
        source: String,
        filePath: String = "/app/e2e_test.php",
        loadExtensions: Boolean = true,
        fileLoader: PhpFileLoader? = null,
        strictTypes: Boolean = false,
        optimizeStage1: Boolean = true,
        optimizeStage2: Boolean = true,
        enableNoopBypass: Boolean = true,
        superglobalsFactory: () -> Superglobals = { Superglobals() },
        hasServerResponseHandler: Boolean = false,
        cwd: String = ".",
        tiers: Collection<DynamoExecutionTier> = KphpCompiler.supportedTiers(),
        contextSetup: (PhpContext) -> Unit = {}
    ): List<TierExecutionResult> {
        if (loadExtensions) {
            ensureBundledExtensionsRegistered()
        }
        expect(tiers.isNotEmpty()).toBe(true)
        val results = mutableListOf<TierExecutionResult>()
        for (tier in tiers) {
            val engine = PhpEngine()
            val compiler = KphpCompiler(
                engine = engine,
                options = KphpCompilerOptions(
                    tier = tier,
                    allowInterpreterFallback = false,
                    strictTypesDefault = strictTypes,
                    optimizeStage1 = optimizeStage1,
                    optimizeStage2 = optimizeStage2,
                    enableNoopBypass = enableNoopBypass,
                    fileLoader = fileLoader
                )
            )
            if (loadExtensions) {
                val loaded = compiler.loadBundledExtensions()
                expect(loaded.size).toBe(12)
            }
            val ctx = PhpContext(
                engine = engine,
                cwd = cwd,
                root = cwd,
                superglobals = superglobalsFactory(),
                hasServerResponseHandler = hasServerResponseHandler
            )
            contextSetup(ctx)
            val compiled = compiler.compileSource(
                source = source,
                filePath = filePath,
                contextTemplate = ctx
            )
            try {
                expect(compiled.tier).toBe(tier)
                val ret = compiled.execute(ctx)
                results.add(
                    TierExecutionResult(
                        tier = tier,
                        output = ctx.outputText,
                        returnValue = ret,
                        statusCode = ctx.response.statusCode,
                        headers = ctx.response.headers.toList(),
                        isNoop = compiled.isNoop
                    )
                )
            } finally {
                compiled.close()
                compiler.registrar.shutdownAll()
                ctx.destroy()
            }
        }
        return results
    }

    fun runFileAcrossTiers(
        entryFilePath: String,
        fileLoader: PhpFileLoader,
        loadExtensions: Boolean = true,
        optimizeStage2: Boolean = true,
        superglobalsFactory: () -> Superglobals = { Superglobals() },
        hasServerResponseHandler: Boolean = false,
        cwd: String = ".",
        contextSetup: (PhpContext) -> Unit = {}
    ): List<TierExecutionResult> {
        if (loadExtensions) {
            ensureBundledExtensionsRegistered()
        }
        val tiers = KphpCompiler.supportedTiers()
        val results = mutableListOf<TierExecutionResult>()
        for (tier in tiers) {
            val engine = PhpEngine()
            val compiler = KphpCompiler(
                engine = engine,
                options = KphpCompilerOptions(
                    tier = tier,
                    allowInterpreterFallback = false,
                    optimizeStage2 = optimizeStage2,
                    fileLoader = fileLoader
                )
            )
            if (loadExtensions) {
                compiler.loadBundledExtensions()
            }
            val ctx = PhpContext(
                engine = engine,
                cwd = cwd,
                root = cwd,
                superglobals = superglobalsFactory(),
                hasServerResponseHandler = hasServerResponseHandler
            )
            contextSetup(ctx)
            val compiled = compiler.compileFile(
                entryFilePath = entryFilePath,
                fileLoader = fileLoader,
                contextTemplate = ctx
            )
            try {
                expect(compiled.tier).toBe(tier)
                val ret = compiled.execute(ctx)
                results.add(
                    TierExecutionResult(
                        tier = tier,
                        output = ctx.outputText,
                        returnValue = ret,
                        statusCode = ctx.response.statusCode,
                        headers = ctx.response.headers.toList(),
                        isNoop = compiled.isNoop
                    )
                )
            } finally {
                compiled.close()
                compiler.registrar.shutdownAll()
                ctx.destroy()
            }
        }
        return results
    }

    fun expectAllTiersOutput(results: List<TierExecutionResult>, expected: String) {
        expect(results.isNotEmpty()).toBe(true)
        for (res in results) {
            expect(res.output).toBe(expected)
        }
    }

    fun <T> awaitLoopPromise(promise: KNodePromise<T>, timeoutMs: Long = 5_000L): T {
        val loop = KNodeEventLoop.current()
        var settled = false
        var value: T? = null
        var error: Throwable? = null
        promise.then(
            onFulfilled = { v ->
                value = v
                settled = true
            },
            onRejected = { err ->
                error = err
                settled = true
            }
        )
        val deadline = TimeSource.Monotonic.markNow()
        while (!settled && deadline.elapsedNow().inWholeMilliseconds < timeoutMs) {
            loop.runOnce()
        }
        error?.let { throw it }
        if (!settled) {
            throw RuntimeException("Timed out waiting for KNodePromise after ${timeoutMs}ms")
        }
        @Suppress("UNCHECKED_CAST")
        return value as T
    }

    fun buildMysqlHandshakeV10(serverVersion: String = "8.4.0-kphp-e2e"): ByteArray {
        val pkt = mutableListOf<Byte>()
        pkt.add(10)
        MysqlWireCodec.writeNullTerminatedString(pkt, serverVersion)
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

    fun buildMysqlOkPacket(affected: Long, insertId: Long, headerByte: Int = 0x00): ByteArray {
        val out = mutableListOf<Byte>()
        out.add(headerByte.toByte())
        MysqlWireCodec.writeLenEncInt(out, affected)
        MysqlWireCodec.writeLenEncInt(out, insertId)
        MysqlWireCodec.appendInt16LE(out, MysqlCapabilities.SERVER_STATUS_AUTOCOMMIT)
        MysqlWireCodec.appendInt16LE(out, 0)
        return out.toByteArray()
    }

    fun buildMysqlColumnDef(table: String, name: String, type: MysqlColumnType): ByteArray {
        val out = mutableListOf<Byte>()
        MysqlWireCodec.writeLenEncString(out, "def")
        MysqlWireCodec.writeLenEncString(out, "app")
        MysqlWireCodec.writeLenEncString(out, table)
        MysqlWireCodec.writeLenEncString(out, table)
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

    fun sendMysqlTwoColRows(
        socket: com.nexustools.knode.api.KNodeNetSocket,
        startSeq: Int,
        table: String,
        col1Name: String,
        col2Name: String,
        rows: List<Pair<Int, String>>,
        binaryMode: Boolean
    ) {
        var seq = startSeq
        val packets = mutableListOf<Byte>()
        fun addPkt(payload: ByteArray) {
            val (framed, next) = MysqlWireCodec.framePayload(payload, seq)
            for (b in framed) packets.add(b)
            seq = next
        }
        addPkt(byteArrayOf(2))
        addPkt(buildMysqlColumnDef(table, col1Name, MysqlColumnType.LONG))
        addPkt(buildMysqlColumnDef(table, col2Name, MysqlColumnType.VAR_STRING))

        for ((id, text) in rows) {
            val row = mutableListOf<Byte>()
            if (binaryMode) {
                row.add(0x00)
                row.add(0x00)
                MysqlWireCodec.appendInt32LE(row, id)
                MysqlWireCodec.writeLenEncString(row, text)
            } else {
                MysqlWireCodec.writeLenEncString(row, id.toString())
                MysqlWireCodec.writeLenEncString(row, text)
            }
            addPkt(row.toByteArray())
        }
        addPkt(buildMysqlOkPacket(0L, 0L, headerByte = 0xFE))
        socket.write(KNodeBuffer.wrap(packets.toByteArray()))
    }

    fun sendMysqlPrepareOk(
        socket: com.nexustools.knode.api.KNodeNetSocket,
        startSeq: Int,
        stmtId: Int,
        table: String,
        paramCount: Int,
        colNames: List<String>
    ) {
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
        MysqlWireCodec.appendInt16LE(ok, colNames.size)
        MysqlWireCodec.appendInt16LE(ok, paramCount)
        ok.add(0x00)
        MysqlWireCodec.appendInt16LE(ok, 0)
        addPkt(ok.toByteArray())
        for (i in 0 until paramCount) {
            addPkt(buildMysqlColumnDef(table, "param$i", MysqlColumnType.VAR_STRING))
        }
        colNames.forEachIndexed { idx, colName ->
            val t = if (idx == 0) MysqlColumnType.LONG else MysqlColumnType.VAR_STRING
            addPkt(buildMysqlColumnDef(table, colName, t))
        }
        socket.write(KNodeBuffer.wrap(packets.toByteArray()))
    }

    fun startLoopbackMysqlServer(
        onQuery: (sql: String, socket: com.nexustools.knode.api.KNodeNetSocket, nextSeq: Int) -> Unit,
        onPrepare: (sql: String, socket: com.nexustools.knode.api.KNodeNetSocket, nextSeq: Int) -> Unit,
        onStmtExecute: (socket: com.nexustools.knode.api.KNodeNetSocket, nextSeq: Int) -> Unit
    ): Pair<com.nexustools.knode.api.KNodeNetServer, Int> {
        val server = KNodeNet.createServer { socket ->
            val assembler = MysqlWireCodec.FrameAssembler()
            var phase = 0
            socket.write(KNodeBuffer.wrap(MysqlWireCodec.framePayload(buildMysqlHandshakeV10(), 0).first))
            socket.onData { chunk ->
                assembler.feed(chunk.toByteArray())
                while (true) {
                    val pkt = assembler.nextPacket() ?: break
                    val nextSeq = (pkt.sequenceId + 1) and 0xFF
                    if (phase == 0) {
                        phase = 1
                        socket.write(KNodeBuffer.wrap(MysqlWireCodec.framePayload(buildMysqlOkPacket(0L, 0L), nextSeq).first))
                    } else {
                        when (pkt.headerByte(0)) {
                            0x01 -> socket.end()
                            0x0E -> socket.write(KNodeBuffer.wrap(MysqlWireCodec.framePayload(buildMysqlOkPacket(0L, 0L), nextSeq).first))
                            0x03 -> onQuery(pkt.payload.decodeToString(1, pkt.payload.size), socket, nextSeq)
                            0x16 -> onPrepare(pkt.payload.decodeToString(1, pkt.payload.size), socket, nextSeq)
                            0x17 -> onStmtExecute(socket, nextSeq)
                            0x19 -> Unit
                            else -> socket.write(KNodeBuffer.wrap(MysqlWireCodec.framePayload(buildMysqlOkPacket(0L, 0L), nextSeq).first))
                        }
                    }
                }
            }
        }
        val loop = KNodeEventLoop.current()
        var listening = false
        loop.withCurrent {
            server.listen(0, "127.0.0.1") { listening = true }
        }
        val deadline = TimeSource.Monotonic.markNow()
        while (!listening && deadline.elapsedNow().inWholeMilliseconds < 5_000L) {
            loop.runOnce()
        }
        expect(listening).toBe(true)
        return server to server.address()!!.port
    }

    fun startLoopbackHttpServer(
        handler: (com.nexustools.knode.api.KNodeHttpIncomingMessage, com.nexustools.knode.api.KNodeHttpServerResponse) -> Unit
    ): Pair<com.nexustools.knode.api.KNodeHttpServer, Int> {
        val server = KNodeHttp.createServer(requestListener = handler)
        val loop = KNodeEventLoop.current()
        var listening = false
        loop.withCurrent {
            server.listen(0, "127.0.0.1") { listening = true }
        }
        val deadline = TimeSource.Monotonic.markNow()
        while (!listening && deadline.elapsedNow().inWholeMilliseconds < 5_000L) {
            loop.runOnce()
        }
        expect(listening).toBe(true)
        return server to server.address()!!.port
    }
}

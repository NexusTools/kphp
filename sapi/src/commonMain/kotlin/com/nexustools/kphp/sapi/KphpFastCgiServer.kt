package com.nexustools.kphp.sapi

import com.nexustools.knode.api.KNodeNetServer
import com.nexustools.knode.api.KNodeNetSocket
import com.nexustools.knode.buffer.KNodeBuffer
import com.nexustools.knode.exception.KNodeException
import com.nexustools.knode.modules.net.KNodeNet
import com.nexustools.knode.promise.KNodePromise
import com.nexustools.knode.runtime.KNodePlatformLock
import com.nexustools.knode.runtime.KNodeProcess
import com.nexustools.kphp.compiler.KphpCompiler
import com.nexustools.kphp.optimizer.PhpFileLoader
import com.nexustools.kphp.runtime.PhpEngine

/**
 * Full FastCGI 1.0 wire-protocol SAPI server supporting multiplexed request IDs,
 * `FCGI_BEGIN_REQUEST`, `FCGI_ABORT_REQUEST`, `FCGI_PARAMS`, `FCGI_STDIN`, `FCGI_STDOUT`,
 * `FCGI_STDERR`, `FCGI_END_REQUEST`, `FCGI_GET_VALUES`, `SCRIPT_FILENAME`, `REQUEST_URI`,
 * `QUERY_STRING`, `REQUEST_METHOD`, HTTP headers, and `X-Kphp-Noop` metadata over `knode:modules:net`.
 */
class KphpFastCgiServer(
    private val compiler: KphpCompiler = KphpCompiler(PhpEngine()),
    private val documentRoot: String = KNodeProcess.cwd(),
    private val iniOverrides: Map<String, String> = emptyMap(),
    private val fileLoader: PhpFileLoader? = null
) {
    private class ByteAccumulator {
        private var buf = ByteArray(0)
        var size: Int = 0
            private set

        fun append(src: ByteArray) {
            if (src.isEmpty()) return
            val needed = size + src.size
            if (needed > buf.size) {
                buf = buf.copyOf(maxOf(needed, maxOf(64, buf.size * 2)))
            }
            src.copyInto(buf, destinationOffset = size)
            size = needed
        }

        fun toByteArray(): ByteArray = if (size == 0) ByteArray(0) else buf.copyOf(size)
    }

    private class ActiveRequest(
        val requestId: Int,
        val role: Int,
        val keepConnection: Boolean
    ) {
        val paramsBytes = ByteAccumulator()
        val stdinBytes = ByteAccumulator()
        var paramsComplete: Boolean = false
        var params: LinkedHashMap<String, String> = LinkedHashMap()
        var aborted: Boolean = false
    }

    private val stateLock = KNodePlatformLock()
    private var netServer: KNodeNetServer? = null
    private var errorHandler: ((Throwable) -> Unit)? = null
    private val openSockets = mutableListOf<KNodeNetSocket>()

    val boundPort: Int?
        get() = netServer?.address()?.port

    fun onError(handler: (Throwable) -> Unit): KphpFastCgiServer {
        errorHandler = handler
        return this
    }

    fun listen(
        port: Int = 9000,
        host: String = "127.0.0.1",
        onListening: ((Int) -> Unit)? = null
    ): KphpFastCgiServer {
        val server = KNodeNet.createServer()
        server.onError { err -> errorHandler?.invoke(err) }
        server.onConnection { socket -> attachConnection(socket) }
        server.listen(port = port, host = host) {
            onListening?.invoke(server.address()?.port ?: port)
        }
        netServer = server
        return this
    }

    fun invalidateFiles(changedPaths: Collection<String>) {
        compiler.engine.invalidateFiles(changedPaths)
    }

    fun close(): KNodePromise<Unit> {
        val sockets = stateLock.withLock {
            val copy = openSockets.toList()
            openSockets.clear()
            copy
        }
        for (sock in sockets) {
            sock.destroy()
        }
        val s = netServer
        netServer = null
        compiler.engine.close()
        if (s == null) return KNodePromise { resolve, _ -> resolve(Unit) }
        return s.close()
    }

    private fun endSocketGracefully(socket: KNodeNetSocket) {
        socket.end().catchError { err ->
            if (err !is KNodeException || err.code != "ERR_STREAM_DESTROYED") {
                errorHandler?.invoke(err)
            }
        }
    }

    private fun attachConnection(socket: KNodeNetSocket) {
        stateLock.withLock { openSockets.add(socket) }
        var rxBuffer = ByteArray(0)
        val activeRequests = LinkedHashMap<Int, ActiveRequest>()

        socket.onClose {
            stateLock.withLock {
                openSockets.remove(socket)
                activeRequests.clear()
            }
        }
        socket.onError { err ->
            stateLock.withLock {
                openSockets.remove(socket)
                activeRequests.clear()
            }
            errorHandler?.invoke(err)
        }
        socket.onData { chunk ->
            val incoming = chunk.toByteArray()
            if (incoming.isEmpty()) return@onData
            val combined = ByteArray(rxBuffer.size + incoming.size)
            rxBuffer.copyInto(combined)
            incoming.copyInto(combined, destinationOffset = rxBuffer.size)

            var offset = 0
            while (true) {
                val decoded = KphpFastCgiRecord.tryDecode(combined, offset, combined.size) ?: break
                offset += decoded.totalBytesConsumed
                handleRecord(socket, decoded.record, activeRequests)
            }
            rxBuffer = if (offset < combined.size) {
                combined.copyOfRange(offset, combined.size)
            } else {
                ByteArray(0)
            }
        }
    }

    private fun handleRecord(
        socket: KNodeNetSocket,
        rec: KphpFastCgiRecord,
        activeRequests: MutableMap<Int, ActiveRequest>
    ) {
        when (rec.type) {
            KphpFastCgiRecord.FCGI_GET_VALUES -> {
                val requested = KphpFastCgiRecord.decodeNameValuePairs(rec.content)
                val reply = LinkedHashMap<String, String>()
                if (requested.containsKey("FCGI_MAX_CONNS")) reply["FCGI_MAX_CONNS"] = "100"
                if (requested.containsKey("FCGI_MAX_REQS")) reply["FCGI_MAX_REQS"] = "100"
                if (requested.containsKey("FCGI_MPXS_CONNS")) reply["FCGI_MPXS_CONNS"] = "1"
                val payload = KphpFastCgiRecord.encodeNameValuePairs(reply)
                socket.write(KNodeBuffer.from(KphpFastCgiRecord.encodeRecord(KphpFastCgiRecord.FCGI_GET_VALUES_RESULT, 0, payload)))
            }

            KphpFastCgiRecord.FCGI_BEGIN_REQUEST -> {
                val role = if (rec.content.size >= 2) {
                    ((rec.content[0].toInt() and 0xFF) shl 8) or (rec.content[1].toInt() and 0xFF)
                } else {
                    KphpFastCgiRecord.FCGI_RESPONDER
                }
                val flags = if (rec.content.size >= 3) rec.content[2].toInt() and 0xFF else 0
                val keepConn = (flags and KphpFastCgiRecord.FCGI_KEEP_CONN) != 0
                if (role != KphpFastCgiRecord.FCGI_RESPONDER) {
                    val endBody = KphpFastCgiRecord.encodeEndRequest(0, KphpFastCgiRecord.FCGI_UNKNOWN_ROLE)
                    socket.write(KNodeBuffer.from(KphpFastCgiRecord.encodeRecord(KphpFastCgiRecord.FCGI_END_REQUEST, rec.requestId, endBody)))
                    if (!keepConn) endSocketGracefully(socket)
                    return
                }
                stateLock.withLock {
                    activeRequests[rec.requestId] = ActiveRequest(rec.requestId, role, keepConn)
                }
            }

            KphpFastCgiRecord.FCGI_ABORT_REQUEST -> {
                val req = stateLock.withLock { activeRequests.remove(rec.requestId) }
                req?.aborted = true
                val endBody = KphpFastCgiRecord.encodeEndRequest(0, KphpFastCgiRecord.FCGI_REQUEST_COMPLETE)
                socket.write(KNodeBuffer.from(KphpFastCgiRecord.encodeRecord(KphpFastCgiRecord.FCGI_END_REQUEST, rec.requestId, endBody)))
                if (req == null || !req.keepConnection) endSocketGracefully(socket)
            }

            KphpFastCgiRecord.FCGI_PARAMS -> {
                stateLock.withLock {
                    val req = activeRequests[rec.requestId] ?: return
                    if (rec.content.isEmpty()) {
                        req.paramsComplete = true
                        req.params = KphpFastCgiRecord.decodeNameValuePairs(req.paramsBytes.toByteArray())
                    } else {
                        req.paramsBytes.append(rec.content)
                    }
                }
            }

            KphpFastCgiRecord.FCGI_STDIN -> {
                val readyReq = stateLock.withLock {
                    val req = activeRequests[rec.requestId] ?: return
                    if (rec.content.isNotEmpty()) {
                        req.stdinBytes.append(rec.content)
                        return
                    }
                    activeRequests.remove(rec.requestId)
                    if (req.aborted) return
                    if (!req.paramsComplete && req.paramsBytes.size > 0) {
                        req.params = KphpFastCgiRecord.decodeNameValuePairs(req.paramsBytes.toByteArray())
                    }
                    req
                }
                dispatchRequest(socket, readyReq)
            }

            else -> {
                val unknownBody = ByteArray(8)
                unknownBody[0] = (rec.type and 0xFF).toByte()
                socket.write(KNodeBuffer.from(KphpFastCgiRecord.encodeRecord(KphpFastCgiRecord.FCGI_UNKNOWN_TYPE, rec.requestId, unknownBody)))
            }
        }
    }

    private fun dispatchRequest(socket: KNodeNetSocket, req: ActiveRequest) {
        val params = req.params
        val reqUri = params["REQUEST_URI"] ?: "/"
        val (uriPath, uriQuery) = KphpSapiRequestSupport.splitRequestTarget(reqUri)
        val queryString = params["QUERY_STRING"] ?: uriQuery
        val docRoot = params["DOCUMENT_ROOT"] ?: documentRoot
        val scriptFilename = params["SCRIPT_FILENAME"]?.takeIf { it.isNotBlank() }
            ?: KphpSapiRequestSupport.loadFileText(uriPath, fileLoader)?.let { uriPath }
            ?: "$docRoot/${uriPath.trimStart('/')}"
        val scriptName = params["SCRIPT_NAME"] ?: uriPath
        val method = params["REQUEST_METHOD"] ?: "GET"
        val serverAddr = params["SERVER_ADDR"] ?: "127.0.0.1"
        val serverPort = params["SERVER_PORT"]?.toIntOrNull() ?: (boundPort ?: 80)
        val remoteAddr = params["REMOTE_ADDR"] ?: socket.remoteAddress ?: "127.0.0.1"
        val protocol = params["SERVER_PROTOCOL"] ?: "HTTP/1.1"
        val stdinBytes = req.stdinBytes.toByteArray()

        val source = KphpSapiRequestSupport.loadFileText(scriptFilename, fileLoader)
        val stdoutPayload: ByteArray
        val stderrText: String
        val exitCode: Int

        if (source == null) {
            stdoutPayload = (
                "Status: 404 Not Found\r\n" +
                    "Content-Type: text/plain; charset=UTF-8\r\n" +
                    "\r\n" +
                    "File not found: $scriptFilename\n"
                ).encodeToByteArray()
            stderrText = "Primary script unknown: $scriptFilename\n"
            exitCode = 0
        } else {
            val httpHeaders = LinkedHashMap<String, String>()
            for ((k, v) in params) {
                if (k.startsWith("HTTP_")) {
                    httpHeaders[k] = v
                } else if (k == "CONTENT_TYPE" || k == "CONTENT_LENGTH") {
                    httpHeaders[k] = v
                }
            }
            val superglobals = KphpSapiRequestSupport.buildHttpSuperglobals(
                method = method,
                requestUri = reqUri,
                scriptName = scriptName,
                scriptFilename = scriptFilename,
                documentRoot = docRoot,
                queryString = queryString,
                headers = httpHeaders,
                bodyBytes = stdinBytes,
                serverAddress = serverAddr,
                serverPort = serverPort,
                remoteAddress = remoteAddr,
                protocol = protocol,
                extraServerParams = params
            )
            val exec = KphpSapiRequestSupport.executePhpRequest(
                compiler = compiler,
                scriptFilename = scriptFilename,
                source = source,
                superglobals = superglobals,
                phpInputBytes = stdinBytes,
                iniOverrides = iniOverrides,
                fileLoader = fileLoader
            )

            val invalidHeader = exec.headers.firstOrNull { !KphpSapiRequestSupport.isValidOutgoingHeader(it.name, it.value) }
            if (invalidHeader != null) {
                errorHandler?.invoke(IllegalArgumentException("Invalid outgoing FastCGI header '${invalidHeader.name}'"))
                stdoutPayload = (
                    "Status: 500 Internal Server Error\r\n" +
                        "Content-Type: text/plain; charset=UTF-8\r\n" +
                        "\r\n" +
                        "Invalid response header\n"
                    ).encodeToByteArray()
                stderrText = if (exec.stderr.isNotEmpty()) exec.stderr else "Invalid outgoing header\n"
                exitCode = 1
            } else {
                val headerText = buildString {
                    if (exec.statusCode != 200) {
                        append("Status: ").append(exec.statusCode).append(' ').append(exec.statusMessage).append("\r\n")
                    }
                    var hasContentType = false
                    for (h in exec.headers) {
                        if (h.name.equals("Content-Type", ignoreCase = true)) hasContentType = true
                        append(h.name).append(": ").append(h.value).append("\r\n")
                    }
                    if (!hasContentType) {
                        append("Content-Type: text/html; charset=UTF-8\r\n")
                    }
                    if (exec.isNoop) {
                        append("X-Kphp-Noop: true\r\n")
                    }
                    append("\r\n")
                }.encodeToByteArray()

                stdoutPayload = ByteArray(headerText.size + exec.body.size)
                headerText.copyInto(stdoutPayload)
                exec.body.copyInto(stdoutPayload, destinationOffset = headerText.size)
                stderrText = exec.stderr
                exitCode = exec.exitCode
            }
        }

        for (frame in KphpFastCgiRecord.encodeChunkedStream(KphpFastCgiRecord.FCGI_STDOUT, req.requestId, stdoutPayload)) {
            socket.write(KNodeBuffer.from(frame))
        }
        socket.write(KNodeBuffer.from(KphpFastCgiRecord.encodeRecord(KphpFastCgiRecord.FCGI_STDOUT, req.requestId)))

        if (stderrText.isNotEmpty()) {
            val errBytes = stderrText.encodeToByteArray()
            for (frame in KphpFastCgiRecord.encodeChunkedStream(KphpFastCgiRecord.FCGI_STDERR, req.requestId, errBytes)) {
                socket.write(KNodeBuffer.from(frame))
            }
        }
        socket.write(KNodeBuffer.from(KphpFastCgiRecord.encodeRecord(KphpFastCgiRecord.FCGI_STDERR, req.requestId)))

        val endBody = KphpFastCgiRecord.encodeEndRequest(exitCode, KphpFastCgiRecord.FCGI_REQUEST_COMPLETE)
        socket.write(KNodeBuffer.from(KphpFastCgiRecord.encodeRecord(KphpFastCgiRecord.FCGI_END_REQUEST, req.requestId, endBody)))
        if (!req.keepConnection) {
            endSocketGracefully(socket)
        }
    }
}

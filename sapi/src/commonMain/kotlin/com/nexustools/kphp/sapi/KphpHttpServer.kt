package com.nexustools.kphp.sapi

import com.nexustools.knode.api.KNodeHttpIncomingMessage
import com.nexustools.knode.api.KNodeHttpServer
import com.nexustools.knode.api.KNodeHttpServerResponse
import com.nexustools.knode.buffer.KNodeBuffer
import com.nexustools.knode.modules.fs.KNodeFs
import com.nexustools.knode.modules.http.KNodeHttp
import com.nexustools.knode.modules.path.KNodePath
import com.nexustools.knode.promise.KNodePromise
import com.nexustools.knode.runtime.KNodeProcess
import com.nexustools.kphp.compiler.KphpCompiler
import com.nexustools.kphp.optimizer.PhpFileLoader
import com.nexustools.kphp.runtime.PhpEngine

/**
 * Embedded HTTP/1.1 PHP server built on `knode:modules:http` supporting static file serving,
 * directory index resolution, router scripts, custom PHP status/headers, and `X-Kphp-Noop` signaling.
 */
class KphpHttpServer(
    private val documentRoot: String = KNodeProcess.cwd(),
    private val compiler: KphpCompiler = KphpCompiler(PhpEngine()),
    private val routerScript: String? = null,
    private val iniOverrides: Map<String, String> = emptyMap(),
    private val fileLoader: PhpFileLoader? = null
) {
    private var httpServer: KNodeHttpServer? = null
    private var errorHandler: ((Throwable) -> Unit)? = null

    val boundPort: Int?
        get() = httpServer?.address()?.port

    fun onError(handler: (Throwable) -> Unit): KphpHttpServer {
        errorHandler = handler
        return this
    }

    fun listen(
        port: Int = 8000,
        host: String = "127.0.0.1",
        onListening: ((Int) -> Unit)? = null
    ): KphpHttpServer {
        val server = KNodeHttp.createServer { req, res -> handleHttpRequest(req, res) }
        server.onError { err -> errorHandler?.invoke(err) }
        server.listen(port = port, host = host) {
            onListening?.invoke(server.address()?.port ?: port)
        }
        httpServer = server
        return this
    }

    fun invalidateFiles(changedPaths: Collection<String>) {
        compiler.engine.invalidateFiles(changedPaths)
    }

    fun close(): KNodePromise<Unit> {
        val s = httpServer
        httpServer = null
        compiler.engine.close()
        if (s == null) return KNodePromise { resolve, _ -> resolve(Unit) }
        return s.close()
    }

    private fun handleHttpRequest(req: KNodeHttpIncomingMessage, res: KNodeHttpServerResponse) {
        val chunks = mutableListOf<KNodeBuffer>()
        req.onData { buf -> chunks.add(buf) }
        req.onError { err ->
            errorHandler?.invoke(err)
            if (!res.headersSent) {
                res.statusCode = 500
                res.setHeader("Content-Type", "text/plain; charset=UTF-8")
            }
            res.end(KNodeBuffer.from("Internal Server Error"))
        }
        req.onEnd {
            val bodyBytes = KphpFastCgiRecord.combineBuffers(chunks)
            val rawUrl = req.url ?: "/"
            val (rawPath, queryString) = KphpSapiRequestSupport.splitRequestTarget(rawUrl)
            val decodedPath = KphpSapiRequestSupport.decodeUriComponent(rawPath, plusAsSpace = false)
            val resolved = resolveTarget(decodedPath)

            if (resolved == null) {
                res.statusCode = 404
                res.setHeader("Content-Type", "text/plain; charset=UTF-8")
                res.end(KNodeBuffer.from("Not Found: $decodedPath"))
                return@onEnd
            }

            if (!resolved.isPhp) {
                val fileBytes = readStaticBytes(resolved.filesystemPath)
                if (fileBytes == null) {
                    res.statusCode = 404
                    res.setHeader("Content-Type", "text/plain; charset=UTF-8")
                    res.end(KNodeBuffer.from("Not Found: $decodedPath"))
                    return@onEnd
                }
                res.statusCode = 200
                res.setHeader("Content-Type", KphpSapiRequestSupport.guessMimeType(resolved.filesystemPath))
                res.setHeader("Content-Length", fileBytes.size.toString())
                res.end(if (fileBytes.isEmpty()) null else KNodeBuffer.from(fileBytes))
                return@onEnd
            }

            val phpSource = KphpSapiRequestSupport.loadFileText(resolved.filesystemPath, fileLoader)
            if (phpSource == null) {
                res.statusCode = 404
                res.setHeader("Content-Type", "text/plain; charset=UTF-8")
                res.end(KNodeBuffer.from("Not Found: ${resolved.filesystemPath}"))
                return@onEnd
            }

            val superglobals = KphpSapiRequestSupport.buildHttpSuperglobals(
                method = req.method ?: "GET",
                requestUri = rawUrl,
                scriptName = resolved.scriptName,
                scriptFilename = resolved.filesystemPath,
                documentRoot = documentRoot,
                queryString = queryString,
                headers = req.headers,
                bodyBytes = bodyBytes,
                serverPort = boundPort ?: 80,
                protocol = "HTTP/${req.httpVersion}"
            )
            val exec = KphpSapiRequestSupport.executePhpRequest(
                compiler = compiler,
                scriptFilename = resolved.filesystemPath,
                source = phpSource,
                superglobals = superglobals,
                phpInputBytes = bodyBytes,
                iniOverrides = iniOverrides,
                fileLoader = fileLoader
            )

            res.statusCode = exec.statusCode
            var hasContentType = false
            var hasContentLength = false
            for (h in exec.headers) {
                if (h.name.equals("Content-Type", ignoreCase = true)) hasContentType = true
                if (h.name.equals("Content-Length", ignoreCase = true)) hasContentLength = true
                res.setHeader(h.name, h.value)
            }
            if (!hasContentType) {
                res.setHeader("Content-Type", "text/html; charset=UTF-8")
            }
            if (!hasContentLength) {
                res.setHeader("Content-Length", exec.body.size.toString())
            }
            if (exec.isNoop) {
                res.setHeader("X-Kphp-Noop", "true")
            }
            res.end(if (exec.body.isEmpty()) null else KNodeBuffer.from(exec.body))
        }
    }

    private data class ResolvedTarget(
        val filesystemPath: String,
        val scriptName: String,
        val isPhp: Boolean
    )

    private fun resolveTarget(urlPath: String): ResolvedTarget? {
        val cleanRel = urlPath.trimStart('/')
        val candidate = if (cleanRel.isEmpty()) documentRoot else KNodePath.join(documentRoot, cleanRel)

        if (cleanRel.isEmpty() || urlPath.endsWith("/") || isDirectory(candidate)) {
            val indexPhp = KNodePath.join(candidate, "index.php")
            if (KphpSapiRequestSupport.fileExists(indexPhp, fileLoader)) {
                val sName = "/" + (if (cleanRel.isEmpty()) "index.php" else "$cleanRel/index.php").trimStart('/')
                return ResolvedTarget(indexPhp, sName, isPhp = true)
            }
            val indexHtml = KNodePath.join(candidate, "index.html")
            if (KphpSapiRequestSupport.fileExists(indexHtml, fileLoader)) {
                val sName = "/" + (if (cleanRel.isEmpty()) "index.html" else "$cleanRel/index.html").trimStart('/')
                return ResolvedTarget(indexHtml, sName, isPhp = false)
            }
        }
        if (KphpSapiRequestSupport.fileExists(candidate, fileLoader)) {
            val isPhp = candidate.endsWith(".php", ignoreCase = true)
            return ResolvedTarget(candidate, urlPath.ifEmpty { "/$cleanRel" }, isPhp = isPhp)
        }

        if (!routerScript.isNullOrBlank()) {
            return ResolvedTarget(routerScript, urlPath.ifEmpty { "/" }, isPhp = true)
        }
        return null
    }

    private fun isDirectory(path: String): Boolean {
        val norm = PhpFileLoader.canonicalizePath(path)
        if (!KNodeFs.existsSync(norm)) return false
        return runCatching { KNodeFs.statSync(norm).isDirectory }.getOrElse { false }
    }

    private fun readStaticBytes(path: String): ByteArray? {
        if (fileLoader != null) {
            val text = fileLoader.load(path)
            if (text != null) return text.encodeToByteArray()
        }
        val norm = PhpFileLoader.canonicalizePath(path)
        return when {
            KNodeFs.existsSync(norm) -> KNodeFs.readFileSync(norm).toByteArray()
            KNodeFs.existsSync(path) -> KNodeFs.readFileSync(path).toByteArray()
            else -> null
        }
    }
}

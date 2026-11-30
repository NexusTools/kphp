package com.nexustools.kphp.sapi

import com.nexustools.knode.buffer.KNodeBufferEncoding
import com.nexustools.knode.modules.fs.KNodeFs
import com.nexustools.knode.modules.path.KNodePath
import com.nexustools.kphp.compiler.KphpCompiler
import com.nexustools.kphp.compiler.KphpCompilerOptions
import com.nexustools.kphp.optimizer.PhpFileLoader
import com.nexustools.kphp.runtime.PhpContext
import com.nexustools.kphp.runtime.PhpEngine
import com.nexustools.kphp.runtime.PhpExitSignal
import com.nexustools.kphp.runtime.PhpResponse
import com.nexustools.kphp.runtime.PhpThrowable
import com.nexustools.kphp.runtime.PhpValue
import com.nexustools.kphp.runtime.Superglobals

/**
 * Shared HTTP / CGI / CLI request parsing, superglobal construction, MIME detection,
 * and compiled PHP execution helper used across SAPI servers and CLI runners.
 */
object KphpSapiRequestSupport {
    data class HttpExecutionResponse(
        val statusCode: Int,
        val statusMessage: String,
        val headers: List<PhpResponse.HeaderEntry>,
        val body: ByteArray,
        val stderr: String,
        val exitCode: Int,
        val isNoop: Boolean
    )

    fun decodeUriComponent(raw: String, plusAsSpace: Boolean = true): String {
        val text = if (plusAsSpace) raw.replace('+', ' ') else raw
        val bytes = ArrayList<Byte>(text.length)
        var i = 0
        while (i < text.length) {
            if (text[i] == '%' && i + 2 < text.length) {
                val hi = hexDigit(text[i + 1])
                val lo = hexDigit(text[i + 2])
                if (hi >= 0 && lo >= 0) {
                    bytes.add(((hi shl 4) or lo).toByte())
                    i += 3
                    continue
                }
            }
            for (b in text[i].toString().encodeToByteArray()) bytes.add(b)
            i++
        }
        return bytes.toByteArray().decodeToString()
    }

    fun parseQueryParams(query: String): LinkedHashMap<String, PhpValue> {
        val result = LinkedHashMap<String, PhpValue>()
        if (query.isBlank()) return result
        val trimmed = query.removePrefix("?")
        for (pair in trimmed.split('&')) {
            if (pair.isEmpty()) continue
            val eqIdx = pair.indexOf('=')
            val rawKey = if (eqIdx >= 0) pair.substring(0, eqIdx) else pair
            val rawVal = if (eqIdx >= 0) pair.substring(eqIdx + 1) else ""
            val key = decodeUriComponent(rawKey, plusAsSpace = true)
            val value = PhpValue.PhpString.fromString(decodeUriComponent(rawVal, plusAsSpace = true))
            if (key.endsWith("[]")) {
                val baseKey = key.dropLast(2)
                val arr = (result[baseKey] as? PhpValue.PhpArray) ?: PhpValue.PhpArray().also { result[baseKey] = it }
                arr.append(value)
            } else {
                result[key] = value
            }
        }
        return result
    }

    fun parseCookies(cookieHeader: String?): LinkedHashMap<String, String> {
        val out = LinkedHashMap<String, String>()
        if (cookieHeader.isNullOrBlank()) return out
        for (part in cookieHeader.split(';')) {
            val trimmed = part.trim()
            if (trimmed.isEmpty()) continue
            val eq = trimmed.indexOf('=')
            if (eq > 0) {
                val name = trimmed.substring(0, eq).trim()
                val value = trimmed.substring(eq + 1).trim()
                out[name] = value
            }
        }
        return out
    }

    fun parsePostParams(contentType: String?, bodyBytes: ByteArray): Pair<LinkedHashMap<String, PhpValue>, LinkedHashMap<String, PhpValue>> {
        val post = LinkedHashMap<String, PhpValue>()
        val files = LinkedHashMap<String, PhpValue>()
        if (bodyBytes.isEmpty() || contentType.isNullOrBlank()) return post to files
        val lower = contentType.lowercase()
        when {
            lower.contains("application/x-www-form-urlencoded") -> {
                post.putAll(parseQueryParams(bodyBytes.decodeToString()))
            }
            lower.contains("multipart/form-data") -> {
                val boundary = extractBoundary(contentType)
                if (boundary != null) {
                    parseMultipart(bodyBytes, boundary, post, files)
                }
            }
        }
        return post to files
    }

    fun buildHttpSuperglobals(
        method: String,
        requestUri: String,
        scriptName: String,
        scriptFilename: String,
        documentRoot: String,
        queryString: String,
        headers: Map<String, String>,
        bodyBytes: ByteArray,
        serverAddress: String = "127.0.0.1",
        serverPort: Int = 80,
        remoteAddress: String = "127.0.0.1",
        protocol: String = "HTTP/1.1",
        env: Map<String, String> = emptyMap(),
        extraServerParams: Map<String, String> = emptyMap()
    ): Superglobals {
        val server = LinkedHashMap<String, PhpValue>()
        server["REQUEST_METHOD"] = PhpValue.PhpString.fromString(method.uppercase())
        server["REQUEST_URI"] = PhpValue.PhpString.fromString(requestUri)
        server["SCRIPT_NAME"] = PhpValue.PhpString.fromString(scriptName)
        server["PHP_SELF"] = PhpValue.PhpString.fromString(scriptName)
        server["SCRIPT_FILENAME"] = PhpValue.PhpString.fromString(scriptFilename)
        server["DOCUMENT_ROOT"] = PhpValue.PhpString.fromString(documentRoot)
        server["QUERY_STRING"] = PhpValue.PhpString.fromString(queryString)
        server["SERVER_PROTOCOL"] = PhpValue.PhpString.fromString(protocol)
        server["SERVER_ADDR"] = PhpValue.PhpString.fromString(serverAddress)
        server["SERVER_PORT"] = PhpValue.PhpString.fromString(serverPort.toString())
        server["REMOTE_ADDR"] = PhpValue.PhpString.fromString(remoteAddress)

        var cookieHeader: String? = null
        var contentType: String? = null
        for ((k, v) in headers) {
            val upperKey = k.uppercase().replace('-', '_')
            when (upperKey) {
                "CONTENT_TYPE" -> {
                    contentType = v
                    server["CONTENT_TYPE"] = PhpValue.PhpString.fromString(v)
                }
                "CONTENT_LENGTH" -> server["CONTENT_LENGTH"] = PhpValue.PhpString.fromString(v)
                "COOKIE" -> {
                    cookieHeader = v
                    server["HTTP_COOKIE"] = PhpValue.PhpString.fromString(v)
                }
                else -> {
                    val serverKey = if (upperKey.startsWith("HTTP_")) upperKey else "HTTP_$upperKey"
                    server[serverKey] = PhpValue.PhpString.fromString(v)
                }
            }
        }
        for ((k, v) in extraServerParams) {
            if (k.equals("CONTENT_TYPE", ignoreCase = true)) contentType = v
            if (k.equals("HTTP_COOKIE", ignoreCase = true) && cookieHeader == null) cookieHeader = v
            server[k] = PhpValue.PhpString.fromString(v)
        }

        val getMap = parseQueryParams(queryString)
        val (postMap, filesMap) = parsePostParams(contentType, bodyBytes)
        val cookiesMap = parseCookies(cookieHeader)

        return Superglobals(
            env = env,
            server = server,
            get = getMap,
            post = postMap,
            files = filesMap,
            cookie = cookiesMap
        )
    }

    fun executePhpRequest(
        compiler: KphpCompiler,
        scriptFilename: String,
        source: String? = null,
        superglobals: Superglobals,
        phpInputBytes: ByteArray = ByteArray(0),
        iniOverrides: Map<String, String> = emptyMap(),
        fileLoader: PhpFileLoader? = null,
        useIncrementalCache: Boolean = true
    ): HttpExecutionResponse {
        val stderrBuffer = StringBuilder()
        val stdoutChunks = StringBuilder()
        val cwd = KNodePath.dirname(scriptFilename).ifEmpty { "." }
        val ctx = PhpContext(
            engine = compiler.engine,
            cwd = cwd,
            root = cwd,
            superglobals = superglobals,
            iniOverrides = iniOverrides,
            hasServerResponseHandler = true,
            stdoutSink = { chunk -> stdoutChunks.append(chunk) },
            stderrSink = { errChunk -> stderrBuffer.append(errChunk) }
        )
        ctx.phpInputBytes = phpInputBytes

        var exitCode = 0
        var isNoop = false
        try {
            val opts = compiler.options.copy(
                fileLoader = fileLoader ?: compiler.options.fileLoader
            )
            if (useIncrementalCache && !scriptFilename.startsWith("<")) {
                val effectiveLoader = fileLoader ?: opts.fileLoader
                val compiled = compiler.compileFile(
                    entryFilePath = scriptFilename,
                    fileLoader = effectiveLoader,
                    contextTemplate = ctx,
                    overrideOptions = opts
                )
                isNoop = compiled.isNoop
                compiled.execute(ctx)
            } else {
                val resolvedSrc = source ?: loadFileText(scriptFilename, fileLoader) ?: ""
                val compiled = compiler.compileSource(
                    source = resolvedSrc,
                    filePath = scriptFilename,
                    contextTemplate = ctx,
                    overrideOptions = opts
                )
                isNoop = compiled.isNoop
                try {
                    compiled.execute(ctx)
                } finally {
                    compiled.close()
                }
            }
        } catch (exit: PhpExitSignal) {
            exitCode = exit.exitCode
        } catch (t: PhpThrowable) {
            stderrBuffer.appendLine("Uncaught ${t.phpClassName}: ${t.getPhpMessage()} in ${t.phpFile}:${t.phpLine}")
            if (ctx.response.statusCode == 200) ctx.response.statusCode = 500
            exitCode = 255
        } catch (t: Throwable) {
            stderrBuffer.appendLine("Fatal error: ${t.message ?: t::class.simpleName}")
            if (ctx.response.statusCode == 200) ctx.response.statusCode = 500
            exitCode = 255
        } finally {
            ctx.close()
        }

        val status = ctx.response.statusCode
        val statusMsg = reasonPhrase(status)
        val headers = ctx.response.headers.toList()
        val bodyBytes = (if (stdoutChunks.isNotEmpty()) stdoutChunks.toString() else ctx.outputText).encodeToByteArray()

        return HttpExecutionResponse(
            statusCode = status,
            statusMessage = statusMsg,
            headers = headers,
            body = bodyBytes,
            stderr = stderrBuffer.toString(),
            exitCode = exitCode,
            isNoop = isNoop
        )
    }

    fun loadFileText(path: String, fileLoader: PhpFileLoader?): String? {
        if (fileLoader != null) {
            val loaded = fileLoader.load(path)
            if (loaded != null) return loaded
        }
        val normalized = PhpFileLoader.canonicalizePath(path)
        return when {
            KNodeFs.existsSync(normalized) -> KNodeFs.readTextFileSync(normalized, KNodeBufferEncoding.UTF8)
            KNodeFs.existsSync(path) -> KNodeFs.readTextFileSync(path, KNodeBufferEncoding.UTF8)
            else -> null
        }
    }

    fun fileExists(path: String, fileLoader: PhpFileLoader?): Boolean {
        if (fileLoader != null && fileLoader.load(path) != null) return true
        val normalized = PhpFileLoader.canonicalizePath(path)
        return KNodeFs.existsSync(normalized) || KNodeFs.existsSync(path)
    }

    fun splitRequestTarget(rawUrl: String): Pair<String, String> {
        val qIdx = rawUrl.indexOf('?')
        return if (qIdx >= 0) {
            rawUrl.substring(0, qIdx).ifEmpty { "/" } to rawUrl.substring(qIdx + 1)
        } else {
            rawUrl.ifEmpty { "/" } to ""
        }
    }

    fun reasonPhrase(statusCode: Int): String = when (statusCode) {
        200 -> "OK"
        201 -> "Created"
        204 -> "No Content"
        301 -> "Moved Permanently"
        302 -> "Found"
        304 -> "Not Modified"
        400 -> "Bad Request"
        401 -> "Unauthorized"
        403 -> "Forbidden"
        404 -> "Not Found"
        405 -> "Method Not Allowed"
        500 -> "Internal Server Error"
        502 -> "Bad Gateway"
        503 -> "Service Unavailable"
        else -> "OK"
    }

    fun guessMimeType(path: String): String {
        val ext = path.substringAfterLast('.', "").lowercase()
        return when (ext) {
            "html", "htm" -> "text/html; charset=UTF-8"
            "css" -> "text/css; charset=UTF-8"
            "js", "mjs" -> "application/javascript; charset=UTF-8"
            "json" -> "application/json; charset=UTF-8"
            "xml" -> "application/xml; charset=UTF-8"
            "txt", "log", "md" -> "text/plain; charset=UTF-8"
            "svg" -> "image/svg+xml"
            "png" -> "image/png"
            "jpg", "jpeg" -> "image/jpeg"
            "gif" -> "image/gif"
            "webp" -> "image/webp"
            "ico" -> "image/x-icon"
            "wasm" -> "application/wasm"
            "pdf" -> "application/pdf"
            else -> "application/octet-stream"
        }
    }

    private fun extractBoundary(contentType: String): String? {
        for (part in contentType.split(';')) {
            val trimmed = part.trim()
            if (trimmed.startsWith("boundary=", ignoreCase = true)) {
                return trimmed.substringAfter('=').trim().trim('"')
            }
        }
        return null
    }

    private fun parseMultipart(
        bodyBytes: ByteArray,
        boundary: String,
        post: MutableMap<String, PhpValue>,
        files: MutableMap<String, PhpValue>
    ) {
        val raw = bodyBytes.decodeToString()
        val delim = "--$boundary"
        val segments = raw.split(delim)
        for (seg in segments) {
            if (seg.isEmpty() || seg.startsWith("--")) continue
            val headerEnd = seg.indexOf("\r\n\r\n")
            val sepLen = if (headerEnd >= 0) 4 else 2
            val idx = if (headerEnd >= 0) headerEnd else seg.indexOf("\n\n")
            if (idx < 0) continue
            val headerBlock = seg.substring(0, idx)
            var valueStr = seg.substring(idx + sepLen)
            if (valueStr.endsWith("\r\n")) valueStr = valueStr.dropLast(2)
            else if (valueStr.endsWith("\n")) valueStr = valueStr.dropLast(1)

            var fieldName: String? = null
            var fileName: String? = null
            var partType = "application/octet-stream"
            for (line in headerBlock.lines()) {
                if (line.startsWith("Content-Disposition:", ignoreCase = true)) {
                    fieldName = extractQuotedAttr(line, "name")
                    fileName = extractQuotedAttr(line, "filename")
                } else if (line.startsWith("Content-Type:", ignoreCase = true)) {
                    partType = line.substringAfter(':').trim()
                }
            }
            val name = fieldName ?: continue
            if (fileName != null) {
                val fileEntry = PhpValue.PhpArray()
                fileEntry["name"] = PhpValue.PhpString.fromString(fileName)
                fileEntry["type"] = PhpValue.PhpString.fromString(partType)
                fileEntry["size"] = PhpValue.PhpInt(valueStr.encodeToByteArray().size.toLong())
                fileEntry["tmp_name"] = PhpValue.PhpString.EMPTY
                fileEntry["error"] = PhpValue.PhpInt(0L)
                files[name] = fileEntry
            } else {
                post[name] = PhpValue.PhpString.fromString(valueStr)
            }
        }
    }

    private fun extractQuotedAttr(headerLine: String, attr: String): String? {
        val marker = "$attr=\""
        val start = headerLine.indexOf(marker, ignoreCase = true)
        if (start < 0) return null
        val valStart = start + marker.length
        val end = headerLine.indexOf('"', valStart)
        return if (end >= valStart) headerLine.substring(valStart, end) else null
    }

    private fun hexDigit(ch: Char): Int = when (ch) {
        in '0'..'9' -> ch.code - '0'.code
        in 'a'..'f' -> ch.code - 'a'.code + 10
        in 'A'..'F' -> ch.code - 'A'.code + 10
        else -> -1
    }
}

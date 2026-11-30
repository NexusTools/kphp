package com.nexustools.kphp.runtime

import com.nexustools.knode.runtime.KNodeProcess

/**
 * Container for PHP request superglobals (`$_SERVER`, `$_GET`, `$_POST`, `$_FILES`,
 * `$_COOKIE`, `$_SESSION`, `$_ENV`, `$_REQUEST`). Arrays are materialized lazily on first access.
 */
class Superglobals(
    env: Map<String, String> = KNodeProcess.env,
    server: Map<String, PhpValue> = emptyMap(),
    get: Map<String, PhpValue> = emptyMap(),
    post: Map<String, PhpValue> = emptyMap(),
    files: Map<String, PhpValue> = emptyMap(),
    cookie: Map<String, String> = emptyMap(),
    session: Map<String, PhpValue> = emptyMap(),
    request: Map<String, PhpValue> = emptyMap(),
    private val phpVersion: String = PhpEngine.VERSION
) {
    private val rawEnv: Map<String, String> = env
    private val rawServer: Map<String, PhpValue> = server
    private val rawGet: Map<String, PhpValue> = get
    private val rawPost: Map<String, PhpValue> = post
    private val rawFiles: Map<String, PhpValue> = files
    private val rawCookie: Map<String, String> = cookie
    private val rawSession: Map<String, PhpValue> = session
    private val rawRequest: Map<String, PhpValue> = request
    val envArray: PhpValue.PhpArray by lazy(LazyThreadSafetyMode.NONE) {
        PhpValue.PhpArray(rawEnv.size).apply {
            for ((k, v) in rawEnv) {
                set(k, PhpValue.PhpString.fromString(v))
            }
        }
    }

    val serverArray: PhpValue.PhpArray by lazy(LazyThreadSafetyMode.NONE) {
        PhpValue.PhpArray(18 + rawServer.size).apply {
            set("PHP_SELF", PhpValue.PhpString.fromString("/index.php"))
            set("SCRIPT_NAME", PhpValue.PhpString.fromString("/index.php"))
            set("SCRIPT_FILENAME", PhpValue.PhpString.fromString("/var/www/html/index.php"))
            set("REQUEST_METHOD", PhpValue.PhpString.fromString("GET"))
            set("QUERY_STRING", PhpValue.PhpString.EMPTY)
            set("REQUEST_URI", PhpValue.PhpString.fromString("/"))
            set("SERVER_NAME", PhpValue.PhpString.fromString("localhost"))
            set("SERVER_ADDR", PhpValue.PhpString.fromString("127.0.0.1"))
            set("SERVER_PORT", PhpValue.PhpString.fromString("80"))
            set("REMOTE_ADDR", PhpValue.PhpString.fromString("127.0.0.1"))
            set("DOCUMENT_ROOT", PhpValue.PhpString.fromString("/var/www/html"))
            set("SERVER_SOFTWARE", PhpValue.PhpString.fromString("KPHP/$phpVersion"))
            set("SERVER_PROTOCOL", PhpValue.PhpString.fromString("HTTP/1.1"))
            set("GATEWAY_INTERFACE", PhpValue.PhpString.fromString("CGI/1.1"))
            set("HTTP_HOST", PhpValue.PhpString.fromString("localhost"))
            set("HTTP_USER_AGENT", PhpValue.PhpString.fromString("KPHP Engine"))
            set("HTTP_ACCEPT", PhpValue.PhpString.fromString("*/*"))
            for ((k, v) in rawServer) set(k, v)
        }
    }

    val getArray: PhpValue.PhpArray by lazy(LazyThreadSafetyMode.NONE) {
        PhpValue.PhpArray(rawGet.size).apply {
            for ((k, v) in rawGet) set(k, v)
        }
    }

    val postArray: PhpValue.PhpArray by lazy(LazyThreadSafetyMode.NONE) {
        PhpValue.PhpArray(rawPost.size).apply {
            for ((k, v) in rawPost) set(k, v)
        }
    }

    val filesArray: PhpValue.PhpArray by lazy(LazyThreadSafetyMode.NONE) {
        PhpValue.PhpArray(rawFiles.size).apply {
            for ((k, v) in rawFiles) set(k, v)
        }
    }

    val cookieArray: PhpValue.PhpArray by lazy(LazyThreadSafetyMode.NONE) {
        PhpValue.PhpArray(rawCookie.size).apply {
            for ((k, v) in rawCookie) {
                set(k, PhpValue.PhpString.fromString(decodeQueryComponent(v)))
            }
        }
    }

    val sessionArray: PhpValue.PhpArray by lazy(LazyThreadSafetyMode.NONE) {
        PhpValue.PhpArray(rawSession.size).apply {
            for ((k, v) in rawSession) set(k, v)
        }
    }

    val requestArray: PhpValue.PhpArray by lazy(LazyThreadSafetyMode.NONE) {
        PhpValue.PhpArray(rawGet.size + rawPost.size + rawCookie.size + rawRequest.size).apply {
            for ((k, v) in getArray.entriesList()) set(k, v)
            for ((k, v) in postArray.entriesList()) set(k, v)
            for ((k, v) in cookieArray.entriesList()) set(k, v)
            for ((k, v) in rawRequest) set(k, v)
        }
    }

    fun hasArgv(): Boolean = rawServer.containsKey("argv")

    fun rawArgv(): PhpValue? = rawServer["argv"]

    companion object {
        private fun decodeQueryComponent(raw: String): String {
            val plusToSpace = raw.replace('+', ' ')
            val out = ArrayList<Byte>(plusToSpace.length)
            var i = 0
            while (i < plusToSpace.length) {
                if (plusToSpace[i] == '%' && i + 2 < plusToSpace.length) {
                    val hi = hexDigit(plusToSpace[i + 1])
                    val lo = hexDigit(plusToSpace[i + 2])
                    if (hi >= 0 && lo >= 0) {
                        out.add(((hi shl 4) or lo).toByte())
                        i += 3
                        continue
                    }
                }
                for (b in plusToSpace[i].toString().encodeToByteArray()) out.add(b)
                i++
            }
            return out.toByteArray().decodeToString()
        }

        private fun hexDigit(ch: Char): Int = when (ch) {
            in '0'..'9' -> ch.code - '0'.code
            in 'a'..'f' -> ch.code - 'a'.code + 10
            in 'A'..'F' -> ch.code - 'A'.code + 10
            else -> -1
        }
    }
}

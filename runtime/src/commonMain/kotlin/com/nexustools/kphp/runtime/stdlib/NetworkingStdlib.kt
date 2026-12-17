package com.nexustools.kphp.runtime.stdlib

import com.nexustools.knode.model.KNodeDnsLookupOptions
import com.nexustools.knode.modules.dns.KNodeDns
import com.nexustools.knode.modules.os.KNodeOs
import com.nexustools.kphp.runtime.KphpAsyncBridge
import com.nexustools.kphp.runtime.PhpContext
import com.nexustools.kphp.runtime.PhpEngine
import com.nexustools.kphp.runtime.PhpError
import com.nexustools.kphp.runtime.PhpExitSignal
import com.nexustools.kphp.runtime.PhpFunction
import com.nexustools.kphp.runtime.PhpResponse
import com.nexustools.kphp.runtime.PhpValue
import com.nexustools.kphp.runtime.PhpValueError
import kotlin.coroutines.cancellation.CancellationException

/**
 * PHP 8.5 networking, DNS, URL parsing/encoding, and HTTP response header stdlib
 * backed by `KNodeOs`, `KNodeDns`, and [PhpResponse].
 */
object NetworkingStdlib {
    private val WHITESPACE_REGEX = Regex("\\s+")
    private val SCHEME_REGEX = Regex("^([A-Za-z][A-Za-z0-9+.-]*):")

    const val PHP_URL_SCHEME: Int = 0
    const val PHP_URL_HOST: Int = 1
    const val PHP_URL_PORT: Int = 2
    const val PHP_URL_USER: Int = 3
    const val PHP_URL_PASS: Int = 4
    const val PHP_URL_PATH: Int = 5
    const val PHP_URL_QUERY: Int = 6
    const val PHP_URL_FRAGMENT: Int = 7

    const val PHP_QUERY_RFC1738: Int = 1
    const val PHP_QUERY_RFC3986: Int = 2

    val functions: List<PhpFunction> = listOf(
        PhpFunction("gethostname") { _, _ ->
            PhpValue.PhpString.fromString(KNodeOs.hostname())
        },
        PhpFunction("gethostbyname") { ctx, args ->
            val hostname = (args.getOrNull(0)?.get() ?: PhpValue.PhpNull).toPhpString(ctx)
            if (hostname.isEmpty()) return@PhpFunction PhpValue.PhpString.EMPTY
            val resolved = try {
                KphpAsyncBridge.awaitPromise(
                    KNodeDns.lookup(hostname, KNodeDnsLookupOptions(family = 4))
                ).firstOrNull()?.address
            } catch (t: Throwable) {
                if (t is CancellationException || t is Error || t is PhpExitSignal) throw t
                null
            }
            PhpValue.PhpString.fromString(resolved ?: hostname)
        },
        PhpFunction("gethostbyaddr") { ctx, args ->
            val ip = (args.getOrNull(0)?.get() ?: PhpValue.PhpNull).toPhpString(ctx)
            if (ip.isEmpty()) return@PhpFunction PhpValue.PhpBool.FALSE
            val host = try {
                KphpAsyncBridge.awaitPromise(KNodeDns.reverse(ip)).firstOrNull()
            } catch (t: Throwable) {
                if (t is CancellationException || t is Error || t is PhpExitSignal) throw t
                null
            }
            if (host != null) PhpValue.PhpString.fromString(host) else PhpValue.PhpBool.FALSE
        },
        PhpFunction("ip2long") { ctx, args ->
            val ip = (args.getOrNull(0)?.get() ?: PhpValue.PhpNull).toPhpString(ctx)
            val parts = ip.split('.')
            if (parts.size != 4) return@PhpFunction PhpValue.PhpBool.FALSE
            var result = 0L
            for (part in parts) {
                if (part.isEmpty()) return@PhpFunction PhpValue.PhpBool.FALSE
                val n = part.toLongOrNull() ?: return@PhpFunction PhpValue.PhpBool.FALSE
                if (n < 0L || n > 255L) return@PhpFunction PhpValue.PhpBool.FALSE
                result = (result shl 8) or n
            }
            PhpValue.PhpInt(result)
        },
        PhpFunction("long2ip") { _, args ->
            val num = (args.getOrNull(0)?.get() ?: PhpValue.PhpInt(0L)).toPhpInt()
            val unsigned = num and 0xFFFFFFFFL
            val ip = "${(unsigned ushr 24) and 0xFF}.${(unsigned ushr 16) and 0xFF}.${(unsigned ushr 8) and 0xFF}.${unsigned and 0xFF}"
            PhpValue.PhpString.fromString(ip)
        },
        PhpFunction("parse_url") { ctx, args ->
            val urlStr = (args.getOrNull(0)?.get() ?: PhpValue.PhpNull).toPhpString(ctx)
            val componentArg = args.getOrNull(1)?.get()
            val component = componentArg?.takeIf { it !is PhpValue.PhpNull }?.toPhpInt()?.toInt() ?: -1
            parseUrlImpl(urlStr, component)
        },
        PhpFunction("urlencode") { ctx, args ->
            val s = (args.getOrNull(0)?.get() ?: PhpValue.PhpNull).toPhpString(ctx)
            PhpValue.PhpString.fromString(encodeUrl(s, raw = false))
        },
        PhpFunction("rawurlencode") { ctx, args ->
            val s = (args.getOrNull(0)?.get() ?: PhpValue.PhpNull).toPhpString(ctx)
            PhpValue.PhpString.fromString(encodeUrl(s, raw = true))
        },
        PhpFunction("urldecode") { ctx, args ->
            val s = (args.getOrNull(0)?.get() ?: PhpValue.PhpNull).toPhpString(ctx)
            PhpValue.PhpString.fromBytes(decodeUrlBytes(s, plusAsSpace = true))
        },
        PhpFunction("rawurldecode") { ctx, args ->
            val s = (args.getOrNull(0)?.get() ?: PhpValue.PhpNull).toPhpString(ctx)
            PhpValue.PhpString.fromBytes(decodeUrlBytes(s, plusAsSpace = false))
        },
        PhpFunction("http_build_query") { ctx, args ->
            val data = args.getOrNull(0)?.get() ?: return@PhpFunction PhpValue.PhpString.EMPTY
            val numericPrefix = args.getOrNull(1)?.get()?.takeIf { it !is PhpValue.PhpNull }?.toPhpString(ctx) ?: ""
            val argSep = args.getOrNull(2)?.get()?.takeIf { it !is PhpValue.PhpNull }?.toPhpString(ctx) ?: "&"
            val encType = args.getOrNull(3)?.get()?.toPhpInt()?.toInt() ?: PHP_QUERY_RFC1738
            val raw = encType == PHP_QUERY_RFC3986
            val pairs = mutableListOf<String>()
            buildQueryPairs(ctx, data, "", numericPrefix, raw, pairs)
            PhpValue.PhpString.fromString(pairs.joinToString(argSep))
        },
        PhpFunction("header") { ctx, args ->
            val headerStr = (args.getOrNull(0)?.get() ?: PhpValue.PhpNull).toPhpString(ctx)
            val replace = args.getOrNull(1)?.get()?.isTruthy() ?: true
            val code = args.getOrNull(2)?.get()?.takeIf { it !is PhpValue.PhpNull }?.toPhpInt()?.toInt()
            if (headerStr.isEmpty()) return@PhpFunction PhpValue.PhpNull
            for (i in 0 until headerStr.length) {
                val ch = headerStr[i]
                if (ch == '\r' || ch == '\n' || ch == '\u0000') {
                    throw PhpValueError("Header may not contain CR, LF, or NUL bytes")
                }
            }
            if (ctx.response.headersSent) {
                ctx.triggerError("Cannot modify header information - headers already sent", PhpError.E_WARNING)
                return@PhpFunction PhpValue.PhpNull
            }
            val colon = headerStr.indexOf(':')
            if (colon >= 0) {
                val name = headerStr.substring(0, colon).trim()
                val value = headerStr.substring(colon + 1).trim()
                ctx.response.setHeader(name, value, replace)
            } else if (headerStr.uppercase().startsWith("HTTP/")) {
                val parts = headerStr.split(WHITESPACE_REGEX)
                if (parts.size >= 2) {
                    parts[1].toIntOrNull()?.let { ctx.response.statusCode = it }
                }
            }
            if (code != null && code > 0) {
                ctx.response.statusCode = code
            }
            PhpValue.PhpNull
        },
        PhpFunction("header_remove") { ctx, args ->
            val name = args.getOrNull(0)?.get()?.takeIf { it !is PhpValue.PhpNull }?.toPhpString(ctx)
            if (ctx.response.headersSent) {
                ctx.triggerError("Cannot modify header information - headers already sent", PhpError.E_WARNING)
                return@PhpFunction PhpValue.PhpNull
            }
            ctx.response.removeHeader(name)
            PhpValue.PhpNull
        },
        PhpFunction("headers_list") { ctx, _ ->
            PhpValue.PhpArray().apply {
                for (h in ctx.response.getHeadersList()) {
                    append(PhpValue.PhpString.fromString(h))
                }
            }
        },
        PhpFunction("headers_sent") { ctx, args ->
            args.getOrNull(0)?.set(PhpValue.PhpString.fromString(ctx.response.headersSentFile))
            args.getOrNull(1)?.set(PhpValue.PhpInt(ctx.response.headersSentLine.toLong()))
            PhpValue.PhpBool.of(ctx.response.headersSent)
        },
        PhpFunction("http_response_code") { ctx, args ->
            val codeArg = args.getOrNull(0)?.get()
            if (codeArg == null || codeArg is PhpValue.PhpNull) {
                PhpValue.PhpInt(ctx.response.statusCode.toLong())
            } else {
                val prev = ctx.response.statusCode
                ctx.response.statusCode = codeArg.toPhpInt().toInt()
                PhpValue.PhpInt(prev.toLong())
            }
        },
        PhpFunction("setcookie") { ctx, args ->
            setCookieImpl(ctx, args, raw = false)
        },
        PhpFunction("setrawcookie") { ctx, args ->
            setCookieImpl(ctx, args, raw = true)
        }
    )

    fun register(engine: PhpEngine) {
        engine.registerConstant("PHP_URL_SCHEME", PhpValue.PhpInt(PHP_URL_SCHEME.toLong()))
        engine.registerConstant("PHP_URL_HOST", PhpValue.PhpInt(PHP_URL_HOST.toLong()))
        engine.registerConstant("PHP_URL_PORT", PhpValue.PhpInt(PHP_URL_PORT.toLong()))
        engine.registerConstant("PHP_URL_USER", PhpValue.PhpInt(PHP_URL_USER.toLong()))
        engine.registerConstant("PHP_URL_PASS", PhpValue.PhpInt(PHP_URL_PASS.toLong()))
        engine.registerConstant("PHP_URL_PATH", PhpValue.PhpInt(PHP_URL_PATH.toLong()))
        engine.registerConstant("PHP_URL_QUERY", PhpValue.PhpInt(PHP_URL_QUERY.toLong()))
        engine.registerConstant("PHP_URL_FRAGMENT", PhpValue.PhpInt(PHP_URL_FRAGMENT.toLong()))
        engine.registerConstant("PHP_QUERY_RFC1738", PhpValue.PhpInt(PHP_QUERY_RFC1738.toLong()))
        engine.registerConstant("PHP_QUERY_RFC3986", PhpValue.PhpInt(PHP_QUERY_RFC3986.toLong()))
        engine.registerFunctions(functions)
    }

    private fun setCookieImpl(ctx: PhpContext, args: List<com.nexustools.kphp.runtime.PhpReference>, raw: Boolean): PhpValue.PhpBool {
        if (ctx.response.headersSent) {
            ctx.triggerError("Cannot modify header information - headers already sent", PhpError.E_WARNING)
            return PhpValue.PhpBool.FALSE
        }
        val name = (args.getOrNull(0)?.get() ?: PhpValue.PhpNull).toPhpString(ctx)
        val value = (args.getOrNull(1)?.get() ?: PhpValue.PhpString.EMPTY).toPhpString(ctx)
        val arg2 = args.getOrNull(2)?.get()
        if (arg2 is PhpValue.PhpArray) {
            val expires = arg2["expires"]?.toPhpInt() ?: 0L
            val path = arg2["path"]?.toPhpString(ctx) ?: ""
            val domain = arg2["domain"]?.toPhpString(ctx) ?: ""
            val secure = arg2["secure"]?.isTruthy() == true
            val httponly = arg2["httponly"]?.isTruthy() == true
            val samesite = arg2["samesite"]?.toPhpString(ctx) ?: ""
            ctx.response.setCookie(name, value, expires, path, domain, secure, httponly, raw, samesite)
        } else {
            val expires = arg2?.toPhpInt() ?: 0L
            val path = args.getOrNull(3)?.get()?.toPhpString(ctx) ?: ""
            val domain = args.getOrNull(4)?.get()?.toPhpString(ctx) ?: ""
            val secure = args.getOrNull(5)?.get()?.isTruthy() == true
            val httponly = args.getOrNull(6)?.get()?.isTruthy() == true
            ctx.response.setCookie(name, value, expires, path, domain, secure, httponly, raw)
        }
        return PhpValue.PhpBool.TRUE
    }

    private fun parseUrlImpl(raw: String, component: Int): PhpValue {
        if (raw.isEmpty()) {
            return if (component < 0) PhpValue.PhpArray.assocOf("path" to PhpValue.PhpString.EMPTY) else if (component == PHP_URL_PATH) PhpValue.PhpString.EMPTY else PhpValue.PhpNull
        }
        var rest = raw
        var fragment: String? = null
        val hashIdx = rest.indexOf('#')
        if (hashIdx >= 0) {
            fragment = rest.substring(hashIdx + 1)
            rest = rest.substring(0, hashIdx)
        }
        var query: String? = null
        val queryIdx = rest.indexOf('?')
        if (queryIdx >= 0) {
            query = rest.substring(queryIdx + 1)
            rest = rest.substring(0, queryIdx)
        }
        var scheme: String? = null
        val schemeMatch = SCHEME_REGEX.find(rest)
        if (schemeMatch != null) {
            scheme = schemeMatch.groupValues[1]
            rest = rest.substring(schemeMatch.value.length)
        }
        var user: String? = null
        var pass: String? = null
        var host: String? = null
        var port: Int? = null
        if (rest.startsWith("//")) {
            rest = rest.substring(2)
            val slashIdx = rest.indexOf('/')
            val authority = if (slashIdx >= 0) {
                val a = rest.substring(0, slashIdx)
                rest = rest.substring(slashIdx)
                a
            } else {
                val a = rest
                rest = ""
                a
            }
            val atIdx = authority.lastIndexOf('@')
            val hostPort = if (atIdx >= 0) {
                val userInfo = authority.substring(0, atIdx)
                val colonIdx = userInfo.indexOf(':')
                if (colonIdx >= 0) {
                    user = userInfo.substring(0, colonIdx)
                    pass = userInfo.substring(colonIdx + 1)
                } else {
                    user = userInfo
                }
                authority.substring(atIdx + 1)
            } else {
                authority
            }
            if (hostPort.startsWith("[")) {
                val close = hostPort.indexOf(']')
                if (close < 0) return PhpValue.PhpBool.FALSE
                host = hostPort.substring(0, close + 1)
                if (close + 1 < hostPort.length && hostPort[close + 1] == ':') {
                    port = hostPort.substring(close + 2).toIntOrNull() ?: return PhpValue.PhpBool.FALSE
                }
            } else {
                val colonIdx = hostPort.lastIndexOf(':')
                if (colonIdx >= 0) {
                    host = hostPort.substring(0, colonIdx)
                    val pStr = hostPort.substring(colonIdx + 1)
                    if (pStr.isNotEmpty()) {
                        port = pStr.toIntOrNull() ?: return PhpValue.PhpBool.FALSE
                    }
                } else {
                    host = hostPort
                }
            }
        }
        val path = rest.ifEmpty { null }

        if (component >= 0) {
            return when (component) {
                PHP_URL_SCHEME -> scheme?.let { PhpValue.PhpString.fromString(it) } ?: PhpValue.PhpNull
                PHP_URL_HOST -> host?.let { PhpValue.PhpString.fromString(it) } ?: PhpValue.PhpNull
                PHP_URL_PORT -> port?.let { PhpValue.PhpInt(it.toLong()) } ?: PhpValue.PhpNull
                PHP_URL_USER -> user?.let { PhpValue.PhpString.fromString(it) } ?: PhpValue.PhpNull
                PHP_URL_PASS -> pass?.let { PhpValue.PhpString.fromString(it) } ?: PhpValue.PhpNull
                PHP_URL_PATH -> path?.let { PhpValue.PhpString.fromString(it) } ?: PhpValue.PhpNull
                PHP_URL_QUERY -> query?.let { PhpValue.PhpString.fromString(it) } ?: PhpValue.PhpNull
                PHP_URL_FRAGMENT -> fragment?.let { PhpValue.PhpString.fromString(it) } ?: PhpValue.PhpNull
                else -> PhpValue.PhpBool.FALSE
            }
        }
        val arr = PhpValue.PhpArray()
        if (scheme != null) arr["scheme"] = PhpValue.PhpString.fromString(scheme)
        if (host != null) arr["host"] = PhpValue.PhpString.fromString(host)
        if (port != null) arr["port"] = PhpValue.PhpInt(port.toLong())
        if (user != null) arr["user"] = PhpValue.PhpString.fromString(user)
        if (pass != null) arr["pass"] = PhpValue.PhpString.fromString(pass)
        if (path != null) arr["path"] = PhpValue.PhpString.fromString(path)
        if (query != null) arr["query"] = PhpValue.PhpString.fromString(query)
        if (fragment != null) arr["fragment"] = PhpValue.PhpString.fromString(fragment)
        return arr
    }

    private fun buildQueryPairs(
        ctx: PhpContext,
        value: PhpValue,
        prefix: String,
        numericPrefix: String,
        raw: Boolean,
        out: MutableList<String>
    ) {
        val entries: List<Pair<String, PhpValue>> = when (value) {
            is PhpValue.PhpArray -> value.entriesList().map { (k, v) -> k.toString() to v }
            is PhpValue.PhpObject -> value.publicPropertyEntries()
            else -> return
        }
        for ((k, v) in entries) {
            val fullKey = if (prefix.isNotEmpty()) {
                "$prefix[$k]"
            } else if (numericPrefix.isNotEmpty() && k.toLongOrNull() != null) {
                "$numericPrefix$k"
            } else {
                k
            }
            when (v) {
                is PhpValue.PhpArray,
                is PhpValue.PhpObject -> buildQueryPairs(ctx, v, fullKey, numericPrefix, raw, out)
                PhpValue.PhpNull -> Unit
                is PhpValue.PhpBool -> out.add("${encodeUrl(fullKey, raw)}=${if (v.value) "1" else "0"}")
                else -> out.add("${encodeUrl(fullKey, raw)}=${encodeUrl(v.toPhpString(ctx), raw)}")
            }
        }
    }

    private fun encodeUrl(input: String, raw: Boolean): String {
        val bytes = input.encodeToByteArray()
        val sb = StringBuilder(bytes.size)
        for (b in bytes) {
            val code = b.toInt() and 0xFF
            val ch = code.toChar()
            when {
                (ch in 'A'..'Z') || (ch in 'a'..'z') || (ch in '0'..'9') || ch == '-' || ch == '_' || ch == '.' -> sb.append(ch)
                ch == '~' && raw -> sb.append('~')
                ch == ' ' && !raw -> sb.append('+')
                else -> {
                    sb.append('%')
                    sb.append(HEX_UPPER[code ushr 4])
                    sb.append(HEX_UPPER[code and 0x0F])
                }
            }
        }
        return sb.toString()
    }

    private fun decodeUrlBytes(input: String, plusAsSpace: Boolean): ByteArray {
        val out = ArrayList<Byte>(input.length)
        var i = 0
        while (i < input.length) {
            val ch = input[i]
            if (ch == '+' && plusAsSpace) {
                out.add(' '.code.toByte())
                i++
            } else if (ch == '%' && i + 2 < input.length) {
                val hi = hexDigit(input[i + 1])
                val lo = hexDigit(input[i + 2])
                if (hi >= 0 && lo >= 0) {
                    out.add(((hi shl 4) or lo).toByte())
                    i += 3
                    continue
                }
                out.add('%'.code.toByte())
                i++
            } else {
                for (b in ch.toString().encodeToByteArray()) out.add(b)
                i++
            }
        }
        return out.toByteArray()
    }

    private fun hexDigit(ch: Char): Int = when (ch) {
        in '0'..'9' -> ch.code - '0'.code
        in 'a'..'f' -> ch.code - 'a'.code + 10
        in 'A'..'F' -> ch.code - 'A'.code + 10
        else -> -1
    }

    private const val HEX_UPPER = "0123456789ABCDEF"
}

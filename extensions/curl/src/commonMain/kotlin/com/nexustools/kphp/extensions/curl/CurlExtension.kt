package com.nexustools.kphp.extensions.curl

import com.nexustools.knode.buffer.KNodeBuffer
import com.nexustools.knode.buffer.KNodeBufferEncoding
import com.nexustools.knode.events.KNodeAbortController
import com.nexustools.knode.loop.KNodeEventLoop
import com.nexustools.knode.model.KNodeHttpRequestOptions
import com.nexustools.knode.model.KNodeHttpsRequestOptions
import com.nexustools.knode.model.KNodeTlsConnectOptions
import com.nexustools.knode.modules.http.KNodeHttp
import com.nexustools.knode.modules.https.KNodeHttps
import com.nexustools.knode.modules.os.KNodeOs
import com.nexustools.knode.modules.url.URL
import com.nexustools.knode.modules.zlib.KNodeZlib
import com.nexustools.knode.promise.KNodePromise
import com.nexustools.kphp.abi.KphpAbiValue
import com.nexustools.kphp.abi.KphpExtensionDescriptor
import com.nexustools.kphp.abi.KphpExtensionProvider
import com.nexustools.kphp.abi.KphpExtensionRegistrar
import com.nexustools.kphp.runtime.KphpAsyncBridge
import com.nexustools.kphp.runtime.PhpClassMeta
import com.nexustools.kphp.runtime.PhpContext
import com.nexustools.kphp.runtime.PhpEngine
import com.nexustools.kphp.runtime.PhpExitSignal
import com.nexustools.kphp.runtime.PhpExtension
import com.nexustools.kphp.runtime.PhpFunction
import com.nexustools.kphp.runtime.PhpLiteralCell
import com.nexustools.kphp.runtime.PhpParameterMeta
import com.nexustools.kphp.runtime.PhpValue
import kotlin.coroutines.cancellation.CancellationException

/**
 * PHP `curl` extension backed by `knode:modules:{fetch,http,https,net,tls,url,zlib}`.
 */
class CurlExtension : PhpExtension(), KphpExtensionProvider {
    override val name: String = "curl"

    override val descriptor: KphpExtensionDescriptor = KphpExtensionDescriptor(
        name = "curl",
        version = PhpEngine.VERSION,
        description = "HTTP/HTTPS client extension backed by KNodeFetch and KNodeHttp"
    )

    companion object {
        const val CURLOPT_URL = 10002
        const val CURLOPT_RETURNTRANSFER = 19913
        const val CURLOPT_HEADER = 42
        const val CURLOPT_NOBODY = 44
        const val CURLOPT_POST = 47
        const val CURLOPT_POSTFIELDS = 10015
        const val CURLOPT_CUSTOMREQUEST = 10036
        const val CURLOPT_HTTPHEADER = 10023
        const val CURLOPT_FOLLOWLOCATION = 52
        const val CURLOPT_MAXREDIRS = 68
        const val CURLOPT_TIMEOUT = 13
        const val CURLOPT_TIMEOUT_MS = 155
        const val CURLOPT_CONNECTTIMEOUT = 78
        const val CURLOPT_CONNECTTIMEOUT_MS = 156
        const val CURLOPT_USERAGENT = 10018
        const val CURLOPT_REFERER = 10016
        const val CURLOPT_COOKIE = 10022
        const val CURLOPT_COOKIEJAR = 10082
        const val CURLOPT_COOKIEFILE = 10031
        const val CURLOPT_SSL_VERIFYPEER = 64
        const val CURLOPT_SSL_VERIFYHOST = 81
        const val CURLOPT_ENCODING = 10102
        const val CURLOPT_HTTPAUTH = 107
        const val CURLOPT_USERPWD = 10005
        const val CURLOPT_HEADERFUNCTION = 20079
        const val CURLOPT_WRITEFUNCTION = 20011
        const val CURLOPT_VERBOSE = 41

        const val CURLINFO_EFFECTIVE_URL = 1048577
        const val CURLINFO_HTTP_CODE = 2097154
        const val CURLINFO_RESPONSE_CODE = 2097154
        const val CURLINFO_HEADER_SIZE = 2097163
        const val CURLINFO_TOTAL_TIME = 3145731
        const val CURLINFO_SIZE_DOWNLOAD = 3145736
        const val CURLINFO_CONTENT_TYPE = 1048594
        const val CURLINFO_REDIRECT_COUNT = 2097172

        const val CURLE_OK = 0
        const val CURLE_UNSUPPORTED_PROTOCOL = 1
        const val CURLE_URL_MALFORMAT = 3
        const val CURLE_COULDNT_RESOLVE_HOST = 6
        const val CURLE_COULDNT_CONNECT = 7
        const val CURLE_OPERATION_TIMEDOUT = 28
        const val CURLE_TOO_MANY_REDIRECTS = 47

        const val CURLM_OK = 0
        const val CURLMSG_DONE = 1
        const val CURL_VERSION_SSL = 4
        const val CURLAUTH_BASIC = 1
    }

    override fun register(registrar: KphpExtensionRegistrar) {
        registrar.registerExtensionMetadata(descriptor)
        val engine = registrar.runtimeEngineHandle as? PhpEngine
        if (engine != null) {
            engine.registerExtension(this)
            return
        }
        val initEngine = PhpEngine()
        try {
            onInit(initEngine)
        } finally {
            initEngine.close()
        }
        for ((k, v) in constants) {
            when (v) {
                PhpValue.PhpNull -> registrar.registerConstantNull(k)
                is PhpValue.PhpBool -> registrar.registerConstantBool(k, v.value)
                is PhpValue.PhpInt -> registrar.registerConstantInt(k, v.value)
                is PhpValue.PhpFloat -> registrar.registerConstantFloat(k, v.value)
                is PhpValue.PhpString -> {
                    val b = v.asBytes()
                    if (b.any { it == 0.toByte() } || !KphpAbiValue.isValidUtf8(b)) registrar.registerConstantBytes(k, b)
                    else registrar.registerConstantString(k, v.asUtf8String())
                }
                else -> registrar.registerConstantString(k, v.toPhpString())
            }
        }
        var fallbackEngine: PhpEngine? = null
        var fallbackCtx: PhpContext? = null
        registrar.registerShutdownHook {
            fallbackCtx?.close()
            fallbackCtx = null
            fallbackEngine?.close()
            fallbackEngine = null
        }
        for ((_, fn) in functions) {
            registrar.registerFunction(fn.name, fn.astOptimizer) { callCtx, abiArgs ->
                val activeCtx = (callCtx.runtimeContextHandle as? PhpContext) ?: run {
                    val eng = fallbackEngine ?: PhpEngine().also {
                        it.registerExtension(this)
                        fallbackEngine = it
                    }
                    fallbackCtx ?: eng.createContext().also { fallbackCtx = it }
                }
                val refs = abiArgs.map { arg ->
                    val pv = when (arg) {
                        KphpAbiValue.Null -> PhpValue.PhpNull
                        is KphpAbiValue.Bool -> PhpValue.PhpBool.of(arg.value)
                        is KphpAbiValue.IntVal -> PhpValue.PhpInt(arg.value)
                        is KphpAbiValue.FloatVal -> PhpValue.PhpFloat(arg.value)
                        is KphpAbiValue.Str -> PhpValue.PhpString.fromString(arg.value)
                        is KphpAbiValue.Bytes -> PhpValue.PhpString.fromBytes(arg.value)
                    }
                    PhpLiteralCell(pv)
                }
                when (val res = fn.invoke(activeCtx, refs)) {
                    PhpValue.PhpNull -> KphpAbiValue.Null
                    is PhpValue.PhpBool -> KphpAbiValue.Bool(res.value)
                    is PhpValue.PhpInt -> KphpAbiValue.IntVal(res.value)
                    is PhpValue.PhpFloat -> KphpAbiValue.FloatVal(res.value)
                    is PhpValue.PhpString -> {
                        val b = res.asBytes()
                        if (b.any { it == 0.toByte() } || !KphpAbiValue.isValidUtf8(b)) KphpAbiValue.Bytes(b) else KphpAbiValue.Str(res.asUtf8String())
                    }
                    else -> KphpAbiValue.Str(res.toPhpString(activeCtx))
                }
            }
        }
    }

    override fun onInit(engine: PhpEngine) {
        registerConstant("CURLOPT_URL", PhpValue.PhpInt(CURLOPT_URL.toLong()))
        registerConstant("CURLOPT_RETURNTRANSFER", PhpValue.PhpInt(CURLOPT_RETURNTRANSFER.toLong()))
        registerConstant("CURLOPT_HEADER", PhpValue.PhpInt(CURLOPT_HEADER.toLong()))
        registerConstant("CURLOPT_NOBODY", PhpValue.PhpInt(CURLOPT_NOBODY.toLong()))
        registerConstant("CURLOPT_POST", PhpValue.PhpInt(CURLOPT_POST.toLong()))
        registerConstant("CURLOPT_POSTFIELDS", PhpValue.PhpInt(CURLOPT_POSTFIELDS.toLong()))
        registerConstant("CURLOPT_CUSTOMREQUEST", PhpValue.PhpInt(CURLOPT_CUSTOMREQUEST.toLong()))
        registerConstant("CURLOPT_HTTPHEADER", PhpValue.PhpInt(CURLOPT_HTTPHEADER.toLong()))
        registerConstant("CURLOPT_FOLLOWLOCATION", PhpValue.PhpInt(CURLOPT_FOLLOWLOCATION.toLong()))
        registerConstant("CURLOPT_MAXREDIRS", PhpValue.PhpInt(CURLOPT_MAXREDIRS.toLong()))
        registerConstant("CURLOPT_TIMEOUT", PhpValue.PhpInt(CURLOPT_TIMEOUT.toLong()))
        registerConstant("CURLOPT_TIMEOUT_MS", PhpValue.PhpInt(CURLOPT_TIMEOUT_MS.toLong()))
        registerConstant("CURLOPT_CONNECTTIMEOUT", PhpValue.PhpInt(CURLOPT_CONNECTTIMEOUT.toLong()))
        registerConstant("CURLOPT_CONNECTTIMEOUT_MS", PhpValue.PhpInt(CURLOPT_CONNECTTIMEOUT_MS.toLong()))
        registerConstant("CURLOPT_USERAGENT", PhpValue.PhpInt(CURLOPT_USERAGENT.toLong()))
        registerConstant("CURLOPT_REFERER", PhpValue.PhpInt(CURLOPT_REFERER.toLong()))
        registerConstant("CURLOPT_COOKIE", PhpValue.PhpInt(CURLOPT_COOKIE.toLong()))
        registerConstant("CURLOPT_COOKIEJAR", PhpValue.PhpInt(CURLOPT_COOKIEJAR.toLong()))
        registerConstant("CURLOPT_COOKIEFILE", PhpValue.PhpInt(CURLOPT_COOKIEFILE.toLong()))
        registerConstant("CURLOPT_SSL_VERIFYPEER", PhpValue.PhpInt(CURLOPT_SSL_VERIFYPEER.toLong()))
        registerConstant("CURLOPT_SSL_VERIFYHOST", PhpValue.PhpInt(CURLOPT_SSL_VERIFYHOST.toLong()))
        registerConstant("CURLOPT_ENCODING", PhpValue.PhpInt(CURLOPT_ENCODING.toLong()))
        registerConstant("CURLOPT_HTTPAUTH", PhpValue.PhpInt(CURLOPT_HTTPAUTH.toLong()))
        registerConstant("CURLOPT_USERPWD", PhpValue.PhpInt(CURLOPT_USERPWD.toLong()))
        registerConstant("CURLOPT_HEADERFUNCTION", PhpValue.PhpInt(CURLOPT_HEADERFUNCTION.toLong()))
        registerConstant("CURLOPT_WRITEFUNCTION", PhpValue.PhpInt(CURLOPT_WRITEFUNCTION.toLong()))
        registerConstant("CURLOPT_VERBOSE", PhpValue.PhpInt(CURLOPT_VERBOSE.toLong()))

        registerConstant("CURLINFO_EFFECTIVE_URL", PhpValue.PhpInt(CURLINFO_EFFECTIVE_URL.toLong()))
        registerConstant("CURLINFO_HTTP_CODE", PhpValue.PhpInt(CURLINFO_HTTP_CODE.toLong()))
        registerConstant("CURLINFO_RESPONSE_CODE", PhpValue.PhpInt(CURLINFO_RESPONSE_CODE.toLong()))
        registerConstant("CURLINFO_HEADER_SIZE", PhpValue.PhpInt(CURLINFO_HEADER_SIZE.toLong()))
        registerConstant("CURLINFO_TOTAL_TIME", PhpValue.PhpInt(CURLINFO_TOTAL_TIME.toLong()))
        registerConstant("CURLINFO_SIZE_DOWNLOAD", PhpValue.PhpInt(CURLINFO_SIZE_DOWNLOAD.toLong()))
        registerConstant("CURLINFO_CONTENT_TYPE", PhpValue.PhpInt(CURLINFO_CONTENT_TYPE.toLong()))
        registerConstant("CURLINFO_REDIRECT_COUNT", PhpValue.PhpInt(CURLINFO_REDIRECT_COUNT.toLong()))

        registerConstant("CURLE_OK", PhpValue.PhpInt(CURLE_OK.toLong()))
        registerConstant("CURLE_UNSUPPORTED_PROTOCOL", PhpValue.PhpInt(CURLE_UNSUPPORTED_PROTOCOL.toLong()))
        registerConstant("CURLE_URL_MALFORMAT", PhpValue.PhpInt(CURLE_URL_MALFORMAT.toLong()))
        registerConstant("CURLE_COULDNT_RESOLVE_HOST", PhpValue.PhpInt(CURLE_COULDNT_RESOLVE_HOST.toLong()))
        registerConstant("CURLE_COULDNT_CONNECT", PhpValue.PhpInt(CURLE_COULDNT_CONNECT.toLong()))
        registerConstant("CURLE_OPERATION_TIMEDOUT", PhpValue.PhpInt(CURLE_OPERATION_TIMEDOUT.toLong()))
        registerConstant("CURLE_TOO_MANY_REDIRECTS", PhpValue.PhpInt(CURLE_TOO_MANY_REDIRECTS.toLong()))

        registerConstant("CURLM_OK", PhpValue.PhpInt(CURLM_OK.toLong()))
        registerConstant("CURLMSG_DONE", PhpValue.PhpInt(CURLMSG_DONE.toLong()))
        registerConstant("CURL_VERSION_SSL", PhpValue.PhpInt(CURL_VERSION_SSL.toLong()))
        registerConstant("CURLAUTH_BASIC", PhpValue.PhpInt(CURLAUTH_BASIC.toLong()))

        val handleMeta = PhpClassMeta("CurlHandle")
        val multiMeta = PhpClassMeta("CurlMultiHandle")
        registerClass(handleMeta)
        registerClass(multiMeta)

        registerFunction("curl_version", PhpFunction("curl_version") { _, _ ->
            PhpValue.PhpArray.assocOf(
                "version_number" to PhpValue.PhpInt(0x080500L),
                "age" to PhpValue.PhpInt(10L),
                "features" to PhpValue.PhpInt(CURL_VERSION_SSL.toLong()),
                "ssl_version_number" to PhpValue.PhpInt(0L),
                "version" to PhpValue.PhpString.fromString("8.5.0-knode"),
                "host" to PhpValue.PhpString.fromString("${KNodeOs.arch()}-${KNodeOs.platform()}"),
                "ssl_version" to PhpValue.PhpString.fromString("KNodeTLS"),
                "libz_version" to PhpValue.PhpString.fromString("KNodeZlib"),
                "protocols" to PhpValue.PhpArray.listOf(
                    PhpValue.PhpString.fromString("http"),
                    PhpValue.PhpString.fromString("https")
                )
            )
        })

        registerFunction("curl_init", PhpFunction("curl_init") { ctx, args ->
            val state = CurlHandleState()
            val urlArg = args.getOrNull(0)?.get()
            if (urlArg != null && urlArg !is PhpValue.PhpNull) {
                val rawUrl = urlArg.toPhpString(ctx)
                if (hasUnsafeControlChars(rawUrl)) {
                    state.lastErrno = CURLE_URL_MALFORMAT
                    state.lastError = "URL contains illegal control characters"
                } else {
                    state.url = rawUrl
                    state.options[CURLOPT_URL] = PhpValue.PhpString.fromString(state.url)
                }
            }
            val obj = PhpValue.PhpObject(handleMeta, ctx)
            obj.nativeData = state
            ctx.registerCleanup { state.closed = true }
            obj
        })

        registerFunction("curl_setopt", PhpFunction("curl_setopt") { ctx, args ->
            val state = extractHandle(args.getOrNull(0)?.get()) ?: return@PhpFunction PhpValue.PhpBool.FALSE
            val option = args.getOrNull(1)?.get()?.toPhpInt()?.toInt() ?: return@PhpFunction PhpValue.PhpBool.FALSE
            val value = args.getOrNull(2)?.get() ?: PhpValue.PhpNull
            PhpValue.PhpBool.of(applyOption(ctx, state, option, value))
        })

        registerFunction("curl_setopt_array", PhpFunction("curl_setopt_array") { ctx, args ->
            val state = extractHandle(args.getOrNull(0)?.get()) ?: return@PhpFunction PhpValue.PhpBool.FALSE
            val opts = args.getOrNull(1)?.get() as? PhpValue.PhpArray ?: return@PhpFunction PhpValue.PhpBool.FALSE
            for ((k, v) in opts.entriesList()) {
                val opt = when (k) {
                    is PhpValue.PhpArray.IntKey -> k.value.toInt()
                    is PhpValue.PhpArray.StrKey -> k.value.toIntOrNull() ?: continue
                }
                if (!applyOption(ctx, state, opt, v)) return@PhpFunction PhpValue.PhpBool.FALSE
            }
            PhpValue.PhpBool.TRUE
        })

        registerFunction("curl_exec", PhpFunction("curl_exec") { ctx, args ->
            val state = extractHandle(args.getOrNull(0)?.get()) ?: return@PhpFunction PhpValue.PhpBool.FALSE
            executeCurl(ctx, state)
        })

        registerFunction("curl_getinfo", PhpFunction("curl_getinfo") { _, args ->
            val state = extractHandle(args.getOrNull(0)?.get()) ?: return@PhpFunction PhpValue.PhpBool.FALSE
            val optArg = args.getOrNull(1)?.get()
            if (optArg == null || optArg is PhpValue.PhpNull) {
                PhpValue.PhpArray.assocOf(
                    "url" to PhpValue.PhpString.fromString(state.lastEffectiveUrl),
                    "content_type" to (state.lastContentType?.let { PhpValue.PhpString.fromString(it) } ?: PhpValue.PhpNull),
                    "http_code" to PhpValue.PhpInt(state.lastStatusCode.toLong()),
                    "header_size" to PhpValue.PhpInt(state.lastHeaderSize.toLong()),
                    "total_time" to PhpValue.PhpFloat(state.lastTotalTimeSec),
                    "size_download" to PhpValue.PhpInt(state.lastDownloadSize),
                    "redirect_count" to PhpValue.PhpInt(state.lastRedirectCount.toLong())
                )
            } else {
                when (optArg.toPhpInt().toInt()) {
                    CURLINFO_EFFECTIVE_URL -> PhpValue.PhpString.fromString(state.lastEffectiveUrl)
                    CURLINFO_HTTP_CODE -> PhpValue.PhpInt(state.lastStatusCode.toLong())
                    CURLINFO_HEADER_SIZE -> PhpValue.PhpInt(state.lastHeaderSize.toLong())
                    CURLINFO_TOTAL_TIME -> PhpValue.PhpFloat(state.lastTotalTimeSec)
                    CURLINFO_SIZE_DOWNLOAD -> PhpValue.PhpInt(state.lastDownloadSize)
                    CURLINFO_CONTENT_TYPE -> state.lastContentType?.let { PhpValue.PhpString.fromString(it) } ?: PhpValue.PhpNull
                    CURLINFO_REDIRECT_COUNT -> PhpValue.PhpInt(state.lastRedirectCount.toLong())
                    else -> PhpValue.PhpBool.FALSE
                }
            }
        })

        registerFunction("curl_errno", PhpFunction("curl_errno") { _, args ->
            val state = extractHandle(args.getOrNull(0)?.get()) ?: return@PhpFunction PhpValue.PhpInt(0L)
            PhpValue.PhpInt(state.lastErrno.toLong())
        })

        registerFunction("curl_error", PhpFunction("curl_error") { _, args ->
            val state = extractHandle(args.getOrNull(0)?.get()) ?: return@PhpFunction PhpValue.PhpString.EMPTY
            PhpValue.PhpString.fromString(state.lastError)
        })

        registerFunction("curl_strerror", PhpFunction("curl_strerror") { _, args ->
            val code = args.getOrNull(0)?.get()?.toPhpInt()?.toInt() ?: 0
            val msg = when (code) {
                CURLE_OK -> "No error"
                CURLE_UNSUPPORTED_PROTOCOL -> "Unsupported protocol"
                CURLE_URL_MALFORMAT -> "URL using bad/illegal format or missing URL"
                CURLE_COULDNT_RESOLVE_HOST -> "Couldn't resolve host name"
                CURLE_COULDNT_CONNECT -> "Couldn't connect to server"
                CURLE_OPERATION_TIMEDOUT -> "Timeout was reached"
                CURLE_TOO_MANY_REDIRECTS -> "Number of redirects hit maximum amount"
                else -> "cURL error $code"
            }
            PhpValue.PhpString.fromString(msg)
        })

        registerFunction("curl_reset", PhpFunction("curl_reset") { _, args ->
            extractHandle(args.getOrNull(0)?.get())?.reset()
            PhpValue.PhpNull
        })

        registerFunction("curl_copy_handle", PhpFunction("curl_copy_handle") { ctx, args ->
            val src = extractHandle(args.getOrNull(0)?.get()) ?: return@PhpFunction PhpValue.PhpBool.FALSE
            val copy = CurlHandleState().apply { copyFrom(src) }
            val obj = PhpValue.PhpObject(handleMeta, ctx)
            obj.nativeData = copy
            obj
        })

        registerFunction("curl_close", PhpFunction("curl_close") { _, args ->
            extractHandle(args.getOrNull(0)?.get())?.closed = true
            PhpValue.PhpNull
        })

        registerFunction("curl_multi_init", PhpFunction("curl_multi_init") { ctx, _ ->
            val obj = PhpValue.PhpObject(multiMeta, ctx)
            obj.nativeData = CurlMultiState()
            obj
        })

        registerFunction("curl_multi_add_handle", PhpFunction("curl_multi_add_handle") { _, args ->
            val mh = extractMulti(args.getOrNull(0)?.get()) ?: return@PhpFunction PhpValue.PhpInt(-1L)
            val chObj = args.getOrNull(1)?.get() as? PhpValue.PhpObject ?: return@PhpFunction PhpValue.PhpInt(-1L)
            if (chObj.nativeData !is CurlHandleState) return@PhpFunction PhpValue.PhpInt(-1L)
            if (chObj !in mh.handles) {
                mh.handles.add(chObj)
            }
            PhpValue.PhpInt(CURLM_OK.toLong())
        })

        registerFunction("curl_multi_remove_handle", PhpFunction("curl_multi_remove_handle") { _, args ->
            val mh = extractMulti(args.getOrNull(0)?.get()) ?: return@PhpFunction PhpValue.PhpInt(-1L)
            val chObj = args.getOrNull(1)?.get() as? PhpValue.PhpObject ?: return@PhpFunction PhpValue.PhpInt(-1L)
            mh.handles.remove(chObj)
            PhpValue.PhpInt(CURLM_OK.toLong())
        })

        registerFunction(
            "curl_multi_exec",
            PhpFunction(
                name = "curl_multi_exec",
                parameters = listOf(
                    PhpParameterMeta("multi_handle", 0),
                    PhpParameterMeta("still_running", 1, byRef = true)
                )
            ) { ctx, args ->
                val mh = extractMulti(args.getOrNull(0)?.get()) ?: return@PhpFunction PhpValue.PhpInt(-1L)
                val stillRef = args.getOrNull(1)
                if (mh.handles.isEmpty()) {
                    mh.runningCount = 0
                    stillRef?.set(PhpValue.PhpInt(0L))
                    return@PhpFunction PhpValue.PhpInt(CURLM_OK.toLong())
                }
                val promises = mh.handles.map { chObj ->
                    val state = chObj.nativeData as CurlHandleState
                    executeCurlAsync(ctx, state).then { bytes ->
                        state.lastResponseContent = bytes
                        mh.completedQueue.addLast(CurlMultiState.CompletedMessage(chObj, state.lastErrno))
                        bytes
                    }
                }
                val allPromise = KNodePromise.all(promises)
                try {
                    KphpAsyncBridge.awaitPromise(allPromise, 60_000L)
                } catch (t: Throwable) {
                    if (t is CancellationException || t is Error || t is PhpExitSignal) throw t
                }
                mh.runningCount = 0
                stillRef?.set(PhpValue.PhpInt(0L))
                PhpValue.PhpInt(CURLM_OK.toLong())
            }
        )

        registerFunction("curl_multi_select", PhpFunction("curl_multi_select") { _, _ ->
            PhpValue.PhpInt(0L)
        })

        registerFunction("curl_multi_getcontent", PhpFunction("curl_multi_getcontent") { _, args ->
            val state = extractHandle(args.getOrNull(0)?.get()) ?: return@PhpFunction PhpValue.PhpNull
            val bytes = state.lastResponseContent ?: return@PhpFunction PhpValue.PhpNull
            if (state.returnTransfer) PhpValue.PhpString.fromBytes(bytes) else PhpValue.PhpNull
        })

        registerFunction(
            "curl_multi_info_read",
            PhpFunction(
                name = "curl_multi_info_read",
                parameters = listOf(
                    PhpParameterMeta("multi_handle", 0),
                    PhpParameterMeta("queued_messages", 1, isOptional = true, hasDefault = true, defaultValue = PhpValue.PhpNull, byRef = true)
                )
            ) { _, args ->
                val mh = extractMulti(args.getOrNull(0)?.get()) ?: return@PhpFunction PhpValue.PhpBool.FALSE
                val msg = mh.completedQueue.removeFirstOrNull() ?: return@PhpFunction PhpValue.PhpBool.FALSE
                args.getOrNull(1)?.set(PhpValue.PhpInt(mh.completedQueue.size.toLong()))
                PhpValue.PhpArray.assocOf(
                    "msg" to PhpValue.PhpInt(CURLMSG_DONE.toLong()),
                    "result" to PhpValue.PhpInt(msg.resultCode.toLong()),
                    "handle" to msg.handleObj
                )
            }
        )

        registerFunction("curl_multi_close", PhpFunction("curl_multi_close") { _, args ->
            val mh = extractMulti(args.getOrNull(0)?.get()) ?: return@PhpFunction PhpValue.PhpNull
            mh.handles.clear()
            mh.completedQueue.clear()
            PhpValue.PhpNull
        })
    }

    private fun extractHandle(v: PhpValue?): CurlHandleState? =
        (v as? PhpValue.PhpObject)?.nativeData as? CurlHandleState

    private fun extractMulti(v: PhpValue?): CurlMultiState? =
        (v as? PhpValue.PhpObject)?.nativeData as? CurlMultiState

    private fun hasUnsafeControlChars(value: String): Boolean =
        value.any { it == '\r' || it == '\n' || it == '\u0000' }

    private fun isAllowedHttpUrl(url: String): Boolean {
        if (url.isBlank() || hasUnsafeControlChars(url)) return false
        return try {
            val parsed = URL(url)
            parsed.protocol.equals("http:", ignoreCase = true) ||
                parsed.protocol.equals("https:", ignoreCase = true)
        } catch (t: Throwable) {
            if (t is CancellationException || t is Error || t is PhpExitSignal) throw t
            false
        }
    }

    private fun applyOption(ctx: PhpContext, state: CurlHandleState, option: Int, value: PhpValue): Boolean {
        when (option) {
            CURLOPT_URL -> {
                val u = value.toPhpString(ctx)
                if (hasUnsafeControlChars(u)) {
                    state.lastErrno = CURLE_URL_MALFORMAT
                    state.lastError = "URL contains illegal control characters"
                    return false
                }
                state.url = u
            }
            CURLOPT_RETURNTRANSFER -> state.returnTransfer = value.isTruthy()
            CURLOPT_HEADER -> state.includeHeader = value.isTruthy()
            CURLOPT_NOBODY -> state.nobody = value.isTruthy()
            CURLOPT_POST -> state.isPost = value.isTruthy()
            CURLOPT_POSTFIELDS -> {
                state.postFields = when (value) {
                    is PhpValue.PhpArray -> ctx.callFunction("http_build_query", listOf(PhpLiteralCell(value))).toPhpBytes()
                    PhpValue.PhpNull -> null
                    else -> value.toPhpBytes()
                }
            }
            CURLOPT_CUSTOMREQUEST -> {
                val req = value.takeIf { it !is PhpValue.PhpNull }?.toPhpString(ctx)
                if (req != null && hasUnsafeControlChars(req)) return false
                state.customRequest = req
            }
            CURLOPT_HTTPHEADER -> {
                val parsed = mutableListOf<String>()
                if (value is PhpValue.PhpArray) {
                    for (h in value.values()) {
                        val line = h.toPhpString(ctx)
                        if (hasUnsafeControlChars(line)) return false
                        parsed.add(line)
                    }
                }
                state.requestHeaders.clear()
                state.requestHeaders.addAll(parsed)
            }
            CURLOPT_FOLLOWLOCATION -> state.followLocation = value.isTruthy()
            CURLOPT_MAXREDIRS -> state.maxRedirs = value.toPhpInt().toInt().coerceAtLeast(0)
            CURLOPT_TIMEOUT -> state.timeoutMs = (value.toPhpInt() * 1000L).coerceAtLeast(0L)
            CURLOPT_TIMEOUT_MS -> state.timeoutMs = value.toPhpInt().coerceAtLeast(0L)
            CURLOPT_CONNECTTIMEOUT -> state.connectTimeoutMs = (value.toPhpInt() * 1000L).coerceAtLeast(0L)
            CURLOPT_CONNECTTIMEOUT_MS -> state.connectTimeoutMs = value.toPhpInt().coerceAtLeast(0L)
            CURLOPT_USERAGENT -> {
                val ua = value.toPhpString(ctx)
                if (hasUnsafeControlChars(ua)) return false
                state.userAgent = ua
            }
            CURLOPT_REFERER -> {
                val ref = value.toPhpString(ctx)
                if (hasUnsafeControlChars(ref)) return false
                state.referer = ref
            }
            CURLOPT_COOKIE -> {
                val cookie = value.toPhpString(ctx)
                if (hasUnsafeControlChars(cookie)) return false
                state.cookieHeader = cookie
            }
            CURLOPT_USERPWD -> {
                val pwd = value.toPhpString(ctx)
                if (hasUnsafeControlChars(pwd)) return false
                state.userPwd = pwd
            }
            CURLOPT_SSL_VERIFYPEER -> state.sslVerifyPeer = value.isTruthy()
            CURLOPT_SSL_VERIFYHOST -> {
                state.sslVerifyHost = when (value) {
                    is PhpValue.PhpBool -> if (value.value) 2 else 0
                    else -> value.toPhpInt().toInt()
                }
            }
            CURLOPT_ENCODING -> {
                val enc = value.toPhpString(ctx)
                if (hasUnsafeControlChars(enc)) return false
                state.encoding = enc
            }
            CURLOPT_HEADERFUNCTION -> state.headerFunction = value
            CURLOPT_WRITEFUNCTION -> state.writeFunction = value
        }
        state.options[option] = value
        return true
    }

    private fun executeCurl(ctx: PhpContext, state: CurlHandleState): PhpValue {
        if (state.closed || state.url.isBlank()) {
            state.lastErrno = CURLE_URL_MALFORMAT
            state.lastError = "No URL set!"
            return PhpValue.PhpBool.FALSE
        }
        val outerTimeoutMs = if (state.timeoutMs > 0L) state.timeoutMs + 1_000L else 0L
        val bytes = try {
            KphpAsyncBridge.awaitPromise(executeCurlAsync(ctx, state), outerTimeoutMs)
        } catch (t: Throwable) {
            if (t is CancellationException || t is Error || t is PhpExitSignal) throw t
            if (state.lastErrno == CURLE_OK) {
                state.lastErrno = CURLE_COULDNT_CONNECT
                state.lastError = t.message ?: "Request failed"
            }
            return PhpValue.PhpBool.FALSE
        }
        if (bytes == null) return PhpValue.PhpBool.FALSE
        state.lastResponseContent = bytes
        return if (state.returnTransfer) {
            PhpValue.PhpString.fromBytes(bytes)
        } else {
            ctx.echo(PhpValue.PhpString.fromBytes(bytes))
            PhpValue.PhpBool.TRUE
        }
    }

    private fun executeCurlAsync(ctx: PhpContext, state: CurlHandleState): KNodePromise<ByteArray?> {
        val loop = KNodeEventLoop.current()
        val startNanos = loop.hook.monotonicNanos()
        state.lastErrno = CURLE_OK
        state.lastError = ""
        state.lastRedirectCount = 0

        if (!isAllowedHttpUrl(state.url)) {
            state.lastErrno = if (hasUnsafeControlChars(state.url)) CURLE_URL_MALFORMAT else CURLE_UNSUPPORTED_PROTOCOL
            state.lastError = "Unsupported or malformed URL '${state.url}'"
            return KNodePromise.resolve(null, loop)
        }

        val initialMethod = when {
            state.customRequest != null -> state.customRequest!!.uppercase()
            state.nobody -> "HEAD"
            state.isPost || state.postFields != null -> "POST"
            else -> "GET"
        }

        val controller = KNodeAbortController()
        val timer = if (state.timeoutMs > 0L) {
            loop.setTimeout(state.timeoutMs) {
                state.lastErrno = CURLE_OPERATION_TIMEDOUT
                state.lastError = "Operation timed out after ${state.timeoutMs} ms"
                controller.abort(RuntimeException(state.lastError))
            }.also { it.unref() }
        } else null

        fun performHop(
            currentUrl: String,
            method: String,
            bodyBytes: ByteArray?,
            redirectsLeft: Int,
            redirectCount: Int
        ): KNodePromise<ByteArray?> {
            if (!isAllowedHttpUrl(currentUrl)) {
                state.lastErrno = if (hasUnsafeControlChars(currentUrl)) CURLE_URL_MALFORMAT else CURLE_UNSUPPORTED_PROTOCOL
                state.lastError = "Unsupported or malformed redirect URL '$currentUrl'"
                return KNodePromise.resolve(null, loop)
            }
            val parsedTarget = URL(currentUrl)
            val isHttps = parsedTarget.protocol.equals("https:", ignoreCase = true)
            val targetHost = parsedTarget.hostname.trim('[', ']')
            val headersMap = buildRequestHeaders(state, bodyBytes, method)
            val bodyBuf = if (bodyBytes != null && method != "GET" && method != "HEAD") KNodeBuffer.wrap(bodyBytes) else null
            val httpOpts = KNodeHttpRequestOptions(
                method = method,
                headers = headersMap,
                timeoutMs = if (state.timeoutMs > 0L) state.timeoutMs else null,
                signal = controller.signal
            )
            val hopResolvers = KNodePromise.withResolvers<ByteArray?>(loop)
            var hopSettled = false
            var responseStarted = false
            val connectTimer = if (state.connectTimeoutMs > 0L) {
                loop.setTimeout(state.connectTimeoutMs) {
                    if (!responseStarted && !hopSettled) {
                        state.lastErrno = CURLE_OPERATION_TIMEDOUT
                        state.lastError = "Connection timed out after ${state.connectTimeoutMs} ms"
                        controller.abort(RuntimeException(state.lastError))
                    }
                }.also { it.unref() }
            } else null

            val req = if (isHttps) {
                val verifyPeer = state.sslVerifyPeer
                val verifyHost = state.sslVerifyHost != 0
                val tlsOpts = KNodeTlsConnectOptions(
                    port = parsedTarget.port.toIntOrNull() ?: 443,
                    host = targetHost,
                    servername = if (verifyHost) targetHost else "",
                    rejectUnauthorized = verifyPeer,
                    timeoutMs = state.connectTimeoutMs
                )
                KNodeHttps.request(currentUrl, KNodeHttpsRequestOptions(http = httpOpts, tls = tlsOpts))
            } else {
                KNodeHttp.request(currentUrl, httpOpts)
            }

            req.onResponse { incoming ->
                responseStarted = true
                connectTimer?.cancel()
                if (hopSettled) return@onResponse

                val setCookieRaw = incoming.headers["set-cookie"]
                if (setCookieRaw != null) {
                    val firstPair = setCookieRaw.substringBefore(';').trim()
                    val eq = firstPair.indexOf('=')
                    if (eq > 0) {
                        state.cookies[firstPair.substring(0, eq).trim()] = firstPair.substring(eq + 1).trim()
                    }
                }

                val code = incoming.statusCode ?: 200
                val location = incoming.headers["location"]
                val isRedirect = code in setOf(301, 302, 303, 307, 308) && !location.isNullOrBlank()
                if (isRedirect && state.followLocation) {
                    hopSettled = true
                    incoming.resume()
                    if (redirectsLeft <= 0) {
                        state.lastErrno = CURLE_TOO_MANY_REDIRECTS
                        state.lastError = "Maximum ($redirectCount) redirects followed"
                        hopResolvers.resolve(null)
                        return@onResponse
                    }
                    val nextUrl = try {
                        URL(location!!, currentUrl).href
                    } catch (t: Throwable) {
                        if (t is CancellationException || t is Error || t is PhpExitSignal) throw t
                        state.lastErrno = CURLE_URL_MALFORMAT
                        state.lastError = "Invalid redirect URL '$location'"
                        hopResolvers.resolve(null)
                        return@onResponse
                    }
                    if (!isAllowedHttpUrl(nextUrl)) {
                        state.lastErrno = if (hasUnsafeControlChars(nextUrl)) CURLE_URL_MALFORMAT else CURLE_UNSUPPORTED_PROTOCOL
                        state.lastError = "Blocked redirect to unsupported URL '$nextUrl'"
                        hopResolvers.resolve(null)
                        return@onResponse
                    }
                    val nextMethod = if ((code == 301 || code == 302 || code == 303) && method == "POST") "GET" else method
                    val nextBody = if (nextMethod == "GET" || nextMethod == "HEAD") null else bodyBytes
                    performHop(nextUrl, nextMethod, nextBody, redirectsLeft - 1, redirectCount + 1).then(
                        onFulfilled = { resBytes -> hopResolvers.resolve(resBytes) },
                        onRejected = { err -> hopResolvers.reject(err) }
                    )
                    return@onResponse
                }

                val bodyPromise = if (method == "HEAD") {
                    incoming.resume()
                    KNodePromise.resolve(KNodeBuffer.alloc(0), loop)
                } else {
                    incoming.readAll()
                }
                bodyPromise.then(
                    onFulfilled = { bodyBuffer ->
                        if (hopSettled) return@then Unit
                        hopSettled = true
                        val rawBytes = if (state.nobody || method == "HEAD") ByteArray(0) else bodyBuffer.toByteArray()
                        val bodyOut = decodeContentEncoding(rawBytes, incoming.headers["content-encoding"])
                        val statusLine = "HTTP/1.1 $code ${incoming.statusMessage ?: ""}\r\n"
                        val hdrBlock = buildString {
                            append(statusLine)
                            for ((hk, hv) in incoming.headers) {
                                append(hk).append(": ").append(hv).append("\r\n")
                            }
                            append("\r\n")
                        }
                        val hdrBytes = hdrBlock.encodeToByteArray()

                        state.lastStatusCode = code
                        state.lastEffectiveUrl = currentUrl
                        state.lastContentType = incoming.headers["content-type"]
                        state.lastHeaderSize = hdrBytes.size
                        state.lastDownloadSize = bodyOut.size.toLong()
                        state.lastRedirectCount = redirectCount
                        state.lastTotalTimeSec = (loop.hook.monotonicNanos() - startNanos) / 1_000_000_000.0

                        state.headerFunction?.let { hdrCb ->
                            val lines = hdrBlock.split("\r\n").filter { it.isNotEmpty() }.map { "$it\r\n" }
                            for (line in lines) {
                                ctx.callCallable(hdrCb, listOf(PhpLiteralCell(PhpValue.PhpNull), PhpLiteralCell(PhpValue.PhpString.fromString(line))))
                            }
                        }

                        state.writeFunction?.let { writeCb ->
                            ctx.callCallable(writeCb, listOf(PhpLiteralCell(PhpValue.PhpNull), PhpLiteralCell(PhpValue.PhpString.fromBytes(bodyOut))))
                        }

                        hopResolvers.resolve(if (state.includeHeader) hdrBytes + bodyOut else bodyOut)
                    },
                    onRejected = { err ->
                        if (!hopSettled) {
                            hopSettled = true
                            hopResolvers.reject(err)
                        }
                    }
                )
            }
            req.onError { err ->
                connectTimer?.cancel()
                if (!hopSettled) {
                    hopSettled = true
                    hopResolvers.reject(err)
                }
            }
            req.onTimeout {
                connectTimer?.cancel()
                if (!hopSettled) {
                    hopSettled = true
                    state.lastErrno = CURLE_OPERATION_TIMEDOUT
                    state.lastError = "Operation timed out"
                    hopResolvers.reject(RuntimeException(state.lastError))
                }
            }
            val endPromise = if (bodyBuf != null && bodyBuf.length > 0) req.end(bodyBuf) else req.end()
            endPromise.then(onFulfilled = {}, onRejected = { err ->
                connectTimer?.cancel()
                if (!hopSettled) {
                    hopSettled = true
                    hopResolvers.reject(err)
                }
            })
            return hopResolvers.promise
        }

        return performHop(state.url, initialMethod, state.postFields, state.maxRedirs, 0)
            .catchCompose { err ->
                if (state.lastErrno == CURLE_OK) {
                    state.lastErrno = CURLE_COULDNT_CONNECT
                    state.lastError = err.message ?: "Connection failed"
                }
                KNodePromise.resolve(null, loop)
            }
            .finallyDo {
                timer?.cancel()
            }
    }

    private fun decodeContentEncoding(raw: ByteArray, contentEncoding: String?): ByteArray {
        if (raw.isEmpty()) return raw
        return when (contentEncoding?.trim()?.lowercase()) {
            "gzip", "x-gzip" -> KNodeZlib.gunzipSync(KNodeBuffer.wrap(raw)).toByteArray()
            "deflate" -> KNodeZlib.inflateSync(KNodeBuffer.wrap(raw)).toByteArray()
            "br" -> KNodeZlib.brotliDecompressSync(KNodeBuffer.wrap(raw)).toByteArray()
            else -> raw
        }
    }

    private fun buildRequestHeaders(state: CurlHandleState, bodyBytes: ByteArray?, method: String): Map<String, String> {
        val map = LinkedHashMap<String, String>()
        state.userAgent?.let { map["User-Agent"] = it }
        state.referer?.let { map["Referer"] = it }
        state.userPwd?.let { up ->
            val encoded = KNodeBuffer.from(up.encodeToByteArray()).toString(KNodeBufferEncoding.BASE64)
            map["Authorization"] = "Basic $encoded"
        }
        val cookieParts = mutableListOf<String>()
        state.cookieHeader?.takeIf { it.isNotBlank() }?.let { cookieParts.add(it) }
        for ((ck, cv) in state.cookies) {
            cookieParts.add("$ck=$cv")
        }
        if (cookieParts.isNotEmpty()) {
            map["Cookie"] = cookieParts.joinToString("; ")
        }
        if (bodyBytes != null && method != "GET" && method != "HEAD") {
            if (!state.requestHeaders.any { it.startsWith("content-type:", ignoreCase = true) }) {
                map["Content-Type"] = "application/x-www-form-urlencoded"
            }
            if (!state.requestHeaders.any { it.startsWith("content-length:", ignoreCase = true) }) {
                map["Content-Length"] = bodyBytes.size.toString()
            }
        }
        for (rawLine in state.requestHeaders) {
            if (hasUnsafeControlChars(rawLine)) continue
            val colon = rawLine.indexOf(':')
            if (colon > 0) {
                val hdrName = rawLine.substring(0, colon).trim()
                val hdrVal = rawLine.substring(colon + 1).trim()
                if (!hasUnsafeControlChars(hdrName) && !hasUnsafeControlChars(hdrVal)) {
                    map[hdrName] = hdrVal
                }
            }
        }
        return map
    }
}

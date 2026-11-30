package com.nexustools.kphp.extensions.curl

import com.nexustools.knode.buffer.KNodeBuffer
import com.nexustools.knode.buffer.KNodeBufferEncoding
import com.nexustools.knode.events.KNodeAbortController
import com.nexustools.knode.loop.KNodeEventLoop
import com.nexustools.knode.model.KNodeFetchRequestInit
import com.nexustools.knode.modules.fetch.KNodeFetch
import com.nexustools.knode.modules.os.KNodeOs
import com.nexustools.knode.modules.url.URL
import com.nexustools.knode.promise.KNodePromise
import com.nexustools.kphp.abi.KphpAbiValue
import com.nexustools.kphp.abi.KphpExtensionDescriptor
import com.nexustools.kphp.abi.KphpExtensionProvider
import com.nexustools.kphp.abi.KphpExtensionRegistrar
import com.nexustools.kphp.runtime.PhpClassMeta
import com.nexustools.kphp.runtime.PhpContext
import com.nexustools.kphp.runtime.PhpEngine
import com.nexustools.kphp.runtime.PhpExtension
import com.nexustools.kphp.runtime.PhpFunction
import com.nexustools.kphp.runtime.PhpLiteralCell
import com.nexustools.kphp.runtime.PhpParameterMeta
import com.nexustools.kphp.runtime.PhpValue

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
        val tempEngine = PhpEngine()
        onInit(tempEngine)
        val tempCtx = tempEngine.createContext()
        for ((k, v) in constants) {
            when (v) {
                is PhpValue.PhpInt -> registrar.registerConstantInt(k, v.value)
                is PhpValue.PhpString -> registrar.registerConstantString(k, v.asUtf8String())
                else -> registrar.registerConstantString(k, v.toPhpString())
            }
        }
        for ((_, fn) in functions) {
            registrar.registerFunction(fn.name, fn.astOptimizer) { _, abiArgs ->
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
                when (val res = fn.invoke(tempCtx, refs)) {
                    PhpValue.PhpNull -> KphpAbiValue.Null
                    is PhpValue.PhpBool -> KphpAbiValue.Bool(res.value)
                    is PhpValue.PhpInt -> KphpAbiValue.IntVal(res.value)
                    is PhpValue.PhpFloat -> KphpAbiValue.FloatVal(res.value)
                    is PhpValue.PhpString -> KphpAbiValue.Str(res.asUtf8String())
                    else -> KphpAbiValue.Str(res.toPhpString(tempCtx))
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
                state.url = urlArg.toPhpString(ctx)
                state.options[CURLOPT_URL] = PhpValue.PhpString.fromString(state.url)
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
                    CurlSyncBridge.awaitPromise(allPromise, 60_000L)
                } catch (_: Throwable) {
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

    private fun applyOption(ctx: PhpContext, state: CurlHandleState, option: Int, value: PhpValue): Boolean {
        state.options[option] = value
        when (option) {
            CURLOPT_URL -> state.url = value.toPhpString(ctx)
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
            CURLOPT_CUSTOMREQUEST -> state.customRequest = value.takeIf { it !is PhpValue.PhpNull }?.toPhpString(ctx)
            CURLOPT_HTTPHEADER -> {
                state.requestHeaders.clear()
                if (value is PhpValue.PhpArray) {
                    for (h in value.values()) {
                        state.requestHeaders.add(h.toPhpString(ctx))
                    }
                }
            }
            CURLOPT_FOLLOWLOCATION -> state.followLocation = value.isTruthy()
            CURLOPT_MAXREDIRS -> state.maxRedirs = value.toPhpInt().toInt().coerceAtLeast(0)
            CURLOPT_TIMEOUT -> state.timeoutMs = (value.toPhpInt() * 1000L).coerceAtLeast(0L)
            CURLOPT_TIMEOUT_MS -> state.timeoutMs = value.toPhpInt().coerceAtLeast(0L)
            CURLOPT_CONNECTTIMEOUT -> state.connectTimeoutMs = (value.toPhpInt() * 1000L).coerceAtLeast(0L)
            CURLOPT_CONNECTTIMEOUT_MS -> state.connectTimeoutMs = value.toPhpInt().coerceAtLeast(0L)
            CURLOPT_USERAGENT -> state.userAgent = value.toPhpString(ctx)
            CURLOPT_REFERER -> state.referer = value.toPhpString(ctx)
            CURLOPT_COOKIE -> state.cookieHeader = value.toPhpString(ctx)
            CURLOPT_USERPWD -> state.userPwd = value.toPhpString(ctx)
            CURLOPT_ENCODING -> state.encoding = value.toPhpString(ctx)
            CURLOPT_HEADERFUNCTION -> state.headerFunction = value
            CURLOPT_WRITEFUNCTION -> state.writeFunction = value
        }
        return true
    }

    private fun executeCurl(ctx: PhpContext, state: CurlHandleState): PhpValue {
        if (state.closed || state.url.isBlank()) {
            state.lastErrno = CURLE_URL_MALFORMAT
            state.lastError = "No URL set!"
            return PhpValue.PhpBool.FALSE
        }
        val bytes = try {
            CurlSyncBridge.awaitPromise(executeCurlAsync(ctx, state), state.timeoutMs.coerceAtLeast(1000L))
        } catch (t: Throwable) {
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

        if (!state.url.startsWith("http://", ignoreCase = true) && !state.url.startsWith("https://", ignoreCase = true)) {
            state.lastErrno = CURLE_UNSUPPORTED_PROTOCOL
            state.lastError = "Unsupported protocol in '${state.url}'"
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
            val headersMap = buildRequestHeaders(state, bodyBytes)
            val bodyBuf = bodyBytes?.let { KNodeBuffer.wrap(it) }
            val init = KNodeFetchRequestInit(
                method = method,
                headers = headersMap,
                body = bodyBuf,
                redirect = "manual",
                signal = controller.signal
            )
            return KNodeFetch.fetch(currentUrl, init).thenCompose { resp ->
                // Collect cookies from Set-Cookie headers
                for ((hk, hv) in resp.headers.entries()) {
                    if (hk.equals("set-cookie", ignoreCase = true)) {
                        val firstPair = hv.substringBefore(';').trim()
                        val eq = firstPair.indexOf('=')
                        if (eq > 0) {
                            state.cookies[firstPair.substring(0, eq).trim()] = firstPair.substring(eq + 1).trim()
                        }
                    }
                }

                val code = resp.status
                val location = resp.headers.get("location")
                val isRedirect = code in setOf(301, 302, 303, 307, 308) && !location.isNullOrBlank()
                if (isRedirect && state.followLocation) {
                    if (redirectsLeft <= 0) {
                        state.lastErrno = CURLE_TOO_MANY_REDIRECTS
                        state.lastError = "Maximum ($redirectCount) redirects followed"
                        return@thenCompose KNodePromise.resolve<ByteArray?>(null, loop)
                    }
                    val nextUrl = try {
                        URL(location!!, currentUrl).href
                    } catch (_: Throwable) {
                        location!!
                    }
                    val nextMethod = if ((code == 301 || code == 302 || code == 303) && method == "POST") "GET" else method
                    val nextBody = if (nextMethod == "GET" || nextMethod == "HEAD") null else bodyBytes
                    return@thenCompose performHop(nextUrl, nextMethod, nextBody, redirectsLeft - 1, redirectCount + 1)
                }

                resp.bytes().then { bodyBuffer ->
                    val bodyOut = if (state.nobody) ByteArray(0) else bodyBuffer.toByteArray()
                    val statusLine = "HTTP/1.1 $code ${resp.statusText}\r\n"
                    val hdrBlock = buildString {
                        append(statusLine)
                        for ((hk, hv) in resp.headers.entries()) {
                            append(hk).append(": ").append(hv).append("\r\n")
                        }
                        append("\r\n")
                    }
                    val hdrBytes = hdrBlock.encodeToByteArray()

                    state.lastStatusCode = code
                    state.lastEffectiveUrl = currentUrl
                    state.lastContentType = resp.headers.get("content-type")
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

                    if (state.includeHeader) hdrBytes + bodyOut else bodyOut
                }
            }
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

    private fun buildRequestHeaders(state: CurlHandleState, bodyBytes: ByteArray?): Map<String, String> {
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
        if (bodyBytes != null && !state.requestHeaders.any { it.startsWith("content-type:", ignoreCase = true) }) {
            map["Content-Type"] = "application/x-www-form-urlencoded"
        }
        for (rawLine in state.requestHeaders) {
            val colon = rawLine.indexOf(':')
            if (colon > 0) {
                map[rawLine.substring(0, colon).trim()] = rawLine.substring(colon + 1).trim()
            }
        }
        return map
    }
}

package com.nexustools.kphp.extensions.session

import com.nexustools.knode.modules.crypto.KNodeCrypto
import com.nexustools.knode.modules.os.KNodeOs
import com.nexustools.kphp.abi.KphpAbiValue
import com.nexustools.kphp.abi.KphpExtensionDescriptor
import com.nexustools.kphp.abi.KphpExtensionProvider
import com.nexustools.kphp.abi.KphpExtensionRegistrar
import com.nexustools.kphp.runtime.PhpClassMeta
import com.nexustools.kphp.runtime.PhpContext
import com.nexustools.kphp.runtime.PhpEngine
import com.nexustools.kphp.runtime.PhpError
import com.nexustools.kphp.runtime.PhpExtension
import com.nexustools.kphp.runtime.PhpFunction
import com.nexustools.kphp.runtime.PhpInterfaceMeta
import com.nexustools.kphp.runtime.PhpLiteralCell
import com.nexustools.kphp.runtime.PhpMethodMeta
import com.nexustools.kphp.runtime.PhpValue
import com.nexustools.kphp.runtime.PhpVariableCell
import com.nexustools.kphp.runtime.PhpVisibility

/**
 * PHP `session` extension providing `SessionHandlerInterface`, `SessionHandler`,
 * CSPRNG session IDs, file-backed persistence via `KNodeFs`, `$_SESSION` serialization,
 * and `Set-Cookie` emission on `PhpContext.response`.
 */
class SessionExtension : PhpExtension(), KphpExtensionProvider {
    override val name: String = "session"

    override val descriptor: KphpExtensionDescriptor = KphpExtensionDescriptor(
        name = "session",
        version = PhpEngine.VERSION,
        description = "PHP session management, serialization, and file save handler"
    )

    companion object {
        const val PHP_SESSION_DISABLED = 0
        const val PHP_SESSION_NONE = 1
        const val PHP_SESSION_ACTIVE = 2
        private const val STATE_KEY = "kphp_session_state"
    }

    private class SessionContextState(
        var status: Int = PHP_SESSION_NONE,
        var sessionId: String = "",
        var sessionName: String = "PHPSESSID",
        var savePath: String = KNodeOs.tmpdir(),
        var cookieLifetime: Long = 0L,
        var cookiePath: String = "/",
        var cookieDomain: String = "",
        var cookieSecure: Boolean = false,
        var cookieHttpOnly: Boolean = false,
        var cookieSameSite: String = "",
        var customHandlerObject: PhpValue.PhpObject? = null,
        var customOpenCb: PhpValue? = null,
        var customCloseCb: PhpValue? = null,
        var customReadCb: PhpValue? = null,
        var customWriteCb: PhpValue? = null,
        var customDestroyCb: PhpValue? = null,
        var customGcCb: PhpValue? = null,
        val defaultHandler: FileSessionHandler = FileSessionHandler()
    )

    override fun register(registrar: KphpExtensionRegistrar) {
        registrar.registerIniDefault("session.use_strict_mode", "0")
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
        engine.registerIniDefault("session.use_strict_mode", "0")
        registerConstant("PHP_SESSION_DISABLED", PhpValue.PhpInt(PHP_SESSION_DISABLED.toLong()))
        registerConstant("PHP_SESSION_NONE", PhpValue.PhpInt(PHP_SESSION_NONE.toLong()))
        registerConstant("PHP_SESSION_ACTIVE", PhpValue.PhpInt(PHP_SESSION_ACTIVE.toLong()))

        val handlerIface = PhpInterfaceMeta(
            name = "SessionHandlerInterface",
            methods = mapOf(
                "open" to PhpMethodMeta("open", PhpVisibility.PUBLIC, isAbstract = true),
                "close" to PhpMethodMeta("close", PhpVisibility.PUBLIC, isAbstract = true),
                "read" to PhpMethodMeta("read", PhpVisibility.PUBLIC, isAbstract = true),
                "write" to PhpMethodMeta("write", PhpVisibility.PUBLIC, isAbstract = true),
                "destroy" to PhpMethodMeta("destroy", PhpVisibility.PUBLIC, isAbstract = true),
                "gc" to PhpMethodMeta("gc", PhpVisibility.PUBLIC, isAbstract = true)
            )
        )
        registerInterface(handlerIface)

        val defaultHandlerCls = PhpClassMeta(
            name = "SessionHandler",
            interfaces = listOf(handlerIface),
            ownMethods = mapOf(
                "open" to PhpMethodMeta("open", PhpVisibility.PUBLIC) { ctx, self, args ->
                    val h = (self?.nativeData as? FileSessionHandler) ?: FileSessionHandler().also { self?.nativeData = it }
                    val path = (args.getOrNull(0)?.get() ?: PhpValue.PhpString.EMPTY).toPhpString(ctx)
                    val name = (args.getOrNull(1)?.get() ?: PhpValue.PhpString.EMPTY).toPhpString(ctx)
                    PhpValue.PhpBool.of(h.open(path, name))
                },
                "close" to PhpMethodMeta("close", PhpVisibility.PUBLIC) { _, self, _ ->
                    val h = (self?.nativeData as? FileSessionHandler) ?: return@PhpMethodMeta PhpValue.PhpBool.TRUE
                    PhpValue.PhpBool.of(h.close())
                },
                "read" to PhpMethodMeta("read", PhpVisibility.PUBLIC) { ctx, self, args ->
                    val h = (self?.nativeData as? FileSessionHandler) ?: FileSessionHandler().also { self?.nativeData = it }
                    val id = (args.getOrNull(0)?.get() ?: PhpValue.PhpString.EMPTY).toPhpString(ctx)
                    PhpValue.PhpString.fromBytes(h.readBytes(id))
                },
                "write" to PhpMethodMeta("write", PhpVisibility.PUBLIC) { ctx, self, args ->
                    val h = (self?.nativeData as? FileSessionHandler) ?: FileSessionHandler().also { self?.nativeData = it }
                    val id = (args.getOrNull(0)?.get() ?: PhpValue.PhpString.EMPTY).toPhpString(ctx)
                    val data = (args.getOrNull(1)?.get() ?: PhpValue.PhpString.EMPTY).toPhpBytes()
                    PhpValue.PhpBool.of(h.writeBytes(id, data))
                },
                "destroy" to PhpMethodMeta("destroy", PhpVisibility.PUBLIC) { ctx, self, args ->
                    val h = (self?.nativeData as? FileSessionHandler) ?: FileSessionHandler().also { self?.nativeData = it }
                    val id = (args.getOrNull(0)?.get() ?: PhpValue.PhpString.EMPTY).toPhpString(ctx)
                    PhpValue.PhpBool.of(h.destroy(id))
                },
                "gc" to PhpMethodMeta("gc", PhpVisibility.PUBLIC) { _, self, args ->
                    val h = (self?.nativeData as? FileSessionHandler) ?: FileSessionHandler().also { self?.nativeData = it }
                    val maxLife = args.getOrNull(0)?.get()?.toPhpInt() ?: 1440L
                    PhpValue.PhpInt(h.gc(maxLife))
                }
            )
        )
        registerClass(defaultHandlerCls)

        registerFunction("session_create_id", PhpFunction("session_create_id") { ctx, args ->
            val prefix = args.getOrNull(0)?.get()?.takeIf { it !is PhpValue.PhpNull }?.toPhpString(ctx) ?: ""
            PhpValue.PhpString.fromString(prefix + generateRandomSessionId())
        })

        registerFunction("session_id", PhpFunction("session_id") { ctx, args ->
            val st = getState(ctx)
            val prev = st.sessionId
            val newId = args.getOrNull(0)?.get()
            if (newId != null && newId !is PhpValue.PhpNull) {
                val candidate = newId.toPhpString(ctx)
                if (candidate.isNotEmpty() && !isValidSessionId(candidate)) {
                    ctx.triggerError(
                        "session_id(): Session ID is too long or contains illegal characters. Valid characters are a-z, A-Z, 0-9 and '-,'",
                        PhpError.E_WARNING
                    )
                    return@PhpFunction PhpValue.PhpBool.FALSE
                }
                st.sessionId = candidate
            }
            PhpValue.PhpString.fromString(prev)
        })

        registerFunction("session_name", PhpFunction("session_name") { ctx, args ->
            val st = getState(ctx)
            val prev = st.sessionName
            val newName = args.getOrNull(0)?.get()
            if (newName != null && newName !is PhpValue.PhpNull) {
                st.sessionName = newName.toPhpString(ctx)
            }
            PhpValue.PhpString.fromString(prev)
        })

        registerFunction("session_save_path", PhpFunction("session_save_path") { ctx, args ->
            val st = getState(ctx)
            val prev = st.savePath
            val newPath = args.getOrNull(0)?.get()
            if (newPath != null && newPath !is PhpValue.PhpNull) {
                st.savePath = ctx.resolveFilePath(newPath.toPhpString(ctx))
            }
            PhpValue.PhpString.fromString(prev)
        })

        registerFunction("session_status", PhpFunction("session_status") { ctx, _ ->
            PhpValue.PhpInt(getState(ctx).status.toLong())
        })

        registerFunction("session_start", PhpFunction("session_start") { ctx, args ->
            val st = getState(ctx)
            if (st.status == PHP_SESSION_ACTIVE) {
                ctx.triggerError("session_start(): Ignoring session_start() because a session is already active", PhpError.E_NOTICE)
                return@PhpFunction PhpValue.PhpBool.TRUE
            }
            val opts = args.getOrNull(0)?.get() as? PhpValue.PhpArray
            val readAndClose = opts?.get("read_and_close")?.isTruthy() == true
            opts?.get("name")?.takeIf { it !is PhpValue.PhpNull }?.let { st.sessionName = it.toPhpString(ctx) }
            opts?.get("save_path")?.takeIf { it !is PhpValue.PhpNull }?.let { st.savePath = ctx.resolveFilePath(it.toPhpString(ctx)) }
            opts?.get("cookie_lifetime")?.takeIf { it !is PhpValue.PhpNull }?.let { st.cookieLifetime = it.toPhpInt() }
            opts?.get("cookie_path")?.takeIf { it !is PhpValue.PhpNull }?.let { st.cookiePath = it.toPhpString(ctx) }
            opts?.get("cookie_domain")?.takeIf { it !is PhpValue.PhpNull }?.let { st.cookieDomain = it.toPhpString(ctx) }
            opts?.get("cookie_secure")?.takeIf { it !is PhpValue.PhpNull }?.let { st.cookieSecure = it.isTruthy() }
            opts?.get("cookie_httponly")?.takeIf { it !is PhpValue.PhpNull }?.let { st.cookieHttpOnly = it.isTruthy() }
            opts?.get("cookie_samesite")?.takeIf { it !is PhpValue.PhpNull }?.let { st.cookieSameSite = it.toPhpString(ctx) }
            val strictMode = opts?.get("use_strict_mode")?.takeIf { it !is PhpValue.PhpNull }?.isTruthy()
                ?: isIniTruthy(ctx.ini.get("session.use_strict_mode"))

            if (!invokeOpen(ctx, st)) {
                return@PhpFunction PhpValue.PhpBool.FALSE
            }

            if (st.sessionId.isEmpty()) {
                val cookieId = ctx.superglobals.cookieArray[st.sessionName]?.toPhpString(ctx)
                st.sessionId = if (cookieId != null && isValidSessionId(cookieId)) cookieId else generateRandomSessionId()
            } else if (!isValidSessionId(st.sessionId)) {
                ctx.triggerError(
                    "session_start(): Session ID is too long or contains illegal characters. Valid characters are a-z, A-Z, 0-9 and '-,'",
                    PhpError.E_WARNING
                )
                invokeClose(ctx, st)
                return@PhpFunction PhpValue.PhpBool.FALSE
            }
            if (strictMode && !sessionExists(ctx, st, st.sessionId)) {
                st.sessionId = generateRandomSessionId()
            }

            val raw = invokeRead(ctx, st, st.sessionId)
            val sessionArr = ctx.superglobals.sessionArray
            sessionArr.clear()
            if (raw.isNotEmpty()) {
                PhpSessionSerializer.decodeBytes(ctx, raw, sessionArr)
            }
            ctx.vars["_SESSION"] = PhpVariableCell(sessionArr)
            st.status = PHP_SESSION_ACTIVE

            emitSessionCookie(ctx, st)

            if (readAndClose) {
                invokeClose(ctx, st)
                st.status = PHP_SESSION_NONE
            } else {
                ctx.registerCleanup {
                    if (st.status == PHP_SESSION_ACTIVE) {
                        writeAndCloseSession(ctx, st)
                    }
                }
            }
            PhpValue.PhpBool.TRUE
        })

        val writeCloseFn = PhpFunction("session_write_close") { ctx, _ ->
            val st = getState(ctx)
            if (st.status != PHP_SESSION_ACTIVE) return@PhpFunction PhpValue.PhpBool.FALSE
            writeAndCloseSession(ctx, st)
            PhpValue.PhpBool.TRUE
        }
        registerFunction("session_write_close", writeCloseFn)
        registerFunction("session_commit", PhpFunction("session_commit", invoker = writeCloseFn.invoker))

        registerFunction("session_abort", PhpFunction("session_abort") { ctx, _ ->
            val st = getState(ctx)
            if (st.status != PHP_SESSION_ACTIVE) return@PhpFunction PhpValue.PhpBool.FALSE
            invokeClose(ctx, st)
            st.status = PHP_SESSION_NONE
            PhpValue.PhpBool.TRUE
        })

        registerFunction("session_reset", PhpFunction("session_reset") { ctx, _ ->
            val st = getState(ctx)
            if (st.status != PHP_SESSION_ACTIVE) return@PhpFunction PhpValue.PhpBool.FALSE
            val raw = invokeRead(ctx, st, st.sessionId)
            val sessionArr = ctx.superglobals.sessionArray
            sessionArr.clear()
            if (raw.isNotEmpty()) {
                PhpSessionSerializer.decodeBytes(ctx, raw, sessionArr)
            }
            ctx.vars["_SESSION"] = PhpVariableCell(sessionArr)
            PhpValue.PhpBool.TRUE
        })

        registerFunction("session_unset", PhpFunction("session_unset") { ctx, _ ->
            val st = getState(ctx)
            if (st.status != PHP_SESSION_ACTIVE) return@PhpFunction PhpValue.PhpBool.FALSE
            ctx.superglobals.sessionArray.clear()
            (ctx.vars["_SESSION"]?.get() as? PhpValue.PhpArray)?.clear()
            PhpValue.PhpBool.TRUE
        })

        registerFunction("session_destroy", PhpFunction("session_destroy") { ctx, _ ->
            val st = getState(ctx)
            if (st.status != PHP_SESSION_ACTIVE) return@PhpFunction PhpValue.PhpBool.FALSE
            val ok = invokeDestroy(ctx, st, st.sessionId)
            invokeClose(ctx, st)
            st.status = PHP_SESSION_NONE
            PhpValue.PhpBool.of(ok)
        })

        registerFunction("session_regenerate_id", PhpFunction("session_regenerate_id") { ctx, args ->
            val st = getState(ctx)
            if (st.status != PHP_SESSION_ACTIVE) return@PhpFunction PhpValue.PhpBool.FALSE
            val deleteOld = args.getOrNull(0)?.get()?.isTruthy() == true
            val oldId = st.sessionId
            if (deleteOld && oldId.isNotEmpty()) {
                invokeDestroy(ctx, st, oldId)
            }
            st.sessionId = generateRandomSessionId()
            emitSessionCookie(ctx, st)
            PhpValue.PhpBool.TRUE
        })

        registerFunction("session_set_save_handler", PhpFunction("session_set_save_handler") { ctx, args ->
            val st = getState(ctx)
            val first = args.getOrNull(0)?.get()
            if (first is PhpValue.PhpObject && first.classMeta.implementsInterface("sessionhandlerinterface")) {
                st.customHandlerObject = first
                st.customOpenCb = null
                st.customCloseCb = null
                st.customReadCb = null
                st.customWriteCb = null
                st.customDestroyCb = null
                st.customGcCb = null
                return@PhpFunction PhpValue.PhpBool.TRUE
            }
            if (args.size >= 6) {
                st.customHandlerObject = null
                st.customOpenCb = args[0].get()
                st.customCloseCb = args[1].get()
                st.customReadCb = args[2].get()
                st.customWriteCb = args[3].get()
                st.customDestroyCb = args[4].get()
                st.customGcCb = args[5].get()
                return@PhpFunction PhpValue.PhpBool.TRUE
            }
            PhpValue.PhpBool.FALSE
        })

        registerFunction("session_set_cookie_params", PhpFunction("session_set_cookie_params") { ctx, args ->
            val st = getState(ctx)
            val first = args.getOrNull(0)?.get()
            if (first is PhpValue.PhpArray) {
                first["lifetime"]?.let { st.cookieLifetime = it.toPhpInt() }
                first["path"]?.let { st.cookiePath = it.toPhpString(ctx) }
                first["domain"]?.let { st.cookieDomain = it.toPhpString(ctx) }
                first["secure"]?.let { st.cookieSecure = it.isTruthy() }
                first["httponly"]?.let { st.cookieHttpOnly = it.isTruthy() }
                first["samesite"]?.let { st.cookieSameSite = it.toPhpString(ctx) }
            } else if (first != null) {
                st.cookieLifetime = first.toPhpInt()
                args.getOrNull(1)?.get()?.takeIf { it !is PhpValue.PhpNull }?.let { st.cookiePath = it.toPhpString(ctx) }
                args.getOrNull(2)?.get()?.takeIf { it !is PhpValue.PhpNull }?.let { st.cookieDomain = it.toPhpString(ctx) }
                args.getOrNull(3)?.get()?.takeIf { it !is PhpValue.PhpNull }?.let { st.cookieSecure = it.isTruthy() }
                args.getOrNull(4)?.get()?.takeIf { it !is PhpValue.PhpNull }?.let { st.cookieHttpOnly = it.isTruthy() }
            }
            PhpValue.PhpBool.TRUE
        })

        registerFunction("session_get_cookie_params", PhpFunction("session_get_cookie_params") { ctx, _ ->
            val st = getState(ctx)
            PhpValue.PhpArray.assocOf(
                "lifetime" to PhpValue.PhpInt(st.cookieLifetime),
                "path" to PhpValue.PhpString.fromString(st.cookiePath),
                "domain" to PhpValue.PhpString.fromString(st.cookieDomain),
                "secure" to PhpValue.PhpBool.of(st.cookieSecure),
                "httponly" to PhpValue.PhpBool.of(st.cookieHttpOnly),
                "samesite" to PhpValue.PhpString.fromString(st.cookieSameSite)
            )
        })

        registerFunction("session_encode", PhpFunction("session_encode") { ctx, _ ->
            val st = getState(ctx)
            if (st.status != PHP_SESSION_ACTIVE) return@PhpFunction PhpValue.PhpBool.FALSE
            val currentSession = currentSessionArray(ctx)
            PhpValue.PhpString.fromBytes(PhpSessionSerializer.encodeBytes(ctx, currentSession))
        })

        registerFunction("session_decode", PhpFunction("session_decode") { ctx, args ->
            val st = getState(ctx)
            if (st.status != PHP_SESSION_ACTIVE) return@PhpFunction PhpValue.PhpBool.FALSE
            val data = (args.getOrNull(0)?.get() ?: PhpValue.PhpString.EMPTY).toPhpBytes()
            val currentSession = currentSessionArray(ctx)
            PhpValue.PhpBool.of(PhpSessionSerializer.decodeBytes(ctx, data, currentSession))
        })

        registerFunction("session_gc", PhpFunction("session_gc") { ctx, _ ->
            val st = getState(ctx)
            if (st.status != PHP_SESSION_ACTIVE) return@PhpFunction PhpValue.PhpBool.FALSE
            val maxLife = ctx.ini.get("session.gc_maxlifetime")?.toLongOrNull() ?: 1440L
            PhpValue.PhpInt(invokeGc(ctx, st, maxLife))
        })
    }

    private fun getState(ctx: PhpContext): SessionContextState {
        val existing = ctx.internalVars[STATE_KEY] as? SessionContextState
        if (existing != null) return existing
        val created = SessionContextState(
            savePath = ctx.ini.get("session.save_path")?.takeIf { it.isNotBlank() } ?: KNodeOs.tmpdir(),
            sessionName = ctx.ini.get("session.name")?.takeIf { it.isNotBlank() } ?: "PHPSESSID"
        )
        ctx.internalVars[STATE_KEY] = created
        return created
    }

    private fun currentSessionArray(ctx: PhpContext): PhpValue.PhpArray {
        val varArr = ctx.vars["_SESSION"]?.get() as? PhpValue.PhpArray
        if (varArr != null) return varArr
        ctx.vars["_SESSION"] = PhpVariableCell(ctx.superglobals.sessionArray)
        return ctx.superglobals.sessionArray
    }

    private fun writeAndCloseSession(ctx: PhpContext, st: SessionContextState) {
        val encoded = PhpSessionSerializer.encodeBytes(ctx, currentSessionArray(ctx))
        invokeWrite(ctx, st, st.sessionId, encoded)
        invokeClose(ctx, st)
        st.status = PHP_SESSION_NONE
    }

    private fun isIniTruthy(raw: String?): Boolean {
        val v = raw?.trim()?.lowercase() ?: return false
        return v == "1" || v == "true" || v == "on" || v == "yes"
    }

    private fun sessionExists(ctx: PhpContext, st: SessionContextState, id: String): Boolean {
        if (st.customHandlerObject == null && st.customReadCb == null) {
            return st.defaultHandler.exists(id)
        }
        return invokeRead(ctx, st, id).isNotEmpty()
    }

    private fun emitSessionCookie(ctx: PhpContext, st: SessionContextState) {
        if (ctx.response.headersSent) return
        val expires = if (st.cookieLifetime > 0L) {
            (com.nexustools.knode.loop.KNodeEventLoop.current().hook.currentTimeMillis() / 1000L) + st.cookieLifetime
        } else 0L
        ctx.response.setCookie(
            name = st.sessionName,
            value = st.sessionId,
            expires = expires,
            path = st.cookiePath,
            domain = st.cookieDomain,
            secure = st.cookieSecure,
            httponly = st.cookieHttpOnly,
            samesite = st.cookieSameSite
        )
    }

    private fun invokeOpen(ctx: PhpContext, st: SessionContextState): Boolean {
        val obj = st.customHandlerObject
        if (obj != null) {
            return ctx.callMethod(
                obj,
                "open",
                listOf(PhpLiteralCell(PhpValue.PhpString.fromString(st.savePath)), PhpLiteralCell(PhpValue.PhpString.fromString(st.sessionName)))
            ).isTruthy()
        }
        val cb = st.customOpenCb
        if (cb != null) {
            return ctx.callCallable(
                cb,
                listOf(PhpLiteralCell(PhpValue.PhpString.fromString(st.savePath)), PhpLiteralCell(PhpValue.PhpString.fromString(st.sessionName)))
            ).isTruthy()
        }
        return st.defaultHandler.open(st.savePath, st.sessionName)
    }

    private fun invokeClose(ctx: PhpContext, st: SessionContextState): Boolean {
        val obj = st.customHandlerObject
        if (obj != null) return ctx.callMethod(obj, "close").isTruthy()
        val cb = st.customCloseCb
        if (cb != null) return ctx.callCallable(cb).isTruthy()
        return st.defaultHandler.close()
    }

    private fun invokeRead(ctx: PhpContext, st: SessionContextState, id: String): ByteArray {
        val obj = st.customHandlerObject
        if (obj != null) return ctx.callMethod(obj, "read", listOf(PhpLiteralCell(PhpValue.PhpString.fromString(id)))).toPhpBytes()
        val cb = st.customReadCb
        if (cb != null) return ctx.callCallable(cb, listOf(PhpLiteralCell(PhpValue.PhpString.fromString(id)))).toPhpBytes()
        return st.defaultHandler.readBytes(id)
    }

    private fun invokeWrite(ctx: PhpContext, st: SessionContextState, id: String, data: ByteArray): Boolean {
        val obj = st.customHandlerObject
        if (obj != null) {
            return ctx.callMethod(
                obj,
                "write",
                listOf(PhpLiteralCell(PhpValue.PhpString.fromString(id)), PhpLiteralCell(PhpValue.PhpString.fromBytes(data)))
            ).isTruthy()
        }
        val cb = st.customWriteCb
        if (cb != null) {
            return ctx.callCallable(
                cb,
                listOf(PhpLiteralCell(PhpValue.PhpString.fromString(id)), PhpLiteralCell(PhpValue.PhpString.fromBytes(data)))
            ).isTruthy()
        }
        return st.defaultHandler.writeBytes(id, data)
    }

    private fun invokeDestroy(ctx: PhpContext, st: SessionContextState, id: String): Boolean {
        val obj = st.customHandlerObject
        if (obj != null) return ctx.callMethod(obj, "destroy", listOf(PhpLiteralCell(PhpValue.PhpString.fromString(id)))).isTruthy()
        val cb = st.customDestroyCb
        if (cb != null) return ctx.callCallable(cb, listOf(PhpLiteralCell(PhpValue.PhpString.fromString(id)))).isTruthy()
        return st.defaultHandler.destroy(id)
    }

    private fun invokeGc(ctx: PhpContext, st: SessionContextState, maxLifetime: Long): Long {
        val obj = st.customHandlerObject
        if (obj != null) return ctx.callMethod(obj, "gc", listOf(PhpLiteralCell(PhpValue.PhpInt(maxLifetime)))).toPhpInt()
        val cb = st.customGcCb
        if (cb != null) return ctx.callCallable(cb, listOf(PhpLiteralCell(PhpValue.PhpInt(maxLifetime)))).toPhpInt()
        return st.defaultHandler.gc(maxLifetime)
    }

    private fun generateRandomSessionId(): String {
        val bytes = KNodeCrypto.randomBytes(16).toByteArray()
        val hex = "0123456789abcdef"
        return buildString(32) {
            for (b in bytes) {
                val v = b.toInt() and 0xFF
                append(hex[v ushr 4])
                append(hex[v and 0x0F])
            }
        }
    }

    private fun isValidSessionId(id: String): Boolean =
        FileSessionHandler.isValidSessionId(id)
}

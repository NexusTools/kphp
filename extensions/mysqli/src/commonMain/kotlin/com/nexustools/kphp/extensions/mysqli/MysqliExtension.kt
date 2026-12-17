package com.nexustools.kphp.extensions.mysqli

import com.nexustools.knode.mysql.MysqlConnectOptions
import com.nexustools.knode.mysql.MysqlConnection
import com.nexustools.knode.mysql.MysqlException
import com.nexustools.knode.mysql.MysqlResultSet
import com.nexustools.knode.mysql.MysqlRow
import com.nexustools.knode.mysql.MysqlSecurityMode
import com.nexustools.kphp.abi.KphpAbiValue
import com.nexustools.kphp.abi.KphpExtensionDescriptor
import com.nexustools.kphp.abi.KphpExtensionProvider
import com.nexustools.kphp.abi.KphpExtensionRegistrar
import com.nexustools.kphp.runtime.KphpAsyncBridge
import com.nexustools.kphp.runtime.PhpClassMeta
import com.nexustools.kphp.runtime.PhpContext
import com.nexustools.kphp.runtime.PhpEngine
import com.nexustools.kphp.runtime.PhpException
import com.nexustools.kphp.runtime.PhpExitSignal
import com.nexustools.kphp.runtime.PhpExtension
import com.nexustools.kphp.runtime.PhpFunction
import com.nexustools.kphp.runtime.PhpLiteralCell
import com.nexustools.kphp.runtime.PhpMethodMeta
import com.nexustools.kphp.runtime.PhpParameterMeta
import com.nexustools.kphp.runtime.PhpPropertyMeta
import com.nexustools.kphp.runtime.PhpReference
import com.nexustools.kphp.runtime.PhpValue
import com.nexustools.kphp.runtime.PhpVisibility
import kotlin.coroutines.cancellation.CancellationException

/**
 * PHP `mysqli` extension backed by `knode:extensions:mysql` (`MysqlConnection` / `MysqlPreparedStatement`).
 */
class MysqliExtension : PhpExtension(), KphpExtensionProvider {
    override val name: String = "mysqli"

    override val descriptor: KphpExtensionDescriptor = KphpExtensionDescriptor(
        name = "mysqli",
        version = PhpEngine.VERSION,
        description = "MySQL Improved (mysqli) extension backed by KNode MySQL wire client"
    )

    companion object {
        const val MYSQLI_ASSOC = 1
        const val MYSQLI_NUM = 2
        const val MYSQLI_BOTH = 3

        const val MYSQLI_REPORT_OFF = 0
        const val MYSQLI_REPORT_ERROR = 1
        const val MYSQLI_REPORT_STRICT = 2
        const val MYSQLI_REPORT_INDEX = 4
        const val MYSQLI_REPORT_ALL = 255

        const val MYSQLI_OPT_CONNECT_TIMEOUT = 0
        const val MYSQLI_OPT_READ_TIMEOUT = 11

        private const val LAST_CONN_ERRNO_KEY = "mysqli_connect_errno"
        private const val LAST_CONN_ERROR_KEY = "mysqli_connect_error"
        private const val REPORT_MODE_KEY = "mysqli_report_mode"
    }

    private lateinit var mysqliMeta: PhpClassMeta
    private lateinit var stmtMeta: PhpClassMeta
    private lateinit var resultMeta: PhpClassMeta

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
        registerConstant("MYSQLI_ASSOC", PhpValue.PhpInt(MYSQLI_ASSOC.toLong()))
        registerConstant("MYSQLI_NUM", PhpValue.PhpInt(MYSQLI_NUM.toLong()))
        registerConstant("MYSQLI_BOTH", PhpValue.PhpInt(MYSQLI_BOTH.toLong()))
        registerConstant("MYSQLI_REPORT_OFF", PhpValue.PhpInt(MYSQLI_REPORT_OFF.toLong()))
        registerConstant("MYSQLI_REPORT_ERROR", PhpValue.PhpInt(MYSQLI_REPORT_ERROR.toLong()))
        registerConstant("MYSQLI_REPORT_STRICT", PhpValue.PhpInt(MYSQLI_REPORT_STRICT.toLong()))
        registerConstant("MYSQLI_REPORT_INDEX", PhpValue.PhpInt(MYSQLI_REPORT_INDEX.toLong()))
        registerConstant("MYSQLI_REPORT_ALL", PhpValue.PhpInt(MYSQLI_REPORT_ALL.toLong()))
        registerConstant("MYSQLI_OPT_CONNECT_TIMEOUT", PhpValue.PhpInt(MYSQLI_OPT_CONNECT_TIMEOUT.toLong()))
        registerConstant("MYSQLI_OPT_READ_TIMEOUT", PhpValue.PhpInt(MYSQLI_OPT_READ_TIMEOUT.toLong()))

        val runtimeExceptionMeta = engine.classes["runtimeexception"]
        registerClass(PhpClassMeta(name = "mysqli_sql_exception", parentClass = runtimeExceptionMeta))

        resultMeta = PhpClassMeta(
            name = "mysqli_result",
            ownProperties = linkedMapOf(
                "num_rows" to PhpPropertyMeta("num_rows", PhpVisibility.PUBLIC, defaultValue = PhpValue.PhpInt(0L)),
                "field_count" to PhpPropertyMeta("field_count", PhpVisibility.PUBLIC, defaultValue = PhpValue.PhpInt(0L)),
                "current_field" to PhpPropertyMeta("current_field", PhpVisibility.PUBLIC, defaultValue = PhpValue.PhpInt(0L))
            ),
            ownMethods = linkedMapOf(
                "fetch_assoc" to PhpMethodMeta("fetch_assoc", PhpVisibility.PUBLIC) { _, self, _ ->
                    fetchAssoc(self)
                },
                "fetch_row" to PhpMethodMeta("fetch_row", PhpVisibility.PUBLIC) { _, self, _ ->
                    fetchRow(self)
                },
                "fetch_array" to PhpMethodMeta("fetch_array", PhpVisibility.PUBLIC) { _, self, args ->
                    val mode = args.getOrNull(0)?.get()?.toPhpInt()?.toInt() ?: MYSQLI_BOTH
                    fetchArray(self, mode)
                },
                "fetch_object" to PhpMethodMeta("fetch_object", PhpVisibility.PUBLIC) { ctx, self, args ->
                    val clsName = args.getOrNull(0)?.get()?.takeIf { it !is PhpValue.PhpNull }?.toPhpString(ctx) ?: "stdClass"
                    val ctorArgs = (args.getOrNull(1)?.get() as? PhpValue.PhpArray)?.values()?.map { PhpLiteralCell(it) } ?: emptyList()
                    fetchObject(ctx, self, clsName, ctorArgs)
                },
                "fetch_all" to PhpMethodMeta("fetch_all", PhpVisibility.PUBLIC) { _, self, args ->
                    val mode = args.getOrNull(0)?.get()?.toPhpInt()?.toInt() ?: MYSQLI_NUM
                    fetchAll(self, mode)
                },
                "fetch_field" to PhpMethodMeta("fetch_field", PhpVisibility.PUBLIC) { ctx, self, _ ->
                    fetchField(ctx, self)
                },
                "fetch_fields" to PhpMethodMeta("fetch_fields", PhpVisibility.PUBLIC) { ctx, self, _ ->
                    fetchFields(ctx, self)
                },
                "data_seek" to PhpMethodMeta("data_seek", PhpVisibility.PUBLIC) { _, self, args ->
                    val offset = args.getOrNull(0)?.get()?.toPhpInt()?.toInt() ?: 0
                    val st = (self?.nativeData as? MysqliResultState) ?: return@PhpMethodMeta PhpValue.PhpBool.FALSE
                    PhpValue.PhpBool.of(st.seekRow(offset))
                },
                "free" to PhpMethodMeta("free", PhpVisibility.PUBLIC) { _, self, _ ->
                    (self?.nativeData as? MysqliResultState)?.freed = true
                    PhpValue.PhpNull
                },
                "free_result" to PhpMethodMeta("free_result", PhpVisibility.PUBLIC) { _, self, _ ->
                    (self?.nativeData as? MysqliResultState)?.freed = true
                    PhpValue.PhpNull
                },
                "close" to PhpMethodMeta("close", PhpVisibility.PUBLIC) { _, self, _ ->
                    (self?.nativeData as? MysqliResultState)?.freed = true
                    PhpValue.PhpNull
                }
            )
        )
        registerClass(resultMeta)

        stmtMeta = PhpClassMeta(
            name = "mysqli_stmt",
            ownProperties = linkedMapOf(
                "affected_rows" to PhpPropertyMeta("affected_rows", PhpVisibility.PUBLIC, defaultValue = PhpValue.PhpInt(0L)),
                "insert_id" to PhpPropertyMeta("insert_id", PhpVisibility.PUBLIC, defaultValue = PhpValue.PhpInt(0L)),
                "num_rows" to PhpPropertyMeta("num_rows", PhpVisibility.PUBLIC, defaultValue = PhpValue.PhpInt(0L)),
                "error" to PhpPropertyMeta("error", PhpVisibility.PUBLIC, defaultValue = PhpValue.PhpString.EMPTY),
                "errno" to PhpPropertyMeta("errno", PhpVisibility.PUBLIC, defaultValue = PhpValue.PhpInt(0L)),
                "sqlstate" to PhpPropertyMeta("sqlstate", PhpVisibility.PUBLIC, defaultValue = PhpValue.PhpString.fromString("00000"))
            ),
            ownMethods = linkedMapOf(
                "prepare" to PhpMethodMeta("prepare", PhpVisibility.PUBLIC) { ctx, self, args ->
                    val st = self?.nativeData as? MysqliStmtState ?: return@PhpMethodMeta PhpValue.PhpBool.FALSE
                    val sql = (args.getOrNull(0)?.get() ?: PhpValue.PhpString.EMPTY).toPhpString(ctx)
                    PhpValue.PhpBool.of(stmtPrepare(ctx, self, st, sql))
                },
                "bind_param" to PhpMethodMeta("bind_param", PhpVisibility.PUBLIC) { ctx, self, args ->
                    val st = self?.nativeData as? MysqliStmtState ?: return@PhpMethodMeta PhpValue.PhpBool.FALSE
                    val types = (args.getOrNull(0)?.get() ?: PhpValue.PhpString.EMPTY).toPhpString(ctx)
                    st.paramTypes = types
                    st.boundParamRefs.clear()
                    for (i in 1 until args.size) {
                        st.boundParamRefs.add(args[i])
                    }
                    PhpValue.PhpBool.TRUE
                },
                "execute" to PhpMethodMeta("execute", PhpVisibility.PUBLIC) { ctx, self, args ->
                    val st = self?.nativeData as? MysqliStmtState ?: return@PhpMethodMeta PhpValue.PhpBool.FALSE
                    val extraParams = args.getOrNull(0)?.get() as? PhpValue.PhpArray
                    PhpValue.PhpBool.of(stmtExecute(ctx, self, st, extraParams))
                },
                "get_result" to PhpMethodMeta("get_result", PhpVisibility.PUBLIC) { ctx, self, _ ->
                    val st = self?.nativeData as? MysqliStmtState ?: return@PhpMethodMeta PhpValue.PhpBool.FALSE
                    val rs = st.lastResultSet ?: return@PhpMethodMeta PhpValue.PhpBool.FALSE
                    createResultObject(ctx, rs)
                },
                "store_result" to PhpMethodMeta("store_result", PhpVisibility.PUBLIC) { _, self, _ ->
                    val st = self?.nativeData as? MysqliStmtState ?: return@PhpMethodMeta PhpValue.PhpBool.FALSE
                    st.resultRowCursor = 0
                    PhpValue.PhpBool.TRUE
                },
                "bind_result" to PhpMethodMeta("bind_result", PhpVisibility.PUBLIC) { _, self, args ->
                    val st = self?.nativeData as? MysqliStmtState ?: return@PhpMethodMeta PhpValue.PhpBool.FALSE
                    st.boundResultRefs.clear()
                    st.boundResultRefs.addAll(args)
                    PhpValue.PhpBool.TRUE
                },
                "fetch" to PhpMethodMeta("fetch", PhpVisibility.PUBLIC) { _, self, _ ->
                    val st = self?.nativeData as? MysqliStmtState ?: return@PhpMethodMeta PhpValue.PhpNull
                    val rs = st.lastResultSet ?: return@PhpMethodMeta PhpValue.PhpNull
                    if (st.resultRowCursor >= rs.rows.size) return@PhpMethodMeta PhpValue.PhpNull
                    val row = rs.rows[st.resultRowCursor++]
                    for (i in st.boundResultRefs.indices) {
                        if (i < row.values.size) {
                            st.boundResultRefs[i].set(MysqliResultState.mysqlValueToPhp(row[i]))
                        }
                    }
                    PhpValue.PhpBool.TRUE
                },
                "reset" to PhpMethodMeta("reset", PhpVisibility.PUBLIC) { _, self, _ ->
                    val st = self?.nativeData as? MysqliStmtState ?: return@PhpMethodMeta PhpValue.PhpBool.FALSE
                    val p = st.prepared ?: return@PhpMethodMeta PhpValue.PhpBool.FALSE
                    try {
                        KphpAsyncBridge.awaitPromise(p.reset(), st.connState.queryTimeoutMs)
                        PhpValue.PhpBool.TRUE
                    } catch (t: Throwable) {
                        if (t is CancellationException || t is Error || t is PhpExitSignal) throw t
                        PhpValue.PhpBool.FALSE
                    }
                },
                "close" to PhpMethodMeta("close", PhpVisibility.PUBLIC) { _, self, _ ->
                    val st = self?.nativeData as? MysqliStmtState ?: return@PhpMethodMeta PhpValue.PhpBool.FALSE
                    st.closed = true
                    st.prepared?.let { p ->
                        try {
                            KphpAsyncBridge.awaitPromise(p.close(), 5_000L)
                        } catch (t: Throwable) {
                            if (t is CancellationException || t is Error || t is PhpExitSignal) throw t
                        }
                    }
                    PhpValue.PhpBool.TRUE
                }
            )
        )
        registerClass(stmtMeta)

        mysqliMeta = PhpClassMeta(
            name = "mysqli",
            ownProperties = linkedMapOf(
                "connect_error" to PhpPropertyMeta("connect_error", PhpVisibility.PUBLIC, defaultValue = PhpValue.PhpNull),
                "connect_errno" to PhpPropertyMeta("connect_errno", PhpVisibility.PUBLIC, defaultValue = PhpValue.PhpInt(0L)),
                "insert_id" to PhpPropertyMeta("insert_id", PhpVisibility.PUBLIC, defaultValue = PhpValue.PhpInt(0L)),
                "affected_rows" to PhpPropertyMeta("affected_rows", PhpVisibility.PUBLIC, defaultValue = PhpValue.PhpInt(0L)),
                "error" to PhpPropertyMeta("error", PhpVisibility.PUBLIC, defaultValue = PhpValue.PhpString.EMPTY),
                "errno" to PhpPropertyMeta("errno", PhpVisibility.PUBLIC, defaultValue = PhpValue.PhpInt(0L)),
                "sqlstate" to PhpPropertyMeta("sqlstate", PhpVisibility.PUBLIC, defaultValue = PhpValue.PhpString.fromString("00000")),
                "field_count" to PhpPropertyMeta("field_count", PhpVisibility.PUBLIC, defaultValue = PhpValue.PhpInt(0L)),
                "server_info" to PhpPropertyMeta("server_info", PhpVisibility.PUBLIC, defaultValue = PhpValue.PhpString.fromString("8.4.0-knode")),
                "server_version" to PhpPropertyMeta("server_version", PhpVisibility.PUBLIC, defaultValue = PhpValue.PhpInt(80400L)),
                "host_info" to PhpPropertyMeta("host_info", PhpVisibility.PUBLIC, defaultValue = PhpValue.PhpString.EMPTY)
            ),
            ownMethods = linkedMapOf(
                "__construct" to PhpMethodMeta("__construct", PhpVisibility.PUBLIC) { ctx, self, args ->
                    val obj = self ?: return@PhpMethodMeta PhpValue.PhpNull
                    if (obj.nativeData !is MysqliConnState) {
                        obj.nativeData = MysqliConnState()
                    }
                    if (args.isNotEmpty()) {
                        realConnect(ctx, obj, args)
                    }
                    PhpValue.PhpNull
                },
                "options" to PhpMethodMeta("options", PhpVisibility.PUBLIC) { _, self, args ->
                    val st = ensureConnState(self) ?: return@PhpMethodMeta PhpValue.PhpBool.FALSE
                    val opt = args.getOrNull(0)?.get()?.toPhpInt()?.toInt() ?: 0
                    val value = args.getOrNull(1)?.get()?.toPhpInt() ?: 0L
                    when (opt) {
                        MYSQLI_OPT_CONNECT_TIMEOUT -> st.connectTimeoutMs = (value * 1000L).coerceAtLeast(100L)
                        MYSQLI_OPT_READ_TIMEOUT -> st.queryTimeoutMs = (value * 1000L).coerceAtLeast(100L)
                    }
                    PhpValue.PhpBool.TRUE
                },
                "real_connect" to PhpMethodMeta("real_connect", PhpVisibility.PUBLIC) { ctx, self, args ->
                    val obj = self ?: return@PhpMethodMeta PhpValue.PhpBool.FALSE
                    PhpValue.PhpBool.of(realConnect(ctx, obj, args))
                },
                "query" to PhpMethodMeta("query", PhpVisibility.PUBLIC) { ctx, self, args ->
                    val obj = self ?: return@PhpMethodMeta PhpValue.PhpBool.FALSE
                    val sql = (args.getOrNull(0)?.get() ?: PhpValue.PhpString.EMPTY).toPhpString(ctx)
                    executeQuery(ctx, obj, sql)
                },
                "real_query" to PhpMethodMeta("real_query", PhpVisibility.PUBLIC) { ctx, self, args ->
                    val obj = self ?: return@PhpMethodMeta PhpValue.PhpBool.FALSE
                    val sql = (args.getOrNull(0)?.get() ?: PhpValue.PhpString.EMPTY).toPhpString(ctx)
                    val res = executeQuery(ctx, obj, sql)
                    PhpValue.PhpBool.of(res !is PhpValue.PhpBool || res.value)
                },
                "multi_query" to PhpMethodMeta("multi_query", PhpVisibility.PUBLIC) { ctx, self, args ->
                    val obj = self ?: return@PhpMethodMeta PhpValue.PhpBool.FALSE
                    val sql = (args.getOrNull(0)?.get() ?: PhpValue.PhpString.EMPTY).toPhpString(ctx)
                    PhpValue.PhpBool.of(executeMultiQuery(ctx, obj, sql))
                },
                "more_results" to PhpMethodMeta("more_results", PhpVisibility.PUBLIC) { _, self, _ ->
                    val st = ensureConnState(self) ?: return@PhpMethodMeta PhpValue.PhpBool.FALSE
                    PhpValue.PhpBool.of(st.pendingMultiResults.isNotEmpty())
                },
                "next_result" to PhpMethodMeta("next_result", PhpVisibility.PUBLIC) { _, self, _ ->
                    val obj = self ?: return@PhpMethodMeta PhpValue.PhpBool.FALSE
                    val st = ensureConnState(obj) ?: return@PhpMethodMeta PhpValue.PhpBool.FALSE
                    PhpValue.PhpBool.of(advanceNextResult(obj, st))
                },
                "store_result" to PhpMethodMeta("store_result", PhpVisibility.PUBLIC) { ctx, self, _ ->
                    val st = ensureConnState(self) ?: return@PhpMethodMeta PhpValue.PhpBool.FALSE
                    consumeCurrentResult(ctx, st)
                },
                "use_result" to PhpMethodMeta("use_result", PhpVisibility.PUBLIC) { ctx, self, _ ->
                    val st = ensureConnState(self) ?: return@PhpMethodMeta PhpValue.PhpBool.FALSE
                    consumeCurrentResult(ctx, st)
                },
                "prepare" to PhpMethodMeta("prepare", PhpVisibility.PUBLIC) { ctx, self, args ->
                    val obj = self ?: return@PhpMethodMeta PhpValue.PhpBool.FALSE
                    val st = ensureConnState(obj) ?: return@PhpMethodMeta PhpValue.PhpBool.FALSE
                    val sql = (args.getOrNull(0)?.get() ?: PhpValue.PhpString.EMPTY).toPhpString(ctx)
                    val stmtObj = createStmtObject(ctx, st)
                    val stmtState = stmtObj.nativeData as MysqliStmtState
                    if (stmtPrepare(ctx, stmtObj, stmtState, sql)) stmtObj else PhpValue.PhpBool.FALSE
                },
                "stmt_init" to PhpMethodMeta("stmt_init", PhpVisibility.PUBLIC) { ctx, self, _ ->
                    val st = ensureConnState(self) ?: return@PhpMethodMeta PhpValue.PhpBool.FALSE
                    createStmtObject(ctx, st)
                },
                "real_escape_string" to PhpMethodMeta("real_escape_string", PhpVisibility.PUBLIC) { ctx, self, args ->
                    val raw = (args.getOrNull(0)?.get() ?: PhpValue.PhpString.EMPTY).toPhpString(ctx)
                    PhpValue.PhpString.fromString(escapeMysqlString(raw))
                },
                "escape_string" to PhpMethodMeta("escape_string", PhpVisibility.PUBLIC) { ctx, self, args ->
                    val raw = (args.getOrNull(0)?.get() ?: PhpValue.PhpString.EMPTY).toPhpString(ctx)
                    PhpValue.PhpString.fromString(escapeMysqlString(raw))
                },
                "select_db" to PhpMethodMeta("select_db", PhpVisibility.PUBLIC) { ctx, self, args ->
                    val obj = self ?: return@PhpMethodMeta PhpValue.PhpBool.FALSE
                    val st = ensureConnState(obj) ?: return@PhpMethodMeta PhpValue.PhpBool.FALSE
                    val conn = st.connection ?: return@PhpMethodMeta PhpValue.PhpBool.FALSE
                    val db = (args.getOrNull(0)?.get() ?: PhpValue.PhpString.EMPTY).toPhpString(ctx)
                    try {
                        KphpAsyncBridge.awaitPromise(conn.selectDatabase(db), st.queryTimeoutMs)
                        clearError(obj, st)
                        PhpValue.PhpBool.TRUE
                    } catch (t: Throwable) {
                        if (t is CancellationException || t is Error || t is PhpExitSignal) throw t
                        recordError(ctx, obj, st, t)
                        PhpValue.PhpBool.FALSE
                    }
                },
                "set_charset" to PhpMethodMeta("set_charset", PhpVisibility.PUBLIC) { ctx, self, args ->
                    val obj = self ?: return@PhpMethodMeta PhpValue.PhpBool.FALSE
                    val st = ensureConnState(obj) ?: return@PhpMethodMeta PhpValue.PhpBool.FALSE
                    val conn = st.connection ?: return@PhpMethodMeta PhpValue.PhpBool.FALSE
                    val cs = (args.getOrNull(0)?.get() ?: PhpValue.PhpString.fromString("utf8mb4")).toPhpString(ctx)
                    try {
                        KphpAsyncBridge.awaitPromise(conn.query("SET NAMES '${escapeMysqlString(cs)}'"), st.queryTimeoutMs)
                        st.charset = cs
                        clearError(obj, st)
                        PhpValue.PhpBool.TRUE
                    } catch (t: Throwable) {
                        if (t is CancellationException || t is Error || t is PhpExitSignal) throw t
                        recordError(ctx, obj, st, t)
                        PhpValue.PhpBool.FALSE
                    }
                },
                "character_set_name" to PhpMethodMeta("character_set_name", PhpVisibility.PUBLIC) { _, self, _ ->
                    val st = ensureConnState(self)
                    PhpValue.PhpString.fromString(st?.charset ?: "utf8mb4")
                },
                "ping" to PhpMethodMeta("ping", PhpVisibility.PUBLIC) { _, self, _ ->
                    val st = ensureConnState(self) ?: return@PhpMethodMeta PhpValue.PhpBool.FALSE
                    val conn = st.connection ?: return@PhpMethodMeta PhpValue.PhpBool.FALSE
                    try {
                        KphpAsyncBridge.awaitPromise(conn.ping(), st.queryTimeoutMs)
                        PhpValue.PhpBool.TRUE
                    } catch (t: Throwable) {
                        if (t is CancellationException || t is Error || t is PhpExitSignal) throw t
                        PhpValue.PhpBool.FALSE
                    }
                },
                "begin_transaction" to PhpMethodMeta("begin_transaction", PhpVisibility.PUBLIC) { ctx, self, _ ->
                    runTxCommand(ctx, self, "START TRANSACTION", inTx = true)
                },
                "commit" to PhpMethodMeta("commit", PhpVisibility.PUBLIC) { ctx, self, _ ->
                    runTxCommand(ctx, self, "COMMIT", inTx = false)
                },
                "rollback" to PhpMethodMeta("rollback", PhpVisibility.PUBLIC) { ctx, self, _ ->
                    runTxCommand(ctx, self, "ROLLBACK", inTx = false)
                },
                "autocommit" to PhpMethodMeta("autocommit", PhpVisibility.PUBLIC) { ctx, self, args ->
                    val on = args.getOrNull(0)?.get()?.isTruthy() == true
                    runTxCommand(ctx, self, "SET autocommit=${if (on) 1 else 0}", inTx = !on)
                },
                "close" to PhpMethodMeta("close", PhpVisibility.PUBLIC) { _, self, _ ->
                    val st = ensureConnState(self) ?: return@PhpMethodMeta PhpValue.PhpBool.TRUE
                    closeConnState(st)
                    PhpValue.PhpBool.TRUE
                }
            )
        )
        registerClass(mysqliMeta)

        // Procedural functions
        registerFunction("mysqli_init", PhpFunction("mysqli_init") { ctx, _ ->
            PhpValue.PhpObject(mysqliMeta, ctx, MysqliConnState())
        })

        registerFunction("mysqli_options", PhpFunction("mysqli_options") { ctx, args ->
            val obj = args.getOrNull(0)?.get() as? PhpValue.PhpObject ?: return@PhpFunction PhpValue.PhpBool.FALSE
            ctx.callMethod(obj, "options", args.drop(1))
        })

        registerFunction("mysqli_connect", PhpFunction("mysqli_connect") { ctx, args ->
            val obj = PhpValue.PhpObject(mysqliMeta, ctx, MysqliConnState())
            if (realConnect(ctx, obj, args)) obj else PhpValue.PhpBool.FALSE
        })

        registerFunction("mysqli_real_connect", PhpFunction("mysqli_real_connect") { ctx, args ->
            val obj = args.getOrNull(0)?.get() as? PhpValue.PhpObject ?: return@PhpFunction PhpValue.PhpBool.FALSE
            PhpValue.PhpBool.of(realConnect(ctx, obj, args.drop(1)))
        })

        registerFunction("mysqli_close", PhpFunction("mysqli_close") { ctx, args ->
            val obj = args.getOrNull(0)?.get() as? PhpValue.PhpObject ?: return@PhpFunction PhpValue.PhpBool.FALSE
            ctx.callMethod(obj, "close")
        })

        registerFunction("mysqli_ping", PhpFunction("mysqli_ping") { ctx, args ->
            val obj = args.getOrNull(0)?.get() as? PhpValue.PhpObject ?: return@PhpFunction PhpValue.PhpBool.FALSE
            ctx.callMethod(obj, "ping")
        })

        registerFunction("mysqli_select_db", PhpFunction("mysqli_select_db") { ctx, args ->
            val obj = args.getOrNull(0)?.get() as? PhpValue.PhpObject ?: return@PhpFunction PhpValue.PhpBool.FALSE
            ctx.callMethod(obj, "select_db", args.drop(1))
        })

        registerFunction("mysqli_set_charset", PhpFunction("mysqli_set_charset") { ctx, args ->
            val obj = args.getOrNull(0)?.get() as? PhpValue.PhpObject ?: return@PhpFunction PhpValue.PhpBool.FALSE
            ctx.callMethod(obj, "set_charset", args.drop(1))
        })

        registerFunction("mysqli_character_set_name", PhpFunction("mysqli_character_set_name") { ctx, args ->
            val obj = args.getOrNull(0)?.get() as? PhpValue.PhpObject ?: return@PhpFunction PhpValue.PhpString.fromString("utf8mb4")
            ctx.callMethod(obj, "character_set_name")
        })

        registerFunction("mysqli_query", PhpFunction("mysqli_query") { ctx, args ->
            val obj = args.getOrNull(0)?.get() as? PhpValue.PhpObject ?: return@PhpFunction PhpValue.PhpBool.FALSE
            ctx.callMethod(obj, "query", args.drop(1))
        })

        registerFunction("mysqli_real_query", PhpFunction("mysqli_real_query") { ctx, args ->
            val obj = args.getOrNull(0)?.get() as? PhpValue.PhpObject ?: return@PhpFunction PhpValue.PhpBool.FALSE
            ctx.callMethod(obj, "real_query", args.drop(1))
        })

        registerFunction("mysqli_prepare", PhpFunction("mysqli_prepare") { ctx, args ->
            val obj = args.getOrNull(0)?.get() as? PhpValue.PhpObject ?: return@PhpFunction PhpValue.PhpBool.FALSE
            ctx.callMethod(obj, "prepare", args.drop(1))
        })

        registerFunction("mysqli_stmt_init", PhpFunction("mysqli_stmt_init") { ctx, args ->
            val obj = args.getOrNull(0)?.get() as? PhpValue.PhpObject ?: return@PhpFunction PhpValue.PhpBool.FALSE
            ctx.callMethod(obj, "stmt_init")
        })

        registerFunction("mysqli_stmt_prepare", PhpFunction("mysqli_stmt_prepare") { ctx, args ->
            val stmt = args.getOrNull(0)?.get() as? PhpValue.PhpObject ?: return@PhpFunction PhpValue.PhpBool.FALSE
            ctx.callMethod(stmt, "prepare", args.drop(1))
        })

        registerFunction("mysqli_stmt_bind_param", PhpFunction("mysqli_stmt_bind_param") { ctx, args ->
            val stmt = args.getOrNull(0)?.get() as? PhpValue.PhpObject ?: return@PhpFunction PhpValue.PhpBool.FALSE
            ctx.callMethod(stmt, "bind_param", args.drop(1))
        })

        registerFunction("mysqli_stmt_execute", PhpFunction("mysqli_stmt_execute") { ctx, args ->
            val stmt = args.getOrNull(0)?.get() as? PhpValue.PhpObject ?: return@PhpFunction PhpValue.PhpBool.FALSE
            ctx.callMethod(stmt, "execute", args.drop(1))
        })

        registerFunction("mysqli_stmt_get_result", PhpFunction("mysqli_stmt_get_result") { ctx, args ->
            val stmt = args.getOrNull(0)?.get() as? PhpValue.PhpObject ?: return@PhpFunction PhpValue.PhpBool.FALSE
            ctx.callMethod(stmt, "get_result")
        })

        registerFunction("mysqli_stmt_store_result", PhpFunction("mysqli_stmt_store_result") { ctx, args ->
            val stmt = args.getOrNull(0)?.get() as? PhpValue.PhpObject ?: return@PhpFunction PhpValue.PhpBool.FALSE
            ctx.callMethod(stmt, "store_result")
        })

        registerFunction("mysqli_stmt_bind_result", PhpFunction("mysqli_stmt_bind_result") { ctx, args ->
            val stmt = args.getOrNull(0)?.get() as? PhpValue.PhpObject ?: return@PhpFunction PhpValue.PhpBool.FALSE
            ctx.callMethod(stmt, "bind_result", args.drop(1))
        })

        registerFunction("mysqli_stmt_fetch", PhpFunction("mysqli_stmt_fetch") { ctx, args ->
            val stmt = args.getOrNull(0)?.get() as? PhpValue.PhpObject ?: return@PhpFunction PhpValue.PhpNull
            ctx.callMethod(stmt, "fetch")
        })

        registerFunction("mysqli_stmt_close", PhpFunction("mysqli_stmt_close") { ctx, args ->
            val stmt = args.getOrNull(0)?.get() as? PhpValue.PhpObject ?: return@PhpFunction PhpValue.PhpBool.FALSE
            ctx.callMethod(stmt, "close")
        })

        registerFunction("mysqli_stmt_reset", PhpFunction("mysqli_stmt_reset") { ctx, args ->
            val stmt = args.getOrNull(0)?.get() as? PhpValue.PhpObject ?: return@PhpFunction PhpValue.PhpBool.FALSE
            ctx.callMethod(stmt, "reset")
        })

        registerFunction("mysqli_stmt_affected_rows", PhpFunction("mysqli_stmt_affected_rows") { _, args ->
            val stmt = args.getOrNull(0)?.get() as? PhpValue.PhpObject
            PhpValue.PhpInt((stmt?.nativeData as? MysqliStmtState)?.affectedRows ?: 0L)
        })

        registerFunction("mysqli_stmt_insert_id", PhpFunction("mysqli_stmt_insert_id") { _, args ->
            val stmt = args.getOrNull(0)?.get() as? PhpValue.PhpObject
            PhpValue.PhpInt((stmt?.nativeData as? MysqliStmtState)?.insertId ?: 0L)
        })

        registerFunction("mysqli_stmt_num_rows", PhpFunction("mysqli_stmt_num_rows") { _, args ->
            val stmt = args.getOrNull(0)?.get() as? PhpValue.PhpObject
            PhpValue.PhpInt((stmt?.nativeData as? MysqliStmtState)?.numRows ?: 0L)
        })

        registerFunction("mysqli_stmt_error", PhpFunction("mysqli_stmt_error") { _, args ->
            val stmt = args.getOrNull(0)?.get() as? PhpValue.PhpObject
            PhpValue.PhpString.fromString((stmt?.nativeData as? MysqliStmtState)?.error ?: "")
        })

        registerFunction("mysqli_stmt_errno", PhpFunction("mysqli_stmt_errno") { _, args ->
            val stmt = args.getOrNull(0)?.get() as? PhpValue.PhpObject
            PhpValue.PhpInt(((stmt?.nativeData as? MysqliStmtState)?.errno ?: 0).toLong())
        })

        registerFunction("mysqli_fetch_assoc", PhpFunction("mysqli_fetch_assoc") { _, args ->
            fetchAssoc(args.getOrNull(0)?.get() as? PhpValue.PhpObject)
        })

        registerFunction("mysqli_fetch_row", PhpFunction("mysqli_fetch_row") { _, args ->
            fetchRow(args.getOrNull(0)?.get() as? PhpValue.PhpObject)
        })

        registerFunction("mysqli_fetch_array", PhpFunction("mysqli_fetch_array") { _, args ->
            val mode = args.getOrNull(1)?.get()?.toPhpInt()?.toInt() ?: MYSQLI_BOTH
            fetchArray(args.getOrNull(0)?.get() as? PhpValue.PhpObject, mode)
        })

        registerFunction("mysqli_fetch_object", PhpFunction("mysqli_fetch_object") { ctx, args ->
            val clsName = args.getOrNull(1)?.get()?.takeIf { it !is PhpValue.PhpNull }?.toPhpString(ctx) ?: "stdClass"
            val ctorArgs = (args.getOrNull(2)?.get() as? PhpValue.PhpArray)?.values()?.map { PhpLiteralCell(it) } ?: emptyList()
            fetchObject(ctx, args.getOrNull(0)?.get() as? PhpValue.PhpObject, clsName, ctorArgs)
        })

        registerFunction("mysqli_fetch_all", PhpFunction("mysqli_fetch_all") { _, args ->
            val mode = args.getOrNull(1)?.get()?.toPhpInt()?.toInt() ?: MYSQLI_NUM
            fetchAll(args.getOrNull(0)?.get() as? PhpValue.PhpObject, mode)
        })

        registerFunction("mysqli_fetch_field", PhpFunction("mysqli_fetch_field") { ctx, args ->
            fetchField(ctx, args.getOrNull(0)?.get() as? PhpValue.PhpObject)
        })

        registerFunction("mysqli_fetch_fields", PhpFunction("mysqli_fetch_fields") { ctx, args ->
            fetchFields(ctx, args.getOrNull(0)?.get() as? PhpValue.PhpObject)
        })

        registerFunction("mysqli_data_seek", PhpFunction("mysqli_data_seek") { _, args ->
            val res = args.getOrNull(0)?.get() as? PhpValue.PhpObject ?: return@PhpFunction PhpValue.PhpBool.FALSE
            val st = res.nativeData as? MysqliResultState ?: return@PhpFunction PhpValue.PhpBool.FALSE
            PhpValue.PhpBool.of(st.seekRow(args.getOrNull(1)?.get()?.toPhpInt()?.toInt() ?: 0))
        })

        registerFunction("mysqli_free_result", PhpFunction("mysqli_free_result") { _, args ->
            val res = args.getOrNull(0)?.get() as? PhpValue.PhpObject
            (res?.nativeData as? MysqliResultState)?.freed = true
            PhpValue.PhpNull
        })

        registerFunction("mysqli_num_rows", PhpFunction("mysqli_num_rows") { _, args ->
            val res = args.getOrNull(0)?.get() as? PhpValue.PhpObject
            PhpValue.PhpInt(((res?.nativeData as? MysqliResultState)?.numRows ?: 0).toLong())
        })

        registerFunction("mysqli_num_fields", PhpFunction("mysqli_num_fields") { _, args ->
            val res = args.getOrNull(0)?.get() as? PhpValue.PhpObject
            PhpValue.PhpInt(((res?.nativeData as? MysqliResultState)?.fieldCount ?: 0).toLong())
        })

        val escapeFn = PhpFunction("mysqli_real_escape_string") { ctx, args ->
            val raw = (args.getOrNull(1)?.get() ?: PhpValue.PhpString.EMPTY).toPhpString(ctx)
            PhpValue.PhpString.fromString(escapeMysqlString(raw))
        }
        registerFunction("mysqli_real_escape_string", escapeFn)
        registerFunction("mysqli_escape_string", PhpFunction("mysqli_escape_string", invoker = escapeFn.invoker))

        registerFunction("mysqli_insert_id", PhpFunction("mysqli_insert_id") { _, args ->
            val obj = args.getOrNull(0)?.get() as? PhpValue.PhpObject
            PhpValue.PhpInt(ensureConnState(obj)?.insertId ?: 0L)
        })

        registerFunction("mysqli_affected_rows", PhpFunction("mysqli_affected_rows") { _, args ->
            val obj = args.getOrNull(0)?.get() as? PhpValue.PhpObject
            PhpValue.PhpInt(ensureConnState(obj)?.affectedRows ?: 0L)
        })

        registerFunction("mysqli_field_count", PhpFunction("mysqli_field_count") { _, args ->
            val obj = args.getOrNull(0)?.get() as? PhpValue.PhpObject
            PhpValue.PhpInt((ensureConnState(obj)?.fieldCount ?: 0).toLong())
        })

        registerFunction("mysqli_error", PhpFunction("mysqli_error") { _, args ->
            val obj = args.getOrNull(0)?.get() as? PhpValue.PhpObject
            PhpValue.PhpString.fromString(ensureConnState(obj)?.error ?: "")
        })

        registerFunction("mysqli_errno", PhpFunction("mysqli_errno") { _, args ->
            val obj = args.getOrNull(0)?.get() as? PhpValue.PhpObject
            PhpValue.PhpInt((ensureConnState(obj)?.errno ?: 0).toLong())
        })

        registerFunction("mysqli_connect_errno", PhpFunction("mysqli_connect_errno") { ctx, _ ->
            PhpValue.PhpInt(((ctx.internalVars[LAST_CONN_ERRNO_KEY] as? Int) ?: 0).toLong())
        })

        registerFunction("mysqli_connect_error", PhpFunction("mysqli_connect_error") { ctx, _ ->
            (ctx.internalVars[LAST_CONN_ERROR_KEY] as? String)?.let { PhpValue.PhpString.fromString(it) } ?: PhpValue.PhpNull
        })

        registerFunction("mysqli_sqlstate", PhpFunction("mysqli_sqlstate") { _, args ->
            val obj = args.getOrNull(0)?.get() as? PhpValue.PhpObject
            PhpValue.PhpString.fromString(ensureConnState(obj)?.sqlState ?: "00000")
        })

        registerFunction("mysqli_begin_transaction", PhpFunction("mysqli_begin_transaction") { ctx, args ->
            val obj = args.getOrNull(0)?.get() as? PhpValue.PhpObject
            runTxCommand(ctx, obj, "START TRANSACTION", inTx = true)
        })

        registerFunction("mysqli_commit", PhpFunction("mysqli_commit") { ctx, args ->
            val obj = args.getOrNull(0)?.get() as? PhpValue.PhpObject
            runTxCommand(ctx, obj, "COMMIT", inTx = false)
        })

        registerFunction("mysqli_rollback", PhpFunction("mysqli_rollback") { ctx, args ->
            val obj = args.getOrNull(0)?.get() as? PhpValue.PhpObject
            runTxCommand(ctx, obj, "ROLLBACK", inTx = false)
        })

        registerFunction("mysqli_autocommit", PhpFunction("mysqli_autocommit") { ctx, args ->
            val obj = args.getOrNull(0)?.get() as? PhpValue.PhpObject
            val on = args.getOrNull(1)?.get()?.isTruthy() == true
            runTxCommand(ctx, obj, "SET autocommit=${if (on) 1 else 0}", inTx = !on)
        })

        registerFunction("mysqli_report", PhpFunction("mysqli_report") { ctx, args ->
            ctx.internalVars[REPORT_MODE_KEY] = args.getOrNull(0)?.get()?.toPhpInt()?.toInt() ?: 0
            PhpValue.PhpBool.TRUE
        })

        registerFunction("mysqli_multi_query", PhpFunction("mysqli_multi_query") { ctx, args ->
            val obj = args.getOrNull(0)?.get() as? PhpValue.PhpObject ?: return@PhpFunction PhpValue.PhpBool.FALSE
            ctx.callMethod(obj, "multi_query", args.drop(1))
        })
        registerFunction("mysqli_more_results", PhpFunction("mysqli_more_results") { _, args ->
            val obj = args.getOrNull(0)?.get() as? PhpValue.PhpObject ?: return@PhpFunction PhpValue.PhpBool.FALSE
            val st = ensureConnState(obj) ?: return@PhpFunction PhpValue.PhpBool.FALSE
            PhpValue.PhpBool.of(st.pendingMultiResults.isNotEmpty())
        })
        registerFunction("mysqli_next_result", PhpFunction("mysqli_next_result") { _, args ->
            val obj = args.getOrNull(0)?.get() as? PhpValue.PhpObject ?: return@PhpFunction PhpValue.PhpBool.FALSE
            val st = ensureConnState(obj) ?: return@PhpFunction PhpValue.PhpBool.FALSE
            PhpValue.PhpBool.of(advanceNextResult(obj, st))
        })
        registerFunction("mysqli_store_result", PhpFunction("mysqli_store_result") { ctx, args ->
            val obj = args.getOrNull(0)?.get() as? PhpValue.PhpObject ?: return@PhpFunction PhpValue.PhpBool.FALSE
            val st = ensureConnState(obj) ?: return@PhpFunction PhpValue.PhpBool.FALSE
            consumeCurrentResult(ctx, st)
        })
        registerFunction("mysqli_use_result", PhpFunction("mysqli_use_result") { ctx, args ->
            val obj = args.getOrNull(0)?.get() as? PhpValue.PhpObject ?: return@PhpFunction PhpValue.PhpBool.FALSE
            val st = ensureConnState(obj) ?: return@PhpFunction PhpValue.PhpBool.FALSE
            consumeCurrentResult(ctx, st)
        })
        registerFunction("mysqli_get_server_info", PhpFunction("mysqli_get_server_info") { _, args ->
            val st = ensureConnState(args.getOrNull(0)?.get() as? PhpValue.PhpObject)
            PhpValue.PhpString.fromString(st?.connection?.serverVersion?.ifEmpty { "8.4.0-knode" } ?: "8.4.0-knode")
        })
        registerFunction("mysqli_get_server_version", PhpFunction("mysqli_get_server_version") { _, _ -> PhpValue.PhpInt(80400L) })
        registerFunction("mysqli_get_client_info", PhpFunction("mysqli_get_client_info") { _, _ -> PhpValue.PhpString.fromString("mysqlnd 8.5.0-knode") })
        registerFunction("mysqli_get_client_version", PhpFunction("mysqli_get_client_version") { _, _ -> PhpValue.PhpInt(80500L) })
    }

    private fun ensureConnState(obj: PhpValue.PhpObject?): MysqliConnState? {
        if (obj == null) return null
        val existing = obj.nativeData as? MysqliConnState
        if (existing != null) return existing
        val created = MysqliConnState()
        obj.nativeData = created
        return created
    }

    private fun realConnect(ctx: PhpContext, obj: PhpValue.PhpObject, args: List<PhpReference>): Boolean {
        val st = ensureConnState(obj) ?: return false
        var rawHost = args.getOrNull(0)?.get()?.takeIf { it !is PhpValue.PhpNull }?.toPhpString(ctx)?.ifBlank { "127.0.0.1" } ?: "127.0.0.1"
        val user = args.getOrNull(1)?.get()?.takeIf { it !is PhpValue.PhpNull }?.toPhpString(ctx) ?: "root"
        val password = args.getOrNull(2)?.get()?.takeIf { it !is PhpValue.PhpNull }?.toPhpString(ctx) ?: ""
        val database = args.getOrNull(3)?.get()?.takeIf { it !is PhpValue.PhpNull }?.toPhpString(ctx)?.ifBlank { null }
        var port = args.getOrNull(4)?.get()?.takeIf { it !is PhpValue.PhpNull }?.toPhpInt()?.toInt() ?: 3306

        if (':' in rawHost && !rawHost.startsWith("[")) {
            val parts = rawHost.split(':', limit = 2)
            rawHost = parts[0].ifBlank { "127.0.0.1" }
            parts.getOrNull(1)?.toIntOrNull()?.let { port = it }
        }
        if (rawHost.equals("localhost", ignoreCase = true)) {
            rawHost = "127.0.0.1"
        }

        val opts = MysqlConnectOptions(
            host = rawHost,
            port = port,
            user = user,
            password = password,
            database = database,
            security = st.securityMode,
            connectTimeoutMs = st.connectTimeoutMs,
            queryTimeoutMs = st.queryTimeoutMs
        )
        val conn = MysqlConnection(opts)
        return try {
            KphpAsyncBridge.awaitPromise(conn.connect(), st.connectTimeoutMs)
            st.connection = conn
            st.host = rawHost
            st.port = port
            st.connectError = null
            st.connectErrno = 0
            st.error = ""
            st.errno = 0
            ctx.internalVars[LAST_CONN_ERRNO_KEY] = 0
            ctx.internalVars[LAST_CONN_ERROR_KEY] = null
            obj.writePropertyRaw("connect_error", PhpValue.PhpNull)
            obj.writePropertyRaw("connect_errno", PhpValue.PhpInt(0L))
            obj.writePropertyRaw("error", PhpValue.PhpString.EMPTY)
            obj.writePropertyRaw("errno", PhpValue.PhpInt(0L))
            obj.writePropertyRaw("server_info", PhpValue.PhpString.fromString(conn.serverVersion.ifEmpty { "8.4.0-knode" }))
            obj.writePropertyRaw("host_info", PhpValue.PhpString.fromString("$rawHost via TCP/IP"))
            ctx.registerCleanup { closeConnState(st) }
            true
        } catch (t: Throwable) {
            if (t is CancellationException || t is Error || t is PhpExitSignal) throw t
            val msg = t.message ?: "Connection failed"
            val code = (t as? MysqlException)?.errorCode?.takeIf { it != 0 } ?: 2002
            st.connectError = msg
            st.connectErrno = code
            st.error = msg
            st.errno = code
            ctx.internalVars[LAST_CONN_ERRNO_KEY] = code
            ctx.internalVars[LAST_CONN_ERROR_KEY] = msg
            obj.writePropertyRaw("connect_error", PhpValue.PhpString.fromString(msg))
            obj.writePropertyRaw("connect_errno", PhpValue.PhpInt(code.toLong()))
            obj.writePropertyRaw("error", PhpValue.PhpString.fromString(msg))
            obj.writePropertyRaw("errno", PhpValue.PhpInt(code.toLong()))
            maybeThrowStrict(ctx, msg, code)
            false
        }
    }

    private fun executeQuery(ctx: PhpContext, obj: PhpValue.PhpObject, sql: String): PhpValue {
        val st = ensureConnState(obj) ?: return PhpValue.PhpBool.FALSE
        val conn = st.connection ?: return PhpValue.PhpBool.FALSE
        return try {
            val rs = KphpAsyncBridge.awaitPromise(conn.query(sql), st.queryTimeoutMs)
            st.pendingMultiResults.clear()
            st.pendingMultiResults.addAll(rs.moreResults)
            st.currentMultiResult = rs
            syncConnMetrics(obj, st, rs)
            if (rs.columns.isNotEmpty()) {
                createResultObject(ctx, rs)
            } else {
                PhpValue.PhpBool.TRUE
            }
        } catch (t: Throwable) {
            if (t is CancellationException || t is Error || t is PhpExitSignal) throw t
            recordError(ctx, obj, st, t)
            PhpValue.PhpBool.FALSE
        }
    }

    private fun executeMultiQuery(ctx: PhpContext, obj: PhpValue.PhpObject, sql: String): Boolean {
        val st = ensureConnState(obj) ?: return false
        val conn = st.connection ?: return false
        return try {
            val rs = KphpAsyncBridge.awaitPromise(conn.query(sql), st.queryTimeoutMs)
            st.pendingMultiResults.clear()
            st.pendingMultiResults.addAll(rs.moreResults)
            st.currentMultiResult = rs
            syncConnMetrics(obj, st, rs)
            true
        } catch (t: Throwable) {
            if (t is CancellationException || t is Error || t is PhpExitSignal) throw t
            recordError(ctx, obj, st, t)
            false
        }
    }

    private fun advanceNextResult(obj: PhpValue.PhpObject, st: MysqliConnState): Boolean {
        val next = st.pendingMultiResults.removeFirstOrNull() ?: run {
            st.currentMultiResult = null
            return false
        }
        st.currentMultiResult = next
        syncConnMetrics(obj, st, next)
        return true
    }

    private fun consumeCurrentResult(ctx: PhpContext, st: MysqliConnState): PhpValue {
        val rs = st.currentMultiResult ?: return PhpValue.PhpBool.FALSE
        st.currentMultiResult = null
        return if (rs.columns.isNotEmpty()) createResultObject(ctx, rs) else PhpValue.PhpBool.FALSE
    }

    private fun createStmtObject(ctx: PhpContext, connState: MysqliConnState): PhpValue.PhpObject =
        PhpValue.PhpObject(stmtMeta, ctx, MysqliStmtState(connState))

    private fun stmtPrepare(ctx: PhpContext, stmtObj: PhpValue.PhpObject, st: MysqliStmtState, sql: String): Boolean {
        val conn = st.connState.connection ?: return false
        return try {
            val prep = KphpAsyncBridge.awaitPromise(conn.prepare(sql), st.connState.queryTimeoutMs)
            st.prepared = prep
            st.error = ""
            st.errno = 0
            st.sqlState = "00000"
            stmtObj.writePropertyRaw("error", PhpValue.PhpString.EMPTY)
            stmtObj.writePropertyRaw("errno", PhpValue.PhpInt(0L))
            true
        } catch (t: Throwable) {
            if (t is CancellationException || t is Error || t is PhpExitSignal) throw t
            val msg = t.message ?: "Prepare failed"
            val code = (t as? MysqlException)?.errorCode?.takeIf { it != 0 } ?: 1064
            st.error = msg
            st.errno = code
            st.sqlState = (t as? MysqlException)?.sqlState ?: "HY000"
            stmtObj.writePropertyRaw("error", PhpValue.PhpString.fromString(msg))
            stmtObj.writePropertyRaw("errno", PhpValue.PhpInt(code.toLong()))
            maybeThrowStrict(ctx, msg, code)
            false
        }
    }

    private fun stmtExecute(
        ctx: PhpContext,
        stmtObj: PhpValue.PhpObject,
        st: MysqliStmtState,
        extraParams: PhpValue.PhpArray?
    ): Boolean {
        val prep = st.prepared ?: return false
        val params = if (extraParams != null) {
            extraParams.values().map { phpValueToMysqlParam(ctx, it, null) }
        } else {
            st.boundParamRefs.mapIndexed { idx, ref ->
                val typeChar = st.paramTypes.getOrNull(idx)
                phpValueToMysqlParam(ctx, ref.get(), typeChar)
            }
        }
        return try {
            val rs = KphpAsyncBridge.awaitPromise(prep.execute(params), st.connState.queryTimeoutMs)
            st.lastResultSet = rs
            st.resultRowCursor = 0
            st.affectedRows = rs.affectedRows
            st.insertId = rs.lastInsertId
            st.numRows = rs.rows.size.toLong()
            st.error = ""
            st.errno = 0
            st.connState.affectedRows = rs.affectedRows
            st.connState.insertId = rs.lastInsertId
            stmtObj.writePropertyRaw("affected_rows", PhpValue.PhpInt(rs.affectedRows))
            stmtObj.writePropertyRaw("insert_id", PhpValue.PhpInt(rs.lastInsertId))
            stmtObj.writePropertyRaw("num_rows", PhpValue.PhpInt(rs.rows.size.toLong()))
            stmtObj.writePropertyRaw("error", PhpValue.PhpString.EMPTY)
            stmtObj.writePropertyRaw("errno", PhpValue.PhpInt(0L))
            true
        } catch (t: Throwable) {
            if (t is CancellationException || t is Error || t is PhpExitSignal) throw t
            val msg = t.message ?: "Execute failed"
            val code = (t as? MysqlException)?.errorCode?.takeIf { it != 0 } ?: 1064
            st.error = msg
            st.errno = code
            stmtObj.writePropertyRaw("error", PhpValue.PhpString.fromString(msg))
            stmtObj.writePropertyRaw("errno", PhpValue.PhpInt(code.toLong()))
            maybeThrowStrict(ctx, msg, code)
            false
        }
    }

    private fun runTxCommand(ctx: PhpContext, obj: PhpValue.PhpObject?, sql: String, inTx: Boolean): PhpValue.PhpBool {
        val st = ensureConnState(obj) ?: return PhpValue.PhpBool.FALSE
        val conn = st.connection ?: return PhpValue.PhpBool.FALSE
        return try {
            KphpAsyncBridge.awaitPromise(conn.query(sql), st.queryTimeoutMs)
            st.inTransaction = inTx
            if (obj != null) clearError(obj, st)
            PhpValue.PhpBool.TRUE
        } catch (t: Throwable) {
            if (t is CancellationException || t is Error || t is PhpExitSignal) throw t
            if (obj != null) recordError(ctx, obj, st, t)
            PhpValue.PhpBool.FALSE
        }
    }

    private fun createResultObject(ctx: PhpContext, rs: MysqlResultSet): PhpValue.PhpObject {
        val obj = PhpValue.PhpObject(resultMeta, ctx, MysqliResultState(rs))
        obj.writePropertyRaw("num_rows", PhpValue.PhpInt(rs.rows.size.toLong()))
        obj.writePropertyRaw("field_count", PhpValue.PhpInt(rs.columns.size.toLong()))
        return obj
    }

    private fun fetchAssoc(resObj: PhpValue.PhpObject?): PhpValue {
        val st = resObj?.nativeData as? MysqliResultState ?: return PhpValue.PhpNull
        val row = st.nextRow() ?: return PhpValue.PhpNull
        return rowToAssoc(row)
    }

    private fun fetchRow(resObj: PhpValue.PhpObject?): PhpValue {
        val st = resObj?.nativeData as? MysqliResultState ?: return PhpValue.PhpNull
        val row = st.nextRow() ?: return PhpValue.PhpNull
        return rowToNum(row)
    }

    private fun fetchArray(resObj: PhpValue.PhpObject?, mode: Int): PhpValue {
        val st = resObj?.nativeData as? MysqliResultState ?: return PhpValue.PhpNull
        val row = st.nextRow() ?: return PhpValue.PhpNull
        return when (mode) {
            MYSQLI_ASSOC -> rowToAssoc(row)
            MYSQLI_NUM -> rowToNum(row)
            else -> rowToBoth(row)
        }
    }

    private fun fetchAll(resObj: PhpValue.PhpObject?, mode: Int): PhpValue.PhpArray {
        val st = resObj?.nativeData as? MysqliResultState ?: return PhpValue.PhpArray()
        val out = PhpValue.PhpArray()
        while (true) {
            val row = st.nextRow() ?: break
            val item = when (mode) {
                MYSQLI_ASSOC -> rowToAssoc(row)
                MYSQLI_BOTH -> rowToBoth(row)
                else -> rowToNum(row)
            }
            out.append(item)
        }
        return out
    }

    private fun fetchObject(
        ctx: PhpContext,
        resObj: PhpValue.PhpObject?,
        className: String,
        ctorArgs: List<PhpReference>
    ): PhpValue {
        val st = resObj?.nativeData as? MysqliResultState ?: return PhpValue.PhpNull
        val row = st.nextRow() ?: return PhpValue.PhpNull
        val cls = ctx.resolveClass(className, className)
        val obj = cls.instantiate(ctx, ctorArgs)
        for (i in row.columns.indices) {
            obj.writePropertyRaw(row.columns[i].name, MysqliResultState.mysqlValueToPhp(row.values.getOrNull(i)))
        }
        return obj
    }

    private fun fetchField(ctx: PhpContext, resObj: PhpValue.PhpObject?): PhpValue {
        val st = resObj?.nativeData as? MysqliResultState ?: return PhpValue.PhpBool.FALSE
        val col = st.nextColumn() ?: return PhpValue.PhpBool.FALSE
        resObj.writePropertyRaw("current_field", PhpValue.PhpInt(st.fieldIndex.toLong()))
        return columnMetaToObject(ctx, col)
    }

    private fun fetchFields(ctx: PhpContext, resObj: PhpValue.PhpObject?): PhpValue.PhpArray {
        val st = resObj?.nativeData as? MysqliResultState ?: return PhpValue.PhpArray()
        val out = PhpValue.PhpArray()
        for (col in st.resultSet.columns) {
            out.append(columnMetaToObject(ctx, col))
        }
        return out
    }

    private fun columnMetaToObject(ctx: PhpContext, col: com.nexustools.knode.mysql.MysqlColumnDefinition): PhpValue.PhpObject {
        val obj = ctx.createObject("stdclass")
        obj.writePropertyRaw("name", PhpValue.PhpString.fromString(col.name))
        obj.writePropertyRaw("orgname", PhpValue.PhpString.fromString(col.orgName))
        obj.writePropertyRaw("table", PhpValue.PhpString.fromString(col.table))
        obj.writePropertyRaw("orgtable", PhpValue.PhpString.fromString(col.orgTable))
        obj.writePropertyRaw("db", PhpValue.PhpString.fromString(col.schema))
        obj.writePropertyRaw("catalog", PhpValue.PhpString.fromString(col.catalog))
        obj.writePropertyRaw("length", PhpValue.PhpInt(col.columnLength))
        obj.writePropertyRaw("charsetnr", PhpValue.PhpInt(col.characterSet.toLong()))
        obj.writePropertyRaw("flags", PhpValue.PhpInt(col.flags.toLong()))
        obj.writePropertyRaw("type", PhpValue.PhpInt(col.columnType.code.toLong()))
        obj.writePropertyRaw("decimals", PhpValue.PhpInt(col.decimals.toLong()))
        return obj
    }

    private fun rowToAssoc(row: MysqlRow): PhpValue.PhpArray {
        val arr = PhpValue.PhpArray(row.columns.size)
        for (i in row.columns.indices) {
            arr[row.columns[i].name] = MysqliResultState.mysqlValueToPhp(row.values.getOrNull(i))
        }
        return arr
    }

    private fun rowToNum(row: MysqlRow): PhpValue.PhpArray {
        val arr = PhpValue.PhpArray(row.columns.size)
        for (i in row.columns.indices) {
            arr[i.toLong()] = MysqliResultState.mysqlValueToPhp(row.values.getOrNull(i))
        }
        return arr
    }

    private fun rowToBoth(row: MysqlRow): PhpValue.PhpArray {
        val arr = PhpValue.PhpArray(row.columns.size * 2)
        for (i in row.columns.indices) {
            val v = MysqliResultState.mysqlValueToPhp(row.values.getOrNull(i))
            arr[i.toLong()] = v
            arr[row.columns[i].name] = v
        }
        return arr
    }

    private fun phpValueToMysqlParam(ctx: PhpContext, value: PhpValue, typeHint: Char?): Any? {
        if (value is PhpValue.PhpNull) return null
        return when (typeHint) {
            'i' -> value.toPhpInt()
            'd' -> value.toPhpFloat()
            'b' -> value.toPhpBytes()
            's' -> value.toPhpString(ctx)
            else -> when (value) {
                is PhpValue.PhpBool -> if (value.value) 1L else 0L
                is PhpValue.PhpInt -> value.value
                is PhpValue.PhpFloat -> value.value
                is PhpValue.PhpString -> value.asUtf8String()
                else -> value.toPhpString(ctx)
            }
        }
    }

    private fun syncConnMetrics(obj: PhpValue.PhpObject, st: MysqliConnState, rs: MysqlResultSet) {
        st.insertId = rs.lastInsertId
        st.affectedRows = rs.affectedRows
        st.fieldCount = rs.columns.size
        clearError(obj, st)
        obj.writePropertyRaw("insert_id", PhpValue.PhpInt(rs.lastInsertId))
        obj.writePropertyRaw("affected_rows", PhpValue.PhpInt(rs.affectedRows))
        obj.writePropertyRaw("field_count", PhpValue.PhpInt(rs.columns.size.toLong()))
    }

    private fun clearError(obj: PhpValue.PhpObject, st: MysqliConnState) {
        st.error = ""
        st.errno = 0
        st.sqlState = "00000"
        obj.writePropertyRaw("error", PhpValue.PhpString.EMPTY)
        obj.writePropertyRaw("errno", PhpValue.PhpInt(0L))
        obj.writePropertyRaw("sqlstate", PhpValue.PhpString.fromString("00000"))
    }

    private fun recordError(ctx: PhpContext, obj: PhpValue.PhpObject, st: MysqliConnState, t: Throwable) {
        val msg = t.message ?: "MySQLi query failed"
        val code = (t as? MysqlException)?.errorCode?.takeIf { it != 0 } ?: 1064
        val sqlSt = (t as? MysqlException)?.sqlState ?: "HY000"
        st.error = msg
        st.errno = code
        st.sqlState = sqlSt
        obj.writePropertyRaw("error", PhpValue.PhpString.fromString(msg))
        obj.writePropertyRaw("errno", PhpValue.PhpInt(code.toLong()))
        obj.writePropertyRaw("sqlstate", PhpValue.PhpString.fromString(sqlSt))
        maybeThrowStrict(ctx, msg, code)
    }

    private fun maybeThrowStrict(ctx: PhpContext, msg: String, code: Int) {
        val mode = (ctx.internalVars[REPORT_MODE_KEY] as? Int) ?: 0
        if ((mode and MYSQLI_REPORT_STRICT) != 0) {
            throw PhpException(msg, code.toLong(), ctx.currentFile, ctx.currentLine, ctx.getPhpBacktrace())
        }
    }

    private fun closeConnState(st: MysqliConnState) {
        val conn = st.connection ?: return
        st.connection = null
        st.pendingMultiResults.clear()
        st.currentMultiResult = null
        try {
            KphpAsyncBridge.awaitPromise(conn.end(), 2_000L)
        } catch (t: Throwable) {
            if (t is CancellationException || t is Error || t is PhpExitSignal) throw t
        } finally {
            try {
                KphpAsyncBridge.awaitPromise(conn.destroy(), 500L)
            } catch (t: Throwable) {
                if (t is CancellationException || t is Error || t is PhpExitSignal) throw t
            }
        }
    }

    private fun escapeMysqlString(raw: String): String = buildString(raw.length) {
        for (ch in raw) {
            when (ch) {
                '\u0000' -> append("\\0")
                '\n' -> append("\\n")
                '\r' -> append("\\r")
                '\\' -> append("\\\\")
                '\'' -> append("\\'")
                '"' -> append("\\\"")
                '\u001A' -> append("\\Z")
                else -> append(ch)
            }
        }
    }
}

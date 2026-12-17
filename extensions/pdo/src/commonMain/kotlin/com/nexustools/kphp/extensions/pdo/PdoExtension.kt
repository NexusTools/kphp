package com.nexustools.kphp.extensions.pdo

import com.nexustools.knode.buffer.KNodeBuffer
import com.nexustools.knode.model.KNodeTlsConnectOptions
import com.nexustools.knode.modules.fs.KNodeFs
import com.nexustools.knode.mysql.MysqlConnectOptions
import com.nexustools.knode.mysql.MysqlConnection
import com.nexustools.knode.mysql.MysqlException
import com.nexustools.knode.mysql.MysqlRow
import com.nexustools.knode.mysql.MysqlSecurityMode
import com.nexustools.kphp.abi.KphpAbiValue
import com.nexustools.kphp.abi.KphpExtensionDescriptor
import com.nexustools.kphp.abi.KphpExtensionProvider
import com.nexustools.kphp.abi.KphpExtensionRegistrar
import com.nexustools.kphp.runtime.KphpAsyncBridge
import com.nexustools.kphp.runtime.PhpClassMeta
import com.nexustools.kphp.runtime.PhpConstantMeta
import com.nexustools.kphp.runtime.PhpContext
import com.nexustools.kphp.runtime.PhpEngine
import com.nexustools.kphp.runtime.PhpError
import com.nexustools.kphp.runtime.PhpException
import com.nexustools.kphp.runtime.PhpExitSignal
import com.nexustools.kphp.runtime.PhpExtension
import com.nexustools.kphp.runtime.PhpFunction
import com.nexustools.kphp.runtime.PhpLiteralCell
import com.nexustools.kphp.runtime.PhpMethodMeta
import com.nexustools.kphp.runtime.PhpPropertyMeta
import com.nexustools.kphp.runtime.PhpReference
import com.nexustools.kphp.runtime.PhpValue
import com.nexustools.kphp.runtime.PhpVisibility
import kotlin.coroutines.cancellation.CancellationException

/**
 * PHP `pdo` extension implementing `PDO`, `PDOStatement`, `PDOException`, named `:param`
 * and positional `?` prepared statements, transactions, and all standard `FETCH_*` modes
 * backed by `knode:extensions:mysql`.
 */
class PdoExtension : PhpExtension(), KphpExtensionProvider {
    override val name: String = "pdo"

    override val descriptor: KphpExtensionDescriptor = KphpExtensionDescriptor(
        name = "pdo",
        version = PhpEngine.VERSION,
        description = "PHP Data Objects (PDO) extension backed by KNode MySQL wire client"
    )

    companion object {
        const val ATTR_ERRMODE = 3
        const val ATTR_CASE = 8
        const val ATTR_ORACLE_NULLS = 11
        const val ATTR_STRINGIFY_FETCHES = 17
        const val ATTR_DEFAULT_FETCH_MODE = 19
        const val ATTR_EMULATE_PREPARES = 20

        const val ERRMODE_SILENT = 0
        const val ERRMODE_WARNING = 1
        const val ERRMODE_EXCEPTION = 2

        const val CASE_NATURAL = 0
        const val CASE_UPPER = 1
        const val CASE_LOWER = 2

        const val FETCH_LAZY = 1
        const val FETCH_ASSOC = 2
        const val FETCH_NUM = 3
        const val FETCH_BOTH = 4
        const val FETCH_OBJ = 5
        const val FETCH_BOUND = 6
        const val FETCH_COLUMN = 7
        const val FETCH_CLASS = 8
        const val FETCH_KEY_PAIR = 12

        const val PARAM_NULL = 0
        const val PARAM_INT = 1
        const val PARAM_STR = 2
        const val PARAM_LOB = 3
        const val PARAM_BOOL = 5

        const val MYSQL_ATTR_SSL_KEY = 1007
        const val MYSQL_ATTR_SSL_CERT = 1008
        const val MYSQL_ATTR_SSL_CA = 1009
        const val MYSQL_ATTR_SSL_CAPATH = 1010
        const val MYSQL_ATTR_SSL_CIPHER = 1011
        const val MYSQL_ATTR_SSL_VERIFY_SERVER_CERT = 1014
    }

    private lateinit var pdoMeta: PhpClassMeta
    private lateinit var stmtMeta: PhpClassMeta
    private lateinit var pdoExceptionMeta: PhpClassMeta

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
        val runtimeExceptionMeta = engine.classes["runtimeexception"]
        pdoExceptionMeta = PhpClassMeta(
            name = "PDOException",
            parentClass = runtimeExceptionMeta,
            ownProperties = linkedMapOf(
                "errorInfo" to PhpPropertyMeta("errorInfo", PhpVisibility.PUBLIC, defaultValue = PhpValue.PhpNull)
            )
        )
        registerClass(pdoExceptionMeta)

        val traversable = engine.interfaces["traversable"]
        val iterator = engine.interfaces["iterator"]
        val stmtIfaces = listOfNotNull(traversable, iterator)

        stmtMeta = PhpClassMeta(
            name = "PDOStatement",
            interfaces = stmtIfaces,
            ownMethods = linkedMapOf(
                "execute" to PhpMethodMeta("execute", PhpVisibility.PUBLIC) { ctx, self, args ->
                    val st = self?.nativeData as? PdoStatementState ?: return@PhpMethodMeta PhpValue.PhpBool.FALSE
                    val paramsArr = args.getOrNull(0)?.get() as? PhpValue.PhpArray
                    PhpValue.PhpBool.of(executeStmt(ctx, st, paramsArr))
                },
                "bindparam" to PhpMethodMeta("bindParam", PhpVisibility.PUBLIC) { ctx, self, args ->
                    val st = self?.nativeData as? PdoStatementState ?: return@PhpMethodMeta PhpValue.PhpBool.FALSE
                    val key = args.getOrNull(0)?.get() ?: return@PhpMethodMeta PhpValue.PhpBool.FALSE
                    val ref = args.getOrNull(1) ?: return@PhpMethodMeta PhpValue.PhpBool.FALSE
                    val type = args.getOrNull(2)?.get()?.toPhpInt()?.toInt() ?: PARAM_STR
                    bindRef(ctx, st, key, ref, type)
                    PhpValue.PhpBool.TRUE
                },
                "bindvalue" to PhpMethodMeta("bindValue", PhpVisibility.PUBLIC) { ctx, self, args ->
                    val st = self?.nativeData as? PdoStatementState ?: return@PhpMethodMeta PhpValue.PhpBool.FALSE
                    val key = args.getOrNull(0)?.get() ?: return@PhpMethodMeta PhpValue.PhpBool.FALSE
                    val value = args.getOrNull(1)?.get() ?: PhpValue.PhpNull
                    val type = args.getOrNull(2)?.get()?.toPhpInt()?.toInt() ?: PARAM_STR
                    bindRef(ctx, st, key, PhpLiteralCell(value), type)
                    PhpValue.PhpBool.TRUE
                },
                "setfetchmode" to PhpMethodMeta("setFetchMode", PhpVisibility.PUBLIC) { _, self, args ->
                    val st = self?.nativeData as? PdoStatementState ?: return@PhpMethodMeta PhpValue.PhpBool.FALSE
                    st.defaultFetchMode = args.getOrNull(0)?.get()?.toPhpInt()?.toInt() ?: FETCH_BOTH
                    st.fetchArg = args.getOrNull(1)?.get()
                    PhpValue.PhpBool.TRUE
                },
                "fetch" to PhpMethodMeta("fetch", PhpVisibility.PUBLIC) { ctx, self, args ->
                    val st = self?.nativeData as? PdoStatementState ?: return@PhpMethodMeta PhpValue.PhpBool.FALSE
                    val mode = args.getOrNull(0)?.get()?.takeIf { it !is PhpValue.PhpNull }?.toPhpInt()?.toInt() ?: st.defaultFetchMode
                    fetchOne(ctx, st, mode)
                },
                "fetchall" to PhpMethodMeta("fetchAll", PhpVisibility.PUBLIC) { ctx, self, args ->
                    val st = self?.nativeData as? PdoStatementState ?: return@PhpMethodMeta PhpValue.PhpArray()
                    val mode = args.getOrNull(0)?.get()?.takeIf { it !is PhpValue.PhpNull }?.toPhpInt()?.toInt() ?: st.defaultFetchMode
                    val arg = args.getOrNull(1)?.get() ?: st.fetchArg
                    fetchAllRows(ctx, st, mode, arg)
                },
                "fetchcolumn" to PhpMethodMeta("fetchColumn", PhpVisibility.PUBLIC) { _, self, args ->
                    val st = self?.nativeData as? PdoStatementState ?: return@PhpMethodMeta PhpValue.PhpBool.FALSE
                    val colIdx = args.getOrNull(0)?.get()?.toPhpInt()?.toInt() ?: 0
                    val rs = st.resultSet ?: return@PhpMethodMeta PhpValue.PhpBool.FALSE
                    if (st.cursor >= rs.rows.size) return@PhpMethodMeta PhpValue.PhpBool.FALSE
                    val row = rs.rows[st.cursor++]
                    if (colIdx < 0 || colIdx >= row.values.size) PhpValue.PhpBool.FALSE
                    else toPhpVal(row[colIdx])
                },
                "fetchobject" to PhpMethodMeta("fetchObject", PhpVisibility.PUBLIC) { ctx, self, args ->
                    val st = self?.nativeData as? PdoStatementState ?: return@PhpMethodMeta PhpValue.PhpBool.FALSE
                    val clsName = args.getOrNull(0)?.get()?.takeIf { it !is PhpValue.PhpNull }?.toPhpString(ctx) ?: "stdClass"
                    val ctorArgs = (args.getOrNull(1)?.get() as? PhpValue.PhpArray)?.values()?.map { PhpLiteralCell(it) } ?: emptyList()
                    val rs = st.resultSet ?: return@PhpMethodMeta PhpValue.PhpBool.FALSE
                    if (st.cursor >= rs.rows.size) return@PhpMethodMeta PhpValue.PhpBool.FALSE
                    rowToObject(ctx, rs.rows[st.cursor++], st.connState.caseFolding, clsName, ctorArgs)
                },
                "rowcount" to PhpMethodMeta("rowCount", PhpVisibility.PUBLIC) { _, self, _ ->
                    val st = self?.nativeData as? PdoStatementState ?: return@PhpMethodMeta PhpValue.PhpInt(0L)
                    PhpValue.PhpInt(st.rowCount)
                },
                "columncount" to PhpMethodMeta("columnCount", PhpVisibility.PUBLIC) { _, self, _ ->
                    val st = self?.nativeData as? PdoStatementState ?: return@PhpMethodMeta PhpValue.PhpInt(0L)
                    PhpValue.PhpInt((st.resultSet?.columns?.size ?: st.prepared?.columns?.size ?: 0).toLong())
                },
                "getcolumnmeta" to PhpMethodMeta("getColumnMeta", PhpVisibility.PUBLIC) { _, self, args ->
                    val st = self?.nativeData as? PdoStatementState ?: return@PhpMethodMeta PhpValue.PhpBool.FALSE
                    val idx = args.getOrNull(0)?.get()?.toPhpInt()?.toInt() ?: 0
                    val cols = st.resultSet?.columns ?: st.prepared?.columns ?: return@PhpMethodMeta PhpValue.PhpBool.FALSE
                    val col = cols.getOrNull(idx) ?: return@PhpMethodMeta PhpValue.PhpBool.FALSE
                    PhpValue.PhpArray.assocOf(
                        "name" to PhpValue.PhpString.fromString(col.name),
                        "table" to PhpValue.PhpString.fromString(col.table),
                        "len" to PhpValue.PhpInt(col.columnLength),
                        "precision" to PhpValue.PhpInt(col.decimals.toLong()),
                        "native_type" to PhpValue.PhpString.fromString(col.columnType.name)
                    )
                },
                "closecursor" to PhpMethodMeta("closeCursor", PhpVisibility.PUBLIC) { _, self, _ ->
                    val st = self?.nativeData as? PdoStatementState ?: return@PhpMethodMeta PhpValue.PhpBool.FALSE
                    st.cursor = st.resultSet?.rows?.size ?: 0
                    PhpValue.PhpBool.TRUE
                },
                "errorcode" to PhpMethodMeta("errorCode", PhpVisibility.PUBLIC) { _, self, _ ->
                    val st = self?.nativeData as? PdoStatementState ?: return@PhpMethodMeta PhpValue.PhpNull
                    PhpValue.PhpString.fromString(st.errorCode)
                },
                "errorinfo" to PhpMethodMeta("errorInfo", PhpVisibility.PUBLIC) { _, self, _ ->
                    val st = self?.nativeData as? PdoStatementState ?: return@PhpMethodMeta PhpValue.PhpArray()
                    PhpValue.PhpArray.listOf(
                        PhpValue.PhpString.fromString(st.errorCode),
                        st.errorDriverCode?.let { PhpValue.PhpInt(it.toLong()) } ?: PhpValue.PhpNull,
                        st.errorInfoMessage?.let { PhpValue.PhpString.fromString(it) } ?: PhpValue.PhpNull
                    )
                },
                // Iterator methods for foreach ($stmt as $row)
                "rewind" to PhpMethodMeta("rewind", PhpVisibility.PUBLIC) { _, self, _ ->
                    (self?.nativeData as? PdoStatementState)?.cursor = 0
                    PhpValue.PhpNull
                },
                "valid" to PhpMethodMeta("valid", PhpVisibility.PUBLIC) { _, self, _ ->
                    val st = self?.nativeData as? PdoStatementState ?: return@PhpMethodMeta PhpValue.PhpBool.FALSE
                    val size = st.resultSet?.rows?.size ?: 0
                    PhpValue.PhpBool.of(st.cursor in 0 until size)
                },
                "current" to PhpMethodMeta("current", PhpVisibility.PUBLIC) { ctx, self, _ ->
                    val st = self?.nativeData as? PdoStatementState ?: return@PhpMethodMeta PhpValue.PhpNull
                    val row = st.resultSet?.rows?.getOrNull(st.cursor) ?: return@PhpMethodMeta PhpValue.PhpNull
                    formatRow(ctx, row, st.defaultFetchMode, st.connState.caseFolding, st.fetchArg)
                },
                "key" to PhpMethodMeta("key", PhpVisibility.PUBLIC) { _, self, _ ->
                    val st = self?.nativeData as? PdoStatementState ?: return@PhpMethodMeta PhpValue.PhpInt(0L)
                    PhpValue.PhpInt(st.cursor.toLong())
                },
                "next" to PhpMethodMeta("next", PhpVisibility.PUBLIC) { _, self, _ ->
                    (self?.nativeData as? PdoStatementState)?.let { it.cursor++ }
                    PhpValue.PhpNull
                }
            )
        )
        registerClass(stmtMeta)

        val pdoConstants = linkedMapOf(
            "ATTR_ERRMODE" to PhpConstantMeta("ATTR_ERRMODE", PhpValue.PhpInt(ATTR_ERRMODE.toLong())),
            "ATTR_CASE" to PhpConstantMeta("ATTR_CASE", PhpValue.PhpInt(ATTR_CASE.toLong())),
            "ATTR_ORACLE_NULLS" to PhpConstantMeta("ATTR_ORACLE_NULLS", PhpValue.PhpInt(ATTR_ORACLE_NULLS.toLong())),
            "ATTR_STRINGIFY_FETCHES" to PhpConstantMeta("ATTR_STRINGIFY_FETCHES", PhpValue.PhpInt(ATTR_STRINGIFY_FETCHES.toLong())),
            "ATTR_DEFAULT_FETCH_MODE" to PhpConstantMeta("ATTR_DEFAULT_FETCH_MODE", PhpValue.PhpInt(ATTR_DEFAULT_FETCH_MODE.toLong())),
            "ATTR_EMULATE_PREPARES" to PhpConstantMeta("ATTR_EMULATE_PREPARES", PhpValue.PhpInt(ATTR_EMULATE_PREPARES.toLong())),
            "ERRMODE_SILENT" to PhpConstantMeta("ERRMODE_SILENT", PhpValue.PhpInt(ERRMODE_SILENT.toLong())),
            "ERRMODE_WARNING" to PhpConstantMeta("ERRMODE_WARNING", PhpValue.PhpInt(ERRMODE_WARNING.toLong())),
            "ERRMODE_EXCEPTION" to PhpConstantMeta("ERRMODE_EXCEPTION", PhpValue.PhpInt(ERRMODE_EXCEPTION.toLong())),
            "CASE_NATURAL" to PhpConstantMeta("CASE_NATURAL", PhpValue.PhpInt(CASE_NATURAL.toLong())),
            "CASE_UPPER" to PhpConstantMeta("CASE_UPPER", PhpValue.PhpInt(CASE_UPPER.toLong())),
            "CASE_LOWER" to PhpConstantMeta("CASE_LOWER", PhpValue.PhpInt(CASE_LOWER.toLong())),
            "FETCH_LAZY" to PhpConstantMeta("FETCH_LAZY", PhpValue.PhpInt(FETCH_LAZY.toLong())),
            "FETCH_ASSOC" to PhpConstantMeta("FETCH_ASSOC", PhpValue.PhpInt(FETCH_ASSOC.toLong())),
            "FETCH_NUM" to PhpConstantMeta("FETCH_NUM", PhpValue.PhpInt(FETCH_NUM.toLong())),
            "FETCH_BOTH" to PhpConstantMeta("FETCH_BOTH", PhpValue.PhpInt(FETCH_BOTH.toLong())),
            "FETCH_OBJ" to PhpConstantMeta("FETCH_OBJ", PhpValue.PhpInt(FETCH_OBJ.toLong())),
            "FETCH_BOUND" to PhpConstantMeta("FETCH_BOUND", PhpValue.PhpInt(FETCH_BOUND.toLong())),
            "FETCH_COLUMN" to PhpConstantMeta("FETCH_COLUMN", PhpValue.PhpInt(FETCH_COLUMN.toLong())),
            "FETCH_CLASS" to PhpConstantMeta("FETCH_CLASS", PhpValue.PhpInt(FETCH_CLASS.toLong())),
            "FETCH_KEY_PAIR" to PhpConstantMeta("FETCH_KEY_PAIR", PhpValue.PhpInt(FETCH_KEY_PAIR.toLong())),
            "PARAM_NULL" to PhpConstantMeta("PARAM_NULL", PhpValue.PhpInt(PARAM_NULL.toLong())),
            "PARAM_INT" to PhpConstantMeta("PARAM_INT", PhpValue.PhpInt(PARAM_INT.toLong())),
            "PARAM_STR" to PhpConstantMeta("PARAM_STR", PhpValue.PhpInt(PARAM_STR.toLong())),
            "PARAM_LOB" to PhpConstantMeta("PARAM_LOB", PhpValue.PhpInt(PARAM_LOB.toLong())),
            "PARAM_BOOL" to PhpConstantMeta("PARAM_BOOL", PhpValue.PhpInt(PARAM_BOOL.toLong())),
            "MYSQL_ATTR_SSL_KEY" to PhpConstantMeta("MYSQL_ATTR_SSL_KEY", PhpValue.PhpInt(MYSQL_ATTR_SSL_KEY.toLong())),
            "MYSQL_ATTR_SSL_CERT" to PhpConstantMeta("MYSQL_ATTR_SSL_CERT", PhpValue.PhpInt(MYSQL_ATTR_SSL_CERT.toLong())),
            "MYSQL_ATTR_SSL_CA" to PhpConstantMeta("MYSQL_ATTR_SSL_CA", PhpValue.PhpInt(MYSQL_ATTR_SSL_CA.toLong())),
            "MYSQL_ATTR_SSL_CAPATH" to PhpConstantMeta("MYSQL_ATTR_SSL_CAPATH", PhpValue.PhpInt(MYSQL_ATTR_SSL_CAPATH.toLong())),
            "MYSQL_ATTR_SSL_CIPHER" to PhpConstantMeta("MYSQL_ATTR_SSL_CIPHER", PhpValue.PhpInt(MYSQL_ATTR_SSL_CIPHER.toLong())),
            "MYSQL_ATTR_SSL_VERIFY_SERVER_CERT" to PhpConstantMeta("MYSQL_ATTR_SSL_VERIFY_SERVER_CERT", PhpValue.PhpInt(MYSQL_ATTR_SSL_VERIFY_SERVER_CERT.toLong()))
        )

        pdoMeta = PhpClassMeta(
            name = "PDO",
            ownConstants = pdoConstants,
            ownMethods = linkedMapOf(
                "__construct" to PhpMethodMeta("__construct", PhpVisibility.PUBLIC) { ctx, self, args ->
                    val dsn = (args.getOrNull(0)?.get() ?: PhpValue.PhpString.EMPTY).toPhpString(ctx)
                    val user = args.getOrNull(1)?.get()?.takeIf { it !is PhpValue.PhpNull }?.toPhpString(ctx) ?: "root"
                    val pass = args.getOrNull(2)?.get()?.takeIf { it !is PhpValue.PhpNull }?.toPhpString(ctx) ?: ""
                    val opts = args.getOrNull(3)?.get() as? PhpValue.PhpArray

                    val parsed = try {
                        PdoSqlRewriter.parseDsn(dsn)
                    } catch (t: Throwable) {
                        if (t is CancellationException || t is Error || t is PhpExitSignal) throw t
                        throwPdoException(ctx, t.message ?: "Invalid DSN", "IM002", 0)
                    }
                    if (parsed.driver != "mysql") {
                        throwPdoException(ctx, "could not find driver '${parsed.driver}'", "IM002", 0)
                    }
                    val sslConfig = try {
                        buildMysqlSslConfig(ctx, parsed.host, parsed.port, opts)
                    } catch (t: Throwable) {
                        if (t is CancellationException || t is Error || t is PhpExitSignal) throw t
                        throwPdoException(ctx, t.message ?: "Invalid MySQL SSL configuration", "HY000", 2026)
                    }
                    val conn = MysqlConnection(
                        MysqlConnectOptions(
                            host = parsed.host,
                            port = parsed.port,
                            user = user,
                            password = pass,
                            database = parsed.database,
                            security = sslConfig.first,
                            tlsOptions = sslConfig.second
                        )
                    )
                    try {
                        KphpAsyncBridge.awaitPromise(conn.connect(), 10_000L)
                    } catch (t: Throwable) {
                        if (t is CancellationException || t is Error || t is PhpExitSignal) throw t
                        val code = (t as? MysqlException)?.errorCode ?: 2002
                        val sqlState = (t as? MysqlException)?.sqlState ?: "HY000"
                        throwPdoException(ctx, t.message ?: "SQLSTATE[$sqlState] [$code]", sqlState, code)
                    }
                    val st = PdoConnState(parsed.driver, conn)
                    if (opts != null) {
                        for ((k, v) in opts.entriesList()) {
                            if (k is PhpValue.PhpArray.IntKey) {
                                applyAttr(st, k.value.toInt(), v)
                            }
                        }
                    }
                    self?.nativeData = st
                    ctx.registerCleanup {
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
                    PhpValue.PhpNull
                },
                "prepare" to PhpMethodMeta("prepare", PhpVisibility.PUBLIC) { ctx, self, args ->
                    val st = self?.nativeData as? PdoConnState ?: return@PhpMethodMeta PhpValue.PhpBool.FALSE
                    val sql = (args.getOrNull(0)?.get() ?: PhpValue.PhpString.EMPTY).toPhpString(ctx)
                    val rewritten = PdoSqlRewriter.rewriteNamedParams(sql)
                    try {
                        val prep = KphpAsyncBridge.awaitPromise(st.connection.prepare(rewritten.sql), 30_000L)
                        clearConnError(st)
                        val stmtObj = PhpValue.PhpObject(stmtMeta, ctx)
                        stmtObj.nativeData = PdoStatementState(st, sql, rewritten, prep)
                        stmtObj
                    } catch (t: Throwable) {
                        if (t is CancellationException || t is Error || t is PhpExitSignal) throw t
                        handleConnError(ctx, st, t)
                        PhpValue.PhpBool.FALSE
                    }
                },
                "query" to PhpMethodMeta("query", PhpVisibility.PUBLIC) { ctx, self, args ->
                    val st = self?.nativeData as? PdoConnState ?: return@PhpMethodMeta PhpValue.PhpBool.FALSE
                    val sql = (args.getOrNull(0)?.get() ?: PhpValue.PhpString.EMPTY).toPhpString(ctx)
                    val fetchMode = args.getOrNull(1)?.get()?.takeIf { it !is PhpValue.PhpNull }?.toPhpInt()?.toInt() ?: st.defaultFetchMode
                    try {
                        val rs = KphpAsyncBridge.awaitPromise(st.connection.query(sql), 30_000L)
                        clearConnError(st)
                        if (rs.lastInsertId > 0L) st.lastInsertId = rs.lastInsertId
                        val stmtObj = PhpValue.PhpObject(stmtMeta, ctx)
                        val stmtState = PdoStatementState(st, sql, PdoSqlRewriter.RewrittenSql(sql, emptyList(), 0), null, rs)
                        stmtState.defaultFetchMode = fetchMode
                        stmtObj.nativeData = stmtState
                        stmtObj
                    } catch (t: Throwable) {
                        if (t is CancellationException || t is Error || t is PhpExitSignal) throw t
                        handleConnError(ctx, st, t)
                        PhpValue.PhpBool.FALSE
                    }
                },
                "exec" to PhpMethodMeta("exec", PhpVisibility.PUBLIC) { ctx, self, args ->
                    val st = self?.nativeData as? PdoConnState ?: return@PhpMethodMeta PhpValue.PhpBool.FALSE
                    val sql = (args.getOrNull(0)?.get() ?: PhpValue.PhpString.EMPTY).toPhpString(ctx)
                    try {
                        val rs = KphpAsyncBridge.awaitPromise(st.connection.query(sql), 30_000L)
                        clearConnError(st)
                        if (rs.lastInsertId > 0L) st.lastInsertId = rs.lastInsertId
                        PhpValue.PhpInt(rs.affectedRows)
                    } catch (t: Throwable) {
                        if (t is CancellationException || t is Error || t is PhpExitSignal) throw t
                        handleConnError(ctx, st, t)
                        PhpValue.PhpBool.FALSE
                    }
                },
                "quote" to PhpMethodMeta("quote", PhpVisibility.PUBLIC) { ctx, self, args ->
                    val st = self?.nativeData as? PdoConnState
                    val raw = (args.getOrNull(0)?.get() ?: PhpValue.PhpString.EMPTY).toPhpString(ctx)
                    val quoted = st?.connection?.escape(raw) ?: escapeSqlStringLiteral(raw)
                    PhpValue.PhpString.fromString(quoted)
                },
                "lastinsertid" to PhpMethodMeta("lastInsertId", PhpVisibility.PUBLIC) { _, self, _ ->
                    val st = self?.nativeData as? PdoConnState ?: return@PhpMethodMeta PhpValue.PhpString.fromString("0")
                    PhpValue.PhpString.fromString(st.lastInsertId.toString())
                },
                "begintransaction" to PhpMethodMeta("beginTransaction", PhpVisibility.PUBLIC) { ctx, self, _ ->
                    val st = self?.nativeData as? PdoConnState ?: return@PhpMethodMeta PhpValue.PhpBool.FALSE
                    if (st.inTransaction) {
                        handleConnError(ctx, st, MysqlException("There is already an active transaction", sqlState = "HY000"))
                        return@PhpMethodMeta PhpValue.PhpBool.FALSE
                    }
                    try {
                        KphpAsyncBridge.awaitPromise(st.connection.query("START TRANSACTION"), 10_000L)
                        st.inTransaction = true
                        clearConnError(st)
                        PhpValue.PhpBool.TRUE
                    } catch (t: Throwable) {
                        if (t is CancellationException || t is Error || t is PhpExitSignal) throw t
                        handleConnError(ctx, st, t)
                        PhpValue.PhpBool.FALSE
                    }
                },
                "commit" to PhpMethodMeta("commit", PhpVisibility.PUBLIC) { ctx, self, _ ->
                    val st = self?.nativeData as? PdoConnState ?: return@PhpMethodMeta PhpValue.PhpBool.FALSE
                    if (!st.inTransaction) {
                        handleConnError(ctx, st, MysqlException("There is no active transaction", sqlState = "HY000"))
                        return@PhpMethodMeta PhpValue.PhpBool.FALSE
                    }
                    try {
                        KphpAsyncBridge.awaitPromise(st.connection.query("COMMIT"), 10_000L)
                        st.inTransaction = false
                        clearConnError(st)
                        PhpValue.PhpBool.TRUE
                    } catch (t: Throwable) {
                        if (t is CancellationException || t is Error || t is PhpExitSignal) throw t
                        handleConnError(ctx, st, t)
                        PhpValue.PhpBool.FALSE
                    }
                },
                "rollback" to PhpMethodMeta("rollBack", PhpVisibility.PUBLIC) { ctx, self, _ ->
                    val st = self?.nativeData as? PdoConnState ?: return@PhpMethodMeta PhpValue.PhpBool.FALSE
                    if (!st.inTransaction) {
                        handleConnError(ctx, st, MysqlException("There is no active transaction", sqlState = "HY000"))
                        return@PhpMethodMeta PhpValue.PhpBool.FALSE
                    }
                    try {
                        KphpAsyncBridge.awaitPromise(st.connection.query("ROLLBACK"), 10_000L)
                        st.inTransaction = false
                        clearConnError(st)
                        PhpValue.PhpBool.TRUE
                    } catch (t: Throwable) {
                        if (t is CancellationException || t is Error || t is PhpExitSignal) throw t
                        handleConnError(ctx, st, t)
                        PhpValue.PhpBool.FALSE
                    }
                },
                "intransaction" to PhpMethodMeta("inTransaction", PhpVisibility.PUBLIC) { _, self, _ ->
                    val st = self?.nativeData as? PdoConnState ?: return@PhpMethodMeta PhpValue.PhpBool.FALSE
                    PhpValue.PhpBool.of(st.inTransaction)
                },
                "getattribute" to PhpMethodMeta("getAttribute", PhpVisibility.PUBLIC) { _, self, args ->
                    val st = self?.nativeData as? PdoConnState ?: return@PhpMethodMeta PhpValue.PhpNull
                    when (args.getOrNull(0)?.get()?.toPhpInt()?.toInt()) {
                        ATTR_ERRMODE -> PhpValue.PhpInt(st.errorMode.toLong())
                        ATTR_DEFAULT_FETCH_MODE -> PhpValue.PhpInt(st.defaultFetchMode.toLong())
                        ATTR_CASE -> PhpValue.PhpInt(st.caseFolding.toLong())
                        ATTR_EMULATE_PREPARES -> PhpValue.PhpBool.of(st.emulatePrepares)
                        else -> PhpValue.PhpNull
                    }
                },
                "setattribute" to PhpMethodMeta("setAttribute", PhpVisibility.PUBLIC) { _, self, args ->
                    val st = self?.nativeData as? PdoConnState ?: return@PhpMethodMeta PhpValue.PhpBool.FALSE
                    val attr = args.getOrNull(0)?.get()?.toPhpInt()?.toInt() ?: return@PhpMethodMeta PhpValue.PhpBool.FALSE
                    val value = args.getOrNull(1)?.get() ?: PhpValue.PhpNull
                    PhpValue.PhpBool.of(applyAttr(st, attr, value))
                },
                "errorcode" to PhpMethodMeta("errorCode", PhpVisibility.PUBLIC) { _, self, _ ->
                    val st = self?.nativeData as? PdoConnState ?: return@PhpMethodMeta PhpValue.PhpNull
                    PhpValue.PhpString.fromString(st.errorCode)
                },
                "errorinfo" to PhpMethodMeta("errorInfo", PhpVisibility.PUBLIC) { _, self, _ ->
                    val st = self?.nativeData as? PdoConnState ?: return@PhpMethodMeta PhpValue.PhpArray()
                    PhpValue.PhpArray.listOf(
                        PhpValue.PhpString.fromString(st.errorCode),
                        st.errorDriverCode?.let { PhpValue.PhpInt(it.toLong()) } ?: PhpValue.PhpNull,
                        st.errorMessage?.let { PhpValue.PhpString.fromString(it) } ?: PhpValue.PhpNull
                    )
                },
                "getavailabledrivers" to PhpMethodMeta("getAvailableDrivers", PhpVisibility.PUBLIC, isStatic = true) { _, _, _ ->
                    PhpValue.PhpArray.listOf(PhpValue.PhpString.fromString("mysql"))
                }
            )
        )
        registerClass(pdoMeta)

        registerFunction("pdo_drivers", PhpFunction("pdo_drivers") { _, _ ->
            PhpValue.PhpArray.listOf(PhpValue.PhpString.fromString("mysql"))
        })
    }

    private fun applyAttr(st: PdoConnState, attr: Int, value: PhpValue): Boolean {
        return when (attr) {
            ATTR_ERRMODE -> { st.errorMode = value.toPhpInt().toInt(); true }
            ATTR_DEFAULT_FETCH_MODE -> { st.defaultFetchMode = value.toPhpInt().toInt(); true }
            ATTR_CASE -> { st.caseFolding = value.toPhpInt().toInt(); true }
            ATTR_EMULATE_PREPARES -> { st.emulatePrepares = value.isTruthy(); true }
            else -> true
        }
    }

    private fun bindRef(ctx: PhpContext, st: PdoStatementState, key: PhpValue, ref: PhpReference, paramType: Int) {
        if (key is PhpValue.PhpInt) {
            st.boundPositionalRefs[key.value.toInt()] = ref to paramType
        } else {
            val raw = key.toPhpString(ctx)
            val idx = raw.toIntOrNull()
            if (idx != null) {
                st.boundPositionalRefs[idx] = ref to paramType
            } else {
                val normalized = if (raw.startsWith(":")) raw else ":$raw"
                st.boundNamedRefs[normalized] = ref to paramType
            }
        }
    }

    private fun executeStmt(ctx: PhpContext, st: PdoStatementState, inlineParams: PhpValue.PhpArray?): Boolean {
        val prep = st.prepared ?: return false
        val paramValues = mutableListOf<Any?>()
        if (inlineParams != null) {
            if (st.rewritten.namedParams.isNotEmpty()) {
                for (name in st.rewritten.namedParams) {
                    val v = inlineParams[name] ?: inlineParams[name.removePrefix(":")] ?: PhpValue.PhpNull
                    paramValues.add(convertParam(ctx, v, PARAM_STR))
                }
            } else {
                for (v in inlineParams.values()) {
                    paramValues.add(convertParam(ctx, v, PARAM_STR))
                }
            }
        } else if (st.rewritten.namedParams.isNotEmpty()) {
            for (name in st.rewritten.namedParams) {
                val entry = st.boundNamedRefs[name]
                paramValues.add(if (entry != null) convertParam(ctx, entry.first.get(), entry.second) else null)
            }
        } else {
            for (pos in 1..st.rewritten.positionalCount) {
                val entry = st.boundPositionalRefs[pos]
                paramValues.add(if (entry != null) convertParam(ctx, entry.first.get(), entry.second) else null)
            }
        }

        return try {
            val rs = KphpAsyncBridge.awaitPromise(prep.execute(paramValues), 30_000L)
            st.resultSet = rs
            st.cursor = 0
            st.rowCount = if (rs.columns.isNotEmpty()) rs.rows.size.toLong() else rs.affectedRows
            if (rs.lastInsertId > 0L) st.connState.lastInsertId = rs.lastInsertId
            st.errorCode = "00000"
            st.errorDriverCode = null
            st.errorInfoMessage = null
            clearConnError(st.connState)
            true
        } catch (t: Throwable) {
            if (t is CancellationException || t is Error || t is PhpExitSignal) throw t
            val code = (t as? MysqlException)?.errorCode ?: 1064
            val sqlSt = (t as? MysqlException)?.sqlState ?: "HY000"
            st.errorCode = sqlSt
            st.errorDriverCode = code
            st.errorInfoMessage = t.message
            handleConnError(ctx, st.connState, t)
            false
        }
    }

    private fun fetchOne(ctx: PhpContext, st: PdoStatementState, mode: Int): PhpValue {
        val rs = st.resultSet ?: return PhpValue.PhpBool.FALSE
        if (st.cursor >= rs.rows.size) return PhpValue.PhpBool.FALSE
        val row = rs.rows[st.cursor++]
        return formatRow(ctx, row, mode, st.connState.caseFolding, st.fetchArg)
    }

    private fun fetchAllRows(ctx: PhpContext, st: PdoStatementState, mode: Int, fetchArg: PhpValue?): PhpValue.PhpArray {
        val rs = st.resultSet ?: return PhpValue.PhpArray()
        val out = PhpValue.PhpArray()
        if (mode == FETCH_KEY_PAIR) {
            while (st.cursor < rs.rows.size) {
                val row = rs.rows[st.cursor++]
                val k = toPhpVal(row.values.getOrNull(0))
                val v = toPhpVal(row.values.getOrNull(1))
                val key = PhpValue.PhpArray.normalizeKey(k) ?: PhpValue.PhpArray.StrKey(k.toPhpString(ctx))
                out[key] = v
            }
            return out
        }
        while (st.cursor < rs.rows.size) {
            val row = rs.rows[st.cursor++]
            out.append(formatRow(ctx, row, mode, st.connState.caseFolding, fetchArg))
        }
        return out
    }

    private fun formatRow(ctx: PhpContext, row: MysqlRow, mode: Int, caseFolding: Int, fetchArg: PhpValue?): PhpValue {
        return when (mode) {
            FETCH_ASSOC -> rowToAssoc(row, caseFolding)
            FETCH_NUM -> rowToNum(row)
            FETCH_OBJ -> rowToObject(ctx, row, caseFolding, "stdClass", emptyList())
            FETCH_COLUMN -> {
                val colIdx = fetchArg?.toPhpInt()?.toInt() ?: 0
                toPhpVal(row.values.getOrNull(colIdx))
            }
            FETCH_CLASS -> {
                val clsName = fetchArg?.takeIf { it !is PhpValue.PhpNull }?.toPhpString(ctx) ?: "stdClass"
                rowToObject(ctx, row, caseFolding, clsName, emptyList())
            }
            else -> rowToBoth(row, caseFolding)
        }
    }

    private fun foldColName(name: String, caseFolding: Int): String = when (caseFolding) {
        CASE_UPPER -> name.uppercase()
        CASE_LOWER -> name.lowercase()
        else -> name
    }

    private fun rowToAssoc(row: MysqlRow, caseFolding: Int): PhpValue.PhpArray {
        val out = PhpValue.PhpArray(row.columns.size)
        for (i in row.columns.indices) {
            out[foldColName(row.columns[i].name, caseFolding)] = toPhpVal(row.values.getOrNull(i))
        }
        return out
    }

    private fun rowToNum(row: MysqlRow): PhpValue.PhpArray {
        val out = PhpValue.PhpArray(row.columns.size)
        for (i in row.columns.indices) {
            out[i.toLong()] = toPhpVal(row.values.getOrNull(i))
        }
        return out
    }

    private fun rowToBoth(row: MysqlRow, caseFolding: Int): PhpValue.PhpArray {
        val out = PhpValue.PhpArray(row.columns.size * 2)
        for (i in row.columns.indices) {
            val v = toPhpVal(row.values.getOrNull(i))
            out[foldColName(row.columns[i].name, caseFolding)] = v
            out[i.toLong()] = v
        }
        return out
    }

    private fun rowToObject(
        ctx: PhpContext,
        row: MysqlRow,
        caseFolding: Int,
        className: String,
        ctorArgs: List<PhpReference>
    ): PhpValue.PhpObject {
        val cls = ctx.resolveClass(className, className)
        val obj = cls.instantiate(ctx, ctorArgs)
        for (i in row.columns.indices) {
            obj.writePropertyRaw(foldColName(row.columns[i].name, caseFolding), toPhpVal(row.values.getOrNull(i)))
        }
        return obj
    }

    private fun convertParam(ctx: PhpContext, v: PhpValue, paramType: Int): Any? {
        if (v is PhpValue.PhpNull || paramType == PARAM_NULL) return null
        return when (paramType) {
            PARAM_INT -> v.toPhpInt()
            PARAM_BOOL -> if (v.isTruthy()) 1L else 0L
            PARAM_LOB -> v.toPhpBytes()
            else -> when (v) {
                is PhpValue.PhpInt -> v.value
                is PhpValue.PhpFloat -> v.value
                is PhpValue.PhpBool -> if (v.value) 1L else 0L
                else -> v.toPhpString(ctx)
            }
        }
    }

    private fun toPhpVal(v: Any?): PhpValue = when (v) {
        null -> PhpValue.PhpNull
        is PhpValue -> v
        is Boolean -> PhpValue.PhpBool.of(v)
        is Byte -> PhpValue.PhpInt(v.toLong())
        is Short -> PhpValue.PhpInt(v.toLong())
        is Int -> PhpValue.PhpInt(v.toLong())
        is Long -> PhpValue.PhpInt(v)
        is Float -> PhpValue.PhpFloat(v.toDouble())
        is Double -> PhpValue.PhpFloat(v)
        is ByteArray -> PhpValue.PhpString.fromBytes(v)
        else -> PhpValue.PhpString.fromString(v.toString())
    }

    private fun clearConnError(st: PdoConnState) {
        st.errorCode = "00000"
        st.errorDriverCode = null
        st.errorMessage = null
    }

    private fun handleConnError(ctx: PhpContext, st: PdoConnState, t: Throwable) {
        val code = (t as? MysqlException)?.errorCode?.takeIf { it != 0 } ?: 0
        val sqlSt = (t as? MysqlException)?.sqlState ?: "HY000"
        val msg = t.message ?: "PDO error"
        st.errorCode = sqlSt
        st.errorDriverCode = code
        st.errorMessage = msg
        when (st.errorMode) {
            ERRMODE_WARNING -> ctx.triggerError("PDO: SQLSTATE[$sqlSt]: $msg", PhpError.E_WARNING)
            ERRMODE_EXCEPTION -> throwPdoException(ctx, msg, sqlSt, code)
        }
    }

    private fun buildMysqlSslConfig(
        ctx: PhpContext,
        host: String,
        port: Int,
        opts: PhpValue.PhpArray?
    ): Pair<MysqlSecurityMode, KNodeTlsConnectOptions> {
        if (opts == null) {
            return MysqlSecurityMode.DISABLED to KNodeTlsConnectOptions(host = host, port = port)
        }
        val caPath = opts[MYSQL_ATTR_SSL_CA.toLong()]?.takeIf { it !is PhpValue.PhpNull }?.toPhpString(ctx)?.ifBlank { null }
        val certPath = opts[MYSQL_ATTR_SSL_CERT.toLong()]?.takeIf { it !is PhpValue.PhpNull }?.toPhpString(ctx)?.ifBlank { null }
        val keyPath = opts[MYSQL_ATTR_SSL_KEY.toLong()]?.takeIf { it !is PhpValue.PhpNull }?.toPhpString(ctx)?.ifBlank { null }
        val capathVal = opts[MYSQL_ATTR_SSL_CAPATH.toLong()]?.takeIf { it !is PhpValue.PhpNull }?.toPhpString(ctx)?.ifBlank { null }
        val cipherVal = opts[MYSQL_ATTR_SSL_CIPHER.toLong()]?.takeIf { it !is PhpValue.PhpNull }?.toPhpString(ctx)?.ifBlank { null }
        val verifyVal = opts[MYSQL_ATTR_SSL_VERIFY_SERVER_CERT.toLong()]?.takeIf { it !is PhpValue.PhpNull }
        val hasSslAttr = caPath != null || certPath != null || keyPath != null ||
            capathVal != null || cipherVal != null || verifyVal != null
        if (!hasSslAttr) {
            return MysqlSecurityMode.DISABLED to KNodeTlsConnectOptions(host = host, port = port)
        }
        val caList = if (caPath != null) {
            listOf(KNodeFs.readFileSync(ctx.resolveFilePath(caPath)))
        } else {
            emptyList()
        }
        val certBuf: KNodeBuffer? = certPath?.let { KNodeFs.readFileSync(ctx.resolveFilePath(it)) }
        val keyBuf: KNodeBuffer? = keyPath?.let { KNodeFs.readFileSync(ctx.resolveFilePath(it)) }
        val verifyServerCert = verifyVal?.isTruthy() ?: true
        val tlsOptions = KNodeTlsConnectOptions(
            port = port,
            host = host,
            servername = if (verifyServerCert) host else "",
            key = keyBuf,
            cert = certBuf,
            ca = caList,
            rejectUnauthorized = verifyServerCert
        )
        val securityMode = when {
            !verifyServerCert -> MysqlSecurityMode.REQUIRED
            caList.isNotEmpty() -> MysqlSecurityMode.VERIFY_IDENTITY
            else -> MysqlSecurityMode.REQUIRED
        }
        return securityMode to tlsOptions
    }

    private fun escapeSqlStringLiteral(raw: String): String = buildString(raw.length + 2) {
        append('\'')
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
        append('\'')
    }

    private fun throwPdoException(ctx: PhpContext, msg: String, sqlState: String, code: Int): Nothing {
        throw PhpException(
            message = "SQLSTATE[$sqlState]: $msg",
            phpCode = code.toLong(),
            phpFile = ctx.currentFile,
            phpLine = ctx.currentLine,
            phpTrace = ctx.getPhpBacktrace()
        )
    }
}

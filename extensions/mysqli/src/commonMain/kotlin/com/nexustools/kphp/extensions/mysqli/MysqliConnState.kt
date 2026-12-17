package com.nexustools.kphp.extensions.mysqli

import com.nexustools.knode.mysql.MysqlConnection
import com.nexustools.knode.mysql.MysqlResultSet
import com.nexustools.knode.mysql.MysqlSecurityMode

/**
 * Runtime state backing a PHP `mysqli` database connection instance.
 */
class MysqliConnState {
    var connection: MysqlConnection? = null
    var host: String = "127.0.0.1"
    var port: Int = 3306
    var connectTimeoutMs: Long = 5_000L
    var queryTimeoutMs: Long = 30_000L
    var securityMode: MysqlSecurityMode = MysqlSecurityMode.DISABLED
    var connectError: String? = null
    var connectErrno: Int = 0
    var error: String = ""
    var errno: Int = 0
    var sqlState: String = "00000"
    var insertId: Long = 0L
    var affectedRows: Long = 0L
    var fieldCount: Int = 0
    var charset: String = "utf8mb4"
    var reportMode: Int = 0
    var inTransaction: Boolean = false
    val pendingMultiResults: ArrayDeque<MysqlResultSet> = ArrayDeque()
    var currentMultiResult: MysqlResultSet? = null
}

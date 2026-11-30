package com.nexustools.kphp.extensions.mysqli

import com.nexustools.knode.mysql.MysqlPreparedStatement
import com.nexustools.knode.mysql.MysqlResultSet
import com.nexustools.kphp.runtime.PhpReference

/**
 * Runtime state backing a PHP `mysqli_stmt` prepared statement instance.
 */
class MysqliStmtState(
    val connState: MysqliConnState
) {
    var prepared: MysqlPreparedStatement? = null
    var paramTypes: String = ""
    val boundParamRefs: MutableList<PhpReference> = mutableListOf()
    val boundResultRefs: MutableList<PhpReference> = mutableListOf()
    var lastResultSet: MysqlResultSet? = null
    var resultRowCursor: Int = 0
    var affectedRows: Long = 0L
    var insertId: Long = 0L
    var numRows: Long = 0L
    var error: String = ""
    var errno: Int = 0
    var sqlState: String = "00000"
    var closed: Boolean = false
}

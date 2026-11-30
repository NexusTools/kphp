package com.nexustools.kphp.extensions.pdo

import com.nexustools.knode.mysql.MysqlPreparedStatement
import com.nexustools.knode.mysql.MysqlResultSet
import com.nexustools.kphp.runtime.PhpReference
import com.nexustools.kphp.runtime.PhpValue

/**
 * Runtime state backing a PHP `PDOStatement` prepared statement or query cursor.
 */
class PdoStatementState(
    val connState: PdoConnState,
    val originalSql: String,
    val rewritten: PdoSqlRewriter.RewrittenSql,
    val prepared: MysqlPreparedStatement? = null,
    initialResultSet: MysqlResultSet? = null
) {
    val boundPositionalRefs: LinkedHashMap<Int, Pair<PhpReference, Int>> = LinkedHashMap()
    val boundNamedRefs: LinkedHashMap<String, Pair<PhpReference, Int>> = LinkedHashMap()
    var resultSet: MysqlResultSet? = initialResultSet
    var cursor: Int = 0
    var defaultFetchMode: Int = connState.defaultFetchMode
    var fetchArg: PhpValue? = null
    var rowCount: Long = initialResultSet?.affectedRows ?: 0L
    var errorCode: String = "00000"
    var errorInfoMessage: String? = null
    var errorDriverCode: Int? = null
}

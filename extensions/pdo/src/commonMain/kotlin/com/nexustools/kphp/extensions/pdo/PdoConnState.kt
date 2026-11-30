package com.nexustools.kphp.extensions.pdo

import com.nexustools.knode.mysql.MysqlConnection

/**
 * Runtime state backing a PHP `PDO` database connection.
 */
class PdoConnState(
    val driver: String,
    val connection: MysqlConnection
) {
    var errorMode: Int = PdoExtension.ERRMODE_EXCEPTION
    var defaultFetchMode: Int = PdoExtension.FETCH_BOTH
    var caseFolding: Int = PdoExtension.CASE_NATURAL
    var emulatePrepares: Boolean = false
    var lastInsertId: Long = 0L
    var inTransaction: Boolean = false
    var errorCode: String = "00000"
    var errorDriverCode: Int? = null
    var errorMessage: String? = null
}

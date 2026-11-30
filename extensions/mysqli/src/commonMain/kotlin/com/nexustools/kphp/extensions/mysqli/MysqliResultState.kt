package com.nexustools.kphp.extensions.mysqli

import com.nexustools.knode.mysql.MysqlColumnDefinition
import com.nexustools.knode.mysql.MysqlResultSet
import com.nexustools.knode.mysql.MysqlRow
import com.nexustools.kphp.runtime.PhpValue

/**
 * Runtime state backing a PHP `mysqli_result` instance.
 */
class MysqliResultState(
    val resultSet: MysqlResultSet
) {
    var rowIndex: Int = 0
    var fieldIndex: Int = 0
    var freed: Boolean = false

    val numRows: Int
        get() = resultSet.rows.size

    val fieldCount: Int
        get() = resultSet.columns.size

    fun nextRow(): MysqlRow? {
        if (freed || rowIndex >= resultSet.rows.size) return null
        return resultSet.rows[rowIndex++]
    }

    fun nextColumn(): MysqlColumnDefinition? {
        if (freed || fieldIndex >= resultSet.columns.size) return null
        return resultSet.columns[fieldIndex++]
    }

    fun seekRow(offset: Int): Boolean {
        if (freed || offset < 0 || offset >= resultSet.rows.size) return false
        rowIndex = offset
        return true
    }

    companion object {
        fun mysqlValueToPhp(v: Any?): PhpValue = when (v) {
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
    }
}

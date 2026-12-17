package com.nexustools.kphp.extensions.pdo

/**
 * DSN parser and SQL placeholder rewriter translating PDO named parameters (`:name`)
 * into positional `?` placeholders while respecting SQL string literals and comments.
 */
object PdoSqlRewriter {
    data class ParsedDsn(
        val driver: String,
        val host: String,
        val port: Int,
        val database: String?,
        val charset: String?
    )

    data class RewrittenSql(
        val sql: String,
        val namedParams: List<String>,
        val positionalCount: Int
    )

    fun parseDsn(dsn: String): ParsedDsn {
        val colon = dsn.indexOf(':')
        if (colon <= 0) throw IllegalArgumentException("Invalid data source name '$dsn'")
        val driver = dsn.substring(0, colon).trim().lowercase()
        val body = dsn.substring(colon + 1)
        var host = "127.0.0.1"
        var port = 3306
        var db: String? = null
        var charset: String? = null
        for (part in body.split(';')) {
            val eq = part.indexOf('=')
            if (eq <= 0) continue
            val k = part.substring(0, eq).trim().lowercase()
            val v = part.substring(eq + 1).trim()
            when (k) {
                "host" -> host = if (v.equals("localhost", ignoreCase = true)) "127.0.0.1" else v
                "port" -> port = v.toIntOrNull() ?: 3306
                "dbname" -> db = v.ifBlank { null }
                "charset" -> charset = v.ifBlank { null }
            }
        }
        return ParsedDsn(driver, host, port, db, charset)
    }

    fun rewriteNamedParams(sql: String): RewrittenSql {
        val out = StringBuilder(sql.length)
        val named = mutableListOf<String>()
        var positional = 0
        var i = 0
        var quote: Char? = null
        while (i < sql.length) {
            val ch = sql[i]
            if (quote != null) {
                out.append(ch)
                if (ch == '\\' && i + 1 < sql.length) {
                    out.append(sql[++i])
                } else if (ch == quote) {
                    if (i + 1 < sql.length && sql[i + 1] == quote) {
                        out.append(sql[++i])
                    } else {
                        quote = null
                    }
                }
                i++
                continue
            }
            when {
                ch == '\'' || ch == '"' || ch == '`' -> {
                    quote = ch
                    out.append(ch)
                    i++
                }
                ch == '#' -> {
                    val nl = sql.indexOf('\n', i + 1)
                    val end = if (nl < 0) sql.length else nl + 1
                    out.append(sql, i, end)
                    i = end
                }
                ch == '-' && i + 1 < sql.length && sql[i + 1] == '-' &&
                    (i + 2 == sql.length || sql[i + 2] == ' ' || sql[i + 2] == '\t' || sql[i + 2] == '\n' || sql[i + 2] == '\r') -> {
                    val nl = sql.indexOf('\n', i + 2)
                    val end = if (nl < 0) sql.length else nl + 1
                    out.append(sql, i, end)
                    i = end
                }
                ch == '/' && i + 1 < sql.length && sql[i + 1] == '*' -> {
                    val endIdx = sql.indexOf("*/", i + 2)
                    val end = if (endIdx < 0) sql.length else endIdx + 2
                    out.append(sql, i, end)
                    i = end
                }
                ch == '?' -> {
                    positional++
                    out.append('?')
                    i++
                }
                ch == ':' && i + 1 < sql.length && isIdentStart(sql[i + 1]) -> {
                    var j = i + 1
                    while (j < sql.length && isIdentChar(sql[j])) j++
                    val name = sql.substring(i, j)
                    named.add(name)
                    out.append('?')
                    i = j
                }
                else -> {
                    out.append(ch)
                    i++
                }
            }
        }
        return RewrittenSql(out.toString(), named, positional)
    }

    private fun isIdentStart(ch: Char): Boolean = ch in 'a'..'z' || ch in 'A'..'Z' || ch == '_'
    private fun isIdentChar(ch: Char): Boolean = isIdentStart(ch) || ch in '0'..'9'
}

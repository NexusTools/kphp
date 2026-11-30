package com.nexustools.kphp.sapi

/**
 * Execution outcome returned by [KphpCli] or [KphpCompileCli].
 */
data class KphpCliResult(
    val exitCode: Int,
    val stdout: String,
    val stderr: String,
    val isNoop: Boolean = false,
    val lintValid: Boolean? = null
)

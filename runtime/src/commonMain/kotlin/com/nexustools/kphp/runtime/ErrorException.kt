package com.nexustools.kphp.runtime

/**
 * PHP `ErrorException` wrapping an error severity alongside standard exception metadata.
 */
class ErrorException(
    message: String = "",
    phpCode: Long = 0L,
    val severity: Int = PhpError.E_ERROR,
    phpFile: String = "",
    phpLine: Int = 0,
    phpTrace: List<PhpStackFrame> = emptyList(),
    previous: PhpThrowable? = null
) : PhpException(message, phpCode, phpFile, phpLine, phpTrace, previous) {
    override val phpClassName: String
        get() = "ErrorException"
}

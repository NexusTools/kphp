package com.nexustools.kphp.runtime

/**
 * Fatal PHP runtime error (`E_ERROR` / unrecoverable `Error`).
 */
class PhpFatalError(
    message: String = "",
    phpCode: Long = 0L,
    phpFile: String = "",
    phpLine: Int = 0,
    phpTrace: List<PhpStackFrame> = emptyList(),
    previous: PhpThrowable? = null
) : PhpError(message, phpCode, phpFile, phpLine, phpTrace, previous) {
    override val phpClassName: String
        get() = "Error"
}

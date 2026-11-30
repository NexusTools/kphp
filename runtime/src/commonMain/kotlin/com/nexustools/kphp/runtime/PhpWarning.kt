package com.nexustools.kphp.runtime

/**
 * Non-fatal PHP `Warning` diagnostic (`E_WARNING`).
 */
class PhpWarning(
    message: String = "",
    phpCode: Long = PhpError.E_WARNING.toLong(),
    phpFile: String = "",
    phpLine: Int = 0,
    phpTrace: List<PhpStackFrame> = emptyList(),
    previous: PhpThrowable? = null
) : PhpError(message, phpCode, phpFile, phpLine, phpTrace, previous) {
    override val phpClassName: String
        get() = "Warning"
}

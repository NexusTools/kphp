package com.nexustools.kphp.runtime

/**
 * PHP `ValueError` thrown when an argument type is valid but its value is out of domain.
 */
class PhpValueError(
    message: String = "",
    phpCode: Long = 0L,
    phpFile: String = "",
    phpLine: Int = 0,
    phpTrace: List<PhpStackFrame> = emptyList(),
    previous: PhpThrowable? = null
) : PhpError(message, phpCode, phpFile, phpLine, phpTrace, previous) {
    override val phpClassName: String
        get() = "ValueError"
}

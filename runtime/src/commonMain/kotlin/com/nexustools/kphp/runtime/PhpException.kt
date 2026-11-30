package com.nexustools.kphp.runtime

/**
 * Base PHP userland `Exception` class.
 */
open class PhpException(
    message: String = "",
    phpCode: Long = 0L,
    phpFile: String = "",
    phpLine: Int = 0,
    phpTrace: List<PhpStackFrame> = emptyList(),
    previous: PhpThrowable? = null
) : PhpThrowable(message, phpCode, phpFile, phpLine, phpTrace, previous) {
    override val phpClassName: String
        get() = "Exception"
}

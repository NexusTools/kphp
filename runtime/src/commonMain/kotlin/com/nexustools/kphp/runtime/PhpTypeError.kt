package com.nexustools.kphp.runtime

/**
 * PHP `TypeError` thrown when an argument, property, or return value has an incompatible type.
 */
class PhpTypeError(
    message: String = "",
    phpCode: Long = 0L,
    phpFile: String = "",
    phpLine: Int = 0,
    phpTrace: List<PhpStackFrame> = emptyList(),
    previous: PhpThrowable? = null
) : PhpError(message, phpCode, phpFile, phpLine, phpTrace, previous) {
    override val phpClassName: String
        get() = "TypeError"
}

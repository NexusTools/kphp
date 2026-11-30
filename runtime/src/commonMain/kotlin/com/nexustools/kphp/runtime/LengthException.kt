package com.nexustools.kphp.runtime

/**
 * SPL `LengthException` thrown if a length is invalid.
 */
class LengthException(
    message: String = "",
    phpCode: Long = 0L,
    phpFile: String = "",
    phpLine: Int = 0,
    phpTrace: List<PhpStackFrame> = emptyList(),
    previous: PhpThrowable? = null
) : LogicException(message, phpCode, phpFile, phpLine, phpTrace, previous) {
    override val phpClassName: String
        get() = "LengthException"
}

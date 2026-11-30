package com.nexustools.kphp.runtime

/**
 * SPL `InvalidArgumentException` thrown if an argument is not of the expected type or value.
 */
class InvalidArgumentException(
    message: String = "",
    phpCode: Long = 0L,
    phpFile: String = "",
    phpLine: Int = 0,
    phpTrace: List<PhpStackFrame> = emptyList(),
    previous: PhpThrowable? = null
) : LogicException(message, phpCode, phpFile, phpLine, phpTrace, previous) {
    override val phpClassName: String
        get() = "InvalidArgumentException"
}

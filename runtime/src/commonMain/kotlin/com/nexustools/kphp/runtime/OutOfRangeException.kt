package com.nexustools.kphp.runtime

/**
 * SPL `OutOfRangeException` thrown when an illegal index is requested.
 */
class OutOfRangeException(
    message: String = "",
    phpCode: Long = 0L,
    phpFile: String = "",
    phpLine: Int = 0,
    phpTrace: List<PhpStackFrame> = emptyList(),
    previous: PhpThrowable? = null
) : LogicException(message, phpCode, phpFile, phpLine, phpTrace, previous) {
    override val phpClassName: String
        get() = "OutOfRangeException"
}

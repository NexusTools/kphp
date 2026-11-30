package com.nexustools.kphp.runtime

/**
 * SPL `RangeException` thrown to indicate range errors during program execution.
 */
class RangeException(
    message: String = "",
    phpCode: Long = 0L,
    phpFile: String = "",
    phpLine: Int = 0,
    phpTrace: List<PhpStackFrame> = emptyList(),
    previous: PhpThrowable? = null
) : RuntimeException(message, phpCode, phpFile, phpLine, phpTrace, previous) {
    override val phpClassName: String
        get() = "RangeException"
}

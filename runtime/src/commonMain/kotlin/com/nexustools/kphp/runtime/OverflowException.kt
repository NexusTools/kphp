package com.nexustools.kphp.runtime

/**
 * SPL `OverflowException` thrown when adding an element to a full container.
 */
class OverflowException(
    message: String = "",
    phpCode: Long = 0L,
    phpFile: String = "",
    phpLine: Int = 0,
    phpTrace: List<PhpStackFrame> = emptyList(),
    previous: PhpThrowable? = null
) : RuntimeException(message, phpCode, phpFile, phpLine, phpTrace, previous) {
    override val phpClassName: String
        get() = "OverflowException"
}

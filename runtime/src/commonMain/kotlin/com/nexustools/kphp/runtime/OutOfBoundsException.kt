package com.nexustools.kphp.runtime

/**
 * SPL `OutOfBoundsException` thrown if a value is not a valid key.
 */
class OutOfBoundsException(
    message: String = "",
    phpCode: Long = 0L,
    phpFile: String = "",
    phpLine: Int = 0,
    phpTrace: List<PhpStackFrame> = emptyList(),
    previous: PhpThrowable? = null
) : RuntimeException(message, phpCode, phpFile, phpLine, phpTrace, previous) {
    override val phpClassName: String
        get() = "OutOfBoundsException"
}

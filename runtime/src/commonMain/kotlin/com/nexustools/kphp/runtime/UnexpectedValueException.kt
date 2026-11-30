package com.nexustools.kphp.runtime

/**
 * SPL `UnexpectedValueException` thrown if a value does not match with a set of values.
 */
class UnexpectedValueException(
    message: String = "",
    phpCode: Long = 0L,
    phpFile: String = "",
    phpLine: Int = 0,
    phpTrace: List<PhpStackFrame> = emptyList(),
    previous: PhpThrowable? = null
) : RuntimeException(message, phpCode, phpFile, phpLine, phpTrace, previous) {
    override val phpClassName: String
        get() = "UnexpectedValueException"
}

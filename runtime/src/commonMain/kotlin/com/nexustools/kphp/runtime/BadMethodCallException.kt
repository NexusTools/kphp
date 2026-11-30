package com.nexustools.kphp.runtime

/**
 * SPL `BadMethodCallException` thrown when a callback refers to an undefined method.
 */
class BadMethodCallException(
    message: String = "",
    phpCode: Long = 0L,
    phpFile: String = "",
    phpLine: Int = 0,
    phpTrace: List<PhpStackFrame> = emptyList(),
    previous: PhpThrowable? = null
) : BadFunctionCallException(message, phpCode, phpFile, phpLine, phpTrace, previous) {
    override val phpClassName: String
        get() = "BadMethodCallException"
}

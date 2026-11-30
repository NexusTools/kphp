package com.nexustools.kphp.runtime

/**
 * SPL `BadFunctionCallException` thrown when a callback refers to an undefined function or lacks arguments.
 */
open class BadFunctionCallException(
    message: String = "",
    phpCode: Long = 0L,
    phpFile: String = "",
    phpLine: Int = 0,
    phpTrace: List<PhpStackFrame> = emptyList(),
    previous: PhpThrowable? = null
) : LogicException(message, phpCode, phpFile, phpLine, phpTrace, previous) {
    override val phpClassName: String
        get() = "BadFunctionCallException"
}

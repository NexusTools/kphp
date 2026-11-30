package com.nexustools.kphp.runtime

/**
 * SPL `UnderflowException` thrown when removing an element from an empty container.
 */
class UnderflowException(
    message: String = "",
    phpCode: Long = 0L,
    phpFile: String = "",
    phpLine: Int = 0,
    phpTrace: List<PhpStackFrame> = emptyList(),
    previous: PhpThrowable? = null
) : RuntimeException(message, phpCode, phpFile, phpLine, phpTrace, previous) {
    override val phpClassName: String
        get() = "UnderflowException"
}

package com.nexustools.kphp.runtime

/**
 * SPL `RuntimeException` representing errors detected only during execution.
 */
open class RuntimeException(
    message: String = "",
    phpCode: Long = 0L,
    phpFile: String = "",
    phpLine: Int = 0,
    phpTrace: List<PhpStackFrame> = emptyList(),
    previous: PhpThrowable? = null
) : PhpException(message, phpCode, phpFile, phpLine, phpTrace, previous) {
    override val phpClassName: String
        get() = "RuntimeException"
}

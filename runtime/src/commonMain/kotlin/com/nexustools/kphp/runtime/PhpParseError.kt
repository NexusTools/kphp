package com.nexustools.kphp.runtime

/**
 * PHP `ParseError` thrown on invalid PHP syntax during dynamic `eval` or `include`.
 */
class PhpParseError(
    message: String = "",
    phpCode: Long = 0L,
    phpFile: String = "",
    phpLine: Int = 0,
    phpTrace: List<PhpStackFrame> = emptyList(),
    previous: PhpThrowable? = null
) : PhpError(message, phpCode, phpFile, phpLine, phpTrace, previous) {
    override val phpClassName: String
        get() = "ParseError"
}

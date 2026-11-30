package com.nexustools.kphp.runtime

/**
 * Non-fatal PHP `Notice` diagnostic (`E_NOTICE`).
 */
class PhpNotice(
    message: String = "",
    phpCode: Long = PhpError.E_NOTICE.toLong(),
    phpFile: String = "",
    phpLine: Int = 0,
    phpTrace: List<PhpStackFrame> = emptyList(),
    previous: PhpThrowable? = null
) : PhpError(message, phpCode, phpFile, phpLine, phpTrace, previous) {
    override val phpClassName: String
        get() = "Notice"
}

package com.nexustools.kphp.runtime

/**
 * Base PHP `Error` throwable and standard PHP error severity bitmask constants (`E_*`).
 */
open class PhpError(
    message: String = "",
    phpCode: Long = 0L,
    phpFile: String = "",
    phpLine: Int = 0,
    phpTrace: List<PhpStackFrame> = emptyList(),
    previous: PhpThrowable? = null
) : PhpThrowable(message, phpCode, phpFile, phpLine, phpTrace, previous) {
    override val phpClassName: String
        get() = "Error"

    companion object {
        const val E_ERROR: Int = 1
        const val E_WARNING: Int = 2
        const val E_PARSE: Int = 4
        const val E_NOTICE: Int = 8
        const val E_CORE_ERROR: Int = 16
        const val E_CORE_WARNING: Int = 32
        const val E_COMPILE_ERROR: Int = 64
        const val E_COMPILE_WARNING: Int = 128
        const val E_USER_ERROR: Int = 256
        const val E_USER_WARNING: Int = 512
        const val E_USER_NOTICE: Int = 1024
        const val E_STRICT: Int = 2048
        const val E_RECOVERABLE_ERROR: Int = 4096
        const val E_DEPRECATED: Int = 8192
        const val E_USER_DEPRECATED: Int = 16384
        const val E_ALL: Int = 32767
    }
}

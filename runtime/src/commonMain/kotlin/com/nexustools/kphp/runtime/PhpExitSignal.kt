package com.nexustools.kphp.runtime

/**
 * Control-flow signal thrown by PHP `exit` / `die` with an exit code or message status.
 */
class PhpExitSignal(
    val status: PhpValue = PhpValue.PhpInt(0L),
    phpFile: String = "",
    phpLine: Int = 0
) : PhpThrowable("PHP Exit with status ${status.toPhpString()}", status.toPhpInt(), phpFile, phpLine) {
    override val phpClassName: String
        get() = "ExitSignal"

    val exitCode: Int
        get() = when (status) {
            is PhpValue.PhpInt -> status.value.toInt()
            is PhpValue.PhpFloat -> status.value.toInt()
            is PhpValue.PhpBool -> if (status.value) 0 else 1
            is PhpValue.PhpNull -> 0
            is PhpValue.PhpString -> status.asUtf8String().toIntOrNull() ?: 0
            else -> 0
        }
}

package com.nexustools.kphp.abi

/**
 * Host callback context passed to ABI-registered extension functions during invocation.
 */
interface KphpAbiCallContext {
    val lastError: String?

    val runtimeContextHandle: Any?
        get() = null

    fun log(level: Int, message: String)

    fun setLastError(message: String)
}

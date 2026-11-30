package com.nexustools.kphp.abi

/**
 * Exception raised when discovering, loading, or initializing a KPHP extension fails.
 */
open class KphpExtensionLoadException(
    message: String,
    cause: Throwable? = null
) : RuntimeException(message, cause)

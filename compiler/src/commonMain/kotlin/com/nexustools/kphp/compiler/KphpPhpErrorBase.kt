package com.nexustools.kphp.compiler

import com.nexustools.kphp.runtime.PhpError
import com.nexustools.kphp.runtime.PhpValue

/**
 * Zero-arg JVM/Kotlin constructible base bridging userland PHP `Error` subclasses.
 */
open class KphpPhpErrorBase() : PhpError("") {
    var phpMessageOverride: Any? = null
    var phpCodeOverride: Any? = null

    override val message: String?
        get() {
            val raw = phpMessageOverride ?: return super.message
            return when (raw) {
                is String -> raw
                is PhpValue.PhpString -> raw.asUtf8String()
                is PhpValue -> raw.toPhpString()
                else -> raw.toString()
            }
        }

    override val phpClassName: String
        get() {
            val simple = this::class.simpleName
            return if (simple == null || simple == "KphpPhpErrorBase") "Error" else simple
        }
}

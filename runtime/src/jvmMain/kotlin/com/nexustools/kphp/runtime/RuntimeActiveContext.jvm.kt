package com.nexustools.kphp.runtime

private val currentContextLocal = ThreadLocal<PhpContext?>()

internal actual fun currentPhpContextOrNull(): PhpContext? = currentContextLocal.get()

internal actual fun setCurrentPhpContext(context: PhpContext?): PhpContext? {
    val prev = currentContextLocal.get()
    if (context == null) {
        currentContextLocal.remove()
    } else {
        currentContextLocal.set(context)
    }
    return prev
}

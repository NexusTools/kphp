package com.nexustools.kphp.runtime

import kotlin.native.concurrent.ThreadLocal

@ThreadLocal
private var currentNativeContext: PhpContext? = null

internal actual fun currentPhpContextOrNull(): PhpContext? = currentNativeContext

internal actual fun setCurrentPhpContext(context: PhpContext?): PhpContext? {
    val prev = currentNativeContext
    currentNativeContext = context
    return prev
}

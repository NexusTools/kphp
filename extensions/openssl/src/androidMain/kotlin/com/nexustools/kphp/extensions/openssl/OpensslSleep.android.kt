package com.nexustools.kphp.extensions.openssl

internal actual fun opensslSleepMillis(ms: Long) {
    if (ms > 0L) Thread.sleep(ms)
}

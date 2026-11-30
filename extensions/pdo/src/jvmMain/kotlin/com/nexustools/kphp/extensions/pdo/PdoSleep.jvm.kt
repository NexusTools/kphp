package com.nexustools.kphp.extensions.pdo

internal actual fun pdoSleepMillis(ms: Long) {
    if (ms > 0L) Thread.sleep(ms)
}

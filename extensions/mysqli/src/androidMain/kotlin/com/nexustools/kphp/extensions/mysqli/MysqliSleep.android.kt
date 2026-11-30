package com.nexustools.kphp.extensions.mysqli

internal actual fun mysqliSleepMillis(ms: Long) {
    if (ms > 0L) Thread.sleep(ms)
}

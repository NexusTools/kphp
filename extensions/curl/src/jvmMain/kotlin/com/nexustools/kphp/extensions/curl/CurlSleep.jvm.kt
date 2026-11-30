package com.nexustools.kphp.extensions.curl

internal actual fun curlSleepMillis(ms: Long) {
    if (ms > 0L) Thread.sleep(ms)
}

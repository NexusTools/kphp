@file:OptIn(kotlinx.cinterop.ExperimentalForeignApi::class)

package com.nexustools.kphp.extensions.mysqli

import platform.posix.usleep

internal actual fun mysqliSleepMillis(ms: Long) {
    if (ms > 0L) {
        usleep((ms.coerceAtMost(1_000_000L) * 1000L).toUInt())
    }
}

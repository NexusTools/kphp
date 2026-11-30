package com.nexustools.kphp.extensions.mysqli

import com.nexustools.knode.loop.KNodeEventLoop
import com.nexustools.knode.promise.KNodePromise

internal expect fun mysqliSleepMillis(ms: Long)

internal object MysqliSyncBridge {
    fun <T> awaitPromise(promise: KNodePromise<T>, timeoutMs: Long = 30_000L): T {
        val loop = KNodeEventLoop.current()
        var settled = false
        var value: T? = null
        var error: Throwable? = null
        promise.then(
            onFulfilled = { v ->
                value = v
                settled = true
                Unit
            },
            onRejected = { e ->
                error = e
                settled = true
                Unit
            }
        )
        val deadline = loop.hook.monotonicNanos() + timeoutMs * 1_000_000L
        while (!settled) {
            loop.runOnce()
            if (settled) break
            if (timeoutMs > 0L && loop.hook.monotonicNanos() > deadline) {
                throw RuntimeException("MySQLi operation timed out after ${timeoutMs}ms")
            }
            mysqliSleepMillis(1L)
        }
        error?.let { throw it }
        @Suppress("UNCHECKED_CAST")
        return value as T
    }
}

package com.nexustools.kphp.runtime

import com.nexustools.knode.exception.KNodeException
import com.nexustools.knode.loop.KNodeEventLoop
import com.nexustools.knode.promise.KNodePromise
import kotlin.concurrent.Volatile

/**
 * Shared synchronous-to-asynchronous bridge for awaiting [KNodePromise] instances
 * via [KNodeEventLoop.runUntil] without polling loops, sleeps, or blocking coroutine wrappers.
 */
object KphpAsyncBridge {
    private class AwaitState<T> {
        @Volatile
        var settled: Boolean = false

        @Volatile
        var value: T? = null

        @Volatile
        var error: Throwable? = null
    }

    /**
     * Pumps [KNodeEventLoop.current] until [promise] settles or [timeoutMs] elapses.
     *
     * @throws KNodeException when [timeoutMs] expires before [promise] settles.
     */
    fun <T> awaitPromise(promise: KNodePromise<T>, timeoutMs: Long = 30_000L): T {
        val loop = KNodeEventLoop.current()
        val state = AwaitState<T>()
        promise.then(
            onFulfilled = { v ->
                state.value = v
                state.settled = true
                loop.enqueuePendingCallback {}
            },
            onRejected = { err ->
                state.error = err
                state.settled = true
                loop.enqueuePendingCallback {}
            }
        )
        val effectiveTimeout = if (timeoutMs > 0L) timeoutMs else -1L
        val completed = loop.runUntil(effectiveTimeout) { state.settled }
        if (!completed && !state.settled) {
            throw KNodeException("Async operation timed out after ${timeoutMs}ms", code = "ETIMEDOUT")
        }
        state.error?.let { throw it }
        @Suppress("UNCHECKED_CAST")
        return state.value as T
    }
}

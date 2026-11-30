package com.nexustools.kphp.extensions.curl

import com.nexustools.kphp.runtime.PhpValue

/**
 * Mutable state backing a PHP `CurlMultiHandle` batch executor.
 */
class CurlMultiState {
    data class CompletedMessage(
        val handleObj: PhpValue.PhpObject,
        val resultCode: Int
    )

    val handles: MutableList<PhpValue.PhpObject> = mutableListOf()
    val completedQueue: ArrayDeque<CompletedMessage> = ArrayDeque()
    var runningCount: Int = 0
}

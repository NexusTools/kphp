package com.nexustools.kphp.runtime

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runBlocking

internal actual fun <T> runRuntimeSyncBlocking(block: suspend CoroutineScope.() -> T): T =
    runBlocking(Dispatchers.Default, block)

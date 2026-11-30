package com.nexustools.kphp.runtime

import kotlinx.coroutines.CoroutineScope

internal expect fun <T> runRuntimeSyncBlocking(block: suspend CoroutineScope.() -> T): T

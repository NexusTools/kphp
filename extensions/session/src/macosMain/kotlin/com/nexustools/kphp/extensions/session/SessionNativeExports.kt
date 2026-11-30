package com.nexustools.kphp.extensions.session

import com.nexustools.kphp.abi.KphpNativeHostAbiBridge
import kotlinx.cinterop.COpaquePointer
import kotlinx.cinterop.ExperimentalForeignApi
import kotlin.experimental.ExperimentalNativeApi

@OptIn(ExperimentalNativeApi::class, ExperimentalForeignApi::class)
@CName("kphp_ext_session_init")
fun kphpExtSessionInit(abi: COpaquePointer?): Int =
    KphpNativeHostAbiBridge.initProviderWithHostTable(abi, SessionExtension())

@OptIn(ExperimentalNativeApi::class)
@CName("kphp_ext_session_shutdown")
fun kphpExtSessionShutdown() {
    KphpNativeHostAbiBridge.shutdownProvider("session")
}

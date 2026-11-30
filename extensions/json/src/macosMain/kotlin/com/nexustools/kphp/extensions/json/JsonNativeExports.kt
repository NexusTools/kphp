package com.nexustools.kphp.extensions.json

import com.nexustools.kphp.abi.KphpNativeHostAbiBridge
import kotlinx.cinterop.COpaquePointer
import kotlinx.cinterop.ExperimentalForeignApi
import kotlin.experimental.ExperimentalNativeApi

@OptIn(ExperimentalNativeApi::class, ExperimentalForeignApi::class)
@CName("kphp_ext_json_init")
fun kphpExtJsonInit(abi: COpaquePointer?): Int =
    KphpNativeHostAbiBridge.initProviderWithHostTable(abi, JsonExtension())

@OptIn(ExperimentalNativeApi::class)
@CName("kphp_ext_json_shutdown")
fun kphpExtJsonShutdown() {
    KphpNativeHostAbiBridge.shutdownProvider("json")
}

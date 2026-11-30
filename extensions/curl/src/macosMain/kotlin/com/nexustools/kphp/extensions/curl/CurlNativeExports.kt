package com.nexustools.kphp.extensions.curl

import com.nexustools.kphp.abi.KphpNativeHostAbiBridge
import kotlinx.cinterop.COpaquePointer
import kotlinx.cinterop.ExperimentalForeignApi
import kotlin.experimental.ExperimentalNativeApi

@OptIn(ExperimentalNativeApi::class, ExperimentalForeignApi::class)
@CName("kphp_ext_curl_init")
fun kphpExtCurlInit(abi: COpaquePointer?): Int =
    KphpNativeHostAbiBridge.initProviderWithHostTable(abi, CurlExtension())

@OptIn(ExperimentalNativeApi::class)
@CName("kphp_ext_curl_shutdown")
fun kphpExtCurlShutdown() {
    KphpNativeHostAbiBridge.shutdownProvider("curl")
}

package com.nexustools.kphp.extensions.pcre

import com.nexustools.kphp.abi.KphpNativeHostAbiBridge
import kotlinx.cinterop.COpaquePointer
import kotlinx.cinterop.ExperimentalForeignApi
import kotlin.experimental.ExperimentalNativeApi

@OptIn(ExperimentalNativeApi::class, ExperimentalForeignApi::class)
@CName("kphp_ext_pcre_init")
fun kphpExtPcreInit(abi: COpaquePointer?): Int =
    KphpNativeHostAbiBridge.initProviderWithHostTable(abi, PcreExtension())

@OptIn(ExperimentalNativeApi::class)
@CName("kphp_ext_pcre_shutdown")
fun kphpExtPcreShutdown() {
    KphpNativeHostAbiBridge.shutdownProvider("pcre")
}

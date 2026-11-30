package com.nexustools.kphp.extensions.gd

import com.nexustools.kphp.abi.KphpNativeHostAbiBridge
import kotlinx.cinterop.COpaquePointer
import kotlinx.cinterop.ExperimentalForeignApi
import kotlin.experimental.ExperimentalNativeApi

@OptIn(ExperimentalNativeApi::class, ExperimentalForeignApi::class)
@CName("kphp_ext_gd_init")
fun kphpExtGdInit(abi: COpaquePointer?): Int =
    KphpNativeHostAbiBridge.initProviderWithHostTable(abi, GdExtension())

@OptIn(ExperimentalNativeApi::class)
@CName("kphp_ext_gd_shutdown")
fun kphpExtGdShutdown() {
    KphpNativeHostAbiBridge.shutdownProvider("gd")
}

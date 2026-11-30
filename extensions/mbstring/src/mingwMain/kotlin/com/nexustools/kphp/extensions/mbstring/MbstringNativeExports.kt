package com.nexustools.kphp.extensions.mbstring

import com.nexustools.kphp.abi.KphpNativeHostAbiBridge
import kotlinx.cinterop.COpaquePointer
import kotlinx.cinterop.ExperimentalForeignApi
import kotlin.experimental.ExperimentalNativeApi

@OptIn(ExperimentalNativeApi::class, ExperimentalForeignApi::class)
@CName("kphp_ext_mbstring_init")
fun kphpExtMbstringInit(abi: COpaquePointer?): Int =
    KphpNativeHostAbiBridge.initProviderWithHostTable(abi, MbstringExtension())

@OptIn(ExperimentalNativeApi::class)
@CName("kphp_ext_mbstring_shutdown")
fun kphpExtMbstringShutdown() {
    KphpNativeHostAbiBridge.shutdownProvider("mbstring")
}

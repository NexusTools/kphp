package com.nexustools.kphp.extensions.hash

import com.nexustools.kphp.abi.KphpNativeHostAbiBridge
import kotlinx.cinterop.COpaquePointer
import kotlinx.cinterop.ExperimentalForeignApi
import kotlin.experimental.ExperimentalNativeApi

@OptIn(ExperimentalNativeApi::class, ExperimentalForeignApi::class)
@CName("kphp_ext_hash_init")
fun kphpExtHashInit(abi: COpaquePointer?): Int =
    KphpNativeHostAbiBridge.initProviderWithHostTable(abi, HashExtension())

@OptIn(ExperimentalNativeApi::class)
@CName("kphp_ext_hash_shutdown")
fun kphpExtHashShutdown() {
    KphpNativeHostAbiBridge.shutdownProvider("hash")
}

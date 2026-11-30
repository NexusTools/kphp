package com.nexustools.kphp.extensions.mysqli

import com.nexustools.kphp.abi.KphpNativeHostAbiBridge
import kotlinx.cinterop.COpaquePointer
import kotlinx.cinterop.ExperimentalForeignApi
import kotlin.experimental.ExperimentalNativeApi

@OptIn(ExperimentalNativeApi::class, ExperimentalForeignApi::class)
@CName("kphp_ext_mysqli_init")
fun kphpExtMysqliInit(abi: COpaquePointer?): Int =
    KphpNativeHostAbiBridge.initProviderWithHostTable(abi, MysqliExtension())

@OptIn(ExperimentalNativeApi::class)
@CName("kphp_ext_mysqli_shutdown")
fun kphpExtMysqliShutdown() {
    KphpNativeHostAbiBridge.shutdownProvider("mysqli")
}

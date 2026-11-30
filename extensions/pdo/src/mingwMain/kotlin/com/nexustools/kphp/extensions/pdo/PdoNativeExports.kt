package com.nexustools.kphp.extensions.pdo

import com.nexustools.kphp.abi.KphpNativeHostAbiBridge
import kotlinx.cinterop.COpaquePointer
import kotlinx.cinterop.ExperimentalForeignApi
import kotlin.experimental.ExperimentalNativeApi

@OptIn(ExperimentalNativeApi::class, ExperimentalForeignApi::class)
@CName("kphp_ext_pdo_init")
fun kphpExtPdoInit(abi: COpaquePointer?): Int =
    KphpNativeHostAbiBridge.initProviderWithHostTable(abi, PdoExtension())

@OptIn(ExperimentalNativeApi::class)
@CName("kphp_ext_pdo_shutdown")
fun kphpExtPdoShutdown() {
    KphpNativeHostAbiBridge.shutdownProvider("pdo")
}

package com.nexustools.kphp.extensions.openssl

import com.nexustools.kphp.abi.KphpNativeHostAbiBridge
import kotlinx.cinterop.COpaquePointer
import kotlinx.cinterop.ExperimentalForeignApi
import kotlin.experimental.ExperimentalNativeApi

@OptIn(ExperimentalNativeApi::class, ExperimentalForeignApi::class)
@CName("kphp_ext_openssl_init")
fun kphpExtOpensslInit(abi: COpaquePointer?): Int =
    KphpNativeHostAbiBridge.initProviderWithHostTable(abi, OpensslExtension())

@OptIn(ExperimentalNativeApi::class)
@CName("kphp_ext_openssl_shutdown")
fun kphpExtOpensslShutdown() {
    KphpNativeHostAbiBridge.shutdownProvider("openssl")
}

package com.nexustools.kphp.extensions.spl

import com.nexustools.kphp.abi.KphpNativeHostAbiBridge
import kotlinx.cinterop.COpaquePointer
import kotlinx.cinterop.ExperimentalForeignApi
import kotlin.experimental.ExperimentalNativeApi

/**
 * Native dynamic library entrypoints for the KPHP `spl` extension (Windows).
 */
@OptIn(ExperimentalNativeApi::class, ExperimentalForeignApi::class)
@CName("kphp_ext_spl_init")
fun kphpExtSplInit(abi: COpaquePointer?): Int =
    KphpNativeHostAbiBridge.initProviderWithHostTable(abi, SplExtension())

/**
 * Native dynamic library shutdown entrypoint for the KPHP `spl` extension (Windows).
 */
@OptIn(ExperimentalNativeApi::class)
@CName("kphp_ext_spl_shutdown")
fun kphpExtSplShutdown() {
    KphpNativeHostAbiBridge.shutdownProvider("spl")
}

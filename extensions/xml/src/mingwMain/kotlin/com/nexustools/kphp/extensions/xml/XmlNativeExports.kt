package com.nexustools.kphp.extensions.xml

import com.nexustools.kphp.abi.KphpNativeHostAbiBridge
import kotlinx.cinterop.COpaquePointer
import kotlinx.cinterop.ExperimentalForeignApi
import kotlin.experimental.ExperimentalNativeApi

/**
 * Native dynamic library entrypoints for the KPHP `xml` extension (Windows).
 */
@OptIn(ExperimentalNativeApi::class, ExperimentalForeignApi::class)
@CName("kphp_ext_xml_init")
fun kphpExtXmlInit(abi: COpaquePointer?): Int =
    KphpNativeHostAbiBridge.initProviderWithHostTable(abi, XmlExtension())

/**
 * Native dynamic library shutdown entrypoint for the KPHP `xml` extension (Windows).
 */
@OptIn(ExperimentalNativeApi::class)
@CName("kphp_ext_xml_shutdown")
fun kphpExtXmlShutdown() {
    KphpNativeHostAbiBridge.shutdownProvider("xml")
}

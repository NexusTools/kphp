package com.nexustools.kphp.abi

import kotlinx.cinterop.COpaquePointer
import kotlinx.cinterop.ExperimentalForeignApi

@OptIn(ExperimentalForeignApi::class)
internal actual object KphpNativeLibrarySupport {
    actual fun open(path: String): COpaquePointer {
        throw KphpExtensionLoadException(
            "Dynamic library loading from '$path' is not supported on iOS; use registerBundledProvider()"
        )
    }

    actual fun symbol(handle: COpaquePointer, name: String): COpaquePointer? = null

    actual fun close(handle: COpaquePointer) {}
}

package com.nexustools.kphp.abi

import kotlinx.cinterop.COpaquePointer
import kotlinx.cinterop.ExperimentalForeignApi
import kotlinx.cinterop.toKString
import platform.posix.RTLD_NOW
import platform.posix.dlclose
import platform.posix.dlerror
import platform.posix.dlopen
import platform.posix.dlsym

@OptIn(ExperimentalForeignApi::class)
internal actual object KphpNativeLibrarySupport {
    actual fun open(path: String): COpaquePointer {
        val handle = dlopen(path, RTLD_NOW)
        if (handle == null) {
            val err = dlerror()?.toKString() ?: "unknown dlopen error"
            throw KphpExtensionLoadException("dlopen('$path') failed: $err")
        }
        return handle
    }

    actual fun symbol(handle: COpaquePointer, name: String): COpaquePointer? =
        dlsym(handle, name)

    actual fun close(handle: COpaquePointer) {
        dlclose(handle)
    }
}

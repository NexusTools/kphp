package com.nexustools.kphp.abi

import kotlinx.cinterop.COpaquePointer
import kotlinx.cinterop.ExperimentalForeignApi
import kotlinx.cinterop.reinterpret
import platform.windows.FreeLibrary
import platform.windows.GetLastError
import platform.windows.GetProcAddress
import platform.windows.HMODULE
import platform.windows.LoadLibraryW

@OptIn(ExperimentalForeignApi::class)
internal actual object KphpNativeLibrarySupport {
    actual fun open(path: String): COpaquePointer {
        val handle = LoadLibraryW(path)
            ?: throw KphpExtensionLoadException("LoadLibraryW('$path') failed with Win32 error ${GetLastError()}")
        return handle
    }

    actual fun symbol(handle: COpaquePointer, name: String): COpaquePointer? {
        val mod: HMODULE = handle.reinterpret()
        val proc = GetProcAddress(mod, name) ?: return null
        return proc.reinterpret()
    }

    actual fun close(handle: COpaquePointer) {
        val mod: HMODULE = handle.reinterpret()
        FreeLibrary(mod)
    }
}

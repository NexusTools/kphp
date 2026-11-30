package com.nexustools.kphp.abi

import kotlinx.cinterop.COpaquePointer
import kotlinx.cinterop.ExperimentalForeignApi

/**
 * Low-level OS dynamic library operations (`LoadLibraryA`/`GetProcAddress`/`FreeLibrary` on Windows,
 * `dlopen`/`dlsym`/`dlclose` on Linux/macOS).
 */
@OptIn(ExperimentalForeignApi::class)
internal expect object KphpNativeLibrarySupport {
    fun open(path: String): COpaquePointer

    fun symbol(handle: COpaquePointer, name: String): COpaquePointer?

    fun close(handle: COpaquePointer)
}

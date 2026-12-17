package com.nexustools.kphp.abi

/**
 * Lifecycle handle for an extension loaded by [KphpExtensionLoader], supporting explicit
 * shutdown and native library unloading.
 */
class KphpLoadedExtension(
    val descriptor: KphpExtensionDescriptor,
    val source: String,
    private val onUnload: () -> Unit = {}
) : AutoCloseable {
    var isLoaded: Boolean = true
        private set

    fun unload() {
        if (!isLoaded) return
        isLoaded = false
        onUnload()
    }

    override fun close() {
        unload()
    }
}

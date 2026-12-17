package com.nexustools.kphp.abi

class JvmTestAlphaProvider : KphpExtensionProvider {
    override val descriptor: KphpExtensionDescriptor = KphpExtensionDescriptor(
        name = "jvm_alpha",
        version = "1.0.0"
    )

    override fun register(registrar: KphpExtensionRegistrar) {
        registrar.registerExtensionMetadata(descriptor)
        registrar.registerConstantString("JVM_ALPHA", "ok")
    }
}

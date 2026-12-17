package com.nexustools.kphp.abi

class JvmTestBetaProvider : KphpExtensionProvider {
    override val descriptor: KphpExtensionDescriptor = KphpExtensionDescriptor(
        name = "jvm_beta",
        version = "1.0.0"
    )

    override fun register(registrar: KphpExtensionRegistrar) {
        registrar.registerExtensionMetadata(descriptor)
        registrar.registerConstantString("JVM_BETA", "ok")
    }
}

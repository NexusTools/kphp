package com.nexustools.kphp.runtime

/**
 * Base contract for modular PHP extensions (`json`, `pcre`, `mbstring`, `spl`, `hash`, etc.)
 * registering constants, functions, classes, and interfaces onto a [PhpEngine].
 */
abstract class PhpExtension {
    abstract val name: String

    open val version: String
        get() = PhpEngine.VERSION

    val constants: MutableMap<String, PhpValue> = LinkedHashMap()
    val functions: MutableMap<String, PhpFunction> = LinkedHashMap()
    val classes: MutableMap<String, PhpClassMeta> = LinkedHashMap()
    val interfaces: MutableMap<String, PhpInterfaceMeta> = LinkedHashMap()

    fun registerConstant(name: String, value: PhpValue) {
        constants[name] = value
    }

    fun registerFunction(name: String, fn: PhpFunction) {
        functions[PhpIdentifiers.normalizeRegistryName(name)] = fn
    }

    fun registerClass(meta: PhpClassMeta) {
        classes[meta.registryName] = meta
    }

    fun registerInterface(meta: PhpInterfaceMeta) {
        interfaces[meta.registryName] = meta
    }

    abstract fun onInit(engine: PhpEngine)

    open fun onClose(engine: PhpEngine) {}
}

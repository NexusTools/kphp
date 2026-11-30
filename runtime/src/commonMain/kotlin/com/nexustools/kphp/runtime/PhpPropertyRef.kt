package com.nexustools.kphp.runtime

/**
 * Lvalue reference to an object property (`$obj->prop`), supporting declared slots,
 * dynamic properties, property hooks, and `__get` / `__set` / `__isset` / `__unset`.
 */
class PhpPropertyRef(
    private val ctx: PhpContext,
    private val target: PhpReference,
    private val propertyName: String
) : PhpReference() {
    private val cleanName: String = propertyName.removePrefix("$")

    override fun get(): PhpValue = ctx.getProperty(target.get(), cleanName)

    override fun set(value: PhpValue): PhpValue = ctx.setProperty(target.get(), cleanName, value)

    override fun isset(): Boolean = ctx.issetProperty(target.get(), cleanName)

    override fun unset() {
        ctx.unsetProperty(target.get(), cleanName)
    }
}

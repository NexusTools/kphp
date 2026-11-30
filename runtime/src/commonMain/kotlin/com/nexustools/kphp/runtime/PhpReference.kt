package com.nexustools.kphp.runtime

/**
 * Abstract PHP reference / lvalue cell supporting by-value and by-reference (`=&`) bindings.
 */
abstract class PhpReference {
    abstract fun get(): PhpValue

    abstract fun set(value: PhpValue): PhpValue

    open fun setFrom(other: PhpReference): PhpValue = set(other.get())

    open fun isset(): Boolean = get() !is PhpValue.PhpNull

    open fun unset() {
        set(PhpValue.PhpNull)
    }
}

package com.nexustools.kphp.runtime

/**
 * Mutable PHP variable cell supporting COW array sharing on assignment and shared aliasing via `=&`.
 */
class PhpVariableCell(
    initialValue: PhpValue = PhpValue.PhpNull
) : PhpReference() {
    private var stored: PhpValue = if (initialValue is PhpValue.PhpArray) initialValue.share() else initialValue

    override fun get(): PhpValue = stored

    override fun set(value: PhpValue): PhpValue {
        val next = if (value is PhpValue.PhpArray) value.share() else value
        stored = next
        return next
    }

    override fun setFrom(other: PhpReference): PhpValue = set(other.get())

    override fun toString(): String = stored.toPhpString()
}

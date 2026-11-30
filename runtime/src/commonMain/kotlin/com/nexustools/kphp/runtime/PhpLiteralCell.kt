package com.nexustools.kphp.runtime

/**
 * Immutable literal reference wrapper; attempting to mutate throws a [PhpFatalError].
 */
class PhpLiteralCell(
    val value: PhpValue
) : PhpReference() {
    override fun get(): PhpValue = value

    override fun set(value: PhpValue): PhpValue {
        throw PhpFatalError("Literals cannot be changed")
    }

    override fun toString(): String = value.toPhpString()
}

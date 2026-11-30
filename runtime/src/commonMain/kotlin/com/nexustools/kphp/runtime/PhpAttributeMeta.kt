package com.nexustools.kphp.runtime

/**
 * Runtime representation of a PHP 8 attribute (`#[Attr(...)]`) attached to a symbol.
 */
data class PhpAttributeMeta(
    val name: String,
    val arguments: PhpValue.PhpArray = PhpValue.PhpArray()
)

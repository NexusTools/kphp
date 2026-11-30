package com.nexustools.kphp.runtime

/**
 * Runtime metadata describing a PHP class, trait, or promoted property (including PHP 8.4 hooks).
 */
data class PhpPropertyMeta(
    val name: String,
    val visibility: PhpVisibility = PhpVisibility.PUBLIC,
    val setVisibility: PhpVisibility? = null,
    val isStatic: Boolean = false,
    val isReadOnly: Boolean = false,
    val type: String? = null,
    val defaultValue: PhpValue = PhpValue.PhpNull,
    val hasDefault: Boolean = true,
    val declaringClassName: String = "",
    val attributes: List<PhpAttributeMeta> = emptyList(),
    val getHook: ((PhpContext, PhpValue.PhpObject) -> PhpValue)? = null,
    val setHook: ((PhpContext, PhpValue.PhpObject, PhpValue) -> Unit)? = null
) {
    val hasHooks: Boolean
        get() = getHook != null || setHook != null
}

package com.nexustools.kphp.runtime

/**
 * Runtime metadata describing a PHP function, method, or closure parameter.
 */
data class PhpParameterMeta(
    val name: String,
    val position: Int,
    val isOptional: Boolean = false,
    val hasDefault: Boolean = false,
    val defaultValue: PhpValue = PhpValue.PhpNull,
    val type: String? = null,
    val allowsNull: Boolean = true,
    val byRef: Boolean = false,
    val isVariadic: Boolean = false,
    val attributes: List<PhpAttributeMeta> = emptyList()
)

package com.nexustools.kphp.runtime

/**
 * Original-cased reflection metadata preserved separately from lowercase canonical registry keys.
 */
data class PhpReflectionMetadata(
    val originalName: String,
    val originalClassName: String = "",
    val originalNamespace: String = "",
    val canonicalName: String = "",
    val filePath: String = ""
)

package com.nexustools.kphp.runtime

/**
 * Trait composition adaptation directive (`insteadof` conflict exclusion or `as` aliasing/visibility change).
 */
sealed class PhpTraitAdaptation {
    abstract val traitName: String?
    abstract val methodName: String

    data class InsteadOf(
        override val traitName: String?,
        override val methodName: String,
        val excludedTraits: List<String>
    ) : PhpTraitAdaptation()

    data class Alias(
        override val traitName: String?,
        override val methodName: String,
        val alias: String? = null,
        val newVisibility: PhpVisibility? = null
    ) : PhpTraitAdaptation()
}

package com.nexustools.kphp.runtime

/**
 * PHP member visibility modifier (`public`, `protected`, `private`).
 */
enum class PhpVisibility {
    PUBLIC,
    PROTECTED,
    PRIVATE;

    fun phpName(): String = name.lowercase()

    companion object {
        fun parse(raw: String?): PhpVisibility = when (raw?.trim()?.lowercase()) {
            "protected" -> PROTECTED
            "private" -> PRIVATE
            else -> PUBLIC
        }
    }
}

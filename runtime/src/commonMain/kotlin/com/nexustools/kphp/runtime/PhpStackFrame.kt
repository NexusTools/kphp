package com.nexustools.kphp.runtime

/**
 * Single virtualized PHP call-stack frame produced by `debug_backtrace()` and exceptions.
 */
data class PhpStackFrame(
    val file: String,
    val line: Int,
    val function: String = "{main}",
    val className: String? = null,
    val type: String? = null,
    val args: List<PhpValue> = emptyList(),
    val targetObject: PhpValue.PhpObject? = null
) {
    fun formatLine(index: Int): String {
        val loc = if (file.isNotEmpty()) "$file($line)" else "[internal function]"
        val call = if (!className.isNullOrEmpty()) {
            "$className${type ?: "->"}$function()"
        } else {
            "$function()"
        }
        return "#$index $loc: $call"
    }
}

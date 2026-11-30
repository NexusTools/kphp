package com.nexustools.kphp.runtime

/**
 * Static per-function/per-method call-frame descriptor enabling zero-allocation lightweight
 * stack frames with lazy original-cased formatting for backtraces and exceptions.
 */
data class PhpFrameMetadata(
    val canonicalId: String,
    val originalClassName: String = "",
    val originalFunctionName: String,
    val originalNamespace: String = "",
    val filePath: String = "",
    val callKind: String = "->"
) {
    /**
     * Returns the display class name (`OriginalNs\OriginalClass`) or empty string for free functions.
     */
    fun displayClassName(): String = when {
        originalClassName.isEmpty() -> ""
        originalNamespace.isEmpty() || originalClassName.contains('\\') -> originalClassName
        else -> "$originalNamespace\\$originalClassName"
    }

    /**
     * Returns the display function or method name without class prefix.
     */
    fun displayFunctionName(): String = when {
        originalClassName.isNotEmpty() -> originalFunctionName
        originalNamespace.isEmpty() || originalFunctionName.contains('\\') -> originalFunctionName
        else -> "$originalNamespace\\$originalFunctionName"
    }

    /**
     * Materializes the formatted `OriginalNs\OriginalClass::originalMethod` (or function) string lazily.
     */
    fun formatCallableName(): String {
        val cls = displayClassName()
        return if (cls.isNotEmpty()) "$cls$callKind$originalFunctionName" else displayFunctionName()
    }
}

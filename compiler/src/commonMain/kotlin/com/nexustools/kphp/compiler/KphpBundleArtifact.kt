package com.nexustools.kphp.compiler

import com.nexustools.kphp.optimizer.PhpOptimizationReport

/**
 * Emitted Stage 1 / Stage 2 compilation bundle (executable fat/class JAR, native bundle manifest
 * & artifacts, or 1:1 Kotlin/Java wrapper sources).
 */
data class KphpBundleArtifact(
    val target: KphpBundleTarget,
    val binaryEntries: Map<String, ByteArray> = emptyMap(),
    val textSources: Map<String, String> = emptyMap(),
    val mainClassName: String? = null,
    val isNoop: Boolean = false,
    val optimizationReport: PhpOptimizationReport? = null
)

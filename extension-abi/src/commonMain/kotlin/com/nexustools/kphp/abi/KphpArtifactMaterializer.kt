package com.nexustools.kphp.abi

import com.nexustools.jitdynamo.ir.DynamoPrecompiledArtifactDescriptor

/**
 * Materializes an extension-specific precompiled runtime artifact (such as a compiled
 * PCRE pattern, JSON execution plan, or normalized hash algorithm plan) from a
 * [DynamoPrecompiledArtifactDescriptor] once at module load.
 */
fun interface KphpArtifactMaterializer {
    fun materialize(descriptor: DynamoPrecompiledArtifactDescriptor, payload: Any?): Any?
}

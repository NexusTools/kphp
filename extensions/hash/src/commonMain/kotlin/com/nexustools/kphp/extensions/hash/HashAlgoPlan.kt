package com.nexustools.kphp.extensions.hash

/**
 * Precompiled hash algorithm descriptor materialized from a `kphp.hash.algo`
 * [com.nexustools.jitdynamo.ir.DynamoPrecompiledArtifactDescriptor] once at module load.
 */
data class HashAlgoPlan(
    val normalizedAlgo: String,
    val digestLengthBytes: Int,
    val isSupported: Boolean
)

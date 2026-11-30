package com.nexustools.kphp.extensions.json

/**
 * Precompiled JSON operation plan materialized from a `kphp.json.plan`
 * [com.nexustools.jitdynamo.ir.DynamoPrecompiledArtifactDescriptor] once at module load.
 */
data class JsonCodecPlan(
    val operation: String,
    val flags: Int,
    val maxDepth: Int,
    val associative: Boolean? = null
)

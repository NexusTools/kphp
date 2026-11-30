package com.nexustools.kphp.optimizer

/**
 * Policy governing unresolvable dynamic `include`/`require` paths in Stage 2 whole-program optimization.
 */
enum class StaticImportPolicy {
    /** Throw [UnresolvableDynamicImportException] when any reachable import path cannot be statically resolved. */
    STRICT,

    /** Preserve unresolvable imports as runtime boundaries and mark the environment open-world. */
    HYBRID_BOUNDARY
}

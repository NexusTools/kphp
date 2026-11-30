package com.nexustools.kphp.optimizer

/**
 * Classification reason explaining why a standalone PHP entrypoint is a provable no-op.
 */
enum class PhpNoopReason {
    EMPTY_FILE,
    DECLARATIONS_ONLY,
    GUARD_EXIT,
    CONSTANT_BRANCH_NOOP
}

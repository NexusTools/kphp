package com.nexustools.kphp.gradle

/**
 * Packaging strategy selected by [KphpNativeSharedLibraryCatalog] per Kotlin compilation target.
 */
enum class KphpPackagingMode {
    DESKTOP_SPLIT_SHARED_LIBS,
    JVM_SINGLE_JAR,
    SINGLE_PORTABLE_PACKAGE
}

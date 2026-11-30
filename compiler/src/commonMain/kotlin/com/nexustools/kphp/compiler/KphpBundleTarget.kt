package com.nexustools.kphp.compiler

/**
 * Target artifact kind emitted by [KphpCompiler.emitBundle].
 */
enum class KphpBundleTarget {
    JAR,
    NATIVE_EXECUTABLE,
    KOTLIN_WRAPPERS,
    JAVA_WRAPPERS
}

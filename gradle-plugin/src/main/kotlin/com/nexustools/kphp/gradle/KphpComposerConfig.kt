package com.nexustools.kphp.gradle

/**
 * Gradle DSL configuration block (`kphp { composer { ... } }`) declaring a PHP Composer library
 * directory to compile into 1:1 Kotlin/Java packages and optional GenericUI companion bridges.
 */
class KphpComposerConfig {
    var rootDir: String = "."
    var basePackage: String = "com.nexustools.kphp.generated"
    var outputDir: String = "build/generated/kphp-composer"
    var wrapperMode: String = "COMPILED_BACKED"
    var genericUiBridge: Boolean = false
    var optimizationLevel: String = "O3"
    var emitJavaWrappers: Boolean = false
}

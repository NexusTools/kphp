package com.nexustools.kphp.sapi

import com.nexustools.jitdynamo.spi.DynamoExecutionTier

/**
 * Parsed command-line arguments for [KphpCli].
 */
data class KphpCliOptions(
    val runCode: String? = null,
    val filePath: String? = null,
    val lintOnly: Boolean = false,
    val showModules: Boolean = false,
    val showVersion: Boolean = false,
    val showHelp: Boolean = false,
    val builtInServerAddress: String? = null,
    val documentRoot: String? = null,
    val routerScript: String? = null,
    val iniOverrides: LinkedHashMap<String, String> = LinkedHashMap(),
    val extensionPaths: MutableList<String> = mutableListOf(),
    val scriptArgs: MutableList<String> = mutableListOf(),
    val tier: DynamoExecutionTier? = null,
    val allowInterpreterFallback: Boolean = false,
    val readStdinAsScript: Boolean = false
)

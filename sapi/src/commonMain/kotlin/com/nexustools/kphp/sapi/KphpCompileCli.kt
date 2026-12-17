package com.nexustools.kphp.sapi

import com.nexustools.jitdynamo.ir.opt.DynamoOptimizationLevel
import com.nexustools.jitdynamo.spi.DynamoExecutionTier
import com.nexustools.knode.runtime.KNodeProcess
import com.nexustools.kphp.compiler.KphpBundleTarget
import com.nexustools.kphp.compiler.KphpCompiler
import com.nexustools.kphp.compiler.KphpCompilerOptions
import com.nexustools.kphp.optimizer.PhpFileLoader
import com.nexustools.kphp.optimizer.StaticImportPolicy
import com.nexustools.kphp.runtime.PhpEngine
import com.nexustools.kphp.runtime.PhpExitSignal
import kotlin.coroutines.cancellation.CancellationException

/**
 * `kphp-compile` CLI driver supporting Stage 1/Stage 2 ahead-of-time compilation,
 * runnable JAR / native binary bundle emission, and 1:1 Kotlin/Java wrapper generation.
 */
class KphpCompileCli(
    private val engineFactory: () -> PhpEngine = { PhpEngine() }
) {
    fun run(
        args: List<String>,
        fileLoader: PhpFileLoader? = null
    ): KphpCliResult {
        val out = StringBuilder()
        val err = StringBuilder()
        if (args.isEmpty() || "--help" in args || "-h" in args) {
            out.appendLine("Usage: kphp-compile [options] <entrypoint.php>")
            out.appendLine("  -o <path>                   Output file or directory")
            out.appendLine("  --target <jar|native|kotlin|java>")
            out.appendLine("  --tier <interpreter|jvm|native>")
            out.appendLine("  --package <name>            Generated package name")
            out.appendLine("  --module <name>             Generated module name")
            out.appendLine("  --stage1                    Compile single file only (disable Stage 2 linker)")
            out.appendLine("  --stage2                    Enable Stage 2 whole-program static-import linking (default)")
            out.appendLine("  --no-noop-bypass            Compile standalone no-op entrypoints instead of dismissing")
            out.appendLine("  --no-tree-shake             Disable Stage 2 dead-symbol shaking")
            return KphpCliResult(0, out.toString(), err.toString())
        }

        var outputPath = ""
        var bundleTarget = KphpBundleTarget.JAR
        var explicitTier: DynamoExecutionTier? = null
        var optLevel: DynamoOptimizationLevel = DynamoOptimizationLevel.O3
        var packageName = "com.nexustools.kphp.generated"
        var moduleName = "PhpScript"
        var stage2 = true
        var enableNoopBypass = true
        var treeShake = true
        var entryFile: String? = null
        val extensionPaths = mutableListOf<String>()

        var i = 0
        while (i < args.size) {
            val arg = args[i]
            when {
                arg == "-o" || arg == "--output" -> {
                    outputPath = args.getOrNull(++i) ?: return KphpCliResult(1, "", "Missing value for $arg\n")
                }
                arg.startsWith("--target=") -> bundleTarget = parseTarget(arg.substringAfter('='))
                arg == "--target" -> {
                    bundleTarget = parseTarget(args.getOrNull(++i) ?: return KphpCliResult(1, "", "Missing value for --target\n"))
                }
                arg.startsWith("--tier=") -> explicitTier = parseTier(arg.substringAfter('='))
                arg == "--tier" -> {
                    explicitTier = parseTier(args.getOrNull(++i) ?: return KphpCliResult(1, "", "Missing value for --tier\n"))
                }
                arg == "-O0" || arg == "--opt=O0" || arg == "--opt=0" -> optLevel = DynamoOptimizationLevel.O0
                arg == "-O1" || arg == "--opt=O1" || arg == "--opt=1" -> optLevel = DynamoOptimizationLevel.O1
                arg == "-O2" || arg == "--opt=O2" || arg == "--opt=2" -> optLevel = DynamoOptimizationLevel.O2
                arg == "-O3" || arg == "--opt=O3" || arg == "--opt=3" -> optLevel = DynamoOptimizationLevel.O3
                arg.startsWith("--package=") -> packageName = arg.substringAfter('=')
                arg == "--package" -> packageName = args.getOrNull(++i) ?: packageName
                arg.startsWith("--module=") -> moduleName = arg.substringAfter('=')
                arg == "--module" -> moduleName = args.getOrNull(++i) ?: moduleName
                arg == "--stage1" -> stage2 = false
                arg == "--stage2" -> stage2 = true
                arg == "--no-noop-bypass" -> enableNoopBypass = false
                arg == "--no-tree-shake" -> treeShake = false
                arg == "--extension" -> {
                    args.getOrNull(++i)?.let { extensionPaths.add(it) }
                }
                arg.startsWith("--extension=") -> extensionPaths.add(arg.substringAfter('='))
                arg.startsWith("-") -> return KphpCliResult(1, "", "Unknown kphp-compile option: $arg\n")
                else -> entryFile = arg
            }
            i++
        }

        val entry = entryFile
            ?: return KphpCliResult(1, "", "No PHP entrypoint specified.\n")

        val options = KphpCompilerOptions(
            tier = explicitTier,
            allowInterpreterFallback = false,
            importPolicy = StaticImportPolicy.HYBRID_BOUNDARY,
            optimizeStage1 = true,
            optimizeStage2 = stage2,
            enableNoopBypass = enableNoopBypass,
            isStandaloneEntrypoint = true,
            treeShakeDeadSymbols = treeShake,
            packageName = packageName,
            moduleName = moduleName,
            fileLoader = fileLoader,
            bundleTarget = bundleTarget,
            optimizationLevel = optLevel
        )

        return engineFactory().use { engine ->
            try {
                val compiler = KphpCompiler(engine = engine, options = options)
                compiler.loadBundledExtensions()
                for (extSpec in extensionPaths) {
                    KphpCli.loadExtensionSpec(compiler, extSpec)
                }

                val compiled = compiler.compileFile(entryFilePath = entry, fileLoader = fileLoader)
                try {
                    val bundle = compiler.emitModuleBundle(compiled, outputPath, options)
                    out.appendLine("Compiled $entry")
                    out.appendLine("  target=${bundle.target} tier=${compiled.tier} opt=${optLevel.name} noop=${compiled.isNoop}")
                    out.appendLine("  binaries=${bundle.binaryEntries.size} sources=${bundle.textSources.size}")
                    if (outputPath.isNotBlank()) {
                        out.appendLine("  output=$outputPath")
                    }
                    KphpCliResult(
                        exitCode = 0,
                        stdout = out.toString(),
                        stderr = err.toString(),
                        isNoop = compiled.isNoop
                    )
                } finally {
                    compiled.close()
                }
            } catch (t: Throwable) {
                if (t is CancellationException || t is Error || t is PhpExitSignal) throw t
                err.appendLine("Compilation error: ${t.message ?: t::class.simpleName}")
                KphpCliResult(1, out.toString(), err.toString())
            }
        }
    }

    private fun parseTarget(raw: String): KphpBundleTarget = when (raw.lowercase()) {
        "jar", "jvm-jar" -> KphpBundleTarget.JAR
        "native", "native-exe", "executable" -> KphpBundleTarget.NATIVE_EXECUTABLE
        "kotlin", "kt", "kotlin-wrappers" -> KphpBundleTarget.KOTLIN_WRAPPERS
        "java", "java-wrappers" -> KphpBundleTarget.JAVA_WRAPPERS
        else -> throw IllegalArgumentException("Unsupported bundle target: $raw")
    }

    private fun parseTier(raw: String): DynamoExecutionTier = when (raw.lowercase()) {
        "interpreter", "interp" -> DynamoExecutionTier.INTERPRETER
        "jvm", "bytecode", "jvm-bytecode" -> DynamoExecutionTier.JVM_BYTECODE
        "native", "jit", "native-jit" -> DynamoExecutionTier.NATIVE_JIT
        else -> throw IllegalArgumentException("Unsupported execution tier: $raw")
    }

    companion object {
        fun mainArgs(): Int {
            val res = KphpCompileCli().run(KNodeProcess.argv.drop(1))
            if (res.stdout.isNotEmpty()) print(res.stdout)
            if (res.stderr.isNotEmpty()) println(res.stderr)
            return res.exitCode
        }
    }
}

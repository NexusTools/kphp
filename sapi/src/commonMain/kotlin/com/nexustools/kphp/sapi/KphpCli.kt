package com.nexustools.kphp.sapi

import com.nexustools.jitdynamo.spi.DynamoExecutionTier
import com.nexustools.knode.loop.KNodeEventLoop
import com.nexustools.knode.modules.path.KNodePath
import com.nexustools.knode.runtime.KNodeProcess
import com.nexustools.kphp.compiler.KphpCompiler
import com.nexustools.kphp.compiler.KphpCompilerOptions
import com.nexustools.kphp.optimizer.PhpFileLoader
import com.nexustools.kphp.parser.PhpParseException
import com.nexustools.kphp.parser.PhpParser
import com.nexustools.kphp.runtime.PhpContext
import com.nexustools.kphp.runtime.PhpEngine
import com.nexustools.kphp.runtime.PhpExitSignal
import com.nexustools.kphp.runtime.PhpThrowable
import com.nexustools.kphp.runtime.PhpValue
import com.nexustools.kphp.runtime.Superglobals
import kotlin.coroutines.cancellation.CancellationException

/**
 * Full PHP 8.5 CLI SAPI (`-r`, `-f`, `-l` lint, `-d key=val`, `-m`, `-v`/`--version`,
 * `-S host:port`, `-t docroot`, `--extension <path>`, stdin, `$argv`/`$argc`).
 */
class KphpCli(
    private val engineFactory: () -> PhpEngine = { PhpEngine() }
) {
    fun parseArgs(args: List<String>): KphpCliOptions {
        var runCode: String? = null
        var filePath: String? = null
        var lintOnly = false
        var showModules = false
        var showVersion = false
        var showHelp = false
        var serverAddr: String? = null
        var docRoot: String? = null
        var routerScript: String? = null
        val ini = LinkedHashMap<String, String>()
        val extensions = mutableListOf<String>()
        val scriptArgs = mutableListOf<String>()
        var tier: DynamoExecutionTier? = null
        var allowFallback = false

        var i = 0
        var stopOptionParsing = false
        while (i < args.size) {
            val arg = args[i]
            if (stopOptionParsing) {
                if (filePath == null && runCode == null) {
                    filePath = arg
                } else {
                    scriptArgs.add(arg)
                }
                i++
                continue
            }

            when {
                arg == "--" -> {
                    stopOptionParsing = true
                }
                arg == "-r" -> {
                    runCode = args.getOrNull(++i) ?: throw IllegalArgumentException("Option -r requires PHP code")
                }
                arg == "-f" -> {
                    filePath = args.getOrNull(++i) ?: throw IllegalArgumentException("Option -f requires a filename")
                }
                arg == "-l" || arg == "--syntax-check" -> lintOnly = true
                arg == "-m" || arg == "--modules" -> showModules = true
                arg == "-v" || arg == "--version" -> showVersion = true
                arg == "-h" || arg == "--help" -> showHelp = true
                arg == "-S" -> {
                    serverAddr = args.getOrNull(++i) ?: throw IllegalArgumentException("Option -S requires <addr>:<port>")
                }
                arg == "-t" -> {
                    docRoot = args.getOrNull(++i) ?: throw IllegalArgumentException("Option -t requires <docroot>")
                }
                arg == "-d" -> {
                    val entry = args.getOrNull(++i) ?: throw IllegalArgumentException("Option -d requires key[=val]")
                    parseIniAssignment(entry, ini, extensions)
                }
                arg.startsWith("-d") && arg.length > 2 -> {
                    parseIniAssignment(arg.substring(2), ini, extensions)
                }
                arg == "--extension" -> {
                    val ext = args.getOrNull(++i) ?: throw IllegalArgumentException("Option --extension requires <path>")
                    extensions.add(ext)
                }
                arg.startsWith("--extension=") -> extensions.add(arg.substringAfter('='))
                arg.startsWith("--tier=") -> tier = parseTier(arg.substringAfter('='))
                arg == "--tier" -> tier = parseTier(args.getOrNull(++i) ?: throw IllegalArgumentException("Option --tier requires a tier"))
                arg == "--allow-fallback" -> allowFallback = true
                arg.startsWith("-") && filePath == null && runCode == null -> {
                    throw IllegalArgumentException("Unknown CLI option: $arg")
                }
                else -> {
                    if (filePath == null && runCode == null) {
                        filePath = arg
                        stopOptionParsing = true
                    } else {
                        scriptArgs.add(arg)
                    }
                }
            }
            i++
        }

        if (serverAddr != null && filePath != null && routerScript == null) {
            routerScript = filePath
            filePath = null
        }

        val readStdin = runCode == null &&
            filePath == null &&
            !lintOnly &&
            !showModules &&
            !showVersion &&
            !showHelp &&
            serverAddr == null

        return KphpCliOptions(
            runCode = runCode,
            filePath = filePath,
            lintOnly = lintOnly,
            showModules = showModules,
            showVersion = showVersion,
            showHelp = showHelp,
            builtInServerAddress = serverAddr,
            documentRoot = docRoot,
            routerScript = routerScript,
            iniOverrides = ini,
            extensionPaths = extensions,
            scriptArgs = scriptArgs,
            tier = tier,
            allowInterpreterFallback = allowFallback,
            readStdinAsScript = readStdin
        )
    }

    fun execute(
        args: List<String>,
        stdinContent: String? = null,
        stdoutSink: ((String) -> Unit)? = null,
        stderrSink: ((String) -> Unit)? = null,
        env: Map<String, String> = KNodeProcess.env,
        fileLoader: PhpFileLoader? = null
    ): KphpCliResult {
        val opts = try {
            parseArgs(args)
        } catch (e: IllegalArgumentException) {
            val msg = "Error: ${e.message}\n"
            stderrSink?.invoke(msg)
            return KphpCliResult(exitCode = 1, stdout = "", stderr = msg)
        }

        val out = StringBuilder()
        val err = StringBuilder()
        fun writeOut(s: String) {
            out.append(s)
            stdoutSink?.invoke(s)
        }
        fun writeErr(s: String) {
            err.append(s)
            stderrSink?.invoke(s)
        }

        if (opts.showHelp) {
            writeOut(helpText())
            return KphpCliResult(0, out.toString(), err.toString())
        }

        return engineFactory().use { engine ->
            val compilerOpts = KphpCompilerOptions(
                tier = opts.tier,
                allowInterpreterFallback = opts.allowInterpreterFallback,
                fileLoader = fileLoader
            )
            val compiler = KphpCompiler(engine = engine, options = compilerOpts)
            compiler.loadBundledExtensions()
            for (extSpec in opts.extensionPaths) {
                try {
                    loadExtensionSpec(compiler, extSpec)
                } catch (t: Throwable) {
                    if (t is CancellationException || t is Error || t is PhpExitSignal) throw t
                    writeErr("Warning: Failed to load extension '$extSpec': ${t.message}\n")
                }
            }

            if (opts.showVersion) {
                writeOut("PHP ${PhpEngine.VERSION}-kphp (cli) (JitDynamo tier=${KphpCompiler.defaultTier()})\n")
                return@use KphpCliResult(0, out.toString(), err.toString())
            }

            if (opts.showModules) {
                val names = LinkedHashSet<String>()
                names.add("Core")
                names.add("standard")
                names.add("SPL")
                names.add("Reflection")
                names.add("date")
                for (ext in engine.extensions.values) {
                    names.add(ext.name)
                }
                for (desc in compiler.registrar.registeredDescriptors.values) {
                    names.add(desc.name)
                }
                writeOut("[PHP Modules]\n")
                for (n in names.sortedBy { it.lowercase() }) {
                    writeOut("$n\n")
                }
                return@use KphpCliResult(0, out.toString(), err.toString())
            }

            if (opts.lintOnly) {
                val targetPath = opts.filePath ?: "Standard input code"
                val src = if (opts.filePath != null) {
                    KphpSapiRequestSupport.loadFileText(opts.filePath, fileLoader)
                        ?: run {
                            val msg = "Could not open input file: ${opts.filePath}\n"
                            writeErr(msg)
                            return@use KphpCliResult(1, out.toString(), err.toString(), lintValid = false)
                        }
                } else {
                    stdinContent ?: ""
                }
                return@use try {
                    PhpParser(src, targetPath).parse()
                    writeOut("No syntax errors detected in $targetPath\n")
                    KphpCliResult(0, out.toString(), err.toString(), lintValid = true)
                } catch (e: PhpParseException) {
                    val msg = "Parse error: ${e.message} in $targetPath on line ${e.span.startLine}\n"
                    writeOut(msg)
                    KphpCliResult(255, out.toString(), err.toString(), lintValid = false)
                }
            }

            if (opts.builtInServerAddress != null) {
                val addrParts = opts.builtInServerAddress.split(':')
                val host = addrParts[0].ifEmpty { "127.0.0.1" }
                val port = addrParts.getOrNull(1)?.toIntOrNull() ?: 8000
                val docRoot = opts.documentRoot ?: KNodeProcess.cwd()
                val server = KphpHttpServer(
                    documentRoot = docRoot,
                    compiler = compiler,
                    routerScript = opts.routerScript,
                    iniOverrides = opts.iniOverrides,
                    fileLoader = fileLoader
                )
                val loop = KNodeEventLoop.current()
                loop.withCurrent {
                    server.listen(port = port, host = host) { boundPort ->
                        writeOut("KPHP ${PhpEngine.VERSION} Development Server (http://$host:$boundPort) started\n")
                    }
                }
                loop.run()
                return@use KphpCliResult(0, out.toString(), err.toString())
            }

            val (sourceCode, scriptFile, effectiveArgv) = when {
                opts.runCode != null -> {
                    val raw = opts.runCode
                    val wrapped = if (raw.contains("<?php") || raw.contains("<?=")) raw else "<?php\n$raw"
                    Triple(wrapped, "Command line code", listOf("Standard input code") + opts.scriptArgs)
                }
                opts.filePath != null -> {
                    val loaded = KphpSapiRequestSupport.loadFileText(opts.filePath, fileLoader)
                        ?: run {
                            val msg = "Could not open input file: ${opts.filePath}\n"
                            writeErr(msg)
                            return@use KphpCliResult(1, out.toString(), err.toString())
                        }
                    val argvList = listOf(opts.filePath) + opts.scriptArgs
                    Triple(loaded, opts.filePath, argvList)
                }
                else -> {
                    Triple(stdinContent ?: "<?php\n", "Standard input code", listOf("-"))
                }
            }

            val argvArray = PhpValue.PhpArray()
            for (a in effectiveArgv) argvArray.append(PhpValue.PhpString.fromString(a))
            val serverMap = linkedMapOf<String, PhpValue>(
                "argv" to argvArray,
                "argc" to PhpValue.PhpInt(effectiveArgv.size.toLong()),
                "PHP_SELF" to PhpValue.PhpString.fromString(scriptFile),
                "SCRIPT_NAME" to PhpValue.PhpString.fromString(scriptFile),
                "SCRIPT_FILENAME" to PhpValue.PhpString.fromString(scriptFile)
            )
            val superglobals = Superglobals(env = env, server = serverMap)
            val cwd = if (opts.filePath != null) KNodePath.dirname(opts.filePath).ifEmpty { KNodeProcess.cwd() } else KNodeProcess.cwd()
            val ctx = PhpContext(
                engine = engine,
                cwd = cwd,
                root = cwd,
                env = env,
                superglobals = superglobals,
                iniOverrides = opts.iniOverrides,
                stdoutSink = { chunk -> writeOut(chunk) },
                stderrSink = { chunk -> writeErr(chunk) }
            )

            var exitCode = 0
            var isNoop = false
            try {
                val result = compiler.compileSource(
                    source = sourceCode,
                    filePath = scriptFile,
                    contextTemplate = ctx,
                    overrideOptions = compilerOpts.copy(
                        optimizeStage2 = opts.filePath != null && compilerOpts.optimizeStage2
                    )
                )
                isNoop = result.isNoop
                try {
                    result.execute(ctx)
                } finally {
                    result.close()
                }
                if (ctx.hasExited) {
                    exitCode = ctx.exitCode
                }
            } catch (exit: PhpExitSignal) {
                exitCode = exit.exitCode
            } catch (e: PhpParseException) {
                writeErr("Parse error: ${e.message} in $scriptFile on line ${e.span.startLine}\n")
                exitCode = 255
            } catch (t: PhpThrowable) {
                writeErr("Fatal error: Uncaught ${t.phpClassName}: ${t.getPhpMessage()} in ${t.phpFile}:${t.phpLine}\n")
                exitCode = 255
            } catch (t: Throwable) {
                if (t is CancellationException || t is Error) throw t
                writeErr("Error: ${t.message ?: t::class.simpleName}\n")
                exitCode = 255
            } finally {
                ctx.close()
            }

            if (out.isEmpty() && ctx.outputText.isNotEmpty()) {
                writeOut(ctx.outputText)
            }
            KphpCliResult(
                exitCode = exitCode,
                stdout = out.toString(),
                stderr = err.toString(),
                isNoop = isNoop
            )
        }
    }

    private fun parseIniAssignment(
        raw: String,
        ini: MutableMap<String, String>,
        extensions: MutableList<String>
    ) {
        val eq = raw.indexOf('=')
        val key = (if (eq >= 0) raw.substring(0, eq) else raw).trim()
        val value = (if (eq >= 0) raw.substring(eq + 1) else "1").trim()
        if (key.equals("extension", ignoreCase = true) || key.equals("zend_extension", ignoreCase = true)) {
            extensions.add(value)
        } else {
            ini[key] = value
        }
    }

    private fun parseTier(raw: String): DynamoExecutionTier = when (raw.lowercase()) {
        "interpreter", "interp" -> DynamoExecutionTier.INTERPRETER
        "jvm", "bytecode", "jvm-bytecode" -> DynamoExecutionTier.JVM_BYTECODE
        "native", "jit", "native-jit" -> DynamoExecutionTier.NATIVE_JIT
        else -> throw IllegalArgumentException("Unsupported tier: $raw")
    }

    private fun helpText(): String = buildString {
        appendLine("Usage: kphp [options] [-f] <file> [--] [args...]")
        appendLine("       kphp [options] -r <code> [--] [args...]")
        appendLine("       kphp [options] -S <addr>:<port> [-t docroot] [router]")
        appendLine("  -r <code>        Run PHP <code> without using script tags <?..?>")
        appendLine("  -f <file>        Parse and execute <file>")
        appendLine("  -l               Syntax check only (lint)")
        appendLine("  -d foo[=bar]     Define INI entry foo with value 'bar'")
        appendLine("  -m               Show compiled in modules")
        appendLine("  -v, --version    Version number")
        appendLine("  -S <addr>:<port> Run with built-in web server")
        appendLine("  -t <docroot>     Specify document root for built-in web server")
        appendLine("  --extension <p>  Load shared extension (.dll/.so/.dylib/.jar)")
        appendLine("  --tier <tier>    Select execution tier (interpreter|jvm|native)")
    }

    companion object {
        fun loadExtensionSpec(compiler: KphpCompiler, spec: String) {
            val eqIdx = spec.indexOf('=')
            val (name, path) = if (eqIdx > 0 && !spec.substring(0, eqIdx).contains('/') && !spec.substring(0, eqIdx).contains('\\')) {
                spec.substring(0, eqIdx).trim() to spec.substring(eqIdx + 1).trim()
            } else {
                deriveExtensionName(spec) to spec
            }
            compiler.loadDynamicExtension(path = path, extensionName = name)
        }

        fun deriveExtensionName(path: String): String {
            var base = path.replace('\\', '/').substringAfterLast('/')
            for (ext in listOf(".dll", ".so", ".dylib", ".jar")) {
                if (base.endsWith(ext, ignoreCase = true)) {
                    base = base.dropLast(ext.length)
                    break
                }
            }
            if (base.startsWith("lib", ignoreCase = true)) base = base.drop(3)
            if (base.startsWith("kphp-ext-", ignoreCase = true)) base = base.drop("kphp-ext-".length)
            return base.ifBlank { "extension" }
        }

        fun mainArgs(): Int {
            val res = KphpCli().execute(KNodeProcess.argv.drop(1))
            if (res.stdout.isNotEmpty()) print(res.stdout)
            if (res.stderr.isNotEmpty()) println(res.stderr)
            return res.exitCode
        }
    }
}

package com.nexustools.kphp.runtime.stdlib

import com.nexustools.knode.model.KNodeSpawnOptions
import com.nexustools.knode.modules.childprocess.KNodeChildProcessModuleImpl
import com.nexustools.knode.modules.os.KNodeOs
import com.nexustools.kphp.runtime.PhpEngine
import com.nexustools.kphp.runtime.PhpFunction
import com.nexustools.kphp.runtime.PhpParameterMeta
import com.nexustools.kphp.runtime.PhpValue

/**
 * PHP 8.5 process execution stdlib (`exec`, `shell_exec`, `system`, `passthru`,
 * `escapeshellarg`, `escapeshellcmd`) backed by `KNodeChildProcessModuleImpl`.
 */
object ExecStdlib {
    val functions: List<PhpFunction> = listOf(
        PhpFunction("exec", parameters = listOf(
            PhpParameterMeta("command", 0),
            PhpParameterMeta("output", 1, isOptional = true, hasDefault = true, byRef = true),
            PhpParameterMeta("result_code", 2, isOptional = true, hasDefault = true, byRef = true)
        )) { ctx, args ->
            val command = (args.getOrNull(0)?.get() ?: PhpValue.PhpNull).toPhpString(ctx)
            val outputRef = args.getOrNull(1)
            val codeRef = args.getOrNull(2)
            val res = KNodeChildProcessModuleImpl.spawnSync(
                command = command,
                args = emptyList(),
                options = KNodeSpawnOptions(cwd = ctx.cwd, env = ctx.env, shell = true)
            )
            val stdoutStr = res.stdout.toString().trimEnd('\r', '\n')
            val lines = if (stdoutStr.isEmpty()) emptyList() else stdoutStr.split(Regex("\\r?\\n"))
            if (outputRef != null) {
                val existing = (outputRef.get() as? PhpValue.PhpArray)?.copyDetached() ?: PhpValue.PhpArray()
                for (line in lines) existing.append(PhpValue.PhpString.fromString(line))
                outputRef.set(existing)
            }
            codeRef?.set(PhpValue.PhpInt((res.status ?: 1).toLong()))
            PhpValue.PhpString.fromString(lines.lastOrNull() ?: "")
        },
        PhpFunction("shell_exec") { ctx, args ->
            val command = (args.getOrNull(0)?.get() ?: PhpValue.PhpNull).toPhpString(ctx)
            val res = KNodeChildProcessModuleImpl.spawnSync(
                command = command,
                args = emptyList(),
                options = KNodeSpawnOptions(cwd = ctx.cwd, env = ctx.env, shell = true)
            )
            if (res.error != null) {
                PhpValue.PhpNull
            } else {
                PhpValue.PhpString.fromBytes(res.stdout.toByteArray())
            }
        },
        PhpFunction("system", parameters = listOf(
            PhpParameterMeta("command", 0),
            PhpParameterMeta("result_code", 1, isOptional = true, hasDefault = true, byRef = true)
        )) { ctx, args ->
            val command = (args.getOrNull(0)?.get() ?: PhpValue.PhpNull).toPhpString(ctx)
            val codeRef = args.getOrNull(1)
            val res = KNodeChildProcessModuleImpl.spawnSync(
                command = command,
                args = emptyList(),
                options = KNodeSpawnOptions(cwd = ctx.cwd, env = ctx.env, shell = true)
            )
            val stdoutStr = res.stdout.toString()
            ctx.echo(stdoutStr)
            codeRef?.set(PhpValue.PhpInt((res.status ?: 1).toLong()))
            val lastLine = stdoutStr.trimEnd('\r', '\n').split(Regex("\\r?\\n")).lastOrNull() ?: ""
            PhpValue.PhpString.fromString(lastLine)
        },
        PhpFunction("passthru", parameters = listOf(
            PhpParameterMeta("command", 0),
            PhpParameterMeta("result_code", 1, isOptional = true, hasDefault = true, byRef = true)
        )) { ctx, args ->
            val command = (args.getOrNull(0)?.get() ?: PhpValue.PhpNull).toPhpString(ctx)
            val codeRef = args.getOrNull(1)
            val res = KNodeChildProcessModuleImpl.spawnSync(
                command = command,
                args = emptyList(),
                options = KNodeSpawnOptions(cwd = ctx.cwd, env = ctx.env, shell = true)
            )
            ctx.echo(res.stdout.toByteArray().decodeToString())
            codeRef?.set(PhpValue.PhpInt((res.status ?: 1).toLong()))
            PhpValue.PhpNull
        },
        PhpFunction("escapeshellarg") { ctx, args ->
            val arg = (args.getOrNull(0)?.get() ?: PhpValue.PhpNull).toPhpString(ctx)
            val escaped = if (KNodeOs.platform() == "win32") {
                "\"" + arg.replace("\"", "\\\"") + "\""
            } else {
                "'" + arg.replace("'", "'\\''") + "'"
            }
            PhpValue.PhpString.fromString(escaped)
        },
        PhpFunction("escapeshellcmd") { ctx, args ->
            val cmd = (args.getOrNull(0)?.get() ?: PhpValue.PhpNull).toPhpString(ctx)
            val metaChars = setOf('#', '&', ';', '`', '|', '*', '?', '~', '<', '>', '^', '(', ')', '[', ']', '{', '}', '$', '\\', '\n', '\u00FF')
            val sb = StringBuilder(cmd.length)
            for (ch in cmd) {
                if (ch in metaChars) sb.append('\\')
                sb.append(ch)
            }
            PhpValue.PhpString.fromString(sb.toString())
        }
    )

    fun register(engine: PhpEngine) {
        engine.registerFunctions(functions)
    }
}

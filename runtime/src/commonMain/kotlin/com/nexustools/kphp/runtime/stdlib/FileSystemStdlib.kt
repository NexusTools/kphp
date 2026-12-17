package com.nexustools.kphp.runtime.stdlib

import com.nexustools.knode.buffer.KNodeBuffer
import com.nexustools.knode.model.KNodeFsConstants
import com.nexustools.knode.model.KNodeFsMkdirOptions
import com.nexustools.knode.model.KNodeFsStats
import com.nexustools.knode.modules.crypto.KNodeCrypto
import com.nexustools.knode.modules.fs.KNodeFs
import com.nexustools.knode.modules.os.KNodeOs
import com.nexustools.knode.modules.path.KNodePath
import com.nexustools.kphp.runtime.PhpContext
import com.nexustools.kphp.runtime.PhpEngine
import com.nexustools.kphp.runtime.PhpError
import com.nexustools.kphp.runtime.PhpExitSignal
import com.nexustools.kphp.runtime.PhpFunction
import com.nexustools.kphp.runtime.PhpParameterMeta
import com.nexustools.kphp.runtime.PhpValue
import com.nexustools.kphp.runtime.PhpValueError
import kotlin.coroutines.cancellation.CancellationException

/**
 * PHP 8.5 filesystem and path stdlib backed by `KNodeFs`, `KNodePath`, and `KNodeOs`.
 */
object FileSystemStdlib {
    const val GLOB_ERR: Int = 1
    const val GLOB_MARK: Int = 2
    const val GLOB_NOSORT: Int = 4
    const val GLOB_NOCHECK: Int = 16
    const val GLOB_NOESCAPE: Int = 64
    const val GLOB_BRACE: Int = 1024
    const val GLOB_ONLYDIR: Int = 8192

    const val FILE_USE_INCLUDE_PATH: Int = 1
    const val FILE_IGNORE_NEW_LINES: Int = 2
    const val FILE_SKIP_EMPTY_LINES: Int = 4
    const val FILE_APPEND: Int = 8

    const val PATHINFO_ALL: Int = 15
    const val PATHINFO_DIRNAME: Int = 1
    const val PATHINFO_BASENAME: Int = 2
    const val PATHINFO_EXTENSION: Int = 4
    const val PATHINFO_FILENAME: Int = 8

    const val SCANDIR_SORT_ASCENDING: Int = 0
    const val SCANDIR_SORT_DESCENDING: Int = 1
    const val SCANDIR_SORT_NONE: Int = 2

    private class DirHandle(
        val path: String,
        var entries: List<String>,
        var index: Int = 0
    )

    private inline fun <T> fsTry(onFailure: (Throwable) -> T, block: () -> T): T = try {
        block()
    } catch (t: Throwable) {
        if (t is CancellationException || t is Error || t is PhpExitSignal) throw t
        onFailure(t)
    }

    val functions: List<PhpFunction> = listOf(
        PhpFunction("file_get_contents") { ctx, args ->
            val rawPath = (args.getOrNull(0)?.get() ?: PhpValue.PhpNull).toPhpString(ctx)
            if (rawPath == "php://input") {
                return@PhpFunction PhpValue.PhpString.fromBytes(ctx.phpInputBytes)
            }
            val resolved = resolveLocalPathOrNull(ctx, rawPath) ?: return@PhpFunction PhpValue.PhpBool.FALSE
            val offset = args.getOrNull(3)?.get()?.toPhpInt()?.toInt() ?: 0
            val lengthArg = args.getOrNull(4)?.get()
            val maxLen = lengthArg?.takeIf { it !is PhpValue.PhpNull }?.toPhpInt()?.toInt()
            fsTry({
                ctx.triggerError("file_get_contents($rawPath): Failed to open stream: No such file or directory", PhpError.E_WARNING)
                PhpValue.PhpBool.FALSE
            }) {
                var bytes = KNodeFs.readFileSync(resolved).toByteArray()
                if (offset > 0) {
                    bytes = if (offset >= bytes.size) ByteArray(0) else bytes.copyOfRange(offset, bytes.size)
                }
                if (maxLen != null && maxLen >= 0 && maxLen < bytes.size) {
                    bytes = bytes.copyOfRange(0, maxLen)
                }
                PhpValue.PhpString.fromBytes(bytes)
            }
        },
        PhpFunction("file_put_contents") { ctx, args ->
            val rawPath = (args.getOrNull(0)?.get() ?: PhpValue.PhpNull).toPhpString(ctx)
            val dataVal = args.getOrNull(1)?.get() ?: PhpValue.PhpString.EMPTY
            val flags = args.getOrNull(2)?.get()?.toPhpInt()?.toInt() ?: 0
            val resolved = resolveLocalPathOrNull(ctx, rawPath) ?: return@PhpFunction PhpValue.PhpBool.FALSE
            val bytes = when (dataVal) {
                is PhpValue.PhpArray -> dataVal.values().joinToString("") { it.toPhpString(ctx) }.encodeToByteArray()
                is PhpValue.PhpString -> dataVal.asBytes()
                else -> dataVal.toPhpString(ctx).encodeToByteArray()
            }
            fsTry({ t ->
                ctx.triggerError("file_put_contents($rawPath): ${t.message}", PhpError.E_WARNING)
                PhpValue.PhpBool.FALSE
            }) {
                val buf = KNodeBuffer.wrap(bytes)
                if ((flags and FILE_APPEND) != 0) {
                    KNodeFs.appendFileSync(resolved, buf)
                } else {
                    KNodeFs.writeFileSync(resolved, buf, 0b110100100)
                }
                PhpValue.PhpInt(bytes.size.toLong())
            }
        },
        PhpFunction("file") { ctx, args ->
            val rawPath = (args.getOrNull(0)?.get() ?: PhpValue.PhpNull).toPhpString(ctx)
            val flags = args.getOrNull(1)?.get()?.toPhpInt()?.toInt() ?: 0
            val resolved = resolveLocalPathOrNull(ctx, rawPath) ?: return@PhpFunction PhpValue.PhpBool.FALSE
            fsTry({
                ctx.triggerError("file($rawPath): Failed to open stream", PhpError.E_WARNING)
                PhpValue.PhpBool.FALSE
            }) {
                val text = KNodeFs.readFileSync(resolved).toByteArray().decodeToString()
                if (text.isEmpty()) return@fsTry PhpValue.PhpArray()
                val rawLines = text.split('\n')
                val ignoreNewLines = (flags and FILE_IGNORE_NEW_LINES) != 0
                val skipEmpty = (flags and FILE_SKIP_EMPTY_LINES) != 0
                val result = PhpValue.PhpArray()
                for (idx in rawLines.indices) {
                    val isLast = idx == rawLines.lastIndex
                    if (isLast && rawLines[idx].isEmpty()) continue
                    val line = if (!isLast && !ignoreNewLines) "${rawLines[idx]}\n" else rawLines[idx].trimEnd('\r').let {
                        if (!isLast && !ignoreNewLines) "$it\n" else if (ignoreNewLines) rawLines[idx].trimEnd('\r') else rawLines[idx]
                    }
                    if (skipEmpty && line.trim().isEmpty()) continue
                    result.append(PhpValue.PhpString.fromString(line))
                }
                result
            }
        },
        PhpFunction("file_exists") { ctx, args ->
            val rawPath = (args.getOrNull(0)?.get() ?: PhpValue.PhpNull).toPhpString(ctx)
            val resolved = resolveLocalPathOrNull(ctx, rawPath) ?: return@PhpFunction PhpValue.PhpBool.FALSE
            PhpValue.PhpBool.of(resolved.isNotEmpty() && KNodeFs.existsSync(resolved))
        },
        PhpFunction("is_file") { ctx, args ->
            val resolved = resolveLocalPathOrNull(ctx, (args.getOrNull(0)?.get() ?: PhpValue.PhpNull).toPhpString(ctx))
                ?: return@PhpFunction PhpValue.PhpBool.FALSE
            PhpValue.PhpBool.of(fsTry({ false }) { resolved.isNotEmpty() && KNodeFs.statSync(resolved).isFile })
        },
        PhpFunction("is_dir") { ctx, args ->
            val resolved = resolveLocalPathOrNull(ctx, (args.getOrNull(0)?.get() ?: PhpValue.PhpNull).toPhpString(ctx))
                ?: return@PhpFunction PhpValue.PhpBool.FALSE
            PhpValue.PhpBool.of(fsTry({ false }) { resolved.isNotEmpty() && KNodeFs.statSync(resolved).isDirectory })
        },
        PhpFunction("is_link") { ctx, args ->
            val resolved = resolveLocalPathOrNull(ctx, (args.getOrNull(0)?.get() ?: PhpValue.PhpNull).toPhpString(ctx))
                ?: return@PhpFunction PhpValue.PhpBool.FALSE
            PhpValue.PhpBool.of(fsTry({ false }) { resolved.isNotEmpty() && KNodeFs.lstatSync(resolved).isSymbolicLink })
        },
        PhpFunction("is_readable") { ctx, args ->
            val resolved = resolveLocalPathOrNull(ctx, (args.getOrNull(0)?.get() ?: PhpValue.PhpNull).toPhpString(ctx))
                ?: return@PhpFunction PhpValue.PhpBool.FALSE
            val ok = fsTry({ false }) {
                KNodeFs.accessSync(resolved, KNodeFsConstants.R_OK)
                true
            }
            PhpValue.PhpBool.of(ok)
        },
        PhpFunction("is_writable") { ctx, args ->
            isWritableImpl(ctx, args.getOrNull(0)?.get()?.toPhpString(ctx) ?: "")
        },
        PhpFunction("is_writeable") { ctx, args ->
            isWritableImpl(ctx, args.getOrNull(0)?.get()?.toPhpString(ctx) ?: "")
        },
        PhpFunction("filesize") { ctx, args ->
            val resolved = resolveLocalPathOrNull(ctx, (args.getOrNull(0)?.get() ?: PhpValue.PhpNull).toPhpString(ctx))
                ?: return@PhpFunction PhpValue.PhpBool.FALSE
            fsTry({ PhpValue.PhpBool.FALSE }) { PhpValue.PhpInt(KNodeFs.statSync(resolved).size) }
        },
        PhpFunction("filemtime") { ctx, args ->
            val resolved = resolveLocalPathOrNull(ctx, (args.getOrNull(0)?.get() ?: PhpValue.PhpNull).toPhpString(ctx))
                ?: return@PhpFunction PhpValue.PhpBool.FALSE
            fsTry({ PhpValue.PhpBool.FALSE }) { PhpValue.PhpInt((KNodeFs.statSync(resolved).mtimeMs / 1000.0).toLong()) }
        },
        PhpFunction("fileatime") { ctx, args ->
            val resolved = resolveLocalPathOrNull(ctx, (args.getOrNull(0)?.get() ?: PhpValue.PhpNull).toPhpString(ctx))
                ?: return@PhpFunction PhpValue.PhpBool.FALSE
            fsTry({ PhpValue.PhpBool.FALSE }) { PhpValue.PhpInt((KNodeFs.statSync(resolved).atimeMs / 1000.0).toLong()) }
        },
        PhpFunction("filectime") { ctx, args ->
            val resolved = resolveLocalPathOrNull(ctx, (args.getOrNull(0)?.get() ?: PhpValue.PhpNull).toPhpString(ctx))
                ?: return@PhpFunction PhpValue.PhpBool.FALSE
            fsTry({ PhpValue.PhpBool.FALSE }) { PhpValue.PhpInt((KNodeFs.statSync(resolved).ctimeMs / 1000.0).toLong()) }
        },
        PhpFunction("fileperms") { ctx, args ->
            val resolved = resolveLocalPathOrNull(ctx, (args.getOrNull(0)?.get() ?: PhpValue.PhpNull).toPhpString(ctx))
                ?: return@PhpFunction PhpValue.PhpBool.FALSE
            fsTry({ PhpValue.PhpBool.FALSE }) { PhpValue.PhpInt(KNodeFs.statSync(resolved).mode.toLong()) }
        },
        PhpFunction("fileowner") { ctx, args ->
            val resolved = resolveLocalPathOrNull(ctx, (args.getOrNull(0)?.get() ?: PhpValue.PhpNull).toPhpString(ctx))
                ?: return@PhpFunction PhpValue.PhpBool.FALSE
            fsTry({ PhpValue.PhpBool.FALSE }) { PhpValue.PhpInt(KNodeFs.statSync(resolved).uid.toLong()) }
        },
        PhpFunction("filegroup") { ctx, args ->
            val resolved = resolveLocalPathOrNull(ctx, (args.getOrNull(0)?.get() ?: PhpValue.PhpNull).toPhpString(ctx))
                ?: return@PhpFunction PhpValue.PhpBool.FALSE
            fsTry({ PhpValue.PhpBool.FALSE }) { PhpValue.PhpInt(KNodeFs.statSync(resolved).gid.toLong()) }
        },
        PhpFunction("filetype") { ctx, args ->
            val resolved = resolveLocalPathOrNull(ctx, (args.getOrNull(0)?.get() ?: PhpValue.PhpNull).toPhpString(ctx))
                ?: return@PhpFunction PhpValue.PhpBool.FALSE
            fsTry({ PhpValue.PhpBool.FALSE }) {
                val st = KNodeFs.lstatSync(resolved)
                val t = when {
                    st.isSymbolicLink -> "link"
                    st.isDirectory -> "dir"
                    st.isFile -> "file"
                    st.isFifo -> "fifo"
                    st.isCharacterDevice -> "char"
                    st.isBlockDevice -> "block"
                    st.isSocket -> "socket"
                    else -> "unknown"
                }
                PhpValue.PhpString.fromString(t)
            }
        },
        PhpFunction("stat") { ctx, args ->
            val resolved = resolveLocalPathOrNull(ctx, (args.getOrNull(0)?.get() ?: PhpValue.PhpNull).toPhpString(ctx))
                ?: return@PhpFunction PhpValue.PhpBool.FALSE
            fsTry({ PhpValue.PhpBool.FALSE }) { statsToPhpArray(KNodeFs.statSync(resolved)) }
        },
        PhpFunction("lstat") { ctx, args ->
            val resolved = resolveLocalPathOrNull(ctx, (args.getOrNull(0)?.get() ?: PhpValue.PhpNull).toPhpString(ctx))
                ?: return@PhpFunction PhpValue.PhpBool.FALSE
            fsTry({ PhpValue.PhpBool.FALSE }) { statsToPhpArray(KNodeFs.lstatSync(resolved)) }
        },
        PhpFunction("realpath") { ctx, args ->
            val resolved = resolveLocalPathOrNull(ctx, (args.getOrNull(0)?.get() ?: PhpValue.PhpNull).toPhpString(ctx))
                ?: return@PhpFunction PhpValue.PhpBool.FALSE
            fsTry({ PhpValue.PhpBool.FALSE }) {
                val real = KNodeFs.realpathSync(resolved)
                if (!checkOpenBasedir(ctx, real, real)) return@fsTry PhpValue.PhpBool.FALSE
                PhpValue.PhpString.fromString(real)
            }
        },
        PhpFunction("basename") { ctx, args ->
            val raw = (args.getOrNull(0)?.get() ?: PhpValue.PhpNull).toPhpString(ctx).replace('\\', '/')
            val suffix = args.getOrNull(1)?.get()?.takeIf { it !is PhpValue.PhpNull }?.toPhpString(ctx)
            val base = KNodePath.posix.basename(raw, suffix)
            PhpValue.PhpString.fromString(base)
        },
        PhpFunction("dirname") { ctx, args ->
            var current = (args.getOrNull(0)?.get() ?: PhpValue.PhpNull).toPhpString(ctx)
            val levels = args.getOrNull(1)?.get()?.toPhpInt()?.toInt() ?: 1
            if (levels < 1) throw com.nexustools.kphp.runtime.PhpValueError("dirname(): Argument #2 (\$levels) must be greater than or equal to 1")
            repeat(levels) {
                current = pathDirname(current)
            }
            PhpValue.PhpString.fromString(current)
        },
        PhpFunction("pathinfo") { ctx, args ->
            val raw = (args.getOrNull(0)?.get() ?: PhpValue.PhpNull).toPhpString(ctx)
            val flags = args.getOrNull(1)?.get()?.toPhpInt()?.toInt() ?: PATHINFO_ALL
            val parsed = if (isWindowsStylePath(raw)) KNodePath.win32.parse(raw) else KNodePath.posix.parse(raw)
            val ext = if (parsed.ext.startsWith('.')) parsed.ext.substring(1) else parsed.ext
            when (flags) {
                PATHINFO_DIRNAME -> PhpValue.PhpString.fromString(parsed.dir)
                PATHINFO_BASENAME -> PhpValue.PhpString.fromString(parsed.base)
                PATHINFO_EXTENSION -> PhpValue.PhpString.fromString(ext)
                PATHINFO_FILENAME -> PhpValue.PhpString.fromString(parsed.name)
                else -> PhpValue.PhpArray().apply {
                    if (parsed.dir.isNotEmpty()) set("dirname", PhpValue.PhpString.fromString(parsed.dir))
                    set("basename", PhpValue.PhpString.fromString(parsed.base))
                    if (ext.isNotEmpty()) set("extension", PhpValue.PhpString.fromString(ext))
                    set("filename", PhpValue.PhpString.fromString(parsed.name))
                }
            }
        },
        PhpFunction("mkdir") { ctx, args ->
            val resolved = resolveLocalPathOrNull(ctx, (args.getOrNull(0)?.get() ?: PhpValue.PhpNull).toPhpString(ctx))
                ?: return@PhpFunction PhpValue.PhpBool.FALSE
            val mode = args.getOrNull(1)?.get()?.toPhpInt()?.toInt() ?: 0b111111111
            val recursive = args.getOrNull(2)?.get()?.isTruthy() == true
            fsTry({ PhpValue.PhpBool.FALSE }) {
                KNodeFs.mkdirSync(resolved, KNodeFsMkdirOptions(recursive = recursive, mode = mode))
                PhpValue.PhpBool.TRUE
            }
        },
        PhpFunction("rmdir") { ctx, args ->
            val resolved = resolveLocalPathOrNull(ctx, (args.getOrNull(0)?.get() ?: PhpValue.PhpNull).toPhpString(ctx))
                ?: return@PhpFunction PhpValue.PhpBool.FALSE
            fsTry({ PhpValue.PhpBool.FALSE }) {
                KNodeFs.rmdirSync(resolved)
                PhpValue.PhpBool.TRUE
            }
        },
        PhpFunction("unlink") { ctx, args ->
            val resolved = resolveLocalPathOrNull(ctx, (args.getOrNull(0)?.get() ?: PhpValue.PhpNull).toPhpString(ctx))
                ?: return@PhpFunction PhpValue.PhpBool.FALSE
            fsTry({ PhpValue.PhpBool.FALSE }) {
                KNodeFs.unlinkSync(resolved)
                PhpValue.PhpBool.TRUE
            }
        },
        PhpFunction("rename") { ctx, args ->
            val oldPath = resolveLocalPathOrNull(ctx, (args.getOrNull(0)?.get() ?: PhpValue.PhpNull).toPhpString(ctx))
                ?: return@PhpFunction PhpValue.PhpBool.FALSE
            val newPath = resolveLocalPathOrNull(ctx, (args.getOrNull(1)?.get() ?: PhpValue.PhpNull).toPhpString(ctx))
                ?: return@PhpFunction PhpValue.PhpBool.FALSE
            fsTry({ PhpValue.PhpBool.FALSE }) {
                KNodeFs.renameSync(oldPath, newPath)
                PhpValue.PhpBool.TRUE
            }
        },
        PhpFunction("copy") { ctx, args ->
            val src = resolveLocalPathOrNull(ctx, (args.getOrNull(0)?.get() ?: PhpValue.PhpNull).toPhpString(ctx))
                ?: return@PhpFunction PhpValue.PhpBool.FALSE
            val dest = resolveLocalPathOrNull(ctx, (args.getOrNull(1)?.get() ?: PhpValue.PhpNull).toPhpString(ctx))
                ?: return@PhpFunction PhpValue.PhpBool.FALSE
            fsTry({ PhpValue.PhpBool.FALSE }) {
                KNodeFs.copyFileSync(src, dest)
                PhpValue.PhpBool.TRUE
            }
        },
        PhpFunction("chmod") { ctx, args ->
            val resolved = resolveLocalPathOrNull(ctx, (args.getOrNull(0)?.get() ?: PhpValue.PhpNull).toPhpString(ctx))
                ?: return@PhpFunction PhpValue.PhpBool.FALSE
            val mode = args.getOrNull(1)?.get()?.toPhpInt()?.toInt() ?: 0b110110110
            fsTry({ PhpValue.PhpBool.FALSE }) {
                KNodeFs.chmodSync(resolved, mode)
                PhpValue.PhpBool.TRUE
            }
        },
        PhpFunction("touch") { ctx, args ->
            val resolved = resolveLocalPathOrNull(ctx, (args.getOrNull(0)?.get() ?: PhpValue.PhpNull).toPhpString(ctx))
                ?: return@PhpFunction PhpValue.PhpBool.FALSE
            fsTry({ PhpValue.PhpBool.FALSE }) {
                if (!KNodeFs.existsSync(resolved)) {
                    KNodeFs.writeFileSync(resolved, KNodeBuffer.EMPTY, 0b110100100)
                } else {
                    val existing = KNodeFs.readFileSync(resolved)
                    KNodeFs.writeFileSync(resolved, existing, 0b110100100)
                }
                PhpValue.PhpBool.TRUE
            }
        },
        PhpFunction("tempnam") { ctx, args ->
            val rawDir = (args.getOrNull(0)?.get() ?: PhpValue.PhpNull).toPhpString(ctx)
            val prefix = (args.getOrNull(1)?.get() ?: PhpValue.PhpString.EMPTY).toPhpString(ctx)
            rejectNullBytes(rawDir)
            rejectNullBytes(prefix)
            val dir = if (rawDir.isEmpty()) {
                val tmp = KNodeOs.tmpdir()
                if (!checkOpenBasedir(ctx, tmp, tmp)) return@PhpFunction PhpValue.PhpBool.FALSE
                tmp
            } else {
                val resolvedDir = resolveLocalPathOrNull(ctx, rawDir) ?: return@PhpFunction PhpValue.PhpBool.FALSE
                if (KNodeFs.existsSync(resolvedDir)) {
                    resolvedDir
                } else {
                    val tmp = KNodeOs.tmpdir()
                    if (!checkOpenBasedir(ctx, tmp, tmp)) return@PhpFunction PhpValue.PhpBool.FALSE
                    tmp
                }
            }
            val suffix = KNodeCrypto.randomBytes(6).toString(com.nexustools.knode.buffer.KNodeBufferEncoding.HEX)
            val candidate = normalizeFsPath(joinFsPath(dir, "$prefix$suffix"))
            if (!checkOpenBasedir(ctx, candidate, candidate)) return@PhpFunction PhpValue.PhpBool.FALSE
            fsTry({ PhpValue.PhpBool.FALSE }) {
                KNodeFs.writeFileSync(candidate, KNodeBuffer.EMPTY, 0b110000000)
                PhpValue.PhpString.fromString(candidate)
            }
        },
        PhpFunction("sys_get_temp_dir") { _, _ ->
            PhpValue.PhpString.fromString(KNodeOs.tmpdir())
        },
        PhpFunction("getcwd") { ctx, _ ->
            PhpValue.PhpString.fromString(ctx.cwd)
        },
        PhpFunction("chdir") { ctx, args ->
            val dir = resolveLocalPathOrNull(ctx, (args.getOrNull(0)?.get() ?: PhpValue.PhpNull).toPhpString(ctx))
                ?: return@PhpFunction PhpValue.PhpBool.FALSE
            val ok = fsTry({ false }) {
                if (KNodeFs.statSync(dir).isDirectory) {
                    ctx.cwd = dir
                    true
                } else false
            }
            PhpValue.PhpBool.of(ok)
        },
        PhpFunction("scandir") { ctx, args ->
            val resolved = resolveLocalPathOrNull(ctx, (args.getOrNull(0)?.get() ?: PhpValue.PhpNull).toPhpString(ctx))
                ?: return@PhpFunction PhpValue.PhpBool.FALSE
            val order = args.getOrNull(1)?.get()?.toPhpInt()?.toInt() ?: SCANDIR_SORT_ASCENDING
            fsTry({ PhpValue.PhpBool.FALSE }) {
                val rawEntries = listOf(".", "..") + KNodeFs.readdirSync(resolved)
                val sorted = when (order) {
                    SCANDIR_SORT_DESCENDING -> rawEntries.sortedDescending()
                    SCANDIR_SORT_NONE -> rawEntries
                    else -> rawEntries.sorted()
                }
                PhpValue.PhpArray().apply {
                    for (entry in sorted) append(PhpValue.PhpString.fromString(entry))
                }
            }
        },
        PhpFunction("glob") { ctx, args ->
            val pattern = (args.getOrNull(0)?.get() ?: PhpValue.PhpNull).toPhpString(ctx)
            val flags = args.getOrNull(1)?.get()?.toPhpInt()?.toInt() ?: 0
            globImpl(ctx, pattern, flags)
        },
        PhpFunction("opendir") { ctx, args ->
            val resolved = resolveLocalPathOrNull(ctx, (args.getOrNull(0)?.get() ?: PhpValue.PhpNull).toPhpString(ctx))
                ?: return@PhpFunction PhpValue.PhpBool.FALSE
            fsTry({ PhpValue.PhpBool.FALSE }) {
                if (!KNodeFs.statSync(resolved).isDirectory) return@fsTry PhpValue.PhpBool.FALSE
                val entries = listOf(".", "..") + KNodeFs.readdirSync(resolved)
                val handle = DirHandle(resolved, entries)
                val res = PhpValue.PhpResource(PhpValue.PhpResource.nextId(), "stream", handle) {
                    handle.entries = emptyList()
                }
                ctx.activeResources[res.id] = res
                res
            }
        },
        PhpFunction("readdir", parameters = listOf(PhpParameterMeta("dir_handle", 0, isOptional = true, hasDefault = true))) { ctx, args ->
            val res = args.getOrNull(0)?.get() as? PhpValue.PhpResource
                ?: ctx.activeResources.values.lastOrNull { it.isOpen && it.payload is DirHandle }
                ?: return@PhpFunction PhpValue.PhpBool.FALSE
            val handle = res.payload as? DirHandle ?: return@PhpFunction PhpValue.PhpBool.FALSE
            if (!res.isOpen || handle.index >= handle.entries.size) return@PhpFunction PhpValue.PhpBool.FALSE
            PhpValue.PhpString.fromString(handle.entries[handle.index++])
        },
        PhpFunction("closedir") { ctx, args ->
            val res = args.getOrNull(0)?.get() as? PhpValue.PhpResource
                ?: ctx.activeResources.values.lastOrNull { it.isOpen && it.payload is DirHandle }
                ?: return@PhpFunction PhpValue.PhpNull
            res.close()
            PhpValue.PhpNull
        },
        PhpFunction("rewinddir") { ctx, args ->
            val res = args.getOrNull(0)?.get() as? PhpValue.PhpResource
                ?: ctx.activeResources.values.lastOrNull { it.isOpen && it.payload is DirHandle }
                ?: return@PhpFunction PhpValue.PhpNull
            (res.payload as? DirHandle)?.index = 0
            PhpValue.PhpNull
        }
    )

    fun register(engine: PhpEngine) {
        engine.registerConstant("GLOB_ERR", PhpValue.PhpInt(GLOB_ERR.toLong()))
        engine.registerConstant("GLOB_MARK", PhpValue.PhpInt(GLOB_MARK.toLong()))
        engine.registerConstant("GLOB_NOSORT", PhpValue.PhpInt(GLOB_NOSORT.toLong()))
        engine.registerConstant("GLOB_NOCHECK", PhpValue.PhpInt(GLOB_NOCHECK.toLong()))
        engine.registerConstant("GLOB_NOESCAPE", PhpValue.PhpInt(GLOB_NOESCAPE.toLong()))
        engine.registerConstant("GLOB_BRACE", PhpValue.PhpInt(GLOB_BRACE.toLong()))
        engine.registerConstant("GLOB_ONLYDIR", PhpValue.PhpInt(GLOB_ONLYDIR.toLong()))
        engine.registerConstant("FILE_USE_INCLUDE_PATH", PhpValue.PhpInt(FILE_USE_INCLUDE_PATH.toLong()))
        engine.registerConstant("FILE_IGNORE_NEW_LINES", PhpValue.PhpInt(FILE_IGNORE_NEW_LINES.toLong()))
        engine.registerConstant("FILE_SKIP_EMPTY_LINES", PhpValue.PhpInt(FILE_SKIP_EMPTY_LINES.toLong()))
        engine.registerConstant("FILE_APPEND", PhpValue.PhpInt(FILE_APPEND.toLong()))
        engine.registerConstant("PATHINFO_ALL", PhpValue.PhpInt(PATHINFO_ALL.toLong()))
        engine.registerConstant("PATHINFO_DIRNAME", PhpValue.PhpInt(PATHINFO_DIRNAME.toLong()))
        engine.registerConstant("PATHINFO_BASENAME", PhpValue.PhpInt(PATHINFO_BASENAME.toLong()))
        engine.registerConstant("PATHINFO_EXTENSION", PhpValue.PhpInt(PATHINFO_EXTENSION.toLong()))
        engine.registerConstant("PATHINFO_FILENAME", PhpValue.PhpInt(PATHINFO_FILENAME.toLong()))
        engine.registerConstant("SCANDIR_SORT_ASCENDING", PhpValue.PhpInt(SCANDIR_SORT_ASCENDING.toLong()))
        engine.registerConstant("SCANDIR_SORT_DESCENDING", PhpValue.PhpInt(SCANDIR_SORT_DESCENDING.toLong()))
        engine.registerConstant("SCANDIR_SORT_NONE", PhpValue.PhpInt(SCANDIR_SORT_NONE.toLong()))
        engine.registerFunctions(functions)
    }

    internal fun isWindowsDrivePath(path: String): Boolean =
        path.length >= 2 && path[0].isLetter() && path[1] == ':'

    internal fun isUncPath(path: String): Boolean =
        path.startsWith("\\\\") || path.startsWith("//")

    internal fun isWindowsStylePath(path: String): Boolean =
        isWindowsDrivePath(path) || isUncPath(path) || path.contains('\\')

    internal fun isAbsolutePath(path: String): Boolean =
        path.startsWith("/") || path.startsWith("\\") || isWindowsDrivePath(path) || isUncPath(path)

    internal fun stripFileScheme(raw: String): String {
        if (!raw.startsWith("file://", ignoreCase = true)) return raw
        var rest = raw.substring(7)
        if (rest.startsWith("localhost/", ignoreCase = true) || rest.startsWith("localhost\\", ignoreCase = true)) {
            rest = rest.substring(9)
        }
        // Convert file:///C:/... to C:/...
        if (rest.length >= 3 && (rest[0] == '/' || rest[0] == '\\') && rest[1].isLetter() && rest[2] == ':') {
            rest = rest.substring(1)
        }
        return rest
    }

    internal fun normalizeFsPath(raw: String): String {
        if (raw.isEmpty()) return ""
        val clean = stripFileScheme(raw)
        if (clean.isEmpty()) return ""
        return if (isWindowsStylePath(clean)) KNodePath.win32.normalize(clean) else KNodePath.posix.normalize(clean)
    }

    internal fun pathDirname(raw: String): String =
        if (isWindowsStylePath(raw)) KNodePath.win32.dirname(raw) else KNodePath.posix.dirname(raw)

    internal fun joinFsPath(parent: String, child: String): String =
        if (isWindowsStylePath(parent) || isWindowsStylePath(child)) {
            KNodePath.win32.join(parent, child)
        } else {
            KNodePath.posix.join(parent, child)
        }

    internal fun rejectNullBytes(path: String) {
        if (path.indexOf('\u0000') >= 0) {
            throw PhpValueError("Path must not contain any null bytes")
        }
    }

    internal fun canonicalRealpath(path: String): String {
        val norm = normalizeFsPath(path)
        if (norm.isEmpty()) return ""
        fsTry({ null }) { return normalizeFsPath(KNodeFs.realpathSync(norm)) }
        var cur = norm
        val trailing = ArrayDeque<String>()
        while (true) {
            val parent = pathDirname(cur)
            if (parent == cur || parent.isEmpty()) break
            val base = if (isWindowsStylePath(cur)) KNodePath.win32.basename(cur) else KNodePath.posix.basename(cur)
            if (base.isNotEmpty()) trailing.addFirst(base)
            cur = parent
            val resolvedBase: String = fsTry<String?>({ null }) { normalizeFsPath(KNodeFs.realpathSync(cur)) } ?: continue
            var rebuilt: String = resolvedBase
            for (seg in trailing) {
                rebuilt = joinFsPath(rebuilt, seg)
            }
            return normalizeFsPath(rebuilt)
        }
        return norm
    }

    private fun normalizeBasedirComparisonPath(path: String): String {
        var s = path.replace('\\', '/')
        if (s.length > 1 && s.endsWith('/') && !(s.length == 3 && s[1] == ':')) {
            s = s.trimEnd('/')
            if (s.isEmpty()) s = "/"
        }
        return if (isWindowsStylePath(path)) s.lowercase() else s
    }

    private fun isPathContainedIn(targetCanon: String, allowedCanon: String): Boolean {
        val t = normalizeBasedirComparisonPath(targetCanon)
        val b = normalizeBasedirComparisonPath(allowedCanon)
        if (t == b) return true
        if (b == "/") return t.startsWith("/")
        if (b.length == 3 && b[1] == ':' && b[2] == '/') return t.startsWith(b)
        return t.startsWith("$b/")
    }

    internal fun checkOpenBasedir(ctx: PhpContext, resolvedPath: String, displayPath: String = resolvedPath): Boolean {
        val rawSpec = ctx.ini.getCanonical("open_basedir")?.trim() ?: ""
        if (rawSpec.isEmpty()) return true
        if (resolvedPath.isEmpty()) return false
        val targetCanon = canonicalRealpath(resolvedPath)
        val sep = KNodePath.delimiter
        val entries = rawSpec.split(sep)
        for (entry in entries) {
            val trimmed = entry.trim()
            if (trimmed.isEmpty()) continue
            val resolvedRoot = resolveUnrestrictedLocalPath(ctx, trimmed)
            val rootCanon = canonicalRealpath(resolvedRoot)
            if (isPathContainedIn(targetCanon, rootCanon)) {
                return true
            }
        }
        ctx.triggerError(
            "open_basedir restriction in effect. File($displayPath) is not within the allowed path(s): ($rawSpec)",
            PhpError.E_WARNING
        )
        return false
    }

    private fun resolveUnrestrictedLocalPath(ctx: PhpContext, raw: String): String {
        rejectNullBytes(raw)
        if (raw.isEmpty()) return ""
        val clean = stripFileScheme(raw)
        if (clean.isEmpty()) return ""
        if (isAbsolutePath(clean)) {
            return normalizeFsPath(clean)
        }
        val base = ctx.cwd.ifEmpty { "." }
        val useWin = isWindowsStylePath(base) || isWindowsStylePath(clean)
        return if (useWin) {
            val joined = if (base.endsWith('/') || base.endsWith('\\')) "$base$clean" else "$base\\$clean"
            KNodePath.win32.normalize(joined)
        } else {
            val joined = if (base.endsWith('/')) "$base$clean" else "$base/$clean"
            KNodePath.posix.normalize(joined)
        }
    }

    internal fun resolveLocalPathOrNull(ctx: PhpContext, raw: String): String? {
        val resolved = resolveUnrestrictedLocalPath(ctx, raw)
        if (resolved.isEmpty()) return ""
        if (!checkOpenBasedir(ctx, resolved, raw)) return null
        return resolved
    }

    internal fun resolveLocalPath(ctx: PhpContext, raw: String): String =
        resolveLocalPathOrNull(ctx, raw) ?: ""

    internal fun statsToPhpArray(st: KNodeFsStats): PhpValue.PhpArray {
        val atime = (st.atimeMs / 1000.0).toLong()
        val mtime = (st.mtimeMs / 1000.0).toLong()
        val ctime = (st.ctimeMs / 1000.0).toLong()
        val arr = PhpValue.PhpArray()
        val vals = longArrayOf(
            st.dev, 0L, st.mode.toLong(), st.nlink, st.uid.toLong(), st.gid.toLong(),
            st.rdev, st.size, atime, mtime, ctime, st.blksize, st.blocks
        )
        val keys = arrayOf(
            "dev", "ino", "mode", "nlink", "uid", "gid",
            "rdev", "size", "atime", "mtime", "ctime", "blksize", "blocks"
        )
        for (i in keys.indices) arr[i.toLong()] = PhpValue.PhpInt(vals[i])
        for (i in keys.indices) arr[keys[i]] = PhpValue.PhpInt(vals[i])
        return arr
    }

    private fun isWritableImpl(ctx: PhpContext, rawPath: String): PhpValue.PhpBool {
        val resolved = resolveLocalPathOrNull(ctx, rawPath) ?: return PhpValue.PhpBool.FALSE
        val ok = fsTry({ false }) {
            KNodeFs.accessSync(resolved, KNodeFsConstants.W_OK)
            true
        }
        return PhpValue.PhpBool.of(ok)
    }

    private fun globImpl(ctx: PhpContext, pattern: String, flags: Int): PhpValue {
        rejectNullBytes(pattern)
        val expandedPatterns = if ((flags and GLOB_BRACE) != 0) expandBraces(pattern) else listOf(pattern)
        val results = LinkedHashSet<String>()
        val noEscape = (flags and GLOB_NOESCAPE) != 0
        val onlyDir = (flags and GLOB_ONLYDIR) != 0
        val mark = (flags and GLOB_MARK) != 0
        val hasOpenBasedir = !ctx.ini.getCanonical("open_basedir").isNullOrBlank()

        for (pat in expandedPatterns) {
            val normalized = pat.replace('\\', '/')
            val isAbs = normalized.startsWith("/") || (normalized.length >= 2 && normalized[1] == ':')

            val baseDir: String
            val relSegments: List<String>
            if (isAbs) {
                if (normalized.length >= 2 && normalized[1] == ':') {
                    baseDir = normalized.substring(0, 2) + "/"
                    relSegments = normalized.substring(2).trimStart('/').split('/').filter { it.isNotEmpty() }
                } else {
                    baseDir = "/"
                    relSegments = normalized.trimStart('/').split('/').filter { it.isNotEmpty() }
                }
            } else {
                baseDir = ctx.cwd.replace('\\', '/')
                relSegments = normalized.split('/').filter { it.isNotEmpty() }
            }

            walkGlobSegments(
                ctx = ctx,
                hasOpenBasedir = hasOpenBasedir,
                currentFsPath = baseDir,
                displayPrefix = if (isAbs) baseDir.trimEnd('/') else "",
                segments = relSegments,
                segIdx = 0,
                noEscape = noEscape,
                onlyDir = onlyDir,
                mark = mark,
                out = results
            )
        }

        val list = results.toMutableList()
        if ((flags and GLOB_NOSORT) == 0) {
            list.sort()
        }
        if (list.isEmpty() && (flags and GLOB_NOCHECK) != 0) {
            list.add(pattern)
        }
        return PhpValue.PhpArray().apply {
            for (item in list) append(PhpValue.PhpString.fromString(item))
        }
    }

    private fun walkGlobSegments(
        ctx: PhpContext,
        hasOpenBasedir: Boolean,
        currentFsPath: String,
        displayPrefix: String,
        segments: List<String>,
        segIdx: Int,
        noEscape: Boolean,
        onlyDir: Boolean,
        mark: Boolean,
        out: MutableSet<String>
    ) {
        if (segIdx >= segments.size) {
            if (hasOpenBasedir && !checkOpenBasedir(ctx, currentFsPath, currentFsPath)) return
            val st = fsTry({ null }) { KNodeFs.statSync(currentFsPath) } ?: return
            if (onlyDir && !st.isDirectory) return
            val finalPath = if (mark && st.isDirectory && !displayPrefix.endsWith("/")) "$displayPrefix/" else displayPrefix
            out.add(finalPath.ifEmpty { "." })
            return
        }
        val seg = segments[segIdx]
        if (seg == "." || seg == "..") {
            val nextFs = joinFsPath(currentFsPath, seg)
            val nextDisp = if (displayPrefix.isEmpty()) seg else "$displayPrefix/$seg"
            walkGlobSegments(ctx, hasOpenBasedir, nextFs, nextDisp, segments, segIdx + 1, noEscape, onlyDir, mark, out)
            return
        }
        val hasMeta = seg.any { it == '*' || it == '?' || it == '[' }
        if (!hasMeta) {
            val nextFs = joinFsPath(currentFsPath, seg)
            if (KNodeFs.existsSync(nextFs)) {
                val nextDisp = when {
                    displayPrefix.isEmpty() -> seg
                    displayPrefix == "/" -> "/$seg"
                    else -> "$displayPrefix/$seg"
                }
                walkGlobSegments(ctx, hasOpenBasedir, nextFs, nextDisp, segments, segIdx + 1, noEscape, onlyDir, mark, out)
            }
            return
        }

        if (hasOpenBasedir && !checkOpenBasedir(ctx, currentFsPath, currentFsPath)) return
        val entries = fsTry({ null }) {
            KNodeFs.readdirSync(currentFsPath)
        } ?: return
        val regex = globSegmentToRegex(seg, noEscape)
        val allowDotFiles = seg.startsWith('.')
        for (entry in entries) {
            if (!allowDotFiles && entry.startsWith('.')) continue
            if (regex.matches(entry)) {
                val nextFs = joinFsPath(currentFsPath, entry)
                val nextDisp = when {
                    displayPrefix.isEmpty() -> entry
                    displayPrefix == "/" -> "/$entry"
                    else -> "$displayPrefix/$entry"
                }
                walkGlobSegments(ctx, hasOpenBasedir, nextFs, nextDisp, segments, segIdx + 1, noEscape, onlyDir, mark, out)
            }
        }
    }

    private fun globSegmentToRegex(pattern: String, noEscape: Boolean): Regex {
        val sb = StringBuilder("^")
        var i = 0
        while (i < pattern.length) {
            val ch = pattern[i]
            when {
                !noEscape && ch == '\\' && i + 1 < pattern.length -> {
                    sb.append(Regex.escape(pattern[i + 1].toString()))
                    i += 2
                }
                ch == '*' -> { sb.append(".*"); i++ }
                ch == '?' -> { sb.append('.'); i++ }
                ch == '[' -> {
                    val close = pattern.indexOf(']', i + 1)
                    if (close > i + 1) {
                        var inner = pattern.substring(i + 1, close)
                        if (inner.startsWith("!")) inner = "^" + inner.substring(1)
                        sb.append('[').append(inner).append(']')
                        i = close + 1
                    } else {
                        sb.append("\\[")
                        i++
                    }
                }
                else -> { sb.append(Regex.escape(ch.toString())); i++ }
            }
        }
        sb.append('$')
        return Regex(sb.toString())
    }

    private fun expandBraces(pattern: String): List<String> {
        var open = -1
        var depth = 0
        for (i in pattern.indices) {
            when (pattern[i]) {
                '{' -> {
                    if (depth == 0) open = i
                    depth++
                }
                '}' -> {
                    depth--
                    if (depth == 0 && open >= 0) {
                        val prefix = pattern.substring(0, open)
                        val body = pattern.substring(open + 1, i)
                        val suffix = pattern.substring(i + 1)
                        val alts = splitTopLevelCommas(body)
                        val out = mutableListOf<String>()
                        for (alt in alts) {
                            out.addAll(expandBraces("$prefix$alt$suffix"))
                        }
                        return out
                    }
                }
            }
        }
        return listOf(pattern)
    }

    private fun splitTopLevelCommas(body: String): List<String> {
        val out = mutableListOf<String>()
        var depth = 0
        var start = 0
        for (i in body.indices) {
            when (body[i]) {
                '{' -> depth++
                '}' -> depth--
                ',' -> if (depth == 0) {
                    out.add(body.substring(start, i))
                    start = i + 1
                }
            }
        }
        out.add(body.substring(start))
        return out
    }
}

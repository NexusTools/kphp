package com.nexustools.kphp.extensions.spl

import com.nexustools.knode.buffer.KNodeBuffer
import com.nexustools.knode.model.KNodeFsStats
import com.nexustools.knode.modules.fs.KNodeFs
import com.nexustools.knode.modules.path.KNodePath
import com.nexustools.kphp.runtime.PhpContext
import com.nexustools.kphp.runtime.PhpExitSignal
import kotlin.coroutines.cancellation.CancellationException

/**
 * Backing state for SPL filesystem classes (`SplFileInfo`, `SplFileObject`,
 * `DirectoryIterator`, `FilesystemIterator`, and `RecursiveDirectoryIterator`).
 */
class SplFileInfoState(
    val kind: Kind,
    rawPath: String,
    var flags: Int = KEY_AS_PATHNAME or CURRENT_AS_FILEINFO,
    val openMode: String = "r",
    val rootBasePath: String = ""
) {
    enum class Kind {
        FILE_INFO,
        FILE_OBJECT,
        DIRECTORY_ITERATOR,
        FILESYSTEM_ITERATOR,
        RECURSIVE_DIRECTORY_ITERATOR
    }

    companion object {
        const val CURRENT_AS_FILEINFO = 0
        const val CURRENT_AS_SELF = 16
        const val CURRENT_AS_PATHNAME = 32
        const val KEY_AS_PATHNAME = 0
        const val KEY_AS_FILENAME = 256
        const val FOLLOW_SYMLINKS = 512
        const val SKIP_DOTS = 4096
        const val UNIX_PATHS = 8192

        const val DROP_NEW_LINE = 1
        const val READ_AHEAD = 2
        const val SKIP_EMPTY = 4
        const val READ_CSV = 8
    }

    val pathname: String = rawPath.replace('\\', '/')
    var dirEntries: List<String> = emptyList()
    var dirCursor: Int = 0
    var fileBytes: ByteArray = ByteArray(0)
    var fileCursor: Int = 0
    var fileLineNumber: Int = 0
    var fileLines: List<String> = emptyList()
    var fileLoaded: Boolean = false
    var csvDelimiter: Char = ','
    var csvEnclosure: Char = '"'
    var csvEscape: Char = '\\'

    fun resolvedPath(ctx: PhpContext): String = ctx.resolveFilePath(pathname)

    fun stat(ctx: PhpContext): KNodeFsStats? = try {
        KNodeFs.statSync(resolvedPath(ctx))
    } catch (t: Throwable) {
        if (t is CancellationException || t is Error || t is PhpExitSignal) throw t
        null
    }

    fun lstat(ctx: PhpContext): KNodeFsStats? = try {
        KNodeFs.lstatSync(resolvedPath(ctx))
    } catch (t: Throwable) {
        if (t is CancellationException || t is Error || t is PhpExitSignal) throw t
        null
    }

    fun getFilename(): String {
        val trimmed = pathname.trimEnd('/')
        if (trimmed.isEmpty()) return ""
        return KNodePath.posix.basename(trimmed)
    }

    fun getBasename(suffix: String = ""): String {
        return KNodePath.posix.basename(pathname.trimEnd('/'), suffix.ifEmpty { null })
    }

    fun getExtension(): String {
        val base = getFilename()
        if (base == "." || base == "..") return ""
        val dot = base.lastIndexOf('.')
        return if (dot > 0 && dot < base.length - 1) base.substring(dot + 1) else ""
    }

    fun getPath(): String {
        val dir = KNodePath.posix.dirname(pathname.trimEnd('/'))
        return if (dir == ".") "" else dir
    }

    fun getRealPath(ctx: PhpContext): String? = try {
        KNodeFs.realpathSync(resolvedPath(ctx))
    } catch (t: Throwable) {
        if (t is CancellationException || t is Error || t is PhpExitSignal) throw t
        null
    }

    fun loadDirectoryEntries(ctx: PhpContext) {
        val resolved = resolvedPath(ctx)
        val raw = try {
            KNodeFs.readdirSync(resolved)
        } catch (t: Throwable) {
            if (t is CancellationException || t is Error || t is PhpExitSignal) throw t
            throw IllegalStateException("Failed to open directory '$pathname': ${t.message}", t)
        }
        val includeDots = kind == Kind.DIRECTORY_ITERATOR && (flags and SKIP_DOTS) == 0
        val skipDots = kind == Kind.FILESYSTEM_ITERATOR || kind == Kind.RECURSIVE_DIRECTORY_ITERATOR || (flags and SKIP_DOTS) != 0
        val entries = if (!skipDots || includeDots) {
            listOf(".", "..") + raw
        } else {
            raw
        }
        dirEntries = entries
        dirCursor = 0
    }

    fun currentEntryName(): String? = dirEntries.getOrNull(dirCursor)

    fun currentEntryPath(): String {
        val name = currentEntryName() ?: return ""
        val base = pathname.trimEnd('/', '\\')
        val joined = if (base.isEmpty() || base == ".") name else "$base/$name"
        return if ((flags and UNIX_PATHS) != 0) joined.replace('\\', '/') else joined
    }

    fun getSubPath(): String {
        if (rootBasePath.isEmpty()) return ""
        val base = rootBasePath.replace('\\', '/').trimEnd('/')
        val cur = pathname.replace('\\', '/').trimEnd('/')
        if (cur == base) return ""
        return cur.removePrefix("$base/").trimStart('/')
    }

    fun getSubPathname(): String {
        val sub = getSubPath()
        val entry = currentEntryName() ?: getFilename()
        return if (sub.isEmpty()) entry else "$sub/$entry"
    }

    fun ensureFileLoaded(ctx: PhpContext) {
        if (fileLoaded) return
        val resolved = resolvedPath(ctx)
        fileBytes = if (openMode.startsWith("w") || openMode.startsWith("x")) {
            KNodeFs.writeFileSync(resolved, KNodeBuffer.EMPTY, 0b110100100)
            ByteArray(0)
        } else if (openMode.startsWith("a")) {
            if (KNodeFs.existsSync(resolved)) KNodeFs.readFileSync(resolved).toByteArray() else ByteArray(0)
        } else {
            KNodeFs.readFileSync(resolved).toByteArray()
        }
        if (openMode.startsWith("a")) {
            fileCursor = fileBytes.size
        }
        rebuildLines()
        fileLoaded = true
    }

    private fun rebuildLines() {
        val text = fileBytes.decodeToString()
        if (text.isEmpty()) {
            fileLines = emptyList()
            return
        }
        val lines = mutableListOf<String>()
        var start = 0
        var i = 0
        while (i < text.length) {
            if (text[i] == '\n') {
                val end = if ((flags and DROP_NEW_LINE) != 0) {
                    if (i > start && text[i - 1] == '\r') i - 1 else i
                } else {
                    i + 1
                }
                val line = text.substring(start, end)
                if ((flags and SKIP_EMPTY) == 0 || line.isNotEmpty()) {
                    lines.add(line)
                }
                start = i + 1
            }
            i++
        }
        if (start < text.length) {
            val line = text.substring(start)
            if ((flags and SKIP_EMPTY) == 0 || line.isNotEmpty()) {
                lines.add(line)
            }
        }
        fileLines = lines
    }

    fun rewindFile(ctx: PhpContext) {
        ensureFileLoaded(ctx)
        fileCursor = 0
        fileLineNumber = 0
    }

    fun validFileLine(ctx: PhpContext): Boolean {
        ensureFileLoaded(ctx)
        return fileLineNumber in fileLines.indices
    }

    fun currentFileLine(ctx: PhpContext): String {
        ensureFileLoaded(ctx)
        return fileLines.getOrNull(fileLineNumber) ?: ""
    }

    fun nextFileLine(ctx: PhpContext) {
        ensureFileLoaded(ctx)
        fileLineNumber++
    }

    fun readNextLineFromCursor(ctx: PhpContext): String? {
        ensureFileLoaded(ctx)
        if (fileCursor >= fileBytes.size) return null
        val start = fileCursor
        var i = start
        while (i < fileBytes.size && fileBytes[i] != '\n'.code.toByte()) {
            i++
        }
        val end = if (i < fileBytes.size) i + 1 else i
        fileCursor = end
        fileLineNumber++
        val sliceEnd = if ((flags and DROP_NEW_LINE) != 0 && end > start && fileBytes[end - 1] == '\n'.code.toByte()) {
            if (end - 1 > start && fileBytes[end - 2] == '\r'.code.toByte()) end - 2 else end - 1
        } else {
            end
        }
        return fileBytes.copyOfRange(start, sliceEnd).decodeToString()
    }

    fun readCsvRow(ctx: PhpContext): List<String>? {
        val line = readNextLineFromCursor(ctx) ?: return null
        val trimmed = line.trimEnd('\r', '\n')
        val out = mutableListOf<String>()
        val cur = StringBuilder()
        var inQuotes = false
        var i = 0
        while (i < trimmed.length) {
            val ch = trimmed[i]
            if (inQuotes) {
                if (ch == csvEscape && i + 1 < trimmed.length) {
                    cur.append(trimmed[i + 1])
                    i += 2
                    continue
                }
                if (ch == csvEnclosure) {
                    if (i + 1 < trimmed.length && trimmed[i + 1] == csvEnclosure) {
                        cur.append(csvEnclosure)
                        i += 2
                        continue
                    }
                    inQuotes = false
                    i++
                    continue
                }
                cur.append(ch)
            } else {
                if (ch == csvEnclosure) {
                    inQuotes = true
                } else if (ch == csvDelimiter) {
                    out.add(cur.toString())
                    cur.clear()
                } else {
                    cur.append(ch)
                }
            }
            i++
        }
        out.add(cur.toString())
        return out
    }

    fun writeBytes(ctx: PhpContext, bytes: ByteArray): Int {
        ensureFileLoaded(ctx)
        val prefix = fileBytes.copyOfRange(0, fileCursor.coerceAtMost(fileBytes.size))
        val suffixStart = (fileCursor + bytes.size).coerceAtMost(fileBytes.size)
        val suffix = if (suffixStart < fileBytes.size) fileBytes.copyOfRange(suffixStart, fileBytes.size) else ByteArray(0)
        fileBytes = prefix + bytes + suffix
        fileCursor += bytes.size
        KNodeFs.writeFileSync(resolvedPath(ctx), KNodeBuffer.wrap(fileBytes), 0b110100100)
        rebuildLines()
        return bytes.size
    }
}

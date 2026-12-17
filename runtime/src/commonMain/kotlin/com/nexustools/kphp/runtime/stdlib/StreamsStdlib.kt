package com.nexustools.kphp.runtime.stdlib

import com.nexustools.knode.buffer.KNodeBuffer
import com.nexustools.knode.modules.fs.KNodeFs
import com.nexustools.knode.modules.path.KNodePath
import com.nexustools.kphp.runtime.PhpContext
import com.nexustools.kphp.runtime.PhpEngine
import com.nexustools.kphp.runtime.PhpError
import com.nexustools.kphp.runtime.PhpExitSignal
import com.nexustools.kphp.runtime.PhpFunction
import com.nexustools.kphp.runtime.PhpValue
import kotlin.coroutines.cancellation.CancellationException

/**
 * PHP 8.5 streams stdlib supporting `file://`, local paths, `php://input`, `php://output`,
 * `php://memory`, `php://temp`, `php://stdout`, and `php://stderr` backed by `KNodeFs`.
 */
object StreamsStdlib {
    private val IMPLEMENTED_WRAPPERS = listOf("php", "file")

    const val SEEK_SET: Int = 0
    const val SEEK_CUR: Int = 1
    const val SEEK_END: Int = 2

    private interface StreamBackend {
        val uri: String
        val mode: String
        val seekable: Boolean
        var position: Long
        var eof: Boolean
        fun read(length: Int): ByteArray
        fun write(data: ByteArray): Int
        fun seek(offset: Long, whence: Int): Boolean
        fun size(): Long
        fun close()
    }

    private class FileStreamBackend(
        override val uri: String,
        override val mode: String,
        private val fd: Int,
        private val appendOnly: Boolean,
        private val canRead: Boolean,
        private val canWrite: Boolean
    ) : StreamBackend {
        override val seekable: Boolean = true
        override var position: Long = if (appendOnly) size() else 0L
        override var eof: Boolean = false

        override fun read(length: Int): ByteArray {
            if (!canRead || length <= 0) return ByteArray(0)
            val buf = KNodeBuffer.alloc(length)
            val readCount = KNodeFs.readSync(fd, buf, 0, length, position)
            if (readCount <= 0) {
                eof = true
                return ByteArray(0)
            }
            position += readCount
            return buf.toByteArray().copyOf(readCount)
        }

        override fun write(data: ByteArray): Int {
            if (!canWrite) return 0
            if (data.isEmpty()) return 0
            val writePos = if (appendOnly) size() else position
            val buf = KNodeBuffer.wrap(data)
            val written = KNodeFs.writeSync(fd, buf, 0, data.size, writePos)
            position = writePos + written
            eof = false
            return written
        }

        override fun seek(offset: Long, whence: Int): Boolean {
            val target = when (whence) {
                SEEK_SET -> offset
                SEEK_CUR -> position + offset
                SEEK_END -> size() + offset
                else -> return false
            }
            if (target < 0L) return false
            position = target
            eof = false
            return true
        }

        override fun size(): Long = try {
            KNodeFs.statSync(uri).size
        } catch (t: Throwable) {
            if (t is CancellationException || t is Error || t is PhpExitSignal) throw t
            0L
        }

        override fun close() {
            KNodeFs.closeSync(fd)
        }
    }

    private class MemoryStreamBackend(
        override val uri: String,
        override val mode: String,
        initialBytes: ByteArray = ByteArray(0),
        private val canRead: Boolean = true,
        private val canWrite: Boolean = true,
        private val onWriteSink: ((ByteArray) -> Unit)? = null
    ) : StreamBackend {
        private var buffer: ByteArray = initialBytes.copyOf()
        private var length: Int = initialBytes.size
        override val seekable: Boolean = (onWriteSink == null)
        override var position: Long = 0L
        override var eof: Boolean = false

        override fun read(length: Int): ByteArray {
            if (!canRead || length <= 0) return ByteArray(0)
            val pos = position.toInt()
            if (pos >= this.length) {
                eof = true
                return ByteArray(0)
            }
            val take = minOf(length, this.length - pos)
            position += take
            if (position >= this.length) eof = true
            return buffer.copyOfRange(pos, pos + take)
        }

        override fun write(data: ByteArray): Int {
            if (!canWrite) return 0
            if (onWriteSink != null) {
                onWriteSink.invoke(data)
                position += data.size
                return data.size
            }
            val pos = position.toInt()
            val needed = pos + data.size
            if (needed > buffer.size) {
                buffer = buffer.copyOf(maxOf(needed, buffer.size * 2, 64))
            }
            data.copyInto(buffer, pos)
            if (needed > length) length = needed
            position = needed.toLong()
            eof = false
            return data.size
        }

        override fun seek(offset: Long, whence: Int): Boolean {
            if (!seekable) return false
            val target = when (whence) {
                SEEK_SET -> offset
                SEEK_CUR -> position + offset
                SEEK_END -> length + offset
                else -> return false
            }
            if (target < 0L) return false
            position = target
            eof = false
            return true
        }

        override fun size(): Long = length.toLong()

        override fun close() {}
    }

    val functions: List<PhpFunction> = listOf(
        PhpFunction("stream_context_create") { _, args ->
            val options = (args.getOrNull(0)?.get() as? PhpValue.PhpArray)?.copyDetached() ?: PhpValue.PhpArray()
            val res = PhpValue.PhpResource(PhpValue.PhpResource.nextId(), "stream-context", options)
            res
        },
        PhpFunction("stream_context_get_options") { ctx, args ->
            val target = args.getOrNull(0)?.get()
            if (target is PhpValue.PhpResource && target.payload is PhpValue.PhpArray) {
                target.payload.copyDetached()
            } else {
                ctx.defaultStreamContextOptions.copyDetached()
            }
        },
        PhpFunction("fopen") { ctx, args ->
            val rawFilename = (args.getOrNull(0)?.get() ?: PhpValue.PhpNull).toPhpString(ctx)
            val mode = (args.getOrNull(1)?.get() ?: PhpValue.PhpString.fromString("r")).toPhpString(ctx)
            openStream(ctx, rawFilename, mode)
        },
        PhpFunction("fclose") { _, args ->
            val res = args.getOrNull(0)?.get() as? PhpValue.PhpResource ?: return@PhpFunction PhpValue.PhpBool.FALSE
            if (!res.isOpen || res.payload !is StreamBackend) return@PhpFunction PhpValue.PhpBool.FALSE
            res.close()
            PhpValue.PhpBool.TRUE
        },
        PhpFunction("fread") { _, args ->
            val res = args.getOrNull(0)?.get() as? PhpValue.PhpResource ?: return@PhpFunction PhpValue.PhpBool.FALSE
            val len = args.getOrNull(1)?.get()?.toPhpInt()?.toInt() ?: 0
            if (!res.isOpen || len < 0) return@PhpFunction PhpValue.PhpBool.FALSE
            val backend = res.payload as? StreamBackend ?: return@PhpFunction PhpValue.PhpBool.FALSE
            PhpValue.PhpString.fromBytes(backend.read(len))
        },
        PhpFunction("fwrite") { ctx, args ->
            writeStreamImpl(ctx, args.getOrNull(0)?.get(), args.getOrNull(1)?.get(), args.getOrNull(2)?.get())
        },
        PhpFunction("fputs") { ctx, args ->
            writeStreamImpl(ctx, args.getOrNull(0)?.get(), args.getOrNull(1)?.get(), args.getOrNull(2)?.get())
        },
        PhpFunction("fgets") { _, args ->
            val res = args.getOrNull(0)?.get() as? PhpValue.PhpResource ?: return@PhpFunction PhpValue.PhpBool.FALSE
            val backend = res.payload as? StreamBackend ?: return@PhpFunction PhpValue.PhpBool.FALSE
            if (!res.isOpen) return@PhpFunction PhpValue.PhpBool.FALSE
            val maxLen = args.getOrNull(1)?.get()?.takeIf { it !is PhpValue.PhpNull }?.toPhpInt()?.toInt()
            val limit = if (maxLen != null && maxLen > 0) maxLen - 1 else Int.MAX_VALUE
            val out = ArrayList<Byte>()
            while (out.size < limit) {
                val b = backend.read(1)
                if (b.isEmpty()) break
                out.add(b[0])
                if (b[0] == '\n'.code.toByte()) break
            }
            if (out.isEmpty()) PhpValue.PhpBool.FALSE else PhpValue.PhpString.fromBytes(out.toByteArray())
        },
        PhpFunction("fgetc") { _, args ->
            val res = args.getOrNull(0)?.get() as? PhpValue.PhpResource ?: return@PhpFunction PhpValue.PhpBool.FALSE
            val backend = res.payload as? StreamBackend ?: return@PhpFunction PhpValue.PhpBool.FALSE
            if (!res.isOpen) return@PhpFunction PhpValue.PhpBool.FALSE
            val b = backend.read(1)
            if (b.isEmpty()) PhpValue.PhpBool.FALSE else PhpValue.PhpString.fromBytes(b)
        },
        PhpFunction("feof") { _, args ->
            val res = args.getOrNull(0)?.get() as? PhpValue.PhpResource ?: return@PhpFunction PhpValue.PhpBool.TRUE
            val backend = res.payload as? StreamBackend ?: return@PhpFunction PhpValue.PhpBool.TRUE
            PhpValue.PhpBool.of(!res.isOpen || backend.eof || backend.position >= backend.size())
        },
        PhpFunction("fseek") { _, args ->
            val res = args.getOrNull(0)?.get() as? PhpValue.PhpResource ?: return@PhpFunction PhpValue.PhpInt(-1L)
            val backend = res.payload as? StreamBackend ?: return@PhpFunction PhpValue.PhpInt(-1L)
            val offset = args.getOrNull(1)?.get()?.toPhpInt() ?: 0L
            val whence = args.getOrNull(2)?.get()?.toPhpInt()?.toInt() ?: SEEK_SET
            PhpValue.PhpInt(if (res.isOpen && backend.seek(offset, whence)) 0L else -1L)
        },
        PhpFunction("ftell") { _, args ->
            val res = args.getOrNull(0)?.get() as? PhpValue.PhpResource ?: return@PhpFunction PhpValue.PhpBool.FALSE
            val backend = res.payload as? StreamBackend ?: return@PhpFunction PhpValue.PhpBool.FALSE
            if (!res.isOpen) PhpValue.PhpBool.FALSE else PhpValue.PhpInt(backend.position)
        },
        PhpFunction("rewind") { _, args ->
            val res = args.getOrNull(0)?.get() as? PhpValue.PhpResource ?: return@PhpFunction PhpValue.PhpBool.FALSE
            val backend = res.payload as? StreamBackend ?: return@PhpFunction PhpValue.PhpBool.FALSE
            PhpValue.PhpBool.of(res.isOpen && backend.seek(0L, SEEK_SET))
        },
        PhpFunction("fflush") { _, args ->
            val res = args.getOrNull(0)?.get() as? PhpValue.PhpResource ?: return@PhpFunction PhpValue.PhpBool.FALSE
            PhpValue.PhpBool.of(res.isOpen && res.payload is StreamBackend)
        },
        PhpFunction("fstat") { _, args ->
            val res = args.getOrNull(0)?.get() as? PhpValue.PhpResource ?: return@PhpFunction PhpValue.PhpBool.FALSE
            val backend = res.payload as? StreamBackend ?: return@PhpFunction PhpValue.PhpBool.FALSE
            if (backend is FileStreamBackend) {
                try {
                    FileSystemStdlib.statsToPhpArray(KNodeFs.statSync(backend.uri))
                } catch (t: Throwable) {
                    if (t is CancellationException || t is Error || t is PhpExitSignal) throw t
                    PhpValue.PhpBool.FALSE
                }
            } else {
                PhpValue.PhpArray.assocOf("size" to PhpValue.PhpInt(backend.size()))
            }
        },
        PhpFunction("ftruncate") { _, args ->
            val res = args.getOrNull(0)?.get() as? PhpValue.PhpResource ?: return@PhpFunction PhpValue.PhpBool.FALSE
            val size = args.getOrNull(1)?.get()?.toPhpInt()?.coerceAtLeast(0L) ?: 0L
            val backend = res.payload as? StreamBackend ?: return@PhpFunction PhpValue.PhpBool.FALSE
            if (backend is FileStreamBackend) {
                try {
                    KNodeFs.truncateSync(backend.uri, size)
                    PhpValue.PhpBool.TRUE
                } catch (t: Throwable) {
                    if (t is CancellationException || t is Error || t is PhpExitSignal) throw t
                    PhpValue.PhpBool.FALSE
                }
            } else {
                PhpValue.PhpBool.FALSE
            }
        },
        PhpFunction("stream_get_contents") { _, args ->
            val res = args.getOrNull(0)?.get() as? PhpValue.PhpResource ?: return@PhpFunction PhpValue.PhpBool.FALSE
            val backend = res.payload as? StreamBackend ?: return@PhpFunction PhpValue.PhpBool.FALSE
            if (!res.isOpen) return@PhpFunction PhpValue.PhpBool.FALSE
            val maxLen = args.getOrNull(1)?.get()?.takeIf { it !is PhpValue.PhpNull }?.toPhpInt()?.toInt() ?: -1
            val offset = args.getOrNull(2)?.get()?.takeIf { it !is PhpValue.PhpNull }?.toPhpInt() ?: -1L
            if (offset >= 0L) {
                backend.seek(offset, SEEK_SET)
            }
            val toRead = if (maxLen >= 0) maxLen else maxOf(0, (backend.size() - backend.position).toInt())
            PhpValue.PhpString.fromBytes(backend.read(toRead))
        },
        PhpFunction("stream_get_wrappers") { _, _ ->
            PhpValue.PhpArray().apply {
                for (w in IMPLEMENTED_WRAPPERS) {
                    append(PhpValue.PhpString.fromString(w))
                }
            }
        },
        PhpFunction("stream_is_local") { ctx, args ->
            val arg = args.getOrNull(0)?.get() ?: PhpValue.PhpNull
            val local = when (arg) {
                is PhpValue.PhpResource -> {
                    val b = arg.payload as? StreamBackend
                    b == null || !b.uri.startsWith("http://") && !b.uri.startsWith("https://")
                }
                else -> {
                    val s = arg.toPhpString(ctx)
                    !s.contains("://") || s.startsWith("file://") || s.startsWith("php://")
                }
            }
            PhpValue.PhpBool.of(local)
        },
        PhpFunction("stream_get_meta_data") { _, args ->
            val res = args.getOrNull(0)?.get() as? PhpValue.PhpResource ?: return@PhpFunction PhpValue.PhpBool.FALSE
            val backend = res.payload as? StreamBackend ?: return@PhpFunction PhpValue.PhpBool.FALSE
            PhpValue.PhpArray.assocOf(
                "timed_out" to PhpValue.PhpBool.FALSE,
                "blocked" to PhpValue.PhpBool.TRUE,
                "eof" to PhpValue.PhpBool.of(backend.eof),
                "unread_bytes" to PhpValue.PhpInt(maxOf(0L, backend.size() - backend.position)),
                "stream_type" to PhpValue.PhpString.fromString(if (backend is FileStreamBackend) "STDIO" else "MEMORY"),
                "wrapper_type" to PhpValue.PhpString.fromString(if (backend.uri.startsWith("php://")) "PHP" else "plainfile"),
                "mode" to PhpValue.PhpString.fromString(backend.mode),
                "seekable" to PhpValue.PhpBool.of(backend.seekable),
                "uri" to PhpValue.PhpString.fromString(backend.uri)
            )
        }
    )

    fun register(engine: PhpEngine) {
        engine.registerConstant("SEEK_SET", PhpValue.PhpInt(SEEK_SET.toLong()))
        engine.registerConstant("SEEK_CUR", PhpValue.PhpInt(SEEK_CUR.toLong()))
        engine.registerConstant("SEEK_END", PhpValue.PhpInt(SEEK_END.toLong()))
        engine.registerFunctions(functions)
    }

    private fun openStream(ctx: PhpContext, rawFilename: String, mode: String): PhpValue {
        val cleanMode = mode.replace("b", "").replace("t", "")
        val lower = rawFilename.lowercase()
        if (lower.startsWith("php://")) {
            val backend: StreamBackend = when (lower) {
                "php://input" -> MemoryStreamBackend("php://input", mode, ctx.phpInputBytes, canRead = true, canWrite = false)
                "php://output" -> MemoryStreamBackend("php://output", mode, canRead = false, canWrite = true) { bytes ->
                    ctx.echo(bytes.decodeToString())
                }
                "php://stdout" -> MemoryStreamBackend("php://stdout", mode, canRead = false, canWrite = true) { bytes ->
                    ctx.writeStdout(bytes.decodeToString())
                }
                "php://stderr" -> MemoryStreamBackend("php://stderr", mode, canRead = false, canWrite = true) { bytes ->
                    ctx.writeStderr(bytes.decodeToString())
                }
                "php://memory", "php://temp" -> MemoryStreamBackend(rawFilename, mode)
                else -> {
                    if (lower.startsWith("php://temp/maxmemory:")) {
                        MemoryStreamBackend(rawFilename, mode)
                    } else {
                        ctx.triggerError("fopen($rawFilename): Invalid php:// stream", PhpError.E_WARNING)
                        return PhpValue.PhpBool.FALSE
                    }
                }
            }
            val res = PhpValue.PhpResource(PhpValue.PhpResource.nextId(), "stream", backend) { backend.close() }
            ctx.activeResources[res.id] = res
            return res
        }

        val nodeFlags = when (cleanMode) {
            "r", "r+", "w", "w+", "a", "a+" -> cleanMode
            "x" -> "wx"
            "x+" -> "wx+"
            "c" -> "a"
            "c+" -> "a+"
            else -> {
                ctx.triggerError("fopen($rawFilename): Invalid mode '$mode'", PhpError.E_WARNING)
                return PhpValue.PhpBool.FALSE
            }
        }
        val localPath = FileSystemStdlib.resolveLocalPathOrNull(ctx, rawFilename)
            ?: return PhpValue.PhpBool.FALSE
        return try {
            val fd = KNodeFs.openSync(localPath, nodeFlags, 0b110110110)
            val canRead = cleanMode.contains('+') || cleanMode == "r"
            val canWrite = cleanMode != "r"
            val appendOnly = cleanMode.startsWith('a')
            val backend = FileStreamBackend(localPath, mode, fd, appendOnly, canRead, canWrite)
            val res = PhpValue.PhpResource(PhpValue.PhpResource.nextId(), "stream", backend) { backend.close() }
            ctx.activeResources[res.id] = res
            res
        } catch (t: Throwable) {
            if (t is CancellationException || t is Error || t is PhpExitSignal) throw t
            ctx.triggerError("fopen($rawFilename): Failed to open stream: ${t.message}", PhpError.E_WARNING)
            PhpValue.PhpBool.FALSE
        }
    }

    private fun writeStreamImpl(ctx: PhpContext, streamVal: PhpValue?, dataVal: PhpValue?, lengthVal: PhpValue?): PhpValue {
        val res = streamVal as? PhpValue.PhpResource ?: return PhpValue.PhpBool.FALSE
        val backend = res.payload as? StreamBackend ?: return PhpValue.PhpBool.FALSE
        if (!res.isOpen) return PhpValue.PhpBool.FALSE
        val raw = when (dataVal) {
            null, PhpValue.PhpNull -> ByteArray(0)
            is PhpValue.PhpString -> dataVal.asBytes()
            else -> dataVal.toPhpString(ctx).encodeToByteArray()
        }
        val maxLen = lengthVal?.takeIf { it !is PhpValue.PhpNull }?.toPhpInt()?.toInt()
        val slice = if (maxLen != null && maxLen >= 0 && maxLen < raw.size) raw.copyOf(maxLen) else raw
        return PhpValue.PhpInt(backend.write(slice).toLong())
    }
}

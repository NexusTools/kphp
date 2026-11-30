package com.nexustools.kphp.runtime

/**
 * Root PHP `Throwable` runtime hierarchy supporting lazy virtualized PHP stack traces,
 * error codes, source file/line metadata, and previous-exception chaining.
 */
open class PhpThrowable(
    message: String = "",
    val phpCode: Long = 0L,
    val phpFile: String = "",
    val phpLine: Int = 0,
    phpTrace: List<PhpStackFrame> = emptyList(),
    val previous: PhpThrowable? = null,
    val traceSnapshot: PhpTraceSnapshot? = null
) : kotlin.RuntimeException(message, previous) {
    private var materializedTrace: List<PhpStackFrame>? =
        if (phpTrace.isNotEmpty() || traceSnapshot == null) phpTrace else null

    val phpTrace: List<PhpStackFrame>
        get() {
            materializedTrace?.let { return it }
            val frames = traceSnapshot?.materializeFrames() ?: emptyList()
            materializedTrace = frames
            return frames
        }

    open val phpClassName: String
        get() = "Throwable"

    fun getPhpMessage(): String = message ?: ""

    fun getPhpTraceAsString(): String = virtualizeStack(
        className = phpClassName,
        message = getPhpMessage(),
        phpFile = phpFile,
        phpLine = phpLine,
        phpTrace = phpTrace
    )

    fun toPhpTraceArray(): PhpValue.PhpArray {
        val snap = traceSnapshot
        if (snap != null && materializedTrace == null) {
            return snap.toPhpArray()
        }
        val frames = phpTrace
        val out = PhpValue.PhpArray(frames.size)
        for ((idx, frame) in frames.withIndex()) {
            val entry = PhpValue.PhpArray(6)
            entry[PhpValue.PhpArray.StrKey("file")] = PhpValue.PhpString.fromString(frame.file)
            entry[PhpValue.PhpArray.StrKey("line")] = PhpValue.PhpInt.of(frame.line)
            entry[PhpValue.PhpArray.StrKey("function")] = PhpValue.PhpString.fromString(frame.function)
            if (frame.className != null) {
                entry[PhpValue.PhpArray.StrKey("class")] = PhpValue.PhpString.fromString(frame.className)
            }
            if (frame.type != null) {
                entry[PhpValue.PhpArray.StrKey("type")] = PhpValue.PhpString.fromString(frame.type)
            }
            if (frame.args.isNotEmpty()) {
                val argsArr = PhpValue.PhpArray(frame.args.size)
                for (arg in frame.args) {
                    argsArr.append(arg)
                }
                entry[PhpValue.PhpArray.StrKey("args")] = argsArr
            }
            out[PhpValue.PhpArray.IntKey(idx.toLong())] = entry
        }
        return out
    }

    override fun toString(): String = getPhpTraceAsString()

    companion object {
        fun virtualizeStack(
            className: String,
            message: String,
            phpFile: String = "",
            phpLine: Int = 0,
            phpTrace: List<PhpStackFrame> = emptyList()
        ): String {
            val header = if (message.isNotEmpty()) "$className: $message" else className
            val locationSuffix = if (phpFile.isNotEmpty()) " in $phpFile:$phpLine" else ""
            val frames = buildString {
                if (phpTrace.isNotEmpty()) {
                    phpTrace.forEachIndexed { idx, frame ->
                        if (idx > 0) append('\n')
                        append(frame.formatLine(idx))
                    }
                    append("\n#")
                    append(phpTrace.size)
                    append(" {main}")
                } else {
                    val fileLabel = phpFile.ifEmpty { "[internal function]" }
                    append("#0 ")
                    append(fileLabel)
                    if (phpFile.isNotEmpty()) {
                        append('(')
                        append(phpLine)
                        append(')')
                    }
                    append(": {main}()")
                }
            }
            return "$header$locationSuffix\nStack trace:\n$frames"
        }

        fun wrapHostThrowable(error: Throwable, file: String = "", line: Int = 0, trace: List<PhpStackFrame> = emptyList()): PhpThrowable {
            if (error is PhpThrowable) return error
            val msg = error.message ?: error::class.simpleName ?: "Unknown error"
            return PhpFatalError(
                message = msg,
                phpCode = 0L,
                phpFile = file,
                phpLine = line,
                phpTrace = trace
            )
        }
    }
}

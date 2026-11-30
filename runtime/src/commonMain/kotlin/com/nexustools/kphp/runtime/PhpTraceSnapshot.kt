package com.nexustools.kphp.runtime

/**
 * Lightweight, lazy call-stack snapshot captured from [PhpContext]'s primitive frame arrays.
 * Formatted `OriginalNs\OriginalClass::originalMethod` strings and [PhpStackFrame] lists are
 * materialized on demand only when `debug_backtrace()`, `getTrace()`, or `getTraceAsString()`
 * is invoked.
 */
class PhpTraceSnapshot(
    val frameMeta: Array<PhpFrameMetadata?>,
    val frameLines: IntArray,
    val frameArgs: Array<Array<Any?>?>?,
    val frameReceivers: Array<PhpValue.PhpObject?>?,
    val depth: Int,
    private val frameFiles: Array<String?>? = null
) {
    private var cachedFrames: List<PhpStackFrame>? = null

    val isMaterialized: Boolean
        get() = cachedFrames != null

    fun isEmpty(): Boolean = depth <= 0

    fun materializeFrames(): List<PhpStackFrame> {
        cachedFrames?.let { return it }
        if (depth <= 0) {
            cachedFrames = emptyList()
            return emptyList()
        }
        val list = ArrayList<PhpStackFrame>(depth)
        for (i in 0 until depth) {
            val meta = frameMeta[i]
            val line = frameLines[i]
            val rawArgs = frameArgs?.get(i)
            val argsList = if (rawArgs == null || rawArgs.isEmpty()) {
                emptyList()
            } else {
                List(rawArgs.size) { idx ->
                    when (val a = rawArgs[idx]) {
                        is PhpValue -> a
                        is PhpReference -> a.get()
                        else -> PhpValue.fromAny(a)
                    }
                }
            }
            val file = frameFiles?.get(i)?.takeIf { it.isNotEmpty() } ?: meta?.filePath ?: ""
            val className = meta?.displayClassName()?.takeIf { it.isNotEmpty() }
            val fnName = meta?.displayFunctionName()?.ifEmpty { "{main}" } ?: "{main}"
            val callKind = if (className != null) meta?.callKind else null
            val receiver = frameReceivers?.get(i)
            list.add(
                PhpStackFrame(
                    file = file,
                    line = line,
                    function = fnName,
                    className = className,
                    type = callKind,
                    args = argsList,
                    targetObject = receiver
                )
            )
        }
        cachedFrames = list
        return list
    }

    fun toPhpArray(): PhpValue.PhpArray {
        val frames = materializeFrames()
        val out = PhpValue.PhpArray(frames.size)
        for (idx in frames.indices) {
            val frame = frames[idx]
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
            if (frame.targetObject != null) {
                entry[PhpValue.PhpArray.StrKey("object")] = frame.targetObject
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

    fun formatTraceAsString(
        className: String,
        message: String,
        phpFile: String = "",
        phpLine: Int = 0
    ): String = PhpThrowable.virtualizeStack(
        className = className,
        message = message,
        phpFile = phpFile,
        phpLine = phpLine,
        phpTrace = materializeFrames()
    )

    companion object {
        val EMPTY: PhpTraceSnapshot = PhpTraceSnapshot(emptyArray(), IntArray(0), null, null, 0)
    }
}

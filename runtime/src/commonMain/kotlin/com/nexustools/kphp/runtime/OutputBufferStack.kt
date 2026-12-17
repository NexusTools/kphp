package com.nexustools.kphp.runtime

/**
 * Nested PHP output buffer stack supporting `ob_start`, `ob_get_clean`, `ob_get_contents`,
 * `ob_flush`, `ob_end_clean`, `ob_clean`, pre-encoded byte writes, O(1) incremental
 * `byteLength` tracking, and optional output-filter callbacks.
 */
class OutputBufferStack {
    private class BufferLayer(
        val name: String,
        val callback: PhpValue? = null,
        val chunkSize: Int = 0
    ) {
        var bytes: ByteArray = ByteArray(256)
        var byteLength: Int = 0

        fun appendBytes(data: ByteArray) {
            if (data.isEmpty()) return
            ensureCapacity(byteLength + data.size)
            data.copyInto(bytes, byteLength)
            byteLength += data.size
        }

        fun appendUtf8(text: String) {
            if (text.isEmpty()) return
            val len = text.length
            var asciiOnly = true
            for (i in 0 until len) {
                if (text[i].code >= 0x80) {
                    asciiOnly = false
                    break
                }
            }
            if (asciiOnly) {
                ensureCapacity(byteLength + len)
                var pos = byteLength
                for (i in 0 until len) {
                    bytes[pos++] = text[i].code.toByte()
                }
                byteLength = pos
            } else {
                appendBytes(text.encodeToByteArray())
            }
        }

        fun drainString(): String {
            if (byteLength == 0) return ""
            val s = bytes.decodeToString(0, byteLength)
            byteLength = 0
            return s
        }

        fun peekString(): String =
            if (byteLength == 0) "" else bytes.decodeToString(0, byteLength)

        fun clear() {
            byteLength = 0
        }

        private fun ensureCapacity(required: Int) {
            if (required <= bytes.size) return
            bytes = bytes.copyOf(maxOf(required, bytes.size * 2))
        }
    }

    private val stack = mutableListOf<BufferLayer>()
    var implicitFlush: Boolean = false

    fun start(callback: PhpValue? = null, chunkSize: Int = 0, name: String = "default output handler"): Boolean {
        val handlerName = when (callback) {
            is PhpValue.PhpString -> callback.asUtf8String().ifEmpty { name }
            is PhpValue.PhpClosure -> callback.name ?: "Closure"
            else -> name
        }
        stack.add(BufferLayer(name = handlerName, callback = callback, chunkSize = chunkSize))
        return true
    }

    fun write(data: String, ctx: PhpContext? = null) {
        if (stack.isEmpty() || data.isEmpty()) return
        val top = stack.last()
        top.appendUtf8(data)
        flushChunkIfNeeded(top, ctx)
    }

    fun writeBytes(data: ByteArray, ctx: PhpContext? = null) {
        if (stack.isEmpty() || data.isEmpty()) return
        val top = stack.last()
        top.appendBytes(data)
        flushChunkIfNeeded(top, ctx)
    }

    private fun flushChunkIfNeeded(top: BufferLayer, ctx: PhpContext?) {
        if (top.chunkSize > 0 && top.byteLength >= top.chunkSize && ctx != null) {
            val chunk = top.drainString()
            val transformed = applyCallback(ctx, top.callback, chunk, PHP_OUTPUT_HANDLER_WRITE)
            emitBelowTop(ctx, transformed)
        }
    }

    fun getClean(ctx: PhpContext? = null): String? {
        if (stack.isEmpty()) return null
        val layer = stack.removeAt(stack.lastIndex)
        return applyCallback(ctx, layer.callback, layer.peekString(), PHP_OUTPUT_HANDLER_FINAL)
    }

    fun getContents(): String? =
        if (stack.isEmpty()) null else stack.last().peekString()

    fun getLength(): Int? =
        if (stack.isEmpty()) null else stack.last().byteLength

    fun getFlush(ctx: PhpContext?): String? {
        if (stack.isEmpty()) return null
        val layer = stack.removeAt(stack.lastIndex)
        val transformed = applyCallback(ctx, layer.callback, layer.peekString(), PHP_OUTPUT_HANDLER_FINAL)
        emitToParentOrStdout(ctx, transformed)
        return transformed
    }

    fun flush(ctx: PhpContext?): Boolean {
        if (stack.isEmpty()) return false
        val layer = stack.last()
        val content = layer.drainString()
        val transformed = applyCallback(ctx, layer.callback, content, PHP_OUTPUT_HANDLER_FLUSH)
        emitBelowTop(ctx, transformed)
        return true
    }

    fun endFlush(ctx: PhpContext?): Boolean {
        if (stack.isEmpty()) return false
        val layer = stack.removeAt(stack.lastIndex)
        val transformed = applyCallback(ctx, layer.callback, layer.peekString(), PHP_OUTPUT_HANDLER_FINAL)
        emitToParentOrStdout(ctx, transformed)
        return true
    }

    fun endClean(ctx: PhpContext? = null): Boolean {
        if (stack.isEmpty()) return false
        val layer = stack.removeAt(stack.lastIndex)
        applyCallback(ctx, layer.callback, layer.peekString(), PHP_OUTPUT_HANDLER_CLEAN)
        return true
    }

    fun clean(ctx: PhpContext? = null): Boolean {
        if (stack.isEmpty()) return false
        val layer = stack.last()
        val old = layer.drainString()
        applyCallback(ctx, layer.callback, old, PHP_OUTPUT_HANDLER_CLEAN)
        return true
    }

    fun flushAll(ctx: PhpContext) {
        while (stack.isNotEmpty()) {
            endFlush(ctx)
        }
    }

    fun getLevel(): Int = stack.size

    fun isActive(): Boolean = stack.isNotEmpty()

    fun listHandlers(): List<String> = stack.map { it.name }

    fun getStatus(fullStatus: Boolean = false): PhpValue {
        if (!fullStatus) {
            if (stack.isEmpty()) return PhpValue.PhpArray()
            val top = stack.last()
            return buildStatusEntry(top, stack.lastIndex)
        }
        val arr = PhpValue.PhpArray(stack.size)
        stack.forEachIndexed { idx, layer ->
            arr.append(buildStatusEntry(layer, idx))
        }
        return arr
    }

    private fun buildStatusEntry(layer: BufferLayer, level: Int): PhpValue.PhpArray =
        PhpValue.PhpArray.assocOf(
            "name" to PhpValue.PhpString.fromString(layer.name),
            "type" to if (layer.callback == null) PhpValue.PhpInt.ZERO else PhpValue.PhpInt.ONE,
            "flags" to PhpValue.PhpInt.of(112L),
            "level" to PhpValue.PhpInt.of(level),
            "chunk_size" to PhpValue.PhpInt.of(layer.chunkSize),
            "buffer_size" to PhpValue.PhpInt.of(maxOf(16384L, layer.byteLength.toLong())),
            "buffer_used" to PhpValue.PhpInt.of(layer.byteLength.toLong())
        )

    private fun emitBelowTop(ctx: PhpContext?, content: String) {
        if (stack.size > 1) {
            stack[stack.size - 2].appendUtf8(content)
        } else if (ctx != null) {
            if (content.isNotEmpty()) ctx.flushHeaders()
            ctx.writeStdout(content)
        }
    }

    private fun emitToParentOrStdout(ctx: PhpContext?, content: String) {
        if (stack.isNotEmpty()) {
            stack.last().appendUtf8(content)
        } else if (ctx != null) {
            if (content.isNotEmpty()) ctx.flushHeaders()
            ctx.writeStdout(content)
        }
    }

    private fun applyCallback(ctx: PhpContext?, callback: PhpValue?, content: String, phase: Int): String {
        if (callback == null || callback is PhpValue.PhpNull || ctx == null) return content
        val res = ctx.callCallable(
            callback,
            listOf(
                PhpLiteralCell(PhpValue.PhpString.fromString(content)),
                PhpLiteralCell(PhpValue.PhpInt.of(phase))
            )
        )
        return if (res is PhpValue.PhpBool && !res.value) content else res.toPhpString(ctx)
    }

    companion object {
        const val PHP_OUTPUT_HANDLER_START: Int = 1
        const val PHP_OUTPUT_HANDLER_WRITE: Int = 0
        const val PHP_OUTPUT_HANDLER_FLUSH: Int = 4
        const val PHP_OUTPUT_HANDLER_CLEAN: Int = 2
        const val PHP_OUTPUT_HANDLER_FINAL: Int = 8
    }
}

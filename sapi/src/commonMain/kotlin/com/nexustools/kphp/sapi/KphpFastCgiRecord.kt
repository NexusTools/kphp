package com.nexustools.kphp.sapi

import com.nexustools.knode.buffer.KNodeBuffer

/**
 * FastCGI 1.0 protocol record constants, binary framing codec, and name-value pair serializer.
 */
data class KphpFastCgiRecord(
    val version: Int,
    val type: Int,
    val requestId: Int,
    val content: ByteArray
) {
    override fun equals(other: Any?): Boolean {
        if (this === other) return true
        if (other !is KphpFastCgiRecord) return false
        return version == other.version &&
            type == other.type &&
            requestId == other.requestId &&
            content.contentEquals(other.content)
    }

    override fun hashCode(): Int {
        var result = version
        result = 31 * result + type
        result = 31 * result + requestId
        result = 31 * result + content.contentHashCode()
        return result
    }

    data class DecodedFrame(
        val record: KphpFastCgiRecord,
        val totalBytesConsumed: Int
    )

    companion object {
        const val VERSION_1: Int = 1
        const val HEADER_LENGTH: Int = 8

        const val FCGI_BEGIN_REQUEST: Int = 1
        const val FCGI_ABORT_REQUEST: Int = 2
        const val FCGI_END_REQUEST: Int = 3
        const val FCGI_PARAMS: Int = 4
        const val FCGI_STDIN: Int = 5
        const val FCGI_STDOUT: Int = 6
        const val FCGI_STDERR: Int = 7
        const val FCGI_DATA: Int = 8
        const val FCGI_GET_VALUES: Int = 9
        const val FCGI_GET_VALUES_RESULT: Int = 10
        const val FCGI_UNKNOWN_TYPE: Int = 11

        const val FCGI_RESPONDER: Int = 1
        const val FCGI_AUTHORIZER: Int = 2
        const val FCGI_FILTER: Int = 3

        const val FCGI_KEEP_CONN: Int = 1

        const val FCGI_REQUEST_COMPLETE: Int = 0
        const val FCGI_CANT_MPX_CONN: Int = 1
        const val FCGI_OVERLOADED: Int = 2
        const val FCGI_UNKNOWN_ROLE: Int = 3

        const val MAX_CONTENT_LENGTH: Int = 65535

        fun encodeRecord(type: Int, requestId: Int, content: ByteArray = ByteArray(0)): ByteArray {
            require(content.size <= MAX_CONTENT_LENGTH) { "FastCGI record content exceeds 65535 bytes: ${content.size}" }
            val contentLength = content.size
            val paddingLength = (8 - (contentLength and 7)) and 7
            val out = ByteArray(HEADER_LENGTH + contentLength + paddingLength)
            out[0] = VERSION_1.toByte()
            out[1] = (type and 0xFF).toByte()
            out[2] = ((requestId ushr 8) and 0xFF).toByte()
            out[3] = (requestId and 0xFF).toByte()
            out[4] = ((contentLength ushr 8) and 0xFF).toByte()
            out[5] = (contentLength and 0xFF).toByte()
            out[6] = (paddingLength and 0xFF).toByte()
            out[7] = 0
            if (contentLength > 0) {
                content.copyInto(out, destinationOffset = HEADER_LENGTH)
            }
            return out
        }

        fun encodeChunkedStream(type: Int, requestId: Int, data: ByteArray): List<ByteArray> {
            val frames = mutableListOf<ByteArray>()
            var pos = 0
            while (pos < data.size) {
                val end = minOf(pos + MAX_CONTENT_LENGTH, data.size)
                frames.add(encodeRecord(type, requestId, data.copyOfRange(pos, end)))
                pos = end
            }
            return frames
        }

        fun tryDecode(buffer: ByteArray, offset: Int = 0, limit: Int = buffer.size): DecodedFrame? {
            if (limit - offset < HEADER_LENGTH) return null
            val version = buffer[offset].toInt() and 0xFF
            val type = buffer[offset + 1].toInt() and 0xFF
            val requestId = ((buffer[offset + 2].toInt() and 0xFF) shl 8) or (buffer[offset + 3].toInt() and 0xFF)
            val contentLength = ((buffer[offset + 4].toInt() and 0xFF) shl 8) or (buffer[offset + 5].toInt() and 0xFF)
            val paddingLength = buffer[offset + 6].toInt() and 0xFF
            val totalLen = HEADER_LENGTH + contentLength + paddingLength
            if (limit - offset < totalLen) return null
            val content = if (contentLength == 0) {
                ByteArray(0)
            } else {
                buffer.copyOfRange(offset + HEADER_LENGTH, offset + HEADER_LENGTH + contentLength)
            }
            return DecodedFrame(
                record = KphpFastCgiRecord(
                    version = version,
                    type = type,
                    requestId = requestId,
                    content = content
                ),
                totalBytesConsumed = totalLen
            )
        }

        fun encodeBeginRequest(role: Int = FCGI_RESPONDER, keepConnection: Boolean = false): ByteArray {
            val body = ByteArray(8)
            body[0] = ((role ushr 8) and 0xFF).toByte()
            body[1] = (role and 0xFF).toByte()
            body[2] = (if (keepConnection) FCGI_KEEP_CONN else 0).toByte()
            return body
        }

        fun encodeEndRequest(appStatus: Int, protocolStatus: Int = FCGI_REQUEST_COMPLETE): ByteArray {
            val body = ByteArray(8)
            body[0] = ((appStatus ushr 24) and 0xFF).toByte()
            body[1] = ((appStatus ushr 16) and 0xFF).toByte()
            body[2] = ((appStatus ushr 8) and 0xFF).toByte()
            body[3] = (appStatus and 0xFF).toByte()
            body[4] = (protocolStatus and 0xFF).toByte()
            return body
        }

        fun decodeNameValuePairs(bytes: ByteArray): LinkedHashMap<String, String> {
            val map = LinkedHashMap<String, String>()
            var pos = 0
            while (pos < bytes.size) {
                val (nameLen, afterNameLen) = readLength(bytes, pos) ?: break
                val (valLen, afterValLen) = readLength(bytes, afterNameLen) ?: break
                if (afterValLen + nameLen + valLen > bytes.size) break
                val name = bytes.decodeToString(afterValLen, afterValLen + nameLen)
                val valueStart = afterValLen + nameLen
                val value = bytes.decodeToString(valueStart, valueStart + valLen)
                map[name] = value
                pos = valueStart + valLen
            }
            return map
        }

        fun encodeNameValuePairs(params: Map<String, String>): ByteArray {
            if (params.isEmpty()) return ByteArray(0)
            var buf = ByteArray(maxOf(64, params.size * 32))
            var pos = 0
            fun ensure(extra: Int) {
                val needed = pos + extra
                if (needed <= buf.size) return
                buf = buf.copyOf(maxOf(needed, buf.size * 2))
            }
            fun writeLen(len: Int) {
                if (len < 128) {
                    ensure(1)
                    buf[pos++] = len.toByte()
                } else {
                    ensure(4)
                    buf[pos++] = (((len ushr 24) and 0x7F) or 0x80).toByte()
                    buf[pos++] = ((len ushr 16) and 0xFF).toByte()
                    buf[pos++] = ((len ushr 8) and 0xFF).toByte()
                    buf[pos++] = (len and 0xFF).toByte()
                }
            }
            for ((k, v) in params) {
                val kb = k.encodeToByteArray()
                val vb = v.encodeToByteArray()
                writeLen(kb.size)
                writeLen(vb.size)
                ensure(kb.size + vb.size)
                kb.copyInto(buf, destinationOffset = pos)
                pos += kb.size
                vb.copyInto(buf, destinationOffset = pos)
                pos += vb.size
            }
            return buf.copyOf(pos)
        }

        private fun readLength(bytes: ByteArray, pos: Int): Pair<Int, Int>? {
            if (pos >= bytes.size) return null
            val b0 = bytes[pos].toInt() and 0xFF
            return if ((b0 and 0x80) == 0) {
                b0 to (pos + 1)
            } else {
                if (pos + 4 > bytes.size) return null
                val len = ((b0 and 0x7F) shl 24) or
                    ((bytes[pos + 1].toInt() and 0xFF) shl 16) or
                    ((bytes[pos + 2].toInt() and 0xFF) shl 8) or
                    (bytes[pos + 3].toInt() and 0xFF)
                len to (pos + 4)
            }
        }

        fun combineBuffers(chunks: List<KNodeBuffer>): ByteArray {
            var total = 0
            for (c in chunks) total += c.length
            val out = ByteArray(total)
            var offset = 0
            for (c in chunks) {
                val arr = c.toByteArray()
                arr.copyInto(out, destinationOffset = offset)
                offset += arr.size
            }
            return out
        }
    }
}

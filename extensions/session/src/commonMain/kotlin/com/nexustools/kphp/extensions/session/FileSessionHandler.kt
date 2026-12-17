package com.nexustools.kphp.extensions.session

import com.nexustools.knode.buffer.KNodeBuffer
import com.nexustools.knode.model.KNodeFsMkdirOptions
import com.nexustools.knode.modules.fs.KNodeFs
import com.nexustools.knode.modules.os.KNodeOs
import com.nexustools.knode.modules.path.KNodePath
import com.nexustools.kphp.runtime.PhpExitSignal
import kotlin.coroutines.cancellation.CancellationException

/**
 * File-based PHP session storage handler backed by `KNodeFs`, `KNodePath`, and `KNodeOs`.
 */
class FileSessionHandler(
    private var savePath: String = KNodeOs.tmpdir(),
    private var sessionName: String = "PHPSESSID"
) {
    fun open(path: String, name: String): Boolean {
        savePath = path.ifBlank { KNodeOs.tmpdir() }
        sessionName = name.ifBlank { "PHPSESSID" }
        return try {
            if (!KNodeFs.existsSync(savePath)) {
                KNodeFs.mkdirSync(savePath, KNodeFsMkdirOptions(recursive = true))
            }
            true
        } catch (t: Throwable) {
            if (t is CancellationException || t is Error || t is PhpExitSignal) throw t
            false
        }
    }

    fun close(): Boolean = true

    fun exists(id: String): Boolean {
        val file = requireValidSessionFilePath(id) ?: return false
        return try {
            KNodeFs.existsSync(file)
        } catch (t: Throwable) {
            if (t is CancellationException || t is Error || t is PhpExitSignal) throw t
            false
        }
    }

    fun readBytes(id: String): ByteArray {
        val file = requireValidSessionFilePath(id) ?: return ByteArray(0)
        return try {
            if (!KNodeFs.existsSync(file)) ByteArray(0)
            else KNodeFs.readFileSync(file).toByteArray()
        } catch (t: Throwable) {
            if (t is CancellationException || t is Error || t is PhpExitSignal) throw t
            ByteArray(0)
        }
    }

    fun read(id: String): String = readBytes(id).decodeToString()

    fun writeBytes(id: String, data: ByteArray): Boolean {
        val file = requireValidSessionFilePath(id) ?: return false
        return try {
            if (!KNodeFs.existsSync(savePath)) {
                KNodeFs.mkdirSync(savePath, KNodeFsMkdirOptions(recursive = true))
            }
            KNodeFs.writeFileSync(file, KNodeBuffer.wrap(data), 0b110000000)
            true
        } catch (t: Throwable) {
            if (t is CancellationException || t is Error || t is PhpExitSignal) throw t
            false
        }
    }

    fun write(id: String, data: String): Boolean = writeBytes(id, data.encodeToByteArray())

    fun destroy(id: String): Boolean {
        val file = requireValidSessionFilePath(id) ?: return false
        return try {
            if (KNodeFs.existsSync(file)) {
                KNodeFs.unlinkSync(file)
            }
            true
        } catch (t: Throwable) {
            if (t is CancellationException || t is Error || t is PhpExitSignal) throw t
            false
        }
    }

    fun gc(maxLifetimeSeconds: Long): Long {
        if (!KNodeFs.existsSync(savePath)) return 0L
        val nowMs = com.nexustools.knode.loop.KNodeEventLoop.current().hook.currentTimeMillis()
        val cutoffMs = nowMs - maxLifetimeSeconds * 1000L
        var removed = 0L
        try {
            val entries = KNodeFs.readdirSync(savePath)
            for (name in entries) {
                if (!name.startsWith("sess_")) continue
                val full = KNodePath.join(savePath, name)
                try {
                    val stat = KNodeFs.statSync(full)
                    if (stat.isFile && stat.mtimeMs.toLong() < cutoffMs) {
                        KNodeFs.unlinkSync(full)
                        removed++
                    }
                } catch (t: Throwable) {
                    if (t is CancellationException || t is Error || t is PhpExitSignal) throw t
                }
            }
        } catch (t: Throwable) {
            if (t is CancellationException || t is Error || t is PhpExitSignal) throw t
        }
        return removed
    }

    private fun requireValidSessionFilePath(id: String): String? {
        if (!isValidSessionId(id)) return null
        return KNodePath.join(savePath, "sess_$id")
    }

    companion object {
        fun isValidSessionId(id: String): Boolean =
            id.isNotEmpty() && id.length <= 128 && id.all {
                it in 'a'..'z' || it in 'A'..'Z' || it in '0'..'9' || it == '-' || it == ','
            }
    }
}

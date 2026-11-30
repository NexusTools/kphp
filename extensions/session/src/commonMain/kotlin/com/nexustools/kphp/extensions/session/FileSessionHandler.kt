package com.nexustools.kphp.extensions.session

import com.nexustools.knode.buffer.KNodeBuffer
import com.nexustools.knode.model.KNodeFsMkdirOptions
import com.nexustools.knode.modules.fs.KNodeFs
import com.nexustools.knode.modules.os.KNodeOs
import com.nexustools.knode.modules.path.KNodePath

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
        try {
            if (!KNodeFs.existsSync(savePath)) {
                KNodeFs.mkdirSync(savePath, KNodeFsMkdirOptions(recursive = true))
            }
            return true
        } catch (_: Throwable) {
            return false
        }
    }

    fun close(): Boolean = true

    fun read(id: String): String {
        val file = sessionFilePath(id)
        return try {
            if (!KNodeFs.existsSync(file)) ""
            else KNodeFs.readFileSync(file).toByteArray().decodeToString()
        } catch (_: Throwable) {
            ""
        }
    }

    fun write(id: String, data: String): Boolean {
        val file = sessionFilePath(id)
        return try {
            if (!KNodeFs.existsSync(savePath)) {
                KNodeFs.mkdirSync(savePath, KNodeFsMkdirOptions(recursive = true))
            }
            KNodeFs.writeFileSync(file, KNodeBuffer.from(data.encodeToByteArray()), 0b110000000)
            true
        } catch (_: Throwable) {
            false
        }
    }

    fun destroy(id: String): Boolean {
        val file = sessionFilePath(id)
        return try {
            if (KNodeFs.existsSync(file)) {
                KNodeFs.unlinkSync(file)
            }
            true
        } catch (_: Throwable) {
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
                } catch (_: Throwable) {
                }
            }
        } catch (_: Throwable) {
        }
        return removed
    }

    private fun sessionFilePath(id: String): String {
        val safeId = id.filter { it in 'a'..'z' || it in 'A'..'Z' || it in '0'..'9' || it == '-' || it == ',' }
        return KNodePath.join(savePath, "sess_$safeId")
    }
}

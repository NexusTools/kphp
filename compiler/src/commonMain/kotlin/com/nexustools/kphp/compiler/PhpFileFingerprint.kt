package com.nexustools.kphp.compiler

import com.nexustools.knode.buffer.KNodeBufferEncoding
import com.nexustools.knode.modules.fs.KNodeFs
import com.nexustools.kphp.optimizer.PhpCompileTimeCrypto
import com.nexustools.kphp.optimizer.PhpFileLoader

/**
 * Immutable content & metadata fingerprint `(canonicalPath, mtimeMs, byteLength, contentSha256)`
 * used by [PhpPerFileIrCache] and [PhpWholeProgramCache] to avoid re-reading, re-parsing, and
 * re-optimizing unchanged PHP files while catching any transitive include modification.
 */
data class PhpFileFingerprint(
    val canonicalPath: String,
    val mtimeMs: Long,
    val byteLength: Long,
    val contentSha256: String
) {
    fun matchesStatOnly(diskMtimeMs: Long, diskByteLength: Long): Boolean =
        mtimeMs >= 0L && mtimeMs == diskMtimeMs && byteLength == diskByteLength

    fun matchesContent(other: PhpFileFingerprint): Boolean =
        byteLength == other.byteLength && contentSha256 == other.contentSha256

    companion object {
        fun fromBytes(
            canonicalPath: String,
            mtimeMs: Long,
            bytes: ByteArray
        ): PhpFileFingerprint = PhpFileFingerprint(
            canonicalPath = PhpFileLoader.canonicalizePath(canonicalPath),
            mtimeMs = mtimeMs,
            byteLength = bytes.size.toLong(),
            contentSha256 = PhpCompileTimeCrypto.toHex(PhpCompileTimeCrypto.sha256Bytes(bytes))
        )

        fun fromText(
            canonicalPath: String,
            mtimeMs: Long,
            source: String
        ): PhpFileFingerprint = fromBytes(
            canonicalPath = canonicalPath,
            mtimeMs = mtimeMs,
            bytes = source.encodeToByteArray()
        )

        fun statDisk(path: String): Pair<Long, Long>? {
            val canonical = PhpFileLoader.canonicalizePath(path)
            if (!KNodeFs.existsSync(canonical)) return null
            val st = KNodeFs.statSync(canonical)
            if (!st.isFile) return null
            return st.mtimeMs.toLong() to st.size
        }

        fun readFromDisk(path: String): Pair<PhpFileFingerprint, String>? {
            val canonical = PhpFileLoader.canonicalizePath(path)
            if (!KNodeFs.existsSync(canonical)) return null
            val st = KNodeFs.statSync(canonical)
            if (!st.isFile) return null
            val text = KNodeFs.readTextFileSync(canonical, KNodeBufferEncoding.UTF8)
            val fp = fromText(canonical, st.mtimeMs.toLong(), text)
            return fp to text
        }
    }
}

package dev.celldroid.core.crypto

import dev.celldroid.core.io.FileByteSource
import dev.celldroid.core.io.SeekableByteSource
import dev.celldroid.core.service.CancellationToken
import dev.celldroid.core.service.DirectBufferPool
import dev.celldroid.core.service.PkgRuntimeMemory
import dev.celldroid.core.service.StageExecutor
import dev.celldroid.core.service.TaskProgress
import dev.celldroid.core.service.TaskProgressListener
import dev.celldroid.core.service.TaskStage
import java.io.File
import java.io.IOException
import java.io.InputStream
import java.security.MessageDigest
import java.util.concurrent.ExecutionException
import java.util.concurrent.Future

data class FileDigestResult(
    val sha256Hex: String,
    val sha1Hex: String,
    val md5Hex: String,
    val bytesHashed: Long,
    val elapsedMs: Long,
)

data class HashComparisonResult(
    val matched: Boolean,
    val algorithm: String,
    val expectedNormalized: String,
    val actualHex: String,
)

/**
 * Cálculo em streaming de `SHA-256`, `SHA-1` e `MD5` em passagem única, aproveitando
 * o fluxo nativo SHA-1 do [PkgCryptoEngine] quando fornecido.
 */
object FileHashCalculator {
    private const val PARALLEL_THRESHOLD_BYTES = 256L * 1024
    private const val HEX_DIGITS = "0123456789abcdef"

    private fun selectChunkBytes(total: Long): Int {
        val cap = when {
            DirectBufferPool.maxPooledBytes <= 8L * 1024 * 1024 -> 1 * 1024 * 1024
            DirectBufferPool.maxPooledBytes <= 16L * 1024 * 1024 -> 2 * 1024 * 1024
            else -> 4 * 1024 * 1024
        }
        return minOf(cap.toLong(), maxOf(1L, total)).toInt()
    }

    private fun unwrapFuture(future: Future<*>) {
        try {
            future.get()
        } catch (e: ExecutionException) {
            throw e.cause ?: e
        }
    }

    fun compute(
        file: File,
        engine: PkgCryptoEngine? = null,
        cancellation: CancellationToken = CancellationToken.NONE,
        listener: TaskProgressListener? = null,
        maxThreads: Int = 2,
    ): FileDigestResult {
        if (!file.isFile) throw IOException("Arquivo não encontrado para hash: ${file.name}")
        return FileByteSource(file).use { source ->
            compute(source, engine, cancellation, listener, file.name, maxThreads)
        }
    }

    fun compute(
        source: SeekableByteSource,
        engine: PkgCryptoEngine? = null,
        cancellation: CancellationToken = CancellationToken.NONE,
        listener: TaskProgressListener? = null,
        itemName: String = "arquivo",
        maxThreads: Int = 2,
    ): FileDigestResult {
        val started = System.nanoTime()
        val sha256 = engine?.newStreamingSha256() ?: JvmStreamingSha256()
        val sha1 = engine?.newStreamingSha1() ?: JvmStreamingSha1()
        val md5 = MessageDigest.getInstance("MD5")

        val total = source.size
        var pos = 0L
        listener?.onProgress(TaskProgress(TaskStage.VERIFYING, 0L, total, itemName))
        if (total > 0L) {
            val useParallel = maxThreads > 1 &&
                !PkgRuntimeMemory.isConstrainedMemoryBudget() &&
                Runtime.getRuntime().availableProcessors() >= 4 &&
                total >= PARALLEL_THRESHOLD_BYTES
            val chunkSize = selectChunkBytes(total)
            val direct = DirectBufferPool.acquire(chunkSize)
            val executor = if (useParallel) StageExecutor("file-hash", 2) else null
            try {
                while (pos < total) {
                    cancellation.throwIfCancelled()
                    val want = minOf(chunkSize.toLong(), total - pos).toInt()
                    direct.clear()
                    direct.limit(want)
                    source.readFullyDirectAt(pos, direct, want)
                    direct.flip()
                    val s0 = direct.duplicate()
                    if (executor != null && want >= 64 * 1024) {
                        val s1 = direct.duplicate()
                        val s2 = direct.duplicate()
                        val f1 = executor.submit { sha1.updateDirect(s1, want) }
                        val f2 = executor.submit { md5.update(s2) }
                        sha256.updateDirect(s0, want)
                        unwrapFuture(f1)
                        unwrapFuture(f2)
                    } else {
                        sha256.updateDirect(s0, want)
                        sha1.updateDirect(direct.duplicate(), want)
                        md5.update(direct.duplicate())
                    }
                    pos += want.toLong()
                    listener?.onProgress(TaskProgress(TaskStage.VERIFYING, pos, total, itemName))
                }
                cancellation.throwIfCancelled()
            } finally {
                executor?.close()
                DirectBufferPool.release(direct)
            }
        }
        cancellation.throwIfCancelled()
        val sha256Bytes = sha256.doFinal()
        val sha1Bytes = sha1.doFinal()
        val elapsedMs = ((System.nanoTime() - started) / 1_000_000L).coerceAtLeast(1L)
        return FileDigestResult(
            sha256Hex = toHexLower(sha256Bytes),
            sha1Hex = toHexLower(sha1Bytes),
            md5Hex = toHexLower(md5.digest()),
            bytesHashed = pos,
            elapsedMs = elapsedMs,
        )
    }

    fun computeSha256(
        file: File,
        cancellation: CancellationToken = CancellationToken.NONE,
        listener: TaskProgressListener? = null,
    ): String = computeSha256Internal(file, null, cancellation, listener)

    fun computeSha256(
        file: File,
        engine: PkgCryptoEngine,
        cancellation: CancellationToken = CancellationToken.NONE,
        listener: TaskProgressListener? = null,
    ): String = computeSha256Internal(file, engine, cancellation, listener)

    private fun computeSha256Internal(
        file: File,
        engine: PkgCryptoEngine?,
        cancellation: CancellationToken,
        listener: TaskProgressListener?,
    ): String {
        if (!file.isFile) throw IOException("Arquivo não encontrado para SHA-256: ${file.name}")
        val sha256 = engine?.newStreamingSha256() ?: JvmStreamingSha256()
        FileByteSource(file).use { source ->
            val total = source.size
            listener?.onProgress(TaskProgress(TaskStage.VERIFYING, 0L, total, file.name))
            if (total > 0L) {
                val chunkSize = selectChunkBytes(total)
                val direct = DirectBufferPool.acquire(chunkSize)
                try {
                    var pos = 0L
                    while (pos < total) {
                        cancellation.throwIfCancelled()
                        val want = minOf(chunkSize.toLong(), total - pos).toInt()
                        direct.clear()
                        direct.limit(want)
                        source.readFullyDirectAt(pos, direct, want)
                        direct.flip()
                        sha256.updateDirect(direct, want)
                        pos += want.toLong()
                        listener?.onProgress(TaskProgress(TaskStage.VERIFYING, pos, total, file.name))
                    }
                    cancellation.throwIfCancelled()
                } finally {
                    DirectBufferPool.release(direct)
                }
            }
        }
        return toHexLower(sha256.doFinal())
    }

    fun computeSha256(
        input: InputStream,
        engine: PkgCryptoEngine? = null,
        cancellation: CancellationToken = CancellationToken.NONE,
        onBytes: ((Long) -> Unit)? = null,
    ): String {
        val sha256 = engine?.newStreamingSha256() ?: JvmStreamingSha256()
        val streamBufBytes = if (PkgRuntimeMemory.isConstrainedMemoryBudget()) 128 * 1024 else 512 * 1024
        val buf = ByteArray(streamBufBytes)
        var pos = 0L
        while (true) {
            cancellation.throwIfCancelled()
            val n = input.read(buf)
            if (n < 0) break
            if (n > 0) {
                sha256.update(buf, 0, n)
                pos += n.toLong()
                onBytes?.invoke(pos)
            }
        }
        cancellation.throwIfCancelled()
        return toHexLower(sha256.doFinal())
    }

    fun compareExpectedHash(
        result: FileDigestResult,
        rawExpectedInput: String,
    ): HashComparisonResult? {
        val cleaned = extractNormalizedHex(rawExpectedInput) ?: return null
        val (algorithm, actual) = when (cleaned.length) {
            64 -> "SHA-256" to result.sha256Hex
            40 -> "SHA-1" to result.sha1Hex
            32 -> "MD5" to result.md5Hex
            else -> return null
        }
        return HashComparisonResult(
            matched = actual.equals(cleaned, ignoreCase = true),
            algorithm = algorithm,
            expectedNormalized = cleaned,
            actualHex = actual,
        )
    }

    private fun extractNormalizedHex(raw: String): String? {
        var text = raw.trim()
        if (text.isEmpty()) return null
        val lower = text.lowercase()
        for (prefix in listOf("sha256:", "sha-256:", "sha1:", "sha-1:", "md5:")) {
            if (lower.startsWith(prefix)) {
                text = text.substring(prefix.length).trim()
                break
            }
        }
        val sb = StringBuilder(64)
        for (ch in text) {
            val c = ch.lowercaseChar()
            if (c in '0'..'9' || c in 'a'..'f') {
                sb.append(c)
            } else if (sb.isNotEmpty()) {
                break
            }
        }
        val candidate = sb.toString()
        return candidate.takeIf { it.length == 64 || it.length == 40 || it.length == 32 }
    }

    private fun toHexLower(bytes: ByteArray): String {
        val sb = StringBuilder(bytes.size * 2)
        for (b in bytes) {
            val v = b.toInt() and 0xFF
            sb.append(HEX_DIGITS[v ushr 4])
            sb.append(HEX_DIGITS[v and 0x0F])
        }
        return sb.toString()
    }
}

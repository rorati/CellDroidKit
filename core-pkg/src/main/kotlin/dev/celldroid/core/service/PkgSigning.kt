package dev.celldroid.core.service

import dev.celldroid.core.crypto.PkgCryptoConstants
import dev.celldroid.core.crypto.PkgCryptoEngine
import dev.celldroid.core.format.PkgConstants
import dev.celldroid.core.format.PkgFooter
import dev.celldroid.core.io.ChunkedOutputSink
import java.io.Closeable
import java.nio.ByteBuffer
import java.util.concurrent.Future

private fun signingKey(pkgType: Int): ByteArray =
    if (pkgType == PkgConstants.PKG_TYPE_PORTABLE) PkgCryptoConstants.GPKG_KEY_PSP else PkgCryptoConstants.GPKG_KEY_PS3

internal fun PkgCryptoEngine.signPkgBlock(
    bytes: ByteArray,
    finalized: Boolean,
    pkgType: Int,
): ByteArray {
    val hash = sha1(bytes)
    if (finalized) {
        return aes128Cmac(signingKey(pkgType), bytes) +
            hanEcdsaSign(hash).toBytes40() + hash.copyOfRange(12, 20)
    }
    val digest = hash.copyOfRange(3, 19)
    return digest + ByteArray(0x30).also { xorDebugKeystream(digest, 0, it) }
}

/**
 * Saída sequencial que acumula o SHA-1 do arquivo (e o CMAC no Modo Finalizado) para o rodapé.
 *
 * [writeDirect] é zero-copy: gravação, SHA-1 e CMAC apenas LEEM o buffer já criptografado, então
 * para buffers >= [PARALLEL_THRESHOLD] as três operações rodam em paralelo (executor local,
 * encerrado em [close]). Cada chamada só retorna após as três terminarem, garantindo ordem estrita
 * entre buffers consecutivos e que o chamador possa reutilizar o buffer.
 */
internal class PkgSignedOutput(
    private val sink: ChunkedOutputSink,
    private val engine: PkgCryptoEngine,
    finalized: Boolean,
    pkgType: Int,
) : Closeable {
    private val sha = engine.newStreamingSha1()
    private val cmac = if (finalized) engine.newStreamingAes128Cmac(signingKey(pkgType)) else null
    private var executor: StageExecutor? = null

    private fun executor(): StageExecutor =
        executor ?: StageExecutor("signed-output", if (cmac != null) 2 else 1).also { executor = it }

    fun write(bytes: ByteArray, length: Int = bytes.size) {
        sink.write(bytes, 0, length)
        sha.update(bytes, 0, length)
        cmac?.update(bytes, 0, length)
    }

    /** Consome de `position` até `limit` e avança `position` até `limit`. */
    fun writeDirect(buffer: ByteBuffer) {
        val length = buffer.remaining()
        if (length == 0) return
        if (length < PARALLEL_THRESHOLD) {
            sink.writeDirect(buffer.duplicate())
            sha.updateDirect(buffer, length)
            cmac?.updateDirect(buffer, length)
        } else {
            val pool = executor()
            val tasks = ArrayList<Future<Unit>>(2)
            tasks += pool.submit { sha.updateDirect(buffer.duplicate(), length) }
            cmac?.let { c -> tasks += pool.submit { c.updateDirect(buffer.duplicate(), length) } }
            var failure: Throwable? = null
            try {
                sink.writeDirect(buffer.duplicate())
            } catch (t: Throwable) {
                failure = t
            }
            // Sempre aguarda os hashes: o buffer só pode ser reutilizado depois deles.
            for (task in tasks) {
                try {
                    task.await()
                } catch (t: Throwable) {
                    if (failure == null) failure = t
                }
            }
            failure?.let { throw it }
        }
        buffer.position(buffer.limit())
    }

    fun writeFooter() {
        val head = if (cmac != null) {
            val hash = sha.snapshotDigest()
            cmac.doFinal() + engine.hanEcdsaSign(hash).toBytes40() + hash.copyOfRange(12, 20)
        } else {
            ByteArray(0x40)
        }
        sha.update(head)
        sink.write(PkgFooter.build(
            head.copyOfRange(0, 16), head.copyOfRange(16, 56), head.copyOfRange(56, 64), sha.doFinal(),
        ).raw)
    }

    override fun close() {
        executor?.close()
        executor = null
    }

    companion object {
        const val PARALLEL_THRESHOLD = 256 * 1024
    }
}

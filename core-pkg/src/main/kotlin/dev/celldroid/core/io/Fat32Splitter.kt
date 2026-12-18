package dev.celldroid.core.io

import dev.celldroid.core.crypto.PkgCryptoConstants
import dev.celldroid.core.service.CancellationToken
import dev.celldroid.core.service.DirectBufferPool
import dev.celldroid.core.service.TaskProgress
import dev.celldroid.core.service.TaskProgressListener
import dev.celldroid.core.service.TaskStage
import java.io.File
import java.io.IOException
import java.io.RandomAccessFile

/**
 * Divide e junta arquivos grandes em partes compatíveis com FAT32.
 *
 * A cópia usa `FileChannel.transferTo` em arquivos locais e streaming zero-copy ([DirectBufferPool])
 * sobre [SeekableByteSource] / [ChunkedOutputSink] para suportar volumes SAF / USB OTG.
 */
object Fat32Splitter {
    const val DEFAULT_CHUNK = 4 * 1024 * 1024

    /** Fatia por iteração de `transferTo` (entre checagens de cancelamento/progresso). */
    const val TRANSFER_SLICE = 16L * 1024 * 1024

    private fun streamingChunkBytes(): Int =
        if (DirectBufferPool.maxPooledBytes <= 8L * 1024 * 1024) 1 * 1024 * 1024 else DEFAULT_CHUNK

    private fun transferSliceBytes(): Long =
        if (DirectBufferPool.maxPooledBytes <= 8L * 1024 * 1024) 4L * 1024 * 1024 else TRANSFER_SLICE

    fun copyToSink(
        source: File,
        sink: ChunkedOutputSink,
        listener: TaskProgressListener? = null,
        cancellation: CancellationToken = CancellationToken.NONE,
    ): Long {
        if (!source.isFile) throw IOException("Arquivo de origem não encontrado: ${source.name}")
        val total = source.length()
        try {
            if (total > 0L) sink.preallocate(total)
            RandomAccessFile(source, "r").use { input ->
                val channel = input.channel
                if (sink is SingleFileOutputSink) {
                    val slice = transferSliceBytes()
                    var position = 0L
                    while (position < total) {
                        cancellation.throwIfCancelled()
                        val count = minOf(slice, total - position)
                        sink.transferFrom(channel, position, count)
                        position += count
                        listener?.onProgress(TaskProgress(TaskStage.PACKING, sink.bytesWritten, total, source.name))
                    }
                } else {
                    val chunkBytes = if (DirectBufferPool.maxPooledBytes <= 8L * 1024 * 1024) {
                        1 * 1024 * 1024
                    } else {
                        2 * 1024 * 1024
                    }
                    val buf = DirectBufferPool.acquire(chunkBytes)
                    try {
                        var position = 0L
                        while (position < total) {
                            cancellation.throwIfCancelled()
                            val want = minOf(buf.capacity().toLong(), total - position).toInt()
                            buf.clear()
                            buf.limit(want)
                            var readPos = position
                            while (buf.hasRemaining()) {
                                val n = channel.read(buf, readPos)
                                if (n <= 0) throw java.io.EOFException("Fim inesperado da origem em ${source.name}")
                                readPos += n
                            }
                            buf.flip()
                            sink.writeDirect(buf)
                            position += want.toLong()
                            listener?.onProgress(TaskProgress(TaskStage.PACKING, sink.bytesWritten, total, source.name))
                        }
                    } finally {
                        DirectBufferPool.release(buf)
                    }
                }
            }
            cancellation.throwIfCancelled()
            if (total == 0L) sink.write(ByteArray(0))
            if (sink.bytesWritten != total) {
                throw IOException("Cópia incompleta para ${source.name}: ${sink.bytesWritten} de $total bytes")
            }
            sink.close()
            return sink.bytesWritten
        } catch (t: Throwable) {
            sink.deleteAllOutputs()
            throw t
        }
    }

    fun splitSource(
        source: SeekableByteSource,
        sourceName: String,
        outputSink: ChunkedOutputSink,
        listener: TaskProgressListener? = null,
        cancellation: CancellationToken = CancellationToken.NONE,
    ): Long {
        val total = source.size
        val buf = DirectBufferPool.acquire(streamingChunkBytes())
        try {
            if (total > 0L) outputSink.preallocate(total)
            var position = 0L
            while (position < total) {
                cancellation.throwIfCancelled()
                val count = minOf(buf.capacity().toLong(), total - position).toInt()
                buf.clear()
                buf.limit(count)
                source.readFullyDirectAt(position, buf, count)
                buf.flip()
                outputSink.writeDirect(buf)
                position += count
                listener?.onProgress(TaskProgress(TaskStage.SPLITTING, outputSink.bytesWritten, total, sourceName))
            }
            cancellation.throwIfCancelled()
            if (total == 0L) outputSink.write(ByteArray(0))
            outputSink.close()
            return outputSink.bytesWritten
        } catch (t: Throwable) {
            outputSink.deleteAllOutputs()
            throw t
        } finally {
            DirectBufferPool.release(buf)
        }
    }

    fun joinSources(
        parts: List<Pair<String, SeekableByteSource>>,
        outputSink: ChunkedOutputSink,
        listener: TaskProgressListener? = null,
        cancellation: CancellationToken = CancellationToken.NONE,
    ): Long {
        require(parts.isNotEmpty()) { "Nenhuma parte informada" }
        val total = parts.sumOf { it.second.size }
        val buf = DirectBufferPool.acquire(streamingChunkBytes())
        try {
            if (total > 0L) outputSink.preallocate(total)
            for ((partName, partSource) in parts) {
                val size = partSource.size
                var position = 0L
                while (position < size) {
                    cancellation.throwIfCancelled()
                    val count = minOf(buf.capacity().toLong(), size - position).toInt()
                    buf.clear()
                    buf.limit(count)
                    partSource.readFullyDirectAt(position, buf, count)
                    buf.flip()
                    outputSink.writeDirect(buf)
                    position += count
                    listener?.onProgress(TaskProgress(TaskStage.JOINING, outputSink.bytesWritten, total, partName))
                }
            }
            cancellation.throwIfCancelled()
            if (total == 0L) outputSink.write(ByteArray(0))
            outputSink.close()
            return outputSink.bytesWritten
        } catch (t: Throwable) {
            outputSink.deleteAllOutputs()
            throw t
        } finally {
            DirectBufferPool.release(buf)
        }
    }

    /**
     * Divide [source] em `outputBase.66600`, `outputBase.66601`, ...
     * Em cancelamento, todas as partes produzidas são removidas.
     */
    fun splitFile(
        source: File,
        outputBase: File = source,
        maxPartBytes: Long = PkgCryptoConstants.FAT32_SAFE_SPLIT_SIZE,
        listener: TaskProgressListener? = null,
        cancellation: CancellationToken = CancellationToken.NONE,
    ): List<File> {
        if (!source.isFile) throw IOException("Arquivo de origem não encontrado: ${source.name}")
        val total = source.length()
        val sink = Fat32SplitOutputSink(outputBase, maxPartBytes)
        try {
            if (total > 0L) sink.preallocate(total)
            RandomAccessFile(source, "r").use { input ->
                val channel = input.channel
                var position = 0L
                val slice = transferSliceBytes()
                while (position < total) {
                    cancellation.throwIfCancelled()
                    val count = minOf(slice, total - position)
                    sink.transferFrom(channel, position, count)
                    position += count
                    listener?.onProgress(TaskProgress(TaskStage.SPLITTING, sink.bytesWritten, total, source.name))
                }
            }
            cancellation.throwIfCancelled()
            if (total == 0L) sink.write(ByteArray(0))
            sink.close()
            return sink.writtenFiles
        } catch (t: Throwable) {
            sink.deleteAllOutputs()
            throw t
        }
    }

    /**
     * Junta [parts] (em ordem) em [destination]. Em cancelamento/falha o destino parcial é removido.
     */
    fun joinParts(
        parts: List<File>,
        destination: File,
        listener: TaskProgressListener? = null,
        cancellation: CancellationToken = CancellationToken.NONE,
    ): File {
        require(parts.isNotEmpty()) { "Nenhuma parte informada" }
        parts.forEach { if (!it.isFile) throw IOException("Parte não encontrada: ${it.name}") }
        val total = parts.sumOf { it.length() }
        val sink = SingleFileOutputSink(destination)
        try {
            if (total > 0L) sink.preallocate(total)
            for (p in parts) {
                RandomAccessFile(p, "r").use { input ->
                    val channel = input.channel
                    val size = channel.size()
                    var position = 0L
                    val slice = transferSliceBytes()
                    while (position < size) {
                        cancellation.throwIfCancelled()
                        val count = minOf(slice, size - position)
                        sink.transferFrom(channel, position, count)
                        position += count
                        listener?.onProgress(TaskProgress(TaskStage.JOINING, sink.bytesWritten, total, p.name))
                    }
                }
            }
            cancellation.throwIfCancelled()
            sink.close()
            return destination
        } catch (t: Throwable) {
            sink.deleteAllOutputs()
            throw t
        }
    }
}

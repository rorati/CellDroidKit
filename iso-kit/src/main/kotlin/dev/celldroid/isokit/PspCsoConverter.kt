package dev.celldroid.isokit

import dev.celldroid.core.io.*
import dev.celldroid.core.service.*
import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.zip.Deflater
import java.util.zip.Inflater

internal inline fun <T> ChunkedOutputSink.finishOutput(action: () -> T): T = try {
    action().also { close() }
} catch (failure: Throwable) {
    runCatching { deleteAllOutputs() }
    throw failure
}

internal fun TaskProgressListener?.report(done: Long, total: Long, label: String) {
    this?.onProgress(TaskProgress(TaskStage.UNPACKING, done, total, label))
}

internal fun SeekableByteSource.chunks(start: Long, count: Long, token: CancellationToken,
    consume: (ByteArray) -> Unit) {
    require(count >= 0 && start in 0..size - count)
    var pos = start
    token.throwIfCancelled()
    while (pos < start + count) {
        token.throwIfCancelled()
        val bytes = readBytesAt(pos, minOf(262144L, start + count - pos).toInt())
        consume(bytes)
        pos += bytes.size
    }
}

internal fun ByteArray.little() = ByteBuffer.wrap(this).order(ByteOrder.LITTLE_ENDIAN)
internal fun ByteBuffer.uint(at: Int) = getInt(at).toLong() and 0xffffffffL

internal fun inflateBlock(input: ByteArray, expected: Int, raw: Boolean): ByteArray {
    val inflater = Inflater(raw)
    try {
        inflater.setInput(input)
        val out = ByteArray(expected + 1)
        var n = 0
        while (!inflater.finished()) {
            val got = inflater.inflate(out, n, out.size - n)
            require(got > 0 || inflater.finished()) { "Invalid compressed block" }
            n += got
        }
        require(n == expected)
        return out.copyOf(n)
    } finally { inflater.end() }
}

data class CsoConvertResult(val inputBytes: Long, val outputBytes: Long, val blockCount: Int)

class CsoSeekableSource(private val backing: SeekableByteSource) : SeekableByteSource {
    override val size: Long
    private val align: Int
    private val index: ByteBuffer
    private fun offset(i: Int) = (index.getInt(i * 4).toLong() and 0x7fffffff) shl align

    init {
        val h = backing.readBytesAt(0, 24).little()
        require(h.getInt(0) == 0x4f534943 && h.getInt(16) == 2048 && h[20].toInt() == 1)
        val start = h.uint(4).let { if (it == 0L) 24L else it }
        size = h.getLong(8)
        align = h[21].toInt()
        require(start >= 24 && size in 1..(8L shl 30) && align in 0..15)
        val blocks = ((size + 2047) / 2048).toInt()
        val length = (blocks + 1) * 4
        require(start + length <= backing.size)
        index = backing.readBytesAt(start, length).little()
        require(offset(0) >= start + length && offset(blocks) <= backing.size)
    }

    override fun readAt(position: Long, buffer: ByteArray, offset: Int, length: Int): Int {
        require(position >= 0 && length >= 0 && offset in 0..buffer.size - length)
        if (length == 0) return 0
        if (position >= size) return -1
        val i = (position / 2048).toInt()
        val start = offset(i)
        val span = offset(i + 1) - start
        val expected = minOf(2048L, size - i * 2048L).toInt()
        require(span in 1..65536 && start >= 24 + index.capacity() && start + span <= backing.size)
        val skip = (position % 2048).toInt()
        val n = minOf(length, expected - skip)
        if (index.getInt(i * 4) < 0) {
            require(span >= expected)
            backing.readFullyAt(start + skip, buffer, offset, n)
        } else {
            inflateBlock(backing.readBytesAt(start, span.toInt()), expected, true)
                .copyInto(buffer, offset, skip, skip + n)
        }
        return n
    }

    override fun close() = backing.close()
}

object PspCsoConverter {
    fun compressToCso(source: SeekableByteSource, sink: ChunkedOutputSink, compressionLevel: Int = 6,
        listener: TaskProgressListener? = null, cancellation: CancellationToken = CancellationToken.NONE) = sink.finishOutput {
        cancellation.throwIfCancelled()
        require(source.size in 1..(8L shl 30) && compressionLevel in 0..9 && sink.bytesWritten == 0L)
        val blocks = ((source.size + 2047) / 2048).toInt()
        val index = ByteArray(4 * (blocks + 1)).little()
        sink.write(ByteArray(24).little().putInt(0x4f534943).putInt(24).putLong(source.size)
            .putInt(2048).putInt(1).array())
        sink.write(index.array())
        val deflater = Deflater(compressionLevel, true)
        val packed = ByteArray(2048)
        try {
            repeat(blocks) { i ->
                cancellation.throwIfCancelled()
                val pos = i * 2048L
                val bytes = source.readBytesAt(pos, minOf(2048L, source.size - pos).toInt())
                deflater.reset()
                deflater.setInput(bytes)
                deflater.finish()
                val n = deflater.deflate(packed)
                val raw = !deflater.finished() || n >= bytes.size
                require(sink.bytesWritten <= Int.MAX_VALUE)
                index.putInt(sink.bytesWritten.toInt() or if (raw) Int.MIN_VALUE else 0)
                if (raw) sink.write(bytes) else sink.write(packed, 0, n)
                if (i % 256 == 0) listener.report(pos, source.size, "CISO")
            }
        } finally { deflater.end() }
        require(sink.bytesWritten <= Int.MAX_VALUE)
        index.putInt(sink.bytesWritten.toInt())
        sink.seekAndPatch(24, index.array())
        listener.report(source.size, source.size, "CISO")
        CsoConvertResult(source.size, sink.bytesWritten, blocks)
    }

    fun decompressToIso(csoSource: SeekableByteSource, sink: ChunkedOutputSink,
        listener: TaskProgressListener? = null, cancellation: CancellationToken = CancellationToken.NONE) = sink.finishOutput {
        val iso = CsoSeekableSource(csoSource)
        iso.chunks(0, iso.size, cancellation) {
            sink.write(it)
            listener.report(sink.bytesWritten, iso.size, "CISO")
        }
        CsoConvertResult(csoSource.size, sink.bytesWritten, ((iso.size + 2047) / 2048).toInt())
    }
}

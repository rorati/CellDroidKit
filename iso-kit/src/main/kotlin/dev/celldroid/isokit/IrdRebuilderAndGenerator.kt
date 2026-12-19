package dev.celldroid.isokit

import dev.celldroid.core.io.*
import dev.celldroid.core.service.*
import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.security.MessageDigest
import java.util.zip.CRC32

enum class IrdHeaderMode { PLAIN, COBRA, THREE_K3Y }
data class IrdRebuildResult(val totalSize: Long, val verifiedFiles: Int)

private fun SeekableByteSource.md5(start: Long, length: Long, token: CancellationToken,
    advance: (Int) -> Unit): ByteArray {
    val md = MessageDigest.getInstance("MD5")
    chunks(start, length, token) { md.update(it); advance(it.size) }
    return md.digest()
}

object IrdGenerator {
    fun generate(source: SeekableByteSource, outputFile: File, gameName: String? = null,
        data1: ByteArray = ByteArray(16), data2: ByteArray = ByteArray(16), pic: ByteArray = ByteArray(0x73),
        listener: TaskProgressListener? = null, cancellation: CancellationToken = CancellationToken.NONE): IrdDescriptor {
        cancellation.throwIfCancelled()
        checkSafePath(outputFile)
        require(!outputFile.exists() && source.size % 2048 == 0L)
        val info = IsoInspector().inspect(source)
        val table = IsoRegionTable.parse(source.readBytesAt(0, 2048), info.sectorCount)
        require(!table.isEncryptedImage) { "Decrypt image before generating descriptor" }
        val files = info.entries.filter { !it.isDirectory && it.size > 0 }.sortedBy { it.startLba }
        val spans = files.flatMap { it.extents }
        val head = spans.minOf { it.startLba } * 2048
        val end = spans.maxOf { it.startLba + (it.byteLength + 2047) / 2048 } * 2048
        require(head in 34816L..33554432L && source.size - end in 0L..33554432L)
        val header = source.readBytesAt(0, head.toInt())
        val footer = source.readBytesAt(end, (source.size - end).toInt())
        var done = 0L
        val total = source.size + files.sumOf { it.size }
        fun advance(n: Int) { done += n; listener.report(done, total, "IRD") }
        val regions = table.ranges.map {
            source.md5(it.startSector * 2048, (it.endSector - it.startSector + 1) * 2048, cancellation, ::advance)
        }
        val hashes = files.map {
            IrdFileHashEntry(it.startLba, DiscEntrySource(source, it, table, null).md5(0, it.size, cancellation, ::advance))
        }
        val uid = CRC32().apply { update(header); regions.forEach { update(it) } }.value.toInt()
        val descriptor = IrdDescriptor(9, info.sfo?.titleId ?: info.discId.replace("-", ""),
            gameName ?: info.sfo?.title ?: info.volumeId, "", "", "", uid,
            header, footer, regions, hashes, data1, data2, pic)
        val bytes = IrdFormat.encode(descriptor)
        val parsed = IrdFormat.parse(bytes)
        require(parsed.crcValid)
        cancellation.throwIfCancelled()
        val out = newSink(outputFile)
        out.finishOutput { out.write(bytes) }
        return parsed
    }
}

object IrdRebuilder {
    fun rebuild(sourceDir: File, ird: IrdDescriptor, outputSink: ChunkedOutputSink,
        headerMode: IrdHeaderMode = IrdHeaderMode.PLAIN, listener: TaskProgressListener? = null,
        cancellation: CancellationToken = CancellationToken.NONE) = outputSink.finishOutput {
        checkSafePath(sourceDir)
        cancellation.throwIfCancelled()
        val header = ird.headerBytes.copyOf()
        require(sourceDir.isDirectory && ird.crcValid && header.size >= 34816 && header.size % 2048 == 0)
        val volumeSize = header.little().uint(32768 + 80) * 2048
        require(volumeSize >= header.size + ird.footerBytes.size.toLong())
        val virtual = object : SeekableByteSource {
            override val size = volumeSize
            override fun close() = Unit
            override fun readAt(position: Long, buffer: ByteArray, offset: Int, length: Int): Int {
                cancellation.throwIfCancelled()
                if (position >= size) return -1
                val n = minOf(length.toLong(), size - position).toInt()
                buffer.fill(0, offset, offset + n)
                if (position < header.size) header.copyInto(buffer, offset, position.toInt(),
                    minOf(header.size.toLong(), position + n).toInt())
                return n
            }
        }
        val info = IsoInspector().inspect(virtual)
        val files = info.entries.filter { !it.isDirectory && it.size > 0 }
        val hashes = ird.fileHashes.associateBy { it.sector }
        require(hashes.size == ird.fileHashes.size && files.isNotEmpty() && hashes.keys == files.map { it.startLba }.toSet())
        ThreeK3yWatermarkTools.clearTags(header)
        when (headerMode) {
            IrdHeaderMode.PLAIN -> Unit
            IrdHeaderMode.COBRA -> "COBRA".toByteArray().copyInto(header, 0xf70)
            IrdHeaderMode.THREE_K3Y -> {
                "Dncrypted 3K BLD".toByteArray().copyInto(header, 0xf70)
                ird.data1.copyInto(header, 0xf80)
                ird.data2.copyInto(header, 0xf90)
                ird.pic.copyInto(header, 0xfa0, 0, minOf(96, ird.pic.size))
            }
        }
        val zeros = ByteArray(262144)
        fun pad(to: Long) {
            require(to >= outputSink.bytesWritten && to <= volumeSize)
            while (outputSink.bytesWritten < to) {
                cancellation.throwIfCancelled()
                outputSink.write(zeros, 0, minOf(to - outputSink.bytesWritten, zeros.size.toLong()).toInt())
            }
        }
        outputSink.write(header)
        for (entry in files.sortedBy { it.startLba }) {
            val file = File(sourceDir, discPath(entry.path))
            val id = identity(file)
            val md = MessageDigest.getInstance("MD5")
            FileByteSource(file).use { src ->
                require(src.size == entry.size && id == identity(file))
                var local = 0L
                for (span in entry.extents) {
                    pad(span.startLba * 2048)
                    src.chunks(local, span.byteLength, cancellation) {
                        md.update(it)
                        outputSink.write(it)
                        listener.report(outputSink.bytesWritten, volumeSize, "IRD")
                    }
                    local += span.byteLength
                }
                require(local == src.size && md.digest().contentEquals(hashes.getValue(entry.startLba).md5)) {
                    "File digest mismatch at sector ${entry.startLba}"
                }
            }
        }
        pad(volumeSize - ird.footerBytes.size)
        outputSink.write(ird.footerBytes)
        IrdRebuildResult(volumeSize, files.size)
    }
}

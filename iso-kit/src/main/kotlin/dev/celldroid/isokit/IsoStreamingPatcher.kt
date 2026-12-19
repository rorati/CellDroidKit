package dev.celldroid.isokit

import dev.celldroid.core.io.*
import dev.celldroid.core.service.*
import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder

internal fun discPath(path: String): String {
    path.split('/').forEach(::checkLeaf)
    return path
}

internal class DiscEntrySource(private val source: SeekableByteSource, private val entry: IsoEntry,
    private val table: IsoRegionTable, private val key: ByteArray?) : SeekableByteSource {
    override val size = entry.size
    private val reader = IsoInspector()
    override fun close() = Unit
    override fun readAt(position: Long, buffer: ByteArray, offset: Int, length: Int): Int {
        require(position >= 0 && length >= 0 && offset in 0..buffer.size - length)
        if (length == 0) return 0
        if (position >= size) return -1
        var local = position
        for (extent in entry.extents) {
            if (local >= extent.byteLength) {
                local -= extent.byteLength
                continue
            }
            val n = minOf(length.toLong(), extent.byteLength - local, 262144L).toInt()
            val skip = (local % 2048).toInt()
            reader.readSectors(source, extent.startLba + local / 2048, (skip + n + 2047) / 2048,
                table, key).copyInto(buffer, offset, skip, skip + n)
            return n
        }
        error("Missing file extent")
    }
}

data class IsoStreamPatchResult(val build: IsoBuildResult, val replacedCount: Int, val removedCount: Int)

object IsoStreamingPatcher {
    fun removeUpdateDir(source: SeekableByteSource, sink: ChunkedOutputSink, key16: ByteArray? = null,
        listener: TaskProgressListener? = null, cancellation: CancellationToken = CancellationToken.NONE) =
        patchIso(source, sink, emptyMap(), setOf(UPDATE_DIR), key16, listener, cancellation)

    fun patchIso(source: SeekableByteSource, sink: ChunkedOutputSink, replacements: Map<String, IsoTreeInput>,
        removals: Set<String>, key16: ByteArray? = null, listener: TaskProgressListener? = null,
        cancellation: CancellationToken = CancellationToken.NONE): IsoStreamPatchResult = sink.finishOutput {
        cancellation.throwIfCancelled()
        val info = IsoInspector().inspect(source, key16)
        val table = IsoRegionTable.parse(source.readBytesAt(0, 2048), info.sectorCount)
        val removed = removals.map { discPath(it).uppercase() }.toSet()
        val edits = replacements.mapKeys { discPath(it.key).uppercase() }
        require(edits.size == replacements.size)
        val original = mutableMapOf<String, IsoEntry>()
        val entries = linkedMapOf<String, IsoFolderEntry>()
        fun add(entry: IsoFolderEntry) {
            val id = discPath(entry.relPath).uppercase()
            require(entries.put(id, entry) == null)
        }
        var count = 0
        for (e in info.entries) {
            cancellation.throwIfCancelled()
            val id = e.path.uppercase()
            if (removed.any { id == it || id.startsWith("$it/") }) { count++; continue }
            if (id in edits) continue
            add(IsoFolderEntry(e.path, File(e.path), e.isDirectory, e.size))
            original[e.path] = e
        }
        for ((path, input) in replacements) {
            discPath(input.isoPath)
            add(when (input) {
                is IsoTreeInput.Directory -> IsoFolderEntry(path, File(path), true, 0)
                is IsoTreeInput.FromBytes -> IsoFolderEntry(path, File(path), false, input.bytes.size.toLong(), generated = input.bytes)
                is IsoTreeInput.FromFile -> {
                    checkSafePath(input.file)
                    require(input.file.isFile)
                    IsoFolderEntry(path, input.file, false, input.file.length())
                }
            })
        }
        entries.values.forEach { e ->
            var parent = e.relPath.substringBeforeLast('/', "")
            while (parent.isNotEmpty()) {
                require(entries[parent.uppercase()]?.isDirectory != false)
                parent = parent.substringBeforeLast('/', "")
            }
        }
        fun open(e: IsoFolderEntry): SeekableByteSource =
            original[e.relPath]?.let { DiscEntrySource(source, it, table, key16) }
                ?: e.generated?.let(::ByteArrayByteSource) ?: FileByteSource(e.file)
        val sfo = (entries[DISC_SFO_PATH] ?: entries["PARAM.SFO"])?.let { e ->
            if (e.relPath in original) info.sfo else {
                require(e.size <= IsoInspector.MAX_SFO_BYTES)
                open(e).use { dev.celldroid.core.sfo.SfoParser.parse(it.readBytesAt(0, e.size.toInt())) }
            }
        }
        val result = IsoBuilder.buildEntriesToSink(entries.values.sortedBy { it.relPath }, sfo, sink,
            info.volumeId, listener, cancellation, ::open)
        IsoStreamPatchResult(result, edits.size, count)
    }
}

enum class IsoHeaderKind { PLAIN, THREE_K3Y, COBRA, UNKNOWN }

object ThreeK3yWatermarkTools {
    private fun kind(bytes: ByteArray, offset: Int): IsoHeaderKind {
        val tag = String(bytes, offset, 16, Charsets.US_ASCII).uppercase()
        return when {
            tag.startsWith("3K3Y") || tag == "DNCRYPTED 3K BLD" || tag == "ENCRYPTED 3K BLD" -> IsoHeaderKind.THREE_K3Y
            tag.startsWith("COBRA") -> IsoHeaderKind.COBRA
            else -> IsoHeaderKind.UNKNOWN
        }
    }
    fun detectHeaderKind(source: SeekableByteSource): IsoHeaderKind {
        if (source.size < 4096) return IsoHeaderKind.UNKNOWN
        val bytes = source.readBytesAt(0, 4096)
        for (at in listOf(0xf70, 2048)) kind(bytes, at).let { if (it != IsoHeaderKind.UNKNOWN) return it }
        return if (source.size >= 34816 && source.readBytesAt(32769, 5).contentEquals(ISO_VOL_STD_ID))
            IsoHeaderKind.PLAIN else IsoHeaderKind.UNKNOWN
    }

    internal fun clearTags(bytes: ByteArray) {
        if (kind(bytes, 0xf70) != IsoHeaderKind.UNKNOWN) bytes.fill(0, 0xf70, 4096)
        if (kind(bytes, 2048) != IsoHeaderKind.UNKNOWN) bytes.fill(0, 2048, 2064)
    }

    fun tagThreeK3yHeader(source: SeekableByteSource, sink: ChunkedOutputSink, encrypted: Boolean = false,
        listener: TaskProgressListener? = null, cancellation: CancellationToken = CancellationToken.NONE) = sink.finishOutput {
        require(detectHeaderKind(source) == IsoHeaderKind.PLAIN)
        require(source.readBytesAt(0xf70, 144).all { it.toInt() == 0 }) { "Reserved header space in use" }
        val tag = if (encrypted) "Encrypted 3K BLD" else "Dncrypted 3K BLD"
        source.chunks(0, source.size, cancellation) {
            if (sink.bytesWritten == 0L) tag.toByteArray().copyInto(it, 0xf70)
            sink.write(it)
            listener.report(sink.bytesWritten, source.size, "ISO")
        }
        sink.bytesWritten
    }

    fun stripThreeK3yHeader(source: SeekableByteSource, sink: ChunkedOutputSink,
        listener: TaskProgressListener? = null, cancellation: CancellationToken = CancellationToken.NONE) = sink.finishOutput {
        require(detectHeaderKind(source) == IsoHeaderKind.THREE_K3Y)
        source.chunks(0, source.size, cancellation) {
            if (sink.bytesWritten == 0L) clearTags(it)
            sink.write(it)
            listener.report(sink.bytesWritten, source.size, "ISO")
        }
        sink.bytesWritten
    }
}

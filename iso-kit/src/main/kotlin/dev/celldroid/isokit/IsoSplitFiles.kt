package dev.celldroid.isokit

import dev.celldroid.core.io.ChunkedOutputSink
import dev.celldroid.core.io.CompositeByteSource
import dev.celldroid.core.io.FileByteSource
import dev.celldroid.core.io.SeekableByteSource
import java.io.File
import java.io.IOException
import java.io.RandomAccessFile
import java.nio.ByteBuffer
import java.nio.channels.FileChannel

const val ISO_SECTOR_SIZE: Int = 2048

/** Limite padrão por parte em FAT32 múltiplo de 2048 bytes (~4 GiB - 64 KiB). */
const val FAT32_ISO_SPLIT_SIZE: Long = 4_294_901_760L

/** Utilitários para nomes e partes divididas de imagens ISO em FAT32 (`.iso.0`, `.iso.1`, ...). */
object IsoSplitFiles {
    private val PART_SUFFIX = Regex("^(.*\\.iso)\\.(\\d{1,2})$", RegexOption.IGNORE_CASE)

    fun isPartName(fileName: String): Boolean = PART_SUFFIX.matches(fileName)

    fun normalizeBaseFile(file: File): File {
        val m = PART_SUFFIX.matchEntire(file.name)
        return if (m != null) File(file.parentFile, m.groupValues[1]) else file
    }

    fun partFile(baseFile: File, index: Int): File {
        require(index in 0..99) { "Índice de parte ISO fora do limite (0..99): $index" }
        val base = normalizeBaseFile(baseFile)
        return File(base.parentFile, "${base.name}.$index")
    }

    fun discoverParts(firstOrSingleFile: File): List<File> {
        val base = normalizeBaseFile(firstOrSingleFile)
        val parts = ArrayList<File>()
        var i = 0
        while (i <= 99) {
            val f = partFile(base, i)
            if (!f.isFile) break
            parts += f
            i++
        }
        return parts
    }

    fun openAuto(firstOrSingleFile: File): SeekableByteSource {
        val isPart = isPartName(firstOrSingleFile.name)
        if (!isPart && firstOrSingleFile.isFile) {
            return FileByteSource(firstOrSingleFile)
        }
        val parts = discoverParts(firstOrSingleFile)
        if (parts.isEmpty()) {
            throw IOException("Imagem ISO não encontrada: ${firstOrSingleFile.name}")
        }
        return if (parts.size == 1) FileByteSource(parts[0]) else MultiPartIsoSource(parts)
    }
}

/** Fonte lógica contínua sobre várias partes `.iso.0`, `.iso.1`, ... */
class MultiPartIsoSource(parts: List<File>) : SeekableByteSource {
    val parts: List<File> = parts.toList()
    private val delegate: CompositeByteSource

    init {
        require(this.parts.isNotEmpty()) { "Nenhuma parte informada" }
        val opened = ArrayList<FileByteSource>(this.parts.size)
        try {
            for (p in this.parts) {
                if (!p.isFile) throw IOException("Parte ISO não encontrada: ${p.name}")
                opened += FileByteSource(p)
            }
            delegate = CompositeByteSource(opened, ownsParts = true)
        } catch (t: Throwable) {
            opened.forEach { runCatching { it.close() } }
            throw t
        }
    }

    override val size: Long get() = delegate.size

    override fun readAt(position: Long, buffer: ByteArray, offset: Int, length: Int): Int =
        delegate.readAt(position, buffer, offset, length)

    override fun readDirectAt(position: Long, buffer: ByteBuffer, length: Int): Int =
        delegate.readDirectAt(position, buffer, length)

    override fun close() {
        delegate.close()
    }
}

/**
 * Destino de saída que divide automaticamente imagens ISO em `base.iso.0`, `base.iso.1`, ...
 * para compatibilidade com volumes FAT32.
 */
class IsoSplitOutputSink(
    val baseFile: File,
    val maxPartBytes: Long = FAT32_ISO_SPLIT_SIZE,
) : ChunkedOutputSink {
    private val normalizedBase = IsoSplitFiles.normalizeBaseFile(baseFile)
    private val files = ArrayList<File>()
    private var currentIndex = -1
    private var currentRaf: RandomAccessFile? = null
    private var currentChannel: FileChannel? = null
    private var closed = false
    private var expectedTotalBytes = 0L

    override var bytesWritten: Long = 0L
        private set

    override val writtenFiles: List<File>
        get() = files.toList()

    init {
        require(maxPartBytes > 0L) { "Tamanho máximo da parte deve ser positivo: $maxPartBytes" }
        normalizedBase.parentFile?.mkdirs()
        // Remove partes antigas/órfãs (.iso.0 .. .iso.99) antes de iniciar uma nova gravação dividida.
        for (i in 0..99) {
            val stale = IsoSplitFiles.partFile(normalizedBase, i)
            if (stale.exists() && !stale.delete()) {
                throw IOException("Não foi possível remover parte ISO antiga: ${stale.name}")
            }
        }
    }

    override fun preallocate(expectedBytes: Long) {
        if (expectedBytes <= 0L) return
        val lastIndex = ((expectedBytes - 1L) / maxPartBytes).toInt()
        require(lastIndex < 100) { "A imagem excede o limite de 100 partes FAT32" }
        expectedTotalBytes = expectedBytes
    }

    private fun openPart(index: Int): FileChannel {
        require(index in 0..99) { "A imagem excede o limite de 100 partes (.0 .. .99)" }
        if (index == currentIndex && currentChannel != null) return currentChannel!!
        currentChannel = null
        currentRaf?.close()
        currentRaf = null
        while (files.size <= index) {
            files += IsoSplitFiles.partFile(normalizedBase, files.size)
        }
        val file = files[index]
        val raf = RandomAccessFile(file, "rw")
        if (expectedTotalBytes > 0L) {
            val partStart = index.toLong() * maxPartBytes
            val partSize = minOf(maxPartBytes, (expectedTotalBytes - partStart).coerceAtLeast(0L))
            if (partSize > 0L && raf.length() < partSize) {
                runCatching { raf.setLength(partSize) }
            }
        }
        currentRaf = raf
        currentIndex = index
        return raf.channel.also { currentChannel = it }
    }

    private fun writeFully(channel: FileChannel, src: ByteBuffer, position: Long) {
        var pos = position
        while (src.hasRemaining()) {
            val n = channel.write(src, pos)
            if (n <= 0) throw IOException("Falha na gravação em ${files.getOrNull(currentIndex)?.name}")
            pos += n
        }
    }

    override fun write(data: ByteArray, offset: Int, length: Int) {
        if (closed) throw IOException("Saída já fechada")
        require(offset >= 0 && length >= 0 && offset + length <= data.size) { "Faixa inválida" }
        if (length == 0) {
            if (files.isEmpty()) openPart(0)
            return
        }
        writeDirect(ByteBuffer.wrap(data, offset, length))
    }

    override fun writeDirect(buffer: ByteBuffer) {
        if (closed) throw IOException("Saída já fechada")
        if (!buffer.hasRemaining()) {
            if (files.isEmpty()) openPart(0)
            return
        }
        while (buffer.hasRemaining()) {
            val index = (bytesWritten / maxPartBytes).toInt()
            val local = bytesWritten % maxPartBytes
            val chunk = minOf(buffer.remaining().toLong(), maxPartBytes - local).toInt()
            val channel = openPart(index)
            val slice = buffer.duplicate()
            slice.limit(slice.position() + chunk)
            writeFully(channel, slice, local)
            buffer.position(buffer.position() + chunk)
            bytesWritten += chunk
        }
    }

    override fun seekAndPatch(offset: Long, data: ByteArray) {
        if (closed) throw IOException("Saída já fechada")
        require(offset >= 0 && offset + data.size <= bytesWritten) {
            "Patch fora da área escrita ($offset+${data.size} > $bytesWritten)"
        }
        var pos = offset
        var off = 0
        while (off < data.size) {
            val index = (pos / maxPartBytes).toInt()
            val local = pos % maxPartBytes
            val chunk = minOf((data.size - off).toLong(), maxPartBytes - local).toInt()
            writeFully(openPart(index), ByteBuffer.wrap(data, off, chunk), local)
            off += chunk
            pos += chunk
        }
    }

    override fun close() {
        if (closed) return
        closed = true
        currentChannel = null
        try {
            currentRaf?.close()
        } finally {
            currentRaf = null
            currentIndex = -1
            if (files.isNotEmpty()) {
                val last = files.last()
                val expectedLast = (bytesWritten - files.lastIndex.toLong() * maxPartBytes).coerceAtLeast(0L)
                if (last.isFile) {
                    RandomAccessFile(last, "rw").use { it.setLength(expectedLast) }
                }
            }
        }
    }

    override fun deleteAllOutputs() {
        runCatching { close() }
        files.forEach { runCatching { it.delete() } }
    }
}

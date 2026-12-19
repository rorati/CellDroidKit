package dev.celldroid.isokit

import dev.celldroid.core.io.ChunkedOutputSink
import dev.celldroid.core.io.CompositeByteSource
import dev.celldroid.core.io.FileByteSource
import dev.celldroid.core.io.SeekableByteSource
import java.io.File
import java.io.IOException
import java.nio.ByteBuffer
import java.nio.file.Files
import java.nio.file.LinkOption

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
        checkSafePath(base)
        val parts = (0..99).map { partFile(base, it) }.filter {
            Files.exists(it.toPath(), LinkOption.NOFOLLOW_LINKS)
        }
        if (isPartName(firstOrSingleFile.name)) require(firstOrSingleFile in parts)
        return if (parts.isEmpty()) emptyList() else validateSequence(parts)
    }

    fun validateSequence(parts: List<File>) = validatePartSequence(parts)

    fun openAuto(firstOrSingleFile: File): SeekableByteSource {
        checkSafePath(firstOrSingleFile)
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
                checkSafePath(p)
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
) : ChunkedOutputSink by legacySplitSink(baseFile, maxPartBytes)

// Historical direct callers expect the old namespace to be vacated on construction.
// Preserve those files in a unique sibling directory. New operations use NewPartsSink directly.
private fun legacySplitSink(baseFile: File, limit: Long): ChunkedOutputSink {
    require(limit > 0)
    checkSafePath(baseFile)
    val old = (0..99).map { IsoSplitFiles.partFile(baseFile, it) }
        .filter { Files.exists(it.toPath(), LinkOption.NOFOLLOW_LINKS) }.associateWith(::identity)
    if (old.isNotEmpty()) {
        val backup = Files.createTempDirectory(requireNotNull(baseFile.absoluteFile.parentFile).toPath(), ".previous-parts-")
        for ((file, key) in old) {
            require(identity(file) == key)
            Files.move(file.toPath(), backup.resolve(file.name))
        }
    }
    return NewPartsSink(baseFile, limit)
}

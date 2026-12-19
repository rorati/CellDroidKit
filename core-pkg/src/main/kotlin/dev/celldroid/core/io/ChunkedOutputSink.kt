package dev.celldroid.core.io

import dev.celldroid.core.crypto.PkgCryptoConstants
import dev.celldroid.core.service.DirectBufferPool
import java.io.Closeable
import java.io.File
import java.io.IOException
import java.nio.ByteBuffer
import java.nio.channels.FileChannel
import java.nio.file.Files
import java.nio.file.LinkOption
import java.nio.file.Path
import java.nio.file.StandardCopyOption
import java.nio.file.StandardOpenOption
import java.nio.file.attribute.BasicFileAttributes

/** Identidade verificável de um arquivo recém-criado pelo sink (`fileKey` capturado em `CREATE_NEW`). */
data class OutputFileIdentity(
    val fileKey: Any,
    val size: Long,
)

/**
 * Destino de escrita sequencial com suporte a correção posterior de bytes já escritos
 * ([seekAndPatch]) e remoção completa das saídas (ex.: em cancelamento).
 */
interface ChunkedOutputSink : Closeable {
    val bytesWritten: Long
    val writtenFiles: List<File>
    val writtenFileIdentities: Map<File, OutputFileIdentity> get() = emptyMap()
    val writtenLabels: List<String> get() = writtenFiles.map { it.name }
    val outputDescription: String get() = writtenFiles.firstOrNull()?.absolutePath.orEmpty()

    fun write(data: ByteArray, offset: Int = 0, length: Int = data.size - offset)

    /**
     * Escreve todos os bytes de `buffer.position()` até `buffer.limit()` e avança `position` até
     * `limit` (mesmo contrato de `WritableByteChannel.write`, porém sempre completo). Para leitores
     * concorrentes do mesmo buffer, passe um `duplicate()`.
     */
    fun writeDirect(buffer: ByteBuffer) {
        if (buffer.hasArray()) {
            val length = buffer.remaining()
            write(buffer.array(), buffer.arrayOffset() + buffer.position(), length)
            buffer.position(buffer.limit())
            return
        }
        val tmp = ByteArray(minOf(buffer.remaining(), 64 * 1024))
        while (buffer.hasRemaining()) {
            val n = minOf(tmp.size, buffer.remaining())
            buffer.get(tmp, 0, n)
            write(tmp, 0, n)
        }
    }

    /** Sobrescreve bytes já escritos em [offset] sem alterar a posição de escrita. */
    fun seekAndPatch(offset: Long, data: ByteArray)

    /**
     * Dica de tamanho final: reserva [expectedBytes] no armazenamento antes da escrita (menos
     * fragmentação e falha antecipada por falta de espaço). Opcional e sem efeito por padrão; o
     * tamanho final é sempre o realmente escrito ([close] remove qualquer reserva excedente).
     */
    fun preallocate(expectedBytes: Long) {}

    /** Fecha (se necessário) e apaga todos os arquivos produzidos. */
    fun deleteAllOutputs()
}

/**
 * Usa um temporário quando o destino já existe (salvo se [failIfExists] exigir criação exclusiva
 * via `CREATE_NEW` sem temporário nem `REPLACE_EXISTING`). Uma abertura falha nunca registra a parte.
 */
private class OutputPart(
    val target: File,
    private val failIfExists: Boolean = false,
) {
    private var backing: File
    private var channel: FileChannel? = null
    private var createdByThisPart = false
    private val createdFileKey: Any?
    private var committedSize: Long? = null

    init {
        val dir = target.absoluteFile.parentFile ?: throw IOException("Pasta de saída inválida")
        if (!dir.isDirectory && !dir.mkdirs()) throw IOException("Não foi possível criar a pasta de saída")
        if (failIfExists) {
            backing = target
            channel = FileChannel.open(
                target.toPath(),
                StandardOpenOption.WRITE,
                StandardOpenOption.CREATE_NEW,
            )
            createdByThisPart = true
            createdFileKey = readRegularFileKey(backing.toPath())
        } else {
            if (Files.isSymbolicLink(target.toPath()) || (target.exists() && !target.isFile)) {
                throw IOException("Destino de escrita inválido")
            }
            if (target.exists()) {
                backing = File.createTempFile(".pkgstudio-", ".part", dir)
                createdByThisPart = true
            } else {
                backing = target
            }
            var capturedKey: Any? = null
            try {
                if (backing == target) {
                    channel = FileChannel.open(
                        target.toPath(),
                        StandardOpenOption.WRITE,
                        StandardOpenOption.CREATE_NEW,
                    )
                    createdByThisPart = true
                    capturedKey = readRegularFileKey(backing.toPath())
                } else {
                    capturedKey = readRegularFileKey(backing.toPath())
                    channel = FileChannel.open(backing.toPath(), StandardOpenOption.WRITE, LinkOption.NOFOLLOW_LINKS)
                }
            } catch (e: Throwable) {
                if (createdByThisPart && backing != target && capturedKey != null) {
                    runCatching {
                        val path = backing.toPath()
                        if (readRegularFileKey(path) == capturedKey) {
                            Files.deleteIfExists(path)
                        }
                    }
                }
                throw e
            }
            createdFileKey = capturedKey
        }
    }

    private fun reopen(): FileChannel {
        val expectedKey = createdFileKey ?: throw IOException("Identidade do arquivo de saída indisponível para reabertura segura")
        val currentKey = readRegularFileKey(backing.toPath())
        if (currentKey != expectedKey) {
            throw IOException("O arquivo de saída foi substituído externamente durante a operação")
        }
        return FileChannel.open(backing.toPath(), StandardOpenOption.WRITE, LinkOption.NOFOLLOW_LINKS)
    }

    fun open(): FileChannel = channel ?: reopen().also { channel = it }

    fun close() {
        val ch = channel
        channel = null
        ch?.close()
    }

    fun commit() {
        val openSize = runCatching { channel?.size() }.getOrNull()
        runCatching { channel?.force(true) }
        close()
        if (!failIfExists && backing != target) {
            val expectedKey = createdFileKey
                ?: throw IOException("Identidade do arquivo temporário indisponível antes da gravação final")
            if (readRegularFileKey(backing.toPath()) != expectedKey) {
                throw IOException("O arquivo temporário de saída foi substituído externamente durante a operação")
            }
            Files.move(backing.toPath(), target.toPath(), StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING)
            backing = target
            committedSize = openSize ?: readMatchingRegularFileSize(backing.toPath(), expectedKey)
        } else if (backing == target && createdFileKey != null) {
            if (readRegularFileKey(backing.toPath()) != createdFileKey) {
                throw IOException("A saída foi substituída durante a operação")
            }
            committedSize = openSize ?: readMatchingRegularFileSize(backing.toPath(), createdFileKey)
        }
    }

    fun ownedIdentity(): OutputFileIdentity? =
        if (backing == target) {
            createdFileKey?.let { key -> committedSize?.let { sz -> OutputFileIdentity(key, sz) } }
        } else {
            null
        }

    private var discarded = false

    fun discard() {
        if (discarded) return
        discarded = true
        runCatching { close() }
        if (!createdByThisPart) return
        val expectedKey = createdFileKey ?: return
        runCatching {
            val path = backing.toPath()
            val current = Files.readAttributes(path, BasicFileAttributes::class.java, LinkOption.NOFOLLOW_LINKS)
            if (!current.isSymbolicLink && current.isRegularFile && current.fileKey() == expectedKey) {
                Files.deleteIfExists(path)
            }
        }
    }
}

private fun readRegularFileKey(path: Path): Any? = runCatching {
    val attrs = Files.readAttributes(path, BasicFileAttributes::class.java, LinkOption.NOFOLLOW_LINKS)
    if (!attrs.isSymbolicLink && attrs.isRegularFile) attrs.fileKey() else null
}.getOrNull()

private fun readMatchingRegularFileSize(path: Path, expectedKey: Any): Long? = runCatching {
    val attrs = Files.readAttributes(path, BasicFileAttributes::class.java, LinkOption.NOFOLLOW_LINKS)
    if (!attrs.isSymbolicLink && attrs.isRegularFile && attrs.fileKey() == expectedKey) attrs.size() else null
}.getOrNull()

private fun FileChannel.reserve(length: Long) {
    runCatching {
        if (length > size()) writeFully(this, ByteBuffer.allocate(1), length - 1)
    }
}

/**
 * Saída para um único arquivo. Todas as escritas são posicionais (`FileChannel.write(buf, pos)`,
 * equivalente a `pwrite`): a escrita sequencial nunca precisa de `seek`, e [seekAndPatch] não
 * altera a posição de escrita.
 */
class SingleFileOutputSink(
    val file: File,
    val failIfExists: Boolean = false,
) : ChunkedOutputSink {
    private val part = OutputPart(file, failIfExists)
    private var closed = false

    override var bytesWritten: Long = 0
        private set

    override val writtenFiles: List<File> get() = listOf(file)

    override val writtenFileIdentities: Map<File, OutputFileIdentity>
        get() = part.ownedIdentity()?.let { mapOf(part.target to it) } ?: emptyMap()

    private fun openChannel(): FileChannel {
        if (closed) throw IOException("Saída já fechada")
        return part.open()
    }

    override fun write(data: ByteArray, offset: Int, length: Int) {
        val ch = openChannel()
        if (length == 0) return
        writeFully(ch, ByteBuffer.wrap(data, offset, length), bytesWritten)
        bytesWritten += length
    }

    override fun writeDirect(buffer: ByteBuffer) {
        val ch = openChannel()
        val length = buffer.remaining()
        if (length == 0) return
        writeFully(ch, buffer, bytesWritten)
        bytesWritten += length
    }

    /** Anexa [count] bytes de [src] a partir de [srcPosition] (via `transferTo`). */
    internal fun transferFrom(src: FileChannel, srcPosition: Long, count: Long) {
        val ch = openChannel()
        if (count <= 0) return
        transferRange(src, srcPosition, count, ch, bytesWritten)
        bytesWritten += count
    }

    override fun seekAndPatch(offset: Long, data: ByteArray) {
        val ch = openChannel()
        require(validSlice(offset, data.size.toLong(), bytesWritten)) {
            "Patch fora da área escrita ($offset+${data.size} > $bytesWritten)"
        }
        writeFully(ch, ByteBuffer.wrap(data), offset)
    }

    override fun preallocate(expectedBytes: Long) {
        if (!closed && expectedBytes > bytesWritten) part.open().reserve(expectedBytes)
    }

    override fun close() {
        if (closed) return
        closed = true
        try {
            part.open().truncate(bytesWritten)
            part.commit()
        } catch (e: Throwable) {
            part.discard()
            throw e
        }
    }

    override fun deleteAllOutputs() {
        closed = true
        part.discard()
    }
}

/**
 * Copia [count] bytes de [src] (a partir de [srcPosition]) para [dst] em [dstPosition] usando
 * `FileChannel.transferTo` (cópia no kernel quando o sistema permite), com fallback para um
 * buffer direto caso `transferTo` não avance.
 */
internal fun transferRange(src: FileChannel, srcPosition: Long, count: Long, dst: FileChannel, dstPosition: Long) {
    var done = 0L
    var fallback: ByteBuffer? = null
    try {
        while (done < count) {
            dst.position(dstPosition + done)
            val n = src.transferTo(srcPosition + done, count - done, dst)
            if (n > 0) {
                done += n
                continue
            }
            val buf = fallback ?: DirectBufferPool.acquire(1 shl 20).also { fallback = it }
            buf.clear()
            buf.limit(minOf(buf.capacity().toLong(), count - done).toInt())
            val read = src.read(buf, srcPosition + done)
            if (read <= 0) throw java.io.EOFException("Fim inesperado da origem em ${srcPosition + done}")
            buf.flip()
            writeFully(dst, buf, dstPosition + done)
            done += read
        }
    } finally {
        fallback?.let(DirectBufferPool::release)
    }
}

/** Escreve todo o conteúdo restante de [buffer] em [position] (posicional, sem `seek`). */
internal fun writeFully(channel: FileChannel, buffer: ByteBuffer, position: Long) {
    var pos = position
    while (buffer.hasRemaining()) {
        val n = channel.write(buffer, pos)
        if (n <= 0) throw IOException("Escrita interrompida sem progresso")
        pos += n
    }
}

/**
 * Saída dividida em partes compatíveis com FAT32 (`base.66600`, `base.66601`, ...).
 * Cada parte tem no máximo [maxPartBytes]. [seekAndPatch] funciona inclusive
 * quando o trecho cruza a fronteira entre partes.
 */
class Fat32SplitOutputSink(
    val baseFile: File,
    val maxPartBytes: Long = PkgCryptoConstants.FAT32_SAFE_SPLIT_SIZE,
    val failIfExists: Boolean = false,
) : ChunkedOutputSink {
    private val parts = ArrayList<OutputPart>()
    private var currentIndex = -1
    private var closed = false

    /** Tamanho total esperado (dica de [preallocate]); 0 = desconhecido. */
    private var expectedTotalBytes = 0L

    override var bytesWritten: Long = 0
        private set

    init {
        require(maxPartBytes > 0) { "Tamanho de parte inválido: $maxPartBytes" }
    }

    override val writtenFiles: List<File> get() = parts.map { it.target }

    override val writtenFileIdentities: Map<File, OutputFileIdentity>
        get() = buildMap {
            for (p in parts) {
                p.ownedIdentity()?.let { put(p.target, it) }
            }
        }

    private fun openPart(index: Int): FileChannel {
        try {
            if (index != currentIndex) {
                parts.getOrNull(currentIndex)?.close()
                if (index == parts.size) {
                    val part = OutputPart(MultiPartPkgSource.partFile(baseFile, index), failIfExists)
                    parts += part
                    preallocatePart(part, index)
                }
                currentIndex = index
            }
            return parts[index].open()
        } catch (e: Throwable) {
            deleteAllOutputs()
            throw e
        }
    }

    private fun preallocatePart(part: OutputPart, index: Int) {
        val want = minOf(maxPartBytes, expectedTotalBytes - index.toLong() * maxPartBytes)
        if (want > 0) part.open().reserve(want)
    }

    override fun preallocate(expectedBytes: Long) {
        if (closed || expectedBytes <= 0) return
        expectedTotalBytes = expectedBytes
        if (parts.isNotEmpty() && currentIndex == parts.lastIndex) preallocatePart(parts.last(), currentIndex)
    }

    override fun write(data: ByteArray, offset: Int, length: Int) {
        if (closed) throw IOException("Saída já fechada")
        if (length == 0) return
        writeDirect(ByteBuffer.wrap(data, offset, length))
    }

    /** Escreve em fatias `duplicate()` que cruzam as fronteiras de parte, com escrita posicional. */
    override fun writeDirect(buffer: ByteBuffer) {
        if (closed) throw IOException("Saída já fechada")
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

    /** Anexa [count] bytes de [src] a partir de [srcPosition], cruzando fronteiras de parte. */
    internal fun transferFrom(src: FileChannel, srcPosition: Long, count: Long) {
        if (closed) throw IOException("Saída já fechada")
        var done = 0L
        while (done < count) {
            val index = (bytesWritten / maxPartBytes).toInt()
            val local = bytesWritten % maxPartBytes
            val chunk = minOf(count - done, maxPartBytes - local)
            transferRange(src, srcPosition + done, chunk, openPart(index), local)
            done += chunk
            bytesWritten += chunk
        }
    }

    override fun seekAndPatch(offset: Long, data: ByteArray) {
        if (closed) throw IOException("Saída já fechada")
        require(validSlice(offset, data.size.toLong(), bytesWritten)) {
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
        if (parts.isEmpty()) return
        try {
            parts[currentIndex].close()
            if (expectedTotalBytes > 0) {
                parts.last().open().truncate(bytesWritten - parts.lastIndex.toLong() * maxPartBytes)
            }
            parts.forEach { it.commit() }
            if (!failIfExists) {
                // As partes obsoletas só podem ser removidas após a conclusão da escrita.
                for (i in parts.size..99) {
                    val stalePath = MultiPartPkgSource.partFile(baseFile, i).toPath()
                    val staleAttrs = runCatching {
                        Files.readAttributes(stalePath, BasicFileAttributes::class.java, LinkOption.NOFOLLOW_LINKS)
                    }.getOrNull()
                    if (staleAttrs == null || staleAttrs.isSymbolicLink || !staleAttrs.isRegularFile) break
                    Files.deleteIfExists(stalePath)
                }
            }
        } catch (e: Throwable) {
            deleteAllOutputs()
            throw e
        }
    }

    override fun deleteAllOutputs() {
        closed = true
        parts.forEach { it.discard() }
    }
}

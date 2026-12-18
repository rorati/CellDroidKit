package dev.celldroid.core.io

import java.io.Closeable
import java.io.EOFException
import java.io.File
import java.io.IOException
import java.io.RandomAccessFile
import java.nio.ByteBuffer
import java.nio.channels.FileChannel

/**
 * Fonte de bytes com acesso aleatório (O(1) por posição), usada para inspecionar,
 * verificar e extrair pacotes sem carregá-los em memória.
 */
interface SeekableByteSource : Closeable {
    /** Tamanho total lógico em bytes. */
    val size: Long

    /**
     * Lê até [length] bytes a partir de [position] para [buffer] em [offset].
     * Retorna a quantidade lida (pode ser menor que [length]) ou -1 em fim de fonte.
     */
    fun readAt(position: Long, buffer: ByteArray, offset: Int = 0, length: Int = buffer.size - offset): Int

    /** Lê exatamente [length] bytes ou lança [EOFException]. */
    fun readFullyAt(position: Long, buffer: ByteArray, offset: Int = 0, length: Int = buffer.size - offset) {
        var done = 0
        while (done < length) {
            val n = readAt(position + done, buffer, offset + done, length - done)
            if (n <= 0) {
                throw EOFException("Fim inesperado da fonte em ${position + done} (tamanho $size)")
            }
            done += n
        }
    }

    /**
     * Lê até [length] bytes a partir de [position] para `buffer` na sua posição atual, avançando
     * `position` pelo total lido. Retorna a quantidade lida ou -1 em fim de fonte. Implementações
     * sobre arquivos leem direto no buffer (sem cópia intermediária).
     */
    fun readDirectAt(position: Long, buffer: ByteBuffer, length: Int = buffer.remaining()): Int {
        require(position >= 0) { "Posição negativa: $position" }
        require(length in 0..buffer.remaining()) { "Intervalo fora dos limites do buffer" }
        if (length == 0) return 0
        if (buffer.hasArray()) {
            val n = readAt(position, buffer.array(), buffer.arrayOffset() + buffer.position(), length)
            if (n > 0) buffer.position(buffer.position() + n)
            return n
        }
        val tmp = ByteArray(minOf(length, 64 * 1024))
        val n = readAt(position, tmp, 0, tmp.size)
        if (n > 0) buffer.put(tmp, 0, n)
        return n
    }

    /** Lê exatamente [length] bytes para `buffer` (avançando `position`) ou lança [EOFException]. */
    fun readFullyDirectAt(position: Long, buffer: ByteBuffer, length: Int = buffer.remaining()) {
        require(length in 0..buffer.remaining()) { "Intervalo fora dos limites do buffer" }
        var done = 0
        while (done < length) {
            val n = readDirectAt(position + done, buffer, length - done)
            if (n <= 0) {
                throw EOFException("Fim inesperado da fonte em ${position + done} (tamanho $size)")
            }
            done += n
        }
    }

    /** Conveniência: lê exatamente [length] bytes em um novo array. */
    fun readBytesAt(position: Long, length: Int): ByteArray {
        val out = ByteArray(length)
        readFullyAt(position, out, 0, length)
        return out
    }
}

/**
 * Fonte apoiada em um único arquivo local. As leituras são posicionais
 * (`FileChannel.read(buf, pos)`, equivalente a `pread`): sem `seek` e sem lock, seguras para
 * leitores concorrentes.
 */
class FileByteSource(val file: File) : SeekableByteSource {
    private val raf = RandomAccessFile(file, "r")
    private val channel: FileChannel = raf.channel

    override val size: Long = raf.length()

    override fun readAt(position: Long, buffer: ByteArray, offset: Int, length: Int): Int {
        require(position >= 0) { "Posição negativa: $position" }
        require(offset >= 0 && length >= 0 && offset + length <= buffer.size) { "Faixa inválida no buffer" }
        if (length == 0) return 0
        if (position >= size) return -1
        return channel.read(ByteBuffer.wrap(buffer, offset, length), position)
    }

    override fun readDirectAt(position: Long, buffer: ByteBuffer, length: Int): Int {
        require(position >= 0) { "Posição negativa: $position" }
        require(length in 0..buffer.remaining()) { "Intervalo fora dos limites do buffer" }
        if (length == 0) return 0
        if (position >= size) return -1
        val slice = buffer.duplicate()
        slice.limit(slice.position() + length)
        val n = channel.read(slice, position)
        if (n > 0) buffer.position(buffer.position() + n)
        return n
    }

    override fun close() {
        raf.close()
    }
}

/**
 * Fonte lógica contínua sobre várias partes (`.pkg.66600`, `.pkg.66601`, ...),
 * permitindo leitura aleatória que cruza fronteiras entre partes.
 */
class MultiPartPkgSource(parts: List<File>) : SeekableByteSource {
    val parts: List<File> = parts.toList()
    private val sources: List<FileByteSource>
    private val starts: LongArray

    override val size: Long

    init {
        require(this.parts.isNotEmpty()) { "Nenhuma parte informada" }
        val opened = ArrayList<FileByteSource>(this.parts.size)
        try {
            for (p in this.parts) {
                if (!p.isFile) throw IOException("Parte não encontrada: ${p.name}")
                opened += FileByteSource(p)
            }
        } catch (t: Throwable) {
            opened.forEach { runCatching { it.close() } }
            throw t
        }
        sources = opened
        starts = LongArray(sources.size)
        var acc = 0L
        for (i in sources.indices) {
            starts[i] = acc
            acc += sources[i].size
        }
        size = acc
    }

    private fun partIndexFor(position: Long): Int {
        var lo = 0
        var hi = starts.size - 1
        while (lo < hi) {
            val mid = (lo + hi + 1) ushr 1
            if (starts[mid] <= position) lo = mid else hi = mid - 1
        }
        // Pula partes vazias
        var idx = lo
        while (idx < sources.size - 1 && position - starts[idx] >= sources[idx].size) idx++
        return idx
    }

    override fun readAt(position: Long, buffer: ByteArray, offset: Int, length: Int): Int {
        require(position >= 0) { "Posição negativa: $position" }
        require(offset >= 0 && length >= 0 && offset + length <= buffer.size) { "Faixa inválida no buffer" }
        if (length == 0) return 0
        if (position >= size) return -1
        var total = 0
        var pos = position
        var idx = partIndexFor(pos)
        while (total < length && idx < sources.size && pos < size) {
            val local = pos - starts[idx]
            val remainingInPart = sources[idx].size - local
            if (remainingInPart <= 0) {
                idx++
                continue
            }
            val want = minOf((length - total).toLong(), remainingInPart).toInt()
            val n = sources[idx].readAt(local, buffer, offset + total, want)
            if (n <= 0) break
            total += n
            pos += n
            if (n == want) idx++
        }
        return if (total == 0) -1 else total
    }

    override fun readDirectAt(position: Long, buffer: ByteBuffer, length: Int): Int {
        require(position >= 0) { "Posição negativa: $position" }
        require(length in 0..buffer.remaining()) { "Intervalo fora dos limites do buffer" }
        if (length == 0) return 0
        if (position >= size) return -1
        var total = 0
        var pos = position
        var idx = partIndexFor(pos)
        while (total < length && idx < sources.size && pos < size) {
            val local = pos - starts[idx]
            val remainingInPart = sources[idx].size - local
            if (remainingInPart <= 0) {
                idx++
                continue
            }
            val want = minOf((length - total).toLong(), remainingInPart).toInt()
            val n = sources[idx].readDirectAt(local, buffer, want)
            if (n <= 0) break
            total += n
            pos += n
            if (n == want) idx++
        }
        return if (total == 0) -1 else total
    }

    override fun close() {
        sources.forEach { runCatching { it.close() } }
    }

    companion object {
        private val PART_SUFFIX = Regex("^(.*)\\.(666\\d\\d)$")

        /** Gera o nome da parte de índice [index] (`base.66600`, `base.66601`, ...). */
        fun partFile(baseFile: File, index: Int): File {
            require(index in 0..99) { "Índice de parte fora do limite (0..99): $index" }
            return File(baseFile.parentFile, "${baseFile.name}.666${index.toString().padStart(2, '0')}")
        }

        /**
         * Lista as partes consecutivas existentes a partir do arquivo base (sem sufixo)
         * ou de qualquer parte (`.666NN`).
         */
        fun discoverParts(firstOrSingleFile: File): List<File> {
            val match = PART_SUFFIX.matchEntire(firstOrSingleFile.name)
            val base = if (match != null) {
                File(firstOrSingleFile.parentFile, match.groupValues[1])
            } else {
                firstOrSingleFile
            }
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

        /**
         * Abre automaticamente: se [firstOrSingleFile] for uma parte `.666NN` (ou existir
         * `arquivo.66600`), abre todas as partes em sequência; caso contrário abre o arquivo único.
         */
        fun openAuto(firstOrSingleFile: File): SeekableByteSource {
            val isPart = PART_SUFFIX.matches(firstOrSingleFile.name)
            if (!isPart && firstOrSingleFile.isFile) {
                return FileByteSource(firstOrSingleFile)
            }
            val parts = discoverParts(firstOrSingleFile)
            if (parts.isEmpty()) {
                throw IOException("Arquivo não encontrado: ${firstOrSingleFile.name}")
            }
            return if (parts.size == 1) FileByteSource(parts[0]) else MultiPartPkgSource(parts)
        }
    }
}

/** Fonte em memória útil para testes e binários pequenos. */
class ByteArrayByteSource(private val bytes: ByteArray) : SeekableByteSource {
    override val size: Long = bytes.size.toLong()

    override fun readAt(position: Long, buffer: ByteArray, offset: Int, length: Int): Int {
        require(position >= 0) { "Posição negativa: $position" }
        require(offset >= 0 && length >= 0 && offset + length <= buffer.size) { "Faixa inválida no buffer" }
        if (length == 0) return 0
        if (position >= size) return -1
        val avail = (size - position).toInt()
        val n = minOf(length, avail)
        System.arraycopy(bytes, position.toInt(), buffer, offset, n)
        return n
    }

    override fun readDirectAt(position: Long, buffer: ByteBuffer, length: Int): Int {
        require(position >= 0) { "Posição negativa: $position" }
        require(length in 0..buffer.remaining()) { "Intervalo fora dos limites do buffer" }
        if (length == 0) return 0
        if (position >= size) return -1
        val n = minOf(length, (size - position).toInt())
        buffer.put(bytes, position.toInt(), n)
        return n
    }

    override fun close() {}
}

/** Fonte lógica contínua composta por múltiplas [SeekableByteSource] (ex.: partes SAF `.66600+` ou `.iso.0+`). */
class CompositeByteSource(
    parts: List<SeekableByteSource>,
    private val ownsParts: Boolean = true,
) : SeekableByteSource {
    val parts: List<SeekableByteSource> = parts.toList()
    private val starts: LongArray
    override val size: Long

    init {
        require(this.parts.isNotEmpty()) { "Nenhuma parte informada" }
        starts = LongArray(this.parts.size)
        var acc = 0L
        for (i in this.parts.indices) {
            starts[i] = acc
            acc += this.parts[i].size
        }
        size = acc
    }

    private fun partIndexFor(position: Long): Int {
        var lo = 0
        var hi = starts.size - 1
        while (lo < hi) {
            val mid = (lo + hi + 1) ushr 1
            if (starts[mid] <= position) lo = mid else hi = mid - 1
        }
        var idx = lo
        while (idx < parts.size - 1 && position - starts[idx] >= parts[idx].size) idx++
        return idx
    }

    override fun readAt(position: Long, buffer: ByteArray, offset: Int, length: Int): Int {
        require(position >= 0) { "Posição negativa: $position" }
        require(offset >= 0 && length >= 0 && offset + length <= buffer.size) { "Faixa inválida no buffer" }
        if (length == 0) return 0
        if (position >= size) return -1
        var total = 0
        var pos = position
        var idx = partIndexFor(pos)
        while (total < length && idx < parts.size && pos < size) {
            val local = pos - starts[idx]
            val remainingInPart = parts[idx].size - local
            if (remainingInPart <= 0) {
                idx++
                continue
            }
            val want = minOf((length - total).toLong(), remainingInPart).toInt()
            val n = parts[idx].readAt(local, buffer, offset + total, want)
            if (n <= 0) break
            total += n
            pos += n
            if (n == want) idx++
        }
        return if (total == 0) -1 else total
    }

    override fun readDirectAt(position: Long, buffer: ByteBuffer, length: Int): Int {
        require(position >= 0) { "Posição negativa: $position" }
        require(length in 0..buffer.remaining()) { "Intervalo fora dos limites do buffer" }
        if (length == 0) return 0
        if (position >= size) return -1
        var total = 0
        var pos = position
        var idx = partIndexFor(pos)
        while (total < length && idx < parts.size && pos < size) {
            val local = pos - starts[idx]
            val remainingInPart = parts[idx].size - local
            if (remainingInPart <= 0) {
                idx++
                continue
            }
            val want = minOf((length - total).toLong(), remainingInPart).toInt()
            val n = parts[idx].readDirectAt(local, buffer, want)
            if (n <= 0) break
            total += n
            pos += n
            if (n == want) idx++
        }
        return if (total == 0) -1 else total
    }

    override fun close() {
        if (ownsParts) {
            parts.forEach { runCatching { it.close() } }
        }
    }
}

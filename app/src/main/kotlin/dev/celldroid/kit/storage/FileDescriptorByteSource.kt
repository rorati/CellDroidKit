package dev.celldroid.kit.storage

import android.content.ContentResolver
import android.net.Uri
import android.os.ParcelFileDescriptor
import dev.celldroid.core.io.SeekableByteSource
import java.io.FileInputStream
import java.io.FileNotFoundException
import java.nio.ByteBuffer
import java.nio.channels.FileChannel

/**
 * [SeekableByteSource] sobre um [ParcelFileDescriptor] (por exemplo, um documento aberto via SAF),
 * com leituras posicionais O(1) (`pread`) que não alteram a posição do canal: sem lock entre
 * leitores concorrentes e com leitura direta em `DirectByteBuffer` ([readDirectAt]).
 */
class FileDescriptorByteSource(
    private val pfd: ParcelFileDescriptor,
) : SeekableByteSource {
    private val input = FileInputStream(pfd.fileDescriptor)
    private val channel: FileChannel = input.channel

    override val size: Long = channel.size()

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

    @Synchronized
    override fun close() {
        runCatching { channel.close() }
        runCatching { input.close() }
        runCatching { pfd.close() }
    }

    companion object {
        /** Abre o documento [uri] somente para leitura. */
        fun openFromUri(contentResolver: ContentResolver, uri: Uri): FileDescriptorByteSource {
            val pfd = contentResolver.openFileDescriptor(uri, "r")
                ?: throw FileNotFoundException("Não foi possível abrir o arquivo selecionado")
            return try {
                FileDescriptorByteSource(pfd)
            } catch (t: Throwable) {
                runCatching { pfd.close() }
                throw t
            }
        }
    }
}

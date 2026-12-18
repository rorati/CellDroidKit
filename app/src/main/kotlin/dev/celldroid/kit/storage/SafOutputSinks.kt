package dev.celldroid.kit.storage

import android.content.Context
import android.net.Uri
import android.os.ParcelFileDescriptor
import android.provider.DocumentsContract
import android.system.Os
import android.system.OsConstants
import androidx.documentfile.provider.DocumentFile
import dev.celldroid.core.io.ChunkedOutputSink
import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.io.OutputStream
import java.nio.ByteBuffer
import java.nio.channels.FileChannel

class ChunkedOutputSinkOutputStream(
    private val sink: ChunkedOutputSink,
) : OutputStream() {
    private val oneByte = ByteArray(1)

    override fun write(b: Int) {
        oneByte[0] = b.toByte()
        sink.write(oneByte, 0, 1)
    }

    override fun write(b: ByteArray, off: Int, len: Int) {
        if (len > 0) sink.write(b, off, len)
    }
}

/** Um descritor por vez. Partes finalizadas só voltam a ser abertas para correções posicionais. */
internal class SafDocumentWriter(
    context: Context,
    index: SafDirectoryIndex,
    parent: Uri,
    val label: String,
    mimeType: String,
) : java.io.Closeable {
    private val resolver = context.contentResolver
    val document = index.createFile(parent, label, mimeType)
    private var stream: OutputStream? = null
    private var channel: FileChannel? = null
    private var scratch: ByteArray? = null
    private val seekable: Boolean
    var bytesWritten: Long = 0L
        private set

    init {
        try {
            val openedPfd = runCatching { resolver.openFileDescriptor(document, "rw") }.getOrNull()
            if (openedPfd != null) {
                try {
                    seekable = canSeek(openedPfd)
                    val out = ParcelFileDescriptor.AutoCloseOutputStream(openedPfd)
                    stream = out
                    if (seekable) channel = out.channel
                } catch (t: Throwable) {
                    runCatching { openedPfd.close() }
                    throw t
                }
            } else {
                seekable = false
                stream = resolver.openOutputStream(document, "wt")
                    ?: throw IOException("Provedor SAF recusou a gravação de '$label'.")
            }
        } catch (t: Throwable) {
            delete()
            throw t
        }
    }

    private fun canSeek(pfd: ParcelFileDescriptor): Boolean = runCatching {
        Os.lseek(pfd.fileDescriptor, 0L, OsConstants.SEEK_CUR)
    }.isSuccess

    private inline fun guarded(block: () -> Unit) {
        try {
            block()
        } catch (t: Throwable) {
            delete()
            throw t
        }
    }

    fun write(data: ByteArray, offset: Int, length: Int) = writeDirect(ByteBuffer.wrap(data, offset, length))

    fun writeDirect(buffer: ByteBuffer) = guarded {
        val out = stream ?: throw IOException("Saída SAF já fechada.")
        val remaining = buffer.remaining()
        val ch = channel
        if (ch != null) {
            writeFully(ch, buffer, bytesWritten)
        } else if (buffer.hasArray()) {
            out.write(buffer.array(), buffer.arrayOffset() + buffer.position(), remaining)
            buffer.position(buffer.limit())
        } else {
            val tmp = scratch ?: ByteArray(64 * 1024).also { scratch = it }
            while (buffer.hasRemaining()) {
                val count = minOf(tmp.size, buffer.remaining())
                buffer.get(tmp, 0, count)
                out.write(tmp, 0, count)
            }
        }
        bytesWritten += remaining
    }

    private fun writeFully(ch: FileChannel, data: ByteBuffer, offset: Long) {
        var position = offset
        while (data.hasRemaining()) {
            val n = ch.write(data, position)
            if (n <= 0) throw IOException("Falha de escrita SAF em '$label'.")
            position += n
        }
    }

    fun patchAt(localOffset: Long, data: ByteArray, dataOffset: Int, length: Int) = guarded {
        if (!seekable) throw IOException("O provedor SAF não permite escrita aleatória em '$label'.")
        val buffer = ByteBuffer.wrap(data, dataOffset, length)
        val active = channel
        if (active != null) {
            writeFully(active, buffer, localOffset)
        } else {
            val pfd = resolver.openFileDescriptor(document, "rw")
                ?: throw IOException("Não foi possível reabrir '$label'.")
            pfd.use {
                if (!canSeek(it)) throw IOException("Não foi possível reposicionar a escrita em '$label'.")
                FileOutputStream(it.fileDescriptor).use { out -> writeFully(out.channel, buffer, localOffset) }
            }
        }
    }

    override fun close() {
        val out = stream ?: return
        scratch = null
        channel = null
        stream = null
        guarded { out.use { it.flush() } }
    }

    fun delete() {
        runCatching { close() }
        runCatching { DocumentsContract.deleteDocument(resolver, document) }
    }
}

/** Destino único gravando direto em um DocumentFile ou árvore SAF (USB OTG / FAT32 / SD). */
class SafOutputSink internal constructor(
    context: Context,
    parentDir: DocumentFile,
    val fileName: String,
    mimeType: String,
    index: SafDirectoryIndex,
) : ChunkedOutputSink {
    constructor(
        context: Context,
        parentDir: DocumentFile,
        fileName: String,
        mimeType: String = "application/octet-stream",
    ) : this(context, parentDir, fileName, mimeType, SafDirectoryIndex(context))

    constructor(
        context: Context,
        treeUri: Uri,
        fileName: String,
        mimeType: String = "application/octet-stream",
    ) : this(context, resolveSafRoot(context, treeUri), fileName, mimeType)

    private val writer: SafDocumentWriter
    override val bytesWritten: Long get() = writer.bytesWritten
    override val writtenFiles: List<File> = emptyList()
    override val writtenLabels: List<String> get() = listOf(writer.label)
    override val outputDescription: String get() = "SAF: ${writer.label}"

    init {
        writer = SafDocumentWriter(context, index, parentDir.uri, fileName, mimeType)
    }

    override fun write(data: ByteArray, offset: Int, length: Int) {
        writer.write(data, offset, length)
    }

    override fun writeDirect(buffer: ByteBuffer) {
        writer.writeDirect(buffer)
    }

    override fun seekAndPatch(offset: Long, data: ByteArray) {
        require(offset >= 0L && offset + data.size <= bytesWritten) { "Patch fora dos limites gravados" }
        writer.patchAt(offset, data, 0, data.size)
    }

    override fun close() {
        writer.close()
    }

    override fun deleteAllOutputs() {
        writer.delete()
    }
}

/** Destino SAF dividido em partes FAT32 (`.66600+` ou `.iso.0+`). */
class SafFat32SplitOutputSink internal constructor(
    context: Context,
    private val rootTree: DocumentFile,
    baseName: String,
    val maxPartBytes: Long,
    val style: SafSplitStyle,
    private val mimeType: String,
    private val indexCache: SafDirectoryIndex,
) : ChunkedOutputSink {
    constructor(
        context: Context,
        rootTree: DocumentFile,
        baseName: String,
        maxPartBytes: Long,
        style: SafSplitStyle,
        mimeType: String = "application/octet-stream",
    ) : this(context, rootTree, baseName, maxPartBytes, style, mimeType, SafDirectoryIndex(context))

    constructor(
        context: Context,
        treeUri: Uri,
        baseName: String,
        maxPartBytes: Long,
        style: SafSplitStyle,
        mimeType: String = "application/octet-stream",
    ) : this(context, resolveSafRoot(context, treeUri), baseName, maxPartBytes, style, mimeType)

    private val appContext = context.applicationContext
    private val normalizedBase: String = stripSplitSuffix(baseName, style)
    private val writers = ArrayList<SafDocumentWriter>()
    private var closed = false

    override var bytesWritten: Long = 0L
        private set
    override val writtenFiles: List<File> = emptyList()
    override val writtenLabels: List<String>
        get() = writers.map { it.label }
    override val outputDescription: String
        get() = if (writers.isEmpty()) "SAF: $normalizedBase" else "SAF: ${writers.first().label} (${writers.size} parte(s))"

    init {
        require(maxPartBytes > 0L) { "Tamanho máximo da parte deve ser positivo: $maxPartBytes" }
    }

    override fun preallocate(expectedBytes: Long) {
        if (expectedBytes <= 0L) return
        val lastIndex = (expectedBytes - 1L) / maxPartBytes
        require(lastIndex < 100) { "A saída dividida excede o limite de 100 partes FAT32" }
    }

    private fun partName(index: Int): String = when (style) {
        SafSplitStyle.PKG_666XX -> "$normalizedBase.666${index.toString().padStart(2, '0')}"
        SafSplitStyle.ISO_DOT_INDEX -> "$normalizedBase.$index"
    }

    private fun writerFor(index: Int): SafDocumentWriter {
        require(index in 0..99) { "A saída dividida excede o limite de 100 partes" }
        while (writers.size <= index) {
            writers.lastOrNull()?.close()
            writers += SafDocumentWriter(appContext, indexCache, rootTree.uri, partName(writers.size), mimeType)
        }
        return writers[index]
    }

    override fun write(data: ByteArray, offset: Int, length: Int) {
        if (closed) throw IOException("Saída dividida SAF já fechada")
        if (length == 0) {
            if (writers.isEmpty()) writerFor(0)
            return
        }
        writeDirect(ByteBuffer.wrap(data, offset, length))
    }

    override fun writeDirect(buffer: ByteBuffer) {
        if (closed) throw IOException("Saída dividida SAF já fechada")
        if (!buffer.hasRemaining()) {
            if (writers.isEmpty()) writerFor(0)
            return
        }
        while (buffer.hasRemaining()) {
            val index = (bytesWritten / maxPartBytes).toInt()
            val local = bytesWritten % maxPartBytes
            val chunk = minOf(buffer.remaining().toLong(), maxPartBytes - local).toInt()
            val slice = buffer.duplicate()
            slice.limit(slice.position() + chunk)
            writerFor(index).writeDirect(slice)
            buffer.position(buffer.position() + chunk)
            bytesWritten += chunk.toLong()
        }
    }

    override fun seekAndPatch(offset: Long, data: ByteArray) {
        if (closed) throw IOException("Saída dividida SAF já fechada")
        require(offset >= 0L && offset + data.size <= bytesWritten) { "Patch fora dos limites gravados" }
        var pos = offset
        var off = 0
        while (off < data.size) {
            val index = (pos / maxPartBytes).toInt()
            val local = pos % maxPartBytes
            val chunk = minOf((data.size - off).toLong(), maxPartBytes - local).toInt()
            writerFor(index).patchAt(local, data, off, chunk)
            off += chunk
            pos += chunk.toLong()
        }
    }

    override fun close() {
        if (closed) return
        closed = true
        writers.lastOrNull()?.close()
        if (writers.isNotEmpty()) {
            for (index in writers.size..99) {
                indexCache.deleteFile(rootTree.uri, partName(index))
            }
        }
    }

    override fun deleteAllOutputs() {
        closed = true
        writers.forEach { it.delete() }
    }
}

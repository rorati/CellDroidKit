package dev.celldroid.core.io

import java.io.ByteArrayOutputStream
import java.io.File
import java.io.IOException
import java.io.InputStream
import java.nio.file.AtomicMoveNotSupportedException
import java.nio.file.Files
import java.nio.file.StandardCopyOption

/** Valida [offset, offset + size) sem somar valores vindos do arquivo. */
internal fun validSlice(offset: Long, size: Long, total: Long): Boolean =
    offset >= 0 && size >= 0 && offset <= total && size <= total - offset

internal fun InputStream.readBounded(maxBytes: Int): ByteArray {
    require(maxBytes >= 0)
    val out = ByteArrayOutputStream()
    val buffer = ByteArray(8192)
    while (true) {
        val count = read(buffer, 0, minOf(buffer.size - 1, maxBytes - out.size()) + 1)
        if (count < 0) return out.toByteArray()
        require(count > 0 && count <= maxBytes - out.size()) { "Arquivo excede o limite de leitura" }
        out.write(buffer, 0, count)
    }
}

/** Só publica o arquivo após fechar a saída. Falhas mantêm o destino anterior. */
internal inline fun <T> withTemporaryOutput(destination: File, write: (File) -> T): T {
    val dir = destination.absoluteFile.parentFile ?: throw IOException("Pasta de destino inválida")
    if (!dir.isDirectory && !dir.mkdirs()) throw IOException("Não foi possível criar a pasta de destino")
    val tmp = File.createTempFile(".pkgstudio-", ".tmp", dir)
    try {
        val result = write(tmp)
        try {
            Files.move(tmp.toPath(), destination.toPath(), StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING)
        } catch (_: AtomicMoveNotSupportedException) {
            Files.move(tmp.toPath(), destination.toPath(), StandardCopyOption.REPLACE_EXISTING)
        }
        return result
    } finally {
        tmp.delete()
    }
}

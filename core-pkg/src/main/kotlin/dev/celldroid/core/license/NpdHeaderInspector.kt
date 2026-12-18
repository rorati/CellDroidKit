package dev.celldroid.core.license

import java.io.File
import java.io.FileInputStream
import java.io.IOException
import java.nio.ByteBuffer
import java.nio.ByteOrder

/**
 * Informações públicas do cabeçalho `NPD\0` (128 bytes) de arquivos `.edat` e `.sdat`,
 * lidas em O(1) sem envolver chaves criptográficas.
 */
data class NpdHeaderInfo(
    val fileName: String,
    val version: Int,
    val licenseType: Int,
    val edatType: Int,
    val isSdat: Boolean,
    val contentId: String,
    val payloadSize: Long,
)

/** Leitor somente inspeção do cabeçalho `NPD\0` em arquivos `.edat` e `.sdat`. */
object NpdHeaderInspector {
    const val HEADER_SIZE = 128
    private const val NPD_MAGIC = 0x4E504400 // "NPD\0"

    fun inspectBytes(bytes: ByteArray, fileName: String = "content.edat"): NpdHeaderInfo {
        require(bytes.size >= HEADER_SIZE) {
            "Arquivo NPD truncado ($fileName): ${bytes.size} bytes (mínimo $HEADER_SIZE)"
        }
        val bb = ByteBuffer.wrap(bytes).order(ByteOrder.BIG_ENDIAN)
        if (bb.getInt(0x00) != NPD_MAGIC) {
            throw IllegalArgumentException("Assinatura NPD\\0 ausente em $fileName")
        }
        val version = bb.getInt(0x04)
        val licenseType = bb.getInt(0x08)
        val edatType = bb.getInt(0x0C)
        var end = 0x10 + 0x30
        for (i in 0x10 until (0x10 + 0x30)) {
            if (bytes[i] == 0.toByte()) {
                end = i
                break
            }
        }
        val cid = String(bytes, 0x10, end - 0x10, Charsets.US_ASCII).trim()
        val payloadSize = bb.getLong(0x60)
        return NpdHeaderInfo(
            fileName = fileName,
            version = version,
            licenseType = licenseType,
            edatType = edatType,
            isSdat = (edatType and 0x01) != 0,
            contentId = cid,
            payloadSize = payloadSize,
        )
    }

    fun inspectFile(file: File): NpdHeaderInfo {
        if (!file.isFile) throw IOException("Arquivo EDAT/SDAT não encontrado: ${file.name}")
        if (file.length() < HEADER_SIZE) {
            throw IllegalArgumentException("Arquivo menor que $HEADER_SIZE bytes: ${file.name}")
        }
        val head = ByteArray(HEADER_SIZE)
        FileInputStream(file).use { input ->
            var read = 0
            while (read < HEADER_SIZE) {
                val n = input.read(head, read, HEADER_SIZE - read)
                if (n < 0) break
                read += n
            }
            if (read < HEADER_SIZE) {
                throw IOException("Leitura incompleta do cabeçalho NPD de ${file.name}")
            }
        }
        return inspectBytes(head, file.name)
    }

    fun inspectFileOrNull(file: File): NpdHeaderInfo? =
        runCatching { inspectFile(file) }.getOrNull()
}

package dev.celldroid.core.sfo

import java.io.File
import java.io.FileOutputStream
import java.io.IOException

/** Resultado de [SfoFiles.writeAtomic]. */
data class SfoWriteResult(val file: File, val backupFile: File?, val bytesWritten: Int)

/** Leitura e gravação segura de `PARAM.SFO` no sistema de arquivos. */
object SfoFiles {
    const val MAX_SFO_BYTES: Long = 1L * 1024 * 1024

    fun read(file: File): SfoDocument {
        if (!file.isFile) throw IOException("Arquivo de parâmetros não encontrado: ${file.name}")
        if (file.length() > MAX_SFO_BYTES) throw IOException("Arquivo de parâmetros muito grande: ${file.name}")
        return SfoParser.parse(file.readBytes())
    }

    /**
     * Grava [document] via arquivo temporário + `fsync` + renomeação (nunca deixa um SFO pela
     * metade), com cópia `.bak` opcional do arquivo anterior.
     */
    fun writeAtomic(file: File, document: SfoDocument, backup: Boolean = true): SfoWriteResult {
        val bytes = SfoWriter.write(document)
        val dir = file.absoluteFile.parentFile ?: throw IOException("Pasta do arquivo de parâmetros inválida")
        if (!dir.isDirectory && !dir.mkdirs()) throw IOException("Não foi possível criar a pasta de destino")
        var backupFile: File? = null
        if (backup && file.isFile) {
            backupFile = File(dir, file.name + ".bak")
            file.copyTo(backupFile, overwrite = true)
        }
        val temp = File(dir, ".${file.name}.tmp")
        try {
            FileOutputStream(temp).use { out ->
                out.write(bytes)
                out.fd.sync()
            }
            if (!temp.renameTo(file)) {
                if (file.exists() && !file.delete()) throw IOException("Não foi possível substituir ${file.name}")
                if (!temp.renameTo(file)) throw IOException("Não foi possível substituir ${file.name}")
            }
        } finally {
            if (temp.exists()) temp.delete()
        }
        return SfoWriteResult(file, backupFile, bytes.size)
    }
}

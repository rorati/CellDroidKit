package dev.celldroid.isokit

import dev.celldroid.core.sfo.SfoDocument
import dev.celldroid.core.sfo.SfoParser
import java.io.File
import java.nio.file.Files
import java.nio.file.attribute.BasicFileAttributes

internal val ISO_VOL_STD_ID = byteArrayOf(0x43, 0x44, 0x30, 0x30, 0x31) // CD001
internal val DISC_SECTOR1_MAGIC = byteArrayOf(0x50, 0x6C, 0x61, 0x79, 0x53, 0x74, 0x61, 0x74, 0x69, 0x6F, 0x6E, 0x33)
internal const val DISC_ROOT_DIR = "PS3_GAME"
internal const val DISC_SFO_PATH = "PS3_GAME/PARAM.SFO"
internal const val DISC_ICON_PATH = "PS3_GAME/ICON0.PNG"
internal const val DISC_PIC1_PATH = "PS3_GAME/PIC1.PNG"
internal const val DISC_EBOOT_PATH = "PS3_GAME/USRDIR/EBOOT.BIN"
internal const val DISC_SFB_PATH = "PS3_DISC.SFB"

data class IsoFolderEntry(
    val relPath: String,
    val file: File,
    val isDirectory: Boolean,
    val size: Long,
    val parts: List<File> = emptyList(),
    val generated: ByteArray? = null,
)

data class IsoFolderValidation(
    val isValid: Boolean,
    val errors: List<String>,
    val warnings: List<String>,
    val sfo: SfoDocument?,
    val fileCount: Int,
    val totalDataBytes: Long,
    val entries: List<IsoFolderEntry>,
)

/** Validador de estrutura de pasta para criação de imagem ISO em passagem única. */
object IsoFolderValidator {
    fun validate(folder: File): IsoFolderValidation {
        checkSafePath(folder)
        if (!folder.isDirectory) {
            return IsoFolderValidation(
                isValid = false,
                errors = listOf("Pasta de origem não encontrada: ${folder.name}"),
                warnings = emptyList(),
                sfo = null,
                fileCount = 0,
                totalDataBytes = 0L,
                entries = emptyList(),
            )
        }

        val errors = ArrayList<String>()
        val warnings = ArrayList<String>()
        val collected = ArrayList<IsoFolderEntry>()
        val basePath = folder.toPath()
        var totalBytes = 0L
        var fileCount = 0

        Files.walk(basePath).use { stream ->
            val iter = stream.iterator()
            while (iter.hasNext()) {
                val p = iter.next()
                if (p == basePath) continue
                val rel = basePath.relativize(p).toString().replace('\\', '/')
                if (rel.isEmpty()) continue
                val attrs = Files.readAttributes(p, BasicFileAttributes::class.java, java.nio.file.LinkOption.NOFOLLOW_LINKS)
                require(attrs.isRegularFile || attrs.isDirectory)
                require(p.fileName.toString().none { it == 92.toChar() })
                val isDir = attrs.isDirectory
                val size = if (isDir) 0L else attrs.size()
                collected += IsoFolderEntry(rel, p.toFile(), isDir, size)
                if (!isDir) {
                    fileCount++
                    totalBytes += size
                }
            }
        }

        val sorted = collected.sortedBy { it.relPath }
        val sfoEntry = sorted.firstOrNull { !it.isDirectory && it.relPath.equals(DISC_SFO_PATH, ignoreCase = true) }
            ?: sorted.firstOrNull { !it.isDirectory && it.relPath.equals("PARAM.SFO", ignoreCase = true) }

        val parsedSfo = if (sfoEntry == null) {
            errors += "Arquivo PARAM.SFO obrigatório ausente."
            null
        } else {
            runCatching {
                require(sfoEntry.size <= IsoInspector.MAX_SFO_BYTES)
                SfoParser.parse(sfoEntry.file.readBytes())
            }
                .onFailure { errors += "PARAM.SFO inválido: ${it.message}" }
                .getOrNull()
        }

        if (sorted.none { !it.isDirectory && it.relPath.equals(DISC_SFB_PATH, ignoreCase = true) }) {
            warnings += "Metadado DISC.SFB não encontrado na raiz (opcional para aplicativos caseiros)."
        }
        if (sorted.none { !it.isDirectory && it.relPath.equals(DISC_EBOOT_PATH, ignoreCase = true) }) {
            warnings += "Executável principal USRDIR/EBOOT.BIN não encontrado."
        }
        if (fileCount == 0) {
            errors += "Nenhum arquivo encontrado na pasta de origem."
        }

        return IsoFolderValidation(
            isValid = errors.isEmpty(),
            errors = errors,
            warnings = warnings,
            sfo = parsedSfo,
            fileCount = fileCount,
            totalDataBytes = totalBytes,
            entries = sorted,
        )
    }
}

data class IsoExtent(
    val startLba: Long,
    val byteLength: Long,
)

data class IsoEntry(
    val path: String,
    val isDirectory: Boolean,
    val size: Long,
    val extents: List<IsoExtent>,
) {
    val startLba: Long get() = extents.firstOrNull()?.startLba ?: 0L
}

data class IsoInspection(
    val volumeId: String,
    val discId: String,
    val totalSize: Long,
    val sectorCount: Long,
    val partCount: Int,
    val hasJoliet: Boolean,
    val isEncrypted: Boolean,
    val encryptedRegionCount: Int,
    val sfo: SfoDocument?,
    val sfoBytes: ByteArray?,
    val icon0: ByteArray?,
    val pic1: ByteArray?,
    val entries: List<IsoEntry>,
    val sfbInfo: SfbInfo? = null,
    val systemCnfSerial: String? = null,
    val isoPlatformHint: IsoPlatformHint = IsoPlatformHint.UNKNOWN,
    val hasSfb: Boolean = entries.any { !it.isDirectory && it.path.equals(DISC_SFB_PATH, true) },
    val hasLicDat: Boolean = entries.any { !it.isDirectory && (it.path.equals(LIC_PATH, true) || it.path.equals(GAME_LIC_PATH, true)) },
    val hasUpdateDir: Boolean = entries.any { it.isDirectory && it.path.equals(UPDATE_DIR, true) },
) {
    val fileCount: Int get() = entries.count { !it.isDirectory }
    val directoryCount: Int get() = entries.count { it.isDirectory }
    val contentBytes: Long get() = entries.filter { !it.isDirectory }.sumOf { it.size }
}

data class IsoBuildResult(
    val outputFiles: List<File>,
    val outputLabels: List<String>,
    val totalSize: Long,
    val totalSectors: Long,
    val volumeId: String,
    val discId: String,
    val fileCount: Int,
)

data class IsoExtractResult(
    val extractedFiles: Int,
    val createdDirectories: Int,
    val bytesWritten: Long,
    val decrypted: Boolean,
)

data class IsoPatchResult(
    val previousVersion: String?,
    val updatedVersion: String,
    val sfoStartOffset: Long,
    val totalBytes: Long,
    val inPlace: Boolean,
    val outputLabels: List<String>,
)

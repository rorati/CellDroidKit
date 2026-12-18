package dev.celldroid.core.media

import dev.celldroid.core.service.PkgArchive
import dev.celldroid.core.service.PkgItem
import java.io.File
import java.io.FileInputStream
import java.io.IOException
import java.nio.ByteBuffer
import java.nio.ByteOrder

enum class PackageMediaKind(val label: String) {
    PNG_IMAGE("Imagem PNG"),
    AT3_AUDIO("Áudio ATRAC3"),
    PAM_VIDEO("Ícone animado PAM"),
    UNKNOWN("Desconhecido"),
}

data class PngImageInfo(
    val width: Int,
    val height: Int,
    val bitDepth: Int,
    val colorType: Int,
    val expectedWidth: Int?,
    val expectedHeight: Int?,
    val matchesRecommendedSize: Boolean?,
)

data class At3AudioInfo(
    val formatTag: Int,
    val codecLabel: String,
    val channels: Int,
    val sampleRateHz: Int,
    val byteRate: Int,
    val dataSizeBytes: Long,
    val estimatedDurationSeconds: Double?,
)

data class PamVideoInfo(
    val version: String,
    val dataStartOffsetBytes: Long,
    val streamBodyBytes: Long,
    val withinRecommendedSize: Boolean,
)

data class PackageMediaInspection(
    val slotName: String,
    val kind: PackageMediaKind,
    val sizeBytes: Long,
    val valid: Boolean,
    val pngInfo: PngImageInfo? = null,
    val at3Info: At3AudioInfo? = null,
    val pamInfo: PamVideoInfo? = null,
    val notes: List<String> = emptyList(),
)

data class PkgMediaBundleReport(
    val contentId: String,
    val items: List<PackageMediaInspection>,
) {
    val icon0: PackageMediaInspection? get() = findSlot("ICON0.PNG")
    val icon1: PackageMediaInspection? get() = findSlot("ICON1.PAM")
    val pic0: PackageMediaInspection? get() = findSlot("PIC0.PNG")
    val pic1: PackageMediaInspection? get() = findSlot("PIC1.PNG")
    val pic2: PackageMediaInspection? get() = findSlot("PIC2.PNG")
    val snd0: PackageMediaInspection? get() = findSlot("SND0.AT3")

    private fun findSlot(name: String): PackageMediaInspection? =
        items.firstOrNull { it.slotName.equals(name, ignoreCase = true) }
}

/**
 * Inspetor leve O(1) de mídias extras do pacote (`ICON0/PIC0/PIC1/PIC2.PNG`, `SND0.AT3`, `ICON1.PAM`)
 * usando apenas os primeiros bytes de cabeçalho, sem decodificação pesada de vídeo/áudio em memória.
 */
object PackageExtraMediaTools {
    private const val PREFIX_BYTES = 4096
    private const val MAX_PAM_RECOMMENDED_BYTES = 2_400_000L
    private const val MAX_AT3_RECOMMENDED_BYTES = 2_400_000L

    private val PNG_SIG = byteArrayOf(0x89.toByte(), 0x50, 0x4E, 0x47, 0x0D, 0x0A, 0x1A, 0x0A)
    private val RECOMMENDED_PNG_SIZES = mapOf(
        "ICON0.PNG" to (320 to 176),
        "PIC0.PNG" to (1000 to 560),
        "PIC1.PNG" to (1920 to 1080),
        "PIC2.PNG" to (310 to 250),
    )
    private val KNOWN_MEDIA_SLOTS = setOf(
        "ICON0.PNG",
        "ICON1.PAM",
        "PIC0.PNG",
        "PIC1.PNG",
        "PIC2.PNG",
        "SND0.AT3",
    )

    fun inspectFile(file: File, slotName: String = file.name): PackageMediaInspection {
        if (!file.isFile) throw IOException("Arquivo de mídia não encontrado: ${file.name}")
        val size = file.length()
        val toRead = minOf(size, PREFIX_BYTES.toLong()).toInt()
        val prefix = ByteArray(toRead)
        if (toRead > 0) {
            FileInputStream(file).use { fis ->
                var off = 0
                while (off < toRead) {
                    val r = fis.read(prefix, off, toRead - off)
                    if (r <= 0) break
                    off += r
                }
            }
        }
        return inspectBytes(prefix, size, slotName)
    }

    fun inspectPkgMedia(pkgFile: File): PkgMediaBundleReport =
        PkgArchive.open(pkgFile).use { inspectArchiveMedia(it) }

    fun inspectArchiveMedia(archive: PkgArchive): PkgMediaBundleReport {
        val inspected = ArrayList<PackageMediaInspection>()
        val candidates = archive.items.filter { !it.isDirectory && isMediaSlot(it) }
        for (item in candidates) {
            val slot = item.path.substringAfterLast('/')
            val prefix = archive.readItemPrefix(item, PREFIX_BYTES)
            inspected += inspectBytes(prefix, item.size, slot)
        }
        return PkgMediaBundleReport(archive.header.contentId, inspected)
    }

    fun inspectBytes(prefixOrFull: ByteArray, totalSizeBytes: Long = prefixOrFull.size.toLong(), slotName: String): PackageMediaInspection {
        val upper = slotName.substringAfterLast('/').uppercase()
        return when {
            upper.endsWith(".PNG") -> inspectPng(prefixOrFull, totalSizeBytes, upper)
            upper.endsWith(".AT3") -> inspectAt3(prefixOrFull, totalSizeBytes, upper)
            upper.endsWith(".PAM") -> inspectPam(prefixOrFull, totalSizeBytes, upper)
            else -> PackageMediaInspection(slotName, PackageMediaKind.UNKNOWN, totalSizeBytes, valid = false, notes = listOf("Extensão desconhecida"))
        }
    }

    private fun inspectPng(bytes: ByteArray, totalSize: Long, slotName: String): PackageMediaInspection {
        val notes = ArrayList<String>()
        if (bytes.size < 26 || !matchesSig(bytes, PNG_SIG)) {
            return PackageMediaInspection(slotName, PackageMediaKind.PNG_IMAGE, totalSize, valid = false, notes = listOf("Cabeçalho PNG inválido"))
        }
        val ihdrTag = String(bytes, 12, 4, Charsets.US_ASCII)
        if (ihdrTag != "IHDR") {
            return PackageMediaInspection(slotName, PackageMediaKind.PNG_IMAGE, totalSize, valid = false, notes = listOf("Bloco IHDR ausente no PNG"))
        }
        val bb = ByteBuffer.wrap(bytes).order(ByteOrder.BIG_ENDIAN)
        val width = bb.getInt(16)
        val height = bb.getInt(20)
        val bitDepth = bytes[24].toInt() and 0xFF
        val colorType = bytes[25].toInt() and 0xFF
        val valid = width > 0 && height > 0
        val expected = RECOMMENDED_PNG_SIZES[slotName]
        val matches = expected?.let { (w, h) -> width == w && height == h }
        if (expected != null && matches == false) {
            notes += "Dimensão atual ${width}x${height}; recomendado ${expected.first}x${expected.second}"
        }
        return PackageMediaInspection(
            slotName = slotName,
            kind = PackageMediaKind.PNG_IMAGE,
            sizeBytes = totalSize,
            valid = valid,
            pngInfo = PngImageInfo(width, height, bitDepth, colorType, expected?.first, expected?.second, matches),
            notes = notes,
        )
    }

    private fun inspectAt3(bytes: ByteArray, totalSize: Long, slotName: String): PackageMediaInspection {
        val notes = ArrayList<String>()
        if (bytes.size < 36 ||
            bytes[0] != 'R'.code.toByte() || bytes[1] != 'I'.code.toByte() ||
            bytes[2] != 'F'.code.toByte() || bytes[3] != 'F'.code.toByte() ||
            bytes[8] != 'W'.code.toByte() || bytes[9] != 'A'.code.toByte() ||
            bytes[10] != 'V'.code.toByte() || bytes[11] != 'E'.code.toByte()
        ) {
            return PackageMediaInspection(slotName, PackageMediaKind.AT3_AUDIO, totalSize, valid = false, notes = listOf("Contêiner RIFF/WAVE inválido"))
        }

        val bb = ByteBuffer.wrap(bytes).order(ByteOrder.LITTLE_ENDIAN)
        var pos = 12
        var formatTag = 0
        var channels = 0
        var sampleRate = 0
        var byteRate = 0
        var dataSize = 0L
        var foundFmt = false

        while (pos + 8 <= bytes.size) {
            val id = String(bytes, pos, 4, Charsets.US_ASCII)
            val chunkSize = bb.getInt(pos + 4).toLong() and 0xFFFFFFFFL
            val chunkStart = pos + 8
            if (id == "fmt " && chunkStart + 16 <= bytes.size) {
                foundFmt = true
                formatTag = bb.getShort(chunkStart).toInt() and 0xFFFF
                channels = bb.getShort(chunkStart + 2).toInt() and 0xFFFF
                sampleRate = bb.getInt(chunkStart + 4)
                byteRate = bb.getInt(chunkStart + 8)
            } else if (id == "data") {
                dataSize = chunkSize
            }
            val padded = (chunkSize + 1L) and 1L.inv()
            val next = chunkStart + padded
            if (next <= pos || next > Int.MAX_VALUE) break
            pos = next.toInt()
        }

        if (!foundFmt) {
            return PackageMediaInspection(slotName, PackageMediaKind.AT3_AUDIO, totalSize, valid = false, notes = listOf("Bloco fmt ausente no arquivo AT3"))
        }
        val codecLabel = when (formatTag) {
            0x0270 -> "ATRAC3"
            0xFFFE -> "ATRAC3plus (Extensible)"
            0x0001 -> "PCM"
            else -> "Formato 0x%04X".format(formatTag)
        }
        val duration = if (byteRate > 0 && dataSize > 0L) dataSize.toDouble() / byteRate.toDouble() else null
        if (totalSize > MAX_AT3_RECOMMENDED_BYTES) {
            notes += "Arquivo AT3 excede o limite típico de 2,4 MB para música de prévia"
        }
        return PackageMediaInspection(
            slotName = slotName,
            kind = PackageMediaKind.AT3_AUDIO,
            sizeBytes = totalSize,
            valid = true,
            at3Info = At3AudioInfo(formatTag, codecLabel, channels, sampleRate, byteRate, dataSize, duration),
            notes = notes,
        )
    }

    private fun inspectPam(bytes: ByteArray, totalSize: Long, slotName: String): PackageMediaInspection {
        val notes = ArrayList<String>()
        if (bytes.size < 16 ||
            bytes[0] != 'P'.code.toByte() || bytes[1] != 'A'.code.toByte() ||
            bytes[2] != 'M'.code.toByte() || bytes[3] != 'F'.code.toByte()
        ) {
            return PackageMediaInspection(slotName, PackageMediaKind.PAM_VIDEO, totalSize, valid = false, notes = listOf("Assinatura PAMF ausente em $slotName"))
        }
        val version = String(bytes, 4, 4, Charsets.US_ASCII).trim('\u0000')
        val bb = ByteBuffer.wrap(bytes).order(ByteOrder.BIG_ENDIAN)
        val startSector = bb.getInt(8).toLong() and 0xFFFFFFFFL
        val bodySectors = bb.getInt(12).toLong() and 0xFFFFFFFFL
        val withinLimit = totalSize <= MAX_PAM_RECOMMENDED_BYTES
        if (!withinLimit) {
            notes += "Ícone animado excede o limite recomendado de 2,4 MB"
        }
        return PackageMediaInspection(
            slotName = slotName,
            kind = PackageMediaKind.PAM_VIDEO,
            sizeBytes = totalSize,
            valid = true,
            pamInfo = PamVideoInfo(
                version = version,
                dataStartOffsetBytes = startSector * 2048L,
                streamBodyBytes = bodySectors * 2048L,
                withinRecommendedSize = withinLimit,
            ),
            notes = notes,
        )
    }

    private fun isMediaSlot(item: PkgItem): Boolean {
        val rel = item.path
        if ('/' in rel) return false
        return rel.uppercase() in KNOWN_MEDIA_SLOTS
    }

    private fun matchesSig(buf: ByteArray, sig: ByteArray): Boolean {
        if (buf.size < sig.size) return false
        for (i in sig.indices) if (buf[i] != sig[i]) return false
        return true
    }
}

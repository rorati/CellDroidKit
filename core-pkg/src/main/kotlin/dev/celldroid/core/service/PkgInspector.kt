package dev.celldroid.core.service

import dev.celldroid.core.crypto.JvmPkgCryptoEngine
import dev.celldroid.core.crypto.PkgCryptoEngine
import dev.celldroid.core.format.PkgClassification
import dev.celldroid.core.format.PkgContentClassifier
import dev.celldroid.core.format.PkgExtHeader
import dev.celldroid.core.format.PkgHeader
import dev.celldroid.core.format.PkgMetadataEntry
import dev.celldroid.core.io.SeekableByteSource
import dev.celldroid.core.sfo.SfoDocument
import dev.celldroid.core.sfo.SfoParser
import java.io.File

/** Resultado da inspeção rápida de um pacote. */
data class PkgInspection(
    val header: PkgHeader,
    val extHeader: PkgExtHeader?,
    val metadata: List<PkgMetadataEntry>,
    val items: List<PkgItem>,
    val sourceSize: Long,
    val partCount: Int,
    val sfo: SfoDocument?,
    val sfoBytes: ByteArray?,
    val icon0: ByteArray?,
    val pic1: ByteArray?,
) {
    val fileCount: Int get() = items.count { !it.isDirectory }
    val directoryCount: Int get() = items.count { it.isDirectory }
    val contentBytes: Long get() = items.filter { !it.isDirectory }.sumOf { it.size }
    val isCustomPath: Boolean get() = items.any { it.isCustomPath }
    val isSplit: Boolean get() = partCount > 1
    val contentType: Int? get() = metadata.firstOrNull { it.type == PkgMetadataEntry.TYPE_CONTENT_TYPE }?.intValue
    val drmType: Int? get() = metadata.firstOrNull { it.type == PkgMetadataEntry.TYPE_DRM_TYPE }?.intValue
    val packageType: Int? get() = metadata.firstOrNull { it.type == PkgMetadataEntry.TYPE_PACKAGE_TYPE }?.intValue
    val installDirectory: String?
        get() = metadata.firstOrNull { it.type == PkgMetadataEntry.TYPE_INSTALL_DIRECTORY }
            ?.value?.let { String(it, Charsets.UTF_8).trimEnd('\u0000') }
            ?.takeIf { it.isNotEmpty() }
    val hasC00: Boolean
        get() = items.any { it.path.equals("C00", ignoreCase = true) || it.path.startsWith("C00/", ignoreCase = true) }
    val hasTropdir: Boolean
        get() = items.any {
            it.path.equals("TROPDIR", ignoreCase = true) ||
                it.path.startsWith("TROPDIR/", ignoreCase = true) ||
                it.path.startsWith("USRDIR/TROPDIR/", ignoreCase = true)
        }
    val classification: PkgClassification get() = PkgContentClassifier.classify(this)
}

/**
 * Inspeção em O(1) relativo ao tamanho do pacote: lê cabeçalho, metadados, tabela de itens e
 * descriptografa apenas `PARAM.SFO`, `ICON0.PNG` e `PIC1.PNG`.
 */
class PkgInspector(private val engine: PkgCryptoEngine = JvmPkgCryptoEngine()) {

    fun inspect(file: File, listener: TaskProgressListener? = null): PkgInspection =
        PkgArchive.open(file, engine).use { inspect(it, listener) }

    fun inspect(source: SeekableByteSource, listener: TaskProgressListener? = null): PkgInspection =
        PkgArchive.open(source, engine, ownsSource = false).use { inspect(it, listener) }

    fun inspect(archive: PkgArchive, listener: TaskProgressListener? = null): PkgInspection {
        listener?.onProgress(TaskProgress(TaskStage.INSPECTING, 0, 3, "cabeçalho"))
        val sfoItem = rootItem(archive, "PARAM.SFO")
        val sfoBytes = sfoItem?.let { runCatching { archive.readItemBytes(it, MAX_SFO) }.getOrNull() }
        val sfo = sfoBytes?.let { runCatching { SfoParser.parse(it) }.getOrNull() }
        listener?.onProgress(TaskProgress(TaskStage.INSPECTING, 1, 3, "PARAM.SFO"))
        val icon = rootItem(archive, "ICON0.PNG")?.let { runCatching { archive.readItemBytes(it, MAX_IMAGE) }.getOrNull() }
        listener?.onProgress(TaskProgress(TaskStage.INSPECTING, 2, 3, "ICON0.PNG"))
        val pic1 = rootItem(archive, "PIC1.PNG")?.let { runCatching { archive.readItemBytes(it, MAX_IMAGE) }.getOrNull() }
        listener?.onProgress(TaskProgress(TaskStage.INSPECTING, 3, 3, "PIC1.PNG"))
        return PkgInspection(
            header = archive.header,
            extHeader = archive.extHeader,
            metadata = archive.metadata,
            items = archive.items,
            sourceSize = archive.source.size,
            partCount = archive.partCount,
            sfo = sfo,
            sfoBytes = sfoBytes,
            icon0 = icon,
            pic1 = pic1,
        )
    }

    private fun rootItem(archive: PkgArchive, name: String): PkgItem? =
        archive.items.firstOrNull { !it.isDirectory && it.rawName.equals(name, ignoreCase = true) }

    companion object {
        const val MAX_SFO: Long = 1L * 1024 * 1024
        const val MAX_IMAGE: Long = 16L * 1024 * 1024
    }
}

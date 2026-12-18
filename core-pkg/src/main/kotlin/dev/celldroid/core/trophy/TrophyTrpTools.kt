package dev.celldroid.core.trophy

import dev.celldroid.core.crypto.JvmPkgCryptoEngine
import dev.celldroid.core.crypto.PkgCryptoEngine
import dev.celldroid.core.io.DirectoryExtractionTarget
import dev.celldroid.core.io.ExtractionTarget
import dev.celldroid.core.io.validSlice
import dev.celldroid.core.io.withTemporaryOutput
import dev.celldroid.core.service.CancellationToken
import dev.celldroid.core.service.TaskProgress
import dev.celldroid.core.service.TaskProgressListener
import dev.celldroid.core.service.TaskStage
import dev.celldroid.core.xml.SafeXmlParser
import dev.celldroid.core.zip.ZipArchiveTools
import java.io.File
import java.io.IOException
import java.io.RandomAccessFile
import java.nio.ByteBuffer
import java.nio.ByteOrder
import org.w3c.dom.Element

enum class TrophyGrade(val code: String, val label: String) {
    PLATINUM("P", "Platina"),
    GOLD("G", "Ouro"),
    SILVER("S", "Prata"),
    BRONZE("B", "Bronze"),
    ;

    companion object {
        fun fromCode(code: String?): TrophyGrade = when (code?.trim()?.uppercase()) {
            "P" -> PLATINUM
            "G" -> GOLD
            "S" -> SILVER
            else -> BRONZE
        }
    }
}

data class TrophyDefinition(
    val id: Int,
    val grade: TrophyGrade,
    val hidden: Boolean,
    val name: String,
    val detail: String,
    val groupId: Int = 0,
)

data class TrophyConfigMetadata(
    val npCommId: String?,
    val trophySetVersion: String?,
    val titleName: String?,
    val titleDetail: String?,
    val trophies: List<TrophyDefinition>,
) {
    val totalCount: Int get() = trophies.size
    val platinumCount: Int get() = trophies.count { it.grade == TrophyGrade.PLATINUM }
    val goldCount: Int get() = trophies.count { it.grade == TrophyGrade.GOLD }
    val silverCount: Int get() = trophies.count { it.grade == TrophyGrade.SILVER }
    val bronzeCount: Int get() = trophies.count { it.grade == TrophyGrade.BRONZE }
}

data class TrophyTrpEntryInfo(
    val name: String,
    val offset: Long,
    val sizeBytes: Long,
)

data class TrophyTrpInputEntry(
    val name: String,
    val bytes: ByteArray,
    val file: File? = null,
) {
    constructor(name: String, file: File) : this(name, ByteArray(0), file)

    init {
        require(file == null || (file.isFile && bytes.isEmpty())) { "Origem de troféu inválida" }
    }

    internal val size: Long get() = file?.length() ?: bytes.size.toLong()
    internal fun open() = file?.inputStream() ?: bytes.inputStream()

    override fun equals(other: Any?): Boolean =
        this === other || (other is TrophyTrpInputEntry && name == other.name && file == other.file && bytes.contentEquals(other.bytes))

    override fun hashCode(): Int = (name.hashCode() * 31 + bytes.contentHashCode()) * 31 + file.hashCode()
}

data class TrophyTrpInspectionResult(
    val fileName: String,
    val version: Int,
    val fileSizeBytes: Long,
    val declaredFileSizeBytes: Long,
    val entryCount: Int,
    val headerSha1Hex: String?,
    val entries: List<TrophyTrpEntryInfo>,
    val configMetadata: TrophyConfigMetadata?,
)

data class TrophyTrpExtractResult(
    val extractedFiles: Int,
    val totalBytesWritten: Long,
    val extractedPaths: List<String>,
)

/**
 * Inspetor, extrator e construtor de arquivos `TROPHY.TRP` (`0xDCA24D00` Big-Endian),
 * incluindo parsing XXE-seguro de `TROPCONF.SFM`/`TROP.SFM` e cálculo SHA-1 de cabeçalho.
 */
object TrophyTrpTools {
    const val TRP_MAGIC = 0xDCA24D00.toInt()
    const val HEADER_SIZE = 0x40
    const val ENTRY_SIZE = 0x40
    const val ENTRY_NAME_BYTES = 32
    private const val STREAM_BUFFER_BYTES = 128 * 1024
    private const val MAX_CONFIG_XML_BYTES = 2 * 1024 * 1024

    fun inspect(trpFile: File): TrophyTrpInspectionResult {
        if (!trpFile.isFile) throw IOException("Arquivo TROPHY.TRP não encontrado: ${trpFile.name}")
        val actualSize = trpFile.length()
        require(actualSize >= HEADER_SIZE) { "Arquivo .trp truncado (${trpFile.name})" }

        RandomAccessFile(trpFile, "r").use { raf ->
            val hdr = ByteArray(HEADER_SIZE)
            raf.seek(0L)
            raf.readFully(hdr)
            val bb = ByteBuffer.wrap(hdr).order(ByteOrder.BIG_ENDIAN)
            val magic = bb.getInt(0x00)
            require(magic == TRP_MAGIC) { "Assinatura TROPHY.TRP inválida em ${trpFile.name}" }

            val version = bb.getInt(0x04)
            val declaredSize = bb.getLong(0x08)
            val entryCount = bb.getInt(0x10)
            val entrySize = bb.getInt(0x14)
            require(entryCount in 0..10_000) { "Quantidade inválida de entradas no arquivo .trp: $entryCount" }
            require(entrySize in ENTRY_SIZE..512) { "Tamanho de entrada inválido no arquivo .trp: $entrySize" }

            val tableEnd = HEADER_SIZE + entryCount.toLong() * entrySize
            require(tableEnd <= actualSize) { "Tabela de troféus truncada" }
            val sha1Bytes = hdr.copyOfRange(0x1C, 0x30)
            val sha1Hex = if (version >= 2 && sha1Bytes.any { it != 0.toByte() }) {
                sha1Bytes.joinToString("") { "%02x".format(it.toInt() and 0xFF) }
            } else {
                null
            }

            val entries = ArrayList<TrophyTrpEntryInfo>(entryCount)
            val row = ByteArray(entrySize)
            for (i in 0 until entryCount) {
                raf.seek(HEADER_SIZE.toLong() + i.toLong() * entrySize.toLong())
                raf.readFully(row)
                val eb = ByteBuffer.wrap(row).order(ByteOrder.BIG_ENDIAN)
                var nul = 0
                while (nul < ENTRY_NAME_BYTES && row[nul] != 0.toByte()) nul++
                val rawName = String(row, 0, nul, Charsets.UTF_8)
                val cleanName = ZipArchiveTools.sanitizeEntryPath(rawName)
                val offset = eb.getLong(0x20)
                val size = eb.getLong(0x28)
                require(offset >= tableEnd && validSlice(offset, size, actualSize)) {
                    "Entrada .trp fora dos limites: $cleanName"
                }
                entries += TrophyTrpEntryInfo(cleanName, offset, size)
            }

            val configEntry = entries.firstOrNull { it.name.equals("TROPCONF.SFM", ignoreCase = true) }
                ?: entries.firstOrNull { it.name.equals("TROP.SFM", ignoreCase = true) }
            val configMeta = if (configEntry != null && configEntry.sizeBytes <= MAX_CONFIG_XML_BYTES) {
                val xmlBytes = ByteArray(configEntry.sizeBytes.toInt())
                raf.seek(configEntry.offset)
                raf.readFully(xmlBytes)
                runCatching { parseConfigSfm(String(xmlBytes, Charsets.UTF_8)) }.getOrNull()
            } else {
                null
            }

            return TrophyTrpInspectionResult(
                fileName = trpFile.name,
                version = version,
                fileSizeBytes = actualSize,
                declaredFileSizeBytes = declaredSize,
                entryCount = entryCount,
                headerSha1Hex = sha1Hex,
                entries = entries,
                configMetadata = configMeta,
            )
        }
    }

    fun readEntryBytes(trpFile: File, entryName: String): ByteArray {
        val inspection = inspect(trpFile)
        val entry = inspection.entries.firstOrNull { it.name.equals(entryName, ignoreCase = true) }
            ?: throw IOException("Entrada não encontrada em ${trpFile.name}: $entryName")
        require(entry.sizeBytes <= 64L * 1024L * 1024L) { "Entrada excede limite em memória: $entryName" }
        val out = ByteArray(entry.sizeBytes.toInt())
        RandomAccessFile(trpFile, "r").use { raf ->
            raf.seek(entry.offset)
            raf.readFully(out)
        }
        return out
    }

    fun extractAll(
        trpFile: File,
        outputDir: File,
        cancellation: CancellationToken = CancellationToken.NONE,
        listener: TaskProgressListener? = null,
    ): TrophyTrpExtractResult = extractToTarget(trpFile, DirectoryExtractionTarget(outputDir), cancellation, listener)

    fun extractToTarget(
        trpFile: File,
        target: ExtractionTarget,
        cancellation: CancellationToken = CancellationToken.NONE,
        listener: TaskProgressListener? = null,
    ): TrophyTrpExtractResult {
        val inspection = inspect(trpFile)
        val entries = inspection.entries
        val totalExpected = entries.sumOf { it.sizeBytes }
        var totalWritten = 0L
        val extractedPaths = ArrayList<String>(entries.size)
        val buffer = ByteArray(STREAM_BUFFER_BYTES)

        try {
            target.prepare(entries.map { it.name to false }, includeManifest = false)
            RandomAccessFile(trpFile, "r").use { raf ->
                for ((idx, entry) in entries.withIndex()) {
                    cancellation.throwIfCancelled()
                    raf.seek(entry.offset)
                    target.openFile(entry.name, entry.sizeBytes).use { handle ->
                        var remaining = entry.sizeBytes
                        while (remaining > 0L) {
                            cancellation.throwIfCancelled()
                            val n = raf.read(buffer, 0, minOf(buffer.size.toLong(), remaining).toInt())
                            if (n <= 0) throw IOException("Dados .trp truncados em ${entry.name}")
                            handle.writeFully(ByteBuffer.wrap(buffer, 0, n))
                            remaining -= n.toLong()
                            totalWritten += n.toLong()
                            listener?.onProgress(
                                TaskProgress(TaskStage.UNPACKING, totalWritten, totalExpected, entry.name, idx, entries.size),
                            )
                        }
                    }
                    extractedPaths += entry.name
                }
            }
            return TrophyTrpExtractResult(entries.size, totalWritten, extractedPaths)
        } catch (t: Throwable) {
            target.cleanupPartial()
            throw t
        }
    }

    fun build(
        entries: List<TrophyTrpInputEntry>,
        outputFile: File,
        version: Int = 2,
        engine: PkgCryptoEngine = JvmPkgCryptoEngine(),
        cancellation: CancellationToken = CancellationToken.NONE,
        listener: TaskProgressListener? = null,
    ): TrophyTrpInspectionResult {
        require(entries.size in 1..10_000) { "Informe de 1 a 10.000 entradas para montar TROPHY.TRP" }
        val normalized = entries.map { entry ->
            val safe = ZipArchiveTools.sanitizeEntryPath(entry.name)
            val nameBytes = safe.toByteArray(Charsets.UTF_8)
            require(nameBytes.size < ENTRY_NAME_BYTES) {
                "Nome da entrada excede ${ENTRY_NAME_BYTES - 1} bytes: $safe"
            }
            safe to entry
        }
        val dupCheck = HashSet<String>()
        for ((name, _) in normalized) {
            require(dupCheck.add(name.uppercase())) { "Entrada duplicada em TROPHY.TRP: $name" }
        }

        val tableSize = normalized.size.toLong() * ENTRY_SIZE.toLong()
        var dataCursor = align16(HEADER_SIZE.toLong() + tableSize)
        val tableBytes = ByteArray(tableSize.toInt())
        val eb = ByteBuffer.wrap(tableBytes).order(ByteOrder.BIG_ENDIAN)
        for ((i, pair) in normalized.withIndex()) {
            cancellation.throwIfCancelled()
            val (name, data) = pair
            val size = data.size
            require(validSlice(dataCursor, size, Long.MAX_VALUE - 15)) { "Tamanho de troféu inválido" }
            val rowOff = i * ENTRY_SIZE
            val nb = name.toByteArray(Charsets.UTF_8)
            System.arraycopy(nb, 0, tableBytes, rowOff, nb.size)
            eb.putLong(rowOff + 0x20, dataCursor)
            eb.putLong(rowOff + 0x28, size)
            dataCursor += align16(size)
        }
        val totalSize = dataCursor

        val hdr = ByteArray(HEADER_SIZE)
        val hb = ByteBuffer.wrap(hdr).order(ByteOrder.BIG_ENDIAN)
        hb.putInt(0x00, TRP_MAGIC)
        hb.putInt(0x04, version)
        hb.putLong(0x08, totalSize)
        hb.putInt(0x10, normalized.size)
        hb.putInt(0x14, ENTRY_SIZE)
        hb.putInt(0x18, 0)

        val digest = if (version >= 2) engine.newStreamingSha1() else null
        val buffer = ByteArray(STREAM_BUFFER_BYTES)
        withTemporaryOutput(outputFile) { tmp ->
            RandomAccessFile(tmp, "rw").use { out ->
                fun emit(data: ByteArray, length: Int = data.size) {
                    var pos = 0
                    while (pos < length) {
                        cancellation.throwIfCancelled()
                        val count = minOf(STREAM_BUFFER_BYTES, length - pos)
                        out.write(data, pos, count)
                        digest?.update(data, pos, count)
                        pos += count
                    }
                }
                emit(hdr)
                emit(tableBytes)
                val padding = ByteArray(16)
                for ((idx, pair) in normalized.withIndex()) {
                    val (name, entry) = pair
                    var remaining = eb.getLong(idx * ENTRY_SIZE + 0x28)
                    entry.open().use { input ->
                        while (remaining > 0) {
                            cancellation.throwIfCancelled()
                            val n = input.read(buffer, 0, minOf(buffer.size.toLong(), remaining).toInt())
                            if (n <= 0) throw IOException("Entrada de troféu truncada")
                            emit(buffer, n)
                            remaining -= n
                            listener?.onProgress(TaskProgress(TaskStage.PACKING, out.filePointer, totalSize, name, idx, normalized.size))
                        }
                        if (input.read() != -1) throw IOException("Tamanho da entrada de troféu mudou")
                    }
                    emit(padding, (align16(out.filePointer) - out.filePointer).toInt())
                    listener?.onProgress(TaskProgress(TaskStage.PACKING, out.filePointer, totalSize, name, idx + 1, normalized.size))
                }
                cancellation.throwIfCancelled()
                if (digest != null) {
                    out.seek(0x1C)
                    out.write(digest.doFinal())
                }
                out.fd.sync()
            }
        }
        return inspect(outputFile)
    }

    fun encodeConfigSfm(metadata: TrophyConfigMetadata): String = buildString {
        fun tag(key: String, text: String?) {
            if (text == null) return
            val escaped = text.replace("&", "&amp;").replace("<", "&lt;").replace(">", "&gt;")
            appendLine("<$key>$escaped</$key>")
        }
        appendLine("<?xml version=\"1.0\" encoding=\"UTF-8\"?>")
        appendLine("<trophyconf version=\"1.1\">")
        tag("npcommid", metadata.npCommId)
        tag("trophyset-version", metadata.trophySetVersion)
        tag("title-name", metadata.titleName)
        tag("title-detail", metadata.titleDetail)
        for (trophy in metadata.trophies) {
            val hidden = if (trophy.hidden) "yes" else "no"
            appendLine("""<trophy id="${trophy.id}" ttype="${trophy.grade.code}" hidden="$hidden" gid="${trophy.groupId}">""")
            tag("name", trophy.name)
            tag("detail", trophy.detail)
            appendLine("</trophy>")
        }
        appendLine("</trophyconf>")
    }

    fun parseConfigSfm(xml: String): TrophyConfigMetadata {
        val doc = SafeXmlParser.parse(xml, MAX_CONFIG_XML_BYTES)
        val root = doc.documentElement

        fun firstTagText(name: String): String? {
            val nodes = root.getElementsByTagName(name)
            return if (nodes.length > 0) nodes.item(0)?.textContent?.trim()?.takeIf { it.isNotEmpty() } else null
        }

        val trophyNodes = root.getElementsByTagName("trophy")
        val trophies = ArrayList<TrophyDefinition>(trophyNodes.length)
        for (i in 0 until trophyNodes.length) {
            val el = trophyNodes.item(i) as? Element ?: continue
            val id = el.getAttribute("id").trim().toIntOrNull() ?: i
            val ttype = el.getAttribute("ttype").trim()
            val hidden = el.getAttribute("hidden").equals("yes", ignoreCase = true) ||
                el.getAttribute("hidden").equals("true", ignoreCase = true)
            val gid = el.getAttribute("gid").trim().toIntOrNull() ?: 0
            val name = el.getElementsByTagName("name").let { nl ->
                if (nl.length > 0) nl.item(0).textContent?.trim().orEmpty() else ""
            }
            val detail = el.getElementsByTagName("detail").let { nl ->
                if (nl.length > 0) nl.item(0).textContent?.trim().orEmpty() else ""
            }
            trophies += TrophyDefinition(id, TrophyGrade.fromCode(ttype), hidden, name, detail, gid)
        }

        return TrophyConfigMetadata(
            npCommId = firstTagText("npcommid"),
            trophySetVersion = firstTagText("trophyset-version") ?: firstTagText("trophy-set-version"),
            titleName = firstTagText("title-name"),
            titleDetail = firstTagText("title-detail"),
            trophies = trophies,
        )
    }

    private fun align16(v: Long): Long = (v + 15L) and 15L.inv()
}

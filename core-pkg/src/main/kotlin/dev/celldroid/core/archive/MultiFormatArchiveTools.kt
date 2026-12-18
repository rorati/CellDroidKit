package dev.celldroid.core.archive

import dev.celldroid.core.io.ExtractionTarget
import dev.celldroid.core.io.validSlice
import dev.celldroid.core.service.CancellationToken
import dev.celldroid.core.service.TaskProgress
import dev.celldroid.core.service.TaskProgressListener
import dev.celldroid.core.service.TaskStage
import dev.celldroid.core.zip.ZipArchiveTools
import dev.celldroid.core.zip.ZipInnerKind
import java.io.EOFException
import java.io.File
import java.io.FileInputStream
import java.io.IOException
import java.io.RandomAccessFile
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.zip.CRC32
import org.apache.commons.compress.archivers.sevenz.SevenZArchiveEntry
import org.apache.commons.compress.archivers.sevenz.SevenZFile
import org.apache.commons.compress.archivers.zip.ZipFile

enum class ArchiveFormat(val label: String) {
    ZIP("ZIP"),
    SEVEN_Z("7-Zip"),
    RAR4("RAR4"),
    RAR5("RAR5"),
    UNKNOWN("Desconhecido"),
}

data class MultiArchiveEntryInfo(
    val path: String,
    val isDirectory: Boolean,
    val compressedSize: Long,
    val uncompressedSize: Long,
    val kind: ZipInnerKind,
    val compressionMethod: String,
    val isEncrypted: Boolean = false,
    val isSolid: Boolean = false,
)

data class MultiArchiveInspectionResult(
    val fileName: String,
    val format: ArchiveFormat,
    val archiveSizeBytes: Long,
    val entries: List<MultiArchiveEntryInfo>,
    val totalUncompressedBytes: Long,
    val hasEncryptedEntries: Boolean,
    val canExtractAll: Boolean,
    val extractionNote: String? = null,
    val pkgCount: Int = 0,
    val isoCount: Int = 0,
    val romCount: Int = 0,
)

data class MultiArchiveExtractResult(
    val format: ArchiveFormat,
    val extractedFiles: Int,
    val skippedUnsupportedFiles: Int,
    val totalBytesWritten: Long,
    val extractedNames: List<String>,
)

/**
 * Ferramenta multi-formato compatível com GPL-3.0 para inspecionar e extrair arquivos
 * `.zip`, `.7z` (Apache Commons Compress + XZ) e `.rar` (parser RAR4/RAR5 original com
 * suporte a extração STORE `-m0`, sem bibliotecas proprietárias UnRAR).
 */
object MultiFormatArchiveTools {
    private const val BUFFER_BYTES = 128 * 1024
    private const val MAX_RAR_HEADER_BYTES = 2 * 1024 * 1024

    private val SIG_7Z = byteArrayOf(0x37, 0x7A, 0xBC.toByte(), 0xAF.toByte(), 0x27, 0x1C)
    private val SIG_RAR4 = byteArrayOf(0x52, 0x61, 0x72, 0x21, 0x1A, 0x07, 0x00)
    private val SIG_RAR5 = byteArrayOf(0x52, 0x61, 0x72, 0x21, 0x1A, 0x07, 0x01, 0x00)

    fun detectFormat(file: File): ArchiveFormat {
        if (!file.isFile || file.length() < 4L) return ArchiveFormat.UNKNOWN
        val head = ByteArray(8)
        val n = FileInputStream(file).use { it.read(head) }
        if (n >= 8 && startsWith(head, n, SIG_RAR5)) return ArchiveFormat.RAR5
        if (n >= 7 && startsWith(head, n, SIG_RAR4)) return ArchiveFormat.RAR4
        if (n >= 6 && startsWith(head, n, SIG_7Z)) return ArchiveFormat.SEVEN_Z
        if (n >= 4 && head[0] == 0x50.toByte() && head[1] == 0x4B.toByte() &&
            ((head[2] == 0x03.toByte() && head[3] == 0x04.toByte()) ||
                (head[2] == 0x05.toByte() && head[3] == 0x06.toByte()) ||
                (head[2] == 0x07.toByte() && head[3] == 0x08.toByte()))
        ) {
            return ArchiveFormat.ZIP
        }
        return ArchiveFormat.UNKNOWN
    }

    fun inspect(file: File, password: String? = null): MultiArchiveInspectionResult {
        if (!file.isFile) throw IOException("Arquivo compactado não encontrado: ${file.name}")
        return when (val format = detectFormat(file)) {
            ArchiveFormat.ZIP -> inspectZip(file)
            ArchiveFormat.SEVEN_Z -> inspectSevenZ(file, password)
            ArchiveFormat.RAR4 -> inspectRar(file, parseRar4(file))
            ArchiveFormat.RAR5 -> inspectRar(file, parseRar5(file))
            ArchiveFormat.UNKNOWN -> throw IllegalArgumentException("Formato de arquivo compactado não reconhecido: ${file.name}")
        }
    }

    fun extract(
        file: File,
        target: ExtractionTarget,
        predicate: ((MultiArchiveEntryInfo) -> Boolean)? = null,
        flattenToRoot: Boolean = false,
        password: String? = null,
        skipUnsupportedCompression: Boolean = false,
        cancellation: CancellationToken = CancellationToken.NONE,
        listener: TaskProgressListener? = null,
    ): MultiArchiveExtractResult {
        if (!file.isFile) throw IOException("Arquivo compactado não encontrado: ${file.name}")
        return when (detectFormat(file)) {
            ArchiveFormat.ZIP -> extractZip(file, target, predicate, flattenToRoot, cancellation, listener)
            ArchiveFormat.SEVEN_Z -> extractSevenZ(file, target, predicate, flattenToRoot, password, cancellation, listener)
            ArchiveFormat.RAR4 -> extractRar(file, isRar5 = false, target, predicate, flattenToRoot, skipUnsupportedCompression, cancellation, listener)
            ArchiveFormat.RAR5 -> extractRar(file, isRar5 = true, target, predicate, flattenToRoot, skipUnsupportedCompression, cancellation, listener)
            ArchiveFormat.UNKNOWN -> throw IllegalArgumentException("Formato de arquivo compactado não reconhecido: ${file.name}")
        }
    }

    private fun inspectZip(file: File): MultiArchiveInspectionResult {
        val entries = ArrayList<MultiArchiveEntryInfo>()
        var hasEncrypted = false
        ZipFile.builder().setFile(file).get().use { zipFile ->
            val enumEntries = zipFile.entries
            while (enumEntries.hasMoreElements()) {
                val e = enumEntries.nextElement()
                val raw = e.name.replace('\\', '/').trim('/')
                if (e.isDirectory && (raw.isEmpty() || raw == ".")) continue
                val clean = ZipArchiveTools.sanitizeEntryPath(e.name)
                val encrypted = e.generalPurposeBit.usesEncryption()
                if (encrypted) hasEncrypted = true
                entries += MultiArchiveEntryInfo(
                    path = clean,
                    isDirectory = e.isDirectory,
                    compressedSize = e.compressedSize.coerceAtLeast(0L),
                    uncompressedSize = e.size.coerceAtLeast(0L),
                    kind = ZipArchiveTools.classifyInnerKind(clean),
                    compressionMethod = "ZIP(${e.method})",
                    isEncrypted = encrypted,
                )
            }
        }
        return buildInspectionResult(
            file = file,
            format = ArchiveFormat.ZIP,
            entries = entries,
            canExtractAll = !hasEncrypted,
            note = if (hasEncrypted) "Algumas entradas ZIP estão criptografadas" else null,
        )
    }

    private fun extractZip(
        file: File,
        target: ExtractionTarget,
        predicate: ((MultiArchiveEntryInfo) -> Boolean)?,
        flattenToRoot: Boolean,
        cancellation: CancellationToken,
        listener: TaskProgressListener?,
    ): MultiArchiveExtractResult {
        val extractedNames = ArrayList<String>()
        val usedFlatNames = HashSet<String>()
        var filesExtracted = 0
        var totalWritten = 0L
        val buffer = ByteArray(BUFFER_BYTES)

        try {
            ZipFile.builder().setFile(file).get().use { zipFile ->
                val all = zipFile.entries.toList()
                val totalExpected = all.filter { !it.isDirectory }.sumOf { it.size.coerceAtLeast(0L) }
                for (e in all) {
                    cancellation.throwIfCancelled()
                    val raw = e.name.replace('\\', '/').trim('/')
                    if (e.isDirectory && (raw.isEmpty() || raw == ".")) continue
                    val clean = ZipArchiveTools.sanitizeEntryPath(e.name)
                    val info = MultiArchiveEntryInfo(
                        path = clean,
                        isDirectory = e.isDirectory,
                        compressedSize = e.compressedSize.coerceAtLeast(0L),
                        uncompressedSize = e.size.coerceAtLeast(0L),
                        kind = ZipArchiveTools.classifyInnerKind(clean),
                        compressionMethod = "ZIP(${e.method})",
                        isEncrypted = e.generalPurposeBit.usesEncryption(),
                    )
                    if (predicate != null && !predicate(info)) continue
                    if (info.isDirectory) {
                        if (!flattenToRoot) {
                            target.prepare(listOf(clean to true), includeManifest = false)
                            target.ensureDirectory(clean)
                        }
                        continue
                    }
                    if (info.isEncrypted) {
                        throw UnsupportedOperationException("Entrada ZIP criptografada não suportada: ${info.path}")
                    }
                    val relOut = resolveOutName(clean, flattenToRoot, usedFlatNames)
                    target.prepare(listOf(relOut to false), includeManifest = false)
                    target.openFile(relOut, info.uncompressedSize).use { handle ->
                        zipFile.getInputStream(e).use { input ->
                            while (true) {
                                cancellation.throwIfCancelled()
                                val n = input.read(buffer)
                                if (n <= 0) break
                                handle.writeFully(ByteBuffer.wrap(buffer, 0, n))
                                totalWritten += n.toLong()
                                listener?.onProgress(
                                    TaskProgress(TaskStage.UNPACKING, totalWritten, totalExpected, relOut, filesExtracted),
                                )
                            }
                        }
                    }
                    filesExtracted++
                    extractedNames += relOut
                }
            }
            return MultiArchiveExtractResult(ArchiveFormat.ZIP, filesExtracted, 0, totalWritten, extractedNames)
        } catch (t: Throwable) {
            target.cleanupPartial()
            throw t
        }
    }

    private fun inspectSevenZ(file: File, password: String?): MultiArchiveInspectionResult {
        val entries = ArrayList<MultiArchiveEntryInfo>()
        var hasEncrypted = false
        openSevenZ(file, password).use { sevenZ ->
            for (e in sevenZ.entries) {
                val raw = e.name.orEmpty().replace('\\', '/').trim('/')
                if (e.isDirectory && (raw.isEmpty() || raw == ".")) continue
                val clean = ZipArchiveTools.sanitizeEntryPath(e.name.orEmpty())
                val method = describeSevenZMethods(e)
                val encrypted = method.contains("AES", ignoreCase = true)
                if (encrypted) hasEncrypted = true
                entries += MultiArchiveEntryInfo(
                    path = clean,
                    isDirectory = e.isDirectory,
                    compressedSize = 0L,
                    uncompressedSize = e.size.coerceAtLeast(0L),
                    kind = ZipArchiveTools.classifyInnerKind(clean),
                    compressionMethod = method,
                    isEncrypted = encrypted,
                )
            }
        }
        return buildInspectionResult(
            file = file,
            format = ArchiveFormat.SEVEN_Z,
            entries = entries,
            canExtractAll = !hasEncrypted || !password.isNullOrEmpty(),
            note = if (hasEncrypted && password.isNullOrEmpty()) "Entrada 7z criptografada requer senha" else null,
        )
    }

    private fun extractSevenZ(
        file: File,
        target: ExtractionTarget,
        predicate: ((MultiArchiveEntryInfo) -> Boolean)?,
        flattenToRoot: Boolean,
        password: String?,
        cancellation: CancellationToken,
        listener: TaskProgressListener?,
    ): MultiArchiveExtractResult {
        val extractedNames = ArrayList<String>()
        val usedFlatNames = HashSet<String>()
        var filesExtracted = 0
        var totalWritten = 0L
        val buffer = ByteArray(BUFFER_BYTES)

        try {
            openSevenZ(file, password).use { sevenZ ->
                val allList = sevenZ.entries.toList()
                val totalExpected = allList.filter { !it.isDirectory }.sumOf { it.size.coerceAtLeast(0L) }
                while (true) {
                    cancellation.throwIfCancelled()
                    val e = sevenZ.nextEntry ?: break
                    val raw = e.name.orEmpty().replace('\\', '/').trim('/')
                    if (e.isDirectory && (raw.isEmpty() || raw == ".")) continue
                    val clean = ZipArchiveTools.sanitizeEntryPath(e.name.orEmpty())
                    val method = describeSevenZMethods(e)
                    val info = MultiArchiveEntryInfo(
                        path = clean,
                        isDirectory = e.isDirectory,
                        compressedSize = 0L,
                        uncompressedSize = e.size.coerceAtLeast(0L),
                        kind = ZipArchiveTools.classifyInnerKind(clean),
                        compressionMethod = method,
                        isEncrypted = method.contains("AES", ignoreCase = true),
                    )
                    if (predicate != null && !predicate(info)) continue
                    if (info.isDirectory) {
                        if (!flattenToRoot) {
                            target.prepare(listOf(clean to true), includeManifest = false)
                            target.ensureDirectory(clean)
                        }
                        continue
                    }
                    val relOut = resolveOutName(clean, flattenToRoot, usedFlatNames)
                    target.prepare(listOf(relOut to false), includeManifest = false)
                    target.openFile(relOut, info.uncompressedSize).use { handle ->
                        while (true) {
                            cancellation.throwIfCancelled()
                            val n = sevenZ.read(buffer)
                            if (n <= 0) break
                            handle.writeFully(ByteBuffer.wrap(buffer, 0, n))
                            totalWritten += n.toLong()
                            listener?.onProgress(
                                TaskProgress(TaskStage.UNPACKING, totalWritten, totalExpected, relOut, filesExtracted),
                            )
                        }
                    }
                    filesExtracted++
                    extractedNames += relOut
                }
            }
            return MultiArchiveExtractResult(ArchiveFormat.SEVEN_Z, filesExtracted, 0, totalWritten, extractedNames)
        } catch (t: Throwable) {
            target.cleanupPartial()
            throw t
        }
    }

    private fun openSevenZ(file: File, password: String?): SevenZFile {
        val builder = SevenZFile.builder().setFile(file)
        if (!password.isNullOrEmpty()) builder.setPassword(password.toCharArray())
        return builder.get()
    }

    private fun describeSevenZMethods(entry: SevenZArchiveEntry): String {
        val methods = entry.contentMethods?.mapNotNull { it.method?.toString() }?.filter { it.isNotEmpty() }.orEmpty()
        return if (methods.isEmpty()) "7Z" else methods.joinToString("+")
    }

    private data class ParsedRarEntry(
        val info: MultiArchiveEntryInfo,
        val dataOffset: Long,
        val dataSize: Long,
        val expectedCrc32: Int?,
        val isStore: Boolean,
    )

    private data class ParsedRarArchive(
        val format: ArchiveFormat,
        val entries: List<ParsedRarEntry>,
        val encryptedHeaders: Boolean,
    )

    private const val RAR_NOTE = "Inspeção RAR4/RAR5 e extração somente de entradas STORE (-m0) sem criptografia sob GPL-3.0"

    private fun inspectRar(file: File, parsed: ParsedRarArchive): MultiArchiveInspectionResult {
        val encrypted = parsed.encryptedHeaders || parsed.entries.any { it.info.isEncrypted }
        val compressed = parsed.entries.any { !it.info.isDirectory && !it.isStore }
        return buildInspectionResult(
            file, parsed.format, parsed.entries.map { it.info },
            canExtractAll = !compressed && !encrypted,
            note = if (encrypted) "Arquivo criptografado. $RAR_NOTE" else RAR_NOTE,
        ).copy(hasEncryptedEntries = encrypted)
    }

    private fun extractRar(
        file: File,
        isRar5: Boolean,
        target: ExtractionTarget,
        predicate: ((MultiArchiveEntryInfo) -> Boolean)?,
        flattenToRoot: Boolean,
        skipUnsupportedCompression: Boolean,
        cancellation: CancellationToken,
        listener: TaskProgressListener?,
    ): MultiArchiveExtractResult {
        val parsed = if (isRar5) parseRar5(file) else parseRar4(file)
        if (parsed.encryptedHeaders) {
            throw UnsupportedOperationException("Cabeçalhos ${parsed.format.label} criptografados não são suportados")
        }
        val extractedNames = ArrayList<String>()
        val usedFlatNames = HashSet<String>()
        var filesExtracted = 0
        var skipped = 0
        var totalWritten = 0L
        val buffer = ByteArray(BUFFER_BYTES)
        val totalExpected = parsed.entries.filter { !it.info.isDirectory }.sumOf { it.info.uncompressedSize }

        try {
            RandomAccessFile(file, "r").use { raf ->
                for (entry in parsed.entries) {
                    cancellation.throwIfCancelled()
                    val info = entry.info
                    if (predicate != null && !predicate(info)) continue
                    if (info.isDirectory) {
                        if (!flattenToRoot) {
                            target.prepare(listOf(info.path to true), includeManifest = false)
                            target.ensureDirectory(info.path)
                        }
                        continue
                    }
                    if (!entry.isStore || info.isEncrypted) {
                        if (skipUnsupportedCompression) {
                            skipped++
                            continue
                        }
                        throw UnsupportedOperationException(
                            "Entrada não suportada. $RAR_NOTE",
                        )
                    }
                    val relOut = resolveOutName(info.path, flattenToRoot, usedFlatNames)
                    target.prepare(listOf(relOut to false), includeManifest = false)
                    raf.seek(entry.dataOffset)
                    val crc = if (entry.expectedCrc32 != null) CRC32() else null
                    target.openFile(relOut, entry.dataSize).use { handle ->
                        var remaining = entry.dataSize
                        while (remaining > 0L) {
                            cancellation.throwIfCancelled()
                            val toRead = minOf(buffer.size.toLong(), remaining).toInt()
                            val read = raf.read(buffer, 0, toRead)
                            if (read <= 0) throw EOFException("Dados RAR truncados em ${info.path}")
                            crc?.update(buffer, 0, read)
                            handle.writeFully(ByteBuffer.wrap(buffer, 0, read))
                            remaining -= read.toLong()
                            totalWritten += read.toLong()
                            listener?.onProgress(
                                TaskProgress(TaskStage.UNPACKING, totalWritten, totalExpected, relOut, filesExtracted),
                            )
                        }
                    }
                    if (crc != null && entry.expectedCrc32 != null && crc.value.toInt() != entry.expectedCrc32) {
                        throw IOException("Falha de CRC-32 ao extrair ${info.path} de ${file.name}")
                    }
                    filesExtracted++
                    extractedNames += relOut
                }
            }
            return MultiArchiveExtractResult(parsed.format, filesExtracted, skipped, totalWritten, extractedNames)
        } catch (t: Throwable) {
            target.cleanupPartial()
            throw t
        }
    }

    private fun parseRar4(file: File): ParsedRarArchive {
        val entries = ArrayList<ParsedRarEntry>()
        var encryptedHeaders = false
        RandomAccessFile(file, "r").use { raf ->
            val len = raf.length()
            val sig = ByteArray(SIG_RAR4.size)
            if (len < sig.size) throw IOException("Arquivo RAR4 truncado")
            raf.seek(0L)
            raf.readFully(sig)
            require(sig.contentEquals(SIG_RAR4)) { "Assinatura RAR4 inválida" }

            var pos = sig.size.toLong()
            val baseHdr = ByteArray(7)
            while (validSlice(pos, 7, len)) {
                raf.seek(pos)
                raf.readFully(baseHdr)
                val bb = ByteBuffer.wrap(baseHdr).order(ByteOrder.LITTLE_ENDIAN)
                val headType = bb.get(2).toInt() and 0xFF
                val headFlags = bb.getShort(3).toInt() and 0xFFFF
                val headSize = bb.getShort(5).toInt() and 0xFFFF
                if (headSize < 7 || !validSlice(pos, headSize.toLong(), len)) throw IOException("Cabeçalho RAR4 inválido em $pos")

                if (headType == 0x73 && (headFlags and 0x0080) != 0) {
                    encryptedHeaders = true
                    break
                }

                val hasAddSize = headType == 0x74 || (headFlags and 0x8000) != 0
                val fullHdr = ByteArray(headSize)
                System.arraycopy(baseHdr, 0, fullHdr, 0, 7)
                if (headSize > 7) raf.readFully(fullHdr, 7, headSize - 7)
                val hb = ByteBuffer.wrap(fullHdr).order(ByteOrder.LITTLE_ENDIAN)

                var addSize = 0L
                if (hasAddSize) {
                    if (headSize < 11) throw IOException("Cabeçalho RAR4 truncado")
                    addSize = hb.getInt(7).toLong() and 0xFFFFFFFFL
                }

                if (headType == 0x74) {
                    if (headSize < 32) throw IOException("Cabeçalho de arquivo RAR4 truncado")
                    val packLow = hb.getInt(7).toLong() and 0xFFFFFFFFL
                    val unpLow = hb.getInt(11).toLong() and 0xFFFFFFFFL
                    val fileCrc = hb.getInt(16)
                    val method = hb.get(25).toInt() and 0xFF
                    val nameSize = hb.getShort(26).toInt() and 0xFFFF
                    val attr = hb.getInt(28)

                    var cursor = 32
                    var packHigh = 0L
                    var unpHigh = 0L
                    if ((headFlags and 0x0100) != 0) {
                        if (cursor + 8 > headSize) throw IOException("Tamanho RAR4 truncado")
                        packHigh = hb.getInt(cursor).toLong() and 0xFFFFFFFFL
                        unpHigh = hb.getInt(cursor + 4).toLong() and 0xFFFFFFFFL
                        cursor += 8
                    }
                    val packSize = packLow or (packHigh shl 32)
                    val unpSize = unpLow or (unpHigh shl 32)
                    addSize = packSize

                    if (cursor + nameSize <= headSize) {
                        val rawName = decodeRar4Name(fullHdr, cursor, nameSize, (headFlags and 0x0200) != 0)
                        val isDir = (headFlags and 0x00E0) == 0x00E0 || (attr and 0x10) != 0
                        val encrypted = (headFlags and 0x0004) != 0
                        val solid = (headFlags and 0x0010) != 0
                        val trimmed = rawName.replace('\\', '/').trim('/')
                        if (!(isDir && (trimmed.isEmpty() || trimmed == "."))) {
                            val clean = ZipArchiveTools.sanitizeEntryPath(rawName)
                            val isStore = method == 0x30
                            val info = MultiArchiveEntryInfo(
                                path = clean,
                                isDirectory = isDir,
                                compressedSize = packSize.coerceAtLeast(0L),
                                uncompressedSize = unpSize.coerceAtLeast(0L),
                                kind = ZipArchiveTools.classifyInnerKind(clean),
                                compressionMethod = if (isStore) "RAR4-STORE" else "RAR4-M${method - 0x30}",
                                isEncrypted = encrypted,
                                isSolid = solid,
                            )
                            entries += ParsedRarEntry(
                                info = info,
                                dataOffset = pos + headSize,
                                dataSize = packSize,
                                expectedCrc32 = if (!isDir) fileCrc else null,
                                isStore = isStore,
                            )
                        }
                    }
                }

                val dataOffset = pos + headSize
                if (addSize < 0 || !validSlice(dataOffset, addSize, len)) throw IOException("Área de dados RAR4 inválida")
                val nextPos = dataOffset + addSize
                if (nextPos <= pos) throw IOException("Bloco RAR4 sem avanço")
                pos = nextPos
                if (headType == 0x7B) break
            }
        }
        return ParsedRarArchive(ArchiveFormat.RAR4, entries, encryptedHeaders)
    }

    private fun parseRar5(file: File): ParsedRarArchive {
        val entries = ArrayList<ParsedRarEntry>()
        var encryptedHeaders = false
        RandomAccessFile(file, "r").use { raf ->
            val len = raf.length()
            val sig = ByteArray(SIG_RAR5.size)
            if (len < sig.size) throw IOException("Arquivo RAR5 truncado")
            raf.seek(0L)
            raf.readFully(sig)
            require(sig.contentEquals(SIG_RAR5)) { "Assinatura RAR5 inválida" }

            var pos = sig.size.toLong()
            while (validSlice(pos, 7, len)) {
                raf.seek(pos)
                raf.skipBytes(4) // CRC32
                val sizeStart = pos + 4L
                val (headerSizeLong, afterSizePos) = readVintRaf(raf, sizeStart)
                if (headerSizeLong <= 0L || headerSizeLong > MAX_RAR_HEADER_BYTES) {
                    throw IOException("Cabeçalho RAR5 inválido em $pos")
                }
                val headerSize = headerSizeLong.toInt()
                if (!validSlice(afterSizePos, headerSizeLong, len)) throw IOException("Cabeçalho RAR5 truncado em $pos")
                val hdr = ByteArray(headerSize)
                raf.seek(afterSizePos)
                raf.readFully(hdr)
                val reader = ByteArrayVintReader(hdr)
                val headerType = reader.readVint()
                val headerFlags = reader.readVint()
                val extraSize = if ((headerFlags and 0x01L) != 0L) reader.readVint() else 0L
                val dataSize = if ((headerFlags and 0x02L) != 0L) reader.readVint() else 0L

                // A área extra já integra headerSize. Separe-a antes de ler os campos variáveis.
                if (extraSize > headerSize - reader.pos) throw IOException("Área extra RAR5 inválida")
                reader.limit = headerSize - extraSize.toInt()
                val dataOffset = afterSizePos + headerSize
                if (!validSlice(dataOffset, dataSize, len)) throw IOException("Área de dados RAR5 inválida")
                if (headerType == 4L) {
                    encryptedHeaders = true
                    break
                }
                if (headerType == 2L) {
                    val fileFlags = reader.readVint()
                    val unpSize = reader.readVint()
                    reader.readVint() // attributes
                    if ((fileFlags and 0x02L) != 0L) reader.readIntLe() // mtime
                    val crc32 = if ((fileFlags and 0x04L) != 0L) reader.readIntLe() else null
                    val compInfo = reader.readVint()
                    reader.readVint() // host OS
                    val nameLen = reader.readVint()
                    if (nameLen > reader.limit - reader.pos) throw IOException("Nome RAR5 truncado")
                    val rawName = reader.readUtf8(nameLen.toInt())
                    val extra = ByteArrayVintReader(hdr, reader.limit)
                    var encrypted = false
                    while (extra.pos < hdr.size) {
                        val length = extra.readVint()
                        if (length <= 0 || length > hdr.size - extra.pos) throw IOException("Registro extra RAR5 inválido")
                        val end = extra.pos + length.toInt()
                        extra.limit = end
                        if (extra.readVint() == 1L) encrypted = true
                        extra.pos = end
                        extra.limit = hdr.size
                    }

                    val isDir = (fileFlags and 0x01L) != 0L
                    val method = ((compInfo ushr 7) and 0x07L).toInt()
                    val isSolid = (compInfo and 0x40L) != 0L
                    val isStore = method == 0
                    val trimmed = rawName.replace('\\', '/').trim('/')
                    if (!(isDir && (trimmed.isEmpty() || trimmed == "."))) {
                        val clean = ZipArchiveTools.sanitizeEntryPath(rawName)
                        val info = MultiArchiveEntryInfo(
                            path = clean,
                            isDirectory = isDir,
                            compressedSize = dataSize.coerceAtLeast(0L),
                            uncompressedSize = unpSize.coerceAtLeast(0L),
                            kind = ZipArchiveTools.classifyInnerKind(clean),
                            compressionMethod = if (isStore) "RAR5-STORE" else "RAR5-M$method",
                            isEncrypted = encrypted,
                            isSolid = isSolid,
                        )
                        entries += ParsedRarEntry(
                            info = info,
                            dataOffset = dataOffset,
                            dataSize = dataSize,
                            expectedCrc32 = crc32,
                            isStore = isStore,
                        )
                    }
                }
                val nextPos = dataOffset + dataSize
                if (nextPos <= pos) throw IOException("Bloco RAR5 sem avanço")
                pos = nextPos
                if (headerType == 5L) break
            }
        }
        return ParsedRarArchive(ArchiveFormat.RAR5, entries, encryptedHeaders)
    }

    private fun decodeRar4Name(buf: ByteArray, offset: Int, len: Int, unicodeFlag: Boolean): String {
        if (!unicodeFlag) return String(buf, offset, len, Charsets.UTF_8)
        var nul = offset
        while (nul < offset + len && buf[nul] != 0.toByte()) nul++
        return String(buf, offset, nul - offset, Charsets.UTF_8)
    }

    private fun readVintRaf(raf: RandomAccessFile, startOffset: Long): Pair<Long, Long> {
        raf.seek(startOffset)
        var result = 0L
        var shift = 0
        var count = 0L
        while (count < 9L) {
            val b = raf.read()
            if (b < 0) throw EOFException("Vint RAR5 truncado")
            count++
            result = result or ((b.toLong() and 0x7FL) shl shift)
            if ((b and 0x80) == 0) return result to (startOffset + count)
            shift += 7
        }
        throw IOException("Vint RAR5 inválido")
    }

    private class ByteArrayVintReader(private val data: ByteArray, var pos: Int = 0) {
        var limit = data.size

        fun readVint(): Long {
            var result = 0L
            var shift = 0
            for (i in 0 until 9) {
                if (pos >= limit) throw EOFException("Cabeçalho RAR5 truncado")
                val b = data[pos++].toInt() and 0xFF
                result = result or ((b.toLong() and 0x7FL) shl shift)
                if ((b and 0x80) == 0) return result
                shift += 7
            }
            throw IOException("Vint RAR5 inválido")
        }

        fun readIntLe(): Int {
            if (pos + 4 > limit) throw EOFException("Cabeçalho RAR5 truncado")
            val v = ByteBuffer.wrap(data, pos, 4).order(ByteOrder.LITTLE_ENDIAN).int
            pos += 4
            return v
        }

        fun readUtf8(len: Int): String {
            require(len in 0..(limit - pos)) { "Nome de arquivo RAR5 inválido" }
            val s = String(data, pos, len, Charsets.UTF_8)
            pos += len
            return s
        }
    }

    private fun buildInspectionResult(
        file: File,
        format: ArchiveFormat,
        entries: List<MultiArchiveEntryInfo>,
        canExtractAll: Boolean,
        note: String?,
    ): MultiArchiveInspectionResult {
        var totalUncompressed = 0L
        var hasEncrypted = false
        var pkgCount = 0
        var isoCount = 0
        var romCount = 0
        for (e in entries) {
            if (e.isEncrypted) hasEncrypted = true
            if (!e.isDirectory) {
                if (e.uncompressedSize > Long.MAX_VALUE - totalUncompressed) throw IOException("Tamanho total inválido")
                totalUncompressed += e.uncompressedSize
                when (e.kind) {
                    ZipInnerKind.PKG -> pkgCount++
                    ZipInnerKind.ISO -> isoCount++
                    ZipInnerKind.ROM -> romCount++
                    else -> Unit
                }
            }
        }
        return MultiArchiveInspectionResult(
            fileName = file.name,
            format = format,
            archiveSizeBytes = file.length(),
            entries = entries,
            totalUncompressedBytes = totalUncompressed,
            hasEncryptedEntries = hasEncrypted,
            canExtractAll = canExtractAll,
            extractionNote = note,
            pkgCount = pkgCount,
            isoCount = isoCount,
            romCount = romCount,
        )
    }

    private fun resolveOutName(clean: String, flattenToRoot: Boolean, used: HashSet<String>): String {
        if (!flattenToRoot) return clean
        val base = clean.substringAfterLast('/')
        if (used.add(base.lowercase())) return base
        val dot = base.lastIndexOf('.')
        val stem = if (dot > 0) base.substring(0, dot) else base
        val ext = if (dot > 0) base.substring(dot) else ""
        var idx = 1
        while (true) {
            val candidate = "${stem}_$idx$ext"
            if (used.add(candidate.lowercase())) return candidate
            idx++
        }
    }

    private fun startsWith(buf: ByteArray, len: Int, sig: ByteArray): Boolean {
        if (len < sig.size) return false
        for (i in sig.indices) if (buf[i] != sig[i]) return false
        return true
    }
}

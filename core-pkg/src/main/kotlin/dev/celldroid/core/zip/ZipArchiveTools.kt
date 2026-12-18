package dev.celldroid.core.zip

import dev.celldroid.core.io.ExtractionTarget
import dev.celldroid.core.service.CancellationToken
import dev.celldroid.core.service.PkgPathTraversalException
import dev.celldroid.core.service.TaskProgress
import dev.celldroid.core.service.TaskProgressListener
import dev.celldroid.core.service.TaskStage
import java.io.BufferedInputStream
import java.io.BufferedOutputStream
import java.io.File
import java.io.FileInputStream
import java.io.InputStream
import java.io.OutputStream
import java.nio.ByteBuffer
import java.util.zip.Deflater
import java.util.zip.ZipEntry
import java.util.zip.ZipInputStream
import java.util.zip.ZipOutputStream

enum class ZipInnerKind(val label: String) {
    PKG("PKG"),
    ISO("ISO"),
    SFO("SFO"),
    BINARY("Binário"),
    ROM("ROM"),
    OTHER("Outro"),
}

data class ZipEntryInfo(
    val path: String,
    val isDirectory: Boolean,
    val compressedSize: Long,
    val uncompressedSize: Long,
    val kind: ZipInnerKind,
)

data class ZipInspectionResult(
    val fileName: String,
    val archiveSizeBytes: Long,
    val entries: List<ZipEntryInfo>,
    val totalUncompressedBytes: Long,
    val pkgCount: Int,
    val isoCount: Int,
    val romCount: Int,
)

data class ZipExtractResult(
    val extractedFiles: Int,
    val totalBytesWritten: Long,
    val extractedNames: List<String>,
)

data class ZipPackResult(
    val archivedFiles: Int,
    val uncompressedBytes: Long,
    val compressedBytes: Long,
)

/**
 * Inspeção, extração streaming segura (anti Zip Slip) e compressão `.zip`
 * para pacotes, imagens e ROMs.
 */
object ZipArchiveTools {
    private const val BUFFER_BYTES = 64 * 1024

    private val ROM_EXTENSIONS = setOf(
        "z64", "n64", "v64", "sfc", "smc", "nes", "md", "gen",
        "gba", "gbc", "gb", "chd", "cdi", "gdi", "adf", "cue",
    )

    fun sanitizeEntryPath(rawName: String): String {
        val norm = rawName.replace('\\', '/')
        if ('\u0000' in norm) {
            throw PkgPathTraversalException("Nome de entrada ZIP contém caractere nulo")
        }
        if (norm.startsWith("/") || hasDrivePrefix(norm)) {
            throw PkgPathTraversalException("Caminho absoluto não permitido no ZIP: $rawName")
        }
        var clean = norm
        while (clean.startsWith("./")) {
            clean = clean.substring(2)
        }
        clean = clean.trimEnd('/')
        if (clean.isEmpty() || clean == ".") {
            throw PkgPathTraversalException("Caminho de entrada ZIP inválido: $rawName")
        }
        val segments = clean.split('/')
        if (segments.any { it.isEmpty() || it == "." || it == ".." }) {
            throw PkgPathTraversalException("Travessia de diretório detectada no ZIP: $rawName")
        }
        return clean
    }

    fun classifyInnerKind(path: String): ZipInnerKind {
        val lower = path.lowercase()
        val fileName = lower.substringAfterLast('/')
        if (fileName.endsWith(".pkg") || isSixSplitSuffix(fileName)) return ZipInnerKind.PKG
        if (fileName.endsWith(".iso") || isIsoPartSuffix(fileName)) return ZipInnerKind.ISO
        if (fileName.endsWith(".sfo")) return ZipInnerKind.SFO
        if (fileName.endsWith(".self") || fileName.endsWith(".elf") ||
            fileName.endsWith(".bin") || fileName.endsWith(".sprx") || fileName.endsWith(".prx")
        ) {
            return ZipInnerKind.BINARY
        }
        val ext = fileName.substringAfterLast('.', "")
        if (ext in ROM_EXTENSIONS) return ZipInnerKind.ROM
        return ZipInnerKind.OTHER
    }

    fun inspect(
        streamProvider: () -> InputStream,
        fileName: String,
        archiveSizeBytes: Long,
        cancellation: CancellationToken = CancellationToken.NONE,
    ): ZipInspectionResult {
        val entries = ArrayList<ZipEntryInfo>()
        var totalUncompressed = 0L
        var pkgCount = 0
        var isoCount = 0
        var romCount = 0

        val scratch = ByteArray(8192)
        ZipInputStream(BufferedInputStream(streamProvider(), BUFFER_BYTES)).use { zis ->
            while (true) {
                cancellation.throwIfCancelled()
                val entry = zis.nextEntry ?: break
                val raw = entry.name
                val trimmedRaw = raw.replace('\\', '/').trim('/')
                if (entry.isDirectory && (trimmedRaw.isEmpty() || trimmedRaw == ".")) {
                    zis.closeEntry()
                    continue
                }
                val clean = sanitizeEntryPath(raw)
                var size = entry.size
                if (!entry.isDirectory && size < 0L) {
                    var counted = 0L
                    while (true) {
                        cancellation.throwIfCancelled()
                        val n = zis.read(scratch)
                        if (n < 0) break
                        counted += n.toLong()
                    }
                    zis.closeEntry()
                    size = if (entry.size >= 0L) entry.size else counted
                } else {
                    zis.closeEntry()
                }
                val compressed = entry.compressedSize.coerceAtLeast(0L)
                val kind = classifyInnerKind(clean)
                val info = ZipEntryInfo(
                    path = clean,
                    isDirectory = entry.isDirectory,
                    compressedSize = compressed,
                    uncompressedSize = size.coerceAtLeast(0L),
                    kind = kind,
                )
                entries += info
                if (!entry.isDirectory) {
                    totalUncompressed += size.coerceAtLeast(0L)
                    when (kind) {
                        ZipInnerKind.PKG -> pkgCount++
                        ZipInnerKind.ISO -> isoCount++
                        ZipInnerKind.ROM -> romCount++
                        else -> Unit
                    }
                }
            }
        }
        return ZipInspectionResult(
            fileName = fileName,
            archiveSizeBytes = archiveSizeBytes,
            entries = entries,
            totalUncompressedBytes = totalUncompressed,
            pkgCount = pkgCount,
            isoCount = isoCount,
            romCount = romCount,
        )
    }

    fun extract(
        streamProvider: () -> InputStream,
        target: ExtractionTarget,
        predicate: ((ZipEntryInfo) -> Boolean)? = null,
        flattenToRoot: Boolean = false,
        cancellation: CancellationToken = CancellationToken.NONE,
        listener: TaskProgressListener? = null,
    ): ZipExtractResult {
        val extractedNames = ArrayList<String>()
        val usedFlatNames = HashSet<String>()
        var filesExtracted = 0
        var totalBytesWritten = 0L
        val buffer = ByteArray(BUFFER_BYTES)

        try {
            ZipInputStream(BufferedInputStream(streamProvider(), BUFFER_BYTES)).use { zis ->
                while (true) {
                    cancellation.throwIfCancelled()
                    val entry = zis.nextEntry ?: break
                    val raw = entry.name
                    val trimmedRaw = raw.replace('\\', '/').trim('/')
                    if (entry.isDirectory && (trimmedRaw.isEmpty() || trimmedRaw == ".")) {
                        zis.closeEntry()
                        continue
                    }
                    val clean = sanitizeEntryPath(raw)
                    val info = ZipEntryInfo(
                        path = clean,
                        isDirectory = entry.isDirectory,
                        compressedSize = entry.compressedSize.coerceAtLeast(0L),
                        uncompressedSize = entry.size.coerceAtLeast(0L),
                        kind = classifyInnerKind(clean),
                    )
                    if (predicate != null && !predicate(info)) {
                        zis.closeEntry()
                        continue
                    }
                    if (info.isDirectory) {
                        if (!flattenToRoot) {
                            target.prepare(listOf(clean to true), includeManifest = false)
                            target.ensureDirectory(clean)
                        }
                        zis.closeEntry()
                        continue
                    }
                    val relativeOut = if (flattenToRoot) {
                        val base = clean.substringAfterLast('/')
                        uniqueFlatName(base, usedFlatNames)
                    } else {
                        clean
                    }
                    target.prepare(listOf(relativeOut to false), includeManifest = false)
                    val expected = entry.size.coerceAtLeast(0L)
                    target.openFile(relativeOut, expected).use { handle ->
                        while (true) {
                            cancellation.throwIfCancelled()
                            val n = zis.read(buffer)
                            if (n <= 0) break
                            handle.writeFully(ByteBuffer.wrap(buffer, 0, n))
                            totalBytesWritten += n.toLong()
                            listener?.onProgress(
                                TaskProgress(
                                    stage = TaskStage.UNPACKING,
                                    bytesProcessed = totalBytesWritten,
                                    totalBytes = 0L,
                                    currentItem = relativeOut,
                                    itemsProcessed = filesExtracted,
                                ),
                            )
                        }
                    }
                    filesExtracted++
                    extractedNames += relativeOut
                    zis.closeEntry()
                }
            }
            cancellation.throwIfCancelled()
            return ZipExtractResult(
                extractedFiles = filesExtracted,
                totalBytesWritten = totalBytesWritten,
                extractedNames = extractedNames,
            )
        } catch (t: Throwable) {
            target.cleanupPartial()
            throw t
        }
    }

    fun compress(
        source: File,
        outputStream: OutputStream,
        compressionLevel: Int = Deflater.DEFAULT_COMPRESSION,
        cancellation: CancellationToken = CancellationToken.NONE,
        listener: TaskProgressListener? = null,
    ): ZipPackResult {
        require(source.exists()) { "Origem não encontrada: ${source.absolutePath}" }
        val entriesToZip = ArrayList<Pair<String, File>>()
        if (source.isFile) {
            entriesToZip += source.name to source
        } else {
            val basePath = source.toPath().normalize()
            source.walkTopDown()
                .onEnter { dir -> dir == source || !dir.name.startsWith('.') }
                .filter { it.isFile }
                .sortedBy { it.path }
                .forEach { file ->
                    val rel = basePath.relativize(file.toPath().normalize()).toString().replace('\\', '/')
                    if (rel.isNotEmpty()) {
                        entriesToZip += rel to file
                    }
                }
        }
        val totalUncompressed = entriesToZip.sumOf { it.second.length() }
        val counting = CountingOutputStream(BufferedOutputStream(outputStream, BUFFER_BYTES))
        val zos = ZipOutputStream(counting).apply { setLevel(compressionLevel) }
        val buffer = ByteArray(BUFFER_BYTES)
        var bytesDone = 0L
        var filesDone = 0
        listener?.onProgress(TaskProgress(TaskStage.PACKING, 0L, totalUncompressed, source.name, 0, entriesToZip.size))
        for ((relPath, file) in entriesToZip) {
            cancellation.throwIfCancelled()
            val entry = ZipEntry(relPath).apply {
                time = file.lastModified()
                size = file.length()
            }
            zos.putNextEntry(entry)
            FileInputStream(file).use { fis ->
                while (true) {
                    cancellation.throwIfCancelled()
                    val n = fis.read(buffer)
                    if (n <= 0) break
                    zos.write(buffer, 0, n)
                    bytesDone += n.toLong()
                    listener?.onProgress(
                        TaskProgress(
                            stage = TaskStage.PACKING,
                            bytesProcessed = bytesDone,
                            totalBytes = totalUncompressed,
                            currentItem = relPath,
                            itemsProcessed = filesDone,
                            totalItems = entriesToZip.size,
                        ),
                    )
                }
            }
            zos.closeEntry()
            filesDone++
        }
        cancellation.throwIfCancelled()
        zos.finish()
        zos.flush()
        return ZipPackResult(
            archivedFiles = filesDone,
            uncompressedBytes = bytesDone,
            compressedBytes = counting.bytesWritten,
        )
    }

    private fun uniqueFlatName(baseName: String, used: HashSet<String>): String {
        if (used.add(baseName.lowercase())) return baseName
        val dot = baseName.lastIndexOf('.')
        val stem = if (dot > 0) baseName.substring(0, dot) else baseName
        val ext = if (dot > 0) baseName.substring(dot) else ""
        var idx = 1
        while (true) {
            val candidate = "${stem}_$idx$ext"
            if (used.add(candidate.lowercase())) return candidate
            idx++
        }
    }

    private fun hasDrivePrefix(s: String): Boolean =
        s.length >= 2 && s[1] == ':' && (s[0] in 'A'..'Z' || s[0] in 'a'..'z')

    private fun isSixSplitSuffix(lowerName: String): Boolean {
        val dot = lowerName.lastIndexOf('.')
        if (dot <= 0) return false
        val ext = lowerName.substring(dot + 1)
        return ext.length == 5 && ext.startsWith("666") && ext[3].isDigit() && ext[4].isDigit()
    }

    private fun isIsoPartSuffix(lowerName: String): Boolean {
        val dot = lowerName.lastIndexOf('.')
        if (dot <= 0) return false
        val ext = lowerName.substring(dot + 1)
        if (ext.isEmpty() || ext.length > 2 || !ext.all { it.isDigit() }) return false
        val base = lowerName.substring(0, dot)
        return base.endsWith(".iso")
    }

    private class CountingOutputStream(private val delegate: OutputStream) : OutputStream() {
        var bytesWritten: Long = 0L
            private set

        override fun write(b: Int) {
            delegate.write(b)
            bytesWritten++
        }

        override fun write(b: ByteArray, off: Int, len: Int) {
            delegate.write(b, off, len)
            bytesWritten += len.toLong()
        }

        override fun flush() {
            delegate.flush()
        }
    }
}

package dev.celldroid.isokit

import dev.celldroid.core.io.ChunkedOutputSink
import dev.celldroid.core.io.DirectoryExtractionTarget
import dev.celldroid.core.io.ExtractionFileHandle
import dev.celldroid.core.io.ExtractionTarget
import dev.celldroid.core.io.FileByteSource
import dev.celldroid.core.io.SeekableByteSource
import dev.celldroid.core.service.CancellationToken
import dev.celldroid.core.service.PkgPathTraversalException
import dev.celldroid.core.service.TaskProgress
import dev.celldroid.core.service.TaskProgressListener
import dev.celldroid.core.service.TaskStage
import org.tukaani.xz.LZMA2Options
import org.tukaani.xz.LZMAInputStream
import org.tukaani.xz.LZMAOutputStream
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.EOFException
import java.io.File
import java.io.FileInputStream
import java.io.IOException
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.file.Files
import java.nio.file.LinkOption.NOFOLLOW_LINKS
import java.nio.file.attribute.BasicFileAttributes
import java.security.MessageDigest
import java.util.Locale
import java.util.zip.DataFormatException
import java.util.zip.Deflater
import java.util.zip.Inflater

internal fun validArchiveSlice(offset: Long, size: Long, total: Long): Boolean =
    offset >= 0L && size >= 0L && offset <= total && size <= total - offset

internal class ExclusiveDirectoryTarget(
    private val delegate: DirectoryExtractionTarget,
) : ExtractionTarget by delegate {
    private val outputs = mutableListOf<ChunkedOutputSink>()

    override fun prepare(items: List<Pair<String, Boolean>>, includeManifest: Boolean) {
        delegate.prepare(items, includeManifest)
        for ((path, isDir) in items) {
            require(path.split('/').none { it.isEmpty() || it == "." || it == ".." }) {
                "Unsafe relative path: $path"
            }
            val file = File(delegate.rootDir, path)
            checkSafePath(file)
            require(isDir || Files.notExists(file.toPath(), NOFOLLOW_LINKS)) {
                "Output file already exists: $path"
            }
        }
    }

    override fun ensureDirectory(relativePath: String) {
        checkSafePath(File(delegate.rootDir, relativePath))
        delegate.ensureDirectory(relativePath)
    }

    override fun openFile(relativePath: String, expectedSize: Long): ExtractionFileHandle {
        val file = File(delegate.rootDir, relativePath)
        file.parentFile?.let { parent ->
            checkSafePath(parent)
            if (!parent.exists() && !parent.mkdirs()) {
                throw IOException("Failed to create directory: ${parent.name}")
            }
        }
        val sink = newSink(file)
        outputs += sink
        return object : ExtractionFileHandle {
            override fun write(buffer: ByteBuffer): Int {
                val count = buffer.remaining()
                sink.writeDirect(buffer)
                return count
            }

            override fun close() = sink.close()
        }
    }

    override fun cleanupPartial() {
        outputs.forEach { runCatching { it.deleteAllOutputs() } }
        delegate.cleanupPartial()
    }
}

enum class PsarcCompression(val tag: String, val tagInt: Int) {
    ZLIB("zlib", 0x7A6C6962),
    LZMA("lzma", 0x6C7A6D61),
    ;

    companion object {
        fun fromTagInt(value: Int): PsarcCompression = entries.firstOrNull { it.tagInt == value }
            ?: throw PsarcFormatException("Unsupported PSARC compression tag: 0x${value.toUInt().toString(16)}")

        fun fromTag(tag: String): PsarcCompression = entries.firstOrNull { it.tag.equals(tag.trim(), ignoreCase = true) }
            ?: throw PsarcFormatException("Unsupported PSARC compression tag: $tag")
    }
}

class PsarcFormatException(message: String, cause: Throwable? = null) : IOException(message, cause)

data class PsarcEntryInfo(
    val index: Int,
    val path: String,
    val manifestPath: String,
    val md5Hex: String,
    val uncompressedSize: Long,
    val dataOffset: Long,
    val blockIndex: Int,
    val blockCount: Int,
)

data class PsarcArchiveInfo(
    val versionMajor: Int,
    val versionMinor: Int,
    val compression: PsarcCompression,
    val tocLength: Int,
    val tocEntrySize: Int,
    val tocEntries: Int,
    val blockSize: Int,
    val archiveFlags: Int,
    val totalArchiveBytes: Long,
    val entries: List<PsarcEntryInfo>,
) {
    val fileCount: Int get() = entries.size
    val totalUncompressedBytes: Long get() = entries.sumOf { it.uncompressedSize }
}

data class PsarcManifest(
    val versionMajor: Int = PsarcArchiveTools.VERSION_MAJOR,
    val versionMinor: Int = PsarcArchiveTools.VERSION_MINOR,
    val compression: PsarcCompression = PsarcCompression.ZLIB,
    val blockSize: Int = PsarcArchiveTools.DEFAULT_BLOCK_SIZE,
    val archiveFlags: Int = PsarcArchiveTools.FLAG_RELATIVE,
    val entries: List<String>,
)

data class PsarcExtractResult(
    val extractedFiles: Int,
    val createdDirectories: Int,
    val bytesWritten: Long,
    val manifestFile: File?,
)

data class PsarcPackResult(
    val outputFile: File,
    val entryCount: Int,
    val totalUncompressedBytes: Long,
    val totalCompressedBytes: Long,
    val compression: PsarcCompression,
    val blockSize: Int,
    val archiveFlags: Int,
)

/**
 * Clean-room PSARC v1.4 streaming archive inspector, extractor, and deterministic packer
 * supporting ZLIB and LZMA block compression.
 */
object PsarcArchiveTools {
    const val MAGIC = 0x50534152 // "PSAR"
    const val VERSION_MAJOR = 1
    const val VERSION_MINOR = 4
    const val HEADER_SIZE = 32
    const val TOC_ENTRY_SIZE = 30
    const val DEFAULT_BLOCK_SIZE = 65536
    const val FLAG_RELATIVE = 0
    const val FLAG_IGNORE_CASE = 1
    const val FLAG_ABSOLUTE = 2

    private const val MIN_BLOCK_SIZE = 256
    private const val MAX_BLOCK_SIZE = 16 * 1024 * 1024
    private const val MAX_TOC_ENTRIES = 1_000_000
    private const val MAX_TOC_LENGTH = 128 * 1024 * 1024
    private const val MAX_MANIFEST_BYTES = 32 * 1024 * 1024
    private const val MAX_LZMA_MEMORY_KB = 64 * 1024

    private data class RawTocEntry(
        val md5: ByteArray,
        val blockIndex: Int,
        val uncompressedSize: Long,
        val dataOffset: Long,
    )

    private data class ParsedArchive(
        val info: PsarcArchiveInfo,
        val zLengths: IntArray,
        val rawEntries: List<RawTocEntry>,
    )

    fun inspect(psarcFile: File): PsarcArchiveInfo {
        checkSafePath(psarcFile)
        if (!psarcFile.isFile) throw IOException("PSARC file not found: ${psarcFile.name}")
        return FileByteSource(psarcFile).use { inspect(it) }
    }

    fun inspect(source: SeekableByteSource): PsarcArchiveInfo = parseArchive(source, CancellationToken.NONE).info

    fun extract(
        psarcFile: File,
        outDir: File,
        selectedPaths: Set<String>? = null,
        writeManifestFile: File? = null,
        listener: TaskProgressListener? = null,
        cancellation: CancellationToken = CancellationToken.NONE,
    ): PsarcExtractResult {
        checkSafePath(psarcFile)
        checkSafePath(outDir)
        if (!psarcFile.isFile) throw IOException("PSARC file not found: ${psarcFile.name}")
        if (!outDir.exists() && !outDir.mkdirs()) {
            throw IOException("Failed to create output directory: ${outDir.name}")
        }
        if (!outDir.isDirectory) throw IOException("Output path is not a directory: ${outDir.name}")
        val target = DirectoryExtractionTarget(outDir)
        return FileByteSource(psarcFile).use { source ->
            extract(source, target, selectedPaths, writeManifestFile, listener, cancellation)
        }
    }

    fun extract(
        source: SeekableByteSource,
        target: ExtractionTarget,
        selectedPaths: Set<String>? = null,
        writeManifestFile: File? = null,
        listener: TaskProgressListener? = null,
        cancellation: CancellationToken = CancellationToken.NONE,
    ): PsarcExtractResult {
        listener?.onProgress(TaskProgress(TaskStage.PREPARING, 0L, 0L, "reading PSARC TOC"))
        cancellation.throwIfCancelled()
        val parsed = parseArchive(source, cancellation)
        val info = parsed.info

        val chosen = if (selectedPaths == null) {
            info.entries
        } else {
            val normalizedFilter = selectedPaths.map { it.trim('/').replace('\\', '/') }.filter { it.isNotEmpty() }.toSet()
            info.entries.filter { entry ->
                normalizedFilter.any { sel -> entry.path == sel || entry.path.startsWith("$sel/") }
            }
        }

        val destination = if (target is DirectoryExtractionTarget) ExclusiveDirectoryTarget(target) else target
        val parentDirs = linkedSetOf<String>()
        for (entry in chosen) {
            val slash = entry.path.lastIndexOf('/')
            if (slash > 0) {
                var idx = entry.path.indexOf('/')
                while (idx > 0) {
                    parentDirs += entry.path.substring(0, idx)
                    idx = entry.path.indexOf('/', idx + 1)
                }
            }
        }
        val planned = parentDirs.map { it to true } + chosen.map { it.path to false }
        destination.prepare(planned, includeManifest = false)

        if (writeManifestFile != null) {
            checkSafePath(writeManifestFile)
            require(Files.notExists(writeManifestFile.toPath(), NOFOLLOW_LINKS)) {
                "Manifest file already exists: ${writeManifestFile.name}"
            }
        }

        val totalBytes = chosen.sumOf { it.uncompressedSize }
        var writtenBytes = 0L
        var extractedFiles = 0
        var createdDirs = 0
        var writtenManifest: File? = null
        try {
            for (dir in parentDirs) {
                cancellation.throwIfCancelled()
                destination.ensureDirectory(dir)
                createdDirs++
            }
            for ((idx, entry) in chosen.withIndex()) {
                cancellation.throwIfCancelled()
                destination.openFile(entry.path, entry.uncompressedSize).use { handle ->
                    if (entry.uncompressedSize > 0L) {
                        streamEntryBlocks(
                            source = source,
                            compression = info.compression,
                            blockSize = info.blockSize,
                            zLengths = parsed.zLengths,
                            entry = parsed.rawEntries[entry.index],
                            cancellation = cancellation,
                        ) { blockData, length ->
                            handle.writeFully(ByteBuffer.wrap(blockData, 0, length))
                            writtenBytes += length.toLong()
                            listener?.onProgress(
                                TaskProgress(
                                    stage = TaskStage.UNPACKING,
                                    bytesProcessed = writtenBytes,
                                    totalBytes = totalBytes,
                                    currentItem = entry.path,
                                    itemsProcessed = idx + 1,
                                    totalItems = chosen.size,
                                ),
                            )
                        }
                    } else {
                        listener?.onProgress(
                            TaskProgress(
                                stage = TaskStage.UNPACKING,
                                bytesProcessed = writtenBytes,
                                totalBytes = totalBytes,
                                currentItem = entry.path,
                                itemsProcessed = idx + 1,
                                totalItems = chosen.size,
                            ),
                        )
                    }
                }
                extractedFiles++
            }

            if (writeManifestFile != null) {
                cancellation.throwIfCancelled()
                val manifest = PsarcManifest(
                    versionMajor = info.versionMajor,
                    versionMinor = info.versionMinor,
                    compression = info.compression,
                    blockSize = info.blockSize,
                    archiveFlags = info.archiveFlags,
                    entries = chosen.map { it.path },
                )
                writeManifest(manifest, writeManifestFile)
                writtenManifest = writeManifestFile
            }

            listener?.onProgress(
                TaskProgress(TaskStage.FINALIZING, totalBytes, totalBytes, "", chosen.size, chosen.size),
            )
            return PsarcExtractResult(
                extractedFiles = extractedFiles,
                createdDirectories = createdDirs,
                bytesWritten = writtenBytes,
                manifestFile = writtenManifest,
            )
        } catch (t: Throwable) {
            destination.cleanupPartial()
            if (writtenManifest != null) {
                runCatching { Files.deleteIfExists(writtenManifest.toPath()) }
            }
            throw t
        }
    }

    fun pack(
        sourceDir: File,
        outputFile: File,
        compression: PsarcCompression = PsarcCompression.ZLIB,
        blockSize: Int = DEFAULT_BLOCK_SIZE,
        flags: Int = FLAG_RELATIVE,
        manifestFile: File? = null,
        listener: TaskProgressListener? = null,
        cancellation: CancellationToken = CancellationToken.NONE,
    ): PsarcPackResult {
        checkSafePath(sourceDir)
        checkSafePath(outputFile)
        require(sourceDir.isDirectory) { "Source path is not a directory: ${sourceDir.name}" }
        require(blockSize in MIN_BLOCK_SIZE..MAX_BLOCK_SIZE) { "Block size out of bounds: $blockSize" }
        require(flags in 0..7) { "Unsupported PSARC archive flags: $flags" }

        listener?.onProgress(TaskProgress(TaskStage.PREPARING, 0L, 0L, sourceDir.name))
        cancellation.throwIfCancelled()

        val manifest = manifestFile?.let { readManifest(it) }
        val manifestCanonical = manifestFile?.canonicalFile
        val orderedFiles = collectSourceFiles(sourceDir, manifest, manifestCanonical)
        val totalUncompressed = orderedFiles.sumOf { it.second.length() }

        val manifestLines = orderedFiles.map { (relPath, _) ->
            if ((flags and FLAG_ABSOLUTE) != 0) "/$relPath" else relPath
        }
        val manifestBytes = manifestLines.joinToString("\n").toByteArray(Charsets.UTF_8)

        val tocEntries = 1 + orderedFiles.size
        require(tocEntries <= MAX_TOC_ENTRIES) { "Too many entries for PSARC archive: $tocEntries" }

        val zWidth = blockLengthFieldWidth(blockSize)
        val manifestBlockCount = blockCountForSize(manifestBytes.size.toLong(), blockSize)
        var totalBlocksLong = manifestBlockCount.toLong()
        for ((_, file) in orderedFiles) {
            totalBlocksLong += blockCountForSize(file.length(), blockSize).toLong()
        }
        require(totalBlocksLong <= Int.MAX_VALUE / zWidth) { "Block table exceeds addressable limit" }
        val totalBlocks = totalBlocksLong.toInt()

        val tocLengthLong = HEADER_SIZE.toLong() + tocEntries.toLong() * TOC_ENTRY_SIZE.toLong() + totalBlocks.toLong() * zWidth.toLong()
        require(tocLengthLong in HEADER_SIZE.toLong()..MAX_TOC_LENGTH.toLong()) {
            "PSARC TOC length out of bounds: $tocLengthLong"
        }
        val tocLength = tocLengthLong.toInt()

        val sink = newSink(outputFile)
        val zLengths = IntArray(totalBlocks)
        val rawToc = ArrayList<RawTocEntry>(tocEntries)
        var blockCursor = 0
        var processedBytes = 0L

        try {
            // Reserve header + TOC + block length table at the front of the file.
            sink.write(ByteArray(tocLength))

            // Entry 0: manifest
            val manifestOffset = sink.bytesWritten
            val manifestStartBlock = blockCursor
            blockCursor = writeCompressedBytes(
                data = manifestBytes,
                compression = compression,
                blockSize = blockSize,
                sink = sink,
                zLengths = zLengths,
                startBlock = blockCursor,
                cancellation = cancellation,
            )
            rawToc += RawTocEntry(
                md5 = ByteArray(16),
                blockIndex = manifestStartBlock,
                uncompressedSize = manifestBytes.size.toLong(),
                dataOffset = manifestOffset,
            )

            // Entries 1..N: user files streamed block by block
            val readBuf = ByteArray(blockSize)
            for ((idx, pair) in orderedFiles.withIndex()) {
                val (relPath, file) = pair
                cancellation.throwIfCancelled()
                checkSafePath(file)
                val fileSize = file.length()
                val entryOffset = sink.bytesWritten
                val entryStartBlock = blockCursor
                val manifestPath = manifestLines[idx]
                val hashInput = if ((flags and FLAG_IGNORE_CASE) != 0) {
                    manifestPath.lowercase(Locale.ROOT)
                } else {
                    manifestPath
                }
                val md5 = MessageDigest.getInstance("MD5").digest(hashInput.toByteArray(Charsets.UTF_8))

                if (fileSize > 0L) {
                    FileInputStream(file).use { fis ->
                        var remaining = fileSize
                        while (remaining > 0L) {
                            cancellation.throwIfCancelled()
                            val want = minOf(blockSize.toLong(), remaining).toInt()
                            readExact(fis, readBuf, want)
                            val compressed = compressBlock(readBuf, want, compression, blockSize)
                            val storedBytes = if (compressed.size < want) compressed else null
                            if (storedBytes != null) {
                                sink.write(storedBytes, 0, storedBytes.size)
                                zLengths[blockCursor++] = storedBytes.size
                            } else {
                                sink.write(readBuf, 0, want)
                                zLengths[blockCursor++] = if (want == blockSize) 0 else want
                            }
                            remaining -= want.toLong()
                            processedBytes += want.toLong()
                            listener?.onProgress(
                                TaskProgress(
                                    stage = TaskStage.PACKING,
                                    bytesProcessed = processedBytes,
                                    totalBytes = totalUncompressed,
                                    currentItem = relPath,
                                    itemsProcessed = idx + 1,
                                    totalItems = orderedFiles.size,
                                ),
                            )
                        }
                    }
                } else {
                    listener?.onProgress(
                        TaskProgress(
                            stage = TaskStage.PACKING,
                            bytesProcessed = processedBytes,
                            totalBytes = totalUncompressed,
                            currentItem = relPath,
                            itemsProcessed = idx + 1,
                            totalItems = orderedFiles.size,
                        ),
                    )
                }

                rawToc += RawTocEntry(
                    md5 = md5,
                    blockIndex = entryStartBlock,
                    uncompressedSize = fileSize,
                    dataOffset = entryOffset,
                )
            }

            check(blockCursor == totalBlocks) { "Internal PSARC block count mismatch ($blockCursor != $totalBlocks)" }

            val headerAndToc = encodeHeaderAndToc(
                compression = compression,
                tocLength = tocLength,
                tocEntries = tocEntries,
                blockSize = blockSize,
                flags = flags,
                entries = rawToc,
                zLengths = zLengths,
                zWidth = zWidth,
            )
            sink.seekAndPatch(0L, headerAndToc)
            val totalWritten = sink.bytesWritten
            sink.close()
            listener?.onProgress(
                TaskProgress(
                    stage = TaskStage.FINALIZING,
                    bytesProcessed = totalUncompressed,
                    totalBytes = totalUncompressed,
                    currentItem = outputFile.name,
                    itemsProcessed = orderedFiles.size,
                    totalItems = orderedFiles.size,
                ),
            )
            return PsarcPackResult(
                outputFile = outputFile,
                entryCount = orderedFiles.size,
                totalUncompressedBytes = totalUncompressed,
                totalCompressedBytes = totalWritten,
                compression = compression,
                blockSize = blockSize,
                archiveFlags = flags,
            )
        } catch (t: Throwable) {
            sink.deleteAllOutputs()
            throw t
        }
    }

    fun packFromManifest(
        sourceDir: File,
        outputFile: File,
        manifestFile: File,
        listener: TaskProgressListener? = null,
        cancellation: CancellationToken = CancellationToken.NONE,
    ): PsarcPackResult {
        val manifest = readManifest(manifestFile)
        return pack(
            sourceDir = sourceDir,
            outputFile = outputFile,
            compression = manifest.compression,
            blockSize = manifest.blockSize,
            flags = manifest.archiveFlags,
            manifestFile = manifestFile,
            listener = listener,
            cancellation = cancellation,
        )
    }

    fun writeManifest(manifest: PsarcManifest, outputFile: File) {
        val json = buildString {
            append("{\n")
            append("  \"versionMajor\": ").append(manifest.versionMajor).append(",\n")
            append("  \"versionMinor\": ").append(manifest.versionMinor).append(",\n")
            append("  \"compression\": ").append(jsonQuote(manifest.compression.tag)).append(",\n")
            append("  \"blockSize\": ").append(manifest.blockSize).append(",\n")
            append("  \"archiveFlags\": ").append(manifest.archiveFlags).append(",\n")
            append("  \"entries\": [")
            if (manifest.entries.isNotEmpty()) {
                append('\n')
                manifest.entries.forEachIndexed { idx, path ->
                    append("    ").append(jsonQuote(path))
                    if (idx < manifest.entries.lastIndex) append(',')
                    append('\n')
                }
                append("  ")
            }
            append("]\n")
            append("}\n")
        }
        newSink(outputFile).use { it.write(json.toByteArray(Charsets.UTF_8)) }
    }

    fun readManifest(manifestFile: File): PsarcManifest {
        checkSafePath(manifestFile)
        if (!manifestFile.isFile) throw IOException("PSARC manifest not found: ${manifestFile.name}")
        require(manifestFile.length() <= MAX_MANIFEST_BYTES) { "PSARC manifest exceeds size limit" }
        val text = manifestFile.readText(Charsets.UTF_8)
        val obj = SimpleJson.parseObject(text)
        val versionMajor = (obj["versionMajor"] as? Number)?.toInt() ?: VERSION_MAJOR
        val versionMinor = (obj["versionMinor"] as? Number)?.toInt() ?: VERSION_MINOR
        val compression = PsarcCompression.fromTag(
            (obj["compression"] as? String) ?: throw PsarcFormatException("Missing compression field in PSARC manifest"),
        )
        val blockSize = (obj["blockSize"] as? Number)?.toInt() ?: DEFAULT_BLOCK_SIZE
        val archiveFlags = (obj["archiveFlags"] as? Number)?.toInt() ?: FLAG_RELATIVE
        val rawEntries = (obj["entries"] as? List<*>)
            ?: throw PsarcFormatException("Missing entries array in PSARC manifest")
        val seen = HashSet<String>(rawEntries.size)
        val entries = rawEntries.map { item ->
            val path = item as? String ?: throw PsarcFormatException("Invalid entry in PSARC manifest")
            val validated = validateArchivePath(path, allowLeadingSlash = false)
            if (!seen.add(validated)) {
                throw PsarcFormatException("Duplicate entry in PSARC manifest: $validated")
            }
            validated
        }
        return PsarcManifest(
            versionMajor = versionMajor,
            versionMinor = versionMinor,
            compression = compression,
            blockSize = blockSize,
            archiveFlags = archiveFlags,
            entries = entries,
        )
    }

    private fun parseArchive(source: SeekableByteSource, cancellation: CancellationToken): ParsedArchive {
        if (source.size < HEADER_SIZE.toLong()) {
            throw PsarcFormatException("PSARC file too short for header: ${source.size} bytes")
        }
        val header = source.readBytesAt(0L, HEADER_SIZE)
        val bb = ByteBuffer.wrap(header).order(ByteOrder.BIG_ENDIAN)
        if (bb.getInt(0) != MAGIC) {
            throw PsarcFormatException("Invalid PSARC magic")
        }
        val versionMajor = bb.getShort(4).toInt() and 0xFFFF
        val versionMinor = bb.getShort(6).toInt() and 0xFFFF
        if (versionMajor != VERSION_MAJOR || versionMinor != VERSION_MINOR) {
            throw PsarcFormatException("Unsupported PSARC version: $versionMajor.$versionMinor")
        }
        val compression = PsarcCompression.fromTagInt(bb.getInt(8))
        val tocLength = bb.getInt(12)
        val tocEntrySize = bb.getInt(16)
        val tocEntries = bb.getInt(20)
        val blockSize = bb.getInt(24)
        val archiveFlags = bb.getInt(28)

        if (tocEntrySize != TOC_ENTRY_SIZE) {
            throw PsarcFormatException("Unsupported PSARC TOC entry size: $tocEntrySize")
        }
        if (tocEntries < 1 || tocEntries > MAX_TOC_ENTRIES) {
            throw PsarcFormatException("Invalid PSARC TOC entry count: $tocEntries")
        }
        if (blockSize < MIN_BLOCK_SIZE || blockSize > MAX_BLOCK_SIZE) {
            throw PsarcFormatException("Invalid PSARC block size: $blockSize")
        }
        if (tocLength < HEADER_SIZE || tocLength > MAX_TOC_LENGTH || tocLength.toLong() > source.size) {
            throw PsarcFormatException("Invalid PSARC TOC length: $tocLength")
        }

        val tocTableBytesLong = tocEntries.toLong() * tocEntrySize.toLong()
        if (!validArchiveSlice(HEADER_SIZE.toLong(), tocTableBytesLong, tocLength.toLong())) {
            throw PsarcFormatException("PSARC TOC entries exceed tocLength")
        }
        val zTableOffset = HEADER_SIZE + tocTableBytesLong.toInt()
        val zTableBytes = tocLength - zTableOffset
        val zWidth = blockLengthFieldWidth(blockSize)
        if (zTableBytes < 0 || zTableBytes % zWidth != 0) {
            throw PsarcFormatException("Invalid PSARC block length table size: $zTableBytes")
        }
        val totalBlocks = zTableBytes / zWidth

        val tocBytes = source.readBytesAt(HEADER_SIZE.toLong(), tocLength - HEADER_SIZE)
        val tocBb = ByteBuffer.wrap(tocBytes).order(ByteOrder.BIG_ENDIAN)
        val rawEntries = ArrayList<RawTocEntry>(tocEntries)
        for (i in 0 until tocEntries) {
            cancellation.throwIfCancelled()
            val base = i * TOC_ENTRY_SIZE
            val md5 = tocBytes.copyOfRange(base, base + 16)
            val blockIndex = tocBb.getInt(base + 16)
            val uncompressedSize = getUInt40Be(tocBytes, base + 20)
            val dataOffset = getUInt40Be(tocBytes, base + 25)
            val neededBlocks = blockCountForSize(uncompressedSize, blockSize)
            if (blockIndex < 0 || blockIndex.toLong() + neededBlocks.toLong() > totalBlocks.toLong()) {
                throw PsarcFormatException("PSARC entry $i block range out of bounds")
            }
            if (uncompressedSize > 0L && (dataOffset < tocLength.toLong() || dataOffset > source.size)) {
                throw PsarcFormatException("PSARC entry $i data offset out of bounds: $dataOffset")
            }
            rawEntries += RawTocEntry(md5, blockIndex, uncompressedSize, dataOffset)
        }

        val zLengths = IntArray(totalBlocks)
        var zPos = tocTableBytesLong.toInt()
        for (b in 0 until totalBlocks) {
            var v = 0
            for (k in 0 until zWidth) {
                v = (v shl 8) or (tocBytes[zPos++].toInt() and 0xFF)
            }
            zLengths[b] = v
        }

        // Read manifest (entry 0)
        val manifestEntry = rawEntries[0]
        if (manifestEntry.uncompressedSize > MAX_MANIFEST_BYTES.toLong()) {
            throw PsarcFormatException("PSARC manifest exceeds safety limit: ${manifestEntry.uncompressedSize}")
        }
        val manifestBuf = ByteArrayOutputStream(manifestEntry.uncompressedSize.toInt())
        if (manifestEntry.uncompressedSize > 0L) {
            streamEntryBlocks(
                source = source,
                compression = compression,
                blockSize = blockSize,
                zLengths = zLengths,
                entry = manifestEntry,
                cancellation = cancellation,
            ) { chunk, len ->
                manifestBuf.write(chunk, 0, len)
            }
        }
        val manifestText = manifestBuf.toByteArray().toString(Charsets.UTF_8)
        val manifestLines = if (tocEntries == 1) {
            emptyList()
        } else {
            manifestText
                .split('\n')
                .map { it.trimEnd('\r') }
                .let { lines -> if (lines.isNotEmpty() && lines.last().isEmpty() && lines.size == tocEntries) lines.dropLast(1) else lines }
        }
        if (manifestLines.size != tocEntries - 1) {
            throw PsarcFormatException(
                "PSARC manifest path count mismatch: expected ${tocEntries - 1}, got ${manifestLines.size}",
            )
        }

        val allowLeadingSlash = (archiveFlags and FLAG_ABSOLUTE) != 0
        val seenPaths = HashSet<String>(manifestLines.size)
        val entries = ArrayList<PsarcEntryInfo>(manifestLines.size)
        for (i in 1 until tocEntries) {
            val raw = rawEntries[i]
            val rawPath = manifestLines[i - 1]
            val normalized = validateArchivePath(rawPath, allowLeadingSlash = allowLeadingSlash)
            val dedupKey = if ((archiveFlags and FLAG_IGNORE_CASE) != 0) normalized.lowercase(Locale.ROOT) else normalized
            if (!seenPaths.add(dedupKey)) {
                throw PsarcFormatException("Duplicate PSARC path: $normalized")
            }
            entries += PsarcEntryInfo(
                index = i,
                path = normalized,
                manifestPath = rawPath,
                md5Hex = raw.md5.toHexLower(),
                uncompressedSize = raw.uncompressedSize,
                dataOffset = raw.dataOffset,
                blockIndex = raw.blockIndex,
                blockCount = blockCountForSize(raw.uncompressedSize, blockSize),
            )
        }

        val info = PsarcArchiveInfo(
            versionMajor = versionMajor,
            versionMinor = versionMinor,
            compression = compression,
            tocLength = tocLength,
            tocEntrySize = tocEntrySize,
            tocEntries = tocEntries,
            blockSize = blockSize,
            archiveFlags = archiveFlags,
            totalArchiveBytes = source.size,
            entries = entries,
        )
        return ParsedArchive(info, zLengths, rawEntries)
    }

    private inline fun streamEntryBlocks(
        source: SeekableByteSource,
        compression: PsarcCompression,
        blockSize: Int,
        zLengths: IntArray,
        entry: RawTocEntry,
        cancellation: CancellationToken,
        onBlock: (ByteArray, Int) -> Unit,
    ) {
        val blockCount = blockCountForSize(entry.uncompressedSize, blockSize)
        var filePos = entry.dataOffset
        var remaining = entry.uncompressedSize
        val outBuf = ByteArray(blockSize)
        for (b in 0 until blockCount) {
            cancellation.throwIfCancelled()
            val expectedLen = minOf(blockSize.toLong(), remaining).toInt()
            val zLen = zLengths[entry.blockIndex + b]
            val storedLen = if (zLen == 0) blockSize else zLen
            if (!validArchiveSlice(filePos, storedLen.toLong(), source.size)) {
                throw PsarcFormatException("PSARC block out of file bounds at offset $filePos (length $storedLen)")
            }
            if (zLen == 0 || storedLen == expectedLen) {
                if (storedLen != expectedLen) {
                    throw PsarcFormatException("Uncompressed PSARC block length mismatch: $storedLen != $expectedLen")
                }
                source.readFullyAt(filePos, outBuf, 0, expectedLen)
                onBlock(outBuf, expectedLen)
            } else {
                val compBuf = source.readBytesAt(filePos, storedLen)
                decompressBlock(compBuf, outBuf, expectedLen, compression)
                onBlock(outBuf, expectedLen)
            }
            filePos += storedLen.toLong()
            remaining -= expectedLen.toLong()
        }
    }

    private fun compressBlock(
        plain: ByteArray,
        length: Int,
        compression: PsarcCompression,
        blockSize: Int,
    ): ByteArray = when (compression) {
        PsarcCompression.ZLIB -> {
            val deflater = Deflater(Deflater.DEFAULT_COMPRESSION, false)
            try {
                deflater.setInput(plain, 0, length)
                deflater.finish()
                val out = ByteArrayOutputStream(length)
                val tmp = ByteArray(minOf(length.coerceAtLeast(256), 16 * 1024))
                while (!deflater.finished()) {
                    val n = deflater.deflate(tmp)
                    if (n > 0) out.write(tmp, 0, n) else if (deflater.needsInput()) break
                }
                out.toByteArray()
            } finally {
                deflater.end()
            }
        }
        PsarcCompression.LZMA -> {
            val options = LZMA2Options().apply {
                setPreset(3)
                setDictSize(blockSize.coerceIn(LZMA2Options.DICT_SIZE_MIN, 1 shl 20))
            }
            val out = ByteArrayOutputStream(length)
            LZMAOutputStream(out, options, length.toLong()).use { lzma ->
                lzma.write(plain, 0, length)
                lzma.finish()
            }
            out.toByteArray()
        }
    }

    private fun decompressBlock(
        compressed: ByteArray,
        outBuf: ByteArray,
        expectedLen: Int,
        compression: PsarcCompression,
    ) {
        when (compression) {
            PsarcCompression.ZLIB -> {
                val inflater = Inflater(false)
                try {
                    inflater.setInput(compressed)
                    var total = 0
                    while (!inflater.finished() && total < expectedLen) {
                        val n = try {
                            inflater.inflate(outBuf, total, expectedLen - total)
                        } catch (e: DataFormatException) {
                            throw PsarcFormatException("Corrupted PSARC zlib block", e)
                        }
                        if (n > 0) {
                            total += n
                        } else if (inflater.needsInput() || inflater.needsDictionary()) {
                            throw PsarcFormatException("Truncated PSARC zlib block")
                        } else {
                            break
                        }
                    }
                    if (total != expectedLen) {
                        throw PsarcFormatException("PSARC zlib block size mismatch: expected $expectedLen, got $total")
                    }
                } finally {
                    inflater.end()
                }
            }
            PsarcCompression.LZMA -> {
                val decoded = decompressLzmaBlock(compressed, expectedLen)
                System.arraycopy(decoded, 0, outBuf, 0, expectedLen)
            }
        }
    }

    private fun decompressLzmaBlock(compressed: ByteArray, expectedLen: Int): ByteArray {
        val hasStandardHeader = compressed.size >= 13 &&
            (compressed[0].toInt() and 0xFF) < 225 &&
            run {
                val headerSize = ByteBuffer.wrap(compressed).order(ByteOrder.LITTLE_ENDIAN).getLong(5)
                headerSize == expectedLen.toLong() || headerSize == -1L
            }

        val input = if (hasStandardHeader) {
            LZMAInputStream(ByteArrayInputStream(compressed), MAX_LZMA_MEMORY_KB)
        } else if (compressed.size >= 5 && (compressed[0].toInt() and 0xFF) < 225) {
            val props = compressed[0]
            val dictSize = ByteBuffer.wrap(compressed).order(ByteOrder.LITTLE_ENDIAN).getInt(1)
            LZMAInputStream(
                ByteArrayInputStream(compressed, 5, compressed.size - 5),
                expectedLen.toLong(),
                props,
                dictSize,
            )
        } else {
            throw PsarcFormatException("Invalid PSARC LZMA block header")
        }

        return input.use { stream ->
            val out = ByteArray(expectedLen)
            var pos = 0
            while (pos < expectedLen) {
                val n = stream.read(out, pos, expectedLen - pos)
                if (n <= 0) {
                    throw PsarcFormatException("Truncated PSARC LZMA block: expected $expectedLen, got $pos")
                }
                pos += n
            }
            if (stream.read() != -1) {
                throw PsarcFormatException("PSARC LZMA block produced trailing bytes beyond $expectedLen")
            }
            out
        }
    }

    private fun writeCompressedBytes(
        data: ByteArray,
        compression: PsarcCompression,
        blockSize: Int,
        sink: ChunkedOutputSink,
        zLengths: IntArray,
        startBlock: Int,
        cancellation: CancellationToken,
    ): Int {
        var cursor = startBlock
        var offset = 0
        while (offset < data.size) {
            cancellation.throwIfCancelled()
            val len = minOf(blockSize, data.size - offset)
            val slice = if (offset == 0 && len == data.size) data else data.copyOfRange(offset, offset + len)
            val compressed = compressBlock(slice, len, compression, blockSize)
            if (compressed.size < len) {
                sink.write(compressed, 0, compressed.size)
                zLengths[cursor++] = compressed.size
            } else {
                sink.write(slice, 0, len)
                zLengths[cursor++] = if (len == blockSize) 0 else len
            }
            offset += len
        }
        return cursor
    }

    private fun encodeHeaderAndToc(
        compression: PsarcCompression,
        tocLength: Int,
        tocEntries: Int,
        blockSize: Int,
        flags: Int,
        entries: List<RawTocEntry>,
        zLengths: IntArray,
        zWidth: Int,
    ): ByteArray {
        val out = ByteArray(tocLength)
        val bb = ByteBuffer.wrap(out).order(ByteOrder.BIG_ENDIAN)
        bb.putInt(0, MAGIC)
        bb.putShort(4, VERSION_MAJOR.toShort())
        bb.putShort(6, VERSION_MINOR.toShort())
        bb.putInt(8, compression.tagInt)
        bb.putInt(12, tocLength)
        bb.putInt(16, TOC_ENTRY_SIZE)
        bb.putInt(20, tocEntries)
        bb.putInt(24, blockSize)
        bb.putInt(28, flags)

        var pos = HEADER_SIZE
        for (entry in entries) {
            System.arraycopy(entry.md5, 0, out, pos, 16)
            bb.putInt(pos + 16, entry.blockIndex)
            putUInt40Be(out, pos + 20, entry.uncompressedSize)
            putUInt40Be(out, pos + 25, entry.dataOffset)
            pos += TOC_ENTRY_SIZE
        }
        for (len in zLengths) {
            for (shift in (zWidth - 1) downTo 0) {
                out[pos++] = (len ushr (shift * 8)).toByte()
            }
        }
        return out
    }

    private fun collectSourceFiles(
        sourceDir: File,
        manifest: PsarcManifest?,
        manifestCanonical: File?,
    ): List<Pair<String, File>> {
        val basePath = sourceDir.toPath()
        val discovered = linkedMapOf<String, File>()
        Files.walk(basePath).use { stream ->
            val iter = stream.iterator()
            while (iter.hasNext()) {
                val p = iter.next()
                if (p == basePath) continue
                val attrs = Files.readAttributes(p, BasicFileAttributes::class.java, NOFOLLOW_LINKS)
                require(!attrs.isSymbolicLink && (attrs.isRegularFile || attrs.isDirectory)) {
                    "Unsupported file type or symbolic link in source directory: ${p.fileName}"
                }
                if (attrs.isDirectory) continue
                val file = p.toFile()
                if (manifestCanonical != null && file.canonicalFile == manifestCanonical) continue
                val rel = validateArchivePath(basePath.relativize(p).toString().replace('\\', '/'), allowLeadingSlash = false)
                require(rel !in discovered) { "Duplicate source path: $rel" }
                discovered[rel] = file
            }
        }

        if (manifest == null) {
            return discovered.entries.sortedBy { it.key }.map { it.key to it.value }
        }

        val ordered = ArrayList<Pair<String, File>>(discovered.size)
        val remaining = LinkedHashMap(discovered)
        for (path in manifest.entries) {
            val file = remaining.remove(path)
                ?: throw IOException("Manifest entry missing from source directory: $path")
            ordered += path to file
        }
        remaining.entries.sortedBy { it.key }.forEach { ordered += it.key to it.value }
        return ordered
    }

    internal fun validateArchivePath(rawPath: String, allowLeadingSlash: Boolean): String {
        if (rawPath.isEmpty() || '\u0000' in rawPath || '\\' in rawPath) {
            throw PkgPathTraversalException("Invalid archive path: $rawPath")
        }
        val stripped = if (rawPath.startsWith('/')) {
            if (!allowLeadingSlash) {
                throw PkgPathTraversalException("Absolute archive path not permitted: $rawPath")
            }
            rawPath.substring(1)
        } else {
            rawPath
        }
        if (stripped.isEmpty() || stripped.endsWith('/')) {
            throw PkgPathTraversalException("Invalid archive path: $rawPath")
        }
        val segments = stripped.split('/')
        for (seg in segments) {
            if (seg.isEmpty() || seg == "." || seg == ".." || ':' in seg) {
                throw PkgPathTraversalException("Path traversal or invalid segment in archive path: $rawPath")
            }
            checkLeaf(seg)
        }
        return stripped
    }

    internal fun blockLengthFieldWidth(blockSize: Int): Int {
        var width = 1
        var limit = 256L
        while (limit < blockSize.toLong()) {
            width++
            limit = limit shl 8
        }
        return width
    }

    private fun blockCountForSize(size: Long, blockSize: Int): Int {
        if (size <= 0L) return 0
        val count = (size + blockSize.toLong() - 1L) / blockSize.toLong()
        require(count <= Int.MAX_VALUE.toLong()) { "Entry block count exceeds limit: $count" }
        return count.toInt()
    }

    private fun getUInt40Be(buf: ByteArray, offset: Int): Long =
        ((buf[offset].toLong() and 0xFFL) shl 32) or
            ((buf[offset + 1].toLong() and 0xFFL) shl 24) or
            ((buf[offset + 2].toLong() and 0xFFL) shl 16) or
            ((buf[offset + 3].toLong() and 0xFFL) shl 8) or
            (buf[offset + 4].toLong() and 0xFFL)

    private fun putUInt40Be(buf: ByteArray, offset: Int, value: Long) {
        require(value in 0L..0xFFFFFFFFFFL) { "40-bit integer out of range: $value" }
        buf[offset] = (value ushr 32).toByte()
        buf[offset + 1] = (value ushr 24).toByte()
        buf[offset + 2] = (value ushr 16).toByte()
        buf[offset + 3] = (value ushr 8).toByte()
        buf[offset + 4] = value.toByte()
    }

    private fun readExact(fis: FileInputStream, buf: ByteArray, length: Int) {
        var pos = 0
        while (pos < length) {
            val n = fis.read(buf, pos, length - pos)
            if (n <= 0) throw EOFException("Unexpected EOF while reading source file")
            pos += n
        }
    }

    private fun ByteArray.toHexLower(): String {
        val chars = "0123456789abcdef"
        val out = CharArray(size * 2)
        for (i in indices) {
            val v = this[i].toInt() and 0xFF
            out[i * 2] = chars[v ushr 4]
            out[i * 2 + 1] = chars[v and 0x0F]
        }
        return String(out)
    }
}

internal fun jsonQuote(value: String): String = buildString(value.length + 2) {
    append('"')
    for (c in value) {
        when (c) {
            '"' -> append("\\\"")
            '\\' -> append("\\\\")
            '\b' -> append("\\b")
            '\u000C' -> append("\\f")
            '\n' -> append("\\n")
            '\r' -> append("\\r")
            '\t' -> append("\\t")
            else -> if (c.code < 0x20) {
                append("\\u")
                append(c.code.toString(16).padStart(4, '0'))
            } else {
                append(c)
            }
        }
    }
    append('"')
}

internal object SimpleJson {
    fun parseObject(text: String): Map<String, Any?> {
        val parser = Parser(text)
        val result = parser.parseObject()
        parser.skipWs()
        if (!parser.eof()) throw IOException("Unexpected trailing JSON content")
        return result
    }

    private class Parser(private val s: String) {
        private var pos = 0

        fun eof(): Boolean = pos >= s.length

        fun skipWs() {
            while (pos < s.length && s[pos].isWhitespace()) pos++
        }

        fun parseValue(): Any? {
            skipWs()
            if (eof()) throw IOException("Unexpected end of JSON")
            return when (s[pos]) {
                '{' -> parseObject()
                '[' -> parseArray()
                '"' -> parseString()
                't' -> { expectLiteral("true"); true }
                'f' -> { expectLiteral("false"); false }
                'n' -> { expectLiteral("null"); null }
                '-', in '0'..'9' -> parseNumber()
                else -> throw IOException("Unexpected JSON token at $pos")
            }
        }

        fun parseObject(): Map<String, Any?> {
            skipWs()
            expect('{')
            val map = linkedMapOf<String, Any?>()
            skipWs()
            if (!eof() && s[pos] == '}') {
                pos++
                return map
            }
            while (true) {
                skipWs()
                val key = parseString()
                skipWs()
                expect(':')
                val value = parseValue()
                map[key] = value
                skipWs()
                if (eof()) throw IOException("Unterminated JSON object")
                when (s[pos]) {
                    ',' -> pos++
                    '}' -> { pos++; return map }
                    else -> throw IOException("Expected ',' or '}' in JSON object at $pos")
                }
            }
        }

        private fun parseArray(): List<Any?> {
            expect('[')
            val list = ArrayList<Any?>()
            skipWs()
            if (!eof() && s[pos] == ']') {
                pos++
                return list
            }
            while (true) {
                list += parseValue()
                skipWs()
                if (eof()) throw IOException("Unterminated JSON array")
                when (s[pos]) {
                    ',' -> pos++
                    ']' -> { pos++; return list }
                    else -> throw IOException("Expected ',' or ']' in JSON array at $pos")
                }
            }
        }

        private fun parseString(): String {
            expect('"')
            val sb = StringBuilder()
            while (pos < s.length) {
                val c = s[pos++]
                when (c) {
                    '"' -> return sb.toString()
                    '\\' -> {
                        if (pos >= s.length) throw IOException("Unterminated JSON escape")
                        when (val e = s[pos++]) {
                            '"' -> sb.append('"')
                            '\\' -> sb.append('\\')
                            '/' -> sb.append('/')
                            'b' -> sb.append('\b')
                            'f' -> sb.append('\u000C')
                            'n' -> sb.append('\n')
                            'r' -> sb.append('\r')
                            't' -> sb.append('\t')
                            'u' -> {
                                if (pos + 4 > s.length) throw IOException("Incomplete unicode escape in JSON")
                                val code = s.substring(pos, pos + 4).toInt(16)
                                sb.append(code.toChar())
                                pos += 4
                            }
                            else -> throw IOException("Unsupported JSON escape: \\$e")
                        }
                    }
                    else -> sb.append(c)
                }
            }
            throw IOException("Unterminated JSON string")
        }

        private fun parseNumber(): Number {
            val start = pos
            if (s[pos] == '-') pos++
            while (pos < s.length && s[pos] in '0'..'9') pos++
            var isFloat = false
            if (pos < s.length && s[pos] == '.') {
                isFloat = true
                pos++
                while (pos < s.length && s[pos] in '0'..'9') pos++
            }
            if (pos < s.length && (s[pos] == 'e' || s[pos] == 'E')) {
                isFloat = true
                pos++
                if (pos < s.length && (s[pos] == '+' || s[pos] == '-')) pos++
                while (pos < s.length && s[pos] in '0'..'9') pos++
            }
            val token = s.substring(start, pos)
            return if (isFloat) token.toDouble() else token.toLong()
        }

        private fun expect(ch: Char) {
            if (eof() || s[pos] != ch) throw IOException("Expected '$ch' in JSON at $pos")
            pos++
        }

        private fun expectLiteral(lit: String) {
            if (!s.startsWith(lit, pos)) throw IOException("Expected '$lit' in JSON at $pos")
            pos += lit.length
        }
    }
}

package dev.celldroid.isokit

import dev.celldroid.core.io.DirectoryExtractionTarget
import dev.celldroid.core.io.ExtractionTarget
import dev.celldroid.core.io.FileByteSource
import dev.celldroid.core.io.SeekableByteSource
import dev.celldroid.core.service.CancellationToken
import dev.celldroid.core.service.PkgPathTraversalException
import dev.celldroid.core.service.TaskProgress
import dev.celldroid.core.service.TaskProgressListener
import dev.celldroid.core.service.TaskStage
import java.io.EOFException
import java.io.File
import java.io.FileInputStream
import java.io.IOException
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.file.Files
import java.nio.file.LinkOption.NOFOLLOW_LINKS
import java.nio.file.attribute.BasicFileAttributes

class MselfFormatException(message: String, cause: Throwable? = null) : IOException(message, cause)

data class MselfEntryInfo(
    val index: Int,
    val path: String,
    val offset: Long,
    val size: Long,
    val flags: Int,
    val alignment: Int,
)

data class MselfContainerInfo(
    val formatVersion: Int,
    val headerSize: Int,
    val entrySize: Int,
    val entryCount: Int,
    val dataOffset: Long,
    val defaultAlignment: Int,
    val fileSize: Long,
    val entries: List<MselfEntryInfo>,
) {
    val totalPayloadBytes: Long get() = entries.sumOf { it.size }
}

data class MselfManifestEntry(
    val path: String,
    val flags: Int = 0,
    val alignment: Int = MselfContainerTools.DEFAULT_ALIGNMENT,
)

data class MselfManifest(
    val formatVersion: Int = MselfContainerTools.DEFAULT_FORMAT_VERSION,
    val headerSize: Int = MselfContainerTools.DEFAULT_HEADER_SIZE,
    val defaultAlignment: Int = MselfContainerTools.DEFAULT_ALIGNMENT,
    val entries: List<MselfManifestEntry>,
)

data class MselfExtractResult(
    val extractedFiles: Int,
    val createdDirectories: Int,
    val bytesWritten: Long,
    val manifestFile: File?,
)

data class MselfPackResult(
    val outputFile: File,
    val entryCount: Int,
    val totalPayloadBytes: Long,
    val totalContainerBytes: Long,
    val formatVersion: Int,
    val defaultAlignment: Int,
)

/**
 * Clean-room `.mself` big-endian container inspector, extractor, and deterministic packer
 * with manifest metadata preservation, overflow-safe slice validation, and `CREATE_NEW` I/O.
 */
object MselfContainerTools {
    const val MAGIC_MSF = 0x4D534600 // "MSF\0"
    const val DEFAULT_FORMAT_VERSION = 1
    const val DEFAULT_HEADER_SIZE = 64
    const val DEFAULT_ENTRY_SIZE = 64
    const val DEFAULT_ALIGNMENT = 16

    private const val MIN_HEADER_SIZE = 64
    private const val MAX_HEADER_SIZE = 4096
    private const val MIN_ENTRY_SIZE = 64
    private const val MAX_ENTRY_SIZE = 1024
    private const val ENTRY_FIXED_META_BYTES = 32
    private const val MAX_ENTRIES = 65_536
    private const val MAX_ALIGNMENT = 65_536
    private const val MAX_MANIFEST_BYTES = 16 * 1024 * 1024
    private const val STREAM_CHUNK_BYTES = 256 * 1024

    fun inspect(mselfFile: File): MselfContainerInfo {
        checkSafePath(mselfFile)
        if (!mselfFile.isFile) throw IOException("MSELF file not found: ${mselfFile.name}")
        return FileByteSource(mselfFile).use { inspect(it) }
    }

    fun inspect(source: SeekableByteSource): MselfContainerInfo {
        if (source.size < MIN_HEADER_SIZE.toLong()) {
            throw MselfFormatException("MSELF file too short for header: ${source.size} bytes")
        }
        val header = source.readBytesAt(0L, MIN_HEADER_SIZE)
        val bb = ByteBuffer.wrap(header).order(ByteOrder.BIG_ENDIAN)
        if (bb.getInt(0) != MAGIC_MSF) {
            throw MselfFormatException("Invalid MSELF magic")
        }
        val formatVersion = bb.getInt(4)
        val declaredFileSize = bb.getLong(8)
        val entryCount = bb.getInt(16)
        val headerSize = bb.getInt(20)
        val dataOffset = bb.getLong(24)
        val rawEntrySize = bb.getInt(32)
        val rawDefaultAlignment = bb.getInt(36)

        val entrySize = if (rawEntrySize == 0) DEFAULT_ENTRY_SIZE else rawEntrySize
        val defaultAlignment = if (rawDefaultAlignment == 0) DEFAULT_ALIGNMENT else rawDefaultAlignment

        if (formatVersion <= 0) {
            throw MselfFormatException("Invalid MSELF format version: $formatVersion")
        }
        if (headerSize < MIN_HEADER_SIZE || headerSize > MAX_HEADER_SIZE || headerSize.toLong() > source.size) {
            throw MselfFormatException("Invalid MSELF header size: $headerSize")
        }
        if (entryCount < 0 || entryCount > MAX_ENTRIES) {
            throw MselfFormatException("Invalid MSELF entry count: $entryCount")
        }
        if (entrySize < MIN_ENTRY_SIZE || entrySize > MAX_ENTRY_SIZE || entrySize % 8 != 0) {
            throw MselfFormatException("Invalid MSELF entry size: $entrySize")
        }
        if (declaredFileSize < 0L || (declaredFileSize > 0L && declaredFileSize > source.size)) {
            throw MselfFormatException("Declared MSELF file size exceeds actual source size: $declaredFileSize > ${source.size}")
        }
        if (!isValidAlignment(defaultAlignment)) {
            throw MselfFormatException("Invalid MSELF default alignment: $defaultAlignment")
        }

        val tableBytesLong = entryCount.toLong() * entrySize.toLong()
        if (!validArchiveSlice(headerSize.toLong(), tableBytesLong, source.size)) {
            throw MselfFormatException("MSELF entry table exceeds source bounds")
        }
        val tableEnd = headerSize.toLong() + tableBytesLong
        if (dataOffset < tableEnd || dataOffset > source.size) {
            throw MselfFormatException("MSELF data offset out of bounds: $dataOffset")
        }

        val tableBytes = if (tableBytesLong == 0L) ByteArray(0) else source.readBytesAt(headerSize.toLong(), tableBytesLong.toInt())
        val tableBb = ByteBuffer.wrap(tableBytes).order(ByteOrder.BIG_ENDIAN)
        val nameFieldLen = entrySize - ENTRY_FIXED_META_BYTES
        val seenPaths = HashSet<String>(entryCount)
        val entries = ArrayList<MselfEntryInfo>(entryCount)

        for (i in 0 until entryCount) {
            val base = i * entrySize
            val rawName = readNullTerminatedUtf8(tableBytes, base, nameFieldLen)
            val path = validateEntryPath(rawName)
            if (!seenPaths.add(path)) {
                throw MselfFormatException("Duplicate MSELF entry path: $path")
            }
            val metaBase = base + nameFieldLen
            val offset = tableBb.getLong(metaBase)
            val size = tableBb.getLong(metaBase + 8)
            val flags = tableBb.getInt(metaBase + 16)
            val alignment = tableBb.getInt(metaBase + 20)
            if (alignment != 0 && !isValidAlignment(alignment)) {
                throw MselfFormatException("Invalid alignment for MSELF entry $path: $alignment")
            }
            if (size < 0L || !validArchiveSlice(offset, size, source.size)) {
                throw MselfFormatException("MSELF entry '$path' slice out of bounds (offset=$offset, size=$size)")
            }
            if (size > 0L && offset < dataOffset) {
                throw MselfFormatException("MSELF entry '$path' overlaps container header/table")
            }
            entries += MselfEntryInfo(
                index = i,
                path = path,
                offset = offset,
                size = size,
                flags = flags,
                alignment = if (alignment == 0) defaultAlignment else alignment,
            )
        }

        return MselfContainerInfo(
            formatVersion = formatVersion,
            headerSize = headerSize,
            entrySize = entrySize,
            entryCount = entryCount,
            dataOffset = dataOffset,
            defaultAlignment = defaultAlignment,
            fileSize = if (declaredFileSize > 0L) declaredFileSize else source.size,
            entries = entries,
        )
    }

    fun extract(
        mselfFile: File,
        outDir: File,
        selectedPaths: Set<String>? = null,
        writeManifestFile: File? = null,
        listener: TaskProgressListener? = null,
        cancellation: CancellationToken = CancellationToken.NONE,
    ): MselfExtractResult {
        checkSafePath(mselfFile)
        checkSafePath(outDir)
        if (!mselfFile.isFile) throw IOException("MSELF file not found: ${mselfFile.name}")
        if (!outDir.exists() && !outDir.mkdirs()) {
            throw IOException("Failed to create output directory: ${outDir.name}")
        }
        if (!outDir.isDirectory) throw IOException("Output path is not a directory: ${outDir.name}")
        val target = DirectoryExtractionTarget(outDir)
        return FileByteSource(mselfFile).use { source ->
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
    ): MselfExtractResult {
        listener?.onProgress(TaskProgress(TaskStage.PREPARING, 0L, 0L, "reading MSELF container"))
        cancellation.throwIfCancelled()
        val info = inspect(source)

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
            var idx = entry.path.indexOf('/')
            while (idx > 0) {
                parentDirs += entry.path.substring(0, idx)
                idx = entry.path.indexOf('/', idx + 1)
            }
        }
        destination.prepare(parentDirs.map { it to true } + chosen.map { it.path to false }, includeManifest = false)

        if (writeManifestFile != null) {
            checkSafePath(writeManifestFile)
            require(Files.notExists(writeManifestFile.toPath(), NOFOLLOW_LINKS)) {
                "Manifest file already exists: ${writeManifestFile.name}"
            }
        }

        val totalBytes = chosen.sumOf { it.size }
        val buf = ByteArray(STREAM_CHUNK_BYTES)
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
                destination.openFile(entry.path, entry.size).use { handle ->
                    var remaining = entry.size
                    var srcPos = entry.offset
                    while (remaining > 0L) {
                        cancellation.throwIfCancelled()
                        val want = minOf(buf.size.toLong(), remaining).toInt()
                        source.readFullyAt(srcPos, buf, 0, want)
                        handle.writeFully(ByteBuffer.wrap(buf, 0, want))
                        srcPos += want.toLong()
                        remaining -= want.toLong()
                        writtenBytes += want.toLong()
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
                    if (entry.size == 0L) {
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
                val manifest = MselfManifest(
                    formatVersion = info.formatVersion,
                    headerSize = info.headerSize,
                    defaultAlignment = info.defaultAlignment,
                    entries = chosen.map { MselfManifestEntry(it.path, it.flags, it.alignment) },
                )
                writeManifest(manifest, writeManifestFile)
                writtenManifest = writeManifestFile
            }

            listener?.onProgress(
                TaskProgress(TaskStage.FINALIZING, totalBytes, totalBytes, "", chosen.size, chosen.size),
            )
            return MselfExtractResult(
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
        formatVersion: Int = DEFAULT_FORMAT_VERSION,
        alignment: Int = DEFAULT_ALIGNMENT,
        manifestFile: File? = null,
        listener: TaskProgressListener? = null,
        cancellation: CancellationToken = CancellationToken.NONE,
    ): MselfPackResult {
        checkSafePath(sourceDir)
        checkSafePath(outputFile)
        require(sourceDir.isDirectory) { "Source path is not a directory: ${sourceDir.name}" }

        listener?.onProgress(TaskProgress(TaskStage.PREPARING, 0L, 0L, sourceDir.name))
        cancellation.throwIfCancelled()

        val manifest = manifestFile?.let { readManifest(it) }
        val effectiveVersion = manifest?.formatVersion ?: formatVersion
        val effectiveHeaderSize = manifest?.headerSize ?: DEFAULT_HEADER_SIZE
        val effectiveAlignment = manifest?.defaultAlignment ?: alignment

        require(effectiveVersion > 0) { "Invalid MSELF format version: $effectiveVersion" }
        require(effectiveHeaderSize in MIN_HEADER_SIZE..MAX_HEADER_SIZE) { "Invalid MSELF header size: $effectiveHeaderSize" }
        require(isValidAlignment(effectiveAlignment)) { "Invalid MSELF alignment: $effectiveAlignment" }

        val items = collectSourceEntries(sourceDir, manifest, manifestFile?.canonicalFile, effectiveAlignment)
        require(items.size <= MAX_ENTRIES) { "Too many MSELF entries: ${items.size}" }

        val maxNameBytes = items.maxOfOrNull { it.path.toByteArray(Charsets.UTF_8).size + 1 } ?: 1
        val nameFieldLen = maxOf(32, alignUp(maxNameBytes.toLong(), 32).toInt())
        val entrySize = nameFieldLen + ENTRY_FIXED_META_BYTES
        require(entrySize <= MAX_ENTRY_SIZE) { "Entry path exceeds maximum MSELF table record length" }

        val tableBytes = items.size.toLong() * entrySize.toLong()
        val dataOffset = alignUp(effectiveHeaderSize.toLong() + tableBytes, effectiveAlignment)
        val totalPayloadBytes = items.sumOf { it.file.length() }

        // Precompute aligned entry offsets so we can stream in a single pass.
        var cursor = dataOffset
        val plannedEntries = ArrayList<PlannedEntry>(items.size)
        for (item in items) {
            val itemAlign = if (item.alignment > 0) item.alignment else effectiveAlignment
            cursor = alignUp(cursor, itemAlign)
            val fileSize = item.file.length()
            plannedEntries += PlannedEntry(
                path = item.path,
                file = item.file,
                offset = cursor,
                size = fileSize,
                flags = item.flags,
                alignment = itemAlign,
            )
            cursor += fileSize
        }
        val totalContainerBytes = cursor

        val sink = newSink(outputFile)
        val copyBuf = ByteArray(STREAM_CHUNK_BYTES)
        var writtenPayload = 0L
        try {
            sink.preallocate(totalContainerBytes)
            val header = ByteArray(effectiveHeaderSize)
            val hbb = ByteBuffer.wrap(header).order(ByteOrder.BIG_ENDIAN)
            hbb.putInt(0, MAGIC_MSF)
            hbb.putInt(4, effectiveVersion)
            hbb.putLong(8, totalContainerBytes)
            hbb.putInt(16, plannedEntries.size)
            hbb.putInt(20, effectiveHeaderSize)
            hbb.putLong(24, dataOffset)
            hbb.putInt(32, entrySize)
            hbb.putInt(36, effectiveAlignment)
            sink.write(header)

            val table = ByteArray(tableBytes.toInt())
            val tbb = ByteBuffer.wrap(table).order(ByteOrder.BIG_ENDIAN)
            for ((idx, entry) in plannedEntries.withIndex()) {
                val base = idx * entrySize
                val nameBytes = entry.path.toByteArray(Charsets.UTF_8)
                System.arraycopy(nameBytes, 0, table, base, nameBytes.size)
                val metaBase = base + nameFieldLen
                tbb.putLong(metaBase, entry.offset)
                tbb.putLong(metaBase + 8, entry.size)
                tbb.putInt(metaBase + 16, entry.flags)
                tbb.putInt(metaBase + 20, entry.alignment)
            }
            if (table.isNotEmpty()) sink.write(table)

            if (sink.bytesWritten < dataOffset) {
                writeZeroPadding(sink, dataOffset - sink.bytesWritten)
            }

            for ((idx, entry) in plannedEntries.withIndex()) {
                cancellation.throwIfCancelled()
                if (sink.bytesWritten < entry.offset) {
                    writeZeroPadding(sink, entry.offset - sink.bytesWritten)
                }
                check(sink.bytesWritten == entry.offset) { "MSELF alignment mismatch at ${entry.path}" }
                if (entry.size > 0L) {
                    checkSafePath(entry.file)
                    FileInputStream(entry.file).use { fis ->
                        var remaining = entry.size
                        while (remaining > 0L) {
                            cancellation.throwIfCancelled()
                            val want = minOf(copyBuf.size.toLong(), remaining).toInt()
                            val n = fis.read(copyBuf, 0, want)
                            if (n <= 0) throw EOFException("Unexpected EOF while packing ${entry.path}")
                            sink.write(copyBuf, 0, n)
                            remaining -= n.toLong()
                            writtenPayload += n.toLong()
                            listener?.onProgress(
                                TaskProgress(
                                    stage = TaskStage.PACKING,
                                    bytesProcessed = writtenPayload,
                                    totalBytes = totalPayloadBytes,
                                    currentItem = entry.path,
                                    itemsProcessed = idx + 1,
                                    totalItems = plannedEntries.size,
                                ),
                            )
                        }
                    }
                } else {
                    listener?.onProgress(
                        TaskProgress(
                            stage = TaskStage.PACKING,
                            bytesProcessed = writtenPayload,
                            totalBytes = totalPayloadBytes,
                            currentItem = entry.path,
                            itemsProcessed = idx + 1,
                            totalItems = plannedEntries.size,
                        ),
                    )
                }
            }

            check(sink.bytesWritten == totalContainerBytes) {
                "MSELF final container size mismatch (${sink.bytesWritten} != $totalContainerBytes)"
            }
            sink.close()
            listener?.onProgress(
                TaskProgress(
                    stage = TaskStage.FINALIZING,
                    bytesProcessed = totalPayloadBytes,
                    totalBytes = totalPayloadBytes,
                    currentItem = outputFile.name,
                    itemsProcessed = plannedEntries.size,
                    totalItems = plannedEntries.size,
                ),
            )
            return MselfPackResult(
                outputFile = outputFile,
                entryCount = plannedEntries.size,
                totalPayloadBytes = totalPayloadBytes,
                totalContainerBytes = totalContainerBytes,
                formatVersion = effectiveVersion,
                defaultAlignment = effectiveAlignment,
            )
        } catch (t: Throwable) {
            sink.deleteAllOutputs()
            throw t
        }
    }

    fun writeManifest(manifest: MselfManifest, outputFile: File) {
        val json = buildString {
            append("{\n")
            append("  \"formatVersion\": ").append(manifest.formatVersion).append(",\n")
            append("  \"headerSize\": ").append(manifest.headerSize).append(",\n")
            append("  \"defaultAlignment\": ").append(manifest.defaultAlignment).append(",\n")
            append("  \"entries\": [")
            if (manifest.entries.isNotEmpty()) {
                append('\n')
                manifest.entries.forEachIndexed { idx, entry ->
                    append("    { \"path\": ").append(jsonQuote(entry.path))
                        .append(", \"flags\": ").append(entry.flags)
                        .append(", \"alignment\": ").append(entry.alignment).append(" }")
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

    fun readManifest(manifestFile: File): MselfManifest {
        checkSafePath(manifestFile)
        if (!manifestFile.isFile) throw IOException("MSELF manifest not found: ${manifestFile.name}")
        require(manifestFile.length() <= MAX_MANIFEST_BYTES) { "MSELF manifest exceeds size limit" }
        val obj = SimpleJson.parseObject(manifestFile.readText(Charsets.UTF_8))
        val formatVersion = (obj["formatVersion"] as? Number)?.toInt() ?: DEFAULT_FORMAT_VERSION
        val headerSize = (obj["headerSize"] as? Number)?.toInt() ?: DEFAULT_HEADER_SIZE
        val defaultAlignment = (obj["defaultAlignment"] as? Number)?.toInt() ?: DEFAULT_ALIGNMENT
        val rawEntries = (obj["entries"] as? List<*>)
            ?: throw MselfFormatException("Missing entries array in MSELF manifest")
        val seen = HashSet<String>(rawEntries.size)
        val entries = rawEntries.map { raw ->
            val map = raw as? Map<*, *> ?: throw MselfFormatException("Invalid entry object in MSELF manifest")
            val rawPath = map["path"] as? String ?: throw MselfFormatException("Missing path in MSELF manifest entry")
            val path = validateEntryPath(rawPath)
            if (!seen.add(path)) throw MselfFormatException("Duplicate path in MSELF manifest: $path")
            val flags = (map["flags"] as? Number)?.toInt() ?: 0
            val entryAlignment = (map["alignment"] as? Number)?.toInt() ?: defaultAlignment
            require(isValidAlignment(entryAlignment)) { "Invalid alignment in MSELF manifest for $path: $entryAlignment" }
            MselfManifestEntry(path = path, flags = flags, alignment = entryAlignment)
        }
        return MselfManifest(
            formatVersion = formatVersion,
            headerSize = headerSize,
            defaultAlignment = defaultAlignment,
            entries = entries,
        )
    }

    private data class SourceItem(
        val path: String,
        val file: File,
        val flags: Int,
        val alignment: Int,
    )

    private data class PlannedEntry(
        val path: String,
        val file: File,
        val offset: Long,
        val size: Long,
        val flags: Int,
        val alignment: Int,
    )

    private fun collectSourceEntries(
        sourceDir: File,
        manifest: MselfManifest?,
        manifestCanonical: File?,
        defaultAlignment: Int,
    ): List<SourceItem> {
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
                val rel = validateEntryPath(basePath.relativize(p).toString().replace('\\', '/'))
                require(rel !in discovered) { "Duplicate source path: $rel" }
                discovered[rel] = file
            }
        }

        if (manifest == null) {
            return discovered.entries.sortedBy { it.key }.map { (rel, file) ->
                SourceItem(rel, file, flags = 0, alignment = defaultAlignment)
            }
        }

        val ordered = ArrayList<SourceItem>(discovered.size)
        val remaining = LinkedHashMap(discovered)
        for (entry in manifest.entries) {
            val file = remaining.remove(entry.path)
                ?: throw IOException("Manifest entry missing from source directory: ${entry.path}")
            ordered += SourceItem(entry.path, file, entry.flags, entry.alignment)
        }
        remaining.entries.sortedBy { it.key }.forEach { (rel, file) ->
            ordered += SourceItem(rel, file, flags = 0, alignment = defaultAlignment)
        }
        return ordered
    }

    private fun validateEntryPath(raw: String): String {
        if (raw.isEmpty() || '\u0000' in raw || '\\' in raw || raw.startsWith('/') || raw.endsWith('/')) {
            throw PkgPathTraversalException("Invalid MSELF entry path: $raw")
        }
        val segments = raw.split('/')
        for (seg in segments) {
            if (seg.isEmpty() || seg == "." || seg == ".." || ':' in seg) {
                throw PkgPathTraversalException("Path traversal or invalid segment in MSELF entry path: $raw")
            }
            checkLeaf(seg)
        }
        return raw
    }

    private fun readNullTerminatedUtf8(buf: ByteArray, offset: Int, maxLen: Int): String {
        var end = offset
        val limit = offset + maxLen
        while (end < limit && buf[end] != 0.toByte()) end++
        return String(buf, offset, end - offset, Charsets.UTF_8)
    }

    private fun isValidAlignment(alignment: Int): Boolean =
        alignment in 1..MAX_ALIGNMENT && (alignment and (alignment - 1)) == 0

    private fun alignUp(value: Long, alignment: Int): Long {
        if (alignment <= 1) return value
        val mask = alignment.toLong() - 1L
        return (value + mask) and mask.inv()
    }

    private fun writeZeroPadding(sink: dev.celldroid.core.io.ChunkedOutputSink, count: Long) {
        var rem = count
        val zeros = ByteArray(minOf(rem, 4096L).toInt())
        while (rem > 0L) {
            val chunk = minOf(rem, zeros.size.toLong()).toInt()
            sink.write(zeros, 0, chunk)
            rem -= chunk.toLong()
        }
    }
}

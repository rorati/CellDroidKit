package dev.celldroid.isokit

import dev.celldroid.core.io.ChunkedOutputSink
import dev.celldroid.core.service.CancellationToken
import dev.celldroid.core.service.DirectBufferPool
import dev.celldroid.core.service.TaskProgress
import dev.celldroid.core.service.TaskProgressListener
import dev.celldroid.core.service.TaskStage
import dev.celldroid.core.sfo.SfoDocument
import java.io.File
import java.io.IOException
import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlin.math.min

/**
 * Construtor limpo (GPL-3.0) de imagens ISO ECMA-119 + Joliet Level 3 + Setor 0/1
 * em streaming para arquivo único, partes FAT32 (`.iso.0+`) ou [ChunkedOutputSink] SAF.
 */
object IsoBuilder {
    private const val MAX_SINGLE_EXTENT_BYTES = 0xFFFFF800L // múltiplo de 2048 < 4 GiB
    private const val TAIL_PAD_SECTORS = 16
    private const val IO_CHUNK_BYTES = 1 * 1024 * 1024
    private const val MAX_JOLIET_NAME_CHARS = 64

    fun buildFromFolder(
        sourceDir: File,
        outputFile: File,
        splitFat32: Boolean = false,
        maxPartBytes: Long = FAT32_ISO_SPLIT_SIZE,
        volumeIdOverride: String? = null,
        listener: TaskProgressListener? = null,
        cancellation: CancellationToken = CancellationToken.NONE,
        options: IsoBuildOptions = IsoBuildOptions(),
    ): IsoBuildResult {
        listener?.onProgress(TaskProgress(TaskStage.PREPARING, 0, 0, "validando pasta"))
        val validation = IsoFolderValidator.validate(sourceDir)
        if (!validation.isValid) {
            throw IllegalArgumentException("Pasta inválida para ISO: ${validation.errors.joinToString("; ")}")
        }
        cancellation.throwIfCancelled()
        val prepared = prepareEntries(validation, options)
        val sink: ChunkedOutputSink = if (splitFat32) {
            NewPartsSink(outputFile, maxPartBytes)
        } else {
            newSink(outputFile)
        }
        return buildEntriesToSink(
            entries = prepared,
            sfo = validation.sfo,
            outputSink = sink,
            volumeIdOverride = options.volumeIdOverride ?: volumeIdOverride,
            listener = listener,
            cancellation = cancellation,
        )
    }

    fun buildToSink(
        sourceDir: File,
        outputSink: ChunkedOutputSink,
        volumeIdOverride: String? = null,
        listener: TaskProgressListener? = null,
        cancellation: CancellationToken = CancellationToken.NONE,
        options: IsoBuildOptions = IsoBuildOptions(),
    ): IsoBuildResult {
        try {
            listener?.onProgress(TaskProgress(TaskStage.PREPARING, 0, 0, "validando pasta"))
            val validation = IsoFolderValidator.validate(sourceDir)
            if (!validation.isValid) {
                throw IllegalArgumentException("Pasta inválida para ISO: ${validation.errors.joinToString("; ")}")
            }
            cancellation.throwIfCancelled()
            return buildEntriesToSink(
                entries = prepareEntries(validation, options),
                sfo = validation.sfo,
                outputSink = outputSink,
                volumeIdOverride = options.volumeIdOverride ?: volumeIdOverride,
                listener = listener,
                cancellation = cancellation,
            )
        } catch (t: Throwable) {
            runCatching { outputSink.deleteAllOutputs() }
            throw t
        }
    }

    private fun prepareEntries(validation: IsoFolderValidation, options: IsoBuildOptions): List<IsoFolderEntry> {
        val result = mutableListOf<IsoFolderEntry>()
        val paths = hashSetOf<String>()
        fun add(e: IsoFolderEntry) {
            require(paths.add(e.relPath)) { "Duplicate logical path" }
            result += e
        }
        val groups = validation.entries.filter { options.joinSplit666Files && !it.isDirectory && bigPart(it.relPath) }
            .groupBy { it.relPath.dropLast(6) }
        for (e in validation.entries) {
            if (options.omitUpdateDir && e.relPath.substringBefore('/').equals(UPDATE_DIR, true)) continue
            if (options.joinSplit666Files && !e.isDirectory && bigPart(e.relPath)) {
                val base = e.relPath.dropLast(6)
                val group = groups.getValue(base)
                if (e !== group.first()) continue
                val parts = validatePartSequence(group.map { it.file })
                add(e.copy(relPath = base, size = parts.sumOf { it.length() }, parts = parts))
            } else add(e)
        }
        val presence = IsoSfbAndLicTools.presence(result.map { it.relPath to it.isDirectory })
        fun generate(path: String, bytes: ByteArray) {
            add(IsoFolderEntry(path, File(path), false, bytes.size.toLong(), generated = bytes))
        }
        val id = validation.sfo?.titleId.orEmpty()
        if (options.generateMinimalSfbIfMissing && !presence.hasSfb) {
            generate(DISC_SFB_PATH, IsoSfbAndLicTools.generateMinimalSfb(id, if (presence.hasUpdateDir) "gu" else "g"))
        }
        if (options.generateLicDatIfMissing && !presence.hasLicDat) {
            val path = if (paths.any { it.equals(DISC_ROOT_DIR, true) }) GAME_LIC_PATH else LIC_PATH
            require(result.none { !it.isDirectory && path.startsWith(it.relPath + "/", true) })
            generate(path, IsoSfbAndLicTools.generateLicDat(id))
        }
        return result.sortedBy { it.relPath }
    }

    internal fun buildEntriesToSink(
        entries: List<IsoFolderEntry>,
        sfo: SfoDocument?,
        outputSink: ChunkedOutputSink,
        volumeIdOverride: String? = null,
        listener: TaskProgressListener? = null,
        cancellation: CancellationToken = CancellationToken.NONE,
        sourceProvider: ((IsoFolderEntry) -> dev.celldroid.core.io.SeekableByteSource)? = null,
        memoryBytesProvider: ((IsoFolderEntry) -> ByteArray?)? = null,
    ): IsoBuildResult {
        val rawTitleId = sfo?.titleId?.trim().orEmpty().ifEmpty { "HOMEBREW0" }
        val discId = formatDiscId(rawTitleId)
        val volumeId = (volumeIdOverride?.takeIf { it.isNotBlank() }
            ?: sfo?.title?.takeIf { it.isNotBlank() }
            ?: rawTitleId)
            .uppercase()
            .map { if (it in 'A'..'Z' || it in '0'..'9' || it == '_' || it == ' ') it else '_' }
            .joinToString("")
            .take(32)
            .ifEmpty { "ISO_VOLUME" }

        val root = DirNode("", null)
        for (entry in entries) {
            insertEntry(root, entry)
        }

        // Lista BFS de diretórios para tabelas de caminho (máximo padrão ECMA-119 = 65535 diretórios)
        val bfsDirs = collectBfsDirs(root)
        require(bfsDirs.size <= 65535) { "Quantidade de diretórios excede o limite ECMA-119 (${bfsDirs.size})" }
        assignUniqueNames(root)

        val isoDirsByBfs = sortBfsForTree(bfsDirs, joliet = false)
        val jolietDirsByBfs = sortBfsForTree(bfsDirs, joliet = true)
        val isoDirNumber = isoDirsByBfs.withIndex().associate { (i, d) -> d to (i + 1) }
        val jolietDirNumber = jolietDirsByBfs.withIndex().associate { (i, d) -> d to (i + 1) }

        val isoPathTableSize = computePathTableByteSize(isoDirsByBfs, joliet = false)
        val jolietPathTableSize = computePathTableByteSize(jolietDirsByBfs, joliet = true)
        val isoPathTableSectors = sectorsForBytes(isoPathTableSize.toLong())
        val jolietPathTableSectors = sectorsForBytes(jolietPathTableSize.toLong())

        var lbaCursor = 19L
        val isoPathLLba = lbaCursor; lbaCursor += isoPathTableSectors
        val isoPathMLba = lbaCursor; lbaCursor += isoPathTableSectors
        val jolietPathLLba = lbaCursor; lbaCursor += jolietPathTableSectors
        val jolietPathMLba = lbaCursor; lbaCursor += jolietPathTableSectors

        for (d in isoDirsByBfs) {
            d.isoDirLba = lbaCursor
            d.isoDirBytes = computeDirectoryByteSize(d, joliet = false)
            lbaCursor += sectorsForBytes(d.isoDirBytes.toLong())
        }
        for (d in jolietDirsByBfs) {
            d.jolietDirLba = lbaCursor
            d.jolietDirBytes = computeDirectoryByteSize(d, joliet = true)
            lbaCursor += sectorsForBytes(d.jolietDirBytes.toLong())
        }

        val allFiles = bfsDirs.flatMap { it.files }.sortedBy { it.relPath }
        for (f in allFiles) {
            if (f.size == 0L) {
                f.dataStartLba = lbaCursor
            } else {
                f.dataStartLba = lbaCursor
                lbaCursor += sectorsForBytes(f.size)
            }
        }
        val emptyDataPadSectors = if (allFiles.isEmpty()) 1 else 0
        lbaCursor += emptyDataPadSectors + TAIL_PAD_SECTORS
        val totalSectors = lbaCursor
        val totalSize = totalSectors * ISO_SECTOR_SIZE

        val direct = DirectBufferPool.acquire(IO_CHUNK_BYTES)
        try {
            outputSink.preallocate(totalSize)
            listener?.onProgress(TaskProgress(TaskStage.PACKING, 0, totalSize, volumeId))

            // 0..18: Setor 0, Setor 1, zeros 2..15, PVD, SVD, Term
            outputSink.write(IsoRegionTable.buildSector0(listOf(0L until totalSectors)))
            outputSink.write(buildSector1(discId))
            val zeros14 = ByteArray(14 * ISO_SECTOR_SIZE)
            outputSink.write(zeros14)
            outputSink.write(buildVolumeDescriptor(1, volumeId, totalSectors, isoPathTableSize, isoPathLLba, isoPathMLba, root.isoDirLba, root.isoDirBytes, joliet = false))
            outputSink.write(buildVolumeDescriptor(2, volumeId, totalSectors, jolietPathTableSize, jolietPathLLba, jolietPathMLba, root.jolietDirLba, root.jolietDirBytes, joliet = true))
            outputSink.write(buildTerminatorSector())

            // Path tables L & M (ISO & Joliet)
            outputSink.write(encodePathTable(isoDirsByBfs, isoDirNumber, littleEndian = true, joliet = false))
            outputSink.write(encodePathTable(isoDirsByBfs, isoDirNumber, littleEndian = false, joliet = false))
            outputSink.write(encodePathTable(jolietDirsByBfs, jolietDirNumber, littleEndian = true, joliet = true))
            outputSink.write(encodePathTable(jolietDirsByBfs, jolietDirNumber, littleEndian = false, joliet = true))

            // Directory sectors (ISO, then Joliet)
            for (d in isoDirsByBfs) {
                cancellation.throwIfCancelled()
                outputSink.write(encodeDirectorySectors(d, joliet = false))
            }
            for (d in jolietDirsByBfs) {
                cancellation.throwIfCancelled()
                outputSink.write(encodeDirectorySectors(d, joliet = true))
            }

            // File payloads streamed via DirectBufferPool
            fun reportChunk(idx: Int, relPath: String) {
                listener?.onProgress(
                    TaskProgress(TaskStage.PACKING, outputSink.bytesWritten, totalSize, relPath, idx, allFiles.size),
                )
            }
            for ((idx, f) in allFiles.withIndex()) {
                cancellation.throwIfCancelled()
                if (f.size == 0L) continue
                val inMemory = f.sourceEntry?.let { it.generated ?: memoryBytesProvider?.invoke(it) }
                if (inMemory != null) {
                    var offset = 0
                    while (offset < inMemory.size) {
                        cancellation.throwIfCancelled()
                        val want = minOf(direct.capacity(), inMemory.size - offset)
                        direct.clear()
                        direct.put(inMemory, offset, want)
                        direct.flip()
                        outputSink.writeDirect(direct)
                        offset += want
                        reportChunk(idx, f.relPath)
                    }
                } else {
                    var writtenFileBytes = 0L
                    val entry = requireNotNull(f.sourceEntry)
                    val input = sourceProvider?.invoke(entry) ?: if (entry.parts.isEmpty()) {
                        checkSafePath(f.file)
                        dev.celldroid.core.io.FileByteSource(f.file)
                    } else MultiPartIsoSource(entry.parts)
                    input.use { ch ->
                        require(ch.size == f.size)
                        while (writtenFileBytes < f.size) {
                            cancellation.throwIfCancelled()
                            val want = minOf(direct.capacity().toLong(), f.size - writtenFileBytes).toInt()
                            direct.clear()
                            direct.limit(want)
                            val got = ch.readDirectAt(writtenFileBytes, direct, want)
                            if (got <= 0) throw IOException("Leitura interrompida ao empacotar ${f.relPath}")
                            direct.flip()
                            outputSink.writeDirect(direct)
                            writtenFileBytes += got.toLong()
                            reportChunk(idx, f.relPath)
                        }
                    }
                }
                val rem = (f.size % ISO_SECTOR_SIZE).toInt()
                if (rem != 0) {
                    outputSink.write(ByteArray(ISO_SECTOR_SIZE - rem))
                }
                listener?.onProgress(
                    TaskProgress(TaskStage.PACKING, outputSink.bytesWritten, totalSize, f.relPath, idx + 1, allFiles.size),
                )
            }

            outputSink.write(ByteArray((emptyDataPadSectors + TAIL_PAD_SECTORS) * ISO_SECTOR_SIZE))
            cancellation.throwIfCancelled()
            check(outputSink.bytesWritten == totalSize) {
                "Tamanho final da ISO inconsistente (${outputSink.bytesWritten} != $totalSize)"
            }
            outputSink.close()
            listener?.onProgress(TaskProgress(TaskStage.FINALIZING, totalSize, totalSize, volumeId, allFiles.size, allFiles.size))

            return IsoBuildResult(
                outputFiles = outputSink.writtenFiles,
                outputLabels = outputSink.writtenLabels,
                totalSize = totalSize,
                totalSectors = totalSectors,
                volumeId = volumeId,
                discId = discId,
                fileCount = allFiles.size,
            )
        } catch (t: Throwable) {
            outputSink.deleteAllOutputs()
            throw t
        } finally {
            DirectBufferPool.release(direct)
        }
    }

    private class DirNode(
        val name: String,
        val parent: DirNode?,
    ) {
        var isoName: String = name
        var jolietName: String = name
        val subDirs = linkedMapOf<String, DirNode>()
        val files = ArrayList<FileNode>()
        var isoDirLba: Long = 0L
        var isoDirBytes: Int = 0
        var jolietDirLba: Long = 0L
        var jolietDirBytes: Int = 0
    }

    private class FileNode(
        val name: String,
        val relPath: String,
        val file: File,
        val size: Long,
        val sourceEntry: IsoFolderEntry? = null,
    ) {
        var isoName: String = name
        var jolietName: String = name
        var dataStartLba: Long = 0L
    }

    private fun insertEntry(root: DirNode, entry: IsoFolderEntry) {
        val parts = entry.relPath.split('/')
        var cur = root
        val limit = if (entry.isDirectory) parts.size else parts.size - 1
        for (i in 0 until limit) {
            val part = parts[i]
            cur = cur.subDirs.getOrPut(part) { DirNode(part, cur) }
        }
        if (!entry.isDirectory) {
            val fname = parts.last()
            cur.files += FileNode(fname, entry.relPath, entry.file, entry.size, entry)
        }
    }

    private fun collectBfsDirs(root: DirNode): List<DirNode> {
        val list = ArrayList<DirNode>()
        val q = ArrayDeque<DirNode>()
        q += root
        while (q.isNotEmpty()) {
            val d = q.removeFirst()
            list += d
            d.subDirs.values.sortedBy { it.name }.forEach { q += it }
        }
        return list
    }

    private fun sortBfsForTree(bfsDirs: List<DirNode>, joliet: Boolean): List<DirNode> {
        val root = bfsDirs.first()
        val list = ArrayList<DirNode>(bfsDirs.size)
        val q = ArrayDeque<DirNode>()
        q += root
        while (q.isNotEmpty()) {
            val d = q.removeFirst()
            list += d
            val children = d.subDirs.values.sortedWith { a, b ->
                compareBytesUnsigned(encodeNameBytes(a, joliet), encodeNameBytes(b, joliet))
            }
            children.forEach { q += it }
        }
        return list
    }

    private fun assignUniqueNames(dir: DirNode) {
        val usedIso = HashSet<String>()
        val usedJoliet = HashSet<String>()
        for (sub in dir.subDirs.values.sortedBy { it.name }) {
            sub.isoName = makeUniqueIsoName(sub.name, isDir = true, used = usedIso)
            sub.jolietName = makeUniqueJolietName(sub.name, isDir = true, used = usedJoliet)
            assignUniqueNames(sub)
        }
        for (f in dir.files.sortedBy { it.name }) {
            f.isoName = makeUniqueIsoName(f.name, isDir = false, used = usedIso)
            f.jolietName = makeUniqueJolietName(f.name, isDir = false, used = usedJoliet)
        }
    }

    private fun makeUniqueIsoName(raw: String, isDir: Boolean, used: MutableSet<String>): String {
        val sanitized = raw.uppercase().map { c ->
            when {
                c in 'A'..'Z' || c in '0'..'9' || c == '_' -> c
                !isDir && c == '.' -> '.'
                else -> '_'
            }
        }.joinToString("").trim('.').ifEmpty { "ITEM" }

        val maxBase = if (isDir) 30 else 28
        val base = if (sanitized.length <= maxBase) sanitized else sanitized.take(maxBase)
        var candidate = if (isDir) base else "$base;1"
        var n = 1
        while (!used.add(candidate)) {
            val suffix = "_$n"
            val trimmed = base.take((maxBase - suffix.length).coerceAtLeast(1)) + suffix
            candidate = if (isDir) trimmed else "$trimmed;1"
            n++
        }
        return candidate
    }

    internal fun makeUniqueJolietName(raw: String, isDir: Boolean, used: MutableSet<String>): String {
        val source = raw.ifEmpty { "item" }
        val dotIdx = if (!isDir) source.lastIndexOf('.') else -1
        val hasExtension = dotIdx > 0 && (source.length - dotIdx) in 2..20
        val stem = if (hasExtension) source.substring(0, dotIdx) else source
        val ext = if (hasExtension) source.substring(dotIdx) else ""

        val maxBaseStem = (MAX_JOLIET_NAME_CHARS - ext.length).coerceAtLeast(1)
        var candidate = safeTakeUtf16(stem, maxBaseStem) + ext
        var n = 1
        while (!used.add(candidate)) {
            val suffix = "_$n"
            val allowedStem = (MAX_JOLIET_NAME_CHARS - ext.length - suffix.length).coerceAtLeast(1)
            candidate = safeTakeUtf16(stem, allowedStem) + suffix + ext
            n++
        }
        return candidate
    }

    private fun safeTakeUtf16(value: String, maxChars: Int): String {
        if (maxChars <= 0) return ""
        if (value.length <= maxChars) return value
        val end = if (value[maxChars - 1].isHighSurrogate()) maxChars - 1 else maxChars
        return value.substring(0, end)
    }

    private fun encodeNameBytes(dir: DirNode, joliet: Boolean): ByteArray =
        if (dir.parent == null) {
            byteArrayOf(0)
        } else if (joliet) {
            dir.jolietName.toByteArray(Charsets.UTF_16BE)
        } else {
            dir.isoName.toByteArray(Charsets.US_ASCII)
        }

    private fun encodeFileBytes(file: FileNode, joliet: Boolean): ByteArray =
        if (joliet) file.jolietName.toByteArray(Charsets.UTF_16BE) else file.isoName.toByteArray(Charsets.US_ASCII)

    private fun computePathTableByteSize(dirs: List<DirNode>, joliet: Boolean): Int {
        var bytes = 0
        for (d in dirs) {
            val idLen = if (d.parent == null) 1 else encodeNameBytes(d, joliet).size
            val recLen = 8 + idLen + (idLen and 1)
            bytes += recLen
        }
        return bytes
    }

    private fun encodePathTable(
        dirs: List<DirNode>,
        dirNumbers: Map<DirNode, Int>,
        littleEndian: Boolean,
        joliet: Boolean,
    ): ByteArray {
        val rawLen = computePathTableByteSize(dirs, joliet)
        val total = sectorsForBytes(rawLen.toLong()).toInt() * ISO_SECTOR_SIZE
        val out = ByteArray(total)
        val bb = ByteBuffer.wrap(out).order(if (littleEndian) ByteOrder.LITTLE_ENDIAN else ByteOrder.BIG_ENDIAN)
        var pos = 0
        for (d in dirs) {
            val idBytes = encodeNameBytes(d, joliet)
            val lba = if (joliet) d.jolietDirLba else d.isoDirLba
            val parentNo = d.parent?.let { dirNumbers.getValue(it) } ?: 1
            out[pos] = idBytes.size.toByte()
            out[pos + 1] = 0
            bb.putInt(pos + 2, lba.toInt())
            bb.putShort(pos + 6, parentNo.toShort())
            System.arraycopy(idBytes, 0, out, pos + 8, idBytes.size)
            pos += 8 + idBytes.size + (idBytes.size and 1)
        }
        return out
    }

    private class PendingDirEntry(
        val idBytes: ByteArray,
        val extentLba: Long,
        val dataLen: Long,
        val flags: Int,
    ) {
        val recordLen: Int
            get() {
                val base = 33 + idBytes.size
                return base + (base and 1)
            }
    }

    private fun buildDirEntryList(dir: DirNode, joliet: Boolean): List<PendingDirEntry> {
        val list = ArrayList<PendingDirEntry>()
        val selfLba = if (joliet) dir.jolietDirLba else dir.isoDirLba
        val selfLen = (if (joliet) dir.jolietDirBytes else dir.isoDirBytes).toLong()
        val parent = dir.parent ?: dir
        val parentLba = if (joliet) parent.jolietDirLba else parent.isoDirLba
        val parentLen = (if (joliet) parent.jolietDirBytes else parent.isoDirBytes).toLong()

        list += PendingDirEntry(byteArrayOf(0), selfLba, selfLen, 0x02)
        list += PendingDirEntry(byteArrayOf(1), parentLba, parentLen, 0x02)

        val children = ArrayList<PendingDirEntry>()
        for (sub in dir.subDirs.values) {
            val subLba = if (joliet) sub.jolietDirLba else sub.isoDirLba
            val subLen = (if (joliet) sub.jolietDirBytes else sub.isoDirBytes).toLong()
            children += PendingDirEntry(encodeNameBytes(sub, joliet), subLba, subLen, 0x02)
        }
        val sortedSub = children.sortedWith { a, b -> compareBytesUnsigned(a.idBytes, b.idBytes) }
        val fileEntries = ArrayList<PendingDirEntry>()
        for (f in dir.files) {
            val nameBytes = encodeFileBytes(f, joliet)
            if (f.size <= MAX_SINGLE_EXTENT_BYTES) {
                fileEntries += PendingDirEntry(nameBytes, f.dataStartLba, f.size, 0x00)
            } else {
                var rem = f.size
                var curLba = f.dataStartLba
                while (rem > 0L) {
                    val partLen = min(MAX_SINGLE_EXTENT_BYTES, rem)
                    val more = rem > partLen
                    fileEntries += PendingDirEntry(nameBytes, curLba, partLen, if (more) 0x80 else 0x00)
                    curLba += sectorsForBytes(partLen)
                    rem -= partLen
                }
            }
        }
        val merged = (sortedSub + fileEntries).sortedWith { a, b -> compareBytesUnsigned(a.idBytes, b.idBytes) }
        list += merged
        return list
    }

    private fun computeDirectoryByteSize(dir: DirNode, joliet: Boolean): Int {
        // Os tamanhos e LBAs dos filhos não alteram recordLen, apenas o tamanho da tabela de bytes.
        val entries = buildDirEntryList(dir, joliet)
        var sectorOffset = 0
        var totalSectors = 1
        for (e in entries) {
            val recLen = e.recordLen
            if (sectorOffset + recLen > ISO_SECTOR_SIZE) {
                totalSectors++
                sectorOffset = 0
            }
            sectorOffset += recLen
        }
        return totalSectors * ISO_SECTOR_SIZE
    }

    private fun encodeDirectorySectors(dir: DirNode, joliet: Boolean): ByteArray {
        val entries = buildDirEntryList(dir, joliet)
        val outSize = if (joliet) dir.jolietDirBytes else dir.isoDirBytes
        val out = ByteArray(outSize)
        var cursor = 0
        for (e in entries) {
            val recLen = e.recordLen
            val inSector = cursor % ISO_SECTOR_SIZE
            if (inSector + recLen > ISO_SECTOR_SIZE) {
                cursor += ISO_SECTOR_SIZE - inSector
            }
            writeDirectoryRecord(out, cursor, e.extentLba, e.dataLen, e.flags, e.idBytes)
            cursor += recLen
        }
        return out
    }

    private fun writeDirectoryRecord(
        buf: ByteArray,
        offset: Int,
        extentLba: Long,
        dataLen: Long,
        flags: Int,
        idBytes: ByteArray,
    ) {
        val recLen = 33 + idBytes.size + ((33 + idBytes.size) and 1)
        buf[offset] = recLen.toByte()
        buf[offset + 1] = 0
        putBoth32(buf, offset + 2, extentLba.toInt())
        putBoth32(buf, offset + 10, dataLen.toInt())
        buf[offset + 18] = 126 // year - 1900 (2026)
        buf[offset + 19] = 1
        buf[offset + 20] = 1
        buf[offset + 21] = 0
        buf[offset + 22] = 0
        buf[offset + 23] = 0
        buf[offset + 24] = 0
        buf[offset + 25] = flags.toByte()
        buf[offset + 26] = 0
        buf[offset + 27] = 0
        putBoth16(buf, offset + 28, 1)
        buf[offset + 32] = idBytes.size.toByte()
        System.arraycopy(idBytes, 0, buf, offset + 33, idBytes.size)
    }

    private fun buildSector1(discId: String): ByteArray {
        val sec = ByteArray(ISO_SECTOR_SIZE)
        System.arraycopy(DISC_SECTOR1_MAGIC, 0, sec, 0, DISC_SECTOR1_MAGIC.size)
        for (i in 0x10 until 0x30) sec[i] = 0x20.toByte()
        val idBytes = discId.take(32).toByteArray(Charsets.US_ASCII)
        System.arraycopy(idBytes, 0, sec, 0x10, idBytes.size)
        return sec
    }

    private fun buildVolumeDescriptor(
        type: Int,
        volumeId: String,
        totalSectors: Long,
        pathTableSize: Int,
        pathLLba: Long,
        pathMLba: Long,
        rootDirLba: Long,
        rootDirBytes: Int,
        joliet: Boolean,
    ): ByteArray {
        val sec = ByteArray(ISO_SECTOR_SIZE)
        sec[0] = type.toByte()
        System.arraycopy(ISO_VOL_STD_ID, 0, sec, 1, ISO_VOL_STD_ID.size)
        sec[6] = 1
        for (i in 8 until 881) sec[i] = if (joliet) 0 else 0x20.toByte()

        if (joliet) {
            val volChars = volumeId.take(16).padEnd(16, ' ')
            val volBytes = volChars.toByteArray(Charsets.UTF_16BE)
            System.arraycopy(volBytes, 0, sec, 40, min(32, volBytes.size))
            // Sequência de escape UCS-2 Level 3 (%/E)
            sec[88] = 0x25.toByte()
            sec[89] = 0x2F.toByte()
            sec[90] = 0x45.toByte()
            for (i in 91 until 120) sec[i] = 0
        } else {
            val volBytes = volumeId.take(32).padEnd(32, ' ').toByteArray(Charsets.US_ASCII)
            System.arraycopy(volBytes, 0, sec, 40, 32)
            for (i in 88 until 120) sec[i] = 0
        }

        for (i in 72 until 80) sec[i] = 0
        putBoth32(sec, 80, totalSectors.toInt())
        putBoth16(sec, 120, 1)
        putBoth16(sec, 124, 1)
        putBoth16(sec, 128, ISO_SECTOR_SIZE)
        putBoth32(sec, 132, pathTableSize)
        putLe32(sec, 140, pathLLba.toInt())
        putLe32(sec, 144, 0)
        putBe32(sec, 148, pathMLba.toInt())
        putBe32(sec, 152, 0)

        for (i in 156 until 190) sec[i] = 0
        writeDirectoryRecord(sec, 156, rootDirLba, rootDirBytes.toLong(), 0x02, byteArrayOf(0))

        val volDate = "2026010100000000".toByteArray(Charsets.US_ASCII)
        for (off in intArrayOf(813, 830, 847, 864)) {
            System.arraycopy(volDate, 0, sec, off, 16)
            sec[off + 16] = 0
        }
        sec[881] = 1
        return sec
    }

    private fun buildTerminatorSector(): ByteArray {
        val sec = ByteArray(ISO_SECTOR_SIZE)
        sec[0] = 0xFF.toByte()
        System.arraycopy(ISO_VOL_STD_ID, 0, sec, 1, ISO_VOL_STD_ID.size)
        sec[6] = 1
        return sec
    }

    private fun formatDiscId(titleId: String): String {
        val clean = titleId.uppercase().filter { it in 'A'..'Z' || it in '0'..'9' }
        return if (clean.length == 9) "${clean.substring(0, 4)}-${clean.substring(4)}" else clean.ifEmpty { "DISC-00000" }
    }

    private fun sectorsForBytes(bytes: Long): Long = if (bytes <= 0L) 0L else (bytes + ISO_SECTOR_SIZE - 1L) / ISO_SECTOR_SIZE

    private fun compareBytesUnsigned(a: ByteArray, b: ByteArray): Int {
        val n = min(a.size, b.size)
        for (i in 0 until n) {
            val ua = a[i].toInt() and 0xFF
            val ub = b[i].toInt() and 0xFF
            if (ua != ub) return ua - ub
        }
        return a.size - b.size
    }

    private fun putLe32(buf: ByteArray, off: Int, v: Int) {
        buf[off] = v.toByte()
        buf[off + 1] = (v ushr 8).toByte()
        buf[off + 2] = (v ushr 16).toByte()
        buf[off + 3] = (v ushr 24).toByte()
    }

    private fun putBe32(buf: ByteArray, off: Int, v: Int) {
        buf[off] = (v ushr 24).toByte()
        buf[off + 1] = (v ushr 16).toByte()
        buf[off + 2] = (v ushr 8).toByte()
        buf[off + 3] = v.toByte()
    }

    private fun putBoth32(buf: ByteArray, off: Int, v: Int) {
        putLe32(buf, off, v)
        putBe32(buf, off + 4, v)
    }

    private fun putBoth16(buf: ByteArray, off: Int, v: Int) {
        buf[off] = v.toByte()
        buf[off + 1] = (v ushr 8).toByte()
        buf[off + 2] = (v ushr 8).toByte()
        buf[off + 3] = v.toByte()
    }
}

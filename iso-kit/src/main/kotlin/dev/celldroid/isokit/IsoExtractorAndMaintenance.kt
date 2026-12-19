package dev.celldroid.isokit

import dev.celldroid.core.crypto.JvmPkgCryptoEngine
import dev.celldroid.core.crypto.PkgCryptoEngine
import dev.celldroid.core.io.ChunkedOutputSink
import dev.celldroid.core.io.DirectoryExtractionTarget
import dev.celldroid.core.io.ExtractionTarget
import dev.celldroid.core.io.ExtractionFileHandle
import dev.celldroid.core.io.Fat32Splitter
import dev.celldroid.core.io.FileByteSource
import dev.celldroid.core.io.SeekableByteSource
import dev.celldroid.core.service.CancellationToken
import dev.celldroid.core.service.DirectBufferPool
import dev.celldroid.core.service.TaskProgress
import dev.celldroid.core.service.TaskProgressListener
import dev.celldroid.core.service.TaskStage
import dev.celldroid.core.sfo.SfoDocument
import dev.celldroid.core.sfo.SfoEntry
import dev.celldroid.core.sfo.SfoFormat
import dev.celldroid.core.sfo.SfoParser
import dev.celldroid.core.sfo.SfoWriter
import java.io.File
import java.io.IOException
import java.nio.ByteBuffer
import java.nio.ByteOrder

/** Extrator de imagens ISO em streaming (arquivo único, partes `.iso.0+` e `ExtractionTarget` SAF). */
class IsoExtractor(
    private val engine: PkgCryptoEngine = JvmPkgCryptoEngine(),
    private val cryptoThreads: Int = 2,
) {
    fun extract(
        isoFile: File,
        outDir: File,
        key16: ByteArray? = null,
        selectedPaths: Set<String>? = null,
        listener: TaskProgressListener? = null,
        cancellation: CancellationToken = CancellationToken.NONE,
        options: IsoExtractOptions = IsoExtractOptions(),
    ): IsoExtractResult {
        checkSafePath(outDir)
        if (!outDir.exists() && !outDir.mkdirs()) throw IOException("Não foi possível criar a pasta de destino")
        if (!outDir.isDirectory) throw IOException("Destino não é uma pasta")
        val target = DirectoryExtractionTarget(outDir)
        return IsoSplitFiles.openAuto(isoFile).use { source ->
            extractToTarget(source, target, key16, selectedPaths, listener, cancellation, options)
        }
    }

    fun extractToTarget(
        source: SeekableByteSource,
        target: ExtractionTarget,
        key16: ByteArray? = null,
        selectedPaths: Set<String>? = null,
        listener: TaskProgressListener? = null,
        cancellation: CancellationToken = CancellationToken.NONE,
        options: IsoExtractOptions = IsoExtractOptions(),
    ): IsoExtractResult {
        listener?.onProgress(TaskProgress(TaskStage.PREPARING, 0, 0, "lendo índice ISO"))
        cancellation.throwIfCancelled()
        val inspection = IsoInspector(engine).inspect(source, key16)
        val chosen = if (selectedPaths == null) {
            inspection.entries
        } else {
            val normalized = selectedPaths.map { it.trim('/').replace('\\', '/') }.toSet()
            inspection.entries.filter { e ->
                normalized.any { s -> e.path == s || e.path.startsWith("$s/") }
            }
        }

        val destination = if (target is DirectoryExtractionTarget) ExclusiveTarget(target) else target
        fun outputs(e: IsoEntry): List<Pair<String, Long>> {
            if (!options.splitFat32BigFiles || e.size <= options.maxBigFilePartBytes || e.isDirectory)
                return listOf(e.path to e.size)
            val limit = options.maxBigFilePartBytes
            val count = (e.size - 1) / limit + 1
            require(count <= 100)
            return List(count.toInt()) { i -> part666(e.path, i) to minOf(limit, e.size - limit * i) }
        }
        val planned = chosen.flatMap { e -> outputs(e).map { it.first to e.isDirectory } }
        require(planned.distinctBy { it.first }.size == planned.size)
        destination.prepare(planned, includeManifest = false)
        val table = IsoRegionTable.parse(source.readBytesAt(0L, ISO_SECTOR_SIZE), inspection.sectorCount)
        if (table.isEncryptedImage && key16 == null) {
            val needsKey = chosen.any { e ->
                !e.isDirectory && e.extents.any { ext ->
                    val secs = (ext.byteLength + ISO_SECTOR_SIZE - 1L) / ISO_SECTOR_SIZE
                    (0L until secs).any { off -> table.isSectorEncrypted(ext.startLba + off) }
                }
            }
            if (needsKey) {
                throw IllegalStateException("Imagem ISO criptografada: informe a chave externa ou arquivo .dkey.")
            }
        }

        val totalBytes = chosen.filter { !it.isDirectory }.sumOf { it.size }
        val chunkSectors = if (DirectBufferPool.maxPooledBytes <= 8L * 1024 * 1024) 512 else 1024
        val direct = DirectBufferPool.acquire(chunkSectors * ISO_SECTOR_SIZE)
        val threadedEngine = engine.withThreads(cryptoThreads)
        var writtenBytes = 0L
        var extractedFiles = 0
        var createdDirs = 0
        try {
            for ((idx, entry) in chosen.withIndex()) {
                cancellation.throwIfCancelled()
                if (entry.isDirectory) {
                    destination.ensureDirectory(entry.path)
                    createdDirs++
                    continue
                }
                val files = outputs(entry)
                PartWriter(destination, files).use { handle ->
                    for (ext in entry.extents) {
                        var extDone = 0L
                        while (extDone < ext.byteLength) {
                            cancellation.throwIfCancelled()
                            val remainingExt = ext.byteLength - extDone
                            val secOffset = extDone / ISO_SECTOR_SIZE
                            val curLba = ext.startLba + secOffset
                            val encrypted = table.isEncryptedImage && table.isSectorEncrypted(curLba)
                            // Mantém o lote dentro de um único estado (plano ou cifrado) para preservar IV por LBA.
                            var runSectors = 1
                            val maxRun = minOf(chunkSectors.toLong(), (remainingExt + ISO_SECTOR_SIZE - 1L) / ISO_SECTOR_SIZE).toInt()
                            while (runSectors < maxRun) {
                                val nextEnc = table.isEncryptedImage && table.isSectorEncrypted(curLba + runSectors)
                                if (nextEnc != encrypted) break
                                runSectors++
                            }
                            val byteReadLen = runSectors * ISO_SECTOR_SIZE
                            val copyBytes = minOf(byteReadLen.toLong(), remainingExt).toInt()
                            direct.clear()
                            direct.limit(byteReadLen)
                            source.readFullyDirectAt(curLba * ISO_SECTOR_SIZE, direct, byteReadLen)
                            direct.flip()
                            if (encrypted) {
                                val key = checkNotNull(key16)
                                threadedEngine.aes128CbcSectorsDirect(key, curLba, direct, runSectors, encrypt = false, threads = cryptoThreads)
                            }
                            direct.limit(copyBytes)
                            handle.writeFully(direct)
                            extDone += copyBytes.toLong()
                            writtenBytes += copyBytes.toLong()
                            listener?.onProgress(
                                TaskProgress(TaskStage.UNPACKING, writtenBytes, totalBytes, entry.path, idx + 1, chosen.size),
                            )
                        }
                    }
                }
                extractedFiles += files.size
            }
            cancellation.throwIfCancelled()
            listener?.onProgress(TaskProgress(TaskStage.FINALIZING, writtenBytes, totalBytes, "", chosen.size, chosen.size))
            return IsoExtractResult(
                extractedFiles = extractedFiles,
                createdDirectories = createdDirs,
                bytesWritten = writtenBytes,
                decrypted = table.isEncryptedImage && key16 != null,
            )
        } catch (t: Throwable) {
            destination.cleanupPartial()
            throw t
        } finally {
            DirectBufferPool.release(direct)
        }
    }
}

/** Divisão e junção de imagens ISO FAT32 (`.iso.0`, `.iso.1`, ...). */
object IsoSplitter {
    fun splitFile(
        source: File,
        outputBase: File = source,
        maxPartBytes: Long = FAT32_ISO_SPLIT_SIZE,
        listener: TaskProgressListener? = null,
        cancellation: CancellationToken = CancellationToken.NONE,
    ): List<File> {
        checkSafePath(source)
        if (!source.isFile) throw IOException("Imagem ISO não encontrada: ${source.name}")
        val sink = NewPartsSink(outputBase, maxPartBytes)
        FileByteSource(source).use { src ->
            Fat32Splitter.splitSource(src, source.name, sink, listener, cancellation)
        }
        return sink.writtenFiles
    }

    fun splitSource(
        source: SeekableByteSource,
        sourceName: String,
        outputSink: ChunkedOutputSink,
        listener: TaskProgressListener? = null,
        cancellation: CancellationToken = CancellationToken.NONE,
    ): Long = Fat32Splitter.splitSource(source, sourceName, outputSink, listener, cancellation)

    fun joinParts(
        parts: List<File>,
        destination: File,
        listener: TaskProgressListener? = null,
        cancellation: CancellationToken = CancellationToken.NONE,
    ): File {
        validatePartSequence(parts)
        MultiPartIsoSource(parts).use {
            Fat32Splitter.splitSource(it, destination.name, newSink(destination), listener, cancellation)
        }
        return destination
    }

    fun joinSources(
        parts: List<Pair<String, SeekableByteSource>>,
        outputSink: ChunkedOutputSink,
        listener: TaskProgressListener? = null,
        cancellation: CancellationToken = CancellationToken.NONE,
    ): Long = Fat32Splitter.joinSources(parts, outputSink, listener, cancellation)
}

/** Patch da versão mínima de sistema (`PS3_SYSTEM_VER`) no `PARAM.SFO` dentro de imagens ISO. */
object IsoSfoPatcher {
    private fun documentEntry(inspection: IsoInspection, bytes: ByteArray): IsoEntry {
        require(!inspection.isEncrypted && bytes.size <= IsoInspector.MAX_SFO_BYTES)
        SfoParser.parse(bytes)
        val inspector = IsoInspector()
        return requireNotNull(inspector.findEntry(inspection.entries, DISC_SFO_PATH)
            ?: inspector.findEntry(inspection.entries, "PARAM.SFO"))
    }

    fun patchSfoDocument(isoFile: File, newSfoBytes: ByteArray): IsoPatchResult {
        val parts = if (IsoSplitFiles.isPartName(isoFile.name) || !isoFile.exists())
            IsoSplitFiles.discoverParts(isoFile) else listOf(isoFile)
        val keys = parts.map(::identity)
        val inspection = IsoInspector().inspect(isoFile)
        val entry = documentEntry(inspection, newSfoBytes)
        require(entry.extents.size == 1 && entry.size in newSfoBytes.size.toLong()..IsoInspector.MAX_SFO_BYTES.toLong())
        val offset = entry.startLba * ISO_SECTOR_SIZE
        require(offset >= 0 && offset <= inspection.totalSize - entry.size && keys == parts.map(::identity))
        val labels = writeAcrossPartsInPlace(parts, offset, newSfoBytes.copyOf(entry.size.toInt()))
        return IsoPatchResult(inspection.sfo?.systemVer, SfoParser.parse(newSfoBytes).systemVer.orEmpty(),
            offset, inspection.totalSize, true, labels)
    }

    /** Rebuilds the logical tree so both directory trees and all moved extents remain consistent. */
    fun patchSfoDocumentToSink(source: SeekableByteSource, sink: ChunkedOutputSink, newSfoBytes: ByteArray,
                               listener: TaskProgressListener? = null, cancellation: CancellationToken = CancellationToken.NONE): IsoBuildResult {
        try {
            cancellation.throwIfCancelled()
            val inspection = IsoInspector().inspect(source)
            val sfo = documentEntry(inspection, newSfoBytes)
            val byPath = inspection.entries.associateBy { it.path }
            require(byPath.size == inspection.entries.size)
            val entries = inspection.entries.map { e ->
                val bytes = if (e === sfo) newSfoBytes else null
                IsoFolderEntry(e.path, File(e.path), e.isDirectory, bytes?.size?.toLong() ?: e.size, generated = bytes)
            }
            return IsoBuilder.buildEntriesToSink(entries, SfoParser.parse(newSfoBytes), sink, inspection.volumeId,
                listener, cancellation, sourceProvider = { IsoEntryView(source, byPath.getValue(it.relPath)) })
        } catch (t: Throwable) {
            sink.deleteAllOutputs()
            throw t
        }
    }


    private val VERSION_PATTERN = Regex("^[0-9]{2}\\.[0-9]{4}$")
    private const val STREAM_CHUNK_BYTES = 2 * 1024 * 1024
    private const val SFO_MAGIC_LE = 0x46535000 // "\0PSF"
    private const val TARGET_SFO_KEY = "PS3_SYSTEM_VER"
    private const val SYSTEM_VER_PATCH_BYTES = 8 // "00.0000\0"

    fun validateVersion(version: String): String {
        val trimmed = version.trim()
        require(VERSION_PATTERN.matches(trimmed)) {
            "Versão de sistema deve seguir o formato 00.0000 (ex.: 03.5500, recebido \"$version\")."
        }
        return trimmed
    }

    fun patchInPlace(
        isoFile: File,
        targetVersion: String,
        listener: TaskProgressListener? = null,
    ): IsoPatchResult {
        checkSafePath(isoFile)
        val version = validateVersion(targetVersion)
        val parts: List<File> = if (!IsoSplitFiles.isPartName(isoFile.name) && isoFile.isFile) {
            listOf(isoFile)
        } else {
            val discovered = IsoSplitFiles.discoverParts(isoFile)
            require(discovered.isNotEmpty()) { "Arquivo ISO não encontrado: ${isoFile.name}" }
            discovered
        }

        val (inspection, prepared) = if (parts.size == 1) {
            FileByteSource(parts[0]).use { source ->
                val ins = IsoInspector().inspect(source, partCountOverride = 1)
                ins to preparePatchedSfo(source, ins, version)
            }
        } else {
            MultiPartIsoSource(parts).use { source ->
                val ins = IsoInspector().inspect(source, partCountOverride = parts.size)
                ins to preparePatchedSfo(source, ins, version)
            }
        }

        val touchedLabels = writeAcrossPartsInPlace(parts, prepared.sfoByteOffset, prepared.patchedBytes)
        listener?.onProgress(TaskProgress(TaskStage.FINALIZING, inspection.totalSize, inspection.totalSize, version))
        return IsoPatchResult(
            previousVersion = prepared.previousVersion,
            updatedVersion = version,
            sfoStartOffset = prepared.sfoByteOffset,
            totalBytes = inspection.totalSize,
            inPlace = true,
            outputLabels = touchedLabels,
        )
    }

    fun patchToSink(
        source: SeekableByteSource,
        outputSink: ChunkedOutputSink,
        targetVersion: String,
        listener: TaskProgressListener? = null,
        cancellation: CancellationToken = CancellationToken.NONE,
    ): IsoPatchResult {
        val version = validateVersion(targetVersion)
        val inspection = IsoInspector().inspect(source)
        val prepared = preparePatchedSfo(source, inspection, version)
        val total = source.size
        val patchBytes = prepared.patchedBytes
        val patchStart = prepared.sfoByteOffset
        val patchEnd = patchStart + patchBytes.size.toLong()
        val chunkBytes = if (DirectBufferPool.maxPooledBytes <= 8L * 1024 * 1024) 1 * 1024 * 1024 else STREAM_CHUNK_BYTES
        val buf = DirectBufferPool.acquire(chunkBytes)
        try {
            outputSink.preallocate(total)
            var pos = 0L
            while (pos < total) {
                cancellation.throwIfCancelled()
                val want = minOf(buf.capacity().toLong(), total - pos).toInt()
                buf.clear()
                buf.limit(want)
                source.readFullyDirectAt(pos, buf, want)
                val chunkEnd = pos + want
                if (chunkEnd > patchStart && pos < patchEnd) {
                    val overlapStart = maxOf(pos, patchStart)
                    val overlapEnd = minOf(chunkEnd, patchEnd)
                    val len = (overlapEnd - overlapStart).toInt()
                    val dstIdx = (overlapStart - pos).toInt()
                    val srcIdx = (overlapStart - patchStart).toInt()
                    val view = buf.duplicate()
                    view.position(dstIdx)
                    view.put(patchBytes, srcIdx, len)
                }
                buf.clear()
                buf.limit(want)
                outputSink.writeDirect(buf)
                pos += want
                listener?.onProgress(TaskProgress(TaskStage.PACKING, pos, total, DISC_SFO_PATH))
            }
            cancellation.throwIfCancelled()
            outputSink.close()
            listener?.onProgress(TaskProgress(TaskStage.FINALIZING, total, total, version))
            return IsoPatchResult(
                previousVersion = prepared.previousVersion,
                updatedVersion = version,
                sfoStartOffset = patchStart,
                totalBytes = total,
                inPlace = false,
                outputLabels = outputSink.writtenLabels,
            )
        } catch (t: Throwable) {
            outputSink.deleteAllOutputs()
            throw t
        } finally {
            DirectBufferPool.release(buf)
        }
    }

    private fun writeAcrossPartsInPlace(parts: List<File>, globalOffset: Long, data: ByteArray): List<String> {
        require(globalOffset >= 0L) { "Offset do PARAM.SFO inválido: $globalOffset" }
        val touched = ArrayList<String>(1)
        var partBaseOffset = 0L
        var remaining = data.size
        var srcPos = 0
        var targetGlobal = globalOffset

        for (part in parts) {
            if (remaining <= 0) break
            val partLen = part.length()
            val partEnd = partBaseOffset + partLen
            if (targetGlobal >= partBaseOffset && targetGlobal < partEnd) {
                val localOffset = targetGlobal - partBaseOffset
                val chunk = minOf(remaining.toLong(), partEnd - targetGlobal).toInt()
                checkSafePath(part)
                java.nio.channels.FileChannel.open(part.toPath(), java.nio.file.StandardOpenOption.WRITE,
                    java.nio.file.LinkOption.NOFOLLOW_LINKS).use { channel ->
                    channel.position(localOffset)
                    val buf = ByteBuffer.wrap(data, srcPos, chunk)
                    while (buf.hasRemaining()) check(channel.write(buf) > 0)
                }
                touched += part.name
                targetGlobal += chunk.toLong()
                srcPos += chunk
                remaining -= chunk
            }
            partBaseOffset = partEnd
        }
        check(remaining == 0) {
            "PARAM.SFO fora dos limites das partes ISO ($remaining bytes restantes)."
        }
        return touched
    }

    private class PreparedSfoPatch(
        val previousVersion: String?,
        val sfoByteOffset: Long,
        val allocatedSectors: Int,
        val patchedBytes: ByteArray,
    )

    private fun preparePatchedSfo(
        source: SeekableByteSource,
        inspection: IsoInspection,
        targetVersion: String,
    ): PreparedSfoPatch {
        val entry = inspection.entries.firstOrNull { !it.isDirectory && it.path.equals(DISC_SFO_PATH, ignoreCase = true) }
            ?: inspection.entries.firstOrNull { !it.isDirectory && it.path.equals("PARAM.SFO", ignoreCase = true) }
            ?: throw IllegalStateException("PARAM.SFO não encontrado na imagem ISO.")
        require(entry.extents.size == 1) { "PARAM.SFO fragmentado não suportado para patch em linha." }
        val ext = entry.extents.first()
        require(ext.byteLength in 20L..IsoInspector.MAX_SFO_BYTES.toLong()) {
            "Tamanho de PARAM.SFO inválido para patch: ${ext.byteLength} bytes"
        }
        val allocatedSectors = ((ext.byteLength + ISO_SECTOR_SIZE - 1L) / ISO_SECTOR_SIZE).toInt().coerceAtLeast(1)
        val table = IsoRegionTable.parse(source.readBytesAt(0L, ISO_SECTOR_SIZE), inspection.sectorCount)
        if (table.isEncryptedImage && (0 until allocatedSectors).any { table.isSectorEncrypted(ext.startLba + it) }) {
            throw IllegalStateException("PARAM.SFO encontra-se em região criptografada: descriptografe a ISO antes de aplicar o patch.")
        }
        val origBytes = inspection.sfoBytes?.takeIf { it.size == ext.byteLength.toInt() }
            ?: source.readBytesAt(ext.startLba * ISO_SECTOR_SIZE, ext.byteLength.toInt())
        val doc = SfoParser.parse(origBytes)
        val previous = doc.systemVer

        // Patch binário cirúrgico de 8 bytes quando PS3_SYSTEM_VER já existe com maxLen >= 8,
        // preservando integralmente padding, slack e layout original de SFOs retail.
        val patchedBytes = trySurgicalSystemVerPatch(origBytes, targetVersion) ?: run {
            val updated = if (doc[TARGET_SFO_KEY] != null) {
                doc.withString(TARGET_SFO_KEY, targetVersion)
            } else {
                SfoDocument(doc.entries + SfoEntry.string(TARGET_SFO_KEY, targetVersion, SYSTEM_VER_PATCH_BYTES))
            }
            SfoWriter.write(updated)
        }

        val capacityBytes = allocatedSectors * ISO_SECTOR_SIZE
        require(patchedBytes.size <= capacityBytes) {
            "PARAM.SFO atualizado excede os setores alocados ($capacityBytes bytes)."
        }
        require(patchedBytes.size == origBytes.size) {
            "Patch de versão exige preservação exata do tamanho do PARAM.SFO (${patchedBytes.size} != ${origBytes.size})."
        }
        return PreparedSfoPatch(previous, ext.startLba * ISO_SECTOR_SIZE, allocatedSectors, patchedBytes)
    }

    private fun trySurgicalSystemVerPatch(origBytes: ByteArray, targetVersion: String): ByteArray? {
        if (origBytes.size < 20) return null
        val bb = ByteBuffer.wrap(origBytes).order(ByteOrder.LITTLE_ENDIAN)
        if (bb.getInt(0) != SFO_MAGIC_LE) return null
        val keyStart = bb.getInt(8)
        val dataStart = bb.getInt(12)
        val count = bb.getInt(16)
        if (count <= 0 || count > 4096) return null
        if (20L + count.toLong() * 16L > origBytes.size.toLong()) return null
        if (keyStart < 0 || keyStart > origBytes.size || dataStart < 0 || dataStart > origBytes.size) return null

        for (i in 0 until count) {
            val base = 20 + i * 16
            val keyOff = bb.getShort(base).toInt() and 0xFFFF
            val fmt = bb.getShort(base + 2).toInt() and 0xFFFF
            val len = bb.getInt(base + 4)
            val maxLen = bb.getInt(base + 8)
            val dataOff = bb.getInt(base + 12)

            val kPos = keyStart.toLong() + keyOff.toLong()
            if (kPos < 0L || kPos >= origBytes.size.toLong()) return null
            var kEnd = kPos.toInt()
            while (kEnd < origBytes.size && origBytes[kEnd] != 0.toByte()) kEnd++
            val key = String(origBytes, kPos.toInt(), kEnd - kPos.toInt(), Charsets.US_ASCII)
            if (key != TARGET_SFO_KEY) continue

            if (fmt != SfoFormat.UTF8 && fmt != SfoFormat.UTF8_SPECIAL) return null
            if (maxLen < SYSTEM_VER_PATCH_BYTES) return null
            val dPosLong = dataStart.toLong() + dataOff.toLong()
            if (dPosLong < 0L || dPosLong + SYSTEM_VER_PATCH_BYTES.toLong() > origBytes.size.toLong()) return null

            val patched = origBytes.copyOf()
            val dPos = dPosLong.toInt()
            val verBytes = targetVersion.toByteArray(Charsets.US_ASCII)
            check(verBytes.size == 7)
            System.arraycopy(verBytes, 0, patched, dPos, 7)
            patched[dPos + 7] = 0

            val desiredLen = if (fmt == SfoFormat.UTF8_SPECIAL) 7 else SYSTEM_VER_PATCH_BYTES
            if (len != desiredLen) {
                ByteBuffer.wrap(patched).order(ByteOrder.LITTLE_ENDIAN).putInt(base + 4, desiredLen)
            }
            return patched
        }
        return null
    }
}

class IsoEntryView(private val source: SeekableByteSource, private val entry: IsoEntry) : SeekableByteSource {
    override val size = entry.size
    override fun readAt(position: Long, buffer: ByteArray, offset: Int, length: Int): Int {
        var local = position
        for (extent in entry.extents) {
            if (local < extent.byteLength) return source.readAt(extent.startLba * ISO_SECTOR_SIZE + local,
                buffer, offset, minOf(length.toLong(), extent.byteLength - local).toInt())
            local -= extent.byteLength
        }
        return -1
    }
    override fun close() = Unit
}

private class ExclusiveTarget(private val delegate: DirectoryExtractionTarget) : ExtractionTarget by delegate {
    private val outputs = mutableListOf<ChunkedOutputSink>()
    override fun prepare(items: List<Pair<String, Boolean>>, includeManifest: Boolean) {
        delegate.prepare(items, includeManifest)
        items.forEach { (path, dir) ->
            require(path.split('/').none { it.isEmpty() || it == "." || it == ".." })
            val file = File(delegate.rootDir, path)
            checkSafePath(file)
            require(dir || !file.exists())
        }
    }

    override fun ensureDirectory(relativePath: String) {
        checkSafePath(File(delegate.rootDir, relativePath))
        delegate.ensureDirectory(relativePath)
    }

    override fun openFile(relativePath: String, expectedSize: Long): ExtractionFileHandle {
        val sink = newSink(File(delegate.rootDir, relativePath))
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

    override fun cleanupPartial() = outputs.forEach { it.deleteAllOutputs() }
}

private class PartWriter(private val target: ExtractionTarget, private val files: List<Pair<String, Long>>) : ExtractionFileHandle {
    private var index = 0
    private var remaining = files.first().second
    private var handle = target.openFile(files.first().first, remaining)

    override fun write(buffer: ByteBuffer): Int {
        if (remaining == 0L) {
            handle.close()
            val next = files[++index]
            remaining = next.second
            handle = target.openFile(next.first, remaining)
        }
        val slice = buffer.slice()
        slice.limit(minOf(buffer.remaining().toLong(), remaining).toInt())
        val n = handle.write(slice)
        check(n > 0)
        remaining -= n
        buffer.position(buffer.position() + n)
        return n
    }
    override fun close() = handle.close()
}

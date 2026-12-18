package dev.celldroid.core.service

import dev.celldroid.core.crypto.JvmPkgCryptoEngine
import dev.celldroid.core.crypto.PkgCryptoConstants
import dev.celldroid.core.crypto.PkgCryptoEngine
import dev.celldroid.core.format.PkgConstants
import dev.celldroid.core.format.PkgFormatException
import dev.celldroid.core.format.PkgHeader
import dev.celldroid.core.format.PkgMetadataEntry
import dev.celldroid.core.io.ChunkedOutputSink
import dev.celldroid.core.io.Fat32SplitOutputSink
import dev.celldroid.core.io.FileByteSource
import dev.celldroid.core.io.MultiPartPkgSource
import dev.celldroid.core.io.SingleFileOutputSink
import java.io.File
import java.nio.ByteBuffer

data class ResignResult(
    val outputFiles: List<File>,
    val header: PkgHeader,
    val executionProfile: PkgExecutionProfile? = null,
    val outputLabels: List<String> = outputFiles.map { it.name },
)

/** Converte a revisão e refaz a assinatura sem extrair os itens no sistema de arquivos. */
class PkgResigner(
    private val engine: PkgCryptoEngine = JvmPkgCryptoEngine(),
    private val chunkSize: Int = PkgVerifier.DEFAULT_CHUNK,
    private val governor: PkgPerformanceGovernor? = null,
) {
    init {
        require(chunkSize in PkgVerifier.MIN_CHUNK..PkgVerifier.MAX_CHUNK) { "Tamanho de bloco deve estar entre 1 e 8 MB" }
    }

    fun resign(
        sourceFile: File,
        outputFile: File,
        finalized: Boolean,
        splitFat32: Boolean = false,
        maxPartBytes: Long = PkgCryptoConstants.FAT32_SAFE_SPLIT_SIZE,
        listener: TaskProgressListener? = null,
        cancellation: CancellationToken = CancellationToken.NONE,
    ): ResignResult {
        listener?.onProgress(TaskProgress(TaskStage.PREPARING, 0, 0))
        cancellation.throwIfCancelled()

        return PkgArchive.open(sourceFile, engine).use { archive ->
            resignArchive(
                archive = archive,
                finalized = finalized,
                splitFat32 = splitFat32,
                isSharedStorage = PkgWorkloadStats.isSharedStoragePath(sourceFile) ||
                    PkgWorkloadStats.isSharedStoragePath(outputFile),
                targetCheck = { totalSize ->
                    val sourceFiles = when (val source = archive.source) {
                        is MultiPartPkgSource -> source.parts
                        is FileByteSource -> listOf(source.file)
                        else -> listOf(sourceFile)
                    }.map { it.canonicalFile }.toSet()
                    val targets = if (splitFat32) {
                        require(maxPartBytes > 0) { "Tamanho de parte inválido" }
                        val lastPart = (totalSize - 1) / maxPartBytes
                        require(lastPart < 100) { "A saída excede o limite de 100 partes" }
                        MultiPartPkgSource.discoverParts(outputFile) +
                            (0..lastPart.toInt()).map { MultiPartPkgSource.partFile(outputFile, it) }
                    } else {
                        listOf(outputFile)
                    }
                    require(targets.none { it.canonicalFile in sourceFiles }) { "O destino coincide com o pacote de origem" }
                },
                sinkProvider = {
                    if (splitFat32) Fat32SplitOutputSink(outputFile, maxPartBytes) else SingleFileOutputSink(outputFile)
                },
                listener = listener,
                cancellation = cancellation,
            )
        }
    }

    /** Reassina [archive] diretamente para um [ChunkedOutputSink] arbitrário (ex.: SAF USB OTG). */
    fun resign(
        archive: PkgArchive,
        outputSink: ChunkedOutputSink,
        finalized: Boolean,
        splitFat32: Boolean = false,
        isSharedStorage: Boolean = true,
        listener: TaskProgressListener? = null,
        cancellation: CancellationToken = CancellationToken.NONE,
    ): ResignResult {
        listener?.onProgress(TaskProgress(TaskStage.PREPARING, 0, 0))
        cancellation.throwIfCancelled()
        return resignArchive(
            archive = archive,
            finalized = finalized,
            splitFat32 = splitFat32,
            isSharedStorage = isSharedStorage,
            targetCheck = null,
            sinkProvider = { outputSink },
            listener = listener,
            cancellation = cancellation,
        )
    }

    private fun resignArchive(
        archive: PkgArchive,
        finalized: Boolean,
        splitFat32: Boolean,
        isSharedStorage: Boolean,
        targetCheck: ((Long) -> Unit)?,
        sinkProvider: () -> ChunkedOutputSink,
        listener: TaskProgressListener?,
        cancellation: CancellationToken,
    ): ResignResult {
        val original = archive.header
        if (!original.isDebug && !original.isRetail) throw PkgFormatException("Revisão de pacote incompatível")
        val sourceDataEnd = original.dataOffset + original.dataSize
        if (original.totalSize > archive.source.size || original.footerSize < PkgConstants.FOOTER_SIZE) {
            throw PkgFormatException("Rodapé incompleto")
        }

        val (metadataBlock, metadataCount) = updatedMetadata(archive, finalized)
        val metadataStart = original.metadataOffset.toLong()
        val oldTrailerEnd = archive.metadataBlockEnd + PkgConstants.METADATA_TRAILER_SIZE
        val gapStart = minOf(oldTrailerEnd, original.dataOffset)
        val gapSize = original.dataOffset - gapStart
        val dataOffset = metadataStart + metadataBlock.size + PkgConstants.METADATA_TRAILER_SIZE + gapSize
        val totalSize = dataOffset + original.dataSize + original.footerSize
        targetCheck?.invoke(totalSize)

        val headerBytes = archive.headerBytes.copyOf(0x80)
        ByteBuffer.wrap(headerBytes).apply {
            putShort(4, (if (finalized) PkgConstants.REVISION_RETAIL else PkgConstants.REVISION_DEBUG).toShort())
            putInt(0x0C, metadataCount)
            if (!original.hasExtendedHeader) putInt(0x10, if (finalized) PkgConstants.HEADER_SIZE else 0x80)
            putLong(0x18, totalSize)
            putLong(0x20, dataOffset)
        }
        val signedHeader = headerBytes + engine.signPkgBlock(headerBytes, finalized, original.pkgType)
        val header = PkgHeader.parse(signedHeader)
        val trailer = engine.signPkgBlock(metadataBlock, finalized, original.pkgType)
        val regions = portableRegions(archive)

        listener?.onProgress(TaskProgress(TaskStage.SIGNING, 0, totalSize, "cabeçalho"))
        cancellation.throwIfCancelled()
        val startNanos = System.nanoTime()
        var currentProfile = governor?.plan(
            PkgWorkloadStats.forStreaming(
                PkgOperationKind.RESIGN, totalSize, archive.items.size, finalized, splitFat32,
                isSharedStorage = isSharedStorage,
            ),
            engine,
        ) ?: PkgPerformanceGovernor.staticProfile(PkgOperationKind.RESIGN, chunkSize, engine)
        var activeEngine = engine.withThreads(currentProfile.cryptoThreads)
        var activeSourceCipher = PkgDataCipher(original, activeEngine)
        var activeTargetCipher = PkgDataCipher(header, activeEngine)
        var bytesSinceAdapt = 0L

        val sink = sinkProvider()
        val output = PkgSignedOutput(sink, engine, finalized, original.pkgType)
        try {
            if (currentProfile.usePreallocation) sink.preallocate(totalSize)
            val progress = ProgressThrottle(listener)
            // Leitura zero-copy (etapa 1) -> re-criptografia (etapa 2) -> gravação + SHA-1/CMAC (etapa 3).
            DirectBufferPipeline(currentProfile.chunkSize, currentProfile.bufferCount, cancellation = cancellation).run(
                produce = { pipeline ->
                    fun bytes(data: ByteArray) {
                        val batch = pipeline.acquire()
                        batch.inline = data
                        batch.length = data.size
                        pipeline.emit(batch)
                    }

                    fun range(start: Long, end: Long, reencrypt: Boolean = false, portable: Boolean = false) {
                        var position = start
                        while (position < end) {
                            cancellation.throwIfCancelled()
                            val batch = pipeline.acquire()
                            val length = minOf(batch.buffer.capacity().toLong(), end - position).toInt()
                            archive.readDirect(position, batch.buffer, length)
                            batch.length = length
                            batch.rel = position - original.dataOffset
                            batch.psp = portable
                            batch.transform = reencrypt
                            pipeline.emit(batch)
                            position += length
                        }
                    }

                    bytes(signedHeader)
                    range(PkgConstants.HEADER_SIZE.toLong(), metadataStart)
                    bytes(metadataBlock)
                    bytes(trailer)
                    range(gapStart, original.dataOffset)
                    var cursor = original.dataOffset
                    for (region in regions) {
                        val start = original.dataOffset + region.start
                        val end = original.dataOffset + region.end
                        range(cursor, start, reencrypt = true)
                        range(start, end, reencrypt = true, portable = true)
                        cursor = end
                    }
                    range(cursor, sourceDataEnd, reencrypt = true)
                    range(sourceDataEnd, original.totalSize - PkgConstants.FOOTER_SIZE)
                },
                transform = { batch ->
                    if (governor != null) {
                        bytesSinceAdapt += batch.length
                        if (bytesSinceAdapt >= GOVERNOR_RECHECK_BYTES) {
                            bytesSinceAdapt = 0L
                            val adapted = governor.adaptForRuntime(currentProfile, engine)
                            if (adapted !== currentProfile) {
                                currentProfile = adapted
                                activeEngine = engine.withThreads(adapted.cryptoThreads)
                                activeSourceCipher = PkgDataCipher(original, activeEngine)
                                activeTargetCipher = PkgDataCipher(header, activeEngine)
                            }
                        }
                    }
                    val length = batch.length
                    // Passada única (fundida no motor nativo); identidade quando as cifras coincidem.
                    activeSourceCipher.xorDualDirect(activeTargetCipher, batch.rel, batch.view(), length, batch.psp, batch.psp)
                },
                consume = { batch ->
                    cancellation.throwIfCancelled()
                    val inline = batch.inline
                    if (inline != null) output.write(inline) else output.writeDirect(batch.view())
                    progress.report(sink.bytesWritten) { TaskProgress(TaskStage.PACKING, sink.bytesWritten, totalSize) }
                },
            )
            listener?.onProgress(TaskProgress(TaskStage.SIGNING, sink.bytesWritten, totalSize, "rodapé"))
            cancellation.throwIfCancelled()
            output.writeFooter()
            check(sink.bytesWritten == totalSize) { "Tamanho final inconsistente" }
            sink.close()
            governor?.recordObservation(currentProfile, totalSize, System.nanoTime() - startNanos)
            listener?.onProgress(TaskProgress(TaskStage.FINALIZING, totalSize, totalSize))
            cancellation.throwIfCancelled()
            return ResignResult(sink.writtenFiles, header, currentProfile, sink.writtenLabels)
        } catch (t: Throwable) {
            sink.deleteAllOutputs()
            throw t
        } finally {
            output.close()
        }
    }

    private fun updatedMetadata(archive: PkgArchive, finalized: Boolean): Pair<ByteArray, Int> {
        val type = PkgMetadataEntry.TYPE_MAKE_PACKAGE_VERSION
        val version = if (finalized) PkgPacker.MAKE_VERSION_FINALIZED else PkgPacker.MAKE_VERSION_DEBUG
        val entries = archive.metadata.map { entry ->
            if (entry.type != type) entry else {
                val value = entry.value
                PkgMetadataEntry(type, value.copyOf(maxOf(4, value.size)).also { ByteBuffer.wrap(it).putInt(version) })
            }
        }.toMutableList()
        if (entries.none { it.type == type }) entries += PkgMetadataEntry.int32(type, version)
        val size = PkgMetadataEntry.encodedLength(entries)
        val paddedSize = PkgPacker.align16(archive.header.metadataOffset.toLong() + size) - archive.header.metadataOffset
        if (paddedSize > 64 * 1024) throw PkgFormatException("Metadados excedem o limite do pacote")
        val block = ByteBuffer.allocate(paddedSize.toInt())
        entries.forEach { block.put(it.encode()) }
        // Preserva os bytes de alinhamento quando o comprimento dos metadados é mantido.
        if (size.toLong() == archive.metadataEnd - archive.header.metadataOffset &&
            archive.metadataBlockEnd <= archive.header.dataOffset
        ) {
            block.put(archive.source.readBytesAt(archive.metadataEnd, block.remaining()))
        }
        return block.array() to entries.size
    }

    private data class Region(val start: Long, val end: Long, val portable: Boolean)

    /** A tabela e os nomes usam a chave principal. Somente os dados com a flag usam a outra chave. */
    private fun portableRegions(archive: PkgArchive): List<Region> {
        if (archive.header.pkgType == PkgConstants.PKG_TYPE_PORTABLE ||
            archive.items.none { it.size > 0 && it.entry.usesPspKey }
        ) return emptyList()

        val ranges = buildList {
            add(Region(0, archive.items.size.toLong() * PkgConstants.ITEM_ENTRY_SIZE, false))
            for (item in archive.items) {
                val entry = item.entry
                val nameStart = entry.nameOffset.toLong()
                if (entry.nameSize > 0) add(Region(nameStart, nameStart + entry.nameSize, false))
                if (item.size > 0) add(Region(entry.dataOffset, entry.dataOffset + item.size, entry.usesPspKey))
            }
        }.sortedBy { it.start }

        val merged = ArrayList<Region>()
        for (range in ranges) {
            val previous = merged.lastOrNull()
            if (previous == null || previous.end <= range.start) {
                merged += range
            } else {
                if (previous.portable != range.portable) {
                    throw PkgFormatException("Há regiões sobrepostas com chaves diferentes")
                }
                merged[merged.lastIndex] = previous.copy(end = maxOf(previous.end, range.end))
            }
        }
        return merged.filter { it.portable }
    }

    private companion object {
        const val GOVERNOR_RECHECK_BYTES = 32L * 1024 * 1024
    }
}

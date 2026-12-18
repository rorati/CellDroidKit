package dev.celldroid.core.service

import dev.celldroid.core.crypto.JvmPkgCryptoEngine
import dev.celldroid.core.crypto.PkgCryptoEngine
import dev.celldroid.core.format.PkgMetadataEntry
import dev.celldroid.core.io.DirectoryExtractionTarget
import dev.celldroid.core.io.ExtractionFileHandle
import dev.celldroid.core.io.ExtractionTarget
import dev.celldroid.core.project.RepackManifest
import java.io.File
import java.io.IOException
import java.nio.ByteBuffer
import java.util.concurrent.Future
import java.util.concurrent.atomic.AtomicInteger

enum class UnpackPreset {
    ALL,
    TROPHIES_ONLY,
    ROOT_INFO_MEDIA,
    C00_ONLY,
}

enum class UnpackFolderNaming {
    PACKAGE_NAME,
    INSTALL_DIRECTORY,
    TITLE_ID,
    CONTENT_ID,
}

data class UnpackResult(
    val outputDir: File,
    val extractedFiles: List<File>,
    val createdDirectories: List<File>,
    val manifestFile: File?,
    val bytesWritten: Long,
    val executionProfile: PkgExecutionProfile? = null,
)

data class TargetUnpackResult(
    val extractedPaths: List<String>,
    val createdDirectoryPaths: List<String>,
    val manifestWritten: Boolean,
    val bytesWritten: Long,
    val executionProfile: PkgExecutionProfile? = null,
)

/**
 * Extração completa ou seletiva em streaming (blocos de 1–8 MB), com proteção estrita
 * contra path traversal e limpeza dos arquivos parciais em cancelamento/falha.
 *
 * Pipeline: leitura zero-copy (arquivos pequenos e contíguos agrupados no mesmo buffer) ->
 * descriptografia in-place -> escrita por lote ou em fluxo (`FileChannel`) na thread chamadora.
 */
class PkgUnpacker(
    private val engine: PkgCryptoEngine = JvmPkgCryptoEngine(),
    private val chunkSize: Int = PkgVerifier.DEFAULT_CHUNK,
    private val governor: PkgPerformanceGovernor? = null,
) {
    init {
        require(chunkSize in PkgVerifier.MIN_CHUNK..PkgVerifier.MAX_CHUNK) { "Tamanho de bloco deve estar entre 1 e 8 MB" }
    }

    fun unpack(
        pkgFile: File,
        outDir: File,
        selectedPaths: Set<String>? = null,
        writeManifest: Boolean = true,
        listener: TaskProgressListener? = null,
        cancellation: CancellationToken = CancellationToken.NONE,
    ): UnpackResult = PkgArchive.open(pkgFile, engine).use {
        unpack(it, outDir, selectedPaths, writeManifest, listener, cancellation)
    }

    fun unpack(
        archive: PkgArchive,
        outDir: File,
        selectedPaths: Set<String>? = null,
        writeManifest: Boolean = true,
        listener: TaskProgressListener? = null,
        cancellation: CancellationToken = CancellationToken.NONE,
    ): UnpackResult {
        if (!outDir.exists() && !outDir.mkdirs()) throw IOException("Não foi possível criar a pasta de destino")
        if (!outDir.isDirectory) throw IOException("Destino não é uma pasta")
        val target = DirectoryExtractionTarget(outDir, isSharedStorage = PkgWorkloadStats.isSharedStoragePath(outDir))
        val res = unpackToTarget(archive, target, selectedPaths, writeManifest, listener, cancellation)
        val manifest = target.manifestFile
        return UnpackResult(
            outputDir = outDir,
            extractedFiles = target.createdFiles.filter { it != manifest }.distinct(),
            createdDirectories = target.createdDirectories.toList(),
            manifestFile = manifest,
            bytesWritten = res.bytesWritten,
            executionProfile = res.executionProfile,
        )
    }

    /** Extrai para qualquer [ExtractionTarget] (local ou volume SAF USB OTG). */
    fun unpackToTarget(
        archive: PkgArchive,
        target: ExtractionTarget,
        selectedPaths: Set<String>? = null,
        writeManifest: Boolean = true,
        listener: TaskProgressListener? = null,
        cancellation: CancellationToken = CancellationToken.NONE,
    ): TargetUnpackResult {
        val resolvedPairs = archive.items.map { item -> item to item.path }
        target.prepare(resolvedPairs.map { it.second to it.first.isDirectory }, writeManifest)

        val chosen = if (selectedPaths == null) {
            resolvedPairs
        } else {
            val selection = selectedPaths.map { normalizeSelection(it) }.toSet()
            resolvedPairs.filter { (item, path) ->
                item.rawName in selectedPaths || selection.any { s -> path == s || path.startsWith("$s/") }
            }
        }

        val startNanos = System.nanoTime()
        val stats = PkgWorkloadStats.fromArchiveItems(
            chosen.map { (item, _) -> item to DUMMY_FILE },
            archive.header.isRetail,
            isSharedStorage = target.isSharedStorage,
        )
        var currentProfile = governor?.plan(stats, engine)
            ?: PkgPerformanceGovernor.staticProfile(PkgOperationKind.UNPACK, chunkSize, engine).let {
                if (stats.isSharedStorage) it.copy(isSharedStorage = true, smallIoThreads = 1) else it
            }
        val currentSmallIoThreads = AtomicInteger(currentProfile.smallIoThreads)
        var activeEngine = engine.withThreads(currentProfile.cryptoThreads)
        var activeCipher = PkgDataCipher(archive.header, activeEngine)
        var bytesSinceAdapt = 0L

        val totalBytes = chosen.sumOf { (item, _) -> if (item.isDirectory) 0L else item.size }
        val extractedPaths = ArrayList<String>()
        val createdDirPaths = LinkedHashSet<String>()
        var written = 0L
        var manifestWritten = false
        try {
            val progress = ProgressThrottle(listener)
            var current: ExtractionFileHandle? = null
            var smallWriter: StageExecutor? = null
            var smallWriterThreads = 0

            fun trackEnsureDir(dirPath: String) {
                if (dirPath.isEmpty()) return
                if (createdDirPaths.add(dirPath)) {
                    target.ensureDirectory(dirPath)
                }
            }

            fun writeWholeOp(op: ExtractOp, view: ByteBuffer) {
                target.openFile(op.relativePath, op.item.size).use { handle ->
                    if (op.length > 0) {
                        view.limit(op.bufferOffset + op.length)
                        view.position(op.bufferOffset)
                        handle.writeFully(view)
                    }
                }
            }

            fun flushSmallOps(smallRun: MutableList<ExtractOp>, buffer: ByteBuffer) {
                val count = smallRun.size
                if (count == 0) return
                for (i in 0 until count) {
                    val op = smallRun[i]
                    trackEnsureDir(op.parentPath)
                    extractedPaths += op.relativePath
                }
                val ioThreads = currentSmallIoThreads.get()
                if (ioThreads <= 1 || count < currentProfile.parallelSmallIoMin) {
                    val view = buffer.duplicate()
                    for (i in 0 until count) {
                        cancellation.throwIfCancelled()
                        val op = smallRun[i]
                        writeWholeOp(op, view)
                        written += op.length
                    }
                } else {
                    if (smallWriter == null || smallWriterThreads != ioThreads) {
                        smallWriter?.close()
                        smallWriter = StageExecutor("unpack-write", ioThreads)
                        smallWriterThreads = ioThreads
                    }
                    val pool = smallWriter!!
                    val workers = minOf(ioThreads, count)
                    val futures = ArrayList<Future<Unit>>(workers)
                    for (w in 0 until workers) {
                        val from = w * count / workers
                        val to = (w + 1) * count / workers
                        if (from >= to) continue
                        val shared = buffer.duplicate()
                        futures += pool.submit {
                            for (i in from until to) {
                                cancellation.throwIfCancelled()
                                writeWholeOp(smallRun[i], shared)
                            }
                        }
                    }
                    var firstError: Throwable? = null
                    for (f in futures) {
                        try {
                            f.await()
                        } catch (t: Throwable) {
                            if (firstError == null) firstError = t
                        }
                    }
                    firstError?.let { throw it }
                    for (i in 0 until count) written += smallRun[i].length
                }
                smallRun.clear()
            }

            try {
                DirectBufferPipeline(currentProfile.chunkSize, currentProfile.bufferCount, cancellation = cancellation).run(
                    produce = { pipeline -> produceItems(pipeline, archive, chosen, cancellation) },
                    transform = { batch ->
                        if (governor != null) {
                            bytesSinceAdapt += batch.length
                            if (bytesSinceAdapt >= GOVERNOR_RECHECK_BYTES) {
                                bytesSinceAdapt = 0L
                                val adapted = governor.adaptForRuntime(currentProfile, engine)
                                if (adapted !== currentProfile) {
                                    currentProfile = adapted
                                    currentSmallIoThreads.set(adapted.smallIoThreads)
                                    activeEngine = engine.withThreads(adapted.cryptoThreads)
                                    activeCipher = PkgDataCipher(archive.header, activeEngine)
                                }
                            }
                        }
                        activeCipher.xorDirect(batch.rel, batch.view(), batch.length, batch.psp)
                    },
                    consume = { batch ->
                        cancellation.throwIfCancelled()
                        @Suppress("UNCHECKED_CAST")
                        val ops = batch.attachment as List<ExtractOp>
                        var last: ExtractOp? = null
                        val smallRun = ArrayList<ExtractOp>()
                        for (op in ops) {
                            last = op
                            if (!op.isDirectory && current == null &&
                                op.filePosition == 0L && op.length.toLong() == op.item.size
                            ) {
                                smallRun += op
                                continue
                            }
                            if (smallRun.isNotEmpty()) flushSmallOps(smallRun, batch.buffer)
                            if (op.isDirectory) {
                                trackEnsureDir(op.relativePath)
                                continue
                            }
                            if (op.filePosition == 0L) {
                                current?.close()
                                current = null
                                trackEnsureDir(op.parentPath)
                                extractedPaths += op.relativePath
                                current = target.openFile(op.relativePath, op.item.size)
                            }
                            val handle = checkNotNull(current) { "Arquivo de destino não aberto: ${op.item.path}" }
                            if (op.length > 0) {
                                val slice = batch.view()
                                slice.position(op.bufferOffset)
                                slice.limit(op.bufferOffset + op.length)
                                handle.writeFully(slice)
                                written += op.length
                            }
                            if (op.filePosition + op.length == op.item.size) {
                                handle.close()
                                current = null
                            }
                        }
                        if (smallRun.isNotEmpty()) flushSmallOps(smallRun, batch.buffer)
                        last?.let { op ->
                            progress.report(written) {
                                TaskProgress(TaskStage.UNPACKING, written, totalBytes, op.item.path, op.index, chosen.size)
                            }
                        }
                    },
                )
            } finally {
                smallWriter?.close()
                current?.close()
            }
            if (writeManifest) {
                cancellation.throwIfCancelled()
                target.writeManifest(buildManifest(archive).toJson())
                manifestWritten = true
            }
            governor?.recordObservation(currentProfile, written.coerceAtLeast(totalBytes), System.nanoTime() - startNanos)
            listener?.onProgress(TaskProgress(TaskStage.FINALIZING, written, totalBytes, "", chosen.size, chosen.size))
            return TargetUnpackResult(
                extractedPaths = extractedPaths.distinct(),
                createdDirectoryPaths = createdDirPaths.toList(),
                manifestWritten = manifestWritten,
                bytesWritten = written,
                executionProfile = currentProfile,
            )
        } catch (t: Throwable) {
            target.cleanupPartial()
            throw t
        }
    }

    /** Operação de extração na ordem dos itens: pasta, ou trecho de arquivo dentro do buffer. */
    private class ExtractOp(
        val item: PkgItem,
        val relativePath: String,
        val parentPath: String,
        val index: Int,
        val isDirectory: Boolean,
        val filePosition: Long = 0,
        val bufferOffset: Int = 0,
        val length: Int = 0,
    )

    /**
     * Etapa 1: lê os dados cifrados direto nos buffers. Itens consecutivos e contíguos no pacote
     * (com a mesma chave) compartilham o buffer — incluindo o padding de alinhamento entre eles —,
     * de modo que pastas com milhares de arquivos pequenos geram poucas leituras e uma única
     * descriptografia por buffer. Arquivos maiores que o buffer ocupam vários lotes.
     */
    private fun produceItems(
        pipeline: DirectBufferPipeline,
        archive: PkgArchive,
        chosen: List<Pair<PkgItem, String>>,
        cancellation: CancellationToken,
    ) {
        val dataStart = archive.header.dataOffset
        var batch: DirectBufferPipeline.Batch? = null
        var ops = ArrayList<ExtractOp>()

        fun flush() {
            val b = batch ?: return
            batch = null
            if (b.length == 0) {
                b.transform = false
            } else {
                b.buffer.clear()
                archive.readDirect(dataStart + b.rel, b.buffer, b.length)
                b.transform = true
            }
            b.attachment = ops
            pipeline.emit(b)
            ops = ArrayList()
        }

        fun ensureBatch(): DirectBufferPipeline.Batch = batch ?: pipeline.acquire().also {
            it.transform = true
            batch = it
        }

        for ((index, pair) in chosen.withIndex()) {
            val (item, relPath) = pair
            val parentPath = relPath.substringBeforeLast('/', "")
            cancellation.throwIfCancelled()
            if (item.isDirectory || item.size == 0L) {
                ensureBatch()
                ops += ExtractOp(item, relPath, parentPath, index, isDirectory = item.isDirectory)
                continue
            }
            val psp = item.entry.usesPspKey
            var position = 0L
            while (position < item.size) {
                val rel = item.entry.dataOffset + position
                var b = batch
                if (b != null && b.length > 0) {
                    val gap = rel - (b.rel + b.length)
                    if (b.psp != psp || gap < 0 || gap > MAX_COALESCE_GAP || b.length + gap >= b.buffer.capacity()) {
                        flush()
                        b = null
                    } else if (gap > 0) {
                        // A lacuna de alinhamento será lida junto em uma única syscall pread no flush().
                        b.length += gap.toInt()
                    }
                }
                if (b == null) b = ensureBatch()
                if (b.length == 0) {
                    b.rel = rel
                    b.psp = psp
                }
                val n = minOf((b.buffer.capacity() - b.length).toLong(), item.size - position).toInt()
                ops += ExtractOp(item, relPath, parentPath, index, isDirectory = false, filePosition = position, bufferOffset = b.length, length = n)
                b.length += n
                position += n
                if (b.length == b.buffer.capacity()) flush()
            }
        }
        flush()
    }

    private fun normalizeSelection(p: String): String =
        runCatching { PkgPaths.mapItemPath(p) }.getOrDefault(p.trim('/'))

    companion object {
        /** Maior intervalo (padding/lacuna) entre itens que ainda é lido junto no mesmo buffer. */
        private const val MAX_COALESCE_GAP = 4096L
        private const val GOVERNOR_RECHECK_BYTES = 32L * 1024 * 1024
        private val DUMMY_FILE = File("")

        fun filterPathsForPreset(items: List<PkgItem>, preset: UnpackPreset): Set<String>? {
            if (preset == UnpackPreset.ALL) return null
            val out = LinkedHashSet<String>()
            val rootInfoNames = setOf("PARAM.SFO", "ICON0.PNG", "ICON1.PAM", "PIC0.PNG", "PIC1.PNG", "PIC2.PNG", "SND0.AT3")
            for (item in items) {
                if (item.isDirectory) continue
                val p = item.path
                val upper = p.uppercase()
                val match = when (preset) {
                    UnpackPreset.ALL -> true
                    UnpackPreset.TROPHIES_ONLY ->
                        upper.startsWith("TROPDIR/") || upper.startsWith("USRDIR/TROPDIR/") || upper.endsWith(".TRP")
                    UnpackPreset.ROOT_INFO_MEDIA -> upper in rootInfoNames
                    UnpackPreset.C00_ONLY -> upper.startsWith("C00/")
                }
                if (match) out += p
            }
            return out
        }

        fun suggestFolderName(
            packageBaseName: String,
            inspection: PkgInspection,
            naming: UnpackFolderNaming,
        ): String {
            val candidate = when (naming) {
                UnpackFolderNaming.PACKAGE_NAME -> packageBaseName
                UnpackFolderNaming.INSTALL_DIRECTORY ->
                    inspection.installDirectory
                        ?: inspection.sfo?.titleId?.trim()?.takeIf { it.isNotEmpty() }
                        ?: packageBaseName
                UnpackFolderNaming.TITLE_ID ->
                    inspection.sfo?.titleId?.trim()?.takeIf { it.isNotEmpty() }
                        ?: dev.celldroid.core.project.ContentIdGenerator.extractTitleId(inspection.header.contentId)
                        ?: packageBaseName
                UnpackFolderNaming.CONTENT_ID -> inspection.header.contentId.trim().takeIf { it.isNotEmpty() } ?: packageBaseName
            }
            return candidate.replace('/', '_').replace('\\', '_').replace(':', '_').ifBlank { packageBaseName }
        }

        fun buildManifest(archive: PkgArchive): RepackManifest {
            val meta = { t: Int -> archive.metadataValue(t)?.intValue }
            return RepackManifest(
                contentId = archive.header.contentId,
                contentType = meta(PkgMetadataEntry.TYPE_CONTENT_TYPE) ?: 0x05,
                drmType = meta(PkgMetadataEntry.TYPE_DRM_TYPE) ?: 0x03,
                packageType = meta(PkgMetadataEntry.TYPE_PACKAGE_TYPE) ?: 0x0E,
                pkgType = archive.header.pkgType,
                isFinalized = archive.header.isRetail,
                isCustomPath = archive.items.any { it.isCustomPath },
                itemFlags = archive.items.associate { it.path to it.entry.flags },
            )
        }
    }
}

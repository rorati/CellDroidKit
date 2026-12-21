package dev.celldroid.kit.data

import android.net.Uri
import dev.celldroid.kit.storage.ChunkedOutputSinkOutputStream
import dev.celldroid.kit.storage.SafExtractionTarget
import dev.celldroid.kit.storage.SafFat32SplitOutputSink
import dev.celldroid.kit.storage.SafOutputSink
import dev.celldroid.kit.storage.SafSplitStyle
import dev.celldroid.kit.storage.resolveOrCreateSafSubdir
import dev.celldroid.kit.storage.SafDirectoryIndex
import dev.celldroid.kit.storage.writeSafTextFile
import dev.celldroid.core.catalog.CatalogPackageEntry
import dev.celldroid.core.catalog.CatalogTabTarget
import dev.celldroid.core.catalog.PkgCatalogExporter
import dev.celldroid.core.crypto.FileHashCalculator
import dev.celldroid.core.crypto.PkgCryptoConstants
import dev.celldroid.core.io.ChunkedOutputSink
import dev.celldroid.core.io.DirectoryExtractionTarget
import dev.celldroid.core.io.Fat32Splitter
import dev.celldroid.core.io.FileByteSource
import dev.celldroid.core.io.SingleFileOutputSink
import dev.celldroid.core.net.LanCatalogServer
import dev.celldroid.core.net.LanCatalogServerState
import dev.celldroid.core.net.LanServedPackage
import dev.celldroid.core.service.CancellationToken
import dev.celldroid.core.service.LibraryIsoMeta
import dev.celldroid.core.service.LibraryItemKind
import dev.celldroid.core.service.LibraryScanReport
import dev.celldroid.core.service.LibraryScanner
import dev.celldroid.core.service.PkgArchive
import dev.celldroid.core.service.PkgInspector
import dev.celldroid.core.service.PkgWorkloadStats
import dev.celldroid.core.sfo.SfoParser
import dev.celldroid.core.service.RenamePreviewItem
import dev.celldroid.core.service.ScannedLibraryItem
import dev.celldroid.core.service.TaskProgress
import dev.celldroid.core.service.TaskProgressListener
import dev.celldroid.core.service.TaskStage
import dev.celldroid.core.zip.ZipArchiveTools
import dev.celldroid.core.zip.ZipEntryInfo
import dev.celldroid.core.zip.ZipExtractResult
import dev.celldroid.core.zip.ZipInnerKind
import dev.celldroid.core.zip.ZipInspectionResult
import dev.celldroid.core.zip.ZipPackResult
import dev.celldroid.isokit.ISO_SECTOR_SIZE
import dev.celldroid.isokit.IsoInspector
import dev.celldroid.isokit.IsoSplitter
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.withContext
import java.io.File
import java.io.FileInputStream
import java.io.IOException
import java.io.InputStream
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import java.util.UUID

internal class LibraryAndDriveDelegate(
    private val runtime: WorkspaceRuntime,
) {
    private val _libraryScan = MutableStateFlow<LibraryScanReport?>(null)
    val libraryScan: StateFlow<LibraryScanReport?> = _libraryScan.asStateFlow()

    private val _zipInspection = MutableStateFlow<ZipInspectionResult?>(null)
    val zipInspection: StateFlow<ZipInspectionResult?> = _zipInspection.asStateFlow()

    private val lanCatalogServer = LanCatalogServer()
    val lanCatalogState: StateFlow<LanCatalogServerState> = lanCatalogServer.state

    private val safLibraryScanner = SafLibraryScanner(runtime)

    private fun inspectIsoMetaSafe(file: File): LibraryIsoMeta? = runCatching {
        val ins = IsoInspector(runtime.engine()).inspect(file)
        LibraryIsoMeta(
            title = ins.sfo?.title?.trim()?.takeIf { it.isNotEmpty() } ?: ins.volumeId.trim(),
            titleId = ins.sfo?.titleId?.trim()?.takeIf { it.isNotEmpty() } ?: ins.discId.trim(),
            appVersion = ins.sfo?.appVer?.trim().orEmpty(),
            isEncrypted = ins.isEncrypted,
            icon0Bytes = ins.icon0,
        )
    }.getOrNull()

    suspend fun scanLibraryFolder(dir: File): LibraryScanReport = withContext(runtime.ioDispatcher) {
        val snap = runtime.hardwareStateProvider.snapshot(runtime.engine())
        val constrained = !snap.is64BitProcess || snap.isLowRamDevice
        val workers = if (constrained) 2 else snap.topology.totalCores.coerceIn(1, 4)
        val thumbBudget = if (constrained) 4L * 1024 * 1024 else 16L * 1024 * 1024
        LibraryScanner(runtime.engine(), isoInspector = ::inspectIsoMetaSafe).scanDirectory(
            dir,
            maxDepth = 4,
            parallelism = workers,
            maxTotalThumbnailBytes = thumbBudget,
        ).also { _libraryScan.value = it }
    }

    suspend fun scanLibrarySafTree(treeUri: Uri): LibraryScanReport =
        safLibraryScanner.scanTree(treeUri).also { _libraryScan.value = it }

    suspend fun previewLibraryRenames(
        template: String = LibraryScanner.DEFAULT_RENAME_TEMPLATE,
    ): List<RenamePreviewItem> = withContext(runtime.ioDispatcher) {
        val report = _libraryScan.value ?: return@withContext emptyList()
        LibraryScanner.previewRenames(report.items, template)
    }

    suspend fun applyLibraryRenames(
        previews: List<RenamePreviewItem>,
    ): Pair<Int, LibraryScanReport?> {
        val count = withContext(runtime.ioDispatcher) {
            LibraryScanner.applyRenames(previews)
        }
        val rootPath = _libraryScan.value?.rootPath
        val updatedReport = if (rootPath != null) scanLibraryFolder(File(rootPath)) else _libraryScan.value
        return count to updatedReport
    }

    suspend fun exportLibraryInventory(
        report: LibraryScanReport,
        asJson: Boolean,
        localOutDir: File,
        safTreeUri: Uri?,
    ): String = withContext(runtime.ioDispatcher) {
        val fileName = if (asJson) "biblioteca_inventario.json" else "biblioteca_inventario.csv"
        val mime = if (asJson) "application/json" else "text/csv"
        val content = if (asJson) LibraryScanner.exportInventoryJson(report) else LibraryScanner.exportInventoryCsv(report)
        writeOutputText(localOutDir, safTreeUri, fileName, mime, content, runtime::requireContext)
    }

    suspend fun exportPkgManagerCatalog(
        items: List<ScannedLibraryItem>,
        tab: CatalogTabTarget,
        baseUrl: String,
        includeSha256: Boolean,
        exportCovers: Boolean,
        localOutDir: File,
        safTreeUri: Uri?,
    ): CatalogExportResult {
        val candidates = items.filter { it.kind == LibraryItemKind.PKG && it.partCount == 1 && !it.hasMissingParts }
        if (candidates.isEmpty()) {
            throw IOException("Nenhum pacote .pkg completo encontrado para gerar catálogo.")
        }
        val cleanBase = baseUrl.trim().trimEnd('/').ifEmpty { "http://127.0.0.1:8088" }
        val totalBytes = candidates.sumOf { it.sizeBytes }

        return runtime.runGovernedTask(
            title = "Exportar catálogo JSON",
            detail = "${candidates.size} pacote(s) · ${tab.jsonFileName}",
            stage = if (includeSha256) TaskStage.VERIFYING else TaskStage.PREPARING,
            totalBytes = totalBytes,
            outputPath = localOutDir.absolutePath,
            source = "PKG Studio",
        ) { listener, token ->
            var hashedBytes = 0L
            val entries = ArrayList<CatalogPackageEntry>(candidates.size)
            val coversToWrite = ArrayList<Pair<String, ByteArray>>()

            for ((idx, item) in candidates.withIndex()) {
                token.throwIfCancelled()
                val id = buildCatalogEntryId(idx, item)
                val sha256 = if (includeSha256) {
                    computeItemSha256(item, token) { delta ->
                        listener.onProgress(TaskProgress(TaskStage.VERIFYING, hashedBytes + delta, totalBytes, item.fileName, idx, candidates.size))
                    }.also { hashedBytes += item.sizeBytes }
                } else {
                    null
                }
                val iconBytes = item.icon0Bytes
                val hasCover = exportCovers && iconBytes != null && iconBytes.isNotEmpty()
                if (exportCovers && iconBytes != null && iconBytes.isNotEmpty()) {
                    coversToWrite += "$id.png" to iconBytes
                }
                entries += buildCatalogEntry(id, item, sha256, hasCover)
            }

            val catalogUrl = "$cleanBase/${tab.jsonFileName}"
            val catalogJson = PkgCatalogExporter.buildDataJson(entries, cleanBase)
            val sourcesJson = PkgCatalogExporter.buildSourcesJson(tab, catalogUrl)

            if (safTreeUri != null) {
                val ctx = runtime.requireContext()
                val rootDir = resolveOrCreateSafSubdir(ctx, safTreeUri, "")
                val catalogLabel = writeSafTextFile(ctx, rootDir, tab.jsonFileName, "application/json", catalogJson)
                val sourcesLabel = writeSafTextFile(ctx, rootDir, "pkg-manager-sources.json", "application/json", sourcesJson)
                if (coversToWrite.isNotEmpty()) {
                    val coversDir = resolveOrCreateSafSubdir(ctx, safTreeUri, "covers")
                    val index = SafDirectoryIndex(ctx)
                    for ((coverName, bytes) in coversToWrite) {
                        token.throwIfCancelled()
                        SafOutputSink(ctx, coversDir, coverName, "image/png", index).use { it.write(bytes) }
                    }
                }
                CatalogExportResult(catalogLabel, sourcesLabel, entries.size, coversToWrite.size)
            } else {
                if (!localOutDir.isDirectory && !localOutDir.mkdirs()) {
                    throw IOException("Não foi possível criar ${localOutDir.name}.")
                }
                val catFile = File(localOutDir, tab.jsonFileName)
                val srcFile = File(localOutDir, "pkg-manager-sources.json")
                catFile.writeText(catalogJson, Charsets.UTF_8)
                srcFile.writeText(sourcesJson, Charsets.UTF_8)
                if (coversToWrite.isNotEmpty()) {
                    val coversDir = File(localOutDir, "covers").apply { mkdirs() }
                    for ((coverName, bytes) in coversToWrite) {
                        token.throwIfCancelled()
                        File(coversDir, coverName).writeBytes(bytes)
                    }
                }
                CatalogExportResult(catFile.absolutePath, srcFile.absolutePath, entries.size, coversToWrite.size)
            }
        }
    }

    private fun readLanIcon(archive: PkgArchive, file: File, budget: Long): ByteArray? {
        val icon = archive.items.firstOrNull { !it.isDirectory && it.rawName.equals("ICON0.PNG", true) } ?: return null
        if (icon.size !in 1L..minOf(budget, PkgInspector.MAX_IMAGE)) return null
        val cache = runtime.appContext?.cacheDir?.let { dir ->
            val key = "${file.absolutePath}:${file.length()}:${file.lastModified()}"
            File(File(dir, "lan_icons"), "${UUID.nameUUIDFromBytes(key.toByteArray())}.png")
        }
        if (cache != null && cache.length() == icon.size) {
            runCatching { cache.readBytes() }.getOrNull()?.takeIf { it.size.toLong() == icon.size }?.let { return it }
        }
        val bytes = archive.readItemBytes(icon, PkgInspector.MAX_IMAGE)
        if (cache != null) runCatching {
            val dir = checkNotNull(cache.parentFile)
            dir.mkdirs()
            val tmp = File.createTempFile("img", ".tmp", dir)
            try {
                tmp.writeBytes(bytes)
                Files.move(tmp.toPath(), cache.toPath(), StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING)
            } finally {
                tmp.delete()
            }
        }
        return bytes
    }

    // O catálogo precisa dos metadados e do ícone, sem carregar outras imagens nem inspecionar ISOs e ZIPs.
    private fun lanCandidates(root: File): List<ScannedLibraryItem> {
        require(root.isDirectory) { "Pasta de origem inválida." }
        var budget = LibraryScanner.defaultMaxThumbnailBytes()
        val engine = runtime.engine()
        return root.walkTopDown().maxDepth(5)
            .onEnter { it == root || (!it.name.startsWith('.') && !Files.isSymbolicLink(it.toPath())) }
            .filter { !it.name.startsWith('.') && it.extension.equals("pkg", true) && it.isFile && !Files.isSymbolicLink(it.toPath()) }
            .map { file ->
                val size = file.length()
                val base = ScannedLibraryItem(
                    id = "pkg:${file.absolutePath}", kind = LibraryItemKind.PKG, fileName = file.name,
                    path = file.absolutePath, file = file, documentUriString = null,
                    title = file.nameWithoutExtension, titleId = "", contentId = "", appVersion = "",
                    categoryLabel = "PKG", sizeBytes = size, partCount = 1, partFiles = listOf(file),
                    isEncrypted = true, isFinalizedPkg = false, exceedsFat32Limit = size > PkgCryptoConstants.FAT32_SAFE_SPLIT_SIZE,
                    hasMissingParts = false,
                )
                runCatching {
                    PkgArchive.open(file, engine).use { archive ->
                        val sfo = archive.items.firstOrNull { !it.isDirectory && it.rawName.equals("PARAM.SFO", true) }?.let {
                            runCatching { SfoParser.parse(archive.readItemBytes(it, PkgInspector.MAX_SFO)) }.getOrNull()
                        }
                        val icon = runCatching { readLanIcon(archive, file, budget) }.getOrNull()
                        budget -= icon?.size?.toLong() ?: 0L
                        base.copy(
                            title = sfo?.title?.trim()?.ifBlank { base.title } ?: base.title,
                            titleId = sfo?.titleId?.trim().orEmpty(), contentId = archive.header.contentId.trim(),
                            appVersion = sfo?.appVer?.trim().orEmpty(), isFinalizedPkg = archive.header.isRetail,
                            icon0Bytes = icon,
                        )
                    }
                }.getOrDefault(base)
            }.sortedWith(compareBy<ScannedLibraryItem> { it.title.lowercase() }.thenBy { it.path.lowercase() })
            .toList()
    }

    suspend fun startLanCatalogServer(
        sourceDir: File,
        port: Int,
        tab: CatalogTabTarget,
        includeSha256: Boolean,
    ): LanCatalogServerState {
        val candidates = withContext(runtime.ioDispatcher) { lanCandidates(sourceDir) }
        if (candidates.isEmpty()) {
            throw IOException("Nenhum arquivo .pkg único encontrado em ${sourceDir.name}.")
        }
        val totalBytes = candidates.sumOf { it.sizeBytes }
        val engine = runtime.engine()
        val served = if (includeSha256) {
            runtime.runGovernedTask(
                title = "Indexar servidor LAN",
                detail = "${candidates.size} pacote(s)",
                stage = TaskStage.VERIFYING,
                totalBytes = totalBytes,
                source = "PKG Studio",
            ) { listener, token ->
                var acc = 0L
                candidates.mapIndexed { idx, item ->
                    token.throwIfCancelled()
                    val file = checkNotNull(item.file)
                    val sha = FileHashCalculator.computeSha256(file, engine, token) { p ->
                        listener.onProgress(TaskProgress(TaskStage.VERIFYING, acc + p.bytesProcessed, totalBytes, item.fileName, idx, candidates.size))
                    }
                    acc += item.sizeBytes
                    val id = buildCatalogEntryId(idx, item)
                    LanServedPackage(buildCatalogEntry(id, item, sha, item.icon0Bytes != null), file, item.icon0Bytes)
                }
            }
        } else {
            withContext(runtime.ioDispatcher) {
                candidates.mapIndexed { idx, item ->
                    val id = buildCatalogEntryId(idx, item)
                    LanServedPackage(buildCatalogEntry(id, item, null, item.icon0Bytes != null), checkNotNull(item.file), item.icon0Bytes)
                }
            }
        }
        val safePort = if (port == 0 || port in 1..65535) port else 8088
        return withContext(runtime.ioDispatcher) {
            val ip = detectLocalIpv4Address()
            lanCatalogServer.start(safePort, ip, tab, served, engine = engine)
        }
    }

    fun stopLanCatalogServer() {
        lanCatalogServer.stop()
    }

    suspend fun stopLanCatalogServerAsync() = withContext(runtime.ioDispatcher) {
        lanCatalogServer.stop()
    }

    suspend fun saveLanSourcesJson(localOutDir: File, safTreeUri: Uri?): String = withContext(runtime.ioDispatcher) {
        val state = lanCatalogState.value
        if (!state.isRunning || state.catalogUrl.isBlank()) {
            throw IOException("Inicie o servidor LAN primeiro para exportar pkg-manager-sources.json.")
        }
        val json = PkgCatalogExporter.buildSourcesJson(state.tab, state.catalogUrl)
        writeOutputText(localOutDir, safTreeUri, "pkg-manager-sources.json", "application/json", json, runtime::requireContext)
    }

    private fun zipStreamProvider(file: File?, uri: Uri?): () -> InputStream = {
        when {
            file != null -> FileInputStream(file)
            uri != null -> runtime.requireContext().contentResolver.openInputStream(uri)
                ?: throw IOException("Não foi possível abrir o arquivo ZIP.")
            else -> throw IOException("Selecione um arquivo .zip.")
        }
    }

    suspend fun inspectZip(
        file: File?,
        uri: Uri?,
        displayName: String,
    ): ZipInspectionResult = withContext(runtime.ioDispatcher) {
        val size = file?.length() ?: 0L
        ZipArchiveTools.inspect(zipStreamProvider(file, uri), displayName, size).also { _zipInspection.value = it }
    }

    suspend fun extractZip(
        file: File?,
        uri: Uri?,
        displayName: String,
        onlyPackagesAndIsos: Boolean,
        localOutDir: File?,
        safTreeUri: Uri?,
    ): ZipExtractResult = runtime.runGovernedTask(
        title = "Extrair arquivo ZIP",
        detail = displayName,
        stage = TaskStage.UNPACKING,
        outputPath = localOutDir?.absolutePath ?: displayName,
        source = "PKG Studio",
    ) { listener, token ->
        val folderName = displayName.substringBeforeLast('.').ifBlank { "zip_extraido" }
        val target = if (safTreeUri != null) {
            SafExtractionTarget(runtime.requireContext(), safTreeUri, folderName)
        } else {
            val outDir = requireNotNull(localOutDir) { "Informe a pasta de destino." }
            if (!outDir.isDirectory && !outDir.mkdirs()) throw IOException("Não foi possível criar ${outDir.name}.")
            DirectoryExtractionTarget(outDir, isSharedStorage = PkgWorkloadStats.isSharedStoragePath(outDir))
        }
        val predicate: ((ZipEntryInfo) -> Boolean)? = if (onlyPackagesAndIsos) {
            { info -> !info.isDirectory && (info.kind == ZipInnerKind.PKG || info.kind == ZipInnerKind.ISO) }
        } else {
            null
        }
        ZipArchiveTools.extract(
            streamProvider = zipStreamProvider(file, uri),
            target = target,
            predicate = predicate,
            flattenToRoot = onlyPackagesAndIsos,
            cancellation = token,
            listener = listener,
        )
    }

    suspend fun compressToZip(
        source: File,
        localOutFile: File?,
        safTreeUri: Uri?,
        outputName: String,
    ): ZipPackResult = runtime.runGovernedTask(
        title = "Compactar em ZIP",
        detail = source.name,
        stage = TaskStage.PACKING,
        outputPath = localOutFile?.absolutePath ?: outputName,
        source = "PKG Studio",
    ) { listener, token ->
        val cleanName = outputName.trim().ifEmpty { "${source.name}.zip" }.let {
            if (it.lowercase().endsWith(".zip")) it else "$it.zip"
        }
        val sink: ChunkedOutputSink = if (safTreeUri != null) {
            SafOutputSink(runtime.requireContext(), safTreeUri, cleanName, "application/zip")
        } else {
            val outFile = requireNotNull(localOutFile) { "Informe o arquivo ZIP de destino." }
            outFile.absoluteFile.parentFile?.mkdirs()
            SingleFileOutputSink(outFile)
        }
        try {
            val stream = ChunkedOutputSinkOutputStream(sink)
            val res = ZipArchiveTools.compress(source, stream, cancellation = token, listener = listener)
            sink.close()
            res
        } catch (t: Throwable) {
            sink.deleteAllOutputs()
            throw t
        }
    }

    suspend fun prepareFat32Drive(
        items: List<UsbPrepItem>,
        localTargetDir: File?,
        safTreeUri: Uri?,
        fat32LimitBytes: Long = PkgCryptoConstants.FAT32_SAFE_SPLIT_SIZE,
    ): UsbPrepResult {
        require(items.isNotEmpty()) { "Adicione ao menos um item para preparar o pendrive." }
        val totalBytes = withContext(runtime.ioDispatcher) {
            for (item in items) {
                if (!item.sourceFile.isFile) {
                    throw IOException("Arquivo não encontrado: ${item.sourceFile.name}")
                }
                val segments = item.subfolder.replace('\\', '/').split('/')
                if (segments.any { it == ".." } || '\u0000' in item.subfolder) {
                    throw IllegalArgumentException("Subpasta inválida: ${item.subfolder}")
                }
            }
            val sum = items.sumOf { it.sourceFile.length() }
            if (safTreeUri == null) {
                val target = requireNotNull(localTargetDir) { "Escolha uma pasta local ou USB / SAF de destino." }
                if (!target.isDirectory && !target.mkdirs()) {
                    throw IOException("Não foi possível criar ${target.name}.")
                }
                runtime.ensureFreeSpace(target, sum)
            }
            sum
        }

        val isoLimit = ((fat32LimitBytes / ISO_SECTOR_SIZE) * ISO_SECTOR_SIZE).coerceAtLeast(ISO_SECTOR_SIZE.toLong())
        return runtime.runGovernedTask(
            title = "Preparar pendrive FAT32",
            detail = "${items.size} arquivo(s)",
            stage = TaskStage.PACKING,
            totalBytes = totalBytes,
            outputPath = localTargetDir?.absolutePath ?: "USB / SAF",
            source = "PKG Studio",
        ) { listener, token ->
            val createdLocalFiles = ArrayList<File>()
            val createdSafSinks = ArrayList<ChunkedOutputSink>()
            val safIndex by lazy { SafDirectoryIndex(runtime.requireContext()) }
            val safFolders = mutableMapOf<String, androidx.documentfile.provider.DocumentFile>()
            var copied = 0
            var split = 0
            var totalWritten = 0L
            val outputLabels = ArrayList<String>()

            try {
                for ((idx, item) in items.withIndex()) {
                    token.throwIfCancelled()
                    val src = item.sourceFile
                    val fileLen = src.length()
                    val cleanSub = item.subfolder.replace('\\', '/').trim('/')
                    val shouldSplit = item.autoSplitFat32 && fileLen > fat32LimitBytes

                    val itemListener = TaskProgressListener { p ->
                        val activeStage = if (shouldSplit) TaskStage.SPLITTING else TaskStage.PACKING
                        listener.onProgress(
                            TaskProgress(
                                stage = activeStage,
                                bytesProcessed = totalWritten + p.bytesProcessed,
                                totalBytes = totalBytes,
                                currentItem = src.name,
                                itemsProcessed = idx,
                                totalItems = items.size,
                            ),
                        )
                    }

                    if (safTreeUri != null) {
                        val ctx = runtime.requireContext()
                        val targetDir = safFolders.getOrPut(cleanSub) {
                            resolveOrCreateSafSubdir(ctx, safTreeUri, cleanSub)
                        }
                        if (shouldSplit) {
                            val (style, partLimit) = when (item.kind) {
                                LibraryItemKind.ISO -> SafSplitStyle.ISO_DOT_INDEX to isoLimit
                                else -> SafSplitStyle.PKG_666XX to fat32LimitBytes
                            }
                            val sink = SafFat32SplitOutputSink(ctx, targetDir, src.name, partLimit, style, "application/octet-stream", safIndex)
                            createdSafSinks += sink
                            FileByteSource(src).use { byteSrc ->
                                if (item.kind == LibraryItemKind.ISO) {
                                    IsoSplitter.splitSource(byteSrc, src.name, sink, itemListener, token)
                                } else {
                                    Fat32Splitter.splitSource(byteSrc, src.name, sink, itemListener, token)
                                }
                            }
                            outputLabels += sink.writtenLabels
                            totalWritten += sink.bytesWritten
                            split++
                        } else {
                            val sink = SafOutputSink(ctx, targetDir, src.name, "application/octet-stream", safIndex)
                            createdSafSinks += sink
                            Fat32Splitter.copyToSink(src, sink, itemListener, token)
                            outputLabels += if (cleanSub.isEmpty()) src.name else "$cleanSub/${src.name}"
                            totalWritten += sink.bytesWritten
                            copied++
                        }
                    } else {
                        val rootDir = checkNotNull(localTargetDir)
                        val destDir = if (cleanSub.isEmpty()) rootDir else File(rootDir, cleanSub)
                        if (!destDir.isDirectory && !destDir.mkdirs()) {
                            throw IOException("Não foi possível criar a subpasta '$cleanSub'.")
                        }
                        if (shouldSplit) {
                            val base = File(destDir, src.name)
                            val parts = if (item.kind == LibraryItemKind.ISO) {
                                IsoSplitter.splitFile(src, base, isoLimit, itemListener, token)
                            } else {
                                Fat32Splitter.splitFile(src, base, fat32LimitBytes, itemListener, token)
                            }
                            createdLocalFiles += parts
                            outputLabels += parts.map { if (cleanSub.isEmpty()) it.name else "$cleanSub/${it.name}" }
                            totalWritten += fileLen
                            split++
                        } else {
                            val destFile = File(destDir, src.name)
                            val sink = SingleFileOutputSink(destFile)
                            createdLocalFiles += destFile
                            Fat32Splitter.copyToSink(src, sink, itemListener, token)
                            outputLabels += if (cleanSub.isEmpty()) destFile.name else "$cleanSub/${destFile.name}"
                            totalWritten += sink.bytesWritten
                            copied++
                        }
                    }
                }
                UsbPrepResult(
                    copiedCount = copied,
                    splitCount = split,
                    totalBytesWritten = totalWritten,
                    outputLabels = outputLabels,
                )
            } catch (t: Throwable) {
                createdLocalFiles.forEach { runCatching { it.delete() } }
                createdSafSinks.forEach { runCatching { it.deleteAllOutputs() } }
                throw t
            }
        }
    }

    private fun computeItemSha256(
        item: ScannedLibraryItem,
        cancellation: CancellationToken,
        onBytes: (Long) -> Unit,
    ): String {
        val local = item.file
        if (local != null && local.isFile) {
            return FileHashCalculator.computeSha256(local, runtime.engine(), cancellation) { p ->
                onBytes(p.bytesProcessed)
            }
        }
        val uriStr = item.documentUriString ?: throw IOException("Sem acesso de leitura para ${item.fileName}")
        return runtime.requireContext().contentResolver.openInputStream(Uri.parse(uriStr))?.use { input ->
            FileHashCalculator.computeSha256(input, runtime.engine(), cancellation, onBytes)
        } ?: throw IOException("Não foi possível ler ${item.fileName} para SHA-256.")
    }
}

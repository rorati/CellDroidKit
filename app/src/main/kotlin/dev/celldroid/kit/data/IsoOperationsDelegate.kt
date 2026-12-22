package dev.celldroid.kit.data

import dev.celldroid.core.crypto.UserKeyVault
import dev.celldroid.isokit.*
import dev.celldroid.kit.net.FtpTargetConfig
import dev.celldroid.kit.integration.WebmanBridgeContract
import dev.celldroid.kit.net.ConsoleFtpClient
import dev.celldroid.kit.net.FtpUploadItem
import dev.celldroid.core.service.CancellationToken
import android.net.Uri
import androidx.documentfile.provider.DocumentFile
import dev.celldroid.kit.storage.FileDescriptorByteSource
import dev.celldroid.kit.storage.SafExtractionTarget
import dev.celldroid.kit.storage.SafFat32SplitOutputSink
import dev.celldroid.kit.storage.SafOutputSink
import dev.celldroid.kit.storage.SafSourceOpener
import dev.celldroid.kit.storage.SafSplitStyle
import dev.celldroid.core.io.ChunkedOutputSink
import dev.celldroid.core.io.DirectoryExtractionTarget
import dev.celldroid.core.io.FileByteSource
import dev.celldroid.core.io.SeekableByteSource
import dev.celldroid.core.io.SingleFileOutputSink
import dev.celldroid.core.service.PkgWorkloadStats
import dev.celldroid.core.service.TaskProgress
import dev.celldroid.core.service.TaskProgressListener
import dev.celldroid.core.service.TaskStage
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.withContext
import java.io.File
import java.io.IOException

internal suspend fun <T> WorkspaceRuntime.runGovernedTask(
    title: String,
    detail: String,
    stage: TaskStage,
    totalBytes: Long = 0L,
    outputPath: String = "",
    source: String = "",
    requiresConsoleSession: Boolean,
    block: dev.celldroid.kit.service.PkgTaskBlock<T>,
): T = if (!requiresConsoleSession) {
    runGovernedTask(
        title = title,
        detail = detail,
        stage = stage,
        totalBytes = totalBytes,
        outputPath = outputPath,
        source = source,
        block = block,
    )
} else {
    taskCoordinator.run(
        title = title,
        detail = detail,
        stage = stage,
        totalBytes = totalBytes,
        outputPath = outputPath,
        source = source,
        requiresConsoleSession = true,
    ) { listener, token ->
        loadTelemetry()
        try {
            block(listener, token)
        } finally {
            withContext(NonCancellable) {
                if (performanceGovernor.telemetrySamples != telemetrySamples.value) {
                    try {
                        preferencesStore.saveTelemetryJson(performanceGovernor.exportTelemetryJson())
                    } catch (_: IOException) {
                    }
                }
            }
        }
    }
}

internal class IsoOperationsDelegate(
    private val runtime: WorkspaceRuntime,
    userKeyVault: UserKeyVault? = null,
) {
    private val patcher = IsoGamePatcherDelegate(runtime, userKeyVault)
    private val bridge = IsoToPkgBridgeDelegate(runtime, userKeyVault)
    val recentIsoPaths = runtime.preferencesStore.recentIsoPaths

    internal suspend fun <T> runIsoTask(
        title: String,
        detail: String,
        stage: TaskStage,
        totalBytes: Long = 0L,
        outputPath: String = "",
        requiresConsoleSession: Boolean = false,
        block: dev.celldroid.kit.service.PkgTaskBlock<T>,
    ): T = runtime.runGovernedTask(
        title = title,
        detail = detail,
        stage = stage,
        totalBytes = totalBytes,
        outputPath = outputPath,
        source = "ISO Tools",
        requiresConsoleSession = requiresConsoleSession,
        block = block,
    )

    private fun newSink(file: File) = DeferredOutputSink { SingleFileOutputSink(file, failIfExists = true) }

    private fun folderSize(folder: File) = java.nio.file.Files.walk(folder.toPath()).use { paths ->
        paths.filter { java.nio.file.Files.isRegularFile(it) }.mapToLong { java.nio.file.Files.size(it) }.sum()
    }

    private fun cueSize(cue: File) = BinCueConverter.parseCue(cue).files.sumOf { File(cue.parentFile, it.binFileName).length() }

    private fun imageSize(file: File) = if (IsoSplitFiles.isPartName(file.name))
        IsoSplitFiles.discoverParts(file).sumOf { it.length() } else file.length()

    private suspend fun <T> operation(
        title: String,
        source: File,
        output: File? = null,
        size: () -> Long = { imageSize(source) },
        block: (TaskProgressListener, CancellationToken) -> T,
    ) = runIsoTask(title, source.name, TaskStage.PREPARING, outputPath = output?.absolutePath.orEmpty()) { listener, token ->
        token.throwIfCancelled()
        if (output != null) {
            val location = if (output.isDirectory) output else requireNotNull(output.absoluteFile.parentFile)
            runtime.ensureFreeSpace(location, size() + PACK_OVERHEAD_BYTES)
        }
        block(listener, token)
    }

    private fun copyNew(source: File, dest: File, token: CancellationToken): File {
        val sink = newSink(dest)
        try {
            source.inputStream().use { input ->
                val buffer = ByteArray(65536)
                while (true) {
                    token.throwIfCancelled()
                    val count = input.read(buffer)
                    if (count < 0) break
                    sink.write(buffer, 0, count)
                }
                require(sink.bytesWritten > 0)
            }
            sink.close()
            return dest
        } catch (failure: Throwable) {
            sink.deleteAllOutputs()
            throw failure
        }
    }

    private val _isoInspection = MutableStateFlow<RealIsoInspectionState?>(null)
    val isoInspection: StateFlow<RealIsoInspectionState?> = _isoInspection.asStateFlow()

    fun clearIsoInspection() {
        _isoInspection.value = null
    }

    fun isoKit(): IsoKit = IsoKit(
        config = IsoKitConfig(
            engine = runtime.engine(),
            governor = runtime.configuredGovernor(),
            cryptoThreads = runtime.threads,
        ),
        ioDispatcher = runtime.ioDispatcher,
    )

    private fun resolveExternalKey16(keyInput: String?, keyFile: File?, keyUri: Uri?): ByteArray? {
        val hex = keyInput?.trim()?.takeIf { it.isNotEmpty() }
        if (hex != null) return IsoKeyParser.parseHex(hex)
        if (keyFile != null) return IsoKeyParser.parseKeyFile(keyFile)
        if (keyUri != null) {
            val raw = SafSourceOpener.readBytesLimited(runtime.requireContext(), keyUri, 4096)
            return IsoKeyParser.parseKeyBytes(raw)
        }
        return null
    }

    private fun openIsoSource(isoFile: File?, isoUri: Uri?, isoTreeUri: Uri?): SeekableByteSource = when {
        isoFile != null -> IsoSplitFiles.openAuto(isoFile)
        isoUri != null -> SafSourceOpener.openSingleOrSplitSource(runtime.requireContext(), isoUri, isoTreeUri).first
        else -> throw IOException("Selecione uma imagem ISO.")
    }

    fun publishIsoInspection(state: RealIsoInspectionState?) { _isoInspection.value = state }

    suspend fun inspectIso(
        file: File,
        keyInput: String? = null,
        keyFile: File? = null,
        keyUri: Uri? = null,
        publish: Boolean = true,
    ): RealIsoInspectionState = withContext(runtime.ioDispatcher) {
        val key16 = resolveExternalKey16(keyInput, keyFile, keyUri)
        val inspection = isoKit().inspect(file, key16)
        if (file.isFile) runtime.preferencesStore.addRecentIsoPath(file.absolutePath)
        RealIsoInspectionState(
            inspection = inspection,
            sourceName = file.name,
            sourcePath = file.absolutePath,
        ).also { if (publish) publishIsoInspection(it) }
    }

    suspend fun inspectIsoUri(
        uri: Uri,
        displayName: String,
        treeUri: Uri? = null,
        keyInput: String? = null,
        keyFile: File? = null,
        keyUri: Uri? = null,
        publish: Boolean = true,
    ): RealIsoInspectionState = withContext(runtime.ioDispatcher) {
        val ctx = runtime.requireContext()
        val key16 = resolveExternalKey16(keyInput, keyFile, keyUri)
        val (source, partCount) = SafSourceOpener.openSingleOrSplitSource(ctx, uri, treeUri, displayName)
        source.use { s ->
            val inspection = isoKit().inspect(s, key16, partCount = partCount)
            val owningTree = SafSourceOpener.sourceTreeUri(ctx, uri)
            if (ctx.contentResolver.persistedUriPermissions.any { it.isReadPermission && (it.uri == uri || it.uri == owningTree) }) {
                runtime.preferencesStore.addRecentIsoPath(uri.toString())
            }
            RealIsoInspectionState(
                inspection = inspection,
                sourceName = displayName,
                sourcePath = uri.toString(),
                sourceUri = uri,
                treeUri = treeUri,
            ).also { if (publish) publishIsoInspection(it) }
        }
    }

    suspend fun buildIsoFromFolder(
        sourceDir: File,
        localOutputFile: File?,
        safTreeUri: Uri?,
        safFileName: String?,
        splitFat32: Boolean,
        maxPartBytes: Long = FAT32_ISO_SPLIT_SIZE,
    ): IsoBuildResult = buildIsoFromFolder(
        sourceDir, localOutputFile, safTreeUri, safFileName, IsoBuildOptions(), splitFat32, maxPartBytes = maxPartBytes,
    )

    suspend fun buildIsoFromFolder(
        sourceDir: File,
        localOutputFile: File?,
        safTreeUri: Uri?,
        safFileName: String?,
        options: IsoBuildOptions,
        splitFat32: Boolean = false,
        sanitizeForWebman: Boolean = false,
        allowExtendedAscii: Boolean = false,
        maxPartBytes: Long = FAT32_ISO_SPLIT_SIZE,
    ): IsoBuildResult = runIsoTask(
        title = "Criar imagem ISO",
        detail = sourceDir.name,
        stage = TaskStage.PACKING,
        outputPath = safFileName ?: localOutputFile?.absolutePath ?: "",
    ) { listener, token ->
        fun clean(name: String) = if (sanitizeForWebman) sanitizeWebmanName(name, allowExtendedAscii) else name
        val onProg: (IsoKitProgress) -> Unit = { p ->
            listener.onProgress(TaskProgress(p.stage, p.bytesProcessed, p.totalBytes, p.currentItem, p.itemsProcessed, p.totalItems))
        }
        if (safTreeUri != null) {
            val ctx = runtime.requireContext()
            val outName = clean(safFileName?.takeIf { it.isNotBlank() } ?: "${sourceDir.name}.iso")
            val sink = DeferredOutputSink {
                if (splitFat32) SafFat32SplitOutputSink(ctx, safTreeUri, outName, maxPartBytes, SafSplitStyle.ISO_DOT_INDEX)
                else SafOutputSink(ctx, safTreeUri, outName)
            }
            IsoBuilder.buildToSink(
                sourceDir,
                sink,
                listener = TaskProgressListener { p ->
                    onProg(IsoKitProgress(p.stage, p.bytesProcessed, p.totalBytes, p.currentItem, p.itemsProcessed, p.totalItems))
                },
                cancellation = token,
                options = options,
            )
        } else {
            val chosen = requireNotNull(localOutputFile) { "Informe o arquivo ISO de saída." }
            val outFile = File(chosen.parentFile, clean(chosen.name))
            val validation = IsoFolderValidator.validate(sourceDir)
            runtime.ensureFreeSpace(
                outFile.absoluteFile.parentFile ?: outFile.absoluteFile,
                validation.totalDataBytes + PACK_OVERHEAD_BYTES,
            )
            IsoBuilder.buildFromFolder(
                sourceDir = sourceDir,
                outputFile = outFile,
                splitFat32 = splitFat32,
                maxPartBytes = maxPartBytes,
                listener = listener,
                cancellation = token,
                options = options,
            )
        }
    }

    suspend fun extractIso(
        isoFile: File?,
        isoUri: Uri?,
        isoTreeUri: Uri?,
        localOutputDir: File?,
        safTreeUri: Uri?,
        safFolderName: String?,
        keyInput: String? = null,
        keyFile: File? = null,
        keyUri: Uri? = null,
        selectedPaths: Set<String>? = null,
        options: IsoExtractOptions = IsoExtractOptions(),
    ): IsoExtractResult {
        val detail = isoFile?.name ?: safFolderName ?: "imagem.iso"
        return runIsoTask(
            title = "Extrair imagem ISO",
            detail = detail,
            stage = TaskStage.UNPACKING,
            outputPath = safFolderName ?: localOutputDir?.absolutePath ?: "",
        ) { listener, token ->
            val key16 = resolveExternalKey16(keyInput, keyFile, keyUri)
            openIsoSource(isoFile, isoUri, isoTreeUri).use { s ->
                val extractor = IsoExtractor(runtime.engine(), cryptoThreads = runtime.threads)
                val target = if (safTreeUri != null) {
                    SafExtractionTarget(runtime.requireContext(), safTreeUri, safFolderName ?: "iso_extraida")
                } else {
                    val outDir = requireNotNull(localOutputDir) { "Informe a pasta de destino." }
                    runtime.ensureFreeSpace(outDir, IsoInspector(runtime.engine()).inspect(s, key16).contentBytes)
                    if (!outDir.exists() && !outDir.mkdirs()) throw IOException("Não foi possível criar ${outDir.name}")
                    DirectoryExtractionTarget(outDir, isSharedStorage = PkgWorkloadStats.isSharedStoragePath(outDir))
                }
                extractor.extractToTarget(
                    source = s,
                    target = target,
                    key16 = key16,
                    selectedPaths = selectedPaths,
                    listener = listener,
                    cancellation = token,
                    options = options,
                )
            }
        }
    }

    suspend fun splitIso(
        isoFile: File?,
        isoUri: Uri?,
        sourceName: String,
        localOutputBase: File?,
        safTreeUri: Uri?,
        maxPartBytes: Long = FAT32_ISO_SPLIT_SIZE,
    ): List<String> = runIsoTask(
        title = "Dividir ISO para FAT32",
        detail = sourceName,
        stage = TaskStage.SPLITTING,
        outputPath = localOutputBase?.absolutePath ?: sourceName,
    ) { listener, token ->
        val source = when {
            isoFile != null -> FileByteSource(isoFile)
            isoUri != null -> FileDescriptorByteSource.openFromUri(runtime.requireContext().contentResolver, isoUri)
            else -> throw IOException("Selecione uma imagem ISO.")
        }
        source.use { s ->
            val sink: ChunkedOutputSink = if (safTreeUri != null) {
                SafFat32SplitOutputSink(runtime.requireContext(), safTreeUri, sourceName, maxPartBytes, SafSplitStyle.ISO_DOT_INDEX)
            } else {
                val outBase = requireNotNull(localOutputBase) { "Informe o caminho base de saída." }
                runtime.ensureFreeSpace(outBase.absoluteFile.parentFile ?: outBase.absoluteFile, s.size)
                isoKit().newSplitSink(outBase, maxPartBytes)
            }
            IsoSplitter.splitSource(s, sourceName, sink, listener, token)
            sink.writtenLabels
        }
    }

    suspend fun joinIsoParts(
        firstPartFile: File?,
        safPartTreeUri: Uri?,
        firstPartName: String?,
        localDestFile: File?,
        safOutTreeUri: Uri?,
        safOutName: String?,
    ): String {
        return runIsoTask(
            title = "Juntar partes ISO FAT32",
            detail = firstPartName ?: firstPartFile?.name.orEmpty(),
            stage = TaskStage.JOINING,
            outputPath = safOutName ?: localDestFile?.absolutePath ?: "",
        ) { listener, token ->
            val outName = safOutName?.takeIf { it.isNotBlank() } ?: "imagem_unida.iso"
            val partsList = if (safPartTreeUri != null && firstPartName != null) {
                val ctx = runtime.requireContext()
                val tree = DocumentFile.fromTreeUri(ctx, safPartTreeUri) ?: throw IOException("Pasta SAF inválida.")
                val docs = SafSourceOpener.collectSequentialParts(tree, firstPartName, SafSplitStyle.ISO_DOT_INDEX)
                if (docs.isEmpty()) throw IOException("Nenhuma parte .iso.0 encontrada para '$firstPartName'.")
                require(safPartTreeUri != safOutTreeUri || docs.none { it.name.equals(outName, true) }) {
                    "Escolha um destino diferente das partes de origem."
                }
                openAllSourcesSafely(docs) {
                    token.throwIfCancelled()
                    (it.name ?: "parte") to FileDescriptorByteSource.openFromUri(ctx.contentResolver, it.uri)
                }
            } else {
                val first = requireNotNull(firstPartFile) { "Informe a primeira parte .iso.0." }
                val files = IsoSplitFiles.discoverParts(first)
                if (files.isEmpty()) throw IOException("Nenhuma parte .iso.0 encontrada para ${first.name}.")
                require(safOutTreeUri != null || files.none { it.canonicalFile == localDestFile?.canonicalFile }) {
                    "Escolha um destino diferente das partes de origem."
                }
                openAllSourcesSafely(files) {
                    token.throwIfCancelled()
                    it.name to FileByteSource(it)
                }
            }
            try {
                val total = partsList.sumOf { it.second.size }
                val sink = DeferredOutputSink {
                    if (safOutTreeUri != null) {
                        SafOutputSink(runtime.requireContext(), safOutTreeUri, outName)
                    } else {
                        val dest = requireNotNull(localDestFile) { "Informe o arquivo de destino." }
                        runtime.ensureFreeSpace(dest.absoluteFile.parentFile ?: dest.absoluteFile, total)
                        SingleFileOutputSink(dest, failIfExists = true)
                    }
                }
                IsoSplitter.joinSources(partsList, sink, listener, token)
                sink.outputDescription
            } finally {
                partsList.forEach { runCatching { it.second.close() } }
            }
        }
    }

    suspend fun patchIsoMinVersion(
        isoFile: File?,
        isoUri: Uri?,
        isoTreeUri: Uri?,
        targetVersion: String,
        localCopyOut: File?,
        safOutTreeUri: Uri?,
        safOutName: String?,
    ): IsoPatchResult = runIsoTask(
        title = "Ajustar versão mínima da ISO",
        detail = "${isoFile?.name ?: safOutName ?: "ISO"} → $targetVersion",
        stage = TaskStage.PACKING,
        outputPath = safOutName ?: localCopyOut?.absolutePath ?: isoFile?.absolutePath ?: "",
    ) { listener, token ->
        when {
            safOutTreeUri != null -> {
                val ctx = runtime.requireContext()
                val outName = safOutName?.takeIf { it.isNotBlank() } ?: "${isoFile?.nameWithoutExtension ?: "imagem"}_$targetVersion.iso"
                openIsoSource(isoFile, isoUri, isoTreeUri).use { s ->
                    IsoSfoPatcher.patchToSink(s, DeferredOutputSink { SafOutputSink(ctx, safOutTreeUri, outName) }, targetVersion, listener, token)
                }
            }
            localCopyOut != null -> {
                require(localCopyOut.canonicalFile != isoFile?.canonicalFile) { "Escolha um destino diferente da origem." }
                openIsoSource(isoFile, isoUri, isoTreeUri).use { s ->
                    runtime.ensureFreeSpace(localCopyOut.absoluteFile.parentFile ?: localCopyOut.absoluteFile, s.size)
                    IsoSfoPatcher.patchToSink(s, DeferredOutputSink { SingleFileOutputSink(localCopyOut, failIfExists = true) }, targetVersion, listener, token)
                }
            }
            else -> {
                val localFile = requireNotNull(isoFile) { "Patch direto requer arquivo local ou destino de saída." }
                IsoSfoPatcher.patchInPlace(localFile, targetVersion, listener)
            }
        }
    }

    suspend fun transformIsoEncryption(
        isoFile: File?,
        isoUri: Uri?,
        isoTreeUri: Uri?,
        localOutFile: File?,
        safOutTreeUri: Uri?,
        safOutName: String?,
        splitFat32: Boolean,
        keyInput: String?,
        keyFile: File?,
        keyUri: Uri?,
        encrypt: Boolean,
        maxPartBytes: Long = FAT32_ISO_SPLIT_SIZE,
    ): IsoCryptoResult {
        return runIsoTask(
            title = if (encrypt) "Criptografar imagem ISO" else "Descriptografar imagem ISO",
            detail = isoFile?.name ?: safOutName ?: "imagem.iso",
            stage = if (encrypt) TaskStage.SIGNING else TaskStage.UNPACKING,
            outputPath = safOutName ?: localOutFile?.absolutePath ?: "",
        ) { listener, token ->
            val key16 = resolveExternalKey16(keyInput, keyFile, keyUri)
                ?: throw IllegalArgumentException("Forneça uma chave externa AES-128 (32 hex) ou arquivo .dkey.")
            require(safOutTreeUri != null || localOutFile == null || localOutFile.canonicalFile != isoFile?.canonicalFile) {
                "Escolha um destino diferente da origem."
            }
            openIsoSource(isoFile, isoUri, isoTreeUri).use { s ->
                val sink = DeferredOutputSink {
                    if (safOutTreeUri != null) {
                        val outName = safOutName?.takeIf { it.isNotBlank() } ?: "saida.iso"
                        if (splitFat32) {
                            SafFat32SplitOutputSink(runtime.requireContext(), safOutTreeUri, outName, maxPartBytes, SafSplitStyle.ISO_DOT_INDEX)
                        } else {
                            SafOutputSink(runtime.requireContext(), safOutTreeUri, outName)
                        }
                    } else {
                        val outFile = requireNotNull(localOutFile) { "Informe o arquivo ISO de destino." }
                        runtime.ensureFreeSpace(outFile.absoluteFile.parentFile ?: outFile.absoluteFile, s.size)
                        if (splitFat32) {
                            isoKit().newSplitSink(outFile, maxPartBytes)
                        } else {
                            SingleFileOutputSink(outFile, failIfExists = true)
                        }
                    }
                }
                IsoDiscCryptor(runtime.engine(), cryptoThreads = runtime.threads).transform(
                    source = s,
                    outputSink = sink,
                    key16 = key16,
                    encrypt = encrypt,
                    listener = listener,
                    cancellation = token,
                )
            }
        }
    }

    suspend fun parseIrd(irdFile: File) =
        isoKit().parseIrd(irdFile)

    suspend fun verifyIsoWithIrd(file: File, irdFile: File, key16: ByteArray? = null) =
        operation("IRD", file) { listener, token ->
            IrdVerifier(runtime.engine()).verify(file, irdFile, key16, listener, token)
        }

    suspend fun generateMinimalSfb(titleId: String, hybridFlag: String = "g") =
        isoKit().generateMinimalSfb(titleId, hybridFlag)

    suspend fun generateLicDat(titleId: String) =
        isoKit().generateLicDat(titleId)

    fun sanitizeWebmanName(name: String, allowExtendedAscii: Boolean = false) =
        dev.celldroid.isokit.sanitizeWebmanName(name, allowExtendedAscii)

    suspend fun hashIso(uri: Uri, displayName: String, treeUri: Uri? = null) =
        runIsoTask("Hash ISO", displayName, TaskStage.PREPARING) { listener, token ->
            SafSourceOpener.openSingleOrSplitSource(runtime.requireContext(), uri, treeUri, displayName).first.use {
                IsoHashEngine.hash(it, displayName, listener, token)
            }
        }

    suspend fun patchIsoSfoDocument(uri: Uri, newSfoBytes: ByteArray, safOutTreeUri: Uri, safOutName: String, treeUri: Uri? = null) =
        runIsoTask("PARAM.SFO", safOutName, TaskStage.PACKING, outputPath = safOutName) { listener, token ->
            openIsoSource(null, uri, treeUri).use { source ->
                val sink = DeferredOutputSink { SafOutputSink(runtime.requireContext(), safOutTreeUri, safOutName) }
                IsoSfoDocumentResult.Copy(IsoSfoPatcher.patchSfoDocumentToSink(source, sink, newSfoBytes, listener, token))
            }
        }

    suspend fun removeRecentIsoPath(path: String) =
        runtime.preferencesStore.removeRecentIsoPath(path)

    suspend fun clearRecentIsoPaths() =
        runtime.preferencesStore.clearRecentIsoPaths()

    suspend fun patchIsoStreaming(file: File, outputFile: File, replacements: Map<String, IsoTreeInput>, removals: Set<String>, key16: ByteArray? = null) =
        operation("ISO · Patch", file, outputFile) { listener, token ->
            IsoSplitFiles.openAuto(file).use { input ->
                IsoStreamingPatcher.patchIso(input, newSink(outputFile), replacements, removals, key16, listener, token)
            }
        }

    suspend fun shrinkIsoRemoveUpdate(file: File, outputFile: File, key16: ByteArray? = null) =
        operation("ISO · UPDATE", file, outputFile) { listener, token ->
            IsoSplitFiles.openAuto(file).use { input ->
                IsoStreamingPatcher.removeUpdateDir(input, newSink(outputFile), key16, listener, token)
            }
        }

    suspend fun detectHeaderKind(file: File) =
        withContext(runtime.ioDispatcher) {
            IsoSplitFiles.openAuto(file).use { input ->
                ThreeK3yWatermarkTools.detectHeaderKind(input)
            }
        }

    suspend fun stripThreeK3yHeader(file: File, outputFile: File) =
        operation("ISO · 3k3y", file, outputFile) { listener, token ->
            IsoSplitFiles.openAuto(file).use { input ->
                ThreeK3yWatermarkTools.stripThreeK3yHeader(input, newSink(outputFile), listener, token)
            }
        }

    suspend fun generateIrdFromIso(file: File, outputFile: File, gameName: String? = null, data1: ByteArray = ByteArray(16), data2: ByteArray = ByteArray(16), pic: ByteArray = ByteArray(0x73)) =
        operation("IRD", file, outputFile, { 0L }) { listener, token ->
            IsoSplitFiles.openAuto(file).use { input ->
                IrdGenerator.generate(input, outputFile, gameName, data1, data2, pic, listener, token)
            }
        }

    suspend fun rebuildIsoWithIrd(sourceDir: File, ird: IrdDescriptor, outputFile: File, headerMode: IrdHeaderMode = IrdHeaderMode.PLAIN) =
        operation("IRD → ISO", sourceDir, outputFile, { folderSize(sourceDir) }) { listener, token ->
            IrdRebuilder.rebuild(sourceDir, ird, newSink(outputFile), headerMode, listener, token)
        }

    suspend fun inspectPsarc(psarcFile: File) =
        withContext(runtime.ioDispatcher) { PsarcArchiveTools.inspect(psarcFile) }

    suspend fun extractPsarc(psarcFile: File, outDir: File, selectedPaths: Set<String>? = null, writeManifestFile: File? = null) =
        operation("PSARC", psarcFile, outDir, { PsarcArchiveTools.inspect(psarcFile).totalUncompressedBytes }) { listener, token ->
            PsarcArchiveTools.extract(psarcFile, outDir, selectedPaths, writeManifestFile, listener, token)
        }

    suspend fun packPsarc(sourceDir: File, outputFile: File, compression: PsarcCompression = PsarcCompression.ZLIB, blockSize: Int = PsarcArchiveTools.DEFAULT_BLOCK_SIZE, flags: Int = PsarcArchiveTools.FLAG_RELATIVE, manifestFile: File? = null) =
        operation("PSARC", sourceDir, outputFile, { folderSize(sourceDir) }) { listener, token ->
            PsarcArchiveTools.pack(sourceDir, outputFile, compression, blockSize, flags, manifestFile, listener, token)
        }

    suspend fun inspectMself(mselfFile: File) =
        withContext(runtime.ioDispatcher) { MselfContainerTools.inspect(mselfFile) }

    suspend fun extractMself(mselfFile: File, outDir: File, selectedPaths: Set<String>? = null, writeManifestFile: File? = null) =
        operation("MSELF", mselfFile, outDir, { mselfFile.length() }) { listener, token ->
            MselfContainerTools.extract(mselfFile, outDir, selectedPaths, writeManifestFile, listener, token)
        }

    suspend fun packMself(sourceDir: File, outputFile: File, formatVersion: Int = MselfContainerTools.DEFAULT_FORMAT_VERSION, alignment: Int = MselfContainerTools.DEFAULT_ALIGNMENT, manifestFile: File? = null) =
        operation("MSELF", sourceDir, outputFile, { folderSize(sourceDir) }) { listener, token ->
            MselfContainerTools.pack(sourceDir, outputFile, formatVersion, alignment, manifestFile, listener, token)
        }

    suspend fun inspectCueOrBin(file: File) =
        operation("CUE / BIN", file) { listener, token ->
            ClassicDiscInspector.inspectCueOrBin(file, listener, token)
        }

    suspend fun inspectCon2Iso(file: File, isoFile: File? = file) =
        withContext(runtime.ioDispatcher) {
            IsoSplitFiles.openAuto(file).use { input ->
                ClassicDiscInspector.inspectCon2Iso(input, isoFile)
            }
        }

    suspend fun inspectPortableImage(file: File) =
        withContext(runtime.ioDispatcher) {
            IsoSplitFiles.openAuto(file).use { input ->
                ClassicDiscInspector.inspectPortableImage(input)
            }
        }

    suspend fun inspectSbi(sbiFile: File) =
        withContext(runtime.ioDispatcher) { ClassicDiscInspector.inspectSbi(sbiFile) }

    suspend fun mergeMultiTrackBinCue(cueFile: File, outputBinFile: File, outputCueFile: File) =
        operation("BIN / CUE", cueFile, outputBinFile, { cueSize(cueFile) }) { listener, token ->
            MultiTrackBinCueMerger.merge(cueFile, outputBinFile, outputCueFile, listener, token)
        }

    suspend fun compressToCso(file: File, outputFile: File, compressionLevel: Int = 6) =
        operation("ISO → CSO", file, outputFile) { listener, token ->
            IsoSplitFiles.openAuto(file).use { input ->
                PspCsoConverter.compressToCso(input, newSink(outputFile), compressionLevel, listener, token)
            }
        }

    suspend fun decompressCso(file: File, outputFile: File) =
        operation("CSO → ISO", file, outputFile, { FileByteSource(file).use { CsoSeekableSource(it).size } }) { listener, token ->
            IsoSplitFiles.openAuto(file).use { input ->
                PspCsoConverter.decompressToIso(input, newSink(outputFile), listener, token)
            }
        }

    suspend fun inspectChd(chdFile: File) =
        withContext(runtime.ioDispatcher) { ChdCodecTools.inspect(chdFile) }

    suspend fun decompressChd(chdFile: File, outputImageFile: File, outputCueFile: File? = null) =
        operation("CHD → ISO / BIN", chdFile, outputImageFile, { ChdCodecTools.inspect(chdFile).logicalBytes }) { listener, token ->
            ChdCodecTools.decompressToIsoOrBinCue(chdFile, outputImageFile, outputCueFile, listener, token)
        }

    suspend fun compressToChd(inputFile: File, outputChdFile: File, cueFile: File? = null, hunkBytes: Int? = null) =
        operation("ISO / BIN → CHD", inputFile, outputChdFile, { inputFile.length() }) { listener, token ->
            ChdCodecTools.compressFromIsoOrBinCue(inputFile, outputChdFile, cueFile, hunkBytes, listener, token)
        }

    suspend fun decodeEcm(ecmFile: File, outputBinFile: File) =
        operation("ECM → BIN", ecmFile, outputBinFile, { ecmFile.length() }) { listener, token ->
            EcmDecoder.decode(ecmFile, outputBinFile, listener, token)
        }

    suspend fun convertCloneCd(ccdFile: File, outputBinFile: File, outputCueFile: File) =
        operation("CCD", ccdFile, outputBinFile, { ccdFile.length() }) { listener, token ->
            CloneCdConverter.convertToBinCue(ccdFile, outputBinFile, outputCueFile, listener, token)
        }

    suspend fun convertCloneCd(ccdFile: File, outputIsoFile: File) =
        operation("CCD", ccdFile, outputIsoFile, { ccdFile.length() }) { listener, token ->
            CloneCdConverter.convertToIso(ccdFile, outputIsoFile, listener, token)
        }

    suspend fun convertMdfMds(mdsFile: File, outputImageFile: File, outputCueFile: File? = null) =
        operation("MDF / MDS", mdsFile, outputImageFile, { mdsFile.length() }) { listener, token ->
            MdfMdsConverter.convertToIsoOrBinCue(mdsFile, outputImageFile, outputCueFile, listener, token)
        }

    suspend fun extractPbpDisc(pbpFile: File, outputBinFile: File, outputCueFile: File) =
        operation("PBP", pbpFile, outputBinFile, { pbpFile.length() }) { listener, token ->
            PbpExtractor.extractDiscImage(pbpFile, outputBinFile, outputCueFile, listener, token)
        }

    suspend fun parseM3u(m3uFile: File) =
        withContext(runtime.ioDispatcher) { M3uPlaylistTools.parse(m3uFile) }

    suspend fun writeM3u(m3uFile: File, entries: List<String>) =
        operation("M3U", m3uFile, m3uFile, { 0L }) { _, _ ->
            M3uPlaylistTools.write(m3uFile, entries, false).let { m3uFile }
        }

    suspend fun applyPpfPatch(file: File, ppfFile: File, outputFile: File, ignoreValidationBlock: Boolean = false) =
        operation("PPF", file, outputFile) { listener, token ->
            IsoSplitFiles.openAuto(file).use { input ->
                PpfPatcher.applyPatch(input, ppfFile, newSink(outputFile), ignoreValidationBlock, listener, token)
            }
        }

    suspend fun encryptClassic2Enc(file: File, outputFile: File, discKey16: ByteArray, contentId: String, klicKey16: ByteArray = discKey16, fallbackConfigKey16: ByteArray? = null) =
        operation("ISO → ENC", file, outputFile, { imageSize(file).let { it + it / 100 } }) { listener, token ->
            IsoSplitFiles.openAuto(file).use { input ->
                Ps2ClassicsEncEngine.encrypt(input, newSink(outputFile), discKey16, contentId, listener, token, klicKey16, fallbackConfigKey16)
            }
        }

    suspend fun decryptClassic2Enc(file: File, outputFile: File, discKey16: ByteArray, klicKey16: ByteArray = discKey16, fallbackConfigKey16: ByteArray? = null) =
        operation("ENC → ISO", file, outputFile) { listener, token ->
            IsoSplitFiles.openAuto(file).use { input ->
                Ps2ClassicsEncEngine.decrypt(input, newSink(outputFile), discKey16, listener, token, klicKey16, fallbackConfigKey16)
            }
        }

    suspend fun inspectClassic2EncHeader(file: File) =
        withContext(runtime.ioDispatcher) {
            IsoSplitFiles.openAuto(file).use { input ->
                Ps2ClassicsEncEngine.inspectHeader(input)
            }
        }

    suspend fun findMatchingClassic2Config(isoOrEncFile: File, serial: String?) =
        withContext(runtime.ioDispatcher) { Ps2ClassicsEncEngine.findMatchingConfig(isoOrEncFile, serial) }

    suspend fun pairClassic2Config(configSource: File, targetImageFile: File) =
        operation("CONFIG", configSource, targetImageFile) { listener, token ->
            Ps2ClassicsEncEngine.copyOrPairConfig(configSource, targetImageFile, listener, token)
        }

    suspend fun auditIso(inspection: IsoInspection, file: File? = null, hasKey: Boolean = false, fat32Target: Boolean = false) =
        isoKit().auditIso(inspection, file, hasKey, fat32Target)

    suspend fun auditIso(file: File, key16: ByteArray? = null, fat32Target: Boolean = false) =
        auditIso(isoKit().inspect(file, key16), file, key16 != null, fat32Target)

    suspend fun diffIsos(isoA: File, isoB: File) =
        isoKit().diffIsos(isoA, isoB)

    suspend fun diffIsos(isoA: IsoInspection, isoB: IsoInspection) =
        isoKit().diffIsos(isoA, isoB)

    suspend fun hashIso(file: File) =
        operation("Hash ISO", file) { listener, token -> IsoHashEngine.hash(file, listener, token) }

    suspend fun hashCue(cue: File) =
        operation("Hash CUE", cue) { listener, token -> IsoHashEngine.hashCue(cue, listener, token) }

    suspend fun verifyRedumpFile(actual: IsoHashes, datFile: File) =
        isoKit().verifyHashesAgainstDat(actual, datFile)

    suspend fun verifyRedumpFile(file: File, datFile: File) =
        verifyRedumpFile(hashIso(file), datFile)

    suspend fun patchIsoSfoDocument(file: File, newSfoBytes: ByteArray, outputFile: File? = null) =
        operation("PARAM.SFO", file, outputFile) { listener, token ->
            if (outputFile == null) IsoSfoDocumentResult.InPlace(IsoSfoPatcher.patchSfoDocument(file, newSfoBytes))
            else IsoSplitFiles.openAuto(file).use {
                IsoSfoDocumentResult.Copy(IsoSfoPatcher.patchSfoDocumentToSink(it, newSink(outputFile), newSfoBytes, listener, token))
            }
        }

    suspend fun exportIsoSidecars(inspection: IsoInspection, isoFile: File, includePic1: Boolean = false, includeTitleCover: Boolean = false, jpeg: ByteArray? = null) =
        operation("ISO · PNG / SFO", isoFile, isoFile, { listOf(inspection.icon0, inspection.pic1, inspection.sfoBytes, jpeg).sumOf { it?.size?.toLong() ?: 0L } }) { _, _ ->
            exportSidecars(inspection, isoFile, includePic1, includeTitleCover, jpeg)
        }

    suspend fun inspectClassicImage(file: File, kind: ClassicImageKind) =
        when (kind) {
            ClassicImageKind.CLASSIC1 -> ClassicImageReport.Disc(inspectCueOrBin(file))
            ClassicImageKind.CLASSIC2 -> ClassicImageReport.Dvd(inspectCon2Iso(file, file))
            ClassicImageKind.PORTABLE -> ClassicImageReport.Portable(inspectPortableImage(file))
            ClassicImageKind.SBI -> ClassicImageReport.Sbi(inspectSbi(file))
        }

    fun buildShareIsoIntent(file: File, chooserTitle: CharSequence, titleId: String = "", remoteDir: String = "") =
        WebmanBridgeContract.buildShareIsoIntent(runtime.requireContext(), file, chooserTitle, titleId, remoteDir)

    fun buildShareIsoIntent(uris: List<Uri>, displayName: String, chooserTitle: CharSequence) =
        WebmanBridgeContract.buildShareIsoIntentFromUris(runtime.requireContext(), uris, displayName, chooserTitle)

    suspend fun uploadIsoToConsoleFtp(
        file: File,
        config: FtpTargetConfig,
        wmtmpSidecars: List<File> = emptyList(),
    ) = runIsoTask(
        title = "FTP",
        detail = file.name,
        stage = TaskStage.PREPARING,
        requiresConsoleSession = true,
    ) { listener, token ->
        val parts = if (IsoSplitFiles.isPartName(file.name)) IsoSplitFiles.discoverParts(file) else listOf(file)
        val items = buildList {
            parts.forEach { part ->
                add(FtpUploadItem.fromFile(part, remoteDir = config.remoteDir))
            }
            wmtmpSidecars.filter { it.isFile }.forEach { sidecar ->
                add(FtpUploadItem.fromFile(sidecar, remoteDir = dev.celldroid.kit.net.ConsoleIsoFtpFolder.WMTMP_DIR))
            }
        }
        ConsoleFtpClient().uploadFiles(config, items) {
            token.throwIfCancelled()
            listener.onProgress(TaskProgress(TaskStage.PREPARING, it.bytesSent, it.totalBytes, it.fileName, it.fileIndex, it.totalFiles))
        }
    }

    suspend fun buildIsoFromTree(inputs: List<IsoTreeInput>, outputFile: File, splitFat32: Boolean = false, maxPartBytes: Long = FAT32_ISO_SPLIT_SIZE, volumeId: String? = null) =
        operation("ISO", outputFile, outputFile, { inputs.sumOf { input ->
            when (input) {
                is IsoTreeInput.FromBytes -> input.bytes.size.toLong()
                is IsoTreeInput.FromFile -> input.file.length()
                is IsoTreeInput.Directory -> 0L
            }
        } }) { listener, token ->
            IsoTreeBuilder.buildToFile(inputs, outputFile, splitFat32, maxPartBytes, volumeId, listener, token)
        }

    suspend fun buildIsosBatch(requests: List<BatchIsoRequest>) =
        patcher.buildIsosBatch(requests)

    suspend fun patchGameFolder(gameFolder: File, options: GamePatcherOptions = GamePatcherOptions(), keyVaultOverride: UserKeyVault? = null) =
        patcher.patchGameFolder(gameFolder, options, keyVaultOverride)

    suspend fun injectLicDat(file: File, outputFile: File, titleId: String, key16: ByteArray? = null) =
        patchIsoStreaming(file, outputFile, mapOf(IsoKit.gameLicensePath to
            IsoTreeInput.FromBytes(IsoKit.gameLicensePath, isoKit().generateLicDat(titleId))), emptySet(), key16)

    suspend fun convertBinCueToIso(cueFile: File, outputFile: File, splitFat32: Boolean = false, maxPartBytes: Long = FAT32_ISO_SPLIT_SIZE) =
        operation("BIN / CUE", cueFile, outputFile, { cueSize(cueFile) }) { listener, token ->
            BinCueConverter.convertToFile(cueFile, outputFile, splitFat32, maxPartBytes, listener, token)
        }

    suspend fun renameIsoWithTags(file: File, title: String, titleId: String? = null, tags: Set<IsoWebmanTag> = IsoWebmanTag.parse(title), allowExtendedAscii: Boolean = false) =
        operation("ISO", file) { _, _ ->
            renameWithSidecars(file, sanitizeWebmanName(IsoWebmanTag.format(title, titleId, tags), allowExtendedAscii))
        }

    suspend fun splitBigFile666(source: File, outputBase: File = source, maxPartBytes: Long = FAT32_ISO_SPLIT_SIZE) =
        operation(".666", source, outputBase) { _, token -> BigFileSplitter.split(source, outputBase, maxPartBytes, token) }

    suspend fun joinBigFile666(first: File, destination: File = File(first.parentFile, first.name.dropLast(6))) =
        operation(".666", first, destination, { first.absoluteFile.parentFile!!.listFiles().orEmpty()
            .filter { it.name.startsWith(first.name.dropLast(2)) }.sumOf { it.length() } }) { _, token ->
            BigFileSplitter.join(first, destination, token)
        }

    suspend fun validateIsoOrBigFileSequence(parts: List<File>) =
        isoKit().validatePartSequence(parts)

    suspend fun pairSidecarFile(image: File, sidecar: File) =
        operation("ISO", sidecar, image) { _, token ->
            require(sidecar.extension.lowercase() in setOf("sbi", "config", "dkey", "key", "png", "jpg", "sfo", "ird"))
            require(image.isFile && sidecar.isFile)
            if (sidecar.extension.equals("config", true)) {
                return@operation Ps2ClassicsEncEngine.copyOrPairConfig(sidecar, image, cancellation = token)
            }
            val base = IsoSplitFiles.normalizeBaseFile(image)
            val dest = File(base.parentFile, base.nameWithoutExtension + "." + sidecar.extension)
            copyNew(sidecar, dest, token)
        }

    suspend fun buildClassic2PkgFromIso(source: File, outputFile: File, discKey16: ByteArray? = null, title: String, titleId: String, contentId: String, config: File? = null, icon0: ByteArray? = null, pic1: ByteArray? = null, safTreeUri: Uri? = null) =
        bridge.buildClassic2PkgFromIso(source, outputFile, discKey16, title, titleId, contentId, config, icon0, pic1, safTreeUri)

    suspend fun auditCfw2Ofw(sourceFolderOrIso: File, updateFolderOrPkg: File? = null, keyVault: UserKeyVault? = null, resignEboot: Boolean = false) =
        bridge.auditCfw2Ofw(sourceFolderOrIso, updateFolderOrPkg, keyVault, resignEboot)

    suspend fun convertDiscToDigitalPkg(sourceFolderOrIso: File, outputFile: File, contentId: String, updateFolderOrPkg: File? = null, resignEboot: Boolean = false, keyVault: UserKeyVault? = null) =
        bridge.convertDiscToDigitalPkg(sourceFolderOrIso, outputFile, contentId, updateFolderOrPkg, resignEboot, keyVault)

}

enum class ClassicImageKind { CLASSIC1, CLASSIC2, PORTABLE, SBI }

sealed interface ClassicImageReport {
    data class Disc(val info: Classic1Inspection) : ClassicImageReport
    data class Dvd(val info: Classic2Inspection) : ClassicImageReport
    data class Portable(val info: PortableUmdInspection) : ClassicImageReport
    data class Sbi(val info: SbiInspection) : ClassicImageReport
}


sealed interface IsoSfoDocumentResult {
    data class InPlace(val patch: IsoPatchResult) : IsoSfoDocumentResult
    data class Copy(val build: IsoBuildResult) : IsoSfoDocumentResult
}

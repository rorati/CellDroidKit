package dev.celldroid.kit.data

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
import dev.celldroid.isokit.FAT32_ISO_SPLIT_SIZE
import dev.celldroid.isokit.IsoBuildResult
import dev.celldroid.isokit.IsoBuilder
import dev.celldroid.isokit.IsoCryptoResult
import dev.celldroid.isokit.IsoDiscCryptor
import dev.celldroid.isokit.IsoExtractResult
import dev.celldroid.isokit.IsoExtractor
import dev.celldroid.isokit.IsoFolderValidator
import dev.celldroid.isokit.IsoKeyParser
import dev.celldroid.isokit.IsoKit
import dev.celldroid.isokit.IsoKitConfig
import dev.celldroid.isokit.IsoKitProgress
import dev.celldroid.isokit.IsoPatchResult
import dev.celldroid.isokit.IsoSfoPatcher
import dev.celldroid.isokit.IsoSplitFiles
import dev.celldroid.isokit.IsoSplitOutputSink
import dev.celldroid.isokit.IsoSplitter
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.withContext
import java.io.File
import java.io.IOException

internal class IsoOperationsDelegate(
    private val runtime: WorkspaceRuntime,
) {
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

    suspend fun inspectIso(
        file: File,
        keyInput: String? = null,
        keyFile: File? = null,
        keyUri: Uri? = null,
    ): RealIsoInspectionState = withContext(runtime.ioDispatcher) {
        val key16 = resolveExternalKey16(keyInput, keyFile, keyUri)
        val inspection = isoKit().inspect(file, key16)
        RealIsoInspectionState(
            inspection = inspection,
            sourceName = file.name,
            sourcePath = file.absolutePath,
        ).also { _isoInspection.value = it }
    }

    suspend fun inspectIsoUri(
        uri: Uri,
        displayName: String,
        treeUri: Uri? = null,
        keyInput: String? = null,
        keyFile: File? = null,
        keyUri: Uri? = null,
    ): RealIsoInspectionState = withContext(runtime.ioDispatcher) {
        val ctx = runtime.requireContext()
        val key16 = resolveExternalKey16(keyInput, keyFile, keyUri)
        val (source, partCount) = SafSourceOpener.openSingleOrSplitSource(ctx, uri, treeUri, displayName)
        source.use { s ->
            val inspection = isoKit().inspect(s, key16, partCount = partCount)
            RealIsoInspectionState(
                inspection = inspection,
                sourceName = displayName,
                sourcePath = uri.toString(),
                sourceUri = uri,
                treeUri = treeUri,
            ).also { _isoInspection.value = it }
        }
    }

    suspend fun buildIsoFromFolder(
        sourceDir: File,
        localOutputFile: File?,
        safTreeUri: Uri?,
        safFileName: String?,
        splitFat32: Boolean,
        maxPartBytes: Long = FAT32_ISO_SPLIT_SIZE,
    ): IsoBuildResult = runtime.runGovernedTask(
        title = "Criar imagem ISO",
        detail = sourceDir.name,
        stage = TaskStage.PACKING,
        outputPath = safFileName ?: localOutputFile?.absolutePath ?: "",
    ) { listener, token ->
        val onProg: (IsoKitProgress) -> Unit = { p ->
            listener.onProgress(TaskProgress(p.stage, p.bytesProcessed, p.totalBytes, p.currentItem, p.itemsProcessed, p.totalItems))
        }
        if (safTreeUri != null) {
            val ctx = runtime.requireContext()
            val outName = safFileName?.takeIf { it.isNotBlank() } ?: "${sourceDir.name}.iso"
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
            )
        } else {
            val outFile = requireNotNull(localOutputFile) { "Informe o arquivo ISO de saída." }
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
    ): IsoExtractResult {
        val detail = isoFile?.name ?: safFolderName ?: "imagem.iso"
        return runtime.runGovernedTask(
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
                    if (!outDir.exists() && !outDir.mkdirs()) throw IOException("Não foi possível criar ${outDir.name}")
                    DirectoryExtractionTarget(outDir, isSharedStorage = PkgWorkloadStats.isSharedStoragePath(outDir))
                }
                extractor.extractToTarget(s, target, key16 = key16, listener = listener, cancellation = token)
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
    ): List<String> = runtime.runGovernedTask(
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
                IsoSplitOutputSink(outBase, maxPartBytes)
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
        return runtime.runGovernedTask(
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
                        SingleFileOutputSink(dest)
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
    ): IsoPatchResult = runtime.runGovernedTask(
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
                    IsoSfoPatcher.patchToSink(s, DeferredOutputSink { SingleFileOutputSink(localCopyOut) }, targetVersion, listener, token)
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
        return runtime.runGovernedTask(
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
                            IsoSplitOutputSink(outFile, maxPartBytes)
                        } else {
                            SingleFileOutputSink(outFile)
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
}

package dev.celldroid.isokit

import dev.celldroid.core.io.ChunkedOutputSink
import dev.celldroid.core.io.ExtractionTarget
import dev.celldroid.core.io.SeekableByteSource
import dev.celldroid.core.service.AtomicCancellationToken
import dev.celldroid.core.service.CancellationToken
import dev.celldroid.core.service.TaskCancelledException
import dev.celldroid.core.service.TaskProgressListener
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.InternalCoroutinesApi
import kotlinx.coroutines.Job
import kotlinx.coroutines.channels.BufferOverflow
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.buffer
import kotlinx.coroutines.flow.channelFlow
import kotlinx.coroutines.withContext
import java.io.File

/**
 * Fachada pública isolada para manipulação de imagens ISO (`GPL-3.0-or-later`),
 * desenhada para ser reutilizada diretamente pelo `webman-android`.
 */
@OptIn(ExperimentalCoroutinesApi::class, InternalCoroutinesApi::class)
class IsoKit(
    val config: IsoKitConfig = IsoKitConfig(),
    private val ioDispatcher: CoroutineDispatcher = Dispatchers.IO,
) {
    private val inspector = IsoInspector(config.engine)
    private val irdVerifier = IrdVerifier(config.engine)
    private val extractor = IsoExtractor(config.engine, config.cryptoThreads)
    private val cryptor = IsoDiscCryptor(config.engine, config.cryptoThreads)

    suspend fun inspect(
        isoFile: File,
        key16: ByteArray? = null,
        onProgress: ((IsoKitProgress) -> Unit)? = null,
    ): IsoInspection = cancellable { _ ->
        inspector.inspect(isoFile, key16, forward(onProgress))
    }

    suspend fun inspect(
        source: SeekableByteSource,
        key16: ByteArray? = null,
        partCount: Int = 1,
        onProgress: ((IsoKitProgress) -> Unit)? = null,
    ): IsoInspection = cancellable { _ ->
        inspector.inspect(source, key16, partCountOverride = partCount, listener = forward(onProgress))
    }

    fun inspectFlow(isoFile: File, key16: ByteArray? = null): Flow<IsoKitEvent<IsoInspection>> =
        eventFlow { _, p -> inspector.inspect(isoFile, key16, p) }

    suspend fun buildFromFolder(
        sourceDir: File,
        outputFile: File,
        splitFat32: Boolean = false,
        maxPartBytes: Long = FAT32_ISO_SPLIT_SIZE,
        volumeId: String? = null,
        onProgress: ((IsoKitProgress) -> Unit)? = null,
    ): IsoBuildResult = cancellable { token ->
        IsoBuilder.buildFromFolder(sourceDir, outputFile, splitFat32, maxPartBytes, volumeId, forward(onProgress), token)
    }

    suspend fun buildToSink(
        sourceDir: File,
        outputSink: ChunkedOutputSink,
        volumeId: String? = null,
        onProgress: ((IsoKitProgress) -> Unit)? = null,
    ): IsoBuildResult = cancellable { token ->
        IsoBuilder.buildToSink(sourceDir, outputSink, volumeId, forward(onProgress), token)
    }

    fun buildFromFolderFlow(
        sourceDir: File,
        outputFile: File,
        splitFat32: Boolean = false,
        maxPartBytes: Long = FAT32_ISO_SPLIT_SIZE,
        volumeId: String? = null,
    ): Flow<IsoKitEvent<IsoBuildResult>> =
        eventFlow { token, p -> IsoBuilder.buildFromFolder(sourceDir, outputFile, splitFat32, maxPartBytes, volumeId, p, token) }

    fun buildToSinkFlow(
        sourceDir: File,
        outputSink: ChunkedOutputSink,
        volumeId: String? = null,
    ): Flow<IsoKitEvent<IsoBuildResult>> =
        eventFlow { token, p -> IsoBuilder.buildToSink(sourceDir, outputSink, volumeId, p, token) }

    suspend fun extract(
        isoFile: File,
        outDir: File,
        key16: ByteArray? = null,
        selectedPaths: Set<String>? = null,
        onProgress: ((IsoKitProgress) -> Unit)? = null,
    ): IsoExtractResult = cancellable { token ->
        extractor.extract(isoFile, outDir, key16, selectedPaths, forward(onProgress), token)
    }

    suspend fun extractToTarget(
        source: SeekableByteSource,
        target: ExtractionTarget,
        key16: ByteArray? = null,
        selectedPaths: Set<String>? = null,
        onProgress: ((IsoKitProgress) -> Unit)? = null,
    ): IsoExtractResult = cancellable { token ->
        extractor.extractToTarget(source, target, key16, selectedPaths, forward(onProgress), token)
    }

    fun extractFlow(
        isoFile: File,
        outDir: File,
        key16: ByteArray? = null,
        selectedPaths: Set<String>? = null,
    ): Flow<IsoKitEvent<IsoExtractResult>> =
        eventFlow { token, p -> extractor.extract(isoFile, outDir, key16, selectedPaths, p, token) }

    suspend fun split(
        source: File,
        outputBase: File = source,
        maxPartBytes: Long = FAT32_ISO_SPLIT_SIZE,
        onProgress: ((IsoKitProgress) -> Unit)? = null,
    ): List<File> = cancellable { token ->
        IsoSplitter.splitFile(source, outputBase, maxPartBytes, forward(onProgress), token)
    }

    suspend fun splitSource(
        source: SeekableByteSource,
        sourceName: String,
        outputSink: ChunkedOutputSink,
        onProgress: ((IsoKitProgress) -> Unit)? = null,
    ): Long = cancellable { token ->
        IsoSplitter.splitSource(source, sourceName, outputSink, forward(onProgress), token)
    }

    suspend fun join(
        parts: List<File>,
        destination: File,
        onProgress: ((IsoKitProgress) -> Unit)? = null,
    ): File = cancellable { token ->
        IsoSplitter.joinParts(parts, destination, forward(onProgress), token)
    }

    suspend fun joinSources(
        parts: List<Pair<String, SeekableByteSource>>,
        outputSink: ChunkedOutputSink,
        onProgress: ((IsoKitProgress) -> Unit)? = null,
    ): Long = cancellable { token ->
        IsoSplitter.joinSources(parts, outputSink, forward(onProgress), token)
    }

    suspend fun patchMinVersion(
        isoFile: File,
        targetVersion: String,
        onProgress: ((IsoKitProgress) -> Unit)? = null,
    ): IsoPatchResult = cancellable { _ ->
        IsoSfoPatcher.patchInPlace(isoFile, targetVersion, forward(onProgress))
    }

    suspend fun patchMinVersionToSink(
        source: SeekableByteSource,
        outputSink: ChunkedOutputSink,
        targetVersion: String,
        onProgress: ((IsoKitProgress) -> Unit)? = null,
    ): IsoPatchResult = cancellable { token ->
        IsoSfoPatcher.patchToSink(source, outputSink, targetVersion, forward(onProgress), token)
    }

    suspend fun encrypt(
        source: SeekableByteSource,
        outputSink: ChunkedOutputSink,
        key16: ByteArray,
        onProgress: ((IsoKitProgress) -> Unit)? = null,
    ): IsoCryptoResult = cancellable { token ->
        cryptor.transform(source, outputSink, key16, encrypt = true, listener = forward(onProgress), cancellation = token)
    }

    suspend fun decrypt(
        source: SeekableByteSource,
        outputSink: ChunkedOutputSink,
        key16: ByteArray,
        onProgress: ((IsoKitProgress) -> Unit)? = null,
    ): IsoCryptoResult = cancellable { token ->
        cryptor.transform(source, outputSink, key16, encrypt = false, listener = forward(onProgress), cancellation = token)
    }

    fun encryptFlow(
        source: SeekableByteSource,
        outputSink: ChunkedOutputSink,
        key16: ByteArray,
    ): Flow<IsoKitEvent<IsoCryptoResult>> =
        eventFlow { token, p -> cryptor.transform(source, outputSink, key16, encrypt = true, listener = p, cancellation = token) }

    fun decryptFlow(
        source: SeekableByteSource,
        outputSink: ChunkedOutputSink,
        key16: ByteArray,
    ): Flow<IsoKitEvent<IsoCryptoResult>> =
        eventFlow { token, p -> cryptor.transform(source, outputSink, key16, encrypt = false, listener = p, cancellation = token) }

    suspend fun parseIrd(irdFile: File): IrdDescriptor = withContext(ioDispatcher) {
        IrdFormat.parseFile(irdFile)
    }

    suspend fun verifyWithIrd(
        isoFile: File,
        irdFile: File,
        key16: ByteArray? = null,
        onProgress: ((IsoKitProgress) -> Unit)? = null,
    ): IrdVerificationReport = cancellable { token ->
        irdVerifier.verify(isoFile, irdFile, key16, forward(onProgress), token)
    }

    suspend fun verifyWithIrd(
        source: SeekableByteSource,
        ird: IrdDescriptor,
        key16: ByteArray? = null,
        onProgress: ((IsoKitProgress) -> Unit)? = null,
    ): IrdVerificationReport = cancellable { token ->
        irdVerifier.verify(source, ird, key16, forward(onProgress), token)
    }

    fun verifyWithIrdFlow(
        isoFile: File,
        irdFile: File,
        key16: ByteArray? = null,
    ): Flow<IsoKitEvent<IrdVerificationReport>> =
        eventFlow { token, p -> irdVerifier.verify(isoFile, irdFile, key16, p, token) }

    suspend fun buildFileTree(
        inputs: List<IsoTreeInput>,
        outputFile: File,
        splitFat32: Boolean = false,
        maxPartBytes: Long = FAT32_ISO_SPLIT_SIZE,
        volumeId: String? = null,
        onProgress: ((IsoKitProgress) -> Unit)? = null,
    ): IsoBuildResult = cancellable { token ->
        IsoTreeBuilder.buildToFile(inputs, outputFile, splitFat32, maxPartBytes, volumeId, forward(onProgress), token)
    }

    suspend fun buildFileTreeToSink(
        inputs: List<IsoTreeInput>,
        outputSink: ChunkedOutputSink,
        volumeId: String? = null,
        onProgress: ((IsoKitProgress) -> Unit)? = null,
    ): IsoBuildResult = cancellable { token ->
        IsoTreeBuilder.buildToSink(inputs, outputSink, volumeId, forward(onProgress), token)
    }

    fun buildFileTreeFlow(
        inputs: List<IsoTreeInput>,
        outputFile: File,
        splitFat32: Boolean = false,
        maxPartBytes: Long = FAT32_ISO_SPLIT_SIZE,
        volumeId: String? = null,
    ): Flow<IsoKitEvent<IsoBuildResult>> =
        eventFlow { token, p -> IsoTreeBuilder.buildToFile(inputs, outputFile, splitFat32, maxPartBytes, volumeId, p, token) }

    suspend fun parseCue(cueFile: File): CueSheet = withContext(ioDispatcher) {
        BinCueConverter.parseCue(cueFile)
    }

    suspend fun convertBinCueToIso(
        cueFile: File,
        outputFile: File,
        splitFat32: Boolean = false,
        maxPartBytes: Long = FAT32_ISO_SPLIT_SIZE,
        onProgress: ((IsoKitProgress) -> Unit)? = null,
    ): BinCueConvertResult = cancellable { token ->
        BinCueConverter.convertToFile(cueFile, outputFile, splitFat32, maxPartBytes, forward(onProgress), token)
    }

    suspend fun convertBinCueToSink(
        cueFile: File,
        outputSink: ChunkedOutputSink,
        onProgress: ((IsoKitProgress) -> Unit)? = null,
    ): BinCueConvertResult = cancellable { token ->
        BinCueConverter.convertToSink(cueFile, outputSink, forward(onProgress), token)
    }

    suspend fun convertBinCueToSink(
        cueFile: File,
        sinkFactory: () -> ChunkedOutputSink,
        onProgress: ((IsoKitProgress) -> Unit)? = null,
    ): BinCueConvertResult = cancellable { token ->
        BinCueConverter.convertToSink(cueFile, sinkFactory, forward(onProgress), token)
    }

    fun convertBinCueToIsoFlow(
        cueFile: File,
        outputFile: File,
        splitFat32: Boolean = false,
        maxPartBytes: Long = FAT32_ISO_SPLIT_SIZE,
    ): Flow<IsoKitEvent<BinCueConvertResult>> =
        eventFlow { token, p -> BinCueConverter.convertToFile(cueFile, outputFile, splitFat32, maxPartBytes, p, token) }


    suspend fun buildFromFolder(sourceDir: File, outputFile: File, options: IsoBuildOptions,
                                splitFat32: Boolean = false, maxPartBytes: Long = FAT32_ISO_SPLIT_SIZE,
                                onProgress: ((IsoKitProgress) -> Unit)? = null) = cancellable { token ->
        IsoBuilder.buildFromFolder(sourceDir, outputFile, splitFat32, maxPartBytes,
            listener = forward(onProgress), cancellation = token, options = options)
    }

    suspend fun buildToSink(sourceDir: File, outputSink: ChunkedOutputSink, options: IsoBuildOptions,
                            onProgress: ((IsoKitProgress) -> Unit)? = null) = cancellable { token ->
        IsoBuilder.buildToSink(sourceDir, outputSink, listener = forward(onProgress), cancellation = token, options = options)
    }

    suspend fun extract(isoFile: File, outDir: File, options: IsoExtractOptions, key16: ByteArray? = null,
                        selectedPaths: Set<String>? = null, onProgress: ((IsoKitProgress) -> Unit)? = null) = cancellable { token ->
        extractor.extract(isoFile, outDir, key16, selectedPaths, forward(onProgress), token, options)
    }

    suspend fun extractToTarget(source: SeekableByteSource, target: ExtractionTarget, options: IsoExtractOptions,
                                key16: ByteArray? = null, selectedPaths: Set<String>? = null,
                                onProgress: ((IsoKitProgress) -> Unit)? = null) = cancellable { token ->
        extractor.extractToTarget(source, target, key16, selectedPaths, forward(onProgress), token, options)
    }

    suspend fun patchSfoDocumentToSink(source: SeekableByteSource, sink: ChunkedOutputSink, newSfoBytes: ByteArray,
                                      onProgress: ((IsoKitProgress) -> Unit)? = null) = cancellable { token ->
        IsoSfoPatcher.patchSfoDocumentToSink(source, sink, newSfoBytes, forward(onProgress), token)
    }

    suspend fun hash(file: File, onProgress: ((IsoKitProgress) -> Unit)? = null) = cancellable { token ->
        IsoHashEngine.hash(file, forward(onProgress), token)
    }

    suspend fun hash(source: SeekableByteSource, name: String, onProgress: ((IsoKitProgress) -> Unit)? = null) = cancellable { token ->
        IsoHashEngine.hash(source, name, forward(onProgress), token)
    }

    suspend fun hashCue(cue: File, onProgress: ((IsoKitProgress) -> Unit)? = null) = cancellable { token ->
        IsoHashEngine.hashCue(cue, forward(onProgress), token)
    }

    suspend fun splitBigFile(source: File, outputBase: File = source, maxPartBytes: Long = FAT32_ISO_SPLIT_SIZE) =
        cancellable { token -> BigFileSplitter.split(source, outputBase, maxPartBytes, token) }

    suspend fun joinBigFile(first: File, destination: File = File(first.parentFile, first.name.dropLast(6))) =
        cancellable { token -> BigFileSplitter.join(first, destination, token) }

    suspend fun parseSfb(bytes: ByteArray) = cancellable { token ->
        token.throwIfCancelled()
        IsoSfbAndLicTools.parseSfb(bytes)
    }

    suspend fun generateMinimalSfb(titleId: String, hybridFlag: String = "g") = cancellable { token ->
        token.throwIfCancelled()
        IsoSfbAndLicTools.generateMinimalSfb(titleId, hybridFlag)
    }

    suspend fun generateLicDat(titleId: String) = cancellable { token ->
        token.throwIfCancelled()
        IsoSfbAndLicTools.generateLicDat(titleId)
    }

    suspend fun validateLicDat(bytes: ByteArray, titleId: String? = null) = cancellable { token ->
        token.throwIfCancelled()
        IsoSfbAndLicTools.validateLicDat(bytes, titleId)
    }

    suspend fun presence(folder: File) = cancellable { token ->
        token.throwIfCancelled()
        IsoSfbAndLicTools.presence(folder)
    }

    suspend fun presence(inspection: IsoInspection) = cancellable { token ->
        token.throwIfCancelled()
        IsoSfbAndLicTools.presence(inspection)
    }

    suspend fun patchSfoDocument(isoFile: File, newSfoBytes: ByteArray) = cancellable { token ->
        token.throwIfCancelled()
        IsoSfoPatcher.patchSfoDocument(isoFile, newSfoBytes)
    }

    suspend fun audit(inspection: IsoInspection?, isoFile: File? = null, hasKey: Boolean = false, fat32Target: Boolean = false,
                      multiTrack: Boolean = false, platform: IsoPlatformHint = inspection?.isoPlatformHint ?: IsoPlatformHint.UNKNOWN) = cancellable { token ->
        token.throwIfCancelled()
        IsoAuditEngine.audit(inspection, isoFile, hasKey, fat32Target, multiTrack, platform)
    }

    suspend fun diff(isoA: IsoInspection, isoB: IsoInspection) = cancellable { token ->
        token.throwIfCancelled()
        IsoDiffEngine.diff(isoA, isoB)
    }

    suspend fun diff(isoA: File, isoB: File) = cancellable { token ->
        token.throwIfCancelled()
        IsoDiffEngine.diff(isoA, isoB)
    }

    suspend fun parseHashReferences(file: File) = cancellable { token ->
        token.throwIfCancelled()
        IsoHashEngine.parse(file)
    }

    suspend fun parseHashReferences(text: String, extension: String) = cancellable { token ->
        token.throwIfCancelled()
        IsoHashEngine.parse(text, extension)
    }

    suspend fun verifyHashes(actual: IsoHashes, references: List<IsoHashReference>) = cancellable { token ->
        token.throwIfCancelled()
        IsoHashEngine.verify(actual, references)
    }

    suspend fun sanitizeWebmanName(name: String, allowExtendedAscii: Boolean = false) = cancellable { token ->
        token.throwIfCancelled()
        dev.celldroid.isokit.sanitizeWebmanName(name, allowExtendedAscii)
    }

    suspend fun parseTags(name: String) = cancellable { token ->
        token.throwIfCancelled()
        IsoWebmanTag.parse(name)
    }

    suspend fun addTag(name: String, tag: IsoWebmanTag) = cancellable { token ->
        token.throwIfCancelled()
        IsoWebmanTag.add(name, tag)
    }

    suspend fun removeTag(name: String, tag: IsoWebmanTag) = cancellable { token ->
        token.throwIfCancelled()
        IsoWebmanTag.remove(name, tag)
    }

    suspend fun formatWebmanName(title: String, titleId: String? = null, tags: Set<IsoWebmanTag> = IsoWebmanTag.parse(title)) = cancellable { token ->
        token.throwIfCancelled()
        IsoWebmanTag.format(title, titleId, tags)
    }

    suspend fun renameWithSidecars(isoFile: File, newName: String) = cancellable { token ->
        token.throwIfCancelled()
        dev.celldroid.isokit.renameWithSidecars(isoFile, newName)
    }

    suspend fun exportSidecars(inspection: IsoInspection, isoFile: File, includePic1: Boolean = false,
                               includeTitleCover: Boolean = false, jpeg: ByteArray? = null, overwrite: Boolean = false) = cancellable { token ->
        token.throwIfCancelled()
        dev.celldroid.isokit.exportSidecars(inspection, isoFile, includePic1, includeTitleCover, jpeg, overwrite)
    }

    suspend fun validatePartSequence(parts: List<File>) = cancellable { token ->
        token.throwIfCancelled()
        dev.celldroid.isokit.validatePartSequence(parts)
    }


    suspend fun patchIsoStreaming(
        source: SeekableByteSource,
        sink: ChunkedOutputSink,
        replacements: Map<String, IsoTreeInput>,
        removals: Set<String>,
        key16: ByteArray? = null,
        onProgress: ((IsoKitProgress) -> Unit)? = null,
    ) = cancellable { token ->
        token.throwIfCancelled()
        IsoStreamingPatcher.patchIso(source, sink, replacements, removals, key16, forward(onProgress), token)
    }

    suspend fun removeUpdateDir(
        source: SeekableByteSource,
        sink: ChunkedOutputSink,
        key16: ByteArray? = null,
        onProgress: ((IsoKitProgress) -> Unit)? = null,
    ) = cancellable { token ->
        token.throwIfCancelled()
        IsoStreamingPatcher.removeUpdateDir(source, sink, key16, forward(onProgress), token)
    }

    suspend fun detectHeaderKind(
        source: SeekableByteSource,
    ) = cancellable { token ->
        token.throwIfCancelled()
        ThreeK3yWatermarkTools.detectHeaderKind(source)
    }

    suspend fun stripThreeK3yHeader(
        source: SeekableByteSource,
        sink: ChunkedOutputSink,
        onProgress: ((IsoKitProgress) -> Unit)? = null,
    ) = cancellable { token ->
        token.throwIfCancelled()
        ThreeK3yWatermarkTools.stripThreeK3yHeader(source, sink, forward(onProgress), token)
    }

    suspend fun generateIrd(
        source: SeekableByteSource,
        outputFile: File,
        gameName: String? = null,
        data1: ByteArray = ByteArray(16),
        data2: ByteArray = ByteArray(16),
        pic: ByteArray = ByteArray(0x73),
        onProgress: ((IsoKitProgress) -> Unit)? = null,
    ) = cancellable { token ->
        token.throwIfCancelled()
        IrdGenerator.generate(source, outputFile, gameName, data1, data2, pic, forward(onProgress), token)
    }

    suspend fun rebuildWithIrd(
        sourceDir: File,
        ird: IrdDescriptor,
        outputSink: ChunkedOutputSink,
        headerMode: IrdHeaderMode = IrdHeaderMode.PLAIN,
        onProgress: ((IsoKitProgress) -> Unit)? = null,
    ) = cancellable { token ->
        token.throwIfCancelled()
        IrdRebuilder.rebuild(sourceDir, ird, outputSink, headerMode, forward(onProgress), token)
    }

    suspend fun inspectPsarc(
        psarcFile: File,
    ) = cancellable { token ->
        token.throwIfCancelled()
        PsarcArchiveTools.inspect(psarcFile)
    }

    suspend fun inspectPsarc(
        source: SeekableByteSource,
    ) = cancellable { token ->
        token.throwIfCancelled()
        PsarcArchiveTools.inspect(source)
    }

    suspend fun extractPsarc(
        psarcFile: File,
        outDir: File,
        selectedPaths: Set<String>? = null,
        writeManifestFile: File? = null,
        onProgress: ((IsoKitProgress) -> Unit)? = null,
    ) = cancellable { token ->
        token.throwIfCancelled()
        PsarcArchiveTools.extract(psarcFile, outDir, selectedPaths, writeManifestFile, forward(onProgress), token)
    }

    suspend fun extractPsarc(
        source: SeekableByteSource,
        target: ExtractionTarget,
        selectedPaths: Set<String>? = null,
        writeManifestFile: File? = null,
        onProgress: ((IsoKitProgress) -> Unit)? = null,
    ) = cancellable { token ->
        token.throwIfCancelled()
        PsarcArchiveTools.extract(source, target, selectedPaths, writeManifestFile, forward(onProgress), token)
    }

    suspend fun packPsarc(
        sourceDir: File,
        outputFile: File,
        compression: PsarcCompression = PsarcCompression.ZLIB,
        blockSize: Int = PsarcArchiveTools.DEFAULT_BLOCK_SIZE,
        flags: Int = PsarcArchiveTools.FLAG_RELATIVE,
        manifestFile: File? = null,
        onProgress: ((IsoKitProgress) -> Unit)? = null,
    ) = cancellable { token ->
        token.throwIfCancelled()
        PsarcArchiveTools.pack(sourceDir, outputFile, compression, blockSize, flags, manifestFile, forward(onProgress), token)
    }

    suspend fun inspectMself(
        mselfFile: File,
    ) = cancellable { token ->
        token.throwIfCancelled()
        MselfContainerTools.inspect(mselfFile)
    }

    suspend fun inspectMself(
        source: SeekableByteSource,
    ) = cancellable { token ->
        token.throwIfCancelled()
        MselfContainerTools.inspect(source)
    }

    suspend fun extractMself(
        mselfFile: File,
        outDir: File,
        selectedPaths: Set<String>? = null,
        writeManifestFile: File? = null,
        onProgress: ((IsoKitProgress) -> Unit)? = null,
    ) = cancellable { token ->
        token.throwIfCancelled()
        MselfContainerTools.extract(mselfFile, outDir, selectedPaths, writeManifestFile, forward(onProgress), token)
    }

    suspend fun extractMself(
        source: SeekableByteSource,
        target: ExtractionTarget,
        selectedPaths: Set<String>? = null,
        writeManifestFile: File? = null,
        onProgress: ((IsoKitProgress) -> Unit)? = null,
    ) = cancellable { token ->
        token.throwIfCancelled()
        MselfContainerTools.extract(source, target, selectedPaths, writeManifestFile, forward(onProgress), token)
    }

    suspend fun packMself(
        sourceDir: File,
        outputFile: File,
        formatVersion: Int = MselfContainerTools.DEFAULT_FORMAT_VERSION,
        alignment: Int = MselfContainerTools.DEFAULT_ALIGNMENT,
        manifestFile: File? = null,
        onProgress: ((IsoKitProgress) -> Unit)? = null,
    ) = cancellable { token ->
        token.throwIfCancelled()
        MselfContainerTools.pack(sourceDir, outputFile, formatVersion, alignment, manifestFile, forward(onProgress), token)
    }

    suspend fun inspectCueOrBin(
        file: File,
        onProgress: ((IsoKitProgress) -> Unit)? = null,
    ) = cancellable { token ->
        token.throwIfCancelled()
        ClassicDiscInspector.inspectCueOrBin(file, forward(onProgress), token)
    }

    suspend fun inspectCon2Iso(
        source: SeekableByteSource,
        isoFile: File? = null,
    ) = cancellable { token ->
        token.throwIfCancelled()
        ClassicDiscInspector.inspectCon2Iso(source, isoFile)
    }

    suspend fun inspectPortableImage(
        source: SeekableByteSource,
    ) = cancellable { token ->
        token.throwIfCancelled()
        ClassicDiscInspector.inspectPortableImage(source)
    }

    suspend fun inspectSbi(
        sbiFile: File,
    ) = cancellable { token ->
        token.throwIfCancelled()
        ClassicDiscInspector.inspectSbi(sbiFile)
    }

    suspend fun mergeMultiTrackBinCue(
        cueFile: File,
        outputBinFile: File,
        outputCueFile: File,
        onProgress: ((IsoKitProgress) -> Unit)? = null,
    ) = cancellable { token ->
        token.throwIfCancelled()
        MultiTrackBinCueMerger.merge(cueFile, outputBinFile, outputCueFile, forward(onProgress), token)
    }

    suspend fun compressToCso(
        source: SeekableByteSource,
        sink: ChunkedOutputSink,
        compressionLevel: Int = 6,
        onProgress: ((IsoKitProgress) -> Unit)? = null,
    ) = cancellable { token ->
        token.throwIfCancelled()
        PspCsoConverter.compressToCso(source, sink, compressionLevel, forward(onProgress), token)
    }

    suspend fun decompressCsoToIso(
        csoSource: SeekableByteSource,
        sink: ChunkedOutputSink,
        onProgress: ((IsoKitProgress) -> Unit)? = null,
    ) = cancellable { token ->
        token.throwIfCancelled()
        PspCsoConverter.decompressToIso(csoSource, sink, forward(onProgress), token)
    }

    suspend fun inspectChd(
        chdFile: File,
    ) = cancellable { token ->
        token.throwIfCancelled()
        ChdCodecTools.inspect(chdFile)
    }

    suspend fun inspectChd(
        source: SeekableByteSource,
    ) = cancellable { token ->
        token.throwIfCancelled()
        ChdCodecTools.inspect(source)
    }

    suspend fun decompressChd(
        chdFile: File,
        outputImageFile: File,
        outputCueFile: File? = null,
        onProgress: ((IsoKitProgress) -> Unit)? = null,
    ) = cancellable { token ->
        token.throwIfCancelled()
        ChdCodecTools.decompressToIsoOrBinCue(chdFile, outputImageFile, outputCueFile, forward(onProgress), token)
    }

    suspend fun decompressChd(
        chdSource: SeekableByteSource,
        outputImageFile: File,
        outputCueFile: File? = null,
        onProgress: ((IsoKitProgress) -> Unit)? = null,
    ) = cancellable { token ->
        token.throwIfCancelled()
        ChdCodecTools.decompressToIsoOrBinCue(chdSource, outputImageFile, outputCueFile, forward(onProgress), token)
    }

    suspend fun compressToChd(
        inputFile: File,
        outputChdFile: File,
        cueFile: File? = null,
        hunkBytes: Int? = null,
        onProgress: ((IsoKitProgress) -> Unit)? = null,
    ) = cancellable { token ->
        token.throwIfCancelled()
        ChdCodecTools.compressFromIsoOrBinCue(inputFile, outputChdFile, cueFile, hunkBytes, forward(onProgress), token)
    }

    suspend fun decodeEcm(
        ecmFile: File,
        outputBinFile: File,
        onProgress: ((IsoKitProgress) -> Unit)? = null,
    ) = cancellable { token ->
        token.throwIfCancelled()
        EcmDecoder.decode(ecmFile, outputBinFile, forward(onProgress), token)
    }

    suspend fun convertCloneCd(
        ccdFile: File,
        outputBinFile: File,
        outputCueFile: File,
        onProgress: ((IsoKitProgress) -> Unit)? = null,
    ) = cancellable { token ->
        token.throwIfCancelled()
        CloneCdConverter.convertToBinCue(ccdFile, outputBinFile, outputCueFile, forward(onProgress), token)
    }

    suspend fun convertCloneCd(
        ccdFile: File,
        outputIsoFile: File,
        onProgress: ((IsoKitProgress) -> Unit)? = null,
    ) = cancellable { token ->
        token.throwIfCancelled()
        CloneCdConverter.convertToIso(ccdFile, outputIsoFile, forward(onProgress), token)
    }

    suspend fun convertMdfMds(
        mdsFile: File,
        outputImageFile: File,
        outputCueFile: File? = null,
        onProgress: ((IsoKitProgress) -> Unit)? = null,
    ) = cancellable { token ->
        token.throwIfCancelled()
        MdfMdsConverter.convertToIsoOrBinCue(mdsFile, outputImageFile, outputCueFile, forward(onProgress), token)
    }

    suspend fun extractPbpDisc(
        pbpFile: File,
        outputBinFile: File,
        outputCueFile: File,
        onProgress: ((IsoKitProgress) -> Unit)? = null,
    ) = cancellable { token ->
        token.throwIfCancelled()
        PbpExtractor.extractDiscImage(pbpFile, outputBinFile, outputCueFile, forward(onProgress), token)
    }

    suspend fun parseM3u(
        m3uFile: File,
    ) = cancellable { token ->
        token.throwIfCancelled()
        M3uPlaylistTools.parse(m3uFile)
    }

    suspend fun writeM3u(
        m3uFile: File,
        entries: List<String>,
        overwrite: Boolean = false,
    ) = cancellable { token ->
        token.throwIfCancelled()
        M3uPlaylistTools.write(m3uFile, entries, overwrite)
    }

    suspend fun applyPpfPatch(
        source: SeekableByteSource,
        ppfFile: File,
        sink: ChunkedOutputSink,
        ignoreValidationBlock: Boolean = false,
        onProgress: ((IsoKitProgress) -> Unit)? = null,
    ) = cancellable { token ->
        token.throwIfCancelled()
        PpfPatcher.applyPatch(source, ppfFile, sink, ignoreValidationBlock, forward(onProgress), token)
    }

    suspend fun encryptClassic2Enc(
        source: SeekableByteSource,
        sink: ChunkedOutputSink,
        discKey16: ByteArray,
        contentId: String,
        klicKey16: ByteArray = discKey16,
        fallbackConfigKey16: ByteArray? = null,
        onProgress: ((IsoKitProgress) -> Unit)? = null,
    ) = cancellable { token ->
        token.throwIfCancelled()
        Ps2ClassicsEncEngine.encrypt(source, sink, discKey16, contentId, forward(onProgress), token, klicKey16, fallbackConfigKey16)
    }

    suspend fun decryptClassic2Enc(
        encSource: SeekableByteSource,
        sink: ChunkedOutputSink,
        discKey16: ByteArray,
        klicKey16: ByteArray = discKey16,
        fallbackConfigKey16: ByteArray? = null,
        onProgress: ((IsoKitProgress) -> Unit)? = null,
    ) = cancellable { token ->
        token.throwIfCancelled()
        Ps2ClassicsEncEngine.decrypt(encSource, sink, discKey16, forward(onProgress), token, klicKey16, fallbackConfigKey16)
    }

    suspend fun inspectClassic2EncHeader(
        encSource: SeekableByteSource,
    ) = cancellable { token ->
        token.throwIfCancelled()
        Ps2ClassicsEncEngine.inspectHeader(encSource)
    }

    suspend fun findMatchingClassic2Config(
        isoOrEncFile: File,
        serial: String?,
    ) = cancellable { token ->
        token.throwIfCancelled()
        Ps2ClassicsEncEngine.findMatchingConfig(isoOrEncFile, serial)
    }

    suspend fun pairClassic2Config(
        configSource: File,
        targetImageFile: File,
        onProgress: ((IsoKitProgress) -> Unit)? = null,
    ) = cancellable { token ->
        token.throwIfCancelled()
        Ps2ClassicsEncEngine.copyOrPairConfig(configSource, targetImageFile, forward(onProgress), token)
    }

    suspend fun auditIso(inspection: IsoInspection?, isoFile: File? = null, hasKey: Boolean = false,
                         fat32Target: Boolean = false, multiTrack: Boolean = false,
                         platform: IsoPlatformHint = inspection?.isoPlatformHint ?: IsoPlatformHint.UNKNOWN) =
        audit(inspection, isoFile, hasKey, fat32Target, multiTrack, platform)

    suspend fun diffIsos(isoA: File, isoB: File) = diff(isoA, isoB)
    suspend fun diffIsos(isoA: IsoInspection, isoB: IsoInspection) = diff(isoA, isoB)
    suspend fun hashIso(file: File, onProgress: ((IsoKitProgress) -> Unit)? = null) = hash(file, onProgress)
    suspend fun hashIso(source: SeekableByteSource, name: String, onProgress: ((IsoKitProgress) -> Unit)? = null) =
        hash(source, name, onProgress)

    suspend fun verifyHashesAgainstDat(actual: IsoHashes, datFile: File) =
        verifyHashes(actual, parseHashReferences(datFile))

    suspend fun renameIsoWithSidecars(isoFile: File, newName: String) = renameWithSidecars(isoFile, newName)

    suspend fun exportIsoSidecars(inspection: IsoInspection, isoFile: File, includePic1: Boolean = false,
                                  includeTitleCover: Boolean = false, jpeg: ByteArray? = null) =
        exportSidecars(inspection, isoFile, includePic1, includeTitleCover, jpeg)

    suspend fun splitBigFile666(source: File, outputBase: File = source, maxPartBytes: Long = FAT32_ISO_SPLIT_SIZE) =
        splitBigFile(source, outputBase, maxPartBytes)

    suspend fun joinBigFile666(first: File, destination: File = File(first.parentFile, first.name.dropLast(6))) =
        joinBigFile(first, destination)

    fun newSplitSink(base: File, maxPartBytes: Long): ChunkedOutputSink = NewPartsSink(base, maxPartBytes)

    companion object {
        const val gameRoot = DISC_ROOT_DIR
        const val gameLicensePath = GAME_LIC_PATH
    }

    private suspend fun <T> cancellable(block: (CancellationToken) -> T): T = coroutineScope {
        val token = AtomicCancellationToken()
        val handle = coroutineContext[Job]?.invokeOnCompletion(onCancelling = true, invokeImmediately = true) { cause ->
            if (cause != null) token.cancel()
        }
        try {
            withContext(ioDispatcher) { block(token) }
        } catch (e: TaskCancelledException) {
            throw CancellationException(e.message ?: "Operação cancelada").apply { initCause(e) }
        } finally {
            handle?.dispose()
        }
    }

    private fun forward(onProgress: ((IsoKitProgress) -> Unit)?): TaskProgressListener? =
        onProgress?.let { cb -> TaskProgressListener { p -> cb(IsoKitProgress.from(p)) } }

    private fun <T> eventFlow(block: (CancellationToken, TaskProgressListener) -> T): Flow<IsoKitEvent<T>> =
        channelFlow {
            val token = AtomicCancellationToken()
            val handle = coroutineContext[Job]?.invokeOnCompletion(onCancelling = true, invokeImmediately = true) { cause ->
                if (cause != null) token.cancel()
            }
            try {
                val result = withContext(ioDispatcher) {
                    block(token, TaskProgressListener { p ->
                        trySend(IsoKitEvent.ProgressUpdate(IsoKitProgress.from(p)))
                    })
                }
                send(IsoKitEvent.Completed(result))
            } catch (e: CancellationException) {
                token.cancel()
                throw e
            } catch (e: TaskCancelledException) {
                token.cancel()
                throw CancellationException(e.message ?: "Operação cancelada").apply { initCause(e) }
            } catch (t: Throwable) {
                send(IsoKitEvent.Failed(t))
            } finally {
                handle?.dispose()
            }
        }.buffer(64, BufferOverflow.DROP_OLDEST)
}

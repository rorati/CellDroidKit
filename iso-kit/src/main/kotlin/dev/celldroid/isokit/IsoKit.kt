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

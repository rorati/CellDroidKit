package dev.celldroid.plugins

import dev.celldroid.core.archive.ArchiveFormat
import dev.celldroid.core.archive.MultiArchiveEntryInfo
import dev.celldroid.core.archive.MultiArchiveExtractResult
import dev.celldroid.core.archive.MultiArchiveInspectionResult
import dev.celldroid.core.archive.MultiFormatArchiveTools
import dev.celldroid.core.cheats.ArtemisCheatEntry
import dev.celldroid.core.cheats.ArtemisNclDocument
import dev.celldroid.core.cheats.ArtemisNclTools
import dev.celldroid.core.cheats.NclValidationReport
import dev.celldroid.core.crypto.BatchHashVerifier
import dev.celldroid.core.crypto.BatchHashVerifyReport
import dev.celldroid.core.crypto.HashManifestEntry
import dev.celldroid.core.crypto.HashManifestKind
import dev.celldroid.core.crypto.MultiChecksumResult
import dev.celldroid.core.io.DirectoryExtractionTarget
import dev.celldroid.core.io.ExtractionTarget
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.withContext
import java.io.File

class MultiArchivePlugin(
    private val ioDispatcher: CoroutineDispatcher = Dispatchers.IO,
) : ConsolePlugin {
    override val descriptor = ConsolePluginDescriptor(
        id = ConsolePluginId.MULTI_ARCHIVE,
        subtitle = "Inspeção e extração segura de arquivos compactados ZIP, 7-Zip e RAR (RAR4/RAR5 STORE)",
        supportedExtensions = setOf("zip", "7z", "rar"),
        capabilities = setOf("archive.detect", "archive.inspect", "archive.extract"),
    )

    suspend fun detectFormat(file: File): ArchiveFormat = withContext(ioDispatcher) {
        MultiFormatArchiveTools.detectFormat(file)
    }

    suspend fun inspect(file: File, password: String? = null): MultiArchiveInspectionResult = withContext(ioDispatcher) {
        MultiFormatArchiveTools.inspect(file, password)
    }

    suspend fun extractToDirectory(
        file: File,
        outputDir: File,
        predicate: ((MultiArchiveEntryInfo) -> Boolean)? = null,
        flattenToRoot: Boolean = false,
        password: String? = null,
        skipUnsupportedCompression: Boolean = false,
        onProgress: ((PluginExecutionEvent.Progress) -> Unit)? = null,
    ): MultiArchiveExtractResult = extractToTarget(
        file = file,
        target = DirectoryExtractionTarget(outputDir),
        predicate = predicate,
        flattenToRoot = flattenToRoot,
        password = password,
        skipUnsupportedCompression = skipUnsupportedCompression,
        onProgress = onProgress,
    )

    suspend fun extractToTarget(
        file: File,
        target: ExtractionTarget,
        predicate: ((MultiArchiveEntryInfo) -> Boolean)? = null,
        flattenToRoot: Boolean = false,
        password: String? = null,
        skipUnsupportedCompression: Boolean = false,
        onProgress: ((PluginExecutionEvent.Progress) -> Unit)? = null,
    ): MultiArchiveExtractResult = runCancellablePluginOp(ioDispatcher, onProgress) { token, listener ->
        MultiFormatArchiveTools.extract(
            file = file,
            target = target,
            predicate = predicate,
            flattenToRoot = flattenToRoot,
            password = password,
            skipUnsupportedCompression = skipUnsupportedCompression,
            cancellation = token,
            listener = listener,
        )
    }

    fun extractToDirectoryFlow(
        file: File,
        outputDir: File,
        predicate: ((MultiArchiveEntryInfo) -> Boolean)? = null,
        flattenToRoot: Boolean = false,
        password: String? = null,
        skipUnsupportedCompression: Boolean = false,
    ): Flow<PluginExecutionEvent<MultiArchiveExtractResult>> = pluginEventFlow(ioDispatcher) { onProgress ->
        extractToDirectory(file, outputDir, predicate, flattenToRoot, password, skipUnsupportedCompression, onProgress)
    }
}

class ChecksumAndCheatPlugin(
    private val ioDispatcher: CoroutineDispatcher = Dispatchers.IO,
) : ConsolePlugin {
    override val descriptor = ConsolePluginDescriptor(
        id = ConsolePluginId.CHECKSUM_AND_CHEATS,
        subtitle = "Verificação e geração de checksums em lote (.sfv/.md5/.sha1/.sha256) e editor Artemis (.ncl)",
        supportedExtensions = setOf("sfv", "md5", "sha1", "sha256", "sha2", "ncl"),
        capabilities = setOf("checksum.verify", "checksum.generate", "checksum.all", "cheat.parse", "cheat.edit", "cheat.validate"),
    )

    suspend fun verifyDirectory(
        manifestFile: File,
        baseDir: File = manifestFile.absoluteFile.parentFile ?: File("."),
        forcedKind: HashManifestKind? = null,
        onProgress: ((PluginExecutionEvent.Progress) -> Unit)? = null,
    ): BatchHashVerifyReport = runCancellablePluginOp(ioDispatcher, onProgress) { token, listener ->
        BatchHashVerifier.verifyDirectory(manifestFile, baseDir, forcedKind, token, listener)
    }

    fun verifyDirectoryFlow(
        manifestFile: File,
        baseDir: File = manifestFile.absoluteFile.parentFile ?: File("."),
        forcedKind: HashManifestKind? = null,
    ): Flow<PluginExecutionEvent<BatchHashVerifyReport>> = pluginEventFlow(ioDispatcher) { onProgress ->
        verifyDirectory(manifestFile, baseDir, forcedKind, onProgress)
    }

    suspend fun generateManifest(
        files: List<File>,
        baseDir: File,
        outputFile: File,
        kind: HashManifestKind,
        onProgress: ((PluginExecutionEvent.Progress) -> Unit)? = null,
    ): List<HashManifestEntry> = runCancellablePluginOp(ioDispatcher, onProgress) { token, listener ->
        BatchHashVerifier.generateManifest(files, baseDir, outputFile, kind, token, listener)
    }

    suspend fun computeAllChecksums(
        file: File,
        onProgress: ((PluginExecutionEvent.Progress) -> Unit)? = null,
    ): MultiChecksumResult = runCancellablePluginOp(ioDispatcher, onProgress) { token, listener ->
        BatchHashVerifier.computeFileChecksums(file, token, listener)
    }

    suspend fun parseNcl(text: String): Pair<ArtemisNclDocument, NclValidationReport> =
        withContext(ioDispatcher) { ArtemisNclTools.parse(text) }

    suspend fun parseNclFile(file: File): Pair<ArtemisNclDocument, NclValidationReport> =
        withContext(ioDispatcher) { ArtemisNclTools.parseFile(file) }

    fun validateNcl(doc: ArtemisNclDocument): NclValidationReport = ArtemisNclTools.validate(doc)

    fun toggleCheat(doc: ArtemisNclDocument, cheatName: String, enabled: Boolean): ArtemisNclDocument =
        ArtemisNclTools.setCheatEnabled(doc, cheatName, enabled)

    fun upsertCheat(doc: ArtemisNclDocument, entry: ArtemisCheatEntry): ArtemisNclDocument =
        ArtemisNclTools.addOrReplaceCheat(doc, entry)

    fun removeCheat(doc: ArtemisNclDocument, cheatName: String): ArtemisNclDocument =
        ArtemisNclTools.removeCheat(doc, cheatName)

    fun formatNcl(doc: ArtemisNclDocument): String = ArtemisNclTools.format(doc)

    suspend fun writeNcl(file: File, doc: ArtemisNclDocument) = withContext(ioDispatcher) {
        ArtemisNclTools.writeAtomic(file, doc)
    }
}

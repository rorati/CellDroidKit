package dev.celldroid.plugins

import dev.celldroid.core.crypto.JvmPkgCryptoEngine
import dev.celldroid.core.crypto.PkgCryptoEngine
import dev.celldroid.core.io.DirectoryExtractionTarget
import dev.celldroid.core.io.ExtractionTarget
import dev.celldroid.core.media.PackageExtraMediaTools
import dev.celldroid.core.media.PackageMediaInspection
import dev.celldroid.core.media.PkgMediaBundleReport
import dev.celldroid.core.service.PackResult
import dev.celldroid.core.theme.P3tExtractResult
import dev.celldroid.core.theme.P3tInspectionResult
import dev.celldroid.core.theme.P3tThemeTools
import dev.celldroid.core.trophy.TrophyConfigMetadata
import dev.celldroid.core.trophy.TrophyTrpExtractResult
import dev.celldroid.core.trophy.TrophyTrpInputEntry
import dev.celldroid.core.trophy.TrophyTrpInspectionResult
import dev.celldroid.core.trophy.TrophyTrpTools
import java.io.File
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.withContext

class ThemeAndMediaPlugin(
    private val ioDispatcher: CoroutineDispatcher = Dispatchers.IO,
) : ConsolePlugin {
    override val descriptor = ConsolePluginDescriptor(
        id = ConsolePluginId.THEME_AND_MEDIA,
        subtitle = "Instaladores e extração de temas (.p3t) e inspeção leve de mídia (PNG, AT3 e PAM)",
        supportedExtensions = setOf("p3t", "png", "at3", "pam"),
        capabilities = setOf("theme.inspect", "theme.buildInstallerPkg", "theme.extract", "media.inspectFile", "media.inspectPkg"),
    )

    suspend fun inspectTheme(p3tFile: File): P3tInspectionResult = withContext(ioDispatcher) {
        P3tThemeTools.inspect(p3tFile)
    }

    suspend fun buildThemeInstallerPkg(
        p3tFile: File,
        outputPkgFile: File,
        finalized: Boolean = false,
        onProgress: ((PluginExecutionEvent.Progress) -> Unit)? = null,
    ): PackResult = runCancellablePluginOp(ioDispatcher, onProgress) { token, listener ->
        P3tThemeTools.buildThemeInstallerPkg(p3tFile, outputPkgFile, finalized = finalized, cancellation = token, listener = listener)
    }

    suspend fun extractTheme(
        p3tFile: File,
        outputDir: File,
        onProgress: ((PluginExecutionEvent.Progress) -> Unit)? = null,
    ): P3tExtractResult = runCancellablePluginOp(ioDispatcher, onProgress) { token, listener ->
        P3tThemeTools.extract(p3tFile, outputDir, token, listener)
    }

    fun extractThemeFlow(p3tFile: File, outputDir: File): Flow<PluginExecutionEvent<P3tExtractResult>> =
        pluginEventFlow(ioDispatcher) { onProgress -> extractTheme(p3tFile, outputDir, onProgress) }

    suspend fun inspectMediaFile(file: File, slotName: String = file.name): PackageMediaInspection =
        withContext(ioDispatcher) { PackageExtraMediaTools.inspectFile(file, slotName) }

    suspend fun inspectPackageMedia(pkgFile: File): PkgMediaBundleReport =
        withContext(ioDispatcher) { PackageExtraMediaTools.inspectPkgMedia(pkgFile) }
}

class TrophyPlugin(
    private val engine: PkgCryptoEngine = JvmPkgCryptoEngine(),
    private val ioDispatcher: CoroutineDispatcher = Dispatchers.IO,
) : ConsolePlugin {
    override val descriptor = ConsolePluginDescriptor(
        id = ConsolePluginId.TROPHY_INSPECTOR,
        subtitle = "Inspeção, leitura e montagem de arquivos TROPHY.TRP e configurações de troféus",
        supportedExtensions = setOf("trp", "sfm"),
        capabilities = setOf("trophy.inspect", "trophy.readEntry", "trophy.extract", "trophy.build", "trophy.parseConfig", "trophy.encodeConfig"),
    )

    suspend fun inspect(trpFile: File): TrophyTrpInspectionResult = withContext(ioDispatcher) {
        TrophyTrpTools.inspect(trpFile)
    }

    suspend fun readEntryBytes(trpFile: File, entryName: String): ByteArray = withContext(ioDispatcher) {
        TrophyTrpTools.readEntryBytes(trpFile, entryName)
    }

    suspend fun extractAll(
        trpFile: File,
        outputDir: File,
        onProgress: ((PluginExecutionEvent.Progress) -> Unit)? = null,
    ): TrophyTrpExtractResult = extractToTarget(trpFile, DirectoryExtractionTarget(outputDir), onProgress)

    suspend fun extractToTarget(
        trpFile: File,
        target: ExtractionTarget,
        onProgress: ((PluginExecutionEvent.Progress) -> Unit)? = null,
    ): TrophyTrpExtractResult = runCancellablePluginOp(ioDispatcher, onProgress) { token, listener ->
        TrophyTrpTools.extractToTarget(trpFile, target, token, listener)
    }

    fun extractAllFlow(trpFile: File, outputDir: File): Flow<PluginExecutionEvent<TrophyTrpExtractResult>> =
        pluginEventFlow(ioDispatcher) { onProgress -> extractAll(trpFile, outputDir, onProgress) }

    suspend fun build(
        entries: List<TrophyTrpInputEntry>,
        outputFile: File,
        version: Int = 2,
        onProgress: ((PluginExecutionEvent.Progress) -> Unit)? = null,
    ): TrophyTrpInspectionResult = runCancellablePluginOp(ioDispatcher, onProgress) { token, listener ->
        TrophyTrpTools.build(entries, outputFile, version, engine, token, listener)
    }

    fun encodeConfigSfm(metadata: TrophyConfigMetadata): String = TrophyTrpTools.encodeConfigSfm(metadata)

    fun parseConfigSfm(xml: String): TrophyConfigMetadata = TrophyTrpTools.parseConfigSfm(xml)
}

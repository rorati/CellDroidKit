package dev.celldroid.plugins

import dev.celldroid.core.crypto.JvmPkgCryptoEngine
import dev.celldroid.core.crypto.PkgCryptoEngine
import dev.celldroid.core.license.ExdataPkgPlan
import dev.celldroid.core.license.ExdataPkgPlanner
import dev.celldroid.core.license.LicenseMatchReport
import dev.celldroid.core.license.LicenseMatcher
import dev.celldroid.core.license.RapFile
import dev.celldroid.core.license.RapScanReport
import dev.celldroid.core.license.RapTools
import dev.celldroid.core.license.RifInfo
import dev.celldroid.core.license.RifInspector
import dev.celldroid.core.service.PackResult
import dev.celldroid.core.updates.TitleUpdateChecker
import dev.celldroid.core.updates.TitleUpdateLookupResult
import dev.celldroid.core.updates.TitleUpdateManifest
import dev.celldroid.core.updates.TitleUpdatePackage
import dev.celldroid.core.updates.UpdateVerifyResult
import dev.celldroid.pkgkit.PkgKit
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.withContext
import java.io.File

class LicensePlugin(
    private val pkgKit: PkgKit,
    private val ioDispatcher: CoroutineDispatcher = Dispatchers.IO,
) : ConsolePlugin {
    override val descriptor = ConsolePluginDescriptor(
        id = ConsolePluginId.LICENSE_MANAGER,
        subtitle = "Leitura, geração de arquivos de ativação e pareamento com pacotes instaláveis",
        supportedExtensions = setOf("rap", "rif", "edat", "dat"),
        capabilities = setOf("rap.parse", "rap.write", "rif.inspect", "license.pair", "exdata.pack"),
    )

    suspend fun parseRapFile(file: File): RapFile = withContext(ioDispatcher) { RapTools.parseRapFile(file) }

    suspend fun createRapFromHex(contentId: String, hexKey: String): RapFile = withContext(ioDispatcher) {
        RapTools.parseRap(contentId, RapTools.parseHexKey(hexKey))
    }

    suspend fun writeRap(rap: RapFile, outputDir: File): File = withContext(ioDispatcher) {
        RapTools.writeRap(rap, outputDir)
    }

    suspend fun scanRapDirectory(dir: File): RapScanReport = withContext(ioDispatcher) {
        RapTools.scanRapDirectory(dir)
    }

    suspend fun inspectRif(file: File): RifInfo = withContext(ioDispatcher) {
        RifInspector.inspectFile(file)
    }

    suspend fun pairPackagesAndLicenses(pkgFiles: List<File>, licenseDir: File): LicenseMatchReport =
        withContext(ioDispatcher) { LicenseMatcher.pairPackagesAndLicenses(pkgFiles, licenseDir) }

    suspend fun planExdataPackage(
        rapFiles: List<File> = emptyList(),
        rifFiles: List<File> = emptyList(),
        actDatFile: File? = null,
        extraExdataFiles: List<File> = emptyList(),
        userId: String = "00000001",
        contentId: String? = null,
    ): ExdataPkgPlan = withContext(ioDispatcher) {
        ExdataPkgPlanner.buildExdataEntries(rapFiles, rifFiles, actDatFile, extraExdataFiles, userId, contentId)
    }

    suspend fun buildExdataPackage(
        plan: ExdataPkgPlan,
        outputFile: File,
        onProgress: ((PluginExecutionEvent.Progress) -> Unit)? = null,
    ): PackResult = pkgKit.packEntries(
        entries = plan.entries,
        outputFile = outputFile,
        options = plan.suggestedOptions,
        onProgress = onProgress?.let { cb ->
            { p -> cb(PluginExecutionEvent.Progress(p.stage.name, p.bytesProcessed, p.totalBytes, p.currentItem)) }
        },
    )

    fun buildExdataPackageFlow(
        plan: ExdataPkgPlan,
        outputFile: File,
    ): Flow<PluginExecutionEvent<PackResult>> =
        pkgKit.packEntriesFlow(plan.entries, outputFile, plan.suggestedOptions).toPluginEvents()
}

class TitleUpdatePlugin(
    private val ioDispatcher: CoroutineDispatcher = Dispatchers.IO,
    private val engine: PkgCryptoEngine = JvmPkgCryptoEngine(),
) : ConsolePlugin {
    override val descriptor = ConsolePluginDescriptor(
        id = ConsolePluginId.TITLE_UPDATES,
        subtitle = "Consulta de atualizações por identificador e validação de integridade SHA-1",
        supportedExtensions = setOf("xml", "pkg"),
        capabilities = setOf("updates.query", "updates.parseXml", "updates.verifyPkg"),
    )

    fun normalizeTitleId(raw: String): String = TitleUpdateChecker.normalizeTitleId(raw)

    fun buildUpdateXmlUrl(titleId: String): String = TitleUpdateChecker.buildUpdateXmlUrl(titleId)

    fun parseXml(xmlContent: String, fallbackTitleId: String = ""): TitleUpdateManifest =
        TitleUpdateChecker.parseXml(xmlContent, fallbackTitleId)

    suspend fun checkUpdates(
        titleId: String,
        timeoutMs: Int = 10_000,
        transport: ((String) -> Pair<Int, String>)? = null,
    ): TitleUpdateLookupResult = withContext(ioDispatcher) {
        TitleUpdateChecker.checkUpdates(titleId, timeoutMs, transport)
    }

    suspend fun verifyDownloadedUpdatePkg(
        pkgFile: File,
        expected: TitleUpdatePackage,
        onProgress: ((PluginExecutionEvent.Progress) -> Unit)? = null,
    ): UpdateVerifyResult = runCancellablePluginOp(ioDispatcher, onProgress) { token, listener ->
        TitleUpdateChecker.verifyDownloadedUpdatePkg(pkgFile, expected, engine, token, listener)
    }

    fun verifyDownloadedUpdatePkgFlow(
        pkgFile: File,
        expected: TitleUpdatePackage,
    ): Flow<PluginExecutionEvent<UpdateVerifyResult>> = pluginEventFlow(ioDispatcher) { onProgress ->
        verifyDownloadedUpdatePkg(pkgFile, expected, onProgress)
    }
}

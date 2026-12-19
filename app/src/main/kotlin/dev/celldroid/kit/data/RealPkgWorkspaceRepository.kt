package dev.celldroid.kit.data

import android.content.Context
import android.content.Intent
import dev.celldroid.core.crypto.UserKeyVault
import dev.celldroid.isokit.*
import dev.celldroid.kit.net.FtpTargetConfig
import android.net.Uri
import dev.celldroid.kit.integration.WebmanBridge
import dev.celldroid.kit.media.MediaGenerateResult
import dev.celldroid.kit.media.MediaScaleMode
import dev.celldroid.kit.media.PackageMediaPreset
import dev.celldroid.kit.model.PkgIntegrityState
import dev.celldroid.kit.model.PkgOutputMode
import dev.celldroid.kit.model.PkgPackProfile
import dev.celldroid.kit.model.PkgSummaryUi
import dev.celldroid.kit.model.SfoFieldUi
import dev.celldroid.kit.service.PkgTaskCoordinator
import dev.celldroid.kit.storage.StorageAccessManager
import dev.celldroid.core.catalog.CatalogTabTarget
import dev.celldroid.core.crypto.FileDigestResult
import dev.celldroid.core.crypto.PkgCryptoConstants
import dev.celldroid.core.io.SeekableByteSource
import dev.celldroid.core.net.LanCatalogServerState
import dev.celldroid.core.net.LanLogEntry
import dev.celldroid.core.net.LanSendResult
import dev.celldroid.core.self.BinaryInspection
import dev.celldroid.core.self.FselfExtractResult
import dev.celldroid.core.self.SelfBuildOptions
import dev.celldroid.core.service.AtomicCancellationToken
import dev.celldroid.core.service.HardwareStateProvider
import dev.celldroid.core.service.JvmHardwareStateProvider
import dev.celldroid.core.service.LibraryScanReport
import dev.celldroid.core.service.LibraryScanner
import dev.celldroid.core.service.MergeOptions
import dev.celldroid.core.service.PackResult
import dev.celldroid.core.service.PkgBatchReport
import dev.celldroid.core.service.PkgCompatibilityAudit
import dev.celldroid.core.service.PkgDiffReport
import dev.celldroid.core.service.PkgExecutionProfile
import dev.celldroid.core.service.PkgInspection
import dev.celldroid.core.service.PkgMergePlan
import dev.celldroid.core.service.PkgMergeResult
import dev.celldroid.core.service.PkgMultiPartPackResult
import dev.celldroid.core.service.PkgPackPlan
import dev.celldroid.core.service.PkgVerificationReport
import dev.celldroid.core.service.PkgVirtualEntry
import dev.celldroid.core.service.RenamePreviewItem
import dev.celldroid.core.service.ResignResult
import dev.celldroid.core.service.ScannedLibraryItem
import dev.celldroid.core.service.TargetUnpackResult
import dev.celldroid.core.service.TaskProgress
import dev.celldroid.core.service.UnpackFolderNaming
import dev.celldroid.core.service.UnpackPreset
import dev.celldroid.core.service.UnpackResult
import dev.celldroid.core.sfo.SfoDocument
import dev.celldroid.core.sfo.SfoPresetKind
import dev.celldroid.core.sfo.SfoTemplateFactory
import dev.celldroid.core.zip.ZipExtractResult
import dev.celldroid.core.zip.ZipInspectionResult
import dev.celldroid.core.zip.ZipPackResult
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.StateFlow
import java.io.File

/**
 * Repositório real do PKG Studio: liga o `:core-pkg` e o `:iso-kit` ao armazenamento
 * local e USB OTG / FAT32 via SAF, mídia, SFO, FSELF e fila de tarefas.
 */
class RealPkgWorkspaceRepository(
    preferencesStore: PkgPreferencesStore,
    storageAccessManager: StorageAccessManager,
    cryptoProvider: PkgCryptoProvider,
    taskCoordinator: PkgTaskCoordinator,
    webmanBridge: WebmanBridge? = null,
    ioDispatcher: CoroutineDispatcher = Dispatchers.IO,
    hardwareStateProvider: HardwareStateProvider = JvmHardwareStateProvider,
    appContext: Context? = null,
    userKeyVault: UserKeyVault? = null,
) {
    private val runtime = WorkspaceRuntime(
        preferencesStore = preferencesStore,
        storageAccessManager = storageAccessManager,
        cryptoProvider = cryptoProvider,
        taskCoordinator = taskCoordinator,
        webmanBridge = webmanBridge,
        ioDispatcher = ioDispatcher,
        hardwareStateProvider = hardwareStateProvider,
        appContext = appContext,
    )

    private val sdkLan = SdkAndLanDelegate(runtime)
    private val pkgOps = PkgOperationsDelegate(runtime, sdkLan)
    private val sfoMedia = SfoAndMediaDelegate(runtime)
    private val isoOps = IsoOperationsDelegate(runtime, userKeyVault)
    val recentIsoPaths = isoOps.recentIsoPaths
    private val libraryDrive = LibraryAndDriveDelegate(runtime)

    val isoInspection: StateFlow<RealIsoInspectionState?> = isoOps.isoInspection
    val inspection: StateFlow<RealPkgInspectionState?> = pkgOps.inspection
    val packageAudit: StateFlow<PkgCompatibilityAudit?> = pkgOps.packageAudit
    val packageHashes: StateFlow<FileDigestResult?> = pkgOps.packageHashes
    val hashesByPath: StateFlow<Map<String, FileDigestResult>> = pkgOps.hashesByPath
    val libraryScan: StateFlow<LibraryScanReport?> = libraryDrive.libraryScan
    val zipInspection: StateFlow<ZipInspectionResult?> = libraryDrive.zipInspection
    val lanCatalogState: StateFlow<LanCatalogServerState> = libraryDrive.lanCatalogState
    val integrityStates: StateFlow<Map<String, PkgIntegrityState>> = pkgOps.integrityStates
    val lastVerification: StateFlow<PkgVerificationReport?> = pkgOps.lastVerification
    val verificationsByPath: StateFlow<Map<String, PkgVerificationReport>> = pkgOps.verificationsByPath
    val folderDraft: StateFlow<PkgFolderDraft?> = pkgOps.folderDraft
    val sfoEditor: StateFlow<SfoEditorState?> = sfoMedia.sfoEditor
    val activeExecutionProfile: StateFlow<PkgExecutionProfile?> = runtime.activeExecutionProfile

    val activeTask get() = runtime.taskCoordinator.activeTask
    val activeTaskMetrics get() = runtime.taskCoordinator.activeMetrics
    val lastFinishedTask get() = runtime.taskCoordinator.lastFinishedTask
    val taskHistory get() = runtime.preferencesStore.taskHistory
    val recentPackagePaths get() = runtime.preferencesStore.recentPackagePaths
    val preferences get() = runtime.preferencesStore.preferences
    val telemetrySamples: StateFlow<Long> = runtime.telemetrySamples

    val lanLogs: StateFlow<List<LanLogEntry>> = sdkLan.lanLogs
    val isLanLogRunning: StateFlow<Boolean> = sdkLan.isLanLogRunning
    val lanLogBoundPort: StateFlow<Int> = sdkLan.lanLogBoundPort
    val lanLogError: StateFlow<String?> = sdkLan.lanLogError

    suspend fun loadTelemetry() = runtime.loadTelemetry()

    suspend fun resetTelemetry() = runtime.resetTelemetry()

    fun hardwareSummary(isDebugBuild: Boolean): String = runtime.hardwareSummary(isDebugBuild)

    // ------------------------------------------------------------------ Pacotes PKG e FAT32

    suspend fun inspectPackage(file: File): RealPkgInspectionState = pkgOps.inspectPackage(file)

    suspend fun inspectPackage(
        source: SeekableByteSource,
        displayName: String,
        displayPath: String,
    ): RealPkgInspectionState = pkgOps.inspectPackage(source, displayName, displayPath)

    fun clearInspection() = pkgOps.clearInspection()

    suspend fun verifyPackage(file: File, verifyHanSignature: Boolean = true): PkgVerificationReport =
        pkgOps.verifyPackage(file, verifyHanSignature)

    suspend fun unpackPackage(
        pkgFile: File,
        outDir: File,
        selectedPaths: Set<String>? = null,
        preset: UnpackPreset = UnpackPreset.ALL,
    ): UnpackResult = pkgOps.unpackPackage(pkgFile, outDir, selectedPaths, preset)

    suspend fun packMultiPartFolder(
        sourceDir: File,
        outputBaseFile: File,
        request: PkgPackRequest = PkgPackRequest(),
        maxPkgBytes: Long = dev.celldroid.core.service.PkgFolderChunkPlanner.DEFAULT_MAX_PKG_BYTES,
    ): PkgMultiPartPackResult = pkgOps.packMultiPartFolder(sourceDir, outputBaseFile, request, maxPkgBytes)

    suspend fun packAtomicEdatOrLicense(
        files: List<File>,
        outputFile: File,
        kind: AtomicPackageKind,
        finalized: Boolean,
        userId: String = "00000001",
    ): PackResult = pkgOps.packAtomicEdatOrLicense(files, outputFile, kind, finalized, userId)

    suspend fun loadFolderDraft(sourceDir: File): PkgFolderDraft = pkgOps.loadFolderDraft(sourceDir)

    suspend fun previewPack(
        draft: PkgFolderDraft,
        profile: PkgPackProfile,
        mode: PkgOutputMode,
        outputDir: String,
        splitFat32: Boolean,
    ): Pair<PkgPackPlan?, PkgExecutionProfile?> =
        pkgOps.previewPack(draft, profile, mode, outputDir, splitFat32)

    suspend fun packFolder(
        sourceDir: File,
        outputFile: File,
        request: PkgPackRequest = PkgPackRequest(),
    ): PackResult = pkgOps.packFolder(sourceDir, outputFile, request)

    suspend fun resignPackage(
        sourceFile: File,
        outputFile: File,
        targetMode: PkgOutputMode,
        splitFat32: Boolean = false,
        maxPartBytes: Long = PkgCryptoConstants.FAT32_SAFE_SPLIT_SIZE,
    ): ResignResult = pkgOps.resignPackage(sourceFile, outputFile, targetMode, splitFat32, maxPartBytes)

    suspend fun patchPackage(
        sourceFile: File,
        outputFile: File,
        replacements: List<PkgVirtualEntry> = emptyList(),
        removals: Set<String> = emptySet(),
    ): PackResult = pkgOps.patchPackage(sourceFile, outputFile, replacements, removals)

    suspend fun comparePackages(pkgA: File, pkgB: File): PkgDiffReport = pkgOps.comparePackages(pkgA, pkgB)

    suspend fun comparePackageRefs(
        firstPathOrUri: String,
        secondPathOrUri: String,
        firstTreeUri: Uri? = null,
        secondTreeUri: Uri? = null,
    ): PkgDiffReport = pkgOps.comparePackageRefs(firstPathOrUri, secondPathOrUri, firstTreeUri, secondTreeUri)

    suspend fun planMergePackages(
        sourcePackages: List<File>,
        options: MergeOptions = MergeOptions(),
    ): PkgMergePlan = pkgOps.planMergePackages(sourcePackages, options)

    suspend fun mergePackages(
        sourcePackages: List<File>,
        outputFile: File,
        options: MergeOptions = MergeOptions(),
    ): PkgMergeResult = pkgOps.mergePackages(sourcePackages, outputFile, options)

    suspend fun mergePackagesToSafTree(
        sourcePackages: List<File>,
        outputTreeUri: Uri,
        outputName: String,
        options: MergeOptions = MergeOptions(),
    ): PkgMergeResult = pkgOps.mergePackagesToSafTree(sourcePackages, outputTreeUri, outputName, options)

    suspend fun batchVerifyFolder(dir: File): PkgBatchReport<PkgVerificationReport> =
        pkgOps.batchVerifyFolder(dir)

    suspend fun batchResignFolder(
        dir: File,
        outputDir: File,
        targetMode: PkgOutputMode,
    ): PkgBatchReport<ResignResult> = pkgOps.batchResignFolder(dir, outputDir, targetMode)

    suspend fun batchUnpackFolder(
        dir: File,
        outputDir: File,
        preset: UnpackPreset = UnpackPreset.ALL,
        naming: UnpackFolderNaming = UnpackFolderNaming.PACKAGE_NAME,
        cumulativeIntoSingleFolder: Boolean = false,
    ): PkgBatchReport<UnpackResult> = pkgOps.batchUnpackFolder(dir, outputDir, preset, naming, cumulativeIntoSingleFolder)

    suspend fun auditCurrentPackage(): PkgCompatibilityAudit? = pkgOps.auditCurrentPackage()

    suspend fun computeCurrentPackageHashes(): FileDigestResult = pkgOps.computeCurrentPackageHashes()

    suspend fun splitFat32(
        source: File,
        outputBase: File = source,
        maxPartBytes: Long = PkgCryptoConstants.FAT32_SAFE_SPLIT_SIZE,
        deleteSourceAfter: Boolean = false,
    ): List<File> = pkgOps.splitFat32(source, outputBase, maxPartBytes, deleteSourceAfter)

    suspend fun joinFat32(
        firstPart: File,
        destination: File = defaultJoinDestination(firstPart),
    ): File = pkgOps.joinFat32(firstPart, destination)

    fun cancelActiveTask(): Boolean = runtime.taskCoordinator.cancelActiveTask()

    fun buildShareOrInstallIntent(
        pkgFile: File,
        contentId: String,
        titleId: String,
        isFat32Split: Boolean = false,
        partsCount: Int = 1,
    ): Intent = pkgOps.buildShareOrInstallIntent(pkgFile, contentId, titleId, isFat32Split, partsCount)

    fun buildShareOrInstallIntent(summary: PkgSummaryUi): Intent = pkgOps.buildShareOrInstallIntent(summary)

    suspend fun verifyPackageUri(
        docUri: Uri,
        displayName: String,
        treeUri: Uri? = null,
        verifyHanSignature: Boolean = true,
    ): PkgVerificationReport = pkgOps.verifyPackageUri(docUri, displayName, treeUri, verifyHanSignature)

    suspend fun unpackPackageFileToSafTree(
        pkgFile: File,
        targetTreeUri: Uri,
        folderName: String,
        selectedPaths: Set<String>? = null,
        preset: UnpackPreset = UnpackPreset.ALL,
    ): TargetUnpackResult = pkgOps.unpackPackageFileToSafTree(pkgFile, targetTreeUri, folderName, selectedPaths, preset)

    suspend fun unpackPackageUriToSafTree(
        docUri: Uri,
        displayName: String,
        targetTreeUri: Uri,
        folderName: String,
        selectedPaths: Set<String>? = null,
        sourceTreeUri: Uri? = null,
        preset: UnpackPreset = UnpackPreset.ALL,
    ): TargetUnpackResult = pkgOps.unpackPackageUriToSafTree(
        docUri, displayName, targetTreeUri, folderName, selectedPaths, sourceTreeUri, preset,
    )

    suspend fun resignPackageFileToSafTree(
        sourceFile: File,
        outputTreeUri: Uri,
        outputName: String,
        targetMode: PkgOutputMode,
        splitFat32: Boolean = false,
        maxPartBytes: Long = PkgCryptoConstants.FAT32_SAFE_SPLIT_SIZE,
    ): ResignResult = pkgOps.resignPackageFileToSafTree(
        sourceFile, outputTreeUri, outputName, targetMode, splitFat32, maxPartBytes,
    )

    suspend fun resignPackageUriToSafTree(
        docUri: Uri,
        displayName: String,
        outputTreeUri: Uri,
        outputName: String,
        targetMode: PkgOutputMode,
        splitFat32: Boolean = false,
        sourceTreeUri: Uri? = null,
        maxPartBytes: Long = PkgCryptoConstants.FAT32_SAFE_SPLIT_SIZE,
    ): ResignResult = pkgOps.resignPackageUriToSafTree(
        docUri, displayName, outputTreeUri, outputName, targetMode, splitFat32, sourceTreeUri, maxPartBytes,
    )

    suspend fun packFolderToSafTree(
        sourceDir: File,
        outputTreeUri: Uri,
        outputName: String,
        request: PkgPackRequest = PkgPackRequest(),
    ): PackResult = pkgOps.packFolderToSafTree(sourceDir, outputTreeUri, outputName, request)

    suspend fun splitPkgToSafTree(
        sourceFile: File?,
        sourceUri: Uri?,
        sourceName: String,
        outputTreeUri: Uri,
        maxPartBytes: Long = PkgCryptoConstants.FAT32_SAFE_SPLIT_SIZE,
    ): List<String> = pkgOps.splitPkgToSafTree(sourceFile, sourceUri, sourceName, outputTreeUri, maxPartBytes)

    suspend fun joinSafPkgPartsToTree(
        partTreeUri: Uri,
        firstPartName: String,
        outputTreeUri: Uri,
        outputFileName: String,
        sourceDocUri: Uri? = null,
    ): String = pkgOps.joinSafPkgPartsToTree(partTreeUri, firstPartName, outputTreeUri, outputFileName, sourceDocUri)

    // ------------------------------------------------------------------ PARAM.SFO e Mídia

    fun editInspectedSfo(state: RealPkgInspectionState) = sfoMedia.editInspectedSfo(state)

    fun clearPackageEditor() = sfoMedia.clearPackageEditor()

    suspend fun loadSfo(sfoFile: File): SfoEditorState = sfoMedia.loadSfo(sfoFile)

    suspend fun loadSfoFromUri(uri: Uri, displayName: String): SfoEditorState = sfoMedia.loadSfoFromUri(uri, displayName)

    suspend fun saveSfo(sfoFile: File, document: SfoDocument): SfoSaveResult = sfoMedia.saveSfo(sfoFile, document)

    suspend fun saveSfoToUri(uri: Uri, fallbackFile: File, document: SfoDocument): Pair<SfoSaveResult, Boolean> =
        sfoMedia.saveSfoToUri(uri, fallbackFile, document)

    suspend fun importSfoXml(xmlFile: File): SfoEditorState = sfoMedia.importSfoXml(xmlFile)

    suspend fun importSfoXmlFromUri(uri: Uri, displayName: String): SfoEditorState =
        sfoMedia.importSfoXmlFromUri(uri, displayName)

    suspend fun exportSfoXml(document: SfoDocument, outputFile: File): File = sfoMedia.exportSfoXml(document, outputFile)

    suspend fun createSfoFromPreset(
        kind: SfoPresetKind,
        title: String,
        titleId: String,
        appVer: String = "01.00",
        version: String = "01.00",
        systemVersion: String = SfoTemplateFactory.DEFAULT_SYSTEM_VERSION,
        destinationFile: File? = null,
    ): SfoEditorState = sfoMedia.createSfoFromPreset(kind, title, titleId, appVer, version, systemVersion, destinationFile)

    suspend fun generatePackageMedia(
        sourceFile: File?,
        sourceUri: Uri?,
        preset: PackageMediaPreset,
        scaleMode: MediaScaleMode,
        localOutputDir: File?,
        safTreeUri: Uri?,
    ): MediaGenerateResult = sfoMedia.generatePackageMedia(sourceFile, sourceUri, preset, scaleMode, localOutputDir, safTreeUri)

    suspend fun exportInspectionMedia(
        bytes: ByteArray,
        fileName: String,
        localOutputDir: File?,
        safTreeUri: Uri?,
    ): String = sfoMedia.exportInspectionMedia(bytes, fileName, localOutputDir, safTreeUri)

    // ------------------------------------------------------------------ Ferramentas SDK (Binários / Homebrew / LAN)

    suspend fun inspectBinaryFile(file: File): BinaryInspection = sdkLan.inspectBinaryFile(file)

    suspend fun inspectPkgBinaryEntry(pkgFile: File, entryPath: String): BinaryInspection =
        sdkLan.inspectPkgBinaryEntry(pkgFile, entryPath)

    suspend fun inspectPkgBinaryEntry(source: SeekableByteSource, entryPath: String): BinaryInspection =
        sdkLan.inspectPkgBinaryEntry(source, entryPath)

    suspend fun buildFself(elfFile: File, outputFile: File, options: SelfBuildOptions): BinaryInspection =
        sdkLan.buildFself(elfFile, outputFile, options)

    suspend fun createHomebrewProject(request: HomebrewProjectRequest): HomebrewProjectResult =
        sdkLan.createHomebrewProject(request)

    suspend fun sendExecutableOverLan(
        host: String,
        port: Int,
        file: File,
        arguments: List<String>,
        compressWithZlib: Boolean,
        onProgress: (TaskProgress) -> Unit,
        cancellation: AtomicCancellationToken,
    ): LanSendResult = sdkLan.sendExecutableOverLan(host, port, file, arguments, compressWithZlib, onProgress, cancellation)

    fun startLanLogReceiver(port: Int) = sdkLan.startLanLogReceiver(port)

    suspend fun startLanLogReceiverAsync(port: Int) = sdkLan.startLanLogReceiverAsync(port)

    fun stopLanLogReceiver() = sdkLan.stopLanLogReceiver()

    suspend fun stopLanLogReceiverAsync() = sdkLan.stopLanLogReceiverAsync()

    fun clearLanLogs() = sdkLan.clearLanLogs()

    suspend fun exportLanLogs(outputDir: File): File = sdkLan.exportLanLogs(outputDir)

    suspend fun extractFselfToElf(inputFile: File, outputFile: File): FselfExtractResult =
        sdkLan.extractFselfToElf(inputFile, outputFile)

    suspend fun extractFselfUriToElf(inputUri: Uri, outputFile: File): FselfExtractResult =
        sdkLan.extractFselfUriToElf(inputUri, outputFile)

    suspend fun extractPkgBinaryToElf(
        pkgFile: File?,
        pkgUri: Uri?,
        entryPath: String,
        outputFile: File,
        treeUri: Uri? = null,
    ): FselfExtractResult = sdkLan.extractPkgBinaryToElf(pkgFile, pkgUri, entryPath, outputFile, treeUri)

    // ------------------------------------------------------------------ Estúdio ISO (:iso-kit)


    suspend fun parseIrd(irdFile: File) =
        isoOps.parseIrd(irdFile)

    suspend fun verifyIsoWithIrd(file: File, irdFile: File, key16: ByteArray? = null) =
        isoOps.verifyIsoWithIrd(file, irdFile, key16)

    suspend fun generateMinimalSfb(titleId: String, hybridFlag: String = "g") =
        isoOps.generateMinimalSfb(titleId, hybridFlag)

    suspend fun generateLicDat(titleId: String) =
        isoOps.generateLicDat(titleId)

    fun sanitizeWebmanName(name: String, allowExtendedAscii: Boolean = false) =
        isoOps.sanitizeWebmanName(name, allowExtendedAscii)

    suspend fun hashIso(uri: Uri, displayName: String, treeUri: Uri? = null) =
        isoOps.hashIso(uri, displayName, treeUri)

    suspend fun patchIsoSfoDocument(uri: Uri, newSfoBytes: ByteArray, safOutTreeUri: Uri, safOutName: String, treeUri: Uri? = null) =
        isoOps.patchIsoSfoDocument(uri, newSfoBytes, safOutTreeUri, safOutName, treeUri)

    suspend fun removeRecentIsoPath(path: String) =
        isoOps.removeRecentIsoPath(path)

    suspend fun clearRecentIsoPaths() =
        isoOps.clearRecentIsoPaths()

    suspend fun patchIsoStreaming(file: File, outputFile: File, replacements: Map<String, IsoTreeInput>, removals: Set<String>, key16: ByteArray? = null) =
        isoOps.patchIsoStreaming(file, outputFile, replacements, removals, key16)

    suspend fun shrinkIsoRemoveUpdate(file: File, outputFile: File, key16: ByteArray? = null) =
        isoOps.shrinkIsoRemoveUpdate(file, outputFile, key16)

    suspend fun detectHeaderKind(file: File) =
        isoOps.detectHeaderKind(file)

    suspend fun stripThreeK3yHeader(file: File, outputFile: File) =
        isoOps.stripThreeK3yHeader(file, outputFile)

    suspend fun generateIrdFromIso(file: File, outputFile: File, gameName: String? = null, data1: ByteArray = ByteArray(16), data2: ByteArray = ByteArray(16), pic: ByteArray = ByteArray(0x73)) =
        isoOps.generateIrdFromIso(file, outputFile, gameName, data1, data2, pic)

    suspend fun rebuildIsoWithIrd(sourceDir: File, ird: IrdDescriptor, outputFile: File, headerMode: IrdHeaderMode = IrdHeaderMode.PLAIN) =
        isoOps.rebuildIsoWithIrd(sourceDir, ird, outputFile, headerMode)

    suspend fun inspectPsarc(psarcFile: File) =
        isoOps.inspectPsarc(psarcFile)

    suspend fun extractPsarc(psarcFile: File, outDir: File, selectedPaths: Set<String>? = null, writeManifestFile: File? = null) =
        isoOps.extractPsarc(psarcFile, outDir, selectedPaths, writeManifestFile)

    suspend fun packPsarc(sourceDir: File, outputFile: File, compression: PsarcCompression = PsarcCompression.ZLIB, blockSize: Int = PsarcArchiveTools.DEFAULT_BLOCK_SIZE, flags: Int = PsarcArchiveTools.FLAG_RELATIVE, manifestFile: File? = null) =
        isoOps.packPsarc(sourceDir, outputFile, compression, blockSize, flags, manifestFile)

    suspend fun inspectMself(mselfFile: File) =
        isoOps.inspectMself(mselfFile)

    suspend fun extractMself(mselfFile: File, outDir: File, selectedPaths: Set<String>? = null, writeManifestFile: File? = null) =
        isoOps.extractMself(mselfFile, outDir, selectedPaths, writeManifestFile)

    suspend fun packMself(sourceDir: File, outputFile: File, formatVersion: Int = MselfContainerTools.DEFAULT_FORMAT_VERSION, alignment: Int = MselfContainerTools.DEFAULT_ALIGNMENT, manifestFile: File? = null) =
        isoOps.packMself(sourceDir, outputFile, formatVersion, alignment, manifestFile)

    suspend fun inspectCueOrBin(file: File) =
        isoOps.inspectCueOrBin(file)

    suspend fun inspectCon2Iso(file: File, isoFile: File? = file) =
        isoOps.inspectCon2Iso(file, isoFile)

    suspend fun inspectPortableImage(file: File) =
        isoOps.inspectPortableImage(file)

    suspend fun inspectSbi(sbiFile: File) =
        isoOps.inspectSbi(sbiFile)

    suspend fun mergeMultiTrackBinCue(cueFile: File, outputBinFile: File, outputCueFile: File) =
        isoOps.mergeMultiTrackBinCue(cueFile, outputBinFile, outputCueFile)

    suspend fun compressToCso(file: File, outputFile: File, compressionLevel: Int = 6) =
        isoOps.compressToCso(file, outputFile, compressionLevel)

    suspend fun decompressCso(file: File, outputFile: File) =
        isoOps.decompressCso(file, outputFile)

    suspend fun inspectChd(chdFile: File) =
        isoOps.inspectChd(chdFile)

    suspend fun decompressChd(chdFile: File, outputImageFile: File, outputCueFile: File? = null) =
        isoOps.decompressChd(chdFile, outputImageFile, outputCueFile)

    suspend fun compressToChd(inputFile: File, outputChdFile: File, cueFile: File? = null, hunkBytes: Int? = null) =
        isoOps.compressToChd(inputFile, outputChdFile, cueFile, hunkBytes)

    suspend fun decodeEcm(ecmFile: File, outputBinFile: File) =
        isoOps.decodeEcm(ecmFile, outputBinFile)

    suspend fun convertCloneCd(ccdFile: File, outputBinFile: File, outputCueFile: File) =
        isoOps.convertCloneCd(ccdFile, outputBinFile, outputCueFile)

    suspend fun convertCloneCd(ccdFile: File, outputIsoFile: File) =
        isoOps.convertCloneCd(ccdFile, outputIsoFile)

    suspend fun convertMdfMds(mdsFile: File, outputImageFile: File, outputCueFile: File? = null) =
        isoOps.convertMdfMds(mdsFile, outputImageFile, outputCueFile)

    suspend fun extractPbpDisc(pbpFile: File, outputBinFile: File, outputCueFile: File) =
        isoOps.extractPbpDisc(pbpFile, outputBinFile, outputCueFile)

    suspend fun parseM3u(m3uFile: File) =
        isoOps.parseM3u(m3uFile)

    suspend fun writeM3u(m3uFile: File, entries: List<String>) =
        isoOps.writeM3u(m3uFile, entries)

    suspend fun applyPpfPatch(file: File, ppfFile: File, outputFile: File, ignoreValidationBlock: Boolean = false) =
        isoOps.applyPpfPatch(file, ppfFile, outputFile, ignoreValidationBlock)

    suspend fun encryptClassic2Enc(file: File, outputFile: File, discKey16: ByteArray, contentId: String, klicKey16: ByteArray = discKey16, fallbackConfigKey16: ByteArray? = null) =
        isoOps.encryptClassic2Enc(file, outputFile, discKey16, contentId, klicKey16, fallbackConfigKey16)

    suspend fun decryptClassic2Enc(file: File, outputFile: File, discKey16: ByteArray, klicKey16: ByteArray = discKey16, fallbackConfigKey16: ByteArray? = null) =
        isoOps.decryptClassic2Enc(file, outputFile, discKey16, klicKey16, fallbackConfigKey16)

    suspend fun inspectClassic2EncHeader(file: File) =
        isoOps.inspectClassic2EncHeader(file)

    suspend fun findMatchingClassic2Config(isoOrEncFile: File, serial: String?) =
        isoOps.findMatchingClassic2Config(isoOrEncFile, serial)

    suspend fun pairClassic2Config(configSource: File, targetImageFile: File) =
        isoOps.pairClassic2Config(configSource, targetImageFile)

    suspend fun auditIso(inspection: IsoInspection, file: File? = null, hasKey: Boolean = false, fat32Target: Boolean = false) =
        isoOps.auditIso(inspection, file, hasKey, fat32Target)

    suspend fun auditIso(file: File, key16: ByteArray? = null, fat32Target: Boolean = false) =
        isoOps.auditIso(file, key16, fat32Target)

    suspend fun diffIsos(isoA: File, isoB: File) =
        isoOps.diffIsos(isoA, isoB)

    suspend fun diffIsos(isoA: IsoInspection, isoB: IsoInspection) =
        isoOps.diffIsos(isoA, isoB)

    suspend fun hashIso(file: File) =
        isoOps.hashIso(file)

    suspend fun hashCue(cue: File) =
        isoOps.hashCue(cue)

    suspend fun verifyRedumpFile(actual: IsoHashes, datFile: File) =
        isoOps.verifyRedumpFile(actual, datFile)

    suspend fun verifyRedumpFile(file: File, datFile: File) =
        isoOps.verifyRedumpFile(file, datFile)

    suspend fun patchIsoSfoDocument(file: File, newSfoBytes: ByteArray, outputFile: File? = null) =
        isoOps.patchIsoSfoDocument(file, newSfoBytes, outputFile)

    suspend fun exportIsoSidecars(inspection: IsoInspection, isoFile: File, includePic1: Boolean = false, includeTitleCover: Boolean = false, jpeg: ByteArray? = null) =
        isoOps.exportIsoSidecars(inspection, isoFile, includePic1, includeTitleCover, jpeg)

    suspend fun inspectClassicImage(file: File, kind: ClassicImageKind) =
        isoOps.inspectClassicImage(file, kind)

    fun buildShareIsoIntent(file: File, chooserTitle: CharSequence, titleId: String = "", remoteDir: String = "") =
        isoOps.buildShareIsoIntent(file, chooserTitle, titleId, remoteDir)

    fun buildShareIsoIntent(uris: List<Uri>, displayName: String, chooserTitle: CharSequence) =
        isoOps.buildShareIsoIntent(uris, displayName, chooserTitle)

    suspend fun uploadIsoToConsoleFtp(file: File, config: FtpTargetConfig, wmtmpSidecars: List<File> = emptyList()) =
        isoOps.uploadIsoToConsoleFtp(file, config, wmtmpSidecars)

    suspend fun buildIsoFromTree(inputs: List<IsoTreeInput>, outputFile: File, splitFat32: Boolean = false, maxPartBytes: Long = FAT32_ISO_SPLIT_SIZE, volumeId: String? = null) =
        isoOps.buildIsoFromTree(inputs, outputFile, splitFat32, maxPartBytes, volumeId)

    suspend fun buildIsosBatch(requests: List<BatchIsoRequest>) =
        isoOps.buildIsosBatch(requests)

    suspend fun patchGameFolder(gameFolder: File, options: GamePatcherOptions = GamePatcherOptions(), keyVaultOverride: UserKeyVault? = null) =
        isoOps.patchGameFolder(gameFolder, options, keyVaultOverride)

    suspend fun injectLicDat(file: File, outputFile: File, titleId: String, key16: ByteArray? = null) =
        isoOps.injectLicDat(file, outputFile, titleId, key16)

    suspend fun convertBinCueToIso(cueFile: File, outputFile: File, splitFat32: Boolean = false, maxPartBytes: Long = FAT32_ISO_SPLIT_SIZE) =
        isoOps.convertBinCueToIso(cueFile, outputFile, splitFat32, maxPartBytes)

    suspend fun renameIsoWithTags(file: File, title: String, titleId: String? = null, tags: Set<IsoWebmanTag> = IsoWebmanTag.parse(title), allowExtendedAscii: Boolean = false) =
        isoOps.renameIsoWithTags(file, title, titleId, tags, allowExtendedAscii)

    suspend fun splitBigFile666(source: File, outputBase: File = source, maxPartBytes: Long = FAT32_ISO_SPLIT_SIZE) =
        isoOps.splitBigFile666(source, outputBase, maxPartBytes)

    suspend fun joinBigFile666(first: File, destination: File = File(first.parentFile, first.name.dropLast(6))) =
        isoOps.joinBigFile666(first, destination)

    suspend fun validateIsoOrBigFileSequence(parts: List<File>) =
        isoOps.validateIsoOrBigFileSequence(parts)

    suspend fun pairSidecarFile(image: File, sidecar: File) =
        isoOps.pairSidecarFile(image, sidecar)

    suspend fun buildClassic2PkgFromIso(source: File, outputFile: File, discKey16: ByteArray? = null, title: String, titleId: String, contentId: String, config: File? = null, icon0: ByteArray? = null, pic1: ByteArray? = null, safTreeUri: Uri? = null) =
        isoOps.buildClassic2PkgFromIso(source, outputFile, discKey16, title, titleId, contentId, config, icon0, pic1, safTreeUri)

    suspend fun auditCfw2Ofw(sourceFolderOrIso: File, updateFolderOrPkg: File? = null, keyVault: UserKeyVault? = null, resignEboot: Boolean = false) =
        isoOps.auditCfw2Ofw(sourceFolderOrIso, updateFolderOrPkg, keyVault, resignEboot)

    suspend fun convertDiscToDigitalPkg(sourceFolderOrIso: File, outputFile: File, contentId: String, updateFolderOrPkg: File? = null, resignEboot: Boolean = false, keyVault: UserKeyVault? = null) =
        isoOps.convertDiscToDigitalPkg(sourceFolderOrIso, outputFile, contentId, updateFolderOrPkg, resignEboot, keyVault)

    fun isoKit(): IsoKit = isoOps.isoKit()

    fun clearIsoInspection() = isoOps.clearIsoInspection()

    fun publishIsoInspection(state: RealIsoInspectionState?) { isoOps.publishIsoInspection(state) }

    suspend fun inspectIso(
        file: File,
        keyInput: String? = null,
        keyFile: File? = null,
        keyUri: Uri? = null,
        publish: Boolean = true,
    ): RealIsoInspectionState = isoOps.inspectIso(file, keyInput, keyFile, keyUri, publish)

    suspend fun inspectIsoUri(
        uri: Uri,
        displayName: String,
        treeUri: Uri? = null,
        keyInput: String? = null,
        keyFile: File? = null,
        keyUri: Uri? = null,
        publish: Boolean = true,
    ): RealIsoInspectionState = isoOps.inspectIsoUri(uri, displayName, treeUri, keyInput, keyFile, keyUri, publish)

    suspend fun buildIsoFromFolder(
        sourceDir: File,
        localOutputFile: File?,
        safTreeUri: Uri?,
        safFileName: String?,
        splitFat32: Boolean,
        maxPartBytes: Long = FAT32_ISO_SPLIT_SIZE,
    ): IsoBuildResult = isoOps.buildIsoFromFolder(sourceDir, localOutputFile, safTreeUri, safFileName, splitFat32, maxPartBytes)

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
    ): IsoBuildResult = isoOps.buildIsoFromFolder(
        sourceDir, localOutputFile, safTreeUri, safFileName, options, splitFat32, sanitizeForWebman, allowExtendedAscii, maxPartBytes,
    )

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
    ): IsoExtractResult = isoOps.extractIso(
        isoFile, isoUri, isoTreeUri, localOutputDir, safTreeUri, safFolderName, keyInput, keyFile, keyUri, selectedPaths, options,
    )

    suspend fun splitIso(
        isoFile: File?,
        isoUri: Uri?,
        sourceName: String,
        localOutputBase: File?,
        safTreeUri: Uri?,
        maxPartBytes: Long = FAT32_ISO_SPLIT_SIZE,
    ): List<String> = isoOps.splitIso(isoFile, isoUri, sourceName, localOutputBase, safTreeUri, maxPartBytes)

    suspend fun joinIsoParts(
        firstPartFile: File?,
        safPartTreeUri: Uri?,
        firstPartName: String?,
        localDestFile: File?,
        safOutTreeUri: Uri?,
        safOutName: String?,
    ): String = isoOps.joinIsoParts(firstPartFile, safPartTreeUri, firstPartName, localDestFile, safOutTreeUri, safOutName)

    suspend fun patchIsoMinVersion(
        isoFile: File?,
        isoUri: Uri?,
        isoTreeUri: Uri?,
        targetVersion: String,
        localCopyOut: File?,
        safOutTreeUri: Uri?,
        safOutName: String?,
    ): IsoPatchResult = isoOps.patchIsoMinVersion(
        isoFile, isoUri, isoTreeUri, targetVersion, localCopyOut, safOutTreeUri, safOutName,
    )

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
    ): IsoCryptoResult = isoOps.transformIsoEncryption(
        isoFile, isoUri, isoTreeUri, localOutFile, safOutTreeUri, safOutName, splitFat32, keyInput, keyFile, keyUri, encrypt, maxPartBytes,
    )

    // ------------------------------------------------------------------ Biblioteca, Servidor LAN, ZIP e Pendrive FAT32

    suspend fun scanLibraryFolder(dir: File): LibraryScanReport = libraryDrive.scanLibraryFolder(dir)

    suspend fun scanLibrarySafTree(treeUri: Uri): LibraryScanReport = libraryDrive.scanLibrarySafTree(treeUri)

    suspend fun previewLibraryRenames(
        template: String = LibraryScanner.DEFAULT_RENAME_TEMPLATE,
    ): List<RenamePreviewItem> = libraryDrive.previewLibraryRenames(template)

    suspend fun applyLibraryRenames(
        previews: List<RenamePreviewItem>,
    ): Pair<Int, LibraryScanReport?> = libraryDrive.applyLibraryRenames(previews)

    suspend fun exportLibraryInventory(
        report: LibraryScanReport,
        asJson: Boolean,
        localOutDir: File,
        safTreeUri: Uri?,
    ): String = libraryDrive.exportLibraryInventory(report, asJson, localOutDir, safTreeUri)

    suspend fun exportPkgManagerCatalog(
        items: List<ScannedLibraryItem>,
        tab: CatalogTabTarget,
        baseUrl: String,
        includeSha256: Boolean,
        exportCovers: Boolean,
        localOutDir: File,
        safTreeUri: Uri?,
    ): CatalogExportResult = libraryDrive.exportPkgManagerCatalog(
        items, tab, baseUrl, includeSha256, exportCovers, localOutDir, safTreeUri,
    )

    suspend fun startLanCatalogServer(
        sourceDir: File,
        port: Int,
        tab: CatalogTabTarget,
        includeSha256: Boolean,
    ): LanCatalogServerState = libraryDrive.startLanCatalogServer(sourceDir, port, tab, includeSha256)

    fun stopLanCatalogServer() = libraryDrive.stopLanCatalogServer()

    suspend fun stopLanCatalogServerAsync() = libraryDrive.stopLanCatalogServerAsync()

    suspend fun saveLanSourcesJson(localOutDir: File, safTreeUri: Uri?): String =
        libraryDrive.saveLanSourcesJson(localOutDir, safTreeUri)

    suspend fun inspectZip(
        file: File?,
        uri: Uri?,
        displayName: String,
    ): ZipInspectionResult = libraryDrive.inspectZip(file, uri, displayName)

    suspend fun extractZip(
        file: File?,
        uri: Uri?,
        displayName: String,
        onlyPackagesAndIsos: Boolean,
        localOutDir: File?,
        safTreeUri: Uri?,
    ): ZipExtractResult = libraryDrive.extractZip(file, uri, displayName, onlyPackagesAndIsos, localOutDir, safTreeUri)

    suspend fun compressToZip(
        source: File,
        localOutFile: File?,
        safTreeUri: Uri?,
        outputName: String,
    ): ZipPackResult = libraryDrive.compressToZip(source, localOutFile, safTreeUri, outputName)

    suspend fun prepareFat32Drive(
        items: List<UsbPrepItem>,
        localTargetDir: File?,
        safTreeUri: Uri?,
        fat32LimitBytes: Long = PkgCryptoConstants.FAT32_SAFE_SPLIT_SIZE,
    ): UsbPrepResult = libraryDrive.prepareFat32Drive(items, localTargetDir, safTreeUri, fat32LimitBytes)

    suspend fun <T> runUserCryptoTask(
        title: String,
        detail: String,
        outputPath: String,
        block: suspend (dev.celldroid.core.service.TaskProgressListener, dev.celldroid.core.service.CancellationToken) -> T,
    ): T = runtime.runGovernedTask(
        title = title,
        detail = detail,
        stage = dev.celldroid.core.service.TaskStage.SIGNING,
        outputPath = outputPath,
        block = block,
    )

    fun configuredGovernor() = runtime.configuredGovernor()

    companion object {
        const val PACK_OVERHEAD_BYTES: Long = dev.celldroid.kit.data.PACK_OVERHEAD_BYTES

        fun parseCommandArguments(raw: String): List<String> = parseCommandArgumentsImpl(raw)

        fun titleIdFromContentId(contentId: String): String = titleIdFromContentIdImpl(contentId)

        fun defaultJoinDestination(part: File): File = defaultJoinDestinationImpl(part)

        fun mapSummary(
            inspection: PkgInspection,
            fileName: String,
            filePath: String,
            partCount: Int = inspection.partCount,
        ): PkgSummaryUi = mapSummaryImpl(inspection, fileName, filePath, partCount)

        fun toSfoFields(doc: SfoDocument): List<SfoFieldUi> = toSfoFieldsImpl(doc)

        fun applySfoFields(doc: SfoDocument, fields: List<SfoFieldUi>): SfoDocument = applySfoFieldsImpl(doc, fields)
    }
}

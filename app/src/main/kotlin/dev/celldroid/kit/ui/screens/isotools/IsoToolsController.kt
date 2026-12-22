package dev.celldroid.kit.ui.screens.isotools

import android.content.Context
import android.content.Intent
import android.net.Uri
import androidx.annotation.StringRes
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.outlined.ManageSearch
import androidx.compose.material.icons.automirrored.rounded.ManageSearch
import androidx.compose.material.icons.outlined.Album
import androidx.compose.material.icons.outlined.Build
import androidx.compose.material.icons.outlined.ContentCut
import androidx.compose.material.icons.rounded.Album
import androidx.compose.material.icons.rounded.Build
import androidx.compose.material.icons.rounded.ContentCut
import androidx.compose.runtime.Immutable
import androidx.compose.ui.graphics.vector.ImageVector
import dev.celldroid.core.crypto.UserKeyVault
import dev.celldroid.core.service.TaskCancelledException
import dev.celldroid.core.sfo.SfoFormatter
import dev.celldroid.core.sfo.SfoPresetKind
import dev.celldroid.core.sfo.SfoTemplateFactory
import dev.celldroid.core.sfo.SfoWriter
import dev.celldroid.isokit.BinCueConvertResult
import dev.celldroid.isokit.BinCueMergeResult
import dev.celldroid.isokit.ChdCodecTools
import dev.celldroid.isokit.ChdConvertResult
import dev.celldroid.isokit.ChdInfo
import dev.celldroid.isokit.ClassicEncHeader
import dev.celldroid.isokit.ClassicEncResult
import dev.celldroid.isokit.CsoConvertResult
import dev.celldroid.isokit.FAT32_ISO_SPLIT_SIZE
import dev.celldroid.isokit.IrdDescriptor
import dev.celldroid.isokit.IrdHeaderMode
import dev.celldroid.isokit.IrdRebuildResult
import dev.celldroid.isokit.IrdVerificationReport
import dev.celldroid.isokit.IsoAuditReport
import dev.celldroid.isokit.IsoBuildOptions
import dev.celldroid.isokit.IsoBuildResult
import dev.celldroid.isokit.IsoCryptoResult
import dev.celldroid.isokit.IsoDiffReport
import dev.celldroid.isokit.IsoExtractOptions
import dev.celldroid.isokit.IsoExtractResult
import dev.celldroid.isokit.IsoFolderValidation
import dev.celldroid.isokit.IsoFolderValidator
import dev.celldroid.isokit.IsoHashReference
import dev.celldroid.isokit.IsoHashes
import dev.celldroid.isokit.IsoHeaderKind
import dev.celldroid.isokit.IsoKeyParser
import dev.celldroid.isokit.IsoKit
import dev.celldroid.isokit.IsoOperationSummary
import dev.celldroid.isokit.IsoPatchResult
import dev.celldroid.isokit.IsoPlatformHint
import dev.celldroid.isokit.IsoPresence
import dev.celldroid.isokit.IsoRegionTable
import dev.celldroid.isokit.IsoSfbAndLicTools
import dev.celldroid.isokit.IsoSplitFiles
import dev.celldroid.isokit.IsoStreamPatchResult
import dev.celldroid.isokit.IsoTreeInput
import dev.celldroid.isokit.IsoWebmanTag
import dev.celldroid.isokit.LegacyConvertResult
import dev.celldroid.isokit.MselfContainerInfo
import dev.celldroid.isokit.MselfContainerTools
import dev.celldroid.isokit.MselfExtractResult
import dev.celldroid.isokit.MselfPackResult
import dev.celldroid.isokit.PpfPatchResult
import dev.celldroid.isokit.PsarcArchiveInfo
import dev.celldroid.isokit.PsarcArchiveTools
import dev.celldroid.isokit.PsarcCompression
import dev.celldroid.isokit.PsarcExtractResult
import dev.celldroid.isokit.PsarcPackResult
import dev.celldroid.kit.R
import dev.celldroid.kit.console.ConsoleConnectionManager
import dev.celldroid.kit.console.ConsoleConnectionState
import dev.celldroid.kit.data.BatchIsoItemResult
import dev.celldroid.kit.data.BatchIsoRequest
import dev.celldroid.kit.data.Cfw2OfwAuditReport
import dev.celldroid.kit.data.Cfw2OfwBlockedException
import dev.celldroid.kit.data.ClassicImageKind
import dev.celldroid.kit.data.ClassicImageReport
import dev.celldroid.kit.data.GamePatcherOptions
import dev.celldroid.kit.data.GamePatcherResult
import dev.celldroid.kit.data.IsoSfoDocumentResult
import dev.celldroid.kit.data.PkgPreferencesStore
import dev.celldroid.kit.data.RealPkgWorkspaceRepository
import dev.celldroid.kit.data.SfoEditorState
import dev.celldroid.kit.model.ContentIdValidator
import dev.celldroid.kit.model.SfoFieldUi
import dev.celldroid.kit.net.ConsoleFtpClient
import dev.celldroid.kit.net.ConsoleIsoFtpFolder
import dev.celldroid.kit.net.FtpTargetConfig
import dev.celldroid.kit.net.FtpUploadResult
import dev.celldroid.kit.storage.CellDroidWorkspaceDirs
import dev.celldroid.kit.storage.IsoToolsSubdir
import dev.celldroid.kit.storage.SafSourceOpener
import dev.celldroid.kit.storage.StorageAccessManager
import java.io.File
import java.io.IOException
import java.nio.file.Files
import java.util.concurrent.ConcurrentHashMap
import dev.celldroid.kit.service.PkgTaskCoordinator
import kotlinx.coroutines.asContextElement
import dev.celldroid.core.io.SingleFileOutputSink
import dev.celldroid.kit.BuildConfig
import dev.celldroid.kit.net.ConsoleFtpException
import dev.celldroid.kit.net.FtpErrorCode
import dev.celldroid.isokit.ChdUnsupportedCodecException
import dev.celldroid.isokit.PsarcFormatException
import dev.celldroid.isokit.MselfFormatException
import java.util.concurrent.atomic.AtomicLong
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/** As 4 abas principais do ISO Tools incluído no CellDroidKit. */
enum class IsoToolsTab(
    val id: String,
    @StringRes val labelRes: Int,
    val selectedIcon: ImageVector,
    val unselectedIcon: ImageVector,
) {
    OPEN("open", R.string.iso_tab_open, Icons.AutoMirrored.Rounded.ManageSearch, Icons.AutoMirrored.Outlined.ManageSearch),
    CREATE("create", R.string.iso_tab_create, Icons.Rounded.Album, Icons.Outlined.Album),
    CONVERT("convert", R.string.iso_tab_convert, Icons.Rounded.Build, Icons.Outlined.Build),
    SPLIT("split", R.string.iso_tab_split, Icons.Rounded.ContentCut, Icons.Outlined.ContentCut),
}

/** Subferramentas da aba Converter. */
enum class IsoConvertTool {
    CRYPTO_HEADER,
    STREAMING_EDIT,
    RENAME_SIDECARS,
    CLASSIC_FORMATS,
    GAME_CONTAINERS,
    CLASSIC2_AND_PKG,
}

/** Modos da aba Criar. */
enum class IsoCreateMode {
    FOLDER,
    TREE,
    IRD,
    BATCH,
}

/** Modos da aba Dividir. */
enum class IsoSplitMode {
    SPLIT_ISO,
    JOIN_ISO,
    BIG_FILES_666,
    VALIDATE_SEQUENCE,
}

@Immutable
data class IsoSummaryOutcomeUi(
    val title: String,
    val subtitle: String,
    val summary: IsoOperationSummary,
    val primaryFile: File? = null,
    val isPkgOutput: Boolean = false,
)

@Immutable
data class SidecarStatusItemUi(
    val file: File,
    val kindLabel: String,
    val isValid: Boolean,
    val detail: String,
)

@Immutable
data class SequenceValidationUi(
    val isValid: Boolean,
    val parts: List<File>,
    val totalBytes: Long,
    val errorDetail: String? = null,
)

@Immutable
data class IsoTreeDraftItem(
    val id: String,
    val isoPath: String,
    val localFile: File? = null,
    val generatedBytes: ByteArray? = null,
    val isDirectory: Boolean = false,
) {
    val sizeBytes: Long
        get() = when {
            isDirectory -> 0L
            generatedBytes != null -> generatedBytes.size.toLong()
            localFile != null -> localFile.length()
            else -> 0L
        }
}

@Immutable
data class IsoToolsSessionState(
    val activeTab: IsoToolsTab = IsoToolsTab.OPEN,
    val activeCreateMode: IsoCreateMode = IsoCreateMode.FOLDER,
    val activeConvertTool: IsoConvertTool = IsoConvertTool.CRYPTO_HEADER,
    val activeSplitMode: IsoSplitMode = IsoSplitMode.SPLIT_ISO,
    // Inspeção principal (Aba Abrir)
    val isInspectingIso: Boolean = false,
    val selectedTreePaths: Set<String> = emptySet(),
    val safSourceDocUri: Uri? = null,
    val safSourceTreeUri: Uri? = null,
    val safSourceName: String? = null,
    val externalKeyHex: String = "",
    val externalKeyFile: File? = null,
    val externalKeyUri: Uri? = null,
    val externalKeyAuto: Boolean = false,
    val externalKeyLabel: String? = null,
    val sector0Table: IsoRegionTable? = null,
    // Auditoria (#4)
    val isAuditing: Boolean = false,
    val auditFat32Target: Boolean = false,
    val auditReport: IsoAuditReport? = null,
    // Extração (#9, #10)
    val lastExtractResult: IsoExtractResult? = null,
    val lastExtractDirLabel: String? = null,
    // Edição de PARAM.SFO da ISO (#6)
    val isEditingIsoSfo: Boolean = false,
    val isoSfoEditor: SfoEditorState? = null,
    val isSavingIsoSfo: Boolean = false,
    val isoSfoSaveInPlace: Boolean = false,
    val isoSfoSavedNotice: String? = null,
    val isoSfoReportNotice: String? = null,
    // IRD Verify (#11)
    val irdVerifyFile: File? = null,
    val irdParsedDescriptor: IrdDescriptor? = null,
    val isVerifyingIrd: Boolean = false,
    val irdVerifyReport: IrdVerificationReport? = null,
    // Diff entre duas ISOs (#12)
    val showDiffSheet: Boolean = false,
    val diffFirstFile: File? = null,
    val diffSecondFile: File? = null,
    val isComparingDiff: Boolean = false,
    val diffReport: IsoDiffReport? = null,
    // Hash & Redump (#13)
    val isComputingHashes: Boolean = false,
    val computedHashes: List<IsoHashes> = emptyList(),
    val redumpDatFile: File? = null,
    val redumpMatches: List<IsoHashReference>? = null,
    // Sidecars exportados (#14)
    val lastExportedSidecars: List<File> = emptyList(),
    // Inspetor de Discos Clássicos (#15)
    val showClassicInspectorSheet: Boolean = false,
    val classicInspectorFile: File? = null,
    val classicInspectorKind: ClassicImageKind = ClassicImageKind.CLASSIC1,
    val isInspectingClassic: Boolean = false,
    val classicReport: ClassicImageReport? = null,
    // FTP Upload Sheet (#16)
    val showFtpUploadSheet: Boolean = false,
    val ftpTargetFile: File? = null,
    val isUploadingFtp: Boolean = false,
    val lastFtpResult: FtpUploadResult? = null,
    // Aba Criar (#17–#28)
    val createFolderSource: File? = null,
    val createFolderValidation: IsoFolderValidation? = null,
    val createFolderPresence: IsoPresence? = null,
    val createLocalOutputDir: String? = null,
    val createSafTreeUri: Uri? = null,
    val createSafTreeLabel: String? = null,
    val treeDraftItems: List<IsoTreeDraftItem> = emptyList(),
    val createIrdSourceFolder: File? = null,
    val createIrdFile: File? = null,
    val createIrdDescriptor: IrdDescriptor? = null,
    val createGenIrdSourceIso: File? = null,
    val batchFolders: List<File> = emptyList(),
    val batchResults: List<BatchIsoItemResult> = emptyList(),
    val lastCreateSummary: IsoSummaryOutcomeUi? = null,
    // Aba Converter (#29–#45 + Adendo ISO -> PKG)
    val cryptoSourceFile: File? = null,
    val cryptoSourceSafUri: Uri? = null,
    val cryptoSourceSafTreeUri: Uri? = null,
    val cryptoSourceSafName: String? = null,
    val cryptoKeyHex: String = "",
    val cryptoKeyFile: File? = null,
    val cryptoKeyUri: Uri? = null,
    val cryptoKeyAuto: Boolean = false,
    val cryptoKeyLabel: String? = null,
    val cryptoSafOutTreeUri: Uri? = null,
    val cryptoSafOutTreeLabel: String? = null,
    val detectedHeaderKind: IsoHeaderKind? = null,
    val streamingSourceIso: File? = null,
    val streamingInjectFile: File? = null,
    val streamingSafOutTreeUri: Uri? = null,
    val streamingSafOutTreeLabel: String? = null,
    val gamePatcherFolder: File? = null,
    val lastGamePatcherResult: GamePatcherResult? = null,
    val renameSourceFile: File? = null,
    val renameDetectedTitle: String = "",
    val renameDetectedTitleId: String = "",
    val sidecarTargetImage: File? = null,
    val sidecarCandidateFile: File? = null,
    val detectedSidecars: List<SidecarStatusItemUi> = emptyList(),
    val classicConvertSourceFile: File? = null,
    val classicConvertSecondFile: File? = null,
    val inspectedChdInfo: ChdInfo? = null,
    val m3uEntries: List<String> = emptyList(),
    val m3uLoadedFile: File? = null,
    val containerSourceFile: File? = null,
    val containerPackDir: File? = null,
    val containerManifestFile: File? = null,
    val psarcInfo: PsarcArchiveInfo? = null,
    val mselfInfo: MselfContainerInfo? = null,
    val containerSelectedPaths: Set<String> = emptySet(),
    val classic2SourceFile: File? = null,
    val classic2ConfigFile: File? = null,
    val classic2IconFile: File? = null,
    val classic2Pic1File: File? = null,
    val classic2KeyAuto: Boolean = false,
    val classic2KeyHex: String = "",
    val classic2KeyFile: File? = null,
    val classic2EncHeader: ClassicEncHeader? = null,
    val classic2SafOutTreeUri: Uri? = null,
    val classic2SafOutTreeLabel: String? = null,
    val discToPkgSource: File? = null,
    val discToPkgUpdate: File? = null,
    val resignDigitalEboot: Boolean = false,
    val cfw2OfwAudit: Cfw2OfwAuditReport? = null,
    val convertSummariesByTool: Map<IsoConvertTool, IsoSummaryOutcomeUi> = emptyMap(),
    // Aba Dividir (#46–#49)
    val splitPickedFile: File? = null,
    val splitPickedOutputDir: String? = null,
    val splitSafSourceUri: Uri? = null,
    val splitSafSourceLabel: String? = null,
    val splitSafJoinTreeUri: Uri? = null,
    val splitSafJoinTreeLabel: String? = null,
    val splitSafOutTreeUri: Uri? = null,
    val splitSafOutTreeLabel: String? = null,
    val sequenceValidation: SequenceValidationUi? = null,
    val lastSplitSummary: IsoSummaryOutcomeUi? = null,
)

sealed interface IsoToolsEvent {
    data class ShowSnackbar(val message: String) : IsoToolsEvent
    data class ShowPush(
        val title: String,
        val body: String,
        val inspectFile: File? = null,
    ) : IsoToolsEvent
    data class StartIntent(val intent: Intent) : IsoToolsEvent
}

/**
 * Controlador compartilhado do ISO Tools incluído no CellDroidKit.
 * Mantido no [dev.celldroid.kit.di.AppContainer] para sobreviver a rotações de tela e
 * coordenar tarefas em segundo plano via [RealPkgWorkspaceRepository].
 */
class IsoToolsController(
    private val context: Context?,
    private val scope: CoroutineScope,
    val repository: RealPkgWorkspaceRepository,
    private val preferencesStore: PkgPreferencesStore,
    private val storageAccessManager: StorageAccessManager,
    private val consoleConnectionManager: ConsoleConnectionManager? = null,
    private val userKeyVault: UserKeyVault? = null,
    private val ioDispatcher: CoroutineDispatcher = Dispatchers.IO,
) {
    private val _session = MutableStateFlow(IsoToolsSessionState())
    val session: StateFlow<IsoToolsSessionState> = _session.asStateFlow()

    private val _events = MutableSharedFlow<IsoToolsEvent>(extraBufferCapacity = 24)
    val events: SharedFlow<IsoToolsEvent> = _events.asSharedFlow()

    private val _tabSelectionRequests = MutableSharedFlow<IsoToolsTab>(extraBufferCapacity = 8)
    val tabSelectionRequests: SharedFlow<IsoToolsTab> = _tabSelectionRequests.asSharedFlow()

    private var inspectJob: Job? = null
    private var auditJob: Job? = null
    private var diffJob: Job? = null
    private var hashJob: Job? = null
    private var irdVerifyJob: Job? = null
    private var classicInspectJob: Job? = null

    private val inspectGeneration = AtomicLong(0L)
    private val auditGeneration = AtomicLong(0L)
    private val diffGeneration = AtomicLong(0L)
    private val hashGeneration = AtomicLong(0L)
    private val irdVerifyGeneration = AtomicLong(0L)
    private val classicInspectGeneration = AtomicLong(0L)

    private val reservationLock = Any()
    private val reservedOutputKeys = HashSet<String>()
    private val managedTaskIds = ConcurrentHashMap.newKeySet<String>()
    private var cfw2OfwAuditJob: Job? = null
    private val cfw2OfwAuditGeneration = AtomicLong(0L)

    fun isTaskHandledByController(taskId: String): Boolean = taskId in managedTaskIds

    private suspend fun <T> runManagedCoordinatorTask(block: suspend () -> T): T {
        val observer: (String) -> Unit = { id ->
            if (managedTaskIds.size >= 256) managedTaskIds.clear()
            managedTaskIds.add(id)
        }
        return withContext(PkgTaskCoordinator.taskObserver.asContextElement(observer)) { block() }
    }

    private fun writeExclusive(dest: File, bytes: ByteArray) {
        val sink = SingleFileOutputSink(dest, failIfExists = true)
        try {
            sink.write(bytes)
            sink.close()
        } catch (failure: Throwable) {
            runCatching { sink.deleteAllOutputs() }
            throw failure
        }
    }

    private fun reservationKey(file: File): String =
        runCatching { file.canonicalFile.path }.getOrElse { file.absoluteFile.path }

    fun reserveUniqueDir(parent: File, baseName: String): File {
        synchronized(reservationLock) {
            parent.mkdirs()
            val clean = sanitizeStem(baseName, "extracted")
            var idx = 1
            while (true) {
                val candidate = if (idx == 1) File(parent, clean) else File(parent, "${clean}_$idx")
                val key = reservationKey(candidate)
                if (!candidate.exists() && key !in reservedOutputKeys) {
                    reservedOutputKeys.add(key)
                    return candidate
                }
                idx++
            }
        }
    }

    fun reserveUniqueFile(parent: File, stem: String, suffix: String, extensionWithDot: String): File {
        synchronized(reservationLock) {
            parent.mkdirs()
            val cleanStem = sanitizeStem(stem, "image")
            val ext = if (extensionWithDot.startsWith('.')) extensionWithDot else ".$extensionWithDot"
            var idx = 1
            while (true) {
                val candidate = if (idx == 1) {
                    File(parent, "$cleanStem$suffix$ext")
                } else {
                    File(parent, "${cleanStem}${suffix}_$idx$ext")
                }
                val key = reservationKey(candidate)
                if (!hasIsoOrPartCollision(parent, candidate) && key !in reservedOutputKeys) {
                    reservedOutputKeys.add(key)
                    return candidate
                }
                idx++
            }
        }
    }

    fun releaseReservation(file: File) {
        synchronized(reservationLock) {
            reservedOutputKeys.remove(reservationKey(file))
        }
    }

    fun defaultRootDir(): File = File(preferencesStore.preferences.value.defaultOutputDir)

    fun defaultSubdir(subdir: IsoToolsSubdir): File =
        CellDroidWorkspaceDirs.isoToolsSubdir(defaultRootDir(), subdir)

    fun ensureSubdir(subdir: IsoToolsSubdir): File =
        CellDroidWorkspaceDirs.ensureIsoToolsSubdir(defaultRootDir(), subdir)

    fun selectTab(tab: IsoToolsTab) {
        _session.update { it.copy(activeTab = tab) }
        _tabSelectionRequests.tryEmit(tab)
    }

    fun onPagerSettled(tab: IsoToolsTab) {
        _session.update { if (it.activeTab == tab) it else it.copy(activeTab = tab) }
    }

    fun setCreateMode(mode: IsoCreateMode) {
        _session.update { it.copy(activeCreateMode = mode) }
    }

    fun openConvertTool(tool: IsoConvertTool) {
        _session.update { it.copy(activeTab = IsoToolsTab.CONVERT, activeConvertTool = tool) }
        _tabSelectionRequests.tryEmit(IsoToolsTab.CONVERT)
    }

    private fun recordConvertSummary(tool: IsoConvertTool, summary: IsoSummaryOutcomeUi) {
        _session.update { it.copy(convertSummariesByTool = it.convertSummariesByTool + (tool to summary)) }
    }

    fun setSplitMode(mode: IsoSplitMode) {
        _session.update { it.copy(activeSplitMode = mode) }
    }

    fun cancelActiveTask(): Boolean = repository.cancelActiveTask()

    // ------------------------------------------------------------------ Entrada externa (ACTION_VIEW)

    fun canHandleExternalExtension(ext: String, fileName: String = ""): Boolean {
        val clean = ext.lowercase()
        return clean == "iso" ||
            clean == "ird" ||
            clean == "cue" ||
            IsoSplitFiles.isPartName(fileName)
    }

    fun openExternalUri(uri: Uri, displayName: String, resolvedFile: File?) {
        val ext = displayName.substringAfterLast('.', "").lowercase()
        val readableLocal = resolvedFile?.takeIf { it.isFile && it.canRead() }
        val isIso = ext == "iso" || IsoSplitFiles.isPartName(displayName)
        if (isIso) {
            if (readableLocal != null) {
                openLocalIso(readableLocal, switchToOpenTab = true)
            } else {
                openSafIso(uri, displayName)
            }
            return
        }
        if (ext == "ird") {
            scope.launch {
                val targetFile = readableLocal ?: stageSmallSafFile(uri, displayName, maxBytes = 32 * 1024 * 1024)
                if (targetFile == null) {
                    _events.tryEmit(IsoToolsEvent.ShowSnackbar(str(R.string.saf_not_local)))
                    return@launch
                }
                val currentIso = currentLocalIsoFile()
                if (currentIso != null) {
                    selectTab(IsoToolsTab.OPEN)
                    loadAndVerifyIrd(targetFile)
                } else {
                    setCreateMode(IsoCreateMode.IRD)
                    selectTab(IsoToolsTab.CREATE)
                    loadCreateIrdFile(targetFile)
                }
            }
            return
        }
        if (ext == "cue") {
            if (readableLocal != null) {
                selectTab(IsoToolsTab.OPEN)
                setClassicConvertSource(readableLocal)
                openClassicInspector(readableLocal, ClassicImageKind.CLASSIC1)
            } else {
                selectTab(IsoToolsTab.OPEN)
                _events.tryEmit(IsoToolsEvent.ShowSnackbar(str(R.string.saf_not_local)))
            }
        }
    }

    private suspend fun stageSmallSafFile(uri: Uri, displayName: String, maxBytes: Int): File? =
        withContext(ioDispatcher) {
            val ctx = context ?: return@withContext null
            runCatching {
                val bytes = SafSourceOpener.readBytesLimited(ctx, uri, maxBytes)
                val dir = File(ctx.cacheDir, "saf_imports").apply { mkdirs() }
                val cleanName = sanitizeStem(displayName.substringBeforeLast('.'), "import") +
                    "." + displayName.substringAfterLast('.', "bin")
                val staged = File(dir, "${System.nanoTime()}_$cleanName")
                staged.writeBytes(bytes)
                staged
            }.getOrNull()
        }

    // ------------------------------------------------------------------ Aba 1: Abrir e Inspecionar (#1–#16)

    fun currentLocalIsoFile(): File? {
        val state = repository.isoInspection.value ?: return null
        if (state.sourceUri != null || state.sourcePath.startsWith("content://")) return null
        return File(state.sourcePath).takeIf { it.exists() || IsoSplitFiles.isPartName(it.name) }
    }

    fun setExternalKeyHex(hex: String) {
        _session.update { it.copy(externalKeyHex = hex, externalKeyAuto = false, externalKeyFile = null, externalKeyUri = null, externalKeyLabel = null) }
    }

    fun setExternalKeyFile(file: File?) {
        _session.update {
            it.copy(
                externalKeyAuto = false,
                externalKeyHex = "",
                externalKeyFile = file,
                externalKeyUri = null,
                externalKeyLabel = file?.name,
            )
        }
    }

    fun setExternalKeySaf(uri: Uri, label: String) {
        _session.update {
            it.copy(
                externalKeyAuto = false,
                externalKeyHex = "",
                externalKeyFile = null,
                externalKeyUri = uri,
                externalKeyLabel = label,
            )
        }
    }

    fun clearExternalKey() {
        _session.update {
            it.copy(
                externalKeyAuto = false,
                externalKeyHex = "",
                externalKeyFile = null,
                externalKeyUri = null,
                externalKeyLabel = null,
            )
        }
    }

    fun openRecentIsoEntry(pathOrUri: String) {
        if (pathOrUri.startsWith("content://")) {
            val uri = Uri.parse(pathOrUri)
            val ctx = context
            val displayName = ctx?.let { runCatching { SafSourceOpener.queryDisplayName(it, uri) }.getOrNull() }
                ?.takeIf { it.isNotBlank() }
                ?: uri.lastPathSegment?.substringAfterLast('/')?.ifBlank { null }
                ?: "image.iso"
            val treeUri = ctx?.let { SafSourceOpener.sourceTreeUri(it, uri) }
            openSafIso(uri, displayName, treeUri)
        } else {
            openLocalIso(File(pathOrUri), switchToOpenTab = true)
        }
    }

    fun removeRecentIso(pathOrUri: String) {
        scope.launch {
            runCatching { repository.removeRecentIsoPath(pathOrUri) }
        }
    }

    fun clearRecentIsos() {
        scope.launch {
            runCatching { repository.clearRecentIsoPaths() }
        }
    }

    fun openLocalIso(file: File, switchToOpenTab: Boolean = true) {
        if (switchToOpenTab) selectTab(IsoToolsTab.OPEN)
        inspectJob?.cancel()
        val gen = inspectGeneration.incrementAndGet()
        resetInspectionDependents()
        val snap = _session.value
        val autoSidecarKey = snap.externalKeyFile ?: if (snap.externalKeyHex.isBlank() && snap.externalKeyUri == null)
            findSiblingDkey(file) else null
        _session.update {
            it.copy(
                isInspectingIso = true,
                selectedTreePaths = emptySet(),
                safSourceDocUri = null,
                safSourceTreeUri = null,
                safSourceName = null,
                externalKeyFile = autoSidecarKey,
                externalKeyAuto = snap.externalKeyFile == null && autoSidecarKey != null,
                externalKeyLabel = autoSidecarKey?.name ?: it.externalKeyLabel,
                sector0Table = null,
                auditReport = null,
                lastExtractResult = null,
                lastExtractDirLabel = null,
                irdVerifyReport = null,
                computedHashes = emptyList(),
                redumpMatches = null,
                lastExportedSidecars = emptyList(),
                isEditingIsoSfo = false,
                isoSfoEditor = null,
            )
        }
        inspectJob = scope.launch {
            try {
                val inspected = repository.inspectIso(
                    file = file,
                    keyInput = snap.externalKeyHex.takeIf { it.isNotBlank() },
                    keyFile = autoSidecarKey,
                    keyUri = snap.externalKeyUri,
                    publish = false,
                )
                val regionTable = withContext(ioDispatcher) {
                    runCatching {
                        IsoSplitFiles.openAuto(file).use { src ->
                            if (src.size >= 2048L) {
                                IsoRegionTable.parse(src.readBytesAt(0L, 2048), inspected.inspection.sectorCount)
                            } else {
                                null
                            }
                        }
                    }.getOrNull()
                }
                if (inspectGeneration.get() == gen) {
                    repository.publishIsoInspection(inspected)
                    _session.update { it.copy(sector0Table = regionTable, isInspectingIso = false) }
                }
            } catch (ce: CancellationException) {
                if (inspectGeneration.get() == gen) {
                    _session.update { it.copy(isInspectingIso = false) }
                }
                throw ce
            } catch (t: Throwable) {
                if (inspectGeneration.get() == gen) {
                    _session.update { it.copy(isInspectingIso = false) }
                    emitError(t)
                }
            } finally {
                if (inspectGeneration.get() == gen) {
                    _session.update { it.copy(isInspectingIso = false) }
                }
            }
        }
    }

    fun openSafIso(docUri: Uri, displayName: String, treeUri: Uri? = null) {
        val ctx = context ?: return
        selectTab(IsoToolsTab.OPEN)
        inspectJob?.cancel()
        val gen = inspectGeneration.incrementAndGet()
        resetInspectionDependents()
        val resolvedTree = treeUri ?: SafSourceOpener.sourceTreeUri(ctx, docUri)
        val snap = _session.value
        _session.update {
            it.copy(
                isInspectingIso = true,
                selectedTreePaths = emptySet(),
                safSourceDocUri = docUri,
                safSourceTreeUri = resolvedTree,
                safSourceName = displayName,
                sector0Table = null,
                auditReport = null,
                lastExtractResult = null,
                lastExtractDirLabel = null,
                irdVerifyReport = null,
                computedHashes = emptyList(),
                redumpMatches = null,
                lastExportedSidecars = emptyList(),
                isEditingIsoSfo = false,
                isoSfoEditor = null,
            )
        }
        inspectJob = scope.launch {
            try {
                val inspected = repository.inspectIsoUri(
                    uri = docUri,
                    displayName = displayName,
                    treeUri = resolvedTree,
                    keyInput = snap.externalKeyHex.takeIf { it.isNotBlank() },
                    keyFile = snap.externalKeyFile,
                    keyUri = snap.externalKeyUri,
                    publish = false,
                )
                val regionTable = withContext(ioDispatcher) {
                    runCatching {
                        SafSourceOpener.openSingleOrSplitSource(ctx, docUri, resolvedTree, displayName).first.use { src ->
                            if (src.size >= 2048L) {
                                IsoRegionTable.parse(src.readBytesAt(0L, 2048), inspected.inspection.sectorCount)
                            } else {
                                null
                            }
                        }
                    }.getOrNull()
                }
                if (inspectGeneration.get() == gen) {
                    repository.publishIsoInspection(inspected)
                    _session.update { it.copy(sector0Table = regionTable, isInspectingIso = false) }
                }
            } catch (ce: CancellationException) {
                if (inspectGeneration.get() == gen) {
                    _session.update { it.copy(isInspectingIso = false) }
                }
                throw ce
            } catch (t: Throwable) {
                if (inspectGeneration.get() == gen) {
                    _session.update {
                        it.copy(
                            isInspectingIso = false,
                            safSourceDocUri = null,
                            safSourceTreeUri = null,
                            safSourceName = null,
                        )
                    }
                    emitError(t)
                }
            } finally {
                if (inspectGeneration.get() == gen) {
                    _session.update { it.copy(isInspectingIso = false) }
                }
            }
        }
    }

    fun reloadCurrentIsoWithKey() {
        val state = repository.isoInspection.value ?: return
        val snap = _session.value
        if (state.sourceUri != null || snap.safSourceDocUri != null) {
            val uri = state.sourceUri ?: snap.safSourceDocUri ?: return
            openSafIso(uri, snap.safSourceName ?: state.sourceName, state.treeUri ?: snap.safSourceTreeUri)
        } else {
            openLocalIso(File(state.sourcePath), switchToOpenTab = false)
        }
    }

    private fun resetInspectionDependents() {
        auditGeneration.incrementAndGet()
        hashGeneration.incrementAndGet()
        irdVerifyGeneration.incrementAndGet()
        diffGeneration.incrementAndGet()
        listOf(auditJob, hashJob, irdVerifyJob, diffJob).forEach { it?.cancel() }
        repository.publishIsoInspection(null)
        _session.update { state ->
            state.copy(
                isAuditing = false, isComputingHashes = false, isVerifyingIrd = false, isComparingDiff = false,
                auditReport = null, computedHashes = emptyList(), redumpMatches = null, irdVerifyReport = null,
                irdParsedDescriptor = null, diffReport = null, diffFirstFile = null, diffSecondFile = null,
                externalKeyFile = state.externalKeyFile.takeUnless { state.externalKeyAuto },
                externalKeyLabel = state.externalKeyLabel.takeUnless { state.externalKeyAuto },
                externalKeyAuto = false,
            )
        }
    }

    fun closeInspectedIso() {
        inspectJob?.cancel()
        inspectGeneration.incrementAndGet()
        resetInspectionDependents()
        _session.update {
            it.copy(
                isInspectingIso = false,
                selectedTreePaths = emptySet(),
                safSourceDocUri = null,
                safSourceTreeUri = null,
                safSourceName = null,
                sector0Table = null,
                auditReport = null,
                lastExtractResult = null,
                lastExtractDirLabel = null,
                irdVerifyReport = null,
                computedHashes = emptyList(),
                redumpMatches = null,
                lastExportedSidecars = emptyList(),
                isEditingIsoSfo = false,
                isoSfoEditor = null,
            )
        }
    }

    fun toggleTreePath(path: String) {
        _session.update { s ->
            val next = if (path in s.selectedTreePaths) s.selectedTreePaths - path else s.selectedTreePaths + path
            s.copy(selectedTreePaths = next)
        }
    }

    fun selectAllTreeFiles(paths: Set<String>) {
        _session.update { it.copy(selectedTreePaths = paths) }
    }

    fun clearTreeSelection() {
        _session.update { it.copy(selectedTreePaths = emptySet()) }
    }

    // #4 Auditoria pré-montagem
    fun runPreMountAudit(fat32Target: Boolean = _session.value.auditFat32Target) {
        val current = repository.isoInspection.value ?: return
        auditJob?.cancel()
        val myGen = auditGeneration.incrementAndGet()
        val snap = _session.value
        val localFile = currentLocalIsoFile()
        val hasExternalKey = snap.externalKeyHex.isNotBlank() || snap.externalKeyFile != null || snap.externalKeyUri != null
        _session.update { it.copy(isAuditing = true, auditFat32Target = fat32Target) }
        auditJob = scope.launch {
            try {
                val report = repository.auditIso(
                    inspection = current.inspection,
                    file = localFile,
                    hasKey = hasExternalKey,
                    fat32Target = fat32Target,
                )
                if (auditGeneration.get() == myGen) {
                    _session.update { it.copy(auditReport = report, isAuditing = false) }
                }
            } catch (ce: CancellationException) {
                if (auditGeneration.get() == myGen) {
                    _session.update { it.copy(isAuditing = false) }
                }
                throw ce
            } catch (t: Throwable) {
                if (auditGeneration.get() == myGen) {
                    _session.update { it.copy(isAuditing = false) }
                    emitError(t)
                }
            } finally {
                if (auditGeneration.get() == myGen) {
                    _session.update { it.copy(isAuditing = false) }
                }
            }
        }
    }

    // #9 & #10 Extração completa ou seletiva + .66600+
    fun extractCurrentIsoLocal(selectedOnly: Boolean, splitBigFilesFat32: Boolean) {
        val current = repository.isoInspection.value ?: return
        val snap = _session.value
        val selected = if (selectedOnly) snap.selectedTreePaths.takeIf { it.isNotEmpty() } ?: return else null
        val localFile = currentLocalIsoFile()
        val safUri = current.sourceUri ?: snap.safSourceDocUri
        val safTree = current.treeUri ?: snap.safSourceTreeUri
        scope.launch {
            var outDir: File? = null
            try {
                outDir = withContext(ioDispatcher) {
                    val root = ensureSubdir(IsoToolsSubdir.EXTRACTED)
                    val stem = stripIsoSuffix(current.sourceName)
                    reserveUniqueDir(root, if (selectedOnly) "${stem}_sel" else stem)
                }
                val res = runManagedCoordinatorTask {
                    repository.extractIso(
                        isoFile = localFile,
                        isoUri = if (localFile == null) safUri else null,
                        isoTreeUri = safTree,
                        localOutputDir = outDir,
                        safTreeUri = null,
                        safFolderName = null,
                        keyInput = snap.externalKeyHex.takeIf { it.isNotBlank() },
                        keyFile = snap.externalKeyFile,
                        keyUri = snap.externalKeyUri,
                        selectedPaths = selected,
                        options = IsoExtractOptions(splitFat32BigFiles = splitBigFilesFat32),
                    )
                }
                _session.update {
                    it.copy(
                        lastExtractResult = res,
                        lastExtractDirLabel = outDir.absolutePath,
                    )
                }
                _events.tryEmit(
                    IsoToolsEvent.ShowPush(
                        title = current.sourceName,
                        body = str(R.string.iso_msg_extracted, res.extractedFiles, outDir.name),
                    ),
                )
            } catch (ce: CancellationException) {
                throw ce
            } catch (t: Throwable) {
                emitError(t)
            } finally {
                outDir?.let(::releaseReservation)
            }
        }
    }

    fun extractCurrentIsoToSaf(targetTreeUri: Uri, selectedOnly: Boolean, splitBigFilesFat32: Boolean) {
        val current = repository.isoInspection.value ?: return
        val snap = _session.value
        val selected = if (selectedOnly) snap.selectedTreePaths.takeIf { it.isNotEmpty() } ?: return else null
        val localFile = currentLocalIsoFile()
        val safUri = current.sourceUri ?: snap.safSourceDocUri
        val safTree = current.treeUri ?: snap.safSourceTreeUri
        val folderName = sanitizeStem(
            stripIsoSuffix(current.sourceName) + if (selectedOnly) "_sel" else "",
            "iso_extracted",
        )
        scope.launch {
            try {
                val res = runManagedCoordinatorTask {
                    repository.extractIso(
                        isoFile = localFile,
                        isoUri = if (localFile == null) safUri else null,
                        isoTreeUri = safTree,
                        localOutputDir = null,
                        safTreeUri = targetTreeUri,
                        safFolderName = folderName,
                        keyInput = snap.externalKeyHex.takeIf { it.isNotBlank() },
                        keyFile = snap.externalKeyFile,
                        keyUri = snap.externalKeyUri,
                        selectedPaths = selected,
                        options = IsoExtractOptions(splitFat32BigFiles = splitBigFilesFat32),
                    )
                }
                _session.update {
                    it.copy(
                        lastExtractResult = res,
                        lastExtractDirLabel = "SAF: $folderName",
                    )
                }
                _events.tryEmit(
                    IsoToolsEvent.ShowPush(
                        title = current.sourceName,
                        body = str(R.string.iso_msg_extracted, res.extractedFiles, folderName),
                    ),
                )
            } catch (ce: CancellationException) {
                throw ce
            } catch (t: Throwable) {
                emitError(t)
            }
        }
    }

    // #6 Editar PARAM.SFO da ISO inspecionada
    fun openInspectedIsoSfoEditor() {
        val current = repository.isoInspection.value ?: return
        val doc = current.inspection.sfo
        if (doc == null) {
            _events.tryEmit(IsoToolsEvent.ShowSnackbar(str(R.string.iso_err_sfo_unavailable)))
            return
        }
        val sidecarDir = ensureSubdir(IsoToolsSubdir.SIDECARS)
        val virtualFile = File(sidecarDir, "${sanitizeStem(stripIsoSuffix(current.sourceName), "DISC")}_PARAM.SFO")
        val localIso = currentLocalIsoFile()
        val canInPlace = localIso != null &&
            !IsoSplitFiles.isPartName(localIso.name) &&
            !current.inspection.isEncrypted
        _session.update {
            it.copy(
                isEditingIsoSfo = true,
                isoSfoEditor = SfoEditorState(
                    file = virtualFile,
                    document = doc,
                    fields = RealPkgWorkspaceRepository.toSfoFields(doc),
                    packageSource = null,
                    safUri = current.sourceUri,
                ),
                isoSfoSaveInPlace = canInPlace,
                isoSfoSavedNotice = null,
                isoSfoReportNotice = null,
            )
        }
    }

    fun closeIsoSfoEditor() {
        _session.update {
            it.copy(
                isEditingIsoSfo = false,
                isoSfoSavedNotice = null,
                isoSfoReportNotice = null,
            )
        }
    }

    fun setIsoSfoSaveInPlace(inPlace: Boolean) {
        _session.update { it.copy(isoSfoSaveInPlace = inPlace) }
    }

    fun toggleBackupSfoOnSave(enabled: Boolean) {
        scope.launch {
            runCatching {
                preferencesStore.updatePreferences { it.copy(backupSfoOnSave = enabled) }
            }.onFailure { err ->
                if (err is CancellationException) throw err
                _events.tryEmit(IsoToolsEvent.ShowSnackbar(str(R.string.preferences_save_failed)))
            }
        }
    }

    fun dismissIsoSfoNotice() {
        _session.update { it.copy(isoSfoSavedNotice = null, isoSfoReportNotice = null) }
    }

    fun createIsoSfoPreset(
        kind: SfoPresetKind,
        title: String,
        titleId: String,
        appVer: String,
        version: String,
        systemVersion: String,
    ) {
        val currentEditor = _session.value.isoSfoEditor ?: return
        val doc = SfoTemplateFactory.createPreset(
            kind = kind,
            title = title,
            titleId = titleId,
            appVer = appVer,
            version = version,
            systemVersion = systemVersion,
        )
        _session.update {
            it.copy(
                isoSfoEditor = currentEditor.copy(
                    document = doc,
                    fields = RealPkgWorkspaceRepository.toSfoFields(doc),
                ),
            )
        }
    }

    fun importIsoSfoXml(file: File) {
        scope.launch {
            try {
                val loaded = repository.importSfoXml(file)
                val currentEditor = _session.value.isoSfoEditor
                _session.update {
                    it.copy(
                        isoSfoEditor = (currentEditor ?: loaded).copy(
                            document = loaded.document,
                            fields = loaded.fields,
                        ),
                    )
                }
            } catch (ce: CancellationException) {
                throw ce
            } catch (t: Throwable) {
                emitError(t)
            }
        }
    }

    fun exportIsoSfoXml(fields: List<SfoFieldUi>) {
        val editor = _session.value.isoSfoEditor ?: return
        scope.launch {
            var outFile: File? = null
            try {
                val updatedDoc = RealPkgWorkspaceRepository.applySfoFields(editor.document, fields)
                outFile = withContext(ioDispatcher) {
                    val dir = ensureSubdir(IsoToolsSubdir.SIDECARS)
                    val stem = updatedDoc.titleId?.takeIf { it.isNotBlank() } ?: "PARAM"
                    reserveUniqueFile(dir, stem, "_sfo", ".xml")
                }
                val saved = repository.exportSfoXml(updatedDoc, outFile)
                val msg = str(R.string.pkg_msg_sfo_xml_exported, saved.absolutePath)
                _session.update { it.copy(isoSfoSavedNotice = msg) }
                _events.tryEmit(IsoToolsEvent.ShowSnackbar(msg))
            } catch (ce: CancellationException) {
                throw ce
            } catch (t: Throwable) {
                emitError(t)
            } finally {
                outFile?.let(::releaseReservation)
            }
        }
    }

    fun exportIsoSfoReadableReport(fields: List<SfoFieldUi>) {
        val editor = _session.value.isoSfoEditor ?: return
        scope.launch {
            var outFile: File? = null
            try {
                val updatedDoc = RealPkgWorkspaceRepository.applySfoFields(editor.document, fields)
                val reportText = SfoFormatter.toReadableReport(updatedDoc)
                outFile = withContext(ioDispatcher) {
                    val dir = ensureSubdir(IsoToolsSubdir.SIDECARS)
                    val stem = updatedDoc.titleId?.takeIf { it.isNotBlank() } ?: "PARAM"
                    reserveUniqueFile(dir, stem, "_sfo", ".txt")
                }
                withContext(ioDispatcher) { outFile.writeText(reportText, Charsets.UTF_8) }
                _session.update {
                    it.copy(
                        isoSfoReportNotice = reportText,
                        isoSfoSavedNotice = str(R.string.pkg_msg_sfo_report_saved, outFile.name),
                    )
                }
            } catch (ce: CancellationException) {
                throw ce
            } catch (t: Throwable) {
                emitError(t)
            } finally {
                outFile?.let(::releaseReservation)
            }
        }
    }

    fun saveInspectedIsoSfo(fields: List<SfoFieldUi>, safOutTreeUri: Uri? = null) {
        val gen = inspectGeneration.get()
        val currentIso = repository.isoInspection.value ?: return
        val editor = _session.value.isoSfoEditor ?: return
        if (_session.value.isSavingIsoSfo) return
        val snap = _session.value
        _session.update { it.copy(isSavingIsoSfo = true, isoSfoSavedNotice = null) }
        scope.launch {
            var reservedCopy: File? = null
            try {
                val updatedDoc = RealPkgWorkspaceRepository.applySfoFields(editor.document, fields)
                val newBytes = SfoWriter.write(updatedDoc)
                if (preferencesStore.preferences.value.backupSfoOnSave && currentIso.inspection.sfoBytes != null) {
                    withContext(ioDispatcher) {
                        val backupDir = ensureSubdir(IsoToolsSubdir.SIDECARS)
                        val bak = reserveUniqueFile(
                            backupDir,
                            stripIsoSuffix(currentIso.sourceName),
                            "_PARAM.SFO",
                            ".bak",
                        )
                        try {
                            writeExclusive(bak, currentIso.inspection.sfoBytes!!)
                        } finally {
                            releaseReservation(bak)
                        }
                    }
                }
                val localIso = currentLocalIsoFile()
                if (localIso != null && safOutTreeUri == null) {
                    val canInPlace = snap.isoSfoSaveInPlace &&
                        !IsoSplitFiles.isPartName(localIso.name) &&
                        !currentIso.inspection.isEncrypted
                    val copyOut = if (canInPlace) {
                        null
                    } else {
                        withContext(ioDispatcher) {
                            reserveUniqueFile(
                                ensureSubdir(IsoToolsSubdir.CONVERTED),
                                stripIsoSuffix(localIso.name),
                                "_sfo",
                                ".iso",
                            )
                        }.also { reservedCopy = it }
                    }
                    val res = runManagedCoordinatorTask {
                        repository.patchIsoSfoDocument(localIso, newBytes, copyOut)
                    }
                    when (res) {
                        is IsoSfoDocumentResult.InPlace -> {
                            val msg = str(R.string.iso_msg_sfo_patched_inplace, localIso.name)
                            _session.update {
                                it.copy(
                                    isoSfoSavedNotice = msg,
                                    isoSfoEditor = editor.copy(
                                        document = updatedDoc,
                                        fields = RealPkgWorkspaceRepository.toSfoFields(updatedDoc),
                                    ),
                                )
                            }
                            _events.tryEmit(IsoToolsEvent.ShowSnackbar(msg))
                            val refreshed = repository.inspectIso(
                                file = localIso,
                                keyInput = snap.externalKeyHex.takeIf { it.isNotBlank() },
                                keyFile = snap.externalKeyFile,
                                keyUri = snap.externalKeyUri,
                                publish = false,
                            )
                            if (inspectGeneration.get() == gen) repository.publishIsoInspection(refreshed)
                        }
                        is IsoSfoDocumentResult.Copy -> {
                            val out = res.build.outputFiles.firstOrNull() ?: copyOut
                            val label = out?.name ?: res.build.outputLabels.firstOrNull().orEmpty()
                            val msg = str(R.string.iso_msg_sfo_patched_copy, label)
                            _session.update { it.copy(isoSfoSavedNotice = msg) }
                            _events.tryEmit(IsoToolsEvent.ShowPush(localIso.name, msg, inspectFile = out))
                        }
                    }
                } else {
                    val srcUri = currentIso.sourceUri ?: snap.safSourceDocUri
                        ?: throw IOException(str(R.string.iso_err_pick_saf_output))
                    val targetTree = safOutTreeUri
                        ?: throw IOException(str(R.string.iso_err_pick_saf_output))
                    val outName = "${sanitizeStem(stripIsoSuffix(currentIso.sourceName), "image")}_sfo.iso"
                    runManagedCoordinatorTask {
                        repository.patchIsoSfoDocument(
                            uri = srcUri,
                            newSfoBytes = newBytes,
                            safOutTreeUri = targetTree,
                            safOutName = outName,
                            treeUri = currentIso.treeUri ?: snap.safSourceTreeUri,
                        )
                    }
                    val msg = str(R.string.iso_msg_sfo_patched_copy, outName)
                    _session.update { it.copy(isoSfoSavedNotice = msg) }
                    _events.tryEmit(IsoToolsEvent.ShowPush(currentIso.sourceName, msg))
                }
            } catch (ce: CancellationException) {
                throw ce
            } catch (t: Throwable) {
                emitError(t)
            } finally {
                reservedCopy?.let(::releaseReservation)
                _session.update { it.copy(isSavingIsoSfo = false) }
            }
        }
    }

    // #11 Verificar .ird 1:1
    fun loadAndVerifyIrd(irdFile: File) {
        irdVerifyJob?.cancel()
        val myGen = irdVerifyGeneration.incrementAndGet()
        val localIso = currentLocalIsoFile()
        val snap = _session.value
        _session.update {
            it.copy(
                irdVerifyFile = irdFile,
                isVerifyingIrd = true,
                irdVerifyReport = null,
            )
        }
        irdVerifyJob = scope.launch {
            try {
                val parsed = repository.parseIrd(irdFile)
                if (irdVerifyGeneration.get() == myGen) {
                    _session.update { it.copy(irdParsedDescriptor = parsed) }
                }
                if (localIso != null) {
                    val key16 = resolveOptionalKey16(snap.externalKeyHex, snap.externalKeyFile, snap.externalKeyUri)
                    val report = runManagedCoordinatorTask {
                        repository.verifyIsoWithIrd(localIso, irdFile, key16)
                    }
                    if (irdVerifyGeneration.get() == myGen) {
                        _session.update { it.copy(irdVerifyReport = report, isVerifyingIrd = false) }
                        val msgRes = if (report.isValid) R.string.iso_msg_ird_valid else R.string.iso_msg_ird_mismatch
                        _events.tryEmit(IsoToolsEvent.ShowPush(irdFile.name, str(msgRes, report.matchedFiles, report.totalExpectedFiles)))
                    }
                } else {
                    if (irdVerifyGeneration.get() == myGen) {
                        _session.update { it.copy(isVerifyingIrd = false) }
                    }
                }
            } catch (ce: CancellationException) {
                if (irdVerifyGeneration.get() == myGen) {
                    _session.update { it.copy(isVerifyingIrd = false) }
                }
                throw ce
            } catch (t: Throwable) {
                if (irdVerifyGeneration.get() == myGen) {
                    _session.update { it.copy(isVerifyingIrd = false) }
                    emitError(t)
                }
            } finally {
                if (irdVerifyGeneration.get() == myGen) {
                    _session.update { it.copy(isVerifyingIrd = false) }
                }
            }
        }
    }

    // #12 Diff entre duas ISOs
    fun openDiffSheet(preloadCurrentAsFirst: Boolean = true) {
        val currentLocal = if (preloadCurrentAsFirst) currentLocalIsoFile() else null
        _session.update {
            it.copy(
                showDiffSheet = true,
                diffFirstFile = currentLocal ?: it.diffFirstFile,
            )
        }
    }

    fun closeDiffSheet() {
        diffJob?.cancel()
        diffGeneration.incrementAndGet()
        _session.update { it.copy(showDiffSheet = false, isComparingDiff = false) }
    }

    fun setDiffFirstIso(file: File) {
        val second = _session.value.diffSecondFile
        _session.update { it.copy(diffFirstFile = file, diffReport = null) }
        if (second != null) runIsoDiff(file, second)
    }

    fun setDiffSecondIso(file: File) {
        val first = _session.value.diffFirstFile
        _session.update { it.copy(diffSecondFile = file, diffReport = null) }
        if (first != null) runIsoDiff(first, file)
    }

    fun runIsoDiff(first: File? = _session.value.diffFirstFile, second: File? = _session.value.diffSecondFile) {
        if (first == null || second == null) return
        diffJob?.cancel()
        val myGen = diffGeneration.incrementAndGet()
        _session.update {
            it.copy(
                diffFirstFile = first,
                diffSecondFile = second,
                isComparingDiff = true,
                diffReport = null,
            )
        }
        diffJob = scope.launch {
            try {
                val report = withContext(ioDispatcher) { repository.diffIsos(first, second) }
                if (diffGeneration.get() == myGen) {
                    _session.update { it.copy(diffReport = report, isComparingDiff = false) }
                }
            } catch (ce: CancellationException) {
                if (diffGeneration.get() == myGen) {
                    _session.update { it.copy(isComparingDiff = false) }
                }
                throw ce
            } catch (t: Throwable) {
                if (diffGeneration.get() == myGen) {
                    _session.update { it.copy(isComparingDiff = false) }
                    emitError(t)
                }
            } finally {
                if (diffGeneration.get() == myGen) {
                    _session.update { it.copy(isComparingDiff = false) }
                }
            }
        }
    }

    // #13 Hash completo (CRC32/MD5/SHA-1/SHA-256) e Redump .dat/.sfv/.md5/.sha1
    fun computeCurrentIsoHashes() {
        val current = repository.isoInspection.value ?: return
        hashJob?.cancel()
        val myGen = hashGeneration.incrementAndGet()
        val snap = _session.value
        val localFile = currentLocalIsoFile()
        _session.update { it.copy(isComputingHashes = true, redumpMatches = null) }
        hashJob = scope.launch {
            try {
                val list = runManagedCoordinatorTask {
                    if (localFile != null) {
                        listOf(repository.hashIso(localFile))
                    } else {
                        val uri = current.sourceUri ?: snap.safSourceDocUri
                            ?: throw IOException(str(R.string.saf_not_local))
                        listOf(
                            repository.hashIso(
                                uri = uri,
                                displayName = current.sourceName,
                                treeUri = current.treeUri ?: snap.safSourceTreeUri,
                            ),
                        )
                    }
                }
                if (hashGeneration.get() == myGen) {
                    _session.update { it.copy(computedHashes = list, isComputingHashes = false) }
                    _events.tryEmit(IsoToolsEvent.ShowSnackbar(str(R.string.pkg_msg_hashes_ok, current.sourceName)))
                }
            } catch (ce: CancellationException) {
                if (hashGeneration.get() == myGen) {
                    _session.update { it.copy(isComputingHashes = false) }
                }
                throw ce
            } catch (t: Throwable) {
                if (hashGeneration.get() == myGen) {
                    _session.update { it.copy(isComputingHashes = false) }
                    emitError(t)
                }
            } finally {
                if (hashGeneration.get() == myGen) {
                    _session.update { it.copy(isComputingHashes = false) }
                }
            }
        }
    }

    fun computeCueTrackHashes(cueFile: File) {
        hashJob?.cancel()
        val myGen = hashGeneration.incrementAndGet()
        _session.update { it.copy(isComputingHashes = true, redumpMatches = null) }
        hashJob = scope.launch {
            try {
                val hashes = runManagedCoordinatorTask { repository.hashCue(cueFile) }
                if (hashGeneration.get() == myGen) {
                    _session.update { it.copy(computedHashes = hashes, isComputingHashes = false) }
                    _events.tryEmit(IsoToolsEvent.ShowSnackbar(str(R.string.pkg_msg_hashes_ok, cueFile.name)))
                }
            } catch (ce: CancellationException) {
                if (hashGeneration.get() == myGen) {
                    _session.update { it.copy(isComputingHashes = false) }
                }
                throw ce
            } catch (t: Throwable) {
                if (hashGeneration.get() == myGen) {
                    _session.update { it.copy(isComputingHashes = false) }
                    emitError(t)
                }
            } finally {
                if (hashGeneration.get() == myGen) {
                    _session.update { it.copy(isComputingHashes = false) }
                }
            }
        }
    }

    fun verifyAgainstRedumpDat(datFile: File) {
        hashJob?.cancel()
        val myGen = hashGeneration.incrementAndGet()
        val existingHashes = _session.value.computedHashes
        val localFile = currentLocalIsoFile()
        _session.update { it.copy(redumpDatFile = datFile, isComputingHashes = existingHashes.isEmpty()) }
        hashJob = scope.launch {
            try {
                val hashesToCheck = if (existingHashes.isNotEmpty()) {
                    existingHashes
                } else if (localFile != null) {
                    listOf(runManagedCoordinatorTask { repository.hashIso(localFile) })
                } else {
                    val current = repository.isoInspection.value ?: throw IOException(str(R.string.saf_not_local))
                    val uri = current.sourceUri ?: _session.value.safSourceDocUri ?: throw IOException(str(R.string.saf_not_local))
                    listOf(runManagedCoordinatorTask { repository.hashIso(uri, current.sourceName, current.treeUri) })
                }
                val refs = repository.isoKit().parseHashReferences(datFile)
                val matches = hashesToCheck.flatMap { actual ->
                    repository.isoKit().verifyHashes(actual, refs)
                }
                if (hashGeneration.get() == myGen) {
                    _session.update {
                        it.copy(
                            computedHashes = hashesToCheck,
                            redumpMatches = matches,
                            isComputingHashes = false,
                        )
                    }
                    val msg = if (matches.isNotEmpty()) {
                        str(R.string.iso_msg_redump_matched, matches.first().name)
                    } else {
                        str(R.string.iso_msg_redump_no_match, datFile.name)
                    }
                    _events.tryEmit(IsoToolsEvent.ShowSnackbar(msg))
                }
            } catch (ce: CancellationException) {
                if (hashGeneration.get() == myGen) {
                    _session.update { it.copy(isComputingHashes = false) }
                }
                throw ce
            } catch (t: Throwable) {
                if (hashGeneration.get() == myGen) {
                    _session.update { it.copy(isComputingHashes = false) }
                    emitError(t)
                }
            } finally {
                if (hashGeneration.get() == myGen) {
                    _session.update { it.copy(isComputingHashes = false) }
                }
            }
        }
    }

    // #14 Exportar sidecars ([name].SFO, [name].PNG, PIC1.PNG, TITLE_ID.PNG)
    fun exportInspectedSidecars(includePic1: Boolean, includeTitleCover: Boolean) {
        val current = repository.isoInspection.value ?: return
        val localIso = currentLocalIsoFile()
        scope.launch {
            try {
                val targetAnchor = withContext(ioDispatcher) {
                    val parentWritable = localIso?.absoluteFile?.parentFile?.canWrite() == true
                    if (localIso != null && parentWritable) {
                        val base = IsoSplitFiles.normalizeBaseFile(localIso)
                        val stem = base.nameWithoutExtension
                        val hasExisting = listOf("$stem.SFO", "$stem.PNG", "$stem.PIC1.PNG").any {
                            File(base.parentFile, it).exists()
                        }
                        if (!hasExisting) {
                            localIso
                        } else {
                            reserveAnchorInSidecarsDir(current.sourceName)
                        }
                    } else {
                        reserveAnchorInSidecarsDir(current.sourceName)
                    }
                }
                val exported = runManagedCoordinatorTask {
                    repository.exportIsoSidecars(
                        inspection = current.inspection,
                        isoFile = targetAnchor,
                        includePic1 = includePic1,
                        includeTitleCover = includeTitleCover,
                    )
                }
                _session.update { it.copy(lastExportedSidecars = exported) }
                _events.tryEmit(
                    IsoToolsEvent.ShowPush(
                        title = current.sourceName,
                        body = str(R.string.iso_msg_sidecars_exported, exported.size),
                    ),
                )
            } catch (ce: CancellationException) {
                throw ce
            } catch (t: Throwable) {
                emitError(t)
            }
        }
    }

    private fun reserveAnchorInSidecarsDir(sourceName: String): File {
        val dir = ensureSubdir(IsoToolsSubdir.SIDECARS)
        val baseStem = sanitizeStem(stripIsoSuffix(sourceName), "image")
        var idx = 1
        while (true) {
            val candidateStem = if (idx == 1) baseStem else "${baseStem}_$idx"
            val conflict = listOf(".SFO", ".PNG", ".PIC1.PNG").any { File(dir, "$candidateStem$it").exists() }
            if (!conflict) return File(dir, "$candidateStem.iso")
            idx++
        }
    }

    // #15 Inspetor de Discos Clássicos
    fun openClassicInspectorSheet(initialFile: File? = null) {
        if (initialFile != null) {
            openClassicInspector(initialFile, inferClassicKind(initialFile))
        } else {
            _session.update { it.copy(showClassicInspectorSheet = true) }
        }
    }

    fun closeClassicInspectorSheet() {
        classicInspectJob?.cancel()
        classicInspectGeneration.incrementAndGet()
        _session.update { it.copy(showClassicInspectorSheet = false, isInspectingClassic = false) }
    }

    fun openClassicInspector(file: File, kind: ClassicImageKind = inferClassicKind(file)) {
        classicInspectJob?.cancel()
        val myGen = classicInspectGeneration.incrementAndGet()
        _session.update {
            it.copy(
                showClassicInspectorSheet = true,
                classicInspectorFile = file,
                classicInspectorKind = kind,
                isInspectingClassic = true,
                classicReport = null,
            )
        }
        classicInspectJob = scope.launch {
            try {
                val report = if (kind == ClassicImageKind.CLASSIC1) {
                    runManagedCoordinatorTask { repository.inspectClassicImage(file, kind) }
                } else {
                    repository.inspectClassicImage(file, kind)
                }
                if (classicInspectGeneration.get() == myGen) {
                    _session.update { it.copy(classicReport = report, isInspectingClassic = false) }
                }
            } catch (ce: CancellationException) {
                if (classicInspectGeneration.get() == myGen) {
                    _session.update { it.copy(isInspectingClassic = false) }
                }
                throw ce
            } catch (t: Throwable) {
                if (classicInspectGeneration.get() == myGen) {
                    _session.update { it.copy(isInspectingClassic = false) }
                    emitError(t)
                }
            } finally {
                if (classicInspectGeneration.get() == myGen) {
                    _session.update { it.copy(isInspectingClassic = false) }
                }
            }
        }
    }

    // #16 Compartilhar com wMANdroid + FTP direto ao Console conectado
    fun shareCurrentIso() {
        val current = repository.isoInspection.value ?: return
        val snap = _session.value
        val titleId = current.inspection.sfo?.titleId.orEmpty()
        val remoteDir = defaultFtpFolderForHint(current.inspection.isoPlatformHint).remotePath
        val chooserTitle = str(R.string.iso_share_chooser_title)
        try {
            val localFile = currentLocalIsoFile()
            val intent = if (localFile != null) {
                repository.buildShareIsoIntent(localFile, chooserTitle, titleId, remoteDir)
            } else {
                val ctx = context ?: throw IOException(str(R.string.pkg_err_saf_context_unavailable))
                val docUri = current.sourceUri ?: snap.safSourceDocUri
                    ?: throw IOException(str(R.string.error_share))
                val treeUri = current.treeUri ?: snap.safSourceTreeUri
                val uris = if (treeUri != null && IsoSplitFiles.isPartName(current.sourceName)) {
                    runCatching {
                        SafSourceOpener.siblingPartUris(ctx, docUri, treeUri, current.sourceName)
                    }.getOrDefault(listOf(docUri)).ifEmpty { listOf(docUri) }
                } else {
                    listOf(docUri)
                }
                repository.buildShareIsoIntent(uris, current.sourceName, chooserTitle)
            }
            _events.tryEmit(IsoToolsEvent.StartIntent(intent))
        } catch (t: Throwable) {
            emitError(t)
        }
    }

    fun shareIsoOrPkgFile(file: File, isPkgOutput: Boolean = false) {
        try {
            val intent = if (isPkgOutput || file.extension.equals("pkg", ignoreCase = true)) {
                repository.buildShareOrInstallIntent(
                    pkgFile = file,
                    contentId = "",
                    titleId = "",
                    isFat32Split = false,
                    partsCount = 1,
                )
            } else {
                repository.buildShareIsoIntent(file, str(R.string.iso_share_chooser_title))
            }
            _events.tryEmit(IsoToolsEvent.StartIntent(intent))
        } catch (t: Throwable) {
            emitError(t)
        }
    }

    fun openFtpUploadSheet(file: File? = currentLocalIsoFile()) {
        if (file == null) {
            _events.tryEmit(IsoToolsEvent.ShowSnackbar(str(R.string.saf_not_local)))
            return
        }
        _session.update {
            it.copy(
                showFtpUploadSheet = true,
                ftpTargetFile = file,
                lastFtpResult = null,
            )
        }
    }

    fun closeFtpUploadSheet() {
        if (_session.value.isUploadingFtp) return
        _session.update { it.copy(showFtpUploadSheet = false) }
    }

    fun uploadIsoViaFtp(
        folder: ConsoleIsoFtpFolder,
        includeWmtmpSidecars: Boolean,
        port: Int = ConsoleFtpClient.DEFAULT_FTP_PORT,
        username: String = ConsoleFtpClient.DEFAULT_ANONYMOUS_USER,
        password: String = ConsoleFtpClient.DEFAULT_ANONYMOUS_PASS,
    ) {
        val file = _session.value.ftpTargetFile ?: currentLocalIsoFile() ?: return
        val connected = consoleConnectionManager?.state?.value as? ConsoleConnectionState.Connected
        val host = connected?.host ?: preferencesStore.preferences.value.activeConsole?.host
        if (host.isNullOrBlank()) {
            _events.tryEmit(IsoToolsEvent.ShowSnackbar(str(R.string.iso_ftp_connect_required)))
            return
        }
        if (_session.value.isUploadingFtp) return
        _session.update { it.copy(isUploadingFtp = true, lastFtpResult = null) }
        scope.launch {
            var tempSidecarFiles: List<File> = emptyList()
            try {
                val sidecars = if (includeWmtmpSidecars) {
                    withContext(ioDispatcher) { collectOrStageWmtmpSidecars(file) }.also { tempSidecarFiles = it.second }.first
                } else {
                    emptyList()
                }
                val config = FtpTargetConfig(
                    host = host,
                    port = port,
                    username = username.ifBlank { ConsoleFtpClient.DEFAULT_ANONYMOUS_USER },
                    password = password,
                    remoteDir = folder.remotePath,
                )
                val res = runManagedCoordinatorTask {
                    repository.uploadIsoToConsoleFtp(file, config, sidecars)
                }
                _session.update { it.copy(lastFtpResult = res, isUploadingFtp = false) }
                _events.tryEmit(
                    IsoToolsEvent.ShowPush(
                        title = file.name,
                        body = str(R.string.iso_msg_ftp_uploaded, res.uploadedFiles.size, res.remoteDir),
                    ),
                )
            } catch (ce: CancellationException) {
                throw ce
            } catch (t: Throwable) {
                emitError(t)
            } finally {
                tempSidecarFiles.forEach { runCatching { it.delete() } }
                _session.update { it.copy(isUploadingFtp = false) }
            }
        }
    }

    private fun collectOrStageWmtmpSidecars(isoFile: File): Pair<List<File>, List<File>> {
        val base = IsoSplitFiles.normalizeBaseFile(isoFile.absoluteFile)
        val stem = base.nameWithoutExtension
        val parent = base.parentFile
        val existing = buildList {
            if (parent != null) {
                listOf("$stem.SFO", "$stem.PNG", "$stem.PIC1.PNG").forEach { name ->
                    val candidate = File(parent, name)
                    if (candidate.isFile) add(candidate)
                }
            }
        }
        if (existing.isNotEmpty()) return existing to emptyList()
        val inspection = repository.isoInspection.value?.inspection ?: return emptyList<File>() to emptyList()
        val cacheRoot = context?.cacheDir ?: ensureSubdir(IsoToolsSubdir.SIDECARS)
        val stageDir = File(cacheRoot, "wmtmp_${System.nanoTime()}").apply { mkdirs() }
        val staged = mutableListOf<File>()
        inspection.sfoBytes?.let { bytes ->
            val f = File(stageDir, "$stem.SFO")
            f.writeBytes(bytes)
            staged += f
        }
        inspection.icon0?.let { bytes ->
            val f = File(stageDir, "$stem.PNG")
            f.writeBytes(bytes)
            staged += f
        }
        return staged to (staged + stageDir)
    }

    // ------------------------------------------------------------------ Aba 2: Criar ISO (#17–#28)

    fun loadCreateSourceFolder(folder: File) {
        scope.launch {
            try {
                val (validation, presence) = withContext(ioDispatcher) {
                    val v = IsoFolderValidator.validate(folder)
                    val p = runCatching { IsoSfbAndLicTools.presence(folder) }.getOrNull()
                    v to p
                }
                _session.update {
                    it.copy(
                        createFolderSource = folder,
                        createFolderValidation = validation,
                        createFolderPresence = presence,
                    )
                }
            } catch (ce: CancellationException) {
                throw ce
            } catch (t: Throwable) {
                emitError(t)
            }
        }
    }

    fun setCreateLocalOutputDir(dir: File) {
        _session.update {
            it.copy(
                createLocalOutputDir = dir.absolutePath,
                createSafTreeUri = null,
                createSafTreeLabel = null,
            )
        }
    }

    fun setCreateSafOutputTree(uri: Uri, label: String) {
        _session.update { it.copy(createSafTreeUri = uri, createSafTreeLabel = label) }
    }

    fun clearCreateSafOutputTree() {
        _session.update { it.copy(createSafTreeUri = null, createSafTreeLabel = null) }
    }

    // #17, #19–#24, #27 Criar ISO de Pasta (Local ou SAF)
    fun buildIsoFromFolderAction(
        sourceDir: File,
        requestedFileName: String,
        options: IsoBuildOptions,
        splitFat32: Boolean,
        sanitizeForWebman: Boolean,
        allowExtendedAscii: Boolean,
        maxPartBytes: Long = FAT32_ISO_SPLIT_SIZE,
    ) {
        val snap = _session.value
        val safTree = snap.createSafTreeUri
        scope.launch {
            var reservedLocal: File? = null
            val startedAt = System.currentTimeMillis()
            try {
                val validation = snap.createFolderValidation?.takeIf { snap.createFolderSource == sourceDir }
                    ?: withContext(ioDispatcher) { IsoFolderValidator.validate(sourceDir) }
                val cleanBase = requestedFileName.trim().ifBlank { "${sourceDir.name}.iso" }.let {
                    if (it.endsWith(".iso", ignoreCase = true)) it else "$it.iso"
                }
                val res = if (safTree != null) {
                    runManagedCoordinatorTask {
                        repository.buildIsoFromFolder(
                            sourceDir = sourceDir,
                            localOutputFile = null,
                            safTreeUri = safTree,
                            safFileName = cleanBase,
                            options = options,
                            splitFat32 = splitFat32,
                            sanitizeForWebman = sanitizeForWebman,
                            allowExtendedAscii = allowExtendedAscii,
                            maxPartBytes = maxPartBytes,
                        )
                    }
                } else {
                    val outDir = snap.createLocalOutputDir?.let(::File) ?: ensureSubdir(IsoToolsSubdir.ISOS)
                    withContext(ioDispatcher) { assertNotInsideSource(sourceDir, outDir) }
                    val localTarget = withContext(ioDispatcher) {
                        reserveUniqueFile(outDir, stripIsoSuffix(cleanBase), "", ".iso")
                    }.also { reservedLocal = it }
                    runManagedCoordinatorTask {
                        repository.buildIsoFromFolder(
                            sourceDir = sourceDir,
                            localOutputFile = localTarget,
                            safTreeUri = null,
                            safFileName = null,
                            options = options,
                            splitFat32 = splitFat32,
                            sanitizeForWebman = sanitizeForWebman,
                            allowExtendedAscii = allowExtendedAscii,
                            maxPartBytes = maxPartBytes,
                        )
                    }
                }
                val elapsed = (System.currentTimeMillis() - startedAt).coerceAtLeast(1L)
                val primary = res.outputFiles.firstOrNull()
                val label = res.outputLabels.joinToString(", ").ifBlank { primary?.name ?: cleanBase }
                val summary = IsoSummaryOutcomeUi(
                    title = str(R.string.iso_msg_built_title),
                    subtitle = label,
                    summary = IsoOperationSummary(
                        sourceFiles = validation.fileCount.coerceAtLeast(res.fileCount),
                        sourceBytes = validation.totalDataBytes,
                        outputFiles = res.outputLabels.size.coerceAtLeast(res.outputFiles.size.coerceAtLeast(1)),
                        outputBytes = res.totalSize,
                        elapsedMs = elapsed,
                    ),
                    primaryFile = primary,
                )
                _session.update { it.copy(lastCreateSummary = summary) }
                _events.tryEmit(IsoToolsEvent.ShowPush(sourceDir.name, label, inspectFile = primary))
            } catch (ce: CancellationException) {
                throw ce
            } catch (t: Throwable) {
                emitError(t)
            } finally {
                reservedLocal?.let(::releaseReservation)
            }
        }
    }

    // #18 Criar ISO por Árvore Seletiva
    fun addTreeDraftFile(file: File, customIsoPath: String? = null) {
        val suggested = customIsoPath?.trim()?.trim('/')?.takeIf { it.isNotEmpty() }
            ?: suggestIsoVirtualPath(file)
        val id = "${System.nanoTime()}_${file.name}"
        _session.update { s ->
            s.copy(treeDraftItems = s.treeDraftItems + IsoTreeDraftItem(id = id, isoPath = suggested, localFile = file))
        }
    }

    fun addTreeDraftFolderContents(folder: File) {
        scope.launch {
            try {
                val discovered = withContext(ioDispatcher) {
                    val base = folder.toPath()
                    val added = ArrayList<IsoTreeDraftItem>()
                    Files.walk(base).use { stream ->
                        val iter = stream.iterator()
                        while (iter.hasNext()) {
                            val p = iter.next()
                            if (p == base) continue
                            val f = p.toFile()
                            if (f.isFile) {
                                val rel = base.relativize(p).toString().replace('\\', '/')
                                added += IsoTreeDraftItem(
                                    id = "${System.nanoTime()}_${added.size}",
                                    isoPath = rel,
                                    localFile = f,
                                )
                            }
                        }
                    }
                    added
                }
                _session.update { s -> s.copy(treeDraftItems = s.treeDraftItems + discovered) }
            } catch (t: Throwable) {
                emitError(t)
            }
        }
    }

    fun addGeneratedLicToTreeDraft(titleId: String) {
        scope.launch {
            try {
                val licBytes = repository.generateLicDat(titleId)
                val licPath = IsoKit.gameLicensePath
                _session.update { s ->
                    val filtered = s.treeDraftItems.filterNot { it.isoPath.equals(licPath, ignoreCase = true) }
                    s.copy(
                        treeDraftItems = filtered + IsoTreeDraftItem(
                            id = "lic_${System.nanoTime()}",
                            isoPath = licPath,
                            generatedBytes = licBytes,
                        ),
                    )
                }
            } catch (t: Throwable) {
                emitError(t)
            }
        }
    }

    fun updateTreeDraftPath(id: String, newIsoPath: String) {
        _session.update { s ->
            s.copy(
                treeDraftItems = s.treeDraftItems.map { item ->
                    if (item.id == id) item.copy(isoPath = newIsoPath) else item
                },
            )
        }
    }

    fun removeTreeDraftItem(id: String) {
        _session.update { s -> s.copy(treeDraftItems = s.treeDraftItems.filterNot { it.id == id }) }
    }

    fun clearTreeDraft() {
        _session.update { it.copy(treeDraftItems = emptyList()) }
    }

    fun buildIsoFromTreeDraft(
        outputFileName: String,
        splitFat32: Boolean,
        volumeId: String?,
        maxPartBytes: Long = FAT32_ISO_SPLIT_SIZE,
    ) {
        val snap = _session.value
        val draftItems = snap.treeDraftItems
        if (draftItems.isEmpty()) return
        scope.launch {
            var reservedOut: File? = null
            val startedAt = System.currentTimeMillis()
            try {
                val inputs = draftItems.map { item ->
                    val cleanPath = item.isoPath.trim().trim('/').replace('\\', '/')
                    when {
                        item.isDirectory -> IsoTreeInput.Directory(cleanPath)
                        item.generatedBytes != null -> IsoTreeInput.FromBytes(cleanPath, item.generatedBytes)
                        item.localFile != null -> IsoTreeInput.FromFile(cleanPath, item.localFile)
                        else -> throw IllegalArgumentException(cleanPath)
                    }
                }
                val outDir = snap.createLocalOutputDir?.let(::File) ?: ensureSubdir(IsoToolsSubdir.ISOS)
                val target = withContext(ioDispatcher) {
                    reserveUniqueFile(outDir, stripIsoSuffix(outputFileName), "", ".iso")
                }.also { reservedOut = it }
                val res = runManagedCoordinatorTask {
                    repository.buildIsoFromTree(
                        inputs = inputs,
                        outputFile = target,
                        splitFat32 = splitFat32,
                        maxPartBytes = maxPartBytes,
                        volumeId = volumeId?.trim()?.takeIf { it.isNotEmpty() },
                    )
                }
                val elapsed = (System.currentTimeMillis() - startedAt).coerceAtLeast(1L)
                val primary = res.outputFiles.firstOrNull() ?: target
                val summary = IsoSummaryOutcomeUi(
                    title = str(R.string.iso_msg_built_title),
                    subtitle = res.outputLabels.joinToString(", ").ifBlank { primary.name },
                    summary = IsoOperationSummary(
                        sourceFiles = draftItems.size,
                        sourceBytes = draftItems.sumOf { it.sizeBytes },
                        outputFiles = res.outputFiles.size.coerceAtLeast(1),
                        outputBytes = res.totalSize,
                        elapsedMs = elapsed,
                    ),
                    primaryFile = primary,
                )
                _session.update { it.copy(lastCreateSummary = summary) }
                _events.tryEmit(IsoToolsEvent.ShowPush(primary.name, summary.subtitle, inspectFile = primary))
            } catch (ce: CancellationException) {
                throw ce
            } catch (t: Throwable) {
                emitError(t)
            } finally {
                reservedOut?.let(::releaseReservation)
            }
        }
    }

    // #25 & #26 IRD Rebuild 1:1 & Gerar .ird
    fun setCreateIrdSourceFolder(folder: File) {
        _session.update { it.copy(createIrdSourceFolder = folder) }
    }

    fun loadCreateIrdFile(irdFile: File) {
        scope.launch {
            try {
                val parsed = repository.parseIrd(irdFile)
                _session.update { it.copy(createIrdFile = irdFile, createIrdDescriptor = parsed) }
            } catch (ce: CancellationException) {
                throw ce
            } catch (t: Throwable) {
                emitError(t)
            }
        }
    }

    fun setCreateGenIrdSourceIso(isoFile: File) {
        _session.update { it.copy(createGenIrdSourceIso = isoFile) }
    }

    fun rebuildIsoWithIrdAction(headerMode: IrdHeaderMode) {
        val snap = _session.value
        val sourceDir = snap.createIrdSourceFolder ?: return
        val ird = snap.createIrdDescriptor ?: return
        scope.launch {
            var reservedOut: File? = null
            val startedAt = System.currentTimeMillis()
            try {
                val outDir = snap.createLocalOutputDir?.let(::File) ?: ensureSubdir(IsoToolsSubdir.ISOS)
                withContext(ioDispatcher) { assertNotInsideSource(sourceDir, outDir) }
                val stem = "${ird.gameName.ifBlank { ird.gameId }} [${ird.gameId}]"
                val outIso = withContext(ioDispatcher) {
                    reserveUniqueFile(outDir, repository.sanitizeWebmanName(stem), "", ".iso")
                }.also { reservedOut = it }
                val res: IrdRebuildResult = runManagedCoordinatorTask {
                    repository.rebuildIsoWithIrd(sourceDir, ird, outIso, headerMode)
                }
                val elapsed = (System.currentTimeMillis() - startedAt).coerceAtLeast(1L)
                val summary = IsoSummaryOutcomeUi(
                    title = str(R.string.iso_ird_rebuild_done_title),
                    subtitle = outIso.name,
                    summary = IsoOperationSummary(
                        sourceFiles = res.verifiedFiles,
                        sourceBytes = res.totalSize,
                        outputFiles = 1,
                        outputBytes = res.totalSize,
                        elapsedMs = elapsed,
                    ),
                    primaryFile = outIso,
                )
                _session.update { it.copy(lastCreateSummary = summary) }
                _events.tryEmit(IsoToolsEvent.ShowPush(ird.gameId, outIso.name, inspectFile = outIso))
            } catch (ce: CancellationException) {
                throw ce
            } catch (t: Throwable) {
                emitError(t)
            } finally {
                reservedOut?.let(::releaseReservation)
            }
        }
    }

    fun generateIrdFromIsoAction(gameNameOverride: String?) {
        val isoFile = _session.value.createGenIrdSourceIso ?: currentLocalIsoFile() ?: return
        scope.launch {
            var reservedOut: File? = null
            val startedAt = System.currentTimeMillis()
            try {
                val outDir = ensureSubdir(IsoToolsSubdir.SIDECARS)
                val outFile = withContext(ioDispatcher) {
                    reserveUniqueFile(outDir, stripIsoSuffix(isoFile.name), "", ".ird")
                }.also { reservedOut = it }
                val desc = runManagedCoordinatorTask {
                    repository.generateIrdFromIso(
                        file = isoFile,
                        outputFile = outFile,
                        gameName = gameNameOverride?.trim()?.takeIf { it.isNotEmpty() },
                    )
                }
                val elapsed = (System.currentTimeMillis() - startedAt).coerceAtLeast(1L)
                val summary = IsoSummaryOutcomeUi(
                    title = str(R.string.iso_ird_generated_title),
                    subtitle = "${outFile.name} · ${desc.gameId}",
                    summary = IsoOperationSummary(
                        sourceFiles = desc.fileHashes.size,
                        sourceBytes = isoFile.length(),
                        outputFiles = 1,
                        outputBytes = outFile.length(),
                        elapsedMs = elapsed,
                    ),
                    primaryFile = null,
                )
                _session.update { it.copy(lastCreateSummary = summary) }
                _events.tryEmit(IsoToolsEvent.ShowPush(desc.gameId, outFile.name))
            } catch (ce: CancellationException) {
                throw ce
            } catch (t: Throwable) {
                emitError(t)
            } finally {
                reservedOut?.let(::releaseReservation)
            }
        }
    }

    // #28 Fila em Lote (Batch Queue)
    fun addBatchGameFolder(folder: File) {
        scope.launch {
            val candidates = withContext(ioDispatcher) {
                val directValid = IsoFolderValidator.validate(folder).isValid
                if (directValid) {
                    listOf(folder)
                } else {
                    val children = folder.listFiles()?.filter { it.isDirectory }?.sortedBy { it.name }.orEmpty()
                    val validChildren = children.filter { IsoFolderValidator.validate(it).isValid }
                    validChildren.ifEmpty { listOf(folder) }
                }
            }
            _session.update { s ->
                val existingPaths = s.batchFolders.map { it.absolutePath }.toHashSet()
                val appended = candidates.filter { it.absolutePath !in existingPaths }
                s.copy(batchFolders = s.batchFolders + appended, batchResults = emptyList())
            }
        }
    }

    fun removeBatchFolder(folder: File) {
        _session.update { s ->
            s.copy(batchFolders = s.batchFolders.filterNot { it.absolutePath == folder.absolutePath })
        }
    }

    fun clearBatchFolders() {
        _session.update { it.copy(batchFolders = emptyList(), batchResults = emptyList()) }
    }

    fun runBatchBuildIsos(
        splitFat32: Boolean,
        options: IsoBuildOptions,
        sanitizeNames: Boolean,
    ) {
        val snap = _session.value
        val folders = snap.batchFolders
        if (folders.isEmpty()) return
        scope.launch {
            val reservedFiles = ArrayList<File>(folders.size)
            try {
                val outDir = snap.createLocalOutputDir?.let(::File) ?: ensureSubdir(IsoToolsSubdir.ISOS)
                val requests = withContext(ioDispatcher) {
                    outDir.mkdirs()
                    folders.map { dir ->
                        val rawStem = if (sanitizeNames) repository.sanitizeWebmanName(dir.name) else dir.name
                        val reserved = reserveUniqueFile(outDir, rawStem, "", ".iso")
                        reservedFiles += reserved
                        BatchIsoRequest(
                            sourceDir = dir,
                            outputFile = reserved,
                            splitFat32 = splitFat32,
                            options = options,
                        )
                    }
                }
                val results = runManagedCoordinatorTask { repository.buildIsosBatch(requests) }
                _session.update { it.copy(batchResults = results) }
                val okCount = results.count { it.succeeded }
                val failCount = results.size - okCount
                _events.tryEmit(
                    IsoToolsEvent.ShowPush(
                        title = str(R.string.iso_create_mode_batch),
                        body = str(R.string.pkg_msg_batch_done, okCount, failCount),
                        inspectFile = results.firstOrNull { it.succeeded }?.result?.outputFiles?.firstOrNull(),
                    ),
                )
            } catch (ce: CancellationException) {
                throw ce
            } catch (t: Throwable) {
                emitError(t)
            } finally {
                reservedFiles.forEach(::releaseReservation)
            }
        }
    }

    // ------------------------------------------------------------------ Aba 3: Converter (#29–#45 + Adendo ISO -> PKG)

    // 1) CRYPTO_HEADER (#29, #30)
    fun setCryptoLocalSource(file: File) {
        val snap = _session.value
        val explicit = snap.cryptoKeyFile.takeUnless { snap.cryptoKeyAuto }
        val autoKey = explicit ?: if (snap.cryptoKeyHex.isBlank() && snap.cryptoKeyUri == null) findSiblingDkey(file) else null
        _session.update {
            it.copy(
                cryptoSourceFile = file,
                cryptoSourceSafUri = null,
                cryptoSourceSafTreeUri = null,
                cryptoSourceSafName = null,
                cryptoKeyFile = autoKey,
                cryptoKeyAuto = explicit == null && autoKey != null,
                cryptoKeyLabel = autoKey?.name ?: it.cryptoKeyLabel.takeUnless { _ -> it.cryptoKeyAuto },
                detectedHeaderKind = null,
            )
        }
        detectThreeK3yHeader(file)
    }

    fun setCryptoSafSource(uri: Uri, displayName: String, treeUri: Uri?) {
        _session.update {
            it.copy(
                cryptoSourceFile = null,
                cryptoSourceSafUri = uri,
                cryptoKeyFile = it.cryptoKeyFile.takeUnless { _ -> it.cryptoKeyAuto },
                cryptoKeyLabel = it.cryptoKeyLabel.takeUnless { _ -> it.cryptoKeyAuto },
                cryptoKeyAuto = false,
                cryptoSourceSafTreeUri = treeUri,
                cryptoSourceSafName = displayName,
                detectedHeaderKind = null,
            )
        }
    }

    fun setCryptoKeyHex(hex: String) {
        _session.update { it.copy(cryptoKeyHex = hex, cryptoKeyAuto = false, cryptoKeyFile = null, cryptoKeyUri = null, cryptoKeyLabel = null) }
    }

    fun setCryptoKeyFile(file: File?) {
        _session.update {
            it.copy(
                cryptoKeyAuto = false,
                cryptoKeyHex = "",
                cryptoKeyFile = file,
                cryptoKeyUri = null,
                cryptoKeyLabel = file?.name,
            )
        }
    }

    fun setCryptoKeySaf(uri: Uri, label: String) {
        _session.update {
            it.copy(
                cryptoKeyAuto = false,
                cryptoKeyHex = "",
                cryptoKeyFile = null,
                cryptoKeyUri = uri,
                cryptoKeyLabel = label,
            )
        }
    }

    fun setCryptoSafOutputTree(uri: Uri, label: String) {
        _session.update { it.copy(cryptoSafOutTreeUri = uri, cryptoSafOutTreeLabel = label) }
    }

    fun clearCryptoSafOutputTree() {
        _session.update { it.copy(cryptoSafOutTreeUri = null, cryptoSafOutTreeLabel = null) }
    }

    fun runTransformIsoEncryption(encrypt: Boolean, splitFat32: Boolean) {
        val snap = _session.value
        val localSrc = snap.cryptoSourceFile
        val safUri = snap.cryptoSourceSafUri
        if (localSrc == null && safUri == null) return
        scope.launch {
            var reservedOut: File? = null
            val startedAt = System.currentTimeMillis()
            try {
                val srcName = localSrc?.name ?: snap.cryptoSourceSafName ?: "image.iso"
                val suffix = if (encrypt) "_enc" else "_dec"
                val safOutTree = snap.cryptoSafOutTreeUri
                val localOut = if (safOutTree == null) {
                    withContext(ioDispatcher) {
                        reserveUniqueFile(ensureSubdir(IsoToolsSubdir.CONVERTED), stripIsoSuffix(srcName), suffix, ".iso")
                    }.also { reservedOut = it }
                } else {
                    null
                }
                val safOutName = if (safOutTree != null) "${sanitizeStem(stripIsoSuffix(srcName), "image")}$suffix.iso" else null
                val res: IsoCryptoResult = runManagedCoordinatorTask {
                    repository.transformIsoEncryption(
                        isoFile = localSrc,
                        isoUri = safUri,
                        isoTreeUri = snap.cryptoSourceSafTreeUri,
                        localOutFile = localOut,
                        safOutTreeUri = safOutTree,
                        safOutName = safOutName,
                        splitFat32 = splitFat32,
                        keyInput = snap.cryptoKeyHex.takeIf { it.isNotBlank() },
                        keyFile = snap.cryptoKeyFile,
                        keyUri = snap.cryptoKeyUri,
                        encrypt = encrypt,
                    )
                }
                val elapsed = (System.currentTimeMillis() - startedAt).coerceAtLeast(1L)
                val primary = res.outputFiles.firstOrNull() ?: localOut
                val label = res.outputLabels.joinToString(", ").ifBlank { primary?.name ?: safOutName.orEmpty() }
                val summary = IsoSummaryOutcomeUi(
                    title = str(if (encrypt) R.string.iso_crypto_encrypted_done else R.string.iso_crypto_decrypted_done),
                    subtitle = label,
                    summary = IsoOperationSummary(
                        sourceFiles = 1,
                        sourceBytes = res.totalBytes,
                        outputFiles = res.outputLabels.size.coerceAtLeast(1),
                        outputBytes = res.totalBytes,
                        elapsedMs = elapsed,
                    ),
                    primaryFile = primary,
                )
                recordConvertSummary(IsoConvertTool.CRYPTO_HEADER, summary)
                _events.tryEmit(IsoToolsEvent.ShowPush(srcName, label, inspectFile = primary))
            } catch (ce: CancellationException) {
                throw ce
            } catch (t: Throwable) {
                emitError(t)
            } finally {
                reservedOut?.let(::releaseReservation)
            }
        }
    }

    fun detectThreeK3yHeader(file: File? = _session.value.cryptoSourceFile) {
        if (file == null) return
        scope.launch {
            try {
                val kind = repository.detectHeaderKind(file)
                _session.update { it.copy(detectedHeaderKind = kind) }
            } catch (ce: CancellationException) {
                throw ce
            } catch (t: Throwable) {
                emitError(t)
            }
        }
    }

    fun stripThreeK3yWatermarkAction() {
        val file = _session.value.cryptoSourceFile ?: return
        scope.launch {
            var reservedOut: File? = null
            val startedAt = System.currentTimeMillis()
            try {
                val outFile = withContext(ioDispatcher) {
                    reserveUniqueFile(ensureSubdir(IsoToolsSubdir.CONVERTED), stripIsoSuffix(file.name), "_clean", ".iso")
                }.also { reservedOut = it }
                val bytes = runManagedCoordinatorTask { repository.stripThreeK3yHeader(file, outFile) }
                val elapsed = (System.currentTimeMillis() - startedAt).coerceAtLeast(1L)
                val summary = IsoSummaryOutcomeUi(
                    title = str(R.string.iso_header_stripped_done),
                    subtitle = outFile.name,
                    summary = IsoOperationSummary(1, file.length(), 1, bytes, elapsed),
                    primaryFile = outFile,
                )
                recordConvertSummary(IsoConvertTool.CRYPTO_HEADER, summary)
                _events.tryEmit(IsoToolsEvent.ShowPush(file.name, outFile.name, inspectFile = outFile))
            } catch (ce: CancellationException) {
                throw ce
            } catch (t: Throwable) {
                emitError(t)
            } finally {
                reservedOut?.let(::releaseReservation)
            }
        }
    }

    // 2) STREAMING_EDIT (#31, #32, #33, #34)
    fun setStreamingSourceIso(file: File) {
        _session.update { it.copy(streamingSourceIso = file) }
    }

    fun setStreamingInjectFile(file: File?) {
        _session.update { it.copy(streamingInjectFile = file) }
    }

    fun setStreamingSafOutTree(uri: Uri, label: String) {
        _session.update { it.copy(streamingSafOutTreeUri = uri, streamingSafOutTreeLabel = label) }
    }

    fun clearStreamingSafOutTree() {
        _session.update { it.copy(streamingSafOutTreeUri = null, streamingSafOutTreeLabel = null) }
    }

    fun runStreamingPatchIso(
        targetIsoPath: String?,
        removalPaths: Set<String>,
        keyHex: String? = null,
    ) {
        val snap = _session.value
        val src = snap.streamingSourceIso ?: return
        val inject = snap.streamingInjectFile
        scope.launch {
            var reservedOut: File? = null
            val startedAt = System.currentTimeMillis()
            try {
                val replacements = if (inject != null && !targetIsoPath.isNullOrBlank()) {
                    val clean = targetIsoPath.trim().trim('/').replace('\\', '/')
                    mapOf(clean to IsoTreeInput.FromFile(clean, inject))
                } else {
                    emptyMap()
                }
                val key16 = resolveOptionalKey16(keyHex ?: snap.cryptoKeyHex, snap.cryptoKeyFile.takeUnless { snap.cryptoKeyAuto } ?: if (snap.cryptoKeyUri == null) findSiblingDkey(src) else null, snap.cryptoKeyUri)
                val outFile = withContext(ioDispatcher) {
                    reserveUniqueFile(ensureSubdir(IsoToolsSubdir.CONVERTED), stripIsoSuffix(src.name), "_patched", ".iso")
                }.also { reservedOut = it }
                val res: IsoStreamPatchResult = runManagedCoordinatorTask {
                    repository.patchIsoStreaming(src, outFile, replacements, removalPaths, key16)
                }
                val elapsed = (System.currentTimeMillis() - startedAt).coerceAtLeast(1L)
                val primary = res.build.outputFiles.firstOrNull() ?: outFile
                val summary = IsoSummaryOutcomeUi(
                    title = str(R.string.iso_stream_patched_done),
                    subtitle = primary.name,
                    summary = IsoOperationSummary(1, src.length(), 1, res.build.totalSize, elapsed),
                    primaryFile = primary,
                )
                recordConvertSummary(IsoConvertTool.STREAMING_EDIT, summary)
                _events.tryEmit(IsoToolsEvent.ShowPush(src.name, primary.name, inspectFile = primary))
            } catch (ce: CancellationException) {
                throw ce
            } catch (t: Throwable) {
                emitError(t)
            } finally {
                reservedOut?.let(::releaseReservation)
            }
        }
    }

    fun runShrinkRemoveUpdate(keyHex: String? = null) {
        val snap = _session.value
        val src = snap.streamingSourceIso ?: return
        scope.launch {
            var reservedOut: File? = null
            val startedAt = System.currentTimeMillis()
            try {
                val key16 = resolveOptionalKey16(keyHex ?: snap.cryptoKeyHex, snap.cryptoKeyFile.takeUnless { snap.cryptoKeyAuto } ?: if (snap.cryptoKeyUri == null) findSiblingDkey(src) else null, snap.cryptoKeyUri)
                val outFile = withContext(ioDispatcher) {
                    reserveUniqueFile(ensureSubdir(IsoToolsSubdir.CONVERTED), stripIsoSuffix(src.name), "_shrunk", ".iso")
                }.also { reservedOut = it }
                val res = runManagedCoordinatorTask {
                    repository.shrinkIsoRemoveUpdate(src, outFile, key16)
                }
                val elapsed = (System.currentTimeMillis() - startedAt).coerceAtLeast(1L)
                val primary = res.build.outputFiles.firstOrNull() ?: outFile
                val summary = IsoSummaryOutcomeUi(
                    title = str(R.string.iso_shrink_done_title),
                    subtitle = primary.name,
                    summary = IsoOperationSummary(1, src.length(), 1, res.build.totalSize, elapsed),
                    primaryFile = primary,
                )
                recordConvertSummary(IsoConvertTool.STREAMING_EDIT, summary)
                _events.tryEmit(IsoToolsEvent.ShowPush(src.name, primary.name, inspectFile = primary))
            } catch (ce: CancellationException) {
                throw ce
            } catch (t: Throwable) {
                emitError(t)
            } finally {
                reservedOut?.let(::releaseReservation)
            }
        }
    }

    fun runInjectOrExportLicDat(titleId: String, exportStandaloneOnly: Boolean, keyHex: String? = null) {
        val snap = _session.value
        scope.launch {
            var reservedOut: File? = null
            val startedAt = System.currentTimeMillis()
            try {
                if (exportStandaloneOnly || snap.streamingSourceIso == null) {
                    val bytes = repository.generateLicDat(titleId)
                    val out = withContext(ioDispatcher) {
                        val f = reserveUniqueFile(ensureSubdir(IsoToolsSubdir.SIDECARS), "${titleId.trim().uppercase()}_LIC", "", ".DAT")
                        reservedOut = f
                        writeExclusive(f, bytes)
                        f
                    }
                    val elapsed = (System.currentTimeMillis() - startedAt).coerceAtLeast(1L)
                    _session.update {
                        it.copy(
                            convertSummariesByTool = it.convertSummariesByTool + (IsoConvertTool.STREAMING_EDIT to IsoSummaryOutcomeUi(
                                title = str(R.string.iso_lic_generated_title),
                                subtitle = out.name,
                                summary = IsoOperationSummary(0, 0L, 1, bytes.size.toLong(), elapsed),
                            )),
                        )
                    }
                    _events.tryEmit(IsoToolsEvent.ShowPush("LIC.DAT", out.name))
                } else {
                    val src = snap.streamingSourceIso
                    val key16 = resolveOptionalKey16(keyHex ?: snap.cryptoKeyHex, snap.cryptoKeyFile.takeUnless { snap.cryptoKeyAuto } ?: if (snap.cryptoKeyUri == null) findSiblingDkey(src) else null, snap.cryptoKeyUri)
                    val outIso = withContext(ioDispatcher) {
                        reserveUniqueFile(ensureSubdir(IsoToolsSubdir.CONVERTED), stripIsoSuffix(src.name), "_lic", ".iso")
                    }.also { reservedOut = it }
                    val res = runManagedCoordinatorTask {
                        repository.injectLicDat(src, outIso, titleId, key16)
                    }
                    val elapsed = (System.currentTimeMillis() - startedAt).coerceAtLeast(1L)
                    val primary = res.build.outputFiles.firstOrNull() ?: outIso
                    _session.update {
                        it.copy(
                            convertSummariesByTool = it.convertSummariesByTool + (IsoConvertTool.STREAMING_EDIT to IsoSummaryOutcomeUi(
                                title = str(R.string.iso_lic_injected_title),
                                subtitle = primary.name,
                                summary = IsoOperationSummary(1, src.length(), 1, res.build.totalSize, elapsed),
                                primaryFile = primary,
                            )),
                        )
                    }
                    _events.tryEmit(IsoToolsEvent.ShowPush(src.name, primary.name, inspectFile = primary))
                }
            } catch (ce: CancellationException) {
                throw ce
            } catch (t: Throwable) {
                emitError(t)
            } finally {
                reservedOut?.let(::releaseReservation)
            }
        }
    }

    fun runPatchMinFirmwareIso(targetVersion: String, inPlace: Boolean) {
        val snap = _session.value
        val src = snap.streamingSourceIso ?: currentLocalIsoFile()
        val safUri = if (src == null) repository.isoInspection.value?.sourceUri else null
        if (src == null && safUri == null) return
        scope.launch {
            var reservedOut: File? = null
            val startedAt = System.currentTimeMillis()
            try {
                val safOutTree = snap.streamingSafOutTreeUri
                val localCopy = if (!inPlace && safOutTree == null && src != null) {
                    withContext(ioDispatcher) {
                        reserveUniqueFile(ensureSubdir(IsoToolsSubdir.CONVERTED), stripIsoSuffix(src.name), "_fw", ".iso")
                    }.also { reservedOut = it }
                } else {
                    null
                }
                val safOutName = if (safOutTree != null) {
                    val stem = stripIsoSuffix(src?.name ?: repository.isoInspection.value?.sourceName ?: "image")
                    "${sanitizeStem(stem, "image")}_fw.iso"
                } else {
                    null
                }
                val res: IsoPatchResult = runManagedCoordinatorTask {
                    repository.patchIsoMinVersion(
                        isoFile = src,
                        isoUri = safUri,
                        isoTreeUri = repository.isoInspection.value?.treeUri,
                        targetVersion = targetVersion.trim(),
                        localCopyOut = localCopy,
                        safOutTreeUri = safOutTree,
                        safOutName = safOutName,
                    )
                }
                val elapsed = (System.currentTimeMillis() - startedAt).coerceAtLeast(1L)
                val outTarget = localCopy ?: src
                val label = res.outputLabels.joinToString(", ").ifBlank { outTarget?.name ?: safOutName.orEmpty() }
                _session.update {
                    it.copy(
                        convertSummariesByTool = it.convertSummariesByTool + (IsoConvertTool.STREAMING_EDIT to IsoSummaryOutcomeUi(
                            title = str(R.string.iso_fw_patched_title),
                            subtitle = "$label (${res.previousVersion ?: "—"} → ${res.updatedVersion})",
                            summary = IsoOperationSummary(1, res.totalBytes, 1, res.totalBytes, elapsed),
                            primaryFile = outTarget,
                        )),
                    )
                }
                _events.tryEmit(IsoToolsEvent.ShowPush(label, res.updatedVersion, inspectFile = outTarget))
            } catch (ce: CancellationException) {
                throw ce
            } catch (t: Throwable) {
                emitError(t)
            } finally {
                reservedOut?.let(::releaseReservation)
            }
        }
    }

    fun setGamePatcherFolder(folder: File) {
        _session.update { it.copy(gamePatcherFolder = folder, lastGamePatcherResult = null) }
    }

    fun runFolderGamePatcher(targetVersion: String, resignExecutables: Boolean, includeModules: Boolean) {
        val folder = _session.value.gamePatcherFolder ?: return
        scope.launch {
            try {
                val backupDir = withContext(ioDispatcher) { ensureSubdir(IsoToolsSubdir.CONVERTED) }
                val res = runManagedCoordinatorTask {
                    repository.patchGameFolder(
                        gameFolder = folder,
                        options = GamePatcherOptions(
                            targetSystemVersion = targetVersion.trim(),
                            resignExecutables = resignExecutables,
                            includeSelfAndSprx = includeModules,
                            backupDir = backupDir,
                        ),
                        keyVaultOverride = userKeyVault,
                    )
                }
                _session.update { it.copy(lastGamePatcherResult = res) }
                _events.tryEmit(
                    IsoToolsEvent.ShowPush(
                        title = folder.name,
                        body = str(R.string.iso_game_patcher_done, res.updatedSystemVersion, res.backupZipFile.name),
                    ),
                )
            } catch (ce: CancellationException) {
                throw ce
            } catch (t: Throwable) {
                emitError(t)
            }
        }
    }

    // 3) RENAME_SIDECARS (#37, #45)
    fun setRenameSourceIso(file: File) {
        scope.launch {
            val (detectedTitle, detectedId) = withContext(ioDispatcher) {
                runCatching {
                    val info = repository.isoKit().inspect(file, findSiblingDkey(file)?.let(IsoKeyParser::parseKeyFile))
                    val t = info.sfo?.title?.takeIf { it.isNotBlank() }
                        ?: IsoSplitFiles.normalizeBaseFile(file).nameWithoutExtension
                    val id = info.sfo?.titleId?.takeIf { it.isNotBlank() }
                        ?: info.systemCnfSerial?.replace("-", "")?.takeIf { it.length == 9 }
                        ?: info.discId.replace("-", "").takeIf { it.length == 9 }
                        ?: ""
                    t to id
                }.getOrElse {
                    IsoSplitFiles.normalizeBaseFile(file).nameWithoutExtension to ""
                }
            }
            _session.update {
                it.copy(
                    renameSourceFile = file,
                    renameDetectedTitle = detectedTitle,
                    renameDetectedTitleId = detectedId,
                )
            }
        }
    }

    fun previewWebmanRename(
        title: String,
        titleId: String?,
        tags: Set<IsoWebmanTag>,
        allowExtendedAscii: Boolean,
    ): String {
        val cleanId = titleId?.trim()?.takeIf { it.isNotEmpty() }
        val formatted = runCatching {
            IsoWebmanTag.format(title.ifBlank { "Untitled" }, cleanId, tags)
        }.getOrElse { "${title.ifBlank { "Untitled" }}.iso" }
        return repository.sanitizeWebmanName(formatted, allowExtendedAscii)
    }

    fun applyWebmanRename(
        title: String,
        titleId: String?,
        tags: Set<IsoWebmanTag>,
        allowExtendedAscii: Boolean,
    ) {
        val src = _session.value.renameSourceFile ?: return
        scope.launch {
            val startedAt = System.currentTimeMillis()
            try {
                val srcBytes = withContext(ioDispatcher) {
                    if (IsoSplitFiles.isPartName(src.name)) {
                        IsoSplitFiles.discoverParts(src).sumOf { it.length() }
                    } else {
                        src.length()
                    }
                }
                val moved = runManagedCoordinatorTask {
                    repository.renameIsoWithTags(
                        file = src,
                        title = title,
                        titleId = titleId?.trim()?.takeIf { it.isNotEmpty() },
                        tags = tags,
                        allowExtendedAscii = allowExtendedAscii,
                    )
                }
                val elapsed = (System.currentTimeMillis() - startedAt).coerceAtLeast(1L)
                val primary = moved.firstOrNull()
                val outBytes = withContext(ioDispatcher) { moved.sumOf { if (it.isFile) it.length() else 0L } }
                val summary = IsoSummaryOutcomeUi(
                    title = str(R.string.iso_rename_done_title),
                    subtitle = primary?.name ?: moved.joinToString(", ") { it.name },
                    summary = IsoOperationSummary(moved.size, srcBytes, moved.size, outBytes, elapsed),
                    primaryFile = primary,
                )
                _session.update {
                    it.copy(
                        renameSourceFile = primary ?: src,
                        convertSummariesByTool = it.convertSummariesByTool + (IsoConvertTool.RENAME_SIDECARS to summary),
                    )
                }
                _events.tryEmit(IsoToolsEvent.ShowPush(str(R.string.iso_rename_done_title), summary.subtitle, inspectFile = primary))
            } catch (ce: CancellationException) {
                throw ce
            } catch (t: Throwable) {
                emitError(t)
            }
        }
    }

    fun setSidecarTargetImage(imageFile: File) {
        scope.launch {
            val statuses = withContext(ioDispatcher) { scanSiblingSidecars(imageFile) }
            _session.update {
                it.copy(
                    sidecarTargetImage = imageFile,
                    detectedSidecars = statuses,
                )
            }
        }
    }

    fun setSidecarCandidateFile(file: File?) {
        _session.update { it.copy(sidecarCandidateFile = file) }
    }

    fun pairSelectedSidecar() {
        val image = _session.value.sidecarTargetImage ?: return
        val sidecar = _session.value.sidecarCandidateFile ?: return
        scope.launch {
            try {
                val paired = runManagedCoordinatorTask { repository.pairSidecarFile(image, sidecar) }
                val statuses = withContext(ioDispatcher) { scanSiblingSidecars(image) }
                _session.update { it.copy(detectedSidecars = statuses) }
                _events.tryEmit(IsoToolsEvent.ShowPush(image.name, paired.name))
            } catch (ce: CancellationException) {
                throw ce
            } catch (t: Throwable) {
                emitError(t)
            }
        }
    }

    private suspend fun scanSiblingSidecars(imageFile: File): List<SidecarStatusItemUi> {
        val base = IsoSplitFiles.normalizeBaseFile(imageFile.absoluteFile)
        val parent = base.parentFile ?: return emptyList()
        val stem = base.nameWithoutExtension
        val suffixes = listOf(".dkey", ".key", ".CONFIG", ".iso.CONFIG", ".sbi", ".SFO", ".PNG", ".PIC1.PNG", ".ird")
        val found = parent.listFiles().orEmpty().filter { f ->
            f.isFile && suffixes.any { f.name.equals(stem + it, ignoreCase = true) || f.name.equals(base.name + it, ignoreCase = true) }
        }.sortedBy { it.name }
        return found.map { f ->
            val ext = f.extension.lowercase()
            when (ext) {
                "dkey", "key" -> {
                    val ok = runCatching { IsoKeyParser.parseKeyFile(f).size == 16 }.getOrDefault(false)
                    SidecarStatusItemUi(f, "AES-128", ok, if (ok) "16 B / 32 hex" else "!")
                }
                "sbi" -> {
                    val sbi = runCatching { repository.inspectSbi(f) }.getOrNull()
                    SidecarStatusItemUi(f, "SBI", sbi != null, sbi?.let { "${it.recordCount} rec" } ?: "!")
                }
                "ird" -> {
                    val ird = runCatching { repository.parseIrd(f) }.getOrNull()
                    SidecarStatusItemUi(f, "IRD", ird?.crcValid == true, ird?.gameId ?: "!")
                }
                "config" -> SidecarStatusItemUi(f, "CONFIG", f.length() > 0L, "${f.length()} B")
                else -> SidecarStatusItemUi(f, ext.uppercase(), f.length() > 0L, "${f.length()} B")
            }
        }
    }

    // 4) CLASSIC_FORMATS (#35, #36, #38, #41, #42, #43)
    fun setClassicConvertSource(file: File) {
        _session.update { it.copy(classicConvertSourceFile = file, inspectedChdInfo = null) }
        if (file.extension.equals("chd", ignoreCase = true)) {
            scope.launch {
                val info = runCatching { repository.inspectChd(file) }.getOrNull()
                _session.update { it.copy(inspectedChdInfo = info) }
            }
        } else if (file.extension.equals("m3u", ignoreCase = true)) {
            loadM3uFile(file)
        }
    }

    fun setClassicConvertSecondFile(file: File?) {
        _session.update { it.copy(classicConvertSecondFile = file) }
    }

    fun runConvertBinCueToIso(splitFat32: Boolean) {
        val cue = _session.value.classicConvertSourceFile ?: return
        scope.launch {
            var reservedOut: File? = null
            val startedAt = System.currentTimeMillis()
            try {
                val outIso = withContext(ioDispatcher) {
                    reserveUniqueFile(ensureSubdir(IsoToolsSubdir.CONVERTED), cue.nameWithoutExtension, "", ".iso")
                }.also { reservedOut = it }
                val res: BinCueConvertResult = runManagedCoordinatorTask {
                    repository.convertBinCueToIso(cue, outIso, splitFat32)
                }
                val elapsed = (System.currentTimeMillis() - startedAt).coerceAtLeast(1L)
                val primary = res.outputFiles.firstOrNull() ?: outIso
                val summary = IsoSummaryOutcomeUi(
                    title = "BIN/CUE → ISO",
                    subtitle = res.outputLabels.joinToString(", ").ifBlank { primary.name },
                    summary = IsoOperationSummary(1, cue.length(), res.outputFiles.size.coerceAtLeast(1), res.totalIsoBytes, elapsed),
                    primaryFile = primary,
                )
                recordConvertSummary(IsoConvertTool.CLASSIC_FORMATS, summary)
                _events.tryEmit(IsoToolsEvent.ShowPush(cue.name, primary.name, inspectFile = primary))
            } catch (ce: CancellationException) {
                throw ce
            } catch (t: Throwable) {
                emitError(t)
            } finally {
                reservedOut?.let(::releaseReservation)
            }
        }
    }

    fun runMergeMultiTrackBinCue() {
        val cue = _session.value.classicConvertSourceFile ?: return
        scope.launch {
            var reservedBin: File? = null
            var reservedCue: File? = null
            val startedAt = System.currentTimeMillis()
            try {
                val dir = withContext(ioDispatcher) { ensureSubdir(IsoToolsSubdir.CONVERTED) }
                val outBin = withContext(ioDispatcher) {
                    reserveUniqueFile(dir, cue.nameWithoutExtension, "_merged", ".bin")
                }.also { reservedBin = it }
                val outCue = File(dir, "${outBin.nameWithoutExtension}.cue").also { reservedCue = it }
                val res: BinCueMergeResult = runManagedCoordinatorTask {
                    repository.mergeMultiTrackBinCue(cue, outBin, outCue)
                }
                val elapsed = (System.currentTimeMillis() - startedAt).coerceAtLeast(1L)
                _session.update {
                    it.copy(
                        convertSummariesByTool = it.convertSummariesByTool + (IsoConvertTool.CLASSIC_FORMATS to IsoSummaryOutcomeUi(
                            title = "BIN/CUE",
                            subtitle = "${res.outputCueFile.name} (${res.tracks.size})",
                            summary = IsoOperationSummary(res.tracks.size, res.totalBytes, 2, res.totalBytes, elapsed),
                        )),
                    )
                }
                _events.tryEmit(IsoToolsEvent.ShowPush(cue.name, res.outputCueFile.name))
            } catch (ce: CancellationException) {
                throw ce
            } catch (t: Throwable) {
                emitError(t)
            } finally {
                reservedBin?.let(::releaseReservation)
                reservedCue?.let(::releaseReservation)
            }
        }
    }

    fun runCsoConversion(compressToCso: Boolean, level: Int = 6) {
        val src = _session.value.classicConvertSourceFile ?: return
        scope.launch {
            var reservedOut: File? = null
            val startedAt = System.currentTimeMillis()
            try {
                val dir = withContext(ioDispatcher) { ensureSubdir(IsoToolsSubdir.CONVERTED) }
                val out = withContext(ioDispatcher) {
                    reserveUniqueFile(dir, src.nameWithoutExtension, "", if (compressToCso) ".cso" else ".iso")
                }.also { reservedOut = it }
                val res: CsoConvertResult = runManagedCoordinatorTask {
                    if (compressToCso) repository.compressToCso(src, out, level.coerceIn(1, 9))
                    else repository.decompressCso(src, out)
                }
                val elapsed = (System.currentTimeMillis() - startedAt).coerceAtLeast(1L)
                _session.update {
                    it.copy(
                        convertSummariesByTool = it.convertSummariesByTool + (IsoConvertTool.CLASSIC_FORMATS to IsoSummaryOutcomeUi(
                            title = if (compressToCso) "ISO → CSO" else "CSO → ISO",
                            subtitle = out.name,
                            summary = IsoOperationSummary(1, res.inputBytes, 1, res.outputBytes, elapsed),
                            primaryFile = if (!compressToCso) out else null,
                        )),
                    )
                }
                _events.tryEmit(IsoToolsEvent.ShowPush(src.name, out.name, inspectFile = if (!compressToCso) out else null))
            } catch (ce: CancellationException) {
                throw ce
            } catch (t: Throwable) {
                emitError(t)
            } finally {
                reservedOut?.let(::releaseReservation)
            }
        }
    }

    fun runChdConversion(compressToChd: Boolean, decompressAsIso: Boolean = false) {
        val src = _session.value.classicConvertSourceFile ?: return
        val optionalCue = _session.value.classicConvertSecondFile?.takeIf { it.extension.equals("cue", true) }
        scope.launch {
            var reservedOut: File? = null
            val startedAt = System.currentTimeMillis()
            try {
                val dir = withContext(ioDispatcher) { ensureSubdir(IsoToolsSubdir.CONVERTED) }
                val res: ChdConvertResult = if (compressToChd) {
                    val outChd = withContext(ioDispatcher) {
                        reserveUniqueFile(dir, src.nameWithoutExtension, "", ".chd")
                    }.also { reservedOut = it }
                    runManagedCoordinatorTask { repository.compressToChd(src, outChd, optionalCue) }
                } else {
                    val info = _session.value.inspectedChdInfo ?: repository.inspectChd(src)
                    val isCd = info.unitBytes == ChdCodecTools.CD_FRAME_TOTAL_BYTES ||
                        info.compressors.any { it.equals("cdzl", ignoreCase = true) }
                    val writeIso = decompressAsIso || !isCd
                    val outImg = withContext(ioDispatcher) {
                        reserveUniqueFile(dir, src.nameWithoutExtension, "", if (writeIso) ".iso" else ".bin")
                    }.also { reservedOut = it }
                    val outCue = if (writeIso) null else File(dir, "${outImg.nameWithoutExtension}.cue")
                    runManagedCoordinatorTask { repository.decompressChd(src, outImg, outCue) }
                }
                val elapsed = (System.currentTimeMillis() - startedAt).coerceAtLeast(1L)
                val outMain = res.outputImageFile
                val inspectable = outMain.takeIf { it.extension.equals("iso", ignoreCase = true) }
                _session.update {
                    it.copy(
                        convertSummariesByTool = it.convertSummariesByTool + (IsoConvertTool.CLASSIC_FORMATS to IsoSummaryOutcomeUi(
                            title = "CHD v5 (${res.codecTag})",
                            subtitle = listOfNotNull(outMain.name, res.outputCueFile?.name).joinToString(" + "),
                            summary = IsoOperationSummary(1, src.length(), if (res.outputCueFile != null) 2 else 1, res.outputBytes, elapsed),
                            primaryFile = inspectable,
                        )),
                    )
                }
                _events.tryEmit(IsoToolsEvent.ShowPush(src.name, outMain.name, inspectFile = inspectable))
            } catch (ce: CancellationException) {
                throw ce
            } catch (t: Throwable) {
                emitError(t)
            } finally {
                reservedOut?.let(::releaseReservation)
            }
        }
    }

    fun runApplyPpfPatch(ignoreValidationBlock: Boolean) {
        val base = _session.value.classicConvertSourceFile ?: return
        val ppf = _session.value.classicConvertSecondFile ?: return
        scope.launch {
            var reservedOut: File? = null
            val startedAt = System.currentTimeMillis()
            try {
                val ext = base.extension.takeIf { it.isNotBlank() }?.let { ".$it" } ?: ".iso"
                val out = withContext(ioDispatcher) {
                    reserveUniqueFile(ensureSubdir(IsoToolsSubdir.CONVERTED), base.nameWithoutExtension, "_ppf", ext)
                }.also { reservedOut = it }
                val res: PpfPatchResult = runManagedCoordinatorTask {
                    repository.applyPpfPatch(base, ppf, out, ignoreValidationBlock)
                }
                val elapsed = (System.currentTimeMillis() - startedAt).coerceAtLeast(1L)
                val inspectable = out.takeIf { it.extension.equals("iso", ignoreCase = true) }
                _session.update {
                    it.copy(
                        convertSummariesByTool = it.convertSummariesByTool + (IsoConvertTool.CLASSIC_FORMATS to IsoSummaryOutcomeUi(
                            title = "PPF v${res.version}",
                            subtitle = "${out.name} (${res.recordCount})",
                            summary = IsoOperationSummary(2, base.length() + ppf.length(), 1, res.totalBytes, elapsed),
                            primaryFile = inspectable,
                        )),
                    )
                }
                _events.tryEmit(IsoToolsEvent.ShowPush(ppf.name, out.name, inspectFile = inspectable))
            } catch (ce: CancellationException) {
                throw ce
            } catch (t: Throwable) {
                emitError(t)
            } finally {
                reservedOut?.let(::releaseReservation)
            }
        }
    }

    fun runLegacyDiscConversion(outputAsIso: Boolean = false) {
        val src = _session.value.classicConvertSourceFile ?: return
        val ext = src.extension.lowercase()
        scope.launch {
            var reservedOut: File? = null
            val startedAt = System.currentTimeMillis()
            try {
                val dir = withContext(ioDispatcher) { ensureSubdir(IsoToolsSubdir.CONVERTED) }
                val res: LegacyConvertResult = when (ext) {
                    "ecm" -> {
                        val outBin = withContext(ioDispatcher) {
                            val stem = src.nameWithoutExtension.removeSuffix(".bin").removeSuffix(".BIN")
                            reserveUniqueFile(dir, stem, "", ".bin")
                        }.also { reservedOut = it }
                        runManagedCoordinatorTask { repository.decodeEcm(src, outBin) }
                    }
                    "ccd" -> {
                        if (outputAsIso) {
                            val outIso = withContext(ioDispatcher) {
                                reserveUniqueFile(dir, src.nameWithoutExtension, "", ".iso")
                            }.also { reservedOut = it }
                            runManagedCoordinatorTask { repository.convertCloneCd(src, outIso) }
                        } else {
                            val outBin = withContext(ioDispatcher) {
                                reserveUniqueFile(dir, src.nameWithoutExtension, "", ".bin")
                            }.also { reservedOut = it }
                            val outCue = File(dir, "${outBin.nameWithoutExtension}.cue")
                            runManagedCoordinatorTask { repository.convertCloneCd(src, outBin, outCue) }
                        }
                    }
                    "mds" -> {
                        val outImg = withContext(ioDispatcher) {
                            reserveUniqueFile(dir, src.nameWithoutExtension, "", if (outputAsIso) ".iso" else ".bin")
                        }.also { reservedOut = it }
                        val outCue = if (outputAsIso) null else File(dir, "${outImg.nameWithoutExtension}.cue")
                        runManagedCoordinatorTask { repository.convertMdfMds(src, outImg, outCue) }
                    }
                    "pbp" -> {
                        val outBin = withContext(ioDispatcher) {
                            reserveUniqueFile(dir, src.nameWithoutExtension, "", ".bin")
                        }.also { reservedOut = it }
                        val outCue = File(dir, "${outBin.nameWithoutExtension}.cue")
                        runManagedCoordinatorTask { repository.extractPbpDisc(src, outBin, outCue) }
                    }
                    else -> throw IllegalArgumentException(src.name)
                }
                val elapsed = (System.currentTimeMillis() - startedAt).coerceAtLeast(1L)
                val first = res.outputFiles.firstOrNull()
                val inspectable = first?.takeIf { it.extension.equals("iso", ignoreCase = true) }
                _session.update {
                    it.copy(
                        convertSummariesByTool = it.convertSummariesByTool + (IsoConvertTool.CLASSIC_FORMATS to IsoSummaryOutcomeUi(
                            title = ext.uppercase(),
                            subtitle = res.outputFiles.joinToString(", ") { it.name },
                            summary = IsoOperationSummary(1, src.length(), res.outputFiles.size, res.totalBytes, elapsed),
                            primaryFile = inspectable,
                        )),
                    )
                }
                _events.tryEmit(IsoToolsEvent.ShowPush(src.name, first?.name ?: src.name, inspectFile = inspectable))
            } catch (ce: CancellationException) {
                throw ce
            } catch (t: Throwable) {
                emitError(t)
            } finally {
                reservedOut?.let(::releaseReservation)
            }
        }
    }

    fun loadM3uFile(m3uFile: File) {
        scope.launch {
            try {
                val entries = repository.parseM3u(m3uFile)
                _session.update { it.copy(m3uLoadedFile = m3uFile, m3uEntries = entries) }
            } catch (ce: CancellationException) {
                throw ce
            } catch (t: Throwable) {
                emitError(t)
            }
        }
    }

    fun addM3uDiscEntry(entryName: String) {
        val clean = entryName.trim().substringAfterLast('/').substringAfterLast('\\')
        if (clean.isEmpty()) return
        _session.update { s ->
            if (clean in s.m3uEntries) s else s.copy(m3uEntries = s.m3uEntries + clean)
        }
    }

    fun removeM3uDiscEntry(index: Int) {
        _session.update { s ->
            if (index !in s.m3uEntries.indices) s
            else s.copy(m3uEntries = s.m3uEntries.filterIndexed { i, _ -> i != index })
        }
    }

    fun clearM3uEntries() {
        _session.update { it.copy(m3uEntries = emptyList(), m3uLoadedFile = null) }
    }

    fun saveM3uPlaylist(playlistStem: String) {
        val entries = _session.value.m3uEntries
        if (entries.isEmpty()) return
        scope.launch {
            var reservedOut: File? = null
            try {
                val targetDir = _session.value.m3uLoadedFile?.parentFile?.takeIf { it.canWrite() }
                    ?: ensureSubdir(IsoToolsSubdir.CONVERTED)
                val outFile = withContext(ioDispatcher) {
                    reserveUniqueFile(targetDir, playlistStem.ifBlank { "MultiDisc" }, "", ".m3u")
                }.also { reservedOut = it }
                runManagedCoordinatorTask { repository.writeM3u(outFile, entries) }
                _events.tryEmit(IsoToolsEvent.ShowPush(outFile.name, "${entries.size} disc(s)"))
            } catch (ce: CancellationException) {
                throw ce
            } catch (t: Throwable) {
                emitError(t)
            } finally {
                reservedOut?.let(::releaseReservation)
            }
        }
    }

    // 5) GAME_CONTAINERS (#39 PSARC, #40 MSELF)
    fun inspectGameContainer(file: File, isMself: Boolean) {
        scope.launch {
            try {
                if (isMself) {
                    val info = repository.inspectMself(file)
                    _session.update {
                        it.copy(
                            containerSourceFile = file,
                            mselfInfo = info,
                            psarcInfo = null,
                            containerSelectedPaths = emptySet(),
                        )
                    }
                } else {
                    val info = repository.inspectPsarc(file)
                    _session.update {
                        it.copy(
                            containerSourceFile = file,
                            psarcInfo = info,
                            mselfInfo = null,
                            containerSelectedPaths = emptySet(),
                        )
                    }
                }
            } catch (ce: CancellationException) {
                throw ce
            } catch (t: Throwable) {
                emitError(t)
            }
        }
    }

    fun toggleContainerEntryPath(path: String) {
        _session.update { s ->
            val next = if (path in s.containerSelectedPaths) s.containerSelectedPaths - path else s.containerSelectedPaths + path
            s.copy(containerSelectedPaths = next)
        }
    }

    fun clearContainerSelection() {
        _session.update { it.copy(containerSelectedPaths = emptySet()) }
    }

    fun setContainerPackDir(dir: File) {
        _session.update { it.copy(containerPackDir = dir) }
    }

    fun setContainerManifestFile(file: File?) {
        _session.update { it.copy(containerManifestFile = file) }
    }

    fun extractGameContainer(isMself: Boolean, selectedOnly: Boolean, saveManifest: Boolean) {
        val snap = _session.value
        val src = snap.containerSourceFile ?: return
        val selected = if (selectedOnly) snap.containerSelectedPaths.takeIf { it.isNotEmpty() } ?: return else null
        scope.launch {
            var outDir: File? = null
            val startedAt = System.currentTimeMillis()
            try {
                outDir = withContext(ioDispatcher) {
                    reserveUniqueDir(ensureSubdir(IsoToolsSubdir.EXTRACTED), src.nameWithoutExtension)
                }
                val manifestOut = if (saveManifest) File(outDir.parentFile, "${outDir.name}_manifest.json") else null
                if (isMself) {
                    val res: MselfExtractResult = runManagedCoordinatorTask {
                        repository.extractMself(src, outDir, selected, manifestOut)
                    }
                    val elapsed = (System.currentTimeMillis() - startedAt).coerceAtLeast(1L)
                    _session.update {
                        it.copy(
                            convertSummariesByTool = it.convertSummariesByTool + (IsoConvertTool.GAME_CONTAINERS to IsoSummaryOutcomeUi(
                                title = "MSELF",
                                subtitle = outDir.name,
                                summary = IsoOperationSummary(1, src.length(), res.extractedFiles, res.bytesWritten, elapsed),
                            )),
                        )
                    }
                    _events.tryEmit(IsoToolsEvent.ShowPush(src.name, str(R.string.iso_msg_extracted, res.extractedFiles, outDir.name)))
                } else {
                    val res: PsarcExtractResult = runManagedCoordinatorTask {
                        repository.extractPsarc(src, outDir, selected, manifestOut)
                    }
                    val elapsed = (System.currentTimeMillis() - startedAt).coerceAtLeast(1L)
                    _session.update {
                        it.copy(
                            convertSummariesByTool = it.convertSummariesByTool + (IsoConvertTool.GAME_CONTAINERS to IsoSummaryOutcomeUi(
                                title = "PSARC",
                                subtitle = outDir.name,
                                summary = IsoOperationSummary(1, src.length(), res.extractedFiles, res.bytesWritten, elapsed),
                            )),
                        )
                    }
                    _events.tryEmit(IsoToolsEvent.ShowPush(src.name, str(R.string.iso_msg_extracted, res.extractedFiles, outDir.name)))
                }
            } catch (ce: CancellationException) {
                throw ce
            } catch (t: Throwable) {
                emitError(t)
            } finally {
                outDir?.let(::releaseReservation)
            }
        }
    }

    fun packGameContainer(
        isMself: Boolean,
        psarcCompression: PsarcCompression = PsarcCompression.ZLIB,
        mselfAlignment: Int = MselfContainerTools.DEFAULT_ALIGNMENT,
    ) {
        val snap = _session.value
        val srcDir = snap.containerPackDir ?: return
        scope.launch {
            var reservedOut: File? = null
            val startedAt = System.currentTimeMillis()
            try {
                val outDir = withContext(ioDispatcher) { ensureSubdir(IsoToolsSubdir.CONVERTED) }
                withContext(ioDispatcher) { assertNotInsideSource(srcDir, outDir) }
                if (isMself) {
                    val out = withContext(ioDispatcher) {
                        reserveUniqueFile(outDir, srcDir.name, "", ".mself")
                    }.also { reservedOut = it }
                    val res: MselfPackResult = runManagedCoordinatorTask {
                        repository.packMself(
                            sourceDir = srcDir,
                            outputFile = out,
                            alignment = mselfAlignment,
                            manifestFile = snap.containerManifestFile,
                        )
                    }
                    val elapsed = (System.currentTimeMillis() - startedAt).coerceAtLeast(1L)
                    _session.update {
                        it.copy(
                            convertSummariesByTool = it.convertSummariesByTool + (IsoConvertTool.GAME_CONTAINERS to IsoSummaryOutcomeUi(
                                title = "MSELF",
                                subtitle = out.name,
                                summary = IsoOperationSummary(res.entryCount, res.totalPayloadBytes, 1, res.totalContainerBytes, elapsed),
                            )),
                        )
                    }
                    _events.tryEmit(IsoToolsEvent.ShowPush(srcDir.name, out.name))
                } else {
                    val out = withContext(ioDispatcher) {
                        reserveUniqueFile(outDir, srcDir.name, "", ".psarc")
                    }.also { reservedOut = it }
                    val res: PsarcPackResult = runManagedCoordinatorTask {
                        repository.packPsarc(
                            sourceDir = srcDir,
                            outputFile = out,
                            compression = psarcCompression,
                            blockSize = PsarcArchiveTools.DEFAULT_BLOCK_SIZE,
                            flags = PsarcArchiveTools.FLAG_RELATIVE,
                            manifestFile = snap.containerManifestFile,
                        )
                    }
                    val elapsed = (System.currentTimeMillis() - startedAt).coerceAtLeast(1L)
                    _session.update {
                        it.copy(
                            convertSummariesByTool = it.convertSummariesByTool + (IsoConvertTool.GAME_CONTAINERS to IsoSummaryOutcomeUi(
                                title = "PSARC (${res.compression.tag})",
                                subtitle = out.name,
                                summary = IsoOperationSummary(res.entryCount, res.totalUncompressedBytes, 1, res.totalCompressedBytes, elapsed),
                            )),
                        )
                    }
                    _events.tryEmit(IsoToolsEvent.ShowPush(srcDir.name, out.name))
                }
            } catch (ce: CancellationException) {
                throw ce
            } catch (t: Throwable) {
                emitError(t)
            } finally {
                reservedOut?.let(::releaseReservation)
            }
        }
    }

    // 6) CLASSIC2_AND_PKG (#44 Classic 2 ENC + Adendo #1 Classic 2 ISO -> PKG + Adendo #2 Disc -> Digital PKG)
    fun setClassic2SourceFile(file: File) {
        scope.launch {
            val encHeader = withContext(ioDispatcher) {
                runCatching { repository.inspectClassic2EncHeader(file) }.getOrNull()
            }
            val dvdInfo = if (encHeader == null) {
                withContext(ioDispatcher) {
                    runCatching { repository.inspectCon2Iso(file, file) }.getOrNull()
                }
            } else {
                null
            }
            val autoConfig = dvdInfo?.configFile ?: withContext(ioDispatcher) {
                runCatching { repository.findMatchingClassic2Config(file, dvdInfo?.serial) }.getOrNull()
            }
            val sibling = withContext(ioDispatcher) { findSiblingDkey(file) }
            _session.update {
                val explicit = it.classic2KeyFile.takeUnless { _ -> it.classic2KeyAuto }
                val autoKey = explicit ?: sibling.takeIf { _ -> it.classic2KeyHex.isBlank() }
                it.copy(
                    classic2SourceFile = file,
                    classic2EncHeader = encHeader,
                    classic2ConfigFile = autoConfig ?: it.classic2ConfigFile,
                    classic2KeyFile = autoKey,
                    classic2KeyAuto = explicit == null && autoKey != null,
                )
            }
        }
    }

    fun setClassic2ConfigFile(file: File?) {
        _session.update { it.copy(classic2ConfigFile = file) }
    }

    fun setClassic2IconFile(file: File?) {
        _session.update { it.copy(classic2IconFile = file) }
    }

    fun setClassic2Pic1File(file: File?) {
        _session.update { it.copy(classic2Pic1File = file) }
    }

    fun setClassic2KeyHex(hex: String) {
        _session.update { it.copy(classic2KeyAuto = false, classic2KeyHex = hex, classic2KeyFile = null) }
    }

    fun setClassic2KeyFile(file: File?) {
        _session.update { it.copy(classic2KeyAuto = false, classic2KeyFile = file, classic2KeyHex = "") }
    }

    fun setClassic2SafOutTree(uri: Uri, label: String) {
        _session.update { it.copy(classic2SafOutTreeUri = uri, classic2SafOutTreeLabel = label) }
    }

    fun clearClassic2SafOutTree() {
        _session.update { it.copy(classic2SafOutTreeUri = null, classic2SafOutTreeLabel = null) }
    }

    fun runClassic2EncTransform(encrypt: Boolean, contentId: String) {
        val snap = _session.value
        val src = snap.classic2SourceFile ?: return
        scope.launch {
            var reservedOut: File? = null
            val startedAt = System.currentTimeMillis()
            try {
                val key16 = resolveRequiredKey16(snap.classic2KeyHex, snap.classic2KeyFile)
                val outDir = withContext(ioDispatcher) { ensureSubdir(IsoToolsSubdir.CONVERTED) }
                val out = withContext(ioDispatcher) {
                    if (encrypt) reserveUniqueFile(outDir, src.nameWithoutExtension, "_ISO.BIN", ".ENC")
                    else reserveUniqueFile(outDir, src.nameWithoutExtension.removeSuffix("_ISO.BIN"), "_dec", ".iso")
                }.also { reservedOut = it }
                val res: ClassicEncResult = runManagedCoordinatorTask {
                    if (encrypt) repository.encryptClassic2Enc(src, out, key16, contentId.trim())
                    else repository.decryptClassic2Enc(src, out, key16)
                }
                if (encrypt && snap.classic2ConfigFile != null) {
                    runCatching { repository.pairClassic2Config(snap.classic2ConfigFile, out) }
                }
                val elapsed = (System.currentTimeMillis() - startedAt).coerceAtLeast(1L)
                val inspectable = if (!encrypt) out else null
                _session.update {
                    it.copy(
                        convertSummariesByTool = it.convertSummariesByTool + (IsoConvertTool.CLASSIC2_AND_PKG to IsoSummaryOutcomeUi(
                            title = if (encrypt) "ISO → ISO.BIN.ENC" else "ISO.BIN.ENC → ISO",
                            subtitle = out.name,
                            summary = IsoOperationSummary(1, src.length(), 1, res.outputBytes, elapsed),
                            primaryFile = inspectable,
                        )),
                    )
                }
                _events.tryEmit(IsoToolsEvent.ShowPush(src.name, out.name, inspectFile = inspectable))
            } catch (ce: CancellationException) {
                throw ce
            } catch (t: Throwable) {
                emitError(t)
            } finally {
                reservedOut?.let(::releaseReservation)
            }
        }
    }

    private fun readArtwork(file: File): ByteArray {
        val max = 8 * 1024 * 1024
        val size = file.length()
        require(file.isFile && size in 3L..max.toLong())
        val bytes = ByteArray(size.toInt())
        java.io.DataInputStream(file.inputStream()).use {
            it.readFully(bytes)
            require(it.read() == -1)
        }
        val png = byteArrayOf(-119, 80, 78, 71, 13, 10, 26, 10)
        val jpeg = byteArrayOf(-1, -40, -1)
        require(bytes.copyOf(8).contentEquals(png) || bytes.copyOf(3).contentEquals(jpeg))
        return bytes
    }

    fun runBuildClassic2Pkg(title: String, titleId: String, contentId: String) {
        val snap = _session.value
        val src = snap.classic2SourceFile ?: return
        scope.launch {
            var reservedOut: File? = null
            val startedAt = System.currentTimeMillis()
            try {
                val key16 = if (src.extension.equals("enc", true)) null else resolveRequiredKey16(snap.classic2KeyHex, snap.classic2KeyFile)
                val iconBytes = withContext(ioDispatcher) { snap.classic2IconFile?.let(::readArtwork) }
                val pic1Bytes = withContext(ioDispatcher) { snap.classic2Pic1File?.let(::readArtwork) }
                val outDir = withContext(ioDispatcher) { ensureSubdir(IsoToolsSubdir.CONVERTED) }
                val cleanTitleId = titleId.trim().uppercase()
                val outPkg = withContext(ioDispatcher) {
                    reserveUniqueFile(outDir, cleanTitleId.ifBlank { src.nameWithoutExtension }, "", ".pkg")
                }.also { reservedOut = it }
                val res = runManagedCoordinatorTask {
                    repository.buildClassic2PkgFromIso(
                        source = src,
                        outputFile = outPkg,
                        discKey16 = key16,
                        title = title.trim().ifBlank { src.nameWithoutExtension },
                        titleId = cleanTitleId,
                        contentId = contentId.trim().uppercase(),
                        config = snap.classic2ConfigFile,
                        icon0 = iconBytes,
                        pic1 = pic1Bytes,
                        safTreeUri = snap.classic2SafOutTreeUri,
                    )
                }
                val elapsed = (System.currentTimeMillis() - startedAt).coerceAtLeast(1L)
                val primary = if (snap.classic2SafOutTreeUri == null) res.outputFiles.firstOrNull() ?: outPkg else null
                val label = res.outputLabels.joinToString(", ").ifBlank { outPkg.name }
                _session.update {
                    it.copy(
                        convertSummariesByTool = it.convertSummariesByTool + (IsoConvertTool.CLASSIC2_AND_PKG to IsoSummaryOutcomeUi(
                            title = str(R.string.iso_pkg_built_title),
                            subtitle = label,
                            summary = IsoOperationSummary(1, src.length(), 1, res.totalSize, elapsed),
                            primaryFile = primary,
                            isPkgOutput = true,
                        )),
                    )
                }
                _events.tryEmit(IsoToolsEvent.ShowPush(cleanTitleId, label))
            } catch (ce: CancellationException) {
                throw ce
            } catch (t: Throwable) {
                emitError(t)
            } finally {
                reservedOut?.let(::releaseReservation)
            }
        }
    }

    fun setDiscToPkgSource(fileOrFolder: File) {
        _session.update { it.copy(discToPkgSource = fileOrFolder, cfw2OfwAudit = null) }
        runAuditCfw2Ofw(fileOrFolder, _session.value.discToPkgUpdate)
    }

    fun setDiscToPkgUpdate(fileOrFolder: File?) {
        _session.update { it.copy(discToPkgUpdate = fileOrFolder, cfw2OfwAudit = null) }
        _session.value.discToPkgSource?.let { src -> runAuditCfw2Ofw(src, fileOrFolder) }
    }

    fun setResignDigitalEboot(enabled: Boolean) {
        _session.update { it.copy(resignDigitalEboot = enabled, cfw2OfwAudit = null) }
        runAuditCfw2Ofw()
    }

    fun runAuditCfw2Ofw(
        source: File? = _session.value.discToPkgSource,
        update: File? = _session.value.discToPkgUpdate,
    ) {
        val gen = cfw2OfwAuditGeneration.incrementAndGet()
        cfw2OfwAuditJob?.cancel()
        val target = source ?: return
        val resign = _session.value.resignDigitalEboot
        fun current() = cfw2OfwAuditGeneration.get() == gen && _session.value.let {
            it.discToPkgSource == target && it.discToPkgUpdate == update && it.resignDigitalEboot == resign
        }
        cfw2OfwAuditJob = scope.launch {
            try {
                val report = repository.auditCfw2Ofw(target, update, userKeyVault, resign)
                _session.update { if (current()) it.copy(cfw2OfwAudit = report) else it }
            } catch (ce: CancellationException) {
                if (current()) _session.update { it.copy(cfw2OfwAudit = null) }
                throw ce
            } catch (t: Throwable) {
                if (current()) emitError(t)
            } finally {
                if (current()) cfw2OfwAuditJob = null
            }
        }
    }

    fun runConvertDiscToDigitalPkg(contentId: String, resignEboot: Boolean) {
        val snap = _session.value
        val src = snap.discToPkgSource ?: return
        scope.launch {
            var reservedOut: File? = null
            val startedAt = System.currentTimeMillis()
            try {
                val outDir = withContext(ioDispatcher) { ensureSubdir(IsoToolsSubdir.CONVERTED) }
                if (src.isDirectory) {
                    withContext(ioDispatcher) { assertNotInsideSource(src, outDir) }
                }
                val stem = snap.cfw2OfwAudit?.targetTitleId ?: stripIsoSuffix(src.name)
                val outPkg = withContext(ioDispatcher) {
                    reserveUniqueFile(outDir, stem, "_digital", ".pkg")
                }.also { reservedOut = it }
                val res = runManagedCoordinatorTask {
                    repository.convertDiscToDigitalPkg(
                        sourceFolderOrIso = src,
                        outputFile = outPkg,
                        contentId = contentId.trim().uppercase(),
                        updateFolderOrPkg = snap.discToPkgUpdate,
                        resignEboot = resignEboot,
                        keyVault = userKeyVault,
                    )
                }
                val elapsed = (System.currentTimeMillis() - startedAt).coerceAtLeast(1L)
                val primary = res.outputFiles.firstOrNull() ?: outPkg
                _session.update {
                    it.copy(
                        convertSummariesByTool = it.convertSummariesByTool + (IsoConvertTool.CLASSIC2_AND_PKG to IsoSummaryOutcomeUi(
                            title = str(R.string.iso_pkg_built_title),
                            subtitle = primary.name,
                            summary = IsoOperationSummary(1, res.totalSize, 1, res.totalSize, elapsed),
                            primaryFile = primary,
                            isPkgOutput = true,
                        )),
                    )
                }
                _events.tryEmit(IsoToolsEvent.ShowPush(src.name, primary.name))
            } catch (ce: CancellationException) {
                throw ce
            } catch (blocked: Cfw2OfwBlockedException) {
                _session.update {
                    if (it.discToPkgSource == src && it.discToPkgUpdate == snap.discToPkgUpdate &&
                        it.resignDigitalEboot == resignEboot) it.copy(cfw2OfwAudit = blocked.report) else it
                }
                _events.tryEmit(IsoToolsEvent.ShowSnackbar(str(R.string.iso_cfw2ofw_blocked_msg)))
            } catch (t: Throwable) {
                emitError(t)
            } finally {
                reservedOut?.let(::releaseReservation)
            }
        }
    }

    // ------------------------------------------------------------------ Aba 4: Dividir (#46–#49)

    fun setSplitPickedFile(file: File) {
        _session.update {
            val nextMode = when {
                isBigFile666PartName(file.name) && it.activeSplitMode != IsoSplitMode.VALIDATE_SEQUENCE ->
                    IsoSplitMode.BIG_FILES_666
                IsoSplitFiles.isPartName(file.name) && it.activeSplitMode == IsoSplitMode.SPLIT_ISO ->
                    IsoSplitMode.JOIN_ISO
                else -> it.activeSplitMode
            }
            it.copy(
                activeSplitMode = nextMode,
                splitPickedFile = file,
                splitSafSourceUri = null,
                splitSafSourceLabel = null,
                sequenceValidation = null,
            )
        }
        if (IsoSplitFiles.isPartName(file.name) || isBigFile666PartName(file.name)) {
            validateSelectedSequence(file)
        }
    }

    fun setSplitPickedOutputDir(dir: File) {
        _session.update {
            it.copy(
                splitPickedOutputDir = dir.absolutePath,
                splitSafOutTreeUri = null,
                splitSafOutTreeLabel = null,
            )
        }
    }

    fun setSplitSafSource(uri: Uri, label: String, treeUri: Uri?) {
        _session.update {
            it.copy(
                activeSplitMode = if (IsoSplitFiles.isPartName(label)) IsoSplitMode.JOIN_ISO else IsoSplitMode.SPLIT_ISO,
                splitPickedFile = null,
                splitSafSourceUri = uri,
                splitSafSourceLabel = label,
                splitSafJoinTreeUri = treeUri ?: it.splitSafJoinTreeUri,
                splitSafJoinTreeLabel = if (treeUri != null) label else it.splitSafJoinTreeLabel,
            )
        }
    }

    fun clearSplitSafSource() {
        _session.update {
            it.copy(
                splitSafSourceUri = null,
                splitSafSourceLabel = null,
                splitSafJoinTreeUri = null,
                splitSafJoinTreeLabel = null,
            )
        }
    }

    fun setSplitSafJoinTree(uri: Uri, label: String) {
        _session.update { it.copy(splitSafJoinTreeUri = uri, splitSafJoinTreeLabel = label) }
    }

    fun setSplitSafOutTree(uri: Uri, label: String) {
        _session.update { it.copy(splitSafOutTreeUri = uri, splitSafOutTreeLabel = label) }
    }

    fun clearSplitSafOutTree() {
        _session.update { it.copy(splitSafOutTreeUri = null, splitSafOutTreeLabel = null) }
    }

    // #46 Dividir .iso -> .iso.0+
    fun executeSplitIso(maxPartBytes: Long) {
        val snap = _session.value
        val localFile = snap.splitPickedFile
        val safUri = snap.splitSafSourceUri
        if (localFile == null && safUri == null) return
        scope.launch {
            var reservedBase: File? = null
            val startedAt = System.currentTimeMillis()
            try {
                val srcName = localFile?.name ?: snap.splitSafSourceLabel ?: "image.iso"
                val safOutTree = snap.splitSafOutTreeUri
                val localBase = if (safOutTree == null) {
                    val outDir = snap.splitPickedOutputDir?.let(::File) ?: ensureSubdir(IsoToolsSubdir.FAT32)
                    withContext(ioDispatcher) {
                        reserveUniqueFile(outDir, stripIsoSuffix(srcName), "", ".iso")
                    }.also { reservedBase = it }
                } else {
                    null
                }
                val labels = runManagedCoordinatorTask {
                    repository.splitIso(
                        isoFile = localFile,
                        isoUri = safUri,
                        sourceName = srcName,
                        localOutputBase = localBase,
                        safTreeUri = safOutTree,
                        maxPartBytes = maxPartBytes,
                    )
                }
                val elapsed = (System.currentTimeMillis() - startedAt).coerceAtLeast(1L)
                val firstOut = localBase?.let { IsoSplitFiles.partFile(it, 0) }?.takeIf { it.isFile }
                val totalBytes = localFile?.length() ?: (labels.size.toLong() * maxPartBytes)
                val summary = IsoSummaryOutcomeUi(
                    title = str(R.string.pkg_msg_fat_split, labels.size),
                    subtitle = labels.joinToString(", "),
                    summary = IsoOperationSummary(1, totalBytes, labels.size, totalBytes, elapsed),
                    primaryFile = firstOut,
                )
                _session.update { it.copy(lastSplitSummary = summary) }
                _events.tryEmit(IsoToolsEvent.ShowPush(srcName, summary.title, inspectFile = firstOut))
            } catch (ce: CancellationException) {
                throw ce
            } catch (t: Throwable) {
                emitError(t)
            } finally {
                reservedBase?.let(::releaseReservation)
            }
        }
    }

    // #47 Unir .iso.0+ -> .iso
    fun executeJoinIso() {
        val snap = _session.value
        val localPart = snap.splitPickedFile
        val safOutTree = snap.splitSafOutTreeUri
        scope.launch {
            var reservedDest: File? = null
            val startedAt = System.currentTimeMillis()
            try {
                val firstName = localPart?.name ?: snap.splitSafSourceLabel ?: "image.iso.0"
                val baseIsoName = "${stripIsoSuffix(firstName)}.iso"
                val localDest = if (safOutTree == null) {
                    val outDir = snap.splitPickedOutputDir?.let(::File) ?: ensureSubdir(IsoToolsSubdir.FAT32)
                    withContext(ioDispatcher) {
                        reserveUniqueFile(outDir, stripIsoSuffix(firstName), "_joined", ".iso")
                    }.also { reservedDest = it }
                } else {
                    null
                }
                val localParts = if (localPart != null) {
                    withContext(ioDispatcher) { IsoSplitFiles.discoverParts(localPart) }
                } else {
                    emptyList()
                }
                val partTree = if (localPart == null) {
                    snap.splitSafJoinTreeUri
                        ?: snap.splitSafSourceUri?.let { uri -> context?.let { SafSourceOpener.sourceTreeUri(it, uri) } }
                } else {
                    null
                }
                val desc = runManagedCoordinatorTask {
                    repository.joinIsoParts(
                        firstPartFile = localPart,
                        safPartTreeUri = partTree,
                        firstPartName = if (localPart == null) firstName else null,
                        localDestFile = localDest,
                        safOutTreeUri = safOutTree,
                        safOutName = if (safOutTree != null) baseIsoName else null,
                    )
                }
                val elapsed = (System.currentTimeMillis() - startedAt).coerceAtLeast(1L)
                val outBytes = localDest?.length() ?: localParts.sumOf { it.length() }
                val summary = IsoSummaryOutcomeUi(
                    title = str(R.string.pkg_msg_fat_joined, localDest?.name ?: desc),
                    subtitle = desc,
                    summary = IsoOperationSummary(localParts.size.coerceAtLeast(1), outBytes, 1, outBytes, elapsed),
                    primaryFile = localDest,
                )
                _session.update { it.copy(lastSplitSummary = summary) }
                _events.tryEmit(IsoToolsEvent.ShowPush(baseIsoName, desc, inspectFile = localDest))
            } catch (ce: CancellationException) {
                throw ce
            } catch (t: Throwable) {
                emitError(t)
            } finally {
                reservedDest?.let(::releaseReservation)
            }
        }
    }

    // #48 Big Files (.66600+) para formato pasta
    fun executeBigFile666(split: Boolean, maxPartBytes: Long = FAT32_ISO_SPLIT_SIZE) {
        val snap = _session.value
        val src = snap.splitPickedFile ?: return
        scope.launch {
            var reservedOut: File? = null
            try {
                val outDir = snap.splitPickedOutputDir?.let(::File) ?: ensureSubdir(IsoToolsSubdir.FAT32)
                if (split) {
                    val outBase = withContext(ioDispatcher) {
                        reserveUniqueFile(
                            outDir,
                            src.nameWithoutExtension,
                            "",
                            src.extension.takeIf { it.isNotBlank() }?.let { ".$it" } ?: ".bin",
                        )
                    }.also { reservedOut = it }
                    val opSummary = runManagedCoordinatorTask {
                        repository.splitBigFile666(src, outBase, maxPartBytes)
                    }
                    _session.update {
                        it.copy(
                            lastSplitSummary = IsoSummaryOutcomeUi(
                                title = str(R.string.pkg_msg_fat_split, opSummary.outputFiles),
                                subtitle = "${outBase.name}.66600+",
                                summary = opSummary,
                            ),
                        )
                    }
                    _events.tryEmit(IsoToolsEvent.ShowPush(src.name, "${outBase.name}.66600+"))
                } else {
                    val cleanName = if (isBigFile666PartName(src.name)) src.name.dropLast(6) else src.name
                    val stem = cleanName.substringBeforeLast('.', cleanName)
                    val ext = cleanName.substringAfterLast('.', "").takeIf { it != cleanName && it.isNotBlank() } ?: "bin"
                    val dest = withContext(ioDispatcher) {
                        reserveUniqueFile(outDir, stem, "_joined", ".$ext")
                    }.also { reservedOut = it }
                    val opSummary = runManagedCoordinatorTask {
                        repository.joinBigFile666(src, dest)
                    }
                    _session.update {
                        it.copy(
                            lastSplitSummary = IsoSummaryOutcomeUi(
                                title = str(R.string.pkg_msg_fat_joined, dest.name),
                                subtitle = dest.name,
                                summary = opSummary,
                            ),
                        )
                    }
                    _events.tryEmit(IsoToolsEvent.ShowPush(src.name, dest.name))
                }
            } catch (ce: CancellationException) {
                throw ce
            } catch (t: Throwable) {
                emitError(t)
            } finally {
                reservedOut?.let(::releaseReservation)
            }
        }
    }

    // #49 Validar sequência & renomear partes sincronizadamente
    fun validateSelectedSequence(firstOrAnyPart: File? = _session.value.splitPickedFile) {
        if (firstOrAnyPart == null) return
        scope.launch {
            val outcome = withContext(ioDispatcher) {
                runCatching {
                    val candidates = discoverCandidateSequenceFiles(firstOrAnyPart)
                    val validated = repository.validateIsoOrBigFileSequence(candidates)
                    SequenceValidationUi(
                        isValid = true,
                        parts = validated,
                        totalBytes = validated.sumOf { it.length() },
                    )
                }.getOrElse { err ->
                    val rawParts = runCatching { discoverCandidateSequenceFiles(firstOrAnyPart) }.getOrDefault(emptyList())
                    SequenceValidationUi(
                        isValid = false,
                        parts = rawParts,
                        totalBytes = rawParts.sumOf { if (it.isFile) it.length() else 0L },
                        errorDetail = errorMessage(err),
                    )
                }
            }
            _session.update { it.copy(sequenceValidation = outcome) }
        }
    }

    fun syncRenamePartSequence(newStemRaw: String) {
        val part = _session.value.splitPickedFile ?: return
        val cleanStem = repository.sanitizeWebmanName(newStemRaw.trim(), allowExtendedAscii = true)
            .removeSuffix(".iso")
            .removeSuffix(".ISO")
            .trim()
        if (cleanStem.isEmpty()) return
        scope.launch {
            val startedAt = System.currentTimeMillis()
            try {
                if (IsoSplitFiles.isPartName(part.name) || part.extension.equals("iso", ignoreCase = true)) {
                    val targetName = "$cleanStem.iso"
                    val moved = withContext(ioDispatcher) {
                        repository.isoKit().renameIsoWithSidecars(part, targetName)
                    }
                    val elapsed = (System.currentTimeMillis() - startedAt).coerceAtLeast(1L)
                    val firstMoved = moved.firstOrNull()
                    val totalBytes = withContext(ioDispatcher) { moved.sumOf { it.length() } }
                    _session.update {
                        it.copy(
                            splitPickedFile = firstMoved ?: part,
                            lastSplitSummary = IsoSummaryOutcomeUi(
                                title = str(R.string.iso_rename_done_title),
                                subtitle = firstMoved?.name ?: targetName,
                                summary = IsoOperationSummary(moved.size, totalBytes, moved.size, totalBytes, elapsed),
                                primaryFile = firstMoved,
                            ),
                        )
                    }
                    if (firstMoved != null) validateSelectedSequence(firstMoved)
                    _events.tryEmit(IsoToolsEvent.ShowPush(str(R.string.iso_rename_done_title), targetName, inspectFile = firstMoved))
                } else if (isBigFile666PartName(part.name)) {
                    val moved = withContext(ioDispatcher) {
                        val candidates = discoverCandidateSequenceFiles(part)
                        val validated = repository.validateIsoOrBigFileSequence(candidates)
                        val parent = requireNotNull(part.absoluteFile.parentFile)
                        val targets = validated.mapIndexed { idx, src ->
                            src to File(parent, "$cleanStem.666${idx.toString().padStart(2, '0')}")
                        }
                        require(targets.none { (_, dst) -> dst.exists() }) { "Target already exists" }
                        fun identity(file: File): Any {
                            val attrs = Files.readAttributes(file.toPath(), java.nio.file.attribute.BasicFileAttributes::class.java,
                                java.nio.file.LinkOption.NOFOLLOW_LINKS)
                            require(attrs.isRegularFile)
                            return attrs.fileKey() ?: throw IOException()
                        }
                        val keys = targets.associate { (src, _) -> src to identity(src) }
                        val moved = mutableListOf<Pair<File, File>>()
                        try {
                            for ((src, dst) in targets) {
                                require(identity(src) == keys[src])
                                Files.move(src.toPath(), dst.toPath())
                                moved.add(src to dst)
                                require(identity(dst) == keys[src])
                            }
                            moved.map { it.second }
                        } catch (failure: Throwable) {
                            for ((src, dst) in moved.asReversed()) {
                                runCatching {
                                    if (identity(dst) == keys[src]) Files.move(dst.toPath(), src.toPath())
                                }.onFailure(failure::addSuppressed)
                            }
                            throw failure
                        }
                    }
                    val elapsed = (System.currentTimeMillis() - startedAt).coerceAtLeast(1L)
                    val firstMoved = moved.firstOrNull()
                    val totalBytes = withContext(ioDispatcher) { moved.sumOf { it.length() } }
                    _session.update {
                        it.copy(
                            splitPickedFile = firstMoved ?: part,
                            lastSplitSummary = IsoSummaryOutcomeUi(
                                title = str(R.string.iso_rename_done_title),
                                subtitle = firstMoved?.name ?: cleanStem,
                                summary = IsoOperationSummary(moved.size, totalBytes, moved.size, totalBytes, elapsed),
                            ),
                        )
                    }
                    if (firstMoved != null) validateSelectedSequence(firstMoved)
                    _events.tryEmit(IsoToolsEvent.ShowPush(str(R.string.iso_rename_done_title), "$cleanStem.66600+"))
                }
            } catch (ce: CancellationException) {
                throw ce
            } catch (t: Throwable) {
                emitError(t)
            }
        }
    }

    // ------------------------------------------------------------------ Utilitários internos

    private suspend fun resolveOptionalKey16(keyHex: String?, keyFile: File?, keyUri: Uri?): ByteArray? =
        withContext(ioDispatcher) {
            val clean = keyHex?.trim()?.takeIf { it.isNotEmpty() }
            when {
                clean != null -> IsoKeyParser.parseHex(clean)
                keyFile != null -> IsoKeyParser.parseKeyFile(keyFile)
                keyUri != null -> {
                    val ctx = requireNotNull(context) { str(R.string.pkg_err_saf_context_unavailable) }
                    IsoKeyParser.parseKeyBytes(SafSourceOpener.readBytesLimited(ctx, keyUri, 4096))
                }
                else -> null
            }
        }

    private suspend fun resolveRequiredKey16(keyHex: String?, keyFile: File?): ByteArray =
        resolveOptionalKey16(keyHex, keyFile, null)
            ?: throw IllegalArgumentException(str(R.string.iso_err_key_required))

    private fun assertNotInsideSource(sourceDir: File, outputDir: File) {
        val canonicalSrc = runCatching { sourceDir.canonicalPath }.getOrElse { sourceDir.absolutePath }
        val canonicalOut = runCatching { outputDir.canonicalPath }.getOrElse { outputDir.absolutePath }
        if (canonicalOut == canonicalSrc || canonicalOut.startsWith("$canonicalSrc${File.separator}")) {
            throw IOException(str(R.string.pkg_err_output_inside_source))
        }
    }

    private fun emitError(t: Throwable) {
        _events.tryEmit(IsoToolsEvent.ShowSnackbar(errorMessage(t)))
    }

    private fun errorMessage(t: Throwable): String {
        val id = when (t) {
            is TaskCancelledException, is CancellationException -> return str(R.string.pkg_msg_cancelled)
            is ConsoleFtpException -> when (t.code) {
                FtpErrorCode.INVALID_TARGET, FtpErrorCode.NON_LOCAL_HOST, FtpErrorCode.PASV_HOST_MISMATCH -> R.string.iso_err_ftp_target
                FtpErrorCode.INVALID_INPUT, FtpErrorCode.INVALID_REMOTE_PATH, FtpErrorCode.DIRECTORY_ERROR,
                FtpErrorCode.ACCESS_DENIED_PATH, FtpErrorCode.TOO_LARGE -> R.string.iso_err_ftp_input
                FtpErrorCode.CONNECTION_FAILED -> R.string.iso_err_ftp_connection
                FtpErrorCode.TIMEOUT -> R.string.iso_err_ftp_timeout
                FtpErrorCode.AUTH_FAILED -> R.string.iso_err_ftp_auth
                FtpErrorCode.PROTOCOL_ERROR, FtpErrorCode.UNSUPPORTED_COMMAND -> R.string.iso_err_ftp_protocol
                FtpErrorCode.TRANSFER_FAILED, FtpErrorCode.SIZE_MISMATCH,
                FtpErrorCode.STAGING_ROLLBACK_FAILED -> R.string.iso_err_ftp_transfer
                FtpErrorCode.SOURCE_UNAVAILABLE -> R.string.iso_err_ftp_source
            }
            is ChdUnsupportedCodecException -> R.string.iso_err_chd_codec
            is PsarcFormatException -> R.string.iso_err_psarc
            is MselfFormatException -> R.string.iso_err_mself
            is Cfw2OfwBlockedException -> R.string.iso_cfw2ofw_blocked_msg
            is SecurityException -> R.string.iso_err_access
            is IOException -> R.string.iso_err_io
            else -> R.string.iso_err_operation
        }
        return if (BuildConfig.DEBUG) "${str(id)} (${t.javaClass.simpleName})" else str(id)
    }

    private fun str(@StringRes resId: Int, vararg args: Any): String {
        val ctx = context
        if (ctx != null) return ctx.getString(resId, *args)
        return resId.toString()
    }

    companion object {
        fun isBigFile666PartName(name: String): Boolean =
            name.length > 6 &&
                name.takeLast(6).startsWith(".666") &&
                name.takeLast(2).all { it in '0'..'9' }

        fun stripIsoSuffix(rawName: String): String {
            val base = if (IsoSplitFiles.isPartName(rawName)) {
                rawName.substringBeforeLast('.')
            } else if (isBigFile666PartName(rawName)) {
                rawName.dropLast(6)
            } else {
                rawName
            }
            return if (base.endsWith(".iso", ignoreCase = true)) base.dropLast(4) else base.substringBeforeLast('.', base)
        }

        fun sanitizeStem(raw: String, fallback: String): String =
            ContentIdValidator.sanitizeFileStem(raw, fallback)
                .replace('/', '_')
                .replace('\\', '_')
                .trim('.')
                .ifBlank { fallback }

        fun defaultFtpFolderForHint(hint: IsoPlatformHint): ConsoleIsoFtpFolder = when (hint) {
            IsoPlatformHint.CLASSIC_2 -> ConsoleIsoFtpFolder.PS2ISO
            IsoPlatformHint.CLASSIC_1 -> ConsoleIsoFtpFolder.PSXISO
            IsoPlatformHint.NATIVE, IsoPlatformHint.UNKNOWN -> ConsoleIsoFtpFolder.PS3ISO
        }

        fun inferClassicKind(file: File): ClassicImageKind = when (file.extension.lowercase()) {
            "sbi" -> ClassicImageKind.SBI
            "cso" -> ClassicImageKind.PORTABLE
            "cue", "ccd", "bin", "img" -> ClassicImageKind.CLASSIC1
            else -> ClassicImageKind.CLASSIC2
        }

        fun suggestIsoVirtualPath(file: File): String = when {
            file.name.equals("PARAM.SFO", ignoreCase = true) -> "${IsoKit.gameRoot}/PARAM.SFO"
            file.name.equals("ICON0.PNG", ignoreCase = true) -> "${IsoKit.gameRoot}/ICON0.PNG"
            file.name.equals("PIC1.PNG", ignoreCase = true) -> "${IsoKit.gameRoot}/PIC1.PNG"
            file.name.equals("LIC.DAT", ignoreCase = true) -> IsoKit.gameLicensePath
            file.name.equals("EBOOT.BIN", ignoreCase = true) -> "${IsoKit.gameRoot}/USRDIR/EBOOT.BIN"
            else -> "${IsoKit.gameRoot}/USRDIR/${file.name}"
        }

        private fun findSiblingDkey(isoOrPart: File): File? = runCatching {
            val base = IsoSplitFiles.normalizeBaseFile(isoOrPart.absoluteFile)
            val parent = base.parentFile ?: return null
            val stem = base.nameWithoutExtension
            parent.listFiles()?.firstOrNull { f ->
                f.isFile && (f.name.equals("$stem.dkey", ignoreCase = true) || f.name.equals("$stem.key", ignoreCase = true))
            }
        }.getOrNull()

        private fun discoverCandidateSequenceFiles(anyPart: File): List<File> {
            val parent = anyPart.absoluteFile.parentFile ?: return listOf(anyPart)
            if (isBigFile666PartName(anyPart.name)) {
                val prefix = anyPart.name.dropLast(6) + ".666"
                return parent.listFiles().orEmpty()
                    .filter { it.isFile && it.name.startsWith(prefix) && it.name.length == prefix.length + 2 }
                    .sortedBy { it.name }
            }
            val base = IsoSplitFiles.normalizeBaseFile(anyPart.absoluteFile)
            return (0..99).map { IsoSplitFiles.partFile(base, it) }.filter { it.exists() }
        }

        internal fun hasIsoOrPartCollision(parent: File, candidate: File): Boolean {
            if (candidate.exists()) return true
            val entries = parent.list() ?: return false
            val isoPartPrefix = "${candidate.name}."
            val bigPartPrefix = "${candidate.name}.666"
            val siblingCue = "${candidate.nameWithoutExtension}.cue"
            return entries.any { name ->
                name.equals(siblingCue, ignoreCase = true) ||
                    (name.startsWith(isoPartPrefix, ignoreCase = true) && name.substring(isoPartPrefix.length).all { it.isDigit() }) ||
                    (name.startsWith(bigPartPrefix, ignoreCase = true) && name.length == bigPartPrefix.length + 2)
            }
        }
    }
}

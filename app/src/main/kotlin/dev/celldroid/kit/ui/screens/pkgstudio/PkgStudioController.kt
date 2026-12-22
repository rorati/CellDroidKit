package dev.celldroid.kit.ui.screens.pkgstudio

import android.content.Context
import android.content.Intent
import android.net.Uri
import androidx.annotation.StringRes
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.outlined.ManageSearch
import androidx.compose.material.icons.automirrored.rounded.ManageSearch
import androidx.compose.material.icons.outlined.Build
import androidx.compose.material.icons.outlined.ContentCut
import androidx.compose.material.icons.outlined.Inventory2
import androidx.compose.material.icons.rounded.Build
import androidx.compose.material.icons.rounded.ContentCut
import androidx.compose.material.icons.rounded.Inventory2
import androidx.compose.runtime.Immutable
import androidx.compose.ui.graphics.vector.ImageVector
import dev.celldroid.core.crypto.PkgCryptoConstants
import dev.celldroid.core.crypto.UserKeyVault
import dev.celldroid.core.license.EdatCryptoEngine
import dev.celldroid.core.license.EdatEncryptOptions
import dev.celldroid.core.self.FselfBuilder
import dev.celldroid.core.self.SelfSignerEngine
import dev.celldroid.core.service.MergeOptions
import dev.celldroid.core.service.PackResult
import dev.celldroid.core.service.PkgBatchItemStatus
import dev.celldroid.core.service.PkgBatchReport
import dev.celldroid.core.service.PkgDiffReport
import dev.celldroid.core.service.PkgMergePlan
import dev.celldroid.core.service.PkgMergeResult
import dev.celldroid.core.service.PkgMultiPartPackResult
import dev.celldroid.core.service.PkgUnpacker
import dev.celldroid.core.service.PkgVirtualEntry
import dev.celldroid.core.service.ResignResult
import dev.celldroid.core.service.TaskCancelledException
import dev.celldroid.core.service.UnpackFolderNaming
import dev.celldroid.core.service.UnpackPreset
import dev.celldroid.core.sfo.SfoFormatter
import dev.celldroid.core.sfo.SfoPatchTransforms
import dev.celldroid.core.sfo.SfoPresetKind
import dev.celldroid.core.sfo.SfoWriter
import dev.celldroid.kit.R
import dev.celldroid.kit.data.AtomicPackageKind
import dev.celldroid.kit.data.PkgFolderDraft
import dev.celldroid.kit.data.PkgPackRequest
import dev.celldroid.kit.data.PkgPreferencesStore
import dev.celldroid.kit.data.RealPkgInspectionState
import dev.celldroid.kit.data.RealPkgWorkspaceRepository
import dev.celldroid.kit.model.ContentIdValidator
import dev.celldroid.kit.model.PkgOutputMode
import dev.celldroid.kit.model.PkgPackProfile
import dev.celldroid.kit.model.PkgSummaryUi
import dev.celldroid.kit.model.SfoFieldUi
import dev.celldroid.kit.storage.CellDroidWorkspaceDirs
import dev.celldroid.kit.storage.PkgStudioSubdir
import dev.celldroid.kit.storage.SafSourceOpener
import dev.celldroid.kit.storage.StorageAccessManager
import dev.celldroid.kit.ui.components.PatchDraft
import dev.celldroid.kit.ui.components.stripSplitOrPkgSuffix
import java.io.File
import java.io.IOException
import java.nio.file.Files
import java.util.Collections
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong
import kotlin.coroutines.coroutineContext
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/** As 4 abas do PKG Studio organizadas por objetivo de quem usa. */
enum class PkgStudioTab(
    val id: String,
    @StringRes val labelRes: Int,
    val selectedIcon: ImageVector,
    val unselectedIcon: ImageVector,
) {
    OPEN("open", R.string.pkg_tab_open, Icons.AutoMirrored.Rounded.ManageSearch, Icons.AutoMirrored.Outlined.ManageSearch),
    CREATE("create", R.string.pkg_tab_create, Icons.Rounded.Inventory2, Icons.Outlined.Inventory2),
    MODIFY("modify", R.string.pkg_tab_modify, Icons.Rounded.Build, Icons.Outlined.Build),
    USB_FAT32("usb_fat32", R.string.pkg_tab_pendrive, Icons.Rounded.ContentCut, Icons.Outlined.ContentCut),
}

/** Subferramentas reunidas em lugar único dentro da aba Modificar. */
enum class PkgModifyTool {
    CONVERT,
    MERGE,
    SFO_EDITOR,
    PATCH,
    DIFF,
    BATCH_UNPACK,
    SIGN_CRYPTO,
}

enum class SelfCryptoAction {
    SIGN_ELF,
    DECRYPT_SELF,
    RESIGN_SELF,
}

@Immutable
data class ExtractSummaryUi(
    val extractedCount: Int,
    val destinationLabel: String,
    val outputDir: File? = null,
)

@Immutable
data class BatchSummaryUi(
    val successCount: Int,
    val failureCount: Int,
    val cancelled: Boolean,
    val failureDetails: List<String> = emptyList(),
    val outputDir: File? = null,
)

@Immutable
data class PkgStudioSessionState(
    val activeTab: PkgStudioTab = PkgStudioTab.OPEN,
    val activeModifyTool: PkgModifyTool = PkgModifyTool.CONVERT,
    val isInspectingPkg: Boolean = false,
    val selectedTreePaths: Set<String> = emptySet(),
    val isComputingHashes: Boolean = false,
    val safSourceDocUri: Uri? = null,
    val safSourceTreeUri: Uri? = null,
    val safSourceName: String? = null,
    val lastExtractResult: ExtractSummaryUi? = null,
    val packerPickedOutputDir: String? = null,
    val packerSafTreeUri: Uri? = null,
    val packerSafTreeLabel: String? = null,
    val atomicSourceFiles: List<File> = emptyList(),
    val lastPackResult: PackResult? = null,
    val lastMultiPackResult: PkgMultiPartPackResult? = null,
    val convertSourceFile: File? = null,
    val convertSourceSafUri: Uri? = null,
    val convertSourceSafTreeUri: Uri? = null,
    val convertSourceSafName: String? = null,
    val convertBatchSourceDir: File? = null,
    val convertBatchOutputDir: File? = null,
    val lastConvertResult: ResignResult? = null,
    val lastBatchSummary: BatchSummaryUi? = null,
    val mergeSourcePackages: List<File> = emptyList(),
    val mergePickedOutputDir: String? = null,
    val mergeSafOutputTreeUri: Uri? = null,
    val mergeSafOutputTreeLabel: String? = null,
    val isMerging: Boolean = false,
    val mergeError: String? = null,
    val lastMergeResult: PkgMergeResult? = null,
    val isSavingSfo: Boolean = false,
    val sfoSavedNotice: String? = null,
    val sfoReportNotice: String? = null,
    val patchSourceFile: File? = null,
    val patchDraft: PatchDraft? = null,
    val lastPatchResult: PackResult? = null,
    val diffFirstRef: String? = null,
    val diffSecondRef: String? = null,
    val diffFirstLabel: String = "",
    val diffSecondLabel: String = "",
    val diffFirstTreeUri: Uri? = null,
    val diffSecondTreeUri: Uri? = null,
    val diffReport: PkgDiffReport? = null,
    val isComparingDiff: Boolean = false,
    val batchUnpackSourceDir: File? = null,
    val batchUnpackOutputDir: File? = null,
    val lastBatchUnpackSummary: BatchSummaryUi? = null,
    val fat32PickedFilePath: String? = null,
    val fat32PickedOutputDir: String? = null,
    val fat32SafSourceUri: Uri? = null,
    val fat32SafSourceLabel: String? = null,
    val fat32SafJoinTreeUri: Uri? = null,
    val fat32SafJoinTreeLabel: String? = null,
    val fat32SafOutputTreeUri: Uri? = null,
    val fat32SafOutputTreeLabel: String? = null,
    val lastFat32SplitParts: List<File> = emptyList(),
    val lastFat32JoinFile: File? = null,
    val lastFat32SafDescription: String? = null,
    val signCryptoInputFile: File? = null,
    val lastSignCryptoOutput: File? = null,
    val lastSignCryptoSummary: String? = null,
)

sealed interface PkgStudioEvent {
    data class ShowSnackbar(val message: String) : PkgStudioEvent
    data class ShowPush(
        val title: String,
        val body: String,
        val inspectFile: File? = null,
    ) : PkgStudioEvent
    data class StartIntent(val intent: Intent) : PkgStudioEvent
}

/**
 * Controlador compartilhado do PKG Studio incluído no CellDroidKit.
 * Mantido no [dev.celldroid.kit.di.AppContainer] para preservar seleções, abas, fluxos e
 * execução de tarefas em segundo plano durante rotações de tela ou saída temporária do app.
 */
class PkgStudioController(
    private val context: Context?,
    private val scope: CoroutineScope,
    val repository: RealPkgWorkspaceRepository,
    private val preferencesStore: PkgPreferencesStore,
    private val storageAccessManager: StorageAccessManager,
    private val ioDispatcher: CoroutineDispatcher = Dispatchers.IO,
    private val userKeyVault: UserKeyVault? = null,
) {
    private val _session = MutableStateFlow(PkgStudioSessionState())
    val session: StateFlow<PkgStudioSessionState> = _session.asStateFlow()

    val safTreeUri: StateFlow<String?> = preferencesStore.safTreeUri

    private val _events = MutableSharedFlow<PkgStudioEvent>(extraBufferCapacity = 24)
    val events: SharedFlow<PkgStudioEvent> = _events.asSharedFlow()

    private val _tabSelectionRequests = MutableSharedFlow<PkgStudioTab>(extraBufferCapacity = 8)
    val tabSelectionRequests: SharedFlow<PkgStudioTab> = _tabSelectionRequests.asSharedFlow()

    private var inspectJob: Job? = null
    private var diffJob: Job? = null
    private val diffGeneration = AtomicLong(0L)
    private val inspectGeneration = AtomicLong(0L)
    private val reservationLock = Any()
    private val reservedOutputKeys = HashSet<String>()
    private val managedTaskCount = AtomicInteger(0)
    private val managedFinishedTaskIds = ConcurrentHashMap.newKeySet<String>()

    fun isTaskHandledByController(taskId: String): Boolean =
        managedTaskCount.get() > 0 || taskId in managedFinishedTaskIds

    private suspend inline fun <T> runManagedCoordinatorTask(block: () -> T): T {
        managedTaskCount.incrementAndGet()
        return try {
            block()
        } finally {
            repository.lastFinishedTask.value?.id?.let { id ->
                if (managedFinishedTaskIds.size > 64) managedFinishedTaskIds.clear()
                managedFinishedTaskIds.add(id)
            }
            managedTaskCount.decrementAndGet()
        }
    }

    private fun reservationKey(file: File): String =
        runCatching { file.canonicalFile.path }.getOrElse { file.absoluteFile.path }

    private fun reserveUniqueDir(parent: File, baseName: String): File {
        synchronized(reservationLock) {
            val clean = sanitizeName(baseName, "extracted")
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

    private fun reserveUniqueFile(parent: File, stem: String, suffix: String, extensionWithDot: String): File {
        synchronized(reservationLock) {
            val cleanStem = sanitizeName(stem, "output")
            val ext = if (extensionWithDot.startsWith('.')) extensionWithDot else ".$extensionWithDot"
            var idx = 1
            while (true) {
                val candidate = if (idx == 1) {
                    File(parent, "$cleanStem$suffix$ext")
                } else {
                    File(parent, "${cleanStem}${suffix}_$idx$ext")
                }
                val key = reservationKey(candidate)
                if (!hasFileOrSplitCollision(parent, candidate) && key !in reservedOutputKeys) {
                    reservedOutputKeys.add(key)
                    return candidate
                }
                idx++
            }
        }
    }

    private fun releaseReservation(file: File) {
        synchronized(reservationLock) {
            reservedOutputKeys.remove(reservationKey(file))
        }
    }

    fun selectTab(tab: PkgStudioTab) {
        _session.update { it.copy(activeTab = tab) }
        _tabSelectionRequests.tryEmit(tab)
    }

    fun openModifyTool(tool: PkgModifyTool) {
        _session.update { it.copy(activeTab = PkgStudioTab.MODIFY, activeModifyTool = tool) }
        _tabSelectionRequests.tryEmit(PkgStudioTab.MODIFY)
    }

    fun onPagerSettled(tab: PkgStudioTab) {
        _session.update { if (it.activeTab == tab) it else it.copy(activeTab = tab) }
    }

    fun defaultRootDir(): File = File(preferencesStore.preferences.value.defaultOutputDir)

    fun defaultSubdir(subdir: PkgStudioSubdir): File =
        CellDroidWorkspaceDirs.pkgStudioSubdir(defaultRootDir(), subdir)

    fun ensureSubdir(subdir: PkgStudioSubdir): File =
        CellDroidWorkspaceDirs.ensurePkgStudioSubdir(defaultRootDir(), subdir)

    // ------------------------------------------------------------------ Aba 1: Abrir PKG

    fun openRecentEntry(pathOrUri: String) {
        if (pathOrUri.startsWith("content://")) {
            val uri = Uri.parse(pathOrUri)
            val ctx = context
            val displayName = ctx?.let { runCatching { SafSourceOpener.queryDisplayName(it, uri) }.getOrNull() }
                ?.takeIf { it.isNotBlank() }
                ?: uri.lastPathSegment?.substringAfterLast('/')?.ifBlank { null }
                ?: "package.pkg"
            val treeUri = ctx?.let { SafSourceOpener.sourceTreeUri(it, uri) }
            openSafPackage(uri, displayName, treeUri)
        } else {
            openLocalPackage(File(pathOrUri), switchToOpenTab = true)
        }
    }

    fun openLocalPackage(file: File, switchToOpenTab: Boolean = true) {
        if (switchToOpenTab) selectTab(PkgStudioTab.OPEN)
        inspectJob?.cancel()
        val gen = inspectGeneration.incrementAndGet()
        repository.clearPackageEditor()
        _session.update {
            it.copy(
                isInspectingPkg = true,
                selectedTreePaths = emptySet(),
                safSourceDocUri = null,
                safSourceTreeUri = null,
                safSourceName = null,
                lastExtractResult = null,
            )
        }
        inspectJob = scope.launch {
            try {
                repository.inspectPackage(file)
            } catch (ce: CancellationException) {
                throw ce
            } catch (t: Throwable) {
                if (inspectGeneration.get() == gen) emitError(t)
            } finally {
                if (inspectGeneration.get() == gen) {
                    _session.update { it.copy(isInspectingPkg = false) }
                }
            }
        }
    }

    fun openSafPackage(docUri: Uri, displayName: String, treeUri: Uri? = null) {
        val ctx = context ?: return
        selectTab(PkgStudioTab.OPEN)
        inspectJob?.cancel()
        val gen = inspectGeneration.incrementAndGet()
        repository.clearPackageEditor()
        val resolvedTree = treeUri ?: SafSourceOpener.sourceTreeUri(ctx, docUri)
        _session.update {
            it.copy(
                isInspectingPkg = true,
                selectedTreePaths = emptySet(),
                safSourceDocUri = docUri,
                safSourceTreeUri = resolvedTree,
                safSourceName = displayName,
                lastExtractResult = null,
            )
        }
        inspectJob = scope.launch {
            try {
                withContext(ioDispatcher) {
                    SafSourceOpener.openSingleOrSplitSource(ctx, docUri, resolvedTree, displayName).first.use { src ->
                        repository.inspectPackage(src, displayName, docUri.toString())
                    }
                }
            } catch (ce: CancellationException) {
                throw ce
            } catch (t: Throwable) {
                if (inspectGeneration.get() == gen) {
                    _session.update {
                        it.copy(safSourceDocUri = null, safSourceTreeUri = null, safSourceName = null)
                    }
                    emitError(t)
                }
            } finally {
                if (inspectGeneration.get() == gen) {
                    _session.update { it.copy(isInspectingPkg = false) }
                }
            }
        }
    }

    fun closeInspectedPackage() {
        inspectJob?.cancel()
        inspectGeneration.incrementAndGet()
        repository.clearInspection()
        repository.clearPackageEditor()
        _session.update {
            it.copy(
                isInspectingPkg = false,
                selectedTreePaths = emptySet(),
                safSourceDocUri = null,
                safSourceTreeUri = null,
                safSourceName = null,
                lastExtractResult = null,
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

    fun verifyCurrentPackage(verifyHanSignature: Boolean = true) {
        val current = repository.inspection.value ?: return
        val sessionSnap = _session.value
        scope.launch {
            try {
                val report = runManagedCoordinatorTask {
                    if (sessionSnap.safSourceDocUri != null || current.sourcePath.startsWith("content://")) {
                        val uri = sessionSnap.safSourceDocUri ?: Uri.parse(current.sourcePath)
                        repository.verifyPackageUri(
                            docUri = uri,
                            displayName = sessionSnap.safSourceName ?: current.summary.fileName,
                            treeUri = sessionSnap.safSourceTreeUri,
                            verifyHanSignature = verifyHanSignature,
                        )
                    } else {
                        repository.verifyPackage(File(current.sourcePath), verifyHanSignature)
                    }
                }
                val resId = if (report.isValid) R.string.pkg_msg_verified_ok else R.string.pkg_msg_verified_warn
                _events.tryEmit(PkgStudioEvent.ShowPush(str(R.string.action_verify), str(resId, current.summary.fileName)))
            } catch (ce: CancellationException) {
                throw ce
            } catch (t: Throwable) {
                emitError(t)
            }
        }
    }

    fun computeCurrentHashes() {
        val current = repository.inspection.value ?: return
        if (_session.value.isComputingHashes) return
        _session.update { it.copy(isComputingHashes = true) }
        scope.launch {
            try {
                repository.computeCurrentPackageHashes()
                _events.tryEmit(PkgStudioEvent.ShowSnackbar(str(R.string.pkg_msg_hashes_ok, current.summary.fileName)))
            } catch (ce: CancellationException) {
                throw ce
            } catch (t: Throwable) {
                emitError(t)
            } finally {
                _session.update { it.copy(isComputingHashes = false) }
            }
        }
    }

    fun extractCurrentLocal(
        selectedOnly: Boolean,
        preset: UnpackPreset = UnpackPreset.ALL,
        naming: UnpackFolderNaming = UnpackFolderNaming.PACKAGE_NAME,
    ) {
        val current = repository.inspection.value ?: return
        if (current.sourcePath.startsWith("content://")) return
        val selected = if (selectedOnly) _session.value.selectedTreePaths else null
        if (selectedOnly && selected.isNullOrEmpty()) return
        val srcFile = File(current.sourcePath)
        scope.launch {
            var outDir: File? = null
            try {
                outDir = withContext(ioDispatcher) {
                    val baseDir = ensureSubdir(PkgStudioSubdir.EXTRACTED)
                    val baseStem = PkgUnpacker.suggestFolderName(
                        packageBaseName = stripSplitOrPkgSuffix(current.summary.fileName),
                        inspection = current.inspection,
                        naming = naming,
                    )
                    val suffix = when {
                        selectedOnly -> "${sanitizeName(baseStem, "pkg")}_sel"
                        preset != UnpackPreset.ALL -> "${sanitizeName(baseStem, "pkg")}_${preset.name.lowercase()}"
                        else -> sanitizeName(baseStem, "pkg")
                    }
                    reserveUniqueDir(baseDir, suffix)
                }
                val res = runManagedCoordinatorTask {
                    repository.unpackPackage(srcFile, outDir, selected, preset)
                }
                _session.update {
                    it.copy(
                        lastExtractResult = ExtractSummaryUi(
                            extractedCount = res.extractedFiles.size,
                            destinationLabel = res.outputDir.absolutePath,
                            outputDir = res.outputDir,
                        ),
                    )
                }
                val msg = str(R.string.pkg_msg_extracted, res.extractedFiles.size, res.outputDir.name)
                _events.tryEmit(PkgStudioEvent.ShowPush(current.summary.title, msg))
            } catch (ce: CancellationException) {
                throw ce
            } catch (t: Throwable) {
                emitError(t)
            } finally {
                outDir?.let(::releaseReservation)
            }
        }
    }

    fun extractCurrentToSaf(
        targetTreeUri: Uri,
        selectedOnly: Boolean,
        preset: UnpackPreset = UnpackPreset.ALL,
        naming: UnpackFolderNaming = UnpackFolderNaming.PACKAGE_NAME,
    ) {
        val current = repository.inspection.value ?: return
        val sessionSnap = _session.value
        val selected = if (selectedOnly) sessionSnap.selectedTreePaths else null
        if (selectedOnly && selected.isNullOrEmpty()) return
        val baseStem = sanitizeName(
            PkgUnpacker.suggestFolderName(stripSplitOrPkgSuffix(current.summary.fileName), current.inspection, naming),
            "pkg",
        )
        val folderName = when {
            selectedOnly -> "${baseStem}_sel"
            preset != UnpackPreset.ALL -> "${baseStem}_${preset.name.lowercase()}"
            else -> baseStem
        }
        scope.launch {
            try {
                val res = runManagedCoordinatorTask {
                    if (sessionSnap.safSourceDocUri != null || current.sourcePath.startsWith("content://")) {
                        val uri = sessionSnap.safSourceDocUri ?: Uri.parse(current.sourcePath)
                        repository.unpackPackageUriToSafTree(
                            docUri = uri,
                            displayName = sessionSnap.safSourceName ?: current.summary.fileName,
                            targetTreeUri = targetTreeUri,
                            folderName = folderName,
                            selectedPaths = selected,
                            sourceTreeUri = sessionSnap.safSourceTreeUri,
                            preset = preset,
                        )
                    } else {
                        repository.unpackPackageFileToSafTree(
                            pkgFile = File(current.sourcePath),
                            targetTreeUri = targetTreeUri,
                            folderName = folderName,
                            selectedPaths = selected,
                            preset = preset,
                        )
                    }
                }
                _session.update {
                    it.copy(
                        lastExtractResult = ExtractSummaryUi(
                            extractedCount = res.extractedPaths.size,
                            destinationLabel = "SAF: $folderName",
                            outputDir = null,
                        ),
                    )
                }
                val msg = str(R.string.pkg_msg_extracted, res.extractedPaths.size, folderName)
                _events.tryEmit(PkgStudioEvent.ShowPush(current.summary.title, msg))
            } catch (ce: CancellationException) {
                throw ce
            } catch (t: Throwable) {
                emitError(t)
            }
        }
    }

    fun exportInspectionMedia(bytes: ByteArray, fileName: String, safTreeUri: Uri? = null) {
        val current = repository.inspection.value
        val stem = current?.summary?.titleId?.takeIf { it.isNotBlank() }
            ?: current?.summary?.fileName?.let { sanitizeName(stripSplitOrPkgSuffix(it), "pkg") }
            ?: "pkg"
        val resolvedName = if (safTreeUri != null) fileName else "${stem}_$fileName"
        scope.launch {
            try {
                val localDir = if (safTreeUri == null) withContext(ioDispatcher) { ensureSubdir(PkgStudioSubdir.MEDIA) } else null
                val dest = repository.exportInspectionMedia(bytes, resolvedName, localDir, safTreeUri)
                _events.tryEmit(PkgStudioEvent.ShowSnackbar(str(R.string.pkg_msg_media_saved, dest)))
            } catch (ce: CancellationException) {
                throw ce
            } catch (t: Throwable) {
                emitError(t)
            }
        }
    }

    fun shareOrInstallSummary(summary: PkgSummaryUi) {
        try {
            val intent = repository.buildShareOrInstallIntent(summary)
            _events.tryEmit(PkgStudioEvent.StartIntent(intent))
        } catch (t: Throwable) {
            emitError(t)
        }
    }

    fun shareOrInstallFile(file: File, contentId: String = "", titleId: String = "", isSplit: Boolean = false, partsCount: Int = 1) {
        try {
            val intent = repository.buildShareOrInstallIntent(file, contentId, titleId, isSplit, partsCount)
            _events.tryEmit(PkgStudioEvent.StartIntent(intent))
        } catch (t: Throwable) {
            emitError(t)
        }
    }

    // ------------------------------------------------------------------ Ações diretas -> Modificar

    fun openConvertForCurrentPackage() {
        val current = repository.inspection.value ?: return
        val snap = _session.value
        if (snap.safSourceDocUri != null || current.sourcePath.startsWith("content://")) {
            val uri = snap.safSourceDocUri ?: Uri.parse(current.sourcePath)
            setConvertSafSource(uri, snap.safSourceName ?: current.summary.fileName, snap.safSourceTreeUri)
        } else {
            setConvertLocalFile(File(current.sourcePath))
        }
        openModifyTool(PkgModifyTool.CONVERT)
    }

    fun editInspectedPackageSfo() {
        val current = repository.inspection.value ?: return
        try {
            repository.editInspectedSfo(current)
            _session.update { it.copy(sfoSavedNotice = null, sfoReportNotice = null) }
            openModifyTool(PkgModifyTool.SFO_EDITOR)
        } catch (t: Throwable) {
            emitError(t)
        }
    }

    fun preloadForMerge(file: File) {
        addMergePackage(file)
        openModifyTool(PkgModifyTool.MERGE)
    }

    // ------------------------------------------------------------------ Converter modo (Local / SAF / Lote)

    fun setConvertLocalFile(file: File) {
        _session.update {
            it.copy(
                convertSourceFile = file,
                convertSourceSafUri = null,
                convertSourceSafTreeUri = null,
                convertSourceSafName = null,
            )
        }
    }

    fun setConvertSafSource(docUri: Uri, displayName: String, treeUri: Uri?) {
        val resolvedTree = treeUri ?: context?.let { SafSourceOpener.sourceTreeUri(it, docUri) }
        _session.update {
            it.copy(
                convertSourceFile = null,
                convertSourceSafUri = docUri,
                convertSourceSafTreeUri = resolvedTree,
                convertSourceSafName = displayName,
            )
        }
    }

    fun setConvertBatchSourceDir(dir: File) {
        _session.update {
            it.copy(
                convertBatchSourceDir = dir,
                convertBatchOutputDir = it.convertBatchOutputDir ?: defaultSubdir(PkgStudioSubdir.PACKAGES),
            )
        }
    }

    fun setConvertBatchOutputDir(dir: File) {
        _session.update { it.copy(convertBatchOutputDir = dir) }
    }

    fun resignCurrentLocal(targetMode: PkgOutputMode, splitFat32: Boolean = false) {
        val current = repository.inspection.value ?: return
        if (current.sourcePath.startsWith("content://")) return
        resignLocalFile(File(current.sourcePath), targetMode, splitFat32)
    }

    fun resignLocalFile(
        sourceFile: File,
        targetMode: PkgOutputMode,
        splitFat32: Boolean = false,
        maxPartBytes: Long = PkgCryptoConstants.FAT32_SAFE_SPLIT_SIZE,
    ) {
        scope.launch {
            var dest: File? = null
            try {
                dest = withContext(ioDispatcher) {
                    val outDir = ensureSubdir(PkgStudioSubdir.PACKAGES)
                    val stem = sanitizeName(stripSplitOrPkgSuffix(sourceFile.name), "pkg")
                    val suffix = if (targetMode == PkgOutputMode.FINALIZED_HAN) "_han" else "_std"
                    reserveUniqueFile(outDir, stem, suffix, ".pkg")
                }
                val res: ResignResult = runManagedCoordinatorTask {
                    repository.resignPackage(sourceFile, dest, targetMode, splitFat32, maxPartBytes)
                }
                _session.update { it.copy(lastConvertResult = res) }
                val mainOut = res.outputFiles.firstOrNull() ?: dest
                val msg = str(R.string.pkg_msg_converted, mainOut.name)
                _events.tryEmit(PkgStudioEvent.ShowPush(sourceFile.name, msg, inspectFile = mainOut))
            } catch (ce: CancellationException) {
                throw ce
            } catch (t: Throwable) {
                emitError(t)
            } finally {
                dest?.let(::releaseReservation)
            }
        }
    }

    fun resignCurrentToSaf(
        targetTreeUri: Uri,
        targetMode: PkgOutputMode,
        splitFat32: Boolean = false,
    ) {
        val current = repository.inspection.value ?: return
        val sessionSnap = _session.value
        val stem = sanitizeName(stripSplitOrPkgSuffix(current.summary.fileName), "pkg")
        val suffix = if (targetMode == PkgOutputMode.FINALIZED_HAN) "_han" else "_std"
        val outName = "$stem$suffix.pkg"
        scope.launch {
            try {
                val res = runManagedCoordinatorTask {
                    if (sessionSnap.safSourceDocUri != null || current.sourcePath.startsWith("content://")) {
                        val uri = sessionSnap.safSourceDocUri ?: Uri.parse(current.sourcePath)
                        repository.resignPackageUriToSafTree(
                            docUri = uri,
                            displayName = sessionSnap.safSourceName ?: current.summary.fileName,
                            outputTreeUri = targetTreeUri,
                            outputName = outName,
                            targetMode = targetMode,
                            splitFat32 = splitFat32,
                            sourceTreeUri = sessionSnap.safSourceTreeUri,
                        )
                    } else {
                        repository.resignPackageFileToSafTree(
                            sourceFile = File(current.sourcePath),
                            outputTreeUri = targetTreeUri,
                            outputName = outName,
                            targetMode = targetMode,
                            splitFat32 = splitFat32,
                        )
                    }
                }
                _session.update { it.copy(lastConvertResult = res) }
                val msg = str(R.string.pkg_msg_converted, res.outputLabels.joinToString(", ").ifBlank { outName })
                _events.tryEmit(PkgStudioEvent.ShowPush(current.summary.title, msg))
            } catch (ce: CancellationException) {
                throw ce
            } catch (t: Throwable) {
                emitError(t)
            }
        }
    }

    fun resignSafSourceToSaf(
        targetTreeUri: Uri,
        targetMode: PkgOutputMode,
        splitFat32: Boolean = false,
    ) {
        val snap = _session.value
        val uri = snap.convertSourceSafUri ?: return
        val name = snap.convertSourceSafName ?: "package.pkg"
        val stem = sanitizeName(stripSplitOrPkgSuffix(name), "pkg")
        val suffix = if (targetMode == PkgOutputMode.FINALIZED_HAN) "_han" else "_std"
        val outName = "$stem$suffix.pkg"
        scope.launch {
            try {
                val res = runManagedCoordinatorTask {
                    repository.resignPackageUriToSafTree(
                        docUri = uri,
                        displayName = name,
                        outputTreeUri = targetTreeUri,
                        outputName = outName,
                        targetMode = targetMode,
                        splitFat32 = splitFat32,
                        sourceTreeUri = snap.convertSourceSafTreeUri,
                    )
                }
                _session.update { it.copy(lastConvertResult = res) }
                val msg = str(R.string.pkg_msg_converted, res.outputLabels.joinToString(", ").ifBlank { outName })
                _events.tryEmit(PkgStudioEvent.ShowPush(name, msg))
            } catch (ce: CancellationException) {
                throw ce
            } catch (t: Throwable) {
                emitError(t)
            }
        }
    }

    fun executeBatchConvertOrVerify(verifyOnly: Boolean, targetMode: PkgOutputMode) {
        val snap = _session.value
        val srcDir = snap.convertBatchSourceDir ?: return
        val outDir = snap.convertBatchOutputDir ?: defaultSubdir(PkgStudioSubdir.PACKAGES)
        scope.launch {
            try {
                val report: PkgBatchReport<*> = runManagedCoordinatorTask {
                    if (verifyOnly) {
                        repository.batchVerifyFolder(srcDir)
                    } else {
                        withContext(ioDispatcher) { outDir.mkdirs() }
                        repository.batchResignFolder(srcDir, outDir, targetMode)
                    }
                }
                val summary = BatchSummaryUi(
                    successCount = report.successCount,
                    failureCount = report.failureCount,
                    cancelled = report.cancelled,
                    failureDetails = report.items
                        .filter { it.status == PkgBatchItemStatus.FAILED }
                        .map { item -> "${item.label}: ${item.error?.message ?: str(R.string.state_failed)}" },
                    outputDir = if (verifyOnly) null else outDir,
                )
                _session.update { it.copy(lastBatchSummary = summary) }
                val msg = str(R.string.pkg_msg_batch_done, report.successCount, report.failureCount)
                _events.tryEmit(PkgStudioEvent.ShowPush(srcDir.name, msg))
            } catch (ce: CancellationException) {
                throw ce
            } catch (t: Throwable) {
                emitError(t)
            }
        }
    }

    // ------------------------------------------------------------------ Extrair vários pacotes (Lote)

    fun setBatchUnpackSourceDir(dir: File) {
        _session.update {
            it.copy(
                batchUnpackSourceDir = dir,
                batchUnpackOutputDir = it.batchUnpackOutputDir ?: defaultSubdir(PkgStudioSubdir.EXTRACTED),
            )
        }
    }

    fun setBatchUnpackOutputDir(dir: File) {
        _session.update { it.copy(batchUnpackOutputDir = dir) }
    }

    fun executeBatchUnpack(
        preset: UnpackPreset = UnpackPreset.ALL,
        naming: UnpackFolderNaming = UnpackFolderNaming.PACKAGE_NAME,
        cumulativeIntoSingleFolder: Boolean = false,
    ) {
        val snap = _session.value
        val srcDir = snap.batchUnpackSourceDir ?: return
        val outRoot = snap.batchUnpackOutputDir ?: defaultSubdir(PkgStudioSubdir.EXTRACTED)
        scope.launch {
            var reservedTargetOut: File? = null
            try {
                val targetOut = if (cumulativeIntoSingleFolder) {
                    withContext(ioDispatcher) { reserveUniqueDir(outRoot, "${srcDir.name}_merged") }.also {
                        reservedTargetOut = it
                    }
                } else {
                    withContext(ioDispatcher) { outRoot.apply { mkdirs() } }
                }
                val report = runManagedCoordinatorTask {
                    repository.batchUnpackFolder(
                        dir = srcDir,
                        outputDir = targetOut,
                        preset = preset,
                        naming = naming,
                        cumulativeIntoSingleFolder = cumulativeIntoSingleFolder,
                    )
                }
                val summary = BatchSummaryUi(
                    successCount = report.successCount,
                    failureCount = report.failureCount,
                    cancelled = report.cancelled,
                    failureDetails = report.items
                        .filter { it.status == PkgBatchItemStatus.FAILED }
                        .map { "${it.label}: ${it.error?.message ?: str(R.string.state_failed)}" },
                    outputDir = targetOut,
                )
                _session.update { it.copy(lastBatchUnpackSummary = summary) }
                _events.tryEmit(
                    PkgStudioEvent.ShowPush(srcDir.name, str(R.string.pkg_msg_batch_done, report.successCount, report.failureCount)),
                )
            } catch (ce: CancellationException) {
                throw ce
            } catch (t: Throwable) {
                emitError(t)
            } finally {
                reservedTargetOut?.let(::releaseReservation)
            }
        }
    }

    // ------------------------------------------------------------------ Diff & Patch

    fun startDiffComparison(first: File, second: File) {
        startDiffRefs(
            firstRef = first.absolutePath,
            secondRef = second.absolutePath,
            firstLabel = first.name,
            secondLabel = second.name,
        )
    }

    fun setDiffFirstSelection(ref: String, label: String, treeUri: Uri? = null) {
        diffGeneration.incrementAndGet()
        diffJob?.cancel()
        diffJob = null
        _session.update {
            it.copy(
                diffFirstRef = ref.takeIf { s -> s.isNotBlank() },
                diffFirstLabel = label,
                diffFirstTreeUri = treeUri,
                diffReport = null,
                isComparingDiff = false,
            )
        }
    }

    fun setDiffSecondSelection(ref: String, label: String, treeUri: Uri? = null) {
        diffGeneration.incrementAndGet()
        diffJob?.cancel()
        diffJob = null
        _session.update {
            it.copy(
                diffSecondRef = ref.takeIf { s -> s.isNotBlank() },
                diffSecondLabel = label,
                diffSecondTreeUri = treeUri,
                diffReport = null,
                isComparingDiff = false,
            )
        }
    }

    fun startDiffRefs(
        firstRef: String,
        secondRef: String,
        firstLabel: String,
        secondLabel: String,
        firstTreeUri: Uri? = null,
        secondTreeUri: Uri? = null,
    ) {
        val myGen = diffGeneration.incrementAndGet()
        diffJob?.cancel()
        diffJob = null
        if (firstRef.isBlank() || secondRef.isBlank()) {
            _session.update {
                it.copy(
                    diffFirstRef = firstRef.takeIf { s -> s.isNotBlank() },
                    diffSecondRef = secondRef.takeIf { s -> s.isNotBlank() },
                    diffFirstLabel = firstLabel,
                    diffSecondLabel = secondLabel,
                    diffFirstTreeUri = if (firstRef.isNotBlank()) firstTreeUri else null,
                    diffSecondTreeUri = if (secondRef.isNotBlank()) secondTreeUri else null,
                    diffReport = null,
                    isComparingDiff = false,
                )
            }
            return
        }
        _session.update {
            it.copy(
                diffFirstRef = firstRef,
                diffSecondRef = secondRef,
                diffFirstLabel = firstLabel,
                diffSecondLabel = secondLabel,
                diffFirstTreeUri = firstTreeUri,
                diffSecondTreeUri = secondTreeUri,
                diffReport = null,
                isComparingDiff = true,
            )
        }
        diffJob = scope.launch {
            try {
                val report = repository.comparePackageRefs(firstRef, secondRef, firstTreeUri, secondTreeUri)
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
                    _session.update { it.copy(diffReport = null, isComparingDiff = false) }
                    emitError(t)
                }
            }
        }
    }

    fun cancelOrClearDiff() {
        diffGeneration.incrementAndGet()
        diffJob?.cancel()
        diffJob = null
        _session.update {
            it.copy(
                diffFirstRef = null,
                diffSecondRef = null,
                diffFirstLabel = "",
                diffSecondLabel = "",
                diffFirstTreeUri = null,
                diffSecondTreeUri = null,
                diffReport = null,
                isComparingDiff = false,
            )
        }
    }

    fun setPatchSourceFile(file: File) {
        _session.update {
            it.copy(
                patchSourceFile = file,
                patchDraft = PatchDraft(source = file),
                lastPatchResult = null,
            )
        }
    }

    fun openPatchWithFile(sourcePkg: File, fileToInject: File) {
        val suggested = suggestPatchTargetPath(fileToInject)
        _session.update {
            it.copy(
                activeTab = PkgStudioTab.MODIFY,
                activeModifyTool = PkgModifyTool.PATCH,
                patchSourceFile = sourcePkg,
                patchDraft = PatchDraft(
                    source = sourcePkg,
                    replacement = PkgVirtualEntry.FromFile(suggested, fileToInject),
                ),
            )
        }
        _tabSelectionRequests.tryEmit(PkgStudioTab.MODIFY)
    }

    fun openPatchRemovals(sourcePkg: File, removals: Set<String>) {
        if (removals.isEmpty()) return
        _session.update {
            it.copy(
                activeTab = PkgStudioTab.MODIFY,
                activeModifyTool = PkgModifyTool.PATCH,
                patchSourceFile = sourcePkg,
                patchDraft = PatchDraft(
                    source = sourcePkg,
                    removals = removals,
                ),
            )
        }
        _tabSelectionRequests.tryEmit(PkgStudioTab.MODIFY)
    }

    fun dismissPatchDraft() {
        _session.update { it.copy(patchDraft = null) }
    }

    fun suggestUniquePatchName(source: File): String {
        val dir = defaultSubdir(PkgStudioSubdir.PACKAGES)
        val stem = sanitizeName(stripSplitOrPkgSuffix(source.name), "pkg")
        return uniqueFile(dir, stem, "_edited", ".pkg").name
    }

    fun applyPatch(
        outputFile: File,
        replacements: List<PkgVirtualEntry>,
        removalsOverride: Set<String>? = null,
        clampMinFwVersion: Boolean = false,
    ) {
        val snap = _session.value
        val sourcePkg = snap.patchDraft?.source ?: snap.patchSourceFile ?: return
        val removals = removalsOverride ?: snap.patchDraft?.removals.orEmpty()
        scope.launch {
            var reservedOut: File? = null
            try {
                val safeOut = withContext(ioDispatcher) {
                    val parent = outputFile.absoluteFile.parentFile ?: ensureSubdir(PkgStudioSubdir.PACKAGES)
                    parent.mkdirs()
                    reserveUniqueFile(parent, sanitizeName(stripSplitOrPkgSuffix(outputFile.name), "patched"), "", ".pkg")
                }
                reservedOut = safeOut
                val allReplacements = replacements.toMutableList()
                if (clampMinFwVersion) {
                    val ins = withContext(ioDispatcher) { repository.inspectPackage(sourcePkg) }
                    val curSfo = ins.sfo
                    if (curSfo != null) {
                        val clamped = SfoPatchTransforms.clampMinSystemVersion(curSfo, "03.4000")
                        if (allReplacements.none { it.path.equals("PARAM.SFO", true) }) {
                            allReplacements += PkgVirtualEntry.FromBytes("PARAM.SFO", SfoWriter.write(clamped))
                        }
                    }
                }
                val res = runManagedCoordinatorTask {
                    repository.patchPackage(
                        sourceFile = sourcePkg,
                        outputFile = safeOut,
                        replacements = allReplacements,
                        removals = removals,
                    )
                }
                _session.update { it.copy(lastPatchResult = res, patchDraft = null) }
                val out = res.outputFiles.firstOrNull() ?: safeOut
                _events.tryEmit(PkgStudioEvent.ShowPush(sourcePkg.name, str(R.string.pkg_msg_patched, out.name), inspectFile = out))
            } catch (ce: CancellationException) {
                throw ce
            } catch (t: Throwable) {
                emitError(t)
            } finally {
                reservedOut?.let(::releaseReservation)
            }
        }
    }

    // ------------------------------------------------------------------ Aba 2: Criar PKG

    fun loadPackerSourceFolder(dir: File) {
        scope.launch {
            try {
                repository.loadFolderDraft(dir)
            } catch (ce: CancellationException) {
                throw ce
            } catch (t: Throwable) {
                emitError(t)
            }
        }
    }

    fun setPackerOutputDir(dir: File) {
        _session.update { it.copy(packerPickedOutputDir = dir.absolutePath) }
    }

    fun setPackerSafTree(uri: Uri, label: String) {
        _session.update { it.copy(packerSafTreeUri = uri, packerSafTreeLabel = label) }
    }

    fun clearPackerSafTree() {
        _session.update { it.copy(packerSafTreeUri = null, packerSafTreeLabel = null) }
    }

    fun addAtomicSourceFile(file: File) {
        _session.update { snap ->
            if (snap.atomicSourceFiles.any { it.absolutePath == file.absolutePath }) snap
            else snap.copy(atomicSourceFiles = snap.atomicSourceFiles + file)
        }
    }

    fun clearAtomicSourceFiles() {
        _session.update { it.copy(atomicSourceFiles = emptyList()) }
    }

    suspend fun previewPack(
        draft: PkgFolderDraft,
        profile: PkgPackProfile,
        mode: PkgOutputMode,
        outputDir: String,
        splitFat32: Boolean,
    ) = repository.previewPack(draft, profile, mode, outputDir, splitFat32)

    fun startPackLocal(sourceDir: File, requestedOutputFile: File, request: PkgPackRequest) {
        scope.launch {
            var finalOut: File? = null
            try {
                val parentDir = withContext(ioDispatcher) {
                    val parent = requestedOutputFile.absoluteFile.parentFile ?: ensureSubdir(PkgStudioSubdir.PACKAGES)
                    parent.mkdirs()
                    val canonicalSrc = runCatching { sourceDir.canonicalPath }.getOrElse { sourceDir.absolutePath }
                    val canonicalOutParent = runCatching { parent.canonicalPath }.getOrElse { parent.absolutePath }
                    if (canonicalOutParent == canonicalSrc ||
                        canonicalOutParent.startsWith("$canonicalSrc${File.separator}")
                    ) {
                        throw IOException(str(R.string.pkg_err_output_inside_source))
                    }
                    parent
                }
                val stem = sanitizeName(stripSplitOrPkgSuffix(requestedOutputFile.name), "package")
                finalOut = withContext(ioDispatcher) { reserveUniqueFile(parentDir, stem, "", ".pkg") }

                if (request.multiPkgFat32Parts) {
                    val multi = runManagedCoordinatorTask {
                        withAutoSignedSource(sourceDir, request.autoSignExecutables) { overrides ->
                            repository.packMultiPartFolder(sourceDir, finalOut, request.copy(fileOverrides = overrides))
                        }
                    }
                    _session.update {
                        it.copy(
                            lastPackResult = multi.parts.firstOrNull(),
                            lastMultiPackResult = multi,
                        )
                    }
                    val mainOut = multi.outputFiles.firstOrNull() ?: finalOut
                    _events.tryEmit(PkgStudioEvent.ShowPush(sourceDir.name, str(R.string.pkg_msg_built, mainOut.name), inspectFile = mainOut))
                } else {
                    val res = runManagedCoordinatorTask {
                        withAutoSignedSource(sourceDir, request.autoSignExecutables) { overrides ->
                            repository.packFolder(sourceDir, finalOut, request.copy(fileOverrides = overrides))
                        }
                    }
                    _session.update { it.copy(lastPackResult = res, lastMultiPackResult = null) }
                    val mainOut = res.outputFiles.firstOrNull() ?: finalOut
                    _events.tryEmit(PkgStudioEvent.ShowPush(sourceDir.name, str(R.string.pkg_msg_built, mainOut.name), inspectFile = mainOut))
                }
            } catch (ce: CancellationException) {
                throw ce
            } catch (t: Throwable) {
                emitError(t)
            } finally {
                finalOut?.let(::releaseReservation)
            }
        }
    }

    fun startPackAtomicFiles(
        files: List<File>,
        requestedOutputFile: File,
        kind: AtomicPackageKind,
        finalized: Boolean,
        userId: String = "00000001",
    ) {
        scope.launch {
            var finalOut: File? = null
            try {
                finalOut = withContext(ioDispatcher) {
                    val parent = requestedOutputFile.absoluteFile.parentFile ?: ensureSubdir(PkgStudioSubdir.PACKAGES)
                    parent.mkdirs()
                    val stem = sanitizeName(stripSplitOrPkgSuffix(requestedOutputFile.name), "package")
                    reserveUniqueFile(parent, stem, "", ".pkg")
                }
                val res = runManagedCoordinatorTask {
                    repository.packAtomicEdatOrLicense(files, finalOut, kind, finalized, userId)
                }
                _session.update { it.copy(lastPackResult = res, lastMultiPackResult = null) }
                val mainOut = res.outputFiles.firstOrNull() ?: finalOut
                _events.tryEmit(PkgStudioEvent.ShowPush(mainOut.name, str(R.string.pkg_msg_built, mainOut.name), inspectFile = mainOut))
            } catch (ce: CancellationException) {
                throw ce
            } catch (t: Throwable) {
                emitError(t)
            } finally {
                finalOut?.let(::releaseReservation)
            }
        }
    }

    fun startPackToSaf(sourceDir: File, fileName: String, request: PkgPackRequest) {
        val treeUri = _session.value.packerSafTreeUri ?: return
        scope.launch {
            try {
                val res = runManagedCoordinatorTask {
                    withAutoSignedSource(sourceDir, request.autoSignExecutables) { overrides ->
                        repository.packFolderToSafTree(sourceDir, treeUri, fileName, request.copy(fileOverrides = overrides))
                    }
                }
                _session.update { it.copy(lastPackResult = res, lastMultiPackResult = null) }
                val label = res.outputLabels.joinToString(", ").ifBlank { fileName }
                _events.tryEmit(PkgStudioEvent.ShowPush(sourceDir.name, str(R.string.pkg_msg_built, label)))
            } catch (ce: CancellationException) {
                throw ce
            } catch (t: Throwable) {
                emitError(t)
            }
        }
    }

    // ------------------------------------------------------------------ Assinar e criptografar (chaves do usuário)

    fun setSignCryptoInputFile(file: File) {
        _session.update { it.copy(signCryptoInputFile = file, lastSignCryptoOutput = null, lastSignCryptoSummary = null) }
    }

    fun runSelfCrypto(action: SelfCryptoAction) {
        val input = _session.value.signCryptoInputFile ?: return
        val vault = userKeyVault ?: return
        scope.launch {
            var outFile: File? = null
            try {
                val outDir = withContext(ioDispatcher) { ensureSubdir(PkgStudioSubdir.PACKAGES) }
                val suffix = when (action) {
                    SelfCryptoAction.SIGN_ELF -> "_signed"
                    SelfCryptoAction.DECRYPT_SELF -> "_dec"
                    SelfCryptoAction.RESIGN_SELF -> "_resigned"
                }
                val ext = if (action == SelfCryptoAction.DECRYPT_SELF) ".elf" else ".bin"
                val stem = sanitizeName(input.nameWithoutExtension, "exec")
                outFile = withContext(ioDispatcher) { reserveUniqueFile(outDir, stem, suffix, ext) }
                val title = when (action) {
                    SelfCryptoAction.SIGN_ELF -> str(R.string.sign_crypto_sign_self)
                    SelfCryptoAction.DECRYPT_SELF -> str(R.string.sign_crypto_decrypt_self)
                    SelfCryptoAction.RESIGN_SELF -> str(R.string.sign_crypto_resign_self)
                }
                val res = runManagedCoordinatorTask {
                    repository.runUserCryptoTask(title, input.name, outFile.absolutePath) { listener, token ->
                        val keySet = vault.load() ?: throw IllegalStateException(str(R.string.sign_crypto_missing_title))
                        try {
                            val engine = SelfSignerEngine(governor = repository.configuredGovernor())
                            when (action) {
                                SelfCryptoAction.SIGN_ELF -> engine.signElfToSelf(input, outFile, keySet, listener = listener, cancellation = token)
                                SelfCryptoAction.DECRYPT_SELF -> engine.decryptSelfToElf(input, outFile, keySet, listener = listener, cancellation = token)
                                SelfCryptoAction.RESIGN_SELF -> engine.resignSelf(input, outFile, keySet, listener = listener, cancellation = token)
                            }
                        } finally {
                            keySet.clear()
                        }
                    }
                }
                val summary = "${res.outputFile.name} · ${res.payloadSize} B"
                _session.update { it.copy(lastSignCryptoOutput = res.outputFile, lastSignCryptoSummary = summary) }
                _events.tryEmit(PkgStudioEvent.ShowPush(title, summary))
            } catch (ce: CancellationException) {
                throw ce
            } catch (t: Throwable) {
                emitError(t)
            } finally {
                outFile?.let(::releaseReservation)
            }
        }
    }

    fun runEdatCrypto(encrypt: Boolean, contentId: String, version: Int, isSdat: Boolean) {
        val input = _session.value.signCryptoInputFile ?: return
        val vault = userKeyVault ?: return
        scope.launch {
            var outFile: File? = null
            try {
                val outDir = withContext(ioDispatcher) { ensureSubdir(PkgStudioSubdir.LICENSES) }
                val stem = sanitizeName(input.nameWithoutExtension, "content")
                val ext = when {
                    !encrypt -> ".bin"
                    isSdat -> ".sdat"
                    else -> ".edat"
                }
                outFile = withContext(ioDispatcher) { reserveUniqueFile(outDir, stem, if (encrypt) "" else "_dec", ext) }
                val title = str(if (encrypt) R.string.sign_crypto_encrypt_edat else R.string.sign_crypto_decrypt_edat)
                val res = runManagedCoordinatorTask {
                    repository.runUserCryptoTask(title, input.name, outFile.absolutePath) { listener, token ->
                        val keySet = vault.load() ?: throw IllegalStateException(str(R.string.sign_crypto_missing_title))
                        try {
                            val engine = EdatCryptoEngine(governor = repository.configuredGovernor())
                            if (encrypt) {
                                engine.encrypt(
                                    inputFile = input,
                                    outputFile = outFile,
                                    keySet = keySet,
                                    options = EdatEncryptOptions(contentId = contentId, version = version, isSdat = isSdat),
                                    listener = listener,
                                    cancellation = token,
                                )
                            } else {
                                engine.decrypt(input, outFile, keySet, listener = listener, cancellation = token)
                            }
                        } finally {
                            keySet.clear()
                        }
                    }
                }
                val summary = str(R.string.sign_crypto_edat_summary, res.outputFile.name, res.blockCount)
                _session.update { it.copy(lastSignCryptoOutput = res.outputFile, lastSignCryptoSummary = summary) }
                _events.tryEmit(PkgStudioEvent.ShowPush(title, summary))
            } catch (ce: CancellationException) {
                throw ce
            } catch (t: Throwable) {
                emitError(t)
            } finally {
                outFile?.let(::releaseReservation)
            }
        }
    }

    fun runCreateC00Edat(contentId: String) {
        val vault = userKeyVault ?: return
        scope.launch {
            var outFile: File? = null
            try {
                val outDir = withContext(ioDispatcher) { ensureSubdir(PkgStudioSubdir.LICENSES) }
                outFile = withContext(ioDispatcher) { reserveUniqueFile(outDir, "C00", "", ".EDAT") }
                val title = str(R.string.sign_crypto_create_c00)
                val res = runManagedCoordinatorTask {
                    repository.runUserCryptoTask(title, contentId, outFile.absolutePath) { listener, token ->
                        val keySet = vault.load() ?: throw IllegalStateException(str(R.string.sign_crypto_missing_title))
                        try {
                            EdatCryptoEngine(governor = repository.configuredGovernor()).createC00Edat(
                                contentId = contentId,
                                outputFile = outFile,
                                keySet = keySet,
                                listener = listener,
                                cancellation = token,
                            )
                        } finally {
                            keySet.clear()
                        }
                    }
                }
                val summary = "${res.outputFile.name} · ${res.contentId}"
                _session.update { it.copy(lastSignCryptoOutput = res.outputFile, lastSignCryptoSummary = summary) }
                _events.tryEmit(PkgStudioEvent.ShowPush(title, summary))
            } catch (ce: CancellationException) {
                throw ce
            } catch (t: Throwable) {
                emitError(t)
            } finally {
                outFile?.let(::releaseReservation)
            }
        }
    }

    private suspend fun <T> withAutoSignedSource(
        sourceDir: File,
        autoSign: Boolean,
        block: suspend (Map<String, File>) -> T,
    ): T {
        if (!autoSign) return block(emptyMap())
        val vault = userKeyVault ?: throw IllegalStateException(str(R.string.sign_crypto_missing_title))
        val keySet = withContext(ioDispatcher) { vault.load() }
            ?: throw IllegalStateException(str(R.string.sign_crypto_missing_title))
        var stagedDir: File? = null
        return try {
            if (keySet.findSelfSigningKey() == null) {
                throw IllegalStateException(str(R.string.packer_auto_sign_missing_keys))
            }
            val currentCtx = coroutineContext
            val cancellation = object : dev.celldroid.core.service.CancellationToken {
                override val isCancelled: Boolean
                    get() = currentCtx[Job]?.isActive == false

                override fun throwIfCancelled() {
                    if (isCancelled) throw TaskCancelledException()
                }
            }
            val overrides = withContext(ioDispatcher) {
                if (Files.isSymbolicLink(sourceDir.toPath())) {
                    throw IOException(str(R.string.pkg_err_autosign_symlink, sourceDir.name))
                }
                val baseCache = context?.cacheDir ?: File(System.getProperty("java.io.tmpdir") ?: ".")
                cleanupStaleAutoSignDirs(baseCache)
                val signer = SelfSignerEngine(governor = repository.configuredGovernor())
                val signedOverrides = LinkedHashMap<String, File>()

                fun walk(dir: File, relPrefix: String) {
                    currentCtx.ensureActive()
                    val children = dir.listFiles()?.sortedBy { it.name } ?: return
                    for (srcEntry in children) {
                        currentCtx.ensureActive()
                        if (Files.isSymbolicLink(srcEntry.toPath())) {
                            throw IOException(str(R.string.pkg_err_autosign_symlink, srcEntry.name))
                        }
                        val rel = if (relPrefix.isEmpty()) srcEntry.name else "$relPrefix/${srcEntry.name}"
                        if (srcEntry.isDirectory) {
                            walk(srcEntry, rel)
                        } else if (
                            srcEntry.isFile &&
                            srcEntry.length() >= 0x40L &&
                            srcEntry.extension.lowercase() in AUTO_SIGN_EXTENSIONS &&
                            hasElfMagic(srcEntry)
                        ) {
                            val tmpRoot = stagedDir ?: File(baseCache, "autosign_${System.nanoTime()}").also { created ->
                                stagedDir = created
                                activeAutoSignDirs.add(created.absoluteFile)
                                created.mkdirs()
                            }
                            val signedOut = File(tmpRoot, rel)
                            signedOut.parentFile?.mkdirs()
                            signer.signElfToSelf(
                                inputElf = srcEntry,
                                outputSelf = signedOut,
                                keySet = keySet,
                                cancellation = cancellation,
                            )
                            signedOverrides[rel] = signedOut
                        }
                    }
                }

                walk(sourceDir, "")
                signedOverrides
            }
            block(overrides)
        } finally {
            keySet.clear()
            stagedDir?.let { dir ->
                activeAutoSignDirs.remove(dir.absoluteFile)
                runCatching { dir.deleteRecursively() }
            }
        }
    }

    private fun cleanupStaleAutoSignDirs(baseCache: File) {
        val cutoff = System.currentTimeMillis() - 60L * 60L * 1000L
        baseCache.listFiles()?.forEach { child ->
            if (
                child.isDirectory &&
                child.name.startsWith("autosign_") &&
                child.absoluteFile !in activeAutoSignDirs &&
                child.lastModified() < cutoff
            ) {
                runCatching { child.deleteRecursively() }
            }
        }
    }

    private fun hasElfMagic(file: File): Boolean = runCatching {
        file.inputStream().use { fis ->
            val buf = ByteArray(4)
            if (fis.read(buf) != 4) return false
            val magic = ((buf[0].toInt() and 0xFF) shl 24) or
                ((buf[1].toInt() and 0xFF) shl 16) or
                ((buf[2].toInt() and 0xFF) shl 8) or
                (buf[3].toInt() and 0xFF)
            magic == FselfBuilder.ELF_MAGIC
        }
    }.getOrDefault(false)

    // ------------------------------------------------------------------ Mesclar (Merger)

    fun addMergePackage(file: File): Boolean {
        var added = false
        _session.update { snap ->
            if (snap.mergeSourcePackages.any { it.absolutePath == file.absolutePath }) {
                snap
            } else {
                added = true
                snap.copy(mergeSourcePackages = snap.mergeSourcePackages + file)
            }
        }
        if (!added) {
            _events.tryEmit(PkgStudioEvent.ShowSnackbar(str(R.string.merge_already_added)))
        }
        return added
    }

    fun removeMergePackage(index: Int) {
        _session.update { snap ->
            if (index !in snap.mergeSourcePackages.indices) snap
            else snap.copy(mergeSourcePackages = snap.mergeSourcePackages.filterIndexed { i, _ -> i != index })
        }
    }

    fun moveMergePackageUp(index: Int) {
        _session.update { snap ->
            if (index !in 1 until snap.mergeSourcePackages.size) return@update snap
            val list = snap.mergeSourcePackages.toMutableList()
            val moved = list.removeAt(index)
            list.add(index - 1, moved)
            snap.copy(mergeSourcePackages = list)
        }
    }

    fun moveMergePackageDown(index: Int) {
        _session.update { snap ->
            if (index !in 0 until snap.mergeSourcePackages.size - 1) return@update snap
            val list = snap.mergeSourcePackages.toMutableList()
            val moved = list.removeAt(index)
            list.add(index + 1, moved)
            snap.copy(mergeSourcePackages = list)
        }
    }

    fun setMergeOutputDir(dir: File) {
        _session.update {
            it.copy(
                mergePickedOutputDir = dir.absolutePath,
                mergeSafOutputTreeUri = null,
                mergeSafOutputTreeLabel = null,
            )
        }
    }

    fun setMergeSafOutputTree(uri: Uri, label: String) {
        _session.update { it.copy(mergeSafOutputTreeUri = uri, mergeSafOutputTreeLabel = label) }
    }

    fun clearMergeSafOutputTree() {
        _session.update { it.copy(mergeSafOutputTreeUri = null, mergeSafOutputTreeLabel = null) }
    }

    suspend fun planMerge(packages: List<File>, options: MergeOptions): PkgMergePlan =
        repository.planMergePackages(packages, options)

    fun startMerge(packages: List<File>, destination: File, options: MergeOptions) {
        if (_session.value.isMerging) return
        val safTree = _session.value.mergeSafOutputTreeUri
        _session.update { it.copy(isMerging = true, mergeError = null) }
        scope.launch {
            try {
                if (safTree != null) {
                    val result = runManagedCoordinatorTask {
                        repository.mergePackagesToSafTree(packages, safTree, destination.name, options)
                    }
                    _session.update { it.copy(lastMergeResult = result, mergeError = null) }
                    val label = result.outputLabels.joinToString(", ").ifBlank { destination.name }
                    _events.tryEmit(PkgStudioEvent.ShowPush(str(R.string.pkg_tab_merge), str(R.string.pkg_msg_merged, label)))
                } else {
                    executeMerge(packages, destination, options)
                }
            } catch (ce: CancellationException) {
                throw ce
            } catch (_: TaskCancelledException) {
                _events.tryEmit(PkgStudioEvent.ShowSnackbar(str(R.string.pkg_msg_cancelled)))
            } catch (t: Throwable) {
                val msg = t.message?.takeIf { it.isNotBlank() } ?: t::class.java.simpleName
                _session.update { it.copy(mergeError = msg) }
                _events.tryEmit(PkgStudioEvent.ShowSnackbar(msg))
            } finally {
                _session.update { it.copy(isMerging = false) }
            }
        }
    }

    suspend fun executeMerge(packages: List<File>, destination: File, options: MergeOptions): PkgMergeResult {
        val finalDest = withContext(ioDispatcher) {
            val dir = destination.absoluteFile.parentFile ?: ensureSubdir(PkgStudioSubdir.PACKAGES)
            dir.mkdirs()
            val stem = sanitizeName(stripSplitOrPkgSuffix(destination.name), "merged")
            reserveUniqueFile(dir, stem, "", ".pkg")
        }
        return try {
            val result = runManagedCoordinatorTask { repository.mergePackages(packages, finalDest, options) }
            _session.update { it.copy(lastMergeResult = result, mergeError = null) }
            val mainOut = result.outputFiles.firstOrNull() ?: finalDest
            _events.tryEmit(PkgStudioEvent.ShowPush(str(R.string.pkg_tab_merge), str(R.string.pkg_msg_merged, mainOut.name), inspectFile = mainOut))
            result
        } finally {
            releaseReservation(finalDest)
        }
    }

    // ------------------------------------------------------------------ PARAM.SFO

    fun openSfoFromPackerFolder(sfoFile: File) {
        openModifyTool(PkgModifyTool.SFO_EDITOR)
        if (sfoFile.isFile) {
            loadSfoFile(sfoFile)
        } else {
            val folderName = sfoFile.parentFile?.name ?: "HOMEBREW"
            val titleId = sanitizeTitleId(folderName)
            scope.launch {
                try {
                    sfoFile.parentFile?.mkdirs()
                    repository.createSfoFromPreset(
                        kind = SfoPresetKind.HOMEBREW_APP,
                        title = folderName,
                        titleId = titleId,
                        destinationFile = sfoFile,
                    )
                    val parentDir = sfoFile.parentFile
                    if (parentDir != null && repository.folderDraft.value?.sourceDir == parentDir) {
                        runCatching { repository.loadFolderDraft(parentDir) }
                    }
                    _session.update { it.copy(sfoSavedNotice = null, sfoReportNotice = null) }
                } catch (ce: CancellationException) {
                    throw ce
                } catch (t: Throwable) {
                    emitError(t)
                }
            }
        }
    }

    fun loadSfoFile(file: File) {
        scope.launch {
            try {
                repository.loadSfo(file)
                _session.update { it.copy(sfoSavedNotice = null, sfoReportNotice = null) }
            } catch (ce: CancellationException) {
                throw ce
            } catch (t: Throwable) {
                emitError(t)
            }
        }
    }

    fun openSafSfoDocument(uri: Uri, displayName: String) {
        openModifyTool(PkgModifyTool.SFO_EDITOR)
        scope.launch {
            try {
                repository.loadSfoFromUri(uri, displayName)
                _session.update { it.copy(sfoSavedNotice = null, sfoReportNotice = null) }
            } catch (ce: CancellationException) {
                throw ce
            } catch (t: Throwable) {
                emitError(t)
            }
        }
    }

    fun importSafSfoXml(uri: Uri, displayName: String) {
        openModifyTool(PkgModifyTool.SFO_EDITOR)
        scope.launch {
            try {
                repository.importSfoXmlFromUri(uri, displayName)
                _session.update { it.copy(sfoSavedNotice = null, sfoReportNotice = null) }
            } catch (ce: CancellationException) {
                throw ce
            } catch (t: Throwable) {
                emitError(t)
            }
        }
    }

    fun importSfoXml(file: File) {
        scope.launch {
            try {
                repository.importSfoXml(file)
                _session.update { it.copy(sfoSavedNotice = null, sfoReportNotice = null) }
            } catch (ce: CancellationException) {
                throw ce
            } catch (t: Throwable) {
                emitError(t)
            }
        }
    }

    fun exportSfoXml(sfoFile: File, fields: List<SfoFieldUi>) {
        val current = repository.sfoEditor.value ?: return
        scope.launch {
            var outFile: File? = null
            try {
                val updatedDoc = RealPkgWorkspaceRepository.applySfoFields(current.document, fields)
                outFile = withContext(ioDispatcher) {
                    val sfoDir = ensureSubdir(PkgStudioSubdir.SFO)
                    val titleId = updatedDoc.titleId?.takeIf { it.isNotBlank() }
                        ?: sanitizeName(sfoFile.nameWithoutExtension, "PARAM")
                    reserveUniqueFile(sfoDir, titleId, "_sfo", ".xml")
                }
                val exported = repository.exportSfoXml(updatedDoc, outFile)
                val msg = str(R.string.pkg_msg_sfo_xml_exported, exported.absolutePath)
                _session.update { it.copy(sfoSavedNotice = msg) }
                _events.tryEmit(PkgStudioEvent.ShowSnackbar(msg))
            } catch (ce: CancellationException) {
                throw ce
            } catch (t: Throwable) {
                emitError(t)
            } finally {
                outFile?.let(::releaseReservation)
            }
        }
    }

    fun exportSfoReadableReport(fields: List<SfoFieldUi>) {
        val current = repository.sfoEditor.value ?: return
        scope.launch {
            var outFile: File? = null
            try {
                val updatedDoc = RealPkgWorkspaceRepository.applySfoFields(current.document, fields)
                val text = SfoFormatter.toReadableReport(updatedDoc)
                outFile = withContext(ioDispatcher) {
                    val sfoDir = ensureSubdir(PkgStudioSubdir.SFO)
                    val titleId = updatedDoc.titleId?.takeIf { it.isNotBlank() } ?: "PARAM"
                    reserveUniqueFile(sfoDir, titleId, "_sfo", ".txt")
                }
                withContext(ioDispatcher) { outFile.writeText(text, Charsets.UTF_8) }
                _session.update { it.copy(sfoReportNotice = text, sfoSavedNotice = str(R.string.pkg_msg_sfo_report_saved, outFile.name)) }
            } catch (ce: CancellationException) {
                throw ce
            } catch (t: Throwable) {
                emitError(t)
            } finally {
                outFile?.let(::releaseReservation)
            }
        }
    }

    fun createSfoFromPreset(
        kind: SfoPresetKind,
        title: String,
        titleId: String,
        appVer: String,
        version: String,
        systemVersion: String,
    ) {
        scope.launch {
            try {
                val outFile = withContext(ioDispatcher) {
                    val sfoDir = ensureSubdir(PkgStudioSubdir.SFO)
                    val cleanId = sanitizeTitleId(titleId)
                    uniqueFile(sfoDir, cleanId, "_PARAM", ".SFO")
                }
                repository.createSfoFromPreset(kind, title, titleId, appVer, version, systemVersion, outFile)
                _session.update { it.copy(sfoSavedNotice = null, sfoReportNotice = null) }
            } catch (ce: CancellationException) {
                throw ce
            } catch (t: Throwable) {
                emitError(t)
            }
        }
    }

    fun toggleBackupSfoOnSave(enabled: Boolean) {
        scope.launch {
            runCatching {
                preferencesStore.updatePreferences { it.copy(backupSfoOnSave = enabled) }
            }.onFailure { err ->
                if (err is CancellationException) throw err
                _events.tryEmit(PkgStudioEvent.ShowSnackbar(str(R.string.preferences_save_failed)))
            }
        }
    }

    fun saveSfoChanges(file: File, fields: List<SfoFieldUi>) {
        val current = repository.sfoEditor.value ?: return
        if (_session.value.isSavingSfo) return
        _session.update { it.copy(isSavingSfo = true, sfoSavedNotice = null) }
        scope.launch {
            var reservedPkg: File? = null
            try {
                val updatedDoc = RealPkgWorkspaceRepository.applySfoFields(current.document, fields)
                val pkgSource = current.packageSource
                val safUri = current.safUri
                if (pkgSource != null) {
                    val sfoBytes = SfoWriter.write(updatedDoc)
                    val destPkg = withContext(ioDispatcher) {
                        val packagesDir = ensureSubdir(PkgStudioSubdir.PACKAGES)
                        val stem = sanitizeName(stripSplitOrPkgSuffix(pkgSource.name), "pkg")
                        reserveUniqueFile(packagesDir, stem, "_sfo", ".pkg")
                    }
                    reservedPkg = destPkg
                    val res = runManagedCoordinatorTask {
                        repository.patchPackage(
                            sourceFile = pkgSource,
                            outputFile = destPkg,
                            replacements = listOf(PkgVirtualEntry.FromBytes("PARAM.SFO", sfoBytes)),
                        )
                    }
                    val out = res.outputFiles.firstOrNull() ?: destPkg
                    val msg = str(R.string.pkg_msg_patched, out.name)
                    _session.update { it.copy(sfoSavedNotice = msg) }
                    _events.tryEmit(PkgStudioEvent.ShowPush(pkgSource.name, msg, inspectFile = out))
                } else if (safUri != null) {
                    val (saved, wroteSaf) = repository.saveSfoToUri(safUri, file, updatedDoc)
                    val msg = if (wroteSaf) {
                        str(R.string.pkg_msg_sfo_saved, saved.bytesWritten)
                    } else {
                        "${str(R.string.pkg_msg_sfo_saved, saved.bytesWritten)} (${saved.file.absolutePath})"
                    }
                    _session.update { it.copy(sfoSavedNotice = msg) }
                    _events.tryEmit(PkgStudioEvent.ShowSnackbar(msg))
                } else {
                    withContext(ioDispatcher) {
                        file.absoluteFile.parentFile?.mkdirs()
                    }
                    val saved = repository.saveSfo(file, updatedDoc)
                    val activeDraftDir = repository.folderDraft.value?.sourceDir
                    if (activeDraftDir != null) {
                        val savedCanonical = runCatching { file.canonicalFile.parentFile }.getOrNull()
                        val draftCanonical = runCatching { activeDraftDir.canonicalFile }.getOrNull()
                        if (savedCanonical != null && savedCanonical == draftCanonical) {
                            runCatching { repository.loadFolderDraft(activeDraftDir) }
                        }
                    }
                    val msg = str(R.string.pkg_msg_sfo_saved, saved.bytesWritten)
                    _session.update { it.copy(sfoSavedNotice = msg) }
                    _events.tryEmit(PkgStudioEvent.ShowSnackbar(msg))
                }
            } catch (ce: CancellationException) {
                throw ce
            } catch (t: Throwable) {
                emitError(t)
            } finally {
                reservedPkg?.let(::releaseReservation)
                _session.update { it.copy(isSavingSfo = false) }
            }
        }
    }

    fun dismissSfoNotice() {
        _session.update { it.copy(sfoSavedNotice = null, sfoReportNotice = null) }
    }

    // ------------------------------------------------------------------ Aba 4: Pendrive FAT32

    fun setFat32PickedFile(file: File) {
        _session.update {
            it.copy(
                fat32PickedFilePath = file.absolutePath,
                fat32SafSourceUri = null,
                fat32SafSourceLabel = null,
            )
        }
    }

    fun setFat32PickedOutputDir(dir: File) {
        _session.update {
            it.copy(
                fat32PickedOutputDir = dir.absolutePath,
                fat32SafOutputTreeUri = null,
                fat32SafOutputTreeLabel = null,
            )
        }
    }

    fun setFat32SafSource(uri: Uri, label: String, treeUri: Uri? = null) {
        _session.update {
            it.copy(
                fat32SafSourceUri = uri,
                fat32SafSourceLabel = label,
                fat32SafJoinTreeUri = treeUri ?: it.fat32SafJoinTreeUri,
                fat32SafJoinTreeLabel = if (treeUri != null) label else it.fat32SafJoinTreeLabel,
            )
        }
    }

    fun clearFat32SafSource() {
        _session.update {
            it.copy(
                fat32SafSourceUri = null,
                fat32SafSourceLabel = null,
                fat32SafJoinTreeUri = null,
                fat32SafJoinTreeLabel = null,
            )
        }
    }

    fun setFat32SafJoinTree(uri: Uri, label: String) {
        _session.update { it.copy(fat32SafJoinTreeUri = uri, fat32SafJoinTreeLabel = label) }
    }

    fun setFat32SafOutputTree(uri: Uri, label: String) {
        _session.update { it.copy(fat32SafOutputTreeUri = uri, fat32SafOutputTreeLabel = label) }
    }

    fun clearFat32SafOutputTree() {
        _session.update { it.copy(fat32SafOutputTreeUri = null, fat32SafOutputTreeLabel = null) }
    }

    fun executeFat32Local(
        isSplit: Boolean,
        sourceFile: File,
        outputTarget: File,
        partSizeBytes: Long = PkgCryptoConstants.FAT32_SAFE_SPLIT_SIZE,
        deleteSourceAfter: Boolean = false,
    ) {
        scope.launch {
            var reservedOut: File? = null
            try {
                if (isSplit) {
                    val safeBase = withContext(ioDispatcher) {
                        val parent = outputTarget.absoluteFile.parentFile ?: ensureSubdir(PkgStudioSubdir.FAT32)
                        parent.mkdirs()
                        val ext = outputTarget.extension.takeIf { it.isNotBlank() }?.let { ".$it" } ?: ".pkg"
                        val stem = sanitizeName(stripSplitOrPkgSuffix(outputTarget.name), "split")
                        reserveUniqueFile(parent, stem, "", ext)
                    }
                    reservedOut = safeBase
                    val parts = runManagedCoordinatorTask {
                        repository.splitFat32(sourceFile, safeBase, partSizeBytes, deleteSourceAfter)
                    }
                    _session.update {
                        it.copy(
                            lastFat32SplitParts = parts,
                            lastFat32JoinFile = null,
                            lastFat32SafDescription = null,
                        )
                    }
                    val first = parts.firstOrNull()
                    val msg = str(R.string.pkg_msg_fat_split, parts.size)
                    _events.tryEmit(PkgStudioEvent.ShowPush(sourceFile.name, msg, inspectFile = first))
                } else {
                    val joinedDest = withContext(ioDispatcher) {
                        val dir = outputTarget.absoluteFile.parentFile ?: ensureSubdir(PkgStudioSubdir.FAT32)
                        dir.mkdirs()
                        val ext = outputTarget.extension.takeIf { it.isNotBlank() }?.let { ".$it" } ?: ".pkg"
                        val stem = sanitizeName(outputTarget.nameWithoutExtension, "joined")
                        reserveUniqueFile(dir, stem, "", ext)
                    }
                    reservedOut = joinedDest
                    val joined = runManagedCoordinatorTask { repository.joinFat32(sourceFile, joinedDest) }
                    _session.update {
                        it.copy(
                            lastFat32SplitParts = emptyList(),
                            lastFat32JoinFile = joined,
                            lastFat32SafDescription = null,
                        )
                    }
                    val msg = str(R.string.pkg_msg_fat_joined, joined.name)
                    _events.tryEmit(PkgStudioEvent.ShowPush(joined.name, msg, inspectFile = joined))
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

    fun executeFat32Saf(
        isSplit: Boolean,
        localInput: File?,
        partSizeBytes: Long = PkgCryptoConstants.FAT32_SAFE_SPLIT_SIZE,
    ) {
        val snap = _session.value
        val outTree = snap.fat32SafOutputTreeUri ?: return
        scope.launch {
            try {
                if (isSplit) {
                    val srcUri = snap.fat32SafSourceUri
                    val name = localInput?.name ?: snap.fat32SafSourceLabel ?: "package.pkg"
                    val labels = runManagedCoordinatorTask {
                        repository.splitPkgToSafTree(localInput, srcUri, name, outTree, partSizeBytes)
                    }
                    val desc = labels.joinToString(", ")
                    _session.update {
                        it.copy(
                            lastFat32SplitParts = emptyList(),
                            lastFat32JoinFile = null,
                            lastFat32SafDescription = desc,
                        )
                    }
                    _events.tryEmit(PkgStudioEvent.ShowPush(name, str(R.string.pkg_msg_fat_split, labels.size)))
                } else {
                    val ctx = context ?: throw IOException(str(R.string.pkg_err_saf_context_unavailable))
                    val partTree = snap.fat32SafJoinTreeUri
                        ?: snap.fat32SafSourceUri?.let { SafSourceOpener.sourceTreeUri(ctx, it) }
                        ?: throw IOException(str(R.string.pkg_err_saf_pick_parts_folder))
                    val firstPartName = localInput?.name ?: snap.fat32SafSourceLabel
                        ?: throw IOException(str(R.string.pkg_err_saf_pick_first_part))
                    val outName = stripSplitOrPkgSuffix(firstPartName).let { stem ->
                        if (stem.endsWith(".pkg", ignoreCase = true)) stem else "$stem.pkg"
                    }
                    val desc = runManagedCoordinatorTask {
                        repository.joinSafPkgPartsToTree(
                            partTreeUri = partTree,
                            firstPartName = firstPartName,
                            outputTreeUri = outTree,
                            outputFileName = outName,
                            sourceDocUri = snap.fat32SafSourceUri,
                        )
                    }
                    _session.update {
                        it.copy(
                            lastFat32SplitParts = emptyList(),
                            lastFat32JoinFile = null,
                            lastFat32SafDescription = desc,
                        )
                    }
                    _events.tryEmit(PkgStudioEvent.ShowPush(outName, str(R.string.pkg_msg_fat_joined, desc)))
                }
            } catch (ce: CancellationException) {
                throw ce
            } catch (t: Throwable) {
                emitError(t)
            }
        }
    }

    // ------------------------------------------------------------------ Entrada externa & Tarefas

    fun canHandleExternalExtension(ext: String, fileName: String = ""): Boolean {
        val clean = ext.lowercase()
        return clean == "pkg" ||
            clean == "sfo" ||
            clean == "xml" ||
            StorageAccessManager.isSplitPartName(fileName)
    }

    fun openExternalUri(uri: Uri, displayName: String, resolvedFile: File?) {
        val ext = displayName.substringAfterLast('.', "").lowercase()
        val isPkg = ext == "pkg" || StorageAccessManager.isSplitPartName(displayName)
        if (isPkg) {
            if (resolvedFile != null && resolvedFile.isFile && resolvedFile.canRead()) {
                openLocalPackage(resolvedFile, switchToOpenTab = true)
            } else {
                openSafPackage(uri, displayName)
            }
            return
        }
        if (ext == "sfo" || ext == "xml") {
            openModifyTool(PkgModifyTool.SFO_EDITOR)
            if (resolvedFile != null && resolvedFile.isFile && resolvedFile.canRead()) {
                if (ext == "sfo") loadSfoFile(resolvedFile) else importSfoXml(resolvedFile)
                return
            }
            if (ext == "sfo") {
                openSafSfoDocument(uri, displayName)
            } else {
                importSafSfoXml(uri, displayName)
            }
        }
    }

    fun cancelActiveTask(): Boolean = repository.cancelActiveTask()

    private fun emitError(t: Throwable) {
        if (t is TaskCancelledException || t is CancellationException) {
            _events.tryEmit(PkgStudioEvent.ShowSnackbar(str(R.string.pkg_msg_cancelled)))
            return
        }
        val msg = t.message?.takeIf { it.isNotBlank() } ?: t::class.java.simpleName
        _events.tryEmit(PkgStudioEvent.ShowSnackbar(msg))
    }

    private fun str(@StringRes resId: Int, vararg args: Any): String {
        val ctx = context
        if (ctx != null) return ctx.getString(resId, *args)
        return resId.toString()
    }

    companion object {
        private val AUTO_SIGN_EXTENSIONS = setOf("elf", "bin", "self", "sprx")
        private val activeAutoSignDirs = Collections.synchronizedSet(HashSet<File>())

        internal fun uniqueDir(parent: File, baseName: String): File {
            val clean = sanitizeName(baseName, "extracted")
            val first = File(parent, clean)
            if (!first.exists()) return first
            var idx = 2
            while (true) {
                val next = File(parent, "${clean}_$idx")
                if (!next.exists()) return next
                idx++
            }
        }

        internal fun hasFileOrSplitCollision(parent: File, candidate: File): Boolean {
            if (candidate.exists()) return true
            val entries = parent.list() ?: return false
            val splitPrefix = "${candidate.name}.666"
            val partPrefix = "${candidate.nameWithoutExtension}_part"
            return entries.any { name ->
                (name.startsWith(splitPrefix) && name.length > splitPrefix.length) ||
                    (name.startsWith(partPrefix) && name.length > partPrefix.length + 4 && name.endsWith(".pkg", ignoreCase = true))
            }
        }

        internal fun uniqueFile(parent: File, stem: String, suffix: String, extensionWithDot: String): File {
            val cleanStem = sanitizeName(stem, "output")
            val ext = if (extensionWithDot.startsWith('.')) extensionWithDot else ".$extensionWithDot"
            val first = File(parent, "$cleanStem$suffix$ext")
            if (!hasFileOrSplitCollision(parent, first)) return first
            var idx = 2
            while (true) {
                val next = File(parent, "${cleanStem}${suffix}_$idx$ext")
                if (!hasFileOrSplitCollision(parent, next)) return next
                idx++
            }
        }

        internal fun sanitizeName(raw: String, fallback: String): String =
            ContentIdValidator.sanitizeFileStem(raw, fallback)
                .replace('/', '_')
                .replace('\\', '_')
                .trim('.')
                .ifBlank { fallback }

        private fun sanitizeTitleId(raw: String): String {
            val upper = raw.uppercase().filter { it in 'A'..'Z' || it in '0'..'9' }
            val padded = if (upper.length >= 9) upper.take(9) else upper.padEnd(9, '0')
            return if (padded.take(4).all { it in 'A'..'Z' } && padded.drop(4).all { it in '0'..'9' }) {
                padded
            } else {
                "HOME00001"
            }
        }

        private fun suggestPatchTargetPath(file: File): String = when {
            file.name.equals("ICON0.PNG", ignoreCase = true) -> "ICON0.PNG"
            file.name.equals("PIC1.PNG", ignoreCase = true) -> "PIC1.PNG"
            file.name.equals("PARAM.SFO", ignoreCase = true) -> "PARAM.SFO"
            else -> "USRDIR/${file.name}"
        }
    }
}

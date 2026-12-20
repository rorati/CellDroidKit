package dev.celldroid.backupcenter

import dev.celldroid.api.AuditCheckItem
import dev.celldroid.api.CELLDROID_MODULE_API_VERSION
import dev.celldroid.api.CellModule
import dev.celldroid.api.ConsoleLineItem
import dev.celldroid.api.DiffSlotEntry
import dev.celldroid.api.HostServices
import dev.celldroid.api.ModuleScreenController
import dev.celldroid.api.ModuleScreenSpec
import dev.celldroid.api.ModuleServicesV2
import dev.celldroid.api.PagedModuleController
import dev.celldroid.api.TreeSlotItem
import dev.celldroid.api.UiAction
import dev.celldroid.api.UiBanner
import dev.celldroid.api.UiChipOption
import dev.celldroid.api.UiNode
import dev.celldroid.api.UiSeverity
import java.io.File
import java.time.Instant
import java.time.ZoneOffset
import java.time.format.DateTimeFormatter
import java.util.Locale
import java.util.concurrent.atomic.AtomicBoolean
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch

/** Ponto de entrada do módulo dinâmico Central de Backups (`backup-center`, API v2). */
class BackupCenterCdkModule : CellModule {
    override val id: String = MODULE_ID
    override val apiVersion: Int = CELLDROID_MODULE_API_VERSION

    override fun createScreen(host: HostServices, launchUri: String?): ModuleScreenController =
        BackupCenterController(host = host, launchUri = launchUri)

    companion object {
        const val MODULE_ID: String = "backup-center"
    }
}

/**
 * Controlador paginado (`PagedModuleController`) com 3 abas estáveis renderizadas pelo `HorizontalPager`
 * do host com deslize 1:1 e `beyondViewportPageCount = 2`:
 * 0. Perfis (configuração por categoria, origem/destino local ou SAF, estimativa de espaço e backup)
 * 1. Histórico (snapshots completos/incrementais, verificação criptográfica, retenção e exportação Save Tools)
 * 2. Restaurar (árvore seletiva, comparação obrigatória de diferenças, confirmação e recuperação da versão anterior)
 */
class BackupCenterController(
    private val host: HostServices,
    launchUri: String? = null,
    spaceProvider: AvailableSpaceProvider = DefaultAvailableSpaceProvider,
    clock: () -> Long = { System.currentTimeMillis() },
    ioDispatcher: CoroutineDispatcher = Dispatchers.IO,
) : PagedModuleController {

    private val scope = CoroutineScope(SupervisorJob() + ioDispatcher)
    private val servicesV2: ModuleServicesV2? = host as? ModuleServicesV2
    private val workRoot = File(host.storage.defaultOutputDir, "backup-center")
    internal val engine = BackupCenterEngine(
        workDir = workRoot,
        documents = servicesV2?.documents,
        spaceProvider = spaceProvider,
        clock = clock,
    )

    private val stateLock = Any()

    // ---- Estado de execução e feedback ----
    private var busy: Boolean = false
    private var progressFraction: Float? = null
    private var progressLabel: String = ""
    private var progressDetail: String = ""
    private var activeJob: Job? = null
    private var activeCancelFlag: AtomicBoolean? = null
    private var banner: UiBanner? = null
    private var logs: List<ConsoleLineItem> = emptyList()
    private var currentPageIndex: Int = 0

    // ---- Aba 0: Perfis e backup ----
    private var editingProfileId: String = ""
    private var draftName: String = ""
    private var draftKind: BackupProfileKind = BackupProfileKind.FOLDERS
    private var draftMode: BackupMode = BackupMode.FULL
    private var draftSource: String = ""
    private var draftDestination: String = engine.defaultArchivesDirectory().absolutePath
    private var draftRetentionCount: String = "5"
    private var draftRetentionDays: String = "0"
    private var draftExcludePatterns: String = "*.tmp, *.bak"
    private var autoRetentionOnBackup: Boolean = true
    private var pendingDeleteProfileConfirmId: String? = null
    private var lastSpaceEstimate: SpaceEstimateReport? = null

    // ---- Aba 1: Histórico, verificação e retenção ----
    private var historyFilterMode: String = FILTER_ALL
    private var selectedSnapshotId: String = ""
    private var historyTreeQuery: String = ""
    private var importArchivePath: String = ""
    private var saveToolsExportDest: String = engine.defaultExportsDirectory().absolutePath
    private var lastExportedSaveToolsZip: String? = null
    private var lastVerificationReport: SnapshotVerificationReport? = null
    private var lastRetentionResult: RetentionCleanupResult? = null
    private var pendingDeleteSnapshotConfirmId: String? = null

    // ---- Aba 2: Restauração seletiva, prévia de diferenças e rollback ----
    private var restoreSourceMode: String = RESTORE_SRC_HISTORY
    private var restoreExternalArchivePath: String = ""
    private var restoreTargetPath: String = ""
    private var restoreSelectiveMode: Boolean = false
    private var restoreDeleteExtraneous: Boolean = false
    private var restoreAvailableEntries: List<BackupEntryRecord> = emptyList()
    private var restoreLoadedSourceKey: String = ""
    private var restoreSelectedPaths: Set<String> = emptySet()
    private var restoreTreeQuery: String = ""
    private var restorePreviewPlan: RestorePreviewPlan? = null
    private var pendingRestoreConfirmDigest: String? = null
    private var lastRestoreResult: RestoreExecutionResult? = null
    private var selectedRollbackId: String = ""
    private var rollbackTreeQuery: String = ""
    private var pendingRollbackConfirmId: String? = null

    private val pageFlows: List<MutableStateFlow<ModuleScreenSpec>>

    init {
        hydrateInitialState(launchUri)
        pageFlows = List(PAGE_COUNT) { idx -> MutableStateFlow(renderPageLocked(idx)) }
        scope.launch {
            host.localeTag.collect {
                synchronized(stateLock) {
                    emitAllPagesLocked()
                }
            }
        }
        if (!launchUri.isNullOrBlank()) {
            inspectRestoreSourceEntriesAsync()
        }
    }

    override val pageTitles: List<String>
        get() = listOf(
            t("tab.profiles"),
            t("tab.history"),
            t("tab.restore"),
        )

    /** `state` aponta sempre para a primeira página, conforme contrato da API v2. */
    override val state: StateFlow<ModuleScreenSpec>
        get() = pageFlows[0].asStateFlow()

    override fun page(index: Int): StateFlow<ModuleScreenSpec> =
        pageFlows[index.coerceIn(0, PAGE_COUNT - 1)].asStateFlow()

    override fun onPageSelected(index: Int) {
        synchronized(stateLock) {
            currentPageIndex = index.coerceIn(0, PAGE_COUNT - 1)
            runCatching {
                host.preferences.putString(PREF_LAST_TAB, currentPageIndex.toString())
            }
            if (currentPageIndex == 2 && restoreAvailableEntries.isEmpty() && currentRestoreArchiveKeyLocked().isNotBlank()) {
                inspectRestoreSourceEntriesAsync()
            }
        }
    }

    override fun onDispose() {
        activeCancelFlag?.set(true)
        activeJob?.cancel()
        scope.cancel()
    }

    // ------------------------------------------------------------------ Despacho de ações (IDs globalmente distintos)

    override fun onAction(actionId: String, payload: Map<String, String>) {
        if (!scope.isActive) return
        if (actionId == "task.cancel") {
            requestCancelActiveTask()
            return
        }
        if (actionId == "banner.dismiss") {
            synchronized(stateLock) {
                banner = null
                pendingDeleteProfileConfirmId = null
                pendingDeleteSnapshotConfirmId = null
                pendingRestoreConfirmDigest = null
                pendingRollbackConfirmId = null
                emitAllPagesLocked()
            }
            return
        }

        val shouldLaunchAsync: (suspend (BackupCancellationToken, (Float?, String) -> Unit) -> Unit)? =
            synchronized(stateLock) {
                if (busy) return
                handleImmediateOrBuildTaskLocked(actionId, payload)
            }

        if (shouldLaunchAsync != null) {
            launchManagedTask(actionId, shouldLaunchAsync)
        }
    }

    private fun handleImmediateOrBuildTaskLocked(
        actionId: String,
        payload: Map<String, String>,
    ): (suspend (BackupCancellationToken, (Float?, String) -> Unit) -> Unit)? {
        val rawValue = payload["value"].orEmpty()
        val optionId = payload["optionId"] ?: payload["selected"] ?: rawValue
        val boolChecked = (payload["checked"] ?: rawValue).equals("true", ignoreCase = true)

        when (actionId) {
            // ---------------- Aba 0: Perfis ----------------
            "prof.selectActive" -> {
                val chosen = optionId.trim()
                val found = engine.listProfiles().firstOrNull { it.id == chosen } ?: return null
                engine.selectActiveProfile(found.id)
                loadProfileIntoDraftLocked(found)
                lastSpaceEstimate = null
                pendingDeleteProfileConfirmId = null
                syncSelectionsWithStateLocked()
                emitAllPagesLocked()
                return null
            }
            "prof.newDraft" -> {
                editingProfileId = ""
                draftKind = BackupProfileKind.FOLDERS
                draftName = defaultProfileNameForKindLocked(draftKind)
                draftMode = BackupMode.FULL
                draftSource = ""
                draftDestination = engine.defaultArchivesDirectory().absolutePath
                draftRetentionCount = "5"
                draftRetentionDays = "0"
                draftExcludePatterns = "*.tmp, *.bak"
                lastSpaceEstimate = null
                pendingDeleteProfileConfirmId = null
                banner = null
                emitAllPagesLocked()
                return null
            }
            "prof.fieldName" -> {
                draftName = rawValue
                emitAllPagesLocked()
                return null
            }
            "prof.selectKind" -> {
                val parsed = BackupProfileKind.entries.firstOrNull { it.name == optionId } ?: return null
                val previousDefault = defaultProfileNameForKindLocked(draftKind)
                draftKind = parsed
                if (draftName.isBlank() || draftName == previousDefault) {
                    draftName = defaultProfileNameForKindLocked(parsed)
                }
                lastSpaceEstimate = null
                emitAllPagesLocked()
                return null
            }
            "prof.selectMode" -> {
                val parsed = BackupMode.entries.firstOrNull { it.name == optionId } ?: return null
                draftMode = parsed
                lastSpaceEstimate = null
                emitAllPagesLocked()
                return null
            }
            "prof.fieldSource" -> {
                draftSource = rawValue
                lastSpaceEstimate = null
                emitAllPagesLocked()
                return null
            }
            "prof.fieldDestination" -> {
                draftDestination = rawValue
                lastSpaceEstimate = null
                emitAllPagesLocked()
                return null
            }
            "prof.useDefaultDest" -> {
                draftDestination = engine.defaultArchivesDirectory().absolutePath
                lastSpaceEstimate = null
                emitAllPagesLocked()
                return null
            }
            "prof.fieldRetentionCount" -> {
                draftRetentionCount = rawValue.filter { it.isDigit() }.take(4)
                emitAllPagesLocked()
                return null
            }
            "prof.fieldRetentionDays" -> {
                draftRetentionDays = rawValue.filter { it.isDigit() }.take(4)
                emitAllPagesLocked()
                return null
            }
            "prof.fieldExcludes" -> {
                draftExcludePatterns = rawValue
                lastSpaceEstimate = null
                emitAllPagesLocked()
                return null
            }
            "prof.toggleAutoRetention" -> {
                autoRetentionOnBackup = boolChecked
                runCatching { host.preferences.putBoolean(PREF_AUTO_RETENTION, autoRetentionOnBackup) }
                emitAllPagesLocked()
                return null
            }
            "prof.pickSourceSaf" -> return { _, _ ->
                val picked = pickSafUriOrThrow(directory = true)
                if (picked != null) {
                    synchronized(stateLock) {
                        draftSource = picked
                        lastSpaceEstimate = null
                    }
                }
            }
            "prof.pickDestSaf" -> return { _, _ ->
                val picked = pickSafUriOrThrow(directory = true)
                if (picked != null) {
                    synchronized(stateLock) {
                        draftDestination = picked
                        lastSpaceEstimate = null
                    }
                }
            }
            "prof.save" -> {
                try {
                    val saved = engine.saveProfile(buildDraftProfileLocked())
                    loadProfileIntoDraftLocked(saved)
                    syncSelectionsWithStateLocked()
                    banner = UiBanner(
                        title = t("msg.profileSaved.title"),
                        body = t("msg.profileSaved.body", saved.name),
                        severity = UiSeverity.SUCCESS,
                    )
                    appendLogLocked(UiSeverity.SUCCESS, t("msg.profileSaved.body", saved.name))
                } catch (e: BackupCenterException) {
                    showErrorBannerLocked(e)
                }
                emitAllPagesLocked()
                return null
            }
            "prof.requestDelete" -> {
                val targetId = editingProfileId.takeIf { it.isNotBlank() } ?: engine.activeProfile()?.id
                if (targetId == null) {
                    showErrorBannerLocked(BackupCenterException(BackupErrorCode.INVALID_INPUT))
                } else {
                    val prof = engine.listProfiles().firstOrNull { it.id == targetId }
                    if (prof != null) {
                        pendingDeleteProfileConfirmId = prof.id
                        banner = UiBanner(
                            title = t("prof.confirmDelete.title"),
                            body = t("prof.confirmDelete.body", prof.name),
                            severity = UiSeverity.WARNING,
                            action = UiAction("prof.confirmDelete", t("prof.confirmDelete.action"), destructive = true),
                        )
                    }
                }
                emitAllPagesLocked()
                return null
            }
            "prof.confirmDelete" -> {
                val targetId = pendingDeleteProfileConfirmId ?: return null
                val removedName = engine.listProfiles().firstOrNull { it.id == targetId }?.name.orEmpty()
                engine.deleteProfile(targetId, deleteUnprotectedArchives = false)
                pendingDeleteProfileConfirmId = null
                val next = engine.activeProfile()
                if (next != null) {
                    loadProfileIntoDraftLocked(next)
                } else {
                    editingProfileId = ""
                    draftName = defaultProfileNameForKindLocked(draftKind)
                }
                lastSpaceEstimate = null
                syncSelectionsWithStateLocked()
                banner = UiBanner(
                    title = t("msg.profileDeleted.title"),
                    body = t("msg.profileDeleted.body", removedName),
                    severity = UiSeverity.INFO,
                )
                appendLogLocked(UiSeverity.INFO, t("msg.profileDeleted.body", removedName))
                emitAllPagesLocked()
                return null
            }
            "bak.estimate" -> {
                val draft = try {
                    buildDraftProfileLocked()
                } catch (e: BackupCenterException) {
                    showErrorBannerLocked(e)
                    emitAllPagesLocked()
                    return null
                }
                return { cancel, onProg ->
                    onProg(null, t("bak.estimate"))
                    val report = engine.estimateSpaceForProfile(draft, draft.mode, cancel)
                    synchronized(stateLock) {
                        lastSpaceEstimate = report
                        banner = if (report.hasEnoughSpace) {
                            UiBanner(
                                title = t("msg.estimateReady.title"),
                                body = t(
                                    "msg.estimateReady.body",
                                    report.includedFiles,
                                    formatBytes(report.estimatedArchiveBytes),
                                ),
                                severity = UiSeverity.INFO,
                            )
                        } else {
                            UiBanner(
                                title = t("err.INSUFFICIENT_SPACE.title"),
                                body = t(
                                    "msg.estimateLowSpace.body",
                                    formatBytes(report.requiredBytesWithMargin),
                                    formatBytes(report.availableDestinationBytes),
                                ),
                                severity = UiSeverity.ERROR,
                            )
                        }
                        appendLogLocked(
                            if (report.hasEnoughSpace) UiSeverity.INFO else UiSeverity.WARNING,
                            t("log.estimated", draft.name, report.includedFiles, formatBytes(report.bytesToStore)),
                        )
                    }
                }
            }
            "bak.run", "bak.runForceFull" -> {
                val forceFull = actionId == "bak.runForceFull"
                val savedProfile = try {
                    engine.saveProfile(buildDraftProfileLocked()).also { loadProfileIntoDraftLocked(it) }
                } catch (e: BackupCenterException) {
                    showErrorBannerLocked(e)
                    emitAllPagesLocked()
                    return null
                }
                val applyRet = autoRetentionOnBackup
                return { cancel, onProg ->
                    val modeOverride = if (forceFull) BackupMode.FULL else savedProfile.mode
                    val created = engine.createBackup(
                        profileId = savedProfile.id,
                        modeOverride = modeOverride,
                        applyRetentionAfter = applyRet,
                        progress = BackupProgressListener { frac, detail -> onProg(frac, detail) },
                        cancel = cancel,
                    )
                    val entries = runCatching { engine.listSnapshotEntries(created.snapshotId, cancel) }.getOrDefault(emptyList())
                    synchronized(stateLock) {
                        selectedSnapshotId = created.snapshotId
                        restoreSourceMode = RESTORE_SRC_HISTORY
                        restoreAvailableEntries = entries
                        restoreLoadedSourceKey = created.snapshotId
                        restoreSelectedPaths = entries.mapTo(LinkedHashSet()) { it.relativePath }
                        restorePreviewPlan = null
                        pendingRestoreConfirmDigest = null
                        banner = UiBanner(
                            title = t("msg.backupDone.title"),
                            body = t(
                                "msg.backupDone.body",
                                created.archiveFileName,
                                created.fileCount,
                                formatBytes(created.archiveSizeBytes),
                            ),
                            severity = UiSeverity.SUCCESS,
                        )
                        appendLogLocked(
                            UiSeverity.SUCCESS,
                            t("log.backupCreated", created.snapshotId, modeLabelLocked(created.mode), created.fileCount),
                        )
                    }
                }
            }

            // ---------------- Aba 1: Histórico, verificação, retenção e Save Tools ----------------
            "hist.filterMode" -> {
                historyFilterMode = if (optionId == FILTER_ACTIVE) FILTER_ACTIVE else FILTER_ALL
                syncSelectionsWithStateLocked()
                emitAllPagesLocked()
                return null
            }
            "hist.treeSelect" -> {
                payload["query"]?.let { historyTreeQuery = it }
                val candidate = payload["selected"]?.split(',')?.firstOrNull { it.isNotBlank() }
                    ?: payload["path"]?.takeIf { it.isNotBlank() && it != "*" }
                if (candidate != null && engine.listSnapshots().any { it.snapshotId == candidate }) {
                    if (selectedSnapshotId != candidate) {
                        selectedSnapshotId = candidate
                        pendingDeleteSnapshotConfirmId = null
                        if (restoreSourceMode == RESTORE_SRC_HISTORY) {
                            restorePreviewPlan = null
                            pendingRestoreConfirmDigest = null
                            restoreLoadedSourceKey = ""
                            restoreAvailableEntries = emptyList()
                        }
                    }
                }
                emitAllPagesLocked()
                return null
            }
            "hist.fieldImportPath" -> {
                importArchivePath = rawValue
                emitAllPagesLocked()
                return null
            }
            "hist.pickImportSaf" -> return { cancel, onProg ->
                val picked = pickSafUriOrThrow(directory = false)
                if (picked != null) {
                    onProg(0.2f, picked)
                    val activeProfId = synchronized(stateLock) { engine.activeProfile()?.id }
                    val rec = engine.importArchiveToHistory(
                        archivePathOrUri = picked,
                        assignToProfileId = activeProfId,
                        progress = BackupProgressListener { f, d -> onProg(f, d) },
                        cancel = cancel,
                    )
                    synchronized(stateLock) {
                        importArchivePath = picked
                        selectedSnapshotId = rec.snapshotId
                        banner = UiBanner(
                            title = t("msg.archiveImported.title"),
                            body = t("msg.archiveImported.body", rec.archiveFileName, rec.fileCount),
                            severity = UiSeverity.SUCCESS,
                        )
                        appendLogLocked(UiSeverity.SUCCESS, t("msg.archiveImported.body", rec.archiveFileName, rec.fileCount))
                    }
                }
            }
            "hist.importPath" -> {
                val target = importArchivePath.trim()
                if (target.isEmpty()) {
                    showErrorBannerLocked(BackupCenterException(BackupErrorCode.INVALID_PATH))
                    emitAllPagesLocked()
                    return null
                }
                val activeProfId = engine.activeProfile()?.id
                return { cancel, onProg ->
                    val rec = engine.importArchiveToHistory(
                        archivePathOrUri = target,
                        assignToProfileId = activeProfId,
                        progress = BackupProgressListener { f, d -> onProg(f, d) },
                        cancel = cancel,
                    )
                    synchronized(stateLock) {
                        selectedSnapshotId = rec.snapshotId
                        banner = UiBanner(
                            title = t("msg.archiveImported.title"),
                            body = t("msg.archiveImported.body", rec.archiveFileName, rec.fileCount),
                            severity = UiSeverity.SUCCESS,
                        )
                        appendLogLocked(UiSeverity.SUCCESS, t("msg.archiveImported.body", rec.archiveFileName, rec.fileCount))
                    }
                }
            }
            "hist.verifySelected" -> {
                val snapId = selectedSnapshotId.takeIf { it.isNotBlank() }
                if (snapId == null) {
                    showErrorBannerLocked(BackupCenterException(BackupErrorCode.INVALID_INPUT))
                    emitAllPagesLocked()
                    return null
                }
                return { cancel, onProg ->
                    val report = engine.verifySnapshot(
                        snapshotIdOrPath = snapId,
                        progress = BackupProgressListener { f, d -> onProg(f, d) },
                        cancel = cancel,
                    )
                    synchronized(stateLock) {
                        lastVerificationReport = report
                        banner = UiBanner(
                            title = t("msg.verifyOk.title"),
                            body = t("msg.verifyOk.body", report.verifiedFiles, report.verifiedChainIds.size),
                            severity = UiSeverity.SUCCESS,
                        )
                        appendLogLocked(
                            UiSeverity.SUCCESS,
                            t("log.verified", report.snapshotId, report.verifiedFiles, report.verifiedChainIds.size),
                        )
                    }
                }
            }
            "hist.sendToRestore" -> {
                val snap = engine.listSnapshots().firstOrNull { it.snapshotId == selectedSnapshotId }
                if (snap == null) {
                    showErrorBannerLocked(BackupCenterException(BackupErrorCode.INVALID_INPUT))
                    emitAllPagesLocked()
                    return null
                }
                restoreSourceMode = RESTORE_SRC_HISTORY
                restorePreviewPlan = null
                pendingRestoreConfirmDigest = null
                if (restoreTargetPath.isBlank()) {
                    val sourceOfProfile = engine.listProfiles().firstOrNull { it.id == snap.profileId }?.sourceUriOrPath.orEmpty()
                    if (sourceOfProfile.isNotBlank()) {
                        restoreTargetPath = sourceOfProfile
                    }
                }
                return { cancel, onProg ->
                    onProg(null, snap.archiveFileName)
                    val entries = engine.listSnapshotEntries(snap.snapshotId, cancel)
                    synchronized(stateLock) {
                        restoreAvailableEntries = entries
                        restoreLoadedSourceKey = snap.snapshotId
                        restoreSelectedPaths = entries.mapTo(LinkedHashSet()) { it.relativePath }
                        banner = UiBanner(
                            title = t("msg.readyToRestore.title"),
                            body = t("msg.readyToRestore.body", snap.archiveFileName),
                            severity = UiSeverity.INFO,
                        )
                    }
                }
            }
            "hist.fieldSaveToolsDest" -> {
                saveToolsExportDest = rawValue
                emitAllPagesLocked()
                return null
            }
            "hist.pickSaveToolsDestSaf" -> return { _, _ ->
                val picked = pickSafUriOrThrow(directory = true)
                if (picked != null) {
                    synchronized(stateLock) {
                        saveToolsExportDest = picked
                    }
                }
            }
            "hist.exportSaveToolsZip" -> {
                val snapId = selectedSnapshotId.takeIf { it.isNotBlank() }
                if (snapId == null) {
                    showErrorBannerLocked(BackupCenterException(BackupErrorCode.INVALID_INPUT))
                    emitAllPagesLocked()
                    return null
                }
                val dest = saveToolsExportDest.trim().ifEmpty { engine.defaultExportsDirectory().absolutePath }
                return { cancel, onProg ->
                    val exported = engine.exportSaveToolsZip(
                        snapshotIdOrPath = snapId,
                        destinationDirUriOrPath = dest,
                        progress = BackupProgressListener { f, d -> onProg(f, d) },
                        cancel = cancel,
                    )
                    synchronized(stateLock) {
                        lastExportedSaveToolsZip = exported
                        banner = UiBanner(
                            title = t("msg.saveToolsExported.title"),
                            body = t("msg.saveToolsExported.body", exported),
                            severity = UiSeverity.SUCCESS,
                        )
                        appendLogLocked(UiSeverity.SUCCESS, t("msg.saveToolsExported.body", exported))
                    }
                }
            }
            "hist.requestDeleteSnapshot" -> {
                val snap = engine.listSnapshots().firstOrNull { it.snapshotId == selectedSnapshotId }
                if (snap == null) {
                    showErrorBannerLocked(BackupCenterException(BackupErrorCode.INVALID_INPUT))
                } else if (engine.isSnapshotProtectedBase(snap.snapshotId)) {
                    showErrorBannerLocked(BackupCenterException(BackupErrorCode.BASE_SNAPSHOT_PROTECTED, snap.snapshotId))
                } else {
                    pendingDeleteSnapshotConfirmId = snap.snapshotId
                    banner = UiBanner(
                        title = t("hist.confirmDelete.title"),
                        body = t("hist.confirmDelete.body", snap.archiveFileName),
                        severity = UiSeverity.WARNING,
                        action = UiAction("hist.confirmDeleteSnapshot", t("hist.confirmDelete.action"), destructive = true),
                    )
                }
                emitAllPagesLocked()
                return null
            }
            "hist.confirmDeleteSnapshot" -> {
                val victimId = pendingDeleteSnapshotConfirmId ?: return null
                try {
                    engine.deleteSnapshot(victimId)
                    pendingDeleteSnapshotConfirmId = null
                    syncSelectionsWithStateLocked()
                    banner = UiBanner(
                        title = t("msg.snapshotDeleted.title"),
                        body = t("msg.snapshotDeleted.body", victimId),
                        severity = UiSeverity.INFO,
                    )
                    appendLogLocked(UiSeverity.INFO, t("msg.snapshotDeleted.body", victimId))
                } catch (e: BackupCenterException) {
                    pendingDeleteSnapshotConfirmId = null
                    showErrorBannerLocked(e)
                }
                emitAllPagesLocked()
                return null
            }
            "ret.applyActiveProfile" -> {
                val prof = engine.activeProfile()
                if (prof == null) {
                    showErrorBannerLocked(BackupCenterException(BackupErrorCode.INVALID_INPUT))
                    emitAllPagesLocked()
                    return null
                }
                return { _, onProg ->
                    onProg(null, prof.name)
                    val res = engine.applyRetention(prof.id)
                    synchronized(stateLock) {
                        lastRetentionResult = res
                        syncSelectionsWithStateLocked()
                        banner = UiBanner(
                            title = t("msg.retentionApplied.title"),
                            body = t(
                                "msg.retentionApplied.body",
                                res.deletedSnapshotIds.size,
                                res.protectedBaseSnapshotIds.size,
                                formatBytes(res.reclaimedBytes),
                            ),
                            severity = UiSeverity.INFO,
                        )
                        appendLogLocked(
                            UiSeverity.INFO,
                            t(
                                "msg.retentionApplied.body",
                                res.deletedSnapshotIds.size,
                                res.protectedBaseSnapshotIds.size,
                                formatBytes(res.reclaimedBytes),
                            ),
                        )
                    }
                }
            }

            // ---------------- Aba 2: Restauração seletiva, diferenças e rollback ----------------
            "rest.selectSourceMode" -> {
                val nextMode = if (optionId == RESTORE_SRC_EXTERNAL) RESTORE_SRC_EXTERNAL else RESTORE_SRC_HISTORY
                if (restoreSourceMode != nextMode) {
                    restoreSourceMode = nextMode
                    restorePreviewPlan = null
                    pendingRestoreConfirmDigest = null
                    restoreAvailableEntries = emptyList()
                    restoreLoadedSourceKey = ""
                    restoreSelectedPaths = emptySet()
                }
                emitAllPagesLocked()
                return null
            }
            "rest.selectSnapshotChip" -> {
                val chosen = optionId.trim()
                if (engine.listSnapshots().any { it.snapshotId == chosen } && selectedSnapshotId != chosen) {
                    selectedSnapshotId = chosen
                    restorePreviewPlan = null
                    pendingRestoreConfirmDigest = null
                    restoreAvailableEntries = emptyList()
                    restoreLoadedSourceKey = ""
                    restoreSelectedPaths = emptySet()
                }
                emitAllPagesLocked()
                return null
            }
            "rest.fieldExternalArchive" -> {
                restoreExternalArchivePath = rawValue
                restorePreviewPlan = null
                pendingRestoreConfirmDigest = null
                emitAllPagesLocked()
                return null
            }
            "rest.pickExternalArchiveSaf" -> return { cancel, onProg ->
                val picked = pickSafUriOrThrow(directory = false)
                if (picked != null) {
                    onProg(0.3f, picked)
                    val entries = engine.listSnapshotEntries(picked, cancel)
                    synchronized(stateLock) {
                        restoreSourceMode = RESTORE_SRC_EXTERNAL
                        restoreExternalArchivePath = picked
                        restoreAvailableEntries = entries
                        restoreLoadedSourceKey = picked
                        restoreSelectedPaths = entries.mapTo(LinkedHashSet()) { it.relativePath }
                        restorePreviewPlan = null
                        pendingRestoreConfirmDigest = null
                    }
                }
            }
            "rest.loadEntries" -> {
                val key = currentRestoreArchiveKeyLocked()
                if (key.isBlank()) {
                    showErrorBannerLocked(BackupCenterException(BackupErrorCode.INVALID_INPUT))
                    emitAllPagesLocked()
                    return null
                }
                return { cancel, onProg ->
                    onProg(null, key)
                    val entries = engine.listSnapshotEntries(key, cancel)
                    synchronized(stateLock) {
                        restoreAvailableEntries = entries
                        restoreLoadedSourceKey = key
                        restoreSelectedPaths = entries.mapTo(LinkedHashSet()) { it.relativePath }
                        restorePreviewPlan = null
                        pendingRestoreConfirmDigest = null
                        banner = UiBanner(
                            title = t("msg.entriesLoaded.title"),
                            body = t("msg.entriesLoaded.body", entries.size),
                            severity = UiSeverity.INFO,
                        )
                    }
                }
            }
            "rest.fieldTarget" -> {
                restoreTargetPath = rawValue
                restorePreviewPlan = null
                pendingRestoreConfirmDigest = null
                emitAllPagesLocked()
                return null
            }
            "rest.pickTargetSaf" -> return { _, _ ->
                val picked = pickSafUriOrThrow(directory = true)
                if (picked != null) {
                    synchronized(stateLock) {
                        restoreTargetPath = picked
                        restorePreviewPlan = null
                        pendingRestoreConfirmDigest = null
                    }
                }
            }
            "rest.useProfileSourceAsTarget" -> {
                val sourcePath = activeOrSnapshotProfileSourceLocked()
                if (sourcePath.isNotBlank()) {
                    restoreTargetPath = sourcePath
                    restorePreviewPlan = null
                    pendingRestoreConfirmDigest = null
                }
                emitAllPagesLocked()
                return null
            }
            "rest.toggleSelective" -> {
                restoreSelectiveMode = boolChecked
                if (restoreSelectiveMode && restoreSelectedPaths.isEmpty() && restoreAvailableEntries.isNotEmpty()) {
                    restoreSelectedPaths = restoreAvailableEntries.mapTo(LinkedHashSet()) { it.relativePath }
                }
                restorePreviewPlan = null
                pendingRestoreConfirmDigest = null
                emitAllPagesLocked()
                return null
            }
            "rest.toggleDeleteExtraneous" -> {
                restoreDeleteExtraneous = boolChecked
                restorePreviewPlan = null
                pendingRestoreConfirmDigest = null
                emitAllPagesLocked()
                return null
            }
            "rest.treeSelectEntries" -> {
                payload["query"]?.let { restoreTreeQuery = it }
                if ("selected" in payload) {
                    val rawSel = payload["selected"].orEmpty()
                    val validPaths = restoreAvailableEntries.mapTo(HashSet()) { it.relativePath }
                    val nextSet = if (rawSel.isBlank()) {
                        emptySet()
                    } else {
                        rawSel.split(',').map { it.trim() }.filter { it in validPaths }.toCollection(LinkedHashSet())
                    }
                    if (nextSet != restoreSelectedPaths) {
                        restoreSelectedPaths = nextSet
                        restorePreviewPlan = null
                        pendingRestoreConfirmDigest = null
                    }
                }
                emitAllPagesLocked()
                return null
            }
            "rest.previewDiff" -> {
                val sourceKey = currentRestoreArchiveKeyLocked()
                val target = restoreTargetPath.trim()
                if (sourceKey.isBlank() || target.isBlank()) {
                    showErrorBannerLocked(BackupCenterException(BackupErrorCode.INVALID_PATH))
                    emitAllPagesLocked()
                    return null
                }
                val selectiveSet = if (restoreSelectiveMode) restoreSelectedPaths.toSet() else null
                val delExtra = restoreDeleteExtraneous && !restoreSelectiveMode
                return { cancel, onProg ->
                    val entries = engine.listSnapshotEntries(sourceKey, cancel)
                    val plan = engine.previewRestore(
                        snapshotIdOrPath = sourceKey,
                        targetPathOrUri = target,
                        selectedPaths = selectiveSet,
                        deleteExtraneous = delExtra,
                        progress = BackupProgressListener { f, d -> onProg(f, d) },
                        cancel = cancel,
                    )
                    synchronized(stateLock) {
                        restoreAvailableEntries = entries
                        restoreLoadedSourceKey = sourceKey
                        if (!restoreSelectiveMode) {
                            restoreSelectedPaths = entries.mapTo(LinkedHashSet()) { it.relativePath }
                        }
                        restorePreviewPlan = plan
                        pendingRestoreConfirmDigest = null
                        banner = when {
                            !plan.hasEnoughSpace -> UiBanner(
                                title = t("err.INSUFFICIENT_SPACE.title"),
                                body = t(
                                    "msg.estimateLowSpace.body",
                                    formatBytes(plan.requiredBytesWithMargin),
                                    formatBytes(minOf(plan.availableTargetBytes, plan.availableWorkBytes)),
                                ),
                                severity = UiSeverity.ERROR,
                            )
                            plan.willModifyExistingTarget -> UiBanner(
                                title = t("rest.previewWarn.title"),
                                body = t("rest.previewWarn.body", plan.filesToWrite, plan.filesToDelete),
                                severity = UiSeverity.WARNING,
                            )
                            else -> UiBanner(
                                title = t("rest.previewClean.title"),
                                body = t("rest.previewClean.body", plan.filesToWrite, plan.unchangedFiles),
                                severity = UiSeverity.INFO,
                            )
                        }
                        appendLogLocked(
                            UiSeverity.INFO,
                            t("log.previewReady", plan.snapshotId, plan.filesToWrite, plan.filesToDelete, plan.unchangedFiles),
                        )
                    }
                }
            }
            "rest.execute" -> {
                val plan = restorePreviewPlan
                if (plan == null) {
                    showErrorBannerLocked(BackupCenterException(BackupErrorCode.CONFIRMATION_REQUIRED))
                    emitAllPagesLocked()
                    return null
                }
                if (!plan.hasEnoughSpace) {
                    showErrorBannerLocked(BackupCenterException(BackupErrorCode.INSUFFICIENT_SPACE))
                    emitAllPagesLocked()
                    return null
                }
                if (plan.willModifyExistingTarget && pendingRestoreConfirmDigest != plan.planDigest) {
                    pendingRestoreConfirmDigest = plan.planDigest
                    banner = UiBanner(
                        title = t("rest.confirmOverwrite.title"),
                        body = t("rest.confirmOverwrite.body", plan.filesToWrite, plan.filesToDelete),
                        severity = UiSeverity.WARNING,
                        action = UiAction("rest.confirmExecute", t("rest.confirmOverwrite.action"), iconName = "verified"),
                    )
                    emitAllPagesLocked()
                    return null
                }
                return buildExecuteRestoreTaskLocked(plan, confirmed = !plan.willModifyExistingTarget)
            }
            "rest.confirmExecute" -> {
                val plan = restorePreviewPlan ?: return null
                if (pendingRestoreConfirmDigest != plan.planDigest) {
                    showErrorBannerLocked(BackupCenterException(BackupErrorCode.STALE_RESTORE_PREVIEW))
                    emitAllPagesLocked()
                    return null
                }
                return buildExecuteRestoreTaskLocked(plan, confirmed = true)
            }
            "rb.treeSelect" -> {
                payload["query"]?.let { rollbackTreeQuery = it }
                val candidate = payload["selected"]?.split(',')?.firstOrNull { it.isNotBlank() }
                    ?: payload["path"]?.takeIf { it.isNotBlank() && it != "*" }
                if (candidate != null && engine.listRollbacks().any { it.rollbackId == candidate }) {
                    selectedRollbackId = candidate
                    pendingRollbackConfirmId = null
                }
                emitAllPagesLocked()
                return null
            }
            "rb.requestRollback" -> {
                val rb = engine.listRollbacks().firstOrNull { it.rollbackId == selectedRollbackId }
                    ?: engine.listRollbacks().firstOrNull()
                if (rb == null) {
                    showErrorBannerLocked(BackupCenterException(BackupErrorCode.INVALID_INPUT))
                } else {
                    selectedRollbackId = rb.rollbackId
                    pendingRollbackConfirmId = rb.rollbackId
                    banner = UiBanner(
                        title = t("rb.confirm.title"),
                        body = t("rb.confirm.body", rb.targetPathOrUri, rb.fileCount),
                        severity = UiSeverity.WARNING,
                        action = UiAction("rb.confirmRollback", t("rb.confirm.action"), iconName = "autorenew"),
                    )
                }
                emitAllPagesLocked()
                return null
            }
            "rb.confirmRollback" -> {
                val rbId = pendingRollbackConfirmId ?: return null
                return { cancel, onProg ->
                    val result = engine.rollbackToPreviousVersion(
                        rollbackId = rbId,
                        deleteExtraneous = true,
                        progress = BackupProgressListener { f, d -> onProg(f, d) },
                        cancel = cancel,
                    )
                    synchronized(stateLock) {
                        pendingRollbackConfirmId = null
                        lastRestoreResult = result
                        restorePreviewPlan = null
                        pendingRestoreConfirmDigest = null
                        syncSelectionsWithStateLocked()
                        banner = UiBanner(
                            title = t("msg.rollbackDone.title"),
                            body = t("msg.rollbackDone.body", result.restoredFiles, result.deletedFiles),
                            severity = UiSeverity.SUCCESS,
                        )
                        appendLogLocked(
                            UiSeverity.SUCCESS,
                            t("msg.rollbackDone.body", result.restoredFiles, result.deletedFiles),
                        )
                    }
                }
            }
            "log.clear" -> {
                logs = emptyList()
                emitAllPagesLocked()
                return null
            }
        }
        return null
    }

    private fun buildExecuteRestoreTaskLocked(
        plan: RestorePreviewPlan,
        confirmed: Boolean,
    ): suspend (BackupCancellationToken, (Float?, String) -> Unit) -> Unit = { cancel, onProg ->
        val result = engine.executeRestore(
            plan = plan,
            confirmedOverwrite = confirmed,
            progress = BackupProgressListener { f, d -> onProg(f, d) },
            cancel = cancel,
        )
        synchronized(stateLock) {
            pendingRestoreConfirmDigest = null
            restorePreviewPlan = null
            lastRestoreResult = result
            result.rollbackPoint?.let { selectedRollbackId = it.rollbackId }
            banner = UiBanner(
                title = t("msg.restoreDone.title"),
                body = t(
                    "msg.restoreDone.body",
                    result.restoredFiles,
                    result.deletedFiles,
                    formatBytes(result.restoredBytes),
                ),
                severity = UiSeverity.SUCCESS,
            )
            appendLogLocked(
                UiSeverity.SUCCESS,
                t("log.restored", result.snapshotId, result.restoredFiles, formatBytes(result.restoredBytes)),
            )
        }
    }

    // ------------------------------------------------------------------ Execução assíncrona com progresso e cancelamento

    private fun launchManagedTask(
        actionId: String,
        work: suspend (BackupCancellationToken, (Float?, String) -> Unit) -> Unit,
    ) {
        val cancelFlag = AtomicBoolean(false)
        synchronized(stateLock) {
            busy = true
            progressFraction = null
            progressLabel = actionTaskTitleLocked(actionId)
            progressDetail = ""
            activeCancelFlag = cancelFlag
            emitAllPagesLocked()
        }

        val job = scope.launch {
            val token = BackupCancellationToken { cancelFlag.get() || !isActive }
            try {
                host.tasks.runProgressTask(
                    title = t("module.name"),
                    detail = actionTaskTitleLocked(actionId),
                ) { hostProgress ->
                    work(token) { fraction, detail ->
                        hostProgress(fraction, detail)
                        synchronized(stateLock) {
                            if (activeCancelFlag === cancelFlag) {
                                progressFraction = fraction
                                progressDetail = detail
                                emitAllPagesLocked()
                            }
                        }
                    }
                }
            } catch (ce: CancellationException) {
                synchronized(stateLock) {
                    if (activeCancelFlag === cancelFlag) {
                        showCancelledBannerLocked()
                    }
                }
                throw ce
            } catch (be: BackupCenterException) {
                synchronized(stateLock) {
                    if (be.code == BackupErrorCode.CANCELLED || cancelFlag.get()) {
                        showCancelledBannerLocked()
                    } else {
                        showErrorBannerLocked(be)
                    }
                }
            } catch (_: Exception) {
                synchronized(stateLock) {
                    if (cancelFlag.get()) {
                        showCancelledBannerLocked()
                    } else {
                        showErrorBannerLocked(BackupCenterException(BackupErrorCode.IO_ERROR))
                    }
                }
            } finally {
                synchronized(stateLock) {
                    if (activeCancelFlag === cancelFlag) {
                        busy = false
                        progressFraction = null
                        progressLabel = ""
                        progressDetail = ""
                        activeCancelFlag = null
                        activeJob = null
                        syncSelectionsWithStateLocked()
                        emitAllPagesLocked()
                    }
                }
            }
        }

        synchronized(stateLock) {
            if (activeCancelFlag === cancelFlag) {
                activeJob = job
            }
        }
    }

    private fun requestCancelActiveTask() {
        val flag: AtomicBoolean?
        val job: Job?
        synchronized(stateLock) {
            flag = activeCancelFlag
            job = activeJob
        }
        flag?.set(true)
        job?.cancel()
    }

    private suspend fun pickSafUriOrThrow(directory: Boolean): String? {
        val docs = servicesV2?.documents ?: throw BackupCenterException(BackupErrorCode.SAF_UNAVAILABLE)
        return docs.pick(directory)
    }

    private fun inspectRestoreSourceEntriesAsync() {
        val key = synchronized(stateLock) { currentRestoreArchiveKeyLocked() }
        if (key.isBlank()) return
        scope.launch {
            val loaded = runCatching { engine.listSnapshotEntries(key) }.getOrNull() ?: return@launch
            synchronized(stateLock) {
                if (currentRestoreArchiveKeyLocked() == key && restoreAvailableEntries.isEmpty()) {
                    restoreAvailableEntries = loaded
                    restoreLoadedSourceKey = key
                    restoreSelectedPaths = loaded.mapTo(LinkedHashSet()) { it.relativePath }
                    emitAllPagesLocked()
                }
            }
        }
    }

    // ------------------------------------------------------------------ Renderização das 3 páginas estáveis

    private fun emitAllPagesLocked() {
        for (i in 0 until PAGE_COUNT) {
            pageFlows[i].value = renderPageLocked(i)
        }
    }

    private fun renderPageLocked(index: Int): ModuleScreenSpec = when (index) {
        0 -> renderProfilesPageLocked()
        1 -> renderHistoryPageLocked()
        else -> renderRestorePageLocked()
    }

    private fun renderProfilesPageLocked(): ModuleScreenSpec {
        val persisted = engine.loadState()
        val profiles = persisted.profiles
        val active = profiles.firstOrNull { it.id == editingProfileId }
            ?: profiles.firstOrNull { it.id == persisted.activeProfileId }

        val nodes = buildList<UiNode> {
            if (busy) {
                add(UiNode.ProgressRow(progressLabel.ifBlank { t("status.running") }, progressFraction, progressDetail))
            }

            if (profiles.isEmpty()) {
                add(
                    UiNode.EmptyState(
                        title = t("prof.empty.title"),
                        body = t("prof.empty.body"),
                        iconName = "archive",
                    ),
                )
            } else {
                add(
                    UiNode.ChipSelectorRow(
                        id = "prof_active_selector",
                        actionId = "prof.selectActive",
                        label = t("prof.selectorLabel"),
                        options = profiles.map { p ->
                            UiChipOption(p.id, "${p.name} · ${kindLabelLocked(p.kind)}")
                        },
                        selectedIds = setOfNotNull(active?.id),
                    ),
                )
            }

            add(
                UiNode.CardGroup(
                    id = "prof_editor_card",
                    title = if (editingProfileId.isNotBlank()) t("prof.editorTitleEdit") else t("prof.editorTitleNew"),
                    children = buildList {
                        add(
                            UiNode.ChipSelectorRow(
                                id = "prof_kind_chips",
                                actionId = "prof.selectKind",
                                label = t("prof.kindLabel"),
                                options = BackupProfileKind.entries.map { k ->
                                    UiChipOption(k.name, kindLabelLocked(k))
                                },
                                selectedIds = setOf(draftKind.name),
                            ),
                        )
                        add(
                            UiNode.TextBlock(
                                text = kindHintLocked(draftKind),
                                style = "small",
                            ),
                        )
                        add(
                            UiNode.TextFieldRow(
                                id = "prof_name_input",
                                actionId = "prof.fieldName",
                                label = t("prof.nameLabel"),
                                value = draftName,
                                placeholder = defaultProfileNameForKindLocked(draftKind),
                                enabled = !busy,
                            ),
                        )
                        add(
                            UiNode.ChipSelectorRow(
                                id = "prof_mode_chips",
                                actionId = "prof.selectMode",
                                label = t("prof.modeLabel"),
                                options = listOf(
                                    UiChipOption(BackupMode.FULL.name, t("mode.FULL")),
                                    UiChipOption(BackupMode.INCREMENTAL.name, t("mode.INCREMENTAL")),
                                ),
                                selectedIds = setOf(draftMode.name),
                            ),
                        )
                        add(
                            UiNode.TextFieldRow(
                                id = "prof_source_input",
                                actionId = "prof.fieldSource",
                                label = t("prof.sourceLabel"),
                                value = draftSource,
                                placeholder = t("prof.sourcePlaceholder"),
                                enabled = !busy,
                            ),
                        )
                        add(
                            UiNode.ActionButtonRow(
                                listOf(
                                    UiAction(
                                        id = "prof.pickSourceSaf",
                                        label = t("prof.pickSourceSaf"),
                                        iconName = "folder_open",
                                        enabled = !busy,
                                        payload = mapOf("style" to "secondary"),
                                    ),
                                ),
                            ),
                        )
                        add(
                            UiNode.TextFieldRow(
                                id = "prof_dest_input",
                                actionId = "prof.fieldDestination",
                                label = t("prof.destLabel"),
                                value = draftDestination,
                                placeholder = engine.defaultArchivesDirectory().absolutePath,
                                enabled = !busy,
                            ),
                        )
                        add(
                            UiNode.ActionButtonRow(
                                listOf(
                                    UiAction(
                                        id = "prof.pickDestSaf",
                                        label = t("prof.pickDestSaf"),
                                        iconName = "storage",
                                        enabled = !busy,
                                        payload = mapOf("style" to "secondary"),
                                    ),
                                    UiAction(
                                        id = "prof.useDefaultDest",
                                        label = t("prof.useDefaultDest"),
                                        iconName = "folder",
                                        enabled = !busy,
                                        payload = mapOf("style" to "secondary"),
                                    ),
                                ),
                            ),
                        )
                        add(
                            UiNode.TextFieldRow(
                                id = "prof_ret_count_input",
                                actionId = "prof.fieldRetentionCount",
                                label = t("prof.retentionCountLabel"),
                                value = draftRetentionCount,
                                placeholder = "5",
                                enabled = !busy,
                            ),
                        )
                        add(
                            UiNode.TextFieldRow(
                                id = "prof_ret_days_input",
                                actionId = "prof.fieldRetentionDays",
                                label = t("prof.retentionDaysLabel"),
                                value = draftRetentionDays,
                                placeholder = "0",
                                enabled = !busy,
                            ),
                        )
                        add(
                            UiNode.TextFieldRow(
                                id = "prof_excludes_input",
                                actionId = "prof.fieldExcludes",
                                label = t("prof.excludesLabel"),
                                value = draftExcludePatterns,
                                placeholder = "*.tmp, cache/*",
                                enabled = !busy,
                            ),
                        )
                        add(
                            UiNode.ToggleRow(
                                id = "prof_auto_retention_toggle",
                                actionId = "prof.toggleAutoRetention",
                                label = t("prof.autoRetentionLabel"),
                                description = t("prof.autoRetentionDesc"),
                                checked = autoRetentionOnBackup,
                                enabled = !busy,
                            ),
                        )
                        add(
                            UiNode.TextBlock(
                                text = t("security.mandatoryNotice"),
                                style = "small",
                                severity = UiSeverity.INFO,
                            ),
                        )
                        add(
                            UiNode.ActionButtonRow(
                                buildList {
                                    add(UiAction("prof.save", t("prof.save"), iconName = "save", enabled = !busy))
                                    add(
                                        UiAction(
                                            id = "prof.newDraft",
                                            label = t("prof.newDraft"),
                                            iconName = "note_add",
                                            enabled = !busy,
                                            payload = mapOf("style" to "secondary"),
                                        ),
                                    )
                                    if (editingProfileId.isNotBlank()) {
                                        add(
                                            UiAction(
                                                id = "prof.requestDelete",
                                                label = t("prof.delete"),
                                                iconName = "delete",
                                                enabled = !busy,
                                                destructive = true,
                                            ),
                                        )
                                    }
                                },
                            ),
                        )
                    },
                ),
            )

            add(
                UiNode.CardGroup(
                    id = "bak_operations_card",
                    title = t("bak.sectionTitle"),
                    children = buildList {
                        add(UiNode.TextBlock(t("bak.sectionHint"), style = "small"))
                        add(
                            UiNode.ActionButtonRow(
                                listOf(
                                    UiAction("bak.run", t("bak.run"), iconName = "play", enabled = !busy),
                                    UiAction("bak.estimate", t("bak.estimate"), iconName = "search", enabled = !busy),
                                    UiAction(
                                        id = "bak.runForceFull",
                                        label = t("bak.runForceFull"),
                                        iconName = "archive",
                                        enabled = !busy,
                                    ),
                                ),
                            ),
                        )
                        lastSpaceEstimate?.let { est ->
                            add(UiNode.SectionHeader(t("est.title"), modeLabelLocked(est.effectiveMode)))
                            add(
                                UiNode.MetricRow(
                                    label = t("est.includedFiles"),
                                    value = "${est.includedFiles} (${formatBytes(est.totalLogicalBytes)})",
                                    iconName = "file",
                                ),
                            )
                            add(
                                UiNode.MetricRow(
                                    label = t("est.deltaSummary"),
                                    value = t(
                                        "est.deltaValue",
                                        est.newOrModifiedFiles,
                                        est.unchangedSkippedFiles,
                                        est.deletedSinceBaseFiles,
                                    ),
                                    iconName = "compare",
                                ),
                            )
                            add(
                                UiNode.MetricRow(
                                    label = t("est.securityFiltered"),
                                    value = t(
                                        "est.securityValue",
                                        est.excludedProtectedFiles,
                                        est.sanitizedSettingsFields,
                                    ),
                                    iconName = "shield",
                                    severity = if (est.excludedProtectedFiles > 0 || est.sanitizedSettingsFields > 0) {
                                        UiSeverity.SUCCESS
                                    } else {
                                        UiSeverity.INFO
                                    },
                                ),
                            )
                            add(
                                UiNode.MetricRow(
                                    label = t("est.spaceComparison"),
                                    value = "${formatBytes(est.requiredBytesWithMargin)} / ${formatBytes(est.availableDestinationBytes)}",
                                    iconName = "storage",
                                    severity = if (est.hasEnoughSpace) UiSeverity.SUCCESS else UiSeverity.ERROR,
                                ),
                            )
                        }
                    },
                ),
            )
        }

        return ModuleScreenSpec(
            title = t("module.name"),
            subtitle = t("page.profiles.subtitle"),
            banner = banner,
            primaryActions = topCancelActionsLocked(),
            nodes = nodes,
            isBusy = busy,
            statusMessage = currentStatusMessageLocked(),
        )
    }

    private fun renderHistoryPageLocked(): ModuleScreenSpec {
        val activeProf = engine.activeProfile()
        val allSnapshots = engine.listSnapshots()
        val visibleSnapshots = if (historyFilterMode == FILTER_ACTIVE && activeProf != null) {
            allSnapshots.filter { it.profileId == activeProf.id }
        } else {
            allSnapshots
        }
        val selectedSnap = visibleSnapshots.firstOrNull { it.snapshotId == selectedSnapshotId }
            ?: allSnapshots.firstOrNull { it.snapshotId == selectedSnapshotId }

        val nodes = buildList<UiNode> {
            if (busy) {
                add(UiNode.ProgressRow(progressLabel.ifBlank { t("status.running") }, progressFraction, progressDetail))
            }

            add(
                UiNode.ChipSelectorRow(
                    id = "hist_filter_chips",
                    actionId = "hist.filterMode",
                    label = t("hist.filterLabel"),
                    options = listOf(
                        UiChipOption(FILTER_ALL, t("hist.filterAll", allSnapshots.size)),
                        UiChipOption(
                            FILTER_ACTIVE,
                            t("hist.filterActive", activeProf?.name ?: "—"),
                        ),
                    ),
                    selectedIds = setOf(historyFilterMode),
                ),
            )

            if (visibleSnapshots.isEmpty()) {
                add(
                    UiNode.EmptyState(
                        title = t("hist.empty.title"),
                        body = t("hist.empty.body"),
                        iconName = "inbox",
                    ),
                )
            } else {
                val treeItems = visibleSnapshots.map { snap ->
                    val protectedTag = if (engine.isSnapshotProtectedBase(snap.snapshotId, allSnapshots)) {
                        " · " + t("hist.protectedBaseBadge")
                    } else {
                        ""
                    }
                    val verifiedTag = when (snap.lastVerificationOk) {
                        true -> " · " + t("hist.verifiedBadge")
                        false -> " · " + t("hist.corruptedBadge")
                        null -> ""
                    }
                    TreeSlotItem(
                        path = snap.snapshotId,
                        name = "${snap.profileName} · ${modeLabelLocked(snap.mode)} (${formatUtc(snap.createdAtEpochMs)})",
                        isDirectory = false,
                        sizeBytes = snap.archiveSizeBytes,
                        meta = "${kindLabelLocked(snap.profileKind)} · ${t("common.fileCountShort", snap.fileCount)}$protectedTag$verifiedTag",
                    )
                }
                add(
                    UiNode.VirtualTreeViewerSlot(
                        id = "hist_snapshots_tree",
                        actionId = "hist.treeSelect",
                        title = t("hist.treeTitle"),
                        items = treeItems,
                        selectedPaths = setOfNotNull(selectedSnap?.snapshotId),
                        searchQuery = historyTreeQuery,
                        multiSelect = false,
                    ),
                )
            }

            if (selectedSnap != null) {
                val isProtectedBase = engine.isSnapshotProtectedBase(selectedSnap.snapshotId, allSnapshots)
                add(
                    UiNode.CardGroup(
                        id = "hist_selected_card",
                        title = t("hist.selectedTitle"),
                        children = buildList {
                            add(UiNode.MetricRow(t("hist.metricId"), selectedSnap.snapshotId, iconName = "fingerprint"))
                            add(UiNode.MetricRow(t("hist.metricArchive"), selectedSnap.archivePathOrUri, iconName = "archive"))
                            add(
                                UiNode.MetricRow(
                                    label = t("hist.metricChain"),
                                    value = t(
                                        "hist.metricChainValue",
                                        modeLabelLocked(selectedSnap.mode),
                                        selectedSnap.requiredSnapshotIds.size.coerceAtLeast(1),
                                    ),
                                    iconName = "link",
                                ),
                            )
                            add(
                                UiNode.MetricRow(
                                    label = t("hist.metricPayload"),
                                    value = "${selectedSnap.storedFileCount}/${selectedSnap.fileCount} (${formatBytes(selectedSnap.storedPayloadBytes)} / ${formatBytes(selectedSnap.totalLogicalBytes)})",
                                    iconName = "storage",
                                ),
                            )
                            if (isProtectedBase) {
                                add(
                                    UiNode.TextBlock(
                                        text = t("hist.protectedBaseNotice"),
                                        style = "small",
                                        severity = UiSeverity.INFO,
                                    ),
                                )
                            }
                            add(
                                UiNode.ActionButtonRow(
                                    buildList {
                                        add(
                                            UiAction(
                                                id = "hist.verifySelected",
                                                label = t("hist.verify"),
                                                iconName = "verified",
                                                enabled = !busy,
                                            ),
                                        )
                                        add(
                                            UiAction(
                                                id = "hist.sendToRestore",
                                                label = t("hist.prepareRestore"),
                                                iconName = "autorenew",
                                                enabled = !busy,
                                            ),
                                        )
                                        add(
                                            UiAction(
                                                id = "hist.requestDeleteSnapshot",
                                                label = t("hist.delete"),
                                                iconName = "delete",
                                                enabled = !busy,
                                                destructive = true,
                                            ),
                                        )
                                    },
                                ),
                            )
                            if (selectedSnap.profileKind == BackupProfileKind.SAVES) {
                                add(
                                    UiNode.SectionHeader(
                                        title = t("savetools.sectionTitle"),
                                        subtitle = t("savetools.sectionHint"),
                                    ),
                                )
                                add(
                                    UiNode.TextFieldRow(
                                        id = "hist_savetools_dest",
                                        actionId = "hist.fieldSaveToolsDest",
                                        label = t("savetools.destLabel"),
                                        value = saveToolsExportDest,
                                        enabled = !busy,
                                    ),
                                )
                                add(
                                    UiNode.ActionButtonRow(
                                        listOf(
                                            UiAction(
                                                id = "hist.exportSaveToolsZip",
                                                label = t("savetools.exportZip"),
                                                iconName = "export",
                                                enabled = !busy,
                                            ),
                                            UiAction(
                                                id = "hist.pickSaveToolsDestSaf",
                                                label = t("savetools.pickDestSaf"),
                                                iconName = "folder_open",
                                                enabled = !busy,
                                                payload = mapOf("style" to "secondary"),
                                            ),
                                        ),
                                    ),
                                )
                                lastExportedSaveToolsZip?.let { zipOut ->
                                    add(UiNode.MetricRow(t("savetools.lastExportMetric"), zipOut, iconName = "check", severity = UiSeverity.SUCCESS))
                                }
                            }
                        },
                    ),
                )
            }

            lastVerificationReport?.let { rep ->
                add(
                    UiNode.AuditDiffViewSlot(
                        id = "hist_verify_audit",
                        title = t("hist.verifyReportTitle"),
                        checks = buildList {
                            add(
                                AuditCheckItem(
                                    id = "chain",
                                    label = t("hist.verifyChainCheck"),
                                    detail = rep.verifiedChainIds.joinToString(" → "),
                                    severity = UiSeverity.SUCCESS,
                                ),
                            )
                            add(
                                AuditCheckItem(
                                    id = "blobs",
                                    label = t("hist.verifyFilesCheck"),
                                    detail = "${rep.verifiedFiles} (${formatBytes(rep.verifiedLogicalBytes)})",
                                    severity = UiSeverity.SUCCESS,
                                ),
                            )
                            if (rep.isSaveToolsCompatibleZip) {
                                add(
                                    AuditCheckItem(
                                        id = "savetools_compat",
                                        label = t("savetools.compatCheck"),
                                        detail = t("savetools.compatDetail"),
                                        severity = UiSeverity.INFO,
                                    ),
                                )
                            }
                        },
                    ),
                )
            }

            add(
                UiNode.CardGroup(
                    id = "hist_import_retention_card",
                    title = t("hist.importAndRetentionTitle"),
                    children = buildList {
                        add(
                            UiNode.TextFieldRow(
                                id = "hist_import_path",
                                actionId = "hist.fieldImportPath",
                                label = t("hist.importPathLabel"),
                                value = importArchivePath,
                                placeholder = t("hist.importPathPlaceholder"),
                                enabled = !busy,
                            ),
                        )
                        add(
                            UiNode.ActionButtonRow(
                                listOf(
                                    UiAction("hist.importPath", t("hist.importPathBtn"), iconName = "archive", enabled = !busy),
                                    UiAction(
                                        id = "hist.pickImportSaf",
                                        label = t("hist.pickImportSaf"),
                                        iconName = "folder_open",
                                        enabled = !busy,
                                        payload = mapOf("style" to "secondary"),
                                    ),
                                ),
                            ),
                        )
                        if (activeProf != null) {
                            add(
                                UiNode.SectionHeader(
                                    title = t("ret.sectionTitle", activeProf.name),
                                    subtitle = t("ret.policySummary", activeProf.retentionMaxCount, activeProf.retentionMaxDays),
                                ),
                            )
                            add(
                                UiNode.ActionButtonRow(
                                    listOf(
                                        UiAction(
                                            id = "ret.applyActiveProfile",
                                            label = t("ret.applyNow"),
                                            iconName = "sweep",
                                            enabled = !busy,
                                        ),
                                    ),
                                ),
                            )
                            lastRetentionResult?.let { ret ->
                                add(
                                    UiNode.MetricRow(
                                        label = t("ret.lastResultLabel"),
                                        value = t(
                                            "ret.lastResultValue",
                                            ret.deletedSnapshotIds.size,
                                            ret.protectedBaseSnapshotIds.size,
                                            formatBytes(ret.reclaimedBytes),
                                        ),
                                        iconName = "shield",
                                    ),
                                )
                            }
                        }
                    },
                ),
            )

            add(
                UiNode.LiveConsoleSlot(
                    id = "backup_live_console",
                    actionId = "",
                    title = t("log.title"),
                    statusLabel = t(if (busy) "status.running" else "status.idle"),
                    isRunning = busy,
                    lines = logs,
                    actions = if (logs.isNotEmpty() && !busy) {
                        listOf(UiAction("log.clear", t("log.clear"), iconName = "clear", payload = mapOf("style" to "secondary")))
                    } else {
                        emptyList()
                    },
                ),
            )
        }

        return ModuleScreenSpec(
            title = t("module.name"),
            subtitle = t("page.history.subtitle"),
            banner = banner,
            primaryActions = topCancelActionsLocked(),
            nodes = nodes,
            isBusy = busy,
            statusMessage = currentStatusMessageLocked(),
        )
    }

    private fun renderRestorePageLocked(): ModuleScreenSpec {
        val snapshots = engine.listSnapshots()
        val rollbacks = engine.listRollbacks()

        val nodes = buildList<UiNode> {
            if (busy) {
                add(UiNode.ProgressRow(progressLabel.ifBlank { t("status.running") }, progressFraction, progressDetail))
            }

            add(
                UiNode.CardGroup(
                    id = "rest_source_target_card",
                    title = t("rest.configTitle"),
                    children = buildList {
                        add(
                            UiNode.ChipSelectorRow(
                                id = "rest_source_mode_chips",
                                actionId = "rest.selectSourceMode",
                                label = t("rest.sourceModeLabel"),
                                options = listOf(
                                    UiChipOption(RESTORE_SRC_HISTORY, t("rest.sourceHistory")),
                                    UiChipOption(RESTORE_SRC_EXTERNAL, t("rest.sourceExternal")),
                                ),
                                selectedIds = setOf(restoreSourceMode),
                            ),
                        )

                        if (restoreSourceMode == RESTORE_SRC_HISTORY) {
                            if (snapshots.isEmpty()) {
                                add(UiNode.TextBlock(t("rest.noSnapshotsHint"), style = "small", severity = UiSeverity.WARNING))
                            } else {
                                add(
                                    UiNode.ChipSelectorRow(
                                        id = "rest_snapshot_chips",
                                        actionId = "rest.selectSnapshotChip",
                                        label = t("rest.chooseSnapshotLabel"),
                                        options = snapshots.take(20).map { s ->
                                            UiChipOption(
                                                s.snapshotId,
                                                "${s.profileName} · ${modeLabelLocked(s.mode)} (${formatUtcShort(s.createdAtEpochMs)})",
                                            )
                                        },
                                        selectedIds = setOfNotNull(selectedSnapshotId.takeIf { it.isNotBlank() }),
                                    ),
                                )
                            }
                        } else {
                            add(
                                UiNode.TextFieldRow(
                                    id = "rest_ext_archive_input",
                                    actionId = "rest.fieldExternalArchive",
                                    label = t("rest.externalPathLabel"),
                                    value = restoreExternalArchivePath,
                                    placeholder = t("hist.importPathPlaceholder"),
                                    enabled = !busy,
                                ),
                            )
                            add(
                                UiNode.ActionButtonRow(
                                    listOf(
                                        UiAction(
                                            id = "rest.pickExternalArchiveSaf",
                                            label = t("rest.pickExternalSaf"),
                                            iconName = "folder_open",
                                            enabled = !busy,
                                            payload = mapOf("style" to "secondary"),
                                        ),
                                    ),
                                ),
                            )
                        }

                        add(
                            UiNode.ActionButtonRow(
                                listOf(
                                    UiAction(
                                        id = "rest.loadEntries",
                                        label = t("rest.loadEntries"),
                                        iconName = "refresh",
                                        enabled = !busy && currentRestoreArchiveKeyLocked().isNotBlank(),
                                        payload = mapOf("style" to "secondary"),
                                    ),
                                ),
                            ),
                        )

                        add(
                            UiNode.TextFieldRow(
                                id = "rest_target_input",
                                actionId = "rest.fieldTarget",
                                label = t("rest.targetLabel"),
                                value = restoreTargetPath,
                                placeholder = t("rest.targetPlaceholder"),
                                enabled = !busy,
                            ),
                        )
                        add(
                            UiNode.ActionButtonRow(
                                buildList {
                                    add(
                                        UiAction(
                                            id = "rest.pickTargetSaf",
                                            label = t("rest.pickTargetSaf"),
                                            iconName = "folder_open",
                                            enabled = !busy,
                                            payload = mapOf("style" to "secondary"),
                                        ),
                                    )
                                    if (activeOrSnapshotProfileSourceLocked().isNotBlank()) {
                                        add(
                                            UiAction(
                                                id = "rest.useProfileSourceAsTarget",
                                                label = t("rest.useOriginalSource"),
                                                iconName = "folder",
                                                enabled = !busy,
                                                payload = mapOf("style" to "secondary"),
                                            ),
                                        )
                                    }
                                },
                            ),
                        )

                        add(
                            UiNode.ToggleRow(
                                id = "rest_selective_toggle",
                                actionId = "rest.toggleSelective",
                                label = t("rest.selectiveLabel"),
                                description = t("rest.selectiveDesc"),
                                checked = restoreSelectiveMode,
                                enabled = !busy,
                            ),
                        )
                        if (!restoreSelectiveMode) {
                            add(
                                UiNode.ToggleRow(
                                    id = "rest_delete_extra_toggle",
                                    actionId = "rest.toggleDeleteExtraneous",
                                    label = t("rest.deleteExtraneousLabel"),
                                    description = t("rest.deleteExtraneousDesc"),
                                    checked = restoreDeleteExtraneous,
                                    enabled = !busy,
                                ),
                            )
                        }
                    },
                ),
            )

            if (restoreSelectiveMode) {
                val treeItems = restoreAvailableEntries.map { entry ->
                    val metaParts = buildList {
                        entry.metaSummary?.let { add(it) }
                        if (entry.sanitizedSecretsCount > 0) {
                            add(t("rest.sanitizedBadge", entry.sanitizedSecretsCount))
                        }
                    }
                    TreeSlotItem(
                        path = entry.relativePath,
                        name = entry.relativePath.substringAfterLast('/'),
                        isDirectory = false,
                        sizeBytes = entry.sizeBytes,
                        meta = metaParts.takeIf { it.isNotEmpty() }?.joinToString(" · "),
                    )
                }
                add(
                    UiNode.VirtualTreeViewerSlot(
                        id = "rest_selective_tree",
                        actionId = "rest.treeSelectEntries",
                        title = t("rest.selectiveTreeTitle"),
                        items = treeItems,
                        selectedPaths = restoreSelectedPaths,
                        searchQuery = restoreTreeQuery,
                        multiSelect = true,
                    ),
                )
            }

            add(
                UiNode.ActionButtonRow(
                    buildList {
                        add(
                            UiAction(
                                id = "rest.previewDiff",
                                label = t("rest.previewDiffBtn"),
                                iconName = "compare",
                                enabled = !busy && currentRestoreArchiveKeyLocked().isNotBlank() && restoreTargetPath.isNotBlank(),
                            ),
                        )
                        if (restorePreviewPlan != null) {
                            add(
                                UiAction(
                                    id = "rest.execute",
                                    label = t("rest.executeBtn"),
                                    iconName = "play",
                                    enabled = !busy && restorePreviewPlan?.hasEnoughSpace == true,
                                ),
                            )
                        }
                    },
                ),
            )

            restorePreviewPlan?.let { plan ->
                val checks = buildList {
                    add(
                        AuditCheckItem(
                            id = "chain",
                            label = t("rest.checkChain"),
                            detail = plan.verifiedChainIds.joinToString(" → "),
                            severity = UiSeverity.SUCCESS,
                        ),
                    )
                    add(
                        AuditCheckItem(
                            id = "summary",
                            label = t("rest.checkSummary"),
                            detail = t(
                                "rest.checkSummaryDetail",
                                plan.filesToWrite,
                                plan.filesToDelete,
                                plan.unchangedFiles,
                                formatBytes(plan.bytesToRestore),
                            ),
                            severity = if (plan.willModifyExistingTarget) UiSeverity.WARNING else UiSeverity.INFO,
                        ),
                    )
                    add(
                        AuditCheckItem(
                            id = "space",
                            label = t("rest.checkSpace"),
                            detail = "${formatBytes(plan.requiredBytesWithMargin)} / ${formatBytes(minOf(plan.availableTargetBytes, plan.availableWorkBytes))}",
                            severity = if (plan.hasEnoughSpace) UiSeverity.SUCCESS else UiSeverity.ERROR,
                        ),
                    )
                    if (plan.willModifyExistingTarget) {
                        add(
                            AuditCheckItem(
                                id = "rollback_guard",
                                label = t("rest.checkRollbackGuard"),
                                detail = t("rest.checkRollbackGuardDetail", formatBytes(plan.preRestoreBackupBytes)),
                                severity = UiSeverity.INFO,
                            ),
                        )
                    }
                }
                val diffRows = plan.diffs
                    .sortedWith(compareBy<RestoreDiffItem> { it.changeKind == BackupChangeKind.UNCHANGED }.thenBy { it.relativePath })
                    .take(MAX_UI_DIFF_ITEMS)
                    .map { d ->
                        val left = if (d.targetSizeBytes != null) {
                            "${formatBytes(d.targetSizeBytes)} · ${d.targetSha256?.take(8).orEmpty()}"
                        } else {
                            "—"
                        }
                        val right = if (d.snapshotSizeBytes != null) {
                            val prefix = if (d.selectedForAction || d.changeKind == BackupChangeKind.UNCHANGED) "" else "${t("rest.skippedTag")} "
                            "$prefix${formatBytes(d.snapshotSizeBytes)} · ${d.snapshotSha256?.take(8).orEmpty()}"
                        } else {
                            "—"
                        }
                        DiffSlotEntry(
                            path = d.relativePath,
                            status = d.changeKind.name,
                            leftSummary = left,
                            rightSummary = right,
                        )
                    }
                add(
                    UiNode.AuditDiffViewSlot(
                        id = "rest_diff_audit",
                        title = t("rest.diffTitle"),
                        checks = checks,
                        diffs = diffRows,
                    ),
                )
            }

            lastRestoreResult?.let { res ->
                add(
                    UiNode.MetricRow(
                        label = t("rest.lastResultMetric"),
                        value = "${res.targetPathOrUri} (${t("common.fileCountShort", res.restoredFiles)}, ${formatBytes(res.restoredBytes)})",
                        iconName = "check",
                        severity = UiSeverity.SUCCESS,
                    ),
                )
            }

            add(
                UiNode.CardGroup(
                    id = "rb_recovery_card",
                    title = t("rb.sectionTitle"),
                    children = buildList {
                        add(UiNode.TextBlock(t("rb.sectionHint"), style = "small"))
                        if (rollbacks.isEmpty()) {
                            add(UiNode.TextBlock(t("rb.emptyHint"), style = "small"))
                        } else {
                            val rbItems = rollbacks.map { rb ->
                                TreeSlotItem(
                                    path = rb.rollbackId,
                                    name = "${formatUtc(rb.createdAtEpochMs)} · ${t("common.fileCountShort", rb.fileCount)}",
                                    isDirectory = false,
                                    sizeBytes = rb.totalBytes,
                                    meta = rb.targetPathOrUri,
                                )
                            }
                            add(
                                UiNode.VirtualTreeViewerSlot(
                                    id = "rb_points_tree",
                                    actionId = "rb.treeSelect",
                                    title = t("rb.treeTitle"),
                                    items = rbItems,
                                    selectedPaths = setOfNotNull(selectedRollbackId.takeIf { it.isNotBlank() }),
                                    searchQuery = rollbackTreeQuery,
                                    multiSelect = false,
                                ),
                            )
                            add(
                                UiNode.ActionButtonRow(
                                    listOf(
                                        UiAction(
                                            id = "rb.requestRollback",
                                            label = t("rb.restorePreviousBtn"),
                                            iconName = "autorenew",
                                            enabled = !busy && selectedRollbackId.isNotBlank(),
                                        ),
                                    ),
                                ),
                            )
                        }
                    },
                ),
            )
        }

        return ModuleScreenSpec(
            title = t("module.name"),
            subtitle = t("page.restore.subtitle"),
            banner = banner,
            primaryActions = topCancelActionsLocked(),
            nodes = nodes,
            isBusy = busy,
            statusMessage = currentStatusMessageLocked(),
        )
    }

    // ------------------------------------------------------------------ Utilitários internos de estado e formatação

    private fun hydrateInitialState(launchUri: String?) {
        autoRetentionOnBackup = runCatching {
            host.preferences.getBoolean(PREF_AUTO_RETENTION, true)
        }.getOrDefault(true)

        val persisted = engine.loadState()
        val active = engine.activeProfile()
        if (active != null) {
            loadProfileIntoDraftLocked(active)
            if (restoreTargetPath.isBlank()) {
                restoreTargetPath = active.sourceUriOrPath
            }
        } else {
            draftKind = BackupProfileKind.FOLDERS
            draftName = defaultProfileNameForKindLocked(draftKind)
            draftDestination = engine.defaultArchivesDirectory().absolutePath
        }

        persisted.snapshots.maxByOrNull { it.createdAtEpochMs }?.let { latest ->
            selectedSnapshotId = latest.snapshotId
        }
        persisted.rollbacks.maxByOrNull { it.createdAtEpochMs }?.let { latestRb ->
            selectedRollbackId = latestRb.rollbackId
        }

        if (!launchUri.isNullOrBlank()) {
            val trimmed = launchUri.trim()
            importArchivePath = trimmed
            restoreExternalArchivePath = trimmed
            restoreSourceMode = RESTORE_SRC_EXTERNAL
        }
    }

    private fun loadProfileIntoDraftLocked(profile: BackupProfile) {
        editingProfileId = profile.id
        draftName = profile.name
        draftKind = profile.kind
        draftMode = profile.mode
        draftSource = profile.sourceUriOrPath
        draftDestination = profile.destinationUriOrPath.ifBlank { engine.defaultArchivesDirectory().absolutePath }
        draftRetentionCount = profile.retentionMaxCount.toString()
        draftRetentionDays = profile.retentionMaxDays.toString()
        draftExcludePatterns = profile.excludePatterns.joinToString(", ")
    }

    private fun buildDraftProfileLocked(): BackupProfile {
        val count = draftRetentionCount.trim().ifEmpty { "0" }.toIntOrNull()
            ?: throw BackupCenterException(BackupErrorCode.INVALID_INPUT)
        val days = draftRetentionDays.trim().ifEmpty { "0" }.toIntOrNull()
            ?: throw BackupCenterException(BackupErrorCode.INVALID_INPUT)
        val patterns = draftExcludePatterns
            .split(',', ';', '\n')
            .map { it.trim() }
            .filter { it.isNotEmpty() }
        return BackupProfile(
            id = editingProfileId,
            name = draftName.trim().ifEmpty { defaultProfileNameForKindLocked(draftKind) },
            kind = draftKind,
            sourceUriOrPath = draftSource.trim(),
            destinationUriOrPath = draftDestination.trim().ifEmpty { engine.defaultArchivesDirectory().absolutePath },
            mode = draftMode,
            retentionMaxCount = count,
            retentionMaxDays = days,
            excludePatterns = patterns,
        )
    }

    private fun syncSelectionsWithStateLocked() {
        val snapshots = engine.listSnapshots()
        if (snapshots.none { it.snapshotId == selectedSnapshotId }) {
            selectedSnapshotId = snapshots.firstOrNull()?.snapshotId.orEmpty()
        }
        val rollbacks = engine.listRollbacks()
        if (rollbacks.none { it.rollbackId == selectedRollbackId }) {
            selectedRollbackId = rollbacks.firstOrNull()?.rollbackId.orEmpty()
        }
    }

    private fun currentRestoreArchiveKeyLocked(): String =
        if (restoreSourceMode == RESTORE_SRC_EXTERNAL) {
            restoreExternalArchivePath.trim()
        } else {
            selectedSnapshotId.trim()
        }

    private fun activeOrSnapshotProfileSourceLocked(): String {
        if (restoreSourceMode == RESTORE_SRC_HISTORY && selectedSnapshotId.isNotBlank()) {
            val snap = engine.listSnapshots().firstOrNull { it.snapshotId == selectedSnapshotId }
            val prof = snap?.let { s -> engine.listProfiles().firstOrNull { it.id == s.profileId } }
            if (prof != null && prof.sourceUriOrPath.isNotBlank()) {
                return prof.sourceUriOrPath
            }
        }
        return engine.activeProfile()?.sourceUriOrPath.orEmpty()
    }

    private fun topCancelActionsLocked(): List<UiAction> =
        if (busy) {
            listOf(UiAction("task.cancel", t("task.cancel"), iconName = "stop", destructive = true))
        } else {
            emptyList()
        }

    private fun currentStatusMessageLocked(): String? =
        if (busy) {
            if (progressDetail.isNotBlank()) "$progressLabel · $progressDetail" else progressLabel
        } else {
            null
        }

    private fun showCancelledBannerLocked() {
        banner = UiBanner(
            title = t("err.CANCELLED.title"),
            body = t("err.CANCELLED.body"),
            severity = UiSeverity.WARNING,
        )
        appendLogLocked(UiSeverity.WARNING, t("err.CANCELLED.body"))
    }

    private fun showErrorBannerLocked(error: BackupCenterException) {
        val titleKey = "err.${error.code.name}.title"
        val bodyKey = "err.${error.code.name}.body"
        val title = if (host.strings.has(titleKey)) t(titleKey) else t("err.generic.title")
        val body = if (host.strings.has(bodyKey)) t(bodyKey) else t("err.generic.body")
        banner = UiBanner(
            title = title,
            body = body,
            severity = UiSeverity.ERROR,
            action = UiAction("banner.dismiss", t("banner.dismiss")),
        )
        appendLogLocked(UiSeverity.ERROR, "$title — $body")
    }

    private fun appendLogLocked(level: UiSeverity, message: String) {
        val stamp = LOG_TIME_FMT.format(Instant.now())
        logs = (logs + ConsoleLineItem(timestamp = stamp, level = level, message = message)).takeLast(60)
    }

    private fun actionTaskTitleLocked(actionId: String): String = when (actionId) {
        "bak.estimate" -> t("bak.estimate")
        "bak.run", "bak.runForceFull" -> t("bak.run")
        "hist.verifySelected" -> t("hist.verify")
        "hist.importPath", "hist.pickImportSaf" -> t("hist.importPathBtn")
        "hist.exportSaveToolsZip" -> t("savetools.exportZip")
        "ret.applyActiveProfile" -> t("ret.applyNow")
        "rest.previewDiff" -> t("rest.previewDiffBtn")
        "rest.execute", "rest.confirmExecute" -> t("rest.executeBtn")
        "rb.confirmRollback" -> t("rb.restorePreviousBtn")
        else -> t("status.running")
    }

    private fun kindLabelLocked(kind: BackupProfileKind): String = t("kind.${kind.name}")
    private fun kindHintLocked(kind: BackupProfileKind): String = t("kindHint.${kind.name}")
    private fun modeLabelLocked(mode: BackupMode): String = t("mode.${mode.name}")
    private fun defaultProfileNameForKindLocked(kind: BackupProfileKind): String = t("defaultProfile.${kind.name}")

    private fun t(key: String, vararg args: Any): String = host.strings.get(key, *args)

    companion object {
        private const val PAGE_COUNT = 3
        private const val MAX_UI_DIFF_ITEMS = 250
        private const val FILTER_ALL = "ALL"
        private const val FILTER_ACTIVE = "ACTIVE"
        private const val RESTORE_SRC_HISTORY = "HISTORY"
        private const val RESTORE_SRC_EXTERNAL = "EXTERNAL"
        private const val PREF_AUTO_RETENTION = "auto_retention_on_backup"
        private const val PREF_LAST_TAB = "last_selected_tab"

        private val UTC_FMT: DateTimeFormatter =
            DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm 'UTC'", Locale.ROOT).withZone(ZoneOffset.UTC)
        private val UTC_SHORT_FMT: DateTimeFormatter =
            DateTimeFormatter.ofPattern("MM-dd HH:mm", Locale.ROOT).withZone(ZoneOffset.UTC)
        private val LOG_TIME_FMT: DateTimeFormatter =
            DateTimeFormatter.ofPattern("HH:mm:ss", Locale.ROOT).withZone(ZoneOffset.UTC)

        private fun formatUtc(epochMs: Long): String =
            if (epochMs <= 0L) "—" else UTC_FMT.format(Instant.ofEpochMilli(epochMs))

        private fun formatUtcShort(epochMs: Long): String =
            if (epochMs <= 0L) "—" else UTC_SHORT_FMT.format(Instant.ofEpochMilli(epochMs))

        internal fun formatBytes(bytes: Long): String {
            val safe = bytes.coerceAtLeast(0L)
            return when {
                safe < 1_024L -> "$safe B"
                safe < 1_024L * 1_024L -> String.format(Locale.ROOT, "%.1f KB", safe / 1_024.0)
                safe < 1_024L * 1_024L * 1_024L -> String.format(Locale.ROOT, "%.2f MB", safe / (1_024.0 * 1_024.0))
                else -> String.format(Locale.ROOT, "%.2f GB", safe / (1_024.0 * 1_024.0 * 1_024.0))
            }
        }
    }
}

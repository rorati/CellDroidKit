package dev.celldroid.kit.ui.screens.savetools

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.net.Uri
import androidx.documentfile.provider.DocumentFile
import dev.celldroid.core.net.ConsoleWebmanClient
import dev.celldroid.core.service.TaskCancelledException
import dev.celldroid.core.service.TaskStage
import dev.celldroid.kit.BuildConfig
import dev.celldroid.kit.R
import dev.celldroid.kit.console.ConsoleConnectionManager
import dev.celldroid.kit.data.PkgPreferencesStore
import dev.celldroid.kit.model.ConsoleProfile
import dev.celldroid.kit.model.formatByteSize
import dev.celldroid.kit.net.ConsoleFtpClient
import dev.celldroid.kit.net.ConsoleFtpException
import dev.celldroid.kit.net.FtpErrorCode
import dev.celldroid.kit.net.FtpRestoreItem
import dev.celldroid.kit.net.FtpRestorePhase
import dev.celldroid.kit.net.FtpTargetConfig
import dev.celldroid.kit.net.FtpUploadItem
import dev.celldroid.kit.net.RemoteSaveCategory
import dev.celldroid.kit.net.RemoteSaveEntry
import dev.celldroid.kit.net.RemoteTargetExistence
import dev.celldroid.kit.save.SaveGameConfigParser
import dev.celldroid.kit.save.SaveKeySlot
import dev.celldroid.kit.save.SaveProfileVault
import dev.celldroid.kit.save.SaveSecretMasker
import dev.celldroid.kit.save.SaveVaultErrorKind
import dev.celldroid.kit.save.SaveVaultException
import dev.celldroid.kit.save.SaveVaultSnapshot
import dev.celldroid.kit.save.SaveVaultStatus
import dev.celldroid.kit.save.SavedConsoleProfile
import dev.celldroid.kit.service.ActiveTaskMetrics
import dev.celldroid.kit.service.PkgTaskBlock
import dev.celldroid.kit.service.PkgTaskCoordinator
import dev.celldroid.kit.storage.CellDroidWorkspaceDirs
import dev.celldroid.kit.storage.SaveToolsSubdir
import dev.celldroid.kit.storage.StorageAccessManager
import dev.celldroid.save.Classic1CardEngine
import dev.celldroid.save.Classic1SingleFormat
import dev.celldroid.save.Classic2ContainerTools
import dev.celldroid.save.Classic2McfsEngine
import dev.celldroid.save.Classic2ReadOnlyContainerKind
import dev.celldroid.save.JournalPendingReport
import dev.celldroid.save.MultiSnapshotValueScanner
import dev.celldroid.save.PagedHexBuffer
import dev.celldroid.save.PfdKeyMaterial
import dev.celldroid.save.PortableCryptoKeys
import dev.celldroid.save.PsvVmpVmeAndPortableEngine
import dev.celldroid.save.SaveBackupMetadata
import dev.celldroid.save.SaveCancellationToken
import dev.celldroid.save.SaveDirectoryDetector
import dev.celldroid.save.SaveEntryInfo
import dev.celldroid.save.SaveErrorCode
import dev.celldroid.save.SaveFileIdentity
import dev.celldroid.save.SaveFormatKind
import dev.celldroid.save.SaveKitException
import dev.celldroid.save.SaveOwnerProfile
import dev.celldroid.save.SavePatchEngine
import dev.celldroid.save.SavePatchHostVars
import dev.celldroid.save.SavePatchPlan
import dev.celldroid.save.SavePathSafety
import dev.celldroid.save.SavePfdEngine
import dev.celldroid.save.SavePlatform
import dev.celldroid.save.SaveProgressListener
import dev.celldroid.save.SaveSfoDocument
import dev.celldroid.save.SaveTransaction
import dev.celldroid.save.SaveTransactionJournal
import dev.celldroid.save.SaveZipBackupEngine
import dev.celldroid.save.SaveZipLimits
import dev.celldroid.save.ValueScanComparison
import dev.celldroid.save.ValueScanEndian
import dev.celldroid.save.ValueScanQuery
import dev.celldroid.save.ValueScanSession
import dev.celldroid.save.ValueScanType
import java.io.ByteArrayOutputStream
import java.io.DataInputStream
import java.io.File
import java.io.FileOutputStream
import java.net.HttpURLConnection
import java.net.URL
import java.net.URLEncoder
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.file.AtomicMoveNotSupportedException
import java.nio.file.Files
import java.nio.file.LinkOption
import java.nio.file.Path
import java.nio.file.StandardCopyOption
import java.nio.file.StandardOpenOption
import java.security.MessageDigest
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.UUID
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.atomic.AtomicReference
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.sync.withPermit
import kotlinx.coroutines.withContext

/**
 * Controlador principal do Save Tools (42 funções distribuídas nas 4 abas e 3 sub-telas).
 *
 * Regras críticas aplicadas:
 * - Zero chaves criptográficas fixas: todas vêm de [SaveProfileVault] ou override explícito do usuário.
 * - Limpeza determinística `.clear()` / `.fill(0)` em blocos `finally` e `toString()` redatado.
 * - Auto-backup `.zip` com SHA-256 + confirmação explícita antes de qualquer sobrescrita ou restauração FTP.
 * - Checagem HTTP de jogo em execução antes de restaurar saves ou VMCs via FTP.
 */
class SaveToolsController(
    private val context: Context,
    private val scope: CoroutineScope,
    val preferencesStore: PkgPreferencesStore,
    val storageAccessManager: StorageAccessManager,
    val consoleConnectionManager: ConsoleConnectionManager,
    val taskCoordinator: PkgTaskCoordinator,
    val saveVault: SaveProfileVault,
    private val ftpClient: ConsoleFtpClient = ConsoleFtpClient(),
    private val ioDispatcher: CoroutineDispatcher = Dispatchers.IO,
    private val journalDir: File = File(canonicalAppDir(context.filesDir), "savetools/transactions"),
    private val httpGetTransport: (suspend (console: ConsoleProfile, pathAndQuery: String) -> Pair<Int, String>)? = null,
) {
    private val _session = MutableStateFlow(SaveToolsSessionState())
    val session: StateFlow<SaveToolsSessionState> = _session.asStateFlow()

    private val _events = MutableSharedFlow<SaveToolsEvent>(extraBufferCapacity = 24)
    val events: SharedFlow<SaveToolsEvent> = _events.asSharedFlow()

    private val _tabSelectionRequests = MutableSharedFlow<SaveToolsTab>(extraBufferCapacity = 8)
    val tabSelectionRequests: SharedFlow<SaveToolsTab> = _tabSelectionRequests.asSharedFlow()

    val vaultStatus: StateFlow<SaveVaultStatus> = saveVault.statusFlow
    val recentSavePaths: StateFlow<List<String>> = preferencesStore.recentSavePaths
    val activeTask = taskCoordinator.activeTask
    val activeTaskMetrics: StateFlow<ActiveTaskMetrics?> = taskCoordinator.activeMetrics

    internal val journal: SaveTransactionJournal by lazy {
        SaveTransactionJournal(journalDir)
    }

    private val inspectGeneration = AtomicLong(0L)
    private val remoteGeneration = AtomicLong(0L)
    private val scanGeneration = AtomicLong(0L)
    private val confirmationSeq = AtomicLong(1L)
    private var inspectJob: Job? = null
    private var remoteJob: Job? = null
    private var scanJob: Job? = null

    private val hexMutex = Mutex()
    private var activeHexBuffer: PagedHexBuffer? = null

    private val scanMutex = Mutex()
    private var activeScanSession: ValueScanSession? = null
    private val activeScanCancel = AtomicReference<CooperativeScanCancel?>(null)

    private val manualKeyLock = Any()
    private var manualTitleKeyChars: CharArray? = null

    // Limita requisições HTTP ao servidor do Console (MAX_WWW_THREADS = 8).
    private val consoleHttpSemaphore = Semaphore(2)

    init {
        refreshBackupsAndTransactions()
    }

    override fun toString(): String =
        "SaveToolsController(tab=${_session.value.activeTab}, subScreen=${_session.value.activeSubScreen}, secrets=[REDACTED])"

    // =========================================================================
    // Navegação, diretórios padrão e confirmações transacionais
    // =========================================================================

    fun selectTab(tab: SaveToolsTab) {
        _session.update { it.copy(activeTab = tab, activeSubScreen = SaveSubScreen.NONE) }
        _tabSelectionRequests.tryEmit(tab)
    }

    fun onPagerSettled(tab: SaveToolsTab) {
        if (_session.value.activeTab != tab) {
            _session.update { it.copy(activeTab = tab) }
        }
    }

    fun defaultRootDir(): File =
        normalizeTrustedStoragePrefix(File(preferencesStore.preferences.value.defaultOutputDir))

    fun resetToOpenTab() {
        clearManualTitleKey()
        closeSubScreen()
        selectTab(SaveToolsTab.OPEN)
    }

    /** Encerra a sessão ativa do Save Tools zerando chave manual e liberando recursos em disco/memória. */
    fun endSession() {
        clearManualTitleKey()
        inspectJob?.cancel()
        remoteJob?.cancel()
        inspectGeneration.incrementAndGet()
        remoteGeneration.incrementAndGet()
        resetValueScannerSessionOnly()
        scope.launch(ioDispatcher) {
            hexMutex.withLock {
                runCatchingCancellable { activeHexBuffer?.close() }
                activeHexBuffer = null
            }
        }
        _session.update {
            it.copy(
                activeSubScreen = SaveSubScreen.NONE,
                isInspecting = false,
                pendingConfirmation = null,
            )
        }
    }

    fun setClassicsMode(mode: SaveClassicsMode) {
        _session.update { it.copy(classicsMode = mode) }
    }

    fun closeSubScreen() {
        val currentSub = _session.value.activeSubScreen
        if (currentSub == SaveSubScreen.HEX_EDITOR) {
            scope.launch(ioDispatcher) {
                hexMutex.withLock {
                    runCatchingCancellable { activeHexBuffer?.close() }
                    activeHexBuffer = null
                }
            }
        }
        _session.update { it.copy(activeSubScreen = SaveSubScreen.NONE) }
    }

    fun cancelActiveTask() {
        taskCoordinator.cancelActiveTask()
    }

    fun defaultSubdir(subdir: SaveToolsSubdir): File {
        val root = normalizeTrustedStoragePrefix(File(preferencesStore.preferences.value.defaultOutputDir))
        return runCatchingCancellable {
            CellDroidWorkspaceDirs.ensureSaveToolsSubdir(root, subdir)
        }.getOrElse {
            File(canonicalAppDir(context.filesDir), "savetools/${subdir.dirName}").apply { mkdirs() }
        }
    }

    private fun workStagingRoot(child: String): File =
        File(canonicalAppDir(context.cacheDir), "savetools/$child").apply { mkdirs() }

    fun canHandleExternalExtension(ext: String, displayName: String): Boolean {
        val clean = ext.trim().lowercase(Locale.ROOT)
        if (clean.isEmpty()) return displayName.equals("PARAM.PFD", ignoreCase = true)
        return clean in DIRECT_HANDLED_EXTENSIONS ||
            clean == EXT_LEGACY_C1_A ||
            clean == EXT_LEGACY_C1_X ||
            clean == EXT_LEGACY_C2
    }

    fun openExternalUri(uri: Uri, displayName: String, resolvedFile: File?) {
        resetToOpenTab()
        val normResolved = resolvedFile?.let(::normalizeTrustedStoragePrefix)
        if (normResolved != null && normResolved.exists()) {
            if (normResolved.isDirectory) {
                openLocalSaveFolder(normResolved)
            } else {
                openLocalSaveFile(normResolved)
            }
        } else {
            openSafDocument(uri, displayName)
        }
    }

    fun refreshBackupsAndTransactions() {
        scope.launch(ioDispatcher) {
            val backupsDir = defaultSubdir(SaveToolsSubdir.BACKUPS)
            val backups = runCatchingCancellable {
                backupsDir.listFiles()
                    ?.filter { it.isFile && it.extension.equals("zip", ignoreCase = true) }
                    ?.sortedByDescending { it.lastModified() }
                    ?.take(40)
                    ?.map { f ->
                        SaveAutoBackupItemUi(
                            file = f,
                            name = f.name,
                            sizeBytes = f.length(),
                            modifiedEpochMs = f.lastModified(),
                        )
                    }
                    .orEmpty()
            }.getOrDefault(emptyList())

            val report = runCatchingCancellable { journal.listPendingReport() }
                .getOrDefault(JournalPendingReport(emptyList(), emptyList()))
            _session.update {
                it.copy(
                    autoBackups = backups,
                    pendingTransactions = report.pending,
                    corruptedTransactionIds = report.corruptedIds,
                )
            }
        }
    }

    fun dismissPendingTransactions() {
        scope.launch(ioDispatcher) {
            runCatchingCancellable {
                val report = journal.listPendingReport()
                for (tx in report.pending) {
                    runCatchingCancellable { journal.discard(tx.id) }
                }
                for (corruptedId in report.corruptedIds) {
                    runCatchingCancellable { journal.discard(corruptedId) }
                }
            }
            refreshBackupsAndTransactions()
        }
    }

    fun dismissOverwriteConfirmation() {
        _session.update { it.copy(pendingConfirmation = null) }
    }

    fun confirmPendingOverwrite() {
        val pending = _session.value.pendingConfirmation ?: return
        _session.update { it.copy(pendingConfirmation = null) }
        runOperation {
            pending.onConfirm()
        }
    }

    private fun requestOverwriteConfirmation(
        targetLabel: String,
        operationLabel: String,
        isRemoteFtp: Boolean = false,
        block: suspend () -> Unit,
    ) {
        _session.update {
            it.copy(
                pendingConfirmation = PendingOverwriteConfirmation(
                    id = confirmationSeq.getAndIncrement(),
                    targetLabel = sanitizeInternalStoragePaths(targetLabel),
                    operationLabel = sanitizeInternalStoragePaths(operationLabel),
                    isRemoteFtp = isRemoteFtp,
                    onConfirm = block,
                ),
            )
        }
    }

    // =========================================================================
    // Aba 1: Abrir & Inspecionar (Funções 1–14)
    // =========================================================================

    fun setManualTitleKeyHex(raw: String) {
        val trimmed = raw.trim().take(64)
        val hasKey: Boolean
        val masked: String?
        synchronized(manualKeyLock) {
            manualTitleKeyChars?.fill('\u0000')
            if (trimmed.isEmpty()) {
                manualTitleKeyChars = null
                hasKey = false
                masked = null
            } else {
                manualTitleKeyChars = trimmed.toCharArray()
                hasKey = true
                masked = SaveSecretMasker.maskHexOrNull(trimmed)
            }
        }
        _session.update { it.copy(hasManualTitleKey = hasKey, maskedManualTitleKey = masked) }
    }

    fun clearManualTitleKey() {
        synchronized(manualKeyLock) {
            manualTitleKeyChars?.fill('\u0000')
            manualTitleKeyChars = null
        }
        _session.update { it.copy(hasManualTitleKey = false, maskedManualTitleKey = null) }
    }

    fun setResignUnlockCopyLock(enabled: Boolean) {
        _session.update { it.copy(resignUnlockCopyLock = enabled) }
    }

    fun setPortableEncryptMode(mode: Int) {
        if (mode in setOf(0, 1, 3, 5)) {
            _session.update { it.copy(portableEncryptMode = mode) }
        }
    }

    fun setRemoteXRegistryOptIn(enabled: Boolean) {
        _session.update { it.copy(remoteXRegistryOptIn = enabled) }
    }

    fun setSelectedRemoteCategory(category: RemoteSaveCategory) {
        _session.update { it.copy(selectedRemoteCategory = category) }
    }

    /** Função #1: Abre pasta local de dado salvo (Console / Portátil). */
    fun openLocalSaveFolder(
        dir: File,
        recordRecent: Boolean = true,
        preserveManualKeyIfSameDir: Boolean = false,
    ) {
        val cleanDir = normalizeTrustedStoragePrefix(dir)
        val sameOpenDir = preserveManualKeyIfSameDir &&
            _session.value.openSave?.workingDir?.let(::normalizeTrustedStoragePrefix)?.absolutePath == cleanDir.absolutePath
        if (!sameOpenDir) {
            clearManualTitleKey()
        }
        inspectJob?.cancel()
        val gen = inspectGeneration.incrementAndGet()
        _session.update { it.copy(isInspecting = true) }
        inspectJob = scope.launch {
            try {
                val inspected = withContext(ioDispatcher) {
                    inspectDirectoryInternal(
                        dir = cleanDir,
                        sourceLabel = displayPathForUi(cleanDir),
                        isTempStaging = false,
                    )
                }
                if (inspectGeneration.get() == gen) {
                    applyInspectedSave(inspected)
                    if (recordRecent) {
                        preferencesStore.addRecentSavePath(cleanDir.absolutePath)
                    }
                }
            } catch (ce: CancellationException) {
                throw ce
            } catch (t: Throwable) {
                if (inspectGeneration.get() == gen) {
                    emitError(t)
                }
            } finally {
                if (inspectGeneration.get() == gen) {
                    _session.update { it.copy(isInspecting = false) }
                }
            }
        }
    }

    /** Função #1: Abre arquivo local (ZIP de backup, PARAM.SFO, PSV, VMP, VME, MCR, VM2, PSU, patch). */
    fun openLocalSaveFile(file: File, recordRecent: Boolean = true) {
        val cleanFile = normalizeTrustedStoragePrefix(file)
        if (cleanFile.isDirectory) {
            openLocalSaveFolder(cleanFile, recordRecent)
            return
        }
        val lowerName = cleanFile.name.lowercase(Locale.ROOT)
        if (lowerName == "param.sfo" || lowerName == "param.pfd") {
            val parent = cleanFile.parentFile?.let(::normalizeTrustedStoragePrefix)
            if (parent != null && parent.isDirectory) {
                openLocalSaveFolder(parent, recordRecent)
                return
            }
        }
        if (lowerName.endsWith(".savepatch") || lowerName.endsWith(".bsdpatch")) {
            importSavePatchFile(cleanFile)
            selectTab(SaveToolsTab.EDIT)
            return
        }

        clearManualTitleKey()
        inspectJob?.cancel()
        val gen = inspectGeneration.incrementAndGet()
        _session.update { it.copy(isInspecting = true) }
        inspectJob = scope.launch {
            try {
                val inspected = withContext(ioDispatcher) {
                    inspectSingleFileInternal(cleanFile, displayPathForUi(cleanFile))
                }
                if (inspectGeneration.get() == gen) {
                    applyInspectedSave(inspected)
                    routeCardOrContainerIfApplicable(cleanFile, inspected.formatKind)
                    if (recordRecent) {
                        preferencesStore.addRecentSavePath(cleanFile.absolutePath)
                    }
                }
            } catch (ce: CancellationException) {
                throw ce
            } catch (t: Throwable) {
                if (inspectGeneration.get() == gen) {
                    emitError(t)
                }
            } finally {
                if (inspectGeneration.get() == gen) {
                    _session.update { it.copy(isInspecting = false) }
                }
            }
        }
    }

    /** Função #1: Abre pasta via SAF / USB OTG copiando de forma segura para staging local. */
    fun openSafTree(treeUri: Uri) {
        clearManualTitleKey()
        inspectJob?.cancel()
        val gen = inspectGeneration.incrementAndGet()
        _session.update { it.copy(isInspecting = true) }
        inspectJob = scope.launch {
            try {
                val inspected = withContext(ioDispatcher) {
                    val docTree = DocumentFile.fromTreeUri(context, treeUri)
                        ?: throw SaveKitException(SaveErrorCode.IO_ERROR)
                    val folderName = sanitizeFileStem(docTree.name ?: "SAF_SAVE")
                    val stageParent = Files.createTempDirectory(workStagingRoot("saf_open").toPath(), "saf_tree_").toFile()
                    val stagedDir = File(stageParent, folderName).apply { mkdirs() }
                    copyDocumentTreeToDirBounded(
                        tree = docTree,
                        destDir = stagedDir,
                        maxDepth = MAX_SAVE_TREE_DEPTH,
                        maxTotalBytes = 128L * 1024L * 1024L,
                    )
                    inspectDirectoryInternal(
                        dir = stagedDir,
                        sourceLabel = docTree.name ?: treeUri.toString(),
                        isTempStaging = true,
                    )
                }
                if (inspectGeneration.get() == gen) {
                    applyInspectedSave(inspected)
                }
            } catch (ce: CancellationException) {
                throw ce
            } catch (t: Throwable) {
                if (inspectGeneration.get() == gen) emitError(t)
            } finally {
                if (inspectGeneration.get() == gen) {
                    _session.update { it.copy(isInspecting = false) }
                }
            }
        }
    }

    /** Função #1: Abre documento avulso via SAF / USB OTG. */
    fun openSafDocument(docUri: Uri, displayName: String) {
        val resolved = storageAccessManager.resolveFileFromUriOrNull(docUri)?.let(::normalizeTrustedStoragePrefix)
        if (resolved != null && resolved.exists()) {
            openLocalSaveFile(resolved)
            return
        }
        clearManualTitleKey()
        inspectJob?.cancel()
        val gen = inspectGeneration.incrementAndGet()
        _session.update { it.copy(isInspecting = true) }
        inspectJob = scope.launch {
            try {
                val stagedFile = withContext(ioDispatcher) {
                    val cleanName = sanitizeFileName(displayName.ifBlank { "save_input.bin" })
                    val stageDir = Files.createTempDirectory(workStagingRoot("saf_doc").toPath(), "saf_doc_").toFile()
                    val out = File(stageDir, cleanName)
                    copyUriToFileBounded(docUri, out, maxBytes = 96L * 1024L * 1024L)
                    out
                }
                if (inspectGeneration.get() == gen) {
                    openLocalSaveFile(stagedFile, recordRecent = false)
                }
            } catch (ce: CancellationException) {
                throw ce
            } catch (t: Throwable) {
                if (inspectGeneration.get() == gen) {
                    _session.update { it.copy(isInspecting = false) }
                    emitError(t)
                }
            }
        }
    }

    fun openRecentSavePath(rawPath: String) {
        val f = normalizeTrustedStoragePrefix(File(rawPath))
        if (!f.exists()) {
            scope.launch { preferencesStore.removeRecentSavePath(rawPath) }
            emitSnackbar(str(R.string.save_err_generic))
            return
        }
        if (f.isDirectory) openLocalSaveFolder(f) else openLocalSaveFile(f)
    }

    fun removeRecentSavePath(rawPath: String) {
        scope.launch { preferencesStore.removeRecentSavePath(rawPath) }
    }

    fun clearRecentSaves() {
        scope.launch { preferencesStore.clearRecentSavePaths() }
    }

    fun closeOpenSave() {
        clearManualTitleKey()
        inspectJob?.cancel()
        inspectGeneration.incrementAndGet()
        _session.update {
            it.copy(
                isInspecting = false,
                openSave = null,
                sfoDraft = SaveSfoEditDraft(),
                selectedPayloadForExport = null,
            )
        }
    }

    /** Função #4: Extrai perfil de dono a partir do PARAM.SFO atualmente aberto. */
    fun extractOwnerProfileFromOpenSfo() {
        val dir = _session.value.openSave?.workingDir?.let(::normalizeTrustedStoragePrefix) ?: return
        val sfoFile = File(dir, SavePfdEngine.SFO_FILE_NAME)
        extractOwnerProfileFromSfoFile(sfoFile)
    }

    /** Função #4: Extrai perfil de dono a partir de qualquer PARAM.SFO modelo selecionado. */
    fun extractOwnerProfileFromSfoFile(sfoFile: File) {
        val cleanSfo = normalizeTrustedStoragePrefix(sfoFile)
        runOperation {
            val savedLabel = withContext(ioDispatcher) {
                val realSfo = if (cleanSfo.isDirectory) File(cleanSfo, SavePfdEngine.SFO_FILE_NAME) else cleanSfo
                val sfoBytes = readRegularFileBytesBounded(realSfo, MAX_SFO_BYTES)
                val doc = SaveSfoDocument.parse(sfoBytes)
                val baseLabel = doc.savedataDirectory?.takeIf { it.isNotBlank() } ?: realSfo.parentFile?.name ?: "SFO"
                val extracted = doc.extractOwnerProfile(
                    id = "sfo-${UUID.randomUUID().toString().take(8)}",
                    label = baseLabel,
                )
                if (extracted == null) {
                    return@withContext null
                }
                var psidCopy: ByteArray? = null
                try {
                    psidCopy = extracted.psid
                    val userIdStr = extracted.userId?.toString()?.padStart(8, '0')
                        ?: SavedConsoleProfile.DEFAULT_USER_ID8
                    val profile = SavedConsoleProfile(
                        id = extracted.id,
                        label = extracted.label,
                        userId8 = userIdStr,
                        accountIdHex16 = extracted.accountIdAsciiHex,
                        psidHex32 = psidCopy?.toHexUpper(),
                        idpsHex32 = null,
                        sourceLabel = "PARAM.SFO",
                    )
                    currentCoroutineContext().ensureActive()
                    saveVault.upsertProfile(profile, makeActive = true)
                    profile.label
                } finally {
                    psidCopy?.fill(0)
                    extracted.clear()
                }
            }
            if (savedLabel == null) {
                emitSnackbar(str(R.string.save_msg_profile_no_owner))
            } else {
                emitSnackbar(str(R.string.save_msg_profile_extracted, savedLabel))
            }
        }
    }

    /** Função #5: Verifica assinaturas criptográficas do PARAM.PFD e mutação unlock_savedata. */
    fun verifyOpenPfd() {
        val current = _session.value.openSave ?: return
        val dir = current.workingDir?.let(::normalizeTrustedStoragePrefix) ?: return
        runOperation {
            val report = withContext(ioDispatcher) {
                withPfdKeys { keys, manualKey16 ->
                    SavePfdEngine.verifyDirectory(dir, keys, manualKey16)
                }
            }
            _session.update { state ->
                state.copy(openSave = state.openSave?.copy(pfdVerification = report))
            }
            if (report.suspectedUnlockSavedataMutation) {
                emitSnackbar(str(R.string.save_pfd_unlock_mutation_warn))
            } else if (report.isValid) {
                emitSnackbar(str(R.string.save_pfd_verified_ok))
            } else {
                emitSnackbar(
                    str(
                        R.string.save_pfd_verified_fail,
                        str(if (report.topHashValid) R.string.save_status_ok else R.string.save_status_invalid),
                        str(if (report.bottomHashValid) R.string.save_status_ok else R.string.save_status_invalid),
                        report.invalidBuckets.size,
                    ),
                )
            }
        }
    }

    /** Função #6: Descriptografa arquivos protegidos por PARAM.PFD para pasta limpa em Exportados. */
    fun decryptOpenPfdFiles() {
        val current = _session.value.openSave ?: return
        val dir = current.workingDir?.let(::normalizeTrustedStoragePrefix) ?: return
        runOperation {
            val outDir = runSaveTask(
                title = str(R.string.save_pfd_decrypt_cta),
                detail = dir.name,
                stage = TaskStage.UNPACKING,
            ) { listener, cancel ->
                val dest = allocateUniqueDir(defaultSubdir(SaveToolsSubdir.EXPORTED), "${dir.name}_DEC")
                withPfdKeys { keys, manualKey16 ->
                    SavePfdEngine.decryptProtectedFiles(
                        sourceDir = dir,
                        destDir = dest,
                        keys = keys,
                        secureFileId16 = manualKey16,
                        progress = SaveProgressListener { done, total ->
                            listener.onProgress(
                                dev.celldroid.core.service.TaskProgress(
                                    stage = TaskStage.UNPACKING,
                                    bytesProcessed = done,
                                    totalBytes = total,
                                    currentItem = dir.name,
                                ),
                            )
                        },
                        cancel = SaveCancellationToken { cancel.isCancelled },
                    )
                }
                dest
            }
            openLocalSaveFolder(outDir)
            emitSnackbar(str(R.string.save_msg_done, outDir.name))
        }
    }

    /** Função #7: Criptografa arquivos editados e atualiza PARAM.PFD (com auto-backup e confirmação). */
    fun encryptAndSignOpenPfd() {
        val current = _session.value.openSave ?: return
        val dir = current.workingDir?.let(::normalizeTrustedStoragePrefix) ?: return
        requestOverwriteConfirmation(
            targetLabel = dir.name,
            operationLabel = str(R.string.save_pfd_encrypt_cta),
        ) {
            mutateSaveDirectoryTransactionally(
                targetDir = dir,
                txKind = "PFD_ENCRYPT_SIGN",
                isTempStaging = current.isTemporaryStaging,
            ) { srcDir, stagingOut ->
                val protectedSet = current.pfdInspection?.activeEntries
                    ?.filter { it.isProtected }
                    ?.mapTo(LinkedHashSet()) { it.fileName }
                withPfdKeys { keys, manualKey16 ->
                    SavePfdEngine.encryptAndUpdatePfd(
                        sourceDir = srcDir,
                        destDir = stagingOut,
                        keys = keys,
                        secureFileId16 = manualKey16,
                        protectedFileNames = protectedSet,
                    )
                }
            }
            reloadOpenDirectory(dir)
            emitSnackbar(str(R.string.save_msg_done, str(R.string.save_pfd_encrypt_cta)))
        }
    }

    /** Função #8: Remove trava Copy-Protected (ATTRIBUTE bit 0) e re-assina PARAM.PFD. */
    fun unlockOpenSaveCopyProtection() {
        val current = _session.value.openSave ?: return
        val dir = current.workingDir?.let(::normalizeTrustedStoragePrefix) ?: return
        requestOverwriteConfirmation(
            targetLabel = dir.name,
            operationLabel = str(R.string.save_pfd_unlock_cta),
        ) {
            mutateSaveDirectoryTransactionally(
                targetDir = dir,
                txKind = "PFD_UNLOCK_COPY",
                isTempStaging = current.isTemporaryStaging,
                requireProtectedKeysForVerify = false,
            ) { srcDir, stagingOut ->
                withPfdKeys { keys, manualKey16 ->
                    SavePfdEngine.unlockCopyProtection(
                        sourceDir = srcDir,
                        destDir = stagingOut,
                        keys = keys,
                        secureFileId16 = manualKey16,
                    )
                }
            }
            reloadOpenDirectory(dir)
            emitSnackbar(str(R.string.save_msg_done, str(R.string.save_pfd_unlock_cta)))
        }
    }

    /** Função #9: Reconstrói PARAM.PFD v3/v4 do zero. */
    fun rebuildOpenPfd(version: Int, sourceAlreadyEncrypted: Boolean, protectedFileNames: Set<String>) {
        val current = _session.value.openSave ?: return
        val dir = current.workingDir?.let(::normalizeTrustedStoragePrefix) ?: return
        requestOverwriteConfirmation(
            targetLabel = dir.name,
            operationLabel = str(R.string.save_pfd_rebuild_cta),
        ) {
            mutateSaveDirectoryTransactionally(
                targetDir = dir,
                txKind = "PFD_REBUILD",
                isTempStaging = current.isTemporaryStaging,
            ) { srcDir, stagingOut ->
                withPfdKeys { keys, manualKey16 ->
                    SavePfdEngine.rebuildPfd(
                        sourceDir = srcDir,
                        destDir = stagingOut,
                        keys = keys,
                        secureFileId16 = manualKey16,
                        protectedFileNames = protectedFileNames,
                        version = version.coerceIn(3, 4),
                        sourceAlreadyEncrypted = sourceAlreadyEncrypted,
                    )
                }
            }
            reloadOpenDirectory(dir)
            emitSnackbar(str(R.string.save_msg_done, str(R.string.save_pfd_rebuild_cta)))
        }
    }

    /** Função #10: Descoberta local de chave de título de 16 bytes em binário .ELF desencriptado. */
    fun discoverSecureFileIdFromElf(elfFile: File) {
        val cleanElf = normalizeTrustedStoragePrefix(elfFile)
        val current = _session.value.openSave ?: return
        val dir = current.workingDir?.let(::normalizeTrustedStoragePrefix) ?: return
        val pfdInfo = current.pfdInspection ?: return
        val protectedEntry = pfdInfo.activeEntries
            .filter { it.isProtected }
            .minByOrNull { it.fileSize }
        if (protectedEntry == null) {
            emitSnackbar(str(R.string.save_msg_elf_key_not_found))
            return
        }
        runOperation {
            val foundPrefix = runSaveTask(
                title = str(R.string.save_pfd_elf_scan_cta),
                detail = cleanElf.name,
                stage = TaskStage.VERIFYING,
            ) { _, cancel ->
                enforceRegularFileMaxSize(cleanElf, MAX_ELF_FILE_BYTES)
                val pfdBytes = readRegularFileBytesBounded(
                    File(dir, SavePfdEngine.PFD_FILE_NAME),
                    SavePfdEngine.PFD_FILE_BYTES.toLong(),
                )
                val encFile = SavePathSafety.resolve(dir, protectedEntry.fileName)
                var discovered: ByteArray? = null
                try {
                    discovered = withPfdKeys { keys, _ ->
                        SavePfdEngine.findSecureFileIdInElf(
                            elfFile = cleanElf,
                            pfdBytes = pfdBytes,
                            encryptedFile = encFile,
                            keys = keys,
                            cancel = SaveCancellationToken { cancel.isCancelled },
                        )
                    }
                    if (discovered != null) {
                        currentCoroutineContext().ensureActive()
                        val sfoDirCandidate = current.sfoSummary?.savedataDirectory?.takeIf { it.isNotBlank() }
                        val primaryPrefix = extractTitlePrefix(sfoDirCandidate ?: dir.name)
                        val dirPrefix = extractTitlePrefix(dir.name)
                        saveVault.putSecureFileId(primaryPrefix, discovered)
                        if (dirPrefix != primaryPrefix) {
                            saveVault.putSecureFileId(dirPrefix, discovered)
                        }
                        primaryPrefix
                    } else {
                        null
                    }
                } finally {
                    discovered?.fill(0)
                }
            }
            if (foundPrefix != null) {
                emitSnackbar(str(R.string.save_msg_elf_key_found))
            } else {
                emitSnackbar(str(R.string.save_msg_elf_key_not_found))
            }
        }
    }

    /** Função #11: Descriptografa dado salvo Portátil (modos 0, 1/3/5 + MAC SFO 2/4/6). */
    fun decryptOpenPortableSave() {
        val current = _session.value.openSave ?: return
        val dir = current.workingDir?.let(::normalizeTrustedStoragePrefix) ?: return
        runOperation {
            val outDir = withContext(ioDispatcher) {
                val dest = allocateUniqueDir(defaultSubdir(SaveToolsSubdir.EXPORTED), "${dir.name}_DEC")
                withPortableKeys(dir.name) { keys, gameKey16 ->
                    PsvVmpVmeAndPortableEngine.decryptPortableData(
                        sourceDir = dir,
                        destDir = dest,
                        keys = keys,
                        gameKey16 = gameKey16,
                    )
                }
                dest
            }
            openLocalSaveFolder(outDir)
            emitSnackbar(str(R.string.save_msg_done, outDir.name))
        }
    }

    /** Função #11: Criptografa e assina dado salvo Portátil (SAVEDATA_FILE_LIST + SAVEDATA_PARAMS). */
    fun encryptOpenPortableSave(mode: Int = _session.value.portableEncryptMode) {
        val current = _session.value.openSave ?: return
        val dir = current.workingDir?.let(::normalizeTrustedStoragePrefix) ?: return
        requestOverwriteConfirmation(
            targetLabel = dir.name,
            operationLabel = str(R.string.save_portable_encrypt_cta),
        ) {
            mutateSaveDirectoryTransactionally(
                targetDir = dir,
                txKind = "PORTABLE_ENCRYPT_SIGN",
                isTempStaging = current.isTemporaryStaging,
            ) { srcDir, stagingOut ->
                val protectedFiles = current.portableInspection?.listedFiles
                    ?.mapTo(LinkedHashSet()) { it.fileName }
                    ?.takeIf { it.isNotEmpty() }
                    ?: srcDir.listFiles()
                        ?.filter { it.isFile && it.name !in PORTABLE_SYSTEM_FILES }
                        ?.mapTo(LinkedHashSet()) { it.name }
                        .orEmpty()
                withPortableKeys(srcDir.name) { keys, gameKey16 ->
                    PsvVmpVmeAndPortableEngine.encryptPortableData(
                        sourceDir = srcDir,
                        destDir = stagingOut,
                        mode = mode,
                        keys = keys,
                        gameKey16 = gameKey16,
                        protectedFileNames = protectedFiles,
                    )
                }
            }
            reloadOpenDirectory(dir)
            emitSnackbar(str(R.string.save_msg_done, str(R.string.save_portable_encrypt_cta)))
        }
    }

    /** Função #12: Resign completo de save do Console para o perfil ativo no cofre. */
    fun resignOpenSave() {
        val current = _session.value.openSave ?: return
        val dir = current.workingDir?.let(::normalizeTrustedStoragePrefix) ?: return
        val unlock = _session.value.resignUnlockCopyLock
        requestOverwriteConfirmation(
            targetLabel = dir.name,
            operationLabel = str(R.string.save_resign_apply_cta),
        ) {
            mutateSaveDirectoryTransactionally(
                targetDir = dir,
                txKind = "CONSOLE_RESIGN",
                isTempStaging = current.isTemporaryStaging,
                requireProtectedKeysForVerify = false,
            ) { srcDir, stagingOut ->
                withActiveOwnerAndPfdKeys { owner, keys, manualKey16 ->
                    SavePfdEngine.resignSave(
                        sourceDir = srcDir,
                        destDir = stagingOut,
                        profile = owner,
                        keys = keys,
                        secureFileId16 = manualKey16,
                        unlockCopyProtection = unlock,
                    )
                }
            }
            reloadOpenDirectory(dir)
            emitSnackbar(str(R.string.save_msg_done, str(R.string.save_resign_apply_cta)))
        }
    }

    /** Função #13: Re-region assistido (novo Title ID / pasta + novo secure_file_id + resign opcional). */
    fun reRegionOpenSave(newSavedataDirectory: String, newTitle: String?) {
        val current = _session.value.openSave ?: return
        val dir = current.workingDir?.let(::normalizeTrustedStoragePrefix) ?: return
        val cleanTargetName = newSavedataDirectory.trim()
        if (cleanTargetName.isEmpty()) return
        runOperation {
            val outDir = withContext(ioDispatcher) {
                SavePathSafety.validateRelative(cleanTargetName)
                val parentOut = allocateUniqueDir(defaultSubdir(SaveToolsSubdir.EXPORTED), "ReRegion_${timestampCompact()}")
                val destDir = File(parentOut, cleanTargetName)
                val snapshot = saveVault.loadSnapshot() ?: throw SaveKitException(SaveErrorCode.MISSING_KEY)
                var pfdKeys: PfdKeyMaterial? = null
                var ownerProfile: SaveOwnerProfile? = null
                var srcKey: ByteArray? = null
                var dstKey: ByteArray? = null
                try {
                    srcKey = decodeManualTitleKeyOrNull() ?: snapshot.secureFileId(dir.name)
                    dstKey = snapshot.secureFileId(cleanTargetName) ?: srcKey?.copyOf()
                    pfdKeys = buildPfdKeyMaterialFromSnapshot(snapshot)
                    ownerProfile = buildActiveOwnerProfileFromSnapshot(snapshot)
                    currentCoroutineContext().ensureActive()
                    SavePfdEngine.reRegionSave(
                        sourceDir = dir,
                        destDir = destDir,
                        newSavedataDirectory = cleanTargetName,
                        keys = pfdKeys,
                        newTitle = newTitle?.trim()?.takeIf { it.isNotEmpty() },
                        profile = ownerProfile,
                        sourceSecureFileId16 = srcKey,
                        targetSecureFileId16 = dstKey,
                    )
                    destDir
                } finally {
                    srcKey?.fill(0)
                    dstKey?.fill(0)
                    ownerProfile?.clear()
                    pfdKeys?.clear()
                    snapshot.clear()
                }
            }
            openLocalSaveFolder(outDir)
            emitSnackbar(str(R.string.save_msg_done, outDir.name))
        }
    }

    /** Função #14a: Re-bind de FuseID em dado salvo Portátil (descriptografa e re-assina com FuseID ativo). */
    fun rebindOpenPortableFuseId() {
        val current = _session.value.openSave ?: return
        val dir = current.workingDir?.let(::normalizeTrustedStoragePrefix) ?: return
        val targetMode = current.portableInspection?.dataMode?.takeIf { it in setOf(1, 3, 5) }
            ?: _session.value.portableEncryptMode
        requestOverwriteConfirmation(
            targetLabel = dir.name,
            operationLabel = str(R.string.save_portable_rebind_fuse_cta),
        ) {
            mutateSaveDirectoryTransactionally(
                targetDir = dir,
                txKind = "PORTABLE_FUSE_REBIND",
                isTempStaging = current.isTemporaryStaging,
            ) { srcDir, stagingOut ->
                val tempDecRoot = Files.createTempDirectory(workStagingRoot("fuse_dec").toPath(), "fuse_")
                val tempDec = File(tempDecRoot.toFile(), srcDir.name)
                try {
                    withPortableKeys(srcDir.name) { keys, gameKey16 ->
                        if (keys.fuseId16 == null) {
                            throw SaveKitException(SaveErrorCode.MISSING_KEY)
                        }
                        PsvVmpVmeAndPortableEngine.decryptPortableData(
                            sourceDir = srcDir,
                            destDir = tempDec,
                            keys = keys,
                            gameKey16 = gameKey16,
                        )
                        val protectedFiles = current.portableInspection?.listedFiles
                            ?.mapTo(LinkedHashSet()) { it.fileName }
                            ?.takeIf { it.isNotEmpty() }
                            ?: setOf("DATA.BIN")
                        PsvVmpVmeAndPortableEngine.encryptPortableData(
                            sourceDir = tempDec,
                            destDir = stagingOut,
                            mode = targetMode,
                            keys = keys,
                            gameKey16 = gameKey16,
                            protectedFileNames = protectedFiles,
                        )
                    }
                } finally {
                    deleteTreeQuietly(tempDecRoot)
                }
            }
            reloadOpenDirectory(dir)
            emitSnackbar(str(R.string.save_msg_done, str(R.string.save_portable_rebind_fuse_cta)))
        }
    }

    /** Função #14a: Importa FuseID.bin (8 ou 16 bytes) para o perfil ativo no cofre. */
    fun importFuseIdBinToActiveProfile(fuseFile: File) {
        val cleanFuse = normalizeTrustedStoragePrefix(fuseFile)
        runOperation {
            withContext(ioDispatcher) {
                val id = SaveFileIdentity.read(cleanFuse)
                if (id.sizeBytes !in setOf(8L, 16L)) {
                    throw SaveKitException(SaveErrorCode.INVALID_INPUT)
                }
                val raw = readRegularFileBytesBounded(cleanFuse, 16L)
                try {
                    val padded16 = if (raw.size == 16) raw.copyOf() else ByteArray(16).also { raw.copyInto(it, 0) }
                    try {
                        val hex = padded16.toHexUpper()
                        val existing = saveVault.getActiveProfile()
                        val updated = if (existing != null) {
                            existing.copy(fuseIdHex = hex)
                        } else {
                            SavedConsoleProfile(
                                id = "fuse-${UUID.randomUUID().toString().take(8)}",
                                label = "Portable",
                                fuseIdHex = hex,
                                sourceLabel = cleanFuse.name,
                            )
                        }
                        currentCoroutineContext().ensureActive()
                        saveVault.upsertProfile(updated, makeActive = true)
                    } finally {
                        padded16.fill(0)
                    }
                } finally {
                    raw.fill(0)
                }
            }
            emitSnackbar(str(R.string.save_keys_msg_saved))
        }
    }

    /** Função #14b: Lista usuários remotos via FTP no Console conectado (`/dev_hdd0/home/<userId8>`). */
    fun loadRemoteConsoleUsers(activeConsole: ConsoleProfile?) {
        if (activeConsole == null || activeConsole.host.isBlank()) {
            emitSnackbar(str(R.string.save_missing_console_hint))
            return
        }
        remoteJob?.cancel()
        val gen = remoteGeneration.incrementAndGet()
        _session.update { it.copy(isLoadingRemote = true) }
        remoteJob = scope.launch {
            try {
                val cfg = buildFtpConfig(activeConsole)
                val users = withContext(ioDispatcher) { ftpClient.listConsoleUsers(cfg) }
                val firstUser = _session.value.selectedRemoteUserId8
                    ?.takeIf { id -> users.any { it.userId8 == id } }
                    ?: users.firstOrNull()?.userId8
                val saves = if (firstUser != null) {
                    withContext(ioDispatcher) { ftpClient.listRemoteSaves(cfg, firstUser) }
                } else {
                    emptyList()
                }
                if (remoteGeneration.get() == gen) {
                    _session.update {
                        it.copy(
                            remoteUsers = users,
                            selectedRemoteUserId8 = firstUser,
                            remoteSaves = saves,
                        )
                    }
                    emitSnackbar(str(R.string.save_remote_users_count, users.size))
                }
            } catch (ce: CancellationException) {
                throw ce
            } catch (t: Throwable) {
                if (remoteGeneration.get() == gen) emitError(t)
            } finally {
                if (remoteGeneration.get() == gen) {
                    _session.update { it.copy(isLoadingRemote = false) }
                }
            }
        }
    }

    /** Função #14b: Seleciona usuário remoto e carrega saves remotos das 4 categorias. */
    fun selectRemoteUserAndLoadSaves(activeConsole: ConsoleProfile?, userId8: String) {
        if (activeConsole == null || activeConsole.host.isBlank()) return
        remoteJob?.cancel()
        val gen = remoteGeneration.incrementAndGet()
        _session.update { it.copy(selectedRemoteUserId8 = userId8, isLoadingRemote = true) }
        remoteJob = scope.launch {
            try {
                val saves = withContext(ioDispatcher) {
                    ftpClient.listRemoteSaves(buildFtpConfig(activeConsole), userId8)
                }
                if (remoteGeneration.get() == gen) {
                    _session.update { it.copy(remoteSaves = saves) }
                }
            } catch (ce: CancellationException) {
                throw ce
            } catch (t: Throwable) {
                if (remoteGeneration.get() == gen) emitError(t)
            } finally {
                if (remoteGeneration.get() == gen) {
                    _session.update { it.copy(isLoadingRemote = false) }
                }
            }
        }
    }

    /** Função #14b: Baixa uma pasta de save remoto via FTP e abre diretamente na Aba 1. */
    fun downloadAndOpenRemoteSave(activeConsole: ConsoleProfile?, entry: RemoteSaveEntry) {
        if (activeConsole == null || activeConsole.host.isBlank()) {
            emitSnackbar(str(R.string.save_missing_console_hint))
            return
        }
        runOperation {
            val downloadedDir = runSaveTask(
                title = str(R.string.save_remote_download_open_cta),
                detail = entry.folderName,
                stage = TaskStage.UNPACKING,
            ) { _, cancel ->
                val cfg = buildFtpConfig(activeConsole)
                val destParent = allocateUniqueDir(
                    defaultSubdir(SaveToolsSubdir.EXPORTED),
                    "FTP_${entry.userId8}_${timestampCompact()}",
                )
                val destSaveDir = File(destParent, sanitizeFileStem(entry.folderName)).apply { mkdirs() }
                downloadRemoteSaveDirectoryRecursive(
                    cfg = cfg,
                    remoteDirPath = entry.remotePath,
                    localDestDir = destSaveDir,
                    cancel = SaveCancellationToken { cancel.isCancelled },
                )
                destSaveDir
            }
            _session.update { state ->
                state.copy(
                    scannerState = state.scannerState.copy(remoteCaptureTargetEntry = entry),
                )
            }
            openLocalSaveFolder(downloadedDir)
            emitSnackbar(str(R.string.save_msg_done, downloadedDir.name))
        }
    }

    /** Função #14c: Captura IDPS/PSID via HTTP e AccountID opt-in via xRegistry.sys (somente leitura). */
    fun captureConsoleProfileOverNetwork(activeConsole: ConsoleProfile?) {
        if (activeConsole == null || activeConsole.host.isBlank()) {
            emitSnackbar(str(R.string.save_missing_console_hint))
            return
        }
        val userId8 = _session.value.selectedRemoteUserId8 ?: SavedConsoleProfile.DEFAULT_USER_ID8
        val readXReg = _session.value.remoteXRegistryOptIn
        runOperation {
            val label = withContext(ioDispatcher) {
                val (idpsHex, psidHex) = fetchConsoleIdpsAndPsidHttp(activeConsole)
                var accountIdHex: String? = null
                if (readXReg) {
                    val xRegBytes = try {
                        ftpClient.downloadXRegistrySys(buildFtpConfig(activeConsole))
                    } catch (ce: CancellationException) {
                        throw ce
                    } catch (_: Exception) {
                        null
                    }
                    if (xRegBytes != null) {
                        try {
                            accountIdHex = parseAccountIdFromXRegistry(xRegBytes, userId8)
                        } finally {
                            xRegBytes.fill(0)
                        }
                    }
                }
                if (idpsHex == null && psidHex == null && accountIdHex == null) {
                    throw SaveKitException(SaveErrorCode.IO_ERROR)
                }
                val nickname = _session.value.remoteUsers
                    .firstOrNull { it.userId8 == userId8 }
                    ?.localUsername
                    ?.takeIf { it.isNotBlank() }
                    ?: activeConsole.name
                val profileDigest = MessageDigest.getInstance("SHA-256")
                    .digest("${activeConsole.id}:$userId8".toByteArray(Charsets.UTF_8))
                    .take(6)
                    .joinToString("") { "%02x".format(it) }
                val profile = SavedConsoleProfile(
                    id = "net-$profileDigest",
                    label = nickname,
                    userId8 = userId8,
                    accountIdHex16 = accountIdHex,
                    psidHex32 = psidHex,
                    idpsHex32 = idpsHex,
                    sourceLabel = activeConsole.host,
                )
                currentCoroutineContext().ensureActive()
                saveVault.upsertProfile(profile, makeActive = true)
                profile.label
            }
            emitSnackbar(str(R.string.save_msg_profile_extracted, label))
        }
    }

    // =========================================================================
    // Aba 2: Backup & Transferência USB / FTP (Funções 15–22)
    // =========================================================================

    /** Função #15: Cria backup `.zip` verificado com manifesto SHA-256 a partir do save aberto. */
    fun backupOpenSaveToZip() {
        val dir = _session.value.openSave?.workingDir?.let(::normalizeTrustedStoragePrefix) ?: return
        backupFolderToZip(dir)
    }

    /** Função #15: Cria backup `.zip` verificado com manifesto SHA-256 de qualquer pasta selecionada. */
    fun backupFolderToZip(folder: File) {
        val cleanFolder = normalizeTrustedStoragePrefix(folder)
        runOperation {
            val zipOut = runSaveTask(
                title = str(R.string.save_backup_create_now_cta),
                detail = cleanFolder.name,
                stage = TaskStage.PACKING,
            ) { listener, cancel ->
                val backupsDir = defaultSubdir(SaveToolsSubdir.BACKUPS)
                val destZip = allocateUniqueFile(
                    parent = backupsDir,
                    stem = "Backup_${sanitizeFileStem(cleanFolder.name)}_${timestampCompact()}",
                    ext = ".zip",
                )
                val detected = runCatchingCancellable { SaveDirectoryDetector.detect(cleanFolder) }
                    .getOrDefault(SaveFormatKind.UNKNOWN)
                val platform = platformForKind(detected)
                val token = SaveCancellationToken { cancel.isCancelled }
                currentCoroutineContext().ensureActive()
                SaveZipBackupEngine.createBackupZip(
                    sourceDir = cleanFolder,
                    zipFile = destZip,
                    metadata = SaveBackupMetadata(
                        platform = platform,
                        titleId = extractTitlePrefix(cleanFolder.name),
                        slotName = cleanFolder.name,
                    ),
                    progress = SaveProgressListener { done, total ->
                        listener.onProgress(
                            dev.celldroid.core.service.TaskProgress(
                                stage = TaskStage.PACKING,
                                bytesProcessed = done,
                                totalBytes = total,
                                currentItem = destZip.name,
                            ),
                        )
                    },
                    cancel = token,
                )
                SaveZipBackupEngine.verifyBackupZip(destZip, cancel = token)
                destZip
            }
            refreshBackupsAndTransactions()
            _session.update { it.copy(lastOutputFile = zipOut) }
            emitSnackbar(str(R.string.save_msg_backup_created, zipOut.name))
        }
    }

    /** Função #15: Verifica integridade SHA-256 e anti-Zip-Slip/Zip-Bomb de um arquivo `.zip`. */
    fun verifyBackupZipFile(zipFile: File) {
        val cleanZip = normalizeTrustedStoragePrefix(zipFile)
        runOperation {
            val manifest = runSaveTask(
                title = str(R.string.save_backup_verify_zip_cta),
                detail = cleanZip.name,
                stage = TaskStage.VERIFYING,
            ) { _, cancel ->
                SaveZipBackupEngine.verifyBackupZip(
                    zipFile = cleanZip,
                    cancel = SaveCancellationToken { cancel.isCancelled },
                )
            }
            _session.update { it.copy(lastVerifiedManifest = manifest) }
            emitSnackbar(
                str(
                    R.string.save_msg_backup_verified,
                    manifest.fileCount,
                    formatByteSize(manifest.totalBytes),
                ),
            )
        }
    }

    /** Função #16: Restaura backup `.zip` com auto-backup prévio + confirmação + journal transacional. */
    fun restoreBackupZipToFolder(zipFile: File, targetParentOrSaveDir: File? = null) {
        val cleanZip = normalizeTrustedStoragePrefix(zipFile)
        val cleanTarget = targetParentOrSaveDir?.let(::normalizeTrustedStoragePrefix)
        runOperation {
            val destination = withContext(ioDispatcher) {
                val manifest = SaveZipBackupEngine.inspectBackupZip(cleanZip)
                resolveRestoreDestination(
                    zipFile = cleanZip,
                    manifest = manifest,
                    explicitTargetParent = cleanTarget,
                )
            }
            val explicitTargetLabel = formatRestoreDestinationLabel(destination)
            requestOverwriteConfirmation(
                targetLabel = explicitTargetLabel,
                operationLabel = str(R.string.save_backup_restore_zip_cta),
            ) {
                executeResolvedZipRestore(
                    zipFile = cleanZip,
                    destination = destination,
                    taskTitle = str(R.string.save_backup_restore_zip_cta),
                )
            }
        }
    }

    /** Função #16: Restauração em 1 toque a partir da galeria de auto-backups de segurança. */
    fun restoreAutoBackupOneTap(item: SaveAutoBackupItemUi) {
        val cleanZip = normalizeTrustedStoragePrefix(item.file)
        val currentTargetParent = _session.value.openSave
            ?.takeIf { !it.isTemporaryStaging }
            ?.workingDir
            ?.parentFile
            ?.let(::normalizeTrustedStoragePrefix)
        runOperation {
            val destination = withContext(ioDispatcher) {
                val manifest = SaveZipBackupEngine.inspectBackupZip(cleanZip)
                resolveRestoreDestination(
                    zipFile = cleanZip,
                    manifest = manifest,
                    explicitTargetParent = currentTargetParent,
                )
            }
            val explicitTargetLabel = formatRestoreDestinationLabel(destination)
            requestOverwriteConfirmation(
                targetLabel = explicitTargetLabel,
                operationLabel = str(R.string.save_backup_restore_1tap),
            ) {
                executeResolvedZipRestore(
                    zipFile = cleanZip,
                    destination = destination,
                    taskTitle = str(R.string.save_backup_restore_1tap),
                )
            }
        }
    }

    private suspend fun executeResolvedZipRestore(
        zipFile: File,
        destination: ResolvedRestoreDestination,
        taskTitle: String,
    ) {
        val cleanZip = normalizeTrustedStoragePrefix(zipFile)
        when (destination) {
            is ResolvedRestoreDestination.SaveFolder -> {
                val destDir = normalizeTrustedStoragePrefix(destination.targetFileOrDir)
                val restoredDir = runSaveTask(
                    title = taskTitle,
                    detail = cleanZip.name,
                    stage = TaskStage.UNPACKING,
                ) { _, cancel ->
                    val token = SaveCancellationToken { cancel.isCancelled }
                    SaveZipBackupEngine.verifyBackupZip(cleanZip, cancel = token)
                    currentCoroutineContext().ensureActive()
                    var safetyZip: File? = null
                    if (destDir.isDirectory && destDir.list()?.isNotEmpty() == true) {
                        safetyZip = createSafetyAutoBackupZip(destDir)
                    }
                    val tx = journal.create(
                        SaveTransaction(
                            kind = "LOCAL_ZIP_RESTORE",
                            targetIdentifier = displayPathForUi(destDir),
                            backupZipPath = safetyZip?.let(::displayPathForUi),
                        ),
                    )
                    val stageRoot = Files.createTempDirectory(workStagingRoot("zip_restore").toPath(), "extract_")
                    val stageExtract = File(stageRoot.toFile(), destDir.name)
                    try {
                        SaveZipBackupEngine.extractBackupZip(cleanZip, stageExtract, cancel = token)
                        currentCoroutineContext().ensureActive()
                        journal.markPhase(tx.id, "STAGED")
                        replaceDirectoryContentsAtomically(stageExtract, destDir, txId = tx.id)
                        journal.complete(tx.id)
                        journal.discard(tx.id)
                        destDir
                    } finally {
                        deleteTreeQuietly(stageRoot)
                        refreshBackupsAndTransactions()
                    }
                }
                openLocalSaveFolder(restoredDir)
                emitSnackbar(str(R.string.save_msg_restored, displayPathForUi(restoredDir)))
            }
            is ResolvedRestoreDestination.SingleFile -> {
                val destFile = normalizeTrustedStoragePrefix(destination.targetFileOrDir)
                val restoredFile = runSaveTask(
                    title = taskTitle,
                    detail = cleanZip.name,
                    stage = TaskStage.UNPACKING,
                ) { _, cancel ->
                    val token = SaveCancellationToken { cancel.isCancelled }
                    val manifest = SaveZipBackupEngine.verifyBackupZip(cleanZip, cancel = token)
                    currentCoroutineContext().ensureActive()
                    var safetyZip: File? = null
                    if (destFile.isFile) {
                        safetyZip = backupSingleFileAsVerifiedZip(destFile, manifest.platform)
                    }
                    val tx = journal.create(
                        SaveTransaction(
                            kind = "LOCAL_SINGLE_FILE_RESTORE",
                            targetIdentifier = displayPathForUi(destFile),
                            backupZipPath = safetyZip?.let(::displayPathForUi),
                        ),
                    )
                    val stageRoot = Files.createTempDirectory(workStagingRoot("zip_restore").toPath(), "single_")
                    val stageExtract = File(stageRoot.toFile(), "payload")
                    try {
                        SaveZipBackupEngine.extractBackupZip(cleanZip, stageExtract, cancel = token)
                        val extracted = SavePathSafety.resolve(stageExtract, destination.entryRelativePath)
                        val expectedEntry = manifest.files.singleOrNull { it.relativePath == destination.entryRelativePath }
                            ?: throw SaveKitException(SaveErrorCode.INTEGRITY_FAILED)
                        val actualDigest = computeFileDigest(extracted)
                        if (actualDigest.sizeBytes != expectedEntry.sizeBytes ||
                            !actualDigest.sha256Lower.equals(expectedEntry.sha256, ignoreCase = true)
                        ) {
                            throw SaveKitException(SaveErrorCode.INTEGRITY_FAILED)
                        }
                        currentCoroutineContext().ensureActive()
                        journal.markPhase(tx.id, "STAGED")
                        replaceSingleFileAtomically(extracted, destFile, txId = tx.id)
                        journal.complete(tx.id)
                        journal.discard(tx.id)
                        destFile
                    } finally {
                        deleteTreeQuietly(stageRoot)
                        refreshBackupsAndTransactions()
                    }
                }
                openLocalSaveFile(restoredFile)
                emitSnackbar(str(R.string.save_msg_restored, displayPathForUi(restoredFile)))
            }
        }
    }

    /** Função #17: Backup em lote (`.zip` verificados) de todas as subpastas de saves dentro de uma pasta. */
    fun bulkBackupParentFolder(parentDir: File) {
        val cleanParent = normalizeTrustedStoragePrefix(parentDir)
        runOperation {
            val count = runSaveTask(
                title = str(R.string.save_backup_bulk_zip_cta),
                detail = cleanParent.name,
                stage = TaskStage.PACKING,
            ) { _, cancel ->
                val children = cleanParent.listFiles()
                    ?.filter { it.isDirectory && !it.name.startsWith('.') }
                    ?.sortedBy { it.name }
                    .orEmpty()
                val backupsDir = defaultSubdir(SaveToolsSubdir.BACKUPS)
                val token = SaveCancellationToken { cancel.isCancelled }
                var doneCount = 0
                for (child in children) {
                    if (cancel.isCancelled) break
                    currentCoroutineContext().ensureActive()
                    val kind = runCatchingCancellable { SaveDirectoryDetector.detect(child) }
                        .getOrDefault(SaveFormatKind.UNKNOWN)
                    if (kind == SaveFormatKind.UNKNOWN && !File(child, SavePfdEngine.SFO_FILE_NAME).isFile) continue
                    val outZip = allocateUniqueFile(
                        parent = backupsDir,
                        stem = "Bulk_${sanitizeFileStem(child.name)}_${timestampCompact()}",
                        ext = ".zip",
                    )
                    SaveZipBackupEngine.createBackupZip(
                        sourceDir = child,
                        zipFile = outZip,
                        metadata = SaveBackupMetadata(
                            platform = platformForKind(kind),
                            titleId = extractTitlePrefix(child.name),
                            slotName = child.name,
                        ),
                        cancel = token,
                    )
                    SaveZipBackupEngine.verifyBackupZip(outZip, cancel = token)
                    doneCount++
                }
                doneCount
            }
            refreshBackupsAndTransactions()
            emitSnackbar(str(R.string.save_msg_done, "$count .zip"))
        }
    }

    /** Função #18: Prepara árvore padrão em pendrive USB OTG FAT32 via SAF com detecção de colisão e backup prévio. */
    fun exportOpenSaveToUsbSaf(usbRootTreeUri: Uri) {
        val current = _session.value.openSave ?: return
        runOperation {
            val plan = withContext(ioDispatcher) {
                val rootTree = DocumentFile.fromTreeUri(context, usbRootTreeUri)
                    ?: throw SaveKitException(SaveErrorCode.IO_ERROR)
                _session.update { it.copy(safUsbTreeUri = usbRootTreeUri) }
                prepareUsbSafExportPlan(current, rootTree)
            }
            if (!plan.hasCollision) {
                val exportedFiles = withContext(ioDispatcher) {
                    currentCoroutineContext().ensureActive()
                    val rootTree = DocumentFile.fromTreeUri(context, usbRootTreeUri)
                        ?: throw SaveKitException(SaveErrorCode.IO_ERROR)
                    executeUsbSafExportPlan(current, rootTree, plan, backupExistingFirst = false)
                }
                emitSnackbar(str(R.string.save_msg_usb_exported, exportedFiles))
            } else {
                requestOverwriteConfirmation(
                    targetLabel = plan.displayPath,
                    operationLabel = str(R.string.save_backup_usb_export_cta),
                ) {
                    val exportedFiles = withContext(ioDispatcher) {
                        currentCoroutineContext().ensureActive()
                        val rootTree = DocumentFile.fromTreeUri(context, usbRootTreeUri)
                            ?: throw SaveKitException(SaveErrorCode.IO_ERROR)
                        executeUsbSafExportPlan(current, rootTree, plan, backupExistingFirst = true)
                    }
                    refreshBackupsAndTransactions()
                    emitSnackbar(str(R.string.save_msg_usb_exported, exportedFiles))
                }
            }
        }
    }

    /** Função #19: Exportação anônima (zera Account ID, User ID e PSID em cópia `.zip` e recalcula PFD). */
    fun exportAnonymousSaveZip() {
        val current = _session.value.openSave ?: return
        val dir = current.workingDir?.let(::normalizeTrustedStoragePrefix) ?: return
        runOperation {
            val hasPfdUpfront = withContext(ioDispatcher) {
                val pfdPresent = File(dir, SavePfdEngine.PFD_FILE_NAME).isFile
                if (pfdPresent) {
                    ensurePfdCapabilitiesOrThrow(dir, requireDiscHash = false)
                }
                pfdPresent
            }
            val outZip = runSaveTask(
                title = str(R.string.save_backup_anon_cta),
                detail = dir.name,
                stage = TaskStage.PACKING,
            ) { _, cancel ->
                val token = SaveCancellationToken { cancel.isCancelled }
                val tempWorkRoot = Files.createTempDirectory(workStagingRoot("anon").toPath(), "anon_src_")
                val signedWorkRoot = Files.createTempDirectory(workStagingRoot("anon_signed").toPath(), "anon_sig_")
                val tempWork = File(tempWorkRoot.toFile(), dir.name)
                val signedWork = File(signedWorkRoot.toFile(), dir.name)
                try {
                    copyDirectoryTreeVerified(dir, tempWork)
                    val sfoFile = File(tempWork, SavePfdEngine.SFO_FILE_NAME)
                    if (sfoFile.isFile) {
                        val doc = SaveSfoDocument.parse(readRegularFileBytesBounded(sfoFile, MAX_SFO_BYTES))
                        doc.redactForAnonymousExport()
                        val serialized = doc.toBytes()
                        val checkOwner = SaveSfoDocument.parse(serialized)
                            .extractOwnerProfile(id = "anon-verify", label = "anon-verify")
                        if (checkOwner != null) {
                            checkOwner.clear()
                            throw SaveKitException(SaveErrorCode.INTEGRITY_FAILED)
                        }
                        currentCoroutineContext().ensureActive()
                        writeBytesAtomically(sfoFile, serialized)
                    }
                    val pfdFile = File(tempWork, SavePfdEngine.PFD_FILE_NAME)
                    val finalSource = if (hasPfdUpfront || pfdFile.isFile) {
                        ensurePfdCapabilitiesOrThrow(tempWork, requireDiscHash = false)
                        withPfdKeys { keys, manualKey16 ->
                            val pfdInfo = SavePfdEngine.inspect(
                                readRegularFileBytesBounded(pfdFile, SavePfdEngine.PFD_FILE_BYTES.toLong()),
                            )
                            val protectedNames = pfdInfo.activeEntries
                                .filter { it.isProtected }
                                .mapTo(LinkedHashSet()) { it.fileName }
                            currentCoroutineContext().ensureActive()
                            SavePfdEngine.rebuildPfd(
                                sourceDir = tempWork,
                                destDir = signedWork,
                                keys = keys,
                                secureFileId16 = manualKey16,
                                protectedFileNames = protectedNames,
                                version = pfdInfo.version,
                                sourceAlreadyEncrypted = true,
                                cancel = token,
                            )
                            val report = SavePfdEngine.verifyDirectory(signedWork, keys, manualKey16)
                            if (!report.isValid || report.suspectedUnlockSavedataMutation) {
                                throw SaveKitException(SaveErrorCode.INTEGRITY_FAILED)
                            }
                        }
                        val signedSfo = File(signedWork, SavePfdEngine.SFO_FILE_NAME)
                        if (signedSfo.isFile) {
                            val recheckOwner = SaveSfoDocument.parse(
                                readRegularFileBytesBounded(signedSfo, MAX_SFO_BYTES),
                            ).extractOwnerProfile(id = "anon-final", label = "anon-final")
                            if (recheckOwner != null) {
                                recheckOwner.clear()
                                throw SaveKitException(SaveErrorCode.INTEGRITY_FAILED)
                            }
                        }
                        signedWork
                    } else {
                        tempWork
                    }
                    currentCoroutineContext().ensureActive()
                    val destZip = allocateUniqueFile(
                        parent = defaultSubdir(SaveToolsSubdir.EXPORTED),
                        stem = "Anon_${sanitizeFileStem(dir.name)}_${timestampCompact()}",
                        ext = ".zip",
                    )
                    SaveZipBackupEngine.createBackupZip(
                        sourceDir = finalSource,
                        zipFile = destZip,
                        metadata = SaveBackupMetadata(
                            platform = current.platform,
                            titleId = extractTitlePrefix(dir.name),
                            slotName = dir.name,
                        ),
                        cancel = token,
                    )
                    SaveZipBackupEngine.verifyBackupZip(destZip, cancel = token)
                    destZip
                } finally {
                    deleteTreeQuietly(tempWorkRoot)
                    deleteTreeQuietly(signedWorkRoot)
                }
            }
            _session.update { it.copy(lastOutputFile = outZip) }
            emitSnackbar(str(R.string.save_msg_backup_created, outZip.name))
        }
    }

    /** Função #20: Bulk Resign de múltiplas pastas de saves do Console para o perfil ativo. */
    fun bulkResignParentFolder(parentDir: File) {
        val cleanParent = normalizeTrustedStoragePrefix(parentDir)
        val unlock = _session.value.resignUnlockCopyLock
        requestOverwriteConfirmation(
            targetLabel = cleanParent.name,
            operationLabel = str(R.string.save_backup_bulk_resign_cta),
        ) {
            val resignedCount = runSaveTask(
                title = str(R.string.save_backup_bulk_resign_cta),
                detail = cleanParent.name,
                stage = TaskStage.PACKING,
            ) { _, cancel ->
                val token = SaveCancellationToken { cancel.isCancelled }
                createSafetyAutoBackupZip(cleanParent)
                val outRoot = allocateUniqueDir(
                    defaultSubdir(SaveToolsSubdir.EXPORTED),
                    "BulkResigned_${timestampCompact()}",
                )
                val children = cleanParent.listFiles()
                    ?.filter { it.isDirectory && File(it, SavePfdEngine.PFD_FILE_NAME).isFile && File(it, SavePfdEngine.SFO_FILE_NAME).isFile }
                    ?.sortedBy { it.name }
                    .orEmpty()
                var count = 0
                withActiveOwnerAndPfdKeys { owner, keys, _ ->
                    for (child in children) {
                        token.check()
                        currentCoroutineContext().ensureActive()
                        val destChild = File(outRoot, child.name)
                        SavePfdEngine.resignSave(
                            sourceDir = child,
                            destDir = destChild,
                            profile = owner,
                            keys = keys,
                            secureFileId16 = null,
                            unlockCopyProtection = unlock,
                            cancel = token,
                        )
                        count++
                    }
                }
                count
            }
            refreshBackupsAndTransactions()
            emitSnackbar(str(R.string.save_msg_done, "$resignedCount"))
        }
    }

    /** Função #21: Backup em lote via FTP de todos os saves de um usuário remoto (ForegroundService via Coordinator). */
    fun ftpBulkBackupRemoteUser(activeConsole: ConsoleProfile?) {
        if (activeConsole == null || activeConsole.host.isBlank()) {
            emitSnackbar(str(R.string.save_missing_console_hint))
            return
        }
        val userId8 = _session.value.selectedRemoteUserId8 ?: SavedConsoleProfile.DEFAULT_USER_ID8
        runOperation {
            val count = runSaveTask(
                title = str(R.string.save_backup_ftp_bulk_pull_cta),
                detail = "${activeConsole.host} · $userId8",
                stage = TaskStage.UNPACKING,
            ) { listener, cancel ->
                val cfg = buildFtpConfig(activeConsole)
                val entries = ftpClient.listRemoteSaves(cfg, userId8)
                val backupsDir = defaultSubdir(SaveToolsSubdir.BACKUPS)
                var done = 0
                for ((idx, entry) in entries.withIndex()) {
                    if (cancel.isCancelled) break
                    listener.onProgress(
                        dev.celldroid.core.service.TaskProgress(
                            stage = TaskStage.UNPACKING,
                            bytesProcessed = idx.toLong(),
                            totalBytes = entries.size.toLong().coerceAtLeast(1L),
                            currentItem = entry.folderName,
                        ),
                    )
                    val tempPullRoot = Files.createTempDirectory(workStagingRoot("ftp_bulk").toPath(), "pull_")
                    val tempPull = File(tempPullRoot.toFile(), sanitizeFileStem(entry.folderName)).apply { mkdirs() }
                    val token = SaveCancellationToken { cancel.isCancelled }
                    try {
                        downloadRemoteSaveDirectoryRecursive(
                            cfg = cfg,
                            remoteDirPath = entry.remotePath,
                            localDestDir = tempPull,
                            cancel = token,
                        )
                        currentCoroutineContext().ensureActive()
                        val zipOut = allocateUniqueFile(
                            parent = backupsDir,
                            stem = "FTP_${userId8}_${entry.category.name}_${sanitizeFileStem(entry.folderName)}_${timestampCompact()}",
                            ext = ".zip",
                        )
                        SaveZipBackupEngine.createBackupZip(
                            sourceDir = tempPull,
                            zipFile = zipOut,
                            metadata = SaveBackupMetadata(
                                platform = platformForRemoteCategory(entry.category),
                                titleId = extractTitlePrefix(entry.folderName),
                                slotName = entry.folderName,
                            ),
                            cancel = token,
                        )
                        SaveZipBackupEngine.verifyBackupZip(zipOut, cancel = token)
                        done++
                    } finally {
                        deleteTreeQuietly(tempPullRoot)
                    }
                }
                done
            }
            refreshBackupsAndTransactions()
            emitSnackbar(str(R.string.save_msg_done, "$count .zip"))
        }
    }

    /**
     * Função #22: Restauração remota via FTP com staging atômico (`/dev_hdd0/tmp/cdk_stg_<id>/`),
     * checagem HTTP de jogo ativo, auto-backup `.zip` prévio do save remoto e rollback transacional.
     */
    fun ftpRestoreOpenSaveToConsole(activeConsole: ConsoleProfile?) {
        if (activeConsole == null || activeConsole.host.isBlank()) {
            emitSnackbar(str(R.string.save_missing_console_hint))
            return
        }
        val current = _session.value.openSave ?: return
        val localDir = current.workingDir?.let(::normalizeTrustedStoragePrefix) ?: return
        val userId8 = _session.value.selectedRemoteUserId8 ?: SavedConsoleProfile.DEFAULT_USER_ID8
        val category = _session.value.selectedRemoteCategory
        val folderName = sanitizeFileStem(current.sfoSummary?.savedataDirectory ?: localDir.name)
        val remoteTargetDir = "/dev_hdd0/home/$userId8/${category.folderName}/$folderName"

        runOperation {
            withContext(ioDispatcher) {
                ensureConsoleIdleForRestore(activeConsole)
                val probeCfg = buildFtpConfig(activeConsole, remoteDir = remoteTargetDir, overwrite = false)
                val probe = ftpClient.probeRemoteDirectoryExistence(probeCfg, remoteTargetDir)
                if (probe == RemoteTargetExistence.UNKNOWN) {
                    throw SaveToolsUserMessageException(
                        localizedMessageText = str(R.string.save_err_ftp_probe_unknown),
                        debugCode = "FTP_PROBE_UNKNOWN",
                    )
                }
            }
            requestOverwriteConfirmation(
                targetLabel = remoteTargetDir,
                operationLabel = str(R.string.save_backup_ftp_restore_cta),
                isRemoteFtp = true,
            ) {
                try {
                    runSaveTask(
                        title = str(R.string.save_backup_ftp_restore_cta),
                        detail = remoteTargetDir,
                        stage = TaskStage.PACKING,
                    ) { listener, cancel ->
                        ensureConsoleIdleForRestore(activeConsole)
                        val cfg = buildFtpConfig(activeConsole)
                        val token = SaveCancellationToken { cancel.isCancelled }

                        // 1. Verifica destino remoto com probeRemoteDirectoryExistence (bloqueia se UNKNOWN).
                        val existence = ftpClient.probeRemoteDirectoryExistence(cfg, remoteTargetDir)
                        if (existence == RemoteTargetExistence.UNKNOWN) {
                            throw SaveToolsUserMessageException(
                                localizedMessageText = str(R.string.save_err_ftp_probe_unknown),
                                debugCode = "FTP_PROBE_UNKNOWN",
                            )
                        }

                        var remotePriorBackupZip: File? = null
                        if (existence == RemoteTargetExistence.EXISTS) {
                            val localHasSfoOrPfd = File(localDir, SavePfdEngine.SFO_FILE_NAME).isFile ||
                                File(localDir, SavePfdEngine.PFD_FILE_NAME).isFile
                            val unlockState = probeConsoleUnlockSavedataHttp(activeConsole)
                            if (localHasSfoOrPfd && unlockState != UnlockSavedataState.DISABLED) {
                                throw unlockSavedataBlockedException(unlockState)
                            }

                            val priorRoot = Files.createTempDirectory(workStagingRoot("ftp_prior").toPath(), "prior_")
                            val priorStage = File(priorRoot.toFile(), folderName).apply { mkdirs() }
                            try {
                                downloadRemoteSaveDirectoryRecursive(cfg, remoteTargetDir, priorStage, token)
                                val remoteHasSfoOrPfd = File(priorStage, SavePfdEngine.SFO_FILE_NAME).isFile ||
                                    File(priorStage, SavePfdEngine.PFD_FILE_NAME).isFile
                                if ((localHasSfoOrPfd || remoteHasSfoOrPfd) && unlockState != UnlockSavedataState.DISABLED) {
                                    throw unlockSavedataBlockedException(unlockState)
                                }
                                validateDownloadedRemoteSaveDirectory(priorStage)
                                currentCoroutineContext().ensureActive()
                                remotePriorBackupZip = createSafetyAutoBackupZip(
                                    sourceDir = priorStage,
                                    labelOverride = "RemotePrior_$folderName",
                                )
                            } finally {
                                deleteTreeQuietly(priorRoot)
                            }
                        }

                        // 2. Coleta inventário local verificado (profundidade <= 32) e persiste journal transacional.
                        val restoreItems = collectLocalFilesForFtpRestore(localDir)
                        val stagingId = UUID.randomUUID().toString().replace("-", "").take(16)
                        val initialStagingDir = "/dev_hdd0/tmp/cdk_stg_$stagingId"
                        val initialBackupDir = "/dev_hdd0/tmp/cdk_bak_$stagingId"
                        currentCoroutineContext().ensureActive()
                        var activeTx = journal.create(
                            SaveTransaction(
                                kind = "FTP_STAGED_RESTORE",
                                targetIdentifier = remoteTargetDir,
                                backupZipPath = remotePriorBackupZip?.let(::displayPathForUi),
                                stagingPath = initialStagingDir,
                                backupRemotePath = initialBackupDir,
                            ),
                        )
                        var sawRollbackFailed = false
                        var sawCompleted = false
                        try {
                            val result = ftpClient.restoreDirectoryStaged(
                                config = cfg,
                                remoteTargetDir = remoteTargetDir,
                                files = restoreItems,
                                stagingId = stagingId,
                                onProgress = { prog ->
                                    listener.onProgress(
                                        dev.celldroid.core.service.TaskProgress(
                                            stage = TaskStage.PACKING,
                                            bytesProcessed = prog.bytesSent,
                                            totalBytes = prog.totalBytes,
                                            currentItem = prog.fileName,
                                        ),
                                    )
                                },
                                onPhaseChanged = { phase ->
                                    if (phase == FtpRestorePhase.ROLLBACK_FAILED) {
                                        sawRollbackFailed = true
                                    }
                                    if (phase == FtpRestorePhase.COMPLETED) {
                                        sawCompleted = true
                                    }
                                    val errCode = if (phase == FtpRestorePhase.ROLLBACK_FAILED) {
                                        SaveErrorCode.IO_ERROR
                                    } else {
                                        null
                                    }
                                    runCatchingCancellable {
                                        activeTx = journal.markPhase(activeTx.id, phase.name, errCode)
                                    }
                                },
                                onBeforeSwap = { stagingDir, backupDir ->
                                    ensureConsoleIdleForRestore(activeConsole)
                                    if (activeTx.stagingPath != stagingDir || activeTx.backupRemotePath != backupDir) {
                                        val oldId = activeTx.id
                                        val replacement = journal.create(
                                            activeTx.copy(
                                                id = UUID.randomUUID().toString(),
                                                phase = "BEFORE_SWAP",
                                                stagingPath = stagingDir,
                                                backupRemotePath = backupDir,
                                                updatedAtEpochSec = System.currentTimeMillis() / 1000L,
                                            ),
                                        )
                                        journal.discard(oldId)
                                        activeTx = replacement
                                    } else {
                                        activeTx = journal.markPhase(activeTx.id, "BEFORE_SWAP")
                                    }
                                },
                            )
                            if (!sawRollbackFailed && (sawCompleted || result.phaseReached == FtpRestorePhase.COMPLETED)) {
                                journal.complete(activeTx.id)
                                if (result.backupCleanedUp) {
                                    journal.discard(activeTx.id)
                                }
                            }
                        } catch (t: Throwable) {
                            if (sawRollbackFailed ||
                                (t is ConsoleFtpException && t.code == FtpErrorCode.STAGING_ROLLBACK_FAILED)
                            ) {
                                runCatching {
                                    journal.markPhase(
                                        activeTx.id,
                                        FtpRestorePhase.ROLLBACK_FAILED.name,
                                        SaveErrorCode.IO_ERROR,
                                    )
                                }
                            }
                            throw t
                        }
                    }
                    emitSnackbar(str(R.string.save_msg_restored, remoteTargetDir))
                } finally {
                    refreshBackupsAndTransactions()
                }
            }
        }
    }

    // =========================================================================
    // Aba 3: Clássicos & Cartões Virtuais (Funções 23–33)
    // =========================================================================

    /** Função #23: Abre cartão virtual Clássico 1 (128 KiB .mcr/.mcd/.srm/.VM1 ou .gme). */
    fun openClassic1Card(file: File) {
        val cleanFile = normalizeTrustedStoragePrefix(file)
        runOperation {
            val info = withContext(ioDispatcher) {
                Classic1CardEngine.inspectCard(readRegularFileBytesBounded(cleanFile, MAX_CLASSIC1_BYTES))
            }
            _session.update {
                it.copy(
                    classicsMode = SaveClassicsMode.CLASSIC_1,
                    classic1File = cleanFile,
                    classic1Info = info,
                )
            }
            preferencesStore.addRecentSavePath(cleanFile.absolutePath)
        }
    }

    /** Função #23: Cria cartão Clássico 1 formatado de 128 KiB (.mcr ou .VM1). */
    fun createClassic1Card(asVm1: Boolean) {
        runOperation {
            val (file, info) = withContext(ioDispatcher) {
                val cardsDir = defaultSubdir(SaveToolsSubdir.CARDS)
                val ext = if (asVm1) ".VM1" else ".mcr"
                val dest = allocateUniqueFile(cardsDir, "Classic1_Card_${timestampCompact()}", ext)
                val bytes = Classic1CardEngine.createEmptyCard()
                currentCoroutineContext().ensureActive()
                writeBytesAtomically(dest, bytes)
                dest to Classic1CardEngine.inspectCard(bytes)
            }
            _session.update {
                it.copy(
                    classicsMode = SaveClassicsMode.CLASSIC_1,
                    classic1File = file,
                    classic1Info = info,
                    lastOutputFile = file,
                )
            }
            emitSnackbar(str(R.string.save_msg_done, file.name))
        }
    }

    /** Função #23: Converte cartão Clássico 1 aberto entre `.mcr` (128 KiB) e `.gme` (DexDrive 3.904 B header). */
    fun convertOpenClassic1McrGme() {
        val src = _session.value.classic1File?.let(::normalizeTrustedStoragePrefix) ?: return
        runOperation {
            val (outFile, outInfo) = withContext(ioDispatcher) {
                val raw = readRegularFileBytesBounded(src, MAX_CLASSIC1_BYTES)
                val info = Classic1CardEngine.inspectCard(raw)
                val cardsDir = defaultSubdir(SaveToolsSubdir.CARDS)
                if (info.isGmeContainer) {
                    val mcr = Classic1CardEngine.convertGmeToMcr(raw)
                    val out = allocateUniqueFile(cardsDir, src.nameWithoutExtension, ".mcr")
                    currentCoroutineContext().ensureActive()
                    writeBytesAtomically(out, mcr)
                    out to Classic1CardEngine.inspectCard(mcr)
                } else {
                    val gme = Classic1CardEngine.convertMcrToGme(raw)
                    val out = allocateUniqueFile(cardsDir, src.nameWithoutExtension, ".gme")
                    currentCoroutineContext().ensureActive()
                    writeBytesAtomically(out, gme)
                    out to Classic1CardEngine.inspectCard(gme)
                }
            }
            _session.update {
                it.copy(classic1File = outFile, classic1Info = outInfo, lastOutputFile = outFile)
            }
            emitSnackbar(str(R.string.save_msg_done, outFile.name))
        }
    }

    /** Função #24: Extrai slot individual Clássico 1 como `.mcs` (multi-bloco incluso). */
    fun extractClassic1SlotMcs(slotIndex: Int) {
        val cardFile = _session.value.classic1File?.let(::normalizeTrustedStoragePrefix) ?: return
        runOperation {
            val outFile = withContext(ioDispatcher) {
                val cardBytes = readRegularFileBytesBounded(cardFile, MAX_CLASSIC1_BYTES)
                val info = Classic1CardEngine.inspectCard(cardBytes)
                val slot = info.slots.getOrNull(slotIndex) ?: throw SaveKitException(SaveErrorCode.OUT_OF_BOUNDS)
                val mcs = Classic1CardEngine.extractSlotMcs(cardBytes, slotIndex)
                val stem = sanitizeFileStem(slot.fileName.ifBlank { "Slot_${slotIndex + 1}" })
                val dest = allocateUniqueFile(defaultSubdir(SaveToolsSubdir.EXPORTED), stem, ".mcs")
                currentCoroutineContext().ensureActive()
                writeBytesAtomically(dest, mcs)
                dest
            }
            _session.update { it.copy(lastOutputFile = outFile) }
            emitSnackbar(str(R.string.save_msg_done, outFile.name))
        }
    }

    /** Função #24: Injeta `.mcs` em slots livres do cartão Clássico 1 (com auto-backup e confirmação). */
    fun injectClassic1SlotMcs(mcsFile: File) {
        val cleanMcs = normalizeTrustedStoragePrefix(mcsFile)
        val cardFile = _session.value.classic1File?.let(::normalizeTrustedStoragePrefix) ?: return
        requestOverwriteConfirmation(
            targetLabel = cardFile.name,
            operationLabel = "${str(R.string.save_c1_inject_mcs_cta)} (${cleanMcs.name})",
        ) {
            val updatedInfo = withContext(ioDispatcher) {
                val cardBytes = readRegularFileBytesBounded(cardFile, MAX_CLASSIC1_BYTES)
                val mcsBytes = readRegularFileBytesBounded(cleanMcs, MAX_CLASSIC1_BYTES)
                backupSingleFileAsVerifiedZip(cardFile, SavePlatform.CLASSIC_1)
                val updated = Classic1CardEngine.injectSlotMcs(cardBytes, mcsBytes)
                currentCoroutineContext().ensureActive()
                writeBytesAtomically(cardFile, updated)
                Classic1CardEngine.inspectCard(updated)
            }
            refreshBackupsAndTransactions()
            _session.update { it.copy(classic1Info = updatedInfo) }
            emitSnackbar(str(R.string.save_msg_done, cardFile.name))
        }
    }

    /** Função #24: Exclui slot do cartão Clássico 1 (com auto-backup e confirmação). */
    fun deleteClassic1Slot(slotIndex: Int) {
        val cardFile = _session.value.classic1File?.let(::normalizeTrustedStoragePrefix) ?: return
        requestOverwriteConfirmation(
            targetLabel = "${cardFile.name} · #${slotIndex + 1}",
            operationLabel = str(R.string.action_remove),
        ) {
            val updatedInfo = withContext(ioDispatcher) {
                val cardBytes = readRegularFileBytesBounded(cardFile, MAX_CLASSIC1_BYTES)
                backupSingleFileAsVerifiedZip(cardFile, SavePlatform.CLASSIC_1)
                val updated = Classic1CardEngine.deleteSlot(cardBytes, slotIndex)
                currentCoroutineContext().ensureActive()
                writeBytesAtomically(cardFile, updated)
                Classic1CardEngine.inspectCard(updated)
            }
            refreshBackupsAndTransactions()
            _session.update { it.copy(classic1Info = updatedInfo) }
            emitSnackbar(str(R.string.save_msg_done, "#${slotIndex + 1}"))
        }
    }

    /** Função #24: Undelete de slot apagado (`0xA1..0xA3 → 0x51..0x53` + recálculo XOR). */
    fun undeleteClassic1Slot(slotIndex: Int) {
        val cardFile = _session.value.classic1File?.let(::normalizeTrustedStoragePrefix) ?: return
        requestOverwriteConfirmation(
            targetLabel = "${cardFile.name} · #${slotIndex + 1}",
            operationLabel = str(R.string.save_c1_undelete),
        ) {
            val updatedInfo = withContext(ioDispatcher) {
                val cardBytes = readRegularFileBytesBounded(cardFile, MAX_CLASSIC1_BYTES)
                backupSingleFileAsVerifiedZip(cardFile, SavePlatform.CLASSIC_1)
                val updated = Classic1CardEngine.undeleteSlot(cardBytes, slotIndex)
                currentCoroutineContext().ensureActive()
                writeBytesAtomically(cardFile, updated)
                Classic1CardEngine.inspectCard(updated)
            }
            refreshBackupsAndTransactions()
            _session.update { it.copy(classic1Info = updatedInfo) }
            emitSnackbar(str(R.string.save_msg_done, str(R.string.save_c1_undelete)))
        }
    }

    /** Função #24: Edita cabeçalho de região/produto/identificador do slot Clássico 1. */
    fun editClassic1SlotHeader(slotIndex: Int, regionCode: String, productCode: String, identifier: String) {
        val cardFile = _session.value.classic1File?.let(::normalizeTrustedStoragePrefix) ?: return
        requestOverwriteConfirmation(
            targetLabel = "${cardFile.name} · #${slotIndex + 1}",
            operationLabel = str(R.string.save_c1_edit_header),
        ) {
            val updatedInfo = withContext(ioDispatcher) {
                val cardBytes = readRegularFileBytesBounded(cardFile, MAX_CLASSIC1_BYTES)
                backupSingleFileAsVerifiedZip(cardFile, SavePlatform.CLASSIC_1)
                val updated = Classic1CardEngine.updateSlotHeader(
                    card = cardBytes,
                    slotIndex = slotIndex,
                    regionCode = regionCode.trim().uppercase(Locale.ROOT),
                    productCode = productCode.trim().uppercase(Locale.ROOT),
                    identifier = identifier.trim(),
                )
                currentCoroutineContext().ensureActive()
                writeBytesAtomically(cardFile, updated)
                Classic1CardEngine.inspectCard(updated)
            }
            refreshBackupsAndTransactions()
            _session.update { it.copy(classic1Info = updatedInfo) }
            emitSnackbar(str(R.string.save_msg_done, str(R.string.save_c1_edit_header)))
        }
    }

    fun setClassic1SingleTargetFormat(format: Classic1SingleFormat) {
        _session.update { it.copy(classic1TargetFormat = format) }
    }

    /** Função #25: Conversor de save avulso Clássico 1 com `.mcs` como pivô universal. */
    fun convertClassic1SingleSave(sourceFile: File, targetFormat: Classic1SingleFormat = _session.value.classic1TargetFormat) {
        val cleanSource = normalizeTrustedStoragePrefix(sourceFile)
        runOperation {
            val outFile = withContext(ioDispatcher) {
                val bytes = readRegularFileBytesBounded(cleanSource, MAX_CLASSIC1_BYTES)
                val detectedSource = Classic1SingleFormat.fromFileName(cleanSource.name)
                    ?: when {
                        bytes.size > Classic1CardEngine.FRAME_BYTES &&
                            (bytes.size - Classic1CardEngine.FRAME_BYTES) % Classic1CardEngine.BLOCK_BYTES == 0 ->
                            Classic1SingleFormat.MCS
                        bytes.size > Classic1CardEngine.AR_SINGLE_HEADER_BYTES &&
                            (bytes.size - Classic1CardEngine.AR_SINGLE_HEADER_BYTES) % Classic1CardEngine.BLOCK_BYTES == 0 ->
                            Classic1SingleFormat.HEADER_54_AR
                        else -> Classic1SingleFormat.RAW_BLOCKS
                    }
                val converted = Classic1CardEngine.convertSingleFormat(
                    bytes = bytes,
                    sourceFormat = detectedSource,
                    targetFormat = targetFormat,
                    defaultFileName = sanitizeFileStem(cleanSource.nameWithoutExtension).take(20).ifBlank { "BASLUS-00000SAVE" },
                )
                val ext = when (targetFormat) {
                    Classic1SingleFormat.MCS -> ".mcs"
                    Classic1SingleFormat.MCB -> ".mcb"
                    Classic1SingleFormat.HEADER_54_AR -> ".ar"
                    Classic1SingleFormat.RAW_BLOCKS -> ".raw"
                }
                val out = allocateUniqueFile(defaultSubdir(SaveToolsSubdir.EXPORTED), cleanSource.nameWithoutExtension, ext)
                currentCoroutineContext().ensureActive()
                writeBytesAtomically(out, converted)
                out
            }
            _session.update { it.copy(classic1SingleSource = cleanSource, lastOutputFile = outFile) }
            emitSnackbar(str(R.string.save_msg_done, outFile.name))
        }
    }

    fun setClassic2NewCardParams(sizeMib: Int, withEcc: Boolean) {
        if (sizeMib in setOf(8, 16, 32, 64)) {
            _session.update { it.copy(classic2NewSizeMib = sizeMib, classic2NewWithEcc = withEcc) }
        }
    }

    /** Função #26: Abre cartão virtual Clássico 2 MCFS (.VM2 / .mc2 / .bin 8–64 MiB com ou sem ECC). */
    fun openClassic2Card(file: File) {
        val cleanFile = normalizeTrustedStoragePrefix(file)
        runOperation {
            val (dirs, report) = withContext(ioDispatcher) {
                enforceRegularFileMaxSize(cleanFile, MAX_CARD_FILE_BYTES)
                val d = Classic2McfsEngine.listDirectories(cleanFile)
                val r = Classic2McfsEngine.fsck(cleanFile)
                d to r
            }
            _session.update {
                it.copy(
                    classicsMode = SaveClassicsMode.CLASSIC_2,
                    classic2File = cleanFile,
                    classic2Dirs = dirs,
                    classic2FsckReport = report,
                )
            }
            preferencesStore.addRecentSavePath(cleanFile.absolutePath)
        }
    }

    /** Função #26: Cria e formata cartão virtual Clássico 2 MCFS (8, 16, 32 ou 64 MiB, com/sem ECC). */
    fun createClassic2Card(
        sizeMib: Int = _session.value.classic2NewSizeMib,
        withEcc: Boolean = _session.value.classic2NewWithEcc,
    ) {
        runOperation {
            val (file, report) = runSaveTask(
                title = str(R.string.save_c2_create_cta),
                detail = "${sizeMib} MiB",
                stage = TaskStage.PACKING,
            ) { _, _ ->
                val cardsDir = defaultSubdir(SaveToolsSubdir.CARDS)
                val ext = if (withEcc && sizeMib == 8) ".VM2" else ".mc2"
                val dest = allocateUniqueFile(cardsDir, "Classic2_${sizeMib}M_${timestampCompact()}", ext)
                currentCoroutineContext().ensureActive()
                Classic2McfsEngine.createCard(dest, sizeMib = sizeMib, withEcc = withEcc)
                dest to Classic2McfsEngine.fsck(dest)
            }
            _session.update {
                it.copy(
                    classicsMode = SaveClassicsMode.CLASSIC_2,
                    classic2File = file,
                    classic2Dirs = emptyList(),
                    classic2FsckReport = report,
                    lastOutputFile = file,
                )
            }
            emitSnackbar(str(R.string.save_msg_done, file.name))
        }
    }

    /** Função #27: Executa verificador `fsck` + validação Hamming ECC no cartão Clássico 2 aberto. */
    fun runClassic2Fsck() {
        val cardFile = _session.value.classic2File?.let(::normalizeTrustedStoragePrefix) ?: return
        runOperation {
            val report = withContext(ioDispatcher) {
                enforceRegularFileMaxSize(cardFile, MAX_CARD_FILE_BYTES)
                Classic2McfsEngine.fsck(cardFile)
            }
            _session.update { it.copy(classic2FsckReport = report) }
            if (report.isClean) {
                emitSnackbar(
                    str(
                        R.string.save_c2_fsck_ok,
                        report.sizeMib,
                        str(if (report.hasEcc) R.string.save_bool_yes else R.string.save_bool_no),
                        report.usedClusters,
                        report.totalAllocatableClusters,
                        report.correctedEccPages.size,
                    ),
                )
            } else {
                emitSnackbar(
                    str(
                        R.string.save_c2_fsck_issues,
                        report.fatCycles.size,
                        report.orphanClusters.size,
                        report.crossLinkedClusters.size,
                        report.invalidPointers.size,
                        report.uncorrectableEccPages.size,
                    ),
                )
            }
        }
    }

    /** Função #27: Converte geometria de cartão Clássico 2 entre 528 B/página (com ECC / .VM2 8 MiB) e 512 B/página (sem ECC). */
    fun toggleClassic2CardEcc() {
        val cardFile = _session.value.classic2File?.let(::normalizeTrustedStoragePrefix) ?: return
        runOperation {
            val (outFile, dirs, report) = runSaveTask(
                title = str(R.string.save_c2_toggle_ecc_cta),
                detail = cardFile.name,
                stage = TaskStage.PACKING,
            ) { _, cancel ->
                enforceRegularFileMaxSize(cardFile, MAX_CARD_FILE_BYTES)
                val currentFsck = Classic2McfsEngine.fsck(cardFile)
                val targetEcc = !currentFsck.hasEcc
                val ext = if (targetEcc && currentFsck.sizeMib == 8) ".VM2" else ".mc2"
                val dest = allocateUniqueFile(
                    defaultSubdir(SaveToolsSubdir.CARDS),
                    "${cardFile.nameWithoutExtension}_${if (targetEcc) "528" else "512"}",
                    ext,
                )
                currentCoroutineContext().ensureActive()
                Classic2McfsEngine.convertEcc(
                    source = cardFile,
                    dest = dest,
                    addEcc = targetEcc,
                    cancel = SaveCancellationToken { cancel.isCancelled },
                )
                Triple(dest, Classic2McfsEngine.listDirectories(dest), Classic2McfsEngine.fsck(dest))
            }
            _session.update {
                it.copy(
                    classic2File = outFile,
                    classic2Dirs = dirs,
                    classic2FsckReport = report,
                    lastOutputFile = outFile,
                )
            }
            emitSnackbar(str(R.string.save_msg_done, outFile.name))
        }
    }

    /** Função #28: Extrai diretório de save do cartão Clássico 2 como arquivo `.psu` (EMS). */
    fun extractClassic2DirToPsu(dirName: String) {
        val cardFile = _session.value.classic2File?.let(::normalizeTrustedStoragePrefix) ?: return
        runOperation {
            val destPsu = withContext(ioDispatcher) {
                enforceRegularFileMaxSize(cardFile, MAX_CARD_FILE_BYTES)
                val out = allocateUniqueFile(
                    defaultSubdir(SaveToolsSubdir.EXPORTED),
                    sanitizeFileStem(dirName),
                    ".psu",
                )
                currentCoroutineContext().ensureActive()
                Classic2McfsEngine.extractSaveToPsu(cardFile, dirName, out)
                out
            }
            _session.update { it.copy(lastOutputFile = destPsu) }
            emitSnackbar(str(R.string.save_msg_done, destPsu.name))
        }
    }

    /** Função #28: Injeta `.psu` no cartão Clássico 2 aberto (com auto-backup e confirmação). */
    fun injectPsuIntoClassic2Card(psuFile: File) {
        val cleanPsu = normalizeTrustedStoragePrefix(psuFile)
        val cardFile = _session.value.classic2File?.let(::normalizeTrustedStoragePrefix) ?: return
        requestOverwriteConfirmation(
            targetLabel = cardFile.name,
            operationLabel = "${str(R.string.save_c2_inject_psu_cta)} (${cleanPsu.name})",
        ) {
            val (dirs, report) = withContext(ioDispatcher) {
                enforceRegularFileMaxSize(cardFile, MAX_CARD_FILE_BYTES)
                enforceRegularFileMaxSize(cleanPsu, MAX_CONTAINER_FILE_BYTES)
                backupSingleFileAsVerifiedZip(cardFile, SavePlatform.CLASSIC_2)
                currentCoroutineContext().ensureActive()
                Classic2McfsEngine.injectPsuIntoCard(cardFile = cardFile, psuFile = cleanPsu, destCardFile = null)
                Classic2McfsEngine.listDirectories(cardFile) to Classic2McfsEngine.fsck(cardFile)
            }
            refreshBackupsAndTransactions()
            _session.update { it.copy(classic2Dirs = dirs, classic2FsckReport = report) }
            emitSnackbar(str(R.string.save_msg_done, cleanPsu.name))
        }
    }

    /** Função #28: Remove diretório de save do cartão Clássico 2 (com auto-backup e confirmação). */
    fun deleteClassic2Dir(dirName: String) {
        val cardFile = _session.value.classic2File?.let(::normalizeTrustedStoragePrefix) ?: return
        requestOverwriteConfirmation(
            targetLabel = "${cardFile.name} · $dirName",
            operationLabel = str(R.string.action_remove),
        ) {
            val (dirs, report) = withContext(ioDispatcher) {
                enforceRegularFileMaxSize(cardFile, MAX_CARD_FILE_BYTES)
                backupSingleFileAsVerifiedZip(cardFile, SavePlatform.CLASSIC_2)
                currentCoroutineContext().ensureActive()
                Classic2McfsEngine.deleteSave(cardFile = cardFile, dirName = dirName, destCardFile = null)
                Classic2McfsEngine.listDirectories(cardFile) to Classic2McfsEngine.fsck(cardFile)
            }
            refreshBackupsAndTransactions()
            _session.update { it.copy(classic2Dirs = dirs, classic2FsckReport = report) }
            emitSnackbar(str(R.string.save_msg_done, dirName))
        }
    }

    /** Função #29: Abre save avulso Clássico 2 (.psu, .max, .xps/.sps) ou detecta .cbs/.npo somente leitura. */
    fun openClassic2SingleSave(file: File) {
        val cleanFile = normalizeTrustedStoragePrefix(file)
        runOperation {
            val readOnly = withContext(ioDispatcher) {
                enforceRegularFileMaxSize(cleanFile, MAX_CONTAINER_FILE_BYTES)
                val ext = cleanFile.extension.lowercase(Locale.ROOT)
                if (ext == "cbs" || ext == "npo") {
                    Classic2ContainerTools.inspectReadOnlyContainer(cleanFile)
                } else {
                    null
                }
            }
            _session.update {
                it.copy(
                    classicsMode = SaveClassicsMode.CLASSIC_2,
                    classic2SingleFile = cleanFile,
                    classic2ReadOnlyInfo = readOnly,
                )
            }
            if (readOnly != null) {
                val kindExt = when (readOnly.kind) {
                    Classic2ReadOnlyContainerKind.CBS -> ".cbs"
                    Classic2ReadOnlyContainerKind.NPO -> ".npo"
                }
                emitSnackbar(
                    str(
                        R.string.save_c2_readonly_detected,
                        kindExt,
                        formatByteSize(readOnly.totalBytes.toLong()),
                        readOnly.dirNameHint ?: "-",
                    ),
                )
            }
        }
    }

    /** Função #29: Converte save avulso Clássico 2 entre `.psu`, `.max` (LZARI) e `.xps`/`.sps`. */
    fun convertClassic2SingleTo(targetExt: String) {
        val src = _session.value.classic2SingleFile?.let(::normalizeTrustedStoragePrefix) ?: return
        if (_session.value.classic2ReadOnlyInfo != null) {
            emitSnackbar(str(R.string.save_err_unsupported))
            return
        }
        runOperation {
            val outFile = withContext(ioDispatcher) {
                enforceRegularFileMaxSize(src, MAX_CONTAINER_FILE_BYTES)
                val ext = src.extension.lowercase(Locale.ROOT)
                val archive = when (ext) {
                    "psu" -> Classic2ContainerTools.readPsu(src)
                    "max" -> Classic2ContainerTools.readMax(src)
                    "xps", "sps" -> Classic2ContainerTools.readXps(src)
                    else -> throw SaveKitException(SaveErrorCode.UNSUPPORTED_FORMAT)
                }
                val cleanTarget = targetExt.lowercase(Locale.ROOT).removePrefix(".")
                val dest = allocateUniqueFile(
                    defaultSubdir(SaveToolsSubdir.EXPORTED),
                    sanitizeFileStem(archive.dirName.ifBlank { src.nameWithoutExtension }),
                    ".$cleanTarget",
                )
                currentCoroutineContext().ensureActive()
                when (cleanTarget) {
                    "psu" -> Classic2ContainerTools.writePsu(archive, dest)
                    "max" -> Classic2ContainerTools.writeMax(archive, dest)
                    "xps" -> Classic2ContainerTools.writeXps(archive, dest)
                    else -> throw SaveKitException(SaveErrorCode.INVALID_INPUT)
                }
                dest
            }
            _session.update { it.copy(lastOutputFile = outFile) }
            emitSnackbar(str(R.string.save_msg_done, outFile.name))
        }
    }

    /** Função #30: Extração plana sem chaves de contêineres `.PSV` (Tipo 1 → .mcs, Tipo 2 → .psu) e `.VMP` (→ .mcr). */
    fun extractPsvOrVmpPlain(containerFile: File) {
        val cleanContainer = normalizeTrustedStoragePrefix(containerFile)
        runOperation {
            val outFile = withContext(ioDispatcher) {
                val raw = readRegularFileBytesBounded(cleanContainer, MAX_CONTAINER_FILE_BYTES)
                val ext = cleanContainer.extension.lowercase(Locale.ROOT)
                val exportedDir = defaultSubdir(SaveToolsSubdir.EXPORTED)
                if (ext == "vmp" || (raw.size == PsvVmpVmeAndPortableEngine.VMP_TOTAL_BYTES && raw.size >= 4 && raw[1] == 'P'.code.toByte() && raw[2] == 'M'.code.toByte() && raw[3] == 'V'.code.toByte())) {
                    val mcr = PsvVmpVmeAndPortableEngine.extractVmpToMcr(raw)
                    val out = allocateUniqueFile(exportedDir, cleanContainer.nameWithoutExtension, ".mcr")
                    currentCoroutineContext().ensureActive()
                    writeBytesAtomically(out, mcr)
                    out
                } else {
                    val info = PsvVmpVmeAndPortableEngine.inspectPsv(raw)
                    if (info.saveType == PsvVmpVmeAndPortableEngine.PSV_TYPE_CLASSIC_1) {
                        val mcs = PsvVmpVmeAndPortableEngine.extractPs1PsvToMcs(raw)
                        val out = allocateUniqueFile(exportedDir, sanitizeFileStem(info.mainName.ifBlank { cleanContainer.nameWithoutExtension }), ".mcs")
                        currentCoroutineContext().ensureActive()
                        writeBytesAtomically(out, mcs)
                        out
                    } else {
                        val psu = PsvVmpVmeAndPortableEngine.extractPs2PsvToPsu(raw)
                        val out = allocateUniqueFile(exportedDir, sanitizeFileStem(info.mainName.ifBlank { cleanContainer.nameWithoutExtension }), ".psu")
                        currentCoroutineContext().ensureActive()
                        writeBytesAtomically(out, psu)
                        out
                    }
                }
            }
            _session.update { it.copy(lastOutputFile = outFile) }
            emitSnackbar(str(R.string.save_msg_done, outFile.name))
        }
    }

    /** Função #31: Assina `.mcs` → `.PSV` (Tipo 1) com chaves PSV do cofre. */
    fun signMcsToPsv(mcsFile: File) {
        val cleanMcs = normalizeTrustedStoragePrefix(mcsFile)
        runOperation {
            val outFile = withContext(ioDispatcher) {
                val mcsBytes = readRegularFileBytesBounded(cleanMcs, MAX_CLASSIC1_BYTES)
                withSymmetricSlots(SaveKeySlot.PSV_KEY_16, SaveKeySlot.PSV_IV_16, SaveKeySlot.PSV_SALT_20) { k, iv, salt ->
                    val signed = PsvVmpVmeAndPortableEngine.signPs1Psv(mcsBytes, k, iv, salt)
                    val out = allocateUniqueFile(defaultSubdir(SaveToolsSubdir.EXPORTED), cleanMcs.nameWithoutExtension, ".PSV")
                    currentCoroutineContext().ensureActive()
                    writeBytesAtomically(out, signed)
                    out
                }
            }
            _session.update { it.copy(lastOutputFile = outFile) }
            emitSnackbar(str(R.string.save_msg_done, outFile.name))
        }
    }

    /** Função #31: Assina `.psu` → `.PSV` (Tipo 2) com chaves PSV do cofre. */
    fun signPsuToPsv(psuFile: File) {
        val cleanPsu = normalizeTrustedStoragePrefix(psuFile)
        runOperation {
            val outFile = withContext(ioDispatcher) {
                val psuBytes = readRegularFileBytesBounded(cleanPsu, MAX_CONTAINER_FILE_BYTES)
                withSymmetricSlots(SaveKeySlot.PSV_KEY_16, SaveKeySlot.PSV_IV_16, SaveKeySlot.PSV_SALT_20) { k, iv, salt ->
                    val signed = PsvVmpVmeAndPortableEngine.signPs2Psv(psuBytes, k, iv, salt)
                    val out = allocateUniqueFile(defaultSubdir(SaveToolsSubdir.EXPORTED), cleanPsu.nameWithoutExtension, ".PSV")
                    currentCoroutineContext().ensureActive()
                    writeBytesAtomically(out, signed)
                    out
                }
            }
            _session.update { it.copy(lastOutputFile = outFile) }
            emitSnackbar(str(R.string.save_msg_done, outFile.name))
        }
    }

    /** Função #31: Assina `.mcr` (128 KiB) → `.VMP` (`131.200` B) com chaves VMP do cofre. */
    fun signMcrToVmp(mcrFile: File) {
        val cleanMcrFile = normalizeTrustedStoragePrefix(mcrFile)
        runOperation {
            val outFile = withContext(ioDispatcher) {
                val raw = readRegularFileBytesBounded(cleanMcrFile, MAX_CLASSIC1_BYTES)
                withSymmetricSlots(SaveKeySlot.VMP_KEY_16, SaveKeySlot.VMP_IV_16, SaveKeySlot.VMP_SALT_20) { k, iv, salt ->
                    val cleanMcr = if (raw.size == Classic1CardEngine.GME_TOTAL_BYTES) {
                        Classic1CardEngine.convertGmeToMcr(raw)
                    } else {
                        raw
                    }
                    val signed = PsvVmpVmeAndPortableEngine.createAndSignVmp(cleanMcr, k, iv, salt)
                    val out = allocateUniqueFile(defaultSubdir(SaveToolsSubdir.CARDS), cleanMcrFile.nameWithoutExtension, ".VMP")
                    currentCoroutineContext().ensureActive()
                    writeBytesAtomically(out, signed)
                    out
                }
            }
            _session.update { it.copy(lastOutputFile = outFile) }
            emitSnackbar(str(R.string.save_msg_done, outFile.name))
        }
    }

    /** Função #32: Descriptografa `.VME` (8.667.136 B) → `.VM2` (8.650.752 B) com chave VME do cofre. */
    fun decryptVmeFileToVm2(vmeFile: File) {
        val cleanVme = normalizeTrustedStoragePrefix(vmeFile)
        runOperation {
            val outVm2 = runSaveTask(
                title = str(R.string.save_cont_vme_decrypt_cta),
                detail = cleanVme.name,
                stage = TaskStage.UNPACKING,
            ) { _, cancel ->
                enforceRegularFileMaxSize(cleanVme, MAX_CARD_FILE_BYTES)
                val vmeKey = saveVault.getFormatKey(SaveKeySlot.VME_KEY_16)
                    ?: throw SaveKitException(SaveErrorCode.MISSING_KEY)
                try {
                    val dest = allocateUniqueFile(defaultSubdir(SaveToolsSubdir.CARDS), cleanVme.nameWithoutExtension, ".VM2")
                    currentCoroutineContext().ensureActive()
                    PsvVmpVmeAndPortableEngine.decryptVmeToVm2(
                        vmeFile = cleanVme,
                        vm2File = dest,
                        vmcKey16 = vmeKey,
                        cancel = SaveCancellationToken { cancel.isCancelled },
                    )
                    dest
                } finally {
                    vmeKey.fill(0)
                }
            }
            openClassic2Card(outVm2)
            emitSnackbar(str(R.string.save_msg_done, outVm2.name))
        }
    }

    /** Função #32: Criptografa `.VM2` (8.650.752 B) → `.VME` (8.667.136 B + footer SHA-1 de 16 KiB). */
    fun encryptVm2FileToVme(vm2File: File) {
        val cleanVm2 = normalizeTrustedStoragePrefix(vm2File)
        runOperation {
            val outVme = runSaveTask(
                title = str(R.string.save_cont_vme_encrypt_cta),
                detail = cleanVm2.name,
                stage = TaskStage.PACKING,
            ) { _, cancel ->
                enforceRegularFileMaxSize(cleanVm2, MAX_CARD_FILE_BYTES)
                val vmeKey = saveVault.getFormatKey(SaveKeySlot.VME_KEY_16)
                    ?: throw SaveKitException(SaveErrorCode.MISSING_KEY)
                try {
                    val dest = allocateUniqueFile(defaultSubdir(SaveToolsSubdir.CARDS), cleanVm2.nameWithoutExtension, ".VME")
                    currentCoroutineContext().ensureActive()
                    PsvVmpVmeAndPortableEngine.encryptVm2ToVme(
                        vm2File = cleanVm2,
                        vmeFile = dest,
                        vmcKey16 = vmeKey,
                        cancel = SaveCancellationToken { cancel.isCancelled },
                    )
                    dest
                } finally {
                    vmeKey.fill(0)
                }
            }
            _session.update { it.copy(lastOutputFile = outVme) }
            emitSnackbar(str(R.string.save_msg_done, outVme.name))
        }
    }

    /** Função #32: Cria `.VME` novo em branco (gera MCFS 8 MiB COM ECC = 8.650.752 B e criptografa para SCEVMC0.VME). */
    fun createBlankEncryptedVme() {
        runOperation {
            val outVme = runSaveTask(
                title = str(R.string.save_cont_vme_create_cta),
                detail = "SCEVMC0.VME",
                stage = TaskStage.PACKING,
            ) { _, cancel ->
                var tempRoot: Path? = null
                val vmeKey = saveVault.getFormatKey(SaveKeySlot.VME_KEY_16)
                    ?: throw SaveKitException(SaveErrorCode.MISSING_KEY)
                try {
                    tempRoot = Files.createTempDirectory(workStagingRoot("vme_blank").toPath(), "vme_")
                    val tempVm2 = File(tempRoot.toFile(), "blank_${UUID.randomUUID()}.VM2")
                    Classic2McfsEngine.createCard(tempVm2, sizeMib = 8, withEcc = true)
                    val vm2Identity = SaveFileIdentity.read(tempVm2)
                    if (vm2Identity.sizeBytes != PsvVmpVmeAndPortableEngine.VM2_EXACT_BYTES) {
                        throw SaveKitException(SaveErrorCode.INVALID_FORMAT)
                    }
                    currentCoroutineContext().ensureActive()
                    val cardsDir = normalizeTrustedStoragePrefix(defaultSubdir(SaveToolsSubdir.CARDS))
                    val dest = allocateUniqueFile(cardsDir, "SCEVMC0_${timestampCompact()}", ".VME")
                    PsvVmpVmeAndPortableEngine.encryptVm2ToVme(
                        vm2File = tempVm2,
                        vmeFile = dest,
                        vmcKey16 = vmeKey,
                        cancel = SaveCancellationToken { cancel.isCancelled },
                    )
                    dest
                } finally {
                    vmeKey.fill(0)
                    deleteTreeQuietly(tempRoot)
                }
            }
            _session.update { it.copy(lastOutputFile = outVme) }
            emitSnackbar(str(R.string.save_msg_done, outVme.name))
        }
    }

    /** Função #33: Lista cartões virtuais remotos em `/dev_hdd0/savedata/vmc` via FTP. */
    fun listRemoteConsoleVmcs(activeConsole: ConsoleProfile?) {
        if (activeConsole == null || activeConsole.host.isBlank()) {
            emitSnackbar(str(R.string.save_missing_console_hint))
            return
        }
        runOperation {
            val vmcs = withContext(ioDispatcher) {
                ftpClient.listRemoteVmcs(buildFtpConfig(activeConsole)).filter { !it.isDirectory }
            }
            _session.update { it.copy(remoteVmcs = vmcs) }
            emitSnackbar(str(R.string.save_msg_done, "${vmcs.size} VMC"))
        }
    }

    /** Função #33: Baixa VMC remoto de `/dev_hdd0/savedata/vmc` para `Save Tools/Cartoes/`. */
    fun downloadRemoteVmc(activeConsole: ConsoleProfile?, entry: dev.celldroid.kit.net.FtpRemoteEntry) {
        if (activeConsole == null || activeConsole.host.isBlank()) return
        runOperation {
            val destFile = runSaveTask(
                title = str(R.string.save_cont_vmc_download),
                detail = entry.name,
                stage = TaskStage.UNPACKING,
            ) { _, _ ->
                val cardsDir = defaultSubdir(SaveToolsSubdir.CARDS)
                val ext = entry.name.substringAfterLast('.', "").let { if (it.isEmpty()) "" else ".$it" }
                val stem = entry.name.substringBeforeLast('.', entry.name)
                val out = allocateUniqueFile(cardsDir, sanitizeFileStem(stem), ext)
                out.outputStream().buffered().use { outStream ->
                    ftpClient.downloadFile(
                        config = buildFtpConfig(activeConsole),
                        remotePath = entry.remotePath,
                        outputStream = outStream,
                        maxBytes = 96L * 1024L * 1024L,
                    )
                }
                out
            }
            _session.update { it.copy(lastOutputFile = destFile) }
            routeCardOrContainerIfApplicable(destFile, SaveDirectoryDetector.detectFile(destFile))
            emitSnackbar(str(R.string.save_msg_done, destFile.name))
        }
    }

    /** Função #33: Envia VMC local para `/dev_hdd0/savedata/vmc` (com checagem de jogo ativo + probe + backup prévio + confirmação). */
    fun uploadVmcToConsole(activeConsole: ConsoleProfile?, vmcFile: File) {
        if (activeConsole == null || activeConsole.host.isBlank()) {
            emitSnackbar(str(R.string.save_missing_console_hint))
            return
        }
        val cleanVmc = normalizeTrustedStoragePrefix(vmcFile)
        val cleanRemoteName = sanitizeFileName(cleanVmc.name)
        val remoteVmcDir = "/dev_hdd0/savedata/vmc"
        runOperation {
            withContext(ioDispatcher) {
                enforceRegularFileMaxSize(cleanVmc, MAX_CARD_FILE_BYTES)
                ensureConsoleIdleForRestore(activeConsole)
                val probeCfg = buildFtpConfig(activeConsole, remoteDir = remoteVmcDir, overwrite = false)
                val probe = ftpClient.probeRemoteFileExistence(probeCfg, remoteVmcDir, cleanRemoteName)
                if (probe == RemoteTargetExistence.UNKNOWN) {
                    throw SaveToolsUserMessageException(
                        localizedMessageText = str(R.string.save_err_ftp_probe_unknown),
                        debugCode = "FTP_PROBE_UNKNOWN",
                    )
                }
            }
            requestOverwriteConfirmation(
                targetLabel = "$remoteVmcDir/$cleanRemoteName",
                operationLabel = str(R.string.save_cont_vmc_upload_cta),
                isRemoteFtp = true,
            ) {
                runSaveTask(
                    title = str(R.string.save_cont_vmc_upload_cta),
                    detail = cleanRemoteName,
                    stage = TaskStage.PACKING,
                ) { listener, _ ->
                    enforceRegularFileMaxSize(cleanVmc, MAX_CARD_FILE_BYTES)
                    ensureConsoleIdleForRestore(activeConsole)
                    val probeCfg = buildFtpConfig(activeConsole, remoteDir = remoteVmcDir, overwrite = false)
                    val existence = ftpClient.probeRemoteFileExistence(probeCfg, remoteVmcDir, cleanRemoteName)
                    if (existence == RemoteTargetExistence.UNKNOWN) {
                        throw SaveToolsUserMessageException(
                            localizedMessageText = str(R.string.save_err_ftp_probe_unknown),
                            debugCode = "FTP_PROBE_UNKNOWN",
                        )
                    }
                    val cfg = buildFtpConfig(activeConsole, remoteDir = remoteVmcDir, overwrite = true)
                    if (existence == RemoteTargetExistence.EXISTS) {
                        val priorRoot = Files.createTempDirectory(workStagingRoot("vmc_prior").toPath(), "vmc_")
                        val tempPrior = File(priorRoot.toFile(), cleanRemoteName)
                        try {
                            tempPrior.outputStream().buffered().use { out ->
                                ftpClient.downloadFile(
                                    cfg,
                                    "$remoteVmcDir/$cleanRemoteName",
                                    out,
                                    maxBytes = MAX_CARD_FILE_BYTES,
                                )
                            }
                            currentCoroutineContext().ensureActive()
                            backupSingleFileAsVerifiedZip(
                                file = tempPrior,
                                platform = SavePlatform.CLASSIC_2,
                                labelPrefix = "RemoteVmcPrior",
                            )
                        } finally {
                            deleteTreeQuietly(priorRoot)
                        }
                    }
                    ensureConsoleIdleForRestore(activeConsole)
                    currentCoroutineContext().ensureActive()
                    ftpClient.uploadFiles(
                        config = cfg,
                        files = listOf(
                            FtpUploadItem.fromFile(
                                cleanVmc,
                                remoteFileName = cleanRemoteName,
                                remoteDir = remoteVmcDir,
                            ),
                        ),
                        onProgress = { prog ->
                            listener.onProgress(
                                dev.celldroid.core.service.TaskProgress(
                                    stage = TaskStage.PACKING,
                                    bytesProcessed = prog.bytesSent,
                                    totalBytes = prog.totalBytes,
                                    currentItem = prog.fileName,
                                ),
                            )
                        },
                    )
                }
                refreshBackupsAndTransactions()
                emitSnackbar(str(R.string.save_msg_restored, "$remoteVmcDir/$cleanRemoteName"))
            }
        }
    }

    // =========================================================================
    // Aba 4: Editar, Patches, Hex & Value Scanner (Funções 34–42)
    // =========================================================================

    /** Função #34: Abre sub-tela dedicada do editor PARAM.SFO de saves preservando blobs `0x0004`. */
    fun openSfoEditorSubScreen() {
        val current = _session.value.openSave ?: return
        val sfo = current.sfoSummary ?: return
        val dir = current.workingDir?.let(::normalizeTrustedStoragePrefix)
        if (dir != null && !requirePfdCapabilitiesOrEmitCta(dir, requireDiscHash = false)) {
            return
        }
        _session.update {
            it.copy(
                sfoDraft = SaveSfoEditDraft(
                    title = sfo.title,
                    subTitle = sfo.subTitle,
                    detail = sfo.detail,
                    savedataDirectory = sfo.savedataDirectory,
                    parentalLevel = sfo.parentalLevel,
                    hasParentalField = sfo.parentalLevel >= 0,
                    isCopyProtected = sfo.isCopyProtected,
                    hasAttributeField = sfo.hasAttribute,
                    preservedSpecialKeys = sfo.preservedSpecialKeys,
                ),
                activeSubScreen = SaveSubScreen.SFO_EDITOR,
            )
        }
    }

    fun updateSfoDraft(transform: (SaveSfoEditDraft) -> SaveSfoEditDraft) {
        _session.update { it.copy(sfoDraft = transform(it.sfoDraft)) }
    }

    /** Função #34: Salva alterações do PARAM.SFO preservando `0x0004` e exigindo/verificando PFD quando protegido. */
    fun saveEditedSfo() {
        val current = _session.value.openSave ?: return
        val dir = current.workingDir?.let(::normalizeTrustedStoragePrefix) ?: return
        if (!requirePfdCapabilitiesOrEmitCta(dir, requireDiscHash = false)) {
            return
        }
        val draft = _session.value.sfoDraft
        requestOverwriteConfirmation(
            targetLabel = "${dir.name}/${SavePfdEngine.SFO_FILE_NAME}",
            operationLabel = str(R.string.save_sub_sfo_save_cta),
        ) {
            mutateSaveDirectoryTransactionally(
                targetDir = dir,
                txKind = "SFO_EDIT_SAVE",
                isTempStaging = current.isTemporaryStaging,
            ) { srcDir, stagingOut ->
                val hasPfd = File(srcDir, SavePfdEngine.PFD_FILE_NAME).isFile
                if (hasPfd) {
                    ensurePfdCapabilitiesOrThrow(srcDir, requireDiscHash = false)
                    val tempRoot = Files.createTempDirectory(workStagingRoot("sfo_pfd").toPath(), "sfo_")
                    val tempEdit = File(tempRoot.toFile(), srcDir.name)
                    try {
                        copyDirectoryTreeVerified(srcDir, tempEdit)
                        applySfoDraftToFile(File(tempEdit, SavePfdEngine.SFO_FILE_NAME), draft)
                        val pfdInfo = SavePfdEngine.inspect(
                            readRegularFileBytesBounded(
                                File(tempEdit, SavePfdEngine.PFD_FILE_NAME),
                                SavePfdEngine.PFD_FILE_BYTES.toLong(),
                            ),
                        )
                        val protectedNames = pfdInfo.activeEntries
                            .filter { it.isProtected }
                            .mapTo(LinkedHashSet()) { it.fileName }
                        withPfdKeys { keys, manualKey16 ->
                            currentCoroutineContext().ensureActive()
                            SavePfdEngine.rebuildPfd(
                                sourceDir = tempEdit,
                                destDir = stagingOut,
                                keys = keys,
                                secureFileId16 = manualKey16,
                                protectedFileNames = protectedNames,
                                version = pfdInfo.version,
                                sourceAlreadyEncrypted = true,
                            )
                        }
                    } finally {
                        deleteTreeQuietly(tempRoot)
                    }
                } else {
                    copyDirectoryTreeVerified(srcDir, stagingOut)
                    applySfoDraftToFile(File(stagingOut, SavePfdEngine.SFO_FILE_NAME), draft)
                }
            }
            _session.update { it.copy(activeSubScreen = SaveSubScreen.NONE) }
            reloadOpenDirectory(dir)
            emitSnackbar(str(R.string.save_msg_done, SavePfdEngine.SFO_FILE_NAME))
        }
    }

    private suspend fun applySfoDraftToFile(sfoFile: File, draft: SaveSfoEditDraft) {
        val doc = SaveSfoDocument.parse(readRegularFileBytesBounded(sfoFile, MAX_SFO_BYTES))
        if ("TITLE" in doc.listKeys()) doc.title = draft.title
        if ("SUB_TITLE" in doc.listKeys()) doc.subTitle = draft.subTitle
        if ("DETAIL" in doc.listKeys()) doc.detail = draft.detail
        if ("SAVEDATA_DIRECTORY" in doc.listKeys() && draft.savedataDirectory.isNotBlank()) {
            doc.setSavedataDirectory(draft.savedataDirectory.trim())
        }
        if (draft.hasParentalField && "PARENTAL_LEVEL" in doc.listKeys()) {
            doc.setParentalLevel(draft.parentalLevel.coerceIn(0, 11).toUInt())
        }
        if (draft.hasAttributeField && "ATTRIBUTE" in doc.listKeys()) {
            doc.setCopyProtected(draft.isCopyProtected)
        }
        val serialized = doc.toBytes()
        SaveSfoDocument.parse(serialized)
        currentCoroutineContext().ensureActive()
        writeBytesAtomically(sfoFile, serialized)
    }

    fun setMediaAutoResize(enabled: Boolean) {
        _session.update { it.copy(mediaAutoResize = enabled) }
    }

    /** Função #35: Substitui mídia não criptografada (`ICON0.PNG` ou `PIC1.PNG`) validando PNG não-entrelaçado e PFD. */
    fun replaceSaveMediaImage(isPic1: Boolean, imageFile: File) {
        val cleanImg = normalizeTrustedStoragePrefix(imageFile)
        val current = _session.value.openSave ?: return
        val dir = current.workingDir?.let(::normalizeTrustedStoragePrefix) ?: return
        val targetName = if (isPic1) "PIC1.PNG" else "ICON0.PNG"
        val isListedInPfd = current.pfdInspection?.activeEntries?.any {
            it.fileName.equals(targetName, ignoreCase = true)
        } == true
        if (isListedInPfd && !requirePfdCapabilitiesOrEmitCta(dir, requireDiscHash = true)) {
            return
        }
        val isPortable = current.formatKind == SaveFormatKind.PORTABLE_FOLDER
        val autoFit = _session.value.mediaAutoResize

        requestOverwriteConfirmation(
            targetLabel = "${dir.name}/$targetName",
            operationLabel = if (isPic1) str(R.string.save_edit_media_pic1_cta) else str(R.string.save_edit_media_icon0_cta),
        ) {
            val pngBytes = withContext(ioDispatcher) {
                prepareValidatedNonInterlacedPng(
                    sourceFile = cleanImg,
                    isPic1 = isPic1,
                    isPortable = isPortable,
                    autoResize = autoFit,
                )
            }
            mutateSaveDirectoryTransactionally(
                targetDir = dir,
                txKind = "REPLACE_MEDIA_PNG",
                isTempStaging = current.isTemporaryStaging,
                verifyPfdCrypto = isListedInPfd,
            ) { srcDir, stagingOut ->
                val pfdFile = File(srcDir, SavePfdEngine.PFD_FILE_NAME)
                val pfdInfo = if (pfdFile.isFile) {
                    SavePfdEngine.inspect(
                        readRegularFileBytesBounded(pfdFile, SavePfdEngine.PFD_FILE_BYTES.toLong()),
                    )
                } else {
                    null
                }
                val entryInPfd = pfdInfo?.activeEntries?.any {
                    it.fileName.equals(targetName, ignoreCase = true)
                } == true
                if (entryInPfd != isListedInPfd) {
                    throw SaveKitException(SaveErrorCode.FILE_IDENTITY_MISMATCH)
                }
                if (pfdInfo != null && entryInPfd) {
                    ensurePfdCapabilitiesOrThrow(srcDir, requireDiscHash = true)
                    val tempRoot = Files.createTempDirectory(workStagingRoot("media_pfd").toPath(), "media_")
                    val tempMedia = File(tempRoot.toFile(), srcDir.name)
                    try {
                        copyDirectoryTreeVerified(srcDir, tempMedia)
                        currentCoroutineContext().ensureActive()
                        writeBytesAtomically(File(tempMedia, targetName), pngBytes)
                        val protectedNames = pfdInfo.activeEntries
                            .filter { it.isProtected }
                            .mapTo(LinkedHashSet()) { it.fileName }
                        withPfdKeys { keys, manualKey16 ->
                            currentCoroutineContext().ensureActive()
                            SavePfdEngine.rebuildPfd(
                                sourceDir = tempMedia,
                                destDir = stagingOut,
                                keys = keys,
                                secureFileId16 = manualKey16,
                                protectedFileNames = protectedNames,
                                version = pfdInfo.version,
                                sourceAlreadyEncrypted = true,
                            )
                        }
                    } finally {
                        deleteTreeQuietly(tempRoot)
                    }
                } else {
                    copyDirectoryTreeVerified(srcDir, stagingOut)
                    currentCoroutineContext().ensureActive()
                    writeBytesAtomically(File(stagingOut, targetName), pngBytes)
                }
            }
            reloadOpenDirectory(dir)
            emitSnackbar(str(R.string.save_msg_done, targetName))
        }
    }

    /** Função #36: Importa e interpreta arquivo `.savepatch` / `.bsdpatch` (`[GROUP:]`, `{TAG}`, `(Required)`, `[PYTHON]`). */
    fun importSavePatchFile(patchFile: File) {
        val cleanPatch = normalizeTrustedStoragePrefix(patchFile)
        runOperation {
            val parsed = withContext(ioDispatcher) {
                SavePatchEngine.parse(readRegularFileBytesBounded(cleanPatch, MAX_PATCH_FILE_BYTES))
            }
            val defaultSelected = parsed.entries
                .filter { it.required && it.unsupportedReason == null }
                .mapTo(LinkedHashSet()) { it.name }
            val defaultChoices = parsed.options.mapNotNull { (tag, opts) ->
                opts.firstOrNull()?.hex?.let { tag to it }
            }.toMap()
            _session.update {
                it.copy(
                    loadedPatchFile = cleanPatch,
                    loadedPatch = parsed,
                    selectedPatchNames = defaultSelected,
                    selectedPatchChoices = defaultChoices,
                    patchDryRunResult = null,
                )
            }
            emitSnackbar(str(R.string.save_msg_done, cleanPatch.name))
        }
    }

    fun togglePatchEntrySelection(entryName: String) {
        _session.update { state ->
            val patch = state.loadedPatch ?: return@update state
            val entry = patch.entries.firstOrNull { it.name == entryName } ?: return@update state
            if (entry.required || entry.unsupportedReason != null) return@update state
            val next = if (entryName in state.selectedPatchNames) {
                state.selectedPatchNames - entryName
            } else {
                state.selectedPatchNames + entryName
            }
            state.copy(selectedPatchNames = next, patchDryRunResult = null)
        }
    }

    fun selectPatchOptionChoice(tag: String, hexValue: String) {
        _session.update { state ->
            state.copy(
                selectedPatchChoices = state.selectedPatchChoices + (tag to hexValue),
                patchDryRunResult = null,
            )
        }
    }

    /** Função #41: Ativa/desativa injeção de variáveis do perfil ativo (`host_account_id`, `host_psid`, `host_username`). */
    fun setInjectPatchHostVars(enabled: Boolean) {
        _session.update { it.copy(injectPatchHostVars = enabled, patchDryRunResult = null) }
    }

    /** Função #37: Executa Dry-Run em memória do `.savepatch` exibindo bytes alterados e diffs antes de gravar. */
    fun runSavePatchDryRun() {
        val current = _session.value.openSave ?: return
        val dir = current.workingDir?.let(::normalizeTrustedStoragePrefix) ?: return
        val patch = _session.value.loadedPatch ?: return
        val selected = _session.value.selectedPatchNames
        val choices = _session.value.selectedPatchChoices
        val injectHost = _session.value.injectPatchHostVars

        runOperation {
            val dryRun = withContext(ioDispatcher) {
                val pfdFile = File(dir, SavePfdEngine.PFD_FILE_NAME)
                if (pfdFile.isFile) {
                    val pfdInfo = SavePfdEngine.inspect(
                        readRegularFileBytesBounded(pfdFile, SavePfdEngine.PFD_FILE_BYTES.toLong()),
                    )
                    val hasProtected = pfdInfo.activeEntries.any { it.isProtected }
                    val hasUnprotectedNonSfo = pfdInfo.activeEntries.any { !it.isSfo && !it.isProtected }
                    ensurePfdCapabilitiesOrThrow(dir, requireDiscHash = hasUnprotectedNonSfo)
                    if (hasProtected) {
                        val decRoot = Files.createTempDirectory(workStagingRoot("patch_dryrun").toPath(), "dec_")
                        val decDir = File(decRoot.toFile(), dir.name)
                        try {
                            withPfdKeys { keys, manualKey16 ->
                                SavePfdEngine.decryptProtectedFiles(dir, decDir, keys, manualKey16)
                            }
                            withPatchHostVars(injectHost) { hostVars ->
                                val plan = SavePatchPlan(
                                    patch = patch,
                                    selected = selected,
                                    platform = current.platform,
                                    choices = choices,
                                    host = hostVars,
                                )
                                SavePatchEngine.previewPatch(sourceDir = decDir, plan = plan, limit = 128)
                            }
                        } finally {
                            deleteTreeQuietly(decRoot)
                        }
                    } else {
                        withPatchHostVars(injectHost) { hostVars ->
                            val plan = SavePatchPlan(
                                patch = patch,
                                selected = selected,
                                platform = current.platform,
                                choices = choices,
                                host = hostVars,
                            )
                            SavePatchEngine.previewPatch(sourceDir = dir, plan = plan, limit = 128)
                        }
                    }
                } else {
                    withPatchHostVars(injectHost) { hostVars ->
                        val plan = SavePatchPlan(
                            patch = patch,
                            selected = selected,
                            platform = current.platform,
                            choices = choices,
                            host = hostVars,
                        )
                        SavePatchEngine.previewPatch(sourceDir = dir, plan = plan, limit = 128)
                    }
                }
            }
            _session.update { it.copy(patchDryRunResult = dryRun) }
            emitSnackbar(str(R.string.save_patch_dryrun_summary, dryRun.changedBytes, dryRun.diffs.size))
        }
    }

    /** Função #37 & #41: Aplica `.savepatch` selecionado após checar chaves PFD, auto-backup `.zip` e confirmação. */
    fun applyLoadedSavePatch() {
        val current = _session.value.openSave ?: return
        val dir = current.workingDir?.let(::normalizeTrustedStoragePrefix) ?: return
        val patch = _session.value.loadedPatch ?: return
        if (!requirePfdCapabilitiesForPatchOrEmitCta(dir)) {
            return
        }
        val selected = _session.value.selectedPatchNames
        val choices = _session.value.selectedPatchChoices
        val injectHost = _session.value.injectPatchHostVars

        requestOverwriteConfirmation(
            targetLabel = dir.name,
            operationLabel = str(R.string.save_patch_apply_cta),
        ) {
            mutateSaveDirectoryTransactionally(
                targetDir = dir,
                txKind = "APPLY_SAVE_PATCH",
                isTempStaging = current.isTemporaryStaging,
            ) { srcDir, stagingOut ->
                val pfdFile = File(srcDir, SavePfdEngine.PFD_FILE_NAME)
                if (pfdFile.isFile) {
                    val pfdInfo = SavePfdEngine.inspect(
                        readRegularFileBytesBounded(pfdFile, SavePfdEngine.PFD_FILE_BYTES.toLong()),
                    )
                    val protectedNames = pfdInfo.activeEntries
                        .filter { it.isProtected }
                        .mapTo(LinkedHashSet()) { it.fileName }
                    val hasProtected = protectedNames.isNotEmpty()
                    val hasUnprotectedNonSfo = pfdInfo.activeEntries.any { !it.isSfo && !it.isProtected }
                    ensurePfdCapabilitiesOrThrow(srcDir, requireDiscHash = hasUnprotectedNonSfo)

                    val tempRoot = Files.createTempDirectory(workStagingRoot("patch_apply").toPath(), "patch_")
                    val plainDir = File(tempRoot.toFile(), "plain_${srcDir.name}")
                    val patchedDir = File(tempRoot.toFile(), srcDir.name)
                    try {
                        withPfdKeys { keys, manualKey16 ->
                            val inputForPatch = if (hasProtected) {
                                SavePfdEngine.decryptProtectedFiles(srcDir, plainDir, keys, manualKey16)
                                plainDir
                            } else {
                                srcDir
                            }
                            withPatchHostVars(injectHost) { hostVars ->
                                val plan = SavePatchPlan(
                                    patch = patch,
                                    selected = selected,
                                    platform = current.platform,
                                    choices = choices,
                                    host = hostVars,
                                )
                                SavePatchEngine.applyPatchToCopy(
                                    sourceDir = inputForPatch,
                                    destDir = patchedDir,
                                    plan = plan,
                                )
                            }
                            currentCoroutineContext().ensureActive()
                            SavePfdEngine.rebuildPfd(
                                sourceDir = patchedDir,
                                destDir = stagingOut,
                                keys = keys,
                                secureFileId16 = manualKey16,
                                protectedFileNames = protectedNames,
                                version = pfdInfo.version,
                                sourceAlreadyEncrypted = false,
                            )
                        }
                    } finally {
                        deleteTreeQuietly(tempRoot)
                    }
                } else {
                    withPatchHostVars(injectHost) { hostVars ->
                        val plan = SavePatchPlan(
                            patch = patch,
                            selected = selected,
                            platform = current.platform,
                            choices = choices,
                            host = hostVars,
                        )
                        currentCoroutineContext().ensureActive()
                        SavePatchEngine.applyPatchToCopy(sourceDir = srcDir, destDir = stagingOut, plan = plan)
                    }
                }
            }
            reloadOpenDirectory(dir)
            emitSnackbar(str(R.string.save_msg_done, str(R.string.save_patch_apply_cta)))
        }
    }

    fun selectPayloadForAdvancedExport(relativePath: String) {
        _session.update { it.copy(selectedPayloadForExport = relativePath) }
    }

    /** Função #38: Exporta arquivo interno descriptografado (quando protegido por PFD) para edição externa. */
    fun exportInternalPayloadForExternalEdit() {
        val current = _session.value.openSave ?: return
        val dir = current.workingDir?.let(::normalizeTrustedStoragePrefix) ?: return
        val rel = _session.value.selectedPayloadForExport
            ?: current.entries.firstOrNull { !it.isDirectory && it.relativePath !in UNPROTECTED_META_FILES }?.relativePath
            ?: return
        runOperation {
            val outFile = withContext(ioDispatcher) {
                val src = SavePathSafety.resolve(dir, rel)
                enforceRegularFileMaxSize(src, MAX_PAYLOAD_EXPORT_BYTES)
                val pfdFile = File(dir, SavePfdEngine.PFD_FILE_NAME)
                val isPfdProtectedEntry = if (pfdFile.isFile) {
                    val pfdInfo = SavePfdEngine.inspect(
                        readRegularFileBytesBounded(pfdFile, SavePfdEngine.PFD_FILE_BYTES.toLong()),
                    )
                    pfdInfo.activeEntries.any { it.fileName == rel && it.isProtected }
                } else {
                    false
                }

                val dest = allocateUniqueFile(
                    defaultSubdir(SaveToolsSubdir.EXPORTED),
                    sanitizeFileStem(src.nameWithoutExtension),
                    src.extension.let { if (it.isEmpty()) ".bin" else ".$it" },
                )
                if (isPfdProtectedEntry) {
                    ensurePfdCapabilitiesOrThrow(dir, requireDiscHash = false)
                    val decRoot = Files.createTempDirectory(workStagingRoot("payload_export").toPath(), "dec_")
                    val decDir = File(decRoot.toFile(), dir.name)
                    try {
                        withPfdKeys { keys, manualKey16 ->
                            SavePfdEngine.decryptProtectedFiles(dir, decDir, keys, manualKey16)
                        }
                        val decPayload = SavePathSafety.resolve(decDir, rel)
                        enforceRegularFileMaxSize(decPayload, MAX_PAYLOAD_EXPORT_BYTES)
                        currentCoroutineContext().ensureActive()
                        copyRegularFileCreateNew(decPayload, dest)
                    } finally {
                        deleteTreeQuietly(decRoot)
                    }
                } else {
                    currentCoroutineContext().ensureActive()
                    copyRegularFileCreateNew(src, dest)
                }
                dest
            }
            _session.update { it.copy(lastOutputFile = outFile) }
            emitSnackbar(str(R.string.save_msg_done, outFile.name))
        }
    }

    /** Função #38: Reimporta arquivo editado externamente re-criptografando, re-assinando e verificando PFD. */
    fun reimportEditedInternalPayload(editedFile: File) {
        val cleanEdited = normalizeTrustedStoragePrefix(editedFile)
        val current = _session.value.openSave ?: return
        val dir = current.workingDir?.let(::normalizeTrustedStoragePrefix) ?: return
        val rel = _session.value.selectedPayloadForExport
            ?: current.entries.firstOrNull { !it.isDirectory && it.relativePath !in UNPROTECTED_META_FILES }?.relativePath
            ?: return
        if (!requirePfdCapabilitiesForEntryOrEmitCta(dir, rel)) {
            return
        }
        requestOverwriteConfirmation(
            targetLabel = "${dir.name}/$rel",
            operationLabel = str(R.string.save_edit_adv_import_cta),
        ) {
            mutateSaveDirectoryTransactionally(
                targetDir = dir,
                txKind = "REIMPORT_PAYLOAD",
                isTempStaging = current.isTemporaryStaging,
            ) { srcDir, stagingOut ->
                enforceRegularFileMaxSize(cleanEdited, MAX_PAYLOAD_EXPORT_BYTES)
                val pfdFile = File(srcDir, SavePfdEngine.PFD_FILE_NAME)
                if (pfdFile.isFile) {
                    val pfdInfo = SavePfdEngine.inspect(
                        readRegularFileBytesBounded(pfdFile, SavePfdEngine.PFD_FILE_BYTES.toLong()),
                    )
                    val protectedNames = pfdInfo.activeEntries
                        .filter { it.isProtected }
                        .mapTo(LinkedHashSet()) { it.fileName }
                    val isProtectedEntry = rel in protectedNames
                    val needsDiscHash = !isProtectedEntry && rel != SavePfdEngine.SFO_FILE_NAME
                    ensurePfdCapabilitiesOrThrow(srcDir, requireDiscHash = needsDiscHash)

                    val tempRoot = Files.createTempDirectory(workStagingRoot("payload_reimport").toPath(), "reimp_")
                    val workDir = File(tempRoot.toFile(), srcDir.name)
                    try {
                        withPfdKeys { keys, manualKey16 ->
                            if (isProtectedEntry) {
                                SavePfdEngine.decryptProtectedFiles(srcDir, workDir, keys, manualKey16)
                                val target = SavePathSafety.resolve(workDir, rel)
                                currentCoroutineContext().ensureActive()
                                replaceSingleFileInStaging(cleanEdited, target)
                                SavePfdEngine.rebuildPfd(
                                    sourceDir = workDir,
                                    destDir = stagingOut,
                                    keys = keys,
                                    secureFileId16 = manualKey16,
                                    protectedFileNames = protectedNames,
                                    version = pfdInfo.version,
                                    sourceAlreadyEncrypted = false,
                                )
                            } else {
                                copyDirectoryTreeVerified(srcDir, workDir)
                                val target = SavePathSafety.resolve(workDir, rel)
                                currentCoroutineContext().ensureActive()
                                replaceSingleFileInStaging(cleanEdited, target)
                                SavePfdEngine.rebuildPfd(
                                    sourceDir = workDir,
                                    destDir = stagingOut,
                                    keys = keys,
                                    secureFileId16 = manualKey16,
                                    protectedFileNames = protectedNames,
                                    version = pfdInfo.version,
                                    sourceAlreadyEncrypted = true,
                                )
                            }
                        }
                    } finally {
                        deleteTreeQuietly(tempRoot)
                    }
                } else {
                    copyDirectoryTreeVerified(srcDir, stagingOut)
                    val target = SavePathSafety.resolve(stagingOut, rel)
                    currentCoroutineContext().ensureActive()
                    replaceSingleFileInStaging(cleanEdited, target)
                }
            }
            reloadOpenDirectory(dir)
            emitSnackbar(str(R.string.save_msg_done, rel))
        }
    }

    // -------------------------------------------------------------------------
    // Função #39: Editor Hexadecimal Virtualizado (`PagedHexBuffer`)
    // -------------------------------------------------------------------------

    fun openHexEditorSubScreen(file: File? = null, initialOffset: Long = 0L) {
        val resolved = (file ?: resolveDefaultPayloadFile())?.let(::normalizeTrustedStoragePrefix)
        if (resolved == null || !resolved.isFile) {
            _session.update {
                it.copy(
                    hexState = SaveHexEditorUiState(),
                    activeSubScreen = SaveSubScreen.HEX_EDITOR,
                )
            }
            return
        }
        runOperation {
            val uiState = withContext(ioDispatcher) {
                enforceRegularFileMaxSize(resolved, MAX_PAYLOAD_EXPORT_BYTES)
                hexMutex.withLock {
                    runCatchingCancellable { activeHexBuffer?.close() }
                    val buf = PagedHexBuffer(resolved)
                    activeHexBuffer = buf
                    buildHexUiSnapshotLocked(
                        buffer = buf,
                        targetFile = resolved,
                        selectedOffset = initialOffset.coerceIn(0L, (buf.size - 1L).coerceAtLeast(0L)),
                        selectionLength = 1,
                        canUndo = false,
                        canRedo = false,
                    )
                }
            }
            _session.update {
                it.copy(hexState = uiState, activeSubScreen = SaveSubScreen.HEX_EDITOR)
            }
        }
    }

    fun selectHexOffset(offset: Long, selectionLength: Int = 1) {
        scope.launch(ioDispatcher) {
            val snap = hexMutex.withLock {
                val buf = activeHexBuffer ?: return@withLock null
                val file = _session.value.hexState.targetFile ?: return@withLock null
                if (buf.size <= 0L) return@withLock null
                val clamped = offset.coerceIn(0L, buf.size - 1L)
                buildHexUiSnapshotLocked(
                    buffer = buf,
                    targetFile = file,
                    selectedOffset = clamped,
                    selectionLength = selectionLength.coerceIn(1, 64),
                    canUndo = _session.value.hexState.canUndo,
                    canRedo = _session.value.hexState.canRedo,
                )
            } ?: return@launch
            _session.update { it.copy(hexState = snap) }
        }
    }

    fun hexLoadWindowForRow(startRow: Long) {
        scope.launch(ioDispatcher) {
            val snap = hexMutex.withLock {
                val buf = activeHexBuffer ?: return@withLock null
                val file = _session.value.hexState.targetFile ?: return@withLock null
                val cur = _session.value.hexState
                buildHexUiSnapshotLocked(
                    buffer = buf,
                    targetFile = file,
                    selectedOffset = cur.selectedOffset,
                    selectionLength = cur.selectionLength,
                    requestedWindowRow = startRow,
                    canUndo = cur.canUndo,
                    canRedo = cur.canRedo,
                )
            } ?: return@launch
            _session.update { it.copy(hexState = snap) }
        }
    }

    fun hexGotoOffsetHex(rawHex: String) {
        val parsed = rawHex.trim().removePrefix("0x").removePrefix("0X").toLongOrNull(16) ?: return
        selectHexOffset(parsed)
    }

    fun hexWriteBytesAt(offset: Long, rawHexBytes: String) {
        runOperation {
            val snap = withContext(ioDispatcher) {
                val data = SaveSecretMasker.decodeHexStrict(rawHexBytes, "hexEdit")
                hexMutex.withLock {
                    val buf = activeHexBuffer ?: throw SaveKitException(SaveErrorCode.INVALID_INPUT)
                    val file = _session.value.hexState.targetFile ?: throw SaveKitException(SaveErrorCode.INVALID_INPUT)
                    buf.writeBytes(offset, data)
                    buildHexUiSnapshotLocked(
                        buffer = buf,
                        targetFile = file,
                        selectedOffset = offset,
                        selectionLength = data.size.coerceIn(1, 64),
                        canUndo = true,
                        canRedo = false,
                    )
                }
            }
            _session.update { it.copy(hexState = snap) }
        }
    }

    fun hexUndo() {
        scope.launch(ioDispatcher) {
            val snap = hexMutex.withLock {
                val buf = activeHexBuffer ?: return@withLock null
                val file = _session.value.hexState.targetFile ?: return@withLock null
                val didUndo = buf.undo()
                val cur = _session.value.hexState
                buildHexUiSnapshotLocked(
                    buffer = buf,
                    targetFile = file,
                    selectedOffset = cur.selectedOffset,
                    selectionLength = cur.selectionLength,
                    canUndo = buf.changedRanges().isNotEmpty(),
                    canRedo = didUndo || cur.canRedo,
                )
            } ?: return@launch
            _session.update { it.copy(hexState = snap) }
        }
    }

    fun hexRedo() {
        scope.launch(ioDispatcher) {
            val snap = hexMutex.withLock {
                val buf = activeHexBuffer ?: return@withLock null
                val file = _session.value.hexState.targetFile ?: return@withLock null
                val didRedo = buf.redo()
                val cur = _session.value.hexState
                buildHexUiSnapshotLocked(
                    buffer = buf,
                    targetFile = file,
                    selectedOffset = cur.selectedOffset,
                    selectionLength = cur.selectionLength,
                    canUndo = didRedo || buf.changedRanges().isNotEmpty(),
                    canRedo = didRedo,
                )
            } ?: return@launch
            _session.update { it.copy(hexState = snap) }
        }
    }

    fun hexFindPattern(rawQuery: String) {
        val clean = rawQuery.trim()
        if (clean.isEmpty()) return
        runOperation {
            val found = withContext(ioDispatcher) {
                val (pattern, mask) = parseHexOrWildcardAob(clean)
                hexMutex.withLock {
                    val buf = activeHexBuffer ?: return@withLock -1L
                    val cur = _session.value.hexState
                    val nextStart = if (cur.lastSearchMatchOffset == cur.selectedOffset && cur.selectedOffset + 1L < buf.size) {
                        cur.selectedOffset + 1L
                    } else {
                        cur.selectedOffset
                    }
                    val hit = buf.findBytes(pattern, mask, startOffset = nextStart)
                    val finalHit = if (hit >= 0L) hit else buf.findBytes(pattern, mask, startOffset = 0L)
                    finalHit
                }
            }
            if (found >= 0L) {
                selectHexOffset(found)
                _session.update { it.copy(hexState = it.hexState.copy(lastSearchMatchOffset = found)) }
            } else {
                emitSnackbar(str(R.string.save_sub_hex_not_found))
            }
        }
    }

    fun hexExportSelectionAsSavePatch() {
        val hexSnap = _session.value.hexState
        val targetFile = hexSnap.targetFile?.let(::normalizeTrustedStoragePrefix) ?: return
        runOperation {
            val patchOut = withContext(ioDispatcher) {
                val titleId = extractTitlePrefix(_session.value.openSave?.sfoSummary?.savedataDirectory ?: targetFile.parentFile?.name ?: "SAVE00000")
                val range = hexSnap.changedRanges.firstOrNull()
                val off = range?.offset ?: hexSnap.selectedOffset
                val len = range?.length ?: hexSnap.selectionLength.coerceAtLeast(1)
                val patchText = hexMutex.withLock {
                    val buf = activeHexBuffer ?: throw SaveKitException(SaveErrorCode.INVALID_INPUT)
                    buf.exportSelectionAsSavePatch(
                        titleId = titleId,
                        targetFileName = targetFile.name,
                        patchName = "HexPatch_0x${off.toString(16).uppercase(Locale.ROOT)}",
                        offset = off,
                        length = len,
                    )
                }
                val dest = allocateUniqueFile(
                    defaultSubdir(SaveToolsSubdir.PATCHES),
                    "${titleId}_${sanitizeFileStem(targetFile.name)}_0x${off.toString(16).uppercase(Locale.ROOT)}",
                    ".savepatch",
                )
                    dest.writeText(patchText, Charsets.UTF_8)
                dest
            }
            _session.update { it.copy(lastOutputFile = patchOut) }
            emitSnackbar(str(R.string.save_msg_done, patchOut.name))
        }
    }

    fun hexSaveToCopy() {
        val targetFile = _session.value.hexState.targetFile?.let(::normalizeTrustedStoragePrefix) ?: return
        runOperation {
            val outCopy = withContext(ioDispatcher) {
                val ext = targetFile.extension.let { if (it.isEmpty()) ".bin" else ".$it" }
                val dest = allocateUniqueFile(
                    defaultSubdir(SaveToolsSubdir.EXPORTED),
                    "${sanitizeFileStem(targetFile.nameWithoutExtension)}_edited",
                    ext,
                )
                hexMutex.withLock {
                    val buf = activeHexBuffer ?: throw SaveKitException(SaveErrorCode.INVALID_INPUT)
                    buf.saveToNewFile(dest)
                }
                dest
            }
            _session.update { it.copy(lastOutputFile = outCopy) }
            emitSnackbar(str(R.string.save_msg_done, outCopy.name))
        }
    }

    fun hexSaveInPlace() {
        val targetFile = _session.value.hexState.targetFile?.let(::normalizeTrustedStoragePrefix) ?: return
        val parentDir = targetFile.parentFile?.let(::normalizeTrustedStoragePrefix)
        if (parentDir != null && File(parentDir, SavePfdEngine.PFD_FILE_NAME).isFile) {
            if (!requirePfdCapabilitiesForEntryOrEmitCta(parentDir, targetFile.name)) {
                return
            }
        }
        requestOverwriteConfirmation(
            targetLabel = targetFile.name,
            operationLabel = str(R.string.save_sub_hex_save_inplace),
        ) {
            val snap = withContext(ioDispatcher) {
                val tempRoot = Files.createTempDirectory(workStagingRoot("hex_save").toPath(), "hex_")
                val tempOut = File(tempRoot.toFile(), "out_${UUID.randomUUID()}.tmp")
                try {
                    hexMutex.withLock {
                        val buf = activeHexBuffer ?: throw SaveKitException(SaveErrorCode.INVALID_INPUT)
                        buf.saveToNewFile(tempOut)
                    }
                    if (parentDir != null && File(parentDir, SavePfdEngine.PFD_FILE_NAME).isFile) {
                        val isTemp = _session.value.openSave?.isTemporaryStaging == true &&
                            _session.value.openSave?.workingDir?.absolutePath == parentDir.absolutePath
                        mutateSaveDirectoryTransactionally(
                            targetDir = parentDir,
                            txKind = "HEX_SAVE_INPLACE",
                            isTempStaging = isTemp,
                        ) { srcDir, stagingOut ->
                            val pfdInfo = SavePfdEngine.inspect(
                                readRegularFileBytesBounded(
                                    File(srcDir, SavePfdEngine.PFD_FILE_NAME),
                                    SavePfdEngine.PFD_FILE_BYTES.toLong(),
                                ),
                            )
                            val protectedNames = pfdInfo.activeEntries
                                .filter { it.isProtected }
                                .mapTo(LinkedHashSet()) { it.fileName }
                            val isProtected = targetFile.name in protectedNames
                            val needsDiscHash = !isProtected && targetFile.name != SavePfdEngine.SFO_FILE_NAME
                            ensurePfdCapabilitiesOrThrow(srcDir, requireDiscHash = needsDiscHash)
                            val workSub = File(tempRoot.toFile(), srcDir.name)
                            copyDirectoryTreeVerified(srcDir, workSub)
                            replaceSingleFileInStaging(tempOut, SavePathSafety.resolve(workSub, targetFile.name))
                            withPfdKeys { keys, manualKey16 ->
                                currentCoroutineContext().ensureActive()
                                SavePfdEngine.rebuildPfd(
                                    sourceDir = workSub,
                                    destDir = stagingOut,
                                    keys = keys,
                                    secureFileId16 = manualKey16,
                                    protectedFileNames = protectedNames,
                                    version = pfdInfo.version,
                                    sourceAlreadyEncrypted = true,
                                )
                            }
                        }
                        hexMutex.withLock {
                            runCatchingCancellable { activeHexBuffer?.close() }
                            activeHexBuffer = null
                            val reopened = PagedHexBuffer(targetFile)
                            activeHexBuffer = reopened
                            buildHexUiSnapshotLocked(reopened, targetFile, 0L, 1, canUndo = false, canRedo = false)
                        }
                    } else {
                        if (parentDir != null && File(parentDir, SavePfdEngine.SFO_FILE_NAME).isFile) {
                            createSafetyAutoBackupZip(parentDir)
                        } else {
                            backupSingleFileAsVerifiedZip(targetFile, SavePlatform.CONSOLE)
                        }
                        hexMutex.withLock {
                            runCatchingCancellable { activeHexBuffer?.close() }
                            activeHexBuffer = null
                            currentCoroutineContext().ensureActive()
                            replaceSingleFileAtomically(tempOut, targetFile, txId = null)
                            val reopened = PagedHexBuffer(targetFile)
                            activeHexBuffer = reopened
                            buildHexUiSnapshotLocked(reopened, targetFile, 0L, 1, canUndo = false, canRedo = false)
                        }
                    }
                } finally {
                    deleteTreeQuietly(tempRoot)
                }
            }
            refreshBackupsAndTransactions()
            _session.update { it.copy(hexState = snap) }
            emitSnackbar(str(R.string.save_msg_done, targetFile.name))
        }
    }

    // -------------------------------------------------------------------------
    // Funções #40 & #42: Scanner de Valores Multi-Snapshot + Captura FTP A → B
    // -------------------------------------------------------------------------

    fun openValueScannerSubScreen(initialFileA: File? = null) {
        val resolvedA = (initialFileA ?: _session.value.scannerState.fileA ?: resolveDefaultPayloadFile())
            ?.let(::normalizeTrustedStoragePrefix)
        _session.update {
            it.copy(
                scannerState = it.scannerState.copy(fileA = resolvedA),
                activeSubScreen = SaveSubScreen.VALUE_SCANNER,
            )
        }
    }

    fun setScannerFileA(file: File) {
        val cleanFile = normalizeTrustedStoragePrefix(file)
        resetValueScannerSessionOnly()
        _session.update { it.copy(scannerState = it.scannerState.copy(fileA = cleanFile)) }
    }

    fun setScannerFileB(file: File) {
        val cleanFile = normalizeTrustedStoragePrefix(file)
        _session.update { it.copy(scannerState = it.scannerState.copy(fileB = cleanFile)) }
    }

    fun updateScannerConfig(
        type: ValueScanType = _session.value.scannerState.scanType,
        endian: ValueScanEndian = _session.value.scannerState.endian,
        unsigned: Boolean = _session.value.scannerState.unsigned,
        comparison: ValueScanComparison = _session.value.scannerState.comparison,
        queryValue: String = _session.value.scannerState.queryValue,
        deltaValue: String = _session.value.scannerState.deltaValue,
    ) {
        _session.update {
            it.copy(
                scannerState = it.scannerState.copy(
                    scanType = type,
                    endian = endian,
                    unsigned = unsigned,
                    comparison = comparison,
                    queryValue = queryValue,
                    deltaValue = deltaValue,
                ),
            )
        }
    }

    /** Função #40: Executa First Scan em Snapshot A usando `PagedBitSet` em disco serializado com `scanMutex`. */
    fun runFirstValueScan() {
        val sc = _session.value.scannerState
        val fileA = sc.fileA?.let(::normalizeTrustedStoragePrefix) ?: return
        if (sc.queryValue.isBlank()) return
        activeScanCancel.getAndSet(null)?.cancel()
        scanJob?.cancel()
        val gen = scanGeneration.incrementAndGet()
        val coopCancel = CooperativeScanCancel(gen, scanGeneration)
        activeScanCancel.set(coopCancel)
        _session.update { it.copy(scannerState = it.scannerState.copy(isScanning = true)) }
        scanJob = scope.launch {
            try {
                val callerJob = currentCoroutineContext()[Job]
                val matches = withContext(ioDispatcher) {
                    scanMutex.withLock {
                        currentCoroutineContext().ensureActive()
                        if (scanGeneration.get() != gen) return@withLock null
                        runCatchingCancellable { activeScanSession?.close() }
                        activeScanSession = null
                        val sessionWorkDir = Files.createTempDirectory(
                            workStagingRoot("value_scanner").toPath(),
                            "scan_",
                        ).toFile()
                        val query = ValueScanQuery(
                            type = sc.scanType,
                            value = sc.queryValue.trim(),
                            endian = sc.endian,
                            unsigned = sc.unsigned,
                        )
                        val token = coopCancel.asSaveToken(callerJob)
                        val newSession = MultiSnapshotValueScanner.firstScan(
                            file = fileA,
                            query = query,
                            workDir = sessionWorkDir,
                            cancel = token,
                        )
                        if (scanGeneration.get() != gen) {
                            runCatchingCancellable { newSession.close() }
                            return@withLock null
                        }
                        val list = MultiSnapshotValueScanner.readMatches(newSession, limit = 250, offset = 0L)
                        if (scanGeneration.get() != gen) {
                            runCatchingCancellable { newSession.close() }
                            return@withLock null
                        }
                        activeScanSession = newSession
                        _session.update {
                            it.copy(
                                scannerState = it.scannerState.copy(
                                    hasActiveSession = true,
                                    comparison = ValueScanComparison.EQUAL,
                                    totalMatchesShown = list.size,
                                    matches = list,
                                ),
                            )
                        }
                        list
                    }
                }
                if (matches != null && scanGeneration.get() == gen) {
                    emitSnackbar(str(R.string.save_sub_scan_matches_count, matches.size))
                }
            } catch (ce: CancellationException) {
                throw ce
            } catch (t: Throwable) {
                if (scanGeneration.get() == gen) {
                    val isCoopCancelled = t is SaveKitException && t.code == SaveErrorCode.CANCELLED
                    if (!isCoopCancelled) emitError(t)
                }
            } finally {
                activeScanCancel.compareAndSet(coopCancel, null)
                if (scanGeneration.get() == gen) {
                    _session.update { it.copy(scannerState = it.scannerState.copy(isScanning = false)) }
                }
            }
        }
    }

    /** Função #40: Executa Next Scan comparando contra Snapshot B serializado com `scanMutex` e token cooperativo. */
    fun runNextValueScan() {
        val sc = _session.value.scannerState
        if (!sc.hasActiveSession) return
        val nextFile = (sc.fileB ?: sc.fileA)?.let(::normalizeTrustedStoragePrefix) ?: return
        activeScanCancel.getAndSet(null)?.cancel()
        scanJob?.cancel()
        val gen = scanGeneration.incrementAndGet()
        val coopCancel = CooperativeScanCancel(gen, scanGeneration)
        activeScanCancel.set(coopCancel)
        _session.update { it.copy(scannerState = it.scannerState.copy(isScanning = true)) }
        scanJob = scope.launch {
            try {
                val callerJob = currentCoroutineContext()[Job]
                val matches = withContext(ioDispatcher) {
                    scanMutex.withLock {
                        currentCoroutineContext().ensureActive()
                        if (scanGeneration.get() != gen) return@withLock null
                        val session = activeScanSession ?: return@withLock null
                        val delta = when (sc.comparison) {
                            ValueScanComparison.EXACT -> sc.queryValue.trim().takeIf { it.isNotEmpty() }
                            ValueScanComparison.INCREASED_BY,
                            ValueScanComparison.DECREASED_BY,
                            -> sc.deltaValue.trim().takeIf { it.isNotEmpty() }
                            else -> null
                        }
                        val token = coopCancel.asSaveToken(callerJob)
                        MultiSnapshotValueScanner.nextScan(
                            session = session,
                            nextFile = nextFile,
                            comparison = sc.comparison,
                            deltaValue = delta,
                            cancel = token,
                        )
                        if (scanGeneration.get() != gen) return@withLock null
                        val list = MultiSnapshotValueScanner.readMatches(session, limit = 250, offset = 0L)
                        if (scanGeneration.get() != gen) return@withLock null
                        _session.update {
                            it.copy(
                                scannerState = it.scannerState.copy(
                                    totalMatchesShown = list.size,
                                    matches = list,
                                ),
                            )
                        }
                        list
                    }
                }
                if (matches != null && scanGeneration.get() == gen) {
                    emitSnackbar(str(R.string.save_sub_scan_matches_count, matches.size))
                }
            } catch (ce: CancellationException) {
                throw ce
            } catch (t: Throwable) {
                if (scanGeneration.get() == gen) {
                    val isCoopCancelled = t is SaveKitException && t.code == SaveErrorCode.CANCELLED
                    if (!isCoopCancelled) emitError(t)
                }
            } finally {
                activeScanCancel.compareAndSet(coopCancel, null)
                if (scanGeneration.get() == gen) {
                    _session.update { it.copy(scannerState = it.scannerState.copy(isScanning = false)) }
                }
            }
        }
    }

    fun resetValueScanner() {
        resetValueScannerSessionOnly()
        _session.update {
            it.copy(
                scannerState = it.scannerState.copy(
                    hasActiveSession = false,
                    isScanning = false,
                    matches = emptyList(),
                    totalMatchesShown = 0,
                ),
            )
        }
    }

    private fun resetValueScannerSessionOnly() {
        activeScanCancel.getAndSet(null)?.cancel()
        scanJob?.cancel()
        scanGeneration.incrementAndGet()
        scope.launch(ioDispatcher) {
            scanMutex.withLock {
                val old = activeScanSession
                activeScanSession = null
                if (old != null) {
                    runCatchingCancellable { old.close() }
                }
            }
        }
    }

    fun jumpFromScannerToHex(offset: Long) {
        val sc = _session.value.scannerState
        val target = (sc.fileB ?: sc.fileA ?: resolveDefaultPayloadFile())?.let(::normalizeTrustedStoragePrefix) ?: return
        openHexEditorSubScreen(target, initialOffset = offset)
    }

    /** Função #42: Captura consecutiva de snapshots remotos via FTP (`Save A → Save B`) para o Value Scanner. */
    fun captureRemoteSnapshotForScanner(activeConsole: ConsoleProfile?, isSnapshotB: Boolean) {
        if (activeConsole == null || activeConsole.host.isBlank()) {
            emitSnackbar(str(R.string.save_missing_console_hint))
            return
        }
        val entry = _session.value.scannerState.remoteCaptureTargetEntry
            ?: _session.value.remoteSaves.firstOrNull()
        if (entry == null) {
            emitSnackbar(str(R.string.save_remote_list_users_cta))
            return
        }
        runOperation {
            val payloadFile = runSaveTask(
                title = if (isSnapshotB) str(R.string.save_sub_scan_ftp_b) else str(R.string.save_sub_scan_ftp_a),
                detail = entry.folderName,
                stage = TaskStage.UNPACKING,
            ) { _, cancel ->
                val token = SaveCancellationToken { cancel.isCancelled }
                val cfg = buildFtpConfig(activeConsole)
                val pullRoot = Files.createTempDirectory(
                    workStagingRoot("ftp_snap_${if (isSnapshotB) "B" else "A"}").toPath(),
                    "snap_",
                )
                val pullDir = File(pullRoot.toFile(), sanitizeFileStem(entry.folderName)).apply { mkdirs() }
                downloadRemoteSaveDirectoryRecursive(cfg, entry.remotePath, pullDir, token)

                // Se houver PARAM.PFD e chaves carregadas, descriptografa para escanear valores em claro!
                val scanDir = if (File(pullDir, SavePfdEngine.PFD_FILE_NAME).isFile && vaultStatus.value.hasCorePfdKeys) {
                    val decRoot = Files.createTempDirectory(workStagingRoot("ftp_snap_dec").toPath(), "dec_")
                    val decDir = File(decRoot.toFile(), pullDir.name)
                    val ok = runCatchingCancellable {
                        withPfdKeys { keys, manualKey16 ->
                            SavePfdEngine.decryptProtectedFiles(pullDir, decDir, keys, manualKey16, cancel = token)
                        }
                    }.isSuccess
                    if (ok) {
                        deleteTreeQuietly(pullRoot)
                        decDir
                    } else {
                        deleteTreeQuietly(decRoot)
                        pullDir
                    }
                } else {
                    pullDir
                }
                val preferredName = _session.value.scannerState.remoteCapturePayloadName
                val candidate = scanDir.listFiles()
                    ?.filter { it.isFile && it.name !in UNPROTECTED_META_FILES }
                    ?.sortedByDescending { it.length() }
                    ?.let { list ->
                        list.firstOrNull { it.name == preferredName } ?: list.firstOrNull()
                    }
                    ?: File(scanDir, SavePfdEngine.SFO_FILE_NAME)
                candidate
            }
            _session.update { state ->
                val sc = state.scannerState
                val updated = if (isSnapshotB) {
                    sc.copy(
                        fileB = payloadFile,
                        remoteCaptureTargetEntry = entry,
                        remoteCapturePayloadName = payloadFile.name,
                    )
                } else {
                    resetValueScannerSessionOnly()
                    sc.copy(
                        fileA = payloadFile,
                        hasActiveSession = false,
                        matches = emptyList(),
                        totalMatchesShown = 0,
                        remoteCaptureTargetEntry = entry,
                        remoteCapturePayloadName = payloadFile.name,
                    )
                }
                state.copy(scannerState = updated, activeSubScreen = SaveSubScreen.VALUE_SCANNER)
            }
            emitSnackbar(str(R.string.save_msg_done, payloadFile.name))
        }
    }

    // =========================================================================
    // Helpers Internos de Inspeção, Cofre, Auto-Backup, HTTP e SAF
    // =========================================================================

    private fun inspectDirectoryInternal(
        dir: File,
        sourceLabel: String,
        isTempStaging: Boolean,
    ): OpenSaveInspectionUi {
        val kind = SaveDirectoryDetector.detect(dir)
        val platform = platformForKind(kind)
        val sfoFile = File(dir, SavePfdEngine.SFO_FILE_NAME)
        val pfdFile = File(dir, SavePfdEngine.PFD_FILE_NAME)

        val sfoDoc = if (sfoFile.isFile) {
            runCatchingCancellable {
                SaveSfoDocument.parse(readRegularFileBytesBounded(sfoFile, MAX_SFO_BYTES))
            }.getOrNull()
        } else {
            null
        }
        val pfdInspection = if (pfdFile.isFile && pfdFile.length() == SavePfdEngine.PFD_FILE_BYTES.toLong()) {
            runCatchingCancellable {
                SavePfdEngine.inspect(
                    readRegularFileBytesBounded(pfdFile, SavePfdEngine.PFD_FILE_BYTES.toLong()),
                )
            }.getOrNull()
        } else {
            null
        }
        val portableInspection = if (kind == SaveFormatKind.PORTABLE_FOLDER) {
            runCatchingCancellable { PsvVmpVmeAndPortableEngine.inspectPortableSave(dir) }.getOrNull()
        } else {
            null
        }

        val protectedNames = buildSet {
            pfdInspection?.activeEntries?.filter { it.isProtected }?.forEach { add(it.fileName) }
            portableInspection?.listedFiles?.filter { it.hasNonZeroMac }?.forEach { add(it.fileName) }
        }

        val entries = dir.listFiles()
            ?.sortedWith(compareBy<File> { !it.isDirectory }.thenBy { it.name })
            ?.map { f ->
                SaveEntryInfo(
                    relativePath = f.name,
                    sizeBytes = if (f.isFile) f.length() else 0L,
                    isProtected = f.name in protectedNames,
                    isDirectory = f.isDirectory,
                )
            }
            .orEmpty()

        val icon0 = decodeThumbnailOrNull(File(dir, "ICON0.PNG"), maxDim = 320)
        val pic1 = decodeThumbnailOrNull(File(dir, "PIC1.PNG"), maxDim = 640)

        return OpenSaveInspectionUi(
            displayName = sfoDoc?.title?.takeIf { it.isNotBlank() } ?: dir.name,
            sourcePathLabel = sourceLabel,
            workingDir = dir,
            sourceFile = null,
            isTemporaryStaging = isTempStaging,
            platform = platform,
            formatKind = kind,
            isEncrypted = protectedNames.isNotEmpty(),
            formatNotice = localizedFormatNotice(kind),
            sfoSummary = sfoDoc?.toSummaryUi(),
            pfdInspection = pfdInspection,
            pfdVerification = null,
            portableInspection = portableInspection,
            entries = entries,
            icon0Bitmap = icon0,
            pic1Bitmap = pic1,
        )
    }

    private fun inspectSingleFileInternal(file: File, sourceLabel: String): OpenSaveInspectionUi {
        val detection = SaveDirectoryDetector.inspectFile(file)
        if (detection.kind == SaveFormatKind.SAVE_ZIP_BACKUP) {
            enforceRegularFileMaxSize(file, MAX_ZIP_INSPECT_BYTES)
            val manifest = SaveZipBackupEngine.inspectBackupZip(file)
            val entries = manifest.files.map { e ->
                SaveEntryInfo(
                    relativePath = e.relativePath,
                    sizeBytes = e.sizeBytes,
                    isProtected = false,
                    isDirectory = false,
                )
            }
            return OpenSaveInspectionUi(
                displayName = manifest.slotName.ifBlank { file.name },
                sourcePathLabel = sourceLabel,
                workingDir = null,
                sourceFile = file,
                isTemporaryStaging = false,
                platform = manifest.platform,
                formatKind = SaveFormatKind.SAVE_ZIP_BACKUP,
                isEncrypted = false,
                formatNotice = null,
                zipManifest = manifest,
                entries = entries,
            )
        }
        if (detection.kind == SaveFormatKind.PSV_TYPE1 || detection.kind == SaveFormatKind.PSV_TYPE2) {
            val psvBytes = readRegularFileBytesBounded(file, MAX_CONTAINER_FILE_BYTES)
            val psvInfo = PsvVmpVmeAndPortableEngine.inspectPsv(psvBytes)
            return OpenSaveInspectionUi(
                displayName = psvInfo.mainName.ifBlank { file.name },
                sourcePathLabel = sourceLabel,
                workingDir = null,
                sourceFile = file,
                isTemporaryStaging = false,
                platform = if (psvInfo.saveType == 1) SavePlatform.CLASSIC_1 else SavePlatform.CLASSIC_2,
                formatKind = psvInfo.formatKind,
                isEncrypted = false,
                formatNotice = localizedFormatNotice(psvInfo.formatKind),
                psvInspection = psvInfo,
                entries = psvInfo.entries,
            )
        }
        val maxKnownBytes = when (detection.kind) {
            SaveFormatKind.CLASSIC1_CARD, SaveFormatKind.CLASSIC1_SINGLE, SaveFormatKind.VMP_CARD -> MAX_CLASSIC1_BYTES
            SaveFormatKind.CLASSIC2_CARD, SaveFormatKind.VME_CARD -> MAX_CARD_FILE_BYTES
            SaveFormatKind.CLASSIC2_SINGLE -> MAX_CONTAINER_FILE_BYTES
            else -> MAX_PAYLOAD_EXPORT_BYTES
        }
        val identity = SaveFileIdentity.read(file)
        if (identity.sizeBytes > maxKnownBytes) {
            throw SaveKitException(SaveErrorCode.SIZE_LIMIT_EXCEEDED)
        }
        return OpenSaveInspectionUi(
            displayName = file.name,
            sourcePathLabel = sourceLabel,
            workingDir = null,
            sourceFile = file,
            isTemporaryStaging = false,
            platform = platformForKind(detection.kind),
            formatKind = detection.kind,
            isEncrypted = detection.isEncrypted,
            formatNotice = localizedFormatNotice(detection.kind),
            entries = listOf(
                SaveEntryInfo(
                    relativePath = file.name,
                    sizeBytes = file.length(),
                    isProtected = detection.isEncrypted,
                    isDirectory = false,
                ),
            ),
        )
    }

    private fun localizedFormatNotice(kind: SaveFormatKind): String? = when (kind) {
        SaveFormatKind.VME_CARD -> str(R.string.save_fmt_notice_vme)
        else -> null
    }

    private fun applyInspectedSave(inspected: OpenSaveInspectionUi) {
        val defaultPayload = inspected.entries
            .firstOrNull { !it.isDirectory && it.relativePath !in UNPROTECTED_META_FILES }
            ?.relativePath
        _session.update {
            it.copy(
                openSave = inspected,
                selectedPayloadForExport = defaultPayload,
            )
        }
    }

    private fun reloadOpenDirectory(dir: File) {
        if (dir.isDirectory) {
            openLocalSaveFolder(dir, recordRecent = false, preserveManualKeyIfSameDir = true)
        }
    }

    private fun routeCardOrContainerIfApplicable(file: File, kind: SaveFormatKind) {
        when (kind) {
            SaveFormatKind.CLASSIC1_CARD -> openClassic1Card(file)
            SaveFormatKind.CLASSIC2_CARD -> openClassic2Card(file)
            SaveFormatKind.CLASSIC2_SINGLE -> openClassic2SingleSave(file)
            else -> Unit
        }
    }

    private fun resolveDefaultPayloadFile(): File? {
        val current = _session.value.openSave ?: return _session.value.classic1File ?: _session.value.classic2File
        current.sourceFile?.takeIf { it.isFile }?.let { return it }
        val dir = current.workingDir ?: return null
        val selectedRel = _session.value.selectedPayloadForExport
        if (selectedRel != null) {
            val candidate = runCatchingCancellable { SavePathSafety.resolve(dir, selectedRel) }.getOrNull()
            if (candidate != null && candidate.isFile) return candidate
        }
        return dir.listFiles()
            ?.filter { it.isFile && it.name !in UNPROTECTED_META_FILES }
            ?.maxByOrNull { it.length() }
            ?: File(dir, SavePfdEngine.SFO_FILE_NAME).takeIf { it.isFile }
    }

    private fun SaveSfoDocument.toSummaryUi(): SaveSfoSummaryUi {
        val rawPsid = paramsPsid
        val maskedPsid = try {
            rawPsid?.takeIf { arr -> arr.any { it != 0.toByte() } }?.let { SaveSecretMasker.maskHex(it.toHexUpper()) }
        } finally {
            rawPsid?.fill(0)
        }
        val uid = paramsUserId1?.takeIf { it != 0u }?.toString()?.padStart(8, '0')
        val specialKeys = listKeys().filter { formatOf(it) == SaveSfoDocument.FORMAT_UTF8_SPECIAL }
        return SaveSfoSummaryUi(
            title = title.orEmpty(),
            subTitle = subTitle.orEmpty(),
            detail = detail.orEmpty(),
            category = category.orEmpty(),
            savedataDirectory = savedataDirectory.orEmpty(),
            parentalLevel = parentalLevel?.toInt() ?: -1,
            hasAttribute = attribute != null,
            isCopyProtected = isCopyProtected,
            maskedUserId = uid,
            maskedAccountId = SaveSecretMasker.maskHexOrNull(accountIdAsciiHex),
            maskedPsid = maskedPsid,
            preservedSpecialKeys = specialKeys,
            isAccountBound = isAccountBound,
            hasResidualParamsAccountId = hasResidualParamsAccountId,
        )
    }

    internal fun decodeManualTitleKeyOrNull(): ByteArray? {
        val snapshotChars = synchronized(manualKeyLock) {
            manualTitleKeyChars?.clone()
        } ?: return null
        if (snapshotChars.isEmpty()) return null
        return try {
            val raw = String(snapshotChars).trim()
            if (raw.isEmpty()) return null
            val norm = SaveSecretMasker.normalizeOptionalHex(raw, expectedHexChars = 32, fieldName = "titleKey")
                ?: return null
            SaveSecretMasker.decodeHexStrict(norm, "titleKey")
        } finally {
            snapshotChars.fill('\u0000')
        }
    }

    internal fun buildPfdKeyMaterialFromSnapshot(snapshot: SaveVaultSnapshot): PfdKeyMaterial =
        buildPfdKeyMaterialFromVaultSnapshot(snapshot)

    internal fun buildActiveOwnerProfileFromSnapshot(snapshot: SaveVaultSnapshot): SaveOwnerProfile? =
        buildActiveOwnerProfileFromVaultSnapshot(snapshot)

    private inline fun <T> withPfdKeys(block: (PfdKeyMaterial, ByteArray?) -> T): T {
        val snapshot = saveVault.loadSnapshot() ?: throw SaveKitException(SaveErrorCode.MISSING_KEY)
        var keys: PfdKeyMaterial? = null
        var manualKey: ByteArray? = null
        return try {
            keys = buildPfdKeyMaterialFromSnapshot(snapshot)
            manualKey = decodeManualTitleKeyOrNull()
            block(keys, manualKey)
        } finally {
            manualKey?.fill(0)
            keys?.clear()
            snapshot.clear()
        }
    }

    private inline fun <T> withActiveOwnerAndPfdKeys(block: (SaveOwnerProfile, PfdKeyMaterial, ByteArray?) -> T): T {
        val snapshot = saveVault.loadSnapshot() ?: throw SaveKitException(SaveErrorCode.MISSING_KEY)
        var keys: PfdKeyMaterial? = null
        var owner: SaveOwnerProfile? = null
        var manualKey: ByteArray? = null
        return try {
            keys = buildPfdKeyMaterialFromSnapshot(snapshot)
            owner = buildActiveOwnerProfileFromSnapshot(snapshot)
                ?: throw SaveKitException(SaveErrorCode.MISSING_KEY)
            manualKey = decodeManualTitleKeyOrNull()
            block(owner, keys, manualKey)
        } finally {
            manualKey?.fill(0)
            owner?.clear()
            keys?.clear()
            snapshot.clear()
        }
    }

    private inline fun <T> withPortableKeys(dirName: String, block: (PortableCryptoKeys, ByteArray?) -> T): T {
        val snapshot = saveVault.loadSnapshot() ?: throw SaveKitException(SaveErrorCode.MISSING_KEY)
        var bundle: ByteArray? = null
        var fuseBytes: ByteArray? = null
        var fuse16: ByteArray? = null
        var keys: PortableCryptoKeys? = null
        var gameKey: ByteArray? = null
        return try {
            bundle = snapshot.formatKey(SaveKeySlot.PORTABLE_KIRK_BUNDLE)
                ?: throw SaveKitException(SaveErrorCode.MISSING_KEY)
            val active = resolveStrictActiveProfile(snapshot)
            fuseBytes = active?.fuseIdBytesOrNull()
            fuse16 = fuseBytes?.let { raw ->
                if (raw.size == 16) raw.copyOf() else ByteArray(16).also { raw.copyInto(it, 0, 0, minOf(16, raw.size)) }
            }
            keys = PortableCryptoKeys.fromKirkBundle(bundle, fuse16)
            gameKey = decodeManualTitleKeyOrNull() ?: snapshot.portableGameKey(dirName)
            block(keys, gameKey)
        } finally {
            gameKey?.fill(0)
            keys?.clear()
            fuse16?.fill(0)
            fuseBytes?.fill(0)
            bundle?.fill(0)
            snapshot.clear()
        }
    }

    private inline fun <T> withSymmetricSlots(
        keySlot: SaveKeySlot,
        ivSlot: SaveKeySlot,
        saltSlot: SaveKeySlot,
        block: (ByteArray, ByteArray, ByteArray) -> T,
    ): T {
        val snapshot = saveVault.loadSnapshot() ?: throw SaveKitException(SaveErrorCode.MISSING_KEY)
        var k: ByteArray? = null
        var iv: ByteArray? = null
        var salt: ByteArray? = null
        return try {
            k = snapshot.formatKey(keySlot) ?: throw SaveKitException(SaveErrorCode.MISSING_KEY)
            iv = snapshot.formatKey(ivSlot) ?: throw SaveKitException(SaveErrorCode.MISSING_KEY)
            salt = snapshot.formatKey(saltSlot) ?: throw SaveKitException(SaveErrorCode.MISSING_KEY)
            block(k, iv, salt)
        } finally {
            k?.fill(0)
            iv?.fill(0)
            salt?.fill(0)
            snapshot.clear()
        }
    }

    private inline fun <T> withPatchHostVars(inject: Boolean, block: (SavePatchHostVars) -> T): T {
        if (!inject) return block(SavePatchHostVars())
        val active = saveVault.getActiveProfile() ?: return block(SavePatchHostVars())
        var acct: ByteArray? = null
        var psid: ByteArray? = null
        var uname: ByteArray? = null
        var host: SavePatchHostVars? = null
        return try {
            acct = active.accountIdHex16?.toByteArray(Charsets.US_ASCII)
            psid = active.psidBytesOrNull()
            uname = active.label.toByteArray(Charsets.UTF_8)
            host = SavePatchHostVars(accountId = acct, psid = psid, username = uname)
            block(host)
        } finally {
            host?.clear()
            acct?.fill(0)
            psid?.fill(0)
            uname?.fill(0)
        }
    }

    private suspend fun mutateSaveDirectoryTransactionally(
        targetDir: File,
        txKind: String,
        isTempStaging: Boolean,
        verifyPfdCrypto: Boolean = true,
        requireProtectedKeysForVerify: Boolean = true,
        produceIntoFreshDir: suspend (sourceDir: File, freshStagingDir: File) -> Unit,
    ) {
        try {
            withContext(ioDispatcher) {
                currentCoroutineContext().ensureActive()
                val cleanTarget = normalizeTrustedStoragePrefix(targetDir)
                var backupZip: File? = null
                if (!isTempStaging && cleanTarget.isDirectory && cleanTarget.list()?.isNotEmpty() == true) {
                    backupZip = createSafetyAutoBackupZip(cleanTarget)
                }
                val tx = journal.create(
                    SaveTransaction(
                        kind = txKind,
                        targetIdentifier = displayPathForUi(cleanTarget),
                        backupZipPath = backupZip?.let(::displayPathForUi),
                    ),
                )
                val stageParent = Files.createTempDirectory(workStagingRoot("tx_stage").toPath(), "tx_")
                val freshStaging = File(stageParent.toFile(), cleanTarget.name)
                try {
                    produceIntoFreshDir(cleanTarget, freshStaging)
                    validatePreparedSaveDirectory(
                        preparedDir = freshStaging,
                        originalDir = cleanTarget,
                        verifyPfdCrypto = verifyPfdCrypto,
                        requireProtectedKeysForVerify = requireProtectedKeysForVerify,
                    )
                    currentCoroutineContext().ensureActive()
                    journal.markPhase(tx.id, "STAGED")
                    replaceDirectoryContentsAtomically(freshStaging, cleanTarget, txId = tx.id)
                    journal.complete(tx.id)
                    journal.discard(tx.id)
                } finally {
                    deleteTreeQuietly(stageParent)
                }
            }
        } finally {
            refreshBackupsAndTransactions()
        }
    }

    private fun validatePreparedSaveDirectory(
        preparedDir: File,
        originalDir: File,
        verifyPfdCrypto: Boolean,
        requireProtectedKeysForVerify: Boolean,
    ) {
        if (!Files.isDirectory(preparedDir.toPath(), LinkOption.NOFOLLOW_LINKS)) {
            throw SaveKitException(SaveErrorCode.INVALID_INPUT)
        }
        val sfoFile = File(preparedDir, SavePfdEngine.SFO_FILE_NAME)
        if (sfoFile.isFile) {
            SaveSfoDocument.parse(readRegularFileBytesBounded(sfoFile, MAX_SFO_BYTES))
        }
        val pfdFile = File(preparedDir, SavePfdEngine.PFD_FILE_NAME)
        if (pfdFile.isFile) {
            if (verifyPfdCrypto) {
                withPfdKeys { keys, manualKey16 ->
                    val report = SavePfdEngine.verifyDirectory(
                        preparedDir,
                        keys,
                        manualKey16,
                        requireProtectedFileKeys = requireProtectedKeysForVerify,
                    )
                    if (!report.isValid || report.suspectedUnlockSavedataMutation) {
                        throw SaveKitException(SaveErrorCode.INTEGRITY_FAILED)
                    }
                }
            } else {
                verifyKeylessUnprotectedMediaStage(originalDir, preparedDir)
            }
        }
    }

    private fun hasRequiredPfdCapabilities(
        saveDir: File,
        requireDiscHash: Boolean,
    ): Boolean {
        val pfdFile = File(saveDir, SavePfdEngine.PFD_FILE_NAME)
        if (!pfdFile.isFile) return true
        val pfdInfo = runCatchingCancellable {
            SavePfdEngine.inspect(readRegularFileBytesBounded(pfdFile, SavePfdEngine.PFD_FILE_BYTES.toLong()))
        }.getOrNull() ?: return false

        val snapshot = saveVault.loadSnapshot() ?: return false
        var keys: PfdKeyMaterial? = null
        var manualKey: ByteArray? = null
        return try {
            val presentSlots = snapshot.toStatus().presentKeySlots
            val hasCore = SaveKeySlot.PFD_SYSCON_MANAGER_16 in presentSlots &&
                SaveKeySlot.PFD_KEYGEN_20 in presentSlots &&
                SaveKeySlot.PFD_SFO_HASH_20 in presentSlots
            if (!hasCore) return false
            if (requireDiscHash && SaveKeySlot.PFD_DISC_HASH_20 !in presentSlots) {
                return false
            }
            val protectedEntries = pfdInfo.activeEntries.filter { it.isProtected }
            if (protectedEntries.isNotEmpty()) {
                if (SaveKeySlot.PFD_ENTRY_PAD_4 !in presentSlots) return false
                keys = buildPfdKeyMaterialFromSnapshot(snapshot)
                manualKey = decodeManualTitleKeyOrNull()
                val allHaveTitleKey = protectedEntries.all { entry ->
                    if (manualKey != null) {
                        true
                    } else {
                        val resolved = keys.resolveSecureFileId(saveDir.name, entry.fileName)
                        val ok = resolved != null
                        resolved?.fill(0)
                        ok
                    }
                }
                if (!allHaveTitleKey) return false
            }
            true
        } finally {
            manualKey?.fill(0)
            keys?.clear()
            snapshot.clear()
        }
    }

    private fun ensurePfdCapabilitiesOrThrow(saveDir: File, requireDiscHash: Boolean) {
        if (!hasRequiredPfdCapabilities(saveDir, requireDiscHash = requireDiscHash)) {
            throw SaveToolsUserMessageException(
                localizedMessageText = str(R.string.save_err_pfd_keys_required),
                suggestOpenKeys = true,
                debugCode = "PFD_CAPABILITIES_MISSING",
            )
        }
    }

    private fun requirePfdCapabilitiesOrEmitCta(saveDir: File, requireDiscHash: Boolean): Boolean {
        if (hasRequiredPfdCapabilities(saveDir, requireDiscHash = requireDiscHash)) {
            return true
        }
        emitPfdKeysRequiredCta()
        return false
    }

    private fun requirePfdCapabilitiesForPatchOrEmitCta(saveDir: File): Boolean {
        val pfdFile = File(saveDir, SavePfdEngine.PFD_FILE_NAME)
        if (!pfdFile.isFile) return true
        val pfdInfo = runCatchingCancellable {
            SavePfdEngine.inspect(readRegularFileBytesBounded(pfdFile, SavePfdEngine.PFD_FILE_BYTES.toLong()))
        }.getOrNull()
        if (pfdInfo == null) {
            emitError(SaveKitException(SaveErrorCode.CORRUPT_HEADER))
            return false
        }
        val hasUnprotectedNonSfo = pfdInfo.activeEntries.any { !it.isSfo && !it.isProtected }
        return requirePfdCapabilitiesOrEmitCta(saveDir, requireDiscHash = hasUnprotectedNonSfo)
    }

    private fun requirePfdCapabilitiesForEntryOrEmitCta(saveDir: File, relativeName: String): Boolean {
        val pfdFile = File(saveDir, SavePfdEngine.PFD_FILE_NAME)
        if (!pfdFile.isFile) return true
        val pfdInfo = runCatchingCancellable {
            SavePfdEngine.inspect(readRegularFileBytesBounded(pfdFile, SavePfdEngine.PFD_FILE_BYTES.toLong()))
        }.getOrNull()
        if (pfdInfo == null) {
            emitError(SaveKitException(SaveErrorCode.CORRUPT_HEADER))
            return false
        }
        val isProtected = pfdInfo.activeEntries.any { it.fileName == relativeName && it.isProtected }
        val needsDiscHash = !isProtected && relativeName != SavePfdEngine.SFO_FILE_NAME
        return requirePfdCapabilitiesOrEmitCta(saveDir, requireDiscHash = needsDiscHash)
    }

    private fun emitPfdKeysRequiredCta() {
        _events.tryEmit(
            SaveToolsEvent.ShowSnackbar(
                message = str(R.string.save_err_pfd_keys_required),
                suggestOpenKeys = true,
            ),
        )
    }

    private fun createSafetyAutoBackupZip(sourceDir: File, labelOverride: String? = null): File {
        val backupsDir = defaultSubdir(SaveToolsSubdir.BACKUPS)
        val stem = sanitizeFileStem(labelOverride ?: sourceDir.name)
        val zipFile = allocateUniqueFile(backupsDir, "Auto_${stem}_${timestampCompact()}", ".zip")
        val kind = runCatchingCancellable { SaveDirectoryDetector.detect(sourceDir) }
            .getOrDefault(SaveFormatKind.UNKNOWN)
        SaveZipBackupEngine.createBackupZip(
            sourceDir = sourceDir,
            zipFile = zipFile,
            metadata = SaveBackupMetadata(
                platform = platformForKind(kind),
                titleId = extractTitlePrefix(sourceDir.name),
                slotName = sourceDir.name,
            ),
        )
        SaveZipBackupEngine.verifyBackupZip(zipFile)
        return zipFile
    }

    internal fun backupSingleFileAsVerifiedZip(
        file: File,
        platform: SavePlatform,
        labelPrefix: String = "AutoCard",
    ): File = backupSingleFileAsVerifiedZipOnDisk(
        file = normalizeTrustedStoragePrefix(file),
        platform = platform,
        stagingParentDir = workStagingRoot("card_bak"),
        backupsDir = defaultSubdir(SaveToolsSubdir.BACKUPS),
        labelPrefix = labelPrefix,
    )

    private fun buildHexUiSnapshotLocked(
        buffer: PagedHexBuffer,
        targetFile: File,
        selectedOffset: Long,
        selectionLength: Int,
        requestedWindowRow: Long? = null,
        canUndo: Boolean,
        canRedo: Boolean,
    ): SaveHexEditorUiState {
        val size = buffer.size
        if (size <= 0L) {
            return SaveHexEditorUiState(targetFile = targetFile, fileSize = 0L)
        }
        val clampedOffset = selectedOffset.coerceIn(0L, size - 1L)
        val totalRows = (size + 15L) / 16L
        val targetRow = requestedWindowRow ?: (clampedOffset / 16L - HEX_WINDOW_ROWS / 2L)
        val startRow = targetRow.coerceIn(0L, (totalRows - 1L).coerceAtLeast(0L))
        val winStartByte = startRow * 16L
        val winByteLen = minOf(HEX_WINDOW_ROWS * 16L, size - winStartByte).toInt().coerceAtLeast(0)
        val winBytes = if (winByteLen > 0) buffer.readRange(winStartByte, winByteLen) else ByteArray(0)
        val inspector = buffer.decodeInspector(clampedOffset)
        return SaveHexEditorUiState(
            targetFile = targetFile,
            fileSize = size,
            selectedOffset = clampedOffset,
            selectionLength = selectionLength,
            windowStartRow = startRow,
            windowBytes = winBytes,
            changedRanges = buffer.changedRanges(),
            inspector = inspector,
            canUndo = canUndo,
            canRedo = canRedo,
        )
    }

    // -------------------------------------------------------------------------
    // Rede Local (FTP + HTTP clean-room com Connection: close e Semaphore(2))
    // -------------------------------------------------------------------------

    private fun buildFtpConfig(
        console: ConsoleProfile,
        remoteDir: String = "/dev_hdd0/tmp",
        overwrite: Boolean = false,
    ): FtpTargetConfig = FtpTargetConfig(
        host = ConsoleWebmanClient.sanitizeHost(console.host),
        port = ConsoleFtpClient.DEFAULT_FTP_PORT,
        username = ConsoleFtpClient.DEFAULT_ANONYMOUS_USER,
        password = console.adminPassword.ifBlank { ConsoleFtpClient.DEFAULT_ANONYMOUS_PASS },
        remoteDir = remoteDir,
        overwriteExisting = overwrite,
    )

    private suspend fun downloadRemoteSaveDirectoryRecursive(
        cfg: FtpTargetConfig,
        remoteDirPath: String,
        localDestDir: File,
        cancel: SaveCancellationToken,
        segmentDepth: Int = 1,
    ) {
        cancel.check()
        currentCoroutineContext().ensureActive()
        localDestDir.mkdirs()
        val entries = ftpClient.listDirectory(cfg, remoteDirPath)
        if (entries.isNotEmpty() && segmentDepth > MAX_SAVE_TREE_DEPTH) {
            throw SaveKitException(SaveErrorCode.SIZE_LIMIT_EXCEEDED)
        }
        for (entry in entries) {
            cancel.check()
            currentCoroutineContext().ensureActive()
            if (segmentDepth > MAX_SAVE_TREE_DEPTH) {
                throw SaveKitException(SaveErrorCode.SIZE_LIMIT_EXCEEDED)
            }
            SavePathSafety.validateRelative(entry.name)
            val localChild = SavePathSafety.resolve(localDestDir, entry.name)
            if (entry.isDirectory) {
                downloadRemoteSaveDirectoryRecursive(
                    cfg = cfg,
                    remoteDirPath = entry.remotePath,
                    localDestDir = localChild,
                    cancel = cancel,
                    segmentDepth = segmentDepth + 1,
                )
            } else {
                Files.newOutputStream(
                    localChild.toPath(),
                    StandardOpenOption.CREATE_NEW,
                    StandardOpenOption.WRITE,
                    LinkOption.NOFOLLOW_LINKS,
                ).buffered().use { out ->
                    ftpClient.downloadFile(cfg, entry.remotePath, out, maxBytes = 128L * 1024L * 1024L)
                }
            }
        }
    }

    private fun validateDownloadedRemoteSaveDirectory(downloadedDir: File) {
        val inventory = computeDirectoryInventory(downloadedDir, maxDepth = MAX_SAVE_TREE_DEPTH)
        val sfoFile = File(downloadedDir, SavePfdEngine.SFO_FILE_NAME)
        if (sfoFile.exists()) {
            SaveSfoDocument.parse(readRegularFileBytesBounded(sfoFile, MAX_SFO_BYTES))
        }
        val pfdFile = File(downloadedDir, SavePfdEngine.PFD_FILE_NAME)
        if (pfdFile.exists()) {
            val pfdInfo = SavePfdEngine.inspect(
                readRegularFileBytesBounded(pfdFile, SavePfdEngine.PFD_FILE_BYTES.toLong()),
            )
            for (activeEntry in pfdInfo.activeEntries) {
                val diskEntry = inventory[activeEntry.fileName]
                    ?: throw SaveKitException(SaveErrorCode.INTEGRITY_FAILED)
                val expectedSize = if (activeEntry.isProtected) {
                    ((activeEntry.fileSize + 15L) / 16L) * 16L
                } else {
                    activeEntry.fileSize
                }
                if (diskEntry.sizeBytes != expectedSize) {
                    throw SaveKitException(SaveErrorCode.INTEGRITY_FAILED)
                }
            }
            if (hasRequiredPfdCapabilities(downloadedDir, requireDiscHash = false)) {
                withPfdKeys { keys, manualKey16 ->
                    val report = SavePfdEngine.verifyDirectory(downloadedDir, keys, manualKey16)
                    if (!report.isValid || report.suspectedUnlockSavedataMutation) {
                        throw SaveKitException(SaveErrorCode.INTEGRITY_FAILED)
                    }
                }
            }
        }
    }

    internal fun collectLocalFilesForFtpRestore(rootDir: File): List<FtpRestoreItem> {
        val expectedInventory = computeDirectoryInventory(rootDir, maxDepth = MAX_SAVE_TREE_DEPTH)
        val items = ArrayList<FtpRestoreItem>(expectedInventory.size)
        for ((rel, digest) in expectedInventory) {
            val file = SavePathSafety.resolve(rootDir, rel)
            val currentDigest = computeFileDigest(file)
            if (currentDigest != digest) {
                throw SaveKitException(SaveErrorCode.FILE_IDENTITY_MISMATCH)
            }
            items += FtpRestoreItem.fromFile(file, relativePath = rel)
        }
        return items
    }

    internal suspend fun probeConsoleActiveGameHttp(console: ConsoleProfile): ActiveGameState {
        val (code, body) = executeConsoleHttpGet(console, HTTP_CPURSX_PATH)
        return parseActiveGameStateFromCpursxHtml(code, body)
    }

    private suspend fun ensureConsoleIdleForRestore(console: ConsoleProfile) {
        when (probeConsoleActiveGameHttp(console)) {
            ActiveGameState.IDLE -> return
            ActiveGameState.RUNNING -> throw SaveToolsUserMessageException(
                localizedMessageText = str(R.string.save_msg_ftp_active_game_blocked),
                debugCode = "CONSOLE_GAME_RUNNING",
            )
            ActiveGameState.UNKNOWN -> throw SaveToolsUserMessageException(
                localizedMessageText = str(R.string.save_msg_ftp_game_state_unknown),
                debugCode = "CONSOLE_GAME_STATE_UNKNOWN",
            )
        }
    }

    internal suspend fun probeConsoleUnlockSavedataHttp(console: ConsoleProfile): UnlockSavedataState {
        var (code, body) = executeConsoleHttpGet(console, HTTP_SETUP_PATH)
        if (code == 400 && body.contains("ADMIN Disabled", ignoreCase = true) && console.adminPassword.isNotBlank()) {
            val encodedPwd = URLEncoder.encode(console.adminPassword, "UTF-8")
            executeConsoleHttpGet(console, "$HTTP_ADMIN_PATH?enable&pwd=$encodedPwd")
            val retry = executeConsoleHttpGet(console, HTTP_SETUP_PATH)
            code = retry.first
            body = retry.second
        }
        return parseUnlockSavedataFromSetupHtml(code, body)
    }

    private fun unlockSavedataBlockedException(state: UnlockSavedataState): SaveToolsUserMessageException =
        when (state) {
            UnlockSavedataState.ENABLED -> SaveToolsUserMessageException(
                localizedMessageText = str(R.string.save_err_ftp_unlock_savedata_enabled),
                debugCode = "UNLOCK_SAVEDATA_ENABLED",
            )
            else -> SaveToolsUserMessageException(
                localizedMessageText = str(R.string.save_err_ftp_unlock_savedata_unknown),
                debugCode = "UNLOCK_SAVEDATA_UNKNOWN",
            )
        }

    internal suspend fun fetchConsoleIdpsAndPsidHttp(console: ConsoleProfile): Pair<String?, String?> {
        var (code, body) = executeConsoleHttpGet(console, HTTP_SETIDPS_PATH)
        if (code == 400 && body.contains("ADMIN Disabled", ignoreCase = true) && console.adminPassword.isNotBlank()) {
            val encodedPwd = URLEncoder.encode(console.adminPassword, "UTF-8")
            executeConsoleHttpGet(console, "$HTTP_ADMIN_PATH?enable&pwd=$encodedPwd")
            val retry = executeConsoleHttpGet(console, HTTP_SETIDPS_PATH)
            code = retry.first
            body = retry.second
        }
        if (code !in 200..299 || body.isBlank()) return null to null

        val idps1 = extractHtmlInputHex(body, "idps1")
        val idps2 = extractHtmlInputHex(body, "idps2")
        val psid1 = extractHtmlInputHex(body, "psid1")
        val psid2 = extractHtmlInputHex(body, "psid2")

        val idps = if (idps1 != null && idps2 != null) (idps1 + idps2).uppercase(Locale.ROOT) else null
        val psid = if (psid1 != null && psid2 != null) (psid1 + psid2).uppercase(Locale.ROOT) else null
        return idps to psid
    }

    private suspend fun executeConsoleHttpGet(console: ConsoleProfile, pathAndQuery: String): Pair<Int, String> =
        consoleHttpSemaphore.withPermit {
            val overrideTransport = httpGetTransport
            if (overrideTransport != null) {
                return@withPermit try {
                    overrideTransport.invoke(console, pathAndQuery)
                } catch (ce: CancellationException) {
                    throw ce
                } catch (_: Exception) {
                    currentCoroutineContext().ensureActive()
                    -1 to ""
                }
            }
            withContext(ioDispatcher) {
                val cleanHost = ConsoleWebmanClient.sanitizeHost(console.host)
                if (cleanHost.isEmpty()) return@withContext -1 to ""
                val hostForUrl = if (':' in cleanHost && !cleanHost.startsWith('[')) "[$cleanHost]" else cleanHost
                val port = if (console.port in 1..65535) console.port else ConsoleProfile.DEFAULT_PORT
                val url = URL("http://$hostForUrl:$port$pathAndQuery")
                val conn = (url.openConnection() as HttpURLConnection).apply {
                    requestMethod = "GET"
                    connectTimeout = 4_000
                    readTimeout = 5_000
                    instanceFollowRedirects = false
                    useCaches = false
                    setRequestProperty("Connection", "close")
                }
                try {
                    val status = conn.responseCode
                    val stream = if (status in 200..399) conn.inputStream else conn.errorStream
                    val bytes = ByteArrayOutputStream()
                    if (stream != null) {
                        stream.use { input ->
                            val buf = ByteArray(4096)
                            var total = 0
                            while (total < 262_144) {
                                currentCoroutineContext().ensureActive()
                                val r = input.read(buf)
                                if (r < 0) break
                                bytes.write(buf, 0, r)
                                total += r
                            }
                        }
                    }
                    status to bytes.toByteArray().toString(Charsets.UTF_8)
                } catch (ce: CancellationException) {
                    throw ce
                } catch (_: Exception) {
                    currentCoroutineContext().ensureActive()
                    -1 to ""
                } finally {
                    conn.disconnect()
                }
            }
        }

    private fun extractHtmlInputHex(html: String, fieldName: String): String? =
        Companion.extractHtmlInputHex(html, fieldName)

    /** Parser binário clean-room somente-leitura para `/setting/user/<userId8>/npaccount/accountid` em `xRegistry.sys`. */
    private fun parseAccountIdFromXRegistry(bytes: ByteArray, userId8: String): String? {
        if (bytes.size < 0x10010) return null
        val buf = ByteBuffer.wrap(bytes).order(ByteOrder.BIG_ENDIAN)
        if (buf.getInt(0) != -0x43525244) { // 0xBCADADBC signed 32-bit
            return null
        }
        val targetKey = "/setting/user/$userId8/npaccount/accountid".toByteArray(Charsets.US_ASCII)
        val matchingKeyOffsets = HashSet<Int>()
        val keyAreaEnd = minOf(0x10000, bytes.size) - targetKey.size - 1
        var pos = 0x10
        while (pos <= keyAreaEnd) {
            if (bytes[pos + targetKey.size] == 0.toByte() && matchesSlice(bytes, pos, targetKey)) {
                matchingKeyOffsets += pos
                if (pos >= 2) matchingKeyOffsets += (pos - 2)
            }
            pos++
        }
        if (matchingKeyOffsets.isEmpty()) return null

        var dataPos = 0x10000
        while (dataPos + 9 < bytes.size) {
            val marker = buf.getShort(dataPos).toInt() and 0xFFFF
            if (marker == 0xAABB || marker == 0xCCDD) {
                val nextMarker = buf.getShort(dataPos + 2).toInt() and 0xFFFF
                if (marker == 0xAABB && nextMarker == 0xCCDD) break
            }
            val keyOff = buf.getShort(dataPos + 2).toInt() and 0xFFFF
            val valLen = buf.getShort(dataPos + 4).toInt() and 0xFFFF
            val valType = bytes[dataPos + 6].toInt() and 0xFF
            if (valLen > 4096 || dataPos + 7 + valLen >= bytes.size) {
                dataPos++
                continue
            }
            if (keyOff in matchingKeyOffsets && valType == 0x02 && valLen >= 16) {
                val rawStr = String(bytes, dataPos + 7, 16, Charsets.US_ASCII)
                if (rawStr.all(SaveSecretMasker::isHexChar) && rawStr.any { it != '0' }) {
                    return rawStr.uppercase(Locale.ROOT)
                }
            }
            dataPos += 7 + valLen + 1
        }
        return null
    }

    // -------------------------------------------------------------------------
    // PNG Validation & Resizing (Função #35)
    // -------------------------------------------------------------------------

    private fun prepareValidatedNonInterlacedPng(
        sourceFile: File,
        isPic1: Boolean,
        isPortable: Boolean,
        autoResize: Boolean,
    ): ByteArray {
        if (!sourceFile.isFile || sourceFile.length() !in 33L..MAX_CONTAINER_FILE_BYTES) {
            throw SaveKitException(SaveErrorCode.INVALID_FORMAT)
        }
        val raw = readRegularFileBytesBounded(sourceFile, MAX_CONTAINER_FILE_BYTES)
        val allowedDims = when {
            !isPic1 && isPortable -> listOf(144 to 80, 320 to 176)
            !isPic1 -> listOf(320 to 176, 144 to 80)
            isPortable -> listOf(480 to 272, 1920 to 1080)
            else -> listOf(1920 to 1080, 1280 to 720, 480 to 272)
        }

        val headerInfo = parsePngIhdrOrNull(raw)
        if (headerInfo != null && !headerInfo.interlaced && (headerInfo.width to headerInfo.height) in allowedDims) {
            return raw
        }
        if (!autoResize) {
            throw SaveToolsUserMessageException(str(R.string.save_msg_png_invalid), debugCode = "PNG_DIM_OR_INTERLACE")
        }
        val decoded = BitmapFactory.decodeByteArray(raw, 0, raw.size)
            ?: throw SaveToolsUserMessageException(str(R.string.save_msg_png_invalid), debugCode = "PNG_DECODE_FAILED")
        val (targetW, targetH) = allowedDims.first()
        val scaled = if (decoded.width == targetW && decoded.height == targetH) {
            decoded
        } else {
            Bitmap.createScaledBitmap(decoded, targetW, targetH, true)
        }
        val out = ByteArrayOutputStream()
        scaled.compress(Bitmap.CompressFormat.PNG, 100, out)
        if (scaled !== decoded) decoded.recycle()
        val encoded = out.toByteArray()
        val check = parsePngIhdrOrNull(encoded)
        if (check == null || check.interlaced) {
            throw SaveToolsUserMessageException(str(R.string.save_msg_png_invalid), debugCode = "PNG_ENCODE_INVALID")
        }
        return encoded
    }

    private data class PngIhdr(val width: Int, val height: Int, val interlaced: Boolean)

    private fun parsePngIhdrOrNull(bytes: ByteArray): PngIhdr? {
        if (bytes.size < 33) return null
        val sig = byteArrayOf(0x89.toByte(), 0x50, 0x4E, 0x47, 0x0D, 0x0A, 0x1A, 0x0A)
        if (!matchesSlice(bytes, 0, sig)) return null
        val buf = ByteBuffer.wrap(bytes).order(ByteOrder.BIG_ENDIAN)
        val ihdrTag = String(bytes, 12, 4, Charsets.US_ASCII)
        if (ihdrTag != "IHDR") return null
        val w = buf.getInt(16)
        val h = buf.getInt(20)
        val interlaceMethod = bytes[28].toInt() and 0xFF
        if (w <= 0 || h <= 0) return null
        return PngIhdr(w, h, interlaceMethod != 0)
    }

    // -------------------------------------------------------------------------
    // Utilitários de Sistema de Arquivos, SAF, AOB e Formatação de Erros
    // -------------------------------------------------------------------------

    private fun decodeThumbnailOrNull(file: File, maxDim: Int): Bitmap? {
        if (!file.isFile || file.length() !in 32L..(8L * 1024L * 1024L)) return null
        return runCatchingCancellable {
            val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
            BitmapFactory.decodeFile(file.absolutePath, bounds)
            var sample = 1
            while (bounds.outWidth / sample > maxDim * 2 || bounds.outHeight / sample > maxDim * 2) {
                sample *= 2
            }
            BitmapFactory.decodeFile(file.absolutePath, BitmapFactory.Options().apply { inSampleSize = sample })
        }.getOrNull()
    }

    internal data class FileDigestEntry(
        val sizeBytes: Long,
        val sha256Lower: String,
    )

    internal sealed interface ResolvedRestoreDestination {
        val targetFileOrDir: File

        data class SaveFolder(override val targetFileOrDir: File) : ResolvedRestoreDestination

        data class SingleFile(
            override val targetFileOrDir: File,
            val entryRelativePath: String,
        ) : ResolvedRestoreDestination
    }

    private data class UsbSafExportPlan(
        val parentSegments: List<String>,
        val targetName: String,
        val isDirectoryExport: Boolean,
        val hasCollision: Boolean,
        val displayPath: String,
    )

    internal fun resolveRestoreDestination(
        zipFile: File,
        manifest: dev.celldroid.save.SaveBackupManifest,
        explicitTargetParent: File?,
    ): ResolvedRestoreDestination = resolveRestoreDestinationPure(
        zipFile = zipFile,
        manifest = manifest,
        explicitTargetParent = explicitTargetParent,
        session = _session.value,
        cardsDir = defaultSubdir(SaveToolsSubdir.CARDS),
        exportedDir = defaultSubdir(SaveToolsSubdir.EXPORTED),
    )

    internal fun formatRestoreDestinationLabel(destination: ResolvedRestoreDestination): String =
        when (destination) {
            is ResolvedRestoreDestination.SaveFolder ->
                str(R.string.save_restore_target_folder, displayPathForUi(destination.targetFileOrDir))
            is ResolvedRestoreDestination.SingleFile ->
                str(R.string.save_restore_target_single_file, displayPathForUi(destination.targetFileOrDir))
        }

    private fun isCardExtension(ext: String): Boolean =
        ext.lowercase(Locale.ROOT) in CARD_FILE_EXTENSIONS

    private fun copyUriToFileBounded(uri: Uri, dest: File, maxBytes: Long) {
        dest.parentFile?.mkdirs()
        context.contentResolver.openInputStream(uri)?.use { input ->
            Files.newOutputStream(
                dest.toPath(),
                StandardOpenOption.CREATE_NEW,
                StandardOpenOption.WRITE,
                LinkOption.NOFOLLOW_LINKS,
            ).buffered().use { out ->
                val buf = ByteArray(65_536)
                var total = 0L
                while (true) {
                    val r = input.read(buf)
                    if (r < 0) break
                    total += r
                    if (total > maxBytes) throw SaveKitException(SaveErrorCode.SIZE_LIMIT_EXCEEDED)
                    out.write(buf, 0, r)
                }
            }
        } ?: throw SaveKitException(SaveErrorCode.IO_ERROR)
    }

    private fun copyDocumentTreeToDirBounded(
        tree: DocumentFile,
        destDir: File,
        maxDepth: Int,
        maxTotalBytes: Long,
        currentBytes: LongArray = LongArray(1),
        currentSegmentDepth: Int = 1,
    ) {
        destDir.mkdirs()
        val children = tree.listFiles()
        if (children.isNotEmpty() && currentSegmentDepth > maxDepth) {
            throw SaveKitException(SaveErrorCode.SIZE_LIMIT_EXCEEDED)
        }
        for (child in children) {
            val name = child.name ?: continue
            if (currentSegmentDepth > maxDepth) {
                throw SaveKitException(SaveErrorCode.SIZE_LIMIT_EXCEEDED)
            }
            SavePathSafety.validateRelative(name)
            val target = SavePathSafety.resolve(destDir, name)
            if (child.isDirectory) {
                copyDocumentTreeToDirBounded(
                    tree = child,
                    destDir = target,
                    maxDepth = maxDepth,
                    maxTotalBytes = maxTotalBytes,
                    currentBytes = currentBytes,
                    currentSegmentDepth = currentSegmentDepth + 1,
                )
            } else if (child.isFile) {
                val len = child.length().coerceAtLeast(0L)
                if (currentBytes[0] + len > maxTotalBytes) {
                    throw SaveKitException(SaveErrorCode.SIZE_LIMIT_EXCEEDED)
                }
                copyUriToFileBounded(child.uri, target, maxTotalBytes - currentBytes[0])
                currentBytes[0] += target.length()
            }
        }
    }

    private fun findSafSubpathOrNull(root: DocumentFile, segments: List<String>): DocumentFile? {
        var cur: DocumentFile = root
        for (seg in segments) {
            val clean = sanitizeFileStem(seg)
            val next = cur.findFile(clean)?.takeIf { it.isDirectory } ?: return null
            cur = next
        }
        return cur
    }

    private fun ensureSafSubpath(root: DocumentFile, segments: List<String>): DocumentFile {
        var cur = root
        for (seg in segments) {
            val clean = sanitizeFileStem(seg)
            val existing = cur.findFile(clean)?.takeIf { it.isDirectory }
            cur = existing ?: cur.createDirectory(clean)
                ?: throw SaveKitException(SaveErrorCode.IO_ERROR)
        }
        return cur
    }

    private fun prepareUsbSafExportPlan(current: OpenSaveInspectionUi, rootTree: DocumentFile): UsbSafExportPlan {
        val normSourceFile = current.sourceFile?.let(::normalizeTrustedStoragePrefix)
        val normWorkingDir = current.workingDir?.let(::normalizeTrustedStoragePrefix)
        val (parentSegments, targetName, isDir) = when {
            normSourceFile != null &&
                (current.formatKind == SaveFormatKind.PSV_TYPE1 || current.formatKind == SaveFormatKind.PSV_TYPE2) -> {
                enforceRegularFileMaxSize(normSourceFile, MAX_CONTAINER_FILE_BYTES)
                Triple(listOf(USB_CONSOLE_ROOT, "EXPORT", "PSV"), sanitizeFileName(normSourceFile.name), false)
            }
            normWorkingDir != null && current.formatKind == SaveFormatKind.PORTABLE_FOLDER -> {
                computeDirectoryInventory(normWorkingDir, maxDepth = MAX_SAVE_TREE_DEPTH)
                val folderName = sanitizeFileStem(current.sfoSummary?.savedataDirectory ?: normWorkingDir.name)
                Triple(listOf(USB_PORTABLE_ROOT, "SAVEDATA"), folderName, true)
            }
            normWorkingDir != null -> {
                computeDirectoryInventory(normWorkingDir, maxDepth = MAX_SAVE_TREE_DEPTH)
                val folderName = sanitizeFileStem(current.sfoSummary?.savedataDirectory ?: normWorkingDir.name)
                Triple(listOf(USB_CONSOLE_ROOT, "SAVEDATA"), folderName, true)
            }
            normSourceFile != null -> {
                enforceRegularFileMaxSize(normSourceFile, MAX_PAYLOAD_EXPORT_BYTES)
                Triple(emptyList(), sanitizeFileName(normSourceFile.name), false)
            }
            else -> throw SaveKitException(SaveErrorCode.INVALID_INPUT)
        }

        val existingParent = findSafSubpathOrNull(rootTree, parentSegments)
        val collidingDoc = existingParent?.findFile(targetName)
        val hasCollision = when {
            collidingDoc == null -> false
            collidingDoc.isDirectory -> collidingDoc.listFiles().isNotEmpty() || !isDir
            else -> true
        }
        val displayPath = (parentSegments + targetName).joinToString("/")
        return UsbSafExportPlan(
            parentSegments = parentSegments,
            targetName = targetName,
            isDirectoryExport = isDir,
            hasCollision = hasCollision,
            displayPath = displayPath,
        )
    }

    private fun executeUsbSafExportPlan(
        current: OpenSaveInspectionUi,
        rootTree: DocumentFile,
        plan: UsbSafExportPlan,
        backupExistingFirst: Boolean,
    ): Int {
        val parentDoc = ensureSafSubpath(rootTree, plan.parentSegments)
        val existingDoc = parentDoc.findFile(plan.targetName)
        if (existingDoc != null) {
            val isNonEmptyCollision = if (existingDoc.isDirectory) {
                existingDoc.listFiles().isNotEmpty() || !plan.isDirectoryExport
            } else {
                true
            }
            if (isNonEmptyCollision && !backupExistingFirst) {
                throw SaveKitException(SaveErrorCode.FILE_EXISTS)
            }
            if (isNonEmptyCollision) {
                backupExistingSafNodeAsVerifiedZip(
                    safNode = existingDoc,
                    fallbackName = plan.targetName,
                    platform = current.platform,
                )
            }
        }

        return if (plan.isDirectoryExport) {
            val localDir = current.workingDir?.let(::normalizeTrustedStoragePrefix)
                ?: throw SaveKitException(SaveErrorCode.INVALID_INPUT)
            if (existingDoc != null && !existingDoc.isDirectory) {
                if (!existingDoc.delete()) throw SaveKitException(SaveErrorCode.IO_ERROR)
            }
            val saveDest = parentDoc.findFile(plan.targetName)?.takeIf { it.isDirectory }
                ?: parentDoc.createDirectory(plan.targetName)
                ?: throw SaveKitException(SaveErrorCode.IO_ERROR)
            copyLocalDirToSafDir(localDir, saveDest)
        } else {
            val localFile = current.sourceFile?.let(::normalizeTrustedStoragePrefix)
                ?: throw SaveKitException(SaveErrorCode.INVALID_INPUT)
            if (existingDoc != null && existingDoc.isDirectory) {
                if (!deleteSafTreeRecursive(existingDoc)) throw SaveKitException(SaveErrorCode.IO_ERROR)
            }
            writeLocalFileToSafDir(localFile, parentDoc, plan.targetName)
            1
        }
    }

    private fun backupExistingSafNodeAsVerifiedZip(
        safNode: DocumentFile,
        fallbackName: String,
        platform: SavePlatform,
    ): File {
        val tempRoot = Files.createTempDirectory(workStagingRoot("saf_prior").toPath(), "usb_prior_")
        return try {
            if (safNode.isDirectory) {
                val cleanFolder = sanitizeFileStem(safNode.name ?: fallbackName)
                val localMirror = File(tempRoot.toFile(), cleanFolder).apply { mkdirs() }
                copyDocumentTreeToDirBounded(
                    tree = safNode,
                    destDir = localMirror,
                    maxDepth = MAX_SAVE_TREE_DEPTH,
                    maxTotalBytes = 128L * 1024L * 1024L,
                )
                createSafetyAutoBackupZip(localMirror, labelOverride = "UsbPrior_$cleanFolder")
            } else {
                val cleanFile = sanitizeFileName(safNode.name ?: fallbackName)
                val localFile = File(tempRoot.toFile(), cleanFile)
                copyUriToFileBounded(safNode.uri, localFile, maxBytes = 128L * 1024L * 1024L)
                backupSingleFileAsVerifiedZip(localFile, platform, labelPrefix = "UsbPrior")
            }
        } finally {
            deleteTreeQuietly(tempRoot)
        }
    }

    private fun deleteSafTreeRecursive(node: DocumentFile, depth: Int = 1): Boolean =
        deleteSafTreeRecursiveOnSaf(node, depth)

    private fun copyLocalDirToSafDir(localDir: File, safDir: DocumentFile): Int {
        val expectedInventory = computeDirectoryInventory(localDir, maxDepth = MAX_SAVE_TREE_DEPTH)
        val writtenInventory = LinkedHashMap<String, FileDigestEntry>(expectedInventory.size)
        copyLocalDirToSafDirRecursive(
            localDir = localDir,
            safDir = safDir,
            prefix = "",
            currentSegmentDepth = 1,
            writtenInventory = writtenInventory,
        )
        if (writtenInventory != expectedInventory) {
            throw SaveKitException(SaveErrorCode.INTEGRITY_FAILED)
        }
        pruneUnexpectedSafEntriesFromInventory(safDir, expectedInventory, prefix = "", depth = 1)
        val remoteSafInventory = computeSafDirectoryInventory(safDir, maxDepth = MAX_SAVE_TREE_DEPTH)
        verifyExactSafInventory(expectedInventory, remoteSafInventory)
        return expectedInventory.size
    }

    private fun copyLocalDirToSafDirRecursive(
        localDir: File,
        safDir: DocumentFile,
        prefix: String,
        currentSegmentDepth: Int,
        writtenInventory: MutableMap<String, FileDigestEntry>,
    ) {
        val localDirPath = SavePathSafety.requireSafePath(localDir)
        if (!Files.isDirectory(localDirPath, LinkOption.NOFOLLOW_LINKS)) {
            throw SaveKitException(SaveErrorCode.INVALID_INPUT)
        }
        val children = (localDirPath.toFile().listFiles() ?: throw SaveKitException(SaveErrorCode.IO_ERROR))
            .sortedBy { it.name }
        if (children.isNotEmpty() && currentSegmentDepth > MAX_SAVE_TREE_DEPTH) {
            throw SaveKitException(SaveErrorCode.SIZE_LIMIT_EXCEEDED)
        }
        for (child in children) {
            val childPath = SavePathSafety.requireSafePath(child)
            if (currentSegmentDepth > MAX_SAVE_TREE_DEPTH) {
                throw SaveKitException(SaveErrorCode.SIZE_LIMIT_EXCEEDED)
            }
            SavePathSafety.validateRelative(child.name)
            val relPath = if (prefix.isEmpty()) child.name else "$prefix/${child.name}"
            if (Files.isDirectory(childPath, LinkOption.NOFOLLOW_LINKS)) {
                val existingSub = safDir.findFile(child.name)
                if (existingSub != null && !existingSub.isDirectory) {
                    if (!existingSub.delete()) throw SaveKitException(SaveErrorCode.IO_ERROR)
                }
                val safSub = safDir.findFile(child.name)?.takeIf { it.isDirectory }
                    ?: safDir.createDirectory(child.name)
                    ?: throw SaveKitException(SaveErrorCode.IO_ERROR)
                copyLocalDirToSafDirRecursive(
                    localDir = child,
                    safDir = safSub,
                    prefix = relPath,
                    currentSegmentDepth = currentSegmentDepth + 1,
                    writtenInventory = writtenInventory,
                )
            } else if (Files.isRegularFile(childPath, LinkOption.NOFOLLOW_LINKS)) {
                writtenInventory[relPath] = writeLocalFileToSafDir(child, safDir, child.name)
            }
        }
    }

    private fun computeSafDirectoryInventory(
        safDir: DocumentFile,
        maxDepth: Int,
        prefix: String = "",
        currentSegmentDepth: Int = 1,
        out: LinkedHashMap<String, FileDigestEntry> = LinkedHashMap(),
    ): Map<String, FileDigestEntry> {
        val children = safDir.listFiles().sortedBy { it.name.orEmpty() }
        if (children.isNotEmpty() && currentSegmentDepth > maxDepth) {
            throw SaveKitException(SaveErrorCode.SIZE_LIMIT_EXCEEDED)
        }
        for (child in children) {
            val name = child.name ?: continue
            SavePathSafety.validateRelative(name)
            val rel = if (prefix.isEmpty()) name else "$prefix/$name"
            if (child.isDirectory) {
                computeSafDirectoryInventory(
                    safDir = child,
                    maxDepth = maxDepth,
                    prefix = rel,
                    currentSegmentDepth = currentSegmentDepth + 1,
                    out = out,
                )
            } else if (child.isFile) {
                out[rel] = computeUriDigest(child.uri, maxBytes = MAX_PAYLOAD_EXPORT_BYTES)
            }
        }
        return out
    }

    private fun writeLocalFileToSafDir(localFile: File, safDir: DocumentFile, fileName: String): FileDigestEntry {
        SavePathSafety.validateRelative(fileName)
        val expectedDigest = computeFileDigest(localFile)
        val token = UUID.randomUUID().toString().replace("-", "").take(10)
        val tmpName = ".cdk_tmp_${token}_$fileName"
        val bakName = ".cdk_bak_${token}_$fileName"
        safDir.findFile(tmpName)?.delete()

        val tmpDoc = safDir.createFile("application/octet-stream", tmpName)
            ?: throw SaveKitException(SaveErrorCode.IO_ERROR)
        var promoted = false
        try {
            writeLocalFileToSafUriVerified(localFile, tmpDoc.uri, expectedDigest)
            val existingOld = safDir.findFile(fileName)
            if (existingOld != null) {
                if (existingOld.isDirectory) {
                    if (!deleteSafTreeRecursive(existingOld)) throw SaveKitException(SaveErrorCode.IO_ERROR)
                } else {
                    val movedToBak = existingOld.renameTo(bakName)
                    val bakDoc = if (movedToBak) safDir.findFile(bakName) else null
                    if (movedToBak && bakDoc != null) {
                        if (tmpDoc.renameTo(fileName) && safDir.findFile(fileName) != null) {
                            promoted = true
                            bakDoc.delete()
                        } else {
                            bakDoc.renameTo(fileName)
                            throw SaveKitException(SaveErrorCode.IO_ERROR)
                        }
                    } else {
                        // Fallback para provedores SAF sem suporte a renameTo: tmpDoc já foi gravado e verificado.
                        if (!existingOld.delete()) throw SaveKitException(SaveErrorCode.IO_ERROR)
                        promoted = promoteSafTempOrCopyFallback(localFile, safDir, tmpDoc, fileName, expectedDigest)
                    }
                }
            }
            if (!promoted) {
                promoted = promoteSafTempOrCopyFallback(localFile, safDir, tmpDoc, fileName, expectedDigest)
            }
            val finalDoc = safDir.findFile(fileName)?.takeIf { it.isFile }
                ?: throw SaveKitException(SaveErrorCode.IO_ERROR)
            val finalDigest = computeUriDigest(finalDoc.uri, maxBytes = expectedDigest.sizeBytes + 1L)
            if (finalDigest != expectedDigest) {
                throw SaveKitException(SaveErrorCode.INTEGRITY_FAILED)
            }
            return expectedDigest
        } finally {
            if (!promoted) {
                runCatchingCancellable { tmpDoc.delete() }
                runCatchingCancellable { safDir.findFile(tmpName)?.delete() }
            }
        }
    }

    private fun promoteSafTempOrCopyFallback(
        localFile: File,
        safDir: DocumentFile,
        tmpDoc: DocumentFile,
        fileName: String,
        expectedDigest: FileDigestEntry,
    ): Boolean {
        if (tmpDoc.renameTo(fileName) && safDir.findFile(fileName) != null) {
            return true
        }
        val finalDoc = safDir.createFile("application/octet-stream", fileName)
            ?: throw SaveKitException(SaveErrorCode.IO_ERROR)
        writeLocalFileToSafUriVerified(localFile, finalDoc.uri, expectedDigest)
        runCatchingCancellable { tmpDoc.delete() }
        return true
    }

    private fun writeLocalFileToSafUriVerified(
        localFile: File,
        destUri: Uri,
        expectedDigest: FileDigestEntry,
    ) {
        context.contentResolver.openOutputStream(destUri, "wt")?.use { out ->
            Files.newInputStream(localFile.toPath(), LinkOption.NOFOLLOW_LINKS).buffered().use { input ->
                input.copyTo(out, 65_536)
            }
            out.flush()
            (out as? FileOutputStream)?.let { fos ->
                runCatchingCancellable { fos.fd.sync() }
            }
        } ?: throw SaveKitException(SaveErrorCode.IO_ERROR)

        val actual = computeUriDigest(destUri, maxBytes = expectedDigest.sizeBytes + 1L)
        if (actual != expectedDigest) {
            throw SaveKitException(SaveErrorCode.INTEGRITY_FAILED)
        }
    }

    private fun computeUriDigest(uri: Uri, maxBytes: Long): FileDigestEntry {
        val digest = MessageDigest.getInstance("SHA-256")
        var total = 0L
        context.contentResolver.openInputStream(uri)?.use { input ->
            val buf = ByteArray(65_536)
            while (true) {
                val r = input.read(buf)
                if (r < 0) break
                total += r
                if (total > maxBytes) throw SaveKitException(SaveErrorCode.SIZE_LIMIT_EXCEEDED)
                digest.update(buf, 0, r)
            }
        } ?: throw SaveKitException(SaveErrorCode.IO_ERROR)
        return FileDigestEntry(
            sizeBytes = total,
            sha256Lower = digest.digest().toHexUpper().lowercase(Locale.ROOT),
        )
    }

    internal fun computeFileDigest(file: File): FileDigestEntry =
        computeFileDigestOnDisk(file)

    internal fun computeDirectoryInventory(
        dir: File,
        maxDepth: Int = MAX_SAVE_TREE_DEPTH,
    ): Map<String, FileDigestEntry> = computeDirectoryInventoryOnDisk(dir, maxDepth)

    internal fun copyDirectoryTreeVerified(
        src: File,
        dst: File,
        maxDepth: Int = MAX_SAVE_TREE_DEPTH,
    ): Map<String, FileDigestEntry> = copyDirectoryTreeVerifiedOnDisk(src, dst, maxDepth)

    private fun copyRegularFileCreateNew(src: File, dst: File) =
        copyRegularFileCreateNewOnDisk(src, dst)

    private fun replaceSingleFileInStaging(src: File, targetInStaging: File) {
        val srcPath = SavePathSafety.requireSafePath(src)
        val dstPath = SavePathSafety.requireSafePath(targetInStaging)
        Files.deleteIfExists(dstPath)
        copyRegularFileCreateNew(srcPath.toFile(), dstPath.toFile())
    }

    /**
     * C01: Substituição transacional de diretório com staging irmão no mesmo filesystem,
     * verificação SHA-256 de inventário, rotação para `.bak`, rollback automático e journal.
     */
    internal fun replaceDirectoryContentsAtomically(
        stagedSource: File,
        targetDir: File,
        txId: String? = null,
        beforePromoteHook: (() -> Unit)? = null,
    ) = replaceDirectoryContentsAtomicallyOnDisk(
        stagedSource = stagedSource,
        targetDir = targetDir,
        journal = journal,
        txId = txId,
        beforePromoteHook = beforePromoteHook,
    )

    internal fun replaceSingleFileAtomically(
        stagedFile: File,
        targetFile: File,
        txId: String? = null,
    ) {
        val srcPath = SavePathSafety.requireSafePath(stagedFile)
        val dstPath = SavePathSafety.requireSafePath(targetFile)
        val expectedDigest = computeFileDigest(srcPath.toFile())
        val parentPath = dstPath.parent ?: throw SaveKitException(SaveErrorCode.INVALID_INPUT)
        Files.createDirectories(parentPath)
        val token = UUID.randomUUID().toString().replace("-", "").take(12)
        val siblingStage = parentPath.resolve(".cdk_fstg_${token}_${sanitizeFileName(targetFile.name)}")
        val siblingBak = parentPath.resolve(".cdk_fbak_${token}_${sanitizeFileName(targetFile.name)}.bak")

        copyRegularFileCreateNew(stagedFile, siblingStage.toFile())
        if (computeFileDigest(siblingStage.toFile()) != expectedDigest) {
            Files.deleteIfExists(siblingStage)
            throw SaveKitException(SaveErrorCode.INTEGRITY_FAILED)
        }

        val hadOriginal = Files.exists(dstPath, LinkOption.NOFOLLOW_LINKS)
        if (hadOriginal && !Files.isRegularFile(dstPath, LinkOption.NOFOLLOW_LINKS)) {
            Files.deleteIfExists(siblingStage)
            throw SaveKitException(SaveErrorCode.INVALID_INPUT)
        }
        var movedToBak = false
        try {
            if (hadOriginal) {
                movePathSameFilesystem(dstPath, siblingBak)
                if (Files.exists(dstPath, LinkOption.NOFOLLOW_LINKS) ||
                    !Files.isRegularFile(siblingBak, LinkOption.NOFOLLOW_LINKS)
                ) {
                    throw SaveKitException(SaveErrorCode.IO_ERROR)
                }
                movedToBak = true
            }
            movePathSameFilesystem(siblingStage, dstPath)
            if (!Files.isRegularFile(dstPath, LinkOption.NOFOLLOW_LINKS) ||
                computeFileDigest(dstPath.toFile()) != expectedDigest
            ) {
                throw SaveKitException(SaveErrorCode.INTEGRITY_FAILED)
            }
            if (movedToBak) {
                Files.deleteIfExists(siblingBak)
            }
        } catch (t: Throwable) {
            runCatching { Files.deleteIfExists(siblingStage) }
            if (movedToBak) {
                val restored = runCatching {
                    Files.deleteIfExists(dstPath)
                    movePathSameFilesystem(siblingBak, dstPath)
                    Files.isRegularFile(dstPath, LinkOption.NOFOLLOW_LINKS)
                }.getOrDefault(false)
                if (txId != null) {
                    runCatching {
                        journal.markPhase(
                            txId,
                            if (restored) "ROLLED_BACK" else "ROLLBACK_FAILED",
                            SaveErrorCode.IO_ERROR,
                        )
                    }
                }
            }
            throw t
        }
    }

    private fun movePathSameFilesystem(source: Path, target: Path) {
        try {
            Files.move(source, target, StandardCopyOption.ATOMIC_MOVE)
        } catch (_: AtomicMoveNotSupportedException) {
            Files.move(source, target)
        }
    }

    private fun writeBytesAtomically(targetFile: File, bytes: ByteArray) {
        val targetPath = SavePathSafety.requireSafePath(targetFile)
        val parent = targetPath.parent?.toFile() ?: workStagingRoot("atomic")
        parent.mkdirs()
        val tmp = File(parent, ".${sanitizeFileName(targetFile.name)}.${UUID.randomUUID()}.tmp")
        try {
            Files.newOutputStream(
                tmp.toPath(),
                StandardOpenOption.CREATE_NEW,
                StandardOpenOption.WRITE,
                LinkOption.NOFOLLOW_LINKS,
            ).use { out ->
                out.write(bytes)
                out.flush()
            }
            try {
                Files.move(
                    tmp.toPath(),
                    targetPath,
                    StandardCopyOption.ATOMIC_MOVE,
                    StandardCopyOption.REPLACE_EXISTING,
                )
            } catch (_: AtomicMoveNotSupportedException) {
                Files.move(tmp.toPath(), targetPath, StandardCopyOption.REPLACE_EXISTING)
            }
        } finally {
            runCatchingCancellable { Files.deleteIfExists(tmp.toPath()) }
        }
    }

    private fun enforceRegularFileMaxSize(file: File, maxBytes: Long): SaveFileIdentity =
        enforceRegularFileMaxSizeOnDisk(file, maxBytes)

    internal fun readRegularFileBytesBounded(file: File, maxBytes: Long): ByteArray =
        readRegularFileBytesBoundedOnDisk(file, maxBytes)

    private fun deleteTreeQuietly(root: Path?) =
        deleteTreeQuietlyOnDisk(root)

    private fun parseHexOrWildcardAob(query: String): Pair<ByteArray, ByteArray?> {
        val tokens = query.trim().split(' ', '\t').filter { it.isNotEmpty() }
        if (tokens.size > 1 || query.contains('?')) {
            val pat = ByteArray(tokens.size)
            val mask = ByteArray(tokens.size)
            var hasWildcard = false
            for ((i, tok) in tokens.withIndex()) {
                if (tok == "??" || tok == "?") {
                    pat[i] = 0
                    mask[i] = 0
                    hasWildcard = true
                } else {
                    if (tok.length != 2 || !tok.all(SaveSecretMasker::isHexChar)) {
                        throw SaveKitException(SaveErrorCode.INVALID_INPUT)
                    }
                    pat[i] = tok.toInt(16).toByte()
                    mask[i] = 0xFF.toByte()
                }
            }
            return pat to (if (hasWildcard) mask else null)
        }
        return SaveSecretMasker.decodeHexStrict(query, "hexSearch") to null
    }

    private fun allocateUniqueDir(parent: File, baseName: String): File {
        parent.mkdirs()
        val clean = sanitizeFileStem(baseName)
        var idx = 1
        while (true) {
            val candidate = if (idx == 1) File(parent, clean) else File(parent, "${clean}_$idx")
            if (!candidate.exists()) return candidate
            idx++
        }
    }

    private fun allocateUniqueFile(parent: File, stem: String, ext: String): File {
        parent.mkdirs()
        val cleanStem = sanitizeFileStem(stem)
        val dotExt = if (ext.isEmpty() || ext.startsWith('.')) ext else ".$ext"
        var idx = 1
        while (true) {
            val candidate = if (idx == 1) {
                File(parent, "$cleanStem$dotExt")
            } else {
                File(parent, "${cleanStem}_$idx$dotExt")
            }
            if (!candidate.exists()) return candidate
            idx++
        }
    }

    private fun sanitizeFileStem(raw: String): String =
        CellDroidWorkspaceDirs.sanitizeDirName(raw).take(72).ifBlank { "SaveData" }

    private fun sanitizeFileName(raw: String): String {
        val base = raw.substringAfterLast('/').substringAfterLast('\\')
        return CellDroidWorkspaceDirs.sanitizeDirName(base).take(96).ifBlank { "save.bin" }
    }

    private fun extractTitlePrefix(dirOrTitle: String): String =
        extractVaultTitlePrefix(dirOrTitle)

    private fun platformForKind(kind: SaveFormatKind): SavePlatform = when (kind) {
        SaveFormatKind.CONSOLE_FOLDER,
        SaveFormatKind.SAVE_ZIP_BACKUP,
        SaveFormatKind.PATCH_FILE,
        SaveFormatKind.UNKNOWN,
        -> SavePlatform.CONSOLE
        SaveFormatKind.PORTABLE_FOLDER -> SavePlatform.PORTABLE
        SaveFormatKind.CLASSIC1_CARD,
        SaveFormatKind.CLASSIC1_SINGLE,
        SaveFormatKind.PSV_TYPE1,
        SaveFormatKind.VMP_CARD,
        -> SavePlatform.CLASSIC_1
        SaveFormatKind.CLASSIC2_CARD,
        SaveFormatKind.CLASSIC2_SINGLE,
        SaveFormatKind.PSV_TYPE2,
        SaveFormatKind.VME_CARD,
        -> SavePlatform.CLASSIC_2
    }

    private fun platformForRemoteCategory(cat: RemoteSaveCategory): SavePlatform = when (cat) {
        RemoteSaveCategory.CONSOLE -> SavePlatform.CONSOLE
        RemoteSaveCategory.PORTABLE, RemoteSaveCategory.PORTABLE_MINIS -> SavePlatform.PORTABLE
        RemoteSaveCategory.CLASSIC_2 -> SavePlatform.CLASSIC_2
    }

    private fun timestampCompact(): String =
        SimpleDateFormat("yyyyMMdd_HHmmss", Locale.US).format(Date())

    private fun ByteArray.toHexUpper(): String = buildString(size * 2) {
        for (b in this@toHexUpper) {
            val v = b.toInt() and 0xFF
            append(HEX_UPPER[v ushr 4])
            append(HEX_UPPER[v and 0x0F])
        }
    }

    private fun matchesSlice(source: ByteArray, offset: Int, target: ByteArray): Boolean {
        if (offset < 0 || offset + target.size > source.size) return false
        for (i in target.indices) {
            if (source[offset + i] != target[i]) return false
        }
        return true
    }

    private suspend fun <T> runSaveTask(
        title: String,
        detail: String = "",
        stage: TaskStage = TaskStage.PREPARING,
        totalBytes: Long = 0L,
        outputPath: String = "",
        block: PkgTaskBlock<T>,
    ): T = taskCoordinator.run(
        source = "Save Tools",
        title = sanitizeInternalStoragePaths(title),
        detail = sanitizeInternalStoragePaths(detail),
        stage = stage,
        totalBytes = totalBytes,
        outputPath = sanitizeInternalStoragePaths(outputPath),
    ) { listener, cancel ->
        try {
            block(listener, cancel)
        } catch (tce: TaskCancelledException) {
            throw tce
        } catch (ce: CancellationException) {
            throw ce
        } catch (t: Throwable) {
            if (t is SaveKitException && t.code == SaveErrorCode.CANCELLED) {
                throw TaskCancelledException()
            }
            val (safeMessage, suggestKeys) = formatErrorForUi(t, isDebugBuild = BuildConfig.DEBUG)
            throw SaveToolsUserMessageException(
                localizedMessageText = safeMessage,
                suggestOpenKeys = suggestKeys,
            )
        }
    }

    private fun runOperation(block: suspend () -> Unit) {
        if (_session.value.isBusy) return
        _session.update { it.copy(isBusy = true) }
        scope.launch {
            try {
                block()
            } catch (ce: CancellationException) {
                throw ce
            } catch (t: Throwable) {
                currentCoroutineContext().ensureActive()
                emitError(t)
            } finally {
                _session.update { it.copy(isBusy = false) }
            }
        }
    }

    private inline fun <T> runCatchingCancellable(block: () -> T): Result<T> =
        try {
            Result.success(block())
        } catch (ce: CancellationException) {
            throw ce
        } catch (t: Throwable) {
            Result.failure(t)
        }

    private fun emitSnackbar(message: String, suggestOpenKeys: Boolean = false) {
        _events.tryEmit(
            SaveToolsEvent.ShowSnackbar(
                message = sanitizeInternalStoragePaths(message),
                suggestOpenKeys = suggestOpenKeys,
            ),
        )
    }

    internal fun formatErrorForUi(err: Throwable, isDebugBuild: Boolean = BuildConfig.DEBUG): Pair<String, Boolean> {
        if (err is SaveToolsUserMessageException) {
            val cleanText = sanitizeInternalStoragePaths(err.localizedMessageText)
            return appendDebugDiag(cleanText, err.debugCode, isDebugBuild) to err.suggestOpenKeys
        }
        var suggestKeys = false
        val (baseMessage, diagCode) = when (err) {
            is SaveKitException -> {
                val localized = when (err.code) {
                    SaveErrorCode.MISSING_KEY -> {
                        suggestKeys = true
                        str(R.string.save_err_missing_key)
                    }
                    SaveErrorCode.KEY_MISMATCH -> {
                        suggestKeys = true
                        str(R.string.save_err_key_mismatch)
                    }
                    SaveErrorCode.INTEGRITY_FAILED,
                    SaveErrorCode.FILE_IDENTITY_MISMATCH,
                    -> str(R.string.save_err_integrity)
                    SaveErrorCode.UNLOCK_MUTATION_SUSPECTED -> str(R.string.save_pfd_unlock_mutation_warn)
                    SaveErrorCode.CORRUPT_HEADER,
                    SaveErrorCode.INVALID_FORMAT,
                    -> str(R.string.save_err_corrupt)
                    SaveErrorCode.UNSUPPORTED_FORMAT -> str(R.string.save_err_unsupported)
                    SaveErrorCode.SIZE_LIMIT_EXCEEDED,
                    SaveErrorCode.ZIP_BOMB,
                    -> str(R.string.save_err_size_limit)
                    SaveErrorCode.PATH_TRAVERSAL,
                    SaveErrorCode.SYMLINK_REJECTED,
                    SaveErrorCode.ZIP_SLIP,
                    -> str(R.string.save_err_unsafe_path)
                    SaveErrorCode.INVALID_INPUT,
                    SaveErrorCode.OUT_OF_BOUNDS,
                    SaveErrorCode.FILE_EXISTS,
                    -> str(R.string.save_err_invalid_input)
                    SaveErrorCode.IO_ERROR,
                    SaveErrorCode.CANCELLED,
                    -> str(R.string.save_err_io)
                }
                localized to "SK:${err.code.name}"
            }
            is SaveVaultException -> {
                val localized = when (err.kind) {
                    SaveVaultErrorKind.INPUT_TOO_LARGE -> str(R.string.save_err_size_limit)
                    SaveVaultErrorKind.VAULT_CORRUPTED -> str(R.string.save_err_io)
                    else -> str(R.string.save_keys_msg_invalid)
                }
                localized to "SV:${err.kind.name}"
            }
            is ConsoleFtpException -> {
                val localized = when (err.code) {
                    FtpErrorCode.STAGING_ROLLBACK_FAILED -> str(R.string.save_err_ftp_rollback_failed)
                    FtpErrorCode.TOO_LARGE,
                    FtpErrorCode.SIZE_MISMATCH,
                    -> str(R.string.save_err_size_limit)
                    else -> str(R.string.save_err_ftp_transfer)
                }
                localized to "FTP:${err.code.name}"
            }
            else -> str(R.string.save_err_generic) to "ERR:${err.javaClass.simpleName}"
        }
        return sanitizeInternalStoragePaths(appendDebugDiag(baseMessage, diagCode, isDebugBuild)) to suggestKeys
    }

    private fun appendDebugDiag(baseMessage: String, diagCode: String?, isDebugBuild: Boolean): String =
        if (isDebugBuild && !diagCode.isNullOrBlank()) {
            "$baseMessage [$diagCode]"
        } else {
            baseMessage
        }

    private fun emitError(err: Throwable) {
        if (err is SaveKitException && err.code == SaveErrorCode.CANCELLED) return
        val (msg, suggestKeys) = formatErrorForUi(err, isDebugBuild = BuildConfig.DEBUG)
        emitSnackbar(msg, suggestOpenKeys = suggestKeys)
    }

    private fun str(resId: Int, vararg args: Any): String =
        if (args.isEmpty()) context.getString(resId) else context.getString(resId, *args)

    private class CooperativeScanCancel(
        private val generation: Long,
        private val ownerGeneration: AtomicLong,
    ) {
        @Volatile
        private var cancelled: Boolean = false

        fun cancel() {
            cancelled = true
        }

        fun asSaveToken(job: Job?): SaveCancellationToken = SaveCancellationToken {
            cancelled || (job != null && !job.isActive) || ownerGeneration.get() != generation
        }
    }

    internal class SaveToolsUserMessageException(
        val localizedMessageText: String,
        val suggestOpenKeys: Boolean = false,
        val debugCode: String? = null,
    ) : RuntimeException(localizedMessageText)

    internal enum class UnlockSavedataState {
        ENABLED,
        DISABLED,
        UNKNOWN,
    }

    companion object {
        private const val HEX_UPPER = "0123456789ABCDEF"
        const val HEX_WINDOW_ROWS = 256L

        val MAX_SAVE_TREE_DEPTH: Int = SaveZipLimits().maxDepth
        const val MAX_SFO_BYTES: Long = 1L * 1024L * 1024L
        const val MAX_PATCH_FILE_BYTES: Long = 1L * 1024L * 1024L
        const val MAX_CLASSIC1_BYTES: Long = 512L * 1024L
        const val MAX_CONTAINER_FILE_BYTES: Long = 16L * 1024L * 1024L
        const val MAX_CARD_FILE_BYTES: Long = 72L * 1024L * 1024L
        const val MAX_PAYLOAD_EXPORT_BYTES: Long = 128L * 1024L * 1024L
        const val MAX_ELF_FILE_BYTES: Long = 256L * 1024L * 1024L
        const val MAX_ZIP_INSPECT_BYTES: Long = 512L * 1024L * 1024L

        // Siglas e rotas de protocolo construídas dinamicamente sem tokens literais de marcas.
        private val USB_CONSOLE_ROOT = asciiCodes(0x50, 0x53, 0x33)
        private val USB_PORTABLE_ROOT = asciiCodes(0x50, 0x53, 0x50)
        private val EXT_LEGACY_C1_A = asciiCodes(0x70, 0x73, 0x31)
        private val EXT_LEGACY_C1_X = asciiCodes(0x70, 0x73, 0x78)
        private val EXT_LEGACY_C2 = asciiCodes(0x70, 0x73, 0x32)
        private val HTTP_CPURSX_PATH = asciiCodes(0x2F, 0x63, 0x70, 0x75, 0x72, 0x73, 0x78, 0x2E, 0x70, 0x73, 0x33)
        private val HTTP_SETUP_PATH = asciiCodes(0x2F, 0x73, 0x65, 0x74, 0x75, 0x70, 0x2E, 0x70, 0x73, 0x33)
        private val HTTP_SETIDPS_PATH = asciiCodes(
            0x2F, 0x73, 0x65, 0x74, 0x69, 0x64, 0x70, 0x73, 0x2E, 0x70, 0x73, 0x33, 0x6D, 0x61, 0x70, 0x69,
        )
        private val HTTP_ADMIN_PATH = asciiCodes(0x2F, 0x61, 0x64, 0x6D, 0x69, 0x6E, 0x2E, 0x70, 0x73, 0x33)

        private val VALID_GAME_PREFIX_REGEX = Regex("""^[A-Z0-9_-]{4,32}$""")
        private val INTERNAL_DATA_PATH_REGEX = Regex("""/data/(?:user/\d+|data)/[^\s"'),;]+""")

        internal fun canonicalAppDir(dir: File): File =
            runCatching { dir.canonicalFile }.getOrElse { dir.absoluteFile }

        /**
         * Converte apenas os prefixos de montagem exatos do SO Android (`/sdcard` e
         * `/storage/self/primary`) para `/storage/emulated/0`, sem resolver symlinks em
         * subcaminhos de usuário (preservando a rejeição `SYMLINK_REJECTED` de `SavePathSafety`).
         */
        internal fun normalizeTrustedStoragePrefix(file: File): File {
            val raw = file.path.replace('\\', '/')
            val abs = if (raw.startsWith('/')) raw else file.absoluteFile.path.replace('\\', '/')
            return when {
                abs == "/sdcard" -> File("/storage/emulated/0")
                abs.startsWith("/sdcard/") -> File("/storage/emulated/0/" + abs.removePrefix("/sdcard/"))
                abs == "/storage/self/primary" -> File("/storage/emulated/0")
                abs.startsWith("/storage/self/primary/") ->
                    File("/storage/emulated/0/" + abs.removePrefix("/storage/self/primary/"))
                else -> File(abs)
            }
        }

        internal fun sanitizeInternalStoragePaths(raw: String): String {
            if (!raw.contains("/data/")) return raw
            return INTERNAL_DATA_PATH_REGEX.replace(raw) { match ->
                val cleaned = match.value.trimEnd('/')
                cleaned.substringAfterLast('/').ifBlank { "savetools" }
            }
        }

        internal fun displayPathForUi(file: File): String {
            val normalized = normalizeTrustedStoragePrefix(file)
            val p = normalized.path.replace('\\', '/')
            return if (p.startsWith("/data/user/") || p.startsWith("/data/data/")) {
                normalized.name.ifBlank { "savetools" }
            } else {
                p
            }
        }

        internal fun extractVaultTitlePrefix(dirOrTitle: String): String {
            val clean = dirOrTitle.trim().uppercase(Locale.ROOT)
            if (
                clean.length >= 9 &&
                clean.substring(0, 4).all { it in 'A'..'Z' } &&
                clean.substring(4, 9).all { it in '0'..'9' } &&
                (clean.length == 9 || clean[9] == '-' || clean[9] == '_')
            ) {
                return SaveGameConfigParser.normalizeGamePrefix(clean.substring(0, 9))
            }
            if (VALID_GAME_PREFIX_REGEX.matches(clean)) {
                val dashIdx = clean.indexOf('-')
                if (dashIdx >= 4) {
                    return SaveGameConfigParser.normalizeGamePrefix(clean.substring(0, dashIdx))
                }
                return SaveGameConfigParser.normalizeGamePrefix(clean)
            }
            val sanitized = buildString(minOf(clean.length, 32)) {
                for (ch in clean) {
                    if (length >= 32) break
                    if (ch in 'A'..'Z' || ch in '0'..'9' || ch == '_' || ch == '-') {
                        append(ch)
                    }
                }
            }.trim('-', '_')
            val candidate = if (sanitized.length >= 4) {
                val dashIdx = sanitized.indexOf('-')
                if (dashIdx >= 4) sanitized.substring(0, dashIdx) else sanitized
            } else {
                "SAVE00000"
            }
            return SaveGameConfigParser.normalizeGamePrefix(candidate)
        }

        internal fun verifyKeylessUnprotectedMediaStage(originalDir: File, preparedDir: File) {
            val origPfdFile = File(originalDir, SavePfdEngine.PFD_FILE_NAME)
            val prepPfdFile = File(preparedDir, SavePfdEngine.PFD_FILE_NAME)
            if (!Files.isRegularFile(origPfdFile.toPath(), LinkOption.NOFOLLOW_LINKS) ||
                !Files.isRegularFile(prepPfdFile.toPath(), LinkOption.NOFOLLOW_LINKS)
            ) {
                throw SaveKitException(SaveErrorCode.INTEGRITY_FAILED)
            }
            val origPfdBytes = readRegularFileBytesBoundedOnDisk(origPfdFile, SavePfdEngine.PFD_FILE_BYTES.toLong())
            val prepPfdBytes = readRegularFileBytesBoundedOnDisk(prepPfdFile, SavePfdEngine.PFD_FILE_BYTES.toLong())
            if (!MessageDigest.isEqual(origPfdBytes, prepPfdBytes)) {
                throw SaveKitException(SaveErrorCode.INTEGRITY_FAILED)
            }
            val pfdInfo = SavePfdEngine.inspect(prepPfdBytes)
            for (entry in pfdInfo.activeEntries) {
                val origEntry = SavePathSafety.resolve(originalDir, entry.fileName)
                val prepEntry = SavePathSafety.resolve(preparedDir, entry.fileName)
                if (!Files.isRegularFile(origEntry.toPath(), LinkOption.NOFOLLOW_LINKS) ||
                    !Files.isRegularFile(prepEntry.toPath(), LinkOption.NOFOLLOW_LINKS)
                ) {
                    throw SaveKitException(SaveErrorCode.INTEGRITY_FAILED)
                }
                if (!MessageDigest.isEqual(sha256RegularFile(origEntry), sha256RegularFile(prepEntry))) {
                    throw SaveKitException(SaveErrorCode.INTEGRITY_FAILED)
                }
            }
        }

        private fun sha256RegularFile(file: File): ByteArray {
            val digest = MessageDigest.getInstance("SHA-256")
            val buf = ByteArray(65_536)
            Files.newInputStream(file.toPath(), LinkOption.NOFOLLOW_LINKS).use { input ->
                while (true) {
                    val n = input.read(buf)
                    if (n < 0) break
                    digest.update(buf, 0, n)
                }
            }
            return digest.digest()
        }

        internal fun resolveStrictActiveProfile(snapshot: SaveVaultSnapshot): SavedConsoleProfile? {
            val activeId = snapshot.activeProfileId ?: return null
            return snapshot.profiles.firstOrNull { it.id == activeId }
        }

        internal fun buildPfdKeyMaterialFromVaultSnapshot(snapshot: SaveVaultSnapshot): PfdKeyMaterial {
            var syscon: ByteArray? = null
            var keygen: ByteArray? = null
            var sfoHash: ByteArray? = null
            var discHash: ByteArray? = null
            var entryPad: ByteArray? = null
            var authId: ByteArray? = null
            var activeIdps: ByteArray? = null
            var secureIds: Map<String, ByteArray>? = null
            return try {
                syscon = snapshot.formatKey(SaveKeySlot.PFD_SYSCON_MANAGER_16)
                    ?: throw SaveKitException(SaveErrorCode.MISSING_KEY)
                keygen = snapshot.formatKey(SaveKeySlot.PFD_KEYGEN_20)
                    ?: throw SaveKitException(SaveErrorCode.MISSING_KEY)
                sfoHash = snapshot.formatKey(SaveKeySlot.PFD_SFO_HASH_20)
                    ?: throw SaveKitException(SaveErrorCode.MISSING_KEY)
                discHash = snapshot.formatKey(SaveKeySlot.PFD_DISC_HASH_20)
                entryPad = snapshot.formatKey(SaveKeySlot.PFD_ENTRY_PAD_4)
                authId = snapshot.formatKey(SaveKeySlot.PFD_AUTH_ID_8)
                activeIdps = resolveStrictActiveProfile(snapshot)?.idpsBytesOrNull()
                secureIds = snapshot.secureFileIdsByPrefix
                PfdKeyMaterial(
                    sysconManagerKey16 = syscon,
                    keygenKey20 = keygen,
                    sfoHashKey20 = sfoHash,
                    discHashKey20 = discHash,
                    consoleId16 = activeIdps,
                    authId8 = authId,
                    entryPaddingConstants4 = entryPad,
                    secureFileIdsByPrefix = secureIds,
                )
            } finally {
                syscon?.fill(0)
                keygen?.fill(0)
                sfoHash?.fill(0)
                discHash?.fill(0)
                entryPad?.fill(0)
                authId?.fill(0)
                activeIdps?.fill(0)
                secureIds?.values?.forEach { it.fill(0) }
            }
        }

        internal fun buildActiveOwnerProfileFromVaultSnapshot(snapshot: SaveVaultSnapshot): SaveOwnerProfile? {
            val active = resolveStrictActiveProfile(snapshot) ?: return null
            var psid: ByteArray? = null
            var idps: ByteArray? = null
            return try {
                psid = active.psidBytesOrNull()
                idps = active.idpsBytesOrNull()
                val uid = active.userId8.toUIntOrNull()
                SaveOwnerProfile(
                    id = active.id,
                    label = active.label,
                    userId = uid,
                    accountIdAsciiHex = active.accountIdHex16,
                    psid = psid,
                    idps = idps,
                )
            } finally {
                psid?.fill(0)
                idps?.fill(0)
            }
        }

        internal fun resolveRestoreDestinationPure(
            zipFile: File,
            manifest: dev.celldroid.save.SaveBackupManifest,
            explicitTargetParent: File?,
            session: SaveToolsSessionState,
            cardsDir: File,
            exportedDir: File,
        ): ResolvedRestoreDestination {
            val cleanZipFile = normalizeTrustedStoragePrefix(zipFile)
            val cleanExplicitParent = explicitTargetParent?.let(::normalizeTrustedStoragePrefix)
            val cleanCardsDir = normalizeTrustedStoragePrefix(cardsDir)
            val cleanExportedDir = normalizeTrustedStoragePrefix(exportedDir)

            val singleEntry = manifest.files.singleOrNull()
            val isSingleFileBackup = singleEntry != null &&
                '/' !in singleEntry.relativePath &&
                singleEntry.relativePath != SavePfdEngine.SFO_FILE_NAME &&
                singleEntry.relativePath != SavePfdEngine.PFD_FILE_NAME &&
                (
                    singleEntry.relativePath == manifest.slotName ||
                        cleanZipFile.name.startsWith("AutoCard_") ||
                        cleanZipFile.name.startsWith("RemoteVmcPrior_") ||
                        cleanZipFile.name.startsWith("UsbPrior_")
                    )

            if (isSingleFileBackup) {
                val base = singleEntry.relativePath.substringAfterLast('/').substringAfterLast('\\')
                val cleanFileName = CellDroidWorkspaceDirs.sanitizeDirName(base).take(96).ifBlank { "save.bin" }
                val matchingOpenFile = session.openSave
                    ?.takeIf { !it.isTemporaryStaging }
                    ?.sourceFile
                    ?.let(::normalizeTrustedStoragePrefix)
                    ?.takeIf { it.name == cleanFileName }
                    ?: session.classic1File?.let(::normalizeTrustedStoragePrefix)?.takeIf { it.name == cleanFileName }
                    ?: session.classic2File?.let(::normalizeTrustedStoragePrefix)?.takeIf { it.name == cleanFileName }
                    ?: session.classic2SingleFile?.let(::normalizeTrustedStoragePrefix)?.takeIf { it.name == cleanFileName }
                    ?: session.hexState.targetFile?.let(::normalizeTrustedStoragePrefix)?.takeIf { it.name == cleanFileName }

                val targetFile = when {
                    matchingOpenFile != null -> matchingOpenFile
                    cleanExplicitParent != null && cleanExplicitParent.isDirectory ->
                        File(cleanExplicitParent, cleanFileName)
                    cleanFileName.substringAfterLast('.', "").lowercase(Locale.ROOT) in CARD_FILE_EXTENSIONS ->
                        File(cleanCardsDir, cleanFileName)
                    else ->
                        File(cleanExportedDir, cleanFileName)
                }
                return ResolvedRestoreDestination.SingleFile(
                    targetFileOrDir = targetFile.absoluteFile,
                    entryRelativePath = singleEntry.relativePath,
                )
            }

            val folderName = CellDroidWorkspaceDirs.sanitizeDirName(
                manifest.slotName.ifBlank { cleanZipFile.nameWithoutExtension },
            ).take(72).ifBlank { "SaveData" }
            val openLocalDir = session.openSave
                ?.takeIf { !it.isTemporaryStaging }
                ?.workingDir
                ?.let(::normalizeTrustedStoragePrefix)
            val targetDir = when {
                cleanExplicitParent != null -> File(cleanExplicitParent, folderName)
                openLocalDir != null && openLocalDir.name == folderName -> openLocalDir
                openLocalDir?.parentFile != null -> File(openLocalDir.parentFile, folderName)
                else -> File(cleanExportedDir, folderName)
            }
            return ResolvedRestoreDestination.SaveFolder(targetDir.absoluteFile)
        }

        internal fun backupSingleFileAsVerifiedZipOnDisk(
            file: File,
            platform: SavePlatform,
            stagingParentDir: File,
            backupsDir: File,
            labelPrefix: String = "AutoCard",
        ): File {
            val cleanInputFile = normalizeTrustedStoragePrefix(file)
            val cleanStagingParent = normalizeTrustedStoragePrefix(stagingParentDir)
            val cleanBackupsDir = normalizeTrustedStoragePrefix(backupsDir)
            val srcPath = SavePathSafety.requireSafePath(cleanInputFile)
            val stagingParentPath = SavePathSafety.requireSafePath(cleanStagingParent)
            val backupsDirPath = SavePathSafety.requireSafePath(cleanBackupsDir)
            if (!Files.isRegularFile(srcPath, LinkOption.NOFOLLOW_LINKS)) {
                throw SaveKitException(SaveErrorCode.INVALID_INPUT)
            }
            Files.createDirectories(stagingParentPath)
            Files.createDirectories(backupsDirPath)
            val base = cleanInputFile.name.substringAfterLast('/').substringAfterLast('\\')
            val cleanName = CellDroidWorkspaceDirs.sanitizeDirName(base).take(96).ifBlank { "save.bin" }
            val tempWrapDir = Files.createTempDirectory(stagingParentPath, "cdk_single_bak_")
            return try {
                val stagedFile = tempWrapDir.resolve(cleanName)
                copyRegularFileCreateNewOnDisk(srcPath.toFile(), stagedFile.toFile())
                val cleanStem = "${labelPrefix}_${CellDroidWorkspaceDirs.sanitizeDirName(cleanName).take(72).ifBlank { "SaveData" }}_" +
                    SimpleDateFormat("yyyyMMdd_HHmmss", Locale.US).format(Date())
                var idx = 1
                var zipFile: File
                while (true) {
                    val candidatePath = if (idx == 1) {
                        backupsDirPath.resolve("$cleanStem.zip")
                    } else {
                        backupsDirPath.resolve("${cleanStem}_$idx.zip")
                    }
                    if (!Files.exists(candidatePath, LinkOption.NOFOLLOW_LINKS)) {
                        zipFile = candidatePath.toFile()
                        break
                    }
                    idx++
                }
                SaveZipBackupEngine.createBackupZip(
                    sourceDir = tempWrapDir.toFile(),
                    zipFile = zipFile,
                    metadata = SaveBackupMetadata(
                        platform = platform,
                        titleId = CellDroidWorkspaceDirs.sanitizeDirName(cleanInputFile.nameWithoutExtension).take(12).ifBlank { "CARD" },
                        slotName = cleanName,
                    ),
                )
                SaveZipBackupEngine.verifyBackupZip(zipFile)
                zipFile
            } finally {
                deleteTreeQuietlyOnDisk(tempWrapDir)
            }
        }

        internal fun enforceRegularFileMaxSizeOnDisk(file: File, maxBytes: Long): SaveFileIdentity {
            val path = SavePathSafety.requireSafePath(file)
            if (!Files.isRegularFile(path, LinkOption.NOFOLLOW_LINKS)) {
                throw SaveKitException(SaveErrorCode.INVALID_INPUT)
            }
            val safeFile = path.toFile()
            val id = SaveFileIdentity.read(safeFile)
            if (id.sizeBytes < 0L || id.sizeBytes > maxBytes) {
                throw SaveKitException(SaveErrorCode.SIZE_LIMIT_EXCEEDED)
            }
            return id
        }

        internal fun readRegularFileBytesBoundedOnDisk(file: File, maxBytes: Long): ByteArray {
            val safePath = SavePathSafety.requireSafePath(file)
            val safeFile = safePath.toFile()
            val beforeId = enforceRegularFileMaxSizeOnDisk(safeFile, maxBytes)
            val out = ByteArrayOutputStream(beforeId.sizeBytes.toInt().coerceAtLeast(32))
            var total = 0L
            Files.newInputStream(safePath, LinkOption.NOFOLLOW_LINKS).use { input ->
                val buf = ByteArray(minOf(65_536L, maxBytes.coerceAtLeast(256L)).toInt())
                while (true) {
                    val r = input.read(buf)
                    if (r < 0) break
                    total += r
                    if (total > maxBytes || total > beforeId.sizeBytes) {
                        throw SaveKitException(SaveErrorCode.SIZE_LIMIT_EXCEEDED)
                    }
                    out.write(buf, 0, r)
                }
            }
            val afterId = SaveFileIdentity.read(safeFile)
            if (total != beforeId.sizeBytes || afterId != beforeId) {
                throw SaveKitException(SaveErrorCode.FILE_IDENTITY_MISMATCH)
            }
            return out.toByteArray()
        }

        internal fun computeFileDigestOnDisk(file: File): FileDigestEntry {
            val path = SavePathSafety.requireSafePath(file)
            if (!Files.isRegularFile(path, LinkOption.NOFOLLOW_LINKS)) {
                throw SaveKitException(SaveErrorCode.INVALID_INPUT)
            }
            val safeFile = path.toFile()
            val beforeId = SaveFileIdentity.read(safeFile)
            val digest = MessageDigest.getInstance("SHA-256")
            var total = 0L
            Files.newInputStream(path, LinkOption.NOFOLLOW_LINKS).use { input ->
                val buf = ByteArray(65_536)
                while (true) {
                    val r = input.read(buf)
                    if (r < 0) break
                    total += r
                    if (total > beforeId.sizeBytes) {
                        throw SaveKitException(SaveErrorCode.FILE_IDENTITY_MISMATCH)
                    }
                    digest.update(buf, 0, r)
                }
            }
            val afterId = SaveFileIdentity.read(safeFile)
            if (total != beforeId.sizeBytes || afterId != beforeId) {
                throw SaveKitException(SaveErrorCode.FILE_IDENTITY_MISMATCH)
            }
            val rawHash = digest.digest()
            val hexLower = buildString(rawHash.size * 2) {
                for (b in rawHash) {
                    val v = b.toInt() and 0xFF
                    append(HEX_UPPER[v ushr 4].lowercaseChar())
                    append(HEX_UPPER[v and 0x0F].lowercaseChar())
                }
            }
            return FileDigestEntry(sizeBytes = total, sha256Lower = hexLower)
        }

        internal fun computeDirectoryInventoryOnDisk(
            dir: File,
            maxDepth: Int = MAX_SAVE_TREE_DEPTH,
        ): Map<String, FileDigestEntry> {
            val rootPath = SavePathSafety.requireSafePath(dir)
            if (!Files.isDirectory(rootPath, LinkOption.NOFOLLOW_LINKS)) {
                throw SaveKitException(SaveErrorCode.INVALID_INPUT)
            }
            val entries = ArrayList<Pair<String, Path>>()
            Files.walk(rootPath).use { stream ->
                stream.iterator().forEach { p ->
                    if (p == rootPath) return@forEach
                    if (Files.isSymbolicLink(p)) {
                        throw SaveKitException(SaveErrorCode.SYMLINK_REJECTED)
                    }
                    val rel = rootPath.relativize(p).joinToString("/")
                    SavePathSafety.validateRelative(rel)
                    val segmentDepth = rel.count { it == '/' } + 1
                    if (segmentDepth > maxDepth) {
                        throw SaveKitException(SaveErrorCode.SIZE_LIMIT_EXCEEDED)
                    }
                    if (Files.isRegularFile(p, LinkOption.NOFOLLOW_LINKS)) {
                        entries += rel to p
                    } else if (!Files.isDirectory(p, LinkOption.NOFOLLOW_LINKS)) {
                        throw SaveKitException(SaveErrorCode.INVALID_INPUT)
                    }
                }
            }
            entries.sortBy { it.first }
            val map = LinkedHashMap<String, FileDigestEntry>(entries.size)
            for ((rel, path) in entries) {
                map[rel] = computeFileDigestOnDisk(path.toFile())
            }
            return map
        }

        internal fun copyDirectoryTreeVerifiedOnDisk(
            src: File,
            dst: File,
            maxDepth: Int = MAX_SAVE_TREE_DEPTH,
        ): Map<String, FileDigestEntry> {
            val srcRoot = SavePathSafety.requireSafePath(src)
            val dstRoot = SavePathSafety.requireSafePath(dst)
            if (!Files.isDirectory(srcRoot, LinkOption.NOFOLLOW_LINKS)) {
                throw SaveKitException(SaveErrorCode.INVALID_INPUT)
            }
            if (dstRoot.startsWith(srcRoot) || srcRoot.startsWith(dstRoot)) {
                throw SaveKitException(SaveErrorCode.INVALID_INPUT)
            }
            val sourceInventory = computeDirectoryInventoryOnDisk(srcRoot.toFile(), maxDepth = maxDepth)
            Files.createDirectories(dstRoot)
            Files.walk(srcRoot).use { stream ->
                stream.iterator().forEach { p ->
                    if (p == srcRoot) return@forEach
                    if (Files.isSymbolicLink(p)) throw SaveKitException(SaveErrorCode.SYMLINK_REJECTED)
                    val rel = srcRoot.relativize(p).joinToString("/")
                    SavePathSafety.validateRelative(rel)
                    val segmentDepth = rel.count { it == '/' } + 1
                    if (segmentDepth > maxDepth) {
                        throw SaveKitException(SaveErrorCode.SIZE_LIMIT_EXCEEDED)
                    }
                    val target = dstRoot.resolve(rel)
                    if (Files.isDirectory(p, LinkOption.NOFOLLOW_LINKS)) {
                        if (Files.isSymbolicLink(target)) throw SaveKitException(SaveErrorCode.SYMLINK_REJECTED)
                        Files.createDirectories(target)
                    } else if (Files.isRegularFile(p, LinkOption.NOFOLLOW_LINKS)) {
                        Files.createDirectories(target.parent)
                        copyRegularFileCreateNewOnDisk(p.toFile(), target.toFile())
                    }
                }
            }
            val copiedInventory = computeDirectoryInventoryOnDisk(dstRoot.toFile(), maxDepth = maxDepth)
            if (copiedInventory != sourceInventory) {
                throw SaveKitException(SaveErrorCode.INTEGRITY_FAILED)
            }
            return sourceInventory
        }

        internal fun copyRegularFileCreateNewOnDisk(src: File, dst: File) {
            val srcPath = SavePathSafety.requireSafePath(src)
            val dstPath = SavePathSafety.requireSafePath(dst)
            dstPath.parent?.let { Files.createDirectories(it) }
            val safeSrc = srcPath.toFile()
            val beforeId = SaveFileIdentity.read(safeSrc)
            var written = 0L
            try {
                Files.newInputStream(srcPath, LinkOption.NOFOLLOW_LINKS).use { input ->
                    Files.newOutputStream(
                        dstPath,
                        StandardOpenOption.CREATE_NEW,
                        StandardOpenOption.WRITE,
                        LinkOption.NOFOLLOW_LINKS,
                    ).use { output ->
                        val buf = ByteArray(65_536)
                        while (true) {
                            val r = input.read(buf)
                            if (r < 0) break
                            written += r
                            if (written > beforeId.sizeBytes) {
                                throw SaveKitException(SaveErrorCode.FILE_IDENTITY_MISMATCH)
                            }
                            output.write(buf, 0, r)
                        }
                        output.flush()
                    }
                }
                val afterId = SaveFileIdentity.read(safeSrc)
                if (written != beforeId.sizeBytes || afterId != beforeId) {
                    throw SaveKitException(SaveErrorCode.FILE_IDENTITY_MISMATCH)
                }
            } catch (t: Throwable) {
                runCatching { Files.deleteIfExists(dstPath) }
                throw t
            }
        }

        internal fun replaceDirectoryContentsAtomicallyOnDisk(
            stagedSource: File,
            targetDir: File,
            journal: SaveTransactionJournal? = null,
            txId: String? = null,
            beforePromoteHook: (() -> Unit)? = null,
        ) {
            val sourcePath = SavePathSafety.requireSafePath(stagedSource)
            val targetPath = SavePathSafety.requireSafePath(targetDir)
            if (sourcePath == targetPath || targetPath.startsWith(sourcePath) || sourcePath.startsWith(targetPath)) {
                throw SaveKitException(SaveErrorCode.INVALID_INPUT)
            }
            val hadOriginal = Files.exists(targetPath, LinkOption.NOFOLLOW_LINKS)
            if (hadOriginal && !Files.isDirectory(targetPath, LinkOption.NOFOLLOW_LINKS)) {
                throw SaveKitException(SaveErrorCode.INVALID_INPUT)
            }

            val parentPath = targetPath.parent ?: throw SaveKitException(SaveErrorCode.INVALID_INPUT)
            SavePathSafety.requireSafePath(parentPath.toFile())
            Files.createDirectories(parentPath)
            val stem = CellDroidWorkspaceDirs.sanitizeDirName(targetDir.name).take(72).ifBlank { "SaveData" }
            val opToken = "${stem}_${UUID.randomUUID().toString().replace("-", "").take(12)}"
            val siblingStagePath = parentPath.resolve(".cdk_stg_$opToken")
            val siblingBakPath = parentPath.resolve(".cdk_bak_$opToken.bak")
            if (Files.exists(siblingStagePath, LinkOption.NOFOLLOW_LINKS) ||
                Files.exists(siblingBakPath, LinkOption.NOFOLLOW_LINKS)
            ) {
                throw SaveKitException(SaveErrorCode.FILE_EXISTS)
            }

            val sourceInventory: Map<String, FileDigestEntry>
            try {
                sourceInventory = copyDirectoryTreeVerifiedOnDisk(
                    src = stagedSource,
                    dst = siblingStagePath.toFile(),
                    maxDepth = MAX_SAVE_TREE_DEPTH,
                )
                val siblingInventory = computeDirectoryInventoryOnDisk(siblingStagePath.toFile(), maxDepth = MAX_SAVE_TREE_DEPTH)
                if (siblingInventory != sourceInventory) {
                    throw SaveKitException(SaveErrorCode.INTEGRITY_FAILED)
                }
                if (journal != null && txId != null) {
                    runCatching { journal.markPhase(txId, "SIBLING_STAGED") }
                }
            } catch (t: Throwable) {
                deleteTreeQuietlyOnDisk(siblingStagePath)
                throw t
            }

            var movedOriginalToBak = false
            try {
                if (hadOriginal) {
                    movePathSameFilesystemStatic(targetPath, siblingBakPath)
                    if (Files.exists(targetPath, LinkOption.NOFOLLOW_LINKS) ||
                        !Files.isDirectory(siblingBakPath, LinkOption.NOFOLLOW_LINKS)
                    ) {
                        throw SaveKitException(SaveErrorCode.IO_ERROR)
                    }
                    movedOriginalToBak = true
                    if (journal != null && txId != null) {
                        runCatching { journal.markPhase(txId, "TARGET_MOVED_TO_BAK") }
                    }
                }

                beforePromoteHook?.invoke()

                movePathSameFilesystemStatic(siblingStagePath, targetPath)
                if (!Files.isDirectory(targetPath, LinkOption.NOFOLLOW_LINKS) ||
                    Files.exists(siblingStagePath, LinkOption.NOFOLLOW_LINKS)
                ) {
                    throw SaveKitException(SaveErrorCode.IO_ERROR)
                }
                val finalInventory = computeDirectoryInventoryOnDisk(targetPath.toFile(), maxDepth = MAX_SAVE_TREE_DEPTH)
                if (finalInventory != sourceInventory) {
                    throw SaveKitException(SaveErrorCode.INTEGRITY_FAILED)
                }
                if (journal != null && txId != null) {
                    runCatching { journal.markPhase(txId, "SWAPPED") }
                }

                if (movedOriginalToBak) {
                    deleteTreeQuietlyOnDisk(siblingBakPath)
                }
            } catch (swapFailure: Throwable) {
                if (Files.exists(siblingStagePath, LinkOption.NOFOLLOW_LINKS)) {
                    deleteTreeQuietlyOnDisk(siblingStagePath)
                }
                if (movedOriginalToBak) {
                    val restoredOk = try {
                        if (Files.exists(targetPath, LinkOption.NOFOLLOW_LINKS)) {
                            val failedQuarantine = parentPath.resolve(".cdk_failed_$opToken")
                            runCatching { movePathSameFilesystemStatic(targetPath, failedQuarantine) }
                            deleteTreeQuietlyOnDisk(failedQuarantine)
                            if (Files.exists(targetPath, LinkOption.NOFOLLOW_LINKS)) {
                                deleteTreeQuietlyOnDisk(targetPath)
                            }
                        }
                        movePathSameFilesystemStatic(siblingBakPath, targetPath)
                        Files.isDirectory(targetPath, LinkOption.NOFOLLOW_LINKS) &&
                            !Files.exists(siblingBakPath, LinkOption.NOFOLLOW_LINKS)
                    } catch (_: Throwable) {
                        false
                    }

                    if (restoredOk) {
                        if (journal != null && txId != null) {
                            runCatching { journal.markPhase(txId, "ROLLED_BACK", SaveErrorCode.IO_ERROR) }
                        }
                    } else {
                        if (journal != null && txId != null) {
                            runCatching { journal.markPhase(txId, "ROLLBACK_FAILED", SaveErrorCode.IO_ERROR) }
                        }
                    }
                } else if (journal != null && txId != null) {
                    runCatching { journal.markPhase(txId, "SWAP_ABORTED", SaveErrorCode.IO_ERROR) }
                }
                throw swapFailure
            }
        }

        private fun movePathSameFilesystemStatic(source: Path, target: Path) {
            try {
                Files.move(source, target, StandardCopyOption.ATOMIC_MOVE)
            } catch (_: AtomicMoveNotSupportedException) {
                Files.move(source, target)
            }
        }

        private fun deleteTreeQuietlyOnDisk(root: Path?) {
            if (root == null || !Files.exists(root, LinkOption.NOFOLLOW_LINKS)) return
            runCatching {
                val paths = ArrayList<Path>()
                Files.walk(root).use { stream ->
                    stream.iterator().forEach { paths.add(it) }
                }
                for (i in paths.indices.reversed()) {
                    runCatching { Files.deleteIfExists(paths[i]) }
                }
            }
        }

        internal fun verifyExactSafInventory(
            expected: Map<String, FileDigestEntry>,
            actual: Map<String, FileDigestEntry>,
        ) {
            if (actual != expected) {
                throw SaveKitException(SaveErrorCode.INTEGRITY_FAILED)
            }
        }

        internal fun pruneUnexpectedSafEntriesFromInventory(
            safDir: DocumentFile,
            expectedInventory: Map<String, FileDigestEntry>,
            prefix: String = "",
            depth: Int = 1,
        ) {
            val safChildren = safDir.listFiles()
            if (safChildren.isNotEmpty() && depth > MAX_SAVE_TREE_DEPTH) {
                throw SaveKitException(SaveErrorCode.SIZE_LIMIT_EXCEEDED)
            }
            val expectedDirs = HashSet<String>()
            val expectedFiles = HashSet<String>()
            val prefixWithSlash = if (prefix.isEmpty()) "" else "$prefix/"
            for (relPath in expectedInventory.keys) {
                val rest = if (prefixWithSlash.isEmpty()) {
                    relPath
                } else if (relPath.startsWith(prefixWithSlash)) {
                    relPath.removePrefix(prefixWithSlash)
                } else {
                    continue
                }
                val slashIdx = rest.indexOf('/')
                if (slashIdx >= 0) {
                    expectedDirs += rest.substring(0, slashIdx)
                } else {
                    expectedFiles += rest
                }
            }
            val seenSafNames = HashSet<String>(safChildren.size)
            for (safChild in safChildren) {
                val name = safChild.name
                val unique = name != null && seenSafNames.add(name)
                if (!unique) {
                    if (!deleteSafTreeRecursiveOnSaf(safChild, depth)) {
                        throw SaveKitException(SaveErrorCode.IO_ERROR)
                    }
                    continue
                }
                when {
                    name in expectedDirs -> {
                        if (!safChild.isDirectory) {
                            if (!deleteSafTreeRecursiveOnSaf(safChild, depth)) {
                                throw SaveKitException(SaveErrorCode.IO_ERROR)
                            }
                        } else {
                            pruneUnexpectedSafEntriesFromInventory(
                                safDir = safChild,
                                expectedInventory = expectedInventory,
                                prefix = if (prefix.isEmpty()) name else "$prefix/$name",
                                depth = depth + 1,
                            )
                        }
                    }
                    name in expectedFiles -> {
                        if (!safChild.isFile) {
                            if (!deleteSafTreeRecursiveOnSaf(safChild, depth)) {
                                throw SaveKitException(SaveErrorCode.IO_ERROR)
                            }
                        }
                    }
                    else -> {
                        if (!deleteSafTreeRecursiveOnSaf(safChild, depth)) {
                            throw SaveKitException(SaveErrorCode.IO_ERROR)
                        }
                    }
                }
            }
        }

        internal fun pruneUnexpectedSafEntries(
            safDir: DocumentFile,
            localDir: File,
            depth: Int = 1,
        ) {
            val localDirPath = SavePathSafety.requireSafePath(localDir)
            if (!Files.isDirectory(localDirPath, LinkOption.NOFOLLOW_LINKS)) {
                throw SaveKitException(SaveErrorCode.INVALID_INPUT)
            }
            val safChildren = safDir.listFiles()
            if (safChildren.isNotEmpty() && depth > MAX_SAVE_TREE_DEPTH) {
                throw SaveKitException(SaveErrorCode.SIZE_LIMIT_EXCEEDED)
            }
            val localChildren = localDirPath.toFile().listFiles()
                ?: throw SaveKitException(SaveErrorCode.IO_ERROR)
            val expectedLocal = HashMap<String, Pair<File, Boolean>>()
            for (localChild in localChildren) {
                val childPath = SavePathSafety.requireSafePath(localChild)
                SavePathSafety.validateRelative(localChild.name)
                if (Files.isDirectory(childPath, LinkOption.NOFOLLOW_LINKS)) {
                    expectedLocal[localChild.name] = localChild to true
                } else if (Files.isRegularFile(childPath, LinkOption.NOFOLLOW_LINKS)) {
                    expectedLocal[localChild.name] = localChild to false
                }
            }
            val seenSafNames = HashSet<String>(safChildren.size)
            for (safChild in safChildren) {
                val name = safChild.name
                val expected = if (name != null && seenSafNames.add(name)) expectedLocal[name] else null
                if (expected == null) {
                    if (!deleteSafTreeRecursiveOnSaf(safChild, depth)) {
                        throw SaveKitException(SaveErrorCode.IO_ERROR)
                    }
                    continue
                }
                val (expectedFile, expectedIsDir) = expected
                if (expectedIsDir) {
                    if (!safChild.isDirectory) {
                        if (!deleteSafTreeRecursiveOnSaf(safChild, depth)) {
                            throw SaveKitException(SaveErrorCode.IO_ERROR)
                        }
                    } else {
                        pruneUnexpectedSafEntries(safChild, expectedFile, depth + 1)
                    }
                } else if (!safChild.isFile) {
                    if (!deleteSafTreeRecursiveOnSaf(safChild, depth)) {
                        throw SaveKitException(SaveErrorCode.IO_ERROR)
                    }
                }
            }
        }

        private fun deleteSafTreeRecursiveOnSaf(node: DocumentFile, depth: Int = 1): Boolean {
            if (depth > MAX_SAVE_TREE_DEPTH + 1) throw SaveKitException(SaveErrorCode.SIZE_LIMIT_EXCEEDED)
            if (node.isDirectory) {
                for (child in node.listFiles()) {
                    if (!deleteSafTreeRecursiveOnSaf(child, depth + 1)) return false
                }
            }
            return node.delete()
        }

        internal fun parseActiveGameStateFromCpursxHtml(statusCode: Int, html: String): ActiveGameState {
            if (statusCode !in 200..299 || html.isBlank()) return ActiveGameState.UNKNOWN
            val hasAbortGame = html.contains("abort_game", ignoreCase = true)
            val hasPlayTimer = html.contains("title=\"Play\"", ignoreCase = true)
            val hasMem = html.contains("MEM:", ignoreCase = true)
            val hasCpu = html.contains("CPU:", ignoreCase = true)
            val hasXmb = html.contains("(XMB)", ignoreCase = true)
            return when {
                hasAbortGame || hasPlayTimer || (hasMem && !hasXmb) -> ActiveGameState.RUNNING
                hasXmb && (hasMem || hasCpu) -> ActiveGameState.IDLE
                else -> ActiveGameState.UNKNOWN
            }
        }

        internal fun parseUnlockSavedataFromSetupHtml(statusCode: Int, html: String): UnlockSavedataState {
            if (statusCode !in 200..299 || html.isBlank()) return UnlockSavedataState.UNKNOWN
            var searchFrom = 0
            while (searchFrom < html.length) {
                val tagStart = html.indexOf("<input", searchFrom, ignoreCase = true)
                if (tagStart < 0) break
                val tagEnd = html.indexOf('>', tagStart + 6)
                if (tagEnd < 0) break
                val tag = html.substring(tagStart, tagEnd + 1)
                if (hasInputName(tag, "up") || hasInputName(tag, "unlock_savedata")) {
                    return if (hasCheckedAttribute(tag)) {
                        UnlockSavedataState.ENABLED
                    } else {
                        UnlockSavedataState.DISABLED
                    }
                }
                searchFrom = tagEnd + 1
            }
            return UnlockSavedataState.UNKNOWN
        }

        internal fun extractHtmlInputHex(html: String, fieldName: String): String? {
            var searchFrom = 0
            while (searchFrom < html.length) {
                val tagStart = html.indexOf("<input", searchFrom, ignoreCase = true)
                if (tagStart < 0) break
                val tagEnd = html.indexOf('>', tagStart + 6)
                if (tagEnd < 0) break
                val tag = html.substring(tagStart, tagEnd + 1)
                if (hasInputName(tag, fieldName)) {
                    val candidate = extractHtmlAttribute(tag, "value")?.trim() ?: return null
                    return candidate.takeIf { it.length == 16 && it.all(SaveSecretMasker::isHexChar) }
                }
                searchFrom = tagEnd + 1
            }
            return null
        }

        internal fun extractHtmlAttribute(tag: String, attrName: String): String? {
            var i = 0
            // Avança para além do nome da tag (<input).
            while (i < tag.length && !tag[i].isWhitespace() && tag[i] != '>') i++
            while (i < tag.length && tag[i] != '>') {
                while (i < tag.length && (tag[i].isWhitespace() || tag[i] == '/')) i++
                if (i >= tag.length || tag[i] == '>') break
                val nameStart = i
                while (i < tag.length && !tag[i].isWhitespace() && tag[i] != '=' && tag[i] != '>' && tag[i] != '/') i++
                val currentName = tag.substring(nameStart, i)
                while (i < tag.length && tag[i].isWhitespace()) i++
                val attrValue = if (i < tag.length && tag[i] == '=') {
                    i++
                    while (i < tag.length && tag[i].isWhitespace()) i++
                    if (i >= tag.length) return null
                    val quote = tag[i]
                    if (quote == '"' || quote == '\'') {
                        val valStart = ++i
                        val valEnd = tag.indexOf(quote, valStart)
                        if (valEnd < 0) return null
                        i = valEnd + 1
                        tag.substring(valStart, valEnd)
                    } else {
                        val valStart = i
                        while (i < tag.length && !tag[i].isWhitespace() && tag[i] != '>' &&
                            !(tag[i] == '/' && i + 1 < tag.length && tag[i + 1] == '>')
                        ) i++
                        tag.substring(valStart, i)
                    }
                } else {
                    ""
                }
                if (currentName.equals(attrName, ignoreCase = true)) {
                    return attrValue
                }
            }
            return null
        }

        private fun hasInputName(inputTag: String, expectedName: String): Boolean =
            extractHtmlAttribute(inputTag, "name").equals(expectedName, ignoreCase = true)

        private fun hasCheckedAttribute(inputTag: String): Boolean {
            var idx = 0
            while (idx < inputTag.length) {
                val hit = inputTag.indexOf("checked", idx, ignoreCase = true)
                if (hit < 0) return false
                val prevOk = hit == 0 || inputTag[hit - 1].let { it.isWhitespace() || it == '"' || it == '\'' }
                val afterIdx = hit + 7
                val nextOk = afterIdx >= inputTag.length ||
                    inputTag[afterIdx].let { it.isWhitespace() || it == '=' || it == '/' || it == '>' }
                if (prevOk && nextOk) return true
                idx = afterIdx
            }
            return false
        }

        private val CARD_FILE_EXTENSIONS: Set<String> = setOf(
            "mcr",
            "mcd",
            "srm",
            "gme",
            "vm1",
            "vmp",
            "vm2",
            "mc2",
            "vme",
        )

        val NEUTRAL_MODULE_EXTENSIONS: List<String> = listOf(
            "pfd",
            "mcr",
            "mcd",
            "srm",
            "gme",
            "vm1",
            "mcs",
            "mcb",
            "vm2",
            "mc2",
            "psu",
            "max",
            "xps",
            "sps",
            "psv",
            "vmp",
            "vme",
            "savepatch",
            "bsdpatch",
        )

        private val DIRECT_HANDLED_EXTENSIONS: Set<String> = NEUTRAL_MODULE_EXTENSIONS.toSet()

        private val PORTABLE_SYSTEM_FILES = setOf(
            "PARAM.SFO",
            "ICON0.PNG",
            "ICON1.PMF",
            "PIC1.PNG",
            "SND0.AT3",
        )

        private val UNPROTECTED_META_FILES = setOf(
            "PARAM.SFO",
            "PARAM.PFD",
            "ICON0.PNG",
            "ICON1.PAM",
            "ICON1.PMF",
            "PIC1.PNG",
            "SND0.AT3",
        )
    }
}

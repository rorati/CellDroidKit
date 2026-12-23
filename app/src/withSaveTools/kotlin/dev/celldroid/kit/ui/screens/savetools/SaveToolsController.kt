package dev.celldroid.kit.ui.screens.savetools

import android.content.Context
import android.database.Cursor
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.net.Uri
import android.os.CancellationSignal
import android.os.OperationCanceledException
import android.provider.DocumentsContract
import androidx.documentfile.provider.DocumentFile
import dev.celldroid.core.crypto.ZeroingByteAccumulator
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
import dev.celldroid.kit.net.ConsoleRemoteUser
import dev.celldroid.kit.net.FtpErrorCode
import dev.celldroid.kit.net.FtpRemoteEntry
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
import java.io.Closeable
import java.io.DataInputStream
import java.io.File
import java.io.FileOutputStream
import java.io.InputStream
import java.io.OutputStream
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
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.atomic.AtomicReference
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.awaitCancellation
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
    private val ftpPortOverride: Int? = null,
    private val ioDispatcher: CoroutineDispatcher = Dispatchers.IO,
    private val journalDir: File = File(canonicalAppDir(context.filesDir), "savetools/transactions"),
    private val httpGetTransport: (suspend (console: ConsoleProfile, pathAndQuery: String) -> Pair<Int, String>)? = null,
    private val safTreeResolver: (Context, Uri?, String) -> DocumentFile? = { ctx, uri, _ ->
        uri?.let { DocumentFile.fromTreeUri(ctx, it) }
    },
    private val safDocInputOpener: (Context, DocumentFile) -> InputStream? = { ctx, doc ->
        ctx.contentResolver.openInputStream(doc.uri)
    },
    private val safDocOutputOpener: (Context, DocumentFile) -> OutputStream? = { ctx, doc ->
        ctx.contentResolver.openOutputStream(doc.uri, "wt")
    },
    private val safFileCreator: (DocumentFile, String, String) -> DocumentFile? = { dir, mime, name ->
        dir.createFile(mime, name)
    },
    private val stringResolver: (Int, Array<out Any>) -> String = { resId, args ->
        resolveAndroidStringSafe(context, resId, args)
    },
    private val pngThumbnailDecoder: (ByteArray, Int) -> Bitmap? = ::decodeLibraryThumbnailFromBytesDefault,
    private val safDocRenamer: (DocumentFile, String) -> Boolean = { doc, newName ->
        doc.renameTo(newName)
    },
    private val safChildrenQueryOpener: (
        context: Context,
        treeUri: Uri?,
        dir: DocumentFile,
        cancellationSignal: CancellationSignal?,
        registerCancelCallback: ((() -> Unit) -> Unit),
    ) -> Pair<Iterator<SafQueriedEntry>, Closeable>? = ::openSafChildrenCursorDefault,
    private val safDocDeleter: (DocumentFile) -> Boolean = { it.delete() },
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

    private val sessionGeneration = AtomicLong(0L)
    private val inspectGeneration = AtomicLong(0L)
    private val libraryScanGeneration = AtomicLong(0L)
    private val remoteGeneration = AtomicLong(0L)
    private val scanGeneration = AtomicLong(0L)

    internal fun currentSessionGenerationForTest(): Long = sessionGeneration.get()
    private val confirmationSeq = AtomicLong(1L)
    private var inspectJob: Job? = null
    @Volatile
    private var libraryScanJob: Job? = null
    private var remoteJob: Job? = null
    private var scanJob: Job? = null
    private val activeSafCancelHooksByJob = ConcurrentHashMap<Job, CopyOnWriteArrayList<() -> Unit>>()

    private fun cancelJobWithSafHooks(job: Job?) {
        if (job == null) return
        invokeSafHooksForJobTree(job)
        job.cancel()
        invokeSafHooksForJobTree(job)
    }

    private fun invokeSafHooksForJobTree(root: Job) {
        val visited = HashSet<Job>()
        val queue = ArrayDeque<Job>()
        if (visited.add(root)) queue.addLast(root)
        while (queue.isNotEmpty()) {
            val current = queue.removeFirst()
            activeSafCancelHooksByJob[current]?.forEach { hook ->
                runCatching { hook() }
            }
            for (child in current.children) {
                if (visited.add(child)) {
                    queue.addLast(child)
                }
            }
        }
    }

    private fun isJobInSubtree(root: Job, target: Job): Boolean {
        if (root === target) return true
        val visited = HashSet<Job>()
        val queue = ArrayDeque<Job>()
        visited.add(root)
        queue.addLast(root)
        while (queue.isNotEmpty()) {
            val current = queue.removeFirst()
            for (child in current.children) {
                if (child === target) return true
                if (visited.add(child)) {
                    queue.addLast(child)
                }
            }
        }
        return false
    }

    private val libraryThumbLock = Any()
    private val libraryThumbnailCache = object : LinkedHashMap<String, Bitmap>(64, 0.75f, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, Bitmap>?): Boolean =
            size > MAX_LIBRARY_THUMBNAIL_CACHE_ENTRIES
    }

    private val hexMutex = Mutex()
    private var activeHexBuffer: PagedHexBuffer? = null

    private val scanMutex = Mutex()
    private var activeScanSession: ValueScanSession? = null
    private val activeScanCancel = AtomicReference<CooperativeScanCancel?>(null)

    private val manualKeyLock = Any()
    private var manualTitleKeyChars: CharArray? = null

    private val inspectionTempLock = Any()
    private var inspectionTempDir: File? = null

    internal fun activeInspectionTempDirForTest(): File? = synchronized(inspectionTempLock) {
        inspectionTempDir
    }

    private fun replaceInspectionTempDir(newTempDir: File?) {
        val toDelete: File? = synchronized(inspectionTempLock) {
            val prev = inspectionTempDir
            inspectionTempDir = newTempDir
            if (prev != null &&
                (newTempDir == null || normalizeTrustedStoragePrefix(prev).path != normalizeTrustedStoragePrefix(newTempDir).path)
            ) {
                prev
            } else {
                null
            }
        }
        if (toDelete != null) {
            deleteTreeQuietly(toDelete.toPath())
        }
    }

    // Limita requisições HTTP ao servidor do Console (MAX_WWW_THREADS = 8).
    private val consoleHttpSemaphore = Semaphore(2)

    init {
        refreshBackupsAndTransactions()
        scope.launch {
            saveVault.statusFlow.collect {
                recomputeLibraryKeyStatuses()
            }
        }
        restorePersistedSaveLibraryOnInit()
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
        inspectJob = null
        cancelJobWithSafHooks(libraryScanJob)
        libraryScanJob = null
        remoteJob?.cancel()
        remoteJob = null
        sessionGeneration.incrementAndGet()
        inspectGeneration.incrementAndGet()
        libraryScanGeneration.incrementAndGet()
        remoteGeneration.incrementAndGet()
        replaceInspectionTempDir(null)
        clearLibraryThumbnailCache()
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
                openSave = null,
                pendingConfirmation = null,
                isLoadingRemote = false,
                library = it.library.copy(isScanning = false),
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
            if (pending.expectedLibraryRootKey != null || pending.expectedLibraryScanGeneration != null) {
                val lib = _session.value.library
                val activeRootKey = currentCommittedLibraryRootKey(lib)
                if (!lib.isLoaded ||
                    lib.isScanning ||
                    activeRootKey.isNullOrEmpty() ||
                    activeRootKey != pending.expectedLibraryRootKey ||
                    lib.committedScanGeneration <= 0L ||
                    lib.committedScanGeneration != pending.expectedLibraryScanGeneration
                ) {
                    throw SaveKitException(SaveErrorCode.FILE_IDENTITY_MISMATCH)
                }
            }
            pending.onConfirm()
        }
    }

    private fun requestOverwriteConfirmation(
        targetLabel: String,
        operationLabel: String,
        isRemoteFtp: Boolean = false,
        expectedLibraryRootKey: String? = null,
        expectedLibraryScanGeneration: Long? = null,
        usbExportTargetIdentity: String? = null,
        block: suspend () -> Unit,
    ) {
        _session.update {
            it.copy(
                pendingConfirmation = PendingOverwriteConfirmation(
                    id = confirmationSeq.getAndIncrement(),
                    targetLabel = sanitizeInternalStoragePaths(targetLabel),
                    operationLabel = sanitizeInternalStoragePaths(operationLabel),
                    isRemoteFtp = isRemoteFtp,
                    expectedLibraryRootKey = expectedLibraryRootKey,
                    expectedLibraryScanGeneration = expectedLibraryScanGeneration,
                    usbExportTargetIdentity = usbExportTargetIdentity,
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

    /** Função #1: Abre pasta local de dado salvo (ou detecta automaticamente raiz de biblioteca). */
    fun openLocalSaveFolder(
        dir: File,
        recordRecent: Boolean = true,
        preserveManualKeyIfSameDir: Boolean = false,
    ) {
        val cleanDir = normalizeTrustedStoragePrefix(dir)
        val priorOpen = _session.value.openSave
        val sameOpenDir = preserveManualKeyIfSameDir &&
            priorOpen?.workingDir?.let(::normalizeTrustedStoragePrefix)?.path == cleanDir.path
        val retainedIsTemp = sameOpenDir && priorOpen?.isTemporaryStaging == true
        val retainedTempDir = if (retainedIsTemp) {
            synchronized(inspectionTempLock) { inspectionTempDir }
        } else {
            null
        }
        val retainedOrigFolder = if (sameOpenDir) priorOpen?.originalSourceFolderName else null
        val retainedSourceLabel = if (sameOpenDir) priorOpen?.sourcePathLabel else null
        if (!sameOpenDir) {
            clearManualTitleKey()
        }
        inspectJob?.cancel()
        val gen = inspectGeneration.incrementAndGet()
        _session.update { it.copy(isInspecting = true) }
        inspectJob = scope.launch {
            var delegateToLibrary = false
            try {
                val inspected = withContext(ioDispatcher) {
                    currentCoroutineContext().ensureActive()
                    val autoLibrary = if (retainedIsTemp) {
                        false
                    } else {
                        runCatchingCancellable {
                            !hasDirectParamSfoLocal(cleanDir) && isLocalSaveLibraryCandidate(cleanDir)
                        }.getOrDefault(false)
                    }
                    if (autoLibrary) {
                        return@withContext null
                    }
                    inspectDirectoryInternal(
                        dir = cleanDir,
                        sourceLabel = retainedSourceLabel ?: displayPathForUi(cleanDir),
                        isTempStaging = retainedIsTemp,
                        originalSourceFolderName = retainedOrigFolder ?: validateOriginalSourceSegmentOrNull(cleanDir.name),
                    )
                }
                if (inspectGeneration.get() == gen) {
                    if (inspected == null) {
                        delegateToLibrary = true
                    } else if (applyInspectedSave(inspected, ownedTempDir = retainedTempDir, expectedGeneration = gen)) {
                        if (recordRecent && !retainedIsTemp) {
                            persistPreferencesSafely {
                                preferencesStore.addRecentSavePath(cleanDir.absolutePath)
                            }
                        }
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
            if (delegateToLibrary && inspectGeneration.get() == gen) {
                openSaveLibraryFolder(cleanDir)
            }
        }
    }

    private fun openSingleLocalSaveFolderInternal(
        cleanDir: File,
        recordRecent: Boolean,
        preserveManualKeyIfSameDir: Boolean,
    ) {
        val priorOpen = _session.value.openSave
        val sameOpenDir = preserveManualKeyIfSameDir &&
            priorOpen?.workingDir?.let(::normalizeTrustedStoragePrefix)?.path == cleanDir.path
        val retainedIsTemp = sameOpenDir && priorOpen?.isTemporaryStaging == true
        val retainedTempDir = if (retainedIsTemp) {
            synchronized(inspectionTempLock) { inspectionTempDir }
        } else {
            null
        }
        val retainedOrigFolder = if (sameOpenDir) priorOpen?.originalSourceFolderName else null
        val retainedSourceLabel = if (sameOpenDir) priorOpen?.sourcePathLabel else null
        if (!sameOpenDir) {
            clearManualTitleKey()
        }
        inspectJob?.cancel()
        val gen = inspectGeneration.incrementAndGet()
        _session.update { it.copy(isInspecting = true) }
        inspectJob = scope.launch {
            try {
                val inspected = withContext(ioDispatcher) {
                    currentCoroutineContext().ensureActive()
                    inspectDirectoryInternal(
                        dir = cleanDir,
                        sourceLabel = retainedSourceLabel ?: displayPathForUi(cleanDir),
                        isTempStaging = retainedIsTemp,
                        originalSourceFolderName = retainedOrigFolder ?: validateOriginalSourceSegmentOrNull(cleanDir.name),
                    )
                }
                if (inspectGeneration.get() == gen) {
                    if (applyInspectedSave(inspected, ownedTempDir = retainedTempDir, expectedGeneration = gen)) {
                        if (recordRecent && !retainedIsTemp) {
                            persistPreferencesSafely {
                                preferencesStore.addRecentSavePath(cleanDir.absolutePath)
                            }
                        }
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
        val lowerName = cleanFile.name.lowercase(Locale.ROOT)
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
            var redirectFolder: File? = null
            try {
                val inspected = withContext(ioDispatcher) {
                    currentCoroutineContext().ensureActive()
                    if (cleanFile.isDirectory) {
                        redirectFolder = cleanFile
                        return@withContext null
                    }
                    if (lowerName == "param.sfo" || lowerName == "param.pfd") {
                        val parent = cleanFile.parentFile?.let(::normalizeTrustedStoragePrefix)
                        if (parent != null && parent.isDirectory) {
                            redirectFolder = parent
                            return@withContext null
                        }
                    }
                    inspectSingleFileInternal(cleanFile, displayPathForUi(cleanFile))
                }
                if (inspectGeneration.get() == gen && inspected != null) {
                    if (applyInspectedSave(inspected, expectedGeneration = gen)) {
                        routeCardOrContainerIfApplicable(cleanFile, inspected.formatKind)
                        if (recordRecent) {
                            persistPreferencesSafely {
                                preferencesStore.addRecentSavePath(cleanFile.absolutePath)
                            }
                        }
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
            val folder = redirectFolder
            if (folder != null && inspectGeneration.get() == gen) {
                openLocalSaveFolder(folder, recordRecent)
            }
        }
    }

    /** Função #1: Abre pasta via SAF / USB OTG (detecta biblioteca sem copiar tudo ou faz staging de save único). */
    fun openSafTree(treeUri: Uri) {
        openSafTreeInternal(treeUri = treeUri, safKey = treeUri.toString())
    }

    internal fun openSafTreeKeyForTest(safKey: String) {
        openSafTreeInternal(treeUri = null, safKey = safKey.trim())
    }

    private fun openSafTreeInternal(treeUri: Uri?, safKey: String) {
        clearManualTitleKey()
        inspectJob?.cancel()
        val gen = inspectGeneration.incrementAndGet()
        _session.update { it.copy(isInspecting = true) }
        inspectJob = scope.launch {
            var delegatedToLibrary = false
            val createdStageRoot = AtomicReference<File?>(null)
            try {
                val stagedPair = withContext(ioDispatcher) {
                    currentCoroutineContext().ensureActive()
                    val docTree = resolveSafTree(treeUri, safKey)
                        ?: throw SaveKitException(SaveErrorCode.IO_ERROR)
                    if (!hasDirectParamSfoSaf(docTree, treeUri = treeUri) &&
                        isSafSaveLibraryCandidate(docTree, treeUri = treeUri)
                    ) {
                        return@withContext null
                    }
                    val rawTreeName = docTree.name
                    val validatedOrigFolder = validateOriginalSourceSegmentOrNull(rawTreeName)
                    val folderName = sanitizeFileStem(rawTreeName ?: "SAF_SAVE")
                    val stageParent = Files.createTempDirectory(workStagingRoot("saf_open").toPath(), "saf_tree_").toFile()
                    createdStageRoot.set(stageParent)
                    var innerOk = false
                    try {
                        val stagedDir = File(stageParent, folderName).apply { mkdirs() }
                        val safSourceInv = computeSafDirectoryInventory(
                            safDir = docTree,
                            maxDepth = MAX_SAVE_TREE_DEPTH,
                            treeUri = treeUri,
                        )
                        val safSourceDirs = collectSafDirectoryRelPaths(
                            safDir = docTree,
                            maxDepth = MAX_SAVE_TREE_DEPTH,
                            treeUri = treeUri,
                        )
                        copyDocumentTreeToDirBounded(
                            tree = docTree,
                            destDir = stagedDir,
                            maxDepth = MAX_SAVE_TREE_DEPTH,
                            maxTotalBytes = 128L * 1024L * 1024L,
                            treeUri = treeUri,
                        )
                        verifyExactSafInventory(safSourceInv, computeDirectoryInventory(stagedDir, maxDepth = MAX_SAVE_TREE_DEPTH))
                        if (safSourceDirs != collectDirectoryRelPathsOnDisk(stagedDir, maxDepth = MAX_SAVE_TREE_DEPTH)) {
                            throw SaveKitException(SaveErrorCode.INTEGRITY_FAILED)
                        }
                        val ui = inspectDirectoryInternal(
                            dir = stagedDir,
                            sourceLabel = rawTreeName ?: safKey,
                            isTempStaging = true,
                            originalSourceFolderName = validatedOrigFolder,
                        )
                        innerOk = true
                        stageParent to ui
                    } finally {
                        if (!innerOk) {
                            createdStageRoot.compareAndSet(stageParent, null)
                            deleteTreeQuietly(stageParent.toPath())
                        }
                    }
                }
                if (stagedPair == null) {
                    if (inspectGeneration.get() == gen) {
                        delegatedToLibrary = true
                    }
                } else if (inspectGeneration.get() == gen) {
                    if (applyInspectedSave(stagedPair.second, ownedTempDir = stagedPair.first, expectedGeneration = gen)) {
                        createdStageRoot.set(null)
                    }
                }
            } catch (ce: CancellationException) {
                throw ce
            } catch (t: Throwable) {
                if (inspectGeneration.get() == gen) emitError(t)
            } finally {
                val orphanStage = createdStageRoot.getAndSet(null)
                if (orphanStage != null) {
                    withContext(NonCancellable + ioDispatcher) {
                        deleteTreeQuietly(orphanStage.toPath())
                    }
                }
                if (inspectGeneration.get() == gen) {
                    _session.update { it.copy(isInspecting = false) }
                }
            }
            if (delegatedToLibrary && inspectGeneration.get() == gen) {
                if (treeUri != null) {
                    openSaveLibrarySafTree(treeUri)
                } else {
                    openSaveLibrarySafKeyForTest(safKey)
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
            val createdStageRoot = AtomicReference<File?>(null)
            try {
                val validatedOrigFile = validateOriginalSourceSegmentOrNull(displayName)
                val lowerDisplay = displayName.trim().lowercase(Locale.ROOT)
                val isPatchDoc = lowerDisplay.endsWith(".savepatch") || lowerDisplay.endsWith(".bsdpatch")
                val stagedResult = withContext(ioDispatcher) {
                    currentCoroutineContext().ensureActive()
                    val cleanName = sanitizeFileName(displayName.ifBlank { "save_input.bin" })
                    val stageDir = Files.createTempDirectory(workStagingRoot("saf_doc").toPath(), "saf_doc_").toFile()
                    createdStageRoot.set(stageDir)
                    var innerOk = false
                    try {
                        val out = File(stageDir, cleanName)
                        copyUriToFileBounded(docUri, out, maxBytes = 96L * 1024L * 1024L)
                        if (isPatchDoc) {
                            val parsed = SavePatchEngine.parse(readRegularFileBytesBounded(out, MAX_PATCH_FILE_BYTES))
                            innerOk = true
                            Triple(stageDir, out, null to parsed)
                        } else {
                            val ui = inspectSingleFileInternal(
                                file = out,
                                sourceLabel = displayName.ifBlank { out.name },
                                isTempStaging = true,
                                originalSourceFileName = validatedOrigFile,
                            )
                            innerOk = true
                            Triple(stageDir, out, ui to null)
                        }
                    } finally {
                        if (!innerOk) {
                            createdStageRoot.compareAndSet(stageDir, null)
                            deleteTreeQuietly(stageDir.toPath())
                        }
                    }
                }
                val stageDir = stagedResult.first
                val stagedFile = stagedResult.second
                val (inspectedUi, parsedPatch) = stagedResult.third
                if (inspectGeneration.get() == gen) {
                    if (parsedPatch != null) {
                        val defaultSelected = parsedPatch.entries
                            .filter { it.required && it.unsupportedReason == null }
                            .mapTo(LinkedHashSet()) { it.name }
                        val defaultChoices = parsedPatch.options.mapNotNull { (tag, opts) ->
                            opts.firstOrNull()?.hex?.let { tag to it }
                        }.toMap()
                        _session.update {
                            it.copy(
                                loadedPatchFile = null,
                                loadedPatch = parsedPatch,
                                selectedPatchNames = defaultSelected,
                                selectedPatchChoices = defaultChoices,
                                patchDryRunResult = null,
                            )
                        }
                        selectTab(SaveToolsTab.EDIT)
                        emitSnackbar(str(R.string.save_msg_done, displayName.ifBlank { stagedFile.name }))
                    } else if (inspectedUi != null) {
                        if (applyInspectedSave(inspectedUi, ownedTempDir = stageDir, expectedGeneration = gen)) {
                            createdStageRoot.set(null)
                            routeCardOrContainerIfApplicable(stagedFile, inspectedUi.formatKind)
                        }
                    }
                }
            } catch (ce: CancellationException) {
                throw ce
            } catch (t: Throwable) {
                if (inspectGeneration.get() == gen) {
                    emitError(t)
                }
            } finally {
                val orphanStage = createdStageRoot.getAndSet(null)
                if (orphanStage != null) {
                    withContext(NonCancellable + ioDispatcher) {
                        deleteTreeQuietly(orphanStage.toPath())
                    }
                }
                if (inspectGeneration.get() == gen) {
                    _session.update { it.copy(isInspecting = false) }
                }
            }
        }
    }

    fun openRecentSavePath(rawPath: String) {
        val f = normalizeTrustedStoragePrefix(File(rawPath))
        scope.launch {
            val kind = withContext(ioDispatcher) {
                currentCoroutineContext().ensureActive()
                when {
                    !f.exists() -> 0
                    f.isDirectory -> 1
                    else -> 2
                }
            }
            when (kind) {
                0 -> {
                    if (
                        persistPreferencesSafely {
                            preferencesStore.removeRecentSavePath(rawPath)
                        }
                    ) {
                        emitSnackbar(str(R.string.save_err_generic))
                    }
                }
                1 -> openLocalSaveFolder(f)
                else -> openLocalSaveFile(f)
            }
        }
    }

    fun removeRecentSavePath(rawPath: String) {
        scope.launch {
            persistPreferencesSafely {
                preferencesStore.removeRecentSavePath(rawPath)
            }
        }
    }

    fun clearRecentSaves() {
        scope.launch {
            persistPreferencesSafely {
                preferencesStore.clearRecentSavePaths()
            }
        }
    }

    fun closeOpenSave() {
        clearManualTitleKey()
        inspectJob?.cancel()
        inspectJob = null
        inspectGeneration.incrementAndGet()
        replaceInspectionTempDir(null)
        _session.update {
            it.copy(
                isInspecting = false,
                openSave = null,
                sfoDraft = SaveSfoEditDraft(),
                selectedPayloadForExport = null,
            )
        }
    }

    /** Fecha o dado salvo atualmente inspecionado preservando integralmente a biblioteca na Aba 1. */
    fun closeSave() = closeOpenSave()

    // -------------------------------------------------------------------------
    // Biblioteca de Dados Salvos por Pasta (`SAVEDATA` local ou SAF / USB OTG)
    // -------------------------------------------------------------------------

    fun openSaveLibraryFolder(dir: File) {
        launchLocalSaveLibraryScan(dir = dir, persistPreference = true, preserveControls = false)
    }

    fun openSaveLibrarySafTree(treeUri: Uri) {
        launchSafSaveLibraryScan(
            treeUri = treeUri,
            safKey = treeUri.toString(),
            persistPreference = true,
            preserveControls = false,
        )
    }

    internal fun openSaveLibrarySafKeyForTest(safKey: String) {
        launchSafSaveLibraryScan(
            treeUri = null,
            safKey = safKey,
            persistPreference = true,
            preserveControls = false,
        )
    }

    fun refreshSaveLibrary() {
        val currentLib = _session.value.library
        when {
            currentLib.localRootDir != null ->
                launchLocalSaveLibraryScan(
                    dir = currentLib.localRootDir,
                    persistPreference = false,
                    preserveControls = true,
                )
            currentLib.safRootTreeUri != null || currentLib.safRootKey != null -> {
                val key = currentLib.safRootKey ?: currentLib.safRootTreeUri.toString()
                launchSafSaveLibraryScan(
                    treeUri = currentLib.safRootTreeUri,
                    safKey = key,
                    persistPreference = false,
                    preserveControls = true,
                )
            }
        }
    }

    /** Cancela imediatamente uma varredura ativa da biblioteca preservando a raiz anterior já confirmada. */
    fun cancelLibraryScan() {
        cancelJobWithSafHooks(libraryScanJob)
        libraryScanJob = null
        libraryScanGeneration.incrementAndGet()
        _session.update { state ->
            if (!state.library.isScanning) state
            else state.copy(library = state.library.copy(isScanning = false))
        }
    }

    fun clearSaveLibrary() {
        cancelJobWithSafHooks(libraryScanJob)
        libraryScanJob = null
        libraryScanGeneration.incrementAndGet()
        clearLibraryThumbnailCache()
        _session.update { it.copy(library = SaveLibraryStateUi()) }
        scope.launch {
            persistPreferencesSafely {
                preferencesStore.updatePreferences { it.copy(lastSaveLibraryUriOrPath = null) }
            }
        }
    }

    fun setLibrarySearchQuery(query: String) {
        val bounded = query.take(128)
        _session.update { it.copy(library = it.library.copy(searchQuery = bounded)) }
    }

    fun setLibraryFilter(filter: SaveLibraryFilter) {
        _session.update { it.copy(library = it.library.copy(filter = filter)) }
    }

    fun setLibrarySort(sort: SaveLibrarySort) {
        _session.update { it.copy(library = it.library.copy(sort = sort)) }
    }

    fun toggleLibrarySelection(
        itemId: String,
        expectedRootKey: String,
        expectedScanGeneration: Long,
    ) {
        _session.update { state ->
            val lib = state.library
            if (!lib.isLoaded ||
                lib.isScanning ||
                expectedRootKey.isEmpty() ||
                expectedScanGeneration <= 0L ||
                lib.sourceRootKey != expectedRootKey ||
                lib.committedScanGeneration != expectedScanGeneration
            ) {
                return@update state
            }
            val matchedItem = lib.items.firstOrNull { it.id == itemId } ?: return@update state
            if (matchedItem.sourceRootKey != expectedRootKey || matchedItem.scanGeneration != expectedScanGeneration) {
                return@update state
            }
            val updated = LinkedHashSet(lib.selectedIds)
            if (!updated.add(itemId)) updated.remove(itemId)
            state.copy(library = lib.copy(selectedIds = updated))
        }
    }

    fun selectVisibleLibraryItems() {
        _session.update { state ->
            if (!state.library.isLoaded || state.library.isScanning) return@update state
            val visibleIds = state.library.visibleItems().mapTo(LinkedHashSet()) { it.id }
            val merged = LinkedHashSet(state.library.selectedIds).apply { addAll(visibleIds) }
            state.copy(library = state.library.copy(selectedIds = merged))
        }
    }

    fun clearLibrarySelection() {
        _session.update { state ->
            if (state.library.isScanning) return@update state
            state.copy(library = state.library.copy(selectedIds = emptySet()))
        }
    }

    /** Abre um item da biblioteca no inspetor completo (para SAF copia em staging somente este save). */
    fun openLibrarySave(item: SaveLibraryItemUi) {
        val initialLib = try {
            requireMatchingCommittedLibraryRoot(item)
        } catch (t: Throwable) {
            emitError(t)
            return
        }
        val expectedRootKey = currentCommittedLibraryRootKey(initialLib) ?: return
        val expectedScanGen = initialLib.committedScanGeneration
        clearManualTitleKey()
        inspectJob?.cancel()
        val gen = inspectGeneration.incrementAndGet()
        _session.update { it.copy(isInspecting = true) }
        inspectJob = scope.launch {
            val createdStageRoot = AtomicReference<File?>(null)
            try {
                if (item.localDir != null) {
                    val (cleanDir, inspected) = withContext(ioDispatcher) {
                        currentCoroutineContext().ensureActive()
                        val activeLib = requireMatchingCommittedLibraryRoot(item)
                        if (currentCommittedLibraryRootKey(activeLib) != expectedRootKey ||
                            activeLib.committedScanGeneration != expectedScanGen
                        ) {
                            throw SaveKitException(SaveErrorCode.FILE_IDENTITY_MISMATCH)
                        }
                        val verifiedDir = resolveVerifiedLocalLibraryItemDir(activeLib, item)
                        verifiedDir to inspectDirectoryInternal(
                            dir = verifiedDir,
                            sourceLabel = displayPathForUi(verifiedDir),
                            isTempStaging = false,
                            originalSourceFolderName = validateOriginalSourceSegmentOrNull(verifiedDir.name),
                        )
                    }
                    if (inspectGeneration.get() == gen) {
                        requireMatchingCommittedLibraryRoot(item)
                        if (applyInspectedSave(inspected, ownedTempDir = null, expectedGeneration = gen)) {
                            persistPreferencesSafely {
                                preferencesStore.addRecentSavePath(cleanDir.absolutePath)
                            }
                        }
                    }
                } else {
                    val (stageRoot, inspected) = withContext(ioDispatcher) {
                        currentCoroutineContext().ensureActive()
                        val activeLib = requireMatchingCommittedLibraryRoot(item)
                        if (currentCommittedLibraryRootKey(activeLib) != expectedRootKey ||
                            activeLib.committedScanGeneration != expectedScanGen
                        ) {
                            throw SaveKitException(SaveErrorCode.FILE_IDENTITY_MISMATCH)
                        }
                        val (saveDoc, _) = resolveVerifiedSafLibraryItemDoc(activeLib, item)
                        val validatedOrigFolder = validateOriginalSourceSegmentOrNull(saveDoc.name ?: item.folderName)
                        val stageFolder = sanitizeFileStem(saveDoc.name ?: item.folderName)
                        val stageParent = Files.createTempDirectory(workStagingRoot("saf_open").toPath(), "saf_lib_").toFile()
                        createdStageRoot.set(stageParent)
                        var innerOk = false
                        try {
                            val stagedDir = File(stageParent, stageFolder).apply { mkdirs() }
                            val safSourceInv = computeSafDirectoryInventory(
                                safDir = saveDoc,
                                maxDepth = MAX_SAVE_TREE_DEPTH,
                                treeUri = activeLib.safRootTreeUri,
                            )
                            val safSourceDirs = collectSafDirectoryRelPaths(
                                safDir = saveDoc,
                                maxDepth = MAX_SAVE_TREE_DEPTH,
                                treeUri = activeLib.safRootTreeUri,
                            )
                            copyDocumentTreeToDirBounded(
                                tree = saveDoc,
                                destDir = stagedDir,
                                maxDepth = MAX_SAVE_TREE_DEPTH,
                                maxTotalBytes = 128L * 1024L * 1024L,
                                treeUri = activeLib.safRootTreeUri,
                            )
                            verifyExactSafInventory(safSourceInv, computeDirectoryInventory(stagedDir, maxDepth = MAX_SAVE_TREE_DEPTH))
                            if (safSourceDirs != collectDirectoryRelPathsOnDisk(stagedDir, maxDepth = MAX_SAVE_TREE_DEPTH)) {
                                throw SaveKitException(SaveErrorCode.INTEGRITY_FAILED)
                            }
                            val ui = inspectDirectoryInternal(
                                dir = stagedDir,
                                sourceLabel = item.folderName,
                                isTempStaging = true,
                                originalSourceFolderName = validatedOrigFolder,
                            )
                            innerOk = true
                            stageParent to ui
                        } finally {
                            if (!innerOk) {
                                createdStageRoot.compareAndSet(stageParent, null)
                                deleteTreeQuietly(stageParent.toPath())
                            }
                        }
                    }
                    if (inspectGeneration.get() == gen) {
                        requireMatchingCommittedLibraryRoot(item)
                        if (applyInspectedSave(inspected, ownedTempDir = stageRoot, expectedGeneration = gen)) {
                            createdStageRoot.set(null)
                        }
                    }
                }
            } catch (ce: CancellationException) {
                throw ce
            } catch (t: Throwable) {
                if (inspectGeneration.get() == gen) emitError(t)
            } finally {
                val orphanStage = createdStageRoot.getAndSet(null)
                if (orphanStage != null) {
                    withContext(NonCancellable + ioDispatcher) {
                        deleteTreeQuietly(orphanStage.toPath())
                    }
                }
                if (inspectGeneration.get() == gen) {
                    _session.update { it.copy(isInspecting = false) }
                }
            }
        }
    }

    /** Carrega miniatura `ICON0.PNG` sob demanda com cache LRU limitado (48 itens) e `inSampleSize` (<= 192px). */
    suspend fun loadLibraryThumbnail(item: SaveLibraryItemUi): Bitmap? {
        if (!item.hasIcon0) return null
        val cacheKey = "${item.sourceRootKey}:${item.id}:${item.modifiedEpochMs}"
        synchronized(libraryThumbLock) {
            val cached = libraryThumbnailCache[cacheKey]
            if (cached != null && !cached.isRecycled) return cached
        }
        val decoded = withContext(ioDispatcher) {
            currentCoroutineContext().ensureActive()
            val pngBytes = when {
                item.icon0LocalFile != null -> runCatchingCancellable {
                    readRegularFileBytesBounded(item.icon0LocalFile, MAX_LIBRARY_ICON_BYTES)
                }.getOrNull()
                item.safRelativeSegments.isNotEmpty() || item.icon0SafSegments.isNotEmpty() -> runCatchingCancellable {
                    val activeLib = _session.value.library
                    val committedKey = currentCommittedLibraryRootKey(activeLib)
                    if (item.sourceRootKey.isNotEmpty() && committedKey != item.sourceRootKey) {
                        return@runCatchingCancellable null
                    }
                    val (saveDoc, _) = resolveVerifiedSafLibraryItemDoc(activeLib, item)
                    val iconName = item.icon0SafSegments.lastOrNull() ?: ICON0_FILE_NAME
                    val iconDoc = findSafDirectChildStrictOrNull(
                        parent = saveDoc,
                        exactName = iconName,
                        treeUri = activeLib.safRootTreeUri,
                    )?.takeIf { it.isFile }
                    if (iconDoc != null) readSafDocBytesBounded(iconDoc, MAX_LIBRARY_ICON_BYTES) else null
                }.getOrNull()
                item.icon0SafUri != null -> runCatchingCancellable {
                    readContentUriBytesBounded(item.icon0SafUri, MAX_LIBRARY_ICON_BYTES)
                }.getOrNull()
                else -> null
            } ?: return@withContext null
            if (pngBytes.size < 33) return@withContext null
            pngThumbnailDecoder(pngBytes, MAX_LIBRARY_THUMBNAIL_PX)
        } ?: return null

        synchronized(libraryThumbLock) {
            libraryThumbnailCache[cacheKey] = decoded
        }
        return decoded
    }

    /** Ação em lote #1: Reassina todos os saves marcados na biblioteca para o perfil ativo. */
    fun batchResignSelectedLibrarySaves() {
        batchResignSelectedLibrarySaves(requireConfirmation = true)
    }

    fun batchResignSelectedLibrarySaves(requireConfirmation: Boolean) {
        val initialLib = _session.value.library
        if (!initialLib.isLoaded || initialLib.isScanning) return
        val expectedRootKey = currentCommittedLibraryRootKey(initialLib) ?: return
        val expectedScanGen = initialLib.committedScanGeneration
        if (expectedScanGen <= 0L) return
        val selectedItems = selectedLibraryItemsOrdered()
        if (selectedItems.isEmpty()) return
        try {
            for (item in selectedItems) {
                requireMatchingCommittedLibraryRoot(item)
            }
        } catch (t: Throwable) {
            emitError(t)
            return
        }
        if (saveVault.getActiveProfile() == null) {
            emitError(SaveKitException(SaveErrorCode.MISSING_KEY))
            return
        }
        if (selectedItems.any { it.hasPfd } && !saveVault.status().hasCorePfdKeys) {
            emitPfdKeysRequiredCta()
            return
        }
        val batchSessionGen = sessionGeneration.get()
        val unlock = _session.value.resignUnlockCopyLock
        val libLabel = initialLib.sourceDisplayLabel.ifBlank { "SAVEDATA" }
        val targetLabel = "${selectedItems.size} · $libLabel"
        val opLabel = str(R.string.save_backup_bulk_resign_cta)

        val execute: suspend () -> Unit = executeBlock@{
            if (sessionGeneration.get() != batchSessionGen) return@executeBlock
            val libBeforeRun = _session.value.library
            if (!libBeforeRun.isLoaded ||
                libBeforeRun.isScanning ||
                currentCommittedLibraryRootKey(libBeforeRun) != expectedRootKey ||
                libBeforeRun.committedScanGeneration != expectedScanGen
            ) {
                throw SaveKitException(SaveErrorCode.FILE_IDENTITY_MISMATCH)
            }
            for (item in selectedItems) {
                requireMatchingCommittedLibraryRoot(item)
            }
            val doneCount = try {
                runSaveTask(
                    title = opLabel,
                    detail = targetLabel,
                    stage = TaskStage.PACKING,
                    totalBytes = selectedItems.size.toLong(),
                ) { listener, cancel ->
                    val token = SaveCancellationToken { cancel.isCancelled }
                    val snapshot = saveVault.loadSnapshot() ?: throw SaveKitException(SaveErrorCode.MISSING_KEY)
                    var owner: SaveOwnerProfile? = null
                    var pfdKeys: PfdKeyMaterial? = null
                    try {
                        owner = buildActiveOwnerProfileFromSnapshot(snapshot)
                            ?: throw SaveKitException(SaveErrorCode.MISSING_KEY)
                        if (selectedItems.any { it.hasPfd }) {
                            pfdKeys = buildPfdKeyMaterialFromSnapshot(snapshot)
                        }
                        var processed = 0
                        for ((idx, item) in selectedItems.withIndex()) {
                            if (cancel.isCancelled) throw TaskCancelledException()
                            currentCoroutineContext().ensureActive()
                            val activeLib = requireMatchingCommittedLibraryRoot(item)
                            if (currentCommittedLibraryRootKey(activeLib) != expectedRootKey ||
                                activeLib.committedScanGeneration != expectedScanGen
                            ) {
                                throw SaveKitException(SaveErrorCode.FILE_IDENTITY_MISMATCH)
                            }
                            listener.onProgress(
                                dev.celldroid.core.service.TaskProgress(
                                    stage = TaskStage.PACKING,
                                    bytesProcessed = idx.toLong(),
                                    totalBytes = selectedItems.size.toLong().coerceAtLeast(1L),
                                    currentItem = item.folderName,
                                ),
                            )
                            mutateSingleLibraryItem(
                                item = item,
                                txKind = "LIB_BATCH_RESIGN",
                                cancel = token,
                                expectedRootKey = expectedRootKey,
                                expectedScanGeneration = expectedScanGen,
                                pfdKeysProvider = { pfdKeys },
                            ) { srcDir, stagingOut ->
                                val pfdFileNow = resolveCaseAwareSaveFile(
                                    dir = srcDir,
                                    preferredExactName = item.pfdFileName,
                                    canonicalName = SavePfdEngine.PFD_FILE_NAME,
                                )
                                if (pfdFileNow != null) {
                                    val keys = pfdKeys ?: buildPfdKeyMaterialFromSnapshot(snapshot).also { pfdKeys = it }
                                    SavePfdEngine.resignSave(
                                        sourceDir = srcDir,
                                        destDir = stagingOut,
                                        profile = owner,
                                        keys = keys,
                                        secureFileId16 = null,
                                        unlockCopyProtection = unlock,
                                        cancel = token,
                                    )
                                } else {
                                    if (item.hasPfd) {
                                        throw SaveKitException(SaveErrorCode.FILE_IDENTITY_MISMATCH)
                                    }
                                    copyDirectoryTreeVerified(srcDir, stagingOut)
                                    val sfoFile = resolveCaseAwareSaveFile(
                                        dir = stagingOut,
                                        preferredExactName = item.sfoFileName,
                                        canonicalName = SavePfdEngine.SFO_FILE_NAME,
                                    )
                                    if (sfoFile != null && sfoFile.isFile) {
                                        val doc = SaveSfoDocument.parse(readRegularFileBytesBounded(sfoFile, MAX_SFO_BYTES))
                                        doc.applyOwnerProfile(owner)
                                        if (unlock && doc.attribute != null) {
                                            doc.setCopyProtected(false)
                                        }
                                        writeBytesAtomically(sfoFile, doc.toBytes())
                                    }
                                }
                            }
                            processed++
                        }
                        listener.onProgress(
                            dev.celldroid.core.service.TaskProgress(
                                stage = TaskStage.PACKING,
                                bytesProcessed = processed.toLong(),
                                totalBytes = selectedItems.size.toLong().coerceAtLeast(1L),
                                currentItem = "",
                            ),
                        )
                        processed
                    } finally {
                        owner?.clear()
                        pfdKeys?.clear()
                        snapshot.clear()
                    }
                }
            } finally {
                refreshBackupsAndTransactions()
            }
            if (sessionGeneration.get() == batchSessionGen) {
                refreshSaveLibrarySuspend(expectedSessionGeneration = batchSessionGen)
                if (sessionGeneration.get() == batchSessionGen) {
                    emitSnackbar(str(R.string.save_msg_done, "$doneCount"))
                }
            }
        }

        if (requireConfirmation) {
            requestOverwriteConfirmation(
                targetLabel = targetLabel,
                operationLabel = opLabel,
                expectedLibraryRootKey = expectedRootKey,
                expectedLibraryScanGeneration = expectedScanGen,
                block = execute,
            )
        } else {
            runOperation { execute() }
        }
    }

    /** Ação em lote #2: Remove trava Copy-Protected nos saves marcados e re-assina `PARAM.PFD` quando presente. */
    fun batchUnlockCopyLockSelectedLibrarySaves() {
        batchUnlockCopyLockSelectedLibrarySaves(requireConfirmation = true)
    }

    fun batchUnlockCopyLockSelectedLibrarySaves(requireConfirmation: Boolean) {
        val initialLib = _session.value.library
        if (!initialLib.isLoaded || initialLib.isScanning) return
        val expectedRootKey = currentCommittedLibraryRootKey(initialLib) ?: return
        val expectedScanGen = initialLib.committedScanGeneration
        if (expectedScanGen <= 0L) return
        val selectedItems = selectedLibraryItemsOrdered()
        if (selectedItems.isEmpty()) return
        try {
            for (item in selectedItems) {
                requireMatchingCommittedLibraryRoot(item)
            }
        } catch (t: Throwable) {
            emitError(t)
            return
        }
        if (selectedItems.any { it.hasPfd } && !saveVault.status().hasCorePfdKeys) {
            emitPfdKeysRequiredCta()
            return
        }
        val batchSessionGen = sessionGeneration.get()
        val libLabel = initialLib.sourceDisplayLabel.ifBlank { "SAVEDATA" }
        val targetLabel = "${selectedItems.size} · $libLabel"
        val opLabel = str(R.string.save_pfd_unlock_cta)

        val execute: suspend () -> Unit = executeBlock@{
            if (sessionGeneration.get() != batchSessionGen) return@executeBlock
            val libBeforeRun = _session.value.library
            if (!libBeforeRun.isLoaded ||
                libBeforeRun.isScanning ||
                currentCommittedLibraryRootKey(libBeforeRun) != expectedRootKey ||
                libBeforeRun.committedScanGeneration != expectedScanGen
            ) {
                throw SaveKitException(SaveErrorCode.FILE_IDENTITY_MISMATCH)
            }
            for (item in selectedItems) {
                requireMatchingCommittedLibraryRoot(item)
            }
            val doneCount = try {
                runSaveTask(
                    title = opLabel,
                    detail = targetLabel,
                    stage = TaskStage.PACKING,
                    totalBytes = selectedItems.size.toLong(),
                ) { listener, cancel ->
                    val token = SaveCancellationToken { cancel.isCancelled }
                    val snapshot = if (selectedItems.any { it.hasPfd }) {
                        saveVault.loadSnapshot() ?: throw SaveKitException(SaveErrorCode.MISSING_KEY)
                    } else {
                        null
                    }
                    var pfdKeys: PfdKeyMaterial? = null
                    try {
                        if (snapshot != null) {
                            pfdKeys = buildPfdKeyMaterialFromSnapshot(snapshot)
                        }
                        var processed = 0
                        for ((idx, item) in selectedItems.withIndex()) {
                            if (cancel.isCancelled) throw TaskCancelledException()
                            currentCoroutineContext().ensureActive()
                            val activeLib = requireMatchingCommittedLibraryRoot(item)
                            if (currentCommittedLibraryRootKey(activeLib) != expectedRootKey ||
                                activeLib.committedScanGeneration != expectedScanGen
                            ) {
                                throw SaveKitException(SaveErrorCode.FILE_IDENTITY_MISMATCH)
                            }
                            listener.onProgress(
                                dev.celldroid.core.service.TaskProgress(
                                    stage = TaskStage.PACKING,
                                    bytesProcessed = idx.toLong(),
                                    totalBytes = selectedItems.size.toLong().coerceAtLeast(1L),
                                    currentItem = item.folderName,
                                ),
                            )
                            mutateSingleLibraryItem(
                                item = item,
                                txKind = "LIB_BATCH_UNLOCK_COPY",
                                cancel = token,
                                expectedRootKey = expectedRootKey,
                                expectedScanGeneration = expectedScanGen,
                                pfdKeysProvider = { pfdKeys },
                            ) { srcDir, stagingOut ->
                                val pfdFileNow = resolveCaseAwareSaveFile(
                                    dir = srcDir,
                                    preferredExactName = item.pfdFileName,
                                    canonicalName = SavePfdEngine.PFD_FILE_NAME,
                                )
                                if (pfdFileNow != null) {
                                    val keys = pfdKeys ?: run {
                                        val freshSnap = saveVault.loadSnapshot()
                                            ?: throw SaveKitException(SaveErrorCode.MISSING_KEY)
                                        try {
                                            buildPfdKeyMaterialFromSnapshot(freshSnap)
                                        } finally {
                                            freshSnap.clear()
                                        }
                                    }.also { pfdKeys = it }
                                    SavePfdEngine.unlockCopyProtection(
                                        sourceDir = srcDir,
                                        destDir = stagingOut,
                                        keys = keys,
                                        secureFileId16 = null,
                                        cancel = token,
                                    )
                                } else {
                                    if (item.hasPfd) {
                                        throw SaveKitException(SaveErrorCode.FILE_IDENTITY_MISMATCH)
                                    }
                                    copyDirectoryTreeVerified(srcDir, stagingOut)
                                    val sfoFile = resolveCaseAwareSaveFile(
                                        dir = stagingOut,
                                        preferredExactName = item.sfoFileName,
                                        canonicalName = SavePfdEngine.SFO_FILE_NAME,
                                    )
                                    if (sfoFile != null && sfoFile.isFile) {
                                        val doc = SaveSfoDocument.parse(readRegularFileBytesBounded(sfoFile, MAX_SFO_BYTES))
                                        if (doc.attribute != null) {
                                            doc.setCopyProtected(false)
                                        }
                                        writeBytesAtomically(sfoFile, doc.toBytes())
                                    }
                                }
                            }
                            processed++
                        }
                        listener.onProgress(
                            dev.celldroid.core.service.TaskProgress(
                                stage = TaskStage.PACKING,
                                bytesProcessed = processed.toLong(),
                                totalBytes = selectedItems.size.toLong().coerceAtLeast(1L),
                                currentItem = "",
                            ),
                        )
                        processed
                    } finally {
                        pfdKeys?.clear()
                        snapshot?.clear()
                    }
                }
            } finally {
                refreshBackupsAndTransactions()
            }
            if (sessionGeneration.get() == batchSessionGen) {
                refreshSaveLibrarySuspend(expectedSessionGeneration = batchSessionGen)
                if (sessionGeneration.get() == batchSessionGen) {
                    emitSnackbar(str(R.string.save_msg_done, "$doneCount"))
                }
            }
        }

        if (requireConfirmation) {
            requestOverwriteConfirmation(
                targetLabel = targetLabel,
                operationLabel = opLabel,
                expectedLibraryRootKey = expectedRootKey,
                expectedLibraryScanGeneration = expectedScanGen,
                block = execute,
            )
        } else {
            runOperation { execute() }
        }
    }

    /** Ação em lote #3: Verifica assinaturas criptográficas `PARAM.PFD` dos saves marcados. */
    fun batchVerifyPfdSelectedLibrarySaves() {
        val initialLib = _session.value.library
        if (!initialLib.isLoaded || initialLib.isScanning) return
        val originRootKey = currentCommittedLibraryRootKey(initialLib) ?: return
        val originScanGeneration = initialLib.committedScanGeneration
        if (originScanGeneration <= 0L) return
        val selectedItems = selectedLibraryItemsOrdered()
        if (selectedItems.isEmpty()) return
        if (selectedItems.any { it.hasPfd } && !saveVault.status().hasCorePfdKeys) {
            emitPfdKeysRequiredCta()
            return
        }
        val batchSessionGen = sessionGeneration.get()
        val libLabel = initialLib.sourceDisplayLabel.ifBlank { "SAVEDATA" }
        runOperation {
            val result = runSaveTask(
                title = str(R.string.save_pfd_verify_cta),
                detail = "${selectedItems.size} · $libLabel",
                stage = TaskStage.VERIFYING,
                totalBytes = selectedItems.size.toLong(),
            ) { listener, cancel ->
                val snapshot = if (selectedItems.any { it.hasPfd }) {
                    saveVault.loadSnapshot() ?: throw SaveKitException(SaveErrorCode.MISSING_KEY)
                } else {
                    null
                }
                var pfdKeys: PfdKeyMaterial? = null
                try {
                    if (snapshot != null) {
                        pfdKeys = buildPfdKeyMaterialFromSnapshot(snapshot)
                    }
                    var okCount = 0
                    var failCount = 0
                    var skippedNoPfd = 0
                    var incompleteCount = 0
                    val failedIds = LinkedHashSet<String>()
                    val incompleteIds = LinkedHashSet<String>()

                    for ((idx, item) in selectedItems.withIndex()) {
                        if (cancel.isCancelled) throw TaskCancelledException()
                        currentCoroutineContext().ensureActive()
                        val activeLib = requireMatchingCommittedLibraryRoot(item)
                        if (currentCommittedLibraryRootKey(activeLib) != originRootKey ||
                            activeLib.committedScanGeneration != originScanGeneration
                        ) {
                            throw SaveKitException(SaveErrorCode.FILE_IDENTITY_MISMATCH)
                        }
                        listener.onProgress(
                            dev.celldroid.core.service.TaskProgress(
                                stage = TaskStage.VERIFYING,
                                bytesProcessed = idx.toLong(),
                                totalBytes = selectedItems.size.toLong().coerceAtLeast(1L),
                                currentItem = item.folderName,
                            ),
                        )
                        if (!item.hasPfd) {
                            skippedNoPfd++
                            continue
                        }
                        val outcome = withStagedOrLocalLibraryItemDir(item) { saveDir ->
                            val pfdFile = resolveCaseAwareSaveFile(
                                dir = saveDir,
                                preferredExactName = item.pfdFileName,
                                canonicalName = SavePfdEngine.PFD_FILE_NAME,
                            ) ?: return@withStagedOrLocalLibraryItemDir BatchItemVerifyOutcome.FAILED
                            if (!pfdFile.isFile) return@withStagedOrLocalLibraryItemDir BatchItemVerifyOutcome.FAILED
                            val keys = pfdKeys ?: throw SaveKitException(SaveErrorCode.MISSING_KEY)
                            try {
                                val report = SavePfdEngine.verifyDirectory(
                                    saveDir = saveDir,
                                    keys = keys,
                                    secureFileId16 = null,
                                    requireProtectedFileKeys = false,
                                    savedataDirectory = item.savedataDirectory,
                                    titleId = item.titleId,
                                )
                                when {
                                    !report.isValid || report.suspectedUnlockSavedataMutation ->
                                        BatchItemVerifyOutcome.FAILED
                                    report.hasSkippedProtectedHashes || !report.isFullyVerified ->
                                        BatchItemVerifyOutcome.INCOMPLETE_MISSING_KEY
                                    else -> BatchItemVerifyOutcome.VERIFIED_OK
                                }
                            } catch (ce: CancellationException) {
                                throw ce
                            } catch (sk: SaveKitException) {
                                if (sk.code == SaveErrorCode.MISSING_KEY) {
                                    BatchItemVerifyOutcome.INCOMPLETE_MISSING_KEY
                                } else {
                                    BatchItemVerifyOutcome.FAILED
                                }
                            }
                        }
                        when (outcome) {
                            BatchItemVerifyOutcome.VERIFIED_OK -> okCount++
                            BatchItemVerifyOutcome.INCOMPLETE_MISSING_KEY -> {
                                incompleteCount++
                                incompleteIds += item.id
                            }
                            BatchItemVerifyOutcome.FAILED -> {
                                failCount++
                                failedIds += item.id
                            }
                        }
                    }
                    listener.onProgress(
                        dev.celldroid.core.service.TaskProgress(
                            stage = TaskStage.VERIFYING,
                            bytesProcessed = selectedItems.size.toLong(),
                            totalBytes = selectedItems.size.toLong().coerceAtLeast(1L),
                            currentItem = "",
                        ),
                    )
                    SaveLibraryBatchVerifyResult(
                        verifiedOkCount = okCount,
                        failedCount = failCount,
                        skippedNoPfdCount = skippedNoPfd,
                        incompleteMissingKeyCount = incompleteCount,
                        failedSaveIds = failedIds,
                        incompleteSaveIds = incompleteIds,
                    )
                } finally {
                    pfdKeys?.clear()
                    snapshot?.clear()
                }
            }
            if (sessionGeneration.get() != batchSessionGen) return@runOperation
            var published = false
            _session.update { state ->
                if (sessionGeneration.get() != batchSessionGen) return@update state
                val lib = state.library
                val matchesOrigin = lib.isLoaded &&
                    !lib.isScanning &&
                    currentCommittedLibraryRootKey(lib) == originRootKey &&
                    lib.committedScanGeneration == originScanGeneration
                if (matchesOrigin) {
                    published = true
                    state.copy(library = lib.copy(lastBatchVerifyResult = result))
                } else {
                    state
                }
            }
            if (published) {
                emitSnackbar(
                    str(
                        R.string.save_lib_verify_summary,
                        result.verifiedOkCount,
                        result.failedCount,
                        result.incompleteOrSkippedCount,
                    ),
                    suggestOpenKeys = result.incompleteMissingKeyCount > 0,
                )
            }
        }
    }

    /** Ação em lote #4: Cria backups `.zip` verificados (SHA-256) apenas dos saves marcados na biblioteca. */
    fun batchBackupZipSelectedLibrarySaves() {
        val initialLib = _session.value.library
        if (!initialLib.isLoaded || initialLib.isScanning) return
        val expectedRootKey = currentCommittedLibraryRootKey(initialLib) ?: return
        val expectedScanGen = initialLib.committedScanGeneration
        if (expectedScanGen <= 0L) return
        val selectedItems = selectedLibraryItemsOrdered()
        if (selectedItems.isEmpty()) return
        val libLabel = initialLib.sourceDisplayLabel.ifBlank { "SAVEDATA" }
        runOperation {
            val (doneCount, lastZip) = runSaveTask(
                title = str(R.string.save_backup_bulk_zip_cta),
                detail = "${selectedItems.size} · $libLabel",
                stage = TaskStage.PACKING,
                totalBytes = selectedItems.size.toLong(),
            ) { listener, cancel ->
                val token = SaveCancellationToken { cancel.isCancelled }
                val backupsDir = defaultSubdir(SaveToolsSubdir.BACKUPS)
                var count = 0
                var latestZip: File? = null

                for ((idx, item) in selectedItems.withIndex()) {
                    if (cancel.isCancelled) throw TaskCancelledException()
                    currentCoroutineContext().ensureActive()
                    val activeLib = requireMatchingCommittedLibraryRoot(item)
                    if (currentCommittedLibraryRootKey(activeLib) != expectedRootKey ||
                        activeLib.committedScanGeneration != expectedScanGen
                    ) {
                        throw SaveKitException(SaveErrorCode.FILE_IDENTITY_MISMATCH)
                    }
                    listener.onProgress(
                        dev.celldroid.core.service.TaskProgress(
                            stage = TaskStage.PACKING,
                            bytesProcessed = idx.toLong(),
                            totalBytes = selectedItems.size.toLong().coerceAtLeast(1L),
                            currentItem = item.folderName,
                        ),
                    )
                    val outZip = withStagedOrLocalLibraryItemDir(item) { saveDir ->
                        val destZip = allocateUniqueFile(
                            parent = backupsDir,
                            stem = "Lib_${sanitizeFileStem(item.folderName)}_${timestampCompact()}",
                            ext = ".zip",
                        )
                        SaveZipBackupEngine.createBackupZip(
                            sourceDir = saveDir,
                            zipFile = destZip,
                            metadata = SaveBackupMetadata(
                                platform = item.platform,
                                titleId = item.titleId.ifBlank { extractTitlePrefix(item.folderName) },
                                slotName = item.folderName,
                            ),
                            cancel = token,
                        )
                        SaveZipBackupEngine.verifyBackupZip(destZip, cancel = token)
                        destZip
                    }
                    latestZip = outZip
                    count++
                }
                listener.onProgress(
                    dev.celldroid.core.service.TaskProgress(
                        stage = TaskStage.PACKING,
                        bytesProcessed = count.toLong(),
                        totalBytes = selectedItems.size.toLong().coerceAtLeast(1L),
                        currentItem = "",
                    ),
                )
                count to latestZip
            }
            refreshBackupsAndTransactions()
            if (lastZip != null) {
                _session.update { it.copy(lastOutputFile = lastZip) }
            }
            emitSnackbar(str(R.string.save_msg_done, "$doneCount .zip"))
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
                    pfdKeys = buildPfdKeyMaterialFromSnapshot(snapshot)
                    srcKey = decodeManualTitleKeyOrNull()
                        ?: pfdKeys.resolveSecureFileId(
                            dirName = dir.name,
                            savedataDirectory = current.sfoSummary?.savedataDirectory,
                        )
                    dstKey = pfdKeys.resolveSecureFileId(
                        dirName = cleanTargetName,
                        savedataDirectory = cleanTargetName,
                    ) ?: srcKey?.copyOf()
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
                var snapshot: SaveVaultSnapshot? = null
                var activeFuse: ByteArray? = null
                var targetFuse16: ByteArray? = null
                var bundle: ByteArray? = null
                var sourceKeys: PortableCryptoKeys? = null
                var targetKeys: PortableCryptoKeys? = null
                var gameKey16: ByteArray? = null
                try {
                    val loadedSnapshot = saveVault.loadSnapshot()
                        ?: throw SaveKitException(SaveErrorCode.MISSING_KEY)
                    snapshot = loadedSnapshot
                    val active = resolveStrictActiveProfile(loadedSnapshot)
                    activeFuse = active?.fuseIdBytesOrNull()
                        ?: throw SaveKitException(SaveErrorCode.MISSING_KEY)
                    targetFuse16 = when (activeFuse.size) {
                        16 -> activeFuse.copyOf()
                        8 -> ByteArray(16).also { activeFuse.copyInto(it, 0, 0, 8) }
                        else -> throw SaveKitException(SaveErrorCode.INVALID_INPUT)
                    }
                    bundle = loadedSnapshot.formatKey(SaveKeySlot.PORTABLE_KIRK_BUNDLE)
                        ?: throw SaveKitException(SaveErrorCode.MISSING_KEY)
                    val parsedSource = PortableCryptoKeys.fromKirkBundle(bundle, fuseId16 = null)
                    sourceKeys = try {
                        parsedSource.withoutKirk5FuseKey()
                    } finally {
                        parsedSource.clear()
                    }
                    targetKeys = PortableCryptoKeys.fromKirkBundle(bundle, fuseId16 = targetFuse16)
                    gameKey16 = decodeManualTitleKeyOrNull() ?: loadedSnapshot.portableGameKey(srcDir.name)

                    PsvVmpVmeAndPortableEngine.decryptPortableData(
                        sourceDir = srcDir,
                        destDir = tempDec,
                        keys = sourceKeys,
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
                        keys = targetKeys,
                        gameKey16 = gameKey16,
                        protectedFileNames = protectedFiles,
                    )
                } finally {
                    gameKey16?.fill(0)
                    sourceKeys?.clear()
                    targetKeys?.clear()
                    targetFuse16?.fill(0)
                    activeFuse?.fill(0)
                    bundle?.fill(0)
                    snapshot?.clear()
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
        val capturedSessionGen = sessionGeneration.get()
        runOperation {
            if (sessionGeneration.get() != capturedSessionGen) return@runOperation
            val downloadedDir = try {
                runSaveTask(
                    title = str(R.string.save_remote_download_open_cta),
                    detail = entry.folderName,
                    stage = TaskStage.UNPACKING,
                    requiresConsoleSession = true,
                ) { _, cancel ->
                    val cfg = buildFtpConfig(activeConsole)
                    val destParent = allocateUniqueDir(
                        defaultSubdir(SaveToolsSubdir.EXPORTED),
                        "FTP_${entry.userId8}_${timestampCompact()}",
                    )
                    val destSaveDir = File(destParent, sanitizeFileStem(entry.folderName))
                    val entryBudget = AtomicInteger(MAX_SAVE_TREE_ENTRIES)
                    var completed = false
                    try {
                        downloadRemoteSaveDirectoryRecursive(
                            cfg = cfg,
                            remoteDirPath = entry.remotePath,
                            localDestDir = destSaveDir,
                            cancel = SaveCancellationToken { cancel.isCancelled },
                            entryBudget = entryBudget,
                        )
                        completed = true
                    } finally {
                        if (!completed) {
                            deleteTreeQuietly(destParent.toPath())
                        }
                    }
                    destSaveDir
                }
            } catch (ce: CancellationException) {
                throw ce
            } catch (t: Throwable) {
                if (sessionGeneration.get() != capturedSessionGen) return@runOperation
                throw t
            }
            if (sessionGeneration.get() != capturedSessionGen) return@runOperation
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
            val label = runSaveTask(
                title = str(R.string.save_remote_capture_profile_cta),
                detail = activeConsole.host,
                stage = TaskStage.UNPACKING,
                requiresConsoleSession = true,
            ) { _, _ ->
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

    /**
     * Seção 5.11: Lista os usuários locais em `/dev_hdd0/home/<8 dígitos>` via FTP somente leitura
     * para importação direta de perfis e `act.dat` na tela de Chaves.
     */
    suspend fun fetchRemoteUsersForKeys(console: ConsoleProfile): Result<List<ConsoleRemoteUser>> =
        runCatchingCancellable {
            val cleanHost = ConsoleWebmanClient.sanitizeHost(console.host)
            if (cleanHost.isEmpty()) {
                throw ConsoleFtpException(FtpErrorCode.INVALID_TARGET)
            }
            val users = withContext(ioDispatcher) {
                ftpClient.listConsoleUsers(buildFtpConfig(console))
            }
            _session.update { state ->
                val sel = state.selectedRemoteUserId8
                    ?.takeIf { id -> users.any { it.userId8 == id } }
                    ?: users.firstOrNull()?.userId8
                state.copy(remoteUsers = users, selectedRemoteUserId8 = sel)
            }
            users
        }

    /**
     * Seção 5.11: Importa um ou múltiplos perfis diretamente do Console via HTTP (`IDPS`/`PSID`) e
     * leitura opt-in única de `xRegistry.sys`, com importação opcional combinada de `exdata/act.dat`
     * sem descartar os perfis já importados caso o `act.dat` esteja ausente ou acima do limite.
     */
    suspend fun importProfilesAndOptionalActDatFromPs3(
        console: ConsoleProfile,
        selectedUsers: List<ConsoleRemoteUser>,
        readXRegistryAccountId: Boolean,
        alsoImportActDatForUserId: String?,
        setFirstActive: Boolean = true,
    ): Result<Ps3DirectImportResult> = runCatchingCancellable {
        val cleanHost = ConsoleWebmanClient.sanitizeHost(console.host)
        if (cleanHost.isEmpty()) {
            throw ConsoleFtpException(FtpErrorCode.INVALID_TARGET)
        }
        val cleanUsers = selectedUsers
            .map { user -> ConsoleFtpClient.validateUserId8(user.userId8) to user }
            .distinctBy { it.first }
        val cleanActUserId = alsoImportActDatForUserId
            ?.trim()
            ?.takeIf { it.isNotEmpty() }
            ?.let(ConsoleFtpClient::validateUserId8)

        if (cleanUsers.isEmpty() && cleanActUserId == null) {
            throw SaveKitException(SaveErrorCode.INVALID_INPUT)
        }

        withContext(ioDispatcher) {
            var xRegBytes: ByteArray? = null
            var actBytes: ByteArray? = null
            try {
                val preparedProfiles = ArrayList<SavedConsoleProfile>(cleanUsers.size)
                if (cleanUsers.isNotEmpty()) {
                    currentCoroutineContext().ensureActive()
                    val (idpsHex, psidHex) = fetchConsoleIdpsAndPsidHttp(console)
                    val accountIdsByUser = HashMap<String, String?>(cleanUsers.size)
                    if (readXRegistryAccountId) {
                        xRegBytes = try {
                            ftpClient.downloadXRegistrySys(buildFtpConfig(console))
                        } catch (ce: CancellationException) {
                            throw ce
                        } catch (_: Exception) {
                            null
                        }
                        val loadedXReg = xRegBytes
                        if (loadedXReg != null) {
                            for ((uid, _) in cleanUsers) {
                                currentCoroutineContext().ensureActive()
                                accountIdsByUser[uid] = parseAccountIdFromXRegistry(loadedXReg, uid)
                            }
                            loadedXReg.fill(0)
                            xRegBytes = null
                        }
                    }

                    if (idpsHex == null && psidHex == null && accountIdsByUser.values.all { it == null }) {
                        throw SaveKitException(SaveErrorCode.IO_ERROR)
                    }

                    val existingIds = saveVault.status().profiles.mapTo(HashSet()) { it.id }
                    val consoleNameBase = console.name.trim().ifEmpty { "Console" }
                    for ((uid, remoteUser) in cleanUsers) {
                        currentCoroutineContext().ensureActive()
                        val profileId = deterministicRemoteProfileId(console.id, uid)
                        val existing = saveVault.getProfile(profileId)
                        val resolvedLabel = remoteUser.localUsername.trim()
                            .takeIf { it.isNotEmpty() && it != uid }
                            ?: existing?.label?.takeIf { it.isNotBlank() }
                            ?: "$consoleNameBase ($uid)"
                        val sanitizedProfile = SavedConsoleProfile(
                            id = profileId,
                            label = resolvedLabel,
                            userId8 = uid,
                            accountIdHex16 = accountIdsByUser[uid] ?: existing?.accountIdHex16,
                            psidHex32 = psidHex ?: existing?.psidHex32,
                            idpsHex32 = idpsHex ?: existing?.idpsHex32,
                            fuseIdHex = existing?.fuseIdHex,
                            sourceLabel = cleanHost,
                        ).sanitized()
                        existingIds += sanitizedProfile.id
                        if (existingIds.size > SaveProfileVault.MAX_PROFILES) {
                            throw SaveVaultException(
                                SaveVaultErrorKind.INPUT_TOO_LARGE,
                                "Limite máximo de perfis excedido.",
                            )
                        }
                        preparedProfiles += sanitizedProfile
                    }
                }

                var actDatImported = false
                var actDatMissing = false
                var actDatTooLarge = false
                if (cleanActUserId != null) {
                    try {
                        currentCoroutineContext().ensureActive()
                        val downloaded = ftpClient.downloadUserActDat(
                            config = buildFtpConfig(console),
                            userId8 = cleanActUserId,
                            maxBytes = ConsoleFtpClient.DEFAULT_MAX_ACT_DAT_BYTES,
                        )
                        if (downloaded.size > ConsoleFtpClient.DEFAULT_MAX_ACT_DAT_BYTES.toInt()) {
                            downloaded.fill(0)
                            actDatTooLarge = true
                        } else if (downloaded.isEmpty()) {
                            downloaded.fill(0)
                            throw SaveVaultException(SaveVaultErrorKind.INVALID_ACT_DAT, "Arquivo act.dat vazio.")
                        } else {
                            actBytes = downloaded
                        }
                    } catch (ce: CancellationException) {
                        throw ce
                    } catch (ftpErr: ConsoleFtpException) {
                        when {
                            ftpErr.code == FtpErrorCode.SOURCE_UNAVAILABLE || ftpErr.replyCode == 550 -> {
                                actDatMissing = true
                            }
                            ftpErr.code == FtpErrorCode.TOO_LARGE -> {
                                actDatTooLarge = true
                            }
                            else -> throw ftpErr
                        }
                    }
                }

                // Commit atômico único no cofre somente após sucesso de todas as leituras e validações de rede.
                currentCoroutineContext().ensureActive()
                val hadPriorActiveProfile = saveVault.getActiveProfile() != null
                val allowSwitchActive = setFirstActive &&
                    (!hadPriorActiveProfile || (!actDatMissing && !actDatTooLarge))
                val targetActivateId = if (allowSwitchActive) preparedProfiles.firstOrNull()?.id else null

                val verifiedActBytes = actBytes
                saveVault.commitRemoteProfilesAndOptionalActDat(
                    profiles = preparedProfiles,
                    actDatBytes = verifiedActBytes,
                    activateProfileId = targetActivateId,
                )
                if (verifiedActBytes != null) {
                    actDatImported = true
                }

                Ps3DirectImportResult(
                    profilesImported = preparedProfiles.size,
                    actDatImported = actDatImported,
                    actDatMissing = actDatMissing,
                    actDatTooLarge = actDatTooLarge,
                )
            } finally {
                xRegBytes?.fill(0)
                actBytes?.fill(0)
            }
        }
    }

    /**
     * Seção 5.11: Importa `exdata/act.dat` somente leitura do usuário selecionado e salva no cofre,
     * preservando `ConsoleFtpException.code` no [Result] em caso de erro para a camada de UI.
     */
    suspend fun importActDatFromPs3(
        console: ConsoleProfile,
        userId8: String,
    ): Result<Int> = runCatchingCancellable {
        val cleanHost = ConsoleWebmanClient.sanitizeHost(console.host)
        if (cleanHost.isEmpty()) {
            throw ConsoleFtpException(FtpErrorCode.INVALID_TARGET)
        }
        val cleanUserId = ConsoleFtpClient.validateUserId8(userId8)
        withContext(ioDispatcher) {
            var actBytes: ByteArray? = null
            try {
                currentCoroutineContext().ensureActive()
                actBytes = ftpClient.downloadUserActDat(
                    config = buildFtpConfig(console),
                    userId8 = cleanUserId,
                    maxBytes = ConsoleFtpClient.DEFAULT_MAX_ACT_DAT_BYTES,
                )
                currentCoroutineContext().ensureActive()
                saveVault.saveActDat(actBytes)
                actBytes.size
            } finally {
                actBytes?.fill(0)
            }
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
        exportOpenSaveToUsbSafInternal(usbRootTreeUri = usbRootTreeUri, usbRootKey = usbRootTreeUri.toString())
    }

    internal fun exportOpenSaveToUsbSafKeyForTest(safKey: String) {
        exportOpenSaveToUsbSafInternal(usbRootTreeUri = null, usbRootKey = safKey.trim())
    }

    private fun exportOpenSaveToUsbSafInternal(usbRootTreeUri: Uri?, usbRootKey: String) {
        val current = _session.value.openSave ?: return
        runOperation {
            val plan = withContext(ioDispatcher) {
                val rootTree = resolveSafTree(usbRootTreeUri, usbRootKey)
                    ?: throw SaveKitException(SaveErrorCode.IO_ERROR)
                _session.update { it.copy(safUsbTreeUri = usbRootTreeUri) }
                prepareUsbSafExportPlan(current, usbRootKey, rootTree)
            }
            if (!plan.hasCollision) {
                val exportedFiles = withContext(ioDispatcher) {
                    currentCoroutineContext().ensureActive()
                    val rootTree = resolveSafTree(usbRootTreeUri, usbRootKey)
                        ?: throw SaveKitException(SaveErrorCode.IO_ERROR)
                    executeUsbSafExportPlan(current, usbRootKey, rootTree, plan, backupExistingFirst = false)
                }
                emitSnackbar(str(R.string.save_msg_usb_exported, exportedFiles))
            } else {
                requestOverwriteConfirmation(
                    targetLabel = plan.displayPath,
                    operationLabel = str(R.string.save_backup_usb_export_cta),
                    usbExportTargetIdentity = plan.exactTargetIdentity,
                ) {
                    val exportedFiles = withContext(ioDispatcher) {
                        currentCoroutineContext().ensureActive()
                        val liveOpenSave = _session.value.openSave ?: throw SaveKitException(SaveErrorCode.FILE_IDENTITY_MISMATCH)
                        if (liveOpenSave.workingDir?.let(::normalizeTrustedStoragePrefix)?.path != plan.expectedSourceDirPath ||
                            liveOpenSave.sourceFile?.let(::normalizeTrustedStoragePrefix)?.path != plan.expectedSourceFilePath
                        ) {
                            throw SaveKitException(SaveErrorCode.FILE_IDENTITY_MISMATCH)
                        }
                        val rootTree = resolveSafTree(usbRootTreeUri, usbRootKey)
                            ?: throw SaveKitException(SaveErrorCode.IO_ERROR)
                        executeUsbSafExportPlan(liveOpenSave, usbRootKey, rootTree, plan, backupExistingFirst = true)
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
                requiresConsoleSession = true,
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
                    val tempPull = File(tempPullRoot.toFile(), sanitizeFileStem(entry.folderName))
                    val token = SaveCancellationToken { cancel.isCancelled }
                    val entryBudget = AtomicInteger(MAX_SAVE_TREE_ENTRIES)
                    try {
                        downloadRemoteSaveDirectoryRecursive(
                            cfg = cfg,
                            remoteDirPath = entry.remotePath,
                            localDestDir = tempPull,
                            cancel = token,
                            entryBudget = entryBudget,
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
            runSaveTask(
                title = str(R.string.save_backup_ftp_restore_cta),
                detail = remoteTargetDir,
                stage = TaskStage.PREPARING,
                requiresConsoleSession = true,
            ) { _, _ ->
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
                        requiresConsoleSession = true,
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
                            val priorStage = File(priorRoot.toFile(), folderName)
                            val entryBudget = AtomicInteger(MAX_SAVE_TREE_ENTRIES)
                            try {
                                downloadRemoteSaveDirectoryRecursive(
                                    cfg = cfg,
                                    remoteDirPath = remoteTargetDir,
                                    localDestDir = priorStage,
                                    cancel = token,
                                    entryBudget = entryBudget,
                                )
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
            persistPreferencesSafely {
                preferencesStore.addRecentSavePath(cleanFile.absolutePath)
            }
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
            persistPreferencesSafely {
                preferencesStore.addRecentSavePath(cleanFile.absolutePath)
            }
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
                withSymmetricSlots(SaveKeySlot.PSV_KEY_16, SaveKeySlot.PSV_IV_16) { k, iv ->
                    val signed = PsvVmpVmeAndPortableEngine.signPs1Psv(
                        mcsBytes = mcsBytes,
                        key16 = k,
                        iv16 = iv,
                        deterministicHeaderSalt20 = null,
                    )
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
                withSymmetricSlots(SaveKeySlot.PSV_PS2_KEY_16, SaveKeySlot.PSV_IV_16) { k, iv ->
                    val signed = PsvVmpVmeAndPortableEngine.signPs2Psv(
                        psuBytes = psuBytes,
                        ps2Key16 = k,
                        iv16 = iv,
                        deterministicHeaderSalt20 = null,
                    )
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
                withSymmetricSlots(SaveKeySlot.VMP_KEY_16, SaveKeySlot.VMP_IV_16) { k, iv ->
                    val cleanMcr = if (raw.size == Classic1CardEngine.GME_TOTAL_BYTES) {
                        Classic1CardEngine.convertGmeToMcr(raw)
                    } else {
                        raw
                    }
                    val signed = PsvVmpVmeAndPortableEngine.createAndSignVmp(
                        mcrBytes = cleanMcr,
                        key16 = k,
                        iv16 = iv,
                        deterministicHeaderSalt20 = null,
                    )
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
            val vmcs = runSaveTask(
                title = str(R.string.save_cont_vmc_list_cta),
                detail = activeConsole.host,
                stage = TaskStage.PREPARING,
                requiresConsoleSession = true,
            ) { _, _ ->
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
                requiresConsoleSession = true,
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
            runSaveTask(
                title = str(R.string.save_cont_vmc_upload_cta),
                detail = cleanRemoteName,
                stage = TaskStage.PREPARING,
                requiresConsoleSession = true,
            ) { _, _ ->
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
                    requiresConsoleSession = true,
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
        val initialPfdFile = if (parentDir != null) {
            try {
                SavePfdEngine.findDirectRegularFileCaseAware(parentDir, SavePfdEngine.PFD_FILE_NAME).also {
                    SavePfdEngine.findDirectRegularFileCaseAware(parentDir, SavePfdEngine.SFO_FILE_NAME)
                    SavePfdEngine.findDirectRegularFileCaseAware(parentDir, targetFile.name)
                }
            } catch (t: Throwable) {
                emitError(t)
                return
            }
        } else {
            null
        }
        if (parentDir != null && initialPfdFile != null) {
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
                    val pfdInParent = if (parentDir != null) {
                        SavePfdEngine.findDirectRegularFileCaseAware(parentDir, SavePfdEngine.PFD_FILE_NAME)
                    } else {
                        null
                    }
                    val sfoInParent = if (parentDir != null) {
                        SavePfdEngine.findDirectRegularFileCaseAware(parentDir, SavePfdEngine.SFO_FILE_NAME)
                    } else {
                        null
                    }
                    if (parentDir != null) {
                        SavePfdEngine.findDirectRegularFileCaseAware(parentDir, targetFile.name)
                    }
                    if (parentDir != null && pfdInParent != null) {
                        val isTemp = _session.value.openSave?.isTemporaryStaging == true &&
                            _session.value.openSave?.workingDir?.absolutePath == parentDir.absolutePath
                        mutateSaveDirectoryTransactionally(
                            targetDir = parentDir,
                            txKind = "HEX_SAVE_INPLACE",
                            isTempStaging = isTemp,
                        ) { srcDir, stagingOut ->
                            val srcPfdFile = SavePfdEngine.findDirectRegularFileCaseAware(srcDir, SavePfdEngine.PFD_FILE_NAME)
                                ?: throw SaveKitException(SaveErrorCode.FILE_IDENTITY_MISMATCH)
                            SavePfdEngine.findDirectRegularFileCaseAware(srcDir, SavePfdEngine.SFO_FILE_NAME)
                            val srcTargetFile = SavePfdEngine.findDirectRegularFileCaseAware(srcDir, targetFile.name)
                                ?: throw SaveKitException(SaveErrorCode.FILE_IDENTITY_MISMATCH)
                            val pfdInfo = SavePfdEngine.inspect(
                                readRegularFileBytesBounded(
                                    srcPfdFile,
                                    SavePfdEngine.PFD_FILE_BYTES.toLong(),
                                ),
                            )
                            val protectedNames = pfdInfo.activeEntries
                                .filter { it.isProtected }
                                .mapTo(LinkedHashSet()) { it.fileName }
                            val isProtected = protectedNames.any { it.equals(srcTargetFile.name, ignoreCase = true) }
                            val needsDiscHash = !isProtected &&
                                !srcTargetFile.name.equals(SavePfdEngine.SFO_FILE_NAME, ignoreCase = true)
                            ensurePfdCapabilitiesOrThrow(srcDir, requireDiscHash = needsDiscHash)
                            val workSub = File(tempRoot.toFile(), srcDir.name)
                            copyDirectoryTreeVerified(srcDir, workSub)
                            replaceSingleFileInStaging(tempOut, SavePathSafety.resolve(workSub, srcTargetFile.name))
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
                        if (parentDir != null && sfoInParent != null) {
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
        val capturedSessionGen = sessionGeneration.get()
        runOperation {
            if (sessionGeneration.get() != capturedSessionGen) return@runOperation
            val pendingStageRoot = AtomicReference<Path?>(null)
            try {
                val (payloadFile, activeStageRoot) = try {
                    runSaveTask(
                        title = if (isSnapshotB) str(R.string.save_sub_scan_ftp_b) else str(R.string.save_sub_scan_ftp_a),
                        detail = entry.folderName,
                        stage = TaskStage.UNPACKING,
                        requiresConsoleSession = true,
                    ) { _, cancel ->
                        val token = SaveCancellationToken { cancel.isCancelled }
                        val cfg = buildFtpConfig(activeConsole)
                        val pullRoot = Files.createTempDirectory(
                            workStagingRoot("ftp_snap_${if (isSnapshotB) "B" else "A"}").toPath(),
                            "snap_",
                        )
                        var activeRoot: Path = pullRoot
                        var decRoot: Path? = null
                        var taskSucceeded = false
                        try {
                            val pullDir = File(pullRoot.toFile(), sanitizeFileStem(entry.folderName))
                            val entryBudget = AtomicInteger(MAX_SAVE_TREE_ENTRIES)
                            downloadRemoteSaveDirectoryRecursive(
                                cfg = cfg,
                                remoteDirPath = entry.remotePath,
                                localDestDir = pullDir,
                                cancel = token,
                                entryBudget = entryBudget,
                            )
                            token.check()
                            currentCoroutineContext().ensureActive()

                            // Se houver PARAM.PFD e chaves carregadas, descriptografa para escanear valores em claro!
                            val scanDir = if (File(pullDir, SavePfdEngine.PFD_FILE_NAME).isFile && vaultStatus.value.hasCorePfdKeys) {
                                val createdDecRoot = Files.createTempDirectory(workStagingRoot("ftp_snap_dec").toPath(), "dec_")
                                decRoot = createdDecRoot
                                val decDir = File(createdDecRoot.toFile(), pullDir.name)
                                val ok = runCatchingCancellable {
                                    withPfdKeys { keys, manualKey16 ->
                                        SavePfdEngine.decryptProtectedFiles(pullDir, decDir, keys, manualKey16, cancel = token)
                                    }
                                }.isSuccess
                                token.check()
                                currentCoroutineContext().ensureActive()
                                if (ok) {
                                    activeRoot = createdDecRoot
                                    decRoot = null
                                    deleteTreeQuietly(pullRoot)
                                    decDir
                                } else {
                                    decRoot = null
                                    deleteTreeQuietly(createdDecRoot)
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
                            token.check()
                            currentCoroutineContext().ensureActive()
                            pendingStageRoot.set(activeRoot)
                            taskSucceeded = true
                            candidate to activeRoot
                        } finally {
                            if (!taskSucceeded) {
                                deleteTreeQuietly(decRoot)
                                deleteTreeQuietly(activeRoot)
                                deleteTreeQuietly(pullRoot)
                            }
                        }
                    }
                } catch (ce: CancellationException) {
                    throw ce
                } catch (t: Throwable) {
                    if (sessionGeneration.get() != capturedSessionGen) return@runOperation
                    throw t
                }
                if (sessionGeneration.get() != capturedSessionGen) {
                    withContext(NonCancellable + ioDispatcher) {
                        deleteTreeQuietly(pendingStageRoot.getAndSet(null) ?: activeStageRoot)
                    }
                    return@runOperation
                }
                if (!isSnapshotB) {
                    resetValueScannerSessionOnly()
                }
                var committedToSession = false
                _session.update { state ->
                    if (sessionGeneration.get() != capturedSessionGen) {
                        committedToSession = false
                        state
                    } else {
                        committedToSession = true
                        val sc = state.scannerState
                        val updated = if (isSnapshotB) {
                            sc.copy(
                                fileB = payloadFile,
                                remoteCaptureTargetEntry = entry,
                                remoteCapturePayloadName = payloadFile.name,
                            )
                        } else {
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
                }
                if (!committedToSession) {
                    withContext(NonCancellable + ioDispatcher) {
                        deleteTreeQuietly(pendingStageRoot.getAndSet(null) ?: activeStageRoot)
                    }
                    return@runOperation
                }
                pendingStageRoot.set(null)
                emitSnackbar(str(R.string.save_msg_done, payloadFile.name))
            } finally {
                val leakedRoot = pendingStageRoot.getAndSet(null)
                if (leakedRoot != null) {
                    withContext(NonCancellable + ioDispatcher) {
                        deleteTreeQuietly(leakedRoot)
                    }
                }
            }
        }
    }

    // =========================================================================
    // Helpers Internos de Inspeção, Cofre, Auto-Backup, HTTP e SAF
    // =========================================================================

    private fun inspectDirectoryInternal(
        dir: File,
        sourceLabel: String,
        isTempStaging: Boolean,
        originalSourceFolderName: String? = validateOriginalSourceSegmentOrNull(dir.name),
    ): OpenSaveInspectionUi {
        val sfoFile = resolveCaseAwareSaveFile(dir, null, SavePfdEngine.SFO_FILE_NAME)
        val pfdFile = resolveCaseAwareSaveFile(dir, null, SavePfdEngine.PFD_FILE_NAME)

        val sfoDoc = if (sfoFile != null && sfoFile.isFile) {
            runCatchingCancellable {
                SaveSfoDocument.parse(readRegularFileBytesBounded(sfoFile, MAX_SFO_BYTES))
            }.getOrNull()
        } else {
            null
        }
        val detectedKind = SaveDirectoryDetector.detect(dir)
        val kind = if (detectedKind != SaveFormatKind.UNKNOWN) {
            detectedKind
        } else {
            when (sfoDoc?.category) {
                "SD" -> SaveFormatKind.CONSOLE_FOLDER
                "MS" -> SaveFormatKind.PORTABLE_FOLDER
                else -> SaveFormatKind.UNKNOWN
            }
        }
        val platform = platformForKind(kind)
        val pfdInspection = if (pfdFile != null && pfdFile.isFile && pfdFile.length() == SavePfdEngine.PFD_FILE_BYTES.toLong()) {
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
            displayName = sfoDoc?.title?.takeIf { it.isNotBlank() } ?: (originalSourceFolderName ?: dir.name),
            sourcePathLabel = sourceLabel,
            workingDir = dir,
            sourceFile = null,
            isTemporaryStaging = isTempStaging,
            originalSourceFolderName = originalSourceFolderName,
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

    private fun inspectSingleFileInternal(
        file: File,
        sourceLabel: String,
        isTempStaging: Boolean = false,
        originalSourceFileName: String? = validateOriginalSourceSegmentOrNull(file.name),
    ): OpenSaveInspectionUi {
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
                displayName = manifest.slotName.ifBlank { originalSourceFileName ?: file.name },
                sourcePathLabel = sourceLabel,
                workingDir = null,
                sourceFile = file,
                isTemporaryStaging = isTempStaging,
                originalSourceFileName = originalSourceFileName,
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
                displayName = psvInfo.mainName.ifBlank { originalSourceFileName ?: file.name },
                sourcePathLabel = sourceLabel,
                workingDir = null,
                sourceFile = file,
                isTemporaryStaging = isTempStaging,
                originalSourceFileName = originalSourceFileName,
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
            displayName = originalSourceFileName ?: file.name,
            sourcePathLabel = sourceLabel,
            workingDir = null,
            sourceFile = file,
            isTemporaryStaging = isTempStaging,
            originalSourceFileName = originalSourceFileName,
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

    private fun applyInspectedSave(
        inspected: OpenSaveInspectionUi,
        ownedTempDir: File? = null,
        expectedGeneration: Long? = null,
    ): Boolean {
        val toDelete: File? = synchronized(inspectionTempLock) {
            if (expectedGeneration != null && inspectGeneration.get() != expectedGeneration) {
                return false
            }
            val prev = inspectionTempDir
            inspectionTempDir = ownedTempDir
            if (prev != null &&
                (ownedTempDir == null || normalizeTrustedStoragePrefix(prev).path != normalizeTrustedStoragePrefix(ownedTempDir).path)
            ) {
                prev
            } else {
                null
            }
        }
        if (toDelete != null) {
            deleteTreeQuietly(toDelete.toPath())
        }
        val defaultPayload = inspected.entries
            .firstOrNull { !it.isDirectory && it.relativePath !in UNPROTECTED_META_FILES }
            ?.relativePath
        var applied = false
        _session.update { state ->
            if (expectedGeneration != null && inspectGeneration.get() != expectedGeneration) {
                state
            } else {
                applied = true
                state.copy(
                    openSave = inspected,
                    selectedPayloadForExport = defaultPayload,
                )
            }
        }
        return applied
    }

    private fun reloadOpenDirectory(dir: File) {
        openLocalSaveFolder(dir, recordRecent = false, preserveManualKeyIfSameDir = true)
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
        val uid = paramsUserId1
            ?.takeIf { it != 0u }
            ?.toString()
            ?.padStart(8, '0')
            ?.let(SaveSecretMasker::maskHexOrNull)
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
        block: (ByteArray, ByteArray) -> T,
    ): T {
        val snapshot = saveVault.loadSnapshot() ?: throw SaveKitException(SaveErrorCode.MISSING_KEY)
        var k: ByteArray? = null
        var iv: ByteArray? = null
        return try {
            k = snapshot.formatKey(keySlot) ?: throw SaveKitException(SaveErrorCode.MISSING_KEY)
            iv = snapshot.formatKey(ivSlot) ?: throw SaveKitException(SaveErrorCode.MISSING_KEY)
            block(k, iv)
        } finally {
            k?.fill(0)
            iv?.fill(0)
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
        explicitPfdKeys: PfdKeyMaterial? = null,
        allowGlobalManualKey: Boolean = true,
    ) {
        if (!Files.isDirectory(preparedDir.toPath(), LinkOption.NOFOLLOW_LINKS)) {
            throw SaveKitException(SaveErrorCode.INVALID_INPUT)
        }
        val sfoFile = resolveCaseAwareSaveFile(preparedDir, null, SavePfdEngine.SFO_FILE_NAME)
        val sfoDirHint = if (sfoFile != null && sfoFile.isFile) {
            SaveSfoDocument.parse(readRegularFileBytesBounded(sfoFile, MAX_SFO_BYTES))
                .savedataDirectory
                ?.takeIf { it.isNotBlank() }
        } else {
            null
        }
        val pfdFile = resolveCaseAwareSaveFile(preparedDir, null, SavePfdEngine.PFD_FILE_NAME)
        if (pfdFile != null && pfdFile.isFile) {
            if (verifyPfdCrypto) {
                if (explicitPfdKeys != null) {
                    val report = SavePfdEngine.verifyDirectory(
                        saveDir = preparedDir,
                        keys = explicitPfdKeys,
                        secureFileId16 = null,
                        requireProtectedFileKeys = requireProtectedKeysForVerify,
                        savedataDirectory = sfoDirHint,
                    )
                    if (!report.isValid || report.suspectedUnlockSavedataMutation) {
                        throw SaveKitException(SaveErrorCode.INTEGRITY_FAILED)
                    }
                } else if (!allowGlobalManualKey) {
                    val snapshot = saveVault.loadSnapshot() ?: throw SaveKitException(SaveErrorCode.MISSING_KEY)
                    var batchKeys: PfdKeyMaterial? = null
                    try {
                        batchKeys = buildPfdKeyMaterialFromSnapshot(snapshot)
                        val report = SavePfdEngine.verifyDirectory(
                            saveDir = preparedDir,
                            keys = batchKeys,
                            secureFileId16 = null,
                            requireProtectedFileKeys = requireProtectedKeysForVerify,
                            savedataDirectory = sfoDirHint,
                        )
                        if (!report.isValid || report.suspectedUnlockSavedataMutation) {
                            throw SaveKitException(SaveErrorCode.INTEGRITY_FAILED)
                        }
                    } finally {
                        batchKeys?.clear()
                        snapshot.clear()
                    }
                } else {
                    withPfdKeys { keys, manualKey16 ->
                        val report = SavePfdEngine.verifyDirectory(
                            saveDir = preparedDir,
                            keys = keys,
                            secureFileId16 = manualKey16,
                            requireProtectedFileKeys = requireProtectedKeysForVerify,
                            savedataDirectory = sfoDirHint,
                        )
                        if (!report.isValid || report.suspectedUnlockSavedataMutation) {
                            throw SaveKitException(SaveErrorCode.INTEGRITY_FAILED)
                        }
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
        val pfdFile = runCatchingCancellable {
            resolveCaseAwareSaveFile(saveDir, null, SavePfdEngine.PFD_FILE_NAME)
        }.getOrElse { return false } ?: return true
        if (!pfdFile.isFile) return true
        val pfdInfo = runCatchingCancellable {
            SavePfdEngine.inspect(readRegularFileBytesBounded(pfdFile, SavePfdEngine.PFD_FILE_BYTES.toLong()))
        }.getOrNull() ?: return false
        val sfoDirHint = runCatchingCancellable {
            val sfoFile = resolveCaseAwareSaveFile(saveDir, null, SavePfdEngine.SFO_FILE_NAME)
            if (sfoFile != null && sfoFile.isFile) {
                SaveSfoDocument.parse(readRegularFileBytesBounded(sfoFile, MAX_SFO_BYTES))
                    .savedataDirectory
                    ?.takeIf { it.isNotBlank() }
            } else {
                null
            }
        }.getOrNull()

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
                        val resolved = keys.resolveSecureFileId(
                            dirName = saveDir.name,
                            fileName = entry.fileName,
                            savedataDirectory = sfoDirHint,
                        )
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
        val pfdFile = runCatchingCancellable {
            resolveCaseAwareSaveFile(saveDir, null, SavePfdEngine.PFD_FILE_NAME)
        }.getOrElse { err ->
            emitError(err)
            return false
        } ?: return true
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
        val pfdFile = runCatchingCancellable {
            resolveCaseAwareSaveFile(saveDir, null, SavePfdEngine.PFD_FILE_NAME)
        }.getOrElse { err ->
            emitError(err)
            return false
        } ?: return true
        if (!pfdFile.isFile) return true
        val pfdInfo = runCatchingCancellable {
            SavePfdEngine.inspect(readRegularFileBytesBounded(pfdFile, SavePfdEngine.PFD_FILE_BYTES.toLong()))
        }.getOrNull()
        if (pfdInfo == null) {
            emitError(SaveKitException(SaveErrorCode.CORRUPT_HEADER))
            return false
        }
        val isProtected = pfdInfo.activeEntries.any { it.fileName.equals(relativeName, ignoreCase = true) && it.isProtected }
        val needsDiscHash = !isProtected && !relativeName.equals(SavePfdEngine.SFO_FILE_NAME, ignoreCase = true)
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
        port = ftpPortOverride ?: ConsoleFtpClient.DEFAULT_FTP_PORT,
        username = ConsoleFtpClient.DEFAULT_ANONYMOUS_USER,
        password = console.adminPassword.ifBlank { ConsoleFtpClient.DEFAULT_ANONYMOUS_PASS },
        remoteDir = remoteDir,
        overwriteExisting = overwrite,
    )

    internal suspend fun downloadRemoteSaveDirectoryRecursive(
        cfg: FtpTargetConfig,
        remoteDirPath: String,
        localDestDir: File,
        cancel: SaveCancellationToken,
        segmentDepth: Int = 1,
        entryBudget: AtomicInteger = AtomicInteger(MAX_SAVE_TREE_ENTRIES),
    ) {
        cancel.check()
        currentCoroutineContext().ensureActive()
        if (entryBudget.get() < 0) {
            throw SaveKitException(SaveErrorCode.SIZE_LIMIT_EXCEEDED)
        }
        val rawEntries = try {
            ftpClient.listDirectory(
                config = cfg,
                remotePath = remoteDirPath,
                strict = true,
                maxEntries = entryBudget.get().coerceAtLeast(0),
            )
        } catch (ftpErr: ConsoleFtpException) {
            if (ftpErr.code == FtpErrorCode.TOO_LARGE) {
                entryBudget.set(-1)
                throw SaveKitException(SaveErrorCode.SIZE_LIMIT_EXCEEDED, ftpErr.message, ftpErr)
            }
            throw ftpErr
        }
        if (rawEntries.isNotEmpty() && segmentDepth > MAX_SAVE_TREE_DEPTH) {
            throw SaveKitException(SaveErrorCode.SIZE_LIMIT_EXCEEDED)
        }
        val remainingBefore = entryBudget.get().coerceAtLeast(0)
        val maxAccumulated = remainingBefore + 1
        val entries = ArrayList<FtpRemoteEntry>(minOf(rawEntries.size, maxAccumulated))
        for (raw in rawEntries) {
            cancel.check()
            currentCoroutineContext().ensureActive()
            if (segmentDepth > MAX_SAVE_TREE_DEPTH) {
                throw SaveKitException(SaveErrorCode.SIZE_LIMIT_EXCEEDED)
            }
            entries += raw
            if (entryBudget.decrementAndGet() < 0 || entries.size >= maxAccumulated) {
                throw SaveKitException(SaveErrorCode.SIZE_LIMIT_EXCEEDED)
            }
            SavePathSafety.validateRelative(raw.name)
        }
        localDestDir.mkdirs()
        for (entry in entries) {
            cancel.check()
            currentCoroutineContext().ensureActive()
            val localChild = SavePathSafety.resolve(localDestDir, entry.name)
            if (entry.isDirectory) {
                downloadRemoteSaveDirectoryRecursive(
                    cfg = cfg,
                    remoteDirPath = entry.remotePath,
                    localDestDir = localChild,
                    cancel = cancel,
                    segmentDepth = segmentDepth + 1,
                    entryBudget = entryBudget,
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
                val acc = ZeroingByteAccumulator(4096)
                val buf = ByteArray(4096)
                var rawBytes: ByteArray? = null
                try {
                    val status = conn.responseCode
                    val stream = if (status in 200..399) conn.inputStream else conn.errorStream
                    if (stream != null) {
                        stream.use { input ->
                            var total = 0
                            while (total < 262_144) {
                                currentCoroutineContext().ensureActive()
                                val r = input.read(buf)
                                if (r < 0) break
                                acc.write(buf, 0, r)
                                total += r
                            }
                        }
                    }
                    rawBytes = acc.toByteArray()
                    status to rawBytes.toString(Charsets.UTF_8)
                } catch (ce: CancellationException) {
                    throw ce
                } catch (_: Exception) {
                    currentCoroutineContext().ensureActive()
                    -1 to ""
                } finally {
                    rawBytes?.fill(0)
                    buf.fill(0)
                    acc.clear()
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
        val usbRootKey: String,
        val expectedRootDocUri: Uri?,
        val expectedSourceDirPath: String?,
        val expectedSourceFilePath: String?,
        val parentSegments: List<String>,
        val targetName: String,
        val isDirectoryExport: Boolean,
        val hasCollision: Boolean,
        val collidingTargetUri: Uri?,
        val collidingTargetExactName: String?,
        val collidingTargetWasDirectory: Boolean?,
        val displayPath: String,
        val exactTargetIdentity: String,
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

    private fun resolveSafTree(uri: Uri?, key: String = uri?.toString().orEmpty()): DocumentFile? =
        safTreeResolver(context, uri, key)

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

    private fun copySafDocToFileBounded(doc: DocumentFile, dest: File, maxBytes: Long) {
        dest.parentFile?.mkdirs()
        safDocInputOpener(context, doc)?.use { input ->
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

    private fun streamSafChildrenStrict(
        dir: DocumentFile,
        treeUri: Uri? = null,
        onEntry: (SafQueriedEntry) -> Boolean,
    ) = streamSafChildrenStrictStatic(
        dir = dir,
        context = context,
        treeUri = treeUri,
        queryOpener = safChildrenQueryOpener,
        onEntry = onEntry,
    )

    private fun copyDocumentTreeToDirBounded(
        tree: DocumentFile,
        destDir: File,
        maxDepth: Int,
        maxTotalBytes: Long,
        currentBytes: LongArray = LongArray(1),
        currentSegmentDepth: Int = 1,
        maxEntries: Int = MAX_SAVE_TREE_ENTRIES,
        totalEntries: IntArray = IntArray(1),
        treeUri: Uri? = null,
    ) {
        destDir.mkdirs()
        val seenUpper = HashSet<String>()
        val childEntries = ArrayList<Pair<String, SafQueriedEntry>>()
        streamSafChildrenStrict(tree, treeUri = treeUri) { entry ->
            if (currentSegmentDepth > maxDepth) {
                throw SaveKitException(SaveErrorCode.SIZE_LIMIT_EXCEEDED)
            }
            if (++totalEntries[0] > maxEntries) {
                throw SaveKitException(SaveErrorCode.SIZE_LIMIT_EXCEEDED)
            }
            val name = validateSafQueriedEntryStrict(entry)
            if (!seenUpper.add(name.uppercase(Locale.ROOT))) {
                throw SaveKitException(SaveErrorCode.IO_ERROR)
            }
            childEntries += name to entry
            true
        }
        for ((name, child) in childEntries) {
            val target = SavePathSafety.resolve(destDir, name)
            val (_, childDoc) = corroborateSafEntryAndBackingDocStrict(child)
            if (child.isDirectory) {
                copyDocumentTreeToDirBounded(
                    tree = childDoc,
                    destDir = target,
                    maxDepth = maxDepth,
                    maxTotalBytes = maxTotalBytes,
                    currentBytes = currentBytes,
                    currentSegmentDepth = currentSegmentDepth + 1,
                    maxEntries = maxEntries,
                    totalEntries = totalEntries,
                    treeUri = treeUri,
                )
            } else if (child.isFile) {
                val len = child.length().coerceAtLeast(0L)
                if (currentBytes[0] + len > maxTotalBytes) {
                    throw SaveKitException(SaveErrorCode.SIZE_LIMIT_EXCEEDED)
                }
                copySafDocToFileBounded(childDoc, target, maxTotalBytes - currentBytes[0])
                currentBytes[0] += target.length()
            } else {
                throw SaveKitException(SaveErrorCode.IO_ERROR)
            }
        }
    }

    private fun validateSafSingleSegmentExact(segment: String): String {
        if (segment.isBlank() || '/' in segment || '\\' in segment || segment == "." || segment == "..") {
            throw SaveKitException(SaveErrorCode.PATH_TRAVERSAL)
        }
        SavePathSafety.validateRelative(segment)
        return segment
    }

    private fun validateUsbExportSegmentExact(rawSegment: String): String {
        if (rawSegment.isBlank()) {
            throw SaveKitException(SaveErrorCode.INVALID_INPUT)
        }
        val exact = validateSafSingleSegmentExact(rawSegment)
        if (exact.toByteArray(Charsets.UTF_8).size > 255) {
            throw SaveKitException(SaveErrorCode.SIZE_LIMIT_EXCEEDED)
        }
        return exact
    }

    private fun validateOriginalSourceSegmentOrNull(rawSegment: String?): String? {
        val candidate = rawSegment?.takeIf { it.isNotBlank() } ?: return null
        return runCatchingCancellable { validateUsbExportSegmentExact(candidate) }.getOrNull()
    }

    private fun safeStagingFolderName(rawFolderName: String): String {
        val validated = runCatchingCancellable { validateSafSingleSegmentExact(rawFolderName) }.getOrNull()
        return if (validated != null && validated.toByteArray(Charsets.UTF_8).size <= 240) {
            validated
        } else {
            sanitizeFileStem(rawFolderName)
        }
    }

    private fun findSafDirectChildWithRegularCountStrict(
        parent: DocumentFile,
        exactName: String,
        treeUri: Uri? = null,
        ownedStagingNames: Set<String> = emptySet(),
    ): Pair<SafQueriedEntry?, Int> {
        val target = validateSafSingleSegmentExact(exactName)
        val cleanOwnedStaging = if (ownedStagingNames.isEmpty()) {
            emptySet()
        } else {
            ownedStagingNames.mapTo(HashSet(ownedStagingNames.size)) { validateSafSingleSegmentExact(it) }
        }
        val maxTotalEntries = MAX_SAVE_TREE_ENTRIES + cleanOwnedStaging.size
        val seenNames = HashSet<String>()
        val matches = ArrayList<SafQueriedEntry>(1)
        var totalCount = 0
        var nonStagingCount = 0
        streamSafChildrenStrict(parent, treeUri = treeUri) { child ->
            if (++totalCount > maxTotalEntries) {
                throw SaveKitException(SaveErrorCode.SIZE_LIMIT_EXCEEDED)
            }
            val cname = validateSafQueriedEntryStrict(child)
            if (!seenNames.add(cname)) {
                throw SaveKitException(SaveErrorCode.IO_ERROR)
            }
            if (cname !in cleanOwnedStaging) {
                if (++nonStagingCount > MAX_SAVE_TREE_ENTRIES) {
                    throw SaveKitException(SaveErrorCode.SIZE_LIMIT_EXCEEDED)
                }
            }
            if (cname == target) {
                matches += child
            }
            true
        }
        if (matches.size > 1) {
            throw SaveKitException(SaveErrorCode.IO_ERROR)
        }
        val matched = matches.singleOrNull() ?: return null to nonStagingCount
        corroborateSafEntryAndBackingDocStrict(matched)
        return matched to nonStagingCount
    }

    private fun findSafDirectChildEntryStrictOrNull(
        parent: DocumentFile,
        exactName: String,
        treeUri: Uri? = null,
        ownedStagingNames: Set<String> = emptySet(),
    ): SafQueriedEntry? = findSafDirectChildWithRegularCountStrict(
        parent = parent,
        exactName = exactName,
        treeUri = treeUri,
        ownedStagingNames = ownedStagingNames,
    ).first

    private fun findSafDirectChildStrictOrNull(
        parent: DocumentFile,
        exactName: String,
        treeUri: Uri? = null,
        ownedStagingNames: Set<String> = emptySet(),
    ): DocumentFile? = findSafDirectChildEntryStrictOrNull(
        parent = parent,
        exactName = exactName,
        treeUri = treeUri,
        ownedStagingNames = ownedStagingNames,
    )?.resolveDocumentFile()

    private fun findExactOrCaseSafChildEntryValidated(
        parent: DocumentFile,
        targetName: String,
        allowCaseInsensitiveMatch: Boolean,
        treeUri: Uri? = null,
    ): SafQueriedEntry? {
        val exactTarget = validateSafSingleSegmentExact(targetName)
        var exactHit: SafQueriedEntry? = null
        val caseHits = ArrayList<SafQueriedEntry>(1)
        val seenNames = HashSet<String>()
        var count = 0
        streamSafChildrenStrict(parent, treeUri = treeUri) { child ->
            if (++count > MAX_SAVE_TREE_ENTRIES) {
                throw SaveKitException(SaveErrorCode.SIZE_LIMIT_EXCEEDED)
            }
            val (cname, _) = corroborateSafEntryAndBackingDocStrict(child)
            if (!seenNames.add(cname)) {
                throw SaveKitException(SaveErrorCode.IO_ERROR)
            }
            if (cname == exactTarget) {
                exactHit = child
            } else if (allowCaseInsensitiveMatch && cname.equals(exactTarget, ignoreCase = true)) {
                caseHits += child
            }
            true
        }
        if (exactHit != null) {
            if (allowCaseInsensitiveMatch && caseHits.isNotEmpty()) {
                throw SaveKitException(SaveErrorCode.INVALID_FORMAT)
            }
            return exactHit
        }
        if (caseHits.size > 1) {
            throw SaveKitException(SaveErrorCode.INVALID_FORMAT)
        }
        return caseHits.singleOrNull()
    }

    private fun findSafSubpathStrictSingleOrNull(
        root: DocumentFile,
        segments: List<String>,
        treeUri: Uri? = null,
    ): DocumentFile? {
        var cur: DocumentFile = root
        for (seg in segments) {
            val exact = validateSafSingleSegmentExact(seg)
            val hits = ArrayList<SafQueriedEntry>(1)
            var count = 0
            streamSafChildrenStrict(cur, treeUri = treeUri) { child ->
                if (++count > MAX_SAVE_TREE_ENTRIES) {
                    throw SaveKitException(SaveErrorCode.SIZE_LIMIT_EXCEEDED)
                }
                val cname = validateSafQueriedEntryStrict(child)
                if (cname == exact) {
                    hits += child
                }
                true
            }
            if (hits.isEmpty()) return null
            if (hits.size > 1) {
                throw SaveKitException(SaveErrorCode.FILE_IDENTITY_MISMATCH)
            }
            val matched = hits.single()
            val (_, resolvedDir) = corroborateSafEntryAndBackingDocStrict(matched)
            if (!matched.isDirectory || matched.isFile) return null
            cur = resolvedDir
        }
        return cur
    }

    private fun findSafSubpathOrNull(
        root: DocumentFile,
        segments: List<String>,
        treeUri: Uri? = null,
    ): DocumentFile? = findSafSubpathStrictSingleOrNull(root, segments, treeUri = treeUri)

    private fun ensureSafSubpath(
        root: DocumentFile,
        segments: List<String>,
        treeUri: Uri? = null,
    ): DocumentFile {
        var cur = root
        for (seg in segments) {
            val exact = validateUsbExportSegmentExact(seg)
            val existingEntry = findExactOrCaseSafChildEntryValidated(cur, exact, allowCaseInsensitiveMatch = false, treeUri = treeUri)
            if (existingEntry != null) {
                if (!existingEntry.isDirectory || existingEntry.isFile) {
                    throw SaveKitException(SaveErrorCode.FILE_EXISTS)
                }
                val (_, existingDir) = corroborateSafEntryAndBackingDocStrict(existingEntry)
                cur = existingDir
            } else {
                val created = cur.createDirectory(exact)
                    ?: throw SaveKitException(SaveErrorCode.IO_ERROR)
                val createdName = validateSafChildDocumentStrict(created)
                if (!created.isDirectory || created.isFile || createdName != exact) {
                    throw SaveKitException(SaveErrorCode.FILE_IDENTITY_MISMATCH)
                }
                cur = created
            }
        }
        return cur
    }

    private fun resolveExportFolderNameExact(current: OpenSaveInspectionUi, normWorkingDir: File): String {
        val sfoDirCandidate = current.sfoSummary?.savedataDirectory
            ?.trim()
            ?.takeIf { it.isNotEmpty() }
            ?.let { raw -> runCatchingCancellable { validateUsbExportSegmentExact(raw) }.getOrNull() }
        val origFolderCandidate = current.originalSourceFolderName
            ?.takeIf { it.isNotEmpty() }
            ?.let(::validateUsbExportSegmentExact)
        return sfoDirCandidate
            ?: origFolderCandidate
            ?: validateUsbExportSegmentExact(normWorkingDir.name)
    }

    private fun resolveExportFileNameExact(current: OpenSaveInspectionUi, normSourceFile: File): String {
        val origFileCandidate = current.originalSourceFileName
            ?.takeIf { it.isNotEmpty() }
            ?.let(::validateUsbExportSegmentExact)
            ?: current.originalSourceFolderName
                ?.takeIf { it.isNotEmpty() }
                ?.let(::validateUsbExportSegmentExact)
        return origFileCandidate ?: validateUsbExportSegmentExact(normSourceFile.name)
    }

    private fun hasAnySafChildrenStrict(dir: DocumentFile, treeUri: Uri? = null): Boolean {
        var hasAny = false
        var count = 0
        streamSafChildrenStrict(dir, treeUri = treeUri) { child ->
            if (++count > MAX_SAVE_TREE_ENTRIES) {
                throw SaveKitException(SaveErrorCode.SIZE_LIMIT_EXCEEDED)
            }
            validateSafQueriedEntryStrict(child)
            hasAny = true
            true
        }
        return hasAny
    }

    private fun prepareUsbSafExportPlan(
        current: OpenSaveInspectionUi,
        usbRootKey: String,
        rootTree: DocumentFile,
    ): UsbSafExportPlan {
        val rootTreeUri = runCatching { rootTree.uri }.getOrNull()
        val normSourceFile = current.sourceFile?.let(::normalizeTrustedStoragePrefix)
        val normWorkingDir = current.workingDir?.let(::normalizeTrustedStoragePrefix)
        val (parentSegments, targetName, isDir) = when {
            normSourceFile != null &&
                (current.formatKind == SaveFormatKind.PSV_TYPE1 || current.formatKind == SaveFormatKind.PSV_TYPE2) -> {
                enforceRegularFileMaxSize(normSourceFile, MAX_CONTAINER_FILE_BYTES)
                val exactFileName = resolveExportFileNameExact(current, normSourceFile)
                Triple(listOf(USB_CONSOLE_ROOT, "EXPORT", "PSV"), exactFileName, false)
            }
            normWorkingDir != null && current.formatKind == SaveFormatKind.PORTABLE_FOLDER -> {
                computeDirectoryInventory(normWorkingDir, maxDepth = MAX_SAVE_TREE_DEPTH)
                val folderName = resolveExportFolderNameExact(current, normWorkingDir)
                Triple(listOf(USB_PORTABLE_ROOT, "SAVEDATA"), folderName, true)
            }
            normWorkingDir != null -> {
                computeDirectoryInventory(normWorkingDir, maxDepth = MAX_SAVE_TREE_DEPTH)
                val folderName = resolveExportFolderNameExact(current, normWorkingDir)
                Triple(listOf(USB_CONSOLE_ROOT, "SAVEDATA"), folderName, true)
            }
            normSourceFile != null -> {
                enforceRegularFileMaxSize(normSourceFile, MAX_PAYLOAD_EXPORT_BYTES)
                val exactFileName = resolveExportFileNameExact(current, normSourceFile)
                Triple(emptyList(), exactFileName, false)
            }
            else -> throw SaveKitException(SaveErrorCode.INVALID_INPUT)
        }

        val existingParent = findSafSubpathOrNull(rootTree, parentSegments, treeUri = rootTreeUri)
        val collidingEntry = if (existingParent != null) {
            findExactOrCaseSafChildEntryValidated(
                parent = existingParent,
                targetName = targetName,
                allowCaseInsensitiveMatch = true,
                treeUri = rootTreeUri,
            )
        } else {
            null
        }
        val collidingDoc = collidingEntry?.let { corroborateSafEntryAndBackingDocStrict(it).second }
        val hasCollision = when {
            collidingEntry == null -> false
            collidingEntry.isDirectory -> hasAnySafChildrenStrict(collidingDoc!!, treeUri = rootTreeUri) || !isDir
            else -> true
        }
        val displayPath = (parentSegments + targetName).joinToString("/")
        val collidingUri = collidingEntry?.effectiveUri ?: runCatching { collidingDoc?.uri }.getOrNull()
        val exactTargetIdentity = buildString {
            if (usbRootKey.isNotEmpty()) append(usbRootKey.trimEnd('/')).append('/')
            append(displayPath)
            if (collidingUri != null) append("#").append(collidingUri)
        }
        return UsbSafExportPlan(
            usbRootKey = usbRootKey,
            expectedRootDocUri = rootTreeUri,
            expectedSourceDirPath = normWorkingDir?.path,
            expectedSourceFilePath = normSourceFile?.path,
            parentSegments = parentSegments,
            targetName = targetName,
            isDirectoryExport = isDir,
            hasCollision = hasCollision,
            collidingTargetUri = collidingUri,
            collidingTargetExactName = collidingEntry?.name,
            collidingTargetWasDirectory = collidingEntry?.isDirectory,
            displayPath = displayPath,
            exactTargetIdentity = exactTargetIdentity,
        )
    }

    private fun executeUsbSafExportPlan(
        current: OpenSaveInspectionUi,
        usbRootKey: String,
        rootTree: DocumentFile,
        plan: UsbSafExportPlan,
        backupExistingFirst: Boolean,
    ): Int {
        val rootTreeUri = runCatching { rootTree.uri }.getOrNull()
        if (usbRootKey != plan.usbRootKey ||
            rootTreeUri != plan.expectedRootDocUri
        ) {
            throw SaveKitException(SaveErrorCode.FILE_IDENTITY_MISMATCH)
        }
        val parentDoc = ensureSafSubpath(rootTree, plan.parentSegments, treeUri = rootTreeUri)
        val existingEntry = findExactOrCaseSafChildEntryValidated(
            parent = parentDoc,
            targetName = plan.targetName,
            allowCaseInsensitiveMatch = true,
            treeUri = rootTreeUri,
        )
        val existingDoc = existingEntry?.let { corroborateSafEntryAndBackingDocStrict(it).second }
        if (plan.hasCollision) {
            val actualExistingUri = existingEntry?.effectiveUri ?: runCatching { existingDoc?.uri }.getOrNull()
            if (existingEntry == null ||
                existingDoc == null ||
                existingEntry.name != plan.collidingTargetExactName ||
                existingEntry.isDirectory != plan.collidingTargetWasDirectory ||
                actualExistingUri != plan.collidingTargetUri
            ) {
                throw SaveKitException(SaveErrorCode.FILE_IDENTITY_MISMATCH)
            }
        }
        if (existingEntry != null && existingDoc != null) {
            if (existingEntry.isDirectory) {
                prevalidateSafSubtreeBeforePrune(
                    safDir = existingDoc,
                    depth = 1,
                    context = context,
                    treeUri = rootTreeUri,
                    queryOpener = safChildrenQueryOpener,
                )
            }
            val isNonEmptyCollision = if (existingEntry.isDirectory) {
                hasAnySafChildrenStrict(existingDoc, treeUri = rootTreeUri) || !plan.isDirectoryExport
            } else {
                true
            }
            if (isNonEmptyCollision && !backupExistingFirst) {
                throw SaveKitException(SaveErrorCode.FILE_EXISTS)
            }
            if (isNonEmptyCollision) {
                backupExistingSafNodeAsVerifiedZip(
                    safEntry = existingEntry,
                    fallbackName = plan.targetName,
                    platform = current.platform,
                    treeUri = rootTreeUri,
                )
            }
        }

        return if (plan.isDirectoryExport) {
            val localDir = current.workingDir?.let(::normalizeTrustedStoragePrefix)
                ?: throw SaveKitException(SaveErrorCode.INVALID_INPUT)
            if (localDir.path != plan.expectedSourceDirPath) {
                throw SaveKitException(SaveErrorCode.FILE_IDENTITY_MISMATCH)
            }
            if (existingEntry != null && !existingEntry.isDirectory) {
                if (!deleteSafConfirmedFileStrict(existingEntry)) {
                    throw SaveKitException(SaveErrorCode.IO_ERROR)
                }
            }
            if (existingEntry != null && existingDoc != null && existingEntry.isDirectory && existingEntry.name != plan.targetName) {
                if (!safDocRenamer(existingDoc, plan.targetName)) {
                    if (!deleteSafTreeRecursive(existingDoc, expectedDirEntry = existingEntry, treeUri = rootTreeUri)) {
                        throw SaveKitException(SaveErrorCode.IO_ERROR)
                    }
                }
            }
            val saveDestEntry = findExactOrCaseSafChildEntryValidated(
                parent = parentDoc,
                targetName = plan.targetName,
                allowCaseInsensitiveMatch = false,
                treeUri = rootTreeUri,
            )
            val saveDest = if (saveDestEntry != null) {
                if (!saveDestEntry.isDirectory || saveDestEntry.isFile || saveDestEntry.name != plan.targetName) {
                    throw SaveKitException(SaveErrorCode.FILE_IDENTITY_MISMATCH)
                }
                corroborateSafEntryAndBackingDocStrict(saveDestEntry).second
            } else {
                val created = parentDoc.createDirectory(plan.targetName)
                    ?: throw SaveKitException(SaveErrorCode.IO_ERROR)
                val createdName = validateSafChildDocumentStrict(created)
                if (!created.isDirectory || created.isFile || createdName != plan.targetName) {
                    throw SaveKitException(SaveErrorCode.FILE_IDENTITY_MISMATCH)
                }
                created
            }
            copyLocalDirToSafDir(localDir, saveDest, treeUri = rootTreeUri)
        } else {
            val localFile = current.sourceFile?.let(::normalizeTrustedStoragePrefix)
                ?: throw SaveKitException(SaveErrorCode.INVALID_INPUT)
            if (localFile.path != plan.expectedSourceFilePath) {
                throw SaveKitException(SaveErrorCode.FILE_IDENTITY_MISMATCH)
            }
            if (existingEntry != null && existingDoc != null && existingEntry.isDirectory) {
                if (!deleteSafTreeRecursive(existingDoc, expectedDirEntry = existingEntry, treeUri = rootTreeUri)) {
                    throw SaveKitException(SaveErrorCode.IO_ERROR)
                }
            } else if (existingEntry != null && existingEntry.name != plan.targetName) {
                if (!deleteSafConfirmedFileStrict(existingEntry)) {
                    throw SaveKitException(SaveErrorCode.IO_ERROR)
                }
            }
            writeLocalFileToSafDir(localFile, parentDoc, plan.targetName, treeUri = rootTreeUri)
            1
        }
    }

    private fun backupExistingSafNodeAsVerifiedZip(
        safEntry: SafQueriedEntry,
        fallbackName: String,
        platform: SavePlatform,
        treeUri: Uri? = null,
    ): File {
        val (validatedName, safNode) = corroborateSafEntryAndBackingDocStrict(safEntry)
        val tempRoot = Files.createTempDirectory(workStagingRoot("saf_prior").toPath(), "usb_prior_")
        return try {
            if (safEntry.isDirectory) {
                val sourceSafInventory = computeSafDirectoryInventory(
                    safDir = safNode,
                    maxDepth = MAX_SAVE_TREE_DEPTH,
                    treeUri = treeUri,
                )
                val sourceSafDirs = collectSafDirectoryRelPaths(
                    safDir = safNode,
                    maxDepth = MAX_SAVE_TREE_DEPTH,
                    treeUri = treeUri,
                )
                val cleanFolder = sanitizeFileStem(validatedName.ifBlank { fallbackName })
                val localMirror = File(tempRoot.toFile(), cleanFolder).apply { mkdirs() }
                copyDocumentTreeToDirBounded(
                    tree = safNode,
                    destDir = localMirror,
                    maxDepth = MAX_SAVE_TREE_DEPTH,
                    maxTotalBytes = 128L * 1024L * 1024L,
                    treeUri = treeUri,
                )
                val mirrorInventory = computeDirectoryInventory(localMirror, maxDepth = MAX_SAVE_TREE_DEPTH)
                val mirrorDirs = collectDirectoryRelPathsOnDisk(localMirror, maxDepth = MAX_SAVE_TREE_DEPTH)
                verifyExactSafInventory(sourceSafInventory, mirrorInventory)
                if (sourceSafDirs != mirrorDirs) {
                    throw SaveKitException(SaveErrorCode.INTEGRITY_FAILED)
                }
                createSafetyAutoBackupZip(localMirror, labelOverride = "UsbPrior_$cleanFolder")
            } else if (safEntry.isFile) {
                val safDigest = computeSafDocDigest(safNode, maxBytes = 128L * 1024L * 1024L)
                val cleanFile = sanitizeFileName(validatedName.ifBlank { fallbackName })
                val localFile = File(tempRoot.toFile(), cleanFile)
                copySafDocToFileBounded(safNode, localFile, maxBytes = 128L * 1024L * 1024L)
                if (computeFileDigest(localFile) != safDigest) {
                    throw SaveKitException(SaveErrorCode.INTEGRITY_FAILED)
                }
                backupSingleFileAsVerifiedZip(localFile, platform, labelPrefix = "UsbPrior")
            } else {
                throw SaveKitException(SaveErrorCode.IO_ERROR)
            }
        } finally {
            deleteTreeQuietly(tempRoot)
        }
    }

    private fun deleteSafTreeRecursive(
        node: DocumentFile,
        depth: Int = 1,
        expectedDirEntry: SafQueriedEntry? = null,
        treeUri: Uri? = null,
    ): Boolean = deleteSafTreeRecursiveOnSaf(
        node = node,
        depth = depth,
        context = context,
        treeUri = treeUri,
        expectedDirEntry = expectedDirEntry,
        queryOpener = safChildrenQueryOpener,
    )

    private fun copyLocalDirToSafDir(
        localDir: File,
        safDir: DocumentFile,
        priorSnapshotDir: File? = null,
        txId: String? = null,
        treeUri: Uri? = null,
    ): Int {
        val expectedInventory = computeDirectoryInventory(localDir, maxDepth = MAX_SAVE_TREE_DEPTH)
        val expectedDirs = collectDirectoryRelPathsOnDisk(localDir, maxDepth = MAX_SAVE_TREE_DEPTH)
        var ownedRollbackRoot: Path? = null
        val (rollbackDir, rollbackInventory, rollbackDirs) = try {
            prevalidateSafSubtreeBeforePrune(
                safDir = safDir,
                depth = 1,
                context = context,
                treeUri = treeUri,
                queryOpener = safChildrenQueryOpener,
            )
            val safHasInitialEntries = hasAnySafChildrenStrict(safDir, treeUri = treeUri)
            when {
                priorSnapshotDir != null -> {
                    val inv = computeDirectoryInventory(priorSnapshotDir, maxDepth = MAX_SAVE_TREE_DEPTH)
                    val dirs = collectDirectoryRelPathsOnDisk(priorSnapshotDir, maxDepth = MAX_SAVE_TREE_DEPTH)
                    val safCurrentInv = computeSafDirectoryInventory(safDir, maxDepth = MAX_SAVE_TREE_DEPTH, treeUri = treeUri)
                    val safCurrentDirs = collectSafDirectoryRelPaths(safDir, maxDepth = MAX_SAVE_TREE_DEPTH, treeUri = treeUri)
                    verifyExactSafInventory(inv, safCurrentInv)
                    if (dirs != safCurrentDirs) {
                        throw SaveKitException(SaveErrorCode.INTEGRITY_FAILED)
                    }
                    Triple(priorSnapshotDir, inv, dirs)
                }
                safHasInitialEntries -> {
                    val safSourceInv = computeSafDirectoryInventory(safDir, maxDepth = MAX_SAVE_TREE_DEPTH, treeUri = treeUri)
                    val safSourceDirs = collectSafDirectoryRelPaths(safDir, maxDepth = MAX_SAVE_TREE_DEPTH, treeUri = treeUri)
                    val rbRoot = Files.createTempDirectory(workStagingRoot("saf_rollback").toPath(), "saf_rb_")
                    ownedRollbackRoot = rbRoot
                    val snapDir = File(rbRoot.toFile(), "orig").apply { mkdirs() }
                    copyDocumentTreeToDirBounded(
                        tree = safDir,
                        destDir = snapDir,
                        maxDepth = MAX_SAVE_TREE_DEPTH,
                        maxTotalBytes = 128L * 1024L * 1024L,
                        treeUri = treeUri,
                    )
                    val snapInv = computeDirectoryInventory(snapDir, maxDepth = MAX_SAVE_TREE_DEPTH)
                    val snapDirs = collectDirectoryRelPathsOnDisk(snapDir, maxDepth = MAX_SAVE_TREE_DEPTH)
                    verifyExactSafInventory(safSourceInv, snapInv)
                    if (safSourceDirs != snapDirs) {
                        throw SaveKitException(SaveErrorCode.INTEGRITY_FAILED)
                    }
                    Triple(snapDir, snapInv, snapDirs)
                }
                else -> Triple(null, emptyMap(), emptySet())
            }
        } catch (prepErr: Throwable) {
            deleteTreeQuietly(ownedRollbackRoot)
            throw prepErr
        }

        try {
            val writtenInventory = LinkedHashMap<String, FileDigestEntry>(expectedInventory.size)
            copyLocalDirToSafDirRecursive(
                localDir = localDir,
                safDir = safDir,
                prefix = "",
                currentSegmentDepth = 1,
                writtenInventory = writtenInventory,
                totalEntries = IntArray(1),
                treeUri = treeUri,
            )
            if (writtenInventory != expectedInventory) {
                throw SaveKitException(SaveErrorCode.INTEGRITY_FAILED)
            }
            pruneUnexpectedSafEntriesFromInventory(
                safDir = safDir,
                expectedInventory = expectedInventory,
                prefix = "",
                depth = 1,
                expectedDirRelPaths = expectedDirs,
                context = context,
                treeUri = treeUri,
                queryOpener = safChildrenQueryOpener,
            )
            val remoteSafInventory = computeSafDirectoryInventory(safDir, maxDepth = MAX_SAVE_TREE_DEPTH, treeUri = treeUri)
            val remoteSafDirs = collectSafDirectoryRelPaths(safDir, maxDepth = MAX_SAVE_TREE_DEPTH, treeUri = treeUri)
            verifyExactSafInventory(expectedInventory, remoteSafInventory)
            if (expectedDirs != remoteSafDirs) {
                throw SaveKitException(SaveErrorCode.INTEGRITY_FAILED)
            }
            return expectedInventory.size
        } catch (writeFailure: Throwable) {
            if (rollbackDir != null) {
                val rolledBackOk = runCatching {
                    val restoredInventory = LinkedHashMap<String, FileDigestEntry>(rollbackInventory.size)
                    copyLocalDirToSafDirRecursive(
                        localDir = rollbackDir,
                        safDir = safDir,
                        prefix = "",
                        currentSegmentDepth = 1,
                        writtenInventory = restoredInventory,
                        totalEntries = IntArray(1),
                        treeUri = treeUri,
                    )
                    pruneUnexpectedSafEntriesFromInventory(
                        safDir = safDir,
                        expectedInventory = rollbackInventory,
                        prefix = "",
                        depth = 1,
                        expectedDirRelPaths = rollbackDirs,
                        context = context,
                        treeUri = treeUri,
                        queryOpener = safChildrenQueryOpener,
                    )
                    val verifiedRestored = computeSafDirectoryInventory(safDir, maxDepth = MAX_SAVE_TREE_DEPTH, treeUri = treeUri)
                    val verifiedDirs = collectSafDirectoryRelPaths(safDir, maxDepth = MAX_SAVE_TREE_DEPTH, treeUri = treeUri)
                    verifiedRestored == rollbackInventory && verifiedDirs == rollbackDirs
                }.getOrDefault(false)
                if (txId != null) {
                    runCatching {
                        journal.markPhase(
                            txId,
                            if (rolledBackOk) "ROLLED_BACK" else "ROLLBACK_FAILED",
                            SaveErrorCode.IO_ERROR,
                        )
                    }
                }
            } else if (txId != null) {
                runCatching {
                    journal.markPhase(txId, "SWAP_ABORTED", SaveErrorCode.IO_ERROR)
                }
            }
            throw writeFailure
        } finally {
            deleteTreeQuietly(ownedRollbackRoot)
        }
    }

    private fun copyLocalDirToSafDirRecursive(
        localDir: File,
        safDir: DocumentFile,
        prefix: String,
        currentSegmentDepth: Int,
        writtenInventory: MutableMap<String, FileDigestEntry>,
        totalEntries: IntArray = IntArray(1),
        treeUri: Uri? = null,
    ) {
        val localDirPath = SavePathSafety.requireSafePath(localDir)
        if (!Files.isDirectory(localDirPath, LinkOption.NOFOLLOW_LINKS)) {
            throw SaveKitException(SaveErrorCode.INVALID_INPUT)
        }
        val children = ArrayList<File>()
        Files.newDirectoryStream(localDirPath).use { stream ->
            for (p in stream) {
                if (currentSegmentDepth > MAX_SAVE_TREE_DEPTH) {
                    throw SaveKitException(SaveErrorCode.SIZE_LIMIT_EXCEEDED)
                }
                if (++totalEntries[0] > MAX_SAVE_TREE_ENTRIES) {
                    throw SaveKitException(SaveErrorCode.SIZE_LIMIT_EXCEEDED)
                }
                if (Files.isSymbolicLink(p)) {
                    throw SaveKitException(SaveErrorCode.SYMLINK_REJECTED)
                }
                val cname = p.fileName?.toString() ?: throw SaveKitException(SaveErrorCode.INVALID_INPUT)
                SavePathSafety.validateRelative(cname)
                children += p.toFile()
            }
        }
        children.sortBy { it.name }
        for (child in children) {
            val childPath = SavePathSafety.requireSafePath(child)
            val relPath = if (prefix.isEmpty()) child.name else "$prefix/${child.name}"
            if (Files.isDirectory(childPath, LinkOption.NOFOLLOW_LINKS)) {
                val exactDirName = validateUsbExportSegmentExact(child.name)
                val existingSubEntry = findSafDirectChildEntryStrictOrNull(safDir, exactDirName, treeUri = treeUri)
                val safSub = if (existingSubEntry != null && existingSubEntry.isDirectory && !existingSubEntry.isFile) {
                    corroborateSafEntryAndBackingDocStrict(existingSubEntry).second
                } else {
                    if (existingSubEntry != null) {
                        if (!deleteSafConfirmedFileStrict(existingSubEntry)) {
                            throw SaveKitException(SaveErrorCode.IO_ERROR)
                        }
                    }
                    val created = safDir.createDirectory(exactDirName)
                        ?: throw SaveKitException(SaveErrorCode.IO_ERROR)
                    val createdName = validateSafChildDocumentStrict(created)
                    if (!created.isDirectory || created.isFile || createdName != exactDirName) {
                        throw SaveKitException(SaveErrorCode.IO_ERROR)
                    }
                    created
                }
                copyLocalDirToSafDirRecursive(
                    localDir = child,
                    safDir = safSub,
                    prefix = relPath,
                    currentSegmentDepth = currentSegmentDepth + 1,
                    writtenInventory = writtenInventory,
                    totalEntries = totalEntries,
                    treeUri = treeUri,
                )
            } else if (Files.isRegularFile(childPath, LinkOption.NOFOLLOW_LINKS)) {
                writtenInventory[relPath] = writeLocalFileToSafDir(child, safDir, child.name, treeUri = treeUri)
            }
        }
    }

    private fun collectSafDirectoryRelPaths(
        safDir: DocumentFile,
        maxDepth: Int,
        prefix: String = "",
        currentSegmentDepth: Int = 1,
        out: LinkedHashSet<String> = LinkedHashSet(),
        maxEntries: Int = MAX_SAVE_TREE_ENTRIES,
        totalEntries: IntArray = IntArray(1),
        treeUri: Uri? = null,
    ): Set<String> {
        val named = ArrayList<Pair<String, SafQueriedEntry>>()
        val seenNames = HashSet<String>()
        streamSafChildrenStrict(safDir, treeUri = treeUri) { child ->
            if (currentSegmentDepth > maxDepth) {
                throw SaveKitException(SaveErrorCode.SIZE_LIMIT_EXCEEDED)
            }
            if (++totalEntries[0] > maxEntries) {
                throw SaveKitException(SaveErrorCode.SIZE_LIMIT_EXCEEDED)
            }
            val name = validateSafQueriedEntryStrict(child)
            if (!seenNames.add(name)) {
                throw SaveKitException(SaveErrorCode.IO_ERROR)
            }
            named += name to child
            true
        }
        named.sortBy { it.first }
        for ((name, child) in named) {
            val rel = if (prefix.isEmpty()) name else "$prefix/$name"
            val (_, childDoc) = corroborateSafEntryAndBackingDocStrict(child)
            if (child.isDirectory) {
                out += rel
                collectSafDirectoryRelPaths(
                    safDir = childDoc,
                    maxDepth = maxDepth,
                    prefix = rel,
                    currentSegmentDepth = currentSegmentDepth + 1,
                    out = out,
                    maxEntries = maxEntries,
                    totalEntries = totalEntries,
                    treeUri = treeUri,
                )
            }
        }
        return out
    }

    private fun computeSafDirectoryInventory(
        safDir: DocumentFile,
        maxDepth: Int,
        prefix: String = "",
        currentSegmentDepth: Int = 1,
        out: LinkedHashMap<String, FileDigestEntry> = LinkedHashMap(),
        maxEntries: Int = MAX_SAVE_TREE_ENTRIES,
        totalEntries: IntArray = IntArray(1),
        treeUri: Uri? = null,
    ): Map<String, FileDigestEntry> {
        val named = ArrayList<Pair<String, SafQueriedEntry>>()
        val seenNames = HashSet<String>()
        streamSafChildrenStrict(safDir, treeUri = treeUri) { child ->
            if (currentSegmentDepth > maxDepth) {
                throw SaveKitException(SaveErrorCode.SIZE_LIMIT_EXCEEDED)
            }
            if (++totalEntries[0] > maxEntries) {
                throw SaveKitException(SaveErrorCode.SIZE_LIMIT_EXCEEDED)
            }
            val name = validateSafQueriedEntryStrict(child)
            if (!seenNames.add(name)) {
                throw SaveKitException(SaveErrorCode.IO_ERROR)
            }
            named += name to child
            true
        }
        named.sortBy { it.first }
        for ((name, child) in named) {
            val rel = if (prefix.isEmpty()) name else "$prefix/$name"
            val (_, childDoc) = corroborateSafEntryAndBackingDocStrict(child)
            if (child.isDirectory) {
                computeSafDirectoryInventory(
                    safDir = childDoc,
                    maxDepth = maxDepth,
                    prefix = rel,
                    currentSegmentDepth = currentSegmentDepth + 1,
                    out = out,
                    maxEntries = maxEntries,
                    totalEntries = totalEntries,
                    treeUri = treeUri,
                )
            } else if (child.isFile) {
                out[rel] = computeSafDocDigest(childDoc, maxBytes = MAX_PAYLOAD_EXPORT_BYTES)
            } else {
                throw SaveKitException(SaveErrorCode.IO_ERROR)
            }
        }
        return out
    }

    internal fun writeLocalFileToSafDir(
        localFile: File,
        safDir: DocumentFile,
        fileName: String,
        treeUri: Uri? = null,
    ): FileDigestEntry {
        val exactFileName = validateUsbExportSegmentExact(fileName)
        val expectedDigest = computeFileDigest(localFile)
        val tmpName = newFixedSafStagingFileName(isBackup = false)
        val bakName = newFixedSafStagingFileName(isBackup = true)
        val ownedStagingNames = setOf(tmpName, bakName)
        val (preTargetEntry, preRegularCount) = findSafDirectChildWithRegularCountStrict(
            parent = safDir,
            exactName = exactFileName,
            treeUri = treeUri,
            ownedStagingNames = ownedStagingNames,
        )
        if (preTargetEntry == null && preRegularCount >= MAX_SAVE_TREE_ENTRIES) {
            throw SaveKitException(SaveErrorCode.SIZE_LIMIT_EXCEEDED)
        }
        findSafDirectChildEntryStrictOrNull(
            parent = safDir,
            exactName = tmpName,
            treeUri = treeUri,
            ownedStagingNames = ownedStagingNames,
        )?.let { staleTmp ->
            if (!deleteSafConfirmedFileStrict(staleTmp)) {
                throw SaveKitException(SaveErrorCode.IO_ERROR)
            }
        }

        val tmpDoc = createSafBinaryFileExact(safDir, tmpName)
            ?: throw SaveKitException(SaveErrorCode.IO_ERROR)
        var promoted = false
        var promotedDoc: DocumentFile? = null
        var localOrigBackupRoot: Path? = null
        try {
            writeLocalFileToSafDocVerified(localFile, tmpDoc, expectedDigest)
            val (existingOldEntry, currentRegularCount) = findSafDirectChildWithRegularCountStrict(
                parent = safDir,
                exactName = exactFileName,
                treeUri = treeUri,
                ownedStagingNames = ownedStagingNames,
            )
            val isReplacingExisting = existingOldEntry != null
            if (!isReplacingExisting && currentRegularCount >= MAX_SAVE_TREE_ENTRIES) {
                throw SaveKitException(SaveErrorCode.SIZE_LIMIT_EXCEEDED)
            }
            if (existingOldEntry != null) {
                val (_, existingOldDoc) = corroborateSafEntryAndBackingDocStrict(existingOldEntry)
                if (existingOldEntry.isDirectory) {
                    if (!deleteSafTreeRecursive(existingOldDoc, expectedDirEntry = existingOldEntry, treeUri = treeUri)) {
                        throw SaveKitException(SaveErrorCode.IO_ERROR)
                    }
                } else if (existingOldEntry.isFile) {
                    val backupRoot = Files.createTempDirectory(workStagingRoot("saf_file_bak").toPath(), "fbak_")
                    localOrigBackupRoot = backupRoot
                    val localOrigFile = File(backupRoot.toFile(), "orig.bin")
                    copySafDocToFileBounded(existingOldDoc, localOrigFile, maxBytes = MAX_PAYLOAD_EXPORT_BYTES)
                    val origDigest = computeFileDigest(localOrigFile)

                    val movedToBak = safDocRenamer(existingOldDoc, bakName)
                    val bakEntry = if (movedToBak) {
                        findSafDirectChildEntryStrictOrNull(
                            parent = safDir,
                            exactName = bakName,
                            treeUri = treeUri,
                            ownedStagingNames = ownedStagingNames,
                        )?.takeIf { it.isFile && !it.isDirectory }
                    } else {
                        null
                    }
                    if (movedToBak && bakEntry != null) {
                        val (_, bakDoc) = corroborateSafEntryAndBackingDocStrict(bakEntry)
                        val renamedOk = safDocRenamer(tmpDoc, exactFileName)
                        val promotedEntry = if (renamedOk) {
                            findSafDirectChildEntryStrictOrNull(
                                parent = safDir,
                                exactName = exactFileName,
                                treeUri = treeUri,
                                ownedStagingNames = ownedStagingNames,
                            )?.takeIf { it.isFile && !it.isDirectory }
                        } else {
                            null
                        }
                        val verifiedOk = promotedEntry != null && runCatchingCancellable {
                            val (_, promotedDoc) = corroborateSafEntryAndBackingDocStrict(promotedEntry)
                            computeSafDocDigest(promotedDoc, maxBytes = expectedDigest.sizeBytes + 1L) == expectedDigest
                        }.getOrDefault(false)
                        if (verifiedOk) {
                            promoted = true
                            deleteSafAuxiliaryStrictOrThrow(
                                safDir = safDir,
                                auxEntry = bakEntry,
                                auxName = bakName,
                                treeUri = treeUri,
                                ownedStagingNames = ownedStagingNames,
                                auxDoc = bakDoc,
                            )
                        } else {
                            runCatchingCancellable {
                                findSafDirectChildEntryStrictOrNull(
                                    parent = safDir,
                                    exactName = exactFileName,
                                    treeUri = treeUri,
                                    ownedStagingNames = ownedStagingNames,
                                )?.let { partial ->
                                    if (partial.isDirectory) {
                                        val (_, partialDir) = corroborateSafEntryAndBackingDocStrict(partial)
                                        deleteSafTreeRecursive(partialDir, expectedDirEntry = partial, treeUri = treeUri)
                                    } else {
                                        deleteSafConfirmedFileStrict(partial)
                                    }
                                }
                            }
                            val movedBack = safDocRenamer(bakDoc, exactFileName)
                            val restoredEntry = if (movedBack) {
                                findSafDirectChildEntryStrictOrNull(
                                    parent = safDir,
                                    exactName = exactFileName,
                                    treeUri = treeUri,
                                    ownedStagingNames = ownedStagingNames,
                                )?.takeIf { it.isFile && !it.isDirectory }
                            } else {
                                null
                            }
                            val restoredByRename = restoredEntry != null && runCatchingCancellable {
                                val (_, restoredDoc) = corroborateSafEntryAndBackingDocStrict(restoredEntry)
                                computeSafDocDigest(restoredDoc, maxBytes = origDigest.sizeBytes + 1L) == origDigest
                            }.getOrDefault(false)
                            if (!restoredByRename) {
                                val restoredFromLocal = restoreSafFileFromLocalBackupQuietly(
                                    safDir = safDir,
                                    fileName = exactFileName,
                                    localOrigFile = localOrigFile,
                                    origDigest = origDigest,
                                    treeUri = treeUri,
                                    ownedStagingNames = ownedStagingNames,
                                )
                                if (restoredFromLocal) {
                                    runCatchingCancellable {
                                        findSafDirectChildEntryStrictOrNull(
                                            parent = safDir,
                                            exactName = bakName,
                                            treeUri = treeUri,
                                            ownedStagingNames = ownedStagingNames,
                                        )?.let { deleteSafConfirmedFileStrict(it) }
                                    }
                                }
                            }
                            throw SaveKitException(SaveErrorCode.IO_ERROR)
                        }
                    } else if (movedToBak) {
                        restoreSafFileFromLocalBackupQuietly(
                            safDir = safDir,
                            fileName = exactFileName,
                            localOrigFile = localOrigFile,
                            origDigest = origDigest,
                            treeUri = treeUri,
                            ownedStagingNames = ownedStagingNames,
                        )
                        throw SaveKitException(SaveErrorCode.IO_ERROR)
                    } else {
                        // Provedor SAF sem suporte a renameTo: backup local verificado antes de remover o original.
                        if (!deleteSafConfirmedFileStrict(existingOldEntry)) {
                            throw SaveKitException(SaveErrorCode.IO_ERROR)
                        }
                        try {
                            promotedDoc = promoteSafTempOrCopyFallback(
                                localFile = localFile,
                                safDir = safDir,
                                tmpDoc = tmpDoc,
                                tmpName = tmpName,
                                fileName = exactFileName,
                                expectedDigest = expectedDigest,
                                isReplacingExisting = true,
                                treeUri = treeUri,
                                ownedStagingNames = ownedStagingNames,
                            )
                            promoted = promotedDoc != null
                        } catch (promoteErr: Throwable) {
                            restoreSafFileFromLocalBackupQuietly(
                                safDir = safDir,
                                fileName = exactFileName,
                                localOrigFile = localOrigFile,
                                origDigest = origDigest,
                                treeUri = treeUri,
                                ownedStagingNames = ownedStagingNames,
                            )
                            throw promoteErr
                        }
                    }
                } else {
                    throw SaveKitException(SaveErrorCode.IO_ERROR)
                }
            }
            if (!promoted) {
                promotedDoc = promoteSafTempOrCopyFallback(
                    localFile = localFile,
                    safDir = safDir,
                    tmpDoc = tmpDoc,
                    tmpName = tmpName,
                    fileName = exactFileName,
                    expectedDigest = expectedDigest,
                    isReplacingExisting = isReplacingExisting,
                    treeUri = treeUri,
                    ownedStagingNames = ownedStagingNames,
                )
                promoted = promotedDoc != null
            }
            try {
                val finalEntry = findSafDirectChildEntryStrictOrNull(
                    parent = safDir,
                    exactName = exactFileName,
                    treeUri = treeUri,
                    ownedStagingNames = ownedStagingNames,
                )?.takeIf { it.isFile && !it.isDirectory }
                    ?: throw SaveKitException(SaveErrorCode.IO_ERROR)
                val (_, finalDoc) = corroborateSafEntryAndBackingDocStrict(finalEntry)
                val finalDigest = computeSafDocDigest(finalDoc, maxBytes = expectedDigest.sizeBytes + 1L)
                if (finalDigest != expectedDigest) {
                    throw SaveKitException(SaveErrorCode.INTEGRITY_FAILED)
                }
                return expectedDigest
            } catch (err: SaveKitException) {
                if (!isReplacingExisting && err.code == SaveErrorCode.SIZE_LIMIT_EXCEEDED) {
                    val docsToCleanup = buildList {
                        promotedDoc?.let { add(it) }
                        if (tmpDoc !== promotedDoc) add(tmpDoc)
                    }
                    for (doc in docsToCleanup) {
                        if (runCatchingCancellable {
                                doc.exists() && doc.isFile && !doc.isDirectory && doc.name == exactFileName
                            }.getOrDefault(false)
                        ) {
                            runCatchingCancellable { safDocDeleter(doc) }
                        }
                    }
                }
                throw err
            }
        } finally {
            try {
                if (!promoted) {
                    try {
                        runCatchingCancellable {
                            findSafDirectChildEntryStrictOrNull(
                                parent = safDir,
                                exactName = tmpName,
                                treeUri = treeUri,
                                ownedStagingNames = ownedStagingNames,
                            )?.let { deleteSafConfirmedFileStrict(it) }
                        }
                    } finally {
                        if (runCatchingCancellable {
                                tmpDoc.exists() && tmpDoc.isFile && !tmpDoc.isDirectory && tmpDoc.name == tmpName
                            }.getOrDefault(false)
                        ) {
                            runCatchingCancellable { safDocDeleter(tmpDoc) }
                        }
                    }
                }
            } finally {
                deleteTreeQuietly(localOrigBackupRoot)
            }
        }
    }

    private fun restoreSafFileFromLocalBackupQuietly(
        safDir: DocumentFile,
        fileName: String,
        localOrigFile: File,
        origDigest: FileDigestEntry,
        treeUri: Uri? = null,
        ownedStagingNames: Set<String> = emptySet(),
    ): Boolean = runCatchingCancellable {
        val exactFileName = validateUsbExportSegmentExact(fileName)
        findSafDirectChildEntryStrictOrNull(
            parent = safDir,
            exactName = exactFileName,
            treeUri = treeUri,
            ownedStagingNames = ownedStagingNames,
        )?.let { existing ->
            if (!deleteSafConfirmedFileStrict(existing)) return@runCatchingCancellable false
        }
        val restoredDoc = createSafBinaryFileExact(safDir, exactFileName) ?: return@runCatchingCancellable false
        writeLocalFileToSafDocVerified(localOrigFile, restoredDoc, origDigest)
        val verifiedEntry = findSafDirectChildEntryStrictOrNull(
            parent = safDir,
            exactName = exactFileName,
            treeUri = treeUri,
            ownedStagingNames = ownedStagingNames,
        )?.takeIf { it.isFile && !it.isDirectory }
            ?: return@runCatchingCancellable false
        val (_, verifiedDoc) = corroborateSafEntryAndBackingDocStrict(verifiedEntry)
        computeSafDocDigest(verifiedDoc, maxBytes = origDigest.sizeBytes + 1L) == origDigest
    }.getOrDefault(false)

    private fun promoteSafTempOrCopyFallback(
        localFile: File,
        safDir: DocumentFile,
        tmpDoc: DocumentFile,
        tmpName: String,
        fileName: String,
        expectedDigest: FileDigestEntry,
        isReplacingExisting: Boolean,
        treeUri: Uri? = null,
        ownedStagingNames: Set<String> = emptySet(),
    ): DocumentFile? {
        val exactFileName = validateUsbExportSegmentExact(fileName)
        if (safDocRenamer(tmpDoc, exactFileName)) {
            val postRenameEntry = if (!isReplacingExisting) {
                try {
                    findSafDirectChildWithRegularCountStrict(
                        parent = safDir,
                        exactName = exactFileName,
                        treeUri = treeUri,
                        ownedStagingNames = ownedStagingNames,
                    ).first
                } catch (err: SaveKitException) {
                    if (err.code == SaveErrorCode.SIZE_LIMIT_EXCEEDED) {
                        if (runCatchingCancellable {
                                tmpDoc.exists() && tmpDoc.isFile && !tmpDoc.isDirectory && tmpDoc.name == exactFileName
                            }.getOrDefault(false)
                        ) {
                            runCatchingCancellable { safDocDeleter(tmpDoc) }
                        }
                    }
                    throw err
                }
            } else {
                findSafDirectChildEntryStrictOrNull(
                    parent = safDir,
                    exactName = exactFileName,
                    treeUri = treeUri,
                    ownedStagingNames = ownedStagingNames,
                )
            }
            if (postRenameEntry?.let { it.isFile && !it.isDirectory } == true) {
                return runCatchingCancellable { postRenameEntry.resolveDocumentFile() }.getOrNull() ?: tmpDoc
            }
        }
        val (fallbackTarget, fallbackRegularCount) = findSafDirectChildWithRegularCountStrict(
            parent = safDir,
            exactName = exactFileName,
            treeUri = treeUri,
            ownedStagingNames = ownedStagingNames,
        )
        if (fallbackTarget == null && fallbackRegularCount >= MAX_SAVE_TREE_ENTRIES) {
            throw SaveKitException(SaveErrorCode.SIZE_LIMIT_EXCEEDED)
        }
        val finalDoc = createSafBinaryFileExact(safDir, exactFileName)
            ?: throw SaveKitException(SaveErrorCode.IO_ERROR)
        try {
            writeLocalFileToSafDocVerified(localFile, finalDoc, expectedDigest)
            if (!isReplacingExisting) {
                findSafDirectChildWithRegularCountStrict(
                    parent = safDir,
                    exactName = exactFileName,
                    treeUri = treeUri,
                    ownedStagingNames = ownedStagingNames,
                )
            }
            deleteSafAuxiliaryStrictOrThrow(
                safDir = safDir,
                auxEntry = null,
                auxName = tmpName,
                treeUri = treeUri,
                ownedStagingNames = ownedStagingNames,
                auxDoc = tmpDoc,
            )
        } catch (err: Throwable) {
            if (!isReplacingExisting &&
                runCatchingCancellable {
                    finalDoc.exists() && finalDoc.isFile && !finalDoc.isDirectory && finalDoc.name == exactFileName
                }.getOrDefault(false)
            ) {
                runCatchingCancellable { safDocDeleter(finalDoc) }
            }
            throw err
        }
        return finalDoc
    }

    private fun deleteSafConfirmedFileStrict(entry: SafQueriedEntry): Boolean =
        Companion.deleteSafConfirmedFileStrict(entry, safDocDeleter)

    private fun deleteSafAuxiliaryStrictOrThrow(
        safDir: DocumentFile,
        auxEntry: SafQueriedEntry?,
        auxName: String,
        treeUri: Uri? = null,
        ownedStagingNames: Set<String> = emptySet(),
        auxDoc: DocumentFile? = null,
    ) {
        val entry = auxEntry
            ?: findSafDirectChildEntryStrictOrNull(
                parent = safDir,
                exactName = auxName,
                treeUri = treeUri,
                ownedStagingNames = ownedStagingNames,
            )
        if (entry == null) {
            if (auxDoc != null && runCatchingCancellable { auxDoc.exists() }.getOrDefault(false)) {
                val deletedDoc = runCatchingCancellable { safDocDeleter(auxDoc) }.getOrDefault(false)
                if (!deletedDoc || runCatchingCancellable { auxDoc.exists() }.getOrDefault(true)) {
                    throw SaveKitException(SaveErrorCode.IO_ERROR)
                }
            }
            return
        }
        val entryDoc = runCatchingCancellable { entry.resolveDocumentFile() }.getOrNull()
        val deleted = deleteSafConfirmedFileStrict(entry)
        val stillPresent = findSafDirectChildEntryStrictOrNull(
            parent = safDir,
            exactName = auxName,
            treeUri = treeUri,
            ownedStagingNames = ownedStagingNames,
        ) != null
        val stillExists =
            (auxDoc != null && runCatchingCancellable { auxDoc.exists() }.getOrDefault(true)) ||
                (entryDoc != null && runCatchingCancellable { entryDoc.exists() }.getOrDefault(true))
        if (!deleted || stillPresent || stillExists) {
            throw SaveKitException(SaveErrorCode.IO_ERROR)
        }
    }

    private fun createSafBinaryFileExact(safDir: DocumentFile, exactName: String): DocumentFile? {
        validateSafSingleSegmentExact(exactName)
        val created = safFileCreator(safDir, "application/octet-stream", exactName) ?: return null
        val actualName = runCatchingCancellable { created.name }.getOrNull()
        if (actualName != exactName) {
            runCatchingCancellable { safDocDeleter(created) }
            throw SaveKitException(SaveErrorCode.IO_ERROR)
        }
        return created
    }

    private fun writeLocalFileToSafDocVerified(
        localFile: File,
        destDoc: DocumentFile,
        expectedDigest: FileDigestEntry,
    ) {
        safDocOutputOpener(context, destDoc)?.use { out ->
            Files.newInputStream(localFile.toPath(), LinkOption.NOFOLLOW_LINKS).buffered().use { input ->
                input.copyTo(out, 65_536)
            }
            out.flush()
            (out as? FileOutputStream)?.let { fos ->
                runCatchingCancellable { fos.fd.sync() }
            }
        } ?: throw SaveKitException(SaveErrorCode.IO_ERROR)

        val actual = computeSafDocDigest(destDoc, maxBytes = expectedDigest.sizeBytes + 1L)
        if (actual != expectedDigest) {
            throw SaveKitException(SaveErrorCode.INTEGRITY_FAILED)
        }
    }

    private fun computeSafDocDigest(doc: DocumentFile, maxBytes: Long): FileDigestEntry {
        val digest = MessageDigest.getInstance("SHA-256")
        var total = 0L
        safDocInputOpener(context, doc)?.use { input ->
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
        val tmp = File(parent, newFixedSafStagingFileName(isBackup = false))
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
        requiresConsoleSession: Boolean = false,
        block: PkgTaskBlock<T>,
    ): T = taskCoordinator.run(
        source = "Save Tools",
        title = sanitizeInternalStoragePaths(title),
        detail = sanitizeInternalStoragePaths(detail),
        stage = stage,
        totalBytes = totalBytes,
        outputPath = sanitizeInternalStoragePaths(outputPath),
        requiresConsoleSession = requiresConsoleSession,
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

    private suspend fun persistPreferencesSafely(action: suspend () -> Unit): Boolean =
        runCatchingCancellable {
            action()
        }.fold(
            onSuccess = { true },
            onFailure = {
                emitSnackbar(str(R.string.preferences_save_failed))
                false
            },
        )

    internal suspend fun persistPreferencesSafelyForTest(action: suspend () -> Unit): Boolean =
        persistPreferencesSafely(action)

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
        stringResolver(resId, args)

    // -------------------------------------------------------------------------
    // Helpers Internos da Biblioteca de Dados Salvos (Seção 5.12)
    // -------------------------------------------------------------------------

    private enum class BatchItemVerifyOutcome {
        VERIFIED_OK,
        INCOMPLETE_MISSING_KEY,
        FAILED,
    }

    private fun localLibraryRootKey(cleanDir: File): String =
        "$PREF_LIBRARY_DIR_PREFIX${normalizeTrustedStoragePrefix(cleanDir).absolutePath}"

    private fun safLibraryRootKey(safKey: String): String =
        "$PREF_LIBRARY_SAF_PREFIX${safKey.trim()}"

    private fun currentCommittedLibraryRootKey(lib: SaveLibraryStateUi): String? =
        lib.committedRootKey?.takeIf { it.isNotEmpty() } ?: when {
            lib.localRootDir != null -> localLibraryRootKey(lib.localRootDir)
            !lib.safRootKey.isNullOrBlank() -> safLibraryRootKey(lib.safRootKey)
            lib.safRootTreeUri != null -> safLibraryRootKey(lib.safRootTreeUri.toString())
            else -> null
        }

    private fun matchesCommittedLibraryItemIdentity(
        committed: SaveLibraryItemUi,
        candidate: SaveLibraryItemUi,
    ): Boolean {
        val committedPath = committed.localDir?.let(::normalizeTrustedStoragePrefix)?.path
        val candidatePath = candidate.localDir?.let(::normalizeTrustedStoragePrefix)?.path
        return committed.id == candidate.id &&
            committed.folderName == candidate.folderName &&
            committed.sourceRootKey == candidate.sourceRootKey &&
            committed.scanGeneration == candidate.scanGeneration &&
            committedPath == candidatePath &&
            committed.safSaveDirUri == candidate.safSaveDirUri &&
            committed.documentUriString == candidate.documentUriString &&
            committed.safRelativeSegments == candidate.safRelativeSegments &&
            committed.sfoFileName == candidate.sfoFileName &&
            committed.pfdFileName == candidate.pfdFileName &&
            committed.hasPfd == candidate.hasPfd
    }

    private fun requireMatchingCommittedLibraryRoot(item: SaveLibraryItemUi): SaveLibraryStateUi {
        val lib = _session.value.library
        val activeRootKey = currentCommittedLibraryRootKey(lib)
        if (!lib.isLoaded ||
            lib.isScanning ||
            activeRootKey.isNullOrEmpty() ||
            item.sourceRootKey.isEmpty() ||
            item.sourceRootKey != activeRootKey ||
            lib.committedScanGeneration <= 0L ||
            item.scanGeneration != lib.committedScanGeneration
        ) {
            throw SaveKitException(SaveErrorCode.FILE_IDENTITY_MISMATCH)
        }
        val committedItem = lib.items.firstOrNull { it.id == item.id }
            ?: throw SaveKitException(SaveErrorCode.FILE_IDENTITY_MISMATCH)
        if (!matchesCommittedLibraryItemIdentity(committedItem, item)) {
            throw SaveKitException(SaveErrorCode.FILE_IDENTITY_MISMATCH)
        }
        return lib
    }

    private fun resolveVerifiedLocalLibraryItemDir(
        lib: SaveLibraryStateUi,
        item: SaveLibraryItemUi,
    ): File {
        if (currentCommittedLibraryRootKey(lib) != item.sourceRootKey ||
            lib.committedScanGeneration <= 0L ||
            lib.committedScanGeneration != item.scanGeneration
        ) {
            throw SaveKitException(SaveErrorCode.FILE_IDENTITY_MISMATCH)
        }
        val rootDir = lib.localRootDir?.let(::normalizeTrustedStoragePrefix)
            ?: throw SaveKitException(SaveErrorCode.FILE_IDENTITY_MISMATCH)
        val rootPath = SavePathSafety.requireSafePath(rootDir)
        val target = item.localDir?.let(::normalizeTrustedStoragePrefix)
            ?: throw SaveKitException(SaveErrorCode.INVALID_INPUT)
        val targetPath = SavePathSafety.requireSafePath(target)
        if (!Files.isDirectory(targetPath, LinkOption.NOFOLLOW_LINKS)) {
            throw SaveKitException(SaveErrorCode.FILE_IDENTITY_MISMATCH)
        }
        if (targetPath != rootPath && !targetPath.startsWith(rootPath)) {
            throw SaveKitException(SaveErrorCode.FILE_IDENTITY_MISMATCH)
        }
        if (target.name != item.folderName) {
            throw SaveKitException(SaveErrorCode.FILE_IDENTITY_MISMATCH)
        }
        val sfoNow = resolveCaseAwareSaveFile(target, item.sfoFileName, SavePfdEngine.SFO_FILE_NAME)
            ?: throw SaveKitException(SaveErrorCode.FILE_IDENTITY_MISMATCH)
        if (sfoNow.name != item.sfoFileName) {
            throw SaveKitException(SaveErrorCode.FILE_IDENTITY_MISMATCH)
        }
        val pfdNow = resolveCaseAwareSaveFile(target, item.pfdFileName, SavePfdEngine.PFD_FILE_NAME)
        if (item.hasPfd) {
            if (pfdNow == null || (item.pfdFileName != null && pfdNow.name != item.pfdFileName)) {
                throw SaveKitException(SaveErrorCode.FILE_IDENTITY_MISMATCH)
            }
        } else if (pfdNow != null) {
            throw SaveKitException(SaveErrorCode.FILE_IDENTITY_MISMATCH)
        }
        return target
    }

    private fun resolveVerifiedSafLibraryItemDoc(
        lib: SaveLibraryStateUi,
        item: SaveLibraryItemUi,
    ): Pair<DocumentFile, String> {
        if (lib.localRootDir != null ||
            currentCommittedLibraryRootKey(lib) != item.sourceRootKey ||
            lib.committedScanGeneration <= 0L ||
            lib.committedScanGeneration != item.scanGeneration
        ) {
            throw SaveKitException(SaveErrorCode.FILE_IDENTITY_MISMATCH)
        }
        val rootUri = lib.safRootTreeUri
        val rootKey = lib.safRootKey ?: rootUri?.toString()
            ?: throw SaveKitException(SaveErrorCode.FILE_IDENTITY_MISMATCH)
        if (safLibraryRootKey(rootKey) != item.sourceRootKey) {
            throw SaveKitException(SaveErrorCode.FILE_IDENTITY_MISMATCH)
        }
        val rootDoc = resolveSafTree(rootUri, rootKey)
            ?: throw SaveKitException(SaveErrorCode.IO_ERROR)
        val expectedUriStr = item.documentUriString?.trim()?.takeIf { it.isNotEmpty() }
            ?: item.safSaveDirUri?.toString()?.trim()?.takeIf { it.isNotEmpty() }
        if (ANDROID_URI_RUNTIME_ACTIVE && expectedUriStr == null) {
            throw SaveKitException(SaveErrorCode.FILE_IDENTITY_MISMATCH)
        }

        val (saveDoc, matchedEntryUriStr) = if (item.safRelativeSegments.isNotEmpty()) {
            val leafName = validateSafSingleSegmentExact(item.safRelativeSegments.last())
            if (leafName != item.folderName) {
                throw SaveKitException(SaveErrorCode.FILE_IDENTITY_MISMATCH)
            }
            val parentSegments = item.safRelativeSegments.dropLast(1)
            val parentDoc = if (parentSegments.isEmpty()) {
                rootDoc
            } else {
                findSafSubpathStrictSingleOrNull(rootDoc, parentSegments, treeUri = rootUri)
                    ?: throw SaveKitException(SaveErrorCode.FILE_IDENTITY_MISMATCH)
            }
            val matchesByName = ArrayList<SafQueriedEntry>(2)
            var parentChildCount = 0
            streamSafChildrenStrict(parentDoc, treeUri = rootUri) { child ->
                if (++parentChildCount > MAX_SAVE_TREE_ENTRIES) {
                    throw SaveKitException(SaveErrorCode.SIZE_LIMIT_EXCEEDED)
                }
                val cname = validateSafQueriedEntryStrict(child)
                if (cname == leafName) {
                    if (!child.isDirectory) {
                        throw SaveKitException(SaveErrorCode.FILE_IDENTITY_MISMATCH)
                    }
                    matchesByName += child
                }
                true
            }
            if (matchesByName.isEmpty()) {
                throw SaveKitException(SaveErrorCode.FILE_IDENTITY_MISMATCH)
            }
            val chosenEntry = if (expectedUriStr != null) {
                if (matchesByName.any { it.effectiveUriString.isNullOrBlank() }) {
                    throw SaveKitException(SaveErrorCode.FILE_IDENTITY_MISMATCH)
                }
                val uriHits = matchesByName.filter { it.effectiveUriString == expectedUriStr }
                if (uriHits.size != 1) {
                    throw SaveKitException(SaveErrorCode.FILE_IDENTITY_MISMATCH)
                }
                uriHits.single()
            } else {
                if (matchesByName.size != 1 || matchesByName.any { !it.effectiveUriString.isNullOrBlank() }) {
                    throw SaveKitException(SaveErrorCode.FILE_IDENTITY_MISMATCH)
                }
                matchesByName.single()
            }
            val resolvedDoc = chosenEntry.resolveDocumentFile()
                ?: throw SaveKitException(SaveErrorCode.FILE_IDENTITY_MISMATCH)
            resolvedDoc to chosenEntry.effectiveUriString
        } else {
            val rootUriActualStr = runCatching { rootDoc.uri?.toString() }.getOrNull()?.trim()?.takeIf { it.isNotEmpty() }
            if (expectedUriStr != rootUriActualStr) {
                throw SaveKitException(SaveErrorCode.FILE_IDENTITY_MISMATCH)
            }
            rootDoc to rootUriActualStr
        }

        if (!saveDoc.isDirectory) {
            throw SaveKitException(SaveErrorCode.FILE_IDENTITY_MISMATCH)
        }
        if (item.safRelativeSegments.isNotEmpty() && saveDoc.name != item.folderName) {
            throw SaveKitException(SaveErrorCode.FILE_IDENTITY_MISMATCH)
        }
        val actualUri = runCatching { saveDoc.uri }.getOrNull()
        if (item.safSaveDirUri != null && actualUri != null && actualUri != item.safSaveDirUri) {
            throw SaveKitException(SaveErrorCode.FILE_IDENTITY_MISMATCH)
        }
        if (expectedUriStr != matchedEntryUriStr) {
            throw SaveKitException(SaveErrorCode.FILE_IDENTITY_MISMATCH)
        }

        val sfoCandidates = ArrayList<SafQueriedEntry>(2)
        val pfdCandidates = ArrayList<SafQueriedEntry>(2)
        var saveChildCount = 0
        streamSafChildrenStrict(saveDoc, treeUri = rootUri) { child ->
            if (++saveChildCount > MAX_SAVE_TREE_ENTRIES) {
                throw SaveKitException(SaveErrorCode.SIZE_LIMIT_EXCEEDED)
            }
            val cname = validateSafQueriedEntryStrict(child)
            if (cname.equals(SavePfdEngine.SFO_FILE_NAME, ignoreCase = true)) {
                sfoCandidates += child
            }
            if (cname.equals(SavePfdEngine.PFD_FILE_NAME, ignoreCase = true)) {
                pfdCandidates += child
            }
            true
        }
        if (sfoCandidates.size != 1) {
            throw SaveKitException(SaveErrorCode.FILE_IDENTITY_MISMATCH)
        }
        val sfoEntry = sfoCandidates.single()
        if (!sfoEntry.isFile || sfoEntry.name != item.sfoFileName) {
            throw SaveKitException(SaveErrorCode.FILE_IDENTITY_MISMATCH)
        }
        if (item.hasPfd) {
            val expectedPfdName = item.pfdFileName ?: SavePfdEngine.PFD_FILE_NAME
            if (pfdCandidates.size != 1) {
                throw SaveKitException(SaveErrorCode.FILE_IDENTITY_MISMATCH)
            }
            val pfdEntry = pfdCandidates.single()
            if (!pfdEntry.isFile || pfdEntry.name != expectedPfdName) {
                throw SaveKitException(SaveErrorCode.FILE_IDENTITY_MISMATCH)
            }
        } else if (pfdCandidates.isNotEmpty()) {
            throw SaveKitException(SaveErrorCode.FILE_IDENTITY_MISMATCH)
        }
        return saveDoc to rootKey
    }

    private fun formatSafTargetIdentity(
        rootKey: String,
        saveDoc: DocumentFile,
        item: SaveLibraryItemUi,
    ): String {
        val docUri = item.documentUriString?.trim()?.takeIf { it.isNotEmpty() }
            ?: runCatching { saveDoc.uri?.toString() }.getOrNull()?.trim()?.takeIf { it.isNotEmpty() }
        val rel = item.safRelativeSegments.joinToString("/").ifBlank { item.folderName }
        val raw = when {
            docUri != null && docUri != rootKey -> docUri
            docUri != null && rel.isNotEmpty() -> "${docUri.trimEnd('/')}/$rel"
            docUri != null -> docUri
            rel.isNotEmpty() -> "${rootKey.trimEnd('/')}/$rel"
            else -> rootKey
        }
        return sanitizeInternalStoragePaths(raw)
    }

    private fun resolveCaseAwareSaveFile(
        dir: File,
        preferredExactName: String?,
        canonicalName: String,
    ): File? = resolveCaseAwareSaveFileOnDisk(
        dir = dir,
        preferredExactName = preferredExactName,
        canonicalName = canonicalName,
    )

    private fun clearLibraryThumbnailCache() {
        synchronized(libraryThumbLock) {
            libraryThumbnailCache.clear()
        }
    }

    private fun restorePersistedSaveLibraryOnInit() {
        val raw = preferencesStore.preferences.value.lastSaveLibraryUriOrPath?.trim().orEmpty()
        if (raw.isEmpty()) return
        when {
            raw.startsWith(PREF_LIBRARY_DIR_PREFIX) -> {
                val pathPart = raw.removePrefix(PREF_LIBRARY_DIR_PREFIX).trim()
                if (pathPart.isNotEmpty()) {
                    val candidate = normalizeTrustedStoragePrefix(File(pathPart))
                    launchLocalSaveLibraryScan(
                        dir = candidate,
                        persistPreference = false,
                        preserveControls = false,
                        silentIfMissing = true,
                    )
                }
            }
            raw.startsWith(PREF_LIBRARY_SAF_PREFIX) -> {
                val uriPart = raw.removePrefix(PREF_LIBRARY_SAF_PREFIX).trim()
                if (uriPart.isNotEmpty()) {
                    val parsed = runCatchingCancellable { Uri.parse(uriPart) }.getOrNull()
                    launchSafSaveLibraryScan(
                        treeUri = parsed,
                        safKey = uriPart,
                        persistPreference = false,
                        preserveControls = false,
                        silentIfMissing = true,
                    )
                }
            }
        }
    }

    private fun launchLocalSaveLibraryScan(
        dir: File,
        persistPreference: Boolean,
        preserveControls: Boolean,
        silentIfMissing: Boolean = false,
    ) {
        val cleanDir = normalizeTrustedStoragePrefix(dir)
        val targetRootKey = localLibraryRootKey(cleanDir)
        cancelJobWithSafHooks(libraryScanJob)
        val gen = libraryScanGeneration.incrementAndGet()
        _session.update { state ->
            state.copy(library = state.library.copy(isScanning = true))
        }
        val scanJob = scope.launch(start = CoroutineStart.LAZY) {
            try {
                val scanned = withContext(ioDispatcher) {
                    currentCoroutineContext().ensureActive()
                    if (silentIfMissing) {
                        val safeExists = runCatchingCancellable {
                            val safe = SavePathSafety.requireSafePath(cleanDir)
                            Files.isDirectory(safe, LinkOption.NOFOLLOW_LINKS)
                        }.getOrDefault(false)
                        if (!safeExists) return@withContext null
                    }
                    scanLocalSaveLibraryInternal(cleanDir, targetRootKey, gen)
                }
                if (libraryScanGeneration.get() == gen && scanned != null) {
                    if (persistPreference) {
                        persistPreferencesSafely {
                            preferencesStore.updatePreferences {
                                it.copy(lastSaveLibraryUriOrPath = targetRootKey)
                            }
                        }
                    }
                    if (libraryScanGeneration.get() == gen) {
                        applyScannedLibraryResult(
                            localRootDir = cleanDir,
                            safRootTreeUri = null,
                            safRootKey = null,
                            committedRootKey = targetRootKey,
                            scanGeneration = gen,
                            sourceLabel = scanned.displayLabel,
                            items = scanned.items,
                            truncated = scanned.truncatedAtLimit,
                            preserveSelection = preserveControls,
                        )
                    }
                }
            } catch (ce: CancellationException) {
                throw ce
            } catch (t: Throwable) {
                if (libraryScanGeneration.get() == gen && !silentIfMissing) {
                    emitError(t)
                }
            } finally {
                if (libraryScanGeneration.get() == gen) {
                    _session.update { state ->
                        state.copy(library = state.library.copy(isScanning = false))
                    }
                }
            }
        }
        libraryScanJob = scanJob
        scanJob.start()
    }

    private fun launchSafSaveLibraryScan(
        treeUri: Uri?,
        safKey: String,
        persistPreference: Boolean,
        preserveControls: Boolean,
        silentIfMissing: Boolean = false,
    ) {
        val cleanSafKey = safKey.trim()
        val targetRootKey = safLibraryRootKey(cleanSafKey)
        cancelJobWithSafHooks(libraryScanJob)
        val gen = libraryScanGeneration.incrementAndGet()
        _session.update { state ->
            state.copy(library = state.library.copy(isScanning = true))
        }
        val scanJob = scope.launch(start = CoroutineStart.LAZY) {
            try {
                val scanned = withContext(ioDispatcher) {
                    currentCoroutineContext().ensureActive()
                    if (silentIfMissing) {
                        val exists = runCatchingCancellable { resolveSafTree(treeUri, cleanSafKey) }.getOrNull() != null
                        if (!exists) return@withContext null
                    }
                    scanSafSaveLibraryInternal(treeUri, cleanSafKey, targetRootKey, gen)
                }
                if (libraryScanGeneration.get() == gen && scanned != null) {
                    if (persistPreference) {
                        persistPreferencesSafely {
                            preferencesStore.updatePreferences {
                                it.copy(lastSaveLibraryUriOrPath = targetRootKey)
                            }
                        }
                    }
                    if (libraryScanGeneration.get() == gen) {
                        applyScannedLibraryResult(
                            localRootDir = null,
                            safRootTreeUri = treeUri,
                            safRootKey = cleanSafKey,
                            committedRootKey = targetRootKey,
                            scanGeneration = gen,
                            sourceLabel = scanned.displayLabel,
                            items = scanned.items,
                            truncated = scanned.truncatedAtLimit,
                            preserveSelection = preserveControls,
                        )
                    }
                }
            } catch (ce: CancellationException) {
                throw ce
            } catch (t: Throwable) {
                if (libraryScanGeneration.get() == gen && !silentIfMissing) {
                    emitError(t)
                }
            } finally {
                if (libraryScanGeneration.get() == gen) {
                    _session.update { state ->
                        state.copy(library = state.library.copy(isScanning = false))
                    }
                }
            }
        }
        libraryScanJob = scanJob
        scanJob.start()
    }

    private suspend fun refreshSaveLibrarySuspend(
        expectedSessionGeneration: Long = sessionGeneration.get(),
    ) {
        if (sessionGeneration.get() != expectedSessionGeneration) return
        val currentLib = _session.value.library
        val localDir = currentLib.localRootDir?.let(::normalizeTrustedStoragePrefix)
        val safUri = currentLib.safRootTreeUri
        val safKey = (currentLib.safRootKey ?: safUri?.toString().orEmpty()).trim()
        if (localDir == null && safUri == null && safKey.isEmpty()) return
        if (sessionGeneration.get() != expectedSessionGeneration) return

        cancelJobWithSafHooks(libraryScanJob)
        val gen = libraryScanGeneration.incrementAndGet()
        var markedScanning = false
        _session.update { state ->
            if (sessionGeneration.get() != expectedSessionGeneration) {
                state
            } else {
                markedScanning = true
                state.copy(library = state.library.copy(isScanning = true))
            }
        }
        if (!markedScanning || sessionGeneration.get() != expectedSessionGeneration) {
            if (libraryScanGeneration.get() == gen) {
                _session.update { state ->
                    state.copy(library = state.library.copy(isScanning = false))
                }
            }
            return
        }
        val refreshJob = scope.launch(start = CoroutineStart.LAZY) {
            try {
                if (sessionGeneration.get() != expectedSessionGeneration) return@launch
                if (localDir != null) {
                    val rootKey = localLibraryRootKey(localDir)
                    val scanned = withContext(ioDispatcher) {
                        currentCoroutineContext().ensureActive()
                        if (sessionGeneration.get() != expectedSessionGeneration) return@withContext null
                        scanLocalSaveLibraryInternal(localDir, rootKey, gen)
                    }
                    if (scanned != null &&
                        libraryScanGeneration.get() == gen &&
                        sessionGeneration.get() == expectedSessionGeneration
                    ) {
                        applyScannedLibraryResult(
                            localRootDir = localDir,
                            safRootTreeUri = null,
                            safRootKey = null,
                            committedRootKey = rootKey,
                            scanGeneration = gen,
                            sourceLabel = scanned.displayLabel,
                            items = scanned.items,
                            truncated = scanned.truncatedAtLimit,
                            preserveSelection = true,
                            expectedSessionGeneration = expectedSessionGeneration,
                        )
                    }
                } else {
                    val rootKey = safLibraryRootKey(safKey)
                    val scanned = withContext(ioDispatcher) {
                        currentCoroutineContext().ensureActive()
                        if (sessionGeneration.get() != expectedSessionGeneration) return@withContext null
                        scanSafSaveLibraryInternal(safUri, safKey, rootKey, gen)
                    }
                    if (scanned != null &&
                        libraryScanGeneration.get() == gen &&
                        sessionGeneration.get() == expectedSessionGeneration
                    ) {
                        applyScannedLibraryResult(
                            localRootDir = null,
                            safRootTreeUri = safUri,
                            safRootKey = safKey,
                            committedRootKey = rootKey,
                            scanGeneration = gen,
                            sourceLabel = scanned.displayLabel,
                            items = scanned.items,
                            truncated = scanned.truncatedAtLimit,
                            preserveSelection = true,
                            expectedSessionGeneration = expectedSessionGeneration,
                        )
                    }
                }
            } catch (ce: CancellationException) {
                throw ce
            } catch (t: Throwable) {
                if (libraryScanGeneration.get() == gen && sessionGeneration.get() == expectedSessionGeneration) {
                    emitError(t)
                }
            } finally {
                if (libraryScanGeneration.get() == gen) {
                    _session.update { state ->
                        state.copy(library = state.library.copy(isScanning = false))
                    }
                }
            }
        }
        libraryScanJob = refreshJob
        if (sessionGeneration.get() != expectedSessionGeneration) {
            if (libraryScanJob === refreshJob) libraryScanJob = null
            refreshJob.cancel()
            if (libraryScanGeneration.get() == gen) {
                _session.update { state ->
                    state.copy(library = state.library.copy(isScanning = false))
                }
            }
            return
        }
        refreshJob.start()
        try {
            refreshJob.join()
        } catch (ce: CancellationException) {
            cancelJobWithSafHooks(refreshJob)
            throw ce
        } finally {
            if (libraryScanJob === refreshJob && !refreshJob.isActive) {
                libraryScanJob = null
            }
        }
    }

    private fun applyScannedLibraryResult(
        localRootDir: File?,
        safRootTreeUri: Uri?,
        safRootKey: String?,
        committedRootKey: String,
        scanGeneration: Long,
        sourceLabel: String,
        items: List<SaveLibraryItemUi>,
        truncated: Boolean,
        preserveSelection: Boolean,
        expectedSessionGeneration: Long? = null,
    ) {
        if (expectedSessionGeneration != null && sessionGeneration.get() != expectedSessionGeneration) return
        val validIds = items.mapTo(HashSet(items.size)) { it.id }
        val summary = computeLibrarySummary(items)
        _session.update { state ->
            if (expectedSessionGeneration != null && sessionGeneration.get() != expectedSessionGeneration) {
                return@update state
            }
            val prev = state.library
            val sameRoot = prev.isLoaded && currentCommittedLibraryRootKey(prev) == committedRootKey
            val nextSelection = if (preserveSelection && sameRoot) {
                prev.selectedIds.intersect(validIds)
            } else {
                emptySet()
            }
            val nextVerifyResult = if (sameRoot && prev.committedScanGeneration == scanGeneration) {
                prev.lastBatchVerifyResult
            } else {
                null
            }
            state.copy(
                library = prev.copy(
                    isLoaded = true,
                    isScanning = false,
                    sourceDisplayLabel = sanitizeInternalStoragePaths(sourceLabel),
                    localRootDir = localRootDir,
                    safRootTreeUri = safRootTreeUri,
                    safRootKey = safRootKey,
                    committedRootKey = committedRootKey,
                    committedScanGeneration = scanGeneration,
                    items = items,
                    selectedIds = nextSelection,
                    summary = summary,
                    truncatedAtLimit = truncated,
                    lastBatchVerifyResult = nextVerifyResult,
                ),
            )
        }
    }

    private suspend fun recomputeLibraryKeyStatuses() {
        val currentItems = _session.value.library.items
        if (currentItems.isEmpty()) return
        val recomputedById = withContext(ioDispatcher) {
            val snapshot = saveVault.loadSnapshot()
            try {
                val map = HashMap<String, SaveLibraryKeyStatus>(currentItems.size)
                for (item in currentItems) {
                    currentCoroutineContext().ensureActive()
                    map["${item.sourceRootKey}|${item.id}"] = computeItemKeyStatus(
                        hasPfd = item.hasPfd,
                        isPfdCorrupt = item.isPfdCorrupt,
                        formatKind = item.formatKind,
                        folderName = item.folderName,
                        savedataDirectory = item.savedataDirectory,
                        titleId = item.titleId,
                        protectedFileNames = item.protectedFileNames,
                        snapshot = snapshot,
                    )
                }
                map
            } finally {
                snapshot?.clear()
            }
        }
        _session.update { state ->
            val liveItems = state.library.items
            if (liveItems.isEmpty()) return@update state
            val updatedItems = liveItems.map { item ->
                val updatedStatus = recomputedById["${item.sourceRootKey}|${item.id}"] ?: item.keyStatus
                if (updatedStatus == item.keyStatus) item else item.copy(keyStatus = updatedStatus)
            }
            state.copy(
                library = state.library.copy(
                    items = updatedItems,
                    summary = computeLibrarySummary(updatedItems),
                ),
            )
        }
    }

    private fun selectedLibraryItemsOrdered(): List<SaveLibraryItemUi> {
        val lib = _session.value.library
        if (!lib.isLoaded || lib.isScanning || lib.selectedIds.isEmpty()) return emptyList()
        val activeRootKey = currentCommittedLibraryRootKey(lib) ?: return emptyList()
        val activeScanGen = lib.committedScanGeneration
        if (activeScanGen <= 0L) return emptyList()
        return lib.items.filter { item ->
            item.id in lib.selectedIds &&
                item.sourceRootKey.isNotEmpty() &&
                item.sourceRootKey == activeRootKey &&
                item.scanGeneration == activeScanGen
        }
    }

    private suspend fun <T> withStagedOrLocalLibraryItemDir(
        item: SaveLibraryItemUi,
        block: suspend (File) -> T,
    ): T {
        val activeLib = requireMatchingCommittedLibraryRoot(item)
        if (item.localDir != null) {
            val verifiedLocal = resolveVerifiedLocalLibraryItemDir(activeLib, item)
            return block(verifiedLocal)
        }
        val stageRoot = Files.createTempDirectory(workStagingRoot("saf_batch").toPath(), "batch_in_")
        return try {
            val (saveDoc, _) = resolveVerifiedSafLibraryItemDoc(activeLib, item)
            val sourceSafInv = computeSafDirectoryInventory(
                safDir = saveDoc,
                maxDepth = MAX_SAVE_TREE_DEPTH,
                treeUri = activeLib.safRootTreeUri,
            )
            val sourceSafDirs = collectSafDirectoryRelPaths(
                safDir = saveDoc,
                maxDepth = MAX_SAVE_TREE_DEPTH,
                treeUri = activeLib.safRootTreeUri,
            )
            val stagedDir = File(stageRoot.toFile(), safeStagingFolderName(item.folderName)).apply { mkdirs() }
            copyDocumentTreeToDirBounded(
                tree = saveDoc,
                destDir = stagedDir,
                maxDepth = MAX_SAVE_TREE_DEPTH,
                maxTotalBytes = 128L * 1024L * 1024L,
                treeUri = activeLib.safRootTreeUri,
            )
            verifyExactSafInventory(sourceSafInv, computeDirectoryInventory(stagedDir, maxDepth = MAX_SAVE_TREE_DEPTH))
            if (sourceSafDirs != collectDirectoryRelPathsOnDisk(stagedDir, maxDepth = MAX_SAVE_TREE_DEPTH)) {
                throw SaveKitException(SaveErrorCode.INTEGRITY_FAILED)
            }
            block(stagedDir)
        } finally {
            deleteTreeQuietly(stageRoot)
        }
    }

    private suspend fun mutateSingleLibraryItem(
        item: SaveLibraryItemUi,
        txKind: String,
        cancel: SaveCancellationToken,
        expectedRootKey: String,
        expectedScanGeneration: Long,
        pfdKeysProvider: () -> PfdKeyMaterial? = { null },
        produceIntoFreshDir: suspend (sourceDir: File, freshStagingDir: File) -> Unit,
    ) {
        cancel.check()
        currentCoroutineContext().ensureActive()
        val activeLib = requireMatchingCommittedLibraryRoot(item)
        if (currentCommittedLibraryRootKey(activeLib) != expectedRootKey ||
            activeLib.committedScanGeneration != expectedScanGeneration
        ) {
            throw SaveKitException(SaveErrorCode.FILE_IDENTITY_MISMATCH)
        }
        if (item.localDir != null) {
            val localTarget = resolveVerifiedLocalLibraryItemDir(activeLib, item)
            val sourceInventoryBefore = computeDirectoryInventory(localTarget, maxDepth = MAX_SAVE_TREE_DEPTH)
            val sourceDirsBefore = collectDirectoryRelPathsOnDisk(localTarget, maxDepth = MAX_SAVE_TREE_DEPTH)
            var safetyZip: File? = null
            if (hasAnyDirectEntryLocal(localTarget)) {
                safetyZip = createSafetyAutoBackupZip(localTarget)
            }
            val tx = journal.create(
                SaveTransaction(
                    kind = txKind,
                    targetIdentifier = displayPathForUi(localTarget),
                    backupZipPath = safetyZip?.let(::displayPathForUi),
                ),
            )
            val stageParent = Files.createTempDirectory(workStagingRoot("tx_stage").toPath(), "lib_tx_")
            val freshStaging = File(stageParent.toFile(), localTarget.name)
            try {
                produceIntoFreshDir(localTarget, freshStaging)
                val preparedHasPfd = resolveCaseAwareSaveFile(freshStaging, null, SavePfdEngine.PFD_FILE_NAME) != null
                validatePreparedSaveDirectory(
                    preparedDir = freshStaging,
                    originalDir = localTarget,
                    verifyPfdCrypto = preparedHasPfd,
                    requireProtectedKeysForVerify = false,
                    explicitPfdKeys = pfdKeysProvider(),
                    allowGlobalManualKey = false,
                )
                cancel.check()
                currentCoroutineContext().ensureActive()
                val reconfirmedLib = requireMatchingCommittedLibraryRoot(item)
                if (currentCommittedLibraryRootKey(reconfirmedLib) != expectedRootKey ||
                    reconfirmedLib.committedScanGeneration != expectedScanGeneration
                ) {
                    throw SaveKitException(SaveErrorCode.FILE_IDENTITY_MISMATCH)
                }
                val reconfirmedTarget = resolveVerifiedLocalLibraryItemDir(reconfirmedLib, item)
                if (reconfirmedTarget.path != localTarget.path ||
                    computeDirectoryInventory(reconfirmedTarget, maxDepth = MAX_SAVE_TREE_DEPTH) != sourceInventoryBefore ||
                    collectDirectoryRelPathsOnDisk(reconfirmedTarget, maxDepth = MAX_SAVE_TREE_DEPTH) != sourceDirsBefore
                ) {
                    throw SaveKitException(SaveErrorCode.FILE_IDENTITY_MISMATCH)
                }
                journal.markPhase(tx.id, "STAGED")
                replaceDirectoryContentsAtomically(freshStaging, localTarget, txId = tx.id)
                journal.complete(tx.id)
                journal.discard(tx.id)
            } finally {
                deleteTreeQuietly(stageParent)
            }
            return
        }

        // Item em árvore SAF: valida identidade exata e inventário fonte x espelho antes de criar auto-backup .zip ou gravar.
        val stageRoot = Files.createTempDirectory(workStagingRoot("saf_batch").toPath(), "saf_mut_")
        try {
            val (saveDoc, rootKey) = resolveVerifiedSafLibraryItemDoc(activeLib, item)
            val sourceSafInventory = computeSafDirectoryInventory(
                safDir = saveDoc,
                maxDepth = MAX_SAVE_TREE_DEPTH,
                treeUri = activeLib.safRootTreeUri,
            )
            val sourceSafDirs = collectSafDirectoryRelPaths(
                safDir = saveDoc,
                maxDepth = MAX_SAVE_TREE_DEPTH,
                treeUri = activeLib.safRootTreeUri,
            )
            val stageFolder = safeStagingFolderName(item.folderName)
            val srcMirror = File(File(stageRoot.toFile(), "src").apply { mkdirs() }, stageFolder).apply { mkdirs() }
            copyDocumentTreeToDirBounded(
                tree = saveDoc,
                destDir = srcMirror,
                maxDepth = MAX_SAVE_TREE_DEPTH,
                maxTotalBytes = 128L * 1024L * 1024L,
                treeUri = activeLib.safRootTreeUri,
            )
            val mirrorInventory = computeDirectoryInventory(srcMirror, maxDepth = MAX_SAVE_TREE_DEPTH)
            val mirrorDirs = collectDirectoryRelPathsOnDisk(srcMirror, maxDepth = MAX_SAVE_TREE_DEPTH)
            verifyExactSafInventory(sourceSafInventory, mirrorInventory)
            if (sourceSafDirs != mirrorDirs) {
                throw SaveKitException(SaveErrorCode.INTEGRITY_FAILED)
            }
            val safetyZip = createSafetyAutoBackupZip(srcMirror, labelOverride = "SafBatch_${item.folderName}")
            val safTargetId = formatSafTargetIdentity(rootKey, saveDoc, item)
            val tx = journal.create(
                SaveTransaction(
                    kind = txKind,
                    targetIdentifier = safTargetId,
                    backupZipPath = displayPathForUi(safetyZip),
                ),
            )
            val freshOut = File(File(stageRoot.toFile(), "out").apply { mkdirs() }, stageFolder)
            produceIntoFreshDir(srcMirror, freshOut)
            val preparedHasPfd = resolveCaseAwareSaveFile(freshOut, null, SavePfdEngine.PFD_FILE_NAME) != null
            validatePreparedSaveDirectory(
                preparedDir = freshOut,
                originalDir = srcMirror,
                verifyPfdCrypto = preparedHasPfd,
                requireProtectedKeysForVerify = false,
                explicitPfdKeys = pfdKeysProvider(),
                allowGlobalManualKey = false,
            )
            cancel.check()
            currentCoroutineContext().ensureActive()
            val reconfirmedLib = requireMatchingCommittedLibraryRoot(item)
            if (currentCommittedLibraryRootKey(reconfirmedLib) != expectedRootKey ||
                reconfirmedLib.committedScanGeneration != expectedScanGeneration
            ) {
                throw SaveKitException(SaveErrorCode.FILE_IDENTITY_MISMATCH)
            }
            val (verifiedDestDoc, _) = resolveVerifiedSafLibraryItemDoc(reconfirmedLib, item)
            journal.markPhase(tx.id, "STAGED")
            copyLocalDirToSafDir(
                localDir = freshOut,
                safDir = verifiedDestDoc,
                priorSnapshotDir = srcMirror,
                txId = tx.id,
                treeUri = reconfirmedLib.safRootTreeUri,
            )
            journal.complete(tx.id)
            journal.discard(tx.id)
        } finally {
            deleteTreeQuietly(stageRoot)
        }
    }

    private data class ScannedLibraryBatch(
        val displayLabel: String,
        val items: List<SaveLibraryItemUi>,
        val truncatedAtLimit: Boolean,
    )

    private fun hasAnyDirectEntryLocal(dir: File): Boolean {
        val safePath = SavePathSafety.requireSafePath(dir)
        if (!Files.isDirectory(safePath, LinkOption.NOFOLLOW_LINKS)) return false
        Files.newDirectoryStream(safePath).use { stream ->
            return stream.iterator().hasNext()
        }
    }

    private suspend fun listLocalDirBounded(
        dirPath: Path,
        maxEntries: Int = MAX_LIBRARY_DIR_ENTRIES,
        rejectSymlinks: Boolean = true,
        sortByName: Boolean = true,
        checkGeneration: (() -> Unit)? = null,
    ): List<Path> {
        currentCoroutineContext().ensureActive()
        checkGeneration?.invoke()
        val entries = ArrayList<Path>(minOf(maxEntries, 64))
        var count = 0
        Files.newDirectoryStream(dirPath).use { stream ->
            for (entry in stream) {
                currentCoroutineContext().ensureActive()
                checkGeneration?.invoke()
                count++
                if (count > maxEntries) {
                    throw SaveKitException(SaveErrorCode.SIZE_LIMIT_EXCEEDED)
                }
                if (Files.isSymbolicLink(entry)) {
                    if (rejectSymlinks) {
                        throw SaveKitException(SaveErrorCode.SYMLINK_REJECTED)
                    }
                    continue
                }
                entries.add(entry)
            }
        }
        if (sortByName) {
            entries.sortBy { it.fileName?.toString().orEmpty() }
        }
        return entries
    }

    private suspend fun enumerateSafChildrenBounded(
        dir: DocumentFile,
        treeUri: Uri? = null,
        maxEntries: Int = MAX_LIBRARY_DIR_ENTRIES,
        failOnOverflow: Boolean = true,
        validateNames: Boolean = true,
        checkGeneration: (() -> Unit)? = null,
        onEntry: (SafQueriedEntry) -> Boolean = { true },
    ): List<SafQueriedEntry> {
        currentCoroutineContext().ensureActive()
        checkGeneration?.invoke()
        val job = currentCoroutineContext()[Job]
        val cancelSignal = runCatching { CancellationSignal() }.getOrNull()
        val cancelledFlag = AtomicBoolean(false)
        val finishedNormally = AtomicBoolean(false)
        val cancelCallbacks = CopyOnWriteArrayList<() -> Unit>()
        fun triggerCancel() {
            cancelledFlag.set(true)
            runCatching { cancelSignal?.cancel() }
            for (cb in cancelCallbacks) {
                runCatching { cb() }
            }
        }
        val cancelHook: () -> Unit = { triggerCancel() }
        val registeredJobs = LinkedHashSet<Job>(2)
        if (job != null) {
            registeredJobs += job
        }
        libraryScanJob?.let { scanRootJob ->
            if (scanRootJob !== job && (job == null || isJobInSubtree(scanRootJob, job))) {
                registeredJobs += scanRootJob
            }
        }
        val watcherParent = SupervisorJob(job)
        var watcherJob: Job? = null
        try {
            for (targetJob in registeredJobs) {
                activeSafCancelHooksByJob.compute(targetJob) { _, existing ->
                    (existing ?: CopyOnWriteArrayList()).apply { add(cancelHook) }
                }
            }
            watcherJob = CoroutineScope(watcherParent + Dispatchers.Unconfined).launch(
                start = CoroutineStart.UNDISPATCHED,
            ) {
                try {
                    awaitCancellation()
                } finally {
                    if (!finishedNormally.get()) {
                        triggerCancel()
                    }
                }
            }
            if (job?.isCancelled == true) {
                triggerCancel()
            }
            val registerCancel: ((() -> Unit) -> Unit) = { cb ->
                val invoked = AtomicBoolean(false)
                val onceCb: () -> Unit = {
                    if (invoked.compareAndSet(false, true)) {
                        runCatching { cb() }
                    }
                }
                cancelCallbacks += onceCb
                if (cancelledFlag.get()) {
                    onceCb()
                }
            }
            val queryPair = try {
                safChildrenQueryOpener(context, treeUri, dir, cancelSignal, registerCancel)
            } catch (oce: OperationCanceledException) {
                throw CancellationException(oce.message).apply { initCause(oce) }
            }
            if (queryPair != null) {
                val (iter, closeable) = queryPair
                closeable.use {
                    val bounded = ArrayList<SafQueriedEntry>(minOf(maxEntries, 64))
                    var count = 0
                    while (true) {
                        if (cancelledFlag.get()) throw CancellationException()
                        try {
                            currentCoroutineContext().ensureActive()
                            checkGeneration?.invoke()
                        } catch (ce: CancellationException) {
                            triggerCancel()
                            throw ce
                        }
                        val hasMore = try {
                            iter.hasNext()
                        } catch (oce: OperationCanceledException) {
                            throw CancellationException(oce.message).apply { initCause(oce) }
                        }
                        if (!hasMore) break
                        count++
                        if (count > maxEntries) {
                            if (failOnOverflow) {
                                throw SaveKitException(SaveErrorCode.SIZE_LIMIT_EXCEEDED)
                            }
                            break
                        }
                        val entry = try {
                            iter.next()
                        } catch (oce: OperationCanceledException) {
                            throw CancellationException(oce.message).apply { initCause(oce) }
                        }
                        if (validateNames) {
                            entry.name?.let { SavePathSafety.validateRelative(it) }
                        }
                        bounded += entry
                        if (!onEntry(entry)) break
                    }
                    return bounded
                }
            }

            if (!canUseLocalRawDocumentFallback(dir) || !dir.isDirectory || !dir.canRead()) {
                throw SaveKitException(SaveErrorCode.IO_ERROR)
            }
            val raw = dir.listFiles()
            val bounded = ArrayList<SafQueriedEntry>(minOf(raw.size, maxEntries))
            var count = 0
            for (rawDoc in raw) {
                if (cancelledFlag.get()) throw CancellationException()
                try {
                    currentCoroutineContext().ensureActive()
                    checkGeneration?.invoke()
                } catch (ce: CancellationException) {
                    triggerCancel()
                    throw ce
                }
                count++
                if (count > maxEntries) {
                    if (failOnOverflow) {
                        throw SaveKitException(SaveErrorCode.SIZE_LIMIT_EXCEEDED)
                    }
                    break
                }
                val entry = SafQueriedEntry.fromDocumentFile(rawDoc, context)
                if (validateNames) {
                    entry.name?.let { SavePathSafety.validateRelative(it) }
                }
                bounded += entry
                if (!onEntry(entry)) break
            }
            return bounded
        } finally {
            finishedNormally.set(true)
            watcherJob?.cancel()
            watcherParent.cancel()
            for (targetJob in registeredJobs) {
                activeSafCancelHooksByJob.compute(targetJob) { _, existing ->
                    existing?.apply { remove(cancelHook) }?.takeIf { it.isNotEmpty() }
                }
            }
        }
    }

    private suspend fun listSafDirBounded(
        dir: DocumentFile,
        treeUri: Uri? = null,
        maxEntries: Int = MAX_LIBRARY_DIR_ENTRIES,
        sortByName: Boolean = false,
        checkGeneration: (() -> Unit)? = null,
    ): List<SafQueriedEntry> {
        val bounded = enumerateSafChildrenBounded(
            dir = dir,
            treeUri = treeUri,
            maxEntries = maxEntries,
            failOnOverflow = true,
            validateNames = true,
            checkGeneration = checkGeneration,
        )
        return if (sortByName) {
            bounded.sortedWith(
                compareBy<SafQueriedEntry> { it.name.orEmpty() }
                    .thenBy { it.effectiveUriString.orEmpty() },
            )
        } else {
            bounded
        }
    }

    private suspend fun hasDirectParamSfoLocal(dir: File): Boolean {
        currentCoroutineContext().ensureActive()
        val safeDir = SavePathSafety.requireSafePath(dir)
        if (!Files.isDirectory(safeDir, LinkOption.NOFOLLOW_LINKS)) return false
        var count = 0
        Files.newDirectoryStream(safeDir).use { stream ->
            for (p in stream) {
                currentCoroutineContext().ensureActive()
                count++
                if (count > MAX_LIBRARY_DIR_ENTRIES) return false
                val name = p.fileName?.toString() ?: continue
                if (name.equals(SavePfdEngine.SFO_FILE_NAME, ignoreCase = true)) {
                    if (Files.isSymbolicLink(p)) throw SaveKitException(SaveErrorCode.SYMLINK_REJECTED)
                    return Files.isRegularFile(p, LinkOption.NOFOLLOW_LINKS)
                }
            }
        }
        return false
    }

    private suspend fun isLocalSaveLibraryCandidate(dir: File): Boolean {
        currentCoroutineContext().ensureActive()
        val safeDir = SavePathSafety.requireSafePath(dir)
        if (!Files.isDirectory(safeDir, LinkOption.NOFOLLOW_LINKS)) return false
        if (dir.name.equals(SAVEDATA_DIR_NAME, ignoreCase = true)) return true
        val directChildren = ArrayList<Path>(64)
        Files.newDirectoryStream(safeDir).use { stream ->
            var seen = 0
            for (entry in stream) {
                currentCoroutineContext().ensureActive()
                seen++
                if (seen > MAX_LIBRARY_DIR_ENTRIES) break
                if (Files.isSymbolicLink(entry)) continue
                if (!Files.isDirectory(entry, LinkOption.NOFOLLOW_LINKS)) continue
                directChildren.add(entry)
            }
        }
        directChildren.sortBy { it.fileName?.toString().orEmpty() }
        for (cp in directChildren) {
            currentCoroutineContext().ensureActive()
            val cname = cp.fileName?.toString() ?: continue
            if (cname.equals(SAVEDATA_DIR_NAME, ignoreCase = true)) return true
            if (cname.equals(USB_CONSOLE_ROOT, ignoreCase = true) ||
                cname.equals(USB_PORTABLE_ROOT, ignoreCase = true)
            ) {
                val foundSaveData = Files.newDirectoryStream(cp).use { subStream ->
                    var count = 0
                    var hit = false
                    for (gc in subStream) {
                        currentCoroutineContext().ensureActive()
                        if (++count > 64) break
                        if (!Files.isSymbolicLink(gc) &&
                            Files.isDirectory(gc, LinkOption.NOFOLLOW_LINKS) &&
                            gc.fileName?.toString()?.equals(SAVEDATA_DIR_NAME, ignoreCase = true) == true
                        ) {
                            hit = true
                            break
                        }
                    }
                    hit
                }
                if (foundSaveData) return true
            }
            val foundSubSfo = Files.newDirectoryStream(cp).use { subStream ->
                var count = 0
                var hit = false
                for (sf in subStream) {
                    currentCoroutineContext().ensureActive()
                    if (++count > 64) break
                    if (!Files.isSymbolicLink(sf) &&
                        Files.isRegularFile(sf, LinkOption.NOFOLLOW_LINKS) &&
                        sf.fileName?.toString()?.equals(SavePfdEngine.SFO_FILE_NAME, ignoreCase = true) == true
                    ) {
                        hit = true
                        break
                    }
                }
                hit
            }
            if (foundSubSfo) return true
        }
        return false
    }

    private suspend fun resolveLocalLibraryScanRoot(
        selectedDir: File,
        checkGeneration: () -> Unit,
    ): File {
        val safeRoot = SavePathSafety.requireSafePath(selectedDir)
        if (!Files.isDirectory(safeRoot, LinkOption.NOFOLLOW_LINKS)) {
            throw SaveKitException(SaveErrorCode.INVALID_INPUT)
        }
        val directChildren = listLocalDirBounded(
            dirPath = safeRoot,
            maxEntries = MAX_LIBRARY_DIR_ENTRIES,
            rejectSymlinks = true,
            sortByName = true,
            checkGeneration = checkGeneration,
        )

        fun findDirectChildDirIgnoreCase(parentChildren: List<Path>, targetName: String): Path? =
            parentChildren.firstOrNull { c ->
                Files.isDirectory(c, LinkOption.NOFOLLOW_LINKS) &&
                    c.fileName?.toString()?.equals(targetName, ignoreCase = true) == true
            }

        for (platformRootName in listOf(USB_CONSOLE_ROOT, USB_PORTABLE_ROOT)) {
            val platformPath = findDirectChildDirIgnoreCase(directChildren, platformRootName) ?: continue
            val platformChildren = listLocalDirBounded(
                dirPath = platformPath,
                maxEntries = MAX_LIBRARY_DIR_ENTRIES,
                rejectSymlinks = true,
                sortByName = true,
                checkGeneration = checkGeneration,
            )
            val nestedSaveData = findDirectChildDirIgnoreCase(platformChildren, SAVEDATA_DIR_NAME)
            if (nestedSaveData != null) {
                val safeNested = SavePathSafety.requireSafePath(nestedSaveData.toFile())
                return safeNested.toFile()
            }
        }

        val directSaveData = findDirectChildDirIgnoreCase(directChildren, SAVEDATA_DIR_NAME)
        if (directSaveData != null) {
            val safeDirect = SavePathSafety.requireSafePath(directSaveData.toFile())
            return safeDirect.toFile()
        }
        return safeRoot.toFile()
    }

    private suspend fun scanLocalSaveLibraryInternal(
        selectedDir: File,
        sourceRootKey: String,
        generation: Long,
    ): ScannedLibraryBatch {
        fun checkActive() {
            if (libraryScanGeneration.get() != generation) throw CancellationException()
        }
        currentCoroutineContext().ensureActive()
        checkActive()

        val scanRoot = resolveLocalLibraryScanRoot(selectedDir, ::checkActive)
        val rawChildren = listLocalDirBounded(
            dirPath = scanRoot.toPath(),
            maxEntries = MAX_LIBRARY_DIR_ENTRIES,
            rejectSymlinks = true,
            sortByName = true,
            checkGeneration = ::checkActive,
        )

        val candidateDirs = ArrayList<File>()
        for (childPath in rawChildren) {
            currentCoroutineContext().ensureActive()
            checkActive()
            if (!Files.isDirectory(childPath, LinkOption.NOFOLLOW_LINKS)) continue
            val childName = childPath.fileName?.toString() ?: continue
            if (childName.startsWith('.')) continue
            SavePathSafety.validateRelative(childName)
            candidateDirs += childPath.toFile()
        }
        if (candidateDirs.isEmpty() && hasDirectParamSfoLocal(scanRoot)) {
            candidateDirs += scanRoot
        }

        val snapshot = saveVault.loadSnapshot()
        try {
            val items = ArrayList<SaveLibraryItemUi>(minOf(candidateDirs.size, MAX_LIBRARY_SAVES))
            var truncated = false

            for (saveDir in candidateDirs) {
                currentCoroutineContext().ensureActive()
                checkActive()
                val safeSaveDirPath = SavePathSafety.requireSafePath(saveDir)
                val safeSaveDir = safeSaveDirPath.toFile()
                val entries = listLocalDirBounded(
                    dirPath = safeSaveDirPath,
                    maxEntries = MAX_LIBRARY_DIR_ENTRIES,
                    rejectSymlinks = true,
                    sortByName = false,
                    checkGeneration = ::checkActive,
                )
                var sfoFile: File? = null
                var pfdFile: File? = null
                var icon0File: File? = null
                var sfoMatches = 0
                var pfdMatches = 0
                for (ep in entries) {
                    val ename = ep.fileName?.toString() ?: continue
                    SavePathSafety.validateRelative(ename)
                    if (!Files.isRegularFile(ep, LinkOption.NOFOLLOW_LINKS)) continue
                    val entryFile = ep.toFile()
                    when {
                        ename.equals(SavePfdEngine.SFO_FILE_NAME, ignoreCase = true) -> {
                            sfoMatches++
                            if (sfoFile == null || ename == SavePfdEngine.SFO_FILE_NAME) sfoFile = entryFile
                        }
                        ename.equals(SavePfdEngine.PFD_FILE_NAME, ignoreCase = true) -> {
                            pfdMatches++
                            if (pfdFile == null || ename == SavePfdEngine.PFD_FILE_NAME) pfdFile = entryFile
                        }
                        ename.equals(ICON0_FILE_NAME, ignoreCase = true) -> {
                            if (icon0File == null || ename == ICON0_FILE_NAME) icon0File = entryFile
                        }
                    }
                }
                val realSfo = sfoFile ?: continue
                if (sfoMatches > 1) continue
                if (items.size >= MAX_LIBRARY_SAVES) {
                    truncated = true
                    break
                }

                val sfoBytes = try {
                    readRegularFileBytesBounded(realSfo, MAX_LIBRARY_SFO_BYTES)
                } catch (ce: CancellationException) {
                    throw ce
                } catch (sk: SaveKitException) {
                    if (sk.code == SaveErrorCode.SYMLINK_REJECTED || sk.code == SaveErrorCode.PATH_TRAVERSAL) throw sk
                    continue
                }
                val sfoDoc = try {
                    SaveSfoDocument.parse(sfoBytes)
                } catch (_: SaveKitException) {
                    continue
                }

                var pfdVersion: Int? = null
                var isPfdCorrupt = false
                var protectedNames: List<String> = emptyList()
                val hasPfd = pfdFile != null
                if (pfdFile != null) {
                    if (pfdMatches > 1) {
                        isPfdCorrupt = true
                    } else {
                        val pfdSummary = try {
                            SavePfdEngine.inspectHeaderSummary(pfdFile)
                        } catch (ce: CancellationException) {
                            throw ce
                        } catch (sk: SaveKitException) {
                            if (sk.code == SaveErrorCode.SYMLINK_REJECTED || sk.code == SaveErrorCode.PATH_TRAVERSAL) {
                                throw sk
                            }
                            isPfdCorrupt = true
                            null
                        }
                        if (pfdSummary != null) {
                            pfdVersion = pfdSummary.version
                            protectedNames = pfdSummary.protectedFileNames
                        }
                    }
                }

                val mtime = maxOf(
                    safeSaveDir.lastModified(),
                    realSfo.lastModified(),
                    pfdFile?.lastModified() ?: 0L,
                )
                items += buildLibraryItemFromParsedMetadata(
                    id = "dir:${safeSaveDir.name}",
                    folderName = safeSaveDir.name,
                    sfoDoc = sfoDoc,
                    hasPfd = hasPfd,
                    pfdVersion = pfdVersion,
                    isPfdCorrupt = isPfdCorrupt,
                    protectedFileNames = protectedNames,
                    modifiedEpochMs = mtime,
                    localDir = safeSaveDir,
                    safSaveDirUri = null,
                    safRelativeSegments = emptyList(),
                    icon0LocalFile = icon0File,
                    icon0SafUri = null,
                    icon0SafSegments = emptyList(),
                    sourceRootKey = sourceRootKey,
                    scanGeneration = generation,
                    sfoFileName = realSfo.name,
                    pfdFileName = pfdFile?.name,
                    snapshot = snapshot,
                )
            }

            return ScannedLibraryBatch(
                displayLabel = displayPathForUi(scanRoot),
                items = items,
                truncatedAtLimit = truncated,
            )
        } finally {
            snapshot?.clear()
        }
    }

    private suspend fun hasDirectParamSfoSaf(
        tree: DocumentFile,
        treeUri: Uri? = null,
        checkGeneration: (() -> Unit)? = null,
    ): Boolean {
        var found = false
        enumerateSafChildrenBounded(
            dir = tree,
            treeUri = treeUri,
            maxEntries = MAX_LIBRARY_DIR_ENTRIES,
            failOnOverflow = false,
            validateNames = false,
            checkGeneration = checkGeneration,
        ) { entry ->
            if (entry.isFile && entry.name.equals(SavePfdEngine.SFO_FILE_NAME, ignoreCase = true)) {
                found = true
                false
            } else {
                true
            }
        }
        return found
    }

    private suspend fun isSafSaveLibraryCandidate(
        rootDoc: DocumentFile,
        treeUri: Uri? = null,
    ): Boolean {
        currentCoroutineContext().ensureActive()
        val rootName = rootDoc.name.orEmpty()
        if (rootName.equals(SAVEDATA_DIR_NAME, ignoreCase = true)) return true
        val directDirs = ArrayList<SafQueriedEntry>(64)
        var foundAtRoot = false
        enumerateSafChildrenBounded(
            dir = rootDoc,
            treeUri = treeUri,
            maxEntries = MAX_LIBRARY_DIR_ENTRIES,
            failOnOverflow = false,
            validateNames = false,
        ) { child ->
            if (child.isDirectory) {
                val cname = child.name
                if (cname != null) {
                    if (cname.equals(SAVEDATA_DIR_NAME, ignoreCase = true)) {
                        foundAtRoot = true
                        return@enumerateSafChildrenBounded false
                    }
                    directDirs += child
                }
            }
            true
        }
        if (foundAtRoot) return true

        for (child in directDirs) {
            currentCoroutineContext().ensureActive()
            val cname = child.name ?: continue
            val childDoc = child.resolveDocumentFile() ?: continue
            if (cname.equals(USB_CONSOLE_ROOT, ignoreCase = true) ||
                cname.equals(USB_PORTABLE_ROOT, ignoreCase = true)
            ) {
                var hitSaveData = false
                enumerateSafChildrenBounded(
                    dir = childDoc,
                    treeUri = treeUri,
                    maxEntries = 64,
                    failOnOverflow = false,
                    validateNames = false,
                ) { gc ->
                    if (gc.isDirectory && gc.name.equals(SAVEDATA_DIR_NAME, ignoreCase = true)) {
                        hitSaveData = true
                        false
                    } else {
                        true
                    }
                }
                if (hitSaveData) return true
            }
            var hitSubSfo = false
            enumerateSafChildrenBounded(
                dir = childDoc,
                treeUri = treeUri,
                maxEntries = 64,
                failOnOverflow = false,
                validateNames = false,
            ) { sf ->
                if (sf.isFile && sf.name.equals(SavePfdEngine.SFO_FILE_NAME, ignoreCase = true)) {
                    hitSubSfo = true
                    false
                } else {
                    true
                }
            }
            if (hitSubSfo) return true
        }
        return false
    }

    private data class ResolvedSafScanRoot(
        val scanDoc: DocumentFile,
        val scanEntry: SafQueriedEntry,
        val prefixSegments: List<String>,
        val displayLabel: String,
    )

    private suspend fun resolveSafLibraryScanRoot(
        rootDoc: DocumentFile,
        treeUri: Uri?,
        checkGeneration: () -> Unit,
    ): ResolvedSafScanRoot {
        val rootChildren = listSafDirBounded(
            dir = rootDoc,
            treeUri = treeUri,
            maxEntries = MAX_LIBRARY_DIR_ENTRIES,
            sortByName = false,
            checkGeneration = checkGeneration,
        )

        fun findDirIgnoreCase(entries: List<SafQueriedEntry>, target: String): SafQueriedEntry? =
            entries.firstOrNull { it.isDirectory && it.name.equals(target, ignoreCase = true) }

        for (platformName in listOf(USB_CONSOLE_ROOT, USB_PORTABLE_ROOT)) {
            val platformEntry = findDirIgnoreCase(rootChildren, platformName) ?: continue
            val platformDoc = platformEntry.resolveDocumentFile() ?: continue
            val pNameActual = validateSafSingleSegmentExact(platformEntry.name ?: platformName)
            val platformChildren = listSafDirBounded(
                dir = platformDoc,
                treeUri = treeUri,
                maxEntries = MAX_LIBRARY_DIR_ENTRIES,
                sortByName = false,
                checkGeneration = checkGeneration,
            )
            val nestedSaveData = findDirIgnoreCase(platformChildren, SAVEDATA_DIR_NAME)
            val nestedDoc = nestedSaveData?.resolveDocumentFile()
            if (nestedSaveData != null && nestedDoc != null) {
                val sNameActual = validateSafSingleSegmentExact(nestedSaveData.name ?: SAVEDATA_DIR_NAME)
                val segs = listOf(pNameActual, sNameActual)
                return ResolvedSafScanRoot(
                    scanDoc = nestedDoc,
                    scanEntry = nestedSaveData,
                    prefixSegments = segs,
                    displayLabel = segs.joinToString("/"),
                )
            }
        }

        val directSaveData = findDirIgnoreCase(rootChildren, SAVEDATA_DIR_NAME)
        val directDoc = directSaveData?.resolveDocumentFile()
        if (directSaveData != null && directDoc != null) {
            val sNameActual = validateSafSingleSegmentExact(directSaveData.name ?: SAVEDATA_DIR_NAME)
            val baseLabel = rootDoc.name?.takeIf { it.isNotBlank() }?.let { "$it/$sNameActual" } ?: sNameActual
            return ResolvedSafScanRoot(
                scanDoc = directDoc,
                scanEntry = directSaveData,
                prefixSegments = listOf(sNameActual),
                displayLabel = baseLabel,
            )
        }

        return ResolvedSafScanRoot(
            scanDoc = rootDoc,
            scanEntry = SafQueriedEntry.fromDocumentFile(rootDoc, context),
            prefixSegments = emptyList(),
            displayLabel = rootDoc.name?.takeIf { it.isNotBlank() } ?: SAVEDATA_DIR_NAME,
        )
    }

    private suspend fun scanSafSaveLibraryInternal(
        treeUri: Uri?,
        safKey: String,
        sourceRootKey: String,
        generation: Long,
    ): ScannedLibraryBatch {
        fun checkActive() {
            if (libraryScanGeneration.get() != generation) throw CancellationException()
        }
        currentCoroutineContext().ensureActive()
        checkActive()

        val rootDoc = resolveSafTree(treeUri, safKey)
            ?: throw SaveKitException(SaveErrorCode.IO_ERROR)
        val resolved = resolveSafLibraryScanRoot(rootDoc, treeUri, ::checkActive)
        if (resolved.prefixSegments.size > MAX_LIBRARY_SCAN_DEPTH) {
            throw SaveKitException(SaveErrorCode.SIZE_LIMIT_EXCEEDED)
        }

        val rawChildren = listSafDirBounded(
            dir = resolved.scanDoc,
            treeUri = treeUri,
            maxEntries = MAX_LIBRARY_DIR_ENTRIES,
            sortByName = true,
            checkGeneration = ::checkActive,
        )

        val candidateDocs = ArrayList<Pair<SafQueriedEntry, List<String>>>()
        for (child in rawChildren) {
            currentCoroutineContext().ensureActive()
            checkActive()
            val name = child.name ?: continue
            if (name.startsWith('.')) continue
            validateSafSingleSegmentExact(name)
            if (child.isDirectory) {
                val relSegments = resolved.prefixSegments + name
                if (relSegments.size > MAX_LIBRARY_SCAN_DEPTH) {
                    throw SaveKitException(SaveErrorCode.SIZE_LIMIT_EXCEEDED)
                }
                candidateDocs += child to relSegments
            }
        }
        if (candidateDocs.isEmpty() && hasDirectParamSfoSaf(resolved.scanDoc, treeUri, ::checkActive)) {
            candidateDocs += resolved.scanEntry to resolved.prefixSegments
        }

        val relCounts = HashMap<String, Int>(candidateDocs.size)
        val seenCandidateUris = HashSet<String>(candidateDocs.size)
        for ((candEntry, candRel) in candidateDocs) {
            val rk = candRel.joinToString("/").ifBlank { candEntry.name.orEmpty() }
            relCounts[rk] = (relCounts[rk] ?: 0) + 1
            val candUriStr = candEntry.effectiveUriString
            if (candUriStr != null && !seenCandidateUris.add(candUriStr)) {
                throw SaveKitException(SaveErrorCode.FILE_IDENTITY_MISMATCH)
            }
        }

        val snapshot = saveVault.loadSnapshot()
        try {
            val items = ArrayList<SaveLibraryItemUi>(minOf(candidateDocs.size, MAX_LIBRARY_SAVES))
            val seenItemIds = HashSet<String>(minOf(candidateDocs.size, MAX_LIBRARY_SAVES))
            var truncated = false

            for ((saveEntry, relSegments) in candidateDocs) {
                currentCoroutineContext().ensureActive()
                checkActive()
                val folderName = saveEntry.name?.takeIf { it.isNotBlank() } ?: continue
                validateSafSingleSegmentExact(folderName)
                val relKey = relSegments.joinToString("/").ifBlank { folderName }
                val saveDocUriStr = saveEntry.effectiveUriString
                if (((relCounts[relKey] ?: 0) > 1 || ANDROID_URI_RUNTIME_ACTIVE) && saveDocUriStr.isNullOrBlank()) {
                    throw SaveKitException(SaveErrorCode.FILE_IDENTITY_MISMATCH)
                }
                val saveDoc = saveEntry.resolveDocumentFile() ?: continue

                val saveFiles = listSafDirBounded(
                    dir = saveDoc,
                    treeUri = treeUri,
                    maxEntries = MAX_LIBRARY_DIR_ENTRIES,
                    sortByName = false,
                    checkGeneration = ::checkActive,
                )
                var sfoDocFile: SafQueriedEntry? = null
                var pfdDocFile: SafQueriedEntry? = null
                var icon0DocFile: SafQueriedEntry? = null
                var sfoMatches = 0
                var pfdMatches = 0
                for (entry in saveFiles) {
                    val ename = entry.name ?: continue
                    validateSafSingleSegmentExact(ename)
                    if (!entry.isFile) continue
                    when {
                        ename.equals(SavePfdEngine.SFO_FILE_NAME, ignoreCase = true) -> {
                            sfoMatches++
                            if (sfoDocFile == null || ename == SavePfdEngine.SFO_FILE_NAME) sfoDocFile = entry
                        }
                        ename.equals(SavePfdEngine.PFD_FILE_NAME, ignoreCase = true) -> {
                            pfdMatches++
                            if (pfdDocFile == null || ename == SavePfdEngine.PFD_FILE_NAME) pfdDocFile = entry
                        }
                        ename.equals(ICON0_FILE_NAME, ignoreCase = true) -> {
                            if (icon0DocFile == null || ename == ICON0_FILE_NAME) icon0DocFile = entry
                        }
                    }
                }
                val realSfoDoc = sfoDocFile ?: continue
                if (sfoMatches > 1) continue
                if (items.size >= MAX_LIBRARY_SAVES) {
                    truncated = true
                    break
                }

                val sfoBytes = try {
                    readSafEntryBytesBounded(realSfoDoc, MAX_LIBRARY_SFO_BYTES)
                } catch (ce: CancellationException) {
                    throw ce
                } catch (sk: SaveKitException) {
                    if (sk.code == SaveErrorCode.PATH_TRAVERSAL || sk.code == SaveErrorCode.SYMLINK_REJECTED) throw sk
                    continue
                }
                if (sfoBytes.size < 20) continue
                val sfoDoc = try {
                    SaveSfoDocument.parse(sfoBytes)
                } catch (_: SaveKitException) {
                    continue
                }

                var pfdVersion: Int? = null
                var isPfdCorrupt = false
                var protectedNames: List<String> = emptyList()
                val hasPfd = pfdDocFile != null
                if (pfdDocFile != null) {
                    if (pfdMatches > 1) {
                        isPfdCorrupt = true
                    } else {
                        val docLen = pfdDocFile.length()
                        if (docLen > 0L && docLen != SavePfdEngine.PFD_FILE_BYTES.toLong()) {
                            isPfdCorrupt = true
                        } else {
                            val pfdSummary = try {
                                openSafEntryInputStream(pfdDocFile)?.use { pfdStream ->
                                    SavePfdEngine.inspectHeaderSummary(
                                        input = pfdStream,
                                        knownFileSize = docLen.takeIf { it > 0L },
                                    )
                                } ?: run {
                                    isPfdCorrupt = true
                                    null
                                }
                            } catch (ce: CancellationException) {
                                throw ce
                            } catch (_: SaveKitException) {
                                isPfdCorrupt = true
                                null
                            }
                            if (pfdSummary != null) {
                                pfdVersion = pfdSummary.version
                                protectedNames = pfdSummary.protectedFileNames
                            }
                        }
                    }
                }

                val mtime = maxOf(
                    saveEntry.lastModified(),
                    realSfoDoc.lastModified(),
                    pfdDocFile?.lastModified() ?: 0L,
                )
                val itemId = buildSafLibraryItemId(
                    relSegments = relSegments,
                    folderName = folderName,
                    documentUriString = saveDocUriStr,
                )
                if (!seenItemIds.add(itemId)) {
                    throw SaveKitException(SaveErrorCode.FILE_IDENTITY_MISMATCH)
                }
                val iconSegments = if (icon0DocFile != null) {
                    relSegments + (icon0DocFile.name ?: ICON0_FILE_NAME)
                } else {
                    emptyList()
                }
                items += buildLibraryItemFromParsedMetadata(
                    id = itemId,
                    folderName = folderName,
                    sfoDoc = sfoDoc,
                    hasPfd = hasPfd,
                    pfdVersion = pfdVersion,
                    isPfdCorrupt = isPfdCorrupt,
                    protectedFileNames = protectedNames,
                    modifiedEpochMs = mtime,
                    localDir = null,
                    safSaveDirUri = saveEntry.effectiveUri,
                    documentUriString = saveDocUriStr,
                    safRelativeSegments = relSegments,
                    icon0LocalFile = null,
                    icon0SafUri = icon0DocFile?.effectiveUri,
                    icon0SafSegments = iconSegments,
                    sourceRootKey = sourceRootKey,
                    scanGeneration = generation,
                    sfoFileName = realSfoDoc.name ?: SavePfdEngine.SFO_FILE_NAME,
                    pfdFileName = pfdDocFile?.name,
                    snapshot = snapshot,
                )
            }

            return ScannedLibraryBatch(
                displayLabel = resolved.displayLabel,
                items = items,
                truncatedAtLimit = truncated,
            )
        } finally {
            snapshot?.clear()
        }
    }

    private fun openSafEntryInputStream(entry: SafQueriedEntry): InputStream? {
        val backingDoc = entry.resolveDocumentFile()
        if (backingDoc != null) {
            return safDocInputOpener(context, backingDoc)
        }
        val uri = entry.effectiveUri ?: return null
        return context.contentResolver.openInputStream(uri)
    }

    private fun readSafEntryBytesBounded(entry: SafQueriedEntry, maxBytes: Long): ByteArray {
        val backingDoc = entry.resolveDocumentFile()
        if (backingDoc != null) {
            return readSafDocBytesBounded(backingDoc, maxBytes)
        }
        val uri = entry.effectiveUri ?: throw SaveKitException(SaveErrorCode.IO_ERROR)
        return readContentUriBytesBounded(uri, maxBytes)
    }

    private fun findSafFileBySegmentsOrNull(
        root: DocumentFile,
        segments: List<String>,
        treeUri: Uri? = null,
    ): DocumentFile? {
        if (segments.isEmpty()) return null
        val parentDirs = segments.dropLast(1)
        val dir = if (parentDirs.isEmpty()) root else findSafSubpathOrNull(root, parentDirs, treeUri = treeUri) ?: return null
        val leafName = validateSafSingleSegmentExact(segments.last())
        return findSafDirectChildStrictOrNull(dir, leafName, treeUri = treeUri)?.takeIf { it.isFile && it.name == leafName }
    }

    private fun readSafDocBytesBounded(doc: DocumentFile, maxBytes: Long): ByteArray {
        val out = ZeroingByteAccumulator(minOf(maxBytes, 8_192L).toInt().coerceAtLeast(64))
        val buf = ByteArray(16_384)
        var total = 0L
        try {
            safDocInputOpener(context, doc)?.use { input ->
                while (true) {
                    val r = input.read(buf)
                    if (r < 0) break
                    total += r
                    if (total > maxBytes) {
                        throw SaveKitException(SaveErrorCode.SIZE_LIMIT_EXCEEDED)
                    }
                    out.write(buf, 0, r)
                }
            } ?: throw SaveKitException(SaveErrorCode.IO_ERROR)
            return out.toByteArray()
        } finally {
            buf.fill(0)
            out.clear()
        }
    }

    private fun readContentUriBytesBounded(uri: Uri, maxBytes: Long): ByteArray {
        val out = ZeroingByteAccumulator(minOf(maxBytes, 8_192L).toInt().coerceAtLeast(64))
        val buf = ByteArray(16_384)
        var total = 0L
        try {
            context.contentResolver.openInputStream(uri)?.use { input ->
                while (true) {
                    val r = input.read(buf)
                    if (r < 0) break
                    total += r
                    if (total > maxBytes) {
                        throw SaveKitException(SaveErrorCode.SIZE_LIMIT_EXCEEDED)
                    }
                    out.write(buf, 0, r)
                }
            } ?: throw SaveKitException(SaveErrorCode.IO_ERROR)
            return out.toByteArray()
        } finally {
            buf.fill(0)
            out.clear()
        }
    }

    private fun buildLibraryItemFromParsedMetadata(
        id: String,
        folderName: String,
        sfoDoc: SaveSfoDocument,
        hasPfd: Boolean,
        pfdVersion: Int?,
        isPfdCorrupt: Boolean,
        protectedFileNames: List<String>,
        modifiedEpochMs: Long,
        localDir: File?,
        safSaveDirUri: Uri?,
        documentUriString: String? = null,
        safRelativeSegments: List<String>,
        icon0LocalFile: File?,
        icon0SafUri: Uri?,
        icon0SafSegments: List<String>,
        sourceRootKey: String,
        scanGeneration: Long,
        sfoFileName: String,
        pfdFileName: String?,
        snapshot: SaveVaultSnapshot?,
    ): SaveLibraryItemUi {
        val sfoSummary = sfoDoc.toSummaryUi()
        val formatKind = when (sfoSummary.category) {
            "MS" -> SaveFormatKind.PORTABLE_FOLDER
            else -> SaveFormatKind.CONSOLE_FOLDER
        }
        val platform = platformForKind(formatKind)
        val dirRef = sfoSummary.savedataDirectory.ifBlank { folderName }
        val titleId = extractLibraryTitleId(dirRef)
        val regionCode = inferRegionCodeFromTitleId(titleId.ifBlank { dirRef })
        val keyStatus = computeItemKeyStatus(
            hasPfd = hasPfd,
            isPfdCorrupt = isPfdCorrupt,
            formatKind = formatKind,
            folderName = folderName,
            savedataDirectory = sfoSummary.savedataDirectory,
            titleId = titleId,
            protectedFileNames = protectedFileNames,
            snapshot = snapshot,
        )
        return SaveLibraryItemUi(
            id = id,
            folderName = folderName,
            title = sfoSummary.title.ifBlank { folderName },
            subTitle = sfoSummary.subTitle,
            detail = sfoSummary.detail,
            savedataDirectory = sfoSummary.savedataDirectory,
            titleId = titleId,
            regionCode = regionCode,
            platform = platform,
            formatKind = formatKind,
            hasPfd = hasPfd,
            pfdVersion = pfdVersion,
            isPfdCorrupt = isPfdCorrupt,
            protectedFileNames = protectedFileNames,
            isCopyProtected = sfoSummary.isCopyProtected,
            isAccountBound = sfoSummary.isAccountBound,
            maskedUserId = sfoSummary.maskedUserId,
            maskedAccountId = sfoSummary.maskedAccountId,
            maskedPsid = sfoSummary.maskedPsid,
            keyStatus = keyStatus,
            modifiedEpochMs = modifiedEpochMs,
            localDir = localDir,
            safSaveDirUri = safSaveDirUri,
            documentUriString = documentUriString ?: safSaveDirUri?.toString()?.takeIf { it.isNotBlank() },
            safRelativeSegments = safRelativeSegments,
            icon0LocalFile = icon0LocalFile,
            icon0SafUri = icon0SafUri,
            icon0SafSegments = iconSegmentsOrEmpty(icon0SafSegments),
            hasIcon0 = icon0LocalFile != null || icon0SafUri != null || icon0SafSegments.isNotEmpty(),
            sourceRootKey = sourceRootKey,
            scanGeneration = scanGeneration,
            sfoFileName = sfoFileName,
            pfdFileName = pfdFileName,
        )
    }

    private fun iconSegmentsOrEmpty(segments: List<String>): List<String> = segments

    private fun computeItemKeyStatus(
        hasPfd: Boolean,
        isPfdCorrupt: Boolean,
        formatKind: SaveFormatKind,
        folderName: String,
        savedataDirectory: String,
        titleId: String,
        protectedFileNames: List<String>,
        snapshot: SaveVaultSnapshot?,
    ): SaveLibraryKeyStatus {
        if (!hasPfd) return SaveLibraryKeyStatus.UNPROTECTED
        if (isPfdCorrupt || snapshot == null) return SaveLibraryKeyStatus.MISSING_KEY
        if (formatKind == SaveFormatKind.PORTABLE_FOLDER) {
            val gk = snapshot.portableGameKey(folderName)
                ?: savedataDirectory.takeIf { it.isNotBlank() }?.let(snapshot::portableGameKey)
                ?: titleId.takeIf { it.isNotBlank() }?.let(snapshot::portableGameKey)
            val ok = gk != null
            gk?.fill(0)
            return if (ok) SaveLibraryKeyStatus.KEY_AVAILABLE else SaveLibraryKeyStatus.MISSING_KEY
        }
        val secureIds = snapshot.secureFileIdsByPrefix
        try {
            if (protectedFileNames.isEmpty()) {
                val fallbackTitleKey = resolveCanonicalTitleKeyPresent(
                    secureIds = secureIds,
                    folderName = folderName,
                    savedataDirectory = savedataDirectory,
                    titleId = titleId,
                    entryFileName = null,
                )
                return if (snapshot.toStatus().hasCorePfdKeys || fallbackTitleKey) {
                    SaveLibraryKeyStatus.KEY_AVAILABLE
                } else {
                    SaveLibraryKeyStatus.MISSING_KEY
                }
            }
            val allResolved = protectedFileNames.all { entryFile ->
                resolveCanonicalTitleKeyPresent(
                    secureIds = secureIds,
                    folderName = folderName,
                    savedataDirectory = savedataDirectory,
                    titleId = titleId,
                    entryFileName = entryFile,
                )
            }
            return if (allResolved) SaveLibraryKeyStatus.KEY_AVAILABLE else SaveLibraryKeyStatus.MISSING_KEY
        } finally {
            secureIds.values.forEach { it.fill(0) }
        }
    }

    private fun resolveCanonicalTitleKeyPresent(
        secureIds: Map<String, ByteArray>,
        folderName: String,
        savedataDirectory: String,
        titleId: String,
        entryFileName: String?,
    ): Boolean {
        val resolved = SavePfdEngine.resolveSecureFileId(
            folderName = folderName,
            savedataDirectory = savedataDirectory.takeIf { it.isNotBlank() },
            titleId = titleId.takeIf { it.isNotBlank() },
            fileName = entryFileName,
            map = secureIds,
        )
        val ok = resolved != null
        resolved?.fill(0)
        return ok
    }

    private fun computeLibrarySummary(items: List<SaveLibraryItemUi>): SaveLibrarySummaryUi {
        var keyAvail = 0
        var missingKey = 0
        var unprot = 0
        var copyProt = 0
        var acctBound = 0
        for (item in items) {
            when (item.keyStatus) {
                SaveLibraryKeyStatus.KEY_AVAILABLE -> keyAvail++
                SaveLibraryKeyStatus.MISSING_KEY -> missingKey++
                SaveLibraryKeyStatus.UNPROTECTED -> unprot++
            }
            if (item.isCopyProtected) copyProt++
            if (item.isAccountBound) acctBound++
        }
        return SaveLibrarySummaryUi(
            totalSaves = items.size,
            keyAvailableCount = keyAvail,
            missingKeyCount = missingKey,
            unprotectedCount = unprot,
            copyProtectedCount = copyProt,
            accountBoundCount = acctBound,
        )
    }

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

    data class SafQueriedEntry(
        val docUri: Uri?,
        val displayName: String?,
        val mimeType: String?,
        val sizeBytes: Long = 0L,
        val lastModifiedMs: Long = 0L,
        val docFlags: Int = 0,
        private val context: Context? = null,
        internal val explicitDocumentFile: DocumentFile? = null,
        val documentUriString: String? = docUri?.toString()?.takeIf { it.isNotBlank() },
        val cursorConfirmed: Boolean = false,
    ) {
        private val resolvedBackingDoc: DocumentFile? by lazy(LazyThreadSafetyMode.NONE) {
            explicitDocumentFile ?: if (context != null && docUri != null) {
                DocumentFile.fromTreeUri(context, docUri)
            } else {
                null
            }
        }

        val effectiveUri: Uri?
            get() = docUri ?: explicitDocumentFile?.let { runCatching { it.uri }.getOrNull() }

        val effectiveUriString: String?
            get() = documentUriString?.trim()?.takeIf { it.isNotEmpty() }
                ?: docUri?.toString()?.trim()?.takeIf { it.isNotEmpty() }
                ?: explicitDocumentFile?.let { doc ->
                    runCatching { doc.uri?.toString() }.getOrNull()?.trim()?.takeIf { it.isNotEmpty() }
                }

        val name: String?
            get() = if (displayName != null) {
                displayName
            } else {
                explicitDocumentFile?.name
            }

        val type: String?
            get() = if (!mimeType.isNullOrEmpty()) {
                if (mimeType == DocumentsContract.Document.MIME_TYPE_DIR) null else mimeType
            } else {
                explicitDocumentFile?.type
            }

        val isDirectory: Boolean
            get() = if (cursorConfirmed) {
                !mimeType.isNullOrBlank() && mimeType == DocumentsContract.Document.MIME_TYPE_DIR
            } else if (!mimeType.isNullOrBlank()) {
                mimeType == DocumentsContract.Document.MIME_TYPE_DIR
            } else {
                explicitDocumentFile?.isDirectory == true
            }

        val isFile: Boolean
            get() = if (cursorConfirmed) {
                !mimeType.isNullOrBlank() && mimeType != DocumentsContract.Document.MIME_TYPE_DIR
            } else if (!mimeType.isNullOrBlank()) {
                mimeType != DocumentsContract.Document.MIME_TYPE_DIR
            } else {
                explicitDocumentFile?.isFile == true
            }

        val isVirtual: Boolean
            get() = if (explicitDocumentFile != null && mimeType.isNullOrEmpty()) {
                explicitDocumentFile.isVirtual
            } else {
                (docFlags and DocumentsContract.Document.FLAG_VIRTUAL_DOCUMENT) != 0
            }

        fun lastModified(): Long = explicitDocumentFile?.lastModified() ?: lastModifiedMs

        fun length(): Long = explicitDocumentFile?.length() ?: sizeBytes

        fun canRead(): Boolean = explicitDocumentFile?.canRead() ?: (docUri != null || !documentUriString.isNullOrBlank())

        fun canWrite(): Boolean = resolveDocumentFile()?.canWrite() ?: false

        fun exists(): Boolean = resolveDocumentFile()?.exists() ?: (docUri != null || !documentUriString.isNullOrBlank())

        fun resolveDocumentFile(): DocumentFile? = resolvedBackingDoc

        fun createFile(mimeType: String, displayName: String): DocumentFile? =
            resolveDocumentFile()?.createFile(mimeType, displayName)

        fun createDirectory(displayName: String): DocumentFile? =
            resolveDocumentFile()?.createDirectory(displayName)

        fun renameTo(newDisplayName: String): Boolean =
            resolveDocumentFile()?.renameTo(newDisplayName) ?: false

        companion object {
            fun fromDocumentFile(
                doc: DocumentFile,
                context: Context? = null,
                documentUriString: String? = null,
                displayNameOverride: String? = null,
            ): SafQueriedEntry {
                val resolvedUri = runCatching { doc.uri }.getOrNull()
                return SafQueriedEntry(
                    docUri = resolvedUri,
                    displayName = displayNameOverride,
                    mimeType = null,
                    sizeBytes = 0L,
                    lastModifiedMs = 0L,
                    docFlags = 0,
                    context = context,
                    explicitDocumentFile = doc,
                    documentUriString = documentUriString ?: resolvedUri?.toString()?.takeIf { it.isNotBlank() },
                )
            }
        }
    }

    companion object {
        private const val HEX_UPPER = "0123456789ABCDEF"
        const val HEX_WINDOW_ROWS = 256L

        val MAX_SAVE_TREE_DEPTH: Int = SaveZipLimits().maxDepth
        const val MAX_SAVE_TREE_ENTRIES: Int = 4096
        const val MAX_LIBRARY_SAVES: Int = 1024
        const val MAX_LIBRARY_SFO_BYTES: Long = 256L * 1024L
        const val MAX_LIBRARY_SCAN_DEPTH: Int = 4
        const val MAX_LIBRARY_THUMBNAIL_CACHE_ENTRIES: Int = 48
        const val MAX_LIBRARY_THUMBNAIL_PX: Int = 192
        private const val MAX_LIBRARY_DIR_ENTRIES: Int = 4096
        private const val MAX_LIBRARY_ICON_BYTES: Long = 4L * 1024L * 1024L
        private const val SAVEDATA_DIR_NAME = "SAVEDATA"
        private const val ICON0_FILE_NAME = "ICON0.PNG"
        private const val PREF_LIBRARY_DIR_PREFIX = "dir:"
        private const val PREF_LIBRARY_SAF_PREFIX = "saf:"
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

        internal fun computeThumbnailSampleSize(
            width: Int,
            height: Int,
            maxDimPx: Int = MAX_LIBRARY_THUMBNAIL_PX,
        ): Int {
            if (width <= 0 || height <= 0 || maxDimPx <= 0) return 1
            var sample = 1
            while (width / sample > maxDimPx || height / sample > maxDimPx) {
                sample *= 2
            }
            return sample
        }

        internal fun decodeLibraryThumbnailFromBytesDefault(bytes: ByteArray, maxDimPx: Int): Bitmap? =
            try {
                val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
                BitmapFactory.decodeByteArray(bytes, 0, bytes.size, bounds)
                if (bounds.outWidth <= 0 || bounds.outHeight <= 0) {
                    null
                } else {
                    val sample = computeThumbnailSampleSize(bounds.outWidth, bounds.outHeight, maxDimPx)
                    val decoded = BitmapFactory.decodeByteArray(
                        bytes,
                        0,
                        bytes.size,
                        BitmapFactory.Options().apply { inSampleSize = sample },
                    )
                    if (decoded == null || (decoded.width <= maxDimPx && decoded.height <= maxDimPx)) {
                        decoded
                    } else {
                        val ratio = minOf(
                            maxDimPx.toFloat() / decoded.width.toFloat(),
                            maxDimPx.toFloat() / decoded.height.toFloat(),
                        )
                        val targetW = (decoded.width * ratio).toInt().coerceAtLeast(1)
                        val targetH = (decoded.height * ratio).toInt().coerceAtLeast(1)
                        val scaled = Bitmap.createScaledBitmap(decoded, targetW, targetH, true)
                        if (scaled !== decoded) decoded.recycle()
                        scaled
                    }
                }
            } catch (_: Throwable) {
                null
            }

        internal fun deterministicRemoteProfileId(consoleId: String, userId8: String): String {
            val cleanUser = ConsoleFtpClient.validateUserId8(userId8)
            val digest = MessageDigest.getInstance("SHA-256")
                .digest("${consoleId.trim()}:$cleanUser".toByteArray(Charsets.UTF_8))
                .take(6)
                .joinToString("") { "%02x".format(it) }
            return "net-$digest"
        }

        internal fun extractLibraryTitleId(dirOrTitle: String): String {
            val clean = dirOrTitle.trim().uppercase(Locale.ROOT)
            if (clean.length >= 9 &&
                (0 until 4).all { clean[it] in 'A'..'Z' } &&
                (4 until 9).all { clean[it] in '0'..'9' }
            ) {
                return clean.substring(0, 9)
            }
            if (clean.length >= 10 &&
                (0 until 4).all { clean[it] in 'A'..'Z' } &&
                clean[4] == '-' &&
                (5 until 10).all { clean[it] in '0'..'9' }
            ) {
                return clean.substring(0, 4) + clean.substring(5, 10)
            }
            return extractVaultTitlePrefix(clean)
        }

        internal fun inferRegionCodeFromTitleId(titleIdOrDir: String): String {
            val clean = titleIdOrDir.trim().uppercase(Locale.ROOT)
            if (clean.length < 4 || !(0 until 4).all { clean[it] in 'A'..'Z' }) return ""
            val first = clean[0]
            if (first != 'B' && first != 'N' && first != 'U' && first != 'S' && first != 'P') return ""
            return when (clean[2]) {
                'U' -> "US"
                'E' -> "EU"
                'J', 'P' -> "JP"
                'A', 'H' -> "AS"
                'K' -> "KR"
                'I' -> "INT"
                else -> ""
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

        internal fun resolveAndroidStringSafe(
            context: Context,
            resId: Int,
            args: Array<out Any>,
        ): String {
            runCatching {
                return if (args.isEmpty()) context.getString(resId) else context.getString(resId, *args)
            }
            runCatching {
                return context.getString(R.string.save_err_generic)
            }
            return when (Locale.getDefault().language.lowercase(Locale.ROOT)) {
                "pt" -> "Não foi possível concluir a operação."
                "es" -> "No se pudo completar la operación."
                else -> "Could not complete the operation."
            }
        }

        internal fun resolveCaseAwareSaveFileOnDisk(
            dir: File,
            preferredExactName: String?,
            canonicalName: String,
        ): File? {
            val dirPath = SavePathSafety.requireSafePath(dir)
            if (!Files.isDirectory(dirPath, LinkOption.NOFOLLOW_LINKS)) return null
            SavePathSafety.validateRelative(canonicalName)
            val matches = ArrayList<File>(2)
            Files.newDirectoryStream(dirPath).use { stream ->
                var count = 0
                for (p in stream) {
                    if (++count > MAX_LIBRARY_DIR_ENTRIES) {
                        throw SaveKitException(SaveErrorCode.SIZE_LIMIT_EXCEEDED)
                    }
                    if (Files.isSymbolicLink(p)) {
                        throw SaveKitException(SaveErrorCode.SYMLINK_REJECTED)
                    }
                    val fname = p.fileName?.toString() ?: continue
                    if (fname.equals(canonicalName, ignoreCase = true) &&
                        Files.isRegularFile(p, LinkOption.NOFOLLOW_LINKS)
                    ) {
                        matches += p.toFile()
                    }
                }
            }
            if (matches.size > 1) {
                throw SaveKitException(SaveErrorCode.INVALID_FORMAT)
            }
            if (!preferredExactName.isNullOrEmpty() &&
                preferredExactName.equals(canonicalName, ignoreCase = true)
            ) {
                SavePathSafety.validateRelative(preferredExactName)
                matches.firstOrNull { it.name == preferredExactName }?.let { return it }
            }
            matches.firstOrNull { it.name == canonicalName }?.let { return it }
            return matches.singleOrNull()
        }

        internal fun verifyKeylessUnprotectedMediaStage(originalDir: File, preparedDir: File) {
            val origPfdFile = resolveCaseAwareSaveFileOnDisk(originalDir, null, SavePfdEngine.PFD_FILE_NAME)
                ?: throw SaveKitException(SaveErrorCode.INTEGRITY_FAILED)
            val prepPfdFile = resolveCaseAwareSaveFileOnDisk(preparedDir, null, SavePfdEngine.PFD_FILE_NAME)
                ?: throw SaveKitException(SaveErrorCode.INTEGRITY_FAILED)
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
                val origEntry = resolveCaseAwareSaveFileOnDisk(originalDir, entry.fileName, entry.fileName)
                    ?: throw SaveKitException(SaveErrorCode.INTEGRITY_FAILED)
                val prepEntry = resolveCaseAwareSaveFileOnDisk(preparedDir, entry.fileName, entry.fileName)
                    ?: throw SaveKitException(SaveErrorCode.INTEGRITY_FAILED)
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
            val out = ZeroingByteAccumulator(beforeId.sizeBytes.toInt().coerceAtLeast(32))
            val buf = ByteArray(minOf(65_536L, maxBytes.coerceAtLeast(256L)).toInt())
            var total = 0L
            try {
                Files.newInputStream(safePath, LinkOption.NOFOLLOW_LINKS).use { input ->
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
            } finally {
                buf.fill(0)
                out.clear()
            }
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

        private data class LocalTreeScanPlan(
            val dirRelPaths: List<String>,
            val regularFiles: List<Pair<String, Path>>,
        )

        private fun scanLocalSaveTreeEntriesOnDisk(
            dir: File,
            maxDepth: Int = MAX_SAVE_TREE_DEPTH,
            maxEntries: Int = MAX_SAVE_TREE_ENTRIES,
        ): LocalTreeScanPlan {
            val rootPath = SavePathSafety.requireSafePath(dir)
            if (!Files.isDirectory(rootPath, LinkOption.NOFOLLOW_LINKS)) {
                throw SaveKitException(SaveErrorCode.INVALID_INPUT)
            }
            val dirs = ArrayList<String>()
            val files = ArrayList<Pair<String, Path>>()
            var totalEntries = 0

            fun walkDir(curDir: Path, prefix: String, segmentDepth: Int) {
                val directChildren = ArrayList<Pair<String, Path>>()
                Files.newDirectoryStream(curDir).use { stream ->
                    for (p in stream) {
                        if (segmentDepth > maxDepth) {
                            throw SaveKitException(SaveErrorCode.SIZE_LIMIT_EXCEEDED)
                        }
                        if (++totalEntries > maxEntries) {
                            throw SaveKitException(SaveErrorCode.SIZE_LIMIT_EXCEEDED)
                        }
                        if (Files.isSymbolicLink(p)) {
                            throw SaveKitException(SaveErrorCode.SYMLINK_REJECTED)
                        }
                        val name = p.fileName?.toString() ?: throw SaveKitException(SaveErrorCode.INVALID_INPUT)
                        val rel = if (prefix.isEmpty()) name else "$prefix/$name"
                        SavePathSafety.validateRelative(rel)
                        directChildren += name to p
                    }
                }
                directChildren.sortBy { it.first }
                for ((name, p) in directChildren) {
                    val rel = if (prefix.isEmpty()) name else "$prefix/$name"
                    when {
                        Files.isDirectory(p, LinkOption.NOFOLLOW_LINKS) -> {
                            dirs += rel
                            walkDir(p, rel, segmentDepth + 1)
                        }
                        Files.isRegularFile(p, LinkOption.NOFOLLOW_LINKS) -> {
                            files += rel to p
                        }
                        else -> throw SaveKitException(SaveErrorCode.INVALID_INPUT)
                    }
                }
            }

            walkDir(rootPath, "", segmentDepth = 1)
            dirs.sort()
            files.sortBy { it.first }
            return LocalTreeScanPlan(dirRelPaths = dirs, regularFiles = files)
        }

        internal fun computeDirectoryInventoryOnDisk(
            dir: File,
            maxDepth: Int = MAX_SAVE_TREE_DEPTH,
            maxEntries: Int = MAX_SAVE_TREE_ENTRIES,
        ): Map<String, FileDigestEntry> {
            val plan = scanLocalSaveTreeEntriesOnDisk(dir, maxDepth = maxDepth, maxEntries = maxEntries)
            val map = LinkedHashMap<String, FileDigestEntry>(plan.regularFiles.size)
            for ((rel, path) in plan.regularFiles) {
                map[rel] = computeFileDigestOnDisk(path.toFile())
            }
            return map
        }

        internal fun copyDirectoryTreeVerifiedOnDisk(
            src: File,
            dst: File,
            maxDepth: Int = MAX_SAVE_TREE_DEPTH,
            maxEntries: Int = MAX_SAVE_TREE_ENTRIES,
        ): Map<String, FileDigestEntry> {
            val srcRoot = SavePathSafety.requireSafePath(src)
            val dstRoot = SavePathSafety.requireSafePath(dst)
            if (!Files.isDirectory(srcRoot, LinkOption.NOFOLLOW_LINKS)) {
                throw SaveKitException(SaveErrorCode.INVALID_INPUT)
            }
            if (dstRoot.startsWith(srcRoot) || srcRoot.startsWith(dstRoot)) {
                throw SaveKitException(SaveErrorCode.INVALID_INPUT)
            }
            val plan = scanLocalSaveTreeEntriesOnDisk(srcRoot.toFile(), maxDepth = maxDepth, maxEntries = maxEntries)
            val sourceInventory = LinkedHashMap<String, FileDigestEntry>(plan.regularFiles.size)
            for ((rel, path) in plan.regularFiles) {
                sourceInventory[rel] = computeFileDigestOnDisk(path.toFile())
            }
            Files.createDirectories(dstRoot)
            for (dirRel in plan.dirRelPaths) {
                val targetDir = dstRoot.resolve(dirRel)
                if (Files.isSymbolicLink(targetDir)) throw SaveKitException(SaveErrorCode.SYMLINK_REJECTED)
                Files.createDirectories(targetDir)
            }
            for ((rel, srcFilePath) in plan.regularFiles) {
                val targetFile = dstRoot.resolve(rel)
                targetFile.parent?.let { parent ->
                    if (Files.isSymbolicLink(parent)) throw SaveKitException(SaveErrorCode.SYMLINK_REJECTED)
                    Files.createDirectories(parent)
                }
                copyRegularFileCreateNewOnDisk(srcFilePath.toFile(), targetFile.toFile())
            }
            val copiedInventory = computeDirectoryInventoryOnDisk(
                dir = dstRoot.toFile(),
                maxDepth = maxDepth,
                maxEntries = maxEntries,
            )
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

        private val ANDROID_URI_RUNTIME_ACTIVE: Boolean =
            runCatching { Uri.parse("content://probe") != null }.getOrDefault(false)

        private val SAF_CHILD_PROJECTION = arrayOf(
            DocumentsContract.Document.COLUMN_DOCUMENT_ID,
            DocumentsContract.Document.COLUMN_DISPLAY_NAME,
            DocumentsContract.Document.COLUMN_MIME_TYPE,
            DocumentsContract.Document.COLUMN_SIZE,
            DocumentsContract.Document.COLUMN_LAST_MODIFIED,
            DocumentsContract.Document.COLUMN_FLAGS,
        )

        internal fun buildSafLibraryItemId(
            relSegments: List<String>,
            folderName: String,
            documentUriString: String?,
        ): String {
            val relKey = relSegments.joinToString("/").ifBlank { folderName }
            val cleanUri = documentUriString?.trim()?.takeIf { it.isNotEmpty() }
                ?: return "saf:$relKey"
            val digestBytes = MessageDigest.getInstance("SHA-256")
                .digest(cleanUri.toByteArray(Charsets.UTF_8))
            val hex24 = buildString(24) {
                for (i in 0 until 12) {
                    val v = digestBytes[i].toInt() and 0xFF
                    append(HEX_UPPER[v ushr 4].lowercaseChar())
                    append(HEX_UPPER[v and 0x0F].lowercaseChar())
                }
            }
            return "saf:$relKey#$hex24"
        }

        internal fun canUseLocalRawDocumentFallback(dir: DocumentFile): Boolean {
            val uri: Uri? = try {
                dir.uri
            } catch (_: Throwable) {
                return false
            }
            if (uri != null) {
                val scheme = try {
                    uri.scheme
                } catch (_: Throwable) {
                    null
                }
                return scheme.equals("file", ignoreCase = true)
            }
            if (ANDROID_URI_RUNTIME_ACTIVE) {
                return false
            }
            val clsName = dir.javaClass.name
            return clsName.startsWith("androidx.documentfile.provider.") &&
                !clsName.endsWith("TreeDocumentFile") &&
                !clsName.endsWith("SingleDocumentFile")
        }

        internal fun openSafChildrenIteratorFromCursor(
            cursor: Cursor,
            context: Context? = null,
            buildChildUri: (String) -> Uri? = { null },
            buildChildUriString: (String) -> String? = { docId -> buildChildUri(docId)?.toString() },
            resolveBackingDocument: ((String) -> DocumentFile?)? = null,
            readExtraLoading: (Cursor) -> Boolean = { c ->
                c.extras?.getBoolean(DocumentsContract.EXTRA_LOADING) == true
            },
            readExtraError: (Cursor) -> String? = { c ->
                c.extras?.getString(DocumentsContract.EXTRA_ERROR)
            },
        ): Pair<Iterator<SafQueriedEntry>, Closeable> {
            fun inspectCursorExtrasStrict() {
                val isLoading: Boolean
                val errorMessage: String?
                try {
                    isLoading = readExtraLoading(cursor)
                    errorMessage = readExtraError(cursor)
                } catch (oce: OperationCanceledException) {
                    throw oce
                } catch (ce: CancellationException) {
                    throw ce
                } catch (sk: SaveKitException) {
                    throw sk
                } catch (t: Throwable) {
                    throw SaveKitException(SaveErrorCode.IO_ERROR, t.message, t)
                }
                if (isLoading || !errorMessage.isNullOrEmpty()) {
                    throw SaveKitException(SaveErrorCode.IO_ERROR, errorMessage ?: "SAF cursor loading incomplete")
                }
            }

            try {
                inspectCursorExtrasStrict()
            } catch (t: Throwable) {
                runCatching { cursor.close() }
                throw t
            }

            val iterator = object : Iterator<SafQueriedEntry> {
                private var state = 0 // 0 = unknown, 1 = hasNext, -1 = exhausted

                override fun hasNext(): Boolean {
                    if (state == 0) {
                        val moved = try {
                            cursor.moveToNext()
                        } catch (oce: OperationCanceledException) {
                            throw oce
                        } catch (ce: CancellationException) {
                            throw ce
                        } catch (sk: SaveKitException) {
                            throw sk
                        } catch (t: Throwable) {
                            throw SaveKitException(SaveErrorCode.IO_ERROR, t.message, t)
                        }
                        if (!moved) {
                            inspectCursorExtrasStrict()
                            state = -1
                        } else {
                            state = 1
                        }
                    }
                    return state == 1
                }

                override fun next(): SafQueriedEntry {
                    if (!hasNext()) throw NoSuchElementException()
                    state = 0
                    try {
                        val docId = if (cursor.isNull(0)) null else cursor.getString(0)
                        val dispName = if (cursor.isNull(1)) null else cursor.getString(1)
                        val mime = if (cursor.isNull(2)) null else cursor.getString(2)
                        val sz = if (cursor.isNull(3)) 0L else cursor.getLong(3)
                        val mtime = if (cursor.isNull(4)) 0L else cursor.getLong(4)
                        val flags = if (cursor.isNull(5)) 0 else cursor.getInt(5)
                        val childUri = if (!docId.isNullOrBlank()) buildChildUri(docId) else null
                        val childUriStr = if (!docId.isNullOrBlank()) {
                            buildChildUriString(docId)?.trim()?.takeIf { it.isNotEmpty() }
                                ?: childUri?.toString()?.trim()?.takeIf { it.isNotEmpty() }
                        } else {
                            null
                        }
                        val backingDoc = if (!docId.isNullOrBlank() && resolveBackingDocument != null) {
                            resolveBackingDocument(docId)
                        } else {
                            null
                        }
                        return SafQueriedEntry(
                            docUri = childUri,
                            displayName = dispName,
                            mimeType = mime,
                            sizeBytes = sz,
                            lastModifiedMs = mtime,
                            docFlags = flags,
                            context = context,
                            explicitDocumentFile = backingDoc,
                            documentUriString = childUriStr,
                            cursorConfirmed = true,
                        )
                    } catch (oce: OperationCanceledException) {
                        throw oce
                    } catch (ce: CancellationException) {
                        throw ce
                    } catch (sk: SaveKitException) {
                        throw sk
                    } catch (t: Throwable) {
                        throw SaveKitException(SaveErrorCode.IO_ERROR, t.message, t)
                    }
                }
            }
            return iterator to Closeable { runCatching { cursor.close() } }
        }

        internal fun openSafChildrenCursorDefault(
            context: Context,
            treeUri: Uri?,
            dir: DocumentFile,
            cancellationSignal: CancellationSignal?,
            registerCancelCallback: ((() -> Unit) -> Unit),
        ): Pair<Iterator<SafQueriedEntry>, Closeable>? {
            val dirUri = try {
                dir.uri
            } catch (t: Throwable) {
                throw SaveKitException(SaveErrorCode.IO_ERROR, t.message, t)
            } ?: return null
            val effTreeUri = treeUri ?: dirUri
            val treeScheme = runCatching { effTreeUri.scheme }.getOrNull()
            val dirScheme = runCatching { dirUri.scheme }.getOrNull()
            if (treeScheme != "content" || dirScheme != "content") {
                return null
            }
            registerCancelCallback { runCatching { cancellationSignal?.cancel() } }
            val parentDocId = try {
                DocumentsContract.getDocumentId(dirUri)
            } catch (_: Throwable) {
                try {
                    DocumentsContract.getTreeDocumentId(effTreeUri)
                } catch (t: Throwable) {
                    throw SaveKitException(SaveErrorCode.IO_ERROR, t.message, t)
                }
            }
            val childrenUri = try {
                DocumentsContract.buildChildDocumentsUriUsingTree(effTreeUri, parentDocId)
            } catch (t: Throwable) {
                throw SaveKitException(SaveErrorCode.IO_ERROR, t.message, t)
            }
            val cursor: Cursor = try {
                context.contentResolver.query(
                    childrenUri,
                    SAF_CHILD_PROJECTION,
                    null,
                    null,
                    null,
                    cancellationSignal,
                )
            } catch (oce: OperationCanceledException) {
                throw oce
            } catch (ce: CancellationException) {
                throw ce
            } catch (sk: SaveKitException) {
                throw sk
            } catch (t: Throwable) {
                throw SaveKitException(SaveErrorCode.IO_ERROR, t.message, t)
            } ?: throw SaveKitException(SaveErrorCode.IO_ERROR)

            return openSafChildrenIteratorFromCursor(
                cursor = cursor,
                context = context,
                buildChildUri = { docId ->
                    try {
                        DocumentsContract.buildDocumentUriUsingTree(effTreeUri, docId)
                    } catch (t: Throwable) {
                        throw SaveKitException(SaveErrorCode.IO_ERROR, t.message, t)
                    }
                },
            )
        }

        internal fun streamSafChildrenStrictStatic(
            dir: DocumentFile,
            context: Context? = null,
            treeUri: Uri? = null,
            queryOpener: (
                context: Context,
                treeUri: Uri?,
                dir: DocumentFile,
                cancellationSignal: CancellationSignal?,
                registerCancelCallback: ((() -> Unit) -> Unit),
            ) -> Pair<Iterator<SafQueriedEntry>, Closeable>? = ::openSafChildrenCursorDefault,
            onEntry: (SafQueriedEntry) -> Boolean,
        ) {
            val queryPair = if (context != null) {
                try {
                    queryOpener(context, treeUri, dir, null) {}
                } catch (oce: OperationCanceledException) {
                    throw CancellationException(oce.message).apply { initCause(oce) }
                }
            } else {
                null
            }
            if (queryPair != null) {
                val (iter, closeable) = queryPair
                closeable.use {
                    while (true) {
                        val hasMore = try {
                            iter.hasNext()
                        } catch (oce: OperationCanceledException) {
                            throw CancellationException(oce.message).apply { initCause(oce) }
                        }
                        if (!hasMore) break
                        val entry = try {
                            iter.next()
                        } catch (oce: OperationCanceledException) {
                            throw CancellationException(oce.message).apply { initCause(oce) }
                        }
                        if (!onEntry(entry)) break
                    }
                }
                return
            }
            if (!canUseLocalRawDocumentFallback(dir) || !dir.isDirectory || !dir.canRead()) {
                throw SaveKitException(SaveErrorCode.IO_ERROR)
            }
            val rawChildren = dir.listFiles()
            for (rawDoc in rawChildren) {
                val entry = SafQueriedEntry.fromDocumentFile(rawDoc, context)
                if (!onEntry(entry)) break
            }
        }

        internal fun hasValidSafQueriedEntryUri(entry: SafQueriedEntry): Boolean {
            if (!entry.effectiveUriString.isNullOrBlank()) {
                return true
            }
            val backing = entry.explicitDocumentFile
            if (backing != null) {
                return hasValidSafDocumentUriDefault(backing)
            }
            val uri: Uri = entry.docUri ?: return false
            val raw: String? = uri.toString()
            return !raw.isNullOrBlank()
        }

        internal fun validateSafQueriedEntryStrict(entry: SafQueriedEntry): String {
            if (!hasValidSafQueriedEntryUri(entry)) {
                throw SaveKitException(SaveErrorCode.IO_ERROR)
            }
            val rawName = entry.name
            if (rawName.isNullOrBlank()) {
                throw SaveKitException(SaveErrorCode.IO_ERROR)
            }
            if (rawName == "." || rawName == ".." || '/' in rawName || '\\' in rawName) {
                throw SaveKitException(SaveErrorCode.PATH_TRAVERSAL)
            }
            SavePathSafety.validateRelative(rawName)
            val isDir = entry.isDirectory
            val isFile = entry.isFile
            if ((!isDir && !isFile) || (isDir && isFile)) {
                throw SaveKitException(SaveErrorCode.IO_ERROR)
            }
            return rawName
        }

        internal fun hasValidSafDocumentUriDefault(doc: DocumentFile): Boolean {
            val uri: Uri? = try {
                doc.uri
            } catch (_: Throwable) {
                return false
            }
            if (uri != null) {
                val raw: String? = uri.toString()
                return !raw.isNullOrBlank()
            }
            if (ANDROID_URI_RUNTIME_ACTIVE) {
                return false
            }
            return doc.javaClass.name.startsWith("androidx.documentfile.provider.") && doc.canRead()
        }

        internal fun validateSafChildDocumentStrict(child: DocumentFile): String {
            if (!hasValidSafDocumentUriDefault(child)) {
                throw SaveKitException(SaveErrorCode.IO_ERROR)
            }
            val rawName = child.name
            if (rawName.isNullOrBlank()) {
                throw SaveKitException(SaveErrorCode.IO_ERROR)
            }
            if (rawName == "." || rawName == ".." || '/' in rawName || '\\' in rawName) {
                throw SaveKitException(SaveErrorCode.PATH_TRAVERSAL)
            }
            SavePathSafety.validateRelative(rawName)
            val isDir = child.isDirectory
            val isFile = child.isFile
            if ((!isDir && !isFile) || (isDir && isFile)) {
                throw SaveKitException(SaveErrorCode.IO_ERROR)
            }
            return rawName
        }

        internal fun newFixedSafStagingFileName(isBackup: Boolean): String {
            val hex16 = UUID.randomUUID().toString().replace("-", "").take(16).lowercase(Locale.ROOT)
            return if (isBackup) ".cdk_bak_$hex16" else ".cdk_tmp_$hex16"
        }

        internal fun corroborateSafEntryAndBackingDocStrict(entry: SafQueriedEntry): Pair<String, DocumentFile> {
            val name = validateSafQueriedEntryStrict(entry)
            val doc = entry.resolveDocumentFile()
                ?: throw SaveKitException(SaveErrorCode.IO_ERROR)
            val docName = validateSafChildDocumentStrict(doc)
            if (docName != name || doc.isDirectory != entry.isDirectory || doc.isFile != entry.isFile) {
                throw SaveKitException(SaveErrorCode.IO_ERROR)
            }
            return name to doc
        }

        internal fun deleteSafConfirmedFileStrict(
            entry: SafQueriedEntry,
            safDocDeleter: (DocumentFile) -> Boolean = { it.delete() },
        ): Boolean {
            if (!entry.isFile || entry.isDirectory) {
                throw SaveKitException(SaveErrorCode.IO_ERROR)
            }
            val (_, doc) = corroborateSafEntryAndBackingDocStrict(entry)
            if (!doc.isFile || doc.isDirectory) {
                throw SaveKitException(SaveErrorCode.IO_ERROR)
            }
            return safDocDeleter(doc)
        }

        private class ValidatedSafTreeNode(
            val doc: DocumentFile,
            val name: String,
            val isDirectory: Boolean,
            val isFile: Boolean,
            val children: List<ValidatedSafTreeNode>,
        )

        private fun snapshotValidatedSafSubtreeStrict(
            safDir: DocumentFile,
            depth: Int,
            totalEntries: IntArray = IntArray(1),
            context: Context? = null,
            treeUri: Uri? = null,
            queryOpener: (
                context: Context,
                treeUri: Uri?,
                dir: DocumentFile,
                cancellationSignal: CancellationSignal?,
                registerCancelCallback: ((() -> Unit) -> Unit),
            ) -> Pair<Iterator<SafQueriedEntry>, Closeable>? = ::openSafChildrenCursorDefault,
        ): ValidatedSafTreeNode {
            val seenSafNames = HashSet<String>()
            val directEntries = ArrayList<Triple<SafQueriedEntry, String, DocumentFile>>()
            streamSafChildrenStrictStatic(
                dir = safDir,
                context = context,
                treeUri = treeUri,
                queryOpener = queryOpener,
            ) { safChild ->
                if (depth > MAX_SAVE_TREE_DEPTH) {
                    throw SaveKitException(SaveErrorCode.SIZE_LIMIT_EXCEEDED)
                }
                if (++totalEntries[0] > MAX_SAVE_TREE_ENTRIES) {
                    throw SaveKitException(SaveErrorCode.SIZE_LIMIT_EXCEEDED)
                }
                val (name, childDoc) = corroborateSafEntryAndBackingDocStrict(safChild)
                if (!seenSafNames.add(name)) {
                    throw SaveKitException(SaveErrorCode.IO_ERROR)
                }
                directEntries += Triple(safChild, name, childDoc)
                true
            }
            val builtChildren = ArrayList<ValidatedSafTreeNode>(directEntries.size)
            for ((entry, name, childDoc) in directEntries) {
                if (entry.isDirectory) {
                    val sub = snapshotValidatedSafSubtreeStrict(
                        safDir = childDoc,
                        depth = depth + 1,
                        totalEntries = totalEntries,
                        context = context,
                        treeUri = treeUri,
                        queryOpener = queryOpener,
                    )
                    builtChildren += ValidatedSafTreeNode(
                        doc = childDoc,
                        name = name,
                        isDirectory = true,
                        isFile = false,
                        children = sub.children,
                    )
                } else if (entry.isFile) {
                    builtChildren += ValidatedSafTreeNode(
                        doc = childDoc,
                        name = name,
                        isDirectory = false,
                        isFile = true,
                        children = emptyList(),
                    )
                } else {
                    throw SaveKitException(SaveErrorCode.IO_ERROR)
                }
            }
            return ValidatedSafTreeNode(
                doc = safDir,
                name = safDir.name.orEmpty(),
                isDirectory = true,
                isFile = false,
                children = builtChildren,
            )
        }

        private fun deleteValidatedSafNodeRecursive(
            node: ValidatedSafTreeNode,
            requireSelfValidatedName: Boolean = true,
        ): Boolean {
            if (node.isDirectory && !node.isFile) {
                for (child in node.children) {
                    if (!deleteValidatedSafNodeRecursive(child, requireSelfValidatedName = true)) return false
                }
                val docName = validateSafChildDocumentStrict(node.doc)
                if ((requireSelfValidatedName && docName != node.name) || !node.doc.isDirectory || node.doc.isFile) {
                    throw SaveKitException(SaveErrorCode.IO_ERROR)
                }
                return node.doc.delete()
            }
            if (node.isFile && !node.isDirectory) {
                val docName = validateSafChildDocumentStrict(node.doc)
                if (docName != node.name || !node.doc.isFile || node.doc.isDirectory) {
                    throw SaveKitException(SaveErrorCode.IO_ERROR)
                }
                return node.doc.delete()
            }
            throw SaveKitException(SaveErrorCode.IO_ERROR)
        }

        private fun prevalidateSafSubtreeBeforePrune(
            safDir: DocumentFile,
            depth: Int,
            context: Context? = null,
            treeUri: Uri? = null,
            queryOpener: (
                context: Context,
                treeUri: Uri?,
                dir: DocumentFile,
                cancellationSignal: CancellationSignal?,
                registerCancelCallback: ((() -> Unit) -> Unit),
            ) -> Pair<Iterator<SafQueriedEntry>, Closeable>? = ::openSafChildrenCursorDefault,
        ) {
            snapshotValidatedSafSubtreeStrict(
                safDir = safDir,
                depth = depth,
                totalEntries = IntArray(1),
                context = context,
                treeUri = treeUri,
                queryOpener = queryOpener,
            )
        }

        internal fun collectDirectoryRelPathsOnDisk(
            dir: File,
            maxDepth: Int = MAX_SAVE_TREE_DEPTH,
            maxEntries: Int = MAX_SAVE_TREE_ENTRIES,
        ): Set<String> {
            val plan = scanLocalSaveTreeEntriesOnDisk(dir, maxDepth = maxDepth, maxEntries = maxEntries)
            return LinkedHashSet(plan.dirRelPaths)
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
            expectedDirRelPaths: Set<String> = emptySet(),
            context: Context? = null,
            treeUri: Uri? = null,
            queryOpener: (
                context: Context,
                treeUri: Uri?,
                dir: DocumentFile,
                cancellationSignal: CancellationSignal?,
                registerCancelCallback: ((() -> Unit) -> Unit),
            ) -> Pair<Iterator<SafQueriedEntry>, Closeable>? = ::openSafChildrenCursorDefault,
        ) {
            val validatedRoot = snapshotValidatedSafSubtreeStrict(
                safDir = safDir,
                depth = depth,
                totalEntries = IntArray(1),
                context = context,
                treeUri = treeUri,
                queryOpener = queryOpener,
            )
            pruneValidatedSafNodeFromInventory(
                node = validatedRoot,
                expectedInventory = expectedInventory,
                prefix = prefix,
                expectedDirRelPaths = expectedDirRelPaths,
            )
        }

        private fun pruneValidatedSafNodeFromInventory(
            node: ValidatedSafTreeNode,
            expectedInventory: Map<String, FileDigestEntry>,
            prefix: String,
            expectedDirRelPaths: Set<String>,
        ) {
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
            for (dirRel in expectedDirRelPaths) {
                val rest = if (prefixWithSlash.isEmpty()) {
                    dirRel
                } else if (dirRel.startsWith(prefixWithSlash)) {
                    dirRel.removePrefix(prefixWithSlash)
                } else {
                    continue
                }
                if (rest.isNotEmpty()) {
                    val slashIdx = rest.indexOf('/')
                    expectedDirs += if (slashIdx >= 0) rest.substring(0, slashIdx) else rest
                }
            }
            for (safChild in node.children) {
                val name = safChild.name
                when {
                    name in expectedDirs -> {
                        if (!safChild.isDirectory) {
                            if (!deleteValidatedSafNodeRecursive(safChild)) {
                                throw SaveKitException(SaveErrorCode.IO_ERROR)
                            }
                        } else {
                            pruneValidatedSafNodeFromInventory(
                                node = safChild,
                                expectedInventory = expectedInventory,
                                prefix = if (prefix.isEmpty()) name else "$prefix/$name",
                                expectedDirRelPaths = expectedDirRelPaths,
                            )
                        }
                    }
                    name in expectedFiles -> {
                        if (!safChild.isFile) {
                            if (!deleteValidatedSafNodeRecursive(safChild)) {
                                throw SaveKitException(SaveErrorCode.IO_ERROR)
                            }
                        }
                    }
                    else -> {
                        if (!deleteValidatedSafNodeRecursive(safChild)) {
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
            context: Context? = null,
            treeUri: Uri? = null,
            queryOpener: (
                context: Context,
                treeUri: Uri?,
                dir: DocumentFile,
                cancellationSignal: CancellationSignal?,
                registerCancelCallback: ((() -> Unit) -> Unit),
            ) -> Pair<Iterator<SafQueriedEntry>, Closeable>? = ::openSafChildrenCursorDefault,
        ) {
            val validatedRoot = snapshotValidatedSafSubtreeStrict(
                safDir = safDir,
                depth = depth,
                totalEntries = IntArray(1),
                context = context,
                treeUri = treeUri,
                queryOpener = queryOpener,
            )
            pruneValidatedSafNodeAgainstLocalDir(
                node = validatedRoot,
                localDir = localDir,
                totalLocalEntries = IntArray(1),
            )
        }

        private fun pruneValidatedSafNodeAgainstLocalDir(
            node: ValidatedSafTreeNode,
            localDir: File,
            totalLocalEntries: IntArray,
        ) {
            val localDirPath = SavePathSafety.requireSafePath(localDir)
            if (!Files.isDirectory(localDirPath, LinkOption.NOFOLLOW_LINKS)) {
                throw SaveKitException(SaveErrorCode.INVALID_INPUT)
            }
            val expectedLocal = HashMap<String, Pair<File, Boolean>>()
            Files.newDirectoryStream(localDirPath).use { stream ->
                for (p in stream) {
                    if (++totalLocalEntries[0] > MAX_SAVE_TREE_ENTRIES) {
                        throw SaveKitException(SaveErrorCode.SIZE_LIMIT_EXCEEDED)
                    }
                    if (Files.isSymbolicLink(p)) {
                        throw SaveKitException(SaveErrorCode.SYMLINK_REJECTED)
                    }
                    val cname = p.fileName?.toString() ?: throw SaveKitException(SaveErrorCode.INVALID_INPUT)
                    SavePathSafety.validateRelative(cname)
                    if (Files.isDirectory(p, LinkOption.NOFOLLOW_LINKS)) {
                        expectedLocal[cname] = p.toFile() to true
                    } else if (Files.isRegularFile(p, LinkOption.NOFOLLOW_LINKS)) {
                        expectedLocal[cname] = p.toFile() to false
                    }
                }
            }
            for (safChild in node.children) {
                val expected = expectedLocal[safChild.name]
                if (expected == null) {
                    if (!deleteValidatedSafNodeRecursive(safChild)) {
                        throw SaveKitException(SaveErrorCode.IO_ERROR)
                    }
                    continue
                }
                val (expectedFile, expectedIsDir) = expected
                if (expectedIsDir) {
                    if (!safChild.isDirectory) {
                        if (!deleteValidatedSafNodeRecursive(safChild)) {
                            throw SaveKitException(SaveErrorCode.IO_ERROR)
                        }
                    } else {
                        pruneValidatedSafNodeAgainstLocalDir(safChild, expectedFile, totalLocalEntries)
                    }
                } else if (!safChild.isFile) {
                    if (!deleteValidatedSafNodeRecursive(safChild)) {
                        throw SaveKitException(SaveErrorCode.IO_ERROR)
                    }
                }
            }
        }

        internal fun deleteSafTreeRecursiveOnSaf(
            node: DocumentFile,
            depth: Int = 1,
            context: Context? = null,
            treeUri: Uri? = null,
            expectedDirEntry: SafQueriedEntry? = null,
            queryOpener: (
                context: Context,
                treeUri: Uri?,
                dir: DocumentFile,
                cancellationSignal: CancellationSignal?,
                registerCancelCallback: ((() -> Unit) -> Unit),
            ) -> Pair<Iterator<SafQueriedEntry>, Closeable>? = ::openSafChildrenCursorDefault,
        ): Boolean {
            if (depth > MAX_SAVE_TREE_DEPTH + 1) throw SaveKitException(SaveErrorCode.SIZE_LIMIT_EXCEEDED)
            val rootName = if (expectedDirEntry != null) {
                if (!expectedDirEntry.isDirectory || expectedDirEntry.isFile) {
                    throw SaveKitException(SaveErrorCode.IO_ERROR)
                }
                val (entryName, _) = corroborateSafEntryAndBackingDocStrict(expectedDirEntry)
                val docName = validateSafChildDocumentStrict(node)
                if (docName != entryName || !node.isDirectory || node.isFile) {
                    throw SaveKitException(SaveErrorCode.IO_ERROR)
                }
                entryName
            } else {
                val docName = validateSafChildDocumentStrict(node)
                if (!node.isDirectory || node.isFile) {
                    throw SaveKitException(SaveErrorCode.IO_ERROR)
                }
                docName
            }
            val validatedSnapshot = snapshotValidatedSafSubtreeStrict(
                safDir = node,
                depth = depth,
                totalEntries = IntArray(1),
                context = context,
                treeUri = treeUri,
                queryOpener = queryOpener,
            )
            val rootValidated = ValidatedSafTreeNode(
                doc = node,
                name = rootName,
                isDirectory = true,
                isFile = false,
                children = validatedSnapshot.children,
            )
            return deleteValidatedSafNodeRecursive(rootValidated, requireSelfValidatedName = true)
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

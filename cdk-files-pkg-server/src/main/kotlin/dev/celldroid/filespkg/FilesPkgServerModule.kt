package dev.celldroid.filespkg

import dev.celldroid.api.AuditCheckItem
import dev.celldroid.api.CellModule
import dev.celldroid.api.ConsoleLineItem
import dev.celldroid.api.HostServices
import dev.celldroid.api.ModuleDocuments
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
import java.net.URI
import java.nio.file.Files
import java.time.Instant
import java.time.ZoneOffset
import java.time.format.DateTimeFormatter
import java.util.Collections
import java.util.Locale
import java.util.concurrent.atomic.AtomicBoolean
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put

/**
 * Entrada do módulo opcional `files-pkg-server` (API v2):
 * - Página 0 (`Arquivos`): gerenciador de arquivos em dois painéis (Local, USB/SAF e FTP do Console).
 * - Página 1 (`Servidor PKG`): servidor HTTP/1.1 local limitado aos pacotes `.pkg` selecionados na sessão.
 */
class FilesPkgServerModule : CellModule {
    override val id: String = MODULE_ID
    override val apiVersion: Int = 2

    private val activeControllers = Collections.synchronizedSet(LinkedHashSet<FilesPkgServerController>())

    override fun createScreen(host: HostServices, launchUri: String?): ModuleScreenController {
        lateinit var created: FilesPkgServerController
        created = FilesPkgServerController(
            host = host,
            launchUri = launchUri,
            onDisposed = { activeControllers.remove(created) },
        )
        activeControllers.add(created)
        return created
    }

    override fun onUnload() {
        val snapshot = synchronized(activeControllers) {
            activeControllers.toList().also { activeControllers.clear() }
        }
        snapshot.forEach { controller ->
            runCatching { controller.shutdownOnModuleUnload() }
        }
    }

    internal fun activeControllerCount(): Int = activeControllers.size

    companion object {
        const val MODULE_ID = "files-pkg-server"
    }
}

class FilesPkgServerController(
    private val host: HostServices,
    launchUri: String? = null,
    ftpClient: FtpFileClient = FtpFileClient(),
    pkgServerFactory: () -> LocalPkgHttpServer = { LocalPkgHttpServer() },
    freeSpaceProvider: ((File) -> Long)? = null,
    private val onDisposed: (() -> Unit)? = null,
) : PagedModuleController {

    private sealed interface PendingConfirmation {
        data class Delete(
            val paneId: PaneId,
            val count: Int,
            val locationLabel: String,
        ) : PendingConfirmation

        data class OverwriteTransfer(
            val fromPane: PaneId,
            val toPane: PaneId,
            val move: Boolean,
            val conflicts: List<String>,
        ) : PendingConfirmation

        data class OverwriteRename(
            val paneId: PaneId,
            val newName: String,
            val conflicts: List<String>,
        ) : PendingConfirmation
    }

    private data class FtpFormFields(
        var host: String = "",
        var port: String = FtpFileClient.DEFAULT_PORT.toString(),
        var username: String = FtpFileClient.DEFAULT_USER,
        var password: String = "",
        var remotePath: String = "/dev_hdd0",
    )

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val servicesV2: ModuleServicesV2? = host as? ModuleServicesV2
    private val documents: ModuleDocuments? = servicesV2?.documents
    private val stateLock = Any()
    private val disposed = AtomicBoolean(false)

    internal val fileManager: DualPaneFileManager = if (freeSpaceProvider != null) {
        DualPaneFileManager(
            localRootDir = File(host.storage.defaultOutputDir),
            documents = documents,
            ftpClient = ftpClient,
            freeSpaceProvider = freeSpaceProvider,
        )
    } else {
        DualPaneFileManager(
            localRootDir = File(host.storage.defaultOutputDir),
            documents = documents,
            ftpClient = ftpClient,
        )
    }

    internal val pkgServer: LocalPkgHttpServer = pkgServerFactory()

    private var activePane: PaneId = PaneId.A
    private var selectedPage: Int = 0
    private val ftpForms = mutableMapOf(
        PaneId.A to FtpFormFields(),
        PaneId.B to FtpFormFields(),
    )
    private val favorites = ArrayList<FavoriteLocation>()
    private var selectedFavoriteId: String? = null
    private var nameInput: String = ""
    private var pendingConfirm: PendingConfirmation? = null
    private var filesErrorBanner: UiBanner? = null
    private var lastInspectedProps: SelectionProperties? = null
    private var filesBusy: Boolean = false
    private var filesStatusMessage: String? = null
    private var filesProgressFraction: Float? = null
    private var filesProgressDetail: String? = null

    private var serverHostInput: String = "127.0.0.1"
    private var serverPortInput: String = LocalPkgHttpServer.DEFAULT_PORT.toString()
    private var selectedSharedPkgIds: Set<String> = emptySet()
    private var serverBusy: Boolean = false
    private var serverErrorBanner: UiBanner? = null
    private var serverForegroundJob: Job? = null
    private val serverForegroundActive = AtomicBoolean(false)

    private val stagedInspectFiles = Collections.synchronizedList(ArrayList<File>())
    private var activityLog: List<ConsoleLineItem> = emptyList()

    private val _filesPage: MutableStateFlow<ModuleScreenSpec>
    private val _serverPage: MutableStateFlow<ModuleScreenSpec>

    override val pageTitles: List<String>
        get() = listOf(t("page.files"), t("page.server"))

    override val state: StateFlow<ModuleScreenSpec>
        get() = _filesPage.asStateFlow()

    override fun page(index: Int): StateFlow<ModuleScreenSpec> = when (index) {
        1 -> _serverPage.asStateFlow()
        else -> _filesPage.asStateFlow()
    }

    override fun onPageSelected(index: Int) {
        synchronized(stateLock) {
            selectedPage = index.coerceIn(0, 1)
        }
    }

    init {
        loadSavedPreferences()
        detectDefaultServerHost()
        initializeLocalPanes(launchUri)

        _filesPage = MutableStateFlow(synchronized(stateLock) { buildFilesPageSpecLocked() })
        _serverPage = MutableStateFlow(synchronized(stateLock) { buildServerPageSpecLocked() })

        scope.launch {
            host.localeTag.collect {
                renderBothPages()
            }
        }
        scope.launch {
            pkgServer.state.collect { snap ->
                synchronized(stateLock) {
                    val validIds = snap.sharedItems.mapTo(HashSet()) { it.id }
                    selectedSharedPkgIds = selectedSharedPkgIds.intersect(validIds)
                }
                renderServerPage()
            }
        }
    }

    override fun onAction(actionId: String, payload: Map<String, String>) {
        if (disposed.get() || !scope.isActive) return
        when {
            actionId.startsWith("fm.") -> handleFilesAction(actionId, payload)
            actionId.startsWith("srv.") -> handleServerAction(actionId, payload)
        }
    }

    override fun onDispose() {
        if (!disposed.compareAndSet(false, true)) return
        runCatching { serverForegroundJob?.cancel() }
        runCatching { pkgServer.close() }
        synchronized(stateLock) {
            ftpForms.values.forEach { it.password = "" }
        }
        cleanupStagedInspectFiles()
        scope.cancel()
        onDisposed?.invoke()
    }

    internal fun shutdownOnModuleUnload() {
        onDispose()
    }

    // ------------------------------------------------------------------ Ações da aba Arquivos (fm.*)

    private fun handleFilesAction(actionId: String, payload: Map<String, String>) {
        when (actionId) {
            "fm.selectActivePane" -> {
                val chosen = (payload["optionId"] ?: payload["selected"] ?: payload["value"]).orEmpty()
                val next = PaneId.entries.firstOrNull { it.name.equals(chosen, ignoreCase = true) } ?: return
                synchronized(stateLock) {
                    activePane = next
                    pendingConfirm = null
                }
                renderFilesPage()
            }

            "fm.inputName" -> {
                synchronized(stateLock) {
                    nameInput = payload["value"].orEmpty()
                }
                renderFilesPage()
            }

            "fm.inputFtpHost.A", "fm.inputFtpHost.B" -> {
                val paneId = extractPaneSuffix(actionId)
                val v = payload["value"].orEmpty()
                synchronized(stateLock) { ftpForms.getValue(paneId).host = v }
                savePrefString("ftp.host.${paneId.name}", v.trim())
                renderFilesPage()
            }

            "fm.inputFtpPort.A", "fm.inputFtpPort.B" -> {
                val paneId = extractPaneSuffix(actionId)
                val v = payload["value"].orEmpty()
                synchronized(stateLock) { ftpForms.getValue(paneId).port = v }
                savePrefString("ftp.port.${paneId.name}", v.trim())
                renderFilesPage()
            }

            "fm.inputFtpUser.A", "fm.inputFtpUser.B" -> {
                val paneId = extractPaneSuffix(actionId)
                val v = payload["value"].orEmpty()
                synchronized(stateLock) { ftpForms.getValue(paneId).username = v }
                savePrefString("ftp.user.${paneId.name}", v.trim())
                renderFilesPage()
            }

            "fm.inputFtpPass.A", "fm.inputFtpPass.B" -> {
                val paneId = extractPaneSuffix(actionId)
                val v = payload["value"].orEmpty()
                // Senha nunca é persistida em preferências ou logs.
                synchronized(stateLock) { ftpForms.getValue(paneId).password = v }
                renderFilesPage()
            }

            "fm.inputFtpPath.A", "fm.inputFtpPath.B" -> {
                val paneId = extractPaneSuffix(actionId)
                val v = payload["value"].orEmpty()
                synchronized(stateLock) { ftpForms.getValue(paneId).remotePath = v }
                savePrefString("ftp.path.${paneId.name}", v.trim())
                renderFilesPage()
            }

            "fm.tree.A", "fm.tree.B" -> {
                val paneId = extractPaneSuffix(actionId)
                synchronized(stateLock) {
                    activePane = paneId
                    val p = fileManager.pane(paneId)
                    val nextQuery = payload["query"] ?: p.searchQuery
                    fileManager.setSearchQuery(paneId, nextQuery)
                    val resolved = resolveTreeSelection(
                        payload = payload,
                        entries = p.entries.map { TreeCandidate(it.id, it.name, if (it.isDirectory) t("fm.dirTag") else it.displayPath) },
                        currentSelected = p.selectedIds,
                        query = nextQuery,
                        multiSelect = true,
                    )
                    fileManager.updateSelection(paneId, resolved)
                    pendingConfirm = null
                    lastInspectedProps = null
                }
                renderFilesPage()
            }

            "fm.setSort.A", "fm.setSort.B" -> {
                val paneId = extractPaneSuffix(actionId)
                val raw = (payload["optionId"] ?: payload["selected"] ?: payload["value"]).orEmpty()
                val sortField = FileSortField.entries.firstOrNull { it.name.equals(raw, ignoreCase = true) } ?: return
                synchronized(stateLock) {
                    fileManager.setSortField(paneId, sortField)
                }
                renderFilesPage()
            }

            "fm.cancelPendingConfirm" -> {
                synchronized(stateLock) {
                    pendingConfirm = null
                    filesErrorBanner = null
                }
                renderFilesPage()
            }

            "fm.swapPanes" -> {
                if (isFilesBusy()) return
                synchronized(stateLock) {
                    fileManager.swapPanes()
                    val snapA = ftpForms.getValue(PaneId.A).copy()
                    val snapB = ftpForms.getValue(PaneId.B).copy()
                    ftpForms[PaneId.A] = snapB
                    ftpForms[PaneId.B] = snapA
                    pendingConfirm = null
                    lastInspectedProps = null
                }
                renderFilesPage()
            }

            "fm.favoriteAdd" -> {
                if (isFilesBusy()) return
                synchronized(stateLock) {
                    val fav = fileManager.buildFavoriteForCurrent(activePane)
                    if (fav == null) {
                        val backend = fileManager.pane(activePane).backend
                        val msg = if (backend == PaneBackend.SAF) t("err.safNotReady") else t("err.ftpNotConnected")
                        postFilesErrorLocked(msg)
                    } else {
                        favorites.removeAll { it.id == fav.id }
                        favorites.add(fav)
                        selectedFavoriteId = fav.id
                        persistFavoritesLocked()
                        appendLogLocked(UiSeverity.SUCCESS, "${t("fm.favoriteAdd")}: ${fav.label}")
                    }
                }
                renderBothPages()
            }

            "fm.favoriteRemove" -> {
                if (isFilesBusy()) return
                synchronized(stateLock) {
                    val targetId = payload["id"]?.takeIf { it.isNotBlank() } ?: selectedFavoriteId
                    if (targetId != null) {
                        favorites.removeAll { it.id == targetId }
                        selectedFavoriteId = favorites.lastOrNull()?.id
                        persistFavoritesLocked()
                    }
                }
                renderFilesPage()
            }

            "fm.openFavorite" -> {
                if (isFilesBusy()) return
                val favId = (payload["optionId"] ?: payload["selected"] ?: payload["value"]).orEmpty()
                val fav = synchronized(stateLock) {
                    favorites.firstOrNull { it.id == favId }?.also { selectedFavoriteId = it.id }
                } ?: return
                val targetPane = synchronized(stateLock) { activePane }
                runFilesOperation(t("fm.favorites")) { _ ->
                    if (fav.backend == PaneBackend.FTP) {
                        val form = synchronized(stateLock) { ftpForms.getValue(targetPane).copy() }
                        val p = fileManager.pane(targetPane)
                        if (p.ftpConfig.host.isBlank() && form.host.isNotBlank()) {
                            p.ftpConfig = buildFtpConfigFromForm(form)
                        }
                    }
                    fileManager.openFavorite(targetPane, fav)
                    null
                }
            }

            "fm.setBackend.A", "fm.setBackend.B" -> {
                if (isFilesBusy()) return
                val paneId = extractPaneSuffix(actionId)
                val raw = (payload["optionId"] ?: payload["selected"] ?: payload["value"]).orEmpty()
                val backend = PaneBackend.entries.firstOrNull { it.name.equals(raw, ignoreCase = true) } ?: return
                runFilesOperation(t("fm.backend")) { _ ->
                    val p = fileManager.pane(paneId)
                    synchronized(stateLock) {
                        activePane = paneId
                        p.backend = backend
                        p.selectedIds = emptySet()
                        pendingConfirm = null
                        lastInspectedProps = null
                    }
                    if (backend == PaneBackend.LOCAL ||
                        (backend == PaneBackend.SAF && p.safStack.isNotEmpty()) ||
                        (backend == PaneBackend.FTP && p.ftpConnected)
                    ) {
                        fileManager.refreshPane(paneId)
                    } else {
                        synchronized(stateLock) { p.entries = emptyList() }
                    }
                    null
                }
            }

            "fm.pickSaf.A", "fm.pickSaf.B" -> {
                if (isFilesBusy()) return
                val paneId = extractPaneSuffix(actionId)
                runFilesOperation(t("fm.pickSafFolder")) { _ ->
                    val docs = documents ?: throw VfsException(VfsErrorKind.SAF_NOT_CONFIGURED)
                    val pickedUri = docs.pick(directory = true) ?: return@runFilesOperation null
                    val label = resolveSafeDisplayName(pickedUri).ifBlank { "USB" }
                    synchronized(stateLock) { activePane = paneId }
                    fileManager.setSafRoot(paneId, pickedUri, label)
                    null
                }
            }

            "fm.selectFtpQuick.A", "fm.selectFtpQuick.B" -> {
                if (isFilesBusy()) return
                val paneId = extractPaneSuffix(actionId)
                val quickPath = (payload["optionId"] ?: payload["selected"] ?: payload["value"]).orEmpty()
                if (quickPath !in FTP_QUICK_PATHS) return
                synchronized(stateLock) {
                    activePane = paneId
                    ftpForms.getValue(paneId).remotePath = quickPath
                }
                savePrefString("ftp.path.${paneId.name}", quickPath)
                val isConnected = synchronized(stateLock) { fileManager.pane(paneId).ftpConnected }
                if (isConnected) {
                    runFilesOperation(t("fm.ftpQuickPaths")) { _ ->
                        fileManager.enterDirectory(paneId, quickPath)
                        null
                    }
                } else {
                    renderFilesPage()
                }
            }

            "fm.connectFtp.A", "fm.connectFtp.B" -> {
                if (isFilesBusy()) return
                val paneId = extractPaneSuffix(actionId)
                val form = synchronized(stateLock) {
                    activePane = paneId
                    ftpForms.getValue(paneId).copy()
                }
                runFilesOperation(t("fm.connectFtp")) { _ ->
                    val cfg = buildFtpConfigFromForm(form)
                    val startDir = form.remotePath.trim().ifEmpty { "/dev_hdd0" }
                    fileManager.connectFtp(paneId, cfg, startDir)
                    "${t("fm.connectFtp")}: ${cfg.host}:${cfg.port}$startDir"
                }
            }

            "fm.disconnectFtp.A", "fm.disconnectFtp.B" -> {
                if (isFilesBusy()) return
                val paneId = extractPaneSuffix(actionId)
                synchronized(stateLock) {
                    fileManager.disconnectFtp(paneId)
                    pendingConfirm = null
                    lastInspectedProps = null
                }
                renderFilesPage()
            }

            "fm.openDir.A", "fm.openDir.B" -> {
                if (isFilesBusy()) return
                val paneId = extractPaneSuffix(actionId)
                val explicitPath = payload["path"]?.takeIf { it.isNotBlank() }
                runFilesOperation(t("fm.openDir")) { _ ->
                    synchronized(stateLock) {
                        activePane = paneId
                        pendingConfirm = null
                        lastInspectedProps = null
                    }
                    val entered = if (explicitPath != null) {
                        fileManager.enterDirectory(paneId, explicitPath)
                    } else {
                        fileManager.enterSelectedDirectory(paneId)
                    }
                    if (!entered) throw VfsException(VfsErrorKind.NOT_FOUND)
                    synchronized(stateLock) {
                        val p = fileManager.pane(paneId)
                        if (p.backend == PaneBackend.FTP) {
                            ftpForms.getValue(paneId).remotePath = p.ftpDir
                        }
                    }
                    null
                }
            }

            "fm.up.A", "fm.up.B" -> {
                if (isFilesBusy()) return
                val paneId = extractPaneSuffix(actionId)
                runFilesOperation(t("fm.up")) { _ ->
                    synchronized(stateLock) {
                        activePane = paneId
                        pendingConfirm = null
                        lastInspectedProps = null
                    }
                    fileManager.navigateUp(paneId)
                    synchronized(stateLock) {
                        val p = fileManager.pane(paneId)
                        if (p.backend == PaneBackend.FTP) {
                            ftpForms.getValue(paneId).remotePath = p.ftpDir
                        }
                    }
                    null
                }
            }

            "fm.root.A", "fm.root.B" -> {
                if (isFilesBusy()) return
                val paneId = extractPaneSuffix(actionId)
                runFilesOperation(t("fm.root")) { _ ->
                    synchronized(stateLock) {
                        activePane = paneId
                        pendingConfirm = null
                        lastInspectedProps = null
                    }
                    fileManager.navigateRoot(paneId)
                    synchronized(stateLock) {
                        val p = fileManager.pane(paneId)
                        if (p.backend == PaneBackend.FTP) {
                            ftpForms.getValue(paneId).remotePath = p.ftpDir
                        }
                    }
                    null
                }
            }

            "fm.refresh" -> {
                if (isFilesBusy()) return
                runFilesOperation(t("fm.refresh")) { _ ->
                    for (paneId in PaneId.entries) {
                        val p = fileManager.pane(paneId)
                        if (p.backend == PaneBackend.LOCAL ||
                            (p.backend == PaneBackend.SAF && p.safStack.isNotEmpty()) ||
                            (p.backend == PaneBackend.FTP && p.ftpConnected)
                        ) {
                            fileManager.refreshPane(paneId)
                        }
                    }
                    t("common.done")
                }
            }

            "fm.mkdir" -> {
                if (isFilesBusy()) return
                val (paneId, folderName) = synchronized(stateLock) { activePane to nameInput }
                runFilesOperation(t("fm.mkdir")) { _ ->
                    fileManager.createFolder(paneId, folderName)
                    val clean = DualPaneFileManager.validateEntryName(folderName)
                    synchronized(stateLock) { nameInput = "" }
                    t("msg.folderCreated", clean)
                }
            }

            "fm.rename" -> {
                if (isFilesBusy()) return
                val (paneId, rawNew) = synchronized(stateLock) { activePane to nameInput }
                runFilesOperation(t("fm.rename")) { _ ->
                    try {
                        val renamed = fileManager.renameSelected(paneId, rawNew, overwriteConfirmed = false)
                        synchronized(stateLock) { nameInput = "" }
                        t("msg.renamed", renamed)
                    } catch (conflict: VfsException) {
                        if (conflict.kind == VfsErrorKind.NAME_CONFLICT) {
                            val names = conflict.conflicts.ifEmpty { listOfNotNull(conflict.detail) }
                            synchronized(stateLock) {
                                pendingConfirm = PendingConfirmation.OverwriteRename(paneId, rawNew, names)
                            }
                            return@runFilesOperation null
                        }
                        throw conflict
                    }
                }
            }

            "fm.copyToB" -> initiateTransfer(PaneId.A, PaneId.B, move = false, overwriteConfirmed = false)
            "fm.moveToB" -> initiateTransfer(PaneId.A, PaneId.B, move = true, overwriteConfirmed = false)
            "fm.copyToA" -> initiateTransfer(PaneId.B, PaneId.A, move = false, overwriteConfirmed = false)
            "fm.moveToA" -> initiateTransfer(PaneId.B, PaneId.A, move = true, overwriteConfirmed = false)

            "fm.delete" -> {
                if (isFilesBusy()) return
                synchronized(stateLock) {
                    val p = fileManager.pane(activePane)
                    val selectedCount = p.entries.count { it.id in p.selectedIds }
                    if (selectedCount == 0) {
                        postFilesErrorLocked(t("err.noSelection"))
                    } else {
                        filesErrorBanner = null
                        pendingConfirm = PendingConfirmation.Delete(
                            paneId = activePane,
                            count = selectedCount,
                            locationLabel = fileManager.currentLocationLabel(activePane),
                        )
                    }
                }
                renderFilesPage()
            }

            "fm.confirmDeleteNow" -> {
                if (isFilesBusy()) return
                val pending = synchronized(stateLock) { pendingConfirm as? PendingConfirmation.Delete } ?: return
                synchronized(stateLock) { pendingConfirm = null }
                runFilesOperation(t("fm.delete")) { reportProgress ->
                    val deleted = fileManager.deleteSelected(pending.paneId, reportProgress)
                    synchronized(stateLock) { lastInspectedProps = null }
                    t("msg.deleted", deleted)
                }
            }

            "fm.confirmOverwriteNow" -> {
                if (isFilesBusy()) return
                val pending = synchronized(stateLock) { pendingConfirm } ?: return
                synchronized(stateLock) { pendingConfirm = null }
                when (pending) {
                    is PendingConfirmation.OverwriteTransfer -> {
                        initiateTransfer(
                            from = pending.fromPane,
                            to = pending.toPane,
                            move = pending.move,
                            overwriteConfirmed = true,
                        )
                    }
                    is PendingConfirmation.OverwriteRename -> {
                        runFilesOperation(t("fm.rename")) { _ ->
                            val renamed = fileManager.renameSelected(
                                id = pending.paneId,
                                rawNewName = pending.newName,
                                overwriteConfirmed = true,
                            )
                            synchronized(stateLock) { nameInput = "" }
                            t("msg.renamed", renamed)
                        }
                    }
                    is PendingConfirmation.Delete -> Unit
                }
            }

            "fm.properties" -> {
                if (isFilesBusy()) return
                val paneId = synchronized(stateLock) { activePane }
                runFilesOperation(t("fm.properties")) { _ ->
                    val props = fileManager.inspectSelection(paneId)
                    synchronized(stateLock) { lastInspectedProps = props }
                    null
                }
            }

            "fm.inspectPkg" -> {
                if (isFilesBusy()) return
                val paneId = synchronized(stateLock) { activePane }
                runFilesOperation(t("fm.inspectPkg")) { _ ->
                    val v2 = servicesV2 ?: throw VfsException(VfsErrorKind.TRANSFER_FAILED)
                    val p = fileManager.pane(paneId)
                    if (p.selectedIds.size != 1) throw VfsException(VfsErrorKind.SINGLE_SELECTION_REQUIRED)
                    val entry = p.entries.firstOrNull { it.id == p.selectedIds.single() }
                        ?: throw VfsException(VfsErrorKind.NOT_FOUND)
                    if (entry.isDirectory || !entry.name.lowercase(Locale.ROOT).endsWith(".pkg")) {
                        throw PkgServerException(PkgServerErrorKind.ONLY_PKG_ALLOWED, detail = entry.name)
                    }
                    when (p.backend) {
                        PaneBackend.LOCAL -> {
                            val localFile = fileManager.resolveSafeLocal(entry.id)
                            v2.openPackage(localFile.canonicalPath)
                        }
                        PaneBackend.SAF -> {
                            val docs = documents ?: throw VfsException(VfsErrorKind.SAF_NOT_CONFIGURED)
                            val staged = File.createTempFile(".cdk_part_inspect_", ".pkg", fileManager.localRoot)
                            stagedInspectFiles.add(staged)
                            try {
                                docs.open(entry.id).use { input ->
                                    staged.outputStream().use { out -> input.copyTo(out, 64 * 1024) }
                                }
                                v2.openPackage(staged.canonicalPath)
                            } catch (t: Throwable) {
                                stagedInspectFiles.remove(staged)
                                staged.delete()
                                throw t
                            }
                        }
                        PaneBackend.FTP -> {
                            throw PkgServerException(PkgServerErrorKind.ONLY_PKG_ALLOWED, detail = entry.name)
                        }
                    }
                    t("common.done")
                }
            }

            "fm.sendToServer" -> {
                if (isFilesBusy()) return
                addActivePaneSelectionToServer(originIsServerTab = false)
            }
        }
    }

    private fun initiateTransfer(
        from: PaneId,
        to: PaneId,
        move: Boolean,
        overwriteConfirmed: Boolean,
    ) {
        if (isFilesBusy()) return
        val label = when {
            from == PaneId.A && !move -> t("fm.copyToB")
            from == PaneId.A && move -> t("fm.moveToB")
            from == PaneId.B && !move -> t("fm.copyToA")
            else -> t("fm.moveToA")
        }
        runFilesOperation(label) { reportProgress ->
            try {
                val summary = fileManager.transferSelected(
                    fromId = from,
                    toId = to,
                    move = move,
                    overwriteConfirmed = overwriteConfirmed,
                    onProgress = reportProgress,
                )
                synchronized(stateLock) { lastInspectedProps = null }
                if (summary.moved) {
                    t("msg.moved", summary.itemsProcessed)
                } else {
                    t("msg.copied", summary.itemsProcessed)
                }
            } catch (conflict: VfsException) {
                if (conflict.kind == VfsErrorKind.NAME_CONFLICT && !overwriteConfirmed) {
                    val names = conflict.conflicts.ifEmpty { listOfNotNull(conflict.detail) }
                    synchronized(stateLock) {
                        pendingConfirm = PendingConfirmation.OverwriteTransfer(
                            fromPane = from,
                            toPane = to,
                            move = move,
                            conflicts = names,
                        )
                    }
                    return@runFilesOperation null
                }
                throw conflict
            }
        }
    }

    // ------------------------------------------------------------------ Ações da aba Servidor PKG (srv.*)

    private fun handleServerAction(actionId: String, payload: Map<String, String>) {
        when (actionId) {
            "srv.selectHostChip" -> {
                if (pkgServer.isRunning) return
                val next = (payload["optionId"] ?: payload["selected"] ?: payload["value"]).orEmpty().trim()
                if (next.isNotEmpty()) {
                    synchronized(stateLock) {
                        serverHostInput = next
                        serverErrorBanner = null
                    }
                    renderServerPage()
                }
            }

            "srv.inputHost" -> {
                if (pkgServer.isRunning) return
                synchronized(stateLock) {
                    serverHostInput = payload["value"].orEmpty()
                    serverErrorBanner = null
                }
                renderServerPage()
            }

            "srv.inputPort" -> {
                if (pkgServer.isRunning) return
                val v = payload["value"].orEmpty()
                synchronized(stateLock) {
                    serverPortInput = v
                    serverErrorBanner = null
                }
                val parsed = v.trim().toIntOrNull()
                if (parsed != null && (parsed == 0 || parsed in LocalPkgHttpServer.MIN_USER_PORT..LocalPkgHttpServer.MAX_USER_PORT)) {
                    savePrefString(PREF_SERVER_PORT, parsed.toString())
                }
                renderServerPage()
            }

            "srv.sharedTreeAction" -> {
                val snap = pkgServer.state.value
                val query = payload["query"].orEmpty()
                synchronized(stateLock) {
                    selectedSharedPkgIds = resolveTreeSelection(
                        payload = payload,
                        entries = snap.sharedItems.map {
                            TreeCandidate(it.id, it.alias, it.downloadUrl ?: it.sourceLabel)
                        },
                        currentSelected = selectedSharedPkgIds,
                        query = query,
                        multiSelect = true,
                    )
                }
                renderServerPage()
            }

            "srv.dismissBanner" -> {
                synchronized(stateLock) { serverErrorBanner = null }
                renderServerPage()
            }

            "srv.addFromFiles" -> {
                if (isServerBusy()) return
                addActivePaneSelectionToServer(originIsServerTab = true)
            }

            "srv.pickSafPkg" -> {
                if (isServerBusy()) return
                if (pkgServer.isRunning) {
                    postServerError(t("err.serverRunningModify"))
                    return
                }
                runServerMutation(t("srv.pickSafPkg")) {
                    val docs = documents ?: throw VfsException(VfsErrorKind.SAF_NOT_CONFIGURED)
                    val pickedUri = docs.pick(directory = false) ?: return@runServerMutation
                    val displayName = resolveSafeDisplayName(pickedUri).ifBlank { "package.pkg" }
                    val outcome = pkgServer.addSafPackage(
                        uri = pickedUri,
                        displayName = displayName,
                        knownSizeBytes = null,
                        documents = docs,
                    )
                    recordAddOutcome(outcome)
                }
            }

            "srv.removeSelected" -> {
                if (isServerBusy()) return
                try {
                    val toRemove = synchronized(stateLock) { selectedSharedPkgIds }
                    if (toRemove.isEmpty()) {
                        postServerError(t("err.noSelection"))
                        return
                    }
                    pkgServer.removeAuthorizedItems(toRemove)
                    synchronized(stateLock) {
                        selectedSharedPkgIds = emptySet()
                        serverErrorBanner = null
                    }
                } catch (e: Throwable) {
                    postServerError(mapErrorToMessage(e))
                }
                renderServerPage()
            }

            "srv.clearList" -> {
                if (isServerBusy()) return
                try {
                    pkgServer.clearAuthorizedItems()
                    synchronized(stateLock) {
                        selectedSharedPkgIds = emptySet()
                        serverErrorBanner = null
                    }
                } catch (e: Throwable) {
                    postServerError(mapErrorToMessage(e))
                }
                renderServerPage()
            }

            "srv.start" -> {
                if (isServerBusy() || pkgServer.isRunning) return
                val (hostRaw, portRaw) = synchronized(stateLock) {
                    serverErrorBanner = null
                    serverHostInput.trim() to serverPortInput.trim()
                }
                val port = portRaw.toIntOrNull()
                if (port == null || (port != 0 && port !in LocalPkgHttpServer.MIN_USER_PORT..LocalPkgHttpServer.MAX_USER_PORT)) {
                    postServerError(t("err.invalidPort"))
                    return
                }
                try {
                    val started = pkgServer.start(advertisedHost = hostRaw, requestedPort = port)
                    savePrefString(PREF_SERVER_PORT, port.toString())
                    synchronized(stateLock) {
                        appendLogLocked(UiSeverity.SUCCESS, t("msg.serverStarted", started.baseUrl.orEmpty()))
                    }
                    launchServerForegroundSession(started.baseUrl.orEmpty())
                } catch (e: Throwable) {
                    postServerError(mapErrorToMessage(e))
                }
                renderBothPages()
            }

            "srv.stop" -> {
                if (!pkgServer.isRunning) return
                pkgServer.stop(clearAuthorizedList = false)
                serverForegroundJob?.cancel()
                serverForegroundJob = null
                synchronized(stateLock) {
                    serverErrorBanner = null
                    appendLogLocked(UiSeverity.INFO, t("msg.serverStopped"))
                }
                renderBothPages()
            }
        }
    }

    private fun addActivePaneSelectionToServer(originIsServerTab: Boolean) {
        if (pkgServer.isRunning) {
            val msg = t("err.serverRunningModify")
            if (originIsServerTab) postServerError(msg) else postFilesError(msg)
            return
        }
        val paneId = synchronized(stateLock) { activePane }
        val p = fileManager.pane(paneId)
        val selectedEntries = p.entries.filter { it.id in p.selectedIds }
        if (selectedEntries.isEmpty()) {
            val msg = t("err.noSelection")
            if (originIsServerTab) postServerError(msg) else postFilesError(msg)
            return
        }
        if (selectedEntries.any { it.isDirectory || !it.name.lowercase(Locale.ROOT).endsWith(".pkg") }) {
            val msg = t("err.onlyPkgAllowed")
            if (originIsServerTab) postServerError(msg) else postFilesError(msg)
            return
        }

        val runner: (suspend () -> Unit) -> Unit = { block ->
            if (originIsServerTab) {
                runServerMutation(t("srv.addFromFiles"), block)
            } else {
                runFilesOperation(t("fm.sendToServer")) { _ ->
                    block()
                    null
                }
            }
        }

        runner {
            when (p.backend) {
                PaneBackend.LOCAL -> {
                    val files = selectedEntries.map { fileManager.resolveSafeLocal(it.id) }
                    val outcome = pkgServer.addLocalFiles(files, allowedRoot = fileManager.localRoot)
                    recordAddOutcome(outcome)
                }
                PaneBackend.SAF -> {
                    val docs = documents ?: throw VfsException(VfsErrorKind.SAF_NOT_CONFIGURED)
                    var totalAdded = 0
                    val conflicts = ArrayList<PkgAliasConflict>()
                    for (entry in selectedEntries) {
                        val outcome = pkgServer.addSafPackage(
                            uri = entry.id,
                            displayName = entry.name,
                            knownSizeBytes = entry.sizeBytes.takeIf { it > 0L },
                            documents = docs,
                        )
                        totalAdded += outcome.addedItems.size
                        conflicts += outcome.conflictsResolved
                    }
                    synchronized(stateLock) {
                        for (c in conflicts) {
                            appendLogLocked(UiSeverity.WARNING, t("msg.pkgConflictRenamed", c.originalName, c.assignedAlias))
                        }
                        if (totalAdded > 0) {
                            appendLogLocked(UiSeverity.SUCCESS, t("msg.pkgAdded", totalAdded))
                        }
                    }
                }
                PaneBackend.FTP -> {
                    throw UnsupportedFtpShareException()
                }
            }
        }
    }

    private fun recordAddOutcome(outcome: PkgAddOutcome) {
        synchronized(stateLock) {
            for (conflict in outcome.conflictsResolved) {
                appendLogLocked(
                    UiSeverity.WARNING,
                    t("msg.pkgConflictRenamed", conflict.originalName, conflict.assignedAlias),
                )
            }
            if (outcome.addedItems.isNotEmpty()) {
                appendLogLocked(UiSeverity.SUCCESS, t("msg.pkgAdded", outcome.addedItems.size))
            }
        }
    }

    /**
     * Mantém uma tarefa ativa em `host.tasks.runProgressTask` exclusivamente enquanto o servidor
     * PKG estiver servindo na rede local, permitindo ao host sustentar o ciclo de vida em primeiro
     * plano durante transferências longas e liberá-lo assim que o servidor parar.
     */
    private fun launchServerForegroundSession(baseUrl: String) {
        serverForegroundJob?.cancel()
        serverForegroundJob = scope.launch {
            serverForegroundActive.set(true)
            try {
                host.tasks.runProgressTask(t("page.server"), baseUrl) { onProgress ->
                    onProgress(null, baseUrl)
                    val ticker = launch {
                        while (isActive && pkgServer.isRunning) {
                            val snap = pkgServer.state.value
                            val inFlight = snap.clients.lastOrNull { it.status == PkgClientTransferStatus.IN_PROGRESS }
                            if (inFlight != null) {
                                onProgress(
                                    inFlight.progressFraction,
                                    "${inFlight.targetLabel} (${formatByteCount(inFlight.bytesSent)} / ${formatByteCount(inFlight.expectedBytes)})",
                                )
                            } else {
                                onProgress(null, "${snap.baseUrl.orEmpty()} · ${formatByteCount(snap.totalBytesServed)}")
                            }
                            delay(350L)
                        }
                    }
                    try {
                        pkgServer.awaitSessionStopped()
                    } finally {
                        ticker.cancel()
                    }
                }
            } catch (e: CancellationException) {
                if (pkgServer.isRunning) {
                    pkgServer.stop(clearAuthorizedList = false)
                }
                throw e
            } catch (_: Throwable) {
                // Caso um host de teste sem fila lance erro em tasks, o servidor local permanece gerenciável.
            } finally {
                serverForegroundActive.set(false)
                renderBothPages()
            }
        }
    }

    // ------------------------------------------------------------------ Execução assíncrona segura

    private fun isFilesBusy(): Boolean = synchronized(stateLock) { filesBusy }
    private fun isServerBusy(): Boolean = synchronized(stateLock) { serverBusy }

    private fun runFilesOperation(
        operationLabel: String,
        block: suspend (onProgress: (Float?, String) -> Unit) -> String?,
    ) {
        synchronized(stateLock) {
            if (filesBusy) return
            filesBusy = true
            filesErrorBanner = null
            filesStatusMessage = operationLabel
            filesProgressFraction = null
            filesProgressDetail = null
        }
        renderFilesPage()

        scope.launch {
            try {
                val reportLocal: (Float?, String) -> Unit = { frac, detail ->
                    synchronized(stateLock) {
                        filesProgressFraction = frac
                        filesProgressDetail = detail.takeIf { it.isNotBlank() }
                    }
                    renderFilesPage()
                }
                val successMsg = if (serverForegroundActive.get()) {
                    // Evita bloquear na fila FIFO de PkgTaskCoordinator enquanto o servidor já sustenta o primeiro plano.
                    block(reportLocal)
                } else {
                    host.tasks.runProgressTask(t("page.files"), operationLabel) { hostProgress ->
                        try {
                            block { frac, detail ->
                                hostProgress(frac, detail)
                                reportLocal(frac, detail)
                            }
                        } catch (failure: VfsException) {
                            throw FileTaskFailure(mapErrorToMessage(failure), failure)
                        }
                    }
                }
                synchronized(stateLock) {
                    filesBusy = false
                    filesStatusMessage = null
                    filesProgressFraction = null
                    filesProgressDetail = null
                    if (!successMsg.isNullOrBlank()) {
                        appendLogLocked(UiSeverity.SUCCESS, successMsg)
                    }
                }
                renderBothPages()
            } catch (e: CancellationException) {
                synchronized(stateLock) {
                    filesBusy = false
                    filesStatusMessage = null
                    filesProgressFraction = null
                    filesProgressDetail = null
                }
                if (!disposed.get()) renderFilesPage()
                throw e
            } catch (err: Throwable) {
                val msg = mapErrorToMessage(err)
                synchronized(stateLock) {
                    filesBusy = false
                    filesStatusMessage = null
                    filesProgressFraction = null
                    filesProgressDetail = null
                    postFilesErrorLocked(msg)
                }
                if (!disposed.get()) renderBothPages()
            }
        }
    }

    private fun runServerMutation(
        label: String,
        block: suspend () -> Unit,
    ) {
        synchronized(stateLock) {
            if (serverBusy) return
            serverBusy = true
            serverErrorBanner = null
        }
        renderServerPage()

        scope.launch {
            try {
                if (serverForegroundActive.get()) {
                    block()
                } else {
                    host.tasks.runProgressTask(t("page.server"), label) { _ ->
                        block()
                    }
                }
                synchronized(stateLock) { serverBusy = false }
                renderBothPages()
            } catch (e: CancellationException) {
                synchronized(stateLock) { serverBusy = false }
                if (!disposed.get()) renderServerPage()
                throw e
            } catch (err: Throwable) {
                val msg = mapErrorToMessage(err)
                synchronized(stateLock) {
                    serverBusy = false
                    serverErrorBanner = UiBanner(
                        title = t("page.server"),
                        body = msg,
                        severity = UiSeverity.ERROR,
                        action = UiAction("srv.dismissBanner", t("fm.cancelConfirm")),
                    )
                    appendLogLocked(UiSeverity.ERROR, msg)
                }
                if (!disposed.get()) renderBothPages()
            }
        }
    }

    // ------------------------------------------------------------------ Renderização declarativa

    private fun renderFilesPage() {
        if (disposed.get()) return
        _filesPage.value = synchronized(stateLock) { buildFilesPageSpecLocked() }
    }

    private fun renderServerPage() {
        if (disposed.get()) return
        _serverPage.value = synchronized(stateLock) { buildServerPageSpecLocked() }
    }

    private fun renderBothPages() {
        if (disposed.get()) return
        val (filesSpec, serverSpec) = synchronized(stateLock) {
            buildFilesPageSpecLocked() to buildServerPageSpecLocked()
        }
        _filesPage.value = filesSpec
        _serverPage.value = serverSpec
    }

    private fun buildFilesPageSpecLocked(): ModuleScreenSpec {
        val srvRunning = pkgServer.isRunning
        val banner = when (val confirm = pendingConfirm) {
            is PendingConfirmation.Delete -> UiBanner(
                title = t("fm.confirmDelete.title"),
                body = t("fm.confirmDelete.body", confirm.count, confirm.locationLabel),
                severity = UiSeverity.WARNING,
                action = UiAction(
                    id = "fm.confirmDeleteNow",
                    label = t("fm.confirmDelete.action"),
                    iconName = "delete",
                    enabled = !filesBusy,
                    destructive = true,
                ),
            )
            is PendingConfirmation.OverwriteTransfer -> UiBanner(
                title = t("fm.confirmOverwrite.title"),
                body = t("fm.confirmOverwrite.body", confirm.conflicts.joinToString(", ")),
                severity = UiSeverity.WARNING,
                action = UiAction(
                    id = "fm.confirmOverwriteNow",
                    label = t("fm.confirmOverwrite.action"),
                    iconName = "verified",
                    enabled = !filesBusy,
                ),
            )
            is PendingConfirmation.OverwriteRename -> UiBanner(
                title = t("fm.confirmOverwrite.title"),
                body = t("fm.confirmOverwrite.body", confirm.conflicts.joinToString(", ")),
                severity = UiSeverity.WARNING,
                action = UiAction(
                    id = "fm.confirmOverwriteNow",
                    label = t("fm.confirmOverwrite.action"),
                    iconName = "verified",
                    enabled = !filesBusy,
                ),
            )
            null -> filesErrorBanner
        }

        val activeState = fileManager.pane(activePane)
        val activeSelectedEntries = activeState.entries.filter { it.id in activeState.selectedIds }
        val activeSingle = activeSelectedEntries.singleOrNull()
        val activeSingleIsPkg = activeSingle != null &&
            !activeSingle.isDirectory &&
            activeSingle.name.lowercase(Locale.ROOT).endsWith(".pkg") &&
            activeState.backend != PaneBackend.FTP
        val activeHasOnlyPkgFiles = activeSelectedEntries.isNotEmpty() &&
            activeState.backend != PaneBackend.FTP &&
            activeSelectedEntries.all { !it.isDirectory && it.name.lowercase(Locale.ROOT).endsWith(".pkg") }

        val nodes = buildList {
            if (pendingConfirm != null) {
                add(
                    UiNode.ActionButtonRow(
                        listOf(
                            UiAction(
                                id = "fm.cancelPendingConfirm",
                                label = t("fm.cancelConfirm"),
                                iconName = "stop",
                                enabled = !filesBusy,
                                payload = mapOf("style" to "secondary"),
                            ),
                        ),
                    ),
                )
            }

            add(
                UiNode.ChipSelectorRow(
                    id = "fm.activePane",
                    actionId = "fm.selectActivePane",
                    label = t("fm.activePane"),
                    options = listOf(
                        UiChipOption(PaneId.A.name, t("fm.paneA")),
                        UiChipOption(PaneId.B.name, t("fm.paneB")),
                    ),
                    selectedIds = setOf(activePane.name),
                    multiSelect = false,
                ),
            )

            add(buildSinglePaneCardLocked(PaneId.A))
            add(buildSinglePaneCardLocked(PaneId.B))

            add(
                UiNode.CardGroup(
                    id = "fm.card.favorites",
                    title = t("fm.favorites"),
                    children = buildList {
                        val canBookmark = fileManager.buildFavoriteForCurrent(activePane) != null
                        add(
                            UiNode.ActionButtonRow(
                                buildList {
                                    add(
                                        UiAction(
                                            id = "fm.favoriteAdd",
                                            label = t("fm.favoriteAdd"),
                                            iconName = "save",
                                            enabled = !filesBusy && canBookmark,
                                        ),
                                    )
                                    if (favorites.isNotEmpty() && selectedFavoriteId != null) {
                                        add(
                                            UiAction(
                                                id = "fm.favoriteRemove",
                                                label = t("fm.favoriteRemove"),
                                                iconName = "delete",
                                                enabled = !filesBusy,
                                                destructive = true,
                                            ),
                                        )
                                    }
                                },
                            ),
                        )
                        if (favorites.isEmpty()) {
                            add(UiNode.TextBlock(text = t("fm.favoriteEmpty"), style = "caption"))
                        } else {
                            add(
                                UiNode.ChipSelectorRow(
                                    id = "fm.favoriteChips",
                                    actionId = "fm.openFavorite",
                                    label = "",
                                    options = favorites.map { UiChipOption(it.id, it.label) },
                                    selectedIds = setOfNotNull(selectedFavoriteId),
                                    multiSelect = false,
                                ),
                            )
                        }
                    },
                ),
            )

            add(
                UiNode.CardGroup(
                    id = "fm.card.operations",
                    title = "${t("fm.operations")} (${t(if (activePane == PaneId.A) "fm.paneA" else "fm.paneB")})",
                    children = buildList {
                        if (filesBusy) {
                            add(
                                UiNode.ProgressRow(
                                    label = filesStatusMessage ?: t("common.running"),
                                    progress = filesProgressFraction,
                                    detail = filesProgressDetail,
                                ),
                            )
                        }
                        val hasSelA = fileManager.paneA.selectedIds.isNotEmpty()
                        val hasSelB = fileManager.paneB.selectedIds.isNotEmpty()
                        add(
                            UiNode.ActionButtonRow(
                                listOf(
                                    UiAction(
                                        id = "fm.copyToB",
                                        label = t("fm.copyToB"),
                                        iconName = "save_alt",
                                        enabled = !filesBusy && hasSelA,
                                    ),
                                    UiAction(
                                        id = "fm.moveToB",
                                        label = t("fm.moveToB"),
                                        iconName = "compare_arrows",
                                        enabled = !filesBusy && hasSelA,
                                    ),
                                ),
                            ),
                        )
                        add(
                            UiNode.ActionButtonRow(
                                listOf(
                                    UiAction(
                                        id = "fm.copyToA",
                                        label = t("fm.copyToA"),
                                        iconName = "save_alt",
                                        enabled = !filesBusy && hasSelB,
                                        payload = mapOf("style" to "secondary"),
                                    ),
                                    UiAction(
                                        id = "fm.moveToA",
                                        label = t("fm.moveToA"),
                                        iconName = "compare_arrows",
                                        enabled = !filesBusy && hasSelB,
                                        payload = mapOf("style" to "secondary"),
                                    ),
                                ),
                            ),
                        )
                        add(
                            UiNode.TextFieldRow(
                                id = "fm.nameInput",
                                actionId = "fm.inputName",
                                label = t("fm.nameInput"),
                                value = nameInput,
                                enabled = !filesBusy,
                            ),
                        )
                        add(
                            UiNode.ActionButtonRow(
                                listOf(
                                    UiAction(
                                        id = "fm.mkdir",
                                        label = t("fm.mkdir"),
                                        iconName = "folder",
                                        enabled = !filesBusy && nameInput.isNotBlank(),
                                    ),
                                    UiAction(
                                        id = "fm.rename",
                                        label = t("fm.rename"),
                                        iconName = "edit",
                                        enabled = !filesBusy && activeSelectedEntries.size == 1 && nameInput.isNotBlank(),
                                    ),
                                ),
                            ),
                        )
                        add(
                            UiNode.ActionButtonRow(
                                buildList {
                                    add(
                                        UiAction(
                                            id = "fm.properties",
                                            label = t("fm.properties"),
                                            iconName = "info",
                                            enabled = !filesBusy && activeSelectedEntries.isNotEmpty(),
                                            payload = mapOf("style" to "secondary"),
                                        ),
                                    )
                                    if (servicesV2 != null) {
                                        add(
                                            UiAction(
                                                id = "fm.inspectPkg",
                                                label = t("fm.inspectPkg"),
                                                iconName = "pkg",
                                                enabled = !filesBusy && activeSingleIsPkg,
                                            ),
                                        )
                                    }
                                    add(
                                        UiAction(
                                            id = "fm.delete",
                                            label = t("fm.delete"),
                                            iconName = "delete",
                                            enabled = !filesBusy && activeSelectedEntries.isNotEmpty(),
                                            destructive = true,
                                        ),
                                    )
                                },
                            ),
                        )
                    },
                ),
            )

            lastInspectedProps?.let { props ->
                add(buildPropertiesCardLocked(props))
            }

            add(
                UiNode.LiveConsoleSlot(
                    id = "fm.console",
                    actionId = "",
                    title = t("common.console"),
                    statusLabel = t(if (filesBusy) "common.running" else "common.idle"),
                    isRunning = filesBusy,
                    lines = activityLog,
                ),
            )
        }

        return ModuleScreenSpec(
            title = t("page.files"),
            subtitle = t("page.files.subtitle"),
            banner = banner,
            primaryActions = listOf(
                UiAction(
                    id = "fm.refresh",
                    label = t("fm.refresh"),
                    iconName = "refresh",
                    enabled = !filesBusy,
                ),
                UiAction(
                    id = "fm.swapPanes",
                    label = t("fm.swapPanes"),
                    iconName = "compare_arrows",
                    enabled = !filesBusy,
                ),
                UiAction(
                    id = "fm.sendToServer",
                    label = t("fm.sendToServer"),
                    iconName = "share",
                    enabled = !filesBusy && !srvRunning && activeHasOnlyPkgFiles,
                ),
            ),
            nodes = nodes,
            isBusy = filesBusy,
            statusMessage = filesStatusMessage,
        )
    }

    private fun buildSinglePaneCardLocked(paneId: PaneId): UiNode.CardGroup {
        val p = fileManager.pane(paneId)
        val suffix = paneId.name
        val paneTitleKey = if (paneId == PaneId.A) "fm.paneA" else "fm.paneB"
        val locLabel = fileManager.currentLocationLabel(paneId)
        val selectedEntries = p.entries.filter { it.id in p.selectedIds }
        val singleSelectedDir = selectedEntries.singleOrNull()?.isDirectory == true

        val children = buildList {
            add(
                UiNode.ChipSelectorRow(
                    id = "fm.backend.$suffix",
                    actionId = "fm.setBackend.$suffix",
                    label = t("fm.backend"),
                    options = listOf(
                        UiChipOption(PaneBackend.LOCAL.name, t("fm.backend.local")),
                        UiChipOption(PaneBackend.SAF.name, t("fm.backend.saf")),
                        UiChipOption(PaneBackend.FTP.name, t("fm.backend.ftp")),
                    ),
                    selectedIds = setOf(p.backend.name),
                    multiSelect = false,
                ),
            )

            when (p.backend) {
                PaneBackend.LOCAL -> {
                    addAll(buildReadyPaneBrowserNodesLocked(paneId, p, singleSelectedDir))
                }

                PaneBackend.SAF -> {
                    if (p.safStack.isEmpty()) {
                        add(
                            UiNode.EmptyState(
                                title = t("fm.safNotSelected.title"),
                                body = t("fm.safNotSelected.body"),
                                iconName = "usb",
                                action = UiAction(
                                    id = "fm.pickSaf.$suffix",
                                    label = t("fm.pickSafFolder"),
                                    iconName = "usb",
                                    enabled = !filesBusy,
                                ),
                            ),
                        )
                    } else {
                        add(
                            UiNode.ActionButtonRow(
                                listOf(
                                    UiAction(
                                        id = "fm.pickSaf.$suffix",
                                        label = t("fm.pickSafFolder"),
                                        iconName = "usb",
                                        enabled = !filesBusy,
                                        payload = mapOf("style" to "secondary"),
                                    ),
                                ),
                            ),
                        )
                        addAll(buildReadyPaneBrowserNodesLocked(paneId, p, singleSelectedDir))
                    }
                }

                PaneBackend.FTP -> {
                    val form = ftpForms.getValue(paneId)
                    add(
                        UiNode.TextFieldRow(
                            id = "fm.ftpHost.$suffix",
                            actionId = "fm.inputFtpHost.$suffix",
                            label = t("fm.ftpHost"),
                            value = form.host,
                            placeholder = "192.168.1.100",
                            enabled = !filesBusy,
                        ),
                    )
                    add(
                        UiNode.TextFieldRow(
                            id = "fm.ftpPort.$suffix",
                            actionId = "fm.inputFtpPort.$suffix",
                            label = t("fm.ftpPort"),
                            value = form.port,
                            enabled = !filesBusy,
                        ),
                    )
                    add(
                        UiNode.TextFieldRow(
                            id = "fm.ftpUser.$suffix",
                            actionId = "fm.inputFtpUser.$suffix",
                            label = t("fm.ftpUser"),
                            value = form.username,
                            enabled = !filesBusy,
                        ),
                    )
                    add(
                        UiNode.TextFieldRow(
                            id = "fm.ftpPass.$suffix",
                            actionId = "fm.inputFtpPass.$suffix",
                            label = t("fm.ftpPassword"),
                            value = form.password,
                            enabled = !filesBusy,
                        ),
                    )
                    add(
                        UiNode.TextFieldRow(
                            id = "fm.ftpPath.$suffix",
                            actionId = "fm.inputFtpPath.$suffix",
                            label = t("fm.ftpPath"),
                            value = form.remotePath,
                            enabled = !filesBusy,
                        ),
                    )
                    add(
                        UiNode.ChipSelectorRow(
                            id = "fm.ftpQuick.$suffix",
                            actionId = "fm.selectFtpQuick.$suffix",
                            label = t("fm.ftpQuickPaths"),
                            options = FTP_QUICK_PATHS.map { UiChipOption(it, it) },
                            selectedIds = setOfNotNull(
                                (if (p.ftpConnected) p.ftpDir else form.remotePath).takeIf { it in FTP_QUICK_PATHS },
                            ),
                            multiSelect = false,
                        ),
                    )
                    add(
                        UiNode.ActionButtonRow(
                            buildList {
                                add(
                                    UiAction(
                                        id = "fm.connectFtp.$suffix",
                                        label = t("fm.connectFtp"),
                                        iconName = "link",
                                        enabled = !filesBusy && form.host.isNotBlank(),
                                    ),
                                )
                                if (p.ftpConnected) {
                                    add(
                                        UiAction(
                                            id = "fm.disconnectFtp.$suffix",
                                            label = t("fm.disconnectFtp"),
                                            iconName = "stop",
                                            enabled = !filesBusy,
                                            payload = mapOf("style" to "secondary"),
                                        ),
                                    )
                                }
                            },
                        ),
                    )
                    if (!p.ftpConnected) {
                        add(
                            UiNode.EmptyState(
                                title = t("fm.ftpNotConnected.title"),
                                body = t("fm.ftpNotConnected.body"),
                                iconName = "storage",
                                action = UiAction(
                                    id = "fm.connectFtp.$suffix",
                                    label = t("fm.connectFtp"),
                                    iconName = "link",
                                    enabled = !filesBusy && form.host.isNotBlank(),
                                ),
                            ),
                        )
                    } else {
                        addAll(buildReadyPaneBrowserNodesLocked(paneId, p, singleSelectedDir))
                    }
                }
            }
        }

        return UiNode.CardGroup(
            id = "fm.card.pane.$suffix",
            title = "${t(paneTitleKey)} · $locLabel",
            children = children,
        )
    }

    private fun buildReadyPaneBrowserNodesLocked(
        paneId: PaneId,
        p: PaneState,
        singleSelectedDir: Boolean,
    ): List<UiNode> {
        val suffix = paneId.name
        return listOf(
            UiNode.ActionButtonRow(
                listOf(
                    UiAction(
                        id = "fm.openDir.$suffix",
                        label = t("fm.openDir"),
                        iconName = "folder_open",
                        enabled = !filesBusy && singleSelectedDir,
                    ),
                    UiAction(
                        id = "fm.up.$suffix",
                        label = t("fm.up"),
                        iconName = "folder",
                        enabled = !filesBusy && fileManager.canNavigateUp(paneId),
                        payload = mapOf("style" to "secondary"),
                    ),
                    UiAction(
                        id = "fm.root.$suffix",
                        label = t("fm.root"),
                        iconName = "storage",
                        enabled = !filesBusy,
                        payload = mapOf("style" to "secondary"),
                    ),
                ),
            ),
            UiNode.ChipSelectorRow(
                id = "fm.sort.$suffix",
                actionId = "fm.setSort.$suffix",
                label = t("fm.sort"),
                options = listOf(
                    UiChipOption(FileSortField.NAME.name, t("fm.sort.name")),
                    UiChipOption(FileSortField.SIZE.name, t("fm.sort.size")),
                    UiChipOption(FileSortField.TYPE.name, t("fm.sort.type")),
                ),
                selectedIds = setOf(p.sortField.name),
                multiSelect = false,
            ),
            UiNode.VirtualTreeViewerSlot(
                id = "fm.tree.$suffix",
                actionId = "fm.tree.$suffix",
                title = fileManager.currentLocationLabel(paneId),
                items = p.entries.map { entry ->
                    TreeSlotItem(
                        path = entry.id,
                        name = entry.name,
                        isDirectory = entry.isDirectory,
                        sizeBytes = entry.sizeBytes,
                        meta = if (entry.isDirectory) t("fm.dirTag") else entry.displayPath,
                    )
                },
                selectedPaths = p.selectedIds,
                searchQuery = p.searchQuery,
                multiSelect = true,
            ),
        )
    }

    private fun buildPropertiesCardLocked(props: SelectionProperties): UiNode.CardGroup {
        val kindLabel = when {
            props.isDirectory -> t("fm.props.kindFolder")
            props.isPkgFile -> t("fm.props.kindPackage")
            props.isArchiveFile -> t("fm.props.kindArchive")
            else -> t("fm.props.kindFile")
        }
        val kindIcon = when {
            props.isDirectory -> "folder"
            props.isPkgFile -> "pkg"
            props.isArchiveFile -> "zip"
            else -> "file"
        }
        return UiNode.CardGroup(
            id = "fm.card.props",
            title = t("fm.props.title"),
            children = buildList {
                add(UiNode.MetricRow(t("fm.props.count"), props.count.toString(), iconName = "info"))
                props.singleName?.let { single ->
                    add(UiNode.MetricRow(t("fm.props.name"), single, iconName = kindIcon))
                }
                add(UiNode.MetricRow(t("fm.props.location"), props.locationLabel, iconName = "storage"))
                add(UiNode.MetricRow(t("fm.props.kind"), kindLabel, iconName = kindIcon))
                add(UiNode.MetricRow(t("fm.props.size"), formatByteCount(props.totalBytes), iconName = "memory"))
                props.modifiedUtc?.let { mod ->
                    add(UiNode.MetricRow(t("fm.props.modified"), mod))
                }
                props.sha256Hex?.let { hash ->
                    add(UiNode.MetricRow(t("fm.props.sha256"), hash, iconName = "fingerprint"))
                }
                props.zipAudit?.let { audit ->
                    add(
                        UiNode.MetricRow(
                            label = "ZIP",
                            value = if (audit.isValid) t("fm.props.zipOk", audit.entryCount) else t("fm.props.zipBad"),
                            iconName = "zip",
                            severity = if (audit.isValid) UiSeverity.SUCCESS else UiSeverity.WARNING,
                        ),
                    )
                }
            },
        )
    }

    private fun buildServerPageSpecLocked(): ModuleScreenSpec {
        val snap = pkgServer.state.value
        val lanAddresses = runCatching { host.network.localLanAddresses() }.getOrDefault(emptyList())
        val hostChipCandidates = (lanAddresses + "127.0.0.1").distinct()

        val banner = when {
            serverErrorBanner != null -> serverErrorBanner
            snap.isRunning -> UiBanner(
                title = t("srv.runningBanner.title", snap.baseUrl.orEmpty()),
                body = t("srv.runningBanner.body", snap.sharedItems.size),
                severity = UiSeverity.SUCCESS,
                action = UiAction(
                    id = "srv.stop",
                    label = t("srv.stop"),
                    iconName = "stop",
                    destructive = true,
                ),
            )
            else -> null
        }

        val primaryActions = if (snap.isRunning) {
            listOf(
                UiAction(
                    id = "srv.stop",
                    label = t("srv.stop"),
                    iconName = "stop",
                    destructive = true,
                ),
            )
        } else {
            buildList {
                add(
                    UiAction(
                        id = "srv.start",
                        label = t("srv.start"),
                        iconName = "play",
                        enabled = !serverBusy && snap.sharedItems.isNotEmpty(),
                    ),
                )
                if (documents != null) {
                    add(
                        UiAction(
                            id = "srv.pickSafPkg",
                            label = t("srv.pickSafPkg"),
                            iconName = "usb",
                            enabled = !serverBusy,
                        ),
                    )
                }
                add(
                    UiAction(
                        id = "srv.addFromFiles",
                        label = t("srv.addFromFiles"),
                        iconName = "folder_open",
                        enabled = !serverBusy,
                    ),
                )
            }
        }

        val nodes = buildList {
            add(
                UiNode.TextBlock(
                    text = t("srv.installNotice"),
                    style = "small",
                    severity = UiSeverity.INFO,
                ),
            )

            add(
                UiNode.CardGroup(
                    id = "srv.card.network",
                    title = t("srv.networkSection"),
                    children = buildList {
                        if (hostChipCandidates.size >= 2 && !snap.isRunning) {
                            add(
                                UiNode.ChipSelectorRow(
                                    id = "srv.hostChips",
                                    actionId = "srv.selectHostChip",
                                    label = t("srv.hostLabel"),
                                    options = hostChipCandidates.map { UiChipOption(it, it) },
                                    selectedIds = setOf(serverHostInput.trim()),
                                    multiSelect = false,
                                ),
                            )
                        }
                        add(
                            UiNode.TextFieldRow(
                                id = "srv.hostInput",
                                actionId = "srv.inputHost",
                                label = t("srv.hostLabel"),
                                value = if (snap.isRunning) snap.advertisedHost else serverHostInput,
                                enabled = !snap.isRunning && !serverBusy,
                            ),
                        )
                        add(
                            UiNode.TextFieldRow(
                                id = "srv.portInput",
                                actionId = "srv.inputPort",
                                label = t("srv.portLabel"),
                                value = if (snap.isRunning) snap.boundPort.toString() else serverPortInput,
                                enabled = !snap.isRunning && !serverBusy,
                            ),
                        )
                    },
                ),
            )

            add(
                UiNode.CardGroup(
                    id = "srv.card.status",
                    title = t("srv.statusSection"),
                    children = listOf(
                        UiNode.MetricRow(
                            label = t("srv.metric.url"),
                            value = snap.baseUrl ?: "—",
                            iconName = "link",
                            severity = if (snap.isRunning) UiSeverity.SUCCESS else UiSeverity.INFO,
                        ),
                        UiNode.MetricRow(
                            label = t("srv.metric.manifest"),
                            value = snap.manifestUrl ?: "—",
                            iconName = "description",
                        ),
                        UiNode.MetricRow(
                            label = t("srv.metric.port"),
                            value = if (snap.isRunning) snap.boundPort.toString() else serverPortInput.ifBlank { "—" },
                            iconName = "tune",
                        ),
                        UiNode.MetricRow(
                            label = t("srv.metric.sharedCount"),
                            value = snap.sharedItems.size.toString(),
                            iconName = "pkg",
                        ),
                        UiNode.MetricRow(
                            label = t("srv.metric.activeClients"),
                            value = snap.activeConnections.toString(),
                            iconName = "share",
                        ),
                        UiNode.MetricRow(
                            label = t("srv.metric.bytesServed"),
                            value = formatByteCount(snap.totalBytesServed),
                            iconName = "memory",
                        ),
                    ),
                ),
            )

            add(
                UiNode.CardGroup(
                    id = "srv.card.shared",
                    title = t("srv.sharedTitle"),
                    children = buildList {
                        if (snap.sharedItems.isEmpty()) {
                            add(
                                UiNode.EmptyState(
                                    title = t("srv.emptyShared.title"),
                                    body = t("srv.emptyShared.body"),
                                    iconName = "pkg",
                                    action = if (documents != null) {
                                        UiAction(
                                            id = "srv.pickSafPkg",
                                            label = t("srv.pickSafPkg"),
                                            iconName = "usb",
                                            enabled = !snap.isRunning && !serverBusy,
                                        )
                                    } else {
                                        UiAction(
                                            id = "srv.addFromFiles",
                                            label = t("srv.addFromFiles"),
                                            iconName = "folder_open",
                                            enabled = !snap.isRunning && !serverBusy,
                                        )
                                    },
                                ),
                            )
                        } else {
                            add(
                                UiNode.VirtualTreeViewerSlot(
                                    id = "srv.sharedTree",
                                    actionId = "srv.sharedTreeAction",
                                    title = t("srv.sharedTitle"),
                                    items = snap.sharedItems.map { item ->
                                        TreeSlotItem(
                                            path = item.id,
                                            name = item.alias,
                                            isDirectory = false,
                                            sizeBytes = item.sizeBytes,
                                            meta = item.downloadUrl ?: item.sourceLabel,
                                        )
                                    },
                                    selectedPaths = selectedSharedPkgIds,
                                    multiSelect = true,
                                ),
                            )
                            if (!snap.isRunning) {
                                add(
                                    UiNode.ActionButtonRow(
                                        listOf(
                                            UiAction(
                                                id = "srv.removeSelected",
                                                label = t("srv.removeSelected"),
                                                iconName = "delete",
                                                enabled = !serverBusy && selectedSharedPkgIds.isNotEmpty(),
                                                destructive = true,
                                            ),
                                            UiAction(
                                                id = "srv.clearList",
                                                label = t("srv.clearList"),
                                                iconName = "delete_sweep",
                                                enabled = !serverBusy && snap.sharedItems.isNotEmpty(),
                                                destructive = true,
                                            ),
                                        ),
                                    ),
                                )
                            }
                        }
                    },
                ),
            )

            add(
                UiNode.CardGroup(
                    id = "srv.card.clients",
                    title = t("srv.clientsTitle"),
                    children = buildList {
                        val inFlight = snap.clients.filter { it.status == PkgClientTransferStatus.IN_PROGRESS }
                        for (client in inFlight) {
                            add(
                                UiNode.ProgressRow(
                                    label = "${client.remoteAddress} · ${client.targetLabel}",
                                    progress = client.progressFraction,
                                    detail = t(
                                        "srv.client.inProgress",
                                        formatByteCount(client.bytesSent),
                                        formatByteCount(client.expectedBytes),
                                    ),
                                ),
                            )
                        }
                        if (snap.clients.isEmpty()) {
                            add(UiNode.TextBlock(text = t("srv.clientsEmpty"), style = "caption"))
                        } else {
                            add(
                                UiNode.AuditDiffViewSlot(
                                    id = "srv.clientsAudit",
                                    title = t("srv.clientsTitle"),
                                    checks = snap.clients.asReversed().take(24).map { rec ->
                                        AuditCheckItem(
                                            id = rec.id,
                                            label = "${rec.remoteAddress} · ${rec.method} ${rec.targetLabel}",
                                            detail = formatClientStatusLocked(rec),
                                            severity = clientStatusSeverity(rec.status),
                                        )
                                    },
                                ),
                            )
                        }
                    },
                ),
            )

            add(
                UiNode.LiveConsoleSlot(
                    id = "srv.console",
                    actionId = "",
                    title = t("common.console"),
                    statusLabel = t(if (snap.isRunning) "common.running" else "common.idle"),
                    isRunning = snap.isRunning,
                    lines = activityLog,
                ),
            )
        }

        return ModuleScreenSpec(
            title = t("page.server"),
            subtitle = t("page.server.subtitle"),
            banner = banner,
            primaryActions = primaryActions,
            nodes = nodes,
            isBusy = serverBusy,
        )
    }

    private fun formatClientStatusLocked(rec: PkgClientTransferRecord): String = when (rec.status) {
        PkgClientTransferStatus.IN_PROGRESS -> t(
            "srv.client.inProgress",
            formatByteCount(rec.bytesSent),
            formatByteCount(rec.expectedBytes),
        )
        PkgClientTransferStatus.HTTP_DELIVERED -> t(
            "srv.client.httpDelivered",
            formatByteCount(rec.bytesSent),
        )
        PkgClientTransferStatus.PARTIAL_RANGE_SERVED -> t(
            "srv.client.partialRange",
            formatByteCount(rec.bytesSent),
            rec.resolvedRange ?: "bytes",
        )
        PkgClientTransferStatus.INTERRUPTED -> t(
            "srv.client.interrupted",
            formatByteCount(rec.bytesSent),
            formatByteCount(rec.expectedBytes),
        )
        PkgClientTransferStatus.HEAD_PROBE -> t(
            "srv.client.headProbe",
            formatByteCount(rec.expectedBytes),
        )
        PkgClientTransferStatus.BLOCKED -> t(
            "srv.client.blocked",
            rec.targetLabel,
        )
    }

    private fun clientStatusSeverity(status: PkgClientTransferStatus): UiSeverity = when (status) {
        PkgClientTransferStatus.IN_PROGRESS, PkgClientTransferStatus.HEAD_PROBE -> UiSeverity.INFO
        PkgClientTransferStatus.HTTP_DELIVERED, PkgClientTransferStatus.PARTIAL_RANGE_SERVED -> UiSeverity.SUCCESS
        PkgClientTransferStatus.INTERRUPTED -> UiSeverity.WARNING
        PkgClientTransferStatus.BLOCKED -> UiSeverity.ERROR
    }

    // ------------------------------------------------------------------ Utilitários internos

    private fun initializeLocalPanes(launchUri: String?) {
        runCatching {
            val root = fileManager.localRoot
            if (!launchUri.isNullOrBlank() && !launchUri.startsWith("content://")) {
                val rawFile = if (launchUri.startsWith("file:")) File(URI(launchUri)) else File(launchUri)
                val safeTarget = runCatching { fileManager.resolveSafeLocal(rawFile.path) }.getOrNull()
                if (safeTarget != null && safeTarget.exists()) {
                    if (safeTarget.isDirectory) {
                        fileManager.paneA.localDir = safeTarget
                    } else if (safeTarget.isFile) {
                        fileManager.paneA.localDir = safeTarget.parentFile?.let { fileManager.resolveSafeLocal(it.path) } ?: root
                    }
                }
            }
            populateLocalPaneSync(PaneId.A)
            populateLocalPaneSync(PaneId.B)
            if (!launchUri.isNullOrBlank() && !launchUri.startsWith("content://")) {
                val rawFile = if (launchUri.startsWith("file:")) File(URI(launchUri)) else File(launchUri)
                val safeFile = runCatching { fileManager.resolveSafeLocal(rawFile.path) }.getOrNull()
                if (safeFile != null && safeFile.isFile) {
                    fileManager.updateSelection(PaneId.A, setOf(safeFile.canonicalPath))
                }
            }
        }
    }

    private fun populateLocalPaneSync(id: PaneId) {
        val p = fileManager.pane(id)
        val dir = fileManager.resolveSafeLocal(p.localDir.path)
        if (!dir.exists()) dir.mkdirs()
        val entries = dir.listFiles().orEmpty().mapNotNull { child ->
            if (Files.isSymbolicLink(child.toPath())) return@mapNotNull null
            if (child.name.startsWith(".cdk_part_") || child.name.startsWith(".cdk_bak_")) return@mapNotNull null
            val isDir = child.isDirectory
            val rel = fileManager.relativeToLocalRoot(child)
            VfsEntry(
                id = child.canonicalPath,
                name = child.name,
                displayPath = "/$rel",
                isDirectory = isDir,
                sizeBytes = if (isDir) 0L else child.length().coerceAtLeast(0L),
                modifiedEpochSec = child.lastModified().takeIf { it > 0L }?.div(1000L),
            )
        }
        p.entries = entries
        fileManager.setSortField(id, p.sortField)
    }

    private fun loadSavedPreferences() {
        runCatching {
            val prefs = host.preferences
            for (paneId in PaneId.entries) {
                val form = ftpForms.getValue(paneId)
                form.host = prefs.getString("ftp.host.${paneId.name}", "")
                form.port = prefs.getString("ftp.port.${paneId.name}", FtpFileClient.DEFAULT_PORT.toString())
                    .ifBlank { FtpFileClient.DEFAULT_PORT.toString() }
                form.username = prefs.getString("ftp.user.${paneId.name}", FtpFileClient.DEFAULT_USER)
                    .ifBlank { FtpFileClient.DEFAULT_USER }
                form.remotePath = prefs.getString("ftp.path.${paneId.name}", "/dev_hdd0")
                    .ifBlank { "/dev_hdd0" }
            }
            val savedPort = prefs.getString(PREF_SERVER_PORT, LocalPkgHttpServer.DEFAULT_PORT.toString())
            if (savedPort.isNotBlank()) {
                serverPortInput = savedPort
            }
            val favJson = prefs.getString(PREF_FAVORITES, "")
            if (favJson.isNotBlank()) {
                val arr = Json.parseToJsonElement(favJson) as? JsonArray
                arr?.forEach { elem ->
                    val obj = elem as? JsonObject ?: return@forEach
                    val id = obj["id"]?.jsonPrimitive?.content.orEmpty()
                    val label = obj["label"]?.jsonPrimitive?.content.orEmpty()
                    val backendName = obj["backend"]?.jsonPrimitive?.content.orEmpty()
                    val target = obj["target"]?.jsonPrimitive?.content.orEmpty()
                    val backend = PaneBackend.entries.firstOrNull { it.name == backendName } ?: return@forEach
                    if (id.isNotBlank() && label.isNotBlank() && backend != PaneBackend.SAF) {
                        favorites += FavoriteLocation(id = id, label = label, backend = backend, target = target)
                    }
                }
                selectedFavoriteId = favorites.firstOrNull()?.id
            }
        }
    }

    private fun persistFavoritesLocked() {
        runCatching {
            val jsonStr = buildJsonArray {
                for (fav in favorites) {
                    // URIs SAF duram apenas na sessão concedida; persistimos Local e FTP (sem credenciais).
                    if (fav.backend == PaneBackend.SAF) continue
                    add(
                        buildJsonObject {
                            put("id", fav.id)
                            put("label", fav.label)
                            put("backend", fav.backend.name)
                            put("target", fav.target)
                        },
                    )
                }
            }.toString()
            host.preferences.putString(PREF_FAVORITES, jsonStr)
        }
    }

    private fun savePrefString(key: String, value: String) {
        runCatching { host.preferences.putString(key, value) }
    }

    private fun detectDefaultServerHost() {
        val detected = runCatching { host.network.localLanAddresses() }.getOrDefault(emptyList())
            .firstOrNull { it.isNotBlank() }
        serverHostInput = detected ?: "127.0.0.1"
    }

    private fun buildFtpConfigFromForm(form: FtpFormFields): FtpEndpointConfig {
        val cleanHost = form.host.trim()
        if (cleanHost.isEmpty()) throw VfsException(VfsErrorKind.FTP_CONNECT_FAILED)
        val parsedPort = form.port.trim().toIntOrNull()
            ?: throw VfsException(VfsErrorKind.FTP_CONNECT_FAILED)
        if (parsedPort !in 1..65535) throw VfsException(VfsErrorKind.FTP_CONNECT_FAILED)
        val user = form.username.trim().ifEmpty { FtpFileClient.DEFAULT_USER }
        val pass = form.password.ifEmpty { FtpFileClient.DEFAULT_PASS }
        return FtpEndpointConfig(
            host = cleanHost,
            port = parsedPort,
            username = user,
            password = pass,
        )
    }

    private fun resolveSafeDisplayName(uri: String): String {
        val fromHost = runCatching { host.storage.resolveDisplayName(uri) }.getOrNull().orEmpty().trim()
        if (fromHost.isNotEmpty()) return fromHost
        return uri.substringAfterLast('/').substringAfterLast(':').trim()
    }

    private fun cleanupStagedInspectFiles() {
        val snapshot = synchronized(stagedInspectFiles) {
            stagedInspectFiles.toList().also { stagedInspectFiles.clear() }
        }
        for (file in snapshot) {
            runCatching {
                if (!Files.isSymbolicLink(file.toPath())) {
                    Files.deleteIfExists(file.toPath())
                }
            }
        }
    }

    private fun postFilesError(message: String) {
        synchronized(stateLock) {
            postFilesErrorLocked(message)
        }
        renderBothPages()
    }

    private fun postFilesErrorLocked(message: String) {
        filesErrorBanner = UiBanner(
            title = t("page.files"),
            body = message,
            severity = UiSeverity.ERROR,
            action = UiAction("fm.cancelPendingConfirm", t("fm.cancelConfirm")),
        )
        appendLogLocked(UiSeverity.ERROR, message)
    }

    private fun postServerError(message: String) {
        synchronized(stateLock) {
            serverErrorBanner = UiBanner(
                title = t("page.server"),
                body = message,
                severity = UiSeverity.ERROR,
                action = UiAction("srv.dismissBanner", t("fm.cancelConfirm")),
            )
            appendLogLocked(UiSeverity.ERROR, message)
        }
        renderBothPages()
    }

    private fun appendLogLocked(level: UiSeverity, message: String) {
        val ts = LOG_TIME_FORMATTER.format(Instant.now().atZone(ZoneOffset.UTC))
        activityLog = (activityLog + ConsoleLineItem(timestamp = ts, level = level, message = message)).takeLast(60)
    }

    private class FileTaskFailure(val localized: String, cause: VfsException) : Exception(localized, cause)

    private fun mapErrorToMessage(err: Throwable): String = when (err) {
        is FileTaskFailure -> err.localized
        is UnsupportedFtpShareException -> t("err.ftpShareUnsupported")
        is VfsException -> when (err.kind) {
            VfsErrorKind.NO_SELECTION -> t("err.noSelection")
            VfsErrorKind.SINGLE_SELECTION_REQUIRED -> t("err.singleSelection")
            VfsErrorKind.INVALID_NAME -> t("err.invalidName")
            VfsErrorKind.OUTSIDE_ROOT -> t("err.outsideRoot")
            VfsErrorKind.PROTECTED_PATH -> t("err.protectedPath")
            VfsErrorKind.NON_LOCAL_HOST -> t("err.nonLocalHost")
            VfsErrorKind.SAF_NOT_CONFIGURED -> t("err.safNotReady")
            VfsErrorKind.FTP_NOT_CONNECTED -> t("err.ftpNotConnected")
            VfsErrorKind.FTP_CONNECT_FAILED -> t("err.ftpConnect")
            VfsErrorKind.FTP_AUTH_FAILED -> t("err.ftpAuth")
            VfsErrorKind.NOT_FOUND -> t("err.notFound")
            VfsErrorKind.NAME_CONFLICT -> t("fm.confirmOverwrite.title")
            VfsErrorKind.SAME_DESTINATION -> t("err.sameDestination")
            VfsErrorKind.INSUFFICIENT_SPACE -> t("err.noSpace")
            VfsErrorKind.COPY_VERIFY_FAILED -> t("err.copyVerifyFailed")
            VfsErrorKind.TRANSFER_FAILED -> t("err.transferFailed")
        }
        is PkgServerException -> when (err.kind) {
            PkgServerErrorKind.INVALID_PORT -> t("err.invalidPort")
            PkgServerErrorKind.PORT_IN_USE -> t("err.portInUse")
            PkgServerErrorKind.NON_LOCAL_HOST -> t("err.nonLocalHost")
            PkgServerErrorKind.NO_PACKAGES_TO_SERVE -> t("err.noPackagesToServe")
            PkgServerErrorKind.ONLY_PKG_ALLOWED -> t("err.onlyPkgAllowed")
            PkgServerErrorKind.OUTSIDE_ROOT -> t("err.outsideRoot")
            PkgServerErrorKind.SERVER_RUNNING_MODIFY -> t("err.serverRunningModify")
            PkgServerErrorKind.BIND_FAILED -> t("err.portInUse")
        }
        is FtpClientException -> when (err.kind) {
            FtpFailureKind.NON_LOCAL_HOST -> t("err.nonLocalHost")
            FtpFailureKind.PROTECTED_PATH -> t("err.protectedPath")
            FtpFailureKind.INVALID_NAME -> t("err.invalidName")
            FtpFailureKind.INVALID_PATH -> t("err.outsideRoot")
            FtpFailureKind.AUTH_FAILED -> t("err.ftpAuth")
            FtpFailureKind.CONNECTION_FAILED,
            FtpFailureKind.TIMEOUT,
            FtpFailureKind.INVALID_TARGET,
            FtpFailureKind.PASV_HOST_MISMATCH,
            -> t("err.ftpConnect")
            FtpFailureKind.NOT_FOUND -> t("err.notFound")
            FtpFailureKind.SIZE_MISMATCH, FtpFailureKind.ROLLBACK_FAILED -> t("err.copyVerifyFailed")
            else -> t("err.transferFailed")
        }
        else -> t("err.transferFailed")
    }

    private fun t(key: String, vararg args: Any): String = host.strings.get(key, *args)

    private class UnsupportedFtpShareException : RuntimeException()

    private data class TreeCandidate(
        val id: String,
        val name: String,
        val meta: String?,
    )

    companion object {
        private const val PREF_FAVORITES = "favorites.v1"
        private const val PREF_SERVER_PORT = "server.port"

        private val FTP_QUICK_PATHS = listOf(
            "/dev_hdd0",
            "/dev_hdd0/packages",
            "/dev_hdd0/GAMES",
            "/dev_hdd0/game",
            "/dev_usb000",
        )

        private val LOG_TIME_FORMATTER: DateTimeFormatter =
            DateTimeFormatter.ofPattern("HH:mm:ss", Locale.ROOT)

        private fun extractPaneSuffix(actionId: String): PaneId =
            if (actionId.endsWith(".B")) PaneId.B else PaneId.A

        internal fun formatByteCount(bytes: Long): String {
            val safe = bytes.coerceAtLeast(0L)
            return when {
                safe < 1024L -> "$safe B"
                safe < 1024L * 1024L -> String.format(Locale.ROOT, "%.1f KB", safe / 1024.0)
                safe < 1024L * 1024L * 1024L -> String.format(Locale.ROOT, "%.2f MB", safe / (1024.0 * 1024.0))
                else -> String.format(Locale.ROOT, "%.2f GB", safe / (1024.0 * 1024.0 * 1024.0))
            }
        }

        /**
         * Reconcilia payloads emitidos por `VirtualTreeViewerSlot` preservando nomes com vírgula
         * quando clicados individualmente (`path`) ou via seleção visível (`path = "*"`).
         */
        private fun resolveTreeSelection(
            payload: Map<String, String>,
            entries: List<TreeCandidate>,
            currentSelected: Set<String>,
            query: String,
            multiSelect: Boolean,
        ): Set<String> {
            val knownIds = entries.mapTo(LinkedHashSet()) { it.id }
            val targetPath = payload["path"].orEmpty()
            val rawSelected = payload["selected"]
            val anyIdContainsComma = knownIds.any { ',' in it }

            if (targetPath == "*") {
                val term = query.trim()
                val visibleIds = if (term.isEmpty()) {
                    knownIds
                } else {
                    entries.filter { e ->
                        e.id.contains(term, ignoreCase = true) ||
                            e.name.contains(term, ignoreCase = true) ||
                            (e.meta?.contains(term, ignoreCase = true) == true)
                    }.mapTo(LinkedHashSet()) { it.id }
                }
                if (!anyIdContainsComma && rawSelected != null) {
                    return rawSelected.split(',').filter { it in knownIds }.toSet()
                }
                val allVisibleSelected = visibleIds.isNotEmpty() && visibleIds.all { it in currentSelected }
                return if (allVisibleSelected) currentSelected - visibleIds else currentSelected + visibleIds
            }

            if (targetPath.isNotEmpty() && targetPath in knownIds) {
                if (!anyIdContainsComma && rawSelected != null) {
                    return rawSelected.split(',').filter { it in knownIds }.toSet()
                }
                return if (multiSelect) {
                    if (targetPath in currentSelected) currentSelected - targetPath else currentSelected + targetPath
                } else {
                    if (targetPath in currentSelected) emptySet() else setOf(targetPath)
                }
            }

            if (rawSelected != null) {
                if (rawSelected.isEmpty()) return emptySet()
                if (!anyIdContainsComma) {
                    return rawSelected.split(',').filter { it in knownIds }.toSet()
                }
            }

            return currentSelected.intersect(knownIds)
        }
    }
}

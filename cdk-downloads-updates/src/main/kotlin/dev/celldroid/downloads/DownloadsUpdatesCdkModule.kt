package dev.celldroid.downloads

import dev.celldroid.api.AuditCheckItem
import dev.celldroid.api.CellModule
import dev.celldroid.api.ConsoleLineItem
import dev.celldroid.api.HostServices
import dev.celldroid.api.ModuleMultiDocumentPicker
import dev.celldroid.api.ModuleScreenController
import dev.celldroid.api.ModuleScreenSpec
import dev.celldroid.api.ModuleServicesV2
import dev.celldroid.api.ModuleSqlDatabaseService
import dev.celldroid.api.PagedModuleController
import dev.celldroid.api.TreeSlotItem
import dev.celldroid.api.UiAction
import dev.celldroid.api.UiBanner
import dev.celldroid.api.UiChipOption
import dev.celldroid.api.UiNode
import dev.celldroid.api.UiSeverity
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream
import java.io.IOException
import java.io.InputStream
import java.net.URI
import java.nio.charset.StandardCharsets
import java.util.Locale
import java.util.UUID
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

/** Ponto de entrada do módulo opcional `downloads-updates` (API v2). */
class DownloadsUpdatesCdkModule : CellModule {
    override val id: String = MODULE_ID
    override val apiVersion: Int = 2

    override fun createScreen(host: HostServices, launchUri: String?): ModuleScreenController =
        DownloadsUpdatesController(host = host, launchUri = launchUri)

    companion object {
        const val MODULE_ID: String = "downloads-updates"
    }
}

/**
 * Controlador paginado (2 abas: `0` = Downloads, `1` = Atualizações de jogos) renderizado pelo host
 * em `HorizontalPager` com indicador sincronizado e `BackHandler` retornando à primeira página.
 */
class DownloadsUpdatesController(
    private val host: HostServices,
    launchUri: String? = null,
    httpClientOverride: HttpStreamClient? = null,
    usableSpaceProvider: UsableSpaceProvider = UsableSpaceProvider { dir -> dir.usableSpace },
    commitStrategy: FileCommitStrategy = DefaultFileCommitStrategy,
    private val ioDispatcher: CoroutineDispatcher = Dispatchers.IO,
    private val clock: () -> Long = System::currentTimeMillis,
    private val retryDelayMs: Long = 250L,
    repositoryOverride: CatalogRepository? = null,
) : PagedModuleController {

    private val v2: ModuleServicesV2? = host as? ModuleServicesV2
    private val multiPicker: ModuleMultiDocumentPicker? = host as? ModuleMultiDocumentPicker
    private val sqlService: ModuleSqlDatabaseService? = host as? ModuleSqlDatabaseService

    private val scope = CoroutineScope(SupervisorJob() + ioDispatcher)
    private val disposed = AtomicBoolean(false)
    private val importCancelledFlag = AtomicBoolean(false)
    private val uiLock = Any()

    val workspace = ModuleWorkspacePaths(File(host.storage.defaultOutputDir))
    private val persistence = TransferQueuePersistence(workspace)
    private val httpClient: HttpStreamClient = httpClientOverride
        ?: ModuleServicesHttpClient(v2)

    val catalogRepo: CatalogRepository = repositoryOverride
        ?: run {
            val db = runCatching { sqlService?.openDatabase(CATALOG_DB_NAME) }.getOrNull()
            if (db != null) {
                SqliteCatalogRepository(db)
            } else {
                DiskIndexedCatalogRepository(File(workspace.stateDir, "catalog-db"))
            }
        }

    private val gameUpdateService = GameUpdateService { manifestUrl ->
        fetchBoundedManifest(manifestUrl)
    }

    val queueEngine = DownloadQueueEngine(
        workspace = workspace,
        persistence = persistence,
        httpClient = httpClient,
        usableSpaceProvider = usableSpaceProvider,
        commitStrategy = commitStrategy,
        clock = clock,
        retryDelayMs = retryDelayMs,
        lock = uiLock,
        onStateChanged = { renderBothPages() },
    )

    // ---- Estado da Página 0 (Downloads) — sem reter catálogo inteiro em RAM ----
    private var sourceInput: String = host.preferences.getString(PREF_LAST_SOURCE_INPUT, "")
    private var savedSources: List<SavedCatalogSource> = persistence.loadSavedSources()
    private var selectedSavedSourceId: String = savedSources.firstOrNull()?.id.orEmpty()
    private var maxImportBytes: Long = loadConfiguredMaxImportBytes()

    private var importedSources: List<CatalogSourceRecord> = emptyList()
    private var currentPage: CatalogPageResult = CatalogPageResult(
        items = emptyList(),
        totalMatching = 0,
        totalCatalog = 0,
        page = 0,
        pageSize = CatalogQuery.DEFAULT_PAGE_SIZE,
    )
    private var lastImportReport: CatalogImportReport? = null
    private var importProgress: CatalogImportProgress? = null
    private var importJob: Job? = null

    private var searchQuery: String = ""
    private var treeFilterQuery: String = ""
    private var regionFilter: CatalogRegion = CatalogRegion.ALL
    private var typeFilter: CatalogContentType = CatalogContentType.ALL
    private var sizeFilter: CatalogSizeFilter = CatalogSizeFilter.ALL
    private var sourceFilterId: String? = null
    private var sortOrder: CatalogSortOrder = CatalogSortOrder.NAME_ASC
    private var pageIndex: Int = 0
    private var pageSize: Int = CatalogQuery.DEFAULT_PAGE_SIZE

    private var selectedCatalogIds: Set<String> = emptySet()
    private var focusedCatalogId: String? = null
    private var focusedCatalogItem: AuthorizedCatalogItem? = null

    private var directUrlInput: String = ""
    private var directTitleInput: String = ""
    private var directHashInput: String = ""
    private var directUrlError: String? = null
    private var directHashError: String? = null
    private var directProbeResult: DirectLinkProbeResult? = null
    private var lastHttpsCheck: SourceHttpsCheckResult? = null

    private var downloadsBusy: Boolean = false
    private var downloadsStatusMessage: String? = null
    private var downloadsBanner: UiBanner? = null

    // ---- Estado da Página 1 (Atualizações de jogos) ----
    private var titleIdInput: String = host.preferences.getString(PREF_LAST_TITLE_ID, "")
    private var localVersionInput: String = host.preferences.getString(PREF_LAST_LOCAL_VER, "")
    private var localSourcePathInput: String = ""
    private var localMetadata: LocalPackageMetadata? = null
    private var updateSummary: UpdateAuditSummary = UpdateAuditSummary(
        state = UpdateCheckState.IDLE,
        queriedId = "",
    )
    private var selectedUpdateKeys: Set<String> = emptySet()
    private var updateTreeQuery: String = ""

    private var updatesBusy: Boolean = false
    private var updatesStatusMessage: String? = null

    // ---- Estado compartilhado (Fila + Log) ----
    private var logs: List<ConsoleLineItem> = emptyList()
    private var queueWorkerJob: Job? = null
    private var activePageIndex: Int = 0

    private val downloadsPageFlow: MutableStateFlow<ModuleScreenSpec>
    private val updatesPageFlow: MutableStateFlow<ModuleScreenSpec>

    override val state: StateFlow<ModuleScreenSpec>
        get() = downloadsPageFlow.asStateFlow()

    override val pageTitles: List<String>
        get() = listOf(t("tab.downloads"), t("tab.updates"))

    override fun page(index: Int): StateFlow<ModuleScreenSpec> = when (index) {
        0 -> downloadsPageFlow.asStateFlow()
        1 -> updatesPageFlow.asStateFlow()
        else -> throw IndexOutOfBoundsException("Invalid module page index: $index")
    }

    override fun onPageSelected(index: Int) {
        synchronized(uiLock) {
            if (index in 0..1) activePageIndex = index
        }
    }

    init {
        refreshCatalogPageLocked()
        downloadsPageFlow = MutableStateFlow(buildDownloadsSpec())
        updatesPageFlow = MutableStateFlow(buildUpdatesSpec())

        scope.launch {
            host.localeTag.collect {
                if (!disposed.get()) renderBothPages()
            }
        }
        val initialUri = launchUri?.trim().orEmpty()
        if (initialUri.isNotEmpty()) {
            val lower = initialUri.lowercase(Locale.ROOT)
            if (lower.endsWith(".sfo") || lower.endsWith(".pkg")) {
                localSourcePathInput = initialUri
                renderBothPages()
                triggerReadLocalMetadata(initialUri, isSafGrant = false)
            } else {
                sourceInput = initialUri
                renderBothPages()
                triggerLoadCatalogSources(listOf(initialUri), isSafGrant = false)
            }
        } else if (queueEngine.nextQueuedItemOrNull() != null) {
            ensureQueueWorkerRunning()
        }
    }

    private fun t(key: String): String = host.strings.get(key)

    private fun tf(key: String, vararg args: Any): String {
        val formatted = host.strings.get(key, *args)
        return if (args.isNotEmpty() && ('%' in formatted)) {
            runCatching { String.format(Locale.ROOT, formatted, *args) }.getOrDefault(formatted)
        } else {
            formatted
        }
    }

    override fun onDispose() {
        if (!disposed.compareAndSet(false, true)) return
        importCancelledFlag.set(true)
        importJob?.cancel()
        queueEngine.requestPauseAll()
        queueWorkerJob?.cancel()
        scope.cancel()
        runCatching { catalogRepo.close() }
    }

    override fun onAction(actionId: String, payload: Map<String, String>) {
        if (disposed.get() || !scope.isActive) return
        val value = payload["value"].orEmpty()

        when {
            // ---------------- Página 0: Downloads ----------------
            actionId == ACTION_DL_SOURCE_INPUT -> updateUi {
                sourceInput = value
                lastHttpsCheck = null
                host.preferences.putString(PREF_LAST_SOURCE_INPUT, value.take(2048))
            }
            actionId == ACTION_DL_PICK_LIST -> triggerPickCatalogListSaf()
            actionId == ACTION_DL_PICK_MULTIPLE -> triggerPickMultipleCatalogListsSaf()
            actionId == ACTION_DL_CANCEL_IMPORT -> cancelActiveImport()
            actionId == ACTION_DL_LOAD_SOURCE -> triggerLoadCatalogSources(listOf(sourceInput), isSafGrant = false)
            actionId == ACTION_DL_CHECK_HTTPS -> triggerCheckSourceHttps(sourceInput)
            actionId == ACTION_DL_REFRESH_SOURCES -> {
                val target = synchronized(uiLock) {
                    savedSources.firstOrNull { it.id == selectedSavedSourceId }?.location ?: sourceInput
                }
                if (target.isNotBlank()) triggerLoadCatalogSources(listOf(target), isSafGrant = false)
            }
            actionId == ACTION_DL_SAVE_SOURCE -> saveCurrentSource()
            actionId == ACTION_DL_CLEAR_CATALOG -> {
                cancelActiveImport()
                catalogRepo.clearAll()
                updateUi {
                    lastImportReport = null
                    selectedCatalogIds = emptySet()
                    focusedCatalogId = null
                    focusedCatalogItem = null
                    sourceFilterId = null
                    pageIndex = 0
                    pageSize = CatalogQuery.DEFAULT_PAGE_SIZE
                    downloadsBanner = null
                    refreshCatalogPageLocked()
                }
            }
            actionId == ACTION_DL_SELECT_IMPORT_LIMIT -> {
                val chosen = (payload["optionId"] ?: payload["selected"] ?: value)
                val nextLimit = when (chosen) {
                    "limit.16" -> CatalogImportConfig.LIMIT_16_MIB
                    "limit.64" -> CatalogImportConfig.LIMIT_64_MIB
                    "limit.128" -> CatalogImportConfig.LIMIT_128_MIB
                    else -> return
                }
                updateUi {
                    maxImportBytes = nextLimit
                    host.preferences.putString(PREF_MAX_IMPORT_BYTES, nextLimit.toString())
                }
            }
            actionId == ACTION_DL_SELECT_SAVED_SOURCE -> {
                val chosen = payload["optionId"] ?: payload["selected"] ?: value
                updateUi {
                    if (savedSources.any { it.id == chosen }) {
                        selectedSavedSourceId = chosen
                    }
                }
            }
            actionId == ACTION_DL_SYNC_SELECTED_SOURCE -> {
                val chosen = synchronized(uiLock) {
                    savedSources.firstOrNull { it.id == selectedSavedSourceId }
                }
                if (chosen != null) {
                    updateUi { sourceInput = chosen.location }
                    triggerLoadCatalogSources(listOf(chosen.location), isSafGrant = false)
                }
            }
            actionId == ACTION_DL_REMOVE_SAVED_SOURCE -> removeSelectedSavedSource()

            actionId == ACTION_DL_SEARCH_INPUT -> updateUi {
                searchQuery = value
                pageIndex = 0
                refreshCatalogPageLocked()
            }
            actionId == ACTION_DL_REGION_FILTER -> {
                val id = (payload["optionId"] ?: payload["selected"] ?: value).removePrefix("region.")
                val region = CatalogRegion.entries.firstOrNull { it.name == id } ?: return
                updateUi {
                    regionFilter = region
                    pageIndex = 0
                    refreshCatalogPageLocked()
                }
            }
            actionId == ACTION_DL_TYPE_FILTER -> {
                val id = (payload["optionId"] ?: payload["selected"] ?: value).removePrefix("type.")
                val cType = CatalogContentType.entries.firstOrNull { it.name == id } ?: return
                updateUi {
                    typeFilter = cType
                    pageIndex = 0
                    refreshCatalogPageLocked()
                }
            }
            actionId == ACTION_DL_SIZE_FILTER -> {
                val id = (payload["optionId"] ?: payload["selected"] ?: value).removePrefix("size.")
                val band = CatalogSizeFilter.entries.firstOrNull { it.name == id } ?: return
                updateUi {
                    sizeFilter = band
                    pageIndex = 0
                    refreshCatalogPageLocked()
                }
            }
            actionId == ACTION_DL_SOURCE_FILTER -> {
                val id = (payload["optionId"] ?: payload["selected"] ?: value).removePrefix("src.")
                updateUi {
                    sourceFilterId = if (id == "ALL" || id.isBlank()) null else id
                    pageIndex = 0
                    refreshCatalogPageLocked()
                }
            }
            actionId == ACTION_DL_SORT -> {
                val id = (payload["optionId"] ?: payload["selected"] ?: value).removePrefix("sort.")
                val order = CatalogSortOrder.entries.firstOrNull { it.name == id } ?: return
                updateUi {
                    sortOrder = order
                    pageIndex = 0
                    refreshCatalogPageLocked()
                }
            }
            actionId == ACTION_DL_PAGE_PREV -> updateUi {
                if (pageIndex > 0) {
                    pageIndex--
                    refreshCatalogPageLocked()
                }
            }
            actionId == ACTION_DL_PAGE_NEXT -> updateUi {
                if (pageIndex + 1 < currentPage.totalPages) {
                    pageIndex++
                    refreshCatalogPageLocked()
                }
            }
            actionId == ACTION_DL_LOAD_MORE -> updateUi {
                val nextSize = (pageSize + CatalogQuery.DEFAULT_PAGE_SIZE).coerceAtMost(CatalogQuery.MAX_PAGE_SIZE)
                if (nextSize != pageSize) {
                    pageSize = nextSize
                    pageIndex = 0
                    refreshCatalogPageLocked()
                }
            }
            actionId == ACTION_DL_RESET_FILTERS -> updateUi {
                searchQuery = ""
                treeFilterQuery = ""
                regionFilter = CatalogRegion.ALL
                typeFilter = CatalogContentType.ALL
                sizeFilter = CatalogSizeFilter.ALL
                sourceFilterId = null
                sortOrder = CatalogSortOrder.NAME_ASC
                pageIndex = 0
                pageSize = CatalogQuery.DEFAULT_PAGE_SIZE
                refreshCatalogPageLocked()
            }
            actionId == ACTION_DL_TREE_SELECT -> {
                val clickedPath = payload["path"].orEmpty()
                val nextVisibleSelected = parseSelectedSet(payload["selected"])
                val nextQuery = payload["query"] ?: treeFilterQuery
                updateUi {
                    treeFilterQuery = nextQuery
                    val visibleIds = currentPage.items.mapTo(HashSet()) { it.id }
                    // Preserva seleções de outras páginas
                    val merged = LinkedHashSet<String>(selectedCatalogIds)
                    merged.removeAll(visibleIds)
                    merged.addAll(nextVisibleSelected.filter { it in visibleIds })
                    selectedCatalogIds = merged

                    if (clickedPath.isNotBlank() && clickedPath != "*" && clickedPath in visibleIds) {
                        focusedCatalogId = clickedPath
                        focusedCatalogItem = currentPage.items.firstOrNull { it.id == clickedPath }
                    } else if (focusedCatalogId == null) {
                        val firstId = selectedCatalogIds.firstOrNull() ?: currentPage.items.firstOrNull()?.id
                        focusedCatalogId = firstId
                        focusedCatalogItem = firstId?.let { id ->
                            currentPage.items.firstOrNull { it.id == id } ?: catalogRepo.getItemById(id)
                        }
                    }
                }
            }
            actionId == ACTION_DL_CLEAR_SELECTION -> updateUi {
                selectedCatalogIds = emptySet()
                appendLogLocked(UiSeverity.INFO, t("msg.selectionCleared"))
            }
            actionId == ACTION_DL_CHECK_AVAILABILITY -> triggerCheckAvailability()
            actionId == ACTION_DL_ENQUEUE_SELECTED -> enqueueSelectedCatalogItems()
            actionId == ACTION_DL_ENQUEUE_FOCUSED -> enqueueFocusedCatalogItem()

            actionId == ACTION_DL_DIRECT_URL_INPUT -> updateUi {
                directUrlInput = value
                directUrlError = null
                if (directProbeResult?.url != value.trim()) directProbeResult = null
            }
            actionId == ACTION_DL_DIRECT_TITLE_INPUT -> updateUi {
                directTitleInput = value
            }
            actionId == ACTION_DL_DIRECT_HASH_INPUT -> updateUi {
                directHashInput = value
                directHashError = if (AuthorizedContentPolicy.isValidOptionalHashInput(value)) {
                    null
                } else {
                    t("dl.directInvalidHash")
                }
            }
            actionId == ACTION_DL_PROBE_DIRECT -> triggerProbeDirectLink()
            actionId == ACTION_DL_ENQUEUE_DIRECT -> enqueueDirectLinkFromInputs()

            // ---------------- Página 1: Atualizações de jogos ----------------
            actionId == ACTION_UP_TITLE_ID_INPUT -> updateUi {
                titleIdInput = value
                host.preferences.putString(PREF_LAST_TITLE_ID, value.take(64))
            }
            actionId == ACTION_UP_LOCAL_VER_INPUT -> updateUi {
                localVersionInput = value
                host.preferences.putString(PREF_LAST_LOCAL_VER, value.take(32))
            }
            actionId == ACTION_UP_SOURCE_PATH_INPUT -> updateUi {
                localSourcePathInput = value
            }
            actionId == ACTION_UP_PICK_SOURCE -> triggerPickSfoOrPkgSaf()
            actionId == ACTION_UP_READ_LOCAL_FILE -> {
                if (localSourcePathInput.isNotBlank()) {
                    triggerReadLocalMetadata(localSourcePathInput, isSafGrant = false)
                }
            }
            actionId == ACTION_UP_CHECK_UPDATES -> triggerCheckUpdates()
            actionId == ACTION_UP_TREE_SELECT -> {
                val nextSelected = parseSelectedSet(payload["selected"])
                val nextQuery = payload["query"] ?: updateTreeQuery
                updateUi {
                    updateTreeQuery = nextQuery
                    val validKeys = updateSummary.packages.mapTo(HashSet()) { updateTreeItemPath(it) }
                    selectedUpdateKeys = nextSelected.filterTo(LinkedHashSet()) { it in validKeys }
                }
            }
            actionId == ACTION_UP_ENQUEUE_PENDING -> enqueuePlannedUpdates(
                synchronized(uiLock) { updateSummary.pendingPackages },
            )
            actionId == ACTION_UP_ENQUEUE_SELECTED -> {
                val selected = synchronized(uiLock) {
                    updateSummary.packages.filter { updateTreeItemPath(it) in selectedUpdateKeys }
                }
                enqueuePlannedUpdates(selected)
            }
            actionId == ACTION_UP_ENQUEUE_ALL -> enqueuePlannedUpdates(
                synchronized(uiLock) { updateSummary.packages },
            )

            // ---------------- Ações da Fila (disjuntas p0.q.* e p1.q.*) ----------------
            actionId.startsWith("p0.q.") -> handleQueueAction(actionId.removePrefix("p0.q."))
            actionId.startsWith("p1.q.") -> handleQueueAction(actionId.removePrefix("p1.q."))
            actionId == "p0.log.clear" || actionId == "p1.log.clear" -> updateUi {
                logs = emptyList()
            }
            actionId == "p0.log.export" || actionId == "p1.log.export" -> triggerExportDiagnosticLogs()
        }
    }

    // ------------------------------------------------------------------
    // Fluxos assíncronos — Importação em streaming, HTTPS e Disponibilidade
    // ------------------------------------------------------------------

    private fun triggerPickCatalogListSaf() {
        val docs = v2?.documents ?: return
        scope.launch {
            val uri = runCatching { docs.pick(directory = false) }.getOrNull() ?: return@launch
            updateUi { sourceInput = uri }
            triggerLoadCatalogSources(listOf(uri), isSafGrant = true)
        }
    }

    private fun triggerPickMultipleCatalogListsSaf() {
        val mp = multiPicker
        if (mp != null) {
            scope.launch {
                val uris = runCatching { mp.pickMultiple() }.getOrDefault(emptyList())
                if (uris.isNotEmpty()) {
                    updateUi { sourceInput = uris.first() }
                    triggerLoadCatalogSources(uris, isSafGrant = true)
                }
            }
        } else {
            triggerPickCatalogListSaf()
        }
    }

    private fun cancelActiveImport() {
        importCancelledFlag.set(true)
        importJob?.cancel()
    }

    private fun triggerLoadCatalogSources(rawLocations: List<String>, isSafGrant: Boolean) {
        val locations = rawLocations.map { it.trim() }.filter { it.isNotEmpty() }
        if (locations.isEmpty()) return
        synchronized(uiLock) {
            if (importJob?.isActive == true) {
                importCancelledFlag.set(true)
                importJob?.cancel()
            }
            importCancelledFlag.set(false)
            importJob = scope.launch {
                importCatalogSourcesInternal(locations, isSafGrant)
            }
        }
    }

    private suspend fun importCatalogSourcesInternal(locations: List<String>, isSafGrant: Boolean) {
        val limitBytes = synchronized(uiLock) { maxImportBytes }
        val config = CatalogImportConfig(maxFileBytes = limitBytes)
        updateUi {
            downloadsBusy = true
            downloadsStatusMessage = t("dl.importProgressLabel")
            importProgress = CatalogImportProgress(0L, -1L, 0, 0, 0, 0)
        }

        var combinedAccepted = 0
        var combinedRejected = 0
        var combinedDuplicates = 0
        var combinedTotalRead = 0
        var combinedMissingUrl = 0
        var combinedPublicHttp = 0
        var combinedForbidden = 0
        var combinedInvalidHash = 0
        var combinedMalformed = 0
        var combinedBytesRead = 0L
        var combinedDurationMs = 0L
        val combinedDiagnostics = ArrayList<String>(5)
        var lastReport: CatalogImportReport? = null

        try {
            for (location in locations) {
                if (importCancelledFlag.get() || !scope.isActive) {
                    val cancelledReport = CatalogImportReport(
                        originLabel = location.substringAfterLast('/'),
                        cancelled = true,
                        errorCode = CatalogImportErrorCode.CANCELLED,
                    )
                    lastReport = cancelledReport
                    break
                }

                // Checa URL pública HTTP antes de tentar abrir conexão
                val isHttp = location.startsWith("http://", true) || location.startsWith("https://", true)
                if (isHttp) {
                    val eval = AuthorizedContentPolicy.evaluateDownloadUrl(location)
                    if (!eval.allowed) {
                        val errCode = if (eval.reason == UrlRejectReason.PUBLIC_HTTP_REJECTED) {
                            CatalogImportErrorCode.ALL_PUBLIC_HTTP_REJECTED
                        } else {
                            CatalogImportErrorCode.NO_VALID_RECORDS
                        }
                        lastReport = CatalogImportReport(
                            originLabel = AuthorizedContentPolicy.sanitizeUrlForLog(location),
                            errorCode = errCode,
                            publicHttpRejectedCount = if (eval.reason == UrlRejectReason.PUBLIC_HTTP_REJECTED) 1 else 0,
                            errorDetail = eval.suggestedHttpsUrl,
                            sampleDiagnostics = listOf("url:${eval.reason?.name?.lowercase(Locale.ROOT)}"),
                        )
                        if (eval.reason == UrlRejectReason.PUBLIC_HTTP_REJECTED) {
                            val check = queueEngine.checkHttpsAvailability(location)
                            updateUi { lastHttpsCheck = check }
                        }
                        continue
                    }
                }

                val report = importSingleSourceStreaming(location, isSafGrant, config)
                lastReport = report
                combinedTotalRead += report.totalRead
                combinedAccepted += report.accepted
                combinedRejected += report.rejected
                combinedDuplicates += report.duplicates
                combinedMissingUrl += report.missingOrInvalidUrlRejected
                combinedPublicHttp += report.publicHttpRejectedCount
                combinedForbidden += report.forbiddenLicenseRejected
                combinedInvalidHash += report.invalidHashRejected
                combinedMalformed += report.malformedRowRejected
                combinedBytesRead += report.bytesRead
                combinedDurationMs += report.durationMs
                for (diag in report.sampleDiagnostics) {
                    if (combinedDiagnostics.size < 5) combinedDiagnostics += diag
                }
            }

            val finalReport = if (locations.size > 1 && lastReport != null && !lastReport.cancelled) {
                CatalogImportReport(
                    originLabel = locations.size.toString(),
                    format = lastReport.format,
                    totalRead = combinedTotalRead,
                    accepted = combinedAccepted,
                    rejected = combinedRejected,
                    duplicates = combinedDuplicates,
                    missingOrInvalidUrlRejected = combinedMissingUrl,
                    publicHttpRejectedCount = combinedPublicHttp,
                    forbiddenLicenseRejected = combinedForbidden,
                    invalidHashRejected = combinedInvalidHash,
                    malformedRowRejected = combinedMalformed,
                    bytesRead = combinedBytesRead,
                    durationMs = combinedDurationMs,
                    errorCode = if (combinedAccepted > 0) CatalogImportErrorCode.NONE else lastReport.errorCode,
                    errorDetail = lastReport.errorDetail,
                    sampleDiagnostics = combinedDiagnostics,
                )
            } else {
                lastReport
            }

            updateUi {
                downloadsBusy = false
                downloadsStatusMessage = null
                importProgress = null
                lastImportReport = finalReport
                pageIndex = 0
                refreshCatalogPageLocked()
                if (focusedCatalogId == null || focusedCatalogItem == null) {
                    focusedCatalogId = currentPage.items.firstOrNull()?.id
                    focusedCatalogItem = currentPage.items.firstOrNull()
                }
                applyImportBannerAndLogLocked(finalReport, limitBytes)
            }
        } catch (e: CancellationException) {
            updateUi {
                downloadsBusy = false
                downloadsStatusMessage = null
                importProgress = null
                val cancelled = CatalogImportReport(
                    originLabel = locations.firstOrNull().orEmpty().substringAfterLast('/'),
                    cancelled = true,
                    errorCode = CatalogImportErrorCode.CANCELLED,
                )
                lastImportReport = cancelled
                downloadsBanner = UiBanner(t("msg.importCancelled"), "", UiSeverity.WARNING)
                appendLogLocked(UiSeverity.WARNING, t("msg.importCancelled"))
            }
            if (disposed.get()) throw e
        } finally {
            synchronized(uiLock) {
                importJob = null
            }
        }
    }

    private suspend fun importSingleSourceStreaming(
        location: String,
        isSafGrant: Boolean,
        config: CatalogImportConfig,
    ): CatalogImportReport {
        val sourceId = sourceIdForLocation(location)
        val originLabel = resolveSourceLabel(location)
        val sourceRecord = CatalogSourceRecord(
            id = sourceId,
            label = originLabel.take(64),
            location = location,
            updatedAtMillis = clock(),
        )
        val isHttp = location.startsWith("https://", true) || location.startsWith("http://", true)

        return try {
            if (isHttp) {
                HttpRetryExecutor.execute(maxAttempts = 3, retryDelayMs = retryDelayMs) {
                    httpClient.stream(
                        url = location,
                        headers = mapOf("Accept" to "application/json, text/csv, text/tab-separated-values, text/plain"),
                        allowHttpsPromotion = false,
                    ) { status, headers, body ->
                        if (status in HttpRetryExecutor.RETRYABLE_HTTP_STATUSES) {
                            throw RetryableHttpStatusException(status)
                        }
                        if (status !in 200..299) {
                            throw IOException("HTTP $status")
                        }
                        val totalHint = headers["content-length"]?.trim()?.toLongOrNull() ?: -1L
                        streamIntoRepository(body, sourceRecord, totalHint, config)
                    }
                }
            } else {
                val totalHint = resolveSizeHint(location)
                openLocalOrSafStream(location, isSafGrant).use { stream ->
                    streamIntoRepository(stream, sourceRecord, totalHint, config)
                }
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: SecurityException) {
            val code = if (e.message?.contains("REDIRECT", true) == true ||
                e.message?.contains("SSRF", true) == true
            ) {
                CatalogImportErrorCode.REDIRECT_BLOCKED
            } else {
                CatalogImportErrorCode.PERMISSION_DENIED
            }
            CatalogImportReport(
                originLabel = originLabel,
                sourceId = sourceId,
                errorCode = code,
                errorDetail = e.message,
                sampleDiagnostics = listOf(e.message?.take(120) ?: code.name),
            )
        } catch (e: Exception) {
            CatalogImportReport(
                originLabel = originLabel,
                sourceId = sourceId,
                errorCode = CatalogImportErrorCode.CONNECTION_ERROR,
                errorDetail = e.message,
                sampleDiagnostics = listOf(AuthorizedContentPolicy.sanitizeUrlForLog(location)),
            )
        }
    }

    private fun streamIntoRepository(
        input: InputStream,
        source: CatalogSourceRecord,
        totalBytesHint: Long,
        config: CatalogImportConfig,
    ): CatalogImportReport {
        val session = catalogRepo.openImportSession(source, replaceSource = true)
        var committed = false
        return try {
            val report = StreamingCatalogParser.parseStream(
                input = input,
                originLabel = source.label,
                sourceId = source.id,
                totalBytesHint = totalBytesHint,
                config = config,
                isCancelled = { importCancelledFlag.get() || disposed.get() },
                onProgress = { prog ->
                    updateUi { importProgress = prog }
                },
                onBatch = { batch ->
                    session.addBatch(batch)
                },
            )
            if (!report.cancelled &&
                report.errorCode == CatalogImportErrorCode.NONE &&
                session.acceptedCount > 0
            ) {
                session.commit(report.format, clock())
                committed = true
                report.copy(
                    accepted = session.acceptedCount,
                    duplicates = session.duplicateCount,
                )
            } else {
                session.rollback()
                report.copy(
                    accepted = 0,
                    duplicates = session.duplicateCount,
                )
            }
        } catch (e: Throwable) {
            if (!committed) session.rollback()
            throw e
        } finally {
            if (!committed) session.close()
        }
    }

    private fun openLocalOrSafStream(location: String, isSafGrant: Boolean): InputStream {
        if (location.startsWith("content://")) {
            val docs = v2?.documents ?: throw SecurityException("READ_PERMISSION_DENIED")
            // Sempre stream via DocumentsProvider para evitar limite de 4 MiB de readText
            return docs.open(location)
        }
        val localFile = resolveLocalReadableFile(location)
        if (isInsideWorkspace(localFile)) {
            if (!localFile.isFile) throw IOException("File not found")
            return FileInputStream(localFile)
        }
        multiPicker?.let { return it.openLocalFileStream(localFile.path) }
        if (localFile.isFile && localFile.canRead()) {
            return FileInputStream(localFile)
        }
        throw SecurityException("READ_PERMISSION_DENIED")
    }

    private fun resolveSizeHint(location: String): Long {
        multiPicker?.let { mp ->
            val sz = runCatching { mp.querySize(location) }.getOrDefault(-1L)
            if (sz > 0L) return sz
        }
        if (!location.startsWith("content://")) {
            return runCatching {
                val f = resolveLocalReadableFile(location)
                if (f.isFile) f.length() else -1L
            }.getOrDefault(-1L)
        }
        return -1L
    }

    private fun applyImportBannerAndLogLocked(report: CatalogImportReport?, limitBytes: Long) {
        if (report == null) return
        if (report.cancelled || report.errorCode == CatalogImportErrorCode.CANCELLED) {
            downloadsBanner = UiBanner(t("msg.importCancelled"), "", UiSeverity.WARNING)
            appendLogLocked(UiSeverity.WARNING, t("msg.importCancelled"))
            return
        }
        when (report.errorCode) {
            CatalogImportErrorCode.NONE -> {
                val summary = "${report.originLabel} · ${report.accepted}"
                val severity = if (report.rejected > 0 || report.duplicates > 0) UiSeverity.WARNING else UiSeverity.SUCCESS
                val body = if (report.rejected > 0) {
                    "$summary · ${t("dl.rejectedItemsWarn")} (${report.rejected})"
                } else {
                    summary
                }
                downloadsBanner = UiBanner(t("msg.sourceLoaded"), body, severity)
                appendLogLocked(severity, "${t("msg.sourceLoaded")} (${report.accepted}, ${report.rejected} rej, ${report.duplicates} dup)")
            }
            CatalogImportErrorCode.FILE_TOO_LARGE -> {
                val msg = tf("msg.err.FILE_TOO_LARGE", DownloadsFormatters.formatBytes(limitBytes))
                downloadsBanner = UiBanner(msg, t("dl.report.savedNote"), UiSeverity.ERROR)
                appendLogLocked(UiSeverity.ERROR, msg)
            }
            CatalogImportErrorCode.ALL_PUBLIC_HTTP_REJECTED -> {
                val body = report.errorDetail?.let { "${t("dl.httpsSuggested")} $it" }.orEmpty()
                downloadsBanner = UiBanner(t("msg.err.ALL_PUBLIC_HTTP_REJECTED"), body, UiSeverity.ERROR)
                appendLogLocked(UiSeverity.ERROR, t("msg.err.ALL_PUBLIC_HTTP_REJECTED"))
            }
            else -> {
                val key = "msg.err.${report.errorCode.name}"
                val msg = if (host.strings.has(key)) t(key) else t("msg.sourceInvalid")
                downloadsBanner = UiBanner(msg, t("dl.report.savedNote"), UiSeverity.ERROR)
                appendLogLocked(UiSeverity.ERROR, msg)
            }
        }
    }

    private fun triggerCheckSourceHttps(rawUrl: String) {
        val url = rawUrl.trim()
        if (url.isEmpty()) return
        scope.launch {
            updateUi {
                downloadsBusy = true
                downloadsStatusMessage = t("dl.checkHttps")
            }
            val result = queueEngine.checkHttpsAvailability(url)
            updateUi {
                downloadsBusy = false
                downloadsStatusMessage = null
                lastHttpsCheck = result
                val msg = if (result.available) {
                    "${t("dl.httpsAvailable")} (HTTP ${result.httpStatus ?: 200})"
                } else if (result.redirectBlockedReason != null) {
                    t("msg.err.REDIRECT_BLOCKED")
                } else {
                    t("dl.httpsUnavailable")
                }
                val sev = if (result.available) UiSeverity.SUCCESS else UiSeverity.WARNING
                downloadsBanner = UiBanner(msg, result.testedUrl, sev)
                appendLogLocked(sev, msg)
            }
        }
    }

    private fun triggerCheckAvailability() {
        val targets = synchronized(uiLock) {
            if (selectedCatalogIds.isNotEmpty()) {
                catalogRepo.getItemsByIds(selectedCatalogIds.take(10))
            } else {
                listOfNotNull(focusedCatalogItem)
            }
        }
        if (targets.isEmpty()) return
        scope.launch {
            updateUi {
                downloadsBusy = true
                downloadsStatusMessage = t("dl.checkAvailability")
            }
            var okCount = 0
            var failCount = 0
            var blockedCount = 0
            for (item in targets) {
                val res = queueEngine.probePackageAvailability(item)
                if (res.available) {
                    okCount++
                    catalogRepo.updateItemAvailability(item.id, res.sizeBytes, res.resumeCapability)
                } else if (res.redirectBlockedReason != null) {
                    blockedCount++
                } else {
                    failCount++
                }
                val statusLabel = when {
                    res.available -> "${t("dl.availabilityOk")} (HTTP ${res.httpStatus ?: 200})"
                    res.redirectBlockedReason != null -> "${t("dl.availabilityBlocked")} (${res.redirectBlockedReason.name})"
                    res.httpStatus != null -> "${t("dl.availabilityMissing")} (HTTP ${res.httpStatus})"
                    else -> t("dl.availabilityMissing")
                }
                updateUi {
                    appendLogLocked(
                        if (res.available) UiSeverity.SUCCESS else UiSeverity.WARNING,
                        "${item.title}: $statusLabel",
                    )
                }
            }
            updateUi {
                downloadsBusy = false
                downloadsStatusMessage = null
                refreshCatalogPageLocked()
                focusedCatalogId?.let { id -> focusedCatalogItem = catalogRepo.getItemById(id) }
                val summary = "${t("dl.availabilityOk")}: $okCount · ${t("dl.availabilityMissing")}: $failCount" +
                    if (blockedCount > 0) " · ${t("dl.availabilityBlocked")}: $blockedCount" else ""
                downloadsBanner = UiBanner(
                    title = t("dl.checkAvailability"),
                    body = summary,
                    severity = if (blockedCount > 0 || (okCount == 0 && failCount > 0)) UiSeverity.WARNING else UiSeverity.SUCCESS,
                )
            }
        }
    }

    private fun saveCurrentSource() {
        val raw = synchronized(uiLock) { sourceInput.trim() }
        if (raw.isEmpty()) return
        val isHttp = raw.startsWith("https://", ignoreCase = true) || raw.startsWith("http://", ignoreCase = true)
        if (isHttp) {
            val eval = AuthorizedContentPolicy.evaluateDownloadUrl(raw)
            if (!eval.allowed) {
                val msg = if (eval.reason == UrlRejectReason.PUBLIC_HTTP_REJECTED) {
                    t("dl.directPublicHttp")
                } else {
                    t("dl.directInvalidUrl")
                }
                updateUi {
                    downloadsBanner = UiBanner(msg, t("dl.policyNotice"), UiSeverity.ERROR)
                }
                return
            }
        }
        val label = resolveSourceLabel(raw)
        updateUi {
            val existing = savedSources.firstOrNull { it.location == raw }
            if (existing != null) {
                selectedSavedSourceId = existing.id
            } else {
                val entry = SavedCatalogSource(id = UUID.randomUUID().toString(), label = label.take(48), location = raw)
                savedSources = (savedSources + entry).takeLast(16)
                selectedSavedSourceId = entry.id
                persistence.saveSources(savedSources)
            }
            appendLogLocked(UiSeverity.SUCCESS, t("msg.sourceSaved"))
        }
    }

    private fun removeSelectedSavedSource() {
        val target = synchronized(uiLock) {
            savedSources.firstOrNull { it.id == selectedSavedSourceId }
        } ?: return
        catalogRepo.removeSource(sourceIdForLocation(target.location))
        updateUi {
            val updated = savedSources.filterNot { it.id == target.id }
            savedSources = updated
            selectedSavedSourceId = updated.firstOrNull()?.id.orEmpty()
            persistence.saveSources(updated)
            if (sourceFilterId == sourceIdForLocation(target.location)) sourceFilterId = null
            refreshCatalogPageLocked()
            appendLogLocked(UiSeverity.INFO, t("msg.sourceRemoved"))
        }
    }

    private fun triggerProbeDirectLink() {
        val url = synchronized(uiLock) { directUrlInput.trim() }
        val eval = AuthorizedContentPolicy.evaluateDownloadUrl(url)
        if (!eval.allowed) {
            updateUi {
                directUrlError = if (eval.reason == UrlRejectReason.PUBLIC_HTTP_REJECTED) {
                    t("dl.directPublicHttp")
                } else {
                    t("dl.directInvalidUrl")
                }
            }
            return
        }
        scope.launch {
            updateUi {
                downloadsBusy = true
                downloadsStatusMessage = t("dl.probeDirect")
                directUrlError = null
            }
            try {
                val probed = queueEngine.probeDirectLink(url)
                updateUi {
                    downloadsBusy = false
                    downloadsStatusMessage = null
                    directProbeResult = probed
                    appendLogLocked(UiSeverity.SUCCESS, "${t("dl.probeOk")} (${probed.resolvedFileName})")
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: SecurityException) {
                updateUi {
                    downloadsBusy = false
                    downloadsStatusMessage = null
                    directProbeResult = null
                    downloadsBanner = UiBanner(t("msg.err.REDIRECT_BLOCKED"), AuthorizedContentPolicy.sanitizeUrlForLog(url), UiSeverity.ERROR)
                    appendLogLocked(UiSeverity.ERROR, t("msg.err.REDIRECT_BLOCKED"))
                }
            } catch (_: Exception) {
                updateUi {
                    downloadsBusy = false
                    downloadsStatusMessage = null
                    directProbeResult = null
                    downloadsBanner = UiBanner(t("dl.probeErr"), AuthorizedContentPolicy.sanitizeUrlForLog(url), UiSeverity.WARNING)
                    appendLogLocked(UiSeverity.WARNING, t("dl.probeErr"))
                }
            }
        }
    }

    private fun enqueueDirectLinkFromInputs() {
        val (url, title, hash, probed) = synchronized(uiLock) {
            Quadruple(directUrlInput.trim(), directTitleInput.trim(), directHashInput.trim(), directProbeResult)
        }
        val eval = AuthorizedContentPolicy.evaluateDownloadUrl(url)
        if (!eval.allowed) {
            updateUi {
                directUrlError = if (eval.reason == UrlRejectReason.PUBLIC_HTTP_REJECTED) {
                    t("dl.directPublicHttp")
                } else {
                    t("dl.directInvalidUrl")
                }
            }
            return
        }
        if (!AuthorizedContentPolicy.isValidOptionalHashInput(hash)) {
            updateUi { directHashError = t("dl.directInvalidHash") }
            return
        }
        val outcome = queueEngine.enqueueDirectLink(
            rawUrl = url,
            optionalTitle = title,
            optionalHash = hash,
            probed = probed,
        )
        handleEnqueueFeedback(listOf(outcome), pageIdx = 0)
    }

    private fun enqueueSelectedCatalogItems() {
        val toEnqueue = synchronized(uiLock) {
            catalogRepo.getItemsByIds(selectedCatalogIds)
        }
        if (toEnqueue.isEmpty()) return
        val outcomes = toEnqueue.map(queueEngine::enqueueCatalogItem)
        handleEnqueueFeedback(outcomes, pageIdx = 0)
    }

    private fun enqueueFocusedCatalogItem() {
        val item = synchronized(uiLock) { focusedCatalogItem } ?: return
        val outcome = queueEngine.enqueueCatalogItem(item)
        handleEnqueueFeedback(listOf(outcome), pageIdx = 0)
    }

    // ------------------------------------------------------------------
    // Exportação de Diagnóstico (sanitizado, sem tokens/credenciais)
    // ------------------------------------------------------------------

    private fun triggerExportDiagnosticLogs() {
        scope.launch {
            val content = synchronized(uiLock) { buildDiagnosticLogTextLocked() }
            val fileName = "downloads-diagnostic-${clock()}.txt"
            try {
                val docs = v2?.documents
                if (docs != null) {
                    val parentUri = docs.pick(directory = true)
                    if (parentUri != null) {
                        val existing = runCatching { docs.list(parentUri).mapTo(HashSet()) { it.name } }.getOrDefault(emptySet())
                        val safeName = chooseUniqueSafName(fileName, existing)
                        val targetUri = docs.create(parentUri, safeName, directory = false)
                        docs.writeNew(targetUri).use { out ->
                            out.write(content.toByteArray(StandardCharsets.UTF_8))
                            out.flush()
                        }
                        updateUi { appendLogLocked(UiSeverity.SUCCESS, "${t("msg.logExportOk")} ($safeName)") }
                        return@launch
                    }
                }
                // Fallback local dentro do workspace
                val diagDir = File(workspace.rootDir, "diagnostics").apply { mkdirs() }
                val targetFile = File(diagDir, fileName)
                FileOutputStream(targetFile, false).use { out ->
                    out.write(content.toByteArray(StandardCharsets.UTF_8))
                    out.flush()
                }
                updateUi { appendLogLocked(UiSeverity.SUCCESS, "${t("msg.logExportOk")} (${targetFile.name})") }
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
                updateUi { appendLogLocked(UiSeverity.ERROR, t("msg.logExportErr")) }
            }
        }
    }

    private fun buildDiagnosticLogTextLocked(): String = buildString {
        appendLine("=== Downloads & Updates Diagnostic Report ===")
        appendLine("timestamp=${clock()}")
        appendLine("total_catalog=${currentPage.totalCatalog}")
        appendLine("sources_count=${importedSources.size}")
        appendLine("max_import_bytes=$maxImportBytes")
        appendLine()
        appendLine("--- Sources ---")
        for (src in importedSources) {
            val sanitizedLoc = if (src.location.startsWith("http", true)) {
                AuthorizedContentPolicy.sanitizeUrlForLog(src.location)
            } else {
                src.label
            }
            appendLine("${src.id} | ${src.format.name} | items=${src.itemCount} | $sanitizedLoc")
        }
        lastImportReport?.let { r ->
            appendLine()
            appendLine("--- Last Import Report ---")
            appendLine("origin=${r.originLabel}")
            appendLine("format=${r.format.name}")
            appendLine("error_code=${r.errorCode.name}")
            appendLine("total_read=${r.totalRead} accepted=${r.accepted} rejected=${r.rejected} duplicates=${r.duplicates}")
            appendLine("missing_url=${r.missingOrInvalidUrlRejected} public_http=${r.publicHttpRejectedCount} forbidden_license=${r.forbiddenLicenseRejected} invalid_hash=${r.invalidHashRejected} malformed=${r.malformedRowRejected}")
            appendLine("bytes_read=${r.bytesRead} duration_ms=${r.durationMs}")
            for (d in r.sampleDiagnostics) {
                appendLine("diag: $d")
            }
        }
        appendLine()
        appendLine("--- Recent Logs ---")
        for (line in logs) {
            appendLine("[${line.timestamp}] [${line.level.name}] ${line.message}")
        }
    }

    // ------------------------------------------------------------------
    // Fluxos assíncronos — Leitura SFO/PKG e Atualizações de jogos
    // ------------------------------------------------------------------

    private fun triggerPickSfoOrPkgSaf() {
        val docs = v2?.documents ?: return
        scope.launch {
            val uri = runCatching { docs.pick(directory = false) }.getOrNull() ?: return@launch
            updateUi { localSourcePathInput = uri }
            readLocalMetadataInternal(uri, isSafGrant = true)
        }
    }

    private fun triggerReadLocalMetadata(rawPathOrUri: String, isSafGrant: Boolean) {
        val target = rawPathOrUri.trim()
        if (target.isEmpty()) return
        scope.launch {
            readLocalMetadataInternal(target, isSafGrant = isSafGrant)
        }
    }

    private suspend fun readLocalMetadataInternal(location: String, isSafGrant: Boolean) {
        updateUi {
            updatesBusy = true
            updatesStatusMessage = t("up.readLocalFile")
        }
        try {
            val meta = when {
                location.startsWith("content://") && v2 != null -> {
                    val label = runCatching { host.storage.resolveDisplayName(location) }
                        .getOrDefault(location.substringAfterLast('/'))
                    v2.documents.open(location).buffered().use { stream ->
                        LocalPackageMetadataReader.readFromStream(stream, label)
                    }
                }
                location.startsWith("content://") -> {
                    val label = runCatching { host.storage.resolveDisplayName(location) }
                        .getOrDefault("PARAM.SFO")
                    val bytes = host.storage.readBytes(location, 2 * 1024 * 1024)
                    bytes.inputStream().use { stream ->
                        LocalPackageMetadataReader.readFromStream(stream, label)
                    }
                }
                else -> {
                    val file = resolveLocalReadableFile(location)
                    if (isInsideWorkspace(file)) {
                        LocalPackageMetadataReader.readFromFile(file)
                    } else {
                        host.storage.resolveDisplayName(file.path)
                        if (file.isFile && file.canRead()) {
                            LocalPackageMetadataReader.readFromFile(file)
                        } else {
                            val bytes = host.storage.readBytes(file.path, 2 * 1024 * 1024)
                            bytes.inputStream().use { LocalPackageMetadataReader.readFromStream(it, file.name) }
                        }
                    }
                }
            }
            updateUi {
                updatesBusy = false
                updatesStatusMessage = null
                localMetadata = meta
                titleIdInput = meta.titleId
                host.preferences.putString(PREF_LAST_TITLE_ID, meta.titleId)
                meta.localVersion?.let { ver ->
                    localVersionInput = ver
                    host.preferences.putString(PREF_LAST_LOCAL_VER, ver)
                }
                appendLogLocked(UiSeverity.SUCCESS, "${t("msg.localReadOk")} (${meta.titleId})")
            }
            checkUpdatesInternal()
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {
            updateUi {
                updatesBusy = false
                updatesStatusMessage = null
                appendLogLocked(UiSeverity.ERROR, t("msg.localReadErr"))
            }
        }
    }

    private fun triggerCheckUpdates() {
        scope.launch {
            checkUpdatesInternal()
        }
    }

    private suspend fun checkUpdatesInternal() {
        val (idRaw, localVerRaw, detectedTitle) = synchronized(uiLock) {
            Triple(titleIdInput, localVersionInput, localMetadata?.title)
        }
        updateUi {
            updatesBusy = true
            updatesStatusMessage = t("up.checkUpdates")
        }
        try {
            val summary = gameUpdateService.checkTitleUpdates(
                rawTitleIdOrContentId = idRaw,
                rawLocalVersion = localVerRaw,
                fallbackDetectedTitle = detectedTitle,
            )
            updateUi {
                updatesBusy = false
                updatesStatusMessage = null
                updateSummary = summary
                selectedUpdateKeys = summary.pendingPackages.mapTo(LinkedHashSet()) { updateTreeItemPath(it) }
                val logLevel = when (summary.state) {
                    UpdateCheckState.AVAILABLE -> UiSeverity.SUCCESS
                    UpdateCheckState.UP_TO_DATE -> UiSeverity.INFO
                    UpdateCheckState.UNKNOWN_TITLE -> UiSeverity.WARNING
                    else -> UiSeverity.ERROR
                }
                val titleMsg = bannerForUpdateState(summary.state)?.title ?: t("up.checkUpdates")
                appendLogLocked(logLevel, "${summary.normalizedTitleId.ifEmpty { idRaw }} · $titleMsg")
            }
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {
            updateUi {
                updatesBusy = false
                updatesStatusMessage = null
                updateSummary = UpdateAuditSummary(
                    state = UpdateCheckState.SOURCE_UNAVAILABLE,
                    queriedId = idRaw,
                )
                appendLogLocked(UiSeverity.ERROR, t("up.state.unavailableTitle"))
            }
        }
    }

    private fun enqueuePlannedUpdates(packages: List<PlannedUpdatePackage>) {
        if (packages.isEmpty()) return
        val (titleId, detectedTitle) = synchronized(uiLock) {
            updateSummary.normalizedTitleId to updateSummary.detectedTitle
        }
        if (titleId.isBlank()) return
        val ordered = packages.sortedWith { a, b -> VersionComparator.compare(a.pkg.version, b.pkg.version) }
        val outcomes = ordered.map { planned ->
            queueEngine.enqueueUpdatePackage(
                titleId = titleId,
                detectedTitle = detectedTitle,
                pkg = planned.pkg,
            )
        }
        handleEnqueueFeedback(outcomes, pageIdx = 1)
    }

    // ------------------------------------------------------------------
    // Ações da Fila de Transferências e Worker em Primeiro Plano
    // ------------------------------------------------------------------

    private fun handleQueueAction(subAction: String) {
        when {
            subAction == "startAll" -> {
                if (queueEngine.prepareStartAll()) ensureQueueWorkerRunning()
            }
            subAction == "pauseAll" -> queueEngine.requestPauseAll()
            subAction == "clearDone" -> queueEngine.clearCompletedAndCancelled()
            subAction.startsWith("pause.") -> queueEngine.requestPause(subAction.removePrefix("pause."))
            subAction.startsWith("resume.") -> {
                val id = subAction.removePrefix("resume.")
                if (queueEngine.prepareResumeOrRetry(id, resetProgress = false)) ensureQueueWorkerRunning()
            }
            subAction.startsWith("retry.") -> {
                val id = subAction.removePrefix("retry.")
                if (queueEngine.prepareResumeOrRetry(id, resetProgress = false)) ensureQueueWorkerRunning()
            }
            subAction.startsWith("cancel.") -> queueEngine.requestCancel(subAction.removePrefix("cancel."))
            subAction.startsWith("remove.") -> queueEngine.removeItem(subAction.removePrefix("remove."))
            subAction.startsWith("confirmOverwrite.") -> {
                val id = subAction.removePrefix("confirmOverwrite.")
                scope.launch {
                    val ok = queueEngine.confirmOverwriteWithVerifiedBackup(id)
                    updateUi {
                        if (ok) {
                            appendLogLocked(UiSeverity.SUCCESS, t("q.confirmOverwrite"))
                        } else {
                            appendLogLocked(UiSeverity.ERROR, t("q.err.BACKUP_OR_WRITE_FAILED"))
                        }
                    }
                }
            }
            subAction.startsWith("keepBoth.") -> {
                val id = subAction.removePrefix("keepBoth.")
                scope.launch {
                    val ok = queueEngine.keepBothWithoutOverwrite(id)
                    updateUi {
                        appendLogLocked(
                            if (ok) UiSeverity.SUCCESS else UiSeverity.ERROR,
                            if (ok) t("q.keepBoth") else t("q.err.BACKUP_OR_WRITE_FAILED"),
                        )
                    }
                }
            }
            subAction.startsWith("reverify.") -> {
                val id = subAction.removePrefix("reverify.")
                scope.launch {
                    val ok = queueEngine.reverifyCompleted(id)
                    updateUi {
                        appendLogLocked(
                            if (ok) UiSeverity.SUCCESS else UiSeverity.ERROR,
                            t(if (ok) "msg.reverifyOk" else "msg.reverifyErr"),
                        )
                    }
                }
            }
            subAction.startsWith("openStudio.") -> openItemInPkgStudio(subAction.removePrefix("openStudio."))
            subAction.startsWith("exportSaf.") -> exportCompletedItemToSaf(subAction.removePrefix("exportSaf."))
        }
    }

    private fun handleEnqueueFeedback(outcomes: List<EnqueueOutcome>, pageIdx: Int) {
        val addedCount = outcomes.count { it is EnqueueOutcome.Added }
        val duplicateCount = outcomes.count { it is EnqueueOutcome.Duplicate }
        val unauthorizedCount = outcomes.count { it is EnqueueOutcome.Unauthorized }
        updateUi {
            when {
                addedCount > 0 -> {
                    val msg = "${t("msg.enqueued")} ($addedCount)"
                    appendLogLocked(UiSeverity.SUCCESS, msg)
                    if (pageIdx == 0 && duplicateCount > 0) {
                        downloadsBanner = UiBanner(msg, t("q.duplicateNotice"), UiSeverity.INFO)
                    }
                }
                duplicateCount > 0 -> {
                    appendLogLocked(UiSeverity.WARNING, t("q.duplicateNotice"))
                    if (pageIdx == 0) {
                        downloadsBanner = UiBanner(t("q.duplicateNotice"), "", UiSeverity.WARNING)
                    }
                }
                unauthorizedCount > 0 -> {
                    appendLogLocked(UiSeverity.ERROR, t("q.err.UNAUTHORIZED_CONTENT"))
                    if (pageIdx == 0) {
                        downloadsBanner = UiBanner(t("q.err.UNAUTHORIZED_CONTENT"), t("dl.policyNotice"), UiSeverity.ERROR)
                    }
                }
            }
        }
        if (addedCount > 0) {
            ensureQueueWorkerRunning()
        }
    }

    private fun ensureQueueWorkerRunning() {
        synchronized(uiLock) {
            if (queueWorkerJob?.isActive == true || disposed.get()) return
            queueWorkerJob = scope.launch {
                while (isActive && !disposed.get()) {
                    val next = queueEngine.nextQueuedItemOrNull() ?: break
                    try {
                        host.tasks.runProgressTask(t("module.name"), next.title) { onProgress ->
                            onProgress(next.progressFraction, next.title)
                            queueEngine.processSingleItem(next.id, onProgress)
                        }
                    } catch (e: CancellationException) {
                        if (!isActive || disposed.get()) throw e
                    } catch (_: Exception) {
                        // A falha específica do item já é persistida pelo DownloadQueueEngine
                    }
                }
            }
        }
    }

    private fun openItemInPkgStudio(itemId: String) {
        val item = queueEngine.snapshot().firstOrNull { it.id == itemId } ?: return
        val savedPath = item.savedPath
        val services = v2
        if (services == null || savedPath.isNullOrBlank() || item.status != TransferStatus.COMPLETED) {
            updateUi { appendLogLocked(UiSeverity.WARNING, t("msg.openStudioErr")) }
            return
        }
        val file = File(savedPath)
        if (!file.isFile || !file.extension.equals("pkg", ignoreCase = true)) {
            updateUi { appendLogLocked(UiSeverity.WARNING, t("msg.openStudioErr")) }
            return
        }
        try {
            services.openPackage(file.canonicalPath)
            updateUi { appendLogLocked(UiSeverity.SUCCESS, "${t("msg.openedStudio")} (${file.name})") }
        } catch (_: Exception) {
            updateUi { appendLogLocked(UiSeverity.ERROR, t("msg.openStudioErr")) }
        }
    }

    private fun exportCompletedItemToSaf(itemId: String) {
        val docs = v2?.documents ?: return
        val item = queueEngine.snapshot().firstOrNull { it.id == itemId && it.status == TransferStatus.COMPLETED } ?: return
        val sourceFile = item.savedPath?.let(::File)?.takeIf { it.isFile } ?: return
        scope.launch {
            try {
                val parentUri = docs.pick(directory = true) ?: return@launch
                val existingNames = runCatching { docs.list(parentUri).mapTo(HashSet()) { it.name } }.getOrDefault(emptySet())
                val exportName = chooseUniqueSafName(sourceFile.name, existingNames)
                val targetUri = docs.create(parentUri, exportName, directory = false)
                FileInputStream(sourceFile).use { input ->
                    docs.writeNew(targetUri).use { output ->
                        input.copyTo(output, 64 * 1024)
                        output.flush()
                    }
                }
                updateUi { appendLogLocked(UiSeverity.SUCCESS, "${t("msg.exportedSaf")} ($exportName)") }
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
                updateUi { appendLogLocked(UiSeverity.ERROR, t("msg.exportErr")) }
            }
        }
    }

    private fun chooseUniqueSafName(preferredName: String, existingNames: Set<String>): String {
        val safe = SafeFileNames.sanitize(preferredName)
        if (safe !in existingNames) return safe
        val dot = safe.lastIndexOf('.')
        val stem = if (dot > 0) safe.substring(0, dot) else safe
        val ext = if (dot > 0) safe.substring(dot) else ""
        for (i in 2..999) {
            val candidate = "$stem ($i)$ext"
            if (candidate !in existingNames) return candidate
        }
        return "${stem}_${clock()}$ext"
    }

    // ------------------------------------------------------------------
    // Renderização Declarativa — Página 0 (Downloads) e Página 1 (Atualizações)
    // ------------------------------------------------------------------

    private fun refreshCatalogPageLocked() {
        importedSources = catalogRepo.listSources()
        currentPage = catalogRepo.query(
            CatalogQuery(
                search = searchQuery,
                region = regionFilter,
                type = typeFilter,
                sizeFilter = sizeFilter,
                sourceId = sourceFilterId,
                sort = sortOrder,
                page = pageIndex,
                pageSize = pageSize,
            ),
        )
        pageIndex = currentPage.page
    }

    private fun updateUi(mutation: () -> Unit) {
        synchronized(uiLock) {
            mutation()
            renderBothPagesLocked()
        }
    }

    private fun renderBothPages() {
        synchronized(uiLock) {
            renderBothPagesLocked()
        }
    }

    private fun renderBothPagesLocked() {
        if (disposed.get()) return
        downloadsPageFlow.value = buildDownloadsSpec()
        updatesPageFlow.value = buildUpdatesSpec()
    }

    private fun buildDownloadsSpec(): ModuleScreenSpec {
        val queueItems = queueEngine.snapshot()
        val anyActiveTransfer = queueItems.any { it.status.isActive }
        val page = currentPage
        val focusedItem = focusedCatalogItem
        val prog = importProgress
        val selectedLimitId = when (maxImportBytes) {
            CatalogImportConfig.LIMIT_16_MIB -> "limit.16"
            CatalogImportConfig.LIMIT_128_MIB -> "limit.128"
            else -> "limit.64"
        }

        return ModuleScreenSpec(
            title = t("module.name"),
            subtitle = t("downloads.subtitle"),
            isBusy = downloadsBusy,
            statusMessage = downloadsStatusMessage,
            banner = downloadsBanner,
            primaryActions = listOf(
                UiAction(
                    id = ACTION_DL_PICK_LIST,
                    label = t("dl.pickList"),
                    iconName = "folder_open",
                    enabled = !downloadsBusy && v2 != null,
                ),
                UiAction(
                    id = ACTION_DL_PICK_MULTIPLE,
                    label = t("dl.pickMultiple"),
                    iconName = "archive",
                    enabled = !downloadsBusy && v2 != null,
                ),
            ),
            nodes = buildList {
                // 0. Progresso de importação + botão Cancelar
                if (prog != null) {
                    val frac = if (prog.totalBytes > 0L) {
                        (prog.bytesRead.toDouble() / prog.totalBytes.toDouble()).toFloat().coerceIn(0f, 1f)
                    } else {
                        null
                    }
                    val detail = "${prog.processed} · +${prog.accepted} · -${prog.rejected} · =${prog.duplicates}"
                    add(
                        UiNode.CardGroup(
                            id = "dl.importProgressCard",
                            title = t("dl.importProgressLabel"),
                            children = listOf(
                                UiNode.ProgressRow(
                                    label = t("fmt.${prog.format.name}"),
                                    progress = frac,
                                    detail = detail,
                                ),
                                UiNode.ActionButtonRow(
                                    actions = listOf(
                                        UiAction(
                                            id = ACTION_DL_CANCEL_IMPORT,
                                            label = t("dl.cancelImport"),
                                            iconName = "stop",
                                            destructive = true,
                                        ),
                                    ),
                                ),
                            ),
                        ),
                    )
                }

                // 1. Fontes públicas e listas
                add(
                    UiNode.CardGroup(
                        id = "dl.sourcesCard",
                        title = t("dl.sourcesCardTitle"),
                        children = buildList {
                            add(
                                UiNode.TextFieldRow(
                                    id = "dl.sourceField",
                                    actionId = ACTION_DL_SOURCE_INPUT,
                                    label = t("dl.sourceInputLabel"),
                                    value = sourceInput,
                                    placeholder = t("dl.sourceInputHint"),
                                    enabled = !downloadsBusy,
                                ),
                            )
                            add(
                                UiNode.ChipSelectorRow(
                                    id = "dl.importLimitChips",
                                    actionId = ACTION_DL_SELECT_IMPORT_LIMIT,
                                    label = t("dl.importLimitLabel"),
                                    options = listOf(
                                        UiChipOption("limit.16", t("dl.limitOption.16")),
                                        UiChipOption("limit.64", t("dl.limitOption.64")),
                                        UiChipOption("limit.128", t("dl.limitOption.128")),
                                    ),
                                    selectedIds = setOf(selectedLimitId),
                                ),
                            )
                            add(
                                UiNode.ActionButtonRow(
                                    actions = listOf(
                                        UiAction(
                                            id = ACTION_DL_LOAD_SOURCE,
                                            label = t("dl.loadSource"),
                                            iconName = "download",
                                            enabled = !downloadsBusy && sourceInput.isNotBlank(),
                                        ),
                                        UiAction(
                                            id = ACTION_DL_CHECK_HTTPS,
                                            label = t("dl.checkHttps"),
                                            iconName = "verified",
                                            enabled = !downloadsBusy && sourceInput.trim().startsWith("http", true),
                                            payload = mapOf("style" to "secondary"),
                                        ),
                                        UiAction(
                                            id = ACTION_DL_SAVE_SOURCE,
                                            label = t("dl.saveSource"),
                                            iconName = "save",
                                            enabled = !downloadsBusy && sourceInput.isNotBlank(),
                                            payload = mapOf("style" to "secondary"),
                                        ),
                                        UiAction(
                                            id = ACTION_DL_REFRESH_SOURCES,
                                            label = t("dl.refreshSources"),
                                            iconName = "refresh",
                                            enabled = !downloadsBusy && (sourceInput.isNotBlank() || savedSources.isNotEmpty()),
                                            payload = mapOf("style" to "secondary"),
                                        ),
                                        UiAction(
                                            id = ACTION_DL_CLEAR_CATALOG,
                                            label = t("dl.clearCatalog"),
                                            iconName = "clear",
                                            enabled = page.totalCatalog > 0 || importedSources.isNotEmpty(),
                                            payload = mapOf("style" to "secondary"),
                                        ),
                                    ),
                                ),
                            )
                            lastHttpsCheck?.let { hc ->
                                add(
                                    UiNode.MetricRow(
                                        label = t("dl.checkHttps"),
                                        value = if (hc.available) {
                                            "${t("dl.httpsAvailable")} (${hc.testedUrl})"
                                        } else {
                                            t("dl.httpsUnavailable")
                                        },
                                        iconName = "verified",
                                        severity = if (hc.available) UiSeverity.SUCCESS else UiSeverity.WARNING,
                                    ),
                                )
                            }
                            if (savedSources.isNotEmpty()) {
                                add(
                                    UiNode.ChipSelectorRow(
                                        id = "dl.savedSourcesChips",
                                        actionId = ACTION_DL_SELECT_SAVED_SOURCE,
                                        label = t("dl.savedSourcesLabel"),
                                        options = savedSources.map { UiChipOption(it.id, it.label) },
                                        selectedIds = setOfNotNull(selectedSavedSourceId.takeIf { it.isNotEmpty() }),
                                    ),
                                )
                                add(
                                    UiNode.ActionButtonRow(
                                        actions = listOf(
                                            UiAction(
                                                id = ACTION_DL_SYNC_SELECTED_SOURCE,
                                                label = t("dl.syncSelectedSource"),
                                                iconName = "sync",
                                                enabled = !downloadsBusy && selectedSavedSourceId.isNotEmpty(),
                                                payload = mapOf("style" to "secondary"),
                                            ),
                                            UiAction(
                                                id = ACTION_DL_REMOVE_SAVED_SOURCE,
                                                label = t("dl.removeSavedSource"),
                                                iconName = "delete",
                                                destructive = true,
                                                enabled = !downloadsBusy && selectedSavedSourceId.isNotEmpty(),
                                            ),
                                        ),
                                    ),
                                )
                            }
                            add(UiNode.TextBlock(text = t("dl.policyNotice"), style = "caption"))
                        },
                    ),
                )

                // 2. Relatório detalhado da última importação
                lastImportReport?.let { report ->
                    val checks = buildList {
                        add(
                            AuditCheckItem(
                                id = "imp.fmt",
                                label = t("dl.report.format"),
                                detail = t("fmt.${report.format.name}"),
                                severity = UiSeverity.INFO,
                            ),
                        )
                        add(
                            AuditCheckItem(
                                id = "imp.tot",
                                label = t("dl.report.totalRead"),
                                detail = "${report.totalRead} · ${DownloadsFormatters.formatBytes(report.bytesRead)}",
                                severity = UiSeverity.INFO,
                            ),
                        )
                        add(
                            AuditCheckItem(
                                id = "imp.acc",
                                label = t("dl.report.accepted"),
                                detail = report.accepted.toString(),
                                severity = if (report.accepted > 0) UiSeverity.SUCCESS else UiSeverity.WARNING,
                            ),
                        )
                        add(
                            AuditCheckItem(
                                id = "imp.dup",
                                label = t("dl.report.duplicates"),
                                detail = report.duplicates.toString(),
                                severity = if (report.duplicates > 0) UiSeverity.WARNING else UiSeverity.INFO,
                            ),
                        )
                        if (report.rejected > 0) {
                            add(
                                AuditCheckItem(
                                    id = "imp.rej",
                                    label = t("dl.report.rejected"),
                                    detail = report.rejected.toString(),
                                    severity = UiSeverity.WARNING,
                                ),
                            )
                        }
                        if (report.publicHttpRejectedCount > 0) {
                            add(
                                AuditCheckItem(
                                    id = "imp.http",
                                    label = t("dl.report.publicHttp"),
                                    detail = report.publicHttpRejectedCount.toString(),
                                    severity = UiSeverity.ERROR,
                                ),
                            )
                        }
                        if (report.forbiddenLicenseRejected > 0) {
                            add(
                                AuditCheckItem(
                                    id = "imp.lic",
                                    label = t("dl.report.forbiddenLicense"),
                                    detail = report.forbiddenLicenseRejected.toString(),
                                    severity = UiSeverity.ERROR,
                                ),
                            )
                        }
                        if (report.missingOrInvalidUrlRejected > 0) {
                            add(
                                AuditCheckItem(
                                    id = "imp.url",
                                    label = t("dl.report.missingUrl"),
                                    detail = report.missingOrInvalidUrlRejected.toString(),
                                    severity = UiSeverity.WARNING,
                                ),
                            )
                        }
                        if (report.invalidHashRejected > 0) {
                            add(
                                AuditCheckItem(
                                    id = "imp.hash",
                                    label = t("dl.report.invalidHash"),
                                    detail = report.invalidHashRejected.toString(),
                                    severity = UiSeverity.WARNING,
                                ),
                            )
                        }
                        if (report.malformedRowRejected > 0) {
                            add(
                                AuditCheckItem(
                                    id = "imp.mal",
                                    label = t("dl.report.malformed"),
                                    detail = report.malformedRowRejected.toString(),
                                    severity = UiSeverity.WARNING,
                                ),
                            )
                        }
                        if (report.durationMs > 0L) {
                            add(
                                AuditCheckItem(
                                    id = "imp.dur",
                                    label = t("dl.report.duration"),
                                    detail = "${report.durationMs} ms",
                                    severity = UiSeverity.INFO,
                                ),
                            )
                        }
                        report.sampleDiagnostics.take(5).forEachIndexed { idx, sample ->
                            add(
                                AuditCheckItem(
                                    id = "imp.diag.$idx",
                                    label = "${t("dl.report.diagnostics")} #${idx + 1}",
                                    detail = sample,
                                    severity = UiSeverity.WARNING,
                                ),
                            )
                        }
                    }
                    add(
                        UiNode.AuditDiffViewSlot(
                            id = "dl.importReportSlot",
                            title = t("dl.importReportTitle"),
                            checks = checks,
                        ),
                    )
                }

                // 3. Link direto autorizado
                add(
                    UiNode.CardGroup(
                        id = "dl.directCard",
                        title = t("dl.directCardTitle"),
                        children = buildList {
                            add(
                                UiNode.TextFieldRow(
                                    id = "dl.directUrlField",
                                    actionId = ACTION_DL_DIRECT_URL_INPUT,
                                    label = t("dl.directUrlLabel"),
                                    value = directUrlInput,
                                    placeholder = t("dl.directUrlHint"),
                                    errorText = directUrlError,
                                ),
                            )
                            add(
                                UiNode.TextFieldRow(
                                    id = "dl.directTitleField",
                                    actionId = ACTION_DL_DIRECT_TITLE_INPUT,
                                    label = t("dl.directTitleLabel"),
                                    value = directTitleInput,
                                ),
                            )
                            add(
                                UiNode.TextFieldRow(
                                    id = "dl.directHashField",
                                    actionId = ACTION_DL_DIRECT_HASH_INPUT,
                                    label = t("dl.directHashLabel"),
                                    value = directHashInput,
                                    errorText = directHashError,
                                ),
                            )
                            add(
                                UiNode.ActionButtonRow(
                                    actions = listOf(
                                        UiAction(
                                            id = ACTION_DL_ENQUEUE_DIRECT,
                                            label = t("dl.enqueueDirect"),
                                            iconName = "download",
                                            enabled = directUrlInput.isNotBlank() && directHashError == null,
                                        ),
                                        UiAction(
                                            id = ACTION_DL_PROBE_DIRECT,
                                            label = t("dl.probeDirect"),
                                            iconName = "search",
                                            enabled = !downloadsBusy && directUrlInput.isNotBlank(),
                                            payload = mapOf("style" to "secondary"),
                                        ),
                                    ),
                                ),
                            )
                            directProbeResult?.let { probed ->
                                add(UiNode.SectionHeader(title = t("dl.probeResultTitle")))
                                add(UiNode.MetricRow(t("q.savedPath"), probed.resolvedFileName, iconName = "pkg"))
                                add(
                                    UiNode.MetricRow(
                                        t("meta.size"),
                                        DownloadsFormatters.formatBytes(probed.sizeBytes, t("meta.sizeUnknown")),
                                        iconName = "storage",
                                    ),
                                )
                                add(
                                    UiNode.MetricRow(
                                        t("meta.resumeSupport"),
                                        resumeLabel(probed.resumeCapability),
                                        iconName = "sync",
                                    ),
                                )
                            }
                        },
                    ),
                )

                // 4. Métricas, Catálogo autorizado, filtros, ordenação e paginação
                add(
                    UiNode.SectionHeader(
                        title = t("dl.catalogSection"),
                        subtitle = if (page.totalCatalog > 0) {
                            "${page.totalMatching} / ${page.totalCatalog}"
                        } else {
                            null
                        },
                    ),
                )
                if (page.totalCatalog == 0) {
                    add(
                        UiNode.EmptyState(
                            title = t("dl.emptyTitle"),
                            body = t("dl.emptyBody"),
                            iconName = "download",
                            action = if (v2 != null) {
                                UiAction(id = ACTION_DL_PICK_LIST, label = t("dl.pickList"), iconName = "folder_open")
                            } else {
                                null
                            },
                        ),
                    )
                } else {
                    add(
                        UiNode.CardGroup(
                            id = "dl.metricsCard",
                            title = t("dl.metricsTitle"),
                            children = listOf(
                                UiNode.MetricRow(t("dl.metricTotalCatalog"), page.totalCatalog.toString(), iconName = "storage"),
                                UiNode.MetricRow(t("dl.metricFiltered"), page.totalMatching.toString(), iconName = "search"),
                                UiNode.MetricRow(t("dl.metricSources"), importedSources.size.toString(), iconName = "archive"),
                            ),
                        ),
                    )
                    add(
                        UiNode.TextFieldRow(
                            id = "dl.searchField",
                            actionId = ACTION_DL_SEARCH_INPUT,
                            label = t("dl.searchLabel"),
                            value = searchQuery,
                        ),
                    )
                    add(
                        UiNode.ChipSelectorRow(
                            id = "dl.typeChips",
                            actionId = ACTION_DL_TYPE_FILTER,
                            label = t("dl.typeFilterLabel"),
                            options = CatalogContentType.entries.map { UiChipOption("type.${it.name}", t("type.${it.name}")) },
                            selectedIds = setOf("type.${typeFilter.name}"),
                        ),
                    )
                    add(
                        UiNode.ChipSelectorRow(
                            id = "dl.regionChips",
                            actionId = ACTION_DL_REGION_FILTER,
                            label = t("dl.regionFilterLabel"),
                            options = CatalogRegion.entries.map { UiChipOption("region.${it.name}", t("region.${it.name}")) },
                            selectedIds = setOf("region.${regionFilter.name}"),
                        ),
                    )
                    add(
                        UiNode.ChipSelectorRow(
                            id = "dl.sizeChips",
                            actionId = ACTION_DL_SIZE_FILTER,
                            label = t("dl.sizeFilterLabel"),
                            options = CatalogSizeFilter.entries.map { UiChipOption("size.${it.name}", t("size.${it.name}")) },
                            selectedIds = setOf("size.${sizeFilter.name}"),
                        ),
                    )
                    if (importedSources.size > 1) {
                        add(
                            UiNode.ChipSelectorRow(
                                id = "dl.sourceFilterChips",
                                actionId = ACTION_DL_SOURCE_FILTER,
                                label = t("dl.sourceFilterLabel"),
                                options = listOf(UiChipOption("src.ALL", t("dl.sourceAll"))) +
                                    importedSources.map { UiChipOption("src.${it.id}", "${it.label} (${it.itemCount})") },
                                selectedIds = setOf("src.${sourceFilterId ?: "ALL"}"),
                            ),
                        )
                    }
                    add(
                        UiNode.ChipSelectorRow(
                            id = "dl.sortChips",
                            actionId = ACTION_DL_SORT,
                            label = t("dl.sortLabel"),
                            options = CatalogSortOrder.entries.map { UiChipOption("sort.${it.name}", t("sort.${it.name}")) },
                            selectedIds = setOf("sort.${sortOrder.name}"),
                        ),
                    )

                    if (page.items.isEmpty()) {
                        add(
                            UiNode.EmptyState(
                                title = t("dl.noFilterMatchesTitle"),
                                body = t("dl.noFilterMatchesBody"),
                                iconName = "search",
                                action = UiAction(id = ACTION_DL_RESET_FILTERS, label = t("dl.resetFilters"), iconName = "clear"),
                            ),
                        )
                    } else {
                        val startIdx = page.page * page.pageSize + 1
                        val endIdx = startIdx + page.items.size - 1
                        add(
                            UiNode.TextBlock(
                                text = tf("dl.pageSummary", startIdx, endIdx, page.totalMatching),
                                style = "caption",
                            ),
                        )
                        val treeItems = page.items.map { item ->
                            val metaBadges = buildList {
                                if (item.titleId.isNotBlank()) add(item.titleId)
                                add(t("region.${item.region.name}"))
                                add(t("type.${item.type.name}"))
                                if (item.version.isNotBlank()) add("v${item.version}")
                            }.joinToString(" · ")
                            TreeSlotItem(
                                path = item.id,
                                name = item.title,
                                isDirectory = false,
                                sizeBytes = item.sizeBytes.coerceAtLeast(0L),
                                meta = metaBadges,
                            )
                        }
                        val visibleSelected = selectedCatalogIds.intersect(page.items.mapTo(HashSet()) { it.id })
                        add(
                            UiNode.VirtualTreeViewerSlot(
                                id = "dl.catalogTree",
                                actionId = ACTION_DL_TREE_SELECT,
                                title = "${t("dl.catalogSection")} ($startIdx–$endIdx / ${page.totalMatching})",
                                items = treeItems,
                                selectedPaths = visibleSelected,
                                searchQuery = treeFilterQuery,
                                multiSelect = true,
                            ),
                        )
                        // Controles de paginação e carregamento progressivo
                        add(
                            UiNode.ActionButtonRow(
                                actions = listOf(
                                    UiAction(
                                        id = ACTION_DL_PAGE_PREV,
                                        label = t("dl.pagePrev"),
                                        iconName = "chevron_left",
                                        enabled = page.page > 0,
                                        payload = mapOf("style" to "secondary"),
                                    ),
                                    UiAction(
                                        id = ACTION_DL_PAGE_NEXT,
                                        label = t("dl.pageNext"),
                                        iconName = "chevron_right",
                                        enabled = page.page + 1 < page.totalPages,
                                        payload = mapOf("style" to "secondary"),
                                    ),
                                    UiAction(
                                        id = ACTION_DL_LOAD_MORE,
                                        label = t("dl.loadMore"),
                                        iconName = "expand_more",
                                        enabled = pageSize < CatalogQuery.MAX_PAGE_SIZE && page.items.size < page.totalMatching,
                                        payload = mapOf("style" to "secondary"),
                                    ),
                                ),
                            ),
                        )
                        // Ações de seleção múltipla e disponibilidade
                        add(
                            UiNode.ActionButtonRow(
                                actions = buildList {
                                    add(
                                        UiAction(
                                            id = ACTION_DL_ENQUEUE_SELECTED,
                                            label = "${t("dl.enqueueSelected")} (${selectedCatalogIds.size})",
                                            iconName = "download",
                                            enabled = selectedCatalogIds.isNotEmpty(),
                                        ),
                                    )
                                    add(
                                        UiAction(
                                            id = ACTION_DL_ENQUEUE_FOCUSED,
                                            label = t("dl.enqueueFocused"),
                                            iconName = "save_alt",
                                            enabled = focusedItem != null,
                                            payload = mapOf("style" to "secondary"),
                                        ),
                                    )
                                    add(
                                        UiAction(
                                            id = ACTION_DL_CHECK_AVAILABILITY,
                                            label = t("dl.checkAvailability"),
                                            iconName = "verified",
                                            enabled = !downloadsBusy && (selectedCatalogIds.isNotEmpty() || focusedItem != null),
                                            payload = mapOf("style" to "secondary"),
                                        ),
                                    )
                                    if (selectedCatalogIds.isNotEmpty()) {
                                        add(
                                            UiAction(
                                                id = ACTION_DL_CLEAR_SELECTION,
                                                label = t("dl.clearSelection"),
                                                iconName = "clear",
                                                payload = mapOf("style" to "secondary"),
                                            ),
                                        )
                                    }
                                },
                            ),
                        )
                    }

                    focusedItem?.let { item ->
                        add(
                            UiNode.CardGroup(
                                id = "dl.detailCard",
                                title = "${t("dl.detailSection")} · ${item.title}",
                                children = buildList {
                                    if (item.titleId.isNotBlank()) {
                                        add(UiNode.MetricRow(t("meta.identifier"), item.titleId, iconName = "info"))
                                    }
                                    if (item.contentId.isNotBlank()) {
                                        add(UiNode.MetricRow(t("meta.contentId"), item.contentId, iconName = "fingerprint"))
                                    }
                                    add(UiNode.MetricRow(t("meta.region"), t("region.${item.region.name}"), iconName = "language"))
                                    add(UiNode.MetricRow(t("meta.type"), t("type.${item.type.name}"), iconName = "pkg"))
                                    if (item.version.isNotBlank()) {
                                        add(UiNode.MetricRow(t("meta.version"), item.version, iconName = "tune"))
                                    }
                                    add(
                                        UiNode.MetricRow(
                                            t("meta.size"),
                                            DownloadsFormatters.formatBytes(item.sizeBytes, t("meta.sizeUnknown")),
                                            iconName = "storage",
                                        ),
                                    )
                                    add(
                                        UiNode.MetricRow(
                                            t("meta.origin"),
                                            item.origin.ifBlank { "—" },
                                            iconName = "link",
                                        ),
                                    )
                                    add(
                                        UiNode.MetricRow(
                                            t("meta.license"),
                                            item.distribution.ifBlank { t("dl.licenseAuthorized") },
                                            iconName = "verified",
                                        ),
                                    )
                                    val hashLabel = item.verification?.let { v ->
                                        val primary = "${v.algorithm.name}: ${v.hexDigest}"
                                        val sec = v.secondaryVerification?.let { s -> " + ${s.algorithm.name}: ${s.hexDigest}" }.orEmpty()
                                        primary + sec
                                    } ?: t("dl.hashNone")
                                    add(UiNode.MetricRow(t("meta.hash"), hashLabel, iconName = "hash"))
                                    add(
                                        UiNode.MetricRow(
                                            t("meta.resumeSupport"),
                                            resumeLabel(item.resumeCapability),
                                            iconName = "sync",
                                        ),
                                    )
                                },
                            ),
                        )
                    }
                }

                // 5. Fila compartilhada (prefixo disjunto p0.q.*) e Console
                addAll(buildTransferQueueNodes(prefix = "p0", queueItems = queueItems))
                add(
                    UiNode.LiveConsoleSlot(
                        id = "p0.log",
                        actionId = "",
                        title = t("log.title"),
                        statusLabel = t(if (downloadsBusy || anyActiveTransfer) "log.running" else "log.idle"),
                        isRunning = downloadsBusy || anyActiveTransfer,
                        lines = logs,
                        actions = buildList {
                            add(UiAction("p0.log.export", t("log.export"), iconName = "export", payload = mapOf("style" to "secondary")))
                            if (logs.isNotEmpty()) {
                                add(UiAction("p0.log.clear", t("log.clear"), iconName = "clear", payload = mapOf("style" to "secondary")))
                            }
                        },
                    ),
                )
            },
        )
    }

    private fun buildUpdatesSpec(): ModuleScreenSpec {
        val queueItems = queueEngine.snapshot()
        val anyActiveTransfer = queueItems.any { it.status.isActive }
        val summary = updateSummary
        val stateBanner = bannerForUpdateState(summary.state)

        return ModuleScreenSpec(
            title = t("module.name"),
            subtitle = t("updates.subtitle"),
            isBusy = updatesBusy,
            statusMessage = updatesStatusMessage,
            banner = stateBanner,
            primaryActions = listOf(
                UiAction(
                    id = ACTION_UP_PICK_SOURCE,
                    label = t("up.pickSource"),
                    iconName = "folder_open",
                    enabled = !updatesBusy && v2 != null,
                ),
                UiAction(
                    id = ACTION_UP_CHECK_UPDATES,
                    label = t("up.checkUpdates"),
                    iconName = "search",
                    enabled = !updatesBusy && titleIdInput.isNotBlank(),
                ),
            ),
            nodes = buildList {
                // 1. Entrada de Title ID, versão instalada e arquivo SFO/PKG
                add(
                    UiNode.CardGroup(
                        id = "up.lookupCard",
                        title = t("up.lookupCardTitle"),
                        children = buildList {
                            add(
                                UiNode.TextFieldRow(
                                    id = "up.titleIdField",
                                    actionId = ACTION_UP_TITLE_ID_INPUT,
                                    label = t("up.titleIdLabel"),
                                    value = titleIdInput,
                                    enabled = !updatesBusy,
                                ),
                            )
                            add(
                                UiNode.TextFieldRow(
                                    id = "up.localVerField",
                                    actionId = ACTION_UP_LOCAL_VER_INPUT,
                                    label = t("up.localVerLabel"),
                                    value = localVersionInput,
                                    enabled = !updatesBusy,
                                ),
                            )
                            add(
                                UiNode.TextFieldRow(
                                    id = "up.sourcePathField",
                                    actionId = ACTION_UP_SOURCE_PATH_INPUT,
                                    label = t("up.sourcePathLabel"),
                                    value = localSourcePathInput,
                                    enabled = !updatesBusy,
                                ),
                            )
                            add(
                                UiNode.ActionButtonRow(
                                    actions = listOf(
                                        UiAction(
                                            id = ACTION_UP_CHECK_UPDATES,
                                            label = t("up.checkUpdates"),
                                            iconName = "search",
                                            enabled = !updatesBusy && titleIdInput.isNotBlank(),
                                        ),
                                        UiAction(
                                            id = ACTION_UP_READ_LOCAL_FILE,
                                            label = t("up.readLocalFile"),
                                            iconName = "file",
                                            enabled = !updatesBusy && localSourcePathInput.isNotBlank(),
                                            payload = mapOf("style" to "secondary"),
                                        ),
                                    ),
                                ),
                            )
                        },
                    ),
                )

                // 2. Metadados extraídos localmente de PARAM.SFO / .PKG
                localMetadata?.let { meta ->
                    add(
                        UiNode.CardGroup(
                            id = "up.localMetaCard",
                            title = "${t("up.localCardTitle")} · ${meta.sourceLabel}",
                            children = buildList {
                                add(UiNode.MetricRow(t("meta.identifier"), meta.titleId, iconName = "info"))
                                meta.contentId?.let { cid ->
                                    add(UiNode.MetricRow(t("meta.contentId"), cid, iconName = "fingerprint"))
                                }
                                meta.title?.let { detected ->
                                    add(UiNode.MetricRow(t("up.localTitle"), detected, iconName = "pkg"))
                                }
                                meta.localVersion?.let { ver ->
                                    add(UiNode.MetricRow(t("meta.version"), ver, iconName = "tune"))
                                }
                                meta.category?.let { cat ->
                                    add(UiNode.MetricRow(t("up.localCategory"), cat, iconName = "archive"))
                                }
                                meta.minSystemVersion?.let { sys ->
                                    add(UiNode.MetricRow(t("up.localSystem"), sys, iconName = "memory"))
                                }
                            },
                        ),
                    )
                }

                // 3. Resultado da auditoria e sequência de pacotes
                when {
                    summary.state == UpdateCheckState.IDLE -> {
                        add(
                            UiNode.EmptyState(
                                title = t("up.emptyTitle"),
                                body = t("up.emptyBody"),
                                iconName = "search",
                                action = if (v2 != null) {
                                    UiAction(id = ACTION_UP_PICK_SOURCE, label = t("up.pickSource"), iconName = "folder_open")
                                } else {
                                    null
                                },
                            ),
                        )
                    }
                    summary.packages.isNotEmpty() -> {
                        val pendingCount = summary.pendingPackages.size
                        val totalCount = summary.packages.size
                        val localVerLabel = summary.localVersion ?: t("up.versionUnspecified")
                        val latestVerLabel = summary.latestVersion ?: "—"
                        val drmLabel = when (summary.drmMode?.lowercase(Locale.ROOT)) {
                            null, "", "free", "none" -> t("up.drmFree")
                            else -> summary.drmMode
                        }
                        val checks = buildList {
                            add(
                                AuditCheckItem(
                                    id = "up.ver",
                                    label = t("up.versionComparison"),
                                    detail = "$localVerLabel → $latestVerLabel",
                                    severity = if (pendingCount > 0) UiSeverity.WARNING else UiSeverity.SUCCESS,
                                ),
                            )
                            summary.requiredSystemVersion?.let { reqSys ->
                                add(
                                    AuditCheckItem(
                                        id = "up.sys",
                                        label = t("up.prereq.systemVer"),
                                        detail = reqSys,
                                        severity = UiSeverity.INFO,
                                    ),
                                )
                            }
                            add(
                                AuditCheckItem(
                                    id = "up.seq",
                                    label = t("up.prereq.sequence"),
                                    detail = if (maxOf(pendingCount, totalCount) > 1) {
                                        t("up.prereq.sequenceDetail")
                                    } else {
                                        t("up.prereq.singleDetail")
                                    },
                                    severity = if (pendingCount > 1) UiSeverity.WARNING else UiSeverity.INFO,
                                ),
                            )
                            val baseDetail = listOfNotNull(summary.normalizedTitleId, summary.detectedTitle)
                                .joinToString(" · ")
                            add(
                                AuditCheckItem(
                                    id = "up.base",
                                    label = t("up.prereq.baseTitle"),
                                    detail = baseDetail,
                                    severity = UiSeverity.SUCCESS,
                                ),
                            )
                            add(
                                AuditCheckItem(
                                    id = "up.drm",
                                    label = t("up.prereq.drm"),
                                    detail = drmLabel,
                                    severity = UiSeverity.INFO,
                                ),
                            )
                        }
                        add(
                            UiNode.AuditDiffViewSlot(
                                id = "up.auditSlot",
                                title = t("up.auditTitle"),
                                checks = checks,
                            ),
                        )

                        add(
                            UiNode.MetricRow(
                                label = t("up.packageCount"),
                                value = "$pendingCount / $totalCount",
                                iconName = "pkg",
                                severity = if (pendingCount > 0) UiSeverity.SUCCESS else UiSeverity.INFO,
                            ),
                        )
                        add(
                            UiNode.MetricRow(
                                label = t("up.totalPendingSize"),
                                value = DownloadsFormatters.formatBytes(summary.totalPendingSizeBytes, "0 B"),
                                iconName = "download",
                                severity = if (pendingCount > 0) UiSeverity.SUCCESS else UiSeverity.INFO,
                            ),
                        )
                        add(
                            UiNode.MetricRow(
                                label = t("up.totalAllSize"),
                                value = DownloadsFormatters.formatBytes(summary.totalManifestSizeBytes, "0 B"),
                                iconName = "storage",
                            ),
                        )

                        val treeItems = summary.packages.map { planned ->
                            val statusTag = t(if (planned.pending) "up.pkgPending" else "up.pkgInstalled")
                            val sysTag = DownloadsFormatters.formatSystemVersion(planned.pkg.minSystemVersion)
                                ?.let { " · sys $it" }.orEmpty()
                            val fileName = GameUpdateService.updatePackageFileName(summary.normalizedTitleId, planned.pkg)
                            TreeSlotItem(
                                path = updateTreeItemPath(planned),
                                name = "#${planned.index} · v${planned.pkg.version} · $fileName",
                                isDirectory = false,
                                sizeBytes = planned.pkg.sizeBytes.coerceAtLeast(0L),
                                meta = "$statusTag$sysTag",
                            )
                        }
                        add(
                            UiNode.VirtualTreeViewerSlot(
                                id = "up.sequenceTree",
                                actionId = ACTION_UP_TREE_SELECT,
                                title = t("up.sequenceTreeTitle"),
                                items = treeItems,
                                selectedPaths = selectedUpdateKeys,
                                searchQuery = updateTreeQuery,
                                multiSelect = true,
                            ),
                        )
                        add(
                            UiNode.ActionButtonRow(
                                actions = listOf(
                                    UiAction(
                                        id = ACTION_UP_ENQUEUE_PENDING,
                                        label = "${t("up.enqueuePending")} ($pendingCount)",
                                        iconName = "download",
                                        enabled = pendingCount > 0,
                                    ),
                                    UiAction(
                                        id = ACTION_UP_ENQUEUE_SELECTED,
                                        label = "${t("up.enqueueSelected")} (${selectedUpdateKeys.size})",
                                        iconName = "save_alt",
                                        enabled = selectedUpdateKeys.isNotEmpty(),
                                        payload = mapOf("style" to "secondary"),
                                    ),
                                    UiAction(
                                        id = ACTION_UP_ENQUEUE_ALL,
                                        label = t("up.enqueueAll"),
                                        iconName = "archive",
                                        enabled = totalCount > 0,
                                        payload = mapOf("style" to "secondary"),
                                    ),
                                ),
                            ),
                        )
                    }
                }

                // 4. Fila compartilhada (prefixo disjunto p1.q.*) e Console
                addAll(buildTransferQueueNodes(prefix = "p1", queueItems = queueItems))
                add(
                    UiNode.LiveConsoleSlot(
                        id = "p1.log",
                        actionId = "",
                        title = t("log.title"),
                        statusLabel = t(if (updatesBusy || anyActiveTransfer) "log.running" else "log.idle"),
                        isRunning = updatesBusy || anyActiveTransfer,
                        lines = logs,
                        actions = buildList {
                            add(UiAction("p1.log.export", t("log.export"), iconName = "export", payload = mapOf("style" to "secondary")))
                            if (logs.isNotEmpty()) {
                                add(UiAction("p1.log.clear", t("log.clear"), iconName = "clear", payload = mapOf("style" to "secondary")))
                            }
                        },
                    ),
                )
            },
        )
    }

    private fun buildTransferQueueNodes(prefix: String, queueItems: List<TransferQueueItem>): List<UiNode> = buildList {
        add(UiNode.SectionHeader(title = "${t("q.sectionTitle")} (${queueItems.size})"))
        if (queueItems.isEmpty()) {
            add(UiNode.TextBlock(text = t("q.emptyText"), style = "caption"))
            return@buildList
        }

        val hasStartable = queueItems.any { it.status == TransferStatus.QUEUED || it.status == TransferStatus.PAUSED }
        val hasActiveOrQueued = queueItems.any { it.status.isActive || it.status == TransferStatus.QUEUED }
        val hasClearable = queueItems.any { it.status == TransferStatus.COMPLETED || it.status == TransferStatus.CANCELLED }

        add(
            UiNode.ActionButtonRow(
                actions = listOf(
                    UiAction("$prefix.q.startAll", t("q.startAll"), iconName = "play", enabled = hasStartable),
                    UiAction("$prefix.q.pauseAll", t("q.pauseAll"), iconName = "pause", enabled = hasActiveOrQueued, payload = mapOf("style" to "secondary")),
                    UiAction("$prefix.q.clearDone", t("q.clearDone"), iconName = "delete_sweep", enabled = hasClearable, payload = mapOf("style" to "secondary")),
                ),
            ),
        )

        for (item in queueItems) {
            add(
                UiNode.CardGroup(
                    id = "$prefix.q.card.${item.id}",
                    title = item.title,
                    children = buildQueueItemChildren(prefix, item),
                ),
            )
        }
    }

    private fun buildQueueItemChildren(prefix: String, item: TransferQueueItem): List<UiNode> = buildList {
        val statusSeverity = when (item.status) {
            TransferStatus.COMPLETED -> UiSeverity.SUCCESS
            TransferStatus.FAILED -> UiSeverity.ERROR
            TransferStatus.AWAITING_OVERWRITE, TransferStatus.PAUSED -> UiSeverity.WARNING
            else -> UiSeverity.INFO
        }
        val statusValue = buildString {
            append(t("q.status.${item.status.name}"))
            if (item.attempt > 1) {
                append(" · ${t("q.attemptLabel")} ${item.attempt}/${item.maxAttempts}")
            }
        }
        add(UiNode.MetricRow(label = item.targetFileName, value = statusValue, severity = statusSeverity, iconName = "pkg"))

        if (item.status == TransferStatus.DOWNLOADING || item.status == TransferStatus.PAUSED || item.status == TransferStatus.VERIFYING) {
            val bytesSummary = if (item.totalBytes > 0L) {
                "${DownloadsFormatters.formatBytes(item.downloadedBytes)} / ${DownloadsFormatters.formatBytes(item.totalBytes)}"
            } else {
                DownloadsFormatters.formatBytes(item.downloadedBytes)
            }
            val speedPart = if (item.status == TransferStatus.DOWNLOADING && item.speedBytesPerSec > 0L) {
                " · ${DownloadsFormatters.formatSpeed(item.speedBytesPerSec)}"
            } else {
                ""
            }
            val prog = if (item.status == TransferStatus.VERIFYING) null else item.progressFraction
            add(
                UiNode.ProgressRow(
                    label = t("q.status.${item.status.name}"),
                    progress = prog,
                    detail = bytesSummary + speedPart,
                ),
            )
        }

        if (item.restartedWithoutResume) {
            add(UiNode.TextBlock(text = t("q.noResumeNotice"), style = "small", severity = UiSeverity.INFO))
        }

        item.errorCode?.let { code ->
            val httpSuffix = item.httpStatus?.let { " (HTTP $it)" }.orEmpty()
            add(UiNode.TextBlock(text = t("q.err.${code.name}") + httpSuffix, style = "small", severity = UiSeverity.ERROR))
        }

        if (item.status == TransferStatus.AWAITING_OVERWRITE) {
            add(UiNode.TextBlock(text = t("q.overwritePrompt"), style = "small", severity = UiSeverity.WARNING))
        }

        item.verifiedHash?.let { digest ->
            add(UiNode.MetricRow(label = t("q.verifiedHash"), value = digest, iconName = "verified", severity = UiSeverity.SUCCESS))
        }
        item.savedPath?.let { saved ->
            add(UiNode.MetricRow(label = t("q.savedPath"), value = saved, iconName = "folder"))
        }
        item.backupPath?.let { bak ->
            add(UiNode.MetricRow(label = t("q.backupPath"), value = bak, iconName = "shield", severity = UiSeverity.INFO))
        }

        val actions = buildList {
            when (item.status) {
                TransferStatus.QUEUED, TransferStatus.DOWNLOADING -> {
                    add(UiAction("$prefix.q.pause.${item.id}", t("q.pause"), iconName = "pause"))
                    add(UiAction("$prefix.q.cancel.${item.id}", t("q.cancel"), iconName = "stop", destructive = true))
                }
                TransferStatus.VERIFYING -> {
                    add(UiAction("$prefix.q.cancel.${item.id}", t("q.cancel"), iconName = "stop", destructive = true))
                }
                TransferStatus.PAUSED -> {
                    add(UiAction("$prefix.q.resume.${item.id}", t("q.resume"), iconName = "play"))
                    add(UiAction("$prefix.q.cancel.${item.id}", t("q.cancel"), iconName = "stop", destructive = true))
                }
                TransferStatus.AWAITING_OVERWRITE -> {
                    add(UiAction("$prefix.q.confirmOverwrite.${item.id}", t("q.confirmOverwrite"), iconName = "verified"))
                    add(UiAction("$prefix.q.keepBoth.${item.id}", t("q.keepBoth"), iconName = "save", payload = mapOf("style" to "secondary")))
                    add(UiAction("$prefix.q.cancel.${item.id}", t("q.cancel"), iconName = "close", destructive = true))
                }
                TransferStatus.COMPLETED -> {
                    if (item.targetFileName.endsWith(".pkg", ignoreCase = true) && v2 != null) {
                        add(UiAction("$prefix.q.openStudio.${item.id}", t("q.openStudio"), iconName = "pkg"))
                    }
                    if (v2 != null) {
                        add(UiAction("$prefix.q.exportSaf.${item.id}", t("q.exportSaf"), iconName = "export", payload = mapOf("style" to "secondary")))
                    }
                    add(UiAction("$prefix.q.reverify.${item.id}", t("q.reverify"), iconName = "verified", payload = mapOf("style" to "secondary")))
                    add(UiAction("$prefix.q.remove.${item.id}", t("q.remove"), iconName = "delete", destructive = true))
                }
                TransferStatus.FAILED, TransferStatus.CANCELLED -> {
                    add(UiAction("$prefix.q.retry.${item.id}", t("q.retry"), iconName = "refresh"))
                    add(UiAction("$prefix.q.remove.${item.id}", t("q.remove"), iconName = "delete", destructive = true))
                }
            }
        }
        if (actions.isNotEmpty()) {
            add(UiNode.ActionButtonRow(actions = actions))
        }
    }

    // ------------------------------------------------------------------
    // Utilitários Internos
    // ------------------------------------------------------------------

    private fun loadConfiguredMaxImportBytes(): Long {
        val raw = host.preferences.getString(PREF_MAX_IMPORT_BYTES, "").toLongOrNull()
        return when (raw) {
            CatalogImportConfig.LIMIT_16_MIB,
            CatalogImportConfig.LIMIT_64_MIB,
            CatalogImportConfig.LIMIT_128_MIB,
            -> raw
            else -> CatalogImportConfig.DEFAULT_MAX_CATALOG_BYTES
        }
    }

    private fun sourceIdForLocation(location: String): String =
        "src_${java.lang.Long.toUnsignedString(StreamingCatalogParser.fnv1a64(location.trim()), 16)}"

    private fun resolveSourceLabel(location: String): String {
        val trimmed = location.trim()
        if (trimmed.startsWith("https://", true) || trimmed.startsWith("http://", true)) {
            return runCatching {
                val u = URI(trimmed)
                val tail = u.path.orEmpty().substringAfterLast('/').takeIf { it.isNotBlank() }
                if (tail != null) "${u.host} / $tail" else u.host.orEmpty()
            }.getOrDefault("Fonte")
        }
        if (trimmed.startsWith("content://")) {
            val resolved = runCatching { host.storage.resolveDisplayName(trimmed) }.getOrNull()
            if (!resolved.isNullOrBlank()) return resolved
        }
        return trimmed.substringAfterLast('/').substringAfterLast('\\').ifBlank { trimmed }
    }

    private fun resumeLabel(cap: ResumeCapability): String = when (cap) {
        ResumeCapability.SUPPORTED -> t("meta.resumeYes")
        ResumeCapability.UNSUPPORTED -> t("meta.resumeNo")
        ResumeCapability.UNKNOWN -> t("meta.resumeUnknown")
    }

    private fun bannerForUpdateState(state: UpdateCheckState): UiBanner? = when (state) {
        UpdateCheckState.IDLE -> null
        UpdateCheckState.AVAILABLE -> UiBanner(t("up.state.availableTitle"), t("up.state.availableBody"), UiSeverity.SUCCESS)
        UpdateCheckState.UP_TO_DATE -> UiBanner(t("up.state.upToDateTitle"), t("up.state.upToDateBody"), UiSeverity.INFO)
        UpdateCheckState.UNKNOWN_TITLE -> UiBanner(t("up.state.unknownTitle"), t("up.state.unknownBody"), UiSeverity.WARNING)
        UpdateCheckState.SOURCE_UNAVAILABLE -> UiBanner(t("up.state.unavailableTitle"), t("up.state.unavailableBody"), UiSeverity.ERROR)
        UpdateCheckState.INVALID_MANIFEST -> UiBanner(t("up.state.invalidManifestTitle"), t("up.state.invalidManifestBody"), UiSeverity.ERROR)
        UpdateCheckState.INVALID_ID -> UiBanner(t("up.state.invalidIdTitle"), t("up.state.invalidIdBody"), UiSeverity.ERROR)
    }

    private fun updateTreeItemPath(planned: PlannedUpdatePackage): String =
        "pkg_${planned.index}_${planned.pkg.version}"

    private fun parseSelectedSet(raw: String?): Set<String> =
        raw.orEmpty().split(',').map { it.trim() }.filter { it.isNotEmpty() }.toCollection(LinkedHashSet())

    private fun appendLogLocked(level: UiSeverity, message: String) {
        val secs = (clock() / 1000L) % 86_400L
        val hh = (secs / 3600L) % 24L
        val mm = (secs / 60L) % 60L
        val ss = secs % 60L
        val stamp = String.format(Locale.ROOT, "%02d:%02d:%02d", hh, mm, ss)
        logs = (logs + ConsoleLineItem(timestamp = stamp, level = level, message = message)).takeLast(100)
    }

    private suspend fun fetchBoundedManifest(url: String): RawUpdateManifestFetch {
        return HttpRetryExecutor.execute(maxAttempts = 3, retryDelayMs = retryDelayMs) {
            httpClient.stream(
                url = url,
                headers = mapOf("Accept" to "application/xml, text/xml"),
                allowHttpsPromotion = false,
            ) { status, _, body ->
                if (status in HttpRetryExecutor.RETRYABLE_HTTP_STATUSES) {
                    throw RetryableHttpStatusException(status)
                }
                if (status !in 200..299) {
                    return@stream RawUpdateManifestFetch(httpStatus = status, body = "")
                }
                val limit = GameUpdateService.MAX_MANIFEST_READ_BYTES
                val out = ByteArrayOutputStream(8192)
                val buf = ByteArray(8192)
                var total = 0
                var truncated = false
                while (true) {
                    val n = body.read(buf)
                    if (n < 0) break
                    if (total + n > limit) {
                        truncated = true
                        break
                    }
                    out.write(buf, 0, n)
                    total += n
                }
                val xml = if (truncated) "" else out.toByteArray().toString(StandardCharsets.UTF_8)
                RawUpdateManifestFetch(httpStatus = status, body = xml, truncated = truncated)
            }
        }
    }

    private fun resolveLocalReadableFile(rawPath: String): File {
        val file = if (rawPath.startsWith("file://")) File(URI(rawPath)) else File(rawPath)
        val resolved = if (file.isAbsolute) file else File(workspace.rootDir, rawPath)
        return resolved.canonicalFile
    }

    private fun isInsideWorkspace(file: File): Boolean {
        val rootPath = workspace.rootDir.path
        val path = file.canonicalFile.path
        return path == rootPath || path.startsWith(rootPath + File.separator)
    }

    private data class Quadruple<A, B, C, D>(val first: A, val second: B, val third: C, val fourth: D)

    companion object {
        const val CATALOG_DB_NAME = "catalog"
        const val PREF_LAST_SOURCE_INPUT = "downloads.last_source"
        const val PREF_MAX_IMPORT_BYTES = "downloads.max_import_bytes"
        const val PREF_LAST_TITLE_ID = "updates.last_title_id"
        const val PREF_LAST_LOCAL_VER = "updates.last_local_ver"

        const val ACTION_DL_PICK_LIST = "dl.pickList"
        const val ACTION_DL_PICK_MULTIPLE = "dl.pickMultiple"
        const val ACTION_DL_CANCEL_IMPORT = "dl.cancelImport"
        const val ACTION_DL_REFRESH_SOURCES = "dl.refreshSources"
        const val ACTION_DL_CHECK_HTTPS = "dl.checkHttps"
        const val ACTION_DL_SOURCE_INPUT = "dl.sourceInput"
        const val ACTION_DL_LOAD_SOURCE = "dl.loadSource"
        const val ACTION_DL_SAVE_SOURCE = "dl.saveSource"
        const val ACTION_DL_CLEAR_CATALOG = "dl.clearCatalog"
        const val ACTION_DL_SELECT_IMPORT_LIMIT = "dl.selectImportLimit"
        const val ACTION_DL_SELECT_SAVED_SOURCE = "dl.selectSavedSource"
        const val ACTION_DL_SYNC_SELECTED_SOURCE = "dl.syncSelectedSource"
        const val ACTION_DL_REMOVE_SAVED_SOURCE = "dl.removeSavedSource"
        const val ACTION_DL_SEARCH_INPUT = "dl.searchInput"
        const val ACTION_DL_REGION_FILTER = "dl.regionFilter"
        const val ACTION_DL_TYPE_FILTER = "dl.typeFilter"
        const val ACTION_DL_SIZE_FILTER = "dl.sizeFilter"
        const val ACTION_DL_SOURCE_FILTER = "dl.sourceFilter"
        const val ACTION_DL_SORT = "dl.sort"
        const val ACTION_DL_PAGE_PREV = "dl.pagePrev"
        const val ACTION_DL_PAGE_NEXT = "dl.pageNext"
        const val ACTION_DL_LOAD_MORE = "dl.loadMore"
        const val ACTION_DL_RESET_FILTERS = "dl.resetFilters"
        const val ACTION_DL_TREE_SELECT = "dl.treeSelect"
        const val ACTION_DL_CLEAR_SELECTION = "dl.clearSelection"
        const val ACTION_DL_CHECK_AVAILABILITY = "dl.checkAvailability"
        const val ACTION_DL_ENQUEUE_SELECTED = "dl.enqueueSelected"
        const val ACTION_DL_ENQUEUE_FOCUSED = "dl.enqueueFocused"
        const val ACTION_DL_DIRECT_URL_INPUT = "dl.directUrlInput"
        const val ACTION_DL_DIRECT_TITLE_INPUT = "dl.directTitleInput"
        const val ACTION_DL_DIRECT_HASH_INPUT = "dl.directHashInput"
        const val ACTION_DL_PROBE_DIRECT = "dl.probeDirect"
        const val ACTION_DL_ENQUEUE_DIRECT = "dl.enqueueDirect"

        const val ACTION_UP_PICK_SOURCE = "up.pickSource"
        const val ACTION_UP_CHECK_UPDATES = "up.checkUpdates"
        const val ACTION_UP_TITLE_ID_INPUT = "up.titleIdInput"
        const val ACTION_UP_LOCAL_VER_INPUT = "up.localVerInput"
        const val ACTION_UP_SOURCE_PATH_INPUT = "up.sourcePathInput"
        const val ACTION_UP_READ_LOCAL_FILE = "up.readLocalFile"
        const val ACTION_UP_TREE_SELECT = "up.treeSelect"
        const val ACTION_UP_ENQUEUE_PENDING = "up.enqueuePending"
        const val ACTION_UP_ENQUEUE_SELECTED = "up.enqueueSelected"
        const val ACTION_UP_ENQUEUE_ALL = "up.enqueueAll"
    }
}

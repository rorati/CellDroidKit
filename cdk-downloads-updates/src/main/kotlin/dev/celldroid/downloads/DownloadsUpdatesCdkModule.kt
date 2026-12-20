package dev.celldroid.downloads

import dev.celldroid.api.AuditCheckItem
import dev.celldroid.api.CellModule
import dev.celldroid.api.ConsoleLineItem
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
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.FileInputStream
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
    retryDelayMs: Long = 250L,
) : PagedModuleController {

    private val v2: ModuleServicesV2? = host as? ModuleServicesV2
    private val scope = CoroutineScope(SupervisorJob() + ioDispatcher)
    private val disposed = AtomicBoolean(false)
    private val uiLock = Any()

    val workspace = ModuleWorkspacePaths(File(host.storage.defaultOutputDir))
    private val persistence = TransferQueuePersistence(workspace)
    private val httpClient: HttpStreamClient = httpClientOverride
        ?: ModuleServicesHttpClient(v2)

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
        // Queue notifications render synchronously, and rendering reads the queue.
        // Share one reentrant monitor to avoid taking these locks in opposite order.
        lock = uiLock,
        onStateChanged = { renderBothPages() },
    )

    // ---- Estado da Página 0 (Downloads) ----
    private var sourceInput: String = host.preferences.getString(PREF_LAST_SOURCE_INPUT, "")
    private var savedSources: List<SavedCatalogSource> = persistence.loadSavedSources()
    private var selectedSavedSourceId: String = savedSources.firstOrNull()?.id.orEmpty()
    private var catalogItems: List<AuthorizedCatalogItem> = emptyList()
    private var catalogOriginLabel: String = ""
    private var lastRejectedCount: Int = 0
    private var searchQuery: String = ""
    private var treeFilterQuery: String = ""
    private var regionFilter: CatalogRegion = CatalogRegion.ALL
    private var typeFilter: CatalogContentType = CatalogContentType.ALL
    private var selectedCatalogIds: Set<String> = emptySet()
    private var focusedCatalogId: String? = null

    private var directUrlInput: String = ""
    private var directTitleInput: String = ""
    private var directHashInput: String = ""
    private var directUrlError: String? = null
    private var directHashError: String? = null
    private var directProbeResult: DirectLinkProbeResult? = null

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

    private val downloadsPageFlow = MutableStateFlow(buildDownloadsSpec())
    private val updatesPageFlow = MutableStateFlow(buildUpdatesSpec())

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
                triggerLoadCatalogSource(initialUri, isSafGrant = false)
            }
        } else if (queueEngine.nextQueuedItemOrNull() != null) {
            ensureQueueWorkerRunning()
        }
    }

    private fun t(key: String): String = host.strings.get(key)

    override fun onDispose() {
        if (!disposed.compareAndSet(false, true)) return
        queueEngine.requestPauseAll()
        queueWorkerJob?.cancel()
        scope.cancel()
    }

    override fun onAction(actionId: String, payload: Map<String, String>) {
        if (disposed.get() || !scope.isActive) return
        val value = payload["value"].orEmpty()

        when {
            // ---------------- Página 0: Downloads ----------------
            actionId == ACTION_DL_SOURCE_INPUT -> updateUi {
                sourceInput = value
                host.preferences.putString(PREF_LAST_SOURCE_INPUT, value.take(2048))
            }
            actionId == ACTION_DL_PICK_LIST -> triggerPickCatalogListSaf()
            actionId == ACTION_DL_LOAD_SOURCE -> triggerLoadCatalogSource(sourceInput, isSafGrant = false)
            actionId == ACTION_DL_REFRESH_SOURCES -> {
                val target = savedSources.firstOrNull { it.id == selectedSavedSourceId }?.location
                    ?: sourceInput
                if (target.isNotBlank()) triggerLoadCatalogSource(target, isSafGrant = false)
            }
            actionId == ACTION_DL_SAVE_SOURCE -> saveCurrentSource()
            actionId == ACTION_DL_CLEAR_CATALOG -> updateUi {
                catalogItems = emptyList()
                catalogOriginLabel = ""
                lastRejectedCount = 0
                selectedCatalogIds = emptySet()
                focusedCatalogId = null
                downloadsBanner = null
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
                    triggerLoadCatalogSource(chosen.location, isSafGrant = false)
                }
            }
            actionId == ACTION_DL_REMOVE_SAVED_SOURCE -> removeSelectedSavedSource()

            actionId == ACTION_DL_SEARCH_INPUT -> updateUi {
                searchQuery = value
            }
            actionId == ACTION_DL_REGION_FILTER -> {
                val id = (payload["optionId"] ?: payload["selected"] ?: value).removePrefix("region.")
                val region = CatalogRegion.entries.firstOrNull { it.name == id } ?: return
                updateUi { regionFilter = region }
            }
            actionId == ACTION_DL_TYPE_FILTER -> {
                val id = (payload["optionId"] ?: payload["selected"] ?: value).removePrefix("type.")
                val cType = CatalogContentType.entries.firstOrNull { it.name == id } ?: return
                updateUi { typeFilter = cType }
            }
            actionId == ACTION_DL_RESET_FILTERS -> updateUi {
                searchQuery = ""
                treeFilterQuery = ""
                regionFilter = CatalogRegion.ALL
                typeFilter = CatalogContentType.ALL
            }
            actionId == ACTION_DL_TREE_SELECT -> {
                val clickedPath = payload["path"].orEmpty()
                val nextSelected = parseSelectedSet(payload["selected"])
                val nextQuery = payload["query"] ?: treeFilterQuery
                updateUi {
                    treeFilterQuery = nextQuery
                    val validIds = catalogItems.mapTo(HashSet()) { it.id }
                    selectedCatalogIds = nextSelected.filterTo(LinkedHashSet()) { it in validIds }
                    if (clickedPath.isNotBlank() && clickedPath != "*" && clickedPath in validIds) {
                        focusedCatalogId = clickedPath
                    } else if (focusedCatalogId == null || focusedCatalogId !in validIds) {
                        focusedCatalogId = selectedCatalogIds.firstOrNull()
                    }
                }
            }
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
        }
    }

    // ------------------------------------------------------------------
    // Fluxos assíncronos — Fontes públicas e Links diretos
    // ------------------------------------------------------------------

    private fun triggerPickCatalogListSaf() {
        val docs = v2?.documents ?: return
        scope.launch {
            val uri = runCatching { docs.pick(directory = false) }.getOrNull() ?: return@launch
            updateUi { sourceInput = uri }
            loadCatalogSourceInternal(uri, isSafGrant = true)
        }
    }

    private fun triggerLoadCatalogSource(rawLocation: String, isSafGrant: Boolean) {
        val location = rawLocation.trim()
        if (location.isEmpty()) return
        scope.launch {
            loadCatalogSourceInternal(location, isSafGrant = isSafGrant)
        }
    }

    private suspend fun loadCatalogSourceInternal(location: String, isSafGrant: Boolean) {
        updateUi {
            downloadsBusy = true
            downloadsStatusMessage = t("dl.loadSource")
        }
        try {
            val (content, originLabel) = readCatalogText(location, isSafGrant)
            val report = AuthorizedCatalogParser.parse(content, originLabel)
            if (report.items.isEmpty()) {
                updateUi {
                    downloadsBusy = false
                    downloadsStatusMessage = null
                    downloadsBanner = UiBanner(t("msg.sourceInvalid"), originLabel, UiSeverity.WARNING)
                    appendLogLocked(UiSeverity.WARNING, t("msg.sourceInvalid"))
                }
                return
            }
            updateUi {
                downloadsBusy = false
                downloadsStatusMessage = null
                catalogItems = report.items
                catalogOriginLabel = report.originLabel
                lastRejectedCount = report.rejectedCount
                selectedCatalogIds = emptySet()
                focusedCatalogId = report.items.firstOrNull()?.id
                downloadsBanner = if (report.rejectedCount > 0) {
                    UiBanner(
                        title = t("msg.sourceLoaded"),
                        body = t("dl.rejectedItemsWarn") + " (${report.rejectedCount})",
                        severity = UiSeverity.WARNING,
                    )
                } else {
                    UiBanner(
                        title = t("msg.sourceLoaded"),
                        body = "${report.originLabel} · ${report.items.size}",
                        severity = UiSeverity.SUCCESS,
                    )
                }
                val level = if (report.rejectedCount > 0) UiSeverity.WARNING else UiSeverity.SUCCESS
                appendLogLocked(level, "${t("msg.sourceLoaded")} (${report.items.size})")
            }
        } catch (e: CancellationException) {
            throw e
        } catch (_: IllegalArgumentException) {
            updateUi {
                downloadsBusy = false
                downloadsStatusMessage = null
                downloadsBanner = UiBanner(t("msg.sourceInvalid"), t("dl.policyNotice"), UiSeverity.ERROR)
                appendLogLocked(UiSeverity.ERROR, t("msg.sourceInvalid"))
            }
        } catch (_: kotlinx.serialization.SerializationException) {
            updateUi {
                downloadsBusy = false
                downloadsStatusMessage = null
                downloadsBanner = UiBanner(t("msg.sourceInvalid"), "", UiSeverity.ERROR)
                appendLogLocked(UiSeverity.ERROR, t("msg.sourceInvalid"))
            }
        } catch (_: Exception) {
            updateUi {
                downloadsBusy = false
                downloadsStatusMessage = null
                downloadsBanner = UiBanner(t("msg.sourceUnavailable"), AuthorizedContentPolicy.sanitizeUrlForLog(location), UiSeverity.ERROR)
                appendLogLocked(UiSeverity.ERROR, t("msg.sourceUnavailable"))
            }
        }
    }

    private suspend fun readCatalogText(location: String, isSafGrant: Boolean): Pair<String, String> {
        if (location.startsWith("https://", ignoreCase = true) || location.startsWith("http://", ignoreCase = true)) {
            require(AuthorizedContentPolicy.isAuthorizedDownloadUrl(location)) { "Unauthorized catalog URL" }
            return httpClient.stream(
                url = location,
                headers = mapOf("Accept" to "application/json, text/csv, text/tab-separated-values, text/plain"),
                allowHttpsPromotion = false,
            ) { status, _, body ->
                if (status !in 200..299) throw IOException("HTTP $status")
                val bytes = readBoundedStream(body, AuthorizedCatalogParser.MAX_CATALOG_BYTES)
                val hostLabel = runCatching { URI(location).host.orEmpty() }.getOrDefault("remote")
                bytes.toString(StandardCharsets.UTF_8) to hostLabel
            }
        }

        if (isSafGrant && v2 != null && location.startsWith("content://")) {
            val text = v2.documents.open(location).use { input ->
                readBoundedStream(input, AuthorizedCatalogParser.MAX_CATALOG_BYTES).toString(StandardCharsets.UTF_8)
            }
            val label = runCatching { host.storage.resolveDisplayName(location) }.getOrDefault("SAF")
            return text to label
        }

        if (location.startsWith("content://")) {
            val text = host.storage.readText(location, AuthorizedCatalogParser.MAX_CATALOG_BYTES)
            val label = runCatching { host.storage.resolveDisplayName(location) }.getOrDefault("SAF")
            return text to label
        }

        val localFile = resolveLocalReadableFile(location)
        if (localFile.length() > AuthorizedCatalogParser.MAX_CATALOG_BYTES) {
            throw IllegalArgumentException("Catalog file exceeds size limit")
        }
        val text = if (isInsideWorkspace(localFile)) {
            localFile.readText(StandardCharsets.UTF_8)
        } else {
            host.storage.readText(localFile.path, AuthorizedCatalogParser.MAX_CATALOG_BYTES)
        }
        return text to localFile.name
    }

    private fun saveCurrentSource() {
        val raw = synchronized(uiLock) { sourceInput.trim() }
        if (raw.isEmpty()) return
        val isHttp = raw.startsWith("https://", ignoreCase = true) || raw.startsWith("http://", ignoreCase = true)
        if (isHttp && !AuthorizedContentPolicy.isAuthorizedDownloadUrl(raw)) {
            updateUi {
                downloadsBanner = UiBanner(t("dl.directInvalidUrl"), t("dl.policyNotice"), UiSeverity.ERROR)
            }
            return
        }
        val label = if (isHttp) {
            runCatching {
                val u = URI(raw)
                val tail = u.path.orEmpty().substringAfterLast('/').takeIf { it.isNotBlank() }
                if (tail != null) "${u.host} / $tail" else u.host.orEmpty()
            }.getOrDefault("Fonte")
        } else {
            raw.substringAfterLast('/').ifBlank { raw }
        }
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
        updateUi {
            val targetId = selectedSavedSourceId
            if (targetId.isEmpty()) return@updateUi
            val updated = savedSources.filterNot { it.id == targetId }
            if (updated.size != savedSources.size) {
                savedSources = updated
                selectedSavedSourceId = updated.firstOrNull()?.id.orEmpty()
                persistence.saveSources(updated)
                appendLogLocked(UiSeverity.INFO, t("msg.sourceRemoved"))
            }
        }
    }

    private fun triggerProbeDirectLink() {
        val url = synchronized(uiLock) { directUrlInput.trim() }
        if (!AuthorizedContentPolicy.isAuthorizedDownloadUrl(url)) {
            updateUi {
                directUrlError = t("dl.directInvalidUrl")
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
        if (!AuthorizedContentPolicy.isAuthorizedDownloadUrl(url)) {
            updateUi { directUrlError = t("dl.directInvalidUrl") }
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
        handleEnqueueFeedback(listOf(outcome), pageIndex = 0)
    }

    private fun enqueueSelectedCatalogItems() {
        val toEnqueue = synchronized(uiLock) {
            val filtered = filteredCatalogItemsLocked()
            filtered.filter { it.id in selectedCatalogIds }
        }
        if (toEnqueue.isEmpty()) return
        val outcomes = toEnqueue.map(queueEngine::enqueueCatalogItem)
        handleEnqueueFeedback(outcomes, pageIndex = 0)
    }

    private fun enqueueFocusedCatalogItem() {
        val item = synchronized(uiLock) { focusedCatalogItemLocked() } ?: return
        val outcome = queueEngine.enqueueCatalogItem(item)
        handleEnqueueFeedback(listOf(outcome), pageIndex = 0)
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
                isSafGrant && v2 != null && location.startsWith("content://") -> {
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
        handleEnqueueFeedback(outcomes, pageIndex = 1)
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

    private fun handleEnqueueFeedback(outcomes: List<EnqueueOutcome>, pageIndex: Int) {
        val addedCount = outcomes.count { it is EnqueueOutcome.Added }
        val duplicateCount = outcomes.count { it is EnqueueOutcome.Duplicate }
        val unauthorizedCount = outcomes.count { it is EnqueueOutcome.Unauthorized }
        updateUi {
            when {
                addedCount > 0 -> {
                    val msg = "${t("msg.enqueued")} ($addedCount)"
                    appendLogLocked(UiSeverity.SUCCESS, msg)
                    if (pageIndex == 0 && duplicateCount > 0) {
                        downloadsBanner = UiBanner(msg, t("q.duplicateNotice"), UiSeverity.INFO)
                    }
                }
                duplicateCount > 0 -> {
                    appendLogLocked(UiSeverity.WARNING, t("q.duplicateNotice"))
                    if (pageIndex == 0) {
                        downloadsBanner = UiBanner(t("q.duplicateNotice"), "", UiSeverity.WARNING)
                    }
                }
                unauthorizedCount > 0 -> {
                    appendLogLocked(UiSeverity.ERROR, t("q.err.UNAUTHORIZED_CONTENT"))
                    if (pageIndex == 0) {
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
        val filteredItems = filteredCatalogItemsLocked()
        val focusedItem = focusedCatalogItemLocked()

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
                    id = ACTION_DL_REFRESH_SOURCES,
                    label = t("dl.refreshSources"),
                    iconName = "refresh",
                    enabled = !downloadsBusy && (sourceInput.isNotBlank() || savedSources.isNotEmpty()),
                ),
            ),
            nodes = buildList {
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
                                UiNode.ActionButtonRow(
                                    actions = listOf(
                                        UiAction(
                                            id = ACTION_DL_LOAD_SOURCE,
                                            label = t("dl.loadSource"),
                                            iconName = "download",
                                            enabled = !downloadsBusy && sourceInput.isNotBlank(),
                                        ),
                                        UiAction(
                                            id = ACTION_DL_SAVE_SOURCE,
                                            label = t("dl.saveSource"),
                                            iconName = "save",
                                            enabled = !downloadsBusy && sourceInput.isNotBlank(),
                                            payload = mapOf("style" to "secondary"),
                                        ),
                                        UiAction(
                                            id = ACTION_DL_CLEAR_CATALOG,
                                            label = t("dl.clearCatalog"),
                                            iconName = "clear",
                                            enabled = !downloadsBusy && catalogItems.isNotEmpty(),
                                            payload = mapOf("style" to "secondary"),
                                        ),
                                    ),
                                ),
                            )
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

                // 2. Link direto autorizado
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

                // 3. Catálogo autorizado, filtros e detalhes
                add(
                    UiNode.SectionHeader(
                        title = t("dl.catalogSection"),
                        subtitle = catalogOriginLabel.takeIf { it.isNotBlank() },
                    ),
                )
                if (catalogItems.isEmpty()) {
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
                        UiNode.TextFieldRow(
                            id = "dl.searchField",
                            actionId = ACTION_DL_SEARCH_INPUT,
                            label = t("dl.searchLabel"),
                            value = searchQuery,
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
                            id = "dl.typeChips",
                            actionId = ACTION_DL_TYPE_FILTER,
                            label = t("dl.typeFilterLabel"),
                            options = CatalogContentType.entries.map { UiChipOption("type.${it.name}", t("type.${it.name}")) },
                            selectedIds = setOf("type.${typeFilter.name}"),
                        ),
                    )

                    if (filteredItems.isEmpty()) {
                        add(
                            UiNode.EmptyState(
                                title = t("dl.noFilterMatchesTitle"),
                                body = t("dl.noFilterMatchesBody"),
                                iconName = "search",
                                action = UiAction(id = ACTION_DL_RESET_FILTERS, label = t("dl.resetFilters"), iconName = "clear"),
                            ),
                        )
                    } else {
                        val treeItems = filteredItems.map { item ->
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
                        val visibleSelected = selectedCatalogIds.intersect(filteredItems.mapTo(HashSet()) { it.id })
                        add(
                            UiNode.VirtualTreeViewerSlot(
                                id = "dl.catalogTree",
                                actionId = ACTION_DL_TREE_SELECT,
                                title = "${t("dl.catalogSection")} (${filteredItems.size}/${catalogItems.size})",
                                items = treeItems,
                                selectedPaths = visibleSelected,
                                searchQuery = treeFilterQuery,
                                multiSelect = true,
                            ),
                        )
                        add(
                            UiNode.ActionButtonRow(
                                actions = listOf(
                                    UiAction(
                                        id = ACTION_DL_ENQUEUE_SELECTED,
                                        label = "${t("dl.enqueueSelected")} (${visibleSelected.size})",
                                        iconName = "download",
                                        enabled = visibleSelected.isNotEmpty(),
                                    ),
                                    UiAction(
                                        id = ACTION_DL_ENQUEUE_FOCUSED,
                                        label = t("dl.enqueueFocused"),
                                        iconName = "save_alt",
                                        enabled = focusedItem != null,
                                        payload = mapOf("style" to "secondary"),
                                    ),
                                ),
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
                                            item.origin.ifBlank { catalogOriginLabel.ifBlank { "—" } },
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
                                    val hashLabel = item.verification?.let { "${it.algorithm.name}: ${it.hexDigest}" }
                                        ?: t("dl.hashNone")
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

                // 4. Fila compartilhada (prefixo disjunto p0.q.*) e Console
                addAll(buildTransferQueueNodes(prefix = "p0", queueItems = queueItems))
                add(
                    UiNode.LiveConsoleSlot(
                        id = "p0.log",
                        actionId = "",
                        title = t("log.title"),
                        statusLabel = t(if (downloadsBusy || anyActiveTransfer) "log.running" else "log.idle"),
                        isRunning = downloadsBusy || anyActiveTransfer,
                        lines = logs,
                        actions = if (logs.isNotEmpty()) {
                            listOf(UiAction("p0.log.clear", t("log.clear"), iconName = "clear", payload = mapOf("style" to "secondary")))
                        } else {
                            emptyList()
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
                        actions = if (logs.isNotEmpty()) {
                            listOf(UiAction("p1.log.clear", t("log.clear"), iconName = "clear", payload = mapOf("style" to "secondary")))
                        } else {
                            emptyList()
                        },
                    ),
                )
            },
        )
    }

    private fun buildTransferQueueNodes(prefix: String, queueItems: List<TransferQueueItem>): List<UiNode> = buildList {
        add(
            UiNode.SectionHeader(
                title = "${t("q.sectionTitle")} (${queueItems.size})",
            ),
        )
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
                    UiAction(
                        id = "$prefix.q.startAll",
                        label = t("q.startAll"),
                        iconName = "play",
                        enabled = hasStartable,
                    ),
                    UiAction(
                        id = "$prefix.q.pauseAll",
                        label = t("q.pauseAll"),
                        iconName = "pause",
                        enabled = hasActiveOrQueued,
                        payload = mapOf("style" to "secondary"),
                    ),
                    UiAction(
                        id = "$prefix.q.clearDone",
                        label = t("q.clearDone"),
                        iconName = "delete_sweep",
                        enabled = hasClearable,
                        payload = mapOf("style" to "secondary"),
                    ),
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
            add(
                UiNode.TextBlock(
                    text = t("q.err.${code.name}") + httpSuffix,
                    style = "small",
                    severity = UiSeverity.ERROR,
                ),
            )
        }

        if (item.status == TransferStatus.AWAITING_OVERWRITE) {
            add(
                UiNode.TextBlock(
                    text = t("q.overwritePrompt"),
                    style = "small",
                    severity = UiSeverity.WARNING,
                ),
            )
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
                        add(
                            UiAction(
                                "$prefix.q.exportSaf.${item.id}",
                                t("q.exportSaf"),
                                iconName = "export",
                                payload = mapOf("style" to "secondary"),
                            ),
                        )
                    }
                    add(
                        UiAction(
                            "$prefix.q.reverify.${item.id}",
                            t("q.reverify"),
                            iconName = "verified",
                            payload = mapOf("style" to "secondary"),
                        ),
                    )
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

    private fun filteredCatalogItemsLocked(): List<AuthorizedCatalogItem> {
        val term = searchQuery.trim()
        return catalogItems.filter { item ->
            val regionOk = regionFilter == CatalogRegion.ALL || item.region == regionFilter
            val typeOk = typeFilter == CatalogContentType.ALL || item.type == typeFilter
            val searchOk = term.isEmpty() ||
                item.title.contains(term, ignoreCase = true) ||
                item.titleId.contains(term, ignoreCase = true) ||
                item.contentId.contains(term, ignoreCase = true) ||
                item.fileName.contains(term, ignoreCase = true) ||
                item.origin.contains(term, ignoreCase = true)
            regionOk && typeOk && searchOk
        }
    }

    private fun focusedCatalogItemLocked(): AuthorizedCatalogItem? {
        val filtered = filteredCatalogItemsLocked()
        if (filtered.isEmpty()) return null
        return filtered.firstOrNull { it.id == focusedCatalogId }
            ?: filtered.firstOrNull { it.id in selectedCatalogIds }
            ?: filtered.first()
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
        logs = (logs + ConsoleLineItem(timestamp = stamp, level = level, message = message)).takeLast(50)
    }

    private suspend fun fetchBoundedManifest(url: String): RawUpdateManifestFetch {
        return httpClient.stream(
            url = url,
            headers = mapOf("Accept" to "application/xml, text/xml"),
            allowHttpsPromotion = false,
        ) { status, _, body ->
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

    private fun readBoundedStream(input: InputStream, maxBytes: Int): ByteArray {
        val out = ByteArrayOutputStream(minOf(maxBytes, 16 * 1024))
        val buf = ByteArray(16 * 1024)
        var total = 0
        while (true) {
            val n = input.read(buf)
            if (n < 0) break
            total += n
            if (total > maxBytes) throw IllegalArgumentException("Content exceeds size limit")
            out.write(buf, 0, n)
        }
        return out.toByteArray()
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
        const val PREF_LAST_SOURCE_INPUT = "downloads.last_source"
        const val PREF_LAST_TITLE_ID = "updates.last_title_id"
        const val PREF_LAST_LOCAL_VER = "updates.last_local_ver"

        const val ACTION_DL_PICK_LIST = "dl.pickList"
        const val ACTION_DL_REFRESH_SOURCES = "dl.refreshSources"
        const val ACTION_DL_SOURCE_INPUT = "dl.sourceInput"
        const val ACTION_DL_LOAD_SOURCE = "dl.loadSource"
        const val ACTION_DL_SAVE_SOURCE = "dl.saveSource"
        const val ACTION_DL_CLEAR_CATALOG = "dl.clearCatalog"
        const val ACTION_DL_SELECT_SAVED_SOURCE = "dl.selectSavedSource"
        const val ACTION_DL_SYNC_SELECTED_SOURCE = "dl.syncSelectedSource"
        const val ACTION_DL_REMOVE_SAVED_SOURCE = "dl.removeSavedSource"
        const val ACTION_DL_SEARCH_INPUT = "dl.searchInput"
        const val ACTION_DL_REGION_FILTER = "dl.regionFilter"
        const val ACTION_DL_TYPE_FILTER = "dl.typeFilter"
        const val ACTION_DL_RESET_FILTERS = "dl.resetFilters"
        const val ACTION_DL_TREE_SELECT = "dl.treeSelect"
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

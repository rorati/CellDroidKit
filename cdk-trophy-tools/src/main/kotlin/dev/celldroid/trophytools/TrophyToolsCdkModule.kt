package dev.celldroid.trophytools

import dev.celldroid.api.CellModule
import dev.celldroid.api.ConsoleLineItem
import dev.celldroid.api.HostServices
import dev.celldroid.api.ModuleScreenController
import dev.celldroid.api.ModuleScreenSpec
import dev.celldroid.api.ModuleServicesV2
import dev.celldroid.api.PagedModuleController
import dev.celldroid.api.UiBanner
import dev.celldroid.api.UiSeverity
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.drop
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import java.io.File
import java.io.IOException
import java.net.URI
import java.nio.file.Files
import java.text.SimpleDateFormat
import java.util.ArrayDeque
import java.util.Date
import java.util.Locale
import java.util.UUID

/**
 * Entrada oficial do módulo opcional `trophy-tools` (API 2).
 * Dedicado exclusivamente à inspeção, validação, tradução, edição de ícones e reconstrução
 * de projetos TRP e SFM próprios, sem modificar conquistas ou registros de desbloqueio de contas.
 */
class TrophyToolsCdkModule : CellModule {
    override val id: String = "trophy-tools"
    override val apiVersion: Int = 2

    override fun createScreen(host: HostServices, launchUri: String?): ModuleScreenController =
        TrophyToolsController(host, launchUri)
}

class TrophyToolsController(
    private val host: HostServices,
    launchUri: String? = null,
) : PagedModuleController {

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val servicesV2: ModuleServicesV2? = host as? ModuleServicesV2
    private val workRoot: File = File(host.storage.defaultOutputDir)
    private val sessionStagingDir: File = File(workRoot, ".trophy-staging-${UUID.randomUUID()}")

    private val undoStack = ArrayDeque<TrophyProject>()
    private val redoStack = ArrayDeque<TrophyProject>()

    private var project: TrophyProject? = null
    private var busy: Boolean = false
    private var statusMessage: String? = null
    private var banner: UiBanner? = null

    private var pathInput: String = launchUri.orEmpty()
    private var imagePathInput: String = ""
    private var discoveredFiles: List<File> = emptyList()

    private var activeLangId: String = TrophyLanguageCatalog.DEFAULT_LANG_ID
    private var addLangCandidate: String = "17"

    // Drafts da aba Projeto
    private var draftNpCommId: String = "NPWR00001_00"
    private var draftSetVersion: String = "01.00"
    private var draftParental: String = ""
    private var draftTitleName: String = ""
    private var draftTitleDetail: String = ""
    private var draftPadIds: Boolean = true
    private var draftBaseGroupExplicit: Boolean = false
    private var draftBaseGroupName: String = ""
    private var draftBaseGroupDetail: String = ""

    // Filtros e seleção da aba Troféus
    private var filterGrade: TrophyFilterKind = TrophyFilterKind.ALL
    private var filterGroupId: Int? = null
    private var trophiesTreeQuery: String = ""
    private var groupsTreeQuery: String = ""
    private var selectedTrophyIndex: Int = 0
    private var selectedGroupId: Int = 0

    // Rascunhos da aba Editor
    private var editorTarget: EditorTargetArea = EditorTargetArea.TROPHIES
    private var autoRenumberOnMutate: Boolean = true
    private var draftTrophyId: String = "0"
    private var draftTrophyGrade: TrophyGrade = TrophyGrade.BRONZE
    private var draftTrophyHidden: Boolean = false
    private var draftTrophyGroupId: Int = 0
    private var draftTrophyLinkPlatinum: Boolean = false
    private var draftTrophyName: String = ""
    private var draftTrophyDetail: String = ""
    private var draftNewTrophyName: String = ""
    private var draftNewTrophyDetail: String = ""
    private var draftNewTrophyGrade: TrophyGrade = TrophyGrade.BRONZE
    private var draftNewTrophyHidden: Boolean = false

    private var draftGroupName: String = ""
    private var draftGroupDetail: String = ""
    private var reassignGroupOnDelete: Boolean = true
    private var draftNewGroupName: String = ""
    private var draftNewGroupDetail: String = ""

    // Aba Exportar
    private var selectedExportNamesUpper: Set<String> = emptySet()
    private var exportTreeQuery: String = ""
    private var outputNameInput: String = "TROPHY-rebuilt.trp"
    private var allowOverwrite: Boolean = false
    private var comparePathInput: String = ""
    private var lastBuiltTrpPath: String? = null
    private var lastBackupPath: String? = null
    private var lastExtractedLabel: String? = null
    private var validationReport: TrophyValidationReport? = null
    private var comparisonReport: TrophyComparisonReport? = null
    private var logs: List<ConsoleLineItem> = emptyList()

    private val pageFlows: List<MutableStateFlow<ModuleScreenSpec>>

    init {
        val initialSpecs = renderAllPagesLocked()
        pageFlows = initialSpecs.map { MutableStateFlow(it) }

        scope.launch {
            host.localeTag.drop(1).collect {
                synchronized(this@TrophyToolsController) {
                    project?.let { p ->
                        validationReport = TrophyValidationAndDiff.validateProject(p, host.strings)
                    }
                    publishAllPagesLocked()
                }
            }
        }

        if (!launchUri.isNullOrBlank()) {
            triggerAsyncTask("project.openPath") { onProgress ->
                openFromPathOrUri(launchUri, onProgress)
            }
        }
    }

    override val pageTitles: List<String>
        get() = listOf(
            t("tab.project"),
            t("tab.trophies"),
            t("tab.editor"),
            t("tab.export"),
        )

    override val state: StateFlow<ModuleScreenSpec>
        get() = pageFlows[0].asStateFlow()

    override fun page(index: Int): StateFlow<ModuleScreenSpec> =
        pageFlows[index.coerceIn(0, pageFlows.lastIndex)].asStateFlow()

    override fun onPageSelected(index: Int) {
        // As 4 páginas permanecem pré-renderizadas e sincronizadas a cada mutação.
    }

    override fun onDispose() {
        scope.cancel()
        runCatching {
            if (sessionStagingDir.exists()) {
                sessionStagingDir.deleteRecursively()
            }
        }
    }

    private fun t(key: String, vararg args: Any): String = host.strings.get(key, *args)

    @Synchronized
    override fun onAction(actionId: String, payload: Map<String, String>) {
        if (!scope.isActive) return
        if (busy) return

        val rawValue = payload["value"].orEmpty()
        val optionId = payload["optionId"] ?: payload["selected"]
        val checked = payload["checked"]?.toBooleanStrictOrNull()
            ?: rawValue.toBooleanStrictOrNull()

        try {
            when (actionId) {
                // ---- Campos de digitação síncronos (sem trim durante digitação!) ----
                "project.pathInput" -> {
                    pathInput = rawValue
                    publishAllPagesLocked()
                }
                "project.imagePathInput", "editor.fieldImagePath" -> {
                    imagePathInput = rawValue
                    publishAllPagesLocked()
                }
                "project.metaNpCommId" -> {
                    draftNpCommId = rawValue
                    publishAllPagesLocked()
                }
                "project.metaSetVersion" -> {
                    draftSetVersion = rawValue
                    publishAllPagesLocked()
                }
                "project.metaParental" -> {
                    draftParental = rawValue
                    publishAllPagesLocked()
                }
                "project.metaTitleName" -> {
                    draftTitleName = rawValue
                    publishAllPagesLocked()
                }
                "project.metaTitleDetail" -> {
                    draftTitleDetail = rawValue
                    publishAllPagesLocked()
                }
                "project.togglePadIds" -> {
                    draftPadIds = checked ?: !draftPadIds
                    publishAllPagesLocked()
                }
                "project.toggleBaseGroup" -> {
                    draftBaseGroupExplicit = checked ?: !draftBaseGroupExplicit
                    publishAllPagesLocked()
                }
                "project.metaBaseGroupName" -> {
                    draftBaseGroupName = rawValue
                    publishAllPagesLocked()
                }
                "project.metaBaseGroupDetail" -> {
                    draftBaseGroupDetail = rawValue
                    publishAllPagesLocked()
                }
                "project.selectAddLangCandidate" -> {
                    optionId?.takeIf { it.isNotBlank() }?.let { addLangCandidate = it }
                    publishAllPagesLocked()
                }

                // ---- Seleção de idioma unificada ----
                "project.selectLang", "trophies.selectLang", "editor.selectLang" -> {
                    val nextLang = optionId?.takeIf { it.isNotBlank() } ?: return
                    val p = project ?: return
                    val validLangs = setOf(TrophyLanguageCatalog.DEFAULT_LANG_ID) + p.availableLanguages
                    if (nextLang in validLangs) {
                        activeLangId = nextLang
                        syncDraftsFromProjectLocked(resetNewInputs = false)
                        publishAllPagesLocked()
                    }
                }

                // ---- Filtros e seleção na aba Troféus ----
                "trophies.filterGrade" -> {
                    filterGrade = TrophyFilterKind.fromId(optionId)
                    publishAllPagesLocked()
                }
                "trophies.filterGroup" -> {
                    filterGroupId = if (optionId == null || optionId == "ALL") null else optionId.toIntOrNull()
                    publishAllPagesLocked()
                }
                "trophies.selectGroupTree" -> {
                    groupsTreeQuery = payload["query"].orEmpty()
                    val clicked = payload["path"].orEmpty()
                    if (clicked.isNotBlank() && clicked != "*") {
                        clicked.toIntOrNull()?.let { gid ->
                            selectedGroupId = gid
                            syncGroupDraftLocked()
                        }
                    }
                    publishAllPagesLocked()
                }
                "trophies.selectTrophyTree" -> {
                    trophiesTreeQuery = payload["query"].orEmpty()
                    val clicked = payload["path"].orEmpty()
                    if (clicked.isNotBlank() && clicked != "*") {
                        clicked.toIntOrNull()?.let { idx ->
                            val p = project
                            if (p != null && idx in p.trophies.indices) {
                                selectedTrophyIndex = idx
                                syncTrophyDraftLocked()
                            }
                        }
                    }
                    publishAllPagesLocked()
                }

                // ---- Seleção na lista de arquivos descobertos ----
                "project.selectDiscovered" -> {
                    val clicked = payload["path"].orEmpty()
                    if (clicked.isNotBlank() && clicked != "*") {
                        pathInput = clicked
                        publishAllPagesLocked()
                    }
                }

                // ---- Controles síncronos do Editor ----
                "editor.selectTarget" -> {
                    editorTarget = EditorTargetArea.fromId(optionId)
                    publishAllPagesLocked()
                }
                "editor.toggleAutoRenumber" -> {
                    autoRenumberOnMutate = checked ?: !autoRenumberOnMutate
                    publishAllPagesLocked()
                }
                "editor.navPrev" -> {
                    val p = project ?: return
                    if (selectedTrophyIndex > 0) {
                        selectedTrophyIndex = (selectedTrophyIndex - 1).coerceIn(0, p.trophies.lastIndex)
                        syncTrophyDraftLocked()
                        publishAllPagesLocked()
                    }
                }
                "editor.navNext" -> {
                    val p = project ?: return
                    if (selectedTrophyIndex < p.trophies.lastIndex) {
                        selectedTrophyIndex = (selectedTrophyIndex + 1).coerceIn(0, p.trophies.lastIndex)
                        syncTrophyDraftLocked()
                        publishAllPagesLocked()
                    }
                }
                "editor.fieldTrophyId" -> {
                    draftTrophyId = rawValue
                    publishAllPagesLocked()
                }
                "editor.selectTrophyGrade" -> {
                    TrophyGrade.fromCode(optionId)?.let { draftTrophyGrade = it }
                    publishAllPagesLocked()
                }
                "editor.toggleTrophyHidden" -> {
                    draftTrophyHidden = checked ?: !draftTrophyHidden
                    publishAllPagesLocked()
                }
                "editor.selectTrophyGroup" -> {
                    optionId?.toIntOrNull()?.let { draftTrophyGroupId = it }
                    publishAllPagesLocked()
                }
                "editor.toggleLinkPlatinum" -> {
                    draftTrophyLinkPlatinum = checked ?: !draftTrophyLinkPlatinum
                    publishAllPagesLocked()
                }
                "editor.fieldTrophyName" -> {
                    draftTrophyName = rawValue
                    publishAllPagesLocked()
                }
                "editor.fieldTrophyDetail" -> {
                    draftTrophyDetail = rawValue
                    publishAllPagesLocked()
                }
                "editor.fieldNewTrophyName" -> {
                    draftNewTrophyName = rawValue
                    publishAllPagesLocked()
                }
                "editor.fieldNewTrophyDetail" -> {
                    draftNewTrophyDetail = rawValue
                    publishAllPagesLocked()
                }
                "editor.selectNewTrophyGrade" -> {
                    TrophyGrade.fromCode(optionId)?.let { draftNewTrophyGrade = it }
                    publishAllPagesLocked()
                }
                "editor.toggleNewTrophyHidden" -> {
                    draftNewTrophyHidden = checked ?: !draftNewTrophyHidden
                    publishAllPagesLocked()
                }
                "editor.selectEditGroup" -> {
                    optionId?.toIntOrNull()?.let { gid ->
                        selectedGroupId = gid
                        syncGroupDraftLocked()
                        publishAllPagesLocked()
                    }
                }
                "editor.fieldGroupName" -> {
                    draftGroupName = rawValue
                    publishAllPagesLocked()
                }
                "editor.fieldGroupDetail" -> {
                    draftGroupDetail = rawValue
                    publishAllPagesLocked()
                }
                "editor.toggleReassignGroup" -> {
                    reassignGroupOnDelete = checked ?: !reassignGroupOnDelete
                    publishAllPagesLocked()
                }
                "editor.fieldNewGroupName" -> {
                    draftNewGroupName = rawValue
                    publishAllPagesLocked()
                }
                "editor.fieldNewGroupDetail" -> {
                    draftNewGroupDetail = rawValue
                    publishAllPagesLocked()
                }

                // ---- Controles síncronos da aba Exportar ----
                "export.selectEntriesTree" -> {
                    exportTreeQuery = payload["query"].orEmpty()
                    val selectedRaw = payload["selected"].orEmpty()
                    selectedExportNamesUpper = selectedRaw.split(',')
                        .map { it.trim().uppercase(Locale.ROOT) }
                        .filter { it.isNotEmpty() }
                        .toCollection(LinkedHashSet())
                    publishAllPagesLocked()
                }
                "export.fieldOutputName" -> {
                    outputNameInput = rawValue
                    publishAllPagesLocked()
                }
                "export.toggleOverwrite" -> {
                    allowOverwrite = checked ?: !allowOverwrite
                    publishAllPagesLocked()
                }
                "export.fieldComparePath" -> {
                    comparePathInput = rawValue
                    publishAllPagesLocked()
                }

                // ---- Histórico Desfazer / Refazer ----
                "history.undo" -> performUndoLocked()
                "history.redo" -> performRedoLocked()

                // ---- Mutações síncronas do modelo ----
                "project.newBlank" -> createBlankProjectLocked()
                "project.applyMeta" -> applyProjectMetadataLocked()
                "project.addLanguage" -> addLanguageLocked()
                "project.removeLanguage" -> removeActiveLanguageLocked()
                "project.generateIcon0" -> generateDefaultBannerLocked(groupId = 0)
                "project.resizeIcon0" -> resizeBannerPngLocked(groupId = 0)

                "editor.applyTrophy" -> applySelectedTrophyEditsLocked()
                "editor.moveUp" -> moveSelectedTrophyLocked(delta = -1)
                "editor.moveDown" -> moveSelectedTrophyLocked(delta = 1)
                "editor.renumberNow" -> renumberAllTrophiesLocked()
                "editor.deleteTrophy" -> deleteSelectedTrophyLocked()
                "editor.addTrophy" -> addNewTrophyLocked()
                "editor.generateTrophyPng" -> generateSelectedTrophyIconLocked()
                "editor.resizeTrophyPng" -> resizeSelectedTrophyIconLocked()

                "editor.applyGroup" -> applySelectedGroupEditsLocked()
                "editor.groupMoveUp" -> moveSelectedGroupLocked(delta = -1)
                "editor.groupMoveDown" -> moveSelectedGroupLocked(delta = 1)
                "editor.deleteGroup" -> deleteSelectedGroupLocked()
                "editor.addGroup" -> addNewGroupLocked()
                "editor.generateGroupPng" -> generateDefaultBannerLocked(groupId = selectedGroupId)
                "editor.resizeGroupPng" -> resizeBannerPngLocked(groupId = selectedGroupId)

                // ---- Operações de I/O assíncronas com progresso ----
                "project.discover" -> triggerAsyncTask("project.discover") { _ ->
                    discoverWorkingFiles()
                }
                "project.pickFile" -> triggerAsyncTask("project.pickFile") { onProgress ->
                    val docs = servicesV2?.documents
                        ?: throw IllegalStateException("SAF indisponível neste ambiente")
                    val uri = docs.pick(directory = false) ?: return@triggerAsyncTask
                    synchronized(this@TrophyToolsController) { pathInput = uri }
                    openFromPathOrUri(uri, onProgress)
                }
                "project.openPath" -> {
                    val target = pathInput.trim()
                    require(target.isNotEmpty()) { t("err.pathEmpty") }
                    triggerAsyncTask("project.openPath") { onProgress ->
                        openFromPathOrUri(target, onProgress)
                    }
                }
                "project.pickIcon0" -> triggerAsyncTask("project.pickIcon0") { _ ->
                    val bytes = pickPngFromSaf() ?: return@triggerAsyncTask
                    applyImportedBannerBytes(groupId = 0, bytes = bytes)
                }
                "project.loadIcon0Path" -> {
                    val target = imagePathInput.trim()
                    require(target.isNotEmpty()) { t("err.pathEmpty") }
                    triggerAsyncTask("project.loadIcon0Path") { _ ->
                        val bytes = readLocalOrUriBytes(target, PngTools.MAX_PNG_BYTES)
                        applyImportedBannerBytes(groupId = 0, bytes = bytes)
                    }
                }
                "editor.pickTrophyPng" -> triggerAsyncTask("editor.pickTrophyPng") { _ ->
                    val bytes = pickPngFromSaf() ?: return@triggerAsyncTask
                    applyImportedTrophyIconBytes(bytes)
                }
                "editor.loadTrophyPngPath" -> {
                    val target = imagePathInput.trim()
                    require(target.isNotEmpty()) { t("err.pathEmpty") }
                    triggerAsyncTask("editor.loadTrophyPngPath") { _ ->
                        val bytes = readLocalOrUriBytes(target, PngTools.MAX_PNG_BYTES)
                        applyImportedTrophyIconBytes(bytes)
                    }
                }
                "editor.pickGroupPng" -> {
                    val gid = selectedGroupId
                    triggerAsyncTask("editor.pickGroupPng") { _ ->
                        val bytes = pickPngFromSaf() ?: return@triggerAsyncTask
                        applyImportedBannerBytes(groupId = gid, bytes = bytes)
                    }
                }
                "editor.loadGroupPngPath" -> {
                    val gid = selectedGroupId
                    val target = imagePathInput.trim()
                    require(target.isNotEmpty()) { t("err.pathEmpty") }
                    triggerAsyncTask("editor.loadGroupPngPath") { _ ->
                        val bytes = readLocalOrUriBytes(target, PngTools.MAX_PNG_BYTES)
                        applyImportedBannerBytes(groupId = gid, bytes = bytes)
                    }
                }
                "export.extractSelectedLocal" -> {
                    val current = requireProjectLocked()
                    val selection = selectedExportNamesUpper.toSet()
                    require(selection.isNotEmpty()) { "Nenhuma entrada selecionada" }
                    triggerAsyncTask("export.extractSelectedLocal") { onProgress ->
                        extractLocal(current, selection, onProgress)
                    }
                }
                "export.extractAllLocal" -> {
                    val current = requireProjectLocked()
                    triggerAsyncTask("export.extractAllLocal") { onProgress ->
                        extractLocal(current, null, onProgress)
                    }
                }
                "export.extractSelectedSaf" -> {
                    val current = requireProjectLocked()
                    val selection = selectedExportNamesUpper.toSet()
                    require(selection.isNotEmpty()) { "Nenhuma entrada selecionada" }
                    triggerAsyncTask("export.extractSelectedSaf") { onProgress ->
                        extractSaf(current, selection, onProgress)
                    }
                }
                "export.extractAllSaf" -> {
                    val current = requireProjectLocked()
                    triggerAsyncTask("export.extractAllSaf") { onProgress ->
                        extractSaf(current, null, onProgress)
                    }
                }
                "export.buildNewTrp" -> {
                    val current = requireProjectLocked()
                    val report = TrophyValidationAndDiff.validateProject(current, host.strings)
                    validationReport = report
                    require(report.canBuild) { t("err.validationBlocked") }
                    val outTarget = outputNameInput.trim()
                    require(outTarget.isNotEmpty()) { t("err.pathEmpty") }
                    val overwrite = allowOverwrite
                    triggerAsyncTask("export.buildNewTrp") { onProgress ->
                        buildAndVerifyLocalTrp(current, outTarget, overwrite, onProgress)
                    }
                }
                "export.exportTrpSaf" -> {
                    val current = requireProjectLocked()
                    val report = TrophyValidationAndDiff.validateProject(current, host.strings)
                    validationReport = report
                    require(report.canBuild) { t("err.validationBlocked") }
                    val desiredName = File(outputNameInput.trim().ifEmpty { "TROPHY-rebuilt.trp" }).name
                        .let { if (it.endsWith(".trp", ignoreCase = true)) it else "$it.trp" }
                    triggerAsyncTask("export.exportTrpSaf") { onProgress ->
                        exportTrpViaSaf(current, desiredName, onProgress)
                    }
                }
                "export.pickCompareTrp" -> triggerAsyncTask("export.pickCompareTrp") { onProgress ->
                    val docs = servicesV2?.documents
                        ?: throw IllegalStateException("SAF indisponível neste ambiente")
                    val uri = docs.pick(directory = false) ?: return@triggerAsyncTask
                    val current = synchronized(this@TrophyToolsController) {
                        comparePathInput = uri
                        requireProjectLocked()
                    }
                    compareAgainstPathOrUri(current, uri, onProgress)
                }
                "export.reopenCompare" -> {
                    val current = requireProjectLocked()
                    val target = comparePathInput.trim().ifEmpty { lastBuiltTrpPath.orEmpty() }
                    require(target.isNotEmpty()) { t("err.pathEmpty") }
                    triggerAsyncTask("export.reopenCompare") { onProgress ->
                        compareAgainstPathOrUri(current, target, onProgress)
                    }
                }
            }
        } catch (_: TrophyAccountFileForbiddenException) {
            recordFailureLocked(actionId, t("err.accountForbidden"))
        } catch (err: Throwable) {
            recordFailureLocked(actionId, err.message ?: err::class.simpleName.orEmpty())
        }
    }

    // ------------------------------------------------------------------ Mutações em memória

    private fun requireProjectLocked(): TrophyProject =
        project ?: throw IllegalStateException(t("err.noProject"))

    private fun commitProjectMutationLocked(actionLabelKey: String, updated: TrophyProject) {
        val previous = project
        if (previous != null && previous != updated) {
            undoStack.addLast(previous)
            while (undoStack.size > 30) undoStack.removeFirst()
            redoStack.clear()
        }
        project = updated
        if (activeLangId != TrophyLanguageCatalog.DEFAULT_LANG_ID && activeLangId !in updated.availableLanguages) {
            activeLangId = TrophyLanguageCatalog.DEFAULT_LANG_ID
        }
        selectedTrophyIndex = selectedTrophyIndex.coerceIn(0, (updated.trophies.size - 1).coerceAtLeast(0))
        if (selectedGroupId != 0 && updated.groups.none { it.id == selectedGroupId }) {
            selectedGroupId = 0
        }
        banner = null
        comparisonReport = null
        validationReport = TrophyValidationAndDiff.validateProject(updated, host.strings)
        refreshExportSelectionLocked(updated, selectAllIfEmpty = false)
        syncDraftsFromProjectLocked(resetNewInputs = false)
        appendLogLocked(UiSeverity.SUCCESS, "${labelOrKey(actionLabelKey)} · ${t("status.done")}")
        publishAllPagesLocked()
    }

    private fun createBlankProjectLocked() {
        val blank = TrophyProject.createBlankOwnProject(
            titleName = t("project.defaultTitleName"),
            titleDetail = t("project.defaultTitleDetail"),
            firstTrophyName = t("project.defaultFirstTrophyName"),
            firstTrophyDetail = t("project.defaultFirstTrophyDetail"),
        )
        installLoadedProjectLocked("project.newBlank", blank, suggestedOutputName = "TROPHY-custom.trp")
    }

    private fun installLoadedProjectLocked(
        actionKey: String,
        loaded: TrophyProject,
        suggestedOutputName: String,
    ) {
        undoStack.clear()
        redoStack.clear()
        project = loaded
        activeLangId = TrophyLanguageCatalog.DEFAULT_LANG_ID
        filterGrade = TrophyFilterKind.ALL
        filterGroupId = null
        selectedTrophyIndex = 0
        selectedGroupId = 0
        banner = null
        comparisonReport = null
        validationReport = TrophyValidationAndDiff.validateProject(loaded, host.strings)
        outputNameInput = suggestedOutputName
        refreshExportSelectionLocked(loaded, selectAllIfEmpty = true)
        syncDraftsFromProjectLocked(resetNewInputs = true)
        appendLogLocked(UiSeverity.SUCCESS, "${labelOrKey(actionKey)} · ${loaded.sourceName}")
        publishAllPagesLocked()
    }

    private fun performUndoLocked() {
        val current = project ?: return
        if (undoStack.isEmpty()) return
        val restored = undoStack.removeLast()
        redoStack.addLast(current)
        project = restored
        if (activeLangId != TrophyLanguageCatalog.DEFAULT_LANG_ID && activeLangId !in restored.availableLanguages) {
            activeLangId = TrophyLanguageCatalog.DEFAULT_LANG_ID
        }
        selectedTrophyIndex = selectedTrophyIndex.coerceIn(0, (restored.trophies.size - 1).coerceAtLeast(0))
        if (selectedGroupId != 0 && restored.groups.none { it.id == selectedGroupId }) {
            selectedGroupId = 0
        }
        banner = null
        comparisonReport = null
        validationReport = TrophyValidationAndDiff.validateProject(restored, host.strings)
        refreshExportSelectionLocked(restored, selectAllIfEmpty = false)
        syncDraftsFromProjectLocked(resetNewInputs = false)
        appendLogLocked(UiSeverity.INFO, t("history.undo"))
        publishAllPagesLocked()
    }

    private fun performRedoLocked() {
        val current = project ?: return
        if (redoStack.isEmpty()) return
        val restored = redoStack.removeLast()
        undoStack.addLast(current)
        project = restored
        selectedTrophyIndex = selectedTrophyIndex.coerceIn(0, (restored.trophies.size - 1).coerceAtLeast(0))
        if (selectedGroupId != 0 && restored.groups.none { it.id == selectedGroupId }) {
            selectedGroupId = 0
        }
        banner = null
        comparisonReport = null
        validationReport = TrophyValidationAndDiff.validateProject(restored, host.strings)
        refreshExportSelectionLocked(restored, selectAllIfEmpty = false)
        syncDraftsFromProjectLocked(resetNewInputs = false)
        appendLogLocked(UiSeverity.INFO, t("history.redo"))
        publishAllPagesLocked()
    }

    private fun applyProjectMetadataLocked() {
        val current = requireProjectLocked()
        if (current.readOnlySignedConfig) throw IllegalStateException(t("err.readOnlySigned"))
        val np = draftNpCommId.trim().uppercase(Locale.ROOT)
        require(TrophyValidationAndDiff.isValidNpCommId(np)) { t("audit.npcommid.invalid", np) }
        val ver = draftSetVersion.trim()
        require(TrophyValidationAndDiff.isValidSetVersion(ver)) { t("audit.setver.invalid", ver) }
        val titleTrimmed = draftTitleName.trim()
        require(titleTrimmed.isNotEmpty()) { t("err.textEmpty") }
        require(titleTrimmed.toByteArray(Charsets.UTF_8).size <= TrophyValidationAndDiff.MAX_TITLE_UTF8_BYTES) {
            t(
                "err.textTooLong",
                titleTrimmed.toByteArray(Charsets.UTF_8).size,
                TrophyValidationAndDiff.MAX_TITLE_UTF8_BYTES,
            )
        }
        val detailTrimmed = draftTitleDetail.trim()
        require(detailTrimmed.toByteArray(Charsets.UTF_8).size <= TrophyValidationAndDiff.MAX_DESCR_UTF8_BYTES) {
            t(
                "err.textTooLong",
                detailTrimmed.toByteArray(Charsets.UTF_8).size,
                TrophyValidationAndDiff.MAX_DESCR_UTF8_BYTES,
            )
        }

        var next = current
            .withMetadata(
                npCommId = np,
                trophySetVersion = ver,
                parentalLevel = draftParental.trim().ifEmpty { null },
                padIdsToThreeDigits = draftPadIds,
            )
            .withTitle(activeLangId, titleTrimmed, detailTrimmed)

        next = if (draftBaseGroupExplicit) {
            next.withBaseGroup(
                explicit = true,
                langId = activeLangId,
                name = draftBaseGroupName.trim().ifEmpty { titleTrimmed },
                detail = draftBaseGroupDetail.trim(),
            )
        } else {
            next.copy(baseGroupExplicit = false)
        }
        commitProjectMutationLocked("project.saveMeta", next)
    }

    private fun addLanguageLocked() {
        val current = requireProjectLocked()
        if (current.readOnlySignedConfig) throw IllegalStateException(t("err.readOnlySigned"))
        val availableToAdd = TrophyLanguageCatalog.KNOWN_LANGUAGES
            .map { it.code }
            .filter { it !in current.availableLanguages }
        val codeToAdd = addLangCandidate.takeIf { it in availableToAdd }
            ?: availableToAdd.firstOrNull()
            ?: return
        val next = current.addLanguage(codeToAdd)
        activeLangId = codeToAdd
        commitProjectMutationLocked("project.addLanguage", next)
    }

    private fun removeActiveLanguageLocked() {
        val current = requireProjectLocked()
        if (current.readOnlySignedConfig) throw IllegalStateException(t("err.readOnlySigned"))
        if (activeLangId == TrophyLanguageCatalog.DEFAULT_LANG_ID) return
        val removedLang = activeLangId
        activeLangId = TrophyLanguageCatalog.DEFAULT_LANG_ID
        val next = current.removeLanguage(removedLang)
        commitProjectMutationLocked("project.removeLanguage", next)
    }

    private fun applySelectedTrophyEditsLocked() {
        val current = requireProjectLocked()
        if (current.readOnlySignedConfig) throw IllegalStateException(t("err.readOnlySigned"))
        val idx = selectedTrophyIndex.coerceIn(0, current.trophies.lastIndex)
        val parsedId = draftTrophyId.trim().toIntOrNull()
            ?: throw IllegalArgumentException(t("err.idInvalid"))
        require(parsedId in 0..TrophyValidationAndDiff.MAX_TROPHY_ID) { t("err.idInvalid") }
        val trimmedName = draftTrophyName.trim()
        require(trimmedName.isNotEmpty()) { t("err.textEmpty") }
        val nameBytes = trimmedName.toByteArray(Charsets.UTF_8).size
        require(nameBytes <= TrophyValidationAndDiff.MAX_TITLE_UTF8_BYTES) {
            t("err.textTooLong", nameBytes, TrophyValidationAndDiff.MAX_TITLE_UTF8_BYTES)
        }
        val trimmedDetail = draftTrophyDetail.trim()
        val detailBytes = trimmedDetail.toByteArray(Charsets.UTF_8).size
        require(detailBytes <= TrophyValidationAndDiff.MAX_DESCR_UTF8_BYTES) {
            t("err.textTooLong", detailBytes, TrophyValidationAndDiff.MAX_DESCR_UTF8_BYTES)
        }

        val platTargetId = if (draftTrophyLinkPlatinum && draftTrophyGrade != TrophyGrade.PLATINUM) {
            current.trophies.withIndex()
                .firstOrNull { (i, tr) -> i != idx && tr.grade == TrophyGrade.PLATINUM }
                ?.value?.id
        } else {
            null
        }

        val next = current.updateTrophyAt(
            index = idx,
            id = parsedId,
            grade = draftTrophyGrade,
            hidden = draftTrophyHidden,
            groupId = draftTrophyGroupId,
            platinumLinkId = platTargetId,
            langId = activeLangId,
            name = trimmedName,
            detail = trimmedDetail,
        )
        commitProjectMutationLocked("editor.applyTrophy", next)
    }

    private fun moveSelectedTrophyLocked(delta: Int) {
        val current = requireProjectLocked()
        if (current.readOnlySignedConfig) throw IllegalStateException(t("err.readOnlySigned"))
        val idx = selectedTrophyIndex.coerceIn(0, current.trophies.lastIndex)
        val target = (idx + delta).coerceIn(0, current.trophies.lastIndex)
        if (target == idx) return
        val next = current.moveTrophy(idx, delta, renumberIds = autoRenumberOnMutate)
        selectedTrophyIndex = target
        commitProjectMutationLocked(if (delta < 0) "editor.moveUp" else "editor.moveDown", next)
    }

    private fun renumberAllTrophiesLocked() {
        val current = requireProjectLocked()
        if (current.readOnlySignedConfig) throw IllegalStateException(t("err.readOnlySigned"))
        val next = current.renumberTrophiesContiguous()
        commitProjectMutationLocked("editor.renumberNow", next)
    }

    private fun deleteSelectedTrophyLocked() {
        val current = requireProjectLocked()
        if (current.readOnlySignedConfig) throw IllegalStateException(t("err.readOnlySigned"))
        val idx = selectedTrophyIndex.coerceIn(0, current.trophies.lastIndex)
        val next = current.removeTrophyAt(idx, renumberIds = autoRenumberOnMutate)
        selectedTrophyIndex = idx.coerceAtMost(next.trophies.lastIndex)
        commitProjectMutationLocked("editor.deleteTrophy", next)
    }

    private fun addNewTrophyLocked() {
        val current = requireProjectLocked()
        if (current.readOnlySignedConfig) throw IllegalStateException(t("err.readOnlySigned"))
        val nextNumber = current.trophies.size + 1
        val name = draftNewTrophyName.trim().ifEmpty { t("editor.newTrophyDefaultName", nextNumber) }
        val detail = draftNewTrophyDetail.trim().ifEmpty { t("editor.newTrophyDefaultDetail", nextNumber) }
        val targetGid = if (draftTrophyGroupId == 0 || current.groups.any { it.id == draftTrophyGroupId }) {
            draftTrophyGroupId
        } else {
            0
        }
        val hasPlatinum = current.platinumCount > 0
        val effectiveGrade = if (draftNewTrophyGrade == TrophyGrade.PLATINUM && hasPlatinum) {
            TrophyGrade.GOLD
        } else {
            draftNewTrophyGrade
        }
        val next = current.addTrophy(
            name = name,
            detail = detail,
            grade = effectiveGrade,
            hidden = draftNewTrophyHidden,
            groupId = targetGid,
            linkToPlatinum = hasPlatinum && effectiveGrade != TrophyGrade.PLATINUM,
        )
        selectedTrophyIndex = next.trophies.lastIndex
        draftNewTrophyName = ""
        draftNewTrophyDetail = ""
        commitProjectMutationLocked("editor.addTrophyBtn", next)
    }

    private fun applySelectedGroupEditsLocked() {
        val current = requireProjectLocked()
        if (current.readOnlySignedConfig) throw IllegalStateException(t("err.readOnlySigned"))
        val name = draftGroupName.trim()
        require(name.isNotEmpty()) { t("err.textEmpty") }
        require(name.toByteArray(Charsets.UTF_8).size <= TrophyValidationAndDiff.MAX_TITLE_UTF8_BYTES) {
            t("err.textTooLong", name.toByteArray(Charsets.UTF_8).size, TrophyValidationAndDiff.MAX_TITLE_UTF8_BYTES)
        }
        val detail = draftGroupDetail.trim()
        require(detail.toByteArray(Charsets.UTF_8).size <= TrophyValidationAndDiff.MAX_DESCR_UTF8_BYTES) {
            t("err.textTooLong", detail.toByteArray(Charsets.UTF_8).size, TrophyValidationAndDiff.MAX_DESCR_UTF8_BYTES)
        }
        val next = current.updateGroup(selectedGroupId, activeLangId, name, detail)
        commitProjectMutationLocked("editor.applyGroup", next)
    }

    private fun moveSelectedGroupLocked(delta: Int) {
        val current = requireProjectLocked()
        if (current.readOnlySignedConfig) throw IllegalStateException(t("err.readOnlySigned"))
        if (selectedGroupId <= 0) return
        val next = current.moveGroup(selectedGroupId, delta)
        commitProjectMutationLocked(if (delta < 0) "editor.groupMoveUp" else "editor.groupMoveDown", next)
    }

    private fun deleteSelectedGroupLocked() {
        val current = requireProjectLocked()
        if (current.readOnlySignedConfig) throw IllegalStateException(t("err.readOnlySigned"))
        require(selectedGroupId > 0) { "O grupo base (000) não pode ser excluído" }
        val next = current.removeGroup(selectedGroupId, reassignTrophiesToBase = reassignGroupOnDelete)
        selectedGroupId = 0
        commitProjectMutationLocked("editor.deleteGroup", next)
    }

    private fun addNewGroupLocked() {
        val current = requireProjectLocked()
        if (current.readOnlySignedConfig) throw IllegalStateException(t("err.readOnlySigned"))
        val nextNum = current.groups.size + 1
        val name = draftNewGroupName.trim().ifEmpty { t("editor.newGroupDefaultName", nextNum) }
        val detail = draftNewGroupDetail.trim().ifEmpty { t("editor.newGroupDefaultDetail", nextNum) }
        val next = current.addGroup(name = name, detail = detail)
        selectedGroupId = next.groups.last().id
        draftNewGroupName = ""
        draftNewGroupDetail = ""
        commitProjectMutationLocked("editor.addGroupBtn", next)
    }

    private fun generateDefaultBannerLocked(groupId: Int) {
        val current = requireProjectLocked()
        val rgb = if (groupId <= 0) 0x2B5B84 else 0x3D6B58
        val png = PngTools.generateBannerPng(PngTools.RECOMMENDED_ICON0_WIDTH, PngTools.RECOMMENDED_ICON0_HEIGHT, rgb)
        val next = if (groupId <= 0) current.withIcon0(png) else current.withGroupIcon(groupId, png)
        commitProjectMutationLocked(if (groupId <= 0) "project.generateIcon0" else "editor.generateGroupPng", next)
    }

    private fun resizeBannerPngLocked(groupId: Int) {
        val current = requireProjectLocked()
        val src = (if (groupId <= 0) current.icon0Bytes else current.groupIcons[groupId])
            ?: throw IllegalStateException(t("err.pngResizeUnsupported"))
        val resized = resizePngWithFallback(
            bytes = src,
            targetWidth = PngTools.RECOMMENDED_ICON0_WIDTH,
            targetHeight = PngTools.RECOMMENDED_ICON0_HEIGHT,
            crop = true,
        )
        val next = if (groupId <= 0) current.withIcon0(resized) else current.withGroupIcon(groupId, resized)
        commitProjectMutationLocked(if (groupId <= 0) "project.resizeIcon0" else "editor.resizeGroupPng", next)
    }

    private fun generateSelectedTrophyIconLocked() {
        val current = requireProjectLocked()
        val entry = current.trophies.getOrNull(selectedTrophyIndex) ?: return
        val png = PngTools.generateTrophyIconPng(
            PngTools.RECOMMENDED_TROPHY_WIDTH,
            PngTools.RECOMMENDED_TROPHY_HEIGHT,
            entry.grade.accentRgb,
        )
        val next = current.withTrophyIcon(entry.id, png)
        commitProjectMutationLocked("editor.generateTrophyPng", next)
    }

    private fun resizeSelectedTrophyIconLocked() {
        val current = requireProjectLocked()
        val entry = current.trophies.getOrNull(selectedTrophyIndex) ?: return
        val src = current.trophyIcons[entry.id] ?: throw IllegalStateException(t("err.pngResizeUnsupported"))
        val resized = resizePngWithFallback(
            bytes = src,
            targetWidth = PngTools.RECOMMENDED_TROPHY_WIDTH,
            targetHeight = PngTools.RECOMMENDED_TROPHY_HEIGHT,
            crop = true,
        )
        val next = current.withTrophyIcon(entry.id, resized)
        commitProjectMutationLocked("editor.resizeTrophyPng", next)
    }

    private fun resizePngWithFallback(
        bytes: ByteArray,
        targetWidth: Int,
        targetHeight: Int,
        crop: Boolean,
    ): ByteArray {
        val viaHost = servicesV2?.let { svc ->
            runCatching { svc.resizePng(bytes, targetWidth, targetHeight, crop) }.getOrNull()
        }?.takeIf { PngTools.validate(it).valid }
        if (viaHost != null) return viaHost

        val viaJvm = PngTools.resizePngPureJvm(bytes, targetWidth, targetHeight, crop)
            ?.takeIf { PngTools.validate(it).valid }
        return viaJvm ?: throw IllegalArgumentException(t("err.pngResizeUnsupported"))
    }

    // ------------------------------------------------------------------ Tarefas assíncronas de I/O

    private fun triggerAsyncTask(
        actionKey: String,
        work: suspend (onProgress: (Float?, String) -> Unit) -> Unit,
    ) {
        val label = labelOrKey(actionKey)
        busy = true
        banner = null
        statusMessage = label
        publishAllPagesLocked()

        scope.launch {
            try {
                host.tasks.runProgressTask(t("module.name"), label) { onProgress ->
                    work { frac, item ->
                        onProgress(frac, item)
                    }
                }
                synchronized(this@TrophyToolsController) {
                    if (scope.isActive) {
                        busy = false
                        statusMessage = null
                        publishAllPagesLocked()
                    }
                }
            } catch (ce: CancellationException) {
                synchronized(this@TrophyToolsController) {
                    if (scope.isActive) {
                        busy = false
                        statusMessage = null
                        publishAllPagesLocked()
                    }
                }
                throw ce
            } catch (_: TrophyAccountFileForbiddenException) {
                synchronized(this@TrophyToolsController) {
                    if (scope.isActive) {
                        busy = false
                        statusMessage = null
                        recordFailureLocked(actionKey, t("err.accountForbidden"))
                    }
                }
            } catch (err: Throwable) {
                synchronized(this@TrophyToolsController) {
                    if (scope.isActive) {
                        busy = false
                        statusMessage = null
                        recordFailureLocked(actionKey, err.message ?: err::class.simpleName.orEmpty())
                    }
                }
            }
        }
    }

    private fun discoverWorkingFiles() {
        Files.createDirectories(workRoot.toPath())
        val found = workRoot.listFiles().orEmpty()
            .filter { f ->
                f.isFile && !Files.isSymbolicLink(f.toPath()) &&
                    !TrophySfmCodec.isForbiddenAccountFile(f.name) &&
                    f.extension.lowercase(Locale.ROOT) in setOf("trp", "sfm")
            }
            .sortedBy { it.name.uppercase(Locale.ROOT) }
        synchronized(this) {
            discoveredFiles = found
            appendLogLocked(UiSeverity.INFO, "${t("project.discover")} · ${found.size}")
        }
    }

    private fun openFromPathOrUri(raw: String, onProgress: (Float?, String) -> Unit) {
        val trimmed = raw.trim()
        require(trimmed.isNotEmpty()) { t("err.pathEmpty") }
        Files.createDirectories(sessionStagingDir.toPath())

        var importedTemp: File? = null
        try {
            val (targetFile, displaySourceName, originalPathLabel) = if (trimmed.startsWith("content://")) {
                val displayName = host.storage.resolveDisplayName(trimmed).ifBlank { "TROPHY.TRP" }
                TrophySfmCodec.ensureNotAccountUnlockFile(displayName)
                val imported = if (servicesV2 != null) {
                    servicesV2.documents.importFile(trimmed)
                } else {
                    val data = host.storage.readBytes(trimmed, 32 * 1024 * 1024)
                    val ext = File(displayName).extension.takeIf { it.isNotBlank() } ?: "trp"
                    File(sessionStagingDir, "uri-${UUID.randomUUID()}.$ext").also { it.writeBytes(data) }
                }
                importedTemp = imported
                Triple(imported, displayName, trimmed)
            } else {
                val localFile = resolveInputLocalFile(trimmed)
                TrophySfmCodec.ensureNotAccountUnlockFile(localFile.name)
                Triple(localFile, localFile.name, localFile.absolutePath)
            }

            val loaded = if (displaySourceName.endsWith(".sfm", ignoreCase = true)) {
                TrpArchiveEngine.openStandaloneSfm(targetFile, onProgress)
            } else {
                TrpArchiveEngine.openTrp(targetFile, sessionStagingDir, onProgress)
            }.copy(
                sourceName = displaySourceName,
                sourcePath = originalPathLabel,
            )

            val stem = displaySourceName.substringBeforeLast('.').ifBlank { "TROPHY" }
            synchronized(this) {
                installLoadedProjectLocked(
                    actionKey = "project.openPath",
                    loaded = loaded,
                    suggestedOutputName = "$stem-rebuilt.trp",
                )
            }
        } finally {
            importedTemp?.let { runCatching { it.delete() } }
        }
    }

    private suspend fun pickPngFromSaf(): ByteArray? {
        val docs = servicesV2?.documents
            ?: throw IllegalStateException("SAF indisponível neste ambiente")
        val uri = docs.pick(directory = false) ?: return null
        val displayName = host.storage.resolveDisplayName(uri)
        TrophySfmCodec.ensureNotAccountUnlockFile(displayName)
        val imported = docs.importFile(uri)
        return try {
            require(imported.length() in 33L..PngTools.MAX_PNG_BYTES.toLong()) {
                t("err.pngInvalid", "png_size")
            }
            imported.readBytes()
        } finally {
            runCatching { imported.delete() }
        }
    }

    private fun readLocalOrUriBytes(raw: String, maxBytes: Int): ByteArray {
        val trimmed = raw.trim()
        return if (trimmed.startsWith("content://")) {
            val display = host.storage.resolveDisplayName(trimmed)
            TrophySfmCodec.ensureNotAccountUnlockFile(display)
            host.storage.readBytes(trimmed, maxBytes)
        } else {
            val f = resolveInputLocalFile(trimmed)
            TrophySfmCodec.ensureNotAccountUnlockFile(f.name)
            require(f.length() <= maxBytes.toLong()) { t("err.pngInvalid", "png_too_large") }
            f.readBytes()
        }
    }

    private fun applyImportedBannerBytes(groupId: Int, bytes: ByteArray) {
        val check = PngTools.validate(bytes)
        require(check.valid) { t("err.pngInvalid", check.errorCode ?: "png_invalid") }
        synchronized(this) {
            val current = requireProjectLocked()
            val next = if (groupId <= 0) current.withIcon0(bytes) else current.withGroupIcon(groupId, bytes)
            commitProjectMutationLocked(
                if (groupId <= 0) "project.pickIcon0" else "editor.pickGroupPng",
                next,
            )
        }
    }

    private fun applyImportedTrophyIconBytes(bytes: ByteArray) {
        val check = PngTools.validate(bytes)
        require(check.valid) { t("err.pngInvalid", check.errorCode ?: "png_invalid") }
        synchronized(this) {
            val current = requireProjectLocked()
            val entry = current.trophies.getOrNull(selectedTrophyIndex)
                ?: throw IllegalStateException(t("err.noProject"))
            val next = current.withTrophyIcon(entry.id, bytes)
            commitProjectMutationLocked("editor.pickTrophyPng", next)
        }
    }

    private fun extractLocal(
        snapshotProject: TrophyProject,
        selectedUpper: Set<String>?,
        onProgress: (Float?, String) -> Unit,
    ) {
        Files.createDirectories(workRoot.toPath())
        val baseStem = sanitizeFileStem(snapshotProject.sourceName.substringBeforeLast('.'))
        val dir = allocateUniqueLocalSubdir(workRoot, "$baseStem-extracted")
        val summary = TrpArchiveEngine.extractProjectToDirectory(
            project = snapshotProject,
            outputDir = dir,
            selectedNamesUpper = selectedUpper,
            onProgress = onProgress,
        )
        synchronized(this) {
            lastExtractedLabel = "${summary.destinationLabel} (${summary.extractedCount})"
            appendLogLocked(
                UiSeverity.SUCCESS,
                "${t("export.extractAllLocal")} · ${summary.extractedCount} -> ${dir.name}",
            )
        }
    }

    private suspend fun extractSaf(
        snapshotProject: TrophyProject,
        selectedUpper: Set<String>?,
        onProgress: (Float?, String) -> Unit,
    ) {
        val docs = servicesV2?.documents
            ?: throw IllegalStateException("SAF indisponível neste ambiente")
        val treeUri = docs.pick(directory = true) ?: return
        val baseStem = sanitizeFileStem(snapshotProject.sourceName.substringBeforeLast('.'))
        val summary = TrpArchiveEngine.extractProjectToSafDirectory(
            project = snapshotProject,
            documents = docs,
            parentTreeUri = treeUri,
            subFolderName = "$baseStem-extracted",
            selectedNamesUpper = selectedUpper,
            onProgress = onProgress,
        )
        synchronized(this) {
            lastExtractedLabel = "${summary.destinationLabel} (${summary.extractedCount})"
            appendLogLocked(
                UiSeverity.SUCCESS,
                "${t("export.extractAllSaf")} · ${summary.extractedCount}",
            )
        }
    }

    private fun buildAndVerifyLocalTrp(
        snapshotProject: TrophyProject,
        rawOutputTarget: String,
        overwriteAllowed: Boolean,
        onProgress: (Float?, String) -> Unit,
    ) {
        Files.createDirectories(workRoot.toPath())
        Files.createDirectories(sessionStagingDir.toPath())
        val outputFile = resolveOutputLocalFile(rawOutputTarget)
        TrophySfmCodec.ensureNotAccountUnlockFile(outputFile.name)

        val buildSummary = TrpArchiveEngine.buildProjectToTrp(
            project = snapshotProject,
            outputFile = outputFile,
            allowOverwrite = overwriteAllowed,
            onProgress = { frac, label -> onProgress(frac?.let { it * 0.8f }, label) },
        )
        onProgress(0.9f, outputFile.name)
        val comparison = TrophyValidationAndDiff.reopenAndCompare(
            project = snapshotProject,
            trpFile = outputFile,
            stagingDir = sessionStagingDir,
            strings = host.strings,
        )
        onProgress(1.0f, outputFile.name)

        synchronized(this) {
            lastBuiltTrpPath = outputFile.absolutePath
            lastBackupPath = buildSummary.backupFile?.absolutePath
            comparePathInput = outputFile.absolutePath
            comparisonReport = comparison
            val sev = if (comparison.matchesProject) UiSeverity.SUCCESS else UiSeverity.WARNING
            appendLogLocked(sev, "${t("export.buildNewTrp")} · ${outputFile.name}")
        }
    }

    private suspend fun exportTrpViaSaf(
        snapshotProject: TrophyProject,
        desiredFileName: String,
        onProgress: (Float?, String) -> Unit,
    ) {
        val docs = servicesV2?.documents
            ?: throw IllegalStateException("SAF indisponível neste ambiente")
        val treeUri = docs.pick(directory = true) ?: return
        Files.createDirectories(sessionStagingDir.toPath())
        val (uriLabel, header) = TrpArchiveEngine.exportBuiltTrpToSafDirectory(
            project = snapshotProject,
            documents = docs,
            parentTreeUri = treeUri,
            desiredFileName = desiredFileName,
            stagingDir = sessionStagingDir,
            onProgress = onProgress,
        )
        synchronized(this) {
            lastBuiltTrpPath = uriLabel
            appendLogLocked(
                UiSeverity.SUCCESS,
                "${t("export.exportTrpSaf")} · ${header.fileName} (${header.entryCount})",
            )
        }
    }

    private fun compareAgainstPathOrUri(
        snapshotProject: TrophyProject,
        rawTarget: String,
        onProgress: (Float?, String) -> Unit,
    ) {
        Files.createDirectories(sessionStagingDir.toPath())
        var importedTemp: File? = null
        try {
            val targetFile = if (rawTarget.startsWith("content://")) {
                val display = host.storage.resolveDisplayName(rawTarget)
                TrophySfmCodec.ensureNotAccountUnlockFile(display)
                val imp = if (servicesV2 != null) {
                    servicesV2.documents.importFile(rawTarget)
                } else {
                    val data = host.storage.readBytes(rawTarget, 32 * 1024 * 1024)
                    File(sessionStagingDir, "cmp-${UUID.randomUUID()}.trp").also { it.writeBytes(data) }
                }
                importedTemp = imp
                imp
            } else {
                val f = resolveInputLocalFile(rawTarget)
                TrophySfmCodec.ensureNotAccountUnlockFile(f.name)
                f
            }
            onProgress(0.3f, targetFile.name)
            val comparison = TrophyValidationAndDiff.reopenAndCompare(
                project = snapshotProject,
                trpFile = targetFile,
                stagingDir = sessionStagingDir,
                strings = host.strings,
            )
            onProgress(1.0f, targetFile.name)
            synchronized(this) {
                comparisonReport = comparison
                val sev = if (comparison.matchesProject) UiSeverity.SUCCESS else UiSeverity.WARNING
                appendLogLocked(sev, "${t("export.reopenCompare")} · ${targetFile.name}")
            }
        } finally {
            importedTemp?.let { runCatching { it.delete() } }
        }
    }

    // ------------------------------------------------------------------ Helpers de estado e caminhos

    private fun resolveInputLocalFile(raw: String): File {
        val f = when {
            raw.startsWith("file://") -> File(URI(raw))
            File(raw).isAbsolute -> File(raw)
            else -> File(workRoot, raw)
        }
        require(f.exists() && f.isFile && !Files.isSymbolicLink(f.toPath())) {
            "Arquivo não encontrado: ${f.name}"
        }
        return f.canonicalFile
    }

    private fun resolveOutputLocalFile(raw: String): File {
        val cleaned = raw.trim()
        val withExt = if (cleaned.endsWith(".trp", ignoreCase = true)) cleaned else "$cleaned.trp"
        return if (withExt.contains('/') || withExt.contains('\\')) {
            val candidate = File(withExt)
            require(candidate.isAbsolute) { "Informe um caminho absoluto ou apenas o nome do arquivo .trp" }
            candidate.canonicalFile
        } else {
            val safeName = TrpArchiveEngine.sanitizeEntryName(withExt)
            val canonicalRoot = workRoot.canonicalFile
            val target = File(canonicalRoot, safeName).canonicalFile
            require(target.parentFile == canonicalRoot) { "Nome de arquivo de saída inválido: $safeName" }
            target
        }
    }

    private fun allocateUniqueLocalSubdir(parent: File, baseName: String): File {
        val clean = sanitizeFileStem(baseName)
        val first = File(parent, clean)
        if (!first.exists()) return first
        for (i in 1..999) {
            val candidate = File(parent, "$clean-$i")
            if (!candidate.exists()) return candidate
        }
        return File(parent, "$clean-${UUID.randomUUID().toString().take(8)}")
    }

    private fun sanitizeFileStem(raw: String): String {
        val filtered = buildString {
            for (ch in raw.trim()) {
                if (ch.isLetterOrDigit() || ch == '-' || ch == '_' || ch == '.') append(ch)
                else append('_')
            }
        }.trim('.', '_').ifEmpty { "TROPHY" }
        return filtered.take(40)
    }

    private fun refreshExportSelectionLocked(p: TrophyProject, selectAllIfEmpty: Boolean) {
        val availableUpper = TrpArchiveEngine.materializeEntries(p)
            .mapTo(LinkedHashSet()) { it.name.uppercase(Locale.ROOT) }
        val retained = selectedExportNamesUpper.intersect(availableUpper)
        selectedExportNamesUpper = if (retained.isEmpty() && selectAllIfEmpty) {
            availableUpper
        } else {
            retained
        }
    }

    private fun syncDraftsFromProjectLocked(resetNewInputs: Boolean) {
        val p = project ?: return
        val title = p.titleFor(activeLangId)
        draftNpCommId = p.npCommId
        draftSetVersion = p.trophySetVersion
        draftParental = p.parentalLevel.orEmpty()
        draftTitleName = title.name
        draftTitleDetail = title.detail
        draftPadIds = p.padIdsToThreeDigits
        draftBaseGroupExplicit = p.baseGroupExplicit
        val baseTxt = if (activeLangId == TrophyLanguageCatalog.DEFAULT_LANG_ID) {
            p.baseGroupText
        } else {
            p.baseGroupTranslations[activeLangId] ?: p.baseGroupText
        }
        draftBaseGroupName = baseTxt.name
        draftBaseGroupDetail = baseTxt.detail

        val firstAddable = TrophyLanguageCatalog.KNOWN_LANGUAGES.firstOrNull { it.code !in p.availableLanguages }?.code
        if (firstAddable != null && addLangCandidate in p.availableLanguages) {
            addLangCandidate = firstAddable
        }

        syncTrophyDraftLocked()
        syncGroupDraftLocked()

        if (resetNewInputs) {
            draftNewTrophyName = ""
            draftNewTrophyDetail = ""
            draftNewTrophyGrade = TrophyGrade.BRONZE
            draftNewTrophyHidden = false
            draftNewGroupName = ""
            draftNewGroupDetail = ""
        }
    }

    private fun syncTrophyDraftLocked() {
        val p = project ?: return
        val entry = p.trophies.getOrNull(selectedTrophyIndex) ?: return
        val txt = entry.textFor(activeLangId)
        draftTrophyId = entry.id.toString()
        draftTrophyGrade = entry.grade
        draftTrophyHidden = entry.hidden
        draftTrophyGroupId = entry.groupId
        draftTrophyLinkPlatinum = entry.platinumLinkId != null
        draftTrophyName = txt.name
        draftTrophyDetail = txt.detail
    }

    private fun syncGroupDraftLocked() {
        val p = project ?: return
        if (selectedGroupId <= 0) {
            val baseTxt = if (p.baseGroupExplicit) {
                if (activeLangId == TrophyLanguageCatalog.DEFAULT_LANG_ID) {
                    p.baseGroupText
                } else {
                    p.baseGroupTranslations[activeLangId] ?: p.baseGroupText
                }
            } else {
                p.titleFor(activeLangId)
            }
            draftGroupName = baseTxt.name
            draftGroupDetail = baseTxt.detail
        } else {
            val grp = p.groups.firstOrNull { it.id == selectedGroupId } ?: return
            val txt = grp.textFor(activeLangId)
            draftGroupName = txt.name
            draftGroupDetail = txt.detail
        }
    }

    private fun recordFailureLocked(actionKey: String, reason: String) {
        val formatted = t("status.error", reason)
        banner = UiBanner(
            title = labelOrKey(actionKey),
            body = formatted,
            severity = UiSeverity.ERROR,
        )
        appendLogLocked(UiSeverity.ERROR, "${labelOrKey(actionKey)} · $reason")
        publishAllPagesLocked()
    }

    private fun labelOrKey(key: String): String {
        val mapped = when (key) {
            "project.applyMeta" -> "project.saveMeta"
            "editor.addTrophy" -> "editor.addTrophyBtn"
            "editor.addGroup" -> "editor.addGroupBtn"
            else -> key
        }
        return if (host.strings.has(mapped)) host.strings.get(mapped) else mapped
    }

    private fun appendLogLocked(level: UiSeverity, message: String) {
        val stamp = runCatching { SimpleDateFormat("HH:mm:ss", Locale.ROOT).format(Date()) }.getOrDefault("")
        logs = (logs + ConsoleLineItem(timestamp = stamp, level = level, message = message)).takeLast(60)
    }

    private fun snapshotLocked(): TrophyUiSnapshot = TrophyUiSnapshot(
        project = project,
        isBusy = busy,
        statusMessage = statusMessage,
        banner = banner,
        undoCount = undoStack.size,
        redoCount = redoStack.size,
        pathInput = pathInput,
        imagePathInput = imagePathInput,
        discoveredFiles = discoveredFiles,
        activeLangId = activeLangId,
        addLangCandidate = addLangCandidate,
        draftNpCommId = draftNpCommId,
        draftSetVersion = draftSetVersion,
        draftParental = draftParental,
        draftTitleName = draftTitleName,
        draftTitleDetail = draftTitleDetail,
        draftPadIds = draftPadIds,
        draftBaseGroupExplicit = draftBaseGroupExplicit,
        draftBaseGroupName = draftBaseGroupName,
        draftBaseGroupDetail = draftBaseGroupDetail,
        filterGrade = filterGrade,
        filterGroupId = filterGroupId,
        trophiesTreeQuery = trophiesTreeQuery,
        groupsTreeQuery = groupsTreeQuery,
        selectedTrophyIndex = selectedTrophyIndex,
        selectedGroupId = selectedGroupId,
        editorTarget = editorTarget,
        autoRenumberOnMutate = autoRenumberOnMutate,
        draftTrophyId = draftTrophyId,
        draftTrophyGrade = draftTrophyGrade,
        draftTrophyHidden = draftTrophyHidden,
        draftTrophyGroupId = draftTrophyGroupId,
        draftTrophyLinkPlatinum = draftTrophyLinkPlatinum,
        draftTrophyName = draftTrophyName,
        draftTrophyDetail = draftTrophyDetail,
        draftNewTrophyName = draftNewTrophyName,
        draftNewTrophyDetail = draftNewTrophyDetail,
        draftNewTrophyGrade = draftNewTrophyGrade,
        draftNewTrophyHidden = draftNewTrophyHidden,
        draftGroupName = draftGroupName,
        draftGroupDetail = draftGroupDetail,
        reassignGroupOnDelete = reassignGroupOnDelete,
        draftNewGroupName = draftNewGroupName,
        draftNewGroupDetail = draftNewGroupDetail,
        selectedExportNamesUpper = selectedExportNamesUpper,
        exportTreeQuery = exportTreeQuery,
        outputNameInput = outputNameInput,
        allowOverwrite = allowOverwrite,
        comparePathInput = comparePathInput,
        lastBuiltTrpPath = lastBuiltTrpPath,
        lastBackupPath = lastBackupPath,
        lastExtractedLabel = lastExtractedLabel,
        validationReport = validationReport,
        comparisonReport = comparisonReport,
        logs = logs,
    )

    private fun renderAllPagesLocked(): List<ModuleScreenSpec> =
        TrophyToolsUiBuilder.buildAllPages(snapshotLocked(), host.strings, host.media)

    private fun publishAllPagesLocked() {
        val specs = renderAllPagesLocked()
        for (i in pageFlows.indices) {
            pageFlows[i].value = specs[i]
        }
    }
}

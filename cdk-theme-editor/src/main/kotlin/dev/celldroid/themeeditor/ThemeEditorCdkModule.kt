package dev.celldroid.themeeditor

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
import java.io.File
import java.io.IOException
import java.net.URI
import java.nio.file.Files
import java.nio.file.LinkOption
import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.util.UUID
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch

class ThemeEditorCdkModule : CellModule {
    override val id: String = "theme-editor"
    override val apiVersion: Int = 2

    override fun createScreen(host: HostServices, launchUri: String?): ModuleScreenController =
        ThemeEditorController(host, launchUri)
}

class ThemeEditorController(
    private val host: HostServices,
    launchUri: String? = null,
) : PagedModuleController {

    private val lock = Any()
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val hostV2: ModuleServicesV2? = host as? ModuleServicesV2
    private val workspaceRoot: File = File(host.storage.defaultOutputDir, "theme-editor")
    private val draftStore = ThemeDraftStore(workspaceRoot)
    private val history = ThemeHistoryStack(maxSteps = 40)

    private var busy: Boolean = false
    private var statusMessage: String? = null
    private var project: ThemeProjectState? = null
    private var standaloneInspection: P3tInspectionReport? = null
    private var lastVerification: P3tBuildVerificationResult? = null

    // Entradas da interface
    private var projectPathInput: String = launchUri.orEmpty()
    private var drafts: List<ThemeDraftSummary> = runCatching { draftStore.listDrafts() }.getOrDefault(emptyList())
    private var selectedDraftId: String? = drafts.firstOrNull()?.draftId

    private var assetCategoryFilter: String = "ALL"
    private var assetTreeSearchQuery: String = ""
    private var assetSourcePathInput: String = ""
    private var newAssetCategory: ThemeAssetCategory = ThemeAssetCategory.ICON
    private var newAssetIdInput: String = "icon_custom"

    private var imageSpec: ImageAdjustSpec = ImageAdjustSpec()
    private var customWidthText: String = "128"
    private var customHeightText: String = "128"

    private var exportFileStemInput: String = "custom_theme"
    private var exportContentIdInput: String = ""
    private var exportFinalized: Boolean = runCatching { host.preferences.getBoolean(PREF_FINALIZED, false) }.getOrDefault(false)
    private var readyP3tPathInput: String = ""

    private var lastExportedP3tPath: String = ""
    private var lastGeneratedPkgPath: String = ""
    private var lastExtractedDirPath: String = ""
    private var consoleLines: List<ConsoleLineItem> = emptyList()

    // Cache leve para não re-codificar base64 do mesmo recurso a cada digitação de metadados
    private var cachedPreviewKey: String = ""
    private var cachedPreviewBase64: String? = null

    private val pageFlows: List<MutableStateFlow<ModuleScreenSpec>> = List(PAGE_COUNT) { idx ->
        MutableStateFlow(renderPageLocked(idx))
    }

    override val pageTitles: List<String>
        get() = listOf(
            t("tab.project"),
            t("tab.assets"),
            t("tab.studio"),
            t("tab.export"),
        )

    override val state: StateFlow<ModuleScreenSpec> = pageFlows[0].asStateFlow()

    override fun page(index: Int): StateFlow<ModuleScreenSpec> =
        pageFlows[index.coerceIn(0, PAGE_COUNT - 1)].asStateFlow()

    init {
        scope.launch {
            host.localeTag.collectLatest {
                synchronized(lock) {
                    refreshAllPagesLocked()
                }
            }
        }
        val initialUri = launchUri?.trim().orEmpty()
        if (initialUri.isNotEmpty()) {
            runAsyncTask("project.openPath") { onProgress ->
                onProgress(0.2f, initialUri)
                openProjectOrDraftFromPathOrUri(initialUri)
            }
        }
    }

    override fun onDispose() {
        scope.cancel()
    }

    override fun onAction(actionId: String, payload: Map<String, String>) {
        val shouldDispatchAsync: (suspend ((Float?, String) -> Unit) -> String)? = synchronized(lock) {
            if (!scope.isActive) return
            if (busy) return
            handleImmediateOrBuildTaskLocked(actionId, payload)
        }
        if (shouldDispatchAsync != null) {
            runAsyncTask(actionId, shouldDispatchAsync)
        }
    }

    private fun handleImmediateOrBuildTaskLocked(
        actionId: String,
        payload: Map<String, String>,
    ): (suspend ((Float?, String) -> Unit) -> String)? {
        val value = payload["value"].orEmpty()
        val optionId = payload["optionId"] ?: payload["selected"] ?: value
        val checked = (payload["checked"] ?: value).toBooleanStrictOrNull()

        when (actionId) {
            // ---- Histórico ----
            "history.undo" -> {
                val curr = project ?: return null
                val prev = history.undo(curr) ?: return null
                project = prev
                syncExportStemIfBlankLocked(prev)
                appendLogLocked(UiSeverity.INFO, "${t("history.undo")} · ${prev.metadata.name}")
                refreshAllPagesLocked()
                return null
            }
            "history.redo" -> {
                val curr = project ?: return null
                val next = history.redo(curr) ?: return null
                project = next
                syncExportStemIfBlankLocked(next)
                appendLogLocked(UiSeverity.INFO, "${t("history.redo")} · ${next.metadata.name}")
                refreshAllPagesLocked()
                return null
            }

            // ---- Aba 0: Projeto & Metadados ----
            "proj.pathInput" -> {
                projectPathInput = value
                refreshPageLocked(PAGE_PROJECT)
                return null
            }
            "meta.editName" -> {
                updateMetadataLocked("meta.name") { it.copy(name = value) }
                return null
            }
            "meta.editAuthor" -> {
                updateMetadataLocked("meta.author") { it.copy(author = value) }
                return null
            }
            "meta.editVersion" -> {
                updateMetadataLocked("meta.version") { it.copy(version = value) }
                return null
            }
            "meta.editGenre" -> {
                updateMetadataLocked("meta.genre") { it.copy(genre = value) }
                return null
            }
            "meta.editComment" -> {
                updateMetadataLocked("meta.comment") { it.copy(comment = value) }
                return null
            }
            "meta.editUrl" -> {
                updateMetadataLocked("meta.url") { it.copy(url = value) }
                return null
            }
            "draft.select" -> {
                if (optionId.isNotBlank() && drafts.any { it.draftId == optionId }) {
                    selectedDraftId = optionId
                    refreshPageLocked(PAGE_PROJECT)
                }
                return null
            }

            // ---- Aba 1: Recursos ----
            "assets.filter" -> {
                if (optionId in ASSET_FILTER_IDS) {
                    assetCategoryFilter = optionId
                    refreshPageLocked(PAGE_ASSETS)
                }
                return null
            }
            "assets.selectSlot" -> {
                val curr = project ?: return null
                val nextQuery = payload["query"]
                if (nextQuery != null) assetTreeSearchQuery = nextQuery
                val clickedPath = payload["path"]?.takeIf { it.isNotBlank() && it != "*" }
                    ?: payload["selected"]?.split(',')?.firstOrNull { it.isNotBlank() }
                if (clickedPath != null && curr.assets.any { it.slotId == clickedPath }) {
                    project = curr.copy(selectedSlotId = clickedPath)
                    syncDefaultPresetForSelectedSlotLocked()
                    refreshAllPagesLocked()
                } else {
                    refreshPageLocked(PAGE_ASSETS)
                }
                return null
            }
            "assets.toggleCompress" -> {
                val curr = project ?: return null
                val selId = curr.selectedSlotId ?: return null
                val nextChecked = checked ?: return null
                history.recordBeforeChange(curr)
                project = curr.copy(
                    assets = curr.assets.map { slot ->
                        if (slot.slotId == selId) slot.copy(compressInP3t = nextChecked) else slot
                    },
                )
                refreshAllPagesLocked()
                return null
            }
            "assets.sourcePathInput" -> {
                assetSourcePathInput = value
                refreshPageLocked(PAGE_ASSETS)
                return null
            }
            "assets.newCategory" -> {
                val parsedCat = runCatching { ThemeAssetCategory.valueOf(optionId) }.getOrNull() ?: return null
                newAssetCategory = parsedCat
                newAssetIdInput = defaultLogicalIdForCategory(parsedCat, (project?.assets?.size ?: 0) + 1)
                refreshPageLocked(PAGE_ASSETS)
                return null
            }
            "assets.newIdInput" -> {
                newAssetIdInput = value
                refreshPageLocked(PAGE_ASSETS)
                return null
            }
            "assets.remove" -> {
                val curr = project ?: return null
                val selId = curr.selectedSlotId ?: return null
                val target = curr.assets.firstOrNull { it.slotId == selId } ?: return null
                history.recordBeforeChange(curr)
                val remaining = curr.assets.filterNot { it.slotId == selId }
                val updatedRemoved = if (target.originalStoredFileName != null) {
                    (curr.removedOriginalNames + "${target.elementTag}/${target.originalStoredFileName}").distinct()
                } else {
                    curr.removedOriginalNames
                }
                project = curr.copy(
                    assets = remaining,
                    removedOriginalNames = updatedRemoved,
                    selectedSlotId = remaining.firstOrNull()?.slotId,
                )
                appendLogLocked(UiSeverity.WARNING, "${t("assets.remove")} · ${target.displayName}")
                refreshAllPagesLocked()
                return null
            }

            // ---- Aba 2: Estúdio de Imagem ----
            "studio.selectPreset" -> {
                val preset = runCatching { DimensionPreset.valueOf(optionId) }.getOrNull() ?: return null
                imageSpec = imageSpec.copy(preset = preset)
                refreshPageLocked(PAGE_STUDIO)
                return null
            }
            "studio.customWidthInput" -> {
                customWidthText = value
                val parsed = value.trim().toIntOrNull()
                if (parsed != null && parsed in 1..PurePngCodec.MAX_DIMENSION) {
                    imageSpec = imageSpec.copy(customWidth = parsed)
                }
                refreshPageLocked(PAGE_STUDIO)
                return null
            }
            "studio.customHeightInput" -> {
                customHeightText = value
                val parsed = value.trim().toIntOrNull()
                if (parsed != null && parsed in 1..PurePngCodec.MAX_DIMENSION) {
                    imageSpec = imageSpec.copy(customHeight = parsed)
                }
                refreshPageLocked(PAGE_STUDIO)
                return null
            }
            "studio.selectFitMode" -> {
                val mode = runCatching { FitMode.valueOf(optionId) }.getOrNull() ?: return null
                imageSpec = imageSpec.copy(fitMode = mode)
                refreshPageLocked(PAGE_STUDIO)
                return null
            }
            "studio.selectAnchor" -> {
                val anchor = runCatching { CropAnchor.valueOf(optionId) }.getOrNull() ?: return null
                imageSpec = imageSpec.copy(anchor = anchor)
                refreshPageLocked(PAGE_STUDIO)
                return null
            }
            "studio.selectTrim" -> {
                val trim = optionId.toIntOrNull()?.coerceIn(0, 45) ?: return null
                imageSpec = imageSpec.copy(trimPercent = trim)
                refreshPageLocked(PAGE_STUDIO)
                return null
            }
            "studio.selectBrightness" -> {
                val br = optionId.toIntOrNull()?.coerceIn(-100, 100) ?: return null
                imageSpec = imageSpec.copy(brightness = br)
                refreshPageLocked(PAGE_STUDIO)
                return null
            }
            "studio.selectContrast" -> {
                val ct = optionId.toIntOrNull()?.coerceIn(-100, 100) ?: return null
                imageSpec = imageSpec.copy(contrast = ct)
                refreshPageLocked(PAGE_STUDIO)
                return null
            }
            "studio.toggleFlattenAlpha" -> {
                val next = checked ?: return null
                imageSpec = imageSpec.copy(flattenAlpha = next)
                refreshPageLocked(PAGE_STUDIO)
                return null
            }

            // ---- Aba 3: Exportar ----
            "export.fileStemInput" -> {
                exportFileStemInput = value
                refreshPageLocked(PAGE_EXPORT)
                return null
            }
            "export.contentIdInput" -> {
                exportContentIdInput = value
                refreshPageLocked(PAGE_EXPORT)
                return null
            }
            "export.toggleFinalized" -> {
                val next = checked ?: return null
                exportFinalized = next
                runCatching { host.preferences.putBoolean(PREF_FINALIZED, next) }
                refreshPageLocked(PAGE_EXPORT)
                return null
            }
            "export.readyPathInput" -> {
                readyP3tPathInput = value
                refreshPageLocked(PAGE_EXPORT)
                return null
            }
            "export.openInPkgStudio" -> {
                val pkgPath = lastGeneratedPkgPath.takeIf { it.isNotBlank() && File(it).isFile } ?: return null
                val v2 = hostV2 ?: return null
                v2.openPackage(pkgPath)
                appendLogLocked(UiSeverity.INFO, "${t("export.openInPkgStudio")} · ${File(pkgPath).name}")
                refreshPageLocked(PAGE_EXPORT)
                return null
            }

            // ---- Operações Assíncronas (IO / CXML / PNG / PKG / SAF) ----
            "proj.newBlank" -> return { onProgress ->
                onProgress(0.25f, t("project.newBlank"))
                Files.createDirectories(workspaceRoot.toPath())
                val created = P3tCxmlEngine.createBlankProject(workspaceRoot)
                synchronized(lock) {
                    history.clear()
                    project = created
                    standaloneInspection = null
                    lastVerification = null
                    exportFileStemInput = P3tCxmlEngine.sanitizeFileStem(created.metadata.name)
                    syncDefaultPresetForSelectedSlotLocked()
                }
                "${t("project.newBlank")} · ${created.assets.size}"
            }

            "proj.pickP3t" -> return { onProgress ->
                val v2 = requireNotNull(hostV2) { "SAF indisponível neste host" }
                val uri = v2.documents.pick(directory = false) ?: throw OperationCancelledSilently()
                onProgress(0.3f, uri)
                val imported = v2.documents.importFile(uri)
                try {
                    val displayName = runCatching { host.storage.resolveDisplayName(uri) }
                        .getOrDefault(imported.name)
                        .ifBlank { imported.name }
                    synchronized(lock) { projectPathInput = displayName }
                    openImportedFileAsProject(imported, displayName)
                } finally {
                    imported.delete()
                }
            }

            "proj.openPath" -> return { onProgress ->
                val rawTarget = synchronized(lock) { projectPathInput.trim() }
                require(rawTarget.isNotEmpty()) { t("status.error") }
                onProgress(0.25f, rawTarget)
                openProjectOrDraftFromPathOrUri(rawTarget)
            }

            "proj.inspectOnly" -> return { onProgress ->
                val rawTarget = synchronized(lock) { projectPathInput.trim() }
                val (bytes, name) = if (rawTarget.isEmpty() && hostV2 != null) {
                    val uri = hostV2.documents.pick(directory = false) ?: throw OperationCancelledSilently()
                    val temp = hostV2.documents.importFile(uri)
                    try {
                        val resolvedName = runCatching { host.storage.resolveDisplayName(uri) }
                            .getOrDefault(temp.name)
                        P3tCxmlEngine.readP3tFile(temp) to resolvedName
                    } finally {
                        temp.delete()
                    }
                } else {
                    require(rawTarget.isNotEmpty()) { t("status.error") }
                    readExternalBytesAndName(rawTarget, P3tCxmlEngine.MAX_P3T_BYTES)
                }
                onProgress(0.6f, name)
                val report = P3tCxmlEngine.inspectBytes(bytes, name)
                synchronized(lock) {
                    standaloneInspection = report
                }
                "${t("project.inspectOnly")} · ${report.metadata.name} (${report.assets.size})"
            }

            "draft.save" -> return { onProgress ->
                val snapshot = synchronized(lock) { project } ?: error(t("project.emptyTitle"))
                onProgress(0.3f, snapshot.metadata.name)
                val summary = draftStore.saveDraft(
                    project = snapshot,
                    blobResolver = { slot -> draftStore.readProjectBlobOrNull(snapshot.projectId, slot) },
                )
                val all = draftStore.listDrafts()
                synchronized(lock) {
                    drafts = all
                    selectedDraftId = summary.draftId
                }
                "${t("draft.save")} · ${summary.themeName}"
            }

            "draft.refresh" -> return { _ ->
                val all = draftStore.listDrafts()
                synchronized(lock) {
                    drafts = all
                    if (selectedDraftId == null || all.none { it.draftId == selectedDraftId }) {
                        selectedDraftId = all.firstOrNull()?.draftId
                    }
                }
                "${t("draft.refresh")} (${all.size})"
            }

            "draft.load", "draft.recover", "draft.recoverBanner" -> return { onProgress ->
                val targetId = synchronized(lock) {
                    if (actionId == "draft.recoverBanner") {
                        drafts.firstOrNull { it.health == DraftHealthStatus.INTERRUPTED }?.draftId ?: selectedDraftId
                    } else {
                        selectedDraftId ?: drafts.firstOrNull()?.draftId
                    }
                } ?: error(t("status.error"))
                onProgress(0.35f, targetId)
                val loaded = draftStore.loadOrRecoverDraft(targetId)
                val all = draftStore.listDrafts()
                synchronized(lock) {
                    history.clear()
                    project = loaded
                    standaloneInspection = null
                    lastVerification = null
                    drafts = all
                    selectedDraftId = targetId
                    exportFileStemInput = P3tCxmlEngine.sanitizeFileStem(loaded.metadata.name)
                    syncDefaultPresetForSelectedSlotLocked()
                }
                val actionLabel = if (actionId == "draft.load") t("draft.load") else t("draft.recover")
                "$actionLabel · ${loaded.metadata.name}"
            }

            "draft.delete" -> return { _ ->
                val targetId = synchronized(lock) { selectedDraftId } ?: error(t("status.error"))
                draftStore.deleteDraft(targetId)
                val all = draftStore.listDrafts()
                synchronized(lock) {
                    drafts = all
                    selectedDraftId = all.firstOrNull()?.draftId
                }
                "${t("draft.delete")} · $targetId"
            }

            "assets.replacePick" -> return { onProgress ->
                val v2 = requireNotNull(hostV2) { "SAF indisponível" }
                val uri = v2.documents.pick(directory = false) ?: throw OperationCancelledSilently()
                onProgress(0.35f, uri)
                val temp = v2.documents.importFile(uri)
                try {
                    val bytes = readBoundedFileBytes(temp, PurePngCodec.MAX_DIMENSION * 8192)
                    val displayName = runCatching { host.storage.resolveDisplayName(uri) }.getOrDefault(temp.name)
                    replaceSelectedSlotBytes(bytes, displayName)
                } finally {
                    temp.delete()
                }
            }

            "assets.replacePath" -> return { onProgress ->
                val rawPath = synchronized(lock) { assetSourcePathInput.trim() }
                require(rawPath.isNotEmpty()) { t("status.error") }
                onProgress(0.3f, rawPath)
                val (bytes, name) = readExternalBytesAndName(rawPath, 32 * 1024 * 1024)
                replaceSelectedSlotBytes(bytes, name)
            }

            "assets.extractOne" -> return { onProgress ->
                val (curr, slot) = synchronized(lock) {
                    val p = project ?: error(t("project.emptyTitle"))
                    val s = p.assets.firstOrNull { it.slotId == p.selectedSlotId } ?: error(t("studio.emptyAsset"))
                    p to s
                }
                val bytes = draftStore.readProjectBlobOrNull(curr.projectId, slot)
                    ?: error(t("val.missingAssetError"))
                val stem = P3tCxmlEngine.sanitizeFileStem(curr.metadata.name)
                val outDir = File(File(workspaceRoot, "extracted"), stem)
                val safeName = P3tCxmlEngine.sanitizeOutputFileName(slot.displayName, fallback = "${slot.logicalId}.bin")
                onProgress(0.5f, safeName)
                val written = P3tCxmlEngine.writeBlobSafely(outDir, safeName, bytes)
                synchronized(lock) {
                    lastExtractedDirPath = outDir.canonicalPath
                }
                "${t("assets.extractOne")} · ${written.name}"
            }

            "assets.extractAll" -> return { onProgress ->
                val curr = synchronized(lock) { project } ?: error(t("project.emptyTitle"))
                val stem = P3tCxmlEngine.sanitizeFileStem(curr.metadata.name)
                val outDir = File(File(workspaceRoot, "extracted"), "${stem}_${System.currentTimeMillis()}")
                Files.createDirectories(outDir.toPath())
                val usedNames = HashSet<String>()
                var count = 0
                val total = curr.assets.size.coerceAtLeast(1)
                for ((idx, slot) in curr.assets.withIndex()) {
                    val bytes = draftStore.readProjectBlobOrNull(curr.projectId, slot) ?: continue
                    val base = P3tCxmlEngine.sanitizeOutputFileName(slot.displayName, "${slot.logicalId}.bin")
                    val uniqueName = disambiguateFileName(base, usedNames)
                    P3tCxmlEngine.writeBlobSafely(outDir, uniqueName, bytes)
                    count++
                    onProgress((idx + 1).toFloat() / total.toFloat(), uniqueName)
                }
                require(count > 0) { t("val.missingAssetError") }
                synchronized(lock) {
                    lastExtractedDirPath = outDir.canonicalPath
                }
                "${t("assets.extractAll")} · $count (${outDir.name})"
            }

            "assets.extractAllSaf" -> return { onProgress ->
                val v2 = requireNotNull(hostV2) { "SAF indisponível" }
                val curr = synchronized(lock) { project } ?: error(t("project.emptyTitle"))
                val parentUri = v2.documents.pick(directory = true) ?: throw OperationCancelledSilently()
                val stem = P3tCxmlEngine.sanitizeFileStem(curr.metadata.name)
                val folderName = resolveUniqueSafChildName(v2, parentUri, "${stem}_assets")
                val targetDirUri = v2.documents.create(parentUri, folderName, directory = true)
                val usedNames = HashSet<String>()
                var count = 0
                val total = curr.assets.size.coerceAtLeast(1)
                for ((idx, slot) in curr.assets.withIndex()) {
                    val bytes = draftStore.readProjectBlobOrNull(curr.projectId, slot) ?: continue
                    val base = P3tCxmlEngine.sanitizeOutputFileName(slot.displayName, "${slot.logicalId}.bin")
                    val uniqueName = disambiguateFileName(base, usedNames)
                    val docUri = v2.documents.create(targetDirUri, uniqueName, directory = false)
                    v2.documents.writeNew(docUri).use { out -> out.write(bytes) }
                    count++
                    onProgress((idx + 1).toFloat() / total.toFloat(), uniqueName)
                }
                require(count > 0) { t("val.missingAssetError") }
                synchronized(lock) {
                    lastExtractedDirPath = folderName
                }
                "${t("assets.extractAllSaf")} · $count ($folderName)"
            }

            "assets.addGenerated" -> return { onProgress ->
                val (cat, rawId) = synchronized(lock) { newAssetCategory to newAssetIdInput }
                onProgress(0.3f, rawId)
                val bytes = when (cat) {
                    ThemeAssetCategory.PREVIEW -> PurePngCodec.generateTemplateIconPng(64, 64, 0x4A90E2)
                    ThemeAssetCategory.ICON -> PurePngCodec.generateTemplateIconPng(128, 128, 0x3F8CFF)
                    ThemeAssetCategory.BACKGROUND -> PurePngCodec.generateTemplateWallpaperPng(1280, 720, 0x162238, 0x2F5D8A)
                    ThemeAssetCategory.SOUND -> PurePngCodec.generateTemplateSoundVag(rawId.ifBlank { "se_custom" }, 22050)
                    ThemeAssetCategory.POINTER -> PurePngCodec.generateTemplateIconPng(64, 64, 0xEC4899)
                    ThemeAssetCategory.OTHER -> PurePngCodec.generateTemplateIconPng(64, 64, 0x64748B)
                }
                val ext = if (cat == ThemeAssetCategory.SOUND) "vag" else "png"
                addNewAssetSlot(bytes, "${rawId.ifBlank { "asset" }}.$ext", cat, rawId)
            }

            "assets.addFromPick" -> return { onProgress ->
                val v2 = requireNotNull(hostV2) { "SAF indisponível" }
                val (cat, rawId) = synchronized(lock) { newAssetCategory to newAssetIdInput }
                val uri = v2.documents.pick(directory = false) ?: throw OperationCancelledSilently()
                onProgress(0.35f, uri)
                val temp = v2.documents.importFile(uri)
                try {
                    val bytes = readBoundedFileBytes(temp, 32 * 1024 * 1024)
                    val displayName = runCatching { host.storage.resolveDisplayName(uri) }.getOrDefault(temp.name)
                    addNewAssetSlot(bytes, displayName, cat, rawId)
                } finally {
                    temp.delete()
                }
            }

            "assets.addFromPath" -> return { onProgress ->
                val (rawPath, cat, rawId) = synchronized(lock) {
                    Triple(assetSourcePathInput.trim(), newAssetCategory, newAssetIdInput)
                }
                require(rawPath.isNotEmpty()) { t("status.error") }
                onProgress(0.35f, rawPath)
                val (bytes, name) = readExternalBytesAndName(rawPath, 32 * 1024 * 1024)
                addNewAssetSlot(bytes, name, cat, rawId)
            }

            "studio.applyAdjust" -> return { onProgress ->
                val (curr, slot, spec) = synchronized(lock) {
                    val p = project ?: error(t("project.emptyTitle"))
                    val s = p.assets.firstOrNull { it.slotId == p.selectedSlotId } ?: error(t("studio.emptyAsset"))
                    val wParsed = customWidthText.trim().toIntOrNull()
                    val hParsed = customHeightText.trim().toIntOrNull()
                    val effectiveSpec = imageSpec.copy(
                        customWidth = wParsed ?: imageSpec.customWidth,
                        customHeight = hParsed ?: imageSpec.customHeight,
                    )
                    Triple(p, s, effectiveSpec)
                }
                val rawBytes = draftStore.readProjectBlobOrNull(curr.projectId, slot)
                    ?: error(t("val.missingAssetError"))
                onProgress(0.3f, slot.displayName)

                val sourcePng: PngImage = when {
                    PurePngCodec.isPngPrefix(rawBytes) -> PurePngCodec.decode(rawBytes)
                    slot.formatKind == "JPEG" && hostV2 != null -> {
                        val (jw, jh) = ThemeAssetValidator.inspectJpegDimensions(rawBytes)
                            ?: error(t("val.formatInvalid"))
                        val convertedPng = hostV2.resizePng(rawBytes, jw, jh, crop = false)
                        PurePngCodec.decode(convertedPng)
                    }
                    else -> error(t("studio.nonImageHint"))
                }

                val targetW = when (spec.preset) {
                    DimensionPreset.KEEP -> sourcePng.width
                    DimensionPreset.CUSTOM -> spec.customWidth
                    else -> spec.preset.width ?: sourcePng.width
                }
                val targetH = when (spec.preset) {
                    DimensionPreset.KEEP -> sourcePng.height
                    DimensionPreset.CUSTOM -> spec.customHeight
                    else -> spec.preset.height ?: sourcePng.height
                }
                require(targetW in 1..PurePngCodec.MAX_DIMENSION && targetH in 1..PurePngCodec.MAX_DIMENSION) {
                    t("val.dimensionsInvalid")
                }

                onProgress(0.65f, "${targetW}×$targetH")
                val forceOpaque = spec.flattenAlpha || slot.category == ThemeAssetCategory.BACKGROUND && !sourcePng.hasAlphaChannel
                val transformed = PurePngCodec.transform(
                    source = sourcePng,
                    targetWidth = targetW,
                    targetHeight = targetH,
                    fitMode = spec.fitMode,
                    anchor = spec.anchor,
                    trimPercent = spec.trimPercent,
                    brightness = spec.brightness,
                    contrast = spec.contrast,
                    flattenAlpha = spec.flattenAlpha,
                    matteColorRgb = spec.matteColorRgb,
                )
                val encodedPng = PurePngCodec.encode(
                    image = transformed,
                    includeAlpha = transformed.hasAlphaChannel && !forceOpaque,
                )
                val blobsDir = P3tCxmlEngine.prepareProjectBlobsDir(workspaceRoot, curr.projectId)
                val newBlobName = "${slot.slotId}_edit_${UUID.randomUUID().toString().take(6)}.png"
                P3tCxmlEngine.writeBlobSafely(blobsDir, newBlobName, encodedPng)
                val newSha = ThemeAssetValidator.sha256Hex(encodedPng)
                val baseDisplay = slot.displayName.substringBeforeLast('.', slot.logicalId)

                synchronized(lock) {
                    val active = project ?: return@synchronized
                    history.recordBeforeChange(active)
                    project = active.copy(
                        assets = active.assets.map { item ->
                            if (item.slotId == slot.slotId) {
                                item.copy(
                                    displayName = "$baseDisplay.png",
                                    formatKind = "PNG",
                                    blobFileName = newBlobName,
                                    currentSha256 = newSha,
                                    sizeBytes = encodedPng.size,
                                    state = if (item.originalBlobFileName != null) {
                                        ThemeAssetState.MODIFIED
                                    } else {
                                        ThemeAssetState.ADDED
                                    },
                                )
                            } else {
                                item
                            }
                        },
                    )
                }
                "${t("studio.applyAdjust")} · ${targetW}×$targetH"
            }

            "studio.resetOriginal" -> return { _ ->
                synchronized(lock) {
                    val curr = project ?: error(t("project.emptyTitle"))
                    val slot = curr.assets.firstOrNull { it.slotId == curr.selectedSlotId }
                        ?: error(t("studio.emptyAsset"))
                    val origBlob = slot.originalBlobFileName ?: error(t("status.error"))
                    val origFile = draftStore.resolveProjectBlobFile(curr.projectId, origBlob)
                    require(origFile.isFile) { t("val.missingAssetError") }
                    val origBytes = origFile.readBytes()
                    val origKind = ThemeAssetValidator.detectFormatKind(origBytes)
                    val origSha = slot.originalSha256 ?: ThemeAssetValidator.sha256Hex(origBytes)
                    history.recordBeforeChange(curr)
                    project = curr.copy(
                        assets = curr.assets.map { item ->
                            if (item.slotId == slot.slotId) {
                                item.copy(
                                    displayName = item.originalStoredFileName ?: item.displayName,
                                    formatKind = origKind,
                                    blobFileName = origBlob,
                                    currentSha256 = origSha,
                                    sizeBytes = origBytes.size,
                                    state = ThemeAssetState.ORIGINAL,
                                )
                            } else {
                                item
                            }
                        },
                    )
                    "${t("studio.resetOriginal")} · ${slot.displayName}"
                }
            }

            "export.rebuildP3t" -> return { onProgress ->
                val (curr, stem) = synchronized(lock) {
                    val p = project ?: error(t("project.emptyTitle"))
                    val s = P3tCxmlEngine.sanitizeFileStem(exportFileStemInput.ifBlank { p.metadata.name })
                    p to s
                }
                ensureProjectPassesBlockingAudit(curr)
                val exportsDir = File(workspaceRoot, "exports")
                Files.createDirectories(exportsDir.toPath())
                val outFile = nextExport(exportsDir, "$stem.p3t")
                val compiled = P3tCxmlEngine.compileProject(
                    state = curr,
                    blobResolver = { slot ->
                        draftStore.readProjectBlobOrNull(curr.projectId, slot)
                            ?: throw IllegalStateException(t("val.missingAssetError"))
                    },
                    onProgress = onProgress,
                )
                val verification = P3tCxmlEngine.verifyRebuiltP3t(
                    rebuiltBytes = compiled,
                    fileName = outFile.name,
                    project = curr,
                    blobResolver = { slot ->
                        draftStore.readProjectBlobOrNull(curr.projectId, slot)
                            ?: throw IllegalStateException(t("val.missingAssetError"))
                    },
                )
                require(verification.passed) { verification.details.joinToString("; ") }
                ThemePkgInstallerBuilder.writeFileAtomically(outFile, compiled)
                synchronized(lock) {
                    lastExportedP3tPath = outFile.canonicalPath
                    lastVerification = verification
                }
                "${t("export.rebuildP3t")} · ${outFile.name} (${compiled.size} B)"
            }

            "export.exportP3tSaf" -> return { onProgress ->
                val v2 = requireNotNull(hostV2) { "SAF indisponível" }
                val (curr, stem) = synchronized(lock) {
                    val p = project ?: error(t("project.emptyTitle"))
                    val s = P3tCxmlEngine.sanitizeFileStem(exportFileStemInput.ifBlank { p.metadata.name })
                    p to s
                }
                ensureProjectPassesBlockingAudit(curr)
                val parentUri = v2.documents.pick(directory = true) ?: throw OperationCancelledSilently()
                val compiled = P3tCxmlEngine.compileProject(
                    state = curr,
                    blobResolver = { slot ->
                        draftStore.readProjectBlobOrNull(curr.projectId, slot)
                            ?: throw IllegalStateException(t("val.missingAssetError"))
                    },
                    onProgress = onProgress,
                )
                val verification = P3tCxmlEngine.verifyRebuiltP3t(
                    rebuiltBytes = compiled,
                    fileName = "$stem.p3t",
                    project = curr,
                    blobResolver = { slot ->
                        draftStore.readProjectBlobOrNull(curr.projectId, slot)
                            ?: throw IllegalStateException(t("val.missingAssetError"))
                    },
                )
                require(verification.passed) { verification.details.joinToString("; ") }
                val targetName = resolveUniqueSafChildName(v2, parentUri, "$stem.p3t")
                val docUri = v2.documents.create(parentUri, targetName, directory = false)
                v2.documents.writeNew(docUri).use { out -> out.write(compiled) }

                // Salva também cópia local verificável em exports/ para inspeção rápida.
                val localCopy = File(File(workspaceRoot, "exports"), targetName)
                ThemePkgInstallerBuilder.writeFileAtomically(localCopy, compiled)
                synchronized(lock) {
                    lastExportedP3tPath = localCopy.canonicalPath
                    lastVerification = verification
                }
                "${t("export.exportP3tSaf")} · $targetName"
            }

            "export.buildProjectPkg" -> return { onProgress ->
                val (curr, stem, cid, fin) = synchronized(lock) {
                    val p = project ?: error(t("project.emptyTitle"))
                    val s = P3tCxmlEngine.sanitizeFileStem(exportFileStemInput.ifBlank { p.metadata.name })
                    Quad(p, s, exportContentIdInput.trim(), exportFinalized)
                }
                ensureProjectPassesBlockingAudit(curr)
                val exportsDir = File(workspaceRoot, "exports")
                Files.createDirectories(exportsDir.toPath())
                val outP3t = nextExport(exportsDir, "$stem.p3t")
                val outPkg = nextExport(exportsDir, "$stem.pkg")
                val result = ThemePkgInstallerBuilder.buildFromRebuiltProject(
                    project = curr,
                    blobResolver = { slot ->
                        draftStore.readProjectBlobOrNull(curr.projectId, slot)
                            ?: throw IllegalStateException(t("val.missingAssetError"))
                    },
                    outputP3tFile = outP3t,
                    outputPkgFile = outPkg,
                    customContentId = cid.takeIf { it.isNotEmpty() },
                    finalized = fin,
                    packager = host as dev.celldroid.api.ThemePackageService,
                    onProgress = onProgress,
                )
                synchronized(lock) {
                    lastExportedP3tPath = result.sourceP3tPath
                    lastGeneratedPkgPath = result.outputPkgPath
                    lastVerification = result.verification
                }
                "${t("export.buildProjectPkg")} · ${outPkg.name} (${result.contentId})"
            }

            "export.verifyLast" -> return { onProgress ->
                val (curr, lastPath) = synchronized(lock) {
                    val p = project ?: error(t("project.emptyTitle"))
                    val lp = lastExportedP3tPath.takeIf { it.isNotBlank() } ?: error(t("status.error"))
                    p to lp
                }
                val p3tFile = File(lastPath)
                onProgress(0.4f, p3tFile.name)
                val bytes = P3tCxmlEngine.readP3tFile(p3tFile)
                val verification = P3tCxmlEngine.verifyRebuiltP3t(
                    rebuiltBytes = bytes,
                    fileName = p3tFile.name,
                    project = curr,
                    blobResolver = { slot ->
                        draftStore.readProjectBlobOrNull(curr.projectId, slot)
                            ?: throw IllegalStateException(t("val.missingAssetError"))
                    },
                )
                synchronized(lock) {
                    lastVerification = verification
                }
                require(verification.passed) { verification.details.joinToString("; ") }
                t("val.verifyPassed")
            }

            "export.pickReadyP3t" -> return { onProgress ->
                val v2 = requireNotNull(hostV2) { "SAF indisponível" }
                val uri = v2.documents.pick(directory = false) ?: throw OperationCancelledSilently()
                onProgress(0.35f, uri)
                val temp = v2.documents.importFile(uri)
                try {
                    val rawName = runCatching { host.storage.resolveDisplayName(uri) }
                        .getOrDefault(temp.name)
                    val safeStem = P3tCxmlEngine.sanitizeFileStem(rawName.substringBeforeLast('.'))
                    val readyDir = File(workspaceRoot, "ready")
                    Files.createDirectories(readyDir.toPath())
                    val readyCopy = File(readyDir, "$safeStem.p3t")
                    ThemePkgInstallerBuilder.writeFileAtomically(readyCopy, P3tCxmlEngine.readP3tFile(temp))
                    synchronized(lock) {
                        readyP3tPathInput = readyCopy.canonicalPath
                    }
                    "${t("export.pickReadyP3t")} · ${readyCopy.name}"
                } finally {
                    temp.delete()
                }
            }

            "export.packReadyPkg" -> return { onProgress ->
                val (rawReadyPath, cid, fin) = synchronized(lock) {
                    Triple(readyP3tPathInput.trim(), exportContentIdInput.trim(), exportFinalized)
                }
                require(rawReadyPath.isNotEmpty()) { t("status.error") }
                var tempReady: File? = null
                try {
                    val readyFile = if (rawReadyPath.startsWith("content://")) {
                        val (bytes, display) = readExternalBytesAndName(rawReadyPath, P3tCxmlEngine.MAX_P3T_BYTES)
                        val stem = P3tCxmlEngine.sanitizeFileStem(display.substringBeforeLast('.'))
                        val readyDir = File(workspaceRoot, "ready")
                        Files.createDirectories(readyDir.toPath())
                        File(readyDir, "$stem.p3t").also { f ->
                            tempReady = f
                            ThemePkgInstallerBuilder.writeFileAtomically(f, bytes)
                        }
                    } else {
                        resolveLocalFile(rawReadyPath)
                    }
                    val exportsDir = File(workspaceRoot, "exports")
                    Files.createDirectories(exportsDir.toPath())
                    val stem = P3tCxmlEngine.sanitizeFileStem(readyFile.nameWithoutExtension)
                    val outPkg = nextExport(exportsDir, "${stem}_direct.pkg")
                    val result = ThemePkgInstallerBuilder.buildFromReadyP3t(
                        readyP3tFile = readyFile,
                        outputPkgFile = outPkg,
                        customContentId = cid.takeIf { it.isNotEmpty() },
                        finalized = fin,
                        packager = host as dev.celldroid.api.ThemePackageService,
                        onProgress = onProgress,
                    )
                    synchronized(lock) {
                        lastGeneratedPkgPath = result.outputPkgPath
                    }
                    "${t("export.packReadyPkg")} · ${outPkg.name} (${result.p3tBytes} B)"
                } finally {
                    tempReady?.delete()
                }
            }
        }

        return null
    }

    // ------------------------------------------------------------------------- Async Task Runner

    private class OperationCancelledSilently : RuntimeException()

    private data class Quad<A, B, C, D>(val first: A, val second: B, val third: C, val fourth: D)

    private fun runAsyncTask(
        actionId: String,
        block: suspend (onProgress: (Float?, String) -> Unit) -> String,
    ) {
        synchronized(lock) {
            if (!scope.isActive || busy) return
            busy = true
            statusMessage = t("status.running")
            refreshAllPagesLocked()
        }
        scope.launch {
            try {
                val summary = host.tasks.runProgressTask(
                    title = t("module.name"),
                    detail = t("status.running"),
                ) { hostProgress ->
                    block { fraction, detail ->
                        hostProgress(fraction, detail)
                    }
                }
                synchronized(lock) {
                    if (!scope.isActive) return@synchronized
                    busy = false
                    statusMessage = null
                    appendLogLocked(UiSeverity.SUCCESS, summary)
                    refreshAllPagesLocked()
                }
            } catch (_: OperationCancelledSilently) {
                synchronized(lock) {
                    if (!scope.isActive) return@synchronized
                    busy = false
                    statusMessage = null
                    refreshAllPagesLocked()
                }
            } catch (e: CancellationException) {
                synchronized(lock) {
                    if (scope.isActive) {
                        busy = false
                        statusMessage = null
                        refreshAllPagesLocked()
                    }
                }
                throw e
            } catch (e: ReadyP3tNotStructuredException) {
                synchronized(lock) {
                    if (!scope.isActive) return@synchronized
                    busy = false
                    val msg = t("val.readyNotStructured")
                    statusMessage = msg
                    appendLogLocked(UiSeverity.ERROR, msg)
                    refreshAllPagesLocked()
                }
            } catch (e: Throwable) {
                synchronized(lock) {
                    if (!scope.isActive) return@synchronized
                    busy = false
                    val detail = e.message?.takeIf { it.isNotBlank() && !it.startsWith("java.") }
                        ?.let { if (host.strings.has(it)) t(it) else it }
                        ?: t("status.error")
                    statusMessage = detail
                    appendLogLocked(UiSeverity.ERROR, "$actionId · $detail")
                    refreshAllPagesLocked()
                }
            }
        }
    }

    // ------------------------------------------------------------------------- Domain Helpers

    private fun openProjectOrDraftFromPathOrUri(rawTarget: String): String {
        if (rawTarget.startsWith("content://")) {
            val (bytes, name) = readExternalBytesAndName(rawTarget, P3tCxmlEngine.MAX_P3T_BYTES)
            val loaded = P3tCxmlEngine.importP3tToProject(bytes, name, workspaceRoot)
            activateLoadedProject(loaded)
            return "${t("project.openPath")} · ${loaded.metadata.name}"
        }
        val file = resolveLocalFile(rawTarget)
        if (file.isDirectory || file.extension.equals("p3tproj", ignoreCase = true) || file.name.startsWith("manifest.json")) {
            val loaded = draftStore.loadOrRecoverDraft(file.canonicalPath)
            val all = draftStore.listDrafts()
            synchronized(lock) {
                drafts = all
            }
            activateLoadedProject(loaded)
            return "${t("draft.load")} · ${loaded.metadata.name}"
        }
        return openImportedFileAsProject(file, file.name)
    }

    private fun openImportedFileAsProject(file: File, displayName: String): String {
        if (displayName.endsWith(".p3tproj", ignoreCase = true)) {
            val loaded = draftStore.loadOrRecoverDraft(file.canonicalPath)
            activateLoadedProject(loaded)
            return "${t("draft.load")} · ${loaded.metadata.name}"
        }
        val raw = P3tCxmlEngine.readP3tFile(file)
        val loaded = P3tCxmlEngine.importP3tToProject(raw, displayName, workspaceRoot)
        activateLoadedProject(loaded)
        return "${t("project.openPath")} · ${loaded.metadata.name} (${loaded.assets.size})"
    }

    private fun activateLoadedProject(loaded: ThemeProjectState) {
        synchronized(lock) {
            history.clear()
            project = loaded
            standaloneInspection = null
            lastVerification = null
            exportFileStemInput = P3tCxmlEngine.sanitizeFileStem(
                loaded.sourceFileName.substringBeforeLast('.').ifBlank { loaded.metadata.name },
            )
            syncDefaultPresetForSelectedSlotLocked()
        }
    }

    private fun replaceSelectedSlotBytes(bytes: ByteArray, sourceFileName: String): String {
        val (curr, slot) = synchronized(lock) {
            val p = project ?: error(t("project.emptyTitle"))
            val s = p.assets.firstOrNull { it.slotId == p.selectedSlotId } ?: error(t("studio.emptyAsset"))
            p to s
        }
        val report = ThemeAssetValidator.validate(bytes, slot.category, slot.attrName, isOriginalUntouched = false)
        require(report.validFormat) { t("val.formatInvalid") }

        val ext = ThemeAssetValidator.extensionForKind(report.formatKind)
        val blobsDir = P3tCxmlEngine.prepareProjectBlobsDir(workspaceRoot, curr.projectId)
        val newBlobName = "${slot.slotId}_rep_${UUID.randomUUID().toString().take(6)}.$ext"
        P3tCxmlEngine.writeBlobSafely(blobsDir, newBlobName, bytes)
        val newSha = ThemeAssetValidator.sha256Hex(bytes)
        val newDisplay = P3tCxmlEngine.sanitizeOutputFileName(
            sourceFileName.substringBeforeLast('.', slot.logicalId) + ".$ext",
            fallback = "${slot.logicalId}.$ext",
        )

        synchronized(lock) {
            val active = project ?: return@synchronized
            history.recordBeforeChange(active)
            project = active.copy(
                assets = active.assets.map { item ->
                    if (item.slotId == slot.slotId) {
                        item.copy(
                            displayName = newDisplay,
                            formatKind = report.formatKind,
                            blobFileName = newBlobName,
                            currentSha256 = newSha,
                            sizeBytes = bytes.size,
                            state = if (item.originalBlobFileName != null) {
                                ThemeAssetState.MODIFIED
                            } else {
                                ThemeAssetState.ADDED
                            },
                        )
                    } else {
                        item
                    }
                },
            )
        }
        return "${t("assets.replacePath")} · $newDisplay (${report.formatKind})"
    }

    private fun addNewAssetSlot(
        bytes: ByteArray,
        sourceFileName: String,
        category: ThemeAssetCategory,
        rawIdInput: String,
    ): String {
        val curr = synchronized(lock) { project } ?: error(t("project.emptyTitle"))
        val attrName = when (category) {
            ThemeAssetCategory.PREVIEW -> "icon"
            ThemeAssetCategory.BACKGROUND -> "hd"
            else -> "src"
        }
        val report = ThemeAssetValidator.validate(bytes, category, attrName, isOriginalUntouched = false)
        require(report.validFormat) { t("val.formatInvalid") }

        val cleanLogical = P3tCxmlEngine.sanitizeToken(
            rawIdInput.ifBlank { sourceFileName.substringBeforeLast('.') },
        ).ifBlank { defaultLogicalIdForCategory(category, curr.assets.size + 1) }

        val ext = ThemeAssetValidator.extensionForKind(report.formatKind)
        val slotId = "slot_${curr.assets.size + 1}_${UUID.randomUUID().toString().take(6)}"
        val blobName = "${slotId}_add.$ext"
        val blobsDir = P3tCxmlEngine.prepareProjectBlobsDir(workspaceRoot, curr.projectId)
        P3tCxmlEngine.writeBlobSafely(blobsDir, blobName, bytes)
        val sha = ThemeAssetValidator.sha256Hex(bytes)

        val elementTag = when (category) {
            ThemeAssetCategory.PREVIEW -> "info"
            ThemeAssetCategory.ICON -> "icon"
            ThemeAssetCategory.BACKGROUND -> "bgimage"
            ThemeAssetCategory.SOUND -> "se"
            ThemeAssetCategory.POINTER -> "pointer"
            ThemeAssetCategory.OTHER -> "resource"
        }
        val displayName = "$cleanLogical.$ext"
        val newSlot = ThemeAssetSlot(
            slotId = slotId,
            displayName = displayName,
            logicalId = cleanLogical,
            elementTag = elementTag,
            attrName = attrName,
            category = category,
            formatKind = report.formatKind,
            blobFileName = blobName,
            originalBlobFileName = null,
            originalStoredFileName = null,
            originalSha256 = null,
            currentSha256 = sha,
            sizeBytes = bytes.size,
            compressInP3t = true,
            state = ThemeAssetState.ADDED,
        )

        synchronized(lock) {
            val active = project ?: return@synchronized
            history.recordBeforeChange(active)
            val nextIndex = active.assets.size + 2
            project = active.copy(
                assets = active.assets + newSlot,
                selectedSlotId = newSlot.slotId,
            )
            newAssetIdInput = defaultLogicalIdForCategory(category, nextIndex)
            syncDefaultPresetForSelectedSlotLocked()
        }
        return "${t("assets.stateAdded")} · $displayName"
    }

    private fun ensureProjectPassesBlockingAudit(curr: ThemeProjectState) {
        val audit = ThemeProjectAuditor.audit(
            project = curr,
            blobResolver = { slot -> draftStore.readProjectBlobOrNull(curr.projectId, slot) },
            strings = host.strings,
        )
        if (audit.hasBlockingErrors) {
            val firstErr = audit.checks.firstOrNull { it.severity == UiSeverity.ERROR }
            val detail = firstErr?.let { "${it.label}: ${it.detail}".trimEnd(':', ' ') } ?: t("status.error")
            throw IllegalArgumentException(detail)
        }
    }

    private fun updateMetadataLocked(coalesceKey: String, transform: (ThemeMetadata) -> ThemeMetadata) {
        val curr = project ?: return
        val updatedMeta = transform(curr.metadata)
        if (updatedMeta == curr.metadata) return
        history.recordBeforeChange(curr, coalesceKey = coalesceKey)
        project = curr.copy(metadata = updatedMeta)
        refreshPageLocked(PAGE_PROJECT)
        refreshPageLocked(PAGE_EXPORT)
    }

    private fun syncExportStemIfBlankLocked(p: ThemeProjectState) {
        if (exportFileStemInput.isBlank()) {
            exportFileStemInput = P3tCxmlEngine.sanitizeFileStem(p.metadata.name)
        }
    }

    private fun syncDefaultPresetForSelectedSlotLocked() {
        val slot = project?.let { p -> p.assets.firstOrNull { it.slotId == p.selectedSlotId } } ?: return
        val flattenDefault = slot.category == ThemeAssetCategory.BACKGROUND
        imageSpec = ImageAdjustSpec(
            preset = DimensionPreset.KEEP,
            customWidth = imageSpec.customWidth,
            customHeight = imageSpec.customHeight,
            flattenAlpha = flattenDefault,
        )
    }

    private fun defaultLogicalIdForCategory(cat: ThemeAssetCategory, index: Int): String = when (cat) {
        ThemeAssetCategory.PREVIEW -> "preview_icon"
        ThemeAssetCategory.ICON -> "icon_custom_$index"
        ThemeAssetCategory.BACKGROUND -> "bg_custom_$index"
        ThemeAssetCategory.SOUND -> "se_custom_$index"
        ThemeAssetCategory.POINTER -> "pointer_$index"
        ThemeAssetCategory.OTHER -> "res_$index"
    }

    private fun readExternalBytesAndName(uriOrPath: String, maxBytes: Int): Pair<ByteArray, String> {
        if (uriOrPath.startsWith("content://")) {
            val name = runCatching { host.storage.resolveDisplayName(uriOrPath) }
                .getOrDefault("theme.p3t")
                .ifBlank { "theme.p3t" }
            val bytes = host.storage.readBytes(uriOrPath, maxBytes)
            return bytes to name
        }
        val file = resolveLocalFile(uriOrPath)
        return readBoundedFileBytes(file, maxBytes) to file.name
    }

    private fun resolveLocalFile(rawPath: String): File {
        val file = if (rawPath.startsWith("file:")) File(URI(rawPath)) else File(rawPath)
        require(file.isAbsolute && file.exists() && !Files.isSymbolicLink(file.toPath())) {
            "Caminho não encontrado: $rawPath"
        }
        runCatching { host.storage.resolveDisplayName(file.path) }
        return file.canonicalFile
    }

    private fun readBoundedFileBytes(file: File, maxBytes: Int): ByteArray {
        if (!file.isFile || Files.isSymbolicLink(file.toPath())) {
            throw IOException("Arquivo inválido: ${file.name}")
        }
        val size = file.length()
        require(size in 1L..maxBytes.toLong()) { "Tamanho de arquivo fora dos limites ($size B)" }
        val buf = ByteArray(size.toInt())
        java.io.DataInputStream(Files.newInputStream(file.toPath(), LinkOption.NOFOLLOW_LINKS)).use { input ->
            input.readFully(buf)
            require(input.read() == -1) { "Tamanho do arquivo mudou durante a leitura" }
        }
        return buf
    }

    private fun resolveUniqueSafChildName(v2: ModuleServicesV2, parentUri: String, desiredName: String): String {
        val existing = runCatching { v2.documents.list(parentUri).map { it.name.lowercase() }.toSet() }
            .getOrDefault(emptySet())
        if (desiredName.lowercase() !in existing) return desiredName
        val dot = desiredName.lastIndexOf('.')
        val stem = if (dot > 0) desiredName.substring(0, dot) else desiredName
        val ext = if (dot > 0) desiredName.substring(dot) else ""
        var seq = 2
        while (true) {
            val candidate = "${stem}_$seq$ext"
            if (candidate.lowercase() !in existing) return candidate
            seq++
        }
    }

    private fun disambiguateFileName(baseName: String, usedLowercase: MutableSet<String>): String {
        if (usedLowercase.add(baseName.lowercase())) return baseName
        val dot = baseName.lastIndexOf('.')
        val stem = if (dot > 0) baseName.substring(0, dot) else baseName
        val ext = if (dot > 0) baseName.substring(dot) else ""
        var idx = 2
        while (true) {
            val next = "${stem}_$idx$ext"
            if (usedLowercase.add(next.lowercase())) return next
            idx++
        }
    }

    private fun appendLogLocked(level: UiSeverity, message: String) {
        val ts = TIME_FMT.format(Instant.now().atZone(ZoneId.systemDefault()))
        consoleLines = (consoleLines + ConsoleLineItem(timestamp = ts, level = level, message = message)).takeLast(60)
    }

    // ------------------------------------------------------------------------- Declarative Page Rendering

    private fun t(key: String): String = if (host.strings.has(key)) host.strings.get(key) else key

    private fun refreshAllPagesLocked() {
        for (i in 0 until PAGE_COUNT) {
            pageFlows[i].value = renderPageLocked(i)
        }
    }

    private fun refreshPageLocked(pageIndex: Int) {
        pageFlows[pageIndex].value = renderPageLocked(pageIndex)
    }

    private fun renderPageLocked(pageIndex: Int): ModuleScreenSpec = when (pageIndex) {
        PAGE_PROJECT -> renderProjectPageLocked()
        PAGE_ASSETS -> renderAssetsPageLocked()
        PAGE_STUDIO -> renderStudioPageLocked()
        else -> renderExportPageLocked()
    }

    private fun historyActionsLocked(): List<UiAction> {
        if (project == null) return emptyList()
        return listOf(
            UiAction(
                id = "history.undo",
                label = "${t("history.undo")} (${history.undoCount})",
                iconName = "autorenew",
                enabled = !busy && history.canUndo,
                payload = mapOf("style" to "secondary"),
            ),
            UiAction(
                id = "history.redo",
                label = "${t("history.redo")} (${history.redoCount})",
                iconName = "refresh",
                enabled = !busy && history.canRedo,
                payload = mapOf("style" to "secondary"),
            ),
        )
    }

    // ---- Página 0: Projeto ----
    private fun renderProjectPageLocked(): ModuleScreenSpec {
        val curr = project
        val interrupted = drafts.firstOrNull { it.health == DraftHealthStatus.INTERRUPTED }
        val banner = if (interrupted != null) {
            UiBanner(
                title = t("draft.interruptedBannerTitle"),
                body = "${t("draft.interruptedBannerBody")} (${interrupted.themeName})",
                severity = UiSeverity.WARNING,
                action = UiAction(
                    id = "draft.recoverBanner",
                    label = t("draft.recover"),
                    iconName = "autorenew",
                    enabled = !busy,
                ),
            )
        } else {
            null
        }

        val nodes = buildList {
            // Card de abertura/início
            add(
                UiNode.CardGroup(
                    id = "proj_source_card",
                    title = t("project.startSection"),
                    children = buildList {
                        add(UiNode.TextBlock(t("project.startHint"), style = "small"))
                        add(
                            UiNode.TextFieldRow(
                                id = "proj_path_field",
                                actionId = "proj.pathInput",
                                label = t("project.pathLabel"),
                                value = projectPathInput,
                                placeholder = t("project.pathPlaceholder"),
                                enabled = !busy,
                            ),
                        )
                        val startButtons = buildList {
                            add(UiAction("proj.newBlank", t("project.newBlank"), iconName = "autofix", enabled = !busy))
                            if (hostV2 != null) {
                                add(UiAction("proj.pickP3t", t("project.pickP3t"), iconName = "folder_open", enabled = !busy))
                            }
                            add(
                                UiAction(
                                    id = "proj.openPath",
                                    label = t("project.openPath"),
                                    iconName = "open",
                                    enabled = !busy && projectPathInput.isNotBlank(),
                                ),
                            )
                            add(
                                UiAction(
                                    id = "proj.inspectOnly",
                                    label = t("project.inspectOnly"),
                                    iconName = "search",
                                    enabled = !busy && (projectPathInput.isNotBlank() || hostV2 != null),
                                ),
                            )
                        }
                        add(UiNode.ActionButtonRow(startButtons))
                    },
                ),
            )

            // Inspeção avulsa (quando solicitada)
            standaloneInspection?.let { rep ->
                add(
                    UiNode.CardGroup(
                        id = "proj_inspect_card",
                        title = "${t("project.inspectOnly")} · ${rep.fileName}",
                        children = listOf(
                            UiNode.MetricRow(
                                label = t("project.originLabel"),
                                value = if (rep.structured) t("project.originStructured") else t("project.originFallback"),
                                severity = if (rep.structured) UiSeverity.SUCCESS else UiSeverity.WARNING,
                            ),
                            UiNode.MetricRow(
                                label = t("project.cxmlVersion"),
                                value = "0x" + rep.version.toUInt().toString(16).uppercase(),
                            ),
                            UiNode.MetricRow(
                                label = t("project.assetCount"),
                                value = "${rep.assets.size} (${rep.totalFileSizeBytes} B)",
                            ),
                            UiNode.MetricRow(
                                label = t("meta.name"),
                                value = "${rep.metadata.name} · v${rep.metadata.version}",
                            ),
                            UiNode.VirtualTreeViewerSlot(
                                id = "proj_inspect_tree",
                                actionId = "",
                                title = t("assets.treeTitle"),
                                items = rep.assets.map { a ->
                                    TreeSlotItem(
                                        path = "${a.role}/${a.name}",
                                        name = a.name,
                                        isDirectory = false,
                                        sizeBytes = a.sizeBytes.toLong(),
                                        meta = "${a.kind} · @${a.offsetInPayload}",
                                    )
                                },
                                multiSelect = false,
                            ),
                        ),
                    ),
                )
            }

            if (curr == null) {
                add(
                    UiNode.EmptyState(
                        title = t("project.emptyTitle"),
                        body = t("project.emptyBody"),
                        iconName = "wallpaper",
                        action = UiAction("proj.newBlank", t("project.newBlank"), iconName = "autofix", enabled = !busy),
                    ),
                )
            } else {
                val originText = when (curr.origin) {
                    ThemeProjectOrigin.BLANK -> t("project.originBlank")
                    ThemeProjectOrigin.STRUCTURED_P3T -> t("project.originStructured")
                    ThemeProjectOrigin.FALLBACK_P3T -> t("project.originFallback")
                    ThemeProjectOrigin.DRAFT -> t("project.originDraft")
                }
                add(
                    UiNode.CardGroup(
                        id = "proj_summary_card",
                        title = t("project.summarySection"),
                        children = listOf(
                            UiNode.MetricRow(t("project.originLabel"), originText, iconName = "info"),
                            UiNode.MetricRow(
                                t("project.cxmlVersion"),
                                "0x" + curr.tree.version.toUInt().toString(16).uppercase(),
                                iconName = "memory",
                            ),
                            UiNode.MetricRow(t("project.assetCount"), curr.assets.size.toString(), iconName = "image"),
                            UiNode.MetricRow(
                                t("project.preservedNodes"),
                                curr.tree.root.countNodes().toString(),
                                iconName = "verified",
                            ),
                            UiNode.MetricRow(
                                t("history.steps"),
                                "${history.undoCount} / ${history.redoCount}",
                                iconName = "autorenew",
                            ),
                        ),
                    ),
                )

                val metaErrors = curr.metadata.validate()
                fun errFor(field: String): String? = metaErrors[field]?.let(::t)

                add(
                    UiNode.CardGroup(
                        id = "proj_meta_card",
                        title = t("project.metaTitle"),
                        children = listOf(
                            UiNode.TextFieldRow(
                                id = "meta_name",
                                actionId = "meta.editName",
                                label = t("meta.name"),
                                value = curr.metadata.name,
                                errorText = errFor("name"),
                                enabled = !busy,
                            ),
                            UiNode.TextFieldRow(
                                id = "meta_author",
                                actionId = "meta.editAuthor",
                                label = t("meta.author"),
                                value = curr.metadata.author,
                                errorText = errFor("author"),
                                enabled = !busy,
                            ),
                            UiNode.TextFieldRow(
                                id = "meta_version",
                                actionId = "meta.editVersion",
                                label = t("meta.version"),
                                value = curr.metadata.version,
                                errorText = errFor("version"),
                                enabled = !busy,
                            ),
                            UiNode.TextFieldRow(
                                id = "meta_genre",
                                actionId = "meta.editGenre",
                                label = t("meta.genre"),
                                value = curr.metadata.genre,
                                errorText = errFor("genre"),
                                enabled = !busy,
                            ),
                            UiNode.TextFieldRow(
                                id = "meta_comment",
                                actionId = "meta.editComment",
                                label = t("meta.comment"),
                                value = curr.metadata.comment,
                                errorText = errFor("comment"),
                                singleLine = false,
                                enabled = !busy,
                            ),
                            UiNode.TextFieldRow(
                                id = "meta_url",
                                actionId = "meta.editUrl",
                                label = t("meta.url"),
                                value = curr.metadata.url,
                                placeholder = "https://",
                                errorText = errFor("url"),
                                enabled = !busy,
                            ),
                        ),
                    ),
                )
            }

            // Rascunhos locais e recuperação
            add(
                UiNode.CardGroup(
                    id = "proj_drafts_card",
                    title = t("draft.section"),
                    children = buildList {
                        add(
                            UiNode.ActionButtonRow(
                                listOf(
                                    UiAction(
                                        id = "draft.save",
                                        label = t("draft.save"),
                                        iconName = "save",
                                        enabled = !busy && curr != null,
                                    ),
                                    UiAction(
                                        id = "draft.refresh",
                                        label = t("draft.refresh"),
                                        iconName = "refresh",
                                        enabled = !busy,
                                        payload = mapOf("style" to "secondary"),
                                    ),
                                ),
                            ),
                        )
                        if (drafts.isNotEmpty()) {
                            val activeDraft = drafts.firstOrNull { it.draftId == selectedDraftId } ?: drafts.first()
                            add(
                                UiNode.ChipSelectorRow(
                                    id = "draft_selector",
                                    actionId = "draft.select",
                                    label = t("draft.listTitle"),
                                    options = drafts.map { d ->
                                        UiChipOption(d.draftId, "${d.themeName} (v${d.version})")
                                    },
                                    selectedIds = setOf(activeDraft.draftId),
                                ),
                            )
                            val (healthLabel, healthSeverity) = when (activeDraft.health) {
                                DraftHealthStatus.CLEAN -> t("draft.statusClean") to UiSeverity.SUCCESS
                                DraftHealthStatus.INTERRUPTED -> t("draft.statusInterrupted") to UiSeverity.WARNING
                                DraftHealthStatus.MISSING_ASSETS -> t("draft.statusMissingAssets") to UiSeverity.ERROR
                            }
                            add(
                                UiNode.MetricRow(
                                    label = "${activeDraft.themeName} · ${activeDraft.assetCount}",
                                    value = healthLabel,
                                    severity = healthSeverity,
                                ),
                            )
                            add(
                                UiNode.ActionButtonRow(
                                    listOf(
                                        UiAction(
                                            id = "draft.load",
                                            label = t("draft.load"),
                                            iconName = "folder_open",
                                            enabled = !busy,
                                        ),
                                        UiAction(
                                            id = "draft.recover",
                                            label = t("draft.recover"),
                                            iconName = "autorenew",
                                            enabled = !busy,
                                        ),
                                        UiAction(
                                            id = "draft.delete",
                                            label = t("draft.delete"),
                                            iconName = "delete",
                                            enabled = !busy,
                                            destructive = true,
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
            subtitle = t("module.description"),
            banner = banner,
            primaryActions = historyActionsLocked(),
            nodes = nodes,
            isBusy = busy,
            statusMessage = statusMessage,
        )
    }

    // ---- Página 1: Recursos ----
    private fun renderAssetsPageLocked(): ModuleScreenSpec {
        val curr = project
        if (curr == null) {
            return ModuleScreenSpec(
                title = t("module.name"),
                subtitle = t("tab.assets"),
                nodes = listOf(
                    UiNode.EmptyState(
                        title = t("project.emptyTitle"),
                        body = t("project.emptyBody"),
                        iconName = "wallpaper",
                        action = UiAction("proj.newBlank", t("project.newBlank"), iconName = "autofix", enabled = !busy),
                    ),
                ),
                isBusy = busy,
                statusMessage = statusMessage,
            )
        }

        val visibleAssets = if (assetCategoryFilter == "ALL") {
            curr.assets
        } else {
            curr.assets.filter { it.category.name == assetCategoryFilter }
        }
        val selectedSlot = curr.assets.firstOrNull { it.slotId == curr.selectedSlotId }

        val nodes = buildList {
            add(
                UiNode.ChipSelectorRow(
                    id = "assets_cat_filter",
                    actionId = "assets.filter",
                    label = t("assets.filterLabel"),
                    options = ASSET_FILTER_IDS.map { id -> UiChipOption(id, t("cat.$id")) },
                    selectedIds = setOf(assetCategoryFilter),
                ),
            )

            add(
                UiNode.VirtualTreeViewerSlot(
                    id = "assets_tree",
                    actionId = "assets.selectSlot",
                    title = t("assets.treeTitle"),
                    items = visibleAssets.map { slot ->
                        TreeSlotItem(
                            path = slot.slotId,
                            name = "${slot.displayName} · ${slot.elementTag}@${slot.attrName}",
                            isDirectory = false,
                            sizeBytes = slot.sizeBytes.toLong(),
                            meta = "${slot.formatKind} · ${assetStateLabelLocked(slot.state)}",
                        )
                    },
                    selectedPaths = setOfNotNull(curr.selectedSlotId),
                    searchQuery = assetTreeSearchQuery,
                    multiSelect = false,
                ),
            )

            add(
                UiNode.CardGroup(
                    id = "assets_manage_card",
                    title = t("assets.selectedSection"),
                    children = buildList {
                        if (selectedSlot != null) {
                            add(
                                UiNode.MetricRow(
                                    label = selectedSlot.displayName,
                                    value = "${t("cat.${selectedSlot.category.name}")} · ${selectedSlot.formatKind}",
                                    iconName = "image",
                                ),
                            )
                            add(
                                UiNode.ToggleRow(
                                    id = "assets_compress_toggle",
                                    actionId = "assets.toggleCompress",
                                    label = t("assets.compressToggle"),
                                    checked = selectedSlot.compressInP3t,
                                    enabled = !busy,
                                ),
                            )
                        }
                        add(
                            UiNode.TextFieldRow(
                                id = "assets_source_path",
                                actionId = "assets.sourcePathInput",
                                label = t("assets.replacePathLabel"),
                                value = assetSourcePathInput,
                                enabled = !busy,
                            ),
                        )
                        val manageActions = buildList {
                            if (hostV2 != null) {
                                add(
                                    UiAction(
                                        id = "assets.replacePick",
                                        label = t("assets.replacePick"),
                                        iconName = "folder_open",
                                        enabled = !busy && selectedSlot != null,
                                    ),
                                )
                            }
                            add(
                                UiAction(
                                    id = "assets.replacePath",
                                    label = t("assets.replacePath"),
                                    iconName = "edit",
                                    enabled = !busy && selectedSlot != null && assetSourcePathInput.isNotBlank(),
                                ),
                            )
                            add(
                                UiAction(
                                    id = "assets.extractOne",
                                    label = t("assets.extractOne"),
                                    iconName = "download",
                                    enabled = !busy && selectedSlot != null && selectedSlot.state != ThemeAssetState.MISSING,
                                ),
                            )
                            add(
                                UiAction(
                                    id = "assets.extractAll",
                                    label = t("assets.extractAll"),
                                    iconName = "archive",
                                    enabled = !busy && curr.assets.isNotEmpty(),
                                ),
                            )
                            if (hostV2 != null) {
                                add(
                                    UiAction(
                                        id = "assets.extractAllSaf",
                                        label = t("assets.extractAllSaf"),
                                        iconName = "save",
                                        enabled = !busy && curr.assets.isNotEmpty(),
                                    ),
                                )
                            }
                            add(
                                UiAction(
                                    id = "assets.remove",
                                    label = t("assets.remove"),
                                    iconName = "delete",
                                    enabled = !busy && selectedSlot != null,
                                    destructive = true,
                                ),
                            )
                        }
                        add(UiNode.ActionButtonRow(manageActions))
                    },
                ),
            )

            add(
                UiNode.CardGroup(
                    id = "assets_add_card",
                    title = t("assets.addSection"),
                    children = buildList {
                        add(
                            UiNode.ChipSelectorRow(
                                id = "assets_new_cat",
                                actionId = "assets.newCategory",
                                label = t("assets.newCategoryLabel"),
                                options = ADDABLE_CATEGORIES.map { cat ->
                                    UiChipOption(cat.name, t("cat.${cat.name}"))
                                },
                                selectedIds = setOf(newAssetCategory.name),
                            ),
                        )
                        add(
                            UiNode.TextFieldRow(
                                id = "assets_new_id",
                                actionId = "assets.newIdInput",
                                label = t("assets.newIdLabel"),
                                value = newAssetIdInput,
                                enabled = !busy,
                            ),
                        )
                        val addButtons = buildList {
                            add(
                                UiAction(
                                    id = "assets.addGenerated",
                                    label = t("assets.addGenerated"),
                                    iconName = "autofix",
                                    enabled = !busy,
                                ),
                            )
                            if (hostV2 != null) {
                                add(
                                    UiAction(
                                        id = "assets.addFromPick",
                                        label = t("assets.addFromPick"),
                                        iconName = "folder_open",
                                        enabled = !busy,
                                    ),
                                )
                            }
                            add(
                                UiAction(
                                    id = "assets.addFromPath",
                                    label = t("assets.addFromPath"),
                                    iconName = "open",
                                    enabled = !busy && assetSourcePathInput.isNotBlank(),
                                ),
                            )
                        }
                        add(UiNode.ActionButtonRow(addButtons))
                    },
                ),
            )
        }

        return ModuleScreenSpec(
            title = t("module.name"),
            subtitle = curr.metadata.name,
            primaryActions = historyActionsLocked(),
            nodes = nodes,
            isBusy = busy,
            statusMessage = statusMessage,
        )
    }

    // ---- Página 2: Imagem ----
    private fun renderStudioPageLocked(): ModuleScreenSpec {
        val curr = project
        val slot = curr?.assets?.firstOrNull { it.slotId == curr.selectedSlotId }
        if (curr == null || slot == null) {
            return ModuleScreenSpec(
                title = t("module.name"),
                subtitle = t("tab.studio"),
                nodes = listOf(
                    UiNode.EmptyState(
                        title = t("tab.studio"),
                        body = t("studio.emptyAsset"),
                        iconName = "image",
                    ),
                ),
                isBusy = busy,
                statusMessage = statusMessage,
            )
        }

        val rawBytes = draftStore.readProjectBlobOrNull(curr.projectId, slot)
        val valReport = if (rawBytes != null) {
            ThemeAssetValidator.validate(
                bytes = rawBytes,
                category = slot.category,
                attrName = slot.attrName,
                isOriginalUntouched = slot.state == ThemeAssetState.ORIGINAL,
            )
        } else {
            null
        }

        val isVisualImage = slot.formatKind == "PNG" || slot.formatKind == "JPEG"
        val isEditableImage = slot.formatKind == "PNG" || (slot.formatKind == "JPEG" && hostV2 != null)
        val previewBase64 = if (isVisualImage && rawBytes != null && rawBytes.size <= MAX_PREVIEW_BYTES) {
            val cacheKey = "${curr.projectId}:${slot.slotId}:${slot.currentSha256}"
            if (cacheKey != cachedPreviewKey) {
                cachedPreviewKey = cacheKey
                cachedPreviewBase64 = runCatching { host.media.encodeBase64(rawBytes) }.getOrNull()
            }
            cachedPreviewBase64
        } else {
            null
        }

        val nodes = buildList {
            if (isVisualImage) {
                val badge = buildString {
                    append(slot.formatKind)
                    if (valReport != null) {
                        if (valReport.hasAlphaChannel) append(" · RGBA") else if (slot.formatKind == "PNG") append(" · RGB")
                    }
                }
                add(
                    UiNode.MediaCanvasCardSlot(
                        id = "studio_canvas_${slot.slotId}",
                        title = slot.displayName,
                        subtitle = "${t("cat.${slot.category.name}")} · ${slot.sizeBytes} B",
                        imageBase64 = previewBase64,
                        widthPx = valReport?.widthPx,
                        heightPx = valReport?.heightPx,
                        formatLabel = badge,
                        zoomable = true,
                    ),
                )
            }

            val checks = if (valReport == null) {
                listOf(
                    AuditCheckItem(
                        id = "missing",
                        label = slot.displayName,
                        detail = t("val.missingAssetError"),
                        severity = UiSeverity.ERROR,
                    ),
                )
            } else {
                valReport.issues.map { issue ->
                    AuditCheckItem(
                        id = issue.id,
                        label = t(issue.messageKey),
                        detail = issue.detail,
                        severity = issue.severity,
                    )
                }
            }
            add(
                UiNode.AuditDiffViewSlot(
                    id = "studio_validation",
                    title = t("studio.validationTitle"),
                    checks = checks,
                ),
            )

            if (isEditableImage && rawBytes != null) {
                add(
                    UiNode.CardGroup(
                        id = "studio_adjust_card",
                        title = t("tab.studio"),
                        children = buildList {
                            add(
                                UiNode.ChipSelectorRow(
                                    id = "studio_preset",
                                    actionId = "studio.selectPreset",
                                    label = t("studio.presetLabel"),
                                    options = DimensionPreset.entries.map { p ->
                                        UiChipOption(p.name, t("preset.${p.name}"))
                                    },
                                    selectedIds = setOf(imageSpec.preset.name),
                                ),
                            )
                            if (imageSpec.preset == DimensionPreset.CUSTOM) {
                                val wErr = if (customWidthText.trim().toIntOrNull()
                                        ?.let { it in 1..PurePngCodec.MAX_DIMENSION } == true
                                ) null else t("val.dimensionsInvalid")
                                val hErr = if (customHeightText.trim().toIntOrNull()
                                        ?.let { it in 1..PurePngCodec.MAX_DIMENSION } == true
                                ) null else t("val.dimensionsInvalid")
                                add(
                                    UiNode.TextFieldRow(
                                        id = "studio_custom_w",
                                        actionId = "studio.customWidthInput",
                                        label = t("studio.customWidth"),
                                        value = customWidthText,
                                        errorText = wErr,
                                        enabled = !busy,
                                    ),
                                )
                                add(
                                    UiNode.TextFieldRow(
                                        id = "studio_custom_h",
                                        actionId = "studio.customHeightInput",
                                        label = t("studio.customHeight"),
                                        value = customHeightText,
                                        errorText = hErr,
                                        enabled = !busy,
                                    ),
                                )
                            }
                            add(
                                UiNode.ChipSelectorRow(
                                    id = "studio_fit",
                                    actionId = "studio.selectFitMode",
                                    label = t("studio.fitModeLabel"),
                                    options = FitMode.entries.map { f -> UiChipOption(f.name, t("fit.${f.name}")) },
                                    selectedIds = setOf(imageSpec.fitMode.name),
                                ),
                            )
                            add(
                                UiNode.ChipSelectorRow(
                                    id = "studio_anchor",
                                    actionId = "studio.selectAnchor",
                                    label = t("studio.anchorLabel"),
                                    options = CropAnchor.entries.map { a -> UiChipOption(a.name, t("anchor.${a.name}")) },
                                    selectedIds = setOf(imageSpec.anchor.name),
                                ),
                            )
                            add(
                                UiNode.ChipSelectorRow(
                                    id = "studio_trim",
                                    actionId = "studio.selectTrim",
                                    label = t("studio.trimLabel"),
                                    options = TRIM_STEPS.map { pct -> UiChipOption(pct.toString(), "${pct}%") },
                                    selectedIds = setOf(imageSpec.trimPercent.toString()),
                                ),
                            )
                            add(
                                UiNode.ChipSelectorRow(
                                    id = "studio_brightness",
                                    actionId = "studio.selectBrightness",
                                    label = t("studio.brightnessLabel"),
                                    options = TONE_STEPS.map { v ->
                                        UiChipOption(v.toString(), if (v > 0) "+$v" else v.toString())
                                    },
                                    selectedIds = setOf(imageSpec.brightness.toString()),
                                ),
                            )
                            add(
                                UiNode.ChipSelectorRow(
                                    id = "studio_contrast",
                                    actionId = "studio.selectContrast",
                                    label = t("studio.contrastLabel"),
                                    options = TONE_STEPS.map { v ->
                                        UiChipOption(v.toString(), if (v > 0) "+$v" else v.toString())
                                    },
                                    selectedIds = setOf(imageSpec.contrast.toString()),
                                ),
                            )
                            add(
                                UiNode.ToggleRow(
                                    id = "studio_flatten_alpha",
                                    actionId = "studio.toggleFlattenAlpha",
                                    label = t("studio.flattenAlpha"),
                                    checked = imageSpec.flattenAlpha,
                                    description = t("studio.flattenAlphaDesc"),
                                    enabled = !busy,
                                ),
                            )
                            val studioButtons = buildList {
                                add(
                                    UiAction(
                                        id = "studio.applyAdjust",
                                        label = t("studio.applyAdjust"),
                                        iconName = "autofix",
                                        enabled = !busy,
                                    ),
                                )
                                if (slot.originalBlobFileName != null && slot.state != ThemeAssetState.ORIGINAL) {
                                    add(
                                        UiAction(
                                            id = "studio.resetOriginal",
                                            label = t("studio.resetOriginal"),
                                            iconName = "autorenew",
                                            enabled = !busy,
                                        ),
                                    )
                                }
                            }
                            add(UiNode.ActionButtonRow(studioButtons))
                        },
                    ),
                )
            } else {
                add(UiNode.TextBlock(t("studio.nonImageHint"), severity = UiSeverity.INFO))
                if (slot.originalBlobFileName != null && slot.state != ThemeAssetState.ORIGINAL) {
                    add(
                        UiNode.ActionButtonRow(
                            listOf(
                                UiAction(
                                    id = "studio.resetOriginal",
                                    label = t("studio.resetOriginal"),
                                    iconName = "autorenew",
                                    enabled = !busy,
                                ),
                            ),
                        ),
                    )
                }
            }
        }

        return ModuleScreenSpec(
            title = t("module.name"),
            subtitle = slot.displayName,
            primaryActions = historyActionsLocked(),
            nodes = nodes,
            isBusy = busy,
            statusMessage = statusMessage,
        )
    }

    // ---- Página 3: Exportar ----
    private fun renderExportPageLocked(): ModuleScreenSpec {
        val curr = project
        val cidTrimmed = exportContentIdInput.trim()
        val cidError = if (cidTrimmed.isNotEmpty() && !ThemePkgInstallerBuilder.isValidContentId(cidTrimmed.uppercase())) {
            t("val.contentIdInvalid")
        } else {
            null
        }

        val audit = curr?.let { p ->
            ThemeProjectAuditor.audit(
                project = p,
                blobResolver = { slot -> draftStore.readProjectBlobOrNull(p.projectId, slot) },
                strings = host.strings,
            )
        }

        val nodes = buildList {
            if (curr != null && audit != null) {
                val extraChecks = buildList {
                    addAll(audit.checks)
                    lastVerification?.let { ver ->
                        add(
                            0,
                            AuditCheckItem(
                                id = "last_verify",
                                label = if (ver.passed) t("val.verifyPassed") else t("status.error"),
                                detail = "${ver.verifiedAssetCount}/${ver.expectedAssetCount} · ${ver.untouchedPreservedCount} ${t("assets.stateOriginal")}",
                                severity = if (ver.passed) UiSeverity.SUCCESS else UiSeverity.ERROR,
                            ),
                        )
                    }
                }
                add(
                    UiNode.AuditDiffViewSlot(
                        id = "export_audit",
                        title = t("export.auditTitle"),
                        checks = extraChecks,
                        diffs = audit.diffs,
                    ),
                )

                val canExportProject = !busy && !audit.hasBlockingErrors && cidError == null
                add(
                    UiNode.CardGroup(
                        id = "export_rebuild_card",
                        title = t("export.rebuildSection"),
                        children = buildList {
                            add(UiNode.TextBlock(t("export.rebuildHint"), style = "small"))
                            add(
                                UiNode.TextFieldRow(
                                    id = "export_stem_field",
                                    actionId = "export.fileStemInput",
                                    label = t("export.fileStemLabel"),
                                    value = exportFileStemInput,
                                    enabled = !busy,
                                ),
                            )
                            add(
                                UiNode.TextFieldRow(
                                    id = "export_cid_field",
                                    actionId = "export.contentIdInput",
                                    label = t("export.contentIdLabel"),
                                    value = exportContentIdInput,
                                    placeholder = "UP0001-THEM00001_00-CUSTOMTHEME00000",
                                    errorText = cidError,
                                    enabled = !busy,
                                ),
                            )
                            add(
                                UiNode.ToggleRow(
                                    id = "export_finalized_toggle",
                                    actionId = "export.toggleFinalized",
                                    label = t("export.finalizedToggle"),
                                    checked = exportFinalized,
                                    description = t("export.finalizedDesc"),
                                    enabled = !busy,
                                ),
                            )
                            val rebuildButtons = buildList {
                                add(
                                    UiAction(
                                        id = "export.rebuildP3t",
                                        label = t("export.rebuildP3t"),
                                        iconName = "save",
                                        enabled = canExportProject,
                                    ),
                                )
                                if (hostV2 != null) {
                                    add(
                                        UiAction(
                                            id = "export.exportP3tSaf",
                                            label = t("export.exportP3tSaf"),
                                            iconName = "folder_open",
                                            enabled = canExportProject,
                                        ),
                                    )
                                }
                                add(
                                    UiAction(
                                        id = "export.buildProjectPkg",
                                        label = t("export.buildProjectPkg"),
                                        iconName = "pkg",
                                        enabled = canExportProject,
                                    ),
                                )
                                add(
                                    UiAction(
                                        id = "export.verifyLast",
                                        label = t("export.verifyLast"),
                                        iconName = "verified",
                                        enabled = !busy && lastExportedP3tPath.isNotBlank(),
                                    ),
                                )
                                if (hostV2 != null) {
                                    add(
                                        UiAction(
                                            id = "export.openInPkgStudio",
                                            label = t("export.openInPkgStudio"),
                                            iconName = "open",
                                            enabled = !busy && lastGeneratedPkgPath.isNotBlank(),
                                        ),
                                    )
                                }
                            }
                            add(UiNode.ActionButtonRow(rebuildButtons))
                        },
                    ),
                )
            }

            // Seção independente: Empacotar P3T pronto em PKG (sem reconstruir)
            add(
                UiNode.CardGroup(
                    id = "export_ready_card",
                    title = t("export.readySection"),
                    children = buildList {
                        add(UiNode.TextBlock(t("export.readyHint"), style = "small"))
                        if (curr == null) {
                            add(
                                UiNode.TextFieldRow(
                                    id = "export_cid_ready_field",
                                    actionId = "export.contentIdInput",
                                    label = t("export.contentIdLabel"),
                                    value = exportContentIdInput,
                                    placeholder = "UP0001-THEM00001_00-CUSTOMTHEME00000",
                                    errorText = cidError,
                                    enabled = !busy,
                                ),
                            )
                            add(
                                UiNode.ToggleRow(
                                    id = "export_finalized_ready_toggle",
                                    actionId = "export.toggleFinalized",
                                    label = t("export.finalizedToggle"),
                                    checked = exportFinalized,
                                    description = t("export.finalizedDesc"),
                                    enabled = !busy,
                                ),
                            )
                        }
                        add(
                            UiNode.TextFieldRow(
                                id = "export_ready_path_field",
                                actionId = "export.readyPathInput",
                                label = t("export.readyPathLabel"),
                                value = readyP3tPathInput,
                                placeholder = t("project.pathPlaceholder"),
                                enabled = !busy,
                            ),
                        )
                        val readyButtons = buildList {
                            if (hostV2 != null) {
                                add(
                                    UiAction(
                                        id = "export.pickReadyP3t",
                                        label = t("export.pickReadyP3t"),
                                        iconName = "folder_open",
                                        enabled = !busy,
                                    ),
                                )
                            }
                            add(
                                UiAction(
                                    id = "export.packReadyPkg",
                                    label = t("export.packReadyPkg"),
                                    iconName = "pkg",
                                    enabled = !busy && readyP3tPathInput.isNotBlank() && cidError == null,
                                ),
                            )
                            if (curr == null && hostV2 != null) {
                                add(
                                    UiAction(
                                        id = "export.openInPkgStudio",
                                        label = t("export.openInPkgStudio"),
                                        iconName = "open",
                                        enabled = !busy && lastGeneratedPkgPath.isNotBlank(),
                                    ),
                                )
                            }
                        }
                        add(UiNode.ActionButtonRow(readyButtons))
                    },
                ),
            )

            if (lastExportedP3tPath.isNotBlank()) {
                add(UiNode.MetricRow(t("export.lastP3tMetric"), lastExportedP3tPath, iconName = "file", severity = UiSeverity.SUCCESS))
            }
            if (lastGeneratedPkgPath.isNotBlank()) {
                add(UiNode.MetricRow(t("export.lastPkgMetric"), lastGeneratedPkgPath, iconName = "pkg", severity = UiSeverity.SUCCESS))
            }
            if (lastExtractedDirPath.isNotBlank()) {
                add(UiNode.MetricRow(t("export.extractedMetric"), lastExtractedDirPath, iconName = "folder", severity = UiSeverity.INFO))
            }

            add(
                UiNode.LiveConsoleSlot(
                    id = "export_console",
                    actionId = "",
                    title = t("export.consoleTitle"),
                    statusLabel = t(if (busy) "status.running" else "status.idle"),
                    isRunning = busy,
                    lines = consoleLines,
                ),
            )
        }

        return ModuleScreenSpec(
            title = t("module.name"),
            subtitle = curr?.metadata?.name ?: t("tab.export"),
            primaryActions = historyActionsLocked(),
            nodes = nodes,
            isBusy = busy,
            statusMessage = statusMessage,
        )
    }

    private fun assetStateLabelLocked(state: ThemeAssetState): String = when (state) {
        ThemeAssetState.ORIGINAL -> t("assets.stateOriginal")
        ThemeAssetState.MODIFIED -> t("assets.stateModified")
        ThemeAssetState.ADDED -> t("assets.stateAdded")
        ThemeAssetState.MISSING -> t("assets.stateMissing")
    }

    companion object {
        private const val PAGE_PROJECT = 0
        private const val PAGE_ASSETS = 1
        private const val PAGE_STUDIO = 2
        private const val PAGE_EXPORT = 3
        private const val PAGE_COUNT = 4

        private const val PREF_FINALIZED = "export_finalized_han"
        private const val MAX_PREVIEW_BYTES = 8 * 1024 * 1024

        private val ASSET_FILTER_IDS = listOf("ALL", "PREVIEW", "ICON", "BACKGROUND", "SOUND", "POINTER", "OTHER")
        private val ADDABLE_CATEGORIES = listOf(
            ThemeAssetCategory.ICON,
            ThemeAssetCategory.BACKGROUND,
            ThemeAssetCategory.SOUND,
            ThemeAssetCategory.POINTER,
            ThemeAssetCategory.PREVIEW,
        )
        private val TRIM_STEPS = listOf(0, 5, 10, 15, 25)
        private val TONE_STEPS = listOf(-30, -15, 0, 15, 30)
        private val TIME_FMT: DateTimeFormatter = DateTimeFormatter.ofPattern("HH:mm:ss")
    }
}

private fun nextExport(dir: File, name: String): File {
    val first = File(dir, name)
    if (!first.exists()) return first
    return File(dir, "${first.nameWithoutExtension}-${java.util.UUID.randomUUID()}.${first.extension}")
}

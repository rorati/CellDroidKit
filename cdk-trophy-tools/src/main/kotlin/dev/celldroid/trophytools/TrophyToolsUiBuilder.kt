package dev.celldroid.trophytools

import dev.celldroid.api.ConsoleLineItem
import dev.celldroid.api.HostMediaService
import dev.celldroid.api.HostStringProvider
import dev.celldroid.api.ModuleScreenSpec
import dev.celldroid.api.TreeSlotItem
import dev.celldroid.api.UiAction
import dev.celldroid.api.UiBanner
import dev.celldroid.api.UiChipOption
import dev.celldroid.api.UiNode
import dev.celldroid.api.UiSeverity
import java.io.File
import java.util.Locale

internal enum class TrophyFilterKind(val id: String, val labelKey: String) {
    ALL("ALL", "grade.all"),
    PLATINUM("P", "grade.platinum"),
    GOLD("G", "grade.gold"),
    SILVER("S", "grade.silver"),
    BRONZE("B", "grade.bronze"),
    HIDDEN("HIDDEN", "grade.hidden"),
    ;

    fun matches(entry: TrophyEntryDef): Boolean = when (this) {
        ALL -> true
        PLATINUM -> entry.grade == TrophyGrade.PLATINUM
        GOLD -> entry.grade == TrophyGrade.GOLD
        SILVER -> entry.grade == TrophyGrade.SILVER
        BRONZE -> entry.grade == TrophyGrade.BRONZE
        HIDDEN -> entry.hidden
    }

    companion object {
        fun fromId(raw: String?): TrophyFilterKind =
            entries.firstOrNull { it.id.equals(raw?.trim(), ignoreCase = true) } ?: ALL
    }
}

internal enum class EditorTargetArea(val id: String, val labelKey: String) {
    TROPHIES("TROPHIES", "editor.targetTrophies"),
    GROUPS("GROUPS", "editor.targetGroups"),
    ;

    companion object {
        fun fromId(raw: String?): EditorTargetArea =
            entries.firstOrNull { it.id.equals(raw?.trim(), ignoreCase = true) } ?: TROPHIES
    }
}

internal data class TrophyUiSnapshot(
    val project: TrophyProject?,
    val isBusy: Boolean,
    val statusMessage: String?,
    val banner: UiBanner?,
    val undoCount: Int,
    val redoCount: Int,
    val pathInput: String,
    val imagePathInput: String,
    val discoveredFiles: List<File>,
    val activeLangId: String,
    val addLangCandidate: String,
    // Drafts da aba Projeto
    val draftNpCommId: String,
    val draftSetVersion: String,
    val draftParental: String,
    val draftTitleName: String,
    val draftTitleDetail: String,
    val draftPadIds: Boolean,
    val draftBaseGroupExplicit: Boolean,
    val draftBaseGroupName: String,
    val draftBaseGroupDetail: String,
    // Filtros e seleção da aba Troféus
    val filterGrade: TrophyFilterKind,
    val filterGroupId: Int?,
    val trophiesTreeQuery: String,
    val groupsTreeQuery: String,
    val selectedTrophyIndex: Int,
    val selectedGroupId: Int,
    // Rascunhos da aba Editor (Troféu)
    val editorTarget: EditorTargetArea,
    val autoRenumberOnMutate: Boolean,
    val draftTrophyId: String,
    val draftTrophyGrade: TrophyGrade,
    val draftTrophyHidden: Boolean,
    val draftTrophyGroupId: Int,
    val draftTrophyLinkPlatinum: Boolean,
    val draftTrophyName: String,
    val draftTrophyDetail: String,
    val draftNewTrophyName: String,
    val draftNewTrophyDetail: String,
    val draftNewTrophyGrade: TrophyGrade,
    val draftNewTrophyHidden: Boolean,
    // Rascunhos da aba Editor (Grupo)
    val draftGroupName: String,
    val draftGroupDetail: String,
    val reassignGroupOnDelete: Boolean,
    val draftNewGroupName: String,
    val draftNewGroupDetail: String,
    // Aba Exportar
    val selectedExportNamesUpper: Set<String>,
    val exportTreeQuery: String,
    val outputNameInput: String,
    val allowOverwrite: Boolean,
    val comparePathInput: String,
    val lastBuiltTrpPath: String?,
    val lastBackupPath: String?,
    val lastExtractedLabel: String?,
    val validationReport: TrophyValidationReport?,
    val comparisonReport: TrophyComparisonReport?,
    val logs: List<ConsoleLineItem>,
)

/**
 * Construtor declarativo puro das quatro páginas do Trophy Tools (`PagedModuleController`),
 * sem acoplamento a classes de plataforma Android.
 */
internal object TrophyToolsUiBuilder {

    fun buildAllPages(
        snap: TrophyUiSnapshot,
        strings: HostStringProvider,
        media: HostMediaService,
    ): List<ModuleScreenSpec> = listOf(
        buildProjectPage(snap, strings, media),
        buildTrophiesPage(snap, strings, media),
        buildEditorPage(snap, strings, media),
        buildExportPage(snap, strings),
    )

    private fun langLabel(strings: HostStringProvider, langId: String): String {
        if (langId == TrophyLanguageCatalog.DEFAULT_LANG_ID) return strings.get("lang.default")
        val spec = TrophyLanguageCatalog.findByCode(langId)
        return if (spec != null && strings.has(spec.labelKey)) {
            strings.get(spec.labelKey)
        } else {
            "TROP_${TrophyLanguageCatalog.normalizeCode(langId)}.SFM"
        }
    }

    private fun buildLanguageOptions(project: TrophyProject, strings: HostStringProvider): List<UiChipOption> {
        val options = ArrayList<UiChipOption>(1 + project.availableLanguages.size)
        options += UiChipOption(TrophyLanguageCatalog.DEFAULT_LANG_ID, strings.get("lang.default"))
        for (code in project.availableLanguages) {
            options += UiChipOption(code, langLabel(strings, code))
        }
        return options
    }

    private fun buildHistoryCard(snap: TrophyUiSnapshot, strings: HostStringProvider): UiNode.CardGroup =
        UiNode.CardGroup(
            id = "card.history",
            title = strings.get("history.section"),
            children = listOf(
                UiNode.MetricRow(
                    label = strings.get("history.section"),
                    value = strings.get("history.steps", snap.undoCount, snap.redoCount),
                    iconName = "autorenew",
                ),
                UiNode.ActionButtonRow(
                    actions = listOf(
                        UiAction(
                            id = "history.undo",
                            label = strings.get("history.undo"),
                            iconName = "refresh",
                            enabled = !snap.isBusy && snap.undoCount > 0,
                            payload = mapOf("style" to "secondary"),
                        ),
                        UiAction(
                            id = "history.redo",
                            label = strings.get("history.redo"),
                            iconName = "autorenew",
                            enabled = !snap.isBusy && snap.redoCount > 0,
                            payload = mapOf("style" to "secondary"),
                        ),
                    ),
                ),
            ),
        )

    // ------------------------------------------------------------------ Página 0: Projeto

    private fun buildProjectPage(
        snap: TrophyUiSnapshot,
        strings: HostStringProvider,
        media: HostMediaService,
    ): ModuleScreenSpec {
        val project = snap.project
        val signedBanner = if (project?.readOnlySignedConfig == true && snap.banner == null) {
            UiBanner(
                title = strings.get("project.signedBannerTitle"),
                body = strings.get("project.signedBannerBody"),
                severity = UiSeverity.WARNING,
            )
        } else {
            snap.banner
        }

        val nodes = buildList {
            add(
                UiNode.SectionHeader(
                    title = strings.get("project.sourceSection"),
                    subtitle = strings.get("project.sourceSubtitle"),
                ),
            )
            add(
                UiNode.TextFieldRow(
                    id = "field.projectPath",
                    actionId = "project.pathInput",
                    label = strings.get("project.pathLabel"),
                    value = snap.pathInput,
                    placeholder = strings.get("project.pathPlaceholder"),
                    enabled = !snap.isBusy,
                ),
            )
            add(
                UiNode.ActionButtonRow(
                    actions = listOf(
                        UiAction(
                            id = "project.newBlank",
                            label = strings.get("project.newBlank"),
                            iconName = "autofix",
                            enabled = !snap.isBusy,
                        ),
                        UiAction(
                            id = "project.pickFile",
                            label = strings.get("project.pickFile"),
                            iconName = "folder_open",
                            enabled = !snap.isBusy,
                        ),
                        UiAction(
                            id = "project.openPath",
                            label = strings.get("project.openPath"),
                            iconName = "search",
                            enabled = !snap.isBusy && snap.pathInput.isNotBlank(),
                        ),
                        UiAction(
                            id = "project.discover",
                            label = strings.get("project.discover"),
                            iconName = "folder",
                            enabled = !snap.isBusy,
                            payload = mapOf("style" to "secondary"),
                        ),
                    ),
                ),
            )

            if (snap.discoveredFiles.isNotEmpty()) {
                add(
                    UiNode.VirtualTreeViewerSlot(
                        id = "tree.discoveredFiles",
                        actionId = "project.selectDiscovered",
                        title = strings.get("project.discoveredTitle"),
                        items = snap.discoveredFiles.map { f ->
                            TreeSlotItem(
                                path = f.absolutePath,
                                name = f.name,
                                isDirectory = false,
                                sizeBytes = f.length(),
                                meta = f.extension.uppercase(Locale.ROOT),
                            )
                        },
                        selectedPaths = setOfNotNull(snap.pathInput.takeIf { it.isNotBlank() }),
                        multiSelect = false,
                    ),
                )
            }

            if (project == null) {
                add(
                    UiNode.EmptyState(
                        title = strings.get("project.emptyTitle"),
                        body = strings.get("project.emptyBody"),
                        iconName = "verified",
                        action = UiAction(
                            id = "project.newBlank",
                            label = strings.get("project.newBlank"),
                            iconName = "autofix",
                            enabled = !snap.isBusy,
                        ),
                    ),
                )
            } else {
                if (snap.undoCount > 0 || snap.redoCount > 0) {
                    add(buildHistoryCard(snap, strings))
                }

                add(UiNode.SectionHeader(title = strings.get("project.summarySection")))
                add(
                    UiNode.MetricRow(
                        label = strings.get("project.metricSource"),
                        value = project.sourcePath ?: project.sourceName,
                        iconName = "archive",
                    ),
                )
                add(
                    UiNode.MetricRow(
                        label = strings.get("project.metricFormat"),
                        value = "TRP v${project.trpVersion} · SFM ${project.confVersion}",
                        iconName = "verified",
                    ),
                )
                val sha1Text = when (project.sourceSha1Valid) {
                    true -> strings.get("project.metricSha1Valid", project.sourceHeaderSha1Hex?.take(12).orEmpty())
                    false -> strings.get("project.metricSha1Invalid", project.sourceComputedSha1Hex?.take(12).orEmpty())
                    null -> strings.get("project.metricSha1None")
                }
                val sha1Sev = when (project.sourceSha1Valid) {
                    true -> UiSeverity.SUCCESS
                    false -> UiSeverity.WARNING
                    null -> UiSeverity.INFO
                }
                add(
                    UiNode.MetricRow(
                        label = strings.get("project.metricSha1"),
                        value = sha1Text,
                        iconName = "fingerprint",
                        severity = sha1Sev,
                    ),
                )
                add(
                    UiNode.MetricRow(
                        label = strings.get("project.metricCounts"),
                        value = "${project.trophies.size} (${project.platinumCount}P / ${project.goldCount}G / ${project.silverCount}S / ${project.bronzeCount}B)",
                        iconName = "check_circle",
                    ),
                )
                add(
                    UiNode.MetricRow(
                        label = strings.get("project.metricHidden"),
                        value = project.hiddenCount.toString(),
                        iconName = "info",
                    ),
                )
                add(
                    UiNode.MetricRow(
                        label = strings.get("project.metricGroups"),
                        value = project.groups.size.toString(),
                        iconName = "folder",
                    ),
                )
                val langsDisplay = if (project.availableLanguages.isEmpty()) {
                    strings.get("lang.default")
                } else {
                    project.availableLanguages.joinToString(", ")
                }
                add(
                    UiNode.MetricRow(
                        label = strings.get("project.metricLanguages"),
                        value = langsDisplay,
                        iconName = "language",
                    ),
                )
                if (project.preservedEntries.isNotEmpty()) {
                    add(
                        UiNode.MetricRow(
                            label = strings.get("project.metricPreserved"),
                            value = project.preservedEntries.size.toString(),
                            iconName = "storage",
                        ),
                    )
                }

                // Capa ICON0.PNG
                val icon0 = project.icon0Bytes
                val icon0Info = icon0?.let { PngTools.validate(it).info }
                add(
                    UiNode.MediaCanvasCardSlot(
                        id = "media.icon0",
                        title = strings.get("project.bannerTitle"),
                        subtitle = strings.get("project.bannerSubtitle"),
                        imageBase64 = icon0?.let(media::encodeBase64),
                        widthPx = icon0Info?.width,
                        heightPx = icon0Info?.height,
                        formatLabel = if (icon0 != null) "PNG · ${icon0.size} B" else "",
                        actions = listOf(
                            UiAction(
                                id = "project.pickIcon0",
                                label = strings.get("project.pickIcon0"),
                                iconName = "image",
                                enabled = !snap.isBusy,
                            ),
                            UiAction(
                                id = "project.loadIcon0Path",
                                label = strings.get("project.loadIcon0Path"),
                                iconName = "folder_open",
                                enabled = !snap.isBusy && snap.imagePathInput.isNotBlank(),
                            ),
                            UiAction(
                                id = "project.resizeIcon0",
                                label = strings.get("project.resizeIcon0"),
                                iconName = "tune",
                                enabled = !snap.isBusy && icon0 != null,
                            ),
                            UiAction(
                                id = "project.generateIcon0",
                                label = strings.get("project.generateIcon0"),
                                iconName = "autofix",
                                enabled = !snap.isBusy,
                            ),
                        ),
                    ),
                )
                add(
                    UiNode.TextFieldRow(
                        id = "field.projectImagePath",
                        actionId = "project.imagePathInput",
                        label = strings.get("project.imagePathLabel"),
                        value = snap.imagePathInput,
                        placeholder = strings.get("project.imagePathPlaceholder"),
                        enabled = !snap.isBusy,
                    ),
                )

                // Metadados e traduções
                if (!project.readOnlySignedConfig) {
                    val activeLangText = langLabel(strings, snap.activeLangId)
                    val npErr = if (!TrophyValidationAndDiff.isValidNpCommId(snap.draftNpCommId)) {
                        strings.get("audit.npcommid.invalid", snap.draftNpCommId)
                    } else {
                        null
                    }
                    val verErr = if (!TrophyValidationAndDiff.isValidSetVersion(snap.draftSetVersion)) {
                        strings.get("audit.setver.invalid", snap.draftSetVersion)
                    } else {
                        null
                    }
                    val titleBytes = snap.draftTitleName.toByteArray(Charsets.UTF_8).size
                    val titleErr = when {
                        snap.draftTitleName.isBlank() -> strings.get("err.textEmpty")
                        titleBytes > TrophyValidationAndDiff.MAX_TITLE_UTF8_BYTES ->
                            strings.get("err.textTooLong", titleBytes, TrophyValidationAndDiff.MAX_TITLE_UTF8_BYTES)
                        else -> null
                    }
                    val detailBytes = snap.draftTitleDetail.toByteArray(Charsets.UTF_8).size
                    val detailErr = if (detailBytes > TrophyValidationAndDiff.MAX_DESCR_UTF8_BYTES) {
                        strings.get("err.textTooLong", detailBytes, TrophyValidationAndDiff.MAX_DESCR_UTF8_BYTES)
                    } else {
                        null
                    }

                    add(
                        UiNode.CardGroup(
                            id = "card.projectMeta",
                            title = strings.get("project.metaSection"),
                            children = buildList {
                                add(
                                    UiNode.ChipSelectorRow(
                                        id = "chips.projectLang",
                                        actionId = "project.selectLang",
                                        label = strings.get("project.activeLangLabel"),
                                        options = buildLanguageOptions(project, strings),
                                        selectedIds = setOf(snap.activeLangId),
                                    ),
                                )
                                add(
                                    UiNode.TextFieldRow(
                                        id = "field.npCommId",
                                        actionId = "project.metaNpCommId",
                                        label = strings.get("project.npCommIdLabel"),
                                        value = snap.draftNpCommId,
                                        errorText = npErr,
                                        enabled = !snap.isBusy,
                                    ),
                                )
                                add(
                                    UiNode.TextFieldRow(
                                        id = "field.setVersion",
                                        actionId = "project.metaSetVersion",
                                        label = strings.get("project.setVersionLabel"),
                                        value = snap.draftSetVersion,
                                        errorText = verErr,
                                        enabled = !snap.isBusy,
                                    ),
                                )
                                add(
                                    UiNode.TextFieldRow(
                                        id = "field.parental",
                                        actionId = "project.metaParental",
                                        label = strings.get("project.parentalLabel"),
                                        value = snap.draftParental,
                                        enabled = !snap.isBusy,
                                    ),
                                )
                                add(
                                    UiNode.TextFieldRow(
                                        id = "field.titleName.${snap.activeLangId}",
                                        actionId = "project.metaTitleName",
                                        label = strings.get("project.titleNameLabel", activeLangText),
                                        value = snap.draftTitleName,
                                        errorText = titleErr,
                                        enabled = !snap.isBusy,
                                    ),
                                )
                                add(
                                    UiNode.TextFieldRow(
                                        id = "field.titleDetail.${snap.activeLangId}",
                                        actionId = "project.metaTitleDetail",
                                        label = strings.get("project.titleDetailLabel", activeLangText),
                                        value = snap.draftTitleDetail,
                                        errorText = detailErr,
                                        singleLine = false,
                                        enabled = !snap.isBusy,
                                    ),
                                )
                                add(
                                    UiNode.ToggleRow(
                                        id = "toggle.padIds",
                                        actionId = "project.togglePadIds",
                                        label = strings.get("project.padIdsToggle"),
                                        description = strings.get("project.padIdsDesc"),
                                        checked = snap.draftPadIds,
                                        enabled = !snap.isBusy,
                                    ),
                                )
                                add(
                                    UiNode.ToggleRow(
                                        id = "toggle.baseGroup",
                                        actionId = "project.toggleBaseGroup",
                                        label = strings.get("project.baseGroupToggle"),
                                        checked = snap.draftBaseGroupExplicit,
                                        enabled = !snap.isBusy,
                                    ),
                                )
                                if (snap.draftBaseGroupExplicit) {
                                    add(
                                        UiNode.TextFieldRow(
                                            id = "field.baseGroupName.${snap.activeLangId}",
                                            actionId = "project.metaBaseGroupName",
                                            label = strings.get("project.baseGroupNameLabel", activeLangText),
                                            value = snap.draftBaseGroupName,
                                            enabled = !snap.isBusy,
                                        ),
                                    )
                                    add(
                                        UiNode.TextFieldRow(
                                            id = "field.baseGroupDetail.${snap.activeLangId}",
                                            actionId = "project.metaBaseGroupDetail",
                                            label = strings.get("project.baseGroupDetailLabel", activeLangText),
                                            value = snap.draftBaseGroupDetail,
                                            singleLine = false,
                                            enabled = !snap.isBusy,
                                        ),
                                    )
                                }
                                add(
                                    UiNode.ActionButtonRow(
                                        actions = listOf(
                                            UiAction(
                                                id = "project.applyMeta",
                                                label = strings.get("project.saveMeta"),
                                                iconName = "save",
                                                enabled = !snap.isBusy && npErr == null && verErr == null &&
                                                    titleErr == null && detailErr == null,
                                            ),
                                        ),
                                    ),
                                )
                            },
                        ),
                    )

                    // Gerenciamento de idiomas TROP_XX.SFM
                    val addable = TrophyLanguageCatalog.KNOWN_LANGUAGES
                        .filter { it.code !in project.availableLanguages }
                    add(
                        UiNode.CardGroup(
                            id = "card.projectLanguages",
                            title = strings.get("project.langManageTitle"),
                            children = buildList {
                                if (addable.isNotEmpty()) {
                                    val chosen = snap.addLangCandidate.takeIf { c -> addable.any { it.code == c } }
                                        ?: addable.first().code
                                    add(
                                        UiNode.ChipSelectorRow(
                                            id = "chips.addLangCandidate",
                                            actionId = "project.selectAddLangCandidate",
                                            label = strings.get("project.addLangCandidateLabel"),
                                            options = addable.map { spec ->
                                                UiChipOption(spec.code, strings.get(spec.labelKey))
                                            },
                                            selectedIds = setOf(chosen),
                                        ),
                                    )
                                }
                                add(
                                    UiNode.ActionButtonRow(
                                        actions = buildList {
                                            if (addable.isNotEmpty()) {
                                                add(
                                                    UiAction(
                                                        id = "project.addLanguage",
                                                        label = strings.get("project.addLanguage"),
                                                        iconName = "language",
                                                        enabled = !snap.isBusy,
                                                    ),
                                                )
                                            }
                                            if (snap.activeLangId != TrophyLanguageCatalog.DEFAULT_LANG_ID) {
                                                add(
                                                    UiAction(
                                                        id = "project.removeLanguage",
                                                        label = strings.get("project.removeLanguage"),
                                                        iconName = "delete",
                                                        destructive = true,
                                                        enabled = !snap.isBusy,
                                                    ),
                                                )
                                            }
                                        },
                                    ),
                                )
                            },
                        ),
                    )
                }
            }
        }

        return ModuleScreenSpec(
            title = strings.get("module.name"),
            subtitle = strings.get("module.description"),
            banner = signedBanner,
            nodes = nodes,
            isBusy = snap.isBusy,
            statusMessage = snap.statusMessage,
        )
    }

    // ------------------------------------------------------------------ Página 1: Troféus

    private fun buildTrophiesPage(
        snap: TrophyUiSnapshot,
        strings: HostStringProvider,
        media: HostMediaService,
    ): ModuleScreenSpec {
        val project = snap.project
        if (project == null) {
            return ModuleScreenSpec(
                title = strings.get("tab.trophies"),
                banner = snap.banner,
                isBusy = snap.isBusy,
                statusMessage = snap.statusMessage,
                nodes = listOf(
                    UiNode.EmptyState(
                        title = strings.get("project.emptyTitle"),
                        body = strings.get("project.emptyBody"),
                        iconName = "verified",
                    ),
                ),
            )
        }

        val activeLang = snap.activeLangId
        val activeLangText = langLabel(strings, activeLang)

        val groupOptions = buildList {
            add(UiChipOption("ALL", strings.get("trophies.groupAll")))
            add(UiChipOption("0", strings.get("trophies.groupBase")))
            for (g in project.groups) {
                val pad = TrophyProject.formatThreeDigits(g.id)
                add(UiChipOption(g.id.toString(), "GR$pad · ${g.textFor(activeLang).name}"))
            }
        }
        val selectedGroupChip = snap.filterGroupId?.toString() ?: "ALL"

        val groupTreeItems = buildList {
            val baseName = if (project.baseGroupExplicit) {
                val bt = if (activeLang == TrophyLanguageCatalog.DEFAULT_LANG_ID) {
                    project.baseGroupText
                } else {
                    project.baseGroupTranslations[activeLang] ?: project.baseGroupText
                }
                bt.name.ifBlank { strings.get("trophies.groupBase") }
            } else {
                project.titleFor(activeLang).name.ifBlank { strings.get("trophies.groupBase") }
            }
            val baseCount = project.trophies.count { it.groupId == 0 }
            add(
                TreeSlotItem(
                    path = "0",
                    name = "000 · $baseName",
                    isDirectory = true,
                    sizeBytes = project.icon0Bytes?.size?.toLong() ?: 0L,
                    meta = "$baseCount",
                ),
            )
            for (g in project.groups) {
                val gPad = TrophyProject.formatThreeDigits(g.id)
                val gCount = project.trophies.count { it.groupId == g.id }
                add(
                    TreeSlotItem(
                        path = g.id.toString(),
                        name = "GR$gPad · ${g.textFor(activeLang).name}",
                        isDirectory = true,
                        sizeBytes = project.groupIcons[g.id]?.size?.toLong() ?: 0L,
                        meta = "$gCount",
                    ),
                )
            }
        }

        val filteredIndexed = project.trophies.mapIndexedNotNull { index, entry ->
            val gradeMatch = snap.filterGrade.matches(entry)
            val groupMatch = snap.filterGroupId == null || entry.groupId == snap.filterGroupId
            if (gradeMatch && groupMatch) index to entry else null
        }

        val trophyTreeItems = filteredIndexed.map { (idx, entry) ->
            val idFormatted = TrophyProject.formatThreeDigits(entry.id)
            val text = entry.textFor(activeLang)
            val gradeLabel = strings.get(entry.grade.labelKey)
            val visTag = if (entry.hidden) strings.get("trophies.hiddenTag") else strings.get("trophies.visibleTag")
            val groupTag = if (entry.groupId == 0) "000" else "GR${TrophyProject.formatThreeDigits(entry.groupId)}"
            val iconBytes = project.trophyIcons[entry.id]
            TreeSlotItem(
                path = idx.toString(),
                name = "#$idFormatted [${entry.grade.code}] ${text.name}",
                isDirectory = false,
                sizeBytes = iconBytes?.size?.toLong() ?: 0L,
                meta = "$gradeLabel · $groupTag · $visTag",
            )
        }

        val safeSelectedIdx = snap.selectedTrophyIndex.coerceIn(0, (project.trophies.size - 1).coerceAtLeast(0))
        val selectedEntry = project.trophies.getOrNull(safeSelectedIdx)

        val nodes = buildList {
            add(UiNode.SectionHeader(title = strings.get("trophies.filterSection")))
            add(
                UiNode.ChipSelectorRow(
                    id = "chips.trophiesLang",
                    actionId = "trophies.selectLang",
                    label = strings.get("project.activeLangLabel"),
                    options = buildLanguageOptions(project, strings),
                    selectedIds = setOf(activeLang),
                ),
            )
            add(
                UiNode.ChipSelectorRow(
                    id = "chips.filterGrade",
                    actionId = "trophies.filterGrade",
                    label = strings.get("trophies.filterGradeLabel"),
                    options = TrophyFilterKind.entries.map { k -> UiChipOption(k.id, strings.get(k.labelKey)) },
                    selectedIds = setOf(snap.filterGrade.id),
                ),
            )
            if (project.groups.isNotEmpty()) {
                add(
                    UiNode.ChipSelectorRow(
                        id = "chips.filterGroup",
                        actionId = "trophies.filterGroup",
                        label = strings.get("trophies.filterGroupLabel"),
                        options = groupOptions,
                        selectedIds = setOf(selectedGroupChip),
                    ),
                )
            }

            add(
                UiNode.VirtualTreeViewerSlot(
                    id = "tree.groups",
                    actionId = "trophies.selectGroupTree",
                    title = strings.get("trophies.groupsTreeTitle"),
                    items = groupTreeItems,
                    selectedPaths = setOf(snap.selectedGroupId.toString()),
                    searchQuery = snap.groupsTreeQuery,
                    multiSelect = false,
                ),
            )

            if (trophyTreeItems.isEmpty()) {
                add(
                    UiNode.EmptyState(
                        title = strings.get("trophies.noMatchTitle"),
                        body = strings.get("trophies.noMatchBody"),
                        iconName = "search",
                    ),
                )
            } else {
                add(
                    UiNode.VirtualTreeViewerSlot(
                        id = "tree.trophies",
                        actionId = "trophies.selectTrophyTree",
                        title = strings.get("trophies.listTreeTitle"),
                        items = trophyTreeItems,
                        selectedPaths = setOf(safeSelectedIdx.toString()),
                        searchQuery = snap.trophiesTreeQuery,
                        multiSelect = false,
                    ),
                )
            }

            if (selectedEntry != null) {
                val entryText = selectedEntry.textFor(activeLang)
                val iconName = TrophyProject.trophyIconEntryName(selectedEntry.id)
                val iconBytes = project.trophyIcons[selectedEntry.id]
                val iconInfo = iconBytes?.let { PngTools.validate(it).info }
                val groupLabel = if (selectedEntry.groupId == 0) {
                    strings.get("trophies.groupBase")
                } else {
                    val gDef = project.groups.firstOrNull { it.id == selectedEntry.groupId }
                    val gPad = TrophyProject.formatThreeDigits(selectedEntry.groupId)
                    if (gDef != null) {
                        strings.get("trophies.groupItem", gPad, gDef.textFor(activeLang).name)
                    } else {
                        "GR$gPad"
                    }
                }

                add(UiNode.SectionHeader(title = strings.get("trophies.detailSection")))
                add(
                    UiNode.MediaCanvasCardSlot(
                        id = "media.inspectTrophy.$safeSelectedIdx",
                        title = strings.get("trophies.iconCardTitle", iconName),
                        subtitle = strings.get("trophies.iconCardSubtitle"),
                        imageBase64 = iconBytes?.let(media::encodeBase64),
                        widthPx = iconInfo?.width,
                        heightPx = iconInfo?.height,
                        formatLabel = if (iconBytes != null) "PNG · ${iconBytes.size} B" else "",
                    ),
                )
                add(
                    UiNode.MetricRow(
                        label = strings.get("trophies.metricIdGrade"),
                        value = "#${TrophyProject.formatThreeDigits(selectedEntry.id)} · ${strings.get(selectedEntry.grade.labelKey)} (${selectedEntry.grade.code})",
                        iconName = "verified",
                    ),
                )
                add(
                    UiNode.MetricRow(
                        label = strings.get("trophies.metricVisibility"),
                        value = if (selectedEntry.hidden) strings.get("trophies.hiddenTag") else strings.get("trophies.visibleTag"),
                        iconName = "info",
                    ),
                )
                add(
                    UiNode.MetricRow(
                        label = strings.get("trophies.metricGroup"),
                        value = groupLabel,
                        iconName = "folder",
                    ),
                )
                add(
                    UiNode.MetricRow(
                        label = strings.get("trophies.metricPlatinumLink"),
                        value = selectedEntry.platinumLinkId?.let { "#${TrophyProject.formatThreeDigits(it)}" }
                            ?: strings.get("trophies.metricNone"),
                        iconName = "link",
                    ),
                )
                add(
                    UiNode.MetricRow(
                        label = strings.get("trophies.metricName", activeLangText),
                        value = entryText.name,
                        iconName = "description",
                    ),
                )
                add(
                    UiNode.MetricRow(
                        label = strings.get("trophies.metricDetail", activeLangText),
                        value = entryText.detail,
                        iconName = "notes",
                    ),
                )
            }
        }

        return ModuleScreenSpec(
            title = strings.get("tab.trophies"),
            banner = snap.banner,
            nodes = nodes,
            isBusy = snap.isBusy,
            statusMessage = snap.statusMessage,
        )
    }

    // ------------------------------------------------------------------ Página 2: Editor

    private fun buildEditorPage(
        snap: TrophyUiSnapshot,
        strings: HostStringProvider,
        media: HostMediaService,
    ): ModuleScreenSpec {
        val project = snap.project
        if (project == null) {
            return ModuleScreenSpec(
                title = strings.get("tab.editor"),
                banner = snap.banner,
                isBusy = snap.isBusy,
                statusMessage = snap.statusMessage,
                nodes = listOf(
                    UiNode.EmptyState(
                        title = strings.get("project.emptyTitle"),
                        body = strings.get("project.emptyBody"),
                        iconName = "edit",
                    ),
                ),
            )
        }

        if (project.readOnlySignedConfig) {
            return ModuleScreenSpec(
                title = strings.get("tab.editor"),
                banner = UiBanner(
                    title = strings.get("project.signedBannerTitle"),
                    body = strings.get("project.signedBannerBody"),
                    severity = UiSeverity.WARNING,
                ),
                isBusy = snap.isBusy,
                statusMessage = snap.statusMessage,
                nodes = listOf(
                    UiNode.EmptyState(
                        title = strings.get("project.signedBannerTitle"),
                        body = strings.get("project.signedBannerBody"),
                        iconName = "security",
                    ),
                ),
            )
        }

        val activeLang = snap.activeLangId
        val activeLangText = langLabel(strings, activeLang)

        val nodes = buildList {
            if (snap.undoCount > 0 || snap.redoCount > 0) {
                add(buildHistoryCard(snap, strings))
            }

            add(
                UiNode.ChipSelectorRow(
                    id = "chips.editorLang",
                    actionId = "editor.selectLang",
                    label = strings.get("project.activeLangLabel"),
                    options = buildLanguageOptions(project, strings),
                    selectedIds = setOf(activeLang),
                ),
            )
            add(
                UiNode.ChipSelectorRow(
                    id = "chips.editorTarget",
                    actionId = "editor.selectTarget",
                    label = strings.get("editor.targetLabel"),
                    options = EditorTargetArea.entries.map { area ->
                        UiChipOption(area.id, strings.get(area.labelKey))
                    },
                    selectedIds = setOf(snap.editorTarget.id),
                ),
            )

            if (snap.editorTarget == EditorTargetArea.TROPHIES) {
                val safeIdx = snap.selectedTrophyIndex.coerceIn(0, (project.trophies.size - 1).coerceAtLeast(0))
                val current = project.trophies.getOrNull(safeIdx)

                add(
                    UiNode.ToggleRow(
                        id = "toggle.autoRenumber",
                        actionId = "editor.toggleAutoRenumber",
                        label = strings.get("editor.autoRenumberToggle"),
                        description = strings.get("editor.autoRenumberDesc"),
                        checked = snap.autoRenumberOnMutate,
                        enabled = !snap.isBusy,
                    ),
                )

                add(
                    UiNode.ActionButtonRow(
                        actions = listOf(
                            UiAction(
                                id = "editor.navPrev",
                                label = strings.get("editor.navPrev"),
                                iconName = "play",
                                enabled = !snap.isBusy && safeIdx > 0,
                                payload = mapOf("style" to "secondary"),
                            ),
                            UiAction(
                                id = "editor.navNext",
                                label = strings.get("editor.navNext"),
                                iconName = "play",
                                enabled = !snap.isBusy && safeIdx < project.trophies.lastIndex,
                                payload = mapOf("style" to "secondary"),
                            ),
                            UiAction(
                                id = "editor.moveUp",
                                label = strings.get("editor.moveUp"),
                                iconName = "autorenew",
                                enabled = !snap.isBusy && safeIdx > 0,
                                payload = mapOf("style" to "secondary"),
                            ),
                            UiAction(
                                id = "editor.moveDown",
                                label = strings.get("editor.moveDown"),
                                iconName = "autorenew",
                                enabled = !snap.isBusy && safeIdx < project.trophies.lastIndex,
                                payload = mapOf("style" to "secondary"),
                            ),
                            UiAction(
                                id = "editor.renumberNow",
                                label = strings.get("editor.renumberNow"),
                                iconName = "autofix",
                                enabled = !snap.isBusy && project.trophies.isNotEmpty(),
                                payload = mapOf("style" to "secondary"),
                            ),
                            UiAction(
                                id = "editor.deleteTrophy",
                                label = strings.get("editor.deleteTrophy"),
                                iconName = "delete",
                                destructive = true,
                                enabled = !snap.isBusy && project.trophies.size > 1,
                            ),
                        ),
                    ),
                )

                if (current != null) {
                    val parsedId = snap.draftTrophyId.trim().toIntOrNull()
                    val idErr = when {
                        parsedId == null || parsedId !in 0..TrophyValidationAndDiff.MAX_TROPHY_ID ->
                            strings.get("err.idInvalid")
                        project.trophies.withIndex().any { (idx, t) -> idx != safeIdx && t.id == parsedId } ->
                            strings.get("err.idDuplicate", parsedId)
                        else -> null
                    }
                    val nameBytes = snap.draftTrophyName.toByteArray(Charsets.UTF_8).size
                    val nameErr = when {
                        snap.draftTrophyName.isBlank() -> strings.get("err.textEmpty")
                        nameBytes > TrophyValidationAndDiff.MAX_TITLE_UTF8_BYTES ->
                            strings.get("err.textTooLong", nameBytes, TrophyValidationAndDiff.MAX_TITLE_UTF8_BYTES)
                        else -> null
                    }
                    val detailBytes = snap.draftTrophyDetail.toByteArray(Charsets.UTF_8).size
                    val detailErr = if (detailBytes > TrophyValidationAndDiff.MAX_DESCR_UTF8_BYTES) {
                        strings.get("err.textTooLong", detailBytes, TrophyValidationAndDiff.MAX_DESCR_UTF8_BYTES)
                    } else {
                        null
                    }

                    val groupAssignOptions = buildList {
                        add(UiChipOption("0", strings.get("trophies.groupBase")))
                        for (g in project.groups) {
                            val pad = TrophyProject.formatThreeDigits(g.id)
                            add(UiChipOption(g.id.toString(), "GR$pad · ${g.textFor(activeLang).name}"))
                        }
                    }
                    val hasPlatinumElsewhere = project.trophies.withIndex().any { (idx, t) ->
                        idx != safeIdx && t.grade == TrophyGrade.PLATINUM
                    }

                    add(
                        UiNode.CardGroup(
                            id = "card.editTrophy.$safeIdx",
                            title = strings.get(
                                "editor.currentTrophySection",
                                current.id,
                                "${safeIdx + 1}/${project.trophies.size}",
                            ),
                            children = buildList {
                                add(
                                    UiNode.TextFieldRow(
                                        id = "field.trophyId.$safeIdx",
                                        actionId = "editor.fieldTrophyId",
                                        label = strings.get("editor.idFieldLabel"),
                                        value = snap.draftTrophyId,
                                        errorText = idErr,
                                        enabled = !snap.isBusy,
                                    ),
                                )
                                add(
                                    UiNode.ChipSelectorRow(
                                        id = "chips.trophyGrade.$safeIdx",
                                        actionId = "editor.selectTrophyGrade",
                                        label = strings.get("editor.gradeSelectorLabel"),
                                        options = TrophyGrade.entries.map { g ->
                                            UiChipOption(g.code, strings.get(g.labelKey))
                                        },
                                        selectedIds = setOf(snap.draftTrophyGrade.code),
                                    ),
                                )
                                add(
                                    UiNode.ToggleRow(
                                        id = "toggle.trophyHidden.$safeIdx",
                                        actionId = "editor.toggleTrophyHidden",
                                        label = strings.get("editor.hiddenToggleLabel"),
                                        checked = snap.draftTrophyHidden,
                                        enabled = !snap.isBusy,
                                    ),
                                )
                                add(
                                    UiNode.ChipSelectorRow(
                                        id = "chips.trophyGroup.$safeIdx",
                                        actionId = "editor.selectTrophyGroup",
                                        label = strings.get("editor.groupSelectorLabel"),
                                        options = groupAssignOptions,
                                        selectedIds = setOf(snap.draftTrophyGroupId.toString()),
                                    ),
                                )
                                if (snap.draftTrophyGrade != TrophyGrade.PLATINUM && hasPlatinumElsewhere) {
                                    add(
                                        UiNode.ToggleRow(
                                            id = "toggle.trophyPid.$safeIdx",
                                            actionId = "editor.toggleLinkPlatinum",
                                            label = strings.get("editor.linkPlatinumToggle"),
                                            checked = snap.draftTrophyLinkPlatinum,
                                            enabled = !snap.isBusy,
                                        ),
                                    )
                                }
                                add(
                                    UiNode.TextFieldRow(
                                        id = "field.trophyName.$safeIdx.$activeLang",
                                        actionId = "editor.fieldTrophyName",
                                        label = strings.get("editor.nameFieldLabel", activeLangText),
                                        value = snap.draftTrophyName,
                                        errorText = nameErr,
                                        enabled = !snap.isBusy,
                                    ),
                                )
                                add(
                                    UiNode.TextFieldRow(
                                        id = "field.trophyDetail.$safeIdx.$activeLang",
                                        actionId = "editor.fieldTrophyDetail",
                                        label = strings.get("editor.detailFieldLabel", activeLangText),
                                        value = snap.draftTrophyDetail,
                                        errorText = detailErr,
                                        singleLine = false,
                                        enabled = !snap.isBusy,
                                    ),
                                )
                                add(
                                    UiNode.ActionButtonRow(
                                        actions = listOf(
                                            UiAction(
                                                id = "editor.applyTrophy",
                                                label = strings.get("editor.applyTrophy"),
                                                iconName = "save",
                                                enabled = !snap.isBusy && idErr == null &&
                                                    nameErr == null && detailErr == null,
                                            ),
                                        ),
                                    ),
                                )
                            },
                        ),
                    )

                    val iconName = TrophyProject.trophyIconEntryName(current.id)
                    val iconBytes = project.trophyIcons[current.id]
                    val iconInfo = iconBytes?.let { PngTools.validate(it).info }
                    add(
                        UiNode.MediaCanvasCardSlot(
                            id = "media.editTrophyIcon.$safeIdx",
                            title = strings.get("trophies.iconCardTitle", iconName),
                            subtitle = strings.get("trophies.iconCardSubtitle"),
                            imageBase64 = iconBytes?.let(media::encodeBase64),
                            widthPx = iconInfo?.width,
                            heightPx = iconInfo?.height,
                            formatLabel = if (iconBytes != null) "PNG · ${iconBytes.size} B" else "",
                            actions = listOf(
                                UiAction(
                                    id = "editor.pickTrophyPng",
                                    label = strings.get("editor.pickTrophyPng"),
                                    iconName = "image",
                                    enabled = !snap.isBusy,
                                ),
                                UiAction(
                                    id = "editor.loadTrophyPngPath",
                                    label = strings.get("editor.loadTrophyPngPath"),
                                    iconName = "folder_open",
                                    enabled = !snap.isBusy && snap.imagePathInput.isNotBlank(),
                                ),
                                UiAction(
                                    id = "editor.resizeTrophyPng",
                                    label = strings.get("editor.resizeTrophyPng"),
                                    iconName = "tune",
                                    enabled = !snap.isBusy && iconBytes != null,
                                ),
                                UiAction(
                                    id = "editor.generateTrophyPng",
                                    label = strings.get("editor.generateTrophyPng"),
                                    iconName = "autofix",
                                    enabled = !snap.isBusy,
                                ),
                            ),
                        ),
                    )
                    add(
                        UiNode.TextFieldRow(
                            id = "field.editorImagePath",
                            actionId = "editor.fieldImagePath",
                            label = strings.get("project.imagePathLabel"),
                            value = snap.imagePathInput,
                            placeholder = strings.get("project.imagePathPlaceholder"),
                            enabled = !snap.isBusy,
                        ),
                    )
                }

                // Adicionar novo troféu
                add(
                    UiNode.CardGroup(
                        id = "card.addTrophy",
                        title = strings.get("editor.addTrophyTitle"),
                        children = listOf(
                            UiNode.TextFieldRow(
                                id = "field.newTrophyName",
                                actionId = "editor.fieldNewTrophyName",
                                label = strings.get("editor.newTrophyNameLabel"),
                                value = snap.draftNewTrophyName,
                                enabled = !snap.isBusy,
                            ),
                            UiNode.TextFieldRow(
                                id = "field.newTrophyDetail",
                                actionId = "editor.fieldNewTrophyDetail",
                                label = strings.get("editor.newTrophyDetailLabel"),
                                value = snap.draftNewTrophyDetail,
                                singleLine = false,
                                enabled = !snap.isBusy,
                            ),
                            UiNode.ChipSelectorRow(
                                id = "chips.newTrophyGrade",
                                actionId = "editor.selectNewTrophyGrade",
                                label = strings.get("editor.newTrophyGradeLabel"),
                                options = TrophyGrade.entries.map { g ->
                                    UiChipOption(g.code, strings.get(g.labelKey))
                                },
                                selectedIds = setOf(snap.draftNewTrophyGrade.code),
                            ),
                            UiNode.ToggleRow(
                                id = "toggle.newTrophyHidden",
                                actionId = "editor.toggleNewTrophyHidden",
                                label = strings.get("editor.newTrophyHiddenToggle"),
                                checked = snap.draftNewTrophyHidden,
                                enabled = !snap.isBusy,
                            ),
                            UiNode.ActionButtonRow(
                                actions = listOf(
                                    UiAction(
                                        id = "editor.addTrophy",
                                        label = strings.get("editor.addTrophyBtn"),
                                        iconName = "add_comment",
                                        enabled = !snap.isBusy &&
                                            project.trophies.size <= TrophyValidationAndDiff.MAX_TROPHY_ID,
                                    ),
                                ),
                            ),
                        ),
                    ),
                )
            } else {
                // Modo Grupos
                val groupEditOptions = buildList {
                    add(UiChipOption("0", strings.get("trophies.groupBase")))
                    for (g in project.groups) {
                        val pad = TrophyProject.formatThreeDigits(g.id)
                        add(UiChipOption(g.id.toString(), "GR$pad · ${g.textFor(activeLang).name}"))
                    }
                }
                val activeGid = if (snap.selectedGroupId == 0 || project.groups.any { it.id == snap.selectedGroupId }) {
                    snap.selectedGroupId
                } else {
                    0
                }
                val groupIdx = project.groups.indexOfFirst { it.id == activeGid }

                add(
                    UiNode.CardGroup(
                        id = "card.editGroup.$activeGid",
                        title = strings.get("editor.groupsSection"),
                        children = buildList {
                            add(
                                UiNode.ChipSelectorRow(
                                    id = "chips.editGroupSelect",
                                    actionId = "editor.selectEditGroup",
                                    label = strings.get("editor.groupSelectorEditLabel"),
                                    options = groupEditOptions,
                                    selectedIds = setOf(activeGid.toString()),
                                ),
                            )
                            add(
                                UiNode.TextFieldRow(
                                    id = "field.groupName.$activeGid.$activeLang",
                                    actionId = "editor.fieldGroupName",
                                    label = strings.get("editor.groupNameFieldLabel", activeLangText),
                                    value = snap.draftGroupName,
                                    enabled = !snap.isBusy,
                                ),
                            )
                            add(
                                UiNode.TextFieldRow(
                                    id = "field.groupDetail.$activeGid.$activeLang",
                                    actionId = "editor.fieldGroupDetail",
                                    label = strings.get("editor.groupDetailFieldLabel", activeLangText),
                                    value = snap.draftGroupDetail,
                                    singleLine = false,
                                    enabled = !snap.isBusy,
                                ),
                            )
                            if (activeGid > 0) {
                                add(
                                    UiNode.ToggleRow(
                                        id = "toggle.reassignGroup",
                                        actionId = "editor.toggleReassignGroup",
                                        label = strings.get("editor.reassignGroupToggle"),
                                        checked = snap.reassignGroupOnDelete,
                                        enabled = !snap.isBusy,
                                    ),
                                )
                            }
                            add(
                                UiNode.ActionButtonRow(
                                    actions = buildList {
                                        add(
                                            UiAction(
                                                id = "editor.applyGroup",
                                                label = strings.get("editor.applyGroup"),
                                                iconName = "save",
                                                enabled = !snap.isBusy && snap.draftGroupName.isNotBlank(),
                                            ),
                                        )
                                        if (activeGid > 0) {
                                            add(
                                                UiAction(
                                                    id = "editor.groupMoveUp",
                                                    label = strings.get("editor.groupMoveUp"),
                                                    iconName = "autorenew",
                                                    enabled = !snap.isBusy && groupIdx > 0,
                                                    payload = mapOf("style" to "secondary"),
                                                ),
                                            )
                                            add(
                                                UiAction(
                                                    id = "editor.groupMoveDown",
                                                    label = strings.get("editor.groupMoveDown"),
                                                    iconName = "autorenew",
                                                    enabled = !snap.isBusy && groupIdx in 0 until project.groups.lastIndex,
                                                    payload = mapOf("style" to "secondary"),
                                                ),
                                            )
                                            add(
                                                UiAction(
                                                    id = "editor.deleteGroup",
                                                    label = strings.get("editor.deleteGroup"),
                                                    iconName = "delete",
                                                    destructive = true,
                                                    enabled = !snap.isBusy,
                                                ),
                                            )
                                        }
                                    },
                                ),
                            )
                        },
                    ),
                )

                val gIconName = TrophyProject.groupIconEntryName(activeGid)
                val gIconBytes = if (activeGid <= 0) project.icon0Bytes else project.groupIcons[activeGid]
                val gIconInfo = gIconBytes?.let { PngTools.validate(it).info }
                add(
                    UiNode.MediaCanvasCardSlot(
                        id = "media.editGroupIcon.$activeGid",
                        title = strings.get("editor.groupIconTitle", gIconName),
                        subtitle = strings.get("project.bannerSubtitle"),
                        imageBase64 = gIconBytes?.let(media::encodeBase64),
                        widthPx = gIconInfo?.width,
                        heightPx = gIconInfo?.height,
                        formatLabel = if (gIconBytes != null) "PNG · ${gIconBytes.size} B" else "",
                        actions = listOf(
                            UiAction(
                                id = "editor.pickGroupPng",
                                label = strings.get("editor.pickGroupPng"),
                                iconName = "image",
                                enabled = !snap.isBusy,
                            ),
                            UiAction(
                                id = "editor.loadGroupPngPath",
                                label = strings.get("editor.loadGroupPngPath"),
                                iconName = "folder_open",
                                enabled = !snap.isBusy && snap.imagePathInput.isNotBlank(),
                            ),
                            UiAction(
                                id = "editor.resizeGroupPng",
                                label = strings.get("editor.resizeGroupPng"),
                                iconName = "tune",
                                enabled = !snap.isBusy && gIconBytes != null,
                            ),
                            UiAction(
                                id = "editor.generateGroupPng",
                                label = strings.get("editor.generateGroupPng"),
                                iconName = "autofix",
                                enabled = !snap.isBusy,
                            ),
                        ),
                    ),
                )
                add(
                    UiNode.TextFieldRow(
                        id = "field.editorGroupImagePath",
                        actionId = "editor.fieldImagePath",
                        label = strings.get("project.imagePathLabel"),
                        value = snap.imagePathInput,
                        placeholder = strings.get("project.imagePathPlaceholder"),
                        enabled = !snap.isBusy,
                    ),
                )

                add(
                    UiNode.CardGroup(
                        id = "card.addGroup",
                        title = strings.get("editor.addGroupTitle"),
                        children = listOf(
                            UiNode.TextFieldRow(
                                id = "field.newGroupName",
                                actionId = "editor.fieldNewGroupName",
                                label = strings.get("editor.newGroupNameLabel"),
                                value = snap.draftNewGroupName,
                                enabled = !snap.isBusy,
                            ),
                            UiNode.TextFieldRow(
                                id = "field.newGroupDetail",
                                actionId = "editor.fieldNewGroupDetail",
                                label = strings.get("editor.newGroupDetailLabel"),
                                value = snap.draftNewGroupDetail,
                                singleLine = false,
                                enabled = !snap.isBusy,
                            ),
                            UiNode.ActionButtonRow(
                                actions = listOf(
                                    UiAction(
                                        id = "editor.addGroup",
                                        label = strings.get("editor.addGroupBtn"),
                                        iconName = "folder",
                                        enabled = !snap.isBusy,
                                    ),
                                ),
                            ),
                        ),
                    ),
                )
            }
        }

        return ModuleScreenSpec(
            title = strings.get("tab.editor"),
            banner = snap.banner,
            nodes = nodes,
            isBusy = snap.isBusy,
            statusMessage = snap.statusMessage,
        )
    }

    // ------------------------------------------------------------------ Página 3: Exportar

    private fun buildExportPage(
        snap: TrophyUiSnapshot,
        strings: HostStringProvider,
    ): ModuleScreenSpec {
        val project = snap.project
        if (project == null) {
            return ModuleScreenSpec(
                title = strings.get("tab.export"),
                banner = snap.banner,
                isBusy = snap.isBusy,
                statusMessage = snap.statusMessage,
                nodes = buildList {
                    add(
                        UiNode.EmptyState(
                            title = strings.get("project.emptyTitle"),
                            body = strings.get("project.emptyBody"),
                            iconName = "save",
                        ),
                    )
                    add(
                        UiNode.LiveConsoleSlot(
                            id = "console.export",
                            actionId = "",
                            title = strings.get("export.consoleTitle"),
                            statusLabel = strings.get(if (snap.isBusy) "status.running" else "status.idle"),
                            isRunning = snap.isBusy,
                            lines = snap.logs,
                        ),
                    )
                },
            )
        }

        val materialized = TrpArchiveEngine.materializeEntries(project)
        val entryTreeItems = materialized.map { entry ->
            val kind = if (entry.isPreservedUnknown) {
                strings.get("export.entryKindPreserved")
            } else {
                strings.get("export.entryKindGenerated")
            }
            TreeSlotItem(
                path = entry.name,
                name = entry.name,
                isDirectory = false,
                sizeBytes = entry.sizeBytes,
                meta = "$kind · ${entry.sha256Hex().take(8)}",
            )
        }
        val selectedPathsForTree = entryTreeItems
            .filter { it.path.uppercase(Locale.ROOT) in snap.selectedExportNamesUpper }
            .mapTo(LinkedHashSet()) { it.path }

        val combinedChecks = buildList {
            snap.validationReport?.let { addAll(it.checks) }
            snap.comparisonReport?.let { addAll(it.checks) }
        }
        val diffs = snap.comparisonReport?.diffs.orEmpty()
        val canBuild = snap.validationReport?.canBuild != false

        val nodes = buildList {
            add(
                UiNode.AuditDiffViewSlot(
                    id = "audit.export",
                    title = strings.get("export.auditTitle"),
                    checks = combinedChecks,
                    diffs = diffs,
                ),
            )

            add(UiNode.SectionHeader(title = strings.get("export.extractSection")))
            add(
                UiNode.VirtualTreeViewerSlot(
                    id = "tree.exportEntries",
                    actionId = "export.selectEntriesTree",
                    title = strings.get("export.entriesTreeTitle"),
                    items = entryTreeItems,
                    selectedPaths = selectedPathsForTree,
                    searchQuery = snap.exportTreeQuery,
                    multiSelect = true,
                ),
            )
            add(
                UiNode.ActionButtonRow(
                    actions = listOf(
                        UiAction(
                            id = "export.extractSelectedLocal",
                            label = strings.get("export.extractSelectedLocal"),
                            iconName = "save",
                            enabled = !snap.isBusy && selectedPathsForTree.isNotEmpty(),
                        ),
                        UiAction(
                            id = "export.extractAllLocal",
                            label = strings.get("export.extractAllLocal"),
                            iconName = "archive",
                            enabled = !snap.isBusy && materialized.isNotEmpty(),
                        ),
                        UiAction(
                            id = "export.extractSelectedSaf",
                            label = strings.get("export.extractSelectedSaf"),
                            iconName = "folder_open",
                            enabled = !snap.isBusy && selectedPathsForTree.isNotEmpty(),
                            payload = mapOf("style" to "secondary"),
                        ),
                        UiAction(
                            id = "export.extractAllSaf",
                            label = strings.get("export.extractAllSaf"),
                            iconName = "folder_open",
                            enabled = !snap.isBusy && materialized.isNotEmpty(),
                            payload = mapOf("style" to "secondary"),
                        ),
                    ),
                ),
            )

            add(UiNode.SectionHeader(title = strings.get("export.rebuildSection")))
            add(
                UiNode.TextFieldRow(
                    id = "field.outputName",
                    actionId = "export.fieldOutputName",
                    label = strings.get("export.outputNameLabel"),
                    value = snap.outputNameInput,
                    enabled = !snap.isBusy,
                ),
            )
            add(
                UiNode.ToggleRow(
                    id = "toggle.overwrite",
                    actionId = "export.toggleOverwrite",
                    label = strings.get("export.overwriteToggle"),
                    description = strings.get("export.overwriteDesc"),
                    checked = snap.allowOverwrite,
                    enabled = !snap.isBusy,
                ),
            )
            add(
                UiNode.ActionButtonRow(
                    actions = listOf(
                        UiAction(
                            id = "export.buildNewTrp",
                            label = strings.get("export.buildNewTrp"),
                            iconName = "build",
                            enabled = !snap.isBusy && canBuild && snap.outputNameInput.isNotBlank(),
                        ),
                        UiAction(
                            id = "export.exportTrpSaf",
                            label = strings.get("export.exportTrpSaf"),
                            iconName = "save",
                            enabled = !snap.isBusy && canBuild,
                        ),
                    ),
                ),
            )

            add(
                UiNode.TextFieldRow(
                    id = "field.comparePath",
                    actionId = "export.fieldComparePath",
                    label = strings.get("export.comparePathLabel"),
                    value = snap.comparePathInput,
                    enabled = !snap.isBusy,
                ),
            )
            add(
                UiNode.ActionButtonRow(
                    actions = listOf(
                        UiAction(
                            id = "export.reopenCompare",
                            label = strings.get("export.reopenCompare"),
                            iconName = "compare",
                            enabled = !snap.isBusy && (snap.comparePathInput.isNotBlank() || !snap.lastBuiltTrpPath.isNullOrBlank()),
                        ),
                        UiAction(
                            id = "export.pickCompareTrp",
                            label = strings.get("export.pickCompareTrp"),
                            iconName = "folder_open",
                            enabled = !snap.isBusy,
                            payload = mapOf("style" to "secondary"),
                        ),
                    ),
                ),
            )

            snap.lastBuiltTrpPath?.let { built ->
                add(
                    UiNode.MetricRow(
                        label = strings.get("export.metricLastBuilt"),
                        value = built,
                        iconName = "verified",
                        severity = UiSeverity.SUCCESS,
                    ),
                )
            }
            snap.lastBackupPath?.let { bak ->
                add(
                    UiNode.MetricRow(
                        label = strings.get("export.metricLastBackup"),
                        value = bak,
                        iconName = "security",
                        severity = UiSeverity.INFO,
                    ),
                )
            }
            snap.lastExtractedLabel?.let { ext ->
                add(
                    UiNode.MetricRow(
                        label = strings.get("export.metricLastExtracted"),
                        value = ext,
                        iconName = "folder",
                        severity = UiSeverity.SUCCESS,
                    ),
                )
            }

            add(
                UiNode.LiveConsoleSlot(
                    id = "console.export",
                    actionId = "",
                    title = strings.get("export.consoleTitle"),
                    statusLabel = strings.get(if (snap.isBusy) "status.running" else "status.idle"),
                    isRunning = snap.isBusy,
                    lines = snap.logs,
                ),
            )
        }

        return ModuleScreenSpec(
            title = strings.get("tab.export"),
            banner = snap.banner,
            nodes = nodes,
            isBusy = snap.isBusy,
            statusMessage = snap.statusMessage,
        )
    }
}

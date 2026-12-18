package dev.celldroid.api

import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable

/** Descrição declarativa e serializável de uma tela de módulo. */
@Serializable
data class ModuleScreenSpec(
    val title: String,
    val subtitle: String? = null,
    val banner: UiBanner? = null,
    val primaryActions: List<UiAction> = emptyList(),
    val nodes: List<UiNode> = emptyList(),
    val isBusy: Boolean = false,
    val statusMessage: String? = null,
)

@Serializable
enum class UiSeverity { INFO, SUCCESS, WARNING, ERROR }

@Serializable
data class UiBanner(
    val title: String,
    val body: String,
    val severity: UiSeverity = UiSeverity.INFO,
    val action: UiAction? = null,
)

@Serializable
data class UiAction(
    val id: String,
    val label: String,
    val iconName: String? = null,
    val enabled: Boolean = true,
    val destructive: Boolean = false,
    val payload: Map<String, String> = emptyMap(),
)

@Serializable
data class UiChipOption(val id: String, val label: String)

@Serializable
data class TreeSlotItem(
    val path: String,
    val name: String,
    val isDirectory: Boolean,
    val sizeBytes: Long = 0L,
    val meta: String? = null,
)

@Serializable
data class ParamSlotRow(
    val key: String,
    val label: String,
    val value: String,
    val valueType: String = "UTF8",
    val validationError: String? = null,
    val editable: Boolean = true,
)

@Serializable
data class BitflagChipOption(
    val id: String,
    val label: String,
    val bitMask: Int,
    val selected: Boolean,
)

@Serializable
data class AuditCheckItem(
    val id: String,
    val label: String,
    val detail: String = "",
    val severity: UiSeverity = UiSeverity.INFO,
)

@Serializable
data class DiffSlotEntry(
    val path: String,
    val status: String,
    val leftSummary: String = "",
    val rightSummary: String = "",
)

@Serializable
data class ConsoleLineItem(
    val timestamp: String = "",
    val level: UiSeverity = UiSeverity.INFO,
    val message: String,
)

/**
 * Nós da árvore de UI. Serializados com discriminador `type` (valor = [SerialName]).
 * Nós interativos informam um `actionId` que o host repassa a
 * [ModuleScreenController.onAction] junto com um payload (ex.: `value`, `checked`, `selected`).
 */
@Serializable
sealed interface UiNode {

    @Serializable
    @SerialName("section_header")
    data class SectionHeader(
        val title: String,
        val subtitle: String? = null,
    ) : UiNode

    @Serializable
    @SerialName("card_group")
    data class CardGroup(
        val id: String,
        val title: String? = null,
        val children: List<UiNode> = emptyList(),
    ) : UiNode

    @Serializable
    @SerialName("text_block")
    data class TextBlock(
        val text: String,
        val style: String = "body",
        val severity: UiSeverity? = null,
        val monospace: Boolean = false,
    ) : UiNode

    @Serializable
    @SerialName("metric_row")
    data class MetricRow(
        val label: String,
        val value: String,
        val iconName: String? = null,
        val severity: UiSeverity = UiSeverity.INFO,
    ) : UiNode

    @Serializable
    @SerialName("action_button_row")
    data class ActionButtonRow(
        val actions: List<UiAction>,
    ) : UiNode

    @Serializable
    @SerialName("toggle_row")
    data class ToggleRow(
        val id: String,
        val actionId: String,
        val label: String,
        val checked: Boolean,
        val description: String? = null,
        val enabled: Boolean = true,
    ) : UiNode

    @Serializable
    @SerialName("text_field_row")
    data class TextFieldRow(
        val id: String,
        val actionId: String,
        val label: String,
        val value: String,
        val placeholder: String? = null,
        val errorText: String? = null,
        val singleLine: Boolean = true,
        val enabled: Boolean = true,
    ) : UiNode

    @Serializable
    @SerialName("chip_selector_row")
    data class ChipSelectorRow(
        val id: String,
        val actionId: String,
        val label: String,
        val options: List<UiChipOption>,
        val selectedIds: Set<String> = emptySet(),
        val multiSelect: Boolean = false,
    ) : UiNode

    @Serializable
    @SerialName("progress_row")
    data class ProgressRow(
        val label: String,
        /** `null` = progresso indeterminado; senão valor em `0f..1f`. */
        val progress: Float? = null,
        val detail: String? = null,
    ) : UiNode

    @Serializable
    @SerialName("empty_state")
    data class EmptyState(
        val title: String,
        val body: String = "",
        val iconName: String? = null,
        val action: UiAction? = null,
    ) : UiNode

    // ---- Rich Slots ----

    @Serializable
    @SerialName("virtual_tree_viewer")
    data class VirtualTreeViewerSlot(
        val id: String,
        val actionId: String,
        val title: String,
        val items: List<TreeSlotItem>,
        val selectedPaths: Set<String> = emptySet(),
        val searchQuery: String = "",
        val multiSelect: Boolean = true,
    ) : UiNode

    @Serializable
    @SerialName("param_table_editor")
    data class ParamTableEditorSlot(
        val id: String,
        val actionId: String,
        val title: String,
        val rows: List<ParamSlotRow>,
        val bitflagChips: List<BitflagChipOption> = emptyList(),
        val guidedMode: Boolean = true,
    ) : UiNode

    @Serializable
    @SerialName("media_canvas_card")
    data class MediaCanvasCardSlot(
        val id: String,
        val title: String,
        val subtitle: String? = null,
        val imageBase64: String? = null,
        val widthPx: Int? = null,
        val heightPx: Int? = null,
        val formatLabel: String = "",
        val zoomable: Boolean = true,
        val actions: List<UiAction> = emptyList(),
    ) : UiNode

    @Serializable
    @SerialName("audit_diff_view")
    data class AuditDiffViewSlot(
        val id: String,
        val title: String,
        val checks: List<AuditCheckItem> = emptyList(),
        val diffs: List<DiffSlotEntry> = emptyList(),
    ) : UiNode

    @Serializable
    @SerialName("live_console")
    data class LiveConsoleSlot(
        val id: String,
        val actionId: String,
        val title: String,
        val statusLabel: String,
        val isRunning: Boolean = false,
        val lines: List<ConsoleLineItem> = emptyList(),
        val actions: List<UiAction> = emptyList(),
    ) : UiNode
}

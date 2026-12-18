package dev.celldroid.smoke

import dev.celldroid.api.AuditCheckItem
import dev.celldroid.api.BitflagChipOption
import dev.celldroid.api.CELLDROID_MODULE_API_VERSION
import dev.celldroid.api.CellModule
import dev.celldroid.api.ConsoleLineItem
import dev.celldroid.api.DiffSlotEntry
import dev.celldroid.api.HostServices
import dev.celldroid.api.ModuleScreenController
import dev.celldroid.api.ModuleScreenSpec
import dev.celldroid.api.ParamSlotRow
import dev.celldroid.api.TreeSlotItem
import dev.celldroid.api.UiAction
import dev.celldroid.api.UiBanner
import dev.celldroid.api.UiChipOption
import dev.celldroid.api.UiNode
import dev.celldroid.api.UiSeverity
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import java.util.Locale

/**
 * Módulo de diagnóstico smoke para validação ponta a ponta do contrato dinâmico CDK.
 *
 * Exercita exclusivamente [dev.celldroid.api] (sem dependências de plataforma Android/Compose),
 * cobrindo serviços do host e todos os 5 Rich Slots declarativos.
 */
class SmokeTestModule : CellModule {

    override val id: String = MODULE_ID

    override val apiVersion: Int = CELLDROID_MODULE_API_VERSION

    override fun createScreen(host: HostServices, launchUri: String?): ModuleScreenController =
        SmokeScreenController(host, launchUri)

    override fun onUnload() {
        // Nenhum estado global retido fora dos controladores de tela.
    }

    companion object {
        const val MODULE_ID: String = "smoke-diagnostic"
        const val PREF_VERBOSE_KEY: String = "smoke.verbose_mode"

        const val ACTION_RUN_DIAGNOSTIC: String = "smoke.run"
        const val ACTION_RESET: String = "smoke.reset"
        const val ACTION_TOGGLE_VERBOSE: String = "smoke.toggle.verbose"
        const val ACTION_TEXT_NOTE: String = "smoke.field.note"
        const val ACTION_CHIP_FILTER: String = "smoke.chip.filter"
        const val ACTION_TREE: String = "smoke.tree"
        const val ACTION_PARAMS: String = "smoke.params"
        const val ACTION_MEDIA_INSPECT: String = "smoke.media.inspect"
        const val ACTION_CONSOLE: String = "smoke.console"
        const val ACTION_CONSOLE_TOGGLE: String = "smoke.console.toggle"
        const val ACTION_CONSOLE_PING: String = "smoke.console.ping"
        const val ACTION_CONSOLE_CLEAR: String = "smoke.console.clear"

        const val FILTER_ALL: String = "all"
        const val FILTER_CRYPTO: String = "crypto"
        const val FILTER_STORAGE: String = "storage"
        const val FILTER_UI: String = "ui"

        const val PARAM_KEY_TITLE: String = "MODULE_TITLE"
        const val PARAM_KEY_CHANNEL: String = "BUILD_CHANNEL"
        const val PARAM_KEY_FLAGS: String = "CAPABILITY_FLAGS"

        const val FLAG_CRYPTO_ID: String = "flag.crypto"
        const val FLAG_MEDIA_ID: String = "flag.media"
        const val FLAG_AUDIT_ID: String = "flag.audit"

        private const val PROBE_PAYLOAD: String = "celldroid-smoke-diagnostic-v1"

        /** Regex compatível com Android ICU (delimitadores literais escapados). */
        val SAFE_NOTE_REGEX: Regex = Regex("^[A-Za-z0-9 _.:/\\-\\{\\}\\[\\]]{0,64}$")

        /** PNG 1x1 RGBA válido (70 bytes, cabeçalho IHDR/IDAT/IEND com CRCs conferidos). */
        val SAMPLE_PNG_1X1: ByteArray = byteArrayOf(
            0x89.toByte(), 0x50, 0x4E, 0x47, 0x0D, 0x0A, 0x1A, 0x0A,
            0x00, 0x00, 0x00, 0x0D, 0x49, 0x48, 0x44, 0x52,
            0x00, 0x00, 0x00, 0x01, 0x00, 0x00, 0x00, 0x01,
            0x08, 0x06, 0x00, 0x00, 0x00, 0x1F, 0x15, 0xC4.toByte(),
            0x89.toByte(), 0x00, 0x00, 0x00, 0x0D, 0x49, 0x44, 0x41,
            0x54, 0x78, 0xDA.toByte(), 0x63, 0x64, 0xF8.toByte(), 0xCF.toByte(), 0x50,
            0x0F, 0x00, 0x03, 0x86.toByte(), 0x01, 0x80.toByte(), 0x5A, 0x34,
            0x7D, 0x6B, 0x00, 0x00, 0x00, 0x00, 0x49, 0x45,
            0x4E, 0x44, 0xAE.toByte(), 0x42, 0x60, 0x82.toByte(),
        )

        internal fun probeBytes(): ByteArray = PROBE_PAYLOAD.toByteArray(Charsets.UTF_8)
    }
}

internal class SmokeScreenController(
    private val host: HostServices,
    private val launchUri: String?,
) : ModuleScreenController {

    private val allTreeItems: List<TreeSlotItem> = listOf(
        TreeSlotItem(path = "METADATA", name = "METADATA", isDirectory = true),
        TreeSlotItem(path = "METADATA/manifest.json", name = "manifest.json", isDirectory = false, sizeBytes = 612L, meta = "JSON"),
        TreeSlotItem(path = "DATA", name = "DATA", isDirectory = true),
        TreeSlotItem(path = "DATA/payload.bin", name = "payload.bin", isDirectory = false, sizeBytes = 4096L, meta = "BIN"),
        TreeSlotItem(path = "DATA/config.cfg", name = "config.cfg", isDirectory = false, sizeBytes = 256L, meta = "CFG"),
        TreeSlotItem(path = "I18N", name = "I18N", isDirectory = true),
        TreeSlotItem(path = "I18N/pt-BR.json", name = "pt-BR.json", isDirectory = false, sizeBytes = 2480L, meta = "I18N"),
        TreeSlotItem(path = "I18N/en-US.json", name = "en-US.json", isDirectory = false, sizeBytes = 2310L, meta = "I18N"),
    )

    private var disposed: Boolean = false
    private var verboseMode: Boolean = host.preferences.getBoolean(SmokeTestModule.PREF_VERBOSE_KEY, false)
    private var noteValue: String = "smoke-run-01"
    private var noteError: String? = null
    private var selectedFilterId: String = SmokeTestModule.FILTER_ALL
    private var treeSearchQuery: String = ""
    private val selectedTreePaths: LinkedHashSet<String> = linkedSetOf("METADATA/manifest.json")

    private var paramTitle: String = "Smoke Diagnostic"
    private var paramTitleError: String? = null
    private var paramChannel: String = "canary"
    private var paramChannelError: String? = null
    private var paramGuidedMode: Boolean = true
    private var bitflagMask: Int = FLAG_CRYPTO_BIT or FLAG_AUDIT_BIT

    private var probeSha256Hex: String = computeProbeSha256()
    private val mediaBase64: String = host.media.encodeBase64(SmokeTestModule.SAMPLE_PNG_1X1)
    private val mediaDimensions: Pair<Int, Int> =
        host.media.inspectPngDimensions(SmokeTestModule.SAMPLE_PNG_1X1) ?: (1 to 1)

    private var consoleRunning: Boolean = true
    private var eventCounter: Int = 0
    private val consoleLines: MutableList<ConsoleLineItem> = mutableListOf()
    private var statusMessage: String = text("smoke.status.ready")

    init {
        appendLog(UiSeverity.INFO, text("smoke.console.log.init"))
    }

    private val _state: MutableStateFlow<ModuleScreenSpec> = MutableStateFlow(buildSpec())
    override val state: StateFlow<ModuleScreenSpec> = _state.asStateFlow()

    @Synchronized
    override fun onAction(actionId: String, payload: Map<String, String>) {
        if (disposed) return
        when (actionId) {
            SmokeTestModule.ACTION_RUN_DIAGNOSTIC -> handleRunDiagnostic()
            SmokeTestModule.ACTION_RESET -> handleReset()
            SmokeTestModule.ACTION_TOGGLE_VERBOSE -> handleToggleVerbose(payload)
            SmokeTestModule.ACTION_TEXT_NOTE -> handleNoteChange(payload)
            SmokeTestModule.ACTION_CHIP_FILTER -> handleFilterChange(payload)
            SmokeTestModule.ACTION_TREE -> handleTreeAction(payload)
            SmokeTestModule.ACTION_PARAMS -> handleParamAction(payload)
            SmokeTestModule.ACTION_MEDIA_INSPECT -> handleMediaInspect()
            SmokeTestModule.ACTION_CONSOLE -> handleConsoleAction(payload)
            SmokeTestModule.ACTION_CONSOLE_TOGGLE -> handleConsoleAction(mapOf("event" to "toggle"))
            SmokeTestModule.ACTION_CONSOLE_PING -> handleConsoleAction(mapOf("event" to "ping", "message" to (payload["message"] ?: "ping")))
            SmokeTestModule.ACTION_CONSOLE_CLEAR -> handleConsoleAction(mapOf("event" to "clear"))
            else -> {
                appendLog(UiSeverity.WARNING, text("smoke.console.log.ping", actionId))
                statusMessage = text("smoke.status.updated")
            }
        }
        _state.value = buildSpec()
    }

    @Synchronized
    override fun onDispose() {
        if (disposed) return
        disposed = true
        consoleRunning = false
        statusMessage = text("smoke.status.disposed")
        _state.value = buildSpec()
        consoleLines.clear()
        selectedTreePaths.clear()
    }

    private fun handleRunDiagnostic() {
        probeSha256Hex = computeProbeSha256()
        appendLog(UiSeverity.SUCCESS, text("smoke.console.log.run", probeSha256Hex.take(16)))
        statusMessage = text("smoke.status.updated")
    }

    private fun handleReset() {
        verboseMode = false
        host.preferences.putBoolean(SmokeTestModule.PREF_VERBOSE_KEY, false)
        noteValue = "smoke-run-01"
        noteError = null
        selectedFilterId = SmokeTestModule.FILTER_ALL
        treeSearchQuery = ""
        selectedTreePaths.clear()
        selectedTreePaths.add("METADATA/manifest.json")
        paramTitle = "Smoke Diagnostic"
        paramTitleError = null
        paramChannel = "canary"
        paramChannelError = null
        paramGuidedMode = true
        bitflagMask = FLAG_CRYPTO_BIT or FLAG_AUDIT_BIT
        probeSha256Hex = computeProbeSha256()
        consoleRunning = true
        appendLog(UiSeverity.INFO, text("smoke.console.log.reset"))
        statusMessage = text("smoke.status.reset")
    }

    private fun handleToggleVerbose(payload: Map<String, String>) {
        val next = payload["checked"]?.toBooleanStrictOrNull() ?: !verboseMode
        verboseMode = next
        host.preferences.putBoolean(SmokeTestModule.PREF_VERBOSE_KEY, next)
        appendLog(UiSeverity.INFO, text("smoke.console.log.toggle", next.toString()))
        statusMessage = text("smoke.status.updated")
    }

    private fun handleNoteChange(payload: Map<String, String>) {
        val incoming = payload["value"] ?: ""
        noteValue = incoming
        noteError = if (SmokeTestModule.SAFE_NOTE_REGEX.matches(incoming)) {
            null
        } else {
            text("smoke.field.note.error")
        }
        appendLog(
            if (noteError == null) UiSeverity.INFO else UiSeverity.WARNING,
            text("smoke.console.log.note", incoming),
        )
        statusMessage = text("smoke.status.updated")
    }

    private fun handleFilterChange(payload: Map<String, String>) {
        val candidate = payload["selected"] ?: payload["id"] ?: payload["value"] ?: SmokeTestModule.FILTER_ALL
        val validIds = setOf(
            SmokeTestModule.FILTER_ALL,
            SmokeTestModule.FILTER_CRYPTO,
            SmokeTestModule.FILTER_STORAGE,
            SmokeTestModule.FILTER_UI,
        )
        selectedFilterId = if (candidate in validIds) candidate else SmokeTestModule.FILTER_ALL
        appendLog(UiSeverity.INFO, text("smoke.console.log.filter", selectedFilterId))
        statusMessage = text("smoke.status.updated")
    }

    private fun handleTreeAction(payload: Map<String, String>) {
        val event = payload["event"]
        val query = payload["searchQuery"] ?: payload["query"] ?: if (event == "search") payload["value"] else null
        if (query != null) {
            treeSearchQuery = query.trim()
        }
        if (event == "clear") {
            selectedTreePaths.clear()
        }
        val bulk = payload["selectedPaths"]
        if (bulk != null) {
            selectedTreePaths.clear()
            bulk.split(',', '\n')
                .map { it.trim() }
                .filter { path -> path.isNotEmpty() && allTreeItems.any { it.path == path } }
                .forEach { selectedTreePaths.add(it) }
        }
        val singlePath = payload["path"] ?: payload["selectedPath"]
        if (!singlePath.isNullOrBlank() && allTreeItems.any { it.path == singlePath }) {
            if (!selectedTreePaths.add(singlePath)) {
                selectedTreePaths.remove(singlePath)
            }
        }
        appendLog(UiSeverity.INFO, text("smoke.console.log.tree", treeSearchQuery, selectedTreePaths.size))
        statusMessage = text("smoke.status.updated")
    }

    private fun handleParamAction(payload: Map<String, String>) {
        val event = payload["event"]
        if (event == "toggle_guided" || payload.containsKey("guidedMode")) {
            paramGuidedMode = payload["guidedMode"]?.toBooleanStrictOrNull() ?: !paramGuidedMode
            appendLog(UiSeverity.INFO, text("smoke.console.log.guided", paramGuidedMode.toString()))
        }

        val bitflagId = payload["bitflagId"] ?: payload["chipId"]
        val bitMaskFromPayload = payload["bitMask"]?.toIntOrNull()
        val targetMask = when {
            bitMaskFromPayload != null && bitMaskFromPayload > 0 -> bitMaskFromPayload
            bitflagId == SmokeTestModule.FLAG_CRYPTO_ID -> FLAG_CRYPTO_BIT
            bitflagId == SmokeTestModule.FLAG_MEDIA_ID -> FLAG_MEDIA_BIT
            bitflagId == SmokeTestModule.FLAG_AUDIT_ID -> FLAG_AUDIT_BIT
            else -> null
        }
        if (targetMask != null) {
            val forced = payload["selected"]?.toBooleanStrictOrNull()
            bitflagMask = when (forced) {
                true -> bitflagMask or targetMask
                false -> bitflagMask and targetMask.inv()
                null -> bitflagMask xor targetMask
            }
            appendLog(UiSeverity.INFO, text("smoke.console.log.bitflag", formatMask(bitflagMask)))
        }

        val key = payload["key"]
        if (key != null && payload.containsKey("value")) {
            val value = payload["value"].orEmpty()
            when (key) {
                SmokeTestModule.PARAM_KEY_TITLE -> {
                    paramTitle = value
                    paramTitleError = if (value.isBlank()) text("smoke.params.error.empty") else null
                    appendLog(
                        if (paramTitleError == null) UiSeverity.INFO else UiSeverity.WARNING,
                        text("smoke.console.log.param", key, value),
                    )
                }

                SmokeTestModule.PARAM_KEY_CHANNEL -> {
                    paramChannel = value
                    paramChannelError = if (value.isBlank()) text("smoke.params.error.empty") else null
                    appendLog(
                        if (paramChannelError == null) UiSeverity.INFO else UiSeverity.WARNING,
                        text("smoke.console.log.param", key, value),
                    )
                }
            }
        }
        statusMessage = text("smoke.status.updated")
    }

    private fun handleMediaInspect() {
        val pngHash = host.crypto.sha256(SmokeTestModule.SAMPLE_PNG_1X1).toHex().take(16)
        appendLog(
            UiSeverity.SUCCESS,
            text("smoke.console.log.media", mediaDimensions.first, mediaDimensions.second, pngHash),
        )
        statusMessage = text("smoke.status.updated")
    }

    private fun handleConsoleAction(payload: Map<String, String>) {
        when (payload["event"] ?: payload["command"]) {
            "start" -> consoleRunning = true
            "stop" -> consoleRunning = false
            "toggle" -> consoleRunning = !consoleRunning
            "clear" -> consoleLines.clear()
            else -> {
                val msg = payload["message"] ?: payload["command"] ?: payload["value"] ?: "ok"
                appendLog(UiSeverity.INFO, text("smoke.console.log.ping", msg))
            }
        }
        statusMessage = text("smoke.status.updated")
    }

    private fun buildSpec(): ModuleScreenSpec {
        val checks = buildAuditChecks()
        val visibleChecks = filterChecks(checks)
        val passedCount = checks.count { it.severity == UiSeverity.SUCCESS || it.severity == UiSeverity.INFO }
        val progressRatio = if (checks.isEmpty()) 1f else passedCount.toFloat() / checks.size.toFloat()

        val filteredTree = if (treeSearchQuery.isBlank()) {
            allTreeItems
        } else {
            allTreeItems.filter { item ->
                item.path.contains(treeSearchQuery, ignoreCase = true) ||
                    item.name.contains(treeSearchQuery, ignoreCase = true)
            }
        }

        val cryptoEngineLabel = if (host.crypto.isNativeActive) {
            text("smoke.metric.crypto_native")
        } else {
            text("smoke.metric.crypto_jvm")
        }

        val primaryActions = listOf(
            UiAction(
                id = SmokeTestModule.ACTION_RUN_DIAGNOSTIC,
                label = text("smoke.action.run"),
                iconName = "play_arrow",
            ),
            UiAction(
                id = SmokeTestModule.ACTION_RESET,
                label = text("smoke.action.reset"),
                iconName = "refresh",
            ),
        )

        val nodes: List<UiNode> = listOf(
            UiNode.SectionHeader(
                title = text("smoke.section.runtime.title"),
                subtitle = text("smoke.section.runtime.subtitle"),
            ),
            UiNode.CardGroup(
                id = "smoke.card.summary",
                title = text("smoke.card.summary.title"),
                children = listOf(
                    UiNode.TextBlock(
                        text = text("smoke.card.summary.body"),
                        style = "body",
                        severity = UiSeverity.INFO,
                    ),
                ),
            ),
            UiNode.MetricRow(
                label = text("smoke.metric.api_version"),
                value = "v$CELLDROID_MODULE_API_VERSION",
                iconName = "verified",
                severity = UiSeverity.SUCCESS,
            ),
            UiNode.MetricRow(
                label = text("smoke.metric.crypto_engine"),
                value = cryptoEngineLabel,
                iconName = "security",
                severity = if (host.crypto.isNativeActive) UiSeverity.SUCCESS else UiSeverity.INFO,
            ),
            UiNode.MetricRow(
                label = text("smoke.metric.sha256"),
                value = probeSha256Hex.take(16),
                iconName = "fingerprint",
                severity = UiSeverity.SUCCESS,
            ),
            UiNode.MetricRow(
                label = text("smoke.metric.locale"),
                value = host.localeTag.value,
                iconName = "language",
                severity = UiSeverity.INFO,
            ),
            UiNode.MetricRow(
                label = text("smoke.metric.launch_uri"),
                value = launchUri ?: text("smoke.metric.launch_uri_none"),
                iconName = "link",
                severity = UiSeverity.INFO,
            ),
            UiNode.SectionHeader(
                title = text("smoke.section.controls.title"),
                subtitle = text("smoke.section.controls.subtitle"),
            ),
            UiNode.ToggleRow(
                id = "smoke.toggle.verbose",
                actionId = SmokeTestModule.ACTION_TOGGLE_VERBOSE,
                label = text("smoke.toggle.verbose.label"),
                checked = verboseMode,
                description = text("smoke.toggle.verbose.description"),
            ),
            UiNode.TextFieldRow(
                id = "smoke.field.note",
                actionId = SmokeTestModule.ACTION_TEXT_NOTE,
                label = text("smoke.field.note.label"),
                value = noteValue,
                placeholder = text("smoke.field.note.placeholder"),
                errorText = noteError,
                singleLine = true,
            ),
            UiNode.ChipSelectorRow(
                id = "smoke.chip.filter",
                actionId = SmokeTestModule.ACTION_CHIP_FILTER,
                label = text("smoke.chip.filter.label"),
                options = listOf(
                    UiChipOption(SmokeTestModule.FILTER_ALL, text("smoke.chip.filter.all")),
                    UiChipOption(SmokeTestModule.FILTER_CRYPTO, text("smoke.chip.filter.crypto")),
                    UiChipOption(SmokeTestModule.FILTER_STORAGE, text("smoke.chip.filter.storage")),
                    UiChipOption(SmokeTestModule.FILTER_UI, text("smoke.chip.filter.ui")),
                ),
                selectedIds = setOf(selectedFilterId),
                multiSelect = false,
            ),
            UiNode.ProgressRow(
                label = text("smoke.progress.label"),
                progress = progressRatio,
                detail = text("smoke.progress.detail", passedCount, checks.size),
            ),
            UiNode.ActionButtonRow(actions = primaryActions),
            UiNode.SectionHeader(
                title = text("smoke.section.slots.title"),
                subtitle = text("smoke.section.slots.subtitle"),
            ),
            UiNode.VirtualTreeViewerSlot(
                id = "smoke.tree",
                actionId = SmokeTestModule.ACTION_TREE,
                title = text("smoke.tree.title"),
                items = filteredTree,
                selectedPaths = selectedTreePaths.toSet(),
                searchQuery = treeSearchQuery,
                multiSelect = true,
            ),
            UiNode.ParamTableEditorSlot(
                id = "smoke.params",
                actionId = SmokeTestModule.ACTION_PARAMS,
                title = text("smoke.params.title"),
                rows = listOf(
                    ParamSlotRow(
                        key = SmokeTestModule.PARAM_KEY_TITLE,
                        label = text("smoke.params.row.title"),
                        value = paramTitle,
                        valueType = "UTF8",
                        validationError = paramTitleError,
                        editable = true,
                    ),
                    ParamSlotRow(
                        key = SmokeTestModule.PARAM_KEY_CHANNEL,
                        label = text("smoke.params.row.channel"),
                        value = paramChannel,
                        valueType = "UTF8",
                        validationError = paramChannelError,
                        editable = true,
                    ),
                    ParamSlotRow(
                        key = SmokeTestModule.PARAM_KEY_FLAGS,
                        label = text("smoke.params.row.flags"),
                        value = formatMask(bitflagMask),
                        valueType = "INT32",
                        editable = false,
                    ),
                ),
                bitflagChips = listOf(
                    BitflagChipOption(
                        id = SmokeTestModule.FLAG_CRYPTO_ID,
                        label = text("smoke.params.flag.crypto"),
                        bitMask = FLAG_CRYPTO_BIT,
                        selected = (bitflagMask and FLAG_CRYPTO_BIT) != 0,
                    ),
                    BitflagChipOption(
                        id = SmokeTestModule.FLAG_MEDIA_ID,
                        label = text("smoke.params.flag.media"),
                        bitMask = FLAG_MEDIA_BIT,
                        selected = (bitflagMask and FLAG_MEDIA_BIT) != 0,
                    ),
                    BitflagChipOption(
                        id = SmokeTestModule.FLAG_AUDIT_ID,
                        label = text("smoke.params.flag.audit"),
                        bitMask = FLAG_AUDIT_BIT,
                        selected = (bitflagMask and FLAG_AUDIT_BIT) != 0,
                    ),
                ),
                guidedMode = paramGuidedMode,
            ),
            UiNode.MediaCanvasCardSlot(
                id = "smoke.media",
                title = text("smoke.media.title"),
                subtitle = text("smoke.media.subtitle"),
                imageBase64 = mediaBase64,
                widthPx = mediaDimensions.first,
                heightPx = mediaDimensions.second,
                formatLabel = "PNG",
                zoomable = true,
                actions = listOf(
                    UiAction(
                        id = SmokeTestModule.ACTION_MEDIA_INSPECT,
                        label = text("smoke.action.inspect_media"),
                        iconName = "image_search",
                    ),
                ),
            ),
            UiNode.AuditDiffViewSlot(
                id = "smoke.audit",
                title = text("smoke.audit.title"),
                checks = visibleChecks,
                diffs = buildDiffEntries(),
            ),
            UiNode.LiveConsoleSlot(
                id = "smoke.console",
                actionId = SmokeTestModule.ACTION_CONSOLE,
                title = text("smoke.console.title"),
                statusLabel = if (consoleRunning) {
                    text("smoke.console.status.running")
                } else {
                    text("smoke.console.status.idle")
                },
                isRunning = consoleRunning,
                lines = consoleLines.toList(),
                actions = listOf(
                    UiAction(
                        id = SmokeTestModule.ACTION_CONSOLE_TOGGLE,
                        label = text("smoke.action.console_toggle"),
                        iconName = if (consoleRunning) "pause" else "play_arrow",
                    ),
                    UiAction(
                        id = SmokeTestModule.ACTION_CONSOLE_PING,
                        label = text("smoke.action.console_ping"),
                        iconName = "add_comment",
                    ),
                    UiAction(
                        id = SmokeTestModule.ACTION_CONSOLE_CLEAR,
                        label = text("smoke.action.console_clear"),
                        iconName = "delete_sweep",
                    ),
                ),
            ),
        )

        return ModuleScreenSpec(
            title = text("smoke.title"),
            subtitle = text("smoke.subtitle"),
            banner = UiBanner(
                title = text("smoke.banner.title"),
                body = text("smoke.banner.body"),
                severity = if (noteError == null && paramTitleError == null && paramChannelError == null) {
                    UiSeverity.SUCCESS
                } else {
                    UiSeverity.WARNING
                },
                action = UiAction(
                    id = SmokeTestModule.ACTION_RUN_DIAGNOSTIC,
                    label = text("smoke.banner.action"),
                    iconName = "play_arrow",
                ),
            ),
            primaryActions = primaryActions,
            nodes = nodes,
            isBusy = false,
            statusMessage = statusMessage,
        )
    }

    private fun buildAuditChecks(): List<AuditCheckItem> = listOf(
        AuditCheckItem(
            id = "ui.api",
            label = text("smoke.audit.check.api.label"),
            detail = text("smoke.audit.check.api.detail", CELLDROID_MODULE_API_VERSION),
            severity = UiSeverity.SUCCESS,
        ),
        AuditCheckItem(
            id = "crypto.sha256",
            label = text("smoke.audit.check.crypto.label"),
            detail = text("smoke.audit.check.crypto.detail", probeSha256Hex.take(16)),
            severity = UiSeverity.SUCCESS,
        ),
        AuditCheckItem(
            id = "storage.media",
            label = text("smoke.audit.check.media.label"),
            detail = text(
                "smoke.audit.check.media.detail",
                mediaDimensions.first,
                mediaDimensions.second,
                SmokeTestModule.SAMPLE_PNG_1X1.size,
            ),
            severity = UiSeverity.SUCCESS,
        ),
        AuditCheckItem(
            id = "ui.prefs",
            label = text("smoke.audit.check.prefs.label"),
            detail = text("smoke.audit.check.prefs.detail", verboseMode.toString()),
            severity = UiSeverity.INFO,
        ),
    )

    private fun filterChecks(checks: List<AuditCheckItem>): List<AuditCheckItem> = when (selectedFilterId) {
        SmokeTestModule.FILTER_CRYPTO -> checks.filter { it.id.startsWith("crypto.") }
        SmokeTestModule.FILTER_STORAGE -> checks.filter { it.id.startsWith("storage.") }
        SmokeTestModule.FILTER_UI -> checks.filter { it.id.startsWith("ui.") }
        else -> checks
    }

    private fun buildDiffEntries(): List<DiffSlotEntry> {
        val diffs = mutableListOf(
            DiffSlotEntry(
                path = "METADATA/manifest.json",
                status = "UNCHANGED",
                leftSummary = "v1.0.0",
                rightSummary = "v1.0.0",
            ),
            DiffSlotEntry(
                path = "DATA/config.cfg",
                status = if (bitflagMask == (FLAG_CRYPTO_BIT or FLAG_AUDIT_BIT)) "UNCHANGED" else "MODIFIED",
                leftSummary = formatMask(FLAG_CRYPTO_BIT or FLAG_AUDIT_BIT),
                rightSummary = formatMask(bitflagMask),
            ),
        )
        if (paramTitle != "Smoke Diagnostic") {
            diffs += DiffSlotEntry(
                path = "PARAMS/MODULE_TITLE",
                status = "MODIFIED",
                leftSummary = "Smoke Diagnostic",
                rightSummary = paramTitle,
            )
        }
        return diffs
    }

    private fun computeProbeSha256(): String =
        host.crypto.sha256(SmokeTestModule.probeBytes()).toHex()

    private fun appendLog(level: UiSeverity, message: String) {
        eventCounter += 1
        val stamp = String.format(Locale.US, "00:00:%02d", eventCounter % 60)
        consoleLines.add(ConsoleLineItem(timestamp = stamp, level = level, message = message))
        if (consoleLines.size > MAX_CONSOLE_LINES) {
            consoleLines.removeAt(0)
        }
    }

    private fun text(key: String, vararg args: Any): String = host.strings.get(key, *args)

    private fun formatMask(mask: Int): String = String.format(Locale.US, "0x%02X", mask)

    private fun ByteArray.toHex(): String =
        joinToString("") { String.format(Locale.US, "%02x", it.toInt() and 0xFF) }

    companion object {
        private const val FLAG_CRYPTO_BIT: Int = 0x01
        private const val FLAG_MEDIA_BIT: Int = 0x02
        private const val FLAG_AUDIT_BIT: Int = 0x04
        private const val MAX_CONSOLE_LINES: Int = 50
    }
}

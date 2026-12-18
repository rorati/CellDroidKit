package dev.celldroid.api

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

class ModuleApiContractTest {

    private val json = Json { encodeDefaults = true }

    @Test
    fun apiVersionConstantsAgree() {
        assertEquals(1, CELLDROID_MODULE_API_VERSION)
        assertEquals(CELLDROID_MODULE_API_VERSION, CdkApiContract.CELLDROID_MODULE_API_VERSION)
    }

    @Test
    fun manifestRoundTrip() {
        val manifest = ModuleManifest(
            id = "sfo-editor",
            version = "1.2.0",
            versionCode = 12,
            minApiVersion = 1,
            maxApiVersion = 1,
            entryClass = "dev.celldroid.modules.sfo.SfoEditorModule",
            displayNameKey = "module.name",
            descriptionKey = "module.description",
            iconName = "tune",
            supportedExtensions = listOf("sfo", "bin"),
            permissions = listOf("storage.read"),
            files = mapOf(
                "classes.dex" to CdkFileDigest("a".repeat(64), 1024),
                "i18n/pt-BR.json" to CdkFileDigest("b".repeat(64), 32),
                "i18n/en-US.json" to CdkFileDigest("c".repeat(64), 30),
            ),
        )
        val encoded = json.encodeToString(ModuleManifest.serializer(), manifest)
        assertEquals(manifest, json.decodeFromString(ModuleManifest.serializer(), encoded))

        val minimal = """{"id":"x-1","version":"1","versionCode":1,"minApiVersion":1,"maxApiVersion":1,
            |"entryClass":"a.B","displayNameKey":"n","descriptionKey":"d"}""".trimMargin()
        val decoded = Json.decodeFromString(ModuleManifest.serializer(), minimal)
        assertEquals("extension", decoded.iconName)
        assertTrue(decoded.files.isEmpty())
    }

    @Test
    fun screenSpecRoundTripWithAllNodes() {
        val action = UiAction("run", "Executar", iconName = "play_arrow", payload = mapOf("k" to "v"))
        val nodes: List<UiNode> = listOf(
            UiNode.SectionHeader("Cabeçalho", "Sub"),
            UiNode.CardGroup(
                id = "card",
                title = "Grupo",
                children = listOf(UiNode.TextBlock("Texto", severity = UiSeverity.WARNING, monospace = true)),
            ),
            UiNode.MetricRow("Tamanho", "12 MB", iconName = "storage", severity = UiSeverity.SUCCESS),
            UiNode.ActionButtonRow(listOf(action, UiAction("del", "Apagar", destructive = true, enabled = false))),
            UiNode.ToggleRow("t", "toggle", "Ativar", checked = true, description = "Desc"),
            UiNode.TextFieldRow("f", "field", "Título", "Valor", placeholder = "...", errorText = "Erro"),
            UiNode.ChipSelectorRow(
                "c", "chips", "Filtro",
                options = listOf(UiChipOption("a", "A"), UiChipOption("b", "B")),
                selectedIds = setOf("b"),
                multiSelect = true,
            ),
            UiNode.ProgressRow("Progresso", 0.5f, "metade"),
            UiNode.ProgressRow("Indeterminado"),
            UiNode.EmptyState("Vazio", "Nada aqui", "inbox", action),
            UiNode.VirtualTreeViewerSlot(
                id = "tree",
                actionId = "tree.select",
                title = "Arquivos",
                items = listOf(
                    TreeSlotItem("USRDIR", "USRDIR", isDirectory = true),
                    TreeSlotItem("USRDIR/app.bin", "app.bin", isDirectory = false, sizeBytes = 4096, meta = "binário"),
                ),
                selectedPaths = setOf("USRDIR/app.bin"),
                searchQuery = "app",
            ),
            UiNode.ParamTableEditorSlot(
                id = "params",
                actionId = "params.edit",
                title = "Parâmetros",
                rows = listOf(
                    ParamSlotRow("TITLE", "Título", "Demo"),
                    ParamSlotRow("ATTRIBUTE", "Atributos", "0x20", valueType = "INT32", validationError = "inválido", editable = false),
                ),
                bitflagChips = listOf(BitflagChipOption("b5", "Bit 5", 0x20, selected = true)),
                guidedMode = false,
            ),
            UiNode.MediaCanvasCardSlot(
                id = "icon",
                title = "Ícone",
                subtitle = "320x176",
                imageBase64 = "iVBORw0KGgo=",
                widthPx = 320,
                heightPx = 176,
                formatLabel = "PNG",
                zoomable = false,
                actions = listOf(action),
            ),
            UiNode.AuditDiffViewSlot(
                id = "audit",
                title = "Auditoria",
                checks = listOf(AuditCheckItem("c1", "Assinatura", "ok", UiSeverity.SUCCESS)),
                diffs = listOf(DiffSlotEntry("a.txt", "MODIFIED", "1 KB", "2 KB")),
            ),
            UiNode.LiveConsoleSlot(
                id = "console",
                actionId = "console.cmd",
                title = "Console de log",
                statusLabel = "Conectado",
                isRunning = true,
                lines = listOf(ConsoleLineItem("12:00:00", UiSeverity.ERROR, "falha"), ConsoleLineItem(message = "ok")),
                actions = listOf(UiAction("stop", "Parar")),
            ),
        )
        val spec = ModuleScreenSpec(
            title = "Tela",
            subtitle = "Sub",
            banner = UiBanner("Aviso", "Corpo", UiSeverity.ERROR, action),
            primaryActions = listOf(action),
            nodes = nodes,
            isBusy = true,
            statusMessage = "Processando",
        )

        val encoded = json.encodeToString(ModuleScreenSpec.serializer(), spec)
        val decoded = json.decodeFromString(ModuleScreenSpec.serializer(), encoded)
        assertEquals(spec, decoded)

        // Garante que todos os 15 tipos de nó foram cobertos e que o discriminador é estável.
        val types = Json.parseToJsonElement(encoded).jsonObject["nodes"]!!.jsonArray
            .map { it.jsonObject["type"]!!.jsonPrimitive.content }
            .toSet()
        assertEquals(
            setOf(
                "section_header", "card_group", "metric_row", "action_button_row", "toggle_row",
                "text_field_row", "chip_selector_row", "progress_row", "empty_state",
                "virtual_tree_viewer", "param_table_editor", "media_canvas_card", "audit_diff_view", "live_console",
            ),
            types,
        )
        assertTrue(encoded.contains("\"type\":\"text_block\""))
    }

    @Test
    fun minimalScreenSpecDecodesWithDefaults() {
        val decoded = Json.decodeFromString(ModuleScreenSpec.serializer(), """{"title":"X"}""")
        assertEquals(ModuleScreenSpec(title = "X"), decoded)
    }

    @Test
    fun moduleApiSourcesHaveNoAndroidImports() {
        val root = locateSourceRoot()
        val sources = root.walkTopDown().filter { it.isFile && it.extension == "kt" }.toList()
        assertTrue("Nenhum arquivo .kt encontrado em $root", sources.isNotEmpty())
        val forbidden = Regex("^\\s*import\\s+(android|androidx)\\.", RegexOption.MULTILINE)
        val offenders = sources.filter { forbidden.containsMatchIn(it.readText()) }.map { it.name }
        assertTrue("Imports de plataforma proibidos em: $offenders", offenders.isEmpty())
    }

    private fun locateSourceRoot(): File {
        val userDir = File(System.getProperty("user.dir"))
        return listOf(
            File(userDir, "src/main/kotlin"),
            File(userDir, "module-api/src/main/kotlin"),
        ).firstOrNull { it.isDirectory } ?: error("Diretório de fontes do module-api não encontrado a partir de $userDir")
    }
}

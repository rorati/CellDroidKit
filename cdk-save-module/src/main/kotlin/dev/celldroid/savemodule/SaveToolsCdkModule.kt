package dev.celldroid.savemodule

import dev.celldroid.api.*
import dev.celldroid.save.*
import java.io.DataInputStream
import java.io.File
import java.net.URI
import java.nio.file.Files
import java.nio.file.LinkOption.NOFOLLOW_LINKS
import java.nio.file.StandardCopyOption.ATOMIC_MOVE
import java.nio.file.StandardOpenOption.CREATE_NEW
import java.nio.file.StandardOpenOption.WRITE
import java.util.UUID
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow

class SaveToolsCdkModule : CellModule {
    override val id = "save-tools"
    override val apiVersion = 1
    override fun createScreen(host: HostServices, launchUri: String?) =
        SaveToolsCdkController(host, launchUri)
}

class SaveToolsCdkController(
    private val host: HostServices,
    launchUri: String? = null,
) : ModuleScreenController {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val cancel = SaveCancellationToken { !scope.isActive }
    private val root = File(host.storage.defaultOutputDir)
    private val modes = listOf("inspect", "backup", "classics", "patches")
    private var path = launchUri.orEmpty()
    private var mode = when (File(path).extension.lowercase()) {
        "savepatch" -> "patches"
        "zip" -> "backup"
        "mcr", "mcd", "vm1", "gme", "mcs", "vm2", "mc2", "bin", "psu", "max", "cbs", "npo" -> "classics"
        else -> "inspect"
    }
    private var source = ""
    private var slot = "0"
    private var busy = false
    private var results = emptyList<UiNode>()
    private var logs = emptyList<ConsoleLineItem>()
    private val edits = mutableMapOf<String, String>()
    private var previewPlan: SavePatchPlan? = null
    private var previewResult: SavePatchDryRunResult? = null
    private val choices = mutableMapOf<String, String>()
    private val screen = MutableStateFlow(render())
    override val state = screen.asStateFlow()

    private fun t(key: String) = host.strings.get(key)
    private fun buttons(vararg ids: String) =
        UiNode.ActionButtonRow(ids.map { UiAction(it, t(it)) })

    private fun render() = ModuleScreenSpec(
        title = t("module.name"), subtitle = t("module.description"), isBusy = busy,
        nodes = buildList {
            add(UiNode.ChipSelectorRow("mode", "mode", t("mode"),
                modes.map { UiChipOption(it, t(it)) }, setOf(mode)))
            add(UiNode.TextFieldRow("path", "path", t("path"), path, enabled = !busy))
            add(UiNode.ActionButtonRow(listOf(UiAction("discover", t("discover"), payload = mapOf("style" to "secondary")))))
            when (mode) {
                "inspect" -> add(buttons("inspect"))
                "backup" -> {
                    add(buttons("create", "list"))
                    add(buttons("verify", "restore"))
                }
                "classics" -> {
                    when (File(path).extension.lowercase()) {
                        "mcr", "mcd", "vm1", "gme" -> {
                            add(UiNode.TextFieldRow("slot", "slot", t("slot"), slot, enabled = !busy))
                            add(buttons("list", "extract"))
                            add(buttons("undelete"))
                        }
                        "vm2", "mc2", "bin" -> add(buttons("list", "convert"))
                        "mcs", "cbs", "npo", "vme" -> add(buttons("list"))
                        "psu", "max", "psv", "vmp" -> add(buttons("list", "extract"))
                        else -> {
                            add(buttons("list", "extract"))
                            if (path.startsWith("content://")) {
                                add(UiNode.TextFieldRow("slot", "slot", t("slot"), slot, enabled = !busy))
                                add(buttons("undelete", "convert"))
                            }
                        }
                    }
                }
                "patches" -> {
                    add(UiNode.TextFieldRow("source", "source", t("source"), source, enabled = !busy))
                    add(UiNode.TextBlock(t("patchHint")))
                    add(buttons("preview"))
                }
            }
            addAll(results)
            add(UiNode.LiveConsoleSlot("log", "", t("log"), t(if (busy) "running" else "idle"), busy, logs))
        },
    )

    @Synchronized
    override fun onAction(actionId: String, payload: Map<String, String>) {
        if (busy || !scope.isActive) return
        val value = payload["value"].orEmpty()
        if (actionId.startsWith("choice.")) {
            val tag = actionId.removePrefix("choice.")
            choices[tag] = payload["optionId"] ?: payload["selected"] ?: return
            results = results.filterIsInstance<UiNode.ChipSelectorRow>().map {
                if (it.actionId == actionId) it.copy(selectedIds = setOf(choices.getValue(tag))) else it
            }
            previewPlan = null
            previewResult = null
            screen.value = render()
            return
        }
        when (actionId) {
            "mode" -> mode = (payload["optionId"] ?: payload["selected"] ?: value)
                .takeIf { it in modes } ?: return
            "path" -> path = value
            "source" -> source = value
            "choose" -> path = payload["path"]?.takeIf { it.isNotBlank() } ?: return
            "slot" -> slot = value
            "edit" -> {
                results = results.map { node ->
                    if (node !is UiNode.ParamTableEditorSlot) node
                    else node.copy(guidedMode = payload["guidedMode"]?.toBoolean() ?: node.guidedMode,
                        rows = node.rows.map { row ->
                            if (row.editable && row.key == payload["key"]) {
                                edits[row.key] = value
                                row.copy(value = value)
                            } else row
                        })
                }
            }
            else -> {
                if (screen.value.nodes.filterIsInstance<UiNode.ActionButtonRow>()
                        .none { row -> row.actions.any { it.id == actionId } }) return
                busy = true
                screen.value = render()
                scope.launch {
                    try {
                        val nodes = host.tasks.runProgressTask(t("module.name"), t(actionId)) { progress ->
                            progress(null, t(actionId))
                            execute(actionId, SaveProgressListener { done, total ->
                                progress(if (total > 0) done.toFloat() / total else null, t(actionId))
                            })
                        }
                        finish(actionId, nodes)
                    } catch (e: CancellationException) {
                        if (isActive) finish(actionId, null)
                        throw e
                    } catch (_: Exception) {
                        finish(actionId, null)
                    }
                }
                return
            }
        }
        if (actionId != "edit" && actionId != "slot") {
            results = emptyList()
            choices.clear()
            previewPlan = null
            previewResult = null
            edits.clear()
        }
        screen.value = render()
    }

    @Synchronized
    private fun finish(action: String, nodes: List<UiNode>?) {
        if (!scope.isActive) return
        busy = false
        if (nodes != null) {
            results = nodes
            edits.clear()
        }
        val warning = nodes?.filterIsInstance<UiNode.TextBlock>()?.firstOrNull { it.severity == UiSeverity.WARNING }
        val level = if (nodes == null) UiSeverity.ERROR else warning?.severity ?: UiSeverity.SUCCESS
        val message = warning?.text ?: t(if (nodes == null) "error" else "done")
        logs = (logs + ConsoleLineItem(level = level, message = t(action) + " · " + message)).takeLast(40)
        screen.value = render()
    }

    override fun onDispose() = scope.cancel()

    private fun local(raw: String): File {
        val f = if (raw.startsWith("file:")) File(URI(raw)) else File(raw)
        require(f.isAbsolute && f.exists())
        host.storage.resolveDisplayName(f.path)
        return f.canonicalFile
    }

    private fun output(suffix: String = "") = SavePathSafety.resolve(root, "save-${UUID.randomUUID()}$suffix")
    private fun saved(file: File) = UiNode.MetricRow(t("output"), file.path)
    private fun write(file: File, data: ByteArray): UiNode {
        cancel.check()
        Files.write(file.toPath(), data, CREATE_NEW, WRITE, NOFOLLOW_LINKS)
        return saved(file)
    }

    private fun File.bytes(max: Int = MAX_CONTAINER_BYTES): ByteArray {
        val size = SaveFileIdentity.read(this).sizeBytes
        if (size !in 1L..max.toLong()) throw SaveKitException(SaveErrorCode.SIZE_LIMIT_EXCEEDED)
        return DataInputStream(Files.newInputStream(toPath(), NOFOLLOW_LINKS)).use { stream ->
            ByteArray(size.toInt()).also {
                stream.readFully(it)
                require(stream.read() == -1)
            }
        }
    }

    private fun execute(action: String, progress: SaveProgressListener): List<UiNode> {
        Files.createDirectories(root.toPath())
        if (action == "discover") {
            val items = root.listFiles().orEmpty().filter { !Files.isSymbolicLink(it.toPath()) }
                .sortedBy { it.name }.map { TreeSlotItem(it.path, it.name, it.isDirectory, it.length()) }
            return listOf(UiNode.VirtualTreeViewerSlot("files", "choose", root.path, items, multiSelect = false))
        }
        var temp: File? = null
        try {
            val file = if (path.startsWith("content://")) {
                val extension = File(host.storage.resolveDisplayName(path)).extension
                require(extension.length in 1..16 && extension.all { it.isLetterOrDigit() })
                val limit = when (extension.lowercase()) {
                    "psv", "mcs", "psu", "vmp", "max", "xps" -> MAX_CONTAINER_BYTES
                    "vm2", "mc2", "bin" -> MAX_CARD_BYTES
                    else -> 32 shl 20
                }
                val data = host.storage.readBytes(path, limit)
                Files.createTempFile(root.toPath(), ".input-", ".$extension").toFile().also {
                    temp = it
                    Files.newOutputStream(it.toPath(), WRITE, NOFOLLOW_LINKS).use { out -> out.write(data) }
                }
            } else local(path)
            return when (mode) {
                "backup" -> zip(file, action, progress)
                "patches" -> patch(file, action)
                "classics" -> classic(file, action)
                else -> when {
                    file.isDirectory -> directory(file, action, progress)
                    temp == null && file.name == "PARAM.SFO" -> directory(requireNotNull(file.parentFile), action, progress)
                    file.extension.equals("pfd", true) -> pfd(file)
                    else -> container(file, false)
                }
            }
        } finally {
            temp?.delete()
        }
    }

    private fun backup(dir: File, progress: SaveProgressListener): File {
        val platform = if (SaveDirectoryDetector.detect(dir) == SaveFormatKind.PORTABLE_FOLDER)
            SavePlatform.PORTABLE else SavePlatform.CONSOLE
        val zip = output(".zip")
        SaveZipBackupEngine.createBackupZip(dir, zip, SaveBackupMetadata(platform, dir.name.substringBefore('-'), dir.name),
            progress = progress, cancel = cancel)
        return zip
    }

    private fun zip(file: File, action: String, progress: SaveProgressListener): List<UiNode> {
        if (action == "create") return listOf(saved(backup(file, progress)))
        val dest = output()
        val manifest = when (action) {
            "list" -> SaveZipBackupEngine.inspectBackupZip(file)
            "verify" -> SaveZipBackupEngine.verifyBackupZip(file, progress = progress, cancel = cancel)
            else -> SaveZipBackupEngine.extractBackupZip(file, dest, progress = progress, cancel = cancel)
        }
        return buildList {
            if (action == "restore") add(saved(dest))
            add(tree(manifest.slotName, manifest.files.map { item(it.relativePath, it.sizeBytes) }))
        }
    }

    private fun tree(title: String, items: List<TreeSlotItem>) =
        UiNode.VirtualTreeViewerSlot(title, "view", title, items)
    private fun item(name: String, size: Long) = TreeSlotItem(name, name, false, size)

    private fun pfd(file: File): List<UiNode> {
        val info = SavePfdEngine.inspect(file.bytes(32768))
        return listOf(tree("PARAM.PFD", info.entries.filter { it.isUsed }.map { item(it.fileName, it.fileSize) }),
            UiNode.AuditDiffViewSlot("pfd", t("readonly"), listOf(
                AuditCheckItem("header", "PARAM.PFD v${info.version}", "${info.numUsed}/${info.numReserved}"))))
    }

    private fun directory(dir: File, action: String, progress: SaveProgressListener): List<UiNode> {
        val kind = SaveDirectoryDetector.detect(dir)
        val archive = if (action == "save") backup(dir, progress) else null
        val work = if (archive == null) dir else output().also {
            SaveZipBackupEngine.extractBackupZip(archive, it, progress = progress, cancel = cancel)
        }
        val file = SavePathSafety.resolve(work, "PARAM.SFO")
        val doc = SaveSfoDocument.parse(file.bytes(1 shl 20))
        if (archive != null) {
            edits["TITLE"]?.let { doc.title = it }
            edits["SUB_TITLE"]?.let { doc.subTitle = it }
            edits["DETAIL"]?.let { doc.detail = it }
            // Apenas o arquivo recém-extraído na cópia recebe os novos campos.
            val staged = SavePathSafety.resolve(work, "${UUID.randomUUID()}.tmp")
            write(staged, doc.toBytes())
            Files.move(staged.toPath(), file.toPath(), ATOMIC_MOVE)
            return listOf(saved(archive), saved(work), UiNode.TextBlock(t("signature"), severity = UiSeverity.WARNING))
        }
        return buildList {
            add(UiNode.SectionHeader(t(if (kind == SaveFormatKind.PORTABLE_FOLDER) "portable" else "console")))
            val rows = doc.listKeys().map { key ->
                val format = doc.formatOf(key)
                val editable = format == SaveSfoDocument.FORMAT_UTF8 && key in setOf("TITLE", "SUB_TITLE", "DETAIL")
                val raw = doc.raw(key)!!
                val text = if (editable) raw.decodeToString().substringBefore('\u0000') else "${raw.size} B"
                val label = "sfo.$key".takeIf { host.strings.has(it) }?.let(::t) ?: key
                ParamSlotRow(key, label, text, if (editable) "UTF8" else "0x" + format!!.toString(16).padStart(4, '0'),
                    editable = editable)
            }
            add(UiNode.ParamTableEditorSlot("sfo", "edit", "PARAM.SFO", rows))
            if (rows.any { it.editable }) add(buttons("save"))
            val icon = SavePathSafety.resolve(dir, "ICON0.PNG")
            if (icon.isFile) {
                val png = icon.bytes(2 shl 20)
                host.media.inspectPngDimensions(png)?.let { (w, h) ->
                    if (w in 1..4096 && h in 1..4096) add(UiNode.MediaCanvasCardSlot("icon", icon.name,
                        imageBase64 = host.media.encodeBase64(png), widthPx = w, heightPx = h, formatLabel = "PNG"))
                }
            }
            val index = SavePathSafety.resolve(dir, "PARAM.PFD")
            if (index.isFile) addAll(pfd(index))
        }
    }

    private fun container(file: File, extract: Boolean): List<UiNode> {
        val engine = PsvVmpVmeAndPortableEngine
        return when (SaveDirectoryDetector.inspectFile(file).kind) {
            SaveFormatKind.VME_CARD -> listOf(UiNode.TextBlock(t("encrypted")))
            SaveFormatKind.VMP_CARD -> {
                val card = engine.extractVmpToMcr(file.bytes())
                if (extract) listOf(write(output(".mcr"), card)) else slots(card)
            }
            SaveFormatKind.PSV_TYPE1, SaveFormatKind.PSV_TYPE2 -> {
                val bytes = file.bytes()
                val info = engine.inspectPsv(bytes)
                when {
                    !extract -> listOf(tree(info.mainName, info.entries.map { item(it.relativePath, it.sizeBytes) }))
                    else -> {
                        require(info.totalPayloadBytes <= 32L shl 20)
                        val single = info.saveType == 1
                        val payload = if (single) engine.extractClassic1SaveFromPsv(bytes)
                            else engine.extractClassic2SaveFromPsv(bytes)
                        listOf(write(output(if (single) ".mcs" else ".psu"), payload))
                    }
                }
            }
            else -> throw IllegalArgumentException()
        }
    }

    private fun slots(card: ByteArray) = listOf(tree(t("classic1"),
        Classic1CardEngine.inspectCard(card).slots.map {
            val label = when {
                it.state.isFree -> "free"
                it.state.isDeletedRecoverable -> "deleted"
                it.state.isUsed -> "used"
                else -> "reserved"
            }
            TreeSlotItem(it.slotIndex.toString(), "${it.slotIndex} · ${it.title.ifBlank { it.fileName }}",
                false, it.dataSizeBytes.toLong(), t(label))
        }))

    private fun classic(file: File, action: String): List<UiNode> {
        val ext = file.extension.lowercase()
        when (action) {
            "extract" -> require(ext in setOf("mcr", "mcd", "vm1", "gme", "psu", "max", "psv", "vmp"))
            "undelete" -> require(ext in setOf("mcr", "mcd", "vm1", "gme"))
            "convert" -> require(ext in setOf("vm2", "mc2", "bin"))
        }
        return when (ext) {
            "mcr", "mcd", "vm1", "gme" -> {
                val raw = file.bytes(1 shl 20)
                val card = if (ext == "gme") Classic1CardEngine.convertGmeToMcr(raw) else raw
                when (action) {
                    "undelete" -> listOf(write(output(".mcr"), Classic1CardEngine.undeleteSlot(card, slot.toInt())))
                    "extract" -> listOf(write(output(".mcs"), Classic1CardEngine.extractSlotMcs(card, slot.toInt())))
                    else -> slots(card)
                }
            }
            "mcs" -> slots(Classic1CardEngine.injectSlotMcs(Classic1CardEngine.createEmptyCard(), file.bytes(1 shl 20)))
            "vm2", "mc2", "bin" -> {
                val report = Classic2McfsEngine.fsck(file)
                if (action == "convert") {
                    val copy = output(if (report.hasEcc) ".bin" else ".vm2")
                    Classic2McfsEngine.convertEcc(file, copy, !report.hasEcc, cancel)
                    return listOf(saved(copy))
                }
                listOf(UiNode.AuditDiffViewSlot("card", t("classic2"), listOf(
                    AuditCheckItem("fsck", t("fsck"), t(if (report.isClean) "clean" else "issues"),
                        if (report.isClean) UiSeverity.SUCCESS else UiSeverity.WARNING),
                    AuditCheckItem("ecc", "ECC", if (report.hasEcc) "528 B" else "512 B"),
                    AuditCheckItem("corrected", t("corrected"), report.correctedEccPages.size.toString()),
                    AuditCheckItem("bad", t("bad"), report.uncorrectableEccPages.size.toString()),
                )))
            }
            "psu", "max" -> {
                val archive = if (ext == "max") Classic2ContainerTools.readMax(file)
                    else Classic2ContainerTools.readPsu(file)
                if (action == "extract") {
                    val dest = output()
                    Files.createDirectory(dest.toPath())
                    archive.files.forEach { write(SavePathSafety.resolve(dest, it.name), it.bytes) }
                    listOf(saved(dest))
                } else listOf(tree(t("classic2"), archive.files.map { item(it.name, it.sizeBytes.toLong()) }))
            }
            "cbs", "npo" -> {
                val info = Classic2ContainerTools.inspectReadOnlyContainer(file)
                listOf(UiNode.MetricRow(t("readonly"), "${info.kind} · ${info.totalBytes} B"))
            }
            else -> container(file, action == "extract")
        }
    }

    private fun ByteArray.summary() = take(32).joinToString(" ") {
        (it.toInt() and 255).toString(16).padStart(2, '0')
    } + if (size > 32) " …" else ""

    private fun patch(file: File, action: String): List<UiNode> {
        val parsed = SavePatchEngine.parse(file.bytes(1 shl 20))
        val (ignored, supported) = parsed.entries.partition {
            it.language == SavePatchLanguage.PYTHON || it.unsupportedReason != null
        }
        val warnings = if (ignored.isEmpty()) emptyList() else
            listOf(UiNode.TextBlock(t("python"), severity = UiSeverity.WARNING))
        if (ignored.isNotEmpty() && supported.none { it.language != SavePatchLanguage.INFO }) return warnings

        // Remove unsupported entries even when required or sharing a name with a valid entry.
        val patch = parsed.copy(entries = supported)
        val selectors = warnings + patch.options.map { (tag, options) ->
            UiNode.ChipSelectorRow("choice.$tag", "choice.$tag", tag,
                options.map { UiChipOption(it.hex, it.label) }, setOfNotNull(choices[tag]))
        }
        if (patch.options.any { (tag, options) -> options.none { it.hex == choices[tag] } })
            return selectors + UiNode.TextBlock(t("chooseOption"), severity = UiSeverity.WARNING)
        val dir = local(source)
        val plan = SavePatchPlan(patch, patch.entries.filter { it.language != SavePatchLanguage.INFO }
            .map { it.name }.toSet(), choices = choices.toMap())
        val dest = output()
        val current = try {
            SavePatchEngine.previewPatch(dir, plan, cancel = cancel)
        } catch (err: SaveKitException) {
            if (err.code == SaveErrorCode.MISSING_KEY) {
                return selectors + UiNode.TextBlock(t("missingProfile"), severity = UiSeverity.WARNING)
            }
            throw err
        }
        val result = if (action == "apply") {
            val previous = previewResult
            val previousPlan = previewPlan
            if (previousPlan == null || previous == null || previousPlan.patch != patch ||
                previousPlan.selected != plan.selected || previousPlan.choices != plan.choices ||
                previous.planSha256 != current.planSha256
            ) return selectors + UiNode.TextBlock(t("stale"), severity = UiSeverity.WARNING)
            SavePatchEngine.applyVerifiedPatchToCopy(dir, dest, plan, previous.planSha256, cancel)
        } else {
            previewPlan = plan
            previewResult = current
            current
        }
        return buildList {
            addAll(selectors)
            add(UiNode.AuditDiffViewSlot("patch", t(action), checks = listOf(
                AuditCheckItem("bytes", t("changed"), result.changedBytes.toString())),
                diffs = result.diffs.map {
                    DiffSlotEntry("${it.targetFile} @ 0x${it.offset.toString(16)}", t("changed"),
                        it.before.summary(), it.after.summary())
                }))
            if (action == "apply") {
                add(saved(dest))
                previewPlan = null
                previewResult = null
            }
            else if (result.changedBytes > 0) add(buttons("apply"))
        }
    }
}

package dev.celldroid.savemodule

import dev.celldroid.api.*
import dev.celldroid.runtime.*
import dev.celldroid.save.*
import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder.LITTLE_ENDIAN
import java.nio.charset.Charset
import java.util.Base64
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.json.*
import org.junit.After
import org.junit.Assert.*
import org.junit.Assume.assumeTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class CdkSaveModuleTest {
    @get:Rule val tmp = TemporaryFolder()
    private val out by lazy { tmp.newFolder("out") }
    private lateinit var controller: ModuleScreenController

    private fun bundle(tag: String) = javaClass.getResource("/i18n/$tag.json")!!
        .readText().let { Json.parseToJsonElement(it).jsonObject }.mapValues { it.value.jsonPrimitive.content }

    private val host = object : HostServices {
        override val localeTag = MutableStateFlow("pt-BR")
        override val strings = object : HostStringProvider {
            val labels by lazy { bundle("pt-BR") }
            override fun get(key: String, vararg args: Any) = labels.getValue(key)
            override fun has(key: String) = key in labels
        }
        override val storage = object : HostStorageService {
            override val defaultOutputDir get() = out.path
            override fun resolveDisplayName(uriOrPath: String) = File(uriOrPath).name
            override fun isWritableDir(path: String) = File(path).canWrite()
            override fun readBytes(uriOrPath: String, maxBytes: Int) = error("URI")
            override fun readText(uriOrPath: String, maxBytes: Int) = error("URI")
        }
        override val tasks = object : HostTaskService {
            override val activeTaskSummary = MutableStateFlow<String?>(null)
            override suspend fun <T> runProgressTask(title: String, detail: String,
                block: suspend (onProgress: (Float?, String) -> Unit) -> T) = block { _, _ -> }
        }
        override val media = object : HostMediaService {
            override fun inspectPngDimensions(bytes: ByteArray) = 1 to 1
            override fun encodeBase64(bytes: ByteArray) = Base64.getEncoder().encodeToString(bytes)
            override fun decodeBase64(encoded: String) = Base64.getDecoder().decode(encoded)
        }
        override val crypto: HostCryptoService get() = error("crypto")
        override val preferences: HostPreferencesService get() = error("preferences")
        override val network: HostNetworkService get() = error("network")
    }

    private fun open(file: File) {
        dispose()
        controller = SaveToolsCdkModule().createScreen(host, file.path)
    }

    @After fun dispose() {
        if (::controller.isInitialized) controller.onDispose()
    }

    private fun runAction(id: String): List<UiNode> = runBlocking {
        val before = controller.state.value.nodes.filterIsInstance<UiNode.LiveConsoleSlot>().single().lines.size
        controller.onAction(id)
        val nodes = withTimeout(30000) { controller.state.first { !it.isBusy } }.nodes
        val log = nodes.filterIsInstance<UiNode.LiveConsoleSlot>().single().lines
        assertEquals(id, before + 1, log.size)
        assertNotEquals(id, UiSeverity.ERROR, log.last().level)
        nodes
    }

    private fun List<UiNode>.output() = File(filterIsInstance<UiNode.MetricRow>().last().value)

    @Test fun inspectAndSavePreservesOpaqueFieldAndIndex() {
        val dir = tmp.newFolder("slot")
        val original = ByteBuffer.allocate(100).order(LITTLE_ENDIAN).apply {
            putInt(0x46535000).putInt(0x101).putInt(52).putInt(76).putInt(2)
            putShort(0).putShort(0x204).putInt(2).putInt(20).putInt(0)
            putShort(6).putShort(4).putInt(4).putInt(4).putInt(20)
            put("TITLE\u0000DATA\u0000".toByteArray())
            put(76, 65).putInt(96, 1234)
        }.array()
        val index = ByteBuffer.allocate(32768).apply {
            putLong(SavePfdEngine.PFD_MAGIC_BE).putLong(3)
            putLong(0x60, 1).putLong(0x68, 1).putLong(0x78, 1)
        }.array()
        dir.resolve("PARAM.SFO").writeBytes(original)
        dir.resolve("PARAM.PFD").writeBytes(index)
        dir.resolve("ICON0.PNG").writeBytes(byteArrayOf(1))
        open(dir)
        val nodes = runAction("inspect")
        assertTrue(nodes.any { it is UiNode.MediaCanvasCardSlot })
        assertTrue(nodes.any { it is UiNode.AuditDiffViewSlot })
        assertTrue(nodes.any { it is UiNode.VirtualTreeViewerSlot })
        val rows = nodes.filterIsInstance<UiNode.ParamTableEditorSlot>().single().rows
        assertEquals("Título", rows.single { it.key == "TITLE" }.label)
        assertEquals("DATA", rows.single { it.key == "DATA" }.label)
        assertFalse(rows.last().editable)
        controller.onAction("edit", mapOf("key" to "TITLE", "value" to "Teste"))
        val copy = runAction("save").output()
        val updated = SaveSfoDocument.parse(copy.resolve("PARAM.SFO").readBytes())
        assertEquals("Teste", updated.title)
        assertEquals(4, updated.formatOf("DATA"))
        assertArrayEquals(original.takeLast(4).toByteArray(), updated.raw("DATA"))
        assertArrayEquals(original, dir.resolve("PARAM.SFO").readBytes())
        assertArrayEquals(index, copy.resolve("PARAM.PFD").readBytes())
        assertArrayEquals(index, dir.resolve("PARAM.PFD").readBytes())
        assertTrue(out.listFiles()!!.any { it.extension == "zip" })
    }

    @Test fun zipRoundTripCreatesIndependentCopies() {
        val dir = tmp.newFolder("source")
        dir.resolve("data").writeText("original")
        open(dir)
        controller.onAction("mode", mapOf("optionId" to "backup"))
        val zip = runAction("create").output()
        open(zip)
        runAction("list")
        runAction("verify")
        val first = runAction("restore").output()
        assertNotEquals(first, runAction("restore").output())
        assertEquals("original", first.resolve("data").readText())
    }

    @Test fun containerAndCardRecovery() {
        val f = tmp.newFile("test.psv")
        f.writeBytes(ByteBuffer.allocate(132 + 8192).order(LITTLE_ENDIAN).apply {
            put("\u0000VSP".toByteArray())
            putInt(60, 1).putInt(64, 8192).putInt(68, 132)
            position(100)
            put("SAVE".toByteArray())
            put(132, 83).put(133, 67)
        }.array())
        open(f)
        runAction("inspect")
        controller.onAction("mode", mapOf("selected" to "classics"))
        val mcs = runAction("extract").output().readBytes()
        val raw = Classic1CardEngine.injectSlotMcs(Classic1CardEngine.createEmptyCard(), mcs)
        val card = tmp.newFile("sample.mcr")
        card.writeBytes(Classic1CardEngine.deleteSlot(raw, 0))
        open(card)
        assertEquals(15, runAction("list").filterIsInstance<UiNode.VirtualTreeViewerSlot>().single().items.size)
        val recovered = runAction("undelete").output()
        open(recovered)
        assertArrayEquals(mcs, runAction("extract").output().readBytes())
        assertTrue(Classic1CardEngine.inspectCard(card.readBytes()).slots.first().state.isDeletedRecoverable)
    }

    @Test fun secondContainerAndVirtualCards() {
        val f = tmp.newFile("second.psv")
        f.writeBytes(ByteBuffer.allocate(217).order(LITTLE_ENDIAN).apply {
            put("\u0000VSP".toByteArray())
            putInt(60, 2).putInt(96, 1)
            position(124)
            put("SAVE".toByteArray())
            putInt(172, 1).putInt(212, 216)
            position(180)
            put("data".toByteArray())
            put(216, 42)
        }.array())
        open(f)
        controller.onAction("mode", mapOf("optionId" to "classics"))
        val archive = Classic2ContainerTools.readPsu(runAction("extract").output())
        assertArrayEquals(byteArrayOf(42), archive.files.single().bytes)
        val card = Classic1CardEngine.createEmptyCard()
        val virtual = tmp.newFile("virtual.vmp")
        virtual.writeBytes(ByteBuffer.allocate(131200).order(LITTLE_ENDIAN).apply {
            put("\u0000PMV".toByteArray()).putInt(128)
            position(128)
            put(card)
        }.array())
        open(virtual)
        runAction("inspect")
        controller.onAction("mode", mapOf("optionId" to "classics"))
        assertArrayEquals(card, runAction("extract").output().readBytes())
        val encrypted = tmp.newFile("virtual.vme")
        java.io.RandomAccessFile(encrypted, "rw").use { it.setLength(8667136) }
        open(encrypted)
        assertTrue(runAction("inspect").any { it is UiNode.TextBlock })
    }

    @Test fun cardEccAndArchive() {
        val card = tmp.root.resolve("card.vm2")
        Classic2McfsEngine.createCard(card)
        open(card)
        assertTrue(runAction("list").any { it is UiNode.AuditDiffViewSlot })
        assertFalse(Classic2McfsEngine.fsck(runAction("convert").output()).hasEcc)
        val archive = Classic2SaveArchive("SAMPLE", listOf(Classic2SaveFile("data", byteArrayOf(42))))
        for (ext in listOf("max", "psu")) {
            val f = tmp.newFile("archive.$ext")
            f.writeBytes(if (ext == "max") Classic2ContainerTools.writeMax(archive)
                else Classic2ContainerTools.writePsu(archive))
            open(f)
            runAction("list")
            assertArrayEquals(byteArrayOf(42), runAction("extract").output().resolve("data").readBytes())
        }
    }

    @Test fun patchPreviewAndApplyLeaveInputUntouched() {
        val dir = tmp.newFolder("original")
        val data = dir.resolve("data").apply { writeBytes(ByteArray(64)) }
        val patch = tmp.newFile("change.savepatch")
        patch.writeText(":data\n[BSD:café]\nwrite at 0:AB", Charset.forName("windows-1252"))
        open(patch)
        controller.onAction("source", mapOf("value" to dir.path))
        assertTrue(runAction("preview").filterIsInstance<UiNode.AuditDiffViewSlot>().single().diffs.isNotEmpty())
        assertTrue(out.listFiles()!!.isEmpty())
        assertEquals(171.toByte(), runAction("apply").output().resolve("data").readBytes()[0])
        assertArrayEquals(ByteArray(64), data.readBytes())
        patch.writeText(":data\n[PYTHON:test]\nprint(1)")
        assertTrue(runAction("preview").any { it is UiNode.TextBlock && it.severity == UiSeverity.WARNING })
    }

    @Test fun pythonHeadersWarnWithoutExecutingScript() {
        val dir = tmp.newFolder()
        dir.resolve("data").writeBytes(ByteArray(16))
        for ((index, header) in listOf("PYTHON", "PYTHON Extra", "PYTHON:Title").withIndex()) {
            val patch = tmp.newFile("$index.savepatch")
            patch.writeText(":data\n[$header]\nprint(1)")
            open(patch)
            controller.onAction("source", mapOf("value" to dir.path))
            assertTrue(runAction("preview").any { it is UiNode.TextBlock && it.severity == UiSeverity.WARNING })
        }
    }

    @Test fun mixedPatchSkipsRequiredPythonAndAppliesSwToCopy() = checkMixedPatch("PYTHON:test (Required)")

    @Test fun mixedPatchSkipsLiteralPythonAndAppliesSwToCopy() = checkMixedPatch("PYTHON")

    private fun checkMixedPatch(header: String) {
        val dir = tmp.newFolder("source")
        val data = dir.resolve("data").apply { writeBytes(ByteArray(16)) }
        val patch = tmp.newFile("mixed.savepatch")
        patch.writeText(":data\n[SW:change]\n00000000 00000011\n[$header]\nprint(1)")
        open(patch)
        controller.onAction("source", mapOf("value" to dir.path))
        val preview = runAction("preview")
        assertTrue(preview.filterIsInstance<UiNode.AuditDiffViewSlot>().single().diffs.isNotEmpty())
        assertTrue(out.listFiles()!!.isEmpty())
        val applied = runAction("apply")
        for (nodes in listOf(preview, applied)) {
            assertTrue(nodes.any { it is UiNode.TextBlock && it.severity == UiSeverity.WARNING })
        }
        assertEquals(17.toByte(), applied.output().resolve("data").readBytes()[0])
        assertArrayEquals(ByteArray(16), data.readBytes())
    }

    @Test fun optionsAndStalePreview() {
        val dir = tmp.newFolder("source")
        val data = dir.resolve("data").apply { writeBytes(ByteArray(16)) }
        val patch = tmp.newFile("options.savepatch")
        patch.writeText(":data\n[BSD:test]\n{N}FF=Max|01=Min{/N}\nwrite at 0:{N}")
        open(patch)
        controller.onAction("source", mapOf("value" to dir.path))
        assertTrue(runAction("preview").filterIsInstance<UiNode.ChipSelectorRow>().any { it.actionId == "choice.N" })
        controller.onAction("choice.N", mapOf("optionId" to "FF"))
        runAction("preview")
        data.writeBytes(ByteArray(16).also { it[15] = 1 })
        assertTrue(runAction("apply").any { it is UiNode.TextBlock && it.severity == UiSeverity.WARNING })
        assertTrue(out.listFiles()!!.isEmpty())
    }

    @Test fun polishSecondaryDiscoverEmptyConsoleActionAndMissingProfileMessage() {
        val dir = tmp.newFolder("src_profile_req")
        dir.resolve("data").writeBytes(ByteArray(16))
        val patch = tmp.newFile("needs_hostvar.savepatch")
        patch.writeText(":data\n[BSD:stamp]\nwrite at 0:[host_username]")
        open(patch)
        val initial = controller.state.value.nodes
        val discoverBtn = initial.filterIsInstance<UiNode.ActionButtonRow>()
            .flatMap { it.actions }.first { it.id == "discover" }
        assertEquals("secondary", discoverBtn.payload["style"])
        assertEquals("", initial.filterIsInstance<UiNode.LiveConsoleSlot>().single().actionId)
        controller.onAction("source", mapOf("value" to dir.path))
        val nodes = runAction("preview")
        val warn = nodes.filterIsInstance<UiNode.TextBlock>().firstOrNull { it.severity == UiSeverity.WARNING }
        assertEquals(bundle("pt-BR")["missingProfile"], warn?.text)
    }

    @Test fun localesHaveIdenticalPlainLabels() {
        val keys = bundle("pt-BR").keys
        for (tag in listOf("pt-BR", "en-US", "es")) {
            val values = bundle(tag)
            assertEquals(58, values.size)
            assertEquals("Save Tools", values["module.name"])
            assertTrue(values.getValue("fsck").endsWith(" (fsck)"))
            for (field in listOf("TITLE", "SUB_TITLE", "DETAIL", "SAVEDATA_DIRECTORY", "ACCOUNT_ID",
                "ATTRIBUTE", "CATEGORY", "PARAMS", "PARAMS2")) {
                assertNotEquals(field, values.getValue("sfo.$field"))
            }
            assertEquals(keys, values.keys)
            for (key in listOf("save", "discover", "restore", "issues", "convert", "inspect", "create",
                "list", "verify", "extract", "undelete", "preview", "apply")) {
                assertTrue("$tag $key", values.getValue(key).length <= 18)
            }
            assertTrue(values.values.all { it.isNotBlank() && '%' !in it && '<' !in it })
            assertEquals(if (tag == "es") "Consola" else "Console", values["console"])
            val classic = when (tag) { "es" -> "Clásico"; "en-US" -> "Classic"; else -> "Clássico" }
            for (n in 1..2) assertEquals("$classic $n", values["classic$n"])
            assertEquals(if (tag == "en-US") "Portable" else "Portátil", values["portable"])
        }
    }

    @Test fun signedArchive() {
        val file = File(System.getProperty("cdk.save.archive", ""))
        assumeTrue(file.isFile)
        val raw = File(System.getProperty("cdk.trusted.pubkey")).readBytes()
        val key = when (raw.size) {
            32, 44 -> raw
            else -> {
                val text = raw.decodeToString().lines().filterNot { it.startsWith("-----") }.joinToString("").trim()
                if (text.length == 64) ByteArray(32) { text.substring(it * 2, it * 2 + 2).toInt(16).toByte() }
                else Base64.getDecoder().decode(text)
            }
        }
        require(key.size == 32 || key.size == 44)
        val trusted = CdkTrustedKey.fromPublicKey(key.copyOfRange(key.size - 32, key.size))
        val verified = CdkArchiveVerifier.verifyCdkFile(file, listOf(trusted))
        assertEquals("save-tools", verified.manifest.id)
        assertEquals(SaveToolsCdkModule::class.java.name, verified.manifest.entryClass)
    }
}

package dev.celldroid.themeeditor

import dev.celldroid.api.HostCryptoService
import dev.celldroid.api.HostMediaService
import dev.celldroid.api.HostNetworkService
import dev.celldroid.api.HostPreferencesService
import dev.celldroid.api.HostStorageService
import dev.celldroid.api.HostStringProvider
import dev.celldroid.api.HostTaskService
import dev.celldroid.api.ModuleDocument
import dev.celldroid.api.ModuleDocuments
import dev.celldroid.api.ModuleServicesV2
import dev.celldroid.api.PagedModuleController
import dev.celldroid.api.UiNode
import dev.celldroid.api.UiSeverity
import dev.celldroid.core.service.PkgVerifier
import dev.celldroid.runtime.CdkArchiveVerifier
import dev.celldroid.runtime.CdkTrustedKey
import java.io.File
import java.io.InputStream
import java.io.OutputStream
import java.security.MessageDigest
import java.util.Base64
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class ThemeEditorControllerAndSafetyTest {

    @get:Rule
    val tmp = TemporaryFolder()

    private lateinit var controller: PagedModuleController

    @After
    fun tearDown() {
        if (::controller.isInitialized) {
            controller.onDispose()
        }
    }

    private fun readBundle(tag: String): Map<String, String> {
        val stream = requireNotNull(javaClass.getResourceAsStream("/i18n/$tag.json")) {
            "Arquivo de localização ausente: /i18n/$tag.json"
        }
        val text = stream.bufferedReader(Charsets.UTF_8).use { it.readText() }
        return Json.parseToJsonElement(text).jsonObject.mapValues { it.value.jsonPrimitive.content }
    }

    private inner class FakeHostV2(
        val outDir: File,
        val safRootDir: File,
    ) : ModuleServicesV2, dev.celldroid.api.ThemePackageService by testThemePackager {
        override val localeTag = MutableStateFlow("pt-BR")
        private val bundles = mapOf(
            "pt-BR" to readBundle("pt-BR"),
            "en-US" to readBundle("en-US"),
            "es" to readBundle("es"),
        )
        private val prefs = HashMap<String, String>()
        val openedPackages = ArrayList<String>()
        var nextPickedFile: File? = null
        var nextPickedDirectory: File? = safRootDir

        override val strings = object : HostStringProvider {
            override fun get(key: String, vararg args: Any): String {
                val active = bundles[localeTag.value] ?: bundles.getValue("pt-BR")
                return active[key] ?: bundles.getValue("en-US")[key] ?: error("Chave ausente: $key")
            }

            override fun has(key: String): Boolean = key in bundles.getValue("pt-BR")
        }

        override val storage = object : HostStorageService {
            override val defaultOutputDir: String get() = outDir.canonicalPath
            override fun resolveDisplayName(uriOrPath: String): String =
                uriOrPath.removePrefix("saf://").substringAfterLast('/')

            override fun readBytes(uriOrPath: String, maxBytes: Int): ByteArray =
                File(uriOrPath.removePrefix("saf://")).readBytes()

            override fun readText(uriOrPath: String, maxBytes: Int): String =
                File(uriOrPath.removePrefix("saf://")).readText(Charsets.UTF_8)

            override fun isWritableDir(path: String): Boolean = File(path).canWrite()
        }

        override val tasks = object : HostTaskService {
            override val activeTaskSummary = MutableStateFlow<String?>(null)
            override suspend fun <T> runProgressTask(
                title: String,
                detail: String,
                block: suspend (onProgress: (Float?, String) -> Unit) -> T,
            ): T = block { _, _ -> }
        }

        override val media = object : HostMediaService {
            override fun inspectPngDimensions(bytes: ByteArray): Pair<Int, Int>? =
                PurePngCodec.peekHeaderDimensions(bytes)

            override fun encodeBase64(bytes: ByteArray): String = Base64.getEncoder().encodeToString(bytes)
            override fun decodeBase64(encoded: String): ByteArray = Base64.getDecoder().decode(encoded)
        }

        override val crypto = object : HostCryptoService {
            override val isNativeActive: Boolean = false
            override fun sha1(data: ByteArray): ByteArray = MessageDigest.getInstance("SHA-1").digest(data)
            override fun sha256(data: ByteArray): ByteArray = MessageDigest.getInstance("SHA-256").digest(data)
            override fun aes128Cmac(key16: ByteArray, data: ByteArray): ByteArray {
                // Usa o verificador CMAC do core-pkg no teste para validar também o caminho hostCrypto!
                return dev.celldroid.core.crypto.JvmPkgCryptoEngine().aes128Cmac(key16, data)
            }

            override fun ed25519Verify(publicKey32: ByteArray, message: ByteArray, signature64: ByteArray): Boolean = false
        }

        override val network = object : HostNetworkService {
            override suspend fun httpGet(url: String, headers: Map<String, String>, maxBytes: Int): Pair<Int, ByteArray> =
                error("Rede não utilizada pelo Editor de temas")

            override fun localLanAddresses(): List<String> = emptyList()
        }

        override val preferences = object : HostPreferencesService {
            override fun getString(key: String, defaultValue: String): String = prefs[key] ?: defaultValue
            override fun putString(key: String, value: String) {
                prefs[key] = value
            }

            override fun getBoolean(key: String, defaultValue: Boolean): Boolean =
                prefs[key]?.toBooleanStrictOrNull() ?: defaultValue

            override fun putBoolean(key: String, value: Boolean) {
                prefs[key] = value.toString()
            }
        }

        override val documents = object : ModuleDocuments {
            override suspend fun pick(directory: Boolean): String? {
                val chosen = if (directory) nextPickedDirectory else nextPickedFile
                return chosen?.let { "saf://${it.canonicalPath}" }
            }

            override fun list(uri: String): List<ModuleDocument> {
                val dir = File(uri.removePrefix("saf://"))
                return dir.listFiles().orEmpty().map { f ->
                    ModuleDocument("saf://${f.canonicalPath}", f.name, f.isDirectory, if (f.isFile) f.length() else 0L)
                }
            }

            override fun open(uri: String): InputStream = File(uri.removePrefix("saf://")).inputStream()

            override fun create(parent: String, name: String, directory: Boolean): String {
                val parentDir = File(parent.removePrefix("saf://"))
                val child = File(parentDir, name)
                require(!child.exists()) { "Documento já existe: $name" }
                if (directory) {
                    check(child.mkdirs())
                } else {
                    child.parentFile?.mkdirs()
                    check(child.createNewFile())
                }
                return "saf://${child.canonicalPath}"
            }

            override fun writeNew(uri: String): OutputStream = File(uri.removePrefix("saf://")).outputStream()

            override fun rename(uri: String, name: String): String {
                val src = File(uri.removePrefix("saf://"))
                val dst = File(src.parentFile, name)
                check(src.renameTo(dst))
                return "saf://${dst.canonicalPath}"
            }

            override fun delete(uri: String): Boolean = File(uri.removePrefix("saf://")).deleteRecursively()

            override fun importFile(uri: String): File {
                val src = File(uri.removePrefix("saf://"))
                val copy = File.createTempFile("saf-import-", ".${src.extension.ifBlank { "bin" }}", outDir)
                src.copyTo(copy, overwrite = true)
                return copy
            }
        }

        override fun resizePng(bytes: ByteArray, width: Int, height: Int, crop: Boolean): ByteArray {
            val decoded = PurePngCodec.decode(bytes)
            val transformed = PurePngCodec.transform(
                source = decoded,
                targetWidth = width,
                targetHeight = height,
                fitMode = if (crop) FitMode.CROP else FitMode.FIT,
            )
            return PurePngCodec.encode(transformed)
        }

        override fun openPackage(path: String) {
            openedPackages += path
        }

        override suspend fun <T> streamHttp(
            url: String,
            headers: Map<String, String>,
            consume: suspend (status: Int, headers: Map<String, String>, body: InputStream) -> T,
        ): T = error("HTTP não utilizado pelo Editor de temas")
    }

    private fun awaitIdle() = runBlocking {
        withTimeout(15_000) {
            controller.state.first { !it.isBusy }
        }
    }

    private fun dispatchAsyncAndAwait(actionId: String, payload: Map<String, String> = emptyMap()) = runBlocking {
        val beforeLogs = controller.page(3).value.nodes
            .filterIsInstance<UiNode.LiveConsoleSlot>()
            .single()
            .lines
            .size
        controller.onAction(actionId, payload)
        withTimeout(15_000) {
            controller.page(3).first { spec ->
                val currLogs = spec.nodes.filterIsInstance<UiNode.LiveConsoleSlot>().single().lines.size
                !spec.isBusy && currLogs > beforeLogs
            }
        }
    }

    @Test
    fun pagedControllerExposesFourStablePagesAndStatePointsToFirstPage() = runBlocking {
        val host = FakeHostV2(tmp.newFolder("out_pages"), tmp.newFolder("saf_pages"))
        val module = ThemeEditorCdkModule()
        assertEquals("theme-editor", module.id)
        assertEquals(2, module.apiVersion)

        controller = module.createScreen(host) as PagedModuleController
        assertEquals(listOf("Projeto", "Recursos", "Imagem", "Exportar"), controller.pageTitles)
        assertEquals(controller.page(0).value, controller.state.value)

        // Troca dinâmica de idioma reflete nas abas e páginas
        host.localeTag.value = "en-US"
        withTimeout(5_000) {
            controller.page(0).first { it.title == "Theme Editor" }
        }
        assertEquals(listOf("Project", "Assets", "Image", "Export"), controller.pageTitles)

        host.localeTag.value = "es"
        withTimeout(5_000) {
            controller.page(0).first { it.nodes.isNotEmpty() && controller.pageTitles[0] == "Proyecto" }
        }
        assertEquals(listOf("Proyecto", "Recursos", "Imagen", "Exportar"), controller.pageTitles)
    }

    @Test
    fun endToEndControllerWorkflowUndoRedoCropSafExportAndOpenInPkgStudio() {
        val outDir = tmp.newFolder("out_e2e")
        val safDir = tmp.newFolder("saf_e2e")
        val host = FakeHostV2(outDir, safDir)
        controller = ThemeEditorCdkModule().createScreen(host) as PagedModuleController

        // 1. Cria projeto em branco
        dispatchAsyncAndAwait("proj.newBlank")
        awaitIdle()

        // 2. Edita metadados com coalescência e testa Desfazer / Refazer
        controller.onAction("meta.editName", mapOf("value" to "Tema"))
        controller.onAction("meta.editName", mapOf("value" to "Tema Galáxia"))
        controller.onAction("meta.editAuthor", mapOf("value" to "Autor Teste"))
        controller.onAction("meta.editVersion", mapOf("value" to "3.0"))

        // Desfaz versão -> desfaz autor -> desfaz nome inteiro em 1 único passo coalescido!
        controller.onAction("history.undo")
        controller.onAction("history.undo")
        controller.onAction("history.undo")
        val nameFieldAfterUndo = controller.page(0).value.nodes
            .filterIsInstance<UiNode.CardGroup>()
            .flatMap { it.children }
            .filterIsInstance<UiNode.TextFieldRow>()
            .first { it.id == "meta_name" }
        assertEquals("Tema Personalizado", nameFieldAfterUndo.value)

        // Refaz nome, autor e versão
        controller.onAction("history.redo")
        controller.onAction("history.redo")
        controller.onAction("history.redo")
        val nameFieldAfterRedo = controller.page(0).value.nodes
            .filterIsInstance<UiNode.CardGroup>()
            .flatMap { it.children }
            .filterIsInstance<UiNode.TextFieldRow>()
            .first { it.id == "meta_name" }
        assertEquals("Tema Galáxia", nameFieldAfterRedo.value)

        // 3. Aba Recursos: importa ícone via SAF, adiciona som gerado e extrai tudo em pasta SAF
        val externalPng = File(tmp.root, "imported_icon.png").apply {
            writeBytes(PurePngCodec.generateTemplateIconPng(256, 256, 0xF97316))
        }
        host.nextPickedFile = externalPng
        controller.onAction("assets.newCategory", mapOf("optionId" to "ICON"))
        controller.onAction("assets.newIdInput", mapOf("value" to "icon_gallery"))
        dispatchAsyncAndAwait("assets.addFromPick")

        controller.onAction("assets.newCategory", mapOf("optionId" to "SOUND"))
        controller.onAction("assets.newIdInput", mapOf("value" to "se_cancel"))
        dispatchAsyncAndAwait("assets.addGenerated")

        host.nextPickedDirectory = safDir
        dispatchAsyncAndAwait("assets.extractAllSaf")
        val extractedSafFolders = safDir.listFiles().orEmpty().filter { it.isDirectory }
        assertEquals(1, extractedSafFolders.size)
        assertTrue(extractedSafFolders.single().listFiles().orEmpty().size >= 10)

        // 4. Aba Imagem: seleciona o ícone 256x256 recém-adicionado, recorta para 128x128 com brilho +15
        val treeItems = controller.page(1).value.nodes
            .filterIsInstance<UiNode.VirtualTreeViewerSlot>()
            .single()
            .items
        val galleryItem = treeItems.first { "icon_gallery" in it.name }
        controller.onAction("assets.selectSlot", mapOf("path" to galleryItem.path))

        val mediaBefore = controller.page(2).value.nodes
            .filterIsInstance<UiNode.MediaCanvasCardSlot>()
            .single()
        assertEquals(256, mediaBefore.widthPx)
        assertEquals(256, mediaBefore.heightPx)
        assertNotNull(mediaBefore.imageBase64)

        controller.onAction("studio.selectPreset", mapOf("optionId" to "P128"))
        controller.onAction("studio.selectFitMode", mapOf("optionId" to "CROP"))
        controller.onAction("studio.selectAnchor", mapOf("optionId" to "TOP"))
        controller.onAction("studio.selectTrim", mapOf("optionId" to "10"))
        controller.onAction("studio.selectBrightness", mapOf("optionId" to "15"))
        dispatchAsyncAndAwait("studio.applyAdjust")

        val mediaAfter = controller.page(2).value.nodes
            .filterIsInstance<UiNode.MediaCanvasCardSlot>()
            .single()
        assertEquals(128, mediaAfter.widthPx)
        assertEquals(128, mediaAfter.heightPx)

        // 5. Salva rascunho, simula interrupção e recupera pelo banner da página 0
        dispatchAsyncAndAwait("draft.save")
        val draftsDir = File(outDir, "theme-editor/drafts")
        val savedDraftDir = draftsDir.listFiles().orEmpty().single { it.isDirectory }
        File(savedDraftDir, ThemeDraftStore.SAVING_LOCK_FILE).writeText("999")
        dispatchAsyncAndAwait("draft.refresh")
        assertNotNull(controller.page(0).value.banner)
        dispatchAsyncAndAwait("draft.recoverBanner")
        assertEquals(null, controller.page(0).value.banner)

        // 6. Aba Exportar: exporta P3T em pasta SAF, gera PKG Finalizado HAN, verifica e abre no PKG Studio
        controller.onAction("export.fileStemInput", mapOf("value" to "tema_galaxia"))
        controller.onAction("export.toggleFinalized", mapOf("checked" to "true"))
        dispatchAsyncAndAwait("export.exportP3tSaf")
        assertTrue(File(safDir, "tema_galaxia.p3t").isFile)

        dispatchAsyncAndAwait("export.buildProjectPkg")
        dispatchAsyncAndAwait("export.verifyLast")

        val consoleLines = controller.page(3).value.nodes
            .filterIsInstance<UiNode.LiveConsoleSlot>()
            .single()
            .lines
        assertTrue(consoleLines.none { it.level == UiSeverity.ERROR })

        controller.onAction("export.openInPkgStudio")
        assertEquals(1, host.openedPackages.size)
        val generatedPkgFile = File(host.openedPackages.single())
        assertTrue(generatedPkgFile.isFile)
        val pkgReport = PkgVerifier().verify(generatedPkgFile, verifyHanSignature = true)
        assertTrue(pkgReport.checks.joinToString(), pkgReport.isValid)
        assertEquals(true, pkgReport.hanSignatureValid)

        // 7. Empacota P3T pronto diretamente (fluxo separado)
        controller.onAction("export.readyPathInput", mapOf("value" to File(safDir, "tema_galaxia.p3t").canonicalPath))
        dispatchAsyncAndAwait("export.packReadyPkg")
        controller.onAction("export.openInPkgStudio")
        assertEquals(2, host.openedPackages.size)
        assertTrue(host.openedPackages.last().endsWith("_direct.pkg"))
    }

    @Test
    fun localesAndSourcesAreBrandSafeAndIsolationCompliant() {
        val forbiddenBrand = Regex(
            """(?<![A-Za-z0-9])(sony|playstation|ps[1-5x]|psn|psp|psvita|vita|dualshock|sixaxis)(?![A-Za-z0-9])""",
            RegexOption.IGNORE_CASE,
        )
        val pt = readBundle("pt-BR")
        val en = readBundle("en-US")
        val es = readBundle("es")

        assertEquals("Chaves divergentes entre pt-BR e en-US", pt.keys, en.keys)
        assertEquals("Chaves divergentes entre pt-BR e es", pt.keys, es.keys)
        assertEquals(151, pt.size)

        for ((tag, map) in listOf("pt-BR" to pt, "en-US" to en, "es" to es)) {
            for ((key, text) in map) {
                assertTrue("$tag:$key vazio", text.isNotBlank())
                assertFalse("Marca proibida em $tag:$key -> $text", forbiddenBrand.containsMatchIn(text))
            }
        }

        // Audita o código-fonte de produção do módulo contra marcas proibidas e imports proibidos
        val moduleRoot = generateSequence(File(".").canonicalFile) { it.parentFile }
            .map { if (it.name == "cdk-theme-editor") it else File(it, "cdk-theme-editor") }
            .first { File(it, "build.gradle.kts").isFile }
        val mainKotlinDir = File(moduleRoot, "src/main/kotlin")
        val ktFiles = mainKotlinDir.walkTopDown().filter { it.isFile && it.extension == "kt" }.toList()
        assertEquals(6, ktFiles.size)

        for (file in ktFiles) {
            val lines = file.readLines(Charsets.UTF_8)
            lines.forEachIndexed { idx, line ->
                val trimmed = line.trimStart()
                assertFalse("Import Android proibido em ${file.name}:${idx + 1}", trimmed.startsWith("import android."))
                assertFalse("Import AWT proibido em ${file.name}:${idx + 1}", trimmed.startsWith("import java.awt."))
                assertFalse("Import app proibido em ${file.name}:${idx + 1}", trimmed.startsWith("import dev.celldroid.kit."))
                assertFalse("Import core-pkg proibido em ${file.name}:${idx + 1}", trimmed.startsWith("import dev.celldroid.core."))
                if (!trimmed.startsWith("//") && !trimmed.startsWith("*")) {
                    assertFalse(
                        "Marca registrada proibida em ${file.name}:${idx + 1}: $line",
                        forbiddenBrand.containsMatchIn(line),
                    )
                }
            }
        }
    }

    @Test
    fun signedCdkArchiveVerificationWhenBuilt() {
        val archivePath = System.getProperty("cdk.theme.archive", "")
        val archiveFile = File(archivePath)
        assumeTrue(archiveFile.isFile)

        val rawKey = File(System.getProperty("cdk.trusted.pubkey")).readBytes()
        val keyBytes = when (rawKey.size) {
            32, 44 -> rawKey
            else -> {
                val clean = rawKey.decodeToString().lines()
                    .filterNot { it.startsWith("-----") }
                    .joinToString("")
                    .trim()
                if (clean.length == 64) {
                    ByteArray(32) { i -> clean.substring(i * 2, i * 2 + 2).toInt(16).toByte() }
                } else {
                    Base64.getDecoder().decode(clean)
                }
            }
        }
        require(keyBytes.size == 32 || keyBytes.size == 44)
        val trusted = CdkTrustedKey.fromPublicKey(keyBytes.copyOfRange(keyBytes.size - 32, keyBytes.size))
        val verified = CdkArchiveVerifier.verifyCdkFile(archiveFile, listOf(trusted))
        assertEquals("theme-editor", verified.manifest.id)
        assertEquals(2, verified.manifest.minApiVersion)
        assertEquals(2, verified.manifest.maxApiVersion)
        assertEquals(ThemeEditorCdkModule::class.java.name, verified.manifest.entryClass)
    }
}

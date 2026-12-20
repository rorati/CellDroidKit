package dev.celldroid.filespkg

import dev.celldroid.api.ModuleScreenSpec
import dev.celldroid.api.PagedModuleController
import dev.celldroid.api.UiNode
import dev.celldroid.api.UiSeverity
import dev.celldroid.runtime.CdkArchiveVerifier
import dev.celldroid.runtime.CdkTrustedKey
import java.io.File
import java.net.ConnectException
import java.net.HttpURLConnection
import java.net.Socket
import java.net.URL
import java.util.Base64
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.After
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Assume.assumeTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class FilesPkgServerModuleTest {

    @get:Rule
    val tmp = TemporaryFolder()

    private lateinit var workspaceDir: File
    private lateinit var fakeHost: FakeModuleServicesV2
    private lateinit var module: FilesPkgServerModule
    private var controller: FilesPkgServerController? = null

    @Before
    fun setUp() {
        workspaceDir = tmp.newFolder("controller_workspace")
        fakeHost = FakeModuleServicesV2(workspaceDir)
        module = FilesPkgServerModule()
    }

    @After
    fun tearDown() {
        controller?.onDispose()
        module.onUnload()
    }

    private fun openController(launchUri: String? = null): FilesPkgServerController {
        controller?.onDispose()
        val created = module.createScreen(fakeHost, launchUri) as FilesPkgServerController
        controller = created
        return created
    }

    private suspend fun awaitIdleFiles(ctrl: FilesPkgServerController): ModuleScreenSpec =
        withTimeout(15_000) { ctrl.page(0).first { !it.isBusy } }

    private suspend fun awaitIdleServer(ctrl: FilesPkgServerController): ModuleScreenSpec =
        withTimeout(15_000) { ctrl.page(1).first { !it.isBusy } }

    private fun collectActionIds(spec: ModuleScreenSpec): Set<String> {
        val ids = LinkedHashSet<String>()
        spec.banner?.action?.id?.takeIf { it.isNotBlank() }?.let(ids::add)
        spec.primaryActions.forEach { if (it.id.isNotBlank()) ids.add(it.id) }
        fun visit(node: UiNode) {
            when (node) {
                is UiNode.CardGroup -> node.children.forEach(::visit)
                is UiNode.ActionButtonRow -> node.actions.forEach { if (it.id.isNotBlank()) ids.add(it.id) }
                is UiNode.ToggleRow -> if (node.actionId.isNotBlank()) ids.add(node.actionId)
                is UiNode.TextFieldRow -> if (node.actionId.isNotBlank()) ids.add(node.actionId)
                is UiNode.ChipSelectorRow -> if (node.actionId.isNotBlank()) ids.add(node.actionId)
                is UiNode.EmptyState -> node.action?.id?.takeIf { it.isNotBlank() }?.let(ids::add)
                is UiNode.VirtualTreeViewerSlot -> if (node.actionId.isNotBlank()) ids.add(node.actionId)
                is UiNode.ParamTableEditorSlot -> if (node.actionId.isNotBlank()) ids.add(node.actionId)
                is UiNode.MediaCanvasCardSlot -> node.actions.forEach { if (it.id.isNotBlank()) ids.add(it.id) }
                is UiNode.LiveConsoleSlot -> {
                    if (node.actionId.isNotBlank()) ids.add(node.actionId)
                    node.actions.forEach { if (it.id.isNotBlank()) ids.add(it.id) }
                }
                else -> Unit
            }
        }
        spec.nodes.forEach(::visit)
        return ids
    }

    @Test
    fun moduleContractPagedControllerAndDisjointActionIds() {
        assertEquals("files-pkg-server", module.id)
        assertEquals(2, module.apiVersion)

        val ctrl = openController()
        assertTrue(ctrl is PagedModuleController)
        assertEquals(listOf("Arquivos", "Servidor PKG"), ctrl.pageTitles)
        assertEquals("state deve apontar para a primeira página", ctrl.page(0).value, ctrl.state.value)

        val page0Actions = collectActionIds(ctrl.page(0).value)
        val page1Actions = collectActionIds(ctrl.page(1).value)
        assertTrue(page0Actions.isNotEmpty())
        assertTrue(page1Actions.isNotEmpty())
        assertTrue("Todas as ações da página 0 devem usar prefixo fm.", page0Actions.all { it.startsWith("fm.") })
        assertTrue("Todas as ações da página 1 devem usar prefixo srv.", page1Actions.all { it.startsWith("srv.") })
        assertTrue("IDs de ação entre páginas devem ser disjuntos", page0Actions.intersect(page1Actions).isEmpty())
    }

    @Test
    fun endToEndFileOperationsConfirmationsFavoritesOpenPackageAndFtpViaUiActions() = runBlocking {
        val pkgData = syntheticPkgBytes(32_768, seed = 21)
        val localPkg = File(workspaceDir, "addon_v1.pkg").apply { writeBytes(pkgData) }

        SimulatedConsoleFtpServer(expectedUser = "console", expectedPassword = "secret-lan-pass").use { simFtp ->
            val ctrl = openController(launchUri = localPkg.path)
            assertEquals(setOf(localPkg.canonicalPath), ctrl.fileManager.paneA.selectedIds)

            // 1. Cria pasta destino no Painel B
            ctrl.onAction("fm.selectActivePane", mapOf("optionId" to "B"))
            ctrl.onAction("fm.inputName", mapOf("value" to "dest_folder"))
            ctrl.onAction("fm.mkdir")
            awaitIdleFiles(ctrl)
            val destDir = File(workspaceDir, "dest_folder")
            assertTrue(destDir.isDirectory)

            // Entra em dest_folder no Painel B
            ctrl.onAction("fm.tree.B", mapOf("path" to destDir.canonicalPath, "selected" to destDir.canonicalPath))
            ctrl.onAction("fm.openDir.B")
            awaitIdleFiles(ctrl)
            assertEquals("/dest_folder", ctrl.fileManager.currentLocationLabel(PaneId.B))

            // 2. Copia A -> B
            ctrl.onAction("fm.selectActivePane", mapOf("optionId" to "A"))
            ctrl.onAction("fm.tree.A", mapOf("path" to localPkg.canonicalPath, "selected" to localPkg.canonicalPath))
            ctrl.onAction("fm.copyToB")
            awaitIdleFiles(ctrl)
            val copiedPkg = File(destDir, "addon_v1.pkg")
            assertArrayEquals(pkgData, copiedPkg.readBytes())

            // 3. Conflito ao copiar novamente: exige confirmação explícita via banner antes de sobrescrever
            val updatedPkgData = syntheticPkgBytes(32_768, seed = 22)
            localPkg.writeBytes(updatedPkgData)
            ctrl.onAction("fm.refresh")
            awaitIdleFiles(ctrl)
            ctrl.onAction("fm.tree.A", mapOf("path" to localPkg.canonicalPath, "selected" to localPkg.canonicalPath))
            ctrl.onAction("fm.copyToB")
            val conflictSpec = awaitIdleFiles(ctrl)
            assertNotNull("Banner de confirmação de conflito deve aparecer", conflictSpec.banner)
            assertEquals("fm.confirmOverwriteNow", conflictSpec.banner?.action?.id)
            assertArrayEquals("Sem confirmação, destino não pode mudar", pkgData, copiedPkg.readBytes())

            ctrl.onAction("fm.confirmOverwriteNow")
            awaitIdleFiles(ctrl)
            assertArrayEquals(updatedPkgData, copiedPkg.readBytes())

            // 4. Propriedades + Abrir no PKG Studio
            ctrl.onAction("fm.tree.A", mapOf("path" to localPkg.canonicalPath, "selected" to localPkg.canonicalPath))
            ctrl.onAction("fm.properties")
            val propsSpec = awaitIdleFiles(ctrl)
            assertTrue(
                propsSpec.nodes.filterIsInstance<UiNode.CardGroup>().any { it.id == "fm.card.props" },
            )
            ctrl.onAction("fm.inspectPkg")
            awaitIdleFiles(ctrl)
            assertEquals(listOf(localPkg.canonicalPath), fakeHost.openedPackages)

            // 5. Favoritos + Conexão FTP sem nunca persistir senha em preferências
            ctrl.onAction("fm.selectActivePane", mapOf("optionId" to "B"))
            ctrl.onAction("fm.favoriteAdd")
            ctrl.onAction("fm.setBackend.B", mapOf("optionId" to "FTP"))
            awaitIdleFiles(ctrl)
            ctrl.onAction("fm.inputFtpHost.B", mapOf("value" to "127.0.0.1"))
            ctrl.onAction("fm.inputFtpPort.B", mapOf("value" to simFtp.port.toString()))
            ctrl.onAction("fm.inputFtpUser.B", mapOf("value" to "console"))
            ctrl.onAction("fm.inputFtpPass.B", mapOf("value" to "secret-lan-pass"))
            ctrl.onAction("fm.selectFtpQuick.B", mapOf("optionId" to "/dev_hdd0/packages"))
            ctrl.onAction("fm.connectFtp.B")
            awaitIdleFiles(ctrl)
            assertTrue(ctrl.fileManager.paneB.ftpConnected)
            assertTrue(
                "Nenhuma preferência pode armazenar a senha FTP",
                fakeHost.prefsMap.values.none { "secret-lan-pass" in it },
            )

            // Volta ao favorito local salvo
            ctrl.onAction("fm.openFavorite", mapOf("optionId" to "LOCAL:dest_folder"))
            awaitIdleFiles(ctrl)
            assertEquals(PaneBackend.LOCAL, ctrl.fileManager.paneB.backend)
            assertEquals("/dest_folder", ctrl.fileManager.currentLocationLabel(PaneId.B))

            // 6. Exclusão confirmada (clicar Excluir apenas abre o banner; só confirmDeleteNow apaga)
            ctrl.onAction("fm.tree.B", mapOf("path" to copiedPkg.canonicalPath, "selected" to copiedPkg.canonicalPath))
            ctrl.onAction("fm.delete")
            val deleteConfirmSpec = ctrl.page(0).value
            assertEquals("fm.confirmDeleteNow", deleteConfirmSpec.banner?.action?.id)
            assertTrue("Arquivo não pode ser apagado antes da confirmação", copiedPkg.isFile)

            ctrl.onAction("fm.confirmDeleteNow")
            awaitIdleFiles(ctrl)
            assertFalse("Arquivo deve ser removido após confirmação", copiedPkg.exists())
        }
    }

    @Test
    fun endToEndServerLifecycleViaUiActionsAndAutomaticStopOnModuleUnload() = runBlocking {
        val pkgBytes = syntheticPkgBytes(90_000, seed = 88)
        val pkgFile = File(workspaceDir, "installable_patch.pkg").apply { writeBytes(pkgBytes) }
        File(workspaceDir, "private_sibling.pkg").writeBytes(syntheticPkgBytes(4096, seed = 89))

        val ctrl = openController()
        ctrl.onAction("fm.tree.A", mapOf("path" to pkgFile.canonicalPath, "selected" to pkgFile.canonicalPath))
        ctrl.onAction("fm.sendToServer")
        awaitIdleFiles(ctrl)
        awaitIdleServer(ctrl)

        assertEquals(1, ctrl.pkgServer.state.value.sharedItems.size)

        // Inicia servidor na porta automática (0)
        ctrl.onAction("srv.inputHost", mapOf("value" to "127.0.0.1"))
        ctrl.onAction("srv.inputPort", mapOf("value" to "0"))
        ctrl.onAction("srv.start")

        val runningSpec = ctrl.page(1).value
        val boundPort = ctrl.pkgServer.state.value.boundPort
        assertTrue(ctrl.pkgServer.isRunning)
        assertTrue(boundPort > 0)
        assertEquals("srv.stop", runningSpec.banner?.action?.id)

        // Aviso de distinção entre entrega HTTP e instalação no Console deve estar visível na tela
        val installNotice = fakeHost.strings.get("srv.installNotice")
        assertTrue(
            runningSpec.nodes.filterIsInstance<UiNode.TextBlock>().any { it.text == installNotice },
        )

        // Cliente HTTP independente baixa o pacote autorizado
        val url = URL("http://127.0.0.1:$boundPort/pkg/installable_patch.pkg")
        val downloaded = (url.openConnection() as HttpURLConnection).run {
            connectTimeout = 5_000
            readTimeout = 5_000
            assertEquals(200, responseCode)
            inputStream.use { it.readBytes() }
        }
        assertArrayEquals(pkgBytes, downloaded)

        // Irmão não selecionado na mesma pasta deve retornar 403
        val forbiddenCode = (URL("http://127.0.0.1:$boundPort/pkg/private_sibling.pkg").openConnection() as HttpURLConnection).run {
            connectTimeout = 5_000
            readTimeout = 5_000
            responseCode
        }
        assertEquals(403, forbiddenCode)

        // Descarregar/remover o módulo (module.onUnload) deve encerrar imediatamente o servidor ativo!
        module.onUnload()
        assertFalse("Servidor deve parar imediatamente em onUnload()", ctrl.pkgServer.isRunning)
        try {
            Socket("127.0.0.1", boundPort).close()
            fail("Porta do servidor deveria estar fechada após onUnload()")
        } catch (_: ConnectException) {
            // Esperado.
        }
    }

    @Test
    fun allThreeLocalesAreSynchronizedBrandSafeAndReactive() {
        val forbiddenTrademarkRegex = Regex(
            """(?<![A-Za-z0-9])(sony|playstation|ps[1-5x]|psn|psp|psvita|vita|dualshock|sixaxis)(?![A-Za-z0-9])""",
            RegexOption.IGNORE_CASE,
        )
        val forbiddenEmbutidoRegex = Regex("""embutid[oa]s?|incrustad[oa]s?|embebid[oa]s?""", RegexOption.IGNORE_CASE)
        val placeholderRegex = Regex("""%\d+\$[-+0-9.]*[a-zA-Z]""")

        fun readLocale(tag: String): Map<String, String> {
            val raw = javaClass.getResource("/i18n/$tag.json")!!.readText(Charsets.UTF_8)
            return Json.parseToJsonElement(raw).jsonObject.mapValues { it.value.jsonPrimitive.content }
        }

        val pt = readLocale("pt-BR")
        val en = readLocale("en-US")
        val es = readLocale("es")

        assertEquals(pt.keys, en.keys)
        assertEquals(pt.keys, es.keys)

        for ((tag, map) in listOf("pt-BR" to pt, "en-US" to en, "es" to es)) {
            for ((key, text) in map) {
                assertTrue("$tag:$key vazio", text.isNotBlank())
                assertFalse("$tag:$key contém marca registrada proibida", forbiddenTrademarkRegex.containsMatchIn(text))
                assertFalse("$tag:$key contém termo proibido", forbiddenEmbutidoRegex.containsMatchIn(text))
                val ptPlaceholders = placeholderRegex.findAll(pt.getValue(key)).map { it.value }.sorted().toList()
                val curPlaceholders = placeholderRegex.findAll(text).map { it.value }.sorted().toList()
                assertEquals("Placeholders divergentes em $tag:$key", ptPlaceholders, curPlaceholders)
            }
        }

        val ctrl = openController()
        assertEquals(listOf("Arquivos", "Servidor PKG"), ctrl.pageTitles)

        fakeHost.localeTag.value = "en-US"
        assertEquals(listOf("Files", "PKG Server"), ctrl.pageTitles)
        assertEquals("Files", withTimeoutOrImmediate(ctrl.page(0).value.title) { ctrl.page(0).value.title })

        fakeHost.localeTag.value = "es"
        assertEquals(listOf("Archivos", "Servidor PKG"), ctrl.pageTitles)
    }

    private fun <T> withTimeoutOrImmediate(initial: T, read: () -> T): T {
        val deadline = System.currentTimeMillis() + 3_000L
        var last = initial
        while (System.currentTimeMillis() < deadline) {
            last = read()
            if (last == "Files") return last
            Thread.sleep(15L)
        }
        return last
    }

    @Test
    fun signedArchive() {
        val file = File(System.getProperty("cdk.filespkg.archive", ""))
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
        assertEquals("files-pkg-server", verified.manifest.id)
        assertEquals(2, verified.manifest.minApiVersion)
        assertEquals(2, verified.manifest.maxApiVersion)
        assertEquals(FilesPkgServerModule::class.java.name, verified.manifest.entryClass)
    }
}

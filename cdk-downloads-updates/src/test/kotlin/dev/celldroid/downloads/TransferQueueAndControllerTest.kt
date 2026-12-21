package dev.celldroid.downloads

import dev.celldroid.api.CdkFileDigest
import dev.celldroid.api.CellModule
import dev.celldroid.api.HostCryptoService
import dev.celldroid.api.HostMediaService
import dev.celldroid.api.HostNetworkService
import dev.celldroid.api.HostPreferencesService
import dev.celldroid.api.HostServices
import dev.celldroid.api.HostStorageService
import dev.celldroid.api.HostStringProvider
import dev.celldroid.api.HostTaskService
import dev.celldroid.api.ModuleDocument
import dev.celldroid.api.ModuleDocuments
import dev.celldroid.api.ModuleManifest
import dev.celldroid.api.ModuleScreenSpec
import dev.celldroid.api.ModuleServicesV2
import dev.celldroid.api.PagedModuleController
import dev.celldroid.api.UiNode
import dev.celldroid.core.updates.TitleUpdatePackage
import dev.celldroid.runtime.CLASSES_DEX_ENTRY
import dev.celldroid.runtime.CdkArchiveVerifier
import dev.celldroid.runtime.CdkTrustedKey
import dev.celldroid.runtime.Ed25519JvmVerifier
import dev.celldroid.runtime.I18N_EN_US_ENTRY
import dev.celldroid.runtime.I18N_PT_BR_ENTRY
import dev.celldroid.runtime.MANIFEST_ENTRY
import dev.celldroid.runtime.SIG_ENTRY
import dev.celldroid.runtime.computeKeyId
import dev.celldroid.runtime.encodeSignatureBlob
import java.io.BufferedReader
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.io.InputStream
import java.io.InputStreamReader
import java.io.OutputStream
import java.net.HttpURLConnection
import java.net.InetAddress
import java.net.ServerSocket
import java.net.URL
import java.nio.charset.StandardCharsets
import java.security.KeyPairGenerator
import java.security.MessageDigest
import java.security.Signature
import java.security.spec.NamedParameterSpec
import java.util.Base64
import java.util.Collections
import java.util.Enumeration
import java.util.Locale
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicInteger
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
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
import org.junit.Assert.assertNotSame
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class TransferQueueAndControllerTest {

    @get:Rule
    val tmp = TemporaryFolder()

    private val activeControllers = mutableListOf<DownloadsUpdatesController>()
    private val activeServers = mutableListOf<LocalRangeHttpServer>()

    @After
    fun tearDown() {
        activeControllers.forEach { runCatching { it.onDispose() } }
        activeControllers.clear()
        activeServers.forEach { runCatching { it.close() } }
        activeServers.clear()
    }

    // ------------------------------------------------------------------
    // 1. Contrato API v2, PagedModuleController, Disjunção de Action IDs e i18n dinâmico
    // ------------------------------------------------------------------

    @Test
    fun pagedControllerContractDisjointActionsLocaleSwitchAndNoInventedCatalog() {
        val outDir = tmp.newFolder("module_out")
        val host = FakeModuleServicesV2(outDir)
        val module = DownloadsUpdatesCdkModule()
        assertEquals("downloads-updates", module.id)
        assertEquals(2, module.apiVersion)

        val controller = (module.createScreen(host) as DownloadsUpdatesController).also { activeControllers += it }
        assertTrue(controller is PagedModuleController)
        assertEquals(listOf("Downloads", "Atualizações de jogos"), controller.pageTitles)
        assertEquals(controller.page(0).value, controller.state.value)

        // Sem fontes carregadas não há catálogo inventado (EmptyState nas duas abas)
        assertTrue(controller.page(0).value.nodes.any { it is UiNode.EmptyState })
        assertTrue(controller.page(1).value.nodes.any { it is UiNode.EmptyState })

        // Popula estado nas duas páginas e um item na fila para testar disjunção completa de actionIds
        val pkgBytes = AuthorizedCatalogAndUpdatesTest.buildSyntheticRetailPkgHeaderOnly(
            contentId = "UP0001-HBTS00001_00-TESTPACKAGE00001",
            tlvVersion = "01.00",
        )
        controller.queueEngine.enqueueDirectLink(
            rawUrl = "https://downloads.example.org/test_tool.pkg",
            optionalTitle = "Ferramenta Teste",
            optionalHash = sha256Hex(pkgBytes),
        )

        val p0Spec = controller.page(0).value
        val p1Spec = controller.page(1).value
        val jsonCodec = Json { encodeDefaults = true }
        assertEquals(p0Spec, jsonCodec.decodeFromString(ModuleScreenSpec.serializer(), jsonCodec.encodeToString(ModuleScreenSpec.serializer(), p0Spec)))
        assertEquals(p1Spec, jsonCodec.decodeFromString(ModuleScreenSpec.serializer(), jsonCodec.encodeToString(ModuleScreenSpec.serializer(), p1Spec)))

        val p0Actions = collectAllActionIds(p0Spec)
        val p1Actions = collectAllActionIds(p1Spec)
        assertTrue(p0Actions.isNotEmpty())
        assertTrue(p1Actions.isNotEmpty())
        assertEquals("Action IDs entre página 0 e página 1 devem ser 100% disjuntos", emptySet<String>(), p0Actions.intersect(p1Actions))

        // Mudança de idioma atualiza títulos das abas
        host.localeFlow.value = "en-US"
        assertEquals(listOf("Downloads", "Game Updates"), controller.pageTitles)
        host.localeFlow.value = "es"
        assertEquals(listOf("Descargas", "Actualizaciones de juegos"), controller.pageTitles)
    }

    // ------------------------------------------------------------------
    // 2. Servidor HTTP Local Real: Range Resume, Persistência, SHA-1 de Update, PKG Studio e SAF
    // ------------------------------------------------------------------

    @Test
    fun realLocalHttpServerDownloadResumeRangeUpdateSha1OpenPkgStudioAndExportSaf() = runBlocking {
        val outDir = tmp.newFolder("http_real_out")
        val pkgBytes = AuthorizedCatalogAndUpdatesTest.buildSyntheticRetailPkgHeaderOnly(
            contentId = "UP0001-BLUS30481_00-PATCHSEQUENCE001",
            tlvVersion = "01.02",
            payloadBytes = 96 * 1024,
        )
        val bodySha1 = sha1Hex(pkgBytes.copyOfRange(0, pkgBytes.size - 32))

        val server = LocalRangeHttpServer(pkgBytes, etag = "\"patch-v102\"", supportRange = true).also { activeServers += it }
        val host = FakeModuleServicesV2(outDir)

        // Simula primeira sessão interrompida com metade dos bytes já gravados em .part na fila persistida
        val firstController = DownloadsUpdatesController(
            host = host,
            retryDelayMs = 0L,
        ).also { activeControllers += it }

        val updatePkg = TitleUpdatePackage(
            version = "01.02",
            sizeBytes = pkgBytes.size.toLong(),
            sha1Expected = bodySha1,
            url = server.url("/updates/BLUS30481_0102.pkg"),
            minSystemVersion = "03.6000",
            drmType = "free",
        )
        val enqueued = firstController.queueEngine.enqueueUpdatePackage("BLUS30481", "Aventura", updatePkg)
        assertTrue(enqueued is EnqueueOutcome.Added)
        val itemId = (enqueued as EnqueueOutcome.Added).item.id

        // Pausa antes de iniciar o worker, grava metade do arquivo .part como se tivesse sido pausado a 40 KiB
        firstController.queueEngine.requestPause(itemId)
        val partFile = firstController.workspace.resolveStagingFile("$itemId.part")
        val splitPoint = 40 * 1024
        partFile.writeBytes(pkgBytes.copyOfRange(0, splitPoint))
        firstController.onDispose()
        activeControllers.remove(firstController)

        // Segunda sessão: recarrega fila persistida do disco e retoma via HTTP Range 206
        val secondHost = FakeModuleServicesV2(outDir)
        val secondController = DownloadsUpdatesController(
            host = secondHost,
            retryDelayMs = 0L,
        ).also { activeControllers += it }

        val restored = secondController.queueEngine.snapshot().single()
        assertEquals(itemId, restored.id)
        assertEquals(TransferStatus.PAUSED, restored.status)

        secondController.onAction("p1.q.resume.$itemId")
        awaitTerminalOrOverwrite(secondController, itemId)

        val completed = secondController.queueEngine.snapshot().single()
        assertEquals(TransferStatus.COMPLETED, completed.status)
        assertEquals(ResumeCapability.SUPPORTED, completed.resumeCapability)
        assertFalse(completed.restartedWithoutResume)
        assertTrue("Servidor local deve ter recebido cabeçalho Range", server.receivedRanges.any { it == "bytes=$splitPoint-" })

        val savedFile = File(requireNotNull(completed.savedPath))
        assertTrue(savedFile.isFile)
        assertArrayEquals(pkgBytes, savedFile.readBytes())
        assertTrue(completed.verifiedHash.orEmpty().contains(bodySha1))

        // Abrir no PKG Studio
        secondController.onAction("p0.q.openStudio.$itemId")
        assertEquals(listOf(savedFile.canonicalPath), secondHost.openedPackages)

        // Exportar cópia via SAF (inclusive desambiguando nome existente)
        secondHost.safTreeFiles["content://saf/tree/exports"] = linkedMapOf(savedFile.name to ByteArray(4))
        secondHost.nextPickedDirectoryUri = "content://saf/tree/exports"
        secondController.onAction("p0.q.exportSaf.$itemId")
        withTimeout(5_000) {
            while (secondHost.safTreeFiles.getValue("content://saf/tree/exports").size < 2) {
                kotlinx.coroutines.delay(20)
            }
        }
        val exportedNames = secondHost.safTreeFiles.getValue("content://saf/tree/exports")
        val disambiguatedKey = exportedNames.keys.first { it != savedFile.name }
        assertArrayEquals(pkgBytes, exportedNames.getValue(disambiguatedKey))

        // Reverificar íntegro -> OK; após corrupção externa -> falha detectada
        assertTrue(secondController.queueEngine.reverifyCompleted(itemId))
        savedFile.writeBytes(pkgBytes.copyOf().also { it[pkgBytes.size - 40] = (it[pkgBytes.size - 40] + 1).toByte() })
        assertFalse(secondController.queueEngine.reverifyCompleted(itemId))
        assertEquals(TransferStatus.FAILED, secondController.queueEngine.snapshot().single().status)
    }

    // ------------------------------------------------------------------
    // 3. Servidor Sem Suporte a Retomada (200 OK em pedido com Range)
    // ------------------------------------------------------------------

    @Test
    fun serverWithoutRangeSupportRestartsCleanlyAndMarksUnsupported() = runBlocking {
        val outDir = tmp.newFolder("no_range_out")
        val pkgBytes = AuthorizedCatalogAndUpdatesTest.buildSyntheticRetailPkgHeaderOnly(
            contentId = "UP0001-HBNR00001_00-NORESUMESERVER01",
            tlvVersion = "01.00",
            payloadBytes = 32 * 1024,
        )
        val expectedSha256 = sha256Hex(pkgBytes)
        val server = LocalRangeHttpServer(pkgBytes, etag = "\"static-v1\"", supportRange = false).also { activeServers += it }
        val host = FakeModuleServicesV2(outDir)
        val workspace = ModuleWorkspacePaths(outDir)
        val engine = DownloadQueueEngine(
            workspace = workspace,
            persistence = TransferQueuePersistence(workspace),
            httpClient = ModuleServicesHttpClient(host),
            retryDelayMs = 0L,
        )

        val added = engine.enqueueDirectLink(
            rawUrl = server.url("/files/no_resume.pkg"),
            optionalTitle = "Sem Retomada",
            optionalHash = expectedSha256,
        ) as EnqueueOutcome.Added
        val itemId = added.item.id

        // Simula 10 KiB prévios em .part (com lixo diferente para garantir que foi truncado e não concatenado)
        workspace.resolveStagingFile("$itemId.part").writeBytes(ByteArray(10 * 1024) { 0x7E })

        engine.processSingleItem(itemId) { _, _ -> }
        val snap = engine.snapshot().single()
        assertEquals(TransferStatus.COMPLETED, snap.status)
        assertEquals(ResumeCapability.UNSUPPORTED, snap.resumeCapability)
        assertTrue(snap.restartedWithoutResume)
        assertArrayEquals(pkgBytes, File(requireNotNull(snap.savedPath)).readBytes())
    }

    // ------------------------------------------------------------------
    // 4. Conteúdo Remoto Alterado Durante a Pausa (ETag diferente -> REMOTE_CONTENT_CHANGED + Retry)
    // ------------------------------------------------------------------

    @Test
    fun remoteContentChangedDuringPauseFailsSafelyAndRetryDownloadsNewVersion() = runBlocking {
        val outDir = tmp.newFolder("content_changed_out")
        val v1Bytes = AuthorizedCatalogAndUpdatesTest.buildSyntheticRetailPkgHeaderOnly(
            contentId = "UP0001-HBCH00001_00-CONTENTCHANGED01",
            tlvVersion = "01.00",
            payloadBytes = 24 * 1024,
        )
        val v2Bytes = AuthorizedCatalogAndUpdatesTest.buildSyntheticRetailPkgHeaderOnly(
            contentId = "UP0001-HBCH00001_00-CONTENTCHANGED02",
            tlvVersion = "02.00",
            payloadBytes = 28 * 1024,
        )

        var currentServed = v1Bytes
        var currentEtag = "\"etag-v1\""
        var pauseTriggered = false
        lateinit var engine: DownloadQueueEngine
        var activeItemId = ""

        val transport = HttpStreamClient { _, headers, _, consume ->
            val range = headers["Range"] ?: headers["range"]
            if (!pauseTriggered && range == null) {
                // Primeira tentativa entrega 8 KiB e aciona pausa no meio do stream
                val pausingStream = object : InputStream() {
                    var pos = 0
                    override fun read(): Int = error("unused")
                    override fun read(b: ByteArray, off: Int, len: Int): Int {
                        if (pos >= 8192) {
                            pauseTriggered = true
                            engine.requestPause(activeItemId)
                        }
                        if (pos >= currentServed.size) return -1
                        val n = minOf(len, 4096, currentServed.size - pos)
                        System.arraycopy(currentServed, pos, b, off, n)
                        pos += n
                        return n
                    }
                }
                consume(
                    200,
                    mapOf(
                        "content-length" to currentServed.size.toString(),
                        "etag" to currentEtag,
                        "accept-ranges" to "bytes",
                    ),
                    pausingStream,
                )
            } else if (range != null) {
                val start = range.removePrefix("bytes=").removeSuffix("-").toInt()
                val slice = currentServed.copyOfRange(start, currentServed.size)
                consume(
                    206,
                    mapOf(
                        "content-length" to slice.size.toString(),
                        "content-range" to "bytes $start-${currentServed.size - 1}/${currentServed.size}",
                        "etag" to currentEtag,
                    ),
                    ByteArrayInputStream(slice),
                )
            } else {
                consume(
                    200,
                    mapOf(
                        "content-length" to currentServed.size.toString(),
                        "etag" to currentEtag,
                    ),
                    ByteArrayInputStream(currentServed),
                )
            }
        }

        val workspace = ModuleWorkspacePaths(outDir)
        engine = DownloadQueueEngine(
            workspace = workspace,
            persistence = TransferQueuePersistence(workspace),
            httpClient = transport,
            retryDelayMs = 0L,
        )

        val added = engine.enqueueDirectLink(
            rawUrl = "https://downloads.example.org/changing_pkg.pkg",
            optionalTitle = "Pacote Mutável",
            optionalHash = "",
        ) as EnqueueOutcome.Added
        activeItemId = added.item.id

        engine.processSingleItem(activeItemId) { _, _ -> }
        assertEquals(TransferStatus.PAUSED, engine.snapshot().single().status)
        assertTrue(engine.snapshot().single().downloadedBytes >= 8192L)

        // Servidor publica nova compilação enquanto o download estava pausado
        currentServed = v2Bytes
        currentEtag = "\"etag-v2\""

        assertTrue(engine.prepareResumeOrRetry(activeItemId))
        engine.processSingleItem(activeItemId) { _, _ -> }
        val failedChanged = engine.snapshot().single()
        assertEquals(TransferStatus.FAILED, failedChanged.status)
        assertEquals(TransferErrorCode.REMOTE_CONTENT_CHANGED, failedChanged.errorCode)

        // Ao tentar novamente após REMOTE_CONTENT_CHANGED, baixa a nova versão íntegra do zero
        assertTrue(engine.prepareResumeOrRetry(activeItemId))
        engine.processSingleItem(activeItemId) { _, _ -> }
        val recovered = engine.snapshot().single()
        assertEquals(TransferStatus.COMPLETED, recovered.status)
        assertArrayEquals(v2Bytes, File(requireNotNull(recovered.savedPath)).readBytes())
    }

    // ------------------------------------------------------------------
    // 5. Perda de Rede (Retry Automático Limitado), Arquivo Incompleto, Hash Inválido, Duplicatas e Falta de Espaço
    // ------------------------------------------------------------------

    @Test
    fun networkLossRetriesIncompleteFileBadHashDuplicatesAndInsufficientSpace() = runBlocking {
        val outDir = tmp.newFolder("edge_cases_out")
        val pkgBytes = AuthorizedCatalogAndUpdatesTest.buildSyntheticRetailPkgHeaderOnly(
            contentId = "UP0001-HBED00001_00-EDGECASESuite001",
            tlvVersion = "01.00",
            payloadBytes = 16 * 1024,
        )
        val goodSha256 = sha256Hex(pkgBytes)

        // A) Falha transitória na tentativa 1 com recuperação via Range na tentativa 2
        val transientCalls = AtomicInteger(0)
        val transientClient = HttpStreamClient { _, headers, _, consume ->
            val call = transientCalls.incrementAndGet()
            if (call == 1) {
                val brokenStream = object : InputStream() {
                    var sent = 0
                    override fun read(): Int = error("unused")
                    override fun read(b: ByteArray, off: Int, len: Int): Int {
                        if (sent >= 4096) throw IOException("Conexão caiu")
                        val n = minOf(len, 4096 - sent)
                        System.arraycopy(pkgBytes, sent, b, off, n)
                        sent += n
                        return n
                    }
                }
                consume(200, mapOf("content-length" to pkgBytes.size.toString(), "etag" to "\"e1\""), brokenStream)
            } else {
                val start = headers["Range"]!!.removePrefix("bytes=").removeSuffix("-").toInt()
                val rest = pkgBytes.copyOfRange(start, pkgBytes.size)
                consume(
                    206,
                    mapOf(
                        "content-length" to rest.size.toString(),
                        "content-range" to "bytes $start-${pkgBytes.size - 1}/${pkgBytes.size}",
                        "etag" to "\"e1\"",
                    ),
                    ByteArrayInputStream(rest),
                )
            }
        }
        val wsA = ModuleWorkspacePaths(File(outDir, "a"))
        val engineA = DownloadQueueEngine(wsA, TransferQueuePersistence(wsA), transientClient, retryDelayMs = 0L)
        val itemA = (engineA.enqueueDirectLink("https://example.org/a.pkg", "A", goodSha256) as EnqueueOutcome.Added).item
        // Duplicata bloqueada
        assertTrue(engineA.enqueueDirectLink("https://example.org/a.pkg", "A2", goodSha256) is EnqueueOutcome.Duplicate)
        assertEquals(1, engineA.snapshot().size)

        engineA.processSingleItem(itemA.id) { _, _ -> }
        val doneA = engineA.snapshot().single()
        assertEquals(TransferStatus.COMPLETED, doneA.status)
        assertEquals(2, doneA.attempt)
        assertArrayEquals(pkgBytes, File(requireNotNull(doneA.savedPath)).readBytes())

        // B) Perda permanente de rede -> esgota maxAttempts (3) -> NETWORK_LOST
        val deadCalls = AtomicInteger(0)
        val deadClient = HttpStreamClient { _, _, _, _ ->
            deadCalls.incrementAndGet()
            throw IOException("Rede offline")
        }
        val wsB = ModuleWorkspacePaths(File(outDir, "b"))
        val engineB = DownloadQueueEngine(wsB, TransferQueuePersistence(wsB), deadClient, retryDelayMs = 0L)
        val itemB = (engineB.enqueueDirectLink("https://example.org/b.pkg", "B", "") as EnqueueOutcome.Added).item
        engineB.processSingleItem(itemB.id) { _, _ -> }
        val failedB = engineB.snapshot().single()
        assertEquals(TransferStatus.FAILED, failedB.status)
        assertEquals(TransferErrorCode.NETWORK_LOST, failedB.errorCode)
        assertEquals(3, deadCalls.get())

        // C) Arquivo incompleto / truncado (EOF antes de Content-Length) -> INCOMPLETE_FILE
        val truncatedClient = HttpStreamClient { _, _, _, consume ->
            val half = pkgBytes.copyOf(pkgBytes.size / 2)
            consume(200, mapOf("content-length" to pkgBytes.size.toString()), ByteArrayInputStream(half))
        }
        val wsC = ModuleWorkspacePaths(File(outDir, "c"))
        val engineC = DownloadQueueEngine(wsC, TransferQueuePersistence(wsC), truncatedClient, retryDelayMs = 0L)
        val itemC = (engineC.enqueueDirectLink("https://example.org/c.pkg", "C", "") as EnqueueOutcome.Added).item
        engineC.processSingleItem(itemC.id) { _, _ -> }
        assertEquals(TransferErrorCode.INCOMPLETE_FILE, engineC.snapshot().single().errorCode)

        // D) Hash divergente -> CONTENT_VERIFICATION_FAILED
        val wrongSha = "f".repeat(64)
        val okStreamClient = HttpStreamClient { _, _, _, consume ->
            consume(200, mapOf("content-length" to pkgBytes.size.toString()), ByteArrayInputStream(pkgBytes))
        }
        val wsD = ModuleWorkspacePaths(File(outDir, "d"))
        val engineD = DownloadQueueEngine(wsD, TransferQueuePersistence(wsD), okStreamClient, retryDelayMs = 0L)
        val itemD = (engineD.enqueueDirectLink("https://example.org/d.pkg", "D", wrongSha) as EnqueueOutcome.Added).item
        engineD.processSingleItem(itemD.id) { _, _ -> }
        assertEquals(TransferErrorCode.CONTENT_VERIFICATION_FAILED, engineD.snapshot().single().errorCode)

        // E) Espaço insuficiente -> INSUFFICIENT_SPACE
        val wsE = ModuleWorkspacePaths(File(outDir, "e"))
        val engineE = DownloadQueueEngine(
            workspace = wsE,
            persistence = TransferQueuePersistence(wsE),
            httpClient = okStreamClient,
            usableSpaceProvider = UsableSpaceProvider { 1024L }, // apenas 1 KiB livre
            retryDelayMs = 0L,
        )
        val itemE = (engineE.enqueueDirectLink("https://example.org/e.pkg", "E", goodSha256) as EnqueueOutcome.Added).item
        engineE.processSingleItem(itemE.id) { _, _ -> }
        assertEquals(TransferErrorCode.INSUFFICIENT_SPACE, engineE.snapshot().single().errorCode)
    }

    // ------------------------------------------------------------------
    // 6. Confirmação de Sobrescrita, Backup Verificável por SHA-256 e Rollback em Falha de Escrita
    // ------------------------------------------------------------------

    @Test
    fun overwriteRequiresConfirmationCreatesVerifiedBackupAndRollsBackOnWriteFailure() = runBlocking {
        val outDir = tmp.newFolder("overwrite_out")
        val originalBytes = AuthorizedCatalogAndUpdatesTest.buildSyntheticRetailPkgHeaderOnly(
            contentId = "UP0001-HBOW00001_00-ORIGINALPACKAGE1",
            tlvVersion = "01.00",
            payloadBytes = 4096,
        )
        val updatedBytes = AuthorizedCatalogAndUpdatesTest.buildSyntheticRetailPkgHeaderOnly(
            contentId = "UP0001-HBOW00001_00-UPDATEDPACKAGE02",
            tlvVersion = "02.00",
            payloadBytes = 8192,
        )
        val originalSha = sha256Hex(originalBytes)
        val updatedSha = sha256Hex(updatedBytes)

        val ws = ModuleWorkspacePaths(outDir)
        val existingTarget = ws.resolveDownloadTarget("app_release.pkg").apply { writeBytes(originalBytes) }

        var failCommit = true
        val faultInjectableCommit = FileCommitStrategy { stagedSource, targetFile ->
            if (failCommit) {
                // Simula falha catastrófica no meio da sobrescrita após sujar o arquivo de destino
                targetFile.writeBytes(byteArrayOf(0x00, 0x01, 0x02))
                throw IOException("Falha simulada de I/O durante substituição")
            } else {
                DefaultFileCommitStrategy.commitFile(stagedSource, targetFile)
            }
        }

        val httpClient = HttpStreamClient { _, _, _, consume ->
            consume(200, mapOf("content-length" to updatedBytes.size.toString()), ByteArrayInputStream(updatedBytes))
        }
        val engine = DownloadQueueEngine(
            workspace = ws,
            persistence = TransferQueuePersistence(ws),
            httpClient = httpClient,
            commitStrategy = faultInjectableCommit,
            retryDelayMs = 0L,
        )

        val added = engine.enqueueDirectLink(
            rawUrl = "https://downloads.example.org/app_release.pkg",
            optionalTitle = "App Release",
            optionalHash = updatedSha,
        ) as EnqueueOutcome.Added

        engine.processSingleItem(added.item.id) { _, _ -> }

        // Deve parar em AWAITING_OVERWRITE sem tocar no arquivo original
        val awaiting = engine.snapshot().single()
        assertEquals(TransferStatus.AWAITING_OVERWRITE, awaiting.status)
        assertArrayEquals(originalBytes, existingTarget.readBytes())

        // Tentativa 1 de confirmação com falha simulada: rollback deve restaurar o original bit-a-bit!
        assertFalse(engine.confirmOverwriteWithVerifiedBackup(added.item.id))
        val afterRollback = engine.snapshot().single()
        assertEquals(TransferStatus.FAILED, afterRollback.status)
        assertEquals(TransferErrorCode.BACKUP_OR_WRITE_FAILED, afterRollback.errorCode)
        assertArrayEquals("Rollback deve restaurar bytes exatos do backup verificado", originalBytes, existingTarget.readBytes())
        assertEquals(originalSha, sha256Hex(existingTarget.readBytes()))
        val backupFile = File(requireNotNull(afterRollback.backupPath))
        assertTrue(backupFile.isFile)
        assertEquals(originalSha, sha256Hex(backupFile.readBytes()))

        // Agora desativa falha e testa confirmação bem-sucedida em um novo download
        failCommit = false
        val second = engine.enqueueDirectLink(
            rawUrl = "https://downloads.example.org/app_release.pkg?v=2",
            optionalTitle = "App Release v2",
            optionalHash = updatedSha,
        ) as EnqueueOutcome.Added
        engine.processSingleItem(second.item.id) { _, _ -> }
        assertEquals(TransferStatus.AWAITING_OVERWRITE, engine.snapshot().first { it.id == second.item.id }.status)

        assertTrue(engine.confirmOverwriteWithVerifiedBackup(second.item.id))
        val completed = engine.snapshot().first { it.id == second.item.id }
        assertEquals(TransferStatus.COMPLETED, completed.status)
        assertArrayEquals(updatedBytes, existingTarget.readBytes())
        assertEquals(originalSha, completed.backupSha256)

        // Testa também a opção Salvar separado (keepBoth)
        // Remove the completed queue record before reusing its digest and filename.
        engine.removeItem(second.item.id)
        assertArrayEquals(updatedBytes, existingTarget.readBytes())
        val third = engine.enqueueDirectLink(
            rawUrl = "https://downloads.example.org/app_release.pkg?v=3",
            optionalTitle = "App Release v3",
            optionalHash = updatedSha,
        ) as EnqueueOutcome.Added
        engine.processSingleItem(third.item.id) { _, _ -> }
        assertTrue(engine.keepBothWithoutOverwrite(third.item.id))
        val keptBoth = engine.snapshot().first { it.id == third.item.id }
        assertEquals(TransferStatus.COMPLETED, keptBoth.status)
        assertEquals("app_release (2).pkg", keptBoth.targetFileName)
        assertTrue(File(requireNotNull(keptBoth.savedPath)).isFile)
    }

    // ------------------------------------------------------------------
    // 7. Auditorias de i18n, Marcas Registradas, ICU Regex e Isolamento FilteringApiClassLoader
    // ------------------------------------------------------------------

    @Test
    fun i18nParityBrandSafetyIcuRegexAndClassLoaderIsolationAudit() {
        val forbiddenTrademarkRegex = Regex(
            "(?<![A-Za-z0-9])(sony|playstation|ps[1-5x]|psn|psp|psvita|vita|dualshock|sixaxis)(?![A-Za-z0-9])",
            RegexOption.IGNORE_CASE,
        )
        val forbiddenWordRegex = Regex("embutid[oa]s?|incrustad[oa]s?|embebid[oa]s?", RegexOption.IGNORE_CASE)

        val pt = loadBundle("pt-BR")
        val en = loadBundle("en-US")
        val es = loadBundle("es")
        assertEquals(pt.keys, en.keys)
        assertEquals(pt.keys, es.keys)
        assertTrue("Bundle deve conter pelo menos 170 chaves", pt.size >= 170)

        for ((tag, map) in listOf("pt-BR" to pt, "en-US" to en, "es" to es)) {
            for ((key, text) in map) {
                assertTrue("$tag:$key vazio", text.isNotBlank())
                assertFalse("Marca proibida em $tag:$key -> $text", forbiddenTrademarkRegex.containsMatchIn(text))
                assertFalse("Termo proibido em $tag:$key -> $text", forbiddenWordRegex.containsMatchIn(text))
            }
        }

        // Auditoria de todos os fontes Kotlin do módulo
        val mainSrcDir = locateMainKotlinDir()
        val ktFiles = mainSrcDir.walkTopDown().filter { it.isFile && it.extension == "kt" }.toList()
        assertEquals(6, ktFiles.size)

        val forbiddenImportRegex = Regex(
            "^\\s*import\\s+(android|androidx|java\\.awt|dev\\.celldroid\\.kit)\\.",
            RegexOption.MULTILINE,
        )
        for (file in ktFiles) {
            val source = file.readText(StandardCharsets.UTF_8)
            assertFalse("Import proibido em ${file.name}", forbiddenImportRegex.containsMatchIn(source))
            source.lineSequence().forEachIndexed { idx, line ->
                val trimmed = line.trimStart()
                if (!trimmed.startsWith("//") && !trimmed.startsWith("*")) {
                    assertFalse("Marca proibida em ${file.name}:${idx + 1}: $line", forbiddenTrademarkRegex.containsMatchIn(line))
                }
                assertFalse("Termo proibido em ${file.name}:${idx + 1}: $line", forbiddenWordRegex.containsMatchIn(line))
            }
        }

        // Linter ICU sobre todas as regexes registradas
        assertTrue(DownloadsRegexCatalog.allPatterns.isNotEmpty())
        for (rx in DownloadsRegexCatalog.allPatterns) {
            val issues = lintIcuPattern(rx.pattern)
            assertTrue("Regex incompatível com Android ICU (${rx.pattern}): $issues", issues.isEmpty())
        }

        // Isolamento de ClassLoader idêntico ao FilteringApiClassLoader do host
        val hostLoader = javaClass.classLoader!!
        val strictParent = StrictModuleApiClassLoader(hostLoader)
        val moduleClassesDir = locateCompiledMainClassesDir()
        if (moduleClassesDir != null) {
            val classNames = moduleClassesDir.walkTopDown()
                .filter { it.isFile && it.extension == "class" }
                .map {
                    it.relativeTo(moduleClassesDir).invariantSeparatorsPath
                        .removeSuffix(".class")
                        .replace('/', '.')
                }
                .toSet()
            assertTrue(classNames.isNotEmpty())
            val isolatedLoader = IsolatedBytesClassLoader(strictParent, moduleClassesDir, classNames)
            for (clsName in classNames) {
                val loaded = Class.forName(clsName, true, isolatedLoader)
                assertEquals(isolatedLoader, loaded.classLoader)
            }
            val entryCls = isolatedLoader.loadClass(DownloadsUpdatesCdkModule::class.java.name)
            assertNotSame(DownloadsUpdatesCdkModule::class.java, entryCls)
            val instance = entryCls.getDeclaredConstructor().newInstance() as CellModule
            assertEquals("downloads-updates", instance.id)
            assertEquals(2, instance.apiVersion)
        }
    }

    @Test
    fun loadsAndRunsOnLegacyApiV2HostWithoutOptionalInterfaces() {
        val moduleClassesDir = locateCompiledMainClassesDir()
        assumeTrue(moduleClassesDir != null)
        val classNames = moduleClassesDir!!.walkTopDown()
            .filter { it.isFile && it.extension == "class" }
            .map {
                it.relativeTo(moduleClassesDir).invariantSeparatorsPath
                    .removeSuffix(".class")
                    .replace('/', '.')
            }
            .toSet()
        val blockedOptional = setOf(
            "dev.celldroid.api.ModuleMultiDocumentPicker",
            "dev.celldroid.api.ModuleSqlDatabaseService",
            "dev.celldroid.api.ModuleSqlDatabase",
        )
        val legacyParent = StrictModuleApiClassLoader(javaClass.classLoader!!, blockedNames = blockedOptional)
        val legacyLoader = IsolatedBytesClassLoader(legacyParent, moduleClassesDir, classNames)
        val entryCls = legacyLoader.loadClass(DownloadsUpdatesCdkModule::class.java.name)
        val module = entryCls.getDeclaredConstructor().newInstance() as CellModule
        val outDir = tmp.newFolder("legacy_api_v2_out")
        val legacyHost = FakeModuleServicesV2(outDir)
        val controller = module.createScreen(legacyHost)
        try {
            assertTrue(controller is PagedModuleController)
            val paged = controller as PagedModuleController
            assertEquals(listOf("Downloads", "Atualizações de jogos"), paged.pageTitles)
            assertTrue(controller.state.value.nodes.isNotEmpty())
        } finally {
            controller.onDispose()
        }
    }

    // ------------------------------------------------------------------
    // 8. Verificação Criptográfica Ed25519 do Pacote .cdk
    // ------------------------------------------------------------------

    @Test
    fun inMemoryAndPackagedCdkArchiveVerification() {
        val kp = KeyPairGenerator.getInstance("Ed25519").apply {
            initialize(NamedParameterSpec.ED25519)
        }.generateKeyPair()
        val spki = kp.public.encoded
        val pub32 = spki.copyOfRange(spki.size - 32, spki.size)
        val trusted = listOf(CdkTrustedKey.fromPublicKey(pub32))

        val ptBytes = javaClass.getResourceAsStream("/i18n/pt-BR.json")!!.use { it.readBytes() }
        val enBytes = javaClass.getResourceAsStream("/i18n/en-US.json")!!.use { it.readBytes() }
        val esBytes = javaClass.getResourceAsStream("/i18n/es.json")!!.use { it.readBytes() }
        val syntheticDex = byteArrayOf(0x64, 0x65, 0x78, 0x0A, 0x30, 0x33, 0x35, 0x00) + ByteArray(128) { it.toByte() }

        val files = linkedMapOf(
            CLASSES_DEX_ENTRY to syntheticDex,
            I18N_PT_BR_ENTRY to ptBytes,
            I18N_EN_US_ENTRY to enBytes,
            "i18n/es.json" to esBytes,
        )
        val manifest = ModuleManifest(
            id = "downloads-updates",
            version = "1.0.0",
            versionCode = 1,
            minApiVersion = 2,
            maxApiVersion = 2,
            entryClass = DownloadsUpdatesCdkModule::class.java.name,
            displayNameKey = "module.name",
            descriptionKey = "module.description",
            iconName = "download",
            supportedExtensions = listOf("pkglist", "urls"),
            permissions = listOf("storage", "network"),
            files = files.mapValues { (_, data) -> CdkFileDigest(sha256Hex(data), data.size.toLong()) },
        )
        val json = Json { encodeDefaults = true }
        val manifestBytes = json.encodeToString(ModuleManifest.serializer(), manifest).toByteArray(StandardCharsets.UTF_8)
        val sigBytes = Signature.getInstance("Ed25519").run {
            initSign(kp.private)
            update(manifestBytes)
            encodeSignatureBlob(computeKeyId(pub32), sign())
        }

        val archive = tmp.newFile("downloads-updates-1.0.0.cdk")
        ZipOutputStream(FileOutputStream(archive), StandardCharsets.UTF_8).use { zip ->
            fun add(name: String, bytes: ByteArray) {
                zip.putNextEntry(ZipEntry(name))
                zip.write(bytes)
                zip.closeEntry()
            }
            add(MANIFEST_ENTRY, manifestBytes)
            add(SIG_ENTRY, sigBytes)
            files.forEach { (k, v) -> add(k, v) }
        }

        val verified = CdkArchiveVerifier.verifyCdkFile(
            cdkFile = archive,
            trustedKeys = trusted,
            hostApiVersion = 2,
            ed25519Verifier = Ed25519JvmVerifier,
        )
        assertEquals("downloads-updates", verified.manifest.id)
        assertEquals(2, verified.manifest.minApiVersion)
        assertEquals(2, verified.manifest.maxApiVersion)

        // Também valida o artefato real gerado por packageCdk quando presente
        val realArchive = File(System.getProperty("cdk.downloads.archive", ""))
        val realPubKey = File(System.getProperty("cdk.trusted.pubkey", ""))
        assumeTrue(realArchive.isFile && realPubKey.isFile)
        val rawPub = realPubKey.readBytes()
        val keyBytes = when (rawPub.size) {
            32, 44 -> rawPub
            else -> {
                val txt = rawPub.decodeToString().lines().filterNot { it.startsWith("-----") }.joinToString("").trim()
                if (txt.length == 64) ByteArray(32) { txt.substring(it * 2, it * 2 + 2).toInt(16).toByte() }
                else Base64.getDecoder().decode(txt)
            }
        }
        val realTrusted = CdkTrustedKey.fromPublicKey(keyBytes.copyOfRange(keyBytes.size - 32, keyBytes.size))
        val realVerified = CdkArchiveVerifier.verifyCdkFile(realArchive, listOf(realTrusted), hostApiVersion = 2)
        assertEquals("downloads-updates", realVerified.manifest.id)
        assertEquals(DownloadsUpdatesCdkModule::class.java.name, realVerified.manifest.entryClass)
    }

    // ------------------------------------------------------------------
    // Infraestrutura Auxiliar dos Testes
    // ------------------------------------------------------------------

    private suspend fun awaitTerminalOrOverwrite(controller: DownloadsUpdatesController, itemId: String) {
        withTimeout(10_000) {
            while (true) {
                val item = controller.queueEngine.snapshot().firstOrNull { it.id == itemId }
                if (item != null && (item.status.isTerminal || item.status == TransferStatus.AWAITING_OVERWRITE)) {
                    break
                }
                controller.state.first { true }
                kotlinx.coroutines.delay(25)
            }
        }
    }

    private fun collectAllActionIds(spec: ModuleScreenSpec): Set<String> {
        val ids = LinkedHashSet<String>()
        spec.primaryActions.forEach { ids += it.id }
        spec.banner?.action?.let { ids += it.id }
        fun visit(node: UiNode) {
            when (node) {
                is UiNode.ActionButtonRow -> node.actions.forEach { ids += it.id }
                is UiNode.ToggleRow -> if (node.actionId.isNotBlank()) ids += node.actionId
                is UiNode.TextFieldRow -> if (node.actionId.isNotBlank()) ids += node.actionId
                is UiNode.ChipSelectorRow -> if (node.actionId.isNotBlank()) ids += node.actionId
                is UiNode.EmptyState -> node.action?.let { ids += it.id }
                is UiNode.VirtualTreeViewerSlot -> if (node.actionId.isNotBlank()) ids += node.actionId
                is UiNode.ParamTableEditorSlot -> if (node.actionId.isNotBlank()) ids += node.actionId
                is UiNode.MediaCanvasCardSlot -> node.actions.forEach { ids += it.id }
                is UiNode.LiveConsoleSlot -> {
                    if (node.actionId.isNotBlank()) ids += node.actionId
                    node.actions.forEach { ids += it.id }
                }
                is UiNode.CardGroup -> node.children.forEach(::visit)
                else -> Unit
            }
        }
        spec.nodes.forEach(::visit)
        return ids
    }

    private fun loadBundle(tag: String): Map<String, String> {
        val raw = requireNotNull(javaClass.getResourceAsStream("/i18n/$tag.json")) { "Missing bundle $tag" }
            .use { it.readBytes().toString(StandardCharsets.UTF_8) }
        return Json.parseToJsonElement(raw).jsonObject.mapValues { it.value.jsonPrimitive.content }
    }

    private fun locateMainKotlinDir(): File {
        val cwd = File(System.getProperty("user.dir"))
        return listOf(
            File(cwd, "src/main/kotlin"),
            File(cwd, "cdk-downloads-updates/src/main/kotlin"),
        ).first { it.isDirectory }
    }

    private fun locateCompiledMainClassesDir(): File? {
        val cwd = File(System.getProperty("user.dir"))
        return listOf(
            File(cwd, "build/classes/kotlin/main"),
            File(cwd, "cdk-downloads-updates/build/classes/kotlin/main"),
        ).firstOrNull { it.isDirectory }
    }

    private fun lintIcuPattern(pattern: String): List<String> {
        val quantifier = Regex("\\{\\d+(,\\d*)?\\}")
        val problems = mutableListOf<String>()
        var i = 0
        var inClass = false
        while (i < pattern.length) {
            val c = pattern[i]
            when {
                c == '\\' -> {
                    if (pattern.startsWith("\\x{", i)) problems += "\\x{...} at $i"
                    i += 2
                    continue
                }
                inClass && c == ']' -> inClass = false
                !inClass && c == '[' -> {
                    inClass = true
                    if (pattern.getOrNull(i + 1) == '^') i++
                    if (pattern.getOrNull(i + 1) == ']') problems += "']' right after '[' at $i"
                }
                c == ']' -> problems += "unescaped ']' at $i"
                c == '{' -> {
                    val m = if (inClass || i == 0) null else quantifier.matchAt(pattern, i)
                    if (m == null) {
                        problems += "unescaped '{' at $i"
                    } else {
                        i += m.value.length
                        continue
                    }
                }
                c == '}' -> problems += "unescaped '}' at $i"
            }
            i++
        }
        return problems
    }

    private fun sha256Hex(data: ByteArray): String =
        MessageDigest.getInstance("SHA-256").digest(data).joinToString("") { "%02x".format(Locale.ROOT, it.toInt() and 0xFF) }

    private fun sha1Hex(data: ByteArray): String =
        MessageDigest.getInstance("SHA-1").digest(data).joinToString("") { "%02x".format(Locale.ROOT, it.toInt() and 0xFF) }

    /** Servidor HTTP/1.1 minimalista em loopback (`127.0.0.1`) para testes reais de socket com e sem suporte a Range. */
    private class LocalRangeHttpServer(
        private val payload: ByteArray,
        private val etag: String,
        private val supportRange: Boolean,
    ) : AutoCloseable {
        private val serverSocket = ServerSocket(0, 16, InetAddress.getByName("127.0.0.1"))
        private val executor = Executors.newCachedThreadPool()
        val receivedRanges = CopyOnWriteArrayList<String>()

        init {
            executor.execute {
                while (!serverSocket.isClosed) {
                    val client = runCatching { serverSocket.accept() }.getOrNull() ?: break
                    executor.execute { handleClient(client) }
                }
            }
        }

        fun url(path: String): String = "http://127.0.0.1:${serverSocket.localPort}$path"

        private fun handleClient(socket: java.net.Socket) {
            socket.use { sock ->
                val reader = BufferedReader(InputStreamReader(sock.getInputStream(), StandardCharsets.US_ASCII))
                val reqLine = reader.readLine() ?: return
                if (reqLine.isEmpty()) return
                var rangeHeader: String? = null
                while (true) {
                    val line = reader.readLine() ?: break
                    if (line.isEmpty()) break
                    if (line.startsWith("Range:", ignoreCase = true)) {
                        rangeHeader = line.substringAfter(':').trim()
                    }
                }
                if (rangeHeader != null) receivedRanges += rangeHeader

                val out = sock.getOutputStream()
                if (supportRange && rangeHeader != null && rangeHeader.startsWith("bytes=")) {
                    val spec = rangeHeader.removePrefix("bytes=")
                    val start = spec.substringBefore('-').toIntOrNull() ?: 0
                    val end = spec.substringAfter('-', "").takeIf { it.isNotEmpty() }?.toIntOrNull()
                        ?.coerceAtMost(payload.size - 1) ?: (payload.size - 1)
                    val sliceLen = (end - start + 1).coerceAtLeast(0)
                    val headers = buildString {
                        append("HTTP/1.1 206 Partial Content\r\n")
                        append("Accept-Ranges: bytes\r\n")
                        append("ETag: $etag\r\n")
                        append("Content-Range: bytes $start-$end/${payload.size}\r\n")
                        append("Content-Length: $sliceLen\r\n")
                        append("Connection: close\r\n\r\n")
                    }
                    out.write(headers.toByteArray(StandardCharsets.US_ASCII))
                    if (sliceLen > 0) out.write(payload, start, sliceLen)
                } else {
                    val headers = buildString {
                        append("HTTP/1.1 200 OK\r\n")
                        append("Accept-Ranges: ${if (supportRange) "bytes" else "none"}\r\n")
                        append("ETag: $etag\r\n")
                        append("Content-Length: ${payload.size}\r\n")
                        append("Connection: close\r\n\r\n")
                    }
                    out.write(headers.toByteArray(StandardCharsets.US_ASCII))
                    out.write(payload)
                }
                out.flush()
            }
        }

        override fun close() {
            runCatching { serverSocket.close() }
            executor.shutdownNow()
        }
    }

    /** Réplica estrita das regras de `FilteringApiClassLoader` para validar isolamento em tempo de carga. */
    private class StrictModuleApiClassLoader(
        private val host: ClassLoader,
        private val blockedNames: Set<String> = emptySet(),
    ) : ClassLoader(null) {
        override fun loadClass(name: String, resolve: Boolean): Class<*> {
            if (name in blockedNames) {
                throw ClassNotFoundException("Blocked optional interface (legacy API v2 host): $name")
            }
            if (name !in ALLOWED_CORE_READERS && ALLOWED_PREFIXES.none { name.startsWith(it) }) {
                throw ClassNotFoundException("Blocked by strict module classloader: $name")
            }
            return host.loadClass(name)
        }

        override fun getResource(name: String): URL? = null
        override fun getResources(name: String): Enumeration<URL> = Collections.emptyEnumeration()

        companion object {
            private val ALLOWED_PREFIXES = listOf(
                "java.",
                "javax.",
                "kotlin.",
                "kotlinx.coroutines.",
                "kotlinx.serialization.",
                "org.w3c.dom.",
                "org.xml.sax.",
                "dev.celldroid.api.",
            )
            private val ALLOWED_CORE_READERS = setOf(
                "dev.celldroid.core.updates.TitleUpdateChecker",
                "dev.celldroid.core.updates.TitleUpdateLookupResult",
                "dev.celldroid.core.updates.TitleUpdateLookupResult\$Available",
                "dev.celldroid.core.updates.TitleUpdateLookupResult\$UpToDateOrNotFound",
                "dev.celldroid.core.updates.TitleUpdateLookupResult\$Failure",
                "dev.celldroid.core.updates.TitleUpdateManifest",
                "dev.celldroid.core.updates.TitleUpdatePackage",
                "dev.celldroid.core.updates.UpdateVerifyResult",
                "dev.celldroid.core.sfo.SfoParser",
                "dev.celldroid.core.sfo.SfoDocument",
                "dev.celldroid.core.sfo.SfoEntry",
                "dev.celldroid.core.sfo.SfoFormat",
                "dev.celldroid.core.sfo.SfoFormatException",
            )
        }
    }

    private class IsolatedBytesClassLoader(
        parent: ClassLoader,
        private val classesRoot: File,
        private val allowedModuleClasses: Set<String>,
    ) : ClassLoader(parent) {
        override fun findClass(name: String): Class<*> {
            if (name !in allowedModuleClasses) throw ClassNotFoundException(name)
            val classFile = File(classesRoot, name.replace('.', '/') + ".class")
            if (!classFile.isFile) throw ClassNotFoundException(name)
            val bytes = classFile.readBytes()
            return defineClass(name, bytes, 0, bytes.size)
        }
    }

    private class FakeModuleServicesV2(
        private val outDir: File,
    ) : ModuleServicesV2 {
        val localeFlow = MutableStateFlow("pt-BR")
        val openedPackages = mutableListOf<String>()
        val safTreeFiles = mutableMapOf<String, LinkedHashMap<String, ByteArray>>()
        var nextPickedFileUri: String? = null
        var nextPickedDirectoryUri: String? = null
        private val prefs = mutableMapOf<String, String>()
        private val boolPrefs = mutableMapOf<String, Boolean>()

        private val bundles: Map<String, Map<String, String>> by lazy {
            listOf("pt-BR", "en-US", "es").associateWith { tag ->
                val raw = FakeModuleServicesV2::class.java.getResourceAsStream("/i18n/$tag.json")!!
                    .use { it.readBytes().toString(StandardCharsets.UTF_8) }
                Json.parseToJsonElement(raw).jsonObject.mapValues { it.value.jsonPrimitive.content }
            }
        }

        override val localeTag: StateFlow<String> get() = localeFlow

        override val strings: HostStringProvider = object : HostStringProvider {
            override fun get(key: String, vararg args: Any): String {
                val bundle = bundles[localeFlow.value] ?: bundles.getValue("pt-BR")
                return bundle[key] ?: key
            }

            override fun has(key: String): Boolean {
                val bundle = bundles[localeFlow.value] ?: bundles.getValue("pt-BR")
                return key in bundle
            }
        }

        override val crypto: HostCryptoService = object : HostCryptoService {
            override val isNativeActive: Boolean = false
            override fun sha1(data: ByteArray): ByteArray = MessageDigest.getInstance("SHA-1").digest(data)
            override fun sha256(data: ByteArray): ByteArray = MessageDigest.getInstance("SHA-256").digest(data)
            override fun aes128Cmac(key16: ByteArray, data: ByteArray): ByteArray = ByteArray(16)
            override fun ed25519Verify(publicKey32: ByteArray, message: ByteArray, signature64: ByteArray): Boolean =
                Ed25519JvmVerifier.verify(publicKey32, message, signature64)
        }

        override val storage: HostStorageService = object : HostStorageService {
            override val defaultOutputDir: String get() = outDir.absolutePath
            override fun resolveDisplayName(uriOrPath: String): String = uriOrPath.substringAfterLast('/')
            override fun readBytes(uriOrPath: String, maxBytes: Int): ByteArray = File(uriOrPath).readBytes().take(maxBytes).toByteArray()
            override fun readText(uriOrPath: String, maxBytes: Int): String = File(uriOrPath).readText()
            override fun isWritableDir(path: String): Boolean = File(path).canWrite()
        }

        override val tasks: HostTaskService = object : HostTaskService {
            override val activeTaskSummary: StateFlow<String?> = MutableStateFlow(null)
            override suspend fun <T> runProgressTask(
                title: String,
                detail: String,
                block: suspend (onProgress: (Float?, String) -> Unit) -> T,
            ): T = block { _, _ -> }
        }

        override val media: HostMediaService = object : HostMediaService {
            override fun inspectPngDimensions(bytes: ByteArray): Pair<Int, Int>? = 1 to 1
            override fun encodeBase64(bytes: ByteArray): String = Base64.getEncoder().encodeToString(bytes)
            override fun decodeBase64(encoded: String): ByteArray = Base64.getDecoder().decode(encoded)
        }

        override val network: HostNetworkService = object : HostNetworkService {
            override suspend fun httpGet(url: String, headers: Map<String, String>, maxBytes: Int): Pair<Int, ByteArray> =
                200 to ByteArray(0)

            override fun localLanAddresses(): List<String> = listOf("127.0.0.1")
        }

        override val preferences: HostPreferencesService = object : HostPreferencesService {
            override fun getString(key: String, defaultValue: String): String = prefs[key] ?: defaultValue
            override fun putString(key: String, value: String) {
                prefs[key] = value
            }

            override fun getBoolean(key: String, defaultValue: Boolean): Boolean = boolPrefs[key] ?: defaultValue
            override fun putBoolean(key: String, value: Boolean) {
                boolPrefs[key] = value
            }
        }

        override val documents: ModuleDocuments = object : ModuleDocuments {
            override suspend fun pick(directory: Boolean): String? =
                if (directory) nextPickedDirectoryUri else nextPickedFileUri

            override fun list(uri: String): List<ModuleDocument> =
                safTreeFiles[uri].orEmpty().map { (name, bytes) ->
                    ModuleDocument("$uri/$name", name, directory = false, size = bytes.size.toLong())
                }

            override fun open(uri: String): InputStream {
                val tree = uri.substringBeforeLast('/')
                val name = uri.substringAfterLast('/')
                val bytes = safTreeFiles[tree]?.get(name) ?: throw IOException("Missing SAF doc: $uri")
                return ByteArrayInputStream(bytes)
            }

            override fun create(parent: String, name: String, directory: Boolean): String {
                val folder = safTreeFiles.getOrPut(parent) { LinkedHashMap() }
                require(name !in folder) { "Document already exists: $name" }
                folder[name] = ByteArray(0)
                return "$parent/$name"
            }

            override fun writeNew(uri: String): OutputStream {
                val parent = uri.substringBeforeLast('/')
                val name = uri.substringAfterLast('/')
                return object : ByteArrayOutputStream() {
                    override fun close() {
                        super.close()
                        safTreeFiles.getOrPut(parent) { LinkedHashMap() }[name] = toByteArray()
                    }
                }
            }

            override fun rename(uri: String, name: String): String = error("unused")
            override fun delete(uri: String): Boolean = false
            override fun importFile(uri: String): File = error("unused")
        }

        override fun resizePng(bytes: ByteArray, width: Int, height: Int, crop: Boolean): ByteArray = bytes

        override fun openPackage(path: String) {
            openedPackages += path
        }

        override suspend fun <T> streamHttp(
            url: String,
            headers: Map<String, String>,
            consume: suspend (status: Int, headers: Map<String, String>, body: InputStream) -> T,
        ): T {
            val conn = URL(url).openConnection() as HttpURLConnection
            try {
                conn.instanceFollowRedirects = false
                conn.connectTimeout = 5_000
                conn.readTimeout = 5_000
                headers.forEach { (k, v) -> conn.setRequestProperty(k, v) }
                val code = conn.responseCode
                val lowerHeaders = conn.headerFields.entries.mapNotNull { (k, vals) ->
                    k?.lowercase(Locale.ROOT)?.let { it to vals.joinToString(", ") }
                }.toMap()
                val stream = (if (code >= 400) conn.errorStream else conn.inputStream) ?: ByteArrayInputStream(ByteArray(0))
                return stream.use { consume(code, lowerHeaders, it) }
            } finally {
                conn.disconnect()
            }
        }
    }
}

private fun HttpStreamClient(
    respond: suspend (String, Map<String, String>, Boolean, suspend (Int, Map<String, String>, InputStream) -> Any?) -> Any?,
): HttpStreamClient = object : HttpStreamClient {
    @Suppress("UNCHECKED_CAST")
    override suspend fun <T> stream(
        url: String, headers: Map<String, String>, allowHttpsPromotion: Boolean,
        consume: suspend (Int, Map<String, String>, InputStream) -> T,
    ): T = respond(url, headers, allowHttpsPromotion, consume) as T
}

package dev.celldroid.kit.backend

import android.content.ContextWrapper
import dev.celldroid.kit.data.HomebrewProjectRequest
import dev.celldroid.kit.data.InMemoryPkgPreferencesStore
import dev.celldroid.kit.data.PkgCryptoProvider
import dev.celldroid.kit.data.PkgPackRequest
import dev.celldroid.kit.data.RealPkgWorkspaceRepository
import dev.celldroid.kit.data.UsbPrepItem
import dev.celldroid.kit.model.ContentIdValidator
import dev.celldroid.kit.model.PkgIntegrityState
import dev.celldroid.kit.model.PkgOutputMode
import dev.celldroid.kit.model.PkgPackProfile
import dev.celldroid.kit.model.PkgTaskState
import dev.celldroid.kit.service.PkgTaskCoordinator
import dev.celldroid.kit.storage.StorageAccessManager
import dev.celldroid.core.catalog.CatalogTabTarget
import dev.celldroid.core.crypto.FileHashCalculator
import dev.celldroid.core.io.FileByteSource
import dev.celldroid.core.io.MultiPartPkgSource
import dev.celldroid.core.project.FolderProfile
import dev.celldroid.core.project.RepackManifest
import dev.celldroid.core.self.BinaryKind
import dev.celldroid.core.self.FselfBuilder
import dev.celldroid.core.self.SelfBuildOptions
import dev.celldroid.core.service.AuditSeverity
import dev.celldroid.core.service.CheckStatus
import dev.celldroid.core.service.LibraryItemKind
import dev.celldroid.core.service.PkgDiff
import dev.celldroid.core.service.PkgOperationKind
import dev.celldroid.core.service.PkgVirtualEntry
import dev.celldroid.core.service.PkgPerformanceGovernor
import dev.celldroid.core.sfo.SfoCatalog
import dev.celldroid.core.sfo.SfoDocument
import dev.celldroid.core.sfo.SfoEntry
import dev.celldroid.core.sfo.SfoParser
import dev.celldroid.core.sfo.SfoPresetKind
import dev.celldroid.core.sfo.SfoTemplateFactory
import dev.celldroid.core.sfo.SfoWriter
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.After
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.io.RandomAccessFile
import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.InetAddress
import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlin.random.Random

class RealPkgWorkspaceRepositoryTest {
    @get:Rule
    val tmp = TemporaryFolder()

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    private lateinit var store: InMemoryPkgPreferencesStore
    private lateinit var repo: RealPkgWorkspaceRepository

    private val contentId = "UP0001-PKGS00001_00-0000000000000001"
    private val icon = byteArrayOf(0x89.toByte(), 0x50, 0x4E, 0x47, 0x0D, 0x0A, 0x1A, 0x0A) + Random(1).nextBytes(500)
    private val eboot = Random(2).nextBytes(70_000)
    private val data = Random(3).nextBytes(33_333)

    @Before
    fun setUp() {
        store = InMemoryPkgPreferencesStore()
        val coordinator = PkgTaskCoordinator(scope, store)
        repo = RealPkgWorkspaceRepository(
            preferencesStore = store,
            storageAccessManager = StorageAccessManager(ContextWrapper(null)),
            cryptoProvider = PkgCryptoProvider(),
            taskCoordinator = coordinator,
        )
    }

    @After
    fun tearDown() {
        scope.cancel()
    }

    private fun sfoDoc(): SfoDocument = SfoDocument(
        listOf(
            SfoEntry.string("TITLE", "Aplicativo de Teste", 128),
            SfoEntry.string("TITLE_ID", "PKGS00001", 16),
            SfoEntry.string("CATEGORY", "HG", 4),
            SfoEntry.string("APP_VER", "01.00", 8),
            SfoEntry.string("CONTENT_ID", contentId, 48),
            SfoEntry.int32("PARENTAL_LEVEL", 1),
        ),
    )

    private fun standardFolder(): File {
        val dir = tmp.newFolder("origem_padrao")
        File(dir, "PARAM.SFO").writeBytes(SfoWriter.write(sfoDoc()))
        File(dir, "ICON0.PNG").writeBytes(icon)
        File(dir, "USRDIR").mkdirs()
        File(dir, "USRDIR/EBOOT.BIN").writeBytes(eboot)
        File(dir, "USRDIR/dados").mkdirs()
        File(dir, "USRDIR/dados/arquivo.dat").writeBytes(data)
        return dir
    }

    private fun customFolder(): File {
        val dir = tmp.newFolder("origem_custom")
        val target = File(dir, "dev_hdd0/tmp/pkgstudio")
        target.mkdirs()
        File(target, "leia-me.txt").writeText("Instalação em caminho customizado")
        File(target, "bin.dat").writeBytes(data)
        return dir
    }

    @Test
    fun loadFolderDraftStandardAndCustom() = runBlocking {
        val std = repo.loadFolderDraft(standardFolder())
        assertTrue(std.validation.errors.toString(), std.isValid)
        assertEquals(FolderProfile.STANDARD, std.folderProfile)
        assertEquals(PkgPackProfile.STANDARD_APP, std.packProfile)
        assertEquals(contentId, std.suggestedContentId)
        assertEquals("Aplicativo de Teste", std.title)
        assertEquals("PKGS00001", std.titleId)
        assertEquals("01.00", std.appVersion)
        assertTrue(std.categoryLabel.contains("Console"))
        assertTrue(std.hasIcon0)
        assertEquals(PkgOutputMode.DEBUG_STANDARD, std.suggestedOutputMode)
        assertEquals(4, std.fileCount)
        assertEquals(std, repo.folderDraft.value)

        val custom = repo.loadFolderDraft(customFolder())
        assertTrue(custom.validation.errors.toString(), custom.isValid)
        assertEquals(FolderProfile.CUSTOM_PATH, custom.folderProfile)
        assertEquals(PkgPackProfile.CUSTOM_HDD_PATH, custom.packProfile)
        assertEquals(ContentIdValidator.CUSTOM_PATH_DEFAULT_CONTENT_ID, custom.suggestedContentId)
        assertEquals("Caminho Customizado (HD interno)", custom.categoryLabel)

        val invalid = repo.loadFolderDraft(tmp.newFolder("vazia"))
        assertFalse(invalid.isValid)
    }

    @Test
    fun draftPredictsExactSizeAndFat32PartsWithoutAllocatingThePayload() = runBlocking {
        val folder = standardFolder()
        val draft = repo.loadFolderDraft(folder)
        val output = File(tmp.root, "previa.pkg")
        assertNull(repo.activeExecutionProfile.value)
        assertEquals(PkgOperationKind.PACK, draft.executionProfile?.operation)
        repo.packFolder(folder, output, PkgPackRequest(contentId = contentId))
        assertEquals(output.length(), draft.plan!!.estimatedTotalSize)
        assertTrue(output.length() > draft.totalBytes)
        RandomAccessFile(File(folder, "grande.dat"), "rw").use { it.setLength(8L shl 30) }
        val large = repo.loadFolderDraft(folder)
        assertTrue(large.plan!!.exceedsFat32Limit)
        assertEquals(3, large.plan.recommendedFat32Parts)
        val preview = repo.previewPack(large, large.packProfile, PkgOutputMode.FINALIZED_HAN, tmp.root.path, true)
        assertEquals(true, preview.second?.finalized)
        assertEquals(large.plan.estimatedTotalSize, preview.first?.estimatedTotalSize)
    }

    @Test
    fun patchAndComparePreserveSourceAndEditSfoInMemory() = runBlocking {
        val original = File(tmp.root, "original.pkg")
        repo.packFolder(standardFolder(), original, PkgPackRequest(contentId))
        val before = original.readBytes()
        val inspection = repo.inspectPackage(original)
        repo.editInspectedSfo(inspection)
        val editor = repo.sfoEditor.value!!
        assertEquals(original, editor.packageSource)
        val edited = editor.document.withString("TITLE", "Novo título")
        val local = tmp.newFile("conteudo.dat").apply { writeText("nova imagem") }
        val entries = listOf(
            PkgVirtualEntry.FromBytes(editor.file.name, SfoWriter.write(edited)),
            PkgVirtualEntry.FromFile("ICON0.PNG", local),
            PkgVirtualEntry.FromFile("EXTRA/novo.dat", local),
        )
        val out = File(tmp.root, "alterado.pkg")
        repo.patchPackage(original, out, entries, setOf("USRDIR/dados"))
        assertEquals(PkgOperationKind.PATCH, repo.activeExecutionProfile.value?.operation)
        assertTrue(repo.verifyPackage(out).isValid)
        assertEquals("Novo título", repo.inspectPackage(out).sfo?.title)
        val diff = repo.comparePackages(original, out)
        assertEquals("Novo título", diff.sfoChanges.modified.single { it.field == "TITLE" }.after)
        assertTrue("EXTRA/novo.dat" in diff.itemChanges.added)
        assertTrue("USRDIR/dados/arquivo.dat" in diff.itemChanges.removed)
        assertTrue(diff.itemChanges.sizeChanged.any { it.path == "ICON0.PNG" })
        assertTrue(runCatching { repo.patchPackage(original, original, entries) }.isFailure)
        assertTrue(runCatching { repo.patchPackage(original, out, entries) }.isFailure)
        assertArrayEquals(before, original.readBytes())
        assertFalse(repo.comparePackages(original, original).hasDifferences)
        repo.clearPackageEditor()
        assertNull(repo.sfoEditor.value)
    }

    @Test
    fun batchAggregatesMixedResultsAndConvertsBothModes() = runBlocking {
        val root = tmp.newFolder("originais")
        val first = File(root, "a.pkg")
        repo.packFolder(standardFolder(), first, PkgPackRequest(contentId))
        val bad = File(root, "b.PKG").apply { writeText("inválido") }
        first.copyTo(File(root, "c.Pkg"))
        File(root, "outro.txt").writeText("ignorar")
        val checked = repo.batchVerifyFolder(root)
        assertEquals(2, checked.successCount)
        assertEquals(1, checked.failureCount)
        val history = store.taskHistory.value.first()
        assertEquals(2 * first.length() + bad.length(), history.totalBytes)
        val expectedSummary = when (java.util.Locale.getDefault().language) {
            "pt" -> "2 com sucesso · 1 com falha"
            "es" -> "2 correctos · 1 con error"
            else -> "2 succeeded · 1 failed"
        }
        assertEquals(expectedSummary, history.detail)
        val out = File(tmp.root, "convertidos")
        val result = repo.batchResignFolder(root, out, PkgOutputMode.FINALIZED_HAN)
        assertEquals(2, result.successCount)
        assertEquals(1, result.failureCount)
        assertTrue(repo.batchVerifyFolder(out).allSucceeded)
        val diff = repo.comparePackages(first, File(out, first.name))
        assertTrue(diff.headerChanges.any { it.field == PkgDiff.FIELD_MODE })
        val restored = File(tmp.root, "restaurados")
        assertTrue(repo.batchResignFolder(out, restored, PkgOutputMode.DEBUG_STANDARD).allSucceeded)
        assertEquals(PkgOutputMode.DEBUG_STANDARD, repo.inspectPackage(File(restored, first.name)).summary.outputMode)
        val converted = File(out, first.name)
        val previous = converted.readBytes()
        assertTrue(runCatching { repo.batchResignFolder(root, out, PkgOutputMode.DEBUG_STANDARD) }.isFailure)
        assertArrayEquals(previous, converted.readBytes())
        assertTrue(runCatching { repo.batchResignFolder(root, root, PkgOutputMode.FINALIZED_HAN) }.isFailure)
        assertTrue(runCatching { repo.batchVerifyFolder(tmp.newFolder("vazio")) }.isFailure)
    }

    @Test
    fun learnedSamplesPersistAfterPackAndResetAcrossRepositoryInstances() = runBlocking {
        val folder = standardFolder()
        File(folder, "grande.bin").writeBytes(ByteArray(6 shl 20))
        repo.packFolder(folder, File(tmp.root, "aprendizado.pkg"), PkgPackRequest(contentId))
        val json = requireNotNull(store.readTelemetryJson())
        val restored = PkgPerformanceGovernor().apply { importTelemetryJson(json) }
        assertTrue(restored.telemetrySamples > 0L)
        val next = RealPkgWorkspaceRepository(
            store, StorageAccessManager(ContextWrapper(null)), PkgCryptoProvider(), PkgTaskCoordinator(scope, store),
        )
        next.loadTelemetry()
        assertEquals(restored.telemetrySamples, next.telemetrySamples.value)
        next.resetTelemetry()
        assertEquals(0L, next.telemetrySamples.value)
        assertNull(store.readTelemetryJson())
    }

    @Test
    fun packDebugInspectVerifyAndUnpackFullAndSelective() = runBlocking {
        val src = standardFolder()
        val out = File(tmp.root, "saida/debug.pkg")
        val result = repo.packFolder(src, out, PkgPackRequest(contentId = contentId, outputMode = PkgOutputMode.DEBUG_STANDARD))
        assertEquals(listOf(out), result.outputFiles)
        assertNotNull(result.executionProfile)
        assertNotNull(repo.activeExecutionProfile.value)
        assertTrue(repo.hardwareSummary(isDebugBuild = false).contains("núcleos"))
        assertTrue(out.isFile)
        assertEquals(result.totalSize, out.length())

        val state = repo.inspectPackage(out)
        val s = state.summary
        assertEquals(contentId, s.contentId)
        assertEquals("Aplicativo de Teste", s.title)
        assertEquals("PKGS00001", s.titleId)
        assertEquals("01.00", s.appVersion)
        assertEquals(PkgOutputMode.DEBUG_STANDARD, s.outputMode)
        assertEquals(PkgPackProfile.STANDARD_APP, s.packProfile)
        assertFalse(s.isMultiPartFat32)
        assertTrue(s.categoryLabel.contains("Console"))
        assertTrue(s.entries.any { it.path == "USRDIR/EBOOT.BIN" && it.sizeBytes == eboot.size.toLong() })
        assertArrayEquals(icon, state.icon0Bytes)
        assertNull(state.pic1Bytes)
        assertEquals("PKGS00001", state.sfo?.titleId)
        assertEquals(state, repo.inspection.value)
        assertEquals(out.absolutePath, store.recentPackagePaths.value.first())

        val report = repo.verifyPackage(out, verifyHanSignature = false)
        assertTrue(report.checks.toString(), report.isValid)
        assertEquals(PkgIntegrityState.VALID, repo.integrityStates.value[out.absolutePath])

        val full = File(tmp.root, "extraido_total")
        val unpack = repo.unpackPackage(out, full)
        assertArrayEquals(eboot, File(full, "USRDIR/EBOOT.BIN").readBytes())
        assertArrayEquals(data, File(full, "USRDIR/dados/arquivo.dat").readBytes())
        assertArrayEquals(icon, File(full, "ICON0.PNG").readBytes())
        assertNotNull(unpack.manifestFile)
        val manifest = RepackManifest.readFrom(full)
        assertEquals(contentId, manifest?.contentId)
        assertEquals(false, manifest?.isFinalized)

        val partial = File(tmp.root, "extraido_parcial")
        repo.unpackPackage(out, partial, setOf("USRDIR/dados"))
        assertTrue(File(partial, "USRDIR/dados/arquivo.dat").isFile)
        assertFalse(File(partial, "USRDIR/EBOOT.BIN").exists())
        assertFalse(File(partial, "PARAM.SFO").exists())

        // Reempacotamento fiel a partir da pasta extraída (usa .pkgstudio.json)
        val draft = repo.loadFolderDraft(full)
        assertNotNull(draft.manifest)
        assertEquals(contentId, draft.suggestedContentId)
        val repacked = File(tmp.root, "saida/repack.pkg")
        repo.packFolder(full, repacked)
        assertTrue(repo.verifyPackage(repacked, false).isValid)

        val history = store.taskHistory.value
        assertTrue(history.size >= 6)
        assertTrue(history.all { it.state == PkgTaskState.COMPLETED })
    }

    @Test
    fun packFinalizedHanAndSplitFat32() = runBlocking {
        val src = standardFolder()
        val han = File(tmp.root, "saida/finalizado.pkg")
        repo.packFolder(src, han, PkgPackRequest(contentId = contentId, outputMode = PkgOutputMode.FINALIZED_HAN))
        val hanState = repo.inspectPackage(han)
        assertEquals(PkgOutputMode.FINALIZED_HAN, hanState.summary.outputMode)
        assertArrayEquals(icon, hanState.icon0Bytes)
        val hanReport = repo.verifyPackage(han, verifyHanSignature = true)
        assertTrue(hanReport.checks.toString(), hanReport.isValid)
        assertEquals(true, hanReport.hanSignatureValid)

        val splitBase = File(tmp.root, "saida/dividido.pkg")
        val split = repo.packFolder(
            src,
            splitBase,
            PkgPackRequest(contentId = contentId, outputMode = PkgOutputMode.DEBUG_STANDARD, splitFat32 = true, maxPartBytes = 32 * 1024),
        )
        assertTrue(split.outputFiles.size >= 3)
        assertTrue(split.outputFiles.first().name.endsWith(".pkg.66600"))
        assertTrue(split.outputFiles.all { StorageAccessManager.isSplitPartName(it.name) })
        val splitState = repo.inspectPackage(split.outputFiles.first())
        assertTrue(splitState.summary.isMultiPartFat32)
        assertEquals(split.outputFiles.size, splitState.summary.fat32PartsCount)
        assertTrue(repo.verifyPackage(split.outputFiles.first(), false).isValid)

        val out = File(tmp.root, "extraido_dividido")
        repo.unpackPackage(split.outputFiles.first(), out)
        assertArrayEquals(eboot, File(out, "USRDIR/EBOOT.BIN").readBytes())
    }

    @Test
    fun packCustomPathPackage() = runBlocking {
        val src = customFolder()
        val out = File(tmp.root, "saida/custom.pkg")
        repo.packFolder(src, out, PkgPackRequest(contentId = ContentIdValidator.CUSTOM_PATH_DEFAULT_CONTENT_ID))
        val state = repo.inspectPackage(out)
        assertEquals(PkgPackProfile.CUSTOM_HDD_PATH, state.summary.packProfile)
        assertNull(state.sfo)
        assertTrue(repo.verifyPackage(out, false).isValid)
        val ext = File(tmp.root, "extraido_custom")
        repo.unpackPackage(out, ext)
        assertArrayEquals(data, File(ext, "dev_hdd0/tmp/pkgstudio/bin.dat").readBytes())
        assertEquals(true, RepackManifest.readFrom(ext)?.isCustomPath)
    }

    @Test
    fun loadAndSaveSfoWithBackup() = runBlocking {
        val dir = tmp.newFolder("sfo")
        val sfoFile = File(dir, "PARAM.SFO")
        val original = SfoWriter.write(sfoDoc())
        sfoFile.writeBytes(original)

        val state = repo.loadSfo(sfoFile)
        assertEquals("Título", state.fields.first { it.key == "TITLE" }.friendlyLabel)
        assertEquals("1", state.fields.first { it.key == "PARENTAL_LEVEL" }.value)

        val edited = RealPkgWorkspaceRepository.applySfoFields(
            state.document,
            state.fields.map {
                when (it.key) {
                    "TITLE" -> it.copy(value = "Título Editado")
                    "PARENTAL_LEVEL" -> it.copy(value = "5")
                    else -> it
                }
            },
        )
        val saved = repo.saveSfo(sfoFile, edited)
        assertNotNull(saved.backupFile)
        assertArrayEquals(original, saved.backupFile!!.readBytes())
        assertFalse(File(dir, ".PARAM.SFO.tmp").exists())
        val reread = SfoParser.parse(sfoFile.readBytes())
        assertEquals("Título Editado", reread.title)
        assertEquals(5, reread.parentalLevel)
        assertEquals(128, reread["TITLE"]!!.maxLength)

        // Sem backup quando a preferência está desligada
        File(dir, "PARAM.SFO.bak").delete()
        store.updatePreferences { it.copy(backupSfoOnSave = false) }
        val saved2 = repo.saveSfo(sfoFile, reread.withString("APP_VER", "01.01"))
        assertNull(saved2.backupFile)
        assertFalse(File(dir, "PARAM.SFO.bak").exists())
        assertEquals("01.01", repo.loadSfo(sfoFile).document.appVer)
    }

    @Test
    fun splitAndJoinFat32() = runBlocking {
        val source = File(tmp.root, "grande.pkg")
        val bytes = Random(9).nextBytes(250_000)
        source.writeBytes(bytes)
        val parts = repo.splitFat32(source, maxPartBytes = 100_000)
        assertEquals(3, parts.size)
        assertEquals(listOf("grande.pkg.66600", "grande.pkg.66601", "grande.pkg.66602"), parts.map { it.name })
        assertEquals(100_000L, parts[0].length())
        assertEquals(50_000L, parts[2].length())

        val joined = File(tmp.root, "juntado.pkg")
        repo.joinFat32(parts[1], joined)
        assertArrayEquals(bytes, joined.readBytes())

        assertEquals(File(tmp.root, "grande.pkg").absolutePath, RealPkgWorkspaceRepository.defaultJoinDestination(parts[0]).absolutePath)
        assertEquals(3, MultiPartPkgSource.discoverParts(source).size)
    }

    @Test
    fun storageHelpersListAndFreeSpace() {
        val dir = tmp.newFolder("lista")
        File(dir, "b.pkg").writeText("x")
        File(dir, "a.pkg.66600").writeText("x")
        File(dir, "Zeta").mkdirs()
        File(dir, "alfa").mkdirs()
        File(dir, "nota.txt").writeText("x")
        val manager = StorageAccessManager(ContextWrapper(null))
        val entries = manager.listDirectory(dir)
        assertEquals(listOf("alfa", "Zeta", "a.pkg.66600", "b.pkg", "nota.txt"), entries.map { it.name })
        assertTrue(entries.first { it.name == "b.pkg" }.isPkg)
        assertTrue(entries.first { it.name == "a.pkg.66600" }.isPkgSplitPart)
        assertFalse(entries.first { it.name == "nota.txt" }.isPkg)

        val ok = manager.checkFreeSpace(File(dir, "ainda/nao/existe"), 1024)
        assertTrue(ok.hasEnoughSpace)
        val tooMuch = manager.checkFreeSpace(dir, Long.MAX_VALUE)
        assertFalse(tooMuch.hasEnoughSpace)

        assertEquals("/storage/emulated/0/Download/x.pkg", StorageAccessManager.documentIdToFile("primary:Download/x.pkg")?.path)
        assertEquals("/storage/ABCD-1234/jogos", StorageAccessManager.documentIdToFile("ABCD-1234:jogos")?.path)
    }

    @Test
    fun realFixtureReadOnlyInspection() = runBlocking {
        val fixture = File("/home/rorati/Documentos/ps3mio.pkg")
        assumeTrue(fixture.isFile)
        val lastModified = fixture.lastModified()
        val length = fixture.length()
        val state = repo.inspectPackage(fixture)
        assertTrue(state.summary.contentId.isNotBlank())
        assertTrue(state.summary.itemCount > 0)
        assertEquals(length, state.summary.totalSizeBytes)
        val report = repo.verifyPackage(fixture, verifyHanSignature = false)
        assertTrue(report.checks.none { it.id == dev.celldroid.core.service.PkgVerifier.ID_STRUCTURE && it.status == CheckStatus.FAILED })
        assertEquals(lastModified, fixture.lastModified())
        assertEquals(length, fixture.length())
    }

    @Test
    fun resignPackageDebugToFinalizedAndVerify() = runBlocking {
        val src = standardFolder()
        val debugPkg = File(tmp.root, "saida/base_debug.pkg")
        repo.packFolder(src, debugPkg, PkgPackRequest(contentId = contentId, outputMode = PkgOutputMode.DEBUG_STANDARD))

        val hanPkg = File(tmp.root, "saida/convertido_han.pkg")
        val resigned = repo.resignPackage(debugPkg, hanPkg, PkgOutputMode.FINALIZED_HAN)
        assertTrue(resigned.header.isRetail)

        val report = repo.verifyPackage(hanPkg, verifyHanSignature = true)
        assertTrue(report.checks.toString(), report.isValid)
        assertEquals(true, report.hanSignatureValid)

        val extracted = File(tmp.root, "extraido_convertido")
        repo.unpackPackage(hanPkg, extracted)
        assertArrayEquals(eboot, File(extracted, "USRDIR/EBOOT.BIN").readBytes())
        assertArrayEquals(data, File(extracted, "USRDIR/dados/arquivo.dat").readBytes())
        assertArrayEquals(icon, File(extracted, "ICON0.PNG").readBytes())
    }

    @Test
    fun sdkToolsXmlProjectAndPrefixInspectionWorkThroughRepository() = runBlocking {
        val xmlOut = File(tmp.root, "exportado_sfo.xml")
        repo.exportSfoXml(sfoDoc(), xmlOut)
        assertTrue(xmlOut.isFile)
        val imported = repo.importSfoXml(xmlOut)
        assertEquals("Aplicativo de Teste", imported.document.title)
        assertEquals("PKGS00001", imported.document.titleId)

        val elfFile = File(tmp.root, "homebrew.elf").apply { writeBytes(syntheticElf64()) }
        val iconFile = File(tmp.root, "icon.png").apply { writeBytes(icon) }
        val projDir = File(tmp.root, "projeto_hb")
        val created = repo.createHomebrewProject(
            HomebrewProjectRequest(
                projectDir = projDir,
                title = "Projeto SDK",
                titleId = "HB0000001",
                appVer = "01.02",
                executableFile = elfFile,
                icon0File = iconFile,
                npdrmFself = true,
            ),
        )
        assertTrue(created.sfoFile.isFile)
        assertTrue(created.ebootFile.isFile)
        assertEquals(BinaryKind.FSELF, created.binaryInspection.kind)
        assertEquals(true, created.binaryInspection.elfDigestVerified)

        val draft = repo.loadFolderDraft(projDir)
        assertEquals("HB0000001", draft.titleId)
        assertEquals(created.contentId, draft.suggestedContentId)

        val pkgFile = File(tmp.root, "saida/hb.pkg")
        repo.packFolder(projDir, pkgFile, PkgPackRequest(contentId = created.contentId, outputMode = PkgOutputMode.DEBUG_STANDARD))
        val entryInspection = repo.inspectPkgBinaryEntry(pkgFile, "USRDIR/EBOOT.BIN")
        assertEquals(BinaryKind.FSELF, entryInspection.kind)
        assertTrue(entryInspection.isNpdrm)
        assertEquals(created.contentId, entryInspection.npdrmContentId)

        assertEquals(
            listOf("-v", "caminho com espacos", "--flag=1"),
            RealPkgWorkspaceRepository.parseCommandArguments(" -v \"caminho com espacos\" --flag=1 "),
        )

        try {
            repo.startLanLogReceiver(0)
            assertTrue(repo.isLanLogRunning.value)
            assertTrue(repo.lanLogBoundPort.value > 0)
            val msg = "log_repo_1\nlog_repo_2\n".toByteArray(Charsets.UTF_8)
            DatagramSocket().use { sender ->
                sender.send(
                    DatagramPacket(msg, msg.size, InetAddress.getByName("127.0.0.1"), repo.lanLogBoundPort.value),
                )
            }
            val deadline = System.currentTimeMillis() + 3_000L
            while (repo.lanLogs.value.size < 2 && System.currentTimeMillis() < deadline) {
                kotlinx.coroutines.delay(25L)
            }
            assertEquals(listOf("log_repo_1", "log_repo_2"), repo.lanLogs.value.map { it.message })
            repo.clearLanLogs()
            assertTrue(repo.lanLogs.value.isEmpty())
        } finally {
            repo.stopLanLogReceiver()
            assertFalse(repo.isLanLogRunning.value)
        }
    }

    private fun syntheticElf64(): ByteArray {
        val ehdr = 64
        val phdr = 56
        val payload = ByteArray(128) { it.toByte() }
        val out = ByteArray(ehdr + phdr + payload.size)
        val bb = ByteBuffer.wrap(out).order(ByteOrder.BIG_ENDIAN)
        bb.putInt(0x00, FselfBuilder.ELF_MAGIC)
        out[4] = 2
        out[5] = 2
        out[6] = 1
        bb.putShort(0x10, 2)
        bb.putShort(0x12, FselfBuilder.EM_PPC64.toShort())
        bb.putInt(0x14, 1)
        bb.putLong(0x18, 0x10000L)
        bb.putLong(0x20, ehdr.toLong())
        bb.putShort(0x34, ehdr.toShort())
        bb.putShort(0x36, phdr.toShort())
        bb.putShort(0x38, 1)
        bb.putInt(ehdr, 1)
        bb.putLong(ehdr + 0x08, (ehdr + phdr).toLong())
        bb.putLong(ehdr + 0x20, payload.size.toLong())
        bb.putLong(ehdr + 0x28, payload.size.toLong())
        System.arraycopy(payload, 0, out, ehdr + phdr, payload.size)
        return out
    }

    @Test
    fun sfoPresetFselfExtractorAndIsoOperationsWorkThroughRepository() = runBlocking {
        // 1) Criação de PARAM.SFO a partir de modelos
        val sfoOut = File(tmp.root, "preset/PARAM.SFO")
        val editor = repo.createSfoFromPreset(
            kind = SfoPresetKind.GAME_DISC,
            title = "Disco Teste",
            titleId = "DISC12345",
            systemVersion = "04.7000",
            destinationFile = sfoOut,
        )
        assertEquals("DG", editor.document.category)
        assertEquals("04.7000", editor.document.systemVer)
        assertTrue(SfoCatalog.attributeLabels(editor.document.attribute).isNotEmpty())
        val savedSfo = repo.saveSfo(sfoOut, editor.document)
        assertTrue(savedSfo.file.isFile)

        // 2) Extração FSELF -> ELF64 avulsa e de dentro do PKG
        val rawElf = syntheticElf64()
        val elfInput = File(tmp.root, "hb/raw.elf").apply { parentFile?.mkdirs(); writeBytes(rawElf) }
        val fselfFile = File(tmp.root, "hb/EBOOT.BIN")
        repo.buildFself(elfInput, fselfFile, dev.celldroid.core.self.SelfBuildOptions(npdrm = false))
        val extractedElf = File(tmp.root, "hb/out.elf")
        val extRes = repo.extractFselfToElf(fselfFile, extractedElf)
        org.junit.Assert.assertArrayEquals(rawElf, extractedElf.readBytes())
        assertEquals(rawElf.size.toLong(), extRes.elfSize)

        val pkgDir = File(tmp.root, "hb_pkg").apply { mkdirs() }
        File(pkgDir, "PARAM.SFO").writeBytes(SfoTemplateFactory.homebrewAppBytes("HB Extract", "HBEX00001"))
        File(pkgDir, "USRDIR").apply { mkdirs() }
        File(pkgDir, "USRDIR/EBOOT.BIN").writeBytes(fselfFile.readBytes())
        val pkgFile = File(tmp.root, "hb_extract.pkg")
        repo.packFolder(pkgDir, pkgFile, PkgPackRequest(contentId = "UP0001-HBEX00001_00-0000000000000001"))
        val pkgExtractedElf = File(tmp.root, "hb/from_pkg.elf")
        repo.extractPkgBinaryToElf(pkgFile, null, "USRDIR/EBOOT.BIN", pkgExtractedElf)
        org.junit.Assert.assertArrayEquals(rawElf, pkgExtractedElf.readBytes())

        // 3) Estúdio ISO completo pelo repositório (Build, Inspect, Patch, Split/Join, Encrypt/Decrypt, Extract)
        val discFolder = File(tmp.root, "disc_src").apply { mkdirs() }
        val discGame = File(discFolder, "PS3_GAME").apply { mkdirs() }
        val discUsr = File(discGame, "USRDIR").apply { mkdirs() }
        File(discGame, "PARAM.SFO").writeBytes(SfoWriter.write(editor.document))
        val gamePayload = ByteArray(140_000) { (it * 5 + 3).toByte() }
        File(discUsr, "EBOOT.BIN").writeBytes(gamePayload)

        val isoPlain = File(tmp.root, "iso/disc.iso")
        val buildRes = repo.buildIsoFromFolder(discFolder, isoPlain, null, null, splitFat32 = false)
        assertEquals("DISC-12345", buildRes.discId)
        val insPlain = repo.inspectIso(isoPlain)
        assertEquals("Disco Teste", insPlain.inspection.sfo?.title)
        assertFalse(insPlain.inspection.isEncrypted)

        val patchRes = repo.patchIsoMinVersion(isoPlain, null, null, "03.5500", null, null, null)
        assertTrue(patchRes.inPlace)
        assertEquals("03.5500", repo.inspectIso(isoPlain).inspection.sfo?.systemVer)

        val splitDir = File(tmp.root, "iso_split").apply { mkdirs() }
        val splitLabels = repo.splitIso(isoPlain, null, "disc.iso", File(splitDir, "disc.iso"), null, maxPartBytes = 81_920L)
        assertTrue(splitLabels.size >= 2)
        val joinedIso = File(tmp.root, "iso/rejoined.iso")
        repo.joinIsoParts(File(splitDir, splitLabels.first()), null, null, joinedIso, null, null)
        org.junit.Assert.assertArrayEquals(isoPlain.readBytes(), joinedIso.readBytes())

        val keyHex = "2b7e151628aed2a6abf7158809cf4f3c"
        val encIso = File(tmp.root, "iso/enc.iso")
        val decIso = File(tmp.root, "iso/dec.iso")
        val encRes = repo.transformIsoEncryption(isoPlain, null, null, encIso, null, null, false, keyHex, null, null, encrypt = true)
        assertTrue(encRes.encrypted)
        assertTrue(repo.inspectIso(encIso, keyInput = keyHex).inspection.isEncrypted)

        val exOutDir = File(tmp.root, "iso_extracted")
        val isoExRes = repo.extractIso(encIso, null, null, exOutDir, null, null, keyInput = keyHex)
        assertTrue(isoExRes.decrypted)
        org.junit.Assert.assertArrayEquals(gamePayload, File(exOutDir, "PS3_GAME/USRDIR/EBOOT.BIN").readBytes())

        val decRes = repo.transformIsoEncryption(encIso, null, null, decIso, null, null, false, keyHex, null, null, encrypt = false)
        assertFalse(decRes.encrypted)
        org.junit.Assert.assertArrayEquals(isoPlain.readBytes(), decIso.readBytes())
    }

    @Test
    fun auditHashesLibraryCatalogLanZipAndUsbPrepWorkEndToEnd() = runBlocking {
        // 1) Empacotar PKG com FSELF válido e testar auditoria + cálculo de hash
        val libDir = tmp.newFolder("lib_root")
        val srcDir = File(tmp.root, "pkg_src").apply { mkdirs() }
        File(srcDir, "PARAM.SFO").writeBytes(SfoTemplateFactory.homebrewAppBytes("Meu App LAN", "MALT00001"))
        File(srcDir, "ICON0.PNG").writeBytes(icon)
        File(srcDir, "USRDIR").mkdirs()
        val fselfBytes = FselfBuilder.build(syntheticElf64(), SelfBuildOptions(npdrm = false))
        File(srcDir, "USRDIR/EBOOT.BIN").writeBytes(fselfBytes)
        File(srcDir, "USRDIR/big.bin").writeBytes(ByteArray(40 * 1024) { it.toByte() })

        val pkgFile = File(libDir, "MeuApp.pkg")
        repo.packFolder(srcDir, pkgFile, PkgPackRequest(contentId = "UP0001-MALT00001_00-0000000000000001"))
        repo.inspectPackage(pkgFile)

        val audit = repo.auditCurrentPackage()
        assertNotNull(audit)
        assertEquals(AuditSeverity.OK, audit!!.overallSeverity)

        val hashes = repo.computeCurrentPackageHashes()
        assertEquals(pkgFile.length(), hashes.bytesHashed)
        assertEquals(FileHashCalculator.computeSha256(pkgFile), hashes.sha256Hex)

        // 2) Scanner de biblioteca + exportação de catálogo + servidor LAN
        val report = repo.scanLibraryFolder(libDir)
        assertEquals(1, report.items.size)
        assertEquals(LibraryItemKind.PKG, report.items.first().kind)

        val catalogDir = tmp.newFolder("catalog_out")
        val catRes = repo.exportPkgManagerCatalog(
            items = report.items,
            tab = CatalogTabTarget.HOMEBREW,
            baseUrl = "http://192.168.0.50:8088",
            includeSha256 = true,
            exportCovers = true,
            localOutDir = catalogDir,
            safTreeUri = null,
        )
        assertEquals(1, catRes.entriesCount)
        assertEquals(1, catRes.coversExported)
        assertTrue(File(catalogDir, "HOMEBREW.json").isFile)
        assertTrue(File(catalogDir, "pkg-manager-sources.json").isFile)
        assertTrue(File(catalogDir, "covers").listFiles()?.isNotEmpty() == true)

        val lanState = repo.startLanCatalogServer(libDir, port = 0, tab = CatalogTabTarget.HOMEBREW, includeSha256 = true)
        try {
            assertTrue(lanState.isRunning)
            assertTrue(lanState.boundPort > 0)
            val savedSrc = repo.saveLanSourcesJson(catalogDir, null)
            assertTrue(File(savedSrc).readText().contains("HOMEBREW.json"))
        } finally {
            repo.stopLanCatalogServer()
        }
        assertFalse(repo.lanCatalogState.value.isRunning)

        // 3) Compactar -> Inspecionar -> Extrair ZIP filtrado
        val zipOut = File(tmp.root, "bundle.zip")
        val packZip = repo.compressToZip(libDir, zipOut, null, zipOut.name)
        assertEquals(1, packZip.archivedFiles)
        val zipIns = repo.inspectZip(zipOut, null, zipOut.name)
        assertEquals(1, zipIns.pkgCount)
        val extZipDir = File(tmp.root, "zip_ext")
        val extZip = repo.extractZip(zipOut, null, zipOut.name, onlyPackagesAndIsos = true, extZipDir, null)
        assertEquals(1, extZip.extractedFiles)
        assertArrayEquals(pkgFile.readBytes(), File(extZipDir, pkgFile.name).readBytes())

        // 4) Preparar pendrive FAT32 (cópia direta + divisão automática com limiar de teste)
        val smallFile = File(tmp.root, "pequeno.pkg").apply { writeBytes(ByteArray(4 * 1024) { 1 }) }
        val usbDir = File(tmp.root, "pendrive_sim")
        val prepRes = repo.prepareFat32Drive(
            items = listOf(
                UsbPrepItem("1", smallFile, LibraryItemKind.PKG, smallFile.length(), "packages", autoSplitFat32 = true),
                UsbPrepItem("2", pkgFile, LibraryItemKind.PKG, pkgFile.length(), "packages", autoSplitFat32 = true),
            ),
            localTargetDir = usbDir,
            safTreeUri = null,
            fat32LimitBytes = 16 * 1024L,
        )
        assertEquals(1, prepRes.copiedCount)
        assertEquals(1, prepRes.splitCount)
        assertTrue(File(usbDir, "packages/pequeno.pkg").isFile)
        assertTrue(File(usbDir, "packages/MeuApp.pkg.66600").isFile)
        assertTrue(File(usbDir, "packages/MeuApp.pkg.66601").isFile)
    }

    @Test
    fun verificationsAndHashesStayIsolatedPerPackagePath() = runBlocking {
        val folder = standardFolder()
        val pkgA = File(tmp.root, "pkgA.pkg")
        val pkgB = File(tmp.root, "pkgB.pkg")
        repo.packFolder(folder, pkgA, PkgPackRequest(contentId = contentId, outputMode = PkgOutputMode.DEBUG_STANDARD))
        repo.packFolder(folder, pkgB, PkgPackRequest(contentId = contentId, outputMode = PkgOutputMode.FINALIZED_HAN))

        repo.inspectPackage(pkgA)
        val reportA = repo.verifyPackage(pkgA, verifyHanSignature = false)
        assertTrue(reportA.isValid)
        val digestA = repo.computeCurrentPackageHashes()
        assertFalse(digestA.sha256Hex.isBlank())
        assertEquals(reportA, repo.lastVerification.value)
        assertEquals(digestA, repo.packageHashes.value)
        assertEquals(reportA, repo.verificationsByPath.value[pkgA.absolutePath])
        assertEquals(digestA, repo.hashesByPath.value[pkgA.absolutePath])

        repo.inspectPackage(pkgB)
        assertNull(repo.lastVerification.value)
        assertNull(repo.packageHashes.value)
        assertNull(repo.verificationsByPath.value[pkgB.absolutePath])
        assertEquals(reportA, repo.verificationsByPath.value[pkgA.absolutePath])
        assertEquals(digestA, repo.hashesByPath.value[pkgA.absolutePath])

        val reportB = repo.verifyPackage(pkgB, verifyHanSignature = true)
        assertTrue(reportB.isValid)
        assertEquals(reportB, repo.verificationsByPath.value[pkgB.absolutePath])
        assertEquals(reportA, repo.verificationsByPath.value[pkgA.absolutePath])

        repo.clearInspection()
        assertNull(repo.lastVerification.value)
        assertNull(repo.packageHashes.value)
    }

    @Test
    fun rapidLanLogStartAndStopUnderUdpTrafficCompletesWithoutDeadlock() = runBlocking {
        withTimeout(3_000L) {
            try {
                repo.startLanLogReceiverAsync(0)
                val port = repo.lanLogBoundPort.value
                assertTrue(repo.isLanLogRunning.value)
                assertTrue(port > 0)
                val msg = "burst_udp_log\n".toByteArray(Charsets.UTF_8)
                DatagramSocket().use { sender ->
                    repeat(15) {
                        sender.send(
                            DatagramPacket(msg, msg.size, InetAddress.getByName("127.0.0.1"), port),
                        )
                    }
                }
                val deadline = System.currentTimeMillis() + 1_500L
                while (repo.lanLogs.value.isEmpty() && System.currentTimeMillis() < deadline) {
                    kotlinx.coroutines.delay(15L)
                }
                assertTrue(repo.lanLogs.value.any { it.message == "burst_udp_log" })

                repo.startLanLogReceiverAsync(0)
                val newPort = repo.lanLogBoundPort.value
                assertTrue(repo.isLanLogRunning.value)
                assertTrue(newPort > 0)
                DatagramSocket().use { sender ->
                    repeat(20) {
                        sender.send(
                            DatagramPacket(msg, msg.size, InetAddress.getByName("127.0.0.1"), newPort),
                        )
                    }
                }
                val countAfterRestart = System.currentTimeMillis() + 1_500L
                while (repo.lanLogs.value.size < 20 && System.currentTimeMillis() < countAfterRestart) {
                    kotlinx.coroutines.delay(15L)
                }
                val ids = repo.lanLogs.value.map { it.id }
                assertEquals(ids.size, ids.toSet().size)
                repo.stopLanLogReceiverAsync()
                assertFalse(repo.isLanLogRunning.value)
            } finally {
                repo.stopLanLogReceiverAsync()
            }
        }
    }

    @Test
    fun transientAndMissingPathsDoNotEnterRecentPackages() = runBlocking {
        val pkg = File(tmp.root, "origem.pkg")
        repo.packFolder(standardFolder(), pkg, PkgPackRequest(contentId = contentId))
        FileByteSource(pkg).use { source ->
            for (path in listOf("content://provedor/temporario", "relativo.pkg", File(tmp.root, "ausente.pkg").path)) {
                repo.inspectPackage(source, pkg.name, path)
            }
            assertTrue(store.recentPackagePaths.value.isEmpty())
            repo.inspectPackage(source, pkg.name, pkg.absolutePath)
            assertEquals(listOf(pkg.absolutePath), store.recentPackagePaths.value)
        }
    }

    @Test
    fun packRevalidatesChangedMetadataAfterPreview() = runBlocking {
        val folder = standardFolder()
        assertTrue(repo.loadFolderDraft(folder).isValid)
        File(folder, "PARAM.SFO").writeBytes(byteArrayOf(0))
        val output = File(tmp.root, "invalido.pkg")
        val result = runCatching { repo.packFolder(folder, output, PkgPackRequest(contentId = contentId)) }
        assertTrue(result.isFailure)
        assertFalse(output.exists())
    }
}
